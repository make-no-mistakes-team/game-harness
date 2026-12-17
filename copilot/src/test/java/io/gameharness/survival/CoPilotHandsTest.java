package io.gameharness.survival;

import java.lang.reflect.Method;
import java.util.List;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.slot.Slot;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.lwjgl.glfw.GLFW;

import static org.junit.jupiter.api.Assertions.*;

final class CoPilotHandsTest {
    @BeforeAll static void items() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    @Test
    void sharedHandsCannotOpenCloseOrNumberSwapWithKeyboardInput() throws Exception {
        // A null client would fail immediately if the shared implementation reached its keyboard path.
        var hands = new GuiHands(null);
        Method input = GuiHands.class.getDeclaredMethod("sendKey", int.class);
        input.setAccessible(true);
        for (int key : new int[]{GLFW.GLFW_KEY_E, GLFW.GLFW_KEY_ESCAPE, GLFW.GLFW_KEY_1, GLFW.GLFW_KEY_LEFT_SHIFT})
            assertDoesNotThrow(() -> input.invoke(hands, key));
    }

    @Test
    void unregisteredHandsCannotAcquireInputThroughTheMouseAdapter() {
        assertTrue(CoPilotGui.intercept(new Object(), null, null, 0, 0));
    }

    @Test
    void aBenchOrPickGoesToAnEmptyHotbarSlotEvenWhenBackpackSlotsComeFirst() {
        var inventory = new PlayerInventory(null);
        var backpack = new Slot(inventory, 9, 0, 0);
        var hotbar = new Slot(inventory, 0, 0, 0);
        var slots = List.of(backpack, hotbar);
        assertSame(hotbar, CoPilotGui.stowTarget(slots, inventory, new ItemStack(Items.CRAFTING_TABLE)));
        assertSame(hotbar, CoPilotGui.stowTarget(slots, inventory, new ItemStack(Items.STONE_PICKAXE)));
        assertSame(backpack, CoPilotGui.stowTarget(slots, inventory, new ItemStack(Items.STICK, 4)));
    }

    @Test
    void anExistingStackWinsUnlessTheWholeResultWouldOverflowIt() {
        var inventory = new PlayerInventory(null);
        inventory.setStack(9, new ItemStack(Items.OAK_PLANKS, 60));
        var backpack = new Slot(inventory, 9, 0, 0);
        var hotbar = new Slot(inventory, 0, 0, 0);
        assertSame(backpack, CoPilotGui.stowTarget(List.of(hotbar, backpack), inventory, new ItemStack(Items.OAK_PLANKS, 4)));
        inventory.setStack(9, new ItemStack(Items.OAK_PLANKS, 61));
        assertSame(hotbar, CoPilotGui.stowTarget(List.of(backpack, hotbar), inventory, new ItemStack(Items.OAK_PLANKS, 4)));
    }

    @Test
    void stowingNeverOverwritesOccupiedSlotsOrPlacesTheResultInAWorkstation() {
        var inventory = new PlayerInventory(null);
        inventory.setStack(0, new ItemStack(Items.IRON_PICKAXE));
        inventory.setStack(9, new ItemStack(Items.DIRT, 64));
        var station = new Slot(new SimpleInventory(1), 0, 0, 0);
        assertNull(CoPilotGui.stowTarget(List.of(station, new Slot(inventory, 0, 0, 0), new Slot(inventory, 9, 0, 0)),
            inventory, new ItemStack(Items.CRAFTING_TABLE)));
    }
}
