package io.gameharness.survival;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;

/** Search near a measured horizontal lead. The model sets the lowest
 * permitted landing. Neither the flight nor the estimate supplies a Y. */
final class StrongholdDescent {
    record Lead(int x, int z, boolean dive) {
        double distance(int px, int pz) { return Math.hypot(x - px, z - pz); }
        String label() { return (dive ? "Eye dive" : "bearing estimate") + " near x=" + x + " z=" + z; }
    }

    static Lead lead(EyeFlight flight, List<EyeFlight.Bearing> bearings) {
        if (flight == null || !flight.paid()) return null;
        if (flight.descending()) {
            var last = BlockPos.ofFloored(flight.last());
            return new Lead(last.getX(), last.getZ(), true);
        }
        var estimate = EyeFlight.estimate(bearings);
        return estimate == null ? null : new Lead((int) Math.round(estimate.x()), (int) Math.round(estimate.z()), false);
    }

    static boolean requested(TaskRunner.Task work) {
        return work != null && work.kind() == TaskRunner.TaskKind.DIG_DOWN && "stronghold".equals(work.target());
    }

    static boolean authorized(TaskRunner.Task work, Lead lead, BlockPos feet, boolean overworld) {
        return requested(work) && "model".equals(work.source()) && work.pos() == null && overworld
            && work.count() >= -64 && work.count() <= 320 && lead != null
            && lead.distance(feet.getX(), feet.getZ()) <= 12;
    }

    static final Pathfinder.Options STAIRS = new Pathfinder.Options(true, true, false, true, false, true, 1, 0);
    record Result(String outcome, String detail) {}
    private final Set<BlockPos> supports = new HashSet<>();
    private record Edge(BlockPos from, BlockPos to) {}
    private final Set<Edge> refused = new HashSet<>();
    private TaskRunner.Task owner;
    private int adjusting;
    private String obstacle;
    private Lead origin;
    private Pathfinder.Plan stride;
    private BlockPos masonry;
    private int firstLevel, misses, edgeSteps;
    private BlockPos last;
    private int lowest, levelSince;

    void reset() {
        owner = null;
        supports.clear();
        refused.clear();
        obstacle = null;
        stride = null;
        masonry = last = null;
        misses = edgeSteps = 0;
    }

    private Result stop(String reason) {
        String sighting = masonry == null ? "no entrance observed" : "masonry at " + masonry.toShortString()
            + ", no safe opening confirmed";
        return new Result(masonry != null || lowest < firstLevel ? "partial" : "blocked",
            origin.label() + ", " + sighting + ", " + reason);
    }

    Result blocked(BlockPos feet, String reason) {
        // A refusal before route.tick never entered RouteMemory. Repeating
        // the cheapest edge from the same stance cannot find another stair.
        if (reason != null && stride != null) {
            var step = stride.steps().getFirst();
            refused.add(new Edge(step.from(), step.to()));
            obstacle = reason + " toward " + step.to().toShortString();
            stride = null;
        }
        if (++misses < 4 && (misses == 1 || reason != null)) return null;
        return stop("no safe stair from " + feet.toShortString()
            + (obstacle == null ? "" : ", " + obstacle));
    }

    private static BlockPos freshClue(BlockPos feet, Perception sight, int tick) {
        BlockPos closest = null;
        for (var p : BlockPos.iterate(feet.add(-2,-1,-2), feet.add(2,2,2))) {
            if (RoomTrail.clue(sight.remembered(p)) && sight.witnessedSince(p,tick - 2)
                    && (closest == null || feet.getSquaredDistance(p) < feet.getSquaredDistance(closest)))
                closest = p.toImmutable();
        }
        return closest;
    }

    Result landing(TaskRunner.Task task, Lead lead, BlockPos feet, Direction heading, Perception sight,
                   int tick, Predicate<BlockPos> safe) {
        if (owner != task) {
            reset();
            owner = task;
            origin = lead;
            firstLevel = lowest = feet.getY();
            levelSince = tick;
        }
        if (!origin.equals(lead)) return stop("Eye evidence changed, reassess");
        if (!feet.equals(last)) {
            if (masonry != null) edgeSteps++;
            last = feet;
            misses = 0;
        }
        supports.add(feet.down());
        if (feet.getY() < lowest) {
            lowest = feet.getY();
            levelSince = tick;
            obstacle = null;
            refused.clear();
        }
        var frame = StrongholdRooms.nearbyFrame(sight, feet, tick);
        if (frame != null) return new Result("completed", "observed End portal frame at " + frame.toShortString());
        var clue = freshClue(feet, sight, tick);
        if (clue != null) {
            if (masonry == null) masonry = clue;
            for (var d : Direction.Type.HORIZONTAL) {
                var step = RoomTrail.edge(feet, d, sight::remembered);
                if (step == null || step.action() == RoomTrail.Action.CHECK_DROP) continue;
                // The staircase we just cut across a brick roof also has
                // two dry treads. Require a built feature above floor level.
                var floor = sight.remembered(step.at().down());
                boolean passage = RoomTrail.door(sight.remembered(step.at()))
                    || floor != null && floor.isOf(Blocks.STONE_BRICK_STAIRS);
                for (var side : Direction.Type.HORIZONTAL) {
                    var wall = step.at().offset(side);
                    if (RoomTrail.clue(sight.remembered(wall)) && RoomTrail.clue(sight.remembered(wall.up()))
                            && sight.witnessedSince(wall, tick - 2)) passage = true;
                }
                if (passage && RoomTrail.clue(floor) && RoomTrail.floor(floor)
                        && !sight.isNearKnownLava(step.at().getX(), step.at().getY(), step.at().getZ()))
                    return new Result("completed", "dry masonry passage at " + step.at().toShortString()
                        + ", survey portal_room from here");
            }
            var wall = StrongholdRooms.entrance(feet, heading, sight, safe);
            if (wall != null) return new Result("completed", "standing beside two-high stone brick wall at "
                + wall.toShortString() + ", portal_room with clearEntrance can try this side");
        }
        if (feet.getY() <= task.count()) return stop("reached the chosen lower limit y=" + task.count());
        if (masonry != null && (edgeSteps >= 6 || feet.getY() <= masonry.getY() - 1))
            return stop("check a different side from " + feet.toShortString());
        if (tick - levelSince > 240) return stop("no lower landing from " + feet.toShortString());
        return null;
    }

