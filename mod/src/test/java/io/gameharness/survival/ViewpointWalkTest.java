package io.gameharness.survival;

import static io.gameharness.survival.ViewpointWalk.Reason.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.function.Predicate;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class ViewpointWalkTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private static final BlockPos START = new BlockPos(-22, 38, 6);
    private static final Predicate<BlockPos> SAFE = p -> true;
    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();
    private final ViewpointWalk survey = new ViewpointWalk();

    private void see(BlockPos p, Block block) {
        sight.recordObserved(p, block.getDefaultState(), false);
    }

    private void tread(BlockPos p) {
        see(p.down(), Blocks.STONE);
        for (int i = 0; i <= 2; i++) see(p.up(i), Blocks.AIR);
    }

    // The observer starts against a solid wall. A passage runs past
    // the other side of a corner, then disappears beyond the last ray.
    private BlockPos corner(Direction side, Direction ahead, int rise) {
        tread(START);
        var turn = START.offset(side, 2).up(rise);
        tread(START.offset(side).up(rise));
        tread(turn);
        for (int i = 1; i <= 2; i++) tread(turn.offset(ahead, i));
        for (int i = 0; i <= 1; i++) for (int h = -1; h <= 3; h++)
            see(START.offset(side, i).offset(ahead).up(h), Blocks.GRANITE);
        return turn;
    }

    private ViewpointWalk.Result quote(BlockPos from) {
        return survey.find(sight, paths, from, Vec3d.ZERO, 6, 0, SAFE);
    }

    @Test void turnToTheWitnessedPassageThenConfirmInformationInsteadOfWalkingBackAndForth() {
        var turn = corner(Direction.WEST, Direction.SOUTH, 0);
        var view = quote(START);
        assertTrue(view.ready(), view.reason().toString());
        assertEquals(turn, view.plan().bestNode());
        assertEquals(turn.south(2).up(), view.focus());
        assertEquals(view, quote(START), "quoting must not spend the option");
        assertTrue(survey.valid(view, sight, 0, SAFE));
        assertFalse(survey.gained(view, sight, 0));
        survey.start(view);
        assertFalse(quote(START).ready());
        assertFalse(quote(turn).ready());
        assertFalse(survey.gained(view, sight, 0), "arrival alone confirms nothing");
        sight.recordObserved(turn.south(3).up(), Blocks.AIR.getDefaultState(), true);
        assertFalse(survey.gained(view, sight, 0), "a combat-only sample cannot settle the look");
        see(turn.south(3).up(), Blocks.STONE);
        assertTrue(survey.gained(view, sight, 0), "a sealed end answers a useful question too");
        assertFalse(quote(START).ready());
        survey.reset();
        assertFalse(quote(START).ready(), "a known wall is still a wall after reset");
    }

    @Test void anUnknownSideOfAVisibleDeadEndIsNotItselfAViewpoint() {
        tread(START);
        assertEquals(NO_REVERSIBLE_STEP, quote(START).reason());
        for (int i = 1; i <= 5; i++) tread(START.north(i));
        see(START.north(6), Blocks.BASALT);
        see(START.north(6).up(), Blocks.BASALT);
        assertEquals(NO_NEW_VIEW, quote(START).reason());
        assertEquals(NO_BUDGET, survey.find(sight, paths, START, Vec3d.ZERO, 0, 0, SAFE).reason());
        assertEquals(UNSAFE_START, survey.find(sight, paths, START, Vec3d.ZERO, 6, 2, SAFE).reason());
    }

    @Test void keepTheReturnOverASmallRiseAndRejectLateLossOfHeadroom() {
        var turn = corner(Direction.NORTH, Direction.EAST, -1);
        var view = quote(START);
        assertTrue(view.ready(), view.reason().toString());
        assertEquals(turn, view.plan().bestNode());
        assertEquals(Pathfinder.MoveKind.DROP, view.plan().steps().getFirst().kind());
        assertFalse(survey.find(sight, paths, START, Vec3d.ZERO, 1, 0, SAFE).ready());
        assertTrue(paths.search(sight, null, turn, Pathfinder.Goal.near(START, 0), TerrainPassage.WALK).complete());
        var landing = START.north().down();
        assertFalse(survey.valid(view, sight, 0, p -> !p.equals(landing)));
        see(landing.up(2), Blocks.STONE);
        assertFalse(survey.valid(view, sight, 0, SAFE));
        assertFalse(quote(START).ready());
        see(landing.up(2), Blocks.AIR);
        see(landing.down(), Blocks.STONE_SLAB);
        assertFalse(quote(START).ready(), "a nominal one-block drop may not be reversible");
        assertFalse(survey.valid(view, sight, 0, SAFE));
    }

    @Test void rejectedReturnCornerAndHazardsAreNeverBorrowedForTheView() {
        var turn = corner(Direction.EAST, Direction.SOUTH, 1);
        var view = quote(START);
        assertTrue(view.ready(), view.reason().toString());
        var memory = new RouteMemory();
        paths.setRouteMemory(memory);
        memory.block(new Pathfinder.Step(START.east().up(), START, Pathfinder.MoveKind.DROP,
            List.of(), List.of(), 9), 4);
        assertFalse(quote(START).ready());
        memory.expire(170);
        assertTrue(quote(START).ready());
        for (var hazard : List.of(Blocks.FIRE, Blocks.LAVA, Blocks.WATER, Blocks.NETHER_PORTAL, Blocks.COBWEB)) {
            see(turn, hazard);
            assertFalse(quote(START).ready());
            assertFalse(survey.valid(view, sight, 0, SAFE));
        }
        see(turn, Blocks.AIR);
        sight.recordObserved(turn.down(), Blocks.STONE.getDefaultState(), true);
        assertFalse(quote(START).ready());
    }

    @Test void aDoglegRevealsANewPassageOnlyAfterRoundingTheActualCorner() {
        var bend = START.east(2);
        var pad = bend.north(2);
        var last = START.north(2);
        for (var p : List.of(START, START.east(), bend, bend.north(), pad, pad.west(), last)) tread(p);
        for (var wall : List.of(START.north(), START.east().north(), bend.north(3), bend.east())) {
            see(wall, Blocks.STONE);
            see(wall.up(), Blocks.STONE);
        }
        var view = quote(START);
        assertTrue(view.ready(), view.reason().toString());
        assertEquals(last.up(), view.focus());
        assertEquals(pad, view.plan().bestNode());
        assertEquals(List.of(START.east(), bend, bend.north(), pad),
            view.plan().steps().stream().map(Pathfinder.Step::to).toList());
        assertFalse(survey.find(sight, paths, START, Vec3d.ZERO, 3, 0, SAFE).ready());
        assertFalse(survey.find(sight, paths, START, Vec3d.ZERO, 4, 0, p -> !p.equals(bend)).ready());
        assertTrue(survey.valid(view, sight, 0, SAFE));
        survey.start(view);
        replay(view.plan());
        assertFalse(survey.gained(view, sight, 0));
        assertFalse(quote(pad).ready());
        see(last.west().up(), Blocks.AIR);
        assertTrue(survey.gained(view, sight, 0));
        assertFalse(quote(START).ready());
        see(START.north().up(), Blocks.AIR);
        assertFalse(survey.valid(view, sight, 0, SAFE), "no reason to pace after the original wall opens");
    }

    // Keep the selected route and key/footing controller. Approximate
    // ground drag and use the step axis for the camera at each turn.
    private void replay(Pathfinder.Plan plan) {
        var guard = new FootingGuard(sight::getObserved, sight::getObserved);
        var drive = new Locomotion(guard, sight, new Motor.WorkStance());
        var pos = Vec3d.ofBottomCenter(START);
        var velocity = Vec3d.ZERO;
        int i = 0;
        for (int tick = 0; tick < 40; tick++) {
            var step = plan.steps().get(i);
            if (RouteExecutor.reached(pos, true, step, i == 1, i == 3)) {
                if (++i == plan.steps().size()) {
                    assertEquals(plan.bestNode(), BlockPos.ofFloored(pos));
                    return;
                }
                step = plan.steps().get(i);
            }
            float yaw = RouteExecutor.landingYaw(step);
            var target = RouteExecutor.cornerClearance(step, pos, velocity, sight::getObserved);
            if (target == null) target = RouteExecutor.computeLookaheadTarget(plan.steps(), i, false, null);
            var d = target.subtract(pos);
            drive.beginTick();
            drive.toward(Locomotion.Mode.ROUTE, d.horizontalLength(), (float) Math.toDegrees(Math.atan2(-d.x, d.z)),
                yaw, false, false, false, null);
            var keys = drive.resolve(new Locomotion.Body(pos, velocity, yaw, 20, true, false, false, false),
                false, false, false);
            assertFalse(keys.jump() || keys.sprint());
            var motion = velocity.add(keys.direction(yaw).multiply(.098));
            assertNotEquals(StridePassage.Clearance.BLOCKED, StridePassage.check(sight, pos, motion.x, motion.z));
            pos = pos.add(motion);
            assertTrue(LavaSurvey.tread(sight, BlockPos.ofFloored(pos)));
            velocity = motion.multiply(.546);
        }
        fail("did not reach the viewing position");
    }
}
