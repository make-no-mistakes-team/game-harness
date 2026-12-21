package io.gameharness.survival;

/**
 * One world-view transfer. Shape and tempo are sampled once per gesture.
 * Short corrections use a broad pulse. A large turn puts more of its travel
 * near the peak, often followed by a smaller adjustment to the same face.
 */
final class ViewStroke {
    private double duration, mainWidth, mainWeight, skew, tail, bend, bendSkew, entry;
    private double normalYaw, normalPitch;
    private double elapsed, completed, offset;
    private double maxTurn, maxRate;

    private static double unit(long bits, int shift) {
        return ((bits >>> shift) & 255) / 255.0;
    }

    void begin(double yaw, double pitch, double yawRate, double pitchRate, Motor.LookMode mode,
               boolean travel, boolean working, long sample) {
        elapsed = completed = offset = 0;
        double span = Math.hypot(yaw, pitch);
        double length = Math.max(.001, span);
        double reach = Math.clamp((span - 10) / 85, 0, 1);
        double effort = unit(sample, 8);
        // Fitted central times in seconds. Preserve more of the observed
        // spread for deliberate inspections than for hazardous movements.
        double median = span < 16 ? .04 + .031 * Math.sqrt(span)
            : .149 + .00093 * span + .00055 * Math.max(0, span - 90);
        double tempo = effort < .5 ? 1 + (.5 - effort) * (.86 + .38 * reach)
            : 1 - (effort - .5) * .54;
        double scale = switch (mode) {
            case COMBAT -> .76 + .25 * (tempo - 1);
            case SCAN -> 1.16 * tempo;
            case FINE -> 1.04 * tempo;
            case NORMAL -> travel ? 1 + .68 * (tempo - 1) : tempo;
        };
        boolean deliberate = working && mode != Motor.LookMode.COMBAT;
        if (deliberate) {
            // A sequence of fetch, face, place and inspect is visually denser
            // than one free turn. Leave room to see the next contact form.
            double transfer = .155 + span * .00285;
            double weight = Math.clamp(span / 24, 0, 1);
            duration = (median * (1 - weight) + transfer * weight) * (1 + .59 * (tempo - 1));
        } else {
            duration = Math.clamp(median * scale, .04, .57);
        }
        maxTurn = deliberate ? 16 : mode == Motor.LookMode.COMBAT ? 36 : 24;
        maxRate = deliberate ? 640 : mode == Motor.LookMode.COMBAT ? 1850 : 1550;
        mainWidth = Math.clamp(.99 - .31 * reach + .12 * (effort - .5)
            + .12 * (unit(sample, 40) - .5), .56, 1);
        mainWeight = .61 + .15 * reach + .18 * (unit(sample, 48) - .5);
        if (deliberate) mainWidth = Math.min(1, mainWidth + .11);
        skew = .035 + .105 * reach + .76 * (unit(sample, 32) - .5);
        tail = mode == Motor.LookMode.COMBAT || travel || span < 15 || (sample & 6) != 0
            ? 0 : .018 + .048 * unit(sample, 16);

        // Project previous speed onto the new bearing. Reversals and
        // perpendicular turns cannot drag the hand through the new target.
        double carry = (yawRate * yaw + pitchRate * pitch) / (length * length);
        entry = Math.clamp(carry * duration, 0, 1.75);
        normalYaw = -pitch / length;
        normalPitch = yaw / length;
        double width = .015 + .073 * unit(sample, 24);
        if (mode == Motor.LookMode.FINE) width *= .8;
        bend = Math.copySign(Math.min(7.5, width * span), (sample & 1) == 0 ? 1 : -1);
        bendSkew = (unit(sample, 56) - .5) * 1.2;
        if (mode == Motor.LookMode.COMBAT || span < 5
                || mode == Motor.LookMode.FINE && Math.min(Math.abs(yaw), Math.abs(pitch)) < 1) bend = 0;
    }

    boolean ended() { return completed >= 1; }

    private static double ease(double t) { return t * t * (3 - 2 * t); }

    private double progress(double t) {
        if (t >= 1) return 1;
        double u = t + skew * t * (1 - t);
        double v = Math.clamp(.5 + (u - .5) / mainWidth, 0, 1);
        double fast = v * v * v * (10 + v * (6 * v - 15));
        double base = ease(u);
        double primary = base + mainWeight * (fast - base);
        // A fraction of the transfer can finish nearer the end. Exact
        // contact checks remain the caller's responsibility throughout.
        double result = primary + tail * (ease(Math.clamp((t - .68) / .32, 0, 1)) - primary);
        return result + entry * t * Math.pow(1 - t, 4) * (1 - result);
    }

    /**
     * Integrate the elapsed interval, using the current angular error so a
     * moving target or clamped pitch does not accumulate open-loop drift.
     * At low render rates stretch the pulse instead of skipping its peak.
     */
    void advance(CameraMotion motion, double yaw, double pitch, double dt) {
        double at = Math.min(1, (elapsed + dt) / duration);
        double limit = Math.min(maxTurn, maxRate * dt);
        for (int attempt = 0; ; attempt++) {
            double next = Math.clamp(progress(at), completed, 1);
            double fraction = (next - completed) / Math.max(1e-10, 1 - completed);
            double deflection = 4 * bend * next * (1 - next) * (1 + bendSkew * (.5 - next));
            double cross = deflection - (1 - fraction) * offset;
            double dy = fraction * yaw + normalYaw * cross;
            double dp = fraction * pitch + normalPitch * cross;
            double step = Math.hypot(dy, dp);
            if (step <= limit) {
                motion.yawStep = dy;
                motion.pitchStep = dp;
                completed = next;
                elapsed = at * duration;
                offset = deflection;
                return;
            }
            if (attempt == 5) {
                // A changing target can add error just as a gesture ends.
                // Bound this frame, then replan from its achieved endpoint.
                motion.yawStep = dy * limit / step;
                motion.pitchStep = dp * limit / step;
                completed = 1;
                return;
            }
            double previous = elapsed / duration;
            at = previous + (at - previous) * .92 * limit / step;
        }
    }
}
