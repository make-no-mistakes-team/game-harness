package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.PortalCaster.ShoreSite;
import io.gameharness.survival.PortalCaster.Stage;
import io.gameharness.survival.PortalWorksite.Method;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class PortalOpportunityTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final Perception sight = new Perception(null, false);
    private final BlockPos home = new BlockPos(0, 64, 0);
    private final PortalCaster.CellProbe probe = PortalCaster.observedProbe(sight);

    private void flat(BlockPos center) {
        for (int x = -6; x <= 6; x++) for (int z = -6; z <= 6; z++)
            for (int dy = -2; dy <= 4; dy++)
                sight.recordObserved(center.add(x, dy, z), (dy < 0 ? Blocks.STONE : Blocks.AIR).getDefaultState(), false);
    }

    private PortalProjects.Saved frame() { return frameAt(home); }

    private PortalProjects.Saved frameAt(BlockPos dock) {
        flat(dock);
        var site = new ShoreSite(dock.west(2).south(2), Direction.EAST, Direction.SOUTH);
        var work = PortalWorksite.dry(probe, site, Method.FRAME);
        assertEquals(dock, work.dock());
        var paid = new HashSet<>(site.allFrameCells());
        paid.remove(site.a1().up(3));
        for (var p : paid) sight.recordObserved(p, Blocks.OBSIDIAN.getDefaultState(), false);
        return new PortalProjects.Saved(work, Stage.PLACE_FRAME, Set.of(), paid, Set.of(), Set.of(),
            Set.of(), null, null, null, 9, false);
    }

    @Test void newDrySiteShortNineBlocksDoesNotReplaceThePaidReturn() {
        var old = frame();
        var away = home.east(25);
        flat(away);
        var stock = new PortalSurvey.Stock(12, 1, 0, 0, 1, true, 80);
        var fresh = PortalSurvey.find(probe, Set.of(), away, stock, true, Set.of(), Set.of(), Set.of(), Set.of());
        assertEquals(9, fresh.quote().missingObsidian());
        var paid = PortalSurvey.price(old.work(), stock, PortalSupply.EMPTY, PortalCaster.ScanReport.EMPTY,
            old.progress(), old.obstacle(away), 0, probe, old.stage(), old.placed());
        var selected = PortalProjects.choose(paid, fresh, away);
        assertEquals(home, selected.quote().anchor());
        assertFalse(selected.quote().ready());
        assertEquals(0, selected.quote().missingObsidian());
    }

    private PortalCaster suspended(PortalProjects.Saved paid) {
        var caster = new PortalCaster(null, null, sight, new Pathfinder(), new RouteExecutor(null, null, null), null);
        caster.restore(paid);
        caster.clearActive();
        return caster;
    }

    private static PortalSurvey.Stock stock(int blocks) {
        return new PortalSurvey.Stock(12, blocks, 0, 0, 1, true, 80);
    }

    @Test void priceAndDispatchAgreeAcrossDistanceAndStockWithoutSpendingTheOtherJob() {
        var original = frame();
        for (int distance : new int[]{25, 33, 75}) {
            var feet = home.east(distance);
            flat(feet);
            for (int blocks : new int[]{0, 1, 5, 9, 10}) {
                var caster = suspended(original);
                var quote = caster.survey(feet, true, stock(blocks)).quote();
                var options = new PortalOptions(500, null, quote, null, 12);
                var brief = new com.google.gson.JsonObject();
                options.describe(brief);
                var primary = brief.getAsJsonObject("frame");
                assertTrue(primary.has("alternative"));
                var saved = blocks < 10 ? primary : primary.getAsJsonObject("alternative");
                var fresh = blocks < 10 ? primary.getAsJsonObject("alternative") : primary;
                assertTrue(saved.get("inProgress").getAsBoolean());
                assertEquals(0, saved.getAsJsonObject("anchor").get("x").getAsInt());
                assertEquals(Math.max(0, 1 - blocks), saved.get("needObsidian").getAsInt());
                assertFalse(saved.get("ready").getAsBoolean());
                assertTrue(saved.get("reason").getAsString().contains("recheck"));
                assertFalse(fresh.get("inProgress").getAsBoolean());
                assertEquals(10 - blocks, fresh.get("needObsidian").getAsInt());
                assertNull(options.choose("shore"));
                assertEquals(blocks == 10 ? "frame" : null, options.choose("frame"));
                caster.start(feet, true, stock(blocks));
                assertEquals(blocks == 10 ? Stage.SCAN_SITE : Stage.IDLE, caster.stage());
                if (blocks < 10) assertEquals(quote.reason(), caster.statusText());
                caster.clearActive();
                caster.start(home, true, stock(1));
                assertEquals(Stage.PLACE_FRAME, caster.stage());
                assertEquals(original.work().site(), caster.site());
            }
        }
    }

    @Test void anUnwitnessedGapOrChangedReceiptIsNotJustADistancePenalty() {
        var paid = frame();
        var caster = suspended(paid);
        var away = home.east(24);
        flat(away);
        var noRoute = caster.survey(away, true, stock(1)).quote();
        assertFalse(noRoute.ready());
        assertTrue(noRoute.alternative().reason().contains("no witnessed route"));
        caster.start(away, true, stock(1));
        assertEquals(Stage.IDLE, caster.stage());
        for (int x = 7; x <= 17; x++) {
            sight.recordObserved(home.east(x).down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(home.east(x), Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(home.east(x).up(), Blocks.AIR.getDefaultState(), false);
        }
        var paidCell = paid.placed().iterator().next();
        assertTrue(caster.survey(away, true, stock(1)).quote().ready());
        sight.recordObserved(paidCell, Blocks.AIR.getDefaultState(), false);
        caster.start(away, true, stock(1));
        assertEquals(Stage.IDLE, caster.stage());
        var changed = caster.survey(away.east(), true, stock(1)).quote();
        assertTrue(changed.alternative().reason().contains("changed paid frame"));
        assertTrue(caster.protects(paidCell));
        sight.recordObserved(paidCell, Blocks.OBSIDIAN.getDefaultState(), false);
        caster.start(away, true, stock(1));
        assertEquals(Stage.PLACE_FRAME, caster.stage());
    }

    @Test void anUnresolvedPaymentSurvivesTravel() {
        var paid = frame();
        var damaged = new PortalProjects.Saved(paid.work(), paid.stage(), Set.of(), paid.placed(), Set.of(),
            Set.of(), Set.of(), null, null, "unresolved site payment", 9, false);
        var caster = suspended(damaged);
        var away = home.west(28);
        flat(away);
        var q = caster.survey(away, true, stock(1)).quote();
        assertFalse(q.inProgress());
        assertTrue(q.alternative().reason().contains("unresolved site payment"));
        assertFalse(q.alternative().reason().contains("return to"));
        caster.start(home, true, stock(1));
        assertEquals(Stage.IDLE, caster.stage());
    }

    @Test void theNearestPaidSiteCannotHideACheaperReturnOrLendItsReceipts() {
        var farther = frame();
        var nearer = frameAt(home.east(20));
        var away = home.east(46);
        flat(away);
        var small = new PortalProjects.Saved(nearer.work(), nearer.stage(), Set.of(),
            Set.of(nearer.work().site().a2().down()), Set.of(), Set.of(), Set.of(), null, null, null, 1, false);
        var caster = suspended(farther);
        caster.restore(small);
        caster.clearActive();
        var q = caster.survey(away, true, stock(1)).quote();
        assertEquals(home, q.anchor());
        assertEquals(0, q.missingObsidian());
        assertFalse(q.ready());
        assertEquals(9, q.alternative().missingObsidian());
        caster.start(home, true, stock(1));
        assertEquals(farther.work().site(), caster.site());
        assertTrue(caster.protects(small.placed().iterator().next()));
    }
}
