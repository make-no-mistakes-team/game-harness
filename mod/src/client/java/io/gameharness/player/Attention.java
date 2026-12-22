package io.gameharness.player;

import static io.gameharness.player.Frame.Mode.*;

/**
 * World travel supplies a course, inspection a region, and a physical
 * interaction a hittable face. Only the last may demand precise contact.
 * Motion can continue while a small directional change is being evaluated.
 */
final class Attention {
    record Aim(double yaw,double pitch) {}
    private Frame.Mode owner;
    private double course, desiredPitch;
    private int established, lastTick;
    private double pending, unwrapped;
    private int inspecting;
    private Cell working;
    private Point contact;

    void clear() { owner=null; working=null; contact=null; }

    private static double delta(double angle) {return MotionGesture.wrap(angle);}
    private static double bearing(Point from,Point point,double fallback) {
        return from.horizontal(point)<.05 ? fallback
            : Math.toDegrees(Math.atan2(from.x()-point.x(),point.z()-from.z()));
    }
    private static double elevation(Point from,Point point) {
        return Math.toDegrees(Math.atan2(from.y()-point.y(),from.horizontal(point)));
    }

    /** Aim through the nearest useful interior of a face. Once acquired,
     * keep that point through the cut. Centering again gains nothing. */
    private Point acquire(Scene s,Cell block) {
        Point eye=s.eye(), middle=block.center();
        double yaw=Math.toRadians(s.yaw()),pitch=Math.toRadians(s.pitch());
        double x=-Math.sin(yaw)*Math.cos(pitch),y=-Math.sin(pitch),z=Math.cos(yaw)*Math.cos(pitch);
        double t=Math.max(0,(middle.x()-eye.x())*x+(middle.y()-eye.y())*y+(middle.z()-eye.z())*z);
        return new Point(Math.clamp(eye.x()+x*t,block.x()+.21,block.x()+.79),
            Math.clamp(eye.y()+y*t,block.y()+.21,block.y()+.79),
            Math.clamp(eye.z()+z*t,block.z()+.21,block.z()+.79));
    }

    Aim choose(Scene s,Frame f) {
        var mode=f.mode();
        var point=f.gaze();
        var eye=s.eye();
        if(point==null){clear();return null;}
        int now=s.tick();
        if(now<=lastTick || now-lastTick>3)clear();
        lastTick=now;
        if(mode==INTERACT && f.action()==Frame.Action.MINE && f.block()!=null) {
            if(!f.block().equals(working)) {
                working=f.block();
                contact=point.equals(working.center()) ? acquire(s,working) : point;
                established=now;
            }
            if(s.hit()!=null && s.hit().equals(working)) {
                owner=INTERACT;
                return new Aim(s.yaw(),s.pitch());
            }
            // An edge can be occluded. Recover a second, deeper ray only
            // when the first contact actually failed.
            point=now-established<18 ? contact : point;
        } else working=null;
        double target=bearing(eye,point,s.yaw());
        double pitch=elevation(eye,point);
        if(mode==TRAVEL || mode==INSPECT) {
            if(owner!=TRAVEL && owner!=INSPECT) {
                course=s.yaw();desiredPitch=s.pitch();established=now;
                pending=course;unwrapped=course;inspecting=0;
            }
            // Keep a heading through arbitrary changes of local grid edge.
            // A genuine bend persists and moves the intended horizon.
            if(mode==TRAVEL) {
                inspecting=0;
                double d=delta(target-pending);
                if(Math.abs(d)>40) {pending=target;established=now;}
                else pending+=d*.2;
                double change=delta(pending-course);
                if(now-established>=6 && Math.abs(change)>19) course+=change*.27;
                double horizon=Math.clamp(12+(s.feet().y()-point.y()+1.1)*3,5,21);
                if(Math.abs(horizon-desiredPitch)>5)desiredPitch+=Math.clamp(horizon-desiredPitch,-4,4);
            } else {
                // A look puts the question inside a usable part of the
                // viewport. It need not align the crosshair to a voxel.
                // Short interruptions during travel often concern a
                // single missing floor sample. Let the moving viewport
                // resolve those before interrupting an established course.
                if(++inspecting>=4 || owner==null || owner!=TRAVEL && owner!=INSPECT) {
                    double gap=delta(target-course);
                    if(Math.abs(gap)>28)course+=gap-Math.copySign(18,gap);
                    double rise=pitch-desiredPitch;
                    if(Math.abs(rise)>20)desiredPitch+=rise-Math.copySign(18,rise);
                    pending=course;established=now;
                }
            }
            unwrapped+=delta(course-unwrapped);
            owner=mode;
            return new Aim(unwrapped,desiredPitch);
        }
        owner=mode;
        return new Aim(target,pitch);
    }
}
