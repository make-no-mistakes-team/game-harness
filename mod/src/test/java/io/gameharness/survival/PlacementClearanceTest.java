package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class PlacementClearanceTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void lowCurbCanClearItsNamedTorchWithoutSwingingAtTheRedstoneBehindIt() {
        for (Direction side : Direction.Type.HORIZONTAL) {
            var site = new PortalCaster.ShoreSite(BlockPos.ORIGIN, side.rotateYCounterclockwise(), side);
            var guide = new ShoreWaterfall(site);
            var torch = Blocks.TORCH.getDefaultState();
            var ore = Blocks.DEEPSLATE_REDSTONE_ORE.getDefaultState();
            var air = Blocks.AIR.getDefaultState();
            var cell = guide.rearCurb();
            var eye = Vec3d.ofBottomCenter(guide.step().up()).add(0, 1.27, 0)
                .add(Vec3d.of(side.getVector()).multiply(.1))
                .add(Vec3d.of(site.along().getVector()).multiply(.37));
            var shape = torch.getOutlineShape(EmptyBlockView.INSTANCE, cell);
            var aim = Motor.outlineAim(cell, eye, torch, point ->
                new Box(guide.step()).raycast(eye, point).isEmpty()
                    && shape.raycast(eye, point, cell) != null);
            assertNotNull(aim);
            assertTrue(PlacementClearance.safe(cell, torch, torch, guide.step(), air, false));
            assertFalse(PlacementClearance.safe(cell, torch, ore, guide.step(), air, false));
            assertFalse(PlacementClearance.safe(cell, ore, ore, guide.step(), air, false));
            assertFalse(PlacementClearance.safe(cell, torch, torch, cell, air, false));
            assertFalse(PlacementClearance.safe(cell, null, torch, guide.step(), air, false));
            assertTrue(PlacementClearance.describe(cell, torch).contains("torch"));
            assertTrue(PlacementClearance.describe(cell, torch).contains(cell.toShortString()));
        }
    }

    @Test void croppedGroundCoverAndLightsAreDifferentFromFluidOrProtectedAndLoadBearingCells() {
        for (var block : List.of(Blocks.TORCH, Blocks.WALL_TORCH, Blocks.SOUL_TORCH, Blocks.SHORT_GRASS,
                Blocks.FERN, Blocks.DEAD_BUSH)) {
            assertTrue(PlacementClearance.removable(block.getDefaultState()), block.toString());
        }
        for (var block : List.of(Blocks.STONE, Blocks.TUFF, Blocks.SCAFFOLDING, Blocks.AIR,
                Blocks.WATER, Blocks.LAVA, Blocks.FIRE, Blocks.POWDER_SNOW, Blocks.MAGMA_BLOCK,
                Blocks.CHEST, Blocks.CRAFTING_TABLE, Blocks.OAK_SIGN, Blocks.REDSTONE_TORCH,
                Blocks.OBSIDIAN, Blocks.GLOWSTONE, Blocks.OAK_PRESSURE_PLATE, Blocks.LEVER, Blocks.TALL_GRASS)) {
            assertFalse(PlacementClearance.removable(block.getDefaultState()), block.toString());
        }
        var torch = Blocks.TORCH.getDefaultState();
        assertFalse(PlacementClearance.safe(BlockPos.ORIGIN, torch, torch, BlockPos.ORIGIN.west(),
            Blocks.GRAVEL.getDefaultState(), false));
        assertFalse(PlacementClearance.safe(BlockPos.ORIGIN, torch, torch, BlockPos.ORIGIN.west(),
            Blocks.AIR.getDefaultState(), true));
    }

    @Test void anElevatedAlternativeIsPermittedForALightButNotForLoweringASolidBlock() {
        var sight = new Perception(null, false);
        var target = BlockPos.ORIGIN;
        var start = target.west(2).up();
        var step = start.east();
        for (var p : List.of(start, step)) {
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.down(), Blocks.TUFF.getDefaultState(), false);
        }
        sight.recordObserved(target, Blocks.TORCH.getDefaultState(), false);
        var probe = PortalCaster.observedProbe(sight);
        var walks = PortalWorksite.walks(probe, start, 3);
        var search = new PortalOpening();
        assertNull(search.next(probe, walks, List.of(target), true));
        var alternate = search.nonSupportingContact(probe, walks, target);
        assertNotNull(alternate);
        assertEquals(step, alternate.stand());
        assertEquals(target, alternate.target());
        search.begin(alternate, 10);
        search.walkFailed();
        assertNull(search.nonSupportingContact(probe, walks, target));
    }

    @Test void anUnchangedFailedSupportPreventsAdvertisingAnOtherwiseFundedPaidCast() {
        var site = new PortalCaster.ShoreSite(BlockPos.ORIGIN, Direction.EAST, Direction.SOUTH);
        var guide = new ShoreWaterfall(site);
        var work = new PortalWorksite(site, PortalWorksite.Method.MOLD, List.of(), List.of(), 7);
        var torch = Blocks.TORCH.getDefaultState();
        var position = guide.step().up();
        var cause = "cannot clear " + PlacementClearance.describe(guide.rearCurb(), torch);
        var barrier = new PlacementClearance.Barrier(guide.rearCurb(), torch, position, cause);
        var stock = new PortalSurvey.Stock(10, 0, 6, 1, 0, true, 80);
        var paid = new PortalSurvey.Progress(0, 4, 5, false, false, false);
        var pending = PortalSurvey.price(work, stock, PortalSupply.EMPTY, PortalCaster.ScanReport.EMPTY,
            paid, barrier.obstacle(position, torch)).quote();
        assertTrue(pending.inProgress());
        assertFalse(pending.ready());
        assertFalse(pending.validSite());
        assertTrue(PortalOptions.price(pending).get("reason").getAsString().contains(cause));
        assertEquals(cause, barrier.obstacle(position, null));
        assertEquals(cause, barrier.obstacle(position.east(15), torch));
        var repaired = PortalSurvey.price(work, stock, PortalSupply.EMPTY, PortalCaster.ScanReport.EMPTY,
            paid, barrier.obstacle(position, Blocks.COBBLESTONE.getDefaultState())).quote();
        assertTrue(repaired.ready());
        assertEquals(2, repaired.supports());
        assertNull(barrier.obstacle(position, Blocks.AIR.getDefaultState()));
        assertNull(barrier.obstacle(position.west(3), torch));
    }

    @Test void leaningOverTheAdjacentCellDoesNotMakeItsTorchLoadBearing() {
        var target = BlockPos.ORIGIN;
        var body = new Box(.2, 1, -.45, .8, 2.8, .15);
        assertTrue(PortalCaster.underfoot(body, target));
        assertTrue(PlacementClearance.outsideBody(target, target.north(), body));
        assertFalse(PlacementClearance.outsideBody(target, target, body));
        assertFalse(PlacementClearance.outsideBody(target, target.north(), body.offset(0, -.2, 0)));
    }

    @Test void anOccludedFaceGetsAPromptAlternativeAndAnAirborneSampleCannotSpendIt() {
        var fall = new ShoreWaterfall(new PortalCaster.ShoreSite(BlockPos.ORIGIN, Direction.EAST, Direction.SOUTH));
        var target = fall.baffle();
        var sight = new Perception(null, false);
        var probe = PortalCaster.observedProbe(sight);
        for (int x = -1; x <= 3; x++) for (int z = -4; z <= -2; z++) {
            var p = new BlockPos(x, 0, z);
            sight.recordObserved(p, Blocks.STONE.getDefaultState(), false);
            for (int y = 1; y <= 4; y++) sight.recordObserved(p.up(y), Blocks.AIR.getDefaultState(), false);
        }
        sight.recordObserved(fall.rearCurb(), Blocks.COBBLESTONE.getDefaultState(), false);
        sight.recordObserved(fall.rearCurb().up(), Blocks.COBBLESTONE.getDefaultState(), false);
        var from = fall.rearCurb().west();
        var reachable = from.east(2).north();
        var contact = new ShoreWaterfall.Approach();
        contact.needsStep(fall, target, false, 1);
        assertNull(contact.alternative(2, from, probe, p -> true));
        assertEquals(reachable, contact.alternative(9, from, probe, reachable::equals));
        contact.clear();
        contact.needsStep(fall, target, false, 1);
        assertNull(contact.alternative(49, from.up(), probe, p -> true));
        assertEquals(reachable, contact.alternative(50, from, probe, reachable::equals));
        assertTrue(contact.expired(121));
    }

    @Test void aLostContactTriesOneConnectedAlternativeAndKeepsTheOriginalDeadline() {
        var fall = new ShoreWaterfall(new PortalCaster.ShoreSite(BlockPos.ORIGIN, Direction.EAST, Direction.SOUTH));
        var target = fall.rearCurb();
        var sight = new Perception(null, false);
        var probe = PortalCaster.observedProbe(sight);
        for (int x = 0; x <= 3; x++) {
            var p = target.west(x);
            sight.recordObserved(p.down(), Blocks.TUFF.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
        var from = target.west(3);
        var contact = new ShoreWaterfall.Approach();
        contact.needsStep(fall, target, true, 3);
        assertNull(contact.alternative(18, from, probe, p -> true));
        var next = contact.alternative(55, from, probe, p -> p.equals(target.west()));
        assertEquals(target.west(), next);
        assertEquals(next, contact.alternative(64, next, probe, p -> true));
        assertTrue(contact.expired(123));
        contact.clear();
        sight.recordObserved(target.west(2).down(), Blocks.AIR.getDefaultState(), false);
        contact.needsStep(fall, target, true, 124);
        assertNull(contact.alternative(175, from, probe, p -> p.equals(target.west())));
    }

    @Test void anOccludedGuideFaceDoesNotCancelACompleteWalkToTheDockAfterSixTicks() {
        var fall = new ShoreWaterfall(new PortalCaster.ShoreSite(BlockPos.ORIGIN, Direction.EAST, Direction.SOUTH));
        var target = fall.site().a0().north().up();
        var dock = target.north();
        var from = dock.east(4).south(2);
        var sight = new Perception(null, false);
        for (int x = 0; x <= 4; x++) for (int z = -2; z <= 0; z++) {
            var p = new BlockPos(x, 1, z);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
        for (var p : List.of(fall.tower().up(), fall.tower().up(2), fall.step()))
            sight.recordObserved(p, Blocks.COBBLESTONE.getDefaultState(), false);
        var probe = PortalCaster.observedProbe(sight);
        var along = new Pathfinder().search(sight, null, from, PortalWorksite.dryApproach(sight, dock),
            new Pathfinder.Options(false, false, false, false, false, true, 1, 0));
        assertTrue(along.complete());
        var guide = new ShoreWaterfall.Approach();
        guide.needsStep(fall, target, false, 1);
        for (int tick = 2; tick < 40; ++tick) {
            assertNull(guide.alternative(tick, from, probe, dock, along, p -> true));
        }
        var partial = new Pathfinder.Plan(along.steps(), false, dock, false);
        assertNotNull(guide.alternative(41, from, probe, dock, partial, p -> true));
        assertTrue(guide.expired(121));
    }
}
