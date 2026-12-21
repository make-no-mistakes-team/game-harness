package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.block.Blocks;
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
        VanillaTags.load();
    }

    @Test void newSmeltOrdersProtectTheirVanillaInputsAtPreviewAndAtClick() {
        var pack = new PlayerInventory(null);
        var screen = GenericContainerScreenHandler.createGeneric9x3(1, pack);
        var slot = screen.slots.stream().filter(s -> s.inventory == pack && s.getIndex() == 21).findFirst().orElseThrow();
        pack.setStack(0, new ItemStack(Items.COBBLESTONE, 64));
        pack.setStack(1, new ItemStack(Items.COBBLESTONE, 64));
        for (var item : List.of(Items.RAW_COPPER, Items.SAND, Items.RED_SAND)) {
            pack.setStack(21, new ItemStack(item, 3));
            var before = new InventoryTriage.Stock("custom");
            var plan = new InventoryTriage.Discard(21, pack.getStack(21).copy());
            var click = plan.beforePreview(pack, before).action(slot);
            assertTrue(click.ready(screen));
            var after = new InventoryTriage.Stock("custom");
            String target = item == Items.RAW_COPPER ? "minecraft:copper_ingot" : "glass";
            after.reserve(new TaskRunner.Task("new", TaskRunner.TaskKind.SMELT, target, 3, null, true, "model"));
            assertTrue(click.ready(screen), "The gesture remains physically possible");
            assertNull(plan.beforePreview(pack, after));
            assertFalse(InventoryTriage.stillDisposable(pack, after, 21));
        }
    }

    @Test void anIdleSmeltOnlyReservesMaterialsWhileThePermissionRemains() {
        var pack = new PlayerInventory(null);
        pack.setStack(22, new ItemStack(Items.RAW_COPPER, 3));
        var options = new FieldWork();
        options.accept("top", false, List.of(new FieldWork.Rule(FieldWork.When.IDLE, TaskRunner.TaskKind.SMELT, "raw_copper", 3)));
        var before = new InventoryTriage.Stock("custom");
        options.protectSmelts(before);
        assertFalse(InventoryTriage.stillDisposable(pack, before, 22));
        options.accept("clear", false, List.of());
        var after = new InventoryTriage.Stock("custom");
        options.protectSmelts(after);
        assertTrue(InventoryTriage.stillDisposable(pack, after, 22));
    }

    @Test void aPickupThatUsesTheLastSlotCancelsTheOutstandingWorkspaceThrow() {
        var pack = new PlayerInventory(null);
        for (int i = 0; i < 36; i++) pack.setStack(i, new ItemStack(Items.DIAMOND, 64));
        pack.setStack(10, new ItemStack(Items.BONE));
        var job = new WorkstationRecovery(BlockPos.ORIGIN, Items.FURNACE, 0);
        assertEquals(WorkstationRecovery.Step.MAKE_ROOM,
            job.next(Blocks.AIR.getDefaultState(), pack, false, 0));
        var plan = new InventoryTriage.Discard(10, pack.getStack(10).copy());
        var stock = new InventoryTriage.Stock("custom");
        assertTrue(job.needsRoom(pack));
        assertNotNull(plan.beforePreview(pack, stock));
        pack.setStack(12, new ItemStack(Items.FURNACE, 64));
        assertFalse(job.needsRoom(pack));
        stock.keepAll();
        assertNull(plan.beforePreview(pack, stock));
        assertFalse(InventoryTriage.stillDisposable(pack, stock, 10));
    }

    @Test
    void anExplicitThrowBudgetLimitsSurplusWithoutSacrificingSupplies() {
        var slots = new ArrayList<InventoryTriage.SlotInfo>();
        for (int i = 0; i < 7; i++) {
            slots.add(new InventoryTriage.SlotInfo(i, "cobblestone", i == 6 ? 23 : 64, false, false, true));
        }
        for (String id : List.of("chicken", "raw_gold", "gold_ingot", "emerald", "enchanted_book", "iron_pickaxe")) {
            slots.add(new InventoryTriage.SlotInfo(slots.size(), id, 1, false, false, false));
        }
        var stock = new InventoryTriage.Stock("nether_portal");
        assertTrue(InventoryTriage.selectDiscardIndices(slots, stock, true, 0).isEmpty());
        var surplus = InventoryTriage.selectDiscardIndices(slots, stock, true, 20);
        assertEquals(5, surplus.size());
        assertEquals(6, surplus.getFirst());
        assertTrue(surplus.stream().allMatch(index -> index > 1 && index < 7));
    }

    @Test
    void discardFromTheStairCanWaitForARealOpeningUnlessSpaceIsLow() {
        var feet = new Vec3d(.5, -5, .5);
        assertTrue(InventoryTriage.needsCleanup(9, 278));
        for (int step = 0; step < 12; ++step) {
            int current = step;
            assertFalse(InventoryTriage.canTrim(9, 4, feet, 0, p -> p.getX() == 0 && p.getZ() >= current));
            feet = feet.add(0, -1, 1);
        }
        assertFalse(InventoryTriage.canTrim(9, 1, feet, 0, p -> true));
        assertTrue(InventoryTriage.canTrim(9, 4, feet, 0, p -> true));
        assertTrue(InventoryTriage.canTrim(4, 1, feet, 0, p -> false));
    }

    @Test
    void cuttingADiscardShelfCanGrowTheChosenStackBeforePreviewButNotAfterIt() {
        var pack = new PlayerInventory(null);
        var screen = GenericContainerScreenHandler.createGeneric9x3(1, pack);
        var slot = screen.slots.stream().filter(s -> s.inventory == pack && s.getIndex() == 21).findFirst().orElseThrow();
        for (int i = 0; i < 3; i++) pack.setStack(9 + i, new ItemStack(Items.COBBLESTONE, 64));
        pack.setStack(21, new ItemStack(Items.COBBLED_DEEPSLATE, 22));
        var stock = new InventoryTriage.Stock("nether_portal");
        var plan = new InventoryTriage.Discard(21, pack.getStack(21).copy());
        pack.getStack(21).increment(2);
        var aimed = plan.beforePreview(pack, stock);
        assertNotNull(aimed);
        var click = aimed.action(slot);
        assertTrue(click.ready(screen));
        pack.getStack(21).increment(1);
        assertFalse(click.ready(screen));
        stock.reserve(new TaskRunner.Task("stone", TaskRunner.TaskKind.MINE_STONE, "stone", 200, null, true, "model"));
        assertNull(plan.beforePreview(pack, stock));
        pack.setStack(21, new ItemStack(Items.DIAMOND));
        assertNull(plan.beforePreview(pack, new InventoryTriage.Stock("nether_portal")));
        assertFalse(click.ready(screen));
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
    void incidentalPickupMustFitWithoutUsingTheCraftingReserve() {
        var pack = new PlayerInventory(null);
        for (int i = 0; i < 31; i++) pack.setStack(i, new ItemStack(Items.COBBLESTONE, 64));
        pack.setStack(31, new ItemStack(Items.WHITE_WOOL, 63));
        assertTrue(InventoryTriage.canAccept(pack, new ItemStack(Items.WHITE_WOOL), true));
        assertFalse(InventoryTriage.canAccept(pack, new ItemStack(Items.WHITE_WOOL, 2), true));
        assertTrue(InventoryTriage.canAccept(pack, new ItemStack(Items.DIAMOND), false));
    }

    @Test
    void aPreviousBatchDoesNotProtectAnEntireNewMineLoadForFiveMinutes() {
        var memory = new InventoryTriage.DiscardMemory();
        var pack = new PlayerInventory(null);
        BlockPos at = BlockPos.ORIGIN;
        var stack = new ItemStack(Items.COBBLED_DEEPSLATE, 64);
        memory.record(stack, 256, at, 20);
        memory.record(stack, 192, at, 28);
        memory.record(stack, 128, at, 36);
        for (int i = 0; i < 4; i++) pack.setStack(i, stack.copy());
        assertTrue(memory.protects(pack, Items.COBBLED_DEEPSLATE, at, 70));
        assertFalse(memory.protects(pack, Items.COBBLED_DEEPSLATE, at.east(24), 1200));
    }

    @Test
    void sidePocketNeedsOnlyTwoWitnessedHeadCellsAndNeverCutsTheStairTread() {
        var feet = new Vec3d(0.5, -36, 0.5);
        var head = BlockPos.ofFloored(feet).up();
        var wall = new java.util.HashSet<>(List.of(head.west(), head.west(2)));
        var pocket = new InventoryTriage.Pocket(feet, 0, 0);
        assertEquals(head.west(), pocket.obstruction(p -> !wall.contains(p)));
        wall.remove(head.west());
        assertEquals(head.west(2), pocket.obstruction(p -> !wall.contains(p)));
        wall.clear();
        assertNull(pocket.obstruction(p -> !wall.contains(p)));
        assertTrue(InventoryTriage.clearThrowLane(feet, pocket.yaw(),
            p -> p.getX() >= -2 && p.getX() <= 0 && p.getZ() == 0));
        assertFalse(InventoryTriage.clearThrowLane(feet, pocket.yaw(), p -> p.getX() >= -1));
    }

    @Test
    void theDisposalShelfCanCutNaturalStoneButNotOreEquipmentOrPlacedCobble() {
        assertTrue(TaskRunner.disposableWall(Blocks.DEEPSLATE.getDefaultState()));
        for (var block : List.of(Blocks.DEEPSLATE_DIAMOND_ORE, Blocks.FURNACE, Blocks.COBBLESTONE,
                Blocks.GRAVEL, Blocks.WATER, Blocks.LAVA, Blocks.OBSIDIAN)) {
            assertFalse(TaskRunner.disposableWall(block.getDefaultState()));
        }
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
