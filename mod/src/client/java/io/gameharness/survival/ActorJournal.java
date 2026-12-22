package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicIntegerArray;

/** One game-thread producer. Only the dedicated writer may touch a channel.
 * A snapshot names the produced prefix, which can run ahead of facts.json. */
final class ActorJournal {
    record Scope(int life, String dimension, int visit, int tick, double x, double y, double z) {}

    // Motion cannot crowd out contact, nor contact an irreversible payment.
    enum Tier {
        ORDINARY(512), SAFETY(128), WORK(128), EFFECT(128), VISIT(16);
        final int capacity;
        Tier(int capacity) { this.capacity = capacity; }
    }

    private record Loss(Scope scope, long seq, long criticalLost) {}
    private record Fact(Scope scope, long seq, Loss precedingLoss, Tier tier,
                        String kind, String source, JsonObject data) {}

    private final Path directory;
    private final String run;
    private final String actor = UUID.randomUUID().toString();
    private final ConcurrentLinkedQueue<Fact> pending = new ConcurrentLinkedQueue<>();
    private final AtomicIntegerArray pressure = new AtomicIntegerArray(Tier.values().length);
    private long produced, lost, firstLost, firstLostThrough, criticalLost, firstCriticalLost;
    private volatile Loss lastLoss;
    private volatile boolean failed;

    // Writer state only
    private static final long SEGMENT_BYTES = 4L << 20;
    private static final FileAttribute<?> OWNER_ONLY =
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
    private FileChannel channel;
    private int segment;
    private long bytes, through, gapCritical;
    private Scope committed;

    ActorJournal(Path directory, String run) {
        this.directory = directory;
        this.run = run;
    }

    boolean canAdmit() { return !failed && criticalLost == 0; }

    void publish(Scope at, Tier tier, String kind, String source, JsonObject data) {
        int i = tier.ordinal();
        long seq = ++produced;
        if (failed || pressure.get(i) >= tier.capacity) {
            if (++lost == 1) firstLost = seq;
            if (seq == firstLost || seq == firstLostThrough + 1) firstLostThrough = seq;
            if (tier != Tier.ORDINARY && ++criticalLost == 1) firstCriticalLost = seq;
            // A dropped tail has no following record to reveal its hole.
            lastLoss = new Loss(at, seq, criticalLost);
            return;
        }
        pressure.incrementAndGet(i);
        pending.add(new Fact(at, seq, lastLoss, tier, kind, source, data.deepCopy()));
    }

    JsonObject snapshot() {
        var result = new JsonObject();
        result.addProperty("v", 1);
        result.addProperty("actor", actor);
        result.addProperty("through", produced);
        result.addProperty("lost", lost);
        result.addProperty("criticalLost", criticalLost);
        if (firstLost != 0) {
            result.addProperty("firstLost", firstLost);
            result.addProperty("firstLostThrough", firstLostThrough);
        }
        if (firstCriticalLost != 0) result.addProperty("firstCriticalLost", firstCriticalLost);
        result.addProperty("failed", failed);
        return result;
    }

    /** Publish only complete batches. A partial write stays beyond the committed byte offset.
     * Failure is sticky and visible independently through the state mailbox. */
    void flush(Scope closing) {
        if (failed) return;
        long before = through;
        try {
            for (int n = 0; closing != null || n < 256; n++) {
                Fact fact = pending.poll();
                if (fact == null) break;
                pressure.decrementAndGet(fact.tier.ordinal());
                gap(fact.precedingLoss);
                write(fact.scope, fact.seq, fact.kind, fact.source, fact.tier != Tier.ORDINARY, fact.data);
            }
            // Read the loss *before* rechecking the queue. An intervening
            // accepted record must not be swallowed by a newly reported gap.
            Loss tail = lastLoss;
            if (pending.isEmpty()) gap(tail);
            if (closing != null) {
                committed = closing;
                if (channel == null) openSegment();
                channel.force(true);
                channel.close();
            }
            if (closing != null || before != through) commit(closing != null);
        } catch (IOException | RuntimeException error) {
            failed = true;
            if (channel != null) {
                try { channel.close(); } catch (IOException ignored) {}
            }
        }
    }

    private void gap(Loss loss) throws IOException {
        if (loss == null || loss.seq <= through) return;
        var gap = new JsonObject();
        gap.addProperty("from", through + 1);
        gap.addProperty("to", loss.seq);
        gap.addProperty("critical", loss.criticalLost - gapCritical);
        write(loss.scope, loss.seq, "gap", "journal", loss.criticalLost > gapCritical, gap);
        gapCritical = loss.criticalLost;
    }

    private JsonObject header(Scope at, long seq, String sequenceKey) {
        var obj = new JsonObject();
        obj.addProperty("v", 1);
        obj.addProperty("run", run);
        obj.addProperty("actor", actor);
        obj.addProperty("life", at.life);
        obj.addProperty("dimension", at.dimension);
        obj.addProperty("visit", at.visit);
        obj.addProperty("tick", at.tick);
        obj.addProperty("x", at.x);
        obj.addProperty("y", at.y);
        obj.addProperty("z", at.z);
        obj.addProperty(sequenceKey, seq);
        return obj;
    }

    private void write(Scope at, long seq, String kind, String source, boolean critical, JsonObject data)
            throws IOException {
        var line = header(at, seq, "seq");
        line.addProperty("kind", kind);
        line.addProperty("source", source);
        line.addProperty("critical", critical);
        line.add("data", data);
        byte[] encoded = (line + "\n").getBytes(StandardCharsets.UTF_8);
        if (encoded.length > 65536) throw new IOException("oversized actor fact");
        if (channel == null || bytes + encoded.length > SEGMENT_BYTES) openSegment();
        var buffer = ByteBuffer.wrap(encoded);
        while (buffer.hasRemaining()) bytes += channel.write(buffer);
        if ("visit".equals(kind) || "death".equals(kind)) channel.force(false);
        through = seq;
        committed = at;
    }

    private void openSegment() throws IOException {
        if (channel != null) {
            channel.force(true);
            channel.close();
        }
        channel = FileChannel.open(directory.resolve("facts-" + ++segment + ".jsonl"),
            Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS), OWNER_ONLY);
        bytes = 0;
    }

    private void commit(boolean closed) throws IOException {
        var marker = header(committed, through, "through");
        marker.addProperty("segment", segment);
        marker.addProperty("bytes", bytes);
        marker.addProperty("closed", closed);
        Path tmp = Files.createTempFile(directory, ".facts-", ".tmp", OWNER_ONLY);
        try {
            Files.writeString(tmp, marker + "\n", StandardCharsets.UTF_8);
            Files.move(tmp, directory.resolve("facts.json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
