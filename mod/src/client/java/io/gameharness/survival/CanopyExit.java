package io.gameharness.survival;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** Search a crown from a stable leaf. Opening a side window buys a look,
 * never permission to drop through it. */
final class CanopyExit {
    enum Action { CUT, LOOK, STEP }
    record Move(Action action, BlockPos cell) {}

    private final LedgeExit.Search shelf = new LedgeExit.Search();
    private final Set<BlockPos> tried = new HashSet<>();
    private BlockPos origin, from, edge;
    private int lastTick, started, opened;
    private boolean descending;

    void clear() {
        shelf.clear();
        tried.clear();
        origin = from = edge = null;
        descending = false;
    }

    boolean checking() { return edge != null; }
    boolean descending() { return descending; }

    Move next(BlockPos feet, double heading, int tick, float health, LedgeExit.Probe view,
              Predicate<BlockPos> canCut) {
        if (origin == null || tick - lastTick > 160 || origin.getSquaredDistance(feet) > 16 * 16) {
            clear();
            origin = feet;
        }
        lastTick = tick;
        if (view.at(feet.down()) != LedgeExit.Cell.LEAF) {
            clear();
            return null;
        }
        boolean confined = shelf.confined(feet, tick);
        if (edge != null && (!feet.equals(from) || tick - started > 45)) edge = null;
        if (edge != null) {
            var move = inspect(feet, tick, health, view, canCut);
            if (move != null) return move;
            edge = null;
        }
        if (!confined && !descending) return null;
        var lower = LedgeExit.choose(feet, heading, health, view, shelf::visited);
        if (lower != null) {
            shelf.issued(lower);
            descending = true;
            return new Move(Action.STEP, lower);
        }
        // Walkable connections on the same level used to exclude the entire
        // crown. Open an adjacent leaf only when the walk is repeating or already descending.
        Direction first = Direction.fromHorizontalDegrees((float) Math.toDegrees(heading) - 90);
        for (Direction side : new Direction[]{first, first.rotateYClockwise(),
                first.rotateYCounterclockwise(), first.getOpposite()}) {
            var next = feet.offset(side);
            var leaf = next.down();
            if (tried.contains(next) || view.at(next) != LedgeExit.Cell.OPEN
                    || view.at(next.up()) != LedgeExit.Cell.OPEN || view.at(leaf) != LedgeExit.Cell.LEAF
                    || !canCut.test(leaf)) continue;
            tried.add(next);
            edge = next;
            from = feet;
            started = tick;
            opened = -1;
            descending = true;
            return new Move(Action.CUT, leaf);
        }
        // No 1-3 block step or untried leaf window left: if healthy, step off a 4-5 block canopy edge onto witnessed ground.
        var drop = LedgeExit.canopyGroundDrop(feet, heading, health, view, shelf::visited);
        if (drop != null) {
            shelf.issued(drop);
            descending = true;
            return new Move(Action.STEP, drop);
        }
        return null;
    }

    private Move inspect(BlockPos feet, int tick, float health, LedgeExit.Probe view, Predicate<BlockPos> canCut) {
        if (view.at(edge) != LedgeExit.Cell.OPEN || view.at(edge.up()) != LedgeExit.Cell.OPEN) return null;
        if (view.at(edge.down()) == LedgeExit.Cell.LEAF && opened < 0 && canCut.test(edge.down()))
            return new Move(Action.CUT, edge.down());
        if (view.at(edge.down()) != LedgeExit.Cell.OPEN) return null;
        if (opened < 0) opened = tick;
        for (int drop = 1; drop <= 3; drop++) {
            var landing = edge.down(drop);
            if (LedgeExit.valid(feet, landing, health, view) && !shelf.visited(landing)) {
                edge = null;
                shelf.issued(landing);
                return new Move(Action.STEP, landing);
            }
        }
        if (tick - opened >= 6) {
            for (int drop = 4; drop <= 5; drop++) {
                var landing = edge.down(drop);
                if (LedgeExit.validCanopyDrop(feet, landing, health, view) && !shelf.visited(landing)) {
                    edge = null;
                    shelf.issued(landing);
                    return new Move(Action.STEP, landing);
                }
            }
        }
        return tick - opened < 12 ? new Move(Action.LOOK, edge.down(3)) : null;
    }
}
