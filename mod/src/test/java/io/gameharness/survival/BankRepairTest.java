package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.PortalCaster.ShoreSite;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.block.Blocks;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class BankRepairTest {
    private static final BlockPos START = BlockPos.ORIGIN;

    @BeforeAll static void bootstrap() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    private static final class Bank implements PortalCaster.CellProbe {
        final Set<BlockPos> solid = new HashSet<>();
        final Set<BlockPos> lava = new HashSet<>();
        final Set<BlockPos> unseen = new HashSet<>();
        @Override public boolean isSolid(BlockPos p) { return solid.contains(p); }
        @Override public boolean isStillLava(BlockPos p) { return lava.contains(p); }
        @Override public boolean unknown(BlockPos p) { return unseen.contains(p); }
        @Override public boolean isClearableDryBlock(BlockPos p) { return isSolid(p); }
        @Override public boolean isPassableAir(BlockPos p) {
            return !unknown(p) && !isSolid(p) && !isStillLava(p);
        }
        void plug(BlockPos p) {
            lava.remove(p);
            solid.add(p);
        }
    }

    @Test void buildsFromTheConnectedEndThenLeansPastTheLastExposedFace() {
        for (Direction d : Direction.Type.HORIZONTAL) {
            Bank bank = new Bank();
            bank.solid.add(START.down());
            BlockPos first = START.down().offset(d), last = first.offset(d);
            bank.lava.addAll(List.of(first, last));
            // Dry but stranded on the far side: not a usable support stance.
            bank.solid.add(last.offset(d));
            var order = List.of(last, first);
            var repair = BlockRepair.choose(bank, START, order);
            assertEquals(first, repair.target());
            assertTrue(repair.path().isEmpty());
            assertNull(BlockRepair.choose(bank, START, List.of(last)));
            bank.plug(first);
            repair = BlockRepair.choose(bank, START, order);
            assertEquals(last, repair.target());
            assertEquals(first.up(), repair.path().bestNode());
            assertEquals(List.of(first.up()), repair.path().steps().stream().map(Pathfinder.Step::to).toList());
            Vec3d lean = repair.edge();
            Vec3d side = Vec3d.ofBottomCenter(first.up()).lerp(Vec3d.ofBottomCenter(last.up()), .5);
            double overhang = lean.subtract(side).dotProduct(Vec3d.of(d.getVector()));
            assertTrue(overhang > 0 && overhang < .3, "eye must cross the face, boots must overlap the anchor");
            bank.unseen.add(last.up(2));
            assertEquals(first.up(), BlockRepair.choose(bank, START, order).path().bestNode());
            assertNull(BlockRepair.choose(bank, first.up(), order), "do not lean into unverified headroom");
            bank.unseen.clear();
            bank.lava.add(first.up());
            assertNull(BlockRepair.choose(bank, START, order));
        }
    }

    @Test void aFailedCurbAlsoExcludesAnOverlappingPadUntilActuallyRepaired() {
        Bank bank = new Bank();
        var first = new ShoreSite(START, Direction.EAST, Direction.SOUTH);
        var shifted = new ShoreSite(START.east(), Direction.EAST, Direction.SOUTH);
        var other = new ShoreSite(START.east(8), Direction.EAST, Direction.SOUTH);
        BlockPos curb = first.waterFoot1().east();
        bank.lava.add(curb);
        var failed = Set.of(curb);
        assertFalse(PortalWorksite.shore(bank, shifted).canPrepare(bank, failed));
        assertTrue(PortalWorksite.shore(bank, other).canPrepare(bank, failed));
        bank.plug(curb);
        assertTrue(PortalWorksite.shore(bank, shifted).canPrepare(bank, failed));
    }

    @Test void aRaisedSurveyMovesAlongWitnessedStairsButNeverAcrossAnUnseenLanding() {
        Bank bank = new Bank();
        bank.solid.add(START.down());
        BlockPos step = START.east().down(), rim = step.east().down();
        bank.solid.add(step.down());
        bank.solid.add(rim.down());
        bank.solid.add(rim.east().down());
        for (int x = 2; x < 10; x++) for (int z = 1; z <= 5; z++) bank.lava.add(new BlockPos(x, -3, z));
        var plan = PortalWorksite.nextRim(bank, bank.lava, START, Set.of(START));
        assertNotNull(plan);
        assertEquals(List.of(step, rim), plan.steps().stream().limit(2).map(Pathfinder.Step::to).toList());
        assertTrue(plan.steps().stream().limit(2).allMatch(s -> s.kind() == Pathfinder.MoveKind.DROP));
        assertTrue(PortalWorksite.sources(bank, bank.lava, START, Set.of()).size() >= 10);
        bank.solid.remove(step.down());
        bank.unseen.add(step.down());
        assertNull(PortalWorksite.nextRim(bank, bank.lava, START, Set.of(START)));
        assertTrue(PortalWorksite.sources(bank, bank.lava, START, Set.of()).isEmpty());
    }

    @Test void narrowShoreLeadsToASuppliedMoldOnlyThroughConnectedGround() {
        Bank bank = new Bank();
        for (int x = 0; x < 4; x++) {
            bank.solid.add(START.east(x).down());
            for (int z = 1; z <= 5; z++) bank.lava.add(new BlockPos(x, -1, z));
        }
        for (int x = 4; x <= 8; x++) for (int z = -2; z <= 2; z++) {
            bank.solid.add(new BlockPos(x, -1, z));
            bank.solid.add(new BlockPos(x, -2, z));
        }
        assertNull(PortalWorksite.findDry(bank, START, PortalWorksite.Method.MOLD, 11, Set.of()));
        // The two-deep depression cannot drain through the bottom of a floating pad.
        assertNull(PortalWorksite.nextMold(bank, bank.lava, START, 11, Set.of(), Set.of(), Set.of()));
        for (int x = 4; x <= 9; x++) for (int z = -2; z <= 3; z++) {
            for (int y = -3; y < 0; y++) bank.solid.add(new BlockPos(x, y, z));
        }
        var path = PortalWorksite.nextMold(bank, bank.lava, START, 11, Set.of(), Set.of(), Set.of());
        assertNotNull(path);
        assertTrue(path.bestNode().getX() >= 4);
        assertTrue(path.steps().stream().allMatch(s -> bank.isSolid(s.to().down())));
        bank.solid.remove(START.east(2).down());
        assertNull(PortalWorksite.nextMold(bank, bank.lava, START, 11, Set.of(), Set.of(), Set.of()));
    }

    @Test void aHighRimOnlyCountsNearEnoughBucketTargets() {
        Bank bank = new Bank();
        bank.solid.add(START.down());
        BlockPos close = START.down(3).east(), far = close.east(2);
        bank.lava.addAll(List.of(close, far));
        assertEquals(Set.of(close), PortalWorksite.sources(bank, bank.lava, START, Set.of()).keySet());
    }

    @Test void aUseOnAWorkstationOrTheWrongBlockCannotConfirmAPatch() {
        assertFalse(BlockRepair.confirmed(Items.COBBLESTONE, Blocks.AIR.getDefaultState()));
        assertFalse(BlockRepair.confirmed(Items.COBBLESTONE, Blocks.LAVA.getDefaultState()));
        assertFalse(BlockRepair.confirmed(Items.COBBLESTONE, Blocks.CRAFTING_TABLE.getDefaultState()));
        assertTrue(BlockRepair.confirmed(Items.COBBLESTONE, Blocks.COBBLESTONE.getDefaultState()));
    }
}
