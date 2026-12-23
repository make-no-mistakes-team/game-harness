package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.ArrayList;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.registry.RegistryKey;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

/** Refund bounded work already spent gaining ground, never time spent waiting for a route. */
final class TravelProgress {
    private static final int MAX_REFUND = 7200;
    // Observed travel with all edits disabled: a flooded or missing tread needs a different route.
    private static final Pathfinder.Options RETRACE = new Pathfinder.Options(false, true, false, false, false, true, 2, 0);
    private BlockPos destination, vicinity, lastFeet;
    private double initialDistance;
    private int startY, highestY, closestGain, credited, lastCreditAt;
    private int lastTravel, lastRise, attempts, scanUntil;
    private int journeyBest, journeyCredit, handCuts;
    private int mostLogs;
    private final ArrayList<BlockPos> trail = new ArrayList<>();
    private int shortestTrail, retryStairsAt;
    private Pathfinder.Plan stairPlan, repairPlan;
    private WalkedStairs.Return returning;
    private int returnEpoch, nextCheck;
    private BlockPos checkedFrom;
    // The loop-erased trail loses every stair on the way back up. Keep recent
    // landings separately so an order to return below can find the same flight.
    private final ArrayDeque<BlockPos> walked = new ArrayDeque<>();
    // Unlike the short route hint, a mined landing survives an uphill supply or ore detour.
    private record Descent(RegistryKey<World> world, BlockPos tip, int dx, int dz, int tick) {}
    private Descent descent;
    private BlockPos previousLanding;
    private final ArrayList<BlockPos> treads = new ArrayList<>();
    private BlockPos lastTread;
    private int returns, treadSince, frontier, inspectUntil;
    private boolean triedRepair;
    private record Failure(BlockPos target, BlockPos feet, double range, int tick) {}
    private final ArrayDeque<Failure> failures = new ArrayDeque<>();

    void reset() {
        returning = null;
        checkedFrom = null;
        vicinity = null;
        attempts = scanUntil = 0;
        trail.clear();
        walked.clear();
        previousLanding = null;
        descent = null;
        failures.clear();
        clearTreads();
        stairPlan = repairPlan = null;
        retryStairsAt = 0;
    }

    void begin(BlockPos feet, BlockPos waypoint, int tick) {
        destination = waypoint;
        returning = null;
        checkedFrom = null;
        stairPlan = repairPlan = null;
        shortestTrail = trail.size();
        startY = highestY = waypoint == null ? Integer.MIN_VALUE : feet.getY();
        initialDistance = waypoint == null ? 0 : Math.sqrt(feet.getSquaredDistance(waypoint));
        lastFeet = null;
        journeyBest = journeyCredit = handCuts = 0;
        mostLogs = -1;
        closestGain = credited = lastCreditAt = scanUntil = 0;
        // Only observe() knows whether this is a landing. A reorder in the
        // air must neither add a tread nor reset the local retry budget.
        if (tick - lastTravel > 600) clearTreads();
    }

    // Restoring a search must not restore a stale route or erase a newly
    // walked stair. Carry just the clocks and their physical high-water marks.
    record Budget(int ticks, int journeyBest, int journeyCredit, int startY, int highestY,
                  int credited, int lastCreditAt) {}

    Budget budget(int activeTicks) {
        return new Budget(activeTicks, journeyBest, journeyCredit, startY, highestY, credited, lastCreditAt);
    }

    int resume(Budget budget, BlockPos feet) {
        journeyBest = budget.journeyBest();
        journeyCredit = budget.journeyCredit();
        startY = budget.startY();
        // An uphill detour is not a new rise earned by this search.
        highestY = startY == Integer.MIN_VALUE ? startY : Math.max(feet.getY(), budget.highestY());
        credited = budget.credited();
        lastCreditAt = budget.lastCreditAt();
        return budget.ticks();
    }

    // Keep a loop-erased path, not just the two ends of the last excavation:
    // an ore spur or a switchback can take us away from the exit before turning uphill.
    private void remember(BlockPos feet) {
        int size = trail.size();
        if (size > 0) {
            BlockPos last = trail.get(size - 1);
            if (feet.equals(last)) return;
            if (feet.getSquaredDistance(last) > 64) {
                trail.clear();
                walked.clear();
                descent = null;
                shortestTrail = 0;
            } else {
                int visited = trail.lastIndexOf(feet);
                if (visited >= 0) {
                    while (trail.size() > visited + 1) trail.removeLast();
                    rememberLanding(feet);
                    return;
                }
                if (size >= 512) {
                    trail.subList(0, 128).clear();
                    shortestTrail = Math.max(0, shortestTrail - 128);
                }
            }
        }
        trail.add(feet.toImmutable());
        rememberLanding(feet);
    }

