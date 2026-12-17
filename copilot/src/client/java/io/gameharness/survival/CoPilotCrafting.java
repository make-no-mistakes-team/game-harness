package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.Objects;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.FurnaceScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.screen.AbstractCraftingScreenHandler;
import net.minecraft.screen.CraftingScreenHandler;
import net.minecraft.screen.FurnaceScreenHandler;
import net.minecraft.screen.PlayerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.util.Identifier;

/** A checked mouse operation on the human's current screen. All coordination is returned as state. */
final class CoPilotCrafting implements AutoCloseable {
    private final MinecraftClient client;
    private final GuiHands hands;
    private final CoPilotGui mouse;
    private Screen owned;
    private Screen interruptedScreen;
    private String action = "", target = "", status = "idle", detail = "";
    private int count, opened, stepStarted;
    private boolean tableNearby, completed, terminal;
    private Item smeltInput, smeltOutput;

    CoPilotCrafting(MinecraftClient client) {
        this.client = client;
        hands = new GuiHands(client);
        mouse = new CoPilotGui(client, hands);
    }

    String status() { return status; }
    boolean busy() { return hands.isBusy() || mouse.pending(); }

    /** Counts are desired totals in the backpack. Identical repeated requests are idempotent. */
    String plan(String nextAction, String nextTarget, int desired, boolean table, int tick) {
        if (client.player == null) return status = "blocked_no_player";
        String id = nextTarget == null ? "" : nextTarget.replace("minecraft:", "");
        if (!id.matches("[a-z0-9_]{1,80}") || desired < 1 || desired > 64
                || !(nextAction.equals("craft") || nextAction.equals("smelt") || nextAction.equals("equip")))
            return status = "blocked_request";
        if (!Objects.equals(action, nextAction) || !target.equals(id) || count != desired) {
            // A new plan may arrive between picking up a stack and putting it down.
            if (busy()) return status = "busy";
            interrupt();
            action = nextAction; target = id; count = desired;
            completed = terminal = false;
            smeltInput = smeltOutput = null;
            detail = "";
            status = "ready";
        }
        tableNearby = table;
        if (terminal && status.equals("blocked_screen_changed") && client.currentScreen instanceof HandledScreen<?> screen
                && screen.getScreenHandler() == client.player.currentScreenHandler
                && canRetry(action, interruptedScreen, screen, screen.getScreenHandler())) {
            // A new, clean screen starts a fresh plan from current slots. No queued gesture survives.
            hands.acknowledgeDone(); mouse.clear();
            owned = interruptedScreen = null;
            smeltInput = smeltOutput = null;
            completed = terminal = false;
            opened = stepStarted = tick;
            detail = "";
            status = "ready";
        }
        if (terminal) return status;
        if (busy()) return status = "busy";
        if (completed) return status = client.currentScreen == null ? "done" : "need_close";
        if (action.equals("equip") && hotbarCount() > 0
                && client.player.currentScreenHandler.getCursorStack().isEmpty()) return finish();
        if (action.equals("craft") && carried() >= count) return finish();
        if (action.equals("smelt") && resolveSmelt() && GuiHands.countItem(client.player, smeltOutput) >= count) return finish();
        if (client.currentScreen != null) return status; // tick validates and owns the exact screen
        owned = null;
        if (action.equals("equip")) return status = "need_inventory";
        if (action.equals("smelt")) return status = resolveSmelt() ? "need_furnace" : "blocked_materials";
        return prepareCraft(false);
    }

    void expectStation(int tick) { opened = tick; }

    void interrupt() {
        hands.acknowledgeDone();
        mouse.clear();
        owned = interruptedScreen = null;
        action = target = "";
        completed = terminal = false;
        status = "idle";
        detail = "";
    }

    @Override public void close() { interrupt(); mouse.close(hands); }

    void screenClosed(int tick) {
        if (owned == null) return;
        boolean unfinished = busy();
        if (unfinished) interruptedScreen = owned;
        hands.acknowledgeDone(); mouse.clear(); owned = null;
        if (unfinished) {
            terminal = true;
            status = "blocked_screen_changed";
        } else status = completed ? "done" : "ready";
    }

    static boolean canRetry(String action, Object interrupted, Object candidate, ScreenHandler handler) {
        if (interrupted == null || candidate == null || interrupted == candidate || handler == null
                || !handler.getCursorStack().isEmpty()) return false;
        boolean compatible = switch (action) {
            case "craft" -> handler instanceof PlayerScreenHandler || handler instanceof CraftingScreenHandler;
            case "equip" -> handler instanceof PlayerScreenHandler;
            case "smelt" -> handler instanceof FurnaceScreenHandler;
            default -> false;
        };
        return compatible && (!(handler instanceof AbstractCraftingScreenHandler grid)
            || grid.getInputSlots().stream().noneMatch(slot -> slot.hasStack()));
    }

