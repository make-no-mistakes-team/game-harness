package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.ButtonBlock;
import net.minecraft.block.SlabBlock;
import net.minecraft.block.StairsBlock;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.block.enums.BlockFace;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;

/** Walk a connected set of witnessed treads. A dead end leaves the other exits
 * reachable through the same graph, including a door which has swung shut. */
final class RoomTrail {
    enum Action { WALK, OPEN, CHECK_DROP }
    record Step(BlockPos at, Direction direction, Action action) {}
    record Choice(Step step, BlockPos destination, boolean returning) {
        Choice afterCheck(Step observed) {
            if (observed == null || !observed.at.equals(step.at) || observed.direction != step.direction) return null;
            return observed.equals(step) ? this : new Choice(observed, destination, returning);
        }
    }
    private record Node(BlockPos at, Step first, Direction heading, int distance, int turns) {}
    private record Edge(BlockPos from, BlockPos to) {}

    // Nearby terrain can expire while we walk a long branch. Retain the
    // corridor and its junctions, never use a remembered step without rechecking.
    private final LinkedHashMap<BlockPos, BlockState> corridor = new LinkedHashMap<>();
    private final Set<BlockPos> walked = new HashSet<>();
    private final Set<Edge> refused = new HashSet<>();

    int positions() { return walked.size(); }
    int failures() { return refused.size(); }

    void reject(BlockPos from, Step step) {
        refused.add(new Edge(from, step.at()));
    }

    void observe(BlockPos feet, Perception sight) {
        walked.add(feet);
        for (BlockPos p : BlockPos.iterate(feet.add(-1, -2, -1), feet.add(1, 2, 1))) {
            var state = sight.remembered(p);
            if (state != null) {
                var old = corridor.put(p.toImmutable(), state);
                if (old != null && old != state) {
                    var column = p.toImmutable();
                    refused.removeIf(e -> column.getX() == e.to.getX() && column.getZ() == e.to.getZ()
                        && Math.abs(column.getY() - e.to.getY()) <= 1);
                }
            }
        }
        while (corridor.size() > 24000) corridor.pollFirstEntry();
    }

    static boolean brick(BlockState state) {
        return state != null && (state.isOf(Blocks.STONE_BRICKS) || state.isOf(Blocks.MOSSY_STONE_BRICKS)
            || state.isOf(Blocks.CRACKED_STONE_BRICKS));
    }

    static boolean clue(BlockState state) {
        return brick(state) || state != null && state.isOf(Blocks.STONE_BRICK_STAIRS);
    }

    static boolean floor(BlockState state) {
        return Perception.isSolidSupport(state) && (state.getBlock() instanceof StairsBlock
            || state.getBlock() instanceof SlabBlock || state.isFullCube(EmptyBlockView.INSTANCE, BlockPos.ORIGIN));
    }

    static boolean door(BlockState state) {
        return state != null && (state.isIn(BlockTags.WOODEN_DOORS) || state.isOf(Blocks.IRON_DOOR));
    }

    private static boolean clear(BlockState state) {
        return Pathfinder.dry(state) && !state.isOf(Blocks.END_PORTAL) && !state.isOf(Blocks.NETHER_PORTAL)
            && !door(state);
    }

    static Step edge(BlockPos from, Direction direction, Function<BlockPos, BlockState> read) {
        BlockPos at = from.offset(direction);
        BlockState low = read.apply(at), high = read.apply(at.up()), below = read.apply(at.down());
        if (door(low)) {
            if (low.get(DoorBlock.FACING).getAxis() != direction.getAxis()
                    || low.get(DoorBlock.HALF) != DoubleBlockHalf.LOWER || !floor(below)
                    || high == null || !high.isOf(low.getBlock()) || high.get(DoorBlock.HALF) != DoubleBlockHalf.UPPER
                    || high.get(DoorBlock.OPEN) != low.get(DoorBlock.OPEN))
                return null;
            return new Step(at, direction, low.get(DoorBlock.OPEN) ? Action.WALK : Action.OPEN);
        }
        if (!clear(high)) return null;
        if (floor(low) && clear(read.apply(at.up(2))) && clear(read.apply(from.up(2))))
            return new Step(at.up(), direction, Action.WALK);
        if (!clear(low)) return null;
        if (floor(below)) return new Step(at, direction, Action.WALK);
        if (!clear(below)) return null;
        var bottom = read.apply(at.down(2));
        if (bottom == null) return new Step(at.down(), direction, Action.CHECK_DROP);
        if (!floor(bottom)) return null;
        return new Step(at.down(), direction, Action.WALK);
    }

    // Only operate the button flanking the door on this side of its wall.
    static BlockPos control(Step door, Function<BlockPos, BlockState> read) {
        var state = read.apply(door.at);
        if (!door(state) || state.get(DoorBlock.OPEN)) return null;
        if (!state.isOf(Blocks.IRON_DOOR)) return door.at.up();
        var side = door.direction.rotateYClockwise();
        for (var d : new Direction[]{side, side.getOpposite()}) {
            var p = door.at.offset(door.direction.getOpposite()).offset(d).up();
            var button = read.apply(p);
            if (button != null && button.isOf(Blocks.STONE_BUTTON)
                    && button.get(ButtonBlock.FACE) == BlockFace.WALL
                    && button.get(ButtonBlock.FACING) == door.direction.getOpposite()) return p;
        }
        return null;
    }

