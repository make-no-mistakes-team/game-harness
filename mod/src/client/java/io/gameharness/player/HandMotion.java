package io.gameharness.player;

/** One menu reach. Short grid hops settle sooner than long pack transfers. */
record HandMotion(double x, double y, double endX, double endY, long start, long duration, double bend) {
    record Position(double x, double y) {}

    static HandMotion reach(double x,double y,double targetX,double targetY,long now) {
        double d = Math.hypot(targetX-x,targetY-y);
        // Fitts-style duration with a 16-unit slot target. An adjacent
        // slot costs ~150 ms, a hotbar-to-grid reach about 380 ms.
        double millis = 50 + Math.min(380, 100 * Math.log1p(d/16) / Math.log(2));
        return new HandMotion(x,y,targetX,targetY,now,(long)(millis*1_000_000),
            Math.min(.062, 7/Math.max(1,d)) * (targetX < x ? -1 : 1));
    }

    boolean settled(long now) { return now - start >= duration; }

    Position sample(long now,int width,int height) {
        double t = Math.clamp((double)(now-start)/duration,0,1);
        double s = t*t*t*(10 + t*(-15 + 6*t));
        double arc = 4*s*(1-s)*bend;
        double dx=endX-x, dy=endY-y;
        return new Position(Math.clamp(x+dx*s-arc*dy,0,Math.max(0,width-1)),
            Math.clamp(y+dy*s+arc*dx,0,Math.max(0,height-1)));
    }
}
