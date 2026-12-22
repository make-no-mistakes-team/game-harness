package io.gameharness.survival;

import io.gameharness.survival.StandingWork.*;
import java.util.function.Predicate;
import java.util.ArrayDeque;
import java.util.HashSet;
import net.minecraft.block.Blocks;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.Direction;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.Item;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Evaluate physical opportunities from the current senses. No method
 * may infer a walkable surface from a bearing or spend inventory. */
final class StandingActions implements Opportunities {
    private final StandingWork owner;
    private final Perception sight;
    private final Pathfinder paths;
    private final Vec3d look;
    private final BlockPos feet;
    private final Predicate<BlockPos> allowed;
    private final Predicate<ItemEntity> recover;
    private final Item item;

    StandingActions(StandingWork owner, Perception sight, Pathfinder paths, ClientPlayerEntity player,
                    Predicate<BlockPos> allowed, Predicate<ItemEntity> recover, Item item) {
        this(owner, sight, paths, sight.walkingFeet(player), player.getRotationVec(1), allowed, recover, item);
    }

    StandingActions(StandingWork owner, Perception sight, Pathfinder paths, BlockPos feet, Vec3d look,
                    Predicate<BlockPos> allowed, Predicate<ItemEntity> recover, Item item) {
        this.owner = owner;
        this.sight = sight;
        this.paths = paths;
        this.feet = feet;
        this.look = look;
        this.allowed = allowed;
        this.recover = recover;
        this.item = item;
    }

    private boolean eligible(Session session, ItemEntity entity) {
        return entity.isAlive() && entity.isOnGround() && !entity.isTouchingWater()
            && (item != null ? entity.getStack().isOf(item)
                : session.work.kind() == TaskRunner.TaskKind.GATHER_WOOD && entity.getStack().isIn(ItemTags.LOGS))
            && session.contains(entity.getBlockPos()) && recover.test(entity);
    }

