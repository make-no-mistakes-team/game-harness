package io.gameharness.survival;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.gameharness.survival.FootingGuard.Action.*;
import static org.junit.jupiter.api.Assertions.*;

final class FootingGuardTest {
    private static final BlockPos FEET = new BlockPos(0, 17, 0);
    private static final Vec3d CENTER = Vec3d.ofBottomCenter(FEET);
    private final Map<BlockPos, BlockState> terrain = new HashMap<>();
    private final FootingGuard guard = new FootingGuard(
        p -> terrain.getOrDefault(p, Blocks.AIR.getDefaultState()), terrain::get);

    @BeforeAll
    static void bootstrap() { VanillaTags.load(); }

    private void tread(BlockPos feet) { terrain.put(feet.down(), Blocks.STONE.getDefaultState()); }

    @Test void correctAShoulderBeforeClippingACactusThenKeepWalking() {
        tread(FEET);
        tread(FEET.north());
        terrain.put(FEET.north().west(), Blocks.CACTUS.getDefaultState());
        Vec3d offset = CENTER.add(-.21, 0, -.12);
        assertEquals(STEER, ground(offset, new Vec3d(-.01, 0, -.12), -.08, -.997, false, null));
        assertTrue(guard.steering().x > 0);
        assertEquals(0, guard.steering().z);
        assertEquals(FREE, ground(CENTER, Vec3d.ZERO, 0, -1, false, null));
        terrain.put(FEET.east().up(), Blocks.CACTUS.getDefaultState());
        assertEquals(BRAKE, ground(CENTER, Vec3d.ZERO, 1, 0, false, null));
        assertEquals(FREE, ground(CENTER.add(.23, 0, 0), Vec3d.ZERO, -1, 0, false, null));
    }

    @Test void brushingWaterOnADryLateralWorkStepDoesNotLaunchThePlayer() {
        for (var dir : List.of(net.minecraft.util.math.Direction.NORTH, net.minecraft.util.math.Direction.SOUTH,
                              net.minecraft.util.math.Direction.EAST, net.minecraft.util.math.Direction.WEST)) {
            terrain.clear();
            BlockPos to = FEET.offset(dir);
            tread(FEET);
            tread(to);
            var water = dir.rotateYClockwise();
            terrain.put(FEET.offset(water), Blocks.WATER.getDefaultState());
            Vec3d rim = CENTER.add(.21 * water.getOffsetX(), 0, .21 * water.getOffsetZ());
            var next = Vec3d.ofBottomCenter(to);
            for (double rise : List.of(.20, .25)) {
                assertFalse(Motor.waterStroke(guard, true, true, false, false, rim, next, rise));
                assertFalse(Motor.waterStroke(guard, true, true, false, false, rim, CENTER, rise));
                assertTrue(Motor.waterStroke(guard, false, true, false, false, rim, next, rise));
                assertTrue(Motor.waterStroke(guard, true, false, false, false, rim, next, rise));
                assertTrue(Motor.waterStroke(guard, true, true, true, false, rim, next, rise));
                assertTrue(Motor.waterStroke(guard, true, true, false, true, rim, next, rise));
                assertTrue(Motor.waterStroke(guard, true, true, false, false, rim, next.add(0, 1, 0), rise));
            }
            terrain.put(to, Blocks.WATER.getDefaultState());
            assertTrue(Motor.waterStroke(guard, true, true, false, false, rim, next, .20));
            terrain.remove(to);
            terrain.remove(to.down());
            assertTrue(Motor.waterStroke(guard, true, true, false, false, rim, next, .20));
        }
    }

    @Test void crouchingDoesNotProtectFromALavaStreamAboveASolidPath() {
        tread(FEET);
        tread(FEET.east());
        var flow = Blocks.LAVA.getDefaultState().with(net.minecraft.block.FluidBlock.LEVEL, 4);
        terrain.put(FEET.east(), flow);
        assertEquals(BRAKE, ground(CENTER, Vec3d.ZERO, 1, 0, false, null));
        assertEquals(BRAKE, ground(CENTER, new Vec3d(.14, 0, 0), 0, 0, false, null));
        assertNotEquals(BRAKE, ground(CENTER, Vec3d.ZERO, -1, 0, false, null));
        terrain.remove(FEET.east());
        terrain.put(FEET.east().up(), flow);
        assertEquals(BRAKE, ground(CENTER, Vec3d.ZERO, 1, 0, true, null));
    }

