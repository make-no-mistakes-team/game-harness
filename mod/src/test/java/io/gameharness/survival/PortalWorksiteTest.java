package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.PortalCaster.ShoreSite;
import io.gameharness.survival.PortalWorksite.Method;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.Test;

final class PortalWorksiteTest {
    private static final BlockPos FEET = new BlockPos(0, -53, 0);
    private static final ShoreSite PAD = new ShoreSite(FEET.add(-1, 0, 2), Direction.EAST, Direction.SOUTH);

    private static final class Bank implements PortalCaster.CellProbe {
        final Set<BlockPos> lava = new HashSet<>();
        final Set<BlockPos> gaps = new HashSet<>();
        final Set<BlockPos> rock = new HashSet<>();
        final Set<BlockPos> protectedBlocks = new HashSet<>();

        @Override public boolean isStillLava(BlockPos p) { return lava.contains(p); }
        @Override public boolean isSolid(BlockPos p) {
            return !lava.contains(p) && !gaps.contains(p) && (p.getY() < FEET.getY() || rock.contains(p));
        }
        @Override public boolean isPassableAir(BlockPos p) { return !isSolid(p) && !lava.contains(p); }
        @Override public boolean isClearableDryBlock(BlockPos p) { return isSolid(p) && !protectedBlocks.contains(p); }
    }

    @Test void walkAroundTheGuideAvoidsAnUnusableDescentBesideLava() {
        VanillaTags.load();
        var rock = net.minecraft.block.Blocks.STONE.getDefaultState();
        var air = net.minecraft.block.Blocks.AIR.getDefaultState();
        var lava = net.minecraft.block.Blocks.LAVA.getDefaultState();
        for (var side : Direction.Type.HORIZONTAL) {
            var site = new ShoreSite(FEET, side.rotateYCounterclockwise(), side);
            var fall = new ShoreWaterfall(site);
            var sight = new Perception(null, false);
            for (int x = -3; x <= 6; x++) for (int z = -4; z <= 3; z++) {
                var p = FEET.offset(site.along(), x).offset(side, z);
                sight.recordObserved(p, z >= 0 ? lava : rock, false);
                for (int y = 1; y <= 5; y++) sight.recordObserved(p.up(y), air, false);
            }
            for (var p : site.interiorCells()) sight.recordObserved(p, air, false);
            for (var p : java.util.List.of(site.a1().down(), site.a2().down(), site.a0(), site.a3(),
                    fall.pad().down(), fall.alternate().down())) sight.recordObserved(p, rock, false);
            for (var p : fall.supports()) if (!p.equals(fall.arm())) sight.recordObserved(p, rock, false);
            var start = site.a0().offset(site.shore()).up(2);
            var goal = PortalWorksite.dryApproach(sight, fall.pad());
            var wrong = new Pathfinder.Step(start, site.a0().up(), Pathfinder.MoveKind.DROP,
                java.util.List.of(), java.util.List.of(), 8);
            assertFalse(goal.allowsStep(wrong));
            var plan = new Pathfinder().search(sight, null, start, goal,
                new Pathfinder.Options(false, false, false, false, false, true, 1, 0));
            assertTrue(plan.complete(), plan::toString);
            assertEquals(fall.pad(), plan.bestNode());
            assertTrue(plan.steps().stream().allMatch(goal::allowsStep));
        }
    }

