package io.gameharness.survival;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;

/** Do not spend the reach/aim budget while genuinely closing distance.
 * Returning to a previous best or changing the selected target earns nothing. */
final class InteractionApproach {
    private BlockPos target;
    private int best, advanced;
    private final Set<BlockPos> blind = new HashSet<>();

    void clear() { target = null; advanced = 0; blind.clear(); }

    /** The live crosshair has already failed here. Reject that stance,
     * then aim for a place with a view rather than a radius through a wall. */
    Pathfinder.Goal approach(BlockPos from, BlockPos site, Function<BlockPos, BlockState> seen) {
        var reach = Pathfinder.Goal.interactReach(site, 3.2);
        if (reach.isSatisfied(from.getX(), from.getY(), from.getZ())) blind.add(from.toImmutable());
        return new Pathfinder.Goal() {
            public BlockPos workTarget() { return site; }

            public boolean isSatisfied(int x, int y, int z) {
                if (!reach.isSatisfied(x, y, z)) return false;
                var feet = new BlockPos(x, y, z);
                if (blind.contains(feet)) return false;
                var eye = Vec3d.ofBottomCenter(feet).add(0, 1.62, 0);
                var aim = Vec3d.ofCenter(site);
                // This is a candidate route only. Require the actual
                // interaction ray again on arrival, including off-center hits.
                for (var p : BlockPos.iterate(BlockPos.ofFloored(eye), site)) {
                    if (p.equals(site) || p.equals(feet) || p.equals(feet.up())) continue;
                    var block = seen.apply(p);
                    if (block != null && !block.isAir()
                            && block.getOutlineShape(EmptyBlockView.INSTANCE, p).raycast(eye, aim, p) != null)
                        return false;
                }
                return true;
            }

            public double heuristic(int x, int y, int z) { return reach.heuristic(x, y, z); }
        };
    }

    boolean stalled(BlockPos feet, BlockPos at, int activeTicks) {
        int distance = (int) Math.ceil(Math.sqrt(feet.getSquaredDistance(at)));
        if (target == null) {
            target = at.toImmutable();
            best = distance;
        } else if (target.equals(at) && distance < best) {
            best = distance;
            advanced = activeTicks;
        }
        return activeTicks - advanced > 220;
    }
}
