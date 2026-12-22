package io.gameharness.survival;

import static io.gameharness.survival.Locomotion.Mode.*;
import static io.gameharness.survival.MotionProgress.Status.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class MotionControlTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final BlockPos entry = new BlockPos(-21, 64, 7);
    private final Vec3d center = Vec3d.ofBottomCenter(entry);
    private final Perception sight = new Perception(null, false);
    private final FootingGuard footing = new FootingGuard(sight::getObserved, sight::getObserved);
    private final Locomotion drive = new Locomotion(footing, sight, new Motor.WorkStance());

    private void lane() {
        for (int x = -3; x <= 3; x++) for (int z = -6; z <= 8; z++) {
            var p = entry.add(x, 0, z);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
    }

    private Locomotion.Keys stride(Vec3d pos, Vec3d v, float yaw) {
        return drive.resolve(new Locomotion.Body(pos, v, yaw, 20, true, false, false, false), false, false, false);
    }

    @Test void nearTargetsFormOneCourseAcrossWalkingAndRouteRequests() {
        lane();
        for (int tick = 0; tick < 16; tick++) {
            var pos = center.add(0, 0, tick * .14);
            drive.beginTick(tick, pos, true, false);
            drive.toward((tick & 1) == 0 ? WALK : ROUTE, .55, (tick & 1) == 0 ? 2 : -2,
                171, false, false, false, null, true);
            stride(pos, new Vec3d(0, 0, .07), 171);
            if (tick >= 3) {
                assertNotNull(drive.course());
                assertEquals(0, drive.course().bearing(), 2.1);
                assertTrue(drive.course().distance() > .85);
            }
        }
        var pos = center.add(0, 0, 2.24);
        drive.beginTick(16, pos, true, false);
        drive.toward(WALK, 1, 0, 0, false, false, false, null, false);
        stride(pos, Vec3d.ZERO, 0);
        assertNull(drive.course(), "explicit gaze ownership wins");
        drive.beginTick(17, pos, true, false);
        drive.toward(WALK, 4, 0, 0, false, false, false, null, true);
        drive.protectReflex();
        stride(pos, Vec3d.ZERO, 0);
        assertNull(drive.course());
        drive.release();
        assertNull(drive.outcome());
    }

    @Test void aGlancingSlideIsDifferentFromAContactOrRepeatedVeto() {
        var evidence = new MotionProgress();
        for (int i = 0; i < 80; i++)
            assertNotEquals(PINNED, evidence.observe(.04, 0, 0, true, true, true, false).status());
        evidence.reset();
        for (int i = 0; i < 20; i++) {
            var result = evidence.observe(.004, 0, 0, true, true, true, false);
            assertEquals(i < 2 ? CLEAR : i < 9 ? CONTACT : PINNED, result.status());
        }
        assertEquals(CLEAR, evidence.observe(0, .42, .05, true, false, true, false).status());
        for (int i = 0; i < 6; i++)
            assertEquals(i < 3 ? CLEAR : GUARDED, evidence.observe(0, 0, 0, true, true, false, true).status());
        assertEquals(CLEAR, evidence.observe(0, 0, 0, false, true, false, false).status());
    }

    @Test void repeatedMovementWithoutSeparationIsEvidenceButDoesNotRewriteAReflex() {
        lane();
        var pos = center;
        int notices = 0;
        for (int tick = 0; tick <= 150; tick++) {
            drive.beginTick(tick, pos, true, false);
            boolean right = (tick / 20) % 2 == 0;
            drive.relative(right ? -1 : 1, 0, 0, false, false);
            drive.protectReflex();
            var keys = stride(pos, Vec3d.ZERO, 0);
            if (drive.outcome() != null && drive.outcome().progress().status() == CIRCLING) {
                assertTrue(drive.outcome().reflex());
                notices++;
            }
            assertEquals(right ? 1 : -1, keys.right());
            pos = pos.add(keys.direction(0).multiply(.031));
        }
        assertTrue(notices > 0);
        drive.beginTick(155, pos, true, false);
        assertNull(drive.outcome(), "do not invent cross-gap displacement");
    }

    @Test void aHeldBearingCannotCatchTheShoulderOnAReachableCorner() {
        lane();
        var wall = entry.north().east();
        sight.recordObserved(wall, Blocks.GRANITE.getDefaultState(), false);
        sight.recordObserved(wall.up(), Blocks.GRANITE.getDefaultState(), false);
        var pos = center.add(.29, 0, -.2);
        var v = Vec3d.ZERO;
        boolean collision = false;
        int hits = 0;
        float yaw = 137;
        for (int t = 0; t < 18; t++) {
            drive.beginTick(t, pos, true, collision);
            var d = Vec3d.ofBottomCenter(entry.north()).subtract(pos);
            drive.toward(WALK, d.horizontalLength(), (float) Math.toDegrees(Math.atan2(-d.x, d.z)),
                yaw, false, false, false, null);
            var next = v.add(stride(pos, v, yaw).direction(yaw).multiply(.098));
            var projected = pos.add(next);
            collision = projected.x > center.x + .2 && projected.z < center.z - .2;
            if (collision) {
                hits++;
                projected = projected.withAxis(net.minecraft.util.math.Direction.Axis.Z, center.z - .2);
                next = next.withAxis(net.minecraft.util.math.Direction.Axis.Z, 0);
            }
            v = next.multiply(.546);
            pos = projected;
            if (pos.z < center.z - .66) break;
        }
        assertTrue(hits <= 5 && pos.z < center.z - .66, "contacts " + hits + ", position " + pos);
    }

    @Test void smallCourseChangesShouldNotToggleStrafeOnEveryTick() {
        lane();
        int last = 0, edges = 0;
        for (int t = 0; t < 20; t++) {
            var pos = center.add(0, 0, .16 * t);
            drive.beginTick(t, pos, true, false);
            drive.toward(ROUTE, 4, (t & 1) == 0 ? 18 : 20, 0, false, false, false, null);
            var keys = stride(pos, new Vec3d(.01, 0, .10), 0);
            if (keys.right() != last) edges++;
            last = keys.right();
        }
        assertTrue(edges < 6, "strafe changes " + edges);
    }

    @Test void oneReleaseIntoAReversalOnlyOnSupportedGroundAndNeverForUrgentInput() {
        for (int kind = 0; kind < 4; kind++) {
            lane();
            drive.release();
            var v = new Vec3d(0, 0, .11);
            drive.beginTick(20, center, true, false);
            drive.toward(ROUTE, 4, 0, 0, false, false, false, null);
            stride(center, v, 0);
            var next = center.add(0, 0, .18);
            if (kind == 1) sight.recordObserved(entry.south().down(), Blocks.AIR.getDefaultState(), false);
            drive.beginTick(21, next, true, false);
            drive.toward(WALK, 3, 180, 0, false, false, false, null);
            if (kind == 2) drive.protectReflex();
            if (kind == 3) drive.commitLaunch();
            var keys = stride(next, v, 0);
            assertEquals(kind == 0 ? 0 : -1, keys.forward());
            assertNull(drive.course());
            drive.beginTick(22, next.add(v), true, false);
            drive.toward(WALK, 3, 180, 0, false, false, false, null);
            assertEquals(-1, stride(next.add(v), v.multiply(.546), 0).forward());
        }
    }

    @Test void recordTheGuardedRequestAndEndARepeatedVetoWithoutCancellingAnEscape() {
        lane();
        sight.recordObserved(entry.south(), Blocks.FIRE.getDefaultState(), false);
        for (int t = 0; t <= 4; t++) {
            drive.beginTick(t, center, true, false);
            if (t == 4) {
                var previous = drive.outcome();
                assertTrue(previous.blocked());
                assertEquals(GUARDED, previous.progress().status());
                assertEquals(FootingGuard.Action.BRAKE, previous.guard());
                assertEquals(1, previous.intent().keys().forward());
                assertFalse(previous.applied().moving());
                drive.relative(0, -1, 0, false, false);
                drive.protectReflex();
                assertEquals(-1, stride(center, Vec3d.ZERO, 0).forward());
            } else {
                drive.toward(ROUTE, 3, 0, 0, false, false, false, null);
                assertFalse(stride(center, Vec3d.ZERO, 0).moving());
            }
        }
        drive.beginTick(5, center.add(0, 0, -.1), true, false);
        assertFalse(drive.outcome().blocked());
    }
}
