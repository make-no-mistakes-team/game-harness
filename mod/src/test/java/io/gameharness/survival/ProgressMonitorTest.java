package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.Deque;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ProgressMonitorTest {
    @Test void surfacingReflexCannotHideDrowningUnderALowRoof() {
        var m = new ProgressMonitor();
        var route = task(TaskRunner.TaskKind.NAVIGATE, "stairs");
        for (int tick = 0; tick <= 100; tick += 20) {
            m.observeBreath(BlockPos.ORIGIN.up(tick / 20 % 2), true, 180 - tick, tick);
            m.observeWork(route, true, 0, -1, tick);
            assertEquals(tick >= 40, m.latest().active());
            assertFalse(m.localEscapeDue(route), "Don't let navigation override the breathing reflex");
        }
        assertEquals(1, m.alertSequence());
        assertEquals("trapped_underwater", m.toAlertJson().get("diagnosis").getAsString());
        m.observeBreath(BlockPos.ORIGIN.east(3), true, 60, 120);
        assertFalse(m.latest().active());
        m.observeBreath(BlockPos.ORIGIN.east(3), false, 70, 140);
        assertFalse(m.latest().active());
    }

    @Test
    void detectsUndergroundSquareLoopEvenWhileMovingEverySecond() {
        Deque<ProgressMonitor.Sample> history = new ArrayDeque<>();
        int[][] square = {{5, 35, 561}, {5, 36, 555}, {1, 32, 561}, {0, 32, 555}};
        for (int sec = 0; sec < 50; sec++) {
            int[] p = square[(sec / 4) & 3];
            history.addLast(new ProgressMonitor.Sample(
                14000 + sec * 20, new BlockPos(p[0], p[1], p[2]), 12345,
                "gather_food", "detouring around overhead hazard", false
            ));
        }
        ProgressMonitor.LoopMetrics metrics = ProgressMonitor.analyzeLoop(history, 45);
        assertTrue(metrics.loopDetected(), "Expected 6x6 square loop to be flagged");
        assertTrue(metrics.bboxSpan() <= 16);
    }

    @Test
    void ignoresStraightLineTravelAndLegitimateFurnaceWaits() {
        Deque<ProgressMonitor.Sample> travel = new ArrayDeque<>();
        for (int sec = 0; sec < 50; sec++) {
            travel.addLast(new ProgressMonitor.Sample(
                1000 + sec * 20, new BlockPos(sec * 2, 68, 0), 999,
                "explore", "exploring terrain", false
            ));
        }
        assertFalse(ProgressMonitor.analyzeLoop(travel, 45).loopDetected());

        Deque<ProgressMonitor.Sample> smelting = new ArrayDeque<>();
        for (int sec = 0; sec < 50; sec++) {
            smelting.addLast(new ProgressMonitor.Sample(
                2000 + sec * 20, new BlockPos(10, 64, 10), 999,
                "smelt", "waiting for furnace", true
            ));
        }
        assertFalse(ProgressMonitor.analyzeLoop(smelting, 45).loopDetected());
    }

    private static TaskRunner.Task task(TaskRunner.TaskKind kind, String target) {
        return new TaskRunner.Task("order-" + target, kind, target, 4, null, true, "model");
    }

    private static void sample(ProgressMonitor monitor, int tick, BlockPos feet, int inventory, boolean surfaceAlert) {
        monitor.observeSample(new ProgressMonitor.Sample(tick, feet, inventory, "gather_wood", "", false),
            true, 0, surfaceAlert, null, null);
    }

    @Test void newTreadsAndBareHandedCutsAreProgressEvenWithNoHarvestAndTwoPastEscapes() {
        var m = new ProgressMonitor();
        var wood = task(TaskRunner.TaskKind.GATHER_WOOD, "logs");
        var pit = new BlockPos(65, 50, 21);
        m.recordLocalEscapeHandled(pit, "confined", 100);
        m.recordLocalEscapeHandled(pit, "confined", 620);
        for (int tick = 700; tick <= 3100; tick += 20) {
            // A grounded step every 14s, including several levels without a pickup.
            m.observeWork(wood, false, 0, -1, tick);
            sample(m, tick, pit.up((tick - 700) / 280), 1, false);
            assertFalse(m.latest().active());
            assertFalse(m.localEscapeDue(wood));
        }
        for (int i = 1; i <= 800; i++) {
            int tick = 3100 + i;
            m.observeWork(wood, false, i / 810f, -1, tick);
            if (i % 20 == 0) sample(m, tick, pit.up(8), 1, false);
            assertFalse(m.latest().active());
            assertFalse(m.localEscapeDue(wood));
        }
        // Holding attack on an unchanged crack stage must not buy unlimited time.
        for (int tick = 3920; tick <= 4740; tick += 20) {
            m.observeWork(wood, false, .99f, -1, tick);
            sample(m, tick, pit.up(8), 1, false);
        }
        assertTrue(m.latest().active());
        m.observeWork(wood, false, 0, 4741, 4741);
        assertFalse(m.latest().active());
    }

    @Test void paidWorkMealsAndEmergencyActionsCannotCarryAStallIntoTheNextOrder() {
        var m = new ProgressMonitor();
        var old = task(TaskRunner.TaskKind.GATHER_FOOD, "food");
        var next = task(TaskRunner.TaskKind.GATHER_WOOD, "logs");
        m.observeWork(old, false, 0, -1, 0);
        for (int tick = 0; tick <= 800; tick += 20) sample(m, tick, BlockPos.ORIGIN, 10, false);
        assertTrue(m.localEscapeDue(old));
        assertFalse(m.localEscapeDue(next));
        m.observeWork(next, false, 0, -1, 801);
        assertFalse(m.latest().active());
        for (int tick = 820; tick <= 2420; tick += 20) {
            m.observeWork(next, true, 0, -1, tick);
            sample(m, tick, BlockPos.ORIGIN, 10, true);
            assertFalse(m.latest().active());
        }
        m.observeWork(next, false, 0, -1, 2421);
        sample(m, 2440, BlockPos.ORIGIN, 10, true);
        assertFalse(m.latest().active());
        assertFalse(m.localEscapeDue(next));
    }

    @Test void newSuppliesEndTheCurrentAlertEvenIfTheCourseRemembersTheBank() {
        for (var kind : new TaskRunner.TaskKind[]{TaskRunner.TaskKind.GATHER_WOOD,
                TaskRunner.TaskKind.GATHER_FOOD, TaskRunner.TaskKind.MINE_ORE}) {
            var m = new ProgressMonitor();
            var order = task(kind, "supplies");
            m.observeWork(order, false, 0, -1, 0);
            for (int tick = 0; tick <= 800; tick += 20) {
                m.observeSample(new ProgressMonitor.Sample(tick, BlockPos.ORIGIN, 10, kind.name(), "", false),
                    true, 0, true, null, null);
            }
            assertTrue(m.latest().active());
            for (int tick = 820; tick <= 1280; tick += 20) {
                m.observeSample(new ProgressMonitor.Sample(tick, BlockPos.ORIGIN, 11 + (tick - 820) / 200,
                    kind.name(), "", false), true, 0, true, null, null);
                assertFalse(m.latest().active());
                assertFalse(m.localEscapeDue(order));
            }
        }
    }

    @Test void repeatedClimbAndReturnToSameBankTriggersOneAlertWithoutReversingTheSurfaceEscape() {
        var m = new ProgressMonitor();
        var task = task(TaskRunner.TaskKind.NAVIGATE, "upper_bank");
        int[] x = {238,237,234,236,239,237,235,235,238,238,236,235,237,239,236,234,236,239,
            237,235,235,237,239,236,234,237,239,237,235,236,238,238,236,235,237};
        int[] y = {79,80,82,80,78,79,81,81,79,79,80,82,79,78,80,82,80,79,
            79,81,81,79,79,80,82,80,78,80,82,81,79,79,81,82,79};
        for (int i = 0; i < x.length; i++) {
            int tick = 89561 + i * 20;
            if (i == 14) task = task(TaskRunner.TaskKind.NAVIGATE, "different_waypoint");
            m.observeWork(task, false, 0, -1, tick);
            m.observeSample(new ProgressMonitor.Sample(tick, new BlockPos(x[i], y[i], 40),
                5, "navigate", "", false), true, 0, i >= 30, null, null);
            if (i == 29) assertTrue(m.latest().loopDetected(), "detect the loop even before a course alert");
            if (i >= 30) assertFalse(m.localEscapeDue(task));
        }
        assertTrue(m.latest().active());
        assertEquals(1, m.alertSequence());
    }

    @Test void successfullyCollectingOreEndsASequenceOfFailedAttempts() {
        var receipts = java.util.List.of(
            new TaskRunner.TaskReceipt("a", "mine_ore", "iron", "failed", "unreachable", 100),
            new TaskRunner.TaskReceipt("b", "mine_ore", "iron", "timeout", "blocked", 300),
            new TaskRunner.TaskReceipt("c", "mine_ore", "iron", "failed", "flooded", 600),
            new TaskRunner.TaskReceipt("d", "mine_ore", "iron", "completed", "carrying 7 of 7 raw_iron", 850));
        assertFalse(ProgressMonitor.analyzeMacroLoop(new ArrayDeque<>(), receipts, 900, 0).active());
    }

    @Test
    void macroLoopDetectsMultiMinuteRegionStallAndRepeatedFailures() {
        Deque<ProgressMonitor.MacroSample> history = new ArrayDeque<>();
        for (int i = 0; i < 24; i++) {
            history.addLast(new ProgressMonitor.MacroSample(
                10000 + i * 200, (i % 5) * 3, -40 + (i % 3), (i % 4) * 3,
                "minecraft:overworld", 4242, "fill_water"
            ));
        }
        var receipts = java.util.List.of(
            new TaskRunner.TaskReceipt("r1", "navigate", "west", "failed", "route stuck", 13800),
            new TaskRunner.TaskReceipt("r2", "navigate", "north", "failed", "route stuck", 14100),
            new TaskRunner.TaskReceipt("r3", "navigate", "south", "failed", "route stuck", 14500)
        );
        var snap = ProgressMonitor.analyzeMacroLoop(history, receipts, 14600, 1);
        assertTrue(snap.active());
        assertEquals("repeated_navigate_failures_in_stalled_region", snap.diagnosis());
        assertEquals(3, snap.repeatedFailedCount());

        // When player changes Y level across 30+ blocks with no failures, macro loop must NOT fire
        Deque<ProgressMonitor.MacroSample> descending = new ArrayDeque<>();
        for (int i = 0; i < 24; i++) {
            descending.addLast(new ProgressMonitor.MacroSample(
                10000 + i * 200, i * 2, 60 - i * 4, 0,
                "minecraft:overworld", 4242, "dig_down"
            ));
        }
        assertFalse(ProgressMonitor.analyzeMacroLoop(descending, java.util.List.of(), 14600, 1).active());
    }

    @Test void aTwoTreadLoopAndAJumpCannotRenewTravelForever() {
        var watch = new ProgressMonitor.TravelWatch();
        int replans = 0, releases = 0;
        for (int tick = 0; tick < 160; tick++) {
            double x = tick % 20 < 10 ? -12.6 : -11.9;
            double y = tick % 20 < 7 ? 70 : tick % 20 < 11 ? 71.2 : 71;
            var response = watch.observe(true, x, y, 9.5);
            if (response == ProgressMonitor.TravelWatch.Response.REPLAN) replans++;
            if (response == ProgressMonitor.TravelWatch.Response.ABANDON) releases++;
        }
        assertEquals(1, replans);
        assertEquals(1, releases);
        watch.reset();
        for (int tick = 0; tick < 480; tick++)
            assertEquals(ProgressMonitor.TravelWatch.Response.NONE,
                watch.observe(true, -12.6, 70 - tick / 38, 9.5 + tick % 2));
    }

    @Test void travelWithoutMovementReplansThenReleasesTheTaskButWorkAndRealStepsResetIt() {
        var watch = new ProgressMonitor.TravelWatch();
        var none = ProgressMonitor.TravelWatch.Response.NONE;
        for (int tick = 1; tick <= 59; tick++) {
            assertEquals(none, watch.observe(true, 1, -24, (tick % 2) * 0.1));
        }
        assertEquals(ProgressMonitor.TravelWatch.Response.REPLAN, watch.observe(true, 1, -24, 0));
        for (int tick = 61; tick <= 119; tick++) assertEquals(none, watch.observe(true, 1, -24, 0));
        assertEquals(ProgressMonitor.TravelWatch.Response.ABANDON, watch.observe(true, 1, -24, 0));
        for (int tick = 0; tick < 220; tick++) {
            assertEquals(none, watch.observe(false, 1, -24, 0));
            assertEquals(none, watch.observe(true, 1, -24, 0));
        }
        for (int tick = 0; tick < 200; tick++) assertEquals(none, watch.observe(true, 1, -24 - tick / 40, 0));
    }

    @Test void aDeliberateReturnOverTheSameTreadsIsRealTravel() {
        var watch = new ProgressMonitor.TravelWatch();
        for (int tick = 0; tick < 276; tick++) {
            double x = tick < 138 ? tick / 6 : (275 - tick) / 6;
            assertEquals(ProgressMonitor.TravelWatch.Response.NONE,
                watch.observe(true, x, 70, 0, true), "t=" + tick);
        }
    }

    @Test void neverCancelTheLaunchAtTheExactReplanTick() {
        var watch = new ProgressMonitor.TravelWatch();
        for (int tick = 1; tick <= 59; tick++) watch.observe(true, 0, 0, 0);
        for (int tick = 60; tick <= 70; tick++)
            assertEquals(ProgressMonitor.TravelWatch.Response.NONE, watch.observe(true, 0, 1, 0, false));
        assertEquals(ProgressMonitor.TravelWatch.Response.REPLAN, watch.observe(true, 0, 0, 0, true));
        for (int tick = 61; tick <= 119; tick++) watch.observe(true, 0, 0, 0);
        assertEquals(ProgressMonitor.TravelWatch.Response.NONE, watch.observe(true, 0, -.2, 0, false));
        assertEquals(ProgressMonitor.TravelWatch.Response.NONE, watch.observe(true, 0, -1, 0, true));
    }

    @Test
    void lavaEscapeSelectsAdjacentSolidRimInsteadOfPouringIntoLava() {
        net.minecraft.util.math.BlockPos feet = new net.minecraft.util.math.BlockPos(10, -30, 10);
        net.minecraft.util.math.BlockPos rim = feet.north();
        net.minecraft.util.math.BlockPos chosen = SurvivalReflexes.findLavaEscapeWaterSupport(
            feet,
            p -> p.equals(rim),
            p -> p.equals(feet) || p.equals(feet.down())
        );
        assertEquals(rim, chosen, "Must aim at adjacent solid rim block when standing inside lava");
    }

    private static ProgressMonitor blockedAcrossOrders() {
        var monitor = new ProgressMonitor();
        var watch = new ProgressMonitor.TravelWatch();
        int tick = 0;
        for (var kind : new TaskRunner.TaskKind[]{TaskRunner.TaskKind.NAVIGATE,
                TaskRunner.TaskKind.GATHER_WOOD, TaskRunner.TaskKind.MINE_STONE}) {
            var order = task(kind, kind.name());
            assertFalse(monitor.needsEscape());
            for (int i = 0; i < 120; i++) {
                tick++;
                if (tick % 20 == 0) sample(monitor, tick, BlockPos.ORIGIN, 10, false);
                monitor.observeWork(order, false, 0, -1, tick);
                monitor.observeApproach(BlockPos.ORIGIN, true, tick);
                if (watch.observe(true, 0, 0, 0) == ProgressMonitor.TravelWatch.Response.ABANDON)
                    monitor.recordFailedApproach(BlockPos.ORIGIN, kind, tick);
            }
        }
        assertTrue(monitor.needsEscape());
        assertEquals(3, monitor.toAlertJson().getAsJsonObject("recovery").get("failedApproaches").getAsInt());
        return monitor;
    }

    @Test void newOrdersCannotEraseFailedTravelAndAnUnsuccessfulEscapeEscalatesExactlyOnce() {
        var monitor = blockedAcrossOrders();
        int first = monitor.alertSequence();
        var retry = task(TaskRunner.TaskKind.EXPLORE, "new direction");
        monitor.observeWork(retry, false, 0, -1, 361);
        assertTrue(monitor.localEscapeDue(retry));
        monitor.recordLocalEscapeHandled(BlockPos.ORIGIN, "new approach", 361);
        assertFalse(monitor.localEscapeDue(retry));
        for (int tick = 362; tick < 1362; tick++) {
            monitor.observeWork(task(TaskRunner.TaskKind.SMELT, "iron"), true, 0, -1, tick);
            monitor.observeApproach(BlockPos.ORIGIN, false, tick);
            if (tick % 20 == 0) sample(monitor, tick, BlockPos.ORIGIN, 10, false);
            assertFalse(monitor.needsEscape(), "a live furnace or safety response owns the body");
            assertEquals(first, monitor.alertSequence());
        }
        sample(monitor, 1380, BlockPos.ORIGIN, 10, false);
        sample(monitor, 1400, BlockPos.ORIGIN, 10, false);
        assertTrue(monitor.latest().active());
        assertFalse(monitor.needsEscape(), "do not replay a dispatched repair");
        for (int i = 1; i <= 350; i++) {
            int tick = 1400 + i;
            var order = task(i % 2 == 0 ? TaskRunner.TaskKind.GATHER_FOOD : TaskRunner.TaskKind.NAVIGATE, "attempt-" + i);
            monitor.observeWork(order, false, 0, -1, tick);
            monitor.observeApproach(BlockPos.ORIGIN, true, tick);
            if (tick % 20 == 0) sample(monitor, tick, BlockPos.ORIGIN, 10, false);
            assertEquals(first + (i >= 120 ? 1 : 0), monitor.alertSequence());
            assertFalse(monitor.localEscapeDue(order));
        }
        assertEquals("escape_failed", monitor.latest().diagnosis());
        assertTrue(monitor.toAlertJson().getAsJsonObject("recovery").has("nextAction"));
    }

    @Test void leavingBrieflyOrPickingSomethingUpInTheTrapDoesNotProveRecovery() {
        var monitor = blockedAcrossOrders();
        sample(monitor, 380, BlockPos.ORIGIN, 11, false);
        sample(monitor, 400, BlockPos.ORIGIN.west(8), 11, false);
        assertFalse(monitor.needsEscape(), "do not redirect work outside the obstruction");
        sample(monitor, 420, BlockPos.ORIGIN, 11, false);
        assertTrue(monitor.needsEscape());
        sample(monitor, 440, BlockPos.ORIGIN.down(5), 11, false);
        sample(monitor, 460, BlockPos.ORIGIN.down(5).east(), 12, false);
        sample(monitor, 480, BlockPos.ORIGIN, 12, false);
        assertFalse(monitor.needsEscape(), "walking back through a known location is normal");
        int seq = monitor.alertSequence();
        monitor.recordFailedApproach(BlockPos.ORIGIN, TaskRunner.TaskKind.GATHER_WOOD, 600);
        assertFalse(monitor.needsEscape(), "a relapse needs a different method");
        assertTrue(monitor.latest().active());
        assertEquals("returned_to_blocked_approach", monitor.latest().diagnosis());
        assertEquals(seq + 1, monitor.alertSequence());
        monitor.resetForLife();
        monitor.recordFailedApproach(BlockPos.ORIGIN, TaskRunner.TaskKind.NAVIGATE, 720);
        assertFalse(monitor.needsEscape());
    }

    @Test void anUnfundedExitNamesTheMissingConditionAndCannotCycleOnOneChangeOfHeading() {
        var monitor = blockedAcrossOrders();
        monitor.recordLocalEscapeHandled(BlockPos.ORIGIN, "inspection", 370);
        monitor.observeWork(null, true, 0, -1, 380);
        monitor.escapeRefused("missing_landing");
        int first = monitor.alertSequence();
        for (int i = 1; i <= 6; i++) {
            monitor.escapeRefused("missing_landing");
            sample(monitor, 380 + i * 20, BlockPos.ORIGIN, 10, false);
        }
        assertEquals("missing_landing", monitor.toAlertJson().getAsJsonObject("recovery").get("obstacle").getAsString());
        assertEquals(first, monitor.alertSequence());
        assertFalse(monitor.latest().localEscapeDue());
    }

    @Test void distantFailuresAndProductiveStopsCannotCombineIntoAnEscapeOrder() {
        var monitor = new ProgressMonitor();
        var kind = TaskRunner.TaskKind.EXPLORE;
        sample(monitor, 0, BlockPos.ORIGIN, 10, false);
        monitor.recordFailedApproach(BlockPos.ORIGIN, kind, 120);
        monitor.recordFailedApproach(BlockPos.ORIGIN, kind, 240);
        sample(monitor, 260, BlockPos.ORIGIN, 11, false);
        monitor.recordFailedApproach(BlockPos.ORIGIN, kind, 400);
        monitor.recordFailedApproach(BlockPos.ORIGIN.west(9), kind, 560);
        monitor.recordFailedApproach(BlockPos.ORIGIN.west(9), kind, 2000);
        monitor.recordFailedApproach(BlockPos.ORIGIN.west(9), kind, 2000);
        assertFalse(monitor.needsEscape());
        var watch = new ProgressMonitor.TravelWatch();
        for (int i = 0; i < 119; i++) watch.observe(true, 0, 0, 0);
        watch.reset();
        assertEquals(ProgressMonitor.TravelWatch.Response.NONE, watch.observe(true, 0, 0, 0));
    }

    @Test void interruptedTravelNeedsAPriorFailureAndTheSameStationaryFooting() {
        var monitor = new ProgressMonitor();
        for (int tick = 0; tick < 600; tick++) monitor.observeApproach(BlockPos.ORIGIN, tick % 5 != 0, tick);
        assertFalse(monitor.needsEscape());
        monitor.recordFailedApproach(BlockPos.ORIGIN, TaskRunner.TaskKind.NAVIGATE, 600);
        for (int tick = 601; tick <= 900; tick++) {
            // Moving between stands on a small shelf is not stationary.
            monitor.observeApproach(BlockPos.ORIGIN.west(tick % 3), true, tick);
        }
        assertFalse(monitor.needsEscape());
        for (int tick = 901; tick <= 1200; tick++) {
            var next = task(TaskRunner.TaskKind.EXPLORE, "probe" + tick);
            monitor.observeWork(next, false, 0, -1, tick);
            monitor.observeApproach(BlockPos.ORIGIN.west(), tick % 5 != 0, tick);
        }
        assertTrue(monitor.needsEscape());
        monitor.recordLocalEscapeHandled(BlockPos.ORIGIN.west(), "new approach", 1200);
        int seq = monitor.alertSequence();
        for (int tick = 1201; tick <= 1500; tick++) {
            monitor.observeApproach(BlockPos.ORIGIN.east(tick % 3), true, tick);
        }
        assertEquals(seq, monitor.alertSequence());
        assertEquals("recovering", monitor.toAlertJson().getAsJsonObject("recovery").get("phase").getAsString());
        sample(monitor, 1520, BlockPos.ORIGIN.east(8), 11, false);
        assertEquals("verifying_exit", monitor.toAlertJson().getAsJsonObject("recovery").get("phase").getAsString());
        sample(monitor, 1540, BlockPos.ORIGIN.east(9), 11, false);
        assertEquals("recovered", monitor.toAlertJson().getAsJsonObject("recovery").get("phase").getAsString());
        sample(monitor, 2800, BlockPos.ORIGIN, 11, false);
        assertFalse(monitor.toAlertJson().has("recovery"));
    }

    @Test void replacementsAndTwoTreadPacingCannotStarveTheFirstIntervention() {
        for (int span : new int[]{1, 2, 3}) {
            var monitor = new ProgressMonitor();
            var watch = new ProgressMonitor.TravelWatch();
            for (int tick = 1; tick <= 420; tick++) {
                BlockPos feet = BlockPos.ORIGIN.east((tick / 12) % span);
                boolean moving = tick % 100 != 0;
                var kind = tick / 100 % 2 == 0 ? TaskRunner.TaskKind.NAVIGATE : TaskRunner.TaskKind.GATHER_WOOD;
                monitor.observeWork(moving ? task(kind, "order" + tick / 100) : null, false, 0, -1, tick);
                monitor.observeApproach(feet, moving, tick);
                assertNotEquals(ProgressMonitor.TravelWatch.Response.ABANDON, watch.observe(moving, feet.getX(), 0, 0));
                if (tick % 20 == 0) sample(monitor, tick, feet, 1, false);
            }
            assertEquals(span < 3, monitor.needsEscape());
            if (span < 3) {
                monitor.recordLocalEscapeHandled(BlockPos.ORIGIN, "inspect", 421);
                monitor.escapeRefused("no_safe_landing");
                assertTrue(monitor.latest().active());
                assertFalse(monitor.needsEscape());
            }
        }
    }
}
