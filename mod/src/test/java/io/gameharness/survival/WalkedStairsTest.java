package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class WalkedStairsTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final BlockPos bottom = new BlockPos(-61, -53, 105);
    private final Perception sight = new Perception(null, false);
    private final TravelProgress progress = new TravelProgress();
    private final Pathfinder paths = new Pathfinder();

    private void tread(BlockPos p) {
        sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
        for (int i = 0; i <= 2; i++) sight.recordObserved(p.up(i), Blocks.AIR.getDefaultState(), false);
    }

    private List<BlockPos> switchback() {
        var stairs = new ArrayList<BlockPos>();
        for (int h = 0; h <= 133; h++) {
            var p = bottom.up(h).east(Math.min(50, h)).south(Math.min(27, Math.max(0, h - 50)))
                .west(Math.max(0, h - 77));
            tread(p);
            stairs.add(p);
        }
        return stairs;
    }

    private void walk(BlockPos p, int tick) {
        sight.recordTread(p);
        progress.observe(p, true, tick, tick, false);
    }

    private void die() {
        progress.reset();
        sight.resetForLife();
    }

    private void completeWithNoCuts(BlockPos start, BlockPos target, int tick) {
        var from = start;
        progress.begin(from, target, tick);
        progress.observe(from, true, tick, 0, false);
        for (int legs = 0; legs < 40 && !from.equals(target); legs++) {
            var back = progress.returnToward(sight, from, target, 1, ++tick);
            assertNotNull(back, "lost the previous flight at " + from);
            var plan = back.plan(paths, sight, null, from, 0, tick);
            assertNotNull(plan, "no verified next leg from " + from);
            assertTrue(back.owns(plan));
            assertTrue(plan.steps().size() <= 16 && !plan.isEmpty());
            assertTrue(plan.observedTravel());
            for (var step : plan.steps()) {
                assertEquals(from, step.from());
                assertTrue(step.toBreak().isEmpty() && step.toPlace().isEmpty());
                assertTrue(LavaSurvey.tread(sight, step.to()));
                from = step.to();
                walk(from, ++tick);
            }
            if (from.getSquaredDistance(target) <= 1) return;
        }
        assertEquals(target, from);
    }

    @Test void afterADeathAndAFoodDetourTheReturnRejoinsAndFollowsATurnedFlight() {
        sight.enterDimension(World.OVERWORLD);
        var stairs = switchback();
        int tick = 0;
        for (var p : stairs.reversed()) walk(p, ++tick);
        for (var p : stairs) walk(p, ++tick);
        var old = bottom.west(10);
        tread(old);
        die();
        // A whole later life can outlast the short route hint and the block
        // map pruning threshold. Old ore or arbitrary air isn't pinned by this.
        for (int i = 0; i < 1700; i++) {
            var p = bottom.up(100).south(300 + i);
            tread(p);
            walk(p, ++tick);
        }
        die();
        sight.trimOldMemory(bottom.up(300), tick + 1000);
        assertNull(sight.getObserved(old));
        assertTrue(LavaSurvey.tread(sight, bottom));
        BlockPos top = stairs.getLast();
        for (int i = 0; i <= 27; i++) {
            var p = top.north(i).down(Math.min(6, i));
            tread(p);
            walk(p, ++tick);
        }
        var from = top.north(27).down(6);
        assertNull(progress.descentRoute(paths, sight, null, from, bottom, 1, tick));
        completeWithNoCuts(from, bottom, tick);
    }

    @Test void aMissingConnectionCanBeInspectedAndRejoinedOnlyAfterANewObservation() {
        var stairs = switchback();
        stairs.forEach(sight::recordTread);
        die();
        var top = stairs.getLast();
        var from = top.north(17);
        for (int i = 5; i <= 17; i++) tread(top.north(i));
        progress.begin(from, bottom, 10);
        var back = progress.returnToward(sight, from, bottom, 2, 10);
        var partial = back.plan(paths, sight, null, from, 0, 10);
        assertNotNull(partial);
        assertEquals(top.north(5), partial.bestNode());
        assertNull(back.plan(paths, sight, null, partial.bestNode(), 0, 110));
        assertTrue(back.looking(111));
        assertFalse(back.stopped());
        for (int i = 1; i < 5; i++) tread(top.north(i));
        var leg = back.plan(paths, sight, null, partial.bestNode(), 0, 123);
        assertNotNull(leg);
        assertEquals(top, leg.bestNode());
        assertTrue(leg.steps().stream().allMatch(s -> s.toBreak().isEmpty()));
    }

    @Test void aFloodedOrLostTreadDoesNotAuthorizeBlindExcavationAndFailuresAreBounded() {
        for (var block : List.of(Blocks.WATER, Blocks.LAVA, Blocks.BEDROCK, Blocks.DIAMOND_ORE)) {
            var stairs = switchback();
            stairs.forEach(sight::recordTread);
            die();
            var top = stairs.getLast();
            sight.recordObserved(stairs.get(132), block.getDefaultState(), false);
            progress.begin(top, bottom, 1);
            var back = progress.returnToward(sight, top, bottom, 2, 1);
            for (int tick = 1; tick <= 41; tick += 20) {
                assertNull(back.plan(paths, sight, null, top, 5, tick));
            }
            assertTrue(back.stopped());
        }
    }

    @Test void newLifeAndDimensionDiscardAuthorityAndNewDigOrdersCannotUseOldFootCoordinates() {
        sight.enterDimension(World.OVERWORLD);
        var stairs = switchback();
        stairs.forEach(sight::recordTread);
        var top = stairs.getLast();
        die();
        progress.begin(top, null, 2);
        assertNull(progress.returnToward(sight, top, bottom, 1, 2));
        progress.begin(top, bottom.east(9), 3);
        assertNull(progress.returnToward(sight, top, bottom.east(9), 1, 3));
        progress.begin(top, bottom, 4);
        var before = progress.returnToward(sight, top, bottom, 1, 4);
        assertNotNull(before);
        sight.enterDimension(World.NETHER);
        assertNull(progress.returnToward(sight, top, bottom, 1, 5));
        progress.begin(top, bottom, 6);
        assertNull(progress.returnToward(sight, top, bottom, 1, 6));
        sight.enterDimension(World.OVERWORLD);
        progress.begin(top, bottom, 7);
        var after = progress.returnToward(sight, top, bottom, 1, 7);
        assertNotNull(after);
        assertNotSame(before, after);
    }

    @Test void anUnvisitedLandingOrTeleportCannotJoinTwoFlights() {
        var stairs = switchback();
        for (var p : stairs.subList(0, 45)) sight.recordTread(p);
        for (var p : stairs.subList(80, 134)) sight.recordTread(p);
        die();
        var from = stairs.getLast();
        progress.begin(from, bottom, 10);
        assertNull(progress.returnToward(sight, from, bottom, 2, 10));
    }

    @Test void overlapJoinsTheTwoEndsOfALongFlightAcrossTheHistoryWindow() {
        // Position the bottom just before the retained overlap, then
        // put the upper landing in the next window. Neither window stores
        // both ends and no direct jump across the gallery is possible.
        for (int i = 205; i >= 1; i--) {
            var p = bottom.north(i);
            tread(p);
            sight.recordTread(p);
        }
        BlockPos top = bottom;
        for (int i = 0; i <= 269; i++) {
            top = bottom.east(i).up(Math.min(i, 60) + Math.max(0, i - 213));
            tread(top);
            sight.recordTread(top);
        }
        die();
        completeWithNoCuts(top, bottom, 1200);
    }

    @Test void aShortKnownHeadClearanceCanRejoinWithoutRecuttingTheFlight() {
        var stairs = switchback();
        stairs.forEach(sight::recordTread);
        die();
        var top = stairs.getLast();
        var from = top.north(6);
        for (int i = 1; i <= 6; i++) tread(top.north(i));
        var cap = top.north(3).up();
        sight.recordObserved(cap, Blocks.DIRT.getDefaultState(), false);
        progress.begin(from, bottom, 1);
        var back = progress.returnToward(sight, from, bottom, 2, 1);
        var plan = back.plan(paths, sight, null, from, 0, 1);
        assertNotNull(plan);
        assertEquals(top, plan.bestNode());
        assertEquals(List.of(cap), plan.steps().stream().flatMap(s -> s.toBreak().stream()).toList());
        // Now the observed lip has changed. A subsequent replan must not
        // approve the old cut next to an exposed inlet.
        sight.recordObserved(cap.east(), Blocks.WATER.getDefaultState(), false);
        back.failed(5);
        var second = back.plan(paths, sight, null, from, 0, 18);
        assertTrue(second == null || second.steps().stream().allMatch(s -> s.toBreak().isEmpty()));
    }

    @Test void aChangedRouteOrASideStepReplansFromTheCurrentFooting() {
        var stairs = switchback();
        stairs.forEach(sight::recordTread);
        die();
        var top = stairs.getLast();
        progress.begin(top, bottom, 1);
        var back = progress.returnToward(sight, top, bottom, 2, 1);
        var first = back.plan(paths, sight, null, top, 0, 1);
        assertNotNull(first);
        var displaced = stairs.get(128).south();
        tread(displaced);
        back.failed(12);
        assertFalse(back.owns(first));
        var resumed = back.plan(paths, sight, null, displaced, 0, 40);
        assertNotNull(resumed);
        assertEquals(displaced, resumed.steps().getFirst().from());
        assertTrue(resumed.steps().stream().allMatch(step -> step.toPlace().isEmpty() && step.toBreak().isEmpty()));
        progress.begin(displaced, top, 55);
        assertNull(progress.returnToward(sight, displaced, bottom, 2, 56));
    }
}
