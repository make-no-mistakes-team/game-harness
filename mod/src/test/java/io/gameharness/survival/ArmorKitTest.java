package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ArmorKitTest {
    @BeforeAll
    static void bootstrapItems() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    private static SimpleInventory withTools() {
        SimpleInventory inv = new SimpleInventory(41);
        inv.setStack(0, new ItemStack(Items.WATER_BUCKET));
        inv.setStack(1, new ItemStack(Items.DIAMOND_PICKAXE));
        inv.setStack(2, new ItemStack(Items.FLINT_AND_STEEL));
        inv.setStack(40, new ItemStack(Items.SHIELD));
        return inv;
    }

    @Test
    void anEquipOrderIsSatisfiedOnlyByTheRequestedArmorInItsOwnSlot() {
        var inv = withTools();
        inv.setStack(21, new ItemStack(Items.IRON_CHESTPLATE));
        inv.setStack(38, new ItemStack(Items.LEATHER_CHESTPLATE));
        assertFalse(ArmorKit.wearing(inv, Items.IRON_CHESTPLATE));
        inv.setStack(38, inv.removeStack(21));
        assertTrue(ArmorKit.wearing(inv, Items.IRON_CHESTPLATE));
        assertFalse(ArmorKit.wearing(inv, Items.LEATHER_CHESTPLATE));
        inv.setStack(40, inv.removeStack(38));
        assertFalse(ArmorKit.wearing(inv, Items.IRON_CHESTPLATE));
        inv.setStack(36, new ItemStack(Items.GOLDEN_BOOTS));
        assertTrue(ArmorKit.wearing(inv, Items.GOLDEN_BOOTS));
        assertFalse(ArmorKit.wearing(inv, Items.WATER_BUCKET));
    }

    @Test
    void bestRealUpgradeUsesOnlyMainInventoryAndItsMatchingArmorSlot() {
        SimpleInventory inv = withTools();
        inv.setStack(38, new ItemStack(Items.LEATHER_CHESTPLATE));
        inv.setStack(3, new ItemStack(Items.IRON_CHESTPLATE));
        inv.setStack(4, new ItemStack(Items.DIAMOND_HORSE_ARMOR));
        inv.setStack(35, new ItemStack(Items.DIAMOND_CHESTPLATE));
        assertEquals(new ArmorKit.Swap(35, 38), ArmorKit.bestSwap(inv));

        inv.setStack(38, new ItemStack(Items.ELYTRA));
        assertNull(ArmorKit.bestSwap(inv));
        inv.setStack(3, new ItemStack(Items.IRON_BOOTS));
        assertEquals(new ArmorKit.Swap(3, 36), ArmorKit.bestSwap(inv));
    }

    @Test
    void noChurnBetweenEquivalentGearAndNoDowngradeToFresherLeather() {
        SimpleInventory inv = withTools();
        ItemStack worn = new ItemStack(Items.IRON_LEGGINGS);
        worn.setDamage(10);
        inv.setStack(37, worn);
        inv.setStack(12, new ItemStack(Items.IRON_LEGGINGS));
        inv.setStack(13, new ItemStack(Items.LEATHER_LEGGINGS));
        assertNull(ArmorKit.bestSwap(inv));
        worn.setDamage(worn.getMaxDamage() - 2);
        assertEquals(new ArmorKit.Swap(12, 37), ArmorKit.bestSwap(inv));
        inv.setStack(12, ItemStack.EMPTY);
        assertNull(ArmorKit.bestSwap(inv));
    }

    @Test
    void protectsUnbuiltKitAndOnlyCountsSmeltedIronForImmediateCrafts() {
        SimpleInventory inv = new SimpleInventory(41);
        inv.setStack(8, new ItemStack(Items.IRON_INGOT, 11));
        inv.setStack(9, new ItemStack(Items.RAW_IRON, 4));
        ArmorKit.Plan plan = ArmorKit.plan(inv);
        assertNull(plan.nextCraft());
        assertEquals("iron_leggings", plan.nextIron());
        assertEquals(15, plan.ironTarget());
        assertEquals(4, plan.ironNeeded());
        inv.setStack(40, new ItemStack(Items.SHIELD));
        assertEquals("iron_boots", ArmorKit.plan(inv).nextCraft());
        assertEquals("iron_chestplate", ArmorKit.plan(inv).nextIron());
    }

    @Test
    void usesLargestAvailableGainButDoesNotRecraftCarriedOrWornArmor() {
        SimpleInventory inv = withTools();
        inv.setStack(10, new ItemStack(Items.IRON_INGOT, 8));
        assertEquals("iron_chestplate", ArmorKit.plan(inv).nextCraft());
        inv.setStack(15, new ItemStack(Items.IRON_CHESTPLATE));
        assertEquals("iron_leggings", ArmorKit.plan(inv).nextCraft());
        inv.setStack(37, new ItemStack(Items.DIAMOND_LEGGINGS));
        inv.setStack(36, new ItemStack(Items.LEATHER_BOOTS));
        assertEquals("iron_helmet", ArmorKit.plan(inv).nextCraft());
        inv.setStack(39, new ItemStack(Items.IRON_HELMET));
        assertEquals("iron_boots", ArmorKit.plan(inv).nextCraft());
        inv.setStack(36, new ItemStack(Items.IRON_BOOTS));
        assertNull(ArmorKit.plan(inv).nextCraft());
        assertEquals(0, ArmorKit.plan(inv).ironTarget());
    }

    @Test
    void affordableLeatherFillsGapsWithoutSpendingGoalDiamondsOrIgnoringARipeSmelt() {
        SimpleInventory inv = withTools();
        inv.setStack(10, new ItemStack(Items.DIAMOND, 8));
        inv.setStack(11, new ItemStack(Items.LEATHER, 8));
        assertEquals("leather_chestplate", ArmorKit.plan(inv).nextCraft());
        inv.setStack(12, new ItemStack(Items.RAW_IRON, 8));
        assertNull(ArmorKit.plan(inv).nextCraft());
        assertEquals("iron_chestplate", ArmorKit.plan(inv).nextIron());
    }

    @Test
    void vanillaCatalogResolvesEveryLocalArmorPatternAtItsRealCost() {
        var recipes = VanillaRecipeCatalog.get();
        for (String material : List.of("iron", "leather")) {
            String ingredient = material.equals("iron") ? "iron_ingot" : "leather";
            for (var piece : Map.of("helmet", 5, "chestplate", 8, "leggings", 7, "boots", 4).entrySet()) {
                String target = material + "_" + piece.getKey();
                var recipe = recipes.findCraftableRecipe(target, Map.of(ingredient, piece.getValue()));
                assertNotNull(recipe, target);
                assertTrue(recipe.needsTable(), target);
                assertNull(recipes.findCraftableRecipe(target, Map.of(ingredient, piece.getValue() - 1)), target);
            }
        }
    }

    @Test
    void clearingClutterRetainsPortableCampAndBedMaterialsUntilBedIsReady() {
        var slots = new ArrayList<InventoryTriage.SlotInfo>();
        for (String id : List.of("string", "gray_wool", "white_wool", "chest", "leather", "shears",
                "water_bucket", "barrel", "wheat_seeds")) {
            slots.add(new InventoryTriage.SlotInfo(slots.size(), id, 1, false, false, false));
        }
        var stock = new InventoryTriage.Stock("diamond");
        assertEquals(List.of(8), InventoryTriage.selectDiscardIndices(slots, stock, true, 10));
        slots.add(new InventoryTriage.SlotInfo(9, "white_bed", 1, false, false, false));
        var drop = InventoryTriage.selectDiscardIndices(slots, stock, true, 10);
        assertTrue(drop.containsAll(List.of(1, 2)));
        assertFalse(drop.contains(9));
    }
}
