package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.FallingBlock;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** A stationary look through the wall immediately above a witnessed source.
 * Walking through this opening would mean walking into the pool. */
final class BankWindow {
    record View(BlockPos feet, BlockPos source, BlockPos exit) {
        BlockPos head() { return source.up(2); }

        BlockPos cut(Function<BlockPos, BlockState> cells) {
            if (!Pathfinder.dry(cells.apply(head()))) return head();
            if (!Pathfinder.dry(cells.apply(source.up()))) return source.up();
            return null;
        }

        private boolean safeTread(BlockPos stand, Function<BlockPos, BlockState> cells) {
            return Perception.isSolidSupport(cells.apply(stand.down()))
                && Pathfinder.dry(cells.apply(stand)) && Pathfinder.dry(cells.apply(stand.up()))
                && LavaBreach.threat(stand, cells, false) == null;
        }

        boolean safe(LavaBreach.Sight cells) {
            if (!feet.equals(cells.feet()) || !safeTread(feet, cells) || !safeTread(exit, cells)) return false;
            BlockState pool = cells.apply(source);
            if (pool == null || !pool.getFluidState().isIn(FluidTags.LAVA) || !pool.getFluidState().isStill())
                return false;
            for (BlockPos p : new BlockPos[]{head(), source.up()}) {
                BlockState state = cells.apply(p);
                if (state == null || !Pathfinder.dry(state) && !TaskRunner.disposableWall(state)
                        || LavaBreach.exposes(feet, p, feet.down(), cells, true, false)) return false;
            }
            var roof = cells.apply(head().up());
            return roof != null && !(roof.getBlock() instanceof FallingBlock) && !roof.hasBlockEntity()
                && roof.getFluidState().isEmpty();
        }
    }

    private View view;
    private final ArrayDeque<BlockPos> attempted = new ArrayDeque<>();
    private int spent, looks, last;

    void clear() {
        view = null;
        attempted.clear();
    }

    private boolean tried(BlockPos source) {
        int near = 0;
        for (var p : attempted) {
            if (p.equals(source)) return true;
            if (source.getSquaredDistance(p) <= 16 && ++near >= 2) return true;
        }
        return false;
    }

    View find(Perception sight, BlockPos feet) {
        if (sight.observedLava().isEmpty()) return null;
        var known = new LavaBreach.Sight(feet, sight::getObserved, sight::getObserved);
        for (var side : Direction.Type.HORIZONTAL) {
            BlockPos source = feet.down().offset(side);
            if (!LavaSurvey.source(sight, source) || tried(source)) continue;
            var candidate = new View(feet, source, feet.offset(side.getOpposite()));
            if (candidate.cut(sight::getObserved) != null && candidate.safe(known)) return candidate;
        }
        return null;
    }

    View next(Perception sight, BlockPos feet, int tick) {
        if (view != null && (!view.feet().equals(feet) || tick - last > 80 || ++spent > 120 || looks >= LavaSearch.LOOK_TICKS))
            view = null;
        last = tick;
        if (view == null) {
            view = find(sight, feet);
            if (view != null) {
                if (attempted.size() >= 32) attempted.removeFirst();
                attempted.addLast(view.source());
                spent = looks = 0;
            }
        }
        return view;
    }

    void reject() { view = null; }
    void looked() { looks++; }
    int phase() { return looks; }
    boolean owns(View candidate) { return view == candidate; }
}
