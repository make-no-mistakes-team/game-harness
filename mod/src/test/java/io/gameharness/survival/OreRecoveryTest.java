package io.gameharness.survival;

import static io.gameharness.survival.MiningFace.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class OreRecoveryTest {
    @BeforeAll
    static void bootstrapItems() {
        VanillaTags.load();
    }

    @Test
    void oreOrdersRequireTheActualDropAndOnlySelectBlocksThatCanYieldIt() {
        var pack = new SimpleInventory(41);
        pack.setStack(0, new ItemStack(Items.GOLD_INGOT, 4));
        pack.setStack(1, new ItemStack(Items.GOLD_NUGGET, 9));
        pack.setStack(2, new ItemStack(Items.COPPER_INGOT, 3));
        pack.setStack(3, new ItemStack(Items.IRON_INGOT, 2));
        for (String target : List.of("gold", "gold_ore", "deepslate_gold_ore", "raw_gold",
                "copper", "copper_ore", "iron_ore", "deepslate_iron_ore")) {
            assertEquals(0, pack.count(TaskRunner.gatheredOreDrop(target)));
        }
        assertEquals(9, pack.count(TaskRunner.gatheredOreDrop("nether_gold_ore")));
        assertFalse(TaskRunner.matchesGatherTarget(Blocks.NETHER_GOLD_ORE.getDefaultState(), "gold_ore"));
        assertTrue(TaskRunner.matchesGatherTarget(Blocks.NETHER_GOLD_ORE.getDefaultState(), "nether_gold_ore"));
        assertTrue(TaskRunner.matchesGatherTarget(Blocks.DEEPSLATE_GOLD_ORE.getDefaultState(), "gold_ore"));
        assertTrue(TaskRunner.matchesGatherTarget(Blocks.COPPER_ORE.getDefaultState(), "raw_copper"));
        assertFalse(TaskRunner.matchesGatherTarget(Blocks.CRYING_OBSIDIAN.getDefaultState(), "obsidian"));
        pack.setStack(4, new ItemStack(Items.RAW_GOLD, 2));
        assertEquals(2, pack.count(TaskRunner.gatheredOreDrop("gold_ore")));
        assertNull(TaskRunner.gatherOreKind("gold_ore"));
    }

    @Test
    void aLatePickupDuringASlowCutDoesNotInterruptItOrSettleTheNextCut() {
        var face = new MiningFace();
        var quarry = new OreRecovery();
        var pack = new SimpleInventory(41);
        var p = BlockPos.ORIGIN;
        var here = Vec3d.ofBottomCenter(p);
        quarry.armQuarry(DEEPSLATE, p.east(), pack, 10);
        assertTrue(quarry.confirmQuarry(DEEPSLATE, p.east(), 11));
        for (int tick = 12; tick <= 100; tick++) {
            if (tick == 61) pack.setStack(0, new ItemStack(Items.COBBLED_DEEPSLATE, 1));
            quarry.reconcile(pack, here, tick);
            assertTrue(face.request(p, DEEPSLATE, p, DEEPSLATE, tick, (tick - 12) / 90f));
            quarry.armQuarry(DEEPSLATE, p, pack, tick);
            if (tick > 12) assertTrue(face.working(tick));
        }
        assertTrue(face.confirm(p, 101));
        assertTrue(quarry.confirmQuarry(DEEPSLATE, p, 101));
        quarry.reconcile(pack, here, 101);
        assertEquals(1, quarry.pending(DEEPSLATE));
        assertFalse(quarry.batchStone(1, 2));
        quarry.clear();
        assertNull(quarry.first());
        assertFalse(quarry.confirmQuarry(DEEPSLATE, p, 101));
    }

    @Test
    void fullPackReservesRoomForUnpaidStoneBeforeAuthorizingAnotherCut() {
        var quarry = new OreRecovery();
        var pack = new SimpleInventory(41);
        for (int i = 0; i < 36; i++) pack.setStack(i, new ItemStack(Items.DIRT, 64));
        assertFalse(quarry.roomForQuarryCut(pack, STONE));
        pack.setStack(0, new ItemStack(Items.COBBLESTONE, 63));
        assertTrue(quarry.roomForQuarryCut(pack, STONE));
        assertFalse(quarry.roomForQuarryCut(pack, DEEPSLATE));
        quarry.beginCut(STONE, pack);
        quarry.confirm(STONE, BlockPos.ORIGIN, 10);
        assertFalse(quarry.roomForQuarryCut(pack, STONE));
        pack.setStack(0, ItemStack.EMPTY);
        assertTrue(quarry.roomForQuarryCut(pack, STONE));
        assertFalse(quarry.roomForQuarryCut(pack, DEEPSLATE), "one empty slot cannot hold both");
        pack.setStack(1, new ItemStack(Items.COBBLED_DEEPSLATE, 63));
        assertTrue(quarry.roomForQuarryCut(pack, DEEPSLATE));
        pack.setStack(0, new ItemStack(Items.COBBLESTONE, 64));
        quarry.reconcile(pack, Vec3d.ZERO, 30);
        assertNull(quarry.first());
        assertFalse(quarry.roomForQuarryCut(pack, STONE));
    }

    @Test
    void bothQuarryShortfallsStopAtOneBatchAndLateMergedPickupReopensTheFace() {
        for (int target : new int[]{17, 15}) {
            var quarry = new OreRecovery();
            var face = new MiningFace();
            var pack = new SimpleInventory(41);
            int before = target == 17 ? 1 : 0;
            if (before > 0) pack.setStack(0, new ItemStack(Items.COBBLESTONE, before));
            var feet = BlockPos.ORIGIN;
            var here = Vec3d.ofBottomCenter(feet);
            for (int i = 0; i < 3; i++) {
                var p = feet.east().north(i);
                int tick = 30 * i;
                face.request(p, STONE, p, STONE, tick, 0);
                quarry.armQuarry(STONE, p, pack, tick + 20);
                face.endTask();
                assertTrue(quarry.confirmQuarry(STONE, p, tick + 21));
                assertFalse(quarry.confirmQuarry(STONE, p, tick + 21));
                assertEquals(i < 2, quarry.batchStone(before, target));
            }
            for (int tick = 82; tick <= (target == 17 ? 1800 : 1100); tick++) {
                face.endTask();
                quarry.reconcile(pack, here, tick);
                if (quarry.pursue(feet, 0, tick)) quarry.routeFailed();
                assertFalse(quarry.batchStone(before, target));
            }
            assertTrue(quarry.blockedQuarry());
            assertNotNull(quarry.first());
            pack.setStack(0, new ItemStack(Items.COBBLESTONE, before + 3));
            quarry.reconcile(pack, here, 1810);
            assertFalse(quarry.blockedQuarry());
            assertNull(quarry.first());
            quarry.confirm(STONE, feet.east(), 1850);
            assertTrue(quarry.batchStone(before + 3, target));
        }
    }

    @Test
    void passageAndWrongMaterialDoNotBecomeQuarryClaimsOrPayThem() {
        var quarry = new OreRecovery();
        var pack = new SimpleInventory(41);
        var p = BlockPos.ORIGIN;
        var here = Vec3d.ofBottomCenter(p);
        assertFalse(quarry.confirmQuarry(STONE, p, 40));
        quarry.armQuarry(DEEPSLATE, p, pack, 80);
        assertFalse(quarry.confirmQuarry(STONE, p, 81));
        assertFalse(quarry.confirmQuarry(DEEPSLATE, p.up(), 81));
        assertFalse(quarry.confirmQuarry(DEEPSLATE, p, 83));
        assertNull(quarry.first());
        quarry.armQuarry(DEEPSLATE, p, pack, 100);
        assertTrue(quarry.confirmQuarry(DEEPSLATE, p, 101));
        assertTrue(quarry.pursue(p, 0, 101));
        pack.setStack(0, new ItemStack(Items.COBBLESTONE, 2));
        pack.setStack(1, new ItemStack(Items.BLACKSTONE, 1));
        assertFalse(quarry.observe(Items.COBBLESTONE, 4, here, 106));
        quarry.reconcile(pack, here, 112);
        assertFalse(quarry.batchStone(3, 10), "a pickup attempt cannot restart a batch");
        assertEquals(1, quarry.pending(DEEPSLATE));
        pack.setStack(2, new ItemStack(Items.COBBLED_DEEPSLATE, 1));
        quarry.reconcile(pack, here, 139);
        assertNull(quarry.first());
    }

    @Test
    void gainOnTheBreakTickPaysThePreviousLocalDropBeforeANearerNewOne() {
        var drops = new OreRecovery();
        var pack = new SimpleInventory(41);
        var feet = BlockPos.ORIGIN;
        drops.beginCut(IRON, pack);
        drops.confirm(IRON, feet.east(2), 80);
        drops.beginCut(IRON, pack);
        drops.confirm(IRON, feet.east(), 112);
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 1));
        drops.reconcile(pack, Vec3d.ofBottomCenter(feet), 112);
        assertEquals(feet.east(), drops.first().pos());
        assertNull(drops.outcome(IRON, 0, 1, 2, 119));
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 2));
        drops.reconcile(pack, Vec3d.ofBottomCenter(feet), 124);
        assertNull(drops.first());
    }

    @Test
    void delayedOrePickupCanArriveAfterARejectedApproachAndAnInterruption() {
        var drops = new OreRecovery();
        var pack = new SimpleInventory(41);
        var p = BlockPos.ORIGIN;
        drops.beginCut(IRON, pack);
        drops.confirm(IRON, p, 20);
        for (int tick = 21; tick < 45; tick++) {
            assertTrue(drops.pursue(p, 0, tick));
            drops.routeFailed();
        }
        assertNull(drops.outcome(IRON, 0, 0, 1, 53));
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 1));
        drops.reconcile(pack, Vec3d.ofBottomCenter(p), 55);
        assertEquals("completed", drops.outcome(IRON, 0, pack.count(Items.RAW_IRON), 1, 55));
        assertNull(drops.first());
    }

    @Test
    void onePickupAndTwoInaccessibleDropsPermitADifferentWallButNotAnotherUnpaidBatch() {
        var quarry = new OreRecovery();
        var pack = new SimpleInventory(41);
        var feet = BlockPos.ORIGIN;
        var here = Vec3d.ofBottomCenter(feet);
        var pocket = feet.east(2);
        quarry.beginCut(STONE, pack);
        quarry.confirm(STONE, feet.east().down(), 10);
        quarry.confirm(STONE, pocket, 30);
        quarry.confirm(STONE, pocket.north(), 50);
        pack.setStack(0, new ItemStack(Items.COBBLESTONE));
        quarry.reconcile(pack, here, 55);
        assertEquals(2, quarry.pending(STONE));
        for (int tick = 56; tick <= 180 && quarry.first() != null; tick++) {
            if (quarry.pursue(feet, 0, tick)) quarry.routeFailed();
        }
        assertNull(quarry.first());
        assertFalse(quarry.blockedQuarry());
        assertTrue(quarry.missedNearby(pocket.up(), 190));
        var newWall = feet.west();
        assertFalse(quarry.missedNearby(newWall, 190));
        quarry.beginCut(STONE, pack);
        quarry.confirm(STONE, newWall, 210);
        for (int tick = 211; tick < 320; tick++) if (quarry.pursue(feet, 0, tick)) quarry.routeFailed();
        assertTrue(quarry.blockedQuarry(), "the previous payment cannot fund repeated attempts");
        assertEquals(1, pack.count(Items.COBBLESTONE));
        quarry.clear();
        assertFalse(quarry.missedNearby(pocket.up(), 330));
    }

    @Test
    void narrowTrenchCanAdvanceOntoTheClearedTreadBeforeTheLowerFloorIsVisible() {
        var drops = new OreRecovery();
        var feet = BlockPos.ORIGIN;
        var tread = feet.south();
        var cut = tread.south().east().down();
        var aim = Vec3d.ofBottomCenter(cut);
        var sight = new Perception(null, false);
        var path = new Pathfinder();
        for (var p : List.of(feet, tread)) {
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
        drops.confirm(STONE, cut, 24);
        assertTrue(drops.observe(Items.COBBLESTONE, 8, aim, 30));
        assertTrue(drops.pursue(feet, 0, 30));
        var contact = drops.contact(aim, p -> true);
        assertTrue(path.search(sight, null, feet, contact, OreRecovery.QUARRY_WALK).isEmpty());
        var view = drops.quarryView(feet, aim, p -> true);
        var plan = path.search(sight, null, feet, view, OreRecovery.QUARRY_WALK);
        assertTrue(plan.complete());
        assertEquals(tread, plan.bestNode());
        assertEquals(1, plan.steps().size());
        assertTrue(plan.steps().getFirst().toBreak().isEmpty());
        assertTrue(drops.pursue(tread, 0, 35));
        assertFalse(drops.quarryView(tread, aim, p -> true).isSatisfied(0, 0, 0));
        assertEquals(cut, drops.first().pos());
        var pack = new SimpleInventory(41);
        drops.reconcile(pack, Vec3d.ofBottomCenter(tread), 37);
        assertEquals(1, drops.pending(STONE));
        var next = tread.east().down();
        sight.recordObserved(next.down(), Blocks.STONE.getDefaultState(), false);
        for (int i = 0; i <= 2; i++) sight.recordObserved(next.up(i), Blocks.AIR.getDefaultState(), false);
        var walk = path.search(sight, null, tread, contact, OreRecovery.QUARRY_WALK);
        assertTrue(walk.complete());
        assertEquals(next, walk.bestNode());
        pack.setStack(0, new ItemStack(Items.COBBLESTONE));
        drops.reconcile(pack, Vec3d.ofBottomCenter(next), 46);
        assertNull(drops.first());
    }

    @Test
    void trenchInspectionCannotDigBuildOrCommitToAnUnsafeOrUnseenStep() {
        var feet = BlockPos.ORIGIN;
        var next = feet.west();
        var cut = feet.west(2).north().down();
        var drops = new OreRecovery();
        drops.confirm(STONE, cut, 0);
        drops.pursue(feet, 0, 5);
        var sight = new Perception(null, false);
        sight.recordObserved(feet.down(), Blocks.DIRT.getDefaultState(), false);
        for (var p : List.of(feet, next)) {
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
        var path = new Pathfinder();
        var aim = Vec3d.ofBottomCenter(cut);
        var goal = drops.quarryView(feet, aim, p -> true);
        assertTrue(path.search(sight, null, feet, goal, OreRecovery.QUARRY_WALK).isEmpty());
        for (var hazard : List.of(Blocks.MAGMA_BLOCK, Blocks.LAVA, Blocks.WATER)) {
            sight.recordObserved(next.down(), hazard.getDefaultState(), false);
            assertTrue(path.search(sight, null, feet, goal, OreRecovery.QUARRY_WALK).isEmpty());
        }
        sight.recordObserved(next.down(), Blocks.STONE.getDefaultState(), false);
        assertTrue(path.search(sight, null, feet, drops.quarryView(feet, aim, p -> false), OreRecovery.QUARRY_WALK).isEmpty());
        sight.recordObserved(next.up(), Blocks.DIRT.getDefaultState(), false);
        assertTrue(path.search(sight, null, feet, goal, OreRecovery.QUARRY_WALK).isEmpty());
    }

    @Test
    void aSingleInaccessibleCutCanUseOneDifferentWallWithoutForgivingFurtherMisses() {
        var feet = BlockPos.ORIGIN;
        var hole = feet.east().down();
        var wall = feet.west().up();
        var drops = new OreRecovery();
        var pack = new SimpleInventory(41);
        drops.confirm(STONE, hole, 0);
        for (int i = 1; i < 80; i++) drops.pursue(feet, 0, i);
        assertTrue(drops.blockedQuarry());
        assertNull(drops.sideCut(feet, hole.up()::equals));
        assertNull(drops.sideCut(feet, p -> false));
        assertEquals(wall, drops.sideCut(feet, wall::equals));
        assertEquals(wall, drops.sideCut(feet, p -> true));
        drops.armQuarry(STONE, wall, pack, 100);
        assertFalse(drops.confirmQuarry(STONE, wall.down(), 101));
        assertEquals(hole, drops.first().pos());
        assertTrue(drops.confirmQuarry(STONE, wall, 101));
        assertEquals(wall, drops.first().pos());
        assertFalse(drops.batchStone(0, 14));
        for (int i = 102; i < 180; i++) drops.pursue(feet, 0, i);
        assertTrue(drops.blockedQuarry());
        assertNull(drops.sideCut(feet, p -> true));
        pack.setStack(0, new ItemStack(Items.COBBLESTONE));
        drops.reconcile(pack, Vec3d.ofBottomCenter(feet), 185);
        assertNull(drops.first());
        assertFalse(drops.blockedQuarry());
    }

    @Test void approachTheWallBeforeLeavingStoneInAOneBlockRecess() {
        var sight = new Perception(null, false);
        var from = BlockPos.ORIGIN;
        var wall = from.east(3);
        for (int i = 0; i < 3; i++) {
            var p = from.east(i);
            sight.recordObserved(p.down(), Blocks.GRASS_BLOCK.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
        sight.recordObserved(wall, Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(wall.up(), Blocks.STONE.getDefaultState(), false);
        assertTrue(Pathfinder.Goal.interactReach(wall, 3.4).isSatisfied(0, 0, 0));
        var contact = MiningFace.quarryApproach(wall, sight);
        assertFalse(contact.isSatisfied(0, 0, 0));
        var path = new Pathfinder().search(sight, null, from, contact, OreRecovery.QUARRY_WALK);
        assertTrue(path.complete());
        assertEquals(from.east(2), path.bestNode());
        assertTrue(path.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        assertFalse(contact.allowsStep(new Pathfinder.Step(from.east(2), wall, Pathfinder.MoveKind.DIG_WALK,
            List.of(wall), List.of(), 20)));
        var pack = new SimpleInventory(41);
        var quarry = new OreRecovery();
        quarry.armQuarry(STONE, wall, pack, 80);
        assertTrue(quarry.confirmQuarry(STONE, wall, 81));
        pack.setStack(0, new ItemStack(Items.COBBLESTONE));
        quarry.reconcile(pack, Vec3d.ofBottomCenter(path.bestNode()), 94);
        assertNull(quarry.first());
    }

    @Test void aReachableWallAboveAStreamIsNotADryPickup() {
        var sight = new Perception(null, false);
        var wall = BlockPos.ORIGIN.south();
        sight.recordObserved(wall, Blocks.STONE.getDefaultState(), false);
        var contact = MiningFace.quarryApproach(wall, sight);
        for (var gap : List.of(Blocks.AIR, Blocks.WATER, Blocks.LAVA)) {
            sight.recordObserved(wall.down(), gap.getDefaultState(), false);
            assertFalse(contact.isSatisfied(0, 0, 0));
        }
        sight.recordObserved(wall.down(), Blocks.STONE.getDefaultState(), false);
        assertTrue(contact.isSatisfied(0, 0, 0));
        assertTrue(MiningFace.pickupReach(wall, sight, 0, 0, 0, sight::getObserved));
        for (var gap : List.of(Blocks.AIR, Blocks.WATER, Blocks.LAVA)) {
            assertFalse(MiningFace.pickupReach(wall, sight, 0, 0, 0, p -> {
                assertEquals(wall.down(), p);
                return gap.getDefaultState();
            }));
        }
        var unseen = new Perception(null, false);
        assertTrue(MiningFace.pickupReach(wall, unseen, 0, 0, 0, p -> fail("unseen floor")));
    }

    @Test
    void firstExposedStoneCanBeTheLastStairTreadInsteadOfAnUncollectableCut() {
        var sight = new Perception(null, false);
        var feet = BlockPos.ORIGIN;
        var stone = feet.south().down(2);
        sight.recordObserved(feet.down(), Blocks.DIRT.getDefaultState(), false);
        sight.recordObserved(feet, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(feet.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(stone, Blocks.STONE.getDefaultState(), false);
        for (int dy = 1; dy <= 3; dy++) sight.recordObserved(stone.up(dy), Blocks.AIR.getDefaultState(), false);
        assertTrue(Pathfinder.Goal.interactReach(stone, 3.4).isSatisfied(0, 0, 0));
        assertFalse(MiningFace.quarryHeight(stone, feet.getY()));
        var step = new Pathfinder().search(sight, null, feet, MiningFace.quarryApproach(stone, sight), OreRecovery.QUARRY_WALK);
        assertTrue(step.complete());
        assertEquals(stone.up(), step.bestNode());
        assertEquals(1, step.steps().size());
        assertTrue(step.steps().getFirst().toBreak().isEmpty());
        var wall = step.bestNode().east();
        assertTrue(MiningFace.quarryHeight(wall, step.bestNode().getY()));
        assertTrue(MiningFace.quarryHeight(wall.up(), step.bestNode().getY()));
    }

    @Test
    void brokenTreadCanBeRecoveredOnlyOverAnObservedSafeLanding() {
        var sight = new Perception(null, false);
        var feet = BlockPos.ORIGIN;
        var stone = feet.west().down(2);
        sight.recordObserved(feet.down(), Blocks.DIRT.getDefaultState(), false);
        sight.recordObserved(feet, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(feet.up(), Blocks.AIR.getDefaultState(), false);
        for (int dy = 0; dy <= 3; dy++) sight.recordObserved(stone.up(dy), Blocks.AIR.getDefaultState(), false);
        var drops = new OreRecovery();
        drops.confirm(STONE, stone, 31);
        var goal = drops.contact(Vec3d.ofBottomCenter(stone), p -> true);
        var planner = new Pathfinder();
        assertFalse(planner.search(sight, null, feet, goal, OreRecovery.QUARRY_WALK).complete());
        for (var hazard : List.of(Blocks.LAVA, Blocks.WATER, Blocks.MAGMA_BLOCK)) {
            sight.recordObserved(stone.down(), hazard.getDefaultState(), false);
            assertFalse(planner.search(sight, null, feet, goal, OreRecovery.QUARRY_WALK).complete());
        }
        sight.recordObserved(stone.down(), Blocks.DEEPSLATE.getDefaultState(), false);
        var walk = planner.search(sight, null, feet, goal, OreRecovery.QUARRY_WALK);
        assertTrue(walk.complete());
        assertEquals(stone, walk.bestNode());
        assertEquals(Pathfinder.MoveKind.DROP, walk.steps().getFirst().kind());
        var pack = new SimpleInventory(41);
        drops.reconcile(pack, Vec3d.ofBottomCenter(walk.bestNode()), 42);
        assertEquals(1, drops.pending(STONE));
        pack.setStack(0, new ItemStack(Items.COBBLESTONE));
        drops.reconcile(pack, Vec3d.ofBottomCenter(walk.bestNode()), 43);
        assertNull(drops.first());
        sight.recordObserved(stone.up(3), Blocks.STONE.getDefaultState(), false);
        assertFalse(planner.search(sight, null, feet, goal, OreRecovery.QUARRY_WALK).complete());
    }

    @Test
    void quarryCanStepIntoAWitnessedOpeningButCannotTunnelOrBuildToPayItself() {
        var drops = new OreRecovery();
        var sight = new Perception(null, false);
        var feet = BlockPos.ORIGIN;
        var aim = Vec3d.ofBottomCenter(feet.east(3));
        var goal = drops.contact(aim, p -> true);
        for (int i = 0; i <= 2; i++) {
            var p = feet.east(i);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
        var path = new Pathfinder().search(sight, null, feet, goal, OreRecovery.QUARRY_WALK);
        assertTrue(path.complete());
        assertEquals(feet.east(2), path.bestNode());
        sight.recordObserved(feet.east().up(), Blocks.STONE.getDefaultState(), false);
        assertFalse(new Pathfinder().search(sight, null, feet, goal, OreRecovery.QUARRY_WALK).complete());
        sight.recordObserved(feet.east().up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(feet.east().down(), Blocks.LAVA.getDefaultState(), false);
        assertFalse(new Pathfinder().search(sight, null, feet, goal, OreRecovery.QUARRY_WALK).complete());
    }

    @Test
    void previousPickupDuringLastSwingCannotPayForBothCuts() {
        var face = new MiningFace();
        var drops = new OreRecovery();
        var pack = new SimpleInventory(41);
        var feet = BlockPos.ORIGIN;
        var first = feet.north().up(2);
        var last = first.east();
        var here = Vec3d.ofBottomCenter(feet);
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 6));
        drops.beginCut(IRON, pack);
        drops.confirm(IRON, first, 9090);
        face.request(last, IRON, last, IRON, 9091, 0);
        drops.beginCut(IRON, pack);
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 7));
        drops.reconcile(pack, here, 9101);
        assertNull(drops.first());

        assertTrue(face.confirm(last, 9122));
        drops.confirm(face.vein(), last, 9122);
        drops.reconcile(pack, here, 9126);
        assertFalse(face.freshOpening(9126));
        assertEquals(last, drops.first().pos());
        assertNull(drops.outcome(IRON, 0, 7, 8, 9126));
        assertTrue(drops.committed(9126));
        assertTrue(drops.observe(Items.RAW_IRON, 9, here, 9133));
        assertTrue(drops.pursue(feet, 0, 9133));
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 8));
        drops.reconcile(pack, here, 9134);
        assertEquals("completed", drops.outcome(IRON, 0, pack.count(Items.RAW_IRON), 8, 9134));
        assertNull(drops.first());
    }

    @Test
    void missingRouteDuringPickupDelayDoesNotFreezeAPrematurePartialReceipt() {
        var drops = new OreRecovery();
        var pack = new SimpleInventory(41);
        var feet = BlockPos.ORIGIN;
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 4));
        drops.beginCut(IRON, pack);
        drops.confirm(IRON, feet.east(), 53182);
        for (int tick = 53186; tick <= 53192; tick++) {
            assertTrue(drops.pursue(feet, 0, tick));
            drops.routeFailed();
            assertNull(drops.outcome(IRON, 0, 4, 7, tick));
        }
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 5));
        drops.reconcile(pack, Vec3d.ofBottomCenter(feet), 53193);
        assertEquals("partial", drops.outcome(IRON, 0, pack.count(Items.RAW_IRON), 7, 53193));
        assertNull(drops.first());
    }

    @Test
    void finalPickupEndsTheWaitEvenWhenTheSiteFallsShortOfQuota() {
        var drops = new OreRecovery();
        var pack = new SimpleInventory(41);
        var feet = BlockPos.ORIGIN;
        drops.confirm(COAL, feet.west(5), 19000);
        pack.setStack(0, new ItemStack(Items.RAW_IRON));
        drops.beginCut(IRON, pack);
        drops.confirm(IRON, feet.east().up(), 19537);
        assertTrue(drops.committed(19541), "An older claim cannot mask the new cut");
        assertNull(drops.outcome(IRON, 1, 1, 10, 19541));
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 2));
        drops.reconcile(pack, Vec3d.ofBottomCenter(feet), 19547);
        assertEquals("partial", drops.outcome(IRON, 1, pack.count(Items.RAW_IRON), 10, 19547));
        assertEquals(COAL, drops.first().kind());
    }

    @Test
    void ceilingBurstLooksDownAndWalksForTheRestEvenAfterTheFirstPickupMeetsQuota() {
        var drops = new OreRecovery();
        var pack = new SimpleInventory(41);
        var feet = BlockPos.ORIGIN;
        var overhead = feet.east(2).up(3);
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 2));
        pack.setStack(1, new ItemStack(Items.IRON_INGOT, 8));
        drops.beginCut(IRON, pack);
        drops.confirm(IRON, overhead, 30);
        drops.confirm(IRON, overhead.north(), 60);
        drops.confirm(IRON, overhead.north().up(), 90);
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 3));
        drops.reconcile(pack, Vec3d.ofBottomCenter(feet), 91);
        assertEquals(overhead.north(), drops.first().pos());
        assertTrue(drops.pursue(feet, 0, 91));
        BlockPos landing = feet.east(2).north();
        Vec3d aim = drops.aim(feet.getY(), 92, landing.down()::equals);
        assertEquals(Vec3d.ofBottomCenter(landing), aim);
        assertTrue(drops.contact(aim, p -> true).isSatisfied(2, 0, -1));
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 5));
        drops.reconcile(pack, aim, 107);
        assertNull(drops.first());
    }

    @Test
    void replacementPickAndNewDepositCannotEraseEarlierCutsOrInflateTheReceipt() {
        var drops = new OreRecovery();
        var face = new MiningFace();
        var pack = new SimpleInventory(41);
        pack.setStack(0, new ItemStack(Items.IRON_INGOT, 2));
        var first = new BlockPos(-2, 8, 3);
        for (int i = 0; i < 3; i++) {
            var pos = first.south(i);
            int tick = i * 32;
            face.request(pos, IRON, pos, IRON, tick, 0);
            assertTrue(face.confirm(pos, tick + 30));
            drops.confirm(face.vein(), pos, tick + 30);
        }
        face.replacingPick(95);
        face.endTask();
        face.expire(225);
        assertTrue(face.connected(first.south(3)));
        assertFalse(face.connected(first.east(5)));
        assertTrue(drops.pursue(first, 0, 225));
        var second = first.east(5);
        for (int i = 0; i < 7; i++) drops.confirm(IRON, second.south(i % 3).up(i / 3), 240 + i * 30);
        pack.setStack(2, new ItemStack(Items.RAW_IRON, 7));
        drops.reconcile(pack, Vec3d.ofBottomCenter(second.south()), 445);
        assertEquals(first, drops.first().pos());
        int raw = pack.count(OreRecovery.drop(IRON));
        assertEquals("partial", drops.outcome(IRON, 0, raw, 9, 445));
        assertEquals("failed", drops.outcome(IRON, 7, raw, 9, 445));
        pack.setStack(2, new ItemStack(Items.RAW_IRON, 10));
        drops.reconcile(pack, Vec3d.ofBottomCenter(first.south()), 465);
        assertNull(drops.first());
        assertEquals("completed", drops.outcome(IRON, 0, pack.count(OreRecovery.drop(IRON)), 9, 465));
    }

    @Test
    void onlyMatchingLocalSightingsOverrideTheLandingAndOcclusionDoesNotRetargetImmediately() {
        var drops = new OreRecovery();
        var cut = BlockPos.ORIGIN.up(2);
        drops.confirm(IRON, cut, 30);
        var seen = new Vec3d(1.3, 0, -.2);
        assertFalse(drops.observe(Items.DIAMOND, 1, seen, 31));
        assertFalse(drops.observe(Items.IRON_INGOT, 2, seen, 31));
        assertFalse(drops.observe(Items.RAW_IRON, 3, seen.add(5, 0, 0), 32));
        assertTrue(drops.observe(Items.RAW_IRON, 4, seen, 33));
        assertFalse(drops.observe(Items.RAW_IRON, 5, seen.add(1, 0, 0), 35));
        assertEquals(seen, drops.aim(0, 39, p -> false));
        assertEquals(seen, drops.aim(0, 135, p -> false));
        assertEquals(Vec3d.ofBottomCenter(BlockPos.ORIGIN), drops.aim(0, 300, p -> false));
    }

    @Test
    void aBlockedPocketAllowsAReachableNeighbourButNoBlindStepOrEndlessChase() {
        var feet = BlockPos.ORIGIN;
        var cut = feet.east(3);
        Vec3d aim = Vec3d.ofBottomCenter(cut);
        var drops = new OreRecovery();
        drops.confirm(IRON, cut, 0);
        var goal = drops.contact(aim, p -> true);
        assertFalse(goal.isSatisfied(1, 0, 0));
        assertFalse(goal.isSatisfied(2, 1, 0));
        assertTrue(goal.isSatisfied(2, 0, 0));
        for (int tick = 0; tick < 25; tick++) drops.inspect(feet.east(2));
        assertFalse(goal.isSatisfied(2, 0, 0));
        assertTrue(goal.isSatisfied(4, 0, 0));
        assertFalse(drops.contact(aim, p -> false).isSatisfied(4, 0, 0));
        for (int tick = 1; tick < 300; tick++) drops.pursue(feet.east(tick % 2), 0, tick);
        assertNull(drops.first(), "Pacing between two launch cells must not buy another retry");
    }

    @Test
    void eightOverheadCutsSurviveOcclusionToolReplacementAndProgressBeyondTheOldSharedBudget() {
        var drops = new OreRecovery();
        var pack = new SimpleInventory(41);
        var ore = new BlockPos(108, 18, 19);
        for (int i = 0; i < 8; i++) drops.confirm(IRON, ore.add(-(i & 1), i >> 2, -(i >> 1 & 1)), i * 31);
        var landing = Vec3d.ofBottomCenter(ore);
        assertTrue(drops.observe(Items.RAW_IRON, 9, landing, 245));
        for (int tick = 245; tick < 425; tick++) {
            assertTrue(drops.pursue(ore.south(5 - (tick - 245) / 60).down(), 0, tick));
        }
        drops.reconcile(pack, landing.add(0, -1, 3), 800);
        assertEquals(ore, drops.first().pos());
        for (int tick = 800; tick < 930; tick++) {
            assertTrue(drops.pursue(ore.south(2), (tick - 800) / 60, tick));
        }
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 8));
        drops.reconcile(pack, landing, 930);
        assertNull(drops.first());
    }

    @Test
    void abandoningOneInaccessibleCutDoesNotEraseAnotherLandingOrItsLastSighting() {
        var drops = new OreRecovery();
        var ore = BlockPos.ORIGIN;
        var other = ore.east(5).up(2);
        drops.confirm(IRON, ore, 0);
        drops.confirm(IRON, other, 30);
        var seen = Vec3d.ofBottomCenter(other.north());
        assertTrue(drops.observe(Items.RAW_IRON, 10, seen, 31));
        drops.abandonFirst();
        assertEquals(seen, drops.aim(0, 55, p -> false));
        drops.reconcile(new SimpleInventory(41), seen, 6100);
        assertNull(drops.first());
    }

    @Test
    void pickupCanOpenHeadroomThenReachAnElevatedPocketWithoutExcavatingItsSupport() {
        var drops = new OreRecovery();
        var feet = BlockPos.ORIGIN;
        var ore = feet.east(3).up(2);
        drops.confirm(IRON, ore, 0);
        var goal = drops.contact(Vec3d.ofBottomCenter(ore), p -> true);
        var sight = new Perception(null, false);
        for (int x = 0; x < 3; x++) {
            var cell = feet.east(x);
            sight.recordObserved(cell.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(cell, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(cell.up(), Blocks.AIR.getDefaultState(), false);
        }
        var lintel = feet.east().up();
        sight.recordObserved(lintel, Blocks.DIRT.getDefaultState(), false);
        var plan = new Pathfinder().search(sight, null, feet, goal, Pathfinder.Options.access(0));
        assertTrue(plan.complete());
        assertEquals(List.of(lintel), plan.steps().getFirst().toBreak());
        assertEquals(feet.east(2), plan.bestNode());
        sight.recordObserved(lintel.up(), Blocks.GRAVEL.getDefaultState(), false);
        assertFalse(new Pathfinder().search(sight, null, feet, goal, Pathfinder.Options.access(0)).complete());
    }
}
