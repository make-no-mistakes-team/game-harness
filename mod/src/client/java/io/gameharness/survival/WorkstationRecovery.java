package io.gameharness.survival;

import net.minecraft.block.BlockState;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.math.BlockPos;

/** One portable workstation. Count only recovery decisions, so a breath,
 * combat or inventory interruption neither spends nor renews an attempt. */
final class WorkstationRecovery {
    enum Step { APPROACH, PREPARE_PICK, MAKE_ROOM, STRIKE, CONFIRM, COLLECT, NO_TOOL, FULL, STALLED, CHANGED }

    final Item item;
    final BlockPos site;
    private final ItemStack drop;
    private int before;
    private int approach, swings, stalled, confirming, pickupTicks, blocked;
    private boolean staged, waitingForPick, clearedBefore, clearedAfter;
    private float damage;
    private PickupClaim claim;

    static WorkstationRecovery start(BlockPos site, Item item, int before, RouteExecutor route) {
        // A table retained over nearby work may still have an active
        // departure route. Recovery must plan from here back to the site.
        route.clear();
        return new WorkstationRecovery(site, item, before);
    }

    WorkstationRecovery(BlockPos site, Item item, int before) {
        this.site = site.toImmutable();
        this.item = item;
        drop = new ItemStack(item);
        this.before = before;
    }

    boolean fresh() { return approach == 0 && swings == 0 && !staged && !clearedBefore && claim == null; }
    PickupClaim claim() { return claim; }
    int pickupTicks() { return pickupTicks; }

    boolean takeSwap() {
        boolean pending = waitingForPick;
        waitingForPick = false;
        return pending;
    }

    // A route may end just short of an actual ray. Give the player a few
    // ticks to settle, then release a corner that cannot safely be cleared.
    Step approachResult(RouteExecutor.Status result) {
        if (result == RouteExecutor.Status.STUCK || result == RouteExecutor.Status.COMPLETE && ++blocked >= 6)
            return swings > 0 ? confirm() : Step.STALLED;
        return Step.APPROACH;
    }

    boolean permits(BlockState block, ItemStack hand, Inventory pack) {
        return block.getBlock().asItem() == item && (!block.isToolRequired() || hand.isSuitableFor(block))
            && InventoryTriage.canAccept(pack, drop, false);
    }

    boolean needsRoom(Inventory pack) {
        return (claim == null || pack.count(item) <= before) && !InventoryTriage.canAccept(pack, drop, false);
    }

    Step next(BlockState block, Inventory pack, boolean reachable, float progress) {
        // A final attack can take effect on the last allowed tick. Inspect
        // the site before testing any deadline or requiring another tool.
        if (block.isAir() || block.isReplaceable()) {
            if (claim == null) claim = new PickupClaim(site, before, 0);
            else pickupTicks++;
            // Collection itself can occupy the last slot. Only clear if
            // the workstation is still outstanding, once for this pickup.
            if (needsRoom(pack)) {
                if (clearedAfter) return Step.FULL;
                clearedAfter = true;
                return Step.MAKE_ROOM;
            }
            return Step.COLLECT;
        }
        if (claim != null || block.getBlock().asItem() != item) return Step.CHANGED;
        if (confirming > 0) return confirm();
        // A matching item picked up en route cannot settle this break.
        before = Math.max(before, pack.count(item));
        if (block.isToolRequired()) {
            int slot = 0, end = Math.min(36, pack.size());
            while (slot < end && !pack.getStack(slot).isSuitableFor(block)) slot++;
            if (slot == end) return swings > 0 ? confirm() : Step.NO_TOOL;
            if (reachable && slot >= 9) {
                if (staged) return Step.NO_TOOL;
                staged = waitingForPick = true;
                return Step.PREPARE_PICK;
            }
        }
        if (!reachable) {
            damage = 0;
            if (++approach <= 140) return Step.APPROACH;
            return swings > 0 ? confirm() : Step.STALLED;
        }
        if (needsRoom(pack)) {
            if (clearedBefore) return swings > 0 ? confirm() : Step.FULL;
            clearedBefore = true;
            return Step.MAKE_ROOM;
        }

        // Motor reports damage only for this exact held cut. A reset after
        // displacement can make real progress again, but cannot reset swings.
        boolean advancing = progress > damage;
        damage = progress;
        stalled = advancing ? 0 : stalled + 1;
        // A dry hand needs about 75 ticks on a table. Only an advancing
        // final cut earns another such interval. A missed ray cannot renew it.
        swings++;
        if (stalled > 40 || swings > 140 && (!advancing || swings > 220)) return confirm();
        return Step.STRIKE;
    }

    private Step confirm() {
        return ++confirming <= 3 ? Step.CONFIRM : Step.STALLED;
    }
}
