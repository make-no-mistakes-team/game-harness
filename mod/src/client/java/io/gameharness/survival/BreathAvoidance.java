package io.gameharness.survival;

import java.util.function.Predicate;
import net.minecraft.util.math.Vec3d;

/** One escape across successive observations, even where two clouds overlap. */
final class BreathAvoidance {
    private static final double EXIT_MARGIN = 1.25;
    // Keep an extra jump of clearance for walking decisions. A jump on a step
    // can put the feet above the danger band for longer than CLEAR_TICKS.
    private static final double WALKING_BAND = 2 + 1.5;
    private static final int CLEAR_TICKS = 5;
    private Vec3d exit;
    private int clearTicks;

    boolean active() { return exit != null; }

    void reset() {
        exit = null;
        clearTicks = 0;
    }

    static double clearance(Vec3d point, Iterable<DragonSight.Breath> clouds) {
        double nearest = Double.POSITIVE_INFINITY;
        for (var cloud : clouds) {
            if (Math.abs(point.y - cloud.center().y) <= WALKING_BAND)
                nearest = Math.min(nearest, ArenaSearch.horizontal(point, cloud.center()) - cloud.radius());
        }
        return nearest;
    }

    // Leave room to brake before a normal movement order would re-enter the cloud.
    static boolean blocked(Vec3d here, Vec3d target, Iterable<DragonSight.Breath> clouds) {
        Vec3d stride = ArenaSearch.bearing(here, target).multiply(Math.min(1.1, ArenaSearch.horizontal(here, target)));
        double next = clearance(here.add(stride), clouds);
        return next <= 0 && next <= clearance(here, clouds);
    }

    static boolean guardAfterDefense(Vec3d here, Vec3d head, Iterable<DragonSight.Breath> clouds, int sinceDefense) {
        if (sinceDefense > 25) return false;
        if (head == null) return clearance(here, clouds) <= EXIT_MARGIN;
        return ArenaSearch.horizontal(here, head) > 3 && blocked(here, head, clouds);
    }

    /** A null return means no movement. While still active, hold outside until clear. */
    Vec3d update(Vec3d here, float yaw, Vec3d danger, Iterable<DragonSight.Breath> clouds,
                 boolean stalled, Predicate<Vec3d> canStep) {
        if (danger == null && exit == null) return null;
        double gap = clearance(here, clouds);
        if (gap >= EXIT_MARGIN) {
            if (++clearTicks >= CLEAR_TICKS) reset();
            return null;
        }
        clearTicks = 0;
        if (exit != null && !stalled && clearance(exit, clouds) >= EXIT_MARGIN
                && canStep.test(ArenaSearch.bearing(here, exit))) return exit;

        Vec3d away = danger == null ? ArenaSearch.bearing(here, exit)
                : DragonFight.retreatVector(here, danger, yaw);
        if (away.lengthSquared() < .001) away = Vec3d.fromPolar(0, yaw);
        // Check the next stride against the ground, and the rest of the heading against
        // observed breath only. Revalidate footing every tick as new ground comes into reach.
        double best = Double.NEGATIVE_INFINITY;
        Vec3d choice = null;
        for (int i = 0; i < 16; i++) {
            Vec3d direction = away.rotateY((float) (i * Math.PI / 8));
            if (!canStep.test(direction)) continue;
            double worst = gap;
            for (int step = 1; step <= 16; step++) {
                Vec3d candidate = here.add(direction.multiply(step));
                double margin = clearance(candidate, clouds);
                worst = Math.min(worst, margin);
                if (margin < EXIT_MARGIN + .5 && step < 16) continue;
                double score = direction.dotProduct(away) - step + 4 * (worst - gap);
                if (stalled && exit != null && direction.dotProduct(ArenaSearch.bearing(here, exit)) > .7)
                    score -= 8;
                if (score > best) {
                    best = score;
                    choice = candidate;
                }
                break;
            }
        }
        // Never authorize an unchecked step off a ledge when every direction is blocked.
        exit = choice != null ? choice : here;
        return choice;
    }
}
