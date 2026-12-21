package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import org.junit.jupiter.api.Test;

final class LedgeExitTest {
    private static final BlockPos FEET = new BlockPos(0, 76, 0);

    @Test
    void lowFoliageBesideAPathIsOrdinaryWalkingEvenWithADropOnTheOtherSide() {
        for (int drop = 0; drop <= 1; drop++) {
            BlockPos path = FEET.east().down(drop + 1);
            assertFalse(LedgeExit.elevated(FEET, p -> {
                if (p.equals(path)) return LedgeExit.Cell.GROUND;
                if (p.equals(FEET.north().down()) || p.equals(FEET.south().down())) return LedgeExit.Cell.LEAF;
                return LedgeExit.Cell.OPEN;
            }));
        }
        assertNull(LedgeExit.choose(FEET, 0, 20, p -> p.equals(FEET.east().down())
            ? LedgeExit.Cell.GROUND : LedgeExit.Cell.OPEN));
    }

    @Test
    void aWitnessedLipCanStartAnExitButBroadFoliageOrAnUnknownNeighborCannot() {
        assertTrue(LedgeExit.elevated(FEET, p -> p.getX() == 1
            ? LedgeExit.Cell.OPEN : LedgeExit.Cell.BLOCKED));
        assertFalse(LedgeExit.elevated(FEET, p -> p.getY() == FEET.getY() - 1
            ? LedgeExit.Cell.LEAF : LedgeExit.Cell.OPEN));
        assertFalse(LedgeExit.elevated(FEET, p -> LedgeExit.Cell.BLOCKED));
    }

    @Test
    void crossingTheLeafEdgeWhileStillGroundedDoesNotCancelTheLowerLanding() {
        assertEquals(FEET, LedgeExit.supportContact(FEET.west(), new Box(-.4, 76, .2, .2, 77.8, .8),
            FEET.down()::equals));
        assertNull(LedgeExit.supportContact(FEET.west(), new Box(-.6, 76, .2, 0, 77.8, .8),
            FEET.down()::equals));
        BlockPos landing = FEET.west().down(3);
        assertTrue(LedgeExit.aboveLanding(FEET, landing));
        assertTrue(LedgeExit.aboveLanding(FEET.west(), landing));
        assertFalse(LedgeExit.aboveLanding(landing, landing));
        assertFalse(LedgeExit.aboveLanding(FEET.east(12), landing));
    }

    @Test
    void steppingBackAndForthAcrossALeafEdgeCannotRenewATrunkApproach() {
        var approach = new TaskRunner.TreeApproach();
        BlockPos trunk = FEET.east(8);
        assertTrue(approach.advance(trunk, FEET));
        assertTrue(approach.advance(trunk, FEET.east()));
        for (int i = 0; i < 180; i++) {
            if (!approach.advance(trunk, i % 2 == 0 ? FEET : FEET.east())) {
                assertTrue(approach.advance(FEET.west(7), FEET));
                return;
            }
        }
        fail("walking over the same block boundary must retire the stalled tree");
    }

    @Test
    void actualUphillProgressKeepsTheSameTreeAliveAcrossASlowClimb() {
        var approach = new TaskRunner.TreeApproach();
        BlockPos trunk = FEET.east(7).up(6);
        for (int i = 0; i < 240; i++) assertTrue(approach.advance(trunk, FEET.up(i / 48)));
    }

    @Test
    void aSkylightSeamCannotTradeAnUphillRouteForARememberedTree() {
        VanillaTags.load();
        var approach = new TaskRunner.TreeApproach();
        var travel = new TravelProgress();
        var sight = new Perception(null, false);
        travel.begin(FEET, null, 0);
        for (int i = 6; i >= 0; i--) {
            BlockPos stair = FEET.north(i).up(i);
            sight.recordObserved(stair.down(), Blocks.STONE.getDefaultState(), false);
            for (int j = 0; j <= 3; j++) sight.recordObserved(stair.up(j), Blocks.AIR.getDefaultState(), false);
            travel.observe(stair, true, 7 - i, 7 - i, true);
        }
        var route = travel.stairRoute(new Pathfinder(), sight, null, FEET, null, 8);
        assertNotNull(route);
        assertTrue(route.bestNode().getY() >= FEET.getY() + 4);
        approach.climbing(route);
        BlockPos distant = FEET.south(22).up(12);
        for (int i = 0; i < 12; i++) {
            boolean roofed = i % 2 == 0;
            BlockPos feet = roofed ? FEET : FEET.north();
            assertFalse(approach.canPursue(distant, feet, roofed, route));
        }
        assertTrue(approach.canPursue(distant, route.bestNode(), false, null));
        assertFalse(approach.canPursue(distant, FEET, true, null));
        assertTrue(approach.canPursue(FEET.east(4), FEET, true, null));
        approach.clear();
        assertTrue(approach.canPursue(distant, FEET, false, route));
    }

