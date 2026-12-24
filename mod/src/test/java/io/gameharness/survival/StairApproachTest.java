package io.gameharness.survival;

import static io.gameharness.survival.StairApproach.Action.*;
import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class StairApproachTest {
    private static final BlockPos ORIGIN = new BlockPos(-5, 63, 24);
    private final Perception sight = new Perception(null, false);
    private final StairApproach search = new StairApproach();
    private final ProgressMonitor progress = new ProgressMonitor();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void tread(BlockPos at, Block floor) {
        sight.recordObserved(at.down(), floor.getDefaultState(), false);
        for (int i = 0; i <= 2; i++) sight.recordObserved(at.up(i), Blocks.AIR.getDefaultState(), false);
    }

    private StairApproach.Action decide(BlockPos feet, int tick) {
        return search.next(sight, feet, true, 0, tick, p -> progress.permitsStair(p, 16, tick));
    }

    @Test void routeCanWalkTheSheetButMayNotOpenItIntoWaterFromTheBank() {
        var sea = ORIGIN.east();
        tread(ORIGIN, Blocks.GRASS_BLOCK);
        tread(sea, Blocks.ICE);
        sight.recordObserved(sea.down(2), Blocks.STONE.getDefaultState(), false);
        var finder = new Pathfinder();
        var descend = CaveExplorer.stairGoal(ORIGIN, 62, null);
        var travel = Pathfinder.Options.mining(0, true, true);
        assertTrue(finder.search(sight, null, ORIGIN, Pathfinder.Goal.near(sea, 0), travel).complete());
        var first = finder.search(sight, null, ORIGIN, descend, travel);
        assertTrue(first.steps().stream().noneMatch(step -> step.toBreak().contains(sea.down())),
            () -> "route aimed through meltable ice: " + first);
        var inland = ORIGIN.west();
        tread(inland, Blocks.DIRT);
        sight.recordObserved(inland.down(2), Blocks.DIRT.getDefaultState(), false);
        var plan = finder.search(sight, null, ORIGIN, descend, travel);
        assertTrue(plan.complete());
        assertEquals(inland.down(), plan.bestNode());
        assertTrue(Pathfinder.risksMelt(Blocks.FROSTED_ICE.getDefaultState(), false));
        assertFalse(Pathfinder.risksMelt(Blocks.PACKED_ICE.getDefaultState(), false));
        assertFalse(Pathfinder.risksMelt(Blocks.ICE.getDefaultState(), true));
    }

    @Test void descendingThroughRequestedDepthIsNotALanding() {
        assertFalse(TaskRunner.depthReached(63, 62, true, false));
        assertFalse(TaskRunner.depthReached(62, 62, false, false));
        assertFalse(TaskRunner.depthReached(61, 62, true, true));
        assertTrue(TaskRunner.depthReached(60, 62, true, false));
    }

    @Test void followTheWalkedBankBeforeConsideringATreeOrAnotherIceSheet() {
        var bank = ORIGIN.west(17);
        tread(bank.west(), Blocks.GRASS_BLOCK);
        tread(bank, Blocks.DIRT);
        sight.recordObserved(bank, Blocks.SNOW.getDefaultState(), false);
        sight.recordTread(bank);
        for (int i = 16; i >= 0; --i) {
            var p = ORIGIN.west(i);
            tread(p, Blocks.ICE);
            sight.recordTread(p);
        }
        tread(ORIGIN.north(), Blocks.BLUE_ICE);
        tread(ORIGIN.north(2), Blocks.PACKED_ICE);
        sight.recordObserved(ORIGIN.south(6), Blocks.SPRUCE_LOG.getDefaultState(), false);
        assertTrue(StairApproach.thin(sight, ORIGIN));
        assertEquals(APPROACH, decide(ORIGIN, 10));
        assertEquals(bank, search.target());
        var path = new Pathfinder().search(sight, null, ORIGIN,
            Pathfinder.Goal.near(search.target(), 0), TerrainPassage.WALK);
        assertTrue(path.complete());
        assertEquals(17, path.steps().size());
        int tick = 11;
        for (var step : path.steps()) {
            assertTrue(step.toBreak().isEmpty() && step.toPlace().isEmpty());
            assertEquals(step.to().equals(bank) ? DIG : APPROACH, decide(step.to(), tick += 4));
        }
        assertFalse(search.active());
    }

    @Test void neverSpendAnEntranceOnAJumpAndRecheckAFloodedBank() {
        for (int i = 0; i < 13; i++) tread(ORIGIN.east(i), Blocks.ANDESITE);
        progress.observeDepth(ORIGIN, 16, true, 1);
        progress.descentBlocked(true);
        assertEquals(APPROACH, decide(ORIGIN, 2));
        var pad = ORIGIN.east(6);
        assertEquals(pad, search.target());
        assertNotEquals(DIG, search.next(sight, pad, false, 40, 100, p -> progress.permitsStair(p, 16, 100)));
        assertFalse(progress.permitsStair(ORIGIN, 16, 101));
        sight.recordObserved(pad.down(2), Blocks.WATER.getDefaultState(), false);
        assertEquals(APPROACH, decide(pad, 102));
        assertNotEquals(pad, search.target());
        var other = search.target();
        assertTrue(progress.permitsStair(other, 16, 103));
        assertEquals(DIG, decide(other, 103));
        assertFalse(progress.observeDepth(other, 16, true, 103).refused());
    }

    @Test void leavingAThinTreadDoesNotLeadStraightBackIntoTheSameHole() {
        var bank = ORIGIN.south().up();
        var exit = bank.south().down();
        var routes = new Pathfinder();
        var memory = new RouteMemory();
        routes.setRouteMemory(memory);
        tread(ORIGIN, Blocks.STONE);
        sight.recordObserved(ORIGIN.down(2), Blocks.AIR.getDefaultState(), false);
        tread(bank, Blocks.STONE);
        tread(bank.east(), Blocks.DIRT);
        sight.recordTread(bank);
        assertEquals(APPROACH, decide(ORIGIN, 10));
        assertEquals(bank, search.target());
        var returnTrip = routes.search(sight, null, ORIGIN, Pathfinder.Goal.near(bank, 0), TerrainPassage.WALK);
        assertTrue(returnTrip.complete());
        var lower = Pathfinder.Goal.reachY(ORIGIN.getY());
        assertEquals(ORIGIN, routes.search(sight, null, bank, lower, TerrainPassage.WALK).bestNode());
        search.follow(returnTrip, memory, 11);
        assertEquals(DIG, decide(bank, 20));
        assertFalse(search.active());
        assertFalse(routes.search(sight, null, bank, lower, TerrainPassage.WALK).complete());
        assertTrue(routes.search(sight, null, ORIGIN, Pathfinder.Goal.near(bank, 0), TerrainPassage.WALK).complete());
        tread(exit, Blocks.STONE);
        assertEquals(exit, routes.search(sight, null, bank, lower, TerrainPassage.WALK).bestNode());
        memory.expire(200);
        assertTrue(routes.search(sight, null, bank, Pathfinder.Goal.near(ORIGIN, 0), TerrainPassage.WALK).complete());
    }

    @Test void aSingleCoverBlockOrIceAboveWaterDoesNotPayButAChangedShoreDoes() {
        tread(ORIGIN, Blocks.GRAVEL);
        assertFalse(StairApproach.ready(sight, ORIGIN));
        tread(ORIGIN.north(), Blocks.GRAVEL);
        assertTrue(StairApproach.ready(sight, ORIGIN));
        sight.recordObserved(ORIGIN.down(2), Blocks.AIR.getDefaultState(), false);
        assertTrue(StairApproach.thin(sight, ORIGIN));
        assertFalse(StairApproach.ready(sight, ORIGIN));
        sight.recordObserved(ORIGIN.down(2), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(ORIGIN.east().down(), Blocks.WATER.getDefaultState(), false);
        sight.recordObserved(ORIGIN.west().down(), Blocks.WATER.getDefaultState(), false);
        assertTrue(StairApproach.wet(sight, ORIGIN));
        assertFalse(StairApproach.ready(sight, ORIGIN));
        for (var p : new BlockPos[]{ORIGIN.east(), ORIGIN.west()}) tread(p, Blocks.SAND);
        assertTrue(StairApproach.ready(sight, ORIGIN));
    }

    @Test void steppingOffARecentlyApprovedRimIntoWetFootingRetiresThatRimInsteadOfOscillating() {
        var rim = ORIGIN;
        var wet = rim.east();
        var inland = rim.west(4);
        tread(rim, Blocks.SAND);
        tread(rim.north(), Blocks.SAND);
        tread(wet, Blocks.SAND);
        // Water sits within beach radius 3 of wet (x=-1..+5), outside radius 3 of rim (x=-8..-2).
        sight.recordObserved(wet.east(3).down(), Blocks.WATER.getDefaultState(), false);
        sight.recordObserved(wet.east(3).south().down(), Blocks.WATER.getDefaultState(), false);
        tread(inland, Blocks.SANDSTONE);
        tread(inland.west(), Blocks.SANDSTONE);
        assertEquals(DIG, decide(rim, 10));
        // Stepping onto wet cell immediately after DIG must not send the player straight back to rim.
        var next = decide(wet, 14);
        assertNotEquals(rim, search.target());
        assertEquals(APPROACH, next);
        assertEquals(inland, search.target());
    }

    @Test void reservedScaffoldTargetSkipsGatheredPlanksOnly() {
        assertTrue(Motor.isReservedScaffold(net.minecraft.item.Items.DARK_OAK_PLANKS, "dark_oak_planks"));
        assertTrue(Motor.isReservedScaffold(net.minecraft.item.Items.DARK_OAK_PLANKS, "minecraft:dark_oak_planks"));
        assertFalse(Motor.isReservedScaffold(net.minecraft.item.Items.OAK_PLANKS, "dark_oak_planks"));
        assertFalse(Motor.isReservedScaffold(net.minecraft.item.Items.COBBLESTONE, "dark_oak_planks"));
        assertFalse(Motor.isReservedScaffold(net.minecraft.item.Items.DARK_OAK_PLANKS, null));
        var inv = new net.minecraft.inventory.SimpleInventory(36);
        inv.setStack(0, new net.minecraft.item.ItemStack(net.minecraft.item.Items.DARK_OAK_PLANKS, 2));
        assertEquals(0, TaskRunner.passageStack(inv, 0, null));
        assertEquals(-1, TaskRunner.passageStack(inv, 0, "dark_oak_planks"));
        inv.setStack(10, new net.minecraft.item.ItemStack(net.minecraft.item.Items.DIRT, 4));
        assertEquals(10, TaskRunner.passageStack(inv, 0, "dark_oak_planks"));
    }

    @Test void touchesWaterFlagsShorelineAndSubmergedStoneOnly() {
        var dry = new BlockPos(10, 64, 10);
        sight.recordObserved(dry, Blocks.STONE.getDefaultState(), false);
        for (var d : net.minecraft.util.math.Direction.values()) {
            sight.recordObserved(dry.offset(d), Blocks.STONE.getDefaultState(), false);
        }
        assertFalse(TaskRunner.touchesWater(sight, dry));
        sight.recordObserved(dry.east(), Blocks.WATER.getDefaultState(), false);
        assertTrue(TaskRunner.touchesWater(sight, dry));
        sight.recordObserved(dry, Blocks.WATER.getDefaultState(), false);
        assertTrue(TaskRunner.touchesWater(sight, dry));
    }

    @Test void onAColdStartLookForLandAndUseNewEvidenceWithoutDiggingAtATree() {
        tread(ORIGIN, Blocks.ICE);
        assertEquals(LOOK, decide(ORIGIN, 1));
        var log = ORIGIN.south(30);
        sight.recordObserved(log, Blocks.OAK_LOG.getDefaultState(), false);
        for (int i = 2; i <= 6; ++i) decide(ORIGIN, i);
        assertEquals(log, search.target());
        var bank = ORIGIN.south(28);
        tread(bank, Blocks.PACKED_ICE);
        assertNotEquals(DIG, decide(bank, 110));
        tread(bank, Blocks.SANDSTONE);
        tread(bank.west(), Blocks.SANDSTONE);
        assertEquals(DIG, decide(bank, 111));
    }

    @Test void anActualBankOutranksAnImprovingTreeBearing() {
        var old = ORIGIN.east(60);
        var shore = ORIGIN.west(8);
        for (int x = -7; x <= 10; x++) tread(ORIGIN.east(x), Blocks.ICE);
        sight.recordObserved(old, Blocks.SPRUCE_LOG.getDefaultState(), false);
        assertEquals(APPROACH, decide(ORIGIN, 1));
        assertEquals(old, search.target());
        tread(shore, Blocks.SAND);
        tread(shore.west(), Blocks.SANDSTONE);
        for (int tick = 2; tick <= 15; ++tick) decide(ORIGIN.east(tick / 4), tick);
        assertEquals(shore, search.target());
    }

    @Test void keepTheSearchWhenTheBankIsOneStepAwayAtBudget() {
        var shore = ORIGIN.north(42);
        for (int z = 0; z < 42; z++) tread(ORIGIN.north(z), Blocks.ICE);
        tread(shore, Blocks.GRASS_BLOCK);
        tread(shore.north(), Blocks.STONE);
        for (int tick = 0; tick <= 420; ++tick) {
            assertEquals(APPROACH, decide(ORIGIN.north(Math.min(tick / 10, 41)), tick + 1));
        }
        assertEquals(DIG, decide(shore, 422));
    }

    @Test void aRefusalIsBoundedEvenIfNewOrdersKeepArrivingAndFreshGroundCanReopenIt() {
        tread(ORIGIN, Blocks.ICE);
        for (int tick = 1; tick <= 420; ++tick) decide(ORIGIN, tick);
        assertEquals(BLOCKED, decide(ORIGIN, 421));
        assertEquals(BLOCKED, decide(ORIGIN, 440));
        assertEquals(LOOK, decide(ORIGIN, 680));
        for (int tick = 681; tick <= 1100; ++tick) decide(ORIGIN, tick);
        assertEquals(BLOCKED, decide(ORIGIN, 1101));
        tread(ORIGIN.north(3), Blocks.STONE);
        tread(ORIGIN.north(4), Blocks.STONE);
        assertEquals(APPROACH, decide(ORIGIN, 1111));
    }

    @Test void taskChangesDoNotProlongTheSearchAndOnlyLocalBlindFailuresCallForAScout() {
        tread(ORIGIN, Blocks.ICE);
        int tick = 0;
        for (int i = 0; i < 420; i++) {
            if (i % 80 == 0) tick += 80; // temporary survival work
            var action = decide(ORIGIN, ++tick);
            assertTrue(action == LOOK || action == SCOUT);
            if (i > 42) assertEquals(SCOUT, action);
        }
        assertEquals(BLOCKED, decide(ORIGIN, ++tick));
        var local = new TaskRunner.Task("local-1", MINE_ORE, "iron", 4, null, true, "local");
        assertEquals(EXPLORE, TaskRunner.localSearch(local, sight, ORIGIN, java.util.Set.of(), p -> true, false).kind());
        var selected = new TaskRunner.Task("local-2", MINE_ORE, "iron", 4, ORIGIN, true, "local");
        assertSame(selected, TaskRunner.localSearch(selected, sight, ORIGIN, java.util.Set.of(), p -> true, false));
        var order = new TaskRunner.Task("choice", MINE_ORE, "iron", 4, null, true, "model");
        assertSame(order, TaskRunner.localSearch(order, sight, ORIGIN, java.util.Set.of(), p -> true, false));
        assertEquals(LOOK, decide(ORIGIN, tick + 501));
    }

    @Test void reconsiderNewOreBeforeLeavingTheLevelDuringLocalCooldown() {
        var local = new TaskRunner.Task("local", MINE_ORE, "iron", 4, null, true, "local");
        var feet = ORIGIN.down(47);
        var ore = feet.south(7);
        sight.recordObserved(ore, Blocks.IRON_ORE.getDefaultState(), false);
        sight.recordObserved(ore.up(), Blocks.AIR.getDefaultState(), false);
        assertSame(local, TaskRunner.localSearch(local, sight, feet, java.util.Set.of(), p -> true, true));
        var detour = TaskRunner.localSearch(local, sight, feet, java.util.Set.of(ore), p -> true, true);
        assertEquals(EXPLORE, detour.kind());
        var journey = new CaveJourney();
        assertTrue(journey.admit(detour, net.minecraft.util.math.Vec3d.ofBottomCenter(feet), true));
        assertEquals(16, journey.level());
    }

    @Test void freshCoordinatesOnTheSameUnreachableLayerDoNotRestartTheWholeApproach() {
        var shelf = ORIGIN.up(10);
        tread(shelf, Blocks.STONE);
        sight.recordObserved(shelf.down(2), Blocks.AIR.getDefaultState(), false);
        for (int i = 1; i <= 11; i++) {
            BlockPos goal = shelf.north(i * 5).down(5);
            tread(goal, Blocks.GRASS_BLOCK);
            tread(goal.east(), Blocks.DIRT);
        }
        var goals = new java.util.HashSet<BlockPos>();
        for (int tick = 1; tick <= 200; tick++) {
            var action = decide(shelf, tick);
            if (action == BLOCKED) break;
            if (action == APPROACH) goals.add(search.target());
        }
        assertTrue(goals.size() <= 5, "retargeted " + goals.size() + " times without leaving the same tread");
        assertEquals(BLOCKED, decide(shelf, 201));
        assertEquals(DIG, decide(shelf.north(5).down(5), 202), "real touchdown still counts");
    }
}
