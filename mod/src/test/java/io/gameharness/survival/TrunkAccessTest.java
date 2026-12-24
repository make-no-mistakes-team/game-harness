package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class TrunkAccessTest {
    private static final BlockPos LOG = BlockPos.ORIGIN;
    private final TrunkAccess timber = new TrunkAccess();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private BlockPos visible(BlockPos feet, int tick, boolean clear, boolean directOnly) {
        return timber.nearby(List.of(LOG), feet, null, null, tick, directOnly,
            p -> true, p -> clear, p -> true);
    }

    @Test void afterARejectedWalkTheSameTreeCanBeReachedFromACloserBank() {
        var course = new SurfaceCourse();
        var old = LOG.west(25);
        var shore = LOG.south(3).down(2);
        course.retireTree(LOG, 100);
        timber.failed(LOG, old, false, 100);
        assertTrue(course.avoidTree(LOG, Vec3d.ofBottomCenter(shore), 200));
        assertFalse(timber.permits(LOG, old, false, 200));
        assertNull(visible(LOG.north(8), 200, false, false));
        assertEquals(LOG, visible(LOG.north(6).up(2), 201, false, false));
        assertEquals(LOG, visible(LOG.east(4).north(2), 202, false, false));
        assertEquals(LOG, visible(shore, 203, true, true));
    }

    @Test void navigationCanExposeADirectRayButReissuingAnOrderCannotResetAFailedStrike() {
        var near = LOG.east().south().down();
        timber.failed(LOG, near, false, 30);
        assertNull(visible(near, 31, false, false));
        assertEquals(LOG, visible(near, 32, true, true));
        timber.failed(LOG, near, true, 80);
        var task = new TaskRunner.TreeApproach();
        task.advance(LOG, near);
        task.clear();
        assertNull(visible(near, 90, true, false));
        assertFalse(timber.permits(LOG.up(), near, true, 90));
        var other = LOG.west(2);
        assertEquals(LOG, visible(other, 95, true, true));
        timber.failed(LOG, other, true, 100);
        timber.failed(LOG, LOG.north(3), true, 150);
        assertNull(visible(LOG.south(3), 160, true, false));
        timber.opened(LOG.up());
        assertEquals(LOG, visible(near, 170, true, true));
    }

    @Test void aScreenedFaceCanOwnAnApproachButOnlyADirectSafeLogCanOwnAHit() {
        var feet = LOG.south(4);
        assertNull(visible(feet, 1, false, true));
        assertEquals(LOG, visible(feet, 1, false, false));
        var side = LOG.east().up();
        assertEquals(side, timber.nearby(List.of(LOG, side), feet, null, LOG, 2, false,
            p -> true, side::equals, p -> true));
        // A confirmed ray can supersede an old route exclusion. A live hazard cannot.
        assertEquals(LOG, timber.nearby(List.of(LOG), feet, null, null, 3, true,
            p -> true, p -> true, p -> false));
        assertNull(timber.nearby(List.of(LOG), feet, null, null, 4, true,
            p -> false, p -> true, p -> true));
        assertNull(timber.nearby(List.of(LOG), feet, null, null, 5, false,
            p -> true, p -> false, p -> false));
    }

    @Test void walkingAwayDoesNotRenewAScreenedTrunkOverTheNextTree() {
        var top = LOG.up(5);
        var other = LOG.east(6).up(2);
        var failed = LOG.east(2).north().up();
        timber.failed(top, failed, false, 10);
        for (var feet : List.of(LOG.east(4).up(2), LOG.east(4).south(3).up(2))) {
            assertFalse(timber.permits(top, feet, false, 32));
            assertEquals(other, timber.nearby(List.of(top, other), feet, null, top.down(), 32, false,
                p -> true, p -> false, p -> true));
            assertTrue(timber.permits(top, feet, true, 32), "a new clear ray is useful");
        }
        assertTrue(timber.permits(top, LOG.south().up(), false, 40), "the base is now accessible");
        assertFalse(timber.permits(top, LOG.east(3).up(2), false, 40),
            "moving uphill away from the trunk should not buy another swing at the screen");
        assertTrue(timber.permits(top, failed, false, 610));
    }

    @Test void aBlockedFaceCanChangeStanceWithoutFallingBackToAnotherForest() {
        var sight = new Perception(null, false);
        var feet = LOG.south(2);
        for (var p : List.of(feet, feet.east())) {
            sight.recordObserved(p.down(), Blocks.GRASS_BLOCK.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
        sight.recordObserved(LOG, Blocks.OAK_LOG.getDefaultState(), false);
        sight.recordObserved(LOG.south().up(), Blocks.OAK_LEAVES.getDefaultState(), false);
        var stance = new MiningFace.Pursuit();
        assertTrue(stance.anotherStance(feet));
        var approach = new Pathfinder().search(sight, null, feet, stance.stance(LOG, false, null),
            Pathfinder.Options.travel(0, false));
        assertTrue(approach.complete());
        assertEquals(feet.east(), approach.bestNode());
        assertTrue(stance.anotherStance(feet.east()));
        assertFalse(stance.anotherStance(feet.west()));
    }

    @Test void anOpenTrunkCanBeReachedFromTheSideButNeverAcrossAMissingCorner() {
        var feet = LOG.south().east();
        var top = LOG.up(5);
        LedgeExit.Probe opening = p -> p.getY() == -1 ? LedgeExit.Cell.GROUND : LedgeExit.Cell.OPEN;
        assertEquals(LOG, TrunkAccess.underTrunk(feet, top, opening));
        for (var missing : List.of(LOG.east().down(), LOG.south().up(), LOG.down(), LOG.up(3))) {
            assertNull(TrunkAccess.underTrunk(feet, top, p ->
                p.equals(missing) ? LedgeExit.Cell.BLOCKED : opening.at(p)));
        }
        assertNull(TrunkAccess.underTrunk(feet, top, p ->
            p.equals(LOG.up(3)) ? LedgeExit.Cell.LEAF : opening.at(p)));
        assertNull(TrunkAccess.underTrunk(LOG, top, opening), "already underneath");
        assertNull(TrunkAccess.underTrunk(feet, LOG.up(), opening), "insufficient headroom");
    }

    @Test void aScreenMustOpenWithinTheCurrentApproachAndMereContactCannotRenewIt() {
        var attempt = new TaskRunner.TreeApproach();
        for (int i = 0; i < 10; i++) assertTrue(attempt.clearScreen(LOG.east(), 0, false));
        for (int i = 1; i < 7; i++) assertTrue(attempt.clearScreen(LOG.east(), i / 6f, true));
        assertTrue(attempt.clearScreen(LOG.east().up(), .1f, true));
        boolean failed = false;
        for (int i = 0; i < 20; i++) {
            if (!attempt.clearScreen(LOG.east().up(), .1f, true)) { failed = true; break; }
        }
        assertTrue(failed);
        assertFalse(attempt.clearScreen(LOG.east().up(2), 0, true));
        attempt.clear();
        assertTrue(attempt.clearScreen(LOG.east().up(2), 0, true));
    }

    @Test void coordinatesConstrainAggregateWoodAndExactSpeciesStayDistinct() {
        for (var target : List.of("logs", "log", "wood", "minecraft:logs")) assertTrue(TrunkAccess.aggregate(target));
        assertFalse(TrunkAccess.aggregate("oak_log"));
        assertFalse(TrunkAccess.aggregate("stripped_birch_wood"));
        var oak = Blocks.OAK_LOG.getDefaultState();
        assertTrue(TaskRunner.matchesGatherTarget(oak, "oak_log"));
        assertFalse(TaskRunner.matchesGatherTarget(Blocks.DARK_OAK_LOG.getDefaultState(), "oak_log"));
        assertFalse(TaskRunner.matchesGatherTarget(Blocks.STRIPPED_OAK_LOG.getDefaultState(), "oak_log"));
        assertFalse(TaskRunner.matchesGatherTarget(Blocks.BIRCH_LOG.getDefaultState(), "oak_log"));
        assertEquals(0, TaskRunner.gatheredBlockCount(java.util.Map.of("dark_oak_log", 12,
            "stripped_oak_log", 2, "birch_log", 4), "oak_log"));
        assertEquals(2, TaskRunner.gatheredBlockCount(java.util.Map.of("oak_log", 2, "dark_oak_log", 12), "oak_log"));
        assertTrue(TaskRunner.matchesGatherTarget(Blocks.BIRCH_LOG.getDefaultState(), "logs"));
        assertEquals(LOG, timber.nearby(List.of(LOG), LOG.west(2), LOG.up(), null, 71, false,
            p -> true, p -> true, p -> true));
        assertNull(timber.nearby(List.of(LOG), LOG.west(2), LOG.east(7), null, 71, false,
            p -> true, p -> true, p -> true));
    }

    @Test void lowCrownLeavesBesideTrunkCanBeClearedDuringCloseWalk() {
        var sight = new Perception(null, false);
        var feet = LOG.south(3);
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -1; dz <= 4; dz++) {
                var p = LOG.add(dx, 0, dz);
                sight.recordObserved(p.down(), Blocks.GRASS_BLOCK.getDefaultState(), false);
                sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
                sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
            }
        }
        sight.recordObserved(LOG, Blocks.OAK_LOG.getDefaultState(), false);
        sight.recordObserved(LOG.up(), Blocks.OAK_LOG.getDefaultState(), false);
        // Low-crown leaves at head height around every adjacent cell of the trunk.
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                sight.recordObserved(LOG.add(dx, 1, dz), Blocks.OAK_LEAVES.getDefaultState(), false);
            }
        }
        var strictGoal = TrunkAccess.besideTrunk(feet, LOG, sight,
            p -> Perception.isPassable(sight.getObserved(p)) && Perception.isPassable(sight.getObserved(p.up()))
                && Perception.isSolidSupport(sight.getObserved(p.down())));
        assertFalse(new Pathfinder().search(sight, null, feet, strictGoal, HarvestPickup.WALK).complete(),
            "old walk without leaf clearing fails on low-crown trees");

        var leafGoal = TrunkAccess.besideTrunk(feet, LOG, sight, p -> TaskRunner.dryTrunkPassage(sight, p));
        var plan = new Pathfinder().search(sight, null, feet, leafGoal, TaskRunner.TRUNK_WALK);
        assertTrue(plan.complete());
        assertTrue(TrunkAccess.canCollect(plan.bestNode(), LOG, sight));

        // Counterexample: flooded floor or lava beside the trunk stays rejected.
        var wet = LOG.east();
        sight.recordObserved(wet, Blocks.WATER.getDefaultState(), false);
        assertFalse(TaskRunner.dryTrunkPassage(sight, wet));
        sight.recordObserved(LOG.west().down(), Blocks.LAVA.getDefaultState(), false);
        assertFalse(TaskRunner.dryTrunkPassage(sight, LOG.west()));
    }

    @Test void acrossTheGapFailureOnGiantTwoByTwoTrunkSuppressesAdjacentColumns() {
        var feet = LOG.west(4); // across a 4-block canopy gap (!beside)
        timber.failed(LOG, feet, true, 100);
        // Adjacent columns of the same 2x2 giant trunk must also be suppressed from the same canopy perch.
        assertFalse(timber.permits(LOG.east(), feet, true, 110));
        assertFalse(timber.permits(LOG.south(), feet, true, 110));
        assertFalse(timber.permits(LOG.east().south().up(), feet, true, 110));
        // Once the player descends close enough to actually collect (closer to the trunk), it becomes permitted again.
        assertTrue(timber.permits(LOG, LOG.west(), true, 120));
    }
}
