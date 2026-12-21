package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.CellKind.*;

import io.gameharness.survival.CombatPlanner.CellProbe;
import io.gameharness.survival.CombatPlanner.ThreatInfo;
import io.gameharness.survival.CombatPlanner.ThreatKind;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A blocked retreat can change footing or cover. No action dismisses a
 * hostile or gives a foreground task permission to open a menu. */
final class MeleeStandoff {
    enum Kind { BARRIER, STEP, CUT, INSPECT }
    record Action(Kind kind, BlockPos target) {}
    private final Map<Action, Integer> deadlines = new HashMap<>();
    private final Map<BlockPos, Integer> runout = new HashMap<>();
    private int since, lastTick;
    private ThreatInfo first, second, other;
    private Vec3d anchor;
    private boolean exhausted;
    private int reviewAt;

    void reset() {
        first = second = other = null;
        anchor = null;
        deadlines.clear();
        runout.clear();
        exhausted = false;
    }

    private static boolean slow(ThreatInfo t) {
        return t != null && !t.occluded() && t.dist() >= 3.2
            && (t.kind() == ThreatKind.ZOMBIE || t.kind() == ThreatKind.MELEE_OTHER);
    }

    private static boolean steady(ThreatInfo start, ThreatInfo now) {
        if (start == null || now == null) return start == now;
        return start.entityId() == now.entityId() && Math.abs(start.dist() - now.dist()) <= .6
            && Math.hypot(start.x() - now.x(), start.z() - now.z()) <= .75;
    }

    /** Called only after checking actual melee reach. A second slow contact
     * needn't freeze a retreat, but it can veto any step or cut toward it. */
    boolean ready(int tick, Vec3d pos, boolean supported, boolean underFire, ThreatInfo threat,
                  List<ThreatInfo> hazards) {
        if (!supported || underFire || !slow(threat)) {
            reset();
            return false;
        }
        ThreatInfo nearby = null;
        for (var t : hazards) {
            if (t.entityId() == threat.entityId() || t.dist() > (t.kind().isRanged() ? 18 : 9)) continue;
            if (nearby != null || !slow(t)) {
                reset();
                return false;
            }
            nearby = t;
        }
        // Keep the same pair across focus changes. Camera movement, swimming
        // bob and momentary changes in key input are not physical separation.
        boolean same = steady(first, threat) && steady(second, nearby)
            || steady(first, nearby) && steady(second, threat);
        if (anchor == null || tick - lastTick > 4 || !same
                || Math.hypot(pos.x - anchor.x, pos.z - anchor.z) > .8 || Math.abs(pos.y - anchor.y) > 1.1) {
            reset();
            anchor = pos;
            first = threat;
            second = nearby;
            since = tick;
        }
        other = nearby;
        lastTick = tick;
        return tick - since >= 24;
    }

    /** Interleaving camera and movement requests must not renew either one. */
    private boolean attempt(Action next, int tick) {
        int budget = switch (next.kind) {
            case INSPECT -> 14;
            case CUT -> 42;
            default -> 24;
        };
        deadlines.putIfAbsent(next, tick + budget);
        return tick < deadlines.get(next);
    }

    void reject(Action action) { deadlines.put(action, Integer.MIN_VALUE); }

    boolean waiting(int tick) { return exhausted && tick == lastTick; }

    /** Keep checking actual attacks and ordinary routes every tick. When
     * all local alternatives have failed, only resurvey them intermittently. */
    boolean due(int tick) { return !exhausted || tick >= reviewAt; }

    private Action waitForChange(int tick) {
        exhausted = true;
        reviewAt = tick + 8;
        return null;
    }

    boolean failedStep(int tick, Vec3d pos, CombatPlanner.EscapeAssessment step, ThreatInfo threat) {
        if (!waiting(tick)) return false;
        BlockPos to = BlockPos.ofFloored(pos.add(step.dirX(), 0, step.dirZ()));
        return !separates(pos, to, threat, other)
            || deadlines.getOrDefault(new Action(Kind.STEP, to), Integer.MAX_VALUE) <= tick
            || deadlines.getOrDefault(new Action(Kind.STEP, to.down()), Integer.MAX_VALUE) <= tick;
    }

    private static double gap(Vec3d pos, BlockPos next, ThreatInfo t) {
        if (t == null) return Double.POSITIVE_INFINITY;
        return Math.hypot(next.getX() + .5 - t.x(), next.getZ() + .5 - t.z())
            - Math.hypot(pos.x - t.x(), pos.z - t.z());
    }

