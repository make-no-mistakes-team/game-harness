package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.minecraft.util.math.BlockPos;

/** Chat may name a skill, never a keyboard input, player identity or command. */
record ChatStep(String kind, String target, int count, BlockPos pos, Integer bearing) {
    ChatStep(String kind, String target, int count, BlockPos pos) {
        this(kind, target, count, pos, null);
    }

    ChatStep {
        if (bearing != null && (!kind.equals("hunt_entity") || bearing < -180 || bearing > 180 || pos != null))
            throw new IllegalArgumentException("Invalid relative search direction");
        boolean expedition = kind.equals("explore") && target.startsWith("seek:") && target.length() > 5
            && target.length() <= 64 && target.chars().noneMatch(c -> Character.isISOControl(c) || c == 167);
        if (!kind.matches("[a-z_]{1,32}") || !expedition && !target.matches("[a-z0-9_]{1,64}"))
            throw new IllegalArgumentException("Invalid skill name");
        if (pos != null && (Math.abs((long) pos.getX()) > 29999984 || Math.abs((long) pos.getZ()) > 29999984
                || pos.getY() < -64 || pos.getY() > 319)) throw new IllegalArgumentException("Outside world");
        boolean valid = switch (kind) {
            case "approach", "follow" -> pos == null && target.equals("speaker") && count == 1;
            case "give", "drop" -> pos == null && count > 0 && count <= 64;
            case "dig_down", "descend_drop", "explore_cave" -> count >= -64 && count <= 319;
            case "place_block" -> count == 1;
            case "clear_block" -> pos != null && count == 1;
            case "explore" -> count >= 0 && count <= 319;
            case "navigate" -> pos != null && count > 0 && count <= 64;
            case "mine_ore" -> List.of("iron", "coal", "diamond").contains(target) && count > 0 && count <= 64;
            case "hunt_entity", "engage" -> !target.equals("player") && count > 0 && count <= 64;
            default -> TaskRunner.TaskKind.valueOf(kind.toUpperCase(Locale.ROOT)) != TaskRunner.TaskKind.ASSIST
                && count > 0 && count <= 64;
        };
        if (!valid) throw new IllegalArgumentException("Unsupported skill arguments");
    }

    boolean social() { return switch (kind) {
        case "approach", "follow", "give", "drop" -> true;
        default -> false;
    }; }

    TaskRunner.TaskKind taskKind() {
        return social() ? TaskRunner.TaskKind.ASSIST : TaskRunner.TaskKind.valueOf(kind.toUpperCase(Locale.ROOT));
    }

    String description() { return kind + " " + target + " x" + count; }

    private static Integer coordinate(JsonObject obj, String key) {
        var value = obj.get(key);
        if (value == null || value.isJsonNull()) return null;
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) throw new IllegalArgumentException();
        return value.getAsBigDecimal().intValueExact();
    }

    static List<ChatStep> parse(JsonObject obj) {
        var steps = obj.getAsJsonArray("steps");
        if (steps == null || steps.size() == 0 || steps.size() > 12) throw new IllegalArgumentException("Invalid step count");
        var result = new ArrayList<ChatStep>();
        for (var el : steps) {
            var s = el.getAsJsonObject();
            Integer x = coordinate(s, "x"), y = coordinate(s, "y"), z = coordinate(s, "z");
            if ((x == null) != (y == null) || (x == null) != (z == null))
                throw new IllegalArgumentException("Incomplete position");
            BlockPos pos = x == null ? null : new BlockPos(x, y, z);
            var step = new ChatStep(s.get("kind").getAsString(), s.get("target").getAsString(), coordinate(s, "count"), pos, coordinate(s, "bearing"));
            if (step.kind.equals("follow") && (result.size() + 1 != steps.size() || !"resume".equals(obj.get("after").getAsString())))
                throw new IllegalArgumentException("Follow must be last");
            result.add(step);
        }
        return List.copyOf(result);
    }
}
