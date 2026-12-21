package io.gameharness.survival;

import java.util.List;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class BreathAvoidanceTest {
    private static final Vec3d CENTER = new Vec3d(0, 62, 0);
    private static final List<DragonSight.Breath> CLOUD = List.of(new DragonSight.Breath(CENTER, 6.5));

    @Test void aJumpOnTheCloudRimDoesNotReleaseTheRetreatBackToTheOriginalOrder() {
        var escape = new BreathAvoidance();
        Vec3d step = CENTER.add(5.8, 1.7, 0);
        Vec3d exit = escape.update(step, 0, CENTER, CLOUD, false, d -> true);
        assertNotNull(exit);
        for (int tick = 0; tick < 12; tick++) {
            Vec3d up = step.add(.1, 1.22, 0);
            assertSame(exit, escape.update(up, 0, null, CLOUD, false, d -> true));
            assertTrue(BreathAvoidance.blocked(up, CENTER, CLOUD));
            assertFalse(BreathAvoidance.blocked(up, up.add(.25, 0, 0), CLOUD));
        }
        assertSame(exit, escape.update(step, 0, CENTER, CLOUD, false, d -> true));
        for (int i = 0; i < 5; i++) escape.update(exit, 0, null, CLOUD, false, d -> true);
        assertFalse(escape.active());
    }

    @Test void crossingTheBoundaryDoesNotRestartMeleeEveryOtherTick() {
        var escape = new BreathAvoidance();
        Vec3d exit = escape.update(CENTER.add(6.4, 0, 0), 90, CENTER, CLOUD, false, d -> true);
        assertTrue(exit.x > 7.75);
        for (int tick = 0; tick < 40; tick++) {
            boolean inside = tick % 2 == 0;
            Vec3d here = CENTER.add(inside ? 6.4 : 6.6, 0, 0);
            assertSame(exit, escape.update(here, 0, inside ? CENTER : null, CLOUD, false, d -> true));
        }
        for (int tick = 0; tick < 5; tick++) {
            assertNull(escape.update(exit, 0, null, CLOUD, false, d -> true));
            assertEquals(tick < 4, escape.active());
        }
    }

    @Test void theReturnPathStopsBeforeRepeatedEntryButAllowsMovementAway() {
        Vec3d here = CENTER.add(7, 0, 0);
        assertTrue(BreathAvoidance.blocked(here, CENTER.add(0, 3, 0), CLOUD));
        assertFalse(BreathAvoidance.blocked(here, here.add(1, 0, 0), CLOUD));
        assertFalse(BreathAvoidance.blocked(here, here.add(0, 0, -4), CLOUD));
        assertFalse(BreathAvoidance.blocked(here, CENTER, List.of()));
        assertFalse(BreathAvoidance.blocked(here.add(0, 5, 0), CENTER, CLOUD));
    }

    @Test void overlappingCloudsHaveOneExitEvenWhenTheNearestCloudChanges() {
        Vec3d other = CENTER.add(6, 0, 0);
        var clouds = List.of(CLOUD.getFirst(), new DragonSight.Breath(other, 6.5));
        var escape = new BreathAvoidance();
        Vec3d exit = escape.update(CENTER.add(2.9, 0, 0), 0, CENTER, clouds, false, d -> true);
        assertTrue(Math.abs(exit.z) >= 6);
        assertTrue(BreathAvoidance.clearance(exit, clouds) > 1.25);
        assertSame(exit, escape.update(CENTER.add(3.1, 0, 0), 90, other, clouds, false, d -> true));
    }

    @Test void updateTheExitWhenTheNextStepIsBlockedOrThePlayerStopsMakingProgress() {
        var escape = new BreathAvoidance();
        Vec3d here = CENTER.add(4, 0, 0);
        Vec3d exit = escape.update(here, 0, CENTER, CLOUD, false, d -> true);
        Vec3d side = escape.update(here, 0, CENTER, CLOUD, false, d -> d.z > .4);
        assertTrue(side.z > 0);
        assertNotEquals(exit, side);
        assertNotEquals(side, escape.update(here, 0, CENTER, CLOUD, true, d -> true));
        escape.reset();
        assertFalse(escape.active());
    }

    @Test void aMomentaryGapIsNotAnAllClear() {
        var escape = new BreathAvoidance();
        Vec3d here = CENTER.add(5, 0, 0);
        Vec3d exit = escape.update(here, 0, CENTER, CLOUD, false, d -> true);
        for (int tick = 0; tick < 4; tick++) {
            assertNull(escape.update(here, 0, null, List.of(), false, d -> true));
            assertTrue(escape.active());
        }
        assertSame(exit, escape.update(here, 0, CENTER, CLOUD, false, d -> true));
    }

    @Test void noSafeFootingDoesNotAuthorizeBlindMovement() {
        var escape = new BreathAvoidance();
        assertNull(escape.update(CENTER, 0, CENTER, CLOUD, false, d -> false));
        assertTrue(escape.active());
        assertNotNull(escape.update(CENTER, 0, CENTER, CLOUD, false, d -> true));
    }

    @Test void briefGapsBetweenDefensiveSwingsDoNotPullAimBackAcrossBreath() {
        Vec3d here = CENTER.add(7.2, 0, 0);
        for (int delay : new int[]{1, 7, 11, 14, 18, 23}) {
            assertTrue(BreathAvoidance.guardAfterDefense(here, CENTER, CLOUD, delay));
            assertTrue(BreathAvoidance.guardAfterDefense(here, null, CLOUD, delay));
        }
        assertFalse(BreathAvoidance.guardAfterDefense(here, CENTER, CLOUD, 26));
        assertFalse(BreathAvoidance.guardAfterDefense(here, CENTER, List.of(), 1));
        assertFalse(BreathAvoidance.guardAfterDefense(here, here.add(-2, 0, 0), CLOUD, 1));
        assertFalse(BreathAvoidance.guardAfterDefense(here, here.add(0, 0, 6), CLOUD, 1));
    }
}
