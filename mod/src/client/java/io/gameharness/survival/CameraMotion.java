package io.gameharness.survival;

import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/** Angular velocity is carried between frames, including a change of target mid-turn. */
final class CameraMotion {
    private double yawRate;
    private double pitchRate;
    double yawStep;
    double pitchStep;
    private Vec3d stance;
    private float originYaw;
    private int turnTick = -10;
    private int turnSince;
    private float turnBearing;
    private Vec3d fixation;
    private float courseYaw, coursePitch;
    private float side, elevation;
    private double span;
    float travelYaw, travelPitch;
    private Motor.LookMode mode;
    boolean active;
    float targetYaw, targetPitch;
    private boolean travel;
    private int aimTick;
    private double initialDist, effort, arc, tolerance;
    private double shortYaw, shortPitch;

    Motor.LookMode mode() { return mode; }
    boolean travel() { return travel; }

    void reset() {
        stance = null;
        turnTick = -10;
        stop();
    }

    void stop() {
        active = false;
        fixation = null;
        shortYaw = shortPitch = 0;
        yawRate = pitchRate = yawStep = pitchStep = 0;
    }

    // Sample a point in the lane on a change of course or vantage, not every
    // frame, tick or grid crossing. Small foot corrections don't move the gaze.
    void focusTravel(Vec3d pos, float yaw, float bearing, float pitch, double distance, int tick, long sample) {
        double turn = Math.abs(MathHelper.wrapDegrees(bearing - courseYaw));
        if (fixation == null || pos.squaredDistanceTo(fixation) >= span * span
                || turn > 24 || Math.abs(pitch - coursePitch) > 14) {
            fixation = pos;
            span = 2.4 + (sample & 255) * .012;
            side = (float) (((sample >>> 8 & 255) - 127.5) * .033);
            elevation = (float) (((sample >>> 16 & 255) - 127.5) * .038);
            courseYaw = bearing;
            coursePitch = pitch;
        }
        if (Math.abs(MathHelper.wrapDegrees(bearing - courseYaw)) > 2.5) courseYaw = bearing;
        if (Math.abs(pitch - coursePitch) > 3) coursePitch = pitch;
        travelYaw = travelYaw(yaw, courseYaw + side, distance, tick);
        travelPitch = coursePitch + elevation;
    }

    // A lap around a blocked bank or a pillar isn't a new vantage point.
    // Rebase on horizontal progress, not the number of steps or vertical hops.
    void observe(Vec3d pos, float yaw) {
        if (stance == null || Math.abs(yaw - originYaw) > 225
                || MathHelper.square(pos.x - stance.x) + MathHelper.square(pos.z - stance.z) >= 9) {
            stance = pos;
            originYaw = yaw;
        }
    }

    float travelYaw(float current, float bearing, double distance, int tick) {
        if (distance < .85) return current;
        float delta = MathHelper.wrapDegrees(bearing - current);
        if (Math.abs(delta) > 75) {
            // Strafe immediately. Turn our back on a shield target or passage
            // only once the new course survives a few actual movement ticks.
            if (tick - turnTick > 1 || Math.abs(MathHelper.wrapDegrees(bearing - turnBearing)) > 35) {
                turnSince = tick;
                turnBearing = bearing;
            }
            turnTick = tick;
            if (tick - turnSince < 3) return current;
        }
        float offset = current - originYaw;
        if (Math.abs(offset + delta) > 180 && offset * delta > 0) return current;
        return current + delta;
    }

    float scanYaw(float current, float bearing) {
        float offset = MathHelper.wrapDegrees(bearing - originYaw);
        float from = current - originYaw;
        // The rear sector can be inspected from either shoulder. Revisit the
        // front before crossing over to the opposite flank, never wind around.
        if (Math.abs(offset) > 150 && Math.abs(from) > 60) offset = Math.copySign(150, from);
        float target = MathHelper.clamp(offset, -150, 150);
        return Math.abs(target - from) > 170 ? originYaw : originYaw + target;
    }

    double yawError(float current, float target) {
        float delta = MathHelper.wrapDegrees(target - current);
        float turned = current - originYaw;
        // Near a half-turn either arc is comparable. Prefer to retrace a
        // recent large turn rather than spin onward across the wrap seam.
        if (Math.abs(delta) >= 165 && Math.abs(turned) > 75 && turned * delta > 0) {
            return delta - Math.copySign(360, delta);
        }
        return delta;
    }

    void damp(double factor) {
        yawRate *= factor;
        pitchRate *= factor;
    }

    // Reissuing the same intent at tick rate must not restart a stroke or
    // erase its braking phase. An action taking over a preview always does.
    void aim(float yaw, float pitch, float targetYaw, float targetPitch, Motor.LookMode mode,
             boolean travel, int tick, long sample) {
        if (!active || this.mode != mode || this.travel != travel
                || Motor.angleDist(targetYaw, targetPitch, this.targetYaw, this.targetPitch) > 4) {
            begin(yawError(yaw, targetYaw), targetPitch - pitch, mode, sample, travel);
        }
        this.targetYaw = targetYaw;
        this.targetPitch = targetPitch;
        this.travel = travel;
        active = true;
        aimTick = tick;
    }

    void releaseUnclaimedTravel(int tick) {
        if (active && travel && aimTick != tick) stop();
    }

