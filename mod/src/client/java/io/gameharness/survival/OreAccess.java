package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.LeavesBlock;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.util.math.BlockPos;

/** A distant outcrop can suggest a view. Only a route to a working
 * stance with a return over its own treads can justify building for it. */
final class OreAccess {
    private static final Pathfinder.Options WALK =
        new Pathfinder.Options(false, true, false, false, false, true, 1, 0);
    private static final int MAX_PLACEMENTS = 4;
    private record Miss(BlockPos ore, BlockPos from, int stock, int tick) {}
    private final ArrayDeque<Miss> misses = new ArrayDeque<>();
    private int epoch = -1, checkedAt = -1, searches;
    private BlockPos deposit;
    private BlockState material;
    private Pathfinder.Plan route;
    private int allowed, remaining;

    static boolean remote(BlockPos feet, BlockPos ore) {
        int rise = ore.getY() - feet.getY();
        int dx = ore.getX() - feet.getX(), dz = ore.getZ() - feet.getZ();
        // The normal local access search already prices an adjacent shelf.
        // Preserve the separate downward approach to a witnessed deposit.
        return rise > 16 || rise >= 0 && dx * dx + dz * dz > (rise >= 3 ? 8 * 8 : 16 * 16);
    }

    // Leave wood, tool stone and a pair of disposable blocks for the way
    // home. Only hotbar stock can pay for an optional outcrop crossing.
    static int stock(Inventory pack) {
        int cheap = 0;
        for (int i = 0; i < Math.min(9, pack.size()); i++) {
            var stack = pack.getStack(i);
            if (Motor.scaffoldDisposableRank(stack.getItem()) < 10) cheap += stack.getCount();
        }
        return Math.clamp(cheap - 2, 0, MAX_PLACEMENTS);
    }

    private void visit(Perception sight) {
        if (epoch == sight.searchEpoch()) return;
        epoch = sight.searchEpoch();
        misses.clear();
        release();
    }

    void release() {
        route = null;
        deposit = null;
        material = null;
    }

    boolean owns(Pathfinder.Plan plan) { return route != null && route == plan; }

    boolean handles(BlockPos feet, BlockPos ore) {
        return remote(feet, ore) || deposit != null && ore.getSquaredDistance(deposit) <= 3;
    }

    // Reject a sighting without a landing cheaply. Limit failed route
    // searches per tick across all the faces in an ordinary ore sample.
    boolean offered(Pathfinder paths, Perception sight, ClientPlayerEntity player, BlockPos feet, BlockPos ore,
                    int stock, int tick, Predicate<BlockPos> safe) {
        visit(sight);
        if (sight.isDiagnosticRevealOres() || !remote(feet, ore)) return true;
        if (checkedAt != tick) {
            checkedAt = tick;
            searches = 0;
        }
        if (searches >= 2 || !possible(sight, ore, safe)) return false;
        for (var miss : misses) {
            if (tick - miss.tick() < 24 && ore.equals(miss.ore()) && feet.getSquaredDistance(miss.from()) <= 4
                    && stock <= miss.stock()) return false;
        }
        searches++;
        if (price(paths, sight, player, feet, ore, stock, new MiningFace.Pursuit(), safe) != null) return true;
        if (misses.size() >= 24) misses.removeFirst();
        misses.addLast(new Miss(ore.toImmutable(), feet.toImmutable(), stock, tick));
        return false;
    }

    // Starts and replans for neighboring faces share one work allowance.
    // A changed target or a new life cannot inherit the last route.
    Pathfinder.Plan start(Pathfinder paths, Perception sight, ClientPlayerEntity player, BlockPos feet, BlockPos ore,
                          int stock, MiningFace.Pursuit pursuit, Predicate<BlockPos> safe) {
        visit(sight);
        boolean fresh = deposit == null || deposit.getSquaredDistance(ore) > 3;
        if (fresh) {
            deposit = ore.toImmutable();
            remaining = MAX_PLACEMENTS;
            allowed = -1;
        }
        if (allowed == 0) return null;
        route = price(paths, sight, player, feet, ore, Math.min(stock, remaining), pursuit, safe);
        if (route != null) {
            material = sight.remembered(ore);
            int places = placements(route, sight);
            remaining -= places;
            if (allowed < 0) allowed = 80 + 18 * route.steps().size() + places * 55 + 60 * cuts(route);
        }
        return route;
    }

