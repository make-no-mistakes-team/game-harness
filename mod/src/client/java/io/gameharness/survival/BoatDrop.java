package io.gameharness.survival;

import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/** A boat is 1.375 blocks wide. Its own collision test excludes the seated rider.
 * Require space for both along the launch, lip and first landing columns. */
final class BoatDrop {
    private BoatDrop() {}

    static BlockPos stance(SafeDescent.Overlook edge) {
        return edge.takeoffPos().offset(edge.dropDir().getOpposite(), 2);
    }

    static boolean clear(SafeDescent.Overlook edge, Function<BlockPos, BlockState> sight) {
        if (edge == null || !edge.floorObserved() || edge.landingHazard() || edge.landingLava()
                || edge.dropDepth() < 4 || edge.dropDepth() > 48
                || edge.landingY() != edge.takeoffPos().getY() - edge.dropDepth()) return false;
        BlockPos lip = edge.takeoffPos();
        Direction forward = edge.dropDir(), across = forward.rotateYClockwise();
        if (!lip.offset(forward).equals(edge.dropCol())) return false;
        for (int along = -2; along <= 3; along++) {
            int radius = along == -2 ? 0 : 1;
            for (int side = -radius; side <= radius; side++) {
                BlockPos lane = lip.offset(forward, along).offset(across, side);
                int depth = along <= 0 ? 0 : edge.dropDepth();
                for (int dy = 0; dy >= -depth; dy--) {
                    if (!Pathfinder.dry(sight.apply(lane.up(dy)))) return false;
                }
                if (!Pathfinder.dry(sight.apply(lane.up())) || !Pathfinder.dry(sight.apply(lane.up(2)))) return false;
                if (along <= 0 && side != 0) continue;
                BlockState floor = sight.apply(lane.down(depth + 1));
                if (along > 0 && edge.landingSurface() == SafeDescent.LandingSurface.WATER) {
                    if (floor == null || !floor.getFluidState().isIn(FluidTags.WATER) || floor.blocksMovement()) return false;
                } else if (LedgeExit.cell(floor) != LedgeExit.Cell.GROUND) return false;
            }
        }
        return true;
    }

    static boolean aligned(SafeDescent.Overlook edge, Vec3d position, boolean grounded) {
        return grounded && Vec3d.ofBottomCenter(stance(edge)).squaredDistanceTo(position) <= .22 * .22;
    }

    static boolean onCourse(SafeDescent.Overlook edge, Vec3d hull) {
        Vec3d offset = hull.subtract(Vec3d.ofBottomCenter(edge.takeoffPos()));
        Direction dir = edge.dropDir();
        double forward = offset.x * dir.getOffsetX() + offset.z * dir.getOffsetZ();
        double side = offset.x * dir.getOffsetZ() - offset.z * dir.getOffsetX();
        return forward >= -.3 && forward <= 2.8 && Math.abs(side) <= .8;
    }

    static boolean landed(int startY, double y, boolean supported) {
        return supported && y <= startY - 4.0;
    }

    static boolean launch(SafeDescent.Overlook edge, Vec3d pos, boolean grounded, float yaw, BlockHitResult hit,
                          Function<BlockPos, BlockState> sight) {
        return aligned(edge, pos, grounded) && Math.abs(MathHelper.wrapDegrees(yaw - edge.dropDir().getPositiveHorizontalDegrees())) < 8
            && BoatCrossing.matchesTop(hit, edge.takeoffPos().down())
            && hit.getPos().squaredDistanceTo(Vec3d.ofBottomCenter(edge.takeoffPos())) <= .13 * .13
            && clear(edge, sight);
    }
}
