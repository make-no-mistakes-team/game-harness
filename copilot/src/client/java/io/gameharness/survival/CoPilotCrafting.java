package io.gameharness.survival;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.FurnaceScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.screen.AbstractCraftingScreenHandler;

import static io.gameharness.survival.CoPilotClient.keyName;
import static io.gameharness.survival.CoPilotClient.say;
import static io.gameharness.survival.CoPilotPlan.Work;

/** One request owns exactly one matching, clean screen. The captain opens and closes inventory. */
final class CoPilotCrafting {
    private final MinecraftClient client;
    private final GuiHands hands;
    private Screen owned;
    private Work job;
    private Item swap;
    private boolean inventory;
    private boolean hasTable;
    private int deadline;
    private int retryAt;
    private int opened;
    private boolean cooking;
    private String banner;

    CoPilotCrafting(MinecraftClient client) {
        this.client = client;
        hands = new GuiHands(client);
    }

    boolean cooking() { return cooking; }
    void forgetFurnace() { cooking = false; }
    String banner() { return banner; }
    boolean ready(int tick) { return tick >= retryAt; }

    void reconsider(Work work) {
        if (owned == null && inventory && job != work) job = null;
    }

    void ask(int tick, Work work, boolean nearbyTable, Item moveToHotbar, String purpose) {
        if (job == work && swap == moveToHotbar && inventory && tick <= deadline) return;
        if (tick < retryAt) return;
        job = work;
        swap = moveToHotbar;
        inventory = true;
        hasTable = nearbyTable;
        deadline = tick + 400;
        say(client, "Открой инвентарь (" + keyName(client.options.inventoryKey) + "). " + purpose);
    }

    void expectStation(int tick, Work work) {
        inventory = false;
        job = work;
        swap = null;
        hasTable = true;
        deadline = tick + 40;
    }

    void interrupt() {
        if (owned != null) {
            hands.acknowledgeDone();
            owned = null;
            job = null;
        }
        banner = null;
    }

    void screenClosed(int tick) {
        if (owned != null) {
            interrupt();
            retryAt = tick + 50;
        }
        banner = null;
    }

    void frame() {
        if (owned != null && owned == client.currentScreen && hands.isBusy()) hands.renderFrame();
    }

    void tick(int tick) {
        if (owned != null && owned != client.currentScreen) interrupt();
        if (owned == null) {
            if (job == null) return;
            boolean expected = inventory ? client.currentScreen instanceof InventoryScreen
                : job == Work.SMELT ? client.currentScreen instanceof FurnaceScreen
                : client.currentScreen instanceof CraftingScreen;
            if (!expected || tick > deadline || !client.player.currentScreenHandler.getCursorStack().isEmpty()
                    || client.player.currentScreenHandler instanceof AbstractCraftingScreenHandler grid
                    && grid.getInputSlots().stream().anyMatch(slot -> slot.hasStack())) {
                job = null;
                return;
            }
            owned = client.currentScreen;
            opened = tick;
            banner = "Работаю…";
        }
        if (hands.isBusy()) {
            hands.tick();
            return;
        }
        if (hands.state() == GuiHands.State.FAILED || tick - opened > 1600) {
            finish(tick, "Проверь предметы и свободные места.");
            return;
        }
        boolean transferred = hands.state() == GuiHands.State.DONE;
        hands.acknowledgeDone();
        if (swap != null) {
            if (transferred) finish(tick, "Предмет на панели.");
            else if (!hands.startHotbarSwap(stack -> stack.isOf(swap))) finish(tick, "Нужно место на панели.");
        } else if (owned instanceof FurnaceScreen furnace) {
            smelt(furnace, tick);
        } else {
            craft(tick, transferred);
        }
    }

    private void craft(int tick, boolean transferred) {
        var recipe = job.recipe();
        if (recipe.output == null ? transferred : GuiHands.countItem(client.player, recipe.output) > 0) {
            finish(tick, "Готово!");
            return;
        }
        var step = CraftCapacity.plan(client.player.getInventory(), client.player.currentScreenHandler,
            recipe, 1, hasTable);
        if (step.blocker() != null || step.recipe() == null) {
            finish(tick, "Пока не хватает материалов или места.");
        } else if (step.recipe().needsTable && inventory) {
            finish(tick, "Заготовки готовы.");
        } else if (!hands.startCraft(step.recipe(), step.executions(), true)) {
            finish(tick, "Проверь инвентарь.");
        }
    }

    private void smelt(FurnaceScreen screen, int tick) {
        var handler = screen.getScreenHandler();
        var batch = hands.readFurnace(handler);
        if (batch == null) {
            if (tick - opened > 60) finish(tick, "Печь не ответила.");
            return;
        }
        if (batch.raw() > 0 && !handler.getSlot(0).getStack().isOf(Items.RAW_IRON)
                || batch.cooked() > 0 && !handler.getSlot(2).getStack().isOf(Items.IRON_INGOT)) {
            cooking = false;
            finish(tick, "Эта печь занята.");
            return;
        }
        int need = Math.max(0, TaskPolicy.ingredientCount(Work.IRON_PICKAXE.recipe().rows, 'i')
            - GuiHands.countItem(client.player, Items.IRON_INGOT));
        cooking = batch.raw() > 0 || batch.cooked() > 0;
        if (batch.cooked() > 0 && (batch.raw() == 0 || batch.cooked() >= need)) {
            hands.startFurnaceCollect();
        } else if (batch.raw() > 0 && (batch.burnTicks() > 0 || batch.storedFuelTicks() > 0)) {
            banner = "Плавлю железо: " + batch.cooked() + " / " + need;
        } else if (need == 0 || batch.raw() == 0 && GuiHands.countItem(client.player, Items.RAW_IRON) == 0) {
            finish(tick, need == 0 ? "Слитки у нас!" : "Нужно ещё железо.");
        } else if (batch.burnTicks() + batch.storedFuelTicks() < batch.recipeTicks() && GuiHands.countFuelUnits(client.player) == 0) {
            finish(tick, "Нужно топливо.");
        } else {
            cooking = true;
            banner = "Загружаю печь…";
            hands.startFurnaceLoad(Items.RAW_IRON, need, true);
        }
    }

    private void finish(int tick, String text) {
        interrupt();
        retryAt = tick + 50;
        banner = text + " Закрой окно (" + keyName(client.options.inventoryKey) + ").";
        say(client, banner);
    }
}
