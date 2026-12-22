package io.gameharness.player;

public record Point(double x, double y, double z) {
    public Cell cell() { return new Cell((int)Math.floor(x),(int)Math.floor(y),(int)Math.floor(z)); }
    public double distance(Point p) { return Math.hypot(horizontal(p), y-p.y); }
    public double horizontal(Point p) { return Math.hypot(x-p.x,z-p.z); }
    public Point plus(double dx,double dy,double dz) { return new Point(x+dx,y+dy,z+dz); }
}
