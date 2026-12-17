package io.gameharness.survival;

import com.google.gson.JsonObject;
import net.minecraft.Bootstrap;
import net.minecraft.SharedConstants;
import net.minecraft.client.gui.screen.CreditsScreen;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class CampaignProofTest {
    @BeforeAll
    static void bootstrap() {
        SharedConstants.createGameVersion();
        Bootstrap.initialize();
    }

    private static CreditsScreen credits(boolean endPoem) {
        return new CreditsScreen(endPoem, () -> fail("Observing credits must not dismiss them"));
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
