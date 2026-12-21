package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class StrategistBridgeTest {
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
        var gui = new GuiHands(null);
        var reflexes = new SurvivalReflexes(null, null, null, gui, null);
        var actor = new TaskRunner(null, null, null, new Pathfinder(), new RouteExecutor(null, null, null),
            gui, reflexes, null, null, null, "custom");
        var result = plan.admit(actor, 2, "minecraft:overworld", 4, 41);
        assertTrue(result.accepted(), result.reason());
        assertEquals(2, actor.queuedTasks().size());
        var live = StrategistBridge.dispositions(actor.liveOrders());
        assertEquals("rev-2", live.get(1).getAsJsonObject().get("id").getAsString());
        assertEquals("rev-1", live.get(1).getAsJsonObject().get("workId").getAsString());
        assertFalse(actor.isSafeExcavationMode());
    }

    @Test void aChatTaskInvalidatesPendingPlansWithoutLosingVisitAdmission() {
        var baseline = StrategistBridge.parsePlan(PROPOSAL, "current");
        assertEquals(0, baseline.workRevision());
        assertFalse(baseline.admit(null, 2, "minecraft:overworld", 4, 41, 1).accepted());
        var current = StrategistBridge.parsePlan(PROPOSAL.replace("\"basisLife\":2", "\"workRevision\":3,\"basisLife\":2"), "current");
        assertEquals(3, current.workRevision());
        assertFalse(current.admit(null, 2, "minecraft:overworld", 4, 41, 4).accepted());
        assertFalse(current.admit(null, 2, "minecraft:overworld", 5, 41, 3).accepted());
        var gui = new GuiHands(null);
        var reflexes = new SurvivalReflexes(null, null, null, gui, null);
        var actor = new TaskRunner(null, null, null, new Pathfinder(), new RouteExecutor(null, null, null),
            gui, reflexes, null, null, null, "custom");
        assertTrue(current.admit(actor, 2, "minecraft:overworld", 4, 41, 3).accepted());
        assertEquals(2, actor.queuedTasks().size());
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
        var gui = new GuiHands(null);
        var actor = new TaskRunner(null, null, null, new Pathfinder(), new RouteExecutor(null, null, null),
            gui, new SurvivalReflexes(null, null, null, gui, null), null, null, null, "custom");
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
