package io.gameharness.survival;

import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class WaterSearchTest {
    @BeforeAll
    static void bootstrapBlocks() {
        VanillaTags.load();
    }

    @Test
    void anOccludedSourceBeatsFlowAndASecondStanceBeatsAbandoningTheCave() {
        BlockPos feet = new BlockPos(77, -43, -138);
        BlockPos source = feet.south(12).up(2);
        var known = Map.of(feet.east(), Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 4),
            source, Blocks.WATER.getDefaultState());
        var search = new WaterSearch();
        assertEquals(source, search.choose(feet, null, null, known.keySet(), known::get));
        var blindBank = source.west(2);
        assertTrue(search.stance(source, blindBank, p -> true).isSatisfied(blindBank.getX(), blindBank.getY(), blindBank.getZ()));
        assertTrue(search.changeBank(blindBank));
        var next = search.stance(source, blindBank, p -> true);
        assertFalse(next.isSatisfied(blindBank.getX(), blindBank.getY(), blindBank.getZ()));
        assertTrue(next.isSatisfied(source.getX() + 1, source.getY(), source.getZ()));
        search.reject(source);
        assertEquals(feet.east(), search.choose(feet, null, null, known.keySet(), known::get));
        assertFalse(WaterSearch.source(known.get(feet.east())));
    }

    @Test
    void ownPourRemainsALandmarkWhenOnlyDownstreamFlowIsInView() {
        BlockPos feet = new BlockPos(75, -37, -140);
        BlockPos pour = feet.south(12);
        var known = Map.of(feet.east(), Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 3));
        var search = new WaterSearch();
        assertEquals(pour, search.choose(feet, pour, null, known.keySet(), known::get));
        search.reject(pour);
        assertEquals(feet.east(), search.choose(feet, pour, null, known.keySet(), known::get));
        search.reject(feet.east());
        assertNull(search.choose(feet, pour, null, known.keySet(), known::get));
    }

    @Test
    void aNamedBankIsAnInspectionOrderNotPermissionToScoopOrToSubstituteAnotherPool() {
        var feet = new BlockPos(0, -20, 0);
        var bank = feet.west(20);
        var known = Map.of(feet.east(), Blocks.WATER.getDefaultState());
        var search = new WaterSearch();
        assertEquals(bank, search.choose(feet, null, bank, known.keySet(), known::get));
        assertFalse(WaterSearch.source(known.get(bank)));
        search.reject(bank);
        assertNull(search.choose(feet, null, bank, known.keySet(), known::get));
        assertEquals(feet.east(), search.choose(feet, null, null, known.keySet(), known::get));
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
        assertEquals(upper, search.choose(feet, null, null, known.keySet(), known::get));
        assertTrue(WaterSearch.stream(known.get(upper)));
        assertFalse(WaterSearch.source(known.get(upper)));
        search.reject(upper);
        assertEquals(lower, search.choose(feet, null, null, known.keySet(), known::get));
    }

    @Test
    void aSourceStaysLockedWhenAnotherBankGetsSlightlyCloserButNotAfterItDries() {
        var feet = BlockPos.ORIGIN;
        var left = feet.west(8);
        var right = feet.east(9);
        var known = Map.of(left, Blocks.WATER.getDefaultState(), right, Blocks.WATER.getDefaultState());
        var search = new WaterSearch();
        assertEquals(left, search.choose(feet, null, null, known.keySet(), known::get));
        assertEquals(left, search.choose(feet.east(2), null, null, known.keySet(), known::get));
        assertEquals(right, search.choose(feet.east(2), null, null, known.keySet(),
            pos -> pos.equals(left) ? Blocks.AIR.getDefaultState() : known.get(pos)));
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
        assertTrue(WaterSearch.reserved(List.of(named)));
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
        assertEquals(lip, new WaterSearch().choose(lip.east(3), null, null, known.keySet(), known::get));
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