    @Test void shoulderSweepChecksCornersWithoutStoppingALevelWalkBesideThePool() {
        tread(FEET);
        tread(FEET.east());
        terrain.put(FEET.east().south(), Blocks.LAVA.getDefaultState());
        assertEquals(BRAKE, ground(CENTER.add(0,0,.24), Vec3d.ZERO, 1, 0, false, null));
        assertNotEquals(BRAKE, ground(CENTER, Vec3d.ZERO, 1, 0, false, null));
        terrain.remove(FEET.east().south());
        terrain.put(FEET.east().south().down(), Blocks.LAVA.getDefaultState());
        assertNotEquals(BRAKE, ground(CENTER.add(0,0,.24), Vec3d.ZERO, 1, 0, false, null));
    }

    @Test void aDryLowerTreadNeedsShoulderRoomEvenWhenTheHeelIsStillOnTheLip() {
        tread(FEET);
        BlockPos step = FEET.east().down();
        tread(step);
        var flow = Blocks.LAVA.getDefaultState().with(net.minecraft.block.FluidBlock.LEVEL, 4);
        terrain.put(step.south(), flow);
        Vec3d approach = CENTER.add(0, 0, .24);
        assertEquals(BRAKE, ground(approach, Vec3d.ZERO, 1, 0, false, null));
        Vec3d lip = approach.add(.69, 0, 0);
        assertEquals(BRAKE, ground(lip, new Vec3d(.08, 0, 0), 1, 0, false, step));
        assertEquals(WALK, ground(lip, Vec3d.ZERO, 0, -1, false, step), "allow a correction away from the flow");
        assertEquals(WALK, ground(CENTER, Vec3d.ZERO, 1, 0, false, step));
    }

    @Test void ordinaryFlightCountersSidewaysDriftBeforeTheBootsMeetTheFlow() {
        tread(FEET);
        BlockPos step = FEET.east().down();
        tread(step);
        tread(step.east());
        assertEquals(WALK, ground(CENTER, Vec3d.ZERO, 1, 0, false, step));
        var flow = Blocks.LAVA.getDefaultState().with(net.minecraft.block.FluidBlock.LEVEL, 4);
        terrain.put(step.south(), flow);
        // Same dry center throughout. With keys up, z reaches .744 by tick 3,
        // when even this shallow flow is high enough to touch the player.
        Vec3d pos = CENTER.add(.92, -.05, .08);
        Vec3d v = new Vec3d(.11, -.15, .06);
        for (int tick = 0; tick < 5 && pos.y > step.getY(); tick++) {
            var action = guard.check(pos, v, 0, 0, false, false, null, false, 20);
            if (tick == 0) {
                assertEquals(STEER, action);
                assertTrue(guard.steering().z < 0);
            }
            if (action == STEER) v = v.add(guard.steering().normalize().multiply(.02));
            pos = pos.add(v);
            v = v.add(0, -.08, 0).multiply(.91, .98, .91);
            assertTrue(pos.z + .299 <= 1 || pos.y + .001 > step.getY() + flow.getFluidState().getHeight());
        }
        assertTrue(pos.y <= step.getY());
        Vec3d landed = new Vec3d(pos.x, step.getY(), pos.z);
        assertEquals(step, BlockPos.ofFloored(landed));
        assertEquals(FREE, ground(landed, Vec3d.ZERO, 0, 0, false, null));
    }

    @Test void theLowerShoulderCheckRespectsSightAndLocalEdits() {
        tread(FEET);
        BlockPos step = FEET.north().down();
        tread(step);
        var side = step.west();
        var memory = new HashMap<>(terrain);
        var rim = new FootingGuard(p -> {
            if (p.equals(side)) assertTrue(memory.containsKey(p), "no new probes below an unseen corner");
            return terrain.getOrDefault(p, Blocks.AIR.getDefaultState());
        }, memory::get);
        Vec3d pos = CENTER.add(-.24, 0, 0);
        terrain.put(side, Blocks.LAVA.getDefaultState());
        assertEquals(WALK, rim.check(pos, Vec3d.ZERO, 0, -1, false, false, step, true, 20));
        memory.put(side, Blocks.AIR.getDefaultState());
        assertEquals(BRAKE, rim.check(pos, Vec3d.ZERO, 0, -1, false, false, step, true, 20));
        memory.put(side, terrain.get(side));
        terrain.put(side, Blocks.OBSIDIAN.getDefaultState());
        assertEquals(WALK, rim.check(pos, Vec3d.ZERO, 0, -1, false, false, step, true, 20));
    }

