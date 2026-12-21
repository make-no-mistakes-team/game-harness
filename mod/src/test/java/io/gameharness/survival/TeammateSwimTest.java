package io.gameharness.survival;

import static io.gameharness.survival.ShoreExit.Cell.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class TeammateSwimTest {
    private static final int WATER_Y = 63;
    private static final ShoreExit.Probe LAKE = p -> p.getY() <= WATER_Y ? WATER : OPEN;

    private static BlockPos leg(Vec3d pos, Vec3d speaker, ShoreExit.Probe terrain) {
        return TeammateSwim.leg(pos, BlockPos.ofFloored(pos), speaker, terrain);
    }

    private static double horizontal(Vec3d a, Vec3d b) {
        return Math.hypot(a.x - b.x, a.z - b.z);
    }

    private static void safeForwardLeg(BlockPos target, Vec3d pos, Vec3d speaker, ShoreExit.Probe terrain) {
        assertNotNull(target);
        assertEquals(WATER_Y, target.getY(), "the destination is a surface water cell");
        assertTrue(ShoreExit.breathable(target, terrain));
        Vec3d endpoint = Vec3d.ofBottomCenter(target);
        double gap = horizontal(pos, speaker);
        double dx = (speaker.x - pos.x) / gap, dz = (speaker.z - pos.z) / gap;
        double advance = (endpoint.x - pos.x) * dx + (endpoint.z - pos.z) * dz;
        assertTrue(advance > 0, "a swim leg must move toward the speaker");
        assertTrue(advance <= gap + 1e-6, "a leg must not pass the speaker");
        assertTrue(horizontal(pos, endpoint) <= 8 + 1e-6, "each swim leg stays bounded");
        assertTrue(Math.abs((endpoint.x - pos.x) * dz - (endpoint.z - pos.z) * dx) <= .75,
            "cell rounding must not send the follower sideways");
        assertTrue(ShoreExit.clearLane(pos, endpoint, WATER_Y, .3, false, terrain),
            "the whole body needs a witnessed clear channel");
    }

    @Test
    void keepSwimmingDuringTheCrestOfAStrokeButReleaseOnLand() {
        var terrain = shore(WATER_Y + 1, 0);
        var crest = new BlockPos(2, WATER_Y + 1, 0);
        assertTrue(TeammateSwim.afloat(crest, false, false, terrain));
        assertTrue(TeammateSwim.afloat(crest.down(), true, false, terrain));
        assertFalse(TeammateSwim.afloat(crest.west(2), false, true, terrain));
        Vec3d pos = Vec3d.ofBottomCenter(crest);
        assertTrue(TeammateSwim.besideSwimmer(pos, pos.add(2, -1.6, 0), terrain));
        assertFalse(TeammateSwim.besideSwimmer(pos, pos.add(-2, 0, 0), terrain));
        assertFalse(TeammateSwim.besideSwimmer(pos, pos.add(5, 0, 0), terrain));
    }

    @Test
    void aStoppedSwimmerDoesNotPullUsOntoADistantBank() {
        ShoreExit.Probe river = p -> p.getY() > WATER_Y ? OPEN : p.getX() > 0 && p.getX() < 12 ? WATER : SOLID;
        var course = new SurfaceCourse();
        var start = new BlockPos(0, WATER_Y + 1, 0);
        Vec3d swimmer = new Vec3d(5.5, WATER_Y, .5);
        assertFalse(course.startSwim(start, 0, 20, river, BlockPos.ofFloored(swimmer)));
        assertTrue(course.startSwim(start, 0, 21, river, BlockPos.ofFloored(swimmer.add(13, 1, 0))));
        assertEquals(12, course.swimBank().getX());
        assertNotNull(course.swimTarget(new Vec3d(4.5, WATER_Y, .5), false, 40, river));
    }

    @Test
    void stalledLegYieldsToShoreRecoveryAndMovingSpeakerCanReverse() {
        var swim = new TeammateSwim();
        var pos = new Vec3d(.5, WATER_Y, .5);
        var far = pos.add(30, 0, 0);
        assertNotNull(swim.next(pos, far, 10, LAKE));
        assertNull(swim.next(pos, far, 46, LAKE));
        assertNull(swim.next(pos, far, 47, LAKE));
        assertNotNull(swim.next(pos, far, 106, LAKE));
        var back = pos.add(-12, 0, 0);
        safeForwardLeg(swim.next(pos, back, 107, LAKE), pos, back, LAKE);
    }

    @Test
    void aVisibleSwimmerProvidesAnIntermediateDestinationWithoutAFarBank() {
        Vec3d pos = new Vec3d(20.5, WATER_Y, -10.5);
        for (int[] direction : new int[][]{{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {-1, 1}}) {
            Vec3d speaker = pos.add(direction[0] * 40, 0, direction[1] * 40);
            BlockPos target = leg(pos, speaker, LAKE);
            safeForwardLeg(target, pos, speaker, LAKE);
            assertTrue(horizontal(pos, Vec3d.ofBottomCenter(target)) >= 6,
                "an unobstructed lake should allow useful progress within the leg");
        }
    }

    @Test
    void floatingHeightDoesNotTurnTheAirAboveWaterIntoTheDestination() {
        for (double y : new double[]{WATER_Y, WATER_Y + .7, WATER_Y + 1}) {
            Vec3d pos = new Vec3d(.5, y, .5);
            Vec3d speaker = new Vec3d(20.5, WATER_Y + .7, .5);
            safeForwardLeg(leg(pos, speaker, LAKE), pos, speaker, LAKE);
        }
    }

    @Test
    void arrivalNeedsNoLegAndANearbySpeakerIsNeverOvershot() {
        Vec3d pos = new Vec3d(.5, WATER_Y, .5);
        for (double gap : new double[]{0, .5, 2.9, 3}) {
            assertNull(leg(pos, pos.add(gap, 0, 0), LAKE));
        }
        Vec3d speaker = pos.add(4.7, 0, 0);
        safeForwardLeg(leg(pos, speaker, LAKE), pos, speaker, LAKE);
    }

    private static ShoreExit.Probe shore(int feetY, int lastDryX) {
        return p -> p.getX() <= lastDryX ? p.getY() < feetY ? SOLID : OPEN : LAKE.at(p);
    }

    @Test
    void aShortDryLaunchCanReachTheObservedSurfaceBelow() {
        for (int drop : new int[]{1, 2}) {
            for (int lastDryX : new int[]{0, 3}) {
                Vec3d pos = new Vec3d(.5, WATER_Y + drop, .5);
                Vec3d speaker = new Vec3d(30.5, WATER_Y + .7, .5);
                ShoreExit.Probe terrain = shore(WATER_Y + drop, lastDryX);
                BlockPos target = leg(pos, speaker, terrain);
                safeForwardLeg(target, pos, speaker, terrain);
                assertTrue(target.getX() > lastDryX, "a dry approach is not itself a swim leg");
            }
        }
    }

    @Test
    void aDeepDropOrADistantShoreDoesNotAuthorizeBlindEntry() {
        Vec3d speaker = new Vec3d(30.5, WATER_Y, .5);
        assertNull(leg(new Vec3d(.5, WATER_Y + 3, .5), speaker, shore(WATER_Y + 3, 0)));
        assertNull(leg(new Vec3d(.5, WATER_Y + 1, .5), speaker, shore(WATER_Y + 1, 4)));
        ShoreExit.Probe gap = p -> p.getX() == 1 ? OPEN : shore(WATER_Y + 1, 0).at(p);
        assertNull(leg(new Vec3d(.5, WATER_Y + 1, .5), speaker, gap),
            "air without water or support cannot join two observed portions of a route");
    }

    @Test
    void anUnobservedEntryOrLowCeilingPreventsAPlannedSwim() {
        Vec3d pos = new Vec3d(.5, WATER_Y, .5);
        Vec3d speaker = pos.add(20, 0, 0);
        for (ShoreExit.Cell barrier : new ShoreExit.Cell[]{SOLID, BLOCKED}) {
            for (int height : new int[]{WATER_Y + 1, WATER_Y + 2}) {
                ShoreExit.Probe ceiling = p -> p.getX() > 0 && p.getY() == height ? barrier : LAKE.at(p);
                assertNull(leg(pos, speaker, ceiling));
            }
        }
        ShoreExit.Probe unknown = p -> p.getX() == 1 ? BLOCKED : LAKE.at(p);
        assertNull(leg(pos, speaker, unknown));
    }

    @Test
    void anObstacleFartherAheadShortensTheLegBeforeItsColumn() {
        Vec3d pos = new Vec3d(.5, WATER_Y, .5);
        Vec3d speaker = pos.add(30, 0, 0);
        for (ShoreExit.Cell obstacle : new ShoreExit.Cell[]{SOLID, BLOCKED}) {
            ShoreExit.Probe terrain = p -> p.getX() == 6 ? obstacle : LAKE.at(p);
            BlockPos target = leg(pos, speaker, terrain);
            safeForwardLeg(target, pos, speaker, terrain);
            assertTrue(target.getX() >= 4 && target.getX() < 6,
                "use the clear approach without passing the first obstruction");
        }
        ShoreExit.Probe gap = p -> p.getX() == 6 ? OPEN : LAKE.at(p);
        BlockPos target = leg(pos, speaker, gap);
        safeForwardLeg(target, pos, speaker, gap);
        assertTrue(target.getX() < 6, "water beyond a dry gap does not prove a continuous channel");
    }

    @Test
    void aClearCenterLineCannotHideAnObstructedOrUnknownShoulder() {
        Vec3d pos = new Vec3d(.5, WATER_Y, .5);
        Vec3d speaker = pos.add(20, 0, 20);
        for (ShoreExit.Cell obstacle : new ShoreExit.Cell[]{SOLID, BLOCKED}) {
            ShoreExit.Probe terrain = p -> p.getX() == 3 && p.getZ() == 2 ? obstacle : LAKE.at(p);
            BlockPos target = leg(pos, speaker, terrain);
            if (target != null) {
                safeForwardLeg(target, pos, speaker, terrain);
                assertTrue(target.getX() < 3 && target.getZ() < 3,
                    "the body cannot cross a diagonal corner just because its center ray is clear");
            }
        }
    }
}
