package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntFunction;

/** The player can fight in self-defense while a request is being interpreted or a task is suspended.
 * Match a short-lived strike to a client-observed death. A lost entity or a pickup proves nothing. */
final class ChatCombat {
    record Observation(UUID identity, boolean dead) {}
    private record Strike(UUID identity, String kind, int tick, long time, ChatPlan plan) {}

    private final Map<Integer, Strike> struck = new HashMap<>();
    private final ArrayDeque<Strike> duringDecision = new ArrayDeque<>();

    void attack(int id, UUID identity, String kind, int tick, long now, ChatPlan plan) {
        if (!kind.equals("player")) struck.put(id, new Strike(identity, kind, tick, now, plan));
    }

    void observe(int tick, IntFunction<Observation> lookup, ChatPlan active, ChatInbox.Message waiting) {
        if (waiting == null) duringDecision.clear();
        else duringDecision.removeIf(hit -> hit.time() < waiting.received());
        if (struck.isEmpty()) return;
        struck.entrySet().removeIf(entry -> {
            Strike hit = entry.getValue();
            if (tick - hit.tick() > 60 || tick < hit.tick()) return true;
            Observation seen = lookup.apply(entry.getKey());
            if (seen == null || !hit.identity().equals(seen.identity())) return true;
            if (!seen.dead()) return false;
            if (active != null && active == hit.plan() && active.defeated(hit.kind())) return true;
            if (waiting != null && hit.time() >= waiting.received()) {
                if (duringDecision.size() == 64) duringDecision.removeFirst();
                duringDecision.addLast(hit);
            }
            return true;
        });
    }

    void assigned(ChatPlan plan, long received) {
        // Defense can resolve the threat during inference. Never replay a defeat for another order.
        duringDecision.removeIf(hit -> hit.time() < received || plan.defeated(hit.kind()));
        struck.replaceAll((id, hit) -> hit.time() < received ? hit :
            new Strike(hit.identity(), hit.kind(), hit.tick(), hit.time(), plan));
    }

    void clear() {
        struck.clear();
        duringDecision.clear();
    }
}
