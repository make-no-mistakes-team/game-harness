package io.gameharness.survival;

import static io.gameharness.survival.FloodResponse.Cell.*;

import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A short stroke toward witnessed air. Measure displacement, not crossings of an integer Y. */
final class BreathEscape {
    private Vec3d anchor;
    private int progressTick;
    private BlockPos from, stroke, failed;
    private int failedDy;
    private BlockPos cut, stalledCut;
    private int cutProgressTick;
    private float bestDamage;

    void reset() {
        anchor = null;
        cut = stalledCut = null;
        from = stroke = failed = null;
    }

    BlockPos step(Vec3d pos, int tick, FloodResponse flood, Function<BlockPos, FloodResponse.Cell> sight) {
        BlockPos feet = BlockPos.ofFloored(pos);
        if (anchor == null || pos.squaredDistanceTo(anchor) >= 0.64) {
            anchor = pos;
            progressTick = tick;
        } else if (stroke != null && tick - progressTick >= 14) {
            // A current can defeat a dive as well as a rise. Keep the failed stroke out of
            // the next search even when the swimmer bobs between two feet cells.
            failed = BlockPos.ofFloored(anchor).add(stroke.subtract(from));
            failedDy = stroke.getY() - from.getY();
            stroke = null;
            progressTick = tick;
        }
        boolean breached = flood.near(feet);
        if (stroke != null && midStroke(feet, pos.y) && passable(stroke, flood, breached, sight)) return stroke;
        from = feet;
        stroke = null;
        if (breached && failed == null) stroke = flood.closeExit(feet, sight);
        boolean canRise = !breached && !blocked(feet.up());
        if (canRise) {
            for (int dy = 2; dy <= 4; dy++) {
                var cell = sight.apply(feet.up(dy));
                if (cell == AIR) {
                    stroke = feet.up();
                    break;
                }
                if (cell != WATER) break;
            }
        }
        // A descent under a lip can be the only return. Don't discard it just because
        // the search started a few seconds ago or the air meter has turned critical.
        if (stroke == null) stroke = SurvivalReflexes.findDrownEscapeStep(feet, 12,
            p -> passable(p, flood, breached, sight), p -> sight.apply(p.up()) == AIR);
        if (stroke != null) return stroke;
        if (canRise && sight.apply(feet.up(2)) == WATER) return stroke = feet.up();

        // No known pocket. Try another witnessed open column before cutting the ceiling.
        stroke = SurvivalReflexes.findDrownEscapeStep(feet, 3,
            p -> p.getY() == feet.getY() && passable(p, flood, breached, sight),
            p -> sight.apply(p.up(2)) == WATER && !flood.protects(p.up(2)), 3);
        return stroke;
    }

    private boolean midStroke(BlockPos feet, double y) {
        if (feet.equals(from)) return true;
        // A toe crossing into the next lower cell doesn't clear the head under a lip yet.
        if (stroke.getY() < from.getY()) return feet.equals(stroke) && y - feet.getY() > 0.2;
        // Briefly dipping below the tread while moving sideways should not cancel the turn.
        return stroke.getY() == from.getY() && from.equals(feet.up()) && from.getY() - y < 0.2;
    }

    private boolean blocked(BlockPos p) {
        if (failed == null || p.getX() != failed.getX() || p.getZ() != failed.getZ()
                || Math.abs(p.getY() - failed.getY()) > 1) return false;
        // Don't retry a blocked vertical stroke from the other half of the same bob,
        // but keep the opposite direction open.
        return failedDy == 0 || (p.getY() - from.getY()) * failedDy > 0;
    }

    BlockPos cut() { return cut; }

    BlockPos continuingCut(int tick, float damage, Predicate<BlockPos> safe) {
        if (cut == null) return null;
        if (!safe.test(cut)) {
            cut = null;
        } else if (damage > bestDamage) {
            cutProgressTick = tick;
            bestDamage = damage;
        } else if (tick - cutProgressTick >= 24) {
            stalledCut = cut;
            cut = null;
        }
        return cut;
    }

    BlockPos startCut(BlockPos feet, int tick, FloodResponse flood, Function<BlockPos, FloodResponse.Cell> sight,
                      Predicate<BlockPos> safe) {
        cutProgressTick = tick;
        bestDamage = 0;
        for (int dy = 2; dy <= 4; dy++) {
            BlockPos roof = feet.up(dy);
            if (flood.protects(roof)) break;
            var cell = sight.apply(roof);
            if (cell == WATER) continue;
            if (cell == WALL && !roof.equals(stalledCut) && safe.test(roof)) return cut = roof;
            break; // No blind cut through a second obstruction or an unseen gap.
        }
        for (Direction direction : Direction.Type.HORIZONTAL) {
            BlockPos side = feet.offset(direction);
            if (flood.protects(side) || flood.protects(side.up())) continue;
            BlockPos target = side.up();
            if (sight.apply(target) != WALL) {
                // Open a lower tread only under a clear head and above a known floor.
                if (sight.apply(target) != AIR || sight.apply(side.down()) != WALL || sight.apply(side) != WALL) continue;
                target = side;
            }
            if (!target.equals(stalledCut) && safe.test(target)) return cut = target;
        }
        return null;
    }

    private boolean passable(BlockPos p, FloodResponse flood, boolean breached,
                             Function<BlockPos, FloodResponse.Cell> sight) {
        if (blocked(p) || breached && (flood.protects(p) || flood.protects(p.up()))) return false;
        var head = sight.apply(p.up());
        if (head != WATER && head != AIR) return false;
        var foot = sight.apply(p);
        return foot == WATER || foot == AIR && head == AIR && sight.apply(p.down()) == WALL;
    }
}
