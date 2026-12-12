package io.gameharness.survival;

import io.gameharness.survival.FurnacePastime.Beat;
import io.gameharness.survival.FurnacePastime.Gesture;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.SplittableRandom;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class FurnacePastimeTest {
    @BeforeAll
    static void bootstrap() {
        VanillaTags.load();
    }

    @Test
    void anUnseenCornerOrANewHazardVetoesEvenAStationaryPose() {
        var seen = workshop();
        var corner = BlockPos.ORIGIN.north().east();
        assertTrue(FurnacePastime.secure(seen::get, BlockPos.ORIGIN, false));
        seen.remove(corner.down());
        assertFalse(FurnacePastime.secure(seen::get, BlockPos.ORIGIN, false));
        for (var block : new Block[]{Blocks.AIR, Blocks.MAGMA_BLOCK, Blocks.POWDER_SNOW,
                Blocks.SAND, Blocks.ICE, Blocks.OAK_SLAB, Blocks.LAVA}) {
            seen.put(corner.down(), block.getDefaultState());
            assertFalse(FurnacePastime.secure(seen::get, BlockPos.ORIGIN, false), block.toString());
        }
        seen.put(corner.down(), Blocks.STONE.getDefaultState());
        for (var block : new Block[]{Blocks.WATER, Blocks.FIRE, Blocks.CAMPFIRE,
                Blocks.SWEET_BERRY_BUSH, Blocks.STONE_PRESSURE_PLATE, Blocks.TRIPWIRE}) {
            seen.put(corner, block.getDefaultState());
            assertFalse(FurnacePastime.secure(seen::get, BlockPos.ORIGIN, false), block.toString());
        }
    }

    @Test
    void theSideStepNeedsTheWholeRunoutEvenWhenTheFurnaceIsReachable() {
        var seen = workshop();
        assertTrue(FurnacePastime.secure(seen::get, BlockPos.ORIGIN, true));
        seen.put(BlockPos.ORIGIN.west(), Blocks.FURNACE.getDefaultState());
        assertTrue(FurnacePastime.secure(seen::get, BlockPos.ORIGIN, false));
        assertFalse(FurnacePastime.secure(seen::get, BlockPos.ORIGIN, true));
        Vec3d center = Vec3d.ofBottomCenter(BlockPos.ORIGIN);
        assertTrue(FurnacePastime.canStep(20, center, center, BlockPos.ORIGIN.north(2)));
        assertFalse(FurnacePastime.canStep(19, center, center, BlockPos.ORIGIN.north(2)));
        assertFalse(FurnacePastime.canStep(20, center, center, BlockPos.ORIGIN.north(3)));
        assertFalse(FurnacePastime.canStep(20, center, center.add(.62, 0, 0), BlockPos.ORIGIN.north(2)));
        assertFalse(FurnacePastime.canStep(20, center, center.add(0, -.2, 0), BlockPos.ORIGIN.north(2)));
    }

    @Test
    void genuineWaitsCanStayStillAndNeverBookAnActionThroughCollectionTime() {
        var random = new SplittableRandom(108);
        Gesture previous = null;
        var seen = EnumSet.noneOf(Gesture.class);
        int still = 0;
        for (int i = 0; i < 250; i++) {
            assertNull(Beat.choose(random, previous, 100, 120, false, "auto"));
            Beat beat = Beat.choose(random, previous, 100, 235, false, "auto");
            if (beat == null) {
                still++;
                continue;
            }
            assertNotEquals(previous, beat.gesture());
            assertTrue(beat.start() > 100 && beat.end() <= 235 - 15);
            assertFalse(beat.front(beat.end() - 1));
            assertFalse(beat.crouch(beat.end() - 1));
            assertEquals(0, beat.strafe(beat.end() - 1));
            previous = beat.gesture();
            seen.add(previous);
        }
        assertEquals(EnumSet.allOf(Gesture.class), seen);
        assertTrue(still > 0);
    }

    @Test
    void preferencesCanOptOutButCannotForceAGestureIntoAClosingWindow() {
        var random = new SplittableRandom(31);
        for (var style : new String[]{"inspect", "admire", "playful"}) {
            for (int i = 0; i < 50; i++) {
                assertNull(Beat.choose(random, null, 0, 500, false, "still"));
                assertNull(Beat.choose(random, null, 0, 43, false, style));
                assertNull(Beat.choose(random, null, 0, 140, true, style));
            }
        }
    }

    @Test
    void theDoubleDipReleasesBetweenPressesAndWalkingReturnsWithoutAThirdPersonStep() {
        var random = new SplittableRandom(84);
        for (int i = 0; i < 120; i++) {
            Beat beat = Beat.choose(random, null, 20, 200, false, "auto");
            if (beat == null) continue;
            int presses = 0, steps = 0, net = 0, front = 0;
            for (int t = beat.start(); t < beat.end(); t++) {
                if (beat.crouch(t) && !beat.crouch(t - 1)) presses++;
                if (beat.front(t)) front++;
                if (beat.strafe(t) != 0) {
                    assertFalse(beat.front(t) || beat.crouch(t));
                    steps++;
                    net += beat.strafe(t);
                }
            }
            assertEquals(beat.gesture() == Gesture.DOUBLE_DIP ? 2 : 0, presses);
            assertEquals(beat.gesture() == Gesture.ADMIRE, front > 0);
            assertEquals(beat.gesture() == Gesture.SIDESTEP ? 4 : 0, steps);
            assertEquals(0, net);
        }
    }

    private static Map<BlockPos, BlockState> workshop() {
        var seen = new HashMap<BlockPos, BlockState>();
        for (var pos : BlockPos.iterate(-1, -1, -1, 1, 2, 1)) {
            seen.put(pos.toImmutable(), (pos.getY() < 0 ? Blocks.STONE : Blocks.AIR).getDefaultState());
        }
        return seen;
    }
}
