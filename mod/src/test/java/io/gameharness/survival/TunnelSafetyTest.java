package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static io.gameharness.survival.TunnelSafety.Action.*;
import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

final class TunnelSafetyTest {
    @Test
    void anUncoveredHeadCutMustBeCappedBeforeRemovingItsSillOrWalking() {
        assertEquals(CUT_HEAD, TunnelSafety.next(SOLID, SOLID, UNKNOWN, false, false));
        assertEquals(RESEAL, TunnelSafety.next(SOLID, SOLID, PASSABLE, false, false));
        assertEquals(CAP, TunnelSafety.next(PASSABLE, SOLID, PASSABLE, true, false));
        assertEquals(CAP, TunnelSafety.next(PASSABLE, PASSABLE, PASSABLE, true, true));
        assertEquals(RESEAL, TunnelSafety.next(PASSABLE, SOLID, UNKNOWN, true, false));
        assertEquals(CUT_FEET, TunnelSafety.next(PASSABLE, SOLID, SOLID, true, false));
        assertEquals(ADVANCE, TunnelSafety.next(PASSABLE, PASSABLE, SOLID, true, true));
    }

    @Test
    void newlyExposedSidePassagesDropsOrWaterStopEntryEvenWithARoof() {
        assertEquals(RESEAL, TunnelSafety.next(PASSABLE, PASSABLE, SOLID, true, false));
        assertEquals(RESEAL, TunnelSafety.next(PASSABLE, SOLID, SOLID, false, false));
        assertEquals(RESEAL, TunnelSafety.next(PASSABLE, PASSABLE, WATER, true, true));
        assertEquals(RESEAL, TunnelSafety.next(PASSABLE, HAZARD, SOLID, true, true));
    }

    @Test
    void steadyTwoHighExcavationOutlivesTheOldTimeoutButBlockedPlacementIsBounded() {
        var safety = new TunnelSafety();
        for (int step = 0; step < 6; step++) {
            for (int tick = 0; tick < 30; tick++) assertTrue(safety.allow(CUT_HEAD, step));
            for (int tick = 0; tick < 25; tick++) assertTrue(safety.allow(CUT_FEET, step));
            for (int tick = 0; tick < 5; tick++) assertTrue(safety.allow(ADVANCE, step));
        }
        assertTrue(safety.allow(CAP, 6));
        for (int tick = 0; tick < 30; tick++) safety.allow(CAP, 6);
        assertFalse(safety.allow(CAP, 6));
    }
}
