package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.ClientPlayerInteractionManager;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.boss.dragon.EnderDragonEntity;
import net.minecraft.entity.boss.dragon.EnderDragonPart;
import net.minecraft.entity.boss.dragon.phase.PhaseType;
import net.minecraft.entity.decoration.EndCrystalEntity;
import net.minecraft.entity.mob.CreeperEntity;
import net.minecraft.entity.mob.EndermanEntity;
import net.minecraft.entity.mob.MobEntity;
import net.minecraft.entity.mob.Monster;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** Engage one witnessed species from the current stance. Finding a new vantage is a separate order. */
final class RangedSkill {
    private final MinecraftClient client;
    private final Motor motor;
    private final Perception perception;
    private final GuiHands gui;
    private final Set<Integer> obstructed = new HashSet<>();
    private final Impact impact = new Impact();
    private final BowView view = new BowView();
    private String status = "";
    private Entity focus, lastPart;
    private Vec3d lastPoint, motion = Vec3d.ZERO;
    private int seenAt, startedAt, blockedTicks, confirmed, attacks, misses;
    private int releasedAt = -1, arrivalTicks;
    int flightTicks(int tick) { return tick == releasedAt ? arrivalTicks : -1; }
    int releasedTarget(int tick) { return tick == releasedAt && focus != null ? focus.getId() : -1; }
    private boolean drawing, swapping;

    RangedSkill(MinecraftClient client, Motor motor, Perception perception, GuiHands gui) {
        this.client = client;
        this.motor = motor;
        this.perception = perception;
        this.gui = gui;
    }

    String status() { return status; }

    void reset() {
        forget();
        confirmed = attacks = 0;
        swapping = false;
        obstructed.clear();
        status = "";
    }

    private void forget() {
        interrupt();
        impact.clear();
        view.clear();
        focus = lastPart = null;
        lastPoint = null;
        motion = Vec3d.ZERO;
        blockedTicks = misses = 0;
    }

    void interrupt() {
        if (!drawing) return;
        drawing = false;
        var player = client.player;
        if (player != null && client.interactionManager != null && holdingBow(player)) {
            interruptUse(player, client.interactionManager);
        }
    }

    private static boolean holdingBow(ClientPlayerEntity player) {
        return player.isUsingItem() && player.getActiveHand() == Hand.MAIN_HAND && player.getActiveItem().isOf(Items.BOW);
    }

    /** Vanilla syncs a hotbar change before release. Switching away cancels the draw server-side. */
    static void interruptUse(ClientPlayerEntity player, ClientPlayerInteractionManager interactions) {
        if (holdingBow(player) && player.getMainHandStack().isOf(Items.BOW)) {
            var inv = player.getInventory();
            inv.selectedSlot = cancellationSlot(inv, inv.selectedSlot);
        }
        interactions.stopUsingItem(player);
    }

    void explosion(Vec3d pos, int tick) { impact.explosion(pos, tick); }

    static int cancellationSlot(Inventory inv, int selected) {
        int best = (selected + 1) % 9;
        double score = -1;
        for (int i = 0; i < 9; i++) {
            if (i == selected) continue;
            var stack = inv.getStack(i);
            double value = stack.isOf(Items.BOW) ? 0 : stack.isEmpty() ? 1.1 : Motor.weaponScore(stack);
            if (value > score) {
                best = i;
                score = value;
            }
        }
        return best;
    }

    /** One outstanding attack, tied to the same target until resolved or forgotten. */
    static final class Impact {
        private Vec3d crystal;
        private int arrival;
        private boolean pending, heard, vanished, deathFlight;

        void clear() { pending = heard = vanished = deathFlight = false; crystal = null; }

        void attack(int tick, double flight, Vec3d crystal) {
            clear();
            this.crystal = crystal;
            arrival = tick + (int) Math.ceil(flight);
            pending = true;
        }

        void explosion(Vec3d pos, int tick) {
            // Distant explosion audio can arrive well after removal. Keep no sound coordinates.
            if (pending && crystal != null && tick >= arrival - 4 && tick <= arrival + 54
                    && crystal.squaredDistanceTo(pos) <= 2.25) heard = true;
        }

        void sawDeathFlight(int tick) {
            // A flying dragon first retreats at one health. Wait for actual death, not the animation alone.
            if (pending && tick >= arrival - 4 && tick <= arrival + 16) deathFlight = true;
        }

