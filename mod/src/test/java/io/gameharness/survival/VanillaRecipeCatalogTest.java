package io.gameharness.survival;

import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class VanillaRecipeCatalogTest {
    @Test
    void loadsFullVanillaCraftingAndSmeltingCatalogFromMinecraftJar() {
        VanillaRecipeCatalog cat = VanillaRecipeCatalog.get();
        assertTrue(cat.craftingRecipeCount() > 500, "Expected >500 vanilla crafting recipes, got " + cat.craftingRecipeCount());
        assertTrue(cat.smeltingRecipeCount() > 30, "Expected >30 vanilla smelting recipes, got " + cat.smeltingRecipeCount());

        // End/Nether/Overworld items far beyond the old 27-item enum!
        var eye = cat.findCraftableRecipe("ender_eye", Map.of("ender_pearl", 1, "blaze_powder", 1));
        assertNotNull(eye, "Expected dynamic ender_eye recipe");
        assertFalse(eye.needsTable());

        var shield = cat.findCraftableRecipe("shield", Map.of("oak_planks", 6, "iron_ingot", 1));
        assertNotNull(shield, "Expected dynamic shield recipe via #wooden_tool_materials tag");
        assertTrue(shield.needsTable());

        var bed = cat.findCraftableRecipe("bed", Map.of("white_wool", 3, "birch_planks", 3));
        assertNotNull(bed, "Expected generic bed alias to match white_bed");
        assertEquals("white_bed", bed.outputId());

        var bow = cat.findCraftableRecipe("bow", Map.of("stick", 3, "string", 3));
        assertNotNull(bow, "Expected dynamic bow recipe");
        assertTrue(bow.needsTable());
    }

    @Test
    void resolvesMultiStepCraftPrerequisitesAndDynamicSmelting() {
        VanillaRecipeCatalog cat = VanillaRecipeCatalog.get();

        // Want ender_eye while holding blaze_rod + ender_pearl -> should plan blaze_powder first!
        var step = cat.findNextCraftStep("ender_eye", Map.of("blaze_rod", 1, "ender_pearl", 1));
        assertNotNull(step);
        assertEquals("blaze_powder", step.recipe().outputId());
        assertFalse(step.isFinalTarget());

        // Want bow while holding oak_log + string -> should plan oak_planks first!
        var bowStep = cat.findNextCraftStep("bow", Map.of("oak_log", 2, "string", 3));
        assertNotNull(bowStep);
        assertEquals("oak_planks", bowStep.recipe().outputId());

        // Dynamic smelting works by input OR output!
        var ironSmelt = cat.findSmeltingRecipe("raw_iron", Map.of("raw_iron", 5));
        assertNotNull(ironSmelt);
        assertEquals("iron_ingot", ironSmelt.outputId());

        var glassSmelt = cat.findSmeltingRecipe("glass", Map.of("sand", 4));
        assertNotNull(glassSmelt);
        assertEquals("glass", glassSmelt.outputId());
        assertEquals("sand", glassSmelt.pickInputFrom(Map.of("sand", 4)));

        var steakSmelt = cat.findSmeltingRecipe("raw_meat", Map.of("beef", 3));
        assertNotNull(steakSmelt);
        assertEquals("cooked_beef", steakSmelt.outputId());
    }
}
