package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.math.BlockPos;

/** Recheck the actual torch cell after a click. A held item gives no light. */
final class PassageLighting {
    private BlockPos issued;
    private int issuedAt, nextAttempt, aimTicks;

    static boolean dark(int sky, int block) {
        // A stair advances horizontally and vertically. A light level of
        // two at our feet leaves the wall ahead dark for the next three cuts.
        return sky <= 3 && block <= 7;
    }

    static boolean supplyWindow(Task work, int sky, int block) {
        return tunnel(work) && sky <= 3 && block <= 10
            || work != null && (work.kind() == TaskKind.NAVIGATE
                || work.kind() == TaskKind.EXPLORE && !"inspect".equals(work.target())) && dark(sky, block);
    }

    static boolean undergroundRoute(Task task) {
        return ResourceExpedition.directed(task) && task.target().startsWith("seek:underground:");
    }

    static int descent(Task work, int feetY) {
        if (work == null) return 0;
        int target = switch (work.kind()) {
            case DIG_DOWN -> work.pos() == null ? work.count() : work.pos().getY();
            case EXPLORE_CAVE -> work.count() == 0 ? feetY : work.count();
            default -> feetY;
        };
        return Math.max(0, feetY - target);
    }

    static boolean rockAhead(Pathfinder.Plan plan, BlockPos feet, Function<BlockPos, BlockState> seen) {
        return plan != null && plan.steps().stream().anyMatch(step -> step.from().getSquaredDistance(feet) <= 4
            && step.toBreak().stream().anyMatch(cut -> WaypointTools.rock(seen.apply(cut))));
    }

    record Stop(TaskKind kind, String target, int count, BlockPos site) {}

    /** One optional local lead per departure. Neither a failed tree nor
     * a short vein is permission to look for more material farther away. */
    static final class Departure {
        private Task trip;
        private BlockPos from;
        private int started;

        void reset() { trip = null; from = null; }

        boolean eligible(Task work, boolean model, BlockPos feet, int tick) {
            return !model && work != null && "local".equals(work.source()) && descent(work, feet.getY()) > 32
                && (from == null || tick - started >= 1200 && feet.getSquaredDistance(from) > 16 * 16);
        }

        Task begin(Task job, BlockPos feet, int tick) {
            trip = job;
            from = feet.toImmutable();
            started = tick;
            return job;
        }

        boolean active(Task job) { return trip != null && trip == job; }

        boolean due(BlockPos feet, int tick) {
            return tick - started >= 400 || feet.getSquaredDistance(from) > 10 * 10;
        }
    }

    /** Reprice at each boundary. No credit for the contents of a closed
     * furnace, a future pickup, or tools and offhand stacks as fuel. */
    static final class Supply {
        private static final FurnaceBatch COLD = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        private int logs, planks, sticks, coal, minedCoal;
        private int logStacks, plankStacks;
        private boolean furnace, table;
        private int picks;

        Supply(Inventory pack, ToIntFunction<ItemStack> burn) {
            for (int i = 0; i < Math.min(36, pack.size()); i++) {
                var stack = pack.getStack(i);
                if (stack.isEmpty()) continue;
                int count = stack.getCount();
                if (stack.isOf(Items.FURNACE)) furnace = true;
                else if (stack.isOf(Items.CRAFTING_TABLE)) table = true;
                else if (TaskRunner.pickaxeTier(stack.getItem()) >= 2 && stack.getMaxDamage() - stack.getDamage() > 8) picks++;
                else if (stack.isOf(Items.STICK)) sticks += count;
                else if (stack.isOf(Items.COAL) || stack.isOf(Items.CHARCOAL)) {
                    coal += count;
                    if (stack.isOf(Items.COAL)) minedCoal += count;
                } else if (stack.isIn(ItemTags.LOGS) && burn.applyAsInt(stack) >= FurnaceBatch.PLANK_TICKS) {
                    logs += count;
                    logStacks++;
                } else if (stack.isIn(ItemTags.PLANKS) && burn.applyAsInt(stack) >= FurnaceBatch.PLANK_TICKS) {
                    planks += count;
                    plankStacks++;
                }
            }
        }

