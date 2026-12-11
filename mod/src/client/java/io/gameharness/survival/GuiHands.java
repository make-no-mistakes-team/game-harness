package io.gameharness.survival;

import io.gameharness.survival.mixin.AgentHandledScreenAccess;
import io.gameharness.survival.mixin.AgentKeyboardAccess;
import io.gameharness.survival.mixin.AgentMouseAccess;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.DeathScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.FurnaceScreen;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.util.Window;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.AbstractCraftingScreenHandler;
import net.minecraft.screen.FurnaceScreenHandler;
import net.minecraft.screen.GenericContainerScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.text.TranslatableTextContent;

import static org.lwjgl.glfw.GLFW.GLFW_KEY_E;
import static org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE;
import static org.lwjgl.glfw.GLFW.GLFW_MOUSE_BUTTON_LEFT;
import static org.lwjgl.glfw.GLFW.GLFW_MOUSE_BUTTON_RIGHT;
import static org.lwjgl.glfw.GLFW.GLFW_PRESS;
import static org.lwjgl.glfw.GLFW.GLFW_RELEASE;
import static org.lwjgl.glfw.GLFW.glfwGetKeyScancode;
import static org.lwjgl.glfw.GLFW.glfwSetCursorPos;

/**
 * Clean, brisk, human-paced vanilla GUI hand controller.
 * Executes real mouse movements and real slot clicks for 2x2/3x3 crafting,
 * furnace loading/collection, hotbar swaps, and DeathScreen respawn.
 */
final class GuiHands {
    enum State { IDLE, WORKING, DONE, FAILED }
    enum CacheMode { DEPOSIT, WITHDRAW, PACK_ALL }
    record CacheResult(int moved, boolean empty, boolean full, Map<String, Integer> contents) {}

    enum RecipeId {
        PLANKS(null, 4, false, "l"),
        CRAFTING_TABLE(Items.CRAFTING_TABLE, 1, false, "pp", "pp"),
        STICK(Items.STICK, 4, false, "p", "p"),
        TORCH(Items.TORCH, 4, false, "c", "s"),
        WOODEN_PICKAXE(Items.WOODEN_PICKAXE, 1, true, "ppp", " s ", " s "),
        WOODEN_AXE(Items.WOODEN_AXE, 1, true, "pp", "ps", " s"),
        WOODEN_SWORD(Items.WOODEN_SWORD, 1, true, "p", "p", "s"),
        WOODEN_SHOVEL(Items.WOODEN_SHOVEL, 1, true, "p", "s", "s"),
        STONE_PICKAXE(Items.STONE_PICKAXE, 1, true, "rrr", " s ", " s "),
        STONE_AXE(Items.STONE_AXE, 1, true, "rr", "rs", " s"),
        STONE_SWORD(Items.STONE_SWORD, 1, true, "r", "r", "s"),
        STONE_SHOVEL(Items.STONE_SHOVEL, 1, true, "r", "s", "s"),
        FURNACE(Items.FURNACE, 1, true, "rrr", "r r", "rrr"),
        IRON_PICKAXE(Items.IRON_PICKAXE, 1, true, "iii", " s ", " s "),
        IRON_AXE(Items.IRON_AXE, 1, true, "ii", "is", " s"),
        IRON_SWORD(Items.IRON_SWORD, 1, true, "i", "i", "s"),
        IRON_SHOVEL(Items.IRON_SHOVEL, 1, true, "i", "s", "s"),
        BUCKET(Items.BUCKET, 1, true, "i i", " i "),
        SHIELD(Items.SHIELD, 1, true, "pip", "ppp", " p "),
        IRON_HELMET(Items.IRON_HELMET, 1, true, "iii", "i i"),
        IRON_CHESTPLATE(Items.IRON_CHESTPLATE, 1, true, "i i", "iii", "iii"),
        IRON_LEGGINGS(Items.IRON_LEGGINGS, 1, true, "iii", "i i", "i i"),
        IRON_BOOTS(Items.IRON_BOOTS, 1, true, "i i", "i i"),
        DIAMOND_PICKAXE(Items.DIAMOND_PICKAXE, 1, true, "ddd", " s ", " s "),
        DIAMOND_AXE(Items.DIAMOND_AXE, 1, true, "dd", "ds", " s"),
        DIAMOND_SWORD(Items.DIAMOND_SWORD, 1, true, "d", "d", "s"),
        FLINT_AND_STEEL(Items.FLINT_AND_STEEL, 1, false, "if"),
        BOAT(null, 1, true, "p p", "ppp");

        final Item output;
        final int batch;
        final boolean needsTable;
        final String[] rows;

        RecipeId(Item output, int batch, boolean needsTable, String... rows) {
            this.output = output;
            this.batch = batch;
            this.needsTable = needsTable;
            this.rows = rows;
        }
    }

    private enum ClickKind { LEFT, RIGHT, SHIFT_RESULT, THROW_STACK }
    private record GuiAction(Slot slot, ClickKind kind, ItemStack expectedSlot, ItemStack expectedCursor,
                             int slotCount, int cursorCount) {
        GuiAction(Slot slot, ClickKind kind) { this(slot, kind, null, null, 0, 0); }

        GuiAction(Slot slot, ClickKind kind, ItemStack stack, ItemStack cursor) {
            this(slot, kind, stack, cursor, stack.getCount(), cursor.getCount());
        }

        // All clicks in a split share one snapshot; only the expected counts change.
        GuiAction(Slot slot, ClickKind kind, ItemStack stack, int slotCount, int cursorCount) {
            this(slot, kind, stack, stack, slotCount, cursorCount);
        }

        private static boolean matches(ItemStack actual, ItemStack type, int count) {
            return actual.getCount() == count && (count == 0 || ItemStack.areItemsAndComponentsEqual(actual, type));
        }

        boolean ready(ScreenHandler handler) {
            return expectedSlot == null || (slot.id < handler.slots.size() && handler.getSlot(slot.id) == slot
                && matches(slot.getStack(), expectedSlot, slotCount)
                && matches(handler.getCursorStack(), expectedCursor, cursorCount));
        }
    }

    private record ArmorSwap(Slot source, Slot armor, ItemStack upgrade, ItemStack displaced) {
        boolean confirmed(ScreenHandler handler) {
            return handler.getCursorStack().isEmpty() && ItemStack.areEqual(armor.getStack(), upgrade)
                && ItemStack.areEqual(source.getStack(), displaced);
        }
    }

    private final MinecraftClient client;
    private final AgentGuiPointer pointer = new AgentGuiPointer();
    private BehaviorTracer tracer;
    private final ArrayDeque<GuiAction> actions = new ArrayDeque<>();

    private State state = State.IDLE;
    private String failReason = "";
    private GuiAction activeAction;
    private boolean clickedActive;
    private long actionStartedNs;
    private long waitUntilNs;
    private long closeAfterNs;
    private boolean screenOpenedBeatPending;
    private double curGuiX, curGuiY;
    private boolean curPosInit;
    private boolean closeWhenDone;
    private boolean screenAlreadyOpen;
    private int jobTicks;
    private final java.util.Random pacingRng = new java.util.Random();

