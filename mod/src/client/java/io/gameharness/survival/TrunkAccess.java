package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.Locale;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;

/** Separate approaching a stand of trees from trying a particular trunk at close range. */
final class TrunkAccess {
    private record Failure(BlockPos log, BlockPos feet, int tick, boolean direct) {}
    private final ArrayDeque<Failure> failures = new ArrayDeque<>();

    static boolean aggregate(String target) {
        if (target == null) return false;
        return switch (VanillaRecipeCatalog.stripNamespace(target.trim().toLowerCase(Locale.ROOT))) {
            case "log", "logs", "wood" -> true;
            default -> false;
        };
    }

    static boolean exact(String target) {
        return target.endsWith("_log") || target.endsWith("_wood")
            || target.endsWith("crimson_stem") || target.endsWith("warped_stem") || target.endsWith("_hyphae");
    }

    static boolean local(BlockPos log, BlockPos feet) {
        return feet.getSquaredDistance(log) <= 49;
    }

    static boolean atSite(BlockPos log, BlockPos site) {
        return site == null || log.getSquaredDistance(site) <= 36;
    }

    void clear() { failures.clear(); }

    void failed(BlockPos log, BlockPos feet, boolean direct, int tick) {
        failures.addLast(new Failure(log.toImmutable(), feet.toImmutable(), tick, direct));
        while (failures.size() > 32) failures.removeFirst();
    }

    private static boolean sameTrunk(BlockPos a, BlockPos b) {
        return a.getX() == b.getX() && a.getZ() == b.getZ() && Math.abs(a.getY() - b.getY()) <= 8;
    }

    private static boolean sameCluster(BlockPos a, BlockPos b) {
        return Math.abs(a.getX() - b.getX()) <= 1 && Math.abs(a.getZ() - b.getZ()) <= 1
            && Math.abs(a.getY() - b.getY()) <= 8;
    }

    static boolean beside(BlockPos feet, BlockPos log) {
        // A log resting one block below the feet is outside the pickup box.
        // Conversely a fifth block overhead can be taken from its bottom face.
        return Math.abs(feet.getX() - log.getX()) <= 1 && Math.abs(feet.getZ() - log.getZ()) <= 1
            && feet.getY() <= log.getY() && feet.getY() >= log.getY() - 5;
    }

    /** A diagonal ray can reach the base of a tree through a hole in a
     * cave ceiling. Its drop still lands on the higher shelf. */
    static boolean canCollect(BlockPos feet, BlockPos log, Perception sight) {
        return beside(feet, log) && MiningFace.dropPath(log, sight, feet, null);
    }

    // When the side is screened, a cleared trunk often provides a straight
    // view of the next cut. Use only a level step with known headroom.
    static BlockPos underTrunk(BlockPos feet, BlockPos log, LedgeExit.Probe probe) {
        BlockPos at = log.withY(feet.getY());
        if (!beside(feet, log) || at.equals(feet) || log.getY() < feet.getY() + 2
                || !LedgeExit.levelPath(feet, at, probe)) return null;
        for (int y = at.getY() + 2; y < log.getY(); y++) {
            if (probe.at(at.withY(y)) != LedgeExit.Cell.OPEN) return null;
        }
        return at;
    }

    // A clear swing from a canopy or the far side of a gap needn't have a
    // collection route. Prefer an observed side tread before starting the cut.
    static Pathfinder.Goal besideTrunk(BlockPos from, BlockPos log, Perception sight, Predicate<BlockPos> safe) {
        return new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                var p = new BlockPos(x, y, z);
                return canCollect(p, log, sight) && safe.test(p);
            }

            public boolean allowsStep(Pathfinder.Step step) {
                var p = step.to();
                return p.getSquaredDistance(from) <= 36 && !p.down().equals(log) && safe.test(p);
            }

            public double heuristic(int x, int y, int z) {
                return Math.max(0, Math.hypot(x - log.getX(), z - log.getZ()) - 1) * 4.5;
            }
        };
    }

    void opened(BlockPos log) {
        failures.removeIf(f -> sameTrunk(f.log, log));
    }

    boolean permits(BlockPos log, BlockPos feet, boolean direct, int tick) {
        int tried = 0;
        for (Failure f : failures) {
            if (tick - f.tick >= 600) continue;
            // Across-the-gap failures on a 2x2 giant trunk apply to all four adjacent columns.
            boolean match = (direct && f.direct && !beside(f.feet, f.log))
                ? sameCluster(f.log, log) : sameTrunk(f.log, log);
            if (!match) continue;
            // A clear ray can settle a failed walk. A failed strike from
            // these same feet still needs another stance or a changed face.
            if (direct && !f.direct) continue;
            if (!local(log, feet)) return false;
            if (!local(f.log, f.feet)) continue;
            // Walking away can expose the same screen from a different angle.
            // Revisit it only with a clearer ray or a closer collection stance.
            if ((!direct || feet.getY() > log.getY())
                    && (feet.getSquaredDistance(log) >= f.feet.getSquaredDistance(log)
                        || feet.withY(f.feet.getY()).getSquaredDistance(log) > f.feet.getSquaredDistance(log))) return false;
            if (f.feet.getSquaredDistance(feet) <= 1 || ++tried >= 3) return false;
        }
        return true;
    }

    // A broad canopy refusal must not mask a newly reachable log. Keep sight
    // and reach distinct: a screened log can justify an approach, never a hit.
    BlockPos nearby(Iterable<BlockPos> logs, BlockPos feet, BlockPos site, BlockPos last, int tick,
                    boolean directOnly, Predicate<BlockPos> safe, Predicate<BlockPos> ray,
                    Predicate<BlockPos> approachable) {
        BlockPos best = null;
        int bestRank = -1;
        double score = Double.POSITIVE_INFINITY;
        for (BlockPos log : logs) {
            if (!local(log, feet) || !atSite(log, site) || !safe.test(log)) continue;
            boolean same = last != null && sameTrunk(log, last);
            double cost = TaskRunner.scoreLogTarget(Math.sqrt(feet.getSquaredDistance(log)),
                log.getY() - feet.getY(), 0, same);
            boolean beside = beside(feet, log);
            if (!beside && (bestRank > 1 || bestRank == 1 && cost >= score)) continue;
            boolean direct = ray.test(log);
            if (!direct && (directOnly || !approachable.test(log))) continue;
            if (!permits(log, feet, direct, tick)) continue;
            // Finish a trunk at hand through a screen of leaves before
            // pivoting to a distant ray. An adjacent clear face still wins.
            int rank = direct ? (beside ? 3 : 1) : same && beside ? 2 : 0;
            if (rank > bestRank || rank == bestRank && cost < score) {
                best = log;
                score = cost;
                bestRank = rank;
            }
        }
        return best;
    }
}
