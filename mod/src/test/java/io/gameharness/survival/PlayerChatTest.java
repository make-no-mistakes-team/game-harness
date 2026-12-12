package io.gameharness.survival;

import java.util.EnumMap;
import java.util.function.ToIntFunction;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PlayerChatTest {
    @Test
    void cancellationIsAdmittedWhenConversationIsFullAndAReplyIsPending() {
        var queue = new java.util.ArrayDeque<WorldChat.Message>();
        var speaker = java.util.UUID.randomUUID();
        var question = new WorldChat.Message(1, speaker, "Why do we need tools?", false, 0, 1, "minecraft:overworld");
        assertTrue(WorldChat.enqueue(queue, question, null));
        for (int id = 2; id <= 8; id++) {
            assertTrue(WorldChat.enqueue(queue, new WorldChat.Message(id, speaker, "And then?", false,
                0, 1, "minecraft:overworld"), question));
        }
        assertFalse(WorldChat.enqueue(queue, new WorldChat.Message(9, speaker, "One more question?", false,
            0, 1, "minecraft:overworld"), question));
        var cancel = new WorldChat.Message(10, speaker, "cancel request", false, 0, 1, "minecraft:overworld");
        assertTrue(WorldChat.enqueue(queue, cancel, question));
        assertEquals(8, queue.size());
        assertTrue(queue.contains(question));
        assertSame(cancel, WorldChat.nextMessage(queue));

        var tasks = new PlayerTasks();
        tasks.add(order(PlayerTasks.Job.LOGS, 1, true), job -> 0);
        assertEquals(ChatIntent.Action.CANCEL, ChatIntent.parse(WorldChat.nextMessage(queue).text()).action());
        tasks.cancel(job -> 1);
        assertNull(tasks.complete(job -> 1, true));
        assertNull(tasks.active());
    }

    @Test
    void cancellationKeepsAdmissionWhenAllPendingEntriesAreLocalCommands() {
        var queue = new java.util.ArrayDeque<WorldChat.Message>();
        var speaker = java.util.UUID.randomUUID();
        for (int id = 0; id < 8; id++) {
            assertTrue(WorldChat.enqueue(queue, new WorldChat.Message(id, speaker, "chop 1 log", false,
                0, 1, "minecraft:overworld"), null));
        }
        var cancel = new WorldChat.Message(9, speaker, "отмени просьбу", true, 0, 1, "minecraft:overworld");
        assertTrue(WorldChat.enqueue(queue, cancel, null));
        assertEquals(8, queue.size());
        assertSame(cancel, WorldChat.nextMessage(queue));
    }

    @Test
    void localControlPassesAnUnansweredQuestion() {
        var queue = new java.util.ArrayDeque<WorldChat.Message>();
        var speaker = java.util.UUID.randomUUID();
        var question = new WorldChat.Message(1, speaker, "Why do we need tools?", false, 0, 1, "minecraft:overworld");
        var cancel = new WorldChat.Message(2, speaker, "cancel request", false, 0, 1, "minecraft:overworld");
        var work = new WorldChat.Message(3, speaker, "chop 1 log", false, 0, 1, "minecraft:overworld");
        queue.add(question); queue.add(cancel); queue.add(work);
        assertSame(cancel, WorldChat.nextMessage(queue));
        queue.remove(cancel);
        assertSame(work, WorldChat.nextMessage(queue));
        queue.remove(work);
        assertSame(question, WorldChat.nextMessage(queue));
    }

    @Test
    void anOldModelActionCannotCancelResumedWorkOrCrossALifeBoundary() {
        var reply = new WorldChat.Reply(1, 0, 3, 1, "minecraft:overworld",
            new ChatIntent(ChatIntent.Action.CANCEL, null, 0, false), "");
        assertTrue(reply.matches(3, 1, "minecraft:overworld"));
        assertFalse(reply.matches(4, 1, "minecraft:overworld"));
        assertFalse(reply.matches(3, 2, "minecraft:overworld"));
        assertFalse(reply.matches(3, 1, "minecraft:the_nether"));
    }

    @Test
    void aBetterPickDoesNotFinishAnExactLowerTierGoal() {
        assertEquals(0, TaskRunner.requiredPickTier("wooden_pickaxe", 4));
        assertEquals(1, TaskRunner.requiredPickTier("stone_pickaxe", 3));
        assertEquals(2, TaskRunner.requiredPickTier("iron_pickaxe", 4));
        assertEquals(4, TaskRunner.requiredPickTier("diamond", 4));
    }

    private static PlayerTasks.Request order(PlayerTasks.Job job, int n, boolean stop) {
        return new PlayerTasks.Request(job, n, stop, false);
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
    void understandsOrdinaryRequestsAndTheirExplicitEndings() {
        var wood = new ChatIntent(ChatIntent.Action.ASSIGN, PlayerTasks.Job.LOGS, 4, false);
        assertEquals(wood, ChatIntent.parse("Привет! Помоги мне срубить дерево сейчас. А потом возвращайся к своим алмазам."));
        assertEquals(wood, ChatIntent.parse("Please chop down a tree then return to diamonds"));
        assertEquals(new ChatIntent(ChatIntent.Action.ASSIGN, PlayerTasks.Job.LOGS, 2, true),
            ChatIntent.parse("Сруби 2 бревна, потом остановись"));
        assertEquals(new ChatIntent(ChatIntent.Action.ASSIGN, PlayerTasks.Job.STONE, 1, true),
            ChatIntent.parse("mine 1 cobblestone and stop"));
        assertEquals(ChatIntent.Action.STATUS, ChatIntent.parse("Что ты делаешь?").action());
        assertNull(ChatIntent.parse("How do I chop down a tree?"));
        assertNull(ChatIntent.parse("Не руби дерево"));
        assertNull(ChatIntent.parse("chop 99 logs"));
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
