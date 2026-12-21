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

    private void pool(BlockPos source) {
        sight.recordObserved(source, Blocks.WATER.getDefaultState(), false);
        sight.recordObserved(source.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(source.up(2), Blocks.AIR.getDefaultState(), false);
    }

    private CaveExplorer.Entrance approach(BlockPos mouth) {
        var entrance = new CaveExplorer.Entrance(mouth, mouth.getY() - 10, true, 10);
        cave.beginApproachEntrance(entrance, 11);
        return entrance;
    }

    @Test void theDescentOwnsTheNewSearchOriginEvenWhenTheOldEntranceHasAnEasyReturnRoute() {
        var floor = feet.down(10);
        var mouth = feet.east(7);
        var entrance = approach(mouth);
        for (int i = 0; i <= 10; i++) tread(floor.east(i).up(i));
        var back = new Pathfinder().search(sight, null, floor,
            CaveExplorer.entranceGoal(mouth, p -> LavaSurvey.tread(sight, p)), TerrainPassage.WALK);
        assertTrue(back.complete() && back.bestNode().getY() > floor.getY());
        assertFalse(cave.atEntrance(floor, true));
        cave.startEntranceDrop(feet);
        assertTrue(cave.descendingToEntrance());
        assertTrue(cave.landedBelow(floor, true, false, 85));
        assertEquals(EXPLORING_CAVE, cave.mode());
        assertEquals(floor, cave.caveEntryPos());
        assertEquals(floor.getY(), cave.caveDeepestY());
        assertFalse(cave.descendingToEntrance());
        assertFalse(entrance.exhausted);
        var passage = floor.west(7).down(4);
        tread(passage);
        var lead = new Perception.CaveSight(passage, passage.getY(), 0, false, 87);
        assertEquals(passage, cave.breakthrough(List.of(lead), sight, floor, 0, 16, 89));
    }

    @Test void aDryLandingBesideAnObservedPoolCanRequireASecondWaterCell() {
        for (int rise : new int[]{0, 1}) {
            var water = feet.withY(50);
            var landing = water.east(2).up(rise);
            var entrance = approach(landing);
            pool(water);
            pool(water.east());
            tread(landing);
            var paths = new Pathfinder();
            var ordinary = paths.search(sight, null, water,
                CaveExplorer.entranceGoal(landing, p -> LavaSurvey.tread(sight, p)), Pathfinder.Options.travel(0, true));
            assertFalse(ordinary.complete(), "ordinary dry travel may not plan a swim");
            var exit = cave.swimToBank(paths, sight, water, p -> false);
            assertNotNull(exit);
            assertTrue(exit.complete());
            assertEquals(landing, exit.bestNode());
            assertEquals(2, exit.steps().size());
            assertEquals(Pathfinder.MoveKind.SWIM, exit.steps().getFirst().kind());
            assertEquals(rise == 0 ? Pathfinder.MoveKind.WALK : Pathfinder.MoveKind.STEP_UP,
                exit.steps().getLast().kind());
            assertTrue(exit.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
            assertTrue(cave.clearSwim(sight, water, p -> false));
            assertFalse(cave.atEntrance(water, false));
            assertTrue(cave.atEntrance(landing, true));
            assertFalse(entrance.exhausted);
            cave.resetForLife();
        }
    }

    @Test void preferTheCaveBankToTheShoreBehindAndRecheckAfterDisplacement() {
        var water = feet.withY(50);
        var landing = water.east(2);
        approach(landing);
        pool(water);
        pool(water.east());
        tread(landing);
        tread(water.west());
        var plan = cave.swimToBank(new Pathfinder(), sight, water, p -> false);
        assertNotNull(plan);
        assertEquals(landing, plan.bestNode());
        assertTrue(cave.clearSwim(sight, water.east().up(), p -> false));
        assertFalse(cave.clearSwim(sight, water.south(3), p -> false));
        approach(water.west(8));
        assertFalse(cave.swimming(plan));
    }

    @Test void noSwimLaunchForAnUnseenOverheadOrAChannelWithoutAShortExit() {
        var water = feet.withY(50);
        approach(water.east(8));
        pool(water);
        sight.recordObserved(water.east(), Blocks.WATER.getDefaultState(), false);
        sight.recordObserved(water.east().up(), Blocks.AIR.getDefaultState(), false);
        tread(water.east(2));
        var paths = new Pathfinder();
        assertNull(cave.swimToBank(paths, sight, water, p -> false));
        for (int i = 1; i < 8; i++) pool(water.east(i));
        tread(water.east(8));
        assertNull(cave.swimToBank(paths, sight, water, p -> false));
    }

    @Test void wetCompletionKeepsTheSearchBelowTheLipAndNeedsARealDryArrival() {
        var pool = feet.down(10);
        var landing = pool.east(2).up();
        approach(feet.east(7));
        cave.startEntranceDrop(feet);
        assertFalse(cave.landedBelow(pool, false, true, 100));
        assertEquals(APPROACHING_ENTRANCE, cave.mode());
        assertFalse(cave.atEntrance(pool, false));
        pool(pool);
        pool(pool.east());
        tread(landing);
        var exit = cave.swimToBank(new Pathfinder(), sight, pool, p -> false);
        assertNotNull(exit);
        assertEquals(landing, exit.bestNode());
        assertFalse(cave.atEntrance(landing, false));
        assertTrue(cave.atEntrance(landing, true));
        cave.beginExploringCave(landing, 122);
        assertEquals(landing, cave.caveEntryPos());
        assertFalse(cave.swimming(exit));
    }

    @Test void refuseAnUnknownSubmergedObstructedOrUnsafeSwimEvenIfTheBankIsVisible() {
        var water = feet.withY(50);
        var middle = water.east();
        var landing = water.east(2);
        var entrance = approach(landing);
        var paths = new Pathfinder();
        pool(water);
        tread(landing);
        assertNull(cave.swimToBank(paths, sight, water, p -> false));
        pool(middle);
        assertNull(cave.swimToBank(paths, sight, water, middle::equals));
        var plan = cave.swimToBank(paths, sight, water, p -> false);
        assertNotNull(plan);
        assertTrue(cave.swimming(plan));
        assertFalse(cave.clearSwim(sight, water, landing::equals));
        for (var obstruction : List.of(Blocks.WATER, Blocks.STONE)) {
            sight.recordObserved(middle.up(), obstruction.getDefaultState(), false);
            assertFalse(cave.clearSwim(sight, water, p -> false));
            assertNull(cave.swimToBank(paths, sight, water, p -> false));
        }
        pool(middle);
        sight.recordObserved(middle.north(), Blocks.LAVA.getDefaultState(), false);
        assertNull(cave.swimToBank(paths, sight, water, p -> false));
        sight.recordObserved(middle.north(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(water.up(), Blocks.WATER.getDefaultState(), false);
        assertNull(cave.swimToBank(paths, sight, water, p -> false));
        pool(water);
        sight.recordObserved(landing.down(), Blocks.AIR.getDefaultState(), false);
        assertNull(cave.swimToBank(paths, sight, water, p -> false));
        assertFalse(entrance.exhausted);
    }

    @Test void changingApproachOrLandingNearTheOriginalLevelCannotClaimANewCave() {
        var mouth = feet.south(7);
        approach(mouth);
        cave.startEntranceDrop(feet);
        assertFalse(cave.landedBelow(feet.down(), true, false, 12));
        assertEquals(APPROACHING_ENTRANCE, cave.mode());
        cave.startEntranceDrop(feet);
        approach(feet.west(9));
        assertFalse(cave.descendingToEntrance());
        cave.startEntranceDrop(feet);
        cave.resumeSurfaceScout(25);
        assertFalse(cave.landedBelow(feet.down(10), true, false, 30));
        assertEquals(SURFACE_SCOUT, cave.mode());
        assertFalse(cave.descendingToEntrance());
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
