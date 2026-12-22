package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import net.minecraft.block.BlockState;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.EndermanEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;

/** One deliberate challenge, scoped to the physical hunt. No live mob is kept
 * across ticks. An empty sight line never authorizes a swing or a chase. */
final class EndermanHunt {
    enum Act { APPROACH, CENTER, PATCH, LOOK, HOLD, HIT, STOP }
    record Stance(boolean level, int holes, BlockPos panel) {
        boolean roof() { return level && holes == 0; }
    }

    private int id = -1;
    private int lastSeen;
    private int challengedAt = -100;
    private boolean challenged;
    private int guardedAt = -100;
    private int deathTick = -100;
    private Vec3d lastContact;
    private BlockPos attempt;
    private int attemptStarted;
    private int coverProgress = -100;
    private boolean triedBuild;
    Roof build;
    HuntPocket pocket;
    boolean triedPocket;

    static boolean ordered(TaskRunner.Task task) {
        return task != null && task.kind() == TaskRunner.TaskKind.HUNT_ENTITY
            && ("model".equals(task.source()) || "field".equals(task.source()))
            && FoodRecovery.target(task).equals("enderman");
    }

    // A calm sighting can inform the strategist without granting the
    // ranged skill, or an unrelated combat reflex, an attack target.
    static JsonObject calmSighting(ClientPlayerEntity player, Perception sight) {
        EndermanEntity nearest = null;
        double best = 56 * 56;
        for (var living : sight.visibleLiving()) {
            if (!(living instanceof EndermanEntity mob) || !mob.isAlive() || mob.isAngry()) continue;
            double distance = player.squaredDistanceTo(mob);
            if (distance > best) continue;
            nearest = mob;
            best = distance;
        }
        if (nearest == null) return null;
        var spot = new JsonObject();
        spot.addProperty("x", nearest.getBlockX());
        spot.addProperty("y", nearest.getBlockY());
        spot.addProperty("z", nearest.getBlockZ());
        spot.addProperty("distance", Math.ceil(Math.sqrt(best)));
        return spot;
    }

    void sight(int entity, boolean angry, int tick) {
        if (entity != id) challengedAt = guardedAt = deathTick = -100;
        if (entity != id || angry) {
            attempt = null;
            build = null;
            pocket = null;
            if (entity != id) coverProgress = -100;
        }
        id = entity;
        lastSeen = tick;
        // The entity's tracked anger can lag the interaction. Don't lose
        // the teleport wait to one last calm update after a strike.
        if (angry) challengedAt = tick;
        challenged = tick - challengedAt <= 6;
    }

    void struck(int entity) {
        if (entity == id) {
            challenged = true;
            challengedAt = lastSeen;
        }
    }

    boolean waiting(int tick) {
        if (deathTick >= 0) return false;
        return pocket != null && pocket.current(tick) || challenged && tick - guardedAt <= 80
            || (challenged || working(tick) || building(tick)) && tick - lastSeen <= 40;
    }

    void defeated(int entity, int tick, Vec3d position) {
        if (id != entity) return;
        deathTick = tick;
        lastContact = position;
        challenged = false;
    }

    Vec3d checkDrop(int tick) {
        return deathTick >= 0 && tick - deathTick <= 24 ? lastContact : null;
    }

    boolean building(int tick) {
        return build != null && build.current(tick) || pocket != null && pocket.current(tick) || tick - coverProgress <= 50;
    }

    boolean startRoof(TaskRunner.Task order, BlockPos feet, Vec3d target, Function<BlockPos, BlockState> seen,
                      Predicate<BlockPos> allowed, int blocks, int tick) {
        if (!ordered(order) || !"model".equals(order.source()) || triedBuild || challenged || id < 0
                || tick != lastSeen || blocks < 5) return false;
        build = Roof.plan(feet, target, seen, allowed, blocks, tick);
        triedBuild = build != null;
        return triedBuild;
    }

    void sheltered(int tick) {
        build = null;
        pocket = null;
        coverProgress = tick;
    }

