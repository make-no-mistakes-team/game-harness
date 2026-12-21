package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.CellKind.*;

import io.gameharness.survival.CombatPlanner.CellProbe;
import io.gameharness.survival.CombatPlanner.ThreatInfo;
import io.gameharness.survival.CombatPlanner.ThreatKind;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Resolve a blocked retreat by changing footing or cover. This never dismisses
 * a hostile or gives a foreground action permission to use a menu. */
final class MeleeStandoff {
    enum Kind { BARRIER, STEP, CUT, INSPECT }
    record Action(Kind kind, BlockPos target) {}
    private final Set<Action> exhausted = new HashSet<>();
    private int since, lastTick, targetId, started;
    private double initialRange;
    private Vec3d anchor;
    private Action active;

    void reset() {
        active = null;
        anchor = null;
        exhausted.clear();
    }

    boolean ready(int tick, Vec3d pos, boolean dryGround, boolean underFire, ThreatInfo threat,
                  List<ThreatInfo> hazards) {
        if (!dryGround || underFire || threat == null || threat.occluded() || threat.dist() < 4.2
                || threat.kind() != ThreatKind.ZOMBIE && threat.kind() != ThreatKind.MELEE_OTHER) {
            reset();
            return false;
        }
        for (var other : hazards) {
            if (other.entityId() == threat.entityId()) continue;
            if (other.dist() <= (other.kind().isRanged() ? 18 : 9)) {
                reset();
                return false;
            }
        }
        // Looking around, turning a key on and off, or issuing another order
        // changes neither a stationary player's footing nor a mob's range.
        if (anchor == null || tick - lastTick > 4 || targetId != threat.entityId()
                || pos.squaredDistanceTo(anchor) > .64 || Math.abs(threat.dist() - initialRange) > .6) {
            reset();
            anchor = pos;
            initialRange = threat.dist();
            targetId = threat.entityId();
            since = tick;
        }
        lastTick = tick;
        return tick - since >= 24;
    }

    /** Keep one intention through a camera turn. If the step or placement
     * doesn't take, try another rather than continuously retrying the same face. */
    private boolean attempt(Action next, int tick) {
        if (exhausted.contains(next)) return false;
        if (!next.equals(active)) {
            active = next;
            started = tick;
        }
        int budget = switch (next.kind) {
            case INSPECT -> 14;
            case CUT -> 42;
            default -> 24;
        };
        if (tick - started < budget) return true;
        exhausted.add(next);
        active = null;
        return false;
    }

    void reject(Action action) {
        exhausted.add(action);
        active = null;
    }

    /** Keep an exit when closing a doorway. Don't seal the last opening of
     * a pocket or cut the player off from the only known dry tread. */
    static BlockPos barrier(BlockPos feet, ThreatInfo threat, CellProbe probe) {
        BlockPos side = RangedCover.wall(feet, new Vec3d(threat.x(), threat.y(), threat.z()));
        if (at(probe, side) == SOLID && at(probe, side.up()) == SOLID) return null;
        for (var dir : Direction.Type.HORIZONTAL) {
            BlockPos exit = feet.offset(dir);
            if (exit.equals(side)) continue;
            int y = CombatPlanner.dryStep(probe, feet.getX(), feet.getY(), feet.getZ(), exit.getX(), exit.getZ());
            if (y == feet.getY() || y == feet.getY() - 1) return side;
        }
        return null;
    }

    /** Last resort only: finish a small existing corner with expendable
     * stock, so the normal shelter controller can reopen the opposite side. */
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

    private static boolean tread(BlockPos feet, BlockPos to, CellProbe probe) {
        return at(probe, to) == PASSABLE && at(probe, to.up()) == PASSABLE
            && at(probe, to.down()) == SOLID && at(probe, feet.down()) == SOLID;
    }

    Action next(int tick, Vec3d pos, ThreatInfo threat, CellProbe probe, boolean disposableBlocks) {
        BlockPos feet = BlockPos.ofFloored(pos);
        if (at(probe, feet.down()) != SOLID) return null;
        if (disposableBlocks) {
            BlockPos wall = barrier(feet, threat, probe);
            if (wall != null) {
                var fortify = new Action(Kind.BARRIER, wall);
                if (attempt(fortify, tick)) return fortify;
            }
        }
        var opening = opening(feet, pos, threat, probe);
        if (opening != null && attempt(opening, tick)) return opening;

        // A single recess away from the contact can expose a side passage
        // or supply a floor for a new wall. The motor rechecks the cut.
        BlockPos cut = RangedCover.recess(feet, new Vec3d(threat.x(), threat.y(), threat.z()), probe);
        if (cut != null) {
            var carve = new Action(Kind.CUT, cut);
            if (attempt(carve, tick)) return carve;
        }
        // A protected or unbreakable recess can leave a different, witnessed
        // lateral exit with a single removable obstruction.
        for (var dir : Direction.Type.HORIZONTAL) {
            int y = CombatPlanner.exitObstruction(feet.getX(), feet.getY(), feet.getZ(),
                dir.getOffsetX(), dir.getOffsetZ(), threat, probe);
            if (y == Integer.MIN_VALUE) continue;
            var clear = new Action(Kind.CUT, feet.offset(dir).withY(y));
            if (attempt(clear, tick)) return clear;
        }
        return null;
    }

    /** A lateral step may reveal a bend. Don't close on the hostile or
     * step off the lip to get a better look. */
    private Action opening(BlockPos feet, Vec3d pos, ThreatInfo threat, CellProbe probe) {
        double minimum = Math.hypot(pos.x - threat.x(), pos.z - threat.z());
        Action best = null;
        double score = Double.NEGATIVE_INFINITY;
        for (var dir : Direction.Type.HORIZONTAL) {
            BlockPos next = feet.offset(dir);
            if (at(probe, next) != PASSABLE || at(probe, next.up()) != PASSABLE) continue;
            double gap = Math.hypot(next.getX() + .5 - threat.x(), next.getZ() + .5 - threat.z());
            boolean usable = gap >= minimum && tread(feet, next, probe);
            BlockPos floor = at(probe, next.down()) == PASSABLE ? next.down(2) : next.down();
            if (!usable && at(probe, floor) != UNKNOWN) continue;
            Action plan = usable ? new Action(Kind.STEP, next) : new Action(Kind.INSPECT, floor);
            if (exhausted.contains(plan)) continue;
            double value = gap + (usable ? 3 : 0);
            if (value > score) {
                best = plan;
                score = value;
            }
        }
        return best;
    }

    private static CombatPlanner.CellKind at(CellProbe probe, BlockPos p) {
        return probe.probe(p.getX(), p.getY(), p.getZ());
    }
}
