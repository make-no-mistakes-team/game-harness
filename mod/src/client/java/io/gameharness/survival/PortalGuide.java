package io.gameharness.survival;

import io.gameharness.survival.PortalCaster.Stage;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.item.Item;
import net.minecraft.util.math.BlockPos;

/** Guide obligations belong to the geometry, even when a once-confirmed block disappears. */
final class PortalGuide {
    /** The arm is placed only after crossing the threshold. A live safety
     * veto here can request inspection, never identify a new resource. */
    static BlockPos missing(ShoreWaterfall guide, Stage stage, Function<BlockPos, BlockState> read) {
        if (stage != Stage.CROSS_THRESHOLD && stage != Stage.FEED_WATERFALL && stage != Stage.CAST_WATERFALL)
            return null;
        for (var p : guide.supports()) {
            if (stage != Stage.CAST_WATERFALL && p.equals(guide.arm())) continue;
            if (!ShoreWaterfall.solid(read.apply(p), p)) return p;
        }
        return null;
    }

    /** An interrupted recovery can still distinguish a completed frame
     * from a guide repair, using the original pour receipts. */
    static Stage afterWater(ShoreWaterfall guide, java.util.Set<BlockPos> poured) {
        return poured.containsAll(guide.upper()) ? Stage.DRAIN_INTERIOR : Stage.WATERFALL_SUPPORTS;
    }

    /** Vanilla can predict the block for one tick before rolling the click back. */
    static final class Placement {
        private int lastTick;
        private int samples;

        void reset() { samples = 0; }

        boolean confirmed(int tick, BlockPos target, Item expected, BlockState placed, int before, int now) {
            if (!BlockRepair.confirmed(expected, placed) || !ShoreWaterfall.solid(placed, target)
                    || now != before - 1) {
                reset();
                return false;
            }
            samples = lastTick + 1 == tick ? samples + 1 : 1;
            lastTick = tick;
            return samples >= 3;
        }
    }
}
