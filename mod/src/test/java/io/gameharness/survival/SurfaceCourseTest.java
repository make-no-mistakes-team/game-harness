package io.gameharness.survival;

import static io.gameharness.survival.ShoreExit.Cell.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class SurfaceCourseTest {
    private static Vec3d at(int x, int z) { return new Vec3d(x + 0.5, 64, z + 0.5); }

    @Test void shortShoreCircuitsAcrossMultipleLocalTurnsAreStillOneBlockedPocket() {
        var course = new SurfaceCourse();
        course.orient(0);
        int tick = 0;
        // Each leg moves far enough to look productive by itself.
        for (int i = 0; i <= 4; i++) {
            var pos = at(i % 4 == 1 || i % 4 == 2 ? 10 : 0, i % 4 >= 2 ? 10 : 0);
            course.tick(pos, tick += 55);
            if (i == 4) break;
            course.crossed();
            course.confined(pos);
            course.commit(pos, i * Math.PI / 2);
        }
        assertTrue(course.loopDetected(tick));
        assertTrue(course.selecting());
        assertTrue(course.revisits(BlockPos.ofFloored(at(10, 0)), tick));
        assertFalse(course.revisits(BlockPos.ofFloored(at(10, 0)).down(4), tick));
        assertFalse(course.revisits(BlockPos.ofFloored(at(-10, 0)), tick));
        var feet = BlockPos.ofFloored(at(0, 0));
        ShoreExit.Probe stream = p -> p.getZ() != 0 ? BLOCKED : p.getY() >= 64 ? OPEN
            : p.getX() > 0 && p.getX() < 10 ? WATER : SOLID;
        assertFalse(course.startSwim(feet, 0, tick, stream), "don't deliberately repeat the crossing");
        assertTrue(course.startSwim(feet.east().down(), 0, tick, stream), "a wet player may still use the bank");
        course.stopSwim(tick);
        course.orient(Math.PI);
        assertFalse(course.revisits(BlockPos.ofFloored(at(10, 0)), tick + 1));
    }

    @Test void retracingLongForaysTriggersOnceAndDoesNotReleaseAtTheOldTurnaround() {
        for (int reach : new int[]{30, 42, 55}) {
            SurfaceCourse course = new SurfaceCourse();
            int tick = 0;
            for (int x = 0; x <= reach; x++) course.tick(at(x, 0), tick += 4);
            assertFalse(course.selecting());
            for (int x = reach; x >= 0; x--) course.tick(at(x, 2), tick += 4);
            assertEquals(1, course.snapshot().loops());
            assertTrue(course.snapshot().recentPathBlocks() >= 48);
            assertTrue(course.snapshot().recentNetBlocks() < 5);
            assertTrue(course.loopDetected(tick));
            course.commit(at(0, 2), Math.PI / 2);
            for (int z = 2; z <= 55; z++) {
                course.tick(at(0, z), tick += 4);
                course.advance(at(0, z));
            }
            assertTrue(course.committed());
            assertEquals(Math.PI / 2, course.bearingOr(-Math.PI / 2));
            assertFalse(course.allows(at(0, 55), -Math.PI / 2, tick));
            assertTrue(course.allows(at(0, 55), Math.PI / 4, tick));
            for (int z = 56; z <= 80; z++) course.tick(at(0, z), tick += 4);
            assertFalse(course.committed());
            assertFalse(course.loopDetected(tick));
        }
    }

    @Test void failedLaunchSuppressesNearbyReplaysThroughLongPausesAndChangesOfBearing() {
        SurfaceCourse course = new SurfaceCourse();
        course.failedBank(at(0, 0), 0, 10, "launch blocked");
        assertTrue(course.excludesLaunch(at(10, -5), 2600));
        assertFalse(course.excludesLaunch(at(40, 0), 2600));
        assertFalse(course.allows(at(0, 0), 0, 2600));
        assertTrue(course.allows(at(0, 0), Math.PI, 2600));
        course.failedBank(at(1, 2), 0.3, 2700, "launch blocked");
        assertTrue(course.loopDetected(2701));
        assertFalse(course.loopDetected(3901));
        course.commit(at(1, 2), Math.PI);
        assertFalse(course.allows(at(-15, 2), 0, 3901));
        course.reset();
        assertFalse(course.excludesLaunch(at(0, 0), 3901));
        assertEquals(0, course.snapshot().bankFailures());
    }

    @Test void aChangedDestinationCanDisplaceAnOpposingDetourWithoutErasingFailedBanks() {
        SurfaceCourse course = new SurfaceCourse();
        course.failedBank(at(0, 0), 0, 1, "blocked");
        course.commit(at(0, 0), -Math.PI / 2);
        course.orient(-Math.PI / 3);
        assertTrue(course.committed(), "small revisions keep an aligned detour");
        assertTrue(course.allowsWater(at(0, 0), Math.PI / 2, 10));
        course.orient(Math.PI / 2);
        assertFalse(course.committed());
        assertTrue(course.allows(at(0, 0), Math.PI / 2, 10));
        assertFalse(course.allowsWater(at(0, 0), 0, 11));
        course.commit(at(0, 0), Math.PI / 2);
        course.crossed();
        assertFalse(course.committed());
        assertFalse(course.selecting());
        assertTrue(course.excludesLaunch(at(0, 0), 150));
    }

    @Test void changingPlansAndSidewaysPacingCannotManufactureEscapeProgress() {
        SurfaceCourse course = new SurfaceCourse();
        course.failedBank(at(0, 0), 0, 1, "blocked");
        for (double bearing : new double[]{Math.PI, Math.PI / 2, -Math.PI / 2}) {
            assertTrue(course.selecting());
            course.commit(at(0, 0), bearing);
            for (int i = 0; i < 160 && course.committed(); i++) {
                course.bearingOr(i % 2 == 0 ? 0 : Math.PI);
                course.advance(at(i % 3, i % 4));
            }
            assertFalse(course.allows(at(0, 0), bearing, 25));
        }
        assertTrue(course.takeImpasse());
        assertFalse(course.takeImpasse(), "one physical impasse, one partial receipt");
    }

    @Test void noVisibleExitAlsoYieldsInsteadOfRotatingForever() {
        SurfaceCourse course = new SurfaceCourse();
        course.failedBank(at(0, 0), 0, 1, "blocked");
        for (int i = 0; i < 160 && course.selecting(); i++) course.advance(at(0, 0));
        assertTrue(course.takeImpasse());
    }

    @Test void treeAndItsCanopyRemainRetiredAfterAnUnplannedSwim() {
        SurfaceCourse course = new SurfaceCourse();
        BlockPos trunk = new BlockPos(10, 64, 0);
        course.pursueTree(trunk, 20);
        course.enteredWater(at(0, 0), 21);
        assertTrue(course.avoidTree(trunk.up(3), at(-3, 0), 80));
        assertTrue(course.avoidTree(trunk.east(3).up(6), at(-3, 0), 360));
        assertFalse(course.avoidTree(trunk, at(9, 0), 360), "a reachable trunk on the new bank is fair game");
        assertFalse(course.avoidTree(trunk.west(17), at(-3, 0), 360));
        course.reset();
        assertFalse(course.avoidTree(trunk, at(-3, 0), 361));
    }

    @Test void crossingRequiresEveryWaterCellAndAProvenDryRunout() {
        BlockPos feet = new BlockPos(0, 64, 0);
        ShoreExit.Probe stream = p -> {
            if (p.getZ() != 0) return BLOCKED;
            if (p.getY() >= 64) return OPEN;
            return p.getX() > 0 && p.getX() < 6 ? WATER : SOLID;
        };
        SurfaceCourse course = new SurfaceCourse();
        for (BlockPos hole : new BlockPos[]{feet.east(2).down(), feet.east(4), feet.east(5).up(),
                feet.east(6).down(), feet.east(7).down()}) {
            assertFalse(course.startSwim(feet, 0, 1, p -> p.equals(hole) ? BLOCKED : stream.at(p)));
        }
        assertFalse(course.startSwim(feet, 0, 1, p -> p.getX() >= 6 && p.getY() < 64 ? WATER : stream.at(p)));
        assertTrue(course.startSwim(feet, 0, 1, stream));
        BlockPos target = feet.east(6);
        assertEquals(target, course.swimTarget(at(1, 0), false, 5, stream));
        assertEquals(target, course.swimTarget(at(5, 0), false, 38, stream));
        assertNull(course.swimTarget(at(6, 0), true, 44, stream));
        assertFalse(course.startSwim(target, Math.PI, 45, stream), "do not swim straight back");
    }

    @Test void takesAWideObliqueChannelAndKeepsTheFarBankEvenWhenTheNearOneIsCloser() {
        BlockPos feet = new BlockPos(0, 64, 0);
        ShoreExit.Probe river = p -> p.getY() >= 64 ? OPEN : p.getX() > 0 && p.getX() < 15 ? WATER : SOLID;
        SurfaceCourse course = new SurfaceCourse();
        assertTrue(course.startSwim(feet, Math.atan2(7, 15), 1, river));
        BlockPos far = new BlockPos(15, 64, 7);
        assertEquals(far, course.swimTarget(at(1, 0), false, 2, river));
        assertEquals(far, course.swimTarget(at(5, 2), false, 32, river));
        assertEquals(far, course.swimTarget(at(10, 5), false, 62, river));
        assertEquals(far, course.swimTarget(at(14, 7), false, 92, river));
        assertNull(course.swimTarget(at(15, 7), true, 97, river));

        SurfaceCourse wet = new SurfaceCourse();
        assertTrue(wet.startSwim(feet.east().down(), Math.atan2(7, 14), 1, river));
        assertEquals(far, wet.swimTarget(at(1, 0), false, 2, river));
    }

    @Test void newWaterlineSurveyCanLeaveAnUphillDetourWithoutForgettingFailedBanks() {
        BlockPos feet = new BlockPos(0, 63, 0);
        Vec3d pos = Vec3d.ofBottomCenter(feet);
        ShoreExit.Probe river = p -> p.getY() >= 63 ? OPEN : p.getZ() > 0 && p.getZ() < 15 ? WATER : SOLID;
        SurfaceCourse course = new SurfaceCourse();
        course.confined(pos);
        course.commit(pos, Math.toRadians(-26));
        double south = Math.atan2(296, 16);
        assertTrue(course.startSwim(feet, south, 1, river));
        assertEquals(15, course.swimBank().getZ());
        assertTrue(Math.abs(course.swimBank().getX()) <= 1);
        assertNotNull(BoatCrossing.channelLaunch(pos, course.swimBank(), course.swimLevel(), river));
        course.failedPassage(pos, -0.5, 2);
        assertEquals(course.swimBank(), course.swimTarget(pos.add(0, 0, 2), false, 3, river));
        assertNotNull(course.swimBank());
        SurfaceCourse blocked = new SurfaceCourse();
        blocked.failedBank(pos, south, 1, "launch obstructed");
        assertFalse(blocked.startSwim(feet, south, 2, river));
    }

    @Test void starvingOnTheBankAllowsAShortCalmWadeButNotALongOrThreatenedCrossing() {
        assertTrue(SurfaceCourse.safeSwim(2, 300, false, 5, 1));
        assertFalse(SurfaceCourse.safeSwim(2, 300, true, 5, 1));
        assertFalse(SurfaceCourse.safeSwim(2, 300, false, 5, 2));
        assertFalse(SurfaceCourse.safeSwim(2, 230, false, 5, 1));
        assertFalse(SurfaceCourse.safeSwim(7, 300, false, 18, 1));
        assertTrue(SurfaceCourse.safeSwim(18, 300, false, 18, 1));
        assertFalse(SurfaceCourse.safeSwim(18, 100, false, 4, 1));
    }

    @Test void diagonalSwimNeedsBothShouldersAndCannotReverseDuringEscapeSelection() {
        BlockPos feet = new BlockPos(0, 64, 0);
        ShoreExit.Probe diagonal = p -> {
            if (Math.abs(p.getX() - p.getZ()) > 1) return BLOCKED;
            if (p.getY() >= 64) return OPEN;
            return p.getX() + p.getZ() > 0 && p.getX() + p.getZ() < 18 ? WATER : SOLID;
        };
        SurfaceCourse course = new SurfaceCourse();
        course.confined(at(0, 0));
        assertFalse(course.startSwim(feet, -3 * Math.PI / 4, 1, diagonal));
        assertFalse(course.startSwim(feet, Math.PI / 4, 2,
            p -> p.equals(new BlockPos(5, 65, 4)) ? BLOCKED : diagonal.at(p)));
        assertTrue(course.startSwim(feet, Math.PI / 4, 3, diagonal));
        assertEquals(feet.add(9, 0, 9), course.swimTarget(at(3, 3), false, 20, diagonal));
        assertNull(course.swimTarget(at(4, 4), false, 26,
            p -> p.equals(new BlockPos(6, 63, 7)) ? BLOCKED : diagonal.at(p)));
    }

    @Test void movementBeforeACommittedTurnDoesNotCountAsAnotherFailedForay() {
        SurfaceCourse course = new SurfaceCourse();
        for (int x = 0; x <= 54; x++) course.tick(at(x, 0), 4 * x);
        course.failedBank(at(54, 0), 0, 217, "could not launch");
        course.commit(at(54, 0), Math.PI);
        for (int x = 54; x >= 0; x--) {
            course.tick(at(x, 1), 218 + 4 * (54 - x));
            course.advance(at(x, 1));
        }
        assertTrue(course.committed(), "the only way inland can retrace the inbound leg");
        assertEquals(0, course.snapshot().loops());
        assertTrue(course.headingScore(at(0, 1), Math.PI) > course.headingScore(at(0, 1), Math.PI / 2));
    }

    @Test void aSwimAbortsOnNewObstructionsOrNoProgressAndDoesNotRelaunchAtOnce() {
        BlockPos feet = new BlockPos(0, 64, 0);
        ShoreExit.Probe stream = p -> {
            if (p.getZ() != 0) return BLOCKED;
            if (p.getY() >= 64) return OPEN;
            return p.getX() >= 3 && p.getX() < 7 ? WATER : SOLID;
        };
        SurfaceCourse course = new SurfaceCourse();
        assertTrue(course.startSwim(feet, 0, 1, stream));
        assertEquals(feet.east(7), course.swimTarget(at(1, 0), true, 5, stream));
        assertNull(course.swimTarget(at(2, 0), true, 10, p -> p.equals(feet.east(5)) ? BLOCKED : stream.at(p)));
        assertFalse(course.startSwim(feet, 0, 12, stream));
        assertTrue(course.startSwim(feet, 0, 250, stream));
        assertNotNull(course.swimTarget(at(3, 0), false, 255, stream));
        assertNull(course.swimTarget(at(3, 0), false, 295, stream));
    }
}
