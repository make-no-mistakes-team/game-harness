package io.gameharness.survival;

/** A transfer in yaw/pitch space. A moving or interrupted target is resolved from live error. */
final class ViewStroke {
    private double duration, center, power, pivot, share, bend, entry;
    private double normalYaw, normalPitch;
    private double elapsed, completed, offset;
    private double maxTurn, maxRate, sweepWeight;
    private double pendingYaw, pendingPitch, remaining;
    private double reorientation, transitionTime;
    private double previousPace, nextPace, paceWeight;
    private boolean sharePace;

    private double q0, q1, q2, q3;
    private double speed, delay, cadence, stopMargin;
    private boolean profiled;

    void idle(double dt) {
        paceWeight = Math.max(0, paceWeight - dt);
        observeFrame(dt);
    }

    void forgetPace() {
        paceWeight = cadence = 0;
    }

    void resume() {
        // Keep the remaining arc. No velocity or missed time from before
        // the gap should be spent on the first frame back.
        forgetPace();
        speed = delay = 0;
    }

    // Principal components of lateral offsets along directed human strokes.
    // The four sampled weights describe one path. Multiply its cubic by
    // a window with fixed endpoints so a late correction can cross the
    // original bearing without moving the endpoint.
    private void profile(long sample, double scale) {
        long bits = Long.rotateLeft(sample * 0x9e3779b97f4a7c15L, 17) ^ 0x8080808080808080L;
        double a = .029 + .170 * scale + (.95 - .24 * scale) * deviation(bits, 0);
        double b = deviation(bits, 8);
        b = -.210 - .489 * scale + ((b < 0 ? .49 : 1.11) - .25 * scale) * b;
        double c = (.90 - .30 * scale) * deviation(bits, 16);
        double d = (.84 - .33 * scale) * deviation(bits, 24);
        q0 = .693 + .093 * a - .301 * b - .111 * c + .010 * d;
        q1 = -.064 + .718 * a + .170 * b + .094 * c + .438 * d;
        q2 = .222 - .161 * a + .182 * b + .907 * c - .067 * d;
        q3 = -.109 + .331 * a - .201 * c - 1.261 * d;
        double peak = .32;
        for (int i = 1; i < 16; ++i) peak = Math.max(peak, Math.abs(shape(i / 16.0)));
        q0 /= peak;
        q1 /= peak;
        q2 /= peak;
        q3 /= peak;
    }

    private double shape(double progress) {
        double x = 2 * progress - 1;
        return (1 - x * x) * (q0 + x * (q1 + x * (q2 + x * q3)));
    }

    private static double unit(long bits, int shift) {
        return (((bits >>> shift) & 255) + .5) / 256;
    }

    // Centered logistic variate, scaled to the fitted 10th and 90th percentiles.
    private static double deviation(long bits, int shift) {
        double u = unit(bits, shift);
        return Math.clamp(.583 * Math.log(u / (1 - u)), -2.2, 2.2);
    }