    // Pending job descriptors
    private RecipeId pendingRecipe;
    private VanillaRecipeCatalog.CraftingRecipe pendingDynamicRecipe;
    private int pendingRecipeExecs;
    private boolean needOpenInventory;
    private boolean pendingHotbarSwap;
    private Predicate<ItemStack> pendingHotbarPredicate;
    private boolean pendingEquipOffhand;
    private boolean activeEquipOffhandJob;
    private Predicate<ItemStack> pendingOffhandPredicate;
    private boolean pendingFurnaceLoad;
    private Item pendingSmeltInput;
    private int pendingSmeltCount;
    private boolean pendingFurnaceCollect;
    private boolean pendingLootContainer;
    private List<Integer> pendingDropSlots;
    private CampTransfer camp;
    private CacheResult cacheResult;
    private ArmorSwap armorSwap;
    private boolean pendingArmor;

    GuiHands(MinecraftClient client) {
        this.client = client;
    }

    void attachTracer(BehaviorTracer tracer) {
        this.tracer = tracer;
    }

    State state() { return state; }
    String failReason() { return failReason; }
    boolean isBusy() { return state == State.WORKING; }
    boolean isEquippingOffhand() { return state == State.WORKING && activeEquipOffhandJob; }
    CacheResult cacheResult() { return cacheResult; }

    int campItemsRemaining() {
        if (cacheResult == null) return -1;
        int remaining = 0;
        for (int count : cacheResult.contents().values()) remaining += count;
        return remaining;
    }

    private void clearState() {
        actions.clear();
        activeAction = null;
        clickedActive = false;
        pendingRecipe = null;
        pendingDynamicRecipe = null;
        pendingHotbarSwap = false;
        pendingEquipOffhand = false;
        activeEquipOffhandJob = false;
        pendingFurnaceLoad = false;
        pendingFurnaceCollect = false;
        pendingLootContainer = false;
        pendingDropSlots = null;
        camp = null;
        cacheResult = null;
        armorSwap = null;
        pendingArmor = false;
        needOpenInventory = false;
        closeWhenDone = false;
        screenAlreadyOpen = false;
        closeAfterNs = 0L;
        waitUntilNs = 0L;
        screenOpenedBeatPending = false;
        state = State.IDLE;
    }

    /** Reset finished GUI job state WITHOUT closing an intentionally open crafting screen. */
    void acknowledgeDone() {
        clearState();
    }

    /** Close any currently open HandledScreen cleanly via ESC without disturbing other state. */
    void closeOpenScreen() {
        if (client.currentScreen instanceof HandledScreen<?> hs) {
            if (tracer != null) {
                tracer.event("gui_screen_close", "screen", hs.getClass().getSimpleName());
            }
            sendKey(GLFW_KEY_ESCAPE);
        }
    }

    void abort() {
        clearState();
        if (client.currentScreen instanceof HandledScreen<?>) {
            sendKey(GLFW_KEY_ESCAPE);
        }
    }

    /** Start crafting `executions` batches of `recipe`. For 3x3 recipes, caller must open CraftingScreen first! */
    boolean startCraft(RecipeId recipe, int executions) {
        return startCraft(recipe, executions, false);
    }

    boolean startCraft(RecipeId recipe, int executions, boolean keepScreenOpen) {
        clearState();
        if (recipe == null || executions <= 0) return false;
        pendingRecipe = recipe;
        pendingRecipeExecs = executions;
        boolean hasCraftScreen = (client.currentScreen instanceof CraftingScreen)
            || (!recipe.needsTable && client.currentScreen instanceof InventoryScreen);
        screenAlreadyOpen = hasCraftScreen;
        needOpenInventory = !recipe.needsTable && !hasCraftScreen;
        closeWhenDone = !keepScreenOpen;
        state = State.WORKING;
        jobTicks = 0;
        if (tracer != null) {
            tracer.event("gui_craft_start", "recipe", recipe.name().toLowerCase(), "execs", executions,
                "keepOpen", keepScreenOpen, "alreadyOpen", screenAlreadyOpen);
        }
        return true;
    }

    /** Start crafting ANY vanilla recipe loaded from {@link VanillaRecipeCatalog} via genuine GUI clicks! */
    boolean startDynamicCraft(VanillaRecipeCatalog.CraftingRecipe recipe, int executions) {
        return startDynamicCraft(recipe, executions, false);
    }

    boolean startDynamicCraft(VanillaRecipeCatalog.CraftingRecipe recipe, int executions, boolean keepScreenOpen) {
        clearState();
        if (recipe == null || executions <= 0) return false;
        pendingDynamicRecipe = recipe;
        pendingRecipeExecs = executions;
        boolean hasCraftScreen = (client.currentScreen instanceof CraftingScreen)
            || (!recipe.needsTable() && client.currentScreen instanceof InventoryScreen);
        screenAlreadyOpen = hasCraftScreen;
        needOpenInventory = !recipe.needsTable() && !hasCraftScreen;
        closeWhenDone = !keepScreenOpen;
        state = State.WORKING;
        jobTicks = 0;
        if (tracer != null) {
            tracer.event("gui_craft_start", "recipe", recipe.outputId(), "execs", executions,
                "keepOpen", keepScreenOpen, "alreadyOpen", screenAlreadyOpen);
        }
        return true;
    }

    /** Loot items from an already-opened chest/barrel container screen via genuine shift-clicks. */
    boolean startLootOpenContainer() {
        clearState();
        pendingLootContainer = true;
        closeWhenDone = true;
        state = State.WORKING;
        jobTicks = 0;
        return true;
    }

    boolean startCacheTransfer(CacheMode mode) {
        if (isBusy() || mode == null || !(client.currentScreen instanceof GenericContainerScreen screen)) return false;
        return startCampJob(new CampTransfer(screen.getScreenHandler(), mode));
    }

    boolean startFurnaceUnload() {
        if (isBusy() || !(client.currentScreen instanceof FurnaceScreen screen)) return false;
        return startCampJob(new CampTransfer(screen.getScreenHandler()));
    }

    private boolean startCampJob(CampTransfer transfer) {
        clearState();
        camp = transfer;
        closeWhenDone = true;
        state = State.WORKING;
        jobTicks = 0;
        return true;
    }

    static Map<String, Integer> inventoryCounts(ClientPlayerEntity player) {
        Map<String, Integer> map = new LinkedHashMap<>();
        if (player == null) return map;
        var inv = player.getInventory();
        for (int i = 0; i < 36; i++) {
            ItemStack st = inv.getStack(i);
            if (st.isEmpty()) continue;
            String id = Registries.ITEM.getId(st.getItem()).getPath();
            map.merge(id, st.getCount(), Integer::sum);
        }
        return map;
    }

