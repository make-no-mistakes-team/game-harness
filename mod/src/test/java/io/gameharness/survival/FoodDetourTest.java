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
        assertTrue(recovery.shouldSearch(10, 14, 17, 0, 0, false));
        assertFalse(recovery.mayInterrupt(order(TaskKind.DESCEND_DROP, "cliff_stair"), water, false));
        assertFalse(recovery.mayInterrupt(waypoint, water, false));
        assertFalse(recovery.mayInterrupt(water, journey, false));
        assertFalse(recovery.mayInterrupt(journey, null, true)); // use a pass-by, not a new order
        assertTrue(recovery.mayInterrupt(order(TaskKind.MINE_ORE, "iron"), journey, false));
    }

    @Test void anUnpaidSearchYieldsToRelocationAndCannotReinstallOnTheSameWork() {
        var recovery = new FoodRecovery();
        var mine = order(TaskKind.MINE_STONE, "stone");
        var food = order(TaskKind.GATHER_FOOD, "food");
        assertTrue(recovery.mayInterrupt(mine, null, false));
        recovery.startSearch(food, mine, 100, false);
        assertTrue(recovery.committed(food, 110));
        assertFalse(recovery.holdSearch(food, 110, true, false));
        assertTrue(recovery.holdSearch(food, 110, true, true));
        recovery.exhausted(200);
        assertTrue(recovery.shouldSearch(600, 2, 16, 0, 0, false));
        assertFalse(recovery.mayInterrupt(mine, null, false));
        assertTrue(recovery.mayInterrupt(mine, null, true));
        recovery.startSearch(food, mine, 601, true);
        assertTrue(recovery.leadOnly(food, mine));
        recovery.startSearch(food, null, 700, false);
        assertFalse(recovery.leadOnly(food, null));
        assertTrue(recovery.leadOnly(food, order(TaskKind.EXPLORE, "seek:surface:woodland")));
        assertFalse(recovery.leadOnly(order(TaskKind.GATHER_FOOD, "food"), order(TaskKind.NAVIGATE, "camp")));
        recovery.reset();
        assertTrue(recovery.mayInterrupt(mine, null, false));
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
