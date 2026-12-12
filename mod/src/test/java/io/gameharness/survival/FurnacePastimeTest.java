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
    void aSecureSingleTreadAllowsStationaryGesturesButNotAStep() {
        var seen = new HashMap<BlockPos, BlockState>();
        var feet = BlockPos.ORIGIN;
        seen.put(feet.down(), Blocks.STONE.getDefaultState());
        seen.put(feet, Blocks.AIR.getDefaultState());
        seen.put(feet.up(), Blocks.AIR.getDefaultState());
        assertTrue(FurnacePastime.secure(seen::get, feet, false));
        assertFalse(FurnacePastime.secure(seen::get, feet, true));

        seen.remove(feet.down());
        assertFalse(FurnacePastime.secure(seen::get, feet, false));
        for (var block : new Block[]{Blocks.AIR, Blocks.MAGMA_BLOCK, Blocks.POWDER_SNOW,
                Blocks.SAND, Blocks.ICE, Blocks.OAK_SLAB, Blocks.LAVA}) {
            seen.put(feet.down(), block.getDefaultState());
            assertFalse(FurnacePastime.secure(seen::get, feet, false), block.toString());
        }
        seen.put(feet.down(), Blocks.STONE.getDefaultState());
        for (var block : new Block[]{Blocks.WATER, Blocks.FIRE, Blocks.CAMPFIRE,
                Blocks.SWEET_BERRY_BUSH, Blocks.STONE_PRESSURE_PLATE, Blocks.TRIPWIRE}) {
            seen.put(feet, block.getDefaultState());
            assertFalse(FurnacePastime.secure(seen::get, feet, false), block.toString());
        }
        seen.put(feet, Blocks.AIR.getDefaultState());
        seen.put(feet.up(), Blocks.STONE.getDefaultState());
        assertFalse(FurnacePastime.secure(seen::get, feet, false));
    }

    @Test
    void aSlightlyInjuredMinerCanLookAroundWithoutSpendingHunger() {
        assertNull(FurnacePastime.reserveRejection(19.5f, 20, 14, 6, false));
        assertNotNull(FurnacePastime.reserveRejection(19.5f, 20, 20, 12, true));
        assertNotNull(FurnacePastime.reserveRejection(20, 20, 20, 6, true));
        assertNotNull(FurnacePastime.reserveRejection(8, 20, 14, 6, false));
        assertNotNull(FurnacePastime.reserveRejection(19.5f, 20, 5, 6, false));
        assertNotNull(FurnacePastime.reserveRejection(20, 20, 20, 0, false));
    }

    @Test
    void theSideStepNeedsTheWholeRunoutEvenWhenTheFurnaceIsReachable() {
        var seen = workshop();
        assertTrue(FurnacePastime.secure(seen::get, BlockPos.ORIGIN, true));
        var corner = BlockPos.ORIGIN.north().east();
        seen.remove(corner.down());
        assertFalse(FurnacePastime.secure(seen::get, BlockPos.ORIGIN, true));
        seen.put(corner.down(), Blocks.STONE.getDefaultState());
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
    void rejectedStepsGetAStationaryAlternativeButNeverDelayCollection() {
        var random = new SplittableRandom(111);
        var step = new Beat(Gesture.SIDESTEP, 0, 24, 1, 3);
        var choices = EnumSet.noneOf(Gesture.class);
        for (int i = 0; i < 50; i++) {
            var alternative = step.fallback(random, Gesture.GLANCE, 5, 190);
            assertNotNull(alternative);
            assertNotEquals(Gesture.SIDESTEP, alternative.gesture());
            assertNotEquals(Gesture.GLANCE, alternative.gesture());
            assertTrue(alternative.start() > 5 && alternative.end() <= 175);
            choices.add(alternative.gesture());
            assertNull(step.fallback(random, null, 170, 190));
            var next = alternative.fallback(random, null, alternative.start(), 900);
            assertTrue(next.start() > alternative.end(), "persistent danger must not produce per-tick retries");
        }
        assertTrue(choices.size() > 1);
    }

    @Test
    void longWaitsLeaveVariedGapsAndTheOccasionalThirdPersonBow() {
        var random = new SplittableRandom(712);
        int shortest = Integer.MAX_VALUE, longest = 0;
        boolean bow = false, standing = false;
        Gesture previous = null;
        for (int i = 0; i < 200; i++) {
            var beat = Beat.choose(random, previous, 100, 1000, true, "auto");
            assertNotNull(beat);
            assertNotEquals(previous, beat.gesture());
            previous = beat.gesture();
            shortest = Math.min(shortest, beat.start());
            longest = Math.max(longest, beat.start());
            if (beat.gesture() != Gesture.ADMIRE) continue;
            boolean dipped = false;
            for (int t = beat.start(); t < beat.end(); t++) {
                if (!beat.crouch(t)) continue;
                assertTrue(beat.front(t));
                dipped = true;
            }
            bow |= dipped;
            standing |= !dipped;
        }
        assertTrue(longest - shortest > 100);
        assertTrue(bow && standing);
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
            if (beat.gesture() == Gesture.ADMIRE) {
                assertTrue(presses <= 1);
            } else {
                assertEquals(beat.gesture() == Gesture.DOUBLE_DIP ? 2 : 0, presses);
            }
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
