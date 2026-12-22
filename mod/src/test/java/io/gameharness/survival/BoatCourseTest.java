package io.gameharness.survival;

import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class BoatCourseTest {
    private static final Vec3d FROM = new Vec3d(.5, 63, .5);
    private static final BoatCrossing.Launch EAST = new BoatCrossing.Launch(new BlockPos(2, 62, 0), 0, null);
    private static final Task EYE = new Task("locate",TaskKind.EYE,"search:12",3,null,true,"model");

    @Test void noOpenOceanFromTwelveBlockLookButRealShortChannelsStillWork() {
        for (String source : List.of("local","field","model")) {
            var task = new Task("stand",TaskKind.EXPLORE,"surface",12,null,true,source);
            assertFalse(BoatCourse.canDepart(task, 12, false));
            assertTrue(BoatCourse.canDepart(task, 12, true));
        }
        var actual = new Task("seek",TaskKind.EXPLORE,"seek:west",85,BlockPos.ORIGIN.west(100),true,"model");
        assertFalse(BoatCourse.canDepart(actual, 8, false));
        assertTrue(BoatCourse.canDepart(actual, 78, false));
        assertTrue(BoatCourse.canDepart(EYE, 0, false));
    }

    @Test void reachingTheMeasurementAreaStopsRowingUntilASightingChangesTheCourse() {
        var next = new EyeFlight.Leg(187, 131, 10, false);
        var voyage = BoatCourse.begin(EYE, FROM, EAST, 0, next, 20);
        Vec3d boat = FROM;
        for (int tick = 30; tick < 2000; tick++) {
            voyage.update(EYE, false, boat, tick);
            if (voyage.reading()) break;
            double heading = voyage.heading(boat, 62, List.of(), tick);
            boat = boat.add(.4 * Math.cos(heading), 0, .4 * Math.sin(heading));
        }
        assertTrue(voyage.reading());
        assertTrue(next.remaining(boat) <= 11);
        assertFalse(voyage.landing());
        for (int tick = 670; tick < 735; tick++) voyage.update(EYE, false, boat, tick);
        assertTrue(voyage.reading());
        voyage.follow(new EyeFlight.Leg(boat.x - 75, boat.z, 4, true), 735);
        assertFalse(voyage.reading());
        assertEquals(-1, Math.cos(voyage.heading(boat, 62, List.of(), 735)), 1e-4);
        voyage.update(EYE, false, boat.add(-73,0,0), 940);
        assertTrue(voyage.reading());
    }

    @Test void aReplacedSearchNeverFundsTheNextThrowOrRowsOnIntoUnseenWater() {
        var voyage = BoatCourse.begin(EYE, FROM, EAST, 0, new EyeFlight.Leg(51,0,5,false), 10);
        var at = FROM.add(50,0,0);
        voyage.update(EYE, true, at, 145);
        assertFalse(voyage.reading());
        assertTrue(voyage.landing());
        assertEquals("partial", voyage.result());
        voyage.follow(new EyeFlight.Leg(140,0,5,false), 155);
        assertTrue(Math.cos(voyage.heading(at, 62, List.of(), 155)) < 0);
        // Prefer visible shore to retracing a long route.
        assertEquals(1, Math.sin(voyage.heading(at, 62, List.of(
            new BlockPos(50,60,-4), new BlockPos(50,62,20)), 170)), 1e-5);
    }

    @Test void authorizedSurveyReachesTheRequestedDistanceThenAimsForDryLand() {
        var task = new Task("s",TaskKind.EXPLORE,"seek:river",120,null,true,"model");
        var voyage = BoatCourse.begin(task, FROM, EAST, 60, null, 10);
        var at = FROM.add(55,0,0);
        var onShore = new BlockPos(55, 62, -23);
        voyage.update(task, false, FROM.add(20,0,0), 100);
        assertFalse(voyage.landing());
        voyage.update(task, false, at, 175);
        assertTrue(voyage.landing());
        assertEquals(-1, Math.sin(voyage.heading(at, 62, List.of(onShore), 175)), 1e-4);
        assertFalse(voyage.reading());
    }
}
