package io.gameharness.survival;

import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class OutlookTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final BlockPos feet = BlockPos.ORIGIN;
    private final Outlook sky = new Outlook();

    @Test void aDistantIdleArcherDoesNotFreezeTheViewAtTheGate() {
        var skeleton = CombatPlanner.ThreatKind.SKELETON;
        var far = new CombatPlanner.ThreatInfo(1, skeleton, 46, 64, 0, 0, 0, 0, 46, 0, false, false, false, 0);
        var near = new CombatPlanner.ThreatInfo(1, skeleton, 19, 64, 0, 0, 0, 0, 19, 0, false, false, false, 0);
        var draw = new CombatPlanner.ThreatInfo(1, skeleton, 46, 64, 0, 0, 0, 0, 46, 0, false, true, false, 0);
        assertTrue(Outlook.safeToLook(java.util.List.of(far), false));
        assertFalse(Outlook.safeToLook(java.util.List.of(far, near), false));
        assertFalse(Outlook.safeToLook(java.util.List.of(draw), false));
        assertFalse(Outlook.safeToLook(java.util.List.of(far), true));
    }

    @Test void aStillViewCanSampleALowDistantWallBetweenTheWideFansRows() {
        var rays = new java.util.ArrayList<float[]>();
        sky.begin(feet, 0, 170);
        sky.horizon(feet, 170, 6, (yaw, pitch) -> fail("no view inside a shaft"));
        for (int tick = 1; tick <= 16; tick++) {
            sky.begin(feet, tick, 170);
            sky.ray(165, 6, 62);
            sky.ray(180, 6, 60);
            sky.finish(feet);
            int before = rays.size();
            sky.horizon(feet, 170, 6, (yaw, pitch) -> {
                assertTrue(Math.abs(yaw - 170) <= 47 && Math.abs(pitch - 6) <= 31);
                rays.add(new float[]{yaw, pitch});
            });
            assertTrue(rays.size() - before <= 32);
        }
        // A face subtending 3 by 1.6 degrees at an unknown bearing.
        // With the old four phases these rows were never sampled at all.
        for (int x = -44; x <= 44; x++) for (int y = -10; y <= 10; y++) {
            int yaw = 170 + x, pitch = y;
            assertTrue(rays.stream().anyMatch(a -> Math.abs(a[0] - yaw) <= 1.5 && Math.abs(a[1] - pitch) <= .8));
        }
        sky.horizon(feet, 0, 35, (yaw, pitch) -> assertTrue(pitch >= 4));
        sky.horizon(feet, 0, -68, (yaw, pitch) -> fail("out of view"));
        sky.horizon(feet.east(4), 170, 6, (yaw, pitch) -> fail("old viewpoint"));
    }

    @Test void sightLinesDistinguishANarrowTunnelFromAnOpeningAndAgeWithTheObserver() {
        sky.begin(feet, 1, -90);
        for (int i = 0; i < 10; i++) sky.ray(-90, i, 60);
        sky.ray(-105, 0, 3);
        sky.ray(-75, 0, 2);
        sky.ray(-75, 65, 50);
        sky.finish(feet);
        assertEquals(3, sky.width(0));
        assertFalse(sky.summary(feet).has("lastOpenX"));
        sky.begin(feet, 2, -90);
        sky.ray(-75, 6, 40);
        sky.finish(feet);
        assertTrue(sky.width(0) >= 39);
        assertEquals(0, sky.course(Math.PI), .001);
        assertTrue(sky.openHere(feet));
        sky.begin(feet.east(15), 60, 0);
        assertEquals(-1, sky.width(0));
        assertFalse(sky.openHere(feet.east(15)));
        assertEquals(Math.PI, sky.course(Math.PI), .001);
        assertEquals(15, sky.summary(feet.east(15)).get("blocksFromView").getAsInt());
        sky.ray(0, 2, 1);
        sky.ray(15, 2, 1);
        assertEquals(0, sky.width(2));
        sky.begin(feet.east(15), 250, 0);
        assertEquals(-1, sky.width(2));
        sky.reset();
        sky.begin(feet.east(15), 251, 0);
        assertFalse(sky.summary(feet.east(15)).has("lastOpenZ"));
    }

    @Test void aBlindProbeKeepsTheActualViewpointButCannotReturnAcrossDimensionsOrFromFarAway() {
        sky.begin(feet, 1, -90);
        sky.ray(-90, 0, 42);
        sky.ray(-75, 0, 40);
        sky.finish(feet);
        var tunnel = feet.west(17);
        sky.begin(tunnel, 100, -90);
        assertEquals(feet, sky.returnPoint(tunnel));
        assertTrue(sky.summary(tunnel).get("canRetrace").getAsBoolean());
        assertFalse(sky.summary(feet.east(4)).get("canRetrace").getAsBoolean());
        assertTrue(sky.summary(feet.east(4).north()).get("canRetrace").getAsBoolean());
        assertFalse(sky.summary(feet.west(49)).get("canRetrace").getAsBoolean());
        assertNull(sky.returnPoint(feet.west(49)));
        assertNull(sky.returnPoint(feet.east(3)));
        var view = sky.summary(tunnel).getAsJsonObject("viewpoints").getAsJsonObject("E");
        assertEquals(40, view.get("range").getAsInt());
        assertEquals(feet.getX(), view.get("x").getAsInt());
        sky.reset();
        assertNull(sky.returnPoint(tunnel));
        assertFalse(sky.summary(tunnel).has("viewpoints"));
    }

    @Test void theSurveyStopsForActionAndDoesNotLoopEvenWhenTheViewIsObstructed() {
        sky.begin(feet, 0, 60);
        Float first = sky.survey(60, 0, true);
        assertNotNull(first);
        assertNull(sky.survey(first, 9, false));
        int requested = 0;
        for (int tick = 2; tick < 2400; tick++) {
            sky.begin(feet, tick, 60);
            Float yaw = sky.survey(60, 80, true);
            if (yaw == null) continue;
            requested++;
            assertTrue(tick < 80);
            assertTrue(Math.abs(60 - yaw) <= 148);
        }
        assertTrue(requested > 0 && requested <= 44);
        sky.begin(feet.up(5), 2400, 90);
        assertNotNull(sky.survey(90, 0, true));
    }

    @Test void noExtraLookWhenAllDirectionsHaveAlreadyBeenSeen() {
        sky.begin(feet, 0, 0);
        for (int a = 0; a < 360; a += 15) sky.ray(a, 0, 22);
        assertNull(sky.survey(0, 0, true));
    }

    @Test void rockInTheCurrentDimensionCanGiveAFrontierWithoutImplyingAReachableTread() {
        for (var block : new net.minecraft.block.Block[]{Blocks.NETHERRACK, Blocks.SOUL_SAND,
                Blocks.NETHER_BRICKS, Blocks.WARPED_NYLIUM, Blocks.BLACKSTONE}) {
            assertTrue(Perception.isCaveWallBlock(block.getDefaultState(), World.NETHER));
            assertFalse(Perception.isCaveWallBlock(block.getDefaultState(), World.OVERWORLD));
        }
        assertFalse(Perception.isCaveWallBlock(Blocks.LAVA.getDefaultState(), World.NETHER));
        var view = new Perception(null, false);
        view.enterDimension(World.NETHER);
        view.outlook.begin(feet, 1, 0);
        view.outlook.ray(0, 0, 50);
        view.outlook.ray(15, 0, 30);
        view.outlook.finish(feet);
        assertTrue(view.outlook.summary(feet).has("lastOpenY"));
        view.enterDimension(World.OVERWORLD);
        assertFalse(view.outlook.summary(feet).has("lastOpenY"));
    }
}
