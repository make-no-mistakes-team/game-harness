package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.EndPortalFrameBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class EndActivationTest {
    private static final BlockPos CENTER = new BlockPos(-29, -15, 54);
    private static final BlockPos ANCHOR = CENTER.south(2);
    private static final BlockPos STAND = CENTER.south(3);
    private final Map<BlockPos, BlockState> observed = new HashMap<>();
    private final Map<BlockPos, Integer> age = new HashMap<>();
    private final EndRing.Sight sight = new EndRing.Sight(observed::get, (p, since) -> age.getOrDefault(p,-1) >= since);
    private static final String REQUEST = """
        {"v":2,"run":"s","planId":"r","basisLife":2,"basisVisit":4,"basisTick":40,
         "basisDimension":"minecraft:overworld","basisWorkIds":[],"replaceQueue":true,"goalComplete":false,
         "tasks":[{"kind":"eye","target":"activate","count":12,"x":-29,"y":-15,"z":56,"dependsOnPrevious":false}]}
        """;

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private TaskRunner.Task task(int limit) {
        return StrategistBridge.parsePlan(REQUEST.replace("\"count\":12", "\"count\":" + limit), "s").tasks().getFirst();
    }

    private void tile(BlockPos at, BlockState state, int tick) {
        observed.put(at, state);
        age.put(at, tick);
    }

    private void frame(BlockPos at, Direction facing, boolean filled, int tick) {
        tile(at, Blocks.END_PORTAL_FRAME.getDefaultState().with(EndPortalFrameBlock.FACING, facing)
            .with(EndPortalFrameBlock.EYE, filled), tick);
    }

    private void room(Set<BlockPos> empty) {
        for (int x = -4; x <= 4; x++) for (int z = -4; z <= 9; z++) {
            var pad = CENTER.add(x, 0, z);
            boolean inside = Math.abs(x) <= 1 && Math.abs(z) <= 1;
            tile(pad.down(), (inside ? Blocks.LAVA : Blocks.STONE_BRICKS).getDefaultState(), 0);
            for (int y = 0; y < 3; y++) tile(pad.up(y), Blocks.AIR.getDefaultState(), 0);
        }
        for (int n = -1; n <= 1; n++) {
            for (var pos : List.of(CENTER.add(n,0,2), CENTER.add(n,0,-2), CENTER.add(2,0,n), CENTER.add(-2,0,n))) {
                var face = Direction.getFacing(CENTER.getX() - pos.getX(), 0, CENTER.getZ() - pos.getZ());
                frame(pos, face, empty != null && !empty.contains(pos), 0);
            }
        }
    }

    private EndActivation.Action decide(EndActivation job, BlockPos feet, int count, int tick) {
        var eye = Vec3d.ofBottomCenter(feet).add(0, 1.62, 0);
        return job.decide(tick, feet, eye, Vec3d.ofCenter(CENTER).subtract(eye).normalize(), sight, count,
            p -> eye.distanceTo(Vec3d.ofCenter(p)) <= 3.8 && (feet.getY() > p.getY()
                || Math.abs(feet.getX() - p.getX()) + Math.abs(feet.getZ() - p.getZ()) <= 3));
    }

    @Test void onlyExactDirectBudgetWithObservedAnchorCanBegin() {
        for (var bad : List.of(REQUEST.replace("12","0"), REQUEST.replace("12","13"), REQUEST.replace(
                "\"x\":-29,\"y\":-15,\"z\":56","\"x\":null,\"y\":null,\"z\":null")))
            assertFalse(StrategistBridge.parsePlan(bad, "s").invalid().isEmpty());
        assertNull(EndActivation.begin(new TaskRunner.Task("bad", TaskRunner.TaskKind.EYE, "activate", 1, ANCHOR, true, "field")));
        var task = task(12);
        assertEquals(ANCHOR, task.pos());
        assertTrue(EndActivation.requested(task));
        assertNull(EyeSearch.Search.authorize(task));
        assertEquals("blocked", decide(EndActivation.begin(task), STAND, 12, 1).outcome());
        room(Set.of(ANCHOR, ANCHOR.east()));
        assertEquals("blocked", decide(EndActivation.begin(task(1)), STAND, 12, 1).outcome());
        assertEquals("blocked", decide(EndActivation.begin(task(12)), STAND, 1, 1).outcome());
        frame(ANCHOR.east(), Direction.EAST, false, 1);
        assertEquals("blocked", decide(EndActivation.begin(task(12)), STAND, 12, 1).outcome());
    }

    @Test void approachAndFillOneRingWithoutEnteringOrAssumingTheField() {
        room(null);
        var all = new HashMap<>(observed);
        observed.entrySet().removeIf(e -> EndRing.frame(e.getValue()) && !e.getKey().equals(ANCHOR));
        var job = EndActivation.begin(task(12));
        var feet = CENTER.south(9);
        var used = new HashSet<BlockPos>();
        boolean sawFirst = false, verified = false;
        int tick = 0;
        for (int i = 0; i < 100; i++) {
            int before = 12 - used.size();
            var action = decide(job, feet, before, ++tick);
            if (action.kind() == EndActivation.Kind.LOOK) {
                if (!sawFirst) {
                    assertTrue(used.isEmpty());
                    observed.putAll(all);
                    sawFirst = true;
                } else if (before == 0) {
                    tile(CENTER, Blocks.END_PORTAL.getDefaultState(), tick);
                }
            } else if (action.kind() == EndActivation.Kind.WALK) {
                var at = action.at();
                assertEquals(1, Math.abs(at.getX()-feet.getX()) + Math.abs(at.getZ()-feet.getZ()));
                assertTrue(EndRing.around(CENTER).outside(at));
                assertTrue(EndRing.support(observed.get(at.down())));
                feet = at;
            } else if (action.kind() == EndActivation.Kind.INSERT) {
                assertTrue(sawFirst);
                assertTrue(used.add(action.at()), "duplicate frame");
                assertTrue(EyeSearch.emptyFrame(observed.get(action.at())));
                assertFalse(job.ready(tick, 2, true));
                assertTrue(job.ready(++tick, 2, true));
                job.issued(tick, before, 2, before);
                assertTrue(job.committed());
                assertNull(job.settle(++tick, before - 1, before - 1, sight, false));
                assertTrue(job.committed());
                tile(action.at(), observed.get(action.at()).with(EndPortalFrameBlock.EYE, true), ++tick);
                assertNull(job.settle(tick, before - 1, before - 1, sight, false));
                assertFalse(job.committed());
            } else {
                assertEquals("completed", action.outcome(), job.status());
                assertEquals(CENTER, action.at());
                verified = true;
                break;
            }
        }
        assertTrue(verified);
        assertEquals(12, job.confirmed());
    }

    @Test void wrongSlotAndLostAimDoNotPayAndRetirementOnlySettlesTheIssuedUse() {
        room(Set.of(ANCHOR));
        var job = EndActivation.begin(task(1));
        assertEquals(ANCHOR, decide(job, STAND, 1, 1).at());
        assertFalse(job.ready(1,2,true));
        assertFalse(job.ready(2,3,true));
        assertFalse(job.ready(3,3,false));
        assertFalse(job.ready(4,3,true));
        assertTrue(job.ready(5,3,true));
        job.issued(5,1,3,1);
        frame(ANCHOR, Direction.NORTH, true, 6);
        assertNull(job.settle(6,1,1,sight,true));
        assertNull(job.settle(7,0,1,sight,true));
        assertTrue(job.committed());
        assertEquals("partial", job.settle(24,0,0,sight,true));
        assertEquals(1, job.confirmed());
        assertFalse(job.committed());
    }

    @Test void staleFieldAndWrongReceiptCannotProduceSuccess() {
        room(Set.of(ANCHOR));
        var job = EndActivation.begin(task(1));
        assertEquals(ANCHOR, decide(job, STAND, 1, 1).at());
        job.issued(3,1,3,1);
        frame(ANCHOR, Direction.NORTH, true, 2);
        assertNull(job.settle(4,0,0,sight,false));
        frame(ANCHOR, Direction.SOUTH, true, 5);
        assertNull(job.settle(10,0,0,sight,false));
        assertEquals("partial",job.settle(63,0,0,sight,false));
        assertEquals(0,job.confirmed());
        room(Set.of());
        job = EndActivation.begin(task(1));
        tile(CENTER, Blocks.END_PORTAL.getDefaultState(), 4);
        tile(STAND.west(), Blocks.END_PORTAL.getDefaultState(), 16);
        assertEquals(EndActivation.Kind.LOOK, decide(job,STAND,0,16).kind());
        tile(CENTER.north(), Blocks.END_PORTAL.getDefaultState(), 17);
        assertEquals("completed",decide(job,STAND,0,17).outcome());
    }

    @Test void onlyTheSameInterruptedJobRetainsReceiptsAndNoUseSurvivesReset() {
        var actor = new EyeSearch(null, null, null, null);
        var task = task(2);
        var job = actor.startActivation(task);
        room(Set.of(ANCHOR, ANCHOR.east()));
        var use = decide(job,STAND,2,1);
        assertEquals(EndActivation.Kind.INSERT, use.kind());
        assertFalse(job.ready(1,1,true));
        assertTrue(job.ready(2,1,true));
        job.issued(2,2,1,2);
        assertTrue(actor.committed());
        tile(use.at(), observed.get(use.at()).with(EndPortalFrameBlock.EYE,true), 3);
        assertNull(job.settle(3,1,1,sight,false));
        assertFalse(actor.committed());
        actor.finish(task,true);
        assertSame(job,actor.startActivation(task));
        assertEquals(1,job.confirmed());
        var next = decide(job,STAND,1,4);
        assertEquals(EndActivation.Kind.INSERT,next.kind());
        assertNotEquals(use.at(),next.at());
        actor.finish(task,true);
        actor.resetForLife();
        assertNotSame(job,actor.startActivation(task));
        assertFalse(actor.committed());
        actor.finish(task,false);
        job = actor.startActivation(task);
        assertEquals(EndActivation.Kind.WALK, decide(job,CENTER.south(9),1,5).kind());
        actor.finish(task,false);
        assertFalse(actor.committed());
        assertNull(actor.startActivation(task).walkingTo());
    }

    @Test void previouslyPaidSocketReopeningStopsInsteadOfSpendingAgain() {
        var job = EndActivation.begin(task(2));
        room(Set.of(ANCHOR));
        assertEquals(ANCHOR,decide(job,STAND,2,1).at());
        job.issued(2,2,0,2);
        frame(ANCHOR,Direction.NORTH,true,3);
        assertNull(job.settle(3,1,1,sight,false));
        frame(ANCHOR,Direction.NORTH,false,4);
        assertEquals("partial",decide(job,STAND,1,4).outcome());
        assertFalse(job.committed());
    }

    @Test void aLostTreadOrObstructedApproachConfersNoUse() {
        room(Set.of(ANCHOR));
        var start = CENTER.south(8);
        for (var d : Direction.Type.HORIZONTAL) tile(start.offset(d).down(), Blocks.LAVA.getDefaultState(), 0);
        var job = EndActivation.begin(task(12));
        assertEquals("blocked", decide(job,start,12,1).outcome());
        assertFalse(job.committed());
        assertEquals("blocked", decide(job,CENTER,12,2).outcome());
        assertFalse(job.outside(Vec3d.ofCenter(CENTER.south()).add(0,0,.7)));
    }
}
