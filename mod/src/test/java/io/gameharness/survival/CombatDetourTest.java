package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;
import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class CombatDetourTest {
    private final CombatCourse course = new CombatCourse();
    private static final Vec3d HERE = new Vec3d(.5, 64, .5);

    private static ThreatInfo blaze(int height) {
        return new ThreatInfo(7, ThreatKind.BLAZE, .5, height, 10.5, 0, 0, 0,
            Math.hypot(10, height - 64), 0, false, true, false, 0);
    }

    private static final CellProbe MOUND = (x,y,z) -> x < 0 || x > 2 || z < 0 ? UNKNOWN
        : y < 64 ? SOLID : z == 1 && x < 2 && y == 64 ? HAZARD : PASSABLE;

    @Test void aSmallTurnKeepsTheSameSideButNewFireCancelsTheStep() {
        CellProbe both = (x,y,z) -> y < 64 ? SOLID : z == 1 && Math.abs(x) < 2 && y == 64 ? HAZARD : PASSABLE;
        var target = blaze(68);
        var first = course.detour(0, HERE, 0, target, both, p -> true);
        assertNotNull(first);
        for (int tick = 1; tick <= 8; tick++) {
            var step = course.detour(tick, HERE, tick % 2 == 0 ? 2 : -2, target, both, p -> true);
            assertNotNull(step);
            assertTrue(first.dx() * step.dx() > .99);
        }
        CellProbe changed = (x,y,z) -> y == 64 && x * first.dx() > .5 ? HAZARD : both.probe(x,y,z);
        var other = course.detour(9, HERE, 0, target, changed, p -> true);
        assertNotNull(other);
        assertTrue(first.dx() * other.dx() < -.99);
    }

    @Test void meleeOrderRoundsACornerAndReachesAStrikeInsteadOfReversingOnTheFirstFire() {
        var hunt = new BlazeHunt();
        var pos = HERE;
        for (int tick = 0; tick < 120; tick++) {
            double distance = Math.hypot(pos.x - .5, pos.z - 10.5);
            var target = new ThreatInfo(7, ThreatKind.BLAZE, .5, 64, 10.5, 0, 0, 0,
                distance, 0, false, tick < 8, false, 0);
            var move = hunt.choose(tick, pos, 0, target, 20, distance - .28, null, java.util.List.of(target),
                false, tick < 24, MOUND, p -> p.getY() == 64, p -> false);
            assertNotNull(move, "lost the approach at " + pos);
            if (move.action() == BlazeHunt.Action.STRIKE) {
                assertTrue(distance <= 3.2);
                return;
            }
            assertNotNull(move.step(), "blocked at " + pos);
            double stride = tick < 24 ? .04 : .18;
            pos = pos.add(move.step().dx() * stride, 0, move.step().dz() * stride);
            assertTrue(RangedCover.clearBody(MOUND, pos, 64), "clipped the fire at " + pos + " via " + move);
        }
        fail("never entered melee range");
    }

    @Test void turnAroundTheBurningMoundOnlyOnASupportedLane() {
        var elevated = blaze(68);
        assertNull(BlazeHunt.shelf(HERE, 0, elevated, MOUND, p -> true));
        var turn = course.detour(1, HERE, 0, elevated, MOUND, p -> true);
        assertNotNull(turn);
        assertTrue(turn.dx() > .99 && !turn.jump());
        var midway = HERE.add(1, 0, 0);
        var follow = course.detour(2, midway, 0, elevated, MOUND, p -> true);
        assertNotNull(follow);
        assertTrue(follow.dx() > .99);
        var direct = BlazeHunt.shelf(HERE.add(2, 0, 0), 0, elevated, MOUND, p -> true);
        assertNotNull(direct);
        assertTrue(direct.dz() > .99);
        assertNull(course.detour(3, HERE, 0, blaze(72), MOUND, p -> true));
        assertNull(course.detour(4, HERE, 0, elevated, MOUND, p -> !p.equals(new BlockPos(2, 64, 2))));
        for (var missing : new CellKind[]{HAZARD, UNKNOWN, PASSABLE, WATER}) {
            CellProbe broken = (x,y,z) -> x == 2 && z == 1 && y == 63 ? missing : MOUND.probe(x,y,z);
            assertNull(course.detour(5, HERE, 0, elevated, broken, p -> true));
        }
    }
}
