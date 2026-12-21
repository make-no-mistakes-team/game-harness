package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SearchPassageTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final ProgressMonitor monitor = new ProgressMonitor();
    private static final BlockPos END = new BlockPos(-37, 19, -9);

    private static TaskRunner.Task task(int id, TaskRunner.TaskKind kind) {
        return new TaskRunner.Task("search-" + id, kind, "coal", 4, null, true, "model");
    }

    private static int east(int tick) {
        int phase = tick % 432;
        return Math.min(phase, 432 - phase) / 5;
    }

    // Sample before foreground execution, as in AgentClient.tick. The same
    // order can own many cuts, GUI transactions and movement ticks.
    private void run(int tick, BlockPos feet, TaskRunner.Task work, int inventory,
                     boolean occupied, boolean cut, boolean travelling) {
        if (tick % 20 == 0) monitor.observeSample(new ProgressMonitor.Sample(tick, feet, inventory,
            work == null ? "idle" : work.kind().name().toLowerCase(), "", false), true, 0, false, null, null);
        monitor.observeWork(work, occupied, cut ? 1 : 0, cut ? tick : -1, tick);
        monitor.observeApproach(feet, travelling, tick);
    }

    @Test void galleryReversalsSurviveNewOrdersSmallCutsAndPickingUpTheSameRubble() {
        int first = -1;
        var order = task(0, MINE_ORE);
        for (int tick = 0; tick <= 1500; tick++) {
            if (tick % 137 == 0) order = task(tick, tick % 2 == 0 ? MINE_ORE : EXPLORE_CAVE);
            boolean busy = tick % 213 >= 200;
            boolean cut = tick % 216 == 2 || tick % 216 == 15;
            var work = busy && tick % 2 == 0 ? task(tick, CLEAR_INVENTORY) : order;
            run(tick, END.east(east(tick)).south(tick / 27 % 2), work,
                (tick / 31) % 4, busy, cut, !busy && !cut);
            if (monitor.latest().active() && first < 0) first = tick;
            assertFalse(monitor.needsEscape());
            assertFalse(monitor.localEscapeDue(work));
        }
        assertTrue(first > 432 && first <= 900, "first alert at " + first);
        assertEquals(1, monitor.alertSequence());
        var alert = monitor.toAlertJson();
        assertTrue(alert.get("active").getAsBoolean());
        assertTrue(alert.get("loopDetected").getAsBoolean());
        assertEquals("repeated_search_passage", alert.get("diagnosis").getAsString());
        assertTrue(alert.get("bboxSpan").getAsInt() >= 38);
        assertTrue(alert.getAsJsonObject("passage").has("nextAction"));
        assertTrue(alert.getAsJsonArray("recentTrail").size() >= 5);
    }

    @Test void detectAfterARealDescentAndKeepOneSequenceAcrossBriefInterruptions() {
        var order = task(1, MINE_ORE);
        for (int tick = 0; tick < 800; tick++) {
            run(tick, END.up((800 - tick) / 40), order, tick / 61, false, tick % 23 == 0, tick % 23 != 0);
            assertFalse(monitor.latest().active());
        }
        int first = -1;
        for (int tick = 800; tick < 2900; tick++) {
            int age = tick - 800;
            var feet = END.east(east(age)).south(east(age) / 2);
            boolean busy = age > 870 && age % 180 < 14;
            var current = busy ? null : order;
            run(tick, feet, current, 1, busy, false, !busy);
            if (monitor.latest().active() && first < 0) first = age;
            if (busy) assertFalse(monitor.latest().active());
            assertFalse(monitor.localEscapeDue(order));
        }
        assertTrue(first >= 600 && first <= 900, "first alert " + first);
        assertEquals(1, monitor.alertSequence());
        assertTrue(monitor.latest().active());
        monitor.resetForLife();
        assertFalse(monitor.latest().active());
        assertFalse(monitor.toAlertJson().has("passage"));
    }

    @Test void leaveThePassageThenRecognizeADifferentOne() {
        var order = task(1, DIG_DOWN);
        for (int tick = 0; tick <= 900; tick++)
            run(tick, END.east(east(tick)), order, 2, false, false, true);
        assertTrue(monitor.latest().active());
        for (int tick = 901; tick <= 1000; tick++)
            run(tick, END.east(east(900)).south((tick - 900) / 5), order, 2, false, false, true);
        assertFalse(monitor.latest().active());
        for (int tick = 1001; tick <= 1900; tick++)
            run(tick, END.east(east(900)).south(20 + east(tick - 1000)), order, 2, false, false, true);
        assertTrue(monitor.latest().active());
        assertEquals(2, monitor.alertSequence());
    }

    @Test void aSingleRoundTripAndAnOnwardDepartureAreNotALoop() {
        var order = task(1, EXPLORE_CAVE);
        for (int tick = 0; tick <= 1100; tick++) {
            int x = tick <= 432 ? east(tick) : (tick - 432) / 5;
            run(tick, END.east(x), order, 0, false, false, true);
            assertFalse(monitor.latest().active(), "tick " + tick);
        }
        assertEquals(0, monitor.alertSequence());
    }

    @Test void parallelGalleriesChangingDepthAndExcavatingArentTheSamePassage() {
        for (int caseNo = 0; caseNo < 3; caseNo++) {
            monitor.resetForLife();
            var order = task(caseNo, MINE_ORE);
            for (int tick = 0; tick <= 1500; tick++) {
                var feet = END.east(east(tick));
                if (caseNo == 0) feet = feet.south(tick / 216 * 4);
                if (caseNo == 1) feet = feet.down(tick / 175);
                boolean cut = caseNo == 2 && tick % 41 == 0;
                run(tick, feet, order, 5, false, cut, !cut);
                assertFalse(monitor.latest().active(), "case " + caseNo + " tick " + tick);
            }
        }
        assertEquals(0, monitor.alertSequence());
    }

    @Test void excludedWorkReflexesAndNoiseCannotManufactureGalleryTravel() {
        for (var kind : List.of(CAST_PORTAL, SMELT, ENGAGE, FILL_WATER, NAVIGATE, MINE_ORE)) {
            monitor.resetForLife();
            var order = task(0, kind);
            for (int tick = 0; tick <= 1300; tick++) {
                boolean busy = kind == ENGAGE || kind == SMELT || kind == MINE_ORE;
                run(tick, END.east(east(tick)), order, 1, busy, false, !busy);
                assertFalse(monitor.latest().active(), kind.name());
            }
        }
        var order = task(2, MINE_ORE);
        for (int tick = 0; tick <= 1300; tick++) {
            var noisy = END.east((tick / 20) % 2 * 40);
            run(tick, noisy, order, tick % 3, false, false, true);
            assertFalse(monitor.latest().active());
        }
        assertEquals(0, monitor.alertSequence());
    }

    @Test void aRequestedGainOrSuccessReceiptResetsTheSignalButReacquiringOldStockDoesNot() {
        for (boolean delivered : List.of(true, false)) {
            var passage = new SearchPassage();
            var order = task(1, MINE_ORE);
            for (int tick = 0; tick <= 1200; tick++) {
                passage.work(order, false, false, tick);
                passage.travel(true, tick);
                if (tick % 20 == 0) {
                    int count = 4 + tick / 300;
                    if (delivered) passage.outcomes(item -> {
                        assertSame(Items.COAL, item);
                        return count;
                    }, List.of());
                    else passage.outcomes(item -> 4, List.of(new TaskRunner.TaskReceipt("done", "mine_ore", "coal",
                        "completed", "carrying requested stock", tick / 300 * 300)));
                    passage.sample(END.east(east(tick)), tick, true, false);
                    assertFalse(passage.active());
                }
            }
        }
        var passage = new SearchPassage();
        var order = task(4, MINE_ORE);
        for (int tick = 0; tick <= 900; tick++) {
            passage.work(order, false, false, tick);
            passage.travel(true, tick);
            if (tick % 20 == 0) {
                int count = 4 - tick / 120 % 2;
                passage.outcomes(item -> count, List.of());
                passage.sample(END.east(east(tick)), tick, true, false);
            }
        }
        assertTrue(passage.active());
        passage.outcomes(item -> 5, List.of());
        assertFalse(passage.active());
    }

    @Test void travelEligibilityCannotBeInferredFromAnOrderOrFromRepeatedPositionsAlone() {
        var order = task(1, MINE_ORE);
        for (int tick = 0; tick <= 1500; tick++) {
            boolean committed = tick % 300 >= 160;
            run(tick, END.east(east(tick)), order, 0, false, false, !committed);
            assertFalse(monitor.latest().active());
        }
        assertEquals(0, monitor.alertSequence());
    }

    @Test void aGenuineWaitAndAFrameChangeInvalidateTheOldRoute() {
        var order = task(1, EXPLORE_CAVE);
        for (int tick = 0; tick <= 1500; tick++) {
            if (tick % 20 == 0) monitor.observeSample(new ProgressMonitor.Sample(tick,
                END.east(east(tick)), 2, "explore_cave", "", tick == 500), true, tick >= 1000 ? 1 : 0,
                false, null, null);
            monitor.observeWork(order, false, 0, -1, tick);
            monitor.observeApproach(END.east(east(tick)), true, tick);
            assertFalse(monitor.latest().active());
        }
        assertEquals(0, monitor.alertSequence());
    }

    @Test void aNewLayerOrRenewedExcavationReleasesTheAdvisoryAndAnEmergencyTakesPriority() {
        var order = new TaskRunner.Task("gain", GATHER_BLOCK, "minecraft:diamond_ore", 3, null, true, "model");
        for (boolean excavate : List.of(true, false)) {
            monitor.resetForLife();
            for (int tick = 0; tick <= 880; tick++)
                run(tick, END.east(east(tick)), order, tick / 33, false, false, true);
            assertEquals("repeated_search_passage", monitor.latest().diagnosis());
            monitor.observeBreath(END, true, 160, 880);
            monitor.observeBreath(END, true, 120, 920);
            assertEquals("trapped_underwater", monitor.latest().diagnosis());
            assertFalse(monitor.toAlertJson().has("passage"));
            assertFalse(monitor.localEscapeDue(order));
            monitor.observeBreath(END, false, 280, 921);
            for (int tick = 922; tick <= 1010; tick++) {
                int below = excavate ? 0 : (tick - 922) / 30;
                run(tick, END.east(east(tick)).down(below), order, tick / 33,
                    false, excavate && tick % 20 == 0, true);
            }
            assertFalse(monitor.latest().active());
        }
    }

    @Test void aChangingOrderKeepsResourceCountsSeparate() {
        var passage = new SearchPassage();
        for (int tick = 0; tick <= 900; tick++) {
            boolean diamond = tick / 90 % 2 == 0;
            var order = diamond
                ? new TaskRunner.Task("d", GATHER_BLOCK, "minecraft:diamond_ore", 2, null, true, "model")
                : task(1, MINE_ORE);
            passage.work(order, false, false, tick);
            passage.travel(true, tick);
            if (tick % 20 == 0) {
                passage.outcomes(item -> {
                    assertSame(diamond ? Items.DIAMOND : Items.COAL, item);
                    return diamond ? 1 : 3;
                }, List.of());
                passage.sample(END.east(east(tick)), tick, true, false);
            }
        }
        assertTrue(passage.active());
    }
}
