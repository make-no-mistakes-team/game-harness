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
    private static CoPilotScene.Landmark place(String id, String kind, BlockPos pos, boolean visible) {
        return new CoPilotScene.Landmark(id, kind, pos, Vec3d.ofCenter(pos), visible, false,
            pos.getManhattanDistance(BlockPos.ORIGIN), 0, null, visible ? "visible" : "remembered", 100, 0, List.of());
    }

    @Test
    void nearbyTerrainCannotHideRememberedWorkstationsOrThreats() {
        var values = new java.util.ArrayList<CoPilotScene.Landmark>();
        for (int i = 0; i < 80; i++) values.add(place("d" + i, "dirt", new BlockPos(i % 8, i / 8, 0), true));
        values.add(place("bench", "crafting_table", new BlockPos(55, 0, 0), false));
        values.add(place("furnace", "furnace", new BlockPos(45, 0, 0), false));
        values.add(place("cave", "cave", new BlockPos(40, 0, 0), false));
        values.add(place("danger", "threat:creeper", new BlockPos(5, 0, 0), true));
        var chosen = CoPilotScene.select(values, 40);
        assertTrue(chosen.stream().anyMatch(p -> p.id().equals("bench")));
        assertTrue(chosen.stream().anyMatch(p -> p.id().equals("furnace")));
        assertTrue(chosen.stream().anyMatch(p -> p.id().equals("cave")));
        assertEquals("danger", chosen.getFirst().id());
        assertTrue(chosen.size() <= 40);
        assertTrue(chosen.stream().filter(p -> p.kind().equals("dirt")).count() < 10);
    }

    @Test
    void directionalHazardsDoNotTreatDistantOrOppositeLavaAsBlocking() {
        var start = new Vec3d(0, 65, 0);
        var finish = new Vec3d(0, 65, 12);
        assertTrue(CoPilotScene.corridorHazard(start, finish, new Vec3d(1, 64.5, 6)));
        assertFalse(CoPilotScene.corridorHazard(start, finish, new Vec3d(4, 65, 6)));
        assertFalse(CoPilotScene.corridorHazard(start, finish, new Vec3d(0, 30, 6)));
        assertFalse(CoPilotScene.corridorHazard(start, finish, new Vec3d(0, 65, -2)));
        assertFalse(CoPilotScene.corridorHazard(start, start, start));
    }
}
