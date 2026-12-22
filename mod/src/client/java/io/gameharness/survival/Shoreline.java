package io.gameharness.survival;

import java.util.function.Predicate;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;

/** A short dry walk to a different view of a broad water barrier. A failed
 * look persists through another order on this bearing, independently of boat
 * launch failures. Fresh evidence of a crossing always gets first refusal. */
final class Shoreline {
    private BlockPos origin;
    private int side, walks, misses, lastTick;
    private double axis, alongBank;
    private boolean boat;
    private Pathfinder.Plan walk;

    void reset() {
        origin = null;
        walk = null;
        walks = misses = 0;
    }

    boolean owns(Pathfinder.Plan plan) { return plan != null && walk == plan; }

    /** Sparse samples can justify a lateral walk, never entry. A pond beside
     * the path or a narrow stretch in front of observed land is insufficient. */
    static boolean wide(BlockPos feet, double heading, ShoreExit.Probe probe) {
        double dx = Math.cos(heading), dz = Math.sin(heading);
        int samples = 0, level = feet.getY();
        BlockPos previous = feet;
        for (int d = 1; d <= 14; d++) {
            if (d > 4 && samples == 0) return false;
            BlockPos p = feet.add((int) Math.round(dx * d), level - feet.getY(), (int) Math.round(dz * d));
            if (p.equals(previous)) continue;
            previous = p;
            if (samples == 0) {
                for (int i = 0; i < 4; i++) {
                    var cell = probe.at(p);
                    if (cell == ShoreExit.Cell.SOLID || cell == ShoreExit.Cell.WATER) break;
                    p = p.down();
                }
            }
            if (probe.at(p) == ShoreExit.Cell.WATER) {
                samples++;
                level = p.getY();
                if (d >= 9 && samples >= 4) return true;
            } else if (samples > 0 && probe.at(p) == ShoreExit.Cell.SOLID) return false;
        }
        return false;
    }

    boolean blocked() { return walks >= 3 || misses >= 2; }

    String status() {
        return boat ? "walking along the bank for a clear launch"
            : "looking for a dry way around wide water, no boat carried";
    }

    String report() {
        return "wide water ahead, no verified swim or dry way through here, "
            + (boat ? "no clear boat launch" : "no boat carried");
    }

    Pathfinder.Plan approach(Pathfinder paths, Perception sight, ClientPlayerEntity player, BlockPos feet,
            double heading, boolean carryingBoat, int tick, ShoreExit.Probe probe, Predicate<BlockPos> eligible) {
        walk = null;
        if (origin == null || tick - lastTick > 800 || origin.getSquaredDistance(feet) > 32 * 32
                || Math.cos(axis - heading) < .75 || carryingBoat && !boat
                || TerrainPassage.gain(origin, feet, axis) >= 5) {
            origin = feet;
            side = walks = misses = 0;
            alongBank = 0;
            axis = heading;
        } else if (!blocked() && misses > 0 && tick - lastTick < 24) return null;
        lastTick = tick;
        boat = carryingBoat;
        var goal = new Pathfinder.Goal() {
            private double lateral(BlockPos p) {
                return TerrainPassage.gain(origin, p, axis + Math.PI / 2);
            }

            public boolean isSatisfied(int x, int y, int z) {
                BlockPos end = new BlockPos(x, y, z);
                double gain = TerrainPassage.gain(feet, end, axis);
                if (gain < -3) return false;
                // A proven way forward can reopen a blocked shore. A new
                // order alone cannot grant another sideways pass.
                if (gain >= 4 && TerrainPassage.gain(origin, end, axis) >= 5) return eligible.test(end);
                double delta = lateral(end) - lateral(feet);
                return !blocked() && Math.abs(delta) >= 5
                    && (side == 0 || side * lateral(end) >= alongBank + 4) && eligible.test(end);
            }

            public double heuristic(int x, int y, int z) {
                BlockPos p = new BlockPos(x, y, z);
                double gain = TerrainPassage.gain(feet, p, axis);
                double across = lateral(p) - lateral(feet);
                return 4.2 * Math.max(0, 5 - gain - .7 * (side == 0 ? Math.abs(across) : side * across));
            }

            public boolean allowsStep(Pathfinder.Step step) {
                BlockPos p = step.to();
                return step.toBreak().isEmpty() && step.toPlace().isEmpty()
                    && (step.kind() == Pathfinder.MoveKind.WALK || step.kind() == Pathfinder.MoveKind.STEP_UP
                        || step.kind() == Pathfinder.MoveKind.DROP && p.getY() == step.from().getY() - 1)
                    && feet.getSquaredDistance(p) <= 100 && ShoreExit.dry(p, probe);
            }
        };
        var plan = paths.search(sight, player, feet, goal, TerrainPassage.WALK);
        if (!plan.complete() || plan.isEmpty() || plan.steps().size() > 12) {
            misses++;
            return null;
        }
        // Keep to one side across changes in height and short interruptions.
        double across = TerrainPassage.gain(origin, plan.bestNode(), axis + Math.PI / 2);
        if (side == 0) side = (int) Math.signum(across);
        alongBank = Math.max(alongBank, side * across);
        walks++;
        walk = plan;
        return plan;
    }
}
