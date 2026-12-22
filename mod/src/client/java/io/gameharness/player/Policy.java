package io.gameharness.player;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Declarative desired outcomes, never an input queue. */
public record Policy(int revision, List<Goal> goals, Set<String> forbidden,
                     Map<String,Integer> reserve, Map<String,Double> preference) {
    public enum Want { STOCK, SEE, REACH, EXPLORE, HUNT, ENTER }
    public record Goal(Want want, String subject, int count, Cell at, int priority) {}
    public Policy {
        goals = List.copyOf(goals);
        forbidden = Set.copyOf(forbidden);
        reserve = Map.copyOf(reserve);
        preference = Map.copyOf(preference);
    }
    // A reissued strategy can update its ranking without recalling the
    // hands. Any changed objective, prohibition or reserve cancels them.
    boolean sameCommitment(Policy other) {
        return other!=null && goals.equals(other.goals) && forbidden.equals(other.forbidden)
            && reserve.equals(other.reserve);
    }

    public boolean permits(String method) { return !forbidden.contains(method); }
    public int spare(Scene scene,String item) { return Math.max(0,scene.count(item)-reserve.getOrDefault(item,0)); }
    public double bias(String method) { return preference.getOrDefault(method,0.0); }
}
