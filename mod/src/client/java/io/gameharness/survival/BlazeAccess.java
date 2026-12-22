package io.gameharness.survival;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.ToDoubleFunction;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.inventory.Inventory;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** A short approach to a witnessed block. Never infer a floor from the
 * fortress, or extend a cut beyond the face that can be checked now. */
final class BlazeAccess {
    static final int RANGE = 32;
    private static final int CUTS = 8;
    private final Set<BlockPos> paid = new HashSet<>();
    private final Set<BlockPos> rejected = new HashSet<>();
    private BlockPos aim;
    private int since, attempts;
    private BlockPos inspection;
    private int looks;

    record Opening(BlockPos from, BlockPos to, List<BlockPos> cuts, double cost) {
        BlockPos first() { return cuts.getFirst(); }
    }

    // The live handoff and the planned endpoint must agree. Seeing the
    // spawner mid-crossing is not a reason to stop beside a flame.
    static boolean canWatch(Perception sight, BlockPos feet, BlockPos site) {
        return BlazeHunt.lookout(sight, feet, site) && !FirePassage.beside(feet, sight::getObserved);
    }

    /** RouteExecutor owns actual keys and rechecks every landing. Search
     * only witnessed one-block transitions that remain usable in reverse. */
    static Pathfinder.Plan walk(Pathfinder paths, Perception sight, BlockPos feet, BlockPos site, boolean partial) {
        if (!BlazeHunt.knownSite(sight, feet, site) || !Encounter.dry(sight, feet)) return null;
        var goal = new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                var p = new BlockPos(x, y, z);
                return canWatch(sight, p, site);
            }
            public double heuristic(int x, int y, int z) {
                return Pathfinder.ticksEstimate(x, y, z, site.getX(), site.getY(), site.getZ());
            }
            public boolean allowsStep(Pathfinder.Step step) {
                var to = step.to();
                int dy = to.getY() - step.from().getY();
                return step.toBreak().isEmpty() && step.toPlace().isEmpty() && Math.abs(dy) <= 1
                    && !to.down().equals(site) && to.getSquaredDistance(site) <= RANGE * RANGE
                    && Encounter.dry(sight, to) && FirePassage.allows(step, sight, feet)
                    && (dy >= 0 || Pathfinder.dry(sight.getObserved(to.up(2))));
            }
            public boolean acceptsPartial(int x, int y, int z) {
                var at = new BlockPos(x, y, z);
                return partial && tread(sight, at) && distance(at, site) < distance(feet, site) - .45;
            }
        };
        var route = paths.search(sight, null, feet, goal, HuntPursuit.incidentalPath());
        if (!route.complete() && (!partial || route.isEmpty()) || route.steps().size() > 44) return null;
        return FirePassage.guard(route, sight);
    }

    private static double distance(BlockPos feet, BlockPos site) {
        return Math.sqrt(feet.getSquaredDistance(site)) + .4 * Math.abs(feet.getY() - site.getY());
    }

    private static boolean tread(Perception sight, BlockPos p) {
        return Encounter.dry(sight, p) && !Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ());
    }

    static boolean terrain(BlockState block) {
        return block != null && (block.isOf(Blocks.SOUL_SAND) || block.isOf(Blocks.SOUL_SOIL)
            || block.isOf(Blocks.NETHERRACK) || block.isOf(Blocks.BASALT) || block.isOf(Blocks.BLACKSTONE)
            || block.isOf(Blocks.NETHER_BRICKS) || block.isOf(Blocks.NETHER_BRICK_FENCE));
    }

    static double price(Inventory inventory, BlockState block) {
        double speed = block.isToolRequired() ? 0 : 1;
        for (int i = 0; i < Math.min(9, inventory.size()); i++) {
            var tool = inventory.getStack(i);
            if (tool.isEmpty() || block.isToolRequired() && !tool.isSuitableFor(block)
                    || tool.isDamageable() && tool.getMaxDamage() - tool.getDamage() <= 2) continue;
            speed = Math.max(speed, tool.getMiningSpeedMultiplier(block));
        }
        return speed == 0 ? Double.POSITIVE_INFINITY
            : 6 + Math.ceil(30 * block.getHardness(null, BlockPos.ORIGIN) / speed);
    }

    /** A cut is justified only by a supported adjacent stance closer to
     * the site. Price head clearance before the tread and before committing
     * to the first face. Prefer a walk around an obstacle when one exists. */
    Opening opening(Perception sight, BlockPos feet, BlockPos site,
                    ToDoubleFunction<BlockState> price, Predicate<BlockPos> allowed) {
        if (!BlazeHunt.knownSite(sight, feet, site) || !tread(sight, feet)) return null;
        Opening best = null;
        double bestCost = Double.POSITIVE_INFINITY;
        for (var side : Direction.Type.HORIZONTAL) {
            for (int dy = -1; dy <= 1; dy++) {
                BlockPos to = feet.offset(side).up(dy);
                if (distance(to, site) >= distance(feet, site) - .15 || to.down().equals(site)
                        || !Perception.isSolidSupport(sight.getObserved(to.down()))
                        || Pathfinder.isAdjacentToOpenLavaDrop(sight, to.getX(), to.getY(), to.getZ())
                        || sight.isNearKnownLava(to.getX(), to.getY(), to.getZ())) continue;
                List<BlockPos> clearance = new ArrayList<>();
                if (dy != 0) clearance.add((dy > 0 ? feet : to).up(2));
                clearance.add(to.up());
                clearance.add(to);
                List<BlockPos> cuts = new ArrayList<>();
                double cost = 0;
                for (var p : clearance) {
                    var block = sight.getObserved(p);
                    if (Pathfinder.dry(block)) continue;
                    if (!terrain(block) || p.equals(site) || rejected.contains(p) || p.down().equals(site)
                            || Pathfinder.protectedBlock(sight.getObserved(p.up()))
                            || sight.isNearKnownFluidAboveOrSide(p.getX(), p.getY(), p.getZ())
                            || sight.isNearKnownLava(p.getX(), p.getY(), p.getZ()) || !allowed.test(p)) {
                        cost = Double.POSITIVE_INFINITY;
                        break;
                    }
                    var above = sight.getObserved(p.up());
                    if (above != null && above.getBlock() instanceof FallingBlock) {
                        cost = Double.POSITIVE_INFINITY;
                        break;
                    }
                    cost += price.applyAsDouble(block);
                    cuts.add(p);
                }
                if (cuts.isEmpty() || cost > 65 || paid.size() + cuts.stream().filter(p -> !paid.contains(p)).count() > CUTS)
                    continue;
                double total = cost + 10 * distance(to, site);
                if (total < bestCost) {
                    bestCost = total;
                    best = new Opening(feet, to, List.copyOf(cuts), cost);
                }
            }
        }
        return best;
    }

    /** Recheck a missing tread or head clearance with an ordinary view ray.
     * A known solid wall does not warrant more staring at its far side. */
    BlockPos inspect(Perception sight, BlockPos feet, BlockPos site) {
        BlockPos best = null;
        double gap = Double.POSITIVE_INFINITY;
        for (var side : Direction.Type.HORIZONTAL) {
            var next = feet.offset(side);
            double distance = next.getSquaredDistance(site);
            if (distance >= gap || distance >= feet.getSquaredDistance(site)) continue;
            var low = sight.getObserved(next);
            var head = sight.getObserved(next.up());
            BlockPos point = null;
            if (head == null) point = next.up();
            else if (!Pathfinder.dry(head)) continue;
            else if (low == null) point = next;
            else if (Perception.isSolidSupport(low)) {
                if (sight.getObserved(next.up(2)) == null) point = next.up(2);
                else if (sight.getObserved(feet.up(2)) == null) point = feet.up(2);
            } else if (Pathfinder.dry(low)) {
                if (sight.getObserved(next.down()) == null) point = next.down();
                else if (Pathfinder.dry(sight.getObserved(next.down())) && sight.getObserved(next.down(2)) == null)
                    point = next.down(2);
            }
            if (point != null) {
                best = point;
                gap = distance;
            }
        }
        if (best == null) return null;
        if (!best.equals(inspection)) {
            inspection = best;
            looks = 0;
        }
        return ++looks <= 12 ? best : null;
    }

    boolean begin(BlockPos p, int tick) {
        if (rejected.contains(p) || paid.size() >= CUTS && !paid.contains(p)) return false;
        if (!p.equals(aim)) {
            aim = p;
            since = tick;
        }
        if (tick - since >= 65) {
            rejected.add(p);
            return false;
        }
        paid.add(p);
        return true;
    }

    void reject(BlockPos p) { rejected.add(p); }
    boolean retry() { return ++attempts <= 2; }
}
