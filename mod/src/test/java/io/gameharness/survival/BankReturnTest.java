package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class BankReturnTest {
    private static final BlockPos BANK = new BlockPos(4, 63, 8);
    private final Perception sight = new Perception(null, false);
    private final TerrainPassage passage = new TerrainPassage();
    private final SurfaceCourse course = new SurfaceCourse();
    private final Pathfinder paths = new Pathfinder();
    private final ShoreExit.Probe probe = p -> TaskRunner.terrainCell(sight.getObserved(p));

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void tread(BlockPos p) {
        sight.recordObserved(p.down(), Blocks.GRASS_BLOCK.getDefaultState(), false);
        for (int h = 0; h <= 2; h++) sight.recordObserved(p.up(h), Blocks.AIR.getDefaultState(), false);
    }

    private void slopes() {
        tread(BANK.east(10).up(6));
        tread(BANK.east(9).south(5).up(6));
    }

    @Test void descendingFromAnOpenShelfDoesNotRepeatedlyOrderAReturnToItsLip() {
        var top = BANK.south().up();
        tread(top);
        tread(top.west());
        tread(BANK);
        slopes();
        for (int h = -2; h <= 1; h++) sight.recordObserved(top.east().up(h), Blocks.AIR.getDefaultState(), false);
        assertTrue(TerrainPassage.belowRim(BANK, probe));
        int reversals = 0;
        for (int tick = 1; tick < 180; tick += 22) {
            passage.walkedOutside(top, tick);
            var step = TaskRunner.ledgePlan(top, 0, 20, false, false,
                p -> LedgeExit.cell(sight.getObserved(p)), p -> false);
            assertEquals(BANK, step.target());
            if (TerrainPassage.belowRim(BANK, probe) && !passage.openBank(BANK, tick + 8, true, probe)) {
                var plan = passage.leaveCover(paths, sight, null, BANK, tick + 8, 0, course);
                if (plan != null) {
                    assertEquals(top, plan.bestNode());
                    passage.arrived(tick + 18);
                    reversals++;
                }
            }
        }
        assertEquals(0, reversals);
    }

    @Test void anObservedRisePastADarkPassWinsBeforeWalkingBackToTheEntrance() {
        var low = BANK.up(6);
        for (int i = -8; i <= 5; i++) tread(low.east(i).up(i < -4 ? 1 : Math.clamp(i - 1, 0, 2)));
        sight.recordObserved(low.up(2), Blocks.STONE.getDefaultState(), false);
        passage.walkedOutside(low.west(8).up(), 1);
        passage.begin(low.west(6).up(), low, 6);
        passage.arrived(50);
        var plan = passage.leaveCover(paths, sight, null, low, 51, 0, course);
        assertNotNull(plan);
        assertEquals(low.east(3).up(2), plan.bestNode());
        assertFalse(passage.leavingCover());
        assertTrue(plan.steps().stream().allMatch(s -> s.toBreak().isEmpty() && s.toPlace().isEmpty()));
        passage.arrived(76);
        assertNull(passage.leaveCover(paths, sight, null, plan.bestNode(), 77, 0, course),
            "a darker upper tread cannot immediately pull the player back to the entrance");
    }

    @Test void aDisprovedForwardRiseKeepsTheOldWayBackAvailable() {
        var low = BANK.up(6);
        for (int i = -6; i <= 4; i++) tread(low.east(i).up(Math.clamp(i - 1, 0, 2)));
        sight.recordObserved(low.up(2), Blocks.STONE.getDefaultState(), false);
        var entry = low.west(6);
        passage.walkedOutside(entry, 1);
        var rise = passage.leaveCover(paths, sight, null, low, 33, 0, course);
        assertEquals(low.east(3).up(2), rise.bestNode());
        sight.recordObserved(low.east(2).up(), Blocks.LAVA.getDefaultState(), false);
        passage.failed(rise.bestNode(), 36);
        assertEquals(entry, passage.leaveCover(paths, sight, null, low, 37, 0, course).bestNode());
        assertTrue(passage.leavingCover());
    }

    @Test void requireAnOpenUsableBankEvenAfterThePreviousLandingWasOutside() {
        var upper = BANK.west().up();
        tread(BANK);
        tread(upper);
        passage.walkedOutside(upper, 1);
        assertFalse(passage.openBank(BANK, 2, true, probe), "a narrow shaft needs a real side exit");
        tread(upper.north());
        assertTrue(passage.openBank(BANK, 3, true, probe));
        assertFalse(passage.openBank(BANK, 4, false, probe));
        assertFalse(passage.openBank(BANK, 200, true, probe));
        sight.recordObserved(BANK.south().down(), Blocks.WATER.getDefaultState(), false);
        assertTrue(passage.openBank(BANK, 201, true, probe), "the neighboring bank remains walkable");
        assertFalse(passage.openBank(BANK.down(6), 202, true, p -> p.getY() == 56
            ? ShoreExit.Cell.SOLID : ShoreExit.Cell.OPEN));
    }

    @Test void aTwoStepDescentWithAWalkableExitIsStillOutside() {
        var lip = BANK.east().up(2);
        tread(lip);
        tread(BANK);
        tread(BANK.north());
        tread(BANK.north().west());
        slopes();
        assertTrue(TerrainPassage.belowRim(BANK, probe));
        passage.walkedOutside(lip, 30);
        assertTrue(passage.openBank(BANK, 39, true, probe));
        assertFalse(passage.openBank(BANK, 39, false, probe));
    }

    @Test void keepTheReturnWhenTheForwardLandingIsFloodedOrItsRunoutIsUnseen() {
        var low = BANK.up(6);
        for (int i = -7; i <= 3; i++) tread(low.east(i).up(Math.max(0, i - 1)));
        sight.recordObserved(low.up(2), Blocks.STONE.getDefaultState(), false);
        var entry = low.west(7);
        passage.walkedOutside(entry, 1);
        assertEquals(entry, passage.leaveCover(paths, sight, null, low, 40, 0, course).bestNode());
        assertTrue(passage.leavingCover());
        passage.arrived(80);
        passage.walkedOutside(entry, 81);
        tread(low.east(4).up(2));
        sight.recordObserved(low.east(2).up(), Blocks.WATER.getDefaultState(), false);
        assertEquals(entry, passage.leaveCover(paths, sight, null, low, 120, 0, course).bestNode());
    }
}
