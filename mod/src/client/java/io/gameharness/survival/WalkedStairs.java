package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** Per-dimension memories of dry landings. An old sequence suggests where to
 * rejoin; it is never handed to the executor as a movement plan. */
final class WalkedStairs {
    private static final int WINDOW = 448;
    private static final int MAX_FLIGHTS = 10;
    private static final int MAX_LANDINGS = 2048;
    // A flat supply trip can outlast the stairs window without leaving a
    // flight. Keep a bounded set of actual landings, never a route to replay.
    private final LinkedHashSet<BlockPos> landings = new LinkedHashSet<>();
    private record Flight(List<BlockPos> path, int rise) {}
    private final List<Flight> flights = new ArrayList<>();
    private final List<BlockPos> recent = new ArrayList<>();

    void record(BlockPos feet) {
        if (!recent.isEmpty()) {
            var last = recent.getLast();
            if (feet.equals(last)) return;
            if (feet.getSquaredDistance(last) > 64) endVisit();
        }
        if (recent.size() == WINDOW) {
            save();
            // The turn or the mine entrance may straddle a window boundary.
            recent.subList(0, WINDOW / 2).clear();
        }
        BlockPos at = feet.toImmutable();
        recent.add(at);
        landings.addLast(at);
        if (landings.size() > MAX_LANDINGS) landings.removeFirst();
    }

    void endVisit() {
        save();
        recent.clear();
        landings.clear();
    }

    BlockPos visitedNear(BlockPos point, int range, java.util.function.Predicate<BlockPos> usable) {
        BlockPos best = null;
        double limit = Math.min(8, range);
        double closest = limit * limit;
        for (var p : landings.reversed()) {
            double distance = point.getSquaredDistance(p);
            if (distance > closest || (best != null && distance == closest) || !usable.test(p)) continue;
            best = p;
            closest = distance;
        }
        return best;
    }

    BlockPos lastLanding(java.util.function.Predicate<BlockPos> usable) {
        for (int i = recent.size() - 1; i >= 0; --i) {
            if (usable.test(recent.get(i))) return recent.get(i);
        }
        return null;
    }

    private void save() {
        if (recent.isEmpty()) return;
        int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE;
        for (var p : recent) {
            low = Math.min(low, p.getY());
            high = Math.max(high, p.getY());
        }
        if (high - low < 8) return;
        flights.add(new Flight(List.copyOf(recent), high - low));
        if (flights.size() > MAX_FLIGHTS) {
            // Reserve half the space for recent routes. Among older routes
            // retain the deeper flights in preference to small surface hills.
            int discard = 0;
            for (int i = 1; i <= MAX_FLIGHTS / 2; i++)
                if (flights.get(i).rise() < flights.get(discard).rise()) discard = i;
            flights.remove(discard);
        }
    }

    // Only keep the body column already observed on each landing. There is
    // no implied rock, clearance or remembered block where a sample is absent.
    Set<Long> retainedCells() {
        var cells = new HashSet<Long>();
        for (var flight : flights) retain(cells, flight.path());
        retain(cells, landings);
        retain(cells, recent);
        return cells;
    }

    private static void retain(Set<Long> cells, Iterable<BlockPos> path) {
        for (var p : path)
            for (int h = -1; h <= 2; h++) cells.add(BlockPos.asLong(p.getX(), p.getY() + h, p.getZ()));
    }

