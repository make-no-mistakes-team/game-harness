package io.gameharness.survival;

import static io.gameharness.survival.WaypointTools.Action.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.GuiHands.RecipeId;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import io.gameharness.survival.TaskRunner.TaskReceipt;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class WaypointToolsTest {
    private static final Task TRIP = new Task("trip", TaskKind.NAVIGATE, "foot", 3, BlockPos.ORIGIN.down(20), true, "model");
    private final WaypointTools tools = new WaypointTools();
    private final PlayerInventory pack = new PlayerInventory(null);
    private final PlayerScreenHandler screen = new PlayerScreenHandler(pack, false, null);

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private CraftCapacity.Step pick() {
        return CraftCapacity.plan(pack, screen, RecipeId.STONE_PICKAXE, 1, false);
    }

    @Test void theNextCutOnAPricedRouteCannotPunchRockWithBothSparePicksInThePack() {
        var face = Blocks.NETHERRACK.getDefaultState();
        assertTrue(WaypointTools.rock(face));
        pack.setStack(6, new ItemStack(Items.WOODEN_PICKAXE));
        pack.setStack(11, new ItemStack(Items.STONE_PICKAXE));
        pack.setStack(24, new ItemStack(Items.STONE_PICKAXE));
        assertEquals(6, Motor.miningSlot(pack, 6, face, .4f, true, HeldMining.Purpose.ROUTE));
        pack.removeStack(6);
        assertEquals(-1, Motor.miningSlot(pack, 6, face, .4f, false, HeldMining.Purpose.ROUTE));
        assertTrue(Motor.miningSlot(pack, 6, face, .4f, false, HeldMining.Purpose.UNBURY) >= 0);
        pack.setStack(2, pack.removeStack(11));
        assertEquals(2, Motor.miningSlot(pack, 6, face, .4f, false, HeldMining.Purpose.ROUTE));
        pack.clear();
        assertTrue(Motor.miningSlot(pack, 6, face, .4f, false, HeldMining.Purpose.ROUTE) >= 0,
            "an emergency ascent with no pick keeps the hand escape");
    }

    @Test void anObservedDoorwayCanFinishTheSecondStoneAfterAPickBreaks() {
        var face = Blocks.STONE.getDefaultState();
        pack.setStack(0, new ItemStack(Items.STONE_PICKAXE));
        pack.setStack(9, new ItemStack(Items.STONE_PICKAXE));
        java.util.function.Predicate<net.minecraft.block.BlockState> stage =
            block -> tools.sparePick(pack, block) != null;
        assertEquals(RouteExecutor.CutTool.READY, RouteExecutor.routeTool(face, true, true, true, stage));
        pack.removeStack(0);
        assertEquals(RouteExecutor.CutTool.STAGING, RouteExecutor.routeTool(face, true, false, false, stage));
        pack.setStack(0, pack.removeStack(9));
        assertEquals(RouteExecutor.CutTool.READY, RouteExecutor.routeTool(face, true, true, false, stage));
        pack.clear();
        assertEquals(RouteExecutor.CutTool.REFUSE, RouteExecutor.routeTool(face, true, false, false, stage));
        assertEquals(RouteExecutor.CutTool.REFUSE,
            RouteExecutor.routeTool(Blocks.OBSIDIAN.getDefaultState(), true, false, false,
                block -> fail("no tool swap on an unauthorized obstruction")));
    }

    @Test void aFieldJourneyEquipsTheRightTierAndKeepsTheNextBridgeFunded() {
        var journey = new Task("travel", TaskKind.EXPLORE, "seek:a viewpoint", 128, null, true, "field");
        tools.begin(journey, false);
        for (int i = 0; i < 7; i++) pack.setStack(i, new ItemStack(Items.STONE_AXE));
        pack.setStack(7, new ItemStack(Items.COBBLESTONE, 8));
        pack.setStack(8, new ItemStack(Items.WOODEN_PICKAXE));
        pack.setStack(9, new ItemStack(Items.IRON_PICKAXE));
        pack.setStack(15, new ItemStack(Items.STONE_PICKAXE));
        assertNull(tools.sparePick(pack, Blocks.DIRT.getDefaultState()));
        var face = Blocks.NETHERRACK.getDefaultState();
        var pick = tools.sparePick(pack, face);
        assertEquals(Items.STONE_PICKAXE, pick);
        var swap = GuiHands.InventorySwap.find(screen, pack, stack -> stack.isOf(pick), false,
            slot -> WaypointTools.canFree(slot, 8));
        assertNotNull(swap);
        assertEquals(8, swap.target().getIndex());
        pack.setStack(8, pack.removeStack(15));
        assertNull(tools.sparePick(pack, face));
        assertEquals(8, Motor.miningSlot(pack, 0, face, .4f, false, HeldMining.Purpose.ROUTE));
        var ore = Blocks.DEEPSLATE_DIAMOND_ORE.getDefaultState();
        assertEquals(Items.IRON_PICKAXE, tools.sparePick(pack, ore));
        assertEquals(-1, Motor.miningSlot(pack, 8, ore, 4.5f, false, HeldMining.Purpose.ROUTE));
        tools.begin(journey, false);
        assertEquals(Items.IRON_PICKAXE, tools.sparePick(pack, ore));
        assertNull(tools.sparePick(pack, ore), "bounded retries on a refused swap");
        pack.setStack(8, pack.removeStack(9));
        assertNull(tools.sparePick(pack, ore));
        assertEquals(8, Motor.miningSlot(pack, 0, ore, 4.5f, false, HeldMining.Purpose.ROUTE));
    }

    @Test void theFirstHardCutAfterBreakingTheLastPickPausesForOneAffordableReplacement() {
        for (int i = 1; i <= 4; i++) pack.setStack(i, new ItemStack(Items.COBBLESTONE, 64));
        pack.setStack(5, new ItemStack(Items.COBBLESTONE, 26));
        pack.setStack(10, new ItemStack(Items.CRAFTING_TABLE));
        pack.setStack(11, new ItemStack(Items.STICK));
        pack.setStack(12, new ItemStack(Items.BIRCH_PLANKS, 2));
        pack.setStack(13, new ItemStack(Items.OAK_LOG, 4));
        pack.setStack(14, new ItemStack(Items.BIRCH_LOG, 3));
        pack.setStack(0, new ItemStack(Items.STONE_PICKAXE));
        var face = Blocks.STONE.getDefaultState();
        tools.begin(TRIP, false);
        assertTrue(tools.permits(face, pack));
        pack.removeStack(0);
        tools.begin(TRIP, false);
        assertFalse(tools.permits(face, pack));
        assertEquals(RecipeId.STICK, pick().recipe());
        assertEquals(REPLACE, tools.repair(pack, true, () -> pick().blocker() == null));
        for (int tick = 0; tick < 450; tick++) {
            tools.begin(TRIP, false);
            assertFalse(tools.permits(face, pack));
            assertEquals(BLOCKED, tools.repair(pack, true, () -> true));
        }
        pack.setStack(16, new ItemStack(Items.STONE_PICKAXE));
        tools.begin(TRIP, false);
        assertFalse(tools.permits(face, pack));
        assertEquals(STAGE, tools.repair(pack, true, () -> fail("already funded")));
        pack.setStack(0, pack.removeStack(16));
        tools.begin(TRIP, false);
        assertTrue(tools.permits(face, pack));
        assertNull(tools.missing());
        assertEquals(CONTINUE, tools.repair(pack, true, () -> fail("already equipped")));
    }

    @Test void ordinaryWalkingAndSoftClearanceNeverBuyAPick() {
        tools.begin(TRIP, false);
        for (var block : List.of(Blocks.AIR, Blocks.DIRT, Blocks.GRAVEL, Blocks.OAK_LEAVES,
                Blocks.SAND, Blocks.BIRCH_LOG, Blocks.SNOW_BLOCK)) {
            assertTrue(tools.permits(block.getDefaultState(), pack), block.toString());
        }
        assertEquals(CONTINUE, tools.repair(pack, true, () -> fail("no cut requires a pick")));
        for (var block : List.of(Blocks.STONE, Blocks.SANDSTONE, Blocks.ANDESITE, Blocks.TUFF,
                Blocks.DEEPSLATE, Blocks.COBBLESTONE, Blocks.TERRACOTTA)) {
            assertFalse(tools.permits(block.getDefaultState(), pack), block.toString());
        }
        pack.setStack(1, new ItemStack(Items.WOODEN_PICKAXE));
        assertTrue(tools.permits(Blocks.DEEPSLATE.getDefaultState(), pack));
    }

    @Test void oreNeedsItsActualTierAndABackpackExchangeIsBounded() {
        pack.setStack(0, new ItemStack(Items.STONE_PICKAXE));
        pack.setStack(40, new ItemStack(Items.IRON_PICKAXE));
        var diamond = Blocks.DEEPSLATE_DIAMOND_ORE.getDefaultState();
        tools.begin(TRIP, false);
        assertFalse(tools.permits(diamond, pack));
        assertEquals(BLOCKED, tools.repair(pack, true, () -> fail("another stone pick cannot mine diamond")));
        pack.setStack(18, pack.removeStack(40));
        for (int attempt = 1; attempt <= 4; attempt++) {
            tools.begin(TRIP, false);
            assertFalse(tools.permits(diamond, pack));
            assertEquals(attempt <= 2 ? STAGE : BLOCKED, tools.repair(pack, true, () -> fail("spare in pack")));
        }
        pack.setStack(8, pack.removeStack(18));
        tools.begin(TRIP, false);
        assertTrue(tools.permits(diamond, pack));
    }

    @Test void noHandlesNoWorkspaceOrUnsafeFootingReturnControlWithoutACraftLoop() {
        pack.setStack(10, new ItemStack(Items.COBBLESTONE, 60));
        tools.begin(TRIP, false);
        assertFalse(tools.permits(Blocks.COBBLED_DEEPSLATE.getDefaultState(), pack));
        assertNotNull(pick().blocker());
        assertEquals(BLOCKED, tools.repair(pack, true, () -> pick().blocker() == null));
        pack.setStack(11, new ItemStack(Items.BIRCH_LOG, 4));
        assertNull(pick().blocker());
        assertEquals(BLOCKED, tools.repair(pack, false, () -> fail("unsafe")));
        for (int i = 0; i < 36; i++) if (pack.getStack(i).isEmpty()) pack.setStack(i, new ItemStack(Items.GRAVEL, 64));
        assertEquals(CraftCapacity.FULL, pick().blocker());
        assertEquals(BLOCKED, tools.repair(pack, true, () -> pick().blocker() == null));
    }

    @Test void aCancelledExchangeDoesNotLeakIntoTheNextOrder() {
        pack.setStack(12, new ItemStack(Items.WOODEN_PICKAXE));
        for (int i = 0; i < 3; i++) {
            tools.begin(TRIP, false);
            assertFalse(tools.permits(Blocks.STONE.getDefaultState(), pack));
            assertEquals(i < 2 ? STAGE : BLOCKED, tools.repair(pack, true, () -> false));
        }
        var next = new Task("other", TaskKind.NAVIGATE, "cave", 2, BlockPos.ORIGIN.west(9), true, "model");
        tools.begin(next, false);
        assertNull(tools.missing());
        assertFalse(tools.permits(Blocks.STONE.getDefaultState(), pack));
        assertEquals(STAGE, tools.repair(pack, true, () -> false));
    }

    @Test void aLongSupplyClimbCanEquipACraftedPickWithoutWaitingForTheWoodenOneToBreak() {
        var work = new Task("exit", TaskKind.EXPLORE, "seek:surface:provisions", 80, null, true, "model");
        pack.setStack(6, new ItemStack(Items.WOODEN_PICKAXE));
        pack.setStack(40, new ItemStack(Items.IRON_PICKAXE));
        tools.begin(work, false);
        assertNull(tools.sparePick(pack));
        pack.setStack(14, new ItemStack(Items.IRON_PICKAXE));
        pack.setStack(29, new ItemStack(Items.STONE_PICKAXE));
        assertEquals(Items.STONE_PICKAXE, tools.sparePick(pack));
        pack.removeStack(6);
        tools.begin(work, false);
        assertEquals(Items.STONE_PICKAXE, tools.sparePick(pack));
        assertNull(tools.sparePick(pack), "no repeated menu loop");
        pack.setStack(6, pack.removeStack(29));
        assertNull(tools.sparePick(pack), "keep the useful stone tool");
        pack.removeStack(6);
        assertEquals(Items.IRON_PICKAXE, tools.sparePick(pack));
    }

    @Test void onlyAnUrgentUndergroundAscentPreservesTheOrdinaryRockEscape() {
        var feet = BlockPos.ORIGIN;
        var up = feet.up(20);
        assertFalse(WaypointTools.emergencyAscent(feet, up, false, 5, 6));
        assertFalse(WaypointTools.emergencyAscent(feet, TRIP.pos(), true, 5, 6));
        assertFalse(WaypointTools.emergencyAscent(feet, up, true, 20, 17));
        assertTrue(WaypointTools.emergencyAscent(feet, up, true, 5, 19));
        assertTrue(WaypointTools.emergencyAscent(feet, up, true, 20, 6));
        tools.begin(new Task("escape", TaskKind.NAVIGATE, "bank", 2, up, true, "model"), true);
        assertTrue(tools.permits(Blocks.STONE.getDefaultState(), pack));
        assertFalse(tools.permits(Blocks.IRON_ORE.getDefaultState(), pack));
        assertFalse(tools.permits(Blocks.OBSIDIAN.getDefaultState(), pack));
    }

    @Test void anEmptyBeltProbeNeedsAnObservedImmediateCut() {
        var sight = new Perception(null, false);
        var feet = BlockPos.ORIGIN;
        var face = feet.east();
        for (var p : List.of(feet, face)) {
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
        var paths = new Pathfinder();
        var goal = Pathfinder.Goal.near(face, 0);
        var opts = Pathfinder.Options.mining(0, false, true);
        tools.begin(TRIP, false);
        var walk = paths.search(sight, null, feet, goal, opts);
        assertTrue(walk.complete());
        tools.inspectFirstCut(walk, sight, pack);
        assertNull(tools.missing());
        sight.recordObserved(face, Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(face.up(), Blocks.STONE.getDefaultState(), false);
        assertTrue(paths.search(sight, null, feet, goal, opts).isEmpty());
        var probe = paths.search(sight, null, feet, goal, opts.withBareHandedEscape());
        assertTrue(probe.complete());
        tools.inspectFirstCut(probe, new Perception(null, false), pack);
        assertNull(tools.missing());
        tools.inspectFirstCut(probe, sight, pack);
        assertEquals(Blocks.STONE.getDefaultState(), tools.missing());
        assertFalse(tools.permits(tools.missing(), pack));
    }

    @Test void aWalkableStairDoesNotSpendTheQueuedPick() {
        var sight = new Perception(null, false);
        var progress = new TravelProgress();
        var start = TRIP.pos().up(6).north(6);
        progress.begin(TRIP.pos(), null, 0);
        for (int i = 0; i <= 6; i++) {
            var p = TRIP.pos().north(i).up(i);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            for (int h = 0; h <= 2; h++) sight.recordObserved(p.up(h), Blocks.AIR.getDefaultState(), false);
            progress.observe(p, true, i, i, false);
        }
        progress.begin(start, TRIP.pos(), 10);
        var walk = progress.descentRoute(new Pathfinder(), sight, null, start, TRIP.pos(), 3, 10);
        assertNotNull(walk);
        assertTrue(walk.steps().stream().allMatch(s -> s.toBreak().isEmpty()));
        tools.begin(TRIP, false);
        tools.inspectFirstCut(walk, sight, pack);
        assertEquals(CONTINUE, tools.repair(pack, true, () -> fail("no actual rock cut")));
    }

    @Test void anAffordableIndependentPickIsDoneOnceAndResumesTheExactWaypoint() {
        var pick = new Task("spare", TaskKind.CRAFT, "stone_pickaxe", 1, null, true, "model");
        var queue = new ArrayDeque<Task>();
        var orders = new OrderLedger();
        var receipts = new ArrayList<TaskReceipt>();
        assertTrue(orders.admit(null, false, queue, List.of(TRIP, pick), false, null, 0, 1,
            task -> false, receipts::add).admission().accepted());
        var current = queue.removeFirst();
        pack.setStack(10, new ItemStack(Items.COBBLESTONE, 3));
        pack.setStack(11, new ItemStack(Items.STICK, 2));
        pack.setStack(12, new ItemStack(Items.CRAFTING_TABLE));
        tools.begin(current, false);
        assertFalse(tools.permits(Blocks.STONE.getDefaultState(), pack));
        assertEquals(REPLACE, tools.repair(pack, true, () -> pick().blocker() == null));
        tools.suspendForPick(queue, 3,
            n -> CraftCapacity.plan(pack, screen, RecipeId.STONE_PICKAXE, n, false).blocker() == null);
        assertEquals(List.of(pick, current), List.copyOf(queue));
        orders.finish(current, queue, "partial", "craft", 3, task -> false, receipts::add);
        assertEquals("interrupted", receipts.getLast().outcome());
        assertSame(pick, queue.peekFirst());
        orders.finish(queue.removeFirst(), queue, "completed", "crafted", 50, task -> false, receipts::add);
        assertEquals(pick.id(), receipts.getLast().id());
        assertSame(current, queue.removeFirst());
        assertTrue(queue.isEmpty());
        pack.setStack(3, new ItemStack(Items.STONE_PICKAXE));
        tools.begin(current, false);
        assertTrue(tools.permits(Blocks.STONE.getDefaultState(), pack));
        assertEquals(CONTINUE, tools.repair(pack, true, () -> fail("one pick is enough")));
        assertEquals(1, orders.liveOrders().size());
        assertEquals(current.id(), orders.liveOrders().getFirst().id());
    }

    @Test void dependentUnfundedAndRemotePicksStayInTheirOriginalPlace() {
        var dependent = new Task("later", TaskKind.CRAFT, "stone_pickaxe", 1, null, true, "model", TRIP.id());
        var remote = new Task("remote", TaskKind.CRAFT, "stone_pickaxe", 1, TRIP.pos(), true, "model");
        var batch = new Task("batch", TaskKind.CRAFT, "stone_pickaxe", 2, null, true, "model");
        pack.setStack(10, new ItemStack(Items.COBBLESTONE, 3));
        pack.setStack(11, new ItemStack(Items.STICK, 2));
        pack.setStack(12, new ItemStack(Items.CRAFTING_TABLE));
        for (var order : List.of(dependent, remote, batch)) {
            var cut = new WaypointTools();
            var queue = new ArrayDeque<Task>(List.of(order));
            cut.begin(TRIP, false);
            assertFalse(cut.permits(Blocks.STONE.getDefaultState(), pack));
            assertEquals(REPLACE, cut.repair(pack, true, () -> pick().blocker() == null));
            cut.suspendForPick(queue, 3,
                n -> CraftCapacity.plan(pack, screen, RecipeId.STONE_PICKAXE, n, false).blocker() == null);
            assertEquals("local", queue.getFirst().source());
            assertEquals(1, queue.removeFirst().count());
            assertSame(TRIP, queue.removeFirst());
            assertSame(order, queue.removeFirst());
        }
    }

    @Test void aCraftReceiptCannotSettleTheWaypointOrItsDependentOrder() {
        var onward = new Task("bank", TaskKind.NAVIGATE, "bank", 2, TRIP.pos().west(12), true, "model", TRIP.id());
        var queue = new ArrayDeque<Task>();
        var orders = new OrderLedger();
        var receipts = new ArrayList<TaskReceipt>();
        assertTrue(orders.admit(null, false, queue, List.of(TRIP, onward), false, null, 0, 1,
            task -> false, receipts::add).admission().accepted());
        var current = queue.removeFirst();
        tools.begin(current, false);
        assertFalse(tools.permits(Blocks.STONE.getDefaultState(), pack));
        assertEquals(REPLACE, tools.repair(pack, true, () -> true));
        tools.suspendForPick(queue, 3, n -> true);
        var repair = queue.getFirst();
        assertEquals("local", repair.source());
        assertEquals(1, repair.count());
        orders.finish(current, queue, "partial", "craft", 3, task -> false, receipts::add);
        assertEquals("interrupted", receipts.getLast().outcome());
        orders.finish(queue.removeFirst(), queue, "completed", "crafted", 50, task -> false, receipts::add);
        assertSame(current, queue.removeFirst());
        assertSame(onward, queue.getFirst());
        assertEquals(2, orders.liveOrders().size());
        orders.finish(current, queue, "blocked", "no pickaxe", 51, task -> false, receipts::add);
        assertEquals("blocked", receipts.getLast().outcome());
        assertEquals(onward.id(), receipts.getLast().id());
        assertTrue(queue.isEmpty());
    }
}
