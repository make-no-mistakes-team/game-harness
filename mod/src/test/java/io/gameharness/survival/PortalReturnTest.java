package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class PortalReturnTest {
    private final BlockPos dock = new BlockPos(0, -53, 0);
    private final PortalWorksite work = new PortalWorksite(
        new PortalCaster.ShoreSite(dock.add(-2, -1, -1), Direction.EAST, Direction.SOUTH),
        PortalWorksite.Method.MOLD, List.of(), List.of(), 10);
    private final Perception sight = new Perception(null, false);
    private final Map<BlockPos, BlockState> live = new HashMap<>();
    private final BlockPos lower = dock.east(4);
    private final BlockPos upper = lower.east().up();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void see(BlockPos pos, Block block) {
        sight.recordObserved(pos, block.getDefaultState(), false);
        live.put(pos, block.getDefaultState());
    }

    private void flow(BlockPos pos) {
        var lava = Blocks.LAVA.getDefaultState().with(FluidBlock.LEVEL, 4);
        sight.recordObserved(pos, lava, false);
        live.put(pos, lava);
    }

    private void tread(BlockPos feet) {
        see(feet.down(), Blocks.STONE);
        for (int i = 0; i <= 2; i++) see(feet.up(i), Blocks.AIR);
    }

    private void bank() {
        assertEquals(dock, work.dock());
        for (int i = 0; i <= 4; i++) tread(dock.east(i));
        for (int i = 5; i <= 17; i++) tread(dock.east(i).up());
        see(lower.north(), Blocks.STONE);
        see(lower.north().up(), Blocks.STONE);
        flow(lower.south());
        for (int i = 7; i <= 17; i++) {
            var source = dock.east(i).south();
            see(source, Blocks.LAVA);
            see(source.up(), Blocks.AIR);
            see(source.up(2), Blocks.AIR);
        }
    }

    private PortalSupply survey() {
        return PortalSupply.from(work, PortalCaster.observedProbe(sight), sight.observedLava(), Set.of(), Set.of());
    }

    private Pathfinder.Plan route(BlockPos from, BlockPos to) {
        return new Pathfinder().search(sight, null, from, PortalWorksite.dryApproach(sight, to),
            new Pathfinder.Options(false, false, false, false, false, true, 1, 0));
    }

    @Test void elevenSourcesAboveAOneWayStepCannotFundAMold() {
        bank();
        assertEquals(11, sight.observedLava().stream().filter(PortalCaster.observedProbe(sight)::isStillLava).count());
        assertTrue(route(dock, upper).complete());
        assertFalse(route(upper, dock).complete());
        var supply = survey();
        assertFalse(supply.returnPaths().containsKey(upper));
        assertEquals(10, supply.missing(10, false));
        assertNull(supply.next(dock, false));
    }

    private void detour() {
        tread(lower.west().north());
        tread(lower.west().north(2));
        tread(lower.north(2));
        tread(upper.north(2));
        tread(upper.north());
    }

    private boolean canReturn(PortalSupply supply, BlockPos stand) {
        return supply.canReturn(work, stand, PortalCaster.observedProbe(sight), p -> {
            assertNotNull(sight.getObserved(p), "checking unseen terrain at " + p);
            return live.get(p);
        });
    }

    @Test void longerReturnCanUseADifferentStepAndLosesCreditWhenItsFootingChanges() {
        bank();
        detour();
        assertTrue(route(upper, dock).complete());
        var supply = survey();
        assertEquals(11, supply.total());
        assertTrue(supply.roundTrip(upper));
        assertEquals(5, supply.outward().get(upper).distance());
        assertEquals(9, supply.returnPaths().get(upper).distance());
        var rim = supply.next(dock, false).stand();
        assertTrue(canReturn(supply, rim));
        assertEquals(2 * supply.outward().get(rim).distance() + 4, supply.tripsCost(1));

        var floor = lower.north(2).down();
        live.put(floor, Blocks.AIR.getDefaultState());
        assertFalse(canReturn(supply, rim));
        see(floor, Blocks.AIR);
        var revised = survey();
        assertTrue(revised.outward().containsKey(rim));
        assertFalse(revised.roundTrip(rim));
        assertFalse(canReturn(revised, rim));
        assertEquals(0, revised.total());
    }

    @Test void exposedDescentNeedsAWitnessedSecondLaneThatStillExists() {
        bank();
        tread(lower.north());
        tread(lower.north().west());
        var supply = survey();
        assertEquals(11, supply.total());
        assertTrue(route(upper, dock).complete());
        assertEquals(5, supply.returnPaths().get(upper).distance());
        assertTrue(canReturn(supply, upper));
        live.put(lower.north().west().down(), Blocks.LAVA.getDefaultState());
        assertFalse(canReturn(supply, upper));
    }

    @Test void constructionCannotBeTheRunoutOfTheOnlyDescent() {
        bank();
        var lip = dock.east(2);
        tread(lip.east().up());
        tread(lip.east(2).up());
        tread(lip.north());
        tread(lip.north().west());
        flow(lip.south());

        assertTrue(route(upper, dock).complete());
        assertTrue(PortalSupply.reserved(work).contains(lip.north().west()));
        var supply = survey();
        assertTrue(supply.outward().containsKey(upper));
        assertFalse(supply.roundTrip(upper));
        assertFalse(canReturn(supply, upper));
    }

    @Test void newObservationCanRerouteTheSameRimBeforeTheScoop() {
        bank();
        detour();
        tread(lower.north());
        var first = survey();
        assertEquals(5, first.returnPaths().get(upper).distance());
        assertTrue(canReturn(first, upper));

        see(lower.north(), Blocks.STONE);
        see(lower.north().up(), Blocks.STONE);
        assertFalse(canReturn(first, upper));
        var revised = survey();
        assertEquals(9, revised.returnPaths().get(upper).distance());
        assertTrue(canReturn(revised, upper));
        assertEquals(11, revised.total());
    }
}
