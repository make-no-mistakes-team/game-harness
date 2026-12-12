package io.gameharness.survival;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.MathHelper;
import net.minecraft.world.GameMode;
import org.lwjgl.glfw.GLFW;

/** The shared controls client owns no keyboard bindings other than its opt-in toggle. */
public final class CoPilotClient implements ClientModInitializer {
    private static CoPilotClient instance;
    private KeyBinding toggle;
    private boolean toggleHeld;
    private ClientWorld world;
    private ClientPlayerEntity captain;
    private CoPilotPartner partner;
    private Motor motor;
    private Perception perception;
    private int tick;
    private int manualUntil;
    private float lastYaw;
    private float lastPitch;

    @Override
    public void onInitializeClient() {
        instance = this;
        toggle = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.gameharness_copilot.toggle",
            GLFW.GLFW_KEY_K, KeyBinding.GAMEPLAY_CATEGORY));
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> leaveWorld());
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (!(screen instanceof InventoryScreen || screen instanceof CraftingScreen)) return;
            ScreenKeyboardEvents.beforeKeyPress(screen).register((current, key, scan, mods) -> {
                if (partner != null && toggle.matchesKey(key, scan)) disable(client);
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
        if (world != client.world || captain != client.player) {
            leaveWorld();
            world = client.world;
            captain = client.player;
        }
        if (partner != null && !playable(client)) disable(client);
        if (togglePressed(toggle) && client.currentScreen == null && client.isWindowFocused()) {
            if (partner != null) {
                disable(client);
            } else if (playable(client)) {
                if (motor == null) {
                    // Motor installs one block-break listener for the lifetime of this client.
                    perception = new Perception(client, false);
                    motor = new Motor(client, perception);
                    // This mode uses only visible blocks. Do not retain an audio listener when idle.
                    perception.close();
                }
                motor.resetForLife();
                perception.resetForLife();
                perception.observedLogs().clear();
                rememberView();
                partner = new CoPilotPartner(client, motor, perception);
                manualUntil = tick + 6;
                say(client, "Я за мышью. Подойди к дереву и остановись. " + keyName(toggle) + " — вернуть управление.");
            } else {
                say(client, "Включи меня в одиночном мире в режиме выживания.");
            }
        }
        if (partner == null) return;
        tick++;
        if (manualControl(client)) {
            partner.yieldControl();
            rememberView();
            return;
        }
        motor.beginTick(tick);
        partner.tick(tick);
        if (partner.finished()) partner = null;
    }

    private void disable(MinecraftClient client) {
        partner.yieldControl();
        partner = null;
        say(client, "Мышь снова твоя.");
    }

    private void leaveWorld() {
        if (partner != null) partner.yieldControl();
        partner = null;
        captain = null;
        world = null;
    }

    private void rememberView() {
        lastYaw = captain.getYaw();
        lastPitch = captain.getPitch();
    }

    private boolean manualControl(MinecraftClient client) {
        if (!client.isWindowFocused() || client.getOverlay() != null || client.isPaused()
                || captain.isSleeping() || captain.hasVehicle()) return true;
        long handle = client.getWindow().getHandle();
        if (GLFW.glfwGetMouseButton(handle, GLFW.GLFW_MOUSE_BUTTON_LEFT) == GLFW.GLFW_PRESS
                || GLFW.glfwGetMouseButton(handle, GLFW.GLFW_MOUSE_BUTTON_RIGHT) == GLFW.GLFW_PRESS) {
            manualUntil = tick + 24;
        }
        if (client.currentScreen != null) return tick < manualUntil;
        if (Math.abs(MathHelper.wrapDegrees(captain.getYaw() - lastYaw)) > 0.1f
                || Math.abs(captain.getPitch() - lastPitch) > 0.1f) manualUntil = tick + 24;
        var keys = client.options;
        if (!client.mouse.isCursorLocked() || keys.attackKey.isPressed() || keys.useKey.isPressed()
                || keys.forwardKey.isPressed() || keys.backKey.isPressed() || keys.leftKey.isPressed()
                || keys.rightKey.isPressed() || keys.jumpKey.isPressed() || keys.sneakKey.isPressed()
                || captain.isUsingItem() || !captain.isOnGround() || captain.isTouchingWater()) {
            manualUntil = Math.max(manualUntil, tick + 6);
        }
        return tick < manualUntil;
    }

    private boolean hasControl(MinecraftClient client) {
        return partner != null && captain == client.player && world == client.world && playable(client)
            && !manualControl(client);
    }

    public static void renderFrame() {
        var self = instance;
        if (self == null || self.partner == null) return;
        var client = MinecraftClient.getInstance();
        if (self.hasControl(client)) {
            self.partner.renderFrame();
            self.rememberView();
        } else if (client.player == self.captain && self.captain != null) {
            self.partner.yieldControl();
            self.rememberView();
        }
    }

    public static boolean miningTargetUnderCursor() {
        var client = MinecraftClient.getInstance();
        return instance != null && instance.hasControl(client) && client.currentScreen == null
            && instance.partner.miningTargetUnderCursor();
    }

    static String keyName(KeyBinding binding) {
        return binding.getBoundKeyLocalizedText().getString();
    }

    static void say(MinecraftClient client, String message) {
        client.inGameHud.getChatHud().addMessage(Text.literal("Напарник ").formatted(Formatting.GOLD)
            .append(Text.literal(message).formatted(Formatting.WHITE)));
    }
}
