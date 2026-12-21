package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.List;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.decoration.EndCrystalEntity;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.entity.mob.EndermanEntity;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.World;

/** Executes model-selected arena work through the ordinary mouse and movement controls. */
final class DragonFight {
    private final MinecraftClient client;
    private final Motor motor;
    private final DragonSight sight;
    private final Perception perception;
    private final DragonBow bow;
    private final ArenaSearch search;
    private final TowerAccess tower;
    private final DragonFall fall;
    private final BreathAvoidance breath = new BreathAvoidance();
    private final GuiHands gui;
    private final DragonRecovery recovery;
    private final TowerSupply supply;
    private int nextRestock;
    private boolean yieldAfterClimb;
    private final ArrayDeque<TaskRunner.Task> queue = new ArrayDeque<>();
    private final ArrayDeque<TaskRunner.TaskReceipt> receipts = new ArrayDeque<>();
    private TaskRunner.Task active;
    private String status = "observing the arena";
    private ArenaSearch.Focus focus = ArenaSearch.Focus.SURVEY;
    private int tick, activeSince, targetId = -1, meleeSwings, lastMeal, foodSlot = -1;
    private int lastStrike = -100, lastDefense = -100, lastCrystalProgress;
    private int foodBefore, foodStarted;
    private int crystalsCleared, crystalShot = -1, shotTick, lastPotion = -100, crystalShots;
    private boolean drinking;
    private Vec3d rememberedTarget, lastPosition;
    private int stuckTicks;
    private boolean wasMoving;
    private BlockPos landing;
    private Vec3d detour;
    private int detourUntil, landingUntil;
    private int blockedSince, lastBlocked = -100;
    private Vec3d firingPosition;

    DragonFight(MinecraftClient client, Motor motor, DragonSight sight, Perception perception,
                SafeDescent descent, GuiHands gui) {
        this.client = client;
        this.motor = motor;
        this.sight = sight;
        this.perception = perception;
        this.gui = gui;
        supply = new TowerSupply(client, motor, sight);
        recovery = new DragonRecovery(client, motor, perception, gui, sight);
        bow = new DragonBow(client, motor);
        search = new ArenaSearch(client, perception, sight);
        tower = new TowerAccess(client, motor, perception, sight, bow, descent);
        fall = new DragonFall(client, motor, descent, bow, perception, sight);
    }

    static boolean accepts(TaskRunner.Task task) {
        if (task == null) return false;
        return switch (task.kind()) {
            case HUNT_ENTITY -> task.target().equals("ender_dragon") || task.target().equals("end_crystal");
            case NAVIGATE -> task.pos() != null;
            case EXPLORE -> true;
            case USE_ITEM -> task.target().equals("golden_apple") || task.target().equals("enchanted_golden_apple")
                    || task.target().equals("cooked_beef") || task.target().equals("cooked_porkchop") || task.target().equals("food");
            default -> false;
        };
    }

    void died(Vec3d location, int now) {
        recovery.begin(location, now);
        tower.interrupted(now);
        breath.reset();
        foodSlot = -1;
        landing = null;
        detour = firingPosition = null;
        lastPosition = null;
        finish("failed", "interrupted by death");
        queue.clear();
    }

    boolean gearLost() { return recovery.failed(); }

    List<OrderLedger.Disposition> liveOrders() {
        var orders = new java.util.ArrayList<OrderLedger.Disposition>();
        if (active != null) orders.add(new OrderLedger.Disposition(active.id(), "active", active.id(), ""));
        for (var task : queue) orders.add(new OrderLedger.Disposition(task.id(), "waiting", task.id(), ""));
        return orders;
    }

    OrderLedger.Admission admit(StrategistBridge.IncomingPlan plan, int life, int visit, int now) {
        String reason = refusal(plan, life, visit, now);
        if (reason.isEmpty() && !plan.replaceQueue() && queue.size() + plan.tasks().size() > 10)
            return declined(plan, "arena queue full");
        if (!reason.isEmpty()) return declined(plan, reason);
        tick = now;
        return new OrderLedger.Admission(true, "", apply(plan.tasks(), plan.replaceQueue()));
    }

