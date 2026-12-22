package io.gameharness.survival;

import static io.gameharness.survival.Locomotion.Mode.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class LocomotionTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos feet = new BlockPos(-8, 41, 5);
    private final Vec3d center = Vec3d.ofBottomCenter(feet);
    private final Perception sight = new Perception(null, false);
    private final FootingGuard guard = new FootingGuard(p -> {
        var known = sight.getObserved(p);
        return known != null ? known : Blocks.AIR.getDefaultState();
    }, sight::getObserved);
    private final Locomotion drive = new Locomotion(guard, sight, new Motor.WorkStance());

    private void see(BlockPos p, Block block) {
        sight.recordObserved(p, block.getDefaultState(), false);
    }

    private void tread(BlockPos p) {
        see(p.down(), Blocks.STONE);
        see(p, Blocks.AIR);
        see(p.up(), Blocks.AIR);
    }

    private void corridor() {
        for (int z = -2; z < 12; z++)
            for (int x = -2; x <= 2; x++) tread(feet.add(x, 0, z));
    }

    private Locomotion.Keys ground() {
        return drive.resolve(new Locomotion.Body(center, Vec3d.ZERO, 0, 20, true, false, false, false),
            false, false, false);
    }

    @Test void newDirectionRevokesLaunchLandingAndPreviousKeysTogether() {
        corridor();
        drive.toward(ROUTE, 6, 0, 0, true, true, false, null);
        drive.commitLaunch();
        drive.relative(-1, 0, 0, false, false);
        assertEquals(1, drive.replacements());
        assertFalse(drive.request().committed());
        assertNull(drive.pace());
        assertEquals(new Locomotion.Keys(0, 1, false, false, false), ground());
        drive.beginTick();
        drive.toward(LANDING, 1, -90, 0, false, false, false, feet.east().down(4));
        drive.sneak(true);
        drive.toward(WALK, 1, 0, 0, false, false, false, null);
        assertNull(drive.request().landing());
        assertEquals(new Locomotion.Keys(1, 0, false, false, false), ground());
        drive.beginTick();
        drive.toward(WALK, 1, 0, 0, false, true, false, null);
        drive.toward(WALK, 1, 180, 0, false, false, false, null);
        assertEquals(new Locomotion.Keys(-1, 0, false, false, false), ground());
        drive.beginTick();
        drive.relative(0, 1, 0, true, true);
        drive.relative(0, 0, 0, false, false);
        assertEquals(Locomotion.Keys.NONE, ground());
    }

    @Test void routineSettlementCannotDisplaceAReflexButAnUrgentReleaseCancelsIt() {
        corridor();
        var correction = new CombatPlanner.Approach(-1, 0, false, false);
        drive.sneak(true);
        drive.relative(correction.dx(), correction.dz(), 0, false, correction.jump());
        drive.protectReflex();
        drive.toward(ROUTE, 6, 0, 0, true, true, false, null);
        drive.commitLaunch();
        drive.sneak(false);
        drive.boat(true, false, true, false);
        assertEquals(RELATIVE, drive.request().mode());
        assertEquals(0, drive.replacements());
        assertFalse(drive.request().committed());
        assertNull(drive.pace());
        assertEquals(new Locomotion.Keys(0, 1, false, false, true), ground());
        drive.release();
        drive.protectReflex();
        drive.jump();
        drive.relative(0, 1, 0, true, true);
        assertEquals(Locomotion.Keys.NONE, ground());
        drive.beginTick();
        drive.protectReflex();
        drive.toward(WALK, 1, 0, 0, false, false, false, null);
        assertEquals(Locomotion.Keys.NONE, ground(), "a stationary shield hold can own the tick");
        drive.beginTick();
        drive.relative(0, 1, 0, true, true);
        drive.protectReflex();
        see(feet.south(), Blocks.LAVA);
        assertEquals(Locomotion.Keys.NONE.sneak(true), ground());
        assertEquals(FootingGuard.Action.BRAKE, drive.guard(), "even a reflex must respect the last veto");
    }

    @Test void protectedLaunchAndWaterStrokeStillNeedAValidCeilingAndFooting() {
        tread(feet);
        var launch = DryJump.takeoff(.1, 0, 0, .13, 0, true);
        assertEquals(DryJump.Takeoff.JUMP, launch);
        drive.toward(WALK, 2, 0, 0, true, launch == DryJump.Takeoff.JUMP, false, null);
        drive.commitLaunch();
        drive.protectReflex();
        assertTrue(ground().jump());
        drive.vetoJump();
        assertFalse(drive.keys().jump());
        assertTrue(drive.request().keys().jump());
        drive.beginTick();
        see(feet, Blocks.WATER);
        see(feet.south(), Blocks.WATER);
        boolean stroke = Motor.waterStroke(guard, false, false, false, true, center, center.add(0, 0, 1), .2);
        drive.toward(WALK, 1, 0, 0, false, stroke, false, null);
        drive.protectReflex();
        drive.relative(0, -1, 0, false, false);
        assertTrue(drive.resolve(new Locomotion.Body(center, Vec3d.ZERO, 0, 20, false, true, false, false),
            false, false, false).jump());
        drive.beginTick();
        assertFalse(drive.keys().jump(), "an expired stroke is not another launch");
    }

    @Test void deliberateBraceAndLandingReleaseRemainSeparateFromReplacement() {
        corridor();
        drive.sneak(true);
        drive.relative(1, 0, 0, false, false);
        assertEquals(new Locomotion.Keys(0, -1, false, false, true), ground(), "shielded lateral recovery");
        drive.beginTick();
        drive.sneak(true);
        drive.sneak(false);
        drive.toward(WALK, 1, 0, 0, false, false, false, null);
        assertFalse(ground().sneak(), "aligned descent must leave the lip");
        drive.beginTick();
        drive.toward(WALK, .2, 0, 0, false, false, true, null);
        drive.relative(0, -1, 0, false, false);
        assertFalse(ground().sneak(), "an old centering request must not pin the retreat");
    }

    @Test void aLaunchBypassIsLocalToOneStrideAndNeverAppliesToABoatOrTheNextTick() {
        tread(feet);
        drive.toward(WALK, 2, 0, 0, true, true, false, null);
        drive.commitLaunch();
        assertEquals(new Locomotion.Keys(1, 0, true, true, false), ground());
        assertNull(drive.guard());
        drive.beginTick();
        drive.toward(WALK, 2, 0, 0, true, true, false, null);
        assertEquals(new Locomotion.Keys(1, 0, false, false, true), ground());
        assertEquals(FootingGuard.Action.EDGE, drive.guard());
        drive.beginTick();
        drive.jump();
        drive.sneak(true);
        drive.commitLaunch();
        drive.boat(true, false, true, false);
        assertFalse(drive.request().committed());
        assertEquals(new Locomotion.Keys(1, -1, false, false, false), drive.keys());
        drive.sneak(true);
        assertTrue(drive.keys().sneak(), "intentional dismount");
        drive.release();
        assertEquals(Locomotion.Keys.NONE, drive.keys());
        assertEquals(0, drive.replacements());
    }

    @Test void waterRecoveryOwnsTheDirectionAndKeepsTheStrokeUntilGround() {
        see(feet, Blocks.WATER);
        var body = new Locomotion.Body(center.add(.32, 0, 0), new Vec3d(.1, 0, 0),
            0, 8, false, true, false, false);
        for (boolean first : new boolean[]{true, false}) {
            drive.beginTick();
            if (first) drive.jump();
            drive.relative(1, 0, 0, true, false);
            if (!first) drive.jump();
            var applied = drive.resolve(body, false, false, false);
            assertEquals(FootingGuard.Action.RECOVER, drive.guard());
            assertEquals(new Locomotion.Keys(0, 1, true, false, false), applied);
            assertEquals(-1, drive.request().keys().right());
            assertEquals(0, drive.replacements());
        }
        drive.beginTick();
        corridor();
        drive.relative(0, 1, 0, false, false);
        assertEquals(new Locomotion.Keys(1, 0, false, false, false), ground());
    }

    @Test void replacingAShortNudgeDoesNotCancelARealRunwayOrTheLastLavaVeto() {
        corridor();
        for (int tick = 0; tick < 12; tick++) {
            drive.beginTick();
            drive.toward(WALK, .21, 0, 0, false, false, true, null);
            drive.toward(ROUTE, 1, 0, 0, true, false, false, null);
            var body = new Locomotion.Body(center, new Vec3d(0, 0, .1), 0, 20, true, false, tick > 2, false);
            if (tick == 11) see(feet.south(), Blocks.LAVA);
            var keys = drive.resolve(body, false, false, false);
            if (tick < 11) {
                assertEquals(1, keys.forward());
                assertEquals(tick >= 2, keys.sprint());
            } else {
                assertEquals(FootingGuard.Action.BRAKE, drive.guard());
                assertEquals(Locomotion.Keys.NONE.sneak(true), keys);
            }
        }
    }

    @Test void tracePairsOnlyThePriorInputWithMeasuredDisplacementInTheSameLifeAndVisit() {
        var trace = new BehaviorTracer.MovementTrace();
        tread(feet);
        drive.toward(ROUTE, 5, 0, 0, true, true, false, null);
        var applied = ground();
        assertNull(trace.observe(10, 1, 2, center, drive, false, applied.mask()));
        drive.beginTick();
        drive.relative(-1, 0, 0, false, false);
        var outcome = trace.observe(11, 1, 2, center.add(.026, 0, -.003), drive, true, drive.keys().mask());
        assertEquals(10, outcome.get("tick").getAsLong());
        assertEquals("ROUTE", outcome.get("mode").getAsString());
        assertEquals(1 + 16 + 32, outcome.get("requested").getAsInt());
        assertEquals(1 + 64, outcome.get("pressed").getAsInt());
        assertEquals("EDGE", outcome.get("guard").getAsString());
        assertEquals("[26,0,-3]", outcome.get("deltaMm").toString());
        assertFalse(outcome.has("reflex"));
        assertNull(trace.observe(13, 1, 2, center, drive, false, 8));
        assertNull(trace.observe(14, 2, 2, center, drive, false, 8));
        assertNull(trace.observe(15, 2, 3, center, drive, false, 8));
        drive.release();
        assertNotNull(trace.observe(16, 2, 3, center, drive, false, 0));
        assertNull(trace.observe(17, 2, 3, center, drive, false, 0));
    }

    @Test void passiveFallAndCoastingMustBalanceThePoweredHalfOfAJump() {
        var trace = new BehaviorTracer.MovementTrace();
        drive.jump();
        assertNull(trace.observe(1, 1, 1, center, drive, false, drive.keys().mask()));
        drive.beginTick();
        long rise = 0, distance = 0;
        var pos = center;
        for (int tick = 2; tick <= 13; tick++) {
            double t = (tick - 1) / 12.;
            pos = center.add(0, 4.93 * t * (1 - t), .812 * t);
            var sample = trace.observe(tick, 1, 1, pos, drive, false, 0);
            assertNotNull(sample);
            assertEquals(tick == 2 ? 16 : 0, sample.get("pressed").getAsInt());
            rise += sample.getAsJsonArray("deltaMm").get(1).getAsLong();
            distance += sample.getAsJsonArray("deltaMm").get(2).getAsLong();
        }
        assertEquals(0, rise);
        assertEquals(812, distance);
        assertNull(trace.observe(14, 1, 1, pos, drive, false, 0), "quiet ticks remain sparse");
    }
}
