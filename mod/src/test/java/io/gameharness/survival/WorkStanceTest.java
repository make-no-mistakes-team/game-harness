package io.gameharness.survival;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class WorkStanceTest {
    private static final Vec3d CENTER = new Vec3d(.5, 64, .5);
    private final Map<BlockPos, BlockState> changes = new HashMap<>();
    private final FootingGuard shore = new FootingGuard(this::at, this::at);
    private final Motor.WorkStance stance = new Motor.WorkStance();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private BlockState at(BlockPos p) {
        return changes.getOrDefault(p, (p.getY() >= 64 ? Blocks.AIR
            : p.getY() == 63 && p.getZ() > 0 ? Blocks.LAVA : Blocks.STONE).getDefaultState());
    }

    @Test void walkAlongTheBankAndReturnBehindCooledRockWithoutInheritingTheCutPose() {
        var cut = CENTER.add(0, 0, -.38);
        assertTrue(stance.hold(shore, cut, Vec3d.ZERO, 0, 0, true, false));
        for (int i = 0; i < 12; i++) {
            assertTrue(stance.hold(shore, cut, Vec3d.ZERO, 0, 0, true, false));
        }
        assertFalse(stance.hold(shore, cut, Vec3d.ZERO, 1, 0, true, true));
        for (double x = .7; x < 2; x += .2) {
            assertFalse(stance.hold(shore, new Vec3d(x, 64, .5), new Vec3d(.12, 0, 0), 1, 0, true, true));
        }
        var scoop = new Vec3d(2.1, 64, .5);
        assertFalse(stance.stationary(shore, scoop, Vec3d.ZERO, false));
        assertFalse(stance.hold(shore, scoop, Vec3d.ZERO, 0, 0, false, false));
        changes.put(new BlockPos(1, 63, 1), Blocks.OBSIDIAN.getDefaultState());
        assertFalse(stance.hold(shore, scoop, Vec3d.ZERO, -.7, -.7, true, true));
        var corner = new Vec3d(1.3, 64, .72);
        assertTrue(stance.hold(shore, corner, Vec3d.ZERO, -1, 0, true, true),
            "The forward shoulder still crosses the uncooled neighboring cell");
        changes.put(new BlockPos(0, 63, 1), Blocks.OBSIDIAN.getDefaultState());
        assertFalse(stance.hold(shore, corner, Vec3d.ZERO, -1, 0, true, true));
    }

    @Test void approachAndCoastTowardTheLipNeedAnEarlyBraceAndRoomToRelease() {
        assertTrue(stance.hold(shore, CENTER, Vec3d.ZERO, 0, 1, false, true));
        assertTrue(stance.hold(shore, CENTER.add(0, 0, .13), Vec3d.ZERO, 1, 0, false, true));
        assertTrue(stance.hold(shore, CENTER.add(0, 0, .22), Vec3d.ZERO, 0, -1, false, true));
        assertFalse(stance.hold(shore, CENTER, Vec3d.ZERO, 0, -1, true, true));
        assertFalse(stance.hold(shore, CENTER.add(0, 0, .13), Vec3d.ZERO, 1, 0, true, true));
        assertTrue(stance.stationary(shore, CENTER, new Vec3d(0, 0, .09), false));
        assertTrue(stance.stationary(shore, CENTER.add(0, 0, .22), Vec3d.ZERO, false));
    }

    @Test void aMissingCornerNarrowPostOrChangedTreadCannotBeTreatedAsAWideBank() {
        var diagonal = CENTER.add(.2, 0, .2);
        changes.put(new BlockPos(0, 63, 1), Blocks.OBSIDIAN.getDefaultState());
        assertTrue(stance.stationary(shore, diagonal, Vec3d.ZERO, false));
        changes.put(new BlockPos(1, 63, 1), Blocks.OBSIDIAN.getDefaultState());
        assertFalse(stance.stationary(shore, diagonal, Vec3d.ZERO, false));
        changes.put(new BlockPos(1, 63, 0), Blocks.AIR.getDefaultState());
        changes.put(new BlockPos(-1, 63, 0), Blocks.AIR.getDefaultState());
        assertTrue(stance.stationary(shore, CENTER, Vec3d.ZERO, false));
        changes.clear();
        changes.put(new BlockPos(0, 63, 0), Blocks.LAVA.getDefaultState());
        assertTrue(stance.stationary(shore, CENTER, Vec3d.ZERO, false));
        assertTrue(new FootingGuard(p -> null, p -> null).workEdge(CENTER, Vec3d.ZERO, 0, 0, false));
    }

    @Test void aDedicatedSneakStillWinsAndReleasingControlClearsTheOldHeight() {
        assertTrue(stance.hold(shore, CENTER, Vec3d.ZERO, 1, 0, true, false));
        assertTrue(stance.stationary(shore, CENTER, Vec3d.ZERO, true));
        assertTrue(stance.hold(shore, CENTER, Vec3d.ZERO, 0, 0, true, false));
        stance.reset();
        assertFalse(stance.stationary(shore, CENTER, Vec3d.ZERO, false));
    }

    @Test void aFastSupportedApproachAndItsFinalCenteringTickNeedNoCrouch() {
        var approach = CENTER.add(0, 0, -3);
        assertFalse(stance.hold(shore, approach, new Vec3d(.18, 0, 0), 1, 0, false, true));
        assertFalse(stance.hold(shore, CENTER, Vec3d.ZERO, 0, 0, true, true));
        assertTrue(stance.hold(shore, CENTER, new Vec3d(0, 0, .18), 0, 1, false, true));
    }

    @Test void aSmallAimAdjustmentKeepsThePoseButAnExternalDisplacementEndsIt() {
        var lip = CENTER.add(0, 0, .1);
        assertTrue(stance.hold(shore, lip, Vec3d.ZERO, 0, 0, true, false));
        assertTrue(stance.hold(shore, lip.add(.1, 0, 0), Vec3d.ZERO, 1, 0, true, false));
        for (int i = 0; i < 12; i++) {
            assertTrue(stance.hold(shore, lip.add(.2, 0, 0), Vec3d.ZERO, 0, 0, i % 3 == 0, false),
                "A temporary loss of the crouched ray at the lip must not alternate eye height");
        }
        assertFalse(stance.hold(shore, CENTER, Vec3d.ZERO, 0, 0, false, false));
    }

    @Test void aStandingOnlyLintelDoesNotAlternateTravelAndCrouchingEachTick() {
        var support = new BlockPos(-3, 66, 1);
        var hit = new Motor.PlacementHit(support, net.minecraft.util.math.Direction.EAST,
            Vec3d.ofCenter(support).add(.5, 0, 0));
        var start = CENTER.add(0, 0, -3);
        boolean crouching = false;
        int changes = 0;
        for (int tick = 0; tick < 85; ++tick) {
            boolean brace = stance.stationary(shore, start, Vec3d.ZERO, false);
            var contact = Motor.WorkHit.choose(brace, low -> low ? null : hit, p -> false);
            assertNotNull(contact);
            boolean hold = stance.hold(shore, start, Vec3d.ZERO, 0, 0, contact.crouch(), false);
            if (hold != crouching) changes++;
            crouching = hold;
        }
        assertEquals(0, changes);
        assertFalse(crouching);
        assertNull(Motor.WorkHit.choose(true, low -> low ? null : hit, p -> false),
            "an exposed edge needs a different angle");
        assertNull(Motor.WorkHit.choose(false, low -> low ? null : hit, p -> true),
            "standing contact on a furnace is not a placement");
        var hidden = Motor.WorkHit.choose(false, low -> low ? hit : null, p -> false);
        assertNotNull(hidden);
        assertTrue(hidden.crouch());
        var low = Motor.WorkHit.choose(false, down -> hit, p -> true);
        assertTrue(low.crouch());
    }

    @Test void coolingAndFinishingAnInteractionReleaseThePoseEvenWithoutDisplacement() {
        var lip = CENTER.add(0, 0, .26);
        assertTrue(stance.hold(shore, lip, Vec3d.ZERO, 0, 0, false, false));
        changes.put(new BlockPos(0, 63, 1), Blocks.OBSIDIAN.getDefaultState());
        assertFalse(stance.stationary(shore, lip, Vec3d.ZERO, false));
        assertFalse(stance.hold(shore, lip, Vec3d.ZERO, 0, 0, false, false));
        assertTrue(stance.hold(shore, lip, Vec3d.ZERO, 0, 0, true, false));
        assertFalse(stance.hold(shore, lip, Vec3d.ZERO, 0, 0, false, false));
        changes.clear();
        assertTrue(stance.stationary(shore, lip, Vec3d.ZERO, false));
    }

    @Test void alternatingKeysAtTheYawBoundaryDoNotReleaseIntoThePool() {
        for (double yaw : new double[]{-5, -1, 0, 1, 5}) {
            stance.reset();
            var drift = new Vec3d(.08, 0, .02);
            for (int i = 0; i < 10; ++i) {
                double angle = Math.toRadians(yaw + (i % 2 == 0 ? 45 : 0));
                assertTrue(stance.hold(shore, CENTER, drift, Math.cos(angle), Math.sin(angle), true, true));
            }
            assertFalse(stance.hold(shore, CENTER, drift, 1, 0, true, true),
                "A sustained parallel walk can stand");
            assertTrue(stance.hold(shore, CENTER, drift, .707, .707, true, true));
            assertFalse(stance.hold(shore, CENTER, drift, 0, -1, true, true),
                "Turning away from the pool releases immediately");
        }
    }

    @Test void aSolidBarrierProtectsOneStrideButOpeningItExposesARealEmergency() {
        var wall = new BlockPos(0, 64, 1);
        changes.put(wall, Blocks.STONE.getDefaultState());
        assertFalse(stance.hold(shore, CENTER, Vec3d.ZERO, 0, 1, true, true));
        changes.remove(wall);
        assertTrue(stance.hold(shore, CENTER, Vec3d.ZERO, 0, 1, true, true));
        assertEquals(FootingGuard.Action.EDGE, shore.check(CENTER, Vec3d.ZERO, 0, 1, false, false, null, true, 20));
        changes.put(wall, Blocks.LAVA.getDefaultState());
        assertEquals(FootingGuard.Action.BRAKE, shore.check(CENTER, Vec3d.ZERO, 0, 1, false, false, null, true, 20));
        stance.reset();
        assertFalse(stance.hold(shore, CENTER, Vec3d.ZERO, 0, -1, false, false));
    }
}