    private static OrderLedger.Admission declined(StrategistBridge.IncomingPlan plan, String reason) {
        return new OrderLedger.Admission(false, reason, plan.tasks().stream()
                .map(task -> new OrderLedger.Disposition(task.id(), "declined", "", reason)).toList());
    }

    static String refusal(StrategistBridge.IncomingPlan plan, int life, int visit, int now) {
        if (!plan.invalid().isEmpty()) return plan.invalid();
        if (!plan.matches(life, "minecraft:the_end", visit) || plan.basisTick() < 0 || plan.basisTick() > now)
            return "observation from a different arena visit";
        if (plan.fieldWork() != null && !plan.fieldWork().isEmpty()
                || plan.tasks().stream().anyMatch(t -> t.prerequisite() != null))
            return "send only independent arena actions";
        if (plan.goalComplete() || plan.tasks().stream().anyMatch(t -> !accepts(t)))
            return "only arena actions are supported";
        return "";
    }

    private List<OrderLedger.Disposition> apply(List<TaskRunner.Task> tasks, boolean replaceQueue) {
        var decisions = new java.util.ArrayList<OrderLedger.Disposition>();
        boolean keepTarget = replaceQueue && active != null && !tasks.isEmpty()
                && active.kind() == TaskRunner.TaskKind.HUNT_ENTITY
                && active.kind() == tasks.getFirst().kind() && active.target().equals(tasks.getFirst().target())
                && active.count() == tasks.getFirst().count();
        if (replaceQueue) {
            queue.clear();
            yieldAfterClimb = tower.committed() && !keepTarget;
            if (!keepTarget && !yieldAfterClimb) {
                tower.interrupted(tick);
                finish("replaced", "new model plan");
            }
        }
        if (keepTarget) decisions.add(retain(tasks.getFirst(), active));
        for (int i = keepTarget ? 1 : 0; i < tasks.size(); i++) {
            var task = tasks.get(i);
            queue.add(task);
            decisions.add(new OrderLedger.Disposition(task.id(), "waiting", task.id(), ""));
        }
        return decisions;
    }

    static OrderLedger.Disposition retain(TaskRunner.Task request, TaskRunner.Task current) {
        return new OrderLedger.Disposition(request.id(), "retained", current.id(), "");
    }

    TaskRunner.Task activeTask() { return active; }
    List<TaskRunner.Task> queuedTasks() { return List.copyOf(queue); }
    List<TaskRunner.TaskReceipt> receipts() { return List.copyOf(receipts); }
    String status() { return status; }
    boolean retreating() { return breath.active(); }

    JsonObject snapshot() {
        JsonObject out = sight.snapshot();
        out.addProperty("shots", bow.shots());
        out.addProperty("maxTargetDistanceAtRelease", bow.maxTargetDistanceAtRelease());
        out.addProperty("crystalShots", crystalShots + tower.shots());
        tower.describe(out);
        out.addProperty("endStoneMined", supply.mined());
        fall.describe(out);
        out.addProperty("meleeSwings", meleeSwings);
        out.addProperty("crystalsCleared", crystalsCleared);
        if (bow.shots() > 0) out.addProperty("lastReleaseErrorDegrees", bow.lastReleaseErrorDegrees());
        out.addProperty("status", status);
        out.addProperty("drawing", bow.drawing());
        out.addProperty("stuckTicks", stuckTicks);
        out.addProperty("yaw", client.player.getYaw());
        out.addProperty("pitch", client.player.getPitch());
        out.addProperty("movementRequested", wasMoving);
        return out;
    }

