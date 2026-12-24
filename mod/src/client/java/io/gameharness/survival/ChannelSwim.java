package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A long surface swim has a specific destination, a witnessed landing and a route back.
 * The far bank is not permission to swim through an unseen cell in between. */
final class ChannelSwim {
    enum Action { LOOK, SWIM, RETURN, LAND, ABORT }
    record Step(Action action, BlockPos target, double bearing) {}
    record Condition(float health, int food, int air, boolean threatened, boolean hurt) {
        boolean ready() {
            return health >= 16 && food >= 10 && air >= 260 && !threatened && !hurt;
        }
    }

    private static final int RANGE = 64;
    private static final int LOOKAHEAD = 8;
    private BlockPos objective, launch, bank, lastSite;
    private double axis, best;
    private int scans, stationary, waiting, lastTick, retry;
    private boolean returning, entered;
    private final List<BlockPos> trail = new ArrayList<>();

    boolean active() { return launch != null; }
    boolean committed() { return bank != null; }
    boolean entered() { return entered; }
    BlockPos objective() { return objective; }
    BlockPos launch() { return launch; }
    BlockPos bank() { return returning ? launch : bank; }
    double bearing() { return returning ? axis + Math.PI : axis; }
    int level() { return launch.getY() - 1; }

    void reset() {
        launch = objective = bank = lastSite = null;
        retry = 0;
        trail.clear();
    }

    void end(int tick) {
        if (launch != null) {
            lastSite = launch;
            retry = tick + (entered ? 300 : 100);
        }
        launch = objective = bank = null;
        trail.clear();
    }

    private static double distance(BlockPos a, BlockPos b) {
        return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
    }

    private static double angle(BlockPos from, BlockPos to) {
        return Math.atan2(to.getZ() - from.getZ(), to.getX() - from.getX());
    }

    private static double remaining(Vec3d pos, BlockPos p) {
        return Math.hypot(pos.x - p.getX() - .5, pos.z - p.getZ() - .5);
    }

    /** Bound the survey to shores near the requested point. This geometric
     * filter alone cannot tell a useful landing from an intervening islet. */
    static boolean toward(BlockPos start, BlockPos goal, BlockPos landing) {
        double needed = distance(start, goal), span = distance(start, landing);
        return span >= 9 && span <= RANGE && distance(landing, goal) <= Math.min(16, needed * .45)
            && Math.cos(angle(start, goal) - angle(start, landing)) >= .91;
    }

    /** Require observed footing toward the objective. A nearby landing can
     * turn inland after a step up. Farther away, require a longer stretch
     * on the requested axis to avoid walking sideways along a thin sandbar. */
    static boolean usefulStop(BlockPos start, BlockPos goal, BlockPos landing, ShoreExit.Probe probe) {
        if (distance(landing, goal) >= distance(start, goal)) return false;
        return onward(landing, landing, goal, angle(start, goal), toward(start, goal, landing) ? 2 : 2.5, 4, probe);
    }

