package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class RouteDetourTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos start = new BlockPos(-29, 24, 4);
    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();
    private final RouteMemory memory = new RouteMemory();

    private void tread(BlockPos p) {
        sight.recordObserved(p.down(), Blocks.BEDROCK.getDefaultState(), false);
        for (int i = 0; i <= 3; i++) sight.recordObserved(p.up(i), Blocks.AIR.getDefaultState(), false);
    }

    private Pathfinder.Plan path(BlockPos end) {
        paths.setRouteMemory(memory);
        return paths.search(sight, null, start, Pathfinder.Goal.near(end, 0), Pathfinder.Options.mining(3, false, true));
    }

    @Test void aFailedWalkDoesNotAuthorizeAPillarAndDropAcrossTheSameEdge() {
        var end = start.east(6);
        for (int i = 0; i <= 6; i++) tread(start.east(i));
        var walk = path(end);
        assertTrue(walk.complete());
        assertEquals(Pathfinder.MoveKind.WALK, walk.steps().getFirst().kind());
        memory.block(walk.steps().getFirst(), 15);
        assertTrue(path(end).isEmpty(), "standing taller cannot fix the same obstructed walk");
        for (int i = 0; i <= 2; i++) tread(start.east(i).north());
        var flank = path(end);
        assertTrue(flank.complete());
        assertEquals(start.north(), flank.steps().getFirst().to());
        assertTrue(flank.steps().stream().allMatch(s -> s.toPlace().isEmpty()));
        memory.expire(180);
        assertEquals(start.east(), path(end).steps().getFirst().to());
    }

    @Test void aPillarWithAnActualHigherExitRemainsAvailable() {
        tread(start);
        var high = start.east().up(2);
        tread(high);
        sight.recordObserved(start.east(), Blocks.BEDROCK.getDefaultState(), false);
        var climb = path(high);
        assertTrue(climb.complete());
        assertEquals(List.of(Pathfinder.MoveKind.PILLAR, Pathfinder.MoveKind.STEP_UP),
            climb.steps().stream().map(Pathfinder.Step::kind).toList());
    }

    private CaveJourney survey(BlockPos from, BlockPos clue) {
        var journey = new CaveJourney();
        var seek = new TaskRunner.Task("view", TaskRunner.TaskKind.EXPLORE,
            "seek:new passage", 32, clue.withY(from.getY()), true, "model");
        assertTrue(journey.admit(seek, Vec3d.ofBottomCenter(from), true, true));
        journey.observe(Vec3d.ofBottomCenter(from), "basalt_deltas", 0, 1);
        journey.plan(from, List.of(new Perception.CaveSight(clue, 0, 0, false, 1)), p -> p, p -> true, false);
        assertEquals(clue, journey.target());
        return journey;
    }

    @Test void scoutFromTheLipUntilAWitnessedReturnOpensThenTakeThoseStairs() {
        var lip = start.east(4);
        var shelf = lip.east().down(2);
        var clue = shelf.east(7);
        for (int i = 0; i <= 4; i++) tread(start.east(i));
        for (int i = 0; i <= 7; i++) tread(shelf.east(i));
        var survey = survey(start, clue);
        var options = Pathfinder.Options.travel(0, true);
        var walk = paths.search(sight, null, start, survey.goal(start, sight, p -> true), options);
        assertFalse(walk.complete());
        assertEquals(lip, walk.bestNode());
        assertTrue(paths.search(sight, null, lip, survey.goal(lip, sight, p -> true), options).isEmpty());
        assertTrue(paths.search(sight, null, lip, Pathfinder.Goal.near(shelf, 0), options).complete(),
            "a specific destination still allows a safe two-block drop");
        var switchback = lip.north().down();
        tread(switchback);
        tread(shelf.north());
        var out = paths.search(sight, null, lip, survey.goal(lip, sight, p -> true), options);
        assertTrue(out.complete());
        assertEquals(switchback, out.steps().getFirst().to());
        var home = paths.search(sight, null, out.bestNode(), Pathfinder.Goal.near(start, 0), TerrainPassage.WALK);
        assertTrue(home.complete());
        assertTrue(home.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        sight.recordObserved(switchback.down(), Blocks.LAVA.getDefaultState(), false);
        assertTrue(paths.search(sight, null, lip, survey.goal(lip, sight, p -> true), options).isEmpty());
    }

    @Test void anUnknownHoleCannotBecomeASurveyLandingOrAJustificationForBuilding() {
        var lip = start.east(4);
        var hole = lip.east();
        var clue = start.east(12);
        for (int i = 0; i <= 4; i++) tread(start.east(i));
        for (int i = 1; i <= 7; i++) tread(hole.east(i));
        for (int y = -1; y <= 2; y++) sight.recordObserved(hole.up(y), Blocks.AIR.getDefaultState(), false);
        var journey = survey(start, clue);
        var options = Pathfinder.Options.travel(8, true);
        var leg = paths.search(sight, null, start, journey.goal(start, sight, p -> true), options);
        assertEquals(lip, leg.bestNode());
        assertFalse(leg.complete());
        assertTrue(leg.steps().stream().allMatch(s -> s.toPlace().isEmpty()));
        var sheltered = paths.search(sight, null, start, journey.goal(start, sight, p -> !p.equals(lip)), options);
        assertEquals(lip.west(), sheltered.bestNode(), "partial progress must use the same safe endpoint check");
        assertTrue(paths.search(sight, null, lip, journey.goal(lip, sight, p -> true), options).isEmpty());
        sight.recordObserved(hole.down(2), Blocks.STONE.getDefaultState(), false);
        var onward = paths.search(sight, null, lip, journey.goal(lip, sight, p -> true), options);
        assertTrue(onward.complete());
        assertEquals(hole.down(), onward.steps().getFirst().to());
        assertTrue(paths.search(sight, null, onward.bestNode(), Pathfinder.Goal.near(lip, 0), TerrainPassage.WALK).complete());
    }

    @Test void aSingleWideDescendingFlightHasAReverseWalkInEveryDirection() {
        for (var dir : Direction.Type.HORIZONTAL) {
            var from = start.offset(dir, 15);
            for (int i = 0; i <= 8; i++) tread(from.offset(dir, i).down(i));
            var end = from.offset(dir, 8).down(8);
            var journey = survey(from, end);
            var leg = paths.search(sight, null, from, journey.goal(from, sight, p -> true), TerrainPassage.WALK);
            assertTrue(leg.complete());
            assertTrue(leg.steps().size() >= 6);
            assertTrue(leg.steps().stream().allMatch(s -> s.kind() == Pathfinder.MoveKind.DROP));
            var home = paths.search(sight, null, leg.bestNode(), Pathfinder.Goal.near(from, 0), TerrainPassage.WALK);
            assertTrue(home.complete());
            assertTrue(home.steps().stream().allMatch(s -> s.kind() == Pathfinder.MoveKind.STEP_UP));
        }
    }

    @Test void walkingInsideTheRadiusWithOnlyTheHeelOnTheUpperBlockIsNotArrival() {
        var executor = new RouteExecutor(null, null, sight);
        var lower = start.south().down();
        tread(start);
        tread(lower);
        for (var kind : List.of(Pathfinder.MoveKind.STAIR_DOWN, Pathfinder.MoveKind.DROP)) {
            var drop = new Pathfinder.Step(start, lower, kind, List.of(), List.of(), 8);
            executor.setPlan(new Pathfinder.Plan(List.of(drop), true, lower, true));
            assertTrue(executor.overLanding(lower.up()));
            assertFalse(TaskRunner.atWaypoint(executor, lower.up(), lower.south(), 2, true));
            assertFalse(TaskRunner.atWaypoint(executor, lower, lower.south(), 2, false));
            assertTrue(TaskRunner.atWaypoint(executor, lower, lower.south(), 2, true));
        }
    }
}
