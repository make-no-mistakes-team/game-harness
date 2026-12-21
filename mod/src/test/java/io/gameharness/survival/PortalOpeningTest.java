package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import java.util.Set;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class PortalOpeningTest {
    @org.junit.jupiter.api.BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static final BlockPos FEET = new BlockPos(0, -53, 0);
    private static final PortalSurvey.Stock STOCK = new PortalSurvey.Stock(24, 0, 0, 1, 0, true, 80);

    private static final class Tunnel implements PortalCaster.CellProbe {
        final Set<BlockPos> lava = new HashSet<>(), known = new HashSet<>(), air = new HashSet<>(), unsafe = new HashSet<>();
        final PortalOpening search = new PortalOpening();

        Tunnel() { this(true); }

        Tunnel(boolean split) {
            if (split) for (int x : new int[]{-5,-4,3,4}) for (int z = 1; z <= 3; z++) {
                BlockPos p = FEET.add(x,-1,z);
                lava.add(p);
                air.add(p.up());
                air.add(p.up(2));
            }
            for (int x = -6; x <= 6; x++) open(FEET.east(x));
            for (int z = 1; z <= 5; z++) open(FEET.north(z));
            known.addAll(air);
            known.addAll(lava);
        }

        void open(BlockPos p) {
            air.add(p);
            air.add(p.up());
            known.add(p.down());
            for (Direction side : Direction.values()) {
                known.add(p.offset(side));
                known.add(p.up().offset(side));
            }
        }

        // The new lip is a one-wide descent beside a lava drop. Connect it
        // to the gallery by a lower passage with a step away from the pool.
        void lowerAccess(BlockPos lip) {
            open(lip.north());
            open(lip.north(2).up());
            open(lip.north(2).up().west());
            open(lip.north(2).up().east());
            open(lip.north().up().west());
            open(lip.north().up().east());
            air.add(lip.north().up(2));
        }

        Perception terrain(Set<BlockPos> reserved) {
            VanillaTags.load();
            var sight = new Perception(null, false);
            for (var p : known) {
                if (reserved.contains(p) || unsafe.contains(p)) continue;
                var block = lava.contains(p) ? Blocks.LAVA : air.contains(p) ? Blocks.AIR : Blocks.STONE;
                sight.recordObserved(p, block.getDefaultState(), false);
            }
            return sight;
        }

        boolean reaches(Perception sight, BlockPos from, BlockPos to) {
            return new Pathfinder().search(sight, null, from, PortalWorksite.dryApproach(sight, to),
                new Pathfinder.Options(false, false, false, false, false, true, 1, 0)).complete();
        }

        void verifyTrips(PortalWorksite work) {
            var sight = terrain(PortalSupply.reserved(work));
            var probe = PortalCaster.observedProbe(sight);
            var supply = PortalSupply.from(work, probe, lava, Set.of(), Set.of());
            assertTrue(supply.sources().size() >= 10);
            for (var rim : supply.sources().values()) {
                assertTrue(reaches(sight, work.dock(), rim.stand()));
                assertTrue(reaches(sight, rim.stand(), work.dock()));
                assertTrue(supply.canReturn(work, rim.stand(), probe, sight::getObserved));
            }
        }

        @Override public boolean isStillLava(BlockPos p) { return lava.contains(p); }
        @Override public boolean unknown(BlockPos p) { return !known.contains(p); }
        @Override public boolean isSolid(BlockPos p) {
            return !unknown(p) && !lava.contains(p) && !air.contains(p) && !unsafe.contains(p);
        }
        @Override public boolean isPassableAir(BlockPos p) { return air.contains(p); }
        @Override public boolean isClearableDryBlock(BlockPos p) {
            if (!isSolid(p) || lava.contains(p.up())) return false;
            for (Direction side : Direction.Type.HORIZONTAL) if (lava.contains(p.offset(side))) return false;
            return true;
        }
        @Override public boolean isSubsurfaceFloorOrLava(BlockPos p) { return unknown(p) || isSolid(p); }

        PortalSurvey offer(BlockPos feet) {
            return PortalSurvey.find(this, lava, feet, STOCK, false, Set.of(), Set.of(), Set.of(),
                Set.of(), work -> true, search);
        }

        BlockPos perform(BlockPos from, PortalSurvey offer) {
            assertFalse(offer.quote().ready());
            assertFalse(offer.quote().validSite());
            assertTrue(offer.quote().canPrepare(), offer.quote().reason());
            assertTrue(PortalOptions.price(offer.quote()).get("canPrepare").getAsBoolean());
            var step = offer.opening();
            assertTrue(PortalWorksite.walks(this, from, 12).containsKey(step.stand()));
            assertFalse(step.target().equals(step.stand().down()));
            search.begin(offer, 10);
            if (step.cut()) {
                assertTrue(isClearableDryBlock(step.target()));
                air.add(step.target());
                for (Direction side : Direction.values()) known.add(step.target().offset(side));
            } else {
                assertTrue(unknown(step.target()));
                known.add(step.target());
            }
            search.finish(true);
            return step.stand();
        }
    }

    @Test void inspectingTwoPoolsNeedsEnoughDistinctLocalSourcesButNoSingleLargeCluster() {
        var tunnel = new Tunnel();
        assertTrue(PortalSurvey.worthInspecting(tunnel, tunnel.lava, FEET, 0));
        var fewer = new HashSet<>(tunnel.lava.stream().limit(9).toList());
        var distant = FEET.east(31);
        tunnel.lava.add(distant);
        fewer.add(distant);
        fewer.add(FEET.up()); // an index entry that isn't a still source
        assertFalse(PortalSurvey.worthInspecting(tunnel, fewer, FEET, 0));
        assertTrue(PortalSurvey.worthInspecting(tunnel, fewer, FEET, 1));
    }

    @Test void aCastingGrantPermitsInspectingAnOpeningButAPaidReadyFrameWins() {
        var offer = new Tunnel().offer(FEET);
        var q = offer.quote();
        var local = PortalKit.next(offer, new net.minecraft.entity.player.PlayerInventory(null),
            () -> fail("opening already funded"), () -> fail("opening already funded"));
        assertEquals(PortalKit.CAST, local);
        var options = new PortalOptions(80, q, null, null, STOCK.supports());
        assertTrue(q.canPrepare());
        assertTrue(PortalOptions.startable(q), "the dispatch gate must accept the same opening as the field permission");
        assertFalse(q.ready());
        assertEquals("shore", options.choose("shore"));
        assertEquals("shore", options.choose("either"));
        assertNull(options.choose("frame"));
        var frame = new PortalCaster.Quote(true, true, true, "frame", "resume", 0, 0, 0, 0, 0,
            false, false, false, FEET, false);
        assertEquals("frame", new PortalOptions(80, q, frame, null, 0).choose("either"));
    }

    @Test void openingBothSidesOfAGalleryDoesNotDemandAHalfTurnForEachBlock() {
        for (var side : new Direction[]{Direction.EAST, Direction.WEST}) {
            var tunnel = new Tunnel(false);
            var feet = FEET.offset(side, 3);
            var first = feet.north();
            var second = feet.south();
            var targets = new java.util.ArrayList<>(java.util.List.of(first.up(), second.up(), first, second));
            int switches = 0;
            BlockPos previous = null;
            while (!targets.isEmpty()) {
                var walks = PortalWorksite.walks(tunnel, feet, 4);
                var next = tunnel.search.next(tunnel, walks, targets, true);
                assertNotNull(next);
                assertEquals(feet, next.stand(), "all four cuts are in reach");
                if (previous != null && previous.getZ() != next.target().getZ()) switches++;
                tunnel.search.begin(next, 10);
                previous = next.target();
                targets.remove(previous);
                tunnel.air.add(previous);
                tunnel.search.finish(true);
            }
            assertEquals(1, switches);
        }
    }

    @Test void lowNarrowGalleryOpensAnObservedPadAndPreservesTheLoadedReturn() {
        var tunnel = new Tunnel();
        var feet = FEET;
        var offer = tunnel.offer(feet);
        assertTrue(offer.quote().canPrepare(), offer.quote().reason());
        for (int edits = 0; edits < 40 && !offer.quote().ready(); edits++) {
            feet = tunnel.perform(feet, offer);
            offer = tunnel.offer(feet);
        }
        assertTrue(offer.quote().ready(), offer.quote().reason());
        assertFalse(offer.quote().canPrepare());
        assertEquals("mold", offer.quote().method());
        var supply = PortalSupply.from(offer.work(), tunnel, tunnel.lava, Set.of(), Set.of());
        assertTrue(supply.total() >= 10);
        for (var angle : supply.sources().values()) assertTrue(supply.returnPaths().containsKey(angle.stand()));
    }

    @Test void aLostContactDoesNotWinEvenIfItRequiresNoTurn() {
        var tunnel = new Tunnel(false);
        var here = FEET.east(3);
        var same = here.north();
        var opposite = here.south();
        var last = new PortalOpening.Step(here, same.up(), true);
        tunnel.search.begin(last, 5);
        tunnel.air.add(last.target());
        tunnel.search.finish(true);
        var walks = PortalWorksite.walks(tunnel, here, 0);
        var pair = java.util.List.of(opposite.up(), same);
        assertEquals(same, tunnel.search.next(tunnel, walks, pair, true).target());
        tunnel.search.begin(new PortalOpening.Step(here, same, true), 50);
        tunnel.search.finish(false);
        assertEquals(opposite.up(), tunnel.search.next(tunnel, walks, pair, true).target());
        tunnel.unsafe.add(opposite.up());
        assertNull(tunnel.search.next(tunnel, walks, pair, true));
    }

    @Test void afterSelectingThePadTheNextContactUsesTheCurrentView() {
        var left = FEET.west();
        var right = FEET.east();
        var eye = Vec3d.ofBottomCenter(FEET).add(0, 1.27, 0);
        var targets = java.util.List.of(left.up(), right, left, right.up());
        var east = PortalOpening.nearGaze(targets, eye, new Vec3d(1, 0, 0));
        assertEquals(Set.of(right.up(), right), Set.copyOf(east.subList(0, 2)));
        var west = PortalOpening.nearGaze(targets, eye, new Vec3d(-1, 0, 0));
        assertEquals(Set.of(left.up(), left), Set.copyOf(west.subList(0, 2)));
        assertEquals(Set.copyOf(targets), Set.copyOf(west));
    }

    @Test void aLostReturnDoesNotTurnTwoDisconnectedSmallPatchesIntoAReadyMold() {
        var tunnel = new Tunnel();
        for (int z = -10; z < 5; z++) {
            var gap = FEET.add(-2,-1,z);
            tunnel.known.add(gap);
            tunnel.unsafe.add(gap);
        }
        assertFalse(tunnel.offer(FEET).quote().ready());
        tunnel.lava.removeIf(p -> p.getX() < 0);
        var few = tunnel.offer(FEET);
        assertFalse(few.quote().canPrepare());
        assertFalse(few.quote().ready());
    }

    @Test void unsafeWallOrMissingToolNeverAuthorizesAPreparationCut() {
        var tunnel = new Tunnel();
        var noPick = new PortalSurvey.Stock(100, 0, 0, 1, 0, true, 0);
        var result = PortalSurvey.find(tunnel, tunnel.lava, FEET, noPick, false,
            Set.of(), Set.of(), Set.of(), Set.of());
        assertFalse(result.quote().canPrepare());
        var wall = FEET.north(2).east();
        tunnel.unsafe.add(wall);
        assertNull(tunnel.search.next(tunnel, PortalWorksite.walks(tunnel, FEET, 6), java.util.List.of(wall), true));
    }

    @Test void highRimNeedsAnExposedLowerTreadBeforeItCanServiceTheBackRow() {
        var tunnel = new Tunnel();
        var upper = Set.copyOf(tunnel.lava);
        tunnel.lava.clear();
        for (var p : upper) {
            tunnel.lava.add(p.down());
            tunnel.known.add(p.down());
            tunnel.air.add(p);
        }
        // The narrow bank is one full block above the normal pool lip. The
        // bottom of the proposed lower tread has not been witnessed yet.
        var offer = tunnel.offer(FEET);
        assertFalse(offer.quote().ready());
        assertTrue(offer.quote().canPrepare(), offer.quote().reason());
        assertTrue(LocalObservation.keepBank(offer.quote()), "don't scout away from a newly usable angle");
        assertFalse(LocalObservation.keepBank(PortalOptions.EMPTY.casting()));
        assertTrue(offer.quote().sources() < 10);
        assertEquals(10 - offer.quote().sources(), offer.quote().missingSources());
        assertTrue(offer.opening().cut());
        assertEquals(FEET.getY() - 1, offer.opening().target().getY());
        var lip = offer.opening().target();
        assertTrue(tunnel.unknown(lip.down()));
        var stand = tunnel.perform(FEET, offer);
        assertTrue(PortalWorksite.walks(tunnel, stand, 10).containsKey(lip));
        tunnel.unsafe.add(lip.down());
        assertFalse(PortalWorksite.walks(tunnel, stand, 10).containsKey(lip));
        assertFalse(tunnel.offer(stand).quote().ready());
        tunnel.unsafe.clear();
        assertFalse(tunnel.offer(stand).quote().ready());
        assertFalse(tunnel.reaches(tunnel.terrain(Set.of()), stand, lip));
        tunnel.lowerAccess(lip);
        tunnel.lowerAccess(FEET.west(4).down());
        assertTrue(tunnel.reaches(tunnel.terrain(Set.of()), stand, lip));
        var next = tunnel.offer(stand);
        for (int edits = 0; edits < 40 && !next.quote().ready(); edits++) {
            stand = tunnel.perform(stand, next);
            next = tunnel.offer(stand);
        }
        assertTrue(next.quote().ready(), next.quote().reason());
        assertTrue(next.quote().sources() >= 10);
        tunnel.verifyTrips(next.work());
    }

    @Test void highFourByFourPoolNeedsMoreThanOneNewBucketAngle() {
        var tunnel = new Tunnel(false);
        for (int x = -2; x <= 1; x++) for (int z = 1; z <= 4; z++) {
            var source = FEET.add(x,-2,z);
            tunnel.lava.add(source);
            tunnel.known.add(source);
            for (int height = 1; height <= 3; height++) {
                tunnel.air.add(source.up(height));
                tunnel.known.add(source.up(height));
            }
        }
        tunnel.lowerAccess(FEET.down());
        tunnel.lowerAccess(FEET.west().down());
        var feet = FEET;
        var offer = tunnel.offer(feet);
        assertFalse(offer.quote().ready());
        assertTrue(offer.quote().sources() < 10);
        int initial = offer.quote().sources();
        int ledges = 0;
        for (int edits = 0; edits < 40 && !offer.quote().ready(); edits++) {
            if (offer.opening() != null && offer.opening().cut()
                    && offer.opening().target().getY() < offer.opening().stand().getY()) ledges++;
            feet = tunnel.perform(feet, offer);
            offer = tunnel.offer(feet);
        }
        assertTrue(ledges > 0);
        assertTrue(offer.quote().sources() >= initial + 2);
        assertTrue(offer.quote().ready(), offer.quote().reason());
        assertEquals(16, tunnel.lava.size());
        assertTrue(offer.quote().sources() >= 10);
        tunnel.verifyTrips(offer.work());
    }

    @Test void inspectionTargetsTheExposedFloorAndRetiresOnlyTheFailedAngle() {
        var tunnel = new Tunnel();
        var offer = tunnel.offer(FEET);
        tunnel.search.begin(offer, 10);
        tunnel.search.finish(false);
        var retry = tunnel.offer(FEET);
        assertNotEquals(offer.opening(), retry.opening());
        assertSame(tunnel.search, tunnel.search.near(FEET));
        assertNotSame(tunnel.search, tunnel.search.near(FEET.east(60)));
        for (Direction side : Direction.Type.HORIZONTAL) {
            var floor = FEET.offset(side).down(2);
            var view = PortalOpening.floorView(FEET, floor);
            var eye = Vec3d.ofBottomCenter(FEET).add(0, 1.27, 0);
            double distance = new Vec3d(view.x - eye.x, 0, view.z - eye.z).length();
            assertTrue(eye.lerp(view, .5 / distance).y > FEET.getY());
            assertEquals(floor, BlockPos.ofFloored(view));
        }
    }
}
