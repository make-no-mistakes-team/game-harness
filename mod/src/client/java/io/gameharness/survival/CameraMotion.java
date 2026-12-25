package io.gameharness.survival;

import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/** Angular velocity is carried between frames, including a change of target mid-turn. */
final class CameraMotion {
    static final double FINE_TOLERANCE = .045;
    private double yawRate;
    private double pitchRate;
    double yawStep;
    double pitchStep;
    private Vec3d stance;
    private float originYaw;
    private int turnTick = -10;
    private int turnSince;
    private float turnBearing;
    private int lastLargeTurnTick = -100;
    private float lastLargeTurnSign;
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
    private final ViewStroke stroke = new ViewStroke();
    private double tolerance;
    private long gesture;
    private boolean atRest;
    private boolean working;

    Motor.LookMode mode() { return mode; }
    boolean travel() { return travel; }

    void reset() {
        stance = null;
        turnTick = -10;
        lastLargeTurnTick = -100;
        lastLargeTurnSign = 0;
        stop();
    }

    void stop() {
        stroke.forgetPace();
        active = false;
        fixation = null;
        atRest = true;
        yawRate = pitchRate = yawStep = pitchStep = 0;
    }

    // Sample a point in the lane on a change of course or vantage, not every
    // frame, tick or grid crossing. Small foot corrections don't move the gaze.
    void focusTravel(Vec3d pos, float yaw, float bearing, float pitch, double distance, int tick, long sample) {
        double turn = Math.abs(MathHelper.wrapDegrees(bearing - courseYaw));
        var path = fixation == null ? Vec3d.ZERO : pos.subtract(fixation);
        boolean advanced = fixation != null && path.horizontalLengthSquared() >= span * span;
        if (fixation == null || advanced || turn > 58 || pitch > 34 && coursePitch < 20) {
            boolean first = fixation == null;
            // On a short plan the next key can point straight across the
            // route. Keep looking along the ground actually traversed while
            // that step still fits a forward or diagonal stride.
            if (advanced) {
                float traveled = (float) Math.toDegrees(Math.atan2(-path.x, path.z));
                float correction = MathHelper.wrapDegrees(bearing - traveled);
                if (Math.abs(correction) < 70) bearing = traveled + .27f * correction;
            } else if (first && Math.abs(MathHelper.wrapDegrees(bearing - yaw)) <= 48) {
                bearing = yaw + .20f * MathHelper.wrapDegrees(bearing - yaw);
            }
            fixation = pos;
            span = 2.4 + (sample & 255) * .012;
            side = (float) (((sample >>> 8 & 255) - 127.5) * .033);
            elevation = (float) (((sample >>> 16 & 255) - 127.5) * .038);
            courseYaw = bearing;
            coursePitch = first || pitch >= 36 ? pitch : coursePitch + .35f * (pitch - coursePitch);
        }
        if (pitch >= 36) coursePitch = pitch;
        else if (Math.abs(pitch - coursePitch) > 20) coursePitch = coursePitch + .35f * (pitch - coursePitch);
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
        boolean quickReversal = Math.abs(delta) > 65
            && lastLargeTurnSign != 0 && Math.signum(delta) != lastLargeTurnSign
            && tick - lastLargeTurnTick <= 14;
        if (Math.abs(delta) > 75 || quickReversal) {
            // Strafe immediately. Turn our back on a shield target, passage, or
            // immediate back-and-forth flip only once the new course survives.
            if (tick - turnTick > 1 || Math.abs(MathHelper.wrapDegrees(bearing - turnBearing)) > 35) {
                turnSince = tick;
                turnBearing = bearing;
            }
            turnTick = tick;
            if (tick - turnSince < (quickReversal ? 6 : 3)) return current;
        }
        if (Math.abs(delta) > 55) {
            lastLargeTurnTick = tick;
            lastLargeTurnSign = Math.signum(delta);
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
        stroke.forgetPace();
        yawRate *= factor;
        pitchRate *= factor;
    }

    // Reissuing the same intent at tick rate must not restart a stroke or
    // erase its braking phase. An action taking over a preview always does.
    void aim(float yaw, float pitch, float targetYaw, float targetPitch, Motor.LookMode mode,
             boolean travel, int tick, long sample) {
        aim(yaw, pitch, targetYaw, targetPitch, mode, travel, false, tick, sample);
    }

    void aim(float yaw, float pitch, float targetYaw, float targetPitch, Motor.LookMode mode,
             boolean travel, boolean working, int tick, long sample) {
        boolean reset = !active || this.mode != mode || this.travel != travel || this.working != working;
        this.working = working;
        double dy = yawError(yaw, targetYaw);
        double dp = targetPitch - pitch;
        double shift = MathHelper.wrapDegrees(targetYaw - this.targetYaw);
        double lift = targetPitch - this.targetPitch;
        if (reset || (shift != 0 || lift != 0) && (atRest
                || !stroke.retarget(dy, dp, shift, lift, tick - aimTick == 1))) {
            begin(dy, dp, mode, sample, travel);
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
        this.travel = travel;
        gesture = sample;
        atRest = false;
        tolerance = travel ? .65 + (sample >>> 16 & 255) * .004
            : mode == Motor.LookMode.SCAN ? .35 : FINE_TOLERANCE;
        stroke.begin(dy, dp, yawRate, pitchRate, mode, travel, working, sample);
    }

    void step(double dy, double dp, double dt) {
        if (Math.hypot(dy, dp) <= tolerance) {
            stroke.idle(dt);
            atRest = true;
            yawRate = pitchRate = yawStep = pitchStep = 0;
            return;
        }
        if (atRest || stroke.ended()) begin(dy, dp, mode, gesture, travel);
        stroke.advance(this, dy, dp, dt);
        yawRate = yawStep / dt;
        pitchRate = pitchStep / dt;
    }
}
