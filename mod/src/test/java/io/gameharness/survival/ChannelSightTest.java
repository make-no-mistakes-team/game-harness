package io.gameharness.survival;

import static io.gameharness.survival.ChannelSwim.Action.*;
import static io.gameharness.survival.ShoreExit.Cell.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

/** Flat source water and full stone cubes only. Simulate first-hit visibility,
 * not game physics. Feet motion and the dry landing must be supplied separately. */
class ChannelSightTest {
    private static final ChannelSwim.Condition WELL = new ChannelSwim.Condition(20, 20, 300, false, false);
    private static final BlockPos HOME = new BlockPos(0, 64, 0), TREE = HOME.south(39).up(3);

    static class View implements ShoreExit.Probe {
        final HashSet<BlockPos> seen = new HashSet<>();
        final int source;
        double yaw, pitch = 5;

        View(int source) {
            this.source = source;
            seen.add(TREE);
            seen.add(HOME.south(4).withY(source));
            seen.add(HOME.south(4).withY(source + 1));
            body(HOME);
        }

        void body(BlockPos feet) {
            for (BlockPos p : BlockPos.iterate(feet.add(-1, -1, -1), feet.add(1, 2, 1))) seen.add(p.toImmutable());
        }

        ShoreExit.Cell terrain(BlockPos p) {
            if (p.getX() == 0 && p.getZ() == 39 && p.getY() >= 64 && p.getY() <= 68) return SOLID;
            if (p.getZ() <= 0 || p.getZ() >= 36 || Math.abs(p.getX()) > 36) return p.getY() <= 63 ? SOLID : OPEN;
            return p.getY() <= source ? WATER : OPEN;
        }

        public ShoreExit.Cell at(BlockPos p) { return seen.contains(p) ? terrain(p) : BLOCKED; }

        void look(Vec3d eye, Vec3d target) {
            Vec3d delta = target.subtract(eye);
            double distance = delta.length();
            if (distance > 72 || Math.abs(Math.IEEEremainder(Math.toDegrees(Math.atan2(delta.x, delta.z)) - yaw, 360)) > 47
                    || Math.abs(-Math.toDegrees(Math.atan2(delta.y, Math.hypot(delta.x, delta.z))) - pitch) > 31) return;
            Vec3d u = delta.normalize();
            for (double d = .01; d < distance + 1; d += .01) {
                Vec3d point = eye.add(u.multiply(d));
                BlockPos p = BlockPos.ofFloored(point);
                if (terrain(p) == SOLID || terrain(p) == WATER && point.y <= source + 8.0 / 9) {
                    seen.add(p);
                    if (terrain(p) == WATER && p.getY() == source) seen.add(p.up());
                    if (d <= distance + .01) return;
                    break;
                }
            }
            BlockPos requested = BlockPos.ofFloored(target);
            if (terrain(requested) == OPEN) seen.add(requested);
        }
    }

    @Test void sparseSightAcrossAChannelRequiresAnObservedStepAndRealDryContact() {
        int level = 63;
        var view = new View(level);
        var crossing = new ChannelSwim();
        assertEquals(HOME, ChannelSwim.entry(HOME, TREE, view));
        assertTrue(crossing.begin(HOME, TREE, 1, WELL, view));
        double z = .5;
        boolean entered = false, landed = false;
        for (int tick = 2; tick < 450; tick++) {
            boolean wet = z > 1.3 && z < 36.25;
            var pos = new Vec3d(.5, wet ? level + .3 : 64, z);
            view.body(BlockPos.ofFloored(pos));
            crossing.inspect(pos, view.seen::contains, p -> view.at(p) == SOLID,
                target -> view.look(pos.add(0, 1.62, 0), target));
            var step = crossing.tick(pos, !wet, wet, tick, WELL, true, view);
            if (step.action() == LOOK) {
                double desired = wet ? 13 : 20;
                view.pitch += Math.clamp(desired - view.pitch, -9, 9);
                continue;
            }
            if (step.action() == LAND) {
                assertFalse(wet);
                assertEquals(HOME.south(36), step.target());
                landed = true;
                break;
            }
            assertEquals(SWIM, step.action(), "source " + level + " at " + z + " tick " + tick);
            assertEquals(level, crossing.level());
            if (!entered) {
                assertTrue(ShoreExit.dry(HOME.south(36), view));
                assertTrue(ShoreExit.dry(HOME.south(37), view));
                assertTrue(ShoreExit.breathable(HOME.south().withY(level), view));
                assertEquals(BLOCKED, view.at(HOME.south(17).withY(level)));
                entered = true;
            }
            view.pitch = 7;
            z += .125;
        }
        assertTrue(entered && landed);
    }

