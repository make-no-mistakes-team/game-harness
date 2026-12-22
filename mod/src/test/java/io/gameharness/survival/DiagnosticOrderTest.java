package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class DiagnosticOrderTest {
    private static final String CAST = """
        {"kind":"cast_portal","target":"shore","count":1,"x":null,"y":null,"z":null,"dependsOnPrevious":false}
        """;

    private static TaskRunner actor(String goal) {
        var gui = new GuiHands(null);
        return new TaskRunner(null, null, null, new Pathfinder(), new RouteExecutor(null, null, null),
            gui, new SurvivalReflexes(null, null, null, gui, null), null, null, null, goal);
    }

    private static StrategistBridge.IncomingPlan plan(String id, String orders, String extra) {
        return StrategistBridge.parsePlan("""
            {"v":2,"run":"fixture","planId":"%s","basisLife":2,"basisVisit":4,"basisTick":40,
             "basisDimension":"minecraft:overworld","basisWorkIds":[],"replaceQueue":%s,
             "excavationMode":"safe_staircase","combatStance":"auto","goalComplete":false,
             %s"tasks":[%s]}
            """.formatted(id, !orders.isEmpty(), extra, orders), "fixture");
    }

    private static boolean admit(TaskRunner actor, StrategistBridge.IncomingPlan order) {
        assertEquals("", order.invalid());
        return order.admit(actor, 2, "minecraft:overworld", 4, 50).accepted();
    }

    @Test void noMilestoneOrLateReplyCanGrantPreparedWorkInAnOrdinaryLaunch() {
        for (String goal : List.of("wooden_pickaxe", "stone_pickaxe", "iron_pickaxe", "diamond",
                "diamond_pickaxe", "nether_portal", "custom", "beat_game")) {
            var actor = actor(goal);
            assertFalse(admit(actor, plan("diagnostic", CAST, "")));
            assertNull(actor.dispatchOrder(1000, () -> fail("no authorized alternatives")));
            assertTrue(actor.queuedTasks().isEmpty());
            assertTrue(actor.liveOrders().isEmpty());
            assertTrue(admit(actor, plan("live", CAST, "")));
            assertEquals("live-1", actor.queuedTasks().getFirst().id());
        }
    }

    @Test void poolRunsOnlyItsDeclaredCastThroughTheSharedLedger() {
        var actor = actor("nether_portal");
        actor.useDiagnosticOrderOnly("cast_portal:shore:1");
        assertFalse(admit(actor, plan("live", CAST, "")));
        assertFalse(admit(actor, plan("diagnostic", CAST.replace("shore", "frame"), "")));
        assertFalse(admit(actor, plan("diagnostic", CAST.replace("count\":1", "count\":9"), "")));
        assertFalse(admit(actor, plan("diagnostic", CAST.replace("\"x\":null,\"y\":null,\"z\":null", "\"x\":1,\"y\":1,\"z\":1"), "")));
        assertFalse(admit(actor, plan("diagnostic", CAST + "," + CAST, "")));
        assertFalse(admit(actor, plan("diagnostic", CAST, """
            "fieldWork":[{"when":"idle","kind":"mine_ore","target":"iron","count":5}],
            """)));
        assertTrue(actor.queuedTasks().isEmpty());
        assertFalse(actor.fieldWork.pending());
        var one = plan("diagnostic", CAST, "");
        assertFalse(one.admit(actor, 3, "minecraft:overworld", 5, 50).accepted());
        assertTrue(admit(actor, one));
        assertEquals("diagnostic-1", actor.liveOrders().getFirst().id());
        assertEquals(TaskRunner.TaskKind.CAST_PORTAL, actor.dispatchOrder(52, () -> fail()).kind());
        assertFalse(admit(actor, one));
        actor.resetForLife();
        assertFalse(admit(actor, one));
        assertNull(actor.dispatchOrder(1000, () -> fail()));
    }

    @Test void arenaGrantsCannotBecomeProgressionOrChangeDescentMethod() {
        var combat = actor("diamond_pickaxe");
        combat.useDiagnosticOrderOnly("combat:auto");
        assertFalse(admit(combat, plan("diagnostic", CAST, "")));
        assertTrue(admit(combat, plan("diagnostic", "", "")));
        assertTrue(combat.queuedTasks().isEmpty());
        assertFalse(combat.fieldWork.pending());

        var cliff = actor("diamond_pickaxe");
        cliff.useDiagnosticOrderOnly("descend_drop:water_clutch:64");
        var descent = CAST.replace("cast_portal", "descend_drop").replace("shore", "water_clutch")
            .replace("count\":1", "count\":64");
        assertFalse(admit(cliff, plan("diagnostic", descent, "\"descentMethod\":\"boat_drop\",")));
        assertTrue(admit(cliff, plan("diagnostic", descent, "\"descentMethod\":\"water_clutch\",")));
        assertEquals(64, cliff.queuedTasks().getFirst().count());
    }
}