    @Test void aGlimpseFromAnOverhangDoesNotCompleteTheStepDown() {
        var executor = new RouteExecutor(null, null, null);
        var lower = FEET.down().south();
        var next = lower.south().up();
        var steps = java.util.List.of(
            new Pathfinder.Step(FEET, lower, Pathfinder.MoveKind.DROP, java.util.List.of(), java.util.List.of(), 8),
            new Pathfinder.Step(lower, next, Pathfinder.MoveKind.STEP_UP, java.util.List.of(), java.util.List.of(), 7));
        executor.setPlan(new Pathfinder.Plan(steps, true, next, false));
        assertFalse(executor.overLanding(FEET));
        assertTrue(executor.overLanding(lower.up()));
        assertFalse(executor.overLanding(lower));
        assertFalse(executor.overLanding(next));
        executor.clear();
        assertFalse(executor.overLanding(lower.up()));
        for (var kind : java.util.List.of(Pathfinder.MoveKind.STAIR_DOWN, Pathfinder.MoveKind.WALK)) {
            var step = new Pathfinder.Step(FEET, lower, kind, java.util.List.of(), java.util.List.of(), 8);
            executor.setPlan(new Pathfinder.Plan(java.util.List.of(step), true, lower, false));
            assertEquals(kind == Pathfinder.MoveKind.STAIR_DOWN, executor.overLanding(lower.up()));
            assertFalse(executor.overLanding(lower));
        }
    }

    @Test void newConstructionAllowsLocalWalksWithoutForgettingARejectedEdge() {
        var executor = new RouteExecutor(null, null, null);
        var caster = new PortalCaster(null, null, null, null, executor, null);
        var memory = executor.memory();
        var edge = new Pathfinder.Step(FEET, FEET.east(), Pathfinder.MoveKind.WALK,
            java.util.List.of(), java.util.List.of(), 4);
        memory.block(edge, 0);
        var fall = new ShoreWaterfall(PAD);
        var at = net.minecraft.util.math.Vec3d.ofBottomCenter(FEET);
        for (int tick = 1; tick < 140; tick++) {
            if (tick == 32) caster.placed(fall.step(), false);
            if (tick == 84) caster.placed(fall.baffle(), false);
            if (tick == 119) caster.placed(PAD.a1().down(), true);
            assertFalse(memory.stalled(at.add(tick % 10 * .2, 0, 0), true, tick));
        }
        assertTrue(memory.blocks(edge));
        int failures = 0;
        for (int tick = 140; tick < 243; tick++) {
            caster.placed(fall.baffle(), false);
            if (memory.stalled(at.add(tick % 10 * .2, 0, 0), true, tick)) failures++;
        }
        assertEquals(1, failures);
    }

    @Test void cliffObservationDoesNotAuthorizeClearingTheShoreFromAbove() {
        Bank bank = new Bank();
        for (int x = -4; x <= 4; x++) for (int z = 2; z < 9; z++) bank.lava.add(FEET.add(x, -1, z));
        assertNotNull(PortalCaster.findBestShoreSite(bank, bank.lava, FEET));
        var remote = PortalCaster.findBestShoreSiteDetailed(bank, bank.lava, FEET.up(26));
        assertNull(remote.site());
        assertFalse(remote.report().siteFound());
        assertTrue(remote.report().rejectedNearbyLava() > 0);
    }

    @Test void scatteredSourcesCanFeedASeparateMoldButUnreachableAndSpentLavaCannot() {
        Bank bank = new Bank();
        for (int z = -4; z <= 4; z += 2) {
            bank.lava.add(FEET.add(-5, -1, z));
            bank.gaps.add(FEET.add(6, -1, z));
            bank.lava.add(FEET.add(6, -2, z));
        }
        BlockPos distant = FEET.down(27);
        bank.lava.add(distant);
        assertNull(PortalCaster.findBestShoreSite(bank, bank.lava, FEET));
        var sources = PortalWorksite.sources(bank, bank.lava, FEET, Set.of());
        assertFalse(sources.containsKey(distant));
        var mold = PortalWorksite.findDry(bank, FEET, Method.MOLD, 11, Set.of());
        assertNotNull(mold);
        assertTrue(mold.enoughSources(sources.keySet()));
        var spent = PortalWorksite.sources(bank, bank.lava, FEET, Set.of(FEET.add(-5, -1, 0)));
        assertFalse(mold.enoughSources(spent.keySet()));
    }

