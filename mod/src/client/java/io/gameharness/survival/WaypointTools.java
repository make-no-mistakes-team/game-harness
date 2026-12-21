package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.ArrayDeque;
import java.util.function.BooleanSupplier;
import java.util.function.IntPredicate;
import net.minecraft.block.BlockState;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.screen.slot.Slot;
import net.minecraft.util.math.BlockPos;

/** Reprice the next actual rock cut after a tool breaks on a long route. */
final class WaypointTools {
    enum Action { CONTINUE, STAGE, REPLACE, BLOCKED }

    private Task owner;
    private BlockState missing;
    private int swaps, spareAttempts;
    private boolean replacing, escape, byHand;

    void begin(Task work, boolean emergencyAscent) {
        if (owner != work) {
            owner = work;
            swaps = spareAttempts = 0;
            replacing = false;
            byHand = false;
        }
        escape = emergencyAscent || byHand;
        missing = null;
    }

    static boolean emergencyAscent(BlockPos feet, BlockPos dest, boolean underground,
                                   float health, int food) {
        return underground && dest.getY() > feet.getY()
            && (health <= 8 || FoodRecovery.needed(health, food));
    }

    static boolean rock(BlockState block) {
        return block != null && block.isToolRequired() && block.isIn(BlockTags.PICKAXE_MINEABLE);
    }

    /** A model can order a new pick between legs of a long ascent.
     * Prefer stone over wood for bulk rock. A working stone pick does
     * not require an upgrade to a more expensive tool. */
    Item sparePick(Inventory inventory) {
        return sparePick(inventory, null);
    }

    Item sparePick(Inventory inventory, BlockState face) {
        if (face != null && !rock(face)) return null;
        var upgrade = upgrade(inventory, face);
        if (upgrade == null) {
            spareAttempts = 0;
            return null;
        }
        return ++spareAttempts <= 2 ? upgrade : null;
    }

    static Item upgrade(Inventory inventory, BlockState face) {
        int equipped = 0, best = 0;
        Item spare = null;
        for (int i = 0; i < Math.min(36, inventory.size()); i++) {
            var stack = inventory.getStack(i);
            if (stack.isEmpty() || face != null && !stack.isSuitableFor(face)) continue;
            int tier = TaskRunner.pickaxeTier(stack.getItem());
            if (i < 9) equipped = Math.max(equipped, tier);
            else if (tier > best && best < 2 || tier == 2 && best > 2) {
                spare = stack.getItem();
                best = tier;
            }
        }
        return equipped >= 2 || equipped >= best ? null : spare;
    }

    static boolean canFree(Slot slot, int placements) {
        return TaskRunner.pickaxeTier(slot.getStack().getItem()) > 0
            || PassageLighting.canFree(slot, placements);
    }

    boolean permits(BlockState block, Inventory inventory) {
        if (!rock(block)) return true;
        for (int i = 0; i < Math.min(9, inventory.size()); i++) {
            if (inventory.getStack(i).isSuitableFor(block)) {
                swaps = 0;
                replacing = byHand = false;
                return true;
            }
        }
        if (escape && !HeldMining.needsHarvest(block) && block.getHardness(null, BlockPos.ORIGIN) <= 3.5f)
            return true;
        missing = block;
        return false;
    }

    BlockState missing() { return missing; }

    // A new search with an empty belt may reject the very first step. Price
    // the obstruction only. Never install this hypothetical route or treat an
    // unseen block as a reason to spend materials.
    void inspectFirstCut(Pathfinder.Plan probe, Perception sight, Inventory inventory) {
        if (probe.isEmpty()) return;
        for (var pos : probe.steps().getFirst().toBreak()) {
            var block = sight.getObserved(pos);
            if (block == null) return;
            if (block.isAir()) continue;
            permits(block, inventory);
            return;
        }
    }

    Action repair(Inventory inventory, boolean safe, BooleanSupplier funded) {
        if (missing == null) return Action.CONTINUE;
        if (!safe || owner == null || owner.kind() != TaskKind.NAVIGATE
                && owner.kind() != TaskKind.GATHER_FOOD) return Action.BLOCKED;
        for (int i = 9; i < Math.min(36, inventory.size()); i++) {
            if (inventory.getStack(i).isSuitableFor(missing)) return ++swaps <= 2 ? Action.STAGE : Action.BLOCKED;
        }
        if (replacing || !Items.STONE_PICKAXE.getDefaultStack().isSuitableFor(missing)
                || !funded.getAsBoolean()) return Action.BLOCKED;
        replacing = true;
        return Action.REPLACE;
    }

    // A real rock obstruction can justify a repair on the way to food.
    // If the backpack or recipe cannot help, keep the existing last-resort
    // dig available on soft rock. Harvest-only cuts remain prohibited.
    boolean allowHandEscape() {
        if (owner == null || owner.kind() != TaskKind.GATHER_FOOD || missing == null
                || HeldMining.needsHarvest(missing) || missing.getHardness(null, BlockPos.ORIGIN) > 3.5f) return false;
        byHand = true;
        return true;
    }

    // At a verified obstruction the immediately following, independent pick
    // order can fund this very trip. Never advance a dependent or remote job.
    void suspendForPick(ArrayDeque<Task> pending, int tick, IntPredicate funded) {
        Task job = pending.peekFirst();
        boolean promote = owner.kind() == TaskKind.NAVIGATE && CraftBatch.picks(job)
            && "model".equals(job.source()) && job.prerequisite() == null
            && job.pos() == null && job.count() > 0 && job.count() <= 36 && funded.test(job.count());
        if (promote) pending.removeFirst();
        pending.addFirst(owner);
        pending.addFirst(promote ? job : TaskRunner.singleReplacementPick(tick));
    }
}