    void begin(double dy, double dp, Motor.LookMode mode, long sample, boolean travel) {
        this.mode = mode;
        initialDist = Math.hypot(dy, dp);
        effort = .82 + (sample >>> 8 & 255) * .00135;
        tolerance = travel ? .65 + (sample >>> 16 & 255) * .004
            : mode == Motor.LookMode.SCAN ? .35 : .045;
        // A small angular bow also applies to a straight vertical stroke.
        // Never bend a clutch or an attack away from its live target.
        double bend = switch (mode) {
            case COMBAT -> 0;
            case FINE -> Math.abs(yawRate) > 20 || Math.abs(pitchRate) > 20 ? 0 : .025;
            default -> .105;
        };
        arc = ((sample & 1) == 0 ? 1 : -1) * bend * (.6 + (sample >>> 24 & 255) * .0016);
        shortYaw = shortPitch = 0;
        if (mode == Motor.LookMode.NORMAL && initialDist > 28 && (sample & 6) == 0) {
            // Some longer strokes land a little short. Finish with one small
            // correction, not a recurrent oscillation at the end of the move.
            double fraction = Math.min(.09, (2.5 + (sample >>> 32 & 255) * .009) / initialDist);
            shortYaw = dy * fraction;
            shortPitch = dp * fraction;
        }
        if (yawRate * dy <= 0 || Math.abs(dy) < 1) yawRate = 0;
        if (pitchRate * dp <= 0 || Math.abs(dp) < 1) pitchRate = 0;
    }

    void step(double dy, double dp, double dt) {
        double dist = Math.hypot(dy, dp);
        if (dist <= tolerance) {
            yawRate = pitchRate = yawStep = pitchStep = shortYaw = shortPitch = 0;
            return;
        }
        if (shortYaw != 0 || shortPitch != 0) {
            if (Math.hypot(dy - shortYaw, dp - shortPitch) < .85
                    || (dy - shortYaw) * shortYaw + (dp - shortPitch) * shortPitch <= 0) {
                shortYaw = shortPitch = 0;
            } else {
                dy -= shortYaw;
                dp -= shortPitch;
                dist = Math.hypot(dy, dp);
            }
        }

        double maxSpeed;
        double accel;
        double brake;
        double nearGain;
        switch (mode) {
            case COMBAT -> {
                maxSpeed = 820 * effort;
                accel = 6400 * effort;
                brake = 5200 * effort;
                nearGain = 22;
            }
            case FINE -> {
                maxSpeed = 280 * effort;
                accel = 2400 * effort;
                brake = 2200 * effort;
                nearGain = 14;
            }
            case SCAN -> {
                // Crossing back over an inspected sector can span 240 degrees.
                // Use a broader stroke so the next scan doesn't cut it short
                // before the opposite flank comes into view.
                double sweep = MathHelper.clamp((initialDist - 55) / 80, 0, 1);
                maxSpeed = (210 + 130 * sweep) * effort;
                accel = (1600 + 800 * sweep) * effort;
                brake = 1500 * effort;
                nearGain = 11;
            }
            default -> {
                maxSpeed = 380 * effort;
                accel = 3100 * effort;
                brake = 2700 * effort;
                nearGain = 16;
            }
        }

        if (initialDist > 10 && mode != Motor.LookMode.COMBAT) {
            double progress = MathHelper.clamp(1 - dist / initialDist, 0, 1);
            double pulse = Math.sin(progress * Math.PI);
            maxSpeed *= .5 + .5 * pulse;
            double bend = arc * pulse * Math.min(1, 45 / dist);
            double guideYaw = dy - dp * bend;
            dp += dy * bend;
            dy = guideYaw;
            dist = Math.hypot(dy, dp);
        }
        if (yawRate * dy < 0) yawRate = 0;
        if (pitchRate * dp < 0) pitchRate = 0;
        double dirY = dy / dist;
        double dirP = dp / dist;

        double react = brake * dt;
        double stopSpeed = Math.sqrt(react * react + 2 * brake * dist) - react;
        double speed = Math.min(maxSpeed, Math.min(dist * nearGain, stopSpeed));
        double dYawRate = dirY * speed - yawRate;
        double dPitchRate = dirP * speed - pitchRate;
        double delta = Math.hypot(dYawRate, dPitchRate);
        double limit = yawRate * dy + pitchRate * dp < 0 || speed < Math.hypot(yawRate, pitchRate) ? brake : accel;
        double fraction = delta > 1e-6 ? Math.min(1, limit * dt / delta) : 1;
        double nextYawRate = yawRate + dYawRate * fraction;
        double nextPitchRate = pitchRate + dPitchRate * fraction;
        yawStep = .5 * (yawRate + nextYawRate) * dt;
        pitchStep = .5 * (pitchRate + nextPitchRate) * dt;

        // Settle each axis independently. A large pitch error is not permission to
        // carry a previous turn through the new yaw (or orbit a placement point).
        if (dy == 0 || (dy > 0 ? yawStep >= dy : yawStep <= dy)) {
            yawStep = dy;
            nextYawRate = 0;
        }
        if (dp == 0 || (dp > 0 ? pitchStep >= dp : pitchStep <= dp)) {
            pitchStep = dp;
            nextPitchRate = 0;
        }
        yawRate = nextYawRate;
        pitchRate = nextPitchRate;
    }
}
