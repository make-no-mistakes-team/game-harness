package io.gameharness.survival;

import java.util.Map;
import net.minecraft.util.math.BlockPos;

/** Budget one bucket trip. A failed ray is still a fetch. Only a settled
 * inventory exchange starts a return, and aiming starts on arrival. */
final class PortalCarry {
    private enum Phase { AT_SITE, FETCH, RETURN }

    private Phase phase = Phase.AT_SITE;
    private double closest;
    private int since;
    private Map<BlockPos, PortalWorksite.Walk> wayBack = Map.of();
    private int stepsLeft;
    private int legStart;

    void reset() {
        phase = Phase.AT_SITE;
        closest = Double.POSITIVE_INFINITY;
        wayBack = Map.of();
        stepsLeft = Integer.MAX_VALUE;
        since = legStart = 0;
    }

    void fetch() { phase = Phase.FETCH; }
    boolean fetching() { return phase == Phase.FETCH; }
    boolean returning() { return phase == Phase.RETURN; }

    void filled(int tick) { filled(tick, Map.of()); }

    void filled(int tick, Map<BlockPos, PortalWorksite.Walk> walks) {
        phase = Phase.RETURN;
        closest = Double.POSITIVE_INFINITY;
        since = legStart = tick;
        wayBack = walks;
        stepsLeft = Integer.MAX_VALUE;
    }

    boolean lost(int tick, BlockPos feet, BlockPos destination, boolean grounded) {
        // A path around a pool can lead away from the work before coming
        // back. Use a single witnessed route map across replans and allow
        // each improvement just once. It never authorizes a step.
        var walk = wayBack.get(feet);
        double gap = feet.getSquaredDistance(destination);
        if (grounded && (gap < closest || walk != null && walk.distance() < stepsLeft)) {
            closest = Math.min(closest, gap);
            if (walk != null) stepsLeft = Math.min(stepsLeft, walk.distance());
            since = tick;
        }
        return tick - since >= 100;
    }

    void arrived(int tick) {
        if (phase != Phase.RETURN) return;
        phase = Phase.AT_SITE;
        wayBack = Map.of();
        since = legStart = tick;
    }

    boolean expired(int tick) { return tick - legStart > 420; }

    int atFace(int tick) { return tick - since; }
}