    private void rememberLanding(BlockPos feet) {
        previousLanding = walked.peekLast();
        if (walked.size() == 512) walked.removeFirst();
        walked.addLast(feet.toImmutable());
    }

    void forgetDescent() { descent = null; }

    void recordDescent(RegistryKey<World> world, BlockPos feet, Pathfinder.Plan plan, int tick) {
        if (plan == null || previousLanding == null || !feet.equals(walked.peekLast())
                || previousLanding.getY() != feet.getY() + 1
                || descent != null && feet.equals(descent.tip)) return;
        for (var step : plan.steps()) {
            if (step.kind() == Pathfinder.MoveKind.STAIR_DOWN && feet.equals(step.to())
                    && (previousLanding.equals(step.from()) || previousLanding.equals(feet.up())) && !step.toBreak().isEmpty()) {
                descent = new Descent(world, feet.toImmutable(), feet.getX() - step.from().getX(),
                    feet.getZ() - step.from().getZ(), tick);
                return;
            }
        }
    }

    private boolean recentDescent(RegistryKey<World> world, BlockPos feet, int tick) {
        if (descent != null && (!world.equals(descent.world) || tick - descent.tick > 1800
                || feet.getSquaredDistance(descent.tip) > 24 * 24)) descent = null;
        return descent != null;
    }

    Pathfinder.Options descentHeading(Pathfinder.Options opts, RegistryKey<World> world, BlockPos feet, int tick) {
        return recentDescent(world, feet, tick) && feet.equals(descent.tip)
            ? opts.withStairHint(descent.dx, descent.dz) : opts;
    }

    Pathfinder.Plan resumeDescent(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                                  RegistryKey<World> world, BlockPos feet, int targetY, int tick) {
        if (!recentDescent(world, feet, tick) || tick < retryStairsAt) return null;
        var tip = descent.tip;
        if (feet.getY() <= Math.max(tip.getY(), targetY)) return null;
        if (targetY > tip.getY()) {
            // A shallower order can stop on the ascent we just walked. Don't
            // overshoot it or settle for a different tunnel at the same depth.
            BlockPos landing = null;
            for (var it = walked.descendingIterator(); it.hasNext();) {
                var tread = it.next();
                if (tip.equals(tread)) break;
                if (tread.getY() == targetY) landing = tread;
            }
            if (landing == null) return null;
            tip = landing;
        }
        int saved = feet.getY() - tip.getY();
        // Only a short, complete walk to the old face beats continuing here. In particular
        // don't cut a second staircase *to* the first, or walk a partial route into a flood.
        var plan = paths.search(sight, player, feet, Pathfinder.Goal.near(tip, 0), RETRACE);
        if (!plan.complete() || plan.steps().size() > 6 + 3 * saved || plan.steps().stream().anyMatch(s ->
                Pathfinder.isAdjacentToOpenLavaDrop(sight, s.to().getX(), s.to().getY(), s.to().getZ()))) {
            descent = null;
            return null;
        }
        stairPlan = plan;
        return plan;
    }

    // Only a named navigation destination can acquire a previous flight.
    // The survey, explicit digging and emergency escape paths keep their own budgets.
    WalkedStairs.Return returnToward(Perception sight, BlockPos feet, BlockPos target, double range, int tick) {
        if (target == null || !target.equals(destination) || returning == null && feet.getY() - target.getY() < 8
                && (!sight.stairs().includesLevelRoutes() || feet.getSquaredDistance(target) < 12 * 12))
            return null;
        if (returning != null && returnEpoch != sight.searchEpoch()) {
            returning = null;
            destination = null;
            return null;
        }
        if (returning == null && (checkedFrom == null || tick >= nextCheck
                && checkedFrom.getSquaredDistance(feet) > 12 * 12)) {
            returnEpoch = sight.searchEpoch();
            checkedFrom = feet.toImmutable();
            nextCheck = tick + 60;
            returning = sight.stairs().toward(feet, target, range);
        }
        return returning;
    }

    // Exhausting an old path does not disprove a new crossing or a surface
    // approach. Leave both the ordinary waypoint and its failure memory live.
    void leaveTrail(int tick) {
        returning = null;
        nextCheck = tick + 200;
    }

