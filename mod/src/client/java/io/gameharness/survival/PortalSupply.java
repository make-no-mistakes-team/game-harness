package io.gameharness.survival;

import io.gameharness.survival.PortalCaster.CellProbe;
import io.gameharness.survival.PortalWorksite.Method;
import io.gameharness.survival.PortalWorksite.Walk;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.List;
import net.minecraft.util.math.BlockPos;

/** A source is worth one carry, however many ways there are to approach it. */
record PortalSupply(Map<BlockPos, Walk> returnPaths, Map<BlockPos, Approach> sources) {
    record Approach(BlockPos source, BlockPos stand) {}

    static final PortalSupply EMPTY = new PortalSupply(Map.of(), Map.of());

    // Reserve the construction footprint, including the open drains and the tower.
    // Never use a future fill or a covered floor as proof of a walkable return.
    static Set<BlockPos> reserved(PortalWorksite work) {
        var site = work.site();
        Set<BlockPos> cells = new HashSet<>(site.allFrameCells());
        cells.addAll(site.interiorCells());
        for (BlockPos base : List.of(site.a0(), site.a1(), site.a2(), site.a3())) {
            cells.add(base.offset(site.shore()));
            if (work.method() == Method.SHORE) cells.add(base.offset(site.shore()).up());
        }
        for (var base : List.of(site.a1(), site.a2())) {
            cells.add(base.offset(site.inward()));
            cells.add(base.offset(site.inward()).up());
        }
        cells.add(site.s7());
        if (work.method() == Method.MOLD) {
            cells.add(site.dryStep());
            cells.add(site.dryTower().down());
        }
        return cells;
    }

    static PortalSupply from(PortalWorksite work, CellProbe probe, Collection<BlockPos> lava,
                             Set<BlockPos> spent, Set<Approach> failed) {
        if (work.method() == Method.FRAME || lava.isEmpty()) return EMPTY;
        Set<BlockPos> reserved = reserved(work);
        var walks = PortalWorksite.walks(probe, work.dock(), 20, reserved);
        if (walks.isEmpty()) return EMPTY;
        var choices = new HashMap<BlockPos, Approach>();
        for (BlockPos source : lava) {
            if (spent.contains(source) || source.getSquaredDistance(work.site().a1()) > 22 * 22
                    || !probe.isStillLava(source) || !work.suppliesPour(source)) continue;
            Approach best = null;
            int bestCost = Integer.MAX_VALUE;
            for (int dy = 1; dy <= 3; dy++) {
                for (int x = -3; x <= 3; x++) {
                    for (int z = -3; z <= 3; z++) {
                        int r2 = x * x + z * z;
                        if (r2 == 0 || r2 > (dy == 1 ? 10 : dy == 2 ? 5 : 4)) continue;
                        BlockPos rim = source.add(x, dy, z);
                        Walk walk = walks.get(rim);
                        if (walk == null) continue;
                        int cost = 2 * walk.distance() + r2 + dy;
                        if (cost >= bestCost) continue;
                        var approach = new Approach(source, rim);
                        if (failed.contains(approach) || !possibleRay(probe, reserved, approach)) continue;
                        best = approach;
                        bestCost = cost;
                    }
                }
            }
            if (best != null) choices.put(source, best);
        }
        return new PortalSupply(walks, choices);
    }

    /** Reject a known wall on the sightline. Air gaps still require an actual bucket ray at the rim. */
    static boolean possibleRay(CellProbe probe, Set<BlockPos> reserved, Approach approach) {
        BlockPos rim = approach.stand(), source = approach.source();
        for (int i = 1; i < 12; i++) {
            double t = i / 12.0;
            BlockPos p = BlockPos.ofFloored(rim.getX() + .5 + t * (source.getX() - rim.getX()),
                rim.getY() + 1.27 + t * (source.getY() - rim.getY() - .41),
                rim.getZ() + .5 + t * (source.getZ() - rim.getZ()));
            if (p.equals(source)) break;
            if (reserved.contains(p) || probe.isSolid(p) || probe.isStillLava(p)) return false;
        }
        return true;
    }

    Approach limiting(int needed) {
        if (sources.isEmpty() || sources.size() != needed) return null;
        return sources.values().stream().max(java.util.Comparator.comparingDouble(a ->
            a.source().getSquaredDistance(a.stand()) * 4 + returnPaths.get(a.stand()).distance())).orElse(null);
    }

    Approach next(BlockPos feet) {
        return sources.values().stream().min(java.util.Comparator.comparingDouble(a ->
            Math.sqrt(a.stand().getSquaredDistance(feet)) + returnPaths.get(a.stand()).distance()
                + a.source().getSquaredDistance(a.stand()) / 4)).orElse(null);
    }

    int tripsCost(int needed) {
        return sources.values().stream().mapToInt(a -> returnPaths.get(a.stand()).distance() * 2)
            .sorted().limit(Math.max(0, needed)).sum();
    }
}