    private boolean safe(Session session, BlockPos p) {
        return session.contains(p) && allowed.test(p)
            && sight.witnessedSince(p.down(), owner.visitStart) && sight.witnessedSince(p, owner.visitStart)
            && sight.witnessedSince(p.up(), owner.visitStart)
            && FastSites.dry(sight.remembered(p.down()), sight.remembered(p), sight.remembered(p.up()))
            && LavaSearch.safeColumn(sight, p) && !Pathfinder.besideCliff(sight, p)
            && !Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ());
    }

    private Pathfinder.Plan path(Session session, BlockPos to, double radius) {
        var near = Pathfinder.Goal.near(to, radius);
        var goal = new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                return near.isSatisfied(x,y,z) && session.accepts(new BlockPos(x,y,z));
            }
            public boolean allowsStep(Pathfinder.Step step) {
                if (!step.toBreak().isEmpty() || !step.toPlace().isEmpty() || !safe(session,step.to())) return false;
                if (step.kind() == Pathfinder.MoveKind.WALK) return true;
                if (session.lastView == null || Math.abs(step.to().getY() - step.from().getY()) != 1
                        || step.kind() != Pathfinder.MoveKind.STEP_UP && step.kind() != Pathfinder.MoveKind.DROP)
                    return false;
                var low = step.from().getY() < step.to().getY() ? step.from() : step.to();
                var high = low == step.from() ? step.to() : step.from();
                return sight.witnessedSince(low.up(2), owner.visitStart) && Pathfinder.dry(sight.remembered(low.up(2)))
                    && !RouteExecutor.isPhysicallyUnjumpableSurface(
                        Pathfinder.surface(low.down(), sight.remembered(low.down())),
                        Pathfinder.surface(high.down(), sight.remembered(high.down())));
            }
            public boolean acceptsPartial(int x, int y, int z) { return false; }
            public double heuristic(int x, int y, int z) { return near.heuristic(x,y,z); }
        };
        var route = paths.search(sight, null, feet, goal, new Pathfinder.Options(false,false,false,false,false,true,1,0));
        return route.complete() && !route.isEmpty() ? route : null;
    }

    // Look for a reachable working face, not the closest block through
    // a wall. Stay on known ground and hand the original skill its exact
    // order back only after reobserving the material from the new stance.
    private boolean matches(Session goal, BlockPos p) {
        if (!goal.contains(p) || !allowed.test(p) || !sight.witnessedSince(p, owner.visitStart)) return false;
        var block = sight.remembered(p);
        if (block == null || !block.getFluidState().isEmpty()) return false;
        return switch (goal.work.kind()) {
            case GATHER_WOOD -> block.isIn(BlockTags.LOGS);
            case MINE_STONE -> block.isOf(Blocks.STONE) || block.isOf(Blocks.DEEPSLATE);
            case GATHER_FLINT -> block.isOf(Blocks.GRAVEL);
            case MINE_ORE -> {
                var kind = TaskRunner.gatherOreKind(goal.work.target());
                yield kind != null && TaskRunner.matchesOreBlock(block, kind);
            }
            default -> false;
        };
    }

    private Option source(Session goal) {
        if (goal.work.pos() != null || switch (goal.work.kind()) {
            case GATHER_WOOD, MINE_STONE, MINE_ORE, GATHER_FLINT -> false;
            default -> true;
        }) return null;
        var seen = new HashSet<BlockPos>();
        var search = new ArrayDeque<BlockPos>();
        search.add(feet);
        seen.add(feet);
        int routes = 0;
        while (!search.isEmpty() && seen.size() <= 192) {
            var at = search.removeFirst();
            for (var side : Direction.Type.HORIZONTAL) {
                var next = at.offset(side);
                if (seen.add(next) && safe(goal, next)) search.addLast(next);
                if (at.equals(feet) || !goal.accepts(at) || next.getSquaredDistance(feet) <= 4) continue;
                var face = matches(goal, next) ? next : matches(goal, next.up()) ? next.up() : null;
                if (face == null) continue;
                if (++routes > 3) return null;
                var route = path(goal, at, 0);
                if (route == null) continue;
                var approach = new Option(Method.APPROACH_SOURCE, at, route, null, -1, face);
                if (goal.canUse(approach)) return approach;
            }
        }
        return null;
    }

    @Override public Option choose(Session goal) {
        if (!safe(goal, feet)) {
            goal.reason = "start lacks safe witnessed support";
            return null;
        }
        for (var drop : sight.visibleDrops()) {
            if (!eligible(goal, drop) || !goal.accepts(drop.getBlockPos())) continue;
            var way = path(goal, drop.getBlockPos(), 0);
            if (way != null) return new Option(Method.RECOVER_DROP, way.bestNode(), way, null, drop.getId());
        }
        if (goal.work.kind() == TaskRunner.TaskKind.NAVIGATE && goal.work.pos() != null
                && goal.contains(goal.work.pos())) {
            var way = path(goal, goal.work.pos(), Math.max(1.5, goal.work.count()));
            if (way != null) {
                var approach = new Option(Method.REACH, way.bestNode(), way, null, -1);
                if (goal.canUse(approach)) return approach;
            }
        }
        if (goal.lastView != null && goal.accepts(goal.lastView) && goal.lastView.getSquaredDistance(feet) > 4) {
            var way = path(goal, goal.lastView, 0);
            if (way != null) {
                var back = new Option(Method.RETURN_TO_VIEW, way.bestNode(), way, null, -1);
                if (goal.canUse(back)) return back;
            }
        }
        var site = source(goal);
        if (site != null) return site;
        // Go around a real obstruction to answer a specific unknown.
        // Revisiting the same view cannot count as a different method.
        var view = owner.views.find(sight, paths, feet, look, goal.grant.radius(), owner.visitStart,
            p -> goal.contains(p) && allowed.test(p));
        if (!view.ready()) {
            goal.reason = view.reason().name();
            return null;
        }
        return new Option(Method.INSPECT, view.plan().bestNode(), view.plan(), view, -1);
    }

    @Override public boolean valid(Session goal, Option option) {
        if (option.source() != null && !matches(goal, option.source())) return false;
        if (option.view() != null)
            return owner.views.valid(option.view(), sight, owner.visitStart, p -> goal.contains(p) && allowed.test(p));
        if (option.entity() >= 0 && sight.visibleDrops().stream().noneMatch(drop ->
                drop.getId() == option.entity() && option.at().equals(drop.getBlockPos()) && eligible(goal, drop)))
            return false;
        for (var step : option.path().steps())
            if (paths.blocked(step) || !safe(goal, step.to())) return false;
        return true;
    }
}
