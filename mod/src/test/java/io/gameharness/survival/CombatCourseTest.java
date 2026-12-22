package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;
import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class CombatCourseTest {
    private static final CellProbe FIELD = (x, y, z) -> y < 64 ? SOLID : PASSABLE;
    private static final Vec3d HERE = new Vec3d(.5, 64, .5);
    private final CombatCourse course = new CombatCourse();
    private final Approach step = new Approach(0, 1, false, false);

    @Test void shieldedLevelTravelNeedsNoCrouchOnTwoVerifiedRecessedTreads() {
        var target = new ThreatInfo(7, ThreatKind.BLAZE, .5, 68, 13, 0, 0, 0, 13.1, 0, false, true, false, 0);
        var start = HERE.add(0, -.125, 0);
        var level = BlazeHunt.shelf(start, 0, target, FIELD, p -> p.getY() == 64);
        assertTrue(level.runout() && !level.jump() && level.dz() > .99);
        CellProbe risk = (x,y,z) -> z == 2 && y == 64 ? HAZARD : FIELD.probe(x,y,z);
        var edge = BlazeHunt.shelf(start, 0, target, risk, p -> p.getY() == 64 && p.getX() == 0);
        assertNull(edge);
    }

    @Test void thePreviousStairCanBeTheOnlyWayOut() {
        var feet = new BlockPos(0, 64, 0);
        CellProbe up = (x, y, z) -> x != 0 || y < (z < 0 ? 63 : 64) ? SOLID : PASSABLE;
        assertTrue(CombatCourse.exit(feet, feet.south(6), up, p -> true));
        for (var bad : List.of(HAZARD, UNKNOWN, PASSABLE, WATER)) {
            CellProbe unsafe = (x,y,z) -> z == -2 && y == 62 ? bad : up.probe(x,y,z);
            assertFalse(CombatCourse.exit(feet, feet.south(6), unsafe, p -> true));
        }
        assertFalse(CombatCourse.exit(feet, feet.south(6), up, p -> !p.equals(feet.north().down())));
    }

    @Test void finishTheRecessedStrideButDoNotChaseAChangedTargetOrCrossNewFire() {
        var lip = HERE.add(0, -.125, .52);
        course.advance(0, 7, HERE, step, FIELD);
        var finish = course.continueStep(1, 7, lip, Vec3d.ZERO, true, FIELD, p -> true);
        assertNotNull(finish);
        assertTrue(finish.dz() > 0 && !finish.jump());
        assertNull(course.continueStep(2, 7, HERE.add(0, 0, 1), Vec3d.ZERO, true, FIELD, p -> true));
        course.advance(3, 7, HERE, step, FIELD);
        assertNull(course.continueStep(4, 8, lip, Vec3d.ZERO, true, FIELD, p -> true));
        course.advance(5, 7, HERE, step, FIELD);
        assertNull(course.continueStep(6, 7, lip, Vec3d.ZERO, true, FIELD, p -> false));
        course.advance(7, 7, HERE, step, FIELD);
        assertNull(course.continueStep(12, 7, lip, Vec3d.ZERO, true, FIELD, p -> true));
    }

    @Test void repeatedKeysWithoutDisplacementEventuallyRejectTheSameTread() {
        for (int tick = 0; tick < 12; tick++) {
            course.continueStep(tick, 7, HERE, Vec3d.ZERO, true, FIELD, p -> true);
            if (!course.avoids(BlockPos.ofFloored(HERE).south(), tick))
                course.advance(tick, 7, HERE, step, FIELD);
        }
        assertTrue(course.avoids(BlockPos.ofFloored(HERE).south(), 12));
        assertFalse(course.avoids(BlockPos.ofFloored(HERE).east(), 12));
        assertFalse(course.avoids(BlockPos.ofFloored(HERE).south(), 75));
    }

    @Test void afterAFlankKeepTheShieldUntilAllVisibleLinesHaveBeenQuietThenCounter() {
        var close = new ThreatInfo(7, ThreatKind.BLAZE, 2.5, 64, 2.5, 0, 0, 0, 2.83, 0, false, false, false, 0);
        var far = new ThreatInfo(8, ThreatKind.BLAZE, -16, 64, 12, 0, 0, 0, 20, 0, false, false, false, 0);
        var pack = List.of(close, far);
        var hunt = new BlazeHunt();
        for (int tick = 0; tick <= 34; tick++) {
            if (tick == 17) continue;
            var decision = hunt.choose(tick, HERE, 0, close, 20, 2.5, null, pack, tick == 6, true,
                FIELD, p -> true, p -> false);
            assertEquals(tick < 34 ? BlazeHunt.Action.GUARD : BlazeHunt.Action.STRIKE, decision.action());
            assertNull(decision.step());
        }
    }

    @Test void keepBothShootersInFrontAndIgnoreAnArcherOutsideFiringRange() {
        var close = new ThreatInfo(7, ThreatKind.BLAZE, 6, 64, 7, 0, 0, 0, 8.5, 0, false, true, false, 0);
        var far = new ThreatInfo(8, ThreatKind.BLAZE, -16, 64, 12, 0, 0, 0, 20, 0, false, true, false, 0);
        var archer = new ThreatInfo(9, ThreatKind.SKELETON, -24, 64, -27, 0, 0, 0, 37, 0, false, true, false, 0);
        var pack = List.of(close, far, archer);
        assertEquals(CombatCourse.guard(HERE, close, List.of(close, far), null),
            CombatCourse.guard(HERE, close, pack, null));
        var hunt = new BlazeHunt();
        assertNull(hunt.choose(0, HERE, 90, close, 20, 8, null, pack, false, true, FIELD, p -> true, p -> false));
        var guard = hunt.choose(1, HERE, 0, close, 20, 8, null, pack, true, true, FIELD, p -> true, p -> false);
        assertEquals(BlazeHunt.Action.GUARD, guard.action());
        var advance = hunt.choose(2, HERE, 0, close, 20, 8, null, pack, false, true, FIELD, p -> true, p -> false);
        assertEquals(BlazeHunt.Action.FLANK, advance.action());
        assertTrue(advance.step().dz() > .5);
        assertTrue(CombatCourse.facesPack(HERE.add(advance.step().dx(), 0, advance.step().dz()), 0, pack));
    }
}