    // Reflexes can carry us across the next bend. Keep the destination
    // and remaining flight, but price a fresh leg from the new footing.
    boolean displacedReturn(Pathfinder.Plan plan, BlockPos feet) {
        return returning != null && returning.owns(plan) && lastFeet != null && !feet.equals(lastFeet);
    }

    Pathfinder.Plan descentRoute(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                                 BlockPos feet, BlockPos target, double range, int tick) {
        stairPlan = null;
        if (tick < retryStairsAt || feet.getY() - target.getY() < 4 || !feet.equals(walked.peekLast())) return null;
        // Work back to the last visit inside the requested radius. Aim at a
        // short leg of that ascent, not an inferred shortcut to its bottom.
        int level = Math.max(target.getY(), feet.getY() - 10);
        BlockPos leg = null;
        for (var it = walked.descendingIterator(); it.hasNext();) {
            BlockPos tread = it.next();
            if (tread.getY() == level) leg = tread;
            if (tread.getSquaredDistance(target) > range * range) continue;
            if (leg == null) leg = tread;
            var plan = paths.search(sight, player, feet, Pathfinder.Goal.near(leg, 0), RETRACE);
            if (!plan.isEmpty() && (plan.complete() || walked.contains(plan.bestNode())
                    && plan.bestNode().getY() < feet.getY()
                    && plan.bestNode().getSquaredDistance(leg) < feet.getSquaredDistance(leg))) stairPlan = plan;
            else blockStairs(tick);
            break;
        }
        return stairPlan;
    }

    // A refill may use a stair only if the walked trail actually reached a
    // level where the ordinary bank search could take over near this water.
    BlockPos waterLanding(Perception sight, BlockPos feet, BlockPos source) {
        BlockPos best = null;
        for (int i = trail.size() - 1; i >= Math.max(0, trail.size() - 97); i--) {
            BlockPos p = trail.get(i);
            if (p.getY() < feet.getY() - 3) break;
            if (p.getY() < feet.getY() + 4 || Math.abs(p.getY() - source.getY()) > 3
                    || !WaterSearch.inRange(p, source, true) || !LavaSurvey.tread(sight, p)
                    || !LavaSearch.safeColumn(sight, p)) continue;
            if (best == null || p.getSquaredDistance(source) < best.getSquaredDistance(source)) best = p;
        }
        return best;
    }

    Pathfinder.Plan stairRoute(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                               BlockPos feet, BlockPos target, int tick) {
        return stairRoute(paths, sight, player, feet, target, tick, null);
    }

    Pathfinder.Plan waterStairs(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                                BlockPos feet, BlockPos landing, int tick, int equipped) {
        return stairRoute(paths, sight, player, feet, landing, tick,
            Pathfinder.Options.travel(Math.min(1, equipped), false));
    }

    private Pathfinder.Plan stairRoute(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                                       BlockPos feet, BlockPos target, int tick, Pathfinder.Options repair) {
        stairPlan = null;
        if (tick < retryStairsAt || trail.isEmpty() || !feet.equals(trail.getLast())
                || target != null && target.getY() - feet.getY() < 4) return null;
        int end = trail.size() - 1;
        for (int i = end - 1; i >= Math.max(0, end - 96); --i) {
            BlockPos tread = trail.get(i);
            int rise = tread.getY() - feet.getY();
            if (rise < -3 || target != null && tread.getY() > target.getY()) break;
            if (rise < 4 || target != null && tread.getSquaredDistance(target) >= feet.getSquaredDistance(target)) continue;
            // Use short legs so a long, winding return never needs an unobserved shortcut.
            int leg = Math.max(end - 16, i);
            for (int j = i - 1; j >= Math.max(0, end - 16); --j) {
                BlockPos higher = trail.get(j);
                if (target != null && higher.getY() > target.getY()) break;
                if (higher.getY() > trail.get(leg).getY() && (target == null
                        || higher.getSquaredDistance(target) < trail.get(leg).getSquaredDistance(target))) leg = j;
            }
            BlockPos next = trail.get(leg);
            var goal = Pathfinder.Goal.near(next, 0);
            var plan = paths.search(sight, player, feet, goal, RETRACE);
            // A mining pocket can remove the bottom step. Use only a complete
            // repair to the same walked landing, never an inferred route upward.
            if (repair != null && !plan.complete()) {
                var repaired = paths.search(sight, player, feet, goal, repair);
                if (repaired.complete()) plan = repaired;
            }
            // Far treads may have aged out of sight memory. Walk a known prefix
            // and let the next look refresh it, never infer a missing stair.
            if (!plan.isEmpty() && (plan.complete() || trail.lastIndexOf(plan.bestNode()) >= 0
                    && plan.bestNode().getSquaredDistance(next) < feet.getSquaredDistance(next))) stairPlan = plan;
            else blockStairs(tick);
            break;
        }
        return stairPlan;
    }

