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

    void opened(BlockPos log) {
        failures.removeIf(f -> sameTrunk(f.log, log));
    }

    boolean permits(BlockPos log, BlockPos feet, boolean direct, int tick) {
        int tried = 0;
        for (Failure f : failures) {
            if (tick - f.tick >= 600 || !sameTrunk(f.log, log)) continue;
            // A clear ray can settle a failed walk. A failed strike from
            // these same feet still needs another stance or a changed face.
            if (direct && !f.direct) continue;
            if (!local(log, feet)) return false;
            if (!local(f.log, f.feet)) continue;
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
        boolean bestDirect = false;
        double score = Double.POSITIVE_INFINITY;
        for (BlockPos log : logs) {
            if (!local(log, feet) || !atSite(log, site) || !safe.test(log)) continue;
            double cost = TaskRunner.scoreLogTarget(Math.sqrt(feet.getSquaredDistance(log)),
                log.getY() - feet.getY(), 0, last != null && sameTrunk(log, last));
            if (bestDirect && cost >= score) continue;
            boolean direct = ray.test(log);
            if (!direct && (directOnly || bestDirect || !approachable.test(log))) continue;
            if (!permits(log, feet, direct, tick)) continue;
            if (direct && !bestDirect || cost < score) {
                best = log;
                score = cost;
                bestDirect = direct;
            }
        }
        return best;
    }
}