    @Test void anUpperPadOrActivePortalKeepsAnAirborneShoulderAboveLowerLava() {
        tread(FEET);
        BlockPos pad = FEET.east();
        tread(pad);
        terrain.put(pad.south().down(), Blocks.LAVA.getDefaultState());
        Vec3d rim = CENTER.add(0, 0, .24);
        assertEquals(FREE, ground(rim, Vec3d.ZERO, 1, 0, false, null));
        Vec3d airborne = rim.add(.94, .36, 0);
        Vec3d fall = new Vec3d(.02, -.14, 0);
        assertEquals(FREE, guard.check(airborne, fall, 0, 0, false, false, null, false, 20));
        terrain.put(pad, Blocks.END_PORTAL.getDefaultState());
        terrain.put(pad.down(), Blocks.LAVA.getDefaultState());
        assertEquals(FREE, guard.check(airborne, fall, 0, 0, false, false, null, false, 20));
        terrain.remove(pad);
        terrain.remove(pad.down());
        tread(pad.down());
        assertEquals(STEER, guard.check(airborne, fall, 0, 0, false, false, null, false, 20));
        assertTrue(guard.steering().z < 0);
        guard.reset();
        assertEquals(FREE, guard.check(airborne, fall, 0, 0, false, false, null, false, 20),
            "a committed launch owns its flight");
    }

    private FootingGuard.Action ground(Vec3d pos, Vec3d v, double dx, double dz, boolean jump, BlockPos landing) {
        return guard.check(pos, v, dx, dz, false, jump, landing, true, 20);
    }

    @Test
    void anUphillJumpCanFinishButAHandoffCannotDriveItOffTheBack() {
        tread(FEET);
        tread(FEET.east().up());
        assertEquals(WALK, ground(CENTER, Vec3d.ZERO, 1, 0, true, null));
        Vec3d apex = CENTER.add(1.0, 1.24, 0);
        assertEquals(STEER, guard.check(apex, new Vec3d(.14, -.02, 0), 1, 0, false, false, null, false, 20));
        assertTrue(guard.steering().x < 0);
        assertEquals(STEER, guard.check(apex, new Vec3d(0, -.02, .13), 0, 1, false, false, null, false, 20));
        assertTrue(guard.steering().z < 0, "a sideways task change cannot inherit the safe approach");
        tread(FEET.east(2).up());
        assertEquals(FREE, guard.check(apex, new Vec3d(.12, -.02, 0), 1, 0, false, false, null, false, 20));
    }

    @Test
    void elevatedKnockbackNeedsCountersteeringEvenWithNoMovementKeys() {
        tread(FEET);
        Vec3d push = new Vec3d(.31, .35, 0);
        assertEquals(STEER, ground(CENTER, push, 0, 0, false, null));
        assertTrue(guard.steering().x < 0);
        assertEquals(STEER, guard.check(CENTER.add(.42, .65, 0), new Vec3d(.18, .2, 0),
            1, 0, false, false, null, false, 10));
        assertTrue(guard.steering().x < 0);
        guard.reset();
        assertEquals(FREE, guard.check(CENTER, push, 1, 0, false, false, null, false, 10),
            "a committed gap jump or clutch owns its flight");
    }

    @Test
    void aDescendingShelfNeedsAirBrakingNotAnotherJumpOrAPermanentSneak() {
        tread(FEET);
        BlockPos shelf = FEET.south().down(2);
        tread(shelf);
        assertEquals(STEER, ground(CENTER, Vec3d.ZERO, 0, 1, true, null));
        assertTrue(guard.steering().z > 0, "walk down instead of jumping over the shelf");
        Vec3d lip = CENTER.add(0, 0, .74);
        assertEquals(WALK, ground(lip, new Vec3d(0, 0, .09), 0, 1, false, null));
        assertEquals(STEER, guard.check(lip.add(0, -.1, .2), new Vec3d(0, -.15, .16),
            0, 1, false, false, null, false, 2));
        assertTrue(guard.steering().z < 0);
        assertEquals(FREE, ground(Vec3d.ofBottomCenter(shelf), Vec3d.ZERO, 0, 0, false, null));
    }

    @Test
    void lowHealthStillAllowsAnExactSafeStepAndAVisibleBeachButNotADamagingShelf() {
        tread(FEET);
        BlockPos deep = FEET.east().down(4);
        tread(deep);
        assertEquals(EDGE, guard.check(CENTER, Vec3d.ZERO, 1, 0, false, false, deep, true, 2));
        tread(deep.up());
        assertEquals(WALK, guard.check(CENTER, Vec3d.ZERO, 1, 0, false, false, deep.up(), true, 2));
        terrain.put(FEET.west().down(), Blocks.WATER.getDefaultState());
        assertEquals(FREE, guard.check(CENTER, Vec3d.ZERO, -1, 0, false, false, null, true, 1));
    }

