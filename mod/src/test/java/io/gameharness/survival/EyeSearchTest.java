package io.gameharness.survival;

import java.util.List;
import java.util.Map;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.block.Blocks;
import net.minecraft.block.EndPortalFrameBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class EyeSearchTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    @Test
    void anAcceptedUseOrAnotherPlayersEyeCannotManufactureABearing() {
        var flight = new EyeFlight(Vec3d.ZERO, 10, 1);
        flight.observe(1, 25, Vec3d.ZERO, 11);
        flight.observe(1, 30, new Vec3d(8, 1, 0), 16);
        flight.observe(2, 5, new Vec3d(0, 0, 6), 16);
        assertNull(flight.last());
        assertNull(flight.advance(20, 1));
        assertEquals("failed", flight.advance(50, 1));
        assertNull(flight.bearing());

        var unseen = new EyeFlight(Vec3d.ZERO, 10, 1);
        assertNull(unseen.advance(12, 0));
        assertEquals("partial", unseen.advance(40, 0));
        assertNull(unseen.bearing());
    }

    @Test
    void tracksOneVisibleFlightThroughOcclusionEvenWhenTheLastEyeWasSpent() {
        var flight = new EyeFlight(Vec3d.ZERO, 10, 1);
        var start = new Vec3d(.25, .1, -.2);
        flight.observe(4, 2, start, 13);
        flight.observe(7, 3, start.add(7, 2, 1), 16);
        assertNull(flight.advance(22, 0));
        assertNull(flight.bearing());
        flight.observe(4, 18, start.add(0, 2, -4), 29);
        assertNull(flight.advance(30, 0));
        flight.observe(4, 27, start.add(0, 4, -10), 38);
        // A late movement back toward the launch point must not reverse the bearing.
        flight.observe(4, 77, start.add(0, 6, -9), 88);
        assertEquals("completed", flight.advance(96, 0));
        assertEquals(270, flight.bearing().degrees());
        assertEquals(10, flight.bearing().span(), 1e-6);
    }

    @Test
    void earlyLossKeepsOnlyMeasuredDirectionAndADiveDoesNotInventOne() {
        var flight = new EyeFlight(Vec3d.ZERO, 1, 3);
        flight.observe(2, 1, Vec3d.ZERO, 2);
        flight.observe(2, 15, new Vec3d(2, 1, 2), 16);
        assertNull(flight.bearing());
        assertEquals("partial", flight.advance(31, 2));
        assertEquals(45, flight.bearing().degrees());
        assertFalse(flight.descending());
        assertTrue(flight.stillFlying(35), "early loss must not permit an overlapping throw");
        assertFalse(flight.stillFlying(95), "a later order may take a new bearing");

        var dive = new EyeFlight(Vec3d.ZERO, 1, 1);
        dive.observe(3, 1, Vec3d.ZERO, 2);
        dive.observe(3, 10, new Vec3d(.1, -.6, 0), 11);
        assertEquals("completed", dive.advance(26, 0));
        assertTrue(dive.descending());
        assertNull(dive.bearing());
    }

    private static EyeFlight.Bearing ray(double x, double z, double dx, double dz) {
        var start = new Vec3d(x, 0, z);
        var flight = new EyeFlight(start, 0, 2);
        flight.observe(1, 2, start, 3);
        flight.observe(1, 35, start.add(dx, 5, dz), 36);
        flight.advance(37, 1);
        return flight.bearing();
    }

    @Test
    void triangulatesForwardSightingsUsingUnroundedAnglesAndALateralBaseline() {
        var a = ray(-10, -5, 10, 5);
        var b = ray(-10, 95, 10, 4);
        var estimate = EyeFlight.estimate(List.of(a, b));
        assertNotNull(estimate);
        assertEquals(990, estimate.x(), .001);
        assertEquals(495, estimate.z(), .001);
        var reversed = EyeFlight.estimate(List.of(b, a));
        assertEquals(estimate.x(), reversed.x(), .001);
        assertEquals(estimate.z(), reversed.z(), .001);
    }

    @Test
    void repeatedParallelAndBackwardThrowsAreNotDestinations() {
        var east = ray(0, 0, 8, 0);
        assertNull(EyeFlight.estimate(List.of(east)));
        assertNull(EyeFlight.estimate(List.of(east, ray(1, 1, 0, -8))));
        assertNull(EyeFlight.estimate(List.of(east, ray(0, 20, 8, -.01))));
        assertNull(EyeFlight.estimate(List.of(east, ray(0, 20, -8, 0))));
        assertNull(EyeFlight.estimate(List.of(east, ray(-20, -20, 0, 8))));
        assertNull(EyeFlight.estimate(List.of(east, ray(20, -20, 0, -8))));
    }

    @Test
    void choosesAWitnessedReachableSocketAndNeverSubstitutesForAnExplicitOrder() {
        var full = BlockPos.ORIGIN;
        var blocked = full.east();
        var open = full.east(2);
        var beyondReach = full.east(10);
        var frame = Blocks.END_PORTAL_FRAME.getDefaultState();
        var states = Map.of(full, frame.with(EndPortalFrameBlock.EYE, true), blocked, frame, open, frame,
            beyondReach, frame, full.west(), Blocks.END_PORTAL.getDefaultState());
        assertEquals(open, EyeSearch.chooseFrame(null, Vec3d.ZERO, states.keySet(), states::get, p -> !p.equals(blocked)));
        assertNull(EyeSearch.chooseFrame(blocked, Vec3d.ZERO, states.keySet(), states::get, p -> !p.equals(blocked)));
        assertNull(EyeSearch.chooseFrame(full, Vec3d.ZERO, states.keySet(), states::get, p -> true));
        assertNull(EyeSearch.chooseFrame(open, Vec3d.ZERO, List.of(blocked), states::get, p -> true));
        assertNull(EyeSearch.chooseFrame(beyondReach, Vec3d.ZERO, states.keySet(), states::get, p -> true));
    }

    @Test
    void insertionWaitsForBothTheExactFilledFrameAndTheInventoryReceipt() {
        var use = new EyeSearch.Insertion(5, 1);
        var empty = Blocks.END_PORTAL_FRAME.getDefaultState();
        var filled = empty.with(EndPortalFrameBlock.EYE, true);
        assertNull(use.result(6, 0, empty));
        assertNull(use.result(6, 1, filled));
        assertEquals("completed", use.result(8, 0, filled));
        assertEquals("failed", use.result(36, 1, empty));
        assertEquals("partial", use.result(36, 1, filled));
        assertEquals("partial", use.result(36, 0, null));
        assertEquals("partial", use.result(36, 0, Blocks.END_PORTAL.getDefaultState()));
    }
}
