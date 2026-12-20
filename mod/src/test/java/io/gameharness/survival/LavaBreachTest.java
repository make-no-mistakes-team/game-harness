package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FluidBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class LavaBreachTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private final BlockPos feet = new BlockPos(-3, 10, 7);
    private final Vec3d center = Vec3d.ofBottomCenter(feet);
    private final BlockState stone = Blocks.STONE.getDefaultState();
    private final BlockState air = Blocks.AIR.getDefaultState();
    private final BlockState falling = Blocks.LAVA.getDefaultState().with(FluidBlock.LEVEL, 8);
    private final Map<BlockPos, BlockState> seen = new HashMap<>();
    private final LavaBreach.Sight sight = new LavaBreach.Sight(feet, seen::get, seen::get);
    private final LavaBreach breach = new LavaBreach();

    private void tread(BlockPos step) {
        seen.put(step.down(), stone);
        seen.put(step, air);
        seen.put(step.up(), air);
    }

    private BlockPos danger() { return LavaBreach.threat(feet, seen::get, false); }

    @Test void descendingFlowAboveAnOpenPassageCausesRetreatBeforeContact() {
        tread(feet);
        tread(feet.west().down());
        seen.put(feet.west().up(), air); // room for the head while still on the upper tread
        seen.put(feet.up(2), air);
        seen.put(feet.up(3), air);
        assertNull(breach.escape(center, true, seen::get, false));
        seen.put(feet.up(4), falling);
        var escape = breach.escape(center, true, seen::get, false);
        assertEquals(feet.up(4), escape.hazard());
        assertEquals(feet.west().down(), escape.step());
        seen.put(feet.up(3), falling);
        assertEquals(escape.step(), breach.escape(center.add(-.54, 0, 0), true, seen::get, false).step());
        seen.put(feet.up(3), stone);
        assertEquals(escape.step(), breach.escape(center.add(-.85, -.6, 0), false, seen::get, false).step());
        assertNull(breach.escape(Vec3d.ofBottomCenter(escape.step()), true, seen::get, false),
            "resume only after reaching clear supported ground");
    }

    @Test void aLostTreadOrObstructedHeadroomForcesALiveSideStep() {
        tread(feet);
        BlockPos side = feet.north();
        BlockPos stair = feet.west().down();
        tread(stair);
        seen.put(stair.up(2), air);
        seen.put(feet.up(2), falling);
        assertEquals(stair, breach.escape(center, true, seen::get, false).step());
        seen.remove(stair.down());
        assertNull(breach.escape(center, true, seen::get, false).step(), "no unseen landing");
        seen.put(stair.down(), stone);
        seen.put(stair.up(2), stone);
        assertNull(breach.escape(center, true, seen::get, false).step(), "cannot enter under a low lip");
        tread(side);
        assertEquals(side, breach.escape(center, true, seen::get, false).step());
        seen.put(side.up(2), falling);
        assertNull(breach.escape(center, true, seen::get, false).step());
        seen.put(feet.up(2), stone);
        assertEquals(side.up(2), danger(), "the second inlet still reaches the player's feet");
        seen.put(side.up(2), stone);
        assertNull(breach.escape(center, true, seen::get, false));
    }

    @Test void sideFlowCanFallToASillEvenWhenThePlayerHasARoof() {
        tread(feet);
        tread(feet.east());
        tread(feet.west());
        seen.put(feet.up(2), stone);
        seen.put(feet.east().up(2), falling);
        assertEquals(feet.east().up(2), danger());
        assertEquals(feet.west(), breach.escape(center, true, seen::get, false).step());
        seen.put(feet.east().up(), stone);
        assertNull(danger(), "the roof and intact side cap contain the flow");
        seen.put(feet.east().up(), air);
        seen.put(feet.east().down(), air);
        assertNull(danger(), "a shaft draining below the bank cannot spread from a sill");
    }

    @Test void aPhysicallyBlockedExitGetsReplacedEvenIfTheBlocksLookDry() {
        tread(feet);
        tread(feet.north());
        tread(feet.south());
        seen.put(feet.up(2), falling);
        BlockPos first = breach.escape(center, true, seen::get, false).step();
        assertNotNull(first);
        BlockPos next = first;
        for (int tick = 0; tick < 12 && first.equals(next); tick++) {
            next = breach.escape(center, true, seen::get, false).step();
        }
        assertEquals(first.equals(feet.north()) ? feet.south() : feet.north(), next);
    }

    @Test void closedCeilingsContainedWaterAndBelowBankPortalWorkRemainAvailable() {
        tread(feet);
        seen.put(feet.up(2), stone);
        seen.put(feet.up(3), falling);
        assertNull(danger());
        assertTrue(LavaBreach.exposes(feet, feet.up(2), feet.down(), sight, false, false), "keep the cap");
        seen.put(feet.east(), Blocks.WATER.getDefaultState());
        seen.put(feet.east().up(), falling);
        seen.put(feet.east().down(), stone);
        seen.put(feet.east(2).down(), Blocks.LAVA.getDefaultState());
        assertNull(danger());
        assertFalse(LavaBreach.exposes(feet, feet.east().down(), feet.down(), sight, false, false),
            "wet portal trench below the stance");
        assertTrue(LavaBreach.exposes(feet, feet.east().down(), feet.east().down(), sight, false, false),
            "a trench under the trailing foot is not a safe cut");
        assertTrue(LavaBreach.exposes(feet, feet.east().down(), feet.down(), sight, true, false),
            "ordinary dry tunnel cut would open water");
        assertFalse(LavaBreach.exposes(feet, feet.west(), feet.down(), sight, false, false));
    }

    @Test void weakLevelFlowHasDifferentHorizontalReachInUltrawarmTerrain() {
        tread(feet);
        tread(feet.east());
        seen.put(feet.east(), Blocks.LAVA.getDefaultState().with(FluidBlock.LEVEL, 6));
        assertNull(danger());
        assertEquals(feet.east(), LavaBreach.threat(feet, seen::get, true));
    }

    @Test void aShallowWaterSourceDoesNotProtectTheHeadFromFallingLava() {
        tread(feet);
        seen.put(feet, Blocks.WATER.getDefaultState());
        seen.put(feet.up(2), falling);
        assertEquals(feet.up(2), danger());
        seen.put(feet.up(), Blocks.WATER.getDefaultState());
        assertNull(danger());
    }
}
