package io.gameharness.survival;

import io.gameharness.survival.mixin.AgentHandledScreenAccess;
import java.util.ArrayDeque;
import java.util.SplittableRandom;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.CraftingScreenHandler;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class GuiPreviewTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    // Use vanilla hit testing and release handling. Intercept outgoing slot
    // clicks so a cancelled release cannot spend anything unnoticed.
    private static class Table extends HandledScreen<CraftingScreenHandler> {
        int clicks, closes;

        @Override public void close() { closes++; }

        Table(CraftingScreenHandler handler, PlayerInventory pack) {
            super(handler, pack, Text.empty());
        }

        @Override protected void drawBackground(DrawContext context, float delta, int x, int y) {}

        @Override protected void onMouseClick(Slot slot, int id, int button, SlotActionType type) {
            clicks++;
        }
    }

    @Test
    void releaseRequiresTheSameHandlerCursorLayoutAndEverySelectedCell() {
        var pack = new PlayerInventory(null);
        var handler = new CraftingScreenHandler(1, pack);
        var table = new Table(handler, pack);
        var input = (AgentHandledScreenAccess) table;
        var grid = handler.getInputSlots();
        Slot a = grid.get(0), b = grid.get(1);
        var held = new ItemStack(Items.COBBLESTONE, 8);
        var drag = new GuiHands.GuiAction(new Slot[]{a, b}, held.copy(), 0, held.getCount());
        handler.setCursorStack(held);
        input.agent$setCursorDragging(true);
        input.agent$setCancelNextRelease(false);
        var selected = input.agent$cursorDragSlots();
        selected.add(a);
        int x = b.x + 8, y = b.y + 8;
        assertFalse(drag.canReleaseDrag(handler, input, x, y));
        selected.add(b);
        assertTrue(drag.canReleaseDrag(handler, input, x, y));
        assertFalse(drag.canReleaseDrag(handler, input, x - 18, y));
        var replacement = new CraftingScreenHandler(handler.syncId, pack);
        replacement.setCursorStack(held.copy());
        assertFalse(drag.canReleaseDrag(replacement, input, x, y));
        selected.add(grid.get(2));
        assertFalse(drag.canReleaseDrag(handler, input, x, y));
        selected.remove(grid.get(2));
        a.setStack(new ItemStack(Items.DIRT));
        assertFalse(drag.canReleaseDrag(handler, input, x, y));
        a.setStack(ItemStack.EMPTY);
        held.decrement(1);
        assertFalse(drag.canReleaseDrag(handler, input, x, y));
        held.increment(1);
        assertTrue(drag.canReleaseDrag(handler, input, x, y));

        GuiHands.cancelPreview(input);
        assertFalse(input.agent$cursorDragging());
        assertTrue(selected.isEmpty());
        assertFalse(drag.canReleaseDrag(handler, input, x, y));
        table.mouseReleased(x, y, 1);
        assertEquals(0, table.clicks);
        assertEquals(8, handler.getCursorStack().getCount());
    }

    @Test
    void offCenterPressAndSkippedDragFramesHitOnlyTheRequestedVanillaSlots() {
        var pack = new PlayerInventory(null);
        var handler = new CraftingScreenHandler(1, pack);
        var input = (AgentHandledScreenAccess) new Table(handler, pack);
        var grid = handler.getInputSlots();
        var held = new ItemStack(Items.COBBLESTONE, 8);
        handler.setCursorStack(held);
        for (int seed = 0; seed < 96; seed++) {
            Slot[] path = {grid.get(0), grid.get(1), grid.get(seed % 2 == 0 ? 2 : 4)};
            var action = new GuiHands.GuiAction(path, held.copy(), 0, held.getCount());
            var pointer = new AgentGuiPointer(new SplittableRandom(seed));
            pointer.planTransfer(0, 144, 146, path[0].x, path[0].y, 2, 2, path[1].x + 8, path[1].y + 8);
            long now = 0;
            while (!pointer.ready() && now < 800_000_000L) pointer.advance(now += 17_000_000L);
            assertTrue(pointer.ready());
            assertSame(path[0], input.agent$slotAt(pointer.x, pointer.y));

            input.agent$setCursorDragging(true);
            var stroke = pointer.stroke(now, path);
            int visited = 0;
            while (!stroke.finished() && now < 3_000_000_000L) {
                now += visited == 1 ? 180_000_000L : 17_000_000L;
                while (stroke.sample(now)) {
                    var hit = input.agent$slotAt(stroke.x, stroke.y);
                    if (input.agent$cursorDragSlots().add(hit)) assertSame(path[visited++], hit);
                    assertSame(path[visited - 1], hit);
                }
            }
            assertTrue(stroke.finished());
            assertTrue(action.canReleaseDrag(handler, input, stroke.x, stroke.y));
            GuiHands.cancelPreview(input);
            assertFalse(action.canReleaseDrag(handler, input, stroke.x, stroke.y));
        }
    }

    @Test
    void rescueCanExchangeWaterWithoutEverHoldingAStackOnTheCursor() {
        var pack = new PlayerInventory(null);
        var screen = new PlayerScreenHandler(pack, false, null);
        pack.setStack(10, new ItemStack(Items.WATER_BUCKET));
        for (int i = 0; i < 9; i++) pack.setStack(i, new ItemStack(Items.COBBLESTONE));
        var swap = GuiHands.InventorySwap.find(screen, pack, stack -> stack.isOf(Items.WATER_BUCKET), false);
        var actions = new ArrayDeque<GuiHands.GuiAction>();
        swap.enqueue(actions, true);
        assertEquals(1, actions.size());
        var action = actions.getFirst();
        assertEquals(GuiHands.ClickKind.SWAP, action.kind());
        assertTrue(action.ready(screen) && swap.ready(screen));
        assertFalse(swap.ready(new PlayerScreenHandler(pack, false, null)));
        swap.target().setStack(new ItemStack(Items.DIAMOND));
        assertFalse(swap.ready(screen));
        assertTrue(screen.getCursorStack().isEmpty());
    }

    @Test
    void aRevokedFurnaceLoadPreservesTheCursorAndLeavesCollectionAlone() {
        var pack = new PlayerInventory(null);
        var handler = new PlayerScreenHandler(pack, false, null);
        for (int i = 0; i < PlayerInventory.MAIN_SIZE; i++) pack.setStack(i, new ItemStack(Items.STONE, 64));
        handler.setCursorStack(new ItemStack(Items.RAW_IRON, 2));
        assertEquals(GuiHands.FurnaceHandoff.RECOVER, GuiHands.furnaceHandoff(1, null, handler, pack));
        assertEquals(GuiHands.FurnaceHandoff.KEEP, GuiHands.furnaceHandoff(0, null, handler, pack));
        assertEquals(GuiHands.FurnaceHandoff.RECOVER,
            GuiHands.furnaceHandoff(0, GuiHands.RecipeId.PLANKS, handler, pack));
        assertEquals(2, handler.getCursorStack().getCount());
        pack.setStack(10, new ItemStack(Items.RAW_IRON, 62));
        assertEquals(GuiHands.FurnaceHandoff.CLOSE, GuiHands.furnaceHandoff(1, null, handler, pack));
        assertEquals(2, handler.getCursorStack().getCount());
        assertEquals(62, pack.getStack(10).getCount());
    }

    @Test
    void twoCellSwipesCarryThroughTheLastCellWithoutSkippingTheFirst() {
        var pack = new PlayerInventory(null);
        var handler = new CraftingScreenHandler(1, pack);
        var input = (AgentHandledScreenAccess) new Table(handler, pack);
        var grid = handler.getInputSlots();
        var first = grid.get(4);
        for (int index : new int[]{1, 3, 5, 7}) {
            var last = grid.get(index);
            double ux = (last.x - first.x) / 18d, uy = (last.y - first.y) / 18d;
            for (int seed = 0; seed < 40; seed++) {
                double offset = seed % 2 == 0 ? 5.9 : -5.9;
                var stroke = new AgentGuiPointer.Stroke(0, new Slot[]{first, last},
                    first.x + 8 + ux * offset, first.y + 8 + uy * offset, first.x, first.y,
                    160 * ux, 160 * uy, new SplittableRandom(seed));
                Slot previous = null;
                long now = 0;
                while (!stroke.finished() && now < 2_000_000_000L) {
                    now += previous == null ? 250_000_000L : 33_000_000L;
                    double x = stroke.x, y = stroke.y;
                    while (stroke.sample(now)) {
                        var hit = input.agent$slotAt(stroke.x, stroke.y);
                        if (previous == null) assertSame(first, hit);
                        else if (previous == last) assertSame(last, hit);
                        else assertTrue(hit == first || hit == last);
                        previous = hit;
                    }
                    assertTrue(Math.hypot(stroke.x - x, stroke.y - y) < 18);
                }
                assertTrue(stroke.finished());
                assertSame(last, previous);
                double forward = (stroke.x - last.x - 8) * ux + (stroke.y - last.y - 8) * uy;
                assertTrue(forward > 0 && forward <= 6, "Release on the far side of the safe interior");
            }
        }
    }

    @Test
    void emergencyMayRiskOverflowButCannotCloseASuccessorEvenWithTheSameHandler() {
        var pack = new PlayerInventory(null);
        var handler = new CraftingScreenHandler(1, pack);
        var original = new Table(handler, pack);
        var replacement = new Table(handler, pack);
        assertFalse(GuiHands.requestClose(original, replacement, handler, false, true));
        assertFalse(GuiHands.requestClose(original, original, new CraftingScreenHandler(1, pack), false, true));
        assertFalse(GuiHands.requestClose(original, original, handler, true, false));
        assertEquals(0, original.closes);
        assertEquals(0, replacement.closes);
        assertTrue(GuiHands.requestClose(original, original, handler, true, true));
        assertEquals(1, original.closes);
        assertTrue(GuiHands.requestClose(replacement, replacement, handler, false, false));
        assertEquals(1, replacement.closes);
    }
}
