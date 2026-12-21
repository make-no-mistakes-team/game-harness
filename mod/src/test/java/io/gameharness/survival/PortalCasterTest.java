package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.Test;

final class PortalCasterTest {

    @Test void nearTheLipTheCrouchDoesNotDependOnWhichPoseCanSeeTheContact() {
        var stance = new Motor.WorkStance();
        assertFalse(stance.hold(61, false, true));
        for (int tick = 62; tick <= 108; tick++) {
            stance.renew(tick);
            assertTrue(stance.hold(tick, tick % 2 == 0, true));
        }
        for (int tick = 109; tick <= 140; tick++) {
            stance.renew(tick);
            assertTrue(stance.hold(tick, tick % 7 == 0, true));
        }
        assertTrue(PortalCaster.workingAtLip(PortalCaster.Stage.PLACE_DIVIDER));
        assertTrue(PortalCaster.workingAtLip(PortalCaster.Stage.POUR_BOTTOM2));
        assertFalse(PortalCaster.workingAtLip(PortalCaster.Stage.CROSS_THRESHOLD));
        assertFalse(stance.hold(141, false, false), "a deliberate departure releases the clamp");
        stance.renew(142);
        assertFalse(stance.hold(142, false, true));
        assertTrue(stance.hold(143, true, true));
        stance.reset();
        assertFalse(stance.hold(144, false, true));
        assertTrue(stance.hold(145, true, false), "the edge guard always wins");
    }

    @Test
    void aRecessedThresholdIsTooLowForTheFinalCurbJump() {
        assertTrue(PortalCaster.needsLaunchStep(63, 64, 1.8, .91));
        assertTrue(PortalCaster.needsLaunchStep(63, 64, .1, .7));
        assertTrue(PortalCaster.needsLaunchStep(64, 64, 2, 1.6));
        assertFalse(PortalCaster.needsLaunchStep(64, 64, .2, 1));
    }

    @Test
    void resumesSecondPlugBeforeMiningWhenOnlyFirstBackstopIsNaturalRock() {
        assertEquals(PortalCaster.Stage.PLACE_S2, PortalCaster.backstopResumeStage(true, false, true));
        assertEquals(PortalCaster.Stage.MINE_S2, PortalCaster.backstopResumeStage(true, false, false));
        assertEquals(PortalCaster.Stage.PLACE_S1, PortalCaster.backstopResumeStage(false, false, true));
        assertEquals(PortalCaster.Stage.MINE_TRENCH, PortalCaster.backstopResumeStage(true, true, true));
    }

    @Test
    void shoreSiteMatchesVerifyTsFormulaAcrossAllFourOrientations() {
        Direction[] inwards = { Direction.SOUTH, Direction.NORTH, Direction.EAST, Direction.WEST };
        for (Direction inward : inwards) {
            Direction along = inward.rotateYCounterclockwise();
            PortalCaster.ShoreSite site = new PortalCaster.ShoreSite(new BlockPos(10, 63, -4), along, inward);

            List<BlockPos> passive = site.passiveCells();
            List<BlockPos> poured = site.pouredCells();
            assertEquals(2, passive.size());
            assertEquals(8, poured.size());
            var support = new ShoreWaterfall(site);
            assertEquals(8, support.supports().size() + 1, "seven guide blocks and one base divider");

            // Verify exact verify.ts hasCompleteShoreCast invariant!
            BlockPos p0 = passive.get(0);
            BlockPos p1 = passive.get(1);
            assertEquals(p0.getY(), p1.getY());
            int dx = (p1.getX() - p0.getX()) / 3;
            int dz = (p1.getZ() - p0.getZ()) / 3;
            assertEquals(1, Math.abs(dx) + Math.abs(dz));
            assertEquals(p1.getX(), p0.getX() + 3 * dx);
            assertEquals(p1.getZ(), p0.getZ() + 3 * dz);

            Set<BlockPos> pouredSet = new HashSet<>(poured);
            int[][] expectedOffsets = {
                {1, -1}, {2, -1},
                {0, 1}, {3, 1},
                {0, 2}, {3, 2},
                {1, 3}, {2, 3}
            };
            for (int[] off : expectedOffsets) {
                BlockPos exp = new BlockPos(p0.getX() + off[0] * dx, p0.getY() + off[1], p0.getZ() + off[0] * dz);
                assertTrue(pouredSet.contains(exp), "Missing poured cell offset (" + off[0] + "," + off[1] + ") for inward=" + inward);
            }
            // All 10 frame cells must be distinct
            assertEquals(10, new HashSet<>(site.allFrameCells()).size());
        }
    }

