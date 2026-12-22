package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;

/** Price an optional outflow against the remaining jobs, including the
 * suspended parent. The caller supplies live pack and cursor stock exactly once. */
final class SupplyReserve {
    private int floor, owed;
    private int sticks, boards;
    private boolean needsTable, makingTable;

    static int free(Item item, int held, Task parent, Iterable<Task> next, PlayerInventory pack) {
        if (held <= 0) return 0;
        var reserve = new SupplyReserve();
        reserve.protect(item, parent);
        for (Task task : next) reserve.protect(item, task);
        if (reserve.sticks > 0 || reserve.boards > 0 || reserve.needsTable) {
            var wood = new CraftCapacity(pack).wood(reserve.sticks, reserve.boards,
                reserve.needsTable && !reserve.makingTable);
            reserve.owed += item.getRegistryEntry().isIn(ItemTags.LOGS) ? wood.logs() : wood.planks();
        }
        return Math.max(0, held - reserve.floor - reserve.owed);
    }

    private void protect(Item item, Task task) {
        if (task == null) return;
        String id = Registries.ITEM.getId(item).getPath();
        String target = FoodRecovery.target(task);
        boolean wood = item.getRegistryEntry().isIn(ItemTags.LOGS);
        boolean planks = item.getRegistryEntry().isIn(ItemTags.PLANKS);
        boolean coal = item == Items.COAL || item == Items.CHARCOAL;
        int n = Math.max(1, task.count());
        switch (task.kind()) {
            case TRADE -> {
                if (item != Items.STICK && item != Items.EMERALD) return;
                var limit = FletcherMenu.Budget.parse(task.target(), task.count());
                if (limit != null) owed += item == Items.STICK ? limit.maxSticks() : limit.maxEmeralds();
            }
            case USE_ITEM, PLACE_BLOCK -> {
                if (target.equals(id)) owed++;
            }
            case SMELT -> {
                // Heat in a closed furnace is unknown. A local bite cannot
                // pre-spend the next explicit batch's inputs or only fuel.
                if (target.equals(id) || VanillaRecipeCatalog.get().smeltInputsFor(target).contains(id)
                        || FoodRecovery.cooking(task) && TaskRunner.cookedOf(item) != null) owed += n;
                else if (coal || planks || wood || item == Items.STICK) owed += Math.ceilDiv(n * 200,
                    coal ? 1600 : item == Items.STICK ? 100 : 300);
            }
            case CRAFT -> {
                if (target.equals(id)) floor = Math.max(floor, n);
                var recipe = TaskRunner.parseRecipe(target);
                if (recipe == null) {
                    if (wood || planks || item == Items.STICK || coal) floor = Integer.MAX_VALUE / 2;
                    return;
                }
                int layers = Math.ceilDiv(n, recipe.batch);
                if (wood || planks) {
                    if (wood) owed += layers * TaskPolicy.ingredientCount(recipe.rows, 'l');
                    boards += layers * TaskPolicy.ingredientCount(recipe.rows, 'p');
                    sticks += layers * TaskPolicy.ingredientCount(recipe.rows, 's');
                    needsTable |= recipe.needsTable;
                    makingTable |= recipe == GuiHands.RecipeId.CRAFTING_TABLE;
                }
                if (item == Items.STICK) owed += layers * TaskPolicy.ingredientCount(recipe.rows, 's');
                if (coal) owed += layers * TaskPolicy.ingredientCount(recipe.rows, 'c');
            }
            case GATHER_WOOD -> { if (wood) floor = Math.max(floor, n); }
            case MINE_STONE -> {
                if (item == Items.COBBLESTONE || item == Items.COBBLED_DEEPSLATE || item == Items.BLACKSTONE)
                    floor = Math.max(floor, n);
            }
            case GATHER_FOOD -> {
                if (Motor.foodScore(item.getDefaultStack(), true) > 0) floor = Math.max(floor, n);
            }
            case GATHER_BLOCK, MINE_ORE, COLLECT_DROPS -> {
                if (target.equals(id) || wood && TrunkAccess.aggregate(target)
                        || target.equals("coal_ore") && item == Items.COAL
                        || target.equals("iron") && item == Items.RAW_IRON) floor = Math.max(floor, n);
            }
            case CAMP -> {
                if (target.equals("smelt") && (item == Items.RAW_IRON || coal || wood || planks || item == Items.STICK))
                    owed += n;
            }
            default -> { }
        }
    }
}