    private static boolean separates(Vec3d pos, BlockPos next, ThreatInfo t, ThreatInfo other) {
        return gap(pos, next, t) >= 0 && gap(pos, next, other) >= 0;
    }

    private static boolean lowersToward(BlockPos from, BlockPos to, ThreatInfo threat) {
        if (threat == null || to.getY() >= from.getY()) return false;
        var mob = new Vec3d(threat.x(), threat.y(), threat.z());
        return Vec3d.ofBottomCenter(to).squaredDistanceTo(mob) < Vec3d.ofBottomCenter(from).squaredDistanceTo(mob);
    }

    static BlockPos barrier(BlockPos feet, ThreatInfo threat, CellProbe probe) {
        return barrier(feet, Vec3d.ofBottomCenter(feet), threat, null, probe);
    }

    private static BlockPos barrier(BlockPos feet, Vec3d pos, ThreatInfo threat, ThreatInfo other, CellProbe probe) {
        BlockPos side = RangedCover.wall(feet, new Vec3d(threat.x(), threat.y(), threat.z()));
        if (at(probe, side) == SOLID && at(probe, side.up()) == SOLID) return null;
        for (var dir : Direction.Type.HORIZONTAL) {
            BlockPos exit = feet.offset(dir);
            if (exit.equals(side) || !separates(pos, exit, threat, other)) continue;
            int y = CombatPlanner.dryStep(probe, feet.getX(), feet.getY(), feet.getZ(), exit.getX(), exit.getZ());
            if (y == feet.getY() || y == feet.getY() - 1) return side;
        }
        return null;
    }

    static boolean canSeal(BlockPos feet, CellProbe probe, int spare) {
        if (at(probe, feet.down()) != SOLID || at(probe, feet.up(2)) != SOLID) return false;
        int missing = 0;
        for (var dir : Direction.Type.HORIZONTAL) {
            for (int dy = 0; dy <= 1; dy++) {
                var cell = at(probe, feet.offset(dir).up(dy));
                if (cell == PASSABLE) missing++;
                else if (cell != SOLID) return false;
            }
        }
        return missing > 0 && missing <= Math.min(spare, 4);
    }

    Action next(int tick, Vec3d pos, ThreatInfo threat, CellProbe probe, boolean disposableBlocks) {
        exhausted = false;
        BlockPos feet = BlockPos.ofFloored(pos);
        if (at(probe, feet.down()) != SOLID) return null;
        if (disposableBlocks) {
            BlockPos wall = barrier(feet, pos, threat, other, probe);
            if (wall != null) {
                var fortify = new Action(Kind.BARRIER, wall);
                if (attempt(fortify, tick)) return fortify;
            }
        }

        // Try a witnessed level or descending tread. A newly observed
        // continuation through a bend can make a previously failed step useful.
        var step = opening(tick, feet, pos, threat, probe);
        if (step != null) return step;
        var inspect = inspect(tick, feet, pos, threat, probe);
        if (inspect != null) return inspect;

        // Prefer a recess directly away, then a witnessed one-block exit.
        BlockPos cut = RangedCover.recess(feet, new Vec3d(threat.x(), threat.y(), threat.z()), probe);
        if (cut != null && separates(pos, cut, threat, other)) {
            var carve = new Action(Kind.CUT, cut);
            if (attempt(carve, tick)) return carve;
        }
        for (var dir : Direction.Type.HORIZONTAL) {
            var side = feet.offset(dir);
            if (!separates(pos, side, threat, other)) continue;
            int y = CombatPlanner.exitObstruction(feet.getX(), feet.getY(), feet.getZ(),
                dir.getOffsetX(), dir.getOffsetZ(), threat, probe);
            if (y == Integer.MIN_VALUE) continue;
            var clear = new Action(Kind.CUT, side.withY(y));
            if (attempt(clear, tick)) return clear;
        }
        // If the rear wall was protected, a lateral pocket may still open
        // a way out. Never cut support or open the wall toward either mob.
        for (var dir : Direction.Type.HORIZONTAL) {
            var side = feet.offset(dir);
            if (!separates(pos, side, threat, other) || at(probe, side.down()) != SOLID) continue;
            var low = at(probe, side);
            var high = at(probe, side.up());
            if (low != SOLID || high != SOLID && high != PASSABLE) continue;
            var clear = new Action(Kind.CUT, high == SOLID ? side.up() : side);
            if (attempt(clear, tick)) return clear;
        }
        return waitForChange(tick);
    }

