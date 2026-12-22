package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.HuntPursuit.Mode;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class FoodDetourTest {
    private static Task order(TaskKind kind, String target) {
        return new Task("order", kind, target, 1, null, true, "model");
    }

    @Test void aLowerWaypointAndItsTravelLegAreNotReplacedByClimbingBackToForage() {
        var recovery = new FoodRecovery();
        var waypoint = new Task("walk", TaskKind.NAVIGATE, "valley", 2, BlockPos.ORIGIN, true, "model");
        var water = order(TaskKind.FILL_WATER, "water");
        var journey = order(TaskKind.EXPLORE, "seek:surface:open country");
        assertTrue(FoodRecovery.needed(14, 17));
        assertFalse(recovery.mayInterrupt(order(TaskKind.DESCEND_DROP, "cliff_stair"), water, false));
        assertFalse(recovery.mayInterrupt(waypoint, water, false));
        assertFalse(recovery.mayInterrupt(water, journey, false));
        assertFalse(recovery.mayInterrupt(journey, null, false));
        assertTrue(recovery.mayInterrupt(journey, null, true), "a safe stop can use a held serving");
        assertTrue(recovery.mayInterrupt(order(TaskKind.MINE_ORE, "iron"), journey, false));
    }

    @Test void aCookInProgressDoesNotGiveTheParentPermissionToHunt() {
        var recovery = new FoodRecovery();
        var mine = order(TaskKind.MINE_STONE, "stone");
        var cook = recovery.commit(order(TaskKind.SMELT, "raw_meat"), 100);
        assertTrue(recovery.committed(cook, 110));
        assertFalse(recovery.committed(mine, 110));
        assertFalse(FoodRecovery.canHunt(mine, false));
        assertFalse(FoodRecovery.canHunt(cook, false));
        var gather = order(TaskKind.GATHER_FOOD, "food");
        assertTrue(FoodRecovery.canHunt(gather, false));
        assertFalse(FoodRecovery.canHunt(gather, true));
    }

    @Test void anExplicitCombatOrderDoesNotBecomeAForagingTask() {
        var recovery = new FoodRecovery();
        for (String mob : new String[]{"minecraft:blaze", "enderman", "ender_dragon", "hoglin"}) {
            var hunt = order(TaskKind.HUNT_ENTITY, mob);
            assertFalse(FoodRecovery.hunt(hunt));
            assertFalse(recovery.mayInterrupt(hunt, null, true));
        }
        assertTrue(FoodRecovery.hunt(order(TaskKind.HUNT_ENTITY, "minecraft:sheep")));
    }

    @Test void arrivingAtMeleeRangeLateBuysOneBoundedFinishNotAnEndlessChase() {
        var hunt = new HuntPursuit();
        hunt.sight(3, Vec3d.ZERO, 0, true);
        assertTrue(hunt.closing(9, 0));
        assertTrue(hunt.closing(5, 58));
        for (int tick = 105; tick <= 135; tick++) {
            hunt.sight(3, Vec3d.ZERO, tick, true);
            hunt.contact(tick);
            assertTrue(hunt.committed(tick));
            assertTrue(hunt.closing(2, tick));
        }
        hunt.sight(3, Vec3d.ZERO, 180, true);
        assertFalse(hunt.committed(180));
        assertFalse(HuntPursuit.needsFood(0, 1, 16, 2, false));
        assertTrue(HuntPursuit.needsFood(0, 1, 19, 20, false));
    }

    @Test void aCriticalPlayerCanTakeNearbyFoodWithoutFollowingASchoolOrCliffLead() {
        assertTrue(Mode.PASS_BY.affordable(false, false, 9, 2, 14));
        assertTrue(Mode.PASS_BY.affordable(false, false, 5, 1, 2));
        assertFalse(Mode.PASS_BY.affordable(false, false, 8, -4, 2));
        assertTrue(Mode.FORAGE.affordable(true, true, 2, -1, 1));
        assertFalse(Mode.FORAGE.affordable(true, false, 7, -1, 1));
        assertFalse(Mode.FORAGE.affordable(true, false, 23, -5, 20));
        assertTrue(Mode.SPECIES.affordable(true, false, 23, -5, 20));
        var hunt = new HuntPursuit();
        hunt.remember("salmon", 3, new Vec3d(5, -1, 0), 10);
        hunt.remember("sheep", 4, new Vec3d(8, 1, 0), 10);
        assertEquals(4, hunt.recall(null, Vec3d.ZERO, 110, 2).id());
        assertNull(hunt.recall("salmon", Vec3d.ZERO, 110, 2));
        assertEquals(3, hunt.recall("salmon", Vec3d.ZERO, 110, 20).id());
    }
}
