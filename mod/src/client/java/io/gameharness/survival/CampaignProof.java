package io.gameharness.survival;

import com.google.gson.JsonObject;
import net.minecraft.client.gui.screen.CreditsScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.registry.RegistryKey;
import net.minecraft.world.World;

/** Observations for this attempt only. The host checks any win against the closed save. */
final class CampaignProof {
    private RegistryKey<World> dimension;
    private boolean endVisited;
    private boolean pendingCredits;
    private boolean creditsSeen;

    boolean endVisited() { return endVisited; }
    boolean creditsSeen() { return creditsSeen; }
    RegistryKey<World> dimension() { return dimension; }

    boolean observeScreen(Screen screen) {
        // In 1.21.4 GAME_WON opens the non-pausing End poem; menu credits pause.
        if (!(screen instanceof CreditsScreen credits) || credits.shouldPause()) return false;
        if (dimension == World.END) pendingCredits = true;
        return true;
    }

    /** Missing player/world ticks don't count as a death or a second observation. */
    boolean observeAlive(RegistryKey<World> current, boolean respawn) {
        boolean changed = dimension != null && dimension != current;
        dimension = current;
        if (current == World.END) {
            endVisited = true;
            if (pendingCredits && !respawn) creditsSeen = true;
        }
        pendingCredits = false;
        return changed;
    }

    boolean dimensionGoalReached(String goal) {
        return switch (goal) {
            case "nether_portal" -> dimension == World.NETHER;
            case "beat_game" -> dimension == World.END && creditsSeen;
            default -> false;
        };
    }

    static boolean acceptsReport(String goal, boolean declared) {
        return declared && "custom".equals(goal);
    }

    void addProgress(JsonObject out, String goal, boolean complete) {
        boolean custom = "custom".equals(goal);
        out.addProperty("won", complete && !custom);
        if (custom) out.addProperty("custom_complete", complete);
        if ("beat_game".equals(goal)) {
            out.addProperty("end_visited", endVisited);
            out.addProperty("credits_seen", creditsSeen);
        }
    }
}