        boolean confirmed(int tick, boolean dead, boolean removed) {
            if (!pending) return false;
            if (tick < arrival - 4) {
                if (dead || removed) clear();
                return false;
            }
            if (crystal == null) return dead && tick <= arrival + (deathFlight ? 200 : 16);
            if (removed && tick <= arrival + 12) vanished = true;
            return vanished && heard;
        }

        boolean waiting(int tick) { return pending && tick <= arrival + (deathFlight ? 200 : vanished ? 54 : 8); }
    }

    String tick(TaskRunner.Task task, ClientPlayerEntity player, ClientWorld world, int tick) {
        return tick(task, player, world, tick, null, null);
    }

    /** A loot hunt can borrow bow execution for one already sighted quarry.
     * The caller still owns its inventory baseline and the pickup receipt. */
    boolean shootQuarry(TaskRunner.Task task, LivingEntity quarry, ClientPlayerEntity player, ClientWorld world, int tick,
                        Encounter encounter) {
        if (quarry == null || !quarry.isAlive() || "encounter".equals(task.source()) && encounter == null
                || encounter != null && !encounter.permits(task, quarry, player, perception, tick)) {
            interrupt();
            return false;
        }
        if (focus != null && focus != quarry) reset();
        return tick(task, player, world, tick, quarry, encounter) == null;
    }

    private String tick(TaskRunner.Task task, ClientPlayerEntity player, ClientWorld world, int tick, LivingEntity quarry,
                        Encounter encounter) {
        String species = FoodRecovery.target(task);
        if (swapping && !gui.isBusy()) {
            swapping = false;
            boolean failed = gui.state() == GuiHands.State.FAILED;
            gui.acknowledgeDone();
            if (failed) return stop("could not move bow to hotbar");
        }
        if (focus != null && impact.confirmed(tick, focus instanceof LivingEntity mob && mob.isDead(), focus.isRemoved())) {
            confirmed++;
            forget();
            if (confirmed >= Math.max(1, task.count())) {
                status = "confirmed " + confirmed + " " + species + " defeated";
                return "completed";
            }
        }
        if (client.currentScreen != null || client.interactionManager == null || !player.isAlive()
                || player.getHealth() <= 6 || player.isOnFire() || player.isInLava() || player.isSubmergedInWater()) {
            return stop("unsafe stance for engaging " + species);
        }
        if (focus != null && tick - startedAt > 600) return stop("no decisive result against " + species);

        Aim aim = acquire(player, world, species, quarry);
        if (aim == null) {
            interrupt();
            if (quarry != null) return stop("no clear shot at " + species);
            if (focus == null) return stop(obstructed.isEmpty() ? "no visible " + species : "no safe clear shot at " + species);
            if (tick - seenAt <= 24 || impact.waiting(tick)) {
                // Extrapolate only from the last two witnessed positions, never the hidden entity.
                watch(player, lastPoint.add(motion.multiply(Math.min(8, tick - seenAt))), tick);
                status = "checking last sighting of " + species;
                return null;
            }
            forget();
            return stop("lost sight of " + species + "; no confirmed defeat");
        }
        if (focus == null) {
            focus = aim.owner;
            startedAt = tick;
        }
        motion = observedMotion(lastPart == aim.part ? lastPoint : null, aim.point, tick - seenAt, motion);
        lastPoint = aim.point;
        lastPart = aim.part;
        seenAt = tick;
        if (focus instanceof LivingEntity mob && mob.hurtTime > 0) misses = 0;
        if (focus instanceof EnderDragonEntity dragon && dragon.getPhaseManager().getCurrent().getType() == PhaseType.DYING) {
            impact.sawDeathFlight(tick);
            interrupt();
            watch(player, aim.point, tick);
            status = "watching the dragon's death flight";
            return null;
        }
        if (impact.waiting(tick)) {
            watch(player, aim.point, tick);
            status = "watching for impact on " + species;
            return null;
        }
        if (misses >= 4) return stop("repeated attacks without visible damage to " + species);
        if (focus instanceof CreeperEntity creeper && (creeper.getFuseSpeed() > 0 || creeper.squaredDistanceTo(player) <= 25)) {
            return stop("too close to draw safely against a creeper");
        }
        if (aim.melee) {
            interrupt();
            // Scoped bow work never turns into a different kind of strike.
            if (encounter != null) return stop("quarry entered melee range");
            if (focus instanceof LivingEntity mob && CombatWeapon.bystander(player, mob, perception, true)) {
                int safeSlot = CombatWeapon.singleTargetSlot(player.getInventory());
                if (safeSlot < 0) return stop("no safe single-target weapon for " + species);
                if (player.getInventory().selectedSlot != safeSlot) {
                    player.getInventory().selectedSlot = safeSlot;
                    status = "switching weapons to avoid a sweep";
                    return null;
                }
            } else motor.selectBestWeapon();
            Entity part = aim.part;
            if (client.crosshairTarget instanceof EntityHitResult hit && hit.getEntity() instanceof EnderDragonPart actual
                    && actual.owner == focus && player.canInteractWithEntityIn(actual.getBoundingBox(), 0)) part = actual;
            if (motor.attackEntity(part, .9f, false)) {
                blockedTicks = 0;
                impact.attack(tick, 0, null);
                attacks++;
                misses++;
            } else if (++blockedTicks > 45) {
                return stop("no reachable crosshair hit on " + species);
            }
            status = "striking " + species + " in reach";
            return null;
        }
        if (focus instanceof EndermanEntity || perched(focus)) return stop(species + " needs a melee stance within reach");
        if (!player.isOnGround()) {
            interrupt();
            status = "waiting for steady footing to shoot";
            return null;
        }
        return shoot(player, world, aim, species, tick, task, encounter);
    }

