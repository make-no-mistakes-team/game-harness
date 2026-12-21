package io.gameharness.survival;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.EmptyBlockView;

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

    /** A furnace can plug the second cell of a narrow passage, too. Keep
     * a dry way through the placement area, including bends and stairs.
     * A one-step side pocket cannot replace a witnessed longer retreat. */
    static boolean leavesExit(BlockPos feet, BlockPos site, Function<BlockPos, BlockState> checked) {
        var cell = checked.apply(site);
        if (cell == null || !cell.isAir() || !Perception.isSolidSupport(checked.apply(feet.down()))
                || !Pathfinder.dry(checked.apply(feet)) || !Pathfinder.dry(checked.apply(feet.up()))) return false;
        boolean adjacent = false, onward = false;
        for (var side : Direction.Type.HORIZONTAL) {
            var first = tread(feet, side, checked);
            if (first == null) continue;
            boolean available = !blocks(feet, first, site);
            adjacent |= available;
            for (var turn : Direction.Type.HORIZONTAL) {
                if (turn == side.getOpposite()) continue;
                var second = tread(first, turn, checked);
                if (second == null) continue;
                onward = true;
                if (available && !blocks(first, second, site)) return true;
            }
        }
        // With only one witnessed step, keep its possible continuation
        // clear as well. A side alcove right beside us is still usable.
        return adjacent && !onward && feet.getManhattanDistance(site.withY(feet.getY())) == 1;
    }

    private static BlockPos tread(BlockPos from, Direction side, Function<BlockPos, BlockState> checked) {
        var column = from.offset(side);
        for (int dy = -1; dy <= 1; dy++) {
            var to = column.up(dy);
            var floor = checked.apply(to.down());
            if (Perception.isSolidSupport(floor) && floor.isFullCube(EmptyBlockView.INSTANCE, to.down())
                    && Pathfinder.dry(checked.apply(to)) && Pathfinder.dry(checked.apply(to.up()))
                    && (dy == 0 || Pathfinder.dry(checked.apply((dy < 0 ? to : from).up(2))))) return to;
        }
        return null;
    }

    private static boolean blocks(BlockPos from, BlockPos to, BlockPos site) {
        return site.equals(to) || site.equals(to.up())
            || from.getY() != to.getY() && site.equals((from.getY() < to.getY() ? from : to).up(2));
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
