package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class ProvisioningTest {
    private static Task order(TaskKind kind, String target) {
        return new Task("order", kind, target, 8, null, true, "model");
    }

    @Test void droppedAndEatenFishCountOnceAndDoNotBlacklistTheWholeSchool() {
        var hunt = new HuntPursuit();
        hunt.beginOrder();
        hunt.sight(3, Vec3d.ZERO, 4, false, true);
        assertEquals(0, hunt.collected(0));
        assertEquals(1, hunt.collected(1));
        assertFalse(hunt.tracking());
        assertFalse(hunt.avoidedSchool(Vec3d.ZERO, 5));
        assertEquals(1, hunt.collected(1));
        assertEquals(1, hunt.collected(0));
        assertEquals(3, hunt.collected(2));
        hunt.beginOrder();
        assertEquals(0, hunt.collected(0));
    }

    @Test void anUphillEscapeIsNotABlindHuntingOpportunity() {
        var stairs = new Task("return", TaskKind.NAVIGATE, "stairs", 2, new BlockPos(12, 72, 19), true, "model");
        assertFalse(FoodRecovery.canHunt(stairs, false));
        assertFalse(FoodRecovery.canHunt(order(TaskKind.EXPLORE_CAVE, "coal"), false));
        assertFalse(new FoodRecovery().mayInterrupt(stairs, null, true));
    }

    @Test void aProductiveSurfaceSearchCanContinueBeforeDescendingButNotForeverOrInCircles() {
        var food = new FoodRecovery();
        var gather = order(TaskKind.GATHER_FOOD, "food");
        var descent = List.of(order(TaskKind.CRAFT, "torch"), order(TaskKind.EXPLORE_CAVE, "iron"));
        food.observe(gather, 2, 0, 19);
        assertFalse(food.searchSpent(0, Vec3d.ZERO, false, descent));
        for (int tick = 100; tick <= 700; tick += 100) {
            assertFalse(food.searchSpent(tick, new Vec3d(tick / 10., 0, 0), false, descent));
        }
        assertTrue(food.searchSpent(701, new Vec3d(70, 0, 0), false,
            List.of(order(TaskKind.EXPLORE, "fresh terrain"))));
        assertTrue(food.searchSpent(960, new Vec3d(62, 0, 0), false, descent));
        assertTrue(food.searchSpent(1400, new Vec3d(180, 0, 0), false, descent));
        food.observe(gather, 2, 6, 19);
        assertTrue(food.stocked(gather));
    }

    @Test void aMissedSchoolIsALocalLeadNotPermissionToSearchBlindlyOrToDive() {
        var pursuit = new HuntPursuit();
        Vec3d salmon = new Vec3d(24, 61, 8);
        pursuit.remember("salmon", 3, salmon, 100);
        pursuit.remember("salmon", 4, salmon.add(4, 0, 0), 100);
        Vec3d feet = new Vec3d(0, 71, 0);
        assertNull(pursuit.recall("cod", feet, 300));
        assertNull(pursuit.recall("salmon", feet.add(100, 0, 0), 300));
        var lead = pursuit.recall("salmon", feet, 300);
        assertEquals(salmon, lead.pos());
        pursuit.check(lead, 300);
        assertTrue(pursuit.closing(26, 300));
        assertTrue(pursuit.closing(19, 350));
        assertFalse(pursuit.closing(20, 430));
        pursuit.retire(430);
        pursuit.remember("salmon", 4, salmon.add(1, 0, 0), 431);
        assertNull(pursuit.recall("salmon", feet, 432));
        assertTrue(pursuit.accepts(9, 432));
        pursuit.remember("salmon", 5, salmon.add(-16, 0, 0), 433);
        assertNotNull(pursuit.recall("salmon", feet, 434));
        assertNull(pursuit.recall("salmon", feet, 800));
    }

    @Test void aWaterlineApproachNeedsAirAFreeLaneAndAnObservedWayBack() {
        var feet = new Vec3d(.5, 63, .5);
        var fish = new Vec3d(3.2, 62.3, .5);
        ShoreExit.Probe shore = p -> p.getY() > 62 ? ShoreExit.Cell.OPEN
            : p.getX() <= 0 ? ShoreExit.Cell.SOLID : ShoreExit.Cell.WATER;
        var exit = new ShoreExit();
        assertTrue(HuntPursuit.waterline(feet, fish, exit, 30, shore));
        assertFalse(HuntPursuit.waterline(feet, fish.add(0, -3, 0), exit, 30, shore));
        assertFalse(HuntPursuit.waterline(feet, fish.add(6, 0, 0), exit, 30, shore));
        assertFalse(HuntPursuit.waterline(feet, fish, exit, 30,
            p -> p.equals(new BlockPos(2, 63, 0)) ? ShoreExit.Cell.BLOCKED : shore.at(p)));
        assertFalse(HuntPursuit.waterline(feet, fish, exit, 30,
            p -> p.getY() > 62 ? ShoreExit.Cell.OPEN : ShoreExit.Cell.WATER));
    }

    @Test void aPigCanBeReplacedAfterAStallButSightingsCannotBuyMoreTime() {
        var pursuit = new HuntPursuit();
        for (int tick = 0; tick < 60; tick++) {
            pursuit.sight(3, Vec3d.ZERO, tick, false);
            assertTrue(pursuit.closing(7 + tick % 3, tick));
        }
        assertFalse(pursuit.closing(7, 80));
        pursuit.retire(80);
        assertFalse(pursuit.accepts(3, 81));
        assertTrue(pursuit.accepts(4, 81));
        pursuit.sight(4, Vec3d.ZERO, 81, false);
        assertTrue(pursuit.closing(10, 81));
    }
}
