package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;
import java.util.function.IntFunction;
import java.util.function.Predicate;
import net.minecraft.item.Item;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** One effect clock across all safety owners. A change of intent, target,
 * keys, shield durability or controller cannot refresh the clock. */
final class SafetyProgress {
    enum Method { SCREEN, COVER, WITHDRAW, COUNTER }
    record Snapshot(boolean active, String method, int stalledTicks, String effect, int effectTick,
                    int revisions, boolean reconsider, boolean urgent) {}
    record Body(Vec3d pos, boolean grounded, float health, int food, int air, boolean submerged,
                boolean burning, boolean lava, boolean embedded) {}
    private record Strike(float before, int until) {}
    private record Placement(Item block, int before, int issued) {}
    private final Map<BlockPos, Placement> placements = new HashMap<>();
    private static final int REVIEW = 36;
    private static final int RETRY = 20;
    private static final Snapshot EMPTY = new Snapshot(false, "idle", 0, "none", -1, 0, false, false);
    private final Map<Integer, Strike> issued = new HashMap<>();
    private Snapshot latest = EMPTY;
    private int since = -1, lastActive = -1, effectTick = -1, revisions, revisionTick = -1;
    private String effect = "none";
    private Vec3d origin;
    private double bestGap;
    private float bestHealth;
    private int bestFood, bestAir;
    private boolean wasWet, wasBurning, inLava, embedded, screened;
    private int screenSince = -1;
    private Method alternative;
    private final Map<Integer, Vec3d> opponents = new HashMap<>();

    Snapshot snapshot() { return latest; }

    void reset() {
        issued.clear();
        placements.clear();
        latest = EMPTY;
        lastActive = -1;
        end();
    }

    private void end() {
        since = effectTick = revisionTick = screenSince = -1;
        effect = "none";
        screened = false;
        alternative = null;
        revisions = 0;
        opponents.clear();
    }

    void issued(int tick, int id, float health, int ticksToImpact) {
        if (id >= 0 && health > 0) issued.put(id, new Strike(health, tick + ticksToImpact + 12));
    }

    void placed(int tick, BlockPos at, Item block, int before) {
        placements.putIfAbsent(at.toImmutable(), new Placement(block, before, tick));
    }

    boolean pending(BlockPos at) { return placements.containsKey(at); }

    void settle(int tick, ToIntFunction<Item> count, Predicate<BlockPos> solid) {
        placements.entrySet().removeIf(entry -> {
            var placement = entry.getValue();
            if (tick - placement.issued() > 14) return true;
            if (tick <= placement.issued() || count.applyAsInt(placement.block()) >= placement.before()
                    || !solid.test(entry.getKey())) return false;
            confirm(tick, "cover_placed");
            return true;
        });
    }

    private void confirm(int tick, String what) {
        effect = what;
        effectTick = tick;
        alternative = null;
    }

    /** A recently struck target may die while control has already passed
     * to a different defense. Only a fresh health observation can settle it. */
    private void impacts(int tick, IntFunction<Float> observedHealth) {
        issued.entrySet().removeIf(entry -> {
            var hit = entry.getValue();
            if (tick > hit.until()) return true;
            var health = observedHealth.apply(entry.getKey());
            if (health == null || health >= hit.before() - .1f) return false;
            confirm(tick, "target_damaged");
            return true;
        });
    }

