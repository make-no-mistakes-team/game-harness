package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class CaveJourneyTest {
    private static final BlockPos FEET = new BlockPos(0, -48, 0);
    private static final Vec3d START = Vec3d.ofBottomCenter(FEET);
    private final CaveJourney trip = new CaveJourney();

    private static TaskRunner.Task seek(String label, BlockPos direction) {
        return new TaskRunner.Task("trip", TaskRunner.TaskKind.EXPLORE, "seek:" + label, 160, direction, true, "model");
    }

    @Test void daylightIsNotAnExitInACeilingDimension() {
        var progress = new SeekProgress();
        var survey = seek("surface:open terrain", FEET.east(60));
        progress.admit(survey, START, false, true);
        assertTrue(progress.cave.surveying());
        var gallery = FEET.east(17).up(8);
        var narrow = FEET.east(8);
        var openings = List.of(narrow, gallery).stream()
            .map(p -> new Perception.CaveSight(p, -42, 0, false, 1)).toList();
        progress.cave.observe(START, "crimson_forest", Math.PI, 1);
        progress.cave.plan(FEET, openings, p -> p, p -> true, true);
        assertEquals(gallery, progress.cave.target());
        assertFalse(progress.cave.excavating());
        progress.cave.reject();
        progress.cave.plan(FEET, openings, p -> p, p -> true, true);
        assertEquals(narrow, progress.cave.target());
        progress.reset();
        progress.admit(survey, START, true, false);
        assertFalse(progress.cave.active());
    }

    @Test void aTunnelWithoutAViewCannotConsumeAnEntireSurvey() {
        var task = seek("find a view", FEET.east(160));
        assertTrue(trip.admit(task, START, false, true));
        trip.observe(START, "nether_wastes", Math.PI, 1);
        trip.plan(FEET, List.of(), p -> p, p -> true, true);
        for (int tick = 2; tick < 42; tick++) {
            trip.observeView(false, true, tick);
            trip.observeView(false, true, tick);
        }
        trip.arrive();
        assertEquals(40, trip.blindCuts());
        assertTrue(trip.needsBearing(FEET));
        trip.pause();
        trip.admit(task, START, false, true);
        trip.plan(FEET, List.of(), p -> p, p -> true, true);
        assertFalse(trip.hasLeg());
        var tread = FEET.east(9);
        trip.plan(FEET, List.of(new Perception.CaveSight(tread, -48, 0, false, 44)), p -> p, p -> true, true);
        assertEquals(tread, trip.target(), "keep a newly witnessed way out");
        trip.observeView(true, false, 45);
        assertEquals(0, trip.blindCuts());
        assertFalse(trip.needsBearing(FEET));
    }

    @Test void nearTheEndOfABlindSurveyDoNotCommitAnotherFullTunnel() {
        assertTrue(trip.admit(seek("open ground", FEET.east(160)), START, true, true));
        trip.observe(START, "nether_wastes", 0, 1);
        trip.plan(FEET, List.of(), p -> p, p -> true, true);
        for (int i = 1; i <= 18; i++) trip.observeView(false, true, i);
        trip.arrive();
        trip.plan(FEET.east(9), List.of(), p -> p, p -> true, true);
        assertEquals(FEET.east(12), trip.target());
        for (int i = 19; i <= 24; i++) trip.observeView(false, true, i);
        trip.arrive();
        trip.plan(FEET.east(12), List.of(), p -> p, p -> true, true);
        assertFalse(trip.hasLeg());
    }

    @Test void aDeliberateUndergroundLegMayContinueWhileItsCutsArePaying() {
        var task = seek("underground:cross rock", FEET.east(90).up(16));
        assertTrue(trip.admit(task, START, true, true));
        trip.observe(START, "nether_wastes", Math.PI, 1);
        trip.plan(FEET, List.of(), p -> p, p -> true, true);
        assertTrue(trip.target().getY() > FEET.getY());
        for (int tick = 2; tick < 140; tick++) trip.observeView(false, true, tick);
        trip.arrive();
        var now = FEET.east(64).up(16);
        trip.plan(now, List.of(), p -> p, p -> true, true);
        assertTrue(trip.hasLeg());
        assertFalse(trip.needsBearing(now));
    }

    @Test void undergroundIntentFollowsAReachableGalleryRatherThanAnExitOrHazard() {
        assertTrue(trip.admit(seek("new mineral veins", FEET.east(100).down(2)), START, true));
        trip.observe(START, "dripstone_caves", Math.PI, 1);
        var east = FEET.east(10).down();
        var hazards = FEET.east(20).down(2);
        var sides = List.of(FEET.west(10), FEET.up(8), east, hazards, FEET.east(16));
        var sights = sides.stream().map(p -> new Perception.CaveSight(p, -50, 0, false, 60)).toList();
        trip.plan(FEET, sights, pos -> pos.equals(FEET.east(16)) ? null : pos, p -> !p.equals(hazards), true);
        assertEquals(east, trip.target());
        assertFalse(trip.excavating());
        assertEquals(-50, trip.level());
        trip.arrive();
        assertFalse(trip.admit(seek("surface:food", FEET.north(12)), START, true));
        assertFalse(trip.active());
    }

    @Test void blockedLegTestsOppositeFlanksThenReleasesRatherThanMiningForever() {
        assertTrue(trip.admit(seek("underground:another cavern", FEET.east(80).down(12)), START, false));
        trip.observe(START, "plains", 0, 1);
        trip.plan(FEET, List.of(), p -> p, p -> true, false);
        assertFalse(trip.hasLeg());
        for (int side : new int[]{0, 1, -1}) {
            trip.plan(FEET, List.of(), p -> p, p -> true, true);
            assertTrue(trip.excavating());
            assertTrue(trip.target().getX() > FEET.getX());
            assertEquals(side, Integer.signum(trip.target().getZ()));
            assertEquals(-52, trip.target().getY());
            trip.reject();
        }
        assertTrue(trip.exhausted());
        assertEquals("blocked", trip.snapshot().phase());
        assertTrue(trip.admit(seek("underground:another cavern", FEET.west(30)), START, true));
        assertFalse(trip.exhausted());
        trip.reset();
        assertFalse(trip.admit(seek("meadows", FEET.north(100)), START, false));
    }

    @Test void unreachableWalkingGoalsDoNotSpendTheOnlyChanceToCutThroughRock() {
        var candidates = java.util.stream.IntStream.rangeClosed(1, 6)
            .mapToObj(i -> new Perception.CaveSight(FEET.east(3 * i), -48, 0, false, 1)).toList();
        assertTrue(trip.admit(seek("a higher viewpoint", FEET.east(60).up(9)), START, true, true));
        trip.observe(START, "nether_wastes", 0, 1);
        for (int i = 0; i < 3; i++) {
            trip.plan(FEET, candidates, p -> p, p -> true, true);
            assertTrue(trip.hasLeg());
            assertFalse(trip.excavating());
            trip.reject();
        }
        assertFalse(trip.exhausted(), "no excavation has been attempted");
        trip.plan(FEET, candidates, p -> p, p -> true, true);
        assertTrue(trip.excavating());
        assertTrue(trip.target().getY() > FEET.getY());
        trip.reject();
        trip.plan(FEET, candidates, p -> p, p -> false, true);
        assertFalse(trip.hasLeg(), "never override an unsafe wall");
    }

    @Test void reissuedOrderKeepsDistanceAndDoesNotTurnTowardAPassedMarker() {
        var task = seek("quartz", FEET.east(30));
        trip.admit(task, START, true);
        for (int x = 0; x <= 160; x++) {
            Vec3d pos = START.add(x, 0, 0);
            if (x == 90) trip.admit(task, START.add(x - 1, 0, 0), true);
            trip.observe(pos, "basalt_deltas", Math.PI, x + 1);
            assertEquals(x == 160, trip.reached());
        }
        assertEquals(0, trip.snapshot().bearingDegrees());
        assertEquals(160, trip.netBlocks());
    }

    @Test void aGlanceAtAJunctionIsBoundedAndNeverReversesTheSuppliedCourse() {
        trip.admit(seek("underground:check the passage", FEET.east(30)), START, true);
        trip.observe(START, "plains", 0, 1);
        assertNull(trip.glance(FEET, Math.PI, 2));
        var peek = trip.glance(FEET, Math.PI / 4, 3);
        assertTrue(peek.getX() > FEET.getX());
        assertEquals(peek, trip.glance(FEET, null, 8));
        assertNull(trip.glance(FEET, Math.PI / 4, 20));
        assertFalse(trip.hasLeg());
        assertEquals(0, trip.netBlocks());
    }

    @Test void witnessedLevelTreadNeedsNeitherACaveWallLabelNorAPick() {
        VanillaTags.load();
        trip.admit(seek("underground:an opening", FEET.east(40)), START, true);
        trip.observe(START, "plains", 0, 1);
        var sight = new Perception(null, false);
        var passage = FEET.east(8);
        var steep = FEET.east(18).up(9);
        var openings = List.of(new Perception.CaveSight(steep, steep.getY(), 0, false, 1));
        trip.plan(FEET, openings, p -> p, p -> true, false, sight);
        assertFalse(trip.hasLeg());
        sight.recordObserved(passage, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(passage.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(passage.down(), Blocks.NETHERRACK.getDefaultState(), false);
        trip.plan(FEET, openings, p -> p, p -> true, false, sight);
        assertEquals(passage, trip.target());
        assertFalse(trip.excavating());
    }

    @Test void repeatedPartialRoutesLoseTheirLegWhileRealCutsAndAdvancesKeepIt() {
        trip.admit(seek("underground:passages", FEET.east(50)), START, true);
        trip.observe(START, "plains", 0, 1);
        trip.plan(FEET, List.of(), p -> p, p -> true, true);
        for (int i = 0; i < 150; i++) assertFalse(trip.stalled(FEET, 0));
        for (int i = 0; i < 150; i++) assertFalse(trip.stalled(FEET, 1));
        for (int i = 0; i < 150; i++) assertFalse(trip.stalled(FEET.east(), 1));
        for (int i = 0; i < 50; i++) trip.stalled(i % 2 == 0 ? FEET : FEET.east(), 1);
        assertTrue(trip.stalled(FEET, 1));
    }

    @Test void floodNearFeetWalksBackToDryTunnelInsteadOfStoppingInOneTick() {
        VanillaTags.load();
        var sight = new Perception(null, false);
        trip.admit(seek("underground:another iron seam", FEET.east(30)), START, true);
        trip.observe(START, "plains", 0, 1);
        for (int x = 1; x <= 7; x++) {
            var dry = FEET.west(x);
            sight.recordObserved(dry, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(dry.up(), Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(dry.down(), Blocks.STONE.getDefaultState(), false);
        }
        trip.plan(FEET, List.of(), p -> p, p -> true, false, sight);
        assertFalse(trip.hasLeg(), "forward search alone ignores the dry tunnel behind");
        assertTrue(trip.retreatDry(FEET, sight, p -> true, p -> p.getX() > FEET.getX() - 5));
        assertTrue(trip.hasLeg());
        assertFalse(trip.excavating());
        assertEquals(FEET.west(5), trip.target());
    }
}
