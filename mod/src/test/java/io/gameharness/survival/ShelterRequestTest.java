package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class ShelterRequestTest {
    private static final BlockPos FEET = new BlockPos(-4, 67, 3);
    private final GuiHands gui = new GuiHands(null);
    private final SurvivalReflexes reflexes = new SurvivalReflexes(null, null, null, gui, null);
    private final ShelterRequest request = reflexes.shelterRequest;
    private final TaskRunner runner = new TaskRunner(null, null, null, new Pathfinder(),
        new RouteExecutor(null, null, null), gui, reflexes, null, null, null, "custom");

    private static TaskRunner.Task shelter(String id) {
        return new TaskRunner.Task(id, BUILD_SHELTER, "emergency", 8, null, true, "model");
    }

    private void start(TaskRunner.Task order) {
        assertTrue(request.follow(order));
        assertEquals(160, request.admit(true, true, () -> true));
        assertFalse(request.follow(order), "normal reflex ticks keep the same physical owner");
        assertEquals(0, request.admit(true, true, () -> fail("already building")));
    }

    private void seal() {
        request.placed(FEET.north().up());
        request.sealed(FEET);
    }

    @Test void previousShelterCannotCreditAnAirborneRequestAndLandingMustStillBeSafe() {
        var old = shelter("old");
        start(old);
        seal();
        request.exited(FEET.south(2), true);
        assertEquals("completed", request.result(old).outcome());
        var next = shelter("next");
        request.follow(next);
        for (int tick = 0; tick < 8; tick++) {
            assertEquals(0, request.admit(false, true, () -> fail("airborne")));
            assertNull(request.result(next));
        }
        assertEquals(0, request.admit(true, false, () -> fail("guard still required")));
        assertTrue(request.waiting());
        assertEquals(160, request.admit(true, true, () -> true));
        assertNull(request.result(next));
        request.sealed(FEET);
        request.exited(FEET.south(2), true);
        assertEquals("partial", request.result(next).outcome(), "no new wall or cap for this request");
    }

    @Test void anUnrelatedTacticalShelterOrFailedAdmissionCannotPayForThisRequest() {
        var order = shelter("new");
        request.follow(order);
        seal();
        request.exited(FEET.south(2), true);
        assertNull(request.result(order));
        assertEquals(0, request.admit(true, true, () -> false));
        seal();
        request.exited(FEET.south(2), true);
        assertEquals("refused", request.result(order).outcome());
    }

    @Test void aBreachOrTimeoutEndsTheAttemptEvenAfterAConfirmedSeal() {
        var order = shelter("interrupted");
        start(order);
        seal();
        request.interrupted();
        request.exited(FEET.south(2), true);
        assertEquals("partial", request.result(order).outcome());
        assertTrue(request.result(order).detail().contains("exit unconfirmed"));
        var next = shelter("changed");
        start(next);
        request.placed(FEET.east(4));
        request.sealed(FEET);
        request.exited(FEET.east(2), true);
        assertEquals("partial", request.result(next).outcome(), "a cover block away from the seal is unrelated");
    }

    @Test void aNewSealNeedsAnActualGroundedDeparture() {
        for (boolean airborne : List.of(true, false)) {
            var order = shelter("test");
            start(order);
            seal();
            request.exited(airborne ? FEET.up(3) : FEET, !airborne);
            assertEquals("partial", request.result(order).outcome());
        }
        var burrow = shelter("burrow");
        start(burrow);
        request.placed(FEET.up(2));
        request.sealed(FEET);
        request.exited(FEET.up(3), true);
        assertEquals("completed", request.result(burrow).outcome());
    }

    @Test void safetyCanFinishTheQueueHeadBeforeTheForegroundRunsAndSettlesItOnlyOnce() {
        var first = shelter("one");
        var second = shelter("two");
        assertTrue(runner.applyModelPlan(List.of(first, second), false, true, null, 0, 10, Set.of()).accepted());
        assertEquals(List.of(first, second), runner.queuedTasks());
        assertNull(runner.activeTask());
        start(runner.combatOrder());
        seal();
        assertFalse(runner.settleShelter(20), "a seal alone is not an exit");
        request.exited(FEET.south(2), true);
        assertTrue(runner.settleShelter(21));
        assertEquals("one", runner.recentReceipts().getFirst().id());
        assertEquals("completed", runner.recentReceipts().getFirst().outcome());
        assertSame(second, runner.combatOrder());
        assertFalse(runner.settleShelter(22));
        assertEquals(1, runner.recentReceipts().size());
        start(second);
        request.interrupted();
        assertTrue(runner.settleShelter(23));
        assertEquals("partial", runner.recentReceipts().getLast().outcome());
    }

    @Test void theQueueCanWaitThroughAJumpAndExitOnlyOnItsOwnAdmission() {
        var order = shelter("retreat");
        assertTrue(runner.applyModelPlan(List.of(order), false, true, null, 0, 10, Set.of()).accepted());
        for (int tick = 11; tick <= 25; tick++) {
            var next = runner.beforeReflexes(tick);
            assertSame(order, next);
            request.follow(next);
            int hold = request.admit(tick >= 18, tick >= 25, () -> true);
            assertEquals(tick == 25 ? 160 : 0, hold);
            assertFalse(runner.settleShelter(tick));
            assertTrue(runner.recentReceipts().isEmpty());
        }
        seal();
        request.exited(FEET.east(2), true);
        assertTrue(runner.settleShelter(26));
        assertEquals(26, runner.recentReceipts().getFirst().tick());
    }

    @Test void evenIdenticalParametersCannotTransferAnOldSealToANewPhysicalJob() {
        var old = shelter("old");
        start(old);
        seal();
        var replacement = shelter("replacement");
        assertTrue(request.follow(replacement));
        request.exited(FEET.west(2), true);
        assertNull(request.result(old));
        assertNull(request.result(replacement));
        assertTrue(request.waiting());
    }

    @Test void replacementDeathAndResetRevokeTheExactOrder() {
        var first = shelter("old");
        assertTrue(runner.applyModelPlan(List.of(first), false, true, null, 0, 10, Set.of()).accepted());
        start(runner.combatOrder());
        seal();
        var next = new TaskRunner.Task("scout", EXPLORE, "surface", 0, null, true, "model");
        assertTrue(runner.applyModelPlan(List.of(next), true, true, null, 10, 20, Set.of("old")).accepted());
        request.follow(runner.combatOrder());
        request.exited(FEET.up(3), true);
        assertFalse(runner.settleShelter(21));
        assertEquals("replaced", runner.recentReceipts().getFirst().outcome());
        assertNull(request.result(first));
        start(first);
        seal();
        reflexes.cancelShelterRequest();
        request.exited(FEET.up(3), true);
        assertNull(request.result(first));
        start(first);
        seal();
        runner.resetForLife();
        assertNull(request.result(first));
        start(first);
        seal();
        reflexes.resetForLife();
        assertNull(request.result(first));
    }
}
