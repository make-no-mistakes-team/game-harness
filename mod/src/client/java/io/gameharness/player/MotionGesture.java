package io.gameharness.player;

import static io.gameharness.player.Frame.Mode.*;

/**
 * An aim request identifies a region to acquire. Sample a stroke toward it,
 * then let the view settle. Moving objects must leave the useful part of
 * the view before they earn a correction. Contact has a tighter tolerance.
 */
final class MotionGesture {
    record Delta(double yaw, double pitch) {
        static final Delta STILL = new Delta(0, 0);
    }
    private GazeProfile profile;
    private GazeProfile.Band band;
    private double startYaw,startPitch,arcYaw,arcPitch;

    void profile(GazeProfile value) { profile=value; clear(); }

    private Frame.Mode owner;
    private double endYaw, endPitch, speedYaw, speedPitch;
    private double elapsed, duration;
    private boolean turning;
    private double sampledYaw, previousStep;
    private int following = -1;
    private double sinceAcquire = Double.POSITIVE_INFINITY;

    void clear() {
        owner = null;
        following = -1;
        turning = false;
        speedYaw = speedPitch = 0;
        sinceAcquire = Double.POSITIVE_INFINITY;
    }

    static double wrap(double angle) {
        return angle - 360 * Math.floor((angle + 180) / 360);
    }

    private static double tolerance(Frame.Mode mode) {
        return switch (mode) {
            case FLIGHT -> 21;
            case DEFEND -> 13;
            case TRAVEL -> 9;
            case INSPECT -> 2.4;
            case MELEE -> 1.5;
            case INTERACT -> .26;
        };
    }

    void request(Frame.Mode mode, double yaw, double pitch, double desiredYaw, double desiredPitch) {
        double drift = wrap(desiredYaw - sampledYaw);
        sampledYaw = desiredYaw;
        if (mode == MELEE && owner == MELEE && drift * previousStep > 0 && Math.abs(drift) <= 16) {
            // Anticipate motion over the next short stroke only after
            // successive samples establish the same lateral direction.
            desiredYaw += Math.clamp(drift * 1.85, -16, 16);
        }
        previousStep = mode == MELEE && owner == MELEE ? drift : 0;
        double dy = wrap(desiredYaw - yaw);
        double dp = Math.clamp(desiredPitch,-90,90) - pitch;
        double distance = Math.hypot(dy,dp);
        double tolerance = tolerance(mode);
        boolean urgent = mode == DEFEND || mode == MELEE;
        if (owner == mode && (turning || mode == MELEE && sinceAcquire < .132)) {
            double change = Math.hypot(wrap(desiredYaw-endYaw), desiredPitch-endPitch);
            if (mode == MELEE && sinceAcquire < .132 && Math.abs(drift) <= 16
                    && Math.abs(desiredPitch-endPitch) < 12 && change < 35) return;
            // Keep the side of a committed rear turn through the yaw seam.
            if (change <= tolerance || (elapsed < .10 && change < 35 && !urgent)
                    || (mode == FLIGHT && elapsed < .20)) return;
        }
        owner = mode;
        if (distance <= tolerance) {
            turning = false;
            speedYaw = speedPitch = 0;
            return;
        }
        double residual = switch (mode) {
            case INTERACT -> 0;
            case MELEE -> .55;
            case TRAVEL -> 3;
            case DEFEND -> 5;
            case INSPECT -> 1.1;
            case FLIGHT -> 11;
        };
        double fraction = 1 - residual / distance;
        endYaw = yaw + dy*fraction;
        endPitch = pitch + dp*fraction;
        elapsed = 0;
        sinceAcquire = 0;
        // A broad look has a strong middle impulse. Keep the angular
        // acceleration continuous through modest course changes.
        band=profile==null || urgent ? null : profile.predict(dy,dp);
        if (band!=null) {
            startYaw=yaw;startPitch=pitch;arcYaw=endYaw-yaw;arcPitch=endPitch-pitch;
            duration=band.seconds()[1];
            // Cap acceleration indirectly by reserving enough time for
            // the learned peak under the actuator's angular speed limit.
            duration=Math.max(duration, distance/485);
        } else duration = (.074 + .028 * Math.sqrt(distance)) * (urgent ? .69 : mode == TRAVEL ? 1.08 : 1);
        turning = true;
    }

    Delta advance(double seconds, double yaw, double pitch) {
        sinceAcquire += seconds;
        if (!turning || seconds <= 0) return Delta.STILL;
        // A hitch must not release a whole stored turn in one render.
        double dt = Math.min(.045, seconds);
        elapsed += dt;
        if (band!=null) {
            double phase=Math.min(1,elapsed/duration);
            double forward=band.value(band.progress(),phase);
            double offset=band.value(band.bend(),phase)*(arcYaw<0?-1:1);
            double y=wrap(startYaw+arcYaw*forward-arcPitch*offset-yaw);
            double p=Math.clamp(startPitch+arcPitch*forward+arcYaw*offset,-90,90)-pitch;
            double gain=Math.min(1,Math.min(33,810*dt)/Math.max(1e-8,Math.hypot(y,p)));
            if (phase==1 && gain==1) {
                turning=false;
                speedYaw=speedPitch=0;
            }
            return new Delta(y*gain,p*gain);
        }
        double dy = wrap(endYaw-yaw), dp = endPitch-pitch;
        double left = Math.hypot(dy,dp);
        if (left < .105) {
            turning = false;
            speedYaw = speedPitch = 0;
            return Delta.STILL;
        }
        boolean urgent = owner == DEFEND || owner == MELEE;
        double peak = urgent ? 1040 : 780;
        double acceleration = urgent ? 14500 : 8300;
        double speed = Math.min(peak, Math.min(
            Math.sqrt(1.55 * acceleration * left),
            1.65 * left / Math.max(dt, duration - elapsed)));
        double vy = speed*dy/left, vp = speed*dp/left;
        double shift = Math.hypot(vy-speedYaw, vp-speedPitch);
        double scale = shift <= acceleration*dt ? 1 : acceleration*dt/shift;
        speedYaw += (vy-speedYaw)*scale;
        speedPitch += (vp-speedPitch)*scale;
        double y = speedYaw*dt, p = speedPitch*dt;
        if ((y*dy+p*dp) >= left*left) {
            turning = false;
            speedYaw = speedPitch = 0;
            return new Delta(dy,dp);
        }
        return new Delta(y,p);
    }

    void target(Scene scene, Frame frame) {
        var point = frame.gaze();
        if (point == null) {
            clear();
            return;
        }
        if (frame.mode() == MELEE && frame.entity() != following) {
            clear();
            following = frame.entity();
        }
        var from = scene.eye();
        double run = from.horizontal(point);
        double yaw = run < .05 ? scene.yaw() : Math.toDegrees(Math.atan2(from.x()-point.x(),point.z()-from.z()));
        // For travel, adjacent step centers indicate course rather than
        // a reason to stare at the feet. Preserve explicit work gaze.
        double pitch = frame.mode() == TRAVEL
            ? 9 + Math.clamp((scene.feet().y()-point.y())*4,-12,12)
            : Math.toDegrees(Math.atan2(from.y()-point.y(),run));
        request(frame.mode(),scene.yaw(),scene.pitch(),yaw,pitch);
    }
}
