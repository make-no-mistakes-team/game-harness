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
}