    void tick(int currentTick) {
        tick = currentTick;
        var player = client.player;
        if (player == null || client.world == null || !player.isAlive()) {
            bow.reset();
            foodSlot = -1;
            return;
        }
        if (!client.world.getRegistryKey().equals(World.END)) {
            bow.reset();
            status = "waiting to enter the End";
            return;
        }
        var pursuer = perception.visibleHostiles().stream()
                .filter(mob -> mob instanceof EndermanEntity && mob.isAlive() && mob.squaredDistanceTo(player) < 20)
                .min(Comparator.comparingDouble(mob -> mob.squaredDistanceTo(player))).orElse(null);
        if (gui.isBusy()) {
            if (player.getVelocity().y > .65 || sight.danger() != null || pursuer != null) gui.escapeDanger();
            else {
                gui.tick();
                return;
            }
        }
        if (client.currentScreen != null) {
            bow.reset();
            return;
        }
        if (sight.defeated()) {
            finish("complete", "observed dragon death");
            status = "dragon defeated";
            return;
        }
        if (lastPosition != null && wasMoving && lastPosition.squaredDistanceTo(player.getPos()) < .0004) stuckTicks++;
        else stuckTicks = Math.max(0, stuckTicks - 3);
        lastPosition = player.getPos();
        wasMoving = false;
        search.observe(tick);

        if (fall.tick(tick, breath.active() || pursuer != null)) {
            breath.reset();
            tower.fallStarted(tick);
            foodSlot = -1;
            landing = null;
            detour = null;
            status = fall.status();
            return;
        }
        if (yieldAfterClimb && !tower.busy()) {
            yieldAfterClimb = false;
            finish("replaced", "released after reaching safe footing");
        }
        if (landing != null && (!player.isOnGround() || player.getBlockY() > landing.getY())) {
            if (tick < landingUntil && Perception.isSolidSupport(client.world.getBlockState(landing.down()))) {
                motor.moveToLanding(landing);
                wasMoving = true;
                status = "stepping down onto observed ground";
                return;
            }
        }
        landing = null;
        if (tower.committed()) {
            if (tower.canPause() && player.isOnGround() && sight.danger() == null) {
                if (foodSlot >= 0 && continueMeal()) return;
                if (player.getHealth() <= 13 && !player.hasStatusEffect(StatusEffects.REGENERATION)
                        && tick - lastMeal > 45) {
                    int slot = motor.findHotbarItem(Items.GOLDEN_APPLE);
                    if (slot < 0 && player.getHungerManager().getFoodLevel() < 20) slot = motor.findHotbarFood(false);
                    if (slot >= 0 && startMeal(slot)) return;
                }
            }
            workOnTower();
            return;
        }
        if (evadeBreath()) return;
        if (pursuer != null && (!recovery.active() || motor.findHotbarItem(Items.IRON_SWORD) >= 0
                || motor.findHotbarItem(Items.DIAMOND_SWORD) >= 0)) {
            bow.reset();
            if (foodSlot >= 0) {
                if (player.isUsingItem() && client.interactionManager != null)
                    client.interactionManager.stopUsingItem(player);
                foodSlot = -1;
            }
            lastDefense = tick;
            motor.selectBestWeapon();
            if (pursuer.squaredDistanceTo(player) < 2.6 * 2.6) {
                Vec3d away = retreatVector(player.getPos(), pursuer.getPos(), player.getYaw());
                if (canEscape(away)) move(player.getPos().add(away.multiply(2)), false);
            }
            motor.attackEntity(pursuer, .9f, true);
            status = "defending against an attacking enderman";
            return;
        }
        // A missing drop must not monopolize the controls while the player can heal.
        if (foodSlot >= 0 && continueMeal()) return;
        if (mayEat(pursuer != null, tick - lastDefense) && shouldEat(player.getHealth(), player.getHungerManager().getFoodLevel(),
                player.hasStatusEffect(StatusEffects.REGENERATION), tick - lastMeal)) {
            int slot = player.getHealth() <= 13 && !player.hasStatusEffect(StatusEffects.REGENERATION)
                    ? motor.findHotbarItem(Items.GOLDEN_APPLE) : -1;
            if (slot < 0) slot = motor.findHotbarFood(false);
            if (slot >= 0 && startMeal(slot)) return;
        }
        if (recovery.tick(tick, this::move, pursuer != null)) {
            status = recovery.status();
            return;
        }
        if (!player.hasStatusEffect(StatusEffects.SLOW_FALLING) && tick - lastPotion > 100) {
            int slot = motor.findHotbarItem(Items.POTION);
            if (slot >= 0) {
                lastPotion = tick;
                if (startMeal(slot)) return;
            }
        }
        if (active == null) {
            active = queue.pollFirst();
            if (active != null && active.kind() == TaskRunner.TaskKind.HUNT_ENTITY)
                focus = active.target().equals("end_crystal") ? ArenaSearch.Focus.CRYSTAL : ArenaSearch.Focus.DRAGON;
            activeSince = lastCrystalProgress = tick;
            targetId = -1;
            crystalsCleared = 0;
            rememberedTarget = null;
        }
        if (active == null) {
            reposition(focus);
            return;
        }
        switch (active.kind()) {
            case HUNT_ENTITY -> {
                if (active.target().equals("end_crystal")) attackCrystal();
                else attackDragon();
            }
            case NAVIGATE -> {
                Vec3d target = Vec3d.ofBottomCenter(active.pos());
                int radius = Math.max(1, active.count());
                if (player.getPos().squaredDistanceTo(target) <= (double) radius * radius)
                    finish("complete", "reached the requested position");
                else if (player.isOnGround() && wrongElevation(player.getPos(), target, radius))
                    finish("partial", "reached the column, requested height is not walkable here");
                else {
                    move(target, true);
                    status = "moving to the model's arena position";
                    if (stuckTicks > 45 || tick - activeSince > 340) finish("partial", "arena position not reached");
                }
            }
            case EXPLORE -> {
                if (focus != ArenaSearch.Focus.CRYSTAL && sight.dragon() != null || !sight.crystals().isEmpty()) {
                    finish("complete", "spotted a target from the arena");
                } else {
                    reposition(focus);
                    if (tick - activeSince > 94) finish("partial", "no target seen from this approach");
                }
            }
            case USE_ITEM -> {
                Item item = switch (active.target()) {
                    case "golden_apple" -> Items.GOLDEN_APPLE;
                    case "enchanted_golden_apple" -> Items.ENCHANTED_GOLDEN_APPLE;
                    case "cooked_porkchop" -> Items.COOKED_PORKCHOP;
                    default -> Items.COOKED_BEEF;
                };
                int slot = active.target().equals("food") ? motor.findHotbarFood(false) : motor.findHotbarItem(item);
                if (slot < 0) finish("failed", "requested food is unavailable in the hotbar");
                else if (!startMeal(slot)) finish("partial", "cannot eat this item now");
            }
            default -> finish("failed", "unsupported arena action");
        }
    }

