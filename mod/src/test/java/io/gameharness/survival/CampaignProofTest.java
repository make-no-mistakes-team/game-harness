package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.HashMap;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.gui.screen.CreditsScreen;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class CampaignProofTest {
    @BeforeAll
    static void bootstrap() {
        VanillaTags.load();
    }

    private static CreditsScreen credits(boolean endPoem) {
        return new CreditsScreen(endPoem, () -> fail("Observing credits must not dismiss them"));
    }

    @Test void gateApproachMustLeadIntoTheFieldAndNotStopDiagonallyBehindTheFrame() {
        var field = new BlockPos(-34, 35, 15);
        var corner = BlockPos.ofFloored(-34.7, 35, 16.6);
        for (var axis : java.util.List.of(net.minecraft.util.math.Direction.Axis.X, net.minecraft.util.math.Direction.Axis.Z)) {
            var portal = Blocks.NETHER_PORTAL.getDefaultState().with(net.minecraft.block.NetherPortalBlock.AXIS, axis);
            var approach = TaskRunner.gateApproach(field, portal);
            assertFalse(approach.isSatisfied(corner.getX(), corner.getY(), corner.getZ()));
            boolean alongX = axis == net.minecraft.util.math.Direction.Axis.X;
            assertEquals(alongX, approach.isSatisfied(-34, 35, 16));
            assertEquals(!alongX, approach.isSatisfied(-35, 35, 15));
            assertTrue(approach.isSatisfied(-34, 35, 15));
            assertFalse(approach.isSatisfied(-34, 37, 15));
        }
        var exit = TaskRunner.gateApproach(field, Blocks.END_PORTAL.getDefaultState());
        assertTrue(exit.isSatisfied(-34, 36, 16));
        assertTrue(exit.isSatisfied(-33, 35, 15));
    }

    @Test void transferReceiptsRequireTheIntendedFieldAndDirection() {
        var cast = new TaskRunner.Task("build", TaskRunner.TaskKind.CAST_PORTAL, "shore", 1, null, true, "model");
        var gate = new TaskRunner.Task("travel", TaskRunner.TaskKind.INTERACT_BLOCK, "nether_portal", 1, null, true, "model");
        assertTrue(TaskRunner.expectedTransfer(cast, World.OVERWORLD, World.NETHER, true, false));
        assertFalse(TaskRunner.expectedTransfer(cast, World.OVERWORLD, World.NETHER, false, true));
        assertFalse(TaskRunner.expectedTransfer(cast, World.NETHER, World.OVERWORLD, true, true));
        assertFalse(TaskRunner.expectedTransfer(gate, World.OVERWORLD, World.END, false, true));
        assertFalse(TaskRunner.expectedTransfer(gate, World.OVERWORLD, World.NETHER, false, false));
        assertTrue(TaskRunner.expectedTransfer(gate, World.NETHER, World.OVERWORLD, false, true));
    }

    @Test void firstWorldRenderAfterLoadingStartsTheLandingCheck() {
        var landing = new PortalArrival();
        landing.rendered(1);
        assertFalse(landing.active(3));
        landing.begin(10);
        assertTrue(landing.active(43));
        landing.rendered(44);
        landing.rendered(54);
        assertTrue(landing.active(73));
        assertFalse(landing.active(74));
        landing.begin(80);
        assertFalse(landing.active(160));
        landing.begin(200);
        landing.clear();
        assertFalse(landing.active(202));
    }

    @Test void doNotWalkOffTheNewPortalIntoAnUnseenDropOrFire() {
        var seen = new HashMap<BlockPos, BlockState>();
        var feet = BlockPos.ORIGIN;
        var gaze = new Vec3d(1, 0, 0);
        seen.put(feet, Blocks.NETHER_PORTAL.getDefaultState());
        seen.put(feet.down(), Blocks.OBSIDIAN.getDefaultState());
        for (var p : new BlockPos[] {feet.east(), feet.west()}) {
            seen.put(p, Blocks.AIR.getDefaultState());
            seen.put(p.up(), Blocks.AIR.getDefaultState());
        }
        assertNull(PortalArrival.choose(feet, gaze, seen::get));
        seen.put(feet.east().down(), Blocks.MAGMA_BLOCK.getDefaultState());
        assertNull(PortalArrival.choose(feet, gaze, seen::get));
        seen.put(feet.east().down(), Blocks.NETHERRACK.getDefaultState());
        seen.put(feet.west().down(), Blocks.OBSIDIAN.getDefaultState());
        assertEquals(feet.east(), PortalArrival.choose(feet, gaze, seen::get));
        seen.put(feet.east(), Blocks.FIRE.getDefaultState());
        assertEquals(feet.west(), PortalArrival.choose(feet, gaze, seen::get));
        seen.put(feet.west().up(), Blocks.NETHERRACK.getDefaultState());
        assertNull(PortalArrival.choose(feet, gaze, seen::get));
    }

    @Test void netherEntryEndsOnlyThePortalBenchmarkAndVisitsSurviveRespawn() {
        var proof = new CampaignProof();
        assertFalse(proof.observeAlive(World.OVERWORLD, false));
        assertTrue(proof.observeAlive(World.NETHER, false));
        assertTrue(proof.dimensionGoalReached("nether_portal"));
        assertFalse(proof.dimensionGoalReached("beat_game"));
        assertFalse(proof.dimensionGoalReached("custom"));
        assertFalse(proof.observeAlive(World.NETHER, false));
        assertTrue(proof.observeAlive(World.OVERWORLD, false));
        assertFalse(proof.dimensionGoalReached("nether_portal"));
        assertTrue(proof.observeAlive(World.END, false));
        var visit = new JsonObject();
        proof.addProgress(visit, "beat_game", false);
        assertTrue(visit.get("end_visited").getAsBoolean());
        assertFalse(visit.get("credits_seen").getAsBoolean());
        assertFalse(visit.get("won").getAsBoolean());
        proof.observeAlive(World.OVERWORLD, true);
        assertTrue(proof.endVisited());
        assertFalse(proof.dimensionGoalReached("beat_game"));
        proof.observeAlive(World.END, false);
        proof.observeScreen(credits(true));
        proof.observeAlive(World.END, false);
        assertTrue(proof.dimensionGoalReached("beat_game"));
        assertFalse(proof.dimensionGoalReached("custom"));
        var terminal = new JsonObject();
        proof.addProgress(terminal, "beat_game", true);
        assertTrue(terminal.get("won").getAsBoolean());
        assertTrue(terminal.get("end_visited").getAsBoolean());
        assertTrue(terminal.get("credits_seen").getAsBoolean());
        assertFalse(new CampaignProof().endVisited());
    }

    @Test void creditsDuringAWorldGapWaitForALiveEndPlayer() {
        var proof = new CampaignProof();
        proof.observeAlive(World.END, false);
        proof.observeScreen(credits(true));
        // Missing player/world: no live observation until the connection settles.
        proof.observeScreen(null);
        assertFalse(proof.dimensionGoalReached("beat_game"));
        proof.observeAlive(World.END, false);
        assertTrue(proof.dimensionGoalReached("beat_game"));
    }

    @Test void menuCreditsUnrelatedScreensAndInterruptedTransfersCannotSupplyProof() {
        var proof = new CampaignProof();
        proof.observeScreen(credits(true));
        proof.observeAlive(World.END, false);
        assertFalse(proof.dimensionGoalReached("beat_game"));
        assertFalse(proof.observeScreen(credits(false)));
        proof.observeAlive(World.END, false);
        assertFalse(proof.dimensionGoalReached("beat_game"));
        proof.observeScreen(credits(true));
        proof.observeAlive(World.END, true);
        assertFalse(proof.dimensionGoalReached("beat_game"));
        proof.observeScreen(credits(true));
        proof.observeAlive(World.OVERWORLD, false);
        proof.observeAlive(World.END, false);
        assertFalse(proof.dimensionGoalReached("beat_game"));
        assertFalse(proof.creditsSeen());
    }

    @Test void onlyCustomAcceptsAReportAndItIsNeverAVerifiedWin() {
        var proof = new CampaignProof();
        for (String goal : new String[]{"wooden_pickaxe", "stone_pickaxe", "iron_pickaxe", "diamond",
                "diamond_pickaxe", "nether_portal", "beat_game", "unknown"}) {
            assertFalse(CampaignProof.acceptsReport(goal, true), goal);
        }
        assertFalse(CampaignProof.acceptsReport("custom", false));
        var terminal = new JsonObject();
        proof.addProgress(terminal, "custom", CampaignProof.acceptsReport("custom", true));
        assertFalse(terminal.get("won").getAsBoolean());
        assertTrue(terminal.get("custom_complete").getAsBoolean());
        var benchmark = new JsonObject();
        proof.addProgress(benchmark, "diamond", true);
        assertTrue(benchmark.get("won").getAsBoolean());
        assertFalse(benchmark.has("custom_complete"));
    }

    @Test void anOverworldStaircaseIsNotANetherRouteButRemainsAvailableOnReturn() {
        var caves = new CaveExplorer();
        var top = new BlockPos(0, 60, 0);
        caves.enterDimension(World.OVERWORLD);
        caves.recordManualDescentProgress(top, 0, 10);
        caves.recordManualDescentProgress(top.east(12).down(12), 24, 50);
        caves.resetForLife();
        caves.enterDimension(World.NETHER);
        assertTrue(caves.dugStaircases().isEmpty());
        caves.recordManualDescentProgress(top, 24, 80);
        caves.recordManualDescentProgress(top.south(15).down(15), 54, 150);
        assertEquals(15, caves.dugStaircases().getFirst().depthDrop());
        caves.resetForLife();
        caves.enterDimension(World.OVERWORLD);
        assertEquals(12, caves.dugStaircases().getFirst().depthDrop());
    }
}
