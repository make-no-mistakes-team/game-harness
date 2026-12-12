package io.gameharness.survival;

import java.util.Arrays;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Select an observed destination first. A ground route, swim, or constructed
 * passage must separately demonstrate that it can actually get there. */
final class TerrainPassage {
    private static final int[] RANGES = {5, 6, 8, 10, 12, 16, 21, 26};
    private record Retired(BlockPos site, int radiusSquared, int until) {}
    private final Retired[] retired = new Retired[24];
    private int rejected, lastGain;
    private double best;
    private BlockPos origin, destination;
    private boolean replanned;

    void reset() {
        Arrays.fill(retired, null);
        rejected = 0;
        clear();
    }

    BlockPos target() { return destination; }
    void clear() { origin = destination = null; }

    private void retire(BlockPos site, int radiusSquared, int tick) {
        retired[rejected++ % retired.length] = new Retired(site.toImmutable(), radiusSquared, tick + 1200);
    }

    /** A local touchdown isn't a new exit. Don't walk back across it on the next order. */
    void arrived(int tick) {
        retire(origin, 9, tick);
        retire(destination, 9, tick);
        clear();
    }

    void failed(BlockPos goal, int tick) {
        retire(goal, 25, tick);
        clear();
    }

    boolean avoids(BlockPos goal, int tick) {
        for (Retired r : retired) {
            if (r != null && tick < r.until && r.site.getSquaredDistance(goal) <= r.radiusSquared) return true;
        }
        return false;
    }

    void begin(BlockPos feet, BlockPos goal, int tick) {
        origin = feet.toImmutable();
        replanned = false;
        destination = goal.toImmutable();
        best = remaining(feet);
        lastGain = tick;
    }

    boolean retryEdge() {
        if (replanned) return false;
        replanned = true;
        return true;
    }

    double heading() {
        return Math.atan2(destination.getZ() - origin.getZ(), destination.getX() - origin.getX());
    }

    private double remaining(BlockPos feet) {
        return Math.hypot(feet.getX() - destination.getX(), feet.getZ() - destination.getZ())
            + 1.5 * Math.abs(feet.getY() - destination.getY());
    }

    boolean advancing(BlockPos feet, int tick) {
        double distance = remaining(feet);
        if (distance + .75 <= best) {
            best = distance;
            lastGain = tick;
        }
        return tick - lastGain < 120;
    }

    static boolean island(int wideWaterSectors, int dryRunouts) {
        return wideWaterSectors >= 6 && dryRunouts == 0;
    }

    static boolean belowRim(BlockPos feet, ShoreExit.Probe probe) {
        int high = 0;
        BlockPos.Mutable cell = new BlockPos.Mutable();
        for (int i = 0; i < 12; i++) {
            double angle = i * Math.PI / 6;
            for (int r = 5; r <= 15; r += 5) {
                int x = feet.getX() + (int) Math.round(Math.cos(angle) * r);
                int z = feet.getZ() + (int) Math.round(Math.sin(angle) * r);
                if (floor(cell, x, z, feet.getY() + 4, feet.getY() + 12, probe)) {
                    if (++high >= 2) return true;
                    break;
                }
            }
        }
        return false;
    }

    private static boolean floor(BlockPos.Mutable cell, int x, int z, int low, int high, ShoreExit.Probe probe) {
        for (int y = high; y >= low; y--) {
            if (probe.at(cell.set(x, y - 1, z)) == ShoreExit.Cell.SOLID
                    && probe.at(cell.set(x, y + 1, z)) == ShoreExit.Cell.OPEN
                    && probe.at(cell.set(x, y, z)) == ShoreExit.Cell.OPEN) return true;
        }
        return false;
    }

    BlockPos select(BlockPos feet, double heading, BlockPos waypoint, boolean climbing,
                    SurfaceCourse course, ShoreExit.Probe probe, int tick) {
        Vec3d from = Vec3d.ofBottomCenter(feet);
        BlockPos.Mutable cell = new BlockPos.Mutable();
        double remaining = waypoint == null ? 0 : feet.getSquaredDistance(waypoint);
        double forwardX = Math.cos(heading), forwardZ = Math.sin(heading);
        if (waypoint != null && remaining <= 26 * 26 && !avoids(waypoint, tick)
                && floor(cell, waypoint.getX(), waypoint.getZ(), waypoint.getY(), waypoint.getY(), probe)) {
            return waypoint;
        }
        remaining = Math.sqrt(remaining);
        BlockPos choice = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < 24; i++) {
            double angle = i * Math.PI / 12;
            if (!course.allows(from, angle, tick)) continue;
            double alignment = Math.cos(angle - heading);
            // A detour may go across the requested axis, never back up the bank behind us.
            if (alignment < .05) continue;
            double direction = 40 * alignment + course.headingScore(from, angle);
            double dx = Math.cos(angle), dz = Math.sin(angle);
            for (int r : RANGES) {
                int x = feet.getX() + (int) Math.round(dx * r);
                int z = feet.getZ() + (int) Math.round(dz * r);
                if (!floor(cell, x, z, feet.getY() - 1, feet.getY() + (climbing ? 12 : 5), probe)
                        || avoids(cell, tick)) continue;
                double gain = waypoint == null ? (x - feet.getX()) * forwardX + (z - feet.getZ()) * forwardZ
                    : remaining - Math.sqrt(cell.getSquaredDistance(waypoint));
                if (gain < 1) continue;
                int rise = cell.getY() - feet.getY();
                double score = direction + .5 * gain - .9 * Math.abs(r - 14) + (climbing ? rise : -Math.abs(rise))
                    + course.outwardGain(from, cell);
                if (score > bestScore) {
                    bestScore = score;
                    choice = cell.toImmutable();
                }
            }
        }
        return choice;
    }
}