    static boolean mayEat(boolean threatened, int ticksSinceDefense) {
        return !threatened && ticksSinceDefense >= 12;
    }

    static boolean shouldEat(float health, int food, boolean regeneration, int sinceMeal) {
        return sinceMeal > 45 && (food <= 14 || health <= 16 && food < 20 || health <= 13 && !regeneration);
    }

    private boolean evadeBreath() {
        var player = client.player;
        boolean continuing = breath.active();
        Vec3d exit = breath.update(player.getPos(), player.getYaw(), sight.danger(), sight.hazards(),
                stuckTicks >= 8, this::canEscape);
        if (!breath.active()) return false;
        if (!continuing) {
            bow.reset();
            detour = null;
            // Strafe or back away without dragging the crosshair down to the particle cloud.
            motor.clearAim();
            if (Math.abs(player.getPitch()) > 35)
                motor.lookAtAngles(player.getYaw(), 8, Motor.LookMode.NORMAL);
        }
        if (exit != null) move(exit, false);
        status = exit == null ? "checking clearance after dragon breath" : "leaving dragon breath";
        if (foodSlot >= 0) continueMeal();
        return true;
    }

    private boolean canEscape(Vec3d direction) {
        BlockPos feet = BlockPos.ofFloored(client.player.getPos().add(direction.multiply(.95)));
        var world = client.world;
        if (!Perception.isPassable(world.getBlockState(feet.up()))) return false;
        if (!Perception.isPassable(world.getBlockState(feet)))
            return Perception.isSolidSupport(world.getBlockState(feet))
                    && Perception.isPassable(world.getBlockState(feet.up(2)));
        return Perception.isSolidSupport(world.getBlockState(feet.down()))
                || Perception.isPassable(world.getBlockState(feet.down()))
                && Perception.isSolidSupport(world.getBlockState(feet.down(2)));
    }