    @Test
    void findsValidShoreSiteOnDiagnosticPoolGeometry() {
        // Exact diagnostic-pool.ts geometry: stone apron [-5,62,-6]..[5,63,8], lava [-3,63,2]..[3,63,7]
        Set<BlockPos> lava = new HashSet<>();
        for (int x = -3; x <= 3; x++) {
            for (int z = 2; z <= 7; z++) {
                lava.add(new BlockPos(x, 63, z));
            }
        }
        PortalCaster.CellProbe probe = new PortalCaster.CellProbe() {
            @Override
            public boolean isStillLava(BlockPos pos) {
                return lava.contains(pos);
            }

            @Override
            public boolean isSolid(BlockPos pos) {
                if (lava.contains(pos)) return false;
                return pos.getY() <= 63 && pos.getX() >= -5 && pos.getX() <= 5 && pos.getZ() >= -6 && pos.getZ() <= 8;
            }

            @Override
            public boolean isPassableAir(BlockPos pos) {
                return pos.getY() >= 64;
            }
        };

        PortalCaster.ShoreSite site = PortalCaster.findBestShoreSite(probe, lava, new BlockPos(0, 64, 0));
        assertNotNull(site, "Should discover a clean shore-casting site on the diagnostic lava pool");
        assertEquals(Direction.SOUTH, site.inward(), "Should pick the north shore facing south into the pool");
        assertEquals(Direction.EAST, site.along());
        assertEquals(63, site.foot0().getY());
        assertEquals(2, site.foot0().getZ());
        assertTrue(site.foot0().getX() >= -2 && site.foot0().getX() <= 0, "Should stay centered along the pool rim");
    }

    @Test
    void rejectsTooSmallLavaPool() {
        Set<BlockPos> tinyLava = new HashSet<>();
        for (int x = 0; x < 4; x++) {
            for (int z = 0; z < 2; z++) {
                tinyLava.add(new BlockPos(x, 63, z));
            }
        } // only 8 lava blocks (< 10 required for 2 passive + 8 pours)
        PortalCaster.CellProbe probe = new PortalCaster.CellProbe() {
            @Override public boolean isStillLava(BlockPos pos) { return tinyLava.contains(pos); }
            @Override public boolean isSolid(BlockPos pos) { return !tinyLava.contains(pos) && pos.getY() <= 63; }
            @Override public boolean isPassableAir(BlockPos pos) { return pos.getY() >= 64; }
        };
        assertNull(PortalCaster.findBestShoreSite(probe, tinyLava, new BlockPos(1, 64, -1)));
    }

    @Test
    void acceptsNaturalRaisedRimLavaPoolWithClearableBank() {
        // Natural lake_lava_surface: lava at y=62, surrounding grass/stone rim rises 1 block to y=63!
        Set<BlockPos> lava = new HashSet<>();
        for (int x = 0; x <= 4; x++) {
            for (int z = 0; z <= 3; z++) {
                lava.add(new BlockPos(x, 62, z));
            }
        }
        PortalCaster.CellProbe probe = new PortalCaster.CellProbe() {
            @Override public boolean isStillLava(BlockPos pos) { return lava.contains(pos); }
            @Override public boolean isSolid(BlockPos pos) { return !lava.contains(pos) && pos.getY() <= 63; }
            @Override public boolean isPassableAir(BlockPos pos) {
                return pos.getY() >= 64 || (pos.getY() == 63 && lava.contains(pos.down()));
            }
            @Override public boolean isClearableDryBlock(BlockPos pos) {
                return pos.getY() == 63 && !lava.contains(pos) && !lava.contains(pos.down());
            }
        };

        PortalCaster.ShoreSite site = PortalCaster.findBestShoreSite(probe, lava, new BlockPos(2, 64, -2));
        assertNotNull(site, "Natural surface lava pool with 1-block raised rim should match via CLEAR_BANK");
        assertEquals(62, site.foot0().getY());
        assertEquals(Direction.SOUTH, site.inward());
    }

