package io.gameharness.survival;

import static io.gameharness.survival.MiningFace.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class MiningPursuitTest {
    @BeforeAll
    static void bootstrap() {
        VanillaTags.load();
    }

    private static Pathfinder.Plan approach(MiningFace.Pursuit pursuit, Perception sight,
                                            BlockPos feet, BlockPos ore, int blocks, boolean landmark) {
        var approach = pursuit.approach(feet, ore, sight, p -> !sight.isNearKnownLava(p.getX(), p.getY(), p.getZ()),
            blocks, landmark, false);
        return new Pathfinder().search(sight, null, feet, approach.goal(), approach.options());
    }

    @Test
    void enoughBlocksForTheClimbBeatALoneDirtButDoNotWasteUsefulCobble() {
        var inv = new SimpleInventory(36);
        inv.setStack(0, new ItemStack(Items.DIRT));
        inv.setStack(10, new ItemStack(Items.COBBLESTONE, 8));
        inv.setStack(11, new ItemStack(Items.ANDESITE, 7));
        assertEquals(10, TaskRunner.passageStack(inv, 8));
        assertEquals(11, TaskRunner.passageStack(inv, 7));
        assertEquals(0, TaskRunner.passageStack(inv, 0));
    }

    @Test
    void changingFacesDoesNotPayForAnotherLapButAConfirmedCutOrNewGroundCan() {
        var pursuit = new MiningFace.Pursuit();
        var seam = BlockPos.ORIGIN;
        var lip = seam.east(10).up(3);
        for (int tick = 0; tick < 220; tick++) {
            var target = tick < 80 ? seam : tick < 160 ? seam.east() : seam.east().down();
            var feet = tick % 40 < 20 ? lip : lip.east(4).up();
            assertTrue(pursuit.advance(target, feet, 0, tick));
        }
        assertFalse(pursuit.advance(seam.east(), lip, 0, 220));
        assertFalse(pursuit.advance(seam, lip, 0, 221));
        assertTrue(pursuit.advance(seam, lip.west(), 0, 222));
        for (int tick = 223; tick < 442; tick++) assertTrue(pursuit.advance(seam, lip, 0, tick));
        pursuit.cutOre(seam.south(9));
        assertFalse(pursuit.advance(seam, lip, 0, 442));
        pursuit.cutOre(seam);
        assertFalse(pursuit.canSearchElsewhere(null));
        assertTrue(pursuit.advance(seam.east(), lip, 0, 443));
    }

    @Test
    void aRangeEdgeOrderKeepsOneCloserExposureThroughTheFirstUphillBump() {
        var pursuit = new MiningFace.Pursuit();
        var lip = BlockPos.ORIGIN;
        var deep = lip.add(8, -63, -4);
        var nearer = lip.add(12, -47, 5);
        var obstructed = lip.add(9, -42, 4);
        var unrelated = lip.west(8);
        assertTrue(Perception.isOreWithinRange(lip, deep, Perception.MAX_ORE_TARGET_DIST));
        assertFalse(Perception.isOreWithinRange(lip.up(), deep, Perception.MAX_ORE_TARGET_DIST));
        var observed = java.util.List.of(deep, nearer, obstructed, unrelated);
        assertEquals(nearer, pursuit.chooseSite(deep, lip, observed, p -> !p.equals(obstructed)));
        pursuit.advance(nearer, lip, 0, 1);
        assertEquals(nearer, pursuit.chooseSite(deep, lip.up(2), observed, p -> true));
        assertTrue(Perception.isOreWithinRange(lip.up(2), pursuit.site(deep), Perception.MAX_ORE_TARGET_DIST));
        pursuit.cutOre(nearer);
        assertEquals(nearer, pursuit.site(deep));
        pursuit.reset();
        assertEquals(deep, pursuit.site(deep));
        assertEquals(deep, pursuit.chooseSite(deep, lip.down(5), observed, p -> true));
        assertEquals(deep, pursuit.chooseSite(deep, lip, observed, p -> p.equals(deep) || p.equals(unrelated)));
        assertEquals(deep, pursuit.chooseSite(deep, lip, observed, p -> p.equals(nearer)));
        assertEquals(deep, pursuit.chooseSite(deep, lip.up(3), observed, p -> true));
    }

    @Test
    void aDeepWitnessedDepositLeadsDownAnObservedTreadWithoutAClimbOrShaft() {
        var sight = new Perception(null, false);
        var lip = BlockPos.ORIGIN;
        var deep = lip.add(8, -63, -4);
        var nearer = lip.add(12, -47, 5);
        var lower = lip.east().down();
        var upper = lip.west().up();
        for (var p : java.util.List.of(deep, nearer)) sight.recordObserved(p, Blocks.IRON_ORE.getDefaultState(), false);
        for (var p : java.util.List.of(lip, upper, lower)) {
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            for (int i = 0; i <= 2; i++) sight.recordObserved(p.up(i), Blocks.AIR.getDefaultState(), false);
        }
        for (var ore : java.util.List.of(deep, nearer)) {
            var pursuit = new MiningFace.Pursuit();
            pursuit.advance(ore, lip, 0, 1);
            var route = approach(pursuit, sight, lip, ore, 8, false);
            assertTrue(route.complete());
            assertEquals(lower, route.bestNode());
            assertEquals(1, route.steps().size());
            assertEquals(Pathfinder.MoveKind.DROP, route.steps().getFirst().kind());
            assertTrue(route.steps().getFirst().toBreak().isEmpty());
        }
        var pursuit = new MiningFace.Pursuit();
        pursuit.advance(deep, lip, 0, 1);
        sight.recordObserved(lower, Blocks.DIRT.getDefaultState(), false);
        var stair = approach(pursuit, sight, lip, deep, 8, false);
        assertTrue(stair.complete());
        assertEquals(java.util.List.of(lower), stair.steps().getFirst().toBreak());
        assertEquals(Pathfinder.MoveKind.STAIR_DOWN, stair.steps().getFirst().kind());
        sight.recordObserved(lower.down(), Blocks.LAVA.getDefaultState(), false);
        assertTrue(approach(pursuit, sight, lip, deep, 8, false).isEmpty());
        sight.recordObserved(lower.down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(lower, Blocks.WATER.getDefaultState(), false);
        assertTrue(approach(pursuit, sight, lip, deep, 8, false).isEmpty());
    }

    @Test
    void anUnconfirmedHintCannotAuthorizeAStairAndAWitnessCannotJustifyCuttingAwayFromIt() {
        var sight = new Perception(null, false);
        var pursuit = new MiningFace.Pursuit();
        var lip = BlockPos.ORIGIN;
        var deep = lip.add(9, -38, 0);
        pursuit.advance(deep, lip, 0, 1);
        assertFalse(pursuit.approach(lip, deep, sight, p -> true, 0, true, false).options().allowHypotheses());
        assertFalse(pursuit.approach(lip, deep, sight, p -> true, 0, false, false).options().allowHypotheses());
        sight.recordObserved(deep, Blocks.IRON_ORE.getDefaultState(), false);
        var goal = pursuit.approach(lip, deep, sight, p -> true, 0, false, false).goal();
        var away = lip.west().down();
        var toward = lip.east().down();
        assertFalse(goal.allowsStep(new Pathfinder.Step(lip, away, Pathfinder.MoveKind.STAIR_DOWN,
            java.util.List.of(away), java.util.List.of(), 10)));
        assertTrue(goal.allowsStep(new Pathfinder.Step(lip, toward, Pathfinder.MoveKind.STAIR_DOWN,
            java.util.List.of(toward), java.util.List.of(), 10)));
    }

    @Test
    void ordinaryOrePursuitAllowsASafeTraverseButNotAnOutOfRangeIntermediateStep() {
        var sight = new Perception(null, false);
        var lip = BlockPos.ORIGIN;
        var target = lip.add(63, 0, 8);
        var goal = new MiningFace.Pursuit().oreStance(target, sight, p -> true);
        var path = java.util.List.<BlockPos>of();
        assertTrue(goal.allowsStep(new Pathfinder.Step(lip, lip.north(), Pathfinder.MoveKind.WALK, path, path, 4)));
        assertFalse(goal.allowsStep(new Pathfinder.Step(lip, lip.west(), Pathfinder.MoveKind.WALK, path, path, 4)));
        assertTrue(Pathfinder.Goal.near(target, 1).allowsStep(
            new Pathfinder.Step(lip, lip.west(), Pathfinder.MoveKind.WALK, path, path, 4)));
    }

    @Test
    void aTallAdjacentShelfCanBeRevisitedWithStockAfterTheFirstApproachFailed() {
        var sight = new Perception(null, false);
        var pursuit = new MiningFace.Pursuit();
        var feet = BlockPos.ORIGIN;
        var ore = feet.east().up(10);
        sight.recordObserved(ore, Blocks.IRON_ORE.getDefaultState(), false);
        sight.recordObserved(ore.down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(feet.down(), Blocks.STONE.getDefaultState(), false);
        for (int i = 0; i <= 10; i++) sight.recordObserved(feet.up(i), Blocks.AIR.getDefaultState(), false);
        pursuit.advance(ore, feet, 0, 1);
        assertTrue(approach(pursuit, sight, feet, ore, 8, false).isEmpty());
        pursuit.decline(ore);
        assertTrue(pursuit.declined(ore));
        pursuit.reset();
        pursuit.advance(ore, feet, 0, 100);
        assertFalse(pursuit.declined(ore));
        var plan = approach(pursuit, sight, feet, ore, 9, false);
        assertTrue(plan.complete());
        assertEquals(feet.up(9), plan.bestNode());
        assertEquals(9, plan.steps().stream().mapToInt(s -> s.toPlace().size()).sum());
        assertTrue(plan.steps().stream().allMatch(s -> s.kind() == Pathfinder.MoveKind.PILLAR && s.toBreak().isEmpty()));
        sight.recordObserved(feet.up(6), Blocks.WATER.getDefaultState(), false);
        assertFalse(approach(pursuit, sight, feet, ore, 10, false).complete());
    }

    @Test
    void aShortSurveyClimbNeedsKnownHeadroomStockAndAnActualSeam() {
        var sight = new Perception(null, false);
        var pursuit = new MiningFace.Pursuit();
        var feet = BlockPos.ORIGIN;
        var ore = feet.west().up(6);
        sight.recordObserved(ore, Blocks.IRON_ORE.getDefaultState(), false);
        sight.recordObserved(ore.down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(feet.down(), Blocks.STONE.getDefaultState(), false);
        for (int i = 0; i <= 2; i++) sight.recordObserved(feet.up(i), Blocks.AIR.getDefaultState(), false);
        pursuit.advance(ore, feet, 0, 1);
        assertTrue(approach(pursuit, sight, feet, ore, 5, false).isEmpty());
        assertTrue(pursuit.retry(2));
        assertTrue(pursuit.retry(15));
        assertTrue(approach(pursuit, sight, feet, ore, 4, false).isEmpty());
        var plan = approach(pursuit, sight, feet, ore, 5, false);
        assertEquals(feet.up(), plan.bestNode());
        assertEquals(Pathfinder.MoveKind.PILLAR, plan.steps().getFirst().kind());
        assertFalse(MiningFace.pickupReach(ore, sight, 0, 1, 0));
        sight.recordObserved(feet.up(2), Blocks.BEDROCK.getDefaultState(), false);
        assertTrue(approach(pursuit, sight, feet, ore, 5, false).isEmpty());
        sight.recordObserved(feet.up(2), Blocks.AIR.getDefaultState(), false);
        assertTrue(approach(pursuit, sight, feet, ore, 5, true).isEmpty());
        for (int i = 3; i <= 6; i++) sight.recordObserved(feet.up(i), Blocks.AIR.getDefaultState(), false);
        assertEquals(feet.up(5), approach(pursuit, sight, feet, ore, 5, false).bestNode(),
            "Reacquiring the face should try the full stance, not another viewpoint");
    }

    @Test
    void aFloorSeamCanBeWorkedFromASupportedSidePocketWithoutTunnellingThroughTheWall() {
        var sight = new Perception(null, false);
        var pursuit = new MiningFace.Pursuit();
        var feet = BlockPos.ORIGIN;
        var ore = feet.down();
        var pocket = feet.north();
        sight.recordObserved(ore, Blocks.IRON_ORE.getDefaultState(), false);
        sight.recordObserved(ore.down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(feet, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(feet.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(pocket, Blocks.DIRT.getDefaultState(), false);
        sight.recordObserved(pocket.up(), Blocks.DIRT.getDefaultState(), false);
        sight.recordObserved(pocket.down(), Blocks.STONE.getDefaultState(), false);
        pursuit.advance(ore, feet, 0, 1);
        var plan = approach(pursuit, sight, feet, ore, 0, false);
        assertTrue(plan.complete());
        assertEquals(pocket, plan.bestNode());
        assertEquals(java.util.List.of(pocket.up(), pocket), plan.steps().getFirst().toBreak());
        assertFalse(MiningFace.supports(new Box(.2, 0, -.8, .8, 1.8, -.2), ore));
        sight.recordObserved(pocket.up(2), Blocks.GRAVEL.getDefaultState(), false);
        assertTrue(approach(pursuit, sight, feet, ore, 0, false).isEmpty());
        sight.recordObserved(pocket.up(2), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(pocket.west(), Blocks.WATER.getDefaultState(), false);
        assertTrue(approach(pursuit, sight, feet, ore, 0, false).isEmpty());
        sight.recordObserved(pocket.west(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(pocket.down(), Blocks.AIR.getDefaultState(), false);
        assertTrue(approach(pursuit, sight, feet, ore, 0, false).isEmpty());
    }

    @Test
    void aLowFaceUsesASupportedStairAndASecondStanceWhenTheFirstIsOccluded() {
        var sight = new Perception(null, false);
        var pursuit = new MiningFace.Pursuit();
        var feet = BlockPos.ORIGIN;
        var ore = feet.east(2).down(2);
        var tread = feet.east().down();
        sight.recordObserved(ore, Blocks.COAL_ORE.getDefaultState(), false);
        sight.recordObserved(feet.down(), Blocks.STONE.getDefaultState(), false);
        for (var p : java.util.List.of(feet, tread.up(), tread.south().up())) {
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
        for (var p : java.util.List.of(tread, tread.south())) {
            sight.recordObserved(p, Blocks.DIRT.getDefaultState(), false);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
        }
        pursuit.advance(ore, feet, 0, 1);
        var plan = approach(pursuit, sight, feet, ore, 0, false);
        assertTrue(plan.complete());
        assertEquals(tread, plan.bestNode());
        assertEquals(Pathfinder.MoveKind.STAIR_DOWN, plan.steps().getFirst().kind());
        sight.recordObserved(tread, Blocks.AIR.getDefaultState(), false);
        pursuit.advance(ore, tread, 1, 20);
        assertTrue(pursuit.anotherStance(tread));
        var alternate = approach(pursuit, sight, tread, ore, 0, false);
        assertTrue(alternate.complete());
        assertEquals(tread.south(), alternate.bestNode());
        sight.recordObserved(tread.south().down(), Blocks.MAGMA_BLOCK.getDefaultState(), false);
        assertFalse(approach(pursuit, sight, tread, ore, 0, false).complete());
    }

    @Test
    void aFailedLongApproachCannotKeepEndingOnTheSameLipButOneNewStepCounts() {
        var sight = new Perception(null, false);
        var pursuit = new MiningFace.Pursuit();
        var feet = BlockPos.ORIGIN;
        var ore = feet.north(18);
        sight.recordObserved(ore, Blocks.COAL_ORE.getDefaultState(), false);
        for (int i = 0; i <= 4; i++) {
            var p = feet.north(i);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
        pursuit.advance(ore, feet, 0, 1);
        var oldLip = approach(pursuit, sight, feet, ore, 0, false);
        assertFalse(oldLip.complete());
        assertEquals(feet.north(4), oldLip.bestNode());
        pursuit.advance(ore, oldLip.bestNode(), 0, 41);
        pursuit.advance(ore, feet, 0, 81);
        assertTrue(approach(pursuit, sight, feet, ore, 0, false).isEmpty());
        pursuit.retry(82);
        pursuit.retry(95);
        assertTrue(approach(pursuit, sight, feet, ore, 0, false).isEmpty());
        var next = oldLip.bestNode().north();
        sight.recordObserved(next.down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(next, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(next.up(), Blocks.AIR.getDefaultState(), false);
        assertEquals(next, approach(pursuit, sight, feet, ore, 0, false).bestNode());
    }

    @Test
    void withoutBlocksCutOnlyTheObservedUpperNotchTowardAHigherSeam() {
        var sight = new Perception(null, false);
        var pursuit = new MiningFace.Pursuit();
        var feet = BlockPos.ORIGIN;
        var step = feet.east().up();
        var ore = feet.east(2).up(9);
        sight.recordObserved(ore, Blocks.IRON_ORE.getDefaultState(), false);
        sight.recordObserved(feet.down(), Blocks.STONE.getDefaultState(), false);
        for (int i = 0; i <= 2; i++) sight.recordObserved(feet.up(i), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(step.down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(step, Blocks.DIRT.getDefaultState(), false);
        sight.recordObserved(step.up(), Blocks.DIRT.getDefaultState(), false);
        pursuit.advance(ore, feet, 0, 1);
        assertTrue(approach(pursuit, sight, feet, ore, 0, false).isEmpty());
        pursuit.retry(2);
        var notch = approach(pursuit, sight, feet, ore, 0, false);
        assertFalse(notch.complete());
        assertEquals(step, notch.bestNode());
        assertEquals(Pathfinder.MoveKind.STEP_UP, notch.steps().getFirst().kind());
        assertEquals(java.util.List.of(step.up(), step), notch.steps().getFirst().toBreak());
        sight.recordObserved(step.north(), Blocks.WATER.getDefaultState(), false);
        assertTrue(approach(pursuit, sight, feet, ore, 0, false).isEmpty());
    }

    @Test
    void lastLookStepsAsideOnceOnARealTreadAndReplansForTheNewlyExposedShelf() {
        var sight = new Perception(null, false);
        var pursuit = new MiningFace.Pursuit();
        var feet = BlockPos.ORIGIN;
        var shoulder = feet.west();
        var ore = feet.south(2).up(2);
        sight.recordObserved(ore, Blocks.IRON_ORE.getDefaultState(), false);
        sight.recordObserved(ore.down(), Blocks.STONE.getDefaultState(), false);
        for (var p : java.util.List.of(feet, shoulder)) {
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(2), Blocks.AIR.getDefaultState(), false);
        }
        sight.recordObserved(feet.down(), Blocks.STONE.getDefaultState(), false);
        pursuit.advance(ore, feet, 0, 1);
        for (int tick : new int[]{2, 15, 28}) assertTrue(pursuit.retry(tick));
        assertTrue(approach(pursuit, sight, feet, ore, 3, false).isEmpty());
        sight.recordObserved(shoulder.down(), Blocks.STONE.getDefaultState(), false);
        var look = approach(pursuit, sight, feet, ore, 3, false);
        assertEquals(shoulder, look.bestNode());
        assertEquals(Pathfinder.MoveKind.WALK, look.steps().getFirst().kind());
        pursuit.advance(ore, shoulder, 0, 55);
        var shelf = shoulder.south().up();
        sight.recordObserved(shelf.down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(shelf, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(shelf.up(), Blocks.AIR.getDefaultState(), false);
        var mine = approach(pursuit, sight, shoulder, ore, 3, false);
        assertEquals(shelf, mine.bestNode());
        assertEquals(Pathfinder.MoveKind.STEP_UP, mine.steps().getFirst().kind());
        assertFalse(pursuit.retry(70));
    }

    @Test
    void aVisibleFaceIsNotPickupReachAndAHighShelfNeedsARealStepOrPillar() {
        var sight = new Perception(null, false);
        var pursuit = new MiningFace.Pursuit();
        var ore = new BlockPos(108, 18, 19);
        var start = ore.south().down(2);
        sight.recordObserved(ore, Blocks.IRON_ORE.getDefaultState(), false);
        sight.recordObserved(ore.down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(start.down(), Blocks.STONE.getDefaultState(), false);
        for (int i = 0; i <= 3; i++) sight.recordObserved(start.up(i), Blocks.AIR.getDefaultState(), false);
        var goal = pursuit.oreStance(ore, sight, p -> true);
        assertFalse(goal.isSatisfied(110, 17, 23));
        assertFalse(goal.isSatisfied(108, 17, 22));
        assertFalse(goal.isSatisfied(108, 16, 20), "The shelf would catch the item overhead");
        assertFalse(goal.isSatisfied(108, 19, 19), "Never stand on the target");
        var path = new Pathfinder();
        assertFalse(path.search(sight, null, start, goal, Pathfinder.Options.access(0)).complete());
        var plan = path.search(sight, null, start, goal, Pathfinder.Options.access(1));
        assertTrue(plan.complete());
        assertEquals(Pathfinder.MoveKind.PILLAR, plan.steps().getFirst().kind());
        assertEquals(start.up(), plan.bestNode());
        assertTrue(plan.steps().getFirst().toBreak().isEmpty());
        sight.recordObserved(ore.down(), Blocks.AIR.getDefaultState(), false);
        assertTrue(goal.isSatisfied(108, 16, 20), "An open ceiling cut can fall into pickup reach");
        assertTrue(MiningFace.pickupReach(ore, sight, 108, 16, 19), "A directly overhead face has no intervening shelf");
        sight.recordObserved(ore.down(), Blocks.WATER.getDefaultState(), false);
        assertFalse(goal.isSatisfied(108, 16, 20));
        sight.recordObserved(ore.down(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(ore.down(2), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(ore.down(3), Blocks.AIR.getDefaultState(), false);
        assertFalse(goal.isSatisfied(108, 16, 20), "Do not drop the ore down a witnessed shaft");
    }

    @Test
    void aGapBeforeTheVeinCanBeBridgedButNotOverKnownLava() {
        var start = BlockPos.ORIGIN;
        var sight = new Perception(null, false);
        var ore = start.east(3).up();
        sight.recordObserved(ore, Blocks.IRON_ORE.getDefaultState(), false);
        for (int x = 0; x <= 2; x++) {
            var feet = start.east(x);
            sight.recordObserved(feet.down(), (x == 1 ? Blocks.WATER : Blocks.STONE).getDefaultState(), false);
            for (int i = 0; i < 3; i++) sight.recordObserved(feet.up(i), Blocks.AIR.getDefaultState(), false);
        }
        var goal = new MiningFace.Pursuit().oreStance(ore, sight, p -> true);
        var path = new Pathfinder();
        var plan = path.search(sight, null, start, goal, Pathfinder.Options.access(1));
        assertTrue(plan.complete());
        assertEquals(Pathfinder.MoveKind.BRIDGE, plan.steps().getFirst().kind());
        assertEquals(start.east(2), plan.bestNode());
        sight.recordObserved(start.east().down(), Blocks.LAVA.getDefaultState(), false);
        assertFalse(path.search(sight, null, start, goal, Pathfinder.Options.access(1)).complete());
    }

    @Test
    void aClimbThatKeepsClosingOnTheIronDoesNotTimeOutAtFourHundredTicks() {
        var pursuit = new MiningFace.Pursuit();
        var ore = new BlockPos(-441, 97, -27);
        assertFalse(pursuit.canSearchElsewhere(ore));
        assertTrue(pursuit.canSearchElsewhere(null));
        for (int tick = 0; tick <= 480; tick++) {
            var feet = new BlockPos(-441, 80 + tick / 30, -54 + tick / 20);
            assertTrue(pursuit.advance(ore, feet, 0, tick));
        }
        // Walking back and forth near the same lip is not continuing progress.
        for (int tick = 481; tick < 780; tick++) pursuit.advance(ore, ore.south(3 + tick % 2), 0, tick);
        assertFalse(pursuit.advance(ore, ore.south(3), 0, 780));
        assertFalse(pursuit.canSearchElsewhere(null));
    }

    @Test
    void aDistantFaceCanBeApproachedByCrossingToAWitnessedBankBeforeTheWholeRouteIsKnown() {
        var pursuit = new MiningFace.Pursuit();
        var bank = new BlockPos(76, 37, 34);
        var ore = new BlockPos(84, 32, 14);
        var sight = new Perception(null, false);
        var path = new Pathfinder();
        for (int i = 0; i <= 4; i++) {
            var feet = bank.north(i);
            sight.recordObserved(feet, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(feet.up(), Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(feet.down(), (i == 1 || i == 2 ? Blocks.WATER : Blocks.STONE).getDefaultState(), false);
        }
        var full = pursuit.oreStance(ore, sight, p -> true);
        assertFalse(path.search(sight, null, bank, full, Pathfinder.Options.access(2)).complete());
        var next = pursuit.nearerBank(bank, ore, p -> true);
        assertFalse(path.search(sight, null, bank, next, Pathfinder.Options.passage(1)).complete());
        var plan = path.search(sight, null, bank, next, Pathfinder.Options.passage(2));
        assertTrue(plan.complete());
        assertEquals(bank.north(4), plan.bestNode());
        assertFalse(full.isSatisfied(76, 37, 30));
    }

    @Test
    void aBlockedBankDoesNotWriteOffTheDepositOrResetForEveryJump() {
        var pursuit = new MiningFace.Pursuit();
        var ore = new BlockPos(84, 32, 14);
        var bank = new BlockPos(76, 37, 34);
        assertTrue(pursuit.advance(ore, bank, 0, 0));
        assertTrue(pursuit.retry(1));
        assertTrue(pursuit.scanning(3));
        assertFalse(pursuit.scanning(30));
        for (int tick = 2; tick < 200; tick++) assertTrue(pursuit.advance(ore, bank, 0, tick));
        assertTrue(pursuit.advance(ore, bank, 1, 200));
        for (int tick = 201; tick < 340; tick++) assertTrue(pursuit.advance(ore, bank, 1, tick));
        for (int tick = 340; tick < 440; tick++) pursuit.advance(ore, null, 1, tick);
        assertFalse(pursuit.advance(ore, bank, 1, 441));
        assertFalse(pursuit.committed(441));
    }

    @Test
    void aCoordinateHintGetsOneLookNotAlternatingExplorationAtTheSixBlockBoundary() {
        var pursuit = new MiningFace.Pursuit();
        var site = new BlockPos(108, -55, -148);
        assertFalse(pursuit.canSearchElsewhere(site));
        assertTrue(pursuit.inspect());
        for (int i = 0; i < 40; i++) pursuit.inspect();
        assertFalse(pursuit.inspect());
        assertFalse(pursuit.canSearchElsewhere(site));
        pursuit.reset();
        assertTrue(pursuit.canSearchElsewhere(null));
    }

    @Test
    void dryDiamondPickCutCanFinishButRepeatedPartialDamageCannotKeepItAlive() {
        var face = new MiningFace();
        var rock = new BlockPos(108, -56, -148);
        for (int tick = 0; tick < 205; tick++) {
            assertTrue(face.request(rock, HARD, rock, HARD, tick, Math.max(0, tick - 18) / 188f));
            face.expire(tick);
        }
        assertTrue(face.working(204));
        assertTrue(face.confirm(rock, 205));
        assertFalse(face.working(206));
        assertNull(face.vein());
        assertTrue(face.request(rock, HARD, rock, HARD, 210, 0));
        assertTrue(face.request(rock, HARD, rock, HARD, 220, 0.3f));
        for (int t = 221; t < 270; t++) face.request(rock, HARD, rock, HARD, t, (t % 10) / 40f);
        assertFalse(face.working(270));
        assertFalse(face.request(rock, HARD, rock, HARD, 270, 0.3f));
    }

    @Test
    void neitherHalfOfAStraddledLedgeIsACutAndAFullWaterContactStillRequiresExit() {
        var floor = new BlockPos(108, -56, -148);
        var feet = new Box(108.6, -55, -147.9, 109.2, -53.2, -147.3);
        assertTrue(MiningFace.supports(feet, floor));
        assertTrue(MiningFace.supports(feet, floor.east()));
        assertFalse(MiningFace.supports(feet, floor.west()));
        assertFalse(MiningFace.readyToCut(true, true, false, 300));
        assertFalse(MiningFace.readyToCut(false, false, false, 300));
        assertFalse(MiningFace.readyToCut(true, false, false, 246));
        assertTrue(MiningFace.readyToCut(true, false, false, 300));
    }

    @Test
    void finalDropCanStillBeInPickupDelayAfterTheNewFaceHasBeenSurveyed() {
        var face = new MiningFace();
        var ore = BlockPos.ORIGIN;
        face.request(ore, DIAMOND, ore, DIAMOND, 100, 0);
        assertFalse(face.awaitingDrop(110));
        assertTrue(face.confirm(ore, 128));
        assertFalse(face.freshOpening(134));
        assertTrue(face.awaitingDrop(134));
        assertFalse(face.awaitingDrop(150));
    }

    @Test
    void floodedObsidianNeedsAnIndependentDryLedgeAndCanBeApproachedFromAnotherSide() {
        var pursuit = new MiningFace.Pursuit();
        var rock = new BlockPos(108, -56, -148);
        pursuit.focus(rock, rock.up());
        var stance = pursuit.stance(rock, true, feet -> !feet.equals(rock.north().up()));
        assertFalse(stance.isSatisfied(108, -55, -148)); // the block being mined
        assertFalse(stance.isSatisfied(108, -55, -149)); // wet tread
        assertFalse(stance.isSatisfied(109, -56, -148)); // level with inflow
        assertTrue(stance.isSatisfied(109, -55, -148));
        assertTrue(pursuit.anotherStance(rock.east().up()));
        assertFalse(stance.isSatisfied(109, -55, -148));
        assertTrue(stance.isSatisfied(107, -55, -148));
        assertTrue(pursuit.anotherStance(rock.west().up()));
        assertFalse(pursuit.anotherStance(rock.south().up()));
    }

    @Test
    void deepslateAliasesUseTheSameDropAndVeinPathAsOrdinaryOre() {
        assertEquals(Perception.OreKind.DIAMOND, TaskRunner.gatherOreKind("deepslate_diamond_ore"));
        assertEquals(Perception.OreKind.IRON, TaskRunner.gatherOreKind("deepslate_iron_ore"));
        assertEquals(Perception.OreKind.COAL, TaskRunner.gatherOreKind("coal_ore"));
        assertNull(TaskRunner.gatherOreKind("copper_ore"));
        assertNull(TaskRunner.gatherOreKind("obsidian"));
    }

    private static Perception wallAt(BlockPos feet) {
        var sight = new Perception(null, false);
        sight.recordObserved(feet.down(), Blocks.STONE.getDefaultState(), false);
        for (int h = 0; h <= 3; h++) {
            sight.recordObserved(feet.up(h), Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(feet.east().up(h), Blocks.DIRT.getDefaultState(), false);
        }
        sight.recordObserved(feet.east().down(), Blocks.DIRT.getDefaultState(), false);
        return sight;
    }

    @Test void aLowerOreRetryCannotUseAPillarToBypassTheUnwitnessedDoorway() {
        var feet = new BlockPos(-9, 90, 11);
        for (boolean landmark : new boolean[]{true, false}) {
            var sight = wallAt(feet);
            var ore = feet.east(8).south(8).down(8);
            if (!landmark) sight.recordObserved(ore, Blocks.COAL_ORE.getDefaultState(), false);
            var pursuit = new MiningFace.Pursuit();
            pursuit.advance(ore, feet, 0, 1);
            pursuit.retry(2);
            pursuit.retry(15);
            var plan = approach(pursuit, sight, feet, ore, 16, landmark);
            assertTrue(plan.isEmpty(), "no known onward landing or lower support: " + plan.steps());

            var beyond = feet.east(2);
            sight.recordObserved(beyond.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(beyond, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(beyond.up(), Blocks.AIR.getDefaultState(), false);
            var doorway = approach(pursuit, sight, feet, ore, 16, landmark);
            assertTrue(doorway.complete());
            assertEquals(1, doorway.steps().size());
            assertEquals(Pathfinder.MoveKind.DIG_WALK, doorway.steps().getFirst().kind());
            assertTrue(doorway.steps().getFirst().toPlace().isEmpty());
            assertEquals(2, doorway.steps().getFirst().toBreak().size());
        }
    }

    @Test void aLowerExposedDepositCanStillUseAnActualSupportedDownwardStair() {
        var feet = new BlockPos(2, 20, -3);
        var sight = wallAt(feet);
        var ore = feet.east(8).north(8).down(8);
        sight.recordObserved(ore, Blocks.IRON_ORE.getDefaultState(), false);
        sight.recordObserved(feet.east().down(2), Blocks.STONE.getDefaultState(), false);
        var pursuit = new MiningFace.Pursuit();
        pursuit.advance(ore, feet, 0, 1);
        pursuit.retry(2);
        pursuit.retry(15);
        var plan = approach(pursuit, sight, feet, ore, 16, false);
        assertTrue(plan.complete(), plan.toString());
        assertEquals(feet.east().down(), plan.bestNode());
        assertEquals(Pathfinder.MoveKind.STAIR_DOWN, plan.steps().getFirst().kind());
        assertTrue(plan.steps().getFirst().toPlace().isEmpty());
    }

    @Test void theFirstRepairOfAnObliqueApproachCanTakeOneSafeStepTowardAConfirmedFace() {
        var feet = new BlockPos(4, 17, -10);
        var ore = feet.east(8).north(8).down(8);
        var sight = wallAt(feet);
        var lower = feet.east().down();
        var pursuit = new MiningFace.Pursuit();
        pursuit.advance(ore, feet, 0, 1);
        pursuit.retry(2);
        sight.recordObserved(lower.down(), Blocks.STONE.getDefaultState(), false);
        assertFalse(pursuit.approach(feet, ore, sight, p -> true, 6, false, false).options().allowHypotheses());
        sight.recordObserved(ore, Blocks.IRON_ORE.getDefaultState(), false);
        assertFalse(pursuit.approach(feet, ore, sight, p -> true, 6, true, false).options().allowHypotheses());
        var first = new MiningFace.Pursuit();
        first.advance(ore, feet, 0, 1);
        first.retry(2);
        var repair = approach(first, sight, feet, ore, 6, false);
        assertTrue(repair.complete(), repair.toString());
        assertEquals(lower, repair.bestNode());
        assertEquals(Pathfinder.MoveKind.STAIR_DOWN, repair.steps().getFirst().kind());
        sight.recordObserved(lower.down(), Blocks.WATER.getDefaultState(), false);
        assertTrue(approach(first, sight, feet, ore, 6, false).isEmpty());
    }
}
