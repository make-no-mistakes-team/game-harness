package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.function.Function;
import java.util.function.BiPredicate;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.EndPortalFrameBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A single facing constrains the center to three possibilities. Predicted
 * positions only guide sight and avoidance, never authorize spending. */
record EndRing(BlockPos center, List<Socket> sockets) {
    record Socket(BlockPos pos, Direction facing) {
        boolean matches(BlockState state) {
            return frame(state) && state.get(EndPortalFrameBlock.FACING) == facing;
        }
    }

    static boolean frame(BlockState state) {
        return state != null && state.isOf(Blocks.END_PORTAL_FRAME);
    }

    static EndRing around(BlockPos center) {
        var sockets = new ArrayList<Socket>(12);
        for (var face : Direction.Type.HORIZONTAL) {
            var middle = center.offset(face.getOpposite(), 2);
            for (int i = -1; i <= 1; i++)
                sockets.add(new Socket(middle.offset(face.rotateYClockwise(), i), face));
        }
        return new EndRing(center, List.copyOf(sockets));
    }

    static List<EndRing> possible(BlockPos anchor, Function<BlockPos, BlockState> read) {
        var state = read.apply(anchor);
        if (!frame(state)) return List.of();
        var facing = state.get(EndPortalFrameBlock.FACING);
        var possible = new ArrayList<EndRing>();
        for (int i = -1; i <= 1; i++) {
            var ring = around(anchor.offset(facing, 2).offset(facing.rotateYClockwise(), i));
            if (ring.sockets.stream().allMatch(s -> read.apply(s.pos) == null || s.matches(read.apply(s.pos))))
                possible.add(ring);
        }
        return possible;
    }

    boolean outside(BlockPos pos) {
        return Math.abs(center.getX() - pos.getX()) >= 2 || Math.abs(center.getZ() - pos.getZ()) >= 2;
    }

    boolean clearOfField(Vec3d pos) {
        return Math.abs(center.getX() + .5 - pos.x) >= 1.83 || Math.abs(center.getZ() + .5 - pos.z) >= 1.83;
    }

    record Sight(Function<BlockPos, BlockState> read, BiPredicate<BlockPos, Integer> witnessedSince) {
        static Sight of(Perception perception) {
            return new Sight(perception::remembered, perception::witnessedSince);
        }
    }

    BlockPos field(Sight sight, int since) {
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
            var pos = center.add(x, 0, z);
            var state = sight.read.apply(pos);
            if (state != null && state.isOf(Blocks.END_PORTAL) && sight.witnessedSince.test(pos, since)) return pos;
        }
        return null;
    }

    static boolean support(BlockState floor) {
        return RoomTrail.floor(floor) || frame(floor);
    }

    private static boolean clear(BlockState state) {
        return Pathfinder.dry(state) && !state.isOf(Blocks.END_PORTAL) && !state.isOf(Blocks.NETHER_PORTAL)
            && !RoomTrail.door(state);
    }

    static BlockPos stride(BlockPos from, Direction dir, Function<BlockPos, BlockState> read) {
        var to = from.offset(dir);
        var foot = read.apply(to);
        if (!clear(read.apply(to.up()))) return null;
        if (support(foot) && clear(read.apply(to.up(2))) && clear(read.apply(from.up(2)))) return to.up();
        if (!clear(foot)) return null;
        var below = read.apply(to.down());
        if (support(below)) return to;
        return clear(below) && support(read.apply(to.down(2))) ? to.down() : null;
    }

    private record Node(BlockPos at, BlockPos first, int steps) {}

    /** Prefer a nearby angle with the most remaining sockets in likely reach.
     * Always verify a new ray from the actual stance before use. */
    static BlockPos next(BlockPos from, List<EndRing> rings, List<BlockPos> targets,
                         Function<BlockPos, BlockState> read, Predicate<BlockPos> tried, Predicate<BlockPos> rejected) {
        var seen = new HashSet<BlockPos>();
        seen.add(from);
        var queue = new ArrayDeque<Node>();
        queue.add(new Node(from, null, 0));
        BlockPos best = null;
        double lowest = Double.POSITIVE_INFINITY;
        while (!queue.isEmpty() && seen.size() < 320) {
            var current = queue.removeFirst();
            if (current.steps >= 14) continue;
            for (var d : Direction.Type.HORIZONTAL) {
                var at = stride(current.at, d, read);
                if (at == null || rejected.test(at) || !seen.add(at) || rings.stream().anyMatch(r -> !r.outside(at))) continue;
                var first = current.first == null ? at : current.first;
                queue.addLast(new Node(at, first, current.steps + 1));
                if (tried.test(at)) continue;
                var eye = Vec3d.ofBottomCenter(at).add(0, 1.6, 0);
                double nearest = Double.POSITIVE_INFINITY;
                int count = 0;
                for (var p : targets) {
                    double distance = eye.distanceTo(Vec3d.ofCenter(p));
                    nearest = Math.min(nearest, distance);
                    if (distance <= Motor.REACH) count++;
                }
                int lower = Math.max(0, rings.getFirst().center.getY() + 1 - at.getY());
                double score = nearest + .5 * current.steps + 2.5 * lower - Math.min(count, 5)
                    + (frame(read.apply(at.down())) ? .7 : 0);
                if (score < lowest) {
                    lowest = score;
                    best = first;
                }
            }
        }
        return best;
    }
}
