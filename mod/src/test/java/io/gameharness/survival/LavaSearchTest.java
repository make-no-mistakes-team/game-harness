package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class LavaSearchTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos feet = new BlockPos(-16, -45, 37);
    private final Perception sight = new Perception(null, false);
    private final LavaSearch search = new LavaSearch();

    private void tread(BlockPos pos) {
        sight.recordObserved(pos.down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(pos, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(pos.up(), Blocks.AIR.getDefaultState(), false);
    }

    private void hear(String category, BlockPos pos, double bearing, int tick) {
        var direction = Perception.quantizeCompass8(Math.cos(bearing), Math.sin(bearing));
        sight.hear(new Perception.AudioCue(category, direction, bearing, "close", tick), pos);
    }

    private BlockPos brokenBank() {
        var source = feet.east(20).down();
        for (int i = 0; i < 10; i++) sight.recordObserved(source.south(i), Blocks.LAVA.getDefaultState(), false);
        for (int i = 0; i <= 9; i++) tread(feet.east(i));
        // A visible dock does not make the intervening gap walkable.
        tread(feet.east(18));
        return source;
    }

    @Test void recordingAnUnresolvedSourceDoesNotRevealTheBlockAboveIt() {
        var point = feet.east().down();
        sight.recordObserved(feet.east(42), Blocks.LAVA.getDefaultState(), false);
        sight.recordObserved(feet.west(), Blocks.LAVA.getDefaultState().with(FluidBlock.LEVEL, 4), false);
        var out = new com.google.gson.JsonObject();
        BehaviorTracer.recordBank(out, sight, feet);
        assertEquals(0, out.get("nearbySources").getAsInt());
        assertFalse(out.has("nearestSource"));
        sight.recordObserved(point, Blocks.LAVA.getDefaultState(), false);
        BehaviorTracer.recordBank(out, sight, feet);
        assertEquals(1, out.get("nearbySources").getAsInt());
        assertEquals("unknown", out.get("aboveSource").getAsString());
        assertNull(sight.getObserved(point.up()));
        sight.recordObserved(point.up(), Blocks.DEEPSLATE.getDefaultState(), false);
        BehaviorTracer.recordBank(out, sight, feet);
        assertEquals("deepslate", out.get("aboveSource").getAsString());
    }

    @Test void theFirstDryStepCanBackAwayFromALowerPoolButNotGoBackToItsRim() {
        var lip = feet.south().down();
        tread(feet);
        tread(feet.north());
        sight.recordObserved(lip, Blocks.LAVA.getDefaultState(), false);
        var away = new LavaApproach(feet, feet.north(), 100, Set.of());
        var dry = PortalWorksite.walks(PortalCaster.observedProbe(sight), feet, 1);
        var step = PortalWorksite.path(dry, feet.north());
        assertTrue(away.admit(sight, step, 100, 0), away::refusal);
        away.observe(feet.north());
        assertTrue(away.retreatSafe(sight));
        var closer = new LavaApproach(feet.north(), feet, 120, Set.of());
        var back = PortalWorksite.walks(PortalCaster.observedProbe(sight), feet.north(), 1);
        assertFalse(closer.admit(sight, PortalWorksite.path(back, feet), 120, 0));
        sight.recordObserved(lip.up(), Blocks.LAVA.getDefaultState(), false);
        assertFalse(away.retreatSafe(sight));
    }

    @Test void approachABankInWitnessedStagesBeforeRejectingTheCostOfTheFinalRoute() {
        var source = brokenBank();
        var near = feet.east(9);
        var preview = search.opportunity(sight, feet, 100, true);
        assertTrue(preview.available());
        assertEquals(10, preview.sources());
        assertEquals(near, preview.stand());
        var first = search.next(sight, feet, null, 100, true);
        assertTrue(first.approach());
        assertFalse(search.options(true).allowTerrainDigging());
        assertFalse(search.options(true).allowDigging());
        var steps = search.takeWalk(feet);
        assertNotNull(steps);
        assertEquals(near, steps.bestNode());
        assertTrue(search.admit(sight, steps, 100, 0));
        for (int i = 1; i <= 9; ++i) {
            assertSame(first, search.next(sight, feet.east(i), null, 100 + 6 * i, true));
        }
        inspect(first);
        for (int i = 10; i < 18; i++) tread(feet.east(i));
        var close = search.next(sight, near, null, 200, true);
        assertFalse(close.approach());
        assertTrue(close.stand().getSquaredDistance(source) <= 10);
        var walk = search.takeWalk(near);
        assertNotNull(walk);
        assertTrue(search.admit(sight, walk, 201, 0));
        assertTrue(walk.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
    }

    @Test void repeatedLooksAcrossTheSameGapCannotPayForAnotherTrip() {
        brokenBank();
        var lead = search.next(sight, feet, null, 100, true);
        assertTrue(lead.approach());
        inspect(lead);
        for (int tick = 121; tick <= 141; tick++) {
            var other = search.next(sight, feet, null, tick, true);
            if (other == null) return;
            assertTrue(other.stand().getSquaredDistance(lead.stand()) >= 9);
            search.retire();
        }
        fail("repeatedly priced a failed view of the same pool");
    }

    @Test void aLostStepRevokesTheShorterApproachAndAnObservedWallIsNotAView() {
        brokenBank();
        var view = search.next(sight, feet, null, 100, true);
        assertEquals(feet.east(9), view.stand());
        var walk = search.takeWalk(feet);
        sight.recordObserved(feet.east(4).down(), Blocks.LAVA.getDefaultState(), false);
        assertFalse(search.admit(sight, walk, 101, 100));
        search.retire();
        for (int z = -1; z < 11; z++) for (int y = -1; y < 4; y++)
            sight.recordObserved(feet.east(12).south(z).up(y), Blocks.DEEPSLATE.getDefaultState(), false);
        var other = search.next(sight, feet, null, 160, true);
        assertTrue(other == null || other.stand().getX() > feet.getX() + 12);
        assertNull(search.takeWalk(feet), "a remote ray through the wall cannot promote the old trail");
    }

    @Test void aFailedApproachCannotSpendEveryViewOfAPoolBeforeTheWalkIsKnown() {
        brokenBank();
        for (int i = 0; i <= 8; ++i)
            sight.recordObserved(feet.east(i + 1).down(), Blocks.AIR.getDefaultState(), false);
        for (int attempt = 0; attempt < 5; attempt++) {
            if (search.next(sight, feet, null, 100 + attempt, true) == null) break;
            search.retire();
        }
        for (int i = 1; i <= 18; i++) tread(feet.east(i));
        var connection = search.next(sight, feet, null, 140, true);
        assertNotNull(connection);
        assertEquals(10, search.opportunity(sight, feet, 140, true).sources());
        var walk = search.takeWalk(feet);
        assertNotNull(walk);
        assertTrue(search.admit(sight, walk, 141, 0));
        search.retire();
        var after = search.next(sight, feet, null, 150, true);
        assertTrue(after == null || !connection.stand().equals(after.stand()));
    }

    private void inspect(LavaSearch.Lead lead) {
        for (int i = 0; i < 14; i++) assertTrue(search.arrived(lead.stand()));
        assertNull(search.active());
    }

    @Test void spentTrickleCannotMaskAnIndependentBearingEvenWhenTheTrickleIsLouder() {
        var trickle = feet.east(4).down();
        var east = feet.east(2);
        var west = feet.west(6);
        sight.recordObserved(trickle, Blocks.LAVA.getDefaultState(), false);
        tread(east);
        tread(west);
        var lead = search.next(sight, feet, null, 50, false);
        assertEquals(east, lead.stand());
        inspect(lead);
        assertFalse(search.opportunity(sight, feet, 71, false).available());
        hear("lava", feet, Math.PI, 72);
        for (int tick = 73; tick <= 120; tick++) hear("lava", feet, 0, tick);
        assertEquals(2, sight.recentLavaSounds(feet, 120).size());
        assertEquals(2, sight.recentAudioCues(120).size());
        assertEquals(Math.PI, search.bearing(sight, feet, 120));
        var offer = search.opportunity(sight, feet, 120, false);
        assertEquals("sound", offer.method());
        assertEquals(west, offer.stand());
        lead = search.next(sight, feet, sight.recentLavaSound(feet, 120), 120, false);
        assertTrue(lead.audio());
        assertEquals(offer.stand(), lead.stand());
        inspect(lead);
        hear("lava", feet, Math.PI, 170);
        assertNull(search.next(sight, feet, null, 170, false));
        assertNull(search.bearing(sight, feet, 170));
        assertEquals(Set.of(trickle), sight.observedLava());
        assertNull(sight.getObserved(lead.focus()));
    }

    @Test void aDelayedOrderCannotRestartAnAlreadyPassedSoundProbe() {
        hear("lava", feet, 0, 100);
        assertNull(search.next(sight, feet.east(8), null, 150, true));
        assertNull(search.bearing(sight, feet.east(8), 150));
        hear("lava", feet.east(7), Math.PI / 2, 151);
        var lead = search.next(sight, feet.east(8), null, 152, true);
        assertTrue(lead.stand().getZ() > feet.getZ());
    }

    @Test void soundPreservesTheListenerAndSupportsNewHeightsWithoutInventingASourceHeight() {
        hear("lava", feet, 0, 100);
        var lookout = feet.east(6).up(2);
        tread(lookout);
        var lead = search.next(sight, feet.south(2), null, 101, true);
        assertEquals(lookout, lead.stand());
        inspect(lead);
        hear("lava", feet, 0, 140);
        assertNull(search.next(sight, feet, null, 141, true));
        hear("lava", feet.down(3), 0, 142);
        var lower = feet.down(3).east(5);
        tread(lower);
        var next = search.next(sight, feet, null, 143, true);
        assertEquals(lower, next.stand());
        assertTrue(sight.observedLava().isEmpty());
    }

    @Test void repeatedPopsDoNotBuyAnotherExcavationButAFreshDirectionDoes() {
        for (int i = 0; i < 3; i++) {
            hear("lava", feet, 0, 100 + i);
            var view = search.next(sight, feet, null, 100 + i, true);
            assertNotNull(view);
            assertTrue(view.stand().getX() > feet.getX());
            search.retire();
        }
        hear("lava", feet, 0, 104);
        assertFalse(search.available(sight, feet, 105));
        hear("lava", feet, Math.PI, 106);
        assertTrue(search.next(sight, feet, null, 106, true).stand().getX() < feet.getX());
        sight.resetForLife();
        assertNull(search.next(sight, feet, null, 107, true));
        assertTrue(sight.recentLavaSounds(feet, 107).isEmpty());
    }

    @Test void alternateStandAndNewlyExposedSourcesRemainAvailableAfterABlockedApproach() {
        var source = feet.north(5).down();
        sight.recordObserved(source, Blocks.LAVA.getDefaultState(), false);
        tread(source.south(2).up());
        tread(source.east(3).up());
        var first = search.next(sight, feet, null, 100, false);
        search.retire();
        var other = search.next(sight, feet, null, 110, false);
        assertNotEquals(first.stand(), other.stand());
        search.retire();
        assertNull(search.next(sight, feet, null, 120, false));
        for (int i = 1; i < 8; i++) sight.recordObserved(source.west(i), Blocks.LAVA.getDefaultState(), false);
        assertEquals(8, search.opportunity(sight, feet, 130, false).sources());
        assertNotNull(search.next(sight, feet, null, 130, false));
    }

    @Test void countSeparateShelvesAndDistinguishABoundedPatchFromAnUnseenEdge() {
        for (int i = 0; i < 5; i++) {
            sight.recordObserved(feet.east(3 + i).down(), Blocks.LAVA.getDefaultState(), false);
            sight.recordObserved(feet.east(3 + i).up(2), Blocks.LAVA.getDefaultState(), false);
        }
        assertEquals(5, LavaSearch.bestClusterSize(sight, feet, 32));
        assertEquals(0, LavaSearch.bestClusterSize(sight, feet, 2));
        for (var cell : sight.observedLava()) {
            for (var side : Direction.Type.HORIZONTAL) {
                if (!sight.observedLava().contains(cell.offset(side)))
                    sight.recordObserved(cell.offset(side), Blocks.STONE.getDefaultState(), false);
            }
        }
        assertFalse(search.opportunity(sight, feet, 100, true).available());
        assertNull(search.next(sight, feet, null, 100, true));
    }

    // The dry route initially moves away from the pool to get around a spur.
    private BlockPos spur() {
        for (var pos : List.of(feet, feet.south(), feet.south().east(), feet.south().east(2), feet.east(2))) tread(pos);
        for (int i = 2; i < 10; i++) sight.recordObserved(feet.east(i).north(3).down(), Blocks.LAVA.getDefaultState(), false);
        return feet.east(2);
    }

    private Pathfinder.Plan path(BlockPos from, BlockPos to) {
        return new Pathfinder().search(sight, null, from, Pathfinder.Goal.near(to, 0), search.options(false));
    }

    @Test void eightObservedSourcesCanEarnAWholeInspectionAroundASpurThroughASafeInterruption() {
        var stand = spur();
        var offer = search.opportunity(sight, feet, 100, false);
        assertEquals(8, offer.sources());
        assertEquals(stand, offer.stand());
        var lead = search.next(sight, feet, null, 100, false);
        var plan = path(feet, stand);
        assertEquals(4, plan.steps().size());
        assertTrue(search.admit(sight, plan, 100, 0));
        assertFalse(search.arrived(feet.east()));
        var detour = feet.south();
        hear("lava", detour, Math.PI, 115);
        assertSame(lead, search.next(sight, detour, null, 150, false));
        var resumed = path(detour, stand);
        assertTrue(search.admit(sight, resumed, 150, 0));
        for (var step : resumed.steps()) assertSame(lead, search.next(sight, step.to(), null, 180, false));
        inspect(lead);
        assertEquals(8, LavaSearch.bestClusterSize(sight, feet, 32));
        assertFalse(search.opportunity(sight, stand, 200, false).available());
    }

    @Test void anOffAxisTreadAndANewHeightAreDifferentWaysToCheckTheSameEdge() {
        var source = feet.north(6).down();
        var oblique = source.south(3).east().up();
        sight.recordObserved(source, Blocks.LAVA.getDefaultState(), false);
        tread(oblique);
        var view = search.next(sight, feet, null, 100, false);
        assertEquals(oblique, view.stand());
        inspect(view);
        assertNull(search.next(sight, feet, null, 120, false));
        var ledge = oblique.west().up(2);
        tread(ledge);
        assertEquals(ledge, search.next(sight, feet, null, 121, false).stand());
    }

    @Test void aWallAcrossTheSightLineMovesTheQuestionToAnotherAngle() {
        var source = feet.north(6).down();
        var other = source.east(4).up();
        sight.recordObserved(source, Blocks.LAVA.getDefaultState(), false);
        tread(source.south(4).up());
        tread(other);
        for (int y = 0; y <= 4; y++) sight.recordObserved(source.south(2).up(y), Blocks.STONE.getDefaultState(), false);
        assertEquals(other, search.next(sight, feet, null, 100, false).stand());
    }

    @Test void aDefensiveSidestepCanRejoinWithoutAbandoningTheInvestigation() {
        var stand = spur();
        var lead = search.next(sight, feet, null, 100, false);
        assertTrue(search.admit(sight, path(feet, stand), 100, 0));
        var side = feet.west();
        tread(side);
        assertSame(lead, search.next(sight, side, null, 120, false));
        var resumed = path(side, stand);
        assertTrue(search.admit(sight, resumed, 120, 0));
        sight.recordObserved(side.up(), Blocks.STONE.getDefaultState(), false);
        assertFalse(search.admit(sight, resumed, 125, 0));
    }

    @Test void aLostReturnTreadOrSpentBudgetVetoesTheRemainingSteps() {
        var stand = spur();
        search.next(sight, feet, null, 100, false);
        var plan = path(feet, stand);
        assertTrue(search.admit(sight, plan, 100, 0));
        search.next(sight, feet.south().east(), null, 125, false);
        sight.recordObserved(feet.south().down(), Blocks.AIR.getDefaultState(), false);
        assertFalse(search.admit(sight, plan, 125, 0));
        tread(feet.south());
        assertTrue(search.admit(sight, plan, 130, 0));
        assertFalse(search.admit(sight, plan, 620, 0), "include the return and inspection before proceeding");
    }

    @Test void aShortProbeNeedsARefugeToolReserveAndACompleteRoute() {
        hear("lava", feet, 0, 100);
        var lead = search.next(sight, feet, null, 100, true);
        var stand = lead.stand();
        var steps = new java.util.ArrayList<Pathfinder.Step>();
        for (int i = 1; i <= 6; i++) {
            var next = feet.east(i);
            steps.add(new Pathfinder.Step(next.west(), next, Pathfinder.MoveKind.DIG_WALK,
                List.of(next, next.up()), List.of(), 45));
        }
        var plan = new Pathfinder.Plan(steps, true, stand, false);
        assertFalse(search.admit(sight, plan, 100, 30));
        tread(feet);
        assertFalse(search.admit(sight, new Pathfinder.Plan(steps, false, stand, false), 101, 30));
        assertFalse(search.admit(sight, plan, 102, 12));
        assertTrue(search.admit(sight, plan, 103, 30));
        sight.recordObserved(feet.east(4).up(2), Blocks.WATER.getDefaultState(), false);
        assertFalse(search.admit(sight, plan, 104, 30));
    }

    @Test void olderWaterCueCanStillLeadToAnObservedTreadWhenTheLatestHasNone() {
        sight.enterDimension(World.OVERWORLD);
        var water = new WaterSearch();
        hear("water", feet, Math.PI, 99);
        hear("water", feet, 0, 100);
        var player = feet.south(3);
        var tread = feet.west(6);
        for (int tick = 100; tick < 140; tick++) {
            var cue = water.cue(sight, player, tick);
            var result = water.scout(player, 0, 1900, true, cue, tick, List.of(), p -> p, tread::equals);
            if (result == WaterSearch.Scout.WALK) break;
            assertEquals(WaterSearch.Scout.LOOK, result);
        }
        assertEquals(tread, water.frontier());
        sight.enterDimension(World.NETHER);
        assertNull(water.cue(sight, player, 145));
        assertNull(water.frontier());
    }

    @Test void checkingASoundDoesNotEntitleAnotherProbeBackAlongTheSameStair() {
        tread(feet);
        var tip = feet.east(6);
        tread(tip);
        hear("lava", feet, 0, 100);
        inspect(search.next(sight, feet, null, 100, false));
        hear("lava", tip, Math.PI, 160);
        assertNull(search.next(sight, tip, null, 161, false));
        var cross = tip.south(5);
        tread(cross);
        hear("lava", tip, Math.PI / 2, 170);
        assertEquals(cross, search.next(sight, tip, null, 171, false).stand());
    }

    @Test void lookingAwayInMidairDoesNotConsumeAnInspection() {
        var lava = feet.east(4).down();
        sight.recordObserved(lava, Blocks.LAVA.getDefaultState(), false);
        tread(feet);
        var lead = search.next(sight, feet, null, 100, false);
        Vec3d eye = Vec3d.ofBottomCenter(feet).add(0, 1.62, 0);
        Vec3d toward = Vec3d.ofCenter(lava).subtract(eye).normalize();
        for (int i = 0; i < 20; i++)
            assertTrue(search.inspect(sight, feet, i >= 10, eye, i >= 10 ? toward.negate() : toward));
        assertSame(lead, search.active());
        for (int i = 0; i < 14; i++) assertTrue(search.inspect(sight, feet, true, eye, toward));
        assertNull(search.active());
    }

    @Test void fragmentedFlowDoesNotBuyRepeatedDownstreamViewsButAHigherLipReopens() {
        var flow = Blocks.LAVA.getDefaultState().with(FluidBlock.LEVEL, 4);
        var top = feet.east(4);
        sight.recordObserved(top, flow, false);
        tread(top.west(2).up());
        inspect(search.next(sight, feet, null, 100, false));
        for (int y = 2; y <= 8; y += 2) {
            var lower = top.down(y).north(y);
            sight.recordObserved(lower, flow, false);
            tread(lower.west(2).up());
        }
        var offer = search.opportunity(sight, feet, 120, false);
        assertFalse(offer.available());
        assertTrue(offer.reason().contains("upper flow"));
        assertTrue(LavaSearch.explainedGlow(sight, top.west(6)));
        assertFalse(LavaSearch.explainedGlow(sight, feet.west(10)));
        sight.recordObserved(top.up(3), flow, false);
        tread(top.west(2).up(4));
        assertEquals(top.up(3), search.next(sight, feet, null, 140, false).focus());
    }

    @Test void aConnectedLowerRimBeatsLookingDownFromAboveButAnIsolatedLedgeIsNotARoute() {
        var low = feet.east(4).down(4);
        for (int i = 0; i <= 4; i++) {
            var step = feet.east(i).down(i);
            tread(step);
            sight.recordObserved(step.up(2), Blocks.AIR.getDefaultState(), false);
        }
        for (int i = 2; i < 16; i++) sight.recordObserved(feet.east(i).north(4).down(5),
            Blocks.LAVA.getDefaultState(), false);
        var view = search.next(sight, feet, null, 100, true);
        assertEquals(low, view.stand());
        var plan = search.takeWalk(feet);
        assertNotNull(plan);
        assertEquals(4, plan.steps().size());
        assertTrue(plan.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        assertTrue(search.admit(sight, plan, 100, 0));
        sight.recordObserved(feet.east(3).down(4), Blocks.AIR.getDefaultState(), false);
        assertFalse(search.admit(sight, plan, 101, 0));
        var alternative = new LavaSearch().next(sight, feet, null, 102, true);
        assertNotNull(alternative);
        assertNotEquals(low, alternative.stand());
        assertEquals(feet.east(2).down(2), alternative.stand());
    }

    @Test void moreCellsInAnAlreadyLargePatchDoNotResetTheSameViewButAnotherShelfRemainsUseful() {
        var rim = feet.east(3).down();
        for (int i = 0; i < 12; i++) sight.recordObserved(rim.east(i), Blocks.LAVA.getDefaultState(), false);
        tread(feet);
        var view = search.next(sight, feet, null, 100, false);
        assertEquals(feet, view.stand());
        inspect(view);
        sight.recordObserved(rim.east(12), Blocks.LAVA.getDefaultState(), false);
        assertNull(search.next(sight, feet, null, 117, false));
        var second = rim.east(2).north(2).up(2);
        tread(second);
        assertEquals(second, search.next(sight, feet, null, 120, false).stand());
    }

    private boolean advertisesBank(BlockPos from) {
        for (var entry : sight.travelLeadsFrom(from).getAsJsonArray("nearest")) {
            if ("lava_bank_clue".equals(entry.getAsJsonObject().get("kind").getAsString())) return true;
        }
        return false;
    }

    @Test void aSmallBoundedPoolDoesNotBuyAnotherTripOnLeavingLocalRange() {
        var bank = feet.east(5).down();
        var away = bank.west(33);
        for (int x = 0; x < 4; x++) sight.recordObserved(bank.east(x), Blocks.LAVA.getDefaultState(), false);
        assertTrue(advertisesBank(away));
        for (var p : sight.observedLava()) for (var side : Direction.Type.HORIZONTAL) {
            if (!sight.observedLava().contains(p.offset(side)))
                sight.recordObserved(p.offset(side), Blocks.STONE.getDefaultState(), false);
        }
        assertFalse(search.opportunity(sight, feet, 100, true).available());
        assertNull(search.next(sight, feet, null, 100, true));
        assertFalse(advertisesBank(away));
    }

    @Test void checkingTheOnlyKnownViewSuppressesTheSameDistantBank() {
        var bank = feet.east(5).down();
        for (int x = 0; x < 4; x++) sight.recordObserved(bank.east(x), Blocks.LAVA.getDefaultState(), false);
        tread(feet.east(2));
        inspect(search.next(sight, feet, null, 50, false));
        assertFalse(search.opportunity(sight, feet, 90, false).available());
        assertFalse(advertisesBank(bank.west(33)));
    }

    @Test void aDifferentRimOrAnExtraSourceCanStillEarnATrip() {
        var bank = feet.east(5).down();
        var away = bank.west(33);
        for (int x = 0; x < 4; x++) sight.recordObserved(bank.east(x), Blocks.LAVA.getDefaultState(), false);
        tread(feet.east(2));
        inspect(search.next(sight, feet, null, 50, false));
        sight.observedLava().clear();
        assertFalse(advertisesBank(away));
        tread(bank.south(3).up());
        assertTrue(advertisesBank(away));
        assertTrue(sight.observedLava().isEmpty());
        sight.recordObserved(bank.south(3), Blocks.AIR.getDefaultState(), false);
        assertFalse(advertisesBank(away));
        sight.recordObserved(bank.east(4), Blocks.LAVA.getDefaultState(), false);
        assertTrue(advertisesBank(away));
        assertEquals(Set.of(bank.east(4)), sight.observedLava());
        sight.recordObserved(bank.east(4), Blocks.AIR.getDefaultState(), false);
        assertFalse(advertisesBank(away));
        sight.resetForLife();
        assertTrue(advertisesBank(away));
    }

    @Test void aSpentRimDoesNotMaskAnotherShelfOrAnIndependentPatch() {
        var bank = feet.east(5).down();
        var away = bank.west(33);
        for (int x = 0; x < 4; x++) sight.recordObserved(bank.east(x), Blocks.LAVA.getDefaultState(), false);
        tread(feet.east(2));
        inspect(search.next(sight, feet, null, 50, false));
        for (var other : List.of(bank.up(7), bank.south(15))) {
            for (int x = 0; x < 4; x++) sight.recordObserved(other.east(x), Blocks.LAVA.getDefaultState(), false);
            var clues = sight.travelLeadsFrom(away).getAsJsonArray("nearest");
            assertEquals(1, clues.size());
            var clue = clues.get(0).getAsJsonObject();
            assertEquals("lava_bank_clue", clue.get("kind").getAsString());
            assertEquals(other.getY(), clue.get("y").getAsInt());
            assertEquals(other.getZ(), clue.get("z").getAsInt());
            for (int x = 0; x < 4; x++) sight.recordObserved(other.east(x), Blocks.AIR.getDefaultState(), false);
        }
    }

    @Test void fourInspectionsExhaustThisBankUntilMoreSourcesAreSeen() {
        var bank = feet.east(5).down();
        var away = bank.west(33);
        for (int x = 0; x < 4; x++) sight.recordObserved(bank.east(x), Blocks.LAVA.getDefaultState(), false);
        for (var edge : List.of(bank.west(3), bank.east(6), bank.north(3), bank.south(3))) tread(edge.up());
        var at = feet;
        for (int i = 0; i < 4; i++) {
            var lead = search.next(sight, at, null, 50 + 50 * i, false);
            assertNotNull(lead);
            inspect(lead);
            at = lead.stand();
        }
        assertFalse(search.opportunity(sight, at, 255, false).available());
        assertFalse(advertisesBank(away));
        sight.recordObserved(bank.east(4), Blocks.LAVA.getDefaultState(), false);
        assertTrue(advertisesBank(away));
        assertTrue(search.opportunity(sight, at, 260, false).available());
    }
}
