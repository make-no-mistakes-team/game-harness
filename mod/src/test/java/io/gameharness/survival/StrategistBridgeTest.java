package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

class StrategistBridgeTest {
    private static final String LANDING = """
        {"v":2,"run":"current","planId":"landing","basisLife":2,"basisVisit":4,"basisTick":40,
         "basisDimension":"minecraft:overworld","basisWorkIds":["old"],"replaceQueue":false,
         "goalComplete":false,"appendIdle":true,"tasks":[],
         "fieldWork":[{"when":"idle","kind":"gather_food","target":"food","count":5}]}
        """;

    private static TaskRunner actor() {
        var gui = new GuiHands(null);
        var reflexes = new SurvivalReflexes(null, null, null, gui, null);
        return new TaskRunner(null, null, null, new Pathfinder(), new RouteExecutor(null, null, null),
            gui, reflexes, null, null, null, "custom");
    }

    @Test void anActiveFurnaceIsNotAGrantForAnotherTrip() throws ReflectiveOperationException {
        var actor = actor();
        var loaded = TaskRunner.class.getDeclaredField("smeltLoaded");
        var due = TaskRunner.class.getDeclaredField("smeltReadyTick");
        loaded.setAccessible(true);
        due.setAccessible(true);
        loaded.setBoolean(actor, true);
        due.setInt(actor, 700);
        assertTrue(actor.mayLeaveBatch(100, 140));
        assertFalse(actor.mayLeaveBatch(560, 140));
        assertFalse(actor.mayLeaveBatch(600, 100));
        var smelt = new TaskRunner.Task("cook", TaskRunner.TaskKind.SMELT, "raw_iron", 3, null, true, "model");
        assertTrue(actor.applyModelPlan(List.of(smelt), false, true, null, 70, 90).accepted());
        assertTrue(actor.isModelControlled());
        assertFalse(actor.mayLeaveBatch(100, 140), "no new wood or rock cuts");
        assertFalse(actor.mayLeaveBatch(100, 100), "no chase after another drop");
        assertEquals(600, actor.activeSmeltRemainingTicks(100));
        assertEquals(0, actor.activeSmeltRemainingTicks(700));
    }

    @Test void delayedLandingAddsOnlyNewIdleWorkAndPreservesTheArrivalCheck() {
        var actor = actor();
        var fields = actor.fieldWork;
        var ore = new FieldWork.Rule(FieldWork.When.NEARBY, TaskRunner.TaskKind.MINE_ORE, "iron", 3);
        var wood = new FieldWork.Rule(FieldWork.When.NEARBY, TaskRunner.TaskKind.GATHER_WOOD, "logs", 4);
        fields.accept("old", true, List.of(ore, wood));
        var route = new TaskRunner.Task("old", TaskRunner.TaskKind.NAVIGATE, "ridge", 2, BlockPos.ORIGIN, true, "model");
        var first = fields.choose(false, true, BlockPos.ORIGIN, 50, task -> false, task -> task);
        assertEquals("old-field-1", first.id());
        fields.finish(first, "completed");
        fields.finish(route, "completed");
        var repeat = StrategistBridge.parsePlan(LANDING.replace("gather_food", "mine_ore")
            .replace("\"food\"", "\"iron\"").replace("\"count\":5", "\"count\":3"), "current");
        assertEquals("", repeat.invalid());
        assertFalse(repeat.admit(actor, 2, "minecraft:overworld", 4, 60).accepted(),
            "changing a consumed opportunity to idle cannot renew the same result during inference");
        var plan = StrategistBridge.parsePlan(LANDING, "current");
        assertEquals("", plan.invalid());
        assertFalse(plan.admit(actor, 3, "minecraft:overworld", 4, 60).accepted());
        assertFalse(plan.admit(actor, 2, "minecraft:overworld", 6, 60).accepted());
        assertEquals(1, fields.summary().size());
        assertTrue(plan.admit(actor, 2, "minecraft:overworld", 4, 60).accepted());
        assertEquals(2, fields.summary().size());
        assertTrue(fields.takeArrival());
        var second = fields.choose(false, true, BlockPos.ORIGIN, 61, task -> false, task -> task);
        assertEquals("old-field-2", second.id());
        assertNull(fields.choose(false, true, BlockPos.ORIGIN, 62, task -> false, task -> task));
        var landing = fields.choose(true, true, BlockPos.ORIGIN, 63, task -> false, task -> task);
        assertEquals("landing-field-1", landing.id());
        assertEquals(TaskRunner.TaskKind.GATHER_FOOD, landing.kind());
        assertFalse(fields.pending());
        assertFalse(plan.admit(actor, 2, "minecraft:overworld", 4, 65).accepted());
        assertFalse(fields.pending(), "a late copy cannot rearm a consumed option");
    }

