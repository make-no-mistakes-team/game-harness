package io.gameharness.survival;

import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.PlayerScreenHandler;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class InitialInventorySyncTest {
    @BeforeAll static void vanillaItems() { VanillaTags.load(); }

    @Test
    void anInheritedPickIsReadOnlyAfterTheFullServerInventoryPacket() {
        var inventory = new PlayerInventory(null);
        var handler = new PlayerScreenHandler(inventory, false, null) {
            // Recipe calculation needs a world, while this test exercises delivery of the full slot packet.
            @Override public void onContentChanged(net.minecraft.inventory.Inventory changed) {}
        };
        var witness = (AgentPlayerInventorySync) handler;
        assertFalse(witness.agent$inventorySynced());
        var slots = net.minecraft.util.collection.DefaultedList.ofSize(handler.slots.size(), ItemStack.EMPTY);
        slots.set(36, new ItemStack(Items.STONE_PICKAXE));
        handler.updateSlotStacks(1, slots, ItemStack.EMPTY);
        assertTrue(witness.agent$inventorySynced());
        assertTrue(inventory.getStack(0).isOf(Items.STONE_PICKAXE));
        assertFalse(((AgentPlayerInventorySync) new PlayerScreenHandler(new PlayerInventory(null), false, null)).agent$inventorySynced());
    }
}
