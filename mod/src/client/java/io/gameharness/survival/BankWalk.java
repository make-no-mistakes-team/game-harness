package io.gameharness.survival;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Follow a witnessed shoreline around a channel that cannot be crossed.
 * Keep the water on the same side through bends, until a low crossing or an
 * ordinary dry approach becomes available. Every stride needs its own tread. */
final class BankWalk {
    private final Set<BlockPos> walked = new HashSet<>();
    private BlockPos objective, last, next, rejected;
    private Direction along;
    private Vec3d inspection;
    private boolean right;
    private int firstTick, lastTick, moved, waterAt, retry;
    private double initial;

    void reset() {
        objective = last = next = rejected = null;
        inspection = null;
        walked.clear();
    }

    // A trunk coming into view under the canopy refines the destination.
    // The caller must still check the actual order and target on each tick.
    boolean following(BlockPos goal) {
        return objective != null && distance(objective, goal) <= 6 && Math.abs(objective.getY() - goal.getY()) <= 8;
    }

    Vec3d inspection() { return inspection; }

    float yaw() { return (float) Math.toDegrees(Math.atan2(-along.getOffsetX(), along.getOffsetZ())); }

    private BlockPos stop(int tick) {
        BlockPos old = objective;
        reset();
        rejected = old;
        retry = tick + 300;
        return null;
    }

    private static double distance(BlockPos a, BlockPos b) {
        return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
    }

    private static boolean water(BlockPos p, ShoreExit.Probe probe) {
        return probe.at(p.down()) == ShoreExit.Cell.WATER
            || probe.at(p.down()) == ShoreExit.Cell.OPEN && probe.at(p.down(2)) == ShoreExit.Cell.WATER;
    }

    private static Direction edge(BlockPos feet, BlockPos goal, ShoreExit.Probe probe) {
        Direction edge = null;
        double best = .45;
        for (Direction side : Direction.Type.HORIZONTAL) {
            double gain = (goal.getX() - feet.getX()) * side.getOffsetX()
                + (goal.getZ() - feet.getZ()) * side.getOffsetZ();
            gain /= distance(feet, goal);
            if (gain <= best || ShoreExit.tread(feet, side, probe) != null) continue;
            var floor = probe.at(feet.offset(side).down());
            if (floor != ShoreExit.Cell.OPEN && floor != ShoreExit.Cell.WATER) continue;
            for (int n = 1; n <= 6; n++) {
                if (!water(feet.offset(side, n), probe)) continue;
                edge = side;
                best = gain;
                break;
            }
        }
        return edge;
    }

    private static double score(BlockPos feet, Direction dir, BlockPos goal, ShoreExit.Probe probe) {
        BlockPos p = feet;
        double best = Double.NEGATIVE_INFINITY;
        for (int i = 1; i <= 6; i++) {
            p = ShoreExit.tread(p, dir, probe);
            if (p == null) break;
            double gain = distance(feet, goal) - distance(p, goal);
            best = Math.max(best, i + gain * 2 + (ChannelSwim.reversible(p, goal, probe) ? 10 : 0));
        }
        return best;
    }

    private boolean start(BlockPos feet, BlockPos goal, int tick, ShoreExit.Probe probe) {
        initial = distance(feet, goal);
        if (initial < 14 || initial > 72 || rejected != null && tick < retry && distance(rejected, goal) <= 6)
            return false;
        Direction side = edge(feet, goal, probe);
        if (side == null) return false;
        var left = side.rotateYCounterclockwise();
        var clockwise = side.rotateYClockwise();
        double a = score(feet, left, goal, probe), b = score(feet, clockwise, goal, probe);
        if (!Double.isFinite(Math.max(a, b))) return false;
        right = a >= b;
        along = right ? left : clockwise;
        objective = goal.toImmutable();
        last = feet;
        firstTick = moved = tick;
        waterAt = 0;
        return true;
    }

    private Direction waterside() {
        return right ? along.rotateYClockwise() : along.rotateYCounterclockwise();
    }

    /** Look at the upcoming lip while walking along it. Only in-view,
     * unobstructed samples can renew the evidence for this detour. */
    void inspect(Consumer<Vec3d> look) {
        if (objective == null) return;
        if (inspection != null) {
            look.accept(inspection);
            return;
        }
        for (int n = 3; n <= 5; n++) {
            BlockPos p = last.offset(along, n);
            look.accept(Vec3d.ofBottomCenter(p.down()).add(0, .99, 0));
            // The very first water row can be hidden below the lip or
            // outside the view when strafing. Include an oblique sample.
            for (int out = 1; out <= 3; out += 2)
                look.accept(Vec3d.ofBottomCenter(p.offset(waterside(), out).down(2)).add(0, 8.0 / 9, 0));
        }
    }

    BlockPos step(Vec3d pos, BlockPos goal, int tick, ShoreExit.Probe probe) {
        inspection = null;
        BlockPos feet = BlockPos.ofFloored(pos);
        if (objective != null && (!following(goal) || tick - lastTick > 120 || distance(last, feet) > 2)) reset();
        if (!ShoreExit.dry(feet, probe)) return null;
        if (objective == null && !start(feet, goal, tick, probe)) return null;
        lastTick = tick;
        if (!feet.equals(last)) {
            walked.add(last);
            if (walked.contains(feet)) return stop(tick);
            moved = tick;
            last = feet;
            next = null;
        }
        if (distance(feet, goal) < 6 || distance(feet, goal) > initial + 24
                || walked.size() >= Math.min(160, initial * 4) || tick - firstTick >= 1200
                || tick - moved >= 48) return stop(tick);
        Direction side = waterside();
        for (int n = -2; n <= 3; n++) {
            for (int out = 1; out <= 3; out++) {
                if (water(feet.offset(along, n).offset(side, out), probe)) waterAt = walked.size();
            }
        }
        if (walked.size() - waterAt > 7) return stop(tick);
        if (next != null && next.equals(ShoreExit.tread(feet, along, probe))) return next;
        for (Direction dir : new Direction[]{side, along, side.getOpposite()}) {
            BlockPos tread = ShoreExit.tread(feet, dir, probe);
            // The body sees one cell below its feet. Before turning away
            // from a dip, look for a lower tread hidden by the present lip.
            if (tread == null && dir == along && tick - moved < 18) {
                var lower = feet.offset(dir).down();
                if (probe.at(lower) == ShoreExit.Cell.OPEN && probe.at(lower.down()) == ShoreExit.Cell.BLOCKED) {
                    inspection = Vec3d.ofBottomCenter(lower.down()).add(.2 * dir.getOffsetX(), .99, .2 * dir.getOffsetZ());
                    return feet;
                }
            }
            if (tread == null || walked.contains(tread)) continue;
            // Do not cut diagonally over the wet corner on a turn.
            if (dir != along && Math.abs((pos.x - feet.getX() - .5) * along.getOffsetX()
                    + (pos.z - feet.getZ() - .5) * along.getOffsetZ()) > .24) return feet;
            along = dir;
            next = tread;
            return next;
        }
        return stop(tick);
    }
}
