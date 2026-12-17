package io.gameharness.survival;

import java.util.List;
import net.minecraft.util.math.Vec3d;

/** One accepted throw. Only sightings of the same Eye can extend its track. */
final class EyeFlight {
    // Vanilla removes the Eye after 80 ticks. Allow time for its last client update.
    private static final int RELEASE_GAP = 86;
    private final Vec3d launch;
    private final int released;
    private final int before;
    private int id;
    private Vec3d first;
    private Vec3d farthest;
    private Vec3d last;
    private int lastSeen;
    private boolean paid;
    private boolean descending;

    EyeFlight(Vec3d launch, int tick, int carried) {
        this.launch = launch;
        released = tick;
        before = carried;
    }

    void observe(int entityId, int age, Vec3d pos, int tick) {
        if (first == null) {
            // Do not attribute an older Eye or one crossing the horizon to this use.
            if (age > tick - released + 1 || pos.squaredDistanceTo(launch) > 2.5 * 2.5) return;
            id = entityId;
            first = farthest = pos;
        } else if (entityId != id) return;
        last = pos;
        lastSeen = tick;
        if (span(pos) > span(farthest)) farthest = pos;
        if (pos.y < first.y - .4) descending = true;
    }

    private double span(Vec3d pos) {
        return Math.hypot(pos.x - first.x, pos.z - first.z);
    }

    Vec3d last() { return last; }
    boolean paid() { return paid; }
    boolean descending() { return paid && descending; }
    int nextThrowTick() { return released + RELEASE_GAP; }
    boolean stillFlying(int tick) { return tick < nextThrowTick(); }

    /** Keep watching through short occlusions. A use accepted on the client alone proves nothing. */
    String advance(int tick, int carried) {
        paid |= carried < before;
        int elapsed = tick - released;
        if (!paid) return elapsed >= 40 ? "failed" : null;
        if (first == null) return elapsed >= 30 ? "partial" : null;
        if (stillFlying(tick) && tick - lastSeen < 14) return null;
        return descending || span(farthest) >= 6 ? "completed" : "partial";
    }

    Bearing bearing() {
        if (!paid || first == null) return null;
        double length = span(farthest);
        if (length < 2) return null;
        // Fit to two observed positions, not the avatar's position (which can drift on release).
        return new Bearing(first.x, first.z, (farthest.x - first.x) / length,
            (farthest.z - first.z) / length, length);
    }

    record Bearing(double x, double z, double dx, double dz, double span) {
        double degrees() {
            return (Math.round(Math.toDegrees(Math.atan2(dz, dx)) * 100) + 36000) % 36000 / 100.0;
        }
    }

    record Estimate(double x, double z, double crossing) {}

    /** Intersect forward rays, favoring a wide crossing with the latest bearing. */
    static Estimate estimate(List<Bearing> bearings) {
        if (bearings.size() < 2) return null;
        Bearing a = bearings.getLast();
        Estimate best = null;
        for (int i = 0; i < bearings.size() - 1; i++) {
            Bearing b = bearings.get(i);
            double x = b.x - a.x, z = b.z - a.z;
            double cross = a.dx * b.dz - a.dz * b.dx;
            // Repeated throws from one spot and near-parallel rays amplify tiny sighting errors.
            if (x * x + z * z < 64 || Math.abs(cross) < .015
                    || best != null && Math.abs(cross) <= best.crossing) continue;
            double alongA = (x * b.dz - z * b.dx) / cross;
            double alongB = (x * a.dz - z * a.dx) / cross;
            if (alongA <= 0 || alongB <= 0) continue;
            best = new Estimate(a.x + alongA * a.dx, a.z + alongA * a.dz, Math.abs(cross));
        }
        return best;
    }
}
