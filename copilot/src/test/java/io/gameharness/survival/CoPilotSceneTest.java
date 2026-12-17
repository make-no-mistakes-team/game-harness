package io.gameharness.survival;

import java.util.List;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class CoPilotSceneTest {
    @Test
    void bearingsDescribeTheCurrentViewIncludingNorthWrap() {
        Vec3d eye = new Vec3d(15, 70, 20);
        assertEquals(0, CoPilotScene.relativeBearing(0, eye, eye.add(0, 0, 6)), .0001);
        assertEquals(90, CoPilotScene.relativeBearing(0, eye, eye.add(-6, 0, 0)), .0001);
        assertEquals(-90, CoPilotScene.relativeBearing(0, eye, eye.add(6, 0, 0)), .0001);
        assertEquals(0, CoPilotScene.relativeBearing(180, eye, eye.add(0, 0, -6)), .0001);
        assertEquals(2, CoPilotScene.relativeBearing(179, eye,
            eye.add(-Math.sin(Math.toRadians(-179)), 0, Math.cos(Math.toRadians(-179)))), .0001);
        assertEquals(0, CoPilotScene.relativeBearing(95, eye, eye.add(0, 20, 0)), .0001);
        assertEquals(CoPilotScene.sector(-179), CoPilotScene.sector(181));
    }

    @Test
    void routeAdviceCannotPromiseConstructionHiddenExcavationOrALongDrop() {
        var from = new BlockPos(0, 70, 0);
        var to = from.north();
        assertTrue(CoPilotScene.safeStep(new Pathfinder.Step(from, to, Pathfinder.MoveKind.WALK, List.of(), List.of(), 1)));
        assertFalse(CoPilotScene.safeStep(new Pathfinder.Step(from, to, Pathfinder.MoveKind.WALK, List.of(to), List.of(), 1)));
        assertFalse(CoPilotScene.safeStep(new Pathfinder.Step(from, to, Pathfinder.MoveKind.BRIDGE, List.of(), List.of(to.down()), 1)));
        assertFalse(CoPilotScene.safeStep(new Pathfinder.Step(from, to.down(2), Pathfinder.MoveKind.DROP, List.of(), List.of(), 1)));
        assertTrue(CoPilotScene.safeStep(new Pathfinder.Step(from, to.down(), Pathfinder.MoveKind.DROP, List.of(), List.of(), 1)));
        assertFalse(CoPilotScene.safeStep(new Pathfinder.Step(from, to.up(), Pathfinder.MoveKind.PILLAR, List.of(), List.of(), 1)));
    }
}
