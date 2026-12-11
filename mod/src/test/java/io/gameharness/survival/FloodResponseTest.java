package io.gameharness.survival;

import static io.gameharness.survival.FloodResponse.Cell.*;
import static io.gameharness.survival.FloodResponse.Action.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class FloodResponseTest {
    private final BlockPos feet = new BlockPos(-26, 41, -26);
    private final BlockPos roof = feet.up(2);
    private final Map<BlockPos, FloodResponse.Cell> seen = new HashMap<>();
    private final FloodResponse flood = new FloodResponse();

    private FloodResponse.Cell sight(BlockPos p) { return seen.getOrDefault(p, UNKNOWN); }

    private void shaft() {
        seen.put(feet, AIR);
        seen.put(feet.up(), AIR);
        seen.put(feet.down(), WALL);
        seen.put(roof, WATER);
        seen.put(feet.east().up(), WALL);
        seen.put(feet.west().up(), WALL);
        seen.put(feet.north().up(), WALL);
        seen.put(feet.south().up(), WALL);
        flood.advance(99);
        flood.observe(feet, false, null, -1, false, this::sight);
    }

    @Test void capsTheCutBeforeSwimmingAndWaitsForObservedDrainage() {
        shaft();
        flood.advance(105);
        assertEquals(SEAL, flood.observe(feet, false, roof, 100, false, this::sight));
        seen.put(feet.up(), WATER);
        flood.advance(106);
        assertEquals(SEAL, flood.observe(feet, true, roof, 100, false, this::sight));
        assertNull(flood.closeExit(feet, this::sight), "unseen air beyond water is not an exit");
        seen.put(roof, WALL);
        flood.advance(107);
        assertEquals(DRAIN, flood.observe(feet, true, roof, 100, false, this::sight));
        seen.put(feet.up(), AIR);
        flood.advance(112);
        assertEquals(NONE, flood.observe(feet, false, roof, 100, false, this::sight));
        assertTrue(flood.takePivot() >= 0);
        assertEquals(-1, flood.takePivot());
        assertTrue(flood.blocks(step(feet.up(), roof)), "never mine straight back through the plug");
        assertTrue(flood.blocks(step(feet.east().up(), roof.east())), "do not reopen the same aquifer next door");
        assertFalse(flood.blocks(step(feet.east(), feet.east().up())), "can still make a level lateral cut");
        flood.advance(700);
        assertFalse(flood.blocks(step(feet.up(), roof)));
    }

    @Test void capsObservedDownstreamCellWhenHighCutLeavesView() {
        shaft();
        flood.advance(110);
        assertEquals(SEAL, flood.observe(feet, true, roof.up(), 100, false, this::sight));
        assertEquals(roof, flood.breach());
        assertTrue(flood.protects(roof.up()));
        flood.stopSealing();
        assertEquals(NONE, flood.observe(feet, true, roof.up(), 100, false, this::sight));
        assertTrue(flood.near(feet));
        flood.observe(feet, true, roof.up(), 100, true, this::sight);
        assertFalse(flood.near(feet), "a later intentional waterfall still owns the body");
    }

    @Test void sideBreachPivotsToDryPassageAndDoesNotRearmFromOneBreak() {
        shaft();
        seen.put(roof, WALL);
        BlockPos breach = feet.east().up();
        seen.put(breach, WATER);
        seen.put(feet.west(), AIR);
        seen.put(feet.west().up(), AIR);
        seen.put(feet.west().down(), WALL);
        flood.advance(101);
        assertEquals(SEAL, flood.observe(feet, true, breach, 100, false, this::sight));
        assertEquals(feet.west(), flood.closeExit(feet, this::sight));
        assertEquals(2, flood.takePivot()); // west in TaskRunner's branch order
        assertTrue(flood.blocks(step(feet.east(), breach)));
        assertFalse(flood.blocks(step(feet.west(), feet.west().up())));
        flood.advance(149);
        assertEquals(NONE, flood.observe(feet, true, breach, 100, false, this::sight));
        assertEquals(-1, flood.takePivot());
        flood.reset();
        assertFalse(flood.protects(breach));
    }

    @Test void onlySwimsIntoAnInletWithAContinuousShortWitnessedExit() {
        shaft();
        seen.put(feet.up(), WATER);
        seen.put(roof.up(2), AIR);
        assertNull(flood.closeExit(feet, this::sight));
        seen.put(roof.up(), WATER);
        assertEquals(feet.up(), flood.closeExit(feet, this::sight));
        seen.put(roof.up(), WALL);
        assertNull(flood.closeExit(feet, this::sight));
        seen.put(roof.up(), WATER);
        seen.put(roof.up(2), WATER);
        seen.put(roof.up(3), WATER);
        seen.put(roof.up(4), AIR);
        assertNull(flood.closeExit(feet, this::sight));
        seen.put(feet.east(), AIR);
        seen.put(feet.east().up(), AIR);
        assertNull(flood.closeExit(feet, this::sight), "a dry shaft with no witnessed tread is not safe");
    }

    @Test void excludesOpenWaterStaleCutsIntentionalWaterAndPreexistingSubmersion() {
        shaft();
        flood.advance(105);
        assertEquals(NONE, flood.observe(feet, true, roof, 100, true, this::sight));
        assertEquals(NONE, flood.observe(feet, true, roof, 100, false, this::sight));
        flood.advance(150);
        assertEquals(NONE, flood.observe(feet, true, roof, 100, false, this::sight));
        assertEquals(NONE, flood.observe(feet, true, roof, 149, false, this::sight));
        seen.clear();
        seen.put(roof, WATER);
        assertEquals(NONE, flood.observe(feet, false, roof, 150, false, this::sight));
        assertEquals(-1, flood.takePivot());
    }

    private Pathfinder.Step step(BlockPos to, BlockPos cut) {
        return new Pathfinder.Step(feet, to, Pathfinder.MoveKind.DIG_WALK, List.of(cut), List.of(), 10);
    }
}
