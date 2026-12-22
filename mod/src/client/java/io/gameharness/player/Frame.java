package io.gameharness.player;

/** A single local input request. Movement is in world space. A null
 * channel releases that channel. No effect can be triggered by gaze. */
public record Frame(Point move, boolean sprint, boolean jump, boolean sneak,
                    Point gaze, Mode mode, Action action, String item, Cell block, int entity) {
    public enum Mode { TRAVEL, INSPECT, INTERACT, DEFEND, MELEE, FLIGHT }
    public enum Action { NONE, MINE, USE, ATTACK, BLOCK, EAT }
    public static Frame look(Point target) {
        return new Frame(null,false,false,false,target,Mode.INSPECT,Action.NONE,null,null,-1);
    }
    public static Frame release() { return look(null); }
}
