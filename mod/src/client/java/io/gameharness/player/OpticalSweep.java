package io.gameharness.player;

/** First-person pinhole projection and voxel traversal. A lens point
 * (u,v) is relative to the centre, with positive v going down. */
final class OpticalSweep {
    interface Beam {
        // False stops the beam, including at the first unavailable chunk.
        boolean through(int x, int y, int z);
    }

    private final Point eye;
    private final double sy, cy, sp, cp, halfWidth, halfHeight;
    private final double range;

    OpticalSweep(Point eye, double yaw, double pitch, double verticalDegrees, double aspect, double range) {
        this.eye = eye;
        this.range = range;
        sy = Math.sin(Math.toRadians(yaw));
        cy = Math.cos(Math.toRadians(yaw));
        sp = Math.sin(Math.toRadians(pitch));
        cp = Math.cos(Math.toRadians(pitch));
        halfHeight = Math.tan(Math.toRadians(verticalDegrees * .5));
        halfWidth = halfHeight * aspect;
    }

    boolean contains(Point p) {
        double x = p.x() - eye.x(), y = p.y() - eye.y(), z = p.z() - eye.z();
        double forward = z * cy - x * sy;
        double depth = forward * cp - y * sp;
        return depth > .05 && x*x + y*y + z*z <= range * range + 1e-8
            && Math.abs(x * cy + z * sy) <= depth * halfWidth
            && Math.abs(forward * sp + y * cp) <= depth * halfHeight;
    }

    Point end(double u, double v, double length) {
        double a = u * halfWidth, b = v * halfHeight;
        double k = Math.min(range, length) / Math.sqrt(1 + a*a + b*b);
        double h = cp - b * sp;
        return eye.plus(k * (-sy * h - cy * a), k * (-sp - b * cp), k * (cy * h - sy * a));
    }

    void scan(int tick, java.util.function.Consumer<Point> rays) {
        // Fixed near-aim rays, alternating floor/clearance samples
        // and a sparse rotating horizon. Every ray stops at an outline.
        rays.accept(end(0,0,20));
        for (int row = -3; row <= 3; row++) {
            double offset = Math.floorMod(tick * 3 + row, 5) * .04;
            for (int i = -4; i <= 4; i++)
                rays.accept(end(i * .22 + offset - .08, row * .30 + (row < 0 ? -.04 : .04) + Math.floorMod(tick,5) * .01, row >= 2 ? 10 : 15));
        }
        // Walking normally pitches the centre of the view down. A
        // screen-centred fan can then miss the entire opposite bank.
        // Interleave world-relative elevations, clipped to this frame's
        // actual projection. No ray can penetrate the first opaque hit.
        if(range>=24) {
            double length=Math.min(144,range-.01);
            // Sample the full depth of the visible frame too. The
            // horizon band misses valleys when walking on a ridge.
            // Stagger a regular grid so neighboring frames refine it.
            for(int j=0;j<7;j++)for(int i=0;i<9;i++) {
                double u=(i+(Math.floorMod(3*tick+2*j,11)+.5)/11)*2/9-1;
                double v=(j+(Math.floorMod(5*tick+3*i,13)+.5)/13)*2/7-1;
                rays.accept(end(u,v,length));
            }
            double[] grades={.02,-.012,.034,.008,.057,-.045,.098,-.11};
            for(int j=0;j<24;j++) {
                double offset=(j+(Math.floorMod(tick*7,23)+.5)/23.)/12.-1;
                double lateral=offset*halfWidth;
                double grade=grades[Math.floorMod(tick+j*3,grades.length)];
                double d=length/Math.sqrt(1+lateral*lateral+grade*grade);
                var sample=eye.plus(d*(-sy-cy*lateral),grade*d,d*(cy-sy*lateral));
                if(contains(sample))rays.accept(sample);
            }
        }
    }

    /** A route may ask a question without commandeering the view.
     * Sample the projected surroundings with the same depth and
     * occlusion rules as ordinary rays. Never pivot the camera here. */
    void examine(Cell at,java.util.function.Consumer<Point> rays) {
        if(at==null)return;
        var center=at.center();
        if(eye.distance(center)>12)return;
        if(eye.y()>center.y()+1.5) {
            // Trace to points just inside the upper surface. The centre
            // ray can be occluded by an adjacent block at a high angle.
            for(double x:new double[]{-.31,.31})for(double z:new double[]{-.31,.31}) {
                Point corner=center.plus(x,.47,z);
                if(contains(corner))rays.accept(corner);
            }
        }
        for(int y=-1;y<=1;y++)for(int x=-1;x<=1;x++)for(int z=-1;z<=1;z++) {
            if(x!=0 && z!=0)continue;
            Point sample=center.plus(x*.82,y*.87,z*.82);
            if(contains(sample))rays.accept(sample);
        }
    }

    void detail(Cell face,int tick,java.util.function.Consumer<Point> rays) {
        double radius=1+(tick%4)*.68;
        for(int i=0;i<12;i++) {
            double angle=i*Math.PI/6+tick*.38;
            double offset=radius*Math.cos(angle);
            Point p=face.center().plus(offset*cy,radius*Math.sin(angle),offset*sy);
            if(contains(p))rays.accept(p);
        }
    }

    /** Walk only cells intersected over a non-zero interval. Corner
     * contacts do not reveal either cell beside the line. */
    boolean trace(Point end, Beam beam) {
        double dx = end.x() - eye.x(), dy = end.y() - eye.y(), dz = end.z() - eye.z();
        int x = (int)Math.floor(eye.x()), y = (int)Math.floor(eye.y()), z = (int)Math.floor(eye.z());
        int sx = dx > 0 ? 1 : -1, sy = dy > 0 ? 1 : -1, sz = dz > 0 ? 1 : -1;
        double ix = 1 / Math.abs(dx), iy = 1 / Math.abs(dy), iz = 1 / Math.abs(dz);
        double tx = crossing(x, eye.x(), dx), ty = crossing(y, eye.y(), dy), tz = crossing(z, eye.z(), dz);
        double t = 0;
        while (t < 1) {
            double next = Math.min(tx, Math.min(ty,tz));
            if (next > t && !beam.through(x,y,z)) return false;
            if (next >= 1) return true;
            if (tx == next) { x += sx; tx += ix; }
            if (ty == next) { y += sy; ty += iy; }
            if (tz == next) { z += sz; tz += iz; }
            t = next;
        }
        return true;
    }

    private static double crossing(int cell, double origin, double step) {
        if (step == 0) return Double.POSITIVE_INFINITY;
        return (cell + (step > 0 ? 1 : 0) - origin) / step;
    }
}