    @Test
    void runningNeedsShouldersButAnOrdinaryWalkStillCrossesTheLane() {
        tread(FEET);
        tread(FEET.east());
        tread(FEET.east(2));
        Vec3d speed = new Vec3d(.14, 0, 0);
        assertEquals(WALK, ground(CENTER, speed, 1, 0, false, null));
        tread(FEET.north());
        assertEquals(WALK, ground(CENTER, speed, 1, 0, false, null));
        tread(FEET.south());
        assertEquals(FREE, ground(CENTER, speed, 1, 0, false, null));
    }

    @Test
    void aVisibleDeepLandingSurvivesAKeyReleaseButNotAChangedFloor() {
        tread(FEET);
        BlockPos pad = FEET.north().down(5);
        tread(pad);
        assertEquals(WALK, ground(CENTER, Vec3d.ZERO, 0, -1, false, pad));
        Vec3d overPad = Vec3d.ofBottomCenter(pad).add(0, 2, 0);
        Vec3d fall = new Vec3d(0, -.62, -.01);
        assertEquals(FREE, guard.check(overPad, fall, 0, 0, false, false, null, false, 20));
        terrain.put(pad.down(), Blocks.LAVA.getDefaultState());
        assertEquals(STEER, guard.check(overPad, fall, 0, -1, false, false, null, false, 20));
        assertEquals(EDGE, ground(CENTER, Vec3d.ZERO, 0, -1, false, pad));
    }

    @Test
    void onlyAnObservedActiveEndPortalIsAContactAboveLava() {
        tread(FEET);
        Map<BlockPos, BlockState> memory = new HashMap<>(terrain);
        var portalGuard = new FootingGuard(p -> terrain.getOrDefault(p, Blocks.AIR.getDefaultState()), memory::get);
        for (int down = 0; down <= 2; down++) {
            BlockPos contact = FEET.east().down(down);
            terrain.put(contact, Blocks.END_PORTAL.getDefaultState());
            terrain.put(contact.down(), Blocks.LAVA.getDefaultState());
            assertEquals(EDGE, portalGuard.check(CENTER, Vec3d.ZERO, 1, 0, false, false, null, true, 1));
            memory.put(contact, Blocks.END_PORTAL_FRAME.getDefaultState());
            assertEquals(EDGE, portalGuard.check(CENTER, Vec3d.ZERO, 1, 0, false, false, null, true, 1));
            memory.put(contact, terrain.get(contact));
            memory.put(contact.down(), terrain.get(contact.down()));
            assertEquals(down == 2 ? WALK : FREE, portalGuard.check(CENTER, Vec3d.ZERO, 1, 0, false, false, null, true, 1));
            assertEquals(FREE, portalGuard.check(CENTER.add(.85, .05, 0), new Vec3d(.02, -.08, 0),
                0, 0, false, false, null, false, 1));
            terrain.remove(contact);
            assertEquals(EDGE, portalGuard.check(CENTER, Vec3d.ZERO, 1, 0, false, false, null, true, 1),
                "a stale memory must not authorize entry");
            memory.remove(contact);
            memory.remove(contact.down());
            terrain.remove(contact.down());
        }
        terrain.put(FEET.east().down(3), Blocks.END_PORTAL.getDefaultState());
        memory.putAll(terrain);
        assertEquals(EDGE, portalGuard.check(CENTER, Vec3d.ZERO, 1, 0, false, false, null, true, 1));
    }

    @Test
    void projectedTurnsCannotSkipTheUnsupportedFirstStride() {
        tread(FEET);
        tread(FEET.south().east());
        Vec3d start = CENTER.add(.45, 0, .28);
        assertEquals(EDGE, ground(start, new Vec3d(.15, 0, 0), 0, 1, false, null));
        tread(FEET.east());
        assertEquals(WALK, ground(start, new Vec3d(.15, 0, 0), 0, 1, false, null));
    }

    @Test
    void idleHandoffAndNewSidewaysInputKeepTheLastSliverOfSupport() {
        tread(FEET);
        Vec3d lip = CENTER.add(0, 0, -.77);
        assertEquals(EDGE, ground(lip, new Vec3d(0, 0, -.08), 0, 0, false, null));
        assertEquals(EDGE, ground(lip, Vec3d.ZERO, -1, 0, true, null));
        assertEquals(FREE, ground(CENTER, Vec3d.ZERO, 0, 0, true, null), "centered pillar jump");
    }

