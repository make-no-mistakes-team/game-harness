package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class LavaListeningTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos feet = new BlockPos(-17, -48, 23);
    private final Perception sight = new Perception(null, false);
    private final LavaSearch search = new CaveExplorer().lava;

    private void tread(BlockPos pos) {
        sight.recordObserved(pos.down(), Blocks.DEEPSLATE.getDefaultState(), false);
        for (int h = 0; h <= 2; h++) sight.recordObserved(pos.up(h), Blocks.AIR.getDefaultState(), false);
    }

    private void hear(BlockPos listener, double bearing, int tick) {
        var direction = Perception.quantizeCompass8(Math.cos(bearing), Math.sin(bearing));
        sight.hear(new Perception.AudioCue("lava", direction, bearing, "close", tick), listener);
    }

    private LavaSearch.Lead next(BlockPos at, int tick) {
        search.recordTread(sight, at);
        return search.next(sight, at, sight.recentLavaSound(at, tick), tick, true);
    }

    @Test void arrivingAtDepthDoesNotSpendTheFirstThreeChecksClimbingTheSameStair() {
        var descent = new ArrayList<BlockPos>();
        for (int i = 9; i >= 0; i--) {
            var step = feet.north(i).up(i);
            tread(step);
            descent.add(step);
            search.recordTread(sight, step);
            if (i <= 5) hear(step, -Math.PI / 2, 100 - i * 10);
        }
        var offer = search.opportunity(sight, feet, 100, true);
        assertTrue(offer.available());
        var lead = next(feet, 100);
        assertEquals(offer.stand(), lead.stand());
        assertFalse(descent.contains(lead.stand()));
        assertTrue(Math.abs(lead.stand().getY() - feet.getY()) <= 2);
        assertTrue(sight.observedLava().isEmpty());
        assertSame(lead, next(feet, 120), "a new sound isn't a reason to interrupt an admitted probe");
    }

    @Test void separatedListenersFavorAnOverlappingSectorWithoutDiscardingTheOtherFork() {
        for (int i = -6; i <= 6; i++) tread(feet.east(i));
        hear(feet.south(4), -Math.PI / 4, 90);
        hear(feet.north(4), Math.PI / 4, 94);
        hear(feet, 0, 98);
        for (int tick = 99; tick <= 119; tick++) hear(feet, Math.PI, tick);
        assertTrue(Math.cos(search.bearing(sight, feet, 120)) > 0);
        var offer = search.opportunity(sight, feet, 120, true);
        assertTrue(offer.alternatives() > 0);
        assertEquals(0, offer.sources());
        var lead = next(feet, 120);
        assertTrue(lead.stand().getX() > feet.getX(), "the latest west pop cannot drown out the other listeners");
        var plan = search.takeWalk(feet);
        assertNotNull(plan);
        assertTrue(search.admit(sight, plan, 120, 0));
        assertNull(sight.getObserved(feet.east(8)));
        hear(feet.east(2), Math.PI, 125);
        assertSame(lead, next(feet.east(2), 126));
        // Only a new observation, not the sound, puts a real supply on the map.
        for (int i = 8; i < 16; i++) sight.recordObserved(feet.east(i).down(), Blocks.LAVA.getDefaultState(), false);
        var bank = next(feet.east(2), 130);
        assertFalse(bank.audio());
        assertTrue(sight.observedLava().contains(bank.focus()));
        assertEquals(8, search.opportunity(sight, feet.east(2), 130, true).sources());
    }

    @Test void disagreeingPopsAtTheSameListenerDoNotBuyMoreVotesOrInventElevation() {
        for (int i = 0; i < 16; i++) hear(feet, i * Math.PI / 8, 100 + i);
        var samples = LavaListening.samples(sight, feet, 125, null);
        assertTrue(samples.size() > 1);
        for (var sample : samples)
            assertEquals(0, LavaListening.overlap(sample, feet.south(5), samples));
        assertEquals(0, search.opportunity(sight, feet, 125, true).sources());
        assertTrue(sight.observedLava().isEmpty());
        assertNull(search.opportunity(sight, feet, 520, true));
    }

    @Test void aDrySquareAcrossAnUnknownWallIsNotPricedLikeAWalk() {
        for (int i = 0; i < 5; i++) tread(feet.west(i));
        tread(feet.east(6));
        hear(feet, Math.PI, 99);
        hear(feet, 0, 100);
        var lead = next(feet, 100);
        assertTrue(lead.stand().getX() < feet.getX());
        var walk = search.takeWalk(feet);
        assertNotNull(walk);
        assertEquals(lead.stand(), walk.bestNode());
        assertTrue(search.admit(sight, walk, 100, 0));
    }

    @Test void changingBearingsAndHeightsCannotRefreshAPocketForeverButNewGroundCan() {
        var at = feet;
        for (int attempt = 0; attempt < 4; attempt++) {
            var angle = attempt * Math.PI / 2;
            var listener = feet.up(attempt * 2);
            int tick = 120 + 400 * attempt;
            hear(listener, angle, tick);
            var view = next(listener, tick);
            assertNotNull(view);
            assertTrue(view.audio());
            for (int i = 0; i < 14; i++) assertTrue(search.arrived(view.stand()));
            at = view.stand();
        }
        hear(at, 0, 1740);
        assertNull(next(at, 1740));
        assertNull(search.bearing(sight, at, 1740));
        var newArea = feet.east(24);
        hear(newArea, 0, 1790);
        assertNotNull(next(newArea, 1790));
    }

    @Test void anActiveProbeStopsBeforeCuttingAWalkedSupportOrARevealedOre() {
        tread(feet);
        hear(feet, 0, 100);
        var lead = next(feet, 100);
        var steps = new ArrayList<Pathfinder.Step>();
        for (int i = 1; i <= 6; i++) {
            var to = feet.east(i);
            steps.add(new Pathfinder.Step(to.west(), to, Pathfinder.MoveKind.DIG_WALK,
                List.of(to.up(), to), List.of(), 44));
        }
        var plan = new Pathfinder.Plan(steps, true, lead.stand(), false);
        assertTrue(search.admit(sight, plan, 100, 24));
        var face = feet.east(3);
        sight.recordObserved(face, Blocks.DEEPSLATE_DIAMOND_ORE.getDefaultState(), false);
        assertFalse(search.admit(sight, plan, 105, 24));
        sight.recordObserved(face, Blocks.STONE.getDefaultState(), false);
        assertTrue(search.admit(sight, plan, 106, 24));
        search.recordTread(sight, face.up());
        assertFalse(search.admit(sight, plan, 107, 24));
    }

    @Test void pricingCountsTheWalkedPrefixAndTheNewWorkAheadSeparately() {
        for (int i = 0; i <= 3; i++) {
            tread(feet.east(i));
            search.recordTread(sight, feet.east(i));
        }
        hear(feet, 0, 100);
        var offer = search.opportunity(sight, feet, 100, true);
        assertEquals(feet.east(6), offer.stand());
        assertTrue(offer.estimatedTicks() > 3 * 60);
        assertTrue(offer.estimatedTicks() < 6 * 60);
        assertNull(sight.getObserved(feet.east(5)));
    }

    @Test void partialCutsAreNotChargedTwiceButTheReturnStillHasToFit() {
        tread(feet);
        hear(feet, 0, 100);
        var lead = next(feet, 100);
        var steps = new ArrayList<Pathfinder.Step>();
        for (int i = 1; i <= 6; i++) {
            var to = feet.east(i);
            steps.add(new Pathfinder.Step(to.west(), to, Pathfinder.MoveKind.DIG_WALK,
                List.of(to.up(), to), List.of(), 78));
        }
        var plan = new Pathfinder.Plan(steps, true, lead.stand(), false);
        assertTrue(search.admit(sight, plan, 100, 24));
        tread(feet.east());
        assertTrue(search.admit(sight, plan, 170, 22));
        assertFalse(search.admit(sight, plan, 230, 22));
    }

    @Test void slowFalseLeadsHaveAnAggregateLimitEvenWithDistinctListenerPositions() {
        for (int i = 0; i < 3; i++) {
            var listener = feet.up(i * 3);
            int tick = 100 + i * 500;
            hear(listener, i * Math.PI / 2, tick);
            var view = next(listener, tick);
            assertNotNull(view);
            assertSame(view, next(view.stand(), tick + 410));
            for (int look = 0; look < 14; look++) assertTrue(search.arrived(view.stand()));
        }
        hear(feet.west(4), Math.PI, 1700);
        assertNull(next(feet.west(4), 1700));
        var exhausted = search.opportunity(sight, feet.west(4), 1701, true);
        assertFalse(exhausted.available());
        assertEquals(3, exhausted.tried());
        // A subsequently witnessed source remains eligible even here.
        sight.recordObserved(feet.west(8).down(), Blocks.LAVA.getDefaultState(), false);
        tread(feet.west(5));
        assertFalse(next(feet.west(4), 1702).audio());
    }
}
