package io.gameharness.survival;

import io.gameharness.survival.PortalCaster.ShoreSite;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;

/**
 * Work from the two cooled cells on the pool side. One source behind the upper
 * corner drains through the open channel into the threshold. Neither changing
 * pillars nor placing the last lintel requires moving the source over the lake.
 */
record ShoreWaterfall(ShoreSite site) {
    static final int GUIDE_BLOCKS = 9;

    BlockPos plug() { return site.a2(); }
    BlockPos tower() { return site.a3().offset(site.shore()); }
    BlockPos step() { return site.a1().offset(site.shore()).up(); }
    // A scoop can change the nearest downhill path while the curtain
    // is running. Stop the rear branch above the open approach step.
    BlockPos rearCurb() { return step().offset(site.shore()); }
    BlockPos baffle() { return channel().offset(site.shore()).up(); }
    BlockPos arm() { return site.a3().up(3); }
    BlockPos channel() { return site.a2().offset(site.shore()).up(); }
    BlockPos source() { return channel().up(2); }
    // The full lintel hides the top of the source. Aim past its front
    // bottom edge so the live bucket ray enters the source from below.
    Vec3d reclaimAim() { return Vec3d.ofBottomCenter(source()).add(0, .08, 0); }
    BlockPos pad() { return site.a2().offset(site.inward()).up(); }
    BlockPos alternate() { return site.a1().offset(site.inward()).up(); }

    List<BlockPos> supports() {
        return List.of(site.a0().offset(site.shore()).up(), step(),
            tower().up(), tower().up(2), tower().up(3), rearCurb(), rearCurb().up(), baffle(), arm());
    }

    /** A support can be natural. Build only the missing part, choosing
     * among exposed faces from the present stance. Leave room to climb
     * until the high corner is in place and keep the opening clear. */
    BlockPos nextSupport(Approach work, Function<BlockPos, BlockState> read,
                         java.util.function.ToDoubleFunction<BlockPos> cost) {
        BlockPos best = null;
        double lowest = Double.POSITIVE_INFINITY;
        for (var p : supports()) {
            if (p.equals(arm()) || solid(read.apply(p), p)) continue;
            if (p.equals(tower().up(2)) && !solid(read.apply(tower().up()), tower().up())) continue;
            if (p.equals(tower().up(3)) && (!solid(read.apply(p.down()), p.down())
                    || !solid(read.apply(step()), step()))) continue;
            if (p.equals(rearCurb()) && (!solid(read.apply(tower().up(3)), tower().up(3))
                    || !solid(read.apply(step()), step()))) continue;
            if (p.equals(rearCurb().up()) && !solid(read.apply(rearCurb()), rearCurb())) continue;
            if (p.equals(baffle()) && !solid(read.apply(rearCurb().up()), rearCurb().up())) continue;
            if (p.equals(work.cell)) return p;
            double score = cost.applyAsDouble(p);
            if (best == null || score < lowest) {
                best = p;
                lowest = score;
            }
        }
        return best;
    }

    /**
     * The low curb screens the floor behind it. A natural upper backstop
     * can skip the climb that would normally expose that face. Finish the
     * climb once started, even if a ray briefly clears on the way up.
     */
    static final class Approach {
        private BlockPos cell;
        private boolean raised;
        private int started;
        private boolean triedAlternate;
        private BlockPos alternate;
        private int outOfSight = -1;

        void clear() {
            cell = alternate = null;
            triedAlternate = false;
            outOfSight = -1;
        }

        boolean needsStep(ShoreWaterfall fall, BlockPos target, boolean visible, int tick) {
            if (!target.equals(cell)) {
                clear();
                cell = target;
                started = tick;
                raised = target.equals(fall.tower().up(3));
            }
            if (!visible && target.equals(fall.rearCurb())) raised = true;
            if (visible) outOfSight = -1;
            else if (outOfSight < 0) outOfSight = tick;
            return raised;
        }

        /** A support can have a reachable face from another dry stance even
         * after the original ray fails to produce a confirmed placement. */
        BlockPos alternative(int tick, BlockPos feet, PortalCaster.CellProbe probe,
                             java.util.function.Predicate<BlockPos> allowed) {
            return alternative(tick, feet, probe, null, null, allowed);
        }

