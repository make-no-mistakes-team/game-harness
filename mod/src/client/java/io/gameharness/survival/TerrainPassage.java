package io.gameharness.survival;

import java.util.Arrays;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Select an observed destination first. A ground route, swim, or constructed
 * passage must separately demonstrate that it can actually get there. */
final class TerrainPassage {
    private static final int[] RANGES = {5, 6, 8, 10, 12, 16, 21, 26};
    private record Failure(BlockPos site, int until) {}
    private final Failure[] failures = new Failure[8];
    private int rejected, lastGain;
    private double best;
    private BlockPos destination;

    void reset() {
        Arrays.fill(failures, null);
        rejected = 0;
        clear();
    }

    BlockPos target() { return destination; }
    void clear() { destination = null; }

    void failed(BlockPos goal, int tick) {
        failures[rejected++ % failures.length] = new Failure(goal.toImmutable(), tick + 1200);
        clear();
    }

    boolean avoids(BlockPos goal, int tick) {
        for (Failure failure : failures) {
            if (failure != null && tick < failure.until && failure.site.getSquaredDistance(goal) <= 25) return true;
        }
        return false;
    }

    void begin(BlockPos feet, BlockPos goal, int tick) {
        destination = goal.toImmutable();
        best = remaining(feet);
        lastGain = tick;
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

    BlockPos select(BlockPos feet, double heading, boolean climbing, SurfaceCourse course, ShoreExit.Probe probe, int tick) {
        Vec3d from = Vec3d.ofBottomCenter(feet);
        BlockPos.Mutable cell = new BlockPos.Mutable();
        BlockPos choice = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < 24; i++) {
            double angle = i * Math.PI / 12;
            if (!course.allows(from, angle, tick)) continue;
            double alignment = Math.cos(angle - heading);
            if (!climbing && !course.selecting() && alignment < -.1) continue;
            double direction = 12 * alignment + course.headingScore(from, angle);
            double dx = Math.cos(angle), dz = Math.sin(angle);
            for (int r : RANGES) {
                int x = feet.getX() + (int) Math.round(dx * r);
                int z = feet.getZ() + (int) Math.round(dz * r);
                if (!floor(cell, x, z, feet.getY() + (climbing ? 2 : -1), feet.getY() + (climbing ? 12 : 5), probe)
                        || avoids(cell, tick)) continue;
                int rise = cell.getY() - feet.getY();
                double score = direction - .9 * Math.abs(r - 14) + (climbing ? 3 * rise : -Math.abs(rise))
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
