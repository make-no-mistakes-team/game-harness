package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.gameharness.survival.TaskRunner.Task;
import java.util.ArrayDeque;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Exercise the mailbox, physical dispatch and receipts without a game client. */
final class EndBranchesTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final Perception sight = new Perception(null, false);
    private final GuiHands gui = new GuiHands(null);
    private final Pathfinder paths = new Pathfinder();
    private final RouteExecutor route = new RouteExecutor(null, null, sight);
    private final SafeDescent descent = new SafeDescent(null, null, sight, gui);
    private final TaskRunner actor = new TaskRunner(null, null, sight, paths, route, gui,
        new SurvivalReflexes(null, null, sight, gui, descent), descent, null,
        new PortalCaster(null, null, sight, paths, route, gui), "custom");

    private static final String SURVEY = """
        {"kind":"explore","target":"seek:upper level","count":48,
         "x":null,"y":null,"z":null,"dependsOnPrevious":false}
        """;
    private static final String REACH = """
        {"kind":"navigate","target":"observed ledge","count":3,
         "x":14,"y":75,"z":1,"dependsOnPrevious":false}
        """;
    private static final String EAST = SURVEY.replace("upper level", "east passage");
    private static final String PROBE = SURVEY.replace("explore", "search_rooms")
        .replace("seek:upper level", "portal_room:probe").replace("48", "1");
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

    private String withEncounter(String decision, String job) {
        var plan = JsonParser.parseString(decision).getAsJsonObject();
        plan.add("encounter", JsonParser.parseString("""
            {"job":"%s","target":"blaze","radius":12,"ticks":400,"arrows":0,"keepArrows":0}
            """.formatted(job)));
        return plan.toString();
    }

    @Test void travelEndingDuringInferenceRetainsOnlyTheMatchingNextTrip() throws Exception {
        permit(wire("start", 1, "", SURVEY, "[" + option("start", 1, "start-1", "blocked", EAST) + "]"), 4);
        active(dispatch(5));
        String answer = attach("late", "start-1", 10, "success", EAST);
        finish("completed", 348);
        assertFalse(send(withEncounter(answer, "unrelated"), 354).accepted());
        assertFalse(send(withEncounter(attach("wrong", "start-1", 10, "partial", EAST), "start-1"), 355).accepted());
        assertFalse(send(withEncounter(wire("only", 10, "start-1", "", "null"), "start-1"), 356).accepted());
        var decision = send(withEncounter(answer, "start-1"), 357);
        assertTrue(decision.accepted(), decision.reason());
        assertTrue(decision.reason().contains("encounter"));
        var next = dispatch(358);
        assertEquals("late-end-1", next.id());
        assertEquals("seek:east passage", next.target());
        assertNull(actor.encounterState(358));
        assertNull(dispatch(359));
        assertFalse(send(withEncounter(answer, "start-1"), 360).accepted());
    }

    @Test void refusedExitCannotVetoFreshTravelPlannedOnTheTerminalTick() throws Exception {
        permit(withEncounter(wire("trip", 20, "", SURVEY,
            "[" + option("trip", 1, "trip-1", "stopped", REACH) + "]"), "trip-1"), 373);
        active(dispatch(373));
        finish("partial", 373);
        assertFalse(actor.encounters.open(), "close unbound permission before publishing the terminal snapshot");
        assertNull(dispatch(374)); // unseen landing
        assertEquals("declined", report(SAFE).getAsJsonObject("lastBranch").get("result").getAsString());
        assertFalse(send(attach("orphan", "trip-1", 373, "stopped", EAST), 400).accepted());
        var next = wire("flank", 373, "", EAST, "[" + option("flank", 1, "flank-1", "stopped", SURVEY) + "]");
        assertFalse(send(withEncounter(next, "trip-1"), 618).accepted());
        permit(withEncounter(next, "flank-1"), 619);
        Task fresh = dispatch(620);
        assertEquals("flank-1", fresh.id());
        assertTrue(actor.encounters.follows(fresh));
        active(fresh);
        finish("partial", 640);
        assertEquals("flank-end-1", dispatch(641).id());
        assertFalse(actor.encounters.open());
        assertNull(dispatch(642));
    }

    @Test void partialHuntCanStillTakeADifferentExitChosenBeforeTheRefusal() throws Exception {
        String hunt = SURVEY.replace("explore", "hunt_entity").replace("seek:upper level", "blaze");
        permit(wire("hunt", 10, "", hunt, "[" + option("hunt", 1, "hunt-1", "stopped", REACH) + "]"), 20);
        active(dispatch(21));
        finish("partial", 121);
        assertNull(dispatch(122));
        mark();
        assertFalse(send(attach("repeat", "hunt-1", 21, "partial", REACH), 201).accepted());
        assertFalse(send(attach("wrong", "hunt-1", 21, "success", EAST), 202).accepted());
        assertFalse(send(attach("old", "hunt-1", 19, "stopped", EAST), 203).accepted());
        assertFalse(send(attach("after", "hunt-1", 121, "stopped", EAST), 204).accepted());
        permit(attach("late", "hunt-1", 21, "stopped", EAST), 260);
        assertEquals("late-end-1", dispatch(261).id());
        assertNull(dispatch(262));
        assertFalse(send(attach("replay", "hunt-1", 21, "stopped", SURVEY), 263).accepted());
    }

    @Test void settledCombatCanNeverBlockFreshTravelOrRenewItsAmmunition() throws Exception {
        for (boolean pickedUp : List.of(false, true)) {
            actor.resetForLife();
            permit(wire("start", 1, "", SURVEY,
                "[" + option("start", 1, "start-1", "stopped", EAST) + "]"), 2);
            active(dispatch(3));
            finish("partial", 40);
            var branch = dispatch(41);
            active(branch);
            permit(withEncounter(wire("permission", 42, branch.id(), "", "null"), branch.id())
                .replace("\"arrows\":0", "\"arrows\":1"), 43);
            var scope = actor.encounters;
            var here = FEET.toBottomCenterPos();
            var mob = new Encounter.Target(12, "blaze", here.add(4, 0, 0), false, 20);
            scope.observe(branch, 44, here, mob, i -> i == Items.ARROW ? 2 : 0);
            Task hunt = scope.order(branch);
            assertTrue(scope.canShoot(hunt, 12, 44, 2));
            scope.released(44, 2);
            String next = wire("exit", 45, branch.id(), SURVEY.replace("upper level", "southern exit"),
                "[" + option("exit", 1, "exit-1", "stopped", EAST) + "]");
            finish("partial", 46);
            scope.observe(null, 47, here, null, i -> 0);
            assertTrue(scope.bound(), "paid pickup still pending");
            assertFalse(send(withEncounter(next, "exit-1"), 48).accepted());
            scope.observe(null, 49, here, null, i -> pickedUp ? 1 : 0);
            scope.observe(null, pickedUp ? 50 : 168, here, null, i -> pickedUp ? 1 : 0);
            actor.beforeReflexes(169);
            assertFalse(scope.open());
            assertEquals(pickedUp ? "completed" : "partial", actor.recentReceipts().getLast().outcome());
            assertFalse(send(withEncounter(next, branch.id()), 170).accepted());
            var applied = send(withEncounter(next, "exit-1"), 279);
            assertTrue(applied.accepted(), applied.reason());
            assertTrue(applied.reason().contains("encounter"));
            assertFalse(scope.open());
            assertFalse(scope.canShoot(hunt, 12, 279, 2));
            var exit = dispatch(280);
            assertEquals("exit-1", exit.id());
            active(exit);
            finish("blocked", 300);
            assertEquals("exit-end-1", dispatch(301).id());
            assertNull(dispatch(302));
            assertEquals(1, actor.recentReceipts().stream().filter(r -> "encounter".equals(r.kind())).count());
        }
    }

    private static String twoLevels() {
        return wire("p", 5, "", SURVEY, "["
            + option("p", 1, "p-1", "stopped", EAST) + ","
            + option("p", 2, "p-1", "success", SURVEY.replace("upper level", "south")) + ","
            + option("p", 3, "p-end-1", "stopped", REACH) + "]");
    }

    @Test void aSecondDepartureDoesNotWaitForTheNewReplyOrLoseItsWitness() throws Exception {
        for (String end : List.of("partial", "completed", "lost", "revoked", "replaced", "reset")) {
            actor.resetForLife();
            mark();
            permit(twoLevels(), 10);
            active(dispatch(11));
            finish("partial", 152);
            var fallback = dispatch(153);
            assertEquals("p-end-1", fallback.id());
            active(fallback);
            var pending = report(SAFE).getAsJsonArray("onEnd");
            assertEquals(1, pending.size());
            assertEquals("p-end-1", pending.get(0).getAsJsonObject().get("job").getAsString());
            assertFalse(pending.get(0).getAsJsonObject().get("ready").getAsBoolean());
            if (end.equals("reset")) {
                actor.resetForLife();
            } else {
                if (end.equals("lost")) sight.recordObserved(MARK, Blocks.LAVA.getDefaultState(), false);
                if (end.equals("revoked")) permit(wire("clear", 154, fallback.id(), "", "[]"), 155);
                finish(List.of("completed","replaced").contains(end) ? end : "partial", 156);
            }
            var next = dispatch(157);
            if (end.equals("partial")) {
                assertEquals("p-end-3", next.id());
                assertEquals(MARK, next.pos());
                active(next);
                assertFalse(send(wire("late", 154, fallback.id(), SURVEY, "null"), 454).accepted(),
                    "the fifteen-second reply predates actual field departure");
                assertSame(next, actor.activeTask());
                finish("completed", 470);
            } else assertNull(next, end);
            assertNull(dispatch(471));
        }
    }

    @Test void anUnselectedSiblingCannotStartItsChildOrProvideAnEncounter() throws Exception {
        permit(twoLevels(), 10);
        active(dispatch(11));
        finish("completed", 15);
        var sibling = dispatch(16);
        assertEquals("p-end-2", sibling.id());
        active(sibling);
        finish("partial", 17);
        assertNull(dispatch(18));
        actor.resetForLife();
        for (String bad : List.of(
                withEncounter(twoLevels(), "p-end-1"),
                twoLevels().replace("\"job\":\"p-end-1\"", "\"job\":\"p-end-3\""),
                twoLevels().replaceFirst("\"job\":\"p-1\"", "\"job\":\"p-end-2\""),
                twoLevels().replace(option("p", 2, "p-1", "success", SURVEY.replace("upper level", "south")),
                    option("p", 2, "p-end-1", "success", REACH)).replace("\"job\":\"p-end-1\",\"when\":\"stopped\"",
                        "\"job\":\"p-end-2\",\"when\":\"stopped\""))) {
            assertFalse(send(bad, 40).accepted(), bad);
            assertNull(dispatch(41));
        }
    }

    @Test void aRedundantSecondProbeCannotBlockTravelOrEraseAnIndependentEscape() throws Exception {
        mark();
        String decision = wire("p", 3, "", REACH + "," + PROBE.replace("false", "true"),
            "[" + option("p", 1, "p-2", "stopped", REACH)
                + "," + option("p", 2, "p-end-1", "success", PROBE)
                + "," + option("p", 3, "p-2", "stopped", EAST) + "]").replace("the_nether", "overworld");
        var result = StrategistBridge.parsePlan(decision, "run").admit(actor, 2, "minecraft:overworld", 4, 259);
        assertTrue(result.accepted(), result.reason());
        assertTrue(result.reason().contains("repeating the original"));
        assertEquals(2, report(SAFE).getAsJsonArray("onEnd").size());
        active(dispatch(260));
        assertEquals(NAVIGATE, actor.activeTask().kind());
        finish("completed", 310);
        active(dispatch(311));
        assertEquals(SEARCH_ROOMS, actor.activeTask().kind());
        finish("partial", 340);
        active(dispatch(341));
        assertEquals("p-end-1", actor.activeTask().id());
        finish("completed", 375);
        assertNull(dispatch(376), "the omitted second permission cannot buy another cut");
    }

    @Test void anAmendmentToALiveOrJustSettledJobKeepsTheAlternativeWithoutItsRepeatedPayment() throws Exception {
        for (boolean settled : List.of(false,true)) {
            var s = new EndBranchesTest();
            s.mark();
            String open = wire("p", 3, "", PROBE, "null").replace("the_nether", "overworld");
            var first = StrategistBridge.parsePlan(open, "run").admit(s.actor,2,"minecraft:overworld",4,10);
            assertTrue(first.accepted(), first.reason());
            s.active(s.dispatch(11));
            if (settled) s.finish("partial", 40);
            String change = wire("q", 20, "p-1", "",
                "[" + option("q", 1, "p-1", "stopped", REACH)
                    + "," + option("q", 2, "q-end-1", "success", PROBE) + "]").replace("the_nether","overworld");
            var result = StrategistBridge.parsePlan(change, "run").admit(s.actor,2,"minecraft:overworld",4,60);
            assertTrue(result.accepted(), result.reason());
            assertTrue(result.reason().contains("repeating the original"));
            if (!settled) s.finish("partial",65);
            var exit = s.dispatch(66);
            assertNotNull(exit);
            assertEquals("q-end-1",exit.id());
            s.active(exit);
            s.finish("completed",80);
            assertNull(s.dispatch(81));
        }
    }

    @Test void staleAlternativeIsNeverTransferredToTheNewJob() throws Exception {
        permit(wire("first", 1, "", SURVEY, "null"), 4);
        active(dispatch(5));
        finish("partial", 18);
        var result = send(wire("fresh", 10, "first-1", EAST,
            "[" + option("fresh", 1, "first-1", "stopped", REACH) + "]"), 220);
        assertTrue(result.accepted(), result.reason());
        assertTrue(result.reason().contains("ended during planning"));
        active(dispatch(221));
        assertEquals("fresh-1", actor.activeTask().id());
        finish("partial", 240);
        assertNull(dispatch(241));
    }

    @Test void onlyTheDispatchedInstanceOwnsAConditionalMasonryCheck() {
        var wire = wire("p", 2, "", SURVEY, "[" + option("p", 1, "p-1", "stopped", REACH)
            + "," + option("p", 2, "p-end-1", "success", PROBE) + "]").replace("the_nether", "overworld");
        var parsed = StrategistBridge.parsePlan(wire, "run");
        assertEquals("", parsed.invalid());
        var task = parsed.tasks().getFirst();
        var next = parsed.onEnd().getFirst().after().getFirst().next();
        assertFalse(StrongholdRooms.authorized(next));
        var copy = new Task(next.id(), next.kind(), next.target(), next.count(), next.pos(), next.safeMode(), next.source());
        assertEquals(next, copy);
        for (String end : List.of("receipt", "replacement", "reset", "lost", "changed")) {
            var branches = new EndBranches();
            var queue = new ArrayDeque<Task>();
            branches.revise(parsed.onEnd(), false, task, queue, 10);
            assertFalse(branches.authorizesRoom(next));
            branches.finish(task, new TaskRunner.TaskReceipt(task.id(), "explore", task.target(), "partial", "", 25), queue);
            var travel = branches.take(26, rule -> "");
            assertEquals(NAVIGATE, travel.kind());
            assertFalse(branches.authorizesRoom(next));
            branches.finish(travel, new TaskRunner.TaskReceipt(travel.id(), "navigate", travel.target(),
                end.equals("lost") ? "partial" : "completed", "", 67), queue);
            var probe = branches.take(68, rule -> end.equals("changed") ? "landing changed" : "");
            if (end.equals("lost") || end.equals("changed")) {
                assertNull(probe);
            } else {
                assertSame(next, probe);
                assertTrue(branches.authorizesRoom(probe));
                assertFalse(branches.authorizesRoom(copy));
                assertNull(branches.take(69, rule -> ""));
                if (end.equals("reset")) branches.clear();
                else if (end.equals("replacement")) branches.revise(null, true, null, queue, 90);
                else branches.finish(next, new TaskRunner.TaskReceipt(next.id(), "search_rooms", next.target(),
                    "partial", "", 90), queue);
            }
            assertFalse(branches.authorizesRoom(next));
        }
        for (var invalid : List.of(wire.replace("overworld", "the_nether"), wire.replace(":probe", ":entrance"),
                wire.replace(":probe", ":roof"), wire.replace(":probe", ""),
                wire.replace("\"count\":1,", "\"count\":2,"),
                wire.replace(PROBE.substring(1), PROBE.substring(1).replace("\"x\":null,\"y\":null,\"z\":null",
                    "\"x\":1,\"y\":1,\"z\":1"))))
            assertFalse(StrategistBridge.parsePlan(invalid, "run").invalid().isEmpty(), invalid);
    }

    @Test void delayedDecisionCannotStrandAStairAndRoomChain() throws Exception {
        // The second order depends on the first. A blocked first order
        // cancels the second, a partial permits the actual room check.
        String stairs = SURVEY.replace("explore", "dig_down").replace("seek:upper level", "stronghold")
            .replace("48","-32");
        String rooms = SURVEY.replace("explore","search_rooms").replace("seek:upper level","portal_room:entrance")
            .replace("48","1").replace("false","true");
        for (String end : List.of("partial", "blocked", "completed")) {
            String id = "journey-" + end;
            int start = end.equals("partial") ? 1 : end.equals("blocked") ? 600 : 1200;
            permit(wire(id, start, "", stairs + "," + rooms,
                "[" + option(id, 1, id + "-2", "stopped", EAST) + "]"), start + 1);
            active(dispatch(start + 2));
            finish(end, start + 32);
            if (!end.equals("blocked")) {
                var job = dispatch(start + 33);
                assertEquals(SEARCH_ROOMS, job.kind());
                active(job);
                finish(end.equals("partial") ? "blocked" : "completed", start + 34);
            }
            var successor = dispatch(start + 35);
            if (end.equals("completed")) assertNull(successor);
            else {
                assertNotNull(successor);
                assertEquals(id + "-end-1", successor.id());
                assertEquals("seek:east passage", successor.target());
                active(successor);
                assertFalse(send(wire("late", start + 3, id + "-2", "", "null"), start + 191).accepted());
                assertSame(successor, actor.activeTask());
                finish("completed", start + 550);
                assertNull(dispatch(start + 551));
            }
        }
    }

    private void mark() {
        sight.recordObserved(MARK, Blocks.NETHER_BRICKS.getDefaultState(), false);
        sight.recordObserved(MARK.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(MARK.up(2), Blocks.AIR.getDefaultState(), false);
    }

    private Task dispatch(int tick) { return actor.dispatchOrder(tick, () -> SAFE); }

    @Test void unsafeFoodCannotInvalidateACaveDecisionWhileThePlayerIsIdle() {
        var fields = actor.fieldWork;
        fields.accept("reserve", false, List.of(new FieldWork.Rule(FieldWork.When.IDLE, GATHER_FOOD, "food", 6)));
        // The last hit has cleared the travel guard. Foraging still needs
        // the longer combat window to close, even with no visible hostile.
        var unsafe = new FieldWork.Conditions(true, t -> false, t -> null, t -> SAFE.refusal(t, sight, route));
        var option = fields.summary(true, false, unsafe).get(0).getAsJsonObject();
        assertFalse(option.get("eligible").getAsBoolean());
        assertTrue(option.get("reason").getAsString().contains("forage"));
        assertNull(fields.choose(true, FEET, 64, unsafe));
        assertFalse(report(SAFE).has("fieldDepartureTick"));
        assertTrue(fields.pending());
        String cave = """
            {"kind":"explore_cave","target":"iron","count":16,
             "x":null,"y":null,"z":null,"dependsOnPrevious":true}
            """;
        permit(wire("approach", 20, "", REACH + "," + cave, "null"), 200);
        assertEquals(NAVIGATE, actor.queuedTasks().getFirst().kind());
        assertEquals("approach-1", actor.queuedTasks().getLast().prerequisite());
        permit(replacement("move", 202, EAST, "approach-1", "approach-2"), 203);
        assertFalse(fields.pending());
        assertNull(fields.choose(true, true, FEET, 204, t -> false, t -> t));
    }

    @Test void aRealFoodDepartureRejectsOldRepliesEvenAfterTheFoodTripEnds() throws Exception {
        var fields = actor.fieldWork;
        fields.accept("reserve", false, List.of(new FieldWork.Rule(FieldWork.When.IDLE, GATHER_FOOD, "food", 6)));
        var food = fields.choose(true, true, FEET, 64, t -> false, t -> t);
        assertEquals(GATHER_FOOD, food.kind());
        active(food);
        assertFalse(send(wire("old", 20, "", REACH, "null"), 65).accepted());
        assertSame(food, actor.activeTask());
        finish("partial", 70);
        assertEquals(64, report(SAFE).get("fieldDepartureTick").getAsInt());
        assertFalse(send(wire("stale", 20, "", REACH, "null"), 71).accepted());
        permit(wire("fresh", 70, "", EAST, "null"), 72);
        assertEquals("fresh-1", dispatch(73).id());
    }

    private static String replacement(String id, int basis, String jobs, String... seen) {
        var plan = JsonParser.parseString(wire(id, basis, "", jobs, "null")).getAsJsonObject();
        plan.addProperty("replaceQueue", true);
        for (String work : seen) plan.getAsJsonArray("basisWorkIds").add(work);
        return plan.toString();
    }

    @Test void replacingAnIdleTripWithTheAlreadyQueuedCraftReleasesMovementAndKeepsItsDependency() throws Exception {
        actor.fieldWork.accept("first", false,
            List.of(new FieldWork.Rule(FieldWork.When.IDLE, EXPLORE, "surface", 96)));
        var trip = actor.fieldWork.choose(true, true, FEET, 40, t -> false, t -> t);
        active(trip);
        String pick = """
            {"kind":"craft","target":"wooden_pickaxe","count":1,
             "x":null,"y":null,"z":null,"dependsOnPrevious":false}
            """;
        String stone = """
            {"kind":"mine_stone","target":"stone","count":3,
             "x":null,"y":null,"z":null,"dependsOnPrevious":true}
            """;
        permit(wire("tools", 60, trip.id(), pick, "null"), 140);
        assertSame(trip, actor.activeTask(), "an append leaves the trip in control");
        var queued = actor.queuedTasks().getFirst();
        String jobs = pick + "," + stone;
        assertFalse(send(replacement("stale", 145, jobs, queued.id()), 170).accepted(),
            "cannot replace an unseen trip");
        assertSame(trip, actor.activeTask());
        var change = send(replacement("revise", 145, jobs, trip.id(), queued.id()), 180);
        assertTrue(change.accepted(), change.reason());
        assertEquals(new OrderLedger.Disposition("revise-1", "retained", queued.id(), ""),
            change.dispositions().getFirst());
        assertNull(actor.activeTask(), "the retired scout must not keep walking");
        assertEquals("replaced", actor.recentReceipts().getLast().outcome());
        assertEquals(trip.id(), actor.recentReceipts().getLast().id());
        assertSame(queued, dispatch(181));
        active(queued);
        assertEquals("revise-1", actor.queuedTasks().getFirst().prerequisite());
        finish("blocked", 190);
        assertEquals("revise-2", actor.recentReceipts().getLast().id());
        assertEquals("blocked", actor.recentReceipts().getLast().outcome());
        assertNull(dispatch(191));
    }

    @Test void theReissuedJobWaitsForAnInFlightCrossingAndNoFurtherScoutWork() throws Exception {
        actor.fieldWork.accept("river", false,
            List.of(new FieldWork.Rule(FieldWork.When.IDLE, EXPLORE, "seek:river", 48)));
        var trip = actor.fieldWork.choose(true, true, FEET, 40, t -> false, t -> t);
        active(trip);
        String shelter = """
            {"kind":"build_shelter","target":"emergency","count":20,
             "x":null,"y":null,"z":null,"dependsOnPrevious":false}
            """;
        permit(wire("cover", 60, trip.id(), shelter, "null"), 80);
        var queued = actor.queuedTasks().getFirst();
        var step = new Pathfinder.Step(FEET, FEET.east(), Pathfinder.MoveKind.BRIDGE,
            List.of(), List.of(FEET.east().down()), 18);
        route.setPlan(new Pathfinder.Plan(List.of(step), true, FEET.east(), false));
        permit(replacement("renew", 90, shelter, trip.id(), queued.id()), 100);
        assertNull(actor.beforeReflexes(101));
        assertTrue(route.isMidBridge());
        assertSame(trip, actor.activeTask());
        route.clear();
        assertSame(queued, actor.beforeReflexes(102));
        assertNull(actor.activeTask());
        assertSame(queued, dispatch(102));
        assertEquals(1, actor.recentReceipts().stream().filter(r -> r.id().equals(trip.id())).count());
    }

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

    private void tread(BlockPos feet) {
        sight.recordObserved(feet.down(), Blocks.NETHER_BRICKS.getDefaultState(), false);
        sight.recordObserved(feet, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(feet.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordTread(feet);
    }

    @Test void aDelayedOneBlockReturnUsesTheSameDiagonalLandingAsNavigation() throws Exception {
        String narrow = REACH.replace("\"count\":3", "\"count\":1");
        BlockPos landing = MARK.west().north();
        var repeat = attach("late", "s-1", 15, "stopped", narrow);
        for (String evidence : List.of("unvisited", "outside", "lost", "dry")) {
            var scenario = new EndBranchesTest();
            var visited = evidence.equals("outside") ? landing.up() : landing;
            if (!evidence.equals("unvisited")) scenario.tread(visited);
            scenario.sight.recordObserved(MARK, Blocks.STONE.getDefaultState(), false);
            scenario.permit(wire("s", 1, "", SURVEY, "null"), 4);
            scenario.active(scenario.dispatch(5));
            scenario.finish("partial", 40);
            scenario.permit(repeat, 220);
            if (evidence.equals("lost"))
                scenario.sight.recordObserved(visited.down(), Blocks.AIR.getDefaultState(), false);
            var next = scenario.dispatch(221);
            if (evidence.equals("dry")) {
                assertTrue(TaskRunner.atWaypoint(scenario.route, visited, MARK, 1.5, true));
                assertNotNull(next);
                assertEquals(MARK, next.pos(), "keep the model's waypoint");
                assertEquals(1, next.count());
            } else assertNull(next, evidence);
            assertNull(scenario.dispatch(222));
        }
    }

    @Test void aDistantReturnCanUseTheActualVisitedBankInsideTheRequestedRadius() throws Exception {
        BlockPos bank = MARK.south(2);
        // Flat terrain. A long supply trip loses the ordinary block cache
        // and the rolling window used for finding stairs.
        tread(bank);
        for (int i = 1; i < 520; i++) tread(bank.south(i));
        sight.trimOldMemory(bank.south(520), 2000);
        assertNull(sight.getObserved(MARK));
        permit(wire("s", 1, "", SURVEY, "[" + option("s", 1, "s-1", "success", REACH) + "]"), 4);
        active(dispatch(5));
        finish("completed", 20);
        Task returning = dispatch(21);
        assertNotNull(returning);
        assertEquals(MARK, returning.pos(), "the original destination and tolerance belong to the model");
        assertEquals(3, returning.count());
        assertNull(dispatch(22));
    }

    @Test void aReturnNeedsAVisitInsideTheRadiusAndTheBoundTreadMustStaySafe() throws Exception {
        for (String fault : List.of("too far", "unvisited", "lost support", "lava", "new tread")) {
            new EndBranchesTest().declineReturn(fault);
        }
    }

    private void declineReturn(String fault) throws Exception {
        BlockPos bank = MARK.south(2);
        if ("too far".equals(fault)) tread(MARK.south(4));
        else if ("unvisited".equals(fault)) {
            sight.recordObserved(bank.down(), Blocks.NETHER_BRICKS.getDefaultState(), false);
            sight.recordObserved(bank, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(bank.up(), Blocks.AIR.getDefaultState(), false);
        } else if (!"new tread".equals(fault)) tread(bank);
        permit(wire("s", 1, "", SURVEY, "[" + option("s", 1, "s-1", "success", REACH) + "]"), 4);
        active(dispatch(5));
        finish("completed", 20);
        if ("lost support".equals(fault)) sight.recordObserved(bank.down(), Blocks.AIR.getDefaultState(), false);
        if ("lava".equals(fault)) sight.recordObserved(bank.east(), Blocks.LAVA.getDefaultState(), false);
        if ("new tread".equals(fault)) tread(bank.west());
        assertNull(dispatch(21), fault);
        assertEquals("declined", report(SAFE).getAsJsonObject("lastBranch").get("result").getAsString());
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

    @Test void briefThreatAfterHuntOrPickupPreservesAnExplicitDepartureUntilSafe() throws Exception {
        var danger = new TravelHandoff(FEET, "", false, List.of(archer(18, 1, true)));
        for (String kind : List.of("hunt_entity", "collect_drops")) {
            for (String ending : List.of("safe", "withdrawn", "expired", "changed", "moved", "replaced")) {
                var test = new EndBranchesTest();
                test.mark();
                var parent = SURVEY.replace("explore", kind)
                    .replace("seek:upper level", kind.equals("hunt_entity") ? "blaze" : "blaze_rod");
                test.permit(wire("trip", 5, "", parent, "[" + option("trip", 1, "trip-1", "stopped", REACH) + "]"), 20);
                test.active(test.dispatch(21));
                test.finish("partial", 40);
                assertNull(test.actor.dispatchOrder(41, () -> danger));
                assertEquals("deferred", test.report(danger).getAsJsonObject("lastBranch").get("result").getAsString());
                assertFalse(test.actor.fieldWork.switchedSince(40));
                assertNull(test.actor.dispatchOrder(90, () -> danger));
                if (ending.equals("withdrawn")) test.permit(wire("clear", 90, "", "", "[]"), 92);
                if (ending.equals("changed")) test.sight.recordObserved(MARK, Blocks.LAVA.getDefaultState(), false);
                if (ending.equals("replaced")) test.permit(wire("new", 91, "", EAST, "null"), 99);
                int tick = ending.equals("expired") ? 201 : 145;
                var next = test.actor.dispatchOrder(tick, () -> ending.equals("moved")
                    ? new TravelHandoff(FEET.north(6), "", false, List.of()) : SAFE);
                if (ending.equals("safe")) {
                    assertEquals("trip-end-1", next.id());
                    assertEquals(145, test.actor.fieldWork.departureTick());
                } else if (ending.equals("replaced")) assertEquals("new-1", next.id());
                else assertNull(next, ending);
                assertNull(test.dispatch(250));
            }
        }
    }

    @Test void aSafeSiblingWinsOverATransientRefusalWithoutLendingItsAuthority() throws Exception {
        mark();
        var hunt = SURVEY.replace("explore", "hunt_entity").replace("seek:upper level", "blaze");
        permit(wire("trip", 5, "", hunt, "[" + option("trip", 1, "trip-1", "stopped", REACH)
            + "," + option("trip", 2, "trip-1", "stopped", EAST) + "]"), 20);
        active(dispatch(21));
        finish("partial", 40);
        var edge = new TravelHandoff(FEET, "", false, List.of(archer(40, 1, false)));
        assertEquals("trip-end-2", actor.dispatchOrder(41, () -> edge).id());
        assertNull(dispatch(42));
    }

    @Test void exhaustedOrUnsafeExitsLeaveTheSecondWitnessedReturnAvailable() throws Exception {
        String check = SURVEY.replace("upper level", "Nearby exits").replace("48", "8");
        String first = option("trip", 1, "trip-1", "stopped", check);
        String fallbacks = "[" + first + "," + option("trip", 2, "trip-1", "stopped", REACH) + "]";
        assertFalse(send(wire("trip", 1, "", SURVEY, fallbacks.replace("\"count\":8", "\"count\":64")), 2).accepted());
        mark();
        tread(FEET);
        for (String exit : List.of("none", "open", "lava")) {
            actor.resetForLife();
            if (!exit.equals("none")) tread(FEET.north());
            permit(wire("trip", 1, "", SURVEY, fallbacks), 4);
            active(dispatch(5));
            finish("partial", 40);
            if (exit.equals("lava")) sight.recordObserved(FEET.north(), Blocks.LAVA.getDefaultState(), false);
            var choices = report(SAFE).getAsJsonArray("onEnd");
            assertEquals(exit.equals("open"), choices.get(0).getAsJsonObject().get("eligible").getAsBoolean());
            assertTrue(choices.get(1).getAsJsonObject().get("eligible").getAsBoolean());
            var chosen = dispatch(41);
            assertEquals(exit.equals("open") ? "trip-end-1" : "trip-end-2", chosen.id());
            assertNull(dispatch(42));
        }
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

    @Test void anAlreadyWornChestplateReleasesTheNextOrderWithoutRetryingTheClick() throws Exception {
        var inv = new SimpleInventory(41);
        inv.setStack(38, Items.IRON_CHESTPLATE.getDefaultStack());
        String equip = SURVEY.replace("explore", "use_item").replace("seek:upper level", "iron_chestplate")
            .replace("48", "1");
        permit(wire("kit", 1, "", equip + "," + REACH.replace("false", "true"), "null"), 4);
        active(dispatch(5));
        assertTrue(actor.finishWornArmor(inv, Items.IRON_CHESTPLATE, 5));
        assertEquals("completed", actor.recentReceipts().getLast().outcome());
        assertEquals("kit-2", dispatch(6).id());
        assertNull(dispatch(7));
    }

    @Test void repeatingTheSurveyOnSuccessDoesNotVetoItsRouteOrItsBlockedAlternative() throws Exception {
        for (String outcome : List.of("completed", "blocked")) {
            actor.resetForLife();
            String options = "[" + option("p", 1, "p-2", "blocked", EAST) + ","
                + option("p", 2, "p-2", "success", SURVEY.replace("48", "32")) + "]";
            var plan = withEncounter(wire("p", 1, "", REACH + "," + SURVEY, options), "p-2");
            var result = send(plan, 4);
            assertTrue(result.accepted(), result.reason());
            assertTrue(result.reason().contains("repeating"));
            assertNotNull(actor.encounterState(4));
            var branches = report(SAFE).getAsJsonArray("onEnd");
            assertEquals(1, branches.size());
            assertEquals("blocked", branches.get(0).getAsJsonObject().get("when").getAsString());

            active(dispatch(5));
            assertEquals("p-1", actor.activeTask().id());
            finish("completed", 8);
            active(dispatch(9));
            assertEquals("p-2", actor.activeTask().id());
            finish(outcome, 20);
            if ("blocked".equals(outcome)) assertEquals("p-end-1", dispatch(21).id());
            assertNull(dispatch(22));
        }
    }

    @Test void aRepeatAloneCannotEraseExistingAlternativesOrHideAnInvalidParent() {
        permit(wire("s", 1, "", SURVEY, "[" + option("s", 1, "s-1", "blocked", EAST) + "]"), 4);
        assertFalse(send(attach("repeat", "s-1", 5, "success", SURVEY), 6).accepted());
        assertFalse(send(wire("p", 5, "s-1", REACH + "," + EAST,
            "[" + option("p", 1, "p-1", "success", REACH) + "]"), 7).accepted());
        assertEquals(List.of("s-1"), actor.queuedTasks().stream().map(Task::id).toList());
        assertEquals("blocked", report(SAFE).getAsJsonArray("onEnd").get(0).getAsJsonObject().get("when").getAsString());
        var accepted = send(wire("n", 5, "s-1", REACH,
            "[" + option("n", 1, "n-1", "blind", REACH) + "]"), 8);
        assertTrue(accepted.accepted());
        assertTrue(accepted.reason().contains("blind tunnel"));
        assertEquals(List.of("s-1", "n-1"), actor.queuedTasks().stream().map(Task::id).toList());
        assertTrue(report(SAFE).getAsJsonArray("onEnd").isEmpty());
    }

    @Test void aDuplicateEyeAtTheTailCannotVetoTheRequestedBoatOrGainANewThrowBudget() throws Exception {
        String eye = SURVEY.replace("explore", "eye").replace("seek:upper level", "search:12").replace("48","6");
        String boat = SURVEY.replace("explore", "craft").replace("seek:upper level", "oak_boat").replace("48","1");
        permit(wire("s", 1, "", eye, "null"), 4);
        active(dispatch(5));
        String revised = wire("r", 6, "s-1", boat + "," + EAST + "," + eye,
            "[" + option("r", 1, "r-3", "blocked", REACH) + "]")
            .replace("\"replaceQueue\":false", "\"replaceQueue\":true");
        var admitted = send(revised, 10);
        assertTrue(admitted.accepted(), admitted.reason());
        assertEquals("blocked", admitted.dispositions().get(2).status());
        assertEquals("oak_boat", dispatch(11).target());
        assertEquals("seek:east passage", dispatch(12).target());
        assertNull(dispatch(13), "never repeat the Eye payment or transfer its fallback onto another job");
        assertTrue(report(SAFE).getAsJsonArray("onEnd").isEmpty());
    }

    @Test void anEquivalentOrdinalInThisSubmissionBindsToThePhysicalJobOnce() throws Exception {
        permit(wire("s", 1, "", SURVEY, "null"), 4);
        active(dispatch(5));
        permit(wire("alias", 6, "s-1", SURVEY, "[" + option("alias", 1, "alias-1", "blind", EAST) + "]"), 7);
        assertEquals("s-1", report(SAFE).getAsJsonArray("onEnd").get(0).getAsJsonObject().get("job").getAsString());
        finish("blind", 10);
        assertEquals("alias-end-1", dispatch(11).id());
        assertNull(dispatch(12));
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
