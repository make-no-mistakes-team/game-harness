package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class SurfaceExpeditionTest {
    @Test
    void steadyLandSurveyRenewsBothTaskLimitsEvenAcrossLongPassagesAndRevisedTargets() {
        var survey = new SurfaceSurvey();
        survey.request(420, Vec3d.ZERO, null);
        for (int tick = 0; tick <= 7200; tick++) {
            Vec3d pos = new Vec3d(tick / 8.0, 68, 0);
            if (tick == 3000) survey.request(900, pos, null);
            // A committed passage can return early, bypassing dispatch for several seconds.
            if (tick % 400 < 250) {
                int elapsed = TaskRunner.effectiveActiveTicks(tick, survey.travelCredit(tick));
                assertTrue(elapsed < 1800);
                assertTrue(elapsed < TaskRunner.maxTaskTicks(TaskRunner.TaskKind.EXPLORE, false));
            }
            survey.observe(pos, tick, true, 0);
            if (tick < 7200) assertTrue(survey.pending());
        }
        assertTrue(survey.reached());
        assertEquals(900, survey.snapshot().netBlocks());
    }

    @Test
    void onlyNewGroundOrARequestedReversalRenewsTheSurveyNotAnotherLapOrRepeatedOrder() {
        var survey = new SurfaceSurvey();
        BlockPos east = new BlockPos(50, 67, 0);
        survey.request(0, Vec3d.ZERO, east);
        for (int tick = 0; tick <= 3600; tick++) {
            var pos = new Vec3d(.5 + tick * .125, 67, .5);
            survey.observe(pos, tick, true, 0);
            survey.travelCredit(tick);
        }
        Vec3d turnaround = new Vec3d(450.5, 67, .5);
        assertTrue(survey.request(0, turnaround, east.west(100)));
        for (int tick = 3601; tick <= 6000; tick++) {
            survey.observe(turnaround.add(-(tick - 3600) * .125, 0, 0), tick, true, 0);
            assertTrue(TaskRunner.effectiveActiveTicks(tick, survey.travelCredit(tick)) < 1800);
        }
        assertEquals(150, survey.snapshot().netBlocks());
        for (int tick = 6001; tick <= 8500; tick++) {
            var pos = new Vec3d(150.5 + Math.abs(tick % 80 - 40) * .125, 67, .5);
            if (tick % 100 == 0) survey.request(0, pos, east.west(100));
            survey.observe(pos, tick, true, 0);
            survey.travelCredit(tick);
        }
        assertTrue(TaskRunner.effectiveActiveTicks(8500, survey.travelCredit(8500)) > 1800);
        survey.pause();
        survey.request(500, turnaround, east.west(100));
        assertEquals(0, survey.travelCredit(1), "an earlier order's clock cannot extend a resumed one");
    }

    @Test
    void ferryingBackToTheSameStartingBankCannotFundRepeatedDryLaps() {
        var survey = new SurfaceSurvey();
        survey.request(500, Vec3d.ZERO, new BlockPos(100, 67, 0));
        int tick = 0;
        for (int lap = 0; lap < 30; lap++) {
            for (int i = 0; i <= 80; i++) {
                survey.observe(new Vec3d(.5 + i * .25, 67, .5), tick, true, 0);
                survey.travelCredit(tick++);
            }
            for (int i = 1; i <= 50; i++) {
                survey.observe(new Vec3d(20.5 - i * .4, 67, .5), tick++, false, 0);
            }
        }
        assertEquals(20, survey.snapshot().bestNetBlocks());
        assertTrue(TaskRunner.effectiveActiveTicks(tick, survey.travelCredit(tick)) > 1800);
    }

    @Test
    void aVerifiedPoolCanInterruptSearchWithoutDiscardingTheBearingIfCastingFails() {
        SurfaceSurvey survey = new SurfaceSurvey();
        survey.request(160, Vec3d.ZERO, null);
        for (int x = 0; x <= 80; x++) survey.observe(new Vec3d(x, 65, 0), x, true, 0);
        survey.poolFound(true);
        assertFalse(survey.pending());
        survey.poolFound(false);
        assertTrue(survey.pending());
        assertEquals(80, survey.snapshot().netBlocks());
        Vec3d coast = new Vec3d(80, 65, 0);
        assertTrue(survey.headingScore(coast, Math.PI / 2) > survey.headingScore(coast, Math.PI));
        assertTrue(survey.headingScore(coast, 0) > survey.headingScore(coast, Math.PI / 2));
    }

    @Test
    void circlesAndTaskChangesCannotManufactureProgress() {
        SurfaceSurvey survey = new SurfaceSurvey();
        survey.request(0, Vec3d.ZERO, null);
        for (int tick = 0; tick < 5000; tick++) {
            if (tick % 120 == 0) survey.request(0, Vec3d.ZERO, null);
            double a = tick / 100.0;
            survey.observe(new Vec3d(20 * Math.sin(a), 70, 20 * Math.cos(a)), tick, true, 0);
        }
        assertTrue(survey.pending());
        assertTrue(survey.snapshot().netBlocks() <= 40);
        assertEquals(0, survey.snapshot().bearingDegrees());
        assertTrue(survey.snapshot().distanceWalked() > 900);
        assertFalse(survey.snapshot().newTerrainRecently());
        assertTrue(survey.snapshot().secondsWithoutGain() > 150);
    }

    @Test
    void detourCountsNetDryTravelNotWaterOrUndergroundRelocation() {
        SurfaceSurvey survey = new SurfaceSurvey();
        survey.request(353, Vec3d.ZERO, null);
        for (int x = 0; x <= 250; x++) survey.observe(new Vec3d(x, 70, 0), x, true, 0);
        survey.observe(new Vec3d(500, 35, 0), 900, false, 1);
        for (int z = 0; z <= 200; z++) survey.observe(new Vec3d(500, 70, z), 1000 + z, true, 1);
        assertTrue(survey.pending());
        assertEquals(320, survey.snapshot().netBlocks());
        for (int z = 201; z <= 250; z++) survey.observe(new Vec3d(500, 70, z), 1000 + z, true, 1);
        assertEquals("complete", survey.snapshot().phase());
        survey.request(500, Vec3d.ZERO, null);
        assertTrue(survey.pending());
        assertEquals(353, survey.snapshot().netBlocks());
        survey.pause();
        assertFalse(survey.underway());
        survey.request(90, new Vec3d(500, 70, 250), null);
        assertTrue(survey.reached());
    }

    @Test
    void modelCanChangeCourseOrLeaveImmediatelyDespiteOpenGround() {
        var survey = new SurfaceSurvey();
        survey.request(1000, Vec3d.ZERO, null);
        for (int tick = 0; tick <= 420; tick++) survey.observe(new Vec3d(tick, 67, 0), tick, true, 0);
        assertTrue(survey.pending());
        assertEquals(420, survey.snapshot().netBlocks());
        survey.request(0, new Vec3d(420.5, 67, .5), new BlockPos(410, 65, 0));
        assertEquals(180, survey.snapshot().bearingDegrees());
        assertTrue(survey.headingScore(new Vec3d(420, 67, 0), Math.PI) > survey.headingScore(new Vec3d(420, 67, 0), 0));
        survey.pause();
        assertFalse(survey.pending());
        assertEquals("paused", survey.snapshot().phase());
        survey.request(0, Vec3d.ZERO, null);
        survey.obstruction(0, true);
        survey.obstruction(Math.PI, true);
        assertEquals(2, survey.snapshot().blockedBearings());
        assertTrue(survey.pending());
        assertEquals("surveying", survey.snapshot().phase());
    }

    @Test
    void constructionAndChannelTimeAreReportedWithoutClaimingWetDisplacement() {
        var survey = new SurfaceSurvey();
        survey.request(100, new Vec3d(.5, 65, .5), new BlockPos(0, 65, 50));
        for (int tick = 0; tick < 100; tick++) {
            Vec3d pos = new Vec3d(0, 65, tick * .5);
            survey.observe(pos, tick, tick < 40 || tick >= 80, 0);
            survey.observe(pos, tick, true, Math.PI);
        }
        assertEquals(5, survey.snapshot().activeSeconds());
        assertEquals(29, survey.snapshot().netBlocks());
        assertEquals(29, survey.snapshot().distanceWalked());
        assertEquals(90, survey.snapshot().bearingDegrees());
    }

    @Test
    void farSurfaceWaypointNeverAuthorizesACutThroughTheHill() {
        BlockPos feet = new BlockPos(80, 72, -155);
        assertTrue(SurfaceSurvey.overland(feet, new BlockPos(76, 66, -260)));
        assertFalse(SurfaceSurvey.overland(feet, new BlockPos(76, 18, -260)));
        assertFalse(SurfaceSurvey.overland(feet, null));
    }

    @Test
    void leavingACaveClearsStaleBranchMiningAndItsFrontier() {
        CaveExplorer explorer = new CaveExplorer();
        explorer.beginExploringCave(new BlockPos(0, 40, 0), 10, true);
        explorer.setActiveFrontier(new BlockPos(0, 30, 0));
        explorer.resumeSurfaceScout(30);
        assertEquals(CaveExplorer.Mode.SURFACE_SCOUT, explorer.mode());
        assertNull(explorer.activeFrontier());
        assertNull(explorer.caveEntryPos());
        assertFalse(explorer.isBrokenInFromDigging());
    }
}
