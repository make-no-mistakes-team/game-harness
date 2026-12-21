package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.gameharness.survival.PortalCaster.ShoreSite;
import io.gameharness.survival.PortalCaster.Stage;
import io.gameharness.survival.PortalWorksite.Method;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.NetherPortalBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Exercise the final live sample, normal task retirement, visit reset and
 * the actual progress writer. The test supplies local blocks and movement. */
final class PortalTransferTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static ShoreSite site(int x, Direction along) {
        return new ShoreSite(new BlockPos(x, 64, 4), along, along.rotateYClockwise());
    }

    private static PortalProjects.Saved paid(ShoreSite site, Method method, boolean mixed) {
        var work = new PortalWorksite(site, method, List.of(), List.of(), 0);
        Set<BlockPos> passive = method == Method.SHORE ? Set.copyOf(site.passiveCells()) : Set.of();
        var poured = new HashSet<>(site.allFrameCells());
        poured.removeAll(passive);
        if (method == Method.FRAME) poured.clear();
        if (mixed) {
            poured.remove(site.a2().up(3));
            poured.remove(site.a1().down());
            poured.remove(site.a0().up(2));
            if (method == Method.MOLD) poured.remove(site.a3());
            var initial = new PortalProjects.Saved(work, Stage.CAST_WATERFALL, Set.of(), Set.of(),
                passive, poured, Set.of(), null, null, null, passive.size() + poured.size(), false);
            work = initial.handFinish().work();
        }
        Set<BlockPos> placed = work.method() == Method.FRAME ? Set.copyOf(site.allFrameCells()) : Set.of();
        return new PortalProjects.Saved(work, Stage.ENTER_PORTAL, Set.of(), placed, passive, poured,
            Set.of(), null, null, null, 10, true);
    }

    private static final class Visit {
        final GuiHands gui = new GuiHands(null);
        final RouteExecutor route = new RouteExecutor(null, null, null);
        final PortalCaster portal = new PortalCaster(null, null, null, null, route, gui);
        final TaskRunner runner = new TaskRunner(null, null, null, new Pathfinder(), route, gui,
            new SurvivalReflexes(null, null, null, gui, null), null, null, portal, "nether_portal");
        final Map<BlockPos, BlockState> blocks = new HashMap<>();

        Visit(PortalProjects.Saved paid) {
            portal.restore(paid);
            build(paid.work().site());
        }

        void build(ShoreSite s) {
            for (var p : s.allFrameCells()) blocks.put(p, Blocks.OBSIDIAN.getDefaultState());
            for (var p : s.interiorCells()) blocks.put(p, Blocks.NETHER_PORTAL.getDefaultState()
                .with(NetherPortalBlock.AXIS, s.along().getAxis()));
        }

        void sample(BlockPos feet, int tick) {
            var body = new Box(feet.getX()+.2, feet.getY(), feet.getZ()+.2,
                feet.getX()+.8, feet.getY()+1.8, feet.getZ()+.8);
            portal.observeOverworld(feet, body, p -> blocks.getOrDefault(p, Blocks.AIR.getDefaultState()), tick);
        }

        // Set only the order and resolved block normally selected by enterGate.
        void order(TaskKind kind, String target, BlockPos resolved) throws ReflectiveOperationException {
            var task = new TaskRunner.Task("move", kind, target, 1, null, true, "model");
            assertTrue(runner.applyModelPlan(List.of(task), false, true, null, 0, 1, Set.of()).accepted());
            var queue = TaskRunner.class.getDeclaredField("queue");
            queue.setAccessible(true);
            var active = TaskRunner.class.getDeclaredField("active");
            var block = TaskRunner.class.getDeclaredField("activeTargetBlock");
            active.setAccessible(true);
            block.setAccessible(true);
            active.set(runner, ((java.util.Deque<?>) queue.get(runner)).removeFirst());
            block.set(runner, resolved);
        }

        JsonObject progress() {
            var out = new JsonObject();
            AgentClient.addPortalProgress(out, portal, "nether_portal");
            return JsonParser.parseString(out.toString()).getAsJsonObject();
        }

        JsonObject transfer(int tick) {
            runner.dimensionChanged(tick, World.OVERWORLD, World.NETHER);
            assertFalse(portal.isActive());
            assertNull(portal.site());
            return progress();
        }
    }

    private static void noCredit(JsonObject out) {
        assertEquals(0, out.get("frame_blocks").getAsInt());
        assertFalse(out.get("ignited").getAsBoolean());
        assertFalse(out.has("cast_method"));
        assertFalse(out.has("cast_placed_cells"));
    }

    @Test void modelCanEnterAPausedHybridThroughEitherInteriorLane() throws Exception {
        for (var method : List.of(Method.SHORE, Method.MOLD)) {
            var site = site(11, method == Method.MOLD ? Direction.SOUTH : Direction.WEST);
            var visit = new Visit(paid(site, method, true));
            var expected = visit.progress();
            visit.portal.clearActive();
            visit.order(TaskKind.INTERACT_BLOCK, "minecraft:nether_portal", site.a1());
            visit.sample(site.a2(), 700);
            var out = visit.transfer(701);
            assertEquals(expected, out);
            assertEquals("completed", visit.runner.recentReceipts().getLast().outcome());
            assertEquals(method == Method.MOLD ? "mold" : "shore", out.get("cast_method").getAsString());
            assertEquals(10, out.get("cast_frame_blocks").getAsInt());
            var cells = new HashSet<BlockPos>();
            for (var key : List.of("cast_passive_cells", "cast_poured_cells", "cast_placed_cells")) {
                for (var value : out.getAsJsonArray(key)) {
                    var xyz = value.getAsJsonArray();
                    assertTrue(cells.add(new BlockPos(xyz.get(0).getAsInt(), xyz.get(1).getAsInt(), xyz.get(2).getAsInt())));
                }
            }
            assertEquals(Set.copyOf(site.allFrameCells()), cells);
            assertEquals(method == Method.MOLD ? 4 : 3, out.getAsJsonArray("cast_placed_cells").size());
            assertEquals(out.get("cast_passive_blocks").getAsInt(), out.getAsJsonArray("cast_passive_cells").size());
            assertEquals(out.get("cast_lava_deposits").getAsInt(), out.getAsJsonArray("cast_poured_cells").size());
            var arrival = new PortalArrival();
            arrival.begin(701);
            arrival.rendered(705);
            assertFalse(arrival.active(735));
            assertEquals(expected, visit.progress(), "arrival publication keeps this crossing");
            visit.runner.dimensionChanged(736, World.NETHER, World.OVERWORLD);
            noCredit(visit.progress());
        }
    }

    @Test void walkingIntoAnEarlierGateCreditsOnlyItsOwnPayments() throws Exception {
        var original = site(0, Direction.EAST);
        var other = site(80, Direction.SOUTH);
        var visit = new Visit(paid(original, Method.SHORE, true));
        var expected = visit.progress();
        visit.portal.clearActive();
        visit.portal.restore(paid(other, Method.FRAME, false));
        visit.build(other);
        visit.portal.clearActive();
        visit.order(TaskKind.NAVIGATE, "safe bank", null);
        visit.sample(original.a1(), 80);
        assertEquals(expected, visit.transfer(81));
        assertEquals("replaced", visit.runner.recentReceipts().getLast().outcome());
    }

    @Test void casterAndUnorderedMovementPreservePureReceiptsWithoutInventingManualCells() throws Exception {
        for (var method : Method.values()) for (boolean active : List.of(true, false)) {
            var site = site(8, Direction.NORTH);
            var visit = new Visit(paid(site, method, false));
            var expected = visit.progress();
            if (active) visit.order(TaskKind.CAST_PORTAL, method == Method.FRAME ? "frame" : "shore", null);
            else visit.portal.clearActive();
            visit.sample(site.a1(), 12);
            var out = visit.transfer(13);
            assertEquals(expected, out);
            assertEquals(10, out.get("frame_blocks").getAsInt());
            assertTrue(out.get("ignited").getAsBoolean());
            assertEquals(method != Method.FRAME, out.has("cast_method"));
            assertFalse(out.has("cast_placed_cells"));
            if (active) assertEquals("completed", visit.runner.recentReceipts().getLast().outcome());
        }
    }

    @Test void aDifferentGateWrongAxisMissingFrameOrPartialFieldCannotReuseTheLatch() {
        var site = site(3, Direction.EAST);
        var unrelated = site(14, Direction.NORTH);
        for (String defect : List.of("unrelated", "axis", "frame", "field", "left", "stale")) {
            var visit = new Visit(paid(site, Method.SHORE, true));
            visit.portal.clearActive();
            visit.build(unrelated);
            visit.sample(site.a1(), 25);
            var feet = site.a1();
            switch (defect) {
                case "unrelated" -> feet = unrelated.a1();
                case "left" -> feet = site.a2().north();
                case "axis" -> visit.blocks.put(site.a2().up(), Blocks.NETHER_PORTAL.getDefaultState()
                    .with(NetherPortalBlock.AXIS, Direction.Axis.Z));
                case "frame" -> visit.blocks.remove(site.a1().down());
                case "field" -> visit.blocks.remove(site.a2().up(2));
            }
            if (!defect.equals("stale")) visit.sample(feet, 26);
            noCredit(visit.transfer(27));
        }
    }

    @Test void onlyTheBoundNetherFieldCanClaimAnInteraction() throws Exception {
        var site = site(3, Direction.EAST);
        for (String defect : List.of("unbound", "other", "end")) {
            var visit = new Visit(paid(site, Method.MOLD, true));
            visit.portal.clearActive();
            visit.order(TaskKind.INTERACT_BLOCK, defect.equals("end") ? "end_portal" : "nether_portal",
                defect.equals("unbound") ? null : defect.equals("other") ? site.a1().north() : site.a1());
            visit.sample(site.a1(), 25);
            noCredit(visit.transfer(26));
            assertEquals("replaced", visit.runner.recentReceipts().getLast().outcome());
        }
    }

    @Test void anActiveCastCannotClaimADifferentFinishedProject() throws Exception {
        var original = site(1, Direction.EAST);
        var other = site(30, Direction.WEST);
        var visit = new Visit(paid(original, Method.SHORE, true));
        visit.portal.clearActive();
        visit.portal.restore(paid(other, Method.FRAME, false));
        visit.order(TaskKind.CAST_PORTAL, "frame", null);
        visit.sample(original.a1(), 18);
        noCredit(visit.transfer(19));
        assertEquals("replaced", visit.runner.recentReceipts().getLast().outcome());
    }

    @Test void aRealFieldCannotSupplyMissingPaymentOrContact() {
        var site = site(1, Direction.EAST);
        var paid = paid(site, Method.FRAME, false);
        var partial = new HashSet<>(paid.placed());
        partial.remove(site.a0());
        var missing = new PortalProjects.Saved(paid.work(), Stage.PLACE_FRAME, Set.of(), partial, Set.of(),
            Set.of(), Set.of(), null, null, null, 9, false);
        var visit = new Visit(missing);
        visit.portal.clearActive();
        visit.sample(site.a1(), 51);
        noCredit(visit.transfer(52));

        var rim = new Visit(paid);
        var p = site.a1();
        var body = new Box(p.getX()+.2, p.getY(), p.getZ()-.4, p.getX()+.8, p.getY()+1.8, p.getZ()+.2);
        assertTrue(body.intersects(new Box(p)));
        rim.portal.observeOverworld(p.north(), body, rim.blocks::get, 51);
        noCredit(rim.transfer(52));
    }

    @Test void deathAndOtherTransfersRetireContactBeforeAnotherVisit() {
        var site = site(3, Direction.EAST);
        for (String defect : List.of("death", "reverse", "end")) {
            var visit = new Visit(paid(site, Method.SHORE, true));
            visit.sample(site.a1(), 25);
            switch (defect) {
                case "death" -> visit.runner.resetForLife();
                case "reverse" -> visit.runner.dimensionChanged(26, World.NETHER, World.OVERWORLD);
                case "end" -> visit.runner.dimensionChanged(26, World.OVERWORLD, World.END);
            }
            noCredit(visit.progress());
            noCredit(visit.transfer(27));
        }
    }
}
