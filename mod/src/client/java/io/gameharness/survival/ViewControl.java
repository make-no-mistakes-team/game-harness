package io.gameharness.survival;

/** One world gesture per tick. Resolve requests after the feet have settled
 * on a course and before the render loop can consume another mouse step. */
final class ViewControl {
    enum Source {
        GLANCE(0), COURSE(1), SCAN(2), EDGE(3), FOOTING(3), PREVIEW(4),
        DIRECT(5), FLIGHT(5), CONTACT(6), BOW(6), ENTITY(6), CHALLENGE(6),
        GUARD(7), RESCUE(7);

        private final int priority;
        Source(int priority) { this.priority = priority; }

        boolean renewable() {
            return this == FLIGHT || this == BOW || this == ENTITY || this == CHALLENGE || this == GUARD;
        }
    }

    @FunctionalInterface interface Gesture {
        void apply(Locomotion.Course course);
    }

    private final CameraMotion motion;
    private Source owner, requested;
    private Gesture gesture;
    private boolean protectedView, resolved;
    private float yaw, pitch;
    private long revision;

    ViewControl(CameraMotion motion) { this.motion = motion; }

    long revision() { return revision; }

    void beginTick() {
        requested = null;
        gesture = null;
        protectedView = resolved = false;
    }

    // Within a physical action the later correction wins. Optional looks
    // cannot redirect a more specific request, regardless of call order.
    boolean accepts(Source source) {
        return !resolved && !protectedView && (requested == null || source.priority >= requested.priority);
    }

    void submit(Source source, Gesture gesture) {
        submit(source, Float.NaN, Float.NaN, gesture);
    }

    void submit(Source source, float yaw, float pitch, Gesture gesture) {
        if (!accepts(source)) return;
        requested = source;
        this.gesture = gesture;
        this.yaw = yaw;
        this.pitch = pitch;
        revision++;
    }

    void hold(Source source) {
        if (requested != source) submit(source, null);
    }

    // A reflex which chose not to turn also owns the view. Settlement
    // callbacks may run later this tick but cannot take the hand back.
    void protectReflex() { protectedView = true; }

    void cancel() {
        if (protectedView) return;
        gesture = null;
        owner = null;
        yaw = pitch = Float.NaN;
        motion.stop();
    }

    void suspend() {
        beginTick();
        cancel();
        resolved = true;
    }

    double error(float currentYaw, float currentPitch) {
        if (requested != null && !Float.isNaN(yaw))
            return Motor.angleDist(currentYaw, currentPitch, yaw, pitch);
        if (!motion.active || requested != null && requested != owner) return 0;
        return Motor.angleDist(currentYaw, currentPitch, motion.targetYaw, motion.targetPitch);
    }

    void resolve(int tick, Locomotion.Course course) {
        if (resolved) return;
        resolved = true;
        var selected = gesture;
        gesture = null;
        if (selected != null) {
            selected.apply(course);
        } else if (requested != null) {
            // A bow draw can keep its own sweep. It cannot inherit a
            // shield turn or finish steering toward an old block.
            if (owner != requested || !requested.renewable()) motion.stop();
        } else if (protectedView || owner != null && owner.renewable()) {
            motion.stop();
        }
        motion.releaseUnclaimedTravel(tick);
        if (requested != null) owner = requested;
        if (!motion.active) owner = null;
        requested = null;
        protectedView = false;
    }
}
