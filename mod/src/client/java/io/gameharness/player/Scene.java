package io.gameharness.player;

import java.util.List;
import java.util.Map;

/** Only facts available to the player. Cell y is the level of air above
 * the supporting block, even on a slightly recessed surface. IDs omit
 * the vanilla namespace. A missing cell is unknown, never air. */
public record Scene(int tick, int life, int visit, String dimension,
                    Point position, Point eye, Cell feet, float yaw, float pitch,
                    boolean grounded, boolean collision, boolean wet, boolean burning,
                    boolean hurt, boolean menu, boolean using, float health, int food,
                    Map<String,Integer> inventory, List<Contact> contacts,
                    Cell hit, int hitEntity, List<Seen> observations) {
    public enum Surface { AIR, SOLID, PARTIAL, WATER, DANGER, PASSABLE, DOOR }
    public record Voxel(String id, Surface surface, double height) {
        public boolean clear() { return surface == Surface.AIR || surface == Surface.PASSABLE; }
        public boolean support() { return surface == Surface.SOLID || surface == Surface.PARTIAL; }
    }
    public record Seen(Cell cell, Voxel block) {}
    public record Contact(int id, String kind, Point position, boolean hostile, boolean attacking, String drop) {}
    public int count(String item) { return inventory.getOrDefault(item,0); }
}
