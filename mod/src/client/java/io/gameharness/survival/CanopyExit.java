package io.gameharness.survival;

import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;

/** Select an actual landing, not just an empty cell somewhere beside the tree. */
final class CanopyExit {
    enum Cell { OPEN, LEAF, GROUND, BLOCKED }
    interface Probe { Cell at(BlockPos pos); }

    // At the lip the player's center can already be over air while their heels
    // are still grounded. Only release the witnessed descent at the lower tread.
    static boolean aboveLanding(BlockPos feet, BlockPos landing) {
        return landing != null && feet.getY() > landing.getY() && feet.getSquaredDistance(landing) <= 49;
    }

    static BlockPos leafContact(BlockPos feet, Box body, Predicate<BlockPos> leaf) {
        int y = feet.getY() - 1;
        for (int x = (int) Math.floor(body.minX); x < body.maxX; x++) {
            for (int z = (int) Math.floor(body.minZ); z < body.maxZ; z++) {
                if (x == feet.getX() && z == feet.getZ()) continue;
                BlockPos floor = new BlockPos(x, y, z);
                if (leaf.test(floor)) return floor.up();
            }
        }
        return null;
    }

    /** A leaf can be part of a path. Require evidence of a crown or lip, not just leaf contact. */
    static boolean elevated(BlockPos feet, Probe probe) {
        int leaves = 0;
        boolean lip = false;
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos neighbor = feet.offset(side);
            Cell support = probe.at(neighbor.down());
            if (support == Cell.LEAF) {
                leaves++;
                continue;
            }
            if (probe.at(neighbor) != Cell.OPEN || probe.at(neighbor.up()) != Cell.OPEN) continue;
            if (support == Cell.GROUND) return false;
            if (support == Cell.OPEN) {
                Cell lower = probe.at(neighbor.down(2));
                if (lower == Cell.GROUND) return false;
                if (lower == Cell.OPEN) lip = true;
            }
        }
        return lip || leaves >= 2;
    }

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
                    if (drop == 0 || cell == Cell.BLOCKED || cell == Cell.LEAF && drop > 3) break;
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
        BlockPos previous = feet;
        for (int i = 1; i <= steps; i++) {
            BlockPos next = feet.add((int) Math.round(dx * i / (double) steps), 0,
                (int) Math.round(dz * i / (double) steps));
            int sx = next.getX() - previous.getX(), sz = next.getZ() - previous.getZ();
            if (sx != 0 && sz != 0 && (!tread(previous.add(sx, 0, 0), probe)
                    || !tread(previous.add(0, 0, sz), probe))) return false;
            if (i < steps && !tread(next, probe)) return false;
            previous = next;
        }
        return true;
    }

    private static boolean tread(BlockPos feet, Probe probe) {
        if (probe.at(feet) != Cell.OPEN || probe.at(feet.up()) != Cell.OPEN) return false;
        Cell floor = probe.at(feet.down());
        return floor == Cell.GROUND || floor == Cell.LEAF;
    }
}
