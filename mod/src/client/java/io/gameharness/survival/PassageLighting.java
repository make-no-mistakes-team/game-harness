package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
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

    static int availableFuel(int carried, Iterable<Task> queued) {
        int free = carried;
        for (Task next : queued) {
            if (next.kind() == TaskKind.SMELT) free -= Math.ceilDiv(Math.max(1, next.count()), 8);
            if (free <= 0) return 0;
        }
        return free;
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
            default -> false;
        };
    }

    static int batches(int torches, int fuel, int sticks, int planks, int logs) {
        if (torches > 2 || fuel <= 0) return 0;
        int handles = sticks + (planks / 2 + logs * 2) * 4;
        return Math.max(0, Math.min(2, Math.min(handles - 2, fuel)));
    }

    static boolean needsSpare(Task task, int feetY, Inventory inventory, Iterable<Task> queued, int stone) {
        if (task == null || task.kind() != TaskKind.DIG_DOWN
                || (long) feetY - (task.pos() != null ? task.pos().getY() : task.count()) < 6) return false;
        int uses = 0;
        for (int i = 0; i < Math.min(36, inventory.size()); i++) {
            ItemStack tool = inventory.getStack(i);
            if (TaskRunner.pickaxeTier(tool.getItem()) < 2) continue;
            uses += tool.getMaxDamage() - tool.getDamage();
            if (uses > 8) return false;
        }
        if (uses == 0 || inventory.count(Items.CRAFTING_TABLE) == 0) return false;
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
