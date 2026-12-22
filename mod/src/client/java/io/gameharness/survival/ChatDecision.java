package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** The strategist supplies both the language and the action. No player text is interpreted here. */
record ChatDecision(Action action, String reply, String onComplete, PlayerTasks.Job job, int count,
                    String after, List<ChatStep> steps) {
    enum Action { SAY, ASSIGN, PLAN, REPLACE, CANCEL }

    ChatDecision {
        steps = List.copyOf(steps);
        if (!validLine(reply) || !onComplete.isEmpty() && !validLine(onComplete)
                || count < 1 || count > 64 || !Set.of("resume", "main", "stop").contains(after))
            throw new IllegalArgumentException("Invalid decision");
        boolean valid = switch (action) {
            case SAY, CANCEL -> job == null && count == 1 && steps.isEmpty()
                && after.equals("resume") && onComplete.isEmpty();
            case ASSIGN -> job != null && !onComplete.isEmpty() && steps.isEmpty()
                && (job.counted() || count == 1);
            case PLAN, REPLACE -> job == null && count == 1 && !steps.isEmpty() && steps.size() <= 12
                && (steps.getLast().kind().equals("follow") || !onComplete.isEmpty());
        };
        if (!valid) throw new IllegalArgumentException("Incompatible decision fields");
    }

    static boolean validLine(String line) {
        return !line.isBlank() && line.length() <= 240 && !line.stripLeading().startsWith("/")
            && line.codePoints().noneMatch(c -> c == 167 || Character.isISOControl(c)
                || Character.getType(c) == Character.FORMAT || Character.getType(c) == Character.SURROGATE
                || Character.getType(c) == Character.LINE_SEPARATOR || Character.getType(c) == Character.PARAGRAPH_SEPARATOR);
    }

    static ChatDecision parse(JsonObject obj) {
        Action action = switch (obj.get("action").getAsString()) {
            case "say" -> Action.SAY;
            case "plan" -> Action.PLAN;
            case "replace" -> Action.REPLACE;
            case "assign" -> Action.ASSIGN;
            case "cancel" -> Action.CANCEL;
            default -> throw new IllegalArgumentException("Unknown action");
        };
        String name = obj.get("job").getAsString();
        PlayerTasks.Job job = PlayerTasks.Job.named(name);
        if (job == null && !name.equals("none")) throw new IllegalArgumentException("Invalid job");
        var steps = obj.getAsJsonArray("steps");
        return new ChatDecision(action, obj.get("reply").getAsString().strip(), obj.get("onComplete").getAsString().strip(),
            job, obj.get("count").getAsBigDecimal().intValueExact(), obj.get("after").getAsString(),
            steps.isEmpty() ? List.of() : ChatStep.parse(obj));
    }

    PlayerTasks.Request request(UUID speaker) {
        if (action != Action.ASSIGN && action != Action.PLAN && action != Action.REPLACE) throw new IllegalStateException("No assignment");
        var plan = action != Action.ASSIGN ? new ChatPlan(speaker, steps) : null;
        var continuation = PlayerTasks.After.valueOf(after.toUpperCase(java.util.Locale.ROOT));
        return new PlayerTasks.Request(job, count, continuation, speaker, plan, onComplete);
    }
}