    /** Start moving an item matching `pred` from backpack into a hotbar slot. */
    boolean startHotbarSwap(Predicate<ItemStack> pred) {
        clearState();
        pendingHotbarSwap = true;
        pendingHotbarPredicate = pred;
        needOpenInventory = !(client.currentScreen instanceof InventoryScreen);
        closeWhenDone = true;
        state = State.WORKING;
        jobTicks = 0;
        return true;
    }

    /** Start equipping an item matching `pred` into the vanilla offhand slot (PlayerInventory.OFF_HAND_SLOT / slot 45). */
    boolean startEquipOffhand(Predicate<ItemStack> pred) {
        clearState();
        pendingEquipOffhand = true;
        activeEquipOffhandJob = true;
        pendingOffhandPredicate = pred;
        needOpenInventory = !(client.currentScreen instanceof InventoryScreen);
        closeWhenDone = true;
        state = State.WORKING;
        jobTicks = 0;
        return true;
    }

    /** PlayerInventory indices, not screen slot ids. Return replaced gear to the vacated slot. */
    boolean startEquipArmor(int sourceIndex, int armorIndex) {
        if (isBusy() || client.player == null || sourceIndex < 0 || sourceIndex >= 36
                || armorIndex < 36 || armorIndex >= 40
                || (client.currentScreen != null && !(client.currentScreen instanceof InventoryScreen))) return false;
        var handler = client.player.playerScreenHandler;
        if (client.player.currentScreenHandler != handler || !handler.getCursorStack().isEmpty()) return false;
        Slot source = null, armor = null;
        for (Slot slot : handler.slots) {
            if (slot.inventory != client.player.getInventory()) continue;
            if (slot.getIndex() == sourceIndex) source = slot;
            if (slot.getIndex() == armorIndex) armor = slot;
        }
        if (source == null || armor == null || source.getStack().getCount() != 1
                || !armor.canInsert(source.getStack()) || !armor.canTakeItems(client.player)) return false;
        clearState();
        armorSwap = new ArmorSwap(source, armor, source.getStack().copy(), armor.getStack().copy());
        pendingArmor = true;
        needOpenInventory = client.currentScreen == null;
        closeWhenDone = true;
        state = State.WORKING;
        jobTicks = 0;
        return true;
    }

    /** Start loading input + best fuel into an already-open FurnaceScreen. */
    boolean startFurnaceLoad(Item input, int count) {
        clearState();
        pendingFurnaceLoad = true;
        pendingSmeltInput = input;
        pendingSmeltCount = count;
        closeWhenDone = true;
        state = State.WORKING;
        jobTicks = 0;
        return true;
    }

    /** Start discarding cluttered inventory stacks by hovering each slot and sending vanilla Ctrl+Q (THROW full stack). */
    boolean startDropSlots(List<Integer> inventoryIndices) {
        clearState();
        if (inventoryIndices == null || inventoryIndices.isEmpty()) return false;
        pendingDropSlots = new ArrayList<>(inventoryIndices);
        needOpenInventory = !(client.currentScreen instanceof InventoryScreen);
        closeWhenDone = true;
        state = State.WORKING;
        jobTicks = 0;
        return true;
    }

    /** Start collecting output from an already-open FurnaceScreen. */
    boolean startFurnaceCollect() {
        clearState();
        pendingFurnaceCollect = true;
        closeWhenDone = true;
        state = State.WORKING;
        jobTicks = 0;
        return true;
    }

    /** Handle vanilla DeathScreen respawn with smooth pointer motion. */
    void tickDeathScreen(DeathScreen screen) {
        ButtonWidget btn = findRespawnButton(screen);
        if (btn == null) return;
        Window win = client.getWindow();
        double scaleX = (double) win.getFramebufferWidth() / Math.max(1, win.getScaledWidth());
        double scaleY = (double) win.getFramebufferHeight() / Math.max(1, win.getScaledHeight());
        long now = System.nanoTime();
        if (!curPosInit) {
            curGuiX = screen.width * 0.5;
            curGuiY = screen.height * 0.5;
            curPosInit = true;
        }
        if (!pointer.matches(btn.getX(), btn.getY(), btn.getWidth(), btn.getHeight(), scaleX, scaleY)) {
            pointer.plan(now, curGuiX, curGuiY, btn.getX(), btn.getY(), btn.getWidth(), btn.getHeight(),
                scaleX, scaleY, false, 0, 0, btn.getX() + btn.getWidth() * 0.5, btn.getY() + btn.getHeight() * 0.5);
        }
        pointer.advance(now);
        movePointerTo(pointer.x, pointer.y);
        if (pointer.settled) {
            screen.mouseClicked(pointer.x, pointer.y, GLFW_MOUSE_BUTTON_LEFT);
            screen.mouseReleased(pointer.x, pointer.y, GLFW_MOUSE_BUTTON_LEFT);
            pointer.reset();
        }
    }

    private static ButtonWidget findRespawnButton(DeathScreen screen) {
        for (var child : Screens.getButtons(screen)) {
            if (child instanceof ButtonWidget btn && btn.visible && btn.active
                    && btn.getMessage().getContent() instanceof TranslatableTextContent t
                    && t.getKey().equals("deathScreen.respawn")) {
                return btn;
            }
        }
        return null;
    }

