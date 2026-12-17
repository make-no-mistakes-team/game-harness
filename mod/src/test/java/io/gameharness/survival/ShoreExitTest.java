package io.gameharness.survival;

import static io.gameharness.survival.ShoreExit.Cell.*;
import static org.junit.jupiter.api.Assertions.*;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class ShoreExitTest {
    private static final BlockPos WATERLINE = new BlockPos(-265, 62, -179);
    private static final BlockPos LIP = WATERLINE.south().up();
    private static final ShoreExit.Probe BEACH = p -> {
        if (p.getY() > 62) return OPEN;
        return p.getZ() >= LIP.getZ() ? SOLID : WATER;
    };

    @Test void returningToTheSameBlindWaterlineDoesNotKeepInterruptingTheEscape() {
        ShoreExit exit = new ShoreExit();
        BlockPos feet = new BlockPos(0, 63, 0);
        ShoreExit.Probe water = p -> p.getY() == 62 ? WATER : OPEN;
        assertNotNull(exit.survey(feet, 0, 1, water));
        assertNull(exit.survey(feet.south(2), .1, 120, water));
        assertNotNull(exit.survey(feet.south(10), 0, 125, water));
        assertNotNull(exit.survey(feet.south(10), Math.PI / 2, 240, water));
    }

    @Test void anUnexpectedBlockOnTheRunoutDoesNotSteerBackTowardTheBoat() {
        ShoreExit exit = new ShoreExit();
        exit.land(LIP, Math.PI / 2, 10);
        ShoreExit.Probe changed = p -> p.getX() != LIP.getX() || p.getZ() > LIP.getZ() ? BLOCKED
            : p.getY() < LIP.getY() ? SOLID : OPEN;
        assertNull(exit.tick(Vec3d.ofBottomCenter(LIP), false, true, 11, 0, changed).target());
        var onward = exit.tick(Vec3d.ofBottomCenter(LIP), false, true, 12, 0, BEACH);
        assertEquals(LIP.south(), onward.target());
    }

    @Test
    void airborneDryFramesAndChangingOrdersDoNotReleaseTheBank() {
        ShoreExit exit = new ShoreExit();
        Vec3d impact = new Vec3d(-264.5, 62.3, -178.3);
        assertEquals(LIP, exit.tick(impact, true, false, 1, Math.PI / 2, BEACH).target());
        for (int tick = 2; tick < 15; tick++) {
            boolean crest = tick < 8;
            Vec3d pos = new Vec3d(-264.5, crest ? 63.5 : 61.8, -178.3);
            var step = exit.tick(pos, !crest, false, tick, -Math.PI / 2, BEACH);
            assertEquals(LIP, step.target());
            assertTrue(step.jump());
        }
        var inland = exit.tick(Vec3d.ofBottomCenter(LIP), false, true, 15, -Math.PI / 2, BEACH);
        assertEquals(LIP.south(), inland.target());
        assertFalse(inland.jump(), "don't bounce again on a flat bank");
        assertNotNull(exit.tick(Vec3d.ofBottomCenter(LIP.south()), false, true, 16, 0, BEACH));
        assertNull(exit.tick(Vec3d.ofBottomCenter(LIP.south(2)), false, true, 17, 0, BEACH));
        assertFalse(exit.active());
        assertTrue(exit.avoidsReturn(18, -Math.PI / 2));
        assertFalse(exit.avoidsReturn(18, Math.PI / 2));
        assertFalse(exit.avoidsReturn(250, -Math.PI / 2));
    }

    @Test void unplannedEntrySurvivesTheClimbButAPlannedLandingDoesNotPoisonTheBank() {
        ShoreExit exit = new ShoreExit();
        exit.tick(Vec3d.ofCenter(WATERLINE), true, false, 1, Math.PI / 2, BEACH);
        exit.tick(Vec3d.ofBottomCenter(LIP), false, true, 12, 0, BEACH);
        exit.tick(Vec3d.ofBottomCenter(LIP.south()), false, true, 17, 0, BEACH);
        exit.tick(Vec3d.ofBottomCenter(LIP.south(2)), false, true, 22, 0, BEACH);
        assertEquals(WATERLINE, exit.recentWater(60));
        assertNull(exit.recentWater(230));

        ShoreExit arrival = new ShoreExit();
        arrival.land(LIP, Math.PI / 2, 60);
        assertEquals(LIP.south(), arrival.tick(Vec3d.ofBottomCenter(LIP), false, true, 60, 0, BEACH).target());
        assertNull(arrival.recentWater(61));
    }

    @Test void sparseWaterEvidenceBuysASingleShortLookAtTheFarRunout() {
        ShoreExit.Probe sparse = p -> p.getY() > 62 ? OPEN : switch (p.getX()) {
            case 2, 8 -> WATER;
            case 13 -> SOLID;
            default -> BLOCKED;
        };
        ShoreExit exit = new ShoreExit();
        BlockPos feet = new BlockPos(0, 63, 0);
        assertNull(exit.survey(feet, Math.PI, 1, sparse));
        assertEquals(new Vec3d(14.5, 63, 0.5), exit.survey(feet, 0, 2, sparse));
        assertFalse(new SurfaceCourse().startSwim(feet, 0, 3, sparse));
        assertNull(exit.survey(feet, 0, 13, sparse));
        assertNull(exit.survey(feet, 0, 50, sparse));
    }

    @Test void sparseSurfaceUnderAnUnobservedAirColumnEarnsALookNotASwim() {
        BlockPos feet = new BlockPos(0, 63, 0);
        ShoreExit.Probe sparse = p -> p.getY() == 62 && p.getX() == 0
            && (p.getZ() == 1 || p.getZ() == 7) ? WATER : BLOCKED;
        ShoreExit exit = new ShoreExit();
        double south = Math.atan2(296, 16);
        assertNotNull(exit.survey(feet, south, 10, sparse));
        assertTrue(exit.surveying(15));
        assertEquals(south, exit.surveyBearing(), 1e-6);
        assertFalse(new SurfaceCourse().startSwim(feet, south, 15, sparse));
        assertNull(BoatCrossing.launch(Vec3d.ofBottomCenter(feet), south, false, sparse));
    }

    @Test void bobbingAcrossABlockBoundaryKeepsTheSameSurfaceAndExit() {
        assertEquals(WATERLINE, ShoreExit.surface(WATERLINE.up(), BEACH));
        assertEquals(WATERLINE, ShoreExit.surface(WATERLINE.down(), BEACH));
        assertEquals(LIP, new ShoreExit().tick(Vec3d.ofBottomCenter(WATERLINE.up()), true, false,
            1, Math.PI / 2, BEACH).target());
    }

    @Test void aTurnInlandCannotReopenTheReturnAcrossTheRiver() {
        ShoreExit exit = new ShoreExit();
        exit.land(LIP, Math.PI / 2, 1);
        ShoreExit.Probe bend = p -> p.getZ() > LIP.getZ() ? BLOCKED : BEACH.at(p);
        BlockPos first = exit.tick(Vec3d.ofBottomCenter(LIP), false, true, 2, 0, bend).target();
        BlockPos second = exit.tick(Vec3d.ofBottomCenter(first), false, true, 3, 0, bend).target();
        BlockPos third = exit.tick(Vec3d.ofBottomCenter(second), false, true, 4, 0, bend).target();
        assertNull(exit.tick(Vec3d.ofBottomCenter(third), false, true, 5, 0, bend));
        assertTrue(exit.avoidsReturn(6, -Math.PI / 2));
        assertTrue(exit.arrived());
    }

    @Test
    void aVisibleBeachBehindAnUnknownGapOrTallBankIsNotAnExit() {
        for (var gap : new ShoreExit.Cell[] {BLOCKED, SOLID}) {
            ShoreExit.Probe terrain = p -> p.getZ() == LIP.getZ() ? gap : BEACH.at(p);
            assertNull(new ShoreExit().findBank(WATERLINE, 0, 0, terrain));
        }
        ShoreExit.Probe floodedHead = p -> p.equals(LIP.up()) ? WATER : BEACH.at(p);
        assertNull(new ShoreExit().findBank(WATERLINE, 0, 0, floodedHead));
        ShoreExit.Probe overhang = p -> p.equals(WATERLINE.up(2)) ? SOLID : BEACH.at(p);
        assertNull(new ShoreExit().findBank(WATERLINE, 0, 0, overhang));
    }

    @Test
    void bouncingInPlaceRetiresTheFailedLipAndSwimsAlongsideIt() {
        ShoreExit exit = new ShoreExit();
        Vec3d pos = Vec3d.ofCenter(WATERLINE);
        var first = exit.tick(pos, true, false, 1, Math.PI / 2, BEACH);
        assertEquals(LIP, first.target());
        ShoreExit.Step next = first;
        for (int tick = 2; tick <= 32; tick++) {
            boolean wet = tick % 3 != 0;
            next = exit.tick(wet ? pos : pos.add(0, 1, 0), wet, false, tick, 0, BEACH);
        }
        assertNotEquals(LIP, next.target());
        assertEquals(WATER, BEACH.at(next.target()));
        assertNotEquals(WATERLINE.getX(), next.target().getX());
    }

    @Test
    void aShadedPartialBlockDoesNotTrapTheExitControllerOnLand() {
        ShoreExit exit = new ShoreExit();
        exit.tick(Vec3d.ofCenter(WATERLINE), true, false, 1, Math.PI / 2, BEACH);
        ShoreExit.Probe partial = p -> p.equals(LIP.down()) ? BLOCKED : BEACH.at(p);
        for (int tick = 2; tick <= 4; tick++) {
            exit.tick(Vec3d.ofBottomCenter(LIP), false, true, tick, 0, partial);
        }
        assertFalse(exit.active());
    }

    @Test
    void aStepCutLeavesSupportIntactAndClearsHeadBeforeFeet() {
        ShoreExit exit = new ShoreExit();
        ShoreExit.Probe wall = p -> p.getZ() >= LIP.getZ() ? SOLID : BLOCKED;
        var pos = Vec3d.ofCenter(WATERLINE);
        var first = exit.tick(pos, true, false, 1, Math.PI / 2, wall);
        assertEquals(LIP.up(), first.cut());
        var second = exit.tick(pos, true, false, 2, Math.PI / 2, p -> p.equals(LIP.up()) ? OPEN : wall.at(p));
        assertEquals(LIP, second.cut());
        var climb = exit.tick(pos, true, false, 3, Math.PI / 2, BEACH);
        assertNull(climb.cut());
        assertEquals(LIP, climb.target());
        assertTrue(climb.jump());
    }
}
