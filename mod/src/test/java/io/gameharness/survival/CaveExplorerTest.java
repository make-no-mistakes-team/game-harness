package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import net.minecraft.util.math.BlockPos;
import org.junit.jupiter.api.Test;

final class CaveExplorerTest {

    @Test
    void ravineEntranceOutranksShallowSmallCaveMouth() {
        BlockPos player = new BlockPos(0, 68, 0);
        CaveExplorer.Entrance smallCave = new CaveExplorer.Entrance(new BlockPos(12, 66, 0), 62, false, 100);
        CaveExplorer.Entrance deepRavine = new CaveExplorer.Entrance(new BlockPos(24, 65, 0), 34, true, 100);
        double smallScore = CaveExplorer.scoreEntrance(player, smallCave);
        double ravineScore = CaveExplorer.scoreEntrance(player, deepRavine);
        assertTrue(ravineScore > smallScore + 30.0,
            "Deep ravine (" + ravineScore + ") should strongly outrank shallow cave mouth (" + smallScore + ")");
    }

    @Test
    void frontierScorerPrefersDeeperDarkPassageOverShallowSideShelf() {
        BlockPos player = new BlockPos(0, 50, 0);
        List<CaveExplorer.FrontierCandidate> cands = List.of(
            new CaveExplorer.FrontierCandidate(new BlockPos(6, 52, 0), 10, true, false, false),
            new CaveExplorer.FrontierCandidate(new BlockPos(10, 36, 2), 0, true, false, false),
            new CaveExplorer.FrontierCandidate(new BlockPos(8, 30, 0), 0, true, true, false) // lava hazard — must skip!
        );
        BlockPos best = CaveExplorer.scoreBestFrontier(cands, player, -90f, -54);
        assertEquals(new BlockPos(10, 36, 2), best);
    }

    @Test
    void shallowDeadEndCaveTriggersCleanExitToSurface() {
        CaveExplorer.CaveVerdict verdict = CaveExplorer.classifyCaveVerdict(
            52, 46, -54, false, 140, 240, false);
        assertEquals(CaveExplorer.CaveVerdict.EXIT_SHALLOW_CAVE, verdict);
    }

    @Test
    void shallowCaveAbandonsHorizontalWanderingWhenNotGettingDeeper() {
        CaveExplorer.CaveVerdict verdict = CaveExplorer.classifyCaveVerdict(
            58, 56, 16, true, 40, 520, false);
        assertEquals(CaveExplorer.CaveVerdict.EXIT_SHALLOW_CAVE, verdict);
    }

    @Test
    void frontierScorerRejectsHighUpwardLedgesWhileFarAboveTargetDepth() {
        BlockPos player = new BlockPos(0, 60, 0);
        List<CaveExplorer.FrontierCandidate> cands = List.of(
            new CaveExplorer.FrontierCandidate(new BlockPos(6, 72, 2), 0, true, false, false),
            new CaveExplorer.FrontierCandidate(new BlockPos(-5, 68, 4), 2, true, false, false)
        );
        assertNull(CaveExplorer.scoreBestFrontier(cands, player, 0f, 16));
    }

    @Test
    void shallowCaveContinuesWhileVisibleOreRemains() {
        CaveExplorer.CaveVerdict verdict = CaveExplorer.classifyCaveVerdict(
            52, 46, 16, false, 300, 300, true);
        assertEquals(CaveExplorer.CaveVerdict.CONTINUE_EXPLORING, verdict);
    }

    @Test
    void deepDeepslateDeadEndTransitionsToBranchMiningInsteadOfClimbingOut() {
        CaveExplorer.CaveVerdict verdict = CaveExplorer.classifyCaveVerdict(
            -34, -38, -54, false, 200, 260, false);
        assertEquals(CaveExplorer.CaveVerdict.TRANSITION_DEEP_MINE, verdict);
    }

    @Test
    void exhaustedEntranceIsSkippedWhenPickingNextSurfaceCave() {
        CaveExplorer explorer = new CaveExplorer();
        BlockPos player = new BlockPos(0, 68, 0);
        List<Perception.CaveSight> sights = List.of(
            new Perception.CaveSight(new BlockPos(10, 64, 0), 58, 6, false, 10),
            new Perception.CaveSight(new BlockPos(-18, 63, 4), 40, 12, true, 10)
        );
        explorer.ingestObservations(sights, player, 15, 10);
        CaveExplorer.Entrance first = explorer.pickBestSurfaceEntrance(player);
        assertNotNull(first);
        assertTrue(first.ravineLike, "Should pick ravine first");
        explorer.beginApproachEntrance(first, 15);
        explorer.markActiveEntranceExhausted(200);

        CaveExplorer.Entrance second = explorer.pickBestSurfaceEntrance(player);
        assertNotNull(second);
        assertFalse(second.ravineLike, "After exhausting ravine, should pick remaining unexhausted cave mouth");
        assertEquals(1, explorer.exhaustedCaveCount());
    }

    @Test
    void frontierScorerSteersTowardVisibleCaveLightAndAudioCue() {
        BlockPos player = new BlockPos(0, -24, 0);
        BlockPos eastGlow = new BlockPos(36, -24, 0);
        List<CaveExplorer.FrontierCandidate> cands = List.of(
            new CaveExplorer.FrontierCandidate(new BlockPos(-10, -26, 0), 0, true, false, false),
            new CaveExplorer.FrontierCandidate(new BlockPos(12, -24, 0), 0, true, false, false)
        );
        BlockPos best = CaveExplorer.scoreBestFrontier(cands, player, 90f, -54, 0.0, eastGlow);
        assertEquals(new BlockPos(12, -24, 0), best);
    }

