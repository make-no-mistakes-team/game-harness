package io.gameharness.survival;

import static io.gameharness.survival.MiningFace.Kind.IRON;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class OreIntentTest {
    @BeforeAll
    static void bootstrap() { VanillaTags.load(); }

    @Test
    void aBlockedFurnaceChoreYieldsToItsNeighbourButDoesNotRetireTheDedicatedOrder() {
        var face = new MiningFace();
        var pursuit = new MiningFace.Pursuit();
        var feet = BlockPos.ORIGIN;
        var ore = feet.north().up();
        var neighbour = ore.north();
        var observed = List.of(ore, neighbour);
        pursuit.deferChore(ore);
        assertEquals(neighbour, face.remainingOre(IRON, ore, feet, observed, p -> !pursuit.deferredChore(p)));
        pursuit.reset();
        assertEquals(ore, face.remainingOre(IRON, ore, feet, observed, p -> !pursuit.deferredChore(p)));
    }

    private static void cut(MiningFace face, BlockPos pos, int tick) {
        face.request(pos, IRON, pos, IRON, tick - 20, 0);
        assertTrue(face.confirm(pos, tick));
    }

    @Test
    void anUnspecifiedOrderCannotBlameAnOldMineOrTheOppositeWallForAQuietPocket() {
        var face = new MiningFace();
        var feet = BlockPos.ORIGIN;
        var first = feet.north().up();
        cut(face, first, 30);
        cut(face, first.west(), 60);
        cut(face, first.west(2), 90);
        var branch = first.east().down();
        var far = feet.east(400);
        assertNull(face.remainingOre(IRON, null, feet, List.of(far, feet.south(), first), p -> true));
        assertNull(face.remainingOre(IRON, far, feet, List.of(far), p -> true));
        assertEquals(branch, face.remainingOre(IRON, null, feet, List.of(far, feet.south(), branch), p -> true));
        assertNull(face.remainingOre(IRON, first, feet, List.of(branch), p -> false));
        assertNull(face.remainingOre(IRON, feet.east(8), feet, List.of(branch), p -> true));
        assertEquals(first.west(3), face.remainingOre(IRON, first, feet, List.of(first.west(3)), p -> true));
    }

    @Test
    void afterPickupLookIntoTheNewPocketOnceButOnlyFollowAnObservedContinuation() {
        var face = new MiningFace();
        var sight = new Perception(null, false);
        var feet = BlockPos.ORIGIN;
        var first = feet.north().up();
        var next = first.north();
        cut(face, first, 30);
        sight.recordObserved(first, Blocks.AIR.getDefaultState(), false);
        for (var side : net.minecraft.util.math.Direction.values()) {
            var p = first.offset(side);
            if (!p.equals(next)) sight.recordObserved(p, Blocks.STONE.getDefaultState(), false);
        }
        assertNotNull(face.inspectOpening(IRON, first, feet, sight, 42));
        assertNull(face.remainingOre(IRON, first, feet, sight.observedIron(), p -> true));
        face.endTask();
        assertNull(face.inspectOpening(IRON, first, feet, sight, 80), "Reissuing the task must not restart inspection");
        sight.recordObserved(next, Blocks.IRON_ORE.getDefaultState(), false);
        assertEquals(next, face.remainingOre(IRON, first, feet, sight.observedIron(), p -> true));
        cut(face, next, 105);
        assertNull(face.inspectOpening(IRON, feet.east(8), feet, sight, 116));
        assertNotNull(face.inspectOpening(IRON, first, feet, sight, 116));
    }

    @Test
    void aFormerMineDoesNotPullThePlayerBackPastAnArcherEvenIfTheDepositLiesBeyondIt() {
        var feet = BlockPos.ORIGIN;
        var heading = new Vec3d(-1, 0, 0);
        var old = feet.east(35);
        var threat = new CombatPlanner.ThreatInfo(1, CombatPlanner.ThreatKind.SKELETON,
            15, 0, 1, 0, 0, 0, 15, 0, false, false, true, 6);
        assertTrue(MiningFace.threatened(feet, old, null, 0, List.of(threat)));
        assertTrue(MiningFace.threatened(feet, feet.east(3), heading, 110, List.of()));
        assertFalse(MiningFace.threatened(feet, feet.west(4), heading, 110, List.of(threat)));
        assertFalse(MiningFace.threatened(feet, old, heading, 320, List.of()));
    }

    @Test
    void aSafeReturnCanSettleTheCutButAnUnrelatedPickupOnAnotherLevelCannot() {
        var drops = new OreRecovery();
        var pack = new SimpleInventory(41);
        var ore = BlockPos.ORIGIN.east().up();
        drops.beginCut(IRON, pack);
        drops.confirm(IRON, ore, 40);
        pack.setStack(0, new ItemStack(Items.RAW_IRON));
        drops.reconcile(pack, Vec3d.ofBottomCenter(ore.down(20)), 150);
        assertEquals(ore, drops.first().pos());
        pack.setStack(0, new ItemStack(Items.RAW_IRON, 2));
        drops.reconcile(pack, Vec3d.ofBottomCenter(ore.down()), 300);
        assertNull(drops.first());
    }
}
