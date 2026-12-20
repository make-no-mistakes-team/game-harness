package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class SafeDescentTest {
    @Test void confirmedStairCutsBuyTimeForTheNextAimButSwingingOrClearingElsewhereDoesNot() {
        var progress = new SafeDescent.Progress();
        var step = new BlockPos(0, 4, 1);
        var stance = Vec3d.ofBottomCenter(step.north().up());
        for (int tick = 0; tick <= 90; tick++) {
            BlockPos cut = tick == 30 ? step.up(2) : tick == 60 ? step.up() : tick == 90 ? step : null;
            assertFalse(progress.stalled(stance, tick % 30 != 0, step, cut),
                "switching aim after a real cut must not abort a productive staircase");
        }
        for (int tick = 0; tick < 70; tick++) {
            assertFalse(progress.stalled(stance, true, step, null));
        }
        assertTrue(progress.stalled(stance, false, step, step.down()), "the floor is not part of this cut");
        assertFalse(progress.stalled(Vec3d.ofBottomCenter(step), false, step, null));
        for (int tick = 0; tick < 180; tick++) {
            assertFalse(progress.stalled(Vec3d.ofBottomCenter(step), true, step, step.west()));
        }
        assertTrue(progress.stalled(Vec3d.ofBottomCenter(step), true, step, null),
            "an ineffective mining loop remains bounded");
    }

    @Test void cliffCarvingMayInferRockButWalkingNeedsAnExposedLanding() {
        VanillaTags.load();
        BlockPos step = new BlockPos(0, 4, 1);
        var rock = Blocks.STONE.getDefaultState();
        var air = Blocks.AIR.getDefaultState();
        assertTrue(SafeDescent.canPrepareStep(step, rock, p -> null));
        assertFalse(SafeDescent.canPrepareStep(step, air, p -> null));
        assertFalse(SafeDescent.canPrepareStep(step, rock, p -> Blocks.LAVA.getDefaultState()));
        assertFalse(SafeDescent.canPrepareStep(step, rock, p -> air));
        assertNull(SafeDescent.stairLanding(step, air, p -> null));
        assertTrue(SafeDescent.canPrepareStep(step, air, p -> p.equals(step.down()) ? air : rock));
        assertEquals(step.down(), SafeDescent.stairLanding(step, air, p -> rock));
    }

    @Test void cliffStepRequiresAlignmentAndTheActualWitnessedDryLanding() {
        VanillaTags.load();
        var target = new BlockPos(-3, 10, 4);
        var dry = Blocks.STONE.getDefaultState();
        var air = Blocks.AIR.getDefaultState();
        assertTrue(SafeDescent.alignedForStair(new Vec3d(-2.44, 11, 5.3), Direction.NORTH, target));
        assertFalse(SafeDescent.alignedForStair(new Vec3d(-2.8, 11, 5.3), Direction.NORTH, target));
        assertFalse(SafeDescent.alignedForStair(new Vec3d(-3.3, 11, 4.1), Direction.EAST, target));
        assertEquals(target, SafeDescent.stairLanding(target, dry, p -> null));
        assertEquals(target.down(2), SafeDescent.stairLanding(target, air, p -> p.equals(target.down(3)) ? dry : air));
        assertNull(SafeDescent.stairLanding(target, air, p -> null));
        assertNull(SafeDescent.stairLanding(target, air, p -> air));
        assertNull(SafeDescent.stairLanding(target, air, p -> Blocks.LAVA.getDefaultState()));
        assertNull(SafeDescent.stairLanding(target, Blocks.WATER.getDefaultState(), p -> dry));
    }

    private static SafeDescent.AssessmentInput baseClearDrop() {
        return new SafeDescent.AssessmentInput(
            24,     // dropDepth
            true,   // floorObserved
            false,  // landingLava
            false,  // landingHazard
            false,  // landingWater
            true,   // landingSolidDry
            0,      // landingHostiles
            true,   // hasCliffWall
            false,  // hasSteppedShelf
            true,   // hasWaterBucket
            false,  // hasBoat
            false,  // canCraftBoat
            true,   // hasPickaxe
            24,     // scaffoldBlocks
            20.0f,  // health
            true    // wantDescend
        );
    }

    @Test
    void aDelayedShelfOrderMustNotStartANewCliffSearchBelowTheRequestedHeight() {
        assertTrue(SafeDescent.alreadyDown(78, 79, true));
        assertTrue(SafeDescent.alreadyDown(79, 79, true));
        assertFalse(SafeDescent.alreadyDown(78, 79, false));
        assertFalse(SafeDescent.alreadyDown(85, 79, true));
        assertFalse(SafeDescent.alreadyDown(-40, Integer.MIN_VALUE, true));
    }

    @Test
    void trivialDropRequiresNoSpecialManeuver() {
        var in = new SafeDescent.AssessmentInput(
            3, true, false, false, false, true, 0, true, false, true, true, false, true, 32, 20f, true);
        var dec = SafeDescent.evaluateBestMethod(in, SafeDescent.Method.AUTO);
        assertFalse(dec.shouldDescend());
        assertEquals(SafeDescent.Method.AVOID, dec.method());
    }

    @Test
    void lavaPitRefusesDirectJumpEvenWhenWaterClutchOrBoatRequested() {
        var lavaIn = new SafeDescent.AssessmentInput(
            22, true, true, false, false, false, 0, true, false, true, true, false, true, 32, 20f, true);

        var autoDec = SafeDescent.evaluateBestMethod(lavaIn, SafeDescent.Method.AUTO);
        assertFalse(autoDec.shouldDescend());
        assertEquals(SafeDescent.Method.AVOID, autoDec.method());
        assertEquals("lava_landing", autoDec.refusedReason());

        var clutchDec = SafeDescent.evaluateBestMethod(lavaIn, SafeDescent.Method.WATER_CLUTCH);
        assertFalse(clutchDec.shouldDescend());
        assertEquals(SafeDescent.Method.AVOID, clutchDec.method());
        assertEquals("lava_landing", clutchDec.refusedReason());

        var boatDec = SafeDescent.evaluateBestMethod(lavaIn, SafeDescent.Method.BOAT_DROP);
        assertFalse(boatDec.shouldDescend());
        assertEquals(SafeDescent.Method.AVOID, boatDec.method());
        assertEquals("lava_landing", boatDec.refusedReason());

        // Explicit cliff stair away from lava is allowed when cliff wall + pickaxe exist, while still recording lava_landing
        var stairDec = SafeDescent.evaluateBestMethod(lavaIn, SafeDescent.Method.CLIFF_STAIR);
        assertTrue(stairDec.shouldDescend());
        assertEquals(SafeDescent.Method.CLIFF_STAIR, stairDec.method());
        assertEquals("lava_landing", stairDec.refusedReason());
    }

    @Test
    void unseenFloorRefusesBlindClutchAndBoatJump() {
        var darkDropWithWater = new SafeDescent.AssessmentInput(
            20, false, false, false, false, false, 0, true, false, true, true, false, true, 24, 20f, true);
        // With ONLY 1 water bucket, unseen floor does NOT strand the sole water bucket via WATER_POUR — uses cliff stair instead!
        var decSingleWater = SafeDescent.evaluateBestMethod(darkDropWithWater, SafeDescent.Method.AUTO);
        assertTrue(decSingleWater.shouldDescend());
        assertEquals(SafeDescent.Method.CLIFF_STAIR, decSingleWater.method());

        // With 2+ water buckets (a spare bucket), unseen floor can safely use WATER_POUR!
        var darkDropSpareWater = new SafeDescent.AssessmentInput(
            20, false, false, false, false, false, 0, true, false, true, true, false, true, 24, 20f, true, 2);
        var decSpareWater = SafeDescent.evaluateBestMethod(darkDropSpareWater, SafeDescent.Method.AUTO);
        assertTrue(decSpareWater.shouldDescend());
        assertEquals(SafeDescent.Method.WATER_POUR, decSpareWater.method());

        // Explicit WATER_POUR override is still honored even with 1 bucket!
        var decExplicitPour = SafeDescent.evaluateBestMethod(darkDropWithWater, SafeDescent.Method.WATER_POUR);
        assertTrue(decExplicitPour.shouldDescend());
        assertEquals(SafeDescent.Method.WATER_POUR, decExplicitPour.method());

        // Even if caller explicitly asked for WATER_CLUTCH on an unseen floor, never blind-jump!
        var decForcedClutch = SafeDescent.evaluateBestMethod(darkDropWithWater, SafeDescent.Method.WATER_CLUTCH);
        assertNotEquals(SafeDescent.Method.WATER_CLUTCH, decForcedClutch.method());
        assertFalse(decForcedClutch.shouldDescend());
        assertEquals("unseen_floor", decForcedClutch.refusedReason());

        // Without water bucket, unseen floor with cliff wall + pickaxe chooses sheltered cliff staircase!
        var darkNoWater = new SafeDescent.AssessmentInput(
            20, false, false, false, false, false, 0, true, false, false, true, false, true, 24, 20f, true);
        var decStair = SafeDescent.evaluateBestMethod(darkNoWater, SafeDescent.Method.AUTO);
        assertTrue(decStair.shouldDescend());
        assertEquals(SafeDescent.Method.CLIFF_STAIR, decStair.method());
    }

    @Test
    void autoSelectionChoosesOptimalMethodForAvailableGear() {
        // 1. Water bucket + clear dry deep floor + healthy -> WATER_CLUTCH
        var dec1 = SafeDescent.evaluateBestMethod(baseClearDrop(), SafeDescent.Method.AUTO);
        assertTrue(dec1.shouldDescend());
        assertEquals(SafeDescent.Method.WATER_CLUTCH, dec1.method());

        // 2. Boat carried (no water bucket) + clear dry floor -> BOAT_DROP
        var boatIn = new SafeDescent.AssessmentInput(
            24, true, false, false, false, true, 0, true, false, false, true, false, true, 16, 20f, true);
        var dec2 = SafeDescent.evaluateBestMethod(boatIn, SafeDescent.Method.AUTO);
        assertTrue(dec2.shouldDescend());
        assertEquals(SafeDescent.Method.BOAT_DROP, dec2.method());

        // 3. Stepped shelf + scaffolds (no water/boat) -> EDGE_BLOCKS
        var edgeIn = new SafeDescent.AssessmentInput(
            12, true, false, false, false, true, 0, true, true, false, false, false, true, 32, 20f, true);
        var dec3 = SafeDescent.evaluateBestMethod(edgeIn, SafeDescent.Method.AUTO);
        assertTrue(dec3.shouldDescend());
        assertEquals(SafeDescent.Method.EDGE_BLOCKS, dec3.method());

        // 4. Cliff wall + pickaxe (no water/boat/stepped shelf) -> CLIFF_STAIR
        var stairIn = new SafeDescent.AssessmentInput(
            18, true, false, false, false, true, 0, true, false, false, false, false, true, 24, 20f, true);
        var dec4 = SafeDescent.evaluateBestMethod(stairIn, SafeDescent.Method.AUTO);
        assertTrue(dec4.shouldDescend());
        assertEquals(SafeDescent.Method.CLIFF_STAIR, dec4.method());

        // 5. No gear at all -> AVOID with insufficient_gear
        var bareIn = new SafeDescent.AssessmentInput(
            20, true, false, false, false, true, 0, false, false, false, false, false, false, 0, 20f, true);
        var dec5 = SafeDescent.evaluateBestMethod(bareIn, SafeDescent.Method.AUTO);
        assertFalse(dec5.shouldDescend());
        assertEquals(SafeDescent.Method.AVOID, dec5.method());
        assertEquals("insufficient_gear", dec5.refusedReason());
    }

    @Test
    void lowHpHostileSwarmRefusesOpenJump() {
        var swarmIn = new SafeDescent.AssessmentInput(
            20, true, false, false, false, true, 3, true, false, true, true, false, true, 24, 9.0f, true);
        var decClutch = SafeDescent.evaluateBestMethod(swarmIn, SafeDescent.Method.WATER_CLUTCH);
        assertFalse(decClutch.shouldDescend());
        assertEquals(SafeDescent.Method.AVOID, decClutch.method());
        assertEquals("hostile_swarm_low_hp", decClutch.refusedReason());
    }

    @Test
    void explicitSafeOverridesAreHonoredAndMethodParsingWorks() {
        var decPour = SafeDescent.evaluateBestMethod(baseClearDrop(), SafeDescent.Method.WATER_POUR);
        assertTrue(decPour.shouldDescend());
        assertEquals(SafeDescent.Method.WATER_POUR, decPour.method());

        var decAvoid = SafeDescent.evaluateBestMethod(baseClearDrop(), SafeDescent.Method.AVOID);
        assertFalse(decAvoid.shouldDescend());
        assertEquals(SafeDescent.Method.AVOID, decAvoid.method());

        assertEquals(SafeDescent.Method.WATER_CLUTCH, SafeDescent.Method.parse("water_clutch"));
        assertEquals(SafeDescent.Method.WATER_POUR, SafeDescent.Method.parse("waterfall"));
        assertEquals(SafeDescent.Method.BOAT_DROP, SafeDescent.Method.parse("boat_drop"));
        assertEquals(SafeDescent.Method.CLIFF_STAIR, SafeDescent.Method.parse("cliff_stair"));
        assertEquals(SafeDescent.Method.EDGE_BLOCKS, SafeDescent.Method.parse("edge_blocks"));
        assertEquals(SafeDescent.Method.AVOID, SafeDescent.Method.parse("avoid"));
        assertEquals(SafeDescent.Method.AUTO, SafeDescent.Method.parse("auto"));
    }

    @Test void aMissingOrEvaporatingBucketCannotAuthorizeAClutchOrWaterfall() {
        assertTrue(SafeDescent.canLaunchWithWater(false, 8));
        assertFalse(SafeDescent.canLaunchWithWater(false, 9));
        assertFalse(SafeDescent.canLaunchWithWater(false, -1));
        assertFalse(SafeDescent.canLaunchWithWater(true, 0));
        var missing = new SafeDescent.AssessmentInput(18, true, false, false, false, true, 0,
            false, false, true, true, false, false, 0, 20, true, 0);
        for (var request : new SafeDescent.Method[]{SafeDescent.Method.AUTO,
                SafeDescent.Method.WATER_CLUTCH, SafeDescent.Method.WATER_POUR}) {
            assertEquals(SafeDescent.Method.BOAT_DROP, SafeDescent.evaluateBestMethod(missing, request).method());
        }
    }

    @Test void aDelayedClutchCannotLaunchOffCenterOrTowardAnotherShelf() {
        VanillaTags.load();
        BlockPos top = BlockPos.ORIGIN.up(24);
        var ov = new SafeDescent.Overlook(top, Direction.EAST, top.east(), 0, 24, true,
            SafeDescent.LandingSurface.DRY_SOLID, false, false, 0, null, null, false);
        var lip = Vec3d.ofBottomCenter(top).add(.63, 0, 0);
        assertTrue(SafeDescent.clutchAligned(lip, Vec3d.ZERO, top, Direction.EAST, true, false));
        for (boolean first : new boolean[]{true, false}) {
            assertFalse(SafeDescent.clutchAligned(lip.add(0, 0, .35), Vec3d.ZERO, top, Direction.EAST, first, false));
            assertFalse(SafeDescent.clutchAligned(lip.add(-.45, 0, 0), Vec3d.ZERO, top, Direction.EAST, first, false));
        }
        var pad = BlockPos.ORIGIN.east().down();
        var rock = Blocks.STONE.getDefaultState();
        assertTrue(SafeDescent.clutchFloor(ov, pad, Direction.UP, rock));
        assertFalse(SafeDescent.clutchFloor(ov, pad.down(), Direction.UP, rock));
        assertFalse(SafeDescent.clutchFloor(ov, pad.east(), Direction.UP, rock));
        assertFalse(SafeDescent.clutchFloor(ov, pad, Direction.NORTH, rock));
        assertFalse(SafeDescent.clutchFloor(ov, pad, Direction.UP, Blocks.LAVA.getDefaultState()));
    }
}
