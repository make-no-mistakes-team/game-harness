package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.entity.EntityPose;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class HeldMiningTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos feet = new BlockPos(2, 20, -8);
    private final BlockPos mask = feet.east().up();
    private final BlockPos behind = mask.east();
    private final Vec3d stance = Vec3d.ofBottomCenter(feet);
    private final Vec3d eye = stance.add(0, 1.62, 0);
    private final BlockState stone = Blocks.STONE.getDefaultState();
    private final HeldMining.Support floor = new HeldMining.Support(feet.down(), stone);
    private final ItemStack pick = new ItemStack(Items.IRON_PICKAXE);
    private final HeldMining.Binding key = new HeldMining.Binding();

    private HeldMining decision(int tick, BlockPos pos) {
        return new HeldMining(tick, null, null, pos, stone, stance, EntityPose.STANDING, true, floor, 2, pick,
            HeldMining.Purpose.ROUTE, () -> true);
    }

    private static BlockHitResult hit(BlockPos pos) {
        return new BlockHitResult(Vec3d.ofCenter(pos), Direction.WEST, pos, false);
    }

    private boolean ready(HeldMining cut, BlockPos cursor, BlockPos ray) {
        return cut.ready(hit(cursor), hit(ray), eye, Motor.REACH, stance, EntityPose.STANDING, true, floor, 2, pick);
    }

    @Test void aPreviouslyUnseenValuableFaceCannotConsumeTheWrongPickEvenDuringTravel() {
        var weak = new ItemStack(Items.STONE_PICKAXE);
        for (var block : java.util.List.of(Blocks.DIAMOND_ORE, Blocks.DEEPSLATE_DIAMOND_ORE, Blocks.DEEPSLATE_EMERALD_ORE,
                Blocks.REDSTONE_ORE, Blocks.DEEPSLATE_REDSTONE_ORE, Blocks.GOLD_ORE)) {
            var ore = block.getDefaultState();
            assertFalse(weak.isSuitableFor(ore));
            for (var purpose : HeldMining.Purpose.values()) {
                var attack = new HeldMining(21, null, null, mask, ore, stance, EntityPose.STANDING, true,
                    floor, 2, weak, purpose, () -> true);
                key.beginTick(21);
                key.request(attack);
                assertFalse(key.consume(true, cut -> cut.ready(hit(mask), hit(mask), eye, Motor.REACH,
                    stance, EntityPose.STANDING, true, floor, 2, weak)));
                assertFalse(key.confirm(21, null, null, mask, ore));
                assertTrue(HeldMining.permits(ore, pick, purpose, feet, mask));
            }
        }
        assertTrue(HeldMining.permits(Blocks.DEEPSLATE_DIAMOND_ORE.getDefaultState(), weak,
            HeldMining.Purpose.UNBURY, feet, feet.up()));
        assertTrue(HeldMining.permits(Blocks.IRON_ORE.getDefaultState(), weak, HeldMining.Purpose.ROUTE, feet, mask));
        assertFalse(HeldMining.permits(Blocks.IRON_ORE.getDefaultState(), new ItemStack(Items.WOODEN_PICKAXE),
            HeldMining.Purpose.ROUTE, feet, mask));
        assertTrue(HeldMining.permits(stone, ItemStack.EMPTY, HeldMining.Purpose.ROUTE, feet, mask));
        assertFalse(HeldMining.permits(Blocks.OBSIDIAN.getDefaultState(), pick, HeldMining.Purpose.ORDINARY, feet, mask));
    }

    @Test void maskCannotPassAnAttackOrCreditToTheBlockBehindIt() {
        key.request(decision(10, mask));
        assertFalse(key.consume(true, cut -> ready(cut, behind, behind)));
        assertFalse(key.consume(true, cut -> ready(cut, mask, mask)), "a failed sample spent the grant");
        assertFalse(key.confirm(10, null, null, behind, stone));
        key.beginTick(11);
        key.request(decision(11, mask));
        assertFalse(key.consume(true, cut -> ready(cut, mask, behind)), "cached hit with no intervening frame");
        key.beginTick(12);
        key.request(decision(12, mask));
        assertTrue(key.consume(true, cut -> ready(cut, mask, mask)));
        assertFalse(key.confirm(12, null, null, behind, stone));
        assertTrue(key.confirm(12, null, null, mask, stone));
        assertFalse(key.confirm(12, null, null, mask, stone));
        key.beginTick(13);
        key.request(decision(13, behind));
        assertTrue(key.consume(true, cut -> ready(cut, behind, behind)));
        assertTrue(key.confirm(13, null, null, behind, stone));
    }

    @Test void aHeldKeyRenewsOncePerTickAndUnownedVanillaInputPassesThrough() {
        assertTrue(key.consume(true, cut -> fail("manual input")));
        assertFalse(key.consume(false, cut -> fail("manual release")));
        for (int tick = 30; tick < 36; tick++) {
            key.beginTick(tick);
            key.request(decision(tick, mask));
            assertTrue(key.consume(true, cut -> ready(cut, mask, mask)));
            assertEquals(mask, key.consumed().target());
        }
        assertFalse(key.consume(true, cut -> fail("duplicate")));
        key.beginTick(36);
        key.request(decision(36, behind));
        assertFalse(key.consume(false, cut -> fail("vanilla rejected the input")));
        assertNull(key.consumed());
        key.release();
        assertTrue(key.consume(true, cut -> fail("manual input after release")));
    }

    @Test void toolMutationSlotPoseCorrectionSupportLossAndOutOfReachAllCancel() {
        var cut = decision(1, mask);
        var hit = hit(mask);
        assertTrue(ready(cut, mask, mask));
        assertFalse(cut.ready(hit, hit, eye, .2, stance, EntityPose.STANDING, true, floor, 2, pick));
        assertFalse(cut.ready(hit, hit, eye, 4, stance.add(.4, 0, 0), EntityPose.STANDING, true, floor, 2, pick));
        assertFalse(cut.ready(hit, hit, eye, 4, stance, EntityPose.CROUCHING, true, floor, 2, pick));
        assertFalse(cut.ready(hit, hit, eye, 4, stance, EntityPose.STANDING, false, floor, 2, pick));
        var lost = new HeldMining.Support(feet.down(), Blocks.AIR.getDefaultState());
        var shifted = new HeldMining.Support(feet.down().west(), stone);
        assertFalse(cut.ready(hit, hit, eye, 4, stance, EntityPose.STANDING, true, lost, 2, pick));
        assertFalse(cut.ready(hit, hit, eye, 4, stance, EntityPose.STANDING, true, shifted, 2, pick));
        assertFalse(cut.ready(hit, hit, eye, 4, stance, EntityPose.STANDING, true, floor, 3, pick));
        pick.setDamage(1);
        assertFalse(ready(cut, mask, mask), "held stack was mutated in place");
    }

    @Test void interveningLavaCancelsAnOtherwiseValidSwingAndDoesNotEarnABreak() {
        var seen = new HashMap<BlockPos, BlockState>();
        var sight = new LavaBreach.Sight(feet, seen::get, seen::get);
        seen.put(feet, Blocks.AIR.getDefaultState());
        seen.put(feet.up(), Blocks.AIR.getDefaultState());
        seen.put(feet.down(), stone);
        seen.put(mask, stone);
        key.request(decision(10, mask));
        assertTrue(key.consume(true, cut -> ready(cut, mask, mask) && cut.safeCut(sight, false, false, false)));
        key.beginTick(11);
        key.request(decision(11, mask));
        seen.put(feet.up(2), Blocks.LAVA.getDefaultState());
        assertFalse(key.consume(true, cut -> ready(cut, mask, mask) && cut.safeCut(sight, false, false, false)));
        assertNull(key.consumed());
        assertFalse(key.confirm(11, null, null, mask, stone));
        seen.put(feet.up(2), stone);
        assertTrue(decision(12, mask).safeCut(sight, false, false, false));
        seen.put(behind, Blocks.LAVA.getDefaultState());
        assertFalse(decision(12, mask).safeCut(sight, false, false, false), "do not open the remaining barrier");
    }

    @Test void aLostRetreatCancelsAnOtherwiseValidSpecialistCut() {
        var seen = new HashMap<BlockPos, BlockState>();
        BlockPos retreat = feet.west().down();
        seen.put(retreat, stone);
        key.request(new HeldMining(21, null, null, mask, stone, stance, EntityPose.STANDING, true, floor, 2, pick,
            HeldMining.Purpose.ORDINARY, () -> Perception.isSolidSupport(seen.get(retreat))));
        seen.remove(retreat);
        assertFalse(key.consume(true, cut -> ready(cut, mask, mask)));
        assertFalse(key.confirm(21, null, null, mask, stone));
        seen.put(retreat, stone);
        assertFalse(key.consume(true, cut -> ready(cut, mask, mask)), "restoring a route requires a fresh decision");
    }

    @Test void aChangedAirWitnessBeyondTheBodyVetoesTheCutWithoutIdentifyingItsReplacement() {
        var seen = new HashMap<BlockPos, BlockState>();
        seen.put(feet, Blocks.AIR.getDefaultState());
        seen.put(feet.up(), Blocks.AIR.getDefaultState());
        seen.put(feet.down(), stone);
        seen.put(mask, stone);
        seen.put(behind, Blocks.AIR.getDefaultState());
        var live = new HashMap<>(seen);
        var sight = new LavaBreach.Sight(feet, seen::get, live::get);
        var request = decision(20, mask);
        assertTrue(request.safeCut(sight, false, false, false));
        key.request(request);
        live.put(behind, Blocks.LAVA.getDefaultState());
        assertTrue(ready(request, mask, mask));
        assertFalse(key.consume(true, cut -> cut.safeCut(sight, false, false, false)));
        assertNull(sight.apply(behind));
        assertTrue(seen.get(behind).isAir());
        assertFalse(key.confirm(20, null, null, mask, stone));
        seen.remove(behind);
        var unknown = new LavaBreach.Sight(feet, seen::get, p -> {
            assertNotEquals(behind, p, "do not probe a never-witnessed neighbor");
            return live.get(p);
        });
        assertTrue(decision(21, mask).safeCut(unknown, false, false, false));
    }

    @Test void fireAllowsOnlyAnExplicitRescueOfTheEmbeddedBodyBlock() {
        var seen = new HashMap<BlockPos, BlockState>();
        var sight = new LavaBreach.Sight(feet, seen::get, seen::get);
        seen.put(feet, Blocks.AIR.getDefaultState());
        seen.put(feet.up(), stone);
        seen.put(feet.down(), stone);
        for (BlockPos target : new BlockPos[] {feet.up(), feet, mask}) {
            seen.put(target, stone);
            var rescue = new HeldMining(21, null, null, target, stone, stance, EntityPose.STANDING, true, floor,
                2, pick, HeldMining.Purpose.UNBURY, () -> true);
            assertFalse(decision(21, target).safeCut(sight, false, false, true));
            key.request(rescue);
            assertEquals(!target.equals(mask), key.consume(true, cut -> ready(cut, target, target)
                && cut.safeCut(sight, false, false, true)));
            seen.put(target.up(), Blocks.LAVA.getDefaultState());
            assertFalse(rescue.safeCut(sight, false, false, true), "keep the fluid guard during rescue");
            seen.put(target.up(), stone);
        }
    }

    @Test void onlyALiveContainmentGuardCanAllowDrainageBelowADryStance() {
        BlockPos trench = feet.east().down();
        BlockPos boundary = trench.east();
        var seen = new HashMap<BlockPos, BlockState>();
        seen.put(feet, Blocks.AIR.getDefaultState());
        seen.put(feet.up(), Blocks.AIR.getDefaultState());
        seen.put(feet.down(), stone);
        seen.put(trench, stone);
        seen.put(boundary, Blocks.WATER.getDefaultState());
        var live = new HashMap<>(seen);
        var sight = new LavaBreach.Sight(feet, seen::get, live::get);
        live.put(boundary, Blocks.AIR.getDefaultState());
        assertFalse(decision(40, trench).safeCut(sight, false, false, false));
        for (int tick = 40; tick <= 41; tick++) {
            key.beginTick(tick);
            key.request(new HeldMining(tick, null, null, trench, stone, stance, EntityPose.STANDING, true, floor,
                2, pick, HeldMining.Purpose.CONTAINED, () -> live.get(boundary).isAir()));
            if (tick == 41) live.put(boundary, Blocks.LAVA.getDefaultState());
            assertEquals(tick == 40, key.consume(true, cut -> ready(cut, trench, trench)
                && cut.safeCut(sight, false, false, false)));
        }
    }

    @Test void changingVisitLifeOrBlockInvalidatesProgressAndBreakReceipts() {
        key.request(decision(15, mask));
        assertTrue(key.consume(true, cut -> ready(cut, mask, mask)));
        assertFalse(key.confirm(15, new Object(), null, mask, stone));
        assertFalse(key.confirm(15, null, new Object(), mask, stone));
        assertFalse(key.confirm(15, null, null, mask, Blocks.GRAVEL.getDefaultState()));
        key.beginTick(16);
        assertFalse(key.confirm(16, null, null, mask, stone));
        assertTrue(key.consumed().matches(15, null, null, mask, stone));
        assertFalse(key.consumed().matches(15, null, null, behind, stone));
        key.beginTick(17);
        assertNull(key.consumed(), "a skipped input tick must age out the prior crack");
        key.request(decision(17, mask));
        assertTrue(key.consume(true, cut -> ready(cut, mask, mask)));
        key.release();
        assertFalse(key.confirm(17, null, null, mask, stone));
    }
}
