package io.gameharness.survival;

import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.vehicle.AbstractBoatEntity;
import net.minecraft.item.Item;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** Reclaim the hull we just left, then let the landing controller take us
 * inland. Only the mounted position, crosshair and visible drops locate it. */
final class BoatRecovery {
    private final int hullId;
    private final Item type;
    private final BlockPos bank;
    private final double onward;
    private Vec3d hull, lastDrop;
    private int struck = -1, dipping = -1, dropId = -1, seenAt, contact = -1, strikes;
    private String status = "recovering the crossing boat";

    BoatRecovery(int hullId, Item type, Vec3d hull, BlockPos bank, double onward) {
        this.hullId = hullId;
        this.type = type;
        this.hull = hull;
        this.bank = bank;
        this.onward = onward;
    }

    String status() { return status; }
    boolean struck() { return struck >= 0; }

    enum Contact { STRIKE, SETTLE, STOP }

    static Contact returnContact(boolean permitted, int strikes, int ticksSinceHit) {
        if (!permitted) return Contact.STOP;
        if (strikes < 3) return Contact.STRIKE;
        // The hull can stay under the crosshair briefly after a paid hit.
        return ticksSinceHit < 10 ? Contact.SETTLE : Contact.STOP;
    }

    static Vec3d aim(Vec3d feet, Vec3d eye, Vec3d hull, double onward, Predicate<Vec3d> clear) {
        var first = BoatCrossing.recoveryAim(feet, hull, onward);
        if (clear.test(first)) return first;
        // A plant or the lip can mask the centre while leaving a corner
        // of the 1.375-wide hull exposed. Prefer the rim nearest the eyes.
        Vec3d best = null;
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
            var p = hull.add(.53 * x, .19, .53 * z);
            if ((best == null || p.squaredDistanceTo(eye) < best.squaredDistanceTo(eye)) && clear.test(p)) best = p;
        }
        return best;
    }

    static boolean softMask(BlockPos hit, BlockPos floor, Function<BlockPos, BlockState> seen,
                            Function<BlockPos, BlockState> live) {
        var plant = PlacementClearance.Cover.observed(hit, seen);
        if (plant == null) return false;
        var state = plant.state();
        if (!state.isOf(Blocks.SHORT_GRASS) && !state.isOf(Blocks.TALL_GRASS)
                && !state.isOf(Blocks.FERN) && !state.isOf(Blocks.LARGE_FERN)) return false;
        // A non-colliding tuft may overlap the player's feet. Neither its
        // support nor an unknown second half is part of this permission.
        for (BlockPos p : plant.contacts()) {
            var above = seen.apply(p.up());
            if (p.equals(floor) || seen.apply(p) != live.apply(p)
                    || above == null || above != live.apply(p.up()) || above.getBlock() instanceof FallingBlock
                    || !above.getFluidState().isEmpty()) return false;
        }
        return true;
    }

    private static BlockHitResult ray(ClientPlayerEntity player, Vec3d point) {
        return player.getWorld().raycast(new RaycastContext(player.getEyePos(), point,
            RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, player));
    }

    private boolean canClear(MinecraftClient client, Perception sight, BlockPos p) {
        var player = client.player;
        var obstacle = ray(player, hull);
        return obstacle.getType() == HitResult.Type.BLOCK && obstacle.getBlockPos().equals(p)
            && player.isOnGround() && !player.isTouchingWater() && !player.isOnFire() && !player.isInLava()
            && !sight.hasIncomingArrow() && sight.activeThreats(player).isEmpty()
            && softMask(p, player.supportingBlockPos.orElse(player.getBlockPos().down()),
                sight::getObserved, client.world::getBlockState);
    }

    record Reach(Vec3d point, boolean enterWater) {}

    /** A short side step or lean can collect a floating item while still
     * standing on the bank. Only wade where the exact way back is verified. */
    static Reach reach(Vec3d pos, Vec3d drop, BlockPos bank, double onward, boolean wet, ShoreExit.Probe probe) {
        if (bank == null || !ShoreExit.dry(bank, probe) || Math.abs(drop.y - bank.getY()) > 1
                || drop.subtract(Vec3d.ofBottomCenter(bank)).horizontalLengthSquared() > 3 * 3) return null;
        double d = drop.subtract(pos).horizontalLength();
        if (d <= 1 && Math.abs(pos.y - drop.y) < .6) return new Reach(null, false);
        if (!wet) {
            BlockPos feet = BlockPos.ofFloored(pos);
            if (!ShoreExit.dry(feet, probe) || feet.getSquaredDistance(bank) > 4) return null;
            Vec3d best = null;
            double gap = d;
            for (Direction side : Direction.Type.HORIZONTAL) {
                var p = feet.offset(side);
                if (!ShoreExit.dry(p, probe) || p.getSquaredDistance(bank) > 4) continue;
                var next = Vec3d.ofBottomCenter(p);
                double trial = drop.subtract(next).horizontalLength();
                if (trial + .35 < gap) {
                    best = next;
                    gap = trial;
                }
            }
            if (best != null) return new Reach(best, false);
            var edge = new Vec3d(MathHelper.clamp(drop.x, feet.getX() + .06, feet.getX() + .94), pos.y,
                MathHelper.clamp(drop.z, feet.getZ() + .06, feet.getZ() + .94));
            if (edge.squaredDistanceTo(pos) > .02 && drop.subtract(edge).horizontalLength() < 1.3)
                return new Reach(edge, false);
        }
        int level = bank.getY() - 1;
        if (d > 2.8 || !ShoreExit.breathable(BlockPos.ofFloored(drop.x, level, drop.z), probe)
                || !ShoreExit.continuation(bank, onward, probe)
                || !ShoreExit.clearLane(pos, drop, level, .3, false, probe)
                || !ShoreExit.clearLane(drop, Vec3d.ofBottomCenter(bank), level, .3, false, probe)) return null;
        return new Reach(drop, true);
    }

    static boolean safe(ClientPlayerEntity player, Perception sight) {
        return player.getHealth() > 10 && player.getAir() >= 240 && !player.isSubmergedInWater()
            && !player.isInLava() && !player.isOnFire() && !player.hasVehicle() && !player.isUsingItem()
            && player.hurtTime == 0 && !sight.hasIncomingArrow() && sight.activeThreats(player).isEmpty();
    }

    boolean tick(MinecraftClient client, Motor motor, Perception sight, ShoreExit.Probe probe, int tick, int age) {
        return tick(client, motor, sight, probe, tick, age, null);
    }

    /** A resumed return must revalidate the current order on each strike.
     * The short recovery beside a fresh dismount has no separate owner. */
    boolean tick(MinecraftClient client, Motor motor, Perception sight, ShoreExit.Probe probe, int tick, int age,
                 Predicate<AbstractBoatEntity> returnPermit) {
        var player = client.player;
        boolean wet = player.isTouchingWater();
        if (age >= 64 || player.squaredDistanceTo(hull) > 16 || !safe(player, sight)
                || wet && dipping < 0 || dipping >= 0 && tick - dipping >= 20
                || !InventoryTriage.canAccept(player.getInventory(), type.getDefaultStack(), false)) return false;
        if (wet) motor.requestJump();
        if (struck >= 0) for (var item : sight.visibleDrops()) {
            if (!item.isAlive() || !item.getStack().isOf(type) || item.squaredDistanceTo(hull) > 6
                    || dropId >= 0 && dropId != item.getId()) continue;
            lastDrop = item.getPos();
            dropId = item.getId();
            seenAt = tick;
            break;
        }
        if (lastDrop != null) {
            status = "collecting the dropped boat";
            if (tick - seenAt > 4) return false;
            if (tick != seenAt) {
                motor.lookAtPoint(lastDrop, Motor.LookMode.NORMAL);
                return true;
            }
            var step = reach(player.getPos(), lastDrop, bank, onward, wet, probe);
            if (step == null) return false;
            if (step.point() == null) {
                if (contact < 0) contact = tick;
                if (tick - contact >= 14) return false;
            } else {
                if (step.enterWater() && dipping < 0) dipping = tick;
                motor.moveToward(step.point(), false, wet, !step.enterWater(), false);
            }
            return true;
        }
        if (client.crosshairTarget instanceof EntityHitResult hit && hit.getEntity() instanceof AbstractBoatEntity boat
                && boat.getId() == hullId && !boat.hasPassengers() && player.canInteractWithEntity(boat, 0)) {
            if (returnPermit != null) {
                var action = returnContact(returnPermit.test(boat), strikes, tick - struck);
                if (action != Contact.STRIKE) return action == Contact.SETTLE;
            }
            hull = boat.getBoundingBox().getCenter();
            motor.selectBestWeapon();
            if (motor.attackEntity(boat, .85f, false, () -> boat.getId() == hullId && !boat.hasPassengers()
                    && player.canInteractWithEntity(boat, 0) && safe(player, sight)
                    && (returnPermit == null || returnPermit.test(boat)))) {
                struck = tick;
                strikes++;
            }
            return true;
        }
        if (struck >= 0 && tick - struck > 22 || struck < 0 && age >= 38) return false;
        Vec3d aim = aim(player.getPos(), player.getEyePos(), hull, onward,
            p -> ray(player, p).getType() == HitResult.Type.MISS);
        if (returnPermit == null && aim == null && struck < 0 && client.crosshairTarget instanceof BlockHitResult hit
                && hit.getType() == HitResult.Type.BLOCK && canClear(client, sight, hit.getBlockPos())) {
            BlockPos mask = hit.getBlockPos();
            status = "clearing grass in front of the boat";
            motor.mineGuarded(mask, () -> canClear(client, sight, mask));
            return true;
        }
        status = "recovering the crossing boat";
        if (age >= 5 && struck < 0 && player.isOnGround() && !wet && !player.horizontalCollision) {
            var closer = reach(player.getPos(), hull, bank, onward, false, probe);
            if (closer != null && !closer.enterWater() && closer.point() != null)
                motor.moveToward(closer.point(), false, false, true, false);
        }
        motor.lookAtPoint(aim == null ? hull : aim, Motor.LookMode.FINE);
        return true;
    }
}
