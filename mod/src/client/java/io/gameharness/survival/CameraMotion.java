package io.gameharness.survival;

import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/** Angular velocity is carried between frames, including a change of target mid-turn. */
final class CameraMotion {
    static final double FINE_TOLERANCE = .045;
    private double yawRate;
    private double turnArc;
    private double pitchRate;
    double yawStep;
    double pitchStep;
    private Vec3d stance;
    private float originYaw;
    private int turnTick = -10;
    private int turnSince;
    private float turnBearing;
    private Vec3d fixation;
    private Vec3d coursePosition;
    private float courseYaw, coursePitch;
    private int courseTick = -10, proposalTick = -10, inspectionTick = -10;
    private float proposalYaw, inspectionYaw, inspectionPitch, inspectionBearing;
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
    private boolean lateFrame;
    private boolean safety;
    private GuardLook guardLook;
    private int challengeId = -1, challengedAt;
    private Vec3d sighting;

    Motor.LookMode mode() { return mode; }
    boolean travel() { return travel; }

    void reset() {
        stance = null;
        turnTick = -10;
        stop();
    }

    void stop() {
        stroke.forgetPace();
        lateFrame = false;
        active = false;
        guardLook = null;
        challengeId = -1;
        fixation = coursePosition = null;
        courseTick = proposalTick = inspectionTick = -10;
        atRest = true;
        yawRate = pitchRate = yawStep = pitchStep = 0;
    }

    // A series of one-block waypoints can make one sustained turn. The
    // short tail of a step may preserve an existing look, never start one.
    boolean followCourse(Vec3d pos, float yaw, float pitch, float bearing, float grade, double distance,
                         boolean work, int tick, long sample) {
        if (distance < .85) {
            if (work || working || !active || !travel || fixation == null || coursePosition == null
                    || tick - courseTick != 1 || Math.abs(MathHelper.wrapDegrees(bearing - courseYaw)) > 28
                    || Math.abs(grade - coursePitch) > 10) return false;
            if (!advancing(pos, bearing, .035)) return false;
            if (turnTick == tick - 1 && Math.abs(MathHelper.wrapDegrees(bearing - turnBearing)) < 35)
                turnTick = tick;
            courseTick = tick;
            travelYaw = targetYaw;
            travelPitch = targetPitch;
        } else {
            // A new full request may confirm the same return after a brief
            // gap. Use displacement only, never replay the suspended stroke.
            if (!active && !work && coursePosition != null && tick - turnTick <= 4 && tick > turnTick
                    && Math.abs(pos.y - coursePosition.y) <= .55
                    && Math.abs(MathHelper.wrapDegrees(bearing - turnBearing)) < 28
                    && advancing(pos, bearing, .18)) turnTick = tick;
            focusTravel(pos, yaw, bearing, grade, distance, tick, sample);
            if (!work) resumeCourse(yaw, pitch, tick);
        }
        coursePosition = pos;
        return true;
    }

    private boolean advancing(Vec3d pos, float bearing, double minimum) {
        double angle = Math.toRadians(bearing);
        double dx = pos.x - coursePosition.x, dz = pos.z - coursePosition.z;
        double along = dz * Math.cos(angle) - dx * Math.sin(angle);
        return along >= minimum && along * along >= .5 * (dx * dx + dz * dz);
    }

