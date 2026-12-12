package io.gameharness.survival;

import io.gameharness.survival.GuiHands.ClickKind;
import io.gameharness.survival.GuiHands.GuiAction;
import io.gameharness.survival.GuiHands.RecipeId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.AbstractCraftingScreenHandler;
import net.minecraft.screen.slot.Slot;

/** Assign whole cells to physical stacks before planning pickups, exchanges and right drags. */
final class CraftGestures {
    private final List<Slot> grid;
    private final PlayerInventory inventory;
    private ItemStack result;
    private int before;
    private final int width;
    private final List<Slot> sources = new ArrayList<>();
    // One bit per eligible inventory slot. A recipe has at most nine cells and 36 sources.
    private final long[] choices;
    private final int[] owner, capacity, route, work;
    private int required, longest;
    private long visited;
    private final ItemStack[] expected;
    private int layers;
    final List<GuiAction> actions = new ArrayList<>();

    private CraftGestures(AbstractCraftingScreenHandler handler, PlayerInventory inventory) {
        this.inventory = inventory;
        width = handler.getWidth();
        grid = handler.getInputSlots();
        for (Slot slot : handler.slots) {
            if (slot.inventory == inventory && slot.getIndex() >= 0 && slot.getIndex() < 36
                    && slot.hasStack() && slot.isEnabled() && slot.canTakeItems(inventory.player)) sources.add(slot);
        }
        // Avoid fragmenting a row over several pickups; prefer the pack on ties.
        sources.sort(Comparator.comparingInt((Slot s) -> s.getStack().getCount()).reversed()
            .thenComparing(s -> s.getIndex() < 9));
        capacity = new int[sources.size()];
        choices = new long[grid.size()];
        owner = new int[grid.size()];
        route = new int[grid.size()];
        work = new int[grid.size()];
        expected = new ItemStack[grid.size()];
    }

    static CraftGestures plan(AbstractCraftingScreenHandler handler, PlayerInventory inventory,
                              RecipeId recipe, int executions) {
        if (recipe.rows.length > handler.getHeight()) return null;
        CraftGestures plan = new CraftGestures(handler, inventory);
        Item species = recipe == RecipeId.BOAT ? plan.boatWood() : null;
        if (recipe == RecipeId.BOAT && species == null) return null;
        for (int r = 0; r < recipe.rows.length; r++) {
            String row = recipe.rows[r];
            if (row.length() > plan.width) return null;
            for (int c = 0; c < row.length(); c++) {
                char symbol = row.charAt(c);
                if (symbol != ' ') plan.require(r * plan.width + c, s -> GuiHands.matchesSymbol(s, symbol, species));
            }
        }
        int limit = recipe == RecipeId.PLANKS ? 64 : recipe.batch >= 4 ? 4 : 1;
        return plan.build(handler, Math.min(executions, limit));
    }

    static CraftGestures plan(AbstractCraftingScreenHandler handler, PlayerInventory inventory,
                              VanillaRecipeCatalog.CraftingRecipe recipe, int executions) {
        if (recipe.width() > handler.getWidth() || recipe.height() > handler.getHeight()) return null;
        CraftGestures plan = new CraftGestures(handler, inventory);
        for (int r = 0; r < recipe.height(); r++) {
            for (int c = 0; c < recipe.width(); c++) {
                Set<String> allowed = recipe.cells().get(r * recipe.width() + c);
                if (allowed == null || allowed.isEmpty()) continue;
                plan.require(r * plan.width + c, s -> allowed.contains(Registries.ITEM.getId(s.getItem()).getPath()));
            }
        }
        return plan.build(handler, Math.min(executions, recipe.outputCount() >= 4 ? 4 : 1));
    }