        Stop nearby(int levels, int torches, Supplier<BlockPos> deposit, Supplier<BlockPos> trunk) {
            // Four treads per torch. Estimate up to eight batches, including
            // two pick repairs and a log's worth of wood for the return.
            int batches = Math.clamp(Math.ceilDiv(levels - 4 * torches, 16), 0, 8);
            int shortage = Math.max(0, batches - coal);
            int sticksNeeded = Math.max(0, batches + 4 - sticks);
            int wood = 4 + 2 * Math.ceilDiv(sticksNeeded, 4);
            int cooks = furnace ? shortage : 0;
            int logsNeeded = cooks + Math.ceilDiv(Math.max(0, wood + Math.ceilDiv(2 * cooks, 3) - planks), 4);
            if (logs >= logsNeeded && (shortage == 0 || furnace)) return null;
            if (shortage > 0 && picks > 0 && 4 * logs + planks >= wood) {
                var ore = deposit.get();
                if (ore != null) return new Stop(TaskKind.MINE_ORE, "coal", minedCoal + shortage, ore);
            }
            if (logs >= logsNeeded) return null;
            var log = trunk.get();
            return log == null ? null : new Stop(TaskKind.GATHER_BLOCK, "logs", Math.min(logs + 6, logsNeeded), log);
        }

        int charcoal(Task work, int feetY, Iterable<Task> queued) {
            if (!furnace || coal != 0) return 0;
            int levels = descent(work, feetY);
            // Four torches cover about sixteen stair treads. Two planks in
            // one stack can cook three logs. Never count unrelated residual
            // heat, or consume an input needed to craft the fuel itself.
            if (table && picks > 0 && (levels > 0 || undergroundRoute(work))) {
                int wanted = levels > 32 ? 3 : levels > 16 ? 2 : 1;
                for (int n = Math.min(wanted, logs); n > 0; n--) {
                    int reserve = picks > 1 ? 2 : 3;
                    if (funded(n, n, reserve, queued)) return n;
                }
            }
            int max = TaskPolicy.lightingBatch(work, logs, planks, sticks);
            for (int n = max; n > 0; n--) {
                if (funded(n, n, TaskPolicy.RETURN_PLANKS, queued)) return n;
            }
            return 0;
        }

        int torches(int carried, Iterable<Task> queued) {
            int max = batches(carried, coal, sticks, planks, logs);
            for (int n = max; n > 0; n--) {
                if (funded(n, 0, 0, queued)) return n;
            }
            return 0;
        }

