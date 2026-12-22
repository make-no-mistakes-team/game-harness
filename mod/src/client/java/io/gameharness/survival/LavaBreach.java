package io.gameharness.survival;

import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Short, open spill paths into the body. A pool below the bank cannot flow uphill. */
final class LavaBreach {
    private static final int HEIGHT = 5;
    private BlockPos destination;
    private double bestDistance;
    private int stalled;

    // GUI callbacks have only the normal body probe. They never advance the escape.
    static boolean imminent(MinecraftClient client) {
        return client.player != null && client.world != null
            && threat(client.player.getBlockPos(), client.world::getBlockState, 2,
                client.world.getDimension().ultrawarm()) != null;
    }

    /** Outside the physical neighborhood only recheck a witnessed cell. A change there
     * invalidates the old sighting without discovering a new block behind a wall. */
    static Sight sight(MinecraftClient client, Perception perception) {
        return new Sight(client.player.getBlockPos(), perception::getObserved, client.world::getBlockState);
    }

    record Sight(BlockPos feet, Function<BlockPos, BlockState> witnessed,
                 Function<BlockPos, BlockState> live) implements Function<BlockPos, BlockState> {
        @Override public BlockState apply(BlockPos p) {
            if (Math.abs(p.getX() - feet.getX()) <= 1 && Math.abs(p.getZ() - feet.getZ()) <= 1
                    && p.getY() >= feet.getY() - 1 && p.getY() <= feet.getY() + 2) {
                return live.apply(p);
            }
            BlockState seen = witnessed.apply(p);
            if (seen == null) return null;
            BlockState now = live.apply(p);
            return seen == now || lava(seen) && lava(now) ? now : null;
        }
    }

    static boolean exposes(BlockPos feet, BlockPos cut, BlockPos support,
                           Sight sight, boolean avoidWater, boolean contained) {
        // A shore trench can be opened below a dry stance, even next to lava.
        boolean bank = cut.getY() < feet.getY() && !cut.equals(support) && !cut.equals(feet.down());
        for (Direction side : Direction.values()) {
            if (side == Direction.DOWN && !cut.equals(support)) continue;
            BlockPos neighbor = cut.offset(side);
            BlockState st = sight.apply(neighbor);
            if (st == null) {
                // A changed witness revokes the cut without revealing the replacement.
                // Only a recessed trench with its own live containment check may drain
                // between samples. Never waive a change at the stance or above it.
                if (!(bank && contained) && sight.witnessed().apply(neighbor) != null) return true;
                continue;
            }
            if (lava(st) && !bank || avoidWater && st.getFluidState().isIn(FluidTags.WATER)) return true;
        }
        return false;
    }

    static BlockPos threat(BlockPos feet, Function<BlockPos, BlockState> sight, boolean ultrawarm) {
        return threat(feet, sight, HEIGHT, ultrawarm);
    }

    private static BlockPos threat(BlockPos feet, Function<BlockPos, BlockState> sight, int height, boolean ultrawarm) {
        // Trace backwards up the body column, stopping at a roof or water. A neighboring
        // flow can spread from a sill, or drop onto it through a witnessed clear shaft.
        for (int dy = 0; dy <= height; dy++) {
            BlockPos body = feet.up(dy);
            BlockState here = sight.apply(body);
            if (lava(here)) return body;
            // Mining and menu callbacks supply the raw block position.
            // A recessed floor in that cell is not a roof over the player.
            if (dy == 0 && Perception.isSolidSupport(here)
                    && Pathfinder.surface(body, here) < body.getY() + 1) continue;
            // Wading through water at boot level does not shield the head.
            if (dy == 0 && here != null && here.getFluidState().isIn(FluidTags.WATER)) continue;
            if (!open(here) && !Doorway.open(here)) break;
            for (Direction direction : Direction.Type.HORIZONTAL) {
                BlockPos side = body.offset(direction);
                BlockState below = sight.apply(side.down());
                if (below == null || !below.blocksMovement() || !below.getFluidState().isEmpty()) continue;
                for (int y = dy; y <= height; y++) {
                    BlockPos p = side.up(y - dy);
                    BlockState state = sight.apply(p);
                    if (lava(state) && (y > dy || state.getFluidState().getLevel() > (ultrawarm ? 1 : 2))) return p;
                    if (!open(state)) break;
                }
            }
        }
        return null;
    }

