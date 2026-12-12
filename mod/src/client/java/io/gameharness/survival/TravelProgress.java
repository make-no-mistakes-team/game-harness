package io.gameharness.survival;

import net.minecraft.util.math.BlockPos;

/** Refund bounded work already spent gaining ground, never time spent waiting for a route. */
final class TravelProgress {
    private static final int MAX_REFUND = 7200;
    private BlockPos destination, vicinity, lastFeet;
    private double initialDistance;
    private int startY, highestY, closestGain, credited, lastCreditAt;
    private int lastTravel, lastRise, attempts, scanUntil;

    void reset() {
        vicinity = null;
        attempts = scanUntil = 0;
    }

    void begin(BlockPos feet, BlockPos waypoint, int tick) {
        destination = waypoint;
        startY = highestY = waypoint == null ? Integer.MIN_VALUE : feet.getY();
        initialDistance = waypoint == null ? 0 : Math.sqrt(feet.getSquaredDistance(waypoint));
        lastFeet = null;
        closestGain = credited = lastCreditAt = scanUntil = 0;
        // Retry limits belong to this patch of terrain, not to the current model order.
        if (waypoint != null) trackVicinity(feet, tick);
    }

    int observe(BlockPos feet, boolean grounded, int tick, int activeTicks, boolean climbing) {
        if (destination == null && !climbing) return credited;
        if (!grounded) return credited;
        trackVicinity(feet, tick);
        if (feet.equals(lastFeet)) return credited;
        lastFeet = feet.toImmutable();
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
        if (rise > 0 || advance > 0) {
            closestGain += advance;
            // A carved stair can need three cuts. A normal tread costs much less.
            int earned = Math.max(140 * rise, 15 * advance);
            credited = Math.min(MAX_REFUND, credited + Math.min(earned, activeTicks - lastCreditAt));
            lastCreditAt = activeTicks;
        }
        return credited;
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
        if (destination != null) return closestGain > 0 && distanceGain(feet) > 0;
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
