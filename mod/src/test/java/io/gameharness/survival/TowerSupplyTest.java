package io.gameharness.survival;

import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class TowerSupplyTest {
    @Test void lowStockStartsOneRestockRatherThanAlternatingAfterEveryBlock() {
        assertTrue(TowerSupply.needsStone(3, false));
        assertFalse(TowerSupply.needsStone(25, false));
        assertTrue(TowerSupply.needsStone(25, true));
        assertFalse(TowerSupply.needsStone(40, true));
    }

    @Test void followAOneBlockSeamWithoutUndercuttingThePlayerOrDiggingDownward() {
        BlockPos feet = new BlockPos(-8, 61, 19);
        assertTrue(TowerSupply.adjacent(feet, feet.east().down(), 60));
        assertFalse(TowerSupply.adjacent(feet, feet.down(), 60));
        assertTrue(TowerSupply.adjacent(feet.down(), feet.east().down(), 60));
        assertFalse(TowerSupply.adjacent(feet.down(), feet.east().down(2), 60));
        assertFalse(TowerSupply.adjacent(feet, feet.east(2).down(), 60));
        assertFalse(TowerSupply.adjacent(feet.up(), feet.east().down(), 60));
    }
}
