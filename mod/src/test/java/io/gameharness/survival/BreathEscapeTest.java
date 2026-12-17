package io.gameharness.survival;

import static io.gameharness.survival.FloodResponse.Cell.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class BreathEscapeTest {
    private final BlockPos feet = new BlockPos(4, 57, 8);
    private final FloodResponse flood = new FloodResponse();
    private final BreathEscape escape = new BreathEscape();
    private final Map<BlockPos, FloodResponse.Cell> seen = new HashMap<>();

    private FloodResponse.Cell sight(BlockPos p) { return seen.getOrDefault(p, UNKNOWN); }
    private BlockPos swim(double y, int tick) {
        return escape.step(new Vec3d(4.5, y, 8.5), tick, flood, this::sight);
    }

    @Test void surfacingOwnsTheRefillAndRejectsTheOriginalDiveNotTheWholeStaircase() {
        BlockPos entry = feet.down(8);
        assertFalse(flood.needsAir(entry, true, 299, 300, false));
        assertTrue(flood.needsAir(feet, true, 249, 300, false));
        assertTrue(flood.needsAir(feet.south(), false, 253, 300, false));
        assertTrue(flood.needsAir(feet, true, 252, 300, false), "a partial breath must not release movement");
        assertFalse(flood.takeBreathRecovery());
        for (int air = 256; air < 300; air += 4) {
            assertTrue(flood.needsAir(feet.south(), false, air, 300, false));
        }
        assertFalse(flood.needsAir(feet.south(), false, 300, 300, false));
        assertTrue(flood.takeBreathRecovery());
        assertFalse(flood.takeBreathRecovery());
        assertTrue(flood.blocks(drop(entry)));
        assertTrue(flood.blocks(drop(feet)));
        assertFalse(flood.blocks(drop(entry.east(3))));
        assertFalse(flood.blocks(drop(entry.down(5))));
        flood.advance(500);
        assertFalse(flood.blocks(drop(entry)));
    }

    @Test void aSingleFullAirSampleDoesNotReleaseAndDeathClearsTheCommitment() {
        assertTrue(flood.needsAir(feet, true, 299, 300, true));
        assertTrue(flood.needsAir(feet, false, 300, 300, false));
        assertTrue(flood.needsAir(feet, true, 299, 300, false));
        flood.reset();
        assertFalse(flood.needsAir(feet, false, 300, 300, false));
        assertFalse(flood.takeBreathRecovery());
        assertFalse(flood.blocks(drop(feet)));
    }

    @Test void bobbingAcrossABlockBoundarySwitchesFromAnUnreachableSurfaceToAConnectedSideExit() {
        for (int dy = -1; dy <= 2; dy++) seen.put(feet.up(dy), WATER);
        seen.put(feet.up(3), AIR);
        for (int dx = 1; dx <= 3; dx++) {
            seen.put(feet.east(dx), WATER);
            seen.put(feet.east(dx).up(), dx == 3 ? AIR : WATER);
        }
        assertEquals(feet.up(), swim(57.1, 0));
        for (int i = 1; i < 16; i++) swim(i % 2 == 0 ? 57.2 : 56.9, i);
        assertEquals(feet.east(), swim(57.1, 16));
        seen.put(feet.east().up(), UNSAFE);
        assertNotEquals(feet.east(), swim(57.1, 17), "a changed exit must invalidate the stroke");
    }

    @Test void aRealReturnUnderAnOverhangRemainsAvailableEvenAfterALongAscent() {
        for (int dy = -7; dy <= 1; dy++) seen.put(feet.up(dy), WATER);
        seen.put(feet.up(2), WALL);
        seen.put(feet.down(6).south(), WATER);
        seen.put(feet.down(5).south(), AIR);
        assertEquals(feet.down(), swim(57.1, 100));
        for (int i = 1; i <= 6; i++) {
            BlockPos expected = i == 6 ? feet.down(6).south() : feet.down(i + 1);
            assertEquals(expected, swim(57.1 - i, 100 + 11 * i));
        }
    }

    @Test void aSealedCeilingCallsForACutNotAnUnseenOrUnsupportedExit() {
        seen.put(feet, WATER);
        seen.put(feet.up(), WATER);
        seen.put(feet.up(2), WALL);
        seen.put(feet.up(3), AIR);
        seen.put(feet.west(), AIR);
        seen.put(feet.west().up(), AIR);
        assertNull(swim(57.1, 0));
        seen.put(feet.west().down(), WALL);
        assertEquals(feet.west(), swim(57.1, 1));
    }

    @Test void commitsToAReachableRoofWhileMiningProgressesThenSwitchesIfDamageStops() {
        BlockPos roof = feet.up(3), side = feet.east().up();
        seen.put(feet.up(2), WATER);
        seen.put(roof, WALL);
        seen.put(side, WALL);
        assertEquals(roof, escape.startCut(feet, 1, flood, this::sight, p -> true));
        assertEquals(roof, escape.continuingCut(20, 0.1f, p -> true));
        assertEquals(roof, escape.continuingCut(40, 0.3f, p -> true));
        assertNull(escape.continuingCut(65, 0.2f, p -> true));
        assertEquals(side, escape.startCut(feet, 65, flood, this::sight, p -> true));
        assertNull(escape.continuingCut(66, 0.4f, p -> false), "a changed face cancels the cut");
    }

    @Test void neverCutsThroughAnUnknownGapOrOpensAnUnsupportedDrop() {
        seen.put(feet.up(3), WALL);
        seen.put(feet.south().up(), AIR);
        seen.put(feet.south(), WALL);
        assertNull(escape.startCut(feet, 1, flood, this::sight, p -> true));
        seen.put(feet.south().down(), WALL);
        assertEquals(feet.south(), escape.startCut(feet, 2, flood, this::sight, p -> true));
    }

    private static Pathfinder.Step drop(BlockPos to) {
        return new Pathfinder.Step(to.south().up(), to, Pathfinder.MoveKind.DROP, List.of(), List.of(), 10);
    }
}
