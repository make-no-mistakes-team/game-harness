package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import org.junit.jupiter.api.Test;

final class CampTest {
    @Test
    void supersessionAfterUnloadingStopsBeforeTheNextCutIncludingTheBed() {
        assertEquals(Camp.PackStep.UNLOAD, Camp.packStep(false, true, false, true, false, true));
        assertEquals(Camp.PackStep.FURNACE, Camp.packStep(false, true, true, true, false, true));
        assertEquals(Camp.PackStep.EMPTY, Camp.packStep(false, false, true, true, false, true));
        assertEquals(Camp.PackStep.CHEST, Camp.packStep(false, false, true, true, true, true));
        assertEquals(Camp.PackStep.BED, Camp.packStep(false, false, true, false, true, true));
        assertEquals(Camp.PackStep.STOP, Camp.packStep(true, true, true, true, false, true));
        assertEquals(Camp.PackStep.STOP, Camp.packStep(true, false, true, true, true, true));
        assertEquals(Camp.PackStep.STOP, Camp.packStep(true, false, true, false, true, true));
    }

    @Test
    void retirementBetweenDecisionAndAttackCancelsTheHoldAndCannotCreditSomeoneElsesBreak() {
        var cut = new Camp.Cut(1);
        assertEquals(Camp.Cut.Step.STRIKE, cut.observe(true, false, 1));
        assertFalse(cut.issue(1, false), "a tool or inventory correction must veto the attack");
        cut.retire();
        assertFalse(cut.issue(1, true));
        assertEquals(Camp.Cut.Step.STOP, cut.observe(true, false, 1));
        assertEquals(Camp.Cut.Step.CHANGED, cut.observe(false, true, 2));
    }

    @Test
    void onlyAnIssuedBrokenBlockCanBeCollectedAfterRetirement() {
        var chest = new Camp.Cut(0);
        assertTrue(chest.issue(1, true), "an earlier pickup raises the comparison count");
        chest.retire();
        assertEquals(Camp.Cut.Step.STOP, chest.observe(true, false, 1));
        assertFalse(chest.issue(1, true), "no renewal while retiring");
        assertEquals(Camp.Cut.Step.COLLECT, chest.observe(false, true, 1));
        assertEquals(Camp.Cut.Step.RECEIVED, chest.observe(false, true, 2));
        assertEquals(Camp.PackStep.STOP, Camp.packStep(true, false, true, false, true, true));
        assertEquals(Camp.Cut.Step.CHANGED, chest.observe(true, false, 2), "a correction needs reinspection");
        assertFalse(chest.issue(2, true));
    }

    @Test
    void onlyNearbyStockedCampsJustifyAnAutomaticRecoveryDetour() {
        assertTrue(Camp.shouldResupply(true, true, 9));
        assertFalse(Camp.shouldResupply(true, true, 40 * 40));
        assertFalse(Camp.shouldResupply(true, false, 1));
        assertFalse(Camp.shouldResupply(false, true, 1));
    }

    @Test
    void aSleepRequestCannotDismantleACamp() {
        assertNull(Camp.parse(true, "pack"));
        assertNull(Camp.parse(false, "portable"));
        assertNull(Camp.parse(true, "unknown"));
        assertEquals(Camp.Operation.ANCHOR, Camp.parse(true, "anchor"));
        assertEquals(Camp.Operation.PORTABLE, Camp.parse(true, "portable"));
    }

    @Test
    void delayedOrdersCannotFollowThePlayerIntoANewLifeOrDimension() {
        var plan = new StrategistBridge.IncomingPlan("old", 100, 2, "minecraft:overworld", 4, java.util.Set.of(),
            "", true, true, "auto", null, "auto", false,
            List.of(new TaskRunner.Task("old-1", TaskRunner.TaskKind.CAMP, "pack", 1, null, true, "model")), null, false, null, null, false, null, List.of(), "");
        assertFalse(plan.matches(3, "minecraft:overworld", 4));
        assertFalse(plan.matches(2, "minecraft:the_nether", 4));
        assertFalse(plan.matches(2, "minecraft:overworld", 6));
        assertTrue(plan.matches(2, "minecraft:overworld", 4));
    }

    @Test
    void afterAnEscapeAvoidTheOldTreeButKeepForwardAndSideOptions() {
        var heading = new net.minecraft.util.math.Vec3d(1, 0, 0);
        assertTrue(TaskRunner.backtracksIntoThreat(heading, 125, -36, 8));
        assertFalse(TaskRunner.backtracksIntoThreat(heading, 125, 6, 8));
        assertFalse(TaskRunner.backtracksIntoThreat(heading, 125, -1, 8));
        assertFalse(TaskRunner.backtracksIntoThreat(heading, 320, -36, 8));
    }
}
