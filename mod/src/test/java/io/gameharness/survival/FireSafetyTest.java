package io.gameharness.survival;

import static io.gameharness.survival.FloodResponse.Cell.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class FireSafetyTest {
    @Test
    void successiveBurnsAfterLavaLeaveEnoughTimeToFinishEating() {
        var damage = new Perception.DamageHistory();
        damage.record(10, "lava", false);
        for (int tick = 11; tick <= 72; tick++) {
            if (tick % 20 == 0) damage.record(tick, "on_fire", false);
            assertFalse(damage.checkBehind(tick));
            assertTrue(damage.recentFireDamage(tick));
            assertTrue(SurvivalReflexes.needsFood(17f, 17, damage.recentFireDamage(tick)));
        }
        assertEquals(60, damage.lastHurtTick);
        assertTrue(damage.lastAttackTick < 0);
        assertFalse(damage.recentFireDamage(101));
        assertFalse(SurvivalReflexes.needsFood(8f, 20, true));
    }

    @Test
    void environmentalAndSelfDamageDoNotRefreshARealAmbush() {
        var damage = new Perception.DamageHistory();
        damage.record(100, "arrow", false);
        assertTrue(damage.checkBehind(100));
        assertFalse(damage.checkBehind(114));
        damage.record(101, "fall", false);
        assertFalse(damage.checkBehind(101));
        int tick = 102;
        for (String cause : new String[]{"cactus", "drown", "in_wall", "sweet_berry_bush", "hot_floor",
                "starve", "wither", "magic", "thorns", "unknown", "on_fire"}) {
            damage.record(tick, cause, false);
            assertFalse(damage.checkBehind(tick++), cause);
        }
        damage.record(tick, "arrow", true);
        assertFalse(damage.checkBehind(tick));
        assertEquals(100, damage.lastAttackTick);
        damage.record(++tick, "mob_attack", false);
        assertTrue(damage.recentFireDamage(tick));
        assertTrue(damage.checkBehind(tick));
        assertEquals(tick, damage.lastAttackTick);
    }

    @Test
    void withoutABucketWalkToWitnessedWaterButNotThroughLavaOrOverADrop() {
        BlockPos start = new BlockPos(76, -39, -129);
        BlockPos step = start.north();
        BlockPos water = step.east();
        var cells = new HashMap<BlockPos, FloodResponse.Cell>();
        cells.put(step, AIR);
        cells.put(step.up(), AIR);
        cells.put(step.down(), WALL);
        cells.put(water, WATER);
        cells.put(water.up(), AIR);
        cells.put(water.down(), WALL);
        assertEquals(step, SurvivalReflexes.findQuenchStep(start, 4, cells::get));
        assertNull(SurvivalReflexes.findQuenchStep(start, 1, cells::get));
        cells.put(step, UNSAFE);
        assertNull(SurvivalReflexes.findQuenchStep(start, 4, cells::get));
        cells.put(step, AIR);
        cells.put(water.down(), UNKNOWN);
        assertNull(SurvivalReflexes.findQuenchStep(start, 4, cells::get));
        cells.put(water.down(), WALL);
        cells.put(water.up(), WATER);
        assertNull(SurvivalReflexes.findQuenchStep(start, 4, cells::get));
    }

    @Test
    void quenchingUsesFootingAfterEscapeButNeverPoursIntoLava() {
        BlockPos feet = new BlockPos(-686, -28, -393);
        assertEquals(feet.down(), SurvivalReflexes.findLavaEscapeWaterSupport(feet,
            feet.down()::equals, feet.north()::equals));
        assertNull(SurvivalReflexes.findLavaEscapeWaterSupport(feet, feet.down()::equals, feet::equals));
        assertEquals(feet.north().down(), SurvivalReflexes.findLavaEscapeWaterSupport(feet,
            p -> p.equals(feet.down()) || p.equals(feet.north().down()), feet::equals));
    }
}
