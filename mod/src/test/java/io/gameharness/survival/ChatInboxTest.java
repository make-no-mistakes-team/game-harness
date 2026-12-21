package io.gameharness.survival;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ChatInboxTest {
    private final UUID sender = UUID.randomUUID();
    private final UUID other = UUID.randomUUID();
    private final ChatInbox inbox = new ChatInbox();
    private final PlayerTasks tasks = new PlayerTasks();

    private ChatInbox.Message message(UUID who, String words, long received) {
        return new ChatInbox.Message(who, words, 1, "overworld", received);
    }

    @Test void allMessagesPassThroughInOrderIncludingFormerCommandsAndTypos() {
        var lines = List.of("come to me", "kill them", "kill zombies", "kill zo,bies", "helo ther", "kill enemies",
            "give me block", "give me 13 blocks of wood", "cancel request", "Привет!", "Не руби дерево", "戻って");
        for (String line : lines) assertTrue(inbox.offer(message(sender, line, 0)));
        assertNull(inbox.snapshot());
        for (int i = 0; i < lines.size(); i++) {
            var turn = inbox.dispatch(i, 1);
            assertEquals(i + 1, turn.id());
            assertSame(turn, inbox.dispatch(i, 2));
            assertTrue(inbox.dirty());
            var observed = inbox.snapshot();
            assertFalse(inbox.dirty());
            assertEquals(lines.get(i), observed.get("text").getAsString());
            assertEquals(i, observed.get("workRevision").getAsInt());
            assertFalse(observed.toString().contains(sender.toString()));
            inbox.finish("response");
        }
        assertNull(inbox.first());
        assertNull(tasks.active());
    }

    @Test void fullQueueNeverEvictsTheActiveRequestRegardlessOfWording() {
        for (int i = 0; i < ChatInbox.CAPACITY; i++) assertTrue(inbox.offer(message(sender, "q" + i, 0)));
        var pending = inbox.dispatch(1, 0);
        assertFalse(inbox.offer(message(other, "cancel request", 1)));
        assertSame(pending, inbox.pending());
        assertEquals("q0", inbox.first().text());
    }

    @Test void noConversationCrossoverOrPhantomReplyAfterProviderFailure() {
        inbox.offer(message(sender, "where?", 0));
        inbox.offer(message(other, "who?", 1));
        inbox.offer(message(sender, "more?", 2));
        inbox.offer(message(sender, "again?", 3));
        inbox.dispatch(0, 0);
        inbox.finish("north");
        inbox.dispatch(0, 1);
        assertFalse(inbox.snapshot().has("previousMessage"));
        inbox.finish("unrelated");
        inbox.dispatch(0, 2);
        var next = inbox.snapshot();
        assertEquals("where?", next.get("previousMessage").getAsString());
        assertEquals("north", next.get("previousReply").getAsString());
        inbox.finish(null);
        inbox.dispatch(0, 3);
        assertEquals("north", inbox.snapshot().get("previousReply").getAsString());
        inbox.clear();
        inbox.offer(message(sender, "next", 4));
        assertEquals(5, inbox.dispatch(0, 4).id());
        assertFalse(inbox.snapshot().has("previousReply"));
    }

    @Test void deadlinesBoundBothTransportAndTimeInTheQueue() {
        inbox.offer(message(sender, "any question", 0));
        inbox.offer(message(other, "another", 1));
        inbox.dispatch(1, 0);
        assertTrue(inbox.refresh(2, 1));
        assertEquals(2, inbox.pending().id());
        assertFalse(inbox.refresh(3, 2));
        assertFalse(inbox.expired(10));
        assertTrue(inbox.expired(ChatInbox.MAX_WAIT_NS + 1));
        inbox.finish(null);
        assertTrue(inbox.expired(ChatInbox.MAX_AGE_NS + 1));
    }

    private JsonObject frame() {
        return JsonParser.parseString("""
            {"id":5,"goalRevision":0,"life":1,"dimension":"overworld","workRevision":7,
            "action":"plan","job":"none","count":1,"reply":"OK","onComplete":"Handed over.","after":"resume",
            "steps":[{"kind":"give","target":"logs","count":13,"x":null,"y":null,"z":null}]}
            """).getAsJsonObject();
    }

    @Test void theDecisionDeterminesTheMeaningRegardlessOfThePlayersWords() {
        var raw = frame();
        var reply = StrategistBridge.parseChatReply(raw, 5);
        assertTrue(reply.matches(7, 1, "overworld"));
        assertFalse(reply.matches(8, 1, "overworld"));
        assertFalse(reply.matches(7, 2, "overworld"));
        assertFalse(reply.matches(7, 1, "the_nether"));
        assertNull(WorldChat.apply(tasks, sender, reply.decision(), job -> 0));
        var request = tasks.active().request;
        assertEquals(sender, request.plan().speaker);
        assertEquals(new ChatStep("give", "logs", 13, null), request.plan().step());
        assertEquals("Handed over.", request.onComplete());
        var say = new ChatDecision(ChatDecision.Action.SAY, "What's nearby?", "", null, 1, "resume", List.of());
        assertNull(WorldChat.apply(tasks, sender, say, job -> 0));
        assertSame(request, tasks.active().request);
        var cancel = new ChatDecision(ChatDecision.Action.CANCEL, "OK", "", null, 1, "resume", List.of());
        assertEquals("no_request", WorldChat.apply(tasks, other, cancel, job -> 0));
        assertSame(request, tasks.active().request);
        assertNull(WorldChat.apply(tasks, sender, cancel, job -> 0));
        assertNull(tasks.active());
    }

    @Test void aSingleAssignmentCanReturnToMainOnlyAfterConfirmedSuccess() {
        var standing = new ChatDecision(ChatDecision.Action.PLAN, "Following", "", null, 1, "resume",
            List.of(new ChatStep("follow", "speaker", 1, null)));
        var errand = new ChatDecision(ChatDecision.Action.ASSIGN, "Collecting", "Collected", PlayerTasks.Job.LOGS,
            1, "main", List.of());
        assertNull(WorldChat.apply(tasks, sender, standing, job -> 0));
        assertNull(WorldChat.apply(tasks, sender, errand, job -> 0));
        assertNull(tasks.complete(job -> 0, true));
        tasks.cancel(job -> 0);
        assertTrue(tasks.active().request.plan().following(sender));
        assertNull(WorldChat.apply(tasks, sender, errand, job -> 0));
        tasks.mined(PlayerTasks.Job.LOGS);
        assertNull(tasks.complete(job -> 0, true));
        assertFalse(tasks.complete(job -> 1, true).stopAfter());
        assertNull(tasks.active());
    }

    @Test void invalidOrUnavailableRepliesNeverBecomeActions() {
        for (String bad : List.of(" ", "   /stop", "A\nB", "x".repeat(241), "§4Fake", "a\u202eb")) {
            for (String key : List.of("reply", "onComplete")) {
                var raw = frame();
                raw.addProperty(key, bad);
                var result = StrategistBridge.parseChatReply(raw, 5);
                assertNull(result.decision());
                assertEquals("invalid", result.error());
            }
        }
        var error = frame();
        error.addProperty("action", "unavailable");
        error.addProperty("reason", "quota");
        var blocked = StrategistBridge.parseChatReply(error, 5);
        assertNull(blocked.decision());
        assertEquals("quota", blocked.error());
        for (String action : List.of("cancel", "say", "assign", "command", "status")) {
            var malformed = frame();
            malformed.addProperty("action", action);
            assertNull(StrategistBridge.parseChatReply(malformed, 5).decision());
        }
    }
}
