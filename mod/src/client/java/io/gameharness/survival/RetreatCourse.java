package io.gameharness.survival;

import net.minecraft.util.math.Vec3d;

/** An escape survives a lost sight line, not a lost floor. Only live contact renews the lease. */
final class RetreatCourse {
    private int until = -1;
    private double dx, dz;
    private int checkpoint = -1;
    private double startX, startZ;
    private double blockedX, blockedZ;
    private int failures;
    private int lostFloorTicks;
    private double originX, originZ;
    private boolean displaced;
    private int handoffUntil = -1;

    void release(int tick) {
        if (checkpoint < 0) return;
        handoffUntil = displaced ? tick + 100 : -1;
        checkpoint = until = -1;
        displaced = false;
        failures = lostFloorTicks = 0;
        blockedX = blockedZ = 0;
    }

    Vec3d consumeHeading(int tick) {
        if (tick > handoffUntil) return null;
        handoffUntil = -1;
        return new Vec3d(dx, 0, dz);
    }

    boolean displaced() { return displaced; }

    /** A runner needs actual separation and sustained quiet before slowing for food. */
    boolean canRecover(int tick) {
        return displaced && tick >= until - 45;
    }

    boolean handingOff(int tick) { return tick <= handoffUntil; }

    void reset() {
        handoffUntil = -1;
        displaced = false;
        until = checkpoint = -1;
        lostFloorTicks = 0;
        dx = dz = blockedX = blockedZ = 0;
        failures = 0;
    }

    boolean active(int tick, double nearest) {
        return SurvivalReflexes.shouldHoldFleeHysteresis(tick, until, nearest);
    }

    double dirX() { return dx; }
    double dirZ() { return dz; }

    boolean blocked(double x, double z) {
        return failures >= 2 || x * blockedX + z * blockedZ > 0.72;
    }

    boolean inspectFloor() {
        return checkpoint >= 0 && failures < 2 && ++lostFloorTicks <= 6;
    }

    /** Deliberate item use isn't a failed movement attempt or new hostile contact. */
    void pause(int tick) {
        if (checkpoint >= 0) checkpoint = tick;
    }

    void follow(CombatPlanner.EscapeAssessment route, int tick, double x, double z, boolean contact) {
        if (checkpoint < 0) {
            originX = x;
            originZ = z;
            handoffUntil = -1;
        }
        if (!displaced && Math.hypot(x - originX, z - originZ) >= 5) displaced = true;
        lostFloorTicks = 0;
        if (contact || until < 0) until = tick + 90;
        dx = route.dirX();
        dz = route.dirZ();
        // Measure net travel, not key presses or per-tick motion. A metre of back-and-forth
        // at a corner must not keep resetting the watchdog.
        if (checkpoint < 0 || Math.hypot(x - startX, z - startZ) >= 1.65) {
            checkpoint = tick;
            startX = x;
            startZ = z;
            failures = 0;
            blockedX = blockedZ = 0;
        } else if (tick - checkpoint >= 12) {
            checkpoint = tick;
            blockedX = dx;
            blockedZ = dz;
            failures++;
        }
    }
}