    boolean keep(Perception sight, BlockPos ore, int stock, Predicate<BlockPos> safe) {
        if (route == null || allowed <= 0 || epoch != sight.searchEpoch() || material != sight.remembered(ore)
                || ore.getSquaredDistance(deposit) > 3 || !stance(sight, ore, route.bestNode(), safe)) return false;
        allowed--;
        int owed = placements(route, sight);
        if (owed > stock) return false;
        if (owed == 0) return true;
        // A newly flooded exit, lost support or blocked continuation voids
        // the quote before the next payment, even on an already started span.
        for (var step : route.steps()) {
            var p = step.to();
            if (!safe.test(p) || sight.isNearKnownLava(p.getX(), p.getY(), p.getZ())
                    || Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ())
                    || !Perception.isSolidSupport(sight.getObserved(p.down())) && !step.toPlace().contains(p.down())
                    || !Pathfinder.dry(sight.getObserved(p)) && !step.toBreak().contains(p)
                    || !Pathfinder.dry(sight.getObserved(p.up())) && !step.toBreak().contains(p.up())) return false;
        }
        return true;
    }

    private static int placements(Pathfinder.Plan plan, Perception sight) {
        int count = 0;
        for (var step : plan.steps())
            for (var p : step.toPlace()) if (!Perception.isSolidSupport(sight.getObserved(p))) count++;
        return count;
    }

    private static int cuts(Pathfinder.Plan plan) {
        return plan.steps().stream().mapToInt(s -> s.toBreak().size()).sum();
    }

    // Reserve a final use for harvesting. A broken or missing pick cannot
    // fund an optional crossing merely because the landing is still clear.
    static boolean equipped(Inventory pack, Perception sight, BlockPos ore, Pathfinder.Plan plan) {
        var face = sight.remembered(ore);
        if (face == null) return false;
        int uses = 1;
        for (var step : plan.steps()) for (var p : step.toBreak()) {
            var state = sight.getObserved(p);
            if (state == null) return false;
            if (state.isToolRequired()) uses++;
        }
        for (int i = 0; i < Math.min(36, pack.size()); i++) {
            var stack = pack.getStack(i);
            if (TaskRunner.pickaxeTier(stack.getItem()) > 0 && stack.isSuitableFor(face))
                uses -= Math.max(0, stack.getMaxDamage() - stack.getDamage());
        }
        return uses <= 0;
    }

    static boolean possible(Perception sight, BlockPos ore, Predicate<BlockPos> safe) {
        var material = sight.remembered(ore);
        if (material == null || !HeldMining.needsHarvest(material)) return false;
        for (BlockPos p : BlockPos.iterate(ore.add(-1, -4, -1), ore.add(1, 1, 1)))
            if (stance(sight, ore, p, safe)) return true;
        return false;
    }

    private static boolean stance(Perception sight, BlockPos ore, BlockPos p, Predicate<BlockPos> safe) {
        if (!LavaSurvey.tread(sight, p) || !LavaSearch.safeColumn(sight, p)
                || sight.getObserved(p.down()).getBlock() instanceof LeavesBlock
                || !MiningFace.pickupReach(ore, sight, p.getX(), p.getY(), p.getZ()) || !safe.test(p)) return false;
        int dx = p.getX() - ore.getX(), dz = p.getZ() - ore.getZ();
        if (dx == 0 && dz == 0) return true;
        if (dx != 0 && dz != 0) return false;
        // A shelf can catch the drop overhead. An unknown floor under
        // the break is also too little evidence to spend on a long trip.
        int floorY = Math.min(ore.getY() - 1, p.getY());
        if (ore.getY() > p.getY() && Pathfinder.dry(sight.getObserved(ore.withY(floorY)))) floorY--;
        return Perception.isSolidSupport(sight.getObserved(ore.withY(floorY)));
    }

    static Pathfinder.Plan price(Pathfinder paths, Perception sight, ClientPlayerEntity player, BlockPos feet,
                                 BlockPos ore, int stock, MiningFace.Pursuit pursuit, Predicate<BlockPos> safe) {
        if (!LavaSurvey.tread(sight, feet) || !possible(sight, ore, safe)) return null;
        var goal = new Worksite(sight, ore, pursuit.oreStance(ore, sight, safe), safe);
        var path = paths.search(sight, player, feet, goal, WALK);
        if (!path.complete()) path = paths.search(sight, player, feet, goal,
            Pathfinder.Options.access(Math.min(MAX_PLACEMENTS, stock)));
        if (!path.complete() || path.steps().size() > 64 || cuts(path) > 2
                || player != null && !equipped(player.getInventory(), sight, ore, path)) return null;
        // Never undo the way out in order to stand beside the face.
        var supports = new HashSet<BlockPos>();
        supports.add(feet.down());
        for (var step : path.steps()) {
            if (step.toBreak().stream().anyMatch(supports::contains)) return null;
            supports.add(step.to().down());
        }
        return supports.contains(ore) ? null : path;
    }

    private record Worksite(Perception sight, BlockPos ore, Pathfinder.Goal goal, Predicate<BlockPos> safe)
            implements Pathfinder.Goal {
        public boolean isSatisfied(int x, int y, int z) {
            return goal.isSatisfied(x, y, z) && stance(sight, ore, new BlockPos(x, y, z), safe);
        }

        public double heuristic(int x, int y, int z) { return goal.heuristic(x, y, z); }

        public boolean allowsStep(Pathfinder.Step step) {
            var p = step.to();
            if (!goal.allowsStep(step) || !safe.test(p) || p.down().equals(ore)
                    || Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ())) return false;
            // Cardinal one-block rises and drops have a reverse step.
            // A bridge leaves a supported walk. A pillar has no walk down.
            if (p.getY() != step.from().getY() && (Math.abs(p.getY() - step.from().getY()) != 1
                    || p.getManhattanDistance(step.from()) != 2)) return false;
            if (step.kind() != Pathfinder.MoveKind.BRIDGE && !LavaSearch.safeColumn(sight, p)) return false;
            for (var cut : step.toBreak()) {
                var cell = sight.getObserved(cut);
                if (cell == null || HeldMining.needsHarvest(cell) || cut.equals(ore.down())) return false;
            }
            return true;
        }
    }
}
