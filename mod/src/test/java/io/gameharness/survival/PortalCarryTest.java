package io.gameharness.survival;

import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class PortalCarryTest {
    private final PortalCarry trip = new PortalCarry();
    private final BlockPos pad = new BlockPos(0, 62, 0);
    private final BlockPos rim = pad.add(8, 6, -3);

    @Test void theReturnCanOutlastFiveSecondsAndLeaveTimeForThePour() {
        trip.fetch();
        trip.filled(170);
        assertFalse(trip.fetching());
        assertTrue(trip.returning());
        assertFalse(trip.lost(171, rim, pad, true));
        assertFalse(trip.lost(218, rim.add(-1, -1, 1), pad, true));
        assertFalse(trip.lost(244, pad.add(5, 3, 1), pad, true));
        assertFalse(trip.lost(271, pad.add(3, 1, 1), pad, true));
        trip.arrived(298);
        assertFalse(trip.returning());
        assertEquals(12, trip.atFace(310));
        trip.arrived(330);
        assertEquals(101, trip.atFace(399), "no extension by shuffling between sides");
    }

    @Test void travelOnATwentyStepReturnIsNotAnAimFailure() {
        trip.filled(170);
        for (int i = 0; i < 20; i++) {
            assertFalse(trip.lost(171 + i * 6, pad.east(20 - i), pad, true));
        }
        trip.arrived(291);
        assertEquals(0, trip.atFace(291));
    }

    @Test void perchedFarFromThePlatformWithAFailedAngleIsStillLookingForLava() {
        trip.fetch();
        assertTrue(trip.fetching());
        assertFalse(trip.returning());
        trip.fetch();
        assertTrue(trip.fetching());
        trip.filled(167);
        assertFalse(trip.lost(168, rim, pad, true));
        assertFalse(trip.lost(260, rim, pad, true));
        assertTrue(trip.lost(268, rim, pad, true));
        trip.reset();
        assertFalse(trip.fetching());
        assertFalse(trip.returning());
        assertEquals(0, trip.atFace(0));
    }

    @Test void aConfirmedLateScoopFundsAReturnAroundTheBendButNotALoop() {
        var start = pad.east(3);
        var detour = start.south(2);
        var bend = start.south(4);
        var paths = java.util.Map.of(start, new PortalWorksite.Walk(start.south(), 15),
            detour, new PortalWorksite.Walk(detour.south(), 13),
            bend, new PortalWorksite.Walk(bend.west(), 11));
        trip.fetch();
        assertTrue(trip.expired(421));
        trip.filled(422, paths);
        assertFalse(trip.expired(423));
        assertFalse(trip.lost(423, start, pad, true));
        assertFalse(trip.lost(486, detour, pad, true));
        assertFalse(trip.lost(545, bend, pad, true));
        assertFalse(trip.lost(615, detour, pad, true));
        assertTrue(trip.lost(646, bend, pad, true));
        assertTrue(trip.expired(843));
    }

    @Test void aWobbleWithoutCloserFootingOrAirborneShortcutsRunOut() {
        trip.filled(10);
        for (int tick = 11; tick <= 110; tick++) {
            boolean grounded = tick % 3 != 0;
            var at = grounded ? rim.east(tick % 2) : pad;
            assertFalse(trip.lost(tick, at, pad, grounded));
        }
        assertTrue(trip.lost(114, rim, pad, true));
    }
}
