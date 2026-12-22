package io.gameharness.survival;

import io.gameharness.survival.CombatPlanner.Approach;
import io.gameharness.survival.CombatPlanner.CellKind;
import io.gameharness.survival.CombatPlanner.CellProbe;
import io.gameharness.survival.CombatPlanner.ThreatInfo;
import io.gameharness.survival.CombatPlanner.ThreatKind;
import java.util.List;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A shield buys time for a retreat. Credit a wider gap, not a shield impact
 * or distance walked while the closest archer keeps pace. */
final class ShieldRetreat {
    record Lane(Approach input, Vec3d destination, int depth, int screened, double gain, double score) {}

    private Vec3d anchor;
    private double initialGap;
    private int since, seen, openUntil, nextOpening, lastRelease;
    private double dx, dz;

    private BlockPos tread;
    private int edgeTick, edgeSince, edgeShooter, edgeProgress;
    private double edgeDistance;

    void reset() {
        tread = null;
        anchor = null;
        dx = dz = 0;
        openUntil = nextOpening = -1;
    }

    boolean pressured(int tick, Vec3d pos, List<ThreatInfo> threats, boolean incoming) {
        if (incoming) openUntil = -1;
        double gap = Double.POSITIVE_INFINITY;
        int archers = 0;
        for (var t : threats) {
            if (t.blastRisk() || t.tridentRisk()) {
                reset();
                return false;
            }
            if (!t.occluded() && t.kind() == ThreatKind.SKELETON && t.dist() <= 18) {
                gap = Math.min(gap, Math.hypot(pos.x - t.x(), pos.z - t.z()));
                archers++;
            }
        }
        if (archers == 0) {
            if (tick - seen > 16) reset();
            return false;
        }
        if (anchor == null || tick - seen > 16
                || gap > initialGap + 1.5 && Math.hypot(pos.x - anchor.x, pos.z - anchor.z) >= 1.5) {
            anchor = pos;
            initialGap = gap;
            since = tick;
            dx = dz = 0;
        }
        seen = tick;
        return gap <= 3 || tick - since >= (archers >= 2 ? 18 : 32);
    }

    /** Vanilla bow attacks take 20 ticks to draw. Recheck every archer
     * independently and leave time to warm the shield before the next shot.
     * A negative age means the shooter or weapon is not accounted for. */
    static boolean lull(List<ThreatInfo> hazards, boolean incoming, ToIntFunction<ThreatInfo> bowAge) {
        if (incoming) return false;
        boolean seen = false;
        for (var t : hazards) {
            if (!t.kind().isRanged()) {
                if (t.dist() < (t.kind().isFast() || t.kind() == ThreatKind.CREEPER ? 9 : 6)) return false;
                continue;
            }
            if (t.dist() > 18) continue;
            if (t.occluded() || t.kind() != ThreatKind.SKELETON) return false;
            int age = bowAge.applyAsInt(t);
            if (age < 0 || age > 7) return false;
            seen = true;
        }
        return seen;
    }

    /** At most one short opening in a draw cycle, even if a shooter
     * flickers in and out of view. A new shot cancels the rest immediately. */
    boolean release(int tick, boolean safe) {
        if (!safe) {
            openUntil = -1;
            return false;
        }
        if (tick <= openUntil && tick == lastRelease + 1) {
            lastRelease = tick;
            return true;
        }
        if (tick < nextOpening) return false;
        lastRelease = tick;
        openUntil = tick + 5;
        nextOpening = tick + 24;
        return true;
    }

    void rearm() { openUntil = -1; }

    /** Never chase a counter. It must already be under the crosshair,
     * obstructing the retreat and plausibly removable in one full swing. */
    static boolean finishingHit(Lane lane, double reach, float cooldown, double attack,
                                 float remaining, int armor, boolean aligned) {
        return aligned && (lane == null || lane.depth == 1 && lane.screened == 0)
            && reach <= 1.8 && cooldown >= .99f && attack >= 6.5 && armor == 0
            && remaining > 0 && remaining <= attack * .75;
    }