    /** At the centre of a 3x3 roof a 0.6-wide attacker cannot stand within
     * its melee box. One slab of roof above the player alone won't do. A
     * solid side wall also excludes entry, a step down defeats the roof. */
    static Stance stance(BlockPos feet, Function<BlockPos, BlockState> seen, Predicate<BlockPos> reachable) {
        int holes = 0;
        BlockPos panel = null;
        boolean patchable = true;
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
            BlockPos cell = feet.add(x, 0, z);
            var head = seen.apply(cell.up());
            if ((x != 0 || z != 0) && full(head)) continue;
            if (!full(seen.apply(cell.down())) || !clear(seen.apply(cell)) || !clear(head))
                return new Stance(false, 0, null);
            var cap = cell.up(2);
            var roof = seen.apply(cap);
            if (full(roof)) continue;
            holes++;
            // Work inwards. Don't put a panel above the player before
            // securing the rim, it can hide the remaining support faces.
            if (patchable && (roof == null || !roof.isAir() || !reachable.test(cap))) patchable = false;
            if (patchable && (panel == null || panel.equals(feet.up(2)))) panel = cap;
        }
        return new Stance(true, holes, patchable ? panel : null);
    }

    /** Take the first step of a short level walk under a witnessed overhang.
     * The next tick checks the new tread before continuing. */
    static BlockPos nearby(BlockPos feet, Function<BlockPos, BlockState> seen) {
        if (!tread(feet, seen)) return null;
        for (int distance = 1; distance <= 3; distance++) {
            for (Direction side : Direction.Type.HORIZONTAL) {
                var at = feet.offset(side, distance);
                if (!full(seen.apply(at.up(2))) || !stance(at, seen, p -> false).roof()) continue;
                int step = 1;
                while (step < distance && tread(feet.offset(side, step), seen)) step++;
                if (step == distance) return feet.offset(side);
            }
        }
        return null;
    }

    private static boolean tread(BlockPos feet, Function<BlockPos, BlockState> seen) {
        return full(seen.apply(feet.down())) && clear(seen.apply(feet)) && clear(seen.apply(feet.up()));
    }

    /** A two-high roof can grow from an existing corner, or one post on a
     * witnessed floor. Stand opposite the support so each new face is
     * clickable from beneath. Close the panel directly overhead last. */
    static final class Roof {
        final BlockPos center, stand, post;
        final List<BlockPos> placements;
        private final int started;
        private int index, advanced, sentAt = -1, before, aimedAt = -1;
        private int jumped = -100, jumps;

        private Roof(BlockPos center, BlockPos stand, BlockPos post, List<BlockPos> placements, int tick) {
            this.center = center;
            this.stand = stand;
            this.post = post;
            this.placements = List.copyOf(placements);
            started = advanced = tick;
        }

        static Roof plan(BlockPos feet, Vec3d target, Function<BlockPos, BlockState> seen,
                         Predicate<BlockPos> allowed, int blocks, int tick) {
            var delta = target.subtract(Vec3d.ofBottomCenter(feet));
            double range = delta.horizontalLength();
            if (range < 6 || range > 16 || Math.abs(delta.y) > 1) return null;
            var panels = new ArrayList<BlockPos>();
            for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
                var cell = feet.add(x, 0, z);
                if (!tread(cell, seen) || !allowed.test(cell)) return null;
                var cap = cell.up(2);
                BlockState state = seen.apply(cap);
                if (full(state)) continue;
                if (state == null || !state.isAir() || !allowed.test(cap)) return null;
                panels.add(cap);
            }
            if (panels.isEmpty()) return null;
            Roof best = null;
            double score = Double.POSITIVE_INFINITY;
            for (int x : new int[]{-1, 1}) for (int z : new int[]{-1, 1}) {
                var post = feet.add(x, 0, z);
                var stand = feet.add(-x, 0, -z);
                var missing = new ArrayList<BlockPos>();
                if (panels.contains(post.up(2))) {
                    // The jump to reach the top face needs a clear ceiling.
                    // Keep the new post off the sight line to the quarry.
                    if (!panels.contains(stand.up(2)) || !seen.apply(post).isAir() || !seen.apply(post.up()).isAir()
                            || !allowed.test(post.up()) || Math.abs(x * delta.z - z * delta.x) < .8 * range)
                        continue;
                    missing.add(post);
                    missing.add(post.up());
                }
                // Prefer an existing support. Work toward the standing
                // corner and let the motor check each attachment ray.
                double cost = missing.size() + panels.size();
                if (cost + 4 > blocks) continue;
                double turn = 1 - (x * delta.x + z * delta.z) / (range * Math.sqrt(2));
                if (cost + turn >= score) continue;
                missing.addAll(panels);
                missing.sort(Comparator.comparingInt(post::getManhattanDistance));
                best = new Roof(feet, stand, post, missing, tick);
                score = cost + turn;
            }
            return best;
        }

        boolean current(int tick) { return tick - started <= 260 && tick - advanced <= 50; }
        BlockPos next() { return index == placements.size() ? null : placements.get(index); }
        boolean funded(int blocks) { return blocks >= placements.size() - index + 4; }
        boolean pending() { return sentAt != -1; }
        boolean aiming(int tick) { return aimedAt >= 0 && tick - aimedAt <= 28; }
        boolean aim(int tick, boolean visible) {
            if (aimedAt < 0 && visible) aimedAt = tick;
            return aiming(tick);
        }

        boolean jump(int tick) {
            if (tick - jumped < 12 || jumps >= 2) return false;
            jumped = tick;
            jumps++;
            return true;
        }

        void placed(int tick, int blocks) {
            sentAt = tick;
            before = blocks;
        }

        // A predicted click, an occupied cell and a paid placement give
        // different evidence. Never send a second click while settling.
        boolean observe(int tick, int blocks, BlockState state) {
            if (!pending()) return true;
            if (tick - sentAt > 12 || blocks < before - 1) return false;
            if (blocks == before - 1 && full(state)) {
                index++;
                sentAt = aimedAt = -1;
                advanced = tick;
            }
            return true;
        }
    }

    private static boolean full(BlockState state) {
        return Perception.isSolidSupport(state) && state.isFullCube(EmptyBlockView.INSTANCE, BlockPos.ORIGIN);
    }

    private static boolean clear(BlockState state) {
        return Perception.isPassable(state) && state.getFluidState().isEmpty();
    }

    static boolean disposable(ItemStack stack) {
        return Motor.isNonFlammableScaffoldItem(stack.getItem()) && Motor.isShelterBlock(stack);
    }

    record Supply(int slot, int count) {}

    static Supply supply(Inventory inventory) {
        return supply(inventory, item -> GuiHands.furnaceStock(inventory, item));
    }

    static Supply supply(Inventory inventory, ToIntFunction<Item> spare) {
        int slot = -1, blocks = 0, best = Integer.MAX_VALUE;
        var available = new HashMap<Item, Integer>();
        for (int i = 0; i < Math.min(36, inventory.size()); i++) {
            var stack = inventory.getStack(i);
            if (!disposable(stack)) continue;
            if (!available.containsKey(stack.getItem())) {
                int count = spare.applyAsInt(stack.getItem());
                available.put(stack.getItem(), count);
                blocks += count;
            }
            if (available.get(stack.getItem()) <= 0) continue;
            int rank = Motor.scaffoldDisposableRank(stack.getItem());
            if (i < 9 && rank < best) {
                best = rank;
                slot = i;
            }
        }
        return new Supply(slot, blocks);
    }

    /** Vanilla tests dot > 1 - .025 / distance. Leave a small aiming
     * margin so lining up one face does not invite a second attacker. */
    static boolean sameGaze(Vec3d eye, Vec3d target, Vec3d other) {
        Vec3d bystander = other.subtract(eye);
        return target.subtract(eye).normalize().dotProduct(bystander.normalize())
            > 1 - .04 / Math.max(.1, bystander.length());
    }

    static boolean canDraw(ClientPlayerEntity player, EndermanEntity target, Perception sight) {
        if (!LivingEntity.NOT_WEARING_GAZE_DISGUISE_PREDICATE.test(player) || !player.canSee(target)) return false;
        for (var other : sight.visibleLiving()) {
            if (other != target && other instanceof EndermanEntity && player.canSee(other)
                    && sameGaze(player.getEyePos(), target.getEyePos(), other.getEyePos())) return false;
        }
        return true;
    }

    boolean strike(ClientPlayerEntity player, EndermanEntity target, Perception sight, Motor motor) {
        int slot = CombatWeapon.challengeSlot(player.getInventory(),
            CombatWeapon.bystander(player, target, sight, true), target.isAngry());
        if (slot < 0 || slot != player.getInventory().selectedSlot) {
            if (slot >= 0) player.getInventory().selectedSlot = slot;
            faceBody(motor, target);
            return false;
        }
        if (!sight.visibleLiving().contains(target) || !motor.attackEntity(target, .96f, false)) return false;
        struck(target.getId());
        return true;
    }

    static boolean centered(Vec3d at) {
        return at.subtract(Vec3d.ofBottomCenter(BlockPos.ofFloored(at))).horizontalLengthSquared() <= .24 * .24;
    }

    /** Allow for a full fight. Axes wear twice per hit and a shield near
     * breaking cannot be counted on for even two blocked blows. */
    static Gear gear(Inventory inventory, float health, int hunger, int armor, ItemStack shield, boolean ready) {
        double weapon = 0;
        for (int i = 0; i < Math.min(9, inventory.size()); i++) {
            var stack = inventory.getStack(i);
            if (CombatWeapon.durable(stack))
                weapon = Math.max(weapon, Motor.weaponScore(stack));
        }
        return new Gear(health, hunger, armor, weapon,
            ready && shield.isOf(Items.SHIELD) && shield.getMaxDamage() - shield.getDamage() >= 16);
    }

    record Gear(float health, int hunger, int armor, double weapon, boolean shield) {
        boolean ready() { return health >= 14 && hunger > 6 && weapon >= 7; }
        boolean exposed() { return ready() && health >= 16 && weapon >= 8 && (shield || armor >= 14); }
    }

    static boolean opportunity(Gear gear, boolean covered, double distance, double elevation) {
        return gear.ready() && gear.health() >= 16 && gear.hunger() > 10 && (covered || gear.exposed())
            && distance <= 18 && Math.abs(elevation) <= 3;
    }

    static BlockPos nearbyQuarry(ClientPlayerEntity player, Perception sight, Predicate<BlockPos> safe) {
        var gear = gear(player.getInventory(), player.getHealth(), player.getHungerManager().getFoodLevel(),
            player.getArmor(), player.getOffHandStack(), Motor.isShieldReady(player));
        if (!gear.ready()) return null;
        var feet = player.getBlockPos();
        boolean covered = stance(feet, sight::getObserved, p -> false).roof();
        for (var living : sight.visibleLiving()) {
            double distance = player.distanceTo(living);
            if (distance > 18) break;
            if (!(living instanceof EndermanEntity target) || !target.isAlive() || target.isAngry()
                    || !opportunity(gear, covered, distance, living.getY() - player.getY())
                    || !safe.test(target.getBlockPos()) || !canDraw(player, target, sight)) continue;
            if (CombatWeapon.challengeSlot(player.getInventory(),
                    CombatWeapon.bystander(player, target, sight, true), false) >= 0)
                return target.getBlockPos();
        }
        return null;
    }

    Act choose(int tick, Gear gear, Stance stance, int blocks, boolean centered, boolean melee,
               double distance, boolean eyes, boolean angry) {
        // A teleport can move the mob to the far side of a cliff. Wait
        // for its return instead of walking out of a good fighting stance.
        if (angry) return melee ? Act.HIT : Act.HOLD;
        if (!gear.ready()) return Act.STOP;
        if (distance > 16 && !stance.roof()) return Act.APPROACH;
        if (!stance.level()) return melee ? Act.STOP : Act.APPROACH;
        if (stance.panel() != null && blocks >= stance.holes() + 4 && (melee || eyes && distance >= 6)) {
            if (!centered) return Act.CENTER;
            if (!stance.panel().equals(attempt)) {
                attempt = stance.panel();
                attemptStarted = tick;
            }
            if (working(tick)) return Act.PATCH;
        }
        // Don't recenter on every block of a continuing approach.
        if (!stance.roof() && !gear.exposed()) return distance > 7 ? Act.APPROACH : Act.STOP;
        if (!melee && !eyes) return stance.roof() ? Act.STOP : Act.APPROACH;
        if (!centered) return Act.CENTER;
        return melee ? Act.HIT : Act.LOOK;
    }

    boolean working(int tick) { return attempt != null && tick - attemptStarted < 28; }

    /** Looking up at the support can take the quarry out of view. Finish
     * only that face, never start another payment from a remembered mob. */
    boolean finishPanel(int tick, Stance stance, int blocks) {
        return working(tick) && attempt.equals(stance.panel()) && blocks >= stance.holes() + 4;
    }

    /** Only the matching attacker may hold the reflex at this stance. */
    boolean guard(int attacker, int tick, boolean occluded, Stance stance) {
        if (id == -1 || attacker != id || !stance.roof() || deathTick >= 0
                || tick - lastSeen > 40 && !waiting(tick) || occluded && !challenged) return false;
        // A brief teleport behind the corner post can outlast the first
        // look. A prediction must never extend the wait by itself.
        if (!occluded) guardedAt = tick;
        return true;
    }

    static void faceBody(Motor motor, EndermanEntity target) {
        motor.aimAtEntity(target, true);
    }
}
