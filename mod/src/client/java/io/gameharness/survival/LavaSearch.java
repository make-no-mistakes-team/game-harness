package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** A subtitle is a bearing from the listener, never a fluid coordinate or proof of a floor. */
final class LavaSearch {
    record Sound(Perception.AudioCue cue, BlockPos heardAt) {
        Sound nearby(BlockPos feet, int tick) {
            return tick - cue.tick() <= 360 && Math.abs(heardAt.getY() - feet.getY()) <= 5
                && heardAt.getSquaredDistance(feet) <= 10 * 10 ? this : null;
        }
    }

    record Lead(BlockPos stand, BlockPos focus, boolean audio) {}

    private final List<BlockPos> tried = new ArrayList<>();
    private BlockPos origin;
    private Lead active;
    private int started, looked, lastSound = -1;
    private boolean visual, exhausted;

    Lead active() { return active; }

    private boolean samePocket(BlockPos pos) {
        return origin != null && Math.abs(origin.getY() - pos.getY()) < 6
            && origin.getSquaredDistance(pos) <= 16 * 16;
    }

    boolean available(Perception sight, BlockPos feet, int tick) {
        BlockPos lava = sight.nearestObserved(sight.observedLava(), feet, 32, null);
        if (lava != null) return !visual || !samePocket(lava) || !exhausted;
        Sound heard = sight.recentLavaSound(feet, tick);
        return active != null && active.audio() && tick - started < 560 && samePocket(feet)
            || heard != null && (!samePocket(heard.heardAt()) || !exhausted && heard.cue().tick() > lastSound);
    }

    Lead next(Perception sight, BlockPos feet, Sound heard, int tick, boolean underground) {
        BlockPos lava = sight.nearestObserved(sight.observedLava(), feet, 32, null);
        if (active != null) {
            boolean valid = tick - started < 560 && active.stand().getSquaredDistance(feet) <= 40 * 40
                && safeColumn(sight, active.stand());
            if (active.audio()) {
                valid &= lava == null && samePocket(feet);
                if (heard != null && heard.cue().tick() > lastSound && !close(active.stand(), feet)) {
                    double bearing = heard.cue().bearingRad();
                    valid &= (active.stand().getX() - feet.getX()) * Math.cos(bearing)
                        + (active.stand().getZ() - feet.getZ()) * Math.sin(bearing) >= 0;
                }
            } else valid &= sight.observedLava().contains(active.focus());
            if (valid) return active;
            retire();
        }
        if (lava == null && (heard == null || heard.cue().tick() <= lastSound)) return null;
        BlockPos anchor = lava == null ? heard.heardAt() : lava;
        if (!samePocket(anchor) || lava != null && !visual) {
            visual = lava != null;
            origin = anchor;
            tried.clear();
            exhausted = false;
        }
        if (exhausted) return null;
        started = tick;
        looked = 0;
        if (lava == null) {
            lastSound = heard.cue().tick();
            active = bySound(sight, feet, heard);
        } else {
            active = lookout(sight, feet, lava, underground);
        }
        if (active == null) exhausted = true;
        return active;
    }

    private static boolean close(BlockPos a, BlockPos b) { return a.getSquaredDistance(b) <= 2; }

    boolean arrived(BlockPos feet) {
        if (!close(active.stand(), feet)) return false;
        if (++looked >= 14) retire();
        return true;
    }

    void retire() {
        if (active == null) return;
        tried.add(active.stand());
        exhausted = tried.size() >= 4;
        active = null;
    }

    private boolean tried(BlockPos pos) {
        for (BlockPos prior : tried) if (prior.getSquaredDistance(pos) < 9) return true;
        return false;
    }

