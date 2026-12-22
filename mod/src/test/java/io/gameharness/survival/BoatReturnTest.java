package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import net.minecraft.block.Blocks;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class BoatReturnTest {
    private static final BlockPos FEET = new BlockPos(-17, 69, 24);
    private static final Vec3d HULL = Vec3d.ofBottomCenter(FEET).add(6.25, -.45, 0);

    @BeforeAll static void setup() { VanillaTags.load(); }

    private static Task order(TaskKind kind, String what) {
        return new Task("next", kind, what, 1, null, true, "model");
    }

    @Test void onlyACompatibleBoatRequestCanTakeOverTheLocalReturn() {
        assertTrue(BoatReturn.requested(order(CRAFT, "boat"), Items.OAK_BOAT));
        assertTrue(BoatReturn.requested(order(USE_ITEM, "minecraft:oak_boat"), Items.OAK_BOAT));
        assertTrue(BoatReturn.requested(order(CRAFT, "boat"), Items.BIRCH_BOAT));
        assertFalse(BoatReturn.requested(order(CRAFT, "oak_boat"), Items.BIRCH_BOAT));
        assertFalse(BoatReturn.requested(order(USE_ITEM, "water_bucket"), Items.OAK_BOAT));
        assertFalse(BoatReturn.requested(order(NAVIGATE, "boat"), Items.OAK_BOAT));
        assertFalse(BoatReturn.requested(order(SLEEP, "portable"), Items.OAK_BOAT));
        assertFalse(BoatReturn.requested(order(CRAFT, "boat"), Items.STICK));
        assertFalse(BoatReturn.requested(null, Items.OAK_BOAT));
    }

    @Test void reusingAnEntityIdOrBoardingTheBoatPreventsStrikes() {
        Object hull = new Object();
        var drift = HULL.add(.6, 0, -.2);
        assertTrue(BoatReturn.exact(hull, 9, Items.OAK_BOAT, hull, 9, Items.OAK_BOAT, false, HULL, drift));
        assertFalse(BoatReturn.exact(hull, 9, Items.OAK_BOAT, new Object(), 9, Items.OAK_BOAT, false, HULL, drift));
        assertFalse(BoatReturn.exact(hull, 9, Items.OAK_BOAT, hull, 8, Items.OAK_BOAT, false, HULL, drift));
        assertFalse(BoatReturn.exact(hull, 9, Items.OAK_BOAT, hull, 9, Items.BIRCH_BOAT, false, HULL, drift));
        assertFalse(BoatReturn.exact(hull, 9, Items.OAK_BOAT, hull, 9, Items.OAK_BOAT, true, HULL, drift));
        assertFalse(BoatReturn.exact(hull, 9, Items.OAK_BOAT, hull, 9, Items.OAK_BOAT, false, HULL, HULL.add(5, 0, 0)));
    }

    @Test void aRevokedOrderStopsTheNextStrikeAndTheFinalHitAllowsOnlyBriefSettlement() {
        assertEquals(BoatRecovery.Contact.STRIKE, BoatRecovery.returnContact(true, 0, 0));
        assertEquals(BoatRecovery.Contact.STOP, BoatRecovery.returnContact(false, 1, 3));
        assertEquals(BoatRecovery.Contact.STRIKE, BoatRecovery.returnContact(true, 2, 15));
        assertEquals(BoatRecovery.Contact.SETTLE, BoatRecovery.returnContact(true, 3, 1));
        assertEquals(BoatRecovery.Contact.STOP, BoatRecovery.returnContact(true, 3, 10));
        assertEquals(BoatRecovery.Contact.STOP, BoatRecovery.returnContact(false, 3, 1));
    }

    @Test void aBriefFightDoesNotEraseTheBeachButALongOrDistantTripDoes() {
        var here = Vec3d.ofBottomCenter(FEET);
        assertTrue(BoatReturn.local(here, HULL, 900, false));
        assertFalse(BoatReturn.local(here, HULL, 900, true));
        assertTrue(BoatReturn.local(here.add(2, 0, 0), HULL, 900, true));
        assertFalse(BoatReturn.local(here, HULL, 2000, false));
        assertFalse(BoatReturn.local(here.add(-6, 0, 0), HULL, 200, false));
        assertFalse(BoatReturn.local(here.add(0, 4, 0), HULL, 200, false));
        assertFalse(BoatReturn.local(here, null, 20, false));
    }

    private static Perception shore(int gap) {
        var sight = new Perception(null, false);
        for (int x = 0; x <= 8; x++) {
            if (x == gap) continue;
            BlockPos p = FEET.east(x);
            sight.recordObserved(p.down(), (x < 6 ? Blocks.SAND : Blocks.WATER).getDefaultState(), false);
            for (int y = 0; y <= 2; y++) sight.recordObserved(p.up(y), Blocks.AIR.getDefaultState(), false);
        }
        return sight;
    }

    @Test void reachTheObservedHullFromTheDryStripThenUseThePickupAndExit() {
        var sight = shore(-1);
        ShoreExit.Probe probe = p -> TaskRunner.terrainCell(sight.getObserved(p));
        var path = BoatReturn.approach(sight, FEET, HULL, probe, p -> true);
        assertNotNull(path);
        assertTrue(path.complete());
        assertEquals(FEET.east(5), path.bestNode());
        for (var step : path.steps()) {
            assertTrue(step.toPlace().isEmpty() && step.toBreak().isEmpty());
            assertTrue(ShoreExit.dry(step.to(), probe));
        }
        var bank = path.bestNode();
        var pos = Vec3d.ofBottomCenter(bank);
        assertTrue(BoatReturn.usable(bank, pos, HULL, probe));
        double inward = BoatReturn.inland(bank, HULL);
        var reach = BoatRecovery.reach(pos, HULL.add(.8, .3, 0), bank, inward, false, probe);
        assertNotNull(reach);
        assertTrue(reach.enterWater());
        var exit = new ShoreExit();
        exit.land(bank, inward, 50);
        assertEquals(bank, exit.tick(pos.add(.8, -.4, 0), true, false, 51, inward, probe).target());
        assertEquals(bank.west(), exit.tick(pos, false, true, 55, inward, probe).target());
    }

    @Test void noDryApproachNoDetour() {
        var sparse = shore(3);
        assertNull(BoatReturn.approach(sparse, FEET, HULL,
            p -> TaskRunner.terrainCell(sparse.getObserved(p)), p -> true));
        var sight = shore(-1);
        ShoreExit.Probe probe = p -> TaskRunner.terrainCell(sight.getObserved(p));
        assertNull(BoatReturn.approach(sight, FEET, HULL, probe, p -> !p.equals(FEET.east(2))));
        assertNull(BoatReturn.approach(sight, FEET, HULL.add(3, 0, 0), probe, p -> true));
        assertNull(BoatReturn.approach(sight, FEET, HULL.add(0, -2, 0), probe, p -> true));
    }
}
