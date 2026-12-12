package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class CanopyExitTest {
    private static final BlockPos FEET = new BlockPos(0, 76, 0);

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
