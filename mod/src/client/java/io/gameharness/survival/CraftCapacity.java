package io.gameharness.survival;

import io.gameharness.survival.GuiHands.RecipeId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.screen.AbstractCraftingScreenHandler;
import net.minecraft.screen.MerchantScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;

/** Project only main-pack stacks, never armor/offhand or temporary grid space. */
final class CraftCapacity {
    static final String FULL = "inventory_full";
    record Step(RecipeId recipe, int executions, String blocker) {}

    // Borrow live stacks read-only. Count changes must never touch a real stack or slot.
    private final ItemStack[] stacks = new ItemStack[PlayerInventory.MAIN_SIZE];
    private final int[] counts = new int[PlayerInventory.MAIN_SIZE];
    private int free;
    private Step first;

    CraftCapacity(PlayerInventory pack) {
        for (int i = 0; i < stacks.length; i++) {
            stacks[i] = pack.getStack(i);
            counts[i] = stacks[i].getCount();
            if (counts[i] == 0) free++;
        }
    }

    ItemStack stack(int i) { return stacks[i]; }
    int count(int i) { return counts[i]; }
    boolean tight() { return free <= 1; }

    void consume(int index, int amount) {
        counts[index] -= amount;
        if (counts[index] == 0) free++;
    }

    boolean store(ItemStack stack, int amount) {
        return insert(stack, amount) == 0;
    }

    int insert(ItemStack stack, int amount) {
        int max = stack.getMaxCount();
        for (int i = 0; i < stacks.length && amount > 0; i++) {
            if (counts[i] == 0 || counts[i] >= max || !ItemStack.areItemsAndComponentsEqual(stack, stacks[i])) continue;
            int moved = Math.min(amount, max - counts[i]);
            counts[i] += moved;
            amount -= moved;
        }
        for (int i = 0; i < stacks.length && amount > 0; i++) {
            if (counts[i] != 0) continue;
            stacks[i] = stack;
            counts[i] = Math.min(amount, max);
            amount -= counts[i];
            free--;
        }
        return amount;
    }

    private boolean returnContents(ScreenHandler handler) {
        var cursor = handler.getCursorStack();
        if (!cursor.isEmpty() && !store(cursor, cursor.getCount())) return false;
        if (handler instanceof MerchantScreenHandler) {
            for (int i = 0; i < 2; i++) {
                var payment = handler.getSlot(i).getStack();
                if (!store(payment, payment.getCount())) return false;
            }
        }
        if (handler instanceof AbstractCraftingScreenHandler grid) {
            for (Slot slot : grid.getInputSlots()) {
                if (slot.hasStack() && !store(slot.getStack(), slot.getStack().getCount())) return false;
            }
        }
        return true;
    }

    static boolean canClose(ScreenHandler handler, PlayerInventory pack) {
        return new CraftCapacity(pack).returnContents(handler);
    }

    private int available(char symbol) {
        int total = 0;
        for (int i = 0; i < stacks.length; i++) {
            if (counts[i] > 0 && GuiHands.matchesSymbol(stacks[i], symbol, null)) total += counts[i];
        }
        return total;
    }

    private boolean hasTable() {
        for (int i = 0; i < stacks.length; i++) {
            if (counts[i] > 0 && stacks[i].isOf(Items.CRAFTING_TABLE)) return true;
        }
        return false;
    }

    private String project(RecipeId recipe, int executions) {
        while (executions > 0) {
            var allocation = CraftGestures.allocate(this, recipe, executions);
            if (allocation == null) return recipe == RecipeId.BOAT ? "matching boat planks" : "ingredients for " + recipe.name().toLowerCase();
            if (first == null) first = new Step(recipe, allocation.layers(), null);
            if (!allocation.storeResult(this)) return FULL;
            executions -= allocation.layers();
        }
        return null;
    }

    /** Project intermediate outputs in the order the hands will actually make them. A
     * carried table's slot stays budgeted even while the table is temporarily placed. */
    // A reserve can begin only after its intended gain and every intermediate
    // are possible. A filled bucket or a deployed table can already serve.
    static boolean readyForReserve(PlayerInventory pack, ScreenHandler handler, RecipeId recipe, boolean tableNearby) {
        if (tableNearby && recipe == RecipeId.CRAFTING_TABLE) return false;
        if (recipe == RecipeId.BUCKET) {
            for (int i = 0; i < pack.size(); i++) {
                var stack = pack.getStack(i);
                if (stack.isOf(Items.WATER_BUCKET) || stack.isOf(Items.LAVA_BUCKET)) return false;
            }
        }
        return plan(pack, handler, recipe, 1, tableNearby).blocker() == null;
    }

    static Step plan(PlayerInventory pack, ScreenHandler handler, RecipeId recipe, int executions, boolean tableNearby) {
        return plan(pack, handler, recipe, executions, tableNearby, false);
    }