    @Test
    void acceptsIrregularUndergroundDeepslateLavaPoolWithOverheadCaveCeilingAndNotchedRim() {
        // Real y=-54 underground cave lava pool (plus/oval shaped ~16 lava blocks, 2-deep under a0/a3,
        // stepped deepslate rim, 1-block floor notch on bank1, and cave ceiling at y=-51..-50 requiring >14 clears!)
        Set<BlockPos> lava = new HashSet<>();
        for (int x = 0; x <= 3; x++) {
            for (int z = 0; z <= 3; z++) {
                if ((x == 0 || x == 3) && z == 3) continue; // irregular corners
                lava.add(new BlockPos(x, -54, z));
            }
        }
        // Make a0 and a3 sit over 2-deep lava (-55 is also lava beneath x=0 and x=3!), while a1/a2 have solid deepslate floor!
        Set<BlockPos> deepLava = Set.of(new BlockPos(0, -55, 0), new BlockPos(3, -55, 0));
        // 1-block air notch on bank1 at (2, -54, -1) with solid floor at -55
        BlockPos rimNotch = new BlockPos(2, -54, -1);

        PortalCaster.CellProbe probe = new PortalCaster.CellProbe() {
            @Override public boolean isStillLava(BlockPos pos) { return lava.contains(pos) || deepLava.contains(pos); }
            @Override public boolean isSolid(BlockPos pos) {
                if (lava.contains(pos) || deepLava.contains(pos) || pos.equals(rimNotch)) return false;
                // Floor below -54, stepped bank at z <= -1 up to -53, cave ceiling at y >= -51
                return pos.getY() <= -54
                    || (pos.getZ() <= -1 && pos.getY() <= -53)
                    || pos.getY() >= -51;
            }
            @Override public boolean isPassableAir(BlockPos pos) {
                return !isStillLava(pos) && !isSolid(pos);
            }
            @Override public boolean isClearableDryBlock(BlockPos pos) {
                return isSolid(pos) && pos.getY() >= -53;
            }
        };

        PortalCaster.ShoreSite site = PortalCaster.findBestShoreSite(probe, lava, new BlockPos(1, -52, -2));
        assertNotNull(site, "Natural irregular y=-54 cave lava pool with ceiling clears and notched rim should match");
        assertEquals(-54, site.foot0().getY());
        assertEquals(Direction.SOUTH, site.inward());
    }

