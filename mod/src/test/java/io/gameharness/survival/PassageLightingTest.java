package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.GuiHands.RecipeId;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class PassageLightingTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void stairsAreLitBeforeTheNextWallReachesNearZero() {
        // One horizontal and one vertical block of attenuation per tread.
        int previous = 0, torches = 0;
        for (int step = 1; step <= 16; step++) {
            int light = 14 - 2 * (step - previous);
            assertTrue(light >= 6);
            if (PassageLighting.dark(0, light)) {
                previous = step;
                torches++;
            }
        }
        assertEquals(4, torches);
        assertFalse(PassageLighting.dark(8, 0));
        assertFalse(PassageLighting.dark(0, 12));
        assertTrue(PassageLighting.dark(2, 1));
    }

    @Test void aClickNeedsAnActualTorchAndFailedAimingYieldsToTheRoute() {
        var light = new PassageLighting();
        var first = BlockPos.ORIGIN;
        light.attempt(first, 10, true);
        assertEquals(first, light.pending());
        assertFalse(light.observe(Blocks.AIR.getDefaultState(), 11));
        assertFalse(light.ready(12));
        assertFalse(light.observe(Blocks.COBBLESTONE.getDefaultState(), 18));
        assertTrue(light.ready(18));
        light.attempt(first, 19, true);
        assertTrue(light.observe(Blocks.WALL_TORCH.getDefaultState(), 20));
        assertNull(light.pending());
        assertFalse(light.ready(21));
        for (int tick = 40; tick < 54; tick++) light.attempt(first, tick, false);
        assertFalse(light.ready(54));
        assertTrue(light.ready(80));
        light.attempt(first, 80, true);
        light.reset();
        assertNull(light.pending());
        assertTrue(light.ready(1));
    }

    @Test void aShortSupplyCanUseOneFreeSlotWithoutSpendingTheLastHandle() {
        var pack = new PlayerInventory(null);
        for (int i = 0; i < 35; i++) pack.setStack(i, new ItemStack(Items.DIRT, 64));
        pack.setStack(0, new ItemStack(Items.COAL, 4));
        pack.setStack(1, new ItemStack(Items.STICK, 4));
        var handler = new PlayerScreenHandler(pack, false, null);
        int batches = PassageLighting.batches(0, 4, 4, 0, 0);
        var first = CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, batches, false, false);
        assertNull(first.blocker());
        assertEquals(RecipeId.TORCH, first.recipe());
        assertEquals(2, first.executions());
        assertEquals(1, PassageLighting.batches(2, 4, 3, 0, 0));
        assertEquals(0, PassageLighting.batches(3, 4, 4, 0, 0));
        assertEquals(0, PassageLighting.batches(0, 4, 2, 0, 0));
        assertEquals(0, PassageLighting.batches(0, 0, 4, 0, 0));
    }

    @Test void aLogCanSupplyHandlesWhenTheirWholeCraftChainFits() {
        var pack = new PlayerInventory(null);
        var handler = new PlayerScreenHandler(pack, false, null);
        pack.setStack(0, new ItemStack(Items.CHARCOAL, 3));
        pack.setStack(1, new ItemStack(Items.OAK_LOG, 3));
        int batches = PassageLighting.batches(1, 3, 0, 0, 3);
        assertEquals(2, batches);
        assertEquals(RecipeId.PLANKS, CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, batches, false, false).recipe());
        for (int i = 2; i < 36; i++) pack.setStack(i, new ItemStack(Items.DIRT, 64));
        assertEquals(CraftCapacity.FULL, CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, batches, false, false).blocker());
    }

    private static Task order(TaskKind kind, String target, int count) {
        return new Task("work", kind, target, count, null, true, "model");
    }

    @Test void topUpWhileThereIsStillLightButRespectTheCookAndIdleBoundary() {
        var digging = order(TaskKind.DIG_DOWN, "-54", -54);
        assertTrue(PassageLighting.supplyWindow(digging, 0, 9));
        assertFalse(PassageLighting.dark(0, 9));
        assertFalse(PassageLighting.supplyWindow(order(TaskKind.EXPLORE, "inspect", 1), 0, 0));
        assertFalse(PassageLighting.supplyWindow(order(TaskKind.CAST_PORTAL, "shore", 1), 0, 0));
        assertFalse(PassageLighting.supplyWindow(null, 0, 0));
        var cook = List.of(order(TaskKind.SMELT, "iron_ingot", 9));
        assertEquals(0, PassageLighting.availableFuel(2, cook));
        assertEquals(1, PassageLighting.availableFuel(3, cook));
    }

    @Test void aLongDigCanPrepareASpareOnlyWhenAllUsefulPicksAreNearlySpent() {
        var pack = new SimpleInventory(41);
        var worn = new ItemStack(Items.STONE_PICKAXE);
        worn.setDamage(worn.getMaxDamage() - 6);
        pack.setStack(0, worn);
        pack.setStack(1, new ItemStack(Items.CRAFTING_TABLE));
        var dig = order(TaskKind.DIG_DOWN, "-54", -54);
        assertTrue(PassageLighting.needsSpare(dig, -32, pack, List.of(), 3));
        assertFalse(PassageLighting.needsSpare(dig, -51, pack, List.of(), 3));
        assertFalse(PassageLighting.needsSpare(dig, -32, pack, List.of(order(TaskKind.MINE_STONE, "stone", 8)), 9));
        assertFalse(PassageLighting.needsSpare(dig, -32, pack, List.of(order(TaskKind.CRAFT, "shield", 1)), 40));
        assertFalse(PassageLighting.needsSpare(order(TaskKind.NAVIGATE, "stairs", 2), -32, pack, List.of(), 12));
        pack.setStack(15, new ItemStack(Items.IRON_PICKAXE));
        assertFalse(PassageLighting.needsSpare(dig, -32, pack, List.of(), 3));
    }
}
