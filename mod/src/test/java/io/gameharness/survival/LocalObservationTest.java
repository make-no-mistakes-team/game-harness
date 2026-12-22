package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskReceipt;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class LocalObservationTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void walkingToANewViewNeedsObservedReversibleStairsAndNeverExcavates() {
        var paths = new Pathfinder();
        var feet = new BlockPos(0, 60, 0);
        for (int rise : List.of(1, 0, -1)) {
            var sight = new Perception(null, false);
            var walk = new LocalObservation.ExitWalk();
            var step = feet.east().up(rise);
            var view = step.east();
            for (var pad : List.of(feet, step)) {
                sight.recordObserved(pad.down(), Blocks.STONE.getDefaultState(), false);
                for (int dy = 0; dy <= 2; dy++) sight.recordObserved(pad.up(dy), Blocks.AIR.getDefaultState(), false);
            }
            assertNull(walk.find("walk", sight, paths, feet, Vec3d.ZERO, 4, p -> !p.equals(step)));
            if (rise != 0) {
                var ceiling = (rise == 1 ? feet : step).up(2);
                sight.recordObserved(ceiling, Blocks.STONE.getDefaultState(), false);
                assertNull(walk.find("walk", sight, paths, feet, Vec3d.ZERO, 4, p -> true));
                sight.recordObserved(ceiling, Blocks.AIR.getDefaultState(), false);
            }
            var plan = walk.find("walk", sight, paths, feet, Vec3d.ZERO, 4, p -> true);
            assertNotNull(plan, "one step to a view at rise " + rise);
            assertEquals(step, plan.bestNode());
            assertTrue(plan.steps().getFirst().toPlace().isEmpty());
            assertTrue(plan.steps().getFirst().toBreak().isEmpty());
            walk.start("walk", plan);
            assertNull(walk.find("walk", sight, paths, step, Vec3d.ZERO, 4, p -> true), "no retracing or guessed floor");
            sight.recordObserved(view.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(view, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(view.up(), Blocks.AIR.getDefaultState(), false);
            assertNull(walk.find("walk", sight, paths, step, Vec3d.ZERO, 1, p -> true), "budget exhausted");
            assertEquals(view, walk.find("walk", sight, paths, step, Vec3d.ZERO, 4, p -> true).bestNode());
            sight.recordObserved(view.north(), Blocks.LAVA.getDefaultState(), false);
            assertNull(walk.find("walk", sight, paths, step, Vec3d.ZERO, 4, p -> true));
        }
    }

    @Test void aRecessedExitUsesTheSameStandingLocationAtDispatchAndFirstInput() {
        var sight = new Perception(null, false);
        var paths = new Pathfinder();
        var feet = new BlockPos(-41, 89, -88);
        var walk = new LocalObservation.ExitWalk();
        for (var pad : List.of(feet, feet.north())) {
            sight.recordObserved(pad.down(), Blocks.SOUL_SAND.getDefaultState(), false);
            sight.recordObserved(pad, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(pad.up(), Blocks.AIR.getDefaultState(), false);
        }
        var contact = sight.walkingFeet(feet.down(), feet.getY() - .125, true);
        assertEquals(feet, contact);
        assertNull(walk.find("field", sight, paths, feet.down(), Vec3d.ZERO, 8, p -> true));
        var first = walk.find("field", sight, paths, contact, Vec3d.ZERO, 8, p -> true);
        assertNotNull(first);
        assertEquals(feet.north(), first.steps().getFirst().to());
        assertTrue(first.steps().getFirst().toBreak().isEmpty());
        assertTrue(first.steps().getFirst().toPlace().isEmpty());
        sight.recordObserved(feet.north(), Blocks.FIRE.getDefaultState(), false);
        assertNull(walk.find("field", sight, paths, contact, Vec3d.ZERO, 8, p -> true));
    }

    @Test void knownSiteSuppressesRepeatedFallbackWithoutSatisfyingAnOrder() {
        var idle = new LocalObservation();
        var orders = new OrderLedger();
        var pending = new ArrayDeque<Task>();
        var receipts = new ArrayList<TaskReceipt>();
        var survey = new Task("survey", EXPLORE, "lava", 200, null, true, "model");
        orders.admit(null, false, pending, List.of(survey), true, Set.of(), 0, 10, t -> false, receipts::add);
        orders.finish(pending.removeFirst(), pending, "completed", "observed a site", 15, t -> false, receipts::add);

        for (int i = 0; i < 58; i++) {
            assertFalse(idle.scout(BlockPos.ORIGIN, true));
            // Even a scout already running when the site appears cannot
            // fill the receipt window or acknowledge a future model order.
            var local = new Task("local-" + i, EXPLORE, "surface", 12, null, true, "local");
            orders.finish(local, pending, "completed", "scout", 20 + i, t -> false, receipts::add);
        }
        for (int i = 0; i < 8; i++) {
            var look = new Task("look-" + i, EXPLORE, "inspect", 1, BlockPos.ORIGIN, true, "local");
            orders.finish(look, pending, "partial", "look", 100 + i * 81, t -> false, receipts::add);
        }
        assertEquals(List.of("survey"), receipts.stream().map(TaskReceipt::id).toList());
        assertEquals(receipts, orders.executionReceipts());
        var next = new Task("next", EXPLORE, "surface", 12, null, true, "model");
        var change = orders.admit(null, false, pending, List.of(next), false, Set.of(), 16, 800, t -> false, receipts::add);
        assertTrue(change.admission().accepted());
        assertSame(next, pending.removeFirst());
        orders.finish(next, pending, "completed", "scouted", 900, t -> false, receipts::add);
        assertEquals("next", receipts.getLast().id());
        var field = new Task("granted", EXPLORE, "surface", 12, null, true, "field");
        orders.finish(field, pending, "completed", "scouted", 1000, t -> false, receipts::add);
        assertEquals("granted", receipts.getLast().id());
    }

    @Test void aDelayedMasonryCheckMayReturnAlongACompleteSameVisitApproach() {
        var idle = new LocalObservation();
        idle.beginTick(0);
        var sight = new Perception(null, false);
        var start = new BlockPos(-12, 21, -32);
        var corner = start.east(3);
        var brick = corner.north(3);
        for (var p : List.of(start, start.east(), start.east(2), corner, corner.north(), corner.north(2), brick)) {
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.down(), (p.equals(brick) ? Blocks.MOSSY_STONE_BRICKS : Blocks.GRANITE)
                .getDefaultState(), false);
        }
        idle.beginTick(536);
        assertFalse(LocalObservation.witnessedMasonry(sight, start, 496));
        assertTrue(idle.canApproachMasonry(sight, start, p -> true));
        assertFalse(idle.canApproachMasonry(sight, start, p -> !p.equals(corner)), "guarded route");
        sight.recordObserved(corner.up(), Blocks.AIR.getDefaultState(), true);
        assertFalse(idle.canApproachMasonry(sight, start, p -> true), "combat-only clearance");
        sight.recordObserved(corner.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(corner.down(), Blocks.WATER.getDefaultState(), false);
        assertFalse(idle.canApproachMasonry(sight, start, p -> true), "changed landing");
        sight.recordObserved(corner.down(), Blocks.GRANITE.getDefaultState(), false);
        assertTrue(idle.canApproachMasonry(sight, start, p -> true));
        idle.clear();
        idle.beginTick(600);
        assertFalse(idle.canApproachMasonry(sight, start, p -> true), "previous visit");
    }

    @Test void theMasonryApproachCannotCrossUnseenGroundOrTravelPastTheSearchRadius() {
        var idle = new LocalObservation();
        idle.beginTick(0);
        var sight = new Perception(null, false);
        var start = new BlockPos(0, 40, 0);
        for (int i = 0; i <= 25; i++) {
            var p = start.east(i);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
            if (i != 2) sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
        }
        sight.recordObserved(start.east(23).down(), Blocks.STONE_BRICKS.getDefaultState(), false);
        assertFalse(idle.canApproachMasonry(sight, start, p -> true));
        sight.recordObserved(start.east(2).down(), Blocks.STONE.getDefaultState(), false);
        assertTrue(idle.canApproachMasonry(sight, start, p -> true));
        sight.recordObserved(start.east(23).down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(start.east(25).down(), Blocks.STONE_BRICKS.getDefaultState(), false);
        assertFalse(idle.canApproachMasonry(sight, start, p -> true));
    }

    @Test void aSecondGrantMayCrossTheJunctionOnlyForANewExit() {
        var sight = new Perception(null, false);
        var paths = new Pathfinder();
        var start = new BlockPos(0, 60, 0);
        var walk = new LocalObservation.ExitWalk();
        for (var pad : List.of(start, start.east())) {
            sight.recordObserved(pad.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(pad, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(pad.up(), Blocks.AIR.getDefaultState(), false);
        }
        walk.start("first", walk.find("first", sight, paths, start, Vec3d.ZERO, 1, p -> true));
        assertNull(walk.find("second", sight, paths, start.east(), Vec3d.ZERO, 4, p -> true));
        var side = start.north();
        sight.recordObserved(side.down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(side, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(side.up(), Blocks.AIR.getDefaultState(), false);
        assertNull(walk.find("first", sight, paths, start.east(), Vec3d.ZERO, 2, p -> true));
        var next = walk.find("second", sight, paths, start.east(), Vec3d.ZERO, 2, p -> true);
        assertEquals(side, next.bestNode());
        assertEquals(2, next.steps().size());
        walk.start("second", next);
        assertNull(walk.find("third", sight, paths, side, Vec3d.ZERO, 4, p -> true));
    }

    @Test void theSamePaidSiteNeedsEvidenceBeforeAnotherLook() {
        var idle = new LocalObservation();
        BlockPos pad = new BlockPos(10, 64, 5);
        var first = new LocalObservation.Site(pad, pad.up(), 1, false, Blocks.STONE);
        assertTrue(idle.inspect(first));
        for (int i = 0; i < LocalObservation.LOOK_TICKS; i++) assertTrue(idle.takeSiteLook());
        for (int i = 0; i < 8; i++) {
            assertFalse(idle.inspect(first));
            assertFalse(idle.takeSiteLook());
        }
        assertFalse(idle.inspect(new LocalObservation.Site(pad, pad.up(), 1, false, null)));
        assertTrue(idle.inspect(new LocalObservation.Site(pad, pad.up(), 1, false, Blocks.AIR)));
        assertTrue(idle.takeSiteLook());
        assertFalse(idle.inspect(first), "alternating old observations do not rearm the same view");
        assertTrue(idle.inspect(new LocalObservation.Site(pad, pad.up(), 2, false, Blocks.AIR)));
        assertTrue(idle.inspect(new LocalObservation.Site(pad.east(), pad.up(), 1, false, Blocks.STONE)));
        idle.clear();
        assertTrue(idle.inspect(first), "new visit");
    }

    @Test void passagePollingDoesNotRenewAnExhaustedLookOrBlockAFieldStart() {
        var idle = new LocalObservation();
        assertTrue(idle.checkPassages(20));
        assertFalse(idle.inspectPassage(null));
        assertFalse(idle.checkPassages(21));
        assertTrue(idle.checkPassages(40));
        assertTrue(idle.inspectPassage(BlockPos.ORIGIN));
        assertFalse(idle.inspectPassage(BlockPos.ORIGIN.east()));
        assertTrue(idle.checkPassages(400));
        assertFalse(idle.inspectPassage(BlockPos.ORIGIN));

        var rules = new FieldWork();
        rules.accept("resupply", false, List.of(new FieldWork.Rule(FieldWork.When.IDLE, GATHER_FOOD, "food", 4)));
        assertNull(rules.choose(true, true, BlockPos.ORIGIN, 401, t -> false, t -> null),
            "an unsafe forage cannot consume the permission");
        var food = rules.choose(true, true, BlockPos.ORIGIN, 402, t -> false, t -> t);
        assertEquals(GATHER_FOOD, food.kind());
        assertFalse(FieldWork.observation(food));
        assertTrue(idle.inspectPassage(BlockPos.ORIGIN.south(9)));
        idle.clear();
        assertNull(idle.passage());
        assertTrue(idle.inspectPassage(BlockPos.ORIGIN));
    }

    @Test void movingWithinOneScoutedAreaDoesNotRestartAFullScout() {
        var idle = new LocalObservation();
        assertTrue(idle.scout(BlockPos.ORIGIN, false));
        idle.endScout(BlockPos.ORIGIN);
        assertFalse(idle.scout(BlockPos.ORIGIN.east(3), false));
        assertTrue(idle.scout(BlockPos.ORIGIN.east(30), false));
        idle.clear();
        assertTrue(idle.scout(BlockPos.ORIGIN, false));
    }
}
