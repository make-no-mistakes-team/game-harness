package io.gameharness.survival;

import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Reorient after transit and leave the field only onto a witnessed level tread. */
final class PortalArrival {
    private long started = -1;
    private long visible = -1;
    private BlockPos step;
    private BlockPos origin;

    void begin(long tick) {
        started = tick;
        visible = -1;
        step = origin = null;
    }

    void clear() { started = -1; }

    void rendered(long tick) {
        if (started >= 0 && visible < 0) visible = tick;
    }

    boolean active(long tick) {
        if (started < 0) return false;
        // Loading UI can outlive the dimension change. Do not stay here
        // indefinitely if the renderer never presents the new terrain.
        if (tick - started >= 80 || visible >= 0 && tick - visible >= 30) clear();
        return started >= 0;
    }

    String tick(ClientPlayerEntity player, Perception sight, Motor motor) {
        if (visible < 0 || !player.isOnGround() || player.isTouchingWater()) return "checking the portal landing";
        BlockPos feet = player.getBlockPos();
        if (origin == null) {
            step = choose(feet, player.getRotationVec(1), sight::getObserved);
            if (step != null) origin = feet;
        }
        if (step != null && (!feet.equals(origin) && !feet.equals(step) || !dry(step, sight::getObserved))) step = null;
        if (step != null) {
            var center = Vec3d.ofBottomCenter(step);
            if (player.getPos().subtract(center).horizontalLengthSquared() > .21 * .21) {
                motor.moveToward(center, false, false, true, true);
                return "stepping clear of the portal";
            }
            step = null;
        }
        return "checking surroundings after portal travel";
    }

    static BlockPos choose(BlockPos feet, Vec3d gaze, Function<BlockPos, BlockState> sight) {
        var cell = sight.apply(feet);
        if (cell == null || !cell.isOf(Blocks.NETHER_PORTAL)
                || !Perception.isSolidSupport(sight.apply(feet.down()))) return null;
        double best = Double.NEGATIVE_INFINITY;
        BlockPos target = null;
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos p = feet.offset(side);
            if (!dry(p, sight)) continue;
            double score = gaze.x * side.getOffsetX() + gaze.z * side.getOffsetZ();
            if (score > best) {
                target = p;
                best = score;
            }
        }
        return target;
    }

    private static boolean dry(BlockPos p, Function<BlockPos, BlockState> sight) {
        var low = sight.apply(p);
        var high = sight.apply(p.up());
        return low != null && high != null && low.isAir() && high.isAir()
            && Perception.isSolidSupport(sight.apply(p.down()));
    }
}
