package io.gameharness.survival;

import java.util.ArrayDeque;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** A search tunnel earns progress by opening a face. Reaching the far
 * end of a gallery through its parallel neighbour is travel, not mining. */
final class BranchMine {
    private static final int RANGE = 10;
    private static final int MAX_MISSES = 4;
    private record Failure(BlockPos from, Direction direction, int tick) {}
    private final ArrayDeque<Failure> failures = new ArrayDeque<>();
    private BlockPos origin;
    private Leg current;
    private Direction heading;
    private int level, last, dryWalks, lastAdvance, steps;
    private double nearest;
    private Pathfinder.Plan advancing;
    private boolean opened;

    record Leg(BlockPos from, Direction heading, BlockPos end) implements Pathfinder.Goal {
        int along(int x, int z) {
            return (x - from.getX()) * heading.getOffsetX() + (z - from.getZ()) * heading.getOffsetZ();
        }

        private int across(BlockPos p) {
            return (p.getX() - from.getX()) * heading.getOffsetZ() - (p.getZ() - from.getZ()) * heading.getOffsetX();
        }

        boolean contains(BlockPos p) {
            int length = along(end.getX(), end.getZ());
            int at = along(p.getX(), p.getZ());
            return at >= 0 && at <= length && Math.abs(across(p)) <= 1
                && p.getY() >= Math.min(from.getY(), end.getY())
                && p.getY() <= Math.max(from.getY(), end.getY());
        }

        @Override public boolean isSatisfied(int x, int y, int z) {
            return x == end.getX() && y == end.getY() && z == end.getZ();
        }

        @Override public double heuristic(int x, int y, int z) {
            return Pathfinder.ticksEstimate(x, y, z, end.getX(), end.getY(), end.getZ());
        }

        @Override public boolean allowsStep(Pathfinder.Step step) {
            // The work is opening this strip, not reaching a remote point.
            // Rejoin after displacement, but don't leave it to run along a
            // parallel passage. Natural drops need a separate inspection.
            return contains(step.to()) && step.toPlace().isEmpty() && across(step.to()) == 0
                && step.kind() != Pathfinder.MoveKind.SWIM && step.kind() != Pathfinder.MoveKind.DROP
                && step.kind() != Pathfinder.MoveKind.DIG_DOWN
                && along(step.to().getX(), step.to().getZ()) >= along(step.from().getX(), step.from().getZ());
        }
    }

    void reset() {
        origin = null;
        current = null;
        heading = null;
        advancing = null;
        failures.clear();
        dryWalks = 0;
    }

    void failed(int tick) {
        if (current != null) {
            failures.addLast(new Failure(current.from(), current.heading(), tick));
            if (failures.size() > 16) failures.removeFirst();
        }
        current = null;
    }

    Leg current() { return current; }

    void following(Pathfinder.Plan plan) { advancing = plan; }

    void cut(Pathfinder.Plan route, BlockPos broken) {
        if (opened || broken == null || route == null || route != advancing || current == null) return;
        for (var step : route.steps()) {
            if (step.toBreak().contains(broken) && current.allowsStep(step)) {
                opened = true;
                break;
            }
        }
    }

    int emptyLegs() { return dryWalks; }

    /** Called only for a blind search that already owns movement.
     * A replan, a meal or a replacement pick doesn't buy a fresh trial. */
    Leg next(Perception sight, BlockPos feet, int y, Direction preferred, int tick) {
        if (origin == null || tick - last > 2400 || Math.abs(level - y) > 3
                || feet.getSquaredDistance(origin) > 96 * 96) {
            reset();
            origin = feet.toImmutable();
            level = y;
        }
        last = tick;
        steps++;
        if (current != null) {
            double distance = feet.getSquaredDistance(current.end());
            if (distance == 0) {
                if (opened) {
                    heading = current.heading();
                    dryWalks = 0;
                } else dryWalks++;
                current = null;
            } else if (!current.contains(feet)) {
                current = null;
            } else if (distance < nearest) {
                nearest = distance;
                lastAdvance = steps;
            } else if (steps - lastAdvance > 140) failed(tick);
        }
        if (current != null) return current;
        while (!failures.isEmpty() && tick - failures.getFirst().tick() > 600) failures.removeFirst();
        if (failures.size() >= MAX_MISSES && failures.stream().filter(f ->
                f.from().getSquaredDistance(feet) <= 16).count() >= MAX_MISSES) return null;
        int target = TaskRunner.branchWaypointY(feet.getY(), y, false, false);
        double best = Double.NEGATIVE_INFINITY;
        for (var dir : Direction.Type.HORIZONTAL) {
            if (failures.stream().anyMatch(f -> f.direction() == dir && f.from().getSquaredDistance(feet) <= 16)) continue;
            int open = 0, length = 0, beside = 0;
            for (int i = 1; i <= RANGE; ++i) {
                var cell = feet.offset(dir, i).withY(feet.getY() + Math.clamp(target - feet.getY(), -i, i));
                if (!LavaSearch.safeColumn(sight, cell) || blocked(sight, cell) || blocked(sight, cell.up())) break;
                if (Pathfinder.dry(sight.getObserved(cell)) && Pathfinder.dry(sight.getObserved(cell.up()))) open++;
                if (LavaSurvey.tread(sight, cell.offset(dir.rotateYClockwise()))
                        || LavaSurvey.tread(sight, cell.offset(dir.rotateYCounterclockwise()))) beside++;
                length++;
            }
            if (length <= open || length < Math.abs(target - feet.getY()) || dryWalks >= 2 && open > 1) continue;
            var end = feet.offset(dir, length).withY(target);
            // Prefer a fresh run of rock, particularly near the return
            // route. A useful cue can break ties, never reopen a dry loop.
            // A parallel cut one block from a known tunnel merely widens
            // its wall. Crossings are useful; long stretches duplicate the
            // previous view and listening area. Still allow the sole way on.
            double score = length - open * 2 - Math.max(0, beside - 2)
                + (dir == preferred ? 1 : 0) + (dir == heading ? 2 : 0)
                - Math.max(0, Math.sqrt(origin.getSquaredDistance(end)) - 40) * .45;
            if (score > best) {
                best = score;
                current = new Leg(feet.toImmutable(), dir, end);
            }
        }
        if (current != null) {
            nearest = feet.getSquaredDistance(current.end());
            advancing = null;
            opened = false;
            lastAdvance = steps;
        }
        return current;
    }

    private static boolean blocked(Perception sight, BlockPos cut) {
        BlockState state = sight.getObserved(cut);
        if (Pathfinder.dry(state)) return false;
        return Pathfinder.protectedBlock(state) || Perception.isUnbreakable(state)
            || Pathfinder.risksMelt(state, false)
            || sight.isNearKnownFluidAboveOrSide(cut.getX(), cut.getY(), cut.getZ());
    }
}
