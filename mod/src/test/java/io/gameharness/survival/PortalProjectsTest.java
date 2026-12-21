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
        return new PortalProjects.Saved(work, frame ? Stage.PLACE_FRAME : Stage.POUR_BOTTOM2, 1, Set.of(),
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
            1, Set.of(), frame.placed(), Set.of(), Set.of(), Set.of(), null, null, null, 1, false));
        var mutating = new HashSet<>(frame.placed());
        var first = new PortalProjects.Saved(frame.work(), Stage.PLACE_FRAME,
            1, Set.of(), mutating, Set.of(), Set.of(), Set.of(), null, null, null, 1, false);
        mutating.clear();
        assertEquals(1, first.paid());
        var projects = new PortalProjects();
        projects.save(first);
        projects.save(paid(second));
        assertEquals(second, projects.candidates(true, second.dock()).getFirst().work());
        projects.clear();
        assertFalse(projects.has(true));
    }

    @Test void lostWaterCanOnlyReturnToARevalidatedPlacementAtTheRightStep() {
        var site = bank(Method.MOLD, -10, -12).site();
        var upper = new ShoreWaterfall(site).source();
        assertEquals(Stage.WATER_TRENCH, PortalProjects.restoreWater(site, Stage.POUR_BOTTOM1, site.waterTrench()));
        assertEquals(Stage.WATER_TRENCH, PortalProjects.restoreWater(site, Stage.POUR_BOTTOM2, site.waterTrench()));
        assertEquals(Stage.FEED_WATERFALL, PortalProjects.restoreWater(site, Stage.CAST_WATERFALL, upper));
        assertNull(PortalProjects.restoreWater(site, Stage.CAST_WATERFALL, site.waterTrench()));
        assertNull(PortalProjects.restoreWater(site, Stage.POUR_BOTTOM1, upper));
        assertNull(PortalProjects.restoreWater(site, Stage.ENTER_PORTAL, upper));
    }
}
