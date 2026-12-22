package io.gameharness.survival;

import static io.gameharness.survival.ShoreExit.Cell.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class BoatJourneyTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static final Vec3d DOCK = new Vec3d(.5, 63, .5);
    private static final BlockPos FEET = BlockPos.ofFloored(DOCK);
    private static final ShoreExit.Probe SEA = p -> p.getY() > 62 ? OPEN : p.getX() >= 1 ? WATER : SOLID;

    @Test void usingABoatStillNeedsMoreThanAnEnclosedPool() {
        assertNull(BoatCrossing.launch(DOCK, 0, true, p -> p.getX() > 5 && p.getY() == 62 ? SOLID : SEA.at(p)));
        assertTrue(BoatCrossing.launch(DOCK, 0, true, SEA).water().getX() >= 2);
    }

    @Test void passTheSideBeachAndThenLandOnTheActualFarBank() {
        ShoreExit.Probe coast = p -> p.getY() > 62 ? OPEN : p.getX() >= 160 || p.getZ() >= 2 ? SOLID : SEA.at(p);
        var launch = BoatCrossing.launch(DOCK, 0, true, coast);
        assertNotNull(launch);
        assertNotNull(BoatCrossing.nearbyLanding(DOCK.add(13, 0, 0), 62, 0, coast));
        for (int x = 4; x < 156; x++) {
            var decision = BoatCrossing.helm(DOCK.add(x, -.8, 0), launch, 0, 2, coast);
            assertNull(decision.bank(), "turned ashore at " + x);
            assertEquals(0, decision.bearing(), 1e-6);
        }
        var arrival = BoatCrossing.helm(DOCK.add(158.6, -.8, 0), launch, 0, 2, coast);
        assertEquals(FEET.east(160), arrival.bank());
    }

    @Test void angledLaunchReturnsToTheRequestedCourseOnceTheHullFits() {
        ShoreExit.Probe water = p -> p.getY() > 62 ? OPEN : p.getZ() >= 2 ? WATER : SOLID;
        var launch = BoatCrossing.launch(DOCK, 0, true, water);
        assertNotNull(launch);
        assertTrue(launch.bearing() > .4);
        assertEquals(0, launch.course(), 1e-6);
        var steer = BoatCrossing.helm(DOCK.add(6, -.8, 5), launch, launch.bearing(), 0, water);
        assertNull(steer.bank());
        assertEquals(0, steer.bearing(), 1e-6);
    }

    @Test void anUnexpectedShelfAtTheLaunchCanRescueAStalledBoatButIsNotAnArrivalOnDeparture() {
        var launch = BoatCrossing.launch(DOCK, 0, true, SEA);
        assertNotNull(launch);
        var pos = Vec3d.ofCenter(launch.water());
        ShoreExit.Probe shelf = p -> p.getY() > 62 ? OPEN : p.getX() > launch.water().getX() ? SOLID : WATER;
        assertNull(BoatCrossing.helm(pos, launch, 0, 0, shelf).bank());
        assertEquals(launch.water().east().up(), BoatCrossing.helm(pos, launch, 0, 25, shelf).bank());
    }

    private static Perception shore(boolean gap) {
        Perception sight = new Perception(null, false);
        for (int z = 0; z <= 9; z++) {
            if (gap && z == 4) continue;
            BlockPos p = FEET.south(z);
            sight.recordObserved(p.down(), Blocks.SAND.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(2), (z < 3 ? Blocks.STONE : Blocks.AIR).getDefaultState(), false);
        }
        for (int z = 8; z <= 12; z++) for (int x = 1; x <= 14; x++) {
            var p = FEET.south(z).east(x);
            sight.recordObserved(p.down(), Blocks.WATER.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
        sight.recordObserved(FEET.west().down(), Blocks.WATER.getDefaultState(), false);
        return sight;
    }

    @Test void aDryApproachCanLeaveARoofAndPassCloserWaterBehindTheOrder() {
        for (boolean gap : new boolean[]{true, false}) {
            var search = new BoatLaunch();
            var sight = shore(gap);
            var order = new TaskRunner.Task("use", TaskRunner.TaskKind.USE_ITEM, "boat", 1, FEET.east(140), true, "model");
            search.begin(order);
            ShoreExit.Probe terrain = p -> TaskRunner.terrainCell(sight.getObserved(p));
            var walk = search.approach(sight, FEET, 0, terrain, p -> true);
            if (gap) {
                assertNull(walk);
                continue;
            }
            assertNotNull(walk);
            assertTrue(search.owns(walk));
            assertTrue(walk.complete());
            var aligned = BoatCrossing.launch(Vec3d.ofBottomCenter(walk.bestNode()), 0, true, terrain);
            assertNotNull(aligned);
            assertEquals(0, aligned.bearing(), 1e-6);
            var closer = BoatCrossing.launch(Vec3d.ofBottomCenter(FEET.south(8)), 0, true, terrain);
            assertNotNull(closer, "the closer berth permits an oblique launch");
            assertTrue(Math.abs(closer.bearing()) > .1);
            for (var step : walk.steps()) {
                assertTrue(ShoreExit.dry(step.to(), terrain));
                assertTrue(step.toPlace().isEmpty() && step.toBreak().isEmpty());
            }
            var alternate = search.approach(sight, walk.bestNode(), 0, terrain, p -> true);
            assertTrue(alternate == null || alternate.bestNode().getSquaredDistance(walk.bestNode()) >= 9);
        }
    }

    @Test void aimAroundAPlantAndNeverAuthorizeItsSupportOrAnUnseenSecondHalf() {
        var hull = new Vec3d(2.4, 62.7, .5);
        var grass = new Box(1, 63, .3, 1.65, 63.95, .7);
        var eye = DOCK.add(0, 1.62, 0);
        assertTrue(grass.raycast(eye, hull).isPresent());
        var rim = BoatRecovery.aim(DOCK, eye, hull, 0, point -> grass.raycast(eye, point).isEmpty());
        assertNotNull(rim);
        assertTrue(grass.raycast(eye, rim).isEmpty());
        assertNull(BoatRecovery.aim(DOCK, eye, hull, 0, p -> false));
        var seen = new HashMap<BlockPos, BlockState>();
        var plant = Blocks.TALL_GRASS.getDefaultState();
        seen.put(FEET, plant.with(Properties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.LOWER));
        assertFalse(BoatRecovery.softMask(FEET, FEET.down(), seen::get, seen::get));
        seen.put(FEET.up(), plant.with(Properties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER));
        seen.put(FEET.up(2), Blocks.AIR.getDefaultState());
        assertTrue(BoatRecovery.softMask(FEET, FEET.down(), seen::get, seen::get));
        assertFalse(BoatRecovery.softMask(FEET, FEET, seen::get, seen::get));
        assertFalse(BoatRecovery.softMask(FEET, FEET.down(), seen::get, p -> Blocks.STONE.getDefaultState()));
        for (var block : new net.minecraft.block.Block[]{Blocks.TORCH, Blocks.SAND, Blocks.OAK_DOOR, Blocks.WHEAT}) {
            seen.put(FEET, block.getDefaultState());
            assertFalse(BoatRecovery.softMask(FEET, FEET.down(), seen::get, seen::get));
        }
    }

    @Test void preferADryLeanThenReachTheFloatingDropAndClimbBackOut() {
        var close = DOCK.add(1.45, -.12, 0);
        var lean = BoatRecovery.reach(DOCK, close, FEET, Math.PI, false, SEA);
        assertNotNull(lean);
        assertFalse(lean.enterWater());
        assertEquals(FEET, BlockPos.ofFloored(lean.point()));
        var floating = DOCK.add(1.92, -.12, 0);
        var step = BoatRecovery.reach(DOCK, floating, FEET, Math.PI, false, SEA);
        assertNotNull(step);
        assertTrue(step.enterWater());
        assertEquals(floating, step.point());
        var contact = DOCK.add(1.2, -.4, 0);
        assertNull(BoatRecovery.reach(contact, floating, FEET, Math.PI, true, SEA).point());
        var exit = new ShoreExit();
        exit.land(FEET, Math.PI, 40);
        assertEquals(FEET, exit.tick(contact, true, false, 40, 0, SEA).target());
        assertEquals(FEET.west(), exit.tick(DOCK, false, true, 44, 0, SEA).target());
    }

    @Test void doNotFollowADropOffAHighLipThroughUnseenWaterOrOntoAnIsolatedBlock() {
        var target = DOCK.add(2, -.1, 0);
        assertNull(BoatRecovery.reach(DOCK.add(0, 1, 0), target, FEET.up(), Math.PI, false, SEA));
        assertNull(BoatRecovery.reach(DOCK, DOCK.add(4, 0, 0), FEET, Math.PI, false, SEA));
        for (var p : new BlockPos[]{FEET.west(), FEET.east(), FEET.east().down(), FEET.east(2).up()}) {
            assertNull(BoatRecovery.reach(DOCK, target, FEET, Math.PI, false, at -> at.equals(p) ? BLOCKED : SEA.at(at)));
        }
    }
}