    Return toward(BlockPos feet, BlockPos target, double range) {
        if (target == null || feet.getY() - target.getY() < 8) return null;
        // Reject unrelated waypoints without building a route index.
        if (!nearTarget(recent, target, range)
                && flights.stream().noneMatch(f -> nearTarget(f.path(), target, range))) return null;
        // A mine can span multiple overlapping windows. Link them only
        // through a common landing, never by assuming two tunnels connect.
        var links = new HashMap<BlockPos, Set<BlockPos>>();
        for (var flight : flights) link(links, flight.path());
        link(links, recent);
        var remaining = new HashMap<BlockPos, Integer>();
        var open = new ArrayDeque<BlockPos>();
        for (var p : links.keySet()) {
            if (p.getSquaredDistance(target) <= range * range) {
                remaining.put(p, 0);
                open.add(p);
            }
        }
        while (!open.isEmpty()) {
            var p = open.removeFirst();
            int left = remaining.get(p) + 1;
            if (left >= WINDOW) continue;
            for (var q : links.get(p)) {
                if (remaining.putIfAbsent(q, left) == null) open.addLast(q);
            }
        }
        if (remaining.isEmpty()) return null;
        var route = new Return(remaining, target, range);
        return route.select(feet) == null ? null : route;
    }

    private static boolean nearTarget(List<BlockPos> path, BlockPos target, double range) {
        for (var p : path) if (p.getSquaredDistance(target) <= range * range) return true;
        return false;
    }

    // Treat reverse traversal as a lead. The planner and executor still
    // have to establish that the rise, drop and headroom work in reverse.
    private static void link(Map<BlockPos, Set<BlockPos>> links, List<BlockPos> path) {
        for (int i = 1; i < path.size(); i++) {
            var p = path.get(i - 1);
            var q = path.get(i);
            links.computeIfAbsent(p, ignored -> new HashSet<>()).add(q);
            links.computeIfAbsent(q, ignored -> new HashSet<>()).add(p);
        }
    }

    static final class Return {
        private static final Pathfinder.Options WALK =
            new Pathfinder.Options(false, true, false, false, false, true, 2, 0);
        private final Map<BlockPos, Integer> remaining;
        private final BlockPos target;
        private final double range;
        private int best = WINDOW, failures, edits, legs, lookUntil;
        private BlockPos focus, lastFailure;
        private Pathfinder.Plan active;

        private Return(Map<BlockPos, Integer> remaining, BlockPos target, double range) {
            this.remaining = remaining;
            this.target = target;
            this.range = range;
        }

        BlockPos focus() { return focus; }
        boolean owns(Pathfinder.Plan route) { return route != null && route == active; }
        boolean stopped() { return failures >= 3 || legs >= 48; }
        boolean looking(int tick) { return tick < lookUntil; }

        private BlockPos select(BlockPos feet) {
            int here = remaining.getOrDefault(feet, WINDOW);
            if (here < best) {
                best = here;
                failures = 0;
                lastFailure = null;
            }
            BlockPos hint = null;
            double score = Double.POSITIVE_INFINITY;
            for (var entry : remaining.entrySet()) {
                var p = entry.getKey();
                int left = entry.getValue();
                if (left >= best || p.getSquaredDistance(feet) > 48 * 48
                        || Math.abs(p.getY() - feet.getY()) > 16) continue;
                if (here == WINDOW && left > 72 + 4 * (feet.getY() - target.getY())) continue;
                double cost = Math.sqrt(p.getSquaredDistance(feet)) + .3 * left;
                if (here != WINDOW) cost += 2 * Math.abs((here - left) - 12);
                if (lastFailure != null && p.getSquaredDistance(lastFailure) <= 16) cost += 20;
                if (cost < score) {
                    score = cost;
                    hint = p;
                }
            }
            return hint;
        }