    @Test
    void holdTheBridgeLeanWhilePlacingAndResumeWhenItsSupportArrives() {
        tread(FEET);
        Vec3d lean = RouteExecutor.bridgeEdgeTarget(FEET, FEET.east());
        assertEquals(EDGE, ground(lean, Vec3d.ZERO, 0, 0, false, null));
        tread(FEET.east());
        assertEquals(FREE, ground(lean, Vec3d.ZERO, 1, 0, false, null));
    }

    @Test
    void aStepCanBeJumpedWithoutSprintingBeyondItsRunout() {
        tread(FEET);
        tread(FEET.east().up());
        assertEquals(WALK, ground(CENTER, Vec3d.ZERO, 1, 0, true, null));
        tread(FEET.east(3).up());
        assertEquals(WALK, ground(CENTER, Vec3d.ZERO, 1, 0, true, null), "missing middle tread");
        tread(FEET.east(2).up());
        assertEquals(FREE, ground(CENTER, Vec3d.ZERO, 1, 0, true, null));
    }

    @Test
    void coastAndCameraRelativeKeysProtectEvenWhenNominalRouteTurnsToSafety() {
        tread(FEET);
        tread(FEET.north());
        Vec3d rim = CENTER.add(.45, 0, 0);
        assertEquals(EDGE, ground(rim, new Vec3d(.14, 0, 0), 0, -1, false, null));
        assertEquals(EDGE, ground(rim, Vec3d.ZERO, .71, -.71, true, null));
        assertEquals(FREE, ground(rim, Vec3d.ZERO, 0, -1, false, null));
    }

    @Test
    void dryStepAndNamedLandingDoNotAuthorizeFallingOffAnotherSide() {
        tread(FEET);
        tread(FEET.east().down(2));
        assertEquals(WALK, ground(CENTER, Vec3d.ZERO, 1, 0, false, null));
        BlockPos landing = FEET.north().down(5);
        tread(landing);
        assertEquals(EDGE, ground(CENTER, Vec3d.ZERO, 0, -1, false, null));
        assertEquals(WALK, ground(CENTER, Vec3d.ZERO, 0, -1, false, landing));
        assertEquals(WALK, ground(CENTER.add(0, 0, -.77), new Vec3d(0, 0, -.14),
            0, -1, false, landing), "sneak would pin the trailing foot to the upper lip");
        assertEquals(EDGE, ground(CENTER, Vec3d.ZERO, -1, 0, false, landing));
        terrain.clear();
        tread(FEET);
        assertEquals(EDGE, ground(CENTER, Vec3d.ZERO, 0, -1, false, landing));
    }

    @Test
    void driftingOutOfAWaterfallWhileLookingForABankNeedsActiveSteering() {
        terrain.put(FEET, Blocks.WATER.getDefaultState());
        Vec3d current = new Vec3d(.09, .12, 0);
        assertEquals(RECOVER, guard.check(CENTER.add(.33, 0, 0), current, 0, 0, true, true, null, false, 20));
        assertEquals(FEET, guard.waterContact());
        assertEquals(RECOVER, guard.check(CENTER.add(.69, 0, 0), Vec3d.ZERO, 0, 0, true, true, null, false, 20));
        assertEquals(FEET, guard.waterContact(), "contact can be behind the center of the body");
        assertTrue(guard.recovering(CENTER.add(.82, .2, 0)), "lost wet contact in midair");
        terrain.put(FEET.east(), Blocks.WATER.getDefaultState());
        assertFalse(guard.recovering(CENTER.add(.82, .2, 0)), "new support ends the correction");
        assertEquals(FREE, guard.check(CENTER, current, 1, 0, true, true, null, false, 20));
        tread(FEET.east().up());
        assertEquals(FREE, guard.check(CENTER, current, 1, 0, true, true, null, false, 20), "jump up the bank");
    }

    @Test
    void routeCannotReleaseTheLandingInMidairAndSprintPastIt() {
        for (var kind : List.of(Pathfinder.MoveKind.STEP_UP, Pathfinder.MoveKind.DROP, Pathfinder.MoveKind.WALK)) {
            var step = new Pathfinder.Step(FEET.west(), FEET, kind, List.of(), List.of(), 4);
            assertFalse(RouteExecutor.reached(CENTER.add(0, .35, 0), false, step, false, true));
            assertTrue(RouteExecutor.reached(CENTER, true, step, false, true));
        }
        assertFalse(Motor.releaseSprint(true, true, false));
        assertTrue(Motor.releaseSprint(true, false, false), "releasing sprint alone leaves vanilla sprint latched");
        assertFalse(Motor.releaseSprint(true, false, true), "do not interrupt a swim stroke");
    }
}
