package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;
import io.gameharness.survival.HuntPursuit.Opportunity;
import io.gameharness.survival.TaskRunner.Task;
import io.gameharness.survival.TaskRunner.TaskKind;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class HuntPursuitTest {
    @Test void bareHandsDoNotSendAResourceTripAfterEveryDistantRabbit() {
        var brief = HuntPursuit.Mode.PASS_BY;
        assertFalse(brief.chaseRabbit(1, 11, false, false, 8));
        assertTrue(brief.chaseRabbit(1, 11, true, false, 2));
        assertTrue(brief.chaseRabbit(1, 11, false, true, 6));
        var meal = HuntPursuit.Mode.FORAGE;
        assertFalse(meal.chaseRabbit(1, 8, false, false, 11));
        assertFalse(meal.chaseRabbit(1, 8, false, false, 3));
        assertTrue(meal.chaseRabbit(8, 8, false, false, 6));
        assertTrue(meal.chaseRabbit(1, 2, false, false, 7));
        assertTrue(HuntPursuit.Mode.SPECIES.chaseRabbit(1, 11, false, false, 20));
        var sightings = new HuntPursuit();
        sightings.remember("rabbit", 9, new Vec3d(5, 0, 0), 30);
        assertNull(sightings.recall(null, Vec3d.ZERO, 31));
        assertEquals(9, sightings.recall("rabbit", Vec3d.ZERO, 31).id());
        sightings.remember("pig", 12, new Vec3d(6, 0, 0), 31);
        assertEquals(12, sightings.recall(null, Vec3d.ZERO, 32).id());
    }

    @Test
    void aHealthyUnarmedWoodOrderDoesNotSpendTheTripPunchingAHerd() {
        var wood = new Opportunity(false, true, false, 0, 20, 1);
        assertFalse(wood.admits(false, true, 5, 10));
        assertFalse(wood.admits(true, true, 2, 10));
        var travel = new Opportunity(false, false, false, 0, 20, 1);
        assertFalse(travel.admits(true, true, 2, 8));
        assertTrue(travel.admits(true, true, 2, 1));
        assertFalse(travel.admits(false, true, 4, 1));
        assertFalse(new Opportunity(false, false, false, 3, 19, 8.3).admits(true, true, 1, 8));
        assertFalse(new Opportunity(false, false, true, 0, 20, 8.3).admits(true, true, 1, 4));
    }

    @Test
    void aRealShortageDoesNotRequireAnAxeAndCheapFreshOpportunitiesStillCount() {
        var urgent = new Opportunity(true, true, true, 0, 11, 1);
        assertTrue(urgent.admits(true, true, 2, 10));
        assertTrue(urgent.admits(false, true, 5, 8));
        var armed = new Opportunity(false, false, false, 0, 18, 8.2);
        assertTrue(armed.admits(false, true, 4, 8));
        assertFalse(armed.admits(false, false, 4, 8));
        assertFalse(armed.admits(false, true, 9, 8));
        assertTrue(armed.admits(true, true, 2, 10));
        assertTrue(armed.canRetrieve(true, true, false));
        assertTrue(armed.canRetrieve(true, false, true));
        assertFalse(armed.canRetrieve(false, true, false));
        assertFalse(armed.canRetrieve(true, false, false));
        assertFalse(urgent.canRetrieve(false, true, false));
        assertTrue(armed.rank(2, 0, false, true, 4) < armed.rank(4, 0, true, false, 10));
        assertTrue(armed.rank(2, 0, true, true, 10) < armed.rank(3, 1, false, true, 4));
        assertFalse(new Opportunity(false, true, false, 0, 18, 8.2).admits(false, true, 4, 8));
        assertTrue(new Opportunity(false, true, false, 0, 18, 8.2).admits(true, true, 2, 8));
        assertTrue(HuntPursuit.Mode.FORAGE.affordable(false, false, 15, 2, 20));
        assertTrue(HuntPursuit.Mode.SPECIES.affordable(false, false, 18, 3, 20));
        assertFalse(HuntPursuit.incidentalPath().allowDigging());
        assertTrue(HuntPursuit.incidentalPath().observedTravel());
        assertFalse(HuntPursuit.incidentalPath().allowPlacing());
    }

    @Test
    void aShortDetourKeepsItsOriginAndCannotOutliveTheOrderOrAPickup() {
        var hunt = new HuntPursuit();
        var travel = new Task("travel", TaskKind.EXPLORE, "surface", 24, null, true, "model");
        var wood = new Task("wood", TaskKind.GATHER_WOOD, "logs", 4, null, true, "model");
        hunt.beginDetour(travel, Vec3d.ZERO, 0);
        hunt.sight(3, new Vec3d(3, 0, 0), 0, true);
        assertTrue(hunt.continuing(travel, new Vec3d(4, 0, 0), 0, false));
        assertFalse(hunt.continuing(wood, new Vec3d(4, 0, 0), 0, false));
        assertFalse(hunt.continuing(travel, new Vec3d(4, 0, 0), 3, false));
        hunt.sight(3, new Vec3d(7, 0, 0), 12, true);
        assertFalse(hunt.continuing(travel, new Vec3d(10, 0, 0), 0, false));
        hunt.retire(20);
        assertFalse(hunt.canStart(21));
        assertFalse(hunt.incidental());
        assertTrue(hunt.canStart(105));
        assertTrue(hunt.accepts(4, 21), "an explicit order can choose another animal");
    }

    @Test
    void freshDamageBuysAFollowUpButNotAnUnlimitedHuntOrAnUnpaidMeal() {
        var hunt = new HuntPursuit();
        hunt.sight(3, Vec3d.ZERO, 0, true);
        hunt.observeHealth(10, 0);
        hunt.contact(1);
        assertTrue(hunt.closing(2, 1));
        hunt.sight(3, Vec3d.ZERO, 65, true);
        hunt.observeHealth(2, 65);
        assertTrue(hunt.closing(2, 76));
        assertTrue(hunt.committed(76));
        assertFalse(hunt.committed(130));
        assertEquals(0, hunt.collected(0));
    }

    @Test void aLateStrikeAllowsASecondSwingAndShortOcclusionButNotAnEndlessChase() {
        var hunt = new HuntPursuit();
        hunt.sight(3, Vec3d.ZERO, 0, false);
        hunt.sight(3, Vec3d.ZERO, 160, false);
        hunt.contact(160);
        hunt.struck(172);
        assertTrue(hunt.committed(200));
        assertTrue(hunt.checkAfterStrike(200, 2.4));
        assertFalse(hunt.checkAfterStrike(200, 6));
        assertEquals(0, hunt.collected(0));
        hunt.sight(3, Vec3d.ZERO, 210, false);
        hunt.struck(220);
        assertTrue(hunt.committed(221));
        hunt.sight(3, Vec3d.ZERO, 251, false);
        assertFalse(hunt.committed(253));
        hunt.beginOrder();
        hunt.sight(4, Vec3d.ZERO, 255, false);
        assertFalse(hunt.checkAfterStrike(256, 2));
    }

    @Test
    void shortOcclusionRetainsThePigInsteadOfAlternatingWithAChickenOrLeaving() {
        HuntPursuit hunt = new HuntPursuit();
        Vec3d pig = new Vec3d(4, 70, 5);
        hunt.sight(3, pig, 100, true);
        assertTrue(hunt.committed(111));
        assertEquals(pig, hunt.lastSeen());
        assertFalse(hunt.accepts(4, 111));
        assertTrue(hunt.accepts(3, 111));
        hunt.sight(3, pig, 114, true);
        assertTrue(hunt.committed(120));
        assertFalse(hunt.committed(150));
    }

    @Test
    void timeoutRetiresOnlyThatQuarryAndNewSightDoesNotRestartTheClock() {
        HuntPursuit hunt = new HuntPursuit();
        for (int t = 0; t < 110; t++) hunt.sight(5, Vec3d.ZERO, t, true);
        assertFalse(hunt.committed(130));
        hunt.retire(130);
        assertFalse(hunt.accepts(5, 135));
        assertTrue(hunt.accepts(6, 135));
        assertTrue(hunt.accepts(5, 400));
    }

    @Test
    void carryingOnlyTwoPorkchopsDoesNotEndForagingButCookingBeatsExcessHunting() {
        assertTrue(HuntPursuit.needsFood(0, 6, 15, 20, false));
        assertFalse(HuntPursuit.needsFood(6, 0, 20, 20, false));
        assertTrue(HuntPursuit.needsFood(1, 2, 15, 20, false));
        assertFalse(HuntPursuit.needsFood(0, 6, 10, 20, false));
        assertFalse(HuntPursuit.needsFood(0, 10, 10, 20, false));
        assertFalse(HuntPursuit.needsFood(0, 3, 15, 14, false));
        assertFalse(HuntPursuit.needsFood(0, 2, 15, 14, true));
        assertTrue(HuntPursuit.needsFood(0, 0, 15, 14, true));
        assertTrue(HuntPursuit.score(7, 1, true) < HuntPursuit.score(6, 1, false));
        assertTrue(HuntPursuit.score(6, 1, false) < HuntPursuit.score(7, 5, true));
    }
}