    private Action opening(int tick, BlockPos feet, Vec3d pos, ThreatInfo threat, CellProbe probe) {
        Action best = null;
        double score = Double.NEGATIVE_INFINITY;
        for (var dir : Direction.Type.HORIZONTAL) {
            BlockPos next = feet.offset(dir);
            if (!separates(pos, next, threat, other)) continue;
            int y = CombatPlanner.dryStep(probe, feet.getX(), feet.getY(), feet.getZ(), next.getX(), next.getZ());
            if (y != feet.getY() && y != feet.getY() - 1) continue;
            var landing = next.withY(y);
            if (lowersToward(feet, landing, threat) || lowersToward(feet, landing, other)) continue;
            var action = new Action(Kind.STEP, landing);
            int exits = 0;
            for (var bend : Direction.Type.HORIZONTAL) {
                if (bend == dir.getOpposite()) continue;
                var beyond = landing.offset(bend);
                if (CombatPlanner.dryStep(probe, landing.getX(), y, landing.getZ(), beyond.getX(), beyond.getZ())
                        == Integer.MIN_VALUE || !separates(pos, beyond, threat, other)) continue;
                exits |= 1 << bend.ordinal();
            }
            int seen = runout.getOrDefault(landing, 0);
            if ((exits & ~seen) != 0) {
                runout.put(landing, seen | exits);
                deadlines.remove(action);
            }
            if (deadlines.getOrDefault(action, Integer.MAX_VALUE) <= tick) continue;
            double value = Math.min(gap(pos, next, threat), gap(pos, next, other))
                + (exits == 0 ? 0 : 1) - (feet.getY() - y);
            if (value > score) {
                best = action;
                score = value;
            }
        }
        return best != null && attempt(best, tick) ? best : null;
    }

    private Action inspect(int tick, BlockPos feet, Vec3d pos, ThreatInfo threat, CellProbe probe) {
        for (var dir : Direction.Type.HORIZONTAL) {
            BlockPos next = feet.offset(dir);
            if (at(probe, next) != PASSABLE || at(probe, next.up()) != PASSABLE) continue;
            BlockPos floor = at(probe, next.down()) == PASSABLE ? next.down(2) : next.down();
            if (at(probe, floor) == UNKNOWN) {
                var check = new Action(Kind.INSPECT, floor);
                if (attempt(check, tick)) return check;
            }
            if (!separates(pos, next, threat, other) || at(probe, floor) != SOLID) continue;
            BlockPos farther = next.offset(dir).down();
            if (at(probe, farther) == UNKNOWN) {
                var check = new Action(Kind.INSPECT, farther);
                if (attempt(check, tick)) return check;
            }
        }
        return null;
    }

    /** If the bank planner has no route, a single breathable side stroke
     * may reveal the next bank. Recheck the swept shoulders on every tick. */
    Action wet(int tick, Vec3d pos, ThreatInfo threat, ShoreExit.Probe probe, CellProbe sight) {
        exhausted = false;
        BlockPos surface = ShoreExit.surface(BlockPos.ofFloored(pos), probe);
        if (!ShoreExit.breathable(surface, probe) && !ShoreExit.dry(surface, probe)) return waitForChange(tick);
        for (int rise : new int[]{1, 0, -1}) {
            for (var dir : Direction.Type.HORIZONTAL) {
                BlockPos side = surface.offset(dir);
                if (!separates(pos, side, threat, other)) continue;
                BlockPos target = rise == 1 ? side.up() : side;
                if (rise == -1 ? !ShoreExit.breathable(target, probe) : !ShoreExit.dry(target, probe)) continue;
                if (!ShoreExit.clearLane(pos, Vec3d.ofBottomCenter(target), surface.getY(), .3, false, probe)) continue;
                var step = new Action(Kind.STEP, target);
                if (attempt(step, tick)) return step;
            }
        }
        // The bank selector treats unknown and obstructed cells alike. Only
        // ask for a new view where ordinary observations still have a gap.
        for (var dir : Direction.Type.HORIZONTAL) {
            BlockPos side = surface.offset(dir);
            if (!separates(pos, side, threat, other)) continue;
            if (ShoreExit.breathable(side, probe)) side = side.offset(dir);
            for (int dy = 0; dy <= 2; dy++) {
                BlockPos cell = side.up(dy);
                if (at(sight, cell) != UNKNOWN) continue;
                var look = new Action(Kind.INSPECT, cell);
                if (attempt(look, tick)) return look;
                break;
            }
        }
        return waitForChange(tick);
    }

    private static CombatPlanner.CellKind at(CellProbe probe, BlockPos p) {
        return probe.probe(p.getX(), p.getY(), p.getZ());
    }
}