        private boolean funded(int batches, int charcoal, int reserve, Iterable<Task> queued) {
            int burn = 0;
            if (charcoal > 0) {
                var load = COLD.plan(charcoal, logs, planks + (logs > charcoal ? 4 : 0), FurnaceBatch.PLANK_TICKS);
                if (load == null || load.input() < charcoal) return false;
                // Different log or plank stacks may require separate loads.
                // Price a whole plank per cook when the stack is uncertain.
                burn = logStacks > 1 || plankStacks > 1 ? charcoal : load.fuel();
            }
            int wood = (logs - charcoal) * 4 + planks - burn;
            int handles = batches + 2; // Keep a replacement pick feasible.
            int fuel = coal + charcoal - batches;
            // If the fire leaves no planks, the fuel helper cuts another
            // log before cooking. Only promise a compatible stack once.
            int stack = planks == burn && logStacks == 1 && logs > charcoal ? 4
                : plankStacks == 1 ? Math.max(0, planks - burn) : 0;
            for (Task next : queued) {
                int count = Math.max(1, next.count());
                if (next.kind() == TaskKind.CRAFT) {
                    var recipe = TaskRunner.parseRecipe(next.target());
                    // The dynamic catalog and boats choose specific species
                    // or ingredients. A wood total cannot authorize that spend.
                    if (recipe == null || recipe == GuiHands.RecipeId.TORCH || recipe == GuiHands.RecipeId.BOAT)
                        return false;
                    int times = Math.ceilDiv(count, recipe.batch);
                    handles += TaskPolicy.ingredientCount(recipe.rows, 's') * times;
                    int cost = recipe == GuiHands.RecipeId.PLANKS ? count : TaskPolicy.ingredientCount(recipe.rows, 'p') * times;
                    wood -= cost;
                    stack = Math.max(0, stack - cost);
                    if (recipe.needsTable && !table) reserve = Math.max(reserve, 4);
                }
                if (next.kind() != TaskKind.SMELT) continue;
                String item = FoodRecovery.target(next);
                if (item.equals("charcoal") || TrunkAccess.exact(item)) return false;
                int units = Math.min(fuel, Math.ceilDiv(count, 8));
                fuel -= units;
                int missing = count - units * 8;
                if (missing <= 0) continue;
                // A fresh stack of four planks can supply six cooks. Never
                // pool half-cooks across separate loads or wood species.
                var load = COLD.plan(missing, missing, stack, FurnaceBatch.PLANK_TICKS);
                int cost = load != null && load.input() == missing && !TaskRunner.isMeatSmeltTarget(item)
                    ? load.fuel() : missing;
                stack = Math.max(0, stack - cost);
                wood -= cost;
                reserve = Math.max(reserve, TaskPolicy.RETURN_PLANKS);
            }
            int sticksNeeded = Math.max(0, handles - sticks);
            return wood >= reserve + 2 * Math.ceilDiv(sticksNeeded, 4);
        }
    }

    BlockPos pending() { return issued; }

    boolean observe(BlockState state, int tick) {
        if (issued == null) return false;
        if (state.isOf(Blocks.TORCH) || state.isOf(Blocks.WALL_TORCH)) {
            issued = null;
            nextAttempt = tick + 12;
            return true;
        }
        if (tick - issuedAt >= 8) issued = null;
        return false;
    }

    boolean ready(int tick) { return issued == null && tick >= nextAttempt; }

    void attempt(BlockPos feet, int tick, boolean clicked) {
        if (clicked) {
            issued = feet.toImmutable();
            issuedAt = tick;
            aimTicks = 0;
        } else if (++aimTicks >= 14) {
            aimTicks = 0;
            nextAttempt = tick + 20;
        }
    }

    void reset() {
        issued = null;
        aimTicks = nextAttempt = 0;
    }

    static boolean tunnel(Task work) {
        return work != null && switch (work.kind()) {
            case DIG_DOWN, EXPLORE_CAVE, MINE_ORE, MINE_STONE, GATHER_BLOCK -> true;
            default -> undergroundRoute(work);
        };
    }

    static int batches(int torches, int fuel, int sticks, int planks, int logs) {
        if (torches > 2 || fuel <= 0) return 0;
        int handles = sticks + (planks / 2 + logs * 2) * 4;
        return Math.max(0, Math.min(2, Math.min(handles - 2, fuel)));
    }

    static boolean needsSpare(Task task, int feetY, Inventory inventory, Iterable<Task> queued, int stone) {
        if (descent(task, feetY) < 6 && !undergroundRoute(task)) return false;
        int uses = 0;
        for (int i = 0; i < Math.min(36, inventory.size()); i++) {
            ItemStack tool = inventory.getStack(i);
            if (TaskRunner.pickaxeTier(tool.getItem()) < 2) continue;
            uses += tool.getMaxDamage() - tool.getDamage();
            if (uses > 8) return false;
        }
        if (uses == 0 && !undergroundRoute(task) || inventory.count(Items.CRAFTING_TABLE) == 0) return false;
        int reserve = 0;
        for (Task next : queued) {
            switch (next.kind()) {
                case MINE_STONE -> reserve = Math.max(reserve, next.count());
                case DIG_DOWN, EXPLORE_CAVE, MINE_ORE -> { }
                default -> { return false; }
            }
        }
        return stone - reserve >= 3;
    }
}
