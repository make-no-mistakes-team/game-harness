package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class OpeningPlanTest {
    private static final String LOGS = """
        {"v":2,"run":"current","planId":"first","opening":true,
         "basisLife":1,"basisVisit":1,"basisTick":2,"basisDimension":"minecraft:overworld","basisWorkIds":[],
         "replaceQueue":false,"goalComplete":false,"fieldWork":null,"onEnd":null,"encounter":null,
         "combatStance":"auto","excavationMode":"safe_staircase","descentMethod":"auto","waitStyle":"auto",
         "tasks":[{"kind":"gather_wood","target":"logs","count":12,"x":null,"y":null,"z":null,"dependsOnPrevious":false}]}
        """;
    private static final String SCOUT = LOGS.replace("gather_wood", "explore").replace("logs", "surface")
        .replace("12", "24");

    private static StrategistBridge.IncomingPlan plan(String wire) {
        return StrategistBridge.parsePlan(wire, "current");
    }

    private static TaskRunner runner() {
        var gui = new GuiHands(null);
        var reflexes = new SurvivalReflexes(null, null, null, gui, null);
        return new TaskRunner(null, null, null, new Pathfinder(), new RouteExecutor(null, null, null),
            gui, reflexes, null, null, null, "custom");
    }

    @Test void theSelectedAlternativeMustStillMatchTheEvidenceAtAdmission() {
        var logs = plan(LOGS);
        var scout = plan(SCOUT);
        assertEquals("", logs.invalid());
        assertEquals("", scout.invalid());
        assertTrue(logs.matchesOpening(true, false, 0));
        assertFalse(logs.matchesOpening(true, true, 1));
        assertTrue(logs.matchesOpening(false, true, 0), "the opening may request a search from open ground");
        assertFalse(logs.matchesOpening(false, false, 0), "no implied climb or search from below ground");
        assertFalse(logs.matchesOpening(false, true, 1));
        assertTrue(scout.matchesOpening(false, true, 0));
        assertFalse(scout.matchesOpening(true, true, 0));
        assertFalse(scout.matchesOpening(false, false, 0));
    }

    @Test void anOpeningCannotAttachAQueueGrantSiteOrTacticalChange() {
        for (String invalid : List.of(
                LOGS.replace("12", "0"), LOGS.replace("12", "13"), SCOUT.replace("24", "25"),
                LOGS.replace("logs", "stone"), LOGS.replace("safe_staircase", "fast"),
                SCOUT.replace("surface", "seek:food"), LOGS.replace("first", "diagnostic"),
                LOGS.replace("\"basisVisit\":1", "\"basisVisit\":2"),
                LOGS.replace("\"basisLife\":1", "\"basisLife\":2"),
                LOGS.replace("minecraft:overworld", "minecraft:the_nether"),
                LOGS.replace("\"fieldWork\":null", "\"fieldWork\":[]"),
                LOGS.replace("\"onEnd\":null", "\"onEnd\":[]"),
                LOGS.replace("\"opening\":true", "\"opening\":\"true\""),
                LOGS.replace("\"x\":null,\"y\":null,\"z\":null", "\"x\":0,\"y\":64,\"z\":0"),
                LOGS.replace("\"replaceQueue\":false", "\"replaceQueue\":true"))) {
            assertFalse(plan(invalid).invalid().isEmpty(), invalid);
        }
        assertEquals("", plan(LOGS.replace("\"opening\":true,", "").replace("12", "16")).invalid());
    }

    @Test void aSpawnScoutCannotJumpBeforeTheFirstFootingIsOffered() {
        var runner = runner();
        assertFalse(runner.reserveOpeningStance(17), "a continuation has no opening");
        runner.enableOpening();
        assertTrue(runner.reserveOpeningStance(17));
        assertFalse(runner.firstOpeningView(17), "no live grounded player");
        assertFalse(runner.reserveOpeningStance(25), "an unavailable view must not keep the player waiting");
        assertTrue(runner.applyModelPlan(List.of(), false, null, null, 2, 18).accepted());
        assertFalse(runner.reserveOpeningStance(19));
    }

    @Test void aFreshLaunchIsNecessaryAndAnAcceptedOrdinaryRevisionClosesTheWindow() {
        var runner = runner();
        assertFalse(runner.awaitingOpening(1));
        assertFalse(plan(LOGS).admit(runner, 1, "minecraft:overworld", 1, 4).accepted());
        runner.enableOpening();
        assertTrue(runner.awaitingOpening(1));
        assertTrue(runner.awaitingOpening(120));
        assertFalse(runner.awaitingOpening(121));
        assertFalse(plan(LOGS).admit(runner, 1, "minecraft:overworld", 1, 4).accepted(),
            "a live player must be present for an opening");
        assertTrue(runner.awaitingOpening(4));
        assertTrue(runner.applyModelPlan(List.of(), false, null, null, 2, 5).accepted());
        assertTrue(runner.queuedTasks().isEmpty());
        assertFalse(runner.awaitingOpening(6), "even a keep is an ordinary decision");
    }

    private static final String RESUME = SCOUT.replace("\"opening\":true",
        "\"opening\":true,\"openingStock\":{\"armor\":0,\"meals\":6}");
    private static final String GATE = RESUME.replace("explore", "interact_block").replace("surface", "nether_portal")
        .replace("24", "1").replace("minecraft:overworld", "minecraft:the_nether");

    @Test void onlyTheSelectedDependentMasonrySearchCanFollowAnOpeningWalk() {
        String follow = """
            {"kind":"search_rooms","target":"portal_room","count":1,"x":null,"y":null,"z":null,"dependsOnPrevious":true}
            """.strip();
        String opening = RESUME.replace("surface", "seek:Nearby exits").replace("}]}", "}," + follow + "]}");
        var parsed = plan(opening);
        assertEquals("", parsed.invalid());
        assertEquals(2, parsed.tasks().size());
        assertEquals(parsed.tasks().getFirst().id(), parsed.tasks().getLast().prerequisite());
        assertTrue(StrongholdRooms.authorized(parsed.tasks().getLast()));
        var roof = plan(opening.replace("portal_room", "portal_room:roof"));
        assertEquals("", roof.invalid());
        assertEquals("portal_room:roof", roof.tasks().getLast().target());
        var probe = plan(opening.replace("portal_room", "portal_room:probe"));
        assertEquals("", probe.invalid());
        assertEquals("portal_room:probe", probe.tasks().getLast().target());
        for (String invalid : List.of(
                opening.replace("portal_room", "portal_room:entrance"),
                opening.replace("portal_room", "portal_room:roof").replace("minecraft:overworld", "minecraft:the_nether"),
                opening.replace("portal_room", "portal_room:roof").replace("seek:Nearby exits", "surface"),
                opening.replace("seek:Nearby exits", "surface"),
                opening.replace("minecraft:overworld", "minecraft:the_nether"),
                opening.replace(follow, follow + "," + follow),
                opening.replace(follow, follow.replace("true", "false")),
                opening.replace(follow, follow.replace("search_rooms", "use_item")),
                opening.replace("\"openingStock\":{\"armor\":0,\"meals\":6},", "")))
            assertFalse(plan(invalid).invalid().isEmpty(), invalid);
    }

    @Test void onlyADistantUnarmedSightLineCanPermitAnOptInNetherWalk() {
        var check = RESUME.replace("minecraft:overworld", "minecraft:the_nether")
            .replace("surface", "seek:Check footing").replace("24", "8");
        assertEquals("", plan(check).invalid());
        for (String invalid : List.of(check.replace("8", "24"), check.replace("8", "6"),
                check.replace("minecraft:the_nether", "minecraft:overworld"),
                check.replace("\"openingStock\":{\"armor\":0,\"meals\":6},", "")))
            assertFalse(plan(invalid).invalid().isEmpty(), invalid);
        var far = sighting(53.5, false, false);
        assertTrue(TaskRunner.distantOnly(List.of(far, sighting(53.6, false, false))));
        for (var risk : List.of(sighting(40, false, false), sighting(15, false, false),
                sighting(51, true, false), sighting(51, false, true), sighting(Double.NaN, false, false)))
            assertFalse(TaskRunner.distantOnly(List.of(far, risk)));
    }

    @Test void aDistantContactTurningOutOfViewDoesNotVetoAnApprovedWalkUntilTheMarginCloses() {
        var here = net.minecraft.util.math.Vec3d.ZERO;
        var last = new net.minecraft.util.math.Vec3d(53.6,0,0);
        var far = new Perception.RememberedHostile(1, CombatPlanner.ThreatKind.SKELETON, last,here,24,0,false,false,0);
        var shot = new Perception.RememberedHostile(1, CombatPlanner.ThreatKind.SKELETON,last,here,24,0,false,true,0);
        var moving = new Perception.RememberedHostile(2, CombatPlanner.ThreatKind.BLAZE,last,last.multiply(.03),24,0,false,false,0);
        assertTrue(TaskRunner.distantMemory(List.of(far),here,25));
        assertFalse(TaskRunner.distantMemory(List.of(far,shot),here,25));
        assertFalse(TaskRunner.distantMemory(List.of(far),here,52));
        assertFalse(TaskRunner.distantMemory(List.of(far),here.add(14,0,0),25));
        assertFalse(TaskRunner.distantMemory(List.of(moving),here,33));
    }

    private static CombatPlanner.ThreatInfo sighting(double distance, boolean drawing, boolean occluded) {
        return new CombatPlanner.ThreatInfo(1, CombatPlanner.ThreatKind.BLAZE, 0, 0, distance,
            0, 0, 0, distance, 0, false, drawing, occluded, 0);
    }

    @Test void theInitialSightingCanOnlyNarrowTheRoofGrant() {
        VanillaTags.load();
        var sight = new Perception(null, false);
        var feet = new BlockPos(4, 25, -5);
        var request = new TaskRunner.Task("opening-2", TaskRunner.TaskKind.SEARCH_ROOMS,
            "portal_room:roof", 1, null, true, "model", "opening-1");
        assertNull(LocalObservation.bindMasonry(request, sight, feet, 0));
        var brick = Blocks.MOSSY_STONE_BRICKS.getDefaultState();
        for (var pad : List.of(feet, feet.east())) {
            sight.recordObserved(pad, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(pad.up(), Blocks.AIR.getDefaultState(), false);
        }
        sight.recordObserved(feet.down(), brick, false);
        var probe = new TaskRunner.Task("opening-2", TaskRunner.TaskKind.SEARCH_ROOMS,
            "portal_room:probe", 1, null, true, "model", "opening-1");
        assertSame(probe, LocalObservation.bindMasonry(probe, sight, feet, 0));
        assertNull(LocalObservation.bindMasonry(probe, sight, feet, 1));
        sight.recordObserved(feet.east().down(), brick, true);
        var walk = LocalObservation.bindMasonry(request, sight, feet, 0);
        assertNotNull(walk);
        assertEquals("portal_room", walk.target());
        assertEquals(request.id(), walk.id());
        assertEquals(request.prerequisite(), walk.prerequisite());
        sight.recordObserved(feet.east().down(), brick, false);
        assertSame(walk, LocalObservation.bindMasonry(walk, sight, feet, 0));
        assertSame(request, LocalObservation.bindMasonry(request, sight, feet, 0));
        assertNull(LocalObservation.bindMasonry(request, sight, feet, 1));
        assertNull(LocalObservation.bindMasonry(request, sight, feet.west(10), 0));
    }

    @Test void aLandmarkNeedsRecentNearbyNoncombatEvidenceEvenIfItsPositionIsKnown() {
        VanillaTags.load();
        var sight = new Perception(null, false);
        var feet = new BlockPos(-1, 24, 3);
        var brick = Blocks.MOSSY_STONE_BRICKS.getDefaultState();
        sight.recordObserved(feet.east(4), brick, false);
        sight.recordObserved(feet.down(), brick, true);
        assertFalse(LocalObservation.witnessedMasonry(sight, feet, 0));
        sight.recordObserved(feet.down(), brick, false);
        assertTrue(LocalObservation.witnessedMasonry(sight, feet, 0));
        assertFalse(LocalObservation.witnessedMasonry(sight, feet, 1));
        sight.recordObserved(feet.down(), Blocks.GRANITE.getDefaultState(), false);
        assertFalse(LocalObservation.witnessedMasonry(sight, feet, 0));
    }

    @Test void exitWalkNeedsNoSecondDecisionBeforeADependentRoomCheck() throws Exception {
        String follow = """
            {"kind":"search_rooms","target":"portal_room","count":1,"x":null,"y":null,"z":null,"dependsOnPrevious":true}
            """.strip();
        var parsed = plan(RESUME.replace("surface", "seek:Nearby exits").replace("}]}", "}," + follow + "]}"));
        for (String end : List.of("partial", "completed", "blocked")) {
            var actor = runner();
            // Exercise dispatch after the separate live opening checks.
            var admitted = actor.applyModelPlan(parsed.tasks(), false, true, null,
                parsed.basisTick(), 29, parsed.basisWorkIds(), parsed);
            assertTrue(admitted.accepted(), admitted.reason());
            var walk = actor.dispatchOrder(29, () -> fail("no outcome alternatives"));
            var active = TaskRunner.class.getDeclaredField("active");
            active.setAccessible(true);
            active.set(actor, walk);
            var finish = TaskRunner.class.getDeclaredMethod("finishActive", String.class, String.class, int.class);
            finish.setAccessible(true);
            finish.invoke(actor, end, "exit walk ended", 90);
            var next = actor.dispatchOrder(91, () -> fail("no outcome alternatives"));
            if (end.equals("blocked")) assertNull(next);
            else assertTrue(StrongholdRooms.authorized(next));
            assertNull(actor.dispatchOrder(346, () -> fail("no outcome alternatives")));
        }
    }

    @Test void onlyOnePortalAndOneBoundedLandingOrderArePossible() {
        var exits = RESUME.replace("surface", "seek:Nearby exits");
        assertEquals("", plan(exits).invalid());
        assertEquals("", plan(exits.replace("minecraft:overworld", "minecraft:the_nether")).invalid());
        assertFalse(plan(SCOUT.replace("surface", "seek:Nearby exits")).invalid().isEmpty());
        assertFalse(plan(exits.replace("24", "25")).invalid().isEmpty());
        var rest = RESUME.replace("explore","sleep").replace("surface","portable").replace("24","1")
            .replace("\"basisVisit\":1","\"basisVisit\":2");
        assertEquals("", plan(GATE).invalid());
        assertEquals("", plan(rest).invalid());
        assertEquals("", plan(RESUME.replace("minecraft:overworld","minecraft:the_nether")
            .replace("surface","seek:Open passages")).invalid());
        for (String invalid : List.of(
                GATE.replace("\"basisVisit\":1","\"basisVisit\":2"),
                GATE.replace("\"opening\":true","\"opening\":false"),
                GATE.replace("nether_portal","end_portal"), GATE.replace("\"meals\":6","\"meals\":-1"),
                rest.replace("minecraft:overworld","minecraft:the_nether"),rest.replace("portable","anchor"),
                rest.replace("\"basisVisit\":2","\"basisVisit\":3"), RESUME.replace("24","25")))
            assertFalse(plan(invalid).invalid().isEmpty(), invalid);
        var actor = runner();
        actor.enableContinuation();
        assertTrue(actor.awaitingOpening(17));
        assertFalse(plan(GATE).admit(actor, 1, "minecraft:the_nether", 1, 21).accepted(), "no live observations");
        actor.resetForLife();
        assertFalse(actor.awaitingOpening(22));
    }

    @Test void portalStepUsesTheWalkingSurfaceAndRequiresAnObservedSupportedField() {
        var feet = BlockPos.ORIGIN;
        var pos = feet.toBottomCenterPos().add(0, -.125, .2);
        var air = Blocks.AIR.getDefaultState();
        var field = Blocks.NETHER_PORTAL.getDefaultState();
        var floor = Blocks.OBSIDIAN.getDefaultState();
        var portal = feet.south();
        VanillaTags.load();
        var seen = new Perception(null, false);
        seen.recordObserved(feet.down(), Blocks.SOUL_SAND.getDefaultState(), false);
        seen.recordObserved(feet, air, false);
        seen.recordObserved(feet.up(), air, false);
        assertEquals(feet, seen.walkingFeet(feet.down(), pos.y, true));
        seen.recordObserved(portal, field, false);
        seen.recordObserved(portal.down(), floor, false);
        assertNull(TaskRunner.portalStep(feet, pos, seen::getObserved));
        seen.recordObserved(portal.up(), field, false);
        assertEquals(portal, TaskRunner.portalStep(feet, pos, seen::getObserved));
        assertNull(TaskRunner.portalStep(feet.west(), pos, seen::getObserved), "diagonal");
        seen.recordObserved(portal.down(), Blocks.MAGMA_BLOCK.getDefaultState(), false);
        assertNull(TaskRunner.portalStep(feet, pos, seen::getObserved));
    }
}
