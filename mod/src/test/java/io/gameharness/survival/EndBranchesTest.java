package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import io.gameharness.survival.TaskRunner.Task;
import java.util.ArrayDeque;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Exercise the mailbox, physical dispatch and receipts without a game client. */
final class EndBranchesTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final Perception sight = new Perception(null, false);
    private final GuiHands gui = new GuiHands(null);
    private final TaskRunner actor = new TaskRunner(null, null, sight, new Pathfinder(),
        new RouteExecutor(null, null, sight), gui, new SurvivalReflexes(null, null, sight, gui, null),
        null, null, null, "custom");

    private static final String SURVEY = """
        {"kind":"explore","target":"seek:upper level","count":48,
         "x":null,"y":null,"z":null,"dependsOnPrevious":false}
        """;
    private static final String REACH = """
        {"kind":"navigate","target":"observed ledge","count":3,
         "x":14,"y":75,"z":1,"dependsOnPrevious":false}
        """;
    private static final String EAST = SURVEY.replace("upper level", "east passage");
    private static final BlockPos MARK = new BlockPos(14, 75, 1);
    private static final BlockPos FEET = new BlockPos(0, 76, 1);
    private static final TravelHandoff SAFE = new TravelHandoff(FEET, "", false, List.of());

    private static String option(String id, int n, String job, String result, String next) {
        return """
            {"job":"%s","when":"%s","next":{"id":"%s-end-%d",%s}
            """.formatted(job, result, id, n, next.substring(1));
    }

    private static String wire(String id, int basis, String seen, String jobs, String onEnd) {
        return """
            {"run":"run","v":2,"basisLife":2,"basisVisit":4,"basisDimension":"minecraft:the_nether",
             "basisTick":%d,"basisWorkIds":[%s],"planId":"%s","tasks":[%s],"replaceQueue":false,
             "goalComplete":false,"onEnd":%s}
            """.formatted(basis, seen.isEmpty() ? "" : "\"" + seen + "\"", id, jobs, onEnd);
    }

    private OrderLedger.Admission send(String wire, int tick) {
        return StrategistBridge.parsePlan(wire, "run").admit(actor, 2, "minecraft:the_nether", 4, tick);
    }

    private void permit(String wire, int tick) {
        var result = send(wire, tick);
        assertTrue(result.accepted(), result.reason());
    }

    private String attach(String id, String job, int basis, String result, String next) {
        return wire(id, basis, job, "", "[" + option(id, 1, job, result, next) + "]");
    }

    private void active(Task task) throws ReflectiveOperationException {
        var field = TaskRunner.class.getDeclaredField("active");
        field.setAccessible(true);
        field.set(actor, task);
    }

    private void finish(String outcome, int tick) throws ReflectiveOperationException {
        var end = TaskRunner.class.getDeclaredMethod("finishActive", String.class, String.class, int.class);
        end.setAccessible(true);
        end.invoke(actor, outcome, "no opening after 40 cuts", tick);
    }

    private JsonObject report(TravelHandoff here) {
        var root = new JsonObject();
        actor.publishBranches(root, here);
        return root;
    }

    private void mark() {
        sight.recordObserved(MARK, Blocks.NETHER_BRICKS.getDefaultState(), false);
        sight.recordObserved(MARK.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(MARK.up(2), Blocks.AIR.getDefaultState(), false);
    }

    private Task dispatch(int tick) { return actor.dispatchOrder(tick, () -> SAFE); }

    @Test void exactBlindEndFromTheSameSubmissionCanReturnToAWitnessedWaypointOnce() throws Exception {
        mark();
        permit(wire("probe", 4, "", SURVEY, "[" + option("probe", 1, "probe-1", "blind", REACH) + "]"), 10);
        var before = report(SAFE).getAsJsonArray("onEnd").get(0).getAsJsonObject();
        assertTrue(before.get("eligible").getAsBoolean());
        assertFalse(before.get("ready").getAsBoolean());
        active(dispatch(11));
        assertNull(dispatch(15));
        finish("blind", 30);
        var receipt = actor.recentReceipts().getLast();
        assertEquals("partial", receipt.outcome());
        assertEquals("blind", receipt.reasonCode());
        assertTrue(report(SAFE).getAsJsonArray("onEnd").get(0).getAsJsonObject().get("ready").getAsBoolean());
        var trip = dispatch(31);
        assertEquals("probe-end-1", trip.id());
        assertEquals(MARK, trip.pos());
        assertEquals(3, trip.count());
        assertEquals("field", trip.source());
        active(trip);
        assertFalse(send(wire("stale-keep", 28, "probe-1", "", "null"), 32).accepted());
        assertFalse(send(wire("stale-append", 28, "probe-1", SURVEY, "null"), 32).accepted());
        finish("blocked", 33);
        assertNull(dispatch(34));
        assertFalse(send(attach("late", "probe-1", 29, "blind", REACH), 35).accepted());
    }

    @Test void aFieldSurveyCanReceiveANewDecisionButCannotInheritTheOldOne() throws Exception {
        mark();
        permit(wire("s", 1, "", SURVEY, "[" + option("s", 1, "s-1", "blind", EAST) + "]"), 4);
        active(dispatch(5));
        finish("blind", 25);
        var alternate = dispatch(26);
        assertEquals("s-end-1", alternate.id());
        assertEquals(EXPLORE, alternate.kind());
        active(alternate);
        assertTrue(report(SAFE).getAsJsonArray("onEnd").isEmpty());
        permit(attach("r", "s-end-1", 26, "blind", REACH), 30);
        finish("blind", 50);
        assertEquals(MARK, dispatch(51).pos());
        assertNull(dispatch(52));
    }

    @Test void anOldStyleReserveCanItselfBeTheSubjectOfANewDecision() throws Exception {
        mark();
        permit(wire("s", 1, "", SURVEY, "null"), 4);
        active(dispatch(5));
        String old = wire("old", 6, "s-1", "", "null").replace("\"onEnd\":null", """
            "fieldWork":[{"when":"if_partial","kind":"explore","target":"seek:east passage",
                          "count":48,"after":"s-1"}]
            """);
        permit(old, 7);
        assertFalse(send(attach("competing", "s-1", 8, "blind", REACH), 9).accepted());
        finish("blind", 10);
        var field = actor.fieldWork.choose(true, true, FEET, 11, t -> false, t -> t);
        assertEquals("old-field-1", field.id());
        active(field);
        assertTrue(TaskRunner.handoffDue(field, 1600, false, false));
        assertFalse(send(wire("stale", 8, "s-1", "", "null"), 12).accepted());
        permit(attach("next", field.id(), 11, "blind", REACH), 13);
        finish("blind", 20);
        assertEquals(MARK, dispatch(21).pos());
        assertFalse(actor.fieldWork.pending());
    }

    @Test void noAutomaticReturnAfterAnOpeningOrContradiction() throws Exception {
        for (boolean opened : List.of(false, true)) {
            actor.resetForLife();
            mark();
            permit(wire("s", 1, "", SURVEY, "[" + option("s", 1, "s-1", "blind", REACH) + "]"), 4);
            active(dispatch(5));
            finish("blind", 20);
            if (opened) {
                sight.outlook.begin(FEET, 21, 0);
                sight.outlook.ray(-90, 0, 20);
                sight.outlook.ray(-75, 0, 20);
                sight.outlook.finish(FEET);
            } else {
                sight.recordObserved(MARK, Blocks.DIRT.getDefaultState(), false);
            }
            assertNull(dispatch(21));
            var reason = report(SAFE).getAsJsonObject("lastBranch").get("reason").getAsString();
            assertTrue(reason.contains(opened ? "opening" : "changed"), reason);
        }
    }

    @Test void anEntirelyBlockedReplacementDoesNotWithdrawAnUnspentBranch() throws Exception {
        String first = SURVEY.replace("explore", "interact_block").replace("seek:upper level", "chest");
        permit(wire("s", 1, "", first + "," + SURVEY, "[" + option("s", 1, "s-2", "blind", EAST) + "]"), 4);
        active(dispatch(5));
        finish("completed", 8);
        var stale = wire("retry", 6, "s-2", first, "null").replace("\"replaceQueue\":false", "\"replaceQueue\":true");
        var response = send(stale, 9);
        assertTrue(response.accepted());
        assertEquals("blocked", response.dispositions().getFirst().status());
        active(dispatch(10));
        assertEquals("s-2", actor.activeTask().id());
        finish("blind", 20);
        assertEquals("s-end-1", dispatch(21).id());
    }

    @Test void aCriticalObservationGapPreventsDispatchEvenAfterTheQueueDrains() throws Exception {
        permit(wire("s", 1, "", SURVEY, "[" + option("s", 1, "s-1", "blind", EAST) + "]"), 4);
        active(dispatch(5));
        finish("blind", 20);
        actor.stopDispatch();
        assertNull(dispatch(21));
        assertNull(actor.combatOrder());
        actor.resetForLife();
        assertFalse(send(wire("new", 25, "", SURVEY, "null"), 30).accepted());
    }

    @Test void fieldCoverageUsesTheDispatchGuardWithoutConsumingTheGrant() {
        var work = actor.fieldWork;
        var idle = new FieldWork.Rule(FieldWork.When.IDLE, EXPLORE, "seek:east passage", 48);
        work.accept("a", false, List.of(idle));
        permit(wire("s", 1, "", SURVEY, "null"), 3);
        assertFalse(send(attach("r", "s-1", 4, "blind", EAST), 6).accepted());
        for (boolean incoming : List.of(true, false)) {
            var here = new TravelHandoff(FEET, "", incoming, List.of(archer(0, 45, false)));
            var conditions = new FieldWork.Conditions(true, task -> false, task -> task,
                task -> here.refusal(task, sight, null));
            var item = work.summary(true, false, conditions).get(0).getAsJsonObject();
            assertTrue(item.get("ready").getAsBoolean());
            assertEquals(!incoming, item.get("eligible").getAsBoolean());
            assertTrue(work.pending());
            assertEquals(!incoming, work.choose(true, FEET, 10, conditions) != null);
        }
        assertFalse(work.pending());
    }

    @Test void outcomeIsNeverGuessedFromDetailAndRetirementNeverFires() throws Exception {
        for (String outcome : List.of("partial", "completed", "failed", "blocked", "timeout", "refused", "replaced")) {
            actor.resetForLife();
            permit(wire("probe", 1, "", SURVEY, "[" + option("probe", 1, "probe-1", "blind", EAST) + "]"), 4);
            active(dispatch(5));
            finish(outcome, 20);
            assertNull(dispatch(21), outcome);
            assertFalse(send(attach("late", "probe-1", 15, "blind", EAST), 22).accepted());
        }
    }

    @Test void lateReplyNeedsTheExactPhysicalResultAndScope() throws Exception {
        for (String outcome : List.of("partial", "completed", "failed", "blocked", "timeout", "blind")) {
            actor.resetForLife();
            permit(wire("s", 1, "", SURVEY, "null"), 4);
            active(dispatch(5));
            finish(outcome, 20);
            assertFalse(send(wire("keep", 15, "s-1", "", "null"), 21).accepted());
            String trigger = switch (outcome) {
                case "completed" -> "success";
                case "failed", "blocked", "timeout" -> "blocked";
                default -> outcome;
            };
            var late = attach("late", "s-1", 15, trigger, EAST);
            var incoming = StrategistBridge.parsePlan(late, "run");
            assertFalse(incoming.admit(actor, 3, "minecraft:the_nether", 4, 21).accepted());
            assertFalse(incoming.admit(actor, 2, "minecraft:the_nether", 5, 21).accepted());
            assertFalse(incoming.admit(actor, 2, "minecraft:overworld", 4, 21).accepted());
            assertFalse(send(attach("old", "s-1", 20, trigger, EAST), 21).accepted());
            permit(late, 22);
            assertEquals("late-end-1", dispatch(23).id());
            assertNull(dispatch(24));
        }
    }

    @Test void aPendingLandingDelaysTheSafetyCheckWithoutSpendingTheGrant() throws Exception {
        permit(wire("s", 1, "", SURVEY, "[" + option("s", 1, "s-1", "blocked", EAST) + "]"), 4);
        active(dispatch(5));
        finish("blocked", 20);
        var airborne = new TravelHandoff(FEET, "", false, List.of(), true);
        assertNull(actor.dispatchOrder(21, () -> airborne));
        assertFalse(report(airborne).getAsJsonArray("onEnd").get(0).getAsJsonObject().get("eligible").getAsBoolean());
        assertEquals("s-end-1", dispatch(22).id());
        assertNull(dispatch(23));
    }

    @Test void aSkippedSuccessAlternativeDoesNotHideTheActualResultFromAnInflightReply() throws Exception {
        permit(wire("s", 1, "", SURVEY, "[" + option("s", 1, "s-1", "success", EAST) + "]"), 4);
        active(dispatch(5));
        finish("blind", 20);
        assertNull(dispatch(21));
        permit(attach("late", "s-1", 15, "blind", EAST), 22);
        assertEquals("late-end-1", dispatch(23).id());
        assertNull(dispatch(24));
    }

    @Test void useFirstStillSafeAlternativeInModelOrderAndSpendOnlyOne() throws Exception {
        for (boolean changed : List.of(false, true)) {
            actor.resetForLife();
            mark();
            permit(wire("s", 1, "", SURVEY, "[" + option("s", 1, "s-1", "blocked", REACH)
                + "," + option("s", 2, "s-1", "blocked", EAST) + "]"), 4);
            active(dispatch(5));
            finish("blocked", 20);
            if (changed) sight.recordObserved(MARK, Blocks.LAVA.getDefaultState(), false);
            var first = report(SAFE).getAsJsonArray("onEnd").get(0).getAsJsonObject();
            assertEquals(!changed, first.get("eligible").getAsBoolean());
            assertEquals(!changed, first.get("reason").getAsString().isEmpty());
            assertEquals(changed ? "s-end-2" : "s-end-1", dispatch(21).id());
            assertNull(dispatch(22));
        }
    }

    private static CombatPlanner.ThreatInfo archer(int x, int z, boolean firing) {
        return new CombatPlanner.ThreatInfo(1, CombatPlanner.ThreatKind.SKELETON,
            x, 76, z, 0, 0, 0, Math.hypot(x, z - 1), 0, false, firing, false, 0);
    }

    @Test void anOffPathBystanderAndAnExposedLandingAreDifferent() throws Exception {
        mark();
        for (var here : List.of(new TravelHandoff(FEET, "", true, List.of()),
                new TravelHandoff(FEET, "", false, List.of(archer(40, 1, false))),
                new TravelHandoff(FEET, "", false, List.of(archer(0, 45, true))),
                new TravelHandoff(MARK.up(), "", false, List.of()),
                new TravelHandoff(FEET, "", false, List.of(archer(0, 45, false))))) {
            actor.resetForLife();
            permit(wire("s", 1, "", SURVEY, "[" + option("s", 1, "s-1", "blind", REACH) + "]"), 4);
            active(dispatch(5));
            finish("blind", 20);
            boolean offPath = !here.threats().isEmpty() && here.threats().getFirst().x() == 0
                && !here.threats().getFirst().rangedDrawing();
            assertEquals(offPath, report(here).getAsJsonArray("onEnd").get(0).getAsJsonObject().get("eligible").getAsBoolean());
            assertEquals(offPath, actor.dispatchOrder(21, () -> here) != null);
            var result = report(here).getAsJsonObject("lastBranch");
            assertEquals(offPath ? "started" : "declined", result.get("result").getAsString());
            assertEquals(offPath, result.get("reason").getAsString().isEmpty());
            assertNull(dispatch(22));
        }
    }

    @Test void aliasesCannotSupplyAResultOrResetThePausedJob() throws Exception {
        permit(wire("s", 1, "", SURVEY, "[" + option("s", 1, "s-1", "blind", EAST) + "]"), 4);
        var job = dispatch(5);
        active(job);
        var alias = send(wire("alias", 6, "s-1", SURVEY, "null"), 7);
        assertEquals("retained", alias.dispositions().getFirst().status());
        assertFalse(send(attach("wrong", "alias-1", 8, "blind", EAST), 9).accepted());
        var field = TaskRunner.class.getDeclaredField("queue");
        field.setAccessible(true);
        @SuppressWarnings("unchecked") var queue = (ArrayDeque<Task>) field.get(actor);
        queue.addFirst(job);
        finish("blind", 10);
        assertEquals("interrupted", actor.recentReceipts().getLast().outcome());
        assertSame(job, dispatch(11));
        assertNull(dispatch(12));
        active(job);
        finish("blind", 30);
        assertEquals("s-end-1", dispatch(31).id());
    }

    @Test void revocationAndIndependentWorkRetireAConditionalWithoutDisplacingOtherJobs() throws Exception {
        for (String revision : List.of("revoke", "append", "keep")) {
            actor.resetForLife();
            permit(wire("s", 1, "", SURVEY, "[" + option("s", 1, "s-1", "blind", EAST) + "]"), 4);
            active(dispatch(5));
            permit(wire("r", 6, "s-1", revision.equals("append") ? REACH : "", revision.equals("revoke") ? "[]" : "null"), 7);
            assertFalse(send(attach("stale", "s-1", 2, "blind", EAST), 9).accepted());
            finish("blind", 20);
            var next = dispatch(21);
            if (revision.equals("revoke")) assertNull(next);
            else assertEquals(revision.equals("append") ? "r-1" : "s-end-1", next.id());
            assertNull(dispatch(22));
        }
    }

    @Test void aRefusedProposalCannotMutateTheQueueOrOpenAdditionalAuthority() throws Exception {
        permit(wire("s", 1, "", SURVEY, "null"), 4);
        String valid = attach("p", "s-1", 5, "blind", EAST);
        for (String bad : List.of(valid.replace("explore", "craft"), valid.replace("explore", "hunt_entity"),
                valid.replace("blind", "unknown"), valid.replace("seek:", ""), valid.replace("48", "0"),
                valid.replace("\"id\":", "\"onEnd\":[],\"id\":"),
                valid.replace("\"id\":", "\"prerequisite\":\"s-1\",\"id\":"),
                valid.replace("p-end-1", "s-1"), valid.replace("dependsOnPrevious\":false", "dependsOnPrevious\":true"),
                valid.replace("\"s-1\"]", "\"another\"]"), valid.replace("\"tasks\":[]", "\"tasks\":[" + REACH + "]"),
                valid.replace("\"tasks\":[]", "\"tasks\":[" + REACH + "]").replace("seek:", ""))) {
            assertFalse(send(bad, 8).accepted(), bad);
            assertEquals(List.of("s-1"), actor.queuedTasks().stream().map(Task::id).toList());
            assertTrue(report(SAFE).getAsJsonArray("onEnd").isEmpty());
        }
        permit(valid, 10);
        actor.resetForLife();
        assertTrue(report(SAFE).getAsJsonArray("onEnd").isEmpty());
        assertNull(dispatch(30));
    }
}
