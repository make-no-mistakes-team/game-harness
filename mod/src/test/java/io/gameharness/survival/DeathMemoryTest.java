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