    @Test void theShoreMustNotSpendAFrameOrBackstopSourceTwice() {
        Bank bank = new Bank();
        var s = new ShoreSite(PAD.a0().down(), PAD.along(), PAD.inward());
        for (int x = 0; x < 4; x++) for (int z = 0; z < 3; z++) bank.lava.add(s.a0().add(x, 0, z));
        var shore = PortalWorksite.shore(bank, s);
        assertFalse(shore.enoughSources(bank.lava));
        bank.lava.add(s.a0().add(0, -1, 5));
        bank.lava.add(s.a0().add(3, -1, 5));
        assertTrue(shore.enoughSources(bank.lava));
    }

    @Test void levelingPaysForNotchesButDoesNotAuthorizeAnUnsupportedPlatformOrUnsafeCut() {
        Bank bank = new Bank();
        BlockPos notch = PAD.a0().down().offset(PAD.inward());
        BlockPos raised = PAD.a1().up(2);
        bank.gaps.add(notch);
        bank.rock.add(raised);
        var site = PortalWorksite.dry(bank, PAD, Method.MOLD);
        assertNotNull(site);
        assertTrue(site.clear().contains(raised));
        assertTrue(site.fill().contains(notch));
        assertEquals(10, site.supports());
        bank.gaps.add(notch.down());
        assertNull(PortalWorksite.dry(bank, PAD, Method.MOLD));
        bank.gaps.clear();
        bank.protectedBlocks.add(raised);
        assertNull(PortalWorksite.dry(bank, PAD, Method.FRAME));
        bank.protectedBlocks.clear();
        bank.lava.add(PAD.a1().down(2));
        assertNull(PortalWorksite.dry(bank, PAD, Method.FRAME));
    }

    @Test void interruptedSurveyNeverLocksTheNextTaskOrReportsFailureAtIdle() {
        RouteExecutor route = new RouteExecutor(null, null, null);
        PortalCaster caster = new PortalCaster(null, null, null, null, route, null);
        caster.start(null, null, false);
        assertTrue(caster.isActive());
        assertFalse(caster.isCommitted());
        assertFalse(caster.hasActiveWater());
        assertEquals(PortalCaster.RunStatus.FAILED, caster.tick(null, null, 20));
        assertFalse(caster.isActive());
        assertTrue(caster.statusText().contains("scan_site"));
        assertFalse(caster.statusText().contains("idle"));
        caster.start(null, null, true);
        caster.clearActive();
        assertFalse(caster.isCommitted());
        assertNull(caster.site());
    }

    @Test void dryFrameUsesOnlyItsOwnTenPositionsAndBuildableTemporarySupports() {
        Bank bank = new Bank();
        assertNull(PortalWorksite.findDry(bank, FEET, Method.FRAME, 3, Set.of()));
        var plan = PortalWorksite.findDry(bank, FEET, Method.FRAME, 4, Set.of());
        assertNotNull(plan);
        var site = plan.site();
        assertEquals(10, new HashSet<>(site.allFrameCells()).size());
        assertEquals(4, CarriedFrame.remaining(plan, bank, Set.of()));
        assertNotEquals(site, PortalWorksite.findDry(bank, FEET, Method.FRAME, 4, Set.of(site)).site());
        assertNull(PortalWorksite.findDry(bank, FEET, Method.MOLD, 6, Set.of()));
    }

    private static PortalSurvey.Stock stock(int supports) {
        return new PortalSurvey.Stock(supports, 10, 0, 1, 0, true, 80);
    }

