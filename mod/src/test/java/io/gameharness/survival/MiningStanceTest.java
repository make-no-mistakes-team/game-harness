package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class MiningStanceTest {
    @Test void mixesStillBreaksAndSafeContextualMovementAcrossBlocks() {
        var stance = new MiningStance(42L);
        int still = 0, moving = 0;
        for (int i = 0; i < 80; i++) {
            BlockPos target = new BlockPos(i * 3, 64, 10);
            Vec3d center = Vec3d.ofCenter(target);
            Vec3d player = center.add(-2.2, -0.5, 0.2);
            boolean moved = false;
            for (int t = i * 40; t < i * 40 + 30; t++) {
                stance.observeBreak(target, t, player, center, false);
                var m = stance.decideMove(t, target, player, center, true, mv -> true);
                if (m != null) {
                    moved = true;
                    assertEquals(1.0, Math.hypot(m.dx(), m.dz()), 1e-6);
                }
            }
            if (moved) moving++;
            else still++;
        }
        assertTrue(still >= 6 && still <= 30, "preserve genuinely still breaks, got still=" + still);
        assertTrue(moving >= 50, "most safe breaks include natural movement, got moving=" + moving);
    }

    @Test void unsafeFootingOrDisallowedContextNeverEmitsMovement() {
        var stance = new MiningStance(99L);
        BlockPos target = new BlockPos(5, 64, 5);
        Vec3d center = Vec3d.ofCenter(target);
        Vec3d player = center.add(-2.4, -0.5, 0);
        for (int t = 0; t < 40; t++) {
            stance.observeBreak(target, t, player, center, false);
            assertNull(stance.decideMove(t, target, player, center, false, m -> true));
            assertNull(stance.decideMove(t, target, player, center, true, m -> false));
        }
    }

    @Test void sustainedBreakEmitsBoundedOnFaceDriftWithoutImmediateJitter() {
        var stance = new MiningStance(777L);
        BlockPos target = new BlockPos(1, 65, 2);
        Vec3d center = Vec3d.ofCenter(target);
        Vec3d player = center.add(-1.5, -0.5, 0);
        int drifts = 0;
        for (int t = 0; t < 65; t++) {
            stance.observeBreak(target, t, player, center, false);
            double[] uv = stance.nextFaceDrift(t, target, Direction.WEST);
            if (t < 14) assertNull(uv, "no immediate drift on initial acquisition");
            if (uv != null) {
                drifts++;
                assertTrue(uv[0] >= 0.24 && uv[0] <= 0.76);
                assertTrue(uv[1] >= 0.24 && uv[1] <= 0.76);
            }
        }
        assertTrue(drifts >= 1 && drifts <= 4, "expected 1-4 gentle face drifts over 65 ticks, got " + drifts);
    }

    @Test void overheadBlockNeverNudgesPlayerOutFromUnderCanopy() {
        var stance = new MiningStance(1234L);
        BlockPos overhead = new BlockPos(10, 66, 10);
        Vec3d center = Vec3d.ofCenter(overhead);
        Vec3d under = new Vec3d(10.4, 64.0, 10.3);
        for (int t = 0; t < 40; t++) {
            stance.observeBreak(overhead, t, under, center, false);
            assertNull(stance.decideMove(t, overhead, under, center, true, m -> true));
        }
    }
}
