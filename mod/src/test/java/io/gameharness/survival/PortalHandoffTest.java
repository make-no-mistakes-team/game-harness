package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

final class PortalHandoffTest {
    private final PortalHandoff handoff = new PortalHandoff();

    @Test void finalWetPourAndReclaimCannotBeSplitByAnObsoleteReplacement() {
        handoff.observe(100, 9, false);
        assertFalse(handoff.requiresFreshDecision(90, 101, 9, false));
        assertTrue(handoff.requiresFreshDecision(100, 104, 9, true));
        handoff.observe(105, 10, false);
        assertTrue(handoff.requiresFreshDecision(100, 105, 10, false));
        handoff.observe(114, 10, false);
        assertTrue(handoff.requiresFreshDecision(100, 114, 10, false));
        assertFalse(handoff.requiresFreshDecision(105, 114, 10, false));
    }

    @Test void fieldCanAppearBeforeTheNextDispatchAndFreshPostponementRemainsPossible() {
        handoff.observe(100, 10, false);
        handoff.attemptedIgnition(149);
        assertTrue(handoff.requiresFreshDecision(140, 150, 10, false));
        handoff.observe(151, 10, true);
        assertTrue(handoff.requiresFreshDecision(140, 151, 10, false));
        assertFalse(handoff.requiresFreshDecision(151, 152, 10, false));
        handoff.observe(157, 10, true);
        assertFalse(handoff.requiresFreshDecision(151, 158, 10, false));
        handoff.observe(160, 9, false);
        assertFalse(handoff.requiresFreshDecision(150, 161, 9, false));
    }

    @Test void refusedIgnitionOrAResetCannotLockTheNextDecision() {
        handoff.observe(120, 10, false);
        handoff.attemptedIgnition(121);
        assertFalse(handoff.requiresFreshDecision(120, 126, 10, false));
        handoff.clear();
        assertFalse(handoff.requiresFreshDecision(2, 4, 9, false));
    }
}