    boolean retracing(Pathfinder.Plan plan) { return stairPlan != null && stairPlan == plan; }

    void blockStairs(int tick) {
        if (descent != null && stairPlan != null && descent.tip.equals(stairPlan.bestNode())) descent = null;
        stairPlan = null;
        retryStairsAt = tick + 140;
    }

    void bareHandedCut() { handCuts = Math.min(3, handCuts + 1); }

    int observe(BlockPos feet, boolean grounded, int tick, int activeTicks, boolean climbing) {
        if (!grounded) return credited;
        remember(feet);
        if (destination == null && !climbing) return credited;
        trackVicinity(feet, tick);
        if (feet.equals(lastFeet)) return credited;
        lastFeet = feet.toImmutable();
        int retraced = stairPlan != null ? Math.max(0, shortestTrail - trail.size()) : 0;
        shortestTrail = Math.min(shortestTrail, trail.size());
        if (startY == Integer.MIN_VALUE) {
            // A scout can fall into a cave well after leaving its starting position.
            startY = highestY = feet.getY();
            lastCreditAt = activeTicks;
            return credited;
        }
        int height = destination == null ? feet.getY() : Math.min(feet.getY(), destination.getY());
        int rise = Math.max(0, height - highestY);
        if (rise > 0) {
            highestY = height;
            lastRise = tick;
        }
        int advance = Math.max(0, distanceGain(feet) - closestGain);
        if (rise > 0 || advance > 0 || retraced > 0) {
            closestGain += advance;
            // Bare hands take about 150 ticks per stone. Pay for at
            // most three confirmed cuts, once, on a new high landing.
            int earned = Math.max(140 * rise, 15 * Math.max(advance, retraced));
            if (rise > 0) {
                earned = Math.max(earned, 150 * handCuts);
                handCuts = 0;
            }
            credited = Math.min(MAX_REFUND, credited + Math.min(earned, activeTicks - lastCreditAt));
            lastCreditAt = activeTicks;
        }
        return credited;
    }

    // A long journey has a stall budget, not a radius. Renew it only on a new high
    // water mark; a detour back to a previously reached position earns nothing.
    int journeyCredit(int netBlocks, int activeTicks) {
        int progress = destination == null ? netBlocks : closestGain;
        if (progress >= journeyBest + 8) {
            journeyBest = progress;
            journeyCredit = activeTicks;
        }
        return Math.max(credited, journeyCredit);
    }

    // At the grove the expedition stops measuring travel. A new log in
    // the pack is still progress. Reacquiring lost stock does not count.
    int timberCredit(int netBlocks, int logs, int activeTicks) {
        if (mostLogs >= 0 && logs > mostLogs) journeyCredit = activeTicks;
        mostLogs = Math.max(mostLogs, logs);
        return journeyCredit(netBlocks, activeTicks);
    }

    private void trackVicinity(BlockPos feet, int tick) {
        boolean fresh = vicinity == null || tick - lastTravel > (destination == null ? 80 : 600);
        lastTravel = tick;
        if (fresh) {
            clearTreads();
            lastRise = tick;
        }
        if (destination != null && feet.equals(lastTread)) return;
        int visited = destination == null ? -1 : treads.indexOf(feet);
        boolean revisit = visited >= 0;
        if (fresh || !revisit && feet.getSquaredDistance(vicinity) >= 9) {
            vicinity = feet.toImmutable();
            attempts = scanUntil = 0;
        }
        if (destination == null) return;
        if (revisit) {
            // Walking back down a flight just climbed is not a loop. A third
            // landing on the same treads, even across orders, is different.
            if (visited != treads.lastIndexOf(feet)) returns++;
        } else {
            // Compare against the actual landings, not the most recent order's
            // start. A new task ID or a cut through our own pillar buys nothing.
            double distance = feet.getSquaredDistance(destination);
            boolean closer = true, higher = feet.getY() <= destination.getY();
            for (BlockPos p : treads) {
                if (p.getSquaredDistance(destination) <= distance) closer = false;
                if (p.getY() >= feet.getY()) higher = false;
                if (!closer && !higher) break;
            }
            // Keep the actual flight: alternating between a high vantage and
            // a lower, closer tread cannot repeatedly set new records.
            if (closer || higher) {
                returns = inspectUntil = 0;
                triedRepair = false;
                frontier = treads.size();
                treadSince = tick;
            }
        }
        if (treads.size() == 64) {
            treads.subList(0, 16).clear();
            frontier = Math.max(0, frontier - 16);
        }
        treads.add(feet.toImmutable());
        lastTread = feet.toImmutable();
    }

