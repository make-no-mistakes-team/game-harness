package io.gameharness.survival;

import java.util.HashSet;
import java.util.Set;
import net.minecraft.util.math.BlockPos;

/** A placement attempt belongs to the physical workspace, not a particular plan ID. */
final class WorkstationPlacement {
    private static final int AIM_TICKS = 32;
    private static final int WORK_TICKS = 120;
    private static final int RETRY_TICKS = 200;
    private final Set<BlockPos> rejected = new HashSet<>();
    private BlockPos origin, target;
    private int aimTicks, workTicks, lastAttempt, retryAt;

    static boolean inDescent(BlockPos feet, BlockPos site, int dx, int dz) {
        int x = site.getX() - feet.getX(), z = site.getZ() - feet.getZ();
        return x * dx + z * dz > 0 && x * dz == z * dx;
    }

    void reset() {
        origin = target = null;
        aimTicks = workTicks = retryAt = 0;
        rejected.clear();
    }

    // Count only actual placement work. GUI, combat and paid furnace time don't spend this budget.
    boolean begin(BlockPos feet, int tick) {
        if (origin != null && (!feet.equals(origin) || (retryAt != 0 ? tick >= retryAt : tick - lastAttempt >= RETRY_TICKS))) reset();
        if (retryAt != 0) return false;
        if (origin == null) origin = feet.toImmutable();
        lastAttempt = tick;
        if (target != null && aimTicks >= AIM_TICKS) reject();
        if (++workTicks > WORK_TICKS) {
            retryAt = tick + RETRY_TICKS;
            return false;
        }
        return true;
    }

    BlockPos target() { return target; }
    boolean excluded(BlockPos pos) { return rejected.contains(pos); }

    void aim(BlockPos pos) {
        if (!pos.equals(target)) {
            target = pos.toImmutable();
            aimTicks = 0;
        }
        aimTicks++;
    }

    void reject() {
        if (target != null) rejected.add(target);
        target = null;
        aimTicks = 0;
    }
}
