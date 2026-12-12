package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

final class InventoryTriageTest {
    @Test
    void aMineLoadIsTrimmedEvenWithWorkspaceToSpare() {
        var slots = new ArrayList<InventoryTriage.SlotInfo>();
        slots.add(new InventoryTriage.SlotInfo(0, "stone_pickaxe", 1, true, false, false));
        slots.add(new InventoryTriage.SlotInfo(1, "diamond", 3, false, false, false));
        slots.add(new InventoryTriage.SlotInfo(2, "wheat_seeds", 1, false, false, false));
        for (int i = 3; i < 19; i++) {
            slots.add(new InventoryTriage.SlotInfo(i, i < 11 ? "cobblestone" : "cobbled_deepslate",
                i == 18 ? 38 : 64, false, false, true));
        }
        var stock = new InventoryTriage.Stock("nether_portal");
        var drops = InventoryTriage.plan(slots, stock, true, 6);
        assertEquals(14, drops.size());
        assertTrue(drops.stream().allMatch(i -> i >= 5 && i <= 18));
        slots.removeIf(slot -> drops.contains(slot.invIndex()));
        assertTrue(InventoryTriage.plan(slots, stock, true, 6).isEmpty());
    }

    @Test
    void orderedStoneAndSpecificConstructionMaterialsSurviveABulkClear() {
        var slots = new ArrayList<InventoryTriage.SlotInfo>();
        for (int i = 0; i < 7; i++) {
            slots.add(new InventoryTriage.SlotInfo(i, i < 2 ? "cobblestone" : "cobbled_deepslate", 64, false, false, true));
        }
        slots.add(new InventoryTriage.SlotInfo(9, "tuff", 40, false, false, true));
        var stock = new InventoryTriage.Stock("nether_portal");
        stock.reserve(new TaskRunner.Task("stone", TaskRunner.TaskKind.MINE_STONE, "stone", 300, null, true, "model"));
        stock.reserve(new TaskRunner.Task("place", TaskRunner.TaskKind.PLACE_BLOCK, "minecraft:tuff", 2, null, true, "model"));
        var drops = InventoryTriage.plan(slots, stock, true, 6);
        assertEquals(2, drops.size());
        assertTrue(drops.stream().allMatch(i -> i >= 2 && i <= 6));
    }

    @Test
    void restoresWorkspaceBeforeTheLastSlotIsTaken() {
        var slots = new ArrayList<InventoryTriage.SlotInfo>();
        slots.add(new InventoryTriage.SlotInfo(0, "dirt", 48, false, false, true));
        slots.add(new InventoryTriage.SlotInfo(1, "cobblestone", 32, false, false, true));
        for (int i = 2; i < 30; i++) {
            slots.add(new InventoryTriage.SlotInfo(i, "iron_pickaxe", 1, true, false, false));
        }
        slots.add(new InventoryTriage.SlotInfo(30, "wheat_seeds", 2, false, false, false));
        slots.add(new InventoryTriage.SlotInfo(31, "andesite", 7, false, false, true));
        assertTrue(InventoryTriage.needsCleanup(4, 7));
        assertFalse(InventoryTriage.needsCleanup(5, 7));
        assertEquals(List.of(30, 31), InventoryTriage.plan(slots, new InventoryTriage.Stock("diamond"), false, 6));
    }

    @Test
    void makingWorkspaceNeverSpendsTheOnlyBuildingStock() {
        var slots = List.of(
            new InventoryTriage.SlotInfo(30, "wheat_seeds", 2, false, false, false),
            new InventoryTriage.SlotInfo(31, "andesite", 7, false, false, true));
        assertEquals(List.of(30), InventoryTriage.selectDiscardIndices(slots,
            new InventoryTriage.Stock("diamond"), false, 2));
    }