    void begin(double yaw, double pitch, double yawRate, double pitchRate, Motor.LookMode mode,
               boolean travel, boolean working, long sample, double tolerance, boolean paced) {
        elapsed = completed = offset = 0;
        pendingYaw = pendingPitch = remaining = 0;
        double span = Math.max(.001, Math.hypot(yaw, pitch));
        normalYaw = -pitch / span;
        normalPitch = yaw / span;
        boolean urgent = mode == Motor.LookMode.COMBAT;
        boolean deliberate = working && !urgent;
        sweepWeight = 0;
        maxTurn = deliberate ? 16 : urgent ? 30 : 24;
        maxRate = deliberate ? 640 : urgent ? 1850 : 1550;
        double pace = -deviation(sample, 8);
        // Close turns often keep a similar pace. Preserve the new target's direction,
        // amplitude and braking profile, even when the previous turn was interrupted.
        sharePace = mode == Motor.LookMode.NORMAL && !working && span >= 3;
        if (sharePace) {
            pace += paceWeight * (previousPace - pace);
            nextPace = pace;
        }
        profiled = !urgent && span >= 3;
        if (!profiled) {
            // No fit for emergency responses or corrections near the mouse resolution.
            double base = span < 16 ? .04 + .031 * Math.sqrt(span)
                : .149 + .00093 * span + .00055 * Math.max(0, span - 90);
            duration = urgent ? .76 * base * (1 + .05 * pace) : base * (1 + .16 * pace);
            center = .5;
            power = urgent ? 1.95 : 1.45;
            pivot = share = bend = 0;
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
        double incoming = Math.hypot(yawRate, pitchRate);
        double alignment = carry * span / Math.max(incoming, 1);
        delay = 0;
        stopMargin = travel && !working ? .9 * tolerance : 0;
        // Allow for the longer braking phase of a full sweep. On a compatible
        // handoff choose the side of the arc that follows actual hand motion.
        if (profiled && !working) duration *= 1 - .06 * Math.clamp((span - 12) / 12, 0, 1);
        if (profiled && paced) {
            // A large look needs time for a distinct launch and landing.
            // Broaden the pulse as well as extending the gesture. Clipping
            // a narrow peak alone leaves a row of identical large steps.
            double u = Math.clamp((span - 48) / 62, 0, 1);
            double weight = u * u * (3 - 2 * u);
            sweepWeight = weight;
            double sweep = (.318 + .00085 * span) * (1 + .085 * pace);
            duration += weight * Math.max(0, Math.min(.60, sweep) - duration);
            power = Math.max(1.15, power * (1 - .28 * weight));
            center += .4 * weight * (.5 - center);
            // Cap the actual rendered displacement, including pitch and
            // lateral curvature. Short frames still have their own budget.
            maxTurn = Math.clamp(9 + .065 * span, 14, 19.5);
            maxRate -= weight * 750;
            if (travel) {
                // A steep change from checking a drop to looking forward
                // needs a visible launch even for a medium-sized pitch turn.
                double lift = Math.abs(pitch) / span;
                duration = Math.max(duration, Math.min(1, span / 35) * (.145 + .095 * lift) * (1 + .10 * pace));
                maxTurn -= 3 * lift;
            }
            if (span > 70) bend = Math.clamp(bend, -4.5, 4.5);
        }
        if (sharePace && alignment > .45 && incoming > 60) {
            double tangent = yawRate * normalYaw + pitchRate * normalPitch;
            if (Math.abs(tangent) > .12 * incoming && tangent * bend * shape(.1) < 0) bend = -bend;
            entry = Math.min(3.6, carry * duration);
        }
        speed = incoming * Math.clamp(alignment, 0, 1);
        transitionTime = 0;
        // Even a defense must change direction. Keep its onset inside
        // the first frame and spend less time braking at high refresh.
        reorientation = (urgent ? Math.clamp(.7 * cadence, .022, .035) : .075)
            * Math.clamp((incoming - 60) / 170, 0, 1)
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
        // Travel can stop inside its wider acceptance band. Work previews
        // still need the slower timing of repeated placement gestures.
        if (travel) {
            duration *= action ? 1.28 : 1.10;
            center -= action ? .13 : .055;
            power *= action ? 1.14 : 1.04;
        }
        center = Math.clamp(center, .25, .75);
        power = Math.clamp(power, 1.15, 3.15);
        double logBow = -3.187 - .239 * Math.min(x, 0) + vertical * (.283 + .242 * x)
            - (action ? .162 : travel ? .088 : 0) + .918 * residual + (split ? .747 : 0)
            + .76 * deviation(sample, 32);
        bend = Math.copySign(Math.min(9, span * Math.min(.18, Math.exp(logBow))), (sample & 1) == 0 ? 1 : -1);
        // Scale the components by the log width relative to a 5% bend.
        profile(sample, Math.clamp(logBow - Math.log(.05), -1.7, 1.5));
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
        // Preserve the measured peak after averaging across the render interval.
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

    private void observeFrame(double dt) {
        if (cadence == 0) cadence = dt;
        cadence += Math.min(1, dt * 12) * (dt - cadence);
    }

    private double frameLimit(double yaw, double pitch, double dt) {
        observeFrame(dt);
        double limit = Math.min(maxTurn, maxRate * dt);
        if (!profiled) return Math.min(limit, maxTurn * dt / cadence);
        if (sweepWeight > 0) {
            // Reserve the largest displacement for the crest of a broad
            // turn. A flat cap can wipe out the entire pulse at low refresh.
            double phase = Math.clamp(Math.abs(completed - center + .05) / .32, 0, 1);
            double shoulder = phase * phase * (3 - 2 * phase);
            double reduction = .16 + .10 * Math.clamp((.05 - cadence) / .018, 0, 1);
            limit *= 1 - sweepWeight * reduction * shoulder;
        }

        // A short frame following a long one cannot spend a full frame's
        // turn allowance. The fitted upper acceleration depends on the
        // preceding achieved speed in degrees per second.
        limit = Math.min(limit, maxTurn * dt / cadence);
        double acceleration = 6020 + 42.26 * speed;

        // Invert the fitted stopping distance d = b*v + .00003243*v².
        // Count half the render interval to the mean velocity sample.
        // Longer frames need earlier braking near contact. Leave room
        // for the last small correction inside the acceptance band.
        double distance = Math.max(.15, Math.hypot(yaw, pitch) + .25 - stopMargin);
        double b = .0111 + .5 * dt + Math.max(0, dt - .016) * .55;
        double approach = 2 * distance / (b + Math.sqrt(b * b + 4 * .00003243 * distance));
        return Math.min(limit, dt * Math.min(speed + dt * acceleration, approach));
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
        // A clipped frame can recover a little time over subsequent frames.
        // Keep the remaining motion on the curve instead of jumping to catch up.
        double recovery = profiled ? Math.min(delay, travel * .25) : 0;
        double at = Math.min(1, (elapsed + travel + recovery) / duration);
        double limit = frameLimit(yaw, pitch, dt);
        double previous = elapsed / duration;
        for (int attempt = 0; ; attempt++) {
            double next = Math.clamp(progress(at), completed, 1);
            double fraction = next == 1 ? 1 : (next - completed) / (1 - completed);
            double deflection = bend * shape(next);
            double cross = deflection - (1 - fraction) * offset;
            double dy = fraction * yaw + normalYaw * cross;
            double dp = fraction * pitch + normalPitch * cross;
            double step = Math.hypot(dy, dp);
            if (step <= limit) {
                speed = step / dt;
                motion.yawStep = dy;
                motion.pitchStep = dp;
                completed = next;
                delay = Math.clamp(delay + travel - (at * duration - elapsed), 0, .045);
                elapsed = at * duration;
                offset = deflection;
                return;
            }
            // With a moving target the error can grow even at the end of
            // the pulse. If its remaining fraction loses precision, take the
            // bounded step and let the next update plan from the actual pose.
            if (attempt == 5 || profiled && 1 - completed < 1e-8) {
                speed = limit / dt;
                motion.yawStep = dy * limit / step;
                motion.pitchStep = dp * limit / step;
                completed = 1;
                return;
            }
            // Near launch distance grows roughly quadratically in time.
            // Retain more of that frame before refining the time bound.
            double scale = limit / step;
            if (profiled && attempt == 0 && completed < .25) scale = Math.sqrt(scale);
            double reserve = .92 + .06 * sweepWeight;
            at = previous + (at - previous) * reserve * scale;
        }
    }
}
