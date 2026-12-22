package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class FastWorkMailboxTest {
    private static final String WORLD = "minecraft:overworld";
    private static final String REPLY = """
        {"v":1,"run":"current","life":2,"visit":3,"dimension":"minecraft:overworld","basisTick":40,"id":"fast-1"}
        """;
    @TempDir Path directory;
    private FastWorkMailbox mailbox;
    private Path file;
    private boolean mayAdmit = true;

    @BeforeEach void setup() {
        mailbox = new FastWorkMailbox(directory, "current", () -> mayAdmit);
        file = directory.resolve("fast-work.json");
    }

    private JsonObject snapshot(int tick, String... ids) {
        var state = new JsonObject();
        state.addProperty("life", 2);
        state.addProperty("visit", 3);
        state.addProperty("dimension", WORLD);
        state.addProperty("tick", tick);
        var options = new JsonArray();
        for (String id : ids) {
            var option = new JsonObject();
            option.addProperty("id", id);
            options.add(option);
        }
        state.add("fastOptions", options);
        mailbox.offered(options);
        return state;
    }

    private void send(String body) throws IOException {
        var tmp = Files.createTempFile(directory, ".reply-", ".tmp",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(tmp, body);
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        mailbox.exchange();
    }

    private FastWorkMailbox.Choice poll(int tick) {
        return mailbox.poll(2, 3, WORLD, tick);
    }

    @Test void onlyOrdinaryNonCustomModelPlayCanUseFastWork() {
        assertFalse(FastWorkMailbox.enabled("diamond_pickaxe", false, false, false));
        assertFalse(FastWorkMailbox.enabled("nether_portal", false, false, false));
        assertTrue(FastWorkMailbox.enabled("nether_portal", false, false, true));
        assertTrue(FastWorkMailbox.enabled("beat_game", false, false, true));
        assertFalse(FastWorkMailbox.enabled("custom", false, false, true));
        assertFalse(FastWorkMailbox.enabled("nether_portal", true, false, true));
        assertFalse(FastWorkMailbox.enabled("diamond", false, true, true));
    }

    @Test void parseRequiresExactlyOneOfEachTypedField() {
        assertEquals(new FastWorkMailbox.Choice(2, 3, WORLD, 40, "fast-1"), FastWorkMailbox.parse(REPLY, "current"));
        assertNotNull(FastWorkMailbox.parse(REPLY.replace("fast-1", "_".repeat(96)), "current"));
        for (String body : List.of(
                REPLY.replace("current", "other"), REPLY.replace("fast-1", "invalid id"),
                REPLY.replace("fast-1", "x".repeat(97)), REPLY.replace("fast-1", ""),
                REPLY.replace("\"fast-1\"", "123"), REPLY.replace("\"v\":1", "\"v\":2"),
                REPLY.replace("\"v\":1,", ""), REPLY.replace("\"life\":2,", ""),
                REPLY.replace("40", "40.0"), REPLY.replace("40", "\"40\""), REPLY.replace("40", "4e1"),
                REPLY.replace("40", "2147483648"), REPLY.replace("40", "0"),
                REPLY.replace("}", ",\"task\":\"mine\"}"), REPLY.replace("}", ",\"id\":\"fast-1\"}"),
                REPLY + "{}", "{", "null", REPLY + " ".repeat(1024))) {
            assertNull(FastWorkMailbox.parse(body, "current"), body);
        }
    }

    @Test void onlyACommittedChoiceStillOnOfferMayCrossANewerSnapshot() throws Exception {
        snapshot(40, "fast-1"); // coalesced before the writer could commit it
        mailbox.committed(snapshot(41, "fast-1", "fast-2"));
        send(REPLY);
        assertNull(poll(43));
        mailbox.committed(snapshot(56, "fast-1", "fast-2", "fast-3"));
        send(REPLY.replace("40", "41").replace("fast-1", "fast-3"));
        assertNull(poll(57), "the ID was absent at the claimed basis");
        send(REPLY.replace("40", "41"));
        assertEquals("fast-1", poll(76).id(), "the inclusive limit is 35 ticks");
        send(REPLY.replace("40", "56").replace("fast-1", "fast-2"));
        assertNull(poll(77), "a sibling offer cannot start after a choice was spent");
        mailbox.committed(snapshot(78, "fast-1", "fast-3"));
        send(REPLY.replace("40", "78"));
        assertNull(poll(80), "the same live ID cannot be spent again on another basis");
    }

    @Test void anOldVisitCannotReactivateAnOrderAndReplayCannotRearmIt() throws Exception {
        mailbox.committed(snapshot(40, "fast-1"));
        send(REPLY.replace("\"visit\":3", "\"visit\":4"));
        assertNull(mailbox.poll(2, 4, WORLD, 41), "a forged visit must not match the recorded offer");
        send(REPLY);
        assertNull(mailbox.poll(2, 5, WORLD, 42), "returning to this dimension is a new visit");
        send(REPLY);
        assertNull(poll(43));
        mailbox.committed(snapshot(45, "fast-1"));
        send(REPLY.replace("40", "45"));
        assertNull(mailbox.poll(3, 3, WORLD, 46));
        mailbox.committed(snapshot(47, "fast-1"));
        send(REPLY.replace("40", "47"));
        assertNull(mailbox.poll(2, 3, "minecraft:the_nether", 48));
    }

    @Test void expiryRetirementAndMacroSupersessionAreFinal() throws Exception {
        mailbox.committed(snapshot(40, "fast-1"));
        send(REPLY);
        assertNull(poll(76));
        mailbox.committed(snapshot(77, "fast-1"));
        send(REPLY.replace("40", "77"));
        snapshot(80, "fast-2");
        assertNull(poll(81), "an option vanished before the next write");
        mailbox.committed(snapshot(83, "fast-2"));
        mailbox.invalidate(84);
        send(REPLY.replace("40", "83").replace("fast-1", "fast-2"));
        assertNull(poll(85));
        mailbox.committed(snapshot(88, "fast-3"));
        String racing = REPLY.replace("40", "88").replace("fast-1", "fast-3");
        send(racing);
        mayAdmit = false; // a macro or critical evidence failure arrived after the poll
        assertNull(poll(89));
        mayAdmit = true;
        send(racing);
        assertNull(poll(90));
    }

    @Test void olderRepliesCannotOvertakeANewerSelection() throws Exception {
        mailbox.committed(snapshot(40, "fast-1"));
        mailbox.committed(snapshot(43, "fast-1", "fast-2"));
        send(REPLY.replace("40", "43").replace("fast-1", "fast-2"));
        send(REPLY);
        assertEquals("fast-2", poll(45).id());
        assertNull(poll(46));
    }

    @Test void allThirtySixTicksFitAndAnOverwrittenSlotCannotAuthorizeAnOldChoice() throws Exception {
        for (int tick = 40; tick <= 75; tick++) mailbox.committed(snapshot(tick, "fast-1"));
        send(REPLY);
        assertEquals(40, poll(75).basisTick());
        mailbox.committed(snapshot(76, "fast-2"));
        mailbox.committed(snapshot(112, "fast-3"));
        send(REPLY.replace("40", "76").replace("fast-1", "fast-3"));
        assertNull(poll(112));
        send(REPLY.replace("40", "112").replace("fast-1", "fast-3"));
        assertEquals("fast-3", poll(113).id());
    }

    @Test void absentLinkedPublicAndOversizedFilesCannotIssueWorkOrPoisonTheNextReply() throws Exception {
        mailbox.committed(snapshot(40, "fast-1"));
        mailbox.exchange();
        assertNull(poll(41));
        Path other = Files.createTempFile(directory, "unrelated", ".json");
        Files.writeString(other, REPLY);
        Files.createSymbolicLink(file, other);
        mailbox.exchange();
        assertNull(poll(42));
        Files.delete(file);
        Files.createLink(file, other);
        mailbox.exchange();
        assertNull(poll(43));
        Files.delete(file);
        Files.writeString(file, REPLY);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r--r--"));
        mailbox.exchange();
        assertNull(poll(44));
        send(REPLY + " ".repeat(1024));
        assertNull(poll(45));
        send("{");
        assertNull(poll(46));
        send(REPLY);
        assertEquals("fast-1", poll(47).id());
        assertEquals(REPLY, Files.readString(other));
    }
}
