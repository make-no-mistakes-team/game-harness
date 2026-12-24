package io.gameharness.survival;

/** A transfer in yaw/pitch space. A moving or interrupted target is resolved from live error. */
final class ViewStroke {
    private double duration, center, power, pivot, share, bend, skew, entry;
    private double normalYaw, normalPitch;
    private double elapsed, completed, offset;
    private double maxTurn, maxRate;
    private double pendingYaw, pendingPitch, remaining;
    private double reorientation, transitionTime;
    private double previousPace, nextPace, paceWeight;
    private boolean sharePace, routine;

    void idle(double dt) { paceWeight = Math.max(0, paceWeight - dt); }
    void forgetPace() { paceWeight = 0; }

    private static double unit(long bits, int shift) {
        return (((bits >>> shift) & 255) + .5) / 256;
    }

    // Centered logistic variate, scaled to the fitted 10th and 90th percentiles.
    private static double deviation(long bits, int shift) {
        double u = unit(bits, shift);
        return Math.clamp(.583 * Math.log(u / (1 - u)), -2.2, 2.2);
    }

    void begin(double yaw, double pitch, double yawRate, double pitchRate, Motor.LookMode mode,
               boolean travel, boolean working, long sample) {
        elapsed = completed = offset = 0;
        pendingYaw = pendingPitch = remaining = 0;
        double span = Math.max(.001, Math.hypot(yaw, pitch));
        normalYaw = -pitch / span;
        normalPitch = yaw / span;
        boolean urgent = mode == Motor.LookMode.COMBAT;
        boolean deliberate = working && !urgent;
        routine = mode == Motor.LookMode.NORMAL && !deliberate;
        maxTurn = deliberate ? 16 : urgent ? 32 : travel ? 22 : routine ? 18 : 24;
        maxRate = deliberate ? 640 : urgent ? 1850 : 1550;
        double pace = -deviation(sample, 8);
        // Close turns often keep a similar pace. Preserve the new target's direction,
        // amplitude and braking profile, even when the previous turn was interrupted.
        sharePace = mode == Motor.LookMode.NORMAL && !working && span >= 3;
        if (sharePace) {
            pace += paceWeight * (previousPace - pace);
            nextPace = pace;
        }
        if (urgent || span < 3) {
            // No fit for emergency responses or corrections near the mouse resolution.
            double base = span < 16 ? .04 + .031 * Math.sqrt(span)
                : .149 + .00093 * span + .00055 * Math.max(0, span - 90);
            duration = urgent ? .76 * base * (1 + .05 * pace) : base * (1 + .16 * pace);
            center = .5;
            power = urgent ? 1.95 : 1.45;
            pivot = share = bend = skew = 0;
        } else {
            // Rotate each byte by half its range. Zero-filled samples select central values.
            transfer(span, normalYaw * normalYaw, deliberate || mode == Motor.LookMode.FINE,
                travel, pace, sample ^ 0x8080808080808080L);
            // Keep deliberate placement sequences legible and avoid inventing a sideways
            // component on an axis-aligned precision ray.
            if (deliberate) {
                double floor = (.155 + .00285 * span) * Math.min(1, span / 24) * (1 + .11 * pace);
                duration = Math.min(.80, Math.max(duration, floor));
            } else {
                duration = Math.clamp(duration, .055, .60);
            }
            if (routine) {
                // Short cuts and turns should still have an approach, a
                // transfer and a landing on an uneven render schedule,
                // without dragging large 90-degree turns into slow pans.
                double floor = (.075 + .0014 * span) * (1 + .10 * pace);
                duration = Math.max(duration, floor);
            }
            if (mode == Motor.LookMode.FINE && Math.min(Math.abs(yaw), Math.abs(pitch)) < 1) bend = 0;
            // Limit the horizontal excursion when looking nearly straight up or down.
            if (Math.abs(yaw) < 1) bend = Math.clamp(bend, -4.5, 4.5);
        }
        // Carry only approach velocity. Reversals and perpendicular handoffs start cleanly.
        double carry = (yawRate * yaw + pitchRate * pitch) / (span * span);
        entry = Math.clamp(carry * duration, 0, 1.75);
        // A fast interrupted sweep needs to slow before accelerating
        // in a conflicting direction. Never replay a stale aim or defer
        // a rescue. Aligned targets keep their incoming velocity.
        double speed = Math.hypot(yawRate, pitchRate);
        double alignment = carry * span / Math.max(speed, 1);
        transitionTime = 0;
        reorientation = urgent ? 0 : .075 * Math.clamp((speed - 90) / 260, 0, 1)
            * Math.clamp((.7 - alignment) / .95, 0, 1);
    }

