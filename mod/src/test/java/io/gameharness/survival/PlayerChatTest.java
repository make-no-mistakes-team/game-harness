package io.gameharness.survival;

import java.util.EnumMap;
import java.util.function.ToIntFunction;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PlayerChatTest {
    @Test
    void aBetterPickDoesNotFinishAnExactLowerTierGoal() {
        assertEquals(0, TaskRunner.requiredPickTier("wooden_pickaxe", 4));
        assertEquals(1, TaskRunner.requiredPickTier("stone_pickaxe", 3));
        assertEquals(2, TaskRunner.requiredPickTier("iron_pickaxe", 4));
        assertEquals(4, TaskRunner.requiredPickTier("diamond", 4));
    }

    private static PlayerTasks.Request order(PlayerTasks.Job job, int n, boolean stop) {
        return new PlayerTasks.Request(job, n, stop ? PlayerTasks.After.STOP : PlayerTasks.After.RESUME, java.util.UUID.randomUUID(), null, "");
    }

    @Test
    void restatingTheBaseGoalUsesThePlannerButPreservesTheRequestStack() {
        var tasks = new PlayerTasks();
        ToIntFunction<PlayerTasks.Job> empty = job -> 0;
        var speaker = java.util.UUID.randomUUID();
        var follow = new ChatPlan(speaker, java.util.List.of(new ChatStep("follow", "speaker", 1, null)));
        tasks.add(new PlayerTasks.Request(null, 1, PlayerTasks.After.RESUME, speaker, follow, ""), empty);
        var following = tasks.active();
        assertSame(following, tasks.overrideFor("nether_portal"));

        var portal = new PlayerTasks.Request(PlayerTasks.Job.NETHER_PORTAL, 1, PlayerTasks.After.RESUME,
                speaker, null, "Done!");
        tasks.add(portal, empty);
        assertNull(tasks.overrideFor("nether_portal"));
        assertSame(tasks.active(), tasks.overrideFor("diamond"));
        assertSame(portal, tasks.active().request);
        assertEquals(2, tasks.revision());
        assertNull(tasks.complete(empty, true));
        assertSame(portal, tasks.complete(job -> 1, true));
        assertSame(following, tasks.overrideFor("nether_portal"));
        assertEquals(3, tasks.revision());
    }

    @Test
    void restatingAMilestoneHonorsCancellationAndStopAfterSuccess() {
        var tasks = new PlayerTasks();
        ToIntFunction<PlayerTasks.Job> empty = job -> 0;
        var logs = order(PlayerTasks.Job.LOGS, 2, false);
        var stop = order(PlayerTasks.Job.IRON_PICKAXE, 1, true);
        tasks.add(logs, empty);
        tasks.add(stop, empty);
        assertNull(tasks.overrideFor("iron_pickaxe"));
        tasks.cancel(empty);
        assertSame(logs, tasks.overrideFor("iron_pickaxe").request);
        tasks.add(stop, empty);
        assertTrue(tasks.complete(job -> 1, true).stopAfter());
        assertNull(tasks.active());
    }

    @Test
    void aJobKeepsOnlyItsOwnPickupsWhenInterruptedAndResumed() {
        var tasks = new PlayerTasks();
        var counts = new EnumMap<PlayerTasks.Job, Integer>(PlayerTasks.Job.class);
        ToIntFunction<PlayerTasks.Job> inventory = j -> counts.getOrDefault(j, 0);
        var logs = PlayerTasks.Job.LOGS;
        counts.put(logs, 7);
        var outer = order(logs, 4, false);
        var inner = order(logs, 1, false);
        assertTrue(tasks.add(outer, inventory));
        assertNull(tasks.complete(inventory, true));
        tasks.mined(logs);
        tasks.mined(logs);
        counts.put(logs, 9);
        assertTrue(tasks.add(inner, inventory));
        counts.put(logs, 10);
        assertNull(tasks.complete(inventory, true)); // A gifted log is not a chopped tree.
        tasks.mined(logs);
        assertEquals(inner, tasks.complete(inventory, true));
        assertEquals(outer, tasks.active().request);
        assertEquals(12, tasks.active().inventoryTarget());
        assertNull(tasks.complete(inventory, true));
        tasks.mined(logs);
        counts.put(logs, 11);
        assertNull(tasks.complete(inventory, true));
        tasks.mined(logs);
        counts.put(logs, 12);
        assertNull(tasks.complete(inventory, false));
        assertEquals(outer, tasks.complete(inventory, true));
        assertNull(tasks.active());
        assertEquals(4, tasks.revision());
    }

    @Test
    void cancelReturnsToSuspendedWorkAndFinishAndStopDiscardsIt() {
        var tasks = new PlayerTasks();
        ToIntFunction<PlayerTasks.Job> empty = j -> 0;
        var outer = order(PlayerTasks.Job.DIAMOND, 1, false);
        var stop = order(PlayerTasks.Job.STONE, 2, true);
        tasks.add(outer, empty);
        tasks.add(stop, empty);
        tasks.cancel(empty);
        assertEquals(outer, tasks.active().request);
        tasks.add(stop, empty);
        tasks.mined(PlayerTasks.Job.STONE);
        tasks.mined(PlayerTasks.Job.STONE);
        assertEquals(stop, tasks.complete(j -> j == PlayerTasks.Job.STONE ? 2 : 0, true));
        assertNull(tasks.active());
    }

    @Test
    void aDeliveryStillMakingProgressAtTheOldDeadlineCanFinish() {
        var progress = new PlayerTasks.CollectionProgress();
        var logs = new TaskRunner.Task("gather", TaskRunner.TaskKind.GATHER_WOOD, "logs", 13, null, true, "player");
        int timeout = TaskRunner.maxTaskTicks(logs.kind(), false);
        assertEquals(0, progress.lastGain(logs, 0, 0));
        assertEquals(timeout - 12, progress.lastGain(logs, 12, timeout - 12));
        assertTrue(timeout + 1 <= timeout + progress.lastGain(logs, 12, timeout + 1));
        progress.lastGain(logs, 7, timeout + 15);
        assertEquals(timeout - 12, progress.lastGain(logs, 12, timeout + 50));
        assertTrue(2 * timeout > timeout + progress.lastGain(logs, 12, 2 * timeout));
        var next = new TaskRunner.Task("another", logs.kind(), "logs", 13, null, true, "player");
        assertEquals(0, progress.lastGain(next, 12, 0));
    }

    @Test
    void addressingNeedsTheWholeProfileNameInABusyWorld() {
        assertEquals("привет", WorldChat.addressed("привет", "HarnessAgent", 2));
        assertEquals("привет", WorldChat.addressed("@harnessagent, привет", "HarnessAgent", 3));
        assertEquals("", WorldChat.addressed("hello everyone", "HarnessAgent", 3));
        assertEquals("", WorldChat.addressed("HarnessAgent2, chop logs", "HarnessAgent", 3));
        assertEquals("", WorldChat.addressed("@someone hi", "HarnessAgent", 2));
        assertEquals("", WorldChat.addressed("@HarnessAgent, /stop", "HarnessAgent", 3));
        assertEquals("", WorldChat.addressed("↪ Hi! What can I help with?", "HarnessAgent", 2));
    }
}