    void frame() {
        if (owned == null || owned != client.currentScreen || terminal) return;
        if (mouse.pending()) mouse.frame();
        else if (hands.isBusy()) hands.renderFrame();
    }

    void tick(int tick) {
        if (client.player == null || action.isEmpty() || terminal || completed) return;
        if (owned != null && owned != client.currentScreen) {
            screenClosed(tick);
            return;
        }
        boolean inventory = client.currentScreen instanceof InventoryScreen;
        boolean table = client.currentScreen instanceof CraftingScreen;
        boolean furnace = client.currentScreen instanceof FurnaceScreen;
        if (owned == null) {
            if (!(action.equals("smelt") ? furnace : action.equals("equip") ? inventory : inventory || table)) {
                status = action.equals("smelt") ? "need_furnace" : "need_inventory";
                return;
            }
            var handler = client.player.currentScreenHandler;
            if (!handler.getCursorStack().isEmpty()) { status = "blocked_cursor"; return; }
            if (handler instanceof AbstractCraftingScreenHandler grid && grid.getInputSlots().stream().anyMatch(slot -> slot.hasStack())) {
                status = "blocked_grid"; return;
            }
            owned = client.currentScreen;
            opened = stepStarted = tick;
        }
        if (mouse.failure() != null) { block(mouse.failure()); return; }
        if (mouse.pending()) { status = "busy"; return; }
        if (hands.isBusy()) { hands.tick(); status = "busy"; return; }
        if (hands.state() == GuiHands.State.FAILED) { detail = hands.failReason(); block("blocked_gesture"); return; }
        if (tick - stepStarted > 1600 && !status.equals("cooking")) { block("blocked_timeout"); return; }
        hands.acknowledgeDone();
        if (action.equals("equip")) {
            if (!client.player.currentScreenHandler.getCursorStack().isEmpty()) { block("blocked_cursor"); return; }
            if (hotbarCount() > 0) { finish(); return; }
            if (!mouse.equip((InventoryScreen) owned, target)) { block("blocked_inventory"); return; }
            status = "busy";
        } else if (furnace) smelt((FurnaceScreen) owned, tick);
        else {
            if (carried() >= count) { finish(); return; }
            prepareCraft(true);
            if (hands.isBusy()) stepStarted = tick;
        }
    }

    private String prepareCraft(boolean execute) {
        var player = client.player;
        boolean table = client.currentScreen instanceof CraftingScreen;
        GuiHands.RecipeId recipe = TaskRunner.parseRecipe(target);
        if (recipe != null) {
            var step = CraftCapacity.plan(player.getInventory(), player.currentScreenHandler, recipe, 1, table || tableNearby);
            if (step.blocker() != null) {
                detail = step.blocker();
                return status = CraftCapacity.FULL.equals(step.blocker()) ? "blocked_inventory" : "blocked_materials";
            }
            if (step.recipe() == null) return finish();
            if (step.recipe().needsTable && !table) return status = "need_table";
            if (!execute) return status = "need_inventory";
            return status = hands.startCraft(step.recipe(), 1, true) ? "busy" : "blocked_gesture";
        }
        var catalog = VanillaRecipeCatalog.get();
        var step = catalog.findNextCraftStep(target, GuiHands.inventoryCounts(player));
        if (step == null) return status = "blocked_materials";
        if (step.recipe().needsTable() && !table) return status = "need_table";
        String blocker = CraftCapacity.dynamicBlocker(player.getInventory(), player.currentScreenHandler,
            target, step, 1, table || tableNearby, false);
        if (blocker != null) {
            detail = blocker;
            return status = CraftCapacity.FULL.equals(blocker) ? "blocked_inventory" : "blocked_materials";
        }
        if (!execute) return status = "need_inventory";
        return status = hands.startDynamicCraft(step.recipe(), 1, true) ? "busy" : "blocked_gesture";
    }

