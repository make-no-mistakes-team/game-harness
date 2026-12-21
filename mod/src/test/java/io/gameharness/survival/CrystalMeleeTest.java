package io.gameharness.survival;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class CrystalMeleeTest {
    @Test void bareRushIsRejectedAndCoveredStrikeRetainsAHealthReserve() {
        assertFalse(CrystalMelee.safeBlast(20, 3, 1, true));
        assertFalse(CrystalMelee.safeBlast(20, 3, .3, true));
        assertTrue(CrystalMelee.safeBlast(20, 3, 0, true));
        assertFalse(CrystalMelee.safeBlast(20, 3, 0, false));
        assertFalse(CrystalMelee.safeBlast(9, 3, 0, true));
        assertFalse(CrystalMelee.safeBlast(20, 3, Double.NaN, true));
    }

    @Test void bodyExposureUsesMultipleHeightsAndCoverMustShieldTheWholeBody() {
        Box body = new Box(-.3, 0, -.3, .3, 1.5, .3);
        assertEquals(1, CrystalMelee.exposure(body, p -> true));
        assertEquals(0, CrystalMelee.exposure(body, p -> false));
        double ankleCover = CrystalMelee.exposure(body, p -> p.y > .3);
        assertTrue(ankleCover > .5);
        assertFalse(CrystalMelee.safeBlast(20, 3, ankleCover, true));
    }

    @Test void coverFacesTheObservedCrystalAndDoesNotOccupyThePlayerColumn() {
        BlockPos feet = new BlockPos(-20, 80, 31);
        for (Direction direction : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
            Vec3d source = Vec3d.ofCenter(feet.offset(direction, 4).up(2));
            var cover = CrystalMelee.coverCells(feet, source);
            assertEquals(6, cover.size());
            assertTrue(cover.contains(feet.offset(direction, 2).up()));
            assertFalse(cover.stream().anyMatch(p -> p.getX() == feet.getX() && p.getZ() == feet.getZ()));
        }
    }
}
