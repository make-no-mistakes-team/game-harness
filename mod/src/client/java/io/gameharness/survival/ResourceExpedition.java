package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A continuing surface search. A distance target isn't a claim of discovery. */
final class ResourceExpedition {
    record Snapshot(String phase, String need, int bearingDegrees, int netBlocks, int bestNetBlocks, int creditedBlocks, int targetBlocks,
                    String reason, String startBiome, int biomeChanges, String previousBiome) {}

    private Vec3d origin, previous;
    private double east, south;
    private BlockPos point, lead;
    private String startBiome, biome, previousBiome, reason;
    private int changes, net, best, stalled;
    private int previousTick = -1;
    private double bearing = Double.NaN, highWater, forwardOffset;
    private boolean wood, redirecting, trunk, paused;
    private String purpose;
    private int targetBlocks;

    static boolean directed(Task task) {
        return task != null && task.kind() == TaskKind.EXPLORE && task.target() != null
            && task.target().startsWith("seek:") && task.target().length() > 5;
    }

    static boolean surfaceScout(Task task) {
        return task != null && task.kind() == TaskKind.EXPLORE && !"local".equals(task.source())
            && ("surface".equalsIgnoreCase(task.target()) || "explore".equalsIgnoreCase(task.target()));
    }

    static boolean measured(Task task) { return directed(task) || surfaceScout(task); }

    int netBlocks() { return net; }
    int creditedBlocks() { return Math.min(net, travelBlocks()); }
    boolean reached() { return targetBlocks > 0 && creditedBlocks() >= targetBlocks; }

    private double forward() { return east * Math.cos(bearing) + south * Math.sin(bearing); }

    /** A requested reversal can earn travel time, never distance toward the quota. */
    int travelBlocks() {
        return point == null || !hasBearing() ? net : Math.max(0, (int) Math.floor(forwardOffset + forward() + 1e-6));
    }

    static boolean supports(Task task) {
        return task != null && (task.kind() == TaskKind.GATHER_WOOD
            || task.kind() == TaskKind.EXPLORE && "surface".equalsIgnoreCase(task.target()) || measured(task));
    }

    boolean needsWood() { return wood; }
    boolean hasBearing() { return Double.isFinite(bearing); }
    double bearing() { return bearing; }

    boolean foundWood(BlockPos reachableLog) {
        if (!wood || reachableLog == null) return false;
        reset();
        return true;
    }

    void reset() {
        origin = previous = null;
        purpose = null;
        targetBlocks = 0;
        east = south = 0;
        point = lead = null;
        previousBiome = null;
        changes = net = best = stalled = 0;
        previousTick = -1;
        paused = false;
        highWater = 0;
        bearing = Double.NaN;
        wood = redirecting = trunk = false;
    }

    /** Sample the model's direction once. Passing the supplied point must not cause a U-turn. */
    boolean request(Task task, Vec3d from) {
        if (directed(task)) {
            String next = task.target().substring(5).strip();
            if (!next.equals(purpose)) reset();
            purpose = next;
            targetBlocks = Math.max(0, task.count());
        } else if (purpose != null) {
            reset();
        }
        if (task.kind() == TaskKind.GATHER_WOOD) {
            wood = true;
            targetBlocks = 0; // A supply quota is settled by inventory, never distance.
        } else if (surfaceScout(task) && !wood) targetBlocks = Math.max(0, task.count());
        if (paused && origin != null) resume(from);
        BlockPos direction = task.pos();
        if (direction == null || point != null && direction.getX() == point.getX() && direction.getZ() == point.getZ()) return false;
        double dx = direction.getX() + .5 - from.x, dz = direction.getZ() + .5 - from.z;
        point = direction.toImmutable();
        if (dx * dx + dz * dz < 1) return false;
        setBearing(Math.atan2(dz, dx), "model bearing");
        return true;
    }

    void choose(double heading) {
        setBearing(heading, redirecting ? "trying a different exit after a blocked approach"
            : wood ? "no usable tree here; searching new ground" : "scouting new ground");
    }

    private void setBearing(double heading, String why) {
        // Redrawing a bearing must not convert previous sideways travel into
        // progress. A requested reversal can still earn fresh travel time.
        int credit = Math.min(net, travelBlocks());
        bearing = heading;
        forwardOffset = credit - forward();
        reason = why;
        redirecting = false;
        stalled = 0;
        highWater = Double.NEGATIVE_INFINITY;
    }

    /** Use a sighting once, not every nearby leaf as the player passes a crown. */
    boolean follow(Vec3d from, BlockPos seen, boolean log) {
        if (!wood || point != null || redirecting || seen == null
                || lead != null && (trunk || !log) && lead.getSquaredDistance(seen) <= 12 * 12) return false;
        double dx = seen.getX() + .5 - from.x, dz = seen.getZ() + .5 - from.z;
        if (dx * dx + dz * dz < 6 * 6) return false;
        lead = seen;
        trunk = log;
        setBearing(Math.atan2(dz, dx), log ? "observed trunk" : "observed canopy");
        return true;
    }

