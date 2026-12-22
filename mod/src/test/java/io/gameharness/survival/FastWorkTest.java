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
import net.minecraft.util.math.Direction;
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

    private CombatPlanner.ThreatInfo archer(int range, boolean drawing) {
        return new CombatPlanner.ThreatInfo(7, CombatPlanner.ThreatKind.SKELETON,
            feet.getX() + .5 + range, feet.getY(), feet.getZ() + .5, 0, 0, 0, range, 0, false, drawing, false, 0);
    }

    @Test void afterFlightOnlyConfirmedCoverIsWorthTheStep() {
        var from = Vec3d.ofBottomCenter(feet);
        var mob = archer(21, false);
        assertNull(FastWork.AfterFlight.closing(List.of(archer(18, false))));
        assertNull(FastWork.AfterFlight.closing(List.of(archer(21, true))));
        assertNull(FastWork.AfterFlight.closing(List.of(archer(33, false))));
        assertNull(FastWork.AfterFlight.closing(List.of(mob, archer(24, false))));
        assertSame(mob, FastWork.AfterFlight.closing(List.of(mob)));
        tread(feet);
        for (var side : List.of(Direction.NORTH, Direction.SOUTH)) {
            tread(feet.offset(side));
            tread(feet.offset(side, 2));
            seen(feet.offset(side, 2).east(2), Blocks.NETHER_BRICKS);
        }
        assertNull(ground().shelter(from, mob), "a low wall leaves the head exposed");
        var refuge = feet.south(2);
        seen(refuge.east(2).up(), Blocks.NETHER_BRICKS);
        assertEquals(refuge, ground().shelter(from, mob));
        var blocked = new FastSites(sight, feet, p -> !p.equals(feet.south()));
        assertNull(blocked.shelter(from, mob), "never double back through a guarded approach");
        seen(feet.north(2).east(2).up(), Blocks.NETHER_BRICKS);
        assertEquals(feet.north(2), new FastSites(sight, feet, p -> !p.equals(feet.south())).shelter(from, mob));
        seen(feet.north().down(), Blocks.LAVA);
        assertNull(work.cover.next(ground(), from, 10, 109, mob));
        seen(feet.north().down(), Blocks.AIR);
        assertEquals(feet.south(), work.cover.next(ground(), from, 10, 110, mob));
        seen(refuge.east(2).up(), Blocks.AIR);
        assertNull(work.cover.next(ground(), from, 10, 111, mob), "screen disappeared before a second input");
        seen(refuge.east(2).up(), Blocks.NETHER_BRICKS);
        assertNull(work.cover.next(ground(), from, 10, 112, mob), "one move per escape");
        assertEquals(feet.south(), work.cover.next(ground(), from, 140, 240, mob));
        assertNull(work.cover.next(ground(), from, 140, 242, mob), "a safety interruption retires the leg");
        assertNull(ground().shelter(Vec3d.ofBottomCenter(refuge), mob), "already screened");
    }

    @Test void oneUsableApproachCanStartLocallyButAChoiceOrChangedGroundCannot() {
        var trip = new Task("s", EXPLORE, "seek:bridge", 24, feet.east(30), true, "model");
        var shortfall = new TaskReceipt("s", "explore", trip.target(), "partial", "", 60);
        tread(feet);
        seen(feet.east(), Blocks.AIR);
        seen(feet.east().down(), Blocks.WATER);
        for (int n = 0; n <= 5; n++) {
            tread(feet.south().east(n));
            tread(feet.north().east(n));
        }
        assertFalse(work.continueRoute(ground(), EAST, 61, o -> true), "no order");
        work.remember(trip, shortfall);
        assertFalse(work.continueRoute(ground(), EAST, 62, o -> true), "two different approaches");
        var one = new FastSites(sight, feet, p -> !p.equals(feet.north()));
        assertFalse(work.continueRoute(one, EAST, 72, o -> false));
        assertTrue(work.continueRoute(one, EAST, 82, o -> true));
        assertEquals("dry_flank", work.pendingOption().target());
        seen(feet.south(), Blocks.FIRE);
        assertNull(work.claim(82, ground()::onwardLive, i -> fail("no stock")));
        tread(feet.south());
        assertTrue(work.continueRoute(one, EAST, 92, o -> true));
        var attempt = work.claim(92, one::onwardLive, i -> fail("no stock"));
        assertEquals(feet.south(), one.step(attempt.option.stand()));
        work.finish();
        assertFalse(work.continueRoute(one, EAST, 120, o -> true));
        work.reset();
        work.remember(trip, shortfall);
        assertFalse(work.continueRoute(one, EAST, 361, o -> true), "expired context");
    }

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

    @Test void newVantageRequiresAWitnessedReturnAndUnseenTerrain() {
        var o = view();
        assertNotNull(o);
        assertEquals(feet.east(6), o.stand());
        assertEquals(feet.east(12), o.focus());
        assertEquals(feet.east(), ground().step(o.stand()));
        assertEquals(feet.east(5), new FastSites(sight, o.stand(), p -> true).step(feet));
        assertNull(new FastSites(sight, feet, p -> !p.equals(feet.east(2))).view(OPEN, 11, EAST, a -> true));
        seen(o.focus(), Blocks.STONE);
        assertFalse(ground().visibleGap(o));
        for (int i = 9; i <= 14; i++) tread(feet.east(i));
        assertNull(ground().view(OPEN, 12, EAST, a -> true));
    }

    @Test void replyThatArrivesAfterTheScoutPassedItsDiagonalStandCannotTurnItBack() {
        var start = new BlockPos(-61, 63, -79);
        var stand = new BlockPos(-59, 63, -76);
        for (var p : List.of(start, start.east(), start.east().south(), stand.west().north(),
                stand.west(), stand, stand.east())) tread(p);
        var offered = new FastSites(sight, start, p -> true);
        var o = offered.view(OPEN, 115, new Vec3d(0, 0, 1),
            v -> v.stand().equals(stand) && v.focus().getZ() > stand.getZ());
        assertNotNull(o);
        assertTrue(work.select(offer(work, o, 120), 120, 134));
        var passed = new FastSites(sight, stand.east(), p -> true);
        assertTrue(passed.reaches(stand));
        assertNull(work.claim(134, passed::visibleGap, item -> 0));
        assertTrue(work.available());
    }

    @Test void sparseAirAboveAnAlreadySeenShoreIsNotAnOpportunity() {
        for (int i = 0; i <= 6; i++) tread(feet.east(i));
        for (int below : List.of(4, 2, 1)) {
            for (int i = 7; i <= 14; i++)
                for (int j = -1; j <= 1; j++) seen(feet.east(i).south(j).down(below), Blocks.WATER);
            assertNull(ground().view(OPEN, 115, EAST, v -> true));
        }
    }

    @Test void advancingScoutCanReceiveALookAheadButNotOneAlreadyDriftingOutOfRange() {
        var o = view();
        var moving = EAST.multiply(.18);
        assertTrue(ground().ahead(o, moving, true));
        assertFalse(ground().ahead(o, moving.negate(), true));
        assertFalse(ground().ahead(o, new Vec3d(0, 0, .18), true));
        var near = new FastSites(sight, feet.east(4), p -> true);
        assertFalse(near.ahead(o, moving, true));
        assertTrue(near.ahead(o, moving, false));
        assertFalse(near.ahead(o, moving.negate(), false));
        for (int n = 1; n <= 2; n++) tread(feet.south(n));
        var drifted = new FastSites(sight, feet.south(2), p -> true);
        assertFalse(drifted.reaches(o.stand()));
        assertFalse(drifted.visibleGap(o));
    }

    @Test void drySideLookNeedsARealUnseenDirectionAndDoesNotOrderAReturnTrip() {
        for (int i = 0; i <= 2; i++) tread(feet.east(i));
        assertNull(ground().view(OPEN, 200, EAST, o -> true));
        var glance = ground().view(OPEN, 200, new Vec3d(0, 0, 1), o -> true);
        assertNotNull(glance);
        assertEquals(feet, glance.stand());
        assertTrue(glance.focus().getX() > feet.getX());
        assertFalse(new FastSites(sight, feet.east(), p -> true).visibleGap(glance));
    }

    @Test void aLookAcquiresTerrainOnApproachAndCannotStartAfterAnotherScoutAlreadySawIt() {
        var o = view();
        var walking = new FastSites(sight, feet.east(2), p -> true);
        assertTrue(work.select(offer(work, o, 40), 40, 45));
        seen(o.focus(), Blocks.AIR);
        seen(o.focus().up(), Blocks.AIR);
        seen(o.focus().south(), Blocks.SUNFLOWER);
        assertFalse(walking.revealed(o));
        assertTrue(walking.visibleGap(o));
        seen(o.focus().down(), Blocks.GRASS_BLOCK);
        assertFalse(walking.revealed(o));
        seen(o.focus().south().down(), Blocks.DIRT);
        assertTrue(walking.revealed(o));
        assertFalse(walking.visibleGap(o));
        assertNull(work.claim(46, walking::visibleGap, item -> 0));
    }

    @Test void firstFreshLeadStopsTheApproachWithoutWaitingForASecondSample() {
        var o = view();
        seen(o.focus().north(), Blocks.OAK_LOG);
        assertTrue(ground().revealed(o));
        assertFalse(ground().visibleGap(o));
    }

    @Test void aGapInFrontOfAWallOrTallFlowersDoesNotJustifyAScan() {
        for (int i = 0; i <= 6; i++) tread(feet.east(i));
        for (var block : List.of(Blocks.SUNFLOWER, Blocks.STONE)) {
            seen(feet.east(7).up(), block);
            assertNull(ground().view(OPEN, 115, EAST, v -> true));
        }
    }

    @Test void aDistinctBearingCanFollowAnAttemptButReturningAndRepeatingCannot() {
        var first = view();
        assertTrue(work.select(offer(work, first, 10), 10, 11));
        assertNotNull(work.claim(12, ground()::visibleGap, item -> 0));
        work.finish();
        for (int i = 0; i <= 6; i++) tread(first.stand().north(i));
        var next = new FastSites(sight, first.stand(), p -> true);
        var north = next.view(OPEN, 40, EAST, o -> work.fresh(o, 40));
        assertNotNull(north);
        assertTrue(north.focus().getZ() < first.stand().getZ());
        var back = next.view(OPEN, 40, EAST.negate(), o -> o.stand().equals(feet));
        assertNotNull(back);
        assertFalse(work.fresh(back, 40));
        assertFalse(work.fresh(first, 40));
        assertTrue(work.select(offer(work, north, 40), 40, 41));
        assertNotNull(work.claim(41, next::visibleGap, item -> 0));
        work.finish();
        var supply = stone();
        assertTrue(work.select(offer(work, supply, 60), 60, 61));
        assertNotNull(work.claim(61, o -> supply.equals(o), item -> 0));
        work.finish();
        assertFalse(work.available());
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

    @Test void localSelectionOutlivesSilenceButCannotOverruleNewEvidenceOrAClaim() {
        var a = stone();
        var b = new Option(a.kind(), a.target(), a.site().north(), a.stand().north(), null,
            null, a.witness(), a.output(), -1, a.reason(), a.maxTicks());
        var first = work.publish(List.of(a), 10);
        assertTrue(work.rankingOptions().isEmpty());
        assertTrue(work.selectLocal(10, true, option -> true), "one safe action starts immediately");
        assertFalse(work.select(first.get(0).getAsJsonObject().get("id").getAsString(), 10, 11));
        assertNull(work.claim(11, option -> false, item -> 0), "hazard after selection");
        for (int tick = 30; tick < 38; tick++) {
            work.publish(tick % 2 == 0 ? List.of(a,b,view()) : List.of(b,a,view()), tick);
            assertEquals(2, work.rankingOptions().size(), "exclude a lower priority survey");
            assertEquals(tick == 30, work.needsRanking(tick));
            assertFalse(work.selectLocal(tick, true, option -> true));
        }
        assertTrue(work.selectLocal(38, true, option -> true), "no reply or abstention cannot hold the actor");
        assertNotNull(work.claim(38, option -> true, item -> 0));
        work.reset();
        work.publish(List.of(a,b), 62);
        assertTrue(work.selectLocal(62, false, option -> true), "adviser disabled");
        work.invalidate();
        work.publish(List.of(a,b), 64);
        assertFalse(work.selectLocal(80, true, option -> false), "no safe option");
        assertTrue(work.selectLocal(80, true, option -> option == b));
        assertSame(b, work.pendingOption());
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
        assertTrue(work.publish(List.of(o), 1_000).isEmpty(), "elapsed time cannot make an unchanged view new");
        work.reset();
        assertFalse(work.publish(List.of(o), 1_001).isEmpty(), "a new visit discards the old geometry");
    }

    @Test void aRecessedTreadUsesTheObservedWalkingSurfaceForTheWholeReturn() {
        var support = feet.down();
        tread(feet);
        tread(feet.north());
        seen(support, Blocks.SOUL_SAND);
        assertFalse(new FastSites(sight, support, p -> true).reaches(feet.north()));
        var walk = sight.walkingFeet(support, support.getY() + .875, true);
        assertEquals(feet, walk);
        assertEquals(feet.north(), new FastSites(sight, walk, p -> true).step(feet.north()));
        assertEquals(support, sight.walkingFeet(support, support.getY() + .875, false));
        seen(feet.up(), Blocks.NETHER_BRICKS);
        assertEquals(support, sight.walkingFeet(support, support.getY() + .875, true));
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

    @Test void isolatedLandingOffersAnExitCheckWithoutAuthorizingAStep() throws Exception {
        tread(feet);
        for (var side : List.of(Direction.EAST, Direction.WEST)) {
            var edge = feet.offset(side);
            seen(edge.down(), Blocks.AIR);
            seen(edge, Blocks.AIR);
            seen(edge.up(), Blocks.AIR);
        }
        var sites = ground();
        assertNull(sites.step(feet.east()));
        var check = sites.inspection(Direction.EAST);
        assertTrue(check.inspection());
        assertEquals(feet, check.stand());
        assertTrue(check.focus().getY() < feet.getY());
        var actor = actor("custom");
        var decisions = offers(actor);
        String id = offer(decisions, check, 3);
        assertTrue(actor.offerFast(id, 3, 5));
        assertNotNull(decisions.claim(6, o -> !sites.revealed(o), i -> 0));
        assertEquals("fast", actor.activeTask().source());
        assertFalse(decisions.fresh(check, 7));
        assertTrue(decisions.fresh(sites.inspection(Direction.WEST), 7));
        seen(check.focus(), Blocks.AIR);
        assertFalse(sites.revealed(check));
        seen(check.focus().down(), Blocks.LAVA);
        assertTrue(sites.revealed(check));
        assertNull(ground().inspection(Direction.EAST));
        var job = new Task("real", EXPLORE, "surface", 10, null, true, "model");
        assertTrue(actor.applyModelPlan(List.of(job), false, null, null, 2, 8, Set.of()).accepted());
        assertNull(actor.activeTask());
        assertSame(job, actor.dispatchOrder(9, () -> fail("no side trip")));
    }

    @Test void resumedPortalCanSeeOutButCannotWalkFromOrIntoTheField() {
        seen(feet.down(), Blocks.OBSIDIAN);
        seen(feet, Blocks.NETHER_PORTAL);
        seen(feet.up(), Blocks.NETHER_PORTAL);
        tread(feet.north());
        assertFalse(ground().reaches(feet.north()));
        var look = ground().inspection(Direction.NORTH);
        assertNotNull(look);
        assertEquals(feet, look.stand());
        assertNull(new FastSites(sight, feet, p -> false).inspection(Direction.NORTH));
        for (int y = 1; y <= 4; y++) seen(feet.north(3).down(y), Blocks.AIR);
        assertNull(ground().inspection(Direction.NORTH));
    }

    @Test void aRaisedStepNeedsHeadroomAndAnUnresolvedExit() {
        tread(feet);
        tread(feet.north().up());
        var check = ground().inspection(Direction.NORTH);
        assertNotNull(check);
        seen(feet.north().up(2), Blocks.NETHERRACK);
        assertNull(ground().inspection(Direction.NORTH));
        tread(feet.north().up());
        seen(check.focus(), Blocks.NETHERRACK);
        seen(check.focus().east(), Blocks.NETHERRACK);
        assertTrue(ground().revealed(check));
        assertNull(ground().inspection(Direction.NORTH));
        seen(feet.down(), Blocks.AIR);
        assertNull(ground().inspection(Direction.NORTH));
    }

    @Test void customCollectionRequiresTheMatchingUnfinishedUnpositionedOrder() throws Exception {
        var actor = actor("custom");
        var fast = offers(actor);
        var rock = stone();
        assertFalse(actor.offerFast(offer(fast, rock, 5), 5, 6));
        for (var job : List.of(new Task("wood", GATHER_WOOD, "logs", 4, null, true, "model"),
                new Task("tool", CRAFT, "stone_pickaxe", 1, null, true, "model"),
                new Task("site", MINE_STONE, "stone", 4, feet.west(10), true, "field"))) {
            fast.remember(job, new TaskReceipt(job.id(), "mine_stone", job.target(), "partial", "", 10));
            assertFalse(actor.offerFast(offer(fast, rock, 11), 11, 12));
        }
        var job = new Task("stone", MINE_STONE, "stone", 4, null, true, "model");
        fast.remember(job, new TaskReceipt("stone", "mine_stone", "stone", "refused", "", 13));
        assertFalse(fast.permitsCustom(rock, 14));
        fast.remember(job, new TaskReceipt("stone", "mine_stone", "stone", "partial", "", 15));
        assertTrue(actor.offerFast(offer(fast, rock, 16), 16, 17));
        fast.invalidate();
        assertFalse(fast.permitsCustom(rock, 516));
        fast.remember(job, new TaskReceipt("stone", "mine_stone", "stone", "completed", "", 520));
        assertFalse(actor.offerFast(offer(fast, rock, 521), 521, 522));
    }

    @Test void aDiagnosticOrCustomLaunchAndPendingRealWorkForbidAnUnrequestedWalk() throws Exception {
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

    private void eyeApproach() {
        var job = new Task("locate", EYE, "search:12", 3, null, true, "model");
        work.remember(job, new TaskReceipt("locate", "eye", job.target(), "blocked", "boat could not launch", 60),
            new EyeFlight.Leg(feet.getX() + 80, feet.getZ(), 4, false));
    }

    @Test void aFailedBoatApproachOffersTheUnseenBankWithoutAnotherThrowOrSwim() {
        eyeApproach();
        tread(feet);
        for (int n = 1; n <= 16; n++) {
            var p = feet.east(n);
            seen(p.up(), Blocks.AIR);
            seen(p, Blocks.AIR);
            if (n <= 8) seen(p.down(), Blocks.WATER);
        }
        var sites = ground();
        var check = sites.onward(work.route(61), new Vec3d(0, 0, 1), true, o -> true);
        assertNotNull(check);
        assertEquals("bank_view", check.target());
        assertTrue(check.stationary());
        assertNull(sites.step(feet.east()));
        assertTrue(work.permitsCustom(check, 62));
        assertTrue(work.select(offer(work, check, 65), 65, 72));
        var active = work.claim(72, sites::onwardLive, item -> fail("no spending"));
        assertNotNull(active);
        assertEquals(EXPLORE, active.task.kind());
        assertFalse(sites.revealed(check));
        seen(check.focus(), Blocks.SAND);
        seen(check.focus().south(), Blocks.SAND);
        assertTrue(sites.revealed(check));
        assertFalse(sites.onwardLive(check));
        work.finish();
        assertNull(sites.onward(work.route(80), new Vec3d(0, 0, 1), true, o -> work.fresh(o, 80)));
        assertNull(work.route(361));
    }

    @Test void successfulSurveyCanCheckARealExitFromAShallowStanceButCannotWalk() {
        var trip = new Task("fortress", EXPLORE, "seek:fortress", 64, null, true, "model");
        work.remember(trip, new TaskReceipt(trip.id(), "explore", trip.target(), "completed", "distance reached", 15));
        var field = new Task("short", GATHER_FOOD, "food", 1, null, true, "field");
        work.remember(field, new TaskReceipt("short", "gather_food", "food", "completed", "already supplied", 16));
        assertNull(work.intent(17));
        assertSame(trip, work.route(17).order());
        tread(feet);
        seen(feet, Blocks.WATER);
        tread(feet.east());
        var sites = ground();
        var check = sites.onward(work.route(17), new Vec3d(0, 0, 1), false, o -> true);
        assertNotNull(check);
        assertTrue(check.stationary());
        assertEquals("route_view", check.target());
        assertTrue(work.permitsCustom(check, 20));
        assertNull(sites.step(feet.east()));
        seen(feet.east().up(), Blocks.NETHERRACK);
        assertFalse(ground().onwardLive(check));
        seen(feet.east().up(), Blocks.AIR);
        seen(feet.down(), Blocks.WATER);
        assertNull(ground().onward(work.route(17), new Vec3d(0, 0, 1), false, o -> true));
        work.supersede();
        assertFalse(work.permitsCustom(check, 22));
    }

    @Test void bypassMustGetCloserAroundAnObservedObstacleAndRetainTheDryReturn() {
        eyeApproach();
        tread(feet);
        tread(feet.east());
        seen(feet.east().down(), Blocks.WATER);
        for (int n = 0; n <= 5; n++) tread(feet.south().east(n));
        var sites = ground();
        var check = sites.onward(work.route(65), EAST, true, o -> true);
        assertNotNull(check);
        assertEquals("dry_flank", check.target());
        assertTrue(check.stand().getX() >= feet.getX() + 3);
        assertTrue(sites.onwardLive(check));
        assertEquals(feet.south(), sites.step(check.stand()));
        assertFalse(sites.revealed(check));
        assertNull(sites.onward(work.route(65), EAST, false, o -> "dry_flank".equals(o.target())));
        tread(feet.east());
        assertFalse(ground().onwardLive(check));
        seen(feet.east().down(), Blocks.WATER);
        seen(feet.south().east(2), Blocks.LAVA);
        assertFalse(ground().onwardLive(check));
    }

    @Test void lostTravelSuppliesCanBeCollectedOnlyFromWitnessedDryGround() {
        tread(feet);
        tread(feet.east());
        tread(feet.east(2));
        var wet = feet.east(2);
        seen(wet, Blocks.WATER);
        var sites = ground();
        assertEquals(feet.east(), sites.pickup(Vec3d.ofCenter(wet), true));
        assertNull(sites.pickup(Vec3d.ofCenter(wet).add(.2, 0, 0), true));
        assertNull(sites.pickup(Vec3d.ofCenter(wet), false));
        for (var item : List.of(Items.ENDER_EYE, Items.OAK_BOAT)) {
            var drop = new Option(COLLECT_DROPS, "drop", wet, feet.east(), null, null, null, item, 34, "Drop", 60);
            work.reset();
            assertFalse(work.permitsCustom(drop, 62));
            eyeApproach();
            assertTrue(work.permitsCustom(drop, 62));
            assertTrue(work.select(offer(work, drop, 63), 63, 66));
            var claim = work.claim(66, o -> work.permitsCustom(o, 66), i -> 2);
            assertFalse(claim.gained(i -> 2));
            assertTrue(claim.gained(i -> 3));
            work.finish();
            assertFalse(work.fresh(drop, 68));
            work.supersede();
            assertFalse(work.permitsCustom(drop, 70));
        }
    }

    @Test void settledEyeAllowsTheVisibleDropButNoTripOrNewThrow() {
        var eye = new Task("locate", EYE, "locate", 1, null, true, "model");
        work.remember(eye, new TaskReceipt("locate", "eye", "locate", "completed", "bearing", 10));
        assertTrue(work.route(12).recover(Items.ENDER_EYE));
        assertFalse(work.route(12).canScout());
        tread(feet);
        tread(feet.north());
        assertNull(ground().onward(work.route(12), EAST, true, o -> true));
        work.reset();
        assertNull(work.route(13));
    }
}
