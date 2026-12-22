package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class BlazeDefenseTest {
    private static final BlockPos FEET = new BlockPos(-40, 82, -116);
    private static final Vec3d POS = Vec3d.ofBottomCenter(FEET).add(0, -.125, 0);
    private final BlazeDefense defense = new BlazeDefense();
    private final Set<BlockPos> solid = new HashSet<>();

    private static ThreatInfo blaze(int id, double x, double y, double z, boolean hot) {
        return new ThreatInfo(id, ThreatKind.BLAZE, POS.x + x, POS.y + y, POS.z + z, 0, 0, 0,
            Math.hypot(y, Math.hypot(x, z)), 0, false, hot, false, 0);
    }

    private static List<ThreatInfo> group(int tick) {
        return List.of(blaze(1, -14, 1, 14, tick % 40 < 20), blaze(2, -18, 3, 19, tick % 40 >= 20),
            blaze(3, -17, 0, 15, false), blaze(4, -14, 0, 16, false));
    }

    @Test void alternatingChargesDoNotRestartTheClockOrOpenTheShieldDuringAFlight() {
        for (int tick = 0; tick <= 64; tick++) {
            var group = group(tick);
            assertEquals(tick >= 32, defense.observe(tick, POS.add(0, tick % 3, 0), group,
                tick == 16 || tick == 22 || tick == 28));
            if (tick >= 32) assertEquals(tick > 43, defense.canPlace(tick, group));
        }
        assertFalse(defense.observe(65, POS, List.of(blaze(5, 0, 0, 4, true)), true));
        assertFalse(defense.observe(66, POS.add(5, 0, 0), group(66), true));
        defense.reset();
        assertFalse(defense.observe(67, POS, group(67), true));
    }

    @Test void noWorkForBystandersOrSingleChargesAndNoInterruptionOfAnUrgentFight() {
        var close = blaze(5, 0, 0, 6, true);
        for (int tick = 0; tick < 120; tick++) {
            assertFalse(defense.observe(tick, POS, group(tick), false), "no flight was ever seen");
        }
        defense.reset();
        for (int tick = 120; tick < 170; tick++)
            assertFalse(defense.observe(tick, POS, List.of(group(tick).getFirst()), true));
        for (int tick = 170; tick < 210; tick++)
            defense.observe(tick, POS, group(tick), tick == 200);
        assertTrue(defense.observe(210, POS, group(210), false));
        assertFalse(defense.observe(211, POS, List.of(close, group(211).getFirst()), true));
        assertFalse(defense.canPlace(212, group(212)));
        assertFalse(defense.canPlace(240, List.of(blaze(6, 9, 0, 0, true))));
    }

    @Test void completeOneFundedColumnAndStopAfterBothProjectileRaysAreCut() {
        var group = group(50);
        assertNull(defense.plan(50, POS, FEET, group, 1, solid::contains, p -> true, p -> true));
        assertNull(defense.plan(50, POS, FEET, group, 3, solid::contains, p -> true, p -> false));
        assertNull(defense.plan(50, POS, FEET, group, 3, solid::contains, p -> p.getY() == 82, p -> true));
        var low = defense.plan(50, POS, FEET, group, 3, solid::contains, p -> true, p -> true);
        assertNotNull(low);
        assertEquals(low.base(), low.next());
        defense.paid(low, 51, 3);
        assertTrue(defense.settling(52, 2, solid::contains));
        assertNull(defense.plan(52, POS, FEET, group, 2, solid::contains, p -> true, p -> true));
        solid.add(low.next());
        assertTrue(defense.settling(53, 3, solid::contains));
        assertFalse(defense.settling(54, 2, solid::contains));
        var high = defense.plan(55, POS, FEET, group, 2, solid::contains, p -> true, p -> true);
        assertEquals(low.next().up(), high.next());
        defense.paid(high, 56, 2);
        solid.add(high.next());
        assertFalse(defense.settling(57, 1, solid::contains));
        for (var t : group) assertTrue(ShieldRetreat.screened(POS, t, solid::contains));
        assertNull(defense.plan(58, POS, FEET, group, 1, solid::contains, p -> true, p -> true));
    }

    @Test void rejectCrossfireAndNeverRepayAnUnconfirmedPanel() {
        var scattered = List.of(blaze(1, -18, 1, 1, true), blaze(2, 18, 1, 1, true));
        assertNull(defense.plan(30, POS, FEET, scattered, 64, solid::contains, p -> true, p -> true));
        var low = defense.plan(30, POS, FEET, group(30), 64, solid::contains, p -> true, p -> true);
        assertNotNull(low);
        defense.paid(low, 31, 64);
        assertTrue(defense.settling(40, 64, solid::contains));
        assertFalse(defense.settling(41, 64, solid::contains));
        assertNull(defense.plan(42, POS, FEET, group(42), 64, solid::contains, p -> true, p -> true));
    }
}
