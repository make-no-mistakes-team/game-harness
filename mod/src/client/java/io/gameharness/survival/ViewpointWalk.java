package io.gameharness.survival;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;

/** A short, reversible walk to see past an observed obstruction. Unknown
 * space supplies a question, never a step, a resource or an answer. */
final class ViewpointWalk {
    enum Reason { READY, NO_BUDGET, UNSAFE_START, NO_REVERSIBLE_STEP, NO_NEW_VIEW, REPEATED_VIEW, BEYOND_BUDGET, VISIT_LIMIT }
    record Result(Reason reason, Pathfinder.Plan plan, BlockPos focus, BlockPos question) {
        boolean ready() { return reason == Reason.READY; }
        private static Result none(Reason reason) { return new Result(reason, null, null, null); }
    }

    private static final Pathfinder.Options WALK = new Pathfinder.Options(false, false, false, false, false, true, 1, 0);
    private final Set<BlockPos> stops = new HashSet<>();
    private final Set<BlockPos> checked = new HashSet<>();

    void reset() {
        stops.clear();
        checked.clear();
    }

    // Admission may ask for a quote multiple times. Only an accepted
    // walk consumes the view. Old corners can still be walked through.
    void start(Result result) {
        if (!result.ready()) return;
        for (var step : result.plan.steps()) stops.add(step.from());
        stops.add(result.plan.bestNode());
        checked.add(result.question);
    }

    private record Scene(Perception sight, int since, Predicate<BlockPos> allowed, HashMap<BlockPos, Boolean> treads) {
        Scene(Perception sight, int since, Predicate<BlockPos> allowed) {
            this(sight, since, allowed, new HashMap<>());
        }

        BlockState read(BlockPos p) {
            return sight.witnessedSince(p, since) ? sight.remembered(p) : null;
        }

        boolean safe(BlockPos p) {
            return treads.computeIfAbsent(p, this::check);
        }

        private boolean check(BlockPos p) {
            if (!allowed.test(p) || !FastSites.dry(read(p.down()), read(p), read(p.up()))
                    || !LavaSearch.safeColumn(sight, p) || Pathfinder.besideCliff(sight, p)
                    || Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ())) return false;
            return LavaBreach.threat(p, sight::getObserved, true) == null;
        }

        boolean reversible(Pathfinder.Step step) {
            var a = step.from();
            var b = step.to();
            if (!step.toBreak().isEmpty() || !step.toPlace().isEmpty()
                    || Math.abs(a.getX() - b.getX()) + Math.abs(a.getZ() - b.getZ()) != 1
                    || !safe(b)) return false;
            int rise = b.getY() - a.getY();
            if (rise == 0) return step.kind() == Pathfinder.MoveKind.WALK;
            if (Math.abs(rise) != 1 || step.kind() != (rise > 0 ? Pathfinder.MoveKind.STEP_UP : Pathfinder.MoveKind.DROP))
                return false;
            var low = rise > 0 ? a : b;
            var high = rise > 0 ? b : a;
            return Pathfinder.dry(read(low.up(2))) && !RouteExecutor.isPhysicallyUnjumpableSurface(
                Pathfinder.surface(low.down(), read(low.down())), Pathfinder.surface(high.down(), read(high.down())));
        }

        // A missing ray is not proof of occlusion. Require an opaque
        // full cube strictly inside the old line of sight.
        boolean screened(BlockPos from, BlockPos focus) {
            var eye = new Vec3d(from.getX() + .5, Pathfinder.surface(from.down(), read(from.down())) + 1.62,
                from.getZ() + .5);
            var target = Vec3d.ofCenter(focus);
            int n = (int) Math.ceil(eye.distanceTo(target) * 5);
            for (int i = 1; i < n; i++) {
                var sample = eye.lerp(target, (double) i / n);
                var p = BlockPos.ofFloored(sample);
                if (Math.abs(sample.x - p.getX() - .5) > .46 || Math.abs(sample.z - p.getZ() - .5) > .46
                        || Math.abs(sample.y - p.getY() - .5) > .46) continue;
                var block = read(p);
                if (block != null && block.isOpaque() && block.isFullCube(EmptyBlockView.INSTANCE, p)) return true;
            }
            return false;
        }

