package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class BranchMineTest {
    private static final BlockPos END = new BlockPos(-8, 24, 5);
    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();
    private final Pathfinder.Options options = Pathfinder.Options.mining(0, true, true).withBareHandedEscape();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void gallery(BlockPos from, int width) {
        for (int x = 0; x < width; ++x) {
            var p = from.west(x);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(2), Blocks.STONE.getDefaultState(), false);
            sight.recordTread(p);
        }
    }

    @Test void turningBesideAnOpenTunnelActuallyOpensTheNextFace() {
        gallery(END, 50);
        gallery(END.south(), 1);
        gallery(END.south(2), 1);
        var from = END.south(2);
        var shortLeg = new BranchMine.Leg(END, Direction.SOUTH, END.south(4));
        var turn = paths.search(sight, null, from, shortLeg, options);
        assertFalse(turn.isEmpty(), "two steps do not reach the new parallel gallery");
        assertEquals(END.south(4), turn.bestNode());
        var leg = new BranchMine.Leg(from, Direction.WEST, from.west(16));
        var plan = paths.search(sight, null, from, leg, options);
        assertTrue(plan.complete());
        assertTrue(plan.steps().stream().noneMatch(s -> s.to().getZ() == END.getZ()));
        assertTrue(plan.steps().stream().anyMatch(s -> !s.toBreak().isEmpty()));
        assertEquals(leg.end(), plan.bestNode());
    }

    @Test void anOldGalleryOneBlockToTheSideIsPoorCoverageWhenFreshRockIsAvailable() {
        gallery(END, 20);
        var face = END.south();
        gallery(face, 1);
        var leg = new BranchMine().next(sight, face, 24, Direction.WEST, 1);
        assertNotNull(leg);
        assertNotEquals(Direction.WEST, leg.heading());
        var plan = paths.search(sight, null, face, leg, options);
        assertTrue(plan.complete());
        assertFalse(plan.steps().getFirst().toBreak().isEmpty());
        // The penalty isn't an exclusion if it's the last viable passage.
        sight.recordObserved(face.south(2), Blocks.LAVA.getDefaultState(), false);
        sight.recordObserved(face.east(2), Blocks.WATER.getDefaultState(), false);
        sight.recordObserved(face.north(2), Blocks.WATER.getDefaultState(), false);
        var only = new BranchMine().next(sight, face, 24, Direction.WEST, 1);
        assertNotNull(only);
        assertEquals(Direction.WEST, only.heading());
    }

    @Test void aConnectedEmptyPassageOneCellOverIsNotAFreshFace() {
        gallery(END, 20);
        gallery(END.south(), 1);
        gallery(END.west(10).south(), 1);
        var from = END.south();
        var leg = new BranchMine.Leg(from, Direction.WEST, from.west(10));
        var plan = paths.search(sight, null, from, leg, options);
        assertTrue(plan.complete());
        assertTrue(plan.steps().stream().anyMatch(step -> !step.toBreak().isEmpty()));
        assertTrue(plan.steps().stream().noneMatch(step -> step.to().getZ() == END.getZ()));
    }

    @Test void aWetDropIsNotADryStartForAGallery() {
        gallery(END, 1);
        var leg = new BranchMine.Leg(END, Direction.WEST, END.west(10).down(3));
        var water = END.west().down();
        sight.recordObserved(water, Blocks.WATER.getDefaultState(), false);
        sight.recordObserved(water.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(water.up(2), Blocks.AIR.getDefaultState(), false);
        var step = new Pathfinder.Step(END, water, Pathfinder.MoveKind.DROP,
            java.util.List.of(), java.util.List.of(), 3);
        assertFalse(leg.allowsStep(step));
    }

    @Test void newAndReturningSearchesPreferOpeningFreshRockToAnotherEndToEndWalk() {
        gallery(END, 50);
        for (int x : new int[]{0, 7, 15, 24, 44, 49}) {
            var at = END.west(x);
            Direction oldWay = x > 24 ? Direction.EAST : Direction.WEST;
            var search = new BranchMine();
            var leg = search.next(sight, at, at.getY(), oldWay, 1);
            assertNotNull(leg);
            assertNotEquals(oldWay, leg.heading());
            assertSame(leg, search.next(sight, at, at.getY(), oldWay, 1200),
                "crafting a replacement doesn't erase the approach");
            var plan = paths.search(sight, null, at, leg, options);
            assertTrue(plan.complete());
            assertTrue(plan.steps().stream().filter(step -> !step.toBreak().isEmpty()).count() >= 8);
        }
    }

    @Test void aWalledOrFloodedApproachGetsAnotherFaceNotATunnelBackAndForth() {
        gallery(END, 60);
        var at = END.west(20);
        sight.recordObserved(at.north(), Blocks.WATER.getDefaultState(), false);
        var search = new BranchMine();
        var leg = search.next(sight, at, 24, Direction.NORTH, 10);
        assertEquals(Direction.SOUTH, leg.heading());
        search.failed(20);
        assertNull(search.next(sight, at, 24, Direction.SOUTH, 21));
        assertNull(search.next(sight, at, 24, Direction.EAST, 120));
        var another = search.next(sight, at.west(7), 24, Direction.SOUTH, 200);
        assertNotNull(another);
        assertEquals(Direction.SOUTH, another.heading());
    }

    @Test void theReturnColumnIsNotAnAlternateHeadingAndARepeatedOrderDoesNotRenewTheBudget() {
        gallery(END, 1);
        var search = new BranchMine();
        var tried = new java.util.HashSet<Direction>();
        for (int tick = 1; tick <= 4; ++tick) {
            var leg = search.next(sight, END, 24, Direction.SOUTH, tick);
            assertNotNull(leg);
            assertTrue(tried.add(leg.heading()));
            search.failed(tick);
        }
        assertNull(search.next(sight, END, 24, Direction.SOUTH, 101));
        assertNotNull(search.next(sight, END, 24, Direction.SOUTH, 620));
    }

    @Test void furnaceOrRepairCutsDoNotPayForAPassageWalk() {
        gallery(END, 1);
        var search = new BranchMine();
        var leg = search.next(sight, END, 24, Direction.NORTH, 1);
        var original = paths.search(sight, null, END, leg, options);
        var other = paths.search(sight, null, END, leg, options);
        assertNotSame(original, other);
        search.following(original);
        search.cut(other, other.steps().getFirst().toBreak().getFirst());
        search.cut(original, END.east());
        search.next(sight, leg.end(), 24, Direction.NORTH, 60);
        assertEquals(1, search.emptyLegs());
    }

    @Test void aLongContinuousSearchDoesNotReenterAnyFinishedLeg() {
        var search = new BranchMine();
        var from = END;
        var used = new java.util.HashSet<BlockPos>();
        for (int i = 1; i <= 16; ++i) {
            var leg = search.next(sight, from, 24, Direction.SOUTH, i * 400);
            assertEquals(0, search.emptyLegs());
            assertNotNull(leg);
            var plan = paths.search(sight, null, from, leg, options);
            assertTrue(plan.complete());
            search.following(plan);
            for (var step : plan.steps()) {
                assertTrue(used.add(step.to()), () -> "retraced " + step.to().toShortString());
                gallery(step.to(), 1);
                for (var block : step.toBreak()) search.cut(plan, block);
            }
            from = leg.end();
        }
    }
}
