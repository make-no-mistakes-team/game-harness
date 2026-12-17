package io.gameharness.survival;

import java.util.function.BiPredicate;
import net.minecraft.item.BowItem;
import net.minecraft.util.math.Vec3d;

/** Full draw in air. Vanilla moves the arrow, applies drag, then subtracts gravity. */
record BowShot(Vec3d origin, Vec3d inherited, Vec3d direction, double ticks, double reach) {
    private static final double SPEED = 3, DRAG = .99f, GRAVITY = .05;

    static BowShot intercept(Vec3d eye, Vec3d inherited, Vec3d point, Vec3d motion) {
        Vec3d origin = eye.add(0, -.1, 0);
        Vec3d delta = point.subtract(origin);
        // Accumulate the displacement coefficients, not a continuous gravity parabola.
        // Stop at the first intercept (low arc); never lob a blind high shot.
        double travel = 0, drag = 1, drop = 0, fall = 0;
        for (int tick = 0; tick < 60; tick++) {
            if (reachable(delta, inherited, motion, tick + 1, travel + drag, drop + fall)) {
                // Arrow and observed target both move linearly within this tick.
                double lo = 0, hi = 1;
                for (int i = 0; i < 12; i++) {
                    double t = (lo + hi) / 2;
                    if (reachable(delta, inherited, motion, tick + t, travel + drag * t, drop + fall * t)) hi = t;
                    else lo = t;
                }
                double time = tick + hi;
                double scale = travel + drag * hi;
                Vec3d aim = delta.add(motion.multiply(time)).add(0, drop + fall * hi, 0)
                    .subtract(inherited.multiply(scale));
                return new BowShot(origin, inherited, aim.normalize(), time, SPEED * scale);
            }
            travel += drag;
            drag *= DRAG;
            drop += fall;
            fall = fall * DRAG + GRAVITY;
        }
        return null;
    }

    private static boolean reachable(Vec3d delta, Vec3d inherited, Vec3d motion, double t, double scale, double drop) {
        double x = delta.x + motion.x * t - inherited.x * scale;
        double y = delta.y + motion.y * t - inherited.y * scale + drop;
        double z = delta.z + motion.z * t - inherited.z * scale;
        return x * x + y * y + z * z <= SPEED * SPEED * scale * scale;
    }

    boolean ready(int drawTicks, Vec3d look, double radius) {
        if (BowItem.getPullProgress(drawTicks) < 1) return false;
        return look.squaredDistanceTo(direction) * reach * reach <= radius * radius;
    }

    boolean clear(Vec3d look, BiPredicate<Vec3d, Vec3d> segmentClear) {
        Vec3d velocity = look.multiply(SPEED).add(inherited);
        Vec3d from = origin;
        for (int t = 0; t < ticks; t++) {
            Vec3d to = from.add(ticks - t < 1 ? velocity.multiply(ticks - t) : velocity);
            if (!segmentClear.test(from, to)) return false;
            from = to;
            velocity = velocity.multiply(DRAG).add(0, -GRAVITY, 0);
        }
        return true;
    }
}
