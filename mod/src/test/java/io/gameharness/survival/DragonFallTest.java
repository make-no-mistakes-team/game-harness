package io.gameharness.survival;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class DragonFallTest {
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
