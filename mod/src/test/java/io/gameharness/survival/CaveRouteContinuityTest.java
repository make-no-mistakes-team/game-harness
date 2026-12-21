package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class CaveRouteContinuityTest {
    @BeforeAll
    static void bootstrap() {
        VanillaTags.load();
    }

    @Test
    void aWallSightNeedsADryTreadAndMustYieldToNewHazardObservations() {
        var cave = new CaveExplorer();
        var sight = new Perception(null, false);
        var air = new BlockPos(-443, 52, -55);
        sight.recordObserved(air, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(air.down(2), Blocks.STONE.getDefaultState(), false);
        assertNull(cave.observedTread(sight, air), "unknown intervening cell");
        sight.recordObserved(air.down(), Blocks.AIR.getDefaultState(), false);
        assertEquals(air.down(), cave.observedTread(sight, air));
        sight.recordObserved(air.down(), Blocks.WATER.getDefaultState(), false);
        assertNull(cave.observedTread(sight, air));
        sight.recordObserved(air.down(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(air.down().east(), Blocks.LAVA.getDefaultState(), false);
        assertNull(cave.observedTread(sight, air));
    }

    @Test
    void aLowerRavineDoesNotOutrankThePassageAtRequestedIronDepth() {
        var feet = new BlockPos(0, 40, 0);
        var shelf = new CaveExplorer.FrontierCandidate(feet.east(8).down(24), 0, true, false, false);
        var abyss = new CaveExplorer.FrontierCandidate(feet.east(8).down(48), 0, true, false, true);
        assertEquals(shelf.pos(), CaveExplorer.scoreBestFrontier(List.of(abyss, shelf), feet, -90, 16));
    }

    @Test
    void aBlockedStaircaseReportsOnceRatherThanPoisoningEveryLaterOrder() {
        var cave = new CaveExplorer();
        var feet = new BlockPos(-443, 65, -55);
        cave.beginExploringCave(feet, 1);
        for (int i = 0; i < 65; i++) cave.trackSearchProgress(feet, 0);
        cave.finishCaveIntoDeepMine(feet, 66);
        assertTrue(cave.searchStalled());
        assertFalse(cave.takeSearchBlockage(), "give the staircase a chance to start");
        for (int i = 0; i < 65; i++) cave.trackSearchProgress(feet, 0);
        assertTrue(cave.takeSearchBlockage());
        assertFalse(cave.takeSearchBlockage());
        assertFalse(cave.readyForLead(feet, 140));
    }

    @Test
    void retiringAStalledRavineDoesNotEraseAnIndependentApproach() {
        var cave = new CaveExplorer();
        var feet = new BlockPos(0, 68, 0);
        var first = new Perception.CaveSight(feet.north(12).down(8), 34, 3, true, 10);
        var other = new Perception.CaveSight(feet.south(22).down(6), 55, 6, false, 10);
        cave.ingestObservations(List.of(first, other), feet, 15, 10);
        cave.beginApproachEntrance(cave.pickBestSurfaceEntrance(feet), 10);
        cave.beginExploringCave(first.pos(), 20);
        cave.finishCaveIntoDeepMine(first.pos(), 30);
        cave.ingestObservations(List.of(first), feet, 15, 40);
        assertEquals(other.pos(), cave.pickBestSurfaceEntrance(feet).pos);
    }

    @Test
    void anExhaustedPocketCannotStealBackTheStaircaseWithoutMovement() {
        var cave = new CaveExplorer();
        var feet = new BlockPos(-10, -24, -131);
        cave.beginExploringCave(feet, 10, true);
        cave.beginGlance(90, 8);
        cave.finishCaveIntoDeepMine(feet, 12);
        assertFalse(cave.tickGlance());
        for (int tick = 13; tick < 600; tick++) {
            assertFalse(cave.readyForLead(feet, tick));
            assertFalse(cave.readyForLead(feet.north(), tick));
        }
        assertTrue(cave.readyForLead(feet.down(4), 90), "new stratum can reveal a real opening");
        cave.resetForLife();
        assertTrue(cave.readyForLead(feet, 100));
    }

    @Test
    void changingFrontiersAndModesAtTheSameWallDoesNotBuyMoreTime() {
        var cave = new CaveExplorer();
        var feet = new BlockPos(-443, 65, -55);
        cave.beginExploringCave(feet, 1);
        for (int tick = 1; tick <= 70; tick++) {
            if (tick % 15 == 0) {
                cave.beginExploringCave(feet, tick, true);
                cave.setActiveFrontier(feet.east(8).down(10 + tick % 7));
            }
            cave.trackSearchProgress(tick % 2 == 0 ? feet : feet.west(), 0);
        }
        assertTrue(cave.searchStalled());
        cave.trackSearchProgress(feet, 1);
        assertFalse(cave.searchStalled(), "a confirmed cut advances excavation");
        for (int i = 0; i < 80; i++) cave.trackSearchProgress(feet.east(i / 10), 1);
        assertFalse(cave.searchStalled());
    }

    @Test
    void ungroundedAirAndDistantGlowCannotKeepAnEmptyPocketAlive() {
        var cave = new CaveExplorer();
        var feet = new BlockPos(0, -24, 0);
        cave.beginExploringCave(feet, 100, true);
        var air = new CaveExplorer.FrontierCandidate(feet.north(6).down(16), 0, false, false, true);
        var tread = new CaveExplorer.FrontierCandidate(feet.east(5).down(), 3, true, false, false);
        assertEquals(tread.pos(), CaveExplorer.scoreBestFrontier(List.of(air, tread), feet, 0, -54));
        assertNull(CaveExplorer.scoreBestFrontier(List.of(air), feet, 0, -54));
        assertEquals(CaveExplorer.CaveVerdict.TRANSITION_DEEP_MINE,
            cave.evaluateCurrentCave(-24, -54, false, false, true, 120));
        var retired = feet.north(6);
        var fresh = feet.south(12);
        cave.markFrontierUnreachable(retired);
        var sight = new Perception(null, false);
        for (var point : List.of(retired, fresh, feet.east(40))) {
            sight.recordObserved(point, Blocks.AIR.getDefaultState(), false);
            sight.recordCaveFace(Blocks.STONE.getDefaultState(), point, feet, feet.toCenterPos(), 0, 9, 120);
        }
        assertEquals(fresh, cave.nearbyGlow(sight, feet, Set.of(), 120));
        assertNull(cave.nearbyGlow(sight, feet, Set.of(fresh), 120));
    }

    @Test
    void barrenSearchTurnsIntoFreshRockThenYieldsButANewStratumHasItsOwnBudget() {
        var cave = new CaveExplorer();
        var sight = new Perception(null, false);
        var floor = new BlockPos(-20, -54, 30);
        var first = cave.probeWaypoint("lava", -54, floor, 20, Direction.NORTH, sight);
        assertTrue(first.getZ() < floor.getZ());
        var turn = cave.probeWaypoint("lava", -54, first, 36, Direction.NORTH, sight);
        assertNotEquals(first.getX(), turn.getX(), "inspect another face before calling the entire pocket barren");
        assertNull(cave.probeWaypoint("lava", -54, turn, 52, Direction.NORTH, sight));
        assertNull(cave.probeWaypoint("lava", -54, floor, 65, Direction.WEST, sight), "no refill on task replacement");
        var lower = turn.down(4);
        assertEquals(-58, cave.probeWaypoint("lava", -58, lower, 74, Direction.SOUTH, sight).getY());
        assertNotNull(cave.probeWaypoint("lava", -39, floor.up(15), 160, Direction.NORTH, sight));
        assertNotNull(cave.probeWaypoint("lava", -35, floor.up(19), 200, Direction.NORTH, sight));
        assertNotNull(cave.probeWaypoint("lava", -54, floor.east(30), 210, Direction.WEST, sight));
        assertNull(cave.probeWaypoint("iron", 40, floor.up(94), 220, Direction.EAST, sight));
    }

    @Test
    void aLookBackAtTheLevelMineDoesNotReverseTheCurrentProbeWithoutAnotherOpening() {
        var cave = new CaveExplorer();
        var sight = new Perception(null, false);
        var origin = new BlockPos(-17, -54, 37);
        cave.finishCaveIntoDeepMine(origin, 60);
        var ahead = cave.probeWaypoint("lava", -54, origin, 0, Direction.EAST, sight);
        assertTrue(ahead.getX() > origin.getX());
        var behind = origin.west(6);
        for (int i = -1; i < 10; i++) {
            var tread = origin.west(i);
            sight.recordObserved(tread.down(), Blocks.DEEPSLATE.getDefaultState(), false);
            sight.recordObserved(tread, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(tread.up(), Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(tread.up(2), Blocks.DEEPSLATE.getDefaultState(), false);
        }
        var lead = new Perception.CaveSight(behind, -54, 0, false, 150);
        assertNull(cave.breakthrough(List.of(lead), sight, origin.east(), 90, -54, 151));
        sight.recordObserved(behind.north(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(behind.north().up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(behind.north().down(), Blocks.STONE.getDefaultState(), false);
        assertEquals(behind, cave.breakthrough(List.of(lead), sight, origin.east(), 90, -54, 152));
    }

    @Test
    void aDescendingSearchSkipsOldStairwellShelvesWithoutErasingTheNextPocket() {
        var cave = new CaveExplorer();
        var sight = new Perception(null, false);
        var feet = new BlockPos(-38, 53, -36);
        var stale = feet.north(10).down(6);
        var back = feet.south(7).up(2);
        var passage = feet.east(9).down(5);
        for (var stand : List.of(stale, back, passage)) {
            sight.recordObserved(stand, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(stand.down(), Blocks.STONE.getDefaultState(), false);
        }
        var old = new Perception.CaveSight(stale, 47, 0, true, 10);
        var shelf = new Perception.CaveSight(back, 55, 0, false, 700);
        var opening = new Perception.CaveSight(passage, 48, 0, false, 700);
        cave.finishCaveIntoDeepMine(feet, 600);
        assertNull(cave.breakthrough(List.of(old, shelf), sight, feet, 0, 16, 710));
        assertEquals(passage, cave.breakthrough(List.of(old, shelf, opening), sight, feet, 0, 16, 710));
        cave.markFrontierUnreachable(passage);
        assertNull(cave.breakthrough(List.of(opening), sight, feet, 0, 16, 715));
    }

    @Test
    void southernAudioSteersBothTheStairAndAShortCommittedSearchThroughSilence() {
        var sight = new Perception(null, false);
        var feet = new BlockPos(-20, -54, 30);
        var heard = new LavaSearch.Sound(new Perception.AudioCue("lava", "S", Math.PI / 2, "close", 100), feet);
        var search = new LavaSearch();
        var lead = search.next(sight, feet, heard, 105, true);
        assertTrue(lead.stand().getZ() > feet.getZ());
        assertSame(lead, search.next(sight, feet.south(2), null, 340, true));
        assertNull(search.next(sight, feet.south(2), null, 750, true));
        assertNull(heard.nearby(feet.east(20), 125));
        assertNull(heard.nearby(feet.down(9), 125));
        assertNull(heard.nearby(feet, 750));
        var descend = CaveExplorer.stairGoal(feet, -58, heard.cue().bearingRad());
        assertFalse(descend.isSatisfied(feet.getX(), -54, feet.getZ() + 8), "sound is not a substitute for depth");
        assertTrue(descend.isSatisfied(feet.getX(), -58, feet.getZ() - 3));
        assertTrue(descend.heuristic(0, -55, 31) < descend.heuristic(0, -55, 29));
    }

    @Test
    void flowingLavaLeadsToAnUpperDryFlankNeverUnderTheFall() {
        var sight = new Perception(null, false);
        var feet = new BlockPos(273, -36, -33);
        var low = feet.north(4);
        var top = low.up(3);
        for (int i = 0; i <= 3; i++)
            sight.recordObserved(low.up(i), Blocks.LAVA.getDefaultState().with(FluidBlock.LEVEL, 4), false);
        var shelf = top.east(3).up();
        var unsafe = top.west(3).up();
        for (var stand : List.of(shelf, unsafe)) {
            sight.recordObserved(stand.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(stand, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(stand.up(), Blocks.AIR.getDefaultState(), false);
        }
        sight.recordObserved(unsafe.up(4), Blocks.LAVA.getDefaultState(), false);
        assertFalse(LavaSearch.safeColumn(sight, unsafe));
        assertFalse(LavaSearch.safeColumn(sight, low.south()));
        var lead = new LavaSearch().next(sight, feet, null, 100, true);
        assertEquals(shelf, lead.stand());
        assertEquals(top, lead.focus());
        assertFalse(lead.audio());
    }

    @Test
    void aFreshBearingReplacesAnOpposingRouteButNotEveryTickAndANewHazardVetoesTheApproach() {
        var cave = new CaveExplorer();
        var sight = new Perception(null, false);
        var feet = new BlockPos(-20, -54, 30);
        double south = Math.PI / 2;
        var cue = new LavaSearch.Sound(new Perception.AudioCue("lava", "S", south, "close", 100), feet);
        assertTrue(cave.turnStairTowardSound(feet, feet.north(6).down(6), south, 101));
        assertFalse(cave.turnStairTowardSound(feet, feet.north(6).down(6), south, 102));
        assertFalse(cave.turnStairTowardSound(feet, feet.south(6).down(6), south, 220));
        assertEquals(Direction.SOUTH, CaveExplorer.branchDirection(south, Direction.NORTH));
        for (int i = 0; i <= 6; i++) {
            var stand = feet.south(i);
            sight.recordObserved(stand.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(stand, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(stand.up(), Blocks.AIR.getDefaultState(), false);
        }
        var lead = cave.lava.next(sight, feet, cue, 105, true);
        var route = new Pathfinder().search(sight, null, feet, Pathfinder.Goal.near(lead.stand(), 1),
            Pathfinder.Options.travel(0, false));
        assertTrue(route.complete());
        assertEquals(feet.south(), route.steps().getFirst().to());
        assertTrue(LavaSearch.safeRoute(sight, route));
        sight.recordObserved(feet.south(3).up(4), Blocks.LAVA.getDefaultState(), false);
        assertFalse(LavaSearch.safeRoute(sight, route));
        assertFalse(cave.lava.next(sight, feet, cue, 130, true).audio(), "sight supersedes the compass");
    }

    @Test
    void aBearingCannotBeReplayedIndefinitelyFromTheEndOfItsOwnProbe() {
        var sight = new Perception(null, false);
        var feet = new BlockPos(260, -39, -23);
        var cue = new LavaSearch.Sound(new Perception.AudioCue("lava", "NE", -Math.PI / 4, "close", 100), feet);
        var search = new LavaSearch();
        var probe = search.next(sight, feet, cue, 102, true);
        assertTrue(probe.stand().getZ() < feet.getZ() && probe.stand().getX() > feet.getX());
        for (int tick = 0; tick < 14; tick++) assertTrue(search.arrived(probe.stand()));
        assertNull(search.next(sight, probe.stand(), cue, 210, true));
    }

    @Test
    void chooseTheSoundSideOfAnOpenStairForkButKeepTheRequestedDepth() {
        var sight = new Perception(null, false);
        var feet = new BlockPos(-20, -50, 30);
        for (int i = -4; i <= 4; i++) {
            var tread = feet.south(i).down(Math.abs(i));
            sight.recordObserved(tread.down(), Blocks.STONE.getDefaultState(), false);
            for (int dy = 0; dy <= 3; dy++) sight.recordObserved(tread.up(dy), Blocks.AIR.getDefaultState(), false);
        }
        var plan = new Pathfinder().search(sight, null, feet, CaveExplorer.stairGoal(feet, -54, Math.PI / 2),
            Pathfinder.Options.travel(0, false));
        assertTrue(plan.complete());
        assertEquals(feet.south(4).down(4), plan.bestNode());
        assertTrue(CaveExplorer.opensPassage(plan, feet, plan.bestNode(), -54));
        var backtrack = new Pathfinder().search(sight, null, plan.bestNode(), Pathfinder.Goal.near(feet.up(4), 0),
            Pathfinder.Options.travel(0, false));
        assertFalse(backtrack.isEmpty());
        assertFalse(CaveExplorer.opensPassage(backtrack, plan.bestNode(), feet.up(4), -58));
    }
}
