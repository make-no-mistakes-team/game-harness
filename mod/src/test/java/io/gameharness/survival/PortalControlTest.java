package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.PortalCaster.ShoreSite;
import io.gameharness.survival.PortalCaster.Stage;
import io.gameharness.survival.PortalExchange.Aim;
import io.gameharness.survival.PortalExchange.Counts;
import io.gameharness.survival.PortalExchange.Result;
import io.gameharness.survival.PortalExchange.Use;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class PortalControlTest {
    private static final ShoreSite SITE = new ShoreSite(BlockPos.ORIGIN, Direction.EAST, Direction.SOUTH);
    private final Map<BlockPos, Block> cells = new HashMap<>();

    @BeforeAll static void bootstrap() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    private PortalContainment containment(boolean mold) {
        return new PortalContainment(SITE, mold, p -> cells.getOrDefault(p, Blocks.STONE).getDefaultState());
    }

    @Test void aSpareBucketDoesNotProveReclamationOrASecondPaidPour() {
        var before = new Counts(2, 1, 0);
        var take = new PortalExchange(Use.TAKE_WATER, SITE.a1(), before, 35);
        assertEquals(Result.WAIT, take.check(36, new Counts(1, 2, 0), true, false));
        assertEquals(Result.UNRESOLVED, take.check(90, before, true, false));
        assertEquals(Result.UNRESOLVED, take.check(90, new Counts(1, 2, 0), false, true));
        assertEquals(Result.RETRY, take.check(90, before, false, true));
        assertEquals(Result.CONFIRMED, take.check(90, new Counts(1, 2, 0), true, false));
        var scoop = new PortalExchange(Use.TAKE_LAVA, SITE.a3().east(), before, 45);
        var loaded = new Counts(1, 1, 1);
        assertEquals(Result.CONFIRMED, scoop.check(65, loaded, true, false));
        var pour = new PortalExchange(Use.POUR_LAVA, SITE.a2().down(), loaded, 70);
        assertEquals(Result.UNRESOLVED, pour.check(95, loaded, true, false));
        assertEquals(Result.CONFIRMED, pour.check(95, before, true, false));
    }

    @Test void aBucketAimNeedsTwoConsecutiveSamplesFromTheSamePoseHandAndFace() {
        var first = new Aim(35, 1, Use.POUR_LAVA, SITE.a0(), Direction.EAST, Vec3d.ZERO);
        assertTrue(new Aim(36, 1, Use.POUR_LAVA, SITE.a0(), Direction.EAST, Vec3d.ZERO).follows(first));
        assertFalse(new Aim(36, 2, Use.POUR_LAVA, SITE.a0(), Direction.EAST, Vec3d.ZERO).follows(first));
        assertFalse(new Aim(36, 1, Use.POUR_LAVA, SITE.a0(), Direction.WEST, Vec3d.ZERO).follows(first));
        assertFalse(new Aim(36, 1, Use.POUR_LAVA, SITE.a0(), Direction.EAST, new Vec3d(.1, 0, 0)).follows(first));
        assertFalse(new Aim(36, 1, Use.POUR_LAVA, SITE.a1(), Direction.EAST, Vec3d.ZERO).follows(first));
        assertFalse(new Aim(39, 1, Use.POUR_LAVA, SITE.a0(), Direction.EAST, Vec3d.ZERO).follows(first));
    }

    @Test void openingAWaterPocketOnlyPermitsTheIntendedLavaFace() {
        var boundary = containment(false);
        var pit = SITE.waterFoot0();
        cells.put(SITE.a0(), Blocks.LAVA);
        assertTrue(boundary.canCut(Stage.MINE_FOOT0_PIT, pit, null));
        assertTrue(boundary.canWater(Stage.WATER_FOOT0, pit));
        assertFalse(boundary.canCut(Stage.MINE_FOOT1_PIT, pit, null));
        cells.put(pit.west(), Blocks.LAVA);
        assertFalse(boundary.canCut(Stage.MINE_FOOT0_PIT, pit, null));
        assertFalse(boundary.canWater(Stage.WATER_FOOT0, pit));
        cells.remove(pit.west());
        cells.put(pit.up(), Blocks.WATER);
        assertFalse(boundary.canCut(Stage.MINE_FOOT0_PIT, pit, null));
    }

    @Test void aWetTrenchCanResumeOnlyWithItsOriginalSourceAndIntactSeal() {
        var boundary = containment(false);
        BlockPos water = SITE.waterTrench(), cut = SITE.a1().down();
        cells.put(SITE.a1(), Blocks.WATER);
        cells.put(SITE.a2(), Blocks.AIR);
        assertTrue(boundary.canCut(Stage.MINE_TRENCH, cut, water));
        assertFalse(boundary.canCut(Stage.MINE_TRENCH, cut, null));
        assertFalse(boundary.canCut(Stage.MINE_TRENCH, cut, SITE.waterFoot0()));
        cells.put(cut.down(), Blocks.AIR);
        assertFalse(boundary.canCut(Stage.MINE_TRENCH, cut, water));
        cells.remove(cut.down());
        cells.put(cut.south(), Blocks.LAVA);
        assertFalse(boundary.canCut(Stage.MINE_TRENCH, cut, water));
        assertFalse(boundary.canPour(cut, water));
        cells.remove(cut.south());
        cells.put(cut, Blocks.WATER);
        assertTrue(boundary.canCut(Stage.MINE_TRENCH, SITE.a2().down(), water));
        assertTrue(boundary.canPour(cut, water));
        cells.put(water, Blocks.AIR);
        assertFalse(boundary.canCut(Stage.MINE_TRENCH, SITE.a2().down(), water));
        assertFalse(boundary.canPour(cut, water));
    }

    @Test void dryMoldStartsWithoutPassiveFeetAndUsesTheSameVerifiedThreshold() {
        var boundary = containment(true);
        cells.put(SITE.a1(), Blocks.AIR);
        cells.put(SITE.a2(), Blocks.AIR);
        cells.put(SITE.a1().offset(SITE.shore()), Blocks.AIR);
        cells.put(SITE.a1().down(), Blocks.AIR);
        cells.put(SITE.a2().down(), Blocks.AIR);
        assertFalse(boundary.canWater(Stage.WATER_TRENCH, SITE.a1()));
        cells.remove(SITE.a1().offset(SITE.shore()));
        assertTrue(boundary.canWater(Stage.WATER_TRENCH, SITE.a1()));
        cells.put(SITE.a1(), Blocks.WATER);
        assertTrue(boundary.canPour(SITE.a1().down(), SITE.a1()));
        cells.put(SITE.a1().down(), Blocks.OBSIDIAN);
        cells.put(SITE.a2().down(), Blocks.OBSIDIAN);
        assertFalse(boundary.canCut(Stage.OPEN_MOLD_LEFT, SITE.a0(), SITE.a1()), "overhead still sealed");
        cells.put(SITE.a0().up(), Blocks.AIR);
        cells.put(SITE.a3().up(), Blocks.AIR);
        assertTrue(boundary.canCut(Stage.OPEN_MOLD_LEFT, SITE.a0(), SITE.a1()));
        assertFalse(boundary.canCut(Stage.OPEN_MOLD_RIGHT, SITE.a3(), SITE.a1()));
        cells.put(SITE.a0(), Blocks.AIR);
        assertTrue(boundary.canPour(SITE.a0(), SITE.a1()));
        assertFalse(boundary.canPour(SITE.a3(), SITE.a1()));
        cells.put(SITE.a2(), Blocks.WATER);
        assertTrue(boundary.canCut(Stage.OPEN_MOLD_RIGHT, SITE.a3(), SITE.a1()));
        cells.put(SITE.a3().offset(SITE.along()), Blocks.LAVA);
        assertFalse(boundary.canCut(Stage.OPEN_MOLD_RIGHT, SITE.a3(), SITE.a1()));
    }

    @Test void arrivingOnTheCorrectTreadStillRequiresBothBootsClearOfTheDrain() {
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos stand = BlockPos.ORIGIN;
            BlockPos drain = stand.down().offset(side);
            var center = Vec3d.ofBottomCenter(stand);
            var offset = Vec3d.of(side.getVector());
            var overhang = center.add(offset.multiply(.24));
            var boots = Box.of(overhang.add(0, .9, 0), .6, 1.8, .6);
            assertEquals(stand, BlockPos.ofFloored(overhang));
            assertTrue(PortalCaster.underfoot(boots, drain));
            var safe = PortalCaster.cutRetreat(stand, drain);
            assertTrue(safe.subtract(center).dotProduct(offset) < 0);
            var retreated = boots.offset(safe.subtract(overhang));
            assertTrue(PortalCaster.underfoot(retreated, stand.down()));
            assertFalse(PortalCaster.underfoot(retreated, drain));
        }
    }

    @Test void ongoingDrainageCanOutlastTheFirstWaitButAStagnantOpeningIsBounded() {
        assertFalse(PortalCaster.drainStalled(140, 120));
        assertTrue(PortalCaster.drainStalled(140, 10));
        assertTrue(PortalCaster.drainStalled(301, 300));
    }
}
