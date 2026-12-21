package io.gameharness.survival;

import io.gameharness.survival.GuiHands.ClickKind;
import io.gameharness.survival.GuiHands.GuiAction;
import io.gameharness.survival.GuiHands.RecipeId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.CraftingScreenHandler;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.text.Text;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class CraftGesturesTest {
    @BeforeAll
    static void bootstrapItems() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    @Test
    void pickaxeSwapsTwoLeftoversInThePackAndReturnsTheLastToTheFirstVacancy() {
        var pack = new PlayerInventory(null);
        var table = new CraftingScreenHandler(1, pack);
        pack.setStack(9, new ItemStack(Items.COBBLESTONE, 8));
        pack.setStack(14, new ItemStack(Items.STICK, 6));
        var plan = CraftGestures.plan(table, pack, RecipeId.STONE_PICKAXE, 1);
        var grid = table.getInputSlots();
        var actions = plan.actions;
        assertEquals(6, actions.size()); // pickup, row, exchange, column, return, result
        assertArrayEquals(new Slot[]{grid.get(0), grid.get(1), grid.get(2)}, actions.get(1).drag());
        assertArrayEquals(new Slot[]{grid.get(4), grid.get(7)}, actions.get(3).drag());
        var exchange = actions.get(2);
        assertEquals(ClickKind.LEFT, exchange.kind());
        assertEquals(14, exchange.slot().getIndex());
        assertEquals(9, actions.get(4).slot().getIndex());
        table.setCursorStack(pack.removeStack(9));
        var first = actions.get(1);
        assertTrue(first.ready(table));
        for (Slot slot : first.drag()) slot.setStack(table.getCursorStack().split(1));
        assertTrue(first.dragApplied(table));
        assertTrue(exchange.ready(table));
        var sticks = pack.removeStack(14);
        pack.setStack(14, table.getCursorStack());
        table.setCursorStack(sticks);
        assertTrue(actions.get(3).ready(table));
        for (Slot slot : actions.get(3).drag()) slot.setStack(table.getCursorStack().split(1));
        assertTrue(actions.get(4).ready(table));
        assertTrue(plan.gridComplete());
        assertEquals(5, pack.getStack(14).getCount());
        assertEquals(4, table.getCursorStack().getCount());
        pack.setStack(9, new ItemStack(Items.DIRT));
        assertFalse(actions.get(4).ready(table), "Never exchange the final remainder with an unexpected pickup");
        grid.get(6).setStack(new ItemStack(Items.DIRT));
        assertFalse(plan.gridComplete(), "An occupied hole invalidates collection");
    }

    @Test
    void onlyExchangesDistinctBackpackStacksAndRejectsLateSlotOrCursorChanges() {
        var pack = new PlayerInventory(null);
        var table = new CraftingScreenHandler(1, pack);
        pack.setStack(9, new ItemStack(Items.IRON_INGOT, 4));
        pack.setStack(1, new ItemStack(Items.STICK, 5));
        var safe = CraftGestures.plan(table, pack, RecipeId.IRON_PICKAXE, 1);
        assertEquals(9, safe.actions.get(2).slot().getIndex(), "Put the iron back before using hotbar sticks");
        assertEquals(1, safe.actions.get(3).slot().getIndex());
        assertEquals(0, safe.actions.get(3).cursorCount());
        pack.setStack(10, pack.removeStack(1));
        var plan = CraftGestures.plan(table, pack, RecipeId.IRON_PICKAXE, 1);
        var swipe = plan.actions.get(1);
        var exchange = plan.actions.get(2);
        table.setCursorStack(pack.removeStack(9));
        swipe.drag()[2].setStack(new ItemStack(Items.IRON_INGOT));
        assertFalse(swipe.ready(table), "Every cell, including the last, must match the planned layer");
        table.getCursorStack().decrement(3);
        assertTrue(exchange.ready(table));
        pack.getStack(10).set(DataComponentTypes.CUSTOM_NAME, Text.literal("Changed"));
        assertFalse(exchange.ready(table));
        pack.setStack(10, new ItemStack(Items.STICK, 5));
        table.setCursorStack(new ItemStack(Items.STICK));
        assertFalse(exchange.ready(table), "A merge instead of a swap would invalidate the whole queue");
    }

    @Test
    void dynamicRecipeUsesTheActualGridStrideAndReversesEachAdditionalLayer() {
        var pack = new PlayerInventory(null);
        var player = new PlayerScreenHandler(pack, false, null);
        var table = new CraftingScreenHandler(1, pack);
        var recipe = VanillaRecipeCatalog.get().findCraftableRecipe("stick", Map.of("oak_planks", 8));
        pack.setStack(10, new ItemStack(Items.OAK_PLANKS, 7));
        for (var handler : List.of(player, table)) {
            var plan = CraftGestures.plan(handler, pack, recipe, 4);
            List<GuiAction> strokes = plan.actions.stream().filter(a -> a.drag() != null).toList();
            assertEquals(3, strokes.size(), "Seven planks fund three complete layers");
            var grid = handler.getInputSlots();
            for (int i = 0; i < strokes.size(); i++) {
                var action = strokes.get(i);
                assertEquals(i, action.slotCount());
                assertEquals(7 - 2 * i, action.cursorCount());
                assertSame(grid.get((i % 2) * handler.getWidth()), action.slot());
                assertSame(grid.get((1 - i % 2) * handler.getWidth()), action.drag()[1]);
            }
        }
        pack.setStack(10, new ItemStack(Items.OAK_PLANKS, 3));
        pack.setStack(11, new ItemStack(Items.OAK_PLANKS, 3));
        var split = CraftGestures.plan(player, pack, recipe, 2);
        assertNotNull(split);
        assertEquals(2, split.actions.stream().filter(a -> a.slot().inventory == pack && a.slotCount() > 0).count());
        for (var action : split.actions) {
            if (action.slot().inventory == pack && action.slotCount() != 0) {
                assertEquals(0, action.cursorCount(), "Two half-used matching stacks must never be swapped");
            }
        }
    }

    @Test
    void contiguousRingBendsAroundItsHoleEvenWhenSplitBetweenSources() {
        var pack = new PlayerInventory(null);
        var table = new CraftingScreenHandler(1, pack);
        var grid = table.getInputSlots();
        pack.setStack(9, new ItemStack(Items.COBBLESTONE, 8));
        var ring = CraftGestures.plan(table, pack, RecipeId.FURNACE, 1).actions.get(1).drag();
        assertEquals(8, Set.of(ring).size());
        assertFalse(Arrays.asList(ring).contains(grid.get(4)));
        assertAdjacent(ring);
        pack.setStack(9, new ItemStack(Items.COBBLESTONE, 4));
        pack.setStack(10, new ItemStack(Items.COBBLED_DEEPSLATE, 4));
        var split = CraftGestures.plan(table, pack, RecipeId.FURNACE, 1);
        var pieces = split.actions.stream().filter(a -> a.drag() != null).toList();
        assertEquals(2, pieces.size());
        for (var piece : pieces) {
            assertEquals(4, piece.drag().length);
            assertAdjacent(piece.drag());
            assertFalse(Arrays.asList(piece.drag()).contains(grid.get(4)));
        }
        pack.setStack(11, new ItemStack(Items.IRON_INGOT, 5));
        var bucket = CraftGestures.plan(table, pack, RecipeId.BUCKET, 1);
        assertEquals(List.of(grid.get(0), grid.get(2), grid.get(4)), bucket.actions.stream()
            .filter(a -> a.kind() == ClickKind.RIGHT && a.drag() == null).map(GuiAction::slot).toList());
    }

    @Test
    void interchangeableIngredientsLeaveTheOnlyExactMatchForItsRequiredCell() {
        var pack = new PlayerInventory(null);
        var table = new CraftingScreenHandler(1, pack);
        pack.setStack(9, new ItemStack(Items.OAK_PLANKS));
        pack.setStack(10, new ItemStack(Items.BIRCH_PLANKS));
        var recipe = new VanillaRecipeCatalog.CraftingRecipe("mixed", "stick", 4, 1, 2, false,
            List.of(Set.of("oak_planks", "birch_planks"), Set.of("oak_planks")));
        var plan = CraftGestures.plan(table, pack, recipe, 1);
        assertEquals(10, plan.actions.get(0).slot().getIndex());
        assertEquals(9, plan.actions.get(2).slot().getIndex());
        assertSame(table.getInputSlots().get(3), plan.actions.get(3).slot());
    }

    @Test
    void carriesMotionThroughTheMiddleCellButSlowsForAnElbow() {
        var table = new CraftingScreenHandler(1, new PlayerInventory(null));
        var slots = table.getInputSlots();
        double straight = crossingSpeed(slots.get(0), slots.get(1), slots.get(2));
        double bend = crossingSpeed(slots.get(0), slots.get(1), slots.get(4));
        assertTrue(bend > .04, "The pointer should not stop at the corner");
        assertTrue(bend < straight * .8, "An elbow should be slower than a straight pass");
    }

    private static double crossingSpeed(Slot... path) {
        var stroke = new AgentGuiPointer.Stroke(0, path, 6, 9, 0, 0, 0, 0, new SplittableRandom(38));
        double slowest = Double.POSITIVE_INFINITY;
        for (long now = 1_000_000L; !stroke.finished() && now < 1_000_000_000L; now += 1_000_000L) {
            double x = stroke.x, y = stroke.y;
            while (stroke.sample(now)) { /* include the exact knot in the elapsed millisecond */ }
            if (Math.abs(stroke.x - 26) < 6 && Math.abs(stroke.y - 8) < 6) {
                slowest = Math.min(slowest, Math.hypot(stroke.x - x, stroke.y - y));
            }
        }
        assertTrue(Double.isFinite(slowest));
        return slowest;
    }

    private static void assertAdjacent(Slot[] slots) {
        for (int i = 1; i < slots.length; i++) {
            assertEquals(18, Math.abs(slots[i].x - slots[i - 1].x) + Math.abs(slots[i].y - slots[i - 1].y));
        }
    }

    @Test
    void equalLengthCraftDragsTakeMoreTimeToTurnThanToSweepAStraightRow() {
        var grid = new CraftingScreenHandler(1, new PlayerInventory(null)).getInputSlots();
        Slot[] row = {grid.get(0), grid.get(1), grid.get(2)};
        Slot[] elbow = {grid.get(0), grid.get(1), grid.get(4)};
        long rowTime = 0, turnTime = 0;
        for (int seed = 0; seed < 100; seed++) {
            rowTime += dragTime(row, seed);
            turnTime += dragTime(elbow, seed);
        }
        assertTrue(turnTime > 1.35 * rowTime, "Allow time to change direction without stopping on every cell");
    }

    private static long dragTime(Slot[] slots, int seed) {
        var stroke = new AgentGuiPointer.Stroke(0, slots, 8, 8, 0, 0, 0, 0, new SplittableRandom(seed));
        long now = 0;
        while (!stroke.finished() && now < 1_000_000_000L) {
            now += 10_000_000L;
            while (stroke.sample(now)) { /* include all intermediate hit tests */ }
        }
        assertTrue(stroke.finished());
        return now;
    }

    @Test
    void boundedSkippedFrameSamplesTraverseAllEightCellsInOrderWithoutClippingTheCenter() {
        var pack = new PlayerInventory(null);
        var table = new CraftingScreenHandler(1, pack);
        pack.setStack(9, new ItemStack(Items.COBBLESTONE, 11));
        var path = CraftGestures.plan(table, pack, RecipeId.FURNACE, 1).actions.get(1).drag();
        for (int seed = 0; seed < 24; seed++) {
            int left = 177, top = 41;
            var stroke = new AgentGuiPointer.Stroke(0, path, left + 3, top + 12, left, top,
                160, -200, new SplittableRandom(seed));
            List<Slot> crossed = new ArrayList<>();
            for (long now = 0; !stroke.finished() && now < 4_000_000_000L;) {
                now += crossed.size() == 2 ? 300_000_000L : 17_000_000L;
                double x = stroke.x, y = stroke.y;
                while (stroke.sample(now)) {
                    var hit = table.getInputSlots().stream().filter(s ->
                        Math.abs(stroke.x - left - 8 - (s.x - path[0].x)) < 9 &&
                        Math.abs(stroke.y - top - 8 - (s.y - path[0].y)) < 9).findFirst().orElseThrow();
                    if (crossed.isEmpty() || hit != crossed.getLast()) crossed.add(hit);
                }
                assertTrue(Math.hypot(stroke.x - x, stroke.y - y) < 18, "A hitch cannot leap a whole cell");
            }
            assertTrue(stroke.finished());
            assertEquals(Arrays.asList(path), crossed);
            Slot last = path[path.length - 1];
            assertTrue(Math.hypot(stroke.x - left - 8 - (last.x - path[0].x),
                stroke.y - top - 8 - (last.y - path[0].y)) > 1, "Release away from the slot center");
        }
    }
}