    @Test void aSparseSurveyCanWitnessTheShortRiverBeforeTheDistantWaypoint() {
        var view = new View(63) {
            @Override ShoreExit.Cell terrain(BlockPos p) {
                if (p.getZ() >= 11) return p.getY() < 64 ? SOLID : OPEN;
                return super.terrain(p);
            }
        };
        var goal = HOME.south(52);
        view.seen.add(goal.down());
        view.seen.add(goal);
        view.seen.add(goal.up());
        var course = new SurfaceCourse();
        var shore = new ShoreExit();
        var order = new TaskRunner.Task("far", TaskRunner.TaskKind.NAVIGATE, "grove", 3, goal, true, "model");
        Vec3d pos = Vec3d.ofBottomCenter(HOME);
        assertNotNull(TaskRunner.destinationChannel(order, course, shore, pos, goal, 1, WELL, view,
            p -> fail("already on the launch")));
        assertTrue(course.channel.active());
        assertFalse(course.preparingSwim());
        for (int tick = 2; tick <= 38; tick++) {
            course.channel.inspect(pos, view.seen::contains, p -> view.at(p) == SOLID,
                target -> view.look(pos.add(0, 1.62, 0), target));
            var step = course.channel.tick(pos, true, false, tick, WELL, true, view);
            assertEquals(tick < 38 ? LOOK : ABORT, step.action());
            view.pitch = 20;
        }
        assertTrue(ShoreExit.dry(HOME.south(15), view), "the survey witnesses the inland runout");
        assertNotNull(TaskRunner.destinationChannel(order, course, shore, pos, goal, 39, WELL, view,
            p -> fail("already on the launch")));
        assertEquals(HOME.south(11), course.swimBank());
        assertTrue(course.preparingSwim());
        assertFalse(course.bankWalk.following(goal));
    }

    @Test void seeingTheTrunkAboveAnInterveningWallDoesNotWitnessALanding() {
        var view = new View(63) {
            @Override ShoreExit.Cell terrain(BlockPos p) {
                if (p.getZ() == 16 && p.getY() <= 65) return SOLID;
                return super.terrain(p);
            }
        };
        var crossing = new ChannelSwim();
        Vec3d pos = Vec3d.ofBottomCenter(HOME);
        assertTrue(crossing.begin(HOME, TREE, 1, WELL, view));
        for (int tick = 2; tick <= 38; tick++) {
            crossing.inspect(pos, view.seen::contains, p -> view.at(p) == SOLID,
                target -> view.look(pos.add(0, 1.62, 0), target));
            var step = crossing.tick(pos, true, false, tick, WELL, true, view);
            assertEquals(tick < 38 ? LOOK : ABORT, step.action());
            assertEquals(BLOCKED, view.at(HOME.south(36).down()));
            view.pitch = 20;
        }
    }