        BlockPos alternative(int tick, BlockPos feet, PortalCaster.CellProbe probe,
                             BlockPos dock, Pathfinder.Plan walking, java.util.function.Predicate<BlockPos> allowed) {
            if (cell == null || triedAlternate) return alternate;
            // Losing the ray while going around the tower isn't a failed
            // placement at the destination. The cell deadline still runs.
            if (walking != null && walking.complete() && walking.bestNode().equals(dock)
                    && !feet.equals(dock)) return null;
            // A hidden face at a settled stance needs another view. Give
            // a reachable face time to settle and a climb time to land.
            if (tick - started < 48 && (raised || outOfSight < 0 || tick - outOfSight < 6)) return null;
            for (var stand : PortalWorksite.walks(probe, feet, 5).keySet()) {
                if (stand.equals(feet) || stand.equals(cell) || stand.up().equals(cell)) continue;
                Vec3d eye = Vec3d.ofBottomCenter(stand).add(0, 1.27, 0);
                if (CarriedFrame.face(probe, eye, cell) != null && allowed.test(stand)) {
                    alternate = stand;
                    triedAlternate = true;
                    break;
                }
            }
            return alternate;
        }

        boolean expired(int tick) { return cell != null && tick - started >= 120; }
    }

    List<BlockPos> upper() {
        return site.allFrameCells().stream().filter(p -> p.getY() > site.a0().getY()).toList();
    }

    /**
     * Choose among supported, cooled, uncovered faces. Prefer a short turn at
     * the present stance. Keep an acquired ray until it becomes invalid, even
     * if the camera sweeps closer to another candidate while turning.
     */
    BlockPos select(Set<BlockPos> poured, BlockPos current, Function<BlockPos, BlockState> read,
                    java.util.function.ToDoubleFunction<BlockPos> cost) {
        BlockPos best = null;
        double lowest = Double.POSITIVE_INFINITY;
        for (BlockPos p : upper()) {
            if (poured.contains(p) || !cools(p, read)) continue;
            var state = read.apply(p);
            if (!state.isAir() && !state.isOf(Blocks.WATER)) continue;
            double score = cost.applyAsDouble(p);
            if (!Double.isFinite(score)) continue;
            if (p.equals(current)) return p;
            if (score < lowest) {
                best = p;
                lowest = score;
            }
        }
        return best;
    }

    static boolean solid(BlockState state, BlockPos p) {
        return state != null && state.getFluidState().isEmpty() && !Perception.isHazardBlock(state)
            && !(state.getBlock() instanceof FallingBlock) && state.isFullCube(EmptyBlockView.INSTANCE, p);
    }

    private static boolean still(BlockState state) {
        return state != null && state.isOf(Blocks.LAVA) && state.getFluidState().isStill();
    }

    static boolean flame(BlockState state) {
        return state.isOf(Blocks.FIRE) || state.isOf(Blocks.SOUL_FIRE);
    }

    /** Safety veto only. Never count a hidden subfloor as a discovered resource. */
    boolean containedBase(Function<BlockPos, BlockState> read) {
        for (BlockPos cell : List.of(site.a1(), site.a2())) {
            for (BlockPos p : List.of(cell.offset(site.shore()), cell.down(), cell.down(2),
                    cell.down().offset(site.inward()), cell.down().offset(site.shore()))) {
                if (!solid(read.apply(p), p)) return false;
            }
            var back = cell.offset(site.inward());
            if (!solid(read.apply(back), back) && !still(read.apply(back))) return false;
        }
        for (BlockPos p : List.of(site.a0().down(), site.a3().down())) if (!solid(read.apply(p), p)) return false;
        return true;
    }

    boolean canWetBase(Function<BlockPos, BlockState> read) {
        return containedBase(read) && still(read.apply(site.a0())) && still(read.apply(site.a3()))
            && still(read.apply(site.waterTrench())) && solid(read.apply(plug()), plug());
    }

