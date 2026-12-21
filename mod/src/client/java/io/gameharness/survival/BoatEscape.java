package io.gameharness.survival;

import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.entity.vehicle.AbstractBoatEntity;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/** The server handles a held sneak in tickRiding. Until then the rider's
 * apparent feet cell is not a block the player can safely start mining. */
final class BoatEscape {
    enum Action { NONE, WAIT, FACE, DISMOUNT }
    record Decision(Action action, float yaw) {}

    private int boat = -1;
    private int started;
    private boolean leaving;

    void reset() {
        boat = -1;
        leaving = false;
    }

    static boolean supported(AbstractBoatEntity boat, Perception sight) {
        if (boat.isTouchingWater() || boat.isOnGround()) return true;
        // The hull can be resting on the lip before the grounded flag arrives.
        return Math.abs(boat.getVelocity().y) < .04 && Math.abs(boat.getY() - Math.rint(boat.getY())) < .03
            && Perception.isSolidSupport(sight.getObserved(boat.getBlockPos().down()));
    }

    /** Vanilla first checks a point outside the hull in the passenger's
     * viewing direction. If no pose fits there it can use the hull center. */
    static BlockPos exit(Vec3d hullTop, double width, double riderWidth, float yaw) {
        double radius = (width * Math.sqrt(2) + riderWidth + 1e-5) / 2;
        double dx = -Math.sin(Math.toRadians(yaw)), dz = Math.cos(Math.toRadians(yaw));
        double scale = radius / Math.max(Math.abs(dx), Math.abs(dz));
        return BlockPos.ofFloored(hullTop.add(dx * scale, 0, dz * scale));
    }

    private static boolean landing(BlockPos p, Function<BlockPos, BlockState> sight) {
        for (int down = 0; down <= 1; down++) {
            BlockPos feet = p.down(down);
            if (!Pathfinder.dry(sight.apply(feet)) || !Pathfinder.dry(sight.apply(feet.up()))) return false;
            BlockState floor = sight.apply(feet.down());
            if (Perception.isSolidSupport(floor) || floor != null && floor.getFluidState().isIn(FluidTags.WATER)) return true;
        }
        return false;
    }

    private static boolean dangerous(BlockPos p, Function<BlockPos, BlockState> sight) {
        BlockState floor = sight.apply(p.down());
        return Perception.isHazardBlock(sight.apply(p)) || Perception.isHazardBlock(sight.apply(p.up()))
            || Perception.isHazardBlock(floor) || Pathfinder.dry(floor) && Perception.isHazardBlock(sight.apply(p.down(2)));
    }

    Decision decide(int tick, int vehicle, boolean embedded, boolean supported, Vec3d hullTop,
                    double width, double riderWidth, float yaw, float hullYaw, Function<BlockPos, BlockState> sight) {
        if (boat != vehicle || vehicle < 0) reset();
        if (vehicle < 0 || !embedded && boat < 0) return new Decision(Action.NONE, yaw);
        if (boat < 0) {
            boat = vehicle;
            started = tick;
        }
        // Never jump out mid-fall. Preserve the request through the landing.
        if (!supported) return new Decision(Action.WAIT, yaw);
        BlockPos current = exit(hullTop, width, riderWidth, yaw);
        boolean hazard = dangerous(current, sight);
        if (hazard || !leaving && tick - started < 6 && !landing(current, sight)) {
            float alternative = Float.NaN;
            for (int i = 1; i <= 12; i++) {
                for (int sign : new int[]{1, -1}) {
                    float aim = yaw + sign * i * 15;
                    if (Math.abs(MathHelper.wrapDegrees(aim - hullYaw)) > 100) continue;
                    BlockPos candidate = exit(hullTop, width, riderWidth, aim);
                    if (dangerous(candidate, sight)) continue;
                    if (landing(candidate, sight)) return new Decision(Action.FACE, aim);
                    if (Float.isNaN(alternative)) alternative = aim;
                }
            }
            if (hazard && !Float.isNaN(alternative)) return new Decision(Action.FACE, alternative);
        }
        // Don't stay embedded indefinitely waiting for a perfect camera angle.
        leaving = true;
        return new Decision(Action.DISMOUNT, yaw);
    }
}
