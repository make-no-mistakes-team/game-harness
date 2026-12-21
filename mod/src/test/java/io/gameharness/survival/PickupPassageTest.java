package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Blocks;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class PickupPassageTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final BlockPos drop = new BlockPos(2, 7, 4);
    private final BlockPos wall = drop.up(3);
    private final Perception sight = new Perception(null, false);

    private void tread(BlockPos feet) {
        sight.recordObserved(feet.down(), Blocks.DEEPSLATE.getDefaultState(), false);
        sight.recordObserved(feet, Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(feet.up(), Blocks.AIR.getDefaultState(), false);
    }

    @Test void openOnlyTheLipThenCheckTheFloorAndTheIndependentReturn() {
        for (Direction side : Direction.Type.HORIZONTAL) {
            var feet = drop.offset(side).up(2);
            tread(feet);
            tread(drop);
            sight.recordObserved(drop.up(2), Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(wall, Blocks.DEEPSLATE.getDefaultState(), false);
            tread(drop.offset(side.getOpposite()).up());
            assertEquals(wall, PickupPassage.blocker(sight, feet, drop));
            assertNull(PickupPassage.blocker(sight, feet, feet.down(2)));
            assertFalse(ObsidianCut.canDescendToCut(sight, feet, drop, p -> true, p -> true));
            sight.recordObserved(wall, Blocks.AIR.getDefaultState(), false);
            assertNull(PickupPassage.blocker(sight, feet, drop));
            assertTrue(ObsidianCut.canDescendToCut(sight, feet, drop, p -> true, p -> true));
            sight.recordObserved(drop.down(), Blocks.AIR.getDefaultState(), false);
            assertFalse(ObsidianCut.canDescendToCut(sight, feet, drop, p -> true, p -> true));
        }
    }

    @Test void beforeBreakingTheTargetRequireAnOpenLaneAndASideStep() {
        var feet = drop.south().up(2);
        tread(feet);
        tread(drop.up());
        sight.recordObserved(wall, Blocks.AIR.getDefaultState(), false);
        assertFalse(ObsidianCut.stance(sight, drop, feet, false, false));
        tread(drop.east().up());
        assertTrue(ObsidianCut.stance(sight, drop, feet, false, false));
        assertFalse(ObsidianCut.stance(sight, drop, feet, false, false, p -> !p.equals(drop.east())));
        sight.recordObserved(wall, Blocks.DEEPSLATE.getDefaultState(), false);
        assertFalse(ObsidianCut.stance(sight, drop, feet, false, false));
    }

    @Test void twoCutsProtectedBlocksAndLiveHazardsAreRefused() {
        var feet = drop.south().up(2);
        tread(feet);
        tread(drop);
        for (Direction d : Direction.values()) sight.recordObserved(wall.offset(d), Blocks.AIR.getDefaultState(), false);
        for (var b : new net.minecraft.block.Block[] {Blocks.CHEST, Blocks.OBSIDIAN, Blocks.GOLD_ORE, Blocks.GRAVEL}) {
            sight.recordObserved(wall, b.getDefaultState(), false);
            assertNull(PickupPassage.blocker(sight, feet, drop));
        }
        sight.recordObserved(wall, Blocks.DEEPSLATE.getDefaultState(), false);
        assertTrue(PickupPassage.stable(sight, sight::getObserved, wall));
        assertFalse(PickupPassage.stable(sight, p -> p.equals(wall.up()) ? Blocks.GRAVEL.getDefaultState() : sight.getObserved(p), wall));
        assertFalse(PickupPassage.stable(sight, p -> p.equals(wall.east()) ? Blocks.LAVA.getDefaultState() : sight.getObserved(p), wall));
        assertFalse(PickupPassage.stable(sight, p -> p.equals(wall) ? Blocks.CHEST.getDefaultState() : sight.getObserved(p), wall));
        sight.recordObserved(wall.down(), Blocks.DEEPSLATE.getDefaultState(), false);
        assertNull(PickupPassage.blocker(sight, feet, drop));
    }

    @Test void lookingUpDoesNotLoseTheDropOrAuthorizeAnIndefinitePursuit() {
        var feet = drop.south().up(2);
        var seen = new PickupPassage.Sighting(2, Items.OBSIDIAN, drop, 3, 10);
        assertTrue(seen.valid(40, feet, 3));
        assertFalse(seen.valid(40, feet, 4));
        assertFalse(seen.valid(56, feet, 3));
        assertFalse(seen.valid(20, feet.east(), 3));
        assertFalse(seen.matches(3, Items.OBSIDIAN, drop));
        assertFalse(seen.matches(2, Items.OBSIDIAN, drop.west()));
        assertFalse(seen.matches(2, Items.COAL, drop));
        assertTrue(seen.matches(2, Items.OBSIDIAN, drop));
    }

    @Test void refusalOutlastsAnImmediateReorderButNotANewApproachOrLife() {
        var refusal = new PickupPassage.Refusal(drop, 50);
        assertTrue(refusal.holds(drop, 130));
        assertFalse(refusal.holds(drop.east(2), 131));
        assertFalse(refusal.holds(drop, 210));
    }

    @Test void aLostLowerShelfInvalidatesAFreeStandingCutBeforeConsumption() {
        sight.recordObserved(drop, Blocks.OBSIDIAN.getDefaultState(), false);
        sight.recordObserved(drop.down(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(drop.down(2), Blocks.STONE.getDefaultState(), false);
        assertTrue(ObsidianCut.liveCover(sight, sight::getObserved, drop));
        assertFalse(ObsidianCut.liveCover(sight,
            p -> p.equals(drop.down(2)) ? Blocks.LAVA.getDefaultState() : sight.getObserved(p), drop));
    }

    @Test void anExplicitItemFiltersEvenHigherValueIncidentalPickups() {
        assertSame(Items.OBSIDIAN, requested("minecraft:obsidian"));
        assertSame(Items.OBSIDIAN, requested("obsidian"));
        assertSame(Items.AIR, requested("not an item"));
        assertNull(requested("drops"));
    }

    private static net.minecraft.item.Item requested(String item) {
        return TaskRunner.requestedDrop(new TaskRunner.Task("test", TaskRunner.TaskKind.COLLECT_DROPS, item, 2, null, true, "model"));
    }
}
