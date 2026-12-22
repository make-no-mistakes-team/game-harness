package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskReceipt;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static io.gameharness.survival.FieldWork.When.*;
import static org.junit.jupiter.api.Assertions.*;

final class SearchReserveTest {
    private static final String WIRE = """
        {"run":"current","v":2,"basisLife":2,"basisVisit":4,"basisDimension":"minecraft:overworld",
         "basisTick":40,"basisWorkIds":["old"],"planId":"reserve","tasks":[],"replaceQueue":false,
         "goalComplete":false,"fieldWork":[{"when":"if_partial","kind":"explore","target":"seek:another pass",
         "count":48,"after":"old"}]}
        """;

    private final OrderLedger orders = new OrderLedger();
    private final FieldWork fields = new FieldWork();
    private final ArrayDeque<Task> queue = new ArrayDeque<>();
    private final List<TaskReceipt> receipts = new ArrayList<>();
    private final Task search = new Task("old", EXPLORE_CAVE, "iron", 16, null, true, "model");
    private final Task onward = new Task("new", NAVIGATE, "camp", 2, BlockPos.ORIGIN, true, "model");
    private final FieldWork.Rule branch = StrategistBridge.parsePlan(WIRE, "current").fieldWork().getFirst();

    private void start() {
        var change = orders.admit(null, false, queue, List.of(search), true, Set.of(), 10, 20, t -> false, receipts::add);
        assertTrue(change.admission().accepted());
        assertSame(search, queue.removeFirst());
    }

    private void finish(Task work, String result) {
        var physical = orders.finish(work, queue, result, "observation", 100, t -> false, receipts::add);
        if (physical != null) fields.finish(work, physical.outcome());
        fields.reconcile(orders);
    }

    @Test void appendingAnExhaustedVeinDoesNotSupplyAFollowOn() {
        start();
        var vein = new Task("field", MINE_ORE, "iron", 5, null, true, "field");
        var retry = new Task("retry", MINE_ORE, "iron", 5, null, true, "model");
        finish(vein, "partial");
        finish(search, "partial");
        var reply = orders.admit(null, false, queue, List.of(retry), false, Set.of("old"),
            40, 105, t -> false, receipts::add).admission();
        assertTrue(reply.accepted());
        assertEquals("blocked", reply.dispositions().getFirst().status());
        assertFalse(reply.addsOrders());
        assertTrue(fields.reserve("reserve", branch, 40, orders));
        assertEquals("reserve-field-1", choose(true).id());
    }

    private Task choose(boolean idle) {
        return fields.choose(idle, true, BlockPos.ORIGIN, 105, t -> false, t -> t);
    }

    @Test void aTunnelReserveKeepsItsBearingEvenAfterLookingBackToDiscardRubble() {
        var wire = WIRE.replace("another pass", "underground:continue").replace("\"after\":", "\"bearing\":270,\"after\":");
        var rule = StrategistBridge.parsePlan(wire, "current").fieldWork().getFirst();
        start();
        assertTrue(fields.reserve("new", rule, 40, orders));
        assertEquals(270, fields.summary().get(0).getAsJsonObject().get("bearing").getAsInt());
        finish(search, "partial");
        var feet = new BlockPos(-27, 62, 12);
        var task = fields.choose(true, true, feet, 106, t -> false, t -> t);
        var pos = net.minecraft.util.math.Vec3d.ofBottomCenter(feet);
        var tunnel = new CaveJourney();
        assertTrue(tunnel.admit(task, pos, true, true));
        tunnel.observe(pos, "example", Math.PI / 2, 107);
        assertEquals(270, tunnel.snapshot().bearingDegrees());
        assertEquals(62, tunnel.level());
        assertNull(choose(true));
        assertNull(branch.heading(feet));
    }

    @Test void onlyAPhysicalPartialCanStartTheFallbackAndOnlyOnce() {
        for (boolean late : List.of(false, true)) {
            orders.clear();
            fields.clear();
            start();
            if (!late) {
                assertTrue(fields.reserve("reserve", branch, 40, orders));
                assertNull(choose(true));
            }
            finish(search, "partial");
            assertEquals("partial", receipts.getLast().outcome());
            if (late) {
                assertFalse(fields.reserve("too-late", branch, 100, orders));
                assertTrue(fields.reserve("reserve", branch, 40, orders));
            }
            assertNull(choose(false));
            assertEquals("old", fields.summary().get(0).getAsJsonObject().get("after").getAsString());
            Task reserve = choose(true);
            assertEquals("reserve-field-1", reserve.id());
            assertEquals("seek:another pass", reserve.target());
            assertEquals(48, reserve.count());
            assertNull(choose(true));
            assertFalse(fields.reserve("repeat", branch, 40, orders));
        }
    }

