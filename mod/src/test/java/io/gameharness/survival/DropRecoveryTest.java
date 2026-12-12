package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class DropRecoveryTest {
    @BeforeAll
    static void bootstrapItems() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    @Test
    void trimsSevenStacksOfStoneBeforeRunningOutOfSlotsWithoutTossingFoodOrTreasure() {
        var slots = new ArrayList<InventoryTriage.SlotInfo>();
        for (int i = 0; i < 7; i++) {
            slots.add(new InventoryTriage.SlotInfo(i, "cobblestone", i == 6 ? 23 : 64, false, false, true));
        }
        for (String id : List.of("chicken", "raw_gold", "gold_ingot", "emerald", "enchanted_book", "iron_pickaxe")) {
            slots.add(new InventoryTriage.SlotInfo(slots.size(), id, 1, false, false, false));
        }
        var surplus = InventoryTriage.selectForSpace(slots, "nether_portal", true, 0);
        assertEquals(5, surplus.size());
        assertTrue(surplus.contains(6));
        assertFalse(surplus.contains(0));
        assertTrue(InventoryTriage.selectForSpace(slots, "nether_portal", true, 20).stream()
            .allMatch(index -> index > 0 && index < 7));
    }

    @Test
    void aLateSlotChangeCannotTurnATrashGestureIntoDroppingADiamond() {
        var pack = new PlayerInventory(null);
        var screen = GenericContainerScreenHandler.createGeneric9x3(1, pack);
        var slot = screen.slots.stream().filter(s -> s.inventory == pack && s.getIndex() == 12).findFirst().orElseThrow();
        pack.setStack(12, new ItemStack(Items.COBBLESTONE, 64));
        var discard = new InventoryTriage.Discard(12, pack.getStack(12).copy());
        var click = discard.action(slot);
        assertTrue(click.ready(screen));
        pack.setStack(12, new ItemStack(Items.DIAMOND));
        assertFalse(click.ready(screen));
    }

    @Test
    void aFreshThrowIsNotAPickupOrderButOtherLocationsAndLaterDropsRemainEligible() {
        var discarded = new InventoryTriage.DiscardMemory();
        BlockPos at = new BlockPos(-13, -20, -121);
        discarded.record(Items.COBBLESTONE, at, 10);
        assertTrue(discarded.near(Items.COBBLESTONE, at.east(3), 100));
        assertFalse(discarded.near(Items.DIAMOND, at, 100));
        assertFalse(discarded.near(Items.COBBLESTONE, at.east(20), 100));
        assertFalse(discarded.near(Items.COBBLESTONE, at, 6200));
    }
}
