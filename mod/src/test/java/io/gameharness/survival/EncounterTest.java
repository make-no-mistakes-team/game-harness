package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;
import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.block.Blocks;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class EncounterTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static final String TRAVEL = """
        [{"kind":"explore","target":"seek:ridge","count":180,"x":null,"y":null,"z":null,"dependsOnPrevious":false}]
        """;
    private static final String BLAZE = """
        {"job":"trip-1","target":"blaze","radius":16,"ticks":200,"arrows":4,"keepArrows":2}
        """;
    private static final String ENDERMAN = BLAZE.replace("blaze", "enderman").replace("\"arrows\":4", "\"arrows\":0");
    private static final String REVOKE = "{\"revoke\":true}";
    private static final String DIM = "minecraft:the_nether";
    private static final Vec3d HERE = new Vec3d(.5, 65, .5);
    private static final Encounter.Target FIRST = new Encounter.Target(12, "blaze", HERE.add(0, 0, 13), false, 20);

    private final GuiHands gui = new GuiHands(null);
    private final SurvivalReflexes reflex = new SurvivalReflexes(null, null, null, gui, null);
    private final TaskRunner actor = new TaskRunner(null, null, null, new Pathfinder(),
        new RouteExecutor(null, null, null), gui, reflex, null, null, null, "custom");
    private final Encounter scope = actor.encounters;
    private final AtomicInteger fired = new AtomicInteger();
    private int rods = 3, pearls = 1, arrows = 5;

    private int stock(Item item) {
        return item == Items.ARROW ? arrows : item == Items.BLAZE_ROD ? rods : item == Items.ENDER_PEARL ? pearls : 0;
    }

    private static StrategistBridge.IncomingPlan plan(String id, int basis, boolean replace, String tasks, String grant) {
        return StrategistBridge.parsePlan("""
            {"v":2,"run":"live","planId":"%s","basisLife":2,"basisVisit":4,"basisTick":%d,
             "basisDimension":"%s","basisWorkIds":["trip-1"],"replaceQueue":%s,
             "goalComplete":false,"tasks":%s,"encounter":%s}
            """.formatted(id, basis, DIM, replace, tasks, grant), "live");
    }

    private Task start(String grant) {
        var incoming = plan("trip", 10, false, TRAVEL, grant);
        assertEquals("", incoming.invalid());
        assertTrue(incoming.admit(actor, 2, DIM, 4, 11).accepted());
        return actor.queuedTasks().getFirst();
    }

    private Task see(Task parent, int tick, Encounter.Target target) {
        scope.observe(parent, tick, HERE, target, this::stock);
        return actor.beforeReflexes(tick);
    }

    private boolean shoot(Task work, int target, int tick, boolean line) {
        return RangedSkill.release(work, scope, target, tick, arrows, () -> line, fired::incrementAndGet);
    }

    private static ThreatInfo blaze(int id, int distance, boolean charging) {
        return new ThreatInfo(id, ThreatKind.BLAZE, .5, 65, distance + .5, 0, 0, 0,
            distance, 0, false, charging, false, 0);
    }

    private List<ThreatInfo> contacts(Task work, ThreatInfo... seen) {
        return SurvivalReflexes.combatContacts(List.of(seen), 0, 65, 0, false, false, 20,
            (x, y, z) -> y < 65 ? CellKind.SOLID : CellKind.PASSABLE, BlazeVolley.hunting(work),
            scope.owns(work) ? scope.entity() : -1);
    }

    @Test void sightingWithoutAGrantCannotPromoteADistantThreatOrInviteAnEnderman() {
        var travel = start("null");
        assertSame(travel, see(travel, 12, FIRST));
        assertNull(actor.encounterState(12));
        assertTrue(contacts(actor.combatOrder(), blaze(12, 13, false)).isEmpty());
        assertSame(travel, see(travel, 13, new Encounter.Target(14, "enderman", HERE, false, 40)));
        assertNull(reflex.enderman);
        var attacking = blaze(9, 15, true);
        assertEquals(List.of(attacking), contacts(actor.combatOrder(), attacking), "defense stays independent");
    }

    @Test void continuouslyVisibleQuarryBindsBeforeForegroundAndCannotReplaceItsParent() {
        var travel = start("null");
        assertSame(travel, see(travel, 12, FIRST));
        var grant = plan("permission", 12, false, "[]", BLAZE);
        assertFalse(grant.admit(actor, 3, DIM, 4, 13).accepted());
        assertFalse(grant.admit(actor, 2, DIM, 6, 13).accepted());
        assertTrue(grant.admit(actor, 2, DIM, 4, 13).accepted());
        scope.observe(travel, 13, HERE, FIRST, null);
        assertSame(travel, actor.beforeReflexes(13), "unknown stock cannot establish a baseline");
        rods = 4;
        var hunt = see(travel, 14, FIRST);
        assertTrue(BlazeVolley.hunting(hunt));
        assertSame(scope.claim(), actor.blazeWork());
        assertEquals(4, actor.encounterState(14).get("baseline").getAsInt());
        assertNull(actor.activeTask());
        assertEquals(List.of(travel), actor.queuedTasks());
        assertFalse(actor.settleLoot(hunt, item -> 7, 14), "the generic hunt cannot finish its parent");
        assertSame(hunt, see(travel, 15, FIRST));
        assertTrue(shoot(hunt, 12, 15, true));
        assertFalse(grant.admit(actor, 2, DIM, 4, 16).accepted(), "a delayed grant cannot restart a bound attempt");
        rods++;
        assertSame(travel, see(travel, 16, FIRST));
        assertFalse(shoot(hunt, 12, 16, true), "freeze offense at the first positive observation");
        assertTrue(actor.recentReceipts().isEmpty());
        rods--;
        assertSame(hunt, see(travel, 17, FIRST), "a transient gain is insufficient");
        rods++;
        see(travel, 18, FIRST);
        assertSame(travel, see(travel, 19, FIRST));
        assertEquals("completed", actor.recentReceipts().getFirst().outcome());
        assertEquals("permission-encounter", actor.recentReceipts().getFirst().id());
        assertEquals(List.of(travel), actor.queuedTasks());
        assertSame(travel, see(travel, 20, FIRST));
        assertEquals(1, fired.get());
        assertEquals(1, actor.recentReceipts().size());
        assertFalse(grant.admit(actor, 2, DIM, 4, 21).accepted());
    }

    @Test void primaryChangesWithoutInheritingTheShotAndAHiddenTargetCannotCommit() {
        var travel = start(BLAZE);
        var hunt = see(travel, 12, FIRST);
        var first = blaze(12, 13, false);
        var neighbor = blaze(31, 11, false);
        assertEquals(List.of(first), contacts(hunt, neighbor, first));
        var attacker = blaze(31, 11, true);
        assertEquals(List.of(attacker), contacts(hunt, attacker, first));
        assertFalse(shoot(hunt, 31, 12, true));
        assertFalse(shoot(hunt, 12, 12, false), "a new obstruction vetoes even a full draw");
        assertSame(travel, see(travel, 13, null));
        assertFalse(shoot(hunt, 12, 13, true));
        var replacement = new Encounter.Target(31, "blaze", HERE.add(0, 0, 11), false, 20);
        assertSame(travel, see(travel, 14, replacement));
        assertSame(hunt, see(travel, 15, FIRST));
        assertTrue(shoot(hunt, 12, 15, true));
        assertEquals(1, fired.get());
    }

    @Test void revocationMidDrawAndAReplacementCannotFireThePreviousBow() {
        var travel = start(BLAZE);
        var old = see(travel, 12, FIRST);
        assertTrue(scope.canShoot(old, 12, 12, arrows));
        assertTrue(plan("withdraw", 12, false, "[]", REVOKE).admit(actor, 2, DIM, 4, 13).accepted());
        assertNull(actor.blazeWork(), "withdrawal removes melee as well as ranged pursuit");
        assertFalse(shoot(old, 12, 12, true), "an earlier approval is not a release capability");
        assertSame(travel, see(travel, 13, FIRST));
        assertTrue(plan("again", 13, false, "[]", BLAZE).admit(actor, 2, DIM, 4, 14).accepted());
        var next = see(travel, 14, FIRST);
        assertNotSame(old, next);
        assertFalse(shoot(old, 12, 14, true));
        assertTrue(plan("other", 14, true, TRAVEL.replace("ridge", "south"), "null")
            .admit(actor, 2, DIM, 4, 15).accepted());
        assertFalse(shoot(next, 12, 14, true));
        assertEquals("other-1", actor.beforeReflexes(15).id());
        assertEquals(0, fired.get());
    }

    @Test void ammoFloorAndBudgetHoldEvenWhenDebitsAreLate() {
        var travel = start(BLAZE);
        var hunt = see(travel, 12, FIRST);
        for (int tick : List.of(12, 34, 56)) {
            see(travel, tick, FIRST);
            assertTrue(shoot(hunt, 12, tick, true));
        }
        see(travel, 78, FIRST);
        assertFalse(shoot(hunt, 12, 78, true), "five held minus two reserved, even if the server still shows five");
        assertEquals(3, fired.get());
        assertEquals(3, actor.encounterState(78).get("released").getAsInt());
        assertSame(travel, see(travel, 212, FIRST));
        assertFalse(shoot(hunt, 12, 212, true));
        see(travel, 233, FIRST);
        assertEquals("partial", actor.recentReceipts().getLast().outcome());
        assertEquals(3, fired.get());
    }

    @Test void reserveIsRecheckedAtReleaseAndTheParentCannotLendItsGrant() {
        var travel = start(BLAZE);
        var hunt = see(travel, 12, FIRST);
        arrows = 2;
        assertFalse(shoot(hunt, 12, 12, true));
        arrows = 3;
        assertTrue(shoot(hunt, 12, 12, true));
        assertFalse(shoot(hunt, 12, 12, true), "release cannot be repeated during one input tick");
        see(travel, 34, FIRST);
        assertFalse(shoot(hunt, 12, 34, true), "three arrows before the last debit leaves two protected");
        scope.observe(new Task("other", EXPLORE, travel.target(), 180, null, true, "model"), 35, HERE, FIRST, this::stock);
        assertFalse(scope.allows(hunt, 12, 35));
        assertSame(travel, see(travel, 36, FIRST));
        assertFalse(scope.allows(hunt, 12, 36));
    }

    @Test void aPaidDropSurvivesDefenseAndRevocationButUnknownStockCannotSettleIt() {
        var travel = start(BLAZE);
        var hunt = see(travel, 12, FIRST);
        assertTrue(shoot(hunt, 12, 12, true));
        var rod = HERE.add(0, 0, 4);
        var claim = scope.claim();
        claim.sight(Items.BLAZE_ROD, 18, rod, 20, this::stock);
        claim.defense(21);
        assertTrue(plan("stop", 21, false, "[]", REVOKE).admit(actor, 2, DIM, 4, 22).accepted());
        see(travel, 22, null);
        assertTrue(scope.canCollect(travel, HERE, 22));
        assertFalse(shoot(hunt, 12, 22, true));
        assertEquals(rod, claim.lookAfterDefense(HERE, 47));
        assertNull(claim.lookAfterDefense(HERE, 63), "one inspection only");
        rods++;
        see(travel, 64, null);
        scope.observe(travel, 65, HERE, null, null);
        assertTrue(actor.recentReceipts().isEmpty());
        see(travel, 66, null);
        assertTrue(actor.recentReceipts().isEmpty());
        assertSame(travel, see(travel, 67, null));
        assertEquals("completed", actor.recentReceipts().getFirst().outcome());
        assertFalse(scope.canCollect(travel, HERE, 68));
        assertEquals(1, fired.get());
    }

    @Test void aNewMaterialOrderCannotCountTheSamePickupAgainstTwoBaselines() {
        var travel = start(BLAZE);
        var hunt = see(travel, 12, FIRST);
        assertTrue(shoot(hunt, 12, 12, true));
        var pickup = TRAVEL.replace("explore", "collect_drops").replace("seek:ridge", "blaze_rod").replace("180", "1");
        assertTrue(plan("pickup", 12, true, pickup, "null").admit(actor, 2, DIM, 4, 13).accepted());
        var work = actor.queuedTasks().getFirst();
        assertFalse(actor.settleLoot(work, this::stock, 13));
        assertSame(work, see(work, 13, null));
        rods++;
        assertTrue(actor.settleLoot(work, this::stock, 14));
        assertEquals(List.of("partial", "completed"),
            actor.recentReceipts().stream().filter(r -> !"replaced".equals(r.outcome())).map(TaskRunner.TaskReceipt::outcome).toList());
        assertFalse(scope.bound());
    }

    @Test void aBlockedWalkCannotRestartEvenThoughThePickupMayStillArrive() {
        var travel = start(BLAZE);
        var hunt = see(travel, 12, FIRST);
        assertTrue(shoot(hunt, 12, 12, true));
        scope.claim().sight(Items.BLAZE_ROD, 57, HERE.add(0, 0, 7), 24, this::stock);
        scope.stop("collecting witnessed drop", 24);
        assertTrue(scope.canCollect(travel, HERE, 25));
        scope.refusedWalk("approach blocked", 26);
        assertFalse(scope.canCollect(travel, HERE, 27));
        assertSame(travel, see(travel, 27, FIRST));
        assertFalse(shoot(hunt, 12, 27, true));
        rods++;
        see(travel, 28, FIRST);
        see(travel, 29, FIRST);
        assertEquals("completed", actor.recentReceipts().getLast().outcome());
    }

    @Test void endermanPermissionKeepsOneIdentityThroughTeleportAndExpiresAtTheBoundary() {
        var travel = start(ENDERMAN);
        var calm = new Encounter.Target(31, "enderman", HERE.add(0, 0, 7), false, 40);
        var hunt = see(travel, 12, calm);
        var cover = reflex.enderman;
        assertNotNull(cover);
        assertFalse(shoot(hunt, 31, 12, true));
        scope.challenged();
        assertSame(travel, see(travel, 13, null));
        assertNull(reflex.enderman);
        assertSame(travel, see(travel, 14, new Encounter.Target(32, "enderman", HERE, true, 40)));
        assertSame(hunt, see(travel, 15, new Encounter.Target(31, "enderman", HERE.add(0, 0, 2), true, 32)));
        assertSame(cover, reflex.enderman);
        assertTrue(cover.waiting(15));
        scope.observe(travel, 16, HERE.add(0, 0, 17), calm, this::stock);
        assertSame(travel, actor.beforeReflexes(16));
        assertFalse(scope.allows(hunt, 31, 16));
        assertSame(travel, see(travel, 17, calm));
        assertFalse(scope.acceptsDrop(HERE.add(17, 0, 0)));
        actor.resetForLife();
        assertNull(actor.encounterState(18));
        assertNull(actor.beforeReflexes(18));
        assertNull(reflex.enderman);
    }

    @Test void onlyAPhysicalTravelJobCanReceivePermissionAndMalformedGrantsRejectAtomically() {
        for (var malformed : List.of(BLAZE.replace("16", "19"), BLAZE.replace("200", "19"),
                BLAZE.replace("200", "200.5"), BLAZE.replace("blaze", "creeper"), BLAZE.replace("blaze", "enderman"),
                BLAZE.replace("\"arrows\":4", "\"arrows\":17"), BLAZE.replace("\"arrows\":4", "\"arrows\":\"4\""),
                BLAZE.replace("trip-1", "unknown"), BLAZE.replace("}", ",\"bonus\":true}"),
                "{\"revoke\":false}")) {
            var invalid = plan("trip", 10, false, TRAVEL, malformed);
            assertFalse(invalid.admit(actor, 2, DIM, 4, 11).accepted());
            assertTrue(actor.queuedTasks().isEmpty());
        }
        var invalid = plan("trip", 10, false, TRAVEL.replace("explore", "craft"), BLAZE);
        assertFalse(invalid.admit(actor, 2, DIM, 4, 11).accepted());
        assertTrue(actor.queuedTasks().isEmpty());
        assertFalse(plan("missing", 10, false, "[]", BLAZE).admit(actor, 2, DIM, 4, 11).accepted());
        assertTrue(actor.queuedTasks().isEmpty());
    }

    @Test void aFieldJourneyCanBeGrantedButAnObservationGapCancelsInitiative() throws ReflectiveOperationException {
        var field = new Task("trip-1", EXPLORE, "seek:cave", 70, null, true, "field");
        var active = TaskRunner.class.getDeclaredField("active");
        active.setAccessible(true);
        active.set(actor, field);
        assertTrue(plan("grant", 10, false, "[]", BLAZE).admit(actor, 2, DIM, 4, 11).accepted());
        var hunt = see(field, 12, FIRST);
        assertTrue(BlazeVolley.hunting(hunt));
        actor.stopDispatch();
        assertFalse(shoot(hunt, 12, 12, true));
        assertNull(actor.beforeReflexes(13));
    }

    @Test void revocationReleasesOnlyTheEncounterRoute() throws ReflectiveOperationException {
        var travel = start(BLAZE);
        see(travel, 12, FIRST);
        var routeField = TaskRunner.class.getDeclaredField("route");
        routeField.setAccessible(true);
        var owned = TaskRunner.class.getDeclaredField("encounterRoute");
        owned.setAccessible(true);
        var route = (RouteExecutor) routeField.get(actor);
        var child = new Pathfinder.Plan(List.of(), true, BlockPos.ORIGIN, true);
        var parent = new Pathfinder.Plan(List.of(), true, BlockPos.ORIGIN.north(), true);
        owned.set(actor, child);
        route.setPlan(parent);
        assertTrue(plan("withdraw", 12, false, "[]", REVOKE).admit(actor, 2, DIM, 4, 13).accepted());
        assertSame(parent, route.currentPlan());
        assertTrue(plan("again", 13, false, "[]", BLAZE).admit(actor, 2, DIM, 4, 14).accepted());
        see(travel, 14, FIRST);
        owned.set(actor, child);
        route.setPlan(child);
        assertTrue(plan("withdraw2", 14, false, "[]", REVOKE).admit(actor, 2, DIM, 4, 15).accepted());
        assertNull(route.currentPlan());
        assertSame(travel, actor.beforeReflexes(15));
    }

    @Test void theLandingExitAndWalkMustBeWitnessedDryAndInsideTheSameGrant() {
        var travel = start(BLAZE);
        see(travel, 12, FIRST);
        var sight = new Perception(null, false);
        var feet = BlockPos.ofFloored(HERE);
        var target = feet.south(5);
        var paths = new Pathfinder();
        for (int n = 0; n <= 5; n++) tread(sight, feet.south(n));
        assertFalse(Encounter.exit(sight, feet, target));
        tread(sight, feet.north());
        assertTrue(Encounter.exit(sight, feet, target));
        assertEquals(target, Encounter.landing(sight, target.up()));
        assertNull(Encounter.landing(sight, target.up(2)), "unknown air does not establish a landing");
        assertNotNull(scope.walk(paths, sight, feet, target));
        for (int n = 6; n <= 17; n++) tread(sight, feet.south(n));
        assertNull(scope.walk(paths, sight, feet, feet.south(17)));
        sight.recordObserved(feet.south(2).down(), Blocks.LAVA.getDefaultState(), false);
        assertNull(scope.walk(paths, sight, feet, target));
        sight.recordObserved(target.down(), Blocks.MAGMA_BLOCK.getDefaultState(), false);
        assertNull(Encounter.landing(sight, target));
    }

    private static void tread(Perception sight, BlockPos pos) {
        sight.recordObserved(pos.down(), Blocks.NETHER_BRICKS.getDefaultState(), false);
        sight.recordObserved(pos, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(pos.up(), Blocks.AIR.getDefaultState(), false);
    }

    @Test void directBlazeOrderOwnsOnePhysicalBaselineThroughDefenseAndReplacement() {
        var request = TRAVEL.replace("explore", "hunt_entity").replace("seek:ridge", "blaze").replace("180", "1");
        assertTrue(plan("trip", 10, false, request, "null").admit(actor, 2, DIM, 4, 11).accepted());
        var head = actor.beforeReflexes(12);
        assertNull(actor.blazeWork(), "missing inventory cannot authorize pursuit");
        assertFalse(actor.settleLoot(head, this::stock, 12));
        var old = actor.blazeWork();
        assertSame(head, old.owner);
        assertNotNull(old.blaze);
        old.seeQuarry(14, HERE.add(0, 0, 8), 13);
        old.defense(13);
        assertSame(head, actor.beforeReflexes(14));
        assertTrue(plan("next", 14, true, request.replace("count\":1", "count\":2"), "null").admit(actor, 2, DIM, 4, 15).accepted());
        assertNull(actor.blazeWork());
        var replacement = actor.beforeReflexes(16);
        assertFalse(actor.settleLoot(replacement, this::stock, 16));
        var live = actor.blazeWork();
        assertNotSame(old, live);
        assertNotSame(old.blaze, live.blaze);
        live.seeQuarry(14, HERE.add(0, 0, 2), 16);
        live.attacked(14, 16);
        live.observeDeath(17, id -> id == 14);
        assertFalse(live.pursuit.tracking(), "a defeated target no longer blocks the next sighting");
        assertFalse(actor.settleLoot(replacement, this::stock, 17), "a kill is not a rod");
        live.sight(Items.BLAZE_ROD, 91, HERE.add(0, 0, 1), 17, this::stock);
        assertFalse(actor.settleLoot(replacement, this::stock, 17));
        rods += 2;
        assertFalse(actor.settleLoot(head, this::stock, 18));
        assertTrue(actor.settleLoot(replacement, this::stock, 18));
        assertNull(actor.blazeWork());
    }

    @Test void onlyAnObservedSpawnerWithAReversibleWalkCanAnchorAnotherRodAttempt() {
        var request = TRAVEL.replace("explore", "hunt_entity").replace("seek:ridge", "blaze")
            .replace("180", "2").replace("null", "0").replace("y\":0", "y\":65").replace("z\":0", "z\":12");
        assertTrue(plan("trip", 10, false, request, "null").admit(actor, 2, DIM, 4, 11).accepted());
        var head = actor.beforeReflexes(12);
        var feet = BlockPos.ofFloored(HERE);
        assertEquals(feet.south(12), head.pos());
        assertFalse(actor.settleLoot(head, this::stock, 12));
        var work = actor.blazeWork().blaze;
        var sight = new Perception(null, false);
        var paths = new Pathfinder();
        for (int n = -1; n < 12; n++) tread(sight, feet.south(n));
        assertNull(BlazeHunt.walk(paths, sight, feet, head.pos()));
        sight.recordObserved(head.pos(), Blocks.SPAWNER.getDefaultState(), false);
        var walk = BlazeHunt.walk(paths, sight, feet, head.pos());
        assertNotNull(walk);
        assertTrue(walk.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        assertTrue(BlazeHunt.lookout(sight, walk.bestNode(), head.pos()));
        assertTrue(work.watch(42));
        assertTrue(work.watch(850));
        assertFalse(work.watch(862), "a repeated arrival is not a new spawn cycle");
        rods++;
        assertFalse(actor.settleLoot(head, this::stock, 863));
        assertTrue(work.watch(864));
        sight.recordObserved(feet.south(3).down(), Blocks.LAVA.getDefaultState(), false);
        assertNull(BlazeHunt.walk(paths, sight, feet, head.pos()));
        sight.recordObserved(head.pos(), Blocks.AIR.getDefaultState(), false);
        assertFalse(BlazeHunt.site(sight, feet, head.pos()));
        rods++;
        assertTrue(actor.settleLoot(head, this::stock, 990));
        assertNull(actor.blazeWork());
    }
}