    @Test
    void anObservedLowerLeafIsOnlyAStepNotThePreferredLanding() {
        BlockPos exit = LedgeExit.choose(FEET, 0, 20, p -> {
            if (p.equals(FEET.east().down(2))) return LedgeExit.Cell.LEAF;
            if (p.equals(FEET.west().down(4))) return LedgeExit.Cell.GROUND;
            return LedgeExit.Cell.OPEN;
        });
        assertEquals(FEET.west().down(3), exit);
    }

    @Test
    void cliffExitRequiresWitnessedHeadroomAndAnUnbrokenTreadOnApproach() {
        assertNull(LedgeExit.choose(FEET, 0, 20, p -> {
            if (p.equals(FEET.east(2).down(3))) return LedgeExit.Cell.GROUND;
            if (p.equals(FEET.west().down(2))) return LedgeExit.Cell.BLOCKED;
            if (p.equals(FEET.west().down(3))) return LedgeExit.Cell.GROUND;
            return LedgeExit.Cell.OPEN;
        }));
    }

    @Test
    void neitherFullHealthNorAnUnobstructedViewJustifiesTakingDamage() {
        for (int height : new int[]{4, 5}) {
            LedgeExit.Probe ledge = p -> p.equals(FEET.east().down(height + 1))
                ? LedgeExit.Cell.GROUND : LedgeExit.Cell.OPEN;
            assertNull(LedgeExit.choose(FEET, 0, 20, ledge));
            assertEquals(FEET.north().down(2), LedgeExit.choose(FEET, 0, 20, p ->
                p.equals(FEET.north().down(3)) ? LedgeExit.Cell.LEAF : ledge.at(p)));
        }
    }

    @Test
    void preferTheShortStepAndRecheckAnExitUpToTheLip() {
        BlockPos step = FEET.east(2).down();
        LedgeExit.Probe path = p -> {
            if (p.equals(FEET.east().down())) return LedgeExit.Cell.LEAF;
            if (p.equals(step.down()) || p.equals(FEET.west().down(4))) return LedgeExit.Cell.GROUND;
            return LedgeExit.Cell.OPEN;
        };
        assertEquals(step, LedgeExit.choose(FEET, Math.PI, 20, path));
        assertTrue(LedgeExit.valid(FEET.east(), step, 20, path));
        for (BlockPos changed : new BlockPos[]{FEET.east().down(), step, step.up(2), step.down()}) {
            assertFalse(LedgeExit.valid(FEET, step, 20, p ->
                p.equals(changed) ? LedgeExit.Cell.BLOCKED : path.at(p)));
        }
        assertFalse(LedgeExit.valid(FEET, FEET.west().down(3), 5, path));
    }

    @Test
    void aLowerTreadCanBeExposedOnlyBesideThePlayerAndWithAWitnessedExit() {
        BlockPos edge = FEET.east().down();
        LedgeExit.Probe crown = p -> {
            if (p.equals(edge) || p.equals(FEET.down())) return LedgeExit.Cell.LEAF;
            if (p.equals(edge.down())) return LedgeExit.Cell.LEAF;
            if (p.equals(FEET.east(2).down(5))) return LedgeExit.Cell.GROUND;
            return LedgeExit.Cell.OPEN;
        };
        assertNull(LedgeExit.choose(FEET, 0, 20, crown));
        assertEquals(edge, LedgeExit.stepCut(FEET, 0, 20, crown, edge::equals));
        assertNull(LedgeExit.stepCut(FEET, 0, 20, crown, p -> false));
        for (BlockPos unavailable : new BlockPos[]{edge.down(), FEET.east(2).down(5)}) {
            assertNull(LedgeExit.stepCut(FEET, 0, 20, p ->
                p.equals(unavailable) ? LedgeExit.Cell.BLOCKED : crown.at(p), edge::equals));
        }
    }