    /** Only full blocks on both the torso and head rays count as cover.
     * This is a conservative movement preference, never immunity from shots. */
    static boolean screened(Vec3d at, ThreatInfo shooter, Predicate<BlockPos> wall) {
        double x = shooter.x() - at.x, z = shooter.z() - at.z;
        double gap = Math.hypot(x, z);
        for (double d = .6; d < Math.min(4, gap - .35); d += .4) {
            double f = d / gap;
            double y = at.y + (shooter.y() - at.y) * f;
            double px = at.x + x * f, pz = at.z + z * f;
            if (wall.test(BlockPos.ofFloored(px, y + .65 + .85 * f, pz))
                    && wall.test(BlockPos.ofFloored(px, y + 1.55, pz))) return true;
        }
        return false;
    }

    /** A grounded heel can overlap a diagonal tread while both side cells
     * are drops. Recenter under sneak on that same block. This is not a
     * diagonal route or permission to cross a gap to another block. */
    Approach recoverEdge(int tick, Vec3d pos, float yaw, List<ThreatInfo> threats, CellProbe probe,
                         boolean trapped, boolean opening) {
        if (threats.size() != 1) return null;
        var shooter = threats.getFirst();
        if (shooter.kind() != ThreatKind.SKELETON || shooter.occluded() || shooter.dist() <= 4
                || !shooter.firingLine() || Math.abs(pos.y - Math.floor(pos.y)) > .001) return null;
        var feet = BlockPos.ofFloored(pos);
        int y = feet.getY();
        // A brief interruption can finish after we center on the tread.
        // Keep the original deadline and recheck overlap and support below.
        if (tread == null || tick - edgeTick > 8 || edgeShooter != shooter.entityId()) {
            if (!trapped || probe.probe(feet.getX(), y - 1, feet.getZ()) != CellKind.PASSABLE) return null;
            tread = null;
            double nearest = Double.POSITIVE_INFINITY;
            for (int x = (int) Math.floor(pos.x - .3f); x <= Math.floor(pos.x + .3f); x++) {
                for (int z = (int) Math.floor(pos.z - .3f); z <= Math.floor(pos.z + .3f); z++) {
                    if (CombatPlanner.dryStep(probe, x, y, z, x, z) != y) continue;
                    double d = Math.hypot(x + .5 - pos.x, z + .5 - pos.z);
                    if (d < nearest) {
                        nearest = d;
                        tread = new BlockPos(x, y, z);
                    }
                }
            }
            if (tread == null) return null;
            edgeSince = edgeProgress = tick;
            edgeDistance = nearest;
            edgeShooter = shooter.entityId();
        }
        edgeTick = tick;
        int x = tread.getX(), z = tread.getZ();
        double tx = x + .5 - pos.x, tz = z + .5 - pos.z;
        if (tick - edgeSince >= 90 || y != tread.getY() || Math.abs(tx) >= .5 + .3f || Math.abs(tz) >= .5 + .3f
                || CombatPlanner.dryStep(probe, x, y, z, x, z) != y
                || !RangedCover.clearBody(probe, pos, y)) return null;

        double distance = Math.hypot(tx, tz);
        if (distance > .12) {
            // A crouched shield walk still covers about .13 per ten ticks.
            // A missed tread or collision cannot keep paying for another try.
            if (distance < edgeDistance - .08) {
                edgeDistance = distance;
                edgeProgress = tick;
            }
            if (tick - edgeProgress >= 16) return null;
            double angle = Math.atan2(-tx, tz);
            double bearing = Math.toRadians(yaw);
            double key = bearing + Math.rint((angle - bearing) / (Math.PI / 4)) * (Math.PI / 4);
            double dx = -Math.sin(key), dz = Math.cos(key);
            if (!RangedCover.clearBody(probe, pos.add(.12 * dx, 0, .12 * dz), y)) return null;
            return new Approach(dx, dz, false, false);
        }

        // Re-evaluate the rise from firm ground. Gaining height over a
        // lower archer can shorten horizontal range. Require a real landing
        // and runout between shots, never a hop off the overlapping heel.
        if (!opening || shooter.y() > y - 2) return null;
        Approach best = null;
        double gap = 4;
        for (int i = 0; i < 8; i++) {
            double angle = Math.toRadians(yaw + 45 * i);
            double dx = -Math.sin(angle), dz = Math.cos(angle);
            int bx = (int) Math.floor(pos.x + dx), bz = (int) Math.floor(pos.z + dz);
            if (Math.abs(bx - x) + Math.abs(bz - z) != 1
                    || CombatPlanner.dryStep(probe, x, y, z, bx, bz) != y + 1
                    || !CombatPlanner.safeLaunch(probe, x, y, z, bx, bz,
                        (int) Math.floor(pos.x + 2 * dx), (int) Math.floor(pos.z + 2 * dz))
                    || !RangedCover.clearBody(probe, pos.add(dx, 1, dz), y + 1)) continue;
            double range = Math.hypot(y + 1 - shooter.y(),
                Math.hypot(bx + .5 - shooter.x(), bz + .5 - shooter.z()));
            if (range > gap) {
                best = new Approach(dx, dz, true, false);
                gap = range;
            }
        }
        return best;
    }

