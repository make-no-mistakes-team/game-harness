package io.gameharness.survival;

import net.minecraft.item.Item;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;

/** A single support cut, followed by a confirmed pickup, not an order to climb the tree. */
final class LeafPickup {
    enum Action { CUT, WALK, WAIT, COLLECTED, EXPIRED, RELEASE }

    final int id;
    final Item item;
    final BlockPos leaf;
    private final PickupClaim claim;
    private int lastTick;
    private boolean opened;

    LeafPickup(int id, Item item, BlockPos leaf, int carried, int tick) {
        this.id = id;
        this.item = item;
        this.leaf = leaf;
        lastTick = tick;
        claim = new PickupClaim(leaf.up(), carried, tick);
    }

    static boolean touching(Box body, Box stack) {
        // PlayerEntity.tickMovement checks this box before the item's pickup delay and inventory test.
        return body.expand(1, .5, 1).intersects(stack);
    }

    static BlockPos landing(BlockPos feet, Box body, Box stack, BlockPos leaf, boolean resting, CanopyExit.Probe probe) {
        // A stack on a seam may stay on the other block. Never clear a second support to find out.
        if (!resting || leaf.getY() < feet.getY() || Math.abs(stack.minY - leaf.getY() - 1) > .01
                || stack.minX < leaf.getX() || stack.maxX > leaf.getX() + 1
                || stack.minZ < leaf.getZ() || stack.maxZ > leaf.getZ() + 1
                || MiningFace.supports(body, leaf) || touching(body, stack)
                || probe.at(leaf) != CanopyExit.Cell.LEAF || probe.at(leaf.up()) != CanopyExit.Cell.OPEN) return null;
        for (int y = leaf.getY() - 1; y >= feet.getY(); y--) {
            BlockPos below = leaf.withY(y);
            CanopyExit.Cell cell = probe.at(below);
            if (cell == CanopyExit.Cell.BLOCKED) return null;
            if (cell != CanopyExit.Cell.OPEN) {
                // A lower shelf is fine if the stack will fall straight into pickup range.
                // Never plan another cut or a climb to that shelf.
                return touching(body, stack.offset(0, y + 1 - stack.minY, 0)) ? below.up() : null;
            }
        }
        BlockPos at = leaf.withY(feet.getY());
        return CanopyExit.levelPath(feet, at, p -> p.equals(leaf) ? CanopyExit.Cell.OPEN : probe.at(p)) ? at : null;
    }

    Action next(int tick, int carried, boolean gone, BlockPos seen, boolean close) {
        if (tick - lastTick > 1 || opened && !gone) return Action.RELEASE;
        lastTick = tick;
        opened = gone;
        PickupClaim.Result result = claim.observe(tick, carried, seen, close);
        if (result == PickupClaim.Result.COLLECTED) return Action.COLLECTED;
        if (result == PickupClaim.Result.EXPIRED) return Action.EXPIRED;
        if (!gone && !leaf.up().equals(seen)) return Action.RELEASE;
        if (result == PickupClaim.Result.WAIT) return Action.WAIT;
        if (!gone) return Action.CUT;
        // Item physics may not notice the missing support for several ticks.
        return seen == null || seen.getY() > leaf.getY() ? Action.WAIT : Action.WALK;
    }
}
