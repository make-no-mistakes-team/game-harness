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
    private final Attention attention=new Attention();
    private GazeProfile profile;
    private GazeProfile.Band band;
    private double startYaw,startPitch,arcYaw,arcPitch;

    void profile(GazeProfile value) { profile=value; clear(); }

    private Frame.Mode owner;
    private double endYaw, endPitch, speedYaw, speedPitch;
    private double elapsed, duration;
    private boolean turning;
    private double sampledYaw, previousStep;
    private Cell approaching;
    private int following = -1;
    private double sinceAcquire = Double.POSITIVE_INFINITY;

    void clear() {
        attention.clear();
        approaching=null;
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
        if ((mode==INSPECT || mode==TRAVEL) && (owner==TRAVEL || owner==INSPECT)
                && turning && elapsed<duration*.8 && Math.abs(dp)<60) return;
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
        if (!urgent && mode!=FLIGHT) {
            startYaw=yaw;startPitch=pitch;arcYaw=endYaw-yaw;arcPitch=endPitch-pitch;
            // The median duration for an isolated flick was too abrupt for
            // linked travel and acquisition. Use the measured slower band.
            double observed=band==null ? .13+.021*Math.sqrt(distance) : band.seconds()[2];
            duration=Math.max(observed,.19+distance/355);
            if(mode==TRAVEL || mode==INSPECT)duration=Math.max(duration,.25+distance/360);
        } else duration = (.074 + .028 * Math.sqrt(distance)) * (urgent ? .69 : mode == TRAVEL ? 1.08 : 1);
        turning = true;
    }

    Delta advance(double seconds, double yaw, double pitch) {
        sinceAcquire += seconds;
        if (!turning || seconds <= 0) return Delta.STILL;
        // A hitch must not release a whole stored turn in one render.
        double dt = Math.min(.045, seconds);
        elapsed += dt;
        if (owner==INTERACT || owner==TRAVEL || owner==INSPECT) {
            double u=Math.min(1,elapsed/duration);
            // Blend the learned velocity profile with a zero-velocity
            // endpoint envelope. Preserve its signed lateral curvature.
            double phase=u*u*(3-2*u);
            double forward=band==null ? phase : .7*phase+.3*band.value(band.progress(),phase);
            double offset=band==null ? 0 : band.value(band.bend(),phase)*(arcYaw<0?-1:1);
            double y=wrap(startYaw+arcYaw*forward-arcPitch*offset-yaw);
            double p=Math.clamp(startPitch+arcPitch*forward+arcYaw*offset,-90,90)-pitch;
            double left=Math.hypot(y,p);
            double remaining=Math.hypot(wrap(endYaw-yaw),endPitch-pitch);
            double acceleration=3300;
            double speed=Math.min(390,Math.min(Math.sqrt(1.45*acceleration*remaining),left/dt));
            double gain=speed/Math.max(1e-8,left);
            double vy=y*gain, vp=p*gain;
            double correction=Math.hypot(vy-speedYaw,vp-speedPitch);
            double response=Math.min(1,acceleration*dt/Math.max(.00001,correction));
            speedYaw+=(vy-speedYaw)*response;
            speedPitch+=(vp-speedPitch)*response;
            if(u==1 && left<=Math.max(.09,Math.hypot(speedYaw,speedPitch)*dt)) {
                turning=false;speedYaw=speedPitch=0;
                return new Delta(y,p);
            }
            return new Delta(speedYaw*dt,speedPitch*dt);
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
        boolean cut=frame.mode()==INTERACT && frame.action()==Frame.Action.MINE;
        // Entering a large face is not a request to stop instantly.
        // Settle the approach already in flight, then keep the acquired
        // point. A different face, hazard or interruption still preempts.
        if(cut && turning && approaching!=null && approaching.equals(frame.block())
                && approaching.equals(scene.hit()))return;
        approaching=cut ? frame.block() : null;
        var aim=attention.choose(scene,frame);
        request(frame.mode(),scene.yaw(),scene.pitch(),aim.yaw(),aim.pitch());
    }
}
