package io.gameharness.survival;

import java.util.List;
import java.util.UUID;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class PursuitClimbTest {
    private static final BlockPos FEET = new BlockPos(0, 64, 0);
    private final Perception sight = new Perception(null, false);
    private final Pathfinder paths = new Pathfinder();

    @BeforeAll static void boot() { VanillaTags.load(); }
    @AfterEach void close() { sight.close(); }

    private void column(BlockPos base, int height) {
        sight.recordObserved(base.down(), Blocks.GRASS_BLOCK.getDefaultState(), false);
        for (int y = 0; y <= height + 1; y++) sight.recordObserved(base.up(y), Blocks.AIR.getDefaultState(), false);
    }

    @Test void climbsBesideLeavesWithoutCuttingTheTreeOrBuildingInsideTheSpeaker() {
        column(FEET, 4);
        var player = FEET.east(2).up(4);
        sight.recordObserved(player.down(), Blocks.ACACIA_LEAVES.getDefaultState(), false);
        var target = Vec3d.ofBottomCenter(player);
        assertFalse(paths.search(sight, null, FEET, Pathfinder.Goal.near(player, .75),
                TeammatePursuit.walking(20)).complete());
        var path = PursuitClimb.access(sight, paths, null, FEET, target, 4);
        assertNotNull(path);
        assertEquals(FEET.up(4), path.bestNode());
        assertTrue(path.steps().stream().allMatch(s -> s.kind() == Pathfinder.MoveKind.PILLAR
                && s.toBreak().isEmpty() && s.toPlace().equals(List.of(s.from()))));
        assertTrue(TeammatePursuit.reached(Vec3d.ofBottomCenter(path.bestNode()), target, true, true));
        assertFalse(TeammatePursuit.reached(Vec3d.ofBottomCenter(path.bestNode().down()), target, true, true));
        assertFalse(TeammatePursuit.reached(Vec3d.ofBottomCenter(path.bestNode()), target, false, true));
        assertNull(PursuitClimb.access(sight, paths, null, FEET, target, 3));
        assertNull(PursuitClimb.access(sight, paths, null, FEET, Vec3d.ofBottomCenter(FEET.up(4)), 4));
    }

    @Test void prefersNaturalStairsAndRefusesAnUnknownOrBlockedColumn() {
        var target = Vec3d.ofBottomCenter(FEET.east(3).up(2));
        column(FEET, 3);
        column(FEET.east().up(), 1);
        column(FEET.east(2).up(2), 1);
        var steps = PursuitClimb.access(sight, paths, null, FEET, target, 0);
        assertNotNull(steps);
        assertTrue(steps.steps().stream().allMatch(step -> step.toPlace().isEmpty()));
        var other = FEET.south(12);
        var high = Vec3d.ofBottomCenter(other.west().up(4));
        column(other, 2);
        assertNull(PursuitClimb.access(sight, paths, null, other, high, 6));
        column(other, 4);
        sight.recordObserved(other.up(3), Blocks.OAK_LEAVES.getDefaultState(), false);
        assertNull(PursuitClimb.access(sight, paths, null, other, high, 6));
        sight.recordObserved(other.up(3), Blocks.LAVA.getDefaultState(), false);
        assertNull(PursuitClimb.access(sight, paths, null, other, high, 6));
        assertFalse(PursuitClimb.candidate(other, high, 161));
        assertFalse(PursuitClimb.candidate(other, high.add(0, -6, 0), 0));
    }

    @Test void aWideCrownNeedsAWitnessedExitBeforeBuildingBesideIt() {
        var speaker = Vec3d.ofBottomCenter(FEET.east(3).up(5));
        column(FEET, 5);
        assertNull(PursuitClimb.access(sight, paths, null, FEET, speaker, 5));
        var edge = FEET.east().up(4);
        sight.recordObserved(edge, Blocks.OAK_LEAVES.getDefaultState(), false);
        var plan = PursuitClimb.access(sight, paths, null, FEET, speaker, 5);
        assertNotNull(plan);
        assertEquals(FEET.up(5), plan.bestNode());
        assertFalse(TeammatePursuit.reached(Vec3d.ofBottomCenter(plan.bestNode()), speaker, true, true));
        sight.recordObserved(edge.up(), Blocks.OAK_LOG.getDefaultState(), false);
        assertNull(PursuitClimb.access(sight, paths, null, FEET, speaker, 5));
    }

    @Test void keepsPromisedBlocksAndCountsOnlyUsableHotbarSupplies() {
        var inv = new SimpleInventory(36);
        inv.setStack(0, new ItemStack(Items.COBBLESTONE, 6));
        inv.setStack(1, new ItemStack(Items.DIRT, 3));
        inv.setStack(13, new ItemStack(Items.OAK_PLANKS, 32));
        var order = new ChatPlan(UUID.randomUUID(), List.of(new ChatStep("approach", "speaker", 1, null),
                new ChatStep("give", "cobblestone", 4, null)));
        assertEquals(5, order.availableForClimb(inv));
        assertEquals(9, new ChatPlan(UUID.randomUUID(), List.of(new ChatStep("give", "coal", 4, null)))
                .availableForClimb(inv));
    }

    @Test void followingUsesTheColumnForTheReturnButNotForAJumpOrANearbyBranch() {
        assertTrue(PursuitColumn.below(74, 69, 69));
        assertTrue(PursuitColumn.below(74, 69, 67));
        assertFalse(PursuitColumn.below(74, 69, 73));
        assertFalse(PursuitColumn.below(74, 69, 75.1));
        assertFalse(PursuitColumn.below(70, 69, 69));
    }

    @Test void descentNeverCutsAnUnownedSharedChangedOrUnsupportedBlock() {
        var owned = FEET.down();
        var dirt = Blocks.DIRT.getDefaultState();
        var leaf = Blocks.OAK_LEAVES.getDefaultState();
        var air = Blocks.AIR.getDefaultState();
        assertTrue(PursuitColumn.removable(owned, dirt, FEET, dirt, dirt, false));
        assertFalse(PursuitColumn.removable(owned, dirt, FEET, dirt, dirt, true));
        assertFalse(PursuitColumn.removable(owned, dirt, FEET.south(), dirt, dirt, false));
        assertFalse(PursuitColumn.removable(owned, dirt, FEET, leaf, dirt, false));
        assertFalse(PursuitColumn.removable(owned, leaf, FEET, leaf, dirt, false));
        assertFalse(PursuitColumn.removable(owned, dirt, FEET, dirt, air, false));
        assertFalse(PursuitColumn.removable(owned, dirt, FEET, dirt, Blocks.LAVA.getDefaultState(), false));
    }

    @Test void onlyAPositiveSelfPickupPermitsAnotherThrow() {
        var pickup = new PlayerPickup();
        pickup.begin(12, 4, 17);
        pickup.observe(21);
        pickup.animated(22, 17, 4);
        assertFalse(pickup.returned());
        pickup.animated(21, 17, 4);
        assertTrue(pickup.returned());
        assertFalse(pickup.confirmed());
        pickup.begin(12, 4, 17);
        pickup.observe(34);
        pickup.animated(34, 12, 4);
        assertTrue(pickup.confirmed());
        assertFalse(pickup.returned());
        pickup.begin(12, 4, 17);
        pickup.observe(35);
        pickup.animated(35, 18, 4);
        assertFalse(pickup.returned());
        assertFalse(pickup.confirmed());
    }
}
