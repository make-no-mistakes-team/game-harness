package io.gameharness.player;

public record Cell(int x, int y, int z) {
    public Cell plus(int dx, int dy, int dz) { return new Cell(x + dx, y + dy, z + dz); }
    public Cell up() { return plus(0, 1, 0); }
    public Cell down() { return plus(0, -1, 0); }
    public double distance(Cell other) { return Math.hypot(horizontal(other), (double)y - other.y); }
    public double horizontal(Cell other) { return Math.hypot((double)x - other.x, (double)z - other.z); }
    public Point center() { return new Point(x+.5,y+.5,z+.5); }
    public Point base() { return new Point(x+.5,y,z+.5); }
}