    @Test void aReturnUsesTheOpeningAtDispatchAndExpiresIfNoLongerUseful() {
        var back = StrategistBridge.parsePlan(WIRE.replace("explore", "navigate")
            .replace("seek:another pass", "last_opening").replace("48", "2"), "current").fieldWork().getFirst();
        for (boolean open : List.of(false, true)) {
            orders.clear();
            fields.clear();
            start();
            assertTrue(fields.reserve("return", back, 40, orders));
            assertNull(choose(true));
            finish(search, "partial");
            BlockPos view = BlockPos.ORIGIN.east(15);
            var work = fields.choose(true, true, BlockPos.ORIGIN, 105, t -> false, t -> open
                ? new Task(t.id(), t.kind(), t.target(), t.count(), view, t.safeMode(), t.source()) : null);
            if (open) assertEquals(view, work.pos());
            else assertNull(work);
            assertNull(choose(true));
            assertFalse(fields.pending());
        }
    }

    @Test void aDetourAndSuccessfulResumptionCannotTriggerThePartialBranch() {
        start();
        fields.accept("near", false, List.of(new FieldWork.Rule(NEARBY, MINE_ORE, "iron", 5)));
        assertTrue(fields.reserve("reserve", branch, 40, orders));
        Task deposit = choose(false);
        assertEquals("near-field-1", deposit.id());
        queue.addFirst(search);
        fields.interrupted(search, deposit);
        finish(search, "partial");
        assertEquals("interrupted", receipts.getLast().outcome());
        assertNull(choose(true));
        finish(deposit, "completed");
        assertTrue(fields.filledSearch(queue.removeFirst()));
        finish(search, "completed");
        assertFalse(fields.pending());
        assertFalse(fields.reserve("late", branch, 40, orders));
    }

    @Test void aPickRepairDoesNotEndAnAuthorizedOreDetour() {
        start();
        fields.accept("near", false, List.of(new FieldWork.Rule(NEARBY, MINE_ORE, "iron", 5)));
        assertTrue(fields.reserve("reserve", branch, 40, orders));
        Task ore = choose(false);
        queue.addFirst(search);
        fields.interrupted(search, ore);
        finish(search, "replaced");
        queue.addFirst(ore);
        queue.addFirst(new Task("pick", CRAFT, "stone_pickaxe", 1, null, true, "local"));
        finish(ore, "partial");
        assertEquals("interrupted", receipts.getLast().outcome());
        assertFalse(fields.filledSearch(search));
        finish(queue.removeFirst(), "completed");
        finish(queue.removeFirst(), "completed");
        assertTrue(fields.filledSearch(queue.removeFirst()));
        finish(search, "completed");
        assertNull(choose(true));
        assertFalse(fields.pending());
    }

    @Test void anEmergencyMealPreservesTheSameAuthorizedTripAndItsLimit() throws ReflectiveOperationException {
        var actor = actor();
        var guard = actor.fieldWork;
        var iron = new FieldWork.Rule(NEARBY, MINE_ORE, "iron", 5);
        guard.accept("near", false, List.of(iron));
        assertTrue(actor.applyModelPlan(List.of(search), false, true, null, 10, 20).accepted());
        var deposit = guard.choose(false, true, BlockPos.ORIGIN, 40, t -> false, t -> t);
        guard.interrupted(search, deposit);
        var current = TaskRunner.class.getDeclaredField("active");
        current.setAccessible(true);
        current.set(actor, deposit);
        actor.pauseForMeal(50);
        assertEquals("interrupted", actor.recentReceipts().getLast().outcome());
        assertEquals(List.of(deposit, search), actor.queuedTasks());
        assertSame(deposit, actor.queuedTasks().getFirst());
        assertFalse(guard.pending());
        assertFalse(guard.beyondReach(deposit, BlockPos.ORIGIN, 639));
        assertTrue(guard.beyondReach(deposit, BlockPos.ORIGIN, 640));
        assertTrue(guard.beyondReach(deposit, BlockPos.ORIGIN.east(25), 90));
        guard.finish(deposit, "completed");
        assertTrue(guard.filledSearch(search));
    }

    @Test void aNewSightingCanInterruptTheFallbackWithoutRearmingIt() {
        start();
        fields.accept("near", false, List.of(new FieldWork.Rule(NEARBY, MINE_ORE, "iron", 5)));
        assertTrue(fields.reserve("reserve", branch, 40, orders));
        finish(search, "partial");
        Task fallback = fields.choose(true, true, BlockPos.ORIGIN, 105, t -> false, t -> null);
        assertEquals(EXPLORE, fallback.kind());
        assertTrue(FieldWork.travel(fallback));
        Task vein = choose(false);
        assertEquals(MINE_ORE, vein.kind());
        queue.addFirst(fallback);
        finish(fallback, "replaced");
        finish(vein, "completed");
        assertSame(fallback, queue.removeFirst());
        finish(fallback, "completed");
        assertNull(choose(true));
    }

