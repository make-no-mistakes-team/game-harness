package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.EndermanEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.AxeItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.SwordItem;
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
    private boolean challenged;
    private BlockPos attempt;
    private int attemptStarted;

    static boolean ordered(TaskRunner.Task task) {
        return task != null && task.kind() == TaskRunner.TaskKind.HUNT_ENTITY
            && ("model".equals(task.source()) || "encounter".equals(task.source()))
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
        if (entity != id || angry) attempt = null;
        id = entity;
        lastSeen = tick;
        challenged = angry;
    }

    void struck(int entity) {
        if (entity == id) challenged = true;
    }

    boolean waiting(int tick) {
        return (challenged || working(tick)) && tick - lastSeen <= 40;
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

    /** Step one tread back under a witnessed overhang. Unknown floor,
     * wall corners and remote roofs cannot authorize a movement key. */
    static BlockPos nearby(BlockPos feet, Function<BlockPos, BlockState> seen) {
        if (!full(seen.apply(feet.down())) || !clear(seen.apply(feet)) || !clear(seen.apply(feet.up())))
            return null;
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos neighbor = feet.offset(side);
            if (full(seen.apply(neighbor.up(2))) && stance(neighbor, seen, p -> false).roof()) return neighbor;
        }
        return null;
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
        int slot = -1, blocks = 0, best = Integer.MAX_VALUE;
        for (int i = 0; i < Math.min(36, inventory.size()); i++) {
            var stack = inventory.getStack(i);
            if (!disposable(stack)) continue;
            blocks += stack.getCount();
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

    boolean strike(ClientPlayerEntity player, EndermanEntity target, Perception sight, Motor motor,
                   java.util.function.BooleanSupplier permit) {
        motor.selectBestWeapon();
        if (player.getMainHandStack().getItem() instanceof SwordItem) {
            var sweep = target.getBoundingBox().expand(1, .25, 1);
            for (var other : sight.visibleLiving()) {
                if (other == target || other.squaredDistanceTo(player) >= 9
                        || !sweep.intersects(other.getBoundingBox())) continue;
                // Don't sweep a second mob into the fight.
                int axe = -1;
                for (int i = 0; i < 9; i++) {
                    if (player.getInventory().getStack(i).getItem() instanceof AxeItem) axe = i;
                }
                if (axe < 0) {
                    faceBody(motor, target);
                    return false;
                }
                player.getInventory().selectedSlot = axe;
                break;
            }
        }
        if (!motor.attackEntity(target, .96f, false, permit)) return false;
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
            if (stack.getMaxDamage() - stack.getDamage() >= (stack.getItem() instanceof AxeItem ? 14 : 10))
                weapon = Math.max(weapon, Motor.weaponScore(stack));
        }
        return new Gear(health, hunger, armor, weapon,
            ready && shield.isOf(Items.SHIELD) && shield.getMaxDamage() - shield.getDamage() >= 16);
    }

    record Gear(float health, int hunger, int armor, double weapon, boolean shield) {
        boolean ready() { return health >= 14 && hunger > 6 && weapon >= 7; }
        boolean exposed() { return ready() && health >= 16 && weapon >= 8 && (shield || armor >= 14); }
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
        return id != -1 && attacker == id && stance.roof() && tick - lastSeen <= 40
            && (!occluded || challenged);
    }

    static void faceBody(Motor motor, EndermanEntity target) {
        motor.lookAtPoint(target.getPos().add(0, target.getHeight() * .38, 0), Motor.LookMode.COMBAT);
    }
}