    /** Called every tick while working on a GUI job. */
    void tick() {
        if (state != State.WORKING) return;
        var player = client.player;
        if (player == null) { fail("no_player"); return; }

        jobTicks++;
        if (jobTicks > 480) { fail("gui_timeout"); return; }

        // Step 1: Open inventory if needed
        if (needOpenInventory) {
            if (client.currentScreen == null) {
                sendKey(GLFW_KEY_E);
                return;
            }
            if (client.currentScreen instanceof InventoryScreen) {
                needOpenInventory = false;
                screenOpenedBeatPending = true;
            } else {
                sendKey(GLFW_KEY_ESCAPE);
                return;
            }
        }

        // Step 2: Ensure expected HandledScreen is open
        if (!(client.currentScreen instanceof HandledScreen<?> screen)) {
            if (jobTicks > 15) fail("screen_not_open");
            return;
        }
        if ((camp != null && (screen.getScreenHandler() != camp.handler || player.currentScreenHandler != camp.handler))
                || (armorSwap != null && !(screen instanceof InventoryScreen))) {
            fail("inventory_screen_changed");
            return;
        }
        if (jobTicks == 1 && !screenAlreadyOpen) {
            screenOpenedBeatPending = true;
        }

        // Step 3: Build click queue once screen is open & synced
        if (actions.isEmpty() && activeAction == null) {
            if (pendingRecipe != null) {
                if (screen instanceof CraftingScreen && !screenAlreadyOpen && jobTicks < 4) {
                    return; // wait briefly for server inventory slot sync on newly opened crafting table
                }
                if (!planCraftActions(screen, pendingRecipe, pendingRecipeExecs)) {
                    fail("missing_ingredients_or_grid");
                    return;
                }
                pendingRecipe = null;
                if (screenOpenedBeatPending) {
                    waitUntilNs = System.nanoTime() + randMs(90, 140);
                    screenOpenedBeatPending = false;
                }
            } else if (pendingDynamicRecipe != null) {
                if (screen instanceof CraftingScreen && !screenAlreadyOpen && jobTicks < 4) {
                    return;
                }
                if (!planDynamicCraftActions(screen, pendingDynamicRecipe, pendingRecipeExecs)) {
                    fail("missing_dynamic_ingredients_or_grid");
                    return;
                }
                pendingDynamicRecipe = null;
                if (screenOpenedBeatPending) {
                    waitUntilNs = System.nanoTime() + randMs(90, 140);
                    screenOpenedBeatPending = false;
                }
            } else if (camp != null) {
                tickCampTransfer();
            } else if (pendingArmor) {
                ArmorSwap swap = armorSwap;
                actions.add(new GuiAction(swap.source(), ClickKind.LEFT, swap.upgrade(), ItemStack.EMPTY));
                actions.add(new GuiAction(swap.armor(), ClickKind.LEFT, swap.displaced(), swap.upgrade()));
                if (!swap.displaced().isEmpty()) {
                    actions.add(new GuiAction(swap.source(), ClickKind.LEFT, ItemStack.EMPTY, swap.displaced()));
                }
                pendingArmor = false;
                waitUntilNs = System.nanoTime() + randMs(85, 130);
            } else if (pendingLootContainer) {
                if (!(screen instanceof GenericContainerScreen)
                        || !(screen.getScreenHandler() instanceof GenericContainerScreenHandler csh)) {
                    fail("not_container_screen");
                    return;
                }
                if (jobTicks < 4) return;
                int containerSlots = csh.getRows() * 9;
                for (int i = 0; i < containerSlots && i < csh.slots.size(); i++) {
                    Slot s = csh.getSlot(i);
                    if (s.hasStack()) {
                        actions.add(new GuiAction(s, ClickKind.SHIFT_RESULT));
                    }
                }
                pendingLootContainer = false;
                if (actions.isEmpty()) {
                    finish();
                    return;
                }
                if (screenOpenedBeatPending) {
                    waitUntilNs = System.nanoTime() + randMs(90, 140);
                    screenOpenedBeatPending = false;
                }
            } else if (pendingHotbarSwap) {
                if (!planHotbarSwapActions(screen, pendingHotbarPredicate)) {
                    fail("item_not_in_backpack");
                    return;
                }
                pendingHotbarSwap = false;
                if (screenOpenedBeatPending) {
                    waitUntilNs = System.nanoTime() + randMs(85, 130);
                    screenOpenedBeatPending = false;
                }
            } else if (pendingEquipOffhand) {
                if (!planEquipOffhandActions(screen, pendingOffhandPredicate)) {
                    fail("offhand_item_missing");
                    return;
                }
                pendingEquipOffhand = false;
                if (screenOpenedBeatPending) {
                    waitUntilNs = System.nanoTime() + randMs(85, 130);
                    screenOpenedBeatPending = false;
                }
            } else if (pendingFurnaceLoad) {
                if (!(screen instanceof FurnaceScreen) || !(screen.getScreenHandler() instanceof FurnaceScreenHandler fsh)) {
                    fail("not_furnace_screen");
                    return;
                }
                if (!((AgentFurnaceSync) fsh).agent$furnaceContentsSynced()) {
                    return; // wait a couple ticks for server slot sync
                }
                if (!planFurnaceLoadActions(fsh, pendingSmeltInput, pendingSmeltCount)) {
                    fail("furnace_load_unavailable");
                    return;
                }
                pendingFurnaceLoad = false;
                if (screenOpenedBeatPending) {
                    waitUntilNs = System.nanoTime() + randMs(95, 145);
                    screenOpenedBeatPending = false;
                }
            } else if (pendingFurnaceCollect) {
                if (!(screen instanceof FurnaceScreen) || !(screen.getScreenHandler() instanceof FurnaceScreenHandler fsh)) {
                    fail("not_furnace_screen");
                    return;
                }
                if (!((AgentFurnaceSync) fsh).agent$furnaceContentsSynced()) {
                    return;
                }
                Slot outSlot = fsh.getSlot(2);
                if (outSlot.hasStack()) {
                    actions.add(new GuiAction(outSlot, ClickKind.SHIFT_RESULT));
                }
                pendingFurnaceCollect = false;
                if (actions.isEmpty()) {
                    finish();
                    return;
                }
                if (screenOpenedBeatPending) {
                    waitUntilNs = System.nanoTime() + randMs(95, 145);
                    screenOpenedBeatPending = false;
                }
            } else if (pendingDropSlots != null) {
                planDropSlotsActions(screen, pendingDropSlots);
                pendingDropSlots = null;
                if (actions.isEmpty()) {
                    finish();
                    return;
                }
                if (screenOpenedBeatPending) {
                    waitUntilNs = System.nanoTime() + randMs(90, 140);
                    screenOpenedBeatPending = false;
                }
            } else {
                // Queue drained — short natural beat before closing GUI so item transfers stay readable!
                long now = System.nanoTime();
                if (closeAfterNs == 0L) {
                    closeAfterNs = now + randMs(100, 150);
                    return;
                }
                if (now < closeAfterNs) return;
                if (armorSwap != null && !armorSwap.confirmed(screen.getScreenHandler())) {
                    fail("armor_swap_unconfirmed");
                    return;
                }
                finish();
                return;
            }
        }
    }

    private void tickCampTransfer() {
        long now = System.nanoTime();
        if (!camp.synced() || now < waitUntilNs || now < closeAfterNs) return;
        if (!camp.confirm()) {
            fail("camp_transfer_unconfirmed");
            return;
        }
        CampTransfer.Move move = camp.next();
        if (move != null) {
            closeAfterNs = 0;
            if (screenOpenedBeatPending) {
                waitUntilNs = now + randMs(90, 140);
                screenOpenedBeatPending = false;
            }
            if (move.quickMove()) {
                actions.add(new GuiAction(move.source(), ClickKind.SHIFT_RESULT, move.stack(), ItemStack.EMPTY));
            } else {
                planSplit(move);
            }
            return;
        }
        // Check the synchronized slots again after the last click before authorizing dismantling.
        if (closeAfterNs == 0) {
            closeAfterNs = now + randMs(160, 230);
            return;
        }
        cacheResult = camp.result();
        if (tracer != null) {
            tracer.event("gui_camp_transfer", "mode", camp.mode.name(), "moved", cacheResult.moved(),
                "remaining", campItemsRemaining(), "full", cacheResult.full());
        }
        finish();
    }

