package io.gameharness.survival;

import java.util.HashMap;
import java.util.Map;

/** A shield impact, airborne bob, or change of target is not progress toward a hit. */
final class CombatPursuit {
    private static final class Contact {
        double bestRange = Double.POSITIVE_INFINITY;
        double lastGroundRange = Double.POSITIVE_INFINITY;
        float health = Float.NaN;
        int lastProgress;
        int lastSeen;
        int retiredUntil;
    }

    private final Map<Integer, Contact> contacts = new HashMap<>();

    void reset() { contacts.clear(); }

    void expire(int tick) {
        if ((tick & 63) == 0) contacts.values().removeIf(c -> tick - c.lastSeen > 300);
    }

    void observe(int id, int tick, double range, float health, boolean grounded) {
        Contact c = contacts.computeIfAbsent(id, key -> new Contact());
        boolean fresh = Float.isNaN(c.health) || tick - c.lastSeen > 90;
        if (grounded || fresh) c.lastGroundRange = range;
        if (fresh || health < c.health - 0.1f) {
            c.lastProgress = tick;
            c.bestRange = range;
        } else if (grounded && range < c.bestRange - 0.55) {
            c.bestRange = range;
            c.lastProgress = tick;
        }
        c.lastSeen = tick;
        c.health = health;
    }

    boolean flank(int id, int tick) {
        Contact c = contacts.get(id);
        return c != null && tick - c.lastProgress >= 15;
    }

    boolean stalled(int id, int tick, boolean guarded) {
        Contact c = contacts.get(id);
        return c != null && tick - c.lastProgress >= (guarded ? 60 : 38);
    }

    void retire(int id, int tick) {
        Contact c = contacts.computeIfAbsent(id, key -> new Contact());
        c.lastSeen = tick;
        // After retreating, renewed closure is relative to the separation we
        // achieved, not the closest encounter earlier in the fight.
        c.bestRange = c.lastGroundRange;
        c.retiredUntil = tick + 240;
    }

    boolean disengaged(int id, int tick) {
        Contact c = contacts.get(id);
        return c != null && tick < c.retiredUntil;
    }

    /** Giving up a melee chase never makes a newly observed ranged weapon harmless. */
    boolean disengaged(CombatPlanner.ThreatInfo threat, int tick) {
        if (!threat.kind().isRanged()) return disengaged(threat.entityId(), tick);
        Contact c = contacts.get(threat.entityId());
        if (c != null) c.retiredUntil = 0;
        return false;
    }

    boolean ignore(int id, int tick, double range, boolean attacked) {
        Contact c = contacts.get(id);
        if (c == null || c.retiredUntil == 0) return false;
        if (tick >= c.retiredUntil || attacked || range < c.bestRange - 0.55) {
            // Re-engagement can immediately be vetoed again by a blocked route.
            c.retiredUntil = 0;
            c.lastProgress = c.lastSeen = tick;
            c.bestRange = c.lastGroundRange = range;
            return false;
        }
        return true;
    }
}
