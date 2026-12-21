package io.gameharness.survival;

import static io.gameharness.survival.EndermanHunt.Act.*;
import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class EndermanHuntTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos feet = new BlockPos(-8, 63, 27);
    private final Map<BlockPos, BlockState> seen = new HashMap<>();
    private final EndermanHunt hunt = new EndermanHunt();
    private final EndermanHunt.Gear axe = new EndermanHunt.Gear(18, 19, 0, 8.3, false);
    private final EndermanHunt.Gear shield = new EndermanHunt.Gear(18, 19, 0, 8.3, true);

    private EndermanHunt.Stance pad(boolean roof) {
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
            var cell = feet.add(x, 0, z);
            seen.put(cell.down(), Blocks.WARPED_NYLIUM.getDefaultState());
            seen.put(cell, Blocks.AIR.getDefaultState());
            seen.put(cell.up(), Blocks.AIR.getDefaultState());
            seen.put(cell.up(2), (roof ? Blocks.NETHERRACK : Blocks.AIR).getDefaultState());
        }
        return assess();
    }

    private EndermanHunt.Stance assess() {
        return EndermanHunt.stance(feet, seen::get, p -> false);
    }

    @Test void onlyAnExplicitModelHuntMayChallengeANeutralMob() {
        for (var order : List.of(
                new TaskRunner.Task("local", HUNT_ENTITY, "enderman", 1, null, true, "local"),
                new TaskRunner.Task("ranged", ENGAGE, "enderman", 1, null, true, "model"),
                new TaskRunner.Task("pickup", COLLECT_DROPS, "ender_pearl", 1, null, true, "model"),
                new TaskRunner.Task("other", HUNT_ENTITY, "blaze", 1, null, true, "model"))) {
            assertNull(new LootOrder(order, item -> 0, 1).enderman);
        }
        assertFalse(EndermanHunt.ordered(null));
    }

    @Test void theHeadOrderKeepsCoverThroughTeleportAndSettlesOnlyRealInventoryGains() {
        var gui = new GuiHands(null);
        var reflex = new SurvivalReflexes(null, null, null, gui, null);
        var runner = new TaskRunner(null, null, null, new Pathfinder(), new RouteExecutor(null, null, null),
            gui, reflex, null, null, null, "custom");
        var work = new TaskRunner.Task("first", HUNT_ENTITY, "minecraft:enderman", 2, null, true, "model");
        var next = new TaskRunner.Task("next", HUNT_ENTITY, "enderman", 1, null, true, "model");
        assertTrue(runner.applyModelPlan(List.of(work, next), false, true, null, 0, 10, Set.of()).accepted());
        assertFalse(runner.settleLoot(work, item -> 3, 10));
        assertSame(work, runner.beforeReflexes(11));
        var active = reflex.enderman;
        assertNotNull(active);
        active.sight(3, false, 11);
        active.struck(3);
        assertTrue(active.waiting(12));
        var sheltered = pad(true);
        assertTrue(active.guard(3, 13, true, sheltered));
        assertFalse(active.guard(4, 13, true, sheltered));
        assertFalse(active.guard(3, 13, true, pad(false)));
        assertSame(work, runner.beforeReflexes(36));
        assertSame(active, reflex.enderman);
        assertFalse(runner.settleLoot(work, item -> item == Items.ENDER_EYE ? 8 : 3, 36));
        active.sight(3, true, 37);
        assertEquals(HOLD, active.choose(38, axe, sheltered, 0, true, false, 12, true, true));
        assertEquals(HIT, active.choose(39, axe, sheltered, 0, true, true, 2, false, true));
        assertFalse(runner.settleLoot(work, item -> 4, 40));
        assertFalse(runner.settleLoot(work, item -> 4, 42));
        assertTrue(runner.recentReceipts().isEmpty());
        assertTrue(runner.settleLoot(work, item -> 5, 50));
        assertEquals("gained 2 ender_pearl of 2 requested", runner.recentReceipts().getFirst().detail());
        assertFalse(runner.settleLoot(next, item -> 5, 51));
        assertSame(next, runner.beforeReflexes(51));
        assertNotSame(active, reflex.enderman);
        assertFalse(reflex.enderman.guard(3, 51, false, sheltered));
        runner.resetForLife();
        assertNull(reflex.enderman);
    }

    @Test void aGazeNeedsASeparateVisibleFaceAndThePlayerMustLeaveItWhenAngerStarts() {
        var here = Vec3d.ZERO;
        var eyes = new Vec3d(9, .94, 0);
        assertTrue(EndermanHunt.sameGaze(here, eyes, new Vec3d(10, .94, .55)));
        assertFalse(EndermanHunt.sameGaze(here, eyes, new Vec3d(10, .94, 2.5)));
        var roof = pad(true);
        assertEquals(CENTER, hunt.choose(5, axe, roof, 0, false, false, 9, true, false));
        assertEquals(LOOK, hunt.choose(6, axe, roof, 0, true, false, 9, true, false));
        assertEquals(STOP, hunt.choose(7, axe, roof, 0, true, false, 9, false, false));
        hunt.sight(123, true, 8);
        assertEquals(HOLD, hunt.choose(8, axe, roof, 0, true, false, 8, true, true));
        assertEquals(HIT, hunt.choose(9, axe, roof, 0, true, true, 2.5, false, true));
        assertTrue(hunt.waiting(31));
        assertFalse(hunt.waiting(60));
        hunt.sight(123, false, 61);
        assertFalse(hunt.waiting(62));
    }

    @Test void missingHeadroomOrALowerFloorDefeatsTheRoofButASolidSideWallWorks() {
        assertTrue(pad(true).roof());
        var corner = feet.east().north();
        seen.remove(corner.down());
        assertFalse(assess().level());
        seen.put(corner.down(), Blocks.LAVA.getDefaultState());
        assertFalse(assess().level());
        seen.put(corner.down(), Blocks.AIR.getDefaultState());
        assertFalse(assess().level());
        seen.put(corner.up(), Blocks.WARPED_STEM.getDefaultState());
        assertTrue(assess().roof());
        seen.put(feet.up(), Blocks.STONE.getDefaultState());
        assertFalse(assess().level());
        pad(false);
        seen.put(feet.up(2), Blocks.STONE.getDefaultState());
        assertFalse(assess().roof());
        assertFalse(EndermanHunt.centered(Vec3d.ofBottomCenter(feet).add(.43, 0, 0)));
        assertTrue(EndermanHunt.centered(Vec3d.ofBottomCenter(feet).add(.14, 0, -.07)));
    }

    @Test void extendAReachableLipOnlyWithDisposableSurplusAndConfirmTheResultBeforeDrawing() {
        pad(true);
        var rim = feet.north().up(2);
        seen.put(rim, Blocks.AIR.getDefaultState());
        seen.put(feet.up(2), Blocks.AIR.getDefaultState());
        var blocked = EndermanHunt.stance(feet, seen::get, p -> !p.equals(rim));
        assertNull(blocked.panel());
        var build = EndermanHunt.stance(feet, seen::get, p -> true);
        assertEquals(rim, build.panel());
        assertEquals(STOP, hunt.choose(10, axe, build, 5, true, false, 7, true, false));
        assertEquals(PATCH, hunt.choose(11, axe, build, 6, true, false, 7, true, false));
        assertEquals(STOP, hunt.choose(40, axe, build, 6, true, false, 7, true, false));
        seen.put(rim, Blocks.COBBLESTONE.getDefaultState());
        assertEquals(PATCH, hunt.choose(42, axe, EndermanHunt.stance(feet, seen::get, p -> true),
            5, true, false, 7, true, false));
        seen.put(feet.up(2), Blocks.NETHERRACK.getDefaultState());
        assertEquals(LOOK, hunt.choose(45, axe, assess(), 4, true, false, 7, true, false));
        assertTrue(EndermanHunt.disposable(new ItemStack(Items.NETHERRACK)));
        for (var item : List.of(Items.GRAVEL, Items.OAK_PLANKS, Items.OBSIDIAN, Items.IRON_BLOCK, Items.WATER_BUCKET))
            assertFalse(EndermanHunt.disposable(new ItemStack(item)));
    }

    @Test void ordinaryGroundNeedsProtectionAndASafeApproach() {
        var open = pad(false);
        assertEquals(APPROACH, hunt.choose(4, shield, open, 0, true, false, 23, true, false));
        assertEquals(LOOK, hunt.choose(5, shield, open, 0, true, false, 10, true, false));
        assertEquals(STOP, hunt.choose(6, axe, open, 0, true, true, 2, true, false));
        assertEquals(HIT, hunt.choose(7, shield, open, 0, true, true, 2, false, false));
        seen.put(feet.south().down(), Blocks.MAGMA_BLOCK.getDefaultState());
        assertEquals(STOP, hunt.choose(8, shield, assess(), 0, true, true, 2, true, false));
        for (var gear : List.of(new EndermanHunt.Gear(10, 20, 20, 9, true),
                new EndermanHunt.Gear(20, 20, 20, 4, true), new EndermanHunt.Gear(20, 5, 20, 9, true)))
            assertEquals(STOP, hunt.choose(9, gear, pad(true), 0, true, false, 10, true, false));
    }

    @Test void approachKeepsMovingUntilThereIsAReasonToSettleAtAnActualStance() {
        var open = pad(false);
        assertEquals(APPROACH, hunt.choose(5, axe, open, 0, false, false, 12, true, false));
        assertEquals(APPROACH, hunt.choose(6, shield, open, 0, false, false, 6, false, false));
        assertEquals(CENTER, hunt.choose(7, shield, open, 0, false, false, 6, true, false));
        pad(true);
        assertEquals(feet, EndermanHunt.nearby(feet.east(), seen::get));
        seen.remove(feet.west().down());
        assertNull(EndermanHunt.nearby(feet.east(), seen::get));
        seen.put(feet.west().down(), Blocks.NETHERRACK.getDefaultState());
        seen.put(feet.up(), Blocks.CACTUS.getDefaultState());
        assertNull(EndermanHunt.nearby(feet.east(), seen::get));
    }

    @Test void aLostSightLineOnlyPermitsTheAlreadyStartedPlacement() {
        pad(true);
        var rim = feet.north().up(2);
        seen.put(rim, Blocks.AIR.getDefaultState());
        var first = EndermanHunt.stance(feet, seen::get, p -> true);
        hunt.sight(3, false, 1);
        assertEquals(PATCH, hunt.choose(1, axe, first, 5, true, false, 10, true, false));
        assertTrue(hunt.finishPanel(20, first, 5));
        assertTrue(hunt.waiting(20));
        assertFalse(hunt.guard(3, 21, true, new EndermanHunt.Stance(true, 0, null)));
        assertFalse(hunt.finishPanel(20, first, 4));
        seen.put(rim, Blocks.NETHERRACK.getDefaultState());
        assertFalse(hunt.finishPanel(21, assess(), 5));
        seen.put(feet.up(2), Blocks.AIR.getDefaultState());
        assertFalse(hunt.finishPanel(22, EndermanHunt.stance(feet, seen::get, p -> true), 5));
        assertFalse(hunt.finishPanel(32, first, 5));
        hunt.sight(5, false, 33);
        assertFalse(hunt.waiting(33));
    }

    @Test void theRoofBudgetCountsOnlyReachableDisposableStacksAndKeepsTheCheaperHotbarSlot() {
        var inventory = new net.minecraft.inventory.SimpleInventory(41);
        inventory.setStack(1, new ItemStack(Items.COBBLESTONE, 6));
        inventory.setStack(4, new ItemStack(Items.NETHERRACK, 3));
        inventory.setStack(10, new ItemStack(Items.DIRT, 7));
        inventory.setStack(20, new ItemStack(Items.OBSIDIAN, 8));
        inventory.setStack(40, new ItemStack(Items.DIRT, 3));
        assertEquals(new EndermanHunt.Supply(4, 16), EndermanHunt.supply(inventory));
        inventory.removeStack(1);
        inventory.removeStack(4);
        assertEquals(new EndermanHunt.Supply(-1, 7), EndermanHunt.supply(inventory));
    }

    @Test void nearBrokenGearCannotAuthorizeAnOpenChallenge() {
        var gear = new net.minecraft.inventory.SimpleInventory(36);
        var weapon = new ItemStack(Items.STONE_AXE);
        var shield = new ItemStack(Items.SHIELD);
        gear.setStack(2, weapon);
        assertTrue(EndermanHunt.gear(gear, 19, 20, 0, shield, true).exposed());
        assertFalse(EndermanHunt.gear(gear, 19, 20, 0, shield, false).exposed());
        shield.setDamage(shield.getMaxDamage() - 3);
        assertFalse(EndermanHunt.gear(gear, 19, 20, 0, shield, true).exposed());
        weapon.setDamage(weapon.getMaxDamage() - 1);
        assertFalse(EndermanHunt.gear(gear, 19, 20, 15, shield, true).ready());
        gear.setStack(8, new ItemStack(Items.IRON_SWORD));
        assertTrue(EndermanHunt.gear(gear, 19, 20, 15, shield, true).exposed());
    }
}
