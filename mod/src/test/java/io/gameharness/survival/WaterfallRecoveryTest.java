package io.gameharness.survival;

import static io.gameharness.survival.SafeDescent.WaterPickup.Step.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class WaterfallRecoveryTest {
    @Test
    void onlyOneAcceptedScoopAndBothReceiptsBeforeLeavingTheLip() {
        var pickup = new SafeDescent.WaterPickup(3, new BlockPos(84, 15, -157));
        // Placement prediction, then empty bucket before the matching source arrives.
        assertEquals(WAIT, pickup.next(false, true, false));
        assertEquals(WAIT, pickup.next(true, false, false));
        assertEquals(SCOOP, pickup.next(true, false, true));
        // Turning with the shield equipped isn't a use. A rejected ray can be retried.
        assertEquals(SCOOP, pickup.next(true, false, true));
        pickup.accepted();
        assertEquals(WAIT, pickup.next(true, false, true));
        assertEquals(WAIT, pickup.next(false, true, true));
        assertEquals(CONFIRMED, pickup.next(false, true, false));
    }

    @Test
    void disappearingSourceWithoutRefilledSlotCannotCountAsAPickup() {
        var pickup = new SafeDescent.WaterPickup(4, BlockPos.ORIGIN);
        assertEquals(SCOOP, pickup.next(true, false, true));
        pickup.accepted();
        assertEquals(WAIT, pickup.next(true, false, false));
        for (int i = 0; i < 80; i++) {
            var step = pickup.next(true, false, false);
            if (step == EXPIRED) return;
            assertEquals(WAIT, step);
        }
        fail("A missing inventory receipt must end the attempt at the lip");
    }

    @Test
    void longDropWaitsForPropagationAndActualFlowOverAndBelowLip() {
        assertFalse(SafeDescent.streamReady(45, 13, true, true));
        assertFalse(SafeDescent.streamReady(135, 36, true, true));
        assertFalse(SafeDescent.streamReady(200, 36, true, false));
        assertFalse(SafeDescent.streamReady(200, 36, false, true));
        assertTrue(SafeDescent.streamReady(200, 36, true, true));
    }

    @Test
    void taskHeightOrBriefWetContactCannotSubstituteForLanding() {
        assertFalse(SafeDescent.landedFromWaterfall(false, true, 2.0, 2));
        assertFalse(SafeDescent.landedFromWaterfall(true, true, 15.0, 2));
        assertFalse(SafeDescent.landedFromWaterfall(true, false, 2.4, 2));
        assertTrue(SafeDescent.landedFromWaterfall(true, true, 2.0, 2));
    }

    @Test
    void surfacingAfterLandingWaitsForFootingInsteadOfFailingMidStroke() {
        assertEquals(SafeDescent.RunStatus.RUNNING, SafeDescent.waterfallExit(true, false, true, 1));
        assertEquals(SafeDescent.RunStatus.RUNNING, SafeDescent.waterfallExit(false, false, false, 2));
        assertEquals(SafeDescent.RunStatus.COMPLETED, SafeDescent.waterfallExit(true, false, false, 12));
        assertEquals(SafeDescent.RunStatus.COMPLETED, SafeDescent.waterfallExit(false, true, false, 16));
        assertEquals(SafeDescent.RunStatus.FAILED, SafeDescent.waterfallExit(false, true, true, 60));
    }
}
