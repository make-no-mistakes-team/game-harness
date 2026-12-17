package io.gameharness.survival;

import java.util.HashMap;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class CoPilotTerrainTest {
    @BeforeAll static void boot() { VanillaTags.load(); }

    @Test
    void clearingRequiresANaturalObstructionAndNeverAWorkstationOrLiquid() {
        for (var material : java.util.List.of(Blocks.DIRT, Blocks.STONE, Blocks.OAK_LEAVES))
            assertTrue(CoPilotBlocks.naturalObstacle(material.getDefaultState()));
        for (var other : java.util.List.of(Blocks.CRAFTING_TABLE, Blocks.CHEST, Blocks.AIR, Blocks.WATER, Blocks.LAVA))
            assertFalse(CoPilotBlocks.naturalObstacle(other.getDefaultState()));
        assertFalse(CoPilotBlocks.naturalObstacle(null));
    }

    @Test
    void anOrdinaryStepDownRequiresObservedDryHeadroomAndARealSupportingCell() {
        var feet = new BlockPos(4, 70, 5);
        var next = feet.north();
        var observed = new HashMap<BlockPos, BlockState>();
        observed.put(next, Blocks.AIR.getDefaultState());
        observed.put(next.up(), Blocks.AIR.getDefaultState());
        observed.put(next.down(), Blocks.AIR.getDefaultState());
        var unknown = CoPilotTerrain.neighbor(observed::get, feet, Direction.NORTH, 180);
        assertEquals("unknown", unknown.get("terrain").getAsString());
        assertTrue(unknown.get("landingHeightDelta").isJsonNull());
        observed.put(next.down(2), Blocks.STONE.getDefaultState());
        var step = CoPilotTerrain.neighbor(observed::get, feet, Direction.NORTH, 180);
        assertEquals("one_block_down", step.get("terrain").getAsString());
        assertEquals(-1, step.get("landingHeightDelta").getAsInt());
        assertEquals(0, step.get("bearing").getAsDouble(), .001);
        observed.remove(next.up());
        assertEquals("unknown", CoPilotTerrain.neighbor(observed::get, feet, Direction.NORTH, 180).get("terrain").getAsString());
        observed.put(next.up(), Blocks.AIR.getDefaultState());
        observed.put(next.down(2), Blocks.LAVA.getDefaultState());
        var lava = CoPilotTerrain.neighbor(observed::get, feet, Direction.NORTH, 180);
        assertEquals("hazard_or_fluid", lava.get("terrain").getAsString());
        assertTrue(lava.get("landingHeightDelta").isJsonNull());
    }

    @Test
    void levelGroundAndOneBlockUpRemainGeometricFactsWithoutControlOrRecipeAdvice() {
        var feet = new BlockPos(0, 64, 0);
        var next = feet.west();
        var observed = new HashMap<BlockPos, BlockState>();
        observed.put(next, Blocks.AIR.getDefaultState());
        observed.put(next.up(), Blocks.AIR.getDefaultState());
        observed.put(next.down(), Blocks.STONE.getDefaultState());
        var level = CoPilotTerrain.neighbor(observed::get, feet, Direction.WEST, 0);
        assertEquals("level_ground", level.get("terrain").getAsString());
        assertEquals(90, level.get("bearing").getAsDouble(), .001);
        observed.put(next, Blocks.STONE.getDefaultState());
        observed.put(next.up(2), Blocks.AIR.getDefaultState());
        var up = CoPilotTerrain.neighbor(observed::get, feet, Direction.WEST, 0);
        assertEquals("one_block_up", up.get("terrain").getAsString());
        assertEquals(1, up.get("landingHeightDelta").getAsInt());
        assertFalse(up.has("safe")); assertFalse(up.has("allowed")); assertFalse(up.has("method"));
    }

    @Test
    void unknownCliffDepthDoesNotInventALanding() {
        var value = new SafeDescent.Overlook(BlockPos.ORIGIN, Direction.EAST, BlockPos.ORIGIN.east(),
            Integer.MIN_VALUE, 8, false, SafeDescent.LandingSurface.UNSEEN, false, false, 0, null, null, false);
        var out = CoPilotTerrain.overlook(value, 0).getAsJsonObject();
        assertEquals(8, out.get("depthEstimate").getAsInt());
        assertFalse(out.get("floorObserved").getAsBoolean());
        assertTrue(out.get("landingY").isJsonNull());
        assertTrue(out.get("observedShelf").isJsonNull());
        assertEquals(-90, out.get("bearing").getAsDouble(), .001);
        assertFalse(out.has("shouldDescend"));
        assertTrue(CoPilotTerrain.overlook(null, 0).isJsonNull());
    }
}
