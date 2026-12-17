package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import org.junit.jupiter.api.Test;

final class CanopyExitTest {
    private static final BlockPos FEET = new BlockPos(0, 76, 0);

    @Test
    void lowFoliageBesideAPathIsOrdinaryWalkingEvenWithADropOnTheOtherSide() {
        for (int drop = 0; drop <= 1; drop++) {
            BlockPos path = FEET.east().down(drop + 1);
            assertFalse(CanopyExit.elevated(FEET, p -> {
                if (p.equals(path)) return CanopyExit.Cell.GROUND;
                if (p.equals(FEET.north().down()) || p.equals(FEET.south().down())) return CanopyExit.Cell.LEAF;
                return CanopyExit.Cell.OPEN;
            }));
        }
        assertNull(CanopyExit.choose(FEET, 0, 20, p -> p.equals(FEET.east().down())
            ? CanopyExit.Cell.GROUND : CanopyExit.Cell.OPEN));
    }

    @Test
    void aWitnessedLipOrBroadCrownCanStartAnExitButAnUnknownNeighborCannot() {
        assertTrue(CanopyExit.elevated(FEET, p -> p.getX() == 1
            ? CanopyExit.Cell.OPEN : CanopyExit.Cell.BLOCKED));
        assertTrue(CanopyExit.elevated(FEET, p -> p.getY() == FEET.getY() - 1
            ? CanopyExit.Cell.LEAF : CanopyExit.Cell.OPEN));
        assertFalse(CanopyExit.elevated(FEET, p -> CanopyExit.Cell.BLOCKED));
    }

    @Test
    void crossingTheLeafEdgeWhileStillGroundedDoesNotCancelTheLowerLanding() {
        assertEquals(FEET, CanopyExit.leafContact(FEET.west(), new Box(-.4, 76, .2, .2, 77.8, .8),
            FEET.down()::equals));
        assertNull(CanopyExit.leafContact(FEET.west(), new Box(-.6, 76, .2, 0, 77.8, .8),
            FEET.down()::equals));
        BlockPos landing = FEET.west().down(3);
        assertTrue(CanopyExit.aboveLanding(FEET, landing));
        assertTrue(CanopyExit.aboveLanding(FEET.west(), landing));
        assertFalse(CanopyExit.aboveLanding(landing, landing));
        assertFalse(CanopyExit.aboveLanding(FEET.east(12), landing));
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
        BlockPos exit = CanopyExit.choose(FEET, 0, 20, p -> {
            if (p.equals(FEET.east().down(2))) return CanopyExit.Cell.LEAF;
            if (p.equals(FEET.west().down(4))) return CanopyExit.Cell.GROUND;
            return CanopyExit.Cell.OPEN;
        });
        assertEquals(FEET.west().down(3), exit);
    }

    @Test
    void cliffExitRequiresWitnessedHeadroomAndAnUnbrokenTreadOnApproach() {
        assertNull(CanopyExit.choose(FEET, 0, 20, p -> {
            if (p.equals(FEET.east(2).down(3))) return CanopyExit.Cell.GROUND;
            if (p.equals(FEET.west().down(2))) return CanopyExit.Cell.BLOCKED;
            if (p.equals(FEET.west().down(3))) return CanopyExit.Cell.GROUND;
            return CanopyExit.Cell.OPEN;
        }));
    }

    @Test
    void neitherFullHealthNorAnUnobstructedViewJustifiesTakingDamage() {
        for (int height : new int[]{4, 5}) {
            CanopyExit.Probe ledge = p -> p.equals(FEET.east().down(height + 1))
                ? CanopyExit.Cell.GROUND : CanopyExit.Cell.OPEN;
            assertNull(CanopyExit.choose(FEET, 0, 20, ledge));
            assertEquals(FEET.north().down(2), CanopyExit.choose(FEET, 0, 20, p ->
                p.equals(FEET.north().down(3)) ? CanopyExit.Cell.LEAF : ledge.at(p)));
        }
    }

    @Test
    void preferTheShortStepAndRecheckAnExitUpToTheLip() {
        BlockPos step = FEET.east(2).down();
        CanopyExit.Probe path = p -> {
            if (p.equals(FEET.east().down())) return CanopyExit.Cell.LEAF;
            if (p.equals(step.down()) || p.equals(FEET.west().down(4))) return CanopyExit.Cell.GROUND;
            return CanopyExit.Cell.OPEN;
        };
        assertEquals(step, CanopyExit.choose(FEET, Math.PI, 20, path));
        assertTrue(CanopyExit.valid(FEET.east(), step, 20, path));
        for (BlockPos changed : new BlockPos[]{FEET.east().down(), step, step.up(2), step.down()}) {
            assertFalse(CanopyExit.valid(FEET, step, 20, p ->
                p.equals(changed) ? CanopyExit.Cell.BLOCKED : path.at(p)));
        }
        assertFalse(CanopyExit.valid(FEET, FEET.west().down(3), 5, path));
    }

    @Test
    void aLowerTreadCanBeExposedOnlyBesideThePlayerAndWithAWitnessedExit() {
        BlockPos edge = FEET.east().down();
        CanopyExit.Probe crown = p -> {
            if (p.equals(edge) || p.equals(FEET.down())) return CanopyExit.Cell.LEAF;
            if (p.equals(edge.down())) return CanopyExit.Cell.LEAF;
            if (p.equals(FEET.east(2).down(5))) return CanopyExit.Cell.GROUND;
            return CanopyExit.Cell.OPEN;
        };
        assertNull(CanopyExit.choose(FEET, 0, 20, crown));
        assertEquals(edge, CanopyExit.stepCut(FEET, 0, 20, crown, edge::equals));
        assertNull(CanopyExit.stepCut(FEET, 0, 20, crown, p -> false));
        for (BlockPos unavailable : new BlockPos[]{edge.down(), FEET.east(2).down(5)}) {
            assertNull(CanopyExit.stepCut(FEET, 0, 20, p ->
                p.equals(unavailable) ? CanopyExit.Cell.BLOCKED : crown.at(p), edge::equals));
        }
    }

    @Test
    void diagonalLandingNeedsBothShouldersClearBeforeLeavingTheCrown() {
        BlockPos landing = FEET.east().north().down(3);
        CanopyExit.Probe crown = p -> {
            if (p.equals(landing.down())) return CanopyExit.Cell.GROUND;
            if (p.equals(FEET.east().down()) || p.equals(FEET.north().down())) return CanopyExit.Cell.LEAF;
            return CanopyExit.Cell.OPEN;
        };
        assertEquals(landing, CanopyExit.choose(FEET, 0, 20, crown));
        assertNull(CanopyExit.choose(FEET, 0, 20, p ->
            p.equals(FEET.north().up()) ? CanopyExit.Cell.LEAF : crown.at(p)));
        assertNull(CanopyExit.choose(FEET, 0, 20, p ->
            p.equals(FEET.east().down()) ? CanopyExit.Cell.BLOCKED : crown.at(p)));
    }
}
