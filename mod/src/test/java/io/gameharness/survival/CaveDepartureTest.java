package io.gameharness.survival;

import static io.gameharness.survival.CaveExplorer.Mode.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class CaveDepartureTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final CaveExplorer cave = new CaveExplorer();
    private final Perception sight = new Perception(null, false);
    private final BlockPos feet = new BlockPos(-32, 64, 18);

    private void tread(BlockPos p) {
        sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
        for (int dy = 0; dy <= 2; dy++) sight.recordObserved(p.up(dy), Blocks.AIR.getDefaultState(), false);
    }

    private void stepIntoPocket() {
        cave.recordPlayerPosition(feet, 0, true, 10);
        cave.beginExploringCave(feet, 10);
        cave.beginGlance(90, 10);
        for (int i = 0; i < 10; i++) assertTrue(cave.tickGlance());
        assertFalse(cave.tickGlance());
    }

    @Test void theApproachCannotCompleteFloatingJustShortOfALanding() {
        var mouth = feet.north();
        var landing = mouth.west();
        var goal = CaveExplorer.entranceGoal(mouth, landing::equals);
        assertFalse(goal.isSatisfied(feet.getX(), feet.getY(), feet.getZ()));
        assertTrue(goal.isSatisfied(landing.getX(), landing.getY(), landing.getZ()));
        assertFalse(CaveExplorer.entranceGoal(mouth, p -> true)
            .isSatisfied(landing.getX(), landing.getY() - 6, landing.getZ()));
    }

    private Pathfinder.Plan resolve(int targetY) {
        var verdict = cave.evaluateCurrentCave(feet.getY(), targetY, false, false, false, 21);
        return TaskRunner.resolvePocket(cave, sight, feet, "iron", targetY, 21, verdict, p -> false);
    }

    @Test void noPassageInAStoneRoomResumesTheRequestedDepthWithoutAnUpwardCut() {
        for (var p : BlockPos.iterate(feet.add(-2, -1, -2), feet.add(2, 4, 2))) {
            boolean room = Math.abs(p.getX() - feet.getX()) < 2 && Math.abs(p.getZ() - feet.getZ()) < 2
                && p.getY() >= feet.getY() && p.getY() < feet.getY() + 3;
            sight.recordObserved(p, (room ? Blocks.AIR : Blocks.STONE).getDefaultState(), false);
        }
        stepIntoPocket();
        assertNull(resolve(58));
        assertEquals(DEEP_BRANCH_MINE, cave.mode());
        assertFalse(cave.readyForLead(feet, 22));
        var goal = CaveExplorer.stairGoal(feet, 58, null);
        assertFalse(goal.isSatisfied(feet.getX(), 68, feet.getZ()));
        assertTrue(goal.isSatisfied(feet.getX(), 58, feet.getZ()));
        assertTrue(goal.heuristic(0, 63, 0) < goal.heuristic(0, 65, 0));
    }

    @Test void theOrdinaryMineGoalCanCutAStairBelowAClosedPocketAfterTheHandoff() {
        // Use soil to exercise the planner without a client inventory.
        for (var p : BlockPos.iterate(feet.add(-1, -8, -1), feet.add(8, 3, 1))) {
            boolean room = p.getX() <= feet.getX() + 1 && p.getY() >= feet.getY() && p.getY() < feet.getY() + 3;
            sight.recordObserved(p, (room ? Blocks.AIR : Blocks.DIRT).getDefaultState(), false);
        }
        stepIntoPocket();
        assertNull(resolve(58));
        assertEquals(DEEP_BRANCH_MINE, cave.mode());
        var plan = new Pathfinder().search(sight, null, feet, CaveExplorer.stairGoal(feet, 58, null),
            Pathfinder.Options.mining(0, true, true));
        assertTrue(plan.complete());
        assertEquals(58, plan.bestNode().getY());
        assertTrue(plan.steps().stream().allMatch(step -> step.to().getY() <= step.from().getY()));
        assertTrue(plan.steps().stream().anyMatch(step -> step.kind() == Pathfinder.MoveKind.STAIR_DOWN));
    }

    private BlockPos openMouth() {
        for (int i = 0; i <= 8; i++) tread(feet.east(i).up(i));
        var open = feet.east(8).up(8);
        tread(open.east());
        cave.recordPlayerPosition(open, 15, false, 3);
        stepIntoPocket();
        return open;
    }

    @Test void aWalkedSunnyMouthAloneCannotJustifyUndoingTheDescent() {
        var open = openMouth();
        var shadow = open.north(32).down(2);
        cave.ingestObservations(List.of(new Perception.CaveSight(shadow, 22, 3, true, 5)), open, 15, 11);
        assertNotNull(cave.pickBestSurfaceEntrance(open));
        assertNull(resolve(16));
        assertEquals(DEEP_BRANCH_MINE, cave.mode());
        var entrance = cave.pickBestSurfaceEntrance(open);
        cave.beginApproachEntrance(entrance, 25);
        var oldMouth = open.west().down();
        cave.recordPlayerPosition(oldMouth, 3, true, 30);
        assertFalse(cave.atEntrance(oldMouth, true));
        assertFalse(cave.atEntrance(shadow, false));
        assertTrue(cave.atEntrance(shadow.south(), true));
    }

    @Test void aHigherRequestCanUseTheOpenWayBackAndMustReachTheDryOutsideTread() {
        var open = openMouth();
        var walk = resolve(72);
        assertNotNull(walk);
        assertEquals(open, walk.bestNode());
        assertTrue(walk.complete() && walk.observedTravel());
        assertTrue(walk.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        assertEquals(EXITING_SHALLOW_CAVE, cave.advanceDeparture(sight, open.west().down(), "iron",
            72, 81, walk, true, true, false), "early sky light");
        assertEquals(EXITING_SHALLOW_CAVE, cave.advanceDeparture(sight, open, "iron",
            72, 82, walk, false, true, false), "in the air");
        assertEquals(SURFACE_SCOUT, cave.advanceDeparture(sight, open, "iron", 72, 84, walk, true, true, false));
        assertNull(cave.caveEntryPos());
        assertTrue(cave.isNearExhaustedEntrance(feet, 18));
    }

    @Test void aSingleExposedCellOrChangedExitCannotDeclareSurfaceArrival() {
        var open = openMouth();
        var walk = resolve(72);
        assertNotNull(walk);
        sight.recordObserved(open.east(), Blocks.STONE.getDefaultState(), false);
        assertEquals(DEEP_BRANCH_MINE, cave.advanceDeparture(sight, open, "iron", 72, 88, walk, true, true, false));
        cave.beginExploringCave(feet, 99);
        assertNull(TaskRunner.resolvePocket(cave, sight, feet, "iron", 72, 100,
            cave.evaluateCurrentCave(64, 72, false, false, 100), p -> false));
    }

    private BlockPos otherCave() {
        for (int i = 0; i <= 16; i++) tread(feet.south(i).up(Math.min(i, 2) - Math.max(0, i - 6)));
        var lower = feet.south(16).down(8);
        cave.ingestObservations(List.of(new Perception.CaveSight(lower, lower.getY(), 0, true, 5)), feet, 12, 5);
        stepIntoPocket();
        return lower;
    }

    @Test void anObservedRouteCanClimbPastAnOpeningToEnterADifferentDeeperPassage() {
        var lower = otherCave();
        var walk = resolve(16);
        assertNotNull(walk);
        assertEquals(lower, walk.bestNode());
        assertEquals(feet.south().up(), walk.steps().getFirst().to());
        assertTrue(walk.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        assertEquals(EXITING_SHALLOW_CAVE, cave.advanceDeparture(sight, feet.south(3).up(2), "iron",
            16, 44, walk, true, true, false));
        assertEquals(EXPLORING_CAVE, cave.advanceDeparture(sight, lower, "iron",
            16, 151, walk, true, false, false));
        assertEquals(lower, cave.caveEntryPos());
        assertEquals(lower, cave.activeEntrance().pos);
    }

    @Test void aSingleWalkableRiserStillAllowsTheDeeperDestination() {
        var lower = otherCave();
        sight.recordObserved(feet.south(3).up(2), Blocks.STONE.getDefaultState(), false);
        var path = resolve(16);
        assertNotNull(path);
        assertEquals(lower, path.bestNode());
        assertTrue(path.steps().stream().anyMatch(step -> step.to().equals(feet.south(3).up(3))));
    }

    @Test void wetBlockedOrThreatenedStepsCannotStartTheExit() {
        otherCave();
        var crossing = feet.south(3).up(2);
        var verdict = cave.evaluateCurrentCave(64, 16, false, false, 21);
        assertNull(TaskRunner.resolvePocket(cave, sight, feet, "iron", 16, 21, verdict, crossing::equals));
        assertEquals(DEEP_BRANCH_MINE, cave.mode());
        for (var obstruction : List.of(Blocks.WATER, Blocks.STONE, Blocks.LAVA)) {
            cave.beginExploringCave(feet, 28);
            // The one-block stone riser is walkable. Close the head cell too.
            sight.recordObserved(crossing, obstruction.getDefaultState(), false);
            sight.recordObserved(crossing.up(), obstruction.getDefaultState(), false);
            assertNull(TaskRunner.resolvePocket(cave, sight, feet, "iron", 16, 33, verdict, p -> false));
            assertEquals(DEEP_BRANCH_MINE, cave.mode());
        }
    }

    @Test void anOpenMouthWithADepthEstimateStillNeedsAConnectedPath() {
        var open = openMouth();
        var lower = feet.south(18).down(10);
        tread(lower);
        cave.ingestObservations(List.of(new Perception.CaveSight(lower, lower.getY(), 0, true, 12)), open, 15, 12);
        assertNotNull(cave.observedTread(sight, lower));
        assertNull(resolve(16), "unknown intervening ground");
        assertEquals(DEEP_BRANCH_MINE, cave.mode());
    }

    @Test void doNotAbandonAGoodDepthForTheSameEntranceOrAnOvershoot() {
        var lower = otherCave();
        var entrance = cave.pickBestSurfaceEntrance(feet);
        cave.beginApproachEntrance(entrance, 15);
        cave.beginExploringCave(feet, 16);
        assertNull(resolve(16));
        assertEquals(DEEP_BRANCH_MINE, cave.mode());
        cave.resetForLife();
        otherCave();
        assertNotNull(cave.observedTread(sight, lower));
        assertNull(resolve(61), "the alternate floor is further from the requested depth");
        assertEquals(DEEP_BRANCH_MINE, cave.mode());
    }

    @Test void aStaleOrReplacedWalkDoesNotAuthorizeBlindClimbing() {
        var lower = otherCave();
        for (int i = 0; i < 5; i++) {
            cave.beginExploringCave(feet, 10);
            tread(lower);
            var walk = resolve(16);
            assertNotNull(walk);
            if (i == 4) sight.recordObserved(lower, Blocks.WATER.getDefaultState(), false);
            assertEquals(DEEP_BRANCH_MINE, cave.advanceDeparture(sight, feet, "iron",
                i == 0 ? 58 : 16, i == 1 ? 500 : 50, i == 2 ? null : walk, true, false, i == 3));
        }
    }

    @Test void aProductiveFrontierOrVisibleOreKeepsControlEvenWithABetterEntrance() {
        otherCave();
        var frontier = feet.west(6).down(3);
        cave.setActiveFrontier(frontier);
        for (boolean ore : new boolean[]{true, false}) {
            var verdict = cave.evaluateCurrentCave(64, 16, !ore, ore, false, 21);
            assertNull(TaskRunner.resolvePocket(cave, sight, feet, "iron", 16, 21, verdict, p -> false));
            assertEquals(EXPLORING_CAVE, cave.mode());
            assertEquals(frontier, cave.activeFrontier());
        }
        cave.beginExploringCave(feet, 10, true);
        assertNull(resolve(16));
        assertEquals(DEEP_BRANCH_MINE, cave.mode());
    }
}
