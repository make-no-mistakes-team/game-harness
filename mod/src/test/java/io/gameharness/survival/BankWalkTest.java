package io.gameharness.survival;

import static io.gameharness.survival.ShoreExit.Cell.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

class BankWalkTest {
    private static final BlockPos HOME = new BlockPos(0, 64, 0), TREE = HOME.south(39).up(3);

    @Test void oneHandOnTheShoreThroughTwoBendsWhileTheOnlyTreeIsAcrossThePool() {
        var view = new ChannelSightTest.View(62);
        var walk = new BankWalk();
        Vec3d pos = Vec3d.ofBottomCenter(HOME);
        var camera = new CameraMotion();
        boolean around = false;
        int direction = 0;
        for (int tick = 1; tick <= 900; tick++) {
            BlockPos feet = BlockPos.ofFloored(pos);
            view.body(feet);
            assertNull(ChannelSwim.entry(feet, TREE, view));
            BlockPos next = walk.step(pos, TREE, tick, view);
            if (next == null) {
                assertTrue(feet.getSquaredDistance(TREE) <= 49, "lost the tree at " + feet + " on tick " + tick);
                assertTrue(around);
                return;
            }
            assertTrue(ShoreExit.dry(next, view));
            assertTrue(feet.getSquaredDistance(next) <= 1);
            if (direction == 0) direction = Integer.signum(next.getX());
            if (feet.getZ() == 0) assertTrue((next.getX() - feet.getX()) * direction >= 0);
            if (feet.getZ() > 0 && feet.getZ() < 36) {
                assertEquals(37 * direction, feet.getX());
                assertTrue(next.getZ() >= feet.getZ());
            }
            if (feet.getZ() == 36) {
                around = true;
                assertTrue((next.getX() - feet.getX()) * direction <= 0);
            }
            Vec3d eye = pos.add(0, 1.62, 0);
            walk.inspect(target -> view.look(eye, target));
            Vec3d delta = Vec3d.ofBottomCenter(next).subtract(pos);
            float yaw = (float) -view.yaw, pitch = (float) view.pitch;
            camera.observe(pos, yaw);
            camera.focusTravel(pos, yaw, walk.yaw(), 18, 5, tick, 939937L * tick);
            camera.aim(yaw, pitch, camera.travelYaw, camera.travelPitch, Motor.LookMode.NORMAL, true, tick, 991L * tick);
            for (int frame = 0; frame < 3; frame++) {
                camera.step(camera.yawError(yaw, camera.targetYaw), camera.targetPitch - pitch, 1.0 / 60);
                yaw += camera.yawStep;
                pitch += camera.pitchStep;
            }
            view.yaw = -yaw;
            view.pitch = pitch;
            if (tick == 41) assertTrue(Math.abs(view.yaw) > 60, "the camera should turn with the bank");
            pos = pos.add(delta.normalize().multiply(.19));
            if (tick == 80) tick += 40;
        }
        fail("never resumed the approach");
    }

    @Test void strafingWithShortTravelFocusStillNeedsVisibleWaterBeyondTheFirstEightSteps() {
        var view = new ChannelSightTest.View(62);
        var walk = new BankWalk();
        for (int i = 0; i <= 16; i++) {
            var feet = HOME.east(i);
            view.body(feet);
            var pos = Vec3d.ofBottomCenter(feet);
            var target = i < 10 ? TREE.east().up() : TREE;
            assertEquals(feet.east(), walk.step(pos, target, 11 + i * 5, view), "east " + i);
            // Keep the eye on the distant south bank. A one-block steering
            // correction need not turn the camera to face the direction of travel.
            walk.inspect(point -> view.look(pos.add(0, 1.62, 0), point));
        }
    }

    @Test void sightTheLowerTreadAlongTheBankBeforeUsingItAsAReturnRoute() {
        for (int offset : new int[]{4, 1, -1}) inspectLowerTread(offset);
    }

