package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;

import java.util.List;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.SwordItem;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;

/** Time a counter from the visible flame pose, never the mob's private attack timer. */
final class BlazeVolley {
    static final int RANGE = 28; // ordinary local quarry range
    private int seen = -1, id, guardAt, holdUntil = -1;
    private boolean lit;
    private Vec3d bearing;
    private int lastBall = -100;
    private int litSince;

    void reset() {
        seen = holdUntil = -1;
        lastBall = -100;
        bearing = null;
    }

    void watch(int tick, ThreatInfo lone, Vec3d flight) {
        if (flight != null) {
            bearing = flight;
            lastBall = tick;
        }
        if (lone == null || lone.occluded() || lone.kind() != ThreatKind.BLAZE) {
            seen = -1;
            return;
        }
        boolean continuous = seen >= 0 && tick == seen + 1 && lone.entityId() == id;
        if (!continuous) {
            // A Blaze already lit when first seen might fire on the very next tick.
            guardAt = tick;
        } else if (lone.rangedDrawing() && !lit) {
            // 60 ticks to the first shot. Leave time to turn and warm the shield.
            guardAt = tick + 50;
        } else if (!lone.rangedDrawing() && lit) {
            // The pose ends six ticks after launch. A distant shot can still be airborne.
            holdUntil = tick + (int) Math.ceil(lone.dist());
        }
        if (!continuous || !lit) litSince = tick;
        seen = tick;
        id = lone.entityId();
        lit = lone.rangedDrawing();
    }

    /** Three shots, six ticks apart. Keep even a blind bearing through the last one. */
    Vec3d bearing(int tick) { return tick - lastBall <= 15 ? bearing : null; }

    boolean canCommit(int tick, int ticksNeeded) {
        return seen == tick && bearing(tick) == null && tick >= holdUntil
            && (!lit || tick + ticksNeeded < guardAt);
    }

    /** A distant shooter need not drive an expedition back up its own
     * trail. Keep the cool pose in sight too, so we can use the beginning
     * of a witnessed charge. A pack or a closer threat ends that option. */
    static ThreatInfo crossing(List<ThreatInfo> hazards) {
        ThreatInfo lone = null;
        for (var t : hazards) {
            if (t.blastRisk() || t.tridentRisk() || t.dist() <= 12) return null;
            if (!t.firingLine()) continue;
            if (lone != null || t.occluded() || t.kind() != ThreatKind.BLAZE || t.dist() <= 16) return null;
            lone = t;
        }
        return lone;
    }

    boolean guardingCrossing(int tick, ThreatInfo shooter, boolean incoming) {
        return seen == tick && id == shooter.entityId() && (incoming || bearing(tick) != null
            || tick < holdUntil || lit && tick - litSince < 90 && !canCommit(tick, 12));
    }

    /** A shooter can leave active contacts before its projectile arrives.
     * A healthy player can finish blocking that flight in place without
     * starting a new escape course. A second lane still requires defense. */
    boolean finishGuard(int tick, List<ThreatInfo> hazards, CombatStance stance, float health,
                        boolean retreating, boolean ready) {
        if (bearing(tick) == null || !ready || retreating || health < 16
                || stance == CombatStance.FLEE || stance == CombatStance.SHELTER) return false;
        int lanes = 0;
        for (var t : hazards) {
            if (t.blastRisk() || t.tridentRisk() || t.dist() <= 10) return false;
            if (t.firingLine() && (t.kind() != ThreatKind.BLAZE || ++lanes > 1)) return false;
        }
        return true;
    }

    boolean canDraw(int tick, ThreatInfo target, int drawn, boolean forLoot) {
        // A distant kill is of little use to a material hunt. Keep some margin
        // for arrow knockback inside the ordinary 18-block drop sight radius.
        return target.kind() == ThreatKind.BLAZE && target.entityId() == id && !target.occluded()
            && (!forLoot || target.dist() <= 16) && canCommit(tick, Math.max(0, 20 - drawn));
    }

    static boolean sweepRisk(Box target, Box other, double squaredDistance) {
        return squaredDistance < 9 && target.expand(1, .25, 1).intersects(other);
    }

    /** A sword can hit a bystander even with the crosshair exactly on the Blaze. */
    static int singleTargetSlot(Inventory inventory) {
        int best = -1;
        double score = 1;
        for (int i = 0; i < 9; i++) {
            var stack = inventory.getStack(i);
            if (stack.getItem() instanceof SwordItem) continue;
            double value = Motor.weaponScore(stack);
            if (value > score) {
                best = i;
                score = value;
            }
        }
        return best;
    }

    boolean guardStrike(int tick, ThreatInfo target) {
        // Inside two blocks the Blaze can switch to melee without extinguishing.
        return bearing(tick) != null || tick < holdUntil
            || target.dist() >= 2 && target.rangedDrawing() && !canCommit(tick, 0);
    }

    static boolean hunting(TaskRunner.Task order) {
        return order != null && order.kind() == TaskRunner.TaskKind.HUNT_ENTITY
            && "blaze".equals(FoodRecovery.target(order));
    }
}
