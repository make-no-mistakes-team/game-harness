package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A crossing belongs to a journey, even when no far bank was in sight
 * at launch. A course over open water must have a stopping condition. */
final class BoatCourse {
    record Mark(double x, double z, double radius) {
        double remaining(Vec3d pos) { return Math.hypot(pos.x - x, pos.z - z); }
        double bearing(Vec3d pos) { return Math.atan2(z - pos.z, x - pos.x); }
    }

    private final Vec3d start;
    private final Task owner;
    private Mark mark;
    private int since;
    private double best = Double.POSITIVE_INFINITY;
    private boolean seekingShore;
    private BlockPos coast;
    private int approaching;
    private int lastTurn;
    private int reading = -1;
    private String result, reason;

    private BoatCourse(Task owner, Vec3d start, Mark mark, int tick) {
        this.owner = owner;
        this.start = start;
        this.mark = mark;
        since = tick;
    }

    static boolean canDepart(Task job, int remaining, boolean knownBank) {
        if (knownBank) return true;
        // A brief look around is not an ocean expedition. A known landing
        // is still usable by a short survey or a local detour.
        return job != null && !"local".equals(job.source()) &&
            (job.kind() != TaskKind.EXPLORE || job.count() == 0 || remaining >= 24);
    }

    static BoatCourse begin(Task task, Vec3d from, BoatCrossing.Launch launch, int remaining,
                            EyeFlight.Leg leg, int tick) {
        if (launch.destination() != null || task == null) return null;
        Mark target;
        if (EyeSearch.searching(task) && leg != null) {
            target = marker(leg);
        } else if (task.pos() != null && (task.kind() == TaskKind.NAVIGATE || task.kind() == TaskKind.USE_ITEM)
                && task.pos().toBottomCenterPos().subtract(from).horizontalLength() > 10) {
            target = new Mark(task.pos().getX() + .5, task.pos().getZ() + .5, Math.max(4, task.count()));
        } else {
            double length = task.kind() == TaskKind.EXPLORE && task.count() > 0 ? remaining : 240;
            target = new Mark(from.x + length * Math.cos(launch.course()), from.z + length * Math.sin(launch.course()), 5);
        }
        return new BoatCourse(task, from, target, tick);
    }

    private static Mark marker(EyeFlight.Leg leg) {
        return new Mark(leg.x(), leg.z(), leg.radius());
    }

    boolean reading() { return reading >= 0; }
    boolean readingExpired(int tick) { return reading() && tick - reading > 240; }
    boolean landing() { return seekingShore; }
    boolean owns(Task job) { return owner == job; }
    String result() { return result; }
    String reason() { return reason; }

    void land(String outcome, String detail) {
        if (result == null) {
            result = outcome;
            reason = detail;
        }
        reading = -1;
        seekingShore = true;
    }

    void follow(EyeFlight.Leg leg, int tick) {
        if (seekingShore) return;
        mark = marker(leg);
        best = Double.POSITIVE_INFINITY;
        reading = -1;
        since = tick;
    }

    /** Stop rowing before the mark. The hull coasts several blocks after
     * the keys are released. On a replacement, finish only a safe landing. */
    void update(Task job, boolean retiring, Vec3d pos, int tick) {
        if (retiring || !owns(job)) {
            land("partial", "seeking shore after a change of destination");
            return;
        }
        if (seekingShore || reading()) return;
        double distance = mark.remaining(pos);
        if (distance + 2 < best) {
            best = distance;
            since = tick;
        }
        if (distance <= mark.radius + (EyeSearch.searching(job) ? 1 : 5)) {
            if (EyeSearch.searching(job)) reading = tick;
            else seekingShore = true;
        } else if (tick - since > 140) land("partial", "boat could not close on its destination");
    }

    // Only sighted blocks or the launch point supply a bearing. The helm
    // must independently check a usable lane and dry landing on approach.
    double heading(Vec3d pos, int waterY, Iterable<BlockPos> ground, int tick) {
        if (!seekingShore) return mark.bearing(pos);
        if (coast != null && tick - approaching < 80) return toward(pos, coast);
        if (coast == null && tick - lastTurn < 10) return home(pos);
        lastTurn = tick;
        double bestScore = Double.POSITIVE_INFINITY;
        BlockPos bestBank = null;
        for (var p : ground) {
            if (p.getY() < waterY || p.getY() > waterY + 2) continue;
            var at = p.toCenterPos();
            double d = at.subtract(pos).horizontalLength();
            if (d > 100 || d < .5 || coast != null && p.getSquaredDistance(coast) < 9 && d > 9) continue;
            double score = d + .45 * mark.remaining(at);
            if (score < bestScore) {
                bestBank = p.toImmutable();
                bestScore = score;
            }
        }
        coast = bestBank;
        approaching = tick;
        return coast == null ? home(pos) : toward(pos, coast);
    }

    private static double toward(Vec3d pos, BlockPos p) {
        return Math.atan2(p.getZ() + .5 - pos.z, p.getX() + .5 - pos.x);
    }

    private double home(Vec3d pos) { return Math.atan2(start.z - pos.z, start.x - pos.x); }
}
