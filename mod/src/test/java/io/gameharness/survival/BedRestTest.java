package io.gameharness.survival;

import static io.gameharness.survival.BedRest.Result.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.Set;
import net.minecraft.block.enums.BedPart;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class BedRestTest {
    private static final BlockPos FEET = new BlockPos(-21, 64, 37);
    private static final Vec3d EYE = FEET.toBottomCenterPos().add(0, 1.62, 0);

    @Test
    void clearWeatherNightWindowRepeatsButExcludesDawnAndDaytime() {
        assertFalse(BedRest.night(12541));
        assertTrue(BedRest.night(12542));
        assertTrue(BedRest.night(24000L * 3 + 18000));
        assertFalse(BedRest.night(24000L * 3 + 23460));
        assertFalse(BedRest.night(24000L * 4));
    }

    @Test
    void lookingAtTheChosenSupportActuallyPlacesTheHeadOnTheSecondClearCell() {
        for (Direction direction : Direction.Type.HORIZONTAL) {
            var foot = FEET.offset(direction);
            var head = foot.offset(direction);
            var site = BedRest.chooseSite(EYE, FEET, 42, Set.of(foot, head)::contains);
            assertNotNull(site);
            assertEquals(foot, site.foot());
            Vec3d delta = site.aim().subtract(EYE);
            double yaw = Math.toDegrees(Math.atan2(delta.z, delta.x)) - 90;
            assertEquals(head, site.foot().offset(Direction.fromHorizontalDegrees(yaw)));
            assertEquals(foot.down(), BlockPos.ofFloored(site.aim().add(0, -0.01, 0)));
        }
    }

    @Test
    void unusableHeadOrTwoCellsAcrossTheAimDirectionAreNotAValidBedSite() {
        assertNull(BedRest.chooseSite(EYE, FEET, 0, FEET.south()::equals));
        var transverse = Set.of(FEET.south(2), FEET.south(2).east());
        assertNull(BedRest.chooseSite(EYE, FEET, 0, transverse::contains));
        var supported = Set.of(FEET.south(), FEET.east(), FEET.east(2));
        assertEquals(FEET.east(), BedRest.chooseSite(EYE, FEET, 0, supported::contains).foot());
    }

    @Test
    void driftingAcrossTheDiagonalOrOutsideReachInvalidatesPlacement() {
        var site = new BedRest.Site(FEET.south(), Direction.SOUTH);
        assertTrue(site.aligned(EYE));
        assertFalse(site.aligned(EYE.add(1.2, 0, 0)));
        assertFalse(site.aligned(EYE.add(0, 0, -3)));
    }

    @Test
    void neverPackAnAdjacentBedOrAReplacementFacingTheOtherWay() {
        var site = new BedRest.Site(FEET.south(), Direction.SOUTH);
        assertTrue(site.matches(FEET.south(2), BedPart.HEAD, Direction.SOUTH));
        assertFalse(site.matches(FEET.south(2).east(), BedPart.HEAD, Direction.SOUTH));
        assertFalse(site.matches(FEET.south(), BedPart.FOOT, Direction.NORTH));
        assertFalse(site.matches(FEET.south(), BedPart.HEAD, Direction.SOUTH));
    }

    @Test
    void anAcceptedClickAndSunriseWithoutSleepAreNotSuccess() {
        var receipt = new BedRest.SleepReceipt(FEET.south());
        assertEquals(RUNNING, receipt.observe(false, null, true));
        for (int i = 0; i < 39; i++) assertEquals(RUNNING, receipt.observe(false, null, false));
        assertEquals(FAILED, receipt.observe(false, null, false));
    }

    @Test
    void sleepScreenCanOutlastChoreTimeoutAndTimeSyncCanFollowWakeup() {
        var receipt = new BedRest.SleepReceipt(FEET.south());
        for (int i = 0; i < 300; i++) assertEquals(RUNNING, receipt.observe(true, FEET.south(), true));
        assertEquals(RUNNING, receipt.observe(false, null, true));
        assertEquals(COMPLETED, receipt.observe(false, null, false));
    }

    @Test
    void wrongBedOrInterruptedSleepCannotAuthorizePacking() {
        var other = new BedRest.SleepReceipt(FEET.south());
        assertEquals(RUNNING, other.observe(true, FEET.east(), false));
        assertEquals(RUNNING, other.observe(false, null, false));
        var interrupted = new BedRest.SleepReceipt(FEET.south());
        assertEquals(RUNNING, interrupted.observe(true, FEET.south(), true));
        for (int i = 0; i < 40; i++) interrupted.observe(false, null, true);
        assertEquals(FAILED, interrupted.observe(false, null, true));
    }
}
