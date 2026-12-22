package io.gameharness.survival;

import io.gameharness.survival.StandingWork.*;
import java.util.function.Predicate;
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
                return step.kind() == Pathfinder.MoveKind.WALK && step.toBreak().isEmpty()
                    && step.toPlace().isEmpty() && safe(session, step.to());
            }
            public boolean acceptsPartial(int x, int y, int z) { return false; }
            public double heuristic(int x, int y, int z) { return near.heuristic(x,y,z); }
        };
        var route = paths.search(sight, null, feet, goal, new Pathfinder.Options(false,false,false,false,false,true,1,0));
        return route.complete() && !route.isEmpty() ? route : null;
    }

    @Override public Option choose(Session goal) {
        if (!safe(goal, feet)) return null;
        for (var drop : sight.visibleDrops()) {
            if (!eligible(goal, drop) || !goal.accepts(drop.getBlockPos())) continue;
            var way = path(goal, drop.getBlockPos(), 0);
            if (way != null) return new Option(Method.RECOVER_DROP, way.bestNode(), way, null, drop.getId());
        }
        if (goal.work.kind() == TaskRunner.TaskKind.NAVIGATE && goal.work.pos() != null
                && goal.contains(goal.work.pos())) {
            var way = path(goal, goal.work.pos(), Math.max(1.5, goal.work.count()));
            if (way != null) return new Option(Method.REACH, way.bestNode(), way, null, -1);
        }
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
