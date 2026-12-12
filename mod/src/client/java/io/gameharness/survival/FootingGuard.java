package io.gameharness.survival;

import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Last check on the actual keys and residual motion, independent of who owns this tick. */
final class FootingGuard {
    enum Action { FREE, WALK, EDGE, RECOVER }
    private int recoveryTicks;

    private final Function<BlockPos, BlockState> local;
    private final Function<BlockPos, BlockState> seen;
    private BlockPos waterContact;

    FootingGuard(Function<BlockPos, BlockState> local, Function<BlockPos, BlockState> seen) {
        this.local = local;
        this.seen = seen;
    }

    /** A stroke can lift the feet out of a waterfall before the current has stopped. */
    boolean recovering(Vec3d pos) {
        if (recoveryTicks <= 0) return false;
        recoveryTicks--;
        BlockPos feet = BlockPos.ofFloored(pos);
        return Math.abs(feet.getX() - waterContact.getX()) <= 1
            && Math.abs(feet.getZ() - waterContact.getZ()) <= 1
            && Math.abs(feet.getY() - waterContact.getY()) <= 1 && footing(feet, null) == Action.EDGE;
    }

    void reset() {
        recoveryTicks = 0;
        waterContact = null;
    }

    BlockPos waterContact() { return waterContact; }

    Action check(Vec3d pos, Vec3d velocity, double dx, double dz, boolean wet, boolean jump, BlockPos landing) {
        // Vanilla can still report grounded (or wet) when only the back edge of the body
        // touches the block. The center and the outgoing stride both have to be safe.
        BlockPos feet = BlockPos.ofFloored(pos);
        double lead = wet ? 4 : 2.5;
        double x = velocity.x * lead + dx * .62;
        double z = velocity.z * lead + dz * .62;
        double scale = Math.max(1, Math.max(Math.abs(x), Math.abs(z)) / .95);
        BlockPos next = BlockPos.ofFloored(pos.x + x / scale, pos.y, pos.z + z / scale);
        // When the center has already crossed the lip, projecting a full stride
        // past the named shelf can pin the last .3 of the body to the upper ledge.
        if (landing != null && feet.getX() == landing.getX() && feet.getZ() == landing.getZ()
                && feet.getY() > landing.getY()) next = feet;
        Action ahead = footing(next, landing);
        reset();
        if (wet) {
            if (ahead != Action.EDGE) return Action.FREE;
            waterContact = touchingColumn(pos);
            if (waterContact != null) recoveryTicks = 4;
            return waterContact == null ? Action.FREE : Action.RECOVER;
        }
        if (ahead == Action.EDGE || !feet.equals(next) && footing(feet, landing) == Action.EDGE) return Action.EDGE;
        if (jump && (dx != 0 || dz != 0)) {
            // A sprint jump carries several blocks. A one-block rise is not proof of runout.
            for (double d = 1.5; d <= 3; d += .75) {
                BlockPos beyond = BlockPos.ofFloored(pos.x + dx * d, pos.y, pos.z + dz * d);
                if (!Perception.isSolidSupport(seen.apply(beyond))
                        && !Perception.isSolidSupport(seen.apply(beyond.down()))) return Action.WALK;
            }
        }
        return ahead;
    }

    private Action footing(BlockPos feet, BlockPos landing) {
        // Only sample the immediate stride, stopping at the first contact. Deeper drops
        // need a witnessed landing, not a downward search through unseen terrain.
        BlockState at = local.apply(feet);
        if (water(at) || Perception.isSolidSupport(at)) return Action.FREE;
        if (!Perception.isPassable(at)) return Action.EDGE;
        BlockState floor = local.apply(feet.down());
        if (water(floor) || Perception.isSolidSupport(floor)) return Action.FREE;
        if (!Perception.isPassable(floor)) return Action.EDGE;
        BlockState lower = local.apply(feet.down(2));
        if (water(lower) || Perception.isSolidSupport(lower)) return Action.WALK;
        if (!Perception.isPassable(lower)) return Action.EDGE;
        BlockPos shallow = feet.down(3);
        if (Perception.isSolidSupport(seen.apply(shallow)) && Perception.isSolidSupport(local.apply(shallow))) return Action.WALK;
        if (landing != null && feet.getX() == landing.getX() && feet.getZ() == landing.getZ()
                && feet.getY() > landing.getY() && feet.getY() - landing.getY() <= 5
                && (water(local.apply(landing)) || Perception.isSolidSupport(local.apply(landing.down())))) return Action.WALK;
        return Action.EDGE;
    }

    private BlockPos touchingColumn(Vec3d pos) {
        BlockPos feet = BlockPos.ofFloored(pos);
        if (water(local.apply(feet))) return feet;
        // A normal player is 0.6 blocks wide. Look only where the body overlaps water.
        for (int x = (int) Math.floor(pos.x - .3); x <= (int) Math.floor(pos.x + .3); x++) {
            for (int z = (int) Math.floor(pos.z - .3); z <= (int) Math.floor(pos.z + .3); z++) {
                BlockPos p = new BlockPos(x, feet.getY(), z);
                if (water(local.apply(p)) || water(local.apply(p.up()))) return p;
            }
        }
        return null;
    }

    private static boolean water(BlockState state) {
        return state.getFluidState().isIn(FluidTags.WATER);
    }
}
