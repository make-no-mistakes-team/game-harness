package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.function.IntToDoubleFunction;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class MiningHandTest {
    @Test
    void staleCrosshairAndInstantMasksNeverPreferAnEmptyOrDisposableFirstSlot() {
        // After a rock breaks, the rendered block hit can still point at its now-replaceable air cell.
        int pick = 6;
        IntToDoubleFunction oldMaskScores = i -> i == 0 ? 2 : i == 1 ? 1.5 : 0.5;
        assertEquals(-1, Motor.miningSlot(pick, true, false, 0, oldMaskScores));
        assertEquals(-1, Motor.miningSlot(pick, false, true, 100, oldMaskScores));
        assertEquals(-1, Motor.miningSlot(pick, false, false, -1, oldMaskScores));
        assertEquals(pick, Motor.miningSlot(pick, false, false, 0, oldMaskScores));
    }

    @Test
    void deliberateCutsKeepEquivalentToolsButSwitchForAnActualMiningAdvantage() {
        int pick = Motor.miningSlot(6, false, false, 1.5f, i -> i == 0 || i == 6 ? 25 : 0.1);
        assertEquals(6, pick);
        int shovel = Motor.miningSlot(pick, false, false, 0.5f, i -> i == 3 ? 14 : 1);
        assertEquals(3, shovel);
        assertEquals(pick, Motor.miningSlot(shovel, false, false, 3, i -> i == pick ? 16 : 0.1));
    }

    @Test
    void onlyACompletedLocalCutIsPublishedAtTheNextAgentTick() {
        var cuts = new Motor.CutHistory();
        var cell = new BlockPos.Mutable(2, 31, 4);
        cuts.beginTick(430);
        cuts.beginTick(431);
        assertNull(cuts.lastBlock());
        cuts.confirm(cell);
        cell.move(Direction.UP);
        cuts.beginTick(432);
        assertEquals(new BlockPos(2, 31, 4), cuts.lastBlock());
        cuts.beginTick(433);
        assertEquals(432, cuts.lastTick());
        cuts.confirm(cell);
        cuts.reset();
        cuts.beginTick(500);
        assertNull(cuts.lastBlock());
        assertEquals(-1, cuts.lastTick());
    }

    @Test
    void aimingOrWaitingForUseCannotCommitAScaffoldOrTorchSwap() {
        BlockPos support = new BlockPos(-1, 21, 3);
        var ray = new BlockHitResult(Vec3d.ofCenter(support), Direction.UP, support, false);
        assertNull(Motor.readyPlacement(null, support, Direction.UP, 0, false));
        assertNull(Motor.readyPlacement(ray, support.east(), Direction.UP, 0, false));
        assertNull(Motor.readyPlacement(ray, support, Direction.EAST, 0, false));
        assertNull(Motor.readyPlacement(ray, support, Direction.UP, 1, false));
        assertNull(Motor.readyPlacement(ray, support, Direction.UP, 0, true));
        assertSame(ray, Motor.readyPlacement(ray, support, Direction.UP, 0, false));
    }

    @Test
    void bucketRequiresExactSourceOrPourFace() {
        BlockPos source = new BlockPos(4, 20, 1);
        var ray = new BlockHitResult(Vec3d.ofCenter(source), Direction.UP, source, false);
        assertTrue(Motor.matchesBucketHit(ray, source, true, true));
        assertFalse(Motor.matchesBucketHit(ray, source, true, false));
        assertFalse(Motor.matchesBucketHit(ray, source.east(), true, true));
        assertTrue(Motor.matchesBucketHit(ray, source.up(), false, false));
        assertFalse(Motor.matchesBucketHit(ray, source.east(), false, false));
        var miss = BlockHitResult.createMissed(Vec3d.ofCenter(source), Direction.UP, source);
        assertFalse(Motor.matchesBucketHit(miss, source, true, true));
    }
}
