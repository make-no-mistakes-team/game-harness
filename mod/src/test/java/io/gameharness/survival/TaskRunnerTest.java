package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class TaskRunnerTest {
    @Test
    void replacementPickaxeNeedsATableOrEnoughWoodForBothTableAndHandles() {
        assertFalse(TaskRunner.canCraftStonePickaxe(3, 2, 0, 0, false));
        assertFalse(TaskRunner.canCraftStonePickaxe(3, 0, 0, 1, false));
        assertTrue(TaskRunner.canCraftStonePickaxe(3, 2, 0, 1, false));
        assertTrue(TaskRunner.canCraftStonePickaxe(3, 0, 2, 1, false));
        assertTrue(TaskRunner.canCraftStonePickaxe(3, 2, 0, 0, true));
        assertFalse(TaskRunner.canCraftStonePickaxe(2, 2, 4, 0, true));
    }

    @Test
    void pillarPlacementUsesTheStartingBlockEvenAfterFeetCrossTheNextBlockBoundary() {
        BlockPos base = new BlockPos(0, 62, 0);
        assertFalse(SurvivalReflexes.shouldPlaceBurrowPillarBlock(63.0, base));
        assertTrue(SurvivalReflexes.shouldPlaceBurrowPillarBlock(63.05, base));
    }

    @Test
    void surfaceTasksExtendTimeoutDuringActiveUndergroundClimbAndExploreCaveGetsDeepWindow() {
        assertTrue(TaskRunner.isSurfaceSeekingTask(TaskRunner.TaskKind.GATHER_WOOD));
        assertTrue(TaskRunner.isSurfaceSeekingTask(TaskRunner.TaskKind.GATHER_FOOD));
        assertFalse(TaskRunner.isSurfaceSeekingTask(TaskRunner.TaskKind.EXPLORE_CAVE));

        assertEquals(0, TaskRunner.effectiveActiveTicks(2500, 2500));
        assertEquals(400, TaskRunner.effectiveActiveTicks(2900, 2500));
        assertEquals(10800, TaskRunner.maxTaskTicks(TaskRunner.TaskKind.EXPLORE_CAVE, false));
        assertEquals(6000, TaskRunner.maxTaskTicks(TaskRunner.TaskKind.EXPLORE_CAVE, true));
        assertEquals(2400, TaskRunner.maxTaskTicks(TaskRunner.TaskKind.GATHER_WOOD, false));
    }

    @Test void onlyTheLastPartOfModelFieldWorkOffersAHandoff() {
        var wood = new TaskRunner.Task("logs", TaskRunner.TaskKind.GATHER_WOOD, "logs", 4, null, true, "model");
        assertTrue(TaskRunner.handoffDue(wood, 2160, false, false));
        assertFalse(TaskRunner.handoffDue(wood, TaskRunner.effectiveActiveTicks(2500, 900), false, false));
        var scout = new TaskRunner.Task("trip", TaskRunner.TaskKind.EXPLORE, "seek:a passage", 60, null, true, "model");
        assertTrue(TaskRunner.handoffDue(scout, 1600, false, false));
        assertFalse(TaskRunner.handoffDue(scout, 1600, false, true));
        var cut = new TaskRunner.Task("cut", TaskRunner.TaskKind.GATHER_BLOCK, "obsidian", 4, null, true, "model");
        assertFalse(TaskRunner.handoffDue(cut, 2400, false, false));
        assertTrue(TaskRunner.handoffDue(cut, 2960, false, false));
        var meal = new TaskRunner.Task("food", TaskRunner.TaskKind.SMELT, "porkchop", 2, null, true, "model");
        assertFalse(TaskRunner.handoffDue(meal, 2350, false, false));
        var local = new TaskRunner.Task("logs", TaskRunner.TaskKind.GATHER_WOOD, "logs", 4, null, true, "local");
        assertFalse(TaskRunner.handoffDue(local, 2350, false, false));
    }

    @Test void changingRoofHeightCannotStartAnAutomaticSurfaceTripOrLightingOrderInTheNether() {
        var trip = new TaskRunner.Task("scout", TaskRunner.TaskKind.EXPLORE, "seek:a valley", 96, null, true, "model");
        assertTrue(PassageLighting.lightRoute(trip, 0, 3));
        assertTrue(TaskRunner.surfaceSupplies(net.minecraft.world.World.OVERWORLD));
        assertFalse(TaskRunner.surfaceSupplies(net.minecraft.world.World.NETHER));
        assertFalse(TaskRunner.surfaceSupplies(net.minecraft.world.World.END));
    }

    @Test
    void onlyALocalLongDescentCanConsiderAnOptionalSupplyStop() {
        var departure = new PassageLighting.Departure();
        var search = new TaskRunner.Task("search", TaskRunner.TaskKind.EXPLORE_CAVE, "lava", -54, null, true, "local");
        var feet = new BlockPos(0, 57, 0);
        assertTrue(departure.eligible(search, false, feet, 100));
        assertFalse(departure.eligible(search, true, feet, 100));
        assertFalse(departure.eligible(search, false, feet.withY(-50), 100));
        var model = new TaskRunner.Task("order", TaskRunner.TaskKind.DIG_DOWN, "stone", -54, null, true, "model");
        assertFalse(departure.eligible(model, false, feet, 100));
    }

    @Test
    void drownEscapeRoutesAroundSolidAquiferWallAndUnderOverhangsToBreathableAir() {
        BlockPos start = new BlockPos(0, 12, 0);
        // Solid wall at (1, 12, 0); dry tunnel lies at (2, 12, 0) reachable by swimming around z=+1
        BlockPos wall = new BlockPos(1, 12, 0);
        BlockPos dryTunnel = new BlockPos(2, 12, 0);
        BlockPos stepAround = SurvivalReflexes.findDrownEscapeStep(
            start,
            6,
            p -> p.getY() == 12 && p.getX() >= 0 && p.getX() <= 2 && p.getZ() >= 0 && p.getZ() <= 1 && !p.equals(wall),
            p -> p.equals(dryTunnel)
        );
        assertEquals(new BlockPos(0, 12, 1), stepAround);

        // Flooded overhang at (1, 12, 0): must duck down to y=11 before emerging into dry pocket at (2, 12, 0)
        BlockPos stepDown = SurvivalReflexes.findDrownEscapeStep(
            start,
            6,
            p -> p.equals(new BlockPos(0, 11, 0))
                || p.equals(new BlockPos(1, 11, 0))
                || p.equals(new BlockPos(2, 11, 0))
                || p.equals(new BlockPos(2, 12, 0)),
            p -> p.equals(new BlockPos(2, 12, 0))
        );
        assertEquals(new BlockPos(0, 11, 0), stepDown);

        // Sealed pocket with no reachable air returns null so reflex digs a ceiling air pocket
        BlockPos sealed = SurvivalReflexes.findDrownEscapeStep(
            start,
            4,
            p -> p.equals(start),
            p -> false
        );
        assertNull(sealed);
    }

    @Test
    void emergencyShelterRequiresEitherAnActiveThreatOrAbilityToRegenerate() {
        assertFalse(SurvivalReflexes.isShelterUseful(0, false, 2.0f, 10, 0));
        assertTrue(SurvivalReflexes.isShelterUseful(1, false, 2.0f, 10, 0));
        assertTrue(SurvivalReflexes.isShelterUseful(0, true, 20.0f, 10, 0));
        assertTrue(SurvivalReflexes.isShelterUseful(0, false, 8.0f, 18, 0));
        assertTrue(SurvivalReflexes.isShelterUseful(0, false, 8.0f, 10, 2));
        assertFalse(SurvivalReflexes.isShelterUseful(0, false, 20.0f, 20, 4));
    }

    @Test
    void stoneMiningFinishesNearColumnFeetBeforeReachingDeeperFaceBlocks() {
        double nearFace = TaskRunner.scoreStoneTarget(1.1, 1, true);
        double nearFeetWithSolidFace = TaskRunner.scoreStoneTarget(1.1, 0, true);
        double nearFeetAfterFaceBroken = TaskRunner.scoreStoneTarget(1.1, 0, false);
        double farFace = TaskRunner.scoreStoneTarget(2.1, 1, true);

        // Same column: mine face first, then immediately mine feet below it before reaching column 2
        assertTrue(nearFace < nearFeetWithSolidFace);
        assertTrue(nearFeetAfterFaceBroken < farFace);
    }

    @Test
    void routeExecutorRejectsInPlaceJumpingAsProgressAndDetectsUnjumpableLedges() {
        var base = new net.minecraft.util.math.Vec3d(10.0, 20.8, -5.0);
        // Jumping 0.6 blocks straight up in place against a 2-high wall MUST NOT reset stuck ticks!
        var midJump = new net.minecraft.util.math.Vec3d(10.05, 21.4, -5.02);
        assertFalse(RouteExecutor.hasMadeRealRouteProgress(base, midJump, false, false));
        // Real horizontal step (0.5m) or grounded step-up (1.0m) DOES count as progress
        assertTrue(RouteExecutor.hasMadeRealRouteProgress(base, new net.minecraft.util.math.Vec3d(10.5, 20.8, -5.0), true, false));
        assertTrue(RouteExecutor.hasMadeRealRouteProgress(base, new net.minecraft.util.math.Vec3d(10.0, 21.8, -5.0), true, false));

        // 2-block ledge (dy=2.0) AND 1.5-block fence/wall collision shape (dy=1.5) are unjumpable; 1-block step-up (dy=1.0) is jumpable
        assertTrue(RouteExecutor.isPhysicallyUnjumpableLedge(20.0, 22));
        assertTrue(RouteExecutor.isPhysicallyUnjumpableSurface(20.0, 21.5));
        assertFalse(RouteExecutor.isPhysicallyUnjumpableLedge(20.0, 21));
        assertFalse(RouteExecutor.isPhysicallyUnjumpableSurface(20.0, 21.0));
    }

    @Test
    void fleeHysteresisAndStaleExplorePlanGuardWorkCleanly() {
        assertTrue(SurvivalReflexes.shouldHoldFleeHysteresis(100, 140, 13.0));
        assertFalse(SurvivalReflexes.shouldHoldFleeHysteresis(100, 140, 21.0));
        assertFalse(SurvivalReflexes.shouldHoldFleeHysteresis(145, 140, 13.0));

        assertTrue(TaskRunner.shouldPreserveLockedResourceTask(
            TaskRunner.TaskKind.GATHER_WOOD, true, TaskRunner.TaskKind.EXPLORE));
        assertFalse(TaskRunner.shouldPreserveLockedResourceTask(
            TaskRunner.TaskKind.GATHER_WOOD, false, TaskRunner.TaskKind.EXPLORE));
        assertFalse(TaskRunner.shouldPreserveLockedResourceTask(
            TaskRunner.TaskKind.GATHER_WOOD, true, TaskRunner.TaskKind.BUILD_SHELTER));
    }

    @Test
    void logScoringCommitsToSameTreeTrunkBeforeSwitchingToAnotherTree() {
        double upperTrunkSameTree = TaskRunner.scoreLogTarget(2.5, 2, 0.0, true);
        double otherTreeCloser = TaskRunner.scoreLogTarget(1.5, 0, 0.0, false);
        assertTrue(upperTrunkSameTree < otherTreeCloser);
    }

    @Test
    void treeLogSelectorAcceptsUphillDistantTreesAndTargetsTrunkBase() {
        // Distant cherry tree on top of a +12 block hill MUST be selectable at its trunk base!
        assertTrue(TaskRunner.isSelectableTreeLog(16.0, 12, false, 0));
        // Distant upper trunk log with observed base log directly underneath defers to the trunk base
        assertFalse(TaskRunner.isSelectableTreeLog(16.0, 13, true, 0));
        // Two available steps put a six-block-high trunk in reach, but prefer a lower exposed log.
        assertFalse(TaskRunner.isSelectableTreeLog(2.0, 6, false, 1));
        assertTrue(TaskRunner.isSelectableTreeLog(2.0, 6, false, 2));
        assertFalse(TaskRunner.isSelectableTreeLog(2.0, 6, true, 2));
        assertTrue(TaskRunner.isSelectableTreeLog(2.0, 3, true, 0));
    }

    @Test
    void headingContinuitySidestepsObstaclesWithoutRewarding180UTurns() {
        double macro = 0.0; // marching East
        // Dodging a local tree directly ahead (currentRad=0): a 45-deg sidestep must outrank a 180-deg U-turn!
        double blockedAhead = TaskRunner.headingContinuityScore(0.0, 0.0, macro, true, true, true);
        double sidestep45 = TaskRunner.headingContinuityScore(Math.PI / 4.0, 0.0, macro, true, true, true);
        double uTurn180 = TaskRunner.headingContinuityScore(Math.PI, 0.0, macro, true, true, true);
        assertTrue(sidestep45 > blockedAhead, "45-deg sidestep must beat blocked forward cone");
        assertTrue(sidestep45 > uTurn180 + 20.0, "Local obstacle sidestep must strongly beat 180-deg U-turn");

        // Switching macro heading (e.g. ocean coastline): +-90-deg flank must beat 180-deg backtracking!
        double flank90 = TaskRunner.headingContinuityScore(Math.PI / 2.0, 0.0, macro, true, true, false);
        double backtrack180 = TaskRunner.headingContinuityScore(Math.PI, 0.0, macro, true, true, false);
        assertTrue(flank90 > backtrack180, "Flank turn must outrank 180-deg backtrack");
    }

    @Test
    void surfaceExplorationPenalizesRevisitedSectorsAndRewardsUnvisitedLand() {
        assertTrue(TaskRunner.surfaceSectorScore(0) > 0.0);
        assertTrue(TaskRunner.surfaceSectorScore(1) < 0.0);
        assertTrue(TaskRunner.surfaceSectorScore(3) < TaskRunner.surfaceSectorScore(1));
        assertNotEquals(TaskRunner.surfaceSectorKey(0, 0), TaskRunner.surfaceSectorKey(8, 0));
        assertEquals(TaskRunner.surfaceSectorKey(1, 2), TaskRunner.surfaceSectorKey(7, 7));
        assertEquals(TaskRunner.surfaceRegionKey(1, 2), TaskRunner.surfaceRegionKey(31, 31));
        assertNotEquals(TaskRunner.surfaceRegionKey(0, 0), TaskRunner.surfaceRegionKey(32, 0));
    }

    @Test
    void perceptionRenderSightRangeAndAudioCueHelpersWorkHonestly() {
        assertEquals(64.0, Perception.computeRenderSightRange(4), 0.01);
        assertEquals(184.0, Perception.computeRenderSightRange(12), 0.01);
        assertEquals(192.0, Perception.computeRenderSightRange(16), 0.01);
        assertEquals("lava", Perception.classifyAudioCue("block.lava.pop"));
        assertEquals("lava", Perception.classifyAudioCue("block.lava.ambient"));
        assertEquals("water", Perception.classifyAudioCue("block.water.ambient"));
        assertEquals("food_animal", Perception.classifyAudioCue("entity.cow.ambient"));
        assertEquals("blaze", Perception.classifyAudioCue("entity.blaze.ambient"));
        assertEquals("enderman", Perception.classifyAudioCue("entity.enderman.ambient"));
        assertEquals("ghast", Perception.classifyAudioCue("entity.ghast.ambient"));
        assertNull(Perception.classifyAudioCue("entity.enderman.teleport"));
        assertNull(Perception.classifyAudioCue("block.stone.step"));
        assertEquals("E", Perception.quantizeCompass8(10.0, 0.0));
        assertEquals("S", Perception.quantizeCompass8(0.0, 10.0));
        assertEquals("N", Perception.quantizeCompass8(0.0, -10.0));
        assertEquals("W", Perception.quantizeCompass8(-10.0, 0.0));
    }

    @Test
    void humanizedEntityAimLagsBehindFastMotionAndRespectsDeadzone() {
        var prev = new net.minecraft.util.math.Vec3d(0.0, 64.0, 0.0);
        var next = new net.minecraft.util.math.Vec3d(4.0, 64.0, 0.0);
        var passiveTracked = Motor.stepTrackedPosition(prev, next, 0.22);
        var hostileTracked = Motor.stepTrackedPosition(prev, next, 0.42);
        assertTrue(passiveTracked.x > 0.0 && passiveTracked.x < 1.5);
        assertTrue(hostileTracked.x > passiveTracked.x && hostileTracked.x < 2.5);

        // Crosshair already on target within wide human deadzone does not continuously micro-lock
        assertFalse(Motor.shouldUpdateEntityAim(12.0, true, false, 0));
        assertFalse(Motor.shouldUpdateEntityAim(10.0, true, true, 0));
        // Small/medium drift while reaction cooldown is active waits instead of 20Hz aimbot lock
        assertFalse(Motor.shouldUpdateEntityAim(20.0, false, false, 2));
        assertFalse(Motor.shouldUpdateEntityAim(25.0, false, true, 2));
        // Large sudden flank turn (> 36 deg) still triggers a corrective flick
        assertTrue(Motor.shouldUpdateEntityAim(45.0, false, false, 2));
        assertTrue(Motor.shouldUpdateEntityAim(40.0, false, true, 1));
    }

    @Test
    void rawMeatIsSavedForCookingExceptInStarvationOrCriticalEmergency() {
        assertFalse(SurvivalReflexes.shouldAllowEmergencyRawFood(18.0f, 10, true));
        assertFalse(SurvivalReflexes.shouldAllowEmergencyRawFood(12.0f, 7, false));
        assertFalse(SurvivalReflexes.shouldAllowEmergencyRawFood(6.0f, 10, true));
        assertTrue(SurvivalReflexes.shouldAllowEmergencyRawFood(14.0f, 4, true));
        assertTrue(SurvivalReflexes.shouldAllowEmergencyRawFood(6.0f, 10, false));
    }

    @Test
    void hasWoodForRecipeRejectsOneStickPlusOnePlankForTwoStickTools() {
        // Exact Run #47 regression: 1 stick + 1 plank + 0 logs cannot craft sticks for stone_axe!
        assertFalse(TaskRunner.hasWoodForRecipe(2, 0, true, 1, 1, 0, true));
        assertTrue(TaskRunner.hasWoodForRecipe(2, 0, true, 1, 2, 0, true));
        assertTrue(TaskRunner.hasWoodForRecipe(2, 0, true, 2, 0, 0, true));
        // Missing crafting table requires 4 extra planks beyond sticks
        assertFalse(TaskRunner.hasWoodForRecipe(2, 0, true, 2, 3, 0, false));
        assertTrue(TaskRunner.hasWoodForRecipe(2, 0, true, 2, 4, 0, false));
        assertFalse(TaskRunner.hasWoodForRecipe(2, 0, true, 0, 5, 0, false));
        assertTrue(TaskRunner.hasWoodForRecipe(2, 0, true, 0, 6, 0, false));
        // One log converts to 4 planks (enough for 2 planks -> 4 sticks + table when 2 planks carried)
        assertTrue(TaskRunner.hasWoodForRecipe(2, 0, true, 0, 2, 1, false));
        // Bucket / furnace without table requires 4 planks
        assertFalse(TaskRunner.hasWoodForRecipe(0, 0, true, 4, 3, 0, false));
        assertTrue(TaskRunner.hasWoodForRecipe(0, 0, true, 0, 0, 1, false));
        // Wooden pickaxe needs 3 planks + 2 sticks + table
        assertFalse(TaskRunner.hasWoodForRecipe(2, 3, true, 0, 8, 0, false));
        assertTrue(TaskRunner.hasWoodForRecipe(2, 3, true, 0, 9, 0, false));
    }

    @Test
    void eatingGuardTurnsAwayFromInteractiveWorkstationsAndStrayScreens() {
        assertTrue(SurvivalReflexes.shouldTurnAwayBeforeEating(true, false, 1, false));
        assertTrue(SurvivalReflexes.shouldTurnAwayBeforeEating(false, true, 1, false));
        assertTrue(SurvivalReflexes.shouldTurnAwayBeforeEating(false, false, 8, false));
        assertFalse(SurvivalReflexes.shouldTurnAwayBeforeEating(false, false, 3, false));
        assertFalse(SurvivalReflexes.shouldTurnAwayBeforeEating(false, false, 20, true));
    }

    @Test
    void embeddedFeetDetectorCatchesFallingGravelWithoutTriggeringOnSoulSandOrSlabs() {
        // Exact Run #56 regression: falling gravel landed in feet block (y=43) while player.y=43.0 and head=air
        assertTrue(SurvivalReflexes.isFeetEmbeddedInSolid(false, false, 1.0, 43.0, 43));
        // Standing normally on soul sand / mud (height 0.875) or farmland (0.9375) or bottom slab (0.5)
        assertFalse(SurvivalReflexes.isFeetEmbeddedInSolid(false, false, 0.875, 42.875, 42));
        assertFalse(SurvivalReflexes.isFeetEmbeddedInSolid(false, false, 0.9375, 42.9375, 42));
        assertFalse(SurvivalReflexes.isFeetEmbeddedInSolid(false, false, 0.5, 42.5, 42));
        // Air/fluid, non-full-cube blocks (e.g. bamboo/fence/pane with maxY=1.0), or unbreakable/hazard blocks are excluded
        assertFalse(SurvivalReflexes.isFeetEmbeddedInSolid(true, false, 1.0, 43.0, 43));
        assertFalse(SurvivalReflexes.isFeetEmbeddedInSolid(false, true, 1.0, 43.0, 43));
    }

    @Test
    void oreTargetRangeGuardRejectsStaleCrossMapVeinsFromEarlierLives() {
        var playerPos = new net.minecraft.util.math.BlockPos(-14, 56, 205);
        var nearbyCaveCoal = new net.minecraft.util.math.BlockPos(-26, 40, 188);
        var staleCrossMapCoal = new net.minecraft.util.math.BlockPos(-73, 39, -126);
        assertTrue(Perception.isOreWithinRange(playerPos, nearbyCaveCoal, Perception.MAX_ORE_TARGET_DIST));
        assertFalse(Perception.isOreWithinRange(playerPos, staleCrossMapCoal, Perception.MAX_ORE_TARGET_DIST));
    }

    @Test
    void hazardDetourBranchWaypointStaysAboveAquiferInsteadOfPullingBackDown() {
        // Exact Run #81 regression: feet at y=49 after backing out of y=47 flooded aquifer while targetY=16
        assertEquals(50, TaskRunner.branchWaypointY(49, 16, true, false));
        assertEquals(50, TaskRunner.branchWaypointY(47, 16, true, true));
        // Normal branch mining without hazard still clamps toward targetY within +/-3
        assertEquals(46, TaskRunner.branchWaypointY(49, 16, false, false));
        assertEquals(16, TaskRunner.branchWaypointY(16, 16, false, false));
    }

    @Test
    void surfaceClimbDetourKeepsStraightHeadingAcrossWideAquiferUnlessBlocked() {
        // Progressing cleanly under a wide aquifer -> keep same heading instead of walking in a 4-way square loop
        assertEquals(1, TaskRunner.nextSurfaceClimbDetourDir(1, false, 10.5));
        assertEquals(1, TaskRunner.nextSurfaceClimbDetourDir(1, false, 5.0));
        // Blocked or stalled horizontally -> rotate 90 degrees
        assertEquals(2, TaskRunner.nextSurfaceClimbDetourDir(1, true, 12.0));
        assertEquals(2, TaskRunner.nextSurfaceClimbDetourDir(1, false, 2.0));
        assertEquals(0, TaskRunner.nextSurfaceClimbDetourDir(3, true, 0.0));
    }

    @Test
    void headingBadCooldownPreventsOneTickPingPongWhileAllowingImmediateWideWaterTurns() {
        assertFalse(TaskRunner.shouldFlipForHeadingBad(105, 100, false));
        assertFalse(TaskRunner.shouldFlipForHeadingBad(111, 100, false));
        assertTrue(TaskRunner.shouldFlipForHeadingBad(112, 100, false));
        assertTrue(TaskRunner.shouldFlipForHeadingBad(101, 100, true));
    }

    @Test
    void preserveLockedResourceTaskYieldsWhenHurtOrFarAway() {
        assertTrue(TaskRunner.shouldPreserveLockedResourceTask(
            TaskRunner.TaskKind.GATHER_WOOD, true, TaskRunner.TaskKind.EXPLORE, 18.0f, 6.0 * 6.0));
        // Must yield immediately to retreat navigate plans when hurt (< 12 HP) or target is far (> 14m)
        assertFalse(TaskRunner.shouldPreserveLockedResourceTask(
            TaskRunner.TaskKind.GATHER_WOOD, true, TaskRunner.TaskKind.NAVIGATE, 9.0f, 5.0 * 5.0));
        assertFalse(TaskRunner.shouldPreserveLockedResourceTask(
            TaskRunner.TaskKind.MINE_ORE, true, TaskRunner.TaskKind.EXPLORE, 20.0f, 18.0 * 18.0));
        // Concrete non-move plans always preempt
        assertFalse(TaskRunner.shouldPreserveLockedResourceTask(
            TaskRunner.TaskKind.GATHER_WOOD, true, TaskRunner.TaskKind.CRAFT, 20.0f, 3.0 * 3.0));
    }

    @Test
    void adjacentMineScoringCarvesColumnByColumnWithoutZigzagging() {
        // After breaking face block at (1,65,0): foot block directly beneath (same column) beats adjacent neighbor,
        // and both strongly beat a random distant zigzag block 3 ahead, 1 right, +1 up!
        double sameColFoot = TaskRunner.scoreAdjacentMineTarget(1.0, 0, false, 1.0, true);
        double adjacentFace = TaskRunner.scoreAdjacentMineTarget(1.41, 1, true, 1.0, false);
        double deeperAdjacentFace = TaskRunner.scoreAdjacentMineTarget(2.0, 1, true, 1.0, false);
        double randomZigzagFar = TaskRunner.scoreAdjacentMineTarget(3.16, 2, true, 2.45, false);

        assertTrue(sameColFoot < adjacentFace, "Same-column foot block must finish before moving sideways");
        assertTrue(adjacentFace < deeperAdjacentFace, "Closer adjacent column must beat deeper column");
        assertTrue(deeperAdjacentFace + 4.0 < randomZigzagFar, "Coherent adjacent block must crush random distant zigzag");
    }

    @Test
    void frontFootBlockerClearsCloserShinWallBeforeReachingTwoBlocksDeep() {
        // Reaching 2 blocks horizontally at foot level (dy=0) over a solid front foot block -> MUST clear front foot block first!
        assertTrue(TaskRunner.shouldClearFrontFootBlocker(2, 0, true, true, true));
        assertTrue(TaskRunner.shouldClearFrontFootBlocker(3, 0, true, true, true));
        // Reaching 2 blocks horizontally at face level (dy=1) under a low ceiling -> MUST clear front foot block first!
        assertTrue(TaskRunner.shouldClearFrontFootBlocker(2, 1, true, true, false));
        // Open-air natural 1-block terrace step where player CAN step up onto it to mine dy=1 -> don't break floor step unnecessarily
        assertFalse(TaskRunner.shouldClearFrontFootBlocker(2, 1, true, true, true));
        // Never break a bridge with no solid floor underneath, or when target is already 1 block away
        assertFalse(TaskRunner.shouldClearFrontFootBlocker(2, 0, true, false, false));
        assertFalse(TaskRunner.shouldClearFrontFootBlocker(1, 0, true, true, false));
    }

    @Test
    void exposedOreContinuationRespectsToolInventoryAndFuelNeeds() {
        assertTrue(TaskRunner.shouldFinishExposedOreVein(MiningFace.Kind.IRON, 2, false, 10));
        assertFalse(TaskRunner.shouldFinishExposedOreVein(MiningFace.Kind.IRON, 1, false, 10));
        assertFalse(TaskRunner.shouldFinishExposedOreVein(MiningFace.Kind.IRON, 2, false, 1));
        assertFalse(TaskRunner.shouldFinishExposedOreVein(MiningFace.Kind.DIAMOND, 2, false, 10));
        assertTrue(TaskRunner.shouldFinishExposedOreVein(MiningFace.Kind.COAL, 1, true, 10));
        assertFalse(TaskRunner.shouldFinishExposedOreVein(MiningFace.Kind.COAL, 1, false, 10));
    }

    @Test
    void scaffoldRankingUsesMostDisposableBlocksBeforeCobblestoneAndPlanks() {
        int dirt = Motor.scaffoldDisposableRankById("dirt");
        int netherrack = Motor.scaffoldDisposableRankById("netherrack");
        int granite = Motor.scaffoldDisposableRankById("granite");
        int andesite = Motor.scaffoldDisposableRankById("andesite");
        int terracotta = Motor.scaffoldDisposableRankById("red_terracotta");
        int deepslate = Motor.scaffoldDisposableRankById("cobbled_deepslate");
        int cobble = Motor.scaffoldDisposableRankById("cobblestone");
        int planks = Motor.scaffoldDisposableRankById("oak_planks");

        assertTrue(dirt < netherrack);
        assertTrue(netherrack < granite);
        assertEquals(granite, andesite);
        assertTrue(granite < terracotta);
        assertTrue(terracotta < deepslate);
        assertTrue(deepslate < cobble);
        assertTrue(cobble < planks);
        assertTrue(Motor.isNonFlammableScaffoldPath("dirt"));
        assertTrue(Motor.isNonFlammableScaffoldPath("granite"));
        assertTrue(Motor.isNonFlammableScaffoldPath("cobblestone"));
        assertFalse(Motor.isNonFlammableScaffoldPath("oak_planks"));
        assertEquals(Integer.MAX_VALUE, Motor.scaffoldDisposableRankById("iron_ingot"));
    }
}
