package io.gameharness.survival;

import io.gameharness.survival.PortalExchange.Result;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;

/** One accepted hand placement. Neither a visible block nor a later,
 * unrelated inventory change is authority to adopt a frame cell. */
final class PortalFrameUse {
    private final BlockPos target;
    private final int slot, before, stack, issued;
    private int lastTick, samples;

    PortalFrameUse(BlockPos target, int slot, int before, int stack, int issued) {
        this.target = target;
        this.slot = slot;
        this.before = before;
        this.stack = stack;
        this.issued = issued;
    }

    BlockPos target() { return target; }
    int slot() { return slot; }

    static int held(ItemStack item) {
        return item.isEmpty() ? 0 : item.isOf(Items.OBSIDIAN) ? item.getCount() : -1;
    }

    boolean unchanged(int total, int held) { return total == before && held == stack; }

    Result check(int tick, BlockState cell, int total, int held) {
        int age = tick - issued;
        // A different stack or a second debit breaks the link to this click.
        boolean unchanged = unchanged(total, held);
        boolean spent = total == before - 1 && held == stack - 1;
        if (age > 40 || stack < 1 || stack > before || !unchanged && !spent) return Result.UNRESOLVED;
        if (cell.isOf(Blocks.OBSIDIAN) && spent) {
            samples = lastTick + 1 == tick ? samples + 1 : 1;
            lastTick = tick;
            if (age >= 6 && samples >= 3) return Result.CONFIRMED;
        } else samples = 0;
        // The use cooldown is not an acknowledgment. Allow one-sided
        // updates to settle while this action still owns the hand.
        if (age >= 18 && unchanged && cell.isReplaceable() && cell.getFluidState().isEmpty()) return Result.RETRY;
        return age >= 40 ? Result.UNRESOLVED : Result.WAIT;
    }
}
