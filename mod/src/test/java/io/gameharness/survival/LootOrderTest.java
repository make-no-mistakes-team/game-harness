package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class LootOrderTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final Map<Item, Integer> inventory = new HashMap<>();
    private final GuiHands gui = new GuiHands(null);
    private final TaskRunner runner = new TaskRunner(null, null, null, new Pathfinder(),
        new RouteExecutor(null, null, null), gui, new SurvivalReflexes(null, null, null, gui, null),
        null, null, null, "custom");

    private int count(Item item) { return inventory.getOrDefault(item, 0); }

    private static Task order(String id, TaskKind kind, String target, int count) {
        return new Task(id, kind, target, count, null, true, "model");
    }

    private void queue(Task... tasks) {
        assertTrue(runner.applyModelPlan(List.of(tasks), false, true, null, 0, 10, Set.of()).accepted());
    }

    @Test void aLostBlazeAllowsOneStationaryLookEvenAfterMovementExpired() {
        var work = new LootOrder(order("hunt", HUNT_ENTITY, "blaze", 1), this::count, 1);
        var visible = new CombatPlanner.ThreatInfo(7, CombatPlanner.ThreatKind.BLAZE,
            11, 2, 0, 0, 0, 0, 11.2, 0, false, false, false, 0);
        work.blaze.rememberBearing(List.of(visible), 100);
        assertNull(TaskRunner.guardedLook(work, Vec3d.ZERO, 101, false, true, List.of(visible)));
        assertNull(TaskRunner.guardedLook(work, Vec3d.ZERO, 102, true, true, List.of()));
        assertNull(TaskRunner.guardedLook(work, Vec3d.ZERO, 103, false, false, List.of()));
        assertNotNull(TaskRunner.guardedLook(work, Vec3d.ZERO, 120, false, true, List.of()));
        assertNotNull(TaskRunner.guardedLook(work, Vec3d.ZERO, 135, false, true, List.of()));
        assertNull(TaskRunner.guardedLook(work, Vec3d.ZERO, 136, false, true, List.of()));
        assertFalse(work.pursuit.tracking());
        work.blaze.rememberBearing(List.of(visible), 140);
        work.sight(Items.BLAZE_ROD, 10, new Vec3d(2, 0, 1), 141, this::count);
        work.defense(142);
        assertNull(TaskRunner.guardedLook(work, Vec3d.ZERO, 143, false, true, List.of()));
    }

    @Test void keepingAnAirborneActionDoesNotAuthorizeAnotherOffensiveShot() throws ReflectiveOperationException {
        var hunt = order("hunt", HUNT_ENTITY, "blaze", 2);
        var current = TaskRunner.class.getDeclaredField("active");
        var changing = TaskRunner.class.getDeclaredField("changingPlan");
        current.setAccessible(true);
        changing.setAccessible(true);
        current.set(runner, hunt);
        assertTrue(BlazeVolley.hunting(runner.beforeReflexes(11)));
        changing.setBoolean(runner, true);
        assertSame(hunt, runner.activeTask(), "physical landing still pending");
        assertNull(runner.beforeReflexes(12));
        assertFalse(BlazeVolley.hunting(runner.beforeReflexes(13)));
    }

    @Test void defenseCanSettleOnlyTheAuthorizedHeadEvenBeforeForegroundDispatch() {
        var hunt = order("hunt", HUNT_ENTITY, "minecraft:blaze", 2);
        var next = order("next", COLLECT_DROPS, "blaze_rod", 1);
        inventory.put(Items.BLAZE_ROD, 4);
        queue(hunt, next);
        assertFalse(runner.settleLoot(hunt, this::count, 11));
        assertNull(runner.activeTask());
        inventory.put(Items.BLAZE_POWDER, 5);
        assertFalse(runner.settleLoot(hunt, this::count, 12));
        inventory.put(Items.BLAZE_ROD, 5);
        assertFalse(runner.settleLoot(hunt, this::count, 30));
        assertFalse(runner.settleLoot(next, this::count, 31));
        assertTrue(runner.recentReceipts().isEmpty());
        inventory.put(Items.BLAZE_ROD, 6);
        assertTrue(runner.settleLoot(hunt, this::count, 60));
        var receipt = runner.recentReceipts().getFirst();
        assertEquals("completed", receipt.outcome());
        assertEquals("hunt", receipt.id());
        assertEquals("gained 2 blaze_rod of 2 requested", receipt.detail());
        assertSame(next, runner.combatOrder());
        assertFalse(runner.settleLoot(hunt, this::count, 61));
        assertFalse(runner.settleLoot(next, this::count, 61));
        inventory.put(Items.BLAZE_ROD, 7);
        assertTrue(runner.settleLoot(next, this::count, 62));
        assertEquals(2, runner.executionReceipts().size());
    }

    @Test void aWoundedOrVanishedEndermanAndUnrelatedLootEarnNoPearls() {
        var order = order("hunt", HUNT_ENTITY, "enderman", 1);
        var loot = new LootOrder(order, this::count, 10);
        var pursuit = loot.pursuit;
        pursuit.sight(5, Vec3d.ZERO, 12, false);
        pursuit.contact(13);
        pursuit.observeHealth(2, 14);
        assertFalse(pursuit.accepts(9, 15));
        assertFalse(loot.acquired(this::count, 14));
        assertTrue(pursuit.committed(22));
        assertFalse(pursuit.committed(42));
        pursuit.retire(42);
        assertTrue(pursuit.accepts(9, 43));
        inventory.put(Items.ENDER_EYE, 3);
        loot.sight(Items.ENDER_EYE, 74, Vec3d.ZERO, 44, this::count);
        assertNull(loot.recent(44));
        assertFalse(loot.acquired(this::count, 44));
        assertEquals("gained 0 ender_pearl of 1 requested", loot.report());
        inventory.put(Items.ENDER_PEARL, 1);
        assertTrue(loot.acquired(this::count, 47));
    }

    @Test void losingADropOrMergingItsStackDoesNotResetTheInventoryBaseline() {
        var order = order("hunt", HUNT_ENTITY, "cave_spider", 3);
        inventory.put(Items.STRING, 4);
        var loot = new LootOrder(order, this::count, 10);
        loot.sight(Items.STRING, 1, Vec3d.ZERO, 20, this::count);
        assertEquals(1, loot.recent(33).id());
        inventory.put(Items.SPIDER_EYE, 3);
        assertFalse(loot.acquired(this::count, 33));
        inventory.put(Items.STRING, 6);
        assertFalse(loot.acquired(this::count, 34));
        assertNull(loot.recent(34));
        inventory.put(Items.STRING, 0);
        assertFalse(loot.acquired(this::count, 35));
        inventory.put(Items.STRING, 6);
        assertFalse(loot.acquired(this::count, 36));
        loot.sight(Items.STRING, 2, Vec3d.ZERO, 48, this::count);
        loot.sight(Items.STRING, 4, new Vec3d(1, 0, 0), 52, this::count);
        assertEquals(4, loot.recent(68).id());
        assertNull(loot.recent(90));
        assertFalse(loot.acquired(this::count, 90));
        inventory.put(Items.STRING, 7);
        assertTrue(loot.acquired(this::count, 91));
    }

    @Test void exactAndGenericOrdersHaveDifferentQuotasAndUnknownItemsCannotFallBackToAny() {
        var exact = order("arrows", COLLECT_DROPS, "minecraft:arrow", 4);
        var loot = new LootOrder(exact, this::count, 5);
        assertTrue(loot.checking(20));
        assertFalse(loot.checking(35));
        loot.sight(Items.BOW, 3, Vec3d.ZERO, 36, this::count);
        inventory.put(Items.BOW, 1);
        inventory.put(Items.ARROW, 3);
        assertFalse(loot.acquired(this::count, 37));
        inventory.put(Items.ARROW, 4);
        assertTrue(loot.acquired(this::count, 38));
        var any = new LootOrder(order("any", COLLECT_DROPS, "drops", 4), this::count, 39);
        any.sight(Items.BOW, 6, Vec3d.ZERO, 40, this::count);
        assertFalse(any.acquired(this::count, 40));
        inventory.put(Items.BOW, 2);
        assertTrue(any.acquired(this::count, 41));
        var unknown = new LootOrder(order("bad", COLLECT_DROPS, "unknown_thing", 1), this::count, 41);
        assertSame(Items.AIR, unknown.item());
        unknown.sight(Items.BOW, 7, Vec3d.ZERO, 42, this::count);
        inventory.put(Items.BOW, 3);
        assertFalse(unknown.acquired(this::count, 43));
    }

    @Test void onlyAnExactOrderCarriesItsBaselineThroughRevisionsAndNeverThroughDeath() {
        var first = order("first", HUNT_ENTITY, "spider", 3);
        queue(first);
        assertFalse(runner.settleLoot(first, this::count, 11));
        inventory.put(Items.STRING, 2);
        var same = order("revision", HUNT_ENTITY, "spider", 3);
        assertTrue(runner.applyModelPlan(List.of(same), true, true, null, 11, 12, Set.of("first")).accepted());
        assertSame(first, runner.combatOrder());
        assertFalse(runner.settleLoot(first, this::count, 12));
        var different = order("changed", HUNT_ENTITY, "cave_spider", 1);
        assertTrue(runner.applyModelPlan(List.of(different), true, true, null, 12, 13,
            Set.of("first", "revision")).accepted());
        assertFalse(runner.settleLoot(first, this::count, 13));
        assertFalse(runner.settleLoot(different, this::count, 13));
        runner.resetForLife();
        inventory.put(Items.STRING, 3);
        assertFalse(runner.settleLoot(different, this::count, 14));
        queue(different);
        assertFalse(runner.settleLoot(different, this::count, 15));
        assertTrue(runner.recentReceipts().isEmpty());
    }

    @Test void ammunitionComesFromTheRequestedDropAndMeatStillUsesTheFoodController() {
        for (String species : List.of("skeleton", "stray", "bogged")) {
            assertSame(Items.ARROW, LootOrder.material(species));
        }
        assertFalse(LootOrder.applies(order("meal", HUNT_ENTITY, "minecraft:chicken", 1)));
        assertSame(Items.FEATHER, TaskRunner.requestedDrop(order("fletching", COLLECT_DROPS, "feather", 1)));
        var unmapped = new LootOrder(order("mob", HUNT_ENTITY, "hoglin", 1), this::count, 0);
        inventory.put(Items.ROTTEN_FLESH, 2);
        assertFalse(unmapped.acquired(this::count, 40));
        assertEquals("observed 0 hoglin deaths after melee", unmapped.report());
    }

    @Test void onlyAnObservedDeathOfTheActualMeleeTargetCanCompleteAnUnmappedHunt() {
        var loot = new LootOrder(order("hunt", HUNT_ENTITY, "hoglin", 2), this::count, 0);
        loot.pursuit.sight(3, Vec3d.ZERO, 3, false);
        loot.attacked(5, 3);
        loot.observeDeath(4, id -> fail("the reflex struck a different mob"));
        loot.attacked(3, 5);
        loot.observeDeath(6, id -> false);
        loot.observeDeath(22, id -> fail("late death"));
        assertFalse(loot.acquired(this::count, 22));
        loot.pursuit.sight(3, Vec3d.ZERO, 23, false);
        loot.attacked(3, 24);
        loot.observeDeath(28, id -> id == 3);
        loot.observeDeath(29, id -> fail("one death cannot count twice"));
        assertFalse(loot.acquired(this::count, 29));
        loot.pursuit.sight(6, Vec3d.ZERO, 31, false);
        loot.attacked(6, 32);
        loot.observeDeath(35, id -> id == 6);
        assertTrue(loot.acquired(this::count, 35));
        var rods = new LootOrder(order("hunt", HUNT_ENTITY, "blaze", 1), this::count, 0);
        rods.pursuit.sight(8, Vec3d.ZERO, 7, false);
        rods.attacked(8, 8);
        rods.observeDeath(12, id -> true);
        assertFalse(rods.acquired(this::count, 13));
    }

    @Test void aVisibleStackDescribesItsItemAndPositionWithoutImplyingReachability() {
        var drop = StrategistBridge.describeDrop(new ItemStack(Items.ENDER_PEARL, 3),
            new Vec3d(-1.25, 68.3, 2.5), new Vec3d(-1.25, 68.3, 6.5));
        assertEquals("ender_pearl", drop.get("item").getAsString());
        assertEquals(3, drop.get("count").getAsInt());
        assertEquals(-2, drop.get("x").getAsInt());
        assertEquals(68, drop.get("y").getAsInt());
        assertEquals(2, drop.get("z").getAsInt());
        assertEquals(4, drop.get("distance").getAsDouble());
        assertFalse(drop.has("reachable"));
    }

    @Test void preparingWorkspaceKeepsBowMaterialsAndAmmunitionAfterTheOrderFinishes() {
        var slots = List.of(
            new InventoryTriage.SlotInfo(0, "string", 3, false, false, false),
            new InventoryTriage.SlotInfo(1, "arrow", 2, false, false, false),
            new InventoryTriage.SlotInfo(2, "feather", 1, false, false, false),
            new InventoryTriage.SlotInfo(3, "dirt", 3, false, false, false),
            new InventoryTriage.SlotInfo(4, "white_bed", 1, false, false, false));
        assertEquals(List.of(3), InventoryTriage.selectDiscardIndices(slots,
            new InventoryTriage.Stock("custom"), true, 4));
        assertFalse(InventoryTriage.isJunkItem(Items.FEATHER));
    }

    @Test void delayedOrdersMayCheckRecentBearingsButNotInventLootOrCarryOverAWorld() {
        var leads = new LootOrder.Leads();
        var hunt = new LootOrder(order("hunt", HUNT_ENTITY, "minecraft:blaze", 1), this::count, 25);
        var collect = new LootOrder(order("collect", COLLECT_DROPS, "blaze_rod", 1), this::count, 25);
        var mob = new Vec3d(7, 0, 4);
        var drop = new Vec3d(2, 0, 3);
        leads.mob("blaze", 1, mob, 10);
        leads.mob("blaze", 2, mob.add(1, 0, 0), 10);
        leads.drop(Items.BLAZE_POWDER, 9, drop, 15);
        assertEquals(mob.add(0, .6, 0), leads.bearing(hunt, Vec3d.ZERO, 25));
        assertNull(leads.bearing(collect, Vec3d.ZERO, 25));
        leads.drop(Items.BLAZE_ROD, 12, drop, 26);
        assertEquals(drop, leads.bearing(hunt, Vec3d.ZERO, 30));
        assertEquals(drop, leads.bearing(collect, Vec3d.ZERO, 30));
        assertNull(leads.bearing(collect, mob.add(40, 0, 0), 30));
        assertNull(leads.bearing(collect, Vec3d.ZERO, 88));
        assertNull(leads.bearing(hunt, Vec3d.ZERO, 101));
        assertFalse(hunt.pursuit.tracking());
        assertFalse(hunt.acquired(this::count, 102));
        leads.drop(Items.BLAZE_ROD, 12, drop, 102);
        leads.clear();
        assertNull(leads.bearing(collect, Vec3d.ZERO, 103));
    }

    @Test void anAnyOrderDoesNotReplaceItsPendingStackOrClaimTheNextOrdersGain() {
        var any = new LootOrder(order("any", COLLECT_DROPS, "drops", 2), this::count, 0);
        any.sight(Items.STRING, 4, Vec3d.ZERO, 3, this::count);
        any.sight(Items.DIAMOND, 5, Vec3d.ZERO, 8, this::count);
        assertSame(Items.STRING, any.item());
        assertEquals(4, any.recent(9).id());
        inventory.put(Items.DIAMOND, 1);
        assertFalse(any.acquired(this::count, 9));
        any.sight(Items.DIAMOND, 6, Vec3d.ZERO, 30, this::count);
        assertSame(Items.DIAMOND, any.item());
        assertFalse(any.acquired(this::count, 30));
        inventory.put(Items.DIAMOND, 2);
        assertTrue(any.acquired(this::count, 31));
    }

    @Test void aDelayedRepeatOfASettledPickupNeedsAReassessment() {
        var first = order("first", COLLECT_DROPS, "ender_pearl", 1);
        queue(first);
        assertFalse(runner.settleLoot(first, this::count, 11));
        inventory.put(Items.ENDER_PEARL, 1);
        assertTrue(runner.settleLoot(first, this::count, 25));
        var repeat = order("repeat", COLLECT_DROPS, "minecraft:ender_pearl", 1);
        var decision = runner.applyModelPlan(List.of(repeat), true, true, null, 12, 25, Set.of("first"));
        assertTrue(decision.accepted());
        assertEquals("blocked", decision.dispositions().getFirst().status());
        assertTrue(runner.queuedTasks().isEmpty());
        assertEquals(1, runner.executionReceipts().size());
    }

    @Test void theFirstSafeTickAfterASecondFightLooksBackEvenAfterBothShortClaimsExpire() {
        for (int gap : List.of(25, 40, 60)) {
            for (var order : List.of(order("hunt", HUNT_ENTITY, "blaze", 1),
                    order("pickup", COLLECT_DROPS, "ender_pearl", 1))) {
                inventory.clear();
                var loot = new LootOrder(order, this::count, 1);
                var rodOrPearl = loot.item();
                var drop = new Vec3d(3, 0, 4);
                if (order.kind() == HUNT_ENTITY) loot.seeQuarry(1, new Vec3d(4, 0, 1), 36);
                loot.sight(rodOrPearl, 2, drop, 40, this::count);
                for (int tick = 41; tick < 40 + gap; tick++) {
                    loot.defense(tick);
                    loot.sight(Items.BLAZE_POWDER, 9, new Vec3d(-1, 0, -1), tick, this::count);
                    assertFalse(loot.acquired(this::count, tick));
                }
                int safe = 40 + gap;
                assertFalse(loot.pursuit.committed(safe));
                assertNull(loot.recent(safe));
                assertEquals(drop, loot.lookAfterDefense(Vec3d.ZERO, safe));
                assertEquals(drop, loot.lookAfterDefense(Vec3d.ZERO, safe + 12));
                assertNull(loot.recent(safe + 12), "a look cannot renew approach authority");
                loot.sight(rodOrPearl, 8, drop.add(.3, 0, 0), safe + 13, this::count);
                assertNull(loot.interruptedDrop());
                assertEquals(8, loot.recent(safe + 13).id());
                assertFalse(loot.acquired(this::count, safe + 13));
                inventory.put(rodOrPearl, 1);
                assertTrue(loot.acquired(this::count, safe + 14));
                assertNull(loot.interruptedDrop());
            }
        }
    }

    @Test void renewedDangerDoesNotRearmTheSameLookAndAVisibleStackMustMatch() {
        var loot = new LootOrder(order("hunt", HUNT_ENTITY, "enderman", 1), this::count, 5);
        var pearl = new Vec3d(2, 0, 0);
        loot.sight(Items.ENDER_EYE, 3, pearl, 10, this::count);
        loot.defense(20);
        assertNull(loot.lookAfterDefense(Vec3d.ZERO, 21));
        loot.sight(Items.ENDER_PEARL, 4, pearl, 25, this::count);
        assertNull(loot.lookAfterDefense(Vec3d.ZERO, 30), "a previous fight is unrelated");
        loot.defense(31);
        assertNotNull(loot.interruptedDrop(), "even a short interruption needs a new sighting before walking");
        assertEquals(pearl, loot.lookAfterDefense(Vec3d.ZERO, 32));
        loot.defense(40);
        loot.sight(Items.ENDER_EYE, 5, pearl, 45, this::count);
        assertEquals(pearl, loot.lookAfterDefense(Vec3d.ZERO, 47));
        assertNull(loot.lookAfterDefense(Vec3d.ZERO, 48));
        loot.defense(49);
        assertNull(loot.lookAfterDefense(Vec3d.ZERO, 50));
        assertFalse(loot.acquired(this::count, 51));
        loot.sight(Items.ENDER_PEARL, 6, pearl, 52, this::count);
        loot.defense(53);
        assertEquals(pearl, loot.lookAfterDefense(Vec3d.ZERO, 54), "a genuinely new sighting may be checked");
        loot.forgetDrop();
        assertNull(loot.lookAfterDefense(Vec3d.ZERO, 55));
    }

    @Test void aLostQuarryCanBeSeenAgainWithoutExtendingItsOriginalPursuit() {
        var loot = new LootOrder(order("hunt", HUNT_ENTITY, "enderman", 1), this::count, 1);
        var position = new Vec3d(-3, 0, 2);
        loot.seeQuarry(3, position, 2);
        loot.defense(51);
        assertFalse(loot.pursuit.committed(52));
        assertTrue(loot.checkingQuarry(52));
        assertEquals(position.add(0, .35, 0), loot.lookAfterDefense(Vec3d.ZERO, 52));
        assertTrue(loot.pursuit.accepts(3, 53));
        assertFalse(loot.pursuit.accepts(7, 53));
        loot.seeQuarry(3, position, 54);
        assertNull(loot.lookAfterDefense(Vec3d.ZERO, 55));
        assertTrue(loot.pursuit.committed(55));
        loot.seeQuarry(3, position, 170);
        loot.defense(180);
        assertNull(loot.lookAfterDefense(Vec3d.ZERO, 183));
        assertFalse(loot.acquired(this::count, 183));
    }

    @Test void staleDistantOrUnwitnessedCoordinatesCannotStartARecoveryLook() {
        var order = new Task("rod", COLLECT_DROPS, "blaze_rod", 1, net.minecraft.util.math.BlockPos.ORIGIN, true, "model");
        var loot = new LootOrder(order, this::count, 1);
        loot.defense(20);
        assertNull(loot.lookAfterDefense(Vec3d.ZERO, 21));
        loot.sight(Items.BLAZE_ROD, 4, Vec3d.ZERO, 24, this::count);
        loot.defense(50);
        assertNull(loot.lookAfterDefense(new Vec3d(19, 0, 0), 51));
        assertNull(loot.lookAfterDefense(Vec3d.ZERO, 85));
        var hunt = new LootOrder(order("mob", HUNT_ENTITY, "blaze", 1), this::count, 10);
        hunt.pursuit.check(new HuntPursuit.Lead(9, Vec3d.ZERO, 10, false), 12);
        hunt.defense(40);
        assertNull(hunt.lookAfterDefense(Vec3d.ZERO, 41));
        hunt.seeQuarry(9, Vec3d.ZERO, 42);
        hunt.defense(100);
        assertNull(hunt.lookAfterDefense(Vec3d.ZERO, 133));
    }
}
