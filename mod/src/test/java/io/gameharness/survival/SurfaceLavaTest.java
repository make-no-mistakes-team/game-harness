package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class SurfaceLavaTest {
    private static final BlockPos START = new BlockPos(-91, 82, 54);
    private static final BlockPos GLIMPSE = START.south(59).west(10).down(15);
    private static final TaskRunner.Task SURVEY = new TaskRunner.Task("search", TaskRunner.TaskKind.EXPLORE,
        "lava", 512, START.west(135), true, "model");
    private final Perception sight = new Perception(null, false);

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void glimpse() {
        sight.enterDimension(World.OVERWORLD);
        sight.recordLavaSight(START, GLIMPSE, Blocks.LAVA.getDefaultState(), 13);
    }

    private JsonObject reported(BlockPos feet) {
        for (var entry : sight.travelLeadsFrom(feet).getAsJsonArray("nearest")) {
            var object = entry.getAsJsonObject();
            if (object.get("kind").getAsString().equals("lava_sighting")) return object;
        }
        return null;
    }

    private void tread(BlockPos feet) {
        sight.recordObserved(feet.down(), Blocks.OAK_LEAVES.getDefaultState(), false);
        for (int dy = 0; dy <= 2; dy++) sight.recordObserved(feet.up(dy), Blocks.AIR.getDefaultState(), false);
    }

    @Test void sightingSurvivesCombatAndWalkingOutOfLocalRangeWithoutCountingAsABank() {
        glimpse();
        var primary = START.west(52);
        sight.observedLava().clear();
        var lead = reported(primary);
        assertEquals(GLIMPSE.getX(), lead.get("x").getAsInt());
        assertTrue(lead.get("needsRecheck").getAsBoolean());
        assertFalse(lead.has("previouslySeenStill"));
        assertTrue(sight.observedLava().isEmpty());
        assertEquals(0, LavaSearch.bestClusterSize(sight, primary, 96));
        var probe = sight.surfaceLava();
        assertTrue(probe.begin(SURVEY, primary, 430, true));
        assertEquals(GLIMPSE, probe.focus());
        assertTrue(probe.look(false));
        // A later defensive interruption changes the pose, not the question.
        probe.displaced();
        assertTrue(probe.begin(SURVEY, primary.south(3), 640, true));
        assertEquals(GLIMPSE, probe.focus());
    }

    @Test void distantSurfaceEvidenceDoesNotComeFromAudioNearbyDripsOrUndergroundMemory() {
        sight.enterDimension(World.OVERWORLD);
        sight.hear(new Perception.AudioCue("lava", "S", Math.PI / 2, "far", 0), START);
        var lava = Blocks.LAVA.getDefaultState();
        sight.recordLavaSight(START, START.east(4), lava, 15);
        sight.recordLavaSight(START.west(45), START.east(4), lava, 15);
        sight.recordLavaSight(START, GLIMPSE, lava.with(FluidBlock.LEVEL, 4), 15);
        sight.recordLavaSight(START, GLIMPSE.west(5), lava, 0);
        sight.recordObserved(GLIMPSE.east(2), lava, true);
        assertNull(reported(START));
        assertFalse(sight.surfaceLava().begin(SURVEY, START, 10, true));
    }

    @Test void observationIsDimensionLocalAndContradictionRemovesIt() {
        glimpse();
        sight.enterDimension(World.NETHER);
        assertNull(reported(START));
        sight.enterDimension(World.OVERWORLD);
        assertNotNull(reported(START));
        sight.recordObserved(GLIMPSE, Blocks.OBSIDIAN.getDefaultState(), false);
        assertNull(reported(START));
        assertFalse(sight.surfaceLava().begin(SURVEY, START, 10, true));
    }

    @Test void unrelatedOrdersDoNotAuthorizeMovementOrUseUpTheOpportunity() {
        glimpse();
        var probe = sight.surfaceLava();
        for (var label : new String[]{"surface", "seek:underground:lava", "seek:new land", "inspect"}) {
            var task = new TaskRunner.Task("other", TaskRunner.TaskKind.EXPLORE, label, 0, null, true, "model");
            assertFalse(probe.begin(task, START, 101, true));
        }
        assertFalse(probe.begin(SURVEY, START, 102, false));
        assertTrue(probe.begin(SURVEY, START, 103, true));
        assertFalse(probe.begin(SURVEY, START, 3700, true));
    }

    @Test void aGlanceCanEarnSeveralVerifiedLegsThenYieldsToLocalInspection() {
        glimpse();
        for (int i = 0; i <= 55; i++) tread(START.south(i).down(i / 4));
        var probe = sight.surfaceLava();
        var feet = START;
        for (int i = 0; i < 10; i++) {
            assertTrue(probe.begin(SURVEY, feet, 100 + 90 * i, true));
            for (int frame = 0; frame < 12; frame++) assertTrue(probe.look(true));
            assertFalse(probe.look(true));
            if (!probe.advance(sight, feet, p -> true)) break;
            var plan = probe.plan();
            assertTrue(SurfaceLava.safe(sight, plan));
            assertTrue(plan.steps().size() <= 12);
            assertTrue(plan.bestNode().getSquaredDistance(GLIMPSE) < feet.getSquaredDistance(GLIMPSE));
            feet = plan.bestNode();
            probe.settled(feet, RouteExecutor.Status.COMPLETE);
        }
        assertTrue(feet.getSquaredDistance(GLIMPSE) < 16 * 16);
        assertFalse(probe.active());
        assertFalse(probe.begin(SURVEY, feet, 1100, true));
        assertEquals(1, sight.observedLava().size());
    }

    @Test void unreachableShelfRequiresReturningByWitnessedStepsAndRetiresTheFailedLead() {
        glimpse();
        var probe = sight.surfaceLava();
        for (int i = 0; i <= 4; i++) tread(START.south(i).down(i));
        var lip = START.south(4).down(4);
        tread(lip.south().down(6));
        assertTrue(probe.begin(SURVEY, START, 30, true));
        assertTrue(probe.advance(sight, START, p -> true));
        assertEquals(lip, probe.plan().bestNode());
        probe.settled(lip, RouteExecutor.Status.COMPLETE);
        assertTrue(probe.advance(sight, lip, p -> true));
        assertTrue(probe.returning());
        assertEquals(START, probe.plan().bestNode());
        probe.settled(START, RouteExecutor.Status.COMPLETE);
        sight.recordLavaSight(START, GLIMPSE, Blocks.LAVA.getDefaultState(), 14);
        assertFalse(probe.begin(SURVEY, START, 180, true));
        assertFalse(reported(START).get("needsRecheck").getAsBoolean());
    }

    @Test void lostSupportInvalidatesTheWholeLegAndAnIsolatedLedgeIsNotAnExit() {
        glimpse();
        for (int i = 0; i <= 3; i++) tread(START.south(i));
        var probe = sight.surfaceLava();
        assertTrue(probe.begin(SURVEY, START, 10, true));
        assertTrue(probe.advance(sight, START, p -> true));
        sight.recordObserved(START.south().down(), Blocks.AIR.getDefaultState(), false);
        assertFalse(SurfaceLava.safe(sight, probe.plan()));
        probe.settled(START, RouteExecutor.Status.INVALIDATED);
        assertFalse(probe.advance(sight, START, p -> true));
        assertFalse(probe.begin(SURVEY, START, 90, true));
    }

    @Test void standingAboveTheSightingIsNotEquivalentToReachingItsLevel() {
        glimpse();
        var overlook = GLIMPSE.north(12).up(12);
        sight.recordLavaSight(overlook, GLIMPSE, Blocks.LAVA.getDefaultState(), 12);
        for (int i = 0; i <= 8; i++) tread(overlook.south(i).down(i));
        var probe = sight.surfaceLava();
        assertTrue(probe.begin(SURVEY, overlook, 75, true));
        assertTrue(probe.advance(sight, overlook, p -> true));
        assertEquals(overlook.south(8).down(8), probe.plan().bestNode());
        assertTrue(probe.onLeg(overlook));
        assertFalse(probe.onLeg(overlook.east(3)));
        probe.redirect(overlook, Math.PI / 2);
        assertTrue(probe.active(), "turning toward the sighting keeps the approach");
        probe.redirect(overlook, -Math.PI / 2);
        assertFalse(probe.begin(SURVEY, overlook, 80, true));
    }

    @Test void inspectionBudgetCountsActualWorkAndReleasesAtAGroundedBoundary() {
        glimpse();
        var probe = sight.surfaceLava();
        assertTrue(probe.begin(SURVEY, START, 10, true));
        for (int tick = 0; tick < 1000; tick++) assertTrue(probe.charge(true));
        assertTrue(probe.charge(false));
        assertFalse(probe.charge(true));
        assertFalse(probe.begin(SURVEY, START, 1200, true));
    }

    @Test void afterACombatSidestepTheOldSightLineIsAViewOnlyWhenTheTreadStillExists() {
        glimpse();
        var probe = sight.surfaceLava();
        tread(START);
        tread(START.south());
        tread(START.south(2));
        var after = START.south(2);
        assertTrue(probe.begin(SURVEY, after, 90, true));
        assertTrue(probe.advance(sight, after, p -> true));
        assertEquals(START, probe.plan().bestNode());
        sight.recordObserved(START.down(), Blocks.AIR.getDefaultState(), false);
        assertFalse(SurfaceLava.safe(sight, probe.plan()));
        probe.displaced();
        assertFalse(probe.advance(sight, after, p -> true));
    }
}
