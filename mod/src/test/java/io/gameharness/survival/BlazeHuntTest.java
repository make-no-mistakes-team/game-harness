package io.gameharness.survival;

import static io.gameharness.survival.BlazeHunt.Action.*;
import static io.gameharness.survival.CombatPlanner.*;
import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class BlazeHuntTest {
    private static final Vec3d HERE = new Vec3d(.5, 65, .5);
    private static final CellProbe HALL = (x, y, z) -> x != 0 ? SOLID : y < 65 ? SOLID : PASSABLE;

    private static ThreatInfo blaze(int id, double x, double z, boolean hot, Vec3d pos) {
        return new ThreatInfo(id, ThreatKind.BLAZE, x, 65, z, 0, 0, 0, Math.hypot(x - pos.x, z - pos.z),
            0, false, hot, false, 0);
    }

    private static BlazeHunt.Move choose(BlazeHunt work, int tick, Vec3d pos, List<ThreatInfo> group,
                                         boolean flight, boolean blocking, Vec3d drop, CellProbe probe) {
        var target = group.getFirst();
        return work.choose(tick, pos, 0, target, 20, target.dist() - .28, drop, group, flight, blocking,
            probe, p -> probe.probe(p.getX(), 64, p.getZ()) == SOLID && probe.probe(p.getX(), 65, p.getZ()) == PASSABLE,
            p -> probe.probe(p.getX(), p.getY(), p.getZ()) == SOLID);
    }

    @Test void shieldTheStaggeredFlightsCloseTheCorridorAndCollectBeforeAnotherStrike() {
        var work = new BlazeHunt();
        Vec3d pos = HERE;
        int strikes = 0, guardedSteps = 0, openSteps = 0;
        for (int tick = 0; tick < 180; tick++) {
            var group = List.of(blaze(1, .5, 11.5, tick < 71, pos), blaze(2, .5, 13.5, tick < 78, pos),
                blaze(3, .5, 14.5, tick < 87, pos));
            boolean shot = tick == 59 || tick == 65 || tick == 71 || tick == 82;
            var move = choose(work, tick, pos, group, shot, tick >= 5, null, HALL);
            assertNotNull(move);
            if (shot || tick < 5) assertEquals(GUARD, move.action());
            if (tick < 103) assertTrue(move.action() == GUARD || move.action() == FLANK);
            if (move.action() == STRIKE) {
                assertTrue(group.getFirst().dist() < 3.2);
                strikes++;
                break;
            }
            if (move.step() == null) continue;
            if (move.action() == ADVANCE) openSteps++;
            else guardedSteps++;
            assertFalse(move.step().jump());
            assertTrue(move.step().dz() > .99);
            pos = pos.add(0, 0, move.action() == ADVANCE ? .2 : .04);
        }
        assertEquals(1, strikes);
        assertTrue(guardedSteps > 0 && openSteps > 0);
        var others = List.of(blaze(2, .5, 15.5, false, pos));
        var drop = new Vec3d(.5, 65, 11.5);
        var collect = choose(work, 156, pos, others, false, true, drop, HALL);
        assertEquals(COLLECT, collect.action());
        assertTrue(collect.step().dz() > .99);
        assertEquals(GUARD, choose(work, 157, pos, others, true, true, drop, HALL).action());
    }

    @Test void doNotChaseIntoCrossfireOrAcrossUnknownSupport() {
        var work = new BlazeHunt();
        var target = blaze(1, .5, 8, false, HERE);
        assertNull(choose(work, 1, HERE, List.of(target, blaze(2, .5, -6, true, HERE)), false, true, null, HALL));
        for (var floor : List.of(HAZARD, UNKNOWN, PASSABLE, WATER)) {
            CellProbe gap = (x, y, z) -> z == 1 && y < 65 ? floor : HALL.probe(x, y, z);
            assertNull(choose(work, 2, HERE, List.of(target), false, false, null, gap));
        }
        assertNull(choose(work, 3, HERE, List.of(target, blaze(3, .5, 3.8, false, HERE)), false, true, null, HALL));
        for (var stance : List.of(CombatStance.FLEE, CombatStance.SHELTER))
            assertFalse(BlazeHunt.equipped(stance, 20, 20, 8, true));
        assertFalse(BlazeHunt.equipped(CombatStance.AUTO, 10, 20, 8, true));
        assertFalse(BlazeHunt.equipped(CombatStance.AUTO, 20, 20, 8, false));
        assertTrue(BlazeHunt.equipped(CombatStance.DEFENSIVE, 20, 17, 8, true));
    }

    @Test void newFlightsAndMotionlessGuardDoNotRenewAnAttempt() {
        var work = new BlazeHunt();
        for (int tick = 0; tick < 75; tick++) {
            var mob = blaze(1, .5, 8, true, HERE);
            assertEquals(GUARD, choose(work, tick, HERE, List.of(mob), true, true, null, HALL).action());
        }
        assertTrue(work.exhausted(75));
        assertNull(choose(work, 75, HERE, List.of(blaze(2, .5, 8, false, HERE)), false, true, null, HALL));
    }
}