    private void watch(ClientPlayerEntity player, Vec3d point, int tick) {
        adjust(view.watch(tick, player.getYaw(), player.getPitch(), point.subtract(player.getEyePos())));
    }

    private void adjust(BowView.Turn turn) {
        if (turn == null) motor.holdView();
        else motor.lookAtAngles(turn.yaw(), turn.pitch(), Motor.LookMode.COMBAT);
    }

    private String shoot(ClientPlayerEntity player, ClientWorld world, Aim aim, String species, int tick,
                         TaskRunner.Task task, Encounter encounter) {
        int slot = motor.findHotbarItem(Items.BOW);
        if (slot < 0) {
            interrupt();
            if (GuiHands.countItem(player, Items.BOW) == 0) return stop("need a bow to reach " + species);
            swapping = gui.startHotbarSwap(stack -> stack.isOf(Items.BOW));
            if (!swapping) return stop("cannot equip bow");
            status = "moving bow to hotbar";
            return null;
        }
        var ammunition = player.getProjectileType(player.getInventory().getStack(slot));
        if (ammunition.isEmpty()) return stop("no arrows for " + species);
        if (encounter != null && (!ammunition.isOf(Items.ARROW)
                || !encounter.canShoot(task, focus.getId(), tick, GuiHands.countItem(player, Items.ARROW))))
            return stop("no authorized arrows");
        Vec3d movement = player.getMovement();
        var shot = BowShot.intercept(player.getEyePos(), new Vec3d(movement.x, 0, movement.z), aim.point, motion);
        if (shot == null) return obstructed("outside bow range");
        Box box = aim.part.getBoundingBox();
        double tolerance = .38 * Math.min(box.getLengthY(), Math.min(box.getLengthX(), box.getLengthZ()));
        adjust(view.draw(tick, holdingBow(player) ? player.getItemUseTime() : 0,
            player.getYaw(), player.getPitch(), shot, tolerance));
        if (player.isUsingItem() && !holdingBow(player)) {
            interrupt();
            status = "waiting for free hands";
            return null;
        }
        if (!holdingBow(player)) {
            if (!shot.clear(shot.direction(), (a, b) -> clearShot(player, world, a, b))) return obstructed("shot obstructed");
            player.getInventory().selectedSlot = slot;
            if (!client.interactionManager.interactItem(player, Hand.MAIN_HAND).isAccepted()) return stop("bow draw refused");
        }
        drawing = true;
        Vec3d look = player.getRotationVec(1);
        if (shot.ready(player.getItemUseTime(), look, tolerance)) {
            if (!shot.clear(look, (a, b) -> clearShot(player, world, a, b))) return obstructed("shot obstructed");
            if (!release(task, encounter, focus.getId(), tick, encounter == null ? 0 : GuiHands.countItem(player, Items.ARROW),
                    () -> holdingBow(player) && player.getMainHandStack().isOf(Items.BOW)
                        && player.getProjectileType(player.getMainHandStack()).isOf(Items.ARROW)
                        && encounter.permits(task, focus, player, perception, tick),
                    () -> client.interactionManager.stopUsingItem(player)))
                return stop("encounter changed before release");
            drawing = false;
            releasedAt = tick;
            arrivalTicks = (int) Math.ceil(shot.ticks());
            impact.attack(tick, shot.ticks(), focus instanceof EndCrystalEntity ? focus.getPos() : null);
            attacks++;
            misses++;
            blockedTicks = 0;
            status = "released arrow at " + species;
        } else {
            if (player.getItemUseTime() > 60) return stop("could not line up a safe shot at " + species);
            motor.requestHoldUse();
            status = "drawing bow and leading " + species;
        }
        return null;
    }

