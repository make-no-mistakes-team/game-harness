package io.gameharness.survival;

import net.minecraft.util.math.BlockPos;

/** A disappearing entity or block is not proof of collection. Track the last
 * witnessed drop through the pickup delay, brief occlusion and stack merges. */
final class PickupClaim {
    enum Result { APPROACH, WAIT, COLLECTED, EXPIRED }
    private final int before;
    private final int started;
    private BlockPos target;
    private int seen;

    PickupClaim(BlockPos pos, int count, int tick) {
        before = count;
        started = seen = tick;
        target = pos.toImmutable();
    }

    BlockPos target() { return target; }

    Result observe(int tick, int carried, BlockPos visible, boolean withinPickup) {
        if (carried > before) return Result.COLLECTED;
        if (visible != null) {
            seen = tick;
            target = visible.toImmutable();
        }
        if (tick - started > 90 || tick - seen > 30) return Result.EXPIRED;
        return withinPickup ? Result.WAIT : Result.APPROACH;
    }
}