    @Test
    void acceptsDeepAquiferLavaLakeWithMultiBlockLavaUnderTrenchAndCurvedLavaRimNotches() {
        // Exact Run #83 regression: Minecraft 1.21.4 y=-55 lava aquifer where y=-55, -56, -57 are ALL still lava
        // under a0..a3 and under the backstop cells, and 2 curved lava notches intrude into bank1!
        Set<BlockPos> surfaceLava = new HashSet<>();
        Set<BlockPos> allLava = new HashSet<>();
        for (int x = 0; x <= 4; x++) {
            for (int z = 0; z <= 3; z++) {
                surfaceLava.add(new BlockPos(x, -55, z));
                for (int y = -55; y >= -57; y--) {
                    allLava.add(new BlockPos(x, y, z));
                }
            }
        }
        // Two curved shallow lava notches into bank1 (z=-1) at x=1 and x=2, over solid deepslate at y=-56.
        // Put lava on the other three sides (x=-1, x=5, z=4) so ONLY the north shore (inward=SOUTH) is a valid dry rim!
        surfaceLava.add(new BlockPos(1, -55, -1));
        surfaceLava.add(new BlockPos(2, -55, -1));
        allLava.add(new BlockPos(1, -55, -1));
        allLava.add(new BlockPos(2, -55, -1));
        for (int z = 0; z <= 4; z++) {
            for (int y = -55; y >= -57; y--) {
                allLava.add(new BlockPos(-1, y, z));
                allLava.add(new BlockPos(5, y, z));
            }
        }
        for (int x = 0; x <= 4; x++) {
            for (int y = -55; y >= -57; y--) {
                allLava.add(new BlockPos(x, y, 4));
            }
        }

        PortalCaster.CellProbe probe = new PortalCaster.CellProbe() {
            @Override public boolean isStillLava(BlockPos pos) { return surfaceLava.contains(pos); }
            @Override public boolean isSolid(BlockPos pos) {
                if (allLava.contains(pos)) return false;
                return pos.getY() <= -55;
            }
            @Override public boolean isPassableAir(BlockPos pos) {
                return !allLava.contains(pos) && !isSolid(pos);
            }
            @Override public boolean isClearableDryBlock(BlockPos pos) {
                return isSolid(pos) && pos.getY() >= -54;
            }
            @Override public boolean isSubsurfaceFloorOrLava(BlockPos pos) {
                return isSolid(pos) || allLava.contains(pos);
            }
        };

        PortalCaster.ShoreSite site = PortalCaster.findBestShoreSite(probe, surfaceLava, new BlockPos(1, -54, -2));
        assertNotNull(site, "Deep y=-55 aquifer lava lake with lava below a1/a2/backstop and curved rim notches should match");
        assertEquals(-55, site.foot0().getY());
        assertEquals(Direction.SOUTH, site.inward());
    }

    @Test
    void naturalCurvedLavaRimAndScanReportDiagnosticsWork() {
        Set<BlockPos> pool = new HashSet<>();
        // Curved deep lava lake at y=-54 where lava wraps around the outer side of waterFoot0 (-1, -54, -1)
        // AND bank1 cells sit over deep lava (-55) — previously rejected!
        for (int x = -1; x <= 4; x++) {
            for (int z = 0; z <= 3; z++) {
                pool.add(new BlockPos(x, -54, z));
            }
        }
        pool.add(new BlockPos(-1, -54, -1)); // curved lava touching left of waterFoot0!

        PortalCaster.CellProbe probe = new PortalCaster.CellProbe() {
            @Override public boolean isStillLava(BlockPos pos) { return pool.contains(pos); }
            @Override public boolean isSolid(BlockPos pos) {
                if (pool.contains(pos)) return false;
                if (pos.getY() == -55 && pos.getZ() >= -1 && pos.getZ() <= 3) return false; // deep lava under bank1!
                return pos.getY() <= -54;
            }
            @Override public boolean isPassableAir(BlockPos pos) {
                return !pool.contains(pos) && !isSolid(pos) && pos.getY() > -54;
            }
            @Override public boolean isClearableDryBlock(BlockPos pos) {
                return false;
            }
            @Override public boolean isSubsurfaceFloorOrLava(BlockPos pos) {
                return isSolid(pos) || pos.getY() == -55;
            }
        };

        PortalCaster.SiteSearchResult res = PortalCaster.findBestShoreSiteDetailed(probe, pool, new BlockPos(1, -53, -2));
        assertNotNull(res.site(), "Curved deep-lava natural shoreline should now be accepted via CLEAR_BANK curb/floor fills");
        assertTrue(res.report().siteFound());

        // Fewer than 10 still lava sources reports exact structured count
        Set<BlockPos> tiny = Set.of(new BlockPos(0, -54, 0), new BlockPos(1, -54, 0));
        PortalCaster.SiteSearchResult tinyRes = PortalCaster.findBestShoreSiteDetailed(probe, tiny, new BlockPos(0, -53, -2));
        assertNull(tinyRes.site());
        assertTrue(tinyRes.report().summary().contains("only 0 still lava") || tinyRes.report().summary().contains("need >=10"));
    }
}
