package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.UUID;

/** Ordered, bounded delivery. Identity stays on the client, including for follow-up questions. */
final class ChatInbox {
    static final int CAPACITY = 12;
    static final long MAX_AGE_NS = 45_000_000_000L;
    static final long MAX_WAIT_NS = 25_000_000_000L;

    record Message(UUID speaker, String text, int life, String dimension, long received,
                   net.minecraft.util.math.Vec3d position, float yaw) {
        Message(UUID speaker, String text, int life, String dimension, long received) {
            this(speaker, text, life, dimension, received, null, 0);
        }
    }
    record Turn(int id, Message message, int work, long started, int attempt) {}
    record Exchange(String text, String reply) {}

    private final ArrayDeque<Message> queue = new ArrayDeque<>();
    private final LinkedHashMap<UUID, Exchange> history = new LinkedHashMap<>();
    private int sequence;
    private Turn pending;
    private boolean dirty;

    boolean offer(Message message) {
        if (queue.size() >= CAPACITY) return false;
        queue.addLast(message);
        return true;
    }

    Message first() { return queue.peekFirst(); }
    Turn pending() { return pending; }
    boolean dirty() { return dirty; }

    Turn dispatch(int work, long now) {
        if (pending == null) {
            pending = new Turn(++sequence, queue.getFirst(), work, now, 0);
            dirty = true;
        }
        return pending;
    }

    boolean expired(long now) {
        return first() != null && (now - first().received() >= MAX_AGE_NS
            || pending != null && now - pending.started() >= MAX_WAIT_NS);
    }

    boolean refresh(int work, long now) {
        if (pending == null || pending.attempt() != 0 || expired(now)) return false;
        pending = new Turn(++sequence, pending.message(), work, now, 1);
        dirty = true;
        return true;
    }

    JsonObject snapshot() {
        dirty = false;
        if (pending == null) return null;
        var message = pending.message();
        var out = new JsonObject();
        out.addProperty("id", pending.id());
        out.addProperty("text", message.text());
        out.addProperty("workRevision", pending.work());
        out.addProperty("life", message.life());
        out.addProperty("dimension", message.dimension());
        var previous = history.get(message.speaker());
        if (previous != null) {
            out.addProperty("previousMessage", previous.text());
            out.addProperty("previousReply", previous.reply());
        }
        return out;
    }

    void finish(String reply) {
        Message message = queue.removeFirst();
        if (reply != null) {
            history.remove(message.speaker());
            if (history.size() >= 32) history.remove(history.keySet().iterator().next());
            history.put(message.speaker(), new Exchange(message.text(), reply));
        }
        dirty = true;
        pending = null;
    }

    void clear() {
        queue.clear();
        history.clear();
        pending = null;
        dirty = true;
        // Never reuse a turn ID after a world, life or goal transition.
    }
}
