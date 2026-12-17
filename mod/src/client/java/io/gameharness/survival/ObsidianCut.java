package io.gameharness.survival;

import net.minecraft.block.Blocks;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A lake crust is a work site, not evidence that the cell under the next cut is solid. */
final class ObsidianCut {
    enum Protection { CUT_READY, POUR, INSPECT, UNSAFE }

    static Protection protection(Perception sight, BlockPos cut) {
        var above = sight.getObserved(cut.up());
        var below = sight.getObserved(cut.down());
        if (Perception.isHazardBlock(above)) return Protection.UNSAFE;
        boolean wet = above != null && above.isOf(Blocks.WATER);
        boolean lava = below != null ? below.isOf(Blocks.LAVA) : !wet && sight.nearestObserved(sight.observedLava(), cut, 6, null) != null;
        boolean inspect = false;
        for (Direction side : Direction.Type.HORIZONTAL) {
            var rim = sight.getObserved(cut.offset(side));
            if (Perception.isHazardBlock(rim)) return Protection.UNSAFE;
            // A stream over obsidian can still sweep drops through a hole at the edge.
            // Require a witnessed lip on all four sides before relying on water cover.
            if (lava || wet) {
                if (rim == null) inspect = true;
                else if (!Perception.isSolidSupport(rim)) return Protection.UNSAFE;
            }
        }
        if (inspect) return Protection.INSPECT;
        if (Perception.isSolidSupport(below)) return Protection.CUT_READY;
        if (below != null && !below.isOf(Blocks.LAVA)) {
            // A freestanding frame can drop an item onto a witnessed lower shelf, not down a shaft.
            return (Pathfinder.dry(below) || below.isOf(Blocks.WATER)) && Perception.isSolidSupport(sight.getObserved(cut.down(2)))
                ? Protection.CUT_READY : Protection.UNSAFE;
        }
        if (wet || !lava) return Protection.CUT_READY;
        if (above == null) return Protection.INSPECT;
        return BucketPlacement.accepts(Items.WATER_BUCKET, above) ? Protection.POUR : Protection.UNSAFE;
    }

    static BlockPos inspectionCell(Perception sight, BlockPos cut) {
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos neighbor = cut.offset(side);
            if (sight.getObserved(neighbor) == null) return neighbor;
        }
        return cut;
    }

    static boolean distant(BlockPos feet, BlockPos cut) { return feet.getSquaredDistance(cut) > 8 * 8; }

    static Pathfinder.Goal approach(Perception sight, MiningFace.Pursuit pursuit, BlockPos feet, BlockPos cut, boolean pouring) {
        if (distant(feet, cut)) {
            return pursuit.nearerBank(feet, cut, p -> Pathfinder.dry(sight.getObserved(p)) && landing(sight, p));
        }
        return pursuit.stance(cut.up(), false, p -> stance(sight, cut, p, pouring, true));
    }

    /** Require a short pickup lane as well as a dry mining stance. Pour from one level above the sheet. */
    static boolean stance(Perception sight, BlockPos cut, BlockPos feet, boolean pouring, boolean build) {
        int dx = cut.getX() - feet.getX(), dz = cut.getZ() - feet.getZ(), rise = feet.getY() - cut.getY();
        int steps = Math.abs(dx) + Math.abs(dz);
        if (steps == 0 || steps > 2 || rise > 2 || rise < -1 || pouring && rise != 2) return false;
        if (!Pathfinder.dry(sight.getObserved(feet)) || !Pathfinder.dry(sight.getObserved(feet.up()))
                || sight.isNearKnownLava(feet.getX(), feet.getY(), feet.getZ())
                || Pathfinder.isAdjacentToOpenLavaDrop(sight, feet.getX(), feet.getY(), feet.getZ())) return false;
        var floor = sight.getObserved(feet.down());
        if (!Perception.isSolidSupport(floor) && !(build && rise == 2 && floor != null && floor.isReplaceable()
                && !Perception.isHazardBlock(floor) && Perception.isSolidSupport(sight.getObserved(feet.down(2))))) return false;
        if (rise < 1 && sight.isNearKnownFluidAboveOrSide(cut.getX(), cut.getY(), cut.getZ())) return false;
        if (rise < 2 && Math.abs(dx) <= 1 && Math.abs(dz) <= 1) return true;
        // From a raised tread the player must be able to step down beside the opening. The
        // cut itself cannot be that step: its new floor is unknown until after the break.
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos step = feet.offset(side).down(rise == 2 ? 1 : 0);
            int x = Math.abs(step.getX() - cut.getX()), z = Math.abs(step.getZ() - cut.getZ());
            if (x + z != 0 && x <= 1 && z <= 1 && landing(sight, step)) return true;
        }
        return false;
    }

    static boolean landing(Perception sight, BlockPos step) {
        var body = sight.getObserved(step);
        return (Pathfinder.dry(body) || body != null && body.isOf(Blocks.WATER))
            && Pathfinder.dry(sight.getObserved(step.up())) && Perception.isSolidSupport(sight.getObserved(step.down()))
            && !Pathfinder.isAdjacentToOpenLavaDrop(sight, step.getX(), step.getY(), step.getZ());
    }

    /** Walk one witnessed, breathable tread at a time; don't swim a direct line to a floating entity. */
    static BlockPos pickupStep(Perception sight, BlockPos feet, Vec3d item) {
        BlockPos best = feet;
        double score = item.squaredDistanceTo(Vec3d.ofBottomCenter(feet));
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos step = feet.offset(side);
            if (!landing(sight, step)) {
                if (!Pathfinder.dry(sight.getObserved(step.up())) || !landing(sight, step.down())) continue;
                step = step.down();
            }
            double cost = item.squaredDistanceTo(Vec3d.ofBottomCenter(step));
            if (cost < score) {
                best = step;
                score = cost;
            }
        }
        return best;
    }

    private BlockPos block;
    private Item item;
    private int before;
    private int swing;
    private record Miss(BlockPos pos, Item item, int before, int tick) {}
    private Miss miss;
    private int broken = -1;
    private int entity = -1;
    private Vec3d sighting;

    void begin(BlockPos target, Item drop, int inventory, int tick) {
        block = target;
        item = drop;
        before = inventory;
        swing = tick;
    }

    void confirm(BlockPos pos, int tick) {
        if (block != null && tick >= swing && block.equals(pos)) broken = tick;
    }

    BlockPos block() { return block; }
    Item item() { return item; }
    boolean pending() { return broken >= 0; }
    boolean committed(int tick) { return pending() && tick - broken <= 90; }
    boolean collected(int count) { return count > before; }
    int age(int tick) { return tick - broken; }

    void observe(Item drop, int id, Vec3d position) {
        if (drop != item || entity != -1 && entity != id || position.squaredDistanceTo(aim()) > 9) return;
        entity = id;
        sighting = position;
    }

    Vec3d aim() { return sighting == null ? Vec3d.ofCenter(block) : sighting; }

    /** A retreat can outlast the pickup window. A replacement order alone doesn't make the same outlet safe. */
    void endTask(int inventory, int tick) {
        if (pending() && !collected(inventory)) miss = new Miss(block, item, before, tick);
        clear();
    }

    boolean missedNearby(BlockPos target, Item drop, int inventory, int tick) {
        if (miss == null || drop != miss.item()) return false;
        if (inventory > miss.before() || tick - miss.tick() > 600) {
            miss = null;
            return false;
        }
        return miss.pos().getSquaredDistance(target) <= 16;
    }

    void reset() {
        clear();
        miss = null;
    }

    void clear() {
        block = null;
        item = null;
        sighting = null;
        entity = broken = -1;
    }
}
