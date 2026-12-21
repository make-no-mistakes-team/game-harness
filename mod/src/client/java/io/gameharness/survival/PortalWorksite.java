package io.gameharness.survival;

import io.gameharness.survival.PortalCaster.CellProbe;
import io.gameharness.survival.PortalCaster.ShoreSite;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;

/** A surveyed work pad, independent of the shape, height and contiguity of the lava. */
record PortalWorksite(ShoreSite site, Method method, List<BlockPos> clear, List<BlockPos> fill,
                      int supports, BlockPos dockOverride) {
    enum Method { SHORE, MOLD, FRAME }

    PortalWorksite(ShoreSite site, Method method, List<BlockPos> clear, List<BlockPos> fill, int supports) {
        this(site, method, clear, fill, supports, null);
    }

    /** Keep the paid plane and return point. Casting curbs and drains are no longer fill obligations. */
    PortalWorksite asFrame() {
        return method == Method.FRAME ? this : new PortalWorksite(site, Method.FRAME, List.of(), List.of(), 0, dock());
    }

    static boolean nearBank(ShoreSite site, BlockPos feet) {
        BlockPos pad = site.a1().offset(site.shore(), 2).up();
        return Math.abs(feet.getY() - pad.getY()) <= 2 && feet.getSquaredDistance(pad) <= 36;
    }

    static PortalWorksite shore(CellProbe probe, ShoreSite site) {
        var fall = new ShoreWaterfall(site);
        boolean shallow = probe.isStillLava(site.a1()) && probe.isStillLava(site.a2())
            && !probe.isStillLava(site.a1().down()) && !probe.isStillLava(site.a2().down());
        int supports = fall.supports().size() + (shallow ? 1 : 4);
        List<BlockPos> fill = site.bankFillCells();
        for (BlockPos p : fill) if (!probe.isSolid(p) && !probe.unknown(p)) supports++;
        for (BlockPos base : List.of(site.a1(), site.a2())) {
            if (!probe.isSolid(base.down()) && !probe.unknown(base.down())) supports++;
            if (!shallow && probe.isSolid(base)) supports--;
        }
        return new PortalWorksite(site, Method.SHORE, site.bankClearCells(), fill, supports);
    }

    boolean displacesBank(CellProbe probe) {
        return method == Method.SHORE && fill.stream().filter(probe::isStillLava).limit(2).count() >= 2;
    }

    boolean sealable(CellProbe probe) {
        for (BlockPos base : List.of(site.a1(), site.a2())) {
            BlockPos threshold = base.down();
            BlockPos back = base.offset(site.inward());
            if (!probe.isSolid(back) && !probe.isStillLava(back) && !probe.unknown(back)) return false;
            for (BlockPos p : List.of(threshold.down(), back.down(), threshold.offset(site.shore()),
                    base.equals(site.a1()) ? site.a0().down() : site.a3().down())) {
                if (!probe.isSolid(p) && !probe.unknown(p) && !fill.contains(p)) return false;
            }
        }
        return true;
    }

    boolean canPrepare(CellProbe probe, Set<BlockPos> blocked) {
        for (BlockPos p : blocked) {
            if (fill.contains(p) && !probe.isSolid(p)) return false;
        }
        return true;
    }

    /** A shallow threshold and two-step working stair keep the lintel within vanilla reach. */
    static PortalWorksite findDry(CellProbe probe, BlockPos feet, Method method, int available,
                                  Set<ShoreSite> rejected) {
        return findDry(probe, feet, method, available, rejected, Set.of());
    }

    static PortalWorksite findDry(CellProbe probe, BlockPos feet, Method method, int available,
                                  Set<ShoreSite> rejected, Set<BlockPos> blocked) {
        return dryCandidates(probe, feet, method, rejected, blocked).stream()
            .filter(plan -> plan.supports <= available).findFirst().orElse(null);
    }

    static List<PortalWorksite> dryCandidates(CellProbe probe, BlockPos feet, Method method,
                                              Set<ShoreSite> rejected, Set<BlockPos> blocked) {
        List<PortalWorksite> candidates = new ArrayList<>();
        for (Direction inward : Direction.Type.HORIZONTAL) {
            Direction along = inward.rotateYCounterclockwise();
            for (int depth = 1; depth <= 3; depth++) {
                for (int x = -3; x <= 0; x++) {
                    ShoreSite site = new ShoreSite(feet.offset(inward, depth).offset(along, x), along, inward);
                    PortalWorksite plan = dry(probe, site, method);
                    if (plan != null && !rejected.contains(plan.site()) && plan.canPrepare(probe, blocked)) candidates.add(plan);
                }
            }
        }
        candidates.sort(Comparator.comparingDouble(plan -> plan.supports * 2 + plan.clear.size()
            + Math.sqrt(plan.dock().getSquaredDistance(feet))));
        return candidates;
    }

    BlockPos dock() {
        if (dockOverride != null) return dockOverride;
        if (method == Method.MOLD) return new ShoreWaterfall(site).pad();
        // The middle of the bank becomes the outlet and its baffle.
        // Return around the low end, which remains open even after conversion.
        if (method == Method.SHORE) return site.a0().offset(site.shore(), 2).up();
        return site.a2().offset(site.shore(), 2);
    }

    /** Cut a recessed basin in a dry pad. The water curtain is on the far
     * side, so the two front treads stay connected to the supply route. */
    static PortalWorksite basin(CellProbe probe, ShoreSite s, List<BlockPos> inspect) {
        ShoreWaterfall fall = new ShoreWaterfall(s);
        var supports = new HashSet<>(fall.supports());
        List<BlockPos> clear = new ArrayList<>();
        List<BlockPos> fill = new ArrayList<>();
        for (int x = 0; x < 4; x++) {
            BlockPos base = s.a0().offset(s.along(), x);
            for (int row = -1; row <= 2; row++) {
                BlockPos floor = base.offset(s.shore(), row);
                if (inspect != null && probe.unknown(floor)) {
                    // The next view can reveal ground or a void. Never bill an
                    // unknown cell as foundation or include it in a walking route.
                    inspect.add(floor);
                } else if (row == 0) {
                    // Material must be mineable, with another full layer
                    // underneath. Check the hidden part again before each cut.
                    if (!probe.isSolid(floor) || !probe.isClearableDryBlock(floor)
                            || probe.isStillLava(floor.down()) || !probe.isSubsurfaceFloorOrLava(floor.down())) return null;
                    if ((x == 1 || x == 2) && (probe.isStillLava(floor.down(2))
                            || !probe.isSubsurfaceFloorOrLava(floor.down(2)))) return null;
                } else if (!probe.isSolid(floor)) {
                    if (probe.unknown(floor) && probe.isClearableDryBlock(floor.up())) {
                        fill.add(floor);
                    } else if (probe.isPassableAir(floor) && probe.isSolid(floor.down()) && fill.size() < 4) {
                        fill.add(floor);
                    } else return null;
                }
                int height = row == 0 || row == 1 ? 3 : 2;
                for (int y = height; y >= 1; y--) {
                    BlockPos p = floor.up(y);
                    if (probe.isPassableAir(p) || probe.unknown(p)) continue;
                    if (probe.isGuideSupport(p) && !(y == 1 && probe.unknown(floor)) && supports.remove(p)) continue;
                    if (!probe.isClearableDryBlock(p) || clear.size() >= 24) return null;
                    clear.add(p);
                }
            }
        }
        for (var flank : List.of(s.a0().offset(s.backAlong()), s.a3().offset(s.along()))) {
            if (!probe.isSolid(flank) && !probe.unknown(flank)) return null;
        }
        return new PortalWorksite(s, Method.MOLD, List.copyOf(clear), List.copyOf(fill), supports.size() + fill.size());
    }

    static PortalWorksite dry(CellProbe probe, ShoreSite s, Method method) {
        if (method == Method.MOLD)
            return basin(probe, new ShoreSite(s.foot0().down(), s.along(), s.shore()), null);
        List<BlockPos> fill = new ArrayList<>();
        List<BlockPos> clear = new ArrayList<>();
        var access = CarriedFrame.access(s, probe, Set.of(), false);
        if (access == null) return null;
        for (int x = 0; x < 4; x++) {
            BlockPos base = s.a0().offset(s.along(), x);
            for (int row = 2; row >= 0; row--) {
                BlockPos floor = base.offset(s.shore(), row).down();
                if (row == 0 && (x == 1 || x == 2)) {
                    if (!probe.isClearableDryBlock(floor) || !probe.isSolid(floor)
                            || !probe.isSubsurfaceFloorOrLava(floor.down()) || probe.isStillLava(floor.down())) return null;
                } else if (probe.unknown(floor) && probe.isClearableDryBlock(floor.up())
                        && !access.keep().contains(floor.up())) {
                    fill.add(floor);
                } else if (!probe.isSolid(floor)) {
                    if (!probe.isPassableAir(floor) || !probe.isSolid(floor.down()) || fill.size() >= 4) return null;
                    fill.add(floor);
                }
                int height = access.keep().contains(floor.up(2)) ? 5 : 4;
                for (int y = height; y > 0; y--) {
                    BlockPos p = floor.up(y);
                    if (probe.isPassableAir(p) || probe.unknown(p)) continue;
                    if (probe.isSolid(p) && access.keep().contains(p)) continue;
                    if (!probe.isClearableDryBlock(p) || clear.size() >= 16) return null;
                    clear.add(p);
                }
            }
        }
        return new PortalWorksite(s, method, List.copyOf(clear), List.copyOf(fill), access.cost() + fill.size());
    }

    record Walk(BlockPos from, int distance) {}

    /** A fast route over a cooled corner can ask the motor to release
     * crouch beside an open lava drop. Price only executable descents.
     * Execution still checks alignment and the live runout. */
    static Pathfinder.Goal dryApproach(Perception sight, BlockPos dest) {
        var goal = Pathfinder.Goal.near(dest, .75);
        return new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) { return goal.isSatisfied(x, y, z); }
            public double heuristic(int x, int y, int z) { return goal.heuristic(x, y, z); }

            public boolean allowsStep(Pathfinder.Step step) {
                if (step.kind() == Pathfinder.MoveKind.SWIM) return false;
                if (step.kind() != Pathfinder.MoveKind.DROP) return true;
                BlockPos from = step.from(), to = step.to();
                if (!Pathfinder.dry(sight.getObserved(to))) return false;
                return !exposedDrop(sight, from, to) || RouteExecutor.dryTerrace(step, sight::getObserved, sight::getObserved);
            }
        };
    }

    static boolean exposedDrop(Perception sight, BlockPos from, BlockPos to) {
        return Pathfinder.isAdjacentToOpenLavaDrop(sight, from.getX(), from.getY(), from.getZ())
            || Pathfinder.isAdjacentToOpenLavaDrop(sight, to.getX(), to.getY(), to.getZ())
            || RouteExecutor.cornerFlow(sight, from, to);
    }

    /** Sneaking can leave the center over air while an edge of the body still
     * rests on a stair. Walk back onto that tread before using it as a route origin. */
    static BlockPos surveyTread(CellProbe probe, BlockPos center, BlockPos support, Box body) {
        if (support == null || support.getY() != center.getY() - 1 || probe.isSolid(center.down())
                || !RouteExecutor.supportsPlayer(body, support)) return null;
        var tread = support.up();
        return standing(probe, tread) ? tread : null;
    }

    /** Cardinal paths over witnessed dry ground. A surveyed cap or planned fill is never a tread. */
    static Map<BlockPos, Walk> walks(CellProbe probe, BlockPos feet, int limit) {
        return walks(probe, feet, limit, Set.of());
    }

    static Map<BlockPos, Walk> walks(CellProbe probe, BlockPos feet, int limit, Set<BlockPos> reserved) {
        return walks(probe, feet, limit, reserved, (from, to) -> true);
    }

    static Map<BlockPos, Walk> walks(CellProbe probe, BlockPos feet, int limit, Set<BlockPos> reserved,
                                     BiPredicate<BlockPos, BlockPos> allowed) {
        if (!standing(probe, feet) || reserved.contains(feet)) return Map.of();
        Map<BlockPos, Walk> steps = new LinkedHashMap<>();
        List<BlockPos> open = new ArrayList<>();
        open.add(feet);
        steps.put(feet, new Walk(null, 0));
        for (int i = 0; i < open.size() && i < 768; i++) {
            BlockPos p = open.get(i);
            int distance = steps.get(p).distance + 1;
            if (distance > limit) break;
            for (Direction d : Direction.Type.HORIZONTAL) {
                BlockPos next = p.offset(d);
                if (probe.isSolid(next)) {
                    if (!probe.isWalkableSpace(p.up(2))) continue;
                    next = next.up();
                } else if (probe.isWalkableSpace(next.down())) {
                    if (!probe.isWalkableSpace(next.up())) continue;
                    next = next.down();
                }
                if (!steps.containsKey(next) && !reserved.contains(next) && !reserved.contains(next.down())
                        && !reserved.contains(next.up()) && standing(probe, next) && allowed.test(p, next)) {
                    steps.put(next, new Walk(p, distance));
                    open.add(next);
                }
            }
        }
        return steps;
    }

    static Pathfinder.Plan path(Map<BlockPos, Walk> walks, BlockPos end) {
        List<Pathfinder.Step> steps = new ArrayList<>(walks.get(end).distance);
        for (BlockPos to = end; walks.get(to).from != null;) {
            BlockPos from = walks.get(to).from;
            int rise = to.getY() - from.getY();
            var kind = rise > 0 ? Pathfinder.MoveKind.STEP_UP
                : rise < 0 ? Pathfinder.MoveKind.DROP : Pathfinder.MoveKind.WALK;
            steps.add(new Pathfinder.Step(from, to, kind, List.of(), List.of(), rise == 0 ? 4.2 : 7));
            to = from;
        }
        Collections.reverse(steps);
        return new Pathfinder.Plan(steps, true, end, true);
    }

    /** A cramped lip may have a dry casting floor just behind it. Walk there before starting work. */
    static Pathfinder.Plan nextMold(CellProbe probe, Collection<BlockPos> lava, BlockPos feet, int available,
                                    Set<BlockPos> visited, Set<ShoreSite> rejected, Set<BlockPos> blocked) {
        if (lava.size() < 10) return null;
        var walks = walks(probe, feet, 6);
        int tried = 0;
        for (BlockPos stand : walks.keySet()) {
            if (stand.equals(feet) || visited.contains(stand)) continue;
            // Look for a roomy patch, rather than evaluating all 48 orientations on every stair.
            int neighbors = 0;
            for (Direction side : Direction.Type.HORIZONTAL) if (standing(probe, stand.offset(side))) neighbors++;
            if (neighbors < 3) continue;
            var mold = findDry(probe, stand, Method.MOLD, available, rejected, blocked);
            if (mold != null && mold.enoughSources(sources(probe, lava, stand, Set.of()).keySet())) {
                return path(walks, stand);
            }
            if (++tried == 8) break;
        }
        return null;
    }

    /** Prefer a new view of a cluster to another sweep from the same shelf. */
    static Pathfinder.Plan nextRim(CellProbe probe, Collection<BlockPos> lava, BlockPos feet, Set<BlockPos> visited) {
        var walks = walks(probe, feet, 12);
        if (walks.size() <= 1) return null;
        List<BlockPos> local = new ArrayList<>();
        for (BlockPos p : lava) {
            if (p.getSquaredDistance(feet) <= 22 * 22 && probe.isStillLava(p)) local.add(p);
        }
        BlockPos best = null;
        int bestScore = Integer.MIN_VALUE;
        for (var entry : walks.entrySet()) {
            BlockPos rim = entry.getKey();
            if (rim.equals(feet) || visited.contains(rim)) continue;
            int score = -entry.getValue().distance;
            int visible = 0;
            for (BlockPos p : local) {
                int dy = rim.getY() - p.getY();
                if (dy < 1 || dy > 3 || rim.getSquaredDistance(p) > 16) continue;
                score += 4 - dy;
                visible++;
            }
            if (visible > 0 && score > bestScore) {
                bestScore = score;
                best = rim;
            }
        }
        return best == null ? null : path(walks, best);
    }

    /** A short connected walk permits separate pools and stepped banks. Live bucket rays
     * still decide whether the chosen vantage actually works. */
    static Map<BlockPos, BlockPos> sources(CellProbe probe, Collection<BlockPos> lava, BlockPos feet,
                                          Set<BlockPos> skip) {
        if (lava.isEmpty()) return Map.of();
        var steps = walks(probe, feet, 20);
        if (steps.isEmpty()) return Map.of();
        Map<BlockPos, BlockPos> sources = new HashMap<>();
        for (BlockPos p : lava) {
            if (skip.contains(p) || p.getSquaredDistance(feet) > 20 * 20 || !probe.isStillLava(p)) continue;
            BlockPos best = null;
            int bestCost = Integer.MAX_VALUE;
            for (int dy = 1; dy <= 3; dy++) {
                for (int x = -3; x <= 3; x++) {
                    for (int z = -3; z <= 3; z++) {
                        int r2 = x * x + z * z;
                        if (r2 == 0 || r2 > (dy == 1 ? 10 : dy == 2 ? 5 : 4)) continue;
                        BlockPos rim = p.add(x, dy, z);
                        Walk walk = steps.get(rim);
                        if (walk == null || walk.distance + r2 + dy >= bestCost) continue;
                        bestCost = walk.distance + r2 + dy;
                        best = rim;
                    }
                }
            }
            if (best != null) sources.put(p, best);
        }
        return sources;
    }

    static boolean standing(CellProbe probe, BlockPos feet) {
        return probe.isSolid(feet.down()) && probe.isWalkableSpace(feet) && probe.isWalkableSpace(feet.up());
    }

    boolean suppliesPour(BlockPos source) {
        return !site.isFrameOrInterior(source) && !fill.contains(source)
            && !source.equals(site.a1().offset(site.inward())) && !source.equals(site.a2().offset(site.inward()));
    }

    boolean enoughSources(Collection<BlockPos> sources) {
        int need = method == Method.SHORE ? 8 : 10;
        for (BlockPos source : sources) {
            if (!suppliesPour(source)) continue;
            if (--need == 0) return true;
        }
        return false;
    }
}
