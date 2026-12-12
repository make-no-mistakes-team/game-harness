package io.gameharness.survival;

import java.util.Map;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class DeathMemoryTest {
    @Test
    void lavaAndVoidDeathsAreNotRecommendedForCorpseRun() {
        var inv = Map.of("diamond_pickaxe", 1, "water_bucket", 1, "shield", 1);
        assertTrue(DeathMemory.areItemsLikelyDestroyed("lava"));
        assertTrue(DeathMemory.areItemsLikelyDestroyed("void"));
        assertEquals(0, DeathMemory.scoreInventoryWorth(inv, true));

        var lavaDeath = new DeathMemory.DeathRecord(
            1, 1000, new BlockPos(10, 64, 10), "minecraft:overworld", "lava", true,
            inv, 0, true, false
        );
        assertFalse(DeathMemory.isRecoveryRecommended(lavaDeath, new BlockPos(0, 64, 0), "minecraft:overworld", 1100));
    }

    @Test
    void cheapWoodenKitIsSkippedWhileIronPortalKitNearbyIsRecommended() {
        var woodOnly = Map.of("wooden_pickaxe", 1, "dirt", 32, "stick", 4);
        assertTrue(DeathMemory.scoreInventoryWorth(woodOnly, false) < 25);

        var portalKit = Map.of("water_bucket", 1, "shield", 1, "flint_and_steel", 1, "iron_ingot", 3);
        int worth = DeathMemory.scoreInventoryWorth(portalKit, false);
        assertTrue(worth >= 70, "Expected high worthScore for iron/portal kit, got " + worth);

        var nearbyDeath = new DeathMemory.DeathRecord(
            1, 5000, new BlockPos(60, 65, -20), "minecraft:overworld", "skeleton", false,
            portalKit, worth, true, false
        );
        assertTrue(DeathMemory.isRecoveryRecommended(nearbyDeath, new BlockPos(0, 65, 0), "minecraft:overworld", 5200));
        // Too far away or nearly despawned -> not recommended
        assertFalse(DeathMemory.isRecoveryRecommended(nearbyDeath, new BlockPos(300, 65, 300), "minecraft:overworld", 5200));
        assertFalse(DeathMemory.isRecoveryRecommended(nearbyDeath, new BlockPos(0, 65, 0), "minecraft:overworld", 10500));
        // Already recovered -> false
        assertFalse(DeathMemory.isRecoveryRecommended(nearbyDeath.withRecovered(), new BlockPos(0, 65, 0), "minecraft:overworld", 5200));

        // Deep underground cave death (y=23) is NOT recommended while naked without a pickaxe from surface (y=64)
        var caveDeath = new DeathMemory.DeathRecord(
            2, 5000, new BlockPos(-30, 23, -15), "minecraft:overworld", "zombie", false,
            portalKit, worth, false, false
        );
        assertFalse(DeathMemory.isRecoveryRecommended(caveDeath, new BlockPos(0, 64, 0), "minecraft:overworld", 5200, false));
        assertTrue(DeathMemory.isRecoveryRecommended(caveDeath, new BlockPos(0, 64, 0), "minecraft:overworld", 5200, true));
    }

    @Test
    void longReturnUsesTheOriginalDeathDeadlineNotTheOrdinaryChoreTimeout() {
        var death = new DeathMemory.DeathRecord(1, 92420, new BlockPos(242, 81, 38), "minecraft:overworld",
            "drowned", false, Map.of("iron_chestplate", 1, "diamond", 4), 162, true, false);
        assertTrue(DeathMemory.isRecoveryRecommended(death, new BlockPos(-10, 114, 10),
            death.dimension(), 92460, false));
        assertTrue(DeathMemory.isRecoveryRecommended(death, death.pos().west(122),
            death.dimension(), death.deathTick() + 174 * 20, false));
        var journey = new DeathMemory.ReturnJourney();
        var order = new TaskRunner.Task("return", TaskRunner.TaskKind.RECOVER_ITEMS, "last_death",
            1, death.pos(), true, "model");
        int[] distances = {257, 247, 230, 214, 199, 191, 165, 153, 150, 121, 117, 114, 104, 95};
        for (int i = 0; i < distances.length; i++) {
            assertEquals(DeathMemory.ReturnJourney.Result.CONTINUE,
                journey.observe(order, death, distances[i], 190 * i, 92654 + i * 228));
        }
        assertTrue(TaskRunner.maxTaskTicks(order.kind(), false) > 2470);
        assertEquals(DeathMemory.ReturnJourney.Result.CONTINUE, journey.observe(order, death, 86, 2600, 95900));
        // A later order, even one containing explicit coordinates, cannot restart the despawn clock.
        var retry = new TaskRunner.Task("retry", order.kind(), "last_death", 1, death.pos(), true, "model");
        assertEquals(DeathMemory.ReturnJourney.Result.EXPIRED, journey.observe(retry, death, 40, 0, 98420));
    }

    @Test
    void detoursAndCombatAreAllowedButRepeatedReturnsToTheSameLedgeAreNotProgress() {
        var journey = new DeathMemory.ReturnJourney();
        var order = new TaskRunner.Task("return", TaskRunner.TaskKind.RECOVER_ITEMS, "last_death",
            1, new BlockPos(100, 84, 0), true, "model");
        assertEquals(DeathMemory.ReturnJourney.Result.CONTINUE, journey.observe(order, null, 130, 0, 10));
        assertEquals(DeathMemory.ReturnJourney.Result.CONTINUE, journey.observe(order, null, 136, 100, 1100));
        assertEquals(DeathMemory.ReturnJourney.Result.CONTINUE, journey.observe(order, null, 125, 360, 1360));
        for (int t = 400; t < 900; t += 50) {
            assertEquals(DeathMemory.ReturnJourney.Result.CONTINUE,
                journey.observe(order, null, t % 100 == 0 ? 132 : 125, t, 1000 + t));
        }
        assertEquals(DeathMemory.ReturnJourney.Result.STALLED, journey.observe(order, null, 125, 1200, 2200));
    }

    @Test void reachingTheSiteOrCollectingUnrelatedDirtDoesNotProveRecovery() {
        var death = new DeathMemory.DeathRecord(1, 100, BlockPos.ORIGIN, "minecraft:overworld",
            "fall", false, Map.of("iron_pickaxe", 1), 22, true, false);
        assertFalse(DeathMemory.kitGain(death, Map.of(), Map.of("dirt", 5)));
        assertFalse(DeathMemory.kitGain(death, Map.of("iron_pickaxe", 1), Map.of("iron_pickaxe", 1)));
        assertTrue(DeathMemory.kitGain(death, Map.of("dirt", 2), Map.of("iron_pickaxe", 1)));
    }

    @Test
    void nakedCorpseRunDeathPreservesPreviousHighValueDeathRecord() {
        var portalKit = Map.of("water_bucket", 1, "shield", 1, "flint_and_steel", 1, "iron_ingot", 2);
        int kitWorth = DeathMemory.scoreInventoryWorth(portalKit, false);
        var prev = new DeathMemory.DeathRecord(
            4, 44000, new BlockPos(-24, 65, 23), "minecraft:overworld", "skeleton", false,
            portalKit, kitWorth, true, false
        );
        // Empty corpse-run death 60s later preserves the active portal kit death record
        assertTrue(DeathMemory.shouldPreservePreviousDeath(prev, 0, false, 45200));
        // Minor stone-tool death still preserves a much higher-worth kit
        assertTrue(DeathMemory.shouldPreservePreviousDeath(prev, 15, false, 45200));
        // Another comparable/higher-worth death replaces it
        assertFalse(DeathMemory.shouldPreservePreviousDeath(prev, kitWorth, false, 45200));
        // Expired or already-recovered previous death is not preserved
        assertFalse(DeathMemory.shouldPreservePreviousDeath(prev, 0, false, 49800));
        assertFalse(DeathMemory.shouldPreservePreviousDeath(prev.withRecovered(), 0, false, 45200));
    }
}
