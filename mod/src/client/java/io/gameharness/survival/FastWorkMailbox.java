package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** A reply can select one published option. It never contains an order. */
final class FastWorkMailbox {
    private static final int MAX_AGE = 35;
    private static final int MAX_BYTES = 1024;
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_-]{1,96}");
    record Choice(int life, int visit, String dimension, int basisTick, String id) {}
    private record Offer(int life, int visit, String dimension, int tick, Set<String> ids) {
        boolean includes(Choice reply) {
            return tick == reply.basisTick && life == reply.life && visit == reply.visit
                && dimension.equals(reply.dimension) && ids.contains(reply.id);
        }
    }

    private final Path file;
    private final String run;
    private final BooleanSupplier mayAdmit;
    private final AtomicReference<Choice> incoming = new AtomicReference<>();

    // Mailbox thread only. A newer snapshot can be committed during inference.
    private final Offer[] published = new Offer[MAX_AGE + 1];
    private int latestReply;
    private PosixFileAttributes lastFile;

    // Actor thread only. An option can disappear before its next snapshot is written.
    private Set<String> current = Set.of();
    private final Set<String> tried = new HashSet<>();
    private int invalidThrough;

    FastWorkMailbox(Path dir, String run, BooleanSupplier mayAdmit) {
        this.file = dir.resolve("fast-work.json");
        this.run = run;
        this.mayAdmit = mayAdmit;
    }

    static boolean enabled(String goal, boolean prepared, boolean revealed, boolean ordinary) {
        // Model-driven arenas can use the same milestone as an ordinary
        // trip without setting either diagnostic flag.
        return ordinary && !prepared && !revealed && !"custom".equals(goal);
    }

    private static Set<String> ids(JsonArray options) {
        if (options == null || options.isEmpty() || options.size() > 4) return Set.of();
        Set<String> ids = new HashSet<>();
        for (var option : options) {
            var id = option.isJsonObject() ? option.getAsJsonObject().get("id") : null;
            if (id == null || !id.isJsonPrimitive() || !id.getAsJsonPrimitive().isString()
                    || !ID.matcher(id.getAsString()).matches() || !ids.add(id.getAsString())) return Set.of();
        }
        return ids;
    }

    void offered(JsonArray options) {
        current = ids(options);
        if (!current.isEmpty()) tried.retainAll(current);
    }

    void invalidate(int tick) {
        invalidThrough = tick;
        incoming.set(null);
    }

    Choice poll(int life, int visit, String dimension, int tick) {
        var reply = incoming.getAndSet(null);
        if (reply == null || reply.basisTick <= invalidThrough || reply.basisTick > tick
                || tick - reply.basisTick > MAX_AGE || reply.life != life || reply.visit != visit
                || !reply.dimension.equals(dimension) || !current.contains(reply.id) || !tried.add(reply.id)) return null;
        // Spend this choice and retire its peers even if live revalidation refuses it.
        invalidThrough = tick;
        // Check for a macro arrival after consuming the fast mailbox.
        return mayAdmit.getAsBoolean() ? reply : null;
    }

    // Register the exact state that made it through the coalescing writer.
    void committed(JsonObject state) {
        int tick = state.get("tick").getAsInt();
        if (tick <= 0) return;
        var ids = ids(state.getAsJsonArray("fastOptions"));
        published[tick % published.length] = ids.isEmpty() ? null : new Offer(
            state.get("life").getAsInt(), state.get("visit").getAsInt(),
            state.get("dimension").getAsString(), tick, ids);
    }

    private static boolean sameVersion(PosixFileAttributes a, PosixFileAttributes b) {
        return a.fileKey() != null && a.fileKey().equals(b.fileKey()) && a.size() == b.size()
            && a.lastModifiedTime().equals(b.lastModifiedTime());
    }

    void exchange() {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
            var attrs = Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || attrs.size() < 1 || attrs.size() > MAX_BYTES
                    || !attrs.permissions().equals(PosixFilePermissions.fromString("rw-------"))) return;
            if (lastFile != null && sameVersion(attrs, lastFile)) return;
            if (!attrs.owner().equals(Files.getOwner(file.getParent(), LinkOption.NOFOLLOW_LINKS))
                    || !Integer.valueOf(1).equals(Files.getAttribute(file, "unix:nlink", LinkOption.NOFOLLOW_LINKS))) return;
            var bytes = ByteBuffer.allocate(MAX_BYTES + 1);
            try (var channel = FileChannel.open(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
                while (bytes.hasRemaining() && channel.read(bytes) > 0) {}
            }
            if (bytes.position() != attrs.size() ||
                    !sameVersion(attrs, Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS))) return;
            lastFile = attrs;
            Choice reply = parse(StandardCharsets.UTF_8.newDecoder().decode(bytes.flip()).toString(), run);
            if (reply == null || reply.basisTick <= latestReply) return;
            Offer offer = published[reply.basisTick % published.length];
            if (offer == null || !offer.includes(reply)) return;
            latestReply = reply.basisTick;
            incoming.set(reply);
        } catch (IOException | RuntimeException ignored) {
            // An optional file cannot stop the independent macro exchange.
        }
    }

    static Choice parse(String raw, String run) {
        if (raw == null || raw.length() > MAX_BYTES) return null;
        try (var input = new JsonReader(new StringReader(raw))) {
            var keys = new HashSet<String>();
            String id = null, dimension = null;
            int life = 0, visit = 0, basis = 0;
            input.beginObject();
            while (input.hasNext()) {
                String key = input.nextName();
                if (!keys.add(key)) return null;
                switch (key) {
                    case "v" -> { if (positive(input) != 1) return null; }
                    case "run" -> { if (input.peek() != JsonToken.STRING || !run.equals(input.nextString())) return null; }
                    case "life" -> life = positive(input);
                    case "visit" -> visit = positive(input);
                    case "basisTick" -> basis = positive(input);
                    case "dimension" -> {
                        if (input.peek() != JsonToken.STRING) return null;
                        dimension = input.nextString();
                    }
                    case "id" -> {
                        if (input.peek() != JsonToken.STRING) return null;
                        id = input.nextString();
                    }
                    default -> { return null; }
                }
            }
            input.endObject();
            if (keys.size() != 7 || input.peek() != JsonToken.END_DOCUMENT || !ID.matcher(id).matches()) return null;
            return new Choice(life, visit, dimension, basis, id);
        } catch (IOException | RuntimeException malformed) {
            return null;
        }
    }

    private static int positive(JsonReader input) throws IOException {
        if (input.peek() != JsonToken.NUMBER) throw new IllegalArgumentException();
        int value = Integer.parseInt(input.nextString());
        if (value <= 0) throw new IllegalArgumentException();
        return value;
    }
}
