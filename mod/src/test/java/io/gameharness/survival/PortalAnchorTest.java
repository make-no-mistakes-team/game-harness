package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.PortalCaster.ShoreSite;
import io.gameharness.survival.PortalCaster.Stage;
import io.gameharness.survival.PortalWorksite.Method;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class PortalAnchorTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final Perception sight = new Perception(null, false);
    private final RouteExecutor route = new RouteExecutor(null, null, null);
    private final GuiHands gui = new GuiHands(null);
    private final Pathfinder pathfinder = new Pathfinder();
    private final PortalCaster portal = new PortalCaster(null, null, sight, pathfinder, route, gui);
    private final TaskRunner runner = new TaskRunner(null, null, sight, pathfinder, route, gui,
        new SurvivalReflexes(null, null, null, gui, null), null, null, portal, "nether_portal");
    private final Task finish = new Task("finish", TaskKind.CAST_PORTAL, "frame", 1, null, true, "model");
    private final PortalWorksite mold = new PortalWorksite(
        new ShoreSite(new BlockPos(0, 64, 4), Direction.EAST, Direction.SOUTH), Method.MOLD, List.of(), List.of(), 0);
    private final PortalWorksite dry = new PortalWorksite(
        new ShoreSite(new BlockPos(10, 65, 7), Direction.EAST, Direction.SOUTH), Method.FRAME, List.of(), List.of(), 0);
    private final BlockPos feet = dry.dock();

    private PortalSurvey.Stock stock(int obsidian, int empty) {
        return new PortalSurvey.Stock(20, obsidian, 0, 0, empty, true, 80);
    }

    private void bank() {
        for (int x = -3; x <= 16; x++) for (int z = 0; z <= 11; z++) for (int y = 63; y <= 69; y++) {
            sight.recordObserved(new BlockPos(x,y,z), (y <= 64 ? Blocks.STONE : Blocks.AIR).getDefaultState(), false);
        }
    }

    private void restore(PortalWorksite work, int count) {
        var site = work.site();
        var paid = new HashSet<>(site.allFrameCells());
        for (var p : List.of(site.a1().up(3), site.a2().up(3), site.a3().up(2))) {
            if (paid.size() > count) paid.remove(p);
        }
        for (var p : paid) sight.recordObserved(p, Blocks.OBSIDIAN.getDefaultState(), false);
        boolean frame = work.method() == Method.FRAME;
        var water = frame ? null : new ShoreWaterfall(site).source();
        if (water != null) sight.recordObserved(water, Blocks.WATER.getDefaultState(), false);
        portal.restore(new PortalProjects.Saved(work, frame ? Stage.PLACE_FRAME : Stage.CAST_WATERFALL,
            Set.of(), frame ? paid : Set.of(), Set.of(), frame ? Set.of() : paid, Set.of(), water, null, null, count, false));
    }

    private void mixed() {
        bank();
        restore(dry, 7);
        portal.clearActive();
        restore(mold, 8);
        var q = portal.survey(feet, true, stock(3, 1)).quote();
        assertTrue(q.ready(), q.reason());
        assertEquals(mold.dock(), q.anchor());
    }

    @Test void immediateHandFinishKeepsTheQuotedCast() {
        replace();
        assertEquals(mold.dock(), portal.survey(feet, true, stock(3, 1)).quote().anchor());
        portal.start(feet, true, stock(3, 1));
        assertEquals(mold.site(), portal.site());
        assertEquals(Stage.RECOVER_FRAME_WATER, portal.stage());
    }

    @Test void aVisibleUnpaidLintelAndASpareBlockAreNotAReceipt() {
        bank();
        restore(dry, 9);
        portal.clearActive();
        var lintel = dry.site().a1().up(3);
        sight.recordObserved(lintel, Blocks.OBSIDIAN.getDefaultState(), false);
        var price = portal.survey(feet, true, stock(1, 1)).quote();
        assertFalse(price.ready());
        assertEquals(9, portal.frameBlocks());
    }

    private void replace() {
        mixed();
        assertTrue(runner.applyModelPlan(List.of(finish), true, true, null, 10, 20, Set.of()).accepted());
        assertSame(finish, runner.queuedTasks().getFirst());
        portal.clearActive();
    }

    @Test void delayedReplacementCannotSpendAtAnotherSiteIfTheQuotedOneLostAccess() {
        replace();
        sight.recordObserved(mold.dock().down(), Blocks.AIR.getDefaultState(), false);
        var q = portal.survey(feet, true, stock(10, 1)).quote();
        assertEquals(mold.dock(), q.anchor());
        assertFalse(q.ready());
        assertTrue(q.reason().contains("route"));
        portal.start(feet, true, stock(10, 1));
        assertEquals(Stage.IDLE, portal.stage());
        assertEquals(q.reason(), portal.statusText());
        sight.recordObserved(mold.dock().down(), Blocks.STONE.getDefaultState(), false);
        assertTrue(portal.survey(feet, true, stock(2, 1)).quote().ready());
        sight.recordObserved(mold.site().a2().down(), Blocks.AIR.getDefaultState(), false);
        portal.start(feet, true, stock(10, 1));
        assertEquals(Stage.IDLE, portal.stage());
        assertTrue(portal.statusText().contains("changed paid frame"));
    }

    @Test void aLostBucketDoesNotTurnTheSwitchIntoAnUnrelatedDryJob() {
        replace();
        portal.start(feet, true, stock(3, 0));
        assertEquals(Stage.IDLE, portal.stage());
        assertTrue(portal.statusText().contains("empty bucket"));
        portal.start(feet, true, stock(1, 1));
        assertEquals(Stage.IDLE, portal.stage());
        assertTrue(portal.statusText().contains("need 1 more obsidian"));
        portal.start(feet, true, stock(2, 1));
        assertEquals(mold.site(), portal.site());
        assertEquals(Stage.RECOVER_FRAME_WATER, portal.stage());
    }

    @Test void onlyThePhysicalReplacementKeepsTheBinding() {
        replace();
        var copy = new Task("alias", TaskKind.CAST_PORTAL, "frame", 1, null, true, "model");
        var survey = new Task("scout", TaskKind.EXPLORE, "surface", 0, null, true, "model");
        assertFalse(runner.applyModelPlan(List.of(survey), true, true, null, 10, 21, Set.of()).accepted());
        assertTrue(runner.applyModelPlan(List.of(copy), true, true, null, 20, 22, Set.of(finish.id())).accepted());
        assertSame(finish, runner.queuedTasks().getFirst());
        assertTrue(portal.permitsOrder(finish));
        assertFalse(portal.permitsOrder(copy));
        assertEquals(mold.dock(), portal.survey(feet, true, stock(3, 1)).quote().anchor());
        assertTrue(runner.applyModelPlan(List.of(survey), true, true, null, 22, 23,
            Set.of(finish.id(), copy.id())).accepted());
        assertTrue(portal.permitsOrder(copy));
        assertEquals(dry.dock(), portal.survey(feet, true, stock(3, 1)).quote().anchor());
    }

    @Test void endingTheReplacementFreesAnIdenticalLaterRequest() throws ReflectiveOperationException {
        replace();
        var later = new Task(finish.id(), finish.kind(), finish.target(), 1, null, true, finish.source());
        assertFalse(portal.permitsOrder(later));
        portal.releaseOrder(later);
        assertFalse(portal.permitsOrder(later));
        // Dispatch the job admitted by the real ledger without a live client.
        var queue = TaskRunner.class.getDeclaredField("queue");
        var active = TaskRunner.class.getDeclaredField("active");
        var end = TaskRunner.class.getDeclaredMethod("finishActive", String.class, String.class, int.class);
        queue.setAccessible(true);
        active.setAccessible(true);
        end.setAccessible(true);
        active.set(runner, ((java.util.Deque<?>) queue.get(runner)).removeFirst());
        portal.start(feet, true, stock(3, 0));
        end.invoke(runner, "blocked", portal.statusText(), 25);
        var receipt = runner.recentReceipts().getLast();
        assertEquals(finish.id(), receipt.id());
        assertEquals("blocked", receipt.outcome());
        assertTrue(receipt.detail().contains("empty bucket"));
        assertTrue(portal.permitsOrder(later));
        assertEquals(dry.dock(), portal.survey(feet, true, stock(3, 1)).quote().anchor());
        portal.resetForLife();
        assertFalse(portal.hasWork(true));
    }

    private BlockPos lastPlacement() {
        bank();
        restore(dry, 9);
        var lintel = dry.site().a1().up(3);
        portal.sentHandUse(new PortalFrameUse(lintel, 2, 2, 1, 100));
        assertFalse(portal.canPause());
        assertTrue(portal.finishingSince(100, 101));
        return lintel;
    }

    private void sample(int tick) {
        portal.observeOverworld(feet, new Box(feet), sight::getObserved, tick);
    }

    @Test void theLastDebitCanArriveAfterTheBlockWhileTheSameClickStillOwnsTheHand() {
        lastPlacement();
        var solid = Blocks.OBSIDIAN.getDefaultState();
        for (int tick = 101; tick <= 112; tick++) {
            assertEquals(PortalCaster.RunStatus.RUNNING, portal.settleHandUse(tick, solid, 2, 1));
            assertFalse(portal.canPause());
        }
        assertFalse(portal.survey(feet, true, stock(2, 1)).quote().ready());
        for (int tick = 113; tick <= 115; tick++) {
            portal.settleHandUse(tick, solid, 1, 0);
            sample(tick);
            assertEquals(tick == 115 ? 10 : 9, portal.frameBlocks());
        }
        assertTrue(portal.canPause());
        assertTrue(portal.finishingSince(110, 115));
        assertFalse(portal.finishingSince(115, 116));
    }

    @Test void aRollbackAfterFiveTicksIsNotACredit() {
        var lintel = lastPlacement();
        for (int tick = 101; tick <= 105; tick++)
            portal.settleHandUse(tick, Blocks.OBSIDIAN.getDefaultState(), 1, 0);
        assertFalse(portal.canPause());
        for (int tick = 106; tick <= 118; tick++)
            portal.settleHandUse(tick, Blocks.AIR.getDefaultState(), 2, 1);
        assertTrue(portal.canPause());
        sample(118);
        assertEquals(9, portal.frameBlocks());
        assertTrue(sight.getObserved(lintel).isAir());
    }

    @Test void aVisibleUnspentBlockRemainsAnObstacleUntilSeenClear() {
        var lintel = lastPlacement();
        var block = Blocks.OBSIDIAN.getDefaultState();
        assertEquals(PortalCaster.RunStatus.FAILED, portal.settleHandUse(140, block, 2, 1));
        assertEquals(Stage.IDLE, portal.stage());
        var quote = portal.survey(feet, true, stock(1, 1)).quote();
        assertFalse(quote.ready());
        assertTrue(quote.reason().contains(lintel.toShortString()));
        assertEquals(9, portal.frameBlocks());
        sight.recordObserved(lintel, Blocks.AIR.getDefaultState(), false);
        assertTrue(portal.survey(feet, true, stock(1, 1)).quote().ready());
    }

    @Test void aDebitFromAnotherStackCannotConfirmThePlacement() {
        lastPlacement();
        assertEquals(PortalCaster.RunStatus.FAILED,
            portal.settleHandUse(110, Blocks.OBSIDIAN.getDefaultState(), 1, 1));
        assertEquals(9, portal.frameBlocks());
        assertFalse(portal.survey(feet, true, stock(1, 1)).quote().ready());
    }

    @Test void delayedWorldCorrectionCanFollowTheInventoryDebit() {
        lastPlacement();
        for (int tick = 101; tick <= 119; tick++) {
            portal.settleHandUse(tick, Blocks.AIR.getDefaultState(), 1, 0);
            assertFalse(portal.canPause());
        }
        for (int tick = 120; tick <= 122; tick++)
            portal.settleHandUse(tick, Blocks.OBSIDIAN.getDefaultState(), 1, 0);
        sample(122);
        assertTrue(portal.canPause());
        assertEquals(10, portal.frameBlocks());
    }

    @Test void resetClearsAPendingSwitchAndItsPaymentEvidence() {
        replace();
        var later = new Task("later", TaskKind.CAST_PORTAL, "frame", 1, null, true, "model");
        assertFalse(portal.permitsOrder(later));
        portal.resetForLife();
        assertTrue(portal.permitsOrder(later));
        assertFalse(portal.hasWork(true));
        assertEquals(0, portal.frameBlocks());
    }

    @Test void aPreviewDoesNotAuthorizeOrBindALaterUnrelatedOrder() {
        mixed();
        portal.clearActive();
        assertEquals(Stage.IDLE, portal.stage());
        assertEquals(dry.dock(), portal.survey(feet, true, stock(3, 1)).quote().anchor());
    }
}
