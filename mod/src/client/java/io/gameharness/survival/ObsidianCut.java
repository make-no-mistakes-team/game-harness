package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A lake crust is a work site, not evidence that the cell under the next cut is solid. */
final class ObsidianCut {
    enum Protection { CUT_READY, POUR, INSPECT, UNSAFE }

    private static boolean shallow(BlockState state) {
        return state != null && state.isOf(Blocks.WATER) && state.get(FluidBlock.LEVEL) < 8;
    }

    // A previous cut can now be a water-filled basin. Require an actual
    // floor and closed outer sides; flowing water alone says nothing about either.
    private static boolean sealedPocket(Function<BlockPos, BlockState> seen, BlockPos cut, BlockPos cell) {
        if (!shallow(seen.apply(cell)) || !Perception.isSolidSupport(seen.apply(cell.down()))) return false;
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos neighbor = cell.offset(side);
            if (!neighbor.equals(cut) && !Perception.isSolidSupport(seen.apply(neighbor))) return false;
        }
        return true;
    }

    static Protection protection(Perception sight, BlockPos cut) {
        var above = sight.getObserved(cut.up());
        var below = sight.getObserved(cut.down());
        if (Perception.isHazardBlock(above)) return Protection.UNSAFE;
        boolean wet = shallow(above);
        if (above != null && above.isOf(Blocks.WATER) && !wet) return Protection.UNSAFE;
        boolean lava = below != null ? below.isOf(Blocks.LAVA) : !wet && sight.nearestObserved(sight.observedLava(), cut, 6, null) != null;
        boolean inspect = false, pocket = false;
        for (Direction side : Direction.Type.HORIZONTAL) {
            var rim = sight.getObserved(cut.offset(side));
            if (Perception.isHazardBlock(rim)) return Protection.UNSAFE;
            if (lava || wet) {
                if (rim == null) inspect = true;
                else if (!Perception.isSolidSupport(rim)) {
                    if (!wet || pocket || !Perception.isSolidSupport(below)
                            || !sealedPocket(sight::getObserved, cut, cut.offset(side))) return Protection.UNSAFE;
                    pocket = true;
                }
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
        if (distant(feet, cut) || !pursuit.retrying() && feet.getSquaredDistance(cut) > 4 * 4) {
            return pursuit.nearerBank(feet, cut, p -> Pathfinder.dry(sight.getObserved(p)) && landing(sight, p));
        }
        return pursuit.stance(cut.up(), false, p -> stance(sight, cut, p, pouring, true));
    }

    static Pathfinder.Goal bounded(Pathfinder.Goal goal, BlockPos from, BlockPos cut, Predicate<BlockPos> protectedCell) {
        double start = from.getSquaredDistance(cut);
        double limit = Math.max(8, Math.sqrt(start) + 2);
        return new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) { return goal.isSatisfied(x, y, z); }
            public double heuristic(int x, int y, int z) { return goal.heuristic(x, y, z); }
            public boolean acceptsPartial(int x, int y, int z) {
                return cut.getSquaredDistance(x, y, z) < start && goal.acceptsPartial(x, y, z);
            }
            public boolean allowsStep(Pathfinder.Step step) {
                return step.to().getSquaredDistance(cut) <= limit * limit && goal.allowsStep(step)
                    && step.toBreak().stream().noneMatch(protectedCell) && step.toPlace().stream().noneMatch(protectedCell);
            }
        };
    }

    /** Require a short pickup lane as well as a dry mining stance. Pour from one level above the sheet. */
    static boolean stance(Perception sight, BlockPos cut, BlockPos feet, boolean pouring, boolean build) {
        return stance(sight, cut, feet, pouring, build, p -> true);
    }

    static boolean stance(Perception sight, BlockPos cut, BlockPos feet, boolean pouring, boolean build,
                          Predicate<BlockPos> current) {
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
        if (!pouring && steps == 1 && rise == 2 && PickupPassage.open(sight, cut)
                && current.test(cut.up()) && current.test(cut.up(2)) && current.test(cut.up(3))
                && PickupPassage.exit(sight, cut, p -> current.test(p) && current.test(p.up())
                    && current.test(p.down()))) return true;
        // From a raised tread the player must be able to step down beside the opening. The
        // cut itself cannot be that step: its new floor is unknown until after the break.
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos step = feet.offset(side).down(rise == 2 ? 1 : 0);
            int x = Math.abs(step.getX() - cut.getX()), z = Math.abs(step.getZ() - cut.getZ());
            if (x + z != 0 && x <= 1 && z <= 1 && landing(sight, step)
                    && current.test(step) && current.test(step.down()) && current.test(step.up())
                    && (rise != 2 || Pathfinder.dry(sight.getObserved(step.up(2))) && current.test(step.up(2)))) return true;
        }
        return false;
    }

    static boolean landing(Perception sight, BlockPos step) {
        var body = sight.getObserved(step);
        return (Pathfinder.dry(body) || shallow(body))
            && Pathfinder.dry(sight.getObserved(step.up())) && Perception.isSolidSupport(sight.getObserved(step.down()))
            && !sight.isNearKnownLava(step.getX(), step.getY(), step.getZ())
            && !Pathfinder.isAdjacentToOpenLavaDrop(sight, step.getX(), step.getY(), step.getZ());
    }

    /** Lift our own water before entering the sheet when a visible floor
     * and walls now seal the hole. A covered lava cell is still unproven. */
    static boolean sealedCut(Perception sight, BlockPos cut, Function<BlockPos, BlockState> live) {
        if (!Perception.isSolidSupport(sight.getObserved(cut.down())) || !unchanged(sight, live, cut.down()))
            return false;
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos wall = cut.offset(side);
            if (!Perception.isSolidSupport(sight.getObserved(wall)) || !unchanged(sight, live, wall)) return false;
        }
        return true;
    }

    // The nearest payable cut can change after the pour. Recognize the
    // same work sheet when the cut is next to its source.
    static boolean sameCover(BlockPos cut, BlockPos source, boolean owned) {
        return owned && source != null && cut.getY() + 1 == source.getY()
            && cut.up().getManhattanDistance(source) <= 2;
    }

    static boolean wetStance(Perception sight, BlockPos cut, BlockPos feet, Predicate<BlockPos> clear) {
        return feet.getY() == cut.getY() + 1 && feet.getManhattanDistance(cut.up()) == 1
            && shallow(sight.getObserved(feet)) && shallow(sight.getObserved(cut.up()))
            && protection(sight, cut) == Protection.CUT_READY && landing(sight, feet)
            && sheetStep(sight, feet, cut, true, clear) != null;
    }

    private record Step(BlockPos at, BlockPos first, int distance) {}

    // Only traverse a short, level shelf. The cut may be support now but it
    // must not be part of the only way back to land after the break.
    static BlockPos sheetStep(Perception sight, BlockPos feet, BlockPos cut, boolean leaving,
                              Predicate<BlockPos> clear) {
        if (!landing(sight, feet) || !clear.test(feet)) return null;
        var seen = new HashSet<BlockPos>();
        var queue = new ArrayDeque<Step>();
        seen.add(feet);
        queue.add(new Step(feet, null, 0));
        while (!queue.isEmpty()) {
            var here = queue.removeFirst();
            if (here.distance() >= 3) continue;
            for (Direction side : Direction.Type.HORIZONTAL) {
                var next = here.at().offset(side);
                if (!seen.add(next) || next.down().equals(cut)) continue;
                if (leaving && Perception.isSolidSupport(sight.getObserved(next))
                        && Pathfinder.dry(sight.getObserved(here.at().up(2)))
                        && Pathfinder.dry(sight.getObserved(next.up())) && landing(sight, next.up()) && clear.test(next.up())) {
                    return here.first() == null ? next.up() : here.first();
                }
                if (!landing(sight, next) || !clear.test(next)) continue;
                var first = here.first() == null ? next : here.first();
                boolean dry = Pathfinder.dry(sight.getObserved(next));
                if (leaving ? dry : !dry && wetStance(sight, cut, next, clear)) return first;
                queue.addLast(new Step(next, first, here.distance() + 1));
            }
        }
        return null;
    }

    static boolean balanced(BlockPos feet, Vec3d pos, Vec3d velocity) {
        double x = pos.x - feet.getX() - .5, z = pos.z - feet.getZ() - .5;
        return Math.abs(x) <= .2 && Math.abs(z) <= .2 && velocity.horizontalLengthSquared() <= .0064
            && Math.abs(x + velocity.x * 3) <= .24 && Math.abs(z + velocity.z * 3) <= .24;
    }

    // The broken cell cannot supply a planned tread. After the break a ray
    // may reveal a dry floor and a one-step way back out on another side.
    static boolean canDescendToCut(Perception sight, BlockPos feet, BlockPos cut,
                                   Predicate<BlockPos> clear, Predicate<BlockPos> unchanged) {
        // The player's center can already be over the hole while the
        // trailing edge of the bounding box is still supported by the lip.
        int drop = feet.getY() - cut.getY();
        if (drop < 1 || drop > 2 || feet.getManhattanDistance(cut.up(drop)) > 1
                || !landing(sight, cut) || !Pathfinder.dry(sight.getObserved(cut)) || !clear.test(cut)) return false;
        for (int dy = 2; dy <= drop + 1; dy++) {
            if (!Pathfinder.dry(sight.getObserved(cut.up(dy))) || !unchanged.test(cut.up(dy))) return false;
        }
        return PickupPassage.exit(sight, cut, clear);
    }

    private BlockPos survey;
    private int surveyedAt;

    boolean inspectSheet(BlockPos spot, int tick) {
        if (survey == null || survey.getSquaredDistance(spot) > 9 || tick - surveyedAt > 600) {
            survey = spot.toImmutable();
            surveyedAt = tick;
        }
        return tick - surveyedAt < 24;
    }

    // Live reads can veto a witnessed stance or seal, never discover a new one.
    static boolean unchanged(Perception sight, Function<BlockPos, BlockState> live, BlockPos p) {
        var seen = sight.getObserved(p);
        return seen != null && seen.equals(live.apply(p));
    }

    static boolean liveCover(Perception sight, Function<BlockPos, BlockState> live, BlockPos cut) {
        if (protection(sight, cut) != Protection.CUT_READY || !unchanged(sight, live, cut)) return false;
        if (sight.getObserved(cut.down()) != null && !unchanged(sight, live, cut.down())) return false;
        var below = sight.getObserved(cut.down());
        if (below != null && !Perception.isSolidSupport(below) && !below.isOf(Blocks.LAVA)
                && !unchanged(sight, live, cut.down(2))) return false;
        if (sight.getObserved(cut.up()) != null && !unchanged(sight, live, cut.up())) return false;
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos p = cut.offset(side);
            if (sight.getObserved(p) == null) continue;
            if (!unchanged(sight, live, p)) return false;
            if (shallow(sight.getObserved(p)) && !sealedPocket(
                    q -> unchanged(sight, live, q) ? sight.getObserved(q) : null, cut, p)) return false;
        }
        return true;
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

    static Vec3d contactPoint(BlockPos feet, Vec3d aim) {
        var center = Vec3d.ofBottomCenter(feet);
        return center.add(Math.clamp(aim.x - center.x, -.2, .2), 0, Math.clamp(aim.z - center.z, -.2, .2));
    }

    // At a turn the player can straddle the previous cell while the
    // center has crossed into this one. Clear the corner before strafing.
    static Vec3d walkPoint(Vec3d position, BlockPos next) {
        var feet = BlockPos.ofFloored(position);
        var center = Vec3d.ofBottomCenter(feet);
        if (next.getX() == feet.getX() && Math.abs(position.x - center.x) > .16
                || next.getZ() == feet.getZ() && Math.abs(position.z - center.z) > .16) return center;
        return Vec3d.ofBottomCenter(next);
    }

    // A current can carry loot behind a gap. Require a complete walk to
    // pickup range, then use only its first tread and recheck next tick.
    // The dry return is the same walk in reverse, including any low step.
    static BlockPos dryPickupStep(Perception sight, Vec3d position, Box body, Vec3d aim, Box stack,
                                  BlockPos opening, Predicate<BlockPos> clear, Predicate<BlockPos> current) {
        var feet = BlockPos.ofFloored(position);
        if (!Pathfinder.dry(sight.getObserved(feet)) || !landing(sight, feet) || !clear.test(feet)) return null;
        if (LeafPickup.touching(body, stack)) return feet;
        var queue = new ArrayDeque<Step>();
        var visited = new HashSet<BlockPos>();
        queue.add(new Step(feet, feet, 0));
        visited.add(feet);
        while (!queue.isEmpty()) {
            var here = queue.removeFirst();
            var point = contactPoint(here.at(), aim);
            if (LeafPickup.touching(body.offset(point.subtract(position)), stack)) return here.first();
            if (here.distance() >= 12) continue;
            boolean immediate = here.distance() == 0;
            for (var side : Direction.Type.HORIZONTAL) {
                var next = here.at().offset(side);
                if (next.withY(opening.getY()).equals(opening) || !Pathfinder.dry(sight.getObserved(next))) continue;
                if (!Perception.isSolidSupport(sight.getObserved(next.down()))) {
                    if (here.at().getY() != feet.getY()
                            || !canDescendToCut(sight, here.at(), next.down(),
                                immediate ? clear : p -> true, immediate ? current : p -> true)) continue;
                    next = next.down();
                    if (PortalWorksite.exposedDrop(sight, here.at(), next)
                            && !RouteExecutor.dryTerrace(drop(here.at(), next), sight::getObserved, sight::getObserved))
                        continue;
                }
                // Price later steps from perception alone. Live checks can veto
                // only the step we're about to take and its way back out.
                if (!visited.add(next) || !landing(sight, next) || immediate && !clear.test(next)) continue;
                queue.add(new Step(next, immediate ? next : here.first(), here.distance() + 1));
            }
        }
        return null;
    }

    private BlockPos block;
    private Item item;
    private int before;
    private int swing;
    private record Miss(BlockPos pos, Item item, int before, int tick) {}
    private Miss miss;
    private record Rejection(BlockPos target, BlockPos from, Protection cover, int tick) {}
    private final ArrayDeque<Rejection> rejected = new ArrayDeque<>();
    private int broken = -1;
    private int reclaimed = -1;
    private int entity = -1;
    private Vec3d sighting;
    private Box stack;
    private int seenAt;
    private boolean drifted;
    private Pathfinder.Plan descent;

    void reject(BlockPos target, BlockPos feet, Protection cover, int tick) {
        if (target == null) return;
        rejected.addLast(new Rejection(target.toImmutable(), feet.toImmutable(), cover, tick));
        while (rejected.size() > 16) rejected.removeFirst();
    }

    boolean exhausted(BlockPos target, BlockPos feet, Protection cover, int tick) {
        for (var failure : rejected) {
            if (tick - failure.tick() < 600 && failure.cover() == cover
                    && failure.target().getSquaredDistance(target) <= 3 && failure.from().getSquaredDistance(feet) <= 16) return true;
        }
        return false;
    }

    void begin(BlockPos target, Item drop, int inventory, int tick) {
        block = target;
        item = drop;
        before = inventory;
        swing = tick;
    }

    void confirm(BlockPos pos, int tick) {
        if (!pending() && block != null && tick >= swing && block.equals(pos)) broken = tick;
    }

    BlockPos block() { return block; }
    Item item() { return item; }
    boolean pending() { return broken >= 0; }
    boolean committed(int tick) {
        // A confirmed scoop can leave flowing water between the ledge
        // and a moving stack. Allow one short runoff interval per cut.
        return pending() && tick - broken <= (reclaimed < 0 ? 90 : 130);
    }

    void reclaimed(int tick) {
        if (committed(tick) && tick >= broken && reclaimed < 0) reclaimed = tick;
    }

    boolean draining(int tick, BlockState step) {
        return reclaimed >= 0 && tick - reclaimed < 40 && step != null && step.isOf(Blocks.WATER);
    }
    boolean collected(int count) { return count > before; }
    int age(int tick) { return tick - broken; }

    void observe(Item drop, int id, Vec3d position, Box bounds, int tick) {
        if (!committed(tick) || tick < broken || drop != item || entity != -1 && entity != id) return;
        // Establish identity at the break. Water can carry the very same
        // stack past that radius while the player climbs onto a dry shelf.
        int reach = entity == -1 ? 3 : 10;
        if (position.squaredDistanceTo(Vec3d.ofCenter(block)) > reach * reach) {
            if (entity == id) {
                drifted = true;
                stack = null;
            }
            return;
        }
        entity = id;
        sighting = position;
        stack = bounds;
        seenAt = tick;
        drifted |= !BlockPos.ofFloored(position).withY(block.getY()).equals(block);
    }

    Vec3d aim() { return sighting == null ? Vec3d.ofCenter(block) : sighting; }

    boolean drifted() { return drifted; }

    boolean touching(Box body) { return stack != null && LeafPickup.touching(body, stack); }

    private static Pathfinder.Step drop(BlockPos rim, BlockPos lower) {
        return new Pathfinder.Step(rim, lower, Pathfinder.MoveKind.DROP, List.of(), List.of(), 9);
    }

    Pathfinder.Plan descent() { return descent; }

    BlockPos heldRim(Box body) {
        if (descent == null) return null;
        var rim = descent.steps().getFirst().from();
        return RouteExecutor.supportsPlayer(body, rim.down()) ? rim : null;
    }

    BlockPos followDrift(Perception sight, Vec3d position, Box body, int tick, int inventory, boolean ashore,
                         Predicate<BlockPos> clear, Predicate<BlockPos> current) {
        if (!drifted || !ashore || !committed(tick) || collected(inventory)
                || stack == null || tick - seenAt > 20) return null;
        var feet = BlockPos.ofFloored(position);
        if (descent != null && feet.equals(descent.bestNode().up())) {
            // The heel may still be supported after turning or reacquiring
            // this stack. The fresh sighting and the original pickup budget
            // decide whether to reprice the walk from the real support.
            var rim = heldRim(body);
            if (rim == null) return null;
            var start = Vec3d.ofBottomCenter(rim);
            var next = dryPickupStep(sight, start, body.offset(start.subtract(position)), sighting, stack,
                block, clear, current);
            return descent.bestNode().equals(next) ? next : null;
        }
        var next = dryPickupStep(sight, position, body, sighting, stack, block, clear, current);
        if (next != null && next.getY() == feet.getY() - 1) {
            // Rechecking a step must not restart its executor timeout.
            if (descent == null || !next.equals(descent.bestNode()) || !feet.equals(heldRim(body))) {
                descent = new Pathfinder.Plan(List.of(drop(feet, next)), true, next, true);
            }
        } else descent = null;
        return next;
    }

    boolean stillInCut() {
        return !drifted && (sighting == null || BlockPos.ofFloored(sighting).equals(block)
            || BlockPos.ofFloored(sighting).equals(block.down()));
    }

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
        survey = null;
        rejected.clear();
    }

    void clear() {
        block = null;
        descent = null;
        item = null;
        sighting = null;
        drifted = false;
        stack = null;
        entity = broken = reclaimed = -1;
    }
}
