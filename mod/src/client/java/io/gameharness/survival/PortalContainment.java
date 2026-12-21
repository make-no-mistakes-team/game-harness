package io.gameharness.survival;

import io.gameharness.survival.PortalCaster.ShoreSite;
import io.gameharness.survival.PortalCaster.Stage;
import java.util.List;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** Local safety checks for the one requested edit. Do not feed covered neighbors into resource memory. */
record PortalContainment(ShoreSite site, boolean mold, Function<BlockPos, BlockState> read) {
    private boolean solid(BlockPos p) {
        var state = read.apply(p);
        return state.getFluidState().isEmpty() && state.isFullCube(net.minecraft.world.EmptyBlockView.INSTANCE, p);
    }

    private boolean source(BlockPos p, boolean water) {
        var state = read.apply(p);
        return state.isOf(water ? Blocks.WATER : Blocks.LAVA) && state.getFluidState().isStill();
    }

    private boolean footPocket(BlockPos pocket) {
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos neighbor = pocket.offset(side);
            if (side == site.inward() ? !source(neighbor, false) : !solid(neighbor)) return false;
        }
        return true;
    }

    private boolean basin(boolean formingBack) {
        for (BlockPos base : List.of(site.a1(), site.a2())) {
            BlockPos back = base.offset(site.inward());
            BlockPos lip = base.offset(site.shore());
            if (!solid(lip) || !solid(back) && !(formingBack && source(back, false))) return false;
        }
        return solid(site.a0()) && solid(site.a3());
    }

    private boolean moldPocket(BlockPos end, BlockPos water) {
        if (!mold || !site.waterTrench().equals(water) || !source(water, true)
                || !solid(end.down()) || !solid(end.offset(site.inward())) || !solid(end.offset(site.shore()))) return false;
        if (!read.apply(site.a1().down()).isOf(Blocks.OBSIDIAN)
                || !read.apply(site.a2().down()).isOf(Blocks.OBSIDIAN)) return false;
        boolean first = end.equals(site.a0());
        return solid(end.offset(first ? site.backAlong() : site.along()))
            && read.apply(first ? site.a1() : site.a2()).isOf(Blocks.WATER);
    }

    private boolean threshold() {
        if (!basin(false)) return false;
        for (BlockPos base : List.of(site.a1(), site.a2())) {
            BlockPos target = base.down();
            if (!solid(target.down())) return false;
            for (Direction side : Direction.Type.HORIZONTAL) {
                BlockPos boundary = target.offset(side);
                if (boundary.equals(site.a1().down()) || boundary.equals(site.a2().down())) continue;
                if (!solid(boundary)) return false;
            }
        }
        return true;
    }

    boolean canCut(Stage stage, BlockPos p, BlockPos activeWater) {
        BlockState above = read.apply(p.up());
        if (above.getBlock() instanceof FallingBlock) return false;
        if (stage == Stage.OPEN_DIVIDER && p.equals(site.a2()))
            return site.waterTrench().equals(activeWater) && new ShoreWaterfall(site).canRelease(read);
        if (stage == Stage.OPEN_MOLD_LEFT && p.equals(site.a0()) || stage == Stage.OPEN_MOLD_RIGHT && p.equals(site.a3()))
            return moldPocket(p, activeWater) && above.isAir();
        if (stage == Stage.MINE_TRENCH && (p.equals(site.a1().down()) || p.equals(site.a2().down()))) {
            if (!site.waterTrench().equals(activeWater) || !source(activeWater, true) || !threshold()) return false;
            BlockPos other = p.equals(site.a1().down()) ? site.a2() : site.a1();
            BlockState otherFloor = read.apply(other.down());
            if (!solid(other.down()) && !otherFloor.isAir() && !otherFloor.isOf(Blocks.WATER)) return false;
            return above.isAir() || above.isOf(Blocks.WATER);
        }
        if (!above.getFluidState().isEmpty()) return false;
        return switch (stage) {
            case MINE_FOOT0_PIT -> p.equals(site.waterFoot0()) && footPocket(p);
            case MINE_FOOT1_PIT -> p.equals(site.waterFoot1()) && footPocket(p);
            case MINE_S1, MINE_S2, MINE_TRENCH -> (p.equals(site.a1()) || p.equals(site.a2()))
                && solid(p.down()) && basin(stage != Stage.MINE_TRENCH);
            default -> false;
        };
    }

    boolean canWater(Stage stage, BlockPos p) {
        return switch (stage) {
            case WET_BASE -> p.equals(site.waterTrench()) && new ShoreWaterfall(site).canWetBase(read);
            case FEED_WATERFALL -> p.equals(new ShoreWaterfall(site).source()) && new ShoreWaterfall(site).ready(read);
            case WATER_FOOT0, WATER_FOOT1 -> solid(p.down()) && footPocket(p);
            case WATER_BACK1, WATER_BACK2 -> solid(p.down()) && source(p.offset(site.inward()), false) && basin(true);
            case WATER_TRENCH -> threshold();
            default -> false;
        };
    }

    boolean canPour(BlockPos target, BlockPos water) {
        if (water == null || !source(water, true)) return false;
        if (water.equals(new ShoreWaterfall(site).source()))
            return new ShoreWaterfall(site).cools(target, read);
        if (target.equals(site.a0()) || target.equals(site.a3())) return moldPocket(target, water);
        if (target.equals(site.a1().down()) || target.equals(site.a2().down())) {
            if (!water.equals(site.waterTrench()) || !threshold()) return false;
            return read.apply(target.up()).isOf(Blocks.WATER)
                || read.apply(target.offset(target.equals(site.a1().down()) ? site.along() : site.backAlong()))
                    .isOf(Blocks.WATER);
        }
        return false;
    }
}
