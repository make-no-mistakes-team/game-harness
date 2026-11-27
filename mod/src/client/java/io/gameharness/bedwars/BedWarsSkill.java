package io.gameharness.bedwars;

import net.minecraft.client.MinecraftClient;

interface BedWarsSkill {
    /** Null while running; a terminal receipt states whether the effect was observed. */
    Result tick(MinecraftClient client, long tick);

    record Result(boolean applied, String reason) { }
}