    private void planSplit(CampTransfer.Move move) {
        Slot source = move.source(), target = move.destination();
        ItemStack stack = move.stack();
        int count = stack.getCount(), amount = move.amount();
        int half = (count + 1) / 2;
        int held = amount <= half ? half : count;
        actions.add(new GuiAction(source, held == half ? ClickKind.RIGHT : ClickKind.LEFT, stack, ItemStack.EMPTY));
        int stored = target.getStack().getCount();
        // A common 64 -> 16 split takes six clicks instead of eighteen. Split on the
        // source side so an interruption can never leave excess supplies in the cache.
        if (amount > 4 && amount == (half + 1) / 2) {
            for (Slot staging : camp.handler.slots) {
                if (staging.inventory != source.inventory || staging.hasStack() || !staging.canInsert(stack)) continue;
                actions.add(new GuiAction(staging, ClickKind.LEFT, stack, 0, half));
                actions.add(new GuiAction(staging, ClickKind.RIGHT, stack, half, 0));
                actions.add(new GuiAction(target, ClickKind.LEFT, stack, stored, amount));
                actions.add(new GuiAction(staging, ClickKind.LEFT, stack, half - amount, 0));
                actions.add(new GuiAction(source, ClickKind.LEFT, stack, count - half, half - amount));
                return;
            }
        }
        // Choose the shorter gesture: put back excess singles, or place the requested singles.
        if (held - amount <= amount) {
            while (held > amount) {
                actions.add(new GuiAction(source, ClickKind.RIGHT, stack, count - held, held));
                held--;
            }
            actions.add(new GuiAction(target, ClickKind.LEFT, stack, stored, held));
        } else {
            for (int i = 0; i < amount; i++) {
                actions.add(new GuiAction(target, ClickKind.RIGHT, stack, stored + i, held - i));
            }
            actions.add(new GuiAction(source, ClickKind.LEFT, stack, count - held, held - amount));
        }
    }

    private long randMs(int minMs, int maxMs) {
        return (minMs + pacingRng.nextInt(Math.max(1, maxMs - minMs + 1))) * 1_000_000L;
    }

    /** Called every render frame (60fps) for smooth, skilled human-paced GUI cursor motion and clicks! */
    void renderFrame() {
        if (state != State.WORKING) return;
        if (!(client.currentScreen instanceof HandledScreen<?> screen)) return;
        long now = System.nanoTime();
        if (now < waitUntilNs) return;

        if (activeAction == null) {
            activeAction = actions.poll();
            if (activeAction == null) return;
            clickedActive = false;
            actionStartedNs = now;
            pointer.reset();
        }

        Window win = client.getWindow();
        double scaleX = (double) win.getFramebufferWidth() / Math.max(1, win.getScaledWidth());
        double scaleY = (double) win.getFramebufferHeight() / Math.max(1, win.getScaledHeight());
        AgentHandledScreenAccess acc = (AgentHandledScreenAccess) screen;
        double slotLeft = acc.agent$x() + activeAction.slot().x;
        double slotTop = acc.agent$y() + activeAction.slot().y;

        if (!curPosInit) {
            curGuiX = screen.width * 0.5;
            curGuiY = screen.height * 0.5;
            curPosInit = true;
        }

        GuiAction next = actions.peek();
        double nextX = next != null ? acc.agent$x() + next.slot().x + 8.0 : slotLeft + 8.0;
        double nextY = next != null ? acc.agent$y() + next.slot().y + 8.0 : slotTop + 8.0;

        if (!pointer.matches(slotLeft, slotTop, 16.0, 16.0, scaleX, scaleY)) {
            pointer.plan(now, curGuiX, curGuiY, slotLeft, slotTop, 16.0, 16.0, scaleX, scaleY,
                false, pointer.vx * 0.35, pointer.vy * 0.35, nextX, nextY);
        }
        // Per-stroke human speed, wrist-arc curvature, and landing variability are planned natively in AgentGuiPointer!
        pointer.advance(now);
        pointer.observe(now, pointer.x, pointer.y);
        movePointerTo(pointer.x, pointer.y);

        boolean readyToClick = pointer.settled
            || (pointer.braking && pointer.inside(pointer.x, pointer.y) && (now - actionStartedNs) >= 75_000_000L);
        if (!clickedActive && readyToClick) {
            if (!activeAction.ready(screen.getScreenHandler())) {
                fail("inventory_slot_changed");
                return;
            }
            executeClick(screen, activeAction, pointer.x, pointer.y);
            clickedActive = true;
            // Organic varied human inter-click rhythm (including occasional tiny visual-check micro-beats!)
            boolean rapidPlace = activeAction.kind() == ClickKind.RIGHT && next != null && next.kind() == ClickKind.RIGHT;
            boolean takingResult = activeAction.kind() == ClickKind.SHIFT_RESULT;
            long pauseNs;
            if (pacingRng.nextInt(100) < 12) {
                pauseNs = randMs(185, 265); // occasional natural glance/check pause
            } else if (rapidPlace) {
                pauseNs = randMs(48, 118);
            } else if (takingResult) {
                pauseNs = randMs(92, 185);
            } else {
                pauseNs = randMs(70, 168);
            }
            waitUntilNs = now + pauseNs;
            activeAction = null;
        }
    }

    private void executeClick(HandledScreen<?> screen, GuiAction action, double x, double y) {
        if (action.kind() == ClickKind.THROW_STACK) {
            if (client.interactionManager != null && client.player != null) {
                client.interactionManager.clickSlot(
                    screen.getScreenHandler().syncId,
                    action.slot().id,
                    1,
                    net.minecraft.screen.slot.SlotActionType.THROW,
                    client.player
                );
            }
            return;
        }
        if (action.kind() == ClickKind.SHIFT_RESULT) {
            if (screen instanceof AgentCraftClick craftClick && screen.getScreenHandler() instanceof AbstractCraftingScreenHandler) {
                if (craftClick.agent$shiftClickResult(action.slot(), x, y)) {
                    screen.mouseReleased(x, y, GLFW_MOUSE_BUTTON_LEFT);
                    return;
                }
            }
            // Fallback for FurnaceScreen / non-craft shift-click: quick-move via InteractionManager
            if (client.interactionManager != null && client.player != null) {
                client.interactionManager.clickSlot(
                    screen.getScreenHandler().syncId,
                    action.slot().id,
                    0,
                    net.minecraft.screen.slot.SlotActionType.QUICK_MOVE,
                    client.player
                );
            }
            return;
        }
        int button = action.kind() == ClickKind.RIGHT ? GLFW_MOUSE_BUTTON_RIGHT : GLFW_MOUSE_BUTTON_LEFT;
        screen.mouseClicked(x, y, button);
        screen.mouseReleased(x, y, button);
    }

    private void movePointerTo(double guiX, double guiY) {
        curGuiX = guiX;
        curGuiY = guiY;
        Window win = client.getWindow();
        double rawX = guiX * win.getFramebufferWidth() / Math.max(1.0, win.getScaledWidth());
        double rawY = guiY * win.getFramebufferHeight() / Math.max(1.0, win.getScaledHeight());
        glfwSetCursorPos(win.getHandle(), rawX, rawY);
        ((AgentMouseAccess) client.mouse).agent$onCursorPos(win.getHandle(), rawX, rawY);
    }

