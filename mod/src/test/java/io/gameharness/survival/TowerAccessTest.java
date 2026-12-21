package io.gameharness.survival;

import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class TowerAccessTest {
    @Test void reuseAPerchOnlyForDistinctNearbyTowerSightings() {
        Vec3d here = new Vec3d(20, 85, 10);
        Vec3d neighbor = here.add(24, -12, 0);
        assertTrue(TowerAccess.worthChecking(here, neighbor, 40, List.of()));
        assertFalse(TowerAccess.worthChecking(here, neighbor, 40, List.of(neighbor.add(1, 2, 2))));
        assertFalse(TowerAccess.worthChecking(here, neighbor, 16, List.of()));
        assertFalse(TowerAccess.worthChecking(here, here.add(6, 8, 0), 40, List.of()));
        assertTrue(TowerAccess.shouldDescend(TowerAccess.Phase.CHECK_NEARBY, false, true, false));
    }

    @Test void voluntaryExitsKeepWaterAndEnoughBlocksForTheNextClimb() {
        assertTrue(TowerEscape.canSpareColumn(29, 42, true, true, 40));
        assertFalse(TowerEscape.canSpareColumn(29, 41, true, true, 40));
        assertFalse(TowerEscape.canSpareColumn(29, 42, false, true, 40));
        assertTrue(TowerEscape.canSpareColumn(15, 96, false, true, 40));
        assertFalse(TowerEscape.canSpareColumn(29, 96, true, false, 40));
        assertFalse(TowerEscape.canSpareColumn(29, 96, true, true, 30));
        assertFalse(TowerEscape.canSpareColumn(4, 96, true, true, 40));
    }

    @Test void voluntaryDropRequiresTheAdjacentColumnClearAllTheWayDownToTheIsland() {
        BlockPos top = new BlockPos(-7, 85, 6);
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos feet = top.offset(side).down(24);
            assertTrue(TowerEscape.clearDrop(top, side, feet, 60, List.of()));
            assertFalse(TowerEscape.clearDrop(top, side, feet.offset(side), 60, List.of()));
            assertFalse(TowerEscape.clearDrop(top, side, feet.up(8), 60, List.of()));
            assertFalse(TowerEscape.clearDrop(top, side, feet.down(20), 60, List.of()));
            for (int height : new int[]{0, 10, 23}) {
                var cloud = new DragonSight.Breath(Vec3d.ofCenter(feet.up(height)), 3);
                assertFalse(TowerEscape.clearDrop(top, side, feet, 60, List.of(cloud)));
            }
        }
    }

    @Test void landingOnAnElevatedFragmentDoesNotReturnControlToOrdinaryTravel() {
        assertEquals(TowerAccess.Phase.LANDING, TowerAccess.afterFall(1, false, false));
        assertEquals(TowerAccess.Phase.DESCEND, TowerAccess.afterFall(14, true, true));
        assertEquals(TowerAccess.Phase.RECOVER, TowerAccess.afterFall(13, true, false));
        assertEquals(TowerAccess.Phase.IDLE, TowerAccess.afterFall(0, true, false));
    }

    @Test void escapeFromBreathUsesObservedGroundAndWaterInsteadOfMiningThroughMoreDamage() {
        assertTrue(TowerEscape.allowed(6, 2, true, true));
        assertTrue(TowerEscape.allowed(19, 20, true, true));
        assertTrue(TowerEscape.allowed(1, 2, false, true));
        assertFalse(TowerEscape.allowed(6, 20, false, true));
        assertFalse(TowerEscape.allowed(19, 20, true, false));
        assertFalse(TowerEscape.allowed(70, 20, true, true));
        assertFalse(TowerEscape.allowed(Double.NaN, 20, true, true));
    }
    @Test void newOrdersAndDangerYieldAtTheNextSafeStep() {
        var climbing = TowerAccess.Phase.ASCEND;
        assertTrue(TowerAccess.shouldDescend(climbing, false, true, false));
        assertFalse(TowerAccess.shouldDescend(climbing, true, true, false));
        assertFalse(TowerAccess.shouldDescend(climbing, false, false, false));
        assertTrue(TowerAccess.shouldDescend(TowerAccess.Phase.FIRE, false, false, true));
        assertTrue(TowerAccess.shouldDescend(TowerAccess.Phase.OPEN, false, true, false));
        assertTrue(TowerAccess.shouldDescend(TowerAccess.Phase.MELEE, false, true, false));
        assertFalse(TowerAccess.shouldDescend(TowerAccess.Phase.DESCEND, false, true, true));
        assertFalse(TowerAccess.shouldDescend(TowerAccess.Phase.RECOVER, false, true, true));
    }

    @Test void meleeApproachRemainsOnTheObservedSideWithRoomForALowerCoveredStance() {
        Vec3d crystal = new Vec3d(-12.5, 85, 23.5);
        for (Direction side : List.of(Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST)) {
            Vec3d here = Vec3d.ofCenter(BlockPos.ofFloored(crystal).offset(side, 15).down(20));
            var site = TowerAccess.meleeSite(crystal, here);
            assertEquals(crystal, site.pillar());
            assertEquals(side, TowerAccess.facing(crystal, site.stance()));
            assertEquals(4, ArenaSearch.horizontal(crystal, site.stance()), .01);
        }
    }

    @Test void inspectMoreHeightOnlyWhenTheTowerStillExtendsAboveThePerch() {
        assertEquals(25, TowerAccess.nextSurvey(20, 84, 98));
        assertEquals(35, TowerAccess.nextSurvey(30, 94, 98));
        assertEquals(42, TowerAccess.nextSurvey(40, 100, 103));
        assertEquals(42, TowerAccess.nextSurvey(42, 102, 110));
        assertEquals(20, TowerAccess.nextSurvey(20, 84, 79));
        assertEquals(25, TowerAccess.nextSurvey(25, 89, Integer.MIN_VALUE));
    }

    @Test void approachStaysOnTheObserversSideOfTheCage() {
        var seen = new BlockPos(-27, 82, 50);
        for (var dir : List.of(Direction.EAST, Direction.WEST, Direction.NORTH, Direction.SOUTH)) {
            var eye = Vec3d.ofCenter(seen.offset(dir, 13).down(19));
            var site = TowerAccess.cageSite(seen, eye);
            assertEquals(Vec3d.ofCenter(seen), site.pillar());
            assertEquals(Vec3d.ofBottomCenter(seen.offset(dir, 2)), site.stance());
            assertEquals(seen, site.cage());
            var lane = TowerAccess.outsideOpening(site);
            assertNull(lane.cage());
            assertEquals(14, ArenaSearch.horizontal(lane.pillar(), lane.stance()), .01);
            assertEquals(dir, TowerAccess.facing(lane.pillar(), lane.stance()));
        }
    }

    @Test void eachPillarStepIsOnePlacementAndNeverAMiningOrder() {
        var feet = new BlockPos(-17, 72, 9);
        var plan = TowerAccess.pillarStep(feet);
        assertTrue(plan.observedTravel());
        assertEquals(1, plan.steps().size());
        var step = plan.steps().getFirst();
        assertEquals(Pathfinder.MoveKind.PILLAR, step.kind());
        assertEquals(feet.up(), step.to());
        assertTrue(step.toBreak().isEmpty());
        assertEquals(List.of(feet), step.toPlace());
    }

    @Test void descentRequiresAnOwnedBlockUnderFootAndASafeLanding() {
        var floor = new BlockPos(13, 69, -25);
        var feet = floor.up();
        assertTrue(TowerAccess.safeToRemove(floor, floor, feet, true, true, true, false));
        assertFalse(TowerAccess.safeToRemove(floor, floor.east(), feet, true, true, true, false));
        assertFalse(TowerAccess.safeToRemove(floor, floor, feet.south(), true, true, true, false));
        assertFalse(TowerAccess.safeToRemove(floor, floor, feet, false, true, true, false));
        assertFalse(TowerAccess.safeToRemove(floor, floor, feet, true, false, true, false));
        assertFalse(TowerAccess.safeToRemove(floor, floor, feet, true, true, false, false));
        assertFalse(TowerAccess.safeToRemove(floor, floor, feet, true, true, true, true));
    }
}