    private static boolean onward(BlockPos bank, BlockPos tread, BlockPos goal, double axis,
                                   double advance, int steps, ShoreExit.Probe probe) {
        double remaining = distance(tread, goal);
        if (remaining <= 2.5) return true;
        if (steps == 0) return remaining + 2 <= distance(bank, goal)
            && TerrainPassage.gain(bank, tread, axis) + 1e-6 >= advance;
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos step = ShoreExit.tread(tread, side, probe);
            if (step != null && distance(step, goal) < remaining
                    && onward(bank, step, goal, axis, advance, steps - 1, probe)) return true;
        }
        return false;
    }

    /** A source only fills 8/9 of a block. A tread two cells above
     * the source base is out of reach even when the swimmer jumps. */
    private static boolean shore(BlockPos feet, int level, double inland, ShoreExit.Probe probe) {
        if (feet.getY() != level + 1 || !ShoreExit.dry(feet, probe)
                || !ShoreExit.continuation(feet, inland, probe)) return false;
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos beside = feet.offset(side).down();
            if (Math.cos(angle(beside, feet) - inland) >= .45 && ShoreExit.breathable(beside, probe)) return true;
        }
        return false;
    }

    static boolean reversible(BlockPos feet, BlockPos goal, ShoreExit.Probe probe) {
        return shore(feet, feet.getY() - 1, angle(feet, goal) + Math.PI, probe);
    }

    /** Find a low, climbable return tread before leaving a higher bank. A
     * candidate still requires a complete walk before it can launch a swim. */
    static BlockPos entry(BlockPos feet, BlockPos goal, ShoreExit.Probe probe) {
        BlockPos choice = null;
        double best = Double.POSITIVE_INFINITY;
        for (BlockPos p : BlockPos.iterateOutwards(feet, 5, 2, 5)) {
            if (p.getY() > feet.getY() || p.getSquaredDistance(feet) > 25
                    || distance(p, goal) > distance(feet, goal) + 1 || !reversible(p, goal, probe)) continue;
            double cost = p.getSquaredDistance(feet) + distance(p, goal);
            if (cost < best) {
                best = cost;
                choice = p.toImmutable();
            }
        }
        return choice;
    }

    boolean begin(BlockPos feet, BlockPos goal, int tick, Condition condition, ShoreExit.Probe probe) {
        if (active() || goal == null || !condition.ready() || distance(feet, goal) < 14 || distance(feet, goal) > 72
                || lastSite != null && tick < retry && distance(feet, lastSite) <= 6
                || !reversible(feet, goal, probe)) return false;
        launch = feet.toImmutable();
        objective = goal.toImmutable();
        axis = angle(launch, objective);
        entered = returning = false;
        scans = stationary = waiting = 0;
        lastTick = tick;
        best = Double.POSITIVE_INFINITY;
        return true;
    }

    /** Inspect bands of the prospective landing, then keep looking ahead of
     * the body. Sight checks the actual view and first collision for each ray. */
    void inspect(Vec3d pos, Perception sight) {
        inspect(pos, p -> sight.getObserved(p) != null,
            p -> Perception.isSolidSupport(sight.getObserved(p)), sight::inspectWaterline);
    }

    void inspect(Vec3d pos, Predicate<BlockPos> known, Predicate<BlockPos> solid, Consumer<Vec3d> cast) {
        if (!active()) return;
        double direction = committed() ? Math.atan2(bank().getZ() + .5 - pos.z, bank().getX() + .5 - pos.x) : axis;
        double dx = Math.cos(direction), dz = Math.sin(direction);
        // On shore, inspect enough of the near channel to verify a short
        // crossing and its inland runout even when the goal is much farther.
        int start = 1 + 3 * (scans % (committed() ? 4 : 10));
        // Step across one whole grid row at a time. Rounding independent
        // diagonal rays would leave holes beside the swimmer's shoulders.
        boolean alongX = Math.abs(dx) >= Math.abs(dz);
        double stride = 1 / Math.max(Math.abs(dx), Math.abs(dz));
        int width = waiting > 0 ? 3 : 1;
        for (int i = start; i < start + 3; i++) {
            BlockPos center = BlockPos.ofFloored(pos.x + i * stride * dx, level(), pos.z + i * stride * dz);
            for (int side = -width; side <= width; side++) {
                BlockPos p = alongX ? center.add(0, 0, side) : center.add(side, 0, 0);
                inspectColumn(p, known, solid, cast);
            }
        }
        if (committed()) return;
        // Sweep each intervening column. A one-wide low opening can
        // be the only way through a wall extending to either side.
        int offset = scans % 33;
        double lateral = (offset % 2 == 0 ? 1 : -1) * ((offset + 1) / 2);
        for (int i = 0; i <= 16; i++) {
            BlockPos p = BlockPos.ofFloored(objective.getX() + .5 - i * dx - lateral * dz, level(),
                objective.getZ() + .5 - i * dz + lateral * dx);
            // A low landing can lead inland via one step up. Sight both
            // the next tread and the space to rise above the landing.
            if (!known.test(p.up())) cast.accept(Vec3d.ofBottomCenter(p.up()).add(0, .99, 0));
            if (!known.test(p) && !solid.test(p.up())) cast.accept(Vec3d.ofBottomCenter(p).add(0, .99, 0));
            if (solid.test(p) || solid.test(p.up())) {
                inspectColumn(p, known, solid, cast);
                for (Direction side : Direction.Type.HORIZONTAL) {
                    if (Math.abs(side.getOffsetX() * dx + side.getOffsetZ() * dz) <= .3) continue;
                    BlockPos next = p.offset(side);
                    if (solid.test(p) && !known.test(next.up()))
                        cast.accept(Vec3d.ofBottomCenter(next.up()).add(0, .99, 0));
                    inspectColumn(next, known, solid, cast);
                }
            }
        }
    }

    private static void inspectColumn(BlockPos water, Predicate<BlockPos> known, Predicate<BlockPos> solid,
                                      Consumer<Vec3d> cast) {
        if (!known.test(water)) cast.accept(Vec3d.ofBottomCenter(water).add(0, .8889, 0));
        for (int dy = 1; dy <= 2; dy++) {
            BlockPos p = water.up(dy);
            if (!known.test(p)) cast.accept(Vec3d.ofCenter(p));
        }
        if ((solid.test(water) || solid.test(water.up())) && !known.test(water.up(3)))
            cast.accept(Vec3d.ofCenter(water.up(3)));
    }

    private BlockPos choose(ShoreExit.Probe probe) {
        BlockPos result = null;
        double best = Double.POSITIVE_INFINITY;
        double dx = Math.cos(axis), dz = Math.sin(axis);
        for (int back = 0; back <= 16; back++) {
            for (int side = -16; side <= 16; side++) {
                BlockPos p = BlockPos.ofFloored(objective.getX() + .5 - back * dx - side * dz, level() + 1,
                    objective.getZ() + .5 - back * dz + side * dx);
                if (!toward(launch, objective, p) || !shore(p, level(), angle(launch, p), probe)
                        || !reversible(launch, p, probe) || !usefulStop(launch, objective, p, probe)) continue;
                double score = distance(p, objective) + 2 * Math.abs(side);
                if (score < best) {
                    best = score;
                    result = p;
                }
            }
        }
        return result;
    }

    /** Never issue a stride past the observed, breathable strip. Small
     * sideways corrections may clear an obstruction without changing banks. */
    private BlockPos leg(Vec3d pos, BlockPos end, ShoreExit.Probe probe) {
        double d = remaining(pos, end);
        if (d < .5) return end;
        double direction = Math.atan2(end.getZ() + .5 - pos.z, end.getX() + .5 - pos.x);
        for (double offset : new double[]{0, .28, -.28, .52, -.52}) {
            double length = Math.min(d, offset == 0 ? LOOKAHEAD : Math.min(5, d * .6));
            BlockPos step = offset == 0 && d <= LOOKAHEAD ? end
                : BlockPos.ofFloored(pos.x + length * Math.cos(direction + offset), level(),
                    pos.z + length * Math.sin(direction + offset));
            if (!step.equals(end) && !ShoreExit.breathable(step, probe)) continue;
            if (remaining(pos, step) < .5 || distance(step, end) >= d) continue;
            if (clear(pos, step, probe)) return step;
            if (step.equals(bank()) && d <= 4) {
                // A diagonal can catch a shoulder on the higher wall beside
                // a narrow opening. Line up in water before climbing out.
                for (Direction side : Direction.Type.HORIZONTAL) {
                    var face = step.offset(side).down();
                    if (Math.cos(angle(face, step) - bearing()) < .45 || !ShoreExit.breathable(face, probe)) continue;
                    double adjust = remaining(pos, face);
                    if (adjust > .1 && adjust < d && clear(pos, face, probe)) return face;
                }
            }
        }
        return null;
    }

    private boolean clear(Vec3d pos, BlockPos step, ShoreExit.Probe probe) {
        Vec3d next = Vec3d.ofBottomCenter(step);
        if (!ShoreExit.clearLane(pos, next, level(), .3, false, probe)) return false;
        int samples = (int) Math.ceil(remaining(pos, step) * 3);
        for (int i = 0; i <= samples; i++) {
            Vec3d point = pos.lerp(next, (double) i / samples);
            BlockPos p = BlockPos.ofFloored(point.x, level(), point.z);
            if (!p.equals(launch.down()) && !p.equals(bank.down()) && !ShoreExit.breathable(p, probe)) return false;
        }
        return true;
    }

    private Step finish(Action action, BlockPos destination, int tick) {
        double direction = bearing();
        end(tick);
        return new Step(action, destination, direction);
    }

    private void turnBack() {
        returning = true;
        stationary = waiting = 0;
        best = Double.POSITIVE_INFINITY;
    }

    Step tick(Vec3d pos, boolean grounded, boolean wet, int tick, Condition condition,
              boolean wanted, ShoreExit.Probe probe) {
        if (!active()) return null;
        boolean interrupted = tick - lastTick > 60;
        lastTick = tick;
        scans++;
        if (condition.air() < 180 || condition.threatened() || interrupted)
            return finish(Action.ABORT, null, tick);
        if (!committed()) {
            if (!condition.ready() || !wanted || !grounded || wet || remaining(pos, launch) > .85
                    || !reversible(launch, objective, probe) || scans > 36) return finish(Action.ABORT, null, tick);
            bank = choose(probe);
            if (bank == null) return new Step(Action.LOOK, objective, axis);
            axis = angle(launch, bank);
        }
        if (wet) entered = true;
        if (!entered && !shore(launch, level(), axis + Math.PI, probe)) return finish(Action.ABORT, null, tick);
        if (!returning && (!shore(bank, level(), axis, probe)
                || (!condition.ready() || !wanted) && remaining(pos, bank) > remaining(pos, launch))) {
            if (!entered) return finish(Action.ABORT, null, tick);
            turnBack();
        }
        if (grounded && !wet && Math.abs(pos.y - bank().getY()) < .05 && remaining(pos, bank()) < .85
                && ShoreExit.dry(bank(), probe))
            return finish(Action.LAND, bank(), tick);
        if (grounded && entered) return finish(Action.ABORT, null, tick);

        BlockPos here = BlockPos.ofFloored(pos.x, level(), pos.z);
        if (!returning && wet && ShoreExit.breathable(here, probe)
                && (trail.isEmpty() || distance(here, trail.getLast()) >= 2)) trail.add(here);
        if (returning && !shore(launch, level(), axis + Math.PI, probe)) return finish(Action.ABORT, null, tick);
        double d = remaining(pos, bank());
        if (d + .4 < best) {
            best = d;
            stationary = 0;
        } else if (++stationary >= 55) {
            if (!entered || returning) return finish(Action.ABORT, null, tick);
            turnBack();
        }
        BlockPos end = bank();
        if (returning) {
            while (!trail.isEmpty() && remaining(pos, trail.getLast()) < 1.2) trail.removeLast();
            if (!trail.isEmpty()) end = trail.getLast();
        }
        BlockPos step = leg(pos, end, probe);
        if (step == null) {
            if (++waiting > (!entered && !returning ? 28 : 14)) {
                if (returning || !entered) return finish(Action.ABORT, null, tick);
                turnBack();
            }
            return new Step(Action.LOOK, bank(), bearing());
        }
        waiting = 0;
        return new Step(returning ? Action.RETURN : Action.SWIM, step, bearing());
    }
}
