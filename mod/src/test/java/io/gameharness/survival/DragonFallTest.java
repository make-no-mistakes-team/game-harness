package io.gameharness.survival;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class DragonFallTest {
    @Test
    void missedScoopKeepsTheWitnessedWaterAvailableBeyondTheOldRetryWindow() {
        var reclaim = new DragonFall.Reclaim();
        reclaim.start(100);
        for (int tick = 100; tick < 103; tick++)
            assertFalse(reclaim.eligible(tick, false, true, false, 2));
        assertTrue(reclaim.eligible(103, false, true, false, 2));
        assertTrue(reclaim.canScoop(103));
        reclaim.clicked(103);
        assertFalse(reclaim.canScoop(104));
        assertTrue(reclaim.canScoop(111));
        for (int tick = 104; tick < 170; tick++)
            assertTrue(reclaim.eligible(tick, false, true, false, 2));
        assertTrue(reclaim.pending());
        assertFalse(reclaim.eligible(170, true, true, false, 2));
        assertFalse(reclaim.pending());
        assertFalse(reclaim.canScoop(171));
    }

    @Test
    void escapeAndAirborneTicksYieldThenPermitAQuickSafeReturn() {
        var reclaim = new DragonFall.Reclaim();
        reclaim.start(0);
        for (int tick = 0; tick < 100; tick++)
            assertFalse(reclaim.eligible(tick, false, true, true, 6));
        for (int tick = 100; tick < 110; tick++)
            assertFalse(reclaim.eligible(tick, false, false, false, 6));
        assertTrue(reclaim.pending());
        for (int tick = 110; tick < 113; tick++)
            assertFalse(reclaim.eligible(tick, false, true, false, 6));
        assertTrue(reclaim.eligible(113, false, true, false, 6));
        assertFalse(reclaim.eligible(114, false, true, true, 6));
        assertFalse(reclaim.eligible(115, false, true, false, 6));
    }

    @Test
    void recoveryCannotBecomeAnUnlimitedTripOrHoldTheControlsForever() {
        var reclaim = new DragonFall.Reclaim();
        reclaim.start(0);
        assertFalse(reclaim.eligible(1, false, true, false, 17));
        assertFalse(reclaim.pending());
        reclaim.start(0);
        assertFalse(reclaim.eligible(601, false, true, true, 2));
        assertFalse(reclaim.pending());
        reclaim.start(0);
        for (int tick = 0; tick < 160; tick++) reclaim.eligible(tick, false, true, false, 2);
        assertFalse(reclaim.eligible(160, false, true, false, 2));
        assertFalse(reclaim.pending());
    }

    @Test void fightingDownstreamDoesNotForgetTheSourceBeforeThePlayerCanWalkBack() {
        var reclaim = new DragonFall.Reclaim();
        reclaim.start(0);
        for (int tick = 0; tick < 420; tick++)
            assertFalse(reclaim.eligible(tick, false, true, true, 15));
        assertTrue(reclaim.pending());
        for (int tick = 420; tick < 423; tick++) assertFalse(reclaim.eligible(tick, false, true, false, 14));
        assertTrue(reclaim.eligible(423, false, true, false, 14));
        assertFalse(reclaim.eligible(424, true, true, false, 2));
        assertFalse(reclaim.pending());
    }

    @Test
    void brakeStrongHorizontalKnockbackButDoNotOscillateAtRest() {
        assertTrue(DragonFall.brake(2.4, -2.4));
        assertTrue(DragonFall.brake(-.05, 0));
        assertFalse(DragonFall.brake(.01, -.02));
        assertFalse(DragonFall.brake(0, 0));
    }

    @Test
    void aFallFromThePerchCanStartWithoutAJumpOrAClientDistanceUpdate() {
        float fall = DragonFall.measuredDrop(82.5, 78.9, 0);
        assertEquals(3.6, fall, .001);
        assertTrue(DragonFall.prepare(false, false, false, false, -.7, .5, fall, false));
        assertEquals(5, DragonFall.measuredDrop(82.5, 79, 5));
    }

    @Test
    void dragonLaunchPreparesDuringAscentBeforeTheLongFall() {
        assertTrue(DragonFall.prepare(false, false, false, false, 1.4, .2, 0, false));
        assertTrue(DragonFall.prepare(false, false, false, false, -.01, 24, 0, true));
        assertTrue(DragonFall.prepare(false, false, false, false, -2, 24, 30, true));
    }

    @Test
    void ordinaryJumpAndSmallDropsLeaveCombatInControl() {
        assertFalse(DragonFall.prepare(false, false, false, false, .42, .42, 0, false));
        assertFalse(DragonFall.prepare(false, false, false, false, -.2, 1.25, .6f, false));
        assertFalse(DragonFall.prepare(false, false, false, false, -.5, 0, 1.9f, false));
        assertTrue(DragonFall.prepare(false, false, false, false, -.8, 0, 2.5f, false));
    }

    @Test
    void landingWaterMountAndSlowFallingReleasePreparation() {
        assertFalse(DragonFall.prepare(true, false, false, false, -2, 40, 35, true));
        assertFalse(DragonFall.prepare(false, true, false, false, -2, 40, 35, true));
        assertFalse(DragonFall.prepare(false, false, true, false, -2, 40, 35, true));
        assertFalse(DragonFall.prepare(false, false, false, true, -.125, 40, 35, true));
    }
}