    /** A walking order cannot resolve a height mismatch by circling the same block. */
    static boolean wrongElevation(Vec3d here, Vec3d target, int radius) {
        return ArenaSearch.horizontal(here, target) < .85 && Math.abs(here.y - target.y) >= radius;
    }

    private boolean startMeal(int slot) {
        var player = client.player;
        var stack = player.getInventory().getStack(slot);
        if (stack.isEmpty()) return false;
        drinking = stack.isOf(Items.POTION);
        if (!drinking && !stack.isOf(Items.GOLDEN_APPLE) && !stack.isOf(Items.ENCHANTED_GOLDEN_APPLE)
                && player.getHungerManager().getFoodLevel() == 20) return false;
        bow.reset();
        foodSlot = slot;
        foodBefore = stack.getCount();
        foodStarted = tick;
        return continueMeal();
    }

    private boolean continueMeal() {
        var player = client.player;
        var stack = player.getInventory().getStack(foodSlot);
        if (stack.getCount() < foodBefore || drinking && stack.isOf(Items.GLASS_BOTTLE) || tick - foodStarted > 65) {
            boolean ate = stack.getCount() < foodBefore || drinking && stack.isOf(Items.GLASS_BOTTLE);
            foodSlot = -1;
            if (drinking) return false;
            lastMeal = tick;
            if (active != null && active.kind() == TaskRunner.TaskKind.USE_ITEM)
                finish(ate ? "complete" : "partial", ate ? "consumed the requested food" : "food use interrupted");
            return false;
        }
        player.getInventory().selectedSlot = foodSlot;
        motor.requestHoldUse();
        status = drinking ? "drinking slow falling" : "eating and recovering";
        return true;
    }

