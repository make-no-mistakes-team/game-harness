package io.gameharness.survival;

import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/** Look at a region, take the shot, then let the target move in the view.
 * The physics check for a safe release is separate from movement of the bow. */
final class BowView {
    record Turn(float yaw, float pitch) {}
    private int nextLook, lastDraw = -1;
    private boolean drawing;

    void clear() {
        nextLook = 0;
        lastDraw = -1;
        drawing = false;
    }

    Turn draw(int tick, int drawTicks, float yaw, float pitch, BowShot shot, double radius) {
        if (!drawing || tick - lastDraw > 2 || tick < lastDraw) {
            drawing = true;
            nextLook = tick + 3;
        }
        lastDraw = tick;
        if (tick < nextLook) return null;
        // Get roughly on line during the draw. At full draw adjust only
        // when the crosshair will miss the hittable area. Small corrections
        // are relative to the hand, and never seek the exact intercept.
        double window = Math.toDegrees(Math.atan2(radius, shot.reach()));
        boolean coarse = drawTicks < 12;
        nextLook = tick + (coarse ? 6 : 4);
        double grain = coarse ? Math.max(2.5, window) : Math.clamp(window, .01, 1.8);
        return turn(yaw, pitch, shot.direction(), coarse ? Math.max(3, window) : window * .92, grain);
    }

    Turn watch(int tick, float yaw, float pitch, Vec3d direction) {
        if (drawing) {
            drawing = false;
            nextLook = tick + 5;
        }
        if (tick < nextLook || direction.lengthSquared() < .01) return null;
        nextLook = tick + 10;
        return turn(yaw, pitch, direction, 18, 12);
    }

    private static Turn turn(float yaw, float pitch, Vec3d direction, double window, double grain) {
        double dy = MathHelper.wrapDegrees(Math.toDegrees(Math.atan2(-direction.x, direction.z)) - yaw);
        double dp = -Math.toDegrees(Math.atan2(direction.y, direction.horizontalLength())) - pitch;
        // Across the zenith a half-turn in yaw can be only a couple of
        // degrees on screen. Compare rays before committing to a turn.
        double chord = 2 * Math.sin(Math.toRadians(window) / 2);
        if (Vec3d.fromPolar(pitch, yaw).squaredDistanceTo(direction.normalize()) <= chord * chord) return null;
        // Approach the near side of the region in coarse hand-relative
        // increments. A correction leaves room for motion during release.
        double fraction = 1 - .5 * grain / Math.max(grain, Math.hypot(dy, dp));
        double step = .35 * grain;
        return new Turn((float) (yaw + Math.rint(dy * fraction / step) * step),
            Math.clamp((float) (pitch + Math.rint(dp * fraction / step) * step), -89.5f, 89.5f));
    }
}
