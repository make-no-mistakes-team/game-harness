package io.gameharness.survival;

import java.util.List;
import java.util.Map;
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
        VanillaTags.load();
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

    private static TaskRunner.Task search(String target, int count) {
        return new TaskRunner.Task("search", TaskRunner.TaskKind.EYE, target, count, null, true, "model");
    }

    private static EyeFlight flight(Vec3d start, Vec3d delta, int before) {
        var eye = new EyeFlight(start, 0, before);
        eye.observe(1, 1, start, 2);
        eye.observe(1, 45, start.add(delta), 46);
        eye.advance(90, before - 1);
        return eye;
    }

    @Test
    void paidFlightLeadsToAnOffsetSightingThenOverlandToACrossingAndOnlyADiveCompletes() {
        var search = EyeSearch.Search.authorize(search("search:12", 3));
        assertNotNull(search);
        assertFalse(search.funded(12));
        assertTrue(search.funded(13));
        search.throwsUsed++;
        var first = flight(Vec3d.ZERO, new Vec3d(12, 8, 0), 13);
        assertEquals(new Vec3d(12, 0, 0), first.approach());
        assertNull(search.settle(first, 13, List.of(first.bearing()), 90, false));
        assertFalse(search.funded(13), "no repeated throws from the same spot");
        assertEquals(1, search.recovered);
        assertFalse(search.leg.estimate());
        assertTrue(search.leg.x() > 150 && Math.abs(search.leg.z()) > 60);
        var secondSpot = new Vec3d(search.leg.x(), 35, search.leg.z());
        var delta = new Vec3d(1620 - secondSpot.x, 0, -secondSpot.z).normalize().multiply(12).add(0, 8, 0);
        var second = flight(secondSpot, delta, 13);
        search.leg = null;
        assertTrue(search.funded(13));
        search.throwsUsed++;
        assertNull(search.settle(second, 13, List.of(first.bearing(), second.bearing()), 1200, false));
        assertTrue(search.leg.estimate());
        assertEquals(1620, search.leg.x(), .01);
        assertEquals(0, search.leg.z(), .01);
        assertFalse(search.stalled(secondSpot, 1200));
        assertFalse(search.stalled(secondSpot.add(24, 0, 0), 1500));
        assertTrue(search.stalled(secondSpot.add(21, 0, 0), 1900), "backtracking does not renew travel");
        var dive = flight(new Vec3d(1619, 64, 0), new Vec3d(.1, -.6, 0), 13);
        search.leg = null;
        assertTrue(search.funded(13));
        search.throwsUsed++;
        assertNull(dive.approach());
        assertEquals("completed", search.settle(dive, 12, List.of(), 9000, false));
        assertNull(search.leg);
        assertFalse(search.funded(15));
        assertEquals(2, search.recovered);
        assertEquals(3, search.debits);
    }

    @Test
    void recoveryNeedsANearbyDropAndStockReceiptAndExpiresEvenIfVisible() {
        var eye = flight(Vec3d.ZERO, new Vec3d(12, 8, 0), 2);
        var falling = new Vec3d(12, 6, 0);
        eye.observeDrop(5, falling, 40);
        eye.observeDrop(6, Vec3d.ZERO, 85);
        assertNull(eye.pickup(85));
        eye.observeDrop(7, falling, 86);
        eye.observeDrop(8, falling.add(1, 0, 0), 87);
        assertEquals(falling, eye.pickup(87));
        assertFalse(eye.recovered(1));
        assertNull(eye.pickup(113));
        eye.observeDrop(7, new Vec3d(12, 0, 0), 123);
        assertNotNull(eye.pickup(123));
        assertTrue(eye.recovered(2));
        eye.observeDrop(7, new Vec3d(12, 0, 0), 190);
        assertNull(eye.pickup(190));
    }

    @Test void visibleReturnCanPayASingleLocateButCannotKeepThePlayerStaringAtLeaves() {
        var eye = flight(Vec3d.ZERO, new Vec3d(12, 8, 0), 2);
        var here = new Vec3d(2, 0, 0);
        assertFalse(eye.closingOnDrop(80, here, 1));
        for (int tick = 86; tick <= 118; tick++) {
            eye.observeDrop(7, new Vec3d(12, 8 - (tick - 86) / 4., 0), tick);
            assertEquals(tick < 118, eye.closingOnDrop(tick, here, 1));
        }
        assertTrue(eye.closingOnDrop(119, here.add(1,0,0), 1));
        assertFalse(eye.closingOnDrop(120, here.add(1,0,0), 2));
        assertFalse(eye.closingOnDrop(202, here.add(2,0,0), 1));
    }

    @Test
    void refusesImplicitOrReplayedSpendingAndNeverTravelsOnAShortOrRetiredTrack() {
        for (String invalid : List.of("locate", "insert", "search", "search:-1", "search:65", "search:3:0"))
            assertNull(EyeSearch.Search.authorize(search(invalid, 2)));
        assertNull(EyeSearch.Search.authorize(search("search:1", 0)));
        assertNull(EyeSearch.Search.authorize(search("search:1", 9)));
        var search = EyeSearch.Search.authorize(search("search:12", 2));
        var lost = flight(Vec3d.ZERO, new Vec3d(3, 1, 0), 13);
        assertNull(lost.approach());
        assertEquals("partial", search.settle(lost, 12, List.of(lost.bearing()), 90, false));
        assertNull(search.leg);
        assertFalse(search.funded(12));
        var good = flight(Vec3d.ZERO, new Vec3d(10, 4, 0), 13);
        assertEquals("partial", search.settle(good, 12, List.of(good.bearing()), 90, true));
        assertNull(search.leg);
        assertEquals(0, search.recovered);
        var bracket = EyeFlight.nextLeg(List.of(ray(0, 0, 12, 0), ray(80, 0, -12, 0)));
        assertFalse(bracket.estimate());
        assertEquals(40, bracket.x(), .01);
        assertNotEquals(0, bracket.z());
    }

    @Test
    void aMealCannotRefreshTheSameJobsThrowBudgetOrGiveItToAnotherLife() {
        var eyes = new EyeSearch(null, null, null, null);
        var task = search("search:12", 1);
        var grant = eyes.begin(task, Vec3d.ZERO, 10);
        grant.throwsUsed++;
        var ray = ray(0, 0, 10, 0);
        grant.travel(EyeFlight.nextLeg(List.of(ray)), 100);
        eyes.finish(task, true);
        assertNull(eyes.leg());
        assertSame(grant, eyes.begin(task, Vec3d.ZERO, 500));
        assertNotNull(eyes.leg());
        grant.leg = null;
        assertFalse(grant.funded(18));
        eyes.finish(task, true);
        eyes.resetForLife();
        assertNotSame(grant, eyes.begin(task, Vec3d.ZERO, 550));
        assertNull(eyes.leg());
    }

    @Test
    void leavesOverheadRequireANewConnectedViewAndActualClearAirBeforeRelease() {
        var launch = new EyeLaunch();
        var floor = Blocks.GRASS_BLOCK.getDefaultState();
        var air = Blocks.AIR.getDefaultState();
        var leaves = Blocks.OAK_LEAVES.getDefaultState();
        java.util.function.Function<BlockPos, net.minecraft.block.BlockState> terrain = p -> {
            if (p.getZ() != 0 || p.getX() < 0 || p.getX() > 5) return null;
            if (p.getY() == -1) return floor;
            if (p.getY() == 3 && p.getX() < 4) return leaves;
            return air;
        };
        assertTrue(launch.prepare(BlockPos.ORIGIN, -90, false, false, 1, (y, p) -> true, terrain));
        assertNull(launch.aim());
        assertEquals(BlockPos.ORIGIN.east(4), launch.stance());
        assertTrue(launch.walking(BlockPos.ORIGIN.east(), true, 10));
        assertTrue(launch.walking(launch.stance(), false, 19));
        assertFalse(launch.walking(launch.stance(), true, 20));
        assertTrue(launch.prepare(BlockPos.ORIGIN.east(4), -90, true, true, 21, (y, p) -> y > -70, terrain));
        assertNull(launch.stance());
        assertEquals(-66, launch.aim().yaw());
        assertNull(EyeLaunch.opening(-90, true, true, (y, p) -> p < -24));
        assertFalse(launch.prepare(BlockPos.ORIGIN.east(4), -90, false, true, 300, (y, p) -> false, terrain));
    }

    @Test
    void neverRoutesThroughUnseenGroundOrLavaToGetOutFromUnderARoof() {
        for (var hazard : List.of(Blocks.AIR, Blocks.LAVA, Blocks.POWDER_SNOW)) {
            var launch = new EyeLaunch();
            assertFalse(launch.prepare(BlockPos.ORIGIN, 0, false, true, 1, (y, p) -> true, at -> {
                if (at.getZ() != 0 || at.getX() < 0) return null;
                if (at.getY() == -1) return (at.getX() == 1 ? hazard : Blocks.STONE).getDefaultState();
                return Blocks.AIR.getDefaultState();
            }));
            assertNull(launch.stance());
        }
    }

    @Test
    void aShortFlightSupportsASeparateSightingAndAWeakCrossingStillGuidesTravel() {
        var search = EyeSearch.Search.authorize(search("search:12", 4));
        var first = flight(Vec3d.ZERO, new Vec3d(0, 3, -5), 15);
        assertEquals("partial", first.advance(91, 14));
        assertEquals(-12, first.approach().z);
        assertNull(search.settle(first, 14, List.of(first.bearing()), 91, false));
        assertTrue(search.leg.z() < -100);
        assertFalse(search.leg.estimate());
        var second = ray(-41, -150, .36, -12);
        var leg = EyeFlight.nextLeg(List.of(first.bearing(), second));
        assertTrue(leg.z() < -700);
        assertFalse(leg.estimate());
        search.travel(leg, 200);
        for (int i = 0; i < 2; i++) {
            assertTrue(search.detour(Vec3d.ZERO, 400 + i * 200));
            assertFalse(search.funded(18));
            assertTrue(search.leg.z() < 0);
            search.arrived(500 + i * 200);
            assertSame(leg, search.leg);
            assertFalse(search.funded(18));
        }
        assertFalse(search.detour(Vec3d.ZERO, 1000));
    }

    @Test
    void reacquiresALandedEyeBeyondAShortSightlineWithoutRetreatingOrCreditingAnUnseenGain() {
        var eye = flight(Vec3d.ZERO, new Vec3d(0, 2, -5), 14);
        var landed = new Vec3d(1, -3, -12);
        eye.observeDrop(7, landed, 103, true);
        assertEquals(landed, eye.pickup(150));
        assertFalse(eye.recovered(13));
        assertNull(eye.pickup(170));
        var goal = EyeFlight.contact(BlockPos.ORIGIN, BlockPos.ofFloored(landed), true);
        assertFalse(goal.acceptsPartial(0, 0, 1));
        assertTrue(goal.acceptsPartial(0, 0, -4));
        assertFalse(goal.allowsStep(new Pathfinder.Step(BlockPos.ORIGIN.south(), BlockPos.ORIGIN.south(2),
            Pathfinder.MoveKind.WALK, List.of(), List.of(), 1)));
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