    @Test void descendingOneTreadDoesNotLoseTheWorkPadBelowTwoSmallPools() {
        Bank bank = new Bank();
        for (int x = -3; x <= 3; x++) for (int z = -4; z <= 5; z++) {
            for (int h = 0; h <= Math.min(5, z + 4); h++) bank.rock.add(FEET.add(x, h, z));
            if (Math.abs(x) >= 1 && Math.abs(x) <= 2 && z >= 2 && z <= 4) bank.lava.add(FEET.add(x, 5, z));
        }
        BlockPos upper = FEET.add(3, 5, 0), lower = FEET.add(3, 4, -1);
        var center = lower.north();
        var body = new Box(2.90, lower.getY(), -1.58, 3.50, lower.getY() + 1.5, -.98);
        assertTrue(PortalWorksite.walks(bank, center, 10).isEmpty());
        var tread = PortalWorksite.surveyTread(bank, center, lower.down(), body);
        assertEquals(lower, tread);
        assertNull(PortalWorksite.surveyTread(bank, center, lower.down(), body.offset(0, 0, -.05)));
        assertNull(PortalWorksite.surveyTread(bank, lower, lower.down(), body));
        bank.lava.add(lower.down());
        assertNull(PortalWorksite.surveyTread(bank, center, lower.down(), body));
        bank.lava.remove(lower.down());
        var forecast = PortalSurvey.find(bank, bank.lava, upper, stock(16), false,
            Set.of(), Set.of(), Set.of(), Set.of());
        var arrived = PortalSurvey.find(bank, bank.lava, tread, stock(16), false,
            Set.of(), Set.of(), Set.of(), Set.of());
        assertTrue(forecast.quote().ready(), forecast::toString);
        assertTrue(arrived.quote().ready(), arrived::toString);
    }

    private static PortalSurvey survey(Bank bank, int supports, boolean frame) {
        return PortalSurvey.find(bank, bank.lava, FEET, stock(supports), frame,
            Set.of(), Set.of(), Set.of(), Set.of());
    }

    @Test void priceTheActualPadBeforeSpendingOrRelocating() {
        Bank bank = new Bank();
        for (int z = -4; z <= 4; z += 2) {
            bank.lava.add(FEET.add(-5, -1, z));
            bank.lava.add(FEET.add(6, -1, z));
        }
        var shortfall = survey(bank, 5, false);
        assertEquals("mold", shortfall.quote().method());
        assertTrue(shortfall.quote().validSite(), shortfall.quote().reason());
        assertFalse(shortfall.quote().ready());
        assertEquals(4, shortfall.quote().missingSupports());
        assertFalse(survey(bank, 8, false).quote().ready());
        var funded = survey(bank, 9, false);
        assertTrue(funded.quote().ready());
        assertEquals(shortfall.work(), funded.work());
        var frame = survey(bank, 0, true);
        assertEquals(4, frame.quote().missingSupports());
        assertFalse(frame.quote().ready());
        assertTrue(survey(bank, 4, true).quote().ready());
        bank.gaps.add(PAD.a0().down().offset(PAD.inward()));
        var notch = PortalWorksite.dry(bank, PAD, Method.MOLD);
        var supply = PortalSupply.from(notch, bank, bank.lava, Set.of(), Set.of());
        assertEquals(1, PortalSurvey.price(notch, stock(9), supply, frame.report(),
            PortalSurvey.Progress.NEW, null).quote().missingSupports());
    }

    @Test void compactPoolKeepsItsOwnSupplyAndLeavesRoomForTheReturn() {
        Bank bank = new Bank();
        for (int x = -3; x <= 3; x++) for (int z = 2; z <= 7; z++) bank.lava.add(FEET.add(x, -1, z));
        var compact = survey(bank, 10, false);
        assertEquals("shore", compact.quote().method(), compact.quote().reason());
        assertTrue(compact.quote().ready(), compact.quote().reason());
        assertEquals(10, compact.quote().supports());
        assertTrue(compact.quote().sources() >= 8);
        assertFalse(compact.work().displacesBank(bank));
        var inset = new ShoreSite(FEET.add(-1, -1, 3), Direction.EAST, Direction.SOUTH);
        assertTrue(PortalWorksite.shore(bank, inset).displacesBank(bank));
        var stocked = survey(bank, 64, false);
        assertTrue(stocked.quote().ready());
        assertEquals(10, stocked.quote().supports());
        assertFalse(stocked.work().displacesBank(bank));
        var work = compact.work();
        var site = work.site();
        assertFalse(work.suppliesPour(site.a2()));
        assertFalse(work.suppliesPour(site.a2().offset(site.inward())));
        assertFalse(work.suppliesPour(site.waterFoot0()));
        var supply = PortalSupply.from(work, bank, bank.lava, Set.of(), Set.of());
        for (var pair : supply.sources().values()) {
            assertFalse(PortalSupply.reserved(work).contains(pair.stand()));
            assertTrue(supply.returnPaths().containsKey(pair.stand()));
        }
    }

