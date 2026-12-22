package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** A throwing position is a hypothesis until the player gets there and checks the view. */
final class EyeLaunch {
    private final Set<BlockPos> tried = new HashSet<>();
    private BlockPos stance;
    private MealSight.Aim aim;
    private int started = -1, walkingSince, aimingSince, steps;

    BlockPos stance() { return stance; }
    MealSight.Aim aim() { return aim; }
    void resetAim() { aim = null; }
    boolean exhausted(int tick) { return started >= 0 && tick - started >= 280; }

    void reject() {
        if (stance != null) tried.add(stance);
        stance = null;
        aim = null;
    }

    boolean walking(BlockPos feet, boolean landed, int tick) {
        if (stance == null) return false;
        if (!landed || !feet.equals(stance) && tick - walkingSince < 65 && !exhausted(tick)) return true;
        reject();
        return false;
    }

    // Test only lines from the actual eye. A high pitch alone can clear the
    // crosshair under leaves while the departing Eye disappears into them.
    static MealSight.Aim opening(float yaw, boolean sky, boolean directed, MealSight.Probe clear) {
        if (!sky) return null;
        for (int offset : new int[]{0, 24, -24, 50, -50, 85, -85, 140, -140, 180}) {
            if (directed && Math.abs(offset) > 50) break;
            float y = yaw + offset;
            if (clear.clear(y, -28) && clear.clear(y, -18)) return new MealSight.Aim(y, -28);
        }
        return null;
    }

    boolean prepare(BlockPos feet, float yaw, boolean sky, boolean directed, int tick,
                    MealSight.Probe clear, Function<BlockPos, BlockState> observed) {
        if (started < 0) started = tick;
        if (exhausted(tick)) return false;
        if (aim == null) {
            aim = opening(yaw, sky, directed, clear);
            aimingSince = tick;
        }
        if (aim != null && sky && tick - aimingSince < 30 && clear.clear(aim.yaw(), aim.pitch())) return true;
        aim = null;
        tried.add(feet);
        if (++steps > 6) return false;
        stance = vantage(feet, Math.toRadians(yaw + 90), tried, observed);
        walkingSince = tick;
        return stance != null;
    }

    // Walk only connected observed dry ground. Unknown overhead can merit a
    // closer look, but is never evidence that a throw is clear.
    static BlockPos vantage(BlockPos from, double heading, Set<BlockPos> tried,
                            Function<BlockPos, BlockState> observed) {
        ShoreExit.Probe probe = p -> TaskRunner.terrainCell(observed.apply(p));
        var seen = new HashSet<BlockPos>();
        var pending = new ArrayDeque<BlockPos>();
        pending.add(from);
        seen.add(from);
        BlockPos best = null;
        double high = Double.NEGATIVE_INFINITY;
        while (!pending.isEmpty()) {
            var p = pending.removeFirst();
            for (var dir : Direction.Type.HORIZONTAL) {
                var next = ShoreExit.tread(p, dir, probe);
                if (next == null || !seen.add(next) || next.getSquaredDistance(from) > 49) continue;
                pending.addLast(next);
                if (tried.contains(next)) continue;
                int dx = next.getX() - from.getX(), dz = next.getZ() - from.getZ();
                double distance = Math.hypot(dx, dz);
                if (distance < 1) continue;
                double score = (dx * Math.cos(heading) + dz * Math.sin(heading)) / distance * 3
                    + (next.getY() - from.getY()) * .8 - Math.abs(distance - 4);
                for (int h = 2; h <= 7; h++) {
                    var above = observed.apply(next.up(h));
                    if (above == null) continue;
                    if (!Perception.isPassable(above) || !above.getFluidState().isEmpty()) {
                        score -= 12 - h;
                        break;
                    }
                    score += 1;
                }
                for (BlockPos failed : tried) if (next.getSquaredDistance(failed) <= 4) score -= 4;
                if (score > high) {
                    high = score;
                    best = next;
                }
            }
        }
        return best;
    }
}