    @Test
    void diagonalLandingNeedsBothShouldersClearBeforeLeavingTheCrown() {
        BlockPos landing = FEET.east().north().down(3);
        LedgeExit.Probe crown = p -> {
            if (p.equals(landing.down())) return LedgeExit.Cell.GROUND;
            if (p.equals(FEET.east().down()) || p.equals(FEET.north().down())) return LedgeExit.Cell.LEAF;
            return LedgeExit.Cell.OPEN;
        };
        assertEquals(landing, LedgeExit.choose(FEET, 0, 20, crown));
        assertNull(LedgeExit.choose(FEET, 0, 20, p ->
            p.equals(FEET.north().up()) ? LedgeExit.Cell.LEAF : crown.at(p)));
        assertNull(LedgeExit.choose(FEET, 0, 20, p ->
            p.equals(FEET.east().down()) ? LedgeExit.Cell.BLOCKED : crown.at(p)));
    }

    private static final LedgeExit.Risk HEALTHY = new LedgeExit.Risk(20, 20, 3, 1, false, false);

    private static Function<BlockPos, BlockState> logAbove(int height) {
        VanillaTags.load();
        return p -> {
            if (p.equals(FEET.down())) return Blocks.OAK_LOG.getDefaultState();
            if (p.equals(FEET.east().down(height + 1)) || p.equals(FEET.east(2).down(height + 1)))
                return Blocks.GRASS_BLOCK.getDefaultState();
            return Blocks.AIR.getDefaultState();
        };
    }

    @Test void onlyAnIsolatedSupportWithAnAffordableShortDropCanUseTheLastResort() {
        var scene = logAbove(5);
        var landing = FEET.east().down(5);
        assertNull(LedgeExit.choose(FEET, 0, 20, p -> LedgeExit.cell(scene.apply(p))));
        assertEquals(new LedgeExit.Drop(Direction.EAST, landing), LedgeExit.drop(FEET, HEALTHY, scene));
        assertEquals(FEET.east().down(4), LedgeExit.drop(FEET, HEALTHY, logAbove(4)).landing());
        assertNull(LedgeExit.drop(FEET, HEALTHY, logAbove(6)));
        assertNull(LedgeExit.drop(FEET, HEALTHY, logAbove(3)));
        for (var risk : new LedgeExit.Risk[]{
                new LedgeExit.Risk(17, 20, 3, 1, false, false),
                new LedgeExit.Risk(20, 9, 3, 1, false, false),
                new LedgeExit.Risk(20, 20, 2, 1, false, false),
                new LedgeExit.Risk(20, 20, 3, 1.3, false, false),
                new LedgeExit.Risk(20, 20, 3, 1, true, false),
                new LedgeExit.Risk(20, 20, 3, 1, false, true)})
            assertNull(LedgeExit.drop(FEET, risk, scene));
        for (BlockPos alternative : new BlockPos[]{FEET.north(), FEET.north().down(),
                FEET.north().down(2), FEET.north().down(4)}) {
            assertNull(LedgeExit.drop(FEET, HEALTHY, p -> alternative.equals(p)
                ? Blocks.STONE.getDefaultState() : scene.apply(p)));
        }
    }

    @Test void theActualColumnAndRunoutMustRemainWitnessedAndClearAtTakeoff() {
        var scene = logAbove(5);
        var landing = FEET.east().down(5);
        for (var missing : new BlockPos[]{landing.down(), landing, landing.up(), landing.up(3), landing.up(6),
                landing.east().down(), landing.east(), landing.east().up(), landing.east().up(4)}) {
            assertNull(LedgeExit.drop(FEET, HEALTHY, p -> ShortDrop.checked(p,
                pos -> pos.equals(missing) ? null : scene.apply(pos), pos -> {
                    assertNotEquals(missing, pos, "do not query unseen world cells");
                    return scene.apply(pos);
                })));
            assertNull(LedgeExit.drop(FEET, HEALTHY, p -> ShortDrop.checked(p, scene,
                pos -> pos.equals(missing) ? Blocks.LAVA.getDefaultState() : scene.apply(pos))));
        }
        for (var block : new net.minecraft.block.Block[]{Blocks.LAVA, Blocks.WATER, Blocks.MAGMA_BLOCK,
                Blocks.POINTED_DRIPSTONE, Blocks.FIRE, Blocks.COBWEB, Blocks.OAK_LEAVES, Blocks.SLIME_BLOCK,
                Blocks.OAK_FENCE, Blocks.SAND, Blocks.POWDER_SNOW, Blocks.SWEET_BERRY_BUSH}) {
            assertNull(LedgeExit.drop(FEET, HEALTHY, p -> p.equals(landing.down())
                ? block.getDefaultState() : scene.apply(p)));
        }
    }