    // Sample a point in the lane on a change of course or vantage, not every
    // frame, tick or grid crossing. Small foot corrections don't move the gaze.
    void focusTravel(Vec3d pos, float yaw, float bearing, float pitch, double distance, int tick, long sample) {
        double turn = Math.abs(MathHelper.wrapDegrees(bearing - courseYaw));
        var path = fixation == null ? Vec3d.ZERO : pos.subtract(fixation);
        boolean advanced = fixation != null && path.horizontalLengthSquared() >= span * span;
        // A single short steering correction can be a sidestep. A sustained
        // change, a new vantage or an exposed landing can justify looking away.
        if (fixation != null && !advanced && turn > 58 && pitch < 25
                && Math.abs(MathHelper.wrapDegrees(bearing - yaw)) <= 75) {
            boolean confirmed = tick - proposalTick == 1
                && Math.abs(MathHelper.wrapDegrees(bearing - proposalYaw)) < 22;
            proposalTick = tick;
            proposalYaw = bearing;
            if (!confirmed) {
                travelYaw = travelYaw(yaw, courseYaw + side, distance, tick);
                travelPitch = coursePitch + elevation;
                return;
            }
        }
        if (fixation == null || advanced || turn > 58 || pitch > 25 && coursePitch < 17) {
            // On a short plan the next key can point straight across the
            // route. Keep looking along the ground actually traversed while
            // that step still fits a forward or diagonal stride.
            if (advanced) {
                float traveled = (float) Math.toDegrees(Math.atan2(-path.x, path.z));
                float correction = MathHelper.wrapDegrees(bearing - traveled);
                if (Math.abs(correction) < 70) bearing = traveled + .27f * correction;
            } else if (fixation == null && Math.abs(MathHelper.wrapDegrees(bearing - yaw)) <= 48) {
                bearing = yaw + .20f * MathHelper.wrapDegrees(bearing - yaw);
            }
            fixation = pos;
            span = 2.4 + (sample & 255) * .012;
            side = (float) (((sample >>> 8 & 255) - 127.5) * .033);
            elevation = (float) (((sample >>> 16 & 255) - 127.5) * .038);
            courseYaw = bearing;
            coursePitch = pitch;
        }
        // Lift the view for a riser without losing a downward edge check.
        boolean climb = pitch < 4 && coursePitch > 7 && coursePitch < 17;
        if (climb || pitch >= 25 || Math.abs(pitch - coursePitch) > 19) coursePitch = pitch;
        travelYaw = travelYaw(yaw, courseYaw + side, distance, tick);
        travelPitch = coursePitch + elevation;
    }

    // Only a coarse course look uses this handoff. A landing, work face,
    // clutch or attack has its own bearing and takes over immediately.
    void resumeCourse(float yaw, float pitch, int tick) {
        boolean leavingInspection = tick - inspectionTick == 1;
        boolean leavingLook = active && !travel && !working && mode == Motor.LookMode.NORMAL;
        if ((leavingInspection || leavingLook) && travelPitch < 25) {
            // The inspected ground may already be visible from the new lane.
            // Keep the achieved angle inside that lane until the next vantage.
            if (Math.abs(MathHelper.wrapDegrees(travelYaw - yaw)) < 14) {
                travelYaw = yaw;
                courseYaw = yaw - side;
            }
            travelPitch = MathHelper.clamp(pitch, travelPitch - 9, Math.min(24, travelPitch + 12));
            coursePitch = travelPitch - elevation;
        } else if (active && travel && tick - courseTick == 1 && travelPitch < 25
                && Math.abs(MathHelper.wrapDegrees(travelYaw - targetYaw)) < 2.5
                && Math.abs(travelPitch - targetPitch) < 2) {
            travelYaw = targetYaw;
            travelPitch = targetPitch;
        }
        courseTick = tick;
    }