    private void sendKey(int key) {
        Window win = client.getWindow();
        int scan = glfwGetKeyScancode(key);
        ((AgentKeyboardAccess) client.keyboard).agent$onKey(win.getHandle(), key, scan, GLFW_PRESS, 0);
        ((AgentKeyboardAccess) client.keyboard).agent$onKey(win.getHandle(), key, scan, GLFW_RELEASE, 0);
    }

    private void finish() {
        boolean closed = false;
        String scr = client.currentScreen != null ? client.currentScreen.getClass().getSimpleName() : "none";
        if (closeWhenDone && client.currentScreen instanceof HandledScreen<?>) {
            sendKey(GLFW_KEY_ESCAPE);
            closed = true;
        }
        if (tracer != null) {
            tracer.event("gui_job_done", "closed", closed, "screen", scr);
        }
        state = State.DONE;
        closeWhenDone = false;
    }

    private void fail(String reason) {
        failReason = reason;
        if (tracer != null) {
            tracer.event("gui_job_fail", "reason", reason);
        }
        actions.clear();
        activeAction = null;
        if (client.currentScreen instanceof HandledScreen<?>) {
            sendKey(GLFW_KEY_ESCAPE);
        }
        state = State.FAILED;
    }

    /** Plan exact vanilla clicks to execute `recipe` `executions` times on the open crafting grid. */
    private boolean planCraftActions(HandledScreen<?> screen, RecipeId recipe, int executions) {
        if (!(screen.getScreenHandler() instanceof AbstractCraftingScreenHandler handler)) return false;
        int gridW = handler.getWidth();
        int gridH = handler.getHeight();
        if (recipe.rows.length > gridH) return false;
        for (String r : recipe.rows) if (r.length() > gridW) return false;

        // Clear cursor or leftover grid items first? If grid isn't empty, return them to inventory.
        List<Slot> inputSlots = handler.getInputSlots();
        for (Slot s : inputSlots) {
            if (s.hasStack()) {
                actions.add(new GuiAction(s, ClickKind.SHIFT_RESULT));
            }
        }

        // Gather main player inventory slots only (0..35): never pull ingredients from armor or offhand slots!
        List<Slot> invSlots = new ArrayList<>();
        for (Slot s : handler.slots) {
            if (s.inventory == client.player.getInventory() && s.getIndex() >= 0 && s.getIndex() < 36) {
                invSlots.add(s);
            }
        }

        // Track remaining counts per inventory slot as we plan
        int[] avail = new int[invSlots.size()];
        for (int i = 0; i < invSlots.size(); i++) avail[i] = invSlots.get(i).getStack().getCount();

        // Determine how many executions we can actually afford (cap at requested executions)
        // Map each recipe symbol to list of grid cells needing it
        List<Integer> cells = new ArrayList<>();
        List<Character> syms = new ArrayList<>();
        for (int r = 0; r < recipe.rows.length; r++) {
            String row = recipe.rows[r];
            for (int c = 0; c < row.length(); c++) {
                char ch = row.charAt(c);
                if (ch != ' ') {
                    cells.add(r * gridW + c);
                    syms.add(ch);
                }
            }
        }

        // For each distinct symbol, find matching inventory slot(s) and allocate `executions` items per cell
        // Special case for BOAT: all planks must be same wood species!
        Item lockedSpecies = null;
        if (recipe == RecipeId.BOAT) {
            for (int i = 0; i < invSlots.size(); i++) {
                ItemStack st = invSlots.get(i).getStack();
                if (st.isIn(ItemTags.PLANKS) && avail[i] >= 5) {
                    lockedSpecies = st.getItem();
                    break;
                }
            }
            if (lockedSpecies == null) return false;
        }

        // Only stack executions > 1 when all items for each cell come from a single stack (avoids mixed-species collision!)
        int effExecs = recipe == RecipeId.PLANKS ? executions : (recipe == RecipeId.TORCH ? Math.min(executions, 4) : 1);
        // Clamp multi-execution batch to what a single matching stack can supply per cell
        // (avoids mixed-species collision such as 3 birch_log + 3 oak_log when requesting 4 planks).
        if (effExecs > 1) {
            for (char sym : new char[]{'l', 'p', 's', 'r', 'c', 'i', 'd', 'f'}) {
                int perExec = 0;
                for (char s : syms) if (s == sym) perExec++;
                if (perExec == 0) continue;
                int totalHave = 0;
                int maxSlot = 0;
                for (int i = 0; i < invSlots.size(); i++) {
                    if (matchesSymbol(invSlots.get(i).getStack(), sym, lockedSpecies)) {
                        totalHave += avail[i];
                        if (avail[i] > maxSlot) maxSlot = avail[i];
                    }
                }
                effExecs = Math.min(effExecs, Math.min(totalHave / perExec, maxSlot));
            }
            if (effExecs <= 0) return false;
        }

        // Group cells by symbol so we pick up a stack once and right-click drop into each matching cell
        for (char sym : new char[]{'l', 'p', 's', 'r', 'c', 'i', 'd', 'f'}) {
            List<Integer> symCells = new ArrayList<>();
            for (int k = 0; k < syms.size(); k++) {
                if (syms.get(k) == sym) symCells.add(cells.get(k));
            }
            if (symCells.isEmpty()) continue;

            int neededTotal = symCells.size() * effExecs;
            // Find source slots matching symbol
            int cellIdx = 0;
            int placedInCurrentCell = 0;

            for (int i = 0; i < invSlots.size() && cellIdx < symCells.size(); i++) {
                ItemStack st = invSlots.get(i).getStack();
                if (avail[i] <= 0 || !matchesSymbol(st, sym, lockedSpecies)) continue;
                // For effExecs > 1, require a single stack large enough to fill the entire cell cleanly
                if (effExecs > 1 && (placedInCurrentCell > 0 || avail[i] < effExecs)) continue;

                Slot src = invSlots.get(i);
                actions.add(new GuiAction(src, ClickKind.LEFT)); // pick up stack

                int inHand = avail[i];
                avail[i] = 0;

                while (inHand > 0 && cellIdx < symCells.size()) {
                    Slot targetGridSlot = inputSlots.get(symCells.get(cellIdx));
                    actions.add(new GuiAction(targetGridSlot, ClickKind.RIGHT)); // place 1
                    inHand--;
                    neededTotal--;
                    placedInCurrentCell++;
                    if (placedInCurrentCell >= effExecs) {
                        cellIdx++;
                        placedInCurrentCell = 0;
                    }
                }
                if (inHand > 0) {
                    // Put remaining stack back into src slot!
                    actions.add(new GuiAction(src, ClickKind.LEFT));
                    avail[i] = inHand;
                }
            }
            if (cellIdx < symCells.size()) {
                actions.clear();
                return false;
            }
        }

        // Finally shift-click the output slot to collect all crafted items!
        actions.add(new GuiAction(handler.getOutputSlot(), ClickKind.SHIFT_RESULT));
        return true;
    }

