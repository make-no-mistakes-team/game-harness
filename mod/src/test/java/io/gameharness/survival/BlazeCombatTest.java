package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;
import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.inventory.SimpleInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class BlazeCombatTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private static final CellProbe FLOOR = (x, y, z) -> y < 0 ? SOLID : PASSABLE;
    private static final Vec3d HERE = new Vec3d(.5, 0, .5);

    private static ThreatInfo blaze(int id, double z, double y, boolean lit, int age) {
        return new ThreatInfo(id, ThreatKind.BLAZE, .5, y, z + .5, 0, 0, 0,
            Math.hypot(z, y), 0, false, lit, age > 0, age);
    }

    private static CombatContext fighter(float hp, double weapon, boolean shield, boolean shot, ThreatInfo... threats) {
        return new CombatContext(hp, 20, 20, true, weapon, shield, shield, 8, 24, true,
            false, 12, CombatStance.AUTO, List.of(threats), shot);
    }

    @Test void coolingDuringTheFlightDoesNotTurnTheFinalBlockIntoAForcedRetreat() {
        var pursuit = new CombatPursuit();
        var attacker = blaze(21, 13, 2, true, 0);
        var cool = blaze(21, 13, 2, false, 0);
        var shot = HERE.add(0, 1, 5);
        var hazards = List.of(cool);
        pursuit.watchFire(50, HERE, List.of(attacker), shot, shot);
        var contacts = SurvivalReflexes.combatContacts(hazards, 0, 0, 0, false, false, 20, FLOOR);
        assertTrue(contacts.isEmpty());
        pursuit.watchFire(51, HERE, contacts, shot, shot);
        assertEquals(TacticalAction.SHIELD_HOLD, decideAction(fighter(20, 8, true, true)));
        assertTrue(pursuit.blaze.finishGuard(51, hazards, CombatStance.AUTO, 20, false, true));
        assertFalse(pursuit.blaze.finishGuard(51, hazards, CombatStance.AUTO, 20, true, true));
        assertFalse(pursuit.blaze.finishGuard(51, hazards, CombatStance.FLEE, 20, false, true));
        assertFalse(pursuit.blaze.finishGuard(51, hazards, CombatStance.AUTO, 20, false, false));
        assertFalse(pursuit.blaze.finishGuard(51, hazards, CombatStance.AUTO, 12, false, true));
        assertFalse(pursuit.blaze.finishGuard(51, List.of(cool, blaze(2, 15, 0, true, 0)),
            CombatStance.AUTO, 20, false, true));
        assertFalse(pursuit.blaze.finishGuard(67, hazards, CombatStance.AUTO, 20, false, true));
    }

    @Test void guardTheActualVolleyThenResumeTravelWithoutShoppingForCover() {
        var fire = new CombatPursuit();
        var cool = blaze(21, 24, 0, false, 0);
        var lit = blaze(21, 24, 0, true, 0);
        assertNull(BlazeVolley.crossing(List.of(lit, blaze(2, 15, 0, false, 0))));
        assertNull(BlazeVolley.crossing(List.of(lit, blaze(2, 24, 0, true, 0))));
        assertFalse(RangedCover.needsBlocks(List.of(cool), true, false));
        assertTrue(RangedCover.needsBlocks(List.of(cool), true, true));
        assertFalse(RangedCover.needsBlocks(List.of(), true, true));
        for (int tick = 0; tick <= 120; tick++) {
            var shooter = tick < 5 || tick >= 83 ? cool : lit;
            var crossing = BlazeVolley.crossing(List.of(shooter));
            assertNotNull(crossing);
            var shot = tick == 70 || tick == 76 || tick == 82 ? HERE.add(0, 1, 5) : null;
            fire.watchFire(tick, HERE, shooter == lit ? List.of(shooter) : List.of(), shot, shot, crossing);
            assertEquals(tick >= 43 && tick < 107, fire.blaze.guardingCrossing(tick, crossing, shot != null));
        }
        fire.reset();
        fire.watchFire(200, HERE, List.of(lit), null);
        assertTrue(fire.blaze.guardingCrossing(200, lit, false));
    }

    @Test void newlyLaunchedFireballsAreSlowerThanArrowsButMustBeApproaching() {
        var velocity = new Vec3d(0, 0, -.1);
        var toward = new Vec3d(0, -.5, -12);
        assertTrue(Perception.approaching(velocity, toward, true));
        assertFalse(Perception.approaching(velocity, toward, false));
        assertFalse(Perception.approaching(velocity.negate(), toward, true));
        assertFalse(Perception.approaching(Vec3d.ZERO, toward, true));
        assertFalse(Perception.approaching(velocity, new Vec3d(14, 0, -1), true));
        assertFalse(Perception.approaching(velocity, toward.multiply(2), true));
        assertTrue(Perception.approaching(velocity.multiply(14), toward, false));
    }

    @Test void onlyAWitnessedIgnitionGivesTimeToDrawBeforeRaisingTheShield() {
        var fire = new CombatPursuit();
        var resting = blaze(21, 12, 0, false, 0);
        var lit = blaze(21, 12, 0, true, 0);
        fire.watchFire(5, HERE, List.of(lit), null);
        assertFalse(fire.opening(5));
        assertTrue(fire.blaze.guardStrike(5, lit));
        fire.watchFire(90, HERE, List.of(resting), null);
        fire.watchFire(91, HERE, List.of(lit), null);
        for (int tick = 92; tick < 121; tick++) {
            fire.watchFire(tick, HERE, List.of(lit), null);
            assertTrue(fire.blaze.canDraw(tick, lit, 0, true));
            assertTrue(SurvivalReflexes.attackAllowed(lit, true, 18, false, fire.opening(tick), false));
        }
        fire.watchFire(121, HERE, List.of(lit), null);
        assertFalse(fire.blaze.canDraw(121, lit, 0, true));
        assertTrue(fire.blaze.canDraw(121, lit, 15, true));
        for (int tick = 122; tick <= 141; tick++) fire.watchFire(tick, HERE, List.of(lit), null);
        assertFalse(fire.opening(141));
        assertFalse(fire.blaze.canDraw(141, lit, 20, true));
        assertTrue(fire.blaze.guardStrike(141, lit));
        assertFalse(fire.blaze.guardStrike(141, blaze(21, 1.8, 0, true, 0)),
            "a lit Blaze can stay lit while relying on melee");
    }

    @Test void gapsBetweenFireballsNeverCreateAnArcherReloadOrLoseTheBearing() {
        var fire = new CombatPursuit();
        var lit = blaze(3, 10, 0, true, 0);
        var resting = blaze(3, 10, 0, false, 0);
        var point = HERE.add(0, 1.4, 6);
        for (int tick = 30; tick <= 57; tick++) {
            var shot = tick == 30 || tick == 36 || tick == 42 ? point : null;
            fire.watchFire(tick, HERE, tick < 35 ? List.of(lit) : tick < 48 ? List.of() : List.of(resting), shot, shot);
            assertEquals(point, fire.blaze.bearing(tick));
            assertFalse(fire.opening(tick));
            assertTrue(fire.blaze.guardStrike(tick, resting));
        }
        fire.watchFire(58, HERE, List.of(resting), null);
        assertNull(fire.blaze.bearing(58));
        assertTrue(fire.blaze.canDraw(58, resting, 0, true));
        fire.watchFire(59, HERE, List.of(lit), point, point);
        fire.reset();
        assertNull(fire.blaze.bearing(60));
        assertFalse(fire.opening(60));
    }

    @Test void losingSightOrSeeingAnotherShooterInvalidatesTheOpening() {
        var fire = new CombatPursuit();
        var resting = blaze(3, 12, 0, false, 0);
        var lit = blaze(3, 12, 0, true, 0);
        var second = blaze(4, 12, 0, true, 0);
        fire.watchFire(10, HERE, List.of(resting), null);
        fire.watchFire(11, HERE, List.of(lit), null);
        assertTrue(fire.opening(11));
        assertFalse(fire.blaze.canDraw(11, second, 20, true));
        fire.watchFire(12, HERE, List.of(lit, second), null);
        assertFalse(fire.opening(12));
        fire.watchFire(13, HERE, List.of(lit), null);
        assertFalse(fire.opening(13));
        fire.watchFire(14, HERE, List.of(resting), null);
        for (int tick = 15; tick <= 25; tick++) {
            fire.watchFire(tick, HERE, List.of(resting), null);
            assertFalse(fire.opening(tick), "a last projectile could still be airborne");
        }
        fire.watchFire(26, HERE, List.of(resting), null);
        assertTrue(fire.opening(26));
        fire.watchFire(27, HERE, List.of(blaze(3, 12, 0, false, 1)), null);
        fire.watchFire(28, HERE, List.of(lit), null);
        assertFalse(fire.opening(28));
    }

    @Test void distantColdQuarryNeedsAnOrderAndTheDropStillNeedsAnInventoryGain() {
        var order = new TaskRunner.Task("hunt", TaskRunner.TaskKind.HUNT_ENTITY, "minecraft:blaze", 1, null, true, "model");
        var loot = new LootOrder(order, item -> 3, 10);
        var quarry = blaze(3, 15, 0, false, 0);
        var old = blaze(3, 15, 0, false, 2);
        var sightings = List.of(quarry, old, blaze(4, 22, 0, false, 0), blaze(5, 32, 0, false, 0));
        assertTrue(SurvivalReflexes.combatContacts(sightings, 0, 0, 0, false, false, 20, FLOOR).isEmpty());
        var contacts = SurvivalReflexes.combatContacts(sightings, 0, 0, 0, false, false, 20, FLOOR, BlazeVolley.hunting(order));
        assertEquals(List.of(quarry), contacts);
        var charging = blaze(4, 22, 0, true, 0);
        assertEquals(List.of(charging), SurvivalReflexes.combatContacts(List.of(quarry, charging),
            0, 0, 0, false, false, 20, FLOOR, true));
        var fire = new CombatPursuit();
        fire.watchFire(11, HERE, contacts, null);
        assertTrue(fire.blaze.canDraw(11, quarry, 0, true));
        assertFalse(fire.blaze.canDraw(11, old, 20, true));
        loot.seeQuarry(3, HERE.add(0, 0, 15), 11);
        loot.defense(11);
        assertNotNull(loot.lookAfterDefense(HERE, 13));
        loot.sight(Items.BLAZE_ROD, 18, HERE.add(0, 0, 15), 14, item -> 3);
        assertFalse(loot.acquired(item -> 3, 14));
        assertTrue(loot.acquired(item -> item == Items.BLAZE_ROD ? 4 : 3, 40));
        var distant = blaze(3, 21, 0, false, 0);
        fire.watchFire(41, HERE, List.of(distant), null);
        assertTrue(fire.blaze.canDraw(41, distant, 0, false));
        assertFalse(fire.blaze.canDraw(41, distant, 0, true));
    }

    @Test void dangerInterruptsChoresAndAnArmedApproachStopsForAFlightOrCrossfire() {
        var lit = blaze(3, 21, 0, true, 0);
        assertTrue(SurvivalReflexes.shouldPreemptForThreat(lit, false, false, 20));
        assertFalse(safeToBurrow(List.of(lit), false));
        assertFalse(canFinishBite(.5, 0, .5, List.of(lit), FLOOR, 32, false));
        assertEquals(TacticalAction.SHIELD_ADVANCE, decideAction(fighter(18, 8, true, false, lit)));
        assertEquals(TacticalAction.SHIELD_HOLD, decideAction(fighter(18, 8, true, true, lit)));
        assertEquals(TacticalAction.FLEE, decideAction(fighter(18, 8, false, true, lit)));
        assertEquals(TacticalAction.FLEE, decideAction(fighter(8, 8, true, false, lit)));
        assertEquals(TacticalAction.FLEE, decideAction(fighter(20, 4, true, false, lit)));
        assertEquals(TacticalAction.FLEE, decideAction(fighter(20, 8, true, false, lit, blaze(9, 8, 0, true, 0))));
        assertEquals(TacticalAction.RUSH, decideAction(fighter(20, 8, false, false, blaze(3, 6, 0, false, 0))));
        assertEquals(TacticalAction.FIGHT, decideAction(fighter(18, 8, true, false, blaze(3, 2, 0, true, 0))));
    }

    @Test void approachNeedsWitnessedTreadsAndAReachableFinalStance() {
        var low = blaze(3, 8, 0, true, 0);
        var high = blaze(3, 8, 5, true, 0);
        assertNotNull(approach(.5, 0, .5, 0, low, List.of(low), FLOOR, false, 1));
        assertNull(approach(.5, 0, .5, 0, high, List.of(high), FLOOR, true, 1));
        for (var hole : List.of(HAZARD, UNKNOWN, PASSABLE, WATER)) {
            CellProbe unsafe = (x, y, z) -> z == 1 && y < 0 ? hole : FLOOR.probe(x, y, z);
            assertNull(approach(.5, 0, .5, 0, low, List.of(low), unsafe, false, 1));
            var close = blaze(3, 4, 0, true, 0);
            CellProbe gap = (x, y, z) -> z == 2 && y < 0 ? hole : FLOOR.probe(x, y, z);
            assertNull(approach(.5, 0, .5, 0, close, List.of(close), gap, false, 1));
        }
        CellProbe fire = (x, y, z) -> z == 1 && y == 0 ? HAZARD : FLOOR.probe(x, y, z);
        assertNull(approach(.5, 0, .5, 0, low, List.of(low), fire, false, 1));
        var near = blaze(3, 2.7, 0, true, 0);
        assertNotNull(meleeStep(.5, 0, .5, 0, near, List.of(near), FLOOR, 2.4, .5f, false, 1));
        assertNull(meleeStep(.5, 0, .5, 0, near, List.of(near), fire, 2.4, .5f, false, 1));
    }

    @Test void swordSweepAtAClearCrosshairCanStillHitANeutralNeighbor() {
        var target = new Box(0, 0, 0, .6, 1.8, .6);
        assertTrue(CombatWeapon.sweepRisk(target, target.offset(1.3, 0, 0), 6));
        assertFalse(CombatWeapon.sweepRisk(target, target.offset(1.3, 0, 0), 12));
        assertFalse(CombatWeapon.sweepRisk(target, target.offset(0, 3, 0), 6));
        var bar = new SimpleInventory(9);
        bar.setStack(0, new ItemStack(Items.DIAMOND_SWORD));
        bar.setStack(1, new ItemStack(Items.LAVA_BUCKET));
        assertEquals(-1, CombatWeapon.singleTargetSlot(bar));
        bar.setStack(5, new ItemStack(Items.IRON_PICKAXE));
        bar.setStack(7, new ItemStack(Items.STONE_AXE));
        assertEquals(7, CombatWeapon.singleTargetSlot(bar));
    }
}