    private Item boatWood() {
        for (Slot source : sources) {
            ItemStack stack = source.getStack();
            if (!stack.isIn(ItemTags.PLANKS)) continue;
            int count = 0;
            for (Slot other : sources) {
                if (other.getStack().isOf(stack.getItem())) count += other.getStack().getCount();
            }
            if (count >= 5) return stack.getItem();
        }
        return null;
    }

    private void require(int cell, Predicate<ItemStack> accepts) {
        required |= 1 << cell;
        for (int i = 0; i < sources.size(); i++) {
            ItemStack stack = sources.get(i).getStack();
            if (accepts.test(stack) && grid.get(cell).canInsert(stack)) choices[cell] |= 1L << i;
        }
    }

    private CraftGestures build(AbstractCraftingScreenHandler handler, int batches) {
        if (required == 0 || !handler.getCursorStack().isEmpty()) return null;
        for (Slot slot : grid) if (slot.hasStack() || !slot.isEnabled()) return null;
        for (layers = batches; layers > 0 && !allocate(); layers--) {
            // A smaller batch can fit without mixing incompatible stacks in one cell.
        }
        if (layers == 0) return null;

        Slot vacant = null;
        ItemStack held = ItemStack.EMPTY;
        int inHand = 0;
        int pending = required;
        while (pending != 0) {
            int source = owner[Integer.numberOfTrailingZeros(pending)];
            Slot slot = sources.get(source);
            ItemStack stack = slot.getStack().copy();
            if (inHand > 0 && !canExchange(vacant, slot, held, inHand)) {
                actions.add(new GuiAction(vacant, ClickKind.LEFT, held, 0, inHand));
                inHand = 0;
            }
            // On a swap, the old remainder stays in this source. The first empty
            // slot, not the last source, receives the eventual final remainder.
            if (inHand == 0) vacant = slot;
            actions.add(new GuiAction(slot, ClickKind.LEFT, stack, held, stack.getCount(), inHand));
            held = stack;
            inHand = stack.getCount();
            int cells = 0;
            for (int i = 0; i < grid.size(); i++) {
                if (owner[i] == source) {
                    cells |= 1 << i;
                    expected[i] = stack;
                }
            }
            pending &= ~cells;
            while (cells != 0) {
                findPath(cells);
                Slot[] path = longest == 1 ? null : new Slot[longest];
                for (int i = 0; i < longest; i++) {
                    cells &= ~(1 << route[i]);
                    if (path != null) path[i] = grid.get(route[i]);
                }
                if (path == null && inHand == layers) {
                    actions.add(new GuiAction(grid.get(route[0]), ClickKind.LEFT, stack, 0, inHand));
                    inHand = 0;
                    continue;
                }
                Slot[] reversed = null;
                for (int layer = 0; layer < layers; layer++) {
                    if (path == null) {
                        actions.add(new GuiAction(grid.get(route[0]), ClickKind.RIGHT, stack, layer, inHand));
                    } else {
                        if (layer == 1) {
                            reversed = new Slot[longest];
                            for (int i = 0; i < longest; i++) reversed[i] = path[longest - 1 - i];
                        }
                        actions.add(new GuiAction(layer % 2 == 0 ? path : reversed, stack, layer, inHand));
                    }
                    inHand -= longest;
                }
            }
        }
        if (inHand > 0) actions.add(new GuiAction(vacant, ClickKind.LEFT, held, 0, inHand));
        actions.add(new GuiAction(handler.getOutputSlot(), ClickKind.SHIFT_RESULT));
        return this;
    }

    private static boolean canExchange(Slot vacant, Slot next, ItemStack held, int count) {
        ItemStack pickup = next.getStack();
        return vacant.getIndex() >= 9 && next.getIndex() >= 9 && !ItemStack.areItemsAndComponentsEqual(held, pickup)
            && !held.contains(DataComponentTypes.BUNDLE_CONTENTS) && !pickup.contains(DataComponentTypes.BUNDLE_CONTENTS)
            && next.canInsert(held) && count <= next.getMaxItemCount(held)
            && vacant.canInsert(pickup) && pickup.getCount() <= vacant.getMaxItemCount(pickup);
    }

