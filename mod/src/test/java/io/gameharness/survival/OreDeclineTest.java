package io.gameharness.survival;

import static io.gameharness.survival.FieldWork.When.*;
import static io.gameharness.survival.TaskRunner.TaskKind.*;
import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.TaskRunner.Task;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class OreDeclineTest {
    private static final BlockPos FEET = BlockPos.ORIGIN;
    private static final BlockPos SITE = FEET.east(6);
    private final Task parent = new Task("cave", EXPLORE_CAVE, "iron", 16, null, true, "model");
    private final Perception sight = new Perception(null, false);
    private final MiningFace.Pursuit pursuit = new MiningFace.Pursuit();
    private final FieldWork fields = new FieldWork();
    private final OrderLedger orders = new OrderLedger();
    private final ArrayDeque<Task> queue = new ArrayDeque<>();
    private final List<TaskRunner.TaskReceipt> receipts = new ArrayList<>();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void tread(BlockPos at) {
        sight.recordObserved(at.down(), Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(at, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(at.up(), Blocks.AIR.getDefaultState(), false);
    }

    private void iron(BlockPos at) {
        sight.recordObserved(at, Blocks.IRON_ORE.getDefaultState(), false);
        sight.recordObserved(at.up(), Blocks.AIR.getDefaultState(), false);
    }

    private OreDeposits view(BlockPos from) {
        return new OreDeposits(sight, Vec3d.ofBottomCenter(from), true, p -> false);
    }

    private BlockPos discovery(Task search, BlockPos from, int tier, int blocks) {
        return view(from).prospect(Perception.OreKind.IRON, false, Set.of(),
            p -> !pursuit.declined(p) && !fields.repeatsMiss(search, p, miss -> miss.holds(sight, from, tier, blocks)));
    }

    // Reproduce finishActive in order, including the ledger's conversion
    // of a requeued 'partial' into an interruption and the pursuit reset.
    private void finish(Task work, String result, int tick) {
        var physical = orders.finish(work, queue, result, "test", tick, t -> false, receipts::add);
        if (physical != null) fields.finish(work, physical.outcome(),
            () -> OreDeposits.Refusal.after(sight, pursuit, work.pos(), null, FEET, 2, 0));
        fields.reconcile(orders);
        pursuit.reset();
    }

    private Task interrupt() {
        tread(FEET);
        iron(SITE);
        assertTrue(orders.admit(null, false, queue, List.of(parent), true, Set.of(), 0, 10,
            t -> false, receipts::add).admission().accepted());
        var active = queue.removeFirst();
        fields.accept("near", false, List.of(new FieldWork.Rule(NEARBY, MINE_ORE, "iron", 3)));
        assertTrue(fields.reserve("reserve",
            new FieldWork.Rule(IF_PARTIAL, EXPLORE, "seek:a different cave", 48, parent.id()), 12, orders));
        var trip = fields.choose(false, true, FEET, 15, t -> false, t -> new Task(t.id(), t.kind(), t.target(),
            t.count(), view(FEET).prospect(Perception.OreKind.IRON, true, Set.of(), p -> true), true, t.source()));
        assertEquals(SITE, trip.pos());
        fields.interrupted(active, trip);
        queue.addFirst(active);
        finish(active, "replaced", 15);
        assertEquals("interrupted", receipts.getLast().outcome());
        return trip;
    }

    @Test void theActualMissOutlivesTaskCleanupUntilTheParentsPartialReceipt() {
        var trip = interrupt();
        pursuit.decline(SITE);
        finish(trip, "failed", 70);
        var search = queue.removeFirst();
        assertSame(parent, search);
        assertFalse(pursuit.declined(SITE));
        assertFalse(fields.filledSearch(search));
        iron(SITE);
        assertNull(discovery(search, FEET, 2, 0));
        assertTrue(sight.observedIron().contains(SITE));
        assertNull(fields.choose(true, true, FEET, 75, t -> false, t -> t));
        finish(search, "partial", 90);
        assertEquals("reserve-field-1", fields.choose(true, true, FEET, 91, t -> false, t -> t).id());
        assertNull(fields.choose(true, true, FEET, 92, t -> false, t -> t));
        assertNull(fields.refusal(search, SITE));
    }

    @Test void onlyTriedFacesAreExcludedAndANewViewOrKitCanReopenThem() {
        var trip = interrupt();
        var second = SITE.south();
        iron(second);
        pursuit.decline(SITE);
        pursuit.decline(second);
        finish(trip, "partial", 70);
        var search = queue.removeFirst();
        assertNull(discovery(search, FEET, 2, 0));
        tread(FEET.north());
        assertNull(discovery(search, FEET.north(), 2, 0));
        assertEquals(SITE, discovery(search, FEET, 3, 0));
        assertEquals(SITE, discovery(search, FEET, 2, 4));
        var other = SITE.up(2);
        iron(other);
        assertEquals(other, discovery(search, FEET, 2, 0));
        sight.markOreRetired(other);
        var stance = SITE.west();
        tread(stance);
        assertEquals(SITE, discovery(search, stance, 2, 0));
        assertEquals(SITE, discovery(search, FEET, 2, 0), "a new open side is evidence even from the old stance");
    }

    @Test void sameExposureCanBeUsedFromANewDryStanceAndAnotherParentOrVisit() {
        var trip = interrupt();
        var side = SITE.west();
        tread(side);
        finish(trip, "timeout", 70);
        assertNull(discovery(parent, FEET, 2, 0));
        assertEquals(SITE, discovery(parent, side, 2, 0));
        var other = new Task("other", EXPLORE_CAVE, "iron", 16, null, true, "model");
        assertEquals(SITE, discovery(other, FEET, 2, 0));
        fields.clear();
        assertEquals(SITE, discovery(parent, FEET, 2, 0));
    }

    @Test void requeuedRepairsAndSuccessfulReceiptsDoNotInstallARefusal() {
        var trip = interrupt();
        pursuit.decline(SITE);
        queue.addFirst(trip);
        var repair = new Task("pick", CRAFT, "stone_pickaxe", 1, null, true, "local");
        queue.addFirst(repair);
        finish(trip, "partial", 70);
        assertNull(fields.refusal(parent, SITE));
        assertEquals("interrupted", receipts.getLast().outcome());
        finish(queue.removeFirst(), "completed", 80);
        finish(queue.removeFirst(), "completed", 90);
        assertTrue(fields.filledSearch(queue.removeFirst()));
        assertNull(fields.refusal(parent, SITE));
    }

    @Test void localCooldownLetsAnotherDepositOrNewApproachThrough() {
        var recent = new OreDeposits.Retries();
        iron(SITE);
        pursuit.decline(SITE);
        recent.remember(OreDeposits.Refusal.after(sight, pursuit, null, null, FEET, 2, 0), 210);
        assertTrue(recent.repeated(SITE, 209, miss -> miss.holds(sight, FEET, 2, 0)));
        assertFalse(recent.repeated(SITE.south(), 90, miss -> true));
        assertFalse(recent.repeated(SITE, 90, miss -> miss.holds(sight, FEET, 3, 0)));
        assertFalse(recent.repeated(SITE, 210, miss -> true));
        recent.clear();
        assertFalse(recent.repeated(SITE, 90, miss -> true));
    }

    @Test void bothFuelRangesExcludeUnexposedWetAndRetiredSingletons() {
        var gui = new GuiHands(null);
        var actor = new TaskRunner(null, null, sight, new Pathfinder(), new RouteExecutor(null, null, sight), gui,
            new SurvivalReflexes(null, null, sight, gui, null), null, null, null, "custom");
        var pack = new SimpleInventory(41);
        var near = FEET.east(5);
        var rim = FEET.east(22);
        var far = FEET.east(64);
        for (var p : List.of(near, rim, far)) sight.recordObserved(p, Blocks.COAL_ORE.getDefaultState(), false);
        sight.recordObserved(near.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(near.north(), Blocks.WATER.getDefaultState(), false);
        sight.recordObserved(rim.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(far.up(), Blocks.AIR.getDefaultState(), false);
        assertNull(actor.localCoal(view(FEET), pack, false, p -> true));
        pack.setStack(12, new ItemStack(Items.WOODEN_PICKAXE));
        assertNull(actor.localCoal(view(FEET), pack, true, p -> true));
        var job = actor.localCoal(view(FEET), pack, false, p -> true);
        assertEquals(rim, job.pos());
        assertEquals("local", job.source());
        assertEquals("coal", job.target());
        assertEquals(4, job.count());
        sight.markOreRetired(rim);
        assertEquals(far, actor.localCoal(view(FEET), pack, false, p -> true).pos());
        sight.trimOldMemory(FEET, 900);
        assertNull(actor.localCoal(view(FEET), pack, false, p -> true));
        sight.recordObserved(near.north(), Blocks.STONE.getDefaultState(), false);
        assertNull(actor.localCoal(view(FEET), pack, true, p -> false));
        assertEquals(near, actor.localCoal(view(FEET), pack, true, p -> true).pos());
    }
}
