package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static io.gameharness.survival.WaypointTools.Action.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import java.util.ArrayDeque;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.entity.EntityPose;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class CriticalAscentTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final FoodRecovery food = new FoodRecovery();
    private final Task dig = new Task("dig", DIG_DOWN, "stair", 1, null, true, "model");
    private final Task search = new Task("food", GATHER_FOOD, "food", 2, null, true, "local");
    private final Task waypoint = new Task("go", NAVIGATE, "bank", 1, BlockPos.ORIGIN, true, "model");
    private final WaypointTools tools = new WaypointTools();
    private final PlayerInventory pack = new PlayerInventory(null);

    @Test void aStalledTreadAfterARealClimbKeepsRecoveryAheadOfTheOldDig() {
        var queue = new ArrayDeque<>(List.of(dig, waypoint));
        assertTrue(food.mayInterrupt(dig, waypoint, false));
        food.startSearch(search, dig, 0, false);
        food.observe(search, 0, 0, 16);
        assertTrue(food.criticalClimb(search, queue.peekFirst(), 1, 16, true));
        var watch = new ProgressMonitor.TravelWatch();
        for (int tick = 0; tick <= 3200; tick++) {
            int y = -25 + tick / 80;
            assertTrue(food.ascent.observe(search, tick, tick, y, true));
            watch.observe(true, y + .5, y, .5);
        }
        var result = ProgressMonitor.TravelWatch.Response.NONE;
        for (int tick = 3201; tick < 3320; tick++) result = watch.observe(true, 15.5, 15, .5);
        assertEquals(ProgressMonitor.TravelWatch.Response.ABANDON, result);
        assertTrue(food.ascent.reroute(search, 3319));
        assertTrue(food.owns(search));
        assertEquals(List.of(dig, waypoint), List.copyOf(queue));
        assertFalse(food.holdSearch(search, 3319, true, false), "a new plan can still redirect the search");
        assertTrue(food.ascent.reroute(search, 3439));
        assertFalse(food.ascent.reroute(search, 3559), "stationary attempts are bounded");
        assertTrue(food.ascent.observe(search, 3560, 3560, 19, false));
        assertFalse(food.ascent.reroute(search, 3560), "a jump cannot earn another attempt");
        assertTrue(food.ascent.observe(search, 3561, 3561, 19, true));
        assertTrue(food.ascent.reroute(search, 3561));
        assertFalse(food.ascent.observe(search, 4312, 4312, 19, true));
        assertFalse(food.ascent.reroute(search, 4312));
    }

    @Test void normalTripsAndNewFoodTakePriorityOverAnyExtraRepair() {
        food.startSearch(search, dig, 0, false);
        food.observe(search, 0, 0, 16);
        assertFalse(food.criticalClimb(search, waypoint, 1, 16, true));
        assertFalse(food.criticalClimb(search, dig, 1, 18, true));
        assertFalse(food.criticalClimb(search, dig, 9, 16, true));
        assertFalse(food.criticalClimb(search, dig, 1, 16, false));
        food.observe(search, 0, 1, 16);
        assertFalse(food.criticalClimb(search, dig, 1, 16, true));
        food.observe(search, 1, 0, 16);
        assertFalse(food.criticalClimb(search, dig, 1, 16, true));
        assertTrue(food.ascent.observe(search, 0, 0, 0, false));
        for (int i = 1; i < 120; i++) assertTrue(food.ascent.observe(search, 100 * i, 100 * i, i, true));
        assertFalse(food.ascent.observe(search, 12000, 12000, 120, true));
        food.reset();
        assertFalse(food.ascent.reroute(search, 12001));
        assertFalse(food.criticalClimb(search, dig, 1, 16, true));
    }

    @Test void longProductiveClimbsLeaveTimeForAnActualSurfaceSearch() {
        food.startSearch(search, dig, 0, false);
        food.observe(search, 0, 0, 15);
        for (int tick = 0; tick <= 10000; tick += 100) {
            assertTrue(food.ascent.observe(search, tick, tick, -48 + tick / 100, true));
        }
        int elapsed = TaskRunner.effectiveActiveTicks(10010, food.ascent.travelCredit(search, 10010));
        assertEquals(10, elapsed);
        assertFalse(food.searchSpent(elapsed, new Vec3d(0, 52, 0), false, List.of(dig)));
        assertEquals(0, food.ascent.travelCredit(dig, 10020));
        assertEquals(0, food.ascent.travelCredit(search, 1));
        assertFalse(food.ascent.observe(search, 12000, 50, 53, true), "a repair cannot renew the full deadline");
    }

    @Test void walkedStairsCostNoPickAndTheFirstHardCutCanFundOneThenResume() {
        var sight = new Perception(null, false);
        var travel = new TravelProgress();
        var top = new BlockPos(-1, 14, -2);
        travel.begin(top, null, 0);
        for (int i = 0; i <= 8; i++) {
            var step = top.down(i).east(i);
            sight.recordObserved(step.down(), Blocks.STONE.getDefaultState(), false);
            for (int h = 0; h <= 2; h++) sight.recordObserved(step.up(h), Blocks.AIR.getDefaultState(), false);
            travel.observe(step, true, i, i, false);
        }
        var feet = top.down(8).east(8);
        travel.begin(feet, null, 10);
        var plan = travel.stairRoute(new Pathfinder(), sight, null, feet, null, 11);
        assertNotNull(plan);
        assertTrue(plan.complete() && !plan.isEmpty());
        tools.begin(search, false);
        tools.inspectFirstCut(plan, sight, pack);
        assertEquals(CONTINUE, tools.repair(pack, true, () -> fail("no cut needed")));
        pack.setStack(10, new ItemStack(Items.COBBLED_DEEPSLATE, 64));
        pack.setStack(11, new ItemStack(Items.CRAFTING_TABLE));
        pack.setStack(12, new ItemStack(Items.BIRCH_LOG, 3));
        var rock = Blocks.STONE.getDefaultState();
        assertFalse(tools.permits(rock, pack));
        var handler = new PlayerScreenHandler(pack, false, null);
        assertEquals(REPLACE, tools.repair(pack, true,
            () -> CraftCapacity.plan(pack, handler, GuiHands.RecipeId.STONE_PICKAXE, 1, false).blocker() == null));
        var modelBatch = new Task("stock", CRAFT, "stone_pickaxe", 4, null, true, "model");
        var queue = new ArrayDeque<>(List.of(modelBatch, dig));
        tools.suspendForPick(queue, 120, n -> fail("do not promote unrelated model work"));
        var repair = queue.removeFirst();
        assertEquals("local", repair.source());
        assertEquals(1, repair.count());
        assertSame(search, queue.removeFirst());
        assertEquals(List.of(modelBatch, dig), List.copyOf(queue));
        tools.begin(search, false);
        assertFalse(tools.permits(rock, pack));
        assertEquals(BLOCKED, tools.repair(pack, true, () -> fail("no craft loop")));
        assertTrue(tools.allowHandEscape());
        tools.begin(search, false);
        assertTrue(tools.permits(rock, pack));
        assertFalse(tools.permits(Blocks.DIAMOND_ORE.getDefaultState(), pack));
        assertFalse(tools.allowHandEscape());
    }

    @Test void aBackpackPickIsStagedBeforeSpendingAndSafetyStillWins() {
        pack.setStack(19, new ItemStack(Items.STONE_PICKAXE));
        tools.begin(search, false);
        var rock = Blocks.DEEPSLATE.getDefaultState();
        assertFalse(tools.permits(rock, pack));
        assertEquals(BLOCKED, tools.repair(pack, false, () -> fail("unsafe")));
        assertEquals(STAGE, tools.repair(pack, true, () -> fail("spare pick already paid for")));
        pack.setStack(2, pack.removeStack(19));
        tools.begin(search, false);
        assertTrue(tools.permits(rock, pack));
    }

    @Test void aCeilingChangeBetweenDecisionAndSwingCancelsTheRouteCut() {
        var feet = BlockPos.ORIGIN;
        var cut = feet.up(2);
        var rock = Blocks.STONE.getDefaultState();
        var loose = Blocks.GRAVEL.getDefaultState();
        var key = new HeldMining.Binding();
        var top = new java.util.HashMap<BlockPos, net.minecraft.block.BlockState>();
        top.put(cut.up(), rock);
        assertFalse(RouteExecutor.fallingRisk(1, feet, cut, rock));
        key.request(new HeldMining(1, null, null, cut, rock, Vec3d.ofBottomCenter(feet), EntityPose.STANDING,
            true, new HeldMining.Support(feet.down(), rock), 0, ItemStack.EMPTY, HeldMining.Purpose.ROUTE,
            () -> !RouteExecutor.fallingRisk(1, feet, cut, top.get(cut.up()))));
        top.put(cut.up(), loose);
        assertFalse(key.consume(true, c -> true));
        assertNull(key.consumed());
        assertFalse(RouteExecutor.fallingRisk(20, feet, cut, loose));
        assertTrue(RouteExecutor.fallingRisk(1, feet, cut, Blocks.SAND.getDefaultState()));
    }
}