    void observe(int tick, Body body, List<ThreatInfo> threats, Predicate<ThreatInfo> behindWall,
                 IntFunction<Float> observedHealth) {
        if (since >= 0 && tick - lastActive > 16) end();
        impacts(tick, observedHealth);
        if (since < 0) return;
        if (inLava && !body.lava() || embedded && !body.embedded() || wasBurning && !body.burning()
                || wasWet && !body.submerged()) {
            confirm(tick, "left_hazard");
            inLava &= body.lava();
            embedded &= body.embedded();
            wasBurning &= body.burning();
            wasWet &= body.submerged();
        }
        if (body.health() > bestHealth + .4f || body.food() > bestFood || body.air() >= bestAir + 20) {
            confirm(tick, body.food() > bestFood ? "ate" : body.air() >= bestAir + 20 ? "air" : "healed");
            bestHealth = Math.max(bestHealth, body.health());
            bestFood = Math.max(bestFood, body.food());
            bestAir = Math.max(bestAir, body.air());
        }
        if (!body.grounded() || body.lava()) {
            screenSince = -1;
            return;
        }
        boolean protectedNow = true;
        int relevant = 0;
        double gap = Double.POSITIVE_INFINITY;
        for (var t : threats) {
            if (!t.firingLine() && t.dist() > 12 && !t.blastRisk()) continue;
            relevant++;
            if (!t.occluded() || !behindWall.test(t)) protectedNow = false;
            if (t.occluded()) continue;
            opponents.putIfAbsent(t.entityId(), new Vec3d(t.x(), t.y(), t.z()));
            gap = Math.min(gap, Math.hypot(body.pos().x - t.x(), body.pos().z - t.z()));
        }
        if (protectedNow && relevant > 0 && !screened) {
            if (screenSince < 0) screenSince = tick;
            if (tick - screenSince >= 4) {
                confirm(tick, "screened");
                screened = true;
            }
        } else screenSince = -1;
        if (Double.isFinite(gap)) {
            double fromStart = Double.POSITIVE_INFINITY;
            for (var p : opponents.values()) {
                fromStart = Math.min(fromStart, Math.hypot(body.pos().x - p.x, body.pos().z - p.z));
            }
            double distance = Math.min(gap, fromStart);
            if (!Double.isFinite(bestGap)) bestGap = distance;
            if (distance >= bestGap + 1.25 && body.pos().subtract(origin).horizontalLength() >= 1.25) {
                bestGap = distance;
                origin = body.pos();
                confirm(tick, "separated");
            }
        }
    }

    int stalledTicks(int tick) { return since < 0 ? 0 : tick - Math.max(since, effectTick); }
    boolean reviewing(int tick) { return stalledTicks(tick) >= REVIEW; }
    /** Keep a productive direction long enough to make a guarded step.
     * If unavailable, choose another checked option on this very tick.
     * A rejected option and a revision both leave the effect clock alone. */
    boolean reselect(int tick, Predicate<Method> execute) {
        if (!reviewing(tick)) return false;
        var old = alternative;
        if (old != null && tick - revisionTick < RETRY && execute.test(old)) return true;
        Method failed = old != null ? old : switch (latest.method()) {
            case "flee", "evade_trident", "retreat_eat" -> Method.WITHDRAW;
            case "fight", "rush", "shield_advance", "advance", "flank", "strike" -> Method.COUNTER;
            case "cover", "emergency_shelter" -> Method.COVER;
            case "screen" -> Method.SCREEN;
            default -> null;
        };
        for (var option : Method.values()) {
            if (option == failed || !execute.test(option)) continue;
            alternative = option;
            revisionTick = tick;
            revisions++;
            return true;
        }
        // Keep the original emergency handler when a different response
        // would be unsafe. Never manufacture movement to satisfy a timer.
        return false;
    }

    void finish(int tick, Body body, boolean active, String method, boolean urgent) {
        if (active) {
            if (since < 0) {
                since = tick;
                origin = body.pos();
                bestGap = Double.POSITIVE_INFINITY;
                bestHealth = body.health();
                bestFood = body.food();
                bestAir = body.air();
                wasWet = body.submerged();
                wasBurning = body.burning();
                inLava = body.lava();
                embedded = body.embedded();
            }
            lastActive = tick;
        }
        latest = new Snapshot(active, active ? method : "idle", active ? stalledTicks(tick) : 0,
            effect, effectTick, revisions, active && reviewing(tick), urgent);
    }
}