    /** Reserve at issue even when the inventory debit has not arrived yet.
     * A failed check leaves the draw to interruptUse, never to vanilla release. */
    static boolean release(TaskRunner.Task order, Encounter encounter, int entity, int tick, int carried,
                           java.util.function.BooleanSupplier live, Runnable fire) {
        if ("encounter".equals(order.source()) && encounter == null) return false;
        if (encounter != null && (!live.getAsBoolean() || !encounter.canShoot(order, entity, tick, carried))) return false;
        fire.run();
        if (encounter != null) encounter.released(tick, carried);
        return true;
    }

    private String obstructed(String reason) {
        interrupt();
        status = reason;
        if (++blockedTicks >= 10) {
            obstructed.add(focus.getId());
            forget();
        }
        return null;
    }

    private String stop(String reason) {
        interrupt();
        status = reason + "; " + confirmed + " confirmed";
        return confirmed > 0 || attacks > 0 ? "partial" : "blocked";
    }

    static Vec3d observedMotion(Vec3d previous, Vec3d point, int elapsed, Vec3d prior) {
        if (previous == null || elapsed != 1) return Vec3d.ZERO;
        Vec3d step = point.subtract(previous);
        if (step.lengthSquared() > 4) return Vec3d.ZERO; // teleport or a different exposed face
        return prior.lerp(step, .6);
    }

    private record Aim(Entity owner, Entity part, Vec3d point, boolean melee) {}

    private Aim acquire(ClientPlayerEntity player, ClientWorld world, String species, LivingEntity quarry) {
        List<? extends Entity> seen = species.equals("end_crystal") ? perception.visibleCrystals() : perception.visibleLiving();
        for (Entity entity : seen) {
            if (quarry != null && entity != quarry) continue;
            if (focus != null && entity != focus || obstructed.contains(entity.getId()) || !eligible(entity, player)
                    || !id(entity).equals(species)) continue;
            if (entity instanceof EndCrystalEntity && !safeCrystalDistance(entity.squaredDistanceTo(player))) {
                if (focus == null) obstructed.add(entity.getId());
                continue;
            }
            Aim aim = aim(player, world, entity);
            if (aim != null) return aim;
        }
        return null;
    }

    static boolean safeCrystalDistance(double squared) {
        // Power six can hurt entities twelve blocks away. Leave room for a step.
        return squared >= 13 * 13;
    }

    private static boolean eligible(Entity entity, ClientPlayerEntity player) {
        if (entity instanceof EndermanEntity enderman && !enderman.isAngry()) return false;
        return (entity instanceof MobEntity || entity instanceof EndCrystalEntity) && entity.isAlive()
            && !entity.isInvisibleTo(player) && !entity.isSpectator();
    }

    private static String id(Entity entity) { return Registries.ENTITY_TYPE.getId(entity.getType()).getPath(); }

    private static boolean perched(Entity entity) {
        return entity instanceof EnderDragonEntity dragon && dragon.getPhaseManager().getCurrent().isSittingOrHovering();
    }

