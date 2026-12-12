package io.gameharness.survival;

import io.gameharness.survival.PortalCaster.CellProbe;
import io.gameharness.survival.PortalCaster.ShoreSite;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** A surveyed work pad, independent of the shape, height and contiguity of the lava. */
record PortalWorksite(ShoreSite site, Method method, List<BlockPos> clear, List<BlockPos> fill,
                      int supports) {
    enum Method { SHORE, MOLD, FRAME }

    static boolean nearBank(ShoreSite site, BlockPos feet) {
        BlockPos pad = site.a1().offset(site.shore(), 2).up();
        return Math.abs(feet.getY() - pad.getY()) <= 2 && feet.getSquaredDistance(pad) <= 36;
    }

    static PortalWorksite shore(CellProbe probe, ShoreSite site) {
        int supports = 9;
        List<BlockPos> fill = site.bankFillCells();
        for (BlockPos p : fill) if (!probe.isSolid(p) && !probe.unknown(p)) supports++;
        for (BlockPos base : List.of(site.a1(), site.a2())) {
            if (!probe.isSolid(base.down()) && !probe.unknown(base.down())) supports++;
            if (probe.isSolid(base)) supports--;
        }
        return new PortalWorksite(site, Method.SHORE, site.bankClearCells(), fill, supports);
    }

    /** A shallow threshold and two-step working stair keep the lintel within vanilla reach. */
    static PortalWorksite findDry(CellProbe probe, BlockPos feet, Method method, int available,
                                  Set<ShoreSite> rejected) {
        PortalWorksite best = null;
        double bestCost = Double.POSITIVE_INFINITY;
        for (Direction inward : Direction.Type.HORIZONTAL) {
            Direction along = inward.rotateYCounterclockwise();
            for (int depth = 1; depth <= 3; depth++) {
                for (int x = -3; x <= 0; x++) {
                    ShoreSite site = new ShoreSite(feet.offset(inward, depth).offset(along, x), along, inward);
                    if (rejected.contains(site)) continue;
                    PortalWorksite plan = dry(probe, site, method);
                    if (plan == null || plan.supports > available) continue;
                    double cost = plan.supports * 2 + plan.clear.size() + Math.abs(x + 1.5) + Math.abs(depth - 2);
                    if (cost < bestCost) {
                        bestCost = cost;
                        best = plan;
                    }
                }
            }
        }
        return best;
    }

    static PortalWorksite dry(CellProbe probe, ShoreSite s, Method method) {
        boolean mold = method == Method.MOLD;
        List<BlockPos> fill = new ArrayList<>();
        List<BlockPos> clear = new ArrayList<>();
        // Three stair blocks and an upper corner, plus two backing columns for the waterfall.
        int supports = mold ? 11 : 4;
        for (int x = 0; x < 4; x++) {
            BlockPos base = s.a0().offset(s.along(), x);
            boolean center = x == 1 || x == 2;
            for (int row = 2; row >= (mold && center ? -1 : 0); row--) {
                BlockPos floor = base.offset(s.shore(), row).down();
                boolean cut = center && (row == 0 || mold && row == 1);
                if (cut) {
                    // A witnessed, mineable cap is not proof of a floor underneath it.
                    // Inspect the exposed bottom before introducing water or lava.
                    if (!probe.isClearableDryBlock(floor) || !probe.isSolid(floor)
                            || !probe.isSubsurfaceFloorOrLava(floor.down()) || probe.isStillLava(floor.down())) return null;
                } else if (!probe.isSolid(floor)) {
                    // Only patch witnessed shallow notches. Never bridge a void or lava with a work pad.
                    if (!probe.isPassableAir(floor) || !probe.isSolid(floor.down()) || fill.size() >= 4) return null;
                    fill.add(floor);
                }
                int height = row == 2 && x == 1 ? 5 : 4;
                for (int y = height - 1; y >= 0; y--) {
                    BlockPos p = floor.up(y + 1);
                    if (probe.isPassableAir(p) || probe.unknown(p)) continue;
                    if (probe.isSolid(p) && (p.equals(s.dryStep()) || p.equals(s.dryTower().down())
                            || p.equals(s.dryTower()) || p.equals(s.s9()))) {
                        supports--;
                        continue;
                    }
                    if (row < 0 && probe.isSolid(p)) {
                        if (y < 3 || x == 2) supports--;
                        continue;
                    }
                    if (!probe.isClearableDryBlock(p) || clear.size() >= 16) return null;
                    clear.add(p);
                }
            }
        }
        return new PortalWorksite(s, method, List.copyOf(clear), List.copyOf(fill), supports + fill.size());
    }

    /** A source needs a witnessed dry rim, not merely a remembered lava coordinate.
     * A short connected walk permits separate pools and stepped banks. Live bucket rays
     * and route execution still decide whether the chosen vantage actually works. */
    static Map<BlockPos, BlockPos> sources(CellProbe probe, Collection<BlockPos> lava, BlockPos feet,
                                          Set<BlockPos> skip) {
        Map<BlockPos, BlockPos> sources = new HashMap<>();
        if (lava.isEmpty()) return sources;
        Map<BlockPos, Integer> steps = new HashMap<>();
        List<BlockPos> open = new ArrayList<>();
        if (!standing(probe, feet)) return sources;
        open.add(feet);
        steps.put(feet, 0);
        for (int i = 0; i < open.size() && i < 768; i++) {
            BlockPos p = open.get(i);
            int distance = steps.get(p) + 1;
            if (distance > 20) continue;
            for (Direction d : Direction.Type.HORIZONTAL) {
                BlockPos next = p.offset(d);
                if (probe.isSolid(next)) {
                    if (!probe.isPassableAir(p.up(2))) continue;
                    next = next.up();
                } else if (probe.isPassableAir(next.down())) {
                    if (!probe.isPassableAir(next.up())) continue;
                    next = next.down();
                }
                if (!steps.containsKey(next) && standing(probe, next)) {
                    steps.put(next, distance);
                    open.add(next);
                }
            }
        }
        for (BlockPos p : lava) {
            if (skip.contains(p) || p.getSquaredDistance(feet) > 20 * 20 || !probe.isStillLava(p)) continue;
            BlockPos best = null;
            int bestCost = Integer.MAX_VALUE;
            for (int dy = 1; dy <= 2; dy++) {
                for (int x = -3; x <= 3; x++) {
                    for (int z = -3; z <= 3; z++) {
                        int r2 = x * x + z * z;
                        if (r2 == 0 || r2 > (dy == 1 ? 10 : 5)) continue;
                        BlockPos rim = p.add(x, dy, z);
                        Integer cost = steps.get(rim);
                        if (cost == null || cost + r2 + dy >= bestCost) continue;
                        bestCost = cost + r2 + dy;
                        best = rim;
                    }
                }
            }
            if (best != null) sources.put(p, best);
        }
        return sources;
    }

    private static boolean standing(CellProbe probe, BlockPos feet) {
        return probe.isSolid(feet.down()) && probe.isPassableAir(feet) && probe.isPassableAir(feet.up());
    }

    boolean enoughSources(Collection<BlockPos> sources) {
        int need = method == Method.SHORE ? 8 : 10;
        for (BlockPos source : sources) {
            if (method == Method.SHORE && (source.equals(site.a1().offset(site.inward()))
                    || source.equals(site.a2().offset(site.inward())) || fill.contains(source)
                    || site.isFrameOrInterior(source))) continue;
            if (--need == 0) return true;
        }
        return false;
    }
}
