package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class SurfaceExpeditionTest {
    @Test
    void aVerifiedPoolCanInterruptSearchWithoutDiscardingTheBearingIfCastingFails() {
        SurfaceSurvey survey = new SurfaceSurvey();
        survey.request();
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
    void circlesAndTaskChangesCannotBuyUndergroundFallback() {
        SurfaceSurvey survey = new SurfaceSurvey();
        survey.request();
        for (int tick = 0; tick < 5000; tick++) {
            if (tick % 120 == 0) survey.request();
            double a = tick / 100.0;
            survey.observe(new Vec3d(20 * Math.sin(a), 70, 20 * Math.cos(a)), tick, true, 0);
        }
        assertTrue(survey.pending());
        assertTrue(survey.snapshot().netBlocks() <= 40);
        assertEquals(0, survey.snapshot().bearingDegrees());
    }

    @Test
    void detourCountsNetDryTravelNotWaterOrUndergroundRelocation() {
        SurfaceSurvey survey = new SurfaceSurvey();
        survey.request();
        for (int x = 0; x <= 250; x++) survey.observe(new Vec3d(x, 70, 0), x, true, 0);
        survey.observe(new Vec3d(500, 35, 0), 900, false, 1);
        for (int z = 0; z <= 200; z++) survey.observe(new Vec3d(500, 70, z), 1000 + z, true, 1);
        assertTrue(survey.pending());
        assertEquals(320, survey.snapshot().netBlocks());
        for (int z = 201; z <= 250; z++) survey.observe(new Vec3d(500, 70, z), 1000 + z, true, 1);
        assertEquals("complete", survey.snapshot().phase());
        survey.request();
        assertFalse(survey.pending());
    }

    @Test
    void impasseNeedsPhysicalEvidenceOnDistinctAttemptsAtTheSamePocket() {
        SurfaceSurvey survey = new SurfaceSurvey();
        survey.request();
        for (int t = 0; t < 900; t++) {
            survey.observe(Vec3d.ZERO, t, true, 0);
            survey.obstruction(0, true);
            survey.obstruction(t * 0.1, false);
        }
        assertTrue(survey.pending());
        for (int t = 900; t < 1200; t++) {
            survey.observe(Vec3d.ZERO, t, true, 0);
            if (t % 60 == 0) survey.obstruction(t / 60 * Math.PI / 2, true);
        }
        assertEquals("impasse", survey.snapshot().phase());
    }

    @Test
    void staleUndergroundAdviceDoesNotOverrideFieldworkOrRetargetAnOreRequest() {
        assertTrue(SurfaceSurvey.fallbackOrder(TaskRunner.TaskKind.DIG_DOWN, "lava"));
        assertTrue(SurfaceSurvey.fallbackOrder(TaskRunner.TaskKind.EXPLORE_CAVE, "lava_pool"));
        assertTrue(SurfaceSurvey.fallbackOrder(TaskRunner.TaskKind.DESCEND_DROP, "cliff_stair"));
        assertFalse(SurfaceSurvey.fallbackOrder(TaskRunner.TaskKind.EXPLORE_CAVE, "iron"));
        assertFalse(SurfaceSurvey.fallbackOrder(TaskRunner.TaskKind.DIG_DOWN, "diamond"));
        assertFalse(SurfaceSurvey.fallbackOrder(TaskRunner.TaskKind.RECOVER_ITEMS, "last_death"));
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
