package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.gameharness.survival.ActorJournal.Scope;
import io.gameharness.survival.ActorJournal.Tier;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ActorJournalTest {
    @TempDir Path directory;
    private static final Scope FIRST = new Scope(1, "minecraft:overworld", 1, 200, -2.5, 64, 10.1);
    private static final Scope NEXT = new Scope(2, "minecraft:overworld", 2, 222, 90, 72, -3.1);

    private JsonObject marker() throws IOException {
        return JsonParser.parseString(Files.readString(directory.resolve("facts.json"))).getAsJsonObject();
    }

    private List<JsonObject> records(int segment) throws IOException {
        return Files.readAllLines(directory.resolve("facts-" + segment + ".jsonl")).stream()
            .map(line -> JsonParser.parseString(line).getAsJsonObject()).toList();
    }

    @Test void commitsOnlyCompletePrefixesAndKeepsTheFinalPositionAfterAFactFreeTick() throws Exception {
        var journal = new ActorJournal(directory, "local");
        var data = new JsonObject();
        data.addProperty("reason", "spawn");
        journal.publish(FIRST, Tier.VISIT, "visit", "client", data);
        data.addProperty("reason", "respawn");
        var state = journal.snapshot();
        assertEquals(1, state.get("through").getAsLong());
        assertFalse(Files.exists(directory.resolve("facts.json")));
        journal.flush(null);
        assertFalse(marker().get("closed").getAsBoolean());
        assertEquals("spawn", records(1).getFirst().getAsJsonObject("data").get("reason").getAsString());
        journal.publish(NEXT, Tier.VISIT, "visit", "client", data);
        assertEquals(1, marker().get("through").getAsInt());
        journal.flush(new Scope(2, NEXT.dimension(), 2, 227, 91.2, 72, -3.7));
        JsonObject closed = marker();
        assertTrue(closed.get("closed").getAsBoolean());
        assertEquals(state.get("actor"), closed.get("actor"));
        assertEquals(227, closed.get("tick").getAsInt());
        assertEquals(91.2, closed.get("x").getAsDouble());
        assertEquals(2, closed.get("through").getAsInt());
        assertEquals(2, records(1).getLast().get("life").getAsInt());
        assertEquals(222, records(1).getLast().get("tick").getAsInt());
        assertEquals(Files.size(directory.resolve("facts-1.jsonl")), closed.get("bytes").getAsLong());
        for (String file : List.of("facts-1.jsonl", "facts.json"))
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory.resolve(file))));
    }

    @Test void pressureReservesSafetyWorkEffectsAndVisitAndDeclaresAnUnfollowedTail() throws Exception {
        var journal = new ActorJournal(directory, "local");
        for (int i = 0; i < Tier.ORDINARY.capacity + 3; i++)
            journal.publish(FIRST, Tier.ORDINARY, "movement", "movement", new JsonObject());
        assertTrue(journal.canAdmit());
        journal.publish(FIRST, Tier.WORK, "receipt", "execution", new JsonObject());
        for (int i = 0; i < Tier.SAFETY.capacity + 2; i++)
            journal.publish(FIRST, Tier.SAFETY, "body", "client", new JsonObject());
        assertFalse(journal.canAdmit());
        journal.publish(FIRST, Tier.EFFECT, "effect", "execution", new JsonObject());
        journal.publish(FIRST, Tier.VISIT, "death", "client", new JsonObject());
        journal.publish(NEXT, Tier.VISIT, "visit", "client", new JsonObject());
        journal.publish(NEXT, Tier.ORDINARY, "movement", "movement", new JsonObject());
        JsonObject state = journal.snapshot();
        assertEquals(Tier.ORDINARY.capacity + 1, state.get("firstLost").getAsInt());
        assertEquals(Tier.ORDINARY.capacity + 3, state.get("firstLostThrough").getAsInt());
        assertEquals(6, state.get("lost").getAsInt());
        assertEquals(2, state.get("criticalLost").getAsInt());
        journal.flush(null);
        assertTrue(marker().get("through").getAsInt() < state.get("through").getAsInt());
        journal.flush(NEXT);
        var lines = records(1);
        int next = 1, missing = 0, critical = 0;
        for (var line : lines) {
            if (line.get("kind").getAsString().equals("gap")) {
                var data = line.getAsJsonObject("data");
                assertEquals(next, data.get("from").getAsInt());
                missing += data.get("to").getAsInt() - next + 1;
                critical += data.get("critical").getAsInt();
                next = data.get("to").getAsInt();
            }
            assertEquals(next++, line.get("seq").getAsInt());
        }
        assertEquals(6, missing);
        assertEquals(2, critical);
        assertEquals("receipt", lines.get(Tier.ORDINARY.capacity + 1).get("kind").getAsString());
        assertEquals(List.of("effect", "death", "visit", "gap"), lines.subList(lines.size() - 4, lines.size())
            .stream().map(line -> line.get("kind").getAsString()).toList());
        assertEquals(state.get("through"), marker().get("through"));
    }

    @Test void writerRotatesBetweenRecordsAndReportsBytesIncludingMultibyteText() throws Exception {
        var journal = new ActorJournal(directory, "local");
        var payload = new JsonObject();
        payload.addProperty("detail", "石".repeat(16_000));
        for (int i = 0; i < 95; i++) journal.publish(FIRST, Tier.WORK, "receipt", "execution", payload);
        journal.flush(FIRST);
        assertEquals(2, marker().get("segment").getAsInt());
        assertEquals(95, records(1).size() + records(2).size());
        assertEquals(records(1).size() + 1, records(2).getFirst().get("seq").getAsInt());
        assertEquals(Files.size(directory.resolve("facts-2.jsonl")), marker().get("bytes").getAsLong());
        assertTrue(Files.size(directory.resolve("facts-1.jsonl")) <= 4L << 20);
    }

    @Test void failureIsVisibleInTheIndependentMailboxAndCannotReplaceExistingEvidence() throws Exception {
        Files.writeString(directory.resolve("facts-1.jsonl"), "earlier actor");
        var journal = new ActorJournal(directory, "local");
        journal.publish(FIRST, Tier.VISIT, "visit", "client", new JsonObject());
        journal.flush(null);
        assertTrue(journal.snapshot().get("failed").getAsBoolean());
        assertFalse(journal.canAdmit());
        assertEquals("earlier actor", Files.readString(directory.resolve("facts-1.jsonl")));
        assertFalse(Files.exists(directory.resolve("facts.json")));
    }

    @Test void asynchronousCloseDrainsFinalAdmissionsAndSealsTheLastVisitExactlyOnce() throws Exception {
        var path = Files.createDirectory(directory.resolve("strategist"));
        var bridge = StrategistBridge.open(directory, "custom");
        var state = new JsonObject();
        try {
            bridge.observations.begin(FIRST);
            bridge.observations.begin(NEXT);
            bridge.observations.admission("late", new OrderLedger.Admission(false, "old visit", List.of()));
            bridge.observations.snapshot(state);
        } finally {
            bridge.close();
            bridge.close();
            bridge.finishShutdown();
        }
        var marker = JsonParser.parseString(Files.readString(path.resolve("facts.json"))).getAsJsonObject();
        assertEquals(state.getAsJsonObject("facts").get("through"), marker.get("through"));
        assertTrue(marker.get("closed").getAsBoolean());
        assertEquals(222, marker.get("tick").getAsInt());
        var lines = Files.readAllLines(path.resolve("facts-1.jsonl"));
        assertEquals(3, lines.size());
        var last = JsonParser.parseString(lines.getLast()).getAsJsonObject();
        assertEquals("admission", last.get("kind").getAsString());
        assertFalse(last.getAsJsonObject("data").get("accepted").getAsBoolean());
    }
}
