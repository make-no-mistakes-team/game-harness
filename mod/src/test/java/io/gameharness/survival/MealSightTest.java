package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Blocks;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class MealSightTest {
    @Test void turnJustPastTheFurnaceAndHoldStillForTheBite() {
        Vec3d eye = new Vec3d(0, 1.62, 0);
        // The player stands half a block from the near face.
        var furnace = new Box(-1.5, 0, -.7, -.5, 1, .3);
        MealSight.Probe clear = (yaw, pitch) ->
            furnace.raycast(eye, eye.add(Vec3d.fromPolar(pitch, yaw).multiply(4.5))).isEmpty();
        for (int frames : new int[]{1, 2, 3, 6}) {
            float yaw = 1182.2f, pitch = 56.4f;
            assertFalse(clear.clear(yaw, pitch));
            var camera = new CameraMotion();
            camera.observe(Vec3d.ZERO, yaw - 214);
            var meal = new MealSight();
            double travel = 0;
            boolean began = false;
            for (int tick = 0; tick < 16; tick++) {
                boolean ready = clear.clear(yaw, pitch);
                var step = meal.check(tick, yaw, pitch, false, ready, clear);
                if (step == MealSight.Step.READY) {
                    assertTrue(ready);
                    camera.stop();
                    began = true;
                    break;
                }
                assertEquals(MealSight.Step.LOOK, step);
                var aim = meal.aim();
                assertTrue(clear.clear(aim.yaw(), aim.pitch()));
                camera.aim(yaw, pitch, aim.yaw(), aim.pitch(), Motor.LookMode.NORMAL, false, tick, 0x896a);
                for (int i = 0; i < frames; i++) {
                    camera.step(camera.yawError(yaw, aim.yaw()), aim.pitch() - pitch, .05 / frames);
                    yaw += (float) camera.yawStep;
                    pitch += (float) camera.pitchStep;
                    travel += Math.hypot(camera.yawStep, camera.pitchStep);
                }
            }
            assertTrue(began && travel < 30, "movement before the first bite: " + travel);
            assertNull(meal.aim());
            assertFalse(camera.active);
        }
    }

    @Test void bothTheCurrentRayAndRenderedCrosshairMustBeClear() {
        var meal = new MealSight();
        assertEquals(MealSight.Step.WAIT, meal.check(1, 0, 40, true, true, (y, p) -> true));
        assertEquals(MealSight.Step.WAIT, meal.check(2, 0, 40, false, false, (y, p) -> true));
        assertEquals(MealSight.Step.LOOK, meal.check(3, 0, 40, false, true, (y, p) -> p < 35));
        var first = meal.aim();
        assertEquals(MealSight.Step.LOOK, meal.check(4, 0, 38, false, false, (y, p) -> p < 35));
        assertEquals(first, meal.aim());
        assertEquals(MealSight.Step.LOOK, meal.check(5, 0, 38, false, false, (y, p) -> y > 5));
        assertTrue(meal.aim().yaw() > 5, "a newly obstructed view must be abandoned");
        assertEquals(MealSight.Step.RETRY, meal.check(6, 0, 38, false, false, (y, p) -> false));
        assertEquals(MealSight.Step.READY, meal.check(30, 0, 38, false, true, (y, p) -> true));
        for (int i = 0; i < 24; i++)
            assertEquals(MealSight.Step.WAIT, meal.check(31 + i, 0, 42, false, false, (y, p) -> true));
        assertEquals(MealSight.Step.RETRY, meal.check(55, 0, 42, false, false, (y, p) -> true));
    }

    @Test void unknownAndInteractiveHitsCannotStartUse() {
        VanillaTags.load();
        var hit = new BlockHitResult(Vec3d.ZERO, Direction.UP, BlockPos.ORIGIN, false);
        assertFalse(MealSight.clearHit(null, pos -> null));
        assertFalse(MealSight.clearHit(hit, pos -> null));
        for (var block : new net.minecraft.block.Block[]{Blocks.FURNACE, Blocks.CRAFTING_TABLE, Blocks.OAK_DOOR,
                Blocks.CHEST, Blocks.COMPOSTER, Blocks.FARMLAND}) {
            assertFalse(MealSight.clearHit(hit, pos -> block.getDefaultState()));
        }
        assertTrue(MealSight.clearHit(hit, pos -> Blocks.STONE.getDefaultState()));
        assertTrue(MealSight.clearHit(BlockHitResult.createMissed(Vec3d.ZERO, Direction.UP, BlockPos.ORIGIN),
            pos -> Blocks.FURNACE.getDefaultState()));
    }
}
