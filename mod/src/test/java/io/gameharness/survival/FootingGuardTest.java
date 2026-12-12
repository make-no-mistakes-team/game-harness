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

    @Test
    void idleHandoffAndNewSidewaysInputKeepTheLastSliverOfSupport() {
        tread(FEET);
        Vec3d lip = CENTER.add(0, 0, -.77);
        assertEquals(EDGE, guard.check(lip, new Vec3d(0, 0, -.08), 0, 0, false, false, null));
        assertEquals(EDGE, guard.check(lip, Vec3d.ZERO, -1, 0, false, true, null));
        assertEquals(FREE, guard.check(CENTER, Vec3d.ZERO, 0, 0, false, true, null), "centered pillar jump");
    }

    @Test
    void holdTheBridgeLeanWhilePlacingAndResumeWhenItsSupportArrives() {
        tread(FEET);
        Vec3d lean = RouteExecutor.bridgeEdgeTarget(FEET, FEET.east());
        assertEquals(EDGE, guard.check(lean, Vec3d.ZERO, 0, 0, false, false, null));
        tread(FEET.east());
        assertEquals(FREE, guard.check(lean, Vec3d.ZERO, 1, 0, false, false, null));
    }

    @Test
    void aStepCanBeJumpedWithoutSprintingBeyondItsRunout() {
        tread(FEET);
        tread(FEET.east().up());
        assertEquals(WALK, guard.check(CENTER, Vec3d.ZERO, 1, 0, false, true, null));
        tread(FEET.east(3).up());
        assertEquals(WALK, guard.check(CENTER, Vec3d.ZERO, 1, 0, false, true, null), "missing middle tread");
        tread(FEET.east(2).up());
        assertEquals(FREE, guard.check(CENTER, Vec3d.ZERO, 1, 0, false, true, null));
    }

    @Test
    void coastAndCameraRelativeKeysProtectEvenWhenNominalRouteTurnsToSafety() {
        tread(FEET);
        tread(FEET.north());
        Vec3d rim = CENTER.add(.45, 0, 0);
        assertEquals(EDGE, guard.check(rim, new Vec3d(.14, 0, 0), 0, -1, false, false, null));
        assertEquals(EDGE, guard.check(rim, Vec3d.ZERO, .71, -.71, false, true, null));
        assertEquals(FREE, guard.check(rim, Vec3d.ZERO, 0, -1, false, false, null));
    }

    @Test
    void dryStepAndNamedLandingDoNotAuthorizeFallingOffAnotherSide() {
        tread(FEET);
        tread(FEET.east().down(2));
        assertEquals(WALK, guard.check(CENTER, Vec3d.ZERO, 1, 0, false, false, null));
        BlockPos landing = FEET.north().down(5);
        tread(landing);
        assertEquals(EDGE, guard.check(CENTER, Vec3d.ZERO, 0, -1, false, false, null));
        assertEquals(WALK, guard.check(CENTER, Vec3d.ZERO, 0, -1, false, false, landing));
        assertEquals(WALK, guard.check(CENTER.add(0, 0, -.77), new Vec3d(0, 0, -.14),
            0, -1, false, false, landing), "sneak would pin the trailing foot to the upper lip");
        assertEquals(EDGE, guard.check(CENTER, Vec3d.ZERO, -1, 0, false, false, landing));
        terrain.clear();
        tread(FEET);
        assertEquals(EDGE, guard.check(CENTER, Vec3d.ZERO, 0, -1, false, false, landing));
    }

    @Test
    void driftingOutOfAWaterfallWhileLookingForABankNeedsActiveSteering() {
        terrain.put(FEET, Blocks.WATER.getDefaultState());
        Vec3d current = new Vec3d(.09, .12, 0);
        assertEquals(RECOVER, guard.check(CENTER.add(.33, 0, 0), current, 0, 0, true, true, null));
        assertEquals(FEET, guard.waterContact());
        assertEquals(RECOVER, guard.check(CENTER.add(.69, 0, 0), Vec3d.ZERO, 0, 0, true, true, null));
        assertEquals(FEET, guard.waterContact(), "contact can be behind the center of the body");
        assertTrue(guard.recovering(CENTER.add(.82, .2, 0)), "lost wet contact in midair");
        terrain.put(FEET.east(), Blocks.WATER.getDefaultState());
        assertFalse(guard.recovering(CENTER.add(.82, .2, 0)), "new support ends the correction");
        assertEquals(FREE, guard.check(CENTER, current, 1, 0, true, true, null));
        tread(FEET.east().up());
        assertEquals(FREE, guard.check(CENTER, current, 1, 0, true, true, null), "jump up the bank");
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
