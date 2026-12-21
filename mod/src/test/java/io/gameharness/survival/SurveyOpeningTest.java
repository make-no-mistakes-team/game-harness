package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SurveyOpeningTest {
    private static final BlockPos HERE = new BlockPos(-22, 63, 40);
    private static final Vec3d POS = Vec3d.ofBottomCenter(HERE);
    private final Perception sight = new Perception(null, false);
    private final SurfaceSurvey survey = new SurfaceSurvey();

    @BeforeAll static void bootstrap() { VanillaTags.load(); }

    private void tread(BlockPos at, Block floor) {
        sight.recordObserved(at.down(), floor.getDefaultState(), false);
        for (int i = 0; i <= 2; i++) sight.recordObserved(at.up(i), Blocks.AIR.getDefaultState(), false);
    }

    private void coast() {
        for (int dx = -21; dx <= 30; dx++) tread(HERE.east(dx), Blocks.ICE);
        for (int z = -4; z <= 4; z++) tread(HERE.west(22).south(z), Blocks.GRASS_BLOCK);
    }

    @Test void newUnspecifiedSearchCanTurnBackToTheShoreInsteadOfFollowingLastCameraYaw() {
        coast();
        survey.request(0, POS, null);
        double heading = survey.opening(sight, HERE, 0, false);
        assertTrue(Math.cos(heading) < -.95);
        survey.observe(POS, 10, true, heading);
        assertTrue(survey.headingScore(POS, Math.PI) > survey.headingScore(POS, 0));
        var walk = new Pathfinder().search(sight, null, HERE, Pathfinder.Goal.near(HERE.west(22), 0), TerrainPassage.WALK);
        assertTrue(walk.complete());
        assertEquals(HERE.west(), walk.steps().getFirst().to());
        // An apparent bank never certifies the path over a lost tread.
        sight.recordObserved(HERE.west(4).down(), Blocks.LAVA.getDefaultState(), false);
        var broken = new Pathfinder().search(sight, null, HERE, Pathfinder.Goal.near(HERE.west(22), 0), TerrainPassage.WALK);
        assertFalse(broken.complete());
    }

    @Test void explicitDirectionExistingCourseRealLandAndHigherPriorityLeadsKeepTheirAuthority() {
        coast();
        survey.request(50, POS, null);
        assertEquals(0, survey.opening(sight, HERE, 0, true));
        tread(HERE, Blocks.STONE);
        assertEquals(0, survey.opening(sight, HERE, 0, false));
        tread(HERE, Blocks.ICE);
        survey.request(50, POS, HERE.east(42));
        assertEquals(0, survey.opening(sight, HERE, Math.PI, false));
        survey.observe(POS, 0, true, Math.PI);
        survey.pause();
        survey.request(80, POS, null);
        assertEquals(0, survey.opening(sight, HERE, Math.PI, false));
    }

    @Test void aSingleTreeOrAThinBridgeIsNotAContinentButDistinctTrunksCanRevealOne() {
        tread(HERE, Blocks.PACKED_ICE);
        survey.request(0, POS, null);
        for (int i = 0; i < 9; i++) {
            sight.recordObserved(HERE.south(25).up(i), Blocks.SPRUCE_LOG.getDefaultState(), false);
            tread(HERE.east(i + 6), Blocks.DIRT);
            sight.recordObserved(HERE.east(i + 6).down(2), Blocks.WATER.getDefaultState(), false);
        }
        assertEquals(Math.PI, survey.opening(sight, HERE, Math.PI, false));
        for (int i = 1; i < 4; i++) sight.recordObserved(HERE.south(25 + i).east(3 * i), Blocks.OAK_LOG.getDefaultState(), false);
        assertTrue(Math.sin(survey.opening(sight, HERE, Math.PI, false)) > .90);
        for (int i = 1; i < 4; i++) sight.recordObserved(HERE.south(25 + i).east(3 * i), Blocks.AIR.getDefaultState(), false);
        assertEquals(Math.PI, survey.opening(sight, HERE, Math.PI, false));
    }
}
