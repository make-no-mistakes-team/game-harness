package io.gameharness.survival;

/** A detour or standing still is weak evidence. Look for sustained divergence from a landmark. */
final class CoPilotProgress {
    private String landmark = "";
    private double best;
    private int divergingSince = -1;

    void reset() { landmark = ""; divergingSince = -1; }

    boolean abandoned(String id, double distance, int tick, boolean moving) {
        if (!id.equals(landmark) || distance < best) {
            landmark = id;
            best = distance;
        }
        if (!moving || distance < best + 3) {
            divergingSince = -1;
            return false;
        }
        if (divergingSince < 0) divergingSince = tick;
        return tick - divergingSince >= 24;
    }
}
