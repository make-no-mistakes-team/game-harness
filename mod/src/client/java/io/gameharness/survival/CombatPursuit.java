package io.gameharness.survival;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.util.math.Vec3d;

/** A shield impact, airborne bob, or change of target is not progress toward a hit. */
final class CombatPursuit {
    private static final class Contact {
        double bestRange = Double.POSITIVE_INFINITY;
        double lastGroundRange = Double.POSITIVE_INFINITY;
        float health = Float.NaN;
        int lastProgress;
        int lastSeen;
        int retiredUntil;
        int counterAfter;
        int attackProgress;
        double attackRange = Double.POSITIVE_INFINITY;
        float attackHealth = Float.NaN;
    }

    private final Map<Integer, Contact> contacts = new HashMap<>();

    private int focusId;
    private int focusUntil;
    private int aloneSince = -1;
    private int packProgress = -1;
    private int packTick = -1;
    private int fireSeen = -100;
    private int pinnedSince = -1;
    private double anchorX, anchorZ;
    private int lastFlight = -100;
    private int shooterId;
    final BlazeVolley blaze = new BlazeVolley();
    final CombatCourse approach = new CombatCourse();

    void reset() {
        contacts.clear();
        blaze.reset();
        approach.reset();
        focusUntil = 0;
        aloneSince = packProgress = packTick = -1;
        fireSeen = lastFlight = -100;
        pinnedSince = -1;
    }

    /** A static guard may never have started steering. Measure separation independently
     * of the escape keys, incoming arrows, changes of target and shield durability. */
    void watchFire(int tick, Vec3d pos, List<CombatPlanner.ThreatInfo> threats, Vec3d flight) {
        watchFire(tick, pos, threats, flight, null);
    }

    void watchFire(int tick, Vec3d pos, List<CombatPlanner.ThreatInfo> threats, Vec3d flight, Vec3d fireball) {
        watchFire(tick, pos, threats, flight, fireball, null);
    }

    void watchFire(int tick, Vec3d pos, List<CombatPlanner.ThreatInfo> threats, Vec3d flight, Vec3d fireball,
                   CombatPlanner.ThreatInfo crossing) {
        var shooter = CombatPlanner.firingThreat(threats);
        blaze.watch(tick, threats.isEmpty() ? crossing : threats.size() == 1 ? shooter : null, fireball);
        if (shooter == null && flight == null) {
            if (tick - fireSeen > 16) pinnedSince = -1;
        } else {
            if (pinnedSince < 0 || tick - fireSeen > 16 || Math.hypot(pos.x - anchorX, pos.z - anchorZ) >= 2.5) {
                pinnedSince = tick;
                anchorX = pos.x;
                anchorZ = pos.z;
            }
            fireSeen = tick;
        }
        // The attacking pose can last an entire encounter. Only a witnessed flight
        // along a lone shooter's bearing buys a reload window. Never inspect its owner.
        if (shooter == null || shooter.occluded() || threats.size() != 1 || shooter.tridentRisk()
                || shooter.kind() == CombatPlanner.ThreatKind.BLAZE || blaze.bearing(tick) != null) {
            lastFlight = -100;
        } else if (flight != null) {
            double ax = flight.x - pos.x, az = flight.z - pos.z;
            double sx = shooter.x() - pos.x, sz = shooter.z() - pos.z;
            double dot = ax * sx + az * sz;
            lastFlight = dot > .9 * Math.hypot(ax, az) * Math.hypot(sx, sz) ? tick : -100;
            shooterId = shooter.entityId();
        } else if (shooterId != shooter.entityId()) {
            lastFlight = -100;
        }
    }

    boolean pinned(int tick) {
        return pinnedSince >= 0 && tick - pinnedSince >= 32 && tick - fireSeen <= 16;
    }

    boolean opening(int tick) { return opening(tick, 0); }

    boolean opening(int tick, int needed) {
        int elapsed = tick - lastFlight;
        return blaze.canCommit(tick, needed) || elapsed >= 3 && elapsed + needed <= 30;
    }

    /** Give an explicit attack time to line up and fire. Reissuing the same
     * order or raising a bow isn't evidence that the target is taking damage. */
    boolean attackWindow(int tick, CombatPlanner.ThreatInfo target, float health, boolean ranged) {
        Contact c = contacts.computeIfAbsent(target.entityId(), key -> new Contact());
        if (Float.isNaN(c.attackHealth) || tick - c.lastSeen > 90 || health < c.attackHealth - .1f
                || !ranged && target.dist() < c.attackRange - .75) {
            c.attackProgress = tick;
            c.attackRange = target.dist();
        }
        c.lastSeen = tick;
        c.attackHealth = health;
        return tick - c.attackProgress < (ranged ? 70 : 36);
    }

    /** Keep a viable target through small range changes. Never defer a fuse,
     * a newly reachable attacker, or a substantially higher-priority threat. */
    CombatPlanner.ThreatInfo focus(List<CombatPlanner.ThreatInfo> threats, int tick) {
        var best = CombatPlanner.pickPrimaryThreat(threats);
        if (best == null || threats.size() != 1 || best.occluded()) {
            aloneSince = -1;
        } else if (aloneSince < 0 || tick >= focusUntil || focusId != best.entityId()) {
            aloneSince = tick;
        }
        if (best == null) return null;
        if (tick < focusUntil && !best.blastRisk() && !best.occluded() && focusId != best.entityId()) {
            for (var t : threats) {
                if (t.entityId() == focusId && !t.occluded() && t.kind() == best.kind()
                        && (best.dist() > 3.1 || t.dist() <= 3.1)
                        && CombatPlanner.scoreThreat(t) + 10 >= CombatPlanner.scoreThreat(best)) {
                    best = t;
                    break;
                }
            }
        }
        focusId = best.entityId();
        focusUntil = tick + 8;
        return best;
    }

    void failedApproach(int id, int tick) {
        contacts.computeIfAbsent(id, key -> new Contact()).counterAfter = tick + 80;
    }

    boolean canCounter(int id, int tick) {
        Contact c = contacts.get(id);
        return c == null || tick >= c.counterAfter;
    }

    boolean isolated(int tick) { return aloneSince >= 0 && tick - aloneSince >= 12; }

    /** Switching to a fresh member of a pack is not evidence that kiting works. */
    boolean packStalled(int tick) {
        if (packProgress < 0 || tick - packTick > 20) packProgress = tick;
        packTick = tick;
        return tick - packProgress >= 80;
    }

    void expire(int tick) {
        if ((tick & 63) == 0) contacts.values().removeIf(c -> tick - c.lastSeen > 300);
    }

    void observe(int id, int tick, double range, float health, boolean grounded) {
        Contact c = contacts.computeIfAbsent(id, key -> new Contact());
        // Time spent escaping is not a failed attack on the next approach.
        boolean retry = c.counterAfter > 0 && tick >= c.counterAfter;
        if (retry) c.counterAfter = 0;
        boolean fresh = retry || Float.isNaN(c.health) || tick - c.lastSeen > 90;
        if (grounded || fresh) c.lastGroundRange = range;
        if (!fresh && health < c.health - 0.1f) packProgress = tick;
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