    @Test void supersessionAndLateSettlementDoNotTurnIntoAContinuation() {
        start();
        assertTrue(fields.reserve("reserve", branch, 40, orders));
        var change = orders.admit(search, false, queue, List.of(onward), true, Set.of("old"),
            40, 60, t -> false, receipts::add);
        assertTrue(change.replacing());
        fields.accept("new", true, null);
        finish(search, "partial");
        assertFalse(fields.reserve("late", branch, 40, orders));
        assertNull(choose(true));
        assertSame(onward, queue.getFirst());
    }

    @Test void aFailureOrVoluntaryCancellationCannotFireTheBranch() {
        for (String outcome : List.of("failed", "timeout", "blocked", "replaced", "completed")) {
            orders.clear();
            fields.clear();
            start();
            assertTrue(fields.reserve("reserve", branch, 40, orders));
            finish(search, outcome);
            assertFalse(fields.pending());
            assertNull(choose(true));
            assertFalse(fields.reserve("late", branch, 40, orders));
        }
    }

    @Test void aDependentTailIsNeverDisplacedAndAliasesCannotProvideTheWitness() {
        Task child = new Task("child", CRAFT, "shield", 1, null, true, "model", "old");
        orders.admit(null, false, queue, List.of(search, child), true, Set.of(), 10, 20, t -> false, receipts::add);
        assertFalse(fields.reserve("reserve", branch, 40, orders));
        finish(queue.removeFirst(), "partial");
        assertFalse(fields.reserve("late", branch, 40, orders));
        assertSame(child, queue.getFirst());
        Task alias = new Task("alias", EXPLORE_CAVE, "iron", 16, null, true, "model");
        orders.admit(null, false, queue, List.of(search, alias), true, null, 110, 120, t -> false, receipts::add);
        var wrong = new FieldWork.Rule(IF_PARTIAL, EXPLORE, "seek:a second path", 30, "alias");
        assertFalse(fields.reserve("wrong", wrong, 120, orders));
    }

    private static TaskRunner actor() {
        var gui = new GuiHands(null);
        return new TaskRunner(null, null, null, new Pathfinder(), new RouteExecutor(null, null, null),
            gui, new SurvivalReflexes(null, null, null, gui, null), null, null, null, "custom");
    }

    @Test void appendingTheSamePhysicalSearchKeepsItsConditionalFallback() throws ReflectiveOperationException {
        var actor = actor();
        assertTrue(actor.applyModelPlan(List.of(search), false, true, null, 10, 20).accepted());
        var proposal = StrategistBridge.parsePlan(WIRE, "current");
        assertTrue(proposal.admit(actor, 2, "minecraft:overworld", 4, 60).accepted());
        String alias = """
            {"run":"current","v":2,"basisLife":2,"basisVisit":4,"basisDimension":"minecraft:overworld",
             "basisTick":65,"basisWorkIds":["old"],"planId":"alias","replaceQueue":false,"fieldWork":null,
             "goalComplete":false,"tasks":[{"kind":"explore_cave","target":"iron","count":16,
             "x":null,"y":null,"z":null,"dependsOnPrevious":false}]}
            """;
        var reply = StrategistBridge.parsePlan(alias, "current").admit(actor, 2, "minecraft:overworld", 4, 70);
        assertTrue(reply.accepted());
        assertEquals("retained", reply.dispositions().getFirst().status());
        assertEquals(List.of(search), actor.queuedTasks());
        assertTrue(actor.fieldWork.pending());
        var jobs = TaskRunner.class.getDeclaredField("queue");
        var active = TaskRunner.class.getDeclaredField("active");
        var end = TaskRunner.class.getDeclaredMethod("finishActive", String.class, String.class, int.class);
        jobs.setAccessible(true);
        active.setAccessible(true);
        end.setAccessible(true);
        active.set(actor, ((java.util.Deque<?>) jobs.get(actor)).removeFirst());
        end.invoke(actor, "partial", "no safe opening", 100);
        Task alternative = actor.fieldWork.choose(true, true, BlockPos.ORIGIN, 101, t -> false, t -> t);
        assertNotNull(alternative);
        assertEquals("reserve-field-1", alternative.id());
        assertFalse(actor.fieldWork.pending());
        active.set(actor, alternative);
        String idle = """
            {"run":"current","v":2,"basisLife":2,"basisVisit":4,"basisDimension":"minecraft:overworld",
             "basisTick":65,"basisWorkIds":["old"],"planId":"landing","replaceQueue":false,
             "goalComplete":false,"appendIdle":true,"tasks":[],
             "fieldWork":[{"when":"idle","kind":"explore","target":"seek:distant valley","count":160}]}
            """;
        var stale = StrategistBridge.parsePlan(idle, "current");
        assertEquals("", stale.invalid());
        assertFalse(stale.admit(actor, 2, "minecraft:overworld", 4, 102).accepted());
        assertFalse(actor.fieldWork.pending());
        var supplement = StrategistBridge.parsePlan(idle.replace("65", "101"), "current");
        assertTrue(supplement.admit(actor, 2, "minecraft:overworld", 4, 102).accepted());
        assertTrue(actor.fieldWork.pending());
        String hunt = alias.replace("explore_cave", "hunt_entity").replace("iron", "blaze")
            .replace("alias", "follow");
        var old = StrategistBridge.parsePlan(hunt, "current").admit(actor, 2, "minecraft:overworld", 4, 102);
        assertFalse(old.accepted());
        assertTrue(actor.queuedTasks().isEmpty());
        var fresh = StrategistBridge.parsePlan(hunt.replace("65", "101").replace("follow", "fresh"), "current")
            .admit(actor, 2, "minecraft:overworld", 4, 103);
        assertTrue(fresh.accepted());
        assertEquals(HUNT_ENTITY, actor.queuedTasks().getFirst().kind());
    }