    private static void inspectLowerTread(int offset) {
        var low = HOME.east(offset).down();
        var view = new ChannelSightTest.View(62) {
            @Override ShoreExit.Cell terrain(BlockPos p) {
                if (p.equals(low)) return OPEN;
                return super.terrain(p);
            }
        };
        assertEquals(low, ChannelSwim.entry(HOME, TREE, view::terrain));
        var walk = new BankWalk();
        boolean inspected = false;
        Vec3d pos = Vec3d.ofBottomCenter(HOME);
        for (int tick = 1; tick < 50; tick++) {
            BlockPos feet = BlockPos.ofFloored(pos);
            view.body(feet);
            BlockPos launch = ChannelSwim.entry(feet, TREE, view);
            if (launch != null) {
                assertTrue(inspected);
                assertEquals(low, launch);
                assertTrue(ShoreExit.dry(launch, view));
                assertTrue(ShoreExit.breathable(launch.south().down(), view));
                return;
            }
            BlockPos next = walk.step(pos, TREE, tick, view);
            assertNotNull(next);
            if (Math.abs(offset) == 1) assertEquals(HOME, next, "check the adjacent dip before leaving");
            Vec3d eye = pos.add(0, 1.62, 0);
            walk.inspect(point -> view.look(eye, point));
            view.yaw = -walk.yaw();
            if (walk.inspection() != null) {
                assertEquals(feet, next);
                inspected = true;
                view.pitch += 10;
            } else {
                view.pitch = 18;
                pos = pos.add(.2, 0, 0);
            }
        }
        fail("did not find the lower return route");
    }

    @Test void aHiddenDipAuthorizesLookingOnlyAndAStillUnknownSupportHasABoundedFallback() {
        var terrain = new ChannelSightTest.View(62);
        var lower = HOME.east().down();
        var pos = Vec3d.ofBottomCenter(HOME);
        for (var support : new ShoreExit.Cell[]{BLOCKED, WATER}) {
            var walk = new BankWalk();
            for (int tick = 1; tick <= 19; tick++) {
                ShoreExit.Cell below = tick == 1 ? BLOCKED : support;
                var step = walk.step(pos, TREE, tick, p -> p.equals(lower) ? OPEN
                    : p.equals(lower.down()) ? below : terrain.terrain(p));
                if (tick == 19 || tick > 1 && support == WATER) {
                    assertEquals(HOME.west(), step);
                    assertNull(walk.inspection());
                    break;
                }
                assertEquals(HOME, step);
                assertNotNull(walk.inspection());
            }
        }
    }

    @Test void releaseAnUnproductiveBankAndRespectInterruptions() {
        var walk = new BankWalk();
        var pos = Vec3d.ofBottomCenter(HOME);
        ShoreExit.Probe terrain = new ChannelSightTest.View(62)::terrain;
        for (int t = 1; t <= 48; t++) assertEquals(HOME.east(), walk.step(pos, TREE, t, terrain));
        assertNull(walk.step(pos, TREE, 49, terrain));
        assertNull(walk.step(pos, TREE.up(), 50, terrain));
        assertFalse(walk.following(TREE));
        assertEquals(HOME.east(), walk.step(pos, TREE, 352, terrain));
        assertNull(walk.step(pos, HOME.north(40), 353, terrain));
        assertFalse(walk.following(TREE));
        ShoreExit.Probe unknown = p -> p.getZ() > 0 ? BLOCKED : terrain.at(p);
        assertNull(walk.step(pos, TREE, 354, unknown));
        assertFalse(walk.following(TREE));
        assertEquals(HOME.east(), walk.step(pos, TREE, 355, terrain));
        assertNull(walk.step(pos.add(0, 0, -6), TREE, 367, terrain));
        assertFalse(walk.following(TREE));
    }

    @Test void neverWalkIndefinitelyAlongAnUnbrokenCliff() {
        var walk = new BankWalk();
        ShoreExit.Probe wall = p -> p.getZ() <= 0 ? p.getY() < 64 ? SOLID : OPEN
            : p.getY() <= 62 ? WATER : OPEN;
        for (int i = 0; i <= 70; i++) {
            BlockPos feet = HOME.east(i);
            var step = walk.step(Vec3d.ofBottomCenter(feet), TREE, i * 5, wall);
            if (step == null) {
                assertTrue(i > 10);
                assertNull(walk.step(Vec3d.ofBottomCenter(feet), TREE, i * 5 + 1, wall));
                return;
            }
            assertEquals(feet.east(), step);
        }
        fail("unbounded departure from the goal");
    }
}
