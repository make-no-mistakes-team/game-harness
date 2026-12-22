package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class BlazeAccessTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();
    private final BlazeAccess access = new BlazeAccess();
    private final BlockPos start = new BlockPos(0, 70, 0);
    private final BlockPos site = start.south(12);
    private final SimpleInventory hotbar = new SimpleInventory(new ItemStack(Items.STONE_PICKAXE),
        new ItemStack(Items.STONE_SHOVEL));

    private void see(BlockPos p, Block block) {
        sight.recordObserved(p, block.getDefaultState(), false);
    }

    private void stand(BlockPos p) {
        see(p.down(), Blocks.SOUL_SAND);
        see(p, Blocks.AIR);
        see(p.up(), Blocks.AIR);
        see(p.up(2), Blocks.AIR);
    }

    private BlazeAccess.Opening cut(BlockPos feet, BlockPos at) {
        return access.opening(sight, feet, at, block -> BlazeAccess.price(hotbar, block), p -> true);
    }

    @Test void approachAcrossRecessedGroundFromBeyondTheOldRangeEndsWithinReach() {
        var target = start.east(26);
        for (int i = -1; i < 26; i++) stand(start.east(i));
        var feet = sight.walkingFeet(start.down(), start.getY() - .125, true);
        assertEquals(start, feet);
        assertNull(BlazeAccess.walk(paths, sight, feet, target, true));
        see(target, Blocks.SPAWNER);
        var plan = BlazeAccess.walk(paths, sight, feet, target, true);
        assertNotNull(plan);
        assertTrue(plan.complete());
        assertTrue(plan.bestNode().getSquaredDistance(target) <= 10);
        assertFalse(BlazeHunt.lookout(sight, target.west(7), target));
        assertNull(BlazeAccess.walk(paths, sight, start.west(10), target, true));
    }

    @Test void aPartialWalkReachesARealBarrierThenOnlyTheNecessaryFacesAreCut() {
        for (int i = -1; i < 12; i++) stand(start.south(i));
        see(site, Blocks.SPAWNER);
        var wall = start.south(5);
        see(wall, Blocks.SOUL_SOIL);
        see(wall.up(), Blocks.NETHERRACK);
        see(wall.up(2), Blocks.NETHER_BRICKS);
        var first = BlazeAccess.walk(paths, sight, start, site, true);
        assertNotNull(first);
        assertFalse(first.complete());
        assertEquals(wall.north(), first.bestNode());
        var opening = cut(first.bestNode(), site);
        assertNotNull(opening);
        assertEquals(List.of(wall.up(), wall), opening.cuts());
        for (var face : opening.cuts()) {
            assertEquals(face, cut(first.bestNode(), site).first());
            see(face, Blocks.AIR);
        }
        var finish = BlazeAccess.walk(paths, sight, first.bestNode(), site, true);
        assertTrue(finish.complete());
        assertTrue(finish.bestNode().getSquaredDistance(site) <= 10);
        assertNull(BlazeAccess.walk(paths, sight, finish.bestNode(), start, true),
            "a coordinate alone is not an observed spawner");
    }

    @Test void aWitnessedStairNeedsSupportAndReturnHeadroomInBothDirections() {
        for (int dy : List.of(-1, 1)) {
            var target = site.up(dy);
            stand(start);
            var landing = start.south().up(dy);
            for (int i = 1; i < 12; i++) stand(start.south(i).up(dy));
            see(target, Blocks.SPAWNER);
            var cut = dy > 0 ? landing.up() : landing;
            see(cut, Blocks.NETHERRACK);
            var stair = cut(start, target);
            assertNotNull(stair);
            assertEquals(landing, stair.to());
            assertEquals(cut, stair.first());
            see(cut, Blocks.AIR);
            var plan = BlazeAccess.walk(paths, sight, start, target, true);
            assertTrue(plan.complete());
            assertEquals(landing, plan.steps().getFirst().to());
            assertEquals(start.getY(), CombatPlanner.dryStep(sight.combatFlowProbe(),
                0, landing.getY(), 1, 0, 0));
        }
    }

    @Test void noCutsNearFluidOrThroughValuablesAndNoStairOntoUnknownSupport() {
        var wall = start.south();
        stand(start);
        see(site, Blocks.SPAWNER);
        see(wall.up(), Blocks.NETHER_BRICKS);
        see(wall, Blocks.NETHER_BRICKS);
        assertNull(cut(start, site));
        see(wall.down(), Blocks.NETHER_BRICKS);
        assertNotNull(cut(start, site));
        for (var block : List.of(Blocks.SPAWNER, Blocks.CHEST, Blocks.NETHER_GOLD_ORE, Blocks.OBSIDIAN,
                Blocks.ANCIENT_DEBRIS, Blocks.LAVA, Blocks.SOUL_FIRE)) {
            see(wall.up(), block);
            assertNull(cut(start, site));
        }
        see(wall.up(), Blocks.NETHER_BRICKS);
        see(wall.east(), Blocks.LAVA);
        assertNull(cut(start, site));
        see(wall.east(), Blocks.AIR);
        hotbar.clear();
        assertNull(cut(start, site));
        for (int i = 1; i <= 8; i++) assertTrue(access.begin(start.south(i), i));
        assertFalse(access.begin(start.south(9), 9));
        assertFalse(access.begin(start.south(8), 90));
    }

    @Test void climbAwayFromSoulSandThenDescendAfterAnActualClearanceCheck() {
        var target = start.west(15);
        stand(start);
        see(target, Blocks.SPAWNER);
        var lip = start.west();
        see(lip, Blocks.SOUL_SOIL);
        see(lip.up(), Blocks.AIR);
        for (int n = 2; n < 15; n++) stand(start.west(n).up(n < 7 ? 1 : 0));
        assertNull(BlazeAccess.walk(paths, sight, start, target, true));
        assertEquals(lip.up(2), access.inspect(sight, start, target));
        see(lip.up(2), Blocks.AIR);
        assertNull(access.inspect(sight, start, target));
        var approach = BlazeAccess.walk(paths, sight, start, target, true);
        assertNotNull(approach);
        assertTrue(approach.complete());
        assertEquals(Pathfinder.MoveKind.STEP_UP, approach.steps().getFirst().kind());
        assertTrue(approach.steps().stream().anyMatch(step -> step.kind() == Pathfinder.MoveKind.DROP));
        assertTrue(approach.steps().stream().allMatch(step -> step.toPlace().isEmpty() && step.toBreak().isEmpty()));
    }

    @Test void doNotSpendTheHuntLookingThroughAKnownWallOrRetryingOneUnknownFace() {
        stand(start);
        see(site, Blocks.SPAWNER);
        for (int n = 0; n < 12; n++) assertEquals(start.south().up(), access.inspect(sight, start, site));
        assertNull(access.inspect(sight, start, site));
        see(start.south().up(), Blocks.NETHER_BRICKS);
        assertNull(access.inspect(sight, start, site));
    }
}
