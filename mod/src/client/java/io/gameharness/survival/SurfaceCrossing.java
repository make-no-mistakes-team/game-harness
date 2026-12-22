package io.gameharness.survival;

import java.util.EnumMap;
import java.util.List;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Evidence and material limits for optional surface travel. Emergency
 * climbs, paid work and direct construction have their own permissions. */
final class SurfaceCrossing {
    private SurfaceCrossing() {}

    record Supply(int equipped, int extra, int slot) {}

    // Craft counts are stock targets. A retained request cannot charge
    // the same furnace twice, and a carried result needs no more stone.
    private static int stoneReserve(Inventory pack, Iterable<TaskRunner.Task> pending) {
        var targets = new EnumMap<GuiHands.RecipeId, Integer>(GuiHands.RecipeId.class);
        for (var order : pending) {
            if (order.kind() != TaskRunner.TaskKind.CRAFT) continue;
            var recipe = TaskRunner.parseRecipe(order.target());
            if (recipe != null && TaskPolicy.ingredientCount(recipe.rows, 'r') > 0)
                targets.merge(recipe, Math.max(1, order.count()), Math::max);
        }
        long owed = 0;
        for (var entry : targets.entrySet()) {
            var recipe = entry.getKey();
            int missing = entry.getValue();
            for (int i = 0; i < Math.min(36, pack.size()) && missing > 0; i++) {
                var stack = pack.getStack(i);
                if (stack.isOf(recipe.output)) missing -= stack.getCount();
            }
            if (missing > 0) owed += (long) Math.ceilDiv(missing, recipe.batch) * TaskPolicy.ingredientCount(recipe.rows, 'r');
        }
        return (int) Math.clamp(owed, 3, Integer.MAX_VALUE);
    }

    /** Leave one pick or axe even before the next crafting decision. A
     * backpack stack is only a quote, never permission to place from it. */
    static Supply supply(Inventory pack, boolean emergency) {
        return supply(pack, emergency, List.of());
    }

    static Supply supply(Inventory pack, boolean emergency, Iterable<TaskRunner.Task> pending) {
        int stone = 0;
        for (int i = 0; !emergency && i < Math.min(36, pack.size()); i++) {
            var stack = pack.getStack(i);
            if (stack.isOf(Items.COBBLESTONE) || stack.isOf(Items.COBBLED_DEEPSLATE)
                    || stack.isOf(Items.BLACKSTONE)) stone += stack.getCount();
        }
        int bar = 0, pocket = 0, slot = -1, best = Integer.MAX_VALUE;
        int spare = stone <= 3 ? 0 : Math.max(0, stone - stoneReserve(pack, pending));
        for (int i = 0; i < Math.min(36, pack.size()); i++) {
            var stack = pack.getStack(i);
            if (stack.isEmpty()) continue;
            int rank = Motor.scaffoldDisposableRank(stack.getItem());
            if (rank == Integer.MAX_VALUE) continue;
            int n = stack.getCount();
            if (!emergency && (stack.isOf(Items.COBBLESTONE) || stack.isOf(Items.COBBLED_DEEPSLATE)
                    || stack.isOf(Items.BLACKSTONE))) {
                n = Math.min(n, spare);
                if (i < 9) spare -= n;
            }
            if (i >= 9) pocket = Math.max(pocket, n);
            else if (n > 0) {
                bar += n;
                if (rank < best) {
                    best = rank;
                    slot = i;
                }
            }
        }
        return new Supply(bar, pocket, slot);
    }

    /** A distant roof or the last scaffold is not a witnessed way onward.
     * Keep longer spans for an actual gap, never a row of unsampled floors. */
    static boolean fundedRoute(Pathfinder.Plan path, Perception sight) {
        if (!path.complete() || path.isEmpty()) return false;
        int unproved = 0;
        boolean building = false;
        var end = path.bestNode();
        var start = path.steps().getFirst().from();
        double bearing = Math.atan2(end.getZ() - start.getZ(), end.getX() - start.getX());
        ShoreExit.Probe probe = p -> Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ())
            ? ShoreExit.Cell.BLOCKED : TaskRunner.terrainCell(sight.getObserved(p));
        for (var step : path.steps()) {
            if (step.toPlace().isEmpty()) continue;
            building = true;
            if (step.kind() != Pathfinder.MoveKind.BRIDGE) continue;
            var lower = step.to().down();
            if (ShoreExit.dry(lower, probe) && ShoreExit.continuation(lower, bearing, probe)) return false;
            if (!Pathfinder.dry(sight.getObserved(lower.down())) && ++unproved > 6) return false;
        }
        if (!building) return true;
        return ShoreExit.dry(end, probe) && ShoreExit.continuation(end, bearing, probe);
    }

    static boolean ownsDetour(Pathfinder.Plan selected, Pathfinder.Plan current) {
        return selected != null && selected == current && current.observedTravel()
            && current.steps().stream().allMatch(s -> s.toPlace().isEmpty());
    }

    // At a distant launch, only commit the dry approach. Reassess
    // the water and onward landing from the bank before staging supplies.
    static Pathfinder.Plan walkToBank(Pathfinder.Plan path, Pathfinder.Step firstBuild, ShoreExit.Probe probe) {
        if (firstBuild.kind() != Pathfinder.MoveKind.BRIDGE || !ShoreExit.dry(firstBuild.from(), probe)
                || !ShoreExit.breathable(firstBuild.to().down(), probe)) return null;
        int index = path.steps().indexOf(firstBuild);
        if (index <= 0) return null;
        var steps = path.steps().subList(0, index);
        for (var step : steps) if (!step.toPlace().isEmpty() || !step.toBreak().isEmpty()
                || !ShoreExit.dry(step.to(), probe) || step.from().getY() - step.to().getY() > 1) return null;
        var start = steps.getFirst().from();
        var end = path.bestNode();
        double bearing = Math.atan2(end.getZ() - start.getZ(), end.getX() - start.getX());
        var walk = new Pathfinder.Plan(List.copyOf(steps), true, firstBuild.from(), true);
        return TerrainPassage.useful(walk, start, bearing) ? walk : null;
    }

    /** The edge can be reached long after the route was planned. Hand a
     * newly witnessed channel to the ordinary swimmer before placing. */
    static boolean swim(SurfaceCourse course, ShoreExit shore, BlockPos feet, BlockPos site,
                        Pathfinder.Step step, ChannelSwim.Condition condition, ShoreExit.Probe probe, int tick) {
        if (step.kind() != Pathfinder.MoveKind.BRIDGE || !step.from().equals(feet)
                || !condition.ready() || !ShoreExit.dry(feet, probe)
                || !ShoreExit.breathable(step.to().down(), probe)) return false;
        double bearing = Math.atan2(site.getZ() - feet.getZ(), site.getX() - feet.getX());
        if (shore.avoidsReturn(tick, bearing)
                || !course.allowsPassage(Vec3d.ofBottomCenter(feet), bearing, tick)
                || !course.startSwim(feet, bearing, tick, probe, site)) return false;
        if (!shore.avoidsReturn(tick, course.swimBearing())) return true;
        course.stopSwim(tick);
        return false;
    }
}