    static Step nextStep(PlayerInventory pack, ScreenHandler handler, RecipeId recipe, int requested,
                         boolean tableNearby, boolean recoverTable) {
        int batches = Math.min(requested, recipe.batch >= 4 ? 4 : 1);
        Step step;
        do {
            step = plan(pack, handler, recipe, batches, tableNearby, recoverTable);
        } while (step.blocker() != null && --batches > 0);
        return step;
    }

    private static Step plan(PlayerInventory pack, ScreenHandler handler, RecipeId recipe, int executions,
                             boolean tableNearby, boolean recoverTable) {
        CraftCapacity stock = new CraftCapacity(pack);
        if (!stock.returnContents(handler)) return new Step(null, 0, FULL);
        String blocker = stock.prepare(recipe, executions, tableNearby);
        if (blocker == null && recoverTable && !stock.store(new ItemStack(Items.CRAFTING_TABLE), 1)) blocker = FULL;
        return blocker == null ? stock.first : new Step(null, 0, blocker);
    }

    record Wood(int stickBatches, int planks, int logs) {}

    /** A single table and the remainder from one stick recipe serve all the
     * queued crafts. Use the same intermediate costs when reserving fuel. */
    Wood wood(int sticks, int boards, boolean needsTable) {
        int batches = Math.ceilDiv(Math.max(0, sticks - available('s')), RecipeId.STICK.batch);
        int planks = boards + batches * TaskPolicy.ingredientCount(RecipeId.STICK.rows, 'p')
            + (needsTable && !hasTable() ? TaskPolicy.ingredientCount(RecipeId.CRAFTING_TABLE.rows, 'p') : 0);
        return new Wood(batches, planks, Math.ceilDiv(Math.max(0, planks - available('p')), RecipeId.PLANKS.batch));
    }

    private String prepare(RecipeId recipe, int executions, boolean tableNearby) {
        boolean makeTable = recipe.needsTable && !tableNearby && !hasTable();
        int coal = available('c');
        if (recipe == RecipeId.TORCH && coal < executions) return "coal or charcoal " + coal + "/" + executions;
        int logsAvailable = available('l');
        if (recipe == RecipeId.PLANKS && logsAvailable < executions) return "logs " + logsAvailable + "/" + executions;
        int haveSticks = available('s');
        int havePlanks = available('p');
        String missing = TaskPolicy.missingIngredient(recipe.rows, recipe.needsTable, !makeTable,
            logsAvailable, havePlanks, haveSticks, available('r'), available('i'), available('d'), available('f'), coal);
        if (missing != null) return missing;
        var wood = wood(TaskPolicy.ingredientCount(recipe.rows, 's') * executions,
            TaskPolicy.ingredientCount(recipe.rows, 'p') * executions, makeTable);
        if (wood.planks > 0) {
            if (logsAvailable < wood.logs) return "planks " + havePlanks + "/" + wood.planks + " or " + wood.logs + " logs";
            String blocked = project(RecipeId.PLANKS, wood.logs);
            if (blocked == null) blocked = project(RecipeId.STICK, wood.stickBatches);
            if (blocked == null && makeTable) blocked = project(RecipeId.CRAFTING_TABLE, 1);
            if (blocked != null) return blocked;
        }
        return project(recipe, executions);
    }

    static String dynamicBlocker(PlayerInventory pack, ScreenHandler handler, String target,
                                 VanillaRecipeCatalog.PlannedCraftStep step, int executions,
                                 boolean tableNearby, boolean recoverTable) {
        CraftCapacity stock = new CraftCapacity(pack);
        if (!stock.returnContents(handler)) return FULL;
        // A prerequisite that fits can still strand the finished product. Project the same
        // catalog choices through one final batch and reject reversible conversion loops.
        var seen = step.isFinalTarget() ? null : new HashSet<Map<String, Integer>>();
        while (step != null) {
            var recipe = step.recipe();
            if (recipe.needsTable() && !tableNearby && !stock.hasTable()) {
                String blocked = stock.prepare(RecipeId.CRAFTING_TABLE, 1, false);
                if (blocked != null) return blocked;
            }
            var allocation = CraftGestures.allocate(stock, recipe, executions);
            if (allocation == null) return "ingredients for " + recipe.outputId();
            if (!allocation.storeResult(stock)) return FULL;
            if (step.isFinalTarget()) return recoverTable && !stock.store(new ItemStack(Items.CRAFTING_TABLE), 1) ? FULL : null;
            Map<String, Integer> counts = new HashMap<>();
            for (int i = 0; i < stock.stacks.length; i++) {
                if (stock.counts[i] > 0) counts.merge(Registries.ITEM.getId(stock.stacks[i].getItem()).getPath(), stock.counts[i], Integer::sum);
            }
            if (!seen.add(counts)) break;
            step = VanillaRecipeCatalog.get().findNextCraftStep(target, counts);
            executions = 1;
        }
        return "ingredients for " + target;
    }
}
