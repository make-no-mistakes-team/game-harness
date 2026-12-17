package io.gameharness.survival;

import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** Remember witnessed tunnel inflows and failed dives without ruling out ordinary water travel. */
final class FloodResponse {
    enum Cell { UNKNOWN, AIR, WALL, WATER, UNSAFE }
    enum Action { NONE, SEAL, DRAIN }

    // Same order as TaskRunner's branch and climb headings.
    private static final Direction[] HEADINGS = {Direction.EAST, Direction.SOUTH, Direction.WEST, Direction.NORTH};
    private static final int FRESH_CUT_TICKS = 24;
    private static final int SEAL_TICKS = 36;
    private static final int AVOID_TICKS = 400;

    private PortalCaster portal;
    private int tick;
    private int lastDry = -1;
    private int handledCut = -1;
    private int sealUntil;
    private int avoidUntil;
    private int pivot = -1;
    private boolean intentionalWater;
    private BlockPos breach;
    private Direction inlet;
    private boolean draining;
    private boolean swapping;
    private BlockPos submergedAt, rescueAt;
    private int breathingTicks;
    private BlockPos failedEntry, failedColumn;
    private int retryDiveAt;
    private boolean recovered;

    void setPortal(PortalCaster portal) { this.portal = portal; }

    void reset() {
        lastDry = handledCut = pivot = -1;
        breach = null;
        intentionalWater = false;
        sealUntil = avoidUntil = 0;
        draining = swapping = false;
        submergedAt = rescueAt = failedEntry = failedColumn = null;
        breathingTicks = 0;
        recovered = false;
    }

    void advance(int currentTick) {
        tick = currentTick;
        if (tick >= retryDiveAt) failedEntry = failedColumn = null;
        if (breach != null && tick >= avoidUntil) {
            breach = null;
            pivot = -1;
        }
    }

    /** A bubble above the eyes for one tick is not a handoff to the interrupted route. */
    boolean needsAir(BlockPos feet, boolean submerged, int air, int maxAir, boolean forced) {
        if (submerged) {
            breathingTicks = 0;
            if (submergedAt == null) submergedAt = feet.toImmutable();
            if (rescueAt == null && (forced || air < 250)) rescueAt = feet.toImmutable();
        } else if (rescueAt == null) {
            submergedAt = null;
        } else if (++breathingTicks >= 4 && air >= maxAir) {
            if (!intentionalWater) {
                failedEntry = submergedAt;
                failedColumn = rescueAt;
                retryDiveAt = tick + AVOID_TICKS;
                recovered = true;
            }
            submergedAt = rescueAt = null;
        }
        return rescueAt != null;
    }

    boolean takeBreathRecovery() {
        boolean pending = recovered;
        recovered = false;
        return pending;
    }

    private static boolean returnsToDive(BlockPos to, BlockPos wet) {
        return Math.abs(to.getY() - wet.getY()) <= 2 && to.getX() == wet.getX() && to.getZ() == wet.getZ();
    }

    static Cell classify(BlockState state) {
        if (state == null) return Cell.UNKNOWN;
        if (Perception.isSolidSupport(state)) return Cell.WALL;
        if (state.blocksMovement() || !Perception.isPassable(state)) return Cell.UNSAFE;
        return state.getFluidState().isIn(FluidTags.WATER) ? Cell.WATER : Cell.AIR;
    }

    Action observe(BlockPos feet, boolean wet, BlockPos cut, int brokenTick, boolean intentional,
                   Function<BlockPos, Cell> sight) {
        if (!wet) lastDry = tick;
        intentionalWater = intentional || (portal != null && portal.hasActiveWater());
        if (intentionalWater) {
            handledCut = brokenTick;
            sealUntil = 0;
            return Action.NONE;
        }
        if (cut != null && brokenTick > handledCut && tick - brokenTick <= FRESH_CUT_TICKS
                && lastDry >= 0 && lastDry >= brokenTick - 1 && nearbyInlet(feet, cut)) {
            BlockPos mouth = observedMouth(feet, cut, sight);
            if (mouth != null && confined(feet, mouth, sight)) begin(feet, mouth, brokenTick, sight);
        }
        if (breach == null || tick >= sealUntil) return Action.NONE;
        Cell mouth = sight.apply(breach);
        if (mouth == Cell.WATER && nearbyInlet(feet, breach)) return Action.SEAL;
        // A successful use receipt alone does not establish a plug. Wait for observed solid and drainage.
        if (mouth == Cell.WALL && wet && feet.getSquaredDistance(breach) <= 16) {
            if (!draining) {
                draining = true;
                sealUntil = Math.min(sealUntil, tick + 16);
            }
            return Action.DRAIN;
        }
        sealUntil = 0;
        return Action.NONE;
    }

    private static BlockPos observedMouth(BlockPos feet, BlockPos cut, Function<BlockPos, Cell> sight) {
        if (sight.apply(cut) == Cell.WATER) return cut;
        // Looking away after a high cut can leave the cut itself out of view. Only cap the
        // witnessed downstream cell, never assume a fluid behind an unseen wall.
        if (cut.getY() == feet.getY() + 3 && cut.getX() == feet.getX() && cut.getZ() == feet.getZ()
                && sight.apply(cut.down()) == Cell.WATER) return cut.down();
        return null;
    }

