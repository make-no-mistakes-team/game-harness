package io.gameharness.survival;

import static net.minecraft.block.enums.DoubleBlockHalf.LOWER;
import static net.minecraft.block.enums.DoubleBlockHalf.UPPER;
import static net.minecraft.state.property.Properties.DOUBLE_BLOCK_HALF;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.entity.EntityPose;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class PlantClearanceTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos top = new BlockPos(-8, 65, 12);
    private final BlockPos floor = top.down(2).west(2);
    private final Box body = new Box(floor.up());
    private final HashMap<BlockPos, BlockState> seen = new HashMap<>();
    private final HashMap<BlockPos, BlockState> live = new HashMap<>();

    private void plant(BlockPos top, Block block) {
        seen.put(top, block.getDefaultState().with(DOUBLE_BLOCK_HALF, UPPER));
        seen.put(top.down(), block.getDefaultState().with(DOUBLE_BLOCK_HALF, LOWER));
        seen.put(top.up(), Blocks.AIR.getDefaultState());
        seen.put(top.down(2), Blocks.GRASS_BLOCK.getDefaultState());
        live.putAll(seen);
    }

    private boolean ready(PlacementClearance.Cover cover) {
        return cover.safeToBreak(seen::get, live::get, floor, body, p -> false, p -> true);
    }

    @Test void eitherNamedHalfSelectsItsOwnPlantAndPrefersAReachableContactWithoutWalking() {
        for (var plant : List.of(Blocks.TALL_GRASS, Blocks.LARGE_FERN)) {
            plant(top, plant);
            for (var at : List.of(top, top.down())) {
                var name = plant == Blocks.TALL_GRASS ? "tall_grass" : "large_fern";
                var order = new TaskRunner.Task("clear", TaskRunner.TaskKind.CLEAR_BLOCK, name, 1, at, true, "model");
                assertEquals("cut", TaskPolicy.clearance(order, seen.get(at), true));
                assertEquals("checking", TaskPolicy.clearance(order, seen.get(at), false));
                assertTrue(Perception.isPassable(seen.get(at)), "passage cuts would reject this plant");
                assertFalse(PlacementClearance.removable(seen.get(at)), "a single half is insufficient");
                assertTrue(PlacementClearance.candidate(at, seen.get(at)));
                assertFalse(PlacementClearance.replaceDirectly(at, seen.get(at), false, () -> false));
                assertFalse(PlacementClearance.replaceDirectly(at, seen.get(at), true, () -> true));
                var cover = PlacementClearance.Cover.observed(at, seen::get);
                assertNotNull(cover);
                assertTrue(ready(cover));
                var angles = new PortalOpening();
                var direct = cover.direct(angles, floor.up(), p -> true);
                assertEquals(at, direct.target());
                assertEquals(floor.up(), direct.stand());
                angles.begin(direct, 1);
                angles.finish(false);
                var alternate = cover.direct(angles, floor.up(), p -> true);
                assertEquals(cover.other(), alternate.target());
                assertEquals(floor.up(), alternate.stand());
                assertNull(cover.direct(angles, floor.up(), p -> p.equals(at)));
            }
        }
    }

    @Test void onlyAnActualPlacementCanBypassAnUnnecessarySinglePlantCut() {
        var grass = Blocks.SHORT_GRASS.getDefaultState();
        assertTrue(PlacementClearance.replaceDirectly(top, grass, false, () -> true));
        assertFalse(PlacementClearance.replaceDirectly(top, grass, false, () -> false));
        assertFalse(PlacementClearance.replaceDirectly(top, grass, true, () -> true));
        assertTrue(PlacementClearance.removable(Blocks.DANDELION.getDefaultState()));
        assertFalse(PlacementClearance.removable(Blocks.WITHER_ROSE.getDefaultState()));
        assertFalse(PlacementClearance.removable(Blocks.WHEAT.getDefaultState()));
    }

    @Test void aScreenedPlantCanUseAnAdjacentDryAngleWithoutWalkingIntoItsOtherHalf() {
        plant(top, Blocks.LARGE_FERN);
        var feet = top.down().west(2);
        for (var p : List.of(feet, feet.east(), feet.east().north())) {
            seen.put(p.down(), Blocks.DIRT.getDefaultState());
            seen.put(p, Blocks.AIR.getDefaultState());
            seen.put(p.up(), Blocks.AIR.getDefaultState());
        }
        var sight = new Perception(null, false);
        seen.forEach((p, state) -> sight.recordObserved(p, state, false));
        var probe = PortalCaster.observedProbe(sight);
        var cover = PlacementClearance.Cover.observed(top, sight::getObserved);
        var paths = cover.approaches(probe, feet);
        assertFalse(paths.containsKey(top.down()));
        var search = new PortalOpening();
        assertNull(cover.direct(search, feet, p -> false));
        var step = search.nonSupportingContact(probe, paths, top);
        assertNotNull(step);
        assertEquals(feet.east(), step.stand());
        var route = PortalWorksite.path(paths, step.stand());
        assertTrue(route.complete());
        assertEquals(1, route.steps().size());
        assertTrue(route.steps().getFirst().toBreak().isEmpty());
    }

    @Test void oneHalfCannotAuthorizeACutThroughAStaleOrDifferentOccupant() {
        plant(top, Blocks.TALL_GRASS);
        var cover = PlacementClearance.Cover.observed(top, seen::get);
        seen.remove(top.down());
        assertNull(PlacementClearance.Cover.observed(top, seen::get));
        assertFalse(ready(cover));
        for (var wrong : List.of(Blocks.AIR.getDefaultState(), Blocks.LARGE_FERN.getDefaultState(),
                seen.get(top), Blocks.OBSIDIAN.getDefaultState(), Blocks.DIRT.getDefaultState(),
                Blocks.OAK_DOOR.getDefaultState(), Blocks.WATER.getDefaultState(), Blocks.LAVA.getDefaultState())) {
            seen.put(top.down(), wrong);
            assertNull(PlacementClearance.Cover.observed(top, seen::get));
            assertFalse(ready(cover));
        }
        plant(top, Blocks.TALL_GRASS);
        live.put(top.down(), Blocks.OBSIDIAN.getDefaultState());
        assertFalse(ready(cover));
        for (var block : List.of(Blocks.OAK_DOOR, Blocks.IRON_DOOR, Blocks.SUNFLOWER, Blocks.TALL_SEAGRASS)) {
            plant(top, block);
            assertNull(PlacementClearance.Cover.observed(top, seen::get));
        }
    }

    @Test void aGuardedOrFluidExposedCompanionBlocksBothContacts() {
        plant(top, Blocks.TALL_GRASS);
        var cover = PlacementClearance.Cover.observed(top, seen::get);
        for (var half : List.of(top, top.down())) {
            assertFalse(cover.safeToBreak(seen::get, live::get, floor, body, p -> false, p -> !p.equals(half)));
            assertFalse(cover.safeToBreak(seen::get, live::get, floor, body, half::equals, p -> true));
            assertFalse(cover.safeToBreak(seen::get, live::get, half, body, p -> false, p -> true));
            assertFalse(cover.safeToBreak(seen::get, live::get, floor, new Box(half), p -> false, p -> true));
        }
        live.put(top.up(), Blocks.GRAVEL.getDefaultState());
        assertFalse(ready(cover));
        live.put(top.up(), Blocks.WATER.getDefaultState());
        assertFalse(ready(cover));
    }

    @Test void aChangingHalfOrRayCannotTransferAHeldSwingToThePaidSupport() {
        plant(top, Blocks.TALL_GRASS);
        var cover = PlacementClearance.Cover.observed(top, seen::get);
        var stance = Vec3d.ofBottomCenter(floor.up());
        var eye = stance.add(0, 1.27, 0);
        var shape = seen.get(top).getOutlineShape(EmptyBlockView.INSTANCE, top);
        // Tall grass uses the ordinary full face ray. The inset-outline
        // fallback in Motor is reserved for shapes such as torches.
        var ray = shape.raycast(eye, Vec3d.ofCenter(top), top);
        assertNotNull(ray);
        var behind = new BlockHitResult(Vec3d.ofCenter(top.east()), Direction.WEST, top.east(), false);
        var hand = new ItemStack(Items.DIRT);
        var support = new HeldMining.Support(floor, Blocks.STONE.getDefaultState());
        var key = new HeldMining.Binding();
        for (int tick = 0; tick <= 2; ++tick) {
            key.beginTick(tick);
            key.request(new HeldMining(tick, null, null, top, seen.get(top), stance, EntityPose.CROUCHING, true,
                support, 3, hand, HeldMining.Purpose.ORDINARY, () -> ready(cover)));
            var fresh = tick == 0 ? behind : ray;
            if (tick == 1) live.put(top.down(), Blocks.DIRT.getDefaultState());
            if (tick == 2) live.put(top.down(), seen.get(top.down()));
            assertEquals(tick == 2, key.consume(true, cut -> cut.ready(ray, fresh, eye, Motor.REACH,
                stance, EntityPose.CROUCHING, true, support, 3, hand)));
            assertFalse(key.confirm(tick, null, null, top.east(), Blocks.DIRT.getDefaultState()));
            assertEquals(tick == 2, key.confirm(tick, null, null, top, seen.get(top)));
        }
    }

    @Test void afterAPlantRollbackReconfirmBothCellsAndPlaceTheBaffleOnTheExistingGuide() {
        for (var side : Direction.Type.HORIZONTAL) {
            var site = new PortalCaster.ShoreSite(BlockPos.ORIGIN, side.rotateYCounterclockwise(), side);
            var guide = new ShoreWaterfall(site);
            var baffle = guide.baffle();
            var material = Blocks.DIRT.getDefaultState();
            var air = Blocks.AIR.getDefaultState();
            seen.clear();
            for (var p : guide.supports()) seen.put(p, material);
            plant(baffle, Blocks.TALL_GRASS);
            var approach = new ShoreWaterfall.Approach();
            assertEquals(baffle, guide.nextSupport(approach, live::get, p -> 0));
            var cover = PlacementClearance.Cover.observed(baffle, seen::get);
            var opening = new PortalOpening();
            seen.put(baffle, air);
            live.put(baffle, air);
            assertFalse(cover.clear(seen::get, live::get));
            live.put(baffle.down(), air);
            assertFalse(cover.clear(seen::get, live::get));
            seen.put(baffle.down(), air);
            assertFalse(opening.cleared(1, cover.clear(seen::get, live::get)));
            live.put(baffle, cover.state());
            assertFalse(opening.cleared(2, cover.clear(seen::get, live::get)));
            live.put(baffle, air);
            for (int tick = 3; tick <= 5; ++tick)
                assertEquals(tick == 5, opening.cleared(tick, cover.clear(seen::get, live::get)));
            var sight = new Perception(null, false);
            seen.forEach((p, state) -> sight.recordObserved(p, state, false));
            var eye = Vec3d.ofBottomCenter(guide.pad()).add(0, 1.27, 0);
            var aim = CarriedFrame.face(PortalCaster.observedProbe(sight), eye, baffle);
            assertNotNull(aim);
            var support = guide.rearCurb().up();
            var ray = material.getOutlineShape(EmptyBlockView.INSTANCE, support)
                .raycast(eye, eye.lerp(aim, 1.03), support);
            assertNotNull(ray);
            assertEquals(baffle, support.offset(ray.getSide()));
            assertNotNull(Motor.readyPlacement(ray, support, site.along(), 0, false));
            assertNull(Motor.readyPlacement(ray, support, site.along(), 1, false));
            assertNotNull(cover.state().getOutlineShape(EmptyBlockView.INSTANCE, baffle).raycast(eye, aim, baffle),
                "before clearance the plant intercepted the placement ray");
            var receipt = new PortalGuide.Placement();
            for (int tick = 6; tick <= 8; ++tick)
                assertEquals(tick == 8, receipt.confirmed(tick, baffle, Items.DIRT, material, 3, 2));
            live.put(baffle, material);
            assertNull(guide.nextSupport(approach, live::get, p -> 0));
            assertEquals(material, live.get(guide.rearCurb().up()));
        }
    }
}
