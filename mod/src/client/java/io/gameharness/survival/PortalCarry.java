package io.gameharness.survival;

import net.minecraft.util.math.BlockPos;

/** Budget one bucket trip. A failed ray is still a fetch. Only a settled
 * inventory exchange starts a return, and aiming starts on arrival. */
final class PortalCarry {
    private enum Phase { AT_SITE, FETCH, RETURN }

    private Phase phase = Phase.AT_SITE;
    private double closest;
    private int since;

    void reset() {
        phase = Phase.AT_SITE;
        closest = Double.POSITIVE_INFINITY;
        since = 0;
    }

    void fetch() { phase = Phase.FETCH; }
    boolean fetching() { return phase == Phase.FETCH; }
    boolean returning() { return phase == Phase.RETURN; }

    void filled(int tick) {
        phase = Phase.RETURN;
        closest = Double.POSITIVE_INFINITY;
        since = tick;
    }

    boolean lost(int tick, BlockPos feet, BlockPos destination, boolean grounded) {
        if (grounded && feet.getSquaredDistance(destination) < closest) {
            closest = feet.getSquaredDistance(destination);
            since = tick;
        }
        return tick - since >= 100;
    }

    void arrived(int tick) {
        if (phase != Phase.RETURN) return;
        phase = Phase.AT_SITE;
        since = tick;
    }

    int atFace(int tick) { return tick - since; }
}
