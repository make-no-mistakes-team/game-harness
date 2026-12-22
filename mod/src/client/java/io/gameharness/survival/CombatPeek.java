package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;

import java.util.List;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** One short change of viewpoint for a late material order. No route,
 * attack target or extension of hostile memory is created by a peek. */
final class CombatPeek {
    record View(Vec3d point, Approach step) {}
    private int start = -1, progress, id, sign;
    private Vec3d origin;
    private double best;
    private boolean done;

    View choose(int tick, Vec3d pos, float yaw, boolean blocking, List<ThreatInfo> hazards,
                CellProbe probe, Predicate<BlockPos> safe) {
        if (done || start >= 0 && tick - start >= 44) return null;
        ThreatInfo seen = null;
        for (var t : hazards) {
            if (t.occluded() && t.kind() == ThreatKind.BLAZE && t.memoryAgeTicks() > 0
                    && t.memoryAgeTicks() <= 90 && t.dist() >= 7 && t.dist() <= 18) {
                if (seen != null) return null;
                seen = t;
            } else if (t.firingLine() || t.blastRisk() || t.tridentRisk() || t.dist() <= 12) return null;
        }
        if (seen == null || start >= 0 && id != seen.entityId()) return null;
        var feet = RangedCover.groundedFeet(pos, probe);
        if (!safe.test(feet) || !RangedCover.clearBody(probe, pos, feet.getY())) return null;
        if (start < 0) {
            start = progress = tick;
            id = seen.entityId();
            origin = pos;
        }
        var point = new Vec3d(seen.x(), seen.y() + 1.1, seen.z());
        double moved = pos.subtract(origin).horizontalLength();
        if (moved >= 1.5 || Math.abs(origin.y - pos.y) > .25) return stop();
        if (moved > best + .08) {
            best = moved;
            progress = tick;
        }
        if (tick - progress > 14) return stop();
        // While raising the shield turn first, so that a lateral key
        // cannot walk straight into the remembered firing line.
        double head = Math.toRadians(yaw);
        var line = point.subtract(pos);
        if (!blocking || (-Math.sin(head) * line.x + Math.cos(head) * line.z) < .94 * line.horizontalLength())
            return new View(point, null);
        Approach choice = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (int side : new int[]{-1, 1}) {
            if (sign != 0 && side != sign) continue;
            double dx = side * Math.cos(head), dz = side * Math.sin(head);
            var last = feet;
            for (double d = .25; d <= 1.5; d += .25) {
                var next = pos.add(dx * d, 0, dz * d);
                var at = BlockPos.ofFloored(next).withY(feet.getY());
                if (!safe.test(at) || !RangedCover.clearBody(probe, next, feet.getY())
                        || dryStep(probe, last.getX(), feet.getY(), last.getZ(), at.getX(), at.getZ()) != feet.getY()
                        || next.distanceTo(point) < origin.distanceTo(point) - .25) break;
                last = at;
                if (d < .5 || moved + d > 1.75) continue;
                double score = d + (clearAngle(next, point, probe) ? 3 : 0);
                if (score > bestScore) {
                    bestScore = score;
                    choice = new Approach(dx, dz, false, false);
                }
            }
        }
        if (choice == null) return stop();
        sign = choice.dx() * Math.cos(head) + choice.dz() * Math.sin(head) > 0 ? 1 : -1;
        return new View(point, choice);
    }

    private static boolean clearAngle(Vec3d at, Vec3d point, CellProbe probe) {
        var eye = at.add(0, 1.55, 0);
        var ray = point.subtract(eye).normalize();
        for (double d = .25; d <= 3; d += .25) {
            var p = BlockPos.ofFloored(eye.add(ray.multiply(d)));
            if (probe.probe(p.getX(), p.getY(), p.getZ()) != CellKind.PASSABLE) return false;
        }
        return true;
    }

    private View stop() {
        done = true;
        return null;
    }
}