    /** Plan genuine vanilla GUI clicks for any dynamic {@link VanillaRecipeCatalog.CraftingRecipe}. */
    private boolean planDynamicCraftActions(
        HandledScreen<?> screen,
        VanillaRecipeCatalog.CraftingRecipe recipe,
        int executions
    ) {
        if (!(screen.getScreenHandler() instanceof AbstractCraftingScreenHandler handler)) return false;
        int gridW = handler.getWidth();
        int gridH = handler.getHeight();
        if (recipe.width() > gridW || recipe.height() > gridH) return false;

        List<Slot> inputSlots = handler.getInputSlots();
        for (Slot s : inputSlots) {
            if (s.hasStack()) {
                actions.add(new GuiAction(s, ClickKind.SHIFT_RESULT));
            }
        }

        List<Slot> invSlots = new ArrayList<>();
        for (Slot s : handler.slots) {
            if (s.inventory == client.player.getInventory() && s.getIndex() >= 0 && s.getIndex() < 36) {
                invSlots.add(s);
            }
        }
        int[] avail = new int[invSlots.size()];
        for (int i = 0; i < invSlots.size(); i++) avail[i] = invSlots.get(i).getStack().getCount();

        // Execute 1 batch per GUI cycle (or up to 4 for planks/torches) to stay safe against mixed stacks
        int effExecs = Math.max(1, Math.min(executions, recipe.outputCount() >= 4 ? 4 : 1));
        int heldSource = -1;
        for (int r = 0; r < recipe.height(); r++) {
            for (int c = 0; c < recipe.width(); c++) {
                Set<String> allowed = recipe.cells().get(r * recipe.width() + c);
                if (allowed == null || allowed.isEmpty()) continue;
                int gridIndex = r * gridW + c;
                if (gridIndex >= inputSlots.size()) return false;
                Slot targetSlot = inputSlots.get(gridIndex);

                int chosenIdx = -1;
                for (int i = 0; i < invSlots.size(); i++) {
                    if (avail[i] < effExecs) continue;
                    String itemId = Registries.ITEM.getId(invSlots.get(i).getStack().getItem()).getPath();
                    if (allowed.contains(itemId)) {
                        chosenIdx = i;
                        break;
                    }
                }
                if (chosenIdx < 0 && effExecs > 1) {
                    // Retry cleanly with single batch
                    actions.clear();
                    return planDynamicCraftActions(screen, recipe, 1);
                }
                if (chosenIdx < 0) {
                    actions.clear();
                    return false;
                }

                // Fill consecutive cells from one pickup, including across empty cells in
                // the chest and armor patterns. Change stacks only when the recipe needs it.
                if (chosenIdx != heldSource) {
                    if (heldSource >= 0 && avail[heldSource] > 0) {
                        actions.add(new GuiAction(invSlots.get(heldSource), ClickKind.LEFT));
                    }
                    actions.add(new GuiAction(invSlots.get(chosenIdx), ClickKind.LEFT));
                    heldSource = chosenIdx;
                }
                for (int k = 0; k < effExecs; k++) actions.add(new GuiAction(targetSlot, ClickKind.RIGHT));
                avail[chosenIdx] -= effExecs;
            }
        }
        if (heldSource >= 0 && avail[heldSource] > 0) {
            actions.add(new GuiAction(invSlots.get(heldSource), ClickKind.LEFT));
        }
        actions.add(new GuiAction(handler.getOutputSlot(), ClickKind.SHIFT_RESULT));
        return true;
    }

    private static boolean matchesSymbol(ItemStack stack, char sym, Item lockedSpecies) {
        if (stack.isEmpty()) return false;
        if (lockedSpecies != null && sym == 'p') return stack.isOf(lockedSpecies);
        return switch (sym) {
            case 'l' -> stack.isIn(ItemTags.LOGS);
            case 'p' -> stack.isIn(ItemTags.PLANKS);
            case 's' -> stack.isOf(Items.STICK);
            case 'r' -> stack.isOf(Items.COBBLESTONE) || stack.isOf(Items.COBBLED_DEEPSLATE) || stack.isOf(Items.BLACKSTONE);
            case 'c' -> stack.isOf(Items.COAL) || stack.isOf(Items.CHARCOAL);
            case 'i' -> stack.isOf(Items.IRON_INGOT);
            case 'd' -> stack.isOf(Items.DIAMOND);
            case 'f' -> stack.isOf(Items.FLINT);
            default -> false;
        };
    }

    private boolean planHotbarSwapActions(HandledScreen<?> screen, Predicate<ItemStack> pred) {
        ScreenHandler handler = screen.getScreenHandler();
        var inv = client.player.getInventory();
        Slot source = null;
        Slot destHotbar = null;
        int bestDestScore = Integer.MAX_VALUE;

        for (Slot s : handler.slots) {
            if (s.inventory != inv) continue;
            int idx = s.getIndex();
            if (idx >= 9 && idx < 36 && source == null && pred.test(s.getStack())) {
                source = s;
            } else if (idx >= 0 && idx < 9) {
                int score = hotbarKeepPriority(s.getStack());
                if (score < bestDestScore) {
                    bestDestScore = score;
                    destHotbar = s;
                }
            }
        }
        if (source == null || destHotbar == null) return false;
        actions.add(new GuiAction(source, ClickKind.LEFT));
        actions.add(new GuiAction(destHotbar, ClickKind.LEFT));
        if (destHotbar.hasStack()) {
            actions.add(new GuiAction(source, ClickKind.LEFT));
        }
        return true;
    }

    private boolean planEquipOffhandActions(HandledScreen<?> screen, Predicate<ItemStack> pred) {
        ScreenHandler handler = screen.getScreenHandler();
        var inv = client.player.getInventory();
        Slot source = null;
        Slot offhand = null;

        for (Slot s : handler.slots) {
            if (s.inventory != inv) continue;
            int idx = s.getIndex();
            if (idx == net.minecraft.entity.player.PlayerInventory.OFF_HAND_SLOT) {
                offhand = s;
            } else if (idx >= 0 && idx < 36 && source == null && pred.test(s.getStack())) {
                source = s;
            }
        }
        if (source == null || offhand == null) return false;
        if (pred.test(offhand.getStack())) return true;
        actions.add(new GuiAction(source, ClickKind.LEFT));
        actions.add(new GuiAction(offhand, ClickKind.LEFT));
        if (offhand.hasStack()) {
            actions.add(new GuiAction(source, ClickKind.LEFT));
        }
        return true;
    }

    private void planDropSlotsActions(HandledScreen<?> screen, List<Integer> invIndices) {
        ScreenHandler handler = screen.getScreenHandler();
        var inv = client.player.getInventory();
        for (int idx : invIndices) {
            for (Slot s : handler.slots) {
                if (s.inventory == inv && s.getIndex() == idx && s.hasStack()) {
                    actions.add(new GuiAction(s, ClickKind.THROW_STACK));
                    break;
                }
            }
        }
    }

