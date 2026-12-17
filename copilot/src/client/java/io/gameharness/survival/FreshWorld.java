package io.gameharness.survival;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.resource.DataConfiguration;
import net.minecraft.world.Difficulty;
import net.minecraft.world.GameMode;
import net.minecraft.world.GameRules;
import net.minecraft.world.gen.GeneratorOptions;
import net.minecraft.world.gen.WorldPresets;
import net.minecraft.world.level.LevelInfo;

/** One opt-in launch. Minecraft owns generation, the spawn point, inventory and saving. */
final class FreshWorld {
    private boolean requested = Boolean.getBoolean("gh.copilot.fresh");
    private boolean pauseAtSpawn;

    void tick(MinecraftClient client) {
        if (requested && client.currentScreen instanceof TitleScreen title && client.getOverlay() == null) {
            requested = false;
            try {
                String name = reserveName(client.getLevelStorage().getSavesDirectory());
                var data = DataConfiguration.SAFE_MODE;
                var info = new LevelInfo(name, GameMode.SURVIVAL, false, Difficulty.NORMAL, false,
                    new GameRules(data.enabledFeatures()), data);
                client.createIntegratedServerLoader().createAndStart(name, info,
                    GeneratorOptions.createRandom().withBonusChest(false), WorldPresets::createDemoOptions, title);
                pauseAtSpawn = true;
            } catch (IOException e) {
                throw new IllegalStateException("Could not reserve a new Co-Pilot world", e);
            }
        }
        if (pauseAtSpawn && client.player != null && client.world != null && client.currentScreen == null
                && client.getOverlay() == null && client.isInSingleplayer()) {
            pauseAtSpawn = false;
            client.openGameMenu(false);
        }
    }

    static String reserveName(Path saves) throws IOException {
        Files.createDirectories(saves);
        for (int i = 1; ; i++) {
            String name = "Co-Pilot Survival" + (i == 1 ? "" : " " + i);
            try {
                Files.createDirectory(saves.resolve(name));
                return name;
            } catch (FileAlreadyExistsException alreadyUsed) {
                // A previous launch or another client owns this directory.
            }
        }
    }
}
