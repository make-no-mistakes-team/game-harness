package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.gameharness.survival.ActorJournal.Scope;
import io.gameharness.survival.ActorObservations.Body;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.block.Blocks;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ActorObservationsTest {
    @TempDir Path directory;
    private ActorJournal journal;
    private ActorObservations observed;

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @BeforeEach void start() {
        journal = new ActorJournal(directory, "local");
        observed = new ActorObservations(journal);
        observed.begin(scope(1));
    }

    private static Scope scope(int tick) {
        return new Scope(1, "minecraft:the_nether", 1, tick, 0, 72.1, 0);
    }

    private List<JsonObject> read(String kind) throws IOException {
        journal.flush(observed.scope());
        return Files.readAllLines(directory.resolve("facts-1.jsonl")).stream()
            .map(line -> JsonParser.parseString(line).getAsJsonObject())
            .filter(line -> kind.equals(line.get("kind").getAsString()))
            .map(line -> line.getAsJsonObject("data")).toList();
    }

    @Test void betweenSnapshotsAFireAndRecoveryAndTheLowestAirRemainInOrder() throws Exception {
        Body quiet = new Body(20, 20, 300, false, false, false, false, false);
        observed.body(quiet);
        observed.begin(scope(2));
        observed.body(new Body(16.5, 20, 300, true, false, false, false, false));
        observed.begin(scope(3));
        observed.body(new Body(17, 20, 190, false, false, false, true, false));
        observed.begin(scope(4));
        observed.body(new Body(17, 20, 184, false, false, false, true, false));
        observed.begin(scope(6));
        observed.body(quiet);
        observed.begin(scope(15));
        observed.body(quiet);
        var body = read("body");
        assertEquals(4, body.size());
        assertEquals(3.5, body.get(1).get("damage").getAsDouble());
        assertTrue(body.get(1).get("fire").getAsBoolean());
        assertFalse(body.get(2).get("fire").getAsBoolean());
        assertEquals(184, body.getLast().get("minAir").getAsInt());
        assertEquals(3, body.getLast().get("healed").getAsDouble());
    }

    @Test void transfersCannotForgeDeltasAndEachVisitNeedsAFreshStableBaseline() throws Exception {
        var stock = Map.of(Items.GOLD_INGOT, 3);
        assertFalse(observed.inventory(stock, 32));
        assertFalse(observed.inventory(null, 32));
        assertFalse(observed.inventory(null, 32));
        assertFalse(observed.inventory(stock, 32));
        assertTrue(observed.inventory(Map.of(Items.GOLD_INGOT, 2, Items.ENDER_PEARL, 3), 32));
        assertFalse(observed.inventory(Map.of(Items.GOLD_INGOT, 2), 32));
        assertFalse(observed.inventory(Map.of(Items.GOLD_INGOT, 2, Items.ENDER_PEARL, 3), 32));
        assertFalse(observed.inventory(Map.of(Items.COBBLESTONE, 2), 31));
        observed.begin(new Scope(2, "minecraft:overworld", 2, 9, 0, 70, 0));
        assertFalse(observed.inventory(Map.of(Items.GOLD_INGOT, 7), 120));
        var events = read("inventory");
        assertEquals(8, events.size());
        assertTrue(events.getFirst().get("baseline").getAsBoolean());
        assertFalse(events.get(1).get("stable").getAsBoolean());
        assertTrue(events.get(2).getAsJsonObject("delta").isEmpty());
        assertEquals(-1, events.get(3).getAsJsonObject("delta").get("gold_ingot").getAsInt());
        assertEquals(3, events.get(3).getAsJsonObject("delta").get("ender_pearl").getAsInt());
        assertEquals(-3, events.get(4).getAsJsonObject("delta").get("ender_pearl").getAsInt());
        assertTrue(events.getLast().get("baseline").getAsBoolean());
        assertTrue(events.getLast().getAsJsonObject("delta").isEmpty());
    }

    @Test void actualObservedReplacementRetractsASiteButEvictionDoesNot() throws Exception {
        var sight = new Perception(null, false);
        sight.enterDimension(World.NETHER);
        sight.landmarkObserver = observed::landmark;
        var pos = new BlockPos(-77, 75, -60);
        sight.recordObserved(pos, Blocks.NETHER_BRICKS.getDefaultState(), false);
        sight.recordObserved(pos, Blocks.NETHER_BRICKS.getDefaultState(), false);
        sight.recordObserved(pos.up(9), Blocks.NETHER_BRICKS.getDefaultState(), false);
        sight.recordObserved(pos, Blocks.SPAWNER.getDefaultState(), false);
        sight.trimOldMemory(BlockPos.ORIGIN, 900);
        var events = read("landmark");
        assertEquals(List.of("seen", "seen", "removed", "seen"),
            events.stream().map(e -> e.get("change").getAsString()).toList());
        assertEquals(84, events.get(1).get("y").getAsInt());
        assertEquals("nether_fortress_clue", events.get(2).get("subject").getAsString());
        assertEquals("spawner", events.get(3).get("subject").getAsString());
    }

    @Test void hostileAndNeutralSightingsPreserveExactRangeCrossingsAndClosestApproach() {
        var facts = new ArrayList<JsonObject>();
        ContactHistory contacts = new ContactHistory((critical, data) -> facts.add(data));
        double[] distances = { 57, 56, 28, 12, 5, 2, 3, 5.0001, 25 };
        for (int i = 0; i < distances.length; i++) {
            var position = new Vec3d(distances[i], 70, 0);
            contacts.visible(i + 1, 4, "enderman", "living", position, distances[i]);
            contacts.endScan(i + 1, true);
        }
        contacts.endScan(10, true);
        assertEquals(List.of("seen", "range", "range", "range", "range", "range", "range", "lost"),
            facts.stream().map(e -> e.get("change").getAsString()).toList());
        var lost = facts.getLast();
        assertEquals(2, lost.get("closest").getAsDouble());
        assertEquals(1, lost.get("firstTick").getAsInt());
        assertEquals(9, lost.get("lastTick").getAsInt());
        contacts.visible(11, 4, "enderman", "hostile", Vec3d.ZERO, 4);
        contacts.visible(11, 4, "enderman", "living", Vec3d.ZERO, 4);
        contacts.endScan(11, true);
        assertEquals(9, facts.size());
        assertNotEquals(lost.get("episode"), facts.getLast().get("episode"));
        assertEquals("hostile", facts.getLast().get("type").getAsString());
        contacts.endScan(12, false);
        assertEquals(9, facts.size(), "incomplete coverage cannot prove contact ended");
        contacts.visible(13, 4, "enderman", "hostile", Vec3d.ZERO, 4);
        contacts.endScan(13, true);
        contacts.reset();
        contacts.visible(14, 4, "enderman", "hostile", Vec3d.ZERO, 4);
        assertNotEquals(facts.get(9).get("episode"), facts.get(10).get("episode"));
    }

    @Test void aCalmTargetTurningHostileIsCriticalEvenWithoutClosingDistance() {
        var urgent = new ArrayList<Boolean>();
        var contacts = new ContactHistory((critical, data) -> urgent.add(critical));
        for (int tick = 1; tick <= 24; tick++) {
            contacts.visible(tick, 7, "piglin", tick == 1 || tick == 24 ? "living" : "hostile", Vec3d.ZERO, 9);
            contacts.endScan(tick, true);
        }
        assertEquals(List.of(false, true, false, true), urgent);
    }

    @Test void masonryOverflowLeavesRoomForADistinctSpawnerAndMarksPartialCoverage() throws Exception {
        for (int x = 0; x < 42; x++)
            observed.landmark(new BlockPos(x, 65, 2), "nether_fortress_clue", true);
        observed.landmark(new BlockPos(25, 85, 2), "spawner", true);
        var state = new JsonObject();
        observed.snapshot(state);
        var events = read("landmark");
        assertEquals(25, events.size());
        assertEquals("spawner", events.getLast().get("subject").getAsString());
        var marker = JsonParser.parseString(Files.readAllLines(directory.resolve("facts-1.jsonl")).getLast()).getAsJsonObject();
        assertEquals("coverage", marker.get("kind").getAsString());
        assertEquals(18, marker.getAsJsonObject("data").get("omitted").getAsInt());
        assertEquals(marker.get("seq"), state.getAsJsonObject("facts").get("through"));
    }
}
