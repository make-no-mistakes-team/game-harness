package io.gameharness.survival;

import static io.gameharness.survival.ShoreExit.Cell.*;
import static org.junit.jupiter.api.Assertions.*;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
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

    @Test void recoverABoatBesideTheBeachButDoNotFollowItOutToSea() {
        var bank = BlockPos.ofFloored(BEACH);
        ShoreExit.Probe beach = p -> p.getY() > 62 ? OPEN : p.getX() > 0 ? WATER : SOLID;
        var boat = new Vec3d(1.95, 62.9, .5);
        assertTrue(BoatCrossing.edgePickup(BEACH, boat, bank, beach));
        assertFalse(BoatCrossing.edgePickup(BEACH, boat.add(1, 0, 0), bank, beach));
        assertFalse(BoatCrossing.edgePickup(BEACH, boat, bank,
            p -> p.equals(bank.east()) ? BLOCKED : beach.at(p)));
        assertFalse(BoatCrossing.edgePickup(BEACH.add(1, 0, 0), boat, bank, beach));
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
    void chooseAHullOnlyForAWideUnobstructedReachWithRoomToGetInland() {
        ShoreExit.Probe river = p -> p.getY() > 62 ? OPEN : p.getX() > 0 && p.getX() < 15 ? WATER : SOLID;
        BlockPos bank = new BlockPos(15, 63, 4);
        var launch = BoatCrossing.channelLaunch(BEACH, bank, 62, river);
        assertNotNull(launch);
        assertEquals(Math.atan2(4, 15), launch.bearing(), 0.001);
        assertNull(BoatCrossing.channelLaunch(BEACH, bank.west(10), 62, river));
        assertNull(BoatCrossing.channelLaunch(BEACH, bank, 62, p -> p.getX() == 8 ? BLOCKED : river.at(p)));
        assertNull(BoatCrossing.landing(new Vec3d(13.5, 62.9, 4.5), 62, 0,
            p -> p.getX() >= 16 ? BLOCKED : river.at(p)));
    }

    @Test void secondDryTreadCanBeUsedToReachTheFirstClearLaunch() {
        ShoreExit.Probe shallows = p -> p.getY() > 62 ? OPEN : p.getZ() < 3 ? SOLID : WATER;
        Vec3d pos = new Vec3d(0.3, 63, 0.6);
        var launch = BoatCrossing.launch(pos, Math.PI / 2, false, shallows);
        assertNotNull(launch);
        assertEquals(3, launch.water().getZ());
        assertEquals(Math.PI / 2, launch.bearing(), 1e-6);
        assertEquals(BlockPos.ofFloored(pos).south(), BoatCrossing.bankStep(BlockPos.ofFloored(pos), launch.water(), shallows));
        assertNull(BoatCrossing.launch(pos, Math.PI / 2, false,
            p -> p.getZ() == 4 && p.getY() == 64 ? BLOCKED : shallows.at(p)));
    }

    @Test void anObliqueRunoutCanBeReachedEvenWhenTheBowFacesACliff() {
        ShoreExit.Probe rocky = p -> {
            if (p.getX() >= 3 && p.getZ() == 0) return SOLID;
            if (p.getY() > 62) return OPEN;
            return p.getX() >= 3 ? SOLID : WATER;
        };
        assertNull(BoatCrossing.landing(BEACH, 62, 0, rocky));
        BlockPos landing = BoatCrossing.nearbyLanding(BEACH, 62, 0, rocky);
        assertNotNull(landing);
        assertEquals(3, landing.getX());
        assertNotEquals(0, landing.getZ());
        assertNull(BoatCrossing.nearbyLanding(BEACH, 62, 0,
            p -> p.getX() == 1 ? BLOCKED : rocky.at(p)));
    }

    @Test void sightOfARaisedBankDoesNotDependOnSeeingThroughItsTopBlock() {
        ShoreExit.Probe shelf = p -> {
            if (p.getX() < 3) return p.getY() == 62 ? WATER : OPEN;
            if (p.getY() == 63) return SOLID;
            return p.getY() > 63 ? OPEN : BLOCKED;
        };
        assertEquals(new BlockPos(3, 64, 0), BoatCrossing.landing(BEACH, 62, 0, shelf));
        assertNull(BoatCrossing.landing(BEACH, 62, 0,
            p -> p.equals(new BlockPos(4, 63, 0)) ? BLOCKED : shelf.at(p)));
    }

    @Test
    void doNotDismountTowardAnUnwitnessedOrUnjumpableShelf() {
        for (var cell : new ShoreExit.Cell[] { SOLID, BLOCKED }) {
            assertNull(BoatCrossing.landing(BEACH, 62, 0, p -> p.getX() >= 2 ? cell : p.getY() > 62 ? OPEN : WATER));
        }
    }

    @Test
    void raisedBankNeedsAnOffCenterHitClearOfTheLipAndWithinBoardingReach() {
        Vec3d eye = new Vec3d(0, 65.62, 0.5);
        BlockPos firstWater = new BlockPos(1, 62, 0);
        Vec3d target = BoatCrossing.findAim(eye, firstWater, 8.0 / 9, 4.5, 3,
            p -> BoatCrossing.hull(p).minX > 1);
        assertNotNull(target);
        assertTrue(target.x > 1.6875);
        assertTrue(eye.distanceTo(BoatCrossing.boardingPoint(eye, target)) < 3);
        // The item reaches the next column, but the entity crosshair cannot.
        assertNull(BoatCrossing.findAim(eye, firstWater.east(), 8.0 / 9, 4.5, 3, p -> true));
    }

    @Test
    void whenTheBankHidesTheRimStepToItsEdgeBeforeSpendingTheBoat() {
        BlockPos water = new BlockPos(1, 62, 0);
        Box lip = new Box(0, 62, 0, 1, 64, 1);
        Vec3d pos = new Vec3d(0.05, 64, 0.5);
        Vec3d eye = pos.add(0, 1.62, 0);
        Vec3d point = new Vec3d(1.8, 62 + 8.0 / 9, 0.5);
        assertTrue(lip.raycast(eye, point).isEmpty());
        assertTrue(lip.raycast(eye, BoatCrossing.boardingPoint(eye, point)).isPresent());
        Vec3d step = BoatCrossing.approach(pos, water,
            p -> p.getX() != 0 ? BLOCKED : p.getY() < 64 ? SOLID : OPEN);
        assertNotNull(step);
        assertEquals(BlockPos.ofFloored(pos), BlockPos.ofFloored(step));
        Vec3d closer = step.add(0, 1.62, 0);
        assertTrue(lip.raycast(closer, BoatCrossing.boardingPoint(closer, point)).isEmpty());
    }

    @Test
    void steeringBrakesAQuickTurnAcrossTheYawBoundary() {
        assertTrue(BoatCrossing.steeringError(12, -177, -177) > 5);
        assertTrue(BoatCrossing.steeringError(12, -177, 178) < -5);
        assertTrue(BoatCrossing.steeringError(-12, 177, -178) > 5);
    }

    @Test
    void explicitCourseDoesNotTurnBackToWaterBehindTheDestination() {
        ShoreExit.Probe westBay = p -> p.getY() > 62 ? OPEN : p.getX() < 0 ? WATER : SOLID;
        assertNull(BoatCrossing.launch(BEACH, 0, true, westBay));
        assertNotNull(BoatCrossing.launch(BEACH, Math.PI, true, westBay));
    }

    @Test
    void onlyAnUnobstructedWaterTopIsAPlacement() {
        BlockPos cell = new BlockPos(2, 62, 0);
        Vec3d top = Vec3d.ofBottomCenter(cell).add(0, 8.0 / 9, 0);
        assertTrue(BoatCrossing.matchesTop(new BlockHitResult(top, Direction.UP, cell, false), cell));
        assertFalse(BoatCrossing.matchesTop(new BlockHitResult(top, Direction.WEST, cell, false), cell));
        assertFalse(BoatCrossing.matchesTop(new BlockHitResult(top, Direction.UP, cell.west(), false), cell));
        assertFalse(BoatCrossing.matchesTop(BlockHitResult.createMissed(top, Direction.UP, cell), cell));
        assertNull(BoatCrossing.findAim(BEACH.add(0, 1.62, 0), cell, 8.0 / 9, 4.5, 3, p -> false));
    }

    @Test
    void repositionUsesOnlyWitnessedDryFootingAndHeadroom() {
        BlockPos feet = new BlockPos(0, 64, 0);
        BlockPos water = new BlockPos(3, 62, 0);
        ShoreExit.Probe step = p -> p.getX() != 1 || p.getZ() != 0 ? BLOCKED : p.getY() > 62 ? OPEN : SOLID;
        assertEquals(feet.east().down(), BoatCrossing.bankStep(feet, water, step));
        assertNull(BoatCrossing.bankStep(feet, water, p -> p.getY() == 65 ? BLOCKED : step.at(p)));
        assertNull(BoatCrossing.bankStep(feet, water, p -> p.getY() == 62 ? WATER : OPEN));
    }

    @Test
    void boardingRequiresAFreshHullAtTheActualHitAndAConsumedBoat() {
        Vec3d contact = new Vec3d(2.4, 62.89, 0.6);
        Vec3d floating = contact.add(0, -0.46, 0);
        assertTrue(BoatCrossing.newHull(contact, floating, 5, 6, 2, 1));
        assertFalse(BoatCrossing.newHull(contact, floating, 5, 6, 2, 2));
        assertFalse(BoatCrossing.newHull(contact, floating, 80, 6, 2, 1));
        assertFalse(BoatCrossing.newHull(contact, floating.add(1.2, 0, 0), 5, 6, 2, 1));
    }

    @Test
    void landAtASingleRaisedLipButNotATwoBlockWallOrCoveredChannel() {
        var lip = new BlockPos(2, 64, 0);
        ShoreExit.Probe bank = p -> p.getX() >= 2 ? p.getY() < 64 ? SOLID : OPEN : p.getY() == 62 ? WATER : OPEN;
        assertEquals(lip, BoatCrossing.landing(BEACH, 62, 0, bank));
        assertNull(BoatCrossing.landing(BEACH, 62, 0, p -> p.equals(lip) ? SOLID : bank.at(p)));
        assertNull(BoatCrossing.landing(BEACH, 62, 0, p -> p.equals(new BlockPos(1, 63, 0)) ? BLOCKED : bank.at(p)));
    }
}
