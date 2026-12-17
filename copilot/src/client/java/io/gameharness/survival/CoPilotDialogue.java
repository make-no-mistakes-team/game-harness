package io.gameharness.survival;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Speech belongs to the model. The client only checks context and suppresses repetition. */
final class CoPilotDialogue {
    private final Map<String, Integer> delivered = new LinkedHashMap<>();
    private String last = "", banner = "", screen = "";
    private int shown = -1000;

    String last() { return last; }
    boolean shownAt(int tick) { return shown == tick; }
    void hide() { banner = ""; }
    String banner(int tick, String context) { return screen.equals(context) && tick - shown < 240 ? banner : ""; }

    boolean offer(CoPilotPlan plan, String status, String context, int tick) {
        String message = plan.message();
        if (message.isBlank()) return false;
        String text = message.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", "");
        var step = plan.steps().getFirst();
        String key = context + "/" + (status.startsWith("need_") ? status :
            step.action() + "/" + step.target() + "/" + step.ref());
        delivered.values().removeIf(t -> tick - t > 600);
        if (text.isEmpty() || delivered.containsKey(text) || tick - delivered.getOrDefault(key, -1000) < 280
                || screen.equals(context) && tick - shown < 60) return false;
        delivered.put(text, tick);
        delivered.put(key, tick);
        screen = context;
        shown = tick;
        last = banner = message;
        return true;
    }
}
