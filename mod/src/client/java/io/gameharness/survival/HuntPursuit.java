package io.gameharness.survival;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.util.math.Vec3d;

/** A brief sighting gap is not a reason to switch quarry. Never retain a live, hidden entity. */
final class HuntPursuit {
    private final Map<Integer, Integer> retryAfter = new HashMap<>();
    private int id = -1;
    private Vec3d lastSeen;
    private int sightTick;
    private int deadline;

    Vec3d lastSeen() { return lastSeen; }
    boolean tracking() { return id != -1; }
    boolean committed(int tick) { return tracking() && tick <= deadline && tick - sightTick <= 18; }
    boolean accepts(int candidate, int tick) {
        return tracking() ? candidate == id : tick >= retryAfter.getOrDefault(candidate, 0);
    }

    void sight(int candidate, Vec3d pos, int tick, boolean opportunistic) {
        if (id != candidate) {
            id = candidate;
            deadline = tick + (opportunistic ? 120 : 180);
        }
        lastSeen = pos;
        sightTick = tick;
    }

    void release() {
        id = -1;
        lastSeen = null;
    }

    void retire(int tick) {
        if (tracking()) {
            retryAfter.values().removeIf(until -> until <= tick);
            retryAfter.put(id, tick + 160);
            release();
        }
    }

    static boolean needsFood(int ready, int raw, int hunger, float health, boolean preparing) {
        if (raw > 0 && (preparing || raw >= 3 && FoodRecovery.needed(health, hunger))) return false;
        return ready + raw < (hunger < 17 ? 8 : 6);
    }

    static double score(double distance, double verticalGap, boolean substantial) {
        return distance + Math.abs(verticalGap) * 1.7 - (substantial ? 2 : 0);
    }
}
