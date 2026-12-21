package io.gameharness.survival;

import io.gameharness.survival.PortalCaster.CellProbe;
import io.gameharness.survival.PortalWorksite.Method;
import io.gameharness.survival.PortalWorksite.Walk;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;

/** A source is worth one carry, however many ways there are to approach it. */
record PortalSupply(Map<BlockPos, Walk> outward, Map<BlockPos, Walk> returnPaths,
                    Map<BlockPos, Approach> sources, Set<BlockPos> fromPlatform) {
    PortalSupply(Map<BlockPos, Walk> walks, Map<BlockPos, Approach> sources, Set<BlockPos> fromPlatform) {
        this(walks, walks, sources, fromPlatform);
    }

    record Approach(BlockPos source, BlockPos stand) {
        boolean accessible(CellProbe probe) {
            return probe.isStillLava(source) && probe.isSolid(stand.down())
                && probe.isWalkableSpace(stand) && probe.isWalkableSpace(stand.up());
        }
    }

    static final PortalSupply EMPTY = new PortalSupply(Map.of(), Map.of(), Set.of());

    int total() {
        int n = sources.size();
        for (var p : fromPlatform) if (!sources.containsKey(p)) n++;
        return n;
    }

    /** A shore base uses the rim, but the six high pours must be reachable
     * from the cooled side. A shared source pays for at most one phase. */
    int missing(int carries, boolean shore) {
        if (!shore) return Math.max(0, carries - sources.size());
        int upper = Math.min(6, carries);
        int either = carries - total();
        return Math.max(0, Math.max(either, Math.max(upper - fromPlatform.size(), carries - upper - sources.size())));
    }

    boolean canSpendAtRim(BlockPos source, boolean shore) {
        return !shore || fromPlatform.size() > 6 || !fromPlatform.contains(source);
    }

    // Reserve the construction footprint, including the open drains and the tower.
    // Never use a future fill or a covered floor as proof of a walkable return.
    static Set<BlockPos> reserved(PortalWorksite work) {
        var site = work.site();
        Set<BlockPos> cells = new HashSet<>(site.allFrameCells());
        cells.addAll(site.interiorCells());
        for (BlockPos base : List.of(site.a0(), site.a1(), site.a2(), site.a3())) {
            cells.add(base.offset(site.shore()));
            cells.add(base.offset(site.shore()).up());
        }
        if (work.method() == Method.SHORE) {
            for (var base : List.of(site.a1(), site.a2())) {
                cells.add(base.offset(site.inward()));
                cells.add(base.offset(site.inward()).up());
            }
        }
        cells.addAll(new ShoreWaterfall(site).supports());
        return cells;
    }

    /** The step onto a rim and the drop off it have different requirements.
     * Search backwards from the dock so a longer way home can qualify too. */
    private record Bank(CellProbe probe, Set<BlockPos> reserved) {
        BlockState seen(BlockPos p) {
            return reserved.contains(p) ? null : probe.observed(p);
        }

        boolean allows(BlockPos from, BlockPos to, Function<BlockPos, BlockState> live) {
            if (from.getY() == to.getY()) return true;
            boolean descent = from.getY() > to.getY();
            var ceiling = (descent ? to : from).up(2);
            if (reserved.contains(ceiling) || !probe.isWalkableSpace(ceiling)
                    || live != null && !Pathfinder.dry(live.apply(ceiling))) return false;
            if (!descent || !probe.exposedDrop(from, to)) return true;
            var step = new Pathfinder.Step(from, to, Pathfinder.MoveKind.DROP, List.of(), List.of(), 7);
            return RouteExecutor.dryTerrace(step, this::seen, live == null ? this::seen : live);
        }

        Map<BlockPos, Walk> paths(BlockPos dock, boolean returning) {
            return PortalWorksite.walks(probe, dock, 20, reserved, (p, next) ->
                returning ? allows(next, p, null) : allows(p, next, null));
        }
    }

    static Map<BlockPos, Walk> returns(PortalWorksite work, CellProbe probe) {
        return new Bank(probe, reserved(work)).paths(work.dock(), true);
    }

    boolean roundTrip(BlockPos feet) {
        return outward.containsKey(feet) && returnPaths.containsKey(feet);
    }

    /** At the bucket click, live blocks can veto a witnessed way home,
     * never supply a missing floor, an unseen lane or a new route. */
    boolean canReturn(PortalWorksite work, BlockPos feet, CellProbe probe, Function<BlockPos, BlockState> live) {
        if (!roundTrip(feet)) return false;
        var bank = new Bank(probe, reserved(work));
        Function<BlockPos, BlockState> checked = p -> bank.seen(p) == null ? null : live.apply(p);
        for (BlockPos p = feet; ; ) {
            if (!PortalWorksite.standing(probe, p)
                    || !Perception.isSolidSupport(checked.apply(p.down())) || !Pathfinder.dry(checked.apply(p))
                    || !Pathfinder.dry(checked.apply(p.up()))) return false;
            var next = returnPaths.get(p).from();
            if (next == null) return p.equals(work.dock());
            if (!bank.allows(p, next, checked)) return false;
            p = next;
        }
    }

    static PortalSupply from(PortalWorksite work, CellProbe probe, Collection<BlockPos> lava,
                             Set<BlockPos> spent, Set<Approach> failed) {
        if (work.method() == Method.FRAME || lava.isEmpty()) return EMPTY;
        Set<BlockPos> reserved = reserved(work);
        var bank = new Bank(probe, reserved);
        var dock = work.dock();
        var walks = bank.paths(dock, false);
        if (walks.isEmpty() && work.method() != Method.SHORE) return EMPTY;
        var back = walks.keySet().stream().allMatch(p -> p.getY() == dock.getY()) ? walks : bank.paths(dock, true);
        var local = new HashSet<BlockPos>();
        var fall = new ShoreWaterfall(work.site());
        var padSight = new HashSet<>(reserved);
        padSight.remove(fall.pad());
        padSight.remove(fall.alternate());
        var choices = new HashMap<BlockPos, Approach>();
        for (BlockPos source : lava) {
            if (spent.contains(source) || source.getSquaredDistance(work.site().a1()) > 22 * 22
                    || !probe.isStillLava(source) || !work.suppliesPour(source)) continue;
            if (work.method() == Method.SHORE) {
                for (var feet : List.of(fall.pad(), fall.alternate())) {
                    if (source.getY() != feet.getY() - 1 || feet.getSquaredDistance(source) > 14) continue;
                    var approach = new Approach(source, feet);
                    if (!failed.contains(approach) && possibleRay(probe, padSight, approach)) {
                        local.add(source);
                        break;
                    }
                }
            }
            Approach best = null;
            int bestCost = Integer.MAX_VALUE;
            for (int dy = 1; dy <= 3; dy++) {
                for (int x = -3; x <= 3; x++) {
                    for (int z = -3; z <= 3; z++) {
                        int r2 = x * x + z * z;
                        if (r2 == 0 || r2 > (dy == 1 ? 10 : dy == 2 ? 5 : 4)) continue;
                        BlockPos rim = source.add(x, dy, z);
                        Walk walk = walks.get(rim);
                        if (walk == null || !back.containsKey(rim)) continue;
                        int cost = walk.distance() + back.get(rim).distance() + r2 + dy;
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
        return new PortalSupply(walks, back, choices, local);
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

    Approach limiting(int needed) { return limiting(needed, null); }

    Approach limiting(int needed, BlockPos recheckSource) {
        if (sources.isEmpty() || total() != needed) return null;
        if (recheckSource != null && sources.containsKey(recheckSource)) return sources.get(recheckSource);
        return sources.values().stream().max(java.util.Comparator.comparingDouble(a ->
            a.source().getSquaredDistance(a.stand()) * 4 + returnPaths.get(a.stand()).distance())).orElse(null);
    }

    Approach next(BlockPos feet, boolean shore) {
        return sources.values().stream().filter(a -> canSpendAtRim(a.source(), shore))
            .min(java.util.Comparator.comparingDouble(a ->
            Math.sqrt(a.stand().getSquaredDistance(feet)) + returnPaths.get(a.stand()).distance()
                + a.source().getSquaredDistance(a.stand()) / 4)).orElse(null);
    }

    int tripsCost(int needed) {
        return sources.values().stream().mapToInt(a ->
            outward.get(a.stand()).distance() + returnPaths.get(a.stand()).distance())
            .sorted().limit(Math.max(0, needed)).sum();
    }
}
