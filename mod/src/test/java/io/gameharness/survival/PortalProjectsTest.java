package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.PortalCaster.ShoreSite;
import io.gameharness.survival.PortalCaster.Stage;
import io.gameharness.survival.PortalWorksite.Method;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.Test;

final class PortalProjectsTest {
    private static PortalWorksite bank(Method method, int x, int y) {
        return new PortalWorksite(new ShoreSite(new BlockPos(x, y, 0), Direction.EAST, Direction.SOUTH),
            method, List.of(), List.of(), 8);
    }

    private static PortalProjects.Saved paid(PortalWorksite work) {
        boolean frame = work.method() == Method.FRAME;
        var paid = Set.of(work.site().a1().down());
        return new PortalProjects.Saved(work, frame ? Stage.PLACE_FRAME : Stage.CAST_BASE, Set.of(),
            frame ? paid : Set.of(), Set.of(), frame ? Set.of() : paid, Set.of(),
            frame ? null : work.site().waterTrench(), null, null, 1, false);
    }

    private static PortalSurvey price(PortalProjects.Saved p, BlockPos feet) {
        return PortalSurvey.price(p.work(), new PortalSurvey.Stock(8, 9, 10, 0, 1, true, 80),
            PortalSupply.EMPTY, PortalCaster.ScanReport.EMPTY, p.progress(), p.obstacle(feet));
    }

    @Test void aFundedNewSiteCanBeatADistantUnfinishedCastWithoutLosingReceipts() {
        var old = paid(bank(Method.MOLD, 0, -13));
        var fresh = bank(Method.MOLD, 5, -55);
        var ready = PortalSurvey.price(fresh, new PortalSurvey.Stock(8, 0, 10, 1, 0, true, 30),
            PortalSupply.EMPTY, PortalCaster.ScanReport.EMPTY, PortalSurvey.Progress.NEW, null);
        var projects = new PortalProjects();
        projects.save(old);
        assertTrue(projects.separate(fresh));
        assertFalse(projects.separate(old.work()));
        assertFalse(projects.separate(bank(Method.FRAME, 1, -13)));
        assertTrue(ready.quote().ready());
        var remote = price(old, fresh.dock());
        assertFalse(remote.quote().ready());
        assertSame(ready, PortalProjects.choose(remote, ready, fresh.dock()));
        assertTrue(projects.hasWaterNear(old.work().dock()));
        assertFalse(projects.hasWaterNear(fresh.dock()));
        var otherMethod = paid(bank(Method.FRAME, 30, -55));
        projects.save(otherMethod);
        assertEquals(old, projects.candidates(false, fresh.dock()).getFirst());
        assertTrue(projects.protects(old.work().site().a1().down()));
        assertEquals(otherMethod, projects.take(otherMethod.work().site()));
        assertFalse(projects.has(true));
        var home = price(old, old.work().dock());
        assertTrue(home.quote().ready());
        assertSame(home, PortalProjects.choose(home, ready, old.work().dock()));
        assertEquals(1, projects.take(old.work().site()).paid());
        assertFalse(projects.has(false));
    }

    @Test void aPlacementNeverPaysForAnotherMethodOrSite() {
        var frame = paid(bank(Method.FRAME, 0, 62));
        var second = bank(Method.FRAME, 78, 62);
        assertThrows(IllegalArgumentException.class, () -> new PortalProjects.Saved(second, Stage.PLACE_FRAME,
            Set.of(), frame.placed(), Set.of(), Set.of(), Set.of(), null, null, null, 1, false));
        var mutating = new HashSet<>(frame.placed());
        var first = new PortalProjects.Saved(frame.work(), Stage.PLACE_FRAME,
            Set.of(), mutating, Set.of(), Set.of(), Set.of(), null, null, null, 1, false);
        mutating.clear();
        assertEquals(1, first.paid());
        var projects = new PortalProjects();
        projects.save(first);
        projects.save(paid(second));
        assertEquals(second, projects.candidates(true, second.dock()).getFirst().work());
        projects.clear();
        assertFalse(projects.has(true));
    }

