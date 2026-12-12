package io.gameharness.survival;

import net.minecraft.client.MinecraftClient;

/** Access to the Minecraft pointer. Physical events enter through Mouse's GLFW callbacks. */
public interface CoPilotMouse {
    static CoPilotMouse of(MinecraftClient client) {
        return (CoPilotMouse) client.mouse;
    }

    void copilot$changeOwner(boolean agent);
    void copilot$pointAt(double guiX, double guiY);
}
