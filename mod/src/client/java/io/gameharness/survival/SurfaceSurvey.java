package io.gameharness.survival;

import java.util.HashSet;
import java.util.Set;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A survey measures exploration, not eligibility for a cave, descent or portal order. */
final class SurfaceSurvey {
    record Snapshot(String phase, int netBlocks, int targetBlocks, int bearingDegrees, int blockedBearings,
                    int distanceWalked, int activeSeconds, int sectorsVisited, boolean newTerrainRecently,
                    int bestNetBlocks, int secondsWithoutGain) {}

    private final Set<Long> sectors = new HashSet<>();
    private Vec3d origin, previous;
    private BlockPos point;
    private int previousTick = -1, targetBlocks, activeTicks, lastNewSector, lastGain;
    private int credit, creditedBest;
    private double creditedForward;
    private double landX, landZ, distance, bearing, forwardBest;
    private int netBlocks, bestBlocks, blockedMask;
    private boolean active, poolFound, redirected, interrupted;
    private long sector = Long.MIN_VALUE;

    /** Positive distances are revisable net targets; zero leaves distance open-ended. */
    boolean request(int target, Vec3d from, BlockPos direction) {
        if (!active && origin != null) resume(from);
        active = true;
        poolFound = false;
        targetBlocks = Math.max(0, target);
        if (direction != null && (point == null || direction.getX() != point.getX() || direction.getZ() != point.getZ())) {
            point = direction.toImmutable();
            double dx = direction.getX() + .5 - from.x, dz = direction.getZ() + .5 - from.z;
            if (dx * dx + dz * dz >= 1) {
                bearing = Math.atan2(dz, dx);
                creditedForward = forwardBest = landX * Math.cos(bearing) + landZ * Math.sin(bearing);
                redirected = true;
                return true;
            }
        }
        return false;
    }

    private void resume(Vec3d pos) {
        if (pos.x == previous.x && pos.z == previous.z) return;
        double keep = ResourceExpedition.retainedFraction(origin, previous, pos, landX, landZ);
        previous = pos;
        landX *= keep;
        landZ *= keep;
        netBlocks = (int) Math.hypot(landX, landZ);
        if (keep < 1 && redirected) {
            double now = landX * Math.cos(bearing) + landZ * Math.sin(bearing);
            if (now > forwardBest) creditedForward = forwardBest = now;
        }
    }

    // A real interruption restores the parent's task clock and must keep
    // the same travel credit. A terminal receipt retires that clock.
    void suspendForDetour() {
        active = false;
        interrupted = true;
    }

    void pause() {
        suspendForDetour();
        credit = 0;
        creditedBest = bestBlocks;
        creditedForward = forwardBest;
    }

    // Charge stalls, not a long uninterrupted walk. Repeated sectors, crossings
    // and distance edits do not move either of these high-water marks.
    int travelCredit(int taskTicks) {
        if (bestBlocks >= creditedBest + 8 || redirected && forwardBest >= creditedForward + 8) {
            creditedBest = bestBlocks;
            creditedForward = forwardBest;
            credit = taskTicks;
        }
        return credit;
    }

    void poolFound(boolean found) { poolFound = found; }
    boolean reached() { return targetBlocks > 0 && netBlocks >= targetBlocks; }
    boolean pending() { return active && !poolFound && !reached(); }
    boolean underway() { return pending() && origin != null; }
    double bearing() { return bearing; }
    boolean hasBearing() { return origin != null || redirected; }

