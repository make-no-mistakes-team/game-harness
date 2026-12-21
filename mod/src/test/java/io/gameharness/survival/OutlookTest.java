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
