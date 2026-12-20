package io.gameharness.survival;

import static io.gameharness.survival.MiningFace.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class MiningFaceTest {
    @Test
    void coalStopsAtTheRequestedCarryTotalIncludingUnsettledCutsButNotCharcoal() {
        assertTrue(MiningFace.needsCoal(4, 1, 6, 8, 16));
        assertFalse(MiningFace.needsCoal(5, 1, 6, 0, 0));
        assertFalse(MiningFace.needsCoal(4, 1, 0, 1, 0));
        assertFalse(MiningFace.needsCoal(4, 0, 0, 0, 12));
        assertTrue(MiningFace.needsCoal(1, 0, 0, 0, 0));
    }

    @Test
    void onlyAnActualCutMovesTheAnchorAndOpeningAPassageKeepsTheOre() {
        var face = new MiningFace();
        BlockPos iron = new BlockPos(44, 25, -169);
        BlockPos head = iron.up();
        assertTrue(face.request(iron, IRON, head, STONE, 80, 0));
        assertFalse(face.confirm(iron, 81));
        assertFalse(face.confirm(head, 79));
        assertNull(face.last());
        assertTrue(face.confirm(head, 81));
        assertEquals(head, face.last());
        assertEquals(iron, face.target());
        assertFalse(face.confirm(head, 81));
        assertNull(face.vein());
        assertTrue(face.request(iron, IRON, iron, IRON, 82, 0));
        face.endTask(); // macro replacement delivered before the break receipt
        assertTrue(face.confirm(iron, 83));
        assertNull(face.target());
        assertEquals(iron, face.last());
        assertEquals(IRON, face.vein());
    }

    @Test
    void veinCanTurnDownAndBranchFromAnEarlierBreakAcrossAPlanSwitch() {
        var face = new MiningFace();
        BlockPos first = new BlockPos(44, 25, -169);
        BlockPos branch = first.east().down();
        face.request(first, IRON, first, IRON, 12924, 0);
        face.confirm(first, 12962);
        BlockPos west = first.west();
        face.request(west, IRON, west, IRON, 12963, 0);
        face.confirm(west, 13008);
        face.endTask();
        face.expire(13029);
        assertTrue(face.connected(branch));
        assertFalse(face.connected(first.east(2)));
        assertFalse(face.connected(new BlockPos(49, 24, -164)));
        assertTrue(face.atSite(IRON, first, branch));
        assertTrue(face.atSite(IRON, first, west.west()));
        assertFalse(face.atSite(COAL, first, west.west()));
        assertFalse(face.atSite(IRON, first.east(4), west.west()));
        assertTrue(face.mined(IRON, first));
        assertFalse(face.mined(IRON, branch));
        face.expire(13200);
        assertNull(face.vein());
        assertFalse(face.connected(branch));
    }

    @Test
    void pickupDoesNotMakeTheOppositeNearWallBeatAnAdjacentCut() {
        BlockPos last = new BlockPos(38, 60, -23);
        BlockPos opposite = new BlockPos(37, 60, -26);
        BlockPos forward = last.south();
        double adjacent = MiningFace.score(last, forward, 37.5, 59, -24.5, 0, false);
        double reverse = MiningFace.score(last, opposite, 37.5, 59, -24.5, 0, false);
        assertTrue(adjacent < reverse);
        assertTrue(MiningFace.score(last, last.down(), 37.5, 59, -24.5, 0, false) < adjacent);
        // If that face is exhausted, turn slightly farther along it rather than back across the room.
        assertTrue(MiningFace.score(last, last.south(2), 37.5, 59, -24.5, 0, false) < reverse);
    }

    @Test
    void doNotRerouteForEveryLooseRockOrDelayTheFinalPickup() {
        var face = new MiningFace();
        var quarry = new OreRecovery();
        BlockPos pos = new BlockPos(38, 60, -23);
        for (int i = 0; i < 3; i++) {
            BlockPos p = pos.south(i);
            face.request(p, STONE, p, STONE, 30 * i, 0);
            face.confirm(p, 30 * i + 20);
            quarry.confirm(STONE, p, 30 * i + 20);
            assertEquals(i < 2, quarry.batchStone(0, 12));
            assertFalse(quarry.batchStone(11, 12));
        }
        face.endTask();
        assertNull(face.last());
        assertFalse(quarry.batchStone(0, 12));
        assertEquals(3, quarry.pending(STONE));
    }

    @Test
    void interveningAdviceCannotRestartTheStepOrTheOverallDetourClock() {
        var face = new MiningFace();
        BlockPos first = new BlockPos(49, 24, -164);
        for (int i = 0; i < 10; i++) {
            BlockPos p = first.west(i);
            int tick = 60 * i;
            face.request(p, IRON, p, IRON, tick, 0);
            assertTrue(face.confirm(p, tick + 20));
            assertTrue(face.freshOpening(tick + 21));
            assertNull(face.approach());
            face.approach(p.north());
            face.endTask();
            assertEquals(p.north(), face.approach());
            assertTrue(face.canAdjust(tick + 25));
            assertFalse(face.canAdjust(tick + 45));
            face.expire(tick + 46);
            if (i < 8) assertTrue(face.connected(p.west()));
            else {
                assertNull(face.vein());
                assertNull(face.approach());
                break;
            }
        }
    }

    @Test
    void apparentProgressCannotKeepAHungTargetOrAMiningDetourAliveForever() {
        var face = new MiningFace();
        BlockPos p = new BlockPos(3, 10, 4);
        assertTrue(face.request(p, IRON, p, IRON, 5, 0));
        assertFalse(face.request(p, IRON, p, IRON, 160, 0.4f));
        face.clear();
        assertFalse(face.confirm(p, 161));
        assertTrue(face.request(p, IRON, p, IRON, 180, 0));
        assertFalse(face.request(p, IRON, p, IRON, 230, 0));
        face.clear();
        assertNull(face.target());
        assertNull(face.vein());
    }

    @Test
    void diagonalCutUsesTheOpenApproachRatherThanReachingAsideToDigAnotherWall() {
        var feet = BlockPos.ORIGIN;
        assertEquals(feet.south(), TaskRunner.passageStep(feet, 1, 1, feet.south()::equals));
        assertEquals(feet.west(), TaskRunner.passageStep(feet, -1, 1, feet.west()::equals));
        assertEquals(feet.north(), TaskRunner.passageStep(feet, 0, -2, feet.east()::equals));
    }
}
