package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.gameharness.survival.ActorJournal.Scope;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ReportedResourcesTest {
    @TempDir Path directory;
    private static final BlockPos FEET = new BlockPos(-16, 56, 8);
    private final Perception sight = new Perception(null, false);
    private ActorJournal journal;
    private ActorObservations observations;

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @BeforeEach void start() {
        journal = new ActorJournal(directory, "local");
        observations = new ActorObservations(journal);
        var gui = new GuiHands(null);
        var reflexes = new SurvivalReflexes(null, null, null, gui, null);
        observations.attach(new TaskRunner(null, null, sight, new Pathfinder(), new RouteExecutor(null, null, null),
            gui, reflexes, null, null, null, "custom"), sight);
        visit(1);
    }

    private void visit(int visit) {
        var world = visit == 2 ? World.NETHER : World.OVERWORLD;
        sight.enterDimension(world);
        observations.begin(new Scope(1, world.getValue().toString(), visit, 10 * visit, -16, 56, 8));
    }

    private void see(BlockPos at, Block block) {
        sight.recordObserved(at, block.getDefaultState(), false);
    }

    private JsonObject report() {
        var root = new JsonObject();
        var env = new JsonObject();
        StrategistBridge.oreSummary(env, sight, Vec3d.ofBottomCenter(FEET), new SimpleInventory(41),
            true, cell -> false, cell -> true);
        root.add("environment", env);
        root.add("travelLeads", sight.travelLeadsFrom(FEET));
        observations.snapshot(root);
        return env.getAsJsonObject("oreDeposits");
    }

    private static JsonObject at(BlockPos p) {
        var value = new JsonObject();
        value.addProperty("x", p.getX());
        value.addProperty("y", p.getY());
        value.addProperty("z", p.getZ());
        return value;
    }

    private List<JsonObject> removed() throws IOException {
        journal.flush(observations.scope());
        return Files.readAllLines(directory.resolve("facts-1.jsonl")).stream()
            .map(line -> JsonParser.parseString(line).getAsJsonObject())
            .filter(line -> "landmark".equals(line.get("kind").getAsString()))
            .map(line -> line.getAsJsonObject("data"))
            .filter(data -> "removed".equals(data.get("change").getAsString())).toList();
    }

    @Test void miningARankedSiteDoesNotRemoveAnotherOrInventAHiddenMember() throws Exception {
        var ore = FEET.east(4);
        var other = FEET.north(6);
        var covered = FEET.down(5);
        see(ore, Blocks.IRON_ORE);
        see(ore.up(), Blocks.AIR);
        see(other, Blocks.DEEPSLATE_IRON_ORE);
        see(other.up(), Blocks.AIR);
        see(covered, Blocks.IRON_ORE);
        var iron = report().getAsJsonObject("iron").getAsJsonArray("sites");
        assertEquals(2, iron.size());
        sight.markOreRetired(ore);
        assertEquals(1, report().getAsJsonObject("iron").getAsJsonArray("sites").size());
        see(covered, Blocks.AIR);
        see(ore, Blocks.AIR);
        see(ore, Blocks.AIR);
        assertTrue(sight.observedIron().contains(other));
        var events = removed();
        assertEquals(1, events.size());
        assertEquals("iron", events.getFirst().get("subject").getAsString());
        assertEquals(ore.getX(), events.getFirst().get("x").getAsInt());
        assertEquals(10, iron.get(0).getAsJsonObject().get("ageTicks").getAsInt());
    }

    @Test void omissionsAndVisitsPreserveALeadUntilTheSameCellIsObservedToChange() throws Exception {
        var mine = FEET.east(52);
        see(mine, Blocks.COAL_ORE);
        see(mine.up(), Blocks.AIR);
        report();
        for (int i = 1; i < 6; i++) {
            var next = FEET.east(i * 3);
            see(next, Blocks.COAL_ORE);
            see(next.up(), Blocks.AIR);
        }
        assertEquals(3, report().getAsJsonObject("coal").getAsJsonArray("sites").size());
        sight.trimOldMemory(FEET, 900);
        visit(2);
        see(mine, Blocks.AIR);
        visit(3);
        see(mine, Blocks.DEEPSLATE_COAL_ORE);
        see(mine, Blocks.DIAMOND_ORE);
        see(mine.up(), Blocks.AIR);
        report();
        see(mine, Blocks.AIR);
        var events = removed();
        assertEquals(List.of("coal", "diamond"), events.stream().map(e -> e.get("subject").getAsString()).toList());
        for (var event : events) assertEquals(mine.getX(), event.get("x").getAsInt());
    }

    @Test void formerSourcesAndFrameMaterialNeedConcreteContradictions() throws Exception {
        var frame = FEET.east(3);
        var water = FEET.north(2);
        var lava = FEET.south(4);
        var trunk = FEET.west(4);
        see(frame, Blocks.OBSIDIAN);
        see(frame.up(), Blocks.AIR);
        see(water, Blocks.WATER);
        see(lava, Blocks.LAVA);
        see(trunk, Blocks.OAK_LOG);
        var root = new JsonObject();
        root.add("travelLeads", sight.travelLeadsFrom(FEET, frame::equals));
        var fluids = new JsonObject();
        fluids.add("nearestStillWater", at(water));
        fluids.add("nearestStillLava", at(lava));
        root.add("nearbyFluids", fluids);
        var env = new JsonObject();
        env.add("logLead", at(trunk));
        root.add("environment", env);
        observations.snapshot(root);
        see(frame.up(), Blocks.STONE);
        see(trunk, Blocks.BIRCH_LOG);
        sight.recordObserved(water, Blocks.AIR.getDefaultState(), true);
        assertTrue(sight.observedLava().contains(lava));
        sight.recordObserved(water, Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 2), false);
        sight.recordObserved(lava, Blocks.LAVA.getDefaultState().with(FluidBlock.LEVEL, 3), false);
        see(frame, Blocks.AIR);
        see(trunk, Blocks.AIR);
        var events = removed();
        assertEquals(List.of("still_water", "still_lava", "reserved_obsidian", "log"),
            events.stream().map(e -> e.get("subject").getAsString()).toList());
        assertEquals(10, env.getAsJsonObject("logLead").get("ageTicks").getAsInt());
        assertEquals(10, fluids.getAsJsonObject("nearestStillWater").get("ageTicks").getAsInt());
    }

    @Test void aReappearingDepositCanBeMinedAgainAndCrowdedSightingsDoNotMaskLoss() throws Exception {
        var p = FEET.east(3);
        see(p.up(), Blocks.AIR);
        for (int attempt = 0; attempt < 2; attempt++) {
            see(p, Blocks.DIAMOND_ORE);
            report();
            for (int i = 0; i < 32; i++) observations.landmark(FEET.north(i), "spawner", true);
            see(p, Blocks.AIR);
            see(p, Blocks.AIR);
        }
        assertEquals(List.of("diamond", "diamond"), removed().stream().map(e -> e.get("subject").getAsString()).toList());
    }

    @Test void reportedResourcesRemainRetractableAfterTerrainEvictionAndRawLandmarksAreNotDuplicated() throws Exception {
        var distant = FEET.north(48);
        var near = FEET.east(2);
        see(distant, Blocks.DEEPSLATE_IRON_ORE);
        see(distant.up(), Blocks.AIR);
        see(near, Blocks.GOLD_ORE);
        report();
        sight.trimOldMemory(FEET, 900);
        assertNull(sight.remembered(distant));
        see(near, Blocks.DEEPSLATE_GOLD_ORE);
        see(distant, Blocks.AIR);
        see(near, Blocks.AIR);
        assertEquals(List.of("iron", "gold_ore"), removed().stream().map(e -> e.get("subject").getAsString()).toList());
    }

    @Test void aConsumedLavaSourceRetiresItsAliasesAndNotTheBankNextToIt() throws Exception {
        var p = FEET.east(42);
        sight.recordLavaSight(FEET, p, Blocks.LAVA.getDefaultState(), 12);
        see(p.east(), Blocks.LAVA);
        var root = new JsonObject();
        root.add("travelLeads", sight.travelLeadsFrom(FEET));
        var fluids = new JsonObject();
        fluids.add("nearestStillLava", at(p));
        root.add("nearbyFluids", fluids);
        observations.snapshot(root);
        see(p, Blocks.OBSIDIAN);
        assertTrue(sight.observedLava().contains(p.east()));
        var events = removed();
        assertEquals(List.of("still_lava", "lava_sighting"),
            events.stream().map(e -> e.get("subject").getAsString()).toList());
        for (var event : events) assertEquals(p.getX(), event.get("x").getAsInt());
    }
}
