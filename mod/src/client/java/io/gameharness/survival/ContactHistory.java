package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiConsumer;
import net.minecraft.util.math.Vec3d;

/** A visible episode is local to this visit. Loss is loss of contact only.
 * Never use absence from a capped sample as loss, death or pickup evidence. */
final class ContactHistory {
    static final int LIMIT = 48;
    private static final class Contact {
        String subject, type;
        int episode, firstTick, lastTick, sentAt;
        double distance, closest;
        Vec3d position;
    }

    private final Map<Integer, Contact> contacts = new LinkedHashMap<>();
    private final BiConsumer<Boolean, JsonObject> output;
    private int nextEpisode, sampled;

    ContactHistory(BiConsumer<Boolean, JsonObject> output) { this.output = output; }

    void reset() {
        contacts.clear();
        sampled = 0;
    }

    private static int band(double distance) {
        return distance <= 5 ? 0 : distance <= 12 ? 1 : distance <= 28 ? 2 : distance <= 56 ? 3 : 4;
    }

    void visible(int tick, int id, String subject, String type, Vec3d position, double distance) {
        Contact c = contacts.get(id);
        if (c != null && c.lastTick == tick || sampled >= LIMIT) return;
        sampled++;
        boolean first = c == null || !c.subject.equals(subject);
        if (first) {
            if (c != null) report(c, "lost", false);
            c = new Contact();
            contacts.put(id, c);
            c.firstTick = tick;
            c.subject = subject;
            c.episode = ++nextEpisode;
            c.closest = distance;
        }
        boolean crossing = band(c.distance) != band(distance);
        boolean changed = !type.equals(c.type);
        c.position = position;
        c.distance = distance;
        c.type = type;
        c.lastTick = tick;
        c.closest = Math.min(c.closest, distance);
        if (first) report(c, "seen", false);
        else if (crossing || changed || tick - c.sentAt >= 20) report(c, crossing ? "range" : "sample", changed);
    }

    void endScan(int tick, boolean complete) {
        var iterator = contacts.values().iterator();
        while (iterator.hasNext()) {
            Contact c = iterator.next();
            if (c.lastTick == tick) continue;
            if (complete) report(c, "lost", false);
            iterator.remove();
        }
        sampled = 0;
    }

    private void report(Contact c, String change, boolean roleChanged) {
        var data = new JsonObject();
        data.addProperty("subject", c.subject);
        data.addProperty("type", c.type);
        data.addProperty("episode", c.episode);
        data.addProperty("change", change);
        data.addProperty("firstTick", c.firstTick);
        data.addProperty("lastTick", c.lastTick);
        data.addProperty("closest", c.closest);
        data.addProperty("dist", c.distance);
        data.addProperty("x", c.position.x);
        data.addProperty("y", c.position.y);
        data.addProperty("z", c.position.z);
        output.accept(roleChanged || "hostile".equals(c.type) && !"sample".equals(change), data);
        c.sentAt = c.lastTick;
    }
}