    @Test void onlyAlignedWalkingCanLeaveTheLipAndTheNormalFootingGuardStillApplies() {
        var scene = logAbove(5);
        var landing = LedgeExit.drop(FEET, HEALTHY, scene).landing();
        var lip = Vec3d.ofBottomCenter(FEET).add(.63, 0, 0);
        assertTrue(ShortDrop.ready(lip, Vec3d.ZERO, lip, 3, false));
        assertFalse(ShortDrop.ready(lip, Vec3d.ZERO, lip, 13, false));
        assertFalse(ShortDrop.ready(lip, Vec3d.ZERO, lip, 0, true));
        assertFalse(ShortDrop.ready(lip.add(0, 0, .28), Vec3d.ZERO, lip, 0, false));
        assertFalse(ShortDrop.ready(lip, new Vec3d(0, .1, 0), lip, 0, false));
        var guard = new FootingGuard(scene, scene);
        assertEquals(FootingGuard.Action.EDGE, guard.check(lip, Vec3d.ZERO, 1, 0, false, false, null, true, 20));
        assertEquals(FootingGuard.Action.WALK, guard.check(lip, Vec3d.ZERO, 1, 0, false, false, landing, true, 20));
        assertEquals(FootingGuard.Action.WALK, guard.check(lip.add(.11, 0, 0), new Vec3d(.06, 0, 0),
            1, 0, false, false, landing, true, 20));
    }

    @Test void theSupportMaterialDoesNotChooseTheMethodAndAConnectedShelfStillWins() {
        var scene = logAbove(5);
        var landing = FEET.east().down(5);
        for (var material : new net.minecraft.block.Block[]{Blocks.STONE, Blocks.OAK_LOG, Blocks.OAK_PLANKS,
                Blocks.DIRT, Blocks.OAK_LEAVES}) {
            Function<BlockPos, BlockState> pillar = p -> p.equals(FEET.down())
                ? material.getDefaultState() : scene.apply(p);
            assertEquals(new LedgeExit.Drop(Direction.EAST, landing), LedgeExit.drop(FEET, HEALTHY, pillar));
            assertEquals(FEET, LedgeExit.support(FEET.east(), new Box(.81, 76, .2, 1.41, 77.8, .8),
                p -> LedgeExit.cell(pillar.apply(p))));
            assertNull(LedgeExit.drop(FEET, HEALTHY, p -> p.equals(FEET.west().down())
                ? material.getDefaultState() : pillar.apply(p)));
        }
        for (var unsafe : new net.minecraft.block.Block[]{Blocks.AIR, Blocks.GRAVEL, Blocks.OAK_FENCE,
                Blocks.STONE_SLAB, Blocks.MAGMA_BLOCK, Blocks.POWDER_SNOW, Blocks.ICE}) {
            assertNull(LedgeExit.drop(FEET, HEALTHY, p -> p.equals(FEET.down())
                ? unsafe.getDefaultState() : scene.apply(p)));
        }
    }

    @Test void aCliffOrRoofWithAVisibleLowerTreadUsesOrdinaryWalkingInsteadOfDamage() {
        var scene = logAbove(5);
        var step = FEET.west(2).down(2);
        Function<BlockPos, BlockState> roof = p -> p.equals(FEET.down()) || p.equals(FEET.west().down())
            || p.equals(step.down()) ? Blocks.STONE.getDefaultState() : scene.apply(p);
        assertEquals(step, LedgeExit.choose(FEET, Math.PI, 20, p -> LedgeExit.cell(roof.apply(p))));
        assertNull(LedgeExit.drop(FEET, HEALTHY, roof));
        assertNull(LedgeExit.choose(FEET, Math.PI, 20, p -> p.equals(step.up(3))
            ? LedgeExit.Cell.GROUND : LedgeExit.cell(roof.apply(p))));
        assertNull(LedgeExit.choose(FEET, Math.PI, 20, p -> p.equals(FEET.west().down())
            ? LedgeExit.Cell.OPEN : LedgeExit.cell(roof.apply(p))));
    }

    @Test void oneSolidSideCutRequiresBothSupportAndAnOnwardExit() {
        BlockPos side = FEET.north().down();
        BlockPos landing = side.north().down(3);
        LedgeExit.Probe cliff = p -> p.equals(side) || p.equals(side.down()) || p.equals(landing.down())
            || p.equals(FEET.down()) ? LedgeExit.Cell.GROUND : LedgeExit.Cell.OPEN;
        assertNull(LedgeExit.choose(FEET, 0, 20, cliff));
        assertEquals(side, LedgeExit.stepCut(FEET, 0, 20, cliff, side::equals));
        assertNull(LedgeExit.stepCut(FEET, 0, 20, cliff, p -> false));
        for (BlockPos missing : new BlockPos[]{side.down(), landing.down(), landing.up(2)}) {
            assertNull(LedgeExit.stepCut(FEET, 0, 20, p -> missing.equals(p)
                ? LedgeExit.Cell.BLOCKED : cliff.at(p), side::equals));
        }
    }

