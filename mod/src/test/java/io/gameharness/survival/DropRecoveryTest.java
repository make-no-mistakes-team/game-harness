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
import net.minecraft.util.math.Vec3d;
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
    void carryingStoneOnlyCostsAThrowWhenSpaceIsNeeded() {
        var slots = new ArrayList<InventoryTriage.SlotInfo>();
        for (int i = 0; i < 7; i++) {
            slots.add(new InventoryTriage.SlotInfo(i, "cobblestone", i == 6 ? 23 : 64, false, false, true));
        }
        for (String id : List.of("chicken", "raw_gold", "gold_ingot", "emerald", "enchanted_book", "iron_pickaxe")) {
            slots.add(new InventoryTriage.SlotInfo(slots.size(), id, 1, false, false, false));
        }
        assertTrue(InventoryTriage.selectDiscardIndices(slots, "nether_portal", true, 0).isEmpty());
        var surplus = InventoryTriage.selectDiscardIndices(slots, "nether_portal", true, 20);
        assertEquals(5, surplus.size());
        assertEquals(6, surplus.getFirst());
        assertTrue(surplus.stream().allMatch(index -> index > 1 && index < 7));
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
        discarded.record(new ItemStack(Items.COBBLESTONE, 8), 64, at, 10);
        assertTrue(discarded.near(Items.COBBLESTONE, at.east(3), 100));
        assertFalse(discarded.near(Items.DIAMOND, at, 100));
        assertFalse(discarded.near(Items.COBBLESTONE, at.east(20), 100));
        assertFalse(discarded.near(Items.COBBLESTONE, at, 6200));
    }

    @Test
    void returnedLootIsNotDiscardedAgainAfterMovingOrChangingSlots() {
        var memory = new InventoryTriage.DiscardMemory();
        BlockPos at = BlockPos.ORIGIN;
        var pack = new PlayerInventory(null);
        for (var item : List.of(Items.RAW_COPPER, Items.ARROW, Items.BONE, Items.OAK_SAPLING)) {
            var stack = new ItemStack(item, 5);
            memory.record(stack, 0, at, 20);
            pack.setStack(17, stack.copy());
            assertTrue(memory.protects(pack, item, at.east(8), 600));
            pack.setStack(26, pack.removeStack(17));
            assertTrue(memory.protects(pack, item, at.east(24), 2100));
            assertFalse(memory.protects(pack, item, at, 6030));
            pack.clear();
        }
    }

    @Test
    void aReboundInStockIsProtectedButMoreMiningCanEventuallyCreateNewSurplus() {
        var memory = new InventoryTriage.DiscardMemory();
        var pack = new PlayerInventory(null);
        pack.setStack(2, new ItemStack(Items.COBBLESTONE, 64));
        BlockPos at = BlockPos.ORIGIN;
        memory.record(new ItemStack(Items.COBBLESTONE, 6), 64, at, 100);
        assertTrue(memory.recentlyCleared(160));
        assertFalse(memory.recentlyCleared(700));
        pack.setStack(8, new ItemStack(Items.COBBLESTONE, 6));
        assertTrue(memory.protects(pack, Items.COBBLESTONE, at.east(32), 700));
        pack.getStack(8).increment(15);
        assertTrue(memory.protects(pack, Items.COBBLESTONE, at, 700));
        assertFalse(memory.protects(pack, Items.COBBLESTONE, at.east(32), 700));
        assertFalse(memory.protects(pack, Items.FLINT, at, 700));
    }

    @Test
    void disposalNeedsRoomOutsideTheForwardPathEvenWhenThePlayerIsOffCenter() {
        Vec3d feet = new Vec3d(0.9, 60, 0.5);
        // Looking south along a tunnel with a wall behind: don't toss forward
        // or skim the corner of the east wall.
        assertTrue(Float.isNaN(InventoryTriage.throwYaw(feet, 0, pos -> pos.getX() == 0 && pos.getZ() >= 0)));
        assertFalse(InventoryTriage.clearThrowLane(feet, 180, pos -> pos.getX() == 0));
        Vec3d center = new Vec3d(0.5, 60, 0.5);
        assertEquals(180f, Math.abs(InventoryTriage.throwYaw(center, 0, pos -> pos.getX() == 0)));
        assertFalse(InventoryTriage.clearThrowLane(center, 180, pos -> pos.getZ() != -2));
    }
}
