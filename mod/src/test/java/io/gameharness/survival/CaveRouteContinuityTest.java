package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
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
        cave.finishCaveIntoDeepMine(null, feet, 66);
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
        cave.finishCaveIntoDeepMine(null, first.pos(), 30);
        cave.ingestObservations(List.of(first), feet, 15, 40);
        assertEquals(other.pos(), cave.pickBestSurfaceEntrance(feet).pos);
    }

    @Test
    void anExhaustedPocketCannotStealBackTheStaircaseWithoutMovement() {
        var cave = new CaveExplorer();
        var feet = new BlockPos(-10, -24, -131);
        cave.beginExploringCave(feet, 10, true);
        cave.beginGlance(90, 8);
        cave.finishCaveIntoDeepMine(null, feet, 12);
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
        assertEquals(fresh, cave.nearbyGlow(List.of(retired, fresh), feet, Set.of()));
        assertNull(cave.nearbyGlow(List.of(retired, fresh, feet.east(40)), feet, Set.of(fresh)));
    }

    @Test
    void depthAdviceIsNotAnUnlimitedBarrenTunnelOrder() {
        var cave = new CaveExplorer();
        assertFalse(cave.allowExplorationProbe("iron", 40, new BlockPos(0, 40, 0), 0));
        assertFalse(cave.allowExplorationProbe("lava", -30, new BlockPos(0, -30, 0), 0));
        var floor = new BlockPos(0, -54, 0);
        assertTrue(cave.allowExplorationProbe("lava", -54, floor, 20));
        assertFalse(cave.allowExplorationProbe("lava", -54, floor.east(8), 52));
        assertFalse(cave.allowExplorationProbe("lava", -54, floor.east(8), 53));
        cave.resetForLife();
        assertTrue(cave.allowExplorationProbe("iron", 16, new BlockPos(0, 16, 0), 53));
    }
}