    // Aim the lower part of the sight fan at questionable footing. If it
    // remains unresolved after that first look, center the actual point.
    void inspectFooting(float yaw, float pitch, float bearing, float down, int tick) {
        boolean repeated = tick - inspectionTick == 1
            && Math.abs(MathHelper.wrapDegrees(inspectionBearing - bearing)) < 24;
        if (!repeated) {
            float turn = MathHelper.wrapDegrees(bearing - yaw);
            float shift = Math.min(42, Math.max(0, Math.abs(turn) - 24));
            inspectionYaw = yaw + Math.copySign(shift, turn);
            inspectionPitch = MathHelper.clamp(pitch, down - 26, down + 26);
        } else if (Math.abs(MathHelper.wrapDegrees(inspectionYaw - yaw)) < 4
                && Math.abs(inspectionPitch - pitch) < 4) {
            inspectionYaw = bearing;
            inspectionPitch = down;
        }
        inspectionTick = tick;
        inspectionBearing = bearing;
        fixation = null;
        travelYaw = inspectionYaw;
        travelPitch = inspectionPitch;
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
        // A pitch-only check must not unwind a turn made for an earlier task.
        if (Math.abs(MathHelper.wrapDegrees(bearing - current)) <= .35f) return current;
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
        // A small target update can cross the rear seam before the first
        // sweep has built up speed. Keep the chosen shoulder while both
        // arcs are comparable. A real change of objective still wins.
        if (active && !atRest && Math.abs(delta) >= 165
                && Math.abs(MathHelper.wrapDegrees(target - targetYaw)) <= 14) {
            return turnArc * delta < 0 ? delta - Math.copySign(360, delta) : delta;
        }
        float turned = current - originYaw;
        // Near a half-turn either arc is comparable. Prefer to retrace a
        // recent large turn rather than spin onward across the wrap seam.
        if (Math.abs(delta) >= 165 && Math.abs(turned) > 75 && turned * delta > 0) {
            return delta - Math.copySign(360, delta);
        }
        return delta;
    }

    record GuardLook(float yaw, float pitch, boolean urgent) {}

    // Complete a guard correction once, even if its first frame happens to
    // enter the cone. A changed firing line can interrupt it immediately.
    GuardLook guard(float yaw, float pitch, Vec3d direction, double cone, boolean recent) {
        double flat = direction.horizontalLength();
        double bearing = flat < .08 ? yaw : Math.toDegrees(Math.atan2(-direction.x, direction.z));
        double elevation = Math.clamp(-Math.toDegrees(Math.atan2(direction.y, flat)), -22, 26);
        double turn = MathHelper.wrapDegrees(bearing - yaw);
        double lift = elevation - pitch;
        double error = Math.hypot(turn, .6 * lift);
        boolean continuing = active && !travel && guardLook != null
            && targetYaw == guardLook.yaw() && targetPitch == guardLook.pitch();
        double shift = MathHelper.wrapDegrees(bearing - targetYaw);
        double miss = Math.hypot(shift, .6 * (elevation - targetPitch));
        if (continuing && miss < cone) return null;
        if (error < cone || recent && Math.abs(turn) < 45 && error < 2 * cone) {
            // A source crossing the view can move past the destination
            // while the same sweep is still improving the firing angle.
            if (!continuing || miss > error) stop();
            return null;
        }
        // Leave some space on the approach side. When the source crosses
        // the guard arc, look a little ahead of it on the next correction.
        boolean crossing = continuing && recent && shift * turn > 0 && Math.abs(turn) < 45;
        double portion = 1 + (crossing ? .5 : -.45) * cone / error;
        guardLook = new GuardLook((float) (yaw + portion * turn),
            (float) Math.clamp(pitch + portion * lift, -24, 28), Math.abs(turn) > 50);
        return guardLook;
    }

    void interrupt(Motor.EntityView view) {
        stop();
        turnTick = -10;
        view.clear();
    }

    // Reissuing the same intent at tick rate must not restart a stroke or
    // erase its braking phase. An action taking over a preview always does.
    void aim(float yaw, float pitch, float targetYaw, float targetPitch, Motor.LookMode mode,
             boolean travel, int tick, long sample) {
        aim(yaw, pitch, targetYaw, targetPitch, mode, travel, false, tick, sample);
    }

    void aim(float yaw, float pitch, float targetYaw, float targetPitch, Motor.LookMode mode,
             boolean travel, boolean working, int tick, long sample) {
        aim(yaw, pitch, targetYaw, targetPitch, mode, travel, working, false, tick, sample);
    }

