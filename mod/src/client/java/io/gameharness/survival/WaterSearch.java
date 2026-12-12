package io.gameharness.survival;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;

/** A flowing stream is a place to look upstream, never authority to scoop. */
final class WaterSearch {
    private final Set<BlockPos> rejected = new HashSet<>();
    private final MiningFace.Pursuit pursuit = new MiningFace.Pursuit();

    static boolean source(BlockState state) {
        return state != null && state.isOf(Blocks.WATER) && state.getFluidState().isStill();
    }

    BlockPos choose(BlockPos feet, BlockPos poured, Set<BlockPos> water, Function<BlockPos, BlockState> observed) {
        if (poured != null && poured.getSquaredDistance(feet) <= 48 * 48 && !rejected.contains(poured)) return poured;
        BlockPos best = null;
        double score = Double.POSITIVE_INFINITY;
        for (BlockPos pos : water) {
            double distance = pos.getSquaredDistance(feet);
            if (distance > 48 * 48 || rejected.contains(pos)) continue;
            BlockState state = observed.apply(pos);
            if (state == null || !state.isOf(Blocks.WATER)) continue;
            if (!source(state)) {
                if (distance > 16 * 16) continue;
                distance += 3000 - (pos.getY() - feet.getY()) * 8 - state.getFluidState().getLevel() * 4;
            }
            if (distance < score) {
                best = pos;
                score = distance;
            }
        }
        return best;
    }

    Pathfinder.Goal stance(BlockPos target, BlockPos feet, Predicate<BlockPos> dry) {
        return pursuit.advance(target, feet) ? pursuit.stance(target, false, dry) : null;
    }

    boolean changeBank(BlockPos feet) { return pursuit.anotherStance(feet); }
    boolean blocked(BlockPos pos) { return rejected.contains(pos); }
    boolean exhausted() { return !rejected.isEmpty(); }

    void reject(BlockPos pos) {
        rejected.add(pos);
        pursuit.reset();
    }

    void reset() {
        rejected.clear();
        pursuit.reset();
    }
}