    @Test void explicitClearRetiresAConditionalPlanEvenWhileItsSearchIsStillLive() {
        var actor = actor();
        actor.applyModelPlan(List.of(search), false, true, null, 10, 20);
        var proposal = StrategistBridge.parsePlan(WIRE, "current");
        assertTrue(proposal.admit(actor, 2, "minecraft:overworld", 4, 60).accepted());
        var clear = StrategistBridge.parsePlan(WIRE.substring(0, WIRE.indexOf("\"fieldWork\""))
            .replace("reserve", "clear") + "\"fieldWork\":[]}", "current");
        assertTrue(clear.admit(actor, 2, "minecraft:overworld", 4, 70).accepted());
        assertFalse(actor.fieldWork.pending());
        assertFalse(proposal.admit(actor, 2, "minecraft:overworld", 4, 80).accepted());
        assertFalse(actor.fieldWork.pending());
        assertEquals(List.of(search), actor.queuedTasks());
        var fresh = StrategistBridge.parsePlan(WIRE.replace("reserve", "fresh").replace("40", "75"), "current");
        assertTrue(fresh.admit(actor, 2, "minecraft:overworld", 4, 90).accepted());
    }

    @Test void admissionRequiresAnExactSearchOnTheSameVisitAndNeverOverwritesExistingRulesOnFailure() {
        var actor = actor();
        actor.fieldWork.accept("near", true, List.of(new FieldWork.Rule(NEARBY, MINE_ORE, "coal", 4)));
        var proposal = StrategistBridge.parsePlan(WIRE, "current");
        assertEquals("", proposal.invalid());
        assertFalse(proposal.admit(actor, 2, "minecraft:overworld", 4, 100).accepted());
        actor.applyModelPlan(List.of(search), false, true, null, 10, 20);
        for (String bad : List.of(WIRE.replace("old", "other"), WIRE.replace("seek:another pass", "surface"),
                WIRE.replace("48", "0"), WIRE.replace("if_partial", "idle"), WIRE.replace("explore", "cast_portal"),
                WIRE.replace("\"basisWorkIds\":[\"old\"]", "\"basisWorkIds\":[]"))) {
            assertFalse(StrategistBridge.parsePlan(bad, "current").admit(actor, 2, "minecraft:overworld", 4, 100).accepted());
        }
        assertFalse(proposal.admit(actor, 3, "minecraft:overworld", 4, 100).accepted());
        assertFalse(proposal.admit(actor, 2, "minecraft:overworld", 6, 100).accepted());
        assertEquals(1, actor.fieldWork.summary().size());
        assertTrue(proposal.admit(actor, 2, "minecraft:overworld", 4, 100).accepted());
        assertEquals(2, actor.fieldWork.summary().size());
        assertEquals(List.of(search), actor.queuedTasks());
        assertTrue(actor.applyModelPlan(List.of(onward), false, true, null, 101, 110).accepted());
        assertEquals(1, actor.fieldWork.summary().size());
        assertEquals(List.of(search, onward), actor.queuedTasks());
        actor.resetForLife();
        assertFalse(actor.fieldWork.pending());
        assertFalse(proposal.admit(actor, 3, "minecraft:overworld", 4, 111).accepted());
    }
}