    private boolean resolveSmelt() {
        if (smeltOutput != null) return true;
        var catalog = VanillaRecipeCatalog.get();
        var stock = new java.util.HashMap<>(GuiHands.inventoryCounts(client.player));
        if (client.currentScreen instanceof FurnaceScreen furnace) {
            var input = furnace.getScreenHandler().getSlot(0).getStack();
            if (!input.isEmpty()) stock.merge(Registries.ITEM.getId(input.getItem()).getPath(), input.getCount(), Integer::sum);
        }
        var recipe = catalog.findSmeltingRecipe(target, stock);
        String output = recipe == null ? catalog.smeltOutputFor(target) : recipe.outputId();
        if (output == null && GuiHands.countItem(client.player, Registries.ITEM.get(Identifier.ofVanilla(target))) >= count)
            output = target;
        if (output != null && GuiHands.countItem(client.player, Registries.ITEM.get(Identifier.ofVanilla(output))) >= count) {
            smeltOutput = Registries.ITEM.get(Identifier.ofVanilla(output));
            return true;
        }
        if (recipe == null) return false;
        smeltOutput = Registries.ITEM.get(Identifier.ofVanilla(recipe.outputId()));
        String input = recipe.pickInputFrom(stock);
        if (input == null && client.currentScreen instanceof FurnaceScreen furnace) {
            Item item = furnace.getScreenHandler().getSlot(0).getStack().getItem();
            String key = Registries.ITEM.getId(item).getPath();
            if (recipe.acceptedInputs().contains(key)) input = key;
        }
        if (input == null) { smeltOutput = null; return false; }
        smeltInput = Registries.ITEM.get(Identifier.ofVanilla(input));
        return smeltInput != Items.AIR && smeltOutput != Items.AIR;
    }

    private void smelt(FurnaceScreen screen, int tick) {
        if (!resolveSmelt()) { status = "blocked_materials"; return; }
        var handler = screen.getScreenHandler();
        var batch = hands.readFurnace(handler);
        if (batch == null) { status = tick - opened < 60 ? "busy" : "blocked_furnace_sync"; return; }
        if (batch.raw() > 0 && !handler.getSlot(0).getStack().isOf(smeltInput)
                || batch.cooked() > 0 && !handler.getSlot(2).getStack().isOf(smeltOutput)) { status = "blocked_furnace_occupied"; return; }
        int need = count - GuiHands.countItem(client.player, smeltOutput);
        if (need <= 0) { finish(); return; }
        if (batch.cooked() > 0) {
            status = hands.startFurnaceCollect() ? "busy" : "blocked_gesture";
            stepStarted = tick;
        } else if (batch.raw() > 0 && batch.burnTicks() + batch.storedFuelTicks() > 0) status = "cooking";
        else if (batch.raw() == 0 && GuiHands.countItem(client.player, smeltInput) == 0) status = "blocked_materials";
        else if (batch.burnTicks() + batch.storedFuelTicks() < batch.recipeTicks() && GuiHands.countFuelUnits(client.player) == 0)
            status = "blocked_fuel";
        else {
            status = hands.startFurnaceLoad(smeltInput, need, true) ? "busy" : "blocked_gesture";
            stepStarted = tick;
        }
    }

    private int hotbarCount() {
        int total = 0;
        for (int i = 0; i < 9; i++) {
            var stack = client.player.getInventory().getStack(i);
            if (Registries.ITEM.getId(stack.getItem()).getPath().equals(target)) total += stack.getCount();
        }
        return total;
    }

    private int carried() {
        if (client.player == null) return 0;
        if (action.equals("smelt") && smeltOutput != null) return GuiHands.countItem(client.player, smeltOutput);
        var ids = VanillaRecipeCatalog.get().resolveTargetIds(target);
        var inv = GuiHands.inventoryCounts(client.player);
        return ids.isEmpty() ? inv.getOrDefault(target, 0) : ids.stream().mapToInt(id -> inv.getOrDefault(id, 0)).sum();
    }

    private String finish() { completed = true; return status = client.currentScreen == null ? "done" : "need_close"; }
    private void block(String reason) { hands.acknowledgeDone(); mouse.clear(); terminal = true; status = reason; }

    JsonObject snapshot() {
        var out = new JsonObject();
        out.addProperty("status", status);
        out.addProperty("action", action);
        out.addProperty("target", target);
        out.addProperty("total", count);
        out.addProperty("carried", carried());
        out.addProperty("completed", completed);
        out.addProperty("busy", busy());
        out.addProperty("detail", detail);
        out.addProperty("neededScreen", status.equals("need_table") ? "CraftingScreen" : status.equals("need_furnace")
            ? "FurnaceScreen" : status.equals("need_inventory") ? "InventoryScreen" : "none");
        out.addProperty("screen", client.currentScreen == null ? "none" : client.currentScreen.getClass().getSimpleName());
        out.addProperty("cursorEmpty", client.player == null || client.player.currentScreenHandler.getCursorStack().isEmpty());
        return out;
    }
}
