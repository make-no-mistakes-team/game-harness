package io.gameharness.bedwars;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Set;
import net.minecraft.util.math.Direction;

/** Strict bounded host command for one player's current life. */
record BedWarsCommand(long sequence, String kind, long lifeId, long expiresAt, int ticks,
    float yawDelta, float pitchDelta, int slot, boolean forward, boolean back, boolean left,
    boolean right, boolean jump, boolean sneak, boolean sprint, boolean attack, boolean use,
    Direction direction, int blocks) {
    private static final Set<String> FIELDS = Set.of("sequence", "kind", "match_id", "slot_id", "client_boot_id", "life_id",
        "expires_at", "ticks", "yaw_delta", "pitch_delta", "slot", "forward", "back", "left", "right",
        "jump", "sneak", "sprint", "attack", "use", "direction", "blocks");

    static BedWarsCommand parse(JsonObject value, String matchId, String slotId, String bootId, long now) {
        if (!FIELDS.containsAll(value.keySet()) || !text(value, "match_id").equals(matchId)
            || !text(value, "slot_id").equals(slotId) || !text(value, "client_boot_id").equals(bootId))
            throw new IllegalArgumentException("foreign_command");
        long sequence = integer(value, "sequence", 1, 9_007_199_254_740_991L);
        long lifeId = integer(value, "life_id", 1, Integer.MAX_VALUE);
        String kind = text(value, "kind");
        boolean extended = kind.equals("bridge") || kind.equals("get_wool");
        if (!kind.equals("input") && !kind.equals("respawn") && !extended)
            throw new IllegalArgumentException("invalid_kind");
        long expiry = integer(value, "expires_at", now + 1, now + (extended ? 90_000 : 10_000));
        Direction direction = null;
        int blocks = 0;
        if (kind.equals("bridge")) {
            direction = Direction.byName(text(value, "direction"));
            if (direction == null || !direction.getAxis().isHorizontal()) throw new IllegalArgumentException("invalid_direction");
            blocks = (int) integer(value, "blocks", 1, 32);
        } else if (value.has("direction") || value.has("blocks")) throw new IllegalArgumentException("unexpected_bridge_fields");
        int ticks = value.has("ticks") ? (int) integer(value, "ticks", 1, 100) : 1;
        int slot = value.has("slot") ? (int) integer(value, "slot", 0, 8) : -1;
        float yaw = number(value, "yaw_delta", -180, 180);
        float pitch = number(value, "pitch_delta", -90, 90);
        return new BedWarsCommand(sequence, kind, lifeId, expiry, ticks, yaw, pitch, slot,
            flag(value, "forward"), flag(value, "back"), flag(value, "left"), flag(value, "right"),
            flag(value, "jump"), flag(value, "sneak"), flag(value, "sprint"), flag(value, "attack"),
            flag(value, "use"), direction, blocks);
    }

    private static String text(JsonObject value, String key) {
        JsonElement element = value.get(key);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException("invalid_" + key);
        return element.getAsString();
    }

    private static long integer(JsonObject value, String key, long min, long max) {
        JsonElement element = value.get(key);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("invalid_" + key);
        double number = element.getAsDouble();
        if (!Double.isFinite(number) || number != Math.rint(number) || number < min || number > max)
            throw new IllegalArgumentException("invalid_" + key);
        return (long) number;
    }

    private static float number(JsonObject value, String key, float min, float max) {
        if (!value.has(key)) return 0;
        JsonElement element = value.get(key);
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException("invalid_" + key);
        double number = element.getAsDouble();
        if (!Double.isFinite(number) || number < min || number > max)
            throw new IllegalArgumentException("invalid_" + key);
        return (float) number;
    }

    private static boolean flag(JsonObject value, String key) {
        if (!value.has(key)) return false;
        JsonElement element = value.get(key);
        if (!element.isJsonPrimitive() || !element.getAsJsonPrimitive().isBoolean())
            throw new IllegalArgumentException("invalid_" + key);
        return element.getAsBoolean();
    }
}