    /** Score the actual eight key directions at this yaw. Account for
     * every intermediate tread and the closest pursuer at the destination. */
    Lane choose(Vec3d pos, float yaw, List<ThreatInfo> threats, CellProbe probe,
                Predicate<BlockPos> wall, RetreatCourse course) {
        Lane best = null;
        double nearest = Double.POSITIVE_INFINITY;
        for (var t : threats) nearest = Math.min(nearest, Math.hypot(pos.x - t.x(), pos.z - t.z()));
        if (!Double.isFinite(nearest)) return null;
        var feet = RangedCover.groundedFeet(pos, probe);
        for (int i = 0; i < 8; i++) {
            double angle = Math.toRadians(yaw + 45 * i);
            double ux = -Math.sin(angle), uz = Math.cos(angle);
            if (course.blocked(ux, uz)) continue;
            int x = feet.getX(), y = feet.getY(), z = feet.getZ();
            boolean jump = false;
            int depth = 0;
            for (int d = 1; d <= 4; d++) {
                double px = pos.x + d * ux, pz = pos.z + d * uz;
                int bx = (int) Math.floor(px), bz = (int) Math.floor(pz);
                if (x == bx && z == bz) continue;
                int by = CombatPlanner.dryStep(probe, x, y, z, bx, bz);
                if (by == Integer.MIN_VALUE) break;
                if (depth == 0 && by > y) {
                    if (!CombatPlanner.safeLaunch(probe, x, y, z, bx, bz,
                            (int) Math.floor(pos.x + 2 * ux), (int) Math.floor(pos.z + 2 * uz))) break;
                    jump = true;
                }
                Vec3d candidate = new Vec3d(px, by, pz);
                double gap = Double.POSITIVE_INFINITY;
                boolean closes = false;
                int panels = 0;
                for (var t : threats) {
                    double start = Math.hypot(pos.x - t.x(), pos.z - t.z());
                    double end = Math.hypot(px - t.x(), pz - t.z());
                    if (end < start && (end < 3.5 || t.blastRisk())) {
                        closes = true;
                        break;
                    }
                    gap = Math.min(gap, end);
                    if (t.kind().isRanged() && !t.occluded() && screened(candidate, t, wall)) panels++;
                }
                if (closes) break;
                depth++;
                x = bx;
                y = by;
                z = bz;
                double gain = gap - nearest;
                if (gain < .45 && (panels == 0 || gain < -.35)) continue;
                double score = gain * 3 + panels * 5 + Math.min(depth, 3) + 2 * (ux * dx + uz * dz)
                    - Math.abs(by - pos.y) - (jump ? .8 : 0);
                if (best == null || score > best.score) {
                    best = new Lane(new Approach(ux, uz, jump, depth > 1), candidate, depth, panels, gain, score);
                }
            }
        }
        if (best != null) {
            dx = best.input.dx();
            dz = best.input.dz();
        }
        return best;
    }
}
