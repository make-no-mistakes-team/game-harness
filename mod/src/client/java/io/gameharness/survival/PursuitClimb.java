package io.gameharness.survival;

import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** Reach the speaker's level from a witnessed stance, keeping their own column free. */
final class PursuitClimb {
    private static final int MAX_RISE = 12;
    static final int SIGHT_TICKS = 160;

    static boolean candidate(BlockPos feet, Vec3d speaker, int age) {
        double dy = speaker.y - feet.getY();
        return age >= 0 && age <= SIGHT_TICKS && dy >= 1 && dy <= MAX_RISE
                && speaker.subtract(Vec3d.ofBottomCenter(feet)).horizontalLengthSquared() <= 12 * 12;
    }

    private static boolean beside(int x, int z, Vec3d speaker) {
        double dx = x + .5 - speaker.x, dz = z + .5 - speaker.z;
        double gap = dx * dx + dz * dz;
        return gap >= .85 * .85 && gap <= 2.2 * 2.2;
    }

    /** A wide crown or ledge may put every handoff cell above solid blocks.
     * Climb beside its observed rim and look across the top before walking on it. */
    static boolean leadsToSpeaker(Perception sight, int x, int z, Vec3d speaker) {
        if (beside(x, z, speaker)) return true;
        BlockPos at = BlockPos.ofFloored(speaker);
        var top = new BlockPos(x, at.getY(), z);
        double distance = top.getSquaredDistance(at);
        if (distance > 36 || distance < 1) return false;
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos exit = top.offset(side);
            if (exit.getSquaredDistance(at) >= distance || !Perception.isSolidSupport(sight.getObserved(exit.down())))
                continue;
            var feet = sight.getObserved(exit);
            var head = sight.getObserved(exit.up());
            if ((feet == null || Pathfinder.dry(feet)) && (head == null || Pathfinder.dry(head))
                    && !sight.isNearKnownLava(exit.getX(), exit.getY(), exit.getZ())) return true;
        }
        return false;
    }

    static Pathfinder.Plan access(Perception sight, Pathfinder paths, ClientPlayerEntity player,
                                  BlockPos feet, Vec3d speaker, int stock) {
        BlockPos at = BlockPos.ofFloored(speaker);
        Pathfinder.Goal goal = new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                return y == at.getY() && leadsToSpeaker(sight, x, z, speaker);
            }
            public double heuristic(int x, int y, int z) {
                return Math.max(0, Pathfinder.ticksEstimate(x, y, z, at.getX(), at.getY(), at.getZ()) - 9);
            }
            public boolean allowsStep(Pathfinder.Step step) {
                if (step.kind() == Pathfinder.MoveKind.BRIDGE || !step.toBreak().isEmpty()) return false;
                for (BlockPos block : step.toPlace()) {
                    if (block.getX() == at.getX() && block.getZ() == at.getZ()) return false;
                    if (block.getY() >= at.getY() || sight.isNearKnownLava(block.getX(), block.getY(), block.getZ()))
                        return false;
                }
                return true;
            }
        };
        // ACCESS can finish on the last placed block. No cutting through a trunk, roof or player's build.
        var opts = new Pathfinder.Options(false, true, stock > 0, false, false, true, 1,
                Math.min(MAX_RISE, stock), 0, 0, false, Pathfinder.Construction.ACCESS);
        var plan = paths.search(sight, player, feet, goal, opts);
        return plan.complete() && !plan.isEmpty() ? plan : null;
    }

    /** Check from the base, even if an earlier look recorded air before the canopy came into view. */
    static boolean inspectAbove(ClientPlayerEntity player, ClientWorld world, Perception sight,
                                BlockPos base, int topY) {
        Vec3d eye = player.getEyePos();
        Vec3d end = Vec3d.ofCenter(base.withY(topY + 1));
        if (player.getRotationVec(1).dotProduct(end.subtract(eye).normalize()) < .8) return false;
        var hit = world.raycast(new RaycastContext(eye, end, RaycastContext.ShapeType.COLLIDER,
                RaycastContext.FluidHandling.ANY, player));
        if (hit.getType() == HitResult.Type.BLOCK) {
            BlockPos obstruction = hit.getBlockPos();
            sight.recordObserved(obstruction, world.getBlockState(obstruction), false);
            return false;
        }
        // Only cells actually intersected by this upward ray are known to be clear.
        if (!player.getBlockPos().equals(base)) return false;
        for (int y = base.getY() + 2; y <= topY + 1; y++) {
            var cell = base.withY(y);
            var state = world.getBlockState(cell);
            sight.recordObserved(cell, state, false);
            if (!Pathfinder.dry(state)) return false;
        }
        return true;
    }

    /** Inspect open air up the near side of a ledge. Each check stops at the first face. */
    static void inspect(Perception sight, BlockPos feet, Vec3d speaker, int tick) {
        BlockPos at = BlockPos.ofFloored(speaker);
        int height = at.getY() - feet.getY();
        if (height <= 0) return;
        int level = 2 + Math.floorMod(tick, height);
        for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) {
            BlockPos cell = at.add(dx, 0, dz);
            if (!beside(cell.getX(), cell.getZ(), speaker)) continue;
            sight.inspectWaterline(Vec3d.ofCenter(cell.withY(feet.getY() + level)));
        }
    }

    /** If the direct approach ends underneath an overhang, walk out to inspect a clear side. */
    static Pathfinder.Plan approach(Perception sight, Pathfinder paths, ClientPlayerEntity player,
                                    BlockPos feet, Vec3d speaker, Pathfinder.Options walk) {
        BlockPos at = BlockPos.ofFloored(speaker);
        var goal = new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) {
                if (y >= at.getY() || !leadsToSpeaker(sight, x, z, speaker)) return false;
                var pos = new BlockPos(x, y, z);
                if (!Perception.isSolidSupport(sight.getObserved(pos.down()))
                        || Pathfinder.isAdjacentToOpenLavaDrop(sight, x, y, z)) return false;
                for (int check = y; check <= at.getY() + 1; check++) {
                    var state = sight.getObserved(x, check, z);
                    if (state != null && !Pathfinder.dry(state)) return false;
                }
                return true;
            }
            public double heuristic(int x, int y, int z) {
                return Math.hypot(x - at.getX(), z - at.getZ()) * 4.5;
            }
        };
        return paths.search(sight, player, feet, goal, walk);
    }
}
