package io.gameharness.survival;

import net.minecraft.util.math.Vec3d;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntUnaryOperator;

/** Local keyboard axes are evidence of a route, not an instruction to mine or craft. */
final class CoPilotMotion {
    private CoPilotMotion() {}

    record Axes(int forward, int right) {
        boolean held() { return forward != 0 || right != 0; }
        Vec3d direction(float yaw) {
            double radians = Math.toRadians(yaw);
            double x = -forward * Math.sin(radians) - right * Math.cos(radians);
            double z = forward * Math.cos(radians) - right * Math.sin(radians);
            double length = Math.hypot(x, z);
            return length == 0 ? Vec3d.ZERO : new Vec3d(x / length, 0, z / length);
        }
    }

    static float difference(float desired, float actual) {
        float delta = (desired - actual) % 360;
        if (delta >= 180) delta -= 360;
        if (delta < -180) delta += 360;
        return delta;
    }

    static float bearing(Vec3d delta) {
        return (float) Math.toDegrees(Math.atan2(-delta.x, delta.z));
    }

    static float constrainedYaw(float current, float desired, float anchor, Axes axes,
                                boolean moving, boolean unstable, boolean yielding) {
        if (unstable || yielding) return current;
        if (!moving) return current + difference(desired, current);
        if (!axes.held()) return current; // Do not redirect coasting or a knockback.
        float allowance = axes.forward() > 0 && axes.right() == 0 ? 28 : 8;
        float bounded = anchor + Math.clamp(difference(desired, anchor), -allowance, allowance);
        return current + Math.clamp(difference(bounded, current), -1.6f, 1.6f);
    }

    static float pitch(float desired, boolean moving, boolean inspectGround) {
        if (!moving) return Math.clamp(desired, -89.5f, 89.5f);
        return inspectGround ? Math.clamp(desired, 32, 42) : Math.clamp(desired, -18, 30);
    }

    record Yaw(float current, float previous) {}

    /** Vanilla updates both yaw values during a render-frame gesture. Keep both when only tilting. */
    static Yaw frameYaw(Yaw before, Yaw after, boolean keepHeading) {
        return keepHeading ? before : after;
    }

    static Vec3d projectedTravel(Axes axes, float yaw, Vec3d velocity) {
        Vec3d direction = axes.direction(yaw);
        double momentum = velocity.horizontalLength();
        if (!axes.held()) return new Vec3d(velocity.x * 6, 0, velocity.z * 6);
        // Blend existing momentum and the held axes. This is a conservative short forecast, not physics.
        double distance = Math.clamp(Math.max(.10, momentum) * 6, .6, 2.4);
        Vec3d blend = direction.multiply(.7).add(momentum > .015
            ? new Vec3d(velocity.x / momentum, 0, velocity.z / momentum).multiply(.3) : Vec3d.ZERO);
        return blend.normalize().multiply(distance);
    }

    /** A possible next forward jump matters even while the captain has not pressed a movement key yet. */
    static Vec3d warningTravel(Axes axes, float yaw, Vec3d velocity, boolean jump, boolean standing) {
        Axes intent = standing ? new Axes(1, 0) : axes;
        Vec3d direction = intent.held() ? intent.direction(yaw) : new Vec3d(velocity.x, 0, velocity.z).normalize();
        double length = standing ? 3.2 : Math.max(1.2, velocity.horizontalLength() * (jump ? 14 : 9));
        if (jump) length = Math.max(length, 4.2);
        return direction.multiply(Math.clamp(length, 1.2, 5.5));
    }

    static List<Vec3d> corridorSamples(Vec3d origin, Vec3d displacement, boolean jump) {
        var samples = new ArrayList<Vec3d>();
        double length = displacement.horizontalLength();
        if (length < .001) return samples;
        Vec3d direction = displacement.multiply(1 / length);
        // Include the hitbox edge and a margin for the next key change or landing offset.
        Vec3d side = new Vec3d(-direction.z, 0, direction.x).multiply(jump ? .8 : .55);
        for (double distance = .35; distance <= length + .35; distance += .35) {
            Vec3d centre = origin.add(direction.multiply(Math.min(distance, length)));
            for (double width : new double[]{-1, 0, 1}) samples.add(centre.add(side.multiply(width)));
        }
        return samples;
    }

    /** Choose another useful view from the current heading, allowing a full inspection of a new vantage. */
    static int nextSurvey(boolean[] seen, float yaw, IntUnaryOperator unknown) {
        int next = -1;
        double best = Double.NEGATIVE_INFINITY;
        for (int i = 0; i < seen.length; i++) {
            if (seen[i]) continue;
            double turn = Math.abs(difference(i * 360f / seen.length, yaw));
            // A long leap in view needs more evidence than the next adjacent sightline.
            double score = unknown.applyAsInt(i) * 2 - turn / 15;
            if (score > best) { best = score; next = i; }
        }
        return next;
    }
}
