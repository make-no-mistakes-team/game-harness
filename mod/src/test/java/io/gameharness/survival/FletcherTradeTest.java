package io.gameharness.survival;

import io.gameharness.survival.FletcherMenu.Balance;
import io.gameharness.survival.FletcherMenu.Budget;
import io.gameharness.survival.FletcherMenu.Page;
import io.gameharness.survival.FletcherMenu.Quote;
import io.gameharness.survival.TaskRunner.Task;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import net.minecraft.client.gui.screen.ingame.MerchantScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.MerchantScreenHandler;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.village.TradeOffer;
import net.minecraft.village.TradedItem;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

final class FletcherTradeTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final PlayerInventory pack = new PlayerInventory(null);
    private final MerchantScreenHandler handler = new MerchantScreenHandler(1, pack);
    private final TradeOffer sticks = new TradeOffer(new TradedItem(Items.STICK, 32), new ItemStack(Items.EMERALD), 16, 2, .05f);
    private final TradeOffer arrows = new TradeOffer(new TradedItem(Items.EMERALD), new ItemStack(Items.ARROW, 16), 12, 1, .05f);
    private static final Page LIST = new Page(0, 2, 0), BUY = new Page(0, 2, 1);
    private final ArrayDeque<Task> queue = new ArrayDeque<>();
    private boolean live = true;
    private FletcherMenu menu;

    private void open(int stock, int buy, int sell) {
        menu = new FletcherMenu(handler, pack, new Budget(stock, buy, sell),
            (item, held) -> SupplyReserve.free(item, held, null, queue, pack), () -> live);
        handler.getRecipes().addAll(List.of(sticks, arrows));
        assertNull(menu.next(LIST));
        handler.updateSlotStacks(1, handler.getStacks(), ItemStack.EMPTY);
    }

    private Quote select(Page page) {
        var q = menu.next(page);
        assertNotNull(q, menu.reason());
        assertEquals(page.selected(), q.row());
        // Vanilla's offer button calls these two on the client handler.
        handler.setRecipeIndex(q.row());
        handler.switchTo(q.row());
        assertTrue(menu.loaded(page, q));
        return q;
    }

    // No world/network. Drive the real merchant slots through the observed
    // stages of a single vanilla pickup, then use the normal cursor planner.
    private void take(Page page, Quote q) {
        assertTrue(menu.take(page, q));
        assertFalse(menu.take(page, q));
        var input = handler.getSlot(0).getStack().copy();
        assertTrue(handler.getRecipes().get(q.row()).depleteBuyItems(input, ItemStack.EMPTY));
        handler.setCursorStack(handler.getSlot(2).getStack().copy());
        handler.getSlot(0).setStack(input);
        assertTrue(menu.hasResult());
        assertFalse(menu.confirm(false));
        assertNull(menu.next(page));
    }

    private void stow() {
        var action = GuiHands.GuiAction.stow(handler, pack);
        assertNotNull(action);
        assertEquals(GuiHands.ClickKind.LEFT, action.kind());
        assertTrue(action.ready(handler));
        action.slot().setStack(action.expectedCursor().copyWithCount(action.cursorCount() + action.slotCount()));
        handler.setCursorStack(ItemStack.EMPTY);
        assertTrue(action.stowed(handler));
        assertTrue(menu.confirm(false));
    }

    @Test void visibleRowsMatchVanillaLayoutAndScrollOffset() {
        class Screen extends MerchantScreen {
            Screen(MerchantScreenHandler h, PlayerInventory p) {
                super(h, p, Text.empty());
                width = 400;
                height = 250;
                init();
            }
        }
        open(16, 1, 0);
        Screen screen = new Screen(handler, pack);
        assertEquals(0, GuiHands.page(screen).rows());
        var buttons = screen.children().stream().filter(ButtonWidget.class::isInstance)
            .map(ButtonWidget.class::cast).toList();
        assertEquals(7, buttons.size());
        buttons.getFirst().visible = true;
        buttons.get(1).visible = true;
        assertEquals(LIST, GuiHands.page(screen));
        for (int i = 0; i < 6; i++) handler.getRecipes().add(arrows.copy());
        for (var b : buttons) b.visible = true;
        screen.mouseScrolled(100, 100, 0, -1);
        assertEquals(new Page(1, 7, 0), GuiHands.page(screen));
    }

    @Test void oneEmeraldPaysForOneBundleEvenWhenVanillaStagesTheWholeStack() {
        pack.setStack(2, new ItemStack(Items.EMERALD, 9));
        pack.setStack(8, new ItemStack(Items.ARROW, 16));
        open(24, 4, 0);
        var q = select(BUY);
        assertEquals(9, handler.getSlot(0).getStack().getCount());
        assertEquals(0, pack.count(Items.EMERALD));
        assertFalse(menu.spent());
        take(BUY, q);
        assertFalse(menu.purchased());
        stow();
        assertTrue(menu.purchased());
        assertNull(menu.next(BUY));
        assertTrue(menu.enough());
        assertFalse(menu.confirm(true), "wait for unused emeralds on close");
        pack.setStack(2, handler.getSlot(0).getStack().copy());
        assertTrue(menu.confirm(true));
        assertEquals(new Balance(0, 8, 32), Balance.read(pack, null));
        assertTrue(menu.report().contains("spent 1 emerald for 16 arrows"));
    }

    @Test void aSecondBundleRequiresAnotherClickAfterAConfirmedFirstPurchase() {
        pack.setStack(2, new ItemStack(Items.EMERALD, 2));
        open(32, 2, 0);
        var quote = select(BUY);
        take(BUY, quote);
        stow();
        assertFalse(menu.enough());
        assertEquals(quote, menu.next(BUY));
        assertTrue(menu.loaded(BUY, quote));
        take(BUY, quote);
        stow();
        assertNull(menu.next(BUY));
        assertTrue(menu.confirm(true));
        assertTrue(menu.enough());
        assertEquals("spent 2 emeralds for 32 arrows", menu.report());
    }

    @Test void losingTheArrowOfferAfterSellingLeavesAnExplicitPartialBalance() {
        pack.setStack(1, new ItemStack(Items.STICK, 32));
        open(16, 1, 32);
        take(LIST, select(LIST));
        stow();
        arrows.disable();
        assertNull(menu.next(LIST));
        assertTrue(menu.confirm(true));
        assertTrue(menu.spent());
        assertFalse(menu.purchased());
        assertFalse(menu.enough());
        assertEquals("sold 32 sticks for 1 emerald, no arrows purchased", menu.report());
    }

    @Test void sellOnlyTheShortfallAndVerifyBothDebitsAndBothGains() {
        pack.setStack(1, new ItemStack(Items.STICK, 64));
        open(32, 1, 64);
        take(LIST, select(LIST));
        stow();
        assertEquals(new Balance(32, 1, 0), Balance.read(pack, handler));
        assertFalse(menu.purchased());
        take(BUY, select(BUY));
        stow();
        assertTrue(menu.confirm(true));
        assertEquals(new Balance(32, 0, 16), Balance.read(pack, null));
        assertNull(menu.next(BUY));
        assertFalse(menu.enough());
        assertEquals("emerald limit reached", menu.reason());
        assertTrue(menu.report().contains("sold 32 sticks for 1 emerald"));
    }

    @Test void doNotSellForAHiddenLockedOrTwoIngredientPurchase() {
        pack.setStack(1, new ItemStack(Items.STICK, 64));
        open(16, 1, 64);
        assertNull(menu.next(new Page(0, 1, 0)));
        arrows.disable();
        assertNull(menu.next(LIST));
        handler.getRecipes().set(1, new TradeOffer(new TradedItem(Items.EMERALD),
            Optional.of(new TradedItem(Items.FLINT)), new ItemStack(Items.ARROW, 16), 10, 1, .05f));
        assertNull(menu.next(LIST));
        assertFalse(menu.spent());
    }

    @Test void buyOnlyAndLiveStockReservationsApplyBeforeAndAfterSelection() {
        pack.setStack(1, new ItemStack(Items.STICK, 32));
        open(16, 2, 0);
        assertNull(menu.next(LIST));
        pack.setStack(2, new ItemStack(Items.EMERALD));
        menu = new FletcherMenu(handler, pack, new Budget(16, 2, 0),
            (item, held) -> SupplyReserve.free(item, held, null, queue, pack), () -> live);
        var q = select(BUY);
        queue.add(new Task("save", GATHER_BLOCK, "emerald", 1, null, true, "model"));
        assertFalse(menu.take(BUY, q));
        queue.clear();
        live = false;
        assertFalse(menu.take(BUY, q));
        assertFalse(menu.spent());
    }

    @Test void neverSellToFundAReservedEmeraldOrBuyAnAlreadyEquippedStack() {
        pack.setStack(1, new ItemStack(Items.STICK, 64));
        open(16, 1, 64);
        queue.add(new Task("save", GATHER_BLOCK, "emerald", 1, null, true, "model"));
        assertNull(menu.next(LIST));
        assertEquals("emerald proceeds needed for another order", menu.reason());
        assertTrue(menu.report().contains("16 arrows for 1 emerald"));
        queue.clear();
        pack.setStack(PlayerInventory.OFF_HAND_SLOT, new ItemStack(Items.ARROW, 16));
        menu = new FletcherMenu(handler, pack, new Budget(16, 1, 64), GuiHands.UNLIMITED, () -> live);
        assertNull(menu.next(LIST));
        assertTrue(menu.enough());
        assertFalse(menu.spent());
    }

    @Test void noStickSaleCanStripTheNextToolOrExceedTheExplicitCap() {
        pack.setStack(1, new ItemStack(Items.STICK, 32));
        open(16, 1, 32);
        queue.add(new Task("pick", CRAFT, "iron_pickaxe", 1, null, true, "model"));
        assertNull(menu.next(LIST));
        queue.clear();
        sticks.setSpecialPrice(1);
        assertNull(menu.next(LIST));
        sticks.setSpecialPrice(-4);
        var sale = select(LIST);
        assertEquals(28, sale.price());
        sticks.setSpecialPrice(0);
        assertFalse(menu.take(LIST, sale));
        assertFalse(menu.spent());
    }

    @Test void rejectWrongRowPriceChangeAndRetirementAtPointerContact() {
        pack.setStack(3, new ItemStack(Items.EMERALD, 4));
        open(32, 2, 32);
        var q = select(BUY);
        assertFalse(menu.take(LIST, q));
        assertFalse(menu.take(new Page(0, 1, 1), q));
        arrows.setSpecialPrice(1);
        assertFalse(menu.take(BUY, q));
        arrows.setSpecialPrice(0);
        live = false;
        assertFalse(menu.take(BUY, q));
        assertFalse(menu.spent());
    }

    @Test void aPickupAloneCannotCloseAnExchangeAndAnInterruptedResultIsNeverReplayed() {
        pack.setStack(3, new ItemStack(Items.EMERALD));
        open(32, 2, 0);
        var q = select(BUY);
        assertTrue(menu.take(BUY, q));
        pack.setStack(4, new ItemStack(Items.ARROW, 16));
        assertFalse(menu.confirm(false), "missing debit");
        assertFalse(menu.purchased());
        live = false;
        handler.getSlot(0).setStack(ItemStack.EMPTY);
        assertTrue(menu.confirm(true));
        assertTrue(menu.purchased());
        assertFalse(menu.take(BUY, q));
        assertFalse(menu.enough());
    }

    @Test void reservePhysicalRoomForTheReturnAndRefuseAnUnfundedBundle() {
        for (int i = 0; i < 36; i++) pack.setStack(i, new ItemStack(Items.COBBLESTONE, 64));
        pack.setStack(3, new ItemStack(Items.EMERALD, 9));
        open(16, 1, 0);
        assertNull(menu.next(LIST));
        pack.setStack(4, ItemStack.EMPTY);
        var q = select(BUY);
        assertTrue(CraftCapacity.canClose(handler, pack));
        pack.setStack(3, new ItemStack(Items.IRON_AXE));
        assertFalse(menu.take(BUY, q), "the only vacancy must hold the change");
        pack.setStack(4, new ItemStack(Items.IRON_PICKAXE));
        assertFalse(CraftCapacity.canClose(handler, pack));
        assertFalse(menu.spent());
    }

    @Test void explicitDirectOrderSurvivesTheWireAndRejectsBadLimitsAndOtherVisits() {
        String wire = """
            {"v":2,"run":"current","planId":"f","basisLife":2,"basisVisit":4,"basisTick":40,
             "basisDimension":"minecraft:overworld","basisWorkIds":[],"replaceQueue":false,"goalComplete":false,
             "tasks":[{"kind":"trade","target":"arrow:2:64","count":32,"x":1,"y":63,"z":-3,"dependsOnPrevious":false}]}
            """;
        var gui = new GuiHands(null);
        var actor = new TaskRunner(null, null, null, new Pathfinder(), new RouteExecutor(null, null, null), gui,
            new SurvivalReflexes(null, null, null, gui, null), null, null, null, "custom");
        var plan = StrategistBridge.parsePlan(wire, "current");
        assertFalse(plan.admit(actor, 2, "minecraft:overworld", 5, 50).accepted());
        assertTrue(plan.admit(actor, 2, "minecraft:overworld", 4, 50).accepted());
        assertEquals(new Task("f-1", TRADE, "arrow:2:64", 32, new BlockPos(1, 63, -3), true, "model"),
            actor.queuedTasks().getFirst());
        for (var bad : List.of("arrow", "arrow:0:1", "arrow:9:0", "arrow:2:-1", "arrow:2:257", "bow:1:0", "arrow:1:1:1"))
            assertFalse(StrategistBridge.parsePlan(wire.replace("arrow:2:64", bad), "current").invalid().isEmpty());
        assertFalse(StrategistBridge.parsePlan(wire.replace("32", "129"), "current").invalid().isEmpty());
        actor.resetForLife();
        assertTrue(actor.queuedTasks().isEmpty());
    }

    @Test void changedBudgetAndSightingCannotDuplicateAnOutstandingOrUnseenPayment() {
        var jobs = new OrderLedger();
        var task = new Task("a", TRADE, "arrow:1:0", 16, null, true, "model");
        var other = new Task("b", TRADE, "arrow:4:64", 48, BlockPos.ORIGIN, true, "model");
        jobs.admit(null, false, queue, List.of(task, other), true, Set.of(), 10, 20, t -> false, r -> {});
        assertSame(task, queue.removeFirst());
        assertTrue(queue.isEmpty());
        var revised = jobs.admit(task, false, queue, List.of(other), true, Set.of("a"), 20, 31, t -> false, r -> {});
        assertEquals("blocked", revised.admission().dispositions().getFirst().status());
        jobs.finish(task, queue, "partial", "sale without arrows", 50, t -> false, r -> {});
        var stale = jobs.admit(null, false, queue, List.of(other), true, Set.of(), 40, 60, t -> false, r -> {});
        assertEquals("blocked", stale.admission().dispositions().getFirst().status());
        assertTrue(queue.isEmpty());
    }
}
