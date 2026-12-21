package io.gameharness.survival;

import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class DragonSightTest {
    @Test
    void breathAvoidanceSurvivesATurnAwayButExpiresWithoutUnseenUpdates() {
        var memory = new DragonSight.BreathMemory();
        var area = new DragonSight.Breath(new Vec3d(3, 70, 5), 4.5);
        memory.note(31, area, 100);
        memory.expire(130);
        assertEquals(java.util.List.of(area), memory.areas());
        assertTrue(memory.areas().getFirst().near(new Vec3d(6, 70, 5)));
        memory.expire(131);
        assertTrue(memory.areas().isEmpty());
    }

    @Test
    void breathUpdatesReplaceTheSameEntityAndResetDropsAllMemories() {
        var memory = new DragonSight.BreathMemory();
        var first = new DragonSight.Breath(new Vec3d(3, 70, 5), 4.5);
        var current = new DragonSight.Breath(new Vec3d(4, 70, 5), 5);
        memory.note(31, first, 100);
        memory.note(31, current, 110);
        memory.expire(140);
        assertEquals(java.util.List.of(current), memory.areas());
        memory.clear();
        assertTrue(memory.areas().isEmpty());
        memory.note(31, current, 110);
        memory.expire(109);
        assertTrue(memory.areas().isEmpty());
    }

    @Test
    void breathMemoryIsBoundedAndUsesVerticalAsWellAsHorizontalDistance() {
        var memory = new DragonSight.BreathMemory();
        for (int id = 0; id < 40; id++) memory.note(id, new DragonSight.Breath(new Vec3d(id, 70, 5), 4.5), 100);
        assertEquals(16, memory.areas().size());
        assertEquals(24, memory.areas().getFirst().center().x);
        assertFalse(memory.areas().getFirst().near(new Vec3d(24, 73, 5)));
        assertFalse(memory.areas().getFirst().near(new Vec3d(29, 70, 5)));
    }

    @Test
    void arenaRangeIsCappedIndependentlyOfRenderingAndRespectsSmallerViews() {
        assertEquals(40, DragonSight.sightRange(6));
        assertEquals(40, DragonSight.sightRange(32));
        assertEquals(32, DragonSight.sightRange(2));
    }

    @Test
    void bothTheObservedEntityAndItsAimPointMustBeWithinFortyBlocks() {
        double range = DragonSight.sightRange(6);
        Vec3d eye = new Vec3d(0, 64, 0), forward = new Vec3d(0, 0, 1);
        assertTrue(DragonSight.inRange(eye, eye.add(0, 24, 32), range));
        assertFalse(DragonSight.inRange(eye, eye.add(0, 24.01, 32), range));
        // The near part of a large dragon can be close, but its position is still out of range.
        assertFalse(DragonSight.inRange(eye, eye.add(0, 0, 43), range));
        assertNotNull(DragonSight.visiblePoint(eye, forward, new Box(-1, 63, 38, 1, 65, 40), range, p -> true));
        assertNull(DragonSight.visiblePoint(eye, forward, new Box(-1, 63, 40.1, 1, 65, 42), range,
                p -> fail("Out-of-range points should not need a raycast")));
    }

    @Test
    void measuredVelocityStopsImmediatelyAndNeverBridgesMissingFrames() {
        var moving = new DragonSight.Seen(new Vec3d(20, 90, 30), new Vec3d(.5, 0, 0), 50);
        assertEquals(Vec3d.ZERO, DragonSight.observedVelocity(moving, moving.position(), 51));
        assertEquals(Vec3d.ZERO, DragonSight.observedVelocity(moving, moving.position().add(1, 0, 0), 55));
        assertEquals(Vec3d.ZERO, DragonSight.observedVelocity(moving, moving.position().add(40, 0, 0), 51));
        assertEquals(.5, DragonSight.observedVelocity(moving, moving.position().add(.5, 0, 0), 51).x, .00001);
        assertEquals(Vec3d.ZERO, DragonSight.observedVelocity(null, moving.position(), 51));
    }

    @Test
    void rememberedPositionsExpireAndNeverExtrapolateUnseenMovement() {
        Vec3d lastSeen = new Vec3d(20, 90, 30);
        var memory = new DragonSight.Seen(lastSeen, new Vec3d(2, 0, 0), 50);
        assertTrue(memory.fresh(150, 100));
        assertFalse(memory.fresh(151, 100));
        assertFalse(memory.fresh(49, 100));
        assertSame(lastSeen, memory.position());
    }

    @Test
    void visibilityNeedsRangeForwardGazeAndAnUnobstructedRay() {
        var ahead = new Box(-1, -1, 39, 1, 1, 41);
        Vec3d forward = new Vec3d(0, 0, 1);
        assertNotNull(DragonSight.visiblePoint(Vec3d.ZERO, forward, ahead, 60, point -> true));
        assertNull(DragonSight.visiblePoint(Vec3d.ZERO, forward, ahead, 20, point -> true));
        assertNull(DragonSight.visiblePoint(Vec3d.ZERO, forward.negate(), ahead, 60, point -> true));
        assertNull(DragonSight.visiblePoint(Vec3d.ZERO, forward, ahead, 60, point -> false));
    }

    @Test
    void onlyTheTopCornerOfACrystalClearsThePillar() {
        var box = new Box(-1, 25, 39, 1, 27, 41);
        var aim = DragonSight.visiblePoint(Vec3d.ZERO, new Vec3d(0, 0, 1), box, 60,
                point -> point.y > 26.5 && point.z < 39.5);
        assertNotNull(aim);
        assertTrue(box.contains(aim));
    }

    @Test
    void anExposedPartCanBeSeenWhenTheCenterIsOccluded() {
        var box = new Box(-2, -2, 39, 2, 2, 41);
        Vec3d aim = DragonSight.visiblePoint(Vec3d.ZERO, new Vec3d(0, 0, 1), box, 60, point -> point.x > 1);
        assertNotNull(aim);
        assertTrue(aim.x > 1);
        assertTrue(box.contains(aim));
    }
}