    private static int hotbarKeepPriority(ItemStack st) {
        if (st.isEmpty()) return 0;
        Item i = st.getItem();
        if (i == Items.DIAMOND_PICKAXE || i == Items.IRON_PICKAXE || i == Items.STONE_PICKAXE || i == Items.WOODEN_PICKAXE) return 100;
        if (i == Items.DIAMOND_SWORD || i == Items.IRON_SWORD || i == Items.STONE_SWORD
                || i == Items.DIAMOND_AXE || i == Items.IRON_AXE || i == Items.STONE_AXE) return 95;
        if (i == Items.WOODEN_AXE || i == Items.WOODEN_SWORD) return 90;
        if (i == Items.DIAMOND_SHOVEL || i == Items.IRON_SHOVEL || i == Items.STONE_SHOVEL || i == Items.WOODEN_SHOVEL) return 86;
        if (i == Items.SHIELD || i == Items.FLINT_AND_STEEL) return 88;
        if (i == Items.TORCH || i == Items.WATER_BUCKET || i == Items.BUCKET || i == Items.LAVA_BUCKET) return 84;
        if (Motor.foodScore(st, false) > 0) return 75;
        if (Motor.foodScore(st, true) >= 3) return 58;
        if (Motor.scaffoldDisposableRank(i) < 10) return 62;
        if (i == Items.COBBLESTONE || i == Items.COBBLED_DEEPSLATE) return 56;
        if (i == Items.CRAFTING_TABLE || i == Items.FURNACE) return 55;
        return 10;
    }

    private boolean planFurnaceLoadActions(FurnaceScreenHandler handler, Item input, int maxCount) {
        Slot inputSlot = handler.getSlot(0);
        Slot fuelSlot = handler.getSlot(1);
        Slot outSlot = handler.getSlot(2);
        var inv = client.player.getInventory();

        // Collect any existing output first
        if (outSlot.hasStack()) {
            actions.add(new GuiAction(outSlot, ClickKind.SHIFT_RESULT));
        }

        // Load input item if input slot is empty or same item
        Slot srcInput = null;
        for (Slot s : handler.slots) {
            if (s.inventory == inv && s.getStack().isOf(input)) {
                srcInput = s;
                break;
            }
        }
        boolean inputAlreadyLoaded = inputSlot.hasStack() && inputSlot.getStack().isOf(input);
        if (srcInput != null && (!inputSlot.hasStack() || inputSlot.getStack().isOf(input))) {
            int space = inputSlot.hasStack()
                ? inputSlot.getStack().getMaxCount() - inputSlot.getStack().getCount()
                : srcInput.getStack().getMaxCount();
            int toMove = Math.min(Math.min(srcInput.getStack().getCount(), maxCount), Math.max(0, space));
            if (toMove <= 0) {
                // Input slot already full of this item: nothing to move.
            } else if (toMove == srcInput.getStack().getCount()) {
                actions.add(new GuiAction(srcInput, ClickKind.LEFT));
                actions.add(new GuiAction(inputSlot, ClickKind.LEFT));
            } else {
                actions.add(new GuiAction(srcInput, ClickKind.LEFT));
                for (int k = 0; k < toMove; k++) {
                    actions.add(new GuiAction(inputSlot, ClickKind.RIGHT));
                }
                actions.add(new GuiAction(srcInput, ClickKind.LEFT));
            }
        } else if (!inputSlot.hasStack()) {
            return false;
        }

        // Load fuel if fuel slot is empty (coal > charcoal > planks > logs > sticks)
        if (!fuelSlot.hasStack()) {
            Slot bestFuel = findBestFuelSlot(handler, inv);
            if (bestFuel == null) return false;
            int fuelNeeded = fuelNeeded(bestFuel.getStack(), Math.max(1, maxCount));
            if (fuelNeeded >= bestFuel.getStack().getCount()) {
                actions.add(new GuiAction(bestFuel, ClickKind.LEFT));
                actions.add(new GuiAction(fuelSlot, ClickKind.LEFT));
            } else {
                actions.add(new GuiAction(bestFuel, ClickKind.LEFT));
                for (int k = 0; k < fuelNeeded; k++) {
                    actions.add(new GuiAction(fuelSlot, ClickKind.RIGHT));
                }
                actions.add(new GuiAction(bestFuel, ClickKind.LEFT));
            }
        }
        return !actions.isEmpty() || inputAlreadyLoaded;
    }

    private static Slot findBestFuelSlot(FurnaceScreenHandler handler, net.minecraft.entity.player.PlayerInventory inv) {
        Slot best = null;
        int bestRank = -1;
        for (Slot s : handler.slots) {
            if (s.inventory != inv || !s.hasStack()) continue;
            ItemStack st = s.getStack();
            int rank = st.isOf(Items.COAL) || st.isOf(Items.CHARCOAL) ? 5
                : st.isIn(ItemTags.PLANKS) ? 4
                : st.isIn(ItemTags.LOGS) ? 3
                : st.isOf(Items.STICK) ? 2 : -1;
            if (rank > bestRank) {
                bestRank = rank;
                best = s;
            }
        }
        return best;
    }

    private static int fuelNeeded(ItemStack fuel, int itemsToSmelt) {
        int ticksNeeded = itemsToSmelt * 200;
        int perUnit = (fuel.isOf(Items.COAL) || fuel.isOf(Items.CHARCOAL)) ? 1600
            : (fuel.isIn(ItemTags.PLANKS) || fuel.isIn(ItemTags.LOGS)) ? 300
            : 100;
        return Math.max(1, (ticksNeeded + perUnit - 1) / perUnit);
    }

    /** Utility: total count of an item across entire player inventory. */
    static int countItem(ClientPlayerEntity player, Item item) {
        int total = 0;
        var inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.getStack(i);
            if (st.isOf(item)) total += st.getCount();
        }
        return total;
    }

    static int countLogs(ClientPlayerEntity player) {
        int total = 0;
        var inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.getStack(i);
            if (st.isIn(ItemTags.LOGS)) total += st.getCount();
        }
        return total;
    }

    static int countPlanks(ClientPlayerEntity player) {
        int total = 0;
        var inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.getStack(i);
            if (st.isIn(ItemTags.PLANKS)) total += st.getCount();
        }
        return total;
    }

    static int countStone(ClientPlayerEntity player) {
        return countItem(player, Items.COBBLESTONE) + countItem(player, Items.COBBLED_DEEPSLATE) + countItem(player, Items.BLACKSTONE);
    }

    static int countFuelUnits(ClientPlayerEntity player) {
        return countItem(player, Items.COAL) * 8
            + countItem(player, Items.CHARCOAL) * 8
            + (countPlanks(player) * 3) / 2
            + (countLogs(player) * 3) / 2;
    }

    static int countEdibleFood(ClientPlayerEntity player, boolean allowRaw) {
        int total = 0;
        var inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.getStack(i);
            if (Motor.foodScore(st, allowRaw) > 0) total += st.getCount();
        }
        return total;
    }
}
