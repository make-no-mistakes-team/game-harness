package io.gameharness.survival;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

/** A family is a reason to give way. Only a direct hit identifies an opponent. */
final class PolarBearSafety {
    private final Map<Integer, Integer> hits = new HashMap<>();
    private final Map<Integer, Sighting> seen = new HashMap<>();
    private record Sighting(int tick, Box body, boolean cub) {}
    private List<Family> families = List.of();
    private Vec3d warning;

    void reset() {
        hits.clear();
        seen.clear();
        families = List.of();
        warning = null;
    }

    void beginTick(int tick) {
        hits.values().removeIf(t -> tick - t > 40);
        seen.values().removeIf(s -> tick - s.tick() > 60);
        warning = null;
    }

    // Remember only the identity supplied by a fresh melee damage event.
    // The usual entity sight checks still control location and targeting.
    void hit(int tick, String cause, int attacker, int direct) {
        if (attacker == direct && ("mob_attack".equals(cause) || "mob_attack_no_aggro".equals(cause))) {
            hits.put(attacker, tick);
        }
    }

    boolean attacker(int tick, int id, boolean cub, boolean threatening, double distanceSq) {
        Integer struck = hits.get(id);
        // The warning pose drops on contact. Bridge that gap, but never
        // pursue a bear which has withdrawn or stopped attacking.
        return !cub && struck != null && tick - struck <= (threatening ? 40 : 10)
            && distanceSq <= (threatening ? 49 : 16);
    }

    void observe(int tick, int id, Box body, boolean cub, boolean threatening, Vec3d player) {
        seen.put(id, new Sighting(tick, body, cub));
        Vec3d center = body.getCenter();
        // Only a sighting can end the encounter early. The pre-sight
        // attacker check is also called for entities behind a wall.
        if (!attacker(tick, id, cub, threatening, player.squaredDistanceTo(center.x, body.minY, center.z))) {
            hits.remove(id);
        }
        if (cub || !threatening) return;
        double distance = player.squaredDistanceTo(center);
        if (distance <= 25 && (warning == null || distance < player.squaredDistanceTo(warning))) warning = center;
    }

    Vec3d warning() { return warning; }

    // An adult bear has 30 health. Don't trade punches on open ground.
    static CombatPlanner.TacticalAction defend(CombatPlanner.CombatContext ctx, CombatPlanner.TacticalAction action) {
        return action == CombatPlanner.TacticalAction.FIGHT && ctx.weaponScore() < 6.5
            && !ctx.trapped() && !ctx.incomingArrow() && ctx.stance() != CombatPlanner.CombatStance.AGGRESSIVE
            ? CombatPlanner.TacticalAction.FLEE : action;
    }

    /** Vanilla protects cubs in the adult's expanded box and can acquire
     * players within half its 20-block follow range. Price only witnessed pairs. */
    void finishScan() {
        if (seen.size() < 2) {
            families = List.of();
            return;
        }
        var pairs = new ArrayList<Family>();
        for (var adult : seen.values()) {
            if (adult.cub()) continue;
            var near = adult.body().expand(8, 4, 8);
            for (var cub : seen.values()) {
                if (cub.cub() && near.intersects(cub.body())) {
                    pairs.add(new Family(adult.body().getCenter(), cub.body().getCenter()));
                }
            }
        }
        families = List.copyOf(pairs);
    }

    record Family(Vec3d adult, Vec3d cub) {}

    List<Family> families() { return families; }

    static double cost(List<Family> families, BlockPos to) {
        if (families.isEmpty()) return 0;
        double penalty = 0;
        for (var pair : families) {
            double nearAdult = 11 - Math.sqrt(pair.adult().squaredDistanceTo(to.getX() + .5, to.getY() + .5, to.getZ() + .5));
            double nearCub = 5 - Math.sqrt(pair.cub().squaredDistanceTo(to.getX() + .5, to.getY() + .5, to.getZ() + .5));
            penalty = Math.max(penalty, Math.max(nearAdult, nearCub) * 6);
        }
        return penalty;
    }
}
