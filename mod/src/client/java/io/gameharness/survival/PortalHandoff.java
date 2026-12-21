package io.gameharness.survival;

/** A physical job keeps its ID through completion of the frame and ignition.
 * A replacement must have seen the latest of those irreversible transitions. */
final class PortalHandoff {
    private int changedAt = -1;
    private int ignitionAt = -1;
    private boolean complete, lit;

    void clear() {
        complete = lit = false;
        changedAt = ignitionAt = -1;
    }

    void observe(int tick, int intact, boolean ignited) {
        if (intact == 10 && (!complete || ignited && !lit)) changedAt = tick;
        complete = intact == 10;
        lit = complete && ignited;
        if (lit || !complete) ignitionAt = -1;
    }

    void attemptedIgnition(int tick) { ignitionAt = tick; }

    boolean waitingForIgnition(int tick) {
        return ignitionAt >= 0 && tick - ignitionAt < 5;
    }

    boolean requiresFreshDecision(int basis, int tick, int intact, boolean finalPaymentSent) {
        // Between sending the last placement and reading its receipt, the
        // previously published count can still be nine. Never treat it as ten.
        return intact == 9 && finalPaymentSent || intact == 10 && (changedAt > basis || waitingForIgnition(tick));
    }
}
