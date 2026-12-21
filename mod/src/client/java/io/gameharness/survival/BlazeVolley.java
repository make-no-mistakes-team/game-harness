package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;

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