    private void clearTreads() {
        treads.clear();
        lastTread = null;
        returns = frontier = inspectUntil = 0;
        triedRepair = false;
    }

    boolean looping() { return returns >= 6; }

    boolean inspectLanding(ProgressMonitor monitor, int tick) {
        if (!looping()) return false;
        if (inspectUntil == 0) {
            if (monitor != null) monitor.recordWaypointLoop(treads.subList(frontier, treads.size()), lastTread, tick - treadSince);
            inspectUntil = tick + 16;
        }
        return tick < inspectUntil;
    }

    boolean repairing(Pathfinder.Plan plan) { return repairPlan != null && repairPlan == plan; }

    Pathfinder.Plan repairRoute(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                                BlockPos feet, double range, int scaffolds) {
        if (looping() && triedRepair) return null;
        triedRepair = looping();
        // No more incomplete climbs or XZ-only goals. A distant detour must
        // at least land closer; near the waypoint require the real 3D radius.
        double distance = Math.sqrt(feet.getSquaredDistance(destination));
        double leg = range;
        if (distance > range + 12) {
            leg = distance - 5;
            for (int i = frontier; i < treads.size(); i++) {
                leg = Math.min(leg, Math.sqrt(treads.get(i).getSquaredDistance(destination)) - 2);
            }
            leg = Math.max(range, leg);
        }
        var plan = paths.search(sight, player, feet, Pathfinder.Goal.near(destination, leg),
            Pathfinder.Options.passage(Math.min(6, scaffolds)));
        repairPlan = plan.complete() && !plan.isEmpty() ? plan : null;
        return repairPlan;
    }

    void blockWaypoint(BlockPos feet, double range, int tick) {
        if (failures.size() == 8) failures.removeFirst();
        failures.addLast(new Failure(destination.toImmutable(), feet.toImmutable(), range, tick));
        clearTreads();
        attempts = 0;
    }

    boolean blocked(BlockPos feet, double range, int tick) {
        if (failures.isEmpty()) return false;
        while (!failures.isEmpty() && tick - failures.getFirst().tick() >= 600) failures.removeFirst();
        for (Failure failure : failures) {
            if (failure.target().equals(destination) && range <= failure.range()
                    && feet.getSquaredDistance(failure.feet()) <= 36) return true;
        }
        return false;
    }

    private int distanceGain(BlockPos feet) {
        return destination == null ? 0 : (int) (initialDistance - Math.sqrt(feet.getSquaredDistance(destination)));
    }

    boolean advanced(BlockPos feet) {
        if (destination != null && closestGain > 0 && distanceGain(feet) > 0) return true;
        if (destination != null && destination.getY() <= startY) return false;
        return highestY > startY && feet.getY() > startY;
    }

    boolean riseStalled(int tick) { return tick - lastRise >= 140; }

    boolean tryAnotherApproach(int tick) {
        if (attempts >= 4) return false;
        attempts++;
        scanUntil = tick + 14;
        return true;
    }

    boolean scanning(int tick) { return tick < scanUntil; }

    Pathfinder.Goal approach(BlockPos feet, BlockPos target, double range, boolean surface) {
        if (attempts % 2 == 1) {
            if (!surface && target.getY() - feet.getY() > range) {
                return Pathfinder.Goal.climbToY(Math.min(target.getY(), feet.getY() + 3));
            }
            // A higher tread can be the only viewpoint over a lower landing. Do not
            // mistake getting above it for arrival or continue chasing an attained XZ.
            if (surface && Math.hypot(target.getX() - feet.getX(), target.getZ() - feet.getZ()) > range) {
                return Pathfinder.Goal.nearXZ(target.getX(), target.getZ(), range);
            }
        }
        return Pathfinder.Goal.near(target, range);
    }

    int scanOffset() { return attempts == 2 ? 55 : attempts == 3 ? -55 : 0; }
}
