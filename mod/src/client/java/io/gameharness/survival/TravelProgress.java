package io.gameharness.survival;

import java.util.ArrayList;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;

/** Refund bounded work already spent gaining ground, never time spent waiting for a route. */
final class TravelProgress {
    private static final int MAX_REFUND = 7200;
    // Observed travel with all edits disabled: a flooded or missing tread needs a different route.
    private static final Pathfinder.Options RETRACE = new Pathfinder.Options(false, true, false, false, false, true, 2, 0);
    private BlockPos destination, vicinity, lastFeet;
    private double initialDistance;
    private int startY, highestY, closestGain, credited, lastCreditAt;
    private int lastTravel, lastRise, attempts, scanUntil;
    private int journeyBest, journeyCredit;
    private final ArrayList<BlockPos> trail = new ArrayList<>();
    private int shortestTrail, retryStairsAt;
    private Pathfinder.Plan stairPlan;

    void reset() {
        vicinity = null;
        attempts = scanUntil = 0;
        trail.clear();
        stairPlan = null;
        retryStairsAt = 0;
    }

    void begin(BlockPos feet, BlockPos waypoint, int tick) {
        destination = waypoint;
        stairPlan = null;
        shortestTrail = trail.size();
        startY = highestY = waypoint == null ? Integer.MIN_VALUE : feet.getY();
        initialDistance = waypoint == null ? 0 : Math.sqrt(feet.getSquaredDistance(waypoint));
        lastFeet = null;
        journeyBest = journeyCredit = 0;
        closestGain = credited = lastCreditAt = scanUntil = 0;
        // Retry limits belong to this patch of terrain, not to the current model order.
        if (waypoint != null) trackVicinity(feet, tick);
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
                shortestTrail = 0;
            } else {
                int visited = trail.lastIndexOf(feet);
                if (visited >= 0) {
                    while (trail.size() > visited + 1) trail.removeLast();
                    return;
                }
                if (size >= 512) {
                    trail.subList(0, 128).clear();
                    shortestTrail = Math.max(0, shortestTrail - 128);
                }
            }
        }
        trail.add(feet.toImmutable());
    }

    Pathfinder.Plan stairRoute(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                               BlockPos feet, BlockPos target, int tick) {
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
            var plan = paths.search(sight, player, feet, Pathfinder.Goal.near(next, 0), RETRACE);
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
        stairPlan = null;
        retryStairsAt = tick + 140;
    }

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
            // A carved stair can need three cuts. A normal tread costs much less.
            int earned = Math.max(140 * rise, 15 * Math.max(advance, retraced));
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

    private void trackVicinity(BlockPos feet, int tick) {
        boolean fresh = vicinity == null || tick - lastTravel > 80;
        if (fresh || feet.getSquaredDistance(vicinity) >= 9) {
            vicinity = feet.toImmutable();
            attempts = scanUntil = 0;
            if (fresh) lastRise = tick;
        }
        lastTravel = tick;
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
