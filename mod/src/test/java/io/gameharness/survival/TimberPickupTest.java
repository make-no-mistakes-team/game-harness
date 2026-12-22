package io.gameharness.survival;

import static io.gameharness.survival.HarvestPickup.Result.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class TimberPickupTest {
    private static final TaskRunner.Task WOOD = new TaskRunner.Task("timber", TaskRunner.TaskKind.GATHER_WOOD,
        "logs", 8, null, true, "model");
    private static final BlockPos BASE = BlockPos.ORIGIN;
    private final Perception sight = new Perception(null, false);

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static Box body(Vec3d at) { return Box.of(at.add(0, .9, 0), .6, 1.8, .6); }
    private static Box stack(Vec3d at) { return Box.of(at.add(0, .125, 0), .25, .25, .25); }

    private void tread(BlockPos p) {
        sight.recordObserved(p.down(), Blocks.GRASS_BLOCK.getDefaultState(), false);
        for (int i = 0; i <= 2; i++) sight.recordObserved(p.up(i), Blocks.AIR.getDefaultState(), false);
    }

    private boolean safe(BlockPos p) {
        return Perception.isSolidSupport(sight.getObserved(p.down())) && Pathfinder.dry(sight.getObserved(p))
            && Pathfinder.dry(sight.getObserved(p.up()));
    }

    private Pathfinder.Plan close(BlockPos feet) {
        var goal = TrunkAccess.besideTrunk(feet, BASE, this::safe);
        return new Pathfinder().search(sight, null, feet, goal, HarvestPickup.WALK);
    }

    @Test void approachTheSideBeforeCommittingToAReachableDistantCut() {
        var from = BASE.east(4);
        for (int i = 1; i <= 4; i++) tread(BASE.east(i));
        sight.recordObserved(BASE, Blocks.BIRCH_LOG.getDefaultState(), false);
        var walk = close(from);
        assertTrue(walk.complete());
        assertEquals(BASE.east(), walk.bestNode());
        assertTrue(walk.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        assertTrue(TrunkAccess.beside(BASE.east(), BASE));
        assertFalse(TrunkAccess.beside(BASE.up(), BASE));
        assertFalse(TrunkAccess.beside(BASE.east().up(2), BASE));
        assertTrue(TrunkAccess.beside(BASE.east(), BASE.up(4)));
    }

    @Test void aReachableUpperFaceDoesNotRequireJumpingUpOrLeavingTheBase() {
        var feet = BASE.east().north();
        assertTrue(TrunkAccess.beside(feet, BASE.up(5)));
        assertTrue(TaskRunner.isSelectableTreeLog(Math.sqrt(2), 5, false, 0));
        assertFalse(TaskRunner.isSelectableTreeLog(Math.sqrt(2), 5, true, 0));
        assertFalse(TrunkAccess.beside(feet, BASE.up(6)));
        var high = BASE.up(5);
        var access = new TrunkAccess();
        assertEquals(high, access.nearby(List.of(high, feet.west(4)), feet, null, high.down(), 5, false,
            p -> true, p -> true, p -> true));
    }

    @Test void aLowerCutOnACanopyFirstNeedsASideTreadWithinPickupHeight() {
        var high = BASE.east().up();
        tread(high);
        sight.recordObserved(BASE, Blocks.BIRCH_LOG.getDefaultState(), false);
        for (int i = 1; i < 4; i++) sight.recordObserved(BASE.up(i), Blocks.AIR.getDefaultState(), false);
        assertFalse(TrunkAccess.beside(high, BASE));
        assertFalse(close(high).complete(), "a downward swing could lose this log in an unseen shaft");
        tread(BASE.east().south());
        var walk = close(high);
        assertTrue(walk.complete());
        assertEquals(BASE.east().south(), walk.bestNode());
        assertEquals(Pathfinder.MoveKind.DROP, walk.steps().getFirst().kind());
        assertTrue(walk.steps().getFirst().toBreak().isEmpty());
    }

    @Test void aCliffOrWaterGapIsNotACollectionRoute() {
        var feet = BASE.east(2).up(2);
        tread(feet);
        tread(BASE.east());
        assertFalse(close(feet).complete());
        var stair = BASE.east(2).south().up();
        tread(stair);
        tread(BASE.east().south());
        assertTrue(close(feet).complete());
        sight.recordObserved(stair, Blocks.WATER.getDefaultState(), false);
        assertFalse(close(feet).complete());
    }

    @Test void aShortLevelSwingAcrossWaterStillNeedsAnApproach() {
        var feet = BASE.east(2);
        tread(feet);
        sight.recordObserved(BASE, Blocks.OAK_LOG.getDefaultState(), false);
        sight.recordObserved(BASE.east().down(), Blocks.WATER.getDefaultState(), false);
        assertFalse(TrunkAccess.beside(feet, BASE));
        assertFalse(close(feet).complete());
        tread(BASE.east());
        assertTrue(close(feet).complete());
    }

    @Test void finishTheAdjacentTrunkEvenWhenOnlyADistantRayIsClear() {
        var access = new TrunkAccess();
        var next = BASE.up(2);
        var feet = BASE.east();
        var far = feet.east(4);
        var logs = List.of(far, next);
        assertEquals(next, access.nearby(logs, feet, null, BASE.up(), 1, false,
            p -> true, far::equals, p -> true));
        assertEquals(far, access.nearby(logs, feet, null, BASE.up(), 1, true,
            p -> true, far::equals, p -> true));
        access.failed(next, feet, false, 2);
        assertEquals(far, access.nearby(logs, feet, null, BASE.up(), 3, false,
            p -> true, far::equals, p -> true));
    }

    @Test void keepTheUpperCutInViewThroughThePickupDelayWithoutCreditingAProjectedLanding() {
        var feet = Vec3d.ofBottomCenter(BASE).add(.35, 0, -.2);
        var cut = BASE.up(4);
        var pickup = new HarvestPickup(WOOD, cut, Items.OAK_LOG, 3, 100, true);
        assertTrue(pickup.confirmed(cut, 101, Blocks.OAK_LOG.getDefaultState()));
        var looks = new ArrayList<Vec3d>();
        for (int age = 1; age <= 16; age++) {
            // The first drop packet is late. The stack then passes below the
            // upward sight line before the inventory packet arrives.
            if (age >= 3 && age <= 13) {
                double y = 4.25 - .022 * (age - 3) * (age - 3);
                var at = Vec3d.ofBottomCenter(BASE).add(.025 * age, y, .08);
                assertTrue(pickup.observe(Items.OAK_LOG, 8, at, stack(at), 100 + age, false));
            }
            var result = pickup.update(WOOD, 3, feet, body(feet), 100 + age, true);
            assertTrue(result == WAIT || result == APPROACH);
            assertTrue(pickup.waitForTimber(100 + age, body(feet), true, false, looks::add));
            assertTrue(looks.isEmpty(), "unneeded camera target at tick " + (100 + age));
            assertEquals(0, pickup.gained());
        }
        assertEquals(GAINED, pickup.update(WOOD, 4, feet, body(feet), 117, true));
        assertEquals(1, pickup.gained());
    }

    @Test void aDriftingDropOrAChangedStanceNeedsARealViewAndLanding() {
        var feet = Vec3d.ofBottomCenter(BASE.east());
        var cut = BASE.up(5);
        var pickup = new HarvestPickup(WOOD, cut, Items.BIRCH_LOG, 0, 100, true);
        assertTrue(pickup.confirmed(cut, 101, Blocks.BIRCH_LOG.getDefaultState()));
        var high = Vec3d.ofBottomCenter(cut).add(.1, -.4, 0);
        assertTrue(pickup.observe(Items.BIRCH_LOG, 7, high, stack(high), 104, false));
        var looks = new ArrayList<Vec3d>();
        assertTrue(pickup.waitForTimber(104, body(feet), true, false, looks::add));
        assertTrue(looks.isEmpty());
        assertTrue(pickup.waitForTimber(104, body(feet.add(1, 0, 0)), true, false, looks::add));
        assertTrue(pickup.waitForTimber(104, body(feet), false, false, looks::add));
        assertTrue(pickup.waitForTimber(104, body(feet), true, true, looks::add));
        assertEquals(List.of(high, high, high), looks);
        var offset = high.add(-.7, -2, 0);
        assertTrue(pickup.observe(Items.BIRCH_LOG, 7, offset, stack(offset), 110, false));
        assertTrue(pickup.waitForTimber(110, body(feet), true, false, looks::add));
        assertEquals(offset, looks.getLast());
        var landed = Vec3d.ofBottomCenter(BASE.west());
        assertTrue(pickup.observe(Items.BIRCH_LOG, 7, landed, stack(landed), 118, true));
        assertFalse(pickup.waitForTimber(118, body(feet), true, false, looks::add));
        assertEquals(APPROACH, pickup.update(WOOD, 0, feet, body(feet), 118, true));
    }

    @Test void anUnsettledFallGetsASecondLookAndCannotTurnIntoAPermanentWait() {
        var feet = Vec3d.ofBottomCenter(BASE);
        var cut = BASE.up(4);
        var pickup = new HarvestPickup(WOOD, cut, Items.OAK_LOG, 0, 10, true);
        assertTrue(pickup.confirmed(cut, 11, Blocks.OAK_LOG.getDefaultState()));
        var high = Vec3d.ofBottomCenter(cut);
        assertTrue(pickup.observe(Items.OAK_LOG, 5, high, stack(high), 14, false));
        var looks = new ArrayList<Vec3d>();
        assertTrue(pickup.waitForTimber(17, body(feet), true, false, looks::add));
        assertTrue(looks.isEmpty());
        assertTrue(pickup.waitForTimber(33, body(feet), true, false, looks::add));
        assertEquals(1, looks.size());
        assertTrue(looks.getFirst().y < high.y);
        assertEquals(EXPIRED, pickup.update(WOOD, 0, feet, body(feet), 47, true));
        assertEquals(0, pickup.gained());
    }

    @Test void aMissingStackGetsRecheckedAndFloatingTimberStillNeedsCurrentWaterContact() {
        var feet = Vec3d.ofBottomCenter(BASE);
        var cut = BASE.up(4);
        var looks = new ArrayList<Vec3d>();
        var missing = new HarvestPickup(WOOD, cut, Items.OAK_LOG, 0, 100, true);
        assertTrue(missing.confirmed(cut, 101, Blocks.OAK_LOG.getDefaultState()));
        assertTrue(missing.waitForTimber(108, body(feet), true, false, looks::add));
        assertTrue(looks.isEmpty());
        assertTrue(missing.waitForTimber(114, body(feet), true, false, looks::add));
        assertEquals(1, looks.size());
        assertEquals(EXPIRED, missing.update(WOOD, 0, feet, body(feet), 123, true));

        var floating = new HarvestPickup(WOOD, cut, Items.OAK_LOG, 0, 150, true);
        assertTrue(floating.confirmed(cut, 151, Blocks.OAK_LOG.getDefaultState()));
        var surface = feet.add(.75, -.15, 0);
        assertTrue(floating.observe(Items.OAK_LOG, 6, surface, stack(surface), 165, false, true));
        assertFalse(floating.waitForTimber(165, body(feet), true, false, looks::add));
        assertTrue(floating.waitForTimber(166, body(feet), true, false, looks::add));
        assertEquals(surface, looks.getLast());
    }

    @Test void aFallingUpperLogMayVanishBrieflyButOnlyNearbyInventoryGainSettlesIt() {
        var cut = BASE.up(4);
        var birch = Blocks.BIRCH_LOG.getDefaultState();
        var pickup = new HarvestPickup(WOOD, cut, HarvestPickup.produce(birch), 1, 100, true);
        assertTrue(pickup.timber);
        assertTrue(pickup.waitingForBreak());
        assertFalse(pickup.confirmed(cut, 101, Blocks.OAK_LOG.getDefaultState()));
        assertFalse(pickup.confirmed(cut.down(), 101, birch));
        assertTrue(pickup.confirmed(cut, 101, birch));
        assertFalse(pickup.waitingForBreak());
        var landing = Vec3d.ofBottomCenter(BASE);
        var side = landing.add(1, 0, 0);
        for (int age = 1; age <= 5; age++) {
            assertEquals(APPROACH, pickup.update(WOOD, 1, side, body(side), 100 + age, true));
        }
        assertFalse(pickup.observe(Items.OAK_LOG, 2, landing, stack(landing), 106));
        assertFalse(pickup.observe(Items.BIRCH_LOG, 3, landing.add(3, 0, 0), stack(landing), 106));
        assertTrue(pickup.observe(Items.BIRCH_LOG, 4, landing, stack(landing), 107));
        for (int tick = 107; tick <= 115; tick++) {
            assertEquals(WAIT, pickup.update(WOOD, 1, side, body(side), tick, true));
        }
        assertEquals(0, pickup.gained());
        assertEquals(GAINED, pickup.update(WOOD, 2, side, body(side), 116, true));
        assertEquals(1, pickup.gained());
    }

    @Test void anInventoryGainUnderAFallingLogEndsTheChaseDespiteAHighLastSighting() {
        var from = Vec3d.ofBottomCenter(BASE.east().north());
        var high = Vec3d.ofBottomCenter(BASE.up(4));
        var pickup = new HarvestPickup(WOOD, BASE.up(4), Items.OAK_LOG, 3, 10, true);
        assertTrue(pickup.confirmed(BASE.up(4), 11, Blocks.OAK_LOG.getDefaultState()));
        assertTrue(pickup.observe(Items.OAK_LOG, 5, high, stack(high), 13, false));
        assertTrue(pickup.watchFall(16, 0).y < high.y);
        var far = from.add(3, 0, 0);
        assertEquals(APPROACH, pickup.update(WOOD, 4, far, body(far), 14, true));
        assertEquals(APPROACH, pickup.update(WOOD, 4, from, body(from), 16, true));
        assertEquals(GAINED, pickup.update(WOOD, 5, from, body(from), 22, true));
        assertEquals(1, pickup.gained());
    }

    @Test void watchTheFallInsteadOfClimbingAndResumeMovementOnAWitnessedLanding() {
        var pickup = new HarvestPickup(WOOD, BASE.up(5), Items.BIRCH_LOG, 0, 100, true);
        assertTrue(pickup.confirmed(BASE.up(5), 101, Blocks.BIRCH_LOG.getDefaultState()));
        var feet = Vec3d.ofBottomCenter(BASE.east());
        var above = Vec3d.ofBottomCenter(BASE.up(2));
        assertEquals(APPROACH, pickup.update(WOOD, 0, feet, body(feet), 114, true));
        assertTrue(pickup.observe(Items.BIRCH_LOG, 7, above, stack(above), 114, false));
        assertNotNull(pickup.watchFall(114, feet.y));
        assertNotNull(pickup.watchFall(116, feet.y), "brief loss cannot authorize a jump to the last sighting");
        var lost = Vec3d.ofBottomCenter(BASE.down());
        assertFalse(pickup.observe(Items.BIRCH_LOG, 7, lost, stack(lost), 117, true),
            "a long fall out of the pickup area must not authorize descent");
        var below = Vec3d.ofBottomCenter(BASE.west());
        assertTrue(pickup.observe(Items.BIRCH_LOG, 7, below, stack(below), 118, true));
        assertNull(pickup.watchFall(118, feet.y));
        assertNull(pickup.watchFall(119, feet.y));
        assertEquals(APPROACH, pickup.update(WOOD, 0, feet, body(feet), 119, true));
        tread(BASE.east());
        tread(BASE);
        var step = new Pathfinder().search(sight, null, BASE.east(), pickup.contact(feet, body(feet), this::safe),
            HarvestPickup.WALK);
        assertTrue(step.complete());
        assertEquals(BASE, step.bestNode());
        assertEquals(Pathfinder.MoveKind.WALK, step.steps().getFirst().kind());
        assertEquals(EXPIRED, pickup.update(WOOD, 0, feet, body(feet), 173, true));
    }

    @Test void aLowWitnessCanUseTwoTreadsButCannotTakeTheStraightDrop() {
        var drop = Vec3d.ofBottomCenter(BASE);
        var feet = BASE.east(3).up(2);
        var at = Vec3d.ofBottomCenter(feet);
        var pickup = new HarvestPickup(WOOD, BASE, Items.BIRCH_LOG, 0, 20, false);
        assertTrue(pickup.observe(Items.BIRCH_LOG, 2, drop, stack(drop), 20));
        tread(feet);
        tread(BASE.east());
        var goal = pickup.contact(at, body(at), this::safe);
        var paths = new Pathfinder();
        assertFalse(paths.search(sight, null, feet, goal, HarvestPickup.WALK).complete());
        tread(BASE.east(2).up());
        var walk = paths.search(sight, null, feet, goal, HarvestPickup.WALK);
        assertTrue(walk.complete());
        assertEquals(BASE.east(), walk.bestNode());
        assertTrue(walk.steps().stream().allMatch(s -> s.from().getY() - s.to().getY() <= 1));
        assertEquals(APPROACH, pickup.update(WOOD, 0, at, body(at), 29, true));
        assertEquals(EXPIRED, pickup.update(WOOD, 0, at, body(at), 53, true));
    }

    @Test void aVisibleFloatingLogCanBeCollectedWithOneDryStepAndAnInventoryReceipt() {
        var pickup = new HarvestPickup(WOOD, BASE.up(2), Items.BIRCH_LOG, 3, 10, true);
        assertTrue(pickup.confirmed(BASE.up(2), 11, Blocks.BIRCH_LOG.getDefaultState()));
        var from = BASE.east(2);
        var start = Vec3d.ofBottomCenter(from);
        var waterline = Vec3d.ofBottomCenter(BASE).add(0, -.18, 0);
        tread(from);
        tread(BASE.east());
        sight.recordObserved(BASE.down(), Blocks.WATER.getDefaultState(), false);
        sight.recordObserved(BASE, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(BASE.up(), Blocks.AIR.getDefaultState(), false);

        assertTrue(pickup.observe(Items.BIRCH_LOG, 7, waterline, stack(waterline), 17, false, false));
        assertNotNull(pickup.watchFall(17, start.y), "height alone cannot turn a falling log into a walking target");
        assertTrue(pickup.observe(Items.BIRCH_LOG, 7, waterline, stack(waterline), 18, false, true));
        assertEquals(APPROACH, pickup.update(WOOD, 3, start, body(start), 18, true));
        assertNull(pickup.watchFall(18, start.y));
        var goal = pickup.contact(start, body(start), this::safe);
        var walk = new Pathfinder().search(sight, null, from, goal, HarvestPickup.WALK);
        assertTrue(walk.complete());
        assertEquals(1, walk.steps().size());
        assertEquals(Pathfinder.MoveKind.WALK, walk.steps().getFirst().kind());
        assertEquals(BASE.east(), walk.bestNode());
        assertTrue(safe(walk.bestNode()));
        assertNotNull(pickup.watchFall(19, start.y), "a lost sighting cannot steer the player along the water");
        var bank = pickup.contactPoint(walk.bestNode());
        assertTrue(pickup.observe(Items.BIRCH_LOG, 7, waterline, stack(waterline), 24, false, true));
        assertNull(pickup.watchFall(24, bank.y));
        assertEquals(WAIT, pickup.update(WOOD, 3, bank, body(bank), 24, true));
        assertEquals(0, pickup.gained());
        assertEquals(GAINED, pickup.update(WOOD, 4, bank, body(bank), 25, true));
        assertEquals(1, pickup.gained());
    }

    @Test void floatingTimberCannotAuthorizeACrossingOrAStepOffTheBank() {
        var from = BASE.east(5);
        var start = Vec3d.ofBottomCenter(from);
        for (int x = 2; x <= 5; x++) tread(BASE.east(x));
        var pickup = new HarvestPickup(WOOD, BASE.down(), Items.BIRCH_LOG, 0, 50, false);
        var waterline = Vec3d.ofBottomCenter(BASE).add(0, -.15, 0);
        for (double y : new double[]{-1.0, .7}) {
            var offLevel = waterline.add(0, y, 0);
            assertTrue(pickup.observe(Items.BIRCH_LOG, 5, offLevel, stack(offLevel), 50, false, true));
            assertNotNull(pickup.watchFall(50, start.y));
        }
        assertTrue(pickup.observe(Items.BIRCH_LOG, 5, waterline, stack(waterline), 51, false, true));
        assertNull(pickup.watchFall(51, start.y));
        var goal = pickup.contact(start, body(start), this::safe);
        var path = new Pathfinder();
        tread(BASE.east());
        sight.recordObserved(BASE.east().down(), Blocks.WATER.getDefaultState(), false);
        assertTrue(path.search(sight, null, from, goal, HarvestPickup.WALK).isEmpty());
        tread(BASE.east().up());
        assertTrue(path.search(sight, null, from, goal, HarvestPickup.WALK).isEmpty());
        assertEquals(RELEASE, pickup.update(WOOD, 0, start, body(start), 52, false));
        assertTrue(pickup.observe(Items.BIRCH_LOG, 5, waterline, stack(waterline), 123, false, true));
        assertEquals(EXPIRED, pickup.update(WOOD, 0, start, body(start), 123, true));
    }

    @Test void losingSightOfALogOnLeavesDoesNotAuthorizeAClimb() {
        var pickup = new HarvestPickup(WOOD, BASE.up(2), Items.BIRCH_LOG, 0, 20, false);
        var drop = Vec3d.ofBottomCenter(BASE.up(2));
        var at = Vec3d.ofBottomCenter(BASE.east(3));
        sight.recordObserved(BASE.up(), Blocks.BIRCH_LEAVES.getDefaultState(), false);
        assertTrue(pickup.observe(Items.BIRCH_LOG, 2, drop, stack(drop), 20));
        assertEquals(APPROACH, pickup.update(WOOD, 0, at, body(at), 27, true));
        assertTrue(pickup.aboveLeaves(sight, at.y));
        var landed = Vec3d.ofBottomCenter(BASE);
        assertTrue(pickup.observe(Items.BIRCH_LOG, 2, landed, stack(landed), 29));
        assertFalse(pickup.aboveLeaves(sight, at.y));
    }

    @Test void anUnseenCutCannotHoldAnOrderAndReplacementOrHungerYieldAtOnce() {
        var at = Vec3d.ofBottomCenter(BASE.east());
        var pickup = new HarvestPickup(WOOD, BASE, Items.BIRCH_LOG, 0, 15, true);
        assertTrue(pickup.confirmed(BASE, 16, Blocks.BIRCH_LOG.getDefaultState()));
        assertTrue(HarvestPickup.canCollectTimber(20, 20));
        assertFalse(HarvestPickup.canCollectTimber(20, 11));
        assertFalse(HarvestPickup.canCollectTimber(12, 17));
        assertFalse(HarvestPickup.canCollectTimber(5, 20));
        assertEquals(RELEASE, pickup.update(WOOD, 0, at, body(at), 16, false));
        var escape = new TaskRunner.Task("escape", TaskRunner.TaskKind.NAVIGATE, "safe", 1, BASE, true, "model");
        assertEquals(RELEASE, pickup.update(escape, 0, at, body(at), 17, true));
        assertEquals(EXPIRED, pickup.update(WOOD, 0, at, body(at), 28, true));
        assertEquals(0, pickup.gained());
    }
}
