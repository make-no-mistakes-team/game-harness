package io.gameharness.survival;

import java.util.HashSet;
import java.util.Set;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A survey measures exploration, not eligibility for a cave, descent or portal order. */
final class SurfaceSurvey {
    record Snapshot(String phase, int netBlocks, int targetBlocks, int bearingDegrees, int blockedBearings,
                    int distanceWalked, int activeSeconds, int sectorsVisited, boolean newTerrainRecently,
                    int bestNetBlocks, int secondsWithoutGain) {}

    private final Set<Long> sectors = new HashSet<>();
    private Vec3d origin, previous;
    private int previousTick, targetBlocks, activeTicks, lastNewSector, lastGain;
    private double landX, landZ, distance, bearing;
    private int netBlocks, bestBlocks, blockedMask;
    private boolean active, impasse, poolFound, redirected;
    private long sector = Long.MIN_VALUE;

    /** Positive distances are revisable net targets; zero leaves distance open-ended. */
    void request(int target, Vec3d from, BlockPos direction) {
        active = true;
        poolFound = impasse = false;
        targetBlocks = Math.max(0, target);
        if (direction != null) {
            double dx = direction.getX() + .5 - from.x, dz = direction.getZ() + .5 - from.z;
            if (dx * dx + dz * dz >= 1) redirect(Math.atan2(dz, dx));
        }
    }

    void pause() {
        active = false;
        previous = null;
    }

    void redirect(double heading) {
        bearing = heading;
        redirected = true;
    }

    void blocked() { impasse = true; }
    void poolFound(boolean found) { poolFound = found; }
    boolean reached() { return targetBlocks > 0 && netBlocks >= targetBlocks; }
    boolean pending() { return active && !poolFound && !reached() && !impasse; }
    boolean underway() { return pending() && origin != null; }
    double bearing() { return bearing; }
    boolean hasBearing() { return origin != null || redirected; }

    Snapshot snapshot() {
        String phase = poolFound ? "pool_found" : impasse ? "impasse" : reached() ? "complete"
            : !active ? (origin == null ? "idle" : "paused") : origin == null ? "seeking_surface" : "surveying";
        return new Snapshot(phase, netBlocks, targetBlocks,
            Math.floorMod((int) Math.round(Math.toDegrees(bearing)), 360), Integer.bitCount(blockedMask),
            (int) distance, activeTicks / 20, sectors.size(), !sectors.isEmpty() && activeTicks - lastNewSector < 300,
            bestBlocks, (activeTicks - lastGain) / 20);
    }

    void observe(Vec3d pos, int tick, boolean drySurface, double initialHeading) {
        if (!pending() || previousTick == tick && previous != null) return;
        if (!drySurface) {
            previous = null;
            return;
        }
        if (origin == null) {
            origin = pos;
            if (!redirected) bearing = initialHeading;
        }
        activeTicks++;
        // Sum vectors, not steps. Backtracking cancels. Don't count swims, interrupted
        // work, underground shortcuts or discontinuous changes of position as exploration.
        if (previous != null && tick == previousTick + 1 && previous.squaredDistanceTo(pos) <= 4.0) {
            double dx = pos.x - previous.x, dz = pos.z - previous.z;
            landX += dx;
            landZ += dz;
            distance += Math.hypot(dx, dz);
        }
        previous = pos;
        previousTick = tick;
        netBlocks = (int) Math.min(Math.hypot(landX, landZ), Math.hypot(pos.x - origin.x, pos.z - origin.z));
        if (netBlocks > bestBlocks) {
            bestBlocks = netBlocks;
            lastGain = activeTicks;
        }
        long here = TaskRunner.surfaceSectorKey((int) Math.floor(pos.x), (int) Math.floor(pos.z));
        if (here != sector) {
            sector = here;
            if (sectors.add(here)) {
                lastNewSector = activeTicks;
                blockedMask = 0;
            }
        }
    }

    void obstruction(double heading, boolean landlocked) {
        if (underway() && landlocked) blockedMask |= 1 << Math.floorMod((int) Math.round(heading * 4 / Math.PI), 8);
    }

    double headingScore(Vec3d pos, double candidate) {
        if (!underway()) return 0;
        double dx = pos.x - origin.x, dz = pos.z - origin.z;
        double outward = dx * dx + dz * dz < 24 * 24 ? bearing : Math.atan2(dz, dx);
        // A chosen detour or explicit heading can legitimately take us closer to the origin.
        return 36 * Math.cos(candidate - bearing) + (redirected ? 0 : 14 * Math.cos(candidate - outward));
    }

    static boolean lava(String target) {
        return "lava".equalsIgnoreCase(target) || "lava_pool".equalsIgnoreCase(target);
    }

    static boolean overland(BlockPos feet, BlockPos dest) {
        return dest != null && feet.getY() >= 54 && dest.getY() >= 54;
    }
}
