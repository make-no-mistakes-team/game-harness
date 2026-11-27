package io.gameharness.bedwars;

import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class BedWarsRulesTest {
    private static final List<String> PLAYERS = List.of("Red", "Blue", "Green", "Yellow");
    private BedWarsRules match() {
        var rules = new BedWarsRules(PLAYERS, 200, 10);
        assertTrue(rules.start(0, PLAYERS));
        return rules;
    }

    @Test void readinessAndStartAreIdempotent() {
        var rules = new BedWarsRules(PLAYERS, 200, 10);
        assertFalse(rules.start(0, PLAYERS.subList(0, 3)));
        assertTrue(rules.start(4, PLAYERS));
        assertFalse(rules.start(5, PLAYERS));
    }

    @Test void bedLossDuringRespawnWaitKeepsTheReservedReturn() {
        var rules = match();
        assertTrue(rules.die(0, 5));
        assertFalse(rules.die(0, 6));
        assertTrue(rules.destroyBed(0, 1));
        assertFalse(rules.respawn(0, 14));
        assertTrue(rules.respawn(0, 15));
        assertTrue(rules.die(0, 16));
        assertEquals(BedWarsRules.Life.ELIMINATED, rules.life(0));
        assertFalse(rules.respawn(0, 100));
    }

    @Test void bedDestructionDoesNotEliminateLivingPlayer() {
        var rules = match();
        assertFalse(rules.destroyBed(0, 0));
        assertTrue(rules.destroyBed(0, 1));
        assertFalse(rules.destroyBed(0, 1));
        assertEquals(BedWarsRules.Life.ALIVE, rules.life(0));
        assertNull(rules.endTick(1));
    }

    @Test void simultaneousFinalDeathsProduceOneDraw() {
        var rules = match();
        for (int team = 0; team < 4; team++) assertTrue(rules.destroyBed(team, (team + 1) % 4));
        for (int team = 0; team < 4; team++) assertTrue(rules.die(team, 20));
        assertEquals(new BedWarsRules.Result("simultaneous_elimination", null), rules.endTick(20));
        assertNull(rules.endTick(21));
        assertNull(rules.abort("disconnect"));
    }

    @Test void waitingPlayerCanWinAndTimeoutHasNoInventedWinner() {
        var rules = match();
        for (int team = 1; team < 4; team++) {
            assertTrue(rules.destroyBed(team, 0));
            assertTrue(rules.die(team, 20));
        }
        assertTrue(rules.die(0, 20));
        assertEquals(new BedWarsRules.Result("last_team", 0), rules.endTick(20));
        assertEquals(new BedWarsRules.Result("time_limit", null), match().endTick(200));
    }
}