    @Test void aDelayedOrdinaryListCannotSpendAConsumedGrantTwice() {
        var actor = actor();
        var fields = actor.fieldWork;
        var iron = new FieldWork.Rule(FieldWork.When.NEARBY, TaskRunner.TaskKind.MINE_ORE, "iron", 3);
        var flint = new FieldWork.Rule(FieldWork.When.NEARBY, TaskRunner.TaskKind.GATHER_FLINT, "flint", 1);
        fields.accept("old", true, List.of(iron, flint));
        var issued = fields.choose(false, true, BlockPos.ORIGIN, 50, task -> false, task -> task);
        fields.finish(issued, "completed");
        String decision = LANDING.replace("\"appendIdle\":true", "\"appendIdle\":false")
            .replace("gather_food", "mine_ore").replace("\"food\"", "\"iron\"").replace("\"count\":5", "\"count\":3")
            .replace("\"tasks\":[]", """
                "tasks":[{"kind":"craft","target":"stick","count":4,"x":null,"y":null,"z":null,"dependsOnPrevious":false}]
                """);
        for (boolean replacing : List.of(false, true)) {
            var stale = StrategistBridge.parsePlan(decision.replace("\"replaceQueue\":false",
                "\"replaceQueue\":" + replacing), "current");
            assertEquals("", stale.invalid());
            assertFalse(stale.admit(actor, 2, "minecraft:overworld", 4, 60).accepted());
            assertTrue(actor.queuedTasks().isEmpty());
            assertEquals("old-field-2", fields.summary().get(0).getAsJsonObject().get("id").getAsString());
        }
        // The client publishes the state after dispatch. The first state
        // that shows the permission spent is tick 50 itself.
        var fresh = StrategistBridge.parsePlan(decision.replace("\"basisTick\":40", "\"basisTick\":50"), "current");
        assertTrue(fresh.admit(actor, 2, "minecraft:overworld", 4, 61).accepted());
        assertEquals(1, actor.queuedTasks().size());
        assertEquals("landing-field-1", fields.choose(true, true, BlockPos.ORIGIN, 62, t -> false, t -> t).id());
        assertFalse(fields.pending());
    }

    @Test void landingFailureIsAtomicAndOrdinaryClearAndReplacementStillWork() {
        var actor = actor();
        var fields = actor.fieldWork;
        fields.accept("old", true, List.of(
            new FieldWork.Rule(FieldWork.When.NEARBY, TaskRunner.TaskKind.MINE_ORE, "iron", 5),
            new FieldWork.Rule(FieldWork.When.NEARBY, TaskRunner.TaskKind.GATHER_FLINT, "flint", 1),
            new FieldWork.Rule(FieldWork.When.NEARBY, TaskRunner.TaskKind.GATHER_WOOD, "logs", 3)));
        var full = StrategistBridge.parsePlan(LANDING.replace("\"tasks\":[]", """
            "tasks":[{"kind":"craft","target":"stick","count":4,"x":null,"y":null,"z":null,"dependsOnPrevious":false}]
            """), "current");
        assertEquals("", full.invalid());
        assertFalse(full.admit(actor, 2, "minecraft:overworld", 4, 55).accepted());
        assertTrue(actor.queuedTasks().isEmpty());
        assertEquals(3, fields.summary().size());
        for (String invalid : List.of(LANDING.replace("idle", "nearby"),
                LANDING.replace("\"appendIdle\":true", "\"appendIdle\":1"),
                LANDING.replace("\"appendIdle\":true", "\"appendIdle\":true,\"combatStance\":\"fight\""),
                LANDING.replace("\"replaceQueue\":false", "\"replaceQueue\":true"))) {
            assertFalse(StrategistBridge.parsePlan(invalid, "current").admit(actor, 2, "minecraft:overworld", 4, 56).accepted());
            assertEquals(3, fields.summary().size());
        }
        String replace = LANDING.replace("\"appendIdle\":true", "\"appendIdle\":false");
        assertTrue(StrategistBridge.parsePlan(replace, "current").admit(actor, 2, "minecraft:overworld", 4, 57).accepted());
        assertEquals(1, fields.summary().size());
        String clear = replace.substring(0, replace.indexOf("\"fieldWork\"")) + "\"fieldWork\":[]}";
        assertTrue(StrategistBridge.parsePlan(clear, "current").admit(actor, 2, "minecraft:overworld", 4, 58).accepted());
        assertFalse(fields.pending());
    }