    private static boolean lava(BlockState st) {
        return st != null && st.getFluidState().isIn(FluidTags.LAVA);
    }

    private static boolean open(BlockState st) {
        return st != null && !st.blocksMovement() && st.getFluidState().isEmpty();
    }

    void reset() { destination = null; }

    record Escape(BlockPos hazard, BlockPos step) {}

    /** Keep steering until the whole player has left the previous column. Reject a
     * vanished floor or newly obstructed head space even halfway down the stair. */
    Escape escape(Vec3d pos, boolean grounded, Function<BlockPos, BlockState> sight, boolean ultrawarm) {
        BlockPos feet = grounded ? FootingGuard.groundedCell(pos, sight) : BlockPos.ofFloored(pos);
        BlockPos hazard = threat(feet, sight, HEIGHT, ultrawarm);
        BlockPos blocked = null;
        if (destination != null && reachable(feet, destination, sight)) {
            Vec3d delta = Vec3d.ofBottomCenter(destination).subtract(pos);
            if (delta.horizontalLengthSquared() > .22 * .22 || !grounded) {
                if (delta.lengthSquared() < bestDistance - .01) {
                    bestDistance = delta.lengthSquared();
                    stalled = 0;
                }
                if (++stalled < 9) return new Escape(hazard, destination);
                // A mob or a collision may block a seemingly open doorway.
                blocked = destination;
            }
        }
        destination = null;
        if (hazard == null) return null;
        int best = Integer.MIN_VALUE;
        for (Direction d : Direction.Type.HORIZONTAL) {
            BlockPos next = feet.offset(d);
            if (!Perception.isSolidSupport(sight.apply(next.down()))) next = next.down();
            if (next.equals(blocked) || !reachable(feet, next, sight)) continue;
            int score = (next.getX() - hazard.getX()) * d.getOffsetX()
                + (next.getZ() - hazard.getZ()) * d.getOffsetZ();
            if (threat(next, sight, HEIGHT, ultrawarm) == null) score += 5;
            else if (wayOut(feet, next, sight, ultrawarm)) score += 3;
            if (next.getY() == feet.getY()) score++;
            if (score > best) {
                destination = next;
                bestDistance = Vec3d.ofBottomCenter(next).squaredDistanceTo(pos);
                stalled = 0;
                best = score;
            }
        }
        return new Escape(hazard, destination);
    }

    // A spill in the current column can spread to both neighboring
    // squares. Prefer the one leading through the doorway to dry shelter.
    // Authorize only the first step, then recheck from the new footing.
    private static boolean wayOut(BlockPos feet, BlockPos next, Function<BlockPos, BlockState> sight,
                                  boolean ultrawarm) {
        for (Direction side : Direction.Type.HORIZONTAL) {
            var beyond = next.offset(side);
            if (beyond.getX() == feet.getX() && beyond.getZ() == feet.getZ()) continue;
            if (!Perception.isSolidSupport(sight.apply(beyond.down()))) beyond = beyond.down();
            if (reachable(next, beyond, sight) && threat(beyond, sight, HEIGHT, ultrawarm) == null) return true;
        }
        return false;
    }

    private static boolean reachable(BlockPos feet, BlockPos next, Function<BlockPos, BlockState> sight) {
        int dy = feet.getY() - next.getY();
        var here = sight.apply(feet);
        if (Doorway.panel(here) && !feet.equals(next)
                && (!Doorway.open(here) || dy != 0
                    || !Doorway.along(here, next.getX() - feet.getX(), next.getZ() - feet.getZ()))) return false;
        // Never stop to use a control in an emergency. An already open
        // doorway can lead to a second, sheltered square on the same level.
        boolean crossing = Doorway.open(sight.apply(next)) && (feet.equals(next)
            || Doorway.check(feet, next, sight, false) == Doorway.Action.CROSS);
        if (Math.abs(next.getX() - feet.getX()) + Math.abs(next.getZ() - feet.getZ()) > 1 || dy < 0 || dy > 1
                || !Perception.isSolidSupport(sight.apply(next.down()))
                || !crossing && (!Pathfinder.dry(sight.apply(next)) || !Pathfinder.dry(sight.apply(next.up())))
                || dy == 1 && !Pathfinder.dry(sight.apply(next.up(2)))) return false;
        for (int y = 2; y <= HEIGHT; y++) {
            BlockState st = sight.apply(next.up(y));
            if (lava(st)) return false;
            if (!open(st)) break;
        }
        return true;
    }
}
