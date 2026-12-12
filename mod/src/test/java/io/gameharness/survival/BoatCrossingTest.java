package io.gameharness.survival;

import static io.gameharness.survival.ShoreExit.Cell.*;
import static org.junit.jupiter.api.Assertions.*;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class BoatCrossingTest {
    private static final Vec3d BEACH = new Vec3d(0.5, 63, 0.5);

    @Test
    void anIsolatedPuddleOrCoveredWaterIsNotALaunch() {
        assertNull(BoatCrossing.launch(BEACH, 0, false, p -> p.getY() == 62 && p.getX() == 2 ? WATER : OPEN));
        assertNull(BoatCrossing.launch(BEACH, 0, true, p -> p.getY() == 62 ? WATER : BLOCKED));
        assertNull(BoatCrossing.launch(BEACH, 0, false, p -> p.getX() > 5 && p.getY() == 62 ? WATER : OPEN));
    }

    @Test
    void crossWideWaterInTravelDirectionAndDoNotBoatBackFromTheFarSide() {
        ShoreExit.Probe water = p -> p.getY() > 62 ? OPEN : p.getX() > 0 && p.getX() < 24 ? WATER : SOLID;
        var launch = BoatCrossing.launch(BEACH, 0, false, water);
        assertNotNull(launch);
        assertTrue(launch.water().getX() >= 2);
        assertEquals(0, launch.bearing(), 0.001);
        assertNull(BoatCrossing.launch(BEACH.add(24, 0, 0), 0, false, water));
        assertEquals(new BlockPos(24, 63, 0), BoatCrossing.landing(new Vec3d(22.5, 62.9, 0.5), 62, 0, water));
        assertNull(BoatCrossing.landing(new Vec3d(2.5, 62.9, 0.5), 62, 0, water));
    }

    @Test
    void doNotDismountTowardAnUnwitnessedOrUnjumpableShelf() {
        for (var cell : new ShoreExit.Cell[] { SOLID, BLOCKED }) {
            assertNull(BoatCrossing.landing(BEACH, 62, 0, p -> p.getX() >= 2 ? cell : p.getY() > 62 ? OPEN : WATER));
        }
    }
}
