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

        var lavaDeath = DeathMemory.loss(1, 1000, new BlockPos(10, 64, 10), "minecraft:overworld", "lava", true, inv);
        assertFalse(DeathMemory.isRecoveryRecommended(lavaDeath, new BlockPos(0, 64, 0), "minecraft:overworld", 1100));
    }

    @Test
    void cheapWoodenKitIsSkippedWhileIronPortalKitNearbyIsRecommended() {
        var woodOnly = Map.of("wooden_pickaxe", 1, "dirt", 32, "stick", 4);
        assertTrue(DeathMemory.scoreInventoryWorth(woodOnly, false) < 25);

        var portalKit = Map.of("water_bucket", 1, "shield", 1, "flint_and_steel", 1, "iron_ingot", 3);
        int worth = DeathMemory.scoreInventoryWorth(portalKit, false);
        assertTrue(worth >= 70, "Expected high worthScore for iron/portal kit, got " + worth);

        var nearbyDeath = DeathMemory.loss(1, 5000, new BlockPos(60, 65, -20), "minecraft:overworld",
            "skeleton", true, portalKit);
        assertTrue(DeathMemory.isRecoveryRecommended(nearbyDeath, new BlockPos(0, 65, 0), "minecraft:overworld", 5200));
        // Too far away or nearly despawned -> not recommended
        assertFalse(DeathMemory.isRecoveryRecommended(nearbyDeath, new BlockPos(300, 65, 300), "minecraft:overworld", 5200));
        assertFalse(DeathMemory.isRecoveryRecommended(nearbyDeath, new BlockPos(0, 65, 0), "minecraft:overworld", 10500));
        // Already recovered -> false
        assertFalse(DeathMemory.isRecoveryRecommended(nearbyDeath.credit(portalKit), new BlockPos(0, 65, 0), "minecraft:overworld", 5200));

        // Deep underground cave death (y=23) is NOT recommended while naked without a pickaxe from surface (y=64)
        var caveDeath = DeathMemory.loss(2, 5000, new BlockPos(-30, 23, -15), "minecraft:overworld",
            "zombie", false, portalKit);
        assertFalse(DeathMemory.isRecoveryRecommended(caveDeath, new BlockPos(0, 64, 0), "minecraft:overworld", 5200, false));
        assertTrue(DeathMemory.isRecoveryRecommended(caveDeath, new BlockPos(0, 64, 0), "minecraft:overworld", 5200, true));
    }

    @Test
    void longReturnUsesTheOriginalDeathDeadlineNotTheOrdinaryChoreTimeout() {
        var death = DeathMemory.loss(1, 92420, new BlockPos(242, 81, 38), "minecraft:overworld",
            "drowned", true, Map.of("iron_chestplate", 1, "diamond", 4));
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

    private static final String DIM = "minecraft:overworld";
    private static final BlockPos SITE = new BlockPos(3, 56, 20);

    @Test void scatteredKitNeedsEveryRecordedSupplyEvenAfterTheFirstPileDisappears() {
        var memory = new DeathMemory();
        var inventory = Map.ofEntries(Map.entry("water_bucket", 1), Map.entry("torch", 12),
            Map.entry("stone_shovel", 1), Map.entry("cooked_beef", 2), Map.entry("iron_pickaxe", 2),
            Map.entry("stone_pickaxe", 1), Map.entry("crafting_table", 1), Map.entry("furnace", 1),
            Map.entry("shield", 1), Map.entry("iron_chestplate", 1), Map.entry("iron_boots", 1),
            Map.entry("iron_leggings", 1), Map.entry("cobblestone", 64));
        memory.remember(DeathMemory.loss(1, 100, SITE, DIM, "drowning", true, inventory));
        var firstPile = Map.of("water_bucket", 1, "torch", 12, "stone_shovel", 1, "cooked_beef", 2);
        for (int tick = 150; tick <= 220; tick += 5) memory.observeInventory(SITE, DIM, tick, firstPile);
        var state = new com.google.gson.JsonObject();
        memory.addDeathState(state, SITE, DIM, 220, false);
        var death = state.getAsJsonObject("lastDeath");
        assertFalse(death.get("recovered").getAsBoolean());
        assertTrue(death.get("partial").getAsBoolean());
        var missing = death.getAsJsonObject("missingItems");
        assertFalse(missing.has("water_bucket"));
        assertEquals(2, missing.get("iron_pickaxe").getAsInt());
        for (String id : java.util.List.of("crafting_table", "furnace", "stone_pickaxe", "shield", "iron_boots")) {
            assertTrue(missing.has(id), id);
        }
        var rest = new java.util.HashMap<>(inventory);
        rest.remove("cobblestone");
        rest.put("iron_pickaxe", 1);
        memory.observeInventory(SITE.east(8), DIM, 230, rest);
        assertEquals(Map.of("iron_pickaxe", 1), memory.deathAt(null, DIM).missingItems());
        memory.observeInventory(SITE, DIM, 235, firstPile);
        memory.observeInventory(SITE, DIM, 240, Map.copyOf(rest));
        assertFalse(memory.deathAt(null, DIM).recovered(), "moving the same pick twice is not a second pick");
        rest.put("iron_pickaxe", 2);
        memory.observeInventory(SITE, DIM, 245, rest);
        assertTrue(memory.deathAt(null, DIM).recovered());
        assertFalse(memory.deathAt(null, DIM).partial());
    }

    @Test void onlyNewMatchingStockNearALiveSiteCounts() {
        var memory = new DeathMemory();
        var pick = Map.of("iron_pickaxe", 1);
        memory.remember(DeathMemory.loss(1, 100, SITE, DIM, "fall", true, pick));
        memory.observeInventory(SITE, DIM, 120, Map.of("dirt", 5));
        memory.observeInventory(SITE.west(40), DIM, 150, pick);
        memory.observeInventory(SITE, DIM, 160, pick);
        memory.observeInventory(SITE, "minecraft:the_nether", 170, Map.of("iron_pickaxe", 2));
        memory.observeInventory(SITE, DIM, 6100, Map.of("iron_pickaxe", 3));
        assertFalse(memory.deathAt(null, DIM).recovered());
        assertFalse(memory.deathAt(null, DIM).partial());
    }

    @Test void aSecondDeathRetainsBothLocationsAndTheirIndependentDeadlines() {
        var memory = new DeathMemory();
        var second = SITE.east(8);
        memory.remember(DeathMemory.loss(1, 100, SITE, DIM, "drowning", true,
            Map.of("shield", 1, "iron_pickaxe", 1, "water_bucket", 1)));
        memory.observeInventory(SITE, DIM, 150, Map.of("water_bucket", 1));
        memory.remember(DeathMemory.loss(2, 900, second, DIM, "skeleton", true,
            Map.of("water_bucket", 1, "iron_pickaxe", 1, "iron_chestplate", 1)));
        var state = new com.google.gson.JsonObject();
        memory.addDeathState(state, second, DIM, 1000, false);
        assertEquals(2, state.getAsJsonObject("lastDeath").get("life").getAsInt());
        var prior = state.getAsJsonArray("earlierUnresolvedDeaths").get(0).getAsJsonObject();
        assertEquals(1, prior.get("life").getAsInt());
        assertFalse(prior.getAsJsonObject("missingItems").has("water_bucket"));
        memory.observeInventory(second, DIM, 1050, Map.of("water_bucket", 1, "iron_pickaxe", 1));
        assertEquals(Map.of("iron_chestplate", 1), memory.deathAt(second, DIM).missingItems());
        assertEquals(Map.of("shield", 1, "iron_pickaxe", 1), memory.deathAt(SITE, DIM).missingItems());
        assertEquals(0, memory.deathAt(SITE, DIM).remainingTicks(6100));
        assertEquals(800, memory.deathAt(second, DIM).remainingTicks(6100));
    }

    @Test void emptyDeathDoesNotEraseAnEarlierReturnOpportunityOrFalsifyLatestLife() {
        var memory = new DeathMemory();
        memory.remember(DeathMemory.loss(1, 100, SITE, DIM, "fall", true, Map.of("diamond_pickaxe", 1)));
        memory.remember(DeathMemory.loss(2, 200, SITE.west(30), DIM, "fall", true, Map.of()));
        assertEquals(SITE, memory.deathAt(SITE, DIM).pos());
        assertEquals(2, memory.deathAt(null, DIM).life());
        assertFalse(memory.deathAt(null, DIM).recovered());
    }

    @Test void identicalCoordinatesKeepOlderGearAddressableAfterTheNewerPileIsCleared() {
        var memory = new DeathMemory();
        memory.remember(DeathMemory.loss(1, 100, SITE, DIM, "drowning", true, Map.of("iron_pickaxe", 1)));
        memory.remember(DeathMemory.loss(2, 200, SITE, DIM, "fall", true, Map.of("shield", 1)));
        memory.observeInventory(SITE, DIM, 220, Map.of("shield", 1));
        assertTrue(memory.deathAt(null, DIM).recovered());
        assertEquals(1, memory.deathAt(SITE, DIM).life());
        assertEquals(Map.of("iron_pickaxe", 1), memory.deathAt(SITE, DIM).missingItems());
    }

    @Test void strandedDropCanBeApproachedFromAWitnessedBankButNeverByDiving() {
        BlockPos bank = SITE.east();
        assertEquals(bank, TaskRunner.recoveryStance(SITE.east(4), SITE, bank::equals));
        assertNull(TaskRunner.recoveryStance(SITE.up(5), SITE, SITE.up(5)::equals));
        assertEquals(SITE, TaskRunner.recoveryStance(bank, SITE, p -> p.equals(SITE) || p.equals(bank)));
    }

    @Test void failedApproachScansFromSafetyAndAConfirmedPickupExtendsOnlyABoundedSearch() {
        var death = DeathMemory.loss(1, 100, SITE, DIM, "drowning", true, Map.of("shield", 1, "iron_pickaxe", 4));
        var journey = new DeathMemory.ReturnJourney();
        var order = new TaskRunner.Task("search", TaskRunner.TaskKind.RECOVER_ITEMS, "last_death", 1, SITE, true, "model");
        journey.observe(order, death, 9, 20, 200);
        journey.beginSearch(20);
        for (int active : new int[]{150, 280, 410}) {
            death = death.credit(Map.of("iron_pickaxe", 1));
            assertEquals(DeathMemory.ReturnJourney.Result.CONTINUE, journey.observe(order, death, 9, active, 180 + active));
        }
        assertEquals(DeathMemory.ReturnJourney.Result.STALLED, journey.observe(order, death, 9, 420, 600));
        var retry = new TaskRunner.Task("retry", order.kind(), "last_death", 1, SITE, true, "model");
        journey.observe(retry, death, 4, 0, 620);
        assertEquals(DeathMemory.ReturnJourney.Result.STALLED, journey.observe(retry, death, 4, 160, 780));
    }
}