    private static Aim aim(ClientPlayerEntity player, ClientWorld world, Entity owner) {
        if (!(owner instanceof EnderDragonEntity dragon)) return exposed(player, world, owner, owner);
        // The large parent box isn't hittable. Favor a reachable head, then a broad airborne body.
        Aim best = null;
        for (EnderDragonPart part : dragon.getBodyParts()) {
            Aim candidate = exposed(player, world, dragon, part);
            if (candidate == null) continue;
            if (candidate.melee && part == dragon.head) return candidate;
            if (best == null || candidate.melee && !best.melee
                    || candidate.melee == best.melee && part.getWidth() > best.part.getWidth()) best = candidate;
        }
        return best;
    }

    private static Aim exposed(ClientPlayerEntity player, ClientWorld world, Entity owner, Entity part) {
        if (!part.canHit()) return null;
        Box box = part.getBoundingBox();
        Vec3d eye = player.getEyePos(), point = box.getCenter();
        if (part != owner && player.getRotationVec(1).dotProduct(point.subtract(eye).normalize()) < .12) return null;
        if (!lineClear(player, world, eye, point)) {
            point = point.add(0, .32 * box.getLengthY(), 0);
            if (!lineClear(player, world, eye, point)) return null;
        }
        boolean melee = !(owner instanceof EndCrystalEntity) && !(owner instanceof CreeperEntity)
            && player.canInteractWithEntityIn(box, 0);
        return new Aim(owner, part, point, melee);
    }

    private static boolean lineClear(ClientPlayerEntity player, ClientWorld world, Vec3d from, Vec3d to) {
        return world.raycast(new RaycastContext(from, to, RaycastContext.ShapeType.COLLIDER,
            RaycastContext.FluidHandling.NONE, player)).getType() == HitResult.Type.MISS;
    }

    private boolean clearShot(ClientPlayerEntity player, ClientWorld world, Vec3d from, Vec3d to) {
        // The air trajectory isn't valid once the arrow enters water.
        if (world.raycast(new RaycastContext(from, to, RaycastContext.ShapeType.COLLIDER,
                RaycastContext.FluidHandling.ANY, player)).getType() != HitResult.Type.MISS) return false;
        for (LivingEntity other : perception.visibleLiving()) {
            if (other == focus || other == player) continue;
            if (other instanceof EnderDragonEntity dragon) {
                for (EnderDragonPart part : dragon.getBodyParts()) {
                    if (crosses(part.getBoundingBox(), from, to) && exposed(player, world, dragon, part) != null) return false;
                }
            } else if (other.canHit() && crosses(other.getBoundingBox(), from, to)) return false;
        }
        for (EndCrystalEntity other : perception.visibleCrystals()) {
            if (other != focus && crosses(other.getBoundingBox(), from, to)) return false;
        }
        return true;
    }

    static boolean crosses(Box box, Vec3d from, Vec3d to) {
        Box margin = box.expand(.3);
        return margin.contains(from) || margin.raycast(from, to).isPresent();
    }

    JsonArray targets(ClientPlayerEntity player) {
        var out = new JsonArray();
        if (client.world == null || player == null) return out;
        for (LivingEntity entity : perception.visibleLiving()) {
            if (entity instanceof EnderDragonEntity) summarize(out, player, entity);
        }
        for (EndCrystalEntity crystal : perception.visibleCrystals()) {
            if (out.size() >= 5) break;
            summarize(out, player, crystal);
        }
        var species = new HashSet<String>();
        for (LivingEntity entity : perception.visibleLiving()) {
            if (out.size() >= 10) break;
            if (entity instanceof Monster && !(entity instanceof EnderDragonEntity) && species.add(id(entity))) {
                summarize(out, player, entity);
            }
        }
        return out;
    }

    private void summarize(JsonArray out, ClientPlayerEntity player, Entity entity) {
        if (!eligible(entity, player)) return;
        Aim aim = aim(player, client.world, entity);
        if (aim == null) return;
        var obj = new JsonObject();
        BlockPos at = BlockPos.ofFloored(aim.point);
        obj.addProperty("target", id(entity));
        obj.addProperty("x", at.getX());
        obj.addProperty("y", at.getY());
        obj.addProperty("z", at.getZ());
        obj.addProperty("distance", Math.round(player.getEyePos().distanceTo(aim.point)));
        obj.addProperty("melee", aim.melee);
        if (entity instanceof EnderDragonEntity) obj.addProperty("perched", perched(entity));
        out.add(obj);
    }
}