    private void attackDragon() {
        var player = client.player;
        var dragon = sight.dragon();
        if (yieldHunt(tick - activeSince, sight.perched(), bow.drawing(), !queue.isEmpty())) {
            finish("partial", "dragon still alive, switching to the next planned action");
            return;
        }
        // A knocked-back enderman can briefly leave melee range between swings.
        // Do not turn to search for a head behind breath during each such gap.
        if ((dragon == null || sight.perched()) && BreathAvoidance.guardAfterDefense(
                player.getPos(), sight.head(), sight.hazards(), tick - lastDefense)) {
            motor.clearAim();
            status = "guarding the edge of dragon breath";
            return;
        }
        if (dragon == null) {
            reposition(ArenaSearch.Focus.DRAGON);
            return;
        }
        Vec3d aim = sight.dragonAim();
        if (aim == null) { reposition(ArenaSearch.Focus.DRAGON); return; }
        if (sight.perched()) {
            bow.reset();
            Vec3d head = sight.head();
            if (head == null) {
                Vec3d side = ArenaSearch.bearing(player.getPos(), aim);
                move(aim.add(-side.z * 5, 0, side.x * 5), false);
                motor.lookAtPoint(aim, Motor.LookMode.COMBAT);
                status = "flanking for a view of the perched dragon's head";
                return;
            }
            motor.selectBestWeapon();
            if (Motor.distanceToBox(player.getEyePos(), dragon.head.getBoundingBox()) <= 2.25) {
                if (motor.attackEntity(dragon.head, .95f, false)) {
                    meleeSwings++;
                    lastStrike = tick;
                }
                // At the edge of reach an exposed corner can be close enough while the centre isn't.
                if (tick - lastStrike > 16 && player.getEyePos().distanceTo(head) > 1.8) move(head, false);
                status = tick - lastStrike < 15 ? "striking the perched dragon's head" : "lining up a sword strike";
            } else {
                Vec3d approach = new Vec3d(head.x, player.getY(), head.z);
                if (BreathAvoidance.blocked(player.getPos(), approach, sight.hazards())) {
                    motor.lookAtPoint(head, Motor.LookMode.NORMAL);
                    status = "watching the dragon from outside its breath";
                    return;
                }
                move(approach, false);
                motor.lookAtPoint(head, Motor.LookMode.COMBAT);
                if (approach.squaredDistanceTo(player.getPos()) < 4 && head.y > player.getEyeY() + 1.5)
                    motor.requestJump();
                status = "approaching the perched dragon's head";
            }
        } else {
            if (!bow.hasAmmo()) {
                bow.reset();
                if (ArenaSearch.horizontal(player.getPos(), aim) > 12) move(aim, false);
                motor.lookAtPoint(aim, Motor.LookMode.NORMAL);
                status = "tracking the dragon for a melee opening";
                return;
            }
            if (!bow.drawing() && ArenaSearch.horizontal(player.getPos(), aim) > 18) move(aim, false);
            shoot(aim, sight.dragonVelocity());
        }
    }

    static boolean yieldHunt(int elapsed, boolean perched, boolean drawing, boolean nextAction) {
        return nextAction && !perched && elapsed >= 360 && (!drawing || elapsed >= 400);
    }

    static boolean needsTower(boolean visible, boolean blocked, boolean drawing, boolean missedThroughBars) {
        return !visible || !drawing && (blocked || missedThroughBars);
    }

