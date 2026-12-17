package io.gameharness.survival;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ChatScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.world.GameMode;
import org.lwjgl.glfw.GLFW;

/** The shared controls client owns no keyboard bindings other than its opt-in toggle. */
public final class CoPilotClient implements ClientModInitializer {
    private static CoPilotClient instance;
    private final FreshWorld freshWorld = new FreshWorld();
    private KeyBinding toggle;
    private boolean toggleHeld;
    private ClientWorld world;
    private ClientPlayerEntity captain;
    private CoPilotPartner partner;
    private Motor motor;
    private boolean delegated;
    private int tick;

    @Override
    public void onInitializeClient() {
        instance = this;
        toggle = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.gameharness_copilot.toggle",
            GLFW.GLFW_KEY_K, KeyBinding.GAMEPLAY_CATEGORY));
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
        ClientLifecycleEvents.CLIENT_STOPPING.register(this::leaveWorld);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> leaveWorld(client));
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (screen instanceof ChatScreen) return;
            ScreenKeyboardEvents.allowKeyPress(screen).register((current, key, scan, mods) -> {
                if (!delegated || !toggle.matchesKey(key, scan)) return true;
                disable(client);
                return false;
            });
            ScreenEvents.afterRender(screen).register((current, context, mouseX, mouseY, delta) -> {
                if (!delegated || partner == null) return;
                context.drawCenteredTextWithShadow(client.textRenderer, Text.translatable(
                    "copilot.owned", keyName(toggle)), current.width / 2, 6, 0xFFFFBB44);
                String message = partner.screenMessage();
                if (!message.isBlank()) {
                    var lines = client.textRenderer.wrapLines(Text.literal(message), Math.max(100, current.width - 32));
                    int y = current.height - 6 - lines.size() * 10;
                    for (var line : lines) {
                        context.drawCenteredTextWithShadow(client.textRenderer, line, current.width / 2, y, 0xFFFFFFFF);
                        y += 10;
                    }
                }
                context.fill(mouseX - 3, mouseY - 1, mouseX + 4, mouseY + 2, 0xFF201708);
                context.fill(mouseX - 1, mouseY - 3, mouseX + 2, mouseY + 4, 0xFF201708);
                context.fill(mouseX - 3, mouseY, mouseX + 4, mouseY + 1, 0xFFFFBB44);
                context.fill(mouseX, mouseY - 3, mouseX + 1, mouseY + 4, 0xFFFFBB44);
            });
        });
    }

    private boolean playable(MinecraftClient client) {
        return client.isInSingleplayer() && client.player != null && client.player.isAlive()
            && client.interactionManager != null && client.interactionManager.getCurrentGameMode() == GameMode.SURVIVAL;
    }

    boolean togglePressed(KeyBinding binding) {
        // Vanilla counts OS autorepeats as presses. Drain them even on release or in a menu.
        boolean pressed = false;
        while (binding.wasPressed()) pressed = true;
        boolean firstPress = pressed && !toggleHeld;
        toggleHeld = binding.isPressed();
        return firstPress;
    }

    private void onTick(MinecraftClient client) {
        freshWorld.tick(client);
        if (world != client.world || captain != client.player) {
            if (partner != null) partner.close();
            partner = null;
            world = client.world;
            captain = client.player;
        }
        if (togglePressed(toggle) && client.currentScreen == null && client.isWindowFocused()) {
            if (delegated) disable(client);
            else if (KeyBindingHelper.getBoundKeyOf(toggle).getCategory() == InputUtil.Type.MOUSE)
                status(client, "copilot.keyboard");
            else if (!playable(client)) status(client, "copilot.survival");
            else {
                delegated = true;
                CoPilotMouse.of(client).copilot$changeOwner(true);
                status(client, "copilot.enabled");
            }
        }
        if (!delegated) return;
        if (!eligible(client)) {
            if (partner != null) partner.suspend();
            return;
        }
        if (partner == null) {
            // Perception indexes are local to the current ClientWorld. Only the aim motor is
            // reused because its constructor installs a permanent Fabric block-break listener.
            var sight = new Perception(client, false);
            if (motor == null) motor = new Motor(client, sight);
            motor.resetForLife();
            partner = new CoPilotPartner(client, motor, sight);
        }
        partner.tick(++tick);
    }

    private boolean eligible(MinecraftClient client) {
        if (!delegated || captain != client.player || world != client.world || !playable(client)
                || !client.isWindowFocused() || client.getOverlay() != null || client.isPaused()
                || captain.isSleeping() || captain.hasVehicle()) return false;
        return client.currentScreen == null ? client.mouse.isCursorLocked() :
            client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.InventoryScreen ||
            client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.CraftingScreen ||
            client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.FurnaceScreen;
    }

    private void disable(MinecraftClient client) {
        releaseMouse(client);
        status(client, "copilot.released");
    }

    private void releaseMouse(MinecraftClient client) {
        if (!delegated) return;
        delegated = false;
        CoPilotMouse.of(client).copilot$changeOwner(false);
        if (partner != null) partner.suspend();
    }

    private void leaveWorld(MinecraftClient client) {
        releaseMouse(client);
        if (partner != null) partner.close();
        partner = null;
        captain = null;
        world = null;
    }

    private static CoPilotPartner active() {
        var self = instance;
        return self != null && self.partner != null && self.eligible(MinecraftClient.getInstance()) ? self.partner : null;
    }

    public static void renderFrame() {
        var current = active();
        if (current != null) current.renderFrame();
    }

    public static boolean miningTargetUnderCursor() {
        var current = active();
        return current != null && current.miningTargetUnderCursor();
    }

    public static boolean holdingUse() {
        var current = active();
        return current != null && current.holdingUse();
    }

    static void status(MinecraftClient client, String key) {
        client.inGameHud.setOverlayMessage(Text.translatable(key), false);
    }

    static String keyName(KeyBinding binding) {
        return binding.getBoundKeyLocalizedText().getString();
    }

    static void say(MinecraftClient client, String message) {
        client.inGameHud.getChatHud().addMessage(Text.translatable("copilot.name").formatted(Formatting.GOLD)
            .append(Text.literal(message).formatted(Formatting.WHITE)));
    }
}