    @Test void distantSurplusCannotFundAnUpperPourAndTheBottomCannotSpendTheLastSix() {
        var rim = new java.util.HashMap<BlockPos, PortalSupply.Approach>();
        for (int i = 1; i <= 20; i++) rim.put(FEET.east(i), new PortalSupply.Approach(FEET.east(i), FEET));
        Set<BlockPos> local = new HashSet<>();
        for (int i = 1; i <= 5; i++) local.add(FEET.east(i));
        var marginal = new PortalSupply(java.util.Map.of(), rim, Set.copyOf(local));
        assertEquals(1, marginal.missing(8, true));
        assertEquals(0, marginal.missing(10, false));
        assertEquals(0, marginal.missing(5, true));
        local.add(FEET.east(6));
        var exact = new PortalSupply(java.util.Map.of(), rim, Set.copyOf(local));
        assertEquals(0, exact.missing(8, true));
        assertFalse(exact.canSpendAtRim(FEET.east(6), true));
        assertTrue(exact.canSpendAtRim(FEET.east(7), true));
        assertTrue(exact.canSpendAtRim(FEET.east(6), false));
        rim.keySet().retainAll(local);
        assertEquals(2, exact.missing(8, true), "do not double count dual-purpose sources");
        var padsOnly = new PortalSupply(java.util.Map.of(), java.util.Map.of(), Set.copyOf(local));
        assertEquals(0, padsOnly.missing(6, true));
        assertEquals(2, padsOnly.missing(8, true));
    }

    @Test void oneBlockedAngleDoesNotConsumeTheSourceAndAPaidMoldNeedsOnlyItsLastPour() {
        Bank bank = new Bank();
        var work = PortalWorksite.dry(bank, PAD, Method.MOLD);
        var source = FEET.add(4, -1, 0);
        var far = FEET.add(0, -1, -21);
        bank.lava.add(source);
        bank.lava.add(far);
        var supply = PortalSupply.from(work, bank, bank.lava, Set.of(), Set.of());
        assertEquals(Set.of(source), supply.sources().keySet());
        var first = supply.sources().get(source);
        var retry = PortalSupply.from(work, bank, bank.lava, Set.of(), Set.of(first));
        assertEquals(Set.of(source), retry.sources().keySet());
        assertNotEquals(first.stand(), retry.sources().get(source).stand());
        var nine = new PortalSurvey.Progress(0, 9, 11, true, false, false);
        var inventory = new PortalSurvey.Stock(0, 0, 0, 0, 1, true, 0);
        var suffix = PortalSurvey.price(work, inventory, retry, PortalCaster.ScanReport.EMPTY, nine, null);
        assertTrue(suffix.quote().inProgress());
        assertTrue(suffix.quote().ready(), suffix.quote().reason());
        var spent = PortalSupply.from(work, bank, bank.lava, Set.of(source), Set.of());
        assertEquals(1, PortalSurvey.price(work, inventory, spent,
            PortalCaster.ScanReport.EMPTY, nine, null).quote().missingSources());
    }

    @Test void aWalledOffPoolCannotBeSuppliedThroughTheFutureFrame() {
        Bank bank = new Bank();
        var work = PortalWorksite.dry(bank, PAD, Method.MOLD);
        BlockPos source = FEET.add(0, -1, 6);
        bank.lava.add(source);
        for (int x = -12; x <= 12; x++) {
            if (x != 0) {
                bank.rock.add(FEET.add(x, 0, 2));
                bank.rock.add(FEET.add(x, 1, 2));
            }
        }
        assertTrue(PortalWorksite.sources(bank, bank.lava, FEET, Set.of()).containsKey(source));
        assertTrue(PortalSupply.from(work, bank, bank.lava, Set.of(), Set.of()).sources().isEmpty());
    }

