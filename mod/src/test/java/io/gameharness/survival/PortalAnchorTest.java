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
import net.minecraft.item.Items;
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

    private void mixed() { mixed(7); }

    private void mixed(int nearby) {
        bank();
        restore(dry, nearby);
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

    private void replace() { replace(7); }

    private void replace(int nearby) {
        mixed(nearby);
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
        replace(9);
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
        replace(9);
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
        mixed(9);
        portal.clearActive();
        assertEquals(Stage.IDLE, portal.stage());
        assertEquals(dry.dock(), portal.survey(feet, true, stock(3, 1)).quote().anchor());
    }

    @Test void finalHandPlacementSurvivesACombatInterval() {
        var lintel = lastPlacement();
        var solid = Blocks.OBSIDIAN.getDefaultState();
        sight.recordObserved(lintel, solid, false);
        portal.settleHandUse(101, solid, 1, 0);
        for (int tick = 102; tick <= 141; tick++) {
            portal.observePayment(feet, new Box(feet), sight::getObserved, tick, 1, 0);
        }
        assertEquals(10, portal.frameBlocks());
        assertTrue(portal.canPause());
        assertEquals(Stage.PLACE_FRAME, portal.stage());
        assertTrue(portal.survey(feet, true, stock(0, 0)).quote().ready());
        cross(142);
        portal.endVisit(portal.entryAt(143));
        assertEquals(10, portal.frameBlocks());
        assertTrue(portal.ignited());
    }

    private void cross(int tick) {
        var site = dry.site();
        var field = Blocks.NETHER_PORTAL.getDefaultState()
            .with(net.minecraft.block.NetherPortalBlock.AXIS, site.along().getAxis());
        for (var p : site.interiorCells()) sight.recordObserved(p, field, false);
        portal.observeOverworld(site.a1(), new Box(site.a1()), sight::getObserved, tick);
    }

    @Test void aDelayedSwitchDoesNotMoveToALessCompleteFrame() {
        mixed();
        portal.clearActive();
        assertTrue(runner.applyModelPlan(List.of(finish), true, true, null, 10, 70, Set.of()).accepted());
        portal.start(feet, true, stock(3, 1));
        assertEquals(mold.site(), portal.site());
        assertEquals(Stage.RECOVER_FRAME_WATER, portal.stage());
    }

    private void publish(int tick) {
        var frame = portal.survey(feet, true, stock(3, 1));
        var options = new PortalOptions(tick, null, frame.quote(), null, 20, portal.quotedCast(frame));
        portal.published(tick, options);
    }

    @Test void aPublishedSwitchBeatsEvenAMoreCompleteCompetitorAtTheTimeOfReply() {
        mixed(9);
        publish(10);
        portal.clearActive();
        assertEquals(dry.dock(), portal.survey(feet, true, stock(3, 1)).quote().anchor());
        publish(30);
        assertTrue(runner.applyModelPlan(List.of(finish), true, true, null, 10, 70, Set.of()).accepted());
        assertEquals(mold.dock(), portal.survey(feet, true, stock(3, 1)).quote().anchor());
        portal.start(feet, true, stock(3, 1));
        assertEquals(mold.site(), portal.site());
        assertEquals(Stage.RECOVER_FRAME_WATER, portal.stage());
    }

    @Test void aLateSwitchRechecksItsOriginalAnchorAndCannotPayANearbyFrame() {
        mixed(9);
        publish(10);
        portal.clearActive();
        sight.recordObserved(mold.dock().down(), Blocks.AIR.getDefaultState(), false);
        assertTrue(runner.applyModelPlan(List.of(finish), true, true, null, 10, 70, Set.of()).accepted());
        portal.start(feet, true, stock(10, 1));
        assertEquals(Stage.IDLE, portal.stage());
        assertTrue(portal.statusText().contains("route"));
    }

    @Test void anotherObservationDoesNotInheritAnOlderCast() {
        mixed(9);
        publish(10);
        portal.clearActive();
        publish(30);
        assertTrue(runner.applyModelPlan(List.of(finish), true, true, null, 30, 70, Set.of()).accepted());
        portal.start(feet, true, stock(3, 1));
        assertEquals(dry.site(), portal.site());
    }

    private void observeReceipt(int tick, int total, int held) {
        portal.observePayment(feet, new Box(feet), sight::getObserved, tick, total, held);
    }

    @Test void duplicateTelemetryAndForegroundSamplesCannotFillTheConfirmationWindow() {
        var lintel = lastPlacement();
        var solid = Blocks.OBSIDIAN.getDefaultState();
        sight.recordObserved(lintel, solid, false);
        for (int i = 0; i < 10; i++) {
            observeReceipt(106, 1, 0);
            portal.settleHandUse(106, solid, 1, 0);
        }
        assertFalse(portal.canPause());
        observeReceipt(107, 1, 0);
        assertEquals(9, portal.frameBlocks());
        observeReceipt(109, 1, 0);
        observeReceipt(110, 1, 0);
        assertEquals(9, portal.frameBlocks());
        observeReceipt(111, 1, 0);
        assertEquals(10, portal.frameBlocks());
    }

    @Test void combatCannotReassignAnotherStacksDebitOrConvertAnAmbiguousUseIntoCredit() {
        var lintel = lastPlacement();
        var solid = Blocks.OBSIDIAN.getDefaultState();
        sight.recordObserved(lintel, solid, false);
        observeReceipt(101, 1, 1);
        for (int i = 102; i <= 141; i++) observeReceipt(i, 1, 0);
        assertEquals(9, portal.frameBlocks());
        assertFalse(portal.canPause());
        assertEquals(Stage.PLACE_FRAME, portal.stage());
        assertEquals(PortalCaster.RunStatus.FAILED, portal.settleHandUse(142, solid, 1, 0));
        cross(143);
        assertNull(portal.entryAt(144));
    }

    @Test void combatSamplesCannotAdoptAReplacementBlockAfterAConfirmedPlacementWasRolledBack() {
        for (boolean paused : List.of(false, true)) {
            portal.resetForLife();
            var lintel = lastPlacement();
            sight.recordObserved(lintel, Blocks.OBSIDIAN.getDefaultState(), false);
            for (int i = 101; i <= 106; i++) observeReceipt(i, 1, 0);
            assertEquals(10, portal.frameBlocks());
            if (paused) portal.clearActive();
            sight.recordObserved(lintel, Blocks.AIR.getDefaultState(), false);
            sample(107);
            assertEquals(9, portal.frameBlocks());
            sight.recordObserved(lintel, Blocks.OBSIDIAN.getDefaultState(), false);
            cross(108);
            assertNull(portal.entryAt(109));
            assertEquals(9, portal.frameBlocks());
            portal.clearActive();
            assertFalse(portal.survey(feet, true, stock(1, 0)).quote().ready());
            sight.recordObserved(lintel, Blocks.AIR.getDefaultState(), false);
            assertTrue(portal.survey(feet, true, stock(1, 0)).quote().ready());
        }
    }

    @Test void aMissingOldFrameBlockStillPreventsTransferAfterALegitimateFinalPayment() {
        var lintel = lastPlacement();
        sight.recordObserved(lintel, Blocks.OBSIDIAN.getDefaultState(), false);
        sight.recordObserved(dry.site().a0(), Blocks.AIR.getDefaultState(), false);
        for (int i = 101; i <= 141; i++) observeReceipt(i, 1, 0);
        cross(142);
        assertNull(portal.entryAt(143));
        assertEquals(9, portal.frameBlocks());
        assertFalse(portal.ignited());
    }

    @Test void aCorrectionDuringCombatOrResetCannotPayForTheNextVisit() {
        var lintel = lastPlacement();
        sight.recordObserved(lintel, Blocks.OBSIDIAN.getDefaultState(), false);
        for (int i = 101; i <= 105; i++) observeReceipt(i, 1, 0);
        sight.recordObserved(lintel, Blocks.AIR.getDefaultState(), false);
        for (int i = 106; i <= 141; i++) observeReceipt(i, 2, 1);
        assertEquals(9, portal.frameBlocks());
        portal.resetForLife();
        sight.recordObserved(lintel, Blocks.OBSIDIAN.getDefaultState(), false);
        for (int i = 142; i <= 153; i++) observeReceipt(i, 1, 0);
        cross(154);
        assertEquals(0, portal.frameBlocks());
        assertNull(portal.entryAt(155));
        assertTrue(portal.canPause());
    }

    @Test void aPublishedAnchorExpiresOnLifeChange() {
        mixed(9);
        publish(10);
        portal.resetForLife();
        bank();
        restore(dry, 9);
        portal.clearActive();
        assertTrue(runner.applyModelPlan(List.of(finish), true, true, null, 10, 70, Set.of()).accepted());
        portal.start(feet, true, stock(3, 1));
        assertEquals(dry.site(), portal.site());
        assertEquals(Stage.PLACE_FRAME, portal.stage());
    }

    @Test void expiredCastEvidenceRequiresANewDecisionRatherThanAnotherSite() {
        mixed(9);
        for (int tick = 10; tick <= 138; tick++) publish(tick);
        portal.clearActive();
        var expired = runner.applyModelPlan(List.of(finish), true, true, null, 10, 140, Set.of());
        assertFalse(expired.accepted());
        assertTrue(expired.reason().contains("expired"));
        assertTrue(runner.queuedTasks().isEmpty());
        assertTrue(runner.applyModelPlan(List.of(finish), true, true, null, 11, 141, Set.of()).accepted());
        assertEquals(mold.dock(), portal.survey(feet, true, stock(3, 1)).quote().anchor());
    }

    @Test void aDisplacedPlayerMustRecheckTheFrameBeforeClaimingCompletion() {
        var lintel = lastPlacement();
        var far = feet.west(12);
        sight.recordObserved(lintel, Blocks.OBSIDIAN.getDefaultState(), false);
        for (int i = 101; i <= 141; i++) {
            portal.observePayment(far, new Box(far), sight::getObserved, i, 1, 0);
        }
        assertTrue(portal.canPause());
        assertEquals(9, portal.frameBlocks());
        assertNull(portal.entryAt(142));
        portal.clearActive();
        sample(142);
        portal.start(feet, true, stock(0, 0));
        assertEquals(Stage.PLACE_FRAME, portal.stage());
        assertEquals(10, portal.frameBlocks());
    }

    @Test void anUnrelatedFreshOrderCanUseADifferentFundedFrameIfACastLacksABucket() {
        mixed();
        publish(10);
        portal.clearActive();
        var offer = portal.survey(feet, true, stock(3, 0)).quote();
        assertTrue(offer.ready());
        assertEquals(dry.dock(), offer.anchor());
        assertTrue(runner.applyModelPlan(List.of(finish), true, true, null, 35, 40, Set.of()).accepted());
        portal.start(feet, true, stock(3, 0));
        assertEquals(dry.site(), portal.site());
        assertEquals(Stage.PLACE_FRAME, portal.stage());
    }

    @Test void delayedFrameCanAlsoArriveAsTheFirstOrderOnAnIdleQueue() {
        mixed(9);
        publish(10);
        portal.clearActive();
        assertTrue(runner.applyModelPlan(List.of(finish), false, true, null, 10, 70, Set.of()).accepted());
        portal.start(feet, true, stock(3, 1));
        assertEquals(mold.site(), portal.site());
        assertEquals(Stage.RECOVER_FRAME_WATER, portal.stage());
    }

    @Test void aTemporarySupportCannotSettleOrReleaseTheHandOnPredictionAlone() {
        bank();
        restore(dry, 7);
        var target = dry.site().a0().down();
        var stone = Blocks.COBBLESTONE.getDefaultState();
        portal.sentSupport(target, Items.COBBLESTONE, 8);
        assertFalse(portal.settleSupport(101, stone, 8));
        assertFalse(portal.canPause());
        assertFalse(portal.settleSupport(102, Blocks.AIR.getDefaultState(), 8));
        assertFalse(portal.settleSupport(103, stone, 7));
        assertFalse(portal.settleSupport(104, stone, 7));
        assertTrue(portal.settleSupport(105, stone, 7));
        assertTrue(portal.canPause());
        assertTrue(portal.protects(target));
        assertEquals(stone, sight.getObserved(target));
        assertEquals(7, portal.frameBlocks());
    }

    @Test void reissuingAPausedFrameDuringPickRepairKeepsItsOriginalSite() throws ReflectiveOperationException {
        mixed(9);
        publish(10);
        portal.clearActive();
        assertTrue(runner.applyModelPlan(List.of(finish), true, true, null, 10, 70, Set.of()).accepted());
        var active = TaskRunner.class.getDeclaredField("active");
        active.setAccessible(true);
        var pick = new Task("pick", TaskKind.CRAFT, "stone_pickaxe", 1, null, true, "local");
        active.set(runner, pick);
        var again = new Task("alias", TaskKind.CAST_PORTAL, "frame", 1, null, true, "model");
        assertTrue(runner.applyModelPlan(List.of(again), true, true, null, 75, 80, Set.of(finish.id())).accepted());
        assertSame(pick, runner.combatOrder());
        assertSame(finish, runner.queuedTasks().getFirst());
        assertTrue(portal.beginOrder(finish));
        portal.start(feet, true, stock(3, 1));
        assertEquals(mold.site(), portal.site());
        assertEquals(Stage.RECOVER_FRAME_WATER, portal.stage());
    }

    @Test void aQueuedReturnKeepsTheOriginalSiteEvenAfterQuoteHistoryRotates() {
        mixed(9);
        publish(10);
        portal.clearActive();
        var travel = new Task("travel", TaskKind.NAVIGATE, "bank", 2, mold.dock(), true, "model");
        assertTrue(runner.applyModelPlan(List.of(travel, finish), false, true, null, 10, 70, Set.of()).accepted());
        assertEquals(List.of(travel, finish), runner.queuedTasks());
        // Other eligible work does not prematurely acquire this handoff.
        assertTrue(portal.permitsOrder(travel));
        for (int tick = 80; tick <= 220; tick++) publish(tick);
        assertTrue(portal.expiredFrame(finish, 10));
        assertTrue(portal.beginOrder(runner.queuedTasks().getLast()));
        portal.start(feet, true, stock(3, 1));
        assertEquals(mold.site(), portal.site());
    }

    @Test void quoteOfSuspendedFrameCannotMoveToAnotherLaterSite() {
        bank();
        restore(mold, 8);
        portal.clearActive();
        publish(10);
        restore(dry, 9);
        portal.clearActive();
        assertEquals(dry.site(), portal.survey(feet, true, stock(3, 1)).work().site());
        assertTrue(runner.applyModelPlan(List.of(finish), false, true, null, 10, 70, Set.of()).accepted());
        portal.start(feet, true, stock(3, 1));
        assertEquals(mold.site(), portal.site());
    }

    private void inspecting() throws ReflectiveOperationException {
        var active = TaskRunner.class.getDeclaredField("active");
        active.setAccessible(true);
        active.set(runner, new Task("looking", TaskKind.EXPLORE, "inspect", 1, mold.dock(), true, "local"));
        // Keep the handoff pending until the in-flight inventory action ends.
        // This is the same check as an immediate handoff, before the next player tick.
        var inventory = TaskRunner.class.getDeclaredField("pendingDropSlots");
        inventory.setAccessible(true);
        inventory.set(runner, List.of());
        runner.setModelControlled(true);
    }

    @Test void delayedFrameDuringAnIdleLookKeepsTheQuotedCast() throws ReflectiveOperationException {
        mixed(9);
        publish(10);
        portal.clearActive();
        inspecting();
        assertTrue(runner.applyModelPlan(List.of(finish), false, true, null, 10, 70, Set.of()).accepted());
        assertSame(finish, runner.queuedTasks().getFirst());
        assertTrue(portal.permitsOrder(finish));
        portal.start(feet, true, stock(3, 1));
        assertEquals(mold.site(), portal.site());
        assertEquals(Stage.RECOVER_FRAME_WATER, portal.stage());
    }

    @Test void anIdleLookCannotReviveAnExpiredFrameQuote() throws ReflectiveOperationException {
        mixed(9);
        for (int tick = 10; tick <= 138; tick++) publish(tick);
        portal.clearActive();
        inspecting();
        var stale = runner.applyModelPlan(List.of(finish), false, true, null, 10, 140, Set.of());
        assertFalse(stale.accepted());
        assertTrue(stale.reason().contains("expired"));
        assertTrue(runner.queuedTasks().isEmpty());
    }
}