    /** Aggregate regressions on directed world-view gestures. x is log span relative to 20 degrees. */
    private void transfer(double span, double vertical, boolean action, boolean travel, double pace, long sample) {
        double x = Math.log(Math.min(span, 180) / 20);
        double large = Math.max(x, 0);
        // A second speed peak is a continuation toward the same goal, never a new aim.
        double odds = -2.602 - .081 * x + (action ? .741 + .651 * x : travel ? .501 + .253 * x : 0);
        boolean split = unit(sample, 48) > 1 / (1 + Math.exp(odds));
        double logTime = -1.891 + .288 * x - .121 * large + .065 * vertical
            + (action ? .111 + .096 * x : travel ? .059 : 0)
            + (split ? .653 + (action ? .023 : .089) * x : 0);
        double slow = split ? .270 + .038 * x : .326 + .012 * x;
        double fast = split ? .249 - .023 * x : .212 - .032 * x;
        double residual = pace * (pace > 0 ? slow : fast);
        duration = Math.exp(logTime + residual);
        if (split) {
            share = .08 + .84 * unit(sample, 0);
            pivot = Math.clamp(.487 + .57 * (share - .5) + .08 * deviation(sample, 16), .21, .79);
            center = .50 + .075 * deviation(sample, 56);
            power = 1.56 + .25 * deviation(sample, 24);
        } else {
            share = pivot = 0;
            center = .511 - .029 * large - .031 * vertical + (action ? .012 * x : 0)
                + .089 * residual + (.061 + .14 * Math.max(residual, 0)) * deviation(sample, 56);
            power = 1.741 + .251 * x - (.13 + .066 * x) * vertical - .155 * residual
                + (.222 + .044 * x + .169 * Math.abs(residual) + .087 * residual) * deviation(sample, 24);
        }
        // Coarse travel aim enters its acceptance band before the sampled endpoint.
        if (travel) {
            // Spread the first frame of an ordinary turn and keep 90-degree turns brisk.
            duration *= action ? 1.24 : 1.08;
            center -= action ? .12 : .08;
            power *= 1.12;
        }
        center = Math.clamp(center, .25, .75);
        power = Math.clamp(power, 1.15, 3.15);
        double logBow = -3.187 - .239 * Math.min(x, 0) + vertical * (.283 + .242 * x)
            - (action ? .162 : travel ? .088 : 0) + .918 * residual + (split ? .747 : 0)
            + .76 * deviation(sample, 32);
        bend = Math.copySign(Math.min(9, span * Math.min(.18, Math.exp(logBow))), (sample & 1) == 0 ? 1 : -1);
        skew = (unit(sample, 40) - .5) * 2.4;
    }

    boolean ended() { return completed >= 1 && remaining == 0; }

    // Spread only the target's drift over the next tick. A late update must not
    // deliver the whole new error in the final frame of the previous gesture.
    boolean retarget(double yaw, double pitch, double dy, double dp, boolean nextTick) {
        double shift = Math.hypot(dy, dp);
        double alignment = normalPitch * yaw - normalYaw * pitch;
        if (completed >= 1 || shift > 14 || alignment <= 0) return false;
        if (completed > 0 && nextTick && alignment > .90 * Math.hypot(yaw, pitch)
                && normalPitch * dy - normalYaw * dp > .65 * shift) {
            pendingYaw += dy;
            pendingPitch += dp;
            remaining = .05;
            return true;
        }
        return shift <= 4 && remaining == 0;
    }

    // The odds of completed travel rise as a power of elapsed time odds.
    private double pulse(double t, double mid) {
        if (t <= 0) return 0;
        if (t >= 1) return 1;
        double p = 1 / (1 + Math.pow((1 - t) * mid / (t * (1 - mid)), power));
        // Blend the sampled wrist curve with a minimum-jerk transfer.
        // Keep variation in tempo, bow and peak location, but ease into
        // and out of ordinary turns even on a short render sequence.
        if (routine) {
            double eased = t * t * t * (10 + t * (-15 + 6 * t));
            return .40 * p + .60 * eased;
        }
        double w = 4 * p * (1 - p);
        return p + .16 * (p - .5) * w * w;
    }

    private double progress(double t) {
        double p = pivot == 0 ? pulse(t, center)
            : t < pivot ? share * pulse(t / pivot, center - .02)
            : share + (1 - share) * pulse((t - pivot) / (1 - pivot), 1.02 - center);
        return p + (1 - p) * entry * (1 - Math.pow(1 - t, 6)) / 6;
    }

    // Integral of smoothstep. Advance the clock by the part of this
    // frame available for the new direction, including any time past
    // the end of the ramp. No frame-rate-dependent hold counter.
    private double directedTime(double t) {
        if (t >= reorientation) return t - .5 * reorientation;
        double u = t / reorientation;
        return t * u * u * (1 - .5 * u);
    }

    /** Propagate the elapsed interval and stretch it if the actual frame budget is smaller. */
    void advance(CameraMotion motion, double yaw, double pitch, double dt) {
        // A superseded aim that never reached a frame has no pace to carry forward.
        if (elapsed == 0) {
            previousPace = nextPace;
            paceWeight = sharePace ? .5 : 0;
        }
        if (remaining > 0) {
            double left = Math.max(0, 1 - dt / remaining);
            pendingYaw *= left;
            pendingPitch *= left;
            remaining = Math.max(0, remaining - dt);
            yaw -= pendingYaw;
            pitch -= pendingPitch;
        }
        double travel = dt;
        if (transitionTime < reorientation) {
            travel = directedTime(transitionTime + dt) - directedTime(transitionTime);
            transitionTime += dt;
        }
        double at = Math.min(1, (elapsed + travel) / duration);
        double limit = Math.min(maxTurn, maxRate * dt);
        if (routine) {
            // Integrate braking over this frame. A long frame can otherwise
            // swallow the entire slow tail just before the first valid hit.
            double distance = Math.hypot(yaw, pitch);
            double left = Math.sqrt(distance) - dt * Math.sqrt(4600.0 / 2);
            if (left > 0) limit = Math.min(limit, distance - left * left);
        }
        for (int attempt = 0; ; attempt++) {
            double next = Math.clamp(progress(at), completed, 1);
            double fraction = next == 1 ? 1 : (next - completed) / (1 - completed);
            double deflection = 4 * bend * next * (1 - next) * (1 + skew * (.5 - next));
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
