package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import io.gameharness.survival.PortalCaster.ShoreSite;
import io.gameharness.survival.PortalWorksite.Method;
import java.util.HashSet;
import java.util.Set;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import org.junit.jupiter.api.Test;

final class PortalWorksiteTest {
    private static final BlockPos FEET = new BlockPos(0, -53, 0);
    private static final ShoreSite PAD = new ShoreSite(FEET.add(-1, 0, 2), Direction.EAST, Direction.SOUTH);

    private static final class Bank implements PortalCaster.CellProbe {
        final Set<BlockPos> lava = new HashSet<>();
        final Set<BlockPos> gaps = new HashSet<>();
        final Set<BlockPos> rock = new HashSet<>();
        final Set<BlockPos> protectedBlocks = new HashSet<>();

        @Override public boolean isStillLava(BlockPos p) { return lava.contains(p); }
        @Override public boolean isSolid(BlockPos p) {
            return !lava.contains(p) && !gaps.contains(p) && (p.getY() < FEET.getY() || rock.contains(p));
        }
        @Override public boolean isPassableAir(BlockPos p) { return !isSolid(p) && !lava.contains(p); }
        @Override public boolean isClearableDryBlock(BlockPos p) { return isSolid(p) && !protectedBlocks.contains(p); }
    }

    @Test void cliffObservationDoesNotAuthorizeClearingTheShoreFromAbove() {
        Bank bank = new Bank();
        for (int x = -4; x <= 4; x++) for (int z = 2; z < 9; z++) bank.lava.add(FEET.add(x, -1, z));
        assertNotNull(PortalCaster.findBestShoreSite(bank, bank.lava, FEET));
        var remote = PortalCaster.findBestShoreSiteDetailed(bank, bank.lava, FEET.up(26));
        assertNull(remote.site());
        assertFalse(remote.report().siteFound());
        assertTrue(remote.report().rejectedNearbyLava() > 0);
    }

    @Test void scatteredSourcesCanFeedASeparateMoldButUnreachableAndSpentLavaCannot() {
        Bank bank = new Bank();
        for (int z = -4; z <= 4; z += 2) {
            bank.lava.add(FEET.add(-5, -1, z));
            bank.gaps.add(FEET.add(6, -1, z));
            bank.lava.add(FEET.add(6, -2, z));
        }
        BlockPos distant = FEET.down(27);
        bank.lava.add(distant);
        assertNull(PortalCaster.findBestShoreSite(bank, bank.lava, FEET));
        var sources = PortalWorksite.sources(bank, bank.lava, FEET, Set.of());
        assertFalse(sources.containsKey(distant));
        var mold = PortalWorksite.findDry(bank, FEET, Method.MOLD, 11, Set.of());
        assertNotNull(mold);
        assertTrue(mold.enoughSources(sources.keySet()));
        var spent = PortalWorksite.sources(bank, bank.lava, FEET, Set.of(FEET.add(-5, -1, 0)));
        assertFalse(mold.enoughSources(spent.keySet()));
    }

    @Test void theShoreMustNotSpendAFrameOrBackstopSourceTwice() {
        Bank bank = new Bank();
        var s = new ShoreSite(PAD.a0().down(), PAD.along(), PAD.inward());
        for (int x = 0; x < 4; x++) for (int z = 0; z < 3; z++) bank.lava.add(s.a0().add(x, 0, z));
        var shore = PortalWorksite.shore(bank, s);
        assertFalse(shore.enoughSources(bank.lava));
        bank.lava.add(s.a0().add(0, -1, 5));
        bank.lava.add(s.a0().add(3, -1, 5));
        assertTrue(shore.enoughSources(bank.lava));
    }

    @Test void levelingPaysForNotchesButDoesNotAuthorizeAnUnsupportedPlatformOrUnsafeCut() {
        Bank bank = new Bank();
        BlockPos notch = PAD.a0().down();
        BlockPos raised = PAD.a1().up(2);
        bank.gaps.add(notch);
        bank.rock.add(raised);
        var site = PortalWorksite.dry(bank, PAD, Method.MOLD);
        assertNotNull(site);
        assertTrue(site.clear().contains(raised));
        assertTrue(site.fill().contains(notch));
        assertEquals(12, site.supports());
        bank.gaps.add(notch.down());
        assertNull(PortalWorksite.dry(bank, PAD, Method.MOLD));
        bank.gaps.clear();
        bank.protectedBlocks.add(raised);
        assertNull(PortalWorksite.dry(bank, PAD, Method.FRAME));
        bank.protectedBlocks.clear();
        bank.lava.add(PAD.a1().down(2));
        assertNull(PortalWorksite.dry(bank, PAD, Method.FRAME));
    }

    @Test void interruptedSurveyNeverLocksTheNextTaskOrReportsFailureAtIdle() {
        RouteExecutor route = new RouteExecutor(null, null, null);
        PortalCaster caster = new PortalCaster(null, null, null, null, route, null);
        caster.start(null, null, false);
        assertTrue(caster.isActive());
        assertFalse(caster.isCommitted());
        assertFalse(caster.hasActiveWater());
        assertEquals(PortalCaster.RunStatus.FAILED, caster.tick(null, null, 20));
        assertFalse(caster.isActive());
        assertTrue(caster.statusText().contains("scan_site"));
        assertFalse(caster.statusText().contains("idle"));
        caster.start(null, null, true);
        caster.clearActive();
        assertFalse(caster.isCommitted());
        assertNull(caster.site());
    }

    @Test void dryFrameUsesOnlyItsOwnTenPositionsAndBuildableTemporarySupports() {
        Bank bank = new Bank();
        assertNull(PortalWorksite.findDry(bank, FEET, Method.FRAME, 3, Set.of()));
        var plan = PortalWorksite.findDry(bank, FEET, Method.FRAME, 4, Set.of());
        assertNotNull(plan);
        var site = plan.site();
        var placed = new HashSet<BlockPos>();
        for (BlockPos p : site.frameBuildOrder()) {
            boolean anchor = bank.isSolid(p.down()) || placed.contains(p.down());
            for (Direction d : Direction.Type.HORIZONTAL) anchor |= placed.contains(p.offset(d));
            assertTrue(anchor, "unsupported placement: " + p);
            assertFalse(site.interiorCells().contains(p));
            assertTrue(placed.add(p));
        }
        assertTrue(placed.containsAll(site.allFrameCells()));
        assertEquals(4, placed.size() - site.allFrameCells().size());
        assertNotEquals(site, PortalWorksite.findDry(bank, FEET, Method.FRAME, 4, Set.of(site)).site());
        assertNull(PortalWorksite.findDry(bank, FEET, Method.MOLD, 10, Set.of()));
    }
}