    void pause() {
        paused = true;
        previousTick = -1;
    }

    // An interrupted search keeps only the component still outstanding along
    // its original displacement. A return on another order can cancel credit
    // but that order's distance cannot appear again on the next outward step.
    static double retainedFraction(Vec3d origin, Vec3d previous, Vec3d pos, double east, double south) {
        double credited = Math.hypot(east, south);
        if (credited == 0) return 0;
        double dx = previous.x - origin.x, dz = previous.z - origin.z;
        double before = Math.hypot(dx, dz);
        if (before == 0) return 0;
        // After a non-counting relocation the credited vector and real offset
        // can differ. Cap at BOTH the old and new world displacement.
        double along = ((pos.x - origin.x) * dx + (pos.z - origin.z) * dz) / before;
        return Math.clamp(Math.min(before, along) / credited, 0, 1);
    }

    private void resume(Vec3d pos) {
        if (pos.x == previous.x && pos.z == previous.z) return;
        double keep = retainedFraction(origin, previous, pos, east, south);
        previous = pos;
        // A relocation can cancel forward credit, never add to it by
        // cancelling a negative projection after a requested reversal.
        if (point != null && hasBearing()) forwardOffset += Math.min(0, forward()) * (1 - keep);
        east *= keep;
        south *= keep;
        int remaining = (int) Math.hypot(east, south);
        if (remaining < net) {
            highWater = point == null ? remaining : forward();
            stalled = 0;
        }
        net = remaining;
    }

    void observe(Vec3d pos, String here, int tick) {
        if (previousTick == tick) return;
        if (!paused && previous != null && (previousTick + 1 != tick || previous.squaredDistanceTo(pos) > 4)) pause();
        previousTick = tick;
        observe(pos, here);
    }

    void observe(Vec3d pos, String here) {
        if (origin == null) {
            origin = pos;
            startBiome = biome = here;
        } else if (paused) {
            resume(pos);
            biome = here;
        } else if (!biome.equals(here)) {
            previousBiome = biome;
            biome = here;
            changes++;
        }
        if (!paused && previous != null) {
            east += pos.x - previous.x;
            south += pos.z - previous.z;
        }
        previous = pos;
        paused = false;
        // A trip on another order earns no search distance. Returning to the start still cancels it.
        net = (int) Math.min(Math.hypot(east, south), Math.hypot(pos.x - origin.x, pos.z - origin.z));
        best = Math.max(best, net);
    }

    /** Only actual search ticks spend the patience for a leg. An explicit reversal
     * can legitimately head back toward the start, so measure its forward projection. */
    boolean reconsider(Vec3d pos, SurfaceCourse course) {
        if (course.takeImpasse()) {
            // Exhausting local exits doesn't revoke a supplied bearing.
            redirecting = point == null;
            course.confined(pos);
        }
        if (redirecting) return true;
        double gain = point == null ? net : forward();
        if (gain >= highWater + 4) {
            highWater = gain;
            stalled = 0;
        } else if (++stalled >= 200) {
            course.confined(pos);
            stalled = 0;
        }
        return false;
    }

    boolean allows(double candidate, boolean detour) {
        return !hasBearing() || redirecting || detour || Math.cos(candidate - bearing) >= -.05;
    }

    double headingScore(Vec3d pos, double candidate, boolean detour) {
        if (!hasBearing()) return 0;
        double alignment = Math.cos(candidate - bearing);
        double score = redirecting ? -100 * Math.max(0, alignment) : (detour ? 30 : 105) * alignment;
        if (origin != null && net >= 12 && point == null && lead == null) {
            double outward = Math.atan2(pos.z - origin.z, pos.x - origin.x);
            score += 24 * Math.cos(candidate - outward);
        }
        return score;
    }

    Snapshot snapshot(boolean active, SurfaceCourse course) {
        return snapshot(active, course.selecting() || course.committed() || course.swimming(), course.blocked());
    }

    Snapshot snapshot(boolean active, boolean detour, boolean blocked) {
        if (origin == null) return null;
        String need = purpose != null ? purpose : wood ? "wood" : "surface";
        if (!hasBearing()) return new Snapshot(active ? "blocked" : "paused", need,
            -1, net, best, creditedBlocks(), targetBlocks, "looking for a safe way out", startBiome, changes, previousBiome);
        String phase = !active ? "paused" : redirecting || blocked ? "blocked" : detour ? "detour" : "searching";
        return new Snapshot(active && reached() ? "distance_reached" : phase, need, Math.floorMod((int) Math.round(Math.toDegrees(bearing)), 360),
            net, best, creditedBlocks(), targetBlocks, point == null ? reason : reason + ", " + travelBlocks()
                + " blocks credited along requested bearings", startBiome, changes, previousBiome);
    }
}
