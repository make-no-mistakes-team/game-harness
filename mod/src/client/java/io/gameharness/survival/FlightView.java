package io.gameharness.survival;

import net.minecraft.util.math.MathHelper;

/**
 * Read the direction of a throw, then look ahead to where the player
 * will walk. Only the compass sector and phase cross into the camera.
 * Screen coordinates of the flying entity and the drop stay out of it.
 */
final class FlightView {
    record Look(float yaw, float pitch) {}
    private final int release;
    private int nextRead;
    private boolean located, scanned, lowered;
    private float course;

    FlightView(int tick) { release = tick; }

    // A broad direction, independent of the current player's motion
    // around or under the projectile. No feedback loop on angular error.
    static int sector(EyeFlight.Bearing bearing) {
        return Math.floorMod((int) Math.round((bearing.degrees() - 90) / 15.), 24);
    }

    boolean moving(int tick) { return tick - release >= 26 && located; }

    Look glance(int tick, float yaw, float pitch, int sector, boolean down, boolean falling) {
        int age = tick - release;
        if (age < 7 || lowered) return null;
        if (falling || down || age >= 81) {
            lowered = true;
            // Keep the landing and the road in view rather than staring
            // straight down as an item moves under the player's feet.
            boolean aligned = located && Math.abs(MathHelper.wrapDegrees(course - yaw)) <= 24;
            return new Look(aligned ? course : yaw, down ? 23 : 12);
        }
        if (!located) {
            if (sector < 0) return null;
            located = true;
            nextRead = Math.max(release + 32, tick + 12);
            float offset = MathHelper.wrapDegrees(15 * sector - yaw);
            // Do not turn if already facing the corridor of flight. For a
            // wide turn leave part of the angular distance for a later look.
            course = Math.abs(offset) <= 12 ? yaw : yaw + offset - Math.copySign(Math.min(14, Math.abs(offset) * .17f), offset);
            if (course == yaw && pitch >= -31 && pitch <= -15) return null;
            return new Look(course, -20);
        }
        // Wait for a new sighting if the first glance briefly lost the
        // glint. Never start a second sweep just before looking down.
        if (tick < nextRead || scanned || sector < 0 || age > 70) return null;
        scanned = true;
        float offset = MathHelper.wrapDegrees(15 * sector - course);
        if (Math.abs(offset) > 10) course += .62f * offset;
        if (Math.abs(MathHelper.wrapDegrees(course - yaw)) < 9 && pitch < -29 && pitch > -43) return null;
        return new Look(course, -33);
    }
}
