package io.gameharness.survival;

import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** One accepted throw. Only sightings of the same Eye can extend its track. */
final class EyeFlight {
    // Vanilla removes the Eye after 80 ticks. Allow time for its last client update.
    private static final int RELEASE_GAP = 86;
    static final double DIRECTION_SPAN = 4;
    private final Vec3d launch;
    private final int released;
    final FlightView view;
    private final int before;
    private int id;
    private Vec3d first;
    private Vec3d farthest;
    private Vec3d last;
    private int lastSeen;
    private boolean paid;
    private boolean descending;
    private Integer dropId;
    private Vec3d drop;
    private int dropSeen;
    private boolean landed;
    private double closest = Double.POSITIVE_INFINITY;
    private int advanced;

    EyeFlight(Vec3d launch, int tick, int carried) {
        this.launch = launch;
        released = tick;
        view = new FlightView(tick);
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

    // A sighting authorizes a short pickup attempt. Only inventory can settle it.
    boolean recovered(int carried) { return paid && carried >= before; }

    void observeDrop(int entityId, Vec3d pos, int tick) {
        observeDrop(entityId, pos, tick, false);
    }

    void observeDrop(int entityId, Vec3d pos, int tick, boolean grounded) {
        if (!paid || last == null || tick < nextThrowTick() - 12) return;
        if (dropId == null) {
            Vec3d offset = pos.subtract(last);
            if (offset.horizontalLengthSquared() > 25 || offset.y > 2 || offset.y < -16) {
                // A short track can end below foliage well before the drop.
                Vec3d expected = approach();
                if (expected == null || pos.subtract(expected).horizontalLengthSquared() > 16
                        || pos.y > expected.y + 11 || pos.y < expected.y - 12) return;
            }
            dropId = entityId;
        } else if (dropId != entityId) return;
        drop = pos;
        landed = grounded;
        dropSeen = tick;
    }

    Vec3d pickup(int tick) {
        return tick - dropSeen <= (landed ? 65 : 24) && tick < nextThrowTick() + 100 ? drop : null;
    }

    /** Bound pursuit by actual approach even if the item is visible on
     * an inaccessible branch. Falling in place does not count as progress. */
    boolean closingOnDrop(int tick, Vec3d pos, int carried) {
        Vec3d at = pickup(tick);
        if (at == null || descending || recovered(carried)) return false;
        double distance = at.subtract(pos).horizontalLength();
        if (distance + .35 < closest) {
            closest = distance;
            advanced = tick;
        }
        return tick - advanced < 32;
    }

    FlightView.Look glance(int tick, float yaw, float pitch, boolean falling) {
        // The glint can leave the viewport behind us before a usable
        // navigation bearing exists. A glimpse near the hand says which
        // way to turn, never where to walk or how far the Eye flew.
        var direction = paid && tick - lastSeen <= 12 ? observedDirection(.35) : null;
        int sector = direction == null ? -1 : FlightView.sector(direction);
        return view.glance(tick, yaw, pitch, sector, descending(), falling);
    }

    // Follow the measured direction before the drop appears. Keep some distance
    // so the Eye stays in view, and never steer to an inferred underground point.
    Vec3d approach() {
        Bearing ray = bearing();
        if (ray == null || descending || ray.span < DIRECTION_SPAN) return null;
        return new Vec3d(first.x + ray.dx * 12, first.y, first.z + ray.dz * 12);
    }

    // A fallen Eye can be below a lip. Keep the approach near the
    // observed flight even when the drop is still in mid-air.
    static Pathfinder.Goal contact(BlockPos from, BlockPos target, boolean pickup) {
        double start = Math.hypot(target.getX() - from.getX(), target.getZ() - from.getZ());
        double radius = pickup ? 1 : 5;
        boolean level = pickup && Math.abs(target.getY() - from.getY()) < 2;
        return new Pathfinder.Goal() {
            private double remaining(int x, int z) {
                return Math.hypot(x - target.getX(), z - target.getZ());
            }
            public boolean isSatisfied(int x, int y, int z) {
                return level ? target.getX() == x && target.getY() == y && target.getZ() == z : remaining(x, z) <= radius;
            }
            public double heuristic(int x, int y, int z) {
                return 4.5 * remaining(x, z) + (level ? 3 * Math.abs(y - target.getY()) : 0);
            }
            public boolean allowsStep(Pathfinder.Step step) {
                BlockPos end = step.to();
                return remaining(end.getX(), end.getZ()) <= start + 1.5 && step.toBreak().isEmpty()
                    && step.toPlace().isEmpty() && step.kind() != Pathfinder.MoveKind.SWIM;
            }
            public boolean acceptsPartial(int x, int y, int z) {
                return remaining(x, z) < start - 1;
            }
        };
    }

    /** Keep watching through short occlusions. A use accepted on the client alone proves nothing. */
    String advance(int tick, int carried) {
        paid |= carried < before;
        int elapsed = tick - released;
        if (!paid) return elapsed >= 40 ? "failed" : null;
        if (first == null) return elapsed >= 30 ? "partial" : null;
        if (stillFlying(tick) && tick - lastSeen < 14) return null;
        return descending || span(farthest) >= 6 ? "completed" : "partial";
    }

    Bearing bearing() { return observedDirection(2); }

    private Bearing observedDirection(double minimum) {
        if (!paid || first == null) return null;
        double length = span(farthest);
        if (length < minimum) return null;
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

    record Leg(double x, double z, int radius, boolean estimate) {
        double remaining(Vec3d at) { return Math.hypot(x - at.x, z - at.z); }
    }

    // Travel well along the first sighting while creating a lateral baseline.
    // Avoid tiny crossings where rounding or a short flight dominates the estimate.
    static Leg nextLeg(List<Bearing> bearings) {
        if (bearings.isEmpty() || bearings.getLast().span < DIRECTION_SPAN) return null;
        Bearing a = bearings.getLast();
        var target = a.span < 6 ? null : estimate(bearings.stream().filter(b -> b.span >= 6).toList());
        if (target != null) {
            double distance = Math.hypot(target.x - a.x, target.z - a.z);
            if (distance >= 12 && distance <= 3000 && target.crossing >= .035)
                return new Leg(target.x, target.z, 4, true);
        }
        // A shallow crossing involving a short track is still useful for travel.
        // Leave a fresh baseline and remeasure well before the uncertain crossing.
        var hint = estimate(bearings.stream().filter(b -> b.span >= DIRECTION_SPAN).toList());
        if (a.span >= 6 && hint != null && hint.crossing >= .02) {
            double distance = Math.hypot(hint.x - a.x, hint.z - a.z);
            if (distance > 450 && distance <= 3000) {
                double advance = Math.min(960, distance * .6);
                return new Leg(a.x + advance * a.dx - 48 * a.dz, a.z + advance * a.dz + 48 * a.dx, 10, false);
            }
        }
        // An almost exact reversal brackets a possible overshoot, but does
        // not identify the entrance. Bisect it with a new offset sighting.
        double along = a.span < 6 ? 150 : 256, lateral = a.span < 6 ? 76 : 112;
        if (bearings.size() >= 2) {
            Bearing b = bearings.get(bearings.size() - 2);
            double separation = (b.x - a.x) * a.dx + (b.z - a.z) * a.dz;
            if (b.span >= 6 && a.dx * b.dx + a.dz * b.dz < -.97 && separation > 0) {
                along = Math.clamp(separation / 2, 14, along);
                lateral = Math.clamp(along * .25, 8, 64);
            }
        }
        return new Leg(a.x + along * a.dx - lateral * a.dz, a.z + along * a.dz + lateral * a.dx,
            along < 40 ? 3 : 10, false);
    }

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
