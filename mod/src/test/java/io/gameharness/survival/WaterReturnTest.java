package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayDeque;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class WaterReturnTest {
    private static final BlockPos BOTTOM = new BlockPos(0, 35, -5);
    private static final BlockPos SOURCE = new BlockPos(-15, 62, -2);
    private final TravelProgress travel = new TravelProgress();
    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();
    private final WaterSearch water = new WaterSearch();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static TaskRunner.Task refill(BlockPos source) {
        return new TaskRunner.Task("water", TaskRunner.TaskKind.FILL_WATER, "water", 1, source, true, "model");
    }

    private void tread(BlockPos pos) {
        sight.recordObserved(pos.down(), Blocks.DEEPSLATE.getDefaultState(), false);
        for (int h = 0; h <= 2; h++) sight.recordObserved(pos.up(h), Blocks.AIR.getDefaultState(), false);
    }

    private BlockPos stair(int i) {
        return BOTTOM.south(Math.min(14, i)).west(Math.max(0, i - 14)).up(i);
    }

    private void descend() {
        travel.begin(stair(26), null, 0);
        for (int i = 26; i >= 0; i--) {
            tread(stair(i));
            travel.observe(stair(i), true, 27 - i, 27 - i, false);
        }
        sight.recordObserved(SOURCE, Blocks.WATER.getDefaultState(), false);
        travel.begin(BOTTOM, null, 100);
        travel.observe(BOTTOM, true, 100, 0, true);
    }

    private WaterSearch.Approach next(TaskRunner.Task order, BlockPos feet, int tick, Pathfinder.Plan current) {
        return water.destination(order, sight, travel, paths, null, feet, null, true, tick, current, p -> false);
    }

    @Test void delayedExplicitOrderGoesFromPlanAdmissionToWalkedStairsToANearerBankAndRayCheck() {
        var proposal = StrategistBridge.parsePlan("""
            {"v":2,"run":"fixture","planId":"return","basisLife":2,"basisVisit":4,"basisTick":40,
             "basisDimension":"minecraft:overworld","basisWorkIds":[],"replaceQueue":true,
             "goalComplete":false,"tasks":[
             {"kind":"craft","target":"bucket","count":1,"x":null,"y":null,"z":null,"dependsOnPrevious":false},
             {"kind":"fill_water","target":"water","count":1,"x":-15,"y":62,"z":-2,"dependsOnPrevious":true}]}
            """, "fixture");
        assertEquals("", proposal.invalid());
        var gui = new GuiHands(null);
        var reflexes = new SurvivalReflexes(null, null, null, gui, null);
        var actor = new TaskRunner(null, null, sight, paths, new RouteExecutor(null, null, sight),
            gui, reflexes, null, null, null, "custom");
        assertTrue(proposal.admit(actor, 2, "minecraft:overworld", 4, 41).accepted());
        descend();
        var order = water.admit(actor.queuedTasks().getLast(), sight, travel, Vec3d.ofBottomCenter(BOTTOM));
        assertEquals("return-1", order.prerequisite());
        assertEquals(SOURCE, order.pos());
        assertNull(water.choose(BOTTOM, null, SOURCE, sight.observedWater(), sight::getObserved, true, 100));
        var feet = BOTTOM;
        int elapsed = 0;
        int legs = 0;
        while (feet.getY() < 59) {
            var approach = next(order, feet, 100 + elapsed, null);
            var plan = approach.stairs();
            assertNotNull(plan);
            assertTrue(travel.retracing(plan));
            assertTrue(plan.complete());
            for (var step : plan.steps()) {
                assertTrue(step.toBreak().isEmpty() && step.toPlace().isEmpty());
                feet = step.to();
                elapsed += 24;
                int credit = travel.observe(feet, true, 100 + elapsed, elapsed, true);
                assertFalse(water.expired(true, elapsed, credit));
            }
            assertTrue(++legs <= 4);
        }
        assertTrue(elapsed > 440);
        var nearby = feet.west(2);
        sight.recordObserved(nearby, Blocks.WATER.getDefaultState(), false);
        var approach = next(order, feet, 101 + elapsed, null);
        assertNull(approach.stairs());
        assertEquals(nearby, approach.target());
        var eye = Vec3d.ofBottomCenter(feet).add(0, 1.62, 0);
        assertNull(water.reachable(sight, eye, null, 102 + elapsed, p -> null));
        var hit = water.reachable(sight, eye, null, 103 + elapsed, p -> WaterSearch.contact(eye, p, q -> true));
        assertEquals(nearby, hit.cell());
    }

    @Test void genericFieldAndPassByRefillsDoNotSpendAnAscent() {
        descend();
        assertNull(next(refill(null), BOTTOM, 101, null).stairs());
        var field = new TaskRunner.Task("field", TaskRunner.TaskKind.FILL_WATER, "water", 1, SOURCE, true, "field");
        assertNull(next(field, BOTTOM, 102, null).stairs());
        var dig = new TaskRunner.Task("down", TaskRunner.TaskKind.DIG_DOWN, "dig", -50, null, true, "model");
        var stop = refill(SOURCE);
        water.stop.appended(dig, stop);
        var queue = new ArrayDeque<TaskRunner.Task>();
        queue.add(stop);
        assertEquals(stop, water.stop.due(queue, dig, BOTTOM.getY()));
        water.stop.promote(queue, dig);
        assertNull(next(stop, BOTTOM, 103, null).stairs());
        assertTrue(water.expired(true, 450, 450));
    }

    @Test void aCoordinateFlowOrWaterWithoutAnUpperLandingDoesNotAuthorizeBlindClimbing() {
        sight.recordObserved(SOURCE, Blocks.WATER.getDefaultState(), false);
        assertNull(next(refill(SOURCE), BOTTOM, 1, null).stairs());
        descend();
        sight.recordObserved(SOURCE, Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 4), false);
        assertNull(next(refill(SOURCE), BOTTOM, 101, null).stairs());
        sight.recordObserved(SOURCE, Blocks.AIR.getDefaultState(), false);
        assertNull(next(refill(SOURCE), BOTTOM, 102, null).stairs());
        sight.recordObserved(SOURCE, Blocks.WATER.getDefaultState(), false);
        assertNull(water.destination(refill(SOURCE), sight, travel, paths, null, BOTTOM, null, false, 103,
            null, p -> false).stairs());
        assertNull(water.destination(refill(SOURCE), sight, travel, paths, null, BOTTOM, null, true, 104,
            null, SOURCE::equals).stairs());
    }

    @Test void nearerWaterWinsOnTheFlightUnlessItsApproachIsUnsafe() {
        descend();
        var work = refill(SOURCE);
        var plan = next(work, BOTTOM, 101, null).stairs();
        var near = stair(6).east(5);
        sight.recordObserved(near, Blocks.WATER.getDefaultState(), false);
        sight.recordObserved(near.south(), Blocks.LAVA.getDefaultState(), false);
        assertSame(plan, next(work, stair(6), 140, plan).stairs());
        sight.recordObserved(near.south(), Blocks.STONE.getDefaultState(), false);
        var diverted = next(work, stair(6), 150, plan);
        assertNull(diverted.stairs());
        assertEquals(near, diverted.target());
    }

    @Test void interruptedOrderReplansFromCurrentFootingAndRejectsChangedTreadsAndMissingWater() {
        descend();
        var order = refill(SOURCE);
        var first = next(order, BOTTOM, 102, null).stairs();
        assertNotNull(first);
        water.endTask();
        travel.observe(stair(4), true, 130, 30, true);
        travel.begin(stair(4), null, 350);
        travel.observe(stair(4), true, 350, 0, true);
        var resumed = next(order, stair(4), 351, null).stairs();
        assertNotNull(resumed);
        assertNotSame(first, resumed);
        assertEquals(stair(4), resumed.steps().getFirst().from());
        sight.recordObserved(stair(9).down(), Blocks.AIR.getDefaultState(), false);
        assertNull(next(order, stair(4), 352, resumed).stairs());
        tread(stair(9));
        sight.recordObserved(SOURCE, Blocks.AIR.getDefaultState(), false);
        assertNull(next(order, stair(4), 540, resumed).stairs());
        assertTrue(water.expired(true, 2000, 2000));
    }

    @Test void onlyAKnownBankByTheWalkedExitKeepsAnOtherwiseDistantOrder() {
        var remote = stair(26).west(18);
        var order = refill(remote);
        var from = Vec3d.ofBottomCenter(BOTTOM);
        sight.recordObserved(remote, Blocks.WATER.getDefaultState(), false);
        assertNull(water.admit(order, sight, travel, from).pos());
        descend();
        assertSame(order, water.admit(order, sight, travel, from));
        assertNotNull(next(order, BOTTOM, 101, null).stairs());
        var wrongSide = BOTTOM.east(30).up(27);
        sight.recordObserved(wrongSide, Blocks.WATER.getDefaultState(), false);
        assertNull(water.admit(refill(wrongSide), sight, travel, from).pos());
        sight.recordObserved(remote, Blocks.AIR.getDefaultState(), false);
        assertNull(water.admit(order, sight, travel, from).pos());
    }

    @Test void lostFirstStepNeedsARealBlockAndAWitnessedLanding() {
        descend();
        var missing = stair(1).down();
        sight.recordObserved(missing, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(missing.down(), Blocks.STONE.getDefaultState(), false);
        var landing = travel.waterLanding(sight, BOTTOM, SOURCE);
        assertNotNull(landing);
        var empty = travel.waterStairs(paths, sight, null, BOTTOM, landing, 101, 0);
        assertTrue(empty == null || !empty.complete());
        var repaired = travel.waterStairs(paths, sight, null, BOTTOM, landing, 300, 1);
        assertNotNull(repaired);
        assertTrue(repaired.complete());
        assertTrue(repaired.steps().stream().anyMatch(step -> step.toPlace().contains(missing)));
        assertTrue(WaterSearch.safeStairs(sight, repaired, p -> false));
        sight.recordObserved(missing.down(), Blocks.WATER.getDefaultState(), false);
        assertFalse(WaterSearch.safeStairs(sight, repaired, p -> false));
        var wet = travel.waterStairs(paths, sight, null, BOTTOM, landing, 301, 1);
        assertTrue(wet == null || !wet.complete());
    }

    @Test void localFirstAndFreshRouteChecksApplyToUnseenHazardsAndPursuit() {
        descend();
        var near = BOTTOM.west(4);
        sight.recordObserved(near, Blocks.WATER.getDefaultState(), false);
        var local = next(refill(SOURCE), BOTTOM, 101, null);
        assertEquals(near, local.target());
        assertNull(local.stairs());
        water.reject(near, 105);
        var plan = next(refill(SOURCE), BOTTOM, 106, null).stairs();
        assertNotNull(plan);
        assertFalse(WaterSearch.safeStairs(sight, plan, stair(5)::equals));
        sight.recordObserved(stair(8).east(), Blocks.LAVA.getDefaultState(), false);
        assertFalse(WaterSearch.safeStairs(sight, plan, p -> false));
        assertNull(next(refill(SOURCE), BOTTOM, 107, plan).stairs());
    }

    @Test void displacementCannotReuseTheRouteFromTheOldPosition() {
        descend();
        var work = refill(SOURCE);
        var plan = next(work, BOTTOM, 101, null).stairs();
        assertNotNull(plan);
        var displaced = BOTTOM.east(8);
        tread(displaced);
        travel.observe(displaced, true, 110, 10, true);
        assertNull(next(work, displaced, 111, plan).stairs());
        water.endTask();
        assertTrue(water.expired(true, 450, 450), "replacing work must clear the prior ascent credit");
    }
}
