package io.gameharness.survival;

import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;

/** Check the tool on each new cut, including after a bucket took the last
 * hotbar slot. The ordinary motor still selects and revalidates the hand. */
final class CutTool {
    enum Choice { READY, STAGE, MISSING }
    interface Equip { boolean start(Predicate<ItemStack> wanted); }

    private BlockPos requestedAt;
    private int attempts;

    void clear() {
        requestedAt = null;
        attempts = 0;
    }

    Choice prepare(Inventory inv, BlockState block, BlockPos target,
                   Equip equip) {
        if (!block.isToolRequired()) return Choice.READY;
        ItemStack ready = ItemStack.EMPTY;
        float belt = 0;
        ItemStack stored = ItemStack.EMPTY;
        float best = 0;
        for (int i = 0; i < Math.min(inv.size(), 36); i++) {
            var tool = inv.getStack(i);
            if (tool.isEmpty() || !tool.isSuitableFor(block)) continue;
            float score = Motor.toolScore(tool, block);
            if (i < 9) {
                if (score > belt) {
                    ready = tool;
                    belt = score;
                }
            } else if (score > best) {
                best = score;
                stored = tool;
            }
        }
        // Keep a working non-wooden tool when the difference wouldn't pay
        // for opening the inventory. Preserve the motor's scarce iron policy.
        if (!ready.isEmpty() && (!ready.isOf(Items.WOODEN_PICKAXE) || belt >= best)) {
            clear();
            return Choice.READY;
        }
        if (!target.equals(requestedAt)) {
            requestedAt = target.toImmutable();
            attempts = 0;
        }
        if (!stored.isEmpty() && attempts++ < 2) {
            var wanted = stored.getItem();
            if (equip.start(s -> s.isOf(wanted) && s.isSuitableFor(block))) return Choice.STAGE;
        }
        return belt > 0 ? Choice.READY : Choice.MISSING;
    }
}