    @Test
    void discardsJunkAndSurplusRockWhileProtectingToolsOresAndPrimaryCobblestone() {
        List<InventoryTriage.SlotInfo> slots = List.of(
            new InventoryTriage.SlotInfo(0, "stone_pickaxe", 1, true, false, false),
            new InventoryTriage.SlotInfo(1, "water_bucket", 1, true, false, false),
            new InventoryTriage.SlotInfo(2, "flint_and_steel", 1, true, false, false),
            new InventoryTriage.SlotInfo(3, "cobblestone", 64, false, false, true),
            new InventoryTriage.SlotInfo(4, "cooked_beef", 8, true, true, false),
            new InventoryTriage.SlotInfo(9, "wheat_seeds", 3, false, false, false),
            new InventoryTriage.SlotInfo(10, "rotten_flesh", 5, false, false, false),
            new InventoryTriage.SlotInfo(11, "diorite", 28, false, false, false),
            new InventoryTriage.SlotInfo(12, "cobblestone", 17, false, false, true),
            new InventoryTriage.SlotInfo(13, "cobblestone", 64, false, false, true),
            new InventoryTriage.SlotInfo(14, "raw_iron", 6, true, false, false),
            new InventoryTriage.SlotInfo(15, "diamond", 2, true, false, false)
        );

        List<Integer> drop = InventoryTriage.selectDiscardIndices(slots, new InventoryTriage.Stock("nether_portal"), true, 4);
        assertEquals(4, drop.size());
        // Junk first (seeds, rotten_flesh), then redundant rock (diorite), then smallest surplus cobblestone stack!
        assertEquals(9, drop.get(0));
        assertEquals(10, drop.get(1));
        assertEquals(11, drop.get(2));
        assertEquals(12, drop.get(3));
        // Must NEVER drop primary 64-stack cobble (slot 3), tools, raw_iron, or diamonds
        assertFalse(drop.contains(0));
        assertFalse(drop.contains(1));
        assertFalse(drop.contains(2));
        assertFalse(drop.contains(3));
        assertFalse(drop.contains(14));
        assertFalse(drop.contains(15));
    }

    @Test
    void keepsOneStackOfGravelUntilFlintOrFlintAndSteelObtained() {
        List<InventoryTriage.SlotInfo> slots = List.of(
            new InventoryTriage.SlotInfo(0, "cobblestone", 64, false, false, true),
            new InventoryTriage.SlotInfo(9, "gravel", 12, false, false, false),
            new InventoryTriage.SlotInfo(10, "gravel", 40, false, false, false),
            new InventoryTriage.SlotInfo(11, "granite", 18, false, false, false)
        );

        var stock = new InventoryTriage.Stock("nether_portal");
        List<Integer> needFlint = InventoryTriage.selectDiscardIndices(slots, stock, false, 3);
        assertTrue(needFlint.contains(9), "The smaller gravel stack may be dropped");
        assertFalse(needFlint.contains(10), "Keep the larger gravel reserve until an igniter is available");
        assertTrue(needFlint.contains(11));

        List<Integer> hasFlint = InventoryTriage.selectDiscardIndices(slots, stock, true, 3);
        assertTrue(hasFlint.contains(9), "May drop gravel once flint/flint_and_steel is already owned");
        assertTrue(hasFlint.contains(10));
    }

    @Test
    void smallCobbleStackDoesNotDisplaceWorkingScaffoldsOrDepleteCraftingStone() {
        var slots = List.of(
            new InventoryTriage.SlotInfo(0, "dirt", 5, false, false, true),
            new InventoryTriage.SlotInfo(9, "cobblestone", 1, false, false, true),
            new InventoryTriage.SlotInfo(10, "cobbled_deepslate", 12, false, false, true),
            new InventoryTriage.SlotInfo(11, "dirt", 64, false, false, true),
            new InventoryTriage.SlotInfo(12, "granite", 63, false, false, true),
            new InventoryTriage.SlotInfo(13, "wheat_seeds", 2, false, false, false),
            new InventoryTriage.SlotInfo(14, "flint", 1, false, false, false)
        );
        assertEquals(List.of(13), InventoryTriage.selectDiscardIndices(slots, new InventoryTriage.Stock("diamond"), true, 16));
    }
}