        Pathfinder.Plan plan(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                             BlockPos feet, int blocks, int tick) {
            if (stopped() || looking(tick)) return null;
            focus = select(feet);
            if (best == 0) focus = target;
            if (focus == null) {
                failures = 3;
                return null;
            }
            // Off the old flight, any reachable entry is useful. On it, seek
            // several treads farther along, even around a level switchback.
            int here = remaining.getOrDefault(feet, WINDOW);
            int next = here == WINDOW ? best - 1 : Math.max(0, best - 10);
            var toward = Pathfinder.Goal.near(focus, 0);
            var goal = new Pathfinder.Goal() {
                public boolean isSatisfied(int x, int y, int z) {
                    var p = new BlockPos(x, y, z);
                    if (p.getSquaredDistance(target) <= range * range) return true;
                    return best > 0 && remaining.getOrDefault(p, WINDOW) <= next;
                }

                public double heuristic(int x, int y, int z) { return toward.heuristic(x, y, z); }

                public boolean allowsStep(Pathfinder.Step step) {
                    var to = step.to();
                    if (to.getSquaredDistance(feet) > 48 * 48 || to.getY() > feet.getY() + 12
                            || sight.isNearKnownLava(to.getX(), to.getY(), to.getZ())
                            || Pathfinder.isAdjacentToOpenLavaDrop(sight, to.getX(), to.getY(), to.getZ())) return false;
                    for (var cut : step.toBreak()) {
                        var state = sight.getObserved(cut);
                        if (state == null || HeldMining.needsHarvest(state)
                                || remaining.containsKey(cut.up())) return false;
                    }
                    return true;
                }
            };
            var route = paths.search(sight, player, feet, goal, WALK);
            if (!route.complete() && edits < 4) {
                // A short observed repair can reconnect a broken lip. Never
                // pay for a partial excavation or infer a new flight.
                var repair = paths.search(sight, player, feet, goal,
                    Pathfinder.Options.travel(Math.min(1, blocks), false));
                if (!repair.complete() && here != WINDOW && here == best && blocks >= 2 && edits <= 2) {
                    var climb = reverseDrop(paths, sight, player, feet, goal);
                    if (climb != null) repair = climb;
                }
                int price = repair.steps().stream().mapToInt(s -> s.toBreak().size() + s.toPlace().size()).sum();
                if (repair.complete() && repair.steps().size() <= 32 && edits + price <= 4) route = repair;
            }
            if (route.isEmpty() || !route.complete() && !usefulPrefix(feet, route.bestNode())) {
                failed(tick);
                return null;
            }
            var steps = route.steps().subList(0, Math.min(16, route.steps().size()));
            for (var step : steps) edits += step.toBreak().size() + step.toPlace().size();
            active = new Pathfinder.Plan(List.copyOf(steps), true, steps.getLast().to(), true);
            legs++;
            return active;
        }

        // A three-block drop was walkable on the way out. Only pay for the
        // reverse when both placements and the step off onto the old lip fit.
        private Pathfinder.Plan reverseDrop(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                                            BlockPos feet, Pathfinder.Goal onward) {
            if (!LavaSearch.safeColumn(sight, feet)) return null;
            for (var side : Direction.Type.HORIZONTAL) {
                var lip = feet.up(3).offset(side);
                if (remaining.getOrDefault(lip, WINDOW) != best - 1
                        || !LavaSurvey.tread(sight, lip) || !LavaSearch.safeColumn(sight, lip)) continue;
                for (int h = 4; h >= 2; --h) {
                    if (sight.getObserved(feet.up(h)) == null) {
                        focus = feet.up(h);
                        return null;
                    }
                }
                var rise = paths.search(sight, player, feet, Pathfinder.Goal.near(lip, 0), Pathfinder.Options.passage(2));
                var steps = rise.steps();
                if (rise.complete() && steps.size() == 3 && steps.getFirst().kind() == Pathfinder.MoveKind.PILLAR
                        && steps.get(1).kind() == Pathfinder.MoveKind.PILLAR
                        && steps.getLast().kind() == Pathfinder.MoveKind.STEP_UP
                        && steps.stream().allMatch(s -> s.toBreak().isEmpty() && onward.allowsStep(s))) return rise;
            }
            return null;
        }

        private boolean usefulPrefix(BlockPos feet, BlockPos end) {
            if (remaining.getOrDefault(end, WINDOW) < best) return true;
            return !remaining.containsKey(feet)
                && Math.sqrt(end.getSquaredDistance(focus)) + 3 <= Math.sqrt(feet.getSquaredDistance(focus));
        }

        void failed(int tick) {
            lastFailure = focus;
            active = null;
            failures++;
            lookUntil = tick + 12;
        }
    }
}