    void aim(float yaw, float pitch, float targetYaw, float targetPitch, Motor.LookMode mode,
             boolean travel, boolean working, boolean safety, int tick, long sample) {
        challengeId = -1;
        boolean reset = !active || this.mode != mode || this.travel != travel || this.working != working;
        reset |= safety && !this.safety;
        this.safety = safety;
        if (!travel) {
            fixation = coursePosition = null;
            proposalTick = -10;
        }
        this.working = working;
        double dy = yawError(yaw, targetYaw);
        turnArc = dy;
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

    // Measure the gaze window as a chord between unit rays. A bystander
    // can narrow the usable part even when the central ray is clear.
    static double gazeWindow(Vec3d relative) {
        return Math.sqrt(.05 / Math.max(.1, relative.length()));
    }

    static double clearance(Vec3d direction, Vec3d bystander) {
        return direction.distanceTo(bystander.normalize()) - gazeWindow(bystander);
    }

    void avoidGaze(Vec3d bystander) {
        if (active && challengeId != -1 && clearance(Vec3d.fromPolar(targetPitch, targetYaw), bystander) <= 0) stop();
    }

    void challenge(int id, int tick, float yaw, float pitch, Vec3d direction, double room, long sample) {
        if (room <= 0 || direction.lengthSquared() < .01) {
            stop();
            return;
        }
        Vec3d current = Vec3d.fromPolar(pitch, yaw);
        boolean same = challengeId == id && tick >= aimTick && tick - aimTick <= 1;
        if (current.distanceTo(direction) <= .9 * room) {
            stop();
            sighting = direction;
            challengeId = id;
            aimTick = tick;
            return;
        }
        if (same && active && (tick - challengedAt < 4
                || Vec3d.fromPolar(targetPitch, targetYaw).distanceTo(direction) < .8 * room)) {
            aimTick = tick;
            return;
        }
        double dy = MathHelper.wrapDegrees(Math.toDegrees(Math.atan2(-direction.x, direction.z)) - yaw);
        double dp = -Math.toDegrees(Math.atan2(direction.y, direction.horizontalLength())) - pitch;
        double width = Math.toDegrees(room);
        // Favor the far side if the target crosses away from the hand.
        // Recheck the live gaze before another correction, never chase a pixel.
        boolean crossing = same && direction.distanceTo(sighting) > .08 * room
            && direction.subtract(sighting).dotProduct(direction.subtract(current)) > 0;
        double portion = 1 + (crossing ? .54 : -.5) * width / Math.hypot(dy, dp);
        double step = .3 * width;
        float toYaw = yaw + (float) (step * Math.rint(dy * portion / step));
        float toPitch = Math.clamp(pitch + (float) (step * Math.rint(dp * portion / step)), -89.5f, 89.5f);
        aim(yaw, pitch, toYaw, toPitch, Motor.LookMode.FINE, false, tick, sample);
        sighting = direction;
        challengeId = id;
        challengedAt = tick;
    }

    void releaseUnclaimedTravel(int tick) {
        if (!active || aimTick == tick || !travel && challengeId == -1) return;
        Vec3d prior = travel && !working && !safety && courseTick == aimTick && turnTick == aimTick
            ? coursePosition : null;
        stop();
        coursePosition = prior;
    }

    void begin(double dy, double dp, Motor.LookMode mode, long sample, boolean travel) {
        this.mode = mode;
        this.travel = travel;
        gesture = sample;
        atRest = false;
        tolerance = travel ? .65 + (sample >>> 16 & 255) * .004
            : mode == Motor.LookMode.SCAN ? .35 : FINE_TOLERANCE;
        stroke.begin(dy, dp, yawRate, pitchRate, mode, travel, working, sample, tolerance, paced());
    }

    private boolean paced() {
        return !safety && !working && (mode == Motor.LookMode.NORMAL || mode == Motor.LookMode.SCAN);
    }

    void step(double dy, double dp, double interval) {
        double dt = Math.clamp(interval, .001, .05);
        // A paused render or a GUI can leave the old velocity stale.
        // Resume an ordinary look gently from the current view. An urgent
        // rescue or precision interaction still gets its full frame.
        if (interval > .1 && !lateFrame && paced()) {
            stroke.resume();
            dt = .025;
        }
        lateFrame = interval > .1;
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
