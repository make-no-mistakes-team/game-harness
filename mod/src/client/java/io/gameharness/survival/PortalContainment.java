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
            if (!solid(mold ? lip.down() : lip) || !solid(back) && !(formingBack && source(back, false))) return false;
        }
        return mold || solid(site.a0()) && solid(site.a3());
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
            case MINE_DRAIN1, MINE_DRAIN2 -> {
                boolean dry = true;
                for (Direction side : Direction.Type.HORIZONTAL) {
                    if (!read.apply(p.offset(side)).getFluidState().isEmpty()) dry = false;
                }
                yield dry;
            }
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
            case WATER_MOLD_LEFT, WATER_MOLD_RIGHT -> solid(p.down()) && solid(p.offset(site.inward()))
                && solid(p.offset(site.shore()).down(2));
            default -> solid(site.a1().down()) && solid(site.a2().down())
                && solid(site.a1().offset(site.inward())) && solid(site.a2().offset(site.inward()));
        };
    }

    boolean canPour(BlockPos target, BlockPos water) {
        if (water == null || !source(water, true)) return false;
        if (!mold && water.equals(new ShoreWaterfall(site).source()))
            return new ShoreWaterfall(site).cools(target, read);
        if (target.equals(site.a1().down()) || target.equals(site.a2().down())) {
            if (!water.equals(site.waterTrench()) || !threshold()) return false;
            return read.apply(target.up()).isOf(Blocks.WATER)
                || read.apply(target.offset(target.equals(site.a1().down()) ? site.along() : site.backAlong()))
                    .isOf(Blocks.WATER);
        }
        return target.getManhattanDistance(water) == 1
            && (solid(target.down()) || target.getY() == site.a0().getY() + 3);
    }
}
