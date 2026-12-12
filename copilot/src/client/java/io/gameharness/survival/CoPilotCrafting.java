package io.gameharness.survival;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.item.Items;
import net.minecraft.screen.AbstractCraftingScreenHandler;

import static io.gameharness.survival.CoPilotClient.keyName;
import static io.gameharness.survival.CoPilotClient.say;
import static io.gameharness.survival.GuiHands.RecipeId;

/** A request grants access only to the next matching screen, until the player closes it. */
final class CoPilotCrafting {
    private final MinecraftClient client;
    private final GuiHands hands;
    private Screen owned;
    private int inventoryUntil;
    private int tableUntil;
    private int retryAt;
    private boolean tableNearby;

    CoPilotCrafting(MinecraftClient client) {
        this.client = client;
        this.hands = new GuiHands(client);
    }

    boolean askForInventory(int tick, boolean tableNearby) {
        this.tableNearby = tableNearby;
        if (tick <= inventoryUntil || tick < retryAt) return false;
        inventoryUntil = tick + 300;
        retryAt = tick + 600;
        return true;
    }

    void expectTable(int tick) {
        tableUntil = tick + 20;
    }

    void interrupt() {
        if (owned == null) return;
        hands.acknowledgeDone();
        owned = null;
        inventoryUntil = tableUntil = 0;
    }

    void screenClosed() {
        if (owned != null) {
            interrupt();
            retryAt = 0;
        }
    }

    void frame() {
        if (owned != null && owned == client.currentScreen && hands.isBusy()) hands.renderFrame();
    }

    void tick(int tick) {
        if (owned != null && owned != client.currentScreen) interrupt();
        if (owned == null) {
            boolean table = client.currentScreen instanceof CraftingScreen && tick <= tableUntil;
            boolean inventory = client.currentScreen instanceof InventoryScreen && tick <= inventoryUntil;
            inventoryUntil = tableUntil = 0;
            if (!table && !inventory) return;
            if (!(client.player.currentScreenHandler instanceof AbstractCraftingScreenHandler handler)
                    || !handler.getCursorStack().isEmpty() || handler.getInputSlots().stream().anyMatch(slot -> slot.hasStack())) return;
            owned = client.currentScreen;
        }
        if (hands.isBusy()) {
            hands.tick();
            return;
        }
        if (hands.state() == GuiHands.State.FAILED) {
            finish(tick, "Крафт прервался. Проверь инвентарь.");
            return;
        }
        hands.acknowledgeDone();
        if (GuiHands.countItem(client.player, Items.WOODEN_PICKAXE) != 0) {
            finish(tick, "Готово!");
            return;
        }
        var step = CraftCapacity.plan(client.player.getInventory(), client.player.currentScreenHandler,
            RecipeId.WOODEN_PICKAXE, 1, tableNearby || owned instanceof CraftingScreen);
        if (step.blocker() != null || step.recipe() == null) {
            finish(tick, "Пока не хватает материалов или места.");
        } else if (step.recipe().needsTable && owned instanceof InventoryScreen) {
            finish(tick, "Заготовки готовы.");
        } else if (!hands.startCraft(step.recipe(), step.executions(), true)) {
            finish(tick, "Проверь инвентарь.");
        }
    }

    private void finish(int tick, String text) {
        interrupt();
        retryAt = tick + 60;
        say(client, text + " Закрой окно (" + keyName(client.options.inventoryKey) + ").");
    }
}
