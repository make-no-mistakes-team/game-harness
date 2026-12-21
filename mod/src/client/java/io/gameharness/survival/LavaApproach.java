package io.gameharness.survival;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.block.FallingBlock;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.BlockPos;

/** Budget an entire inspection, including getting back over the opened treads.
 *  An assumed tunnel can only be used one live-checked step at a time. */
final class LavaApproach {
    static final int MAX_CUTS = 16;
    private static final int RETURN_PER_STEP = 8;
    private final BlockPos stand;
    private final int started;
    private final List<BlockPos> retreat = new ArrayList<>();
    private final Set<BlockPos> cuts = new HashSet<>();
    private final Set<BlockPos> walked;
    private Pathfinder.Plan route;
    private BlockPos feet;
    private int progress, plans;
    private String refusal;

    private boolean refuse(String reason) {
        refusal = reason;
        return false;
    }

    String refusal() { return refusal == null ? "approach blocked" : refusal; }

    LavaApproach(BlockPos origin, BlockPos stand, int tick, Set<BlockPos> walked) {
        this.walked = walked;
        this.stand = stand;
        this.started = tick;
        feet = origin;
        retreat.add(origin);
    }

    BlockPos origin() { return retreat.getFirst(); }

    boolean withinBudget(int tick) {
        return tick - started + RETURN_PER_STEP * (retreat.size() - 1) < LavaSearch.BUDGET;
    }

    void observe(BlockPos current) {
        feet = current;
        if (route == null || current.equals(retreat.getLast())) return;
        // Don't count jumping through an air cell as having walked a tread.
        for (int i = progress; i < route.steps().size(); i++) {
            if (!current.equals(route.steps().get(i).to())) continue;
            while (progress <= i) retreat.add(route.steps().get(progress++).to());
            return;
        }
    }

    boolean retreatSafe(Perception sight) {
        BlockPos previous = retreat.getFirst();
        for (var pos : retreat) {
            // A newly sighted lower pool can border the original support.
            // It cannot flow up onto it. Keep every destination dry and
            // clear of the edge, including later visits to the same point.
            boolean leaving = pos.equals(origin()) && LavaSearch.canLeaveRim(sight, pos);
            if (!leaving && (!LavaSearch.safeColumn(sight, pos) || route != null && !LavaSurvey.tread(sight, pos))) return false;
            if (previous.getY() != pos.getY()) {
                var low = previous.getY() < pos.getY() ? previous : pos;
                if (!Pathfinder.dry(sight.getObserved(low.up(2)))) return false;
            }
            if (previous.getX() != pos.getX() && previous.getZ() != pos.getZ()) {
                if (!LavaSurvey.tread(sight, new BlockPos(previous.getX(), pos.getY(), pos.getZ()))
                        || !LavaSurvey.tread(sight, new BlockPos(pos.getX(), pos.getY(), previous.getZ()))) return false;
            }
            previous = pos;
        }
        return true;
    }

    boolean admit(Perception sight, Pathfinder.Plan plan, int tick, int uses) {
        refusal = null;
        if (plan == null || !plan.complete() || !stand.equals(plan.bestNode())) return refuse("incomplete route");
        if (!retreatSafe(sight) || !LavaSurvey.tread(sight, retreat.getFirst()) || !LavaSearch.safeRoute(sight, plan))
            return refuse("unsafe approach or retreat");
        if (feet.equals(origin()) && !LavaSearch.safeColumn(sight, feet)) {
            if (plan.isEmpty()) return refuse("need a step away from the rim");
            var first = plan.steps().getFirst();
            if (first.kind() != Pathfinder.MoveKind.WALK || !feet.equals(first.from()) || !first.toBreak().isEmpty()
                    || !first.toPlace().isEmpty() || !LavaSurvey.tread(sight, first.to()))
                return refuse("need a dry step away from the rim");
        }
        if (plan != route) {
            if (++plans > 3) return refuse("repeated route failure");
            // A defensive sidestep can still rejoin the prior tread. Do not
            // assume a displaced player has an exit through a wall or a drop.
            if (!feet.equals(retreat.getLast())) {
                int earlier = retreat.indexOf(feet);
                if (earlier >= 0) retreat.subList(earlier + 1, retreat.size()).clear();
                else if (retreat.getLast().getSquaredDistance(feet) == 1
                        && feet.getY() == retreat.getLast().getY() && LavaSurvey.tread(sight, feet)
                        && LavaSearch.safeColumn(sight, feet)) retreat.add(feet);
                else return refuse("lost the return path");
            }
            progress = 0;
            route = plan;
        }

        int steps = plan.steps().size() - progress;
        double cost = tick - started + LavaSearch.LOOK_TICKS + (retreat.size() - 1 + steps) * RETURN_PER_STEP;
        int remaining = 0;
        var last = retreat.getLast();
        for (int i = progress; i < plan.steps().size(); i++) {
            var step = plan.steps().get(i);
            // Reversible walk or one-block stair only. No jump, shaft, swim or bridge.
            if (!last.equals(step.from()) || Math.abs(step.to().getY() - last.getY()) > 1
                    || !step.toPlace().isEmpty() || switch (step.kind()) {
                        case WALK, DIAGONAL, DROP, STEP_UP, DIG_WALK, STAIR_DOWN -> false;
                        default -> true;
                    }) return refuse("no reversible approach");
            last = step.to();
            int pending = 0;
            for (var cut : step.toBreak()) {
                var above = sight.getObserved(cut.up());
                if (above != null && above.getBlock() instanceof FallingBlock) return refuse("unstable ceiling");
                cuts.add(cut);
                var state = sight.getObserved(cut);
                if (Pathfinder.dry(state)) continue;
                if (walked.contains(cut.up())) return refuse("would remove a walked tread");
                if (state != null && HeldMining.needsHarvest(state)) return refuse("valuable block in probe route");
                if (state == null || state.isToolRequired() || state.isIn(BlockTags.PICKAXE_MINEABLE)) remaining++;
                pending++;
            }
            // Discovery can turn a predicted cut into air. Charge the unfinished
            // fraction of this step plus movement, not the same swing twice.
            if (step.toBreak().isEmpty()) cost += step.cost();
            else cost += 7 + Math.max(22, (step.cost() - 7) / step.toBreak().size()) * pending;
        }
        if (!stand.equals(last)) return refuse("incomplete route");
        if (cost > LavaSearch.BUDGET) return refuse("insufficient time for the round trip");
        if (cuts.size() > MAX_CUTS) return refuse("probe requires too much excavation");
        if (remaining > 0 && remaining + 3 > uses) return refuse("insufficient pick durability");
        // A replan must not destroy the only step back, even if the planner sees
        // the support as rock and the shortcut looks cheaper than walking around.
        for (var pos : retreat) if (cuts.contains(pos.down())) return refuse("would remove a return step");
        for (var step : plan.steps()) if (cuts.contains(step.to().down())) return refuse("would remove a planned step");
        return true;
    }
}
