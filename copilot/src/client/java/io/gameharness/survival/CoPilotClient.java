package io.gameharness.survival;

import net.fabricmc.api.ClientModInitializer;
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
    private KeyBinding toggle;
    private boolean toggleHeld;
    private ClientWorld world;
    private ClientPlayerEntity captain;
    private CoPilotPartner partner;
    private Motor motor;
    private Perception perception;
    private int tick;
    private int stationaryAfter;

    @Override
    public void onInitializeClient() {
        instance = this;
        toggle = KeyBindingHelper.registerKeyBinding(new KeyBinding("key.gameharness_copilot.toggle",
            GLFW.GLFW_KEY_K, KeyBinding.GAMEPLAY_CATEGORY));
        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> leaveWorld(client));
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (screen instanceof ChatScreen) return;
            ScreenKeyboardEvents.allowKeyPress(screen).register((current, key, scan, mods) -> {
                if (partner == null || !toggle.matchesKey(key, scan)) return true;
                disable(client);
                return false;
            });
            ScreenEvents.afterRender(screen).register((current, context, mouseX, mouseY, delta) -> {
                if (partner == null) return;
                context.drawCenteredTextWithShadow(client.textRenderer,
                    "Мышь у напарника  ·  " + keyName(toggle) + " — забрать", current.width / 2, 6, 0xFFFFBB44);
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
        if (world != client.world || captain != client.player) {
            if (partner != null) partner.yieldControl();
            world = client.world;
            captain = client.player;
            if (partner != null && captain != null && world != null) startPartner(client);
        }
        if (togglePressed(toggle) && client.currentScreen == null && client.isWindowFocused()) {
            if (partner != null) {
                disable(client);
            } else if (KeyBindingHelper.getBoundKeyOf(toggle).getCategory() == InputUtil.Type.MOUSE) {
                say(client, "Назначь включение напарника на клавишу клавиатуры, чтобы вернуть мышь.");
            } else if (playable(client)) {
                startPartner(client);
                CoPilotMouse.of(client).copilot$changeOwner(true);
                say(client, "Я за мышью. Подойди к дереву и остановись. " + keyName(toggle) + " — забрать мышь.");
            } else {
                say(client, "Включи меня в одиночном мире в режиме выживания.");
            }
        }
        if (partner == null || partner.finished()) return;
        tick++;
        if (!canAct(client)) {
            partner.yieldControl();
            return;
        }
        motor.beginTick(tick);
        partner.tick(tick);
    }

    private void startPartner(MinecraftClient client) {
        if (motor == null) {
            // Motor installs one block-break listener for the lifetime of this client.
            perception = new Perception(client, false);
            motor = new Motor(client, perception);
            perception.close();
        }
        motor.resetForLife();
        perception.resetForLife();
        perception.observedLogs().clear();
        partner = new CoPilotPartner(client, motor, perception, keyName(toggle));
        stationaryAfter = tick + 6;
    }

    private void disable(MinecraftClient client) {
        releaseMouse(client);
        say(client, "Мышь снова твоя.");
    }

    private void releaseMouse(MinecraftClient client) {
        if (partner == null) return;
        partner.yieldControl();
        partner = null;
        CoPilotMouse.of(client).copilot$changeOwner(false);
    }

    private void leaveWorld(MinecraftClient client) {
        releaseMouse(client);
        captain = null;
        world = null;
    }

    // Pausing an action never transfers the mouse back to the player.
    private boolean canAct(MinecraftClient client) {
        if (captain != client.player || world != client.world || !playable(client)
                || !client.isWindowFocused() || client.getOverlay() != null || client.isPaused()
                || captain.isSleeping() || captain.hasVehicle()) return false;
        if (client.currentScreen != null) return true;
        var keys = client.options;
        if (!client.mouse.isCursorLocked() || keys.attackKey.isPressed() || keys.useKey.isPressed()
                || keys.forwardKey.isPressed() || keys.backKey.isPressed() || keys.leftKey.isPressed()
                || keys.rightKey.isPressed() || keys.jumpKey.isPressed() || keys.sneakKey.isPressed()
                || captain.isUsingItem() || !captain.isOnGround() || captain.isTouchingWater()) {
            stationaryAfter = tick + 6;
        }
        return tick >= stationaryAfter;
    }

    public static void renderFrame() {
        var self = instance;
        if (self == null || self.partner == null || self.partner.finished()) return;
        var client = MinecraftClient.getInstance();
        if (self.canAct(client)) {
            self.partner.renderFrame();
        } else if (client.player == self.captain && self.captain != null) {
            self.partner.yieldControl();
        }
    }

    public static boolean miningTargetUnderCursor() {
        var client = MinecraftClient.getInstance();
        return instance != null && instance.partner != null && client.currentScreen == null && instance.canAct(client)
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