    @Test void inspectionSkipsClosedSidesAndAChangedCliffCanOfferADifferentLanding() {
        var scene = logAbove(5);
        LedgeExit.Probe oneLip = p -> p.getX() > 0 ? LedgeExit.cell(scene.apply(p)) : LedgeExit.Cell.BLOCKED;
        assertEquals(Direction.EAST, ShortDrop.inspectSide(FEET, Direction.NORTH, 1, oneLip));
        assertNull(ShortDrop.inspectSide(FEET, Direction.NORTH, 25, oneLip));
        var rejected = java.util.Set.of(FEET.east().down(5));
        assertNull(LedgeExit.drop(FEET, HEALTHY, scene, rejected, ignored -> false));
        Function<BlockPos, BlockState> alternate = p -> p.equals(FEET.south().down(6))
            || p.equals(FEET.south(2).down(6)) ? Blocks.STONE.getDefaultState() : scene.apply(p);
        assertEquals(FEET.south().down(5), LedgeExit.drop(FEET, HEALTHY, alternate, rejected, ignored -> false).landing());
        assertNull(LedgeExit.drop(FEET, HEALTHY, p -> p.equals(FEET.south(2).down(2))
            ? Blocks.STONE.getDefaultState() : alternate.apply(p), rejected, ignored -> false));
    }

    @Test void taskRunnerPreservesAConnectedRouteAndOpensTheSameWitnessedNotchAcrossMaterials() {
        for (var material : new LedgeExit.Cell[]{LedgeExit.Cell.GROUND, LedgeExit.Cell.LEAF}) {
            BlockPos notch = FEET.east().down();
            LedgeExit.Probe shelf = p -> {
                if (p.equals(FEET.down()) || p.equals(notch) || p.equals(notch.down())
                        || p.equals(FEET.north().down()) || p.equals(FEET.north(2).down())) return material;
                if (p.equals(FEET.east(2).down(5))) return LedgeExit.Cell.GROUND;
                return LedgeExit.Cell.OPEN;
            };
            assertEquals(TaskRunner.LedgeAction.KEEP_ROUTE,
                TaskRunner.ledgePlan(FEET, 0, 20, true, false, shelf, notch::equals).action());
            assertEquals(TaskRunner.LedgeAction.KEEP_ROUTE,
                TaskRunner.ledgePlan(FEET, -Math.PI / 2, 20, false, false, shelf, notch::equals).action());
            assertEquals(new TaskRunner.LedgePlan(TaskRunner.LedgeAction.CUT, notch),
                TaskRunner.ledgePlan(FEET, 0, 20, false, false, shelf, notch::equals));
            assertEquals(TaskRunner.LedgeAction.KEEP_ROUTE,
                TaskRunner.ledgePlan(FEET, 0, 20, false, false, shelf, ignored -> false).action());
            LedgeExit.Probe after = p -> p.equals(notch) ? LedgeExit.Cell.OPEN : shelf.at(p);
            assertEquals(new TaskRunner.LedgePlan(TaskRunner.LedgeAction.STEP, notch),
                TaskRunner.ledgePlan(FEET, 0, 20, true, true, after, ignored -> false));
        }
    }

    @Test void aConnectedLandingCanOnlyJustifyAFallAfterItsActualAlternativeWasExhausted() {
        var scene = logAbove(5);
        var other = FEET.west();
        Function<BlockPos, BlockState> shelf = p -> p.equals(other.down())
            ? Blocks.STONE.getDefaultState() : scene.apply(p);
        assertNull(LedgeExit.drop(FEET, HEALTHY, shelf));
        assertEquals(FEET.east().down(5), LedgeExit.drop(FEET, HEALTHY, shelf, java.util.Set.of(), other::equals).landing());
        assertNull(LedgeExit.drop(FEET, HEALTHY, p -> p.equals(other.north().down())
            ? Blocks.STONE.getDefaultState() : shelf.apply(p), java.util.Set.of(), other::equals));
    }

    @Test void aDustingOfSnowOverAFirmTreadIsStillAWalkableTread() {
        VanillaTags.load();
        assertEquals(LedgeExit.Cell.OPEN, LedgeExit.cell(Blocks.SNOW.getDefaultState()));
        assertEquals(LedgeExit.Cell.BLOCKED, LedgeExit.cell(Blocks.POWDER_SNOW.getDefaultState()));
    }
}
