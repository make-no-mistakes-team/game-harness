package io.gameharness.survival;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class DragonFightTest {
    @Test void visibleCrystalThroughAnOpeningGetsAFullDrawBeforeAnotherClimb() {
        assertFalse(DragonFight.needsTower(true, false, false, false));
        assertFalse(DragonFight.needsTower(true, false, true, true));
        assertTrue(DragonFight.needsTower(true, false, false, true));
        assertTrue(DragonFight.needsTower(true, true, false, false));
        assertTrue(DragonFight.needsTower(false, false, false, false));
    }

    private static StrategistBridge.IncomingPlan plan(List<TaskRunner.Task> tasks) {
        return new StrategistBridge.IncomingPlan("p", 55, 2, "minecraft:the_end", 3, Set.of(),
            "", false, null, "", null, "", false, tasks, List.of(), "");
    }

    @Test void decisionsBelongToTheirObservedArenaLifeAndVisitOnly() {
        var hunt = task(TaskRunner.TaskKind.HUNT_ENTITY, "end_crystal", null);
        var valid = plan(List.of(hunt));
        assertEquals("", DragonFight.refusal(valid, 2, 3, 60));
        assertFalse(DragonFight.refusal(valid, 3, 3, 60).isEmpty());
        assertFalse(DragonFight.refusal(valid, 2, 4, 60).isEmpty());
        assertFalse(DragonFight.refusal(valid, 2, 3, 54).isEmpty());
        var conditional = new TaskRunner.Task("p-2", hunt.kind(), hunt.target(), 1, null, true, "model", hunt.id());
        assertFalse(DragonFight.refusal(plan(List.of(hunt, conditional)), 2, 3, 60).isEmpty());
        var retained = DragonFight.retain(conditional, hunt);
        assertEquals("p-2", retained.id());
        assertEquals(hunt.id(), retained.workId());
    }

    @Test void aFullQueueDeclinesEveryAdditionalOrderWithoutDisplacingAnyExistingTask() {
        var fight = new DragonFight(null, null, null, null, null, null);
        for (int i = 0; i < 10; i++) {
            var next = new TaskRunner.Task("order-" + i, TaskRunner.TaskKind.EXPLORE, "scan", 1, null, true, "model");
            assertTrue(fight.admit(plan(List.of(next)), 2, 3, 60).accepted());
        }
        var original = fight.queuedTasks();
        var extra = task(TaskRunner.TaskKind.HUNT_ENTITY, "ender_dragon", null);
        var decision = fight.admit(plan(List.of(extra)), 2, 3, 60);
        assertFalse(decision.accepted());
        assertEquals(extra.id(), decision.dispositions().getFirst().id());
        assertEquals(original, fight.queuedTasks());
    }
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
        assertTrue(DragonFight.mayEat(false, 12));
        assertTrue(DragonFight.shouldEat(6.7f, 16, false, 200));
        assertFalse(DragonFight.mayEat(true, 200));
        assertFalse(DragonFight.mayEat(false, 5));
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