    String status() {
        return masonry == null ? "checking below " + origin.label() + ", limit y=" + owner.count()
            : "checking the side of observed masonry at " + masonry.toShortString();
    }

    Pathfinder.Plan first(Pathfinder.Plan path) {
        var next = path.steps().getFirst();
        adjusting = 0;
        stride = new Pathfinder.Plan(List.of(next), true, next.to(), false);
        return stride;
    }

    boolean owns(Pathfinder.Plan plan) { return stride != null && stride == plan; }

    boolean cleared(Perception sight) {
        return stride != null && stride.steps().getFirst().toBreak().stream()
            .allMatch(p -> Pathfinder.dry(sight.remembered(p)));
    }

    enum Action { EXECUTE, CENTER, INSPECT, REPLAN }
    record Check(Action action, BlockPos at, String reason) {}

    // Permission for the first contact is separate from permission to stand
    // on the eventual landing. The ordinary executor still checks the live
    // clearance, support and fluids before movement and at each actual swing.
    Check check(BlockPos feet, Box body, Perception sight, Predicate<BlockPos> safe) {
        var step = stride.steps().getFirst();
        if (!feet.equals(step.from())) {
            if (feet.equals(step.to()) && cleared(sight)) return new Check(Action.EXECUTE, feet, "");
            return new Check(Action.REPLAN, feet, "stance changed");
        }
        BlockPos first = null;
        for (var cut : step.toBreak()) {
            var state = sight.remembered(cut);
            if (supports.contains(cut) || protectedBlock(state))
                return new Check(Action.REPLAN, cut, "protected tread or structure");
            if (Pathfinder.dry(state)) continue;
            if (first == null) first = cut;
            if (state != null && (!state.getFluidState().isEmpty() || Perception.isHazardBlock(state)))
                return new Check(Action.REPLAN, cut, "hazard in stair");
            if (state != null && !MiningFace.supports(body, cut) && !safe.test(cut))
                return new Check(Action.REPLAN, cut, "unsafe stair cut");
        }
        if (first != null) {
            if (sight.remembered(first) == null)
                return adjust(Action.INSPECT, first, "next face not witnessed");
            if (MiningFace.supports(body, first)) {
                if (!MiningFace.supports(body, feet.down()) || !RoomTrail.floor(sight.remembered(feet.down())))
                    return new Check(Action.REPLAN, first, "no independent footing");
                return adjust(Action.CENTER, first, "boots over stair cut");
            }
        }
        adjusting = 0;
        return new Check(Action.EXECUTE, first, "");
    }

    private Check adjust(Action action, BlockPos at, String reason) {
        return new Check(++adjusting > 16 ? Action.REPLAN : action, at, reason);
    }

    static boolean protectedBlock(BlockState state) {
        return state != null && (RoomTrail.clue(state) || RoomTrail.door(state)
            || state.isOf(Blocks.IRON_BARS) || state.isOf(Blocks.END_PORTAL_FRAME)
            || state.isOf(Blocks.END_PORTAL) || state.hasBlockEntity());
    }

    // Plan a short flight of stairs inside the search area. Near a possible
    // roof, only price an approach to its side, no deeper than a doorway.
    Pathfinder.Goal goal(BlockPos from, Perception sight) {
        int bottom = Math.max(owner.count(), masonry == null ? from.getY() - 3 : masonry.getY() - 1);
        var center = masonry == null ? origin : new Lead(masonry.getX(), masonry.getZ(), false);
        double initial = center.distance(from.getX(), from.getZ());
        // A narrow passage may require one sideways or backward step
        // before descending. Try it after a refusal, inside the original grant.
        double radius = masonry == null ? Math.min(12, Math.max(4, initial) + (misses > 0 ? 1.5 : 0)) : 4;
        return new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                return y <= bottom && center.distance(x, z) <= Math.max(4, initial - 2);
            }
            public boolean acceptsPartial(int x, int y, int z) {
                return y < from.getY() || center.distance(x, z) < initial - 1;
            }
            public double heuristic(int x, int y, int z) {
                return 42 * Math.max(0, y - bottom) + 10 * center.distance(x, z);
            }
            public boolean allowsStep(Pathfinder.Step step) {
                var to = step.to();
                if (refused.contains(new Edge(step.from(), to))
                        || to.getY() < bottom || center.distance(to.getX(), to.getZ()) > radius
                        || !step.toPlace().isEmpty() || switch (step.kind()) {
                            case WALK, DIAGONAL, DROP, STAIR_DOWN, DIG_WALK -> false;
                            default -> true;
                        }) return false;
                for (var cut : step.toBreak())
                    if (supports.contains(cut) || protectedBlock(sight.getObserved(cut))) return false;
                return true;
            }
        };
    }
}
