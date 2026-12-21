package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static io.gameharness.survival.CombatPlanner.TacticalAction.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class PolarBearSafetyTest {
    private static final BlockPos START = new BlockPos(-14, 64, 0);
    private static final BlockPos END = new BlockPos(14, 64, 0);
    private static final Vec3d PLAYER = new Vec3d(.5, 64, .5);
    private static final Box ADULT = new Box(2, 64, 0, 3.4, 65.4, 1.4);
    private static final Box CUB = new Box(1, 64, 0, 1.7, 64.7, .7);
    private final Perception sight = new Perception(null, false);
    private final PolarBearSafety bears = sight.bears;

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    @Test void onlyTheAdultThatActuallyHitUsCanBecomeATarget() {
        bears.beginTick(10);
        bears.observe(10, 4, ADULT, false, false, PLAYER);
        bears.observe(10, 7, CUB, true, true, PLAYER);
        bears.finishScan();
        assertNull(bears.warning());
        assertFalse(bears.attacker(10, 4, false, false, 4));
        for (String cause : List.of("fall", "on_fire", "arrow", "unknown", "sting")) {
            bears.hit(10, cause, 4, 4);
        }
        bears.hit(10, "mob_attack", 4, 8);
        bears.hit(10, "mob_attack", 7, 7);
        assertFalse(bears.attacker(10, 4, false, true, 4));
        assertFalse(bears.attacker(10, 7, true, true, 1));
        for (int tick = 15; tick < 95; tick += 20) {
            bears.beginTick(tick);
            bears.hit(tick, "mob_attack", 4, 4);
            assertTrue(bears.attacker(tick, 4, false, false, 4), "warning drops on contact");
            assertTrue(bears.attacker(tick + 18, 4, false, true, 9));
            assertFalse(bears.attacker(tick, 5, false, true, 4));
            assertFalse(bears.attacker(tick, 4, false, true, 100));
        }
        assertFalse(bears.attacker(88, 4, false, false, 4), "calmed");
        bears.beginTick(116);
        assertFalse(bears.attacker(116, 4, false, true, 4), "old injury");
    }

    @Test void aWarningCallsForASafeStepWithoutAuthorizingASwing() {
        bears.observe(10, 4, ADULT, false, true, PLAYER);
        assertNotNull(bears.warning());
        assertFalse(bears.attacker(10, 4, false, true, 4));
        CombatPlanner.CellProbe flat = (x,y,z) -> y < 64 ? SOLID : PASSABLE;
        for (int yaw : List.of(-75, 0, 45, 122)) {
            var step = SurvivalReflexes.bearBackstep(PLAYER, yaw, bears.warning(), flat);
            assertNotNull(step);
            assertTrue(step.dx() < -.5, "retreat even with a sideways view");
        }
        // Before the first hit the short combat sweep may still be cold.
        var single = SurvivalReflexes.bearBackstep(PLAYER, 0, bears.warning(),
            (x,y,z) -> x >= -1 && x <= 0 && z == 0 ? flat.probe(x,y,z) : UNKNOWN);
        assertNotNull(single);
        assertEquals(-1, single.dx(), 1e-6);
        assertFalse(single.runout());
        assertNull(SurvivalReflexes.bearBackstep(PLAYER, 0, bears.warning(),
            (x,y,z) -> x < 1 ? HAZARD : flat.probe(x,y,z)));
        bears.beginTick(11);
        assertNull(bears.warning(), "no live steering toward an occluded animal");
    }

    @Test void aMeleeHitPreemptsWorkAndKeepsCombatAndEscapeGates() {
        var threat = new CombatPlanner.ThreatInfo(4, CombatPlanner.ThreatKind.MELEE_OTHER,
            2.5, 64, .5, 0, 0, 0, 2, 0, false, false, false, 0);
        assertTrue(SurvivalReflexes.shouldPreemptForThreat(threat, true, true, 14));
        assertEquals(FLEE, defense(threat, 1, false));
        assertEquals(FIGHT, defense(threat, 8, false));
        assertEquals(FIGHT, defense(threat, 1, true));
    }

    private CombatPlanner.TacticalAction defense(CombatPlanner.ThreatInfo threat, double weapon, boolean trapped) {
        var ctx = new CombatPlanner.CombatContext(14, 20, 20, false, weapon, false, false, 0,
            0, false, trapped, trapped ? -100 : 15, CombatPlanner.CombatStance.AUTO, List.of(threat), false);
        assertEquals(CREEPER_BLOCK, PolarBearSafety.defend(ctx, CREEPER_BLOCK));
        return PolarBearSafety.defend(ctx, CombatPlanner.decideAction(ctx));
    }

    private void terrain(int width) {
        for (int x = -15; x <= 15; x++) for (int z = -width; z <= width; z++) {
            var p = new BlockPos(x, 64, z);
            sight.recordObserved(p.down(), Blocks.STONE.getDefaultState(), false);
            sight.recordObserved(p, Blocks.AIR.getDefaultState(), false);
            sight.recordObserved(p.up(), Blocks.AIR.getDefaultState(), false);
        }
    }

    private Pathfinder.Plan path() {
        return new Pathfinder().search(sight, null, START, Pathfinder.Goal.near(END, 0),
            new Pathfinder.Options(false, false, false, false, false, true, 1, 0));
    }

    @Test void aWitnessedFamilyChangesTheRouteBeforeEnteringDefenseRange() {
        terrain(14);
        var route = new RouteExecutor(null, null, sight);
        bears.observe(10, 4, ADULT, false, false, PLAYER);
        bears.observe(10, 7, CUB.offset(0, 7, 0), true, false, PLAYER);
        bears.finishScan();
        var straight = path();
        assertTrue(straight.complete());
        assertTrue(straight.steps().stream().allMatch(s -> s.to().getZ() == 0));
        route.setPlan(straight);
        bears.observe(11, 7, CUB, true, false, PLAYER);
        bears.finishScan();
        assertTrue(straight.steps().stream().anyMatch(route::newlyExposed));
        var detour = path();
        assertTrue(detour.complete());
        assertTrue(detour.steps().stream().allMatch(s -> s.to().getSquaredDistance(ADULT.getCenter()) >= 100));
        assertTrue(detour.steps().stream().allMatch(s -> s.to().getSquaredDistance(CUB.getCenter()) >= 25));
        route.setPlan(detour);
        assertFalse(detour.steps().stream().anyMatch(route::newlyExposed));
        bears.beginTick(72);
        bears.finishScan();
        assertTrue(bears.families().isEmpty());
    }

    @Test void aSolePassageIsStillUsableAndAVisitChangeClearsTheEvidence() {
        sight.enterDimension(World.OVERWORLD);
        terrain(0);
        bears.observe(10, 4, ADULT, false, true, PLAYER);
        bears.observe(10, 7, CUB, true, false, PLAYER);
        bears.hit(10, "mob_attack", 4, 4);
        bears.finishScan();
        assertFalse(bears.families().isEmpty());
        assertTrue(path().complete());
        sight.enterDimension(World.NETHER);
        assertTrue(bears.families().isEmpty());
        assertNull(bears.warning());
        assertFalse(bears.attacker(11, 4, false, true, 9));
    }
}
