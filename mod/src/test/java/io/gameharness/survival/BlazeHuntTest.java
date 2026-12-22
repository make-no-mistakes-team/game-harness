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

    @Test void checkingTheBearingAfterDefenseDoesNotRenewMovementOrCombat() {
        var hunt = new BlazeHunt();
        var pursuit = new HuntPursuit();
        var shooter = blaze(17, .5, 9.5, false, HERE);
        var point = HERE.add(0, 0, 9);
        pursuit.sight(17, point, 0, false);
        choose(hunt, 0, HERE, List.of(shooter), false, false, null, HALL);
        hunt.rememberBearing(List.of(shooter), 175);
        pursuit.retire(181);
        for (int tick = 182; tick < 198; tick++) {
            assertEquals(point.add(0, .9, 0), hunt.lookAfterDefense(HERE, tick));
            assertFalse(pursuit.accepts(17, tick));
            assertFalse(pursuit.tracking());
            assertTrue(hunt.exhausted(tick));
            assertNull(choose(hunt, tick, HERE, List.of(shooter), false, false, null, HALL));
        }
        var hidden = new ThreatInfo(17, ThreatKind.BLAZE, .5, 65, 9.5, 0, 0, 0, 9, 0, false, true, true, 6);
        hunt.rememberBearing(List.of(hidden), 198);
        assertNull(hunt.lookAfterDefense(HERE, 198));
        hunt.rememberBearing(List.of(shooter), 199);
        assertNull(hunt.lookAfterDefense(HERE, 260));
        hunt.rememberBearing(List.of(shooter), 261);
        hunt.collected();
        assertNull(hunt.lookAfterDefense(HERE, 262));
    }

    @Test void approachAnElevatedShooterOnObservedTerracesBeforeTheFinalStanceIsVisible() {
        var hunt = new BlazeHunt();
        var at = HERE;
        int guarded = 0, climbs = 0;
        for (int tick = 0; tick < 160; tick++) {
            int seen = (int) at.z + 4;
            CellProbe terraces = (x, y, z) -> z > seen ? UNKNOWN : x != 0
                || y < 65 + Math.min(4, Math.max(0, (z + 1) / 4)) ? SOLID : PASSABLE;
            var goal = HERE.add(0, 4, 18);
            var mob = new ThreatInfo(7, ThreatKind.BLAZE, goal.x, goal.y, goal.z, 0, 0, 0,
                at.distanceTo(goal), 0, false, tick < 30, false, 0);
            var move = hunt.choose(tick, at, 0, mob, 20, mob.dist() - .28, null, List.of(mob),
                tick >= 20 && tick < 30, tick > 4, terraces, p -> p.getX() == 0 && p.getZ() <= seen, p -> false);
            assertNotNull(move, "at " + at + " tick " + tick);
            if (move.action() == STRIKE) {
                assertEquals(4, climbs);
                assertTrue(guarded > 0);
                return;
            }
            if (move.action() == GUARD) {
                assertTrue(tick <= 4 || tick >= 20 && tick < 30);
                continue;
            }
            assertTrue(move.step().dz() > .99);
            if (move.action() == FLANK) guarded++;
            if (move.step().jump()) climbs++;
            at = at.add(0, move.step().jump() ? 1 : 0, move.step().jump() ? 1 : tick < 46 ? .04 : .2);
        }
        fail("never reached the shooter");
    }

    @Test void anOpenEdgeOrASecondShooterCancelsTheDistantApproach() {
        var mob = blaze(7, .5, 24.5, false, HERE);
        assertNull(choose(new BlazeHunt(), 1, HERE, List.of(mob, blaze(8, .5, 13, false, HERE)),
            false, false, null, HALL));
        for (var missing : List.of(HAZARD, UNKNOWN, PASSABLE, WATER)) {
            CellProbe edge = (x, y, z) -> z == 2 && y < 65 ? missing : HALL.probe(x, y, z);
            assertNull(choose(new BlazeHunt(), 1, HERE, List.of(mob), false, false, null, edge));
        }
        assertEquals(ADVANCE, choose(new BlazeHunt(), 1, HERE, List.of(mob), false, false, null, HALL).action());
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

    @Test void switchingVisibleBlazesDoesNotBlacklistTheWholeSpawnerOrGiveUnlimitedRetries() {
        var work = new BlazeHunt();
        var pursuit = new HuntPursuit();
        var one = blaze(21, .5, 9.5, true, HERE);
        var two = blaze(22, .5, 8.5, false, HERE);
        pursuit.sight(21, HERE.add(0, 0, 9), 0, false);
        for (int tick = 0; tick < 95; tick++) {
            work.observeSite(tick, HERE, pursuit, List.of(one));
            choose(work, tick, HERE, List.of(one), true, true, null, HALL);
        }
        assertTrue(work.exhausted(95));
        work.observeSite(96, HERE, pursuit, List.of(two));
        assertFalse(pursuit.accepts(22, 96), "one missed frame is not a switch");
        work.observeSite(104, HERE, pursuit, List.of(two));
        assertTrue(pursuit.accepts(22, 104));
        assertEquals(ADVANCE, choose(work, 120, HERE, List.of(two), false, false, null, HALL).action());
        pursuit.sight(22, HERE.add(0, 0, 8), 120, false);
        work.observeSite(300, HERE.add(3, 0, 0), pursuit, List.of(two));
        assertTrue(work.atSite(370));
        assertTrue(work.inspect(370), "a brief sight interruption is not the end of the site order");
        assertFalse(work.atSite(820));
        assertFalse(work.inspect(820));
        work.collected();
        work.observeSite(840, HERE, pursuit, List.of(one));
        assertTrue(work.atSite(840));
    }

    @Test void descendingToALowerBlazeNeedsRoomToBrakeAndStepBackUp() {
        var lower = new ThreatInfo(7, ThreatKind.BLAZE, .5, 62, 7.5, 0, 0, 0, 7.6, 0, false, false, false, 0);
        CellProbe stair = (x, y, z) -> x != 0 || y < (z <= 0 ? 65 : 64) ? SOLID : PASSABLE;
        var work = new BlazeHunt();
        var step = work.choose(1, HERE, 0, lower, 20, 7, null, List.of(lower), false, false, stair,
            p -> p.getX() == 0 && p.getY() == (p.getZ() > 0 ? 64 : 65), p -> false);
        assertNotNull(step);
        assertTrue(step.step().dz() > .99 && !step.step().jump());
        for (var missing : List.of(HAZARD, UNKNOWN, PASSABLE, WATER)) {
            CellProbe unsafe = (x, y, z) -> z == 2 && y < 64 ? missing : stair.probe(x, y, z);
            assertNull(work.choose(2, HERE, 0, lower, 20, 7, null, List.of(lower), false, false, unsafe,
                p -> p.getX() == 0, p -> false));
        }
        CellProbe roof = (x, y, z) -> z == 1 && y == 66 ? SOLID : stair.probe(x, y, z);
        assertNull(work.choose(3, HERE, 0, lower, 20, 7, null, List.of(lower), false, false, roof,
            p -> p.getX() == 0, p -> false));
    }

    @Test void climbsOneClearStepAfterTheVolleyButNeverLeapsAtAnUnknownEdge() {
        var work = new BlazeHunt();
        var upper = new ThreatInfo(2, ThreatKind.BLAZE, .5, 66, 8, 0,0,0,7.6,0,false,false,false,0);
        CellProbe stair = (x,y,z) -> x != 0 || y < (z >= 1 ? 66 : 65) ? SOLID : PASSABLE;
        var hazards = List.of(upper);
        var shielded = work.choose(1,HERE,0,upper,20,7,null,hazards,true,true,stair,p->true,p->false);
        assertEquals(GUARD, shielded.action());
        assertNull(shielded.step());
        var climb = work.choose(20,HERE,0,upper,20,7,null,hazards,false,false,stair,p->true,p->false);
        assertNotNull(climb);
        assertTrue(climb.step().jump());
        assertTrue(climb.step().dz() > .99);
        for (var edge : List.of(HAZARD, UNKNOWN, PASSABLE, WATER)) {
            CellProbe unsafe = (x,y,z) -> z == 2 && y < 66 ? edge : stair.probe(x,y,z);
            assertNull(work.choose(21,HERE,0,upper,20,7,null,hazards,false,false,unsafe,p->true,p->false));
        }
    }
}
