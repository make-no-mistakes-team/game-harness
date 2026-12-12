package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayDeque;
import io.gameharness.survival.TaskRunner.Task;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

class TaskPolicyTest {
    @Test void delayedSurveyCannotDuplicateTravelOrDiscardLaterFoodOrders() {
        var tasks = new ArrayDeque<Task>();
        Task survey = new Task("a", EXPLORE, "lava", 350, null, true, "model");
        Task food = new Task("b", USE_ITEM, "rotten_flesh", 1, null, true, "model");
        TaskPolicy.append(tasks, survey, new Task("c", EXPLORE, "lava_pool", 400, null, true, "model"));
        TaskPolicy.append(tasks, survey, food);
        TaskPolicy.append(tasks, survey, food);
        assertArrayEquals(new Task[] {food, food}, tasks.toArray());
        TaskPolicy.append(tasks, null, survey);
        TaskPolicy.append(tasks, null, survey);
        assertEquals(3, tasks.size());
        assertFalse(TaskPolicy.sameWork(new Task("a", MINE_ORE, "iron", 3, BlockPos.ORIGIN, true, "model"),
            new Task("b", MINE_ORE, "iron", 3, BlockPos.ORIGIN.up(), true, "model")));
    }

    @Test void aMissingFurnaceIsActionableOnlyWithMaterialOrAWorkingPick() {
        assertTrue(TaskPolicy.needFurnace(false, true, 0, 6, 8, false, false));
        assertTrue(TaskPolicy.needFurnace(false, true, 0, 6, 5, true, false));
        assertFalse(TaskPolicy.needFurnace(false, true, 0, 6, 5, false, false));
        assertFalse(TaskPolicy.needFurnace(true, true, 0, 6, 8, true, false));
        assertFalse(TaskPolicy.needFurnace(false, true, 6, 6, 8, true, false));
        assertFalse(TaskPolicy.needFurnace(false, true, 0, 6, 8, true, true));
    }

    @Test void delayedZombieHuntCannotOverrideSurvivalOrDisengagement() {
        assertFalse(TaskPolicy.canPursue(6, false, false, false, true, false));
        assertFalse(TaskPolicy.canPursue(20, false, false, true, true, false));
        assertFalse(TaskPolicy.canPursue(20, false, false, false, true, true));
        assertFalse(TaskPolicy.canPursue(20, true, false, false, true, false));
        assertFalse(TaskPolicy.canPursue(20, false, true, false, true, false));
        assertTrue(TaskPolicy.canPursue(20, false, false, false, true, false));
    }
}
