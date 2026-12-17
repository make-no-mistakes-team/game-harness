package io.gameharness.survival;

import net.minecraft.util.math.MathHelper;

/** Angular velocity is carried between frames, including a change of target mid-turn. */
final class CameraMotion {
    private double yawRate;
    private double pitchRate;
    double yawStep;
    double pitchStep;

    void damp(double factor) {
        yawRate *= factor;
        pitchRate *= factor;
    }

    void step(double dy, double dp, double dt, Motor.LookMode mode, double effort, double initialDist, double arc) {
        double dist = Math.hypot(dy, dp);
        if (dist < .08 && Math.hypot(yawRate, pitchRate) < 1.5) {
            yawRate = pitchRate = yawStep = pitchStep = 0;
            return;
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
                maxSpeed = 210 * effort;
                accel = 1600 * effort;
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

        double dirY = dist > 1e-6 ? dy / dist : 0;
        double dirP = dist > 1e-6 ? dp / dist : 0;
        if (initialDist > 10 && dist > 3 && mode != Motor.LookMode.FINE) {
            // Curve a turn, not a vertical sweep between blocks in the same column.
            double progress = MathHelper.clamp(1 - dist / initialDist, 0, 1);
            double perp = arc * Math.sin(progress * Math.PI) * Math.abs(dirY);
            double nx = dirY - dirP * perp;
            double np = dirP + dirY * perp;
            double length = Math.hypot(nx, np);
            dirY = nx / length;
            dirP = np / length;
        }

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
        if ((mode == Motor.LookMode.FINE || dist < 3) && (dp == 0 || (dp > 0 ? pitchStep >= dp : pitchStep <= dp))) {
            pitchStep = dp;
            nextPitchRate = 0;
        }
        yawRate = nextYawRate;
        pitchRate = nextPitchRate;
    }
}