    private Lead bySound(Perception sight, BlockPos feet, Sound heard) {
        double bearing = heard.cue().bearingRad();
        // Stop short and listen again. Never extend the same cue from each new position.
        int distance = "close".equals(heard.cue().proximity()) ? 6 : 9;
        for (int i = 0; i < 3; i++) {
            double angle = bearing + (i == 0 ? 0 : i == 1 ? Math.PI / 4 : -Math.PI / 4);
            BlockPos stand = heard.heardAt().add((int) Math.round(distance * Math.cos(angle)),
                feet.getY() - heard.heardAt().getY(), (int) Math.round(distance * Math.sin(angle)));
            if (tried(stand) || close(stand, feet) || !safeColumn(sight, stand)
                    || (stand.getX() - feet.getX()) * Math.cos(bearing)
                        + (stand.getZ() - feet.getZ()) * Math.sin(bearing) <= 0) continue;
            return new Lead(stand, stand.add((int) Math.round(3 * Math.cos(bearing)), 1,
                (int) Math.round(3 * Math.sin(bearing))), true);
        }
        return null;
    }

    private Lead lookout(Perception sight, BlockPos feet, BlockPos nearest, boolean underground) {
        // Look up a fall, not into its bottom. Prefer an actual dry bank to cutting a flank.
        BlockPos focus = nearest;
        for (BlockPos lava : sight.observedLava()) {
            if (lava.getY() > focus.getY() && lava.getY() <= feet.getY() + 8
                    && Math.abs(lava.getX() - nearest.getX()) <= 2 && Math.abs(lava.getZ() - nearest.getZ()) <= 2)
                focus = lava;
        }
        BlockPos best = null;
        double bestCost = Double.POSITIVE_INFINITY;
        for (BlockPos lava : sight.observedLava()) {
            if (lava.getSquaredDistance(focus) > 16 * 16 || lava.getY() < focus.getY() - 1) continue;
            for (Direction side : Direction.Type.HORIZONTAL) {
                if (sight.observedLava().contains(lava.offset(side))) continue;
                for (int distance = 2; distance <= 4; distance++) {
                    BlockPos stand = lava.offset(side, distance).up();
                    if (tried(stand) || !safeColumn(sight, stand)) continue;
                    boolean bank = Perception.isSolidSupport(sight.getObserved(stand.down()))
                        && Pathfinder.dry(sight.getObserved(stand)) && Pathfinder.dry(sight.getObserved(stand.up()));
                    if (!bank && (!underground || stand.getSquaredDistance(feet) > 10 * 10)) continue;
                    double cost = (bank ? 0 : 50) + Math.sqrt(stand.getSquaredDistance(feet))
                        + Math.abs(stand.getY() - focus.getY() - 1) * 4;
                    if (cost < bestCost) {
                        bestCost = cost;
                        best = stand;
                    }
                }
            }
        }
        if (best == null && !tried(feet) && safeColumn(sight, feet)) best = feet;
        return best == null ? null : new Lead(best, focus, false);
    }

    // Applied to intermediate route steps as well as the lookout. Unknown rock remains a
    // hypothesis; live cut and footing checks in the executor still have the final say.
    static boolean safeColumn(Perception sight, BlockPos stand) {
        int x = stand.getX(), y = stand.getY(), z = stand.getZ();
        for (int dy = -1; dy <= 2; dy++) {
            BlockState cell = sight.getObserved(x, y + dy, z);
            if (dy == -1 && cell != null && !Perception.isSolidSupport(cell)) return false;
            if (cell != null && (Perception.isHazardBlock(cell) || !cell.getFluidState().isEmpty())) return false;
            if (dy < 2 && sight.isNearKnownLava(x, y + dy, z)) return false;
        }
        for (int dy = 3; dy <= 8; dy++) {
            var above = sight.getObserved(x, y + dy, z);
            if (above != null && above.getFluidState().isIn(net.minecraft.registry.tag.FluidTags.LAVA)) return false;
        }
        return true;
    }

    static boolean safeRoute(Perception sight, Pathfinder.Plan plan) {
        for (var step : plan.steps()) {
            if (!safeColumn(sight, step.to())) return false;
            for (BlockPos cut : step.toBreak()) {
                if (sight.isNearKnownFluidAboveOrSide(cut.getX(), cut.getY(), cut.getZ())) return false;
            }
        }
        return true;
    }
}
