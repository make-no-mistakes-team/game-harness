package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.GuiHands.RecipeId;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.WallTorchBlock;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class PassageLightingTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void stairsAreLitBeforeTheNextWallReachesNearZero() {
        // One horizontal and one vertical block of attenuation per tread.
        int previous = 0, torches = 0;
        for (int step = 1; step <= 16; step++) {
            int light = 14 - 2 * (step - previous);
            assertTrue(light >= 6);
            if (PassageLighting.dark(0, light)) {
                previous = step;
                torches++;
            }
        }
        assertEquals(4, torches);
        assertFalse(PassageLighting.dark(8, 0));
        assertFalse(PassageLighting.dark(0, 12));
        assertTrue(PassageLighting.dark(2, 1));
    }

    @Test void wallMountsLightTheBudgetedStairInsteadOfRunningOutOnTheThirdTread() {
        int last = 0, torches = 8;
        for (int step = 1; step <= 32; step++) {
            int light = 13 - 2 * (step - last);
            assertTrue(light >= 5);
            if (PassageLighting.dark(0, light)) {
                assertTrue(torches-- > 0);
                last = step;
            }
        }
        assertEquals(0, torches);
        assertEquals(32, last);
    }

    private static Pathfinder.Step pillar(BlockPos p) {
        return new Pathfinder.Step(p, p.up(), Pathfinder.MoveKind.PILLAR, List.of(p.up(2)), List.of(p), 36);
    }

    private static Perception landing(BlockPos p) {
        var sight = new Perception(null, false);
        sight.recordObserved(p.down(), Blocks.DEEPSLATE.getDefaultState(), false);
        sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        return sight;
    }

    private static PassageLighting.Mount mount(Perception sight, Pathfinder.Step step, Pathfinder.Step next) {
        var eye = Vec3d.ofBottomCenter(step.from()).add(0, 1.62, 0);
        return PassageLighting.mount(step.from(), eye, -90, step, next, sight::getObserved);
    }

    @Test void advanceAPairOfVisibleCutsOnlyAcrossASafeStraightTread() {
        var feet = new BlockPos(-28, 62, 7);
        var step = new Pathfinder.Step(feet, feet.north(), Pathfinder.MoveKind.DIG_WALK,
            List.of(feet.north().up(), feet.north()), List.of(), 10);
        var at = feet.north(2);
        var next = new Pathfinder.Step(feet.north(), at, Pathfinder.MoveKind.DIG_WALK,
            List.of(at.up(), at), List.of(), 10);
        var sight = landing(feet.north());
        assertNull(RouteExecutor.nextTunnelCut(step, next, sight));
        sight.recordObserved(at.up(), Blocks.NETHERRACK.getDefaultState(), false);
        assertEquals(at.up(), RouteExecutor.nextTunnelCut(step, next, sight));
        sight.recordObserved(at.up(), Blocks.AIR.getDefaultState(), false);
        assertNull(RouteExecutor.nextTunnelCut(step, next, sight));
        sight.recordObserved(at, Blocks.BASALT.getDefaultState(), false);
        assertEquals(at, RouteExecutor.nextTunnelCut(step, next, sight));
        sight.recordObserved(at.west(), Blocks.LAVA.getDefaultState(), false);
        assertNull(RouteExecutor.nextTunnelCut(step, next, sight));
        sight.recordObserved(at.west(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(at, Blocks.NETHER_GOLD_ORE.getDefaultState(), false);
        assertNull(RouteExecutor.nextTunnelCut(step, next, sight));
        sight.recordObserved(at, Blocks.BLACKSTONE.getDefaultState(), false);
        sight.recordObserved(feet.north().down(), Blocks.AIR.getDefaultState(), false);
        assertNull(RouteExecutor.nextTunnelCut(step, next, sight));
    }

    @Test void onlyAWitnessedCutCanInterruptTheRouteForBackpackStock() {
        var feet = new BlockPos(2, 60, 2);
        var sight = landing(feet);
        var route = new RouteExecutor(null, null, sight);
        route.setPlan(new Pathfinder.Plan(List.of(pillar(feet)), true, feet.up(), false));
        assertFalse(route.cuttingFrom(feet), "Assumed rock is not a witnessed cut");
        for (var block : List.of(Blocks.AIR, Blocks.LAVA, Blocks.CRAFTING_TABLE, Blocks.BEDROCK)) {
            sight.recordObserved(feet.up(2), block.getDefaultState(), false);
            assertFalse(route.cuttingFrom(feet));
        }
        sight.recordObserved(feet.up(2), Blocks.STONE.getDefaultState(), false);
        assertTrue(route.cuttingFrom(feet));
        assertFalse(route.cuttingFrom(feet.up()));
        route.clear();
        assertFalse(route.cuttingFrom(feet));
    }

    @Test void aStairLightsTheSideWallAndKeepsTheNextJumpClear() {
        var feet = new BlockPos(4, -45, 0);
        var sight = landing(feet);
        var up = new Pathfinder.Step(feet, feet.east().up(), Pathfinder.MoveKind.STEP_UP,
            List.of(feet.up(2), feet.east().up(2), feet.east().up()), List.of(), 52);
        var next = pillar(up.to());
        sight.recordObserved(up.to(), Blocks.DEEPSLATE.getDefaultState(), false);
        sight.recordObserved(feet.north().up(), Blocks.STONE.getDefaultState(), false);
        var wall = mount(sight, up, next);
        assertEquals(feet.up(), wall.cell());
        assertEquals(Direction.SOUTH, wall.face());
        assertEquals(feet.north().up(), wall.support());
        assertFalse(up.toBreak().contains(wall.support()));
        assertFalse(next.toPlace().contains(wall.cell()));
        assertNull(wall.reclaim());
        var eye = Vec3d.ofBottomCenter(feet).add(0, 1.62, 0);
        var torch = Blocks.WALL_TORCH.getDefaultState().with(WallTorchBlock.FACING, wall.face());
        for (var cut : up.toBreak()) {
            var aim = new Motor.RouteAim(42).cut(eye, cut, up, -90);
            assertNotNull(aim);
            assertNull(torch.getOutlineShape(EmptyBlockView.INSTANCE, wall.cell()).raycast(eye, aim, wall.cell()));
        }

        var light = new PassageLighting();
        light.offer(1, 2);
        assertTrue(light.canPlace(1, feet));
        light.attempt(wall, 1, true, 0);
        assertTrue(light.observe(torch, 2));
        light.offer(50, 1);
        assertFalse(light.canPlace(50, up.to()), "A dark sample after a single jump cannot spend another torch");
        assertFalse(light.canPlace(51, feet.up(4).east(4)), "A replacement order revokes stale permission");
        light.offer(52, 1);
        assertTrue(light.canPlace(52, feet.up(4).east(4)));
    }

    @Test void aDarkNetherCutUsesObservedNetherrackAndLeavesTheShaftOpen() {
        var route = order(TaskKind.EXPLORE, "seek:underground:find a passage", 35);
        assertTrue(PassageLighting.lightRoute(route, 0, 0));
        assertFalse(PassageLighting.lightRoute(route, 0, 13));
        var p = new BlockPos(0, 81, 0);
        var sight = landing(p);
        var step = pillar(p);
        var next = pillar(p.up());
        assertNull(mount(sight, step, next), "A pillar cannot light the scaffold cell");
        sight.recordObserved(p.east().up(), Blocks.NETHERRACK.getDefaultState(), false);
        sight.recordObserved(p.north().up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(p.north(), Blocks.NETHERRACK.getDefaultState(), false);
        var shelf = mount(sight, step, next);
        assertEquals(p.north().up(), shelf.cell());
        assertEquals(p.north(), shelf.support());
        assertNull(shelf.reclaim());
        for (var blocked : List.of(Blocks.MAGMA_BLOCK, Blocks.LAVA, Blocks.CRAFTING_TABLE,
                Blocks.GRAVEL, Blocks.NETHER_QUARTZ_ORE)) {
            sight.recordObserved(p.north(), blocked.getDefaultState(), false);
            assertEquals(p.east().up(), mount(sight, step, next).support());
        }
        var open = new Pathfinder.Step(p, p.up(), Pathfinder.MoveKind.PILLAR, List.of(), List.of(p), 18);
        assertNull(mount(sight, open, next));
        assertNull(mount(sight, step, new Pathfinder.Step(p.up(), p.up(2), Pathfinder.MoveKind.PILLAR,
            List.of(), List.of(p.up()), 18)));
    }

    @Test void twoCeilingCutsCanReuseALightThatTheUpperScaffoldMustClear() {
        var feet = new BlockPos(9, -52, -2);
        var sight = landing(feet);
        sight.recordObserved(feet.up().east(), Blocks.DEEPSLATE.getDefaultState(), false);
        var lower = pillar(feet);
        var upper = pillar(feet.up());
        var mount = mount(sight, lower, upper);
        assertEquals(upper.from(), mount.cell());
        assertSame(upper, mount.reclaim());
        var light = new PassageLighting();
        var torch = Blocks.WALL_TORCH.getDefaultState().with(WallTorchBlock.FACING, mount.face());
        var eye = Vec3d.ofBottomCenter(feet).add(0, 1.62 + 1.16, 0);
        var aim = new Motor.RouteAim(42).pillar(eye, feet.down(), -90);
        assertNull(torch.getOutlineShape(EmptyBlockView.INSTANCE, mount.cell()).raycast(eye, aim, mount.cell()));
        assertNotNull(Blocks.DEEPSLATE.getDefaultState().getOutlineShape(EmptyBlockView.INSTANCE, feet.down())
            .raycast(eye, aim, feet.down()));
        var air = Blocks.AIR.getDefaultState();
        light.attempt(mount, 2, true, 8);
        assertFalse(light.owns(upper, upper.from(), torch));
        assertTrue(light.observe(torch, 3));
        assertFalse(light.clearing(lower));
        assertTrue(light.clearing(upper));
        assertFalse(light.owns(upper, upper.from(), torch.with(WallTorchBlock.FACING, Direction.NORTH)));
        assertFalse(light.owns(upper, upper.from(), Blocks.DEEPSLATE.getDefaultState()));
        assertEquals(PassageLighting.Pickup.BREAK, light.pickup(upper, upper.from(), torch, 1, 73, 10));
        assertEquals(PassageLighting.Pickup.WAIT, light.pickup(upper, upper.from(), air, 1, 74, 10));
        assertEquals(PassageLighting.Pickup.COLLECTED, light.pickup(upper, upper.from(), air, 2, 85, 10));
        assertFalse(light.working());
        light.offer(86, 2);
        assertFalse(light.canPlace(86, upper.to()), "Do not repeat the pickup on each level");

    }

    @Test void anInterruptedOrUnconfirmedPickupMustReleaseTheClimb() {
        var feet = new BlockPos(6, 40, 4);
        var step = pillar(feet);
        var mount = new PassageLighting.Mount(feet, Direction.SOUTH, step);
        var torch = Blocks.WALL_TORCH.getDefaultState();
        var light = new PassageLighting();
        light.attempt(mount, 2, true, 8);
        assertTrue(light.observe(torch, 3));
        assertEquals(PassageLighting.Pickup.NONE, light.pickup(step, feet, torch, 1, 73, 9), "Just one cut");
        assertFalse(light.working());

        light.attempt(mount, 80, true, 10);
        assertTrue(light.observe(torch, 81));
        assertEquals(PassageLighting.Pickup.NONE, light.pickup(step, feet, Blocks.COBBLESTONE.getDefaultState(), 1, 120, 12));
        assertFalse(light.working());

        light.attempt(mount, 130, true, 12);
        assertTrue(light.observe(torch, 131));
        light.release();
        assertEquals(PassageLighting.Pickup.NONE, light.pickup(step, feet, torch, 1, 160, 14), "Replaced plan");

        light.attempt(mount, 170, true, 14);
        assertTrue(light.observe(torch, 171));
        assertEquals(PassageLighting.Pickup.BREAK, light.pickup(step, feet, torch, 1, 200, 16));
        assertEquals(PassageLighting.Pickup.NONE, light.pickup(step, feet, Blocks.AIR.getDefaultState(), 1, 222, 16));
        assertFalse(light.working());
    }

    @Test void aClickNeedsAnActualTorchAndFailedAimingYieldsToTheRoute() {
        var light = new PassageLighting();
        var first = BlockPos.ORIGIN;
        light.attempt(first, 10, true);
        assertEquals(first, light.pending());
        assertFalse(light.observe(Blocks.AIR.getDefaultState(), 11));
        assertFalse(light.ready(12));
        assertFalse(light.observe(Blocks.COBBLESTONE.getDefaultState(), 18));
        assertTrue(light.ready(18));
        light.attempt(first, 19, true);
        assertTrue(light.observe(Blocks.WALL_TORCH.getDefaultState(), 20));
        assertNull(light.pending());
        assertFalse(light.ready(21));
        for (int tick = 40; tick < 54; tick++) light.attempt(first, tick, false);
        assertFalse(light.ready(54));
        assertTrue(light.ready(80));
        light.attempt(first, 80, true);
        light.reset();
        assertNull(light.pending());
        assertTrue(light.ready(1));
    }

    @Test void aShortSupplyCanUseOneFreeSlotWithoutSpendingTheLastHandle() {
        var pack = new PlayerInventory(null);
        for (int i = 0; i < 35; i++) pack.setStack(i, new ItemStack(Items.DIRT, 64));
        pack.setStack(0, new ItemStack(Items.COAL, 4));
        pack.setStack(1, new ItemStack(Items.STICK, 4));
        var handler = new PlayerScreenHandler(pack, false, null);
        int batches = PassageLighting.batches(0, 4, 4, 0, 0);
        var first = CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, batches, false, false);
        assertNull(first.blocker());
        assertEquals(RecipeId.TORCH, first.recipe());
        assertEquals(2, first.executions());
        assertEquals(1, PassageLighting.batches(2, 4, 3, 0, 0));
        assertEquals(0, PassageLighting.batches(3, 4, 4, 0, 0));
        assertEquals(0, PassageLighting.batches(0, 4, 2, 0, 0));
        assertEquals(0, PassageLighting.batches(0, 0, 4, 0, 0));
    }

    @Test void aLogCanSupplyHandlesWhenTheirWholeCraftChainFits() {
        var pack = new PlayerInventory(null);
        var handler = new PlayerScreenHandler(pack, false, null);
        pack.setStack(0, new ItemStack(Items.CHARCOAL, 3));
        pack.setStack(1, new ItemStack(Items.OAK_LOG, 3));
        int batches = PassageLighting.batches(1, 3, 0, 0, 3);
        assertEquals(2, batches);
        assertEquals(RecipeId.PLANKS, CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, batches, false, false).recipe());
        for (int i = 2; i < 36; i++) pack.setStack(i, new ItemStack(Items.DIRT, 64));
        assertEquals(CraftCapacity.FULL, CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, batches, false, false).blocker());
    }

    private static Task order(TaskKind kind, String target, int count) {
        return new Task("work", kind, target, count, null, true, "model");
    }

    private static PassageLighting.Supply supply(PlayerInventory pack) {
        return new PassageLighting.Supply(pack, s -> s.isOf(Items.BIRCH_LOG) || s.isOf(Items.BIRCH_PLANKS)
            || s.isOf(Items.OAK_PLANKS) ? 300 : 0);
    }

    private static PlayerInventory kit(int logs, int planks, int sticks) {
        var pack = new PlayerInventory(null);
        pack.setStack(0, new ItemStack(Items.BIRCH_LOG, logs));
        pack.setStack(1, new ItemStack(Items.BIRCH_PLANKS, planks));
        pack.setStack(2, new ItemStack(Items.STICK, sticks));
        pack.setStack(3, new ItemStack(Items.FURNACE));
        pack.setStack(4, new ItemStack(Items.CRAFTING_TABLE));
        pack.setStack(5, new ItemStack(Items.STONE_PICKAXE));
        return pack;
    }

    @Test void anUnqualifiedBearingThroughRockCanBudgetLightWithoutAssumingTheWholeTripNeedsDigging() {
        var trip = order(TaskKind.EXPLORE, "seek:a viewpoint", 256);
        var stock = supply(kit(8, 1, 3));
        assertEquals(0, stock.charcoal(trip, 37, List.of(), 0), "open passage");
        assertEquals(0, stock.charcoal(trip, 37, List.of(), 6), "almost there");
        assertEquals(1, stock.charcoal(trip, 37, List.of(), 21));
        assertEquals(2, stock.charcoal(trip, 37, List.of(), 240));
        assertEquals(0, stock.charcoal(trip, 37, List.of(order(TaskKind.CRAFT, "boat", 1)), 240));
        assertEquals(0, supply(kit(2, 1, 2)).charcoal(trip, 37, List.of(), 240));
    }

    private static void tread(HashMap<BlockPos, BlockState> seen, BlockPos p) {
        seen.put(p.down(), Blocks.STONE.getDefaultState());
        seen.put(p, Blocks.AIR.getDefaultState());
        seen.put(p.up(), Blocks.AIR.getDefaultState());
    }

    @Test void aFundedLightingStopMustLeaveTheOnlyWayOutOfADeadEnd() {
        var trip = order(TaskKind.EXPLORE, "seek:a viewpoint", 256);
        assertTrue(supply(kit(8, 1, 3)).charcoal(trip, 37, List.of(), 240) > 0);
        var here = new BlockPos(2, 37, -4);
        var sight = new HashMap<BlockPos, BlockState>();
        tread(sight, here);
        tread(sight, here.west());
        tread(sight, here.west(2));
        for (var site : List.of(here.west(), here.west().up(), here.west(2), here.west(2).up())) {
            assertFalse(WorkstationPlacement.leavesExit(here, site, sight::get));
        }
        sight.remove(here.west(2).down());
        assertFalse(WorkstationPlacement.leavesExit(here, here.west(2), sight::get), "Unconfirmed continuation");
        sight.put(here.north(), Blocks.AIR.getDefaultState());
        assertTrue(WorkstationPlacement.leavesExit(here, here.north(), sight::get), "Side alcove");
        tread(sight, here.west(2));
        tread(sight, here.north());
        assertFalse(WorkstationPlacement.leavesExit(here, here.west(), sight::get), "One-tread side pocket");
        assertTrue(WorkstationPlacement.leavesExit(here, here.north(), sight::get));
        tread(sight, here.north(2));
        assertTrue(WorkstationPlacement.leavesExit(here, here.west(), sight::get));
        var aim = new WorkstationPlacement();
        aim.begin(here, 70);
        aim.aim(here.west());
        for (var hazard : List.of(Blocks.WATER, Blocks.LAVA, Blocks.COBWEB, Blocks.STONE)) {
            sight.put(here.north().up(), hazard.getDefaultState());
            assertFalse(WorkstationPlacement.leavesExit(here, aim.target(), sight::get));
        }
        sight.put(here.north().up(), Blocks.AIR.getDefaultState());
        sight.put(here.north().down(), Blocks.MAGMA_BLOCK.getDefaultState());
        assertFalse(WorkstationPlacement.leavesExit(here, aim.target(), sight::get));
        sight.remove(here.north().down());
        assertFalse(WorkstationPlacement.leavesExit(here, aim.target(), sight::get));
    }

    @Test void collectingAnOverheadTableChecksTheExitOnlyAfterLanding() {
        var here = BlockPos.ORIGIN;
        var sight = new HashMap<BlockPos, BlockState>();
        tread(sight, here);
        tread(sight, here.east());
        tread(sight, here.east(2));
        sight.put(here.west(), Blocks.AIR.getDefaultState());
        for (int tick = 0; tick <= 7; tick++) {
            assertEquals(PassageLighting.Site.LAND, PassageLighting.checkSite(false, false, tick,
                () -> fail("the high cell cannot be a stance")));
        }
        assertEquals(PassageLighting.Site.CLEAR, PassageLighting.checkSite(true, false, 8,
            () -> WorkstationPlacement.leavesExit(here, here.west(), sight::get)));
        assertEquals(PassageLighting.Site.BLOCKED, PassageLighting.checkSite(true, false, 9,
            () -> WorkstationPlacement.leavesExit(here, here.east(), sight::get)));
        assertEquals(PassageLighting.Site.BLOCKED, PassageLighting.checkSite(false, false, 16, () -> true));
        assertEquals(PassageLighting.Site.BLOCKED, PassageLighting.checkSite(true, true, 1, () -> true));
    }

    @Test void preserveStairClearanceAndBendsForDiscretionaryFurnaces() {
        var here = BlockPos.ORIGIN;
        var sight = new HashMap<BlockPos, BlockState>();
        var lower = here.east().down();
        tread(sight, here);
        tread(sight, lower);
        sight.put(lower.up(2), Blocks.AIR.getDefaultState());
        tread(sight, lower.south());
        sight.put(here.north(), Blocks.AIR.getDefaultState());
        assertTrue(WorkstationPlacement.leavesExit(here, here.north(), sight::get));
        assertFalse(WorkstationPlacement.leavesExit(here, lower.up(2), sight::get), "Clearance on the drop");
        assertFalse(WorkstationPlacement.leavesExit(here, lower.south(), sight::get), "Landing around the bend");
        sight.put(lower.up(2), Blocks.STONE.getDefaultState());
        assertFalse(WorkstationPlacement.leavesExit(here, here.north(), sight::get), "No dry way out");
        assertTrue(PassageLighting.optionalFurnace(new Task("stop", TaskKind.SMELT, "charcoal", 1, null, true, "local")));
        assertFalse(PassageLighting.optionalFurnace(order(TaskKind.SMELT, "charcoal", 1)));
        assertFalse(PassageLighting.optionalFurnace(new Task("claim", TaskKind.SMELT, "charcoal", 1, here, true, "local")));
        assertFalse(PassageLighting.optionalFurnace(new Task("meal", TaskKind.SMELT, "raw_meat", 1, null, true, "local")));
    }

    @Test void torchExchangeKeepsBothPillarsFundedEvenIfAnotherStackChangesBeforeTheClick() {
        var feet = new BlockPos(2, 37, -4);
        var route = new RouteExecutor(null, null, landing(feet));
        route.setPlan(new Pathfinder.Plan(List.of(pillar(feet), pillar(feet.up())), true, feet.up(2), false));
        assertEquals(2, route.remainingPlacements());
        var pack = new PlayerInventory(null);
        var screen = new PlayerScreenHandler(pack, false, null);
        pack.setStack(0, new ItemStack(Items.COBBLESTONE, 64));
        pack.setStack(1, new ItemStack(Items.TUFF));
        for (int i = 2; i < 9; i++) pack.setStack(i, new ItemStack(Items.IRON_PICKAXE));
        pack.setStack(10, new ItemStack(Items.TORCH, 5));
        Predicate<ItemStack> wanted = s -> s.isOf(Items.TORCH);
        assertEquals(0, GuiHands.InventorySwap.find(screen, pack, wanted, false).target().getIndex());
        assertTrue(PassageLighting.canStage(pack, screen, route.remainingPlacements()));
        Predicate<Slot> allowed = slot -> PassageLighting.canFree(slot, route.remainingPlacements());
        var swap = GuiHands.InventorySwap.find(screen, pack, wanted, false, allowed);
        assertEquals(1, swap.target().getIndex());
        var actions = new ArrayDeque<GuiHands.GuiAction>();
        swap.enqueue(actions, true);
        assertEquals(1, actions.size());
        assertEquals(GuiHands.ClickKind.SWAP, actions.getFirst().kind());
        assertTrue(swap.ready(screen, allowed));
        pack.getStack(0).setCount(1);
        assertTrue(swap.ready(screen), "Source and destination are unchanged");
        assertFalse(swap.ready(screen, allowed));
        assertNull(GuiHands.InventorySwap.find(screen, pack, wanted, false, allowed));
        assertFalse(PassageLighting.canStage(pack, screen, route.remainingPlacements()));
        pack.getStack(0).setCount(2);
        assertTrue(swap.ready(screen, allowed));
        var displaced = pack.removeStack(swap.target().getIndex());
        pack.setStack(swap.target().getIndex(), pack.removeStack(swap.source().getIndex()));
        pack.setStack(swap.source().getIndex(), displaced);
        assertTrue(swap.confirmed(screen));
        assertTrue(pack.getStack(1).isOf(Items.TORCH));
        assertEquals(route.remainingPlacements(), pack.getStack(0).getCount());
        route.clear();
        assertEquals(0, route.remainingPlacements());
    }

    @Test void aSurfaceSearchCanBringALightWithoutSpendingTheToolOrders() {
        var wood = order(TaskKind.GATHER_WOOD, "logs", 12);
        var queued = List.of(wood, order(TaskKind.CRAFT, "shield", 1), order(TaskKind.CRAFT, "stone_axe", 1));
        assertTrue(PassageLighting.lightRoute(wood, 0, 0));
        assertFalse(PassageLighting.supplyWindow(wood, 0, 0));
        assertTrue(PassageLighting.lightRoute(order(TaskKind.EXPLORE, "seek:surface:trees", 80), 0, 0));
        assertFalse(PassageLighting.lightRoute(wood, 12, 0));
        assertFalse(PassageLighting.lightRoute(order(TaskKind.GATHER_BLOCK, "torch", 4), 0, 0));
        var pack = new PlayerInventory(null);
        var screen = new PlayerScreenHandler(pack, false, null);
        assertEquals(0, PassageLighting.carried(pack));
        assertEquals(0, supply(pack).torches(0, queued));
        assertFalse(PassageLighting.canStage(pack, screen));
        pack.setStack(PlayerInventory.OFF_HAND_SLOT, new ItemStack(Items.TORCH, 8));
        assertEquals(0, PassageLighting.carried(pack));
        assertFalse(PassageLighting.canStage(pack, screen));
        pack.setStack(16, new ItemStack(Items.TORCH, 5));
        assertTrue(PassageLighting.canStage(pack, screen));
        assertEquals(5, PassageLighting.spare(PassageLighting.carried(pack), queued));
        assertEquals(4, PassageLighting.spare(5, List.of(order(TaskKind.PLACE_BLOCK, "minecraft:torch", 1))));
        assertEquals(0, PassageLighting.spare(5, List.of(order(TaskKind.CRAFT, "torch", 8))));
        pack.setStack(16, new ItemStack(Items.COAL, 6));
        pack.setStack(2, new ItemStack(Items.OAK_PLANKS));
        pack.setStack(3, new ItemStack(Items.STICK, 2));
        pack.setStack(4, new ItemStack(Items.CRAFTING_TABLE));
        assertEquals(0, supply(pack).torches(0, queued));
        assertEquals(0, supply(pack).torches(0, List.of()));
        pack.getStack(2).increment(1);
        assertEquals(2, supply(pack).torches(0, List.of()));
        assertEquals(0, supply(pack).torches(0, List.of(order(TaskKind.MINE_ORE, "coal", 6))));
        assertEquals(0, supply(pack).torches(0, queued));
        pack.getStack(2).increment(6);
        assertEquals(2, supply(pack).torches(0, queued));
    }

    @Test void aCheaperStackCanProtectTheOnlyPlanksWithoutHotbarChurn() {
        var pack = new PlayerInventory(null);
        var screen = new PlayerScreenHandler(pack, false, null);
        for (int i = 0; i < 9; i++) pack.setStack(i, new ItemStack(Items.IRON_PICKAXE));
        pack.setStack(10, new ItemStack(Items.TUFF, 27));
        pack.setStack(11, new ItemStack(Items.TORCH, 3));
        assertFalse(TaskRunner.saveClimbWood(pack, screen));
        assertFalse(PassageLighting.canStage(pack, screen));
        pack.setStack(5, new ItemStack(Items.OAK_PLANKS, 2));
        pack.setStack(10, new ItemStack(Items.SPRUCE_PLANKS, 30));
        assertFalse(TaskRunner.saveClimbWood(pack, screen), "More wood is not a cheaper scaffold");
        pack.setStack(10, new ItemStack(Items.TUFF, 27));
        assertFalse(PassageLighting.canStage(pack, screen), "Only scaffold slot");
        assertTrue(TaskRunner.saveClimbWood(pack, screen));
        int source = TaskRunner.passageStack(pack, 0);
        assertEquals(10, source);
        var wood = pack.getStack(5);
        pack.setStack(5, pack.getStack(source));
        pack.setStack(source, wood);
        assertFalse(TaskRunner.saveClimbWood(pack, screen));
        assertFalse(PassageLighting.canStage(pack, screen), "Never trade the new scaffold back for torches");
        pack.setStack(7, ItemStack.EMPTY);
        assertTrue(PassageLighting.canStage(pack, screen));
    }

    @Test void topUpWhileThereIsStillLightButRespectTheCookAndIdleBoundary() {
        var digging = order(TaskKind.DIG_DOWN, "-54", -54);
        assertTrue(PassageLighting.supplyWindow(digging, 0, 9));
        assertFalse(PassageLighting.dark(0, 9));
        assertFalse(PassageLighting.supplyWindow(order(TaskKind.EXPLORE, "inspect", 1), 0, 0));
        assertFalse(PassageLighting.supplyWindow(order(TaskKind.CAST_PORTAL, "shore", 1), 0, 0));
        assertFalse(PassageLighting.supplyWindow(null, 0, 0));
        var cook = List.of(order(TaskKind.SMELT, "iron_ingot", 9));
        var pack = kit(0, 0, 4);
        pack.setStack(0, new ItemStack(Items.COAL, 2));
        assertEquals(0, supply(pack).torches(0, cook));
        pack.setStack(0, new ItemStack(Items.COAL, 3));
        assertEquals(1, supply(pack).torches(0, cook));
    }

    @Test void aLongStairCanMakeItsFirstFurnaceOnlyFromSpareSupplies() {
        var dig = order(TaskKind.DIG_DOWN, "staircase", 16);
        var pack = kit(4, 3, 0);
        pack.setStack(3, ItemStack.EMPTY);
        pack.setStack(7, new ItemStack(Items.COBBLESTONE, 11));
        var stock = supply(pack);
        assertEquals(2, stock.charcoal(dig, 60, List.of()));
        assertEquals(0, stock.charcoal(dig, 21, List.of()), "no new workstation for a few steps");
        assertEquals(0, stock.charcoal(dig, 60, List.of(order(TaskKind.CRAFT, "stone_axe", 1))));
        assertEquals(0, stock.charcoal(dig, 60, List.of(order(TaskKind.MINE_STONE, "stone", 11))));
        var menu = new PlayerScreenHandler(pack, false, null);
        assertEquals(RecipeId.FURNACE, CraftCapacity.nextStep(pack, menu, RecipeId.FURNACE, 1, true, false).recipe());
        pack.getStack(7).decrement(8);
        pack.getStack(0).decrement(2);
        pack.getStack(1).decrement(2);
        pack.setStack(3, new ItemStack(Items.FURNACE));
        pack.setStack(6, new ItemStack(Items.CHARCOAL, 2));
        assertEquals(2, supply(pack).torches(0, List.of()));
        assertTrue(TaskRunner.canCraftStonePickaxe(3, 0, 1, 2, true));

        for (int missing : new int[]{0, 4, 5, 7}) {
            var sparse = kit(4, 3, 0);
            sparse.setStack(3, ItemStack.EMPTY);
            sparse.setStack(7, new ItemStack(Items.COBBLESTONE, 11));
            sparse.setStack(missing, ItemStack.EMPTY);
            assertEquals(0, supply(sparse).charcoal(dig, 60, List.of()), "missing slot " + missing);
        }
    }

    @Test void bothSidesOfTheCharcoalStopLeaveARealIronLoadAndToolHandles() {
        var pack = kit(4, 1, 1);
        var mining = order(TaskKind.MINE_ORE, "iron", 3);
        var queued = List.of(order(TaskKind.SMELT, "iron_ingot", 3), order(TaskKind.CRAFT, "iron_pickaxe", 1));
        assertEquals(1, supply(pack).charcoal(mining, 15, queued));
        var cold = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        assertEquals(new FurnaceBatch.Load(1, 1, 0), cold.plan(1, 4, 1, 300));
        pack.getStack(0).decrement(1);
        pack.setStack(1, new ItemStack(Items.CHARCOAL));
        assertEquals(1, supply(pack).torches(0, queued));
        var handler = new PlayerScreenHandler(pack, false, null);
        assertEquals(RecipeId.TORCH, CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, 1, false, false).recipe());
        pack.setStack(1, ItemStack.EMPTY);
        pack.setStack(2, ItemStack.EMPTY);
        assertTrue(FurnaceBatch.needsPlanks(3, pack.count(Items.BIRCH_LOG), 0, false, 0));
        pack.getStack(0).decrement(1);
        var iron = cold.plan(3, 3, RecipeId.PLANKS.batch, 300);
        assertEquals(new FurnaceBatch.Load(3, 2, 0), iron);
        pack.setStack(1, new ItemStack(Items.BIRCH_PLANKS, RecipeId.PLANKS.batch - iron.fuel()));
        pack.setStack(2, new ItemStack(Items.IRON_INGOT, 3));
        assertEquals(RecipeId.STICK, CraftCapacity.nextStep(pack, handler, RecipeId.IRON_PICKAXE, 1, false, false).recipe());
        assertEquals(2, pack.count(Items.BIRCH_LOG));
    }

    @Test void anEquippedLongStairCanMakeEightAtOneStopAndStillReplaceAPick() {
        var dig = order(TaskKind.DIG_DOWN, "-54", -54);
        var pack = kit(3, 3, 3);
        assertEquals(1, supply(pack).charcoal(dig, -38, List.of()));
        assertEquals(2, supply(pack).charcoal(dig, -20, List.of()));
        assertEquals(1, supply(pack).charcoal(dig, -20, List.of(order(TaskKind.SMELT, "raw_iron", 3))));
        pack.setStack(4, ItemStack.EMPTY);
        assertEquals(1, supply(pack).charcoal(dig, -20, List.of()));
        pack = kit(1, 1, 3);
        pack.setStack(6, new ItemStack(Items.CHARCOAL, 2));
        assertEquals(2, supply(pack).torches(0, List.of()));
        var handler = new PlayerScreenHandler(pack, false, null);
        assertEquals(2, CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, 2, false, false).executions());
        pack.getStack(2).decrement(2);
        pack.setStack(6, new ItemStack(Items.COBBLESTONE, 3));
        assertEquals(RecipeId.PLANKS, CraftCapacity.nextStep(pack, handler, RecipeId.STONE_PICKAXE, 1, false, false).recipe());
        assertEquals(0, supply(pack).charcoal(dig, -20, List.of()));
    }

    @Test void aRevisedCookOrToolOrderProtectsTheNewlyMadeCharcoal() {
        var mining = order(TaskKind.MINE_ORE, "iron", 3);
        var iron = order(TaskKind.SMELT, "iron_ingot", 3);
        var one = List.of(iron);
        var more = List.of(iron, order(TaskKind.SMELT, "raw_gold", 1));
        var shield = List.of(iron, order(TaskKind.CRAFT, "shield", 1));
        var before = supply(kit(4, 1, 1));
        assertEquals(1, before.charcoal(mining, 15, one));
        assertEquals(0, before.charcoal(mining, 15, more));
        assertEquals(0, before.charcoal(mining, 15, shield));
        var pack = kit(3, 0, 1);
        pack.setStack(1, new ItemStack(Items.CHARCOAL));
        var after = supply(pack);
        assertEquals(1, after.torches(0, one));
        assertEquals(0, after.torches(0, more));
        assertEquals(0, after.torches(0, shield));
        assertEquals(0, after.torches(0, List.of(order(TaskKind.SMELT, "charcoal", 1))));
        assertEquals(0, after.torches(0, List.of(order(TaskKind.CRAFT, "torch", 8))));
    }

    @Test void equippedCaveSearchPricesThreeCharcoalAndTheLastRepair() {
        var cave = new Task("cave", TaskKind.EXPLORE_CAVE, "lava", -54, null, true, "local");
        var pack = kit(4, 2, 3);
        assertEquals(2, supply(pack).charcoal(cave, 57, List.of()));
        pack.setStack(6, new ItemStack(Items.STONE_PICKAXE));
        assertEquals(3, supply(pack).charcoal(cave, 57, List.of()));
        pack.getStack(6).setDamage(pack.getStack(6).getMaxDamage() - 3);
        assertEquals(2, supply(pack).charcoal(cave, 57, List.of()));
        pack.getStack(6).setDamage(0);
        var cold = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        assertEquals(new FurnaceBatch.Load(3, 2, 0), cold.plan(3, 4, 2, 300));
        assertEquals(1, supply(pack).charcoal(cave, 57, List.of(order(TaskKind.SMELT, "iron_ingot", 3))));
        assertEquals(0, supply(pack).charcoal(cave, 57, List.of(order(TaskKind.SMELT, "charcoal", 4))));
        pack.getStack(1).decrement(1);
        pack.setStack(8, new ItemStack(Items.OAK_PLANKS));
        assertTrue(supply(pack).charcoal(cave, 57, List.of()) < 3, "Separate stacks cannot share a burn");
        pack.setStack(9, new ItemStack(Items.BIRCH_LOG, 5));
        assertEquals(3, supply(pack).charcoal(cave, 57, List.of()), "Extra fuel can pay for separate loads");
        assertEquals(1, supply(kit(3, 1, 2)).charcoal(cave, 20, List.of()));
        var route = order(TaskKind.EXPLORE, "seek:underground:check another opening", 24);
        assertEquals(1, supply(kit(2, 3, 2)).charcoal(route, -54, List.of()));
        assertEquals(0, supply(kit(1, 1, 2)).charcoal(route, -54, List.of()));
    }

    @Test void oneOptionalTrunkCanFundRepeatedColdLoadsAlongALongStair() {
        var cave = new Task("cave", TaskKind.EXPLORE_CAVE, "lava", -54, null, true, "local");
        var pack = kit(4, 2, 3);
        pack.setStack(6, new ItemStack(Items.STONE_PICKAXE));
        var tree = new BlockPos(4, 57, 0);
        var stop = supply(pack).nearby(111, 0, () -> null, () -> tree);
        assertEquals(TaskKind.GATHER_BLOCK, stop.kind());
        assertEquals(tree, stop.site());
        assertEquals(10, stop.count());
        pack.setStack(0, new ItemStack(Items.BIRCH_LOG, stop.count()));
        assertNull(supply(pack).nearby(111, 0, () -> fail("already funded"), () -> fail("enough wood")));
        var handler = new PlayerScreenHandler(pack, false, null);
        var cold = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        int lights = 0;
        // Account for every menu intermediate. No spare heat is available
        // when the next stop happens forty-eight levels lower.
        for (int depth : List.of(57, 9, -39)) {
            int batch = supply(pack).charcoal(cave, depth, List.of());
            assertEquals(depth == -39 ? 1 : 3, batch);
            if (FurnaceBatch.needsPlanks(batch, pack.count(Items.BIRCH_LOG), pack.count(Items.BIRCH_PLANKS), true, 0)) {
                pack.getStack(0).decrement(1);
                pack.setStack(1, new ItemStack(Items.BIRCH_PLANKS, 4 + pack.count(Items.BIRCH_PLANKS)));
            }
            var load = cold.plan(batch, pack.count(Items.BIRCH_LOG), pack.count(Items.BIRCH_PLANKS), 300);
            assertEquals(batch, load.input());
            pack.getStack(0).decrement(load.input());
            pack.getStack(1).decrement(load.fuel());
            pack.setStack(7, new ItemStack(Items.CHARCOAL, batch));
            for (int action = 0; action < 6 && pack.count(Items.CHARCOAL) > 0; action++) {
                int n = supply(pack).torches(0, List.of());
                assertTrue(n > 0);
                var step = CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, n, false, false);
                assertNull(step.blocker());
                if (step.recipe() == RecipeId.STICK) {
                    pack.getStack(1).decrement(2);
                    pack.setStack(2, new ItemStack(Items.STICK, 4 + pack.count(Items.STICK)));
                } else {
                    assertEquals(RecipeId.TORCH, step.recipe());
                    pack.getStack(7).decrement(step.executions());
                    pack.getStack(2).decrement(step.executions());
                    lights += 4 * step.executions();
                }
            }
            assertEquals(0, pack.count(Items.CHARCOAL));
        }
        assertEquals(28, lights);
        assertTrue(TaskRunner.canCraftStonePickaxe(3, pack.count(Items.STICK), pack.count(Items.BIRCH_PLANKS),
            pack.count(Items.BIRCH_LOG), true));
    }

    @Test void supplyStopNeedsAWitnessAndCannotRearmAtTheSameDeparture() {
        var stock = supply(kit(4, 2, 3));
        var at = new BlockPos(3, 62, 4);
        assertNull(stock.nearby(111, 0, () -> null, () -> null));
        var coal = stock.nearby(111, 0, () -> at.east(3), () -> fail("prefer a known coal face"));
        assertEquals(TaskKind.MINE_ORE, coal.kind());
        var departure = new PassageLighting.Departure();
        var job = new Task("fuel", coal.kind(), coal.target(), coal.count(), coal.site(), true, "local");
        var route = new Task("cave", TaskKind.EXPLORE_CAVE, "iron", -45, null, true, "local");
        assertSame(job, departure.begin(job, at, 20));
        assertTrue(departure.active(job));
        assertFalse(departure.active(route));
        assertFalse(departure.due(at.east(6), 300));
        assertTrue(departure.due(at.east(11), 300));
        assertTrue(departure.due(at, 420));
        assertFalse(departure.eligible(route, false, at, 2000));
        assertTrue(departure.eligible(route, false, at.east(20), 2000));
        departure.reset();
        assertTrue(departure.eligible(route, false, at, 2000));
    }

    @Test void aWoodenPickDoesNotMaskMissingStoneToolsOnAnUndergroundApproach() {
        var route = new Task("trip", TaskKind.EXPLORE, "seek:underground:lava approach", 24, null, true, "local");
        var pack = kit(2, 3, 2);
        pack.setStack(5, new ItemStack(Items.WOODEN_PICKAXE));
        pack.setStack(8, new ItemStack(Items.COBBLESTONE, 8));
        var feet = new BlockPos(4, -54, 2);
        var step = new Pathfinder.Step(feet, feet.east(), Pathfinder.MoveKind.DIG_WALK,
            List.of(feet.east(), feet.east().up()), List.of(), 50);
        var plan = new Pathfinder.Plan(List.of(step), true, step.to(), false);
        var sight = new Perception(null, false);
        assertFalse(PassageLighting.rockAhead(plan, feet, sight::getObserved));
        sight.recordObserved(feet.east(), Blocks.DIRT.getDefaultState(), false);
        assertFalse(PassageLighting.rockAhead(plan, feet, sight::getObserved));
        sight.recordObserved(feet.east().up(), Blocks.DEEPSLATE.getDefaultState(), false);
        assertTrue(PassageLighting.rockAhead(plan, feet, sight::getObserved));
        assertFalse(PassageLighting.rockAhead(plan, feet.west(8), sight::getObserved));
        assertTrue(PassageLighting.needsSpare(route, -54, pack, List.of(), 8));
        assertFalse(PassageLighting.needsSpare(route, -54, pack, List.of(order(TaskKind.MINE_STONE, "stone", 6)), 8));
        assertFalse(PassageLighting.needsSpare(route, -54, pack, List.of(order(TaskKind.CRAFT, "shield", 1)), 8));
        assertTrue(PassageLighting.supplyWindow(route, 0, 9));
        var handler = new PlayerScreenHandler(pack, false, null);
        assertNull(CraftCapacity.nextStep(pack, handler, RecipeId.STONE_PICKAXE, 1, true, false).blocker());
        pack.setStack(20, new ItemStack(Items.STONE_PICKAXE));
        assertFalse(PassageLighting.needsSpare(route, -54, pack, List.of(), 8));
        assertFalse(PassageLighting.needsSpare(order(TaskKind.EXPLORE, "seek:surface:forest", 24),
            -54, pack, List.of(), 8));
    }

    @Test void craftingTheMissingHandleCannotStrandTheReservedCook() {
        var pack = kit(3, 0, 0);
        var queued = List.of(order(TaskKind.SMELT, "raw_iron", 3));
        pack.setStack(6, new ItemStack(Items.CHARCOAL));
        var handler = new PlayerScreenHandler(pack, false, null);
        for (var expected : List.of(RecipeId.PLANKS, RecipeId.STICK, RecipeId.TORCH)) {
            int amount = supply(pack).torches(0, queued);
            assertEquals(1, amount);
            var step = CraftCapacity.nextStep(pack, handler, RecipeId.TORCH, amount, false, false);
            assertEquals(expected, step.recipe());
            if (expected == RecipeId.PLANKS) {
                pack.getStack(0).decrement(1);
                pack.setStack(1, new ItemStack(Items.BIRCH_PLANKS, 4));
            } else if (expected == RecipeId.STICK) {
                pack.getStack(1).decrement(2);
                pack.setStack(2, new ItemStack(Items.STICK, 4));
            }
        }
        assertEquals(2, pack.count(Items.BIRCH_PLANKS));
        assertEquals(2, pack.count(Items.BIRCH_LOG));
    }

    @Test void heatCannotBeBorrowedFromAnotherStackOrAnotherLoad() {
        var pack = kit(2, 2, 3);
        pack.setStack(6, new ItemStack(Items.CHARCOAL));
        var one = List.of(order(TaskKind.SMELT, "raw_iron", 3));
        var split = List.of(order(TaskKind.SMELT, "raw_iron", 1), order(TaskKind.SMELT, "raw_gold", 2));
        assertEquals(1, supply(pack).torches(0, one));
        assertEquals(0, supply(pack).torches(0, split));
        pack.getStack(1).decrement(1);
        pack.setStack(7, new ItemStack(Items.OAK_PLANKS));
        assertEquals(0, supply(pack).torches(0, one));
        pack.setStack(7, new ItemStack(Items.WARPED_PLANKS, 20));
        pack.setStack(8, new ItemStack(Items.WOODEN_PICKAXE));
        pack.setStack(40, new ItemStack(Items.CHARCOAL, 4));
        assertEquals(0, supply(pack).torches(0, one));
    }

    @Test void aLongDigCanPrepareASpareOnlyWhenAllUsefulPicksAreNearlySpent() {
        var pack = new SimpleInventory(41);
        var worn = new ItemStack(Items.STONE_PICKAXE);
        worn.setDamage(worn.getMaxDamage() - 6);
        pack.setStack(0, worn);
        pack.setStack(1, new ItemStack(Items.CRAFTING_TABLE));
        var dig = order(TaskKind.DIG_DOWN, "-54", -54);
        assertTrue(PassageLighting.needsSpare(dig, -32, pack, List.of(), 3));
        assertFalse(PassageLighting.needsSpare(dig, -51, pack, List.of(), 3));
        assertFalse(PassageLighting.needsSpare(dig, -32, pack, List.of(order(TaskKind.MINE_STONE, "stone", 8)), 9));
        assertFalse(PassageLighting.needsSpare(dig, -32, pack, List.of(order(TaskKind.CRAFT, "shield", 1)), 40));
        assertFalse(PassageLighting.needsSpare(order(TaskKind.NAVIGATE, "stairs", 2), -32, pack, List.of(), 12));
        pack.setStack(15, new ItemStack(Items.IRON_PICKAXE));
        assertFalse(PassageLighting.needsSpare(dig, -32, pack, List.of(), 3));
    }

    @Test void queuedIronCraftReservesSmeltingFuelAgainstAutoCharcoal() {
        var dig = order(TaskKind.DIG_DOWN, "staircase", 16);
        var ironPick = List.of(order(TaskKind.MINE_ORE, "iron", 3), order(TaskKind.CRAFT, "iron_pickaxe", 1));
        // 2 logs + 2 planks + 3 sticks: burning 1 log + 1 plank leaves only 1 log + 1 plank (=5 wood)
        // which cannot pay for handle (2 planks -> 4 sticks) + return/repair (3) + iron smelt (2).
        var tight = kit(2, 2, 3);
        assertEquals(1, supply(tight).charcoal(dig, 48, List.of()), "without iron craft, 1 charcoal is affordable");
        assertEquals(0, supply(tight).charcoal(dig, 48, ironPick), "queued iron_pickaxe reserves its smelting fuel");
        // If ingots are already smelted, no extra smelting fuel is reserved.
        tight.setStack(7, new ItemStack(Items.IRON_INGOT, 3));
        assertEquals(1, supply(tight).charcoal(dig, 48, ironPick));
    }
}