    @Test void highLaunchOrHighLandingCannotBeUsedEvenWithFullVisibility() {
        var high = new View(62);
        var low = new View(63);
        var pos = Vec3d.ofBottomCenter(HOME);
        assertNull(ChannelSwim.entry(HOME, TREE, high::terrain));
        assertFalse(new ChannelSwim().begin(HOME, TREE, 1, WELL, high::terrain));
        ShoreExit.Probe oneWay = p -> p.getZ() >= 36 && p.getY() <= 64 ? SOLID : low.terrain(p);
        var crossing = new ChannelSwim();
        assertTrue(crossing.begin(HOME, TREE, 1, WELL, oneWay));
        assertEquals(LOOK, crossing.tick(pos, true, false, 2, WELL, true, oneWay).action());
        ShoreExit.Probe shortGap = p -> p.getZ() > 0 && p.getZ() < 12 ? high.terrain(p)
            : p.getY() < (p.getZ() <= 0 ? 64 : 63) ? SOLID : OPEN;
        assertFalse(new SurfaceCourse().startSwim(HOME, Math.PI / 2, 1, shortGap));
    }

    @Test void aFailedJumpAtTheWallDoesNotCountAsLandingEvenWithinArrivalRadius() {
        var crossing = new ChannelSwim();
        ShoreExit.Probe probe = new View(63)::terrain;
        assertTrue(crossing.begin(HOME, TREE, 1, WELL, probe));
        for (int i = 0; i <= 35; i++) {
            var pos = new Vec3d(.5, i == 0 ? 64 : 63.5, i + .5);
            assertEquals(SWIM, crossing.tick(pos, i == 0, i != 0, i + 2, WELL, true, probe).action());
        }
        for (int tick = 38; tick <= 92; tick++) {
            boolean wet = tick % 2 == 0;
            var bobbing = new Vec3d(.5, wet ? 63.7 : 64.15, 35.7);
            var step = crossing.tick(bobbing, false, wet, tick, WELL, true, probe);
            assertEquals(tick < 92 ? SWIM : RETURN, step.action());
        }
    }

    @Test void inspectLowOpeningsOffAxisAndVerifyTheStepBeyond() {
        for (int slot : new int[]{11, -13}) {
            BlockPos start = HOME.down(), landing = start.south(36).east(slot);
            var view = new View(62) {
                @Override ShoreExit.Cell terrain(BlockPos p) {
                    if (p.getZ() <= 0 || p.getZ() == 36 && p.getX() == slot)
                        return p.getY() < 63 ? SOLID : OPEN;
                    return super.terrain(p);
                }
            };
            var crossing = new ChannelSwim();
            view.body(start);
            assertTrue(crossing.begin(start, TREE, 1, WELL, view));
            var pos = Vec3d.ofBottomCenter(start);
            boolean landed = false;
            for (int tick = 2; tick < 440; tick++) {
                Vec3d eye = pos.add(0, 1.62, 0);
                view.body(BlockPos.ofFloored(pos));
                crossing.inspect(pos, view.seen::contains, p -> view.at(p) == SOLID,
                    target -> view.look(eye, target));
                boolean wet = pos.z > 1.3 && pos.z < 36.2;
                var step = crossing.tick(pos, !wet, wet, tick, WELL, true, view);
                if (step.action() == LOOK) {
                    view.pitch = wet ? 13 : 20;
                    continue;
                }
                if (step.action() == LAND) {
                    assertEquals(landing, step.target());
                    landed = true;
                    break;
                }
                if (step.action() == ABORT) {
                    assertTrue(ShoreExit.dry(landing, view), "missing bank");
                    assertTrue(ShoreExit.breathable(landing.north().down(), view), "missing water");
                    assertTrue(ShoreExit.dry(landing.south().up(), view), "missing onward step");
                    assertEquals(OPEN, view.at(landing.up(2)));
                }
                assertEquals(SWIM, step.action(), "slot " + slot + " at " + pos + " tick " + tick);
                assertEquals(landing, crossing.bank());
                assertTrue(ShoreExit.dry(landing.south().up(), view));
                Vec3d delta = Vec3d.ofBottomCenter(step.target()).subtract(pos).multiply(1, 0, 1);
                view.yaw = Math.toDegrees(Math.atan2(delta.x, delta.z));
                view.pitch = 7;
                pos = pos.add(delta.normalize().multiply(.13));
            }
            assertTrue(landed);
        }
    }
}
