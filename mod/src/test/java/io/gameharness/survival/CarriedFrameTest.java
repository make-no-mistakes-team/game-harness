package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.PortalCaster.ShoreSite;
import io.gameharness.survival.PortalWorksite.Method;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class CarriedFrameTest {
    private static final ShoreSite SITE = new ShoreSite(BlockPos.ORIGIN, Direction.EAST, Direction.SOUTH);

    private static final class Pad implements PortalCaster.CellProbe {
        final Set<BlockPos> solid = new HashSet<>();
        final Set<BlockPos> paid = new HashSet<>();
        final Set<BlockPos> gaps = new HashSet<>();
        final CarriedFrame actor = new CarriedFrame();

        @Override public boolean isStillLava(BlockPos p) { return false; }
        @Override public boolean isSolid(BlockPos p) {
            return paid.contains(p) || solid.contains(p) || p.getY() < 0 && !gaps.contains(p);
        }
        @Override public boolean isPassableAir(BlockPos p) { return !isSolid(p); }
        @Override public boolean isClearableDryBlock(BlockPos p) { return isSolid(p); }

        void build(PortalWorksite work) {
            var site = work.site();
            var feet = work.dock();
            gaps.addAll(List.of(site.a1().down(), site.a2().down()));
            int budget = CarriedFrame.remaining(work, this, paid);
            int supports = 0;
            for (int tick = 0; tick < 50 && paid.size() < 10; tick++) {
                var eye = Vec3d.ofBottomCenter(feet).add(0, 1.27, 0);
                var body = Box.of(eye.add(0, -.5, 0), .6, 1.5, .6);
                actor.changed(paid.size() + supports);
                var access = CarriedFrame.access(work, this, paid);
                assertNotNull(access);
                assertEquals(access.cost(), access.missing().size());
                var goal = actor.choose(this, site, paid, access, feet, body, eye,
                    Vec3d.of(site.inward().getVector()), tick, p -> CarriedFrame.face(this, eye, p));
                assertNotNull(goal, "paid " + paid + " supports " + solid);
                if (!feet.equals(goal.stand())) {
                    assertTrue(PortalWorksite.walks(this, feet, 6).containsKey(goal.stand()));
                    feet = goal.stand();
                    continue;
                }
                var p = goal.target();
                assertNotNull(CarriedFrame.face(this, eye, p));
                assertFalse(body.intersects(new Box(p)));
                assertFalse(isSolid(p));
                assertFalse(site.interiorCells().contains(p));
                if (site.isFrameOrInterior(p)) assertTrue(paid.add(p));
                else {
                    assertTrue(solid.add(p));
                    assertTrue(++supports <= budget);
                }
            }
            assertEquals(Set.copyOf(site.allFrameCells()), paid);
            assertEquals(0, CarriedFrame.remaining(work, this, paid));
        }
    }

    @Test void allOrientationsUseOnlyReachableFacesAndLeaveTheOpeningClear() {
        for (Direction side : Direction.Type.HORIZONTAL) {
            var pad = new Pad();
            var site = new ShoreSite(BlockPos.ORIGIN, side.rotateYCounterclockwise(), side);
            pad.build(PortalWorksite.dry(pad, site, Method.FRAME));
        }
    }

    @Test void intactPartialCastWithRaisedGroundAndGuidePaysOnlyForRemainingCells() {
        for (Method method : List.of(Method.SHORE, Method.MOLD)) {
            var pad = new Pad();
            for (int x = -2; x <= 6; x++) for (int z = -4; z <= 4; z++) {
                if (z != 0) pad.solid.add(new BlockPos(x, 0, z));
            }
            var original = new PortalWorksite(SITE, method, List.of(), List.of(SITE.waterFoot0()), 11);
            var work = original.asFrame();
            assertEquals(original.dock(), work.dock());
            assertEquals(original.site(), work.site());
            pad.paid.addAll(List.of(SITE.a0(), SITE.a3(), SITE.a1().down(), SITE.a2().down(), SITE.a3().up()));
            pad.solid.add(SITE.a3().up(3));
            assertEquals(0, CarriedFrame.remaining(work, pad, pad.paid));
            pad.build(work);
        }
    }

    @Test void losingTheOnlyHighSupportRaisesThePriceAndAReplacementOnEitherSideWorks() {
        var pad = new Pad();
        var work = PortalWorksite.dry(pad, SITE, Method.FRAME);
        assertEquals(4, CarriedFrame.remaining(work, pad, pad.paid));
        pad.solid.add(SITE.a3().north());
        pad.solid.add(SITE.a3().north(2));
        pad.solid.add(SITE.a3().north().up());
        assertEquals(1, CarriedFrame.remaining(work, pad, pad.paid));
        pad.solid.remove(SITE.a3().north().up());
        assertEquals(2, CarriedFrame.remaining(work, pad, pad.paid));
        pad.solid.add(SITE.a0().up(3));
        assertEquals(0, CarriedFrame.remaining(work, pad, pad.paid));
        pad.build(work);
    }

    @Test void aimAndBodyChooseBetweenEquivalentTargetsWithoutCreditingARejectedClick() {
        var pad = new Pad();
        var access = CarriedFrame.access(SITE, pad, pad.paid, false);
        var feet = SITE.a1().north(2);
        var eye = Vec3d.ofBottomCenter(feet).add(0, 1.27, 0);
        var body = Box.of(eye.add(0, -.5, 0), .6, 1.5, .6);
        for (var wanted : List.of(SITE.a0(), SITE.a3())) {
            pad.actor.clear();
            var look = Vec3d.ofBottomCenter(wanted).subtract(eye).normalize();
            var first = pad.actor.choose(pad, SITE, pad.paid, access, feet, body, eye, look, 0,
                p -> SITE.passiveCells().contains(p) ? Vec3d.ofBottomCenter(p) : null);
            assertEquals(wanted, first.target());
            var alternate = pad.actor.choose(pad, SITE, pad.paid, access, feet, body, eye, look, 90,
                p -> SITE.passiveCells().contains(p) ? Vec3d.ofBottomCenter(p) : null);
            assertNotEquals(wanted, alternate.target());
            assertTrue(pad.paid.isEmpty());
            pad.actor.clear();
            var obstructed = pad.actor.choose(pad, SITE, pad.paid, access, feet, new Box(wanted), eye, look, 0,
                p -> SITE.passiveCells().contains(p) ? Vec3d.ofBottomCenter(p) : null);
            assertNotEquals(wanted, obstructed.target());
        }
    }

    @Test void aCompletedGuideMustLeaveAReachableReturnAndAnIgnitionAngleAfterChangingMethods() {
        for (Direction side : Direction.Type.HORIZONTAL) {
            var bank = new Pad();
            var site = new ShoreSite(BlockPos.ORIGIN, side.rotateYCounterclockwise(), side);
            var work = new PortalWorksite(site, Method.SHORE, List.of(), site.bankFillCells(), 10);
            var fall = new ShoreWaterfall(site);
            bank.solid.addAll(fall.supports());
            bank.solid.addAll(work.fill());
            bank.solid.add(fall.pad().down());
            bank.solid.add(fall.alternate().down());
            bank.paid.addAll(List.of(site.a1().down(), site.a2().down(), site.a0(), site.a3(), site.a3().up()));
            var exits = PortalWorksite.walks(bank, fall.pad(), 10);
            assertFalse(exits.containsKey(fall.baffle().down()));
            assertTrue(exits.containsKey(work.dock()), "the return cannot be under the baffle");
            var converted = work.asFrame();
            assertEquals(work.dock(), converted.dock());
            bank.paid.addAll(site.allFrameCells());
            for (var start : List.of(fall.step().up(), fall.baffle().up(), converted.dock())) {
                var ignition = CarriedFrame.ignition(converted, bank, start);
                var airborne = start.up();
                assertEquals(ignition, CarriedFrame.ignition(converted, bank, airborne, ignition));
                assertTrue(PortalWorksite.walks(bank, start, 10).containsKey(ignition));
                assertFalse(site.isFrameOrInterior(ignition));
                var eye = Vec3d.ofBottomCenter(ignition).add(0, 1.27, 0);
                assertTrue(CarriedFrame.face(bank, eye, site.a2()) != null || CarriedFrame.face(bank, eye, site.a1()) != null,
                    "the last placement may leave the player on top of the guide");
            }
        }
    }

    @Test void ignitionFindsTheOpenLowerFaceFromEitherApproach() {
        var pad = new Pad();
        var work = PortalWorksite.dry(pad, SITE, Method.FRAME);
        pad.paid.addAll(SITE.allFrameCells());
        for (var side : List.of(SITE.inward(), SITE.shore())) {
            var approach = SITE.a2().offset(side);
            assertEquals(approach, CarriedFrame.ignition(work, pad, approach.offset(side)));
            pad.solid.add(approach);
            assertEquals(approach.up(), CarriedFrame.ignition(work, pad, approach.up()));
        }
    }

    @Test void lostNotchIsRepricedOnlyWhileItsFloorStillSupportsRepair() {
        var pad = new Pad();
        var notch = SITE.a3().north().down();
        pad.gaps.add(notch);
        var work = PortalWorksite.dry(pad, SITE, Method.FRAME);
        assertEquals(5, work.supports());
        assertTrue(CarriedFrame.access(work, pad, pad.paid).missing().contains(notch));
        pad.solid.add(notch);
        assertEquals(4, CarriedFrame.remaining(work, pad, pad.paid));
        pad.solid.remove(notch);
        assertEquals(5, CarriedFrame.remaining(work, pad, pad.paid));
        pad.gaps.add(notch.down());
        assertEquals(-1, CarriedFrame.remaining(work, pad, pad.paid));
    }
}