    private void begin(BlockPos feet, BlockPos mouth, int brokenTick, Function<BlockPos, Cell> sight) {
        breach = mouth.toImmutable();
        inlet = inletDirection(feet, mouth);
        handledCut = brokenTick;
        sealUntil = tick + SEAL_TICKS;
        avoidUntil = tick + AVOID_TICKS;
        pivot = choosePivot(feet, sight);
        draining = swapping = false;
    }

    private static boolean nearbyInlet(BlockPos feet, BlockPos cut) {
        int dy = cut.getY() - feet.getY();
        int horizontal = Math.abs(feet.getX() - cut.getX()) + Math.abs(feet.getZ() - cut.getZ());
        return dy >= 0 && dy <= 3 && horizontal <= 2 && (horizontal > 0 || dy >= 2);
    }

    private static boolean confined(BlockPos feet, BlockPos cut, Function<BlockPos, Cell> sight) {
        int walls = 0;
        for (Direction d : HEADINGS) {
            BlockPos side = feet.offset(d);
            if (sight.apply(side.up()) == Cell.WALL || sight.apply(side) == Cell.WALL) walls++;
        }
        return walls >= 3 || (walls >= 2 && (cut.getY() >= feet.getY() + 2 || sight.apply(feet.up(2)) == Cell.WALL));
    }

    private static Direction inletDirection(BlockPos feet, BlockPos cut) {
        if (cut.getY() >= feet.getY() + 2) return Direction.UP;
        int dx = cut.getX() - feet.getX(), dz = cut.getZ() - feet.getZ();
        return Math.abs(dx) >= Math.abs(dz) ? (dx > 0 ? Direction.EAST : Direction.WEST)
            : (dz > 0 ? Direction.SOUTH : Direction.NORTH);
    }

    private int choosePivot(BlockPos feet, Function<BlockPos, Cell> sight) {
        int best = -1, score = Integer.MIN_VALUE;
        for (int i = 0; i < HEADINGS.length; i++) {
            Direction d = HEADINGS[i];
            if (d == inlet) continue;
            BlockPos next = feet.offset(d);
            Cell foot = sight.apply(next), head = sight.apply(next.up());
            if (foot == Cell.WATER || foot == Cell.UNSAFE || head == Cell.WATER || head == Cell.UNSAFE) continue;
            int value = d == inlet.getOpposite() ? 1 : 0;
            if (sight.apply(next.down()) == Cell.WALL) value += 2;
            if (head == Cell.AIR && foot == Cell.AIR) value += 4;
            if (sight.apply(next.up(2)) == Cell.WATER) value -= 8;
            if (value > score) {
                best = i;
                score = value;
            }
        }
        return best;
    }

    int takePivot() {
        int result = pivot;
        pivot = -1;
        return result;
    }

    BlockPos breach() { return breach; }
    boolean swapping() { return swapping; }
    void startSwap() { swapping = true; }
    void stopSealing() { sealUntil = 0; }

    boolean near(BlockPos feet) {
        return !intentionalWater && breach != null && feet.getSquaredDistance(breach) <= 16;
    }

    /** Avoid recutting the plug or opening a parallel hole into its immediate upstream side. */
    boolean protects(BlockPos pos) {
        if (breach == null || pos == null) return false;
        int dx = pos.getX() - breach.getX(), dy = pos.getY() - breach.getY(), dz = pos.getZ() - breach.getZ();
        if (inlet == Direction.UP) return dy >= 0 && dy <= 1 && Math.abs(dx) + Math.abs(dz) <= 2;
        return Math.abs(dy) <= 1 && Math.abs(dx) <= 1 && Math.abs(dz) <= 1
            && dx * inlet.getOffsetX() + dz * inlet.getOffsetZ() >= 0;
    }

    boolean blocks(Pathfinder.Step step) {
        BlockPos to = step.to();
        if (failedEntry != null && !intentionalWater && (step.kind() == Pathfinder.MoveKind.SWIM
                || to.getY() < step.from().getY()) && (returnsToDive(to, failedEntry) || returnsToDive(to, failedColumn))) {
            return true;
        }
        if (breach == null) return false;
        if (to.getX() == breach.getX() && to.getZ() == breach.getZ()
                && (to.getY() == breach.getY() || to.getY() + 1 == breach.getY())) return true;
        for (BlockPos cut : step.toBreak()) if (protects(cut)) return true;
        return false;
    }

    /** Only swim into an inflow if we can trace a short, supported passage all the way to air. */
    BlockPos closeExit(BlockPos feet, Function<BlockPos, Cell> sight) {
        return SurvivalReflexes.findDrownEscapeStep(feet, 3, pos -> {
            Cell f = sight.apply(pos), h = sight.apply(pos.up());
            return (h == Cell.WATER || h == Cell.AIR)
                && (f == Cell.WATER || (f == Cell.AIR && sight.apply(pos.down()) == Cell.WALL));
        }, pos -> sight.apply(pos.up()) == Cell.AIR, 3);
    }
}
