package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.PortalCaster.ShoreSite;
import io.gameharness.survival.PortalCaster.Stage;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class ShoreWaterfallTest {
    private final Map<BlockPos, BlockState> cells = new HashMap<>();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private BlockState read(BlockPos p) {
        return cells.getOrDefault(p, (p.getY() < 0 ? Blocks.STONE : Blocks.AIR).getDefaultState());
    }

    private void set(BlockPos p, Block block) { cells.put(p, block.getDefaultState()); }

    @Test void aRegeneratedDividerNeedsTheOriginalCoolantAndIntactFootPocket() {
        for (Direction side : Direction.Type.HORIZONTAL) {
            cells.clear();
            var site = orientation(side);
            var fall = new ShoreWaterfall(site);
            set(site.a0(), Blocks.OBSIDIAN);
            set(site.a3(), Blocks.LAVA);
            set(site.a1().offset(site.shore()), Blocks.STONE);
            set(site.a2().offset(site.shore()), Blocks.STONE);
            set(site.a2().offset(site.inward()), Blocks.LAVA);
            set(fall.alternate().down(), Blocks.OBSIDIAN);
            set(site.waterTrench(), Blocks.WATER);
            set(fall.plug(), Blocks.COBBLESTONE);
            assertTrue(fall.canReopen(this::read));
            set(fall.plug(), Blocks.OBSIDIAN);
            assertFalse(fall.canReopen(this::read));
            set(fall.plug(), Blocks.COBBLESTONE);
            set(site.a3(), Blocks.AIR);
            assertFalse(fall.canReopen(this::read));
            set(site.a3(), Blocks.LAVA);
            set(site.waterTrench(), Blocks.AIR);
            assertFalse(fall.canReopen(this::read));
        }
    }

    @Test void extinguishOnlyAnActualFlameInTheIntendedCell() {
        for (Block fire : List.of(Blocks.FIRE, Blocks.SOUL_FIRE))
            assertTrue(ShoreWaterfall.flame(fire.getDefaultState()));
        for (Block other : List.of(Blocks.BIRCH_LOG, Blocks.CAMPFIRE, Blocks.LAVA, Blocks.AIR, Blocks.NETHER_PORTAL))
            assertFalse(ShoreWaterfall.flame(other.getDefaultState()));
    }

    private static ShoreSite orientation(Direction lake) {
        return new ShoreSite(BlockPos.ORIGIN, lake.rotateYCounterclockwise(), lake);
    }

    @Test void aCompletedTowerDoesNotLeaveTheRearFaceHiddenBehindTheStep() {
        for (Direction side : Direction.Type.HORIZONTAL) {
            var fall = new ShoreWaterfall(orientation(side));
            var approach = new ShoreWaterfall.Approach();
            var target = fall.rearCurb();
            var floor = Vec3d.ofBottomCenter(target).add(0, -.01, 0);
            var low = Vec3d.ofBottomCenter(fall.pad()).add(0, 1.27, 0);
            var high = Vec3d.ofBottomCenter(fall.step().up()).add(0, 1.27, 0);
            assertTrue(new Box(fall.step()).raycast(low, floor).isPresent());
            assertTrue(new Box(fall.step()).raycast(high, floor).isEmpty());
            assertTrue(high.distanceTo(floor) < 4.35);
            assertFalse(approach.needsStep(fall, fall.tower().up(), true, 1));
            assertTrue(approach.needsStep(fall, target, false, 32));
            assertTrue(approach.needsStep(fall, target, true, 39));
            assertFalse(approach.expired(151));
            assertTrue(approach.expired(152));
            approach.clear();
            assertFalse(approach.needsStep(fall, target, true, 1));
            assertTrue(approach.needsStep(fall, fall.tower().up(3), true, 8));
        }
    }

    @Test void buildFromTheVisibleEndAndHoldTheWorkingAngleUntilContactChanges() {
        for (Direction side : Direction.Type.HORIZONTAL) {
            cells.clear();
            var fall = new ShoreWaterfall(orientation(side));
            var approach = new ShoreWaterfall.Approach();
            var towerBase = fall.tower().up();
            var step = fall.step();
            assertEquals(step, fall.nextSupport(approach, this::read, p -> p.equals(step) ? 1 : 50));
            assertEquals(towerBase, fall.nextSupport(approach, this::read, p -> p.equals(towerBase) ? 0 : 25));
            approach.needsStep(fall, step, true, 10);
            assertEquals(step, fall.nextSupport(approach, this::read, p -> p.equals(towerBase) ? 0 : 25));
            set(step, Blocks.TUFF);
            assertEquals(towerBase, fall.nextSupport(approach, this::read, p -> p.equals(towerBase) ? 0 : 25));
            var pending = new HashSet<>(fall.supports());
            pending.remove(step);
            pending.remove(fall.arm());
            for (int tick = 20; !pending.isEmpty(); tick++) {
                var next = fall.nextSupport(approach, this::read, p -> -p.getY());
                assertNotNull(next);
                assertTrue(pending.remove(next));
                if (next.equals(fall.rearCurb())) assertFalse(pending.contains(fall.tower().up(3)));
                if (next.equals(fall.baffle())) assertFalse(pending.contains(fall.rearCurb().up()));
                if (next.getY() > 1 && !next.equals(fall.baffle())) assertFalse(pending.contains(next.down()));
                approach.needsStep(fall, next, true, tick);
                set(next, Blocks.COBBLESTONE);
            }
            assertNull(fall.nextSupport(approach, this::read, p -> 0));
        }
    }

    @Test void sourceRemainsReachableFromEitherCooledTreadAfterTheLintelSets() {
        for (Direction side : Direction.Type.HORIZONTAL) {
            var site = orientation(side);
            var fall = new ShoreWaterfall(site);
            var aim = fall.reclaimAim();
            for (var pad : List.of(fall.pad(), fall.alternate())) {
                var eye = Vec3d.ofBottomCenter(pad).add(0, 1.27, 0);
                assertTrue(eye.distanceTo(aim) < 4.35);
                assertTrue(new Box(fall.source()).raycast(eye, aim).isPresent());
                for (var block : site.allFrameCells()) assertTrue(new Box(block).raycast(eye, aim).isEmpty());
                assertTrue(new Box(site.a2().up(3)).raycast(eye, Vec3d.ofCenter(fall.source())).isPresent());
            }
        }
    }

    @Test void onlyAnEnclosedBasinCanUseLavaAsTheDestinationOfTheFirstWater() {
        for (Direction side : Direction.Type.HORIZONTAL) {
            var site = orientation(side);
            var fall = new ShoreWaterfall(site);
            cells.clear();
            for (var base : List.of(site.a0(), site.a1(), site.a2(), site.a3())) {
                set(base, Blocks.LAVA);
                set(base.offset(side), Blocks.LAVA);
                set(base.offset(site.shore()), Blocks.STONE);
            }
            var boundary = new PortalContainment(site, false, this::read);
            assertFalse(boundary.canWater(Stage.WET_BASE, site.a1()));
            set(fall.plug(), Blocks.COBBLESTONE);
            assertTrue(boundary.canWater(Stage.WET_BASE, site.a1()));
            assertFalse(boundary.canWater(Stage.WET_BASE, site.a0()));
            set(site.a2().down(), Blocks.LAVA);
            assertFalse(boundary.canWater(Stage.WET_BASE, site.a1()));
            set(site.a2().down(), Blocks.STONE);
            set(site.a1(), Blocks.WATER);
            set(site.a0(), Blocks.OBSIDIAN);
            assertFalse(boundary.canCut(Stage.OPEN_DIVIDER, fall.plug(), site.a1()));
            set(site.a1().offset(side), Blocks.OBSIDIAN);
            assertTrue(boundary.canCut(Stage.OPEN_DIVIDER, fall.plug(), site.a1()));
            assertFalse(boundary.canCut(Stage.OPEN_DIVIDER, fall.plug(), null));
            set(site.a2().down(2), Blocks.AIR);
            assertFalse(boundary.canCut(Stage.OPEN_DIVIDER, fall.plug(), site.a1()));
        }
    }

    @Test void oneSourceAndSixConnectedContactsWithARealCoolingCheckAtEachPour() {
        for (Direction side : Direction.Type.HORIZONTAL) {
            var site = orientation(side);
            var fall = new ShoreWaterfall(site);
            cells.clear();
            for (var p : List.of(site.a0(), site.a3(), site.a1().down(), site.a2().down(),
                    fall.pad().down(), fall.alternate().down())) set(p, Blocks.OBSIDIAN);
            for (int i = 0; i < 4; i++) {
                set(site.foot0().offset(site.along(), i).offset(site.shore()), Blocks.STONE);
            }
            set(fall.channel().offset(site.shore()).down(), Blocks.STONE);
            for (BlockPos p : fall.supports()) {
                assertFalse(site.isFrameOrInterior(p));
                boolean attached = false;
                for (Direction d : Direction.values()) if (read(p.offset(d)).blocksMovement()) attached = true;
                assertTrue(attached);
                set(p, Blocks.COBBLESTONE);
            }
            assertEquals(ShoreWaterfall.GUIDE_BLOCKS, fall.supports().size());
            var outlet = fall.channel().offset(site.shore());
            assertEquals(outlet.up(), fall.baffle());
            assertEquals(outlet.offset(site.backAlong()), fall.rearCurb());
            var boundary = new PortalContainment(site, false, this::read);
            assertTrue(boundary.canWater(Stage.FEED_WATERFALL, fall.source()));
            set(fall.rearCurb(), Blocks.AIR);
            assertFalse(boundary.canWater(Stage.FEED_WATERFALL, fall.source()));
            set(fall.rearCurb(), Blocks.COBBLESTONE);
            set(fall.baffle(), Blocks.AIR);
            assertFalse(boundary.canWater(Stage.FEED_WATERFALL, fall.source()));
            set(fall.baffle(), Blocks.COBBLESTONE);
            assertFalse(boundary.canWater(Stage.FEED_WATERFALL, site.a3().up(3)));
            set(fall.channel().offset(site.shore()), Blocks.DIRT);
            assertFalse(boundary.canWater(Stage.FEED_WATERFALL, fall.source()));
            set(fall.channel().offset(site.shore()), Blocks.AIR);
            set(fall.source(), Blocks.WATER);
            var placed = new HashSet<BlockPos>();
            var targets = new HashSet<>(site.pouredCells());
            targets.remove(site.a1().down());
            targets.remove(site.a2().down());
            assertEquals(targets, new HashSet<>(fall.upper()));
            var left = site.a0().up();
            var right = site.a3().up();
            var splash = Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 4);
            assertFalse(boundary.canPour(left, fall.source()));
            assertFalse(boundary.canPour(right, fall.source()));
            cells.put(left.offset(site.along()), splash);
            cells.put(right.offset(site.backAlong()), splash);
            assertEquals(left, fall.select(placed, null, this::read, p -> p.equals(left) ? 0 : 1));
            assertEquals(right, fall.select(placed, null, this::read, p -> p.equals(right) ? 0 : 1));
            assertEquals(left, fall.select(placed, left, this::read, p -> p.equals(right) ? 0 : 1));
            assertEquals(right, fall.select(placed, left, this::read,
                p -> p.equals(right) ? 0 : Double.POSITIVE_INFINITY));
            set(left.offset(site.along()), Blocks.AIR);
            assertEquals(right, fall.select(placed, left, this::read, p -> p.equals(right) ? 0 : 1));
            while (placed.size() < targets.size()) {
                for (BlockPos cell : targets) {
                    if (placed.contains(cell) || cell.getManhattanDistance(fall.source()) == 1) continue;
                    var coolant = cell.offset(cell.getY() == 3 ? site.shore()
                        : cell.down(cell.getY()).equals(site.a0()) ? site.along() : site.backAlong());
                    cells.put(coolant, splash);
                }
                BlockPos p = fall.select(placed, null, this::read, cell -> cell.getSquaredDistance(fall.pad()));
                assertNotNull(p);
                assertTrue(targets.contains(p));
                assertTrue(java.util.Arrays.stream(Direction.values()).anyMatch(face ->
                    read(p.offset(face)).blocksMovement()));
                if (p.getManhattanDistance(fall.source()) != 1) {
                    var coolant = p.offset(p.getY() == 3 ? site.shore()
                        : p.down(p.getY()).equals(site.a0()) ? site.along() : site.backAlong());
                    assertTrue(boundary.canPour(p, fall.source()));
                    set(coolant, Blocks.AIR);
                } else assertTrue(boundary.canPour(p, fall.source()));
                set(p, Blocks.OBSIDIAN);
                assertTrue(placed.add(p));
            }
            assertEquals(targets, placed);
            assertNull(fall.select(placed, null, this::read, p -> 0));
            assertTrue(fall.canStand(fall.pad(), this::read));
            set(fall.pad().down(), Blocks.MAGMA_BLOCK);
            assertFalse(fall.canStand(fall.pad(), this::read));
        }
    }

    @Test void aRestoredLightOnThePaidAlternateTreadNeedsANewWitnessAndIntactSupport() {
        for (Direction side : Direction.Type.HORIZONTAL) {
            cells.clear();
            var site = orientation(side);
            var fall = new ShoreWaterfall(site);
            for (var p : List.of(site.a0(), site.a3(), site.a1().down(), site.a2().down(),
                    fall.pad().down(), fall.alternate().down())) set(p, Blocks.OBSIDIAN);
            for (int i = 0; i < 4; i++) set(site.foot0().offset(site.along(), i).offset(site.shore()), Blocks.STONE);
            set(fall.channel().offset(site.shore()).down(), Blocks.STONE);
            for (var p : fall.supports()) set(p, Blocks.COBBLESTONE);
            var obstruction = fall.alternate();
            var opening = new PortalOpening();
            opening.begin(new PortalOpening.Step(fall.pad(), obstruction, true), 1);
            opening.removingLight();
            assertTrue(opening.awaitingLight());
            assertFalse(opening.cleared(4, true));
            assertFalse(opening.cleared(5, true));
            set(obstruction, Blocks.TORCH);
            assertFalse(opening.cleared(6, false));
            assertFalse(fall.openChannel(this::read));
            assertEquals(obstruction, fall.blockedTread(this::read));
            assertFalse(fall.canClearLight(obstruction, Blocks.AIR.getDefaultState(), this::read));
            assertFalse(fall.canClearLight(obstruction, null, this::read));
            assertTrue(fall.canClearLight(obstruction, read(obstruction), this::read));
            assertFalse(fall.canClearLight(fall.pad(), read(obstruction), this::read));
            set(obstruction.down(), Blocks.AIR);
            assertFalse(fall.canClearLight(obstruction, read(obstruction), this::read));
            set(obstruction.down(), Blocks.OBSIDIAN);
            for (var bad : List.of(Blocks.LAVA, Blocks.WATER, Blocks.CHEST, Blocks.STONE, Blocks.OBSIDIAN)) {
                set(obstruction, bad);
                assertFalse(fall.canClearLight(obstruction, read(obstruction), this::read));
            }
            set(obstruction, Blocks.AIR);
            assertFalse(opening.cleared(7, true));
            assertFalse(opening.cleared(9, true), "a gap in observations breaks confirmation");
            assertFalse(opening.cleared(10, true));
            assertTrue(opening.cleared(11, true));
            assertTrue(fall.openChannel(this::read));
            assertTrue(fall.ready(this::read));
        }
    }
}
