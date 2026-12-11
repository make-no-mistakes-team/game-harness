package io.gameharness.survival;

import net.minecraft.util.math.BlockPos;

/** Select an actual landing, not just an empty cell somewhere beside the tree. */
final class CanopyExit {
    enum Cell { OPEN, LEAF, GROUND, BLOCKED }
    interface Probe { Cell at(BlockPos pos); }

    static BlockPos choose(BlockPos feet, double heading, float health, Probe probe) {
        double bestScore = Double.NEGATIVE_INFINITY;
        BlockPos best = null;
        double forwardX = Math.cos(heading), forwardZ = Math.sin(heading);
        for (int dx = -3; dx <= 3; dx++) {
            for (int dz = -3; dz <= 3; dz++) {
                int steps = Math.max(Math.abs(dx), Math.abs(dz));
                if (steps == 0) continue;
                BlockPos edge = feet.add(dx, 0, dz);
                if (probe.at(edge) != Cell.OPEN || probe.at(edge.up()) != Cell.OPEN) continue;
                if (!clearApproach(feet, dx, dz, steps, probe)) continue;
                for (int drop = 0; drop <= (health > 10 ? 5 : 3); drop++) {
                    BlockPos floor = edge.down(drop + 1);
                    Cell cell = probe.at(floor);
                    if (cell == Cell.OPEN) continue;
                    if (cell == Cell.BLOCKED || cell == Cell.LEAF && (drop == 0 || drop > 3)) break;
                    double distance = Math.hypot(dx, dz);
                    double score = (cell == Cell.GROUND ? 18 : 0) - 2 * distance
                        - 3 * Math.max(0, drop - 3) + 2 * (dx * forwardX + dz * forwardZ) / distance;
                    if (score > bestScore) {
                        bestScore = score;
                        best = floor.up();
                    }
                    break;
                }
            }
        }
        return best;
    }

    private static boolean clearApproach(BlockPos feet, int dx, int dz, int steps, Probe probe) {
        for (int i = 1; i < steps; i++) {
            BlockPos mid = feet.add((int) Math.round(dx * i / (double) steps), 0,
                (int) Math.round(dz * i / (double) steps));
            if (probe.at(mid) != Cell.OPEN || probe.at(mid.up()) != Cell.OPEN) return false;
            Cell floor = probe.at(mid.down());
            if (floor != Cell.GROUND && floor != Cell.LEAF) return false;
        }
        return true;
    }
}
