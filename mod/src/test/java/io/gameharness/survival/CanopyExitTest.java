package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;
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
        BlockPos landing = FEET.west().down(4);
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
    void acceptModestFallOnlyWithHealthToSpare() {
        CanopyExit.Probe ledge = p -> p.equals(FEET.east().down(6))
            ? CanopyExit.Cell.GROUND : CanopyExit.Cell.OPEN;
        assertNull(CanopyExit.choose(FEET, 0, 5, ledge));
        assertEquals(FEET.east().down(5), CanopyExit.choose(FEET, 0, 14, ledge));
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