    @Test void aNarrowBankCanLeadToAPricedPadButAnUnknownGapCannot() {
        Bank bank = new Bank();
        for (int x = -10; x <= 10; x++) for (int z = -10; z <= 10; z++) {
            if (x >= 4 && x <= 8 && Math.abs(z) <= 2 || x >= 0 && x < 4 && z == 0) continue;
            bank.gaps.add(FEET.add(x, -1, z));
            bank.gaps.add(FEET.add(x, -2, z));
        }
        for (int x = 0; x <= 3; x++) for (int z = 1; z <= 5; z++) bank.lava.add(FEET.add(x, -1, z));
        assertNull(PortalWorksite.findDry(bank, FEET, Method.MOLD, 11, Set.of()));
        var cast = survey(bank, 11, false);
        assertTrue(cast.quote().ready(), cast.quote().reason());
        assertTrue(cast.quote().relocate());
        assertTrue(cast.quote().anchor().getX() >= 4);
        var frame = survey(bank, 4, true);
        assertTrue(frame.quote().ready(), frame.quote().reason());
        assertTrue(frame.quote().relocate());
        bank.gaps.add(FEET.add(2, -1, 0));
        bank.gaps.add(FEET.add(2, -2, 0));
        assertFalse(survey(bank, 11, false).quote().ready());
        assertFalse(survey(bank, 4, true).quote().ready());
    }

    @Test void anExactlySuppliedMoldChecksTheLimitingRayButAlsoCountsCarriedLava() {
        Bank bank = new Bank();
        var work = PortalWorksite.dry(bank, PAD, Method.MOLD);
        for (int i = 0; i < 9; i++) bank.lava.add(FEET.add(5, -1, i - 4));
        var supply = PortalSupply.from(work, bank, bank.lava, Set.of(), Set.of());
        assertEquals(9, supply.sources().size());
        assertNotNull(supply.limiting(9));
        assertNull(supply.limiting(8));
        var loaded = new PortalSurvey.Stock(11, 0, 1, 1, 0, true, 80);
        var quote = PortalSurvey.price(work, loaded, supply, PortalCaster.ScanReport.EMPTY,
            PortalSurvey.Progress.NEW, null).quote();
        assertTrue(quote.ready());
        assertEquals(0, quote.missingSources());
        assertEquals(1, PortalSurvey.price(work, stock(11), supply, PortalCaster.ScanReport.EMPTY,
            PortalSurvey.Progress.NEW, null).quote().missingSources());
    }

    @Test void blockedNominatedRimKeepsTheTenthSourceViaAnotherTread() {
        Bank bank = new Bank();
        var mold = PortalWorksite.dry(bank, PAD, Method.MOLD);
        for (int z = -4; z <= 5; z++) bank.lava.add(FEET.add(5, -1, z));
        var supply = PortalSupply.from(mold, bank, bank.lava, Set.of(), Set.of());
        assertEquals(10, supply.total());
        var selected = supply.limiting(10);
        assertNotNull(selected);
        assertTrue(selected.accessible(bank));
        bank.rock.add(selected.stand().up());
        assertFalse(selected.accessible(bank));
        var revised = PortalSupply.from(mold, bank, bank.lava, Set.of(), Set.of(selected));
        assertEquals(0, revised.missing(10, false));
        var replacement = revised.limiting(10, selected.source());
        assertNotNull(replacement);
        assertEquals(selected.source(), replacement.source());
        assertNotEquals(selected.stand(), replacement.stand());
        assertTrue(replacement.accessible(bank));
        assertTrue(revised.returnPaths().containsKey(replacement.stand()));
        bank.lava.remove(selected.source());
        assertFalse(replacement.accessible(bank));
        assertEquals(1, PortalSupply.from(mold, bank, bank.lava, Set.of(), Set.of(selected)).missing(10, false));
    }
}
