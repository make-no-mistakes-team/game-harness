package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.Map;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Report the elevations we have seen around a brick sighting. A column
 * disappearing into lava and a clear upper surface are different leads. */
final class MasonryView {
    private static final String CLUE = "nether_fortress_clue";
    private BlockPos blaze;
    private int seenAt;
    private BlockPos viewedFrom, anchor;
    private int started, held;
    private Vec3d aim;

    void reset() {
        blaze = viewedFrom = anchor = null;
        aim = null;
    }

    boolean inspecting() { return aim != null; }

    void blaze(BlockPos pos, int tick) {
        blaze = pos.toImmutable();
        seenAt = tick;
    }

    private static double horizontal(BlockPos a, BlockPos b) {
        double x = a.getX() - b.getX(), z = a.getZ() - b.getZ();
        return x * x + z * z;
    }

    private static boolean closer(BlockPos a, BlockPos b, BlockPos origin) {
        if (b == null) return true;
        double da = origin.getSquaredDistance(a), db = origin.getSquaredDistance(b);
        return da < db || da == db && a.compareTo(b) < 0;
    }

    private static boolean brick(BlockState state) {
        return state != null && (state.isOf(Blocks.NETHER_BRICKS)
            || state.isOf(Blocks.NETHER_BRICK_FENCE) || state.isOf(Blocks.NETHER_BRICK_STAIRS));
    }

    record Profile(BlockPos near, BlockPos lowest, BlockPos highest, BlockPos top, int faces) {}

    static Profile sample(BlockPos feet, Map<BlockPos, String> landmarks, Function<BlockPos, BlockState> seen) {
        BlockPos near = null;
        for (var entry : landmarks.entrySet()) {
            var p = entry.getKey();
            if (CLUE.equals(entry.getValue()) && closer(p, near, feet) && brick(seen.apply(p))) near = p;
        }
        if (near == null) return null;
        BlockPos lowest = near, highest = near, top = null;
        int count = 0;
        for (var entry : landmarks.entrySet()) {
            var p = entry.getKey();
            if (!CLUE.equals(entry.getValue()) || horizontal(p, near) > 48 * 48) continue;
            var state = seen.apply(p);
            if (!brick(state)) continue;
            count++;
            if (p.getY() < lowest.getY() || p.getY() == lowest.getY() && closer(p, lowest, feet)) lowest = p;
            if (p.getY() > highest.getY() || p.getY() == highest.getY() && closer(p, highest, feet)) highest = p;
            if (state.isOf(Blocks.NETHER_BRICKS) && Pathfinder.dry(seen.apply(p.up()))
                    && Pathfinder.dry(seen.apply(p.up(2))) && closer(p, top, feet)) top = p;
        }
        return new Profile(near, lowest, highest, top, count);
    }

    private static JsonObject point(BlockPos p, int age) {
        var out = new JsonObject();
        out.addProperty("x", p.getX());
        out.addProperty("y", p.getY());
        out.addProperty("z", p.getZ());
        out.addProperty("ageTicks", age);
        return out;
    }

    JsonObject describe(Profile view, int tick, java.util.function.ToIntFunction<BlockPos> age) {
        var out = new JsonObject();
        if (view == null) return out;
        out.addProperty("blocksSeen", view.faces());
        out.add("lowest", point(view.lowest(), age.applyAsInt(view.lowest())));
        out.add("highest", point(view.highest(), age.applyAsInt(view.highest())));
        if (view.top() != null) out.add("clearAbove", point(view.top(), age.applyAsInt(view.top())));
        if (blaze != null && tick >= seenAt && tick - seenAt <= 3600 && horizontal(blaze, view.near()) <= 48 * 48)
            out.add("lastBlaze", point(blaze, tick - seenAt));
        return out;
    }

    /** Briefly follow the wall upward from a witnessed point. The point
     * looked at is never a sighting. Only the ordinary view rays add facts. */
    Vec3d inspect(Profile view, BlockPos feet, float yaw, float pitch, int tick, boolean free) {
        if (!free || view == null) {
            aim = null;
            return null;
        }
        if (aim != null) {
            if (tick - started >= 24 || horizontal(viewedFrom, feet) > 4) {
                aim = null;
                return null;
            }
            Vec3d desired = aim.subtract(Vec3d.ofBottomCenter(feet).add(0, 1.62, 0)).normalize();
            if (Vec3d.fromPolar(pitch, yaw).dotProduct(desired) > .986) held++;
            if (held >= 4) aim = null;
            return aim;
        }
        var near = view.near();
        double distance = Math.sqrt(horizontal(near, feet));
        if (distance < 1.5 || distance > 92 || view.top() != null && view.top().getY() >= view.highest().getY() - 3)
            return null;
        if (viewedFrom != null && (tick - started < 100
                || horizontal(near, anchor) <= 48 * 48 && (horizontal(viewedFrom, feet) < 18 * 18
                    || distance > 18 && distance > Math.sqrt(horizontal(anchor, viewedFrom)) * .65))) return null;
        // Aiming above a supporting face explores the unknown span. It
        // does not assign a height to an unseen bridge or room.
        double rise = Math.clamp(distance * .48, 10, 30);
        double height = Math.max(feet.getY() + rise, view.highest().getY() + 2.0);
        aim = new Vec3d(near.getX() + .5, height, near.getZ() + .5);
        viewedFrom = feet.toImmutable();
        anchor = near;
        started = tick;
        held = 0;
        return aim;
    }
}
