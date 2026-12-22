package io.gameharness.survival;

import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class WaterSearchTest {
    @BeforeAll
    static void bootstrapBlocks() {
        VanillaTags.load();
    }

    @Test void onlyTheLocalPlannerCanTurnAnUnfundedSearchIntoATrip() {
        var sight = new Perception(null, false);
        var feet = new BlockPos(-16, 20, 33);
        for (String source : List.of("model", "field", "local")) {
            var task = new TaskRunner.Task(source, TaskRunner.TaskKind.FILL_WATER, "water", 1, null, true, source);
            var next = TaskRunner.localSearch(task, sight, feet, Set.of(), p -> true, true);
            if (source.equals("local")) {
                assertEquals(TaskRunner.TaskKind.EXPLORE, next.kind());
                assertFalse(ResourceExpedition.directed(next));
                assertFalse(FieldWork.observation(next));
                assertEquals("water", next.target());
            } else assertSame(task, next);
        }
        var directed = new TaskRunner.Task("given", TaskRunner.TaskKind.FILL_WATER, "water", 1,
            feet.east(8), true, "local");
        assertSame(directed, TaskRunner.localSearch(directed, sight, feet, Set.of(), p -> true, true));
    }

    @Test void anEmptySurveyAtTheSameFeetIsNotFreshWorkAfterEveryOrder() {
        var feet = new BlockPos(-7, 17, -4);
        var search = new WaterSearch();
        int looks = 0;
        for (int tick = 1; tick <= 500; ++tick) {
            var decision = search.scout(feet, 90, 1500, true, null, tick, List.of(), p -> p, p -> true);
            if (decision == WaterSearch.Scout.LOOK) looks++;
            else {
                assertEquals(WaterSearch.Scout.DEFER, decision);
                search.endTask();
            }
        }
        assertEquals(24, looks, "one scan, not 20 identical orders");
        var sound = new Perception.AudioCue("water", "east", 0, "close", 501);
        assertEquals(WaterSearch.Scout.LOOK, search.scout(feet, 0, 1500, true, sound, 501,
            List.of(), p -> p, p -> true));
        search.endTask();
        assertEquals(WaterSearch.Scout.LOOK, search.scout(feet.west(8), 0, 1500, true, null, 502,
            List.of(), p -> p, p -> true));
        search.reset();
        assertEquals(WaterSearch.Scout.LOOK, search.scout(feet, 0, 1500, true, null, 505,
            List.of(), p -> p, p -> true));
    }

    @Test
    void aStillSourceBeatsFlowUntilItsBankFails() {
        BlockPos feet = new BlockPos(77, -43, -138);
        BlockPos source = feet.south(12).up(2);
        var known = Map.of(feet.east(), Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 4),
            source, Blocks.WATER.getDefaultState());
        var search = new WaterSearch();
        assertEquals(source, search.choose(feet, null, null, known.keySet(), known::get, true, 1));
        search.reject(source, 2);
        assertEquals(feet.east(), search.choose(feet, null, null, known.keySet(), known::get, true, 3));
        assertFalse(WaterSearch.source(known.get(feet.east())));
    }

    @Test
    void ownPourRemainsALandmarkWhenOnlyDownstreamFlowIsInView() {
        BlockPos feet = new BlockPos(75, -37, -140);
        BlockPos pour = feet.south(12);
        var known = Map.of(feet.east(), Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 3));
        var search = new WaterSearch();
        assertEquals(pour, search.choose(feet, pour, null, known.keySet(), known::get, true, 1));
        search.reject(pour, 2);
        assertEquals(feet.east(), search.choose(feet, pour, null, known.keySet(), known::get, true, 3));
        search.reject(feet.east(), 4);
        assertNull(search.choose(feet, pour, null, known.keySet(), known::get, true, 5));
    }

    @Test
    void aFailedNamedLeadYieldsToLocalWaterEvenAfterAPlanReplacement() {
        var feet = new BlockPos(0, -20, 0);
        var bank = feet.west(20);
        var alternate = feet.east(8);
        var known = Map.of(bank, Blocks.WATER.getDefaultState(), bank.north(), Blocks.WATER.getDefaultState(),
            alternate, Blocks.WATER.getDefaultState(), feet.south(35), Blocks.WATER.getDefaultState());
        var search = new WaterSearch();
        assertEquals(alternate, search.choose(feet, null, bank, known.keySet(), known::get, true, 1));
        search.reject(bank, 10);
        search.endTask();
        assertEquals(alternate, search.choose(feet, null, bank.north(), known.keySet(), known::get, true, 135));
        search.reject(alternate, 136);
        assertNull(search.choose(feet, null, bank, known.keySet(), known::get, true, 137));
        assertEquals(bank, search.choose(feet.west(10), null, bank, known.keySet(), known::get, true, 1200));
    }

    @Test
    void aShortStopNeedsAnObservedStillSourceAndNeverChasesTheOldBankFromDepth() {
        var feet = new BlockPos(0, 49, 0);
        var bank = feet.add(8, 6, 11);
        var sight = new Perception(null, false);
        var search = new WaterSearch();
        sight.recordObserved(feet.east(), Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 4), false);
        sight.recordObserved(feet.up(16), Blocks.WATER.getDefaultState(), false);
        sight.recordObserved(feet.west(30), Blocks.WATER.getDefaultState(), false);
        assertNull(search.stopSource(sight, feet, bank, 20));
        sight.recordObserved(bank, Blocks.WATER.getDefaultState(), false);
        assertTrue(search.canStop(sight, feet, bank, 21));
        assertEquals(bank, search.stopSource(sight, feet, bank, 21));
        assertNull(search.stopSource(sight, feet.down(60), bank, 22));
        sight.recordObserved(bank.east(), Blocks.LAVA.getDefaultState(), false);
        assertNull(search.stopSource(sight, feet, bank, 23));
        sight.recordObserved(bank.east(), Blocks.AIR.getDefaultState(), false);
        search.reject(bank, 24);
        search.endTask();
        assertFalse(search.canStop(sight, feet, bank, 25));
        assertNull(search.stopSource(sight, feet, bank, 25));
        sight.recordObserved(feet.west(7), Blocks.WATER.getDefaultState(), false);
        assertTrue(search.canStop(sight, feet, bank, 50));
        assertEquals(feet.west(7), search.stopSource(sight, feet, bank, 51));
    }

    @Test
    void aStaleSurfaceWaypointDoesNotHideThePoolBelowTheCliffOrSendUsBackAcrossTheHill() {
        var feet = new BlockPos(249, 85, 41);
        var old = new BlockPos(204, 103, 12);
        var pool = new BlockPos(249, 62, 48);
        var known = Map.of(old, Blocks.WATER.getDefaultState(), pool, Blocks.WATER.getDefaultState());
        var search = new WaterSearch();
        assertEquals(pool, search.choose(feet, null, old, known.keySet(), known::get, true, 1));
        assertEquals(pool, search.choose(feet.down(7), null, old, known.keySet(), known::get, true, 2));
        assertNull(search.choose(feet, null, null, Set.of(old), known::get, true, 3));
        assertNull(search.choose(feet, null, feet.west(32), Set.of(feet.west(32)),
            pos -> Blocks.WATER.getDefaultState(), true, 4));
    }

    @Test
    void aHurtPlayerDoesNotChaseWaterAcrossTheCaveOrIntoAnUnseenBank() {
        var feet = BlockPos.ORIGIN;
        var bank = feet.west(23).up(12);
        var source = feet.east(5);
        var known = Map.of(bank, Blocks.WATER.getDefaultState(), source, Blocks.WATER.getDefaultState());
        var search = new WaterSearch();
        assertEquals(source, search.choose(feet, null, bank, known.keySet(), known::get, false, 1));
        search.reject(source, 2);
        assertNull(search.choose(feet, null, feet.north(), known.keySet(), known::get, false, 3));
    }

    private static void tread(Perception sight, BlockPos feet) {
        sight.recordObserved(feet.down(), Blocks.STONE.getDefaultState(), false);
        for (int i = 0; i < 3; i++) sight.recordObserved(feet.up(i), Blocks.AIR.getDefaultState(), false);
    }

    @Test
    void aWallBetweenTheEyeAndWaterForcesAnApproachFromTheSide() {
        var sight = new Perception(null, false);
        var feet = new BlockPos(0, 64, 0);
        var source = feet.east(3);
        tread(sight, feet);
        for (int i = 0; i <= 3; i++) tread(sight, feet.south().east(i));
        sight.recordObserved(source, Blocks.WATER.getDefaultState(), false);
        sight.recordObserved(feet.east().up(), Blocks.BEDROCK.getDefaultState(), false);
        var search = new WaterSearch();
        var plan = search.approach(new Pathfinder(), sight, null, feet, source, true, 0);
        assertNotNull(plan);
        assertTrue(plan.complete());
        assertNotEquals(feet, plan.bestNode());
        assertEquals(1, plan.bestNode().getZ());
        assertTrue(search.changeBank(plan.bestNode()));
        var next = search.approach(new Pathfinder(), sight, null, plan.bestNode(), source, true, 0);
        assertNotNull(next);
        assertTrue(next.complete());
        assertNotEquals(plan.bestNode(), next.bestNode());
    }

    @Test
    void aShortWitnessedFootholdCanPutTheSourceInReachButNotOverLavaOrWhenHurt() {
        var sight = new Perception(null, false);
        var feet = new BlockPos(0, 64, 0);
        var source = feet.east(5);
        tread(sight, feet);
        var gap = feet.east();
        for (int y = -1; y <= 1; y++) sight.recordObserved(gap.up(y), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(source, Blocks.WATER.getDefaultState(), false);
        var search = new WaterSearch();
        var paths = new Pathfinder();
        assertNull(search.approach(paths, sight, null, feet, source, true, 0));
        assertNull(search.approach(paths, sight, null, feet, source, false, 1));
        var plan = search.approach(paths, sight, null, feet, source, true, 1);
        assertNotNull(plan);
        assertTrue(plan.complete());
        assertEquals(List.of(gap.down()), plan.steps().getLast().toPlace());
        sight.recordObserved(gap.down(2), Blocks.LAVA.getDefaultState(), false);
        assertNull(search.approach(paths, sight, null, feet, source, true, 1));
    }

    @Test
    void aTwoBlockSpanCanReachAnObservedRimButCannotReplaceTheSource() {
        var feet = new BlockPos(0, 64, 0);
        var source = feet.east(6);
        var sight = new Perception(null, false);
        tread(sight, feet);
        for (int x = 1; x <= 2; x++) {
            for (int y = -1; y <= 1; y++) sight.recordObserved(feet.add(x, y, 0), Blocks.AIR.getDefaultState(), false);
        }
        sight.recordObserved(source, Blocks.WATER.getDefaultState(), false);
        var search = new WaterSearch();
        var paths = new Pathfinder();
        assertNull(search.approach(paths, sight, null, feet, source, true, 1));
        var plan = search.approach(paths, sight, null, feet, source, true, 2);
        assertNotNull(plan);
        assertTrue(plan.complete());
        assertEquals(feet.east(2), plan.bestNode());
        assertEquals(List.of(feet.east().down(), feet.east(2).down()),
            plan.steps().stream().flatMap(step -> step.toPlace().stream()).toList());
    }

    @Test
    void aCaveBankCanOpenOneVisibleCapButNotTheSideOfAWaterPocket() {
        var feet = new BlockPos(1, -32, 29);
        var source = new BlockPos(3, -32, 30);
        var sight = new Perception(null, false);
        tread(sight, feet);
        var eye = Vec3d.ofBottomCenter(feet).add(0, 1.62, 0);
        var cap = feet.east().up();
        sight.recordObserved(source, Blocks.WATER.getDefaultState(), false);
        sight.recordObserved(cap, Blocks.DIRT.getDefaultState(), false);
        sight.recordObserved(cap.up(), Blocks.AIR.getDefaultState(), false);
        assertEquals(cap, WaterSearch.bankObstruction(sight, eye, source));
        sight.recordObserved(cap.up(), Blocks.GRAVEL.getDefaultState(), false);
        assertNull(WaterSearch.bankObstruction(sight, eye, source));
        sight.recordObserved(cap.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(cap.east(), Blocks.WATER.getDefaultState(), false);
        assertNull(WaterSearch.bankObstruction(sight, eye, source));
    }

    @Test
    void aPassByStepNeedsDryWitnessedFootingAndARealScoopLine() {
        var feet = new BlockPos(0, 94, 0);
        var source = feet.east(5).down();
        var sight = new Perception(null, false);
        tread(sight, feet);
        sight.recordObserved(source, Blocks.WATER.getDefaultState(), false);
        assertNull(WaterSearch.passByStep(sight, feet, source));
        tread(sight, feet.east());
        assertEquals(feet.east(), WaterSearch.passByStep(sight, feet, source));
        sight.recordObserved(feet.east(2).up(), Blocks.STONE.getDefaultState(), false);
        assertNull(WaterSearch.passByStep(sight, feet, source));
        sight.recordObserved(feet.east(2).up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(feet.east().down(), Blocks.LAVA.getDefaultState(), false);
        assertNull(WaterSearch.passByStep(sight, feet, source));
    }

    @Test
    void aFreshRayAfterSteppingUpOverridesTheFailedBankAndSurvivesABackpackSwap() {
        var sight = new Perception(null, false);
        var feet = new BlockPos(2, -31, 29);
        var source = new BlockPos(3, -32, 30);
        var eye = Vec3d.ofBottomCenter(feet).add(0, 1.62, 0);
        for (int x = 3; x <= 7; x++) {
            for (int z = 29; z <= 32; z++) sight.recordObserved(new BlockPos(x, -32, z), Blocks.WATER.getDefaultState(), false);
        }
        var search = new WaterSearch();
        search.reject(source, 100);
        var ray = search.reachable(sight, eye, null, 101,
            pos -> WaterSearch.contact(eye, pos, p -> pos.equals(source) && p.x > 3.85 && p.z > 30.85));
        assertNotNull(ray);
        assertEquals(source, ray.cell());
        assertEquals(WaterSearch.Scoop.SWAP, search.prepareScoop(ray.cell(), -1));
        var after = search.reachable(sight, eye, null, 111, pos -> WaterSearch.contact(eye, pos, p -> true));
        assertNotNull(after);
        assertEquals(source, after.cell());
        assertEquals(WaterSearch.Scoop.AIM, search.prepareScoop(after.cell(), 5));
        search.reject(source, 112);
        assertNull(search.reachable(sight, eye, null, 113,
            pos -> WaterSearch.contact(eye, pos, p -> pos.equals(source))));
    }

    @Test
    void aVisibleRimCanBeScoopedWhenTheCentreIsOutOfReachButNotThroughAnOccluder() {
        var source = BlockPos.ORIGIN;
        var eye = new Vec3d(-3.9, 1.62, .5);
        assertTrue(eye.squaredDistanceTo(WaterSearch.aim(source)) > Motor.REACH_SQ);
        var contact = WaterSearch.contact(eye, source, point -> point.x < .4);
        assertNotNull(contact);
        assertEquals(source, contact.cell());
        assertTrue(eye.squaredDistanceTo(contact.point()) <= Motor.REACH_SQ);
        assertNull(WaterSearch.contact(eye, source, point -> false));
        assertNull(WaterSearch.contact(eye.add(-1, 0, 0), source, point -> true));
    }

    @Test
    void aFailedFlowDoesNotRetireTheNewSourceButAClickFailureSurvivesReplanning() {
        var flow = BlockPos.ORIGIN;
        var source = flow.up();
        var known = Map.of(flow, Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 4),
            source, Blocks.WATER.getDefaultState());
        var search = new WaterSearch();
        search.reject(flow, 10);
        assertEquals(source, search.choose(flow.east(4), null, flow, known.keySet(), known::get, true, 11));
        search.prepareScoop(source, 1);
        search.reject(source, 15);
        search.endTask();
        assertFalse(search.canScoop(source, 20));
        assertTrue(search.canScoop(source, 160));
        search.reset();
        assertTrue(search.canScoop(source, 20));
    }

    @Test
    void aNearbyStreamBeatsAHighShelfAndLeadsToFullerWaterBeyondTheOldFlowRadius() {
        var feet = BlockPos.ORIGIN;
        var upper = feet.east(20).up(2);
        var lower = feet.east(18);
        var shelf = feet.west(25).up(30);
        var known = Map.of(upper, Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 1),
            lower, Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 6), shelf, Blocks.WATER.getDefaultState());
        var search = new WaterSearch();
        assertEquals(upper, search.choose(feet, null, null, known.keySet(), known::get, true, 1));
        assertTrue(WaterSearch.stream(known.get(upper)));
        assertFalse(WaterSearch.source(known.get(upper)));
        search.reject(upper, 2);
        assertEquals(lower, search.choose(feet, null, null, known.keySet(), known::get, true, 3));
    }

    @Test
    void aSourceStaysLockedWhenAnotherBankGetsSlightlyCloserButNotAfterItDries() {
        var feet = BlockPos.ORIGIN;
        var left = feet.west(8);
        var right = feet.east(9);
        var known = Map.of(left, Blocks.WATER.getDefaultState(), right, Blocks.WATER.getDefaultState());
        var search = new WaterSearch();
        assertEquals(left, search.choose(feet, null, null, known.keySet(), known::get, true, 1));
        assertEquals(left, search.choose(feet.east(2), null, null, known.keySet(), known::get, true, 2));
        assertEquals(right, search.choose(feet.east(2), null, null, known.keySet(),
            pos -> pos.equals(left) ? Blocks.AIR.getDefaultState() : known.get(pos), true, 3));
    }

    @Test
    void aBackpackScoopSwapsOnceAndKeepsTheOriginalWaterCellAcrossTheGui() {
        var search = new WaterSearch();
        var source = BlockPos.ORIGIN.east();
        assertEquals(WaterSearch.Scoop.SWAP, search.prepareScoop(source, -1));
        assertEquals(source, search.scoopTarget());
        assertEquals(WaterSearch.Scoop.AIM, search.prepareScoop(source, 5));
        assertEquals(WaterSearch.Scoop.AIM, search.prepareScoop(source, 5));
        search.reset();
        assertEquals(WaterSearch.Scoop.SWAP, search.prepareScoop(source, -1));
        assertEquals(WaterSearch.Scoop.FAILED, search.prepareScoop(source, -1));
    }

    @Test
    void passByDoesNotConsumeAnEmptyBucketReservedForADifferentSource() {
        var click = new TaskRunner.Task("scoop", TaskRunner.TaskKind.USE_ITEM, "bucket", 1, BlockPos.ORIGIN, true, "model");
        var named = new TaskRunner.Task("water", TaskRunner.TaskKind.FILL_WATER, "water", 1, BlockPos.ORIGIN, true, "model");
        var any = new TaskRunner.Task("water", TaskRunner.TaskKind.FILL_WATER, "water", 1, null, true, "model");
        assertTrue(WaterSearch.reserved(List.of(click)));
        assertFalse(WaterSearch.reserved(List.of(named)));
        assertFalse(WaterSearch.reserved(List.of(any)));
    }

    @Test
    void auditoryBearingExpiresWithTimeOrTravel() {
        var heard = new Perception.WaterSound(new Perception.AudioCue("water", "E", 0, "close", 100), BlockPos.ORIGIN);
        assertEquals("E", heard.nearby(BlockPos.ORIGIN.north(3), 110).direction());
        assertNull(heard.nearby(BlockPos.ORIGIN.west(20), 110));
        assertNull(heard.nearby(BlockPos.ORIGIN, 400));
    }

    @Test
    void runningWaterGuidesTheFirstLookAndARealDryFrontierNotAnInvisibleCavity() {
        var feet = new BlockPos(0, -20, 0);
        var east = feet.east(12);
        var west = feet.west(7);
        var openings = List.of(opening(east), opening(west));
        var search = new WaterSearch();
        var dry = Set.of(east, west);
        for (int tick = 1; tick <= 40; tick++) {
            var cue = new Perception.AudioCue("water", "E", 0, "close", tick);
            var action = search.scout(feet, 45, 2200, true, cue, tick, openings, p -> p, dry::contains);
            if (action == WaterSearch.Scout.WALK) break;
            assertEquals(WaterSearch.Scout.LOOK, action);
            assertEquals(-90, search.scanYaw());
            assertNull(search.frontier());
        }
        assertEquals(east, search.frontier());
        search.endLeg(false);
        assertEquals(WaterSearch.Scout.WALK, search.scout(feet, 45, 2200, true, null, 50, openings, p -> p, dry::contains));
        assertEquals(west, search.frontier());
    }

    @Test
    void aDeepCaveGetsAnOpticalSweepThenAReachablePassageBeforeConsideringAnAscent() {
        var feet = new BlockPos(0, -40, 0);
        var passage = feet.north(11);
        var openings = List.of(opening(feet.east(5)), opening(passage));
        int cost = WaterSearch.ascentCost(feet.getY(), 0, true);
        var search = new WaterSearch();
        var action = WaterSearch.Scout.LOOK;
        for (int tick = 1; action == WaterSearch.Scout.LOOK && tick < 50; tick++) {
            action = search.scout(feet, 10, cost, true, null, tick, openings, p -> p, passage::equals);
        }
        assertEquals(WaterSearch.Scout.WALK, action);
        assertEquals(passage, search.frontier());
        assertEquals(WaterSearch.Scout.DEFER, search.scout(feet, 10, cost, true, null, 60, openings, p -> p, p -> false));
        assertNull(search.frontier());
    }

    @Test
    void aNearbyDaylitExitBeatsUnpromptedCaveTravelButNotRunningWaterOnADryTread() {
        var feet = new BlockPos(0, 60, 0);
        var tread = feet.north(6);
        var search = new WaterSearch();
        int cost = WaterSearch.ascentCost(feet.getY(), 12, true);
        var openings = List.of(opening(feet.south(18)));
        var action = WaterSearch.Scout.LOOK;
        for (int tick = 1; action == WaterSearch.Scout.LOOK && tick < 50; tick++) {
            action = search.scout(feet, 10, cost, true, null, tick, openings, p -> p, p -> true);
        }
        assertEquals(WaterSearch.Scout.SURFACE, action);
        var cue = new Perception.AudioCue("water", "N", -Math.PI / 2, "close", 65);
        for (int tick = 65; tick < 95; tick++) {
            action = search.scout(feet, 10, cost, true, cue, tick, openings, p -> p, tread::equals);
            if (action != WaterSearch.Scout.LOOK) break;
        }
        assertEquals(WaterSearch.Scout.WALK, action);
        assertEquals(tread, search.frontier());
    }

    @Test
    void aFlowGradientSuggestsAGlanceNotAnUnseenDestination() {
        var lip = BlockPos.ORIGIN;
        var flow = Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 2);
        var known = Map.of(lip, flow, lip.east(), flow.with(FluidBlock.LEVEL, 4));
        var gaze = WaterSearch.upstreamGaze(lip, flow, known::get);
        assertTrue(gaze.getX() < lip.getX());
        assertNull(known.get(gaze));
        assertEquals(lip, new WaterSearch().choose(lip.east(3), null, null, known.keySet(), known::get, true, 1));
    }

    @Test
    void hearingWaterWithoutAWitnessedTreadDoesNotAuthorizeBlindTravel() {
        var feet = new BlockPos(0, -36, 0);
        var search = new WaterSearch();
        var cue = new Perception.AudioCue("water", "E", 0, "close", 1);
        var action = WaterSearch.Scout.LOOK;
        for (int tick = 1; action == WaterSearch.Scout.LOOK && tick < 50; tick++) {
            action = search.scout(feet, 10, 3000, true, cue, tick, List.of(), p -> p, p -> false);
        }
        assertEquals(WaterSearch.Scout.DEFER, action);
        assertNull(search.frontier());
    }

    private static Perception.CaveSight opening(BlockPos pos) {
        return new Perception.CaveSight(pos, pos.getY(), 0, false, 1);
    }
}
