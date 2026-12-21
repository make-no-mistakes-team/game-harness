package io.gameharness.survival;

import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Pick a point on the visible part of a source. The actual use still
 * requires a fresh ray from the current crosshair. */
final class BucketSight {
    private static final double[][] LAVA = surface(.86, .70, .52);
    private static final double[][] WATER = surface(.88, .72, .55, .35);

    private static double[][] surface(double... heights) {
        double[][] top = {{.5, .5}, {.32, .5}, {.68, .5}, {.5, .32}, {.5, .68},
            {.32, .32}, {.32, .68}, {.68, .32}, {.68, .68}};
        var points = new double[heights.length * top.length][];
        int i = 0;
        for (double y : heights)
            for (double[] xz : top) points[i++] = new double[]{xz[0], y, xz[1]};
        return points;
    }

    static Vec3d find(Vec3d eye, BlockPos source, boolean water, Vec3d preferred, Predicate<Vec3d> sees) {
        return find(eye, source, water ? WATER : LAVA, preferred, sees);
    }

    static Vec3d find(Vec3d eye, BlockPos source, double[][] offsets, Vec3d preferred, Predicate<Vec3d> sees) {
        Vec3d first = null;
        for (int i = preferred == null ? 0 : -1; i < offsets.length; i++) {
            var point = i < 0 ? preferred : Vec3d.of(source).add(offsets[i][0], offsets[i][1], offsets[i][2]);
            if (eye.squaredDistanceTo(point) > Motor.REACH_SQ || !sees.test(point)) continue;
            if (clearance(eye, point, sees)) return point;
            if (first == null) first = point;
        }
        // A slit can be the only available ray. Try it under the same live guards.
        return first;
    }

    // A turn can finish slightly short of the ideal ray. Prefer a target
    // with room on both sides for that error and vanilla's angle rounding.
    private static boolean clearance(Vec3d eye, Vec3d point, Predicate<Vec3d> sees) {
        var delta = point.subtract(eye);
        double margin = delta.length() * Math.tan(Math.toRadians(CameraMotion.FINE_TOLERANCE * 2));
        var right = delta.horizontalLengthSquared() < 1e-8 ? new Vec3d(1, 0, 0)
            : new Vec3d(-delta.z, 0, delta.x).normalize();
        var vertical = right.crossProduct(delta).normalize().multiply(margin);
        var horizontal = right.multiply(margin);
        return sees.test(point.add(horizontal).add(vertical)) && sees.test(point.add(horizontal).subtract(vertical))
            && sees.test(point.subtract(horizontal).add(vertical)) && sees.test(point.subtract(horizontal).subtract(vertical));
    }
}