    /** Choose the first axis separately from the next safe footstep. Near
     * water, the last look at a bucket or a table can face out to sea.
     * A witnessed stretch of land can be behind us. It grants no walk. */
    double opening(Perception sight, BlockPos feet, double fallback, boolean committed) {
        if (hasBearing()) return bearing;
        if (committed || !pending() || !StairApproach.thin(sight, feet) && !StairApproach.wet(sight, feet))
            return fallback;
        var columns = new HashSet<Long>();
        double[] x = new double[16], z = new double[16];
        int[] votes = new int[16];
        for (var cells : java.util.List.of(sight.observedLogs(), sight.observedGround())) {
            for (var p : cells) {
                int dx = p.getX() - feet.getX(), dz = p.getZ() - feet.getZ();
                if (Math.abs(dx) > 64 || Math.abs(dz) > 64 || Math.abs(p.getY() - feet.getY()) > 14) continue;
                double d = Math.hypot(dx, dz);
                if (d < 5 || d > 64) continue;
                var state = sight.getObserved(p);
                if (state == null || !state.getFluidState().isEmpty()) continue;
                if (!state.isIn(BlockTags.LOGS)) {
                    if (!StairApproach.terrain(state) || StairApproach.thin(sight, p.up())) continue;
                    var above = sight.getObserved(p.up());
                    if (above != null && (!above.getFluidState().isEmpty() || !Perception.isPassable(above))) continue;
                }
                // Count a tall trunk once. A couple of blocks of scaffold
                // cannot establish a shore, even at a sector boundary.
                if (!columns.add(BlockPos.asLong(dx, 0, dz))) continue;
                int bin = (int) Math.round(Math.atan2(dz, dx) * 8 / Math.PI);
                for (int i = bin - 1; i <= bin + 1; i++) {
                    int slot = Math.floorMod(i, 16);
                    x[slot] += dx / d;
                    z[slot] += dz / d;
                    votes[slot]++;
                }
            }
        }
        double best = Double.NEGATIVE_INFINITY, heading = fallback;
        for (int i = 0; i < votes.length; i++) {
            if (votes[i] < 4) continue;
            double axis = Math.atan2(z[i], x[i]);
            double score = votes[i] + Math.cos(axis - fallback);
            if (score > best) {
                heading = axis;
                best = score;
            }
        }
        return heading;
    }

    Snapshot snapshot() {
        String phase = poolFound ? "pool_found" : reached() ? "complete"
            : !active ? (origin == null ? "idle" : "paused") : origin == null ? "seeking_surface" : "surveying";
        return new Snapshot(phase, netBlocks, targetBlocks,
            Math.floorMod((int) Math.round(Math.toDegrees(bearing)), 360), Integer.bitCount(blockedMask),
            (int) distance, activeTicks / 20, sectors.size(), active && !sectors.isEmpty() && activeTicks - lastNewSector < 300,
            bestBlocks, (activeTicks - lastGain) / 20);
    }

    void observe(Vec3d pos, int tick, boolean drySurface, double initialHeading) {
        if (!pending() || previousTick == tick) return;
        boolean continuous = !interrupted && tick == previousTick + 1;
        previousTick = tick;
        activeTicks++;
        if (!drySurface) {
            interrupted = true;
            return;
        }
        if (origin == null) {
            origin = pos;
            if (!redirected) bearing = initialHeading;
        }
        // Sum vectors, not steps. Backtracking cancels. Don't count swims, interrupted
        // work, underground shortcuts or discontinuous changes of position as exploration.
        if (previous != null && continuous && previous.squaredDistanceTo(pos) <= 4.0) {
            double dx = pos.x - previous.x, dz = pos.z - previous.z;
            landX += dx;
            landZ += dz;
            distance += Math.hypot(dx, dz);
        } else if (previous != null) {
            resume(pos);
        }
        previous = pos;
        interrupted = false;
        netBlocks = (int) Math.min(Math.hypot(landX, landZ), Math.hypot(pos.x - origin.x, pos.z - origin.z));
        if (netBlocks > bestBlocks) {
            bestBlocks = netBlocks;
            lastGain = activeTicks;
        }
        if (redirected) {
            // A requested reversal can be productive while dry displacement
            // shrinks. It is not a new sector or extra distance toward quota.
            double forward = landX * Math.cos(bearing) + landZ * Math.sin(bearing);
            if (forward >= forwardBest + 1) {
                forwardBest = forward;
                lastGain = activeTicks;
            }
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
