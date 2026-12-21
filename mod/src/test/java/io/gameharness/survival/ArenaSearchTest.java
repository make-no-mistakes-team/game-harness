package io.gameharness.survival;

import java.util.List;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class ArenaSearchTest {
    @Test
    void glancesDoNotAccumulateIntoAFullTurnWhenStuck() {
        float previous = 0;
        double travel = 0;
        for (int tick = 0; tick < 1200; tick++) {
            float offset = ArenaSearch.sweep(tick);
            assertTrue(Math.abs(offset) <= 30);
            travel += Math.abs(previous - offset);
            previous = offset;
        }
        assertEquals(0, previous);
        assertTrue(travel > 0 && travel <= 121);
    }

    @Test
    void approachUsesHorizontalDistanceEvenWhenTheDragonIsFlying() {
        Vec3d here = new Vec3d(20, 60, 10);
        Vec3d target = new Vec3d(0, 90, 10);
        Vec3d toward = here.add(-12, 0, 0), away = here.add(12, 0, 0);
        assertEquals(20, ArenaSearch.horizontal(here, target));
        assertEquals(new Vec3d(-1, 0, 0), ArenaSearch.bearing(here, target));
        assertTrue(ArenaSearch.score(here, toward, target, 8, List.of())
                > ArenaSearch.score(here, away, target, 8, List.of()));
    }

    @Test
    void chooseFreshGroundAndKeepDistanceFromThePillar() {
        Vec3d pillar = new Vec3d(0, 90, 0);
        Vec3d here = new Vec3d(12, 60, 0);
        Vec3d exposed = new Vec3d(20, 60, 0);
        double fresh = ArenaSearch.score(here, exposed, pillar, 20, List.of());
        assertTrue(fresh > ArenaSearch.score(here, here.add(-8, 0, 0), pillar, 20, List.of()));
        assertTrue(fresh > ArenaSearch.score(here, exposed, pillar, 20, List.of(exposed)));
    }

    @Test
    void flankingMustChangePositionWithoutLosingRangeOrEnteringTheBlastRadius() {
        Vec3d here = new Vec3d(4, 60, 2), crystal = new Vec3d(4, 80, 14);
        assertTrue(ArenaSearch.viableShot(here, here.add(5, 0, 0), crystal, 1.62, 40));
        assertFalse(ArenaSearch.viableShot(here, here, crystal, 1.62, 40));
        assertFalse(ArenaSearch.viableShot(here, here.add(36, 0, 0), crystal, 1.62, 40));
        assertFalse(ArenaSearch.viableShot(here, crystal.add(0, -3, 0), crystal, 1.62, 40));
    }

    @Test
    void blindSearchDoesNotCarryThePlayerAwayFromTheLastArenaLandmark() {
        Vec3d fountain = new Vec3d(-32, 63, 90);
        Vec3d far = fountain.add(50, -8, 0);
        assertFalse(ArenaSearch.keepsContact(fountain, far, fountain, 40));
        assertFalse(ArenaSearch.keepsContact(far, far.add(5, 0, 0), fountain, 40));
        assertTrue(ArenaSearch.keepsContact(far, far.add(-8, 0, 0), fountain, 40));
    }

    private static TowerSight.Face tower(int x, int y, int z) {
        return new TowerSight.Face(new BlockPos(x, y, z), Direction.WEST, 1);
    }

    @Test
    void crystalSearchSkipsAReobservedClearedPillarAndKeepsAHigherUnclearedLead() {
        var survey = new TowerSurvey();
        var low = tower(16, 68, 0);
        var high = tower(30, 99, 0);
        var tallCleared = tower(4, 110, 0);
        var here = new Vec3d(0, 62, 0);
        var cleared = List.of(new Vec3d(5, 114, 0));
        assertEquals(Vec3d.ofCenter(high.pos()), survey.choose(here, List.of(tallCleared, low, high), cleared, 1));
        assertEquals(Vec3d.ofCenter(high.pos()), survey.choose(here.add(3, 0, 0), List.of(tallCleared, low, high), cleared, 2));
        assertFalse(TowerSurvey.uncleared(new Vec3d(5, 65, 0), cleared));
        assertTrue(TowerSurvey.uncleared(new Vec3d(20, 65, 0), cleared));
    }

    @Test
    void fruitlessGroundSurveyMovesToAnotherWitnessedTower() {
        var survey = new TowerSurvey();
        var a = tower(16, 90, 0);
        var b = tower(-20, 85, 0);
        var here = new Vec3d(0, 62, 0);
        for (int tick = 1; tick <= 180; tick++)
            assertEquals(Vec3d.ofCenter(a.pos()), survey.choose(here, List.of(a, b), List.of(), tick));
        assertEquals(Vec3d.ofCenter(b.pos()), survey.choose(here, List.of(a, b), List.of(), 181));
        assertNull(survey.choose(here, List.of(a, b), List.of(Vec3d.ofCenter(b.pos())), 182));
    }

    @Test
    void aClimbDoesNotConsumeTheBudgetForSearchingFromTheGround() {
        var survey = new TowerSurvey();
        var a = tower(16, 90, 0);
        var here = new Vec3d(0, 62, 0);
        assertEquals(Vec3d.ofCenter(a.pos()), survey.choose(here, List.of(a), List.of(), 1));
        assertEquals(Vec3d.ofCenter(a.pos()), survey.choose(here, List.of(a), List.of(), 5000));
        assertNull(survey.choose(here, List.of(a), List.of(Vec3d.ofCenter(a.pos())), 5001));
        assertNull(survey.choose(here, List.of(), List.of(), 5002), "A cleared observation store also releases its selected lead");
    }
}
