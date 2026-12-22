package io.gameharness.survival;

import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.FastSites.Needs;
import io.gameharness.survival.FastWork.Option;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskReceipt;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class FastWorkTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos feet = new BlockPos(-21, 64, 4);
    private final Perception sight = new Perception(null, false);
    private final FastWork work = new FastWork();
    private static final Needs OPEN = new Needs(false, false, false, false, false);
    private static final Needs ROCK = new Needs(true, false, false, false, false);
    private static final Vec3d EAST = new Vec3d(1, 0, 0);

    private void seen(BlockPos at, Block block) {
        sight.recordObserved(at, block.getDefaultState(), false);
    }
    private void tread(BlockPos at) {
        seen(at.down(), Blocks.STONE);
        seen(at, Blocks.AIR);
        seen(at.up(), Blocks.AIR);
    }

    private FastSites ground() { return new FastSites(sight, feet, p -> true); }

    private Option view() {
        for (int i = 0; i <= 8; i++) tread(feet.east(i));
        return ground().view(OPEN, 10, EAST, o -> true);
    }

    private Option stone() {
        tread(feet);
        tread(feet.west());
        var at = feet.east();
        seen(at.down(), Blocks.STONE);
        seen(at, Blocks.STONE);
        seen(at.up(), Blocks.AIR);
        return ground().resource(ROCK, feet, at);
    }

    private String offer(FastWork w, Option o, int tick) {
        return w.publish(List.of(o), tick).get(0).getAsJsonObject().get("id").getAsString();
    }

    private TaskRunner actor(String goal) {
        var gui = new GuiHands(null);
        return new TaskRunner(null, null, sight, new Pathfinder(), new RouteExecutor(null, null, sight),
            gui, new SurvivalReflexes(null, null, sight, gui, null), null, null, null, goal);
    }

    private static FastWork offers(TaskRunner actor) throws ReflectiveOperationException {
        var f = TaskRunner.class.getDeclaredField("fast");
        f.setAccessible(true);
        return (FastWork) f.get(actor);
    }

    @Test void newVantageRequiresAWitnessedReturnAndAnUnknownCell() {
        var o = view();
        assertNotNull(o);
        assertEquals(feet.east(6), o.stand());
        assertEquals(feet.east(9).up(), o.focus());
        assertEquals(feet.east(), ground().step(o.stand()));
        assertEquals(feet.east(5), new FastSites(sight, o.stand(), p -> true).step(feet));
        assertNull(new FastSites(sight, feet, p -> !p.equals(feet.east(2))).view(OPEN, 11, EAST, a -> true));
        seen(o.focus(), Blocks.STONE);
        assertFalse(ground().visibleGap(o));
        assertNull(ground().view(OPEN, 12, EAST, a -> true));
    }

    @Test void aMissingSupportOrAChangedLandingCannotBeRepairedByAFastOrder() {
        var o = view();
        String id = offer(work, o, 40);
        assertTrue(work.select(id, 40, 45));
        seen(feet.east(3).down(), Blocks.AIR);
        assertNull(work.claim(46, ground()::visibleGap, item -> 0));
        assertFalse(work.pending());
        assertNull(work.task());
        tread(feet.east(3));
        seen(feet.east(4).up(), Blocks.LAVA);
        assertFalse(ground().visibleGap(o));
        seen(feet.east(4).up(), Blocks.WATER);
        assertNull(ground().step(o.stand()));
        seen(feet.east(4).up(), Blocks.STONE);
        assertNull(ground().step(o.stand()));
        seen(feet.east(4).up(), Blocks.NETHER_PORTAL);
        assertNull(ground().step(o.stand()));
    }

    @Test void cueIsABearingFromTheListenerAndExpiresWithoutAView() {
        tread(feet);
        tread(feet.west());
        sight.hear(new Perception.AudioCue("lava", "east", 0, "close", 5), feet);
        var need = new Needs(false, false, false, true, false);
        var o = ground().view(need, 10, new Vec3d(-1, 0, 0), a -> true);
        assertEquals("lava_bearing", o.target());
        assertEquals(feet, o.site());
        assertNull(sight.remembered(o.focus()));
        assertTrue(ground().stillUseful(o, need, 10));
        assertFalse(ground().stillUseful(o, need, 130));
        assertNull(ground().view(need, 130, EAST, a -> true));
        assertNull(ground().view(OPEN, 10, EAST, a -> true));
    }

    @Test void aDryBankIsAViewOnlyWhileTheObservedLeadRemains() {
        for (int i = 0; i <= 6; i++) tread(feet.east(i));
        var lead = feet.east(9);
        seen(lead, Blocks.LAVA);
        var need = new Needs(false, false, false, true, false);
        var option = ground().view(need, 10, EAST, o -> true);
        assertEquals("lava_bank", option.target());
        assertTrue(option.view());
        assertNull(option.output());
        assertTrue(option.stand().getSquaredDistance(lead) >= 9);
        assertTrue(ground().stillUseful(option, need, 10));
        seen(lead, Blocks.AIR);
        assertFalse(ground().stillUseful(option, need, 11));
    }

    @Test void timberAndRipeBerriesNeedTheirOwnIntentAndAnIntactStance() {
        tread(feet);
        tread(feet.west());
        var p = feet.east();
        seen(p.down(), Blocks.DIRT);
        seen(p, Blocks.OAK_LOG);
        seen(p.up(), Blocks.OAK_LOG);
        var timber = new Needs(false, true, false, false, false);
        assertNull(ground().resource(OPEN, feet, p));
        assertEquals(Items.OAK_LOG, ground().resource(timber, feet, p).output());
        seen(p.up(), Blocks.AIR);
        assertNull(ground().resource(timber, feet, p));
        var hungry = new Needs(false, false, true, false, false);
        seen(p, Blocks.SWEET_BERRY_BUSH);
        assertNull(ground().resource(hungry, feet, p));
        sight.recordObserved(p, Blocks.SWEET_BERRY_BUSH.getDefaultState().with(SweetBerryBushBlock.AGE, 3), false);
        assertTrue(ground().resource(hungry, feet, p).berry());
        assertNull(ground().resource(OPEN, feet, p));
        seen(feet.west().down(), Blocks.AIR);
        assertNull(ground().resource(hungry, feet, p));
    }

    @Test void expiredAndSupersededRepliesHaveNoAuthorityEvenAfterTheSameViewReturns() {
        var o = view();
        String id = offer(work, o, 50);
        assertEquals(id, offer(work, o, 60));
        assertFalse(work.select("walk west", 55, 62));
        assertFalse(work.select(id, 50, 86));
        assertFalse(work.select(id, 60, 86));
        String next = offer(work, o, 90);
        assertNotEquals(id, next);
        assertTrue(work.select(next, 90, 125));
        assertFalse(work.select(next, 90, 125));
        assertNull(work.claim(126, a -> true, item -> 0));
        String again = offer(work, o, 130);
        work.publish(List.of(), 131);
        assertFalse(work.select(again, 130, 132));
        work.reset();
        assertNotEquals(again, offer(work, o, 133));
    }

    @Test void aRepeatedViewCannotManufactureProgressOrResetAnAttemptBudget() {
        var o = view();
        assertTrue(work.select(offer(work, o, 10), 10, 11));
        var run = work.claim(11, ground()::visibleGap, item -> 0);
        assertTrue(work.publish(List.of(o), 12).isEmpty());
        assertFalse(run.stalled(12, 4));
        assertTrue(run.stalled(35, 4));
        work.finish();
        assertTrue(work.publish(List.of(o), 40).isEmpty());
        work.invalidate();
        assertTrue(work.publish(List.of(o), 45).isEmpty());
        var task = new Task("travel", EXPLORE, "surface", 12, null, true, "model");
        work.remember(task, new TaskReceipt("travel", "explore", "surface", "completed", "landed", 50));
        assertTrue(work.publish(List.of(o), 60).isEmpty());
    }

    @Test void collectionRequiresActualNeedDryRecoveryAndAWorkingTool() {
        var o = stone();
        assertEquals(MINE_STONE, o.kind());
        assertNull(ground().resource(OPEN, feet, o.site()));
        assertNull(ground().resource(ROCK, feet, feet.down()));
        var pack = new PlayerInventory(null);
        assertFalse(FastSites.equipped(pack, 0, o.witness()));
        var pick = new ItemStack(Items.WOODEN_PICKAXE);
        pack.setStack(10, pick);
        assertFalse(FastSites.equipped(pack, 0, o.witness()));
        pack.setStack(1, pack.removeStack(10));
        assertTrue(FastSites.equipped(pack, 0, o.witness()));
        pick.setDamage(pick.getMaxDamage() - 3);
        assertFalse(FastSites.equipped(pack, 0, o.witness()));
        seen(o.site().up(), Blocks.GRAVEL);
        assertNull(ground().resource(ROCK, feet, o.site()));
        seen(o.site().up(), Blocks.AIR);
        seen(o.site().east(), Blocks.WATER);
        assertNull(ground().resource(ROCK, feet, o.site()));
        seen(o.site().east(), Blocks.AIR);
        seen(o.site().down(), Blocks.AIR);
        assertNull(ground().resource(ROCK, feet, o.site()));
    }

    @Test void aChangedNeedOrExpiredIntentCannotStartAnUnrelatedChore() {
        var craft = new Task("pick", CRAFT, "stone_pickaxe", 1, null, true, "model");
        work.remember(craft, new TaskReceipt("pick", "craft", "stone_pickaxe", "blocked", "missing input", 20));
        var need = Needs.from(work.intent(30), 2, 0, 0, 2, 1, 20, 20);
        assertTrue(need.stone());
        assertFalse(need.wood());
        assertFalse(need.food());
        assertFalse(Needs.from(craft, 3, 0, 0, 2, 0, 20, 20).stone());
        assertTrue(Needs.from(null, 0, 0, 0, 0, 0, 16, 20).food());
        assertNull(work.intent(521));
        work.supersede();
        assertNull(work.intent(30));
        var o = stone();
        assertTrue(work.select(offer(work, o, 40), 40, 45));
        var a = work.claim(45, task -> true, item -> 3);
        assertFalse(a.gained(item -> 3));
        assertTrue(a.gained(item -> 4));
    }

    @Test void aMacroCanAlwaysReplaceOrAppendEvenDuringASelectedAction() throws Exception {
        for (boolean replace : List.of(false, true)) for (boolean started : List.of(false, true)) {
            var actor = actor("nether_portal");
            var decisions = offers(actor);
            var events = new ArrayList<TaskReceipt>();
            actor.receiptObserver = events::add;
            String id = offer(decisions, view(), 20);
            assertTrue(actor.offerFast(id, 20, 23));
            if (started) {
                decisions.claim(23, ground()::visibleGap, item -> 0);
                assertEquals("fast", actor.activeTask().source());
                assertNull(actor.combatOrder());
            }
            var next = new Task("priority", MINE_STONE, "stone", 8, null, true, "model");
            var result = actor.applyModelPlan(List.of(next), replace, null, null, 18, 30, Set.of());
            assertTrue(result.accepted());
            assertNull(actor.activeTask());
            assertFalse(decisions.pending());
            assertEquals(started ? 1 : 0, events.size());
            assertFalse(actor.fieldWork.switchedSince(18));
            assertFalse(actor.offerFast(id, 20, 31));
            assertSame(next, actor.dispatchOrder(31, () -> fail("no extra trip")));
            assertTrue(actor.executionReceipts().isEmpty());
        }
    }

    @Test void aPaidCutLosesItsHandsBeforeTheNewOrderCanDispatch() throws Exception {
        var actor = actor("nether_portal");
        var decisions = offers(actor);
        String id = offer(decisions, stone(), 10);
        assertTrue(actor.offerFast(id, 10, 11));
        var run = decisions.claim(11, o -> true, item -> 1);
        run.committed = 18;
        var next = new Task("cover", BUILD_SHELTER, "emergency", 8, null, true, "model");
        assertTrue(actor.applyModelPlan(List.of(next), true, null, null, 8, 19, Set.of()).accepted());
        assertNull(decisions.current());
        assertSame(next, actor.combatOrder());
        assertTrue(actor.releasedFastDrop(run.option.output(), run.option.site(), 20));
        assertTrue(actor.releasedFastDrop(run.option.output(), run.option.site().north(), 41));
        assertFalse(actor.releasedFastDrop(run.option.output(), run.option.site().east(5), 21));
        assertFalse(actor.releasedFastDrop(run.option.output(), run.option.site(), 120));
        assertFalse(actor.offerFast(id, 10, 19));
        assertSame(next, actor.dispatchOrder(19, () -> fail("no detour")));
        assertTrue(actor.executionReceipts().isEmpty());
    }

    @Test void aDiagnosticOrCustomLaunchAndPendingRealWorkForbidFastDispatch() throws Exception {
        for (String goal : List.of("custom", "diagnostic", "nether_portal")) {
            var actor = actor(goal);
            if ("diagnostic".equals(goal)) actor.useDiagnosticOrderOnly("combat:auto");
            if ("nether_portal".equals(goal)) {
                var job = new Task("s", EXPLORE, "surface", 30, null, true, "model");
                assertTrue(actor.applyModelPlan(List.of(job), false, true, null, 1, 2).accepted());
            }
            assertFalse(actor.offerFast(offer(offers(actor), view(), 3), 3, 4));
        }
    }
}
