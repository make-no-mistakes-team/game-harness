package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.Items;

import static io.gameharness.survival.GuiHands.RecipeId;

/** Recompute the missing resources from what the captain actually has, including loot and broken tools. */
final class CoPilotPlan {
    enum Work {
        WOOD, STONE, IRON, COAL, SCOUT, SMELT, PLANKS, FURNACE, WOODEN_PICKAXE, STONE_PICKAXE, IRON_PICKAXE;

        String id() { return name().toLowerCase(Locale.ROOT); }

        boolean mining() { return this == WOOD || this == STONE || this == IRON || this == COAL; }

        RecipeId recipe() { return RecipeId.valueOf(name()); }

        static Work goal(String name) {
            return switch (name) {
                case "wooden_pickaxe" -> WOODEN_PICKAXE;
                case "stone_pickaxe" -> STONE_PICKAXE;
                case "iron_pickaxe" -> IRON_PICKAXE;
                default -> throw new IllegalArgumentException("Expected a wooden, stone or iron pickaxe goal.");
            };
        }
    }

    record Stock(int logs, int planks, int sticks, int stone, int raw, int ingots, int coal,
                 int tier, boolean table, boolean furnace, boolean cooking) {
        static Stock read(ClientPlayerEntity player, boolean tableNearby, boolean furnaceNearby, boolean cooking) {
            return new Stock(GuiHands.countLogs(player), GuiHands.countPlanks(player),
                GuiHands.countItem(player, Items.STICK), GuiHands.countStone(player),
                GuiHands.countItem(player, Items.RAW_IRON), GuiHands.countItem(player, Items.IRON_INGOT),
                GuiHands.countItem(player, Items.COAL) + GuiHands.countItem(player, Items.CHARCOAL),
                TaskRunner.bestPickaxeTier(player), tableNearby || GuiHands.countItem(player, Items.CRAFTING_TABLE) > 0,
                furnaceNearby || GuiHands.countItem(player, Items.FURNACE) > 0, cooking);
        }

        boolean woodFor(Work work) {
            var recipe = work.recipe();
            return TaskRunner.hasWoodForRecipe(TaskPolicy.ingredientCount(recipe.rows, 's'),
                TaskPolicy.ingredientCount(recipe.rows, 'p'), recipe.needsTable, sticks, planks, logs, table);
        }
    }

    private static int cost(Work work, char symbol) {
        return TaskPolicy.ingredientCount(work.recipe().rows, symbol);
    }

    static int ironNeeded(Stock stock) {
        return Math.max(0, cost(Work.IRON_PICKAXE, 'i') - stock.ingots);
    }

    /** Return a feasible immediate objective. CraftCapacity resolves the individual GUI operations. */
    static Work required(Work goal, Stock s) {
        if (goal == Work.IRON_PICKAXE) {
            int need = ironNeeded(s);
            if (need == 0) return s.woodFor(goal) ? goal : Work.WOOD;
            if (s.cooking) return Work.SMELT;
            if (s.raw >= need && s.furnace) {
                int reserved = (s.sticks >= 2 ? 0 : 2) + (s.table ? 0 : 4);
                if (s.coal > 0 || s.planks >= reserved + Math.ceilDiv(need * 200, 300)) return Work.SMELT;
                return s.logs > 0 ? Work.PLANKS : Work.WOOD;
            }
            if (!s.furnace && s.stone >= cost(Work.FURNACE, 'r') && (s.raw >= need || s.tier >= 2)) {
                return s.woodFor(Work.FURNACE) ? Work.FURNACE : Work.WOOD;
            }
            if (s.raw >= need && s.tier >= 1) return Work.STONE;
            if (s.tier >= 2) return Work.IRON;
            goal = Work.STONE_PICKAXE;
        }
        if (goal == Work.STONE_PICKAXE && s.stone < cost(goal, 'r')) {
            if (s.tier >= 1) return Work.STONE;
            goal = Work.WOODEN_PICKAXE;
        }
        return s.woodFor(goal) ? goal : Work.WOOD;
    }

    static List<Work> options(Work goal, Stock stock, Map<Work, Double> nearby) {
        Work first = required(goal, stock);
        List<Work> result = new ArrayList<>();
        result.add(first);
        if (!first.mining()) return result;
        if (goal == Work.IRON_PICKAXE && ironNeeded(stock) > 0) {
            if (stock.tier >= 2 && stock.raw < ironNeeded(stock)) addNearby(result, nearby, Work.IRON);
            if (stock.tier >= 1) {
                if (!stock.furnace && stock.stone < cost(Work.FURNACE, 'r')) addNearby(result, nearby, Work.STONE);
                if (stock.coal == 0) addNearby(result, nearby, Work.COAL);
            }
            if (stock.logs * 4 + stock.planks < 10) addNearby(result, nearby, Work.WOOD);
        }
        // Prefer useful material the captain has walked up to over a distant target.
        if (nearby.getOrDefault(first, Double.MAX_VALUE) > Motor.REACH) {
            Work closest = first;
            double distance = Motor.REACH;
            for (Work option : result) {
                if (nearby.getOrDefault(option, Double.MAX_VALUE) <= distance) {
                    closest = option;
                    distance = nearby.get(option);
                }
            }
            if (closest != first) {
                result.remove(closest);
                result.addFirst(closest);
            }
        }
        if (!nearby.containsKey(first)) result.add(Work.SCOUT);
        return result;
    }

    private static void addNearby(List<Work> options, Map<Work, Double> nearby, Work work) {
        if (nearby.containsKey(work) && !options.contains(work)) options.add(work);
    }
}
