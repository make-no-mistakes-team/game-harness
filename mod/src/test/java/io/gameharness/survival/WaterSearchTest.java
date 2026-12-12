package io.gameharness.survival;

import java.util.Map;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class WaterSearchTest {
    @BeforeAll
    static void bootstrapBlocks() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    @Test
    void anOccludedSourceBeatsFlowAndASecondStanceBeatsAbandoningTheCave() {
        BlockPos feet = new BlockPos(77, -43, -138);
        BlockPos source = feet.south(12).up(2);
        var known = Map.of(feet.east(), Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 4),
            source, Blocks.WATER.getDefaultState());
        var search = new WaterSearch();
        assertEquals(source, search.choose(feet, null, known.keySet(), known::get));
        var blindBank = source.west(2);
        assertTrue(search.stance(source, blindBank, p -> true).isSatisfied(blindBank.getX(), blindBank.getY(), blindBank.getZ()));
        assertTrue(search.changeBank(blindBank));
        var next = search.stance(source, blindBank, p -> true);
        assertFalse(next.isSatisfied(blindBank.getX(), blindBank.getY(), blindBank.getZ()));
        assertTrue(next.isSatisfied(source.getX() + 1, source.getY(), source.getZ()));
        search.reject(source);
        assertEquals(feet.east(), search.choose(feet, null, known.keySet(), known::get));
        assertFalse(WaterSearch.source(known.get(feet.east())));
    }

    @Test
    void ownPourRemainsALandmarkWhenOnlyDownstreamFlowIsInView() {
        BlockPos feet = new BlockPos(75, -37, -140);
        BlockPos pour = feet.south(12);
        var known = Map.of(feet.east(), Blocks.WATER.getDefaultState().with(FluidBlock.LEVEL, 3));
        var search = new WaterSearch();
        assertEquals(pour, search.choose(feet, pour, known.keySet(), known::get));
        search.reject(pour);
        assertEquals(feet.east(), search.choose(feet, pour, known.keySet(), known::get));
        search.reject(feet.east());
        assertNull(search.choose(feet, pour, known.keySet(), known::get));
        assertTrue(search.exhausted());
    }
}
