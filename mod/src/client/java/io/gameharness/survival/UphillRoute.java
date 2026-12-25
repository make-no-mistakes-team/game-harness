package io.gameharness.survival;

import java.util.List;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.EmptyBlockView;

/** A short, reversible climb towards a requested elevation. Only the caller
 * can decide whether a high landmark or a bearing warrants a climb. */
final class UphillRoute {
    private static final Pathfinder.Options WALK =
        new Pathfinder.Options(false, true, false, false, false, true, 0, 0);
    private static final Pathfinder.Options CUT = Pathfinder.Options.mining(0, false, true);
    private Pathfinder.Plan active;
    private BlockState missingPick;

    boolean owns(Pathfinder.Plan plan) { return plan != null && plan == active; }
    BlockState missingPick() { return missingPick; }

    static boolean highLandmark(BlockPos feet, BlockPos target, double range) {
        int rise = target.getY() - feet.getY();
        return rise >= 6 && rise > range
            && Math.hypot(target.getX() - feet.getX(), target.getZ() - feet.getZ()) <= Math.max(12, rise);
    }

    Pathfinder.Plan plan(Pathfinder paths, Perception sight, ClientPlayerEntity player, BlockPos feet,
                         int targetY, double dx, double dz, boolean allowCuts, Predicate<BlockPos> safe) {
        active = null;
        missingPick = null;
        if (targetY <= feet.getY() || !LavaSurvey.tread(sight, feet)) return null;
        double length = Math.hypot(dx, dz);
        double east = length == 0 ? 0 : dx / length, south = length == 0 ? 0 : dz / length;
        var goal = new Rise(sight, feet, Math.min(targetY, feet.getY() + 3), east, south, safe);
        var walk = paths.search(sight, player, feet, goal, WALK);
        // Stop on a higher landing. A partial A* route may otherwise keep
        // following a horizontal shelf after its last step up.
        var steps = walk.steps();
        for (int i = Math.min(steps.size(), 10) - 1; i >= 0; --i) {
            if (steps.get(i).kind() != Pathfinder.MoveKind.STEP_UP) continue;
            active = new Pathfinder.Plan(List.copyOf(steps.subList(0, i + 1)), true, steps.get(i).to(), true);
            return active;
        }
        if (!allowCuts) return null;

        // Reobserve the next riser after landing. The pre-cut map cannot
        // establish support for a second cut or a turn back over this stair.
        var first = new Rise(sight, feet, feet.getY() + 1, east, south, safe);
        var stair = paths.search(sight, player, feet, first, CUT);
        if (stair.complete() && stair.steps().size() <= 10) active = stair;
        else if (!Pathfinder.hasSuitableHotbarTool(player, Blocks.STONE.getDefaultState())) {
            // Quote only a real, reachable obstruction. Never execute the
            // probe or spend materials on an imagined staircase.
            var probe = paths.search(sight, player, feet, first, CUT.withBareHandedEscape());
            if (probe.complete() && probe.steps().size() == 1) {
                for (var cut : probe.steps().getFirst().toBreak()) {
                    var state = sight.getObserved(cut);
                    if (WaypointTools.rock(state)) {
                        missingPick = state;
                        break;
                    }
                }
            }
        }
        return active;
    }

    private record Rise(Perception sight, BlockPos from, int level, double east, double south,
                        Predicate<BlockPos> safe) implements Pathfinder.Goal {
        private double along(int x, int z) {
            return (x - from.getX()) * east + (z - from.getZ()) * south;
        }

        private double across(int x, int z) {
            return Math.abs((x - from.getX()) * south - (z - from.getZ()) * east);
        }

        public boolean isSatisfied(int x, int y, int z) { return y == level; }
        public boolean acceptsPartial(int x, int y, int z) { return y > from.getY(); }

        public double heuristic(int x, int y, int z) {
            return 16 * (level - y) + 2 * across(x, z) + 3 * Math.max(0, 3 - along(x, z));
        }

        public boolean allowsStep(Pathfinder.Step step) {
            BlockPos to = step.to();
            int x = to.getX(), y = to.getY(), z = to.getZ();
            if (y > level || Math.hypot(x - from.getX(), z - from.getZ()) > 8
                    || along(x, z) < -2 || across(x, z) > 5 || !safe.test(to)
                    || !LavaSearch.safeColumn(sight, to) || Pathfinder.isAdjacentToOpenLavaDrop(sight, x, y, z))
                return false;
            if (step.kind() == Pathfinder.MoveKind.WALK || step.kind() == Pathfinder.MoveKind.DIAGONAL) return true;
            // A cardinal riser has a reverse one-block drop with clearance
            // at the takeoff. Diagonal step-ups have no such reverse move.
            if (step.kind() != Pathfinder.MoveKind.STEP_UP || step.from().getManhattanDistance(to) != 2
                    || !sight.isSolidGeometry(to.getX(), to.getY() - 1, to.getZ())) return false;
            var base = step.from().down();
            var floor = sight.getObserved(base);
            if (!Perception.isSolidSupport(floor) || RouteExecutor.isPhysicallyUnjumpableSurface(
                    base.getY() + floor.getCollisionShape(EmptyBlockView.INSTANCE, base).getMax(Direction.Axis.Y), y))
                return false;
            for (var cut : step.toBreak()) {
                var cell = sight.getObserved(cut);
                var above = sight.getObserved(cut.up());
                if (above != null && above.getBlock() instanceof FallingBlock) return false;
                if (cell == null) {
                    // A low floor leaves the top row outside the body samples.
                    // Only price that clearance at a witnessed adjacent wall.
                    // The executor still checks the real face before each cut.
                    if (!step.from().equals(from) || cut.getY() != from.getY() + 2
                            || !Perception.isSolidSupport(sight.getObserved(to)) || Pathfinder.protectedBlock(above)
                            || sight.isNearKnownFluidAboveOrSide(cut.getX(), cut.getY(), cut.getZ())) return false;
                } else if (HeldMining.needsHarvest(cell) || cell.getBlock() instanceof FallingBlock) return false;
            }
            return true;
        }
    }
}
