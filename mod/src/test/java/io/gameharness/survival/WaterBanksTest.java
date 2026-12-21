package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import java.util.ArrayDeque;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class WaterBanksTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final Perception sight = new Perception(null, false);
    private final WaterSearch search = new WaterSearch();
    private final TravelProgress travel = new TravelProgress();
    private final Pathfinder paths = new Pathfinder();
    private final BlockPos feet = new BlockPos(-28, 48, 37);
    private final BlockPos source = feet.east(3).up(4);
    private final TaskRunner.Task task = new TaskRunner.Task("water", TaskRunner.TaskKind.FILL_WATER,
        "water", 1, source, true, "model");

    private void see(BlockPos pos, Block block) {
        sight.recordObserved(pos, block.getDefaultState(), false);
    }

    private void tread(BlockPos at) {
        see(at.down(), Blocks.STONE);
        for (int i = 0; i <= 2; i++) see(at.up(i), Blocks.AIR);
    }

    private void enclosedStep() {
        tread(feet);
        see(feet.up(2), Blocks.DIRT);
        see(feet.east(), Blocks.STONE);
        see(feet.east().up(), Blocks.DIRT);
        see(feet.east().up(2), Blocks.DIRT);
        see(source, Blocks.WATER);
    }

    private Pathfinder.Plan afterLook(TaskRunner.Task work) {
        search.changeBank(feet);
        search.finishInspection();
        return search.approach(paths, sight, null, feet, source, true, 0, work);
    }

    @Test void theEnclosedLowerStepCanOpenOneWitnessedSideStanceThenNeedsARealRay() {
        enclosedStep();
        assertNull(search.approach(paths, sight, null, feet, source, true, 0, task));
        var plan = afterLook(task);
        assertNotNull(plan);
        assertTrue(plan.complete());
        assertEquals(1, plan.steps().size());
        var step = plan.steps().getFirst();
        assertEquals(feet.east().up(), step.to());
        assertEquals(3, step.toBreak().size());
        assertFalse(step.toBreak().contains(step.to().down()));
        assertNull(afterLook(task), "the same inspection cannot fund another cut");
        for (var cut : step.toBreak()) see(cut, Blocks.AIR);
        var eye = Vec3d.ofBottomCenter(step.to()).add(0, 1.62, 0);
        assertNull(search.reachable(sight, eye, null, 70, p -> null));
        assertEquals(source, search.reachable(sight, eye, null, 71, p -> WaterSearch.contact(eye, p, q -> true)).cell());
    }

    @Test void noAccessCutByAHazardOrThroughUnknownGround() {
        enclosedStep();
        var cap = feet.east().up(3);
        for (var hazard : new Block[]{Blocks.LAVA, Blocks.WATER, Blocks.GRAVEL}) {
            see(cap, hazard);
            assertNull(afterLook(task));
        }
        see(cap, Blocks.AIR);
        see(feet.east(), Blocks.AIR);
        assertNull(afterLook(task));
    }

    @Test void aNearbyOnlyPermissionNeverFundsTheNewSideExcavation() {
        enclosedStep();
        var field = new TaskRunner.Task("water", TaskRunner.TaskKind.FILL_WATER, "water", 1, source, true, "field");
        assertNull(afterLook(field));
        var dig = new TaskRunner.Task("descent", TaskRunner.TaskKind.DIG_DOWN, "dig", -20, null, true, "model");
        var queue = new ArrayDeque<TaskRunner.Task>();
        queue.add(task);
        search.stop.appended(dig, task);
        search.stop.promote(queue, dig);
        assertNull(afterLook(task));
    }

    @Test void anotherRealBankBeatsThreeDifferentCellsBehindTheSameWall() {
        enclosedStep();
        see(source.south(2), Blocks.WATER);
        see(source.north(3), Blocks.WATER);
        for (int i = 1; i <= 8; i++) tread(feet.west(i));
        var other = feet.west(10);
        see(other, Blocks.WATER);
        var chosen = search.destination(task, sight, travel, paths, null, feet, null, true, 60, null, p -> false);
        assertEquals(other, chosen.target());
        var plan = search.approach(paths, sight, null, feet, other, true, 0, task);
        assertNotNull(plan);
        assertTrue(plan.complete());
        assertTrue(plan.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        assertTrue(WaterBanks.usable(sight, plan.bestNode(), other));
        assertTrue(search.changeBank(feet));
        search.approach(paths, sight, null, feet, source, true, 0, task);
        assertFalse(search.changeBank(feet), "changing sources is not changing where we stand");
    }

    private JsonArray banks() {
        var leads = sight.travelLeadsFrom(feet.down(95));
        return leads.has("waterBanks") ? leads.getAsJsonArray("waterBanks") : new JsonArray();
    }

    @Test void aDryBankSurvivesLocalPruningWithoutRestoringLocalMovementOrScoopAuthority() {
        sight.enterDimension(World.OVERWORLD);
        var stand = source.west(3);
        tread(stand);
        see(source, Blocks.WATER);
        sight.rememberWaterBank(stand);
        sight.observedWater().clear();
        var entry = banks().get(0).getAsJsonObject();
        assertEquals(stand.getX(), entry.getAsJsonObject("stand").get("x").getAsInt());
        assertEquals(source.getY(), entry.getAsJsonObject("source").get("y").getAsInt());
        assertTrue(entry.get("needsRecheck").getAsBoolean());
        assertTrue(sight.observedWater().isEmpty());
        assertNull(search.stopSource(sight, feet.down(95), source, 15));
        assertNull(search.destination(task, sight, travel, paths, null, feet.down(95), null, true, 16, null, p -> false).stairs());
        sight.enterDimension(World.NETHER);
        assertTrue(banks().isEmpty());
        sight.enterDimension(World.OVERWORLD);
        assertEquals(1, banks().size());
        see(source, Blocks.AIR);
        assertTrue(banks().isEmpty());
        see(source, Blocks.WATER);
        assertTrue(banks().isEmpty(), "a replacement source needs another bank observation");
    }

    @Test void excludeFlowMissingSupportAndAHazardBesideTheSource() {
        var stand = source.west(3);
        tread(stand);
        sight.recordObserved(source, Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 4), false);
        sight.rememberWaterBank(stand);
        assertTrue(banks().isEmpty());
        see(source, Blocks.WATER);
        see(source.east(), Blocks.LAVA);
        sight.rememberWaterBank(stand);
        assertTrue(banks().isEmpty());
        see(source.east(), Blocks.STONE);
        sight.rememberWaterBank(stand);
        assertEquals(1, banks().size());
        see(stand.down(), Blocks.AIR);
        assertTrue(banks().isEmpty());
    }

    @Test void standingInAShallowSourcePermitsADirectProbeButDoesNotMakeADryBank() {
        tread(feet);
        see(feet, Blocks.WATER);
        var eye = Vec3d.ofBottomCenter(feet).add(0, 1.62, 0);
        sight.rememberWaterBank(feet);
        assertTrue(banks().isEmpty());
        assertEquals(feet, search.reachable(sight, eye, null, 50, p -> WaterSearch.contact(eye, p, q -> true)).cell());
        see(feet, Blocks.AIR);
        assertNull(search.reachable(sight, eye, null, 51, p -> WaterSearch.contact(eye, p, q -> true)));
    }

    @Test void travelBriefKeepsOnlySeparatedBanksAndRechecksAChangedSightLine() {
        for (int i = 0; i < 10; i++) {
            var stand = feet.east(15 * i);
            tread(stand);
            see(stand.south(3), Blocks.WATER);
            see(stand.south(4), Blocks.WATER);
            sight.rememberWaterBank(stand);
        }
        assertEquals(3, banks().size());
        var first = banks().get(0).getAsJsonObject();
        var nearest = feet.east(30);
        assertEquals(nearest.getX(), first.getAsJsonObject("stand").get("x").getAsInt());
        see(nearest.south().up(), Blocks.STONE);
        assertNotEquals(nearest.getX(), banks().get(0).getAsJsonObject().getAsJsonObject("stand").get("x").getAsInt());
    }

    @Test void staleOrCombatOnlyContactsCannotBecomeTravelLeads() {
        var memory = new WaterBanks();
        var bank = source.west(2);
        tread(bank);
        sight.recordObserved(source, Blocks.WATER.getDefaultState(), true);
        memory.note(sight, bank, 1);
        assertTrue(memory.describe(sight, feet, 1).isEmpty());
        see(source, Blocks.WATER);
        memory.note(sight, bank, 50);
        assertTrue(memory.describe(sight, feet, 50).isEmpty());
    }

    @Test void noAccessCutDirectlyUnderTheSourceOrAfterItDriesUp() {
        enclosedStep();
        var directlyAbove = feet.east().up(4);
        see(directlyAbove, Blocks.WATER);
        search.changeBank(feet);
        search.finishInspection();
        assertNull(search.approach(paths, sight, null, feet, directlyAbove, true, 0, task));
        see(source, Blocks.AIR);
        assertNull(afterLook(task));
    }

    private final BlockPos hill = new BlockPos(-90, 72, 10);
    private final BlockPos pond = hill.east(75).north(24).down(10);
    private final TaskRunner.Task explicit = new TaskRunner.Task("refill", TaskRunner.TaskKind.FILL_WATER,
        "water", 1, pond, true, "model", "bucket");

    private void seenFromEarlierView() {
        sight.enterDimension(World.OVERWORLD);
        see(pond, Blocks.WATER);
        sight.observedWater().clear(); // moved out of the fluid index while waiting for the order
    }

    private TaskRunner.Task admit(TaskRunner.Task work, int tick) {
        return search.admit(work, sight, travel, Vec3d.ofBottomCenter(hill), true, tick);
    }

    @Test void anAdvertisedBankRemainsAReturnLeadAfterALakeCrowdsOutItsSample() {
        sight.enterDimension(World.OVERWORLD);
        var inlet = hill.east(75);
        var order = new TaskRunner.Task("return", TaskRunner.TaskKind.FILL_WATER,
            "water", 1, inlet, true, "model", "bucket");
        var stand = inlet.west(3).up();
        tread(stand);
        see(inlet, Blocks.WATER);
        sight.rememberWaterBank(stand);
        for (int i = 1; i <= 64; i++) see(inlet.south(i), Blocks.WATER);
        sight.observedWater().removeIf(p -> p.getSquaredDistance(hill) > 64 * 64);
        var entry = banks().get(0).getAsJsonObject();
        assertEquals(inlet.getZ(), entry.getAsJsonObject("source").get("z").getAsInt());
        assertTrue(entry.get("needsRecheck").getAsBoolean());
        assertSame(order, admit(order, 780));
        assertTrue(search.overland(order));
        assertEquals(WaterSearch.Return.WALK, search.surfaceReturn(order, sight, hill, 1, 781, true, p -> false));
        assertEquals(WaterSearch.Return.LOOK, search.surfaceReturn(order, sight, stand, 200, 980, true, p -> false));
        Vec3d eye = Vec3d.ofBottomCenter(stand).add(0, 1.62, 0);
        assertTrue(sight.observedWater().isEmpty());
        assertNull(search.reachable(sight, eye, null, 980, p -> fail("no local observation yet")));
        see(inlet, Blocks.WATER);
        assertEquals(WaterSearch.Return.LOCAL, search.surfaceReturn(order, sight, stand, 201, 981, true, p -> false));
        assertNull(search.reachable(sight, eye, null, 981, p -> null));
        assertEquals(inlet, search.reachable(sight, eye, null, 982, p -> WaterSearch.contact(eye, p, q -> true)).cell());
    }

    @Test void aRetainedBankDoesNotRenewItsOwnAgeOrCrossVisitAndHazardBoundaries() {
        sight.enterDimension(World.OVERWORLD);
        var stand = pond.west(3).up();
        tread(stand);
        see(pond, Blocks.WATER);
        for (int i = 1; i <= 80; i++) see(pond.south(i), Blocks.WATER);
        sight.rememberWaterBank(stand);
        sight.observedWater().clear();
        see(stand.down(), Blocks.AIR);
        assertNull(admit(explicit, 500).pos());
        tread(stand);
        see(stand.north(), Blocks.LAVA);
        assertNull(admit(explicit, 501).pos());
        see(stand.north(), Blocks.AIR);
        assertSame(explicit, admit(explicit, 502), "the samples can overflow before the next bank check");
        search.endTask();
        sight.resetForLife();
        assertFalse(banks().isEmpty());
        assertNull(admit(explicit, 503).pos());
        sight.enterDimension(World.NETHER);
        sight.enterDimension(World.OVERWORLD);
        assertNull(admit(explicit, 504).pos());
    }

    @Test void aBankWitnessAndAnOrdinarySampleUseTheSameExpiry() {
        sight.enterDimension(World.OVERWORLD);
        var stand = pond.west(3).up();
        tread(stand);
        see(pond, Blocks.WATER);
        sight.rememberWaterBank(stand);
        for (int i = 1; i <= 80; i++) see(pond.south(i), Blocks.WATER);
        sight.observedWater().clear();
        assertSame(explicit, admit(explicit, 1200));
        search.endTask();
        assertNull(admit(explicit, 1201).pos());
    }

    @Test void ordinaryUnretainedSourcesStillAgeOutOfTheBoundedSampleCache() {
        seenFromEarlierView();
        for (int i = 1; i <= 64; i++) see(pond.south(i), Blocks.WATER);
        sight.observedWater().clear();
        assertTrue(banks().isEmpty());
        assertNull(admit(explicit, 120).pos());
    }

    @Test void delayedSurfaceRefillKeepsIdentityUntilLocalBankWorkAndBucketProof() {
        seenFromEarlierView();
        assertNull(TaskPolicy.localWaterOrder(explicit, hill.getX(), hill.getZ()).pos());
        assertSame(explicit, admit(explicit, 780));
        assertEquals("bucket", explicit.prerequisite());
        assertTrue(search.overland(explicit));
        for (int i = 0; i <= 5; i++) {
            var at = hill.east(i * 10);
            assertEquals(WaterSearch.Return.WALK, search.surfaceReturn(explicit, sight, at,
                i * 120, 780 + i * 120, true, p -> false));
        }
        assertFalse(search.expired(true, 650, 0), "real travel earns time for the bank");
        var bank = pond.west(10).up();
        assertEquals(WaterSearch.Return.LOOK, search.surfaceReturn(explicit, sight, bank, 720, 1500, true, p -> false));
        assertTrue(sight.observedWater().isEmpty(), "a remembered point must not repopulate the local index");
        see(pond, Blocks.WATER);
        assertEquals(WaterSearch.Return.LOCAL, search.surfaceReturn(explicit, sight, bank, 721, 1501, true, p -> false));
        assertNull(search.reachable(sight, Vec3d.ofCenter(bank), null, 1501, p -> null));
        search.endTask();
        assertFalse(search.overland(explicit));
    }

    @Test void staleUnknownHazardousOrPreviousVisitPositionsCannotStartASurfaceReturn() {
        assertNull(admit(explicit, 1).pos());
        seenFromEarlierView();
        assertNull(admit(explicit, 1201).pos());
        see(pond.east(), Blocks.LAVA);
        assertNull(admit(explicit, 800).pos());
        see(pond.east(), Blocks.AIR);
        assertSame(explicit, admit(explicit, 801));
        sight.enterDimension(World.NETHER);
        sight.enterDimension(World.OVERWORLD);
        assertEquals(WaterSearch.Return.STOP, search.surfaceReturn(explicit, sight, hill, 1, 802, true, p -> false));
        search.reset();
        assertNull(admit(explicit, 803).pos());
    }

    @Test void surfaceReturnYieldsToLocalWaterAndStopsOnLostSightEvidenceOrStall() {
        seenFromEarlierView();
        assertSame(explicit, admit(explicit, 780));
        assertEquals(WaterSearch.Return.STOP, search.surfaceReturn(explicit, sight, hill, 1, 781, false, p -> false));
        assertEquals(WaterSearch.Return.STOP, search.surfaceReturn(explicit, sight, hill, 2, 782, true, pond::equals));
        assertEquals(WaterSearch.Return.STOP, search.surfaceReturn(explicit, sight, hill, 301, 1081, true, p -> false));
        see(pond, Blocks.AIR);
        assertEquals(WaterSearch.Return.STOP, search.surfaceReturn(explicit, sight, hill, 3, 783, true, p -> false));
        see(hill.west(4), Blocks.WATER);
        assertEquals(WaterSearch.Return.LOCAL, search.surfaceReturn(explicit, sight, hill, 4, 784, true, p -> false));
    }

    @Test void anotherKindAnUnpositionedOrderOrANearbyStopNeverStartsThisJourney() {
        seenFromEarlierView();
        for (var origin : new String[]{"field", "local"}) {
            var work = new TaskRunner.Task("other", TaskRunner.TaskKind.FILL_WATER, "water", 1, pond, true, origin);
            assertNull(admit(work, 780).pos());
            assertFalse(search.overland(work));
        }
        var vague = new TaskRunner.Task("vague", TaskRunner.TaskKind.FILL_WATER, "water", 1, null, true, "model");
        assertFalse(search.overland(admit(vague, 781)));
        assertNull(search.admit(explicit, sight, travel, Vec3d.ofBottomCenter(hill), false, 782).pos());
        var dig = new TaskRunner.Task("dig", TaskRunner.TaskKind.DIG_DOWN, "dig", -20, null, true, "model");
        var waypoint = new TaskRunner.Task("refill", TaskRunner.TaskKind.FILL_WATER, "water", 1, pond, true, "model");
        var queue = new ArrayDeque<TaskRunner.Task>();
        queue.add(waypoint);
        search.stop.appended(dig, waypoint);
        search.stop.promote(queue, dig);
        assertNull(admit(waypoint, 783).pos());
    }
}
