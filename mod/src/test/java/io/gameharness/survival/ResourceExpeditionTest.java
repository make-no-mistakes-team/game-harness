package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class ResourceExpeditionTest {
    private static Vec3d at(int x, int z) { return new Vec3d(x + .5, 65, z + .5); }
    private static Task order(TaskKind kind, String target, BlockPos point) {
        return new Task("order", kind, target, 4, point, true, "model");
    }
    private static final Task WOOD = order(TaskKind.GATHER_WOOD, "logs", null);
    private static final Task SCOUT = order(TaskKind.EXPLORE, "surface", null);
    private final ResourceExpedition search = new ResourceExpedition();
    private final SurfaceCourse course = new SurfaceCourse();

    private void start() {
        search.request(WOOD, at(0, 0));
        search.choose(0);
        search.observe(at(0, 0), "desert");
    }

    @Test void lateralDetoursLeaveTheSameDistanceOutstandingForThePlayerAndTheModel() {
        var target = new BlockPos(90, 65, 0);
        search.request(new Task("route", TaskKind.EXPLORE, "seek:a level", 64, target, true, "model"), at(0, 0));
        for (int i = 0; i <= 7; i++) search.observe(at(6 * i, 7 * i), "valley");
        var summary = search.snapshot(true, true, false);
        assertEquals(64, summary.netBlocks());
        assertEquals(42, summary.creditedBlocks());
        assertFalse(search.reached());
        search.observe(at(64, 49), "valley");
        assertTrue(search.reached());
        assertEquals(64, search.snapshot(true, false, false).creditedBlocks());
    }

    @Test void directedRetracingKeepsTheJourneyAliveWithoutAddingToTheDistanceQuota() {
        var progress = new TravelProgress();
        search.request(order(TaskKind.EXPLORE, "seek:ridge", new BlockPos(80, 65, 0)), at(0, 0));
        search.observe(at(0, 0), "hills");
        search.observe(at(500, 0), "hills");
        search.request(new Task("return", TaskKind.EXPLORE, "seek:ridge", 800,
            new BlockPos(-50, 65, 0), true, "model"), at(500, 0));
        progress.begin(BlockPos.ofFloored(at(500, 0)), null, 0);
        for (int i = 0; i <= 350; i++) {
            search.observe(at(500 - i, 0), "hills");
            int tick = i * 10;
            assertTrue(TaskRunner.effectiveActiveTicks(tick, progress.journeyCredit(search.travelBlocks(), tick)) < 1800);
        }
        assertEquals(150, search.netBlocks());
        assertFalse(search.reached());
        for (int tick = 3501; tick <= 6000; tick++) {
            search.observe(at(150 + tick % 8, 0), "hills");
            progress.journeyCredit(search.travelBlocks(), tick);
        }
        assertTrue(TaskRunner.effectiveActiveTicks(6000, progress.journeyCredit(search.travelBlocks(), 6000)) > 1800);
    }

    @Test void newOrdersAndLocalTurnsDoNotEndALongSearchAtTheEdgeOfTheFirstBiome() {
        start();
        Vec3d pos = at(0, 0);
        for (int step = 1; step <= 720; step++) {
            if (step % 60 == 0) search.request(step % 120 == 0 ? WOOD : SCOUT, pos);
            // Local ground quality varies around the compass; it mustn't steer us in a circle.
            double best = Double.NEGATIVE_INFINITY, heading = 0;
            for (int i = 0; i < 16; i++) {
                double candidate = i * Math.PI / 8;
                if (!search.allows(candidate, false)) continue;
                double score = search.headingScore(pos, candidate, false) + 32 * Math.cos(candidate - step * .05);
                if (score > best) {
                    best = score;
                    heading = candidate;
                }
            }
            pos = pos.add(Math.cos(heading), 0, Math.sin(heading));
            search.observe(pos, pos.x < 300 ? "desert" : pos.x < 650 ? "plains" : "forest");
            course.tick(pos, step * 4);
            assertFalse(search.reconsider(pos, course));
            assertFalse(search.allows(Math.PI, false));
        }
        var state = search.snapshot(true, course);
        assertTrue(state.netBlocks() > 650);
        assertEquals(0, course.snapshot().loops());
        assertEquals("wood", state.need());
        assertEquals(0, state.bearingDegrees());
        assertEquals("desert", state.startBiome());
        assertEquals(2, state.biomeChanges());
        assertEquals("plains", state.previousBiome());
        assertEquals("searching", state.phase());
    }

    @Test void traversingTheSameGroundCannotBuyAnotherLap() {
        start();
        for (int tick = 0; tick <= 420; tick++) {
            Vec3d pos = at(Math.abs(20 - tick % 40), 0);
            if (tick % 35 == 0) search.request(SCOUT, pos);
            search.observe(pos, "desert");
            if (search.reconsider(pos, course)) break;
        }
        assertTrue(course.selecting());
        search.observe(at(0, 0), "desert");
        var state = search.snapshot(true, course);
        assertEquals(0, state.netBlocks());
        assertEquals(20, state.bestNetBlocks());
        assertEquals("detour", state.phase());
    }

    @Test void aBadBankCanRequireBackingOutButTheFirstOpenGroundRestoresTheAxis() {
        start();
        course.failedBank(at(12, 0), 0, 10, "no landing");
        double flank = Math.PI * .6;
        assertTrue(search.allows(flank, course.selecting()));
        assertTrue(course.allows(at(12, 0), flank, 11));
        course.commit(at(12, 0), flank);
        search.request(SCOUT, at(12, 0));
        for (int z = 1; z <= 70; z++) {
            Vec3d pos = at(12, z);
            course.tick(pos, z + 11);
            course.advance(pos);
            search.observe(pos, "desert");
            assertFalse(search.reconsider(pos, course));
        }
        assertFalse(course.committed());
        assertEquals(0, search.bearing());
        assertTrue(search.headingScore(at(12, 70), 0, false) > search.headingScore(at(12, 70), flank, false));
        assertTrue(course.excludesLaunch(at(12, 0), 100));
    }

    @Test void exhaustedExitsChangeTheStrategicChoiceRatherThanRetryingTheSameBank() {
        start();
        course.failedBank(at(12, 0), 0, 1, "no landing");
        for (int i = 0; i < 100; i++) course.advance(at(12, 0));
        assertTrue(search.reconsider(at(12, 0), course));
        assertTrue(search.headingScore(at(12, 0), Math.PI / 2, true) > search.headingScore(at(12, 0), 0, true));
        search.choose(Math.PI / 2);
        assertEquals(90, search.snapshot(true, course).bearingDegrees());
        assertTrue(course.excludesLaunch(at(12, 0), 200));
    }

    @Test void aCanopyIsALeadNotSuccessAndAReissuedPointIsNotAWaypointToWalkBackTo() {
        start();
        assertTrue(search.follow(at(0, 0), new BlockPos(0, 70, 48), false));
        assertEquals(90, search.snapshot(true, course).bearingDegrees());
        Task west = order(TaskKind.EXPLORE, "surface", new BlockPos(-30, 65, 0));
        assertTrue(search.request(west, at(0, 0)));
        assertFalse(search.request(west, at(-70, 0)));
        assertFalse(search.follow(at(-70, 0), new BlockPos(0, 70, 48), false));
        assertEquals(180, search.snapshot(true, course).bearingDegrees());
        assertTrue(search.request(order(TaskKind.GATHER_WOOD, "logs", new BlockPos(-70, 65, -60)), at(-70, 0)));
        assertEquals(270, search.snapshot(true, course).bearingDegrees());
        assertFalse(search.foundWood(null), "a sighting with no usable cut does not end the search");
        assertTrue(search.hasBearing());
        assertTrue(search.foundWood(new BlockPos(-69, 66, 0)));
        assertNull(search.snapshot(true, course));
        assertFalse(search.hasBearing());
        search.request(SCOUT, at(0, 0));
        assertFalse(search.needsWood());
    }

    @Test void travelOnAnotherOrderDoesNotInflateTheSearch() {
        start();
        search.observe(at(45, 0), "desert");
        search.pause();
        search.request(SCOUT, at(500, 0));
        search.observe(at(500, 0), "desert");
        search.observe(at(510, 0), "desert");
        assertEquals(55, search.snapshot(true, course).netBlocks());
        search.observe(at(0, 0), "desert");
        assertEquals(0, search.snapshot(true, course).netBlocks());
    }

    @Test void arbitraryPurposeCanBeExtendedRedirectedPausedAndReplaced() {
        start();
        String purpose = "seek:sheltered campsite";
        Task first = new Task("a", TaskKind.EXPLORE, purpose, 800, new BlockPos(10, 64, 40), true, "model");
        assertTrue(ResourceExpedition.supports(first));
        assertTrue(search.request(first, at(10, 0)));
        assertFalse(search.needsWood());
        assertFalse(search.foundWood(new BlockPos(11, 64, 1)));
        search.observe(at(10, 0), "plains");
        search.observe(at(10, 800), "river");
        assertTrue(search.reached());
        search.pause();
        search.request(new Task("b", TaskKind.EXPLORE, purpose, 1200, null, true, "model"), at(10, 800));
        assertFalse(search.reached());
        assertEquals(90, search.snapshot(true, course).bearingDegrees());
        search.observe(at(10, 800), "river");
        search.observe(at(10, 780), "plains");
        assertTrue(search.request(new Task("c", TaskKind.EXPLORE, purpose, 0, new BlockPos(100, 64, 780), true, "model"), at(10, 780)));
        var state = search.snapshot(true, course);
        assertEquals("sheltered campsite", state.need());
        assertEquals(0, state.bearingDegrees());
        assertEquals(780, state.netBlocks());
        assertEquals(800, state.bestNetBlocks());
        assertFalse(search.reached());
        search.request(order(TaskKind.EXPLORE, "seek:fishing spot", null), at(10, 780));
        search.observe(at(10, 780), "plains");
        assertEquals(0, search.netBlocks());
        assertFalse(search.hasBearing());
    }

    @Test void unrelatedOrdersDoNotInheritAnExpeditionBearing() {
        start();
        for (Task task : new Task[]{order(TaskKind.EXPLORE, "lava", null), order(TaskKind.EXPLORE, "inspect", null),
                order(TaskKind.NAVIGATE, "", new BlockPos(4, 67, 80)), order(TaskKind.GATHER_FOOD, "food", null)}) {
            assertFalse(ResourceExpedition.supports(task));
        }
        assertEquals("paused", search.snapshot(false, course).phase());
        assertTrue(ResourceExpedition.supports(WOOD));
        assertTrue(ResourceExpedition.supports(SCOUT));
    }
}
