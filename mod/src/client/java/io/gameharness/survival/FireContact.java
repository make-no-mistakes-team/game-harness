package io.gameharness.survival;

import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Burning can outlast contact. Move off a flame or put it out before
 * attempting to wait, eat or treat the remaining burn. */
final class FireContact {
    static boolean flame(BlockState state) {
        return state != null && (state.isOf(Blocks.FIRE) || state.isOf(Blocks.SOUL_FIRE));
    }

    static BlockPos touching(Box body, Function<BlockPos, BlockState> local) {
        // The trailing foot can clip a flame across a cell boundary while
        // the feet block itself contains air. Allow a small collision margin.
        Box near = body.expand(.015, 0, .015);
        for (BlockPos p : BlockPos.iterate(BlockPos.ofFloored(near.minX, near.minY + .001, near.minZ),
                BlockPos.ofFloored(near.maxX, near.maxY - .001, near.maxZ))) {
            if (flame(local.apply(p))) return p.toImmutable();
        }
        return null;
    }

    static BlockPos exit(Vec3d at, Function<BlockPos, BlockState> sight) {
        BlockPos feet = BlockPos.ofFloored(at);
        if (safe(feet, sight)) return feet;
        BlockPos best = null;
        double distance = Double.POSITIVE_INFINITY;
        for (var side : Direction.Type.HORIZONTAL) {
            BlockPos p = feet.offset(side);
            if (!safe(p, sight)) continue;
            double gap = Vec3d.ofBottomCenter(p).squaredDistanceTo(at);
            if (gap < distance) {
                best = p;
                distance = gap;
            }
        }
        return best;
    }

    /** A dry neighbor can still be unreachable. Give the stride a short
     * chance to move, then hold still long enough to acquire the flame. */
    static final class Escape {
        private BlockPos contact;
        private BlockPos destination;
        private int lastTick, movedAt, punchUntil;
        private double gap;

        BlockPos step(int tick, Vec3d at, BlockPos flame, Function<BlockPos, BlockState> sight) {
            if (tick != lastTick + 1 || !flame.equals(contact)) {
                contact = flame;
                destination = null;
                punchUntil = 0;
            }
            lastTick = tick;
            if (tick < punchUntil) return null;
            BlockPos step = exit(at, sight);
            if (step == null) {
                destination = null;
                return null;
            }
            double distance = Vec3d.ofBottomCenter(step).subtract(at).horizontalLength();
            if (!step.equals(destination) || distance < gap - .08) {
                destination = step;
                gap = distance;
                movedAt = tick;
            } else if (tick - movedAt >= 5) {
                punchUntil = tick + 16;
                destination = null;
                return null;
            }
            return step;
        }
    }

    private static boolean safe(BlockPos p, Function<BlockPos, BlockState> sight) {
        return Perception.isSolidSupport(sight.apply(p.down())) && Pathfinder.dry(sight.apply(p))
            && Pathfinder.dry(sight.apply(p.up()));
    }

    static Vec3d contact(BlockPos pos) {
        // Ordinary floor fire has a one-pixel-high target outline.
        return Vec3d.ofBottomCenter(pos).add(0, .03125, 0);
    }
}