    private void attackCrystal() {
        var player = client.player;
        if (tower.busy()) {
            workOnTower();
            return;
        }
        if (crystalShot >= 0) {
            if (sight.crystalGone(crystalShot)) {
                lastCrystalProgress = tick;
                crystalShot = targetId = -1;
                rememberedTarget = null;
                if (++crystalsCleared >= active.count()) {
                    finish("complete", "observed crystal disappearance after shooting");
                    return;
                }
            } else if (tick - shotTick < 22) {
                if (rememberedTarget != null) motor.lookAtPoint(rememberedTarget, Motor.LookMode.FINE);
                status = "checking the crystal after the shot";
                return;
            }
        }
        List<EndCrystalEntity> seen = sight.crystals();
        EndCrystalEntity crystal = seen.stream().filter(c -> c.getId() == targetId).findFirst().orElse(null);
        if (crystal == null) {
            if (targetId >= 0) bow.reset();
            crystal = seen.stream().min(Comparator.comparingDouble(c -> c.squaredDistanceTo(player))).orElse(null);
        }
        // Bars on a different ray do not obstruct an actually reachable opening.
        boolean needTower = needsTower(crystal != null, bow.obstructed(), bow.drawing(),
                crystalShot >= 0 && crystal != null && crystal.getId() == crystalShot
                        && sight.caged(crystal) && tick - shotTick >= 22);
        if (needTower
                && tick >= nextRestock && player.isOnGround() && TowerSupply.hotbar(player.getInventory()) < 0
                && TowerSupply.stock(player.getInventory()) > 0) {
            bow.reset();
            nextRestock = tick + 80;
            if (gui.startHotbarSwap(TowerSupply::material)) {
                status = "moving spare building blocks to the hotbar";
                return;
            }
        }
        if (needTower && !bow.drawing() && supply.gather(tick)) {
            bow.reset();
            status = "gathering End stone for the next climb";
            lastCrystalProgress = tick;
            return;
        }
        if (!bow.hasAmmo()) {
            bow.reset();
            if (tower.startMelee(tick, crystal)) workOnTower();
            else if (tick - lastCrystalProgress > 200) finish("partial", "no safe approach to a crystal");
            else reposition(ArenaSearch.Focus.CRYSTAL);
            return;
        }
        if (needTower
                && (tick - lastCrystalProgress > 32 || !sight.cageBars().isEmpty()) && tower.start(tick)) {
            targetId = crystalShot = -1;
            workOnTower();
            return;
        }
        if (crystal == null) {
            int searchTicks = tick - lastCrystalProgress;
            if (searchTicks > 200) finish("partial", "no exposed crystal observed");
            else reposition(ArenaSearch.Focus.CRYSTAL);
            return;
        }
        targetId = crystal.getId();
        Vec3d aim = sight.crystalAim(crystal);
        if (aim == null) { reposition(ArenaSearch.Focus.CRYSTAL); return; }
        rememberedTarget = aim;
        if (player.squaredDistanceTo(crystal) < 100) {
            bow.reset();
            Vec3d away = retreatVector(player.getPos(), crystal.getPos(), player.getYaw());
            move(player.getPos().add(away.multiply(5)), false);
            motor.lookAtPoint(aim, Motor.LookMode.COMBAT);
            status = "backing away from the crystal's explosion radius";
            return;
        }
        int before = bow.shots();
        shoot(aim, Vec3d.ZERO);
        if (before != bow.shots()) {
            crystalShots++;
            sight.crystalAttacked(targetId);
            crystalShot = targetId;
            shotTick = tick;
        }
        if (tick - lastCrystalProgress > 280) finish("partial", "crystal attack needs a revised approach");
    }

    private void shoot(Vec3d aim, Vec3d velocity) {
        status = bow.tick(aim, velocity, tick);
        if (!bow.obstructed()) return;
        if (lastBlocked != tick - 1) {
            blockedSince = tick;
            firingPosition = null;
        }
        lastBlocked = tick;
        if (tick - blockedSince < 5) return;
        Vec3d here = client.player.getPos();
        if (firingPosition == null || ArenaSearch.horizontal(here, firingPosition) < 1.2
                || sight.unsafe(firingPosition) || stuckTicks >= 10) {
            firingPosition = search.firingPosition(aim);
        }
        if (firingPosition == null) {
            reposition(ArenaSearch.Focus.SURVEY);
            return;
        }
        move(firingPosition, false);
        status = "moving for a clear bow shot";
    }

    private void workOnTower() {
        int before = tower.confirmed();
        tower.tick(tick, this::move, yieldAfterClimb, active.count() - crystalsCleared);
        status = tower.status();
        if (tower.confirmed() > before) crystalsCleared++;
        lastCrystalProgress = tick;
        if (!tower.busy() && crystalsCleared >= active.count()) {
            finish("complete", "confirmed crystal disappearance after elevated shot");
        }
    }

    static Vec3d retreatVector(Vec3d player, Vec3d danger, float yaw) {
        Vec3d away = new Vec3d(player.x - danger.x, 0, player.z - danger.z);
        return away.lengthSquared() > .001 ? away.normalize()
                : new Vec3d(-Math.sin(Math.toRadians(yaw)), 0, Math.cos(Math.toRadians(yaw)));
    }

