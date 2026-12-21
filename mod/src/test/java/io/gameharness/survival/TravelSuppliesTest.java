package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import org.junit.jupiter.api.Test;

final class TravelSuppliesTest {
    private static Task task(TaskKind kind) {
        return new Task("order", kind, "route", 1, null, true, "model");
    }

    @Test void undergroundLightingPaysForFuelAndHandlesAndPreservesReturnWood() {
        assertEquals(2, TaskPolicy.lightingBatch(task(TaskKind.DIG_DOWN), 8, 1, 0));
        assertEquals(1, TaskPolicy.lightingBatch(task(TaskKind.EXPLORE_CAVE), 4, 0, 0));
        assertEquals(0, TaskPolicy.lightingBatch(task(TaskKind.DIG_DOWN), 3, 0, 0));
        assertEquals(1, TaskPolicy.lightingBatch(task(TaskKind.DIG_DOWN), 3, 1, 4));
        assertEquals(0, TaskPolicy.lightingBatch(task(TaskKind.RECOVER_ITEMS), 8, 1, 0));
        assertEquals(0, TaskPolicy.lightingBatch(task(TaskKind.CAST_PORTAL), 8, 1, 0));
    }

    @Test void aDeepOreSearchCanMakeLightBeforeTheFirstDepositButNotOnAWitnessedApproach() {
        var loose = new Task("dig", TaskKind.MINE_ORE, "iron", 4, null, true, "local");
        var precise = new Task("site", TaskKind.MINE_ORE, "iron", 4, net.minecraft.util.math.BlockPos.ORIGIN, true, "model");
        var gather = new Task("stock", TaskKind.GATHER_BLOCK, "diamond_ore", 3, null, true, "model");
        var coal = new Task("fuel", TaskKind.MINE_ORE, "coal", 4, null, true, "model");
        assertEquals(1, TaskPolicy.lightingBatch(loose, 4, 1, 1));
        assertEquals(0, TaskPolicy.lightingBatch(loose, 3, 0, 1));
        assertEquals(0, TaskPolicy.lightingBatch(precise, 8, 1, 1));
        assertEquals(0, TaskPolicy.lightingBatch(coal, 8, 1, 1));
        assertEquals(2, TaskPolicy.lightingBatch(gather, 8, 1, 1));
        assertEquals(0, TaskPolicy.lightingBatch(task(TaskKind.GATHER_BLOCK), 8, 1, 1));
    }

    @Test void smallShortfallUsesTotalRawQuotaAndCannotOverrideASmallerOrder() {
        assertEquals(3, TaskPolicy.rawForNextCraft(5, 2, 8, 8));
        assertEquals(7, TaskPolicy.rawForNextCraft(0, 6, 7, 7));
        assertEquals(0, TaskPolicy.rawForNextCraft(5, 2, 8, 7));
        assertEquals(0, TaskPolicy.rawForNextCraft(1, 1, 8, 8));
        assertEquals(0, TaskPolicy.rawForNextCraft(4, 4, 8, 8));
    }
}
