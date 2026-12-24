package io.gameharness.survival;

import static io.gameharness.survival.HarvestPickup.Result.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class HarvestPickupTest {
    private static final TaskRunner.Task SEARCH = new TaskRunner.Task("food", TaskRunner.TaskKind.GATHER_FOOD,
        "food", 12, null, true, "model");
    private static final BlockPos PLANT = BlockPos.ORIGIN;
    private static final Vec3d DROP = Vec3d.ofBottomCenter(PLANT);
    private static final Box STACK = Box.of(DROP.add(0, .125, 0), .25, .25, .25);
    private static final Vec3d START = DROP.add(4, 0, 2);

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void collectingALogDoesNotReportABlockedExpedition() throws ReflectiveOperationException {
        var wood = new TaskRunner.Task("trees", TaskRunner.TaskKind.GATHER_WOOD, "logs", 8, null, true, "model");
        var gui = new GuiHands(null);
        var actor = new TaskRunner(null, null, null, new Pathfinder(), new RouteExecutor(null, null, null),
            gui, new SurvivalReflexes(null, null, null, gui, null), null, null, null, "custom");
        var active = TaskRunner.class.getDeclaredField("active");
        var trip = TaskRunner.class.getDeclaredField("expedition");
        var pickup = TaskRunner.class.getDeclaredField("harvestPickup");
        active.setAccessible(true);
        trip.setAccessible(true);
        pickup.setAccessible(true);
        active.set(actor, wood);
        var search = (ResourceExpedition) trip.get(actor);
        search.request(wood, START);
        search.observe(START, "forest");
        assertEquals("blocked", actor.resourceExpedition().phase());
        pickup.set(actor, new HarvestPickup(wood, PLANT, Items.BIRCH_LOG, 3, 80, true));
        assertEquals("paused", actor.resourceExpedition().phase());
        pickup.set(actor, null);
        search.choose(0);
        assertEquals("searching", actor.resourceExpedition().phase());
    }

    private static Box body(Vec3d at) { return Box.of(at.add(0, .9, 0), .6, 1.8, .6); }

    private static HarvestPickup berries() {
        return new HarvestPickup(SEARCH, PLANT, Items.SWEET_BERRIES, 0, 100, false);
    }

    private static void tread(Perception sight, BlockPos p) {
        sight.recordObserved(p.down(), Blocks.GRASS_BLOCK.getDefaultState(), false);
        sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
    }

    @Test void sixTicksOutOfSightDoNotLoseAReachableMealBesideThorns() {
        var pickup = berries();
        assertTrue(pickup.observe(Items.SWEET_BERRIES, 8, DROP, STACK, 102));
        assertEquals(APPROACH, pickup.update(SEARCH, 0, START, body(START), 108, true));
        var sight = new Perception(null, false);
        tread(sight, PLANT);
        sight.recordObserved(PLANT, Blocks.SWEET_BERRY_BUSH.getDefaultState(), false);
        // The closest side is valid ground but cut off from the player.
        tread(sight, PLANT.east());
        var edge = PLANT.south();
        tread(sight, edge);
        for (int i = 0; i <= 4; i++) tread(sight, PLANT.south(2).east(i));
        var goal = pickup.contact(START, body(START), p -> Pathfinder.dry(sight.getObserved(p)));
        assertFalse(goal.isSatisfied(0, 0, 0));
        var walk = new Pathfinder().search(sight, null, BlockPos.ofFloored(START), goal, HarvestPickup.WALK);
        assertTrue(walk.complete());
        assertEquals(edge, walk.bestNode());
        assertTrue(walk.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()
            && !s.to().equals(PLANT)));
        var feet = Vec3d.ofBottomCenter(edge);
        assertEquals(WAIT, pickup.update(SEARCH, 0, feet, body(feet), 122, true));
        assertEquals(0, pickup.gained());
        assertEquals(GAINED, pickup.update(SEARCH, 2, feet, body(feet), 124, true));
        assertEquals(2, pickup.gained());
    }

    @Test void theWrongSnackAndADistantGainCannotPayTheHarvest() {
        var pickup = berries();
        var pack = new SimpleInventory(41);
        pack.setStack(0, new ItemStack(Items.GLOW_BERRIES));
        assertFalse(pickup.observe(Items.GLOW_BERRIES, 2, DROP, STACK, 102));
        assertFalse(pickup.observe(Items.SWEET_BERRIES, 3, START, STACK, 103));
        assertEquals(APPROACH, pickup.update(SEARCH, pack.count(pickup.item), START, body(START), 104, true));
        pack.setStack(1, new ItemStack(Items.SWEET_BERRIES));
        assertEquals(APPROACH, pickup.update(SEARCH, pack.count(pickup.item), START, body(START), 105, true));
        var near = DROP.add(1, 0, 0);
        assertEquals(WAIT, pickup.update(SEARCH, pack.count(pickup.item), near, body(near), 112, true));
        assertEquals(EXPIRED, pickup.update(SEARCH, 1, near, body(near), 134, true));
        assertEquals(0, pickup.gained());
    }

    @Test void dangerAndPlanReplacementReleaseImmediatelyAndNewIdsCannotRenewTheBudget() {
        assertEquals(RELEASE, berries().update(SEARCH, 0, START, body(START), 102, false));
        var replacement = new TaskRunner.Task("next", TaskRunner.TaskKind.NAVIGATE, "camp", 2, PLANT, true, "model");
        assertEquals(RELEASE, berries().update(replacement, 0, START, body(START), 102, true));
        var pickup = berries();
        for (int t = 102; t < 176; t += 6) {
            assertTrue(pickup.observe(Items.SWEET_BERRIES, t, DROP, STACK, t));
        }
        assertEquals(EXPIRED, pickup.update(SEARCH, 0, START, body(START), 176, true));
        assertEquals(0, pickup.gained());
    }

    @Test void unsupportedAndFloodedApproachesAreBoundedRefusals() {
        var pickup = berries();
        var sight = new Perception(null, false);
        var feet = BlockPos.ofFloored(START);
        tread(sight, feet);
        tread(sight, feet.north());
        sight.recordObserved(feet.north().down(), Blocks.LAVA.getDefaultState(), false);
        tread(sight, feet.west());
        sight.recordObserved(feet.west(), Blocks.WATER.getDefaultState(), false);
        var goal = pickup.contact(START, body(START), p -> true);
        assertTrue(new Pathfinder().search(sight, null, feet, goal, HarvestPickup.WALK).isEmpty());
        for (int i = 0; i < 4; i++) pickup.routeFailed();
        assertEquals(EXPIRED, pickup.update(SEARCH, 0, START, body(START), 123, true));
    }

    @Test void aCropSwingNeedsTheMatchingVanillaBreakBeforeRecovery() {
        var carrots = Blocks.CARROTS.getDefaultState();
        var crop = new HarvestPickup(SEARCH, PLANT, HarvestPickup.produce(carrots), 0, 10, true);
        assertFalse(crop.confirmed(PLANT, 10, carrots));
        assertFalse(crop.confirmed(PLANT.east(), 11, carrots));
        assertFalse(crop.confirmed(PLANT, 11, Blocks.POTATOES.getDefaultState()));
        assertTrue(crop.confirmed(PLANT, 11, carrots));
        assertEquals(Items.CARROT, crop.item);
        assertEquals(Items.MELON_SLICE, HarvestPickup.produce(Blocks.MELON.getDefaultState()));
        assertEquals(Items.HAY_BLOCK, HarvestPickup.produce(Blocks.HAY_BLOCK.getDefaultState()));
        assertTrue(Perception.ripeForage(Blocks.HAY_BLOCK.getDefaultState()));
        assertNull(HarvestPickup.produce(Blocks.STONE.getDefaultState()));
    }

    @Test void fallingOverheadLogNeverTracksMidAirItemCoordinatesOrStallsAtGroundLevel() {
        var wood = new TaskRunner.Task("trees", TaskRunner.TaskKind.GATHER_WOOD, "logs", 3, null, true, "model");
        var overhead = new BlockPos(4, 67, -2);
        var pickup = new HarvestPickup(wood, overhead, Items.JUNGLE_LOG, 2, 100, false);
        // Simulate a falling log dropping through mid-air across several ticks.
        Vec3d first = null;
        for (int t = 101; t <= 112; t++) {
            double y = 67.2 - 0.35 * (t - 100);
            Vec3d falling = new Vec3d(4.4 + 0.05 * (t - 100), y, -1.7);
            assertTrue(pickup.observe(Items.JUNGLE_LOG, 55, falling, Box.of(falling, .25, .25, .25), t, false, false));
            Vec3d view = pickup.watchFall(t, 64.0);
            assertNotNull(view);
            if (first == null) first = view;
            // Must stay anchored to ONE static landing spot, never tracking the airborne item!
            assertEquals(first, view, "watchFall must not aimbot-track airborne coordinates at tick " + t);
            assertEquals(64.35, view.y, 1e-6);
        }
        // Must expire promptly after bounded fall time rather than stalling for 2+ seconds.
        assertNull(pickup.watchFall(120, 64.0));
        // A ground-level cut never stalls for seconds either.
        var ground = new HarvestPickup(wood, new BlockPos(4, 64, -2), Items.JUNGLE_LOG, 2, 200, false);
        assertNull(ground.watchFall(207, 64.0));
        // Once landed, watchFall ends immediately.
        assertTrue(pickup.observe(Items.JUNGLE_LOG, 55, new Vec3d(4.5, 64.0, -1.5),
            Box.of(new Vec3d(4.5, 64.125, -1.5), .25, .25, .25), 110, true, false));
        assertNull(pickup.watchFall(110, 64.0));
    }
}
