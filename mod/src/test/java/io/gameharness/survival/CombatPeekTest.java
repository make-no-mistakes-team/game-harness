package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;
import static io.gameharness.survival.CombatPlanner.CellKind.*;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;

final class CombatPeekTest {
    private static final CellProbe HALL = (x,y,z) -> y < 64 || x < 0 || z == 1 && x == 0 ? SOLID : PASSABLE;
    private static final Vec3d HERE = new Vec3d(.5, 64, .5);

    private static ThreatInfo blaze(int id, int age) {
        return new ThreatInfo(id, ThreatKind.BLAZE, .5, 64, 15, 0, 0, 0, 14.5, 0, false, true, age > 0, age);
    }

    @Test void delayedHuntCanChangeTheViewpointButCannotAdmitAStrikeOrRenewMemory() {
        var peek = new CombatPeek();
        var pos = HERE;
        int steps = 0;
        for (int tick = 0; tick <= 50; tick++) {
            var decision = peek.choose(tick, pos, 0, tick >= 5, List.of(blaze(1, 35 + tick)), HALL, p -> true);
            if (decision == null) break;
            if (tick < 5) assertNull(decision.step());
            else {
                var step = decision.step();
                assertNotNull(step);
                assertTrue(step.dx() > .99 && !step.jump() && !step.runout());
                pos = pos.add(step.dx() * .04, 0, step.dz() * .04);
                steps++;
            }
        }
        assertTrue(steps > 20);
        assertTrue(pos.distanceTo(HERE) <= 1.5);
        assertNull(peek.choose(51, pos, 0, true, List.of(blaze(1, 86)), HALL, p -> true));
        assertNull(new CombatPeek().choose(100, pos, 0, true, List.of(blaze(1, 91)), HALL, p -> true));
        assertNull(new CombatPeek().choose(100, pos, 0, true, List.of(), HALL, p -> true));
    }

    @Test void aSightedTargetOrSecondShooterImmediatelyReturnsControlToTheReflex() {
        var peek = new CombatPeek();
        assertNull(peek.choose(10, HERE, 90, true, List.of(blaze(1, 21)), HALL, p -> true).step());
        assertNotNull(peek.choose(11, HERE, 0, true, List.of(blaze(1, 22)), HALL, p -> true).step());
        assertNull(peek.choose(12, HERE, 0, true, List.of(blaze(1, 0)), HALL, p -> true));
        assertNull(peek.choose(13, HERE, 0, true, List.of(blaze(1, 24), blaze(2, 1)), HALL, p -> true));
        assertNull(peek.choose(14, HERE, 0, true, List.of(blaze(2, 1)), HALL, p -> true));
    }

    @Test void noShuffleIntoFireAnUnsupportedTreadOrAClosedLane() {
        for (var missing : new CellKind[]{HAZARD, UNKNOWN, PASSABLE, WATER}) {
            CellProbe unsafe = (x,y,z) -> x == 1 && y == 63 ? missing : HALL.probe(x,y,z);
            assertNull(new CombatPeek().choose(0, HERE, 0, true, List.of(blaze(7, 12)), unsafe, p -> true));
        }
        assertNull(new CombatPeek().choose(0, HERE, 0, true, List.of(blaze(7, 12)), HALL,
            p -> p.equals(BlockPos.ofFloored(HERE))));
        var stalled = new CombatPeek();
        for (int tick = 0; tick < 15; tick++)
            assertNotNull(stalled.choose(tick, HERE, 0, true, List.of(blaze(7, 12 + tick)), HALL, p -> true));
        assertNull(stalled.choose(15, HERE, 0, true, List.of(blaze(7, 27)), HALL, p -> true));
    }
}