    @Test void leavingTheCooledPlatformAccountsForTheExactWaterSourceBeforeHandoff() {
        var work = bank(Method.SHORE, 0, 62);
        var site = work.site();
        var fall = new ShoreWaterfall(site);
        var job = new PortalProjects.Saved(work, Stage.CAST_WATERFALL, Set.of(), Set.of(),
            Set.copyOf(site.passiveCells()), Set.of(site.a1().down(), site.a2().down(), site.a0().up()),
            Set.of(), fall.source(), null, null, 5, false);
        assertTrue(job.atWetExit(fall.pad()));
        assertTrue(job.atWetExit(fall.alternate()));
        assertFalse(job.atWetExit(work.dock()));
        assertSame(job, job.afterExit(PortalExchange.Result.WAIT));
        assertSame(job, job.afterExit(PortalExchange.Result.RETRY));
        var uncertain = job.afterExit(PortalExchange.Result.UNRESOLVED);
        assertFalse(uncertain.atWetExit(fall.pad()));
        assertNull(uncertain.handFinish());
        var reclaimed = job.afterExit(PortalExchange.Result.CONFIRMED);
        assertFalse(reclaimed.atWetExit(fall.pad()));
        assertEquals(Stage.FEED_WATERFALL, reclaimed.stage());
        assertNull(reclaimed.water());
        assertEquals(5, reclaimed.paid());
        assertEquals(Stage.PLACE_FRAME, reclaimed.handFinish().stage());
        assertEquals(5, reclaimed.handFinish().placed().size());
        assertFalse(paid(work).atWetExit(fall.pad()), "never reclaim the trench as the upper waterfall");
    }

    @Test void aLostSupplyCanBeFinishedByHandOnlyAtTheActualPaidSite() {
        var jobs = new PortalProjects();
        for (Method method : List.of(Method.MOLD, Method.SHORE)) {
            var work = bank(method, 16, 65);
            var site = work.site();
            var cast = new HashSet<>(site.allFrameCells());
            cast.removeAll(Set.of(site.a1().up(3), site.a2().up(3), site.a0().up(2)));
            var passive = method == Method.MOLD ? Set.<BlockPos>of() : Set.copyOf(site.passiveCells());
            var poured = new HashSet<>(cast);
            poured.removeAll(passive);
            var water = new ShoreWaterfall(site).source();
            var original = new PortalProjects.Saved(work, Stage.CAST_WATERFALL, Set.of(), Set.of(),
                passive, poured, Set.of(), water, null, null, 7, false);
            jobs.save(original);
            assertTrue(jobs.canFinishByHand());
            var converted = jobs.options(true, work.dock()).getFirst();
            assertEquals(7, converted.paid());
            assertEquals(cast, converted.placed());
            assertEquals(work.dock(), converted.work().dock());
            assertEquals(site, converted.work().site());
            assertEquals(Stage.RECOVER_FRAME_WATER, converted.stage());
            assertEquals(water, converted.water());
            assertEquals(original, jobs.candidates(false, work.dock()).getFirst());
            for (int stock = 0; stock <= 3; stock++) {
                var price = PortalSurvey.price(converted.work(), new PortalSurvey.Stock(32, stock, 0, 0, 1, true, 30),
                    PortalSupply.EMPTY, PortalCaster.ScanReport.EMPTY, converted.progress(), null);
                assertEquals(3 - stock, price.quote().missingObsidian());
                assertEquals(stock == 3, price.quote().ready());
            }
            assertNull(new PortalProjects.Saved(work, Stage.CAST_WATERFALL, Set.of(), Set.of(),
                passive, poured, Set.of(), water, null, null, 6, false).handFinish());
            assertEquals(original, jobs.take(site));
        }
    }

    @Test void lostWaterCanOnlyReturnToARevalidatedPlacementAtTheRightStep() {
        var site = bank(Method.MOLD, -10, -12).site();
        var upper = new ShoreWaterfall(site).source();
        assertEquals(Stage.WATER_TRENCH, PortalProjects.restoreWater(site, Stage.CAST_BASE, site.waterTrench()));
        assertEquals(Stage.FEED_WATERFALL, PortalProjects.restoreWater(site, Stage.CAST_WATERFALL, upper));
        assertNull(PortalProjects.restoreWater(site, Stage.CAST_WATERFALL, site.waterTrench()));
        assertNull(PortalProjects.restoreWater(site, Stage.CAST_BASE, upper));
        assertNull(PortalProjects.restoreWater(site, Stage.ENTER_PORTAL, upper));
    }
}
