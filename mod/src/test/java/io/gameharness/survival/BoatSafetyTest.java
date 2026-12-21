package io.gameharness.survival;

import static io.gameharness.survival.BoatEscape.Action.*;
import static io.gameharness.survival.SafeDescent.LandingSurface.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class BoatSafetyTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockState stone = Blocks.STONE.getDefaultState();
    private final BlockState air = Blocks.AIR.getDefaultState();
    private final BlockPos lip = new BlockPos(-8, 63, 2);
    private final Vec3d hull = Vec3d.ofBottomCenter(lip).add(0, .5625, 0);
    private final BoatEscape escape = new BoatEscape();

    private SafeDescent.Overlook overlook(Direction dir, SafeDescent.LandingSurface surface) {
        return new SafeDescent.Overlook(lip, dir, lip.offset(dir), 59, 4, true, surface,
            false, false, 0, dir.rotateYClockwise(), lip.offset(dir, 2).down(4), true);
    }

    private BlockState terrain(BlockPos pos, Direction dir, BlockState landing) {
        int fwd = (pos.getX() - lip.getX()) * dir.getOffsetX() + (pos.getZ() - lip.getZ()) * dir.getOffsetZ();
        return fwd > 0 ? pos.getY() < 59 ? landing : air : pos.getY() < 63 ? stone : air;
    }

    private BoatEscape.Decision decide(int tick, int vehicle, boolean embedded, boolean supported, float yaw,
                                        Function<BlockPos, BlockState> sight) {
        return escape.decide(tick, vehicle, embedded, supported, hull, 1.375, .6, yaw, 0, sight);
    }

    @Test void healthyBoatsKeepControlAndATrappedRiderHoldsSneakUntilVanillaDetaches() {
        Function<BlockPos, BlockState> floor = p -> p.getY() < lip.getY() ? stone : air;
        assertEquals(NONE, decide(0, 7, false, true, 0, floor).action());
        assertEquals(DISMOUNT, decide(1, 7, true, true, 0, floor).action());
        assertEquals(DISMOUNT, decide(2, 7, false, true, 0, floor).action());
        assertEquals(NONE, decide(3, -1, true, true, 0, floor).action());
        assertEquals(NONE, decide(4, 8, false, true, 0, floor).action());
        assertEquals(DISMOUNT, decide(5, 8, true, true, 0, p -> null).action(),
            "a supported rider has vanilla's center fallback even if the wall hides every exit");
        escape.reset();
        assertEquals(NONE, decide(6, 8, false, true, 0, floor).action());
    }

    @Test void aWallDuringARealFallDoesNotEjectTheRiderOverTheDrop() {
        assertEquals(WAIT, decide(1, 1, true, false, 0, p -> null).action());
        assertEquals(WAIT, decide(12, 1, false, false, 0, p -> null).action());
        assertEquals(DISMOUNT, decide(13, 1, false, true, 0, p -> null).action());
        assertEquals(NONE, decide(14, 2, false, true, 0, p -> null).action());
    }

    @Test void aWitnessedExitCanSteerTheRiderButAClampedCameraCannotConsumeTheWholeRescue() {
        assertEquals(lip.south(), BoatEscape.exit(hull, 1.375, .6, 0));
        assertEquals(lip.east(), BoatEscape.exit(hull, 1.375, .6, -90));
        Function<BlockPos, BlockState> side = p -> p.equals(lip.east().down()) ? stone
            : p.equals(lip.east()) || p.equals(lip.east().up()) ? air : null;
        var turn = decide(1, 2, true, true, 0, side);
        assertEquals(FACE, turn.action());
        assertEquals(lip.east(), BoatEscape.exit(hull, 1.375, .6, turn.yaw()));
        assertEquals(DISMOUNT, decide(2, 2, true, true, turn.yaw(), side).action());
        assertEquals(FACE, decide(3, 5, true, true, 0, side).action());
        assertEquals(DISMOUNT, decide(10, 5, true, true, 0, side).action());
    }

    @Test void aChangedExitTowardLavaRevokesEvenAPendingSneak() {
        assertEquals(DISMOUNT, decide(1, 3, true, true, 0, p -> null).action());
        var turn = decide(2, 3, true, true, 0, p -> p.equals(lip.south().down())
            ? Blocks.LAVA.getDefaultState() : p.getY() < lip.getY() ? stone : air);
        assertEquals(FACE, turn.action());
        assertNotEquals(lip.south(), BoatEscape.exit(hull, 1.375, .6, turn.yaw()));
    }

    @Test void aVisibleFloorDoesNotAuthorizeANarrowMouthLowRoofOrUnseenFlank() {
        var edge = overlook(Direction.NORTH, DRY_SOLID);
        Function<BlockPos, BlockState> clear = p -> terrain(p, Direction.NORTH, stone);
        assertTrue(BoatDrop.clear(edge, clear));
        assertTrue(BoatDrop.clear(overlook(Direction.NORTH, WATER),
            p -> terrain(p, Direction.NORTH, Blocks.WATER.getDefaultState())));
        for (var obstruction : new BlockPos[] {lip.up(2), lip.north().west(), lip.north().east().down(2),
                lip.north(2).down(3), lip.south().up()}) {
            assertFalse(BoatDrop.clear(edge, p -> p.equals(obstruction) ? stone : clear.apply(p)));
        }
        BlockPos flank = lip.north(2).west().down(5);
        assertFalse(BoatDrop.clear(edge, p -> p.equals(flank) ? null : clear.apply(p)));
        assertFalse(BoatDrop.clear(edge, p -> p.equals(flank) ? Blocks.LAVA.getDefaultState() : clear.apply(p)));
        assertFalse(BoatDrop.clear(edge, p -> p.equals(lip.south(2).down()) ? air : clear.apply(p)));
        var input = new SafeDescent.AssessmentInput(4, true, false, false, false, true, 0, true, true,
            true, BoatDrop.clear(edge, p -> p.equals(lip.up(2)) ? stone : clear.apply(p)), false, true, 12, 20, true);
        for (var method : new SafeDescent.Method[]{SafeDescent.Method.AUTO, SafeDescent.Method.BOAT_DROP}) {
            assertEquals(SafeDescent.Method.EDGE_BLOCKS, SafeDescent.evaluateBestMethod(input, method).method());
        }
    }

    @Test void theActualContactAndLaunchMustStillAgreeAfterApproach() {
        Vec3d center = Vec3d.ofBottomCenter(lip);
        var hit = new BlockHitResult(center, Direction.UP, lip.down(), false);
        var miss = new BlockHitResult(center.add(.4, 0, 0), Direction.UP, lip.down(), false);
        for (Direction dir : Direction.Type.HORIZONTAL) {
            var edge = overlook(dir, DRY_SOLID);
            var pos = Vec3d.ofBottomCenter(BoatDrop.stance(edge));
            float yaw = dir.getPositiveHorizontalDegrees();
            Function<BlockPos, BlockState> clear = p -> terrain(p, dir, stone);
            assertTrue(BoatDrop.launch(edge, pos, true, yaw, hit, clear));
            assertFalse(BoatDrop.launch(edge, pos, true, yaw, miss, clear));
            assertFalse(BoatDrop.launch(edge, pos, true, yaw + 22, hit, clear));
            assertFalse(BoatDrop.launch(edge, pos.add(.6, 0, 0), true, yaw, hit, clear));
            assertFalse(BoatDrop.launch(edge, pos, false, yaw, hit, clear));
            assertFalse(BoatDrop.launch(edge, pos, true, yaw, hit, p -> ShortDrop.checked(p, clear,
                cell -> cell.equals(lip.offset(dir).up(2)) ? stone : clear.apply(cell))));
        }
    }

    @Test void aDriftingHullCannotKeepRowingOrCountAnAirborneDismountAsLanding() {
        var edge = overlook(Direction.WEST, DRY_SOLID);
        assertTrue(BoatDrop.onCourse(edge, hull.add(-1.5, 0, .35)));
        assertFalse(BoatDrop.onCourse(edge, hull.add(-1.5, 0, .9)));
        assertFalse(BoatDrop.onCourse(edge, hull.add(-3.2, 0, 0)));
        assertFalse(BoatDrop.landed(63, 58, false));
        assertFalse(BoatDrop.landed(63, 63, true));
        assertTrue(BoatDrop.landed(63, 59, true));
    }
}