        // Two known open columns give the new look a real passage.
        // A sealed end, a missing floor and a hazard are not invitations.
        BlockPos focus(BlockPos at, Direction side) {
            for (int d = 1; d <= 5; d++) {
                var p = at.offset(side, d);
                var low = read(p);
                var high = read(p.up());
                if (d >= 3 && high == null && sight.getObserved(p.up()) == null
                        && (low == null && sight.getObserved(p) == null || low != null && low.isAir())
                        && (sight.getObserved(p.down()) == null || Perception.isSolidSupport(read(p.down()))))
                    return p.offset(side.getOpposite()).up();
                if (low == null || high == null || !low.isAir() || !high.isAir() || !safe(p)) return null;
            }
            return null;
        }
    }

    private static Pathfinder.Step reverse(Pathfinder.Step step) {
        var kind = switch (step.kind()) {
            case STEP_UP -> Pathfinder.MoveKind.DROP;
            case DROP -> Pathfinder.MoveKind.STEP_UP;
            default -> Pathfinder.MoveKind.WALK;
        };
        return new Pathfinder.Step(step.to(), step.from(), kind, List.of(), List.of(), step.cost());
    }

    Result find(Perception sight, Pathfinder paths, BlockPos feet, Vec3d look, int budget, int since,
                Predicate<BlockPos> allowed) {
        int reach = Math.min(8, budget);
        if (reach <= 0) return Result.none(Reason.NO_BUDGET);
        if (checked.size() >= 32) return Result.none(Reason.VISIT_LIMIT);
        var scene = new Scene(sight, since, allowed);
        if (!scene.safe(feet)) return Result.none(Reason.UNSAFE_START);
        var goal = new Pathfinder.Goal() {
            boolean moved, repeated;
            BlockPos focus, question;

            public boolean allowsStep(Pathfinder.Step step) {
                var to = step.to();
                return Math.abs(to.getY() - feet.getY()) <= reach
                    && Math.abs(to.getX() - feet.getX()) + Math.abs(to.getZ() - feet.getZ()) <= reach
                    && scene.reversible(step) && !paths.blocked(reverse(step));
            }

            public boolean acceptsPartial(int x, int y, int z) { return false; }

            public boolean isSatisfied(int x, int y, int z) {
                var at = new BlockPos(x, y, z);
                if (at.equals(feet)) return false;
                moved = true;
                for (var side : Direction.Type.HORIZONTAL) {
                    var target = scene.focus(at, side);
                    if (target == null || !scene.screened(feet, target)) continue;
                    var beyond = target.offset(side);
                    // The corridor just walked can look occluded again
                    // after turning. Do not head back to inspect our own
                    // entrance, even if its far side is still unknown.
                    if (stops.contains(at) || stops.contains(target.down()) || checked.contains(beyond)) {
                        repeated = true;
                        continue;
                    }
                    focus = target;
                    question = beyond;
                    return true;
                }
                return false;
            }

            public double heuristic(int x, int y, int z) {
                // Prefer a short walk. Use the current gaze to break ties.
                double dx = x - feet.getX(), dz = z - feet.getZ();
                return 1 - (look.x * dx + look.z * dz) / Math.max(1, Math.hypot(dx, dz));
            }
        };
        var plan = paths.search(sight, null, feet, goal, WALK);
        if (!plan.complete() || plan.isEmpty())
            return Result.none(!goal.moved ? Reason.NO_REVERSIBLE_STEP
                : goal.repeated ? Reason.REPEATED_VIEW : Reason.NO_NEW_VIEW);
        if (plan.steps().size() > reach) return Result.none(Reason.BEYOND_BUDGET);
        return new Result(Reason.READY, plan, goal.focus, goal.question);
    }

    boolean valid(Result result, Perception sight, int since, Predicate<BlockPos> allowed) {
        if (!result.ready()) return false;
        var scene = new Scene(sight, since, allowed);
        var start = result.plan.steps().getFirst().from();
        if (!scene.safe(start) || !scene.screened(start, result.focus)) return false;
        for (var step : result.plan.steps()) if (!scene.reversible(step)) return false;
        var view = result.plan.bestNode();
        var delta = result.question.subtract(result.focus);
        var side = Direction.fromVector(delta.getX(), 0, delta.getZ(), null);
        if (side == null) return false;
        for (var p = view; !p.equals(result.focus.down()); p = p.offset(side)) {
            if (p.getSquaredDistance(view) > 16 || !scene.safe(p)) return false;
        }
        return scene.safe(result.focus.down());
    }

    boolean gained(Result result, Perception sight, int since) {
        return result.ready() && sight.witnessedSince(result.question, since)
            && sight.remembered(result.question) != null;
    }
}
