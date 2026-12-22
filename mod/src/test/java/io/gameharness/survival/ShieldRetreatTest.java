package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;
import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.SlabBlock;
import net.minecraft.block.enums.SlabType;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class ShieldRetreatTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private static final Vec3d HERE = new Vec3d(.5, 64, .5);
    private static final CellProbe FIELD = (x, y, z) -> y < 64 ? SOLID : PASSABLE;
    private final ShieldRetreat escape = new ShieldRetreat();
    private final RetreatCourse course = new RetreatCourse();

    private static ThreatInfo archer(int id, Vec3d origin, double x, double z) {
        double distance = Math.hypot(origin.x - x, origin.z - z);
        return new ThreatInfo(id, ThreatKind.SKELETON, x, 64, z, 0, 0, 0, distance,
            0, false, true, false, 0);
    }

    private static List<ThreatInfo> flank(Vec3d pos, double drift) {
        return List.of(archer(1, pos, .5, 1.6 - drift),
            archer(2, pos, -4.5, 5.5 - drift), archer(3, pos, 6.5, 6.5 - drift));
    }

    private static final Vec3d EDGE = new Vec3d(.701, 64, .99);
    private static final CellProbe CORNER = (x, y, z) -> {
        if (x < 0 || z < 0 || x == 2 && z == 1) return SOLID;
        if (x == 1 && z >= 1) return y < (z == 1 ? 64 : 65) ? SOLID : PASSABLE;
        return PASSABLE;
    };

    private static ThreatInfo lowerArcher(Vec3d pos, float yaw) {
        double angle = Math.toRadians(yaw);
        var at = EDGE.add(-4.6 * Math.sin(angle), -4, 4.6 * Math.cos(angle));
        return new ThreatInfo(7, ThreatKind.SKELETON, at.x, at.y, at.z,
            0, 0, 0, at.distanceTo(pos), 0, false, true, false, 0);
    }

    @Test void aHeelAcrossTwoDropsCanRecenterAndClimbBetweenShots() {
        for (float yaw : new float[]{0, -8, 41, 89}) {
            var pos = EDGE;
            var route = new ShieldRetreat();
            var fire = new CombatPursuit();
            java.util.function.Function<BlockPos, BlockState> terrain = p ->
                (CORNER.probe(p.getX(), p.getY(), p.getZ()) == SOLID ? Blocks.STONE : Blocks.AIR).getDefaultState();
            var guard = new FootingGuard(terrain, terrain);
            var initial = List.of(lowerArcher(pos, yaw));
            assertTrue(evaluateEscapeBearings(pos.x, 64, pos.z, initial, CORNER).trapped());
            assertNull(RangedCover.screenedStep(pos, yaw, initial, CORNER, p -> false, course));
            assertNull(escapeStep(pos.x, 64, pos.z, yaw, initial, CORNER, course, true));
            boolean climbed = false;
            for (int tick = 0; tick < 90; tick++) {
                var archer = lowerArcher(pos, yaw);
                var threats = List.of(archer);
                var flight = tick % 60 == 40 ? new Vec3d(archer.x(), 64, archer.z()) : null;
                fire.watchFire(tick, pos, threats, flight);
                boolean opening = fire.opening(tick, 8);
                var step = route.recoverEdge(tick, pos, yaw, threats, CORNER,
                    evaluateEscapeBearings(pos.x, 64, pos.z, threats, CORNER).trapped(), opening);
                assertNotNull(step, "yaw " + yaw + " tick " + tick + " at " + pos);
                var veto = guard.check(pos, Vec3d.ZERO, step.dx(), step.dz(), false, step.jump(), null, true, 20);
                assertNotEquals(FootingGuard.Action.BRAKE, veto);
                assertFalse(step.runout());
                if (step.jump()) {
                    assertTrue(opening);
                    assertTrue(veto == FootingGuard.Action.FREE || veto == FootingGuard.Action.WALK);
                    assertEquals(new BlockPos(1, 64, 1), BlockPos.ofFloored(pos));
                    course.expectLanding(pos, step, tick);
                    assertTrue(course.airControl(pos.add(0, .4, 0), Vec3d.ZERO, tick + 1).z > 0);
                    var landing = pos.add(step.dx(), 1, step.dz());
                    assertEquals(new BlockPos(1, 65, 2), BlockPos.ofFloored(landing));
                    assertNull(route.recoverEdge(tick + 10, landing, yaw, threats, CORNER, false, true));
                    climbed = true;
                    break;
                }
                double speed = opening ? .06 : .013;
                pos = pos.add(step.dx() * speed, 0, step.dz() * speed);
                assertTrue(pos.x + .3 > 1 && pos.z + .3 > 1, "never lose the supporting corner");
            }
            assertTrue(climbed);
        }
    }

    @Test void aSingleSideLipAllowsACorrectionButStandingStillCannotRenewIt() {
        var pos = new Vec3d(2.27, 64, 1.5);
        var archer = lowerArcher(pos, 90);
        var lone = List.of(archer);
        CellProbe shelf = (x, y, z) -> x == 1 && y < 64 ? SOLID : PASSABLE;
        var step = escape.recoverEdge(0, pos, 90, lone, shelf, true, false);
        assertNotNull(step);
        assertTrue(step.dx() < -.99 && !step.jump());
        for (int tick = 1; tick <= 120; tick++) {
            var next = escape.recoverEdge(tick, pos, 90, lone, shelf, true, tick % 40 < 10);
            if (tick >= 20) assertNull(next);
        }
        escape.reset();
        var other = new ThreatInfo(1, ThreatKind.BLAZE, 0, 60, 6, 0, 0, 0, 7, 0, false, true, false, 0);
        assertNull(escape.recoverEdge(121, pos, 90, List.of(other), shelf, true, true));
    }

    @Test void noEdgeTransferOverAGapIntoAChangedBodyCellOrDuringCrossfire() {
        var archer = lowerArcher(EDGE, 0);
        var lone = List.of(archer);
        assertNull(escape.recoverEdge(0, EDGE.add(-.01, 0, 0), 0, lone, CORNER, true, true));
        assertNull(escape.recoverEdge(1, EDGE, 0, List.of(archer, archer(9, EDGE, 0, 2)), CORNER, true, true));
        assertNull(escape.recoverEdge(2, EDGE, 0, lone, FIELD, true, true));
        assertNull(escape.recoverEdge(3, EDGE, 0, lone, CORNER, false, true));
        assertNotNull(escape.recoverEdge(4, EDGE, 0, lone, CORNER, true, false));
        for (var bad : List.of(HAZARD, UNKNOWN, PASSABLE, WATER)) {
            CellProbe broken = (x, y, z) -> x == 1 && z == 1 && y == 63 ? bad : CORNER.probe(x, y, z);
            assertNull(escape.recoverEdge(5, EDGE, 0, lone, broken, true, true));
        }
        CellProbe fire = (x, y, z) -> x == 1 && z == 0 && y == 64 ? HAZARD : CORNER.probe(x, y, z);
        assertNull(escape.recoverEdge(6, EDGE, 0, lone, fire, true, false));
    }

    @Test void aSingleLostUpdateAfterRecenteringDoesNotStrandTheClimb() {
        var lone = List.of(lowerArcher(EDGE, 0));
        var center = new Vec3d(1.5, 64, 1.5);
        assertNotNull(escape.recoverEdge(0, EDGE, 0, lone, CORNER, true, false));
        assertNull(escape.recoverEdge(1, center, 0, lone, CORNER, true, false));
        // A brief interruption for a swap or a missed sighting can span the reload.
        var rise = escape.recoverEdge(5, center, 0, lone, CORNER, true, true);
        assertNotNull(rise);
        assertTrue(rise.jump() && rise.dz() > .99);
        assertNull(escape.recoverEdge(32, center, 0, lone, CORNER, true, true));
    }

    @Test void aCenteredHeelStillNeedsAnOpeningHeadroomAndRunoutToJump() {
        var lone = List.of(lowerArcher(EDGE, 0));
        var center = new Vec3d(1.5, 64, 1.5);
        assertNotNull(escape.recoverEdge(0, EDGE, 0, lone, CORNER, true, false));
        assertNull(escape.recoverEdge(1, center, 0, lone, CORNER, true, false));
        CellProbe ceiling = (x, y, z) -> x == 1 && z == 1 && y == 66 ? SOLID : CORNER.probe(x, y, z);
        assertNull(escape.recoverEdge(2, center, 0, lone, ceiling, true, true));
        CellProbe missing = (x, y, z) -> z == 3 ? UNKNOWN : CORNER.probe(x, y, z);
        assertNull(escape.recoverEdge(3, center, 0, lone, missing, true, true));
        assertTrue(escape.recoverEdge(4, center, 0, lone, CORNER, true, true).jump());
        escape.reset();
        assertNull(escape.recoverEdge(5, center, 0, lone, CORNER, true, true));
    }

    @Test void sustainedGuardUsesTheActualKeyBearingAndOpensDistanceThroughSeveralVolleys() {
        Vec3d pos = HERE;
        int openings = 0, lastOpening = -100;
        boolean movingFree = false;
        int guarded = 0;
        // A deterministic movement model. The nearest archer follows at a
        // slow strafe while drawing. Feed each resulting pose to the next tick.
        for (int tick = 0; tick < 120; tick++) {
            var pack = flank(pos, .026 * tick);
            int age = tick % 40;
            boolean arrow = age >= 20 && age < 26;
            float yaw = (float) (Math.sin(tick * .1) * 16);
            boolean pressed = escape.pressured(tick, pos, pack, arrow);
            var lane = pressed ? escape.choose(pos, yaw, pack, FIELD, p -> false, course) : null;
            var ordinary = evaluateEscapeBearings(pos.x, 64, pos.z, pack, FIELD, course, yaw);
            var input = pressed ? lane.input() : escapeInput(pos.x, 64, pos.z, yaw, ordinary, pack, FIELD);
            assertNotNull(input);
            assertTrue(input.dz() < -.6, "a close archer must not turn a retreat into a charge");
            double key = (Math.toDegrees(Math.atan2(-input.dx(), input.dz())) - yaw) / 45;
            assertEquals(Math.rint(key), key, .00001);
            boolean safe = ShieldRetreat.lull(pack, arrow, t -> age + t.entityId() - 1);
            boolean free = pressed && escape.release(tick, safe && lane.depth() >= 2 && !input.jump());
            if (free && !movingFree) {
                assertTrue(tick - lastOpening >= 24);
                lastOpening = tick;
                openings++;
            }
            if (arrow) assertFalse(free);
            if (!free) guarded++;
            movingFree = free;
            if (!free) course.guard(tick, new Vec3d(.5, 65, 1.6 - .026 * tick));
            var route = pressed ? new EscapeAssessment(input.dx(), input.dz(), lane.score(), 1, false) : ordinary;
            course.follow(route, tick, pos.x, pos.z, true);
            pos = pos.add(input.dx() * (free ? .18 : .04), 0, input.dz() * (free ? .18 : .04));
        }
        assertEquals(3, openings);
        assertTrue(guarded >= 100);
        assertTrue(HERE.z - pos.z >= 6);
        assertTrue(flank(pos, .026 * 120).getFirst().dist() > 4,
            "the closest gap must grow, not merely the distance walked");
    }

    @Test void shieldedRetreatOnRecessedGroundDoesNotJumpOutFromBehindTheCorner() {
        var at = HERE.add(0, -.125, 0);
        var group = List.of(archer(1, at, .5, 9.5));
        var lane = escape.choose(at, 0, group, FIELD, p -> false, course);
        assertNotNull(lane);
        assertFalse(lane.input().jump());
        var footing = RangedCover.groundedFeet(at, FIELD);
        var retreat = evaluateEscapeBearings(at.x, footing.getY(), at.z, group, FIELD);
        var keys = escapeInput(at.x, footing.getY(), at.z, 0, retreat, group, FIELD);
        assertNotNull(keys);
        assertTrue(keys.dz() < -.9 && !keys.jump());
        var falseRise = escapeInput(at.x, BlockPos.ofFloored(at).getY(), at.z, 0, retreat, group, FIELD);
        assertTrue(falseRise.jump(), "the raw block column creates a spurious hop");
        CellProbe stair = (x,y,z) -> y < (z < 0 ? 65 : 64) ? SOLID : PASSABLE;
        var realRise = escapeInput(at.x, footing.getY(), at.z, 0, retreat, group, stair);
        assertTrue(realRise.jump());
    }

    @Test void aDisplacementWithoutSeparationDoesNotResetThePressureClock() {
        for (int tick = 0; tick < 32; tick++) {
            var pos = HERE.add(tick * .12, 0, 0);
            var pack = List.of(archer(1, pos, pos.x - 2, 8), archer(2, pos, pos.x + 2, 8));
            assertEquals(tick >= 18, escape.pressured(tick, pos, pack, false));
        }
        var farther = HERE.add(4, 0, -4);
        assertFalse(escape.pressured(32, farther, List.of(archer(1, farther, 0, 8), archer(2, farther, 7, 8)), false));
        escape.reset();
        assertFalse(escape.pressured(33, HERE, List.of(archer(4, HERE, 0, 9)), false));
    }

    @Test void aSideLaneWithActualTwoHighCoverCanBeatAnExposedBackpedal() {
        var pack = List.of(archer(1, HERE, -.5, 8.5), archer(2, HERE, 1.5, 8.5));
        Predicate<BlockPos> wall = p -> p.getX() >= 2 && p.getZ() == 1 && p.getY() >= 64 && p.getY() <= 65;
        CellProbe field = (x, y, z) -> wall.test(new BlockPos(x, y, z)) ? SOLID : FIELD.probe(x, y, z);
        var lane = escape.choose(HERE, 0, pack, field, wall, course);
        assertNotNull(lane);
        assertEquals(2, lane.screened());
        assertTrue(lane.input().dx() > .6 && lane.input().dz() <= .001);
        var landing = lane.destination();
        assertTrue(landing.x >= 2 && lane.gain() >= 0);
        for (var t : pack) {
            assertTrue(ShieldRetreat.screened(landing, t, wall));
            assertFalse(ShieldRetreat.screened(landing, t, p -> wall.test(p) && p.getY() == 64));
        }
        assertFalse(SurvivalReflexes.isSolidWall(Blocks.STONE_STAIRS.getDefaultState()));
        assertFalse(SurvivalReflexes.isSolidWall(Blocks.STONE_SLAB.getDefaultState()));
        assertTrue(SurvivalReflexes.isSolidWall(Blocks.STONE.getDefaultState()));
    }

    @Test void fullWalkingSupportIsNotSufficientToSealAShelter() {
        var feet = BlockPos.ofFloored(HERE);
        var stone = Blocks.STONE.getDefaultState();
        assertTrue(SurvivalReflexes.sealedAt(feet, p -> stone));
        for (var gap : List.of(feet.north(), feet.east().up(), feet.up(2), feet.down())) {
            for (var block : List.of(Blocks.STONE_STAIRS, Blocks.STONE_SLAB, Blocks.OAK_TRAPDOOR, Blocks.OAK_FENCE)) {
                assertFalse(SurvivalReflexes.sealedAt(feet, p -> gap.equals(p) ? block.getDefaultState() : stone));
            }
        }
    }

    @Test void aRoofedCornerMustNotCloseItsOnlyExitOnATopSlab() {
        var feet = BlockPos.ofFloored(HERE);
        var slab = Blocks.STONE_SLAB.getDefaultState().with(SlabBlock.TYPE, SlabType.TOP);
        assertTrue(Perception.isSolidSupport(slab), "the tread is walkable");
        assertFalse(SurvivalReflexes.isSolidWall(slab));
        var stone = Blocks.STONE.getDefaultState();
        var air = Blocks.AIR.getDefaultState();
        var corner = new HashMap<BlockPos, BlockState>();
        corner.put(feet.down(), slab);
        corner.put(feet.south(), air);
        corner.put(feet.south().up(), air);
        CellProbe observed = (x, y, z) -> {
            var block = corner.getOrDefault(new BlockPos(x, y, z), stone);
            return SurvivalReflexes.isSolidWall(block) ? SOLID : block.isAir() ? PASSABLE : UNKNOWN;
        };
        for (boolean diggable : List.of(false, true)) {
            assertEquals(ShelterMode.NONE, chooseShelterMode(0, feet.getY(), 0, 12, true, diggable, observed));
        }
        assertFalse(SurvivalReflexes.canBuildBoxAt(feet, p -> corner.getOrDefault(p, stone)));

        corner.put(feet.down(), stone);
        assertEquals(ShelterMode.BOX_OR_CORNER, chooseShelterMode(0, feet.getY(), 0, 2, false, false, observed));
        assertTrue(SurvivalReflexes.canBuildBoxAt(feet, p -> corner.getOrDefault(p, stone)));
        for (var changed : List.of(feet.down(), feet.up(2), feet.east(), feet.west().up())) {
            corner.put(changed, slab);
            assertFalse(SurvivalReflexes.canBuildBoxAt(feet, p -> corner.getOrDefault(p, stone)),
                "a changed wall, cap or floor must stop closure before the exit is lost");
            assertEquals(ShelterMode.NONE, chooseShelterMode(0, feet.getY(), 0, 12, false, false, observed));
            if (!changed.equals(feet.down())) {
                assertEquals(ShelterMode.BURROW_DOWN, chooseShelterMode(0, feet.getY(), 0, 12, true, true, observed),
                    "a separately verified burrow is still available on full ground");
            }
            corner.put(changed, stone);
        }
        corner.put(feet.south(), stone);
        corner.put(feet.south().up(), stone);
        assertTrue(SurvivalReflexes.sealedAt(feet, p -> corner.getOrDefault(p, stone)));
    }

    @Test void aLostTreadOrRepeatedKnockbackRequiresARealAlternative() {
        var pack = flank(HERE, 0);
        var first = escape.choose(HERE, 0, pack, FIELD, p -> false, course);
        assertTrue(first.input().dz() < -.99);
        var away = new EscapeAssessment(0, -1, 4, 1, false);
        course.guard(1, HERE.add(0, 0, 8));
        course.follow(away, 1, HERE.x, HERE.z, true);
        course.guard(28, HERE.add(0, 0, 8));
        course.follow(away, 28, HERE.x, HERE.z + .2, true);
        assertTrue(course.blocked(0, -1));
        var alternate = escape.choose(HERE, 0, pack, FIELD, p -> false, course);
        assertNotNull(alternate);
        assertTrue(Math.abs(alternate.input().dx()) > .6);
        assertTrue(alternate.gain() > 0);
        assertNull(escape.choose(HERE, 0, pack, (x, y, z) -> UNKNOWN, p -> false, course));
    }

    @Test void everyBowMustHaveTimeLeftAndANewShotClosesTheWholeWindow() {
        var pack = flank(HERE, 0);
        assertTrue(ShieldRetreat.lull(pack, false, t -> 0));
        assertFalse(ShieldRetreat.lull(pack, false, t -> t.entityId() == 2 ? 18 : 1));
        assertFalse(ShieldRetreat.lull(pack, false, t -> t.entityId() == 3 ? -1 : 0));
        assertFalse(ShieldRetreat.lull(pack, true, t -> 0));
        for (var kind : List.of(ThreatKind.CREEPER, ThreatKind.TRIDENT_DROWNED, ThreatKind.SPIDER, ThreatKind.ZOMBIE)) {
            var mob = new ThreatInfo(7, kind, 2, 64, 2, 0, 0, 0, 4, 0, false, false, false, 0);
            assertFalse(ShieldRetreat.lull(List.of(pack.getFirst(), mob), false, t -> 0));
        }
        assertTrue(escape.release(60, true));
        assertFalse(escape.release(61, false));
        assertFalse(escape.release(62, true));
        assertTrue(escape.release(86, true));
        assertFalse(escape.release(88, true), "a missed tick cannot reopen the same release");
    }

    @Test void noBlindEscapeOverADropAndNoCounterWhenThereIsAWayOut() {
        var pack = flank(HERE, 0);
        for (var risk : List.of(WATER, UNKNOWN, PASSABLE, HAZARD)) {
            CellProbe hole = (x, y, z) -> x == 0 && z == 0 ? FIELD.probe(x, y, z) : y < 64 ? risk : PASSABLE;
            assertNull(escape.choose(HERE, 0, pack, hole, p -> false, course));
        }
        var lane = escape.choose(HERE, 0, pack, FIELD, p -> false, course);
        assertFalse(ShieldRetreat.finishingHit(lane, 1, 1, 9, 3, 0, true));
        assertTrue(ShieldRetreat.finishingHit(null, 1, 1, 9, 3, 0, true));
        assertFalse(ShieldRetreat.finishingHit(null, 1, 1, 9, 15, 0, true));
        assertFalse(ShieldRetreat.finishingHit(null, 1, 1, 9, 3, 0, false));
        assertFalse(ShieldRetreat.finishingHit(null, 1, .7f, 9, 3, 0, true));
        assertFalse(ShieldRetreat.finishingHit(null, 1, 1, 9, 3, 4, true));
    }
}
