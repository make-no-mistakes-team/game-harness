package io.gameharness.survival;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PathfinderBridgeTest {
    @Test
    void doesNotBridgeOverOneOrTwoBlockDryDrops() {
        assertFalse(Pathfinder.shouldBridgeOverDrop(false, true, false, false),
            "Should step down onto dry solid ground 1 block below instead of bridging");
        assertFalse(Pathfinder.shouldBridgeOverDrop(false, false, true, true),
            "Should step down onto dry solid ground 2 blocks below instead of bridging");
    }

    @Test
    void bridgesOverWaterDeepDropsAndUnknownAbyss() {
        assertTrue(Pathfinder.shouldBridgeOverDrop(true, true, false, false),
            "Should allow bridging over water/fluid even if shallow");
        assertTrue(Pathfinder.shouldBridgeOverDrop(false, false, true, false),
            "Should allow bridging over >=3-block dry drops");
        assertTrue(Pathfinder.shouldBridgeOverDrop(false, false, false, false),
            "Should allow bridging over unobserved or hazard drops");
    }

    @Test
    void bridgeEdgeTargetLeansPastBlockBoundarySoSideFaceIsVisibleForPlacement() {
        var from = new net.minecraft.util.math.BlockPos(52, 83, -31);
        var to = new net.minecraft.util.math.BlockPos(53, 83, -31);
        var edge = RouteExecutor.bridgeEdgeTarget(from, to);
        assertTrue(edge.x > 53.0 && edge.x < 53.3);
        assertEquals(-30.5, edge.z, 1e-6);
    }

    @Test
    void deepAbyssSkyBridgesCarrySteepEscalatingCost() {
        double waterBridge = Pathfinder.bridgeStepCost(true, false, false);
        double shallowBridge = Pathfinder.bridgeStepCost(false, false, false);
        double firstAbyssBridge = Pathfinder.bridgeStepCost(false, true, false);
        double chainedAbyssBridge = Pathfinder.bridgeStepCost(false, true, true);
        assertEquals(28.0, waterBridge, 1e-6);
        assertEquals(28.0, shallowBridge, 1e-6);
        assertTrue(firstAbyssBridge >= 80.0, "Deep abyss bridge should be heavily penalized over walking around rim");
        assertTrue(chainedAbyssBridge > firstAbyssBridge, "Chained deep sky-bridges should escalate in cost");
    }

    @Test
    void pillarFloorAimAcceptsCrouchedDownwardPitchWhenFloorUpFaceIsConfirmed() {
        // Crouched eye height (1.27m) at 0.145m off-center produces ~83.48 deg pitch — must still jump & pillar!
        assertTrue(RouteExecutor.isPillarFloorAimed(83.48f, true));
        assertTrue(RouteExecutor.isPillarFloorAimed(89.0f, true));
        assertFalse(RouteExecutor.isPillarFloorAimed(89.0f, false));
        assertFalse(RouteExecutor.isPillarFloorAimed(45.0f, true));
    }

    @Test
    void pillarHeadroomGuardOnlyRunsOnGroundNotMidJumpUnderThreeHighCeiling() {
        assertTrue(RouteExecutor.shouldCheckPillarHeadroom(true, false));
        assertFalse(RouteExecutor.shouldCheckPillarHeadroom(true, true));
        assertFalse(RouteExecutor.shouldCheckPillarHeadroom(false, false));
        assertFalse(RouteExecutor.shouldCheckPillarHeadroom(false, true));
    }

    @Test
    void walkingAroundOpenCaveLedgeBeatsBreakingStoneInFloor() {
        // Stone break ticks with stone pickaxe = 11.25 -> rockDigCost + openFloorTrenchPenalty must beat walking 8 blocks + 1-block drop!
        double singleStoneTrench = 7.5 + Pathfinder.rockDigCost(11.25, 0.0) + Pathfinder.openFloorTrenchPenalty();
        double walkAroundAndDrop = 8 * 4.2 + 8.7;
        assertTrue(walkAroundAndDrop < singleStoneTrench,
            "Walking 8 blocks around a cave ledge (" + walkAroundAndDrop + ") must be strictly cheaper than digging a stone floor trench (" + singleStoneTrench + ")");
    }

    @Test
    void digDownYieldsImmediatelyToOpenNaturalCavesAndRavines() {
        assertTrue(TaskRunner.shouldBreakIntoOpenCaveFromDigDown(false, false, 10, true, false));
        assertTrue(TaskRunner.shouldBreakIntoOpenCaveFromDigDown(false, false, 0, true, true));
        assertTrue(TaskRunner.shouldBreakIntoOpenCaveFromDigDown(true, false, 0, false, false));
        assertFalse(TaskRunner.shouldBreakIntoOpenCaveFromDigDown(false, false, 2, true, false));
        assertFalse(TaskRunner.shouldBreakIntoOpenCaveFromDigDown(false, false, 12, false, false));
    }
}