    // A swung door occupies 3/16 of the corridor. Steer through the middle
    // of the remaining opening, especially when approaching from a turn.
    static Vec3d crossing(BlockPos next, BlockState state) {
        var center = Vec3d.ofBottomCenter(next);
        if (!door(state) || !state.get(DoorBlock.OPEN)) return center;
        var panel = state.getCollisionShape(EmptyBlockView.INSTANCE, next).getBoundingBox().getCenter();
        return center.add((.5 - panel.x) * 3 / 13, 0, (.5 - panel.z) * 3 / 13);
    }

    private boolean nearWalk(BlockPos pos) {
        for (var side : Direction.Type.HORIZONTAL) if (walked.contains(pos.offset(side))) return true;
        return false;
    }

    private static boolean passage(BlockPos p, Function<BlockPos, BlockState> read) {
        if (clue(read.apply(p.down())) || door(read.apply(p))) return true;
        for (var side : Direction.Type.HORIZONTAL) {
            var q = p.offset(side);
            if (clue(read.apply(q)) || clue(read.apply(q.down())) || clue(read.apply(q.up()))) return true;
        }
        return false;
    }

    // A landing in plain rock can be several bends from the brickwork.
    // Follow only a complete witnessed connection. Never probe a dead end
    // simply because it points at a clue on the other side of a wall.
    Choice approach(BlockPos feet, Perception sight, java.util.function.Predicate<BlockPos> goal) {
        return approach(feet, sight::remembered, p -> true, goal);
    }

    Choice approach(BlockPos feet, Function<BlockPos, BlockState> read,
                    java.util.function.Predicate<BlockPos> allowed, java.util.function.Predicate<BlockPos> goal) {
        var seen = new HashSet<BlockPos>();
        var paths = new ArrayDeque<Node>();
        seen.add(feet);
        paths.add(new Node(feet, null, null, 0, 0));
        while (!paths.isEmpty() && seen.size() <= 512) {
            var n = paths.removeFirst();
            if (n.distance >= 24) break;
            for (var d : Direction.Type.HORIZONTAL) {
                var step = edge(n.at, d, read);
                if (step == null || step.action != Action.WALK || door(read.apply(step.at))
                        || refused.contains(new Edge(n.at, step.at)) || !allowed.test(step.at) || !seen.add(step.at)) continue;
                var first = n.first == null ? step : n.first;
                if (goal.test(step.at)) return new Choice(first, step.at, true);
                paths.addLast(new Node(step.at, first, d, n.distance + 1, 0));
            }
        }
        return null;
    }

    // Distance through known passage wins over distance through walls. Prefer
    // continuing the current corridor to checking both margins of each row.
    Choice choose(BlockPos feet, Direction heading, Perception sight, BlockPos frame) {
        Function<BlockPos, BlockState> read = p -> {
            var live = sight.remembered(p);
            return live != null || sight.getObserved(p) != null ? live : corridor.get(p);
        };
        if (frame == null && !passage(feet, read)) return approach(feet, sight, p -> passage(p, sight::remembered));
        var found = new HashSet<BlockPos>();
        found.add(feet);
        var queue = new ArrayDeque<Node>();
        queue.add(new Node(feet, null, heading, 0, 0));
        Choice best = null;
        int cost = Integer.MAX_VALUE;
        while (!queue.isEmpty() && found.size() < 2048) {
            Node n = queue.removeFirst();
            if (best != null && frame == null && n.distance > cost + 4) break;
            var here = read.apply(n.at);
            for (var d : Direction.Type.HORIZONTAL) {
                if (door(here) && d.getAxis() != here.get(DoorBlock.FACING).getAxis()) continue;
                Step step = edge(n.at, d, read);
                if (step == null || refused.contains(new Edge(n.at, step.at)) || !found.add(step.at)) continue;
                BlockPos at = step.at;
                if (!passage(at, read) && (frame == null || at.getSquaredDistance(frame) > 36)) continue;
                Step first = n.first == null ? step : n.first;
                int turns = n.turns + (d == n.heading ? 0 : d == n.heading.getOpposite() ? 2 : 1);
                int depth = n.distance + 1;
                if (step.action != Action.CHECK_DROP) queue.addLast(new Node(at, first, d, depth, turns));
                boolean towardFrame = frame != null && at.getSquaredDistance(frame) < feet.getSquaredDistance(frame);
                if (walked.contains(at) && !towardFrame) continue;
                int score = depth + 3 * turns;
                if (towardFrame) score = -100 + depth + 3 * at.getManhattanDistance(frame);
                else if (door(read.apply(at))) score -= 4;
                else if (step.action == Action.CHECK_DROP || at.getY() != n.at.getY()) score -= 2;
                else if (nearWalk(at)) {
                    // A wall already seen from the center needs no extra lap.
                    boolean unknown = false;
                    for (var side : Direction.Type.HORIZONTAL) {
                        var next = at.offset(side);
                        if (read.apply(next) == null || clear(read.apply(next))
                                && (read.apply(next.down()) == null || read.apply(next.up()) == null)) unknown = true;
                    }
                    if (!unknown) continue;
                    score += 6;
                }
                if (score < cost) {
                    best = new Choice(first, at, walked.contains(first.at));
                    cost = score;
                }
            }
        }
        return best;
    }
}
