package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class FlightViewTest {
    @Test void lateAcquisitionLetsTheFirstSweepFinishAndDoesNotPullBackAfterAnInterruption() {
        var view = new FlightView(0);
        var first = view.glance(31, -6, -28, 8, false, false);
        assertNotNull(first);
        assertTrue(first.yaw() > 90 && first.yaw() < 120);
        for (int t = 32; t < 41; t++) assertNull(view.glance(t, 12, -24, 8, false, false));
        assertNull(view.glance(45, 105, -20, -1, false, false));
        var read = view.glance(47, 105, -20, 8, false, false);
        assertNotNull(read);
        assertTrue(read.yaw() > 105 && read.yaw() < 120);
        var ground = view.glance(82, -58, -16, -1, false, true);
        assertEquals(-58, ground.yaw(), "do not turn around for a stale bearing");
        assertTrue(ground.pitch() > 0);
    }

    @Test void launchWaitsForVisualAcquisitionAndTheViewNeverChasesSmallChanges() {
        var view = new FlightView(100);
        for (int tick = 100; tick < 107; tick++) assertNull(view.glance(tick, 7, -27, 8, false, false));
        assertNull(view.glance(107, 7, -27, -1, false, false));
        assertFalse(view.moving(109));
        assertNull(view.glance(110, 7, -27, 0, false, false));
        for (int tick = 111; tick < 132; tick++) assertNull(view.glance(tick, 7, -27, tick%2, false, false));
        assertTrue(view.moving(132));
        var read = view.glance(132, 7, -27, 0, false, false);
        assertEquals(7, read.yaw());
        assertEquals(-33, read.pitch());
        for (int tick = 133; tick < 181; tick++) assertNull(view.glance(tick, 7, -33, tick%2, false, false));
        assertEquals(12, view.glance(181, 7, -33, 1, false, true).pitch());
        for (int tick = 182; tick <= 280; tick++) assertNull(view.glance(tick, 7, 12, 14, false, true));
    }

    @Test void theSameSectorProducesIdenticalLooksEvenWhenTheProjectedEyeMovesDifferently() {
        assertEquals(fly(0, .35), fly(.095, .65));
    }

    private static ArrayList<FlightView.Look> fly(double slope, double climb) {
        var views = new ArrayList<FlightView.Look>();
        var flight = new EyeFlight(Vec3d.ZERO, 0, 20);
        for (int t = 1; t <= 125; t++) {
            double run = Math.min(12, (t-1)*.36);
            if (t <= 80) flight.observe(17, t, new Vec3d(run, run*climb, run*slope), t);
            flight.advance(t, 19);
            var view = flight.glance(t, 35, -26, t > 81);
            if (view != null) views.add(view);
        }
        assertEquals(3, views.size());
        assertNotEquals(-90, views.getFirst().yaw());
        assertTrue(views.getLast().pitch() > 0);
        return views;
    }

    @Test void aGlimpseBehindTheThrowerStartsOneBroadTurnWithoutGivingNavigationABearing() {
        var flight = new EyeFlight(Vec3d.ZERO, 100, 19);
        // Initial movement is briefly visible close to the hand, but the
        // Eye goes out of view well before a two-block track is available.
        flight.observe(17, 0, Vec3d.ZERO, 101);
        flight.observe(17, 2, new Vec3d(.18, .2, -.69), 103);
        assertNull(flight.advance(104, 18));
        assertNull(flight.glance(106, 0, -26, false));
        var turn = flight.glance(107, 0, -26, false);
        assertNotNull(turn);
        assertTrue(Math.abs(turn.yaw()) > 135 && Math.abs(turn.yaw()) < 165);
        assertNull(flight.bearing());
        assertNull(flight.approach());
        for (int tick = 108; tick < 120; tick++) assertNull(flight.glance(tick, 0, -26, false));
        flight.observe(17, 19, new Vec3d(1.7, 3, -6.5), 120);
        assertNotNull(flight.bearing());
    }

    @Test void descentGetsOneGroundLookAndAnInterruptionCannotRepeatIt() {
        var view = new FlightView(70);
        assertEquals(23, view.glance(87, 74, -16, -1, true, false).pitch());
        assertNull(view.glance(88, 85, 0, 1, true, false));
        assertFalse(view.moving(98));
    }
}