    @Test
    void caveVerdictNeverAbandonsCaveWithVisibleCaveLight() {
        CaveExplorer.CaveVerdict verdict = CaveExplorer.classifyCaveVerdict(
            -10, -10, -54, true, 400, 600, false, true);
        assertEquals(CaveExplorer.CaveVerdict.CONTINUE_EXPLORING, verdict);
    }

    @Test
    void dugStaircasesAreRecordedAndPersistAcrossRespawn() {
        CaveExplorer explorer = new CaveExplorer();
        explorer.recordManualDescentProgress(new BlockPos(10, 64, -20), 0, 100);
        explorer.recordManualDescentProgress(new BlockPos(14, 58, -20), 8, 160);
        assertTrue(explorer.dugStaircases().isEmpty(), "Should wait until >=10 blocks vertical drop");
        explorer.recordManualDescentProgress(new BlockPos(24, 50, -20), 22, 260);
        assertEquals(1, explorer.dugStaircases().size());
        assertEquals(new BlockPos(10, 64, -20), explorer.dugStaircases().get(0).entryPos);
        assertEquals(new BlockPos(24, 50, -20), explorer.dugStaircases().get(0).deepestPos);

        // Respawn must keep recorded dug staircases so the agent can reuse them!
        explorer.resetForLife();
        assertEquals(1, explorer.dugStaircases().size());
        assertEquals(14, explorer.dugStaircases().get(0).depthDrop());
    }

    @Test
    void meatSmeltTargetsRecognizeGenericAndSpecificMeats() {
        assertTrue(TaskRunner.isMeatSmeltTarget("raw_meat"));
        assertTrue(TaskRunner.isMeatSmeltTarget("raw_beef"));
        assertTrue(TaskRunner.isMeatSmeltTarget("minecraft:porkchop"));
        assertTrue(TaskRunner.isMeatSmeltTarget("mutton"));
        assertTrue(TaskRunner.isMeatSmeltTarget("chicken"));
        assertFalse(TaskRunner.isMeatSmeltTarget("raw_iron"));
    }

    @Test
    void darkOakForestShadeIsNotTreatedAsNaturalCave() {
        // Surface under thick Dark Oak leaves (skyLight=6, no rock roof) -> NOT a cave!
        assertFalse(CaveExplorer.isInsideNaturalCave(66, 6, false));
        assertFalse(CaveExplorer.isInsideNaturalCave(63, 4, false));
        // Actual shaded rock-roofed cave entrance or deep underground -> IS a cave
        assertTrue(CaveExplorer.isInsideNaturalCave(60, 4, true));
        assertTrue(CaveExplorer.isInsideNaturalCave(50, 0, false));
    }

    @Test
    void reachingFrontierMarksSectorVisitedAndExhaustedPocketSealsItsCells() {
        CaveExplorer explorer = new CaveExplorer();
        BlockPos entry = new BlockPos(112, 62, 65);
        BlockPos pocket = new BlockPos(109, 57, 72);
        BlockPos frontierA = new BlockPos(108, 55, 72);
        BlockPos frontierB = new BlockPos(111, 59, 71);

        explorer.beginExploringCave(entry, 100);
        explorer.setActiveFrontier(frontierA);
        assertFalse(explorer.isVisitedOrUnreachable(frontierA));
        explorer.markFrontierVisited(frontierA);
        assertTrue(explorer.isVisitedOrUnreachable(frontierA));
        assertNull(explorer.activeFrontier());

        List<Perception.CaveSight> sights = List.of(
            new Perception.CaveSight(frontierB, 57, 4, false, 150),
            new Perception.CaveSight(new BlockPos(150, 40, 120), 30, 0, false, 150)
        );
        explorer.markCavePocketExhausted(sights, pocket, 200);
        assertTrue(explorer.isVisitedOrUnreachable(frontierB), "Exhausted pocket edge cell must be sealed");
        assertTrue(explorer.isNearExhaustedEntrance(pocket, 18.0), "Pocket area must be marked exhausted");
        assertFalse(explorer.isVisitedOrUnreachable(new BlockPos(150, 40, 120)), "Distant real cave must remain unvisited");
    }

    @Test
    void brokenInCaveContinuesExploringConnectedPassagesBeyondSixBlocksFromTargetY() {
        VanillaTags.load();
        CaveExplorer explorer = new CaveExplorer();
        Perception sight = new Perception(null, false);
        BlockPos entry = new BlockPos(30, 16, 16);
        BlockPos deeper = new BlockPos(36, 7, 16);
        sight.recordObserved(deeper.down(), net.minecraft.block.Blocks.STONE.getDefaultState(), false);
        sight.recordObserved(deeper, net.minecraft.block.Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(deeper.up(), net.minecraft.block.Blocks.AIR.getDefaultState(), false);
        sight.recordCaveFace(net.minecraft.block.Blocks.STONE.getDefaultState(), deeper, entry,
            net.minecraft.util.math.Vec3d.ofCenter(entry), 0, 0, 100);
        explorer.beginExploringCave(entry, 100, true);
        BlockPos next = explorer.selectBestCaveFrontier(sight, new BlockPos(32, 13, 16), 0f, 16, null, null, 110);
        assertEquals(deeper, next, "Connected cave passage at y=7 should still be explored after breaking in at y=16");
    }
}