    boolean gridComplete() {
        for (int i = 0; i < grid.size(); i++) {
            ItemStack actual = grid.get(i).getStack();
            if (expected[i] == null ? !actual.isEmpty()
                    : actual.getCount() != layers || !ItemStack.areItemsAndComponentsEqual(actual, expected[i])) return false;
        }
        return true;
    }

    void beginCollection(ItemStack output) {
        result = output.copy();
        before = carriedResult();
    }

    // A quick-move can be accepted by the screen but leave the output in
    // place (full pack). Conversely, a pickup alone cannot spend the grid.
    boolean collected() {
        if (result == null || carriedResult() < before + result.getCount()) return false;
        for (int i = 0; i < grid.size(); i++) {
            if (expected[i] == null) continue;
            ItemStack actual = grid.get(i).getStack();
            if (actual.getCount() >= layers && ItemStack.areItemsAndComponentsEqual(actual, expected[i])) return false;
        }
        return true;
    }

    private int carriedResult() {
        int count = 0;
        for (int i = 0; i < PlayerInventory.MAIN_SIZE; i++) {
            ItemStack stack = inventory.getStack(i);
            if (ItemStack.areItemsAndComponentsEqual(stack, result)) count += stack.getCount();
        }
        return count;
    }

    private boolean allocate() {
        Arrays.fill(owner, -1);
        for (int i = 0; i < sources.size(); i++) capacity[i] = sources.get(i).getStack().getCount() / layers;
        int pending = required;
        while (pending != 0) {
            // Allocate equivalent ingredients in physical order so even split stacks
            // follow connected arcs around holes rather than row-major fragments.
            long same = choices[Integer.numberOfTrailingZeros(pending)];
            int cells = 0;
            for (int i = 0; i < grid.size(); i++) if (choices[i] == same) cells |= 1 << i;
            findPath(cells & pending);
            for (int i = 0; i < longest; i++) {
                visited = 0;
                if (!assign(route[i])) return false;
                pending &= ~(1 << route[i]);
            }
        }
        return true;
    }

    // If a broad ingredient tag took the only stack for a later specific item,
    // reassign its cell instead of rejecting an otherwise craftable recipe.
    private boolean assign(int cell) {
        for (long bits = choices[cell]; bits != 0; bits &= bits - 1) {
            int i = Long.numberOfTrailingZeros(bits);
            if (capacity[i] > 0) {
                capacity[i]--;
                owner[cell] = i;
                return true;
            }
        }
        for (long bits = choices[cell]; bits != 0; bits &= bits - 1) {
            int i = Long.numberOfTrailingZeros(bits);
            if ((visited & (1L << i)) != 0) continue;
            visited |= 1L << i;
            for (int other = 0; other < owner.length; other++) {
                if (owner[other] == i && assign(other)) {
                    owner[cell] = i;
                    return true;
                }
            }
        }
        return false;
    }

    private void findPath(int cells) {
        longest = 0;
        extend(cells, 0);
    }

    // At most a 3x3 grid. A single longest simple walk covers e.g. an axe, a
    // furnace ring or a full square. Branches and gaps require separate gestures.
    private void extend(int remaining, int depth) {
        for (int bits = remaining; bits != 0; bits &= bits - 1) {
            int cell = Integer.numberOfTrailingZeros(bits);
            if (depth != 0) {
                int prev = work[depth - 1];
                if (Math.abs(cell % width - prev % width) + Math.abs(cell / width - prev / width) != 1) continue;
            }
            work[depth] = cell;
            if (depth + 1 > longest) {
                longest = depth + 1;
                System.arraycopy(work, 0, route, 0, longest);
            }
            extend(remaining & ~(1 << cell), depth + 1);
            if (longest == depth + Integer.bitCount(remaining)) return;
        }
    }
}
