package io.gameharness.survival;

import net.minecraft.block.BlockState;
import net.minecraft.block.LeavesBlock;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A tree can block a stride, but a low canopy alone does not require a jump. */
final class ForestTravel {
    private ForestTravel() {}

    private static boolean tree(BlockState block) {
        return block != null && (block.getBlock() instanceof LeavesBlock || block.isIn(BlockTags.LOGS));
    }

    static boolean obstructed(Perception sight, BlockPos feet, BlockPos next) {
        if (feet.equals(next)) return false;
        var step = sight.getObserved(next);
        var head = sight.getObserved(next.up());
        return tree(step) || tree(head) || Perception.isSolidSupport(step) && Pathfinder.dry(head)
            && (tree(sight.getObserved(feet.up(2))) || tree(sight.getObserved(next.up(2))));
    }

    /** Compare a short flank with clearing the actual passage. Both need
     * observed footing beyond the obstruction. The executor owns each cut. */
    static Pathfinder.Plan through(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                                   BlockPos feet, double heading, SurfaceCourse course, int tick) {
        if (!LavaSurvey.tread(sight, feet)) return null;
        var from = Vec3d.ofBottomCenter(feet);
        double east = Math.cos(heading), south = Math.sin(heading);
        var goal = new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                if ((x - feet.getX()) * east + (z - feet.getZ()) * south < 2) return false;
                var end = new BlockPos(x, y, z);
                return LavaSurvey.tread(sight, end) && !course.revisits(end, tick);
            }
            public boolean allowsStep(Pathfinder.Step step) {
                var to = step.to();
                int x = to.getX() - feet.getX(), z = to.getZ() - feet.getZ();
                if (Math.abs(to.getY() - feet.getY()) > 1 || x * east + z * south < -1
                        || x * x + z * z > 16 || Math.abs(z * east - x * south) > 2.5
                        || tree(sight.getObserved(to.down())) || !step.toPlace().isEmpty()
                        || Pathfinder.isAdjacentToOpenLavaDrop(sight, to.getX(), to.getY(), to.getZ())
                        || step.from().equals(feet) && !course.allowsPassage(from, Math.atan2(z, x), tick)) return false;
                for (BlockPos cut : step.toBreak()) if (!LedgeExit.dryLeaf(sight.getObserved(cut))) return false;
                return true;
            }
            public double heuristic(int x, int y, int z) {
                return 4.2 * Math.max(0, 2 - (x - feet.getX()) * east - (z - feet.getZ()) * south);
            }
            public boolean acceptsPartial(int x, int y, int z) { return false; }
        };
        var walk = paths.search(sight, player, feet, goal, TerrainPassage.WALK);
        if (TerrainPassage.useful(walk, feet, heading)) return walk;
        var opening = paths.search(sight, player, feet, goal, Pathfinder.Options.travel(0, false));
        return TerrainPassage.useful(opening, feet, heading) ? opening : null;
    }

    static boolean canopyWork(Pathfinder.Plan path, Perception sight) {
        for (var step : path.steps()) {
            if (step.to().getY() > step.from().getY() && tree(sight.getObserved(step.to().down()))) return true;
            for (var cut : step.toBreak()) if (LedgeExit.dryLeaf(sight.getObserved(cut))) return true;
        }
        return false;
    }

    /** Do not build to chase a partial route. Keep an existing ascent that
     * really reaches the target when the free approach cannot get there. */
    static Pathfinder.Plan approach(Pathfinder paths, Perception sight, ClientPlayerEntity player, BlockPos feet,
                                    Pathfinder.Goal goal, Pathfinder.Options options) {
        var route = paths.search(sight, player, feet, goal, options);
        boolean building = route.steps().stream().anyMatch(s -> !s.toPlace().isEmpty());
        if (!building && !canopyWork(route, sight)) return route;
        var ground = new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) { return goal.isSatisfied(x, y, z); }
            public double heuristic(int x, int y, int z) { return goal.heuristic(x, y, z); }
            public boolean allowsStep(Pathfinder.Step step) {
                return goal.allowsStep(step) && !tree(sight.getObserved(step.to().down()))
                    && !Pathfinder.isAdjacentToOpenLavaDrop(sight, step.to().getX(), step.to().getY(), step.to().getZ());
            }
        };
        var walk = paths.search(sight, player, feet, ground, TerrainPassage.WALK);
        if (walk.complete() && (!route.complete() || walk.steps().size() <= route.steps().size() + 4)) return walk;
        if (!route.complete() && !walk.isEmpty()) return walk;
        if (building && (!SurfaceCrossing.fundedRoute(route, sight) || canopyWork(route, sight)))
            return paths.search(sight, player, feet, goal, Pathfinder.Options.travel(0, options.allowRunningJump()));
        return route;
    }
}