    private static final String PROPOSAL = """
        {"v":2,"run":"current","planId":"rev","basisLife":2,"basisVisit":4,"basisTick":40,
         "basisDimension":"minecraft:overworld","basisWorkIds":["old","shared"],
         "replaceQueue":true,"goalComplete":false,"excavationMode":"fast","combatStance":"auto",
         "tasks":[
           {"kind":"mine_ore","target":"iron","count":3,"x":null,"y":null,"z":null,"dependsOnPrevious":false},
           {"kind":"mine_ore","target":"iron","count":3,"x":null,"y":null,"z":null,"dependsOnPrevious":false},
           {"kind":"smelt","target":"iron_ingot","count":3,"x":null,"y":null,"z":null,"dependsOnPrevious":true}
         ]}
        """;

    @Test void bindsAliasesToThePhysicalWorkAndKeepsTheOriginalOrdinal() {
        var plan = StrategistBridge.parsePlan(PROPOSAL, "current");
        assertEquals("", plan.invalid());
        assertEquals(Set.of("old", "shared"), plan.basisWorkIds());
        assertEquals("rev-2", plan.tasks().get(2).prerequisite());
        var actor = actor();
        var result = plan.admit(actor, 2, "minecraft:overworld", 4, 41);
        assertTrue(result.accepted(), result.reason());
        assertEquals(2, actor.queuedTasks().size());
        var live = StrategistBridge.dispositions(actor.liveOrders());
        assertEquals("rev-2", live.get(1).getAsJsonObject().get("id").getAsString());
        assertEquals("rev-1", live.get(1).getAsJsonObject().get("workId").getAsString());
        assertFalse(actor.isSafeExcavationMode());
    }

    @Test void noAcceptedPrefixFromAnotherVisitOrAMalformedTask() {
        assertNull(StrategistBridge.parsePlan(PROPOSAL, "other"));
        var plan = StrategistBridge.parsePlan(PROPOSAL, "current");
        var refusal = plan.admit(null, 2, "minecraft:overworld", 6, 44);
        assertFalse(refusal.accepted());
        assertEquals(3, refusal.dispositions().size());
        assertFalse(plan.admit(null, 2, "minecraft:overworld", 4, 39).accepted());
        for (String invalid : List.of(PROPOSAL.replace("smelt", "unknown"),
                PROPOSAL.replaceFirst("false}", "true}"), PROPOSAL.replace("3,", "3.1,"),
                PROPOSAL.replaceFirst("\"x\":null", "\"x\":2"), PROPOSAL.replace("basisVisit", "visit"))) {
            var bad = StrategistBridge.parsePlan(invalid, "current");
            assertFalse(bad.invalid().isEmpty());
            assertTrue(bad.tasks().isEmpty());
            assertFalse(bad.admit(null, 2, "minecraft:overworld", 4, 50).accepted());
        }
    }

    @Test void fieldAlternativesAreAtomicWithAdmissionAndExpireOnReset() {
        var rule = """
            "fieldWork":[{"when":"nearby","kind":"mine_ore","target":"iron","count":5}],
            """;
        String raw = PROPOSAL.replace("\"tasks\":", rule + "\"tasks\":");
        var actor = actor();
        var decision = StrategistBridge.parsePlan(raw, "current");
        assertFalse(decision.admit(actor, 2, "minecraft:overworld", 5, 41).accepted());
        assertFalse(actor.fieldWork.pending());
        assertFalse(StrategistBridge.parsePlan(raw.replace("nearby", "now"), "current")
            .admit(actor, 2, "minecraft:overworld", 4, 41).accepted());
        assertTrue(actor.queuedTasks().isEmpty());
        assertTrue(decision.admit(actor, 2, "minecraft:overworld", 4, 41).accepted());
        assertEquals(1, actor.fieldWork.summary().size());
        actor.resetForLife();
        assertFalse(actor.fieldWork.pending());
        assertTrue(actor.recentReceipts().isEmpty());
    }

    @Test void oneClearanceRequiresOnePositionAndAUnitCount() {
        String clear = PROPOSAL.replace("mine_ore", "clear_block").replace("iron\"", "deepslate\"");
        assertFalse(StrategistBridge.parsePlan(clear, "current").invalid().isEmpty());
        clear = clear.replace("\"x\":null,\"y\":null,\"z\":null", "\"x\":2,\"y\":67,\"z\":1");
        assertFalse(StrategistBridge.parsePlan(clear, "current").invalid().isEmpty());
        assertTrue(StrategistBridge.parsePlan(clear.replace("\"count\":3", "\"count\":1"), "current").invalid().isEmpty());
    }
}
