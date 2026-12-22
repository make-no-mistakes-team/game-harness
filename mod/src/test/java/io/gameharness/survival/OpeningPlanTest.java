package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

final class OpeningPlanTest {
    private static final String LOGS = """
        {"v":2,"run":"current","planId":"first","opening":true,
         "basisLife":1,"basisVisit":1,"basisTick":2,"basisDimension":"minecraft:overworld","basisWorkIds":[],
         "replaceQueue":false,"goalComplete":false,"fieldWork":null,"onEnd":null,"encounter":null,
         "combatStance":"auto","excavationMode":"safe_staircase","descentMethod":"auto","waitStyle":"auto",
         "tasks":[{"kind":"gather_wood","target":"logs","count":12,"x":null,"y":null,"z":null,"dependsOnPrevious":false}]}
        """;
    private static final String SCOUT = LOGS.replace("gather_wood", "explore").replace("logs", "surface")
        .replace("12", "24");

    private static StrategistBridge.IncomingPlan plan(String wire) {
        return StrategistBridge.parsePlan(wire, "current");
    }

    private static TaskRunner runner() {
        var gui = new GuiHands(null);
        var reflexes = new SurvivalReflexes(null, null, null, gui, null);
        return new TaskRunner(null, null, null, new Pathfinder(), new RouteExecutor(null, null, null),
            gui, reflexes, null, null, null, "custom");
    }

    @Test void theSelectedAlternativeMustStillMatchTheEvidenceAtAdmission() {
        var logs = plan(LOGS);
        var scout = plan(SCOUT);
        assertEquals("", logs.invalid());
        assertEquals("", scout.invalid());
        assertTrue(logs.matchesOpening(true, false, 0));
        assertFalse(logs.matchesOpening(true, true, 1));
        assertTrue(logs.matchesOpening(false, true, 0), "the opening may request a search from open ground");
        assertFalse(logs.matchesOpening(false, false, 0), "no implied climb or search from below ground");
        assertFalse(logs.matchesOpening(false, true, 1));
        assertTrue(scout.matchesOpening(false, true, 0));
        assertFalse(scout.matchesOpening(true, true, 0));
        assertFalse(scout.matchesOpening(false, false, 0));
    }

    @Test void anOpeningCannotAttachAQueueGrantSiteOrTacticalChange() {
        for (String invalid : List.of(
                LOGS.replace("12", "0"), LOGS.replace("12", "13"), SCOUT.replace("24", "25"),
                LOGS.replace("logs", "stone"), LOGS.replace("safe_staircase", "fast"),
                SCOUT.replace("surface", "seek:food"), LOGS.replace("first", "diagnostic"),
                LOGS.replace("\"basisVisit\":1", "\"basisVisit\":2"),
                LOGS.replace("\"basisLife\":1", "\"basisLife\":2"),
                LOGS.replace("minecraft:overworld", "minecraft:the_nether"),
                LOGS.replace("\"fieldWork\":null", "\"fieldWork\":[]"),
                LOGS.replace("\"onEnd\":null", "\"onEnd\":[]"),
                LOGS.replace("\"opening\":true", "\"opening\":\"true\""),
                LOGS.replace("\"x\":null,\"y\":null,\"z\":null", "\"x\":0,\"y\":64,\"z\":0"),
                LOGS.replace("\"replaceQueue\":false", "\"replaceQueue\":true"))) {
            assertFalse(plan(invalid).invalid().isEmpty(), invalid);
        }
        assertEquals("", plan(LOGS.replace("\"opening\":true,", "").replace("12", "16")).invalid());
    }

    @Test void aSpawnScoutCannotJumpBeforeTheFirstFootingIsOffered() {
        var runner = runner();
        assertFalse(runner.reserveOpeningStance(17), "a continuation has no opening");
        runner.enableOpening();
        assertTrue(runner.reserveOpeningStance(17));
        assertFalse(runner.firstOpeningView(17), "no live grounded player");
        assertFalse(runner.reserveOpeningStance(25), "an unavailable view must not keep the player waiting");
        assertTrue(runner.applyModelPlan(List.of(), false, null, null, 2, 18).accepted());
        assertFalse(runner.reserveOpeningStance(19));
    }

    @Test void aFreshLaunchIsNecessaryAndAnAcceptedOrdinaryRevisionClosesTheWindow() {
        var runner = runner();
        assertFalse(runner.awaitingOpening(1));
        assertFalse(plan(LOGS).admit(runner, 1, "minecraft:overworld", 1, 4).accepted());
        runner.enableOpening();
        assertTrue(runner.awaitingOpening(1));
        assertTrue(runner.awaitingOpening(120));
        assertFalse(runner.awaitingOpening(121));
        assertFalse(plan(LOGS).admit(runner, 1, "minecraft:overworld", 1, 4).accepted(),
            "a live player must be present for an opening");
        assertTrue(runner.awaitingOpening(4));
        assertTrue(runner.applyModelPlan(List.of(), false, null, null, 2, 5).accepted());
        assertTrue(runner.queuedTasks().isEmpty());
        assertFalse(runner.awaitingOpening(6), "even a keep is an ordinary decision");
    }
}