    private void move(Vec3d target, boolean look) {
        var player = client.player;
        if (detour != null && tick < detourUntil && ArenaSearch.horizontal(player.getPos(), detour) > .6)
            target = detour;
        else detour = null;
        if (!breath.active() && BreathAvoidance.blocked(player.getPos(), target, sight.hazards())) return;
        wasMoving = true;
        Vec3d direction = ArenaSearch.bearing(player.getPos(), target);
        // Check just the immediate stride. Motor applies the shared edge and momentum guard.
        BlockPos next = BlockPos.ofFloored(player.getPos().add(direction.multiply(.85)));
        boolean jump = !client.world.getBlockState(next).getCollisionShape(client.world, next).isEmpty()
                && client.world.getBlockState(next.up()).getCollisionShape(client.world, next.up()).isEmpty()
                && client.world.getBlockState(next.up(2)).getCollisionShape(client.world, next.up(2)).isEmpty();
        if (player.isOnGround() && !jump && client.world.getBlockState(next.down()).isAir()
                && client.world.getBlockState(next.down(2)).isAir()) {
            // A visible floor authorizes only this column, never a blind step over a lip.
            Vec3d eye = player.getEyePos();
            Vec3d below = Vec3d.ofCenter(next.down(4));
            if (player.getRotationVec(1).dotProduct(below.subtract(eye).normalize()) > .1) {
                var hit = client.world.raycast(new RaycastContext(eye, below, RaycastContext.ShapeType.COLLIDER,
                        RaycastContext.FluidHandling.ANY, player));
                BlockPos floor = hit.getBlockPos();
                if (hit.getType() == HitResult.Type.BLOCK && hit.getSide() == net.minecraft.util.math.Direction.UP
                        && floor.getX() == next.getX() && floor.getZ() == next.getZ()
                        && Perception.isSolidSupport(client.world.getBlockState(floor))
                        && !sight.unsafe(Vec3d.ofBottomCenter(floor.up()))) {
                    landing = floor.up();
                    landingUntil = tick + 18;
                    motor.moveToLanding(landing);
                    return;
                }
            }
            if (stuckTicks < 10) {
                motor.moveToward(target, false, false, true, false);
                motor.lookAtPoint(below, Motor.LookMode.NORMAL);
                status = "checking the edge before descending";
                return;
            }
        }
        if (!breath.active() && detour == null && (player.horizontalCollision && !jump || stuckTicks >= 10)) {
            for (double sign : new double[]{1, -1}) {
                Vec3d side = new Vec3d(-direction.z * sign, 0, direction.x * sign);
                BlockPos cell = BlockPos.ofFloored(player.getPos().add(side));
                if (!Perception.isSolidSupport(client.world.getBlockState(cell.down()))
                        || !Perception.isPassable(client.world.getBlockState(cell))
                        || !Perception.isPassable(client.world.getBlockState(cell.up()))
                        || sight.unsafe(Vec3d.ofBottomCenter(cell))) continue;
                detour = player.getPos().add(side.multiply(2.5));
                detourUntil = tick + 12;
                target = detour;
                jump = false;
                break;
            }
        }
        double distance = ArenaSearch.horizontal(player.getPos(), target);
        motor.moveToward(target, look && detour == null && distance > 6, jump, false, false);
        if (look && distance >= .85) {
            float yaw = (float) Math.toDegrees(Math.atan2(player.getX() - target.x, target.z - player.getZ()));
            motor.lookAlongTravel(yaw, 21, distance);
        }
    }

    private void reposition(ArenaSearch.Focus focus) {
        bow.reset();
        Vec3d target = search.choose(focus, tick);
        status = search.reason();
        search.look(motor, tick);
        if (target != null) move(target, false);
    }

    private void finish(String outcome, String detail) {
        if (active != null) record(active, outcome, detail);
        active = null;
        crystalShot = targetId = -1;
        bow.reset();
    }

    private void record(TaskRunner.Task task, String outcome, String detail) {
        receipts.addLast(new TaskRunner.TaskReceipt(task.id(), task.kind().name().toLowerCase(java.util.Locale.ROOT),
                task.target(), outcome, detail, tick));
        while (receipts.size() > 12) receipts.removeFirst();
    }
}
