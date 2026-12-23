package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskReceipt;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.enums.ChestType;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

final class ChestVisitTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private static final BlockPos SITE = new BlockPos(10, 64, 10);
    private final Task order = new Task("take", INTERACT_BLOCK, "chest", 1, SITE, true, "model");
    private final ChestVisit visit = new ChestVisit(order, SITE, Blocks.CHEST.getDefaultState(), 100);
    private final PlayerInventory pack = new PlayerInventory(null);
    private final GenericContainerScreenHandler handler = GenericContainerScreenHandler.createGeneric9x3(1, pack);
    private GenericContainerScreen screen = new GenericContainerScreen(handler, pack, Text.empty()) {
        @Override public void close() { screen = null; }
    };

    private CampTransfer open() {
        var job = visit.bind(handler, 101);
        assertNotNull(job);
        assertFalse(job.synced());
        assertFalse(visit.close(job, () -> fail("placeholder slots must not close a real chest")));
        handler.updateSlotStacks(1, handler.getStacks(), ItemStack.EMPTY);
        assertTrue(job.synced());
        return job;
    }

    private void take(CampTransfer job) {
        var move = job.next();
        assertNotNull(move);
        var action = move.quickAction();
        assertEquals(GuiHands.ClickKind.SHIFT_RESULT, action.kind());
        assertTrue(action.ready(handler));
        handler.quickMove(null, action.slot().id);
        assertTrue(job.confirm());
    }

    private ChestVisit.Result close(CampTransfer job) {
        assertNull(job.next());
        assertTrue(visit.close(job, () -> GuiHands.requestClose(screen, screen, handler, false, false)));
        assertNull(screen, "ordinary close precedes the actor's settlement");
        assertNotNull(visit.result());
        return visit.result();
    }

    @Test void confirmedTransfersSurviveClosureAndDoNotDrainTheNextAuthorizedOrder() {
        var orders = new OrderLedger();
        var queue = new ArrayDeque<Task>();
        var receipts = new ArrayList<TaskReceipt>();
        var next = new Task("leave", NAVIGATE, "camp", 2, SITE.east(20), true, "model", order.id());
        assertTrue(orders.admit(null, false, queue, List.of(order, next), true, Set.of(), 0, 1,
            t -> false, receipts::add).admission().accepted());
        assertSame(order, queue.removeFirst());
        var job = open();
        handler.getInventory().setStack(0, new ItemStack(Items.BREAD, 3));
        handler.getInventory().setStack(1, new ItemStack(Items.GOLD_INGOT));
        take(job);
        take(job);
        var result = close(job);
        assertEquals("completed", result.outcome());
        assertTrue(result.detail().contains("bread=3"));
        assertTrue(result.detail().contains("gold_ingot=1"));
        assertEquals(3, pack.count(Items.BREAD));
        assertNull(visit.bind(handler, 110));
        visit.cancel("late cleanup");
        assertSame(result, visit.result());
        orders.finish(order, queue, result.outcome(), result.detail(), 120, t -> false, receipts::add);
        assertEquals(1, receipts.size());
        assertEquals(order.id(), receipts.getFirst().id());
        assertSame(next, queue.removeFirst());
    }

    @Test void emptyIsNotLootAndAnotherOfferNeedsNewEvidence() {
        var job = open();
        pack.setStack(1, new ItemStack(Items.STONE_BRICK_SLAB));
        var result = close(job);
        assertEquals("partial", result.outcome());
        assertTrue(result.empty());
        assertTrue(result.detail().contains("no items collected"));
        var memory = new ChestVisit.Memory();
        memory.remember(visit, 5);
        memory.observe(SITE, 7, p -> Blocks.CHEST.getDefaultState());
        assertTrue(memory.depleted(SITE));
        assertFalse(memory.depleted(SITE.east()));
        memory.observe(SITE, 7, p -> Blocks.AIR.getDefaultState());
        assertFalse(memory.depleted(SITE));
        memory.remember(visit, 5);
        memory.observe(SITE.west(17), 5, p -> null);
        assertFalse(memory.depleted(SITE));
        memory.remember(visit, 5);
        memory.clear();
        assertTrue(memory.visited().isEmpty());
    }

    @Test void partialStackRequiresRoomBeforeAnOpportunisticRetry() {
        var job = open();
        for (int i = 0; i < 36; i++) pack.setStack(i, new ItemStack(Items.DIRT, 64));
        pack.setStack(0, new ItemStack(Items.BREAD, 63));
        handler.getInventory().setStack(0, new ItemStack(Items.BREAD, 5));
        take(job);
        var result = close(job);
        assertEquals("partial", result.outcome());
        assertFalse(result.empty());
        assertTrue(result.detail().contains("bread=1"));
        assertEquals(4, handler.getSlot(0).getStack().getCount());
        var memory = new ChestVisit.Memory();
        memory.remember(visit, 0);
        memory.observe(SITE, 0, p -> null);
        assertTrue(memory.visited().contains(SITE));
        memory.observe(SITE, 1, p -> null);
        assertFalse(memory.visited().contains(SITE));
    }

    @Test void anInterruptedVisitKeepsOnlyConfirmedMovesAndCannotBindAReplacementMenu() {
        var job = open();
        handler.getInventory().setStack(0, new ItemStack(Items.FLINT, 2));
        handler.getInventory().setStack(1, new ItemStack(Items.EMERALD));
        take(job);
        var preview = job.next().quickAction();
        handler.getInventory().setStack(1, new ItemStack(Items.DIRT));
        assertFalse(preview.ready(handler));
        assertFalse(job.confirm(), "losing the offered item alone is not collection");
        var other = GenericContainerScreenHandler.createGeneric9x3(1, pack);
        assertNull(visit.bind(other, 102));
        assertFalse(visit.close(new CampTransfer(other, GuiHands.CacheMode.PACK_ALL), () -> fail("wrong menu")));
        visit.cancel("inventory_slot_changed");
        assertEquals("partial", visit.result().outcome());
        assertTrue(visit.result().detail().contains("flint=2"));
        assertFalse(visit.result().detail().contains("emerald"));
        assertFalse(visit.close(job, () -> fail("already cancelled")));
        assertNotNull(screen);
    }

    @Test void aMissingMenuOrBlockedCloseCannotMasqueradeAsAConfirmedVisit() {
        var old = new ChestVisit(order, SITE, Blocks.CHEST.getDefaultState(), 1);
        assertNull(old.bind(handler, 100));
        var job = open();
        assertFalse(visit.close(job, () -> GuiHands.requestClose(screen, screen, handler, true, false)));
        assertNotNull(screen);
        assertEquals("partial", visit.result().outcome());
        assertFalse(visit.result().empty());
    }

    @Test void oneDoubleChestHasOneVisitAndBothHalvesRespectTheNextOrder() {
        var left = Blocks.CHEST.getDefaultState().with(ChestBlock.CHEST_TYPE, ChestType.LEFT);
        BlockPos other = ChestVisit.partner(SITE, left);
        var planned = new Task("other", INTERACT_BLOCK, "chest", 1, other, true, "model");
        assertTrue(ChestVisit.passBy(SITE, left, List.of(), p -> false));
        assertFalse(ChestVisit.passBy(SITE, left, List.of(planned), p -> false));
        assertFalse(ChestVisit.passBy(SITE, left, List.of(), other::equals));
        var visit = new ChestVisit(order, SITE, left, 1);
        assertNull(visit.bind(handler, 2), "a single menu does not match the paired blocks");
        var large = GenericContainerScreenHandler.createGeneric9x6(2, pack);
        var job = visit.bind(large, 2);
        large.updateSlotStacks(1, large.getStacks(), ItemStack.EMPTY);
        assertNull(job.next());
        assertTrue(visit.close(job, () -> true));
        var memory = new ChestVisit.Memory();
        memory.remember(visit, 5);
        assertTrue(memory.depleted(SITE));
        assertTrue(memory.depleted(other));
        memory.observe(SITE, 5, p -> Blocks.CHEST.getDefaultState());
        assertFalse(memory.depleted(SITE));
    }

    @Test void cancellationDuringCloseRetainsConfirmedItemsWithoutTurningIntoSuccess() {
        var job = open();
        handler.getInventory().setStack(0, new ItemStack(Items.GOLD_INGOT));
        take(job);
        assertFalse(visit.close(job, () -> {
            visit.cancel("interrupted");
            return true;
        }));
        assertEquals("partial", visit.result().outcome());
        assertTrue(visit.result().detail().contains("gold_ingot=1"));
        assertFalse(visit.result().empty());
    }

    @Test void aVillageWallCannotSettleAnApproachJustBecauseTheChestIsNearby() {
        var approach = new InteractionApproach();
        var sight = new Perception(null, false);
        var from = SITE.east(3).down();
        sight.recordObserved(SITE, Blocks.CHEST.getDefaultState(), false);
        for (int i = 0; i <= 2; i++) sight.recordObserved(SITE.east().north(i), Blocks.SANDSTONE.getDefaultState(), false);
        assertTrue(Pathfinder.Goal.interactReach(SITE, 3.2).isSatisfied(from.getX(), from.getY(), from.getZ()));
        var goal = approach.approach(from, SITE, sight::getObserved);
        assertFalse(goal.isSatisfied(from.getX(), from.getY(), from.getZ()));
        var wall = SITE.east(2);
        assertFalse(goal.isSatisfied(wall.getX(), wall.getY(), wall.getZ()));
        var inside = SITE.west();
        assertTrue(goal.isSatisfied(inside.getX(), inside.getY(), inside.getZ()));
        sight.recordObserved(SITE.east(), Blocks.AIR.getDefaultState(), false);
        assertTrue(goal.isSatisfied(wall.getX(), wall.getY(), wall.getZ()));
        assertFalse(goal.isSatisfied(from.getX(), from.getY(), from.getZ()));
        approach.clear();
        assertTrue(approach.approach(SITE.east(6), SITE, sight::getObserved)
            .isSatisfied(from.getX(), from.getY(), from.getZ()));
    }

    @Test void bothDoorHalvesNeedASightlineFromTheCandidateStance() {
        var sight = new Perception(null, false);
        var support = SITE.down();
        var from = support.south(3);
        for (var site : List.of(SITE, SITE.up())) {
            sight.recordObserved(site, Blocks.JUNGLE_DOOR.getDefaultState(), false);
            sight.recordObserved(site.south(), Blocks.SANDSTONE.getDefaultState(), false);
        }
        for (var site : List.of(SITE, SITE.up())) {
            var approach = new InteractionApproach();
            var goal = approach.approach(from, site, sight::getObserved);
            assertFalse(goal.isSatisfied(from.getX(), from.getY(), from.getZ()));
            assertFalse(goal.isSatisfied(from.getX(), from.getY() + 1, from.getZ()));
            var openSide = SITE.north(2);
            assertTrue(goal.isSatisfied(openSide.getX(), openSide.getY(), openSide.getZ()));
        }
    }

    @Test void steadyProgressBuysAnApproachButLapsDoNot() {
        var approach = new InteractionApproach();
        assertFalse(approach.stalled(SITE.north(27), SITE, 0));
        assertFalse(approach.stalled(SITE.north(16), SITE, 210));
        assertFalse(approach.stalled(SITE.north(15), SITE, 225));
        assertFalse(approach.stalled(SITE.north(19), SITE, 320));
        assertTrue(approach.stalled(SITE.north(15), SITE, 446));
        approach.clear();
        assertFalse(approach.stalled(SITE.north(18), SITE, 0));
        assertTrue(approach.stalled(SITE.north(18), SITE, 221));
    }
}
