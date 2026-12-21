package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;
import java.util.List;
import org.junit.jupiter.api.Test;

final class CampTest {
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
            List.of(new TaskRunner.Task("old-1", TaskRunner.TaskKind.CAMP, "pack", 1, null, true, "model")), null, false, "");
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