    boolean canRelease(Function<BlockPos, BlockState> read) {
        var water = read.apply(site.waterTrench());
        return water != null && water.isOf(Blocks.WATER) && water.getFluidState().isStill()
            && read.apply(site.a0()).isOf(Blocks.OBSIDIAN) && still(read.apply(site.a3()))
            && solid(read.apply(plug()), plug()) && solid(read.apply(alternate().down()), alternate().down())
            && containedBase(read);
    }

    /** A lava tick may refill the divider before the sideways water reaches
     * it. Only a new cobblestone plug in the same sealed pocket is a retry. */
    boolean canReopen(Function<BlockPos, BlockState> read) {
        return read.apply(plug()).isOf(Blocks.COBBLESTONE) && canRelease(read);
    }

    boolean canStand(BlockPos feet, Function<BlockPos, BlockState> read) {
        if (!feet.equals(pad()) && !feet.equals(alternate())) return false;
        return solid(read.apply(feet.down()), feet.down()) && read.apply(feet).isAir() && read.apply(feet.up()).isAir();
    }

    boolean formed(Function<BlockPos, BlockState> read) {
        return baseAndTower(read) && solid(read.apply(arm()), arm());
    }

    boolean baseAndTower(Function<BlockPos, BlockState> read) {
        for (BlockPos p : List.of(site.a0(), site.a3(), site.a1().down(), site.a2().down())) {
            if (!read.apply(p).isOf(Blocks.OBSIDIAN)) return false;
        }
        for (BlockPos p : supports()) if (!p.equals(arm()) && !solid(read.apply(p), p)) return false;
        for (BlockPos p : List.of(channel().down(), channel().offset(site.shore()).down())) {
            if (!solid(read.apply(p), p)) return false;
        }
        return true;
    }

    boolean ready(Function<BlockPos, BlockState> read) {
        if (!formed(read)) return false;
        return openChannel(read);
    }

    static boolean light(BlockState state) {
        return state != null && (state.isOf(Blocks.TORCH) || state.isOf(Blocks.WALL_TORCH));
    }

    /** Local clearance veto. The obstruction must be observed separately
     * before it can become a mining target. Never open the guide itself. */
    BlockPos blockedTread(Function<BlockPos, BlockState> read) {
        if (!baseAndTower(read) || !emptyChannel(read)) return null;
        BlockPos blocked = null;
        for (var feet : List.of(pad(), alternate())) {
            if (!solid(read.apply(feet.down()), feet.down())) return null;
            for (var p : List.of(feet, feet.up())) {
                var state = read.apply(p);
                if (state.isAir()) continue;
                if (!light(state)) return null;
                blocked = p;
            }
        }
        return blocked;
    }

    boolean canClearLight(BlockPos target, BlockState seen, Function<BlockPos, BlockState> read) {
        return light(seen) && target.equals(blockedTread(read)) && read.apply(target) == seen;
    }

    boolean openChannel(Function<BlockPos, BlockState> read) {
        return baseAndTower(read) && canStand(pad(), read) && canStand(alternate(), read) && emptyChannel(read);
    }

    private boolean emptyChannel(Function<BlockPos, BlockState> read) {
        for (BlockPos p : List.of(channel(), channel().offset(site.shore()), channel().up(), source())) {
            if (!read.apply(p).isAir()) return false;
        }
        for (BlockPos p : site.interiorCells()) if (!read.apply(p).isAir()) return false;
        return true;
    }

    /** Check actual flowing coolant against the requested cell immediately before use. */
    boolean cools(BlockPos target, Function<BlockPos, BlockState> read) {
        if (!upper().contains(target) || !formed(read)) return false;
        var source = read.apply(source());
        if (!source.isOf(Blocks.WATER) || !source.getFluidState().isStill()) return false;
        boolean anchor = false, coolant = false;
        for (Direction side : Direction.values()) {
            var neighbor = target.offset(side);
            var state = read.apply(neighbor);
            if (solid(state, neighbor)) anchor = true;
            if (side != Direction.DOWN && state.isOf(Blocks.WATER)) coolant = true;
        }
        return anchor && coolant;
    }
}
