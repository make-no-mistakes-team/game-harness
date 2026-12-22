package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class SafetyProgressTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final SafetyProgress progress = new SafetyProgress();
    private static SafetyProgress.Body body(double x, double z, float hp) {
        return new SafetyProgress.Body(new Vec3d(x, 64, z), true, hp, 16, 300, false, false, false, false);
    }

    private static ThreatInfo threat(int id, ThreatKind kind, double x, double z, boolean hidden) {
        return new ThreatInfo(id, kind, x, 64, z, 0, 0, 0, Math.hypot(x, z),
            0, false, true, hidden, hidden ? 10 : 0);
    }

    @Test void lateralLoopsAndShieldImpactsAcrossControllerChangesRequireAnotherMethod() {
        // Multiple staggered lanes at about 20 and 27 blocks. The player
        // travels far over a minute but the closest line never recedes.
        var a = threat(1, ThreatKind.BLAZE, 0, 20, false);
        var b = threat(2, ThreatKind.BLAZE, 0, 27, false);
        var selected = new ArrayList<Integer>();
        double travel = 0, previous = 0;
        for (int tick = 0; tick <= 1400; tick++) {
            double across = Math.sin(tick * Math.PI / 45) * .75 + Math.min(4.5, tick * .005);
            travel += Math.abs(across - previous);
            previous = across;
            var sample = body(across, Math.sin(tick * Math.PI / 30) * .4, tick > 1200 ? 10 : 20);
            progress.observe(tick, sample, tick % 2 == 0 ? List.of(a,b) : List.of(b,a), t -> false, id -> null);
            var before = progress.snapshot();
            progress.reselect(tick, m -> m == SafetyProgress.Method.WITHDRAW || m == SafetyProgress.Method.SCREEN);
            progress.finish(tick, sample, true, tick % 2 == 0 ? "guard" : "flee", true);
            var after = progress.snapshot();
            if (after.revisions() != before.revisions()) selected.add(tick);
            assertEquals(tick, after.stalledTicks());
            assertEquals(tick >= 36, after.reconsider());
            assertEquals(-1, after.effectTick());
        }
        assertTrue(travel > 35);
        assertEquals(36, selected.getFirst());
        assertEquals(56, selected.get(1));
    }

    @Test void everyKindUsesRealSeparationAndTurningAwayNeverProvesCover() {
        for (var kind : ThreatKind.values()) {
            progress.reset();
            var seen = threat(1, kind, 0, 6, false);
            var hidden = threat(1, kind, 0, 6, true);
            for (int tick = 0; tick <= 54; tick++) {
                var sample = body(0, tick >= 20 ? -2 : 0, 15);
                progress.observe(tick, sample, List.of(tick >= 32 ? hidden : seen), t -> t.occluded(), id -> null);
                progress.finish(tick, sample, true, "guard", true);
                if (tick == 20) assertEquals("separated", progress.snapshot().effect());
                if (tick == 35) assertEquals(20, progress.snapshot().effectTick());
            }
            assertEquals(36, progress.snapshot().effectTick());
            assertEquals("screened", progress.snapshot().effect());
        }
    }

    @Test void aLostContactARejectedAlternativeAndARepeatedSwingAreNotProgress() {
        var sample = body(0, 0, 16);
        for (int t = 0; t <= 64; t++) {
            progress.observe(t, sample, List.of(threat(2, ThreatKind.SKELETON, 0, 10, true)), h -> false, id -> 20f);
            if (t % 8 == 0) progress.issued(t, 2, 20, 0);
            assertFalse(progress.reselect(t, option -> false));
            progress.finish(t, sample, t != 31, "fight", true);
        }
        assertEquals(64, progress.snapshot().stalledTicks());
        assertEquals(0, progress.snapshot().revisions());
        progress.observe(65, sample, List.of(), t -> false, id -> id == 2 ? 12f : null);
        progress.finish(65, sample, true, "guard", true);
        assertEquals("target_damaged", progress.snapshot().effect());
        assertEquals(0, progress.snapshot().stalledTicks());
        progress.observe(66, sample, List.of(), t -> false, id -> 10f);
        progress.finish(66, sample, false, "idle", false);
        assertEquals(65, progress.snapshot().effectTick());
        assertFalse(progress.snapshot().active());
    }

    @Test void anIssuedPanelNeedsBothARealBlockAndStockDebitEvenAcrossAHandoff() {
        var sample = body(0, 0, 12);
        progress.finish(1, sample, true, "cover", true);
        progress.placed(2, BlockPos.ORIGIN, Items.COBBLESTONE, 6);
        progress.settle(3, item -> 5, p -> false);
        progress.settle(4, item -> 6, p -> true);
        progress.finish(4, sample, true, "guard", true);
        assertTrue(progress.pending(BlockPos.ORIGIN));
        assertEquals(-1, progress.snapshot().effectTick());
        progress.settle(5, item -> 5, p -> true);
        progress.finish(5, sample, true, "flee", true);
        assertFalse(progress.pending(BlockPos.ORIGIN));
        assertEquals("cover_placed", progress.snapshot().effect());
        progress.reset();
        assertFalse(progress.snapshot().active());
        assertEquals(-1, progress.snapshot().effectTick());
    }

    @Test void healingAndConsumptionAreRealButRecoveringTheSameLostPointIsNotNewGround() {
        progress.finish(0, body(0, 0, 9), true, "guard", true);
        for (int t = 1; t <= 45; t++) {
            var sample = body(0, 0, t % 2 == 0 ? 9 : 10);
            progress.observe(t, sample, List.of(), h -> false, id -> null);
            progress.finish(t, sample, true, "recover", true);
        }
        assertEquals(1, progress.snapshot().effectTick());
        assertTrue(progress.snapshot().reconsider());
        var fed = new SafetyProgress.Body(new Vec3d(0, 64, 0), true, 10, 20, 300, false, false, false, false);
        progress.observe(46, fed, List.of(), h -> false, id -> null);
        progress.finish(46, fed, true, "recover", true);
        assertEquals("ate", progress.snapshot().effect());
    }
}
