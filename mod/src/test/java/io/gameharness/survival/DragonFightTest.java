package io.gameharness.survival;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class DragonFightTest {
    @Test
    void arrivingUnderAnUnreachableWaypointStopsHorizontalSteering() {
        Vec3d feet = new Vec3d(-24.4, 60, 39.5);
        assertTrue(DragonFight.wrongElevation(feet, new Vec3d(-24.5, 65, 39.5), 3));
        assertTrue(DragonFight.wrongElevation(feet, new Vec3d(-24.5, 55, 39.5), 3));
        assertFalse(DragonFight.wrongElevation(feet, feet.add(3, 5, 0), 3));
        assertFalse(DragonFight.wrongElevation(feet, feet.add(.1, 1, 0), 3));
    }

    @Test
    void aFlyingDragonDoesNotBlockLaterCrystalOrdersOrInterruptASwordOpening() {
        assertFalse(DragonFight.yieldHunt(500, false, false, false));
        assertFalse(DragonFight.yieldHunt(500, true, false, true));
        assertFalse(DragonFight.yieldHunt(365, false, true, true));
        assertTrue(DragonFight.yieldHunt(365, false, false, true));
        assertTrue(DragonFight.yieldHunt(401, false, true, true));
    }

    @Test
    void retreatAlwaysHasAStableHorizontalDirection() {
        Vec3d away = DragonFight.retreatVector(new Vec3d(4, 60, 2), new Vec3d(2, 60, 2), 0);
        assertEquals(new Vec3d(1, 0, 0), away);
        Vec3d overlapping = DragonFight.retreatVector(Vec3d.ZERO, Vec3d.ZERO, 90);
        assertEquals(1, overlapping.length(), 1e-8);
        assertEquals(0, overlapping.y);
        assertEquals(-1, overlapping.x, 1e-8);
    }

    @Test
    void healingDoesNotWasteApplesDuringRegeneration() {
        assertTrue(DragonFight.shouldEat(10, 20, false, 46));
        assertFalse(DragonFight.shouldEat(10, 20, true, 46));
        assertTrue(DragonFight.shouldEat(20, 12, false, 46));
        assertFalse(DragonFight.shouldEat(10, 20, false, 20));
        assertFalse(DragonFight.shouldEat(20, 20, false, 100));
    }

    @Test
    void unsupportedPlansCannotSilentlyBecomeArenaAttacks() {
        assertTrue(DragonFight.accepts(task(TaskRunner.TaskKind.HUNT_ENTITY, "ender_dragon", null)));
        assertTrue(DragonFight.accepts(task(TaskRunner.TaskKind.HUNT_ENTITY, "end_crystal", null)));
        assertFalse(DragonFight.accepts(task(TaskRunner.TaskKind.HUNT_ENTITY, "player", null)));
        assertFalse(DragonFight.accepts(task(TaskRunner.TaskKind.CAST_PORTAL, "shore", null)));
        assertFalse(DragonFight.accepts(task(TaskRunner.TaskKind.NAVIGATE, "position", null)));
        assertTrue(DragonFight.accepts(task(TaskRunner.TaskKind.NAVIGATE, "position", new BlockPos(2, 65, 3))));
    }

    private static TaskRunner.Task task(TaskRunner.TaskKind kind, String target, BlockPos pos) {
        return new TaskRunner.Task("test", kind, target, 1, pos, true, "model");
    }
}
