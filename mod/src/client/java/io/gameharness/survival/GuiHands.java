package io.gameharness.survival;

import com.google.gson.JsonObject;
import io.gameharness.survival.mixin.AgentHandledScreenAccess;
import io.gameharness.survival.mixin.AgentKeyboardAccess;
import io.gameharness.survival.mixin.AgentMerchantAccess;
import io.gameharness.survival.mixin.AgentMouseAccess;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.DeathScreen;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.FurnaceScreen;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.client.gui.screen.ingame.MerchantScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.util.Window;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.AbstractCraftingScreenHandler;
import net.minecraft.screen.FurnaceScreenHandler;
import net.minecraft.screen.ScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.text.TranslatableTextContent;
import net.minecraft.world.GameMode;

import static org.lwjgl.glfw.GLFW.GLFW_KEY_E;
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
    private static final int MAX_RESYNCS = 3;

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

    enum ClickKind { LEFT, RIGHT, SHIFT_RESULT, THROW_STACK, SWAP }
    record GuiAction(Slot slot, ClickKind kind, ItemStack expectedSlot, ItemStack expectedCursor,
                     int slotCount, int cursorCount, Slot[] drag) {
        GuiAction(Slot slot, ClickKind kind) { this(slot, kind, null, null, 0, 0); }

        GuiAction(Slot slot, ClickKind kind, ItemStack stack, ItemStack cursor, int slotCount, int cursorCount) {
            this(slot, kind, stack, cursor, slotCount, cursorCount, null);
        }

        GuiAction(Slot[] drag, ItemStack stack, int layer, int count) {
            this(drag[0], ClickKind.RIGHT, stack, stack, layer, count, drag);
        }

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

        private static boolean live(ScreenHandler handler, Slot target) {
            return target.id >= 0 && target.id < handler.slots.size() && handler.getSlot(target.id) == target
                && target.isEnabled();
        }

        private boolean slotReady(ScreenHandler handler, Slot target) {
            return live(handler, target) && matches(target.getStack(), expectedSlot, slotCount);
        }

        boolean ready(ScreenHandler handler) {
            if (expectedSlot == null) {
                return kind == ClickKind.SHIFT_RESULT && handler instanceof AbstractCraftingScreenHandler grid
                    && grid.getOutputSlot() == slot && live(handler, slot) && handler.getCursorStack().isEmpty();
            }
            if (!matches(handler.getCursorStack(), expectedCursor, cursorCount)) return false;
            if (drag == null) return slotReady(handler, slot) && (cursorCount == 0 || slot.canInsert(expectedCursor));
            if (cursorCount < drag.length) return false;
            for (Slot target : drag) {
                if (!slotReady(handler, target) || !target.canInsert(expectedCursor)
                        || !handler.canInsertIntoSlot(target) || slotCount >= target.getMaxItemCount(expectedCursor)) return false;
            }
            return true;
        }

        boolean canReleaseDrag(ScreenHandler handler, AgentHandledScreenAccess input, double x, double y) {
            if (drag == null || !input.agent$cursorDragging() || !ready(handler)
                    || input.agent$slotAt(x, y) != drag[drag.length - 1]) return false;
            Set<Slot> selected = input.agent$cursorDragSlots();
            if (selected.size() != drag.length) return false;
            for (Slot target : drag) if (!selected.contains(target)) return false;
            return true;
        }

        boolean dragApplied(ScreenHandler handler) {
            if (!matches(handler.getCursorStack(), expectedCursor, cursorCount - drag.length)) return false;
            for (Slot target : drag) if (!matches(target.getStack(), expectedSlot, slotCount + 1)) return false;
            return true;
        }

        // Never exchange a stranded cursor stack for another item. A pickup
        // may have taken the original vacancy while the pointer was moving.
        static GuiAction stow(ScreenHandler handler, PlayerInventory inventory) {
            ItemStack held = handler.getCursorStack();
            if (held.isEmpty()) return null;
            Slot empty = null;
            Slot partial = null;
            int room = 0;
            for (Slot slot : handler.slots) {
                if (slot.inventory != inventory || slot.getIndex() < 0 || slot.getIndex() >= PlayerInventory.MAIN_SIZE
                        || !slot.isEnabled() || !slot.canInsert(held)) continue;
                int space = slot.getMaxItemCount(held) - slot.getStack().getCount();
                if (space <= 0) continue;
                if (!slot.hasStack()) {
                    if (empty == null && space >= held.getCount()) empty = slot;
                } else if (ItemStack.areItemsAndComponentsEqual(slot.getStack(), held)) {
                    if (space >= held.getCount()) return new GuiAction(slot, ClickKind.LEFT, held.copy(), slot.getStack().getCount(), held.getCount());
                    if (partial == null) partial = slot;
                    room += space;
                }
            }
            if (room >= held.getCount()) {
                return new GuiAction(partial, ClickKind.LEFT, held.copy(), partial.getStack().getCount(), held.getCount());
            }
            return empty == null ? null : new GuiAction(empty, ClickKind.LEFT, ItemStack.EMPTY, held.copy());
        }

        boolean stowed(ScreenHandler handler) {
            int placed = Math.min(cursorCount, slot.getMaxItemCount(expectedCursor) - slotCount);
            return live(handler, slot) && matches(handler.getCursorStack(), expectedCursor, cursorCount - placed)
                && contains(slot, expectedCursor, slotCount + placed);
        }

        // A revoked load cannot park its cursor in the furnace. One vanilla
        // exchange can secure the load when the displaced stack will fit
        // entirely in another pack stack on close. Never stage a second one.
        static GuiAction returnViaMerge(ScreenHandler handler, PlayerInventory pack, InventoryTriage.Stock stock,
                                        GuiAction cancelled) {
            ItemStack held = handler.getCursorStack();
            if (cancelled == null || !live(handler, cancelled.slot()) || cancelled.cursorCount() == 0
                    || !matches(held, cancelled.expectedCursor(), cancelled.cursorCount())
                    || held.contains(DataComponentTypes.BUNDLE_CONTENTS)
                    || CraftCapacity.canClose(handler, pack)) return null;
            for (Slot slot : handler.slots) {
                if (slot.inventory != pack || !slot.hasStack() || slot.getIndex() < 0
                        || slot.getIndex() >= PlayerInventory.MAIN_SIZE) continue;
                var other = slot.getStack();
                if (other.getCount() >= other.getMaxCount() || ItemStack.areItemsAndComponentsEqual(other, held)) continue;
                var action = new GuiAction(slot, ClickKind.LEFT, other.copy(), held.copy());
                if (action.canReturnViaMerge(handler, pack, stock)) return action;
            }
            return null;
        }

        boolean canReturnViaMerge(ScreenHandler handler, PlayerInventory pack, InventoryTriage.Stock stock) {
            if (slot.inventory != pack || !ready(handler) || !slot.canTakeItems(pack.player)
                    || slot.getMaxItemCount(expectedCursor) < cursorCount || CraftCapacity.canClose(handler, pack)
                    || !InventoryTriage.stillDisposable(pack, stock, slot.getIndex())) return false;
            for (Slot target : handler.slots) {
                if (target == slot || target.inventory != pack || target.getIndex() < 0
                        || target.getIndex() >= PlayerInventory.MAIN_SIZE || !target.isEnabled()) continue;
                if (ItemStack.areItemsAndComponentsEqual(target.getStack(), expectedSlot)
                        && target.canInsert(expectedSlot)
                        && target.getMaxItemCount(expectedSlot) - target.getStack().getCount() >= slotCount) return true;
            }
            return false;
        }

        boolean exchanged(ScreenHandler handler) {
            return live(handler, slot) && matches(slot.getStack(), expectedCursor, cursorCount)
                && matches(handler.getCursorStack(), expectedSlot, slotCount);
        }

        boolean thrown(ScreenHandler handler) {
            return kind == ClickKind.THROW_STACK && live(handler, slot) && !slot.hasStack()
                && handler.getCursorStack().isEmpty();
        }

        boolean refilled(ScreenHandler handler) {
            return live(handler, slot) && slot.hasStack() && handler.getCursorStack().isEmpty()
                && !contains(slot, expectedSlot, slotCount);
        }
    }

    private static boolean contains(Slot slot, ItemStack expected, int count) {
        return slot.getStack().getCount() >= count && ItemStack.areItemsAndComponentsEqual(slot.getStack(), expected);
    }

    record InventorySwap(Slot source, Slot target, ItemStack upgrade, ItemStack displaced, Slot returnedTo) {
        InventorySwap(Slot source, Slot target) {
            this(source, target, source.getStack().copy(), target.getStack().copy(), source);
        }

        InventorySwap returningTo(Slot vacancy) {
            return new InventorySwap(source, target, upgrade, displaced, vacancy);
        }

        static InventorySwap find(ScreenHandler handler, PlayerInventory inventory,
                                  Predicate<ItemStack> wanted, boolean offhand) {
            return find(handler, inventory, wanted, offhand, null);
        }

        static InventorySwap find(ScreenHandler handler, PlayerInventory inventory,
                                  Predicate<ItemStack> wanted, boolean offhand, Predicate<Slot> allowed) {
            Slot source = null, target = null;
            int best = Integer.MAX_VALUE;
            for (Slot slot : handler.slots) {
                if (slot.inventory != inventory || !slot.isEnabled()) continue;
                int i = slot.getIndex();
                if (i < 0 || (i >= PlayerInventory.MAIN_SIZE && !(offhand && i == PlayerInventory.OFF_HAND_SLOT))) continue;
                boolean matches = slot.hasStack() && wanted.test(slot.getStack());
                if (offhand ? i == PlayerInventory.OFF_HAND_SLOT : i >= 0 && i < 9) {
                    if (matches) return new InventorySwap(slot, slot);
                    if (slot.getStack().contains(DataComponentTypes.BUNDLE_CONTENTS)) continue;
                    if (allowed != null && !allowed.test(slot)) continue;
                    int score = offhand ? 0 : hotbarKeepPriority(slot.getStack());
                    if (score < best) {
                        target = slot;
                        best = score;
                    }
                } else if (source == null && matches
                        && !slot.getStack().contains(DataComponentTypes.BUNDLE_CONTENTS)) {
                    source = slot;
                }
            }
            return source == null || target == null ? null : new InventorySwap(source, target);
        }

        void enqueue(ArrayDeque<GuiAction> actions) {
            enqueue(actions, false);
        }

        void enqueue(ArrayDeque<GuiAction> actions, boolean atomic) {
            if (source == target) return;
            // A number-key/offhand swap exchanges both slots in one vanilla transaction.
            // In a packed inventory it leaves no transient vacancy for a pickup to steal.
            if (source.inventory instanceof PlayerInventory pack && (atomic || pack.getEmptySlot() < 0)
                    && (target.getIndex() < 9 || target.getIndex() == PlayerInventory.OFF_HAND_SLOT)) {
                actions.add(new GuiAction(source, ClickKind.SWAP, upgrade, ItemStack.EMPTY));
                return;
            }
            actions.add(new GuiAction(source, ClickKind.LEFT, upgrade, ItemStack.EMPTY));
            actions.add(new GuiAction(target, ClickKind.LEFT, displaced, upgrade));
            if (!displaced.isEmpty()) actions.add(new GuiAction(source, ClickKind.LEFT, ItemStack.EMPTY, displaced));
        }

        boolean ready(ScreenHandler handler) {
            return ready(handler, null);
        }

        boolean ready(ScreenHandler handler, Predicate<Slot> allowed) {
            return GuiAction.live(handler, source) && GuiAction.live(handler, target) && intact()
                && (allowed == null || allowed.test(target));
        }

        boolean intact() {
            return ItemStack.areEqual(source.getStack(), upgrade) && ItemStack.areEqual(target.getStack(), displaced);
        }

        boolean confirmed(ScreenHandler handler) {
            return handler.getCursorStack().isEmpty() && contains(target, upgrade, upgrade.getCount())
                && (displaced.isEmpty() || contains(returnedTo, displaced, displaced.getCount()));
        }
    }

    private final MinecraftClient client;
    private final AgentGuiPointer pointer = new AgentGuiPointer();
    private BehaviorTracer tracer;
    private final ArrayDeque<GuiAction> actions = new ArrayDeque<>();

    private State state = State.IDLE;
    private String failReason = "";
    private GuiAction activeAction;
    private ClientPlayerEntity owner;
    private ClientWorld world;
    private Screen menu;
    private boolean inventoryRequested;
    private boolean authorized;
    private boolean waterRescue;
    private HandledScreen<?> craftingScreen;
    private CraftGestures craft;
    private AgentGuiPointer.Stroke stroke;
    private int visitedSlots;
    private long actionStartedNs;
    private long waitUntilNs;
    private long closeAfterNs;
    private boolean screenOpenedBeatPending;
    private boolean openingReach;
    private boolean closeWhenDone;
    private boolean screenAlreadyOpen;
    private int jobTicks;
    private final java.util.Random pacingRng = new java.util.Random();

    // Pending job descriptors
    private RecipeId pendingRecipe;
    private VanillaRecipeCatalog.CraftingRecipe pendingDynamicRecipe;
    private int pendingRecipeExecs;
    private boolean needOpenInventory;
    private boolean pendingSwap;
    private Predicate<ItemStack> swapWanted;
    private Predicate<Slot> swapAllowed;
    private boolean activeEquipOffhandJob;
    private InventorySwap swap;
    private int resyncs;
    private boolean clearingGrid;
    private GuiAction stowing;
    private GuiAction loadReturn;
    private GuiAction pendingThrow;
    private int throwsConfirmed;
    private FurnaceScreenHandler furnaceHandler;
    private Item furnaceItem;
    private int furnaceCount;
    private int furnaceBefore;
    private FurnaceBatch.Load furnaceLoad;
    private FurnaceBatch furnaceTake;
    private ChestVisit loot;
    private FletcherMenu merchant;
    private FletcherMenu.Quote offer;
    private boolean selectingOffer;
    private List<InventoryTriage.Discard> pendingDropSlots;
    private boolean discarding;
    final InventoryTriage.DiscardMemory discarded = new InventoryTriage.DiscardMemory();
    private HandledScreen<?> recoveryScreen;
    private Supplier<InventoryTriage.Stock> discardStock;
    private int recoverySteps;
    @FunctionalInterface interface Allowance { int free(Item item, int held); }
    static final Allowance UNLIMITED = (item, held) -> held;
    private Allowance allowance = UNLIMITED;
    private CampTransfer camp;
    private CacheResult cacheResult;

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
    boolean finishedDiscard() { return discarding && (state == State.DONE || state == State.FAILED); }
    CacheResult cacheResult() { return cacheResult; }

    boolean workspaceSettled() {
        return stockSettled() && client.currentScreen == null
            && client.player.currentScreenHandler == client.player.playerScreenHandler;
    }

    boolean stockSettled() {
        if (isBusy() || client == null || client.player == null) return false;
        var handler = client.player.currentScreenHandler;
        if (!handler.getCursorStack().isEmpty() || handler instanceof net.minecraft.screen.MerchantScreenHandler) return false;
        if (handler instanceof AbstractCraftingScreenHandler grid)
            for (Slot slot : grid.getInputSlots()) if (slot.hasStack()) return false;
        return true;
    }

    com.google.gson.JsonObject effects() {
        var out = new com.google.gson.JsonObject();
        out.addProperty("phase", state.name().toLowerCase(java.util.Locale.ROOT));
        out.addProperty("workspace", workspaceSettled());
        if (client == null || client.player == null) return out;
        var cursor = client.player.currentScreenHandler.getCursorStack();
        if (!cursor.isEmpty()) {
            out.addProperty("cursor", Registries.ITEM.getId(cursor.getItem()).getPath());
            out.addProperty("count", cursor.getCount());
        }
        if (merchant != null) {
            merchant.describe(out);
        } else if (camp != null) {
            out.addProperty("operation", camp.mode.name().toLowerCase(java.util.Locale.ROOT));
            out.addProperty("moved", camp.moved());
        } else if (furnaceItem != null) {
            out.addProperty("operation", furnaceCount == 0 ? "collect" : "load");
            out.addProperty("item", Registries.ITEM.getId(furnaceItem).getPath());
        } else if (isBusy()) {
            out.addProperty("operation", recoveryScreen != null ? "restore" : discarding ? "discard"
                : swap != null || pendingSwap ? "equip" : "craft");
        }
        return out;
    }

    boolean failedCraft() {
        return state == State.FAILED && (pendingRecipe != null || pendingDynamicRecipe != null || craft != null);
    }

    boolean failedFuelCraft() { return failedCraft() && pendingRecipe == RecipeId.PLANKS; }

    static String craftBlocker(ClientPlayerEntity player, RecipeId recipe, int executions, boolean tableNearby) {
        if (executions <= 0) return null;
        return CraftCapacity.plan(player.getInventory(), player.currentScreenHandler, recipe, executions, tableNearby).blocker();
    }

    boolean canCloseScreen() {
        return client.player == null || !(client.currentScreen instanceof HandledScreen<?> screen)
            || CraftCapacity.canClose(screen.getScreenHandler(), client.player.getInventory());
    }

    /** After an interrupted gesture vanilla would drop anything it cannot return on ESC.
     * Replan one guarded change at a time; don't restart the interrupted job. */
    void recoverWorkspace(Supplier<InventoryTriage.Stock> protectedStock) {
        RecipeId interrupted = failedCraft() ? pendingRecipe : null;
        var dynamic = failedCraft() ? pendingDynamicRecipe : null;
        if (isBusy() || !(client.currentScreen instanceof HandledScreen<?> screen)) return;
        clearState();
        pendingRecipe = interrupted;
        pendingDynamicRecipe = dynamic;
        recoveryScreen = screen;
        discardStock = protectedStock;
        closeWhenDone = true;
        beginJob();
    }

    private void tickRecovery(ScreenHandler handler, ClientPlayerEntity player) {
        if (System.nanoTime() < waitUntilNs) return;
        if (canCloseScreen()) {
            finish();
            return;
        }
        if (++recoverySteps <= 12) {
            var pack = player.getInventory();
            if (stageWorkspace(handler, pack, actions)) return;
            if (handler.getCursorStack().isEmpty()) {
                var drops = InventoryTriage.chooseSlotsToDiscard(player, discardStock.get(), InventoryTriage.freeSlots(player) + 1, discarded);
                for (int index : drops) {
                    var id = handler.getSlotIndex(pack, index);
                    if (id.isEmpty()) continue;
                    Slot slot = handler.getSlot(id.getAsInt());
                    if (!slot.isEnabled() || !slot.hasStack() || !slot.canTakeItems(player)) continue;
                    actions.add(new InventoryTriage.Discard(index, slot.getStack().copy()).action(slot));
                    return;
                }
            }
        }
        // More distinct goods than storage and no expendable stock. Don't blacklist these
        // as intentional throws: any visible overflow must remain eligible for collection.
        if (tracer != null) {
            var stock = new CraftCapacity(player.getInventory());
            traceOverflow(stock, handler.getCursorStack());
            if (handler instanceof AbstractCraftingScreenHandler grid) {
                for (Slot slot : grid.getInputSlots()) traceOverflow(stock, slot.getStack());
            }
        }
        fail("workspace_overflow");
        if (client.currentScreen == recoveryScreen) closeMenu(true);
    }

    private void traceOverflow(CraftCapacity stock, ItemStack stack) {
        if (stack.isEmpty()) return;
        int remaining = stock.insert(stack, stack.getCount());
        if (remaining > 0) tracer.event("gui_workspace_overflow", "item",
            Registries.ITEM.getId(stack.getItem()).getPath(), "count", remaining);
    }

    static boolean stageWorkspace(ScreenHandler handler, PlayerInventory pack, ArrayDeque<GuiAction> actions) {
        if (!handler.getCursorStack().isEmpty()) {
            GuiAction stow = GuiAction.stow(handler, pack);
            if (stow != null) return actions.add(stow);
            // Park the cursor in a verified input cell before consolidating the pack.
            if (handler instanceof AbstractCraftingScreenHandler grid) {
                ItemStack held = handler.getCursorStack();
                for (Slot slot : grid.getInputSlots()) {
                    if (slot.isEnabled() && slot.canInsert(held) && slot.getMaxItemCount(held) > slot.getStack().getCount()
                            && (!slot.hasStack() || ItemStack.areItemsAndComponentsEqual(slot.getStack(), held))) {
                        return actions.add(new GuiAction(slot, ClickKind.LEFT, held.copy(), slot.getStack().getCount(), held.getCount()));
                    }
                }
            }
            return false;
        }
        for (Slot source : handler.slots) {
            if (source.inventory != pack || source.getIndex() < 0 || source.getIndex() >= PlayerInventory.MAIN_SIZE
                    || !source.isEnabled() || !source.hasStack() || !source.canTakeItems(pack.player)) continue;
            ItemStack stack = source.getStack();
            if (stack.getCount() >= stack.getMaxCount()) continue;
            int remaining = stack.getCount();
            for (Slot target : handler.slots) {
                if (target == source || target.inventory != pack || target.getIndex() < 0 || target.getIndex() >= PlayerInventory.MAIN_SIZE
                        || !target.isEnabled() || !target.hasStack() || !target.canInsert(stack)
                        || !ItemStack.areItemsAndComponentsEqual(stack, target.getStack())) continue;
                int count = target.getStack().getCount();
                int room = target.getMaxItemCount(stack) - count;
                if (room <= 0) continue;
                if (actions.isEmpty()) actions.add(new GuiAction(source, ClickKind.LEFT, stack.copy(), ItemStack.EMPTY));
                actions.add(new GuiAction(target, ClickKind.LEFT, actions.getFirst().expectedSlot(), count, remaining));
                remaining -= room;
                if (remaining <= 0) return true;
            }
            actions.clear();
        }
        return false;
    }

    boolean finishedFurnaceJob() {
        return (state == State.DONE || state == State.FAILED)
            && (furnaceHandler != null || camp != null && camp.handler instanceof FurnaceScreenHandler);
    }

    int campItemsRemaining() {
        if (cacheResult == null) return -1;
        int remaining = 0;
        for (int count : cacheResult.contents().values()) remaining += count;
        return remaining;
    }

    private void beginJob() {
        owner = client.player;
        world = client.world;
        menu = client.currentScreen;
        state = State.WORKING;
        jobTicks = 0;
        openingReach = !screenAlreadyOpen;
        pointer.interrupt();
    }

    private void clearState() {
        cancelDrag();
        owner = null;
        world = null;
        menu = null;
        inventoryRequested = authorized = waterRescue = false;
        craftingScreen = null;
        craft = null;
        actions.clear();
        activeAction = null;
        pendingRecipe = null;
        pendingDynamicRecipe = null;
        pendingSwap = false;
        swapWanted = null;
        swapAllowed = null;
        swap = null;
        resyncs = 0;
        clearingGrid = false;
        stowing = null;
        loadReturn = null;
        pendingThrow = null;
        throwsConfirmed = 0;
        activeEquipOffhandJob = false;
        furnaceHandler = null;
        furnaceItem = null;
        allowance = UNLIMITED;
        furnaceLoad = null;
        furnaceTake = null;
        if (loot != null) loot.cancel("container transfer interrupted");
        loot = null;
        merchant = null;
        offer = null;
        selectingOffer = false;
        pendingDropSlots = null;
        discarding = false;
        recoveryScreen = null;
        discardStock = null;
        recoverySteps = 0;
        camp = null;
        cacheResult = null;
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

    // A render can fall between any two decisions, or after several ticks.
    // Only the owner who ran the menu this tick can continue a gesture.
    void beginTick() {
        if (!authorized && isBusy()) pauseGesture();
        authorized = false;
    }

    private void pauseGesture() {
        cancelDrag();
        pointer.interrupt();
    }

    /** Stop, respawn or world handoff. Never send input to the successor. */
    void revoke() {
        clearState();
        pointer.interrupt();
    }

    enum FurnaceHandoff { KEEP, CLOSE, RECOVER }

    static FurnaceHandoff furnaceHandoff(int loadCount, RecipeId recipe, ScreenHandler handler, PlayerInventory pack) {
        if (loadCount <= 0 && recipe != RecipeId.PLANKS) return FurnaceHandoff.KEEP;
        return CraftCapacity.canClose(handler, pack) ? FurnaceHandoff.CLOSE : FurnaceHandoff.RECOVER;
    }

    /** Stop future input/fuel clicks, including a preview between ticks.
     * Leave an unsafe cursor to the ordinary guarded workspace recovery. */
    boolean revokeFurnaceSpend(Supplier<InventoryTriage.Stock> stock) {
        if (!isBusy() || recoveryScreen != null) return false;
        var handoff = furnaceHandoff(furnaceHandler == null ? 0 : furnaceCount, pendingRecipe,
            owner.currentScreenHandler, owner.getInventory());
        if (handoff == FurnaceHandoff.KEEP) return false;
        authorized = false;
        if (handoff == FurnaceHandoff.CLOSE && ownsMenu()) closeOpenScreen();
        var exchange = handoff == FurnaceHandoff.RECOVER && furnaceHandler != null && ownsMenu()
                && furnaceHandler == owner.currentScreenHandler
            ? GuiAction.returnViaMerge(furnaceHandler, owner.getInventory(), stock.get(),
                activeAction == null ? actions.peekFirst() : activeAction) : null;
        revoke();
        if (exchange != null) {
            recoverWorkspace(stock);
            loadReturn = exchange;
            actions.add(exchange);
        }
        return true;
    }

    CacheResult stopTransfer() {
        if (camp == null || !ownsMenu() || !camp.synced()) return cacheResult;
        camp.retire();
        return camp.result();
    }

    /** Invalidate previews before close. A separate guarded job can only put
     * the remainder away, never resume a transfer or a cancelled recipe. */
    void retire(Supplier<InventoryTriage.Stock> stock) {
        if (!isBusy() || recoveryScreen != null) return;
        authorized = false;
        if (!ownsMenu()) {
            revoke();
            return;
        }
        stopTransfer();
        var putBack = camp != null ? camp.returnRemainder() : null;
        boolean recover = putBack != null || !canCloseScreen();
        if (!recover) closeOpenScreen();
        revoke();
        if (recover) {
            recoverWorkspace(stock);
            if (putBack != null && isBusy()) actions.add(putBack);
        }
    }

    private boolean livePlayer() {
        var player = client.player;
        return player != null && client.world != null && player.getWorld() == client.world
            && player.isAlive() && !player.isRemoved() && !player.isSleeping()
            && client.interactionManager != null && client.interactionManager.getCurrentGameMode() == GameMode.SURVIVAL
            && (owner == null || owner == player && world == client.world);
    }

    private boolean inputAvailable() {
        return !client.isPaused() && client.isWindowFocused() && client.getOverlay() == null
            && !client.options.getTouchscreen().getValue() && !Screen.hasShiftDown();
    }

    private Screen expectedMenu() {
        // Only a requested E press may introduce a new menu during a job.
        if (menu == null && inventoryRequested && client.currentScreen instanceof InventoryScreen inventory
                && inventory.getScreenHandler() == owner.playerScreenHandler) {
            menu = inventory;
        }
        return menu;
    }

    private boolean ownsMenu() {
        if (owner == null || !livePlayer()) return false;
        if (expectedMenu() == null) {
            return client.currentScreen == null && owner.currentScreenHandler == owner.playerScreenHandler;
        }
        return sameMenu(menu, client.currentScreen, owner.currentScreenHandler);
    }

    static boolean sameMenu(Screen expected, Screen current, ScreenHandler handler) {
        return expected == current && current instanceof HandledScreen<?> screen && screen.getScreenHandler() == handler;
    }

    private boolean checkJob() {
        if (!ownsMenu()) {
            fail("inventory_screen_changed");
            return false;
        }
        if (!inputAvailable()) {
            fail("inventory_input_blocked");
            return false;
        }
        if (owner.isInLava() || LavaBreach.imminent(client) || owner.isInsideWall()
                || owner.isSubmergedInWater() && owner.getAir() < 80
                || owner.fallDistance > 2.5f && !owner.isTouchingWater()
                || !waterRescue && (owner.isOnFire() || owner.hurtTime > 0)) {
            fail("inventory_danger");
            return false;
        }
        return true;
    }

    void closeOpenScreen() {
        cancelDrag();
        closeMenu(false);
    }

    private boolean closeMenu(boolean urgent) {
        if (!livePlayer()) return false;
        if (client.currentScreen == null) return client.player.currentScreenHandler == client.player.playerScreenHandler;
        Screen screen = owner == null ? client.currentScreen : expectedMenu();
        if (!inputAvailable() || !sameMenu(screen, client.currentScreen, client.player.currentScreenHandler)) return false;
        boolean overflow = !canCloseScreen();
        if (!requestClose(screen, client.currentScreen, client.player.currentScreenHandler, overflow, urgent)) return false;
        boolean closed = client.currentScreen == null && livePlayer()
            && client.player.currentScreenHandler == client.player.playerScreenHandler;
        if (tracer != null) tracer.event("gui_screen_close", "screen", screen.getClass().getSimpleName(),
            "closed", closed, "overflowRisk", overflow);
        return closed;
    }

    // Invoke vanilla's close on this exact menu. A global Escape can be
    // consumed by a recipe book, or reach a replacement screen.
    static boolean requestClose(Screen expected, Screen current, ScreenHandler handler, boolean overflow, boolean urgent) {
        if (!sameMenu(expected, current, handler) || overflow && !urgent) return false;
        expected.close();
        return true;
    }

    void abort() {
        if (camp != null) stopTransfer();
        if (owner != null) closeOpenScreen();
        clearState();
    }

    /** An emergency can outweigh losing a cursor stack. Recheck closure before steering. */
    boolean escapeDanger() {
        if (camp != null) stopTransfer();
        cancelDrag();
        boolean closed = closeMenu(true);
        clearState();
        return closed;
    }

    /** Start crafting `executions` batches of `recipe`. For 3x3 recipes, caller must open CraftingScreen first! */
    boolean startCraft(RecipeId recipe, int executions) {
        return startCraft(recipe, executions, false);
    }

    boolean startCraft(RecipeId recipe, int executions, boolean keepScreenOpen) {
        if (isBusy()) return false;
        clearState();
        if (recipe == null || executions <= 0) return false;
        pendingRecipe = recipe;
        pendingRecipeExecs = executions;
        boolean hasCraftScreen = (client.currentScreen instanceof CraftingScreen)
            || (!recipe.needsTable && client.currentScreen instanceof InventoryScreen);
        screenAlreadyOpen = hasCraftScreen;
        needOpenInventory = !recipe.needsTable && !hasCraftScreen;
        closeWhenDone = !keepScreenOpen;
        beginJob();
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
        if (isBusy()) return false;
        clearState();
        if (recipe == null || executions <= 0) return false;
        pendingDynamicRecipe = recipe;
        pendingRecipeExecs = executions;
        boolean hasCraftScreen = (client.currentScreen instanceof CraftingScreen)
            || (!recipe.needsTable() && client.currentScreen instanceof InventoryScreen);
        screenAlreadyOpen = hasCraftScreen;
        needOpenInventory = !recipe.needsTable() && !hasCraftScreen;
        closeWhenDone = !keepScreenOpen;
        beginJob();
        if (tracer != null) {
            tracer.event("gui_craft_start", "recipe", recipe.outputId(), "execs", executions,
                "keepOpen", keepScreenOpen, "alreadyOpen", screenAlreadyOpen);
        }
        return true;
    }

    boolean startTrade(FletcherMenu trade) {
        if (isBusy() || !(client.currentScreen instanceof MerchantScreen screen)
                || screen.getScreenHandler() != trade.handler || client.player.currentScreenHandler != trade.handler) return false;
        clearState();
        merchant = trade;
        closeWhenDone = true;
        beginJob();
        return true;
    }

    boolean trading(FletcherMenu trade) { return merchant != null && merchant == trade; }

    boolean startLootOpenContainer(ChestVisit visit, int tick) {
        if (isBusy() || !(client.currentScreen instanceof GenericContainerScreen screen)
                || client.player.currentScreenHandler != screen.getScreenHandler()) return false;
        CampTransfer transfer = visit.bind(screen.getScreenHandler(), tick);
        if (transfer == null) return false;
        startCampJob(transfer);
        loot = visit;
        return true;
    }

    void releaseLoot(ChestVisit visit) {
        if (loot != visit) return;
        if (isBusy()) abort();
        else acknowledgeDone();
    }

    boolean startCacheTransfer(CacheMode mode, Allowance allowance) {
        if (isBusy() || mode == null || !(client.currentScreen instanceof GenericContainerScreen screen)) return false;
        return startCampJob(new CampTransfer(screen.getScreenHandler(), mode, allowance));
    }

    boolean startFurnaceUnload() {
        return startFurnaceUnload(null);
    }

    boolean startFurnaceUnload(FurnaceBatch.Output output) {
        if (isBusy() || !(client.currentScreen instanceof FurnaceScreen screen)) return false;
        return startCampJob(new CampTransfer(screen.getScreenHandler(), output));
    }

    private boolean startCampJob(CampTransfer transfer) {
        clearState();
        camp = transfer;
        closeWhenDone = true;
        beginJob();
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

    /** Allow only the quench bucket through the fire veto. */
    boolean startWaterRescueSwap() {
        if (!startHotbarSwap(stack -> stack.isOf(Items.WATER_BUCKET))) return false;
        waterRescue = true;
        return true;
    }

    boolean startHotbarSwap(Predicate<ItemStack> pred) {
        return startHotbarSwap(pred, null);
    }

    boolean startHotbarSwap(Predicate<ItemStack> pred, Predicate<Slot> allowed) {
        if (isBusy()) return false;
        clearState();
        pendingSwap = true;
        swapWanted = pred;
        swapAllowed = allowed;
        needOpenInventory = !(client.currentScreen instanceof InventoryScreen);
        closeWhenDone = true;
        beginJob();
        return true;
    }

    /** Start equipping an item matching `pred` into the vanilla offhand slot (PlayerInventory.OFF_HAND_SLOT / slot 45). */
    boolean startEquipOffhand(Predicate<ItemStack> pred) {
        if (isBusy()) return false;
        clearState();
        pendingSwap = true;
        activeEquipOffhandJob = true;
        swapWanted = pred;
        needOpenInventory = !(client.currentScreen instanceof InventoryScreen);
        closeWhenDone = true;
        beginJob();
        return true;
    }

    /** PlayerInventory indices, not screen slot ids. Return replaced gear to the vacated slot. */
    boolean startEquipArmor(int sourceIndex, int armorIndex) {
        if (isBusy() || client.player == null || sourceIndex < 0 || sourceIndex >= 36
                || armorIndex < 36 || armorIndex >= 40
                || (client.currentScreen != null && !(client.currentScreen instanceof InventoryScreen))) return false;
        var handler = client.player.playerScreenHandler;
        if (client.player.currentScreenHandler != handler || !handler.getCursorStack().isEmpty()) return false;
        InventorySwap armor = armorSwap(handler, sourceIndex, armorIndex);
        if (armor == null) return false;
        clearState();
        swap = armor;
        pendingSwap = true;
        needOpenInventory = client.currentScreen == null;
        closeWhenDone = true;
        beginJob();
        return true;
    }

    /** Start loading input + best fuel into an already-open FurnaceScreen. */
    boolean startFurnaceLoad(Item input, int count) {
        return startFurnaceLoad(input, count, false);
    }

    boolean startFurnaceLoad(Item input, int count, boolean keepOpen) {
        return startFurnaceLoad(input, count, keepOpen, UNLIMITED);
    }

    boolean startFurnaceLoad(Item input, int count, boolean keepOpen, Allowance allowance) {
        if (isBusy() || input == null || count <= 0 || !(client.currentScreen instanceof FurnaceScreen screen)) return false;
        clearState();
        furnaceHandler = screen.getScreenHandler();
        furnaceItem = input;
        furnaceCount = count;
        this.allowance = allowance;
        closeWhenDone = !keepOpen;
        beginJob();
        return true;
    }

    /** Start discarding cluttered inventory stacks by hovering each slot and sending vanilla Ctrl+Q (THROW full stack). */
    boolean startDropSlots(List<InventoryTriage.Discard> drops, Supplier<InventoryTriage.Stock> stock) {
        if (isBusy()) return false;
        clearState();
        if (drops == null || drops.isEmpty()) return false;
        pendingDropSlots = drops;
        discardStock = stock;
        discarding = true;
        needOpenInventory = !(client.currentScreen instanceof InventoryScreen);
        closeWhenDone = true;
        beginJob();
        return true;
    }

    /** Start collecting output from an already-open FurnaceScreen. */
    boolean startFurnaceCollect() {
        if (isBusy() || !(client.currentScreen instanceof FurnaceScreen screen)) return false;
        clearState();
        furnaceHandler = screen.getScreenHandler();
        furnaceItem = furnaceHandler.getSlot(2).getStack().getItem();
        furnaceCount = 0;
        closeWhenDone = true;
        beginJob();
        return true;
    }

    /** Handle vanilla DeathScreen respawn with smooth pointer motion. */
    void tickDeathScreen(DeathScreen screen) {
        if (client.currentScreen != screen || !inputAvailable()) {
            pointer.interrupt();
            return;
        }
        ButtonWidget btn = findRespawnButton(screen);
        if (btn == null) return;
        Window win = client.getWindow();
        double scaleX = (double) win.getWidth() / Math.max(1, win.getScaledWidth());
        double scaleY = (double) win.getHeight() / Math.max(1, win.getScaledHeight());
        long now = System.nanoTime();
        if (scaleX <= 0 || scaleY <= 0) return;
        if (!pointer.matches(btn.getX(), btn.getY(), btn.getWidth(), btn.getHeight(), scaleX, scaleY)) {
            pointer.plan(now, client.mouse.getX() / scaleX, client.mouse.getY() / scaleY, btn.getX(), btn.getY(), btn.getWidth(), btn.getHeight(),
                scaleX, scaleY, false, 0, 0, btn.getX() + btn.getWidth() * 0.5, btn.getY() + btn.getHeight() * 0.5);
        }
        pointer.advance(now);
        movePointerTo(pointer.x, pointer.y);
        if (pointer.settled && client.currentScreen == screen && inputAvailable()
                && findRespawnButton(screen) == btn && btn.isMouseOver(pointer.x, pointer.y)) {
            screen.mouseClicked(pointer.x, pointer.y, GLFW_MOUSE_BUTTON_LEFT);
            if (client.currentScreen == screen) screen.mouseReleased(pointer.x, pointer.y, GLFW_MOUSE_BUTTON_LEFT);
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
        if (!checkJob()) return;
        var player = owner;

        jobTicks++;
        if (jobTicks > 480) { fail("gui_timeout"); return; }

        // Step 1: Open inventory if needed
        if (needOpenInventory) {
            if (client.currentScreen == null) {
                if (!inventoryRequested) {
                    inventoryRequested = true;
                    sendKey(GLFW_KEY_E);
                } else if (jobTicks > 15) fail("screen_not_open");
                return;
            }
            if (client.currentScreen instanceof InventoryScreen) {
                needOpenInventory = false;
                screenOpenedBeatPending = true;
            } else {
                if (!canCloseScreen()) { fail(CraftCapacity.FULL); return; }
                if (!closeMenu(false)) { fail("inventory_close_blocked"); return; }
                menu = null;
                return;
            }
        }

        // Step 2: Ensure expected HandledScreen is open
        if (!(client.currentScreen instanceof HandledScreen<?> screen)) {
            if (jobTicks > 15) fail("screen_not_open");
            return;
        }
        if ((camp != null && screen.getScreenHandler() != camp.handler)
                || player.currentScreenHandler != screen.getScreenHandler()
                || (recoveryScreen != null && recoveryScreen != screen)
                || ((pendingSwap || swap != null || discarding) && !(screen instanceof InventoryScreen))) {
            fail("inventory_screen_changed");
            return;
        }
        authorized = true;
        if (pendingThrow != null) {
            if (System.nanoTime() < waitUntilNs) return;
            Item item = pendingThrow.expectedSlot().getItem();
            if (pendingThrow.thrown(screen.getScreenHandler())) {
                throwsConfirmed++;
                if (tracer != null) tracer.event("discard_confirmed", "item", Registries.ITEM.getId(item).getPath(),
                    "count", pendingThrow.slotCount(), "slot", pendingThrow.slot().getIndex());
            } else if (pendingThrow.refilled(screen.getScreenHandler())) {
                // A new pickup took the vacancy. Do not retry the throw or count it as confirmed.
                if (tracer != null) tracer.event("discard_refilled", "slot", pendingThrow.slot().getIndex());
            } else {
                fail("discard_unconfirmed");
                return;
            }
            discarded.record(pendingThrow.expectedSlot(), player.getInventory().count(item), player.getBlockPos(), player.age);
            pendingThrow = null;
        }
        if (jobTicks == 1 && !screenAlreadyOpen) {
            screenOpenedBeatPending = true;
        }

        // Step 3: Build click queue once screen is open & synced
        if (actions.isEmpty() && activeAction == null) {
            ScreenHandler handler = screen.getScreenHandler();
            if (recoveryScreen != null) {
                tickRecovery(handler, player);
                return;
            }
            if (stowing != null) {
                if (System.nanoTime() < waitUntilNs) return;
                if (!stowing.stowed(handler)) {
                    fail("cursor_return_unconfirmed");
                    return;
                }
                stowing = null;
            }
            boolean preparingCraft = craft == null && (pendingRecipe != null || pendingDynamicRecipe != null);
            if (preparingCraft && !(screen instanceof InventoryScreen || screen instanceof CraftingScreen)) {
                fail("craft_screen_changed");
                return;
            }
            if (clearingGrid && System.nanoTime() < waitUntilNs) return;
            if (preparingCraft && screen instanceof CraftingScreen && craftingScreen == null && handler.getRevision() == 0) {
                if (jobTicks > 40) fail("craft_screen_unsynced");
                return;
            }
            if ((preparingCraft || pendingSwap) && !handler.getCursorStack().isEmpty()) {
                stowing = GuiAction.stow(handler, player.getInventory());
                if (stowing == null) fail(CraftCapacity.FULL);
                else actions.add(stowing);
                return;
            }
            if (preparingCraft) {
                if (!prepareCraft(screen)) {
                    fail(craftPreparationFailure(handler, player));
                    return;
                }
                if (screenOpenedBeatPending) {
                    waitUntilNs = System.nanoTime() + randMs(90, 140);
                    screenOpenedBeatPending = false;
                }
            } else if (merchant != null) {
                tickMerchant((MerchantScreen) screen);
            } else if (camp != null) {
                tickCampTransfer();
            } else if (pendingSwap) {
                if (swapWanted != null) {
                    swap = InventorySwap.find(handler, player.getInventory(), swapWanted, activeEquipOffhandJob, swapAllowed);
                    if (swap == null) {
                        if (swapAllowed != null) {
                            finish();
                            return;
                        }
                        fail(activeEquipOffhandJob ? "offhand_item_missing" : "item_not_in_backpack");
                        return;
                    }
                } else if (!swap.intact()) {
                    if (swap.confirmed(handler)) {
                        finish();
                        return;
                    }
                    var best = ArmorKit.bestSwap(player);
                    swap = best == null ? null : armorSwap(handler, best.sourceIndex(), best.armorIndex());
                    if (swap == null) {
                        fail("armor_upgrade_unavailable");
                        return;
                    }
                }
                // A guarded exchange must keep both slots intact until its
                // final check. Use one vanilla number-key transaction.
                swap.enqueue(actions, waterRescue || swapAllowed != null);
                pendingSwap = false;
                if (!waterRescue) waitUntilNs = System.nanoTime() + randMs(85, 130);
            } else if (furnaceHandler != null) {
                if (screen.getScreenHandler() != furnaceHandler || player.currentScreenHandler != furnaceHandler) {
                    fail("furnace_screen_changed");
                    return;
                }
                tickFurnaceTransfer();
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
                if (!waterRescue && closeAfterNs == 0L) {
                    closeAfterNs = now + randMs(100, 150);
                    return;
                }
                if (now < closeAfterNs) return;
                if (swap != null && !swap.confirmed(handler)) {
                    fail("equipment_swap_unconfirmed");
                    return;
                }
                if (craft != null && (!handler.getCursorStack().isEmpty() || !craft.collected())) {
                    if (now - closeAfterNs > 1_000_000_000L) fail("craft_transfer_unconfirmed");
                    return;
                }
                finish();
                return;
            }
        }
    }

    // Vanilla 1.21.4 renders up to seven 88x20 rows at (5,18).
    // Only hit-testable rows on the current page can authorize a trade.
    private static ButtonWidget offerButton(MerchantScreen screen, int row) {
        var layout = (AgentHandledScreenAccess) screen;
        for (var child : Screens.getButtons(screen)) {
            if (child instanceof ButtonWidget b && b.visible && b.active
                    && b.getX() == layout.agent$x() + 5 && b.getY() == layout.agent$y() + 18 + 20 * row
                    && b.getWidth() == 88 && b.getHeight() == 20) return b;
        }
        return null;
    }

    static FletcherMenu.Page page(MerchantScreen screen) {
        var list = (AgentMerchantAccess) screen;
        int rows = 0;
        while (rows < 7 && offerButton(screen, rows) != null) rows++;
        return new FletcherMenu.Page(list.agent$firstOffer(), rows, list.agent$selectedOffer());
    }

    private void tickMerchant(MerchantScreen screen) {
        long now = System.nanoTime();
        if (selectingOffer || now < waitUntilNs || now < closeAfterNs) return;
        var page = page(screen);
        if (!merchant.synced() || page.rows() == 0) {
            if (jobTicks > 40) fail("merchant_offers_unavailable");
            return;
        }
        if (!merchant.handler.getCursorStack().isEmpty()) {
            if (!merchant.hasResult()) { fail("unexpected_trade_cursor"); return; }
            stowing = GuiAction.stow(merchant.handler, owner.getInventory());
            if (stowing == null) fail(CraftCapacity.FULL);
            else actions.add(stowing);
            return;
        }
        if (!merchant.confirm(false)) { fail("trade_unconfirmed"); return; }
        if (closeAfterNs != 0) { finish(); return; }
        offer = merchant.next(page);
        if (offer == null) {
            closeAfterNs = now + randMs(160, 230);
        } else if (merchant.loaded(page, offer)) {
            var slot = merchant.handler.getSlot(2);
            actions.add(new GuiAction(slot, ClickKind.LEFT, slot.getStack().copy(), ItemStack.EMPTY));
        } else {
            selectingOffer = true;
            pointer.reset();
            if (screenOpenedBeatPending) waitUntilNs = now + randMs(110, 180);
        }
        screenOpenedBeatPending = false;
    }

    private void renderOffer(MerchantScreen screen, long now) {
        var page = page(screen);
        var button = offerButton(screen, offer.row() - page.first());
        if (button == null) { fail("trade_row_changed"); return; }
        Window win = client.getWindow();
        double sx = (double) win.getWidth() / Math.max(1, win.getScaledWidth());
        double sy = (double) win.getHeight() / Math.max(1, win.getScaledHeight());
        if (sx <= 0 || sy <= 0) return;
        var layout = (AgentHandledScreenAccess) screen;
        double left = button.getX() + (button.getWidth() - 16) / 2d;
        double top = button.getY() + (button.getHeight() - 16) / 2d;
        if (!pointer.matches(left, top, 16, 16, sx, sy)) {
            var result = merchant.handler.getSlot(2);
            pointer.planTransfer(now, client.mouse.getX() / sx, client.mouse.getY() / sy,
                left, top, sx, sy, layout.agent$x() + result.x + 8, layout.agent$y() + result.y + 8,
                openingReach ? AgentGuiPointer.Reach.OPEN : AgentGuiPointer.Reach.NORMAL);
            openingReach = false;
        }
        pointer.advance(now);
        pointer.observe(now, pointer.x, pointer.y);
        movePointerTo(pointer.x, pointer.y);
        if (!pointer.ready() || !authorized || !selectingOffer || !checkJob()) return;
        if (layout.agent$cursorDragging() || !button.isMouseOver(pointer.x, pointer.y)
                || !page.equals(page(screen)) || !offer.equals(merchant.next(page))) {
            fail("trade_offer_changed");
            return;
        }
        // The visible button lets vanilla select the recipe and stage payment.
        boolean pressed = screen.mouseClicked(pointer.x, pointer.y, GLFW_MOUSE_BUTTON_LEFT);
        if (!authorized || !selectingOffer || !checkJob()) return;
        screen.mouseReleased(pointer.x, pointer.y, GLFW_MOUSE_BUTTON_LEFT);
        if (!pressed || !merchant.loaded(page(screen), offer)) { fail("trade_not_loaded"); return; }
        selectingOffer = false;
        waitUntilNs = now + randMs(88, 140);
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
                actions.add(move.quickAction());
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

    /** Render cadence can differ from the inventory decision tick. */
    void renderFrame() {
        if (state != State.WORKING || pendingThrow != null) return;
        if (!authorized) {
            pauseGesture();
            return;
        }
        if (!checkJob() || !(menu instanceof HandledScreen<?> screen)) return;
        long now = System.nanoTime();
        // Only preview a verified exchange leg. The existing click deadline
        // and all live slot checks still apply after the pointer arrives.
        GuiAction upcoming = activeAction != null ? activeAction : actions.peek();
        boolean exchange = swap != null && !waterRescue && !activeEquipOffhandJob && recoveryScreen == null
            && swapAllowed == null && upcoming != null && upcoming.kind() == ClickKind.LEFT;
        if (now < waitUntilNs && (!exchange || !upcoming.ready(screen.getScreenHandler()))) return;
        if (selectingOffer) {
            renderOffer((MerchantScreen) screen, now);
            return;
        }

        if (activeAction == null) {
            activeAction = actions.poll();
            if (activeAction == null) return;
            actionStartedNs = now;
            pointer.reset();
        }

        Window win = client.getWindow();
        double scaleX = (double) win.getWidth() / Math.max(1, win.getScaledWidth());
        double scaleY = (double) win.getHeight() / Math.max(1, win.getScaledHeight());
        AgentHandledScreenAccess acc = (AgentHandledScreenAccess) screen;
        double slotLeft = acc.agent$x() + activeAction.slot().x;
        double slotTop = acc.agent$y() + activeAction.slot().y;
        boolean sameGeometry = pointer.matches(slotLeft, slotTop, 16, 16, scaleX, scaleY);
        if (stroke != null && sameGeometry) {
            if (!activeAction.ready(screen.getScreenHandler())) {
                resync(screen);
                return;
            }
            GuiAction drag = activeAction;
            if (!advanceDrag(screen, acc, now) && activeAction == drag) fail("craft_drag_interrupted");
            return;
        }
        if (stroke != null) {
            // A resized/repositioned grid invalidates the entire preview, not
            // the recipe. No items have moved until the successful release.
            cancelDrag();
            pointer.reset();
            actionStartedNs = now;
        }
        if (scaleX <= 0 || scaleY <= 0) {
            return;
        }

        GuiAction next = actions.peek();
        Slot toward = activeAction.drag() != null ? activeAction.drag()[1] : next != null ? next.slot() : activeAction.slot();
        double nextX = acc.agent$x() + toward.x + 8.0;
        double nextY = acc.agent$y() + toward.y + 8.0;

        if (!sameGeometry) {
            double x = client.mouse.getX() / scaleX, y = client.mouse.getY() / scaleY;
            boolean precise = activeAction.kind() == ClickKind.THROW_STACK || activeAction.kind() == ClickKind.SWAP;
            if (precise || waterRescue || swap != null || recoveryScreen != null) {
                pointer.plan(now, x, y, slotLeft, slotTop, 16, 16, scaleX, scaleY,
                    precise, pointer.vx * .35, pointer.vy * .35, nextX, nextY);
                if (exchange) pointer.prepareSwap(waitUntilNs);
            } else {
                var reach = openingReach ? AgentGuiPointer.Reach.OPEN
                    : activeAction.kind() == ClickKind.SHIFT_RESULT ? AgentGuiPointer.Reach.QUICK_MOVE
                    : AgentGuiPointer.Reach.NORMAL;
                pointer.planTransfer(now, x, y, slotLeft, slotTop, scaleX, scaleY, nextX, nextY, reach);
            }
            openingReach = false;
        }
        GuiAction action = activeAction;
        pointer.advance(now, win.getScaledWidth(), win.getScaledHeight());
        pointer.observe(now, pointer.x, pointer.y);
        movePointerTo(pointer.x, pointer.y);

        if (now >= waitUntilNs && pointer.ready()) {
            if (!authorized || action != activeAction || !checkJob()) return;
            ScreenHandler handler = screen.getScreenHandler();
            if (acc.agent$cursorDragging() || !sameLayout(acc, action)
                    || acc.agent$slotAt(pointer.x, pointer.y) != action.slot()) {
                fail("inventory_pointer_changed");
                return;
            }
            if (!activeAction.ready(handler) || (action == loadReturn
                    && !action.canReturnViaMerge(handler, client.player.getInventory(), discardStock.get()))
                    || (swap != null && activeAction.slot() == swap.source()
                    && activeAction.cursorCount() == 0 && !swap.ready(handler, swapAllowed))) {
                resync(screen);
                return;
            }
            if (activeAction.slot().hasStack() && !activeAction.slot().canTakeItems(client.player)) {
                fail("inventory_slot_locked");
                return;
            }
            if (activeAction.drag() != null) {
                stroke = pointer.stroke(now, activeAction.drag());
                visitedSlots = 0;
                boolean pressed = screen.mouseClicked(pointer.x, pointer.y, GLFW_MOUSE_BUTTON_RIGHT);
                if (activeAction != action) return;
                if (!pressed || !acc.agent$cursorDragging() || !acc.agent$cursorDragSlots().isEmpty()) {
                    fail("craft_drag_rejected");
                }
                return;
            }
            if (craft != null && activeAction.kind() == ClickKind.SHIFT_RESULT) {
                if (!craft.gridComplete() || !screen.getScreenHandler().getCursorStack().isEmpty()) {
                    resync(screen);
                    return;
                }
                // Vanilla's result arrives from the server, not from local drag prediction.
                if (!craft.matchesOutput(activeAction.slot().getStack())) {
                    if (now - actionStartedNs > 2_000_000_000L) fail("craft_result_missing");
                    return;
                }
                if (!craft.beginCollection(activeAction.slot().getStack())) {
                    fail(CraftCapacity.FULL);
                    return;
                }
            }
            executeClick(screen, activeAction, pointer.x, pointer.y);
            if (state != State.WORKING || action != activeAction) return;
            if (action == loadReturn && !action.exchanged(handler)) {
                fail("cursor_exchange_unconfirmed");
                return;
            }
            if (activeAction == stowing) {
                if (!stowing.stowed(handler)) {
                    fail("cursor_return_unconfirmed");
                    return;
                }
                if (!handler.getCursorStack().isEmpty()) {
                    stowing = GuiAction.stow(handler, client.player.getInventory());
                    if (stowing == null) { fail(CraftCapacity.FULL); return; }
                    actions.addFirst(stowing);
                } else stowing = null;
            }
            // The transfer already includes confirmation at the destination.
            // Start the next reach promptly. A second tap has no travel time.
            if (activeAction.kind() == ClickKind.THROW_STACK) {
                waitUntilNs = now + randMs(110, 165);
            } else if (next != null && swap == null && recoveryScreen == null) {
                waitUntilNs = now + (next.slot() == action.slot() ? randMs(116, 188) : randMs(0, 30));
            } else {
                waitUntilNs = now + (action.kind() == ClickKind.SHIFT_RESULT ? randMs(92, 185) : randMs(70, 168));
            }
            activeAction = null;
        }
    }

    private boolean permitsClick(GuiAction action) {
        if (merchant != null) return action == stowing || action.kind() == ClickKind.LEFT
            && action.slot() == merchant.handler.getSlot(2) && merchant.take(page((MerchantScreen) menu), offer);
        if (camp != null) return camp.permits(action);
        if (furnaceHandler == null || furnaceCount == 0 || action.cursorCount() == 0 || action.slot().id >= 3)
            return true;
        var item = action.expectedCursor().getItem();
        int held = furnaceStock(client.player.getInventory(), item) + action.cursorCount();
        int spend = action.kind() == ClickKind.RIGHT ? 1 : action.cursorCount();
        return allowance.free(item, held) >= spend;
    }

    private void executeClick(HandledScreen<?> screen, GuiAction action, double x, double y) {
        if (!authorized || activeAction != action || !permitsClick(action)) {
            fail("inventory_authority_changed");
            return;
        }
        if (client.interactionManager == null || client.player == null) {
            fail("inventory_input_unavailable");
            return;
        }
        if (action.kind() == ClickKind.SWAP) {
            client.interactionManager.clickSlot(screen.getScreenHandler().syncId, action.slot().id,
                swap.target().getIndex(), net.minecraft.screen.slot.SlotActionType.SWAP, client.player);
            return;
        }
        if (action.kind() == ClickKind.THROW_STACK) {
            if (recoveryScreen != null && canCloseScreen()) return;
            if (discardStock == null || !InventoryTriage.stillDisposable(client.player.getInventory(),
                    discardStock.get(), action.slot().getIndex())) {
                resync(screen); // Retire this preview and continue with the remaining candidates.
                return;
            }
            client.interactionManager.clickSlot(screen.getScreenHandler().syncId, action.slot().id, 1,
                net.minecraft.screen.slot.SlotActionType.THROW, client.player);
            if (activeAction != action) return;
            if (!action.thrown(screen.getScreenHandler())) {
                fail("discard_rejected");
                return;
            }
            pendingThrow = action;
            return;
        }
        if (action.kind() == ClickKind.SHIFT_RESULT) {
            if (craftingScreen != null) {
                if (!((AgentCraftClick) screen).agent$shiftClick(action.slot(), x, y) && activeAction == action) {
                    fail("craft_shift_rejected");
                }
                return;
            }
            // Fallback for FurnaceScreen / non-craft shift-click: quick-move via InteractionManager
            client.interactionManager.clickSlot(screen.getScreenHandler().syncId, action.slot().id, 0,
                net.minecraft.screen.slot.SlotActionType.QUICK_MOVE, client.player);
            return;
        }
        int button = action.kind() == ClickKind.RIGHT ? GLFW_MOUSE_BUTTON_RIGHT : GLFW_MOUSE_BUTTON_LEFT;
        boolean pressed = screen.mouseClicked(x, y, button);
        // An empty-hand pickup commits on press. With a held stack vanilla
        // starts a preview even for a single placement, and commits on release.
        AgentHandledScreenAccess acc = (AgentHandledScreenAccess) screen;
        if (!pressed || !authorized || activeAction != action || !checkJob()
                || !sameLayout(acc, action) || acc.agent$slotAt(x, y) != action.slot()
                || action.cursorCount() > 0 && (!acc.agent$cursorDragging()
                    || !acc.agent$cursorDragSlots().isEmpty() || !action.ready(screen.getScreenHandler())
                    || !permitsClick(action))) {
            cancelPreview(acc);
            if (isBusy() && activeAction == action) fail("inventory_click_rejected");
            return;
        }
        if (!screen.mouseReleased(x, y, button) && activeAction == action) fail("inventory_release_rejected");
    }

    private void movePointerTo(double guiX, double guiY) {
        Window win = client.getWindow();
        // GLFW cursor positions use window units, not HiDPI framebuffer pixels.
        double rawX = guiX * win.getWidth() / Math.max(1.0, win.getScaledWidth());
        double rawY = guiY * win.getHeight() / Math.max(1.0, win.getScaledHeight());
        if (!MacCapture.enabled()) glfwSetCursorPos(win.getHandle(), rawX, rawY);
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
            if (!canCloseScreen()) { fail(CraftCapacity.FULL); return; }
            closed = loot == null ? closeMenu(false) : loot.close(camp, () -> closeMenu(false));
            if (!closed) { fail("inventory_close_blocked"); return; }
        }
        if (tracer != null) {
            boolean skipped = (discarding && throwsConfirmed == 0) || (swap != null && swap.source() == swap.target());
            tracer.event(skipped ? "gui_job_skipped" : "gui_job_done",
                "closed", closed, "screen", scr);
        }
        if (loot != null && !closed) loot.cancel("container closure unconfirmed");
        state = recoveryScreen != null && (pendingRecipe != null || pendingDynamicRecipe != null) ? State.FAILED : State.DONE;
        closeWhenDone = false;
    }

    private void fail(String reason) {
        if (camp != null) stopTransfer();
        if (loot != null) loot.cancel(reason);
        cancelDrag();
        failReason = reason;
        if (tracer != null) {
            tracer.event("gui_job_fail", "reason", reason);
        }
        actions.clear();
        activeAction = null;
        state = State.FAILED;
        authorized = false;
        if (owner != null && !reason.equals("inventory_close_blocked")) closeMenu(false);
    }

    private String craftPreparationFailure(ScreenHandler handler, ClientPlayerEntity player) {
        if (!(handler instanceof AbstractCraftingScreenHandler grid)) return "craft_screen_changed";
        if (!CraftCapacity.canClose(handler, player.getInventory())) return CraftCapacity.FULL;
        if (grid.getInputSlots().stream().anyMatch(Slot::hasStack)) return "craft_grid_not_cleared";
        CraftCapacity stock = new CraftCapacity(player.getInventory());
        var allocation = pendingRecipe != null ? CraftGestures.allocate(stock, pendingRecipe, pendingRecipeExecs)
            : CraftGestures.allocate(stock, pendingDynamicRecipe, pendingRecipeExecs);
        if (allocation == null) return "ingredients_changed";
        return allocation.storeResult(stock) ? "craft_grid_unavailable" : CraftCapacity.FULL;
    }

    private boolean prepareCraft(HandledScreen<?> screen) {
        if (!(screen.getScreenHandler() instanceof AbstractCraftingScreenHandler handler)
                || !handler.getCursorStack().isEmpty()) return false;
        if (craftingScreen == null) craftingScreen = screen;
        if (!CraftCapacity.canClose(handler, client.player.getInventory())) return false;
        if (!clearingGrid) {
            // Shift-moving a previous recipe's remainders can merge into any source.
            // Only snapshot the inventory once the grid has actually been cleared.
            for (Slot slot : handler.getInputSlots()) {
                if (slot.hasStack()) actions.add(new GuiAction(slot, ClickKind.SHIFT_RESULT, slot.getStack().copy(), ItemStack.EMPTY));
            }
            if (!actions.isEmpty()) {
                clearingGrid = true;
                return true;
            }
        }
        craft = pendingRecipe != null
            ? CraftGestures.plan(handler, client.player.getInventory(), pendingRecipe, pendingRecipeExecs)
            : CraftGestures.plan(handler, client.player.getInventory(), pendingDynamicRecipe, pendingRecipeExecs);
        if (craft == null) return false;
        actions.addAll(craft.actions);
        return true;
    }

    private boolean sameLayout(AgentHandledScreenAccess acc, GuiAction action) {
        Window win = client.getWindow();
        return pointer.matches(acc.agent$x() + action.slot().x, acc.agent$y() + action.slot().y, 16, 16,
            (double) win.getWidth() / Math.max(1, win.getScaledWidth()),
            (double) win.getHeight() / Math.max(1, win.getScaledHeight()));
    }

    private boolean advanceDrag(HandledScreen<?> screen, AgentHandledScreenAccess acc, long now) {
        ScreenHandler handler = screen.getScreenHandler();
        if (!acc.agent$cursorDragging()) return false;
        GuiAction action = activeAction;
        Slot[] path = action.drag();
        Set<Slot> selected = acc.agent$cursorDragSlots();
        while (stroke.sample(now)) {
            Slot hit = acc.agent$slotAt(stroke.x, stroke.y);
            if (visitedSlots < path.length && hit == path[visitedSlots]) visitedSlots++;
            else if (visitedSlots == 0 || hit != path[visitedSlots - 1]) return false;
            if (!screen.mouseDragged(stroke.x, stroke.y, GLFW_MOUSE_BUTTON_RIGHT,
                    stroke.x - pointer.x, stroke.y - pointer.y) || action != activeAction
                    || !selected.contains(hit) || selected.size() != visitedSlots) return false;
            pointer.x = stroke.x;
            pointer.y = stroke.y;
        }
        pointer.observe(now, pointer.x, pointer.y);
        movePointerTo(pointer.x, pointer.y);
        if (!authorized || activeAction != action || stroke == null) return true;
        if (!stroke.finished()) return true;
        if (!checkJob() || visitedSlots != path.length || !sameLayout(acc, action)
                || !action.canReleaseDrag(handler, acc, pointer.x, pointer.y)) return false;
        if (!screen.mouseReleased(pointer.x, pointer.y, GLFW_MOUSE_BUTTON_RIGHT)
                || activeAction != action || acc.agent$cursorDragging() || !action.dragApplied(handler)) return false;
        stroke = null;
        activeAction = null;
        waitUntilNs = now + randMs(38, 84);
        return true;
    }

    private void cancelDrag() {
        if (stroke == null) return;
        stroke = null;
        // A release can commit QUICK_CRAFT. No physical button was pressed,
        // so discard only our own local preview. Vanilla clears the cancel
        // flag on the next press.
        cancelPreview((AgentHandledScreenAccess) craftingScreen);
    }

    static void cancelPreview(AgentHandledScreenAccess acc) {
        if (!acc.agent$cursorDragging()) return;
        acc.agent$cursorDragSlots().clear();
        acc.agent$setCursorDragging(false);
        acc.agent$setCancelNextRelease(true);
    }

    static boolean matchesSymbol(ItemStack stack, char sym, Item lockedSpecies) {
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

    // Rebuild only uncommitted work. A result click is never replayed, even
    // if later inventory corrections prevent us from confirming its output.
    private void resync(HandledScreen<?> screen) {
        if (activeAction.kind() == ClickKind.THROW_STACK) {
            if (tracer != null) tracer.event("discard_skipped", "slot", activeAction.slot().getIndex());
            activeAction = null;
            return;
        }
        if (recoveryScreen != null) {
            actions.clear();
            activeAction = null;
            return;
        }
        if ((craft != null && craft.collectionStarted()) || pendingRecipe == null && pendingDynamicRecipe == null && swap == null && !pendingSwap) {
            fail("inventory_slot_changed");
            return;
        }
        if (++resyncs > MAX_RESYNCS) {
            fail("inventory_unstable");
            return;
        }
        if (tracer != null) {
            JsonObject event = new JsonObject();
            event.addProperty("slot", activeAction.slot().id);
            event.addProperty("expected", activeAction.slotCount());
            event.addProperty("actual", activeAction.slot().getStack().getCount());
            event.addProperty("cursor", screen.getScreenHandler().getCursorStack().getCount());
            event.addProperty("attempt", resyncs);
            tracer.event("gui_resync", event);
        }
        cancelDrag();
        pointer.reset();
        ScreenHandler handler = screen.getScreenHandler();
        // A pickup can occupy a vacancy while the cursor is away. Only
        // redirect returns to storage, never an equipment destination.
        boolean displaced = swap != null && swap.source() == activeAction.slot();
        if ((craft != null || displaced) && activeAction.slot().inventory == client.player.getInventory()
                && (activeAction.slotCount() == 0 || ItemStack.areItemsAndComponentsEqual(activeAction.expectedSlot(), activeAction.expectedCursor()))
                && activeAction.cursorCount() > 0
                && GuiAction.matches(handler.getCursorStack(), activeAction.expectedCursor(), activeAction.cursorCount())) {
            stowing = GuiAction.stow(handler, client.player.getInventory());
            if (stowing == null) {
                fail(CraftCapacity.FULL);
                return;
            }
            if (displaced) swap = swap.returningTo(stowing.slot());
            activeAction = stowing;
            actionStartedNs = System.nanoTime();
            return;
        }
        actions.clear();
        activeAction = null;
        craft = null;
        clearingGrid = false;
        stowing = null;
        if (swap != null) pendingSwap = true;
    }

    private InventorySwap armorSwap(ScreenHandler handler, int sourceIndex, int armorIndex) {
        Slot source = null, target = null;
        for (Slot slot : handler.slots) {
            if (slot.inventory != client.player.getInventory()) continue;
            if (slot.getIndex() == sourceIndex) source = slot;
            if (slot.getIndex() == armorIndex) target = slot;
        }
        if (source == null || target == null || source.getStack().getCount() != 1
                || !target.canInsert(source.getStack()) || !target.canTakeItems(client.player)) return null;
        return new InventorySwap(source, target);
    }

    private void planDropSlotsActions(HandledScreen<?> screen, List<InventoryTriage.Discard> drops) {
        ScreenHandler handler = screen.getScreenHandler();
        var inv = client.player.getInventory();
        for (var drop : drops) {
            if (drop.index() < 0 || drop.index() >= PlayerInventory.MAIN_SIZE || drop.expected().isEmpty()) continue;
            for (Slot s : handler.slots) {
                if (s.inventory == inv && s.getIndex() == drop.index() && s.hasStack()) {
                    var preview = drop.beforePreview(inv, discardStock.get());
                    if (preview != null) actions.add(preview.action(s));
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

    FurnaceBatch readFurnace(FurnaceScreenHandler handler) {
        if (!(client.currentScreen instanceof FurnaceScreen screen) || screen.getScreenHandler() != handler
                || client.player.currentScreenHandler != handler) return null;
        AgentFurnaceSync sync = (AgentFurnaceSync) handler;
        if (!sync.agent$furnaceContentsSynced()) return null;
        ItemStack fuel = handler.getSlot(1).getStack();
        int recipe = sync.agent$furnaceRecipeTicks();
        return new FurnaceBatch(handler.getSlot(0).getStack().getCount(), handler.getSlot(2).getStack().getCount(),
            sync.agent$furnaceBurnTicks(), fuel.getCount() * client.world.getFuelRegistry().getFuelTicks(fuel),
            sync.agent$furnaceCookTicks(), recipe > 0 ? recipe : 200);
    }

    private void tickFurnaceTransfer() {
        FurnaceBatch batch = readFurnace(furnaceHandler);
        if (batch == null) return;
        long now = System.nanoTime();
        if (furnaceCount == 0 && furnaceTake == null) {
            Slot output = furnaceHandler.getSlot(2);
            if (!output.hasStack() || !output.getStack().isOf(furnaceItem)) {
                fail("furnace_output_changed");
                return;
            }
            furnaceTake = batch;
            furnaceBefore = countItem(client.player, furnaceItem);
            actions.add(new GuiAction(output, ClickKind.SHIFT_RESULT, output.getStack().copy(), ItemStack.EMPTY));
        } else if (furnaceCount > 0 && furnaceLoad == null) {
            furnaceBefore = countItem(client.player, furnaceItem);
            furnaceLoad = planFurnaceLoad(batch);
            if (furnaceLoad == null) {
                fail("furnace_load_unavailable");
                return;
            }
        } else {
            if (closeAfterNs == 0) closeAfterNs = now + randMs(160, 230);
            if (now < closeAfterNs) return;
            int carried = countItem(client.player, furnaceItem);
            boolean confirmed = furnaceLoad != null
                ? (batch.raw() == 0 || furnaceHandler.getSlot(0).getStack().isOf(furnaceItem))
                    && batch.confirmsLoad(furnaceLoad, furnaceBefore, carried)
                : batch.confirmsTake(furnaceTake, furnaceBefore, carried);
            if (confirmed && furnaceHandler.getCursorStack().isEmpty()) finish();
            else if (now - closeAfterNs > 1_000_000_000L) fail("furnace_transfer_unconfirmed");
            return;
        }
        waitUntilNs = now + randMs(95, 145);
        screenOpenedBeatPending = false;
    }

    private FurnaceBatch.Load planFurnaceLoad(FurnaceBatch batch) {
        Slot input = furnaceHandler.getSlot(0), fuel = furnaceHandler.getSlot(1);
        if (input.hasStack() && !input.getStack().isOf(furnaceItem)) return null;
        Slot source = null, fuelSource = null;
        boolean makingCharcoal = furnaceItem.getRegistryEntry().isIn(ItemTags.LOGS);
        int fuelRank = 0, fuelTicks = 0;
        for (Slot slot : furnaceHandler.slots) {
            if (slot.inventory != client.player.getInventory() || !slot.hasStack()) continue;
            ItemStack stack = slot.getStack();
            if (stack.isOf(furnaceItem)) {
                if (source == null || stack.getCount() > source.getStack().getCount()) source = slot;
                continue; // never spend the requested input as fuel (e.g. logs for charcoal)
            }
            if (makingCharcoal && stack.isOf(Items.CHARCOAL)) continue;
            if (allowance.free(stack.getItem(), furnaceStock(client.player.getInventory(), stack.getItem())) <= 0) continue;
            if (fuel.hasStack() && !ItemStack.areItemsAndComponentsEqual(stack, fuel.getStack())) continue;
            int rank = fuelRank(stack);
            if (rank == 0 || rank < fuelRank) continue;
            int ticks = client.world.getFuelRegistry().getFuelTicks(stack);
            if (ticks > 0 && (rank > fuelRank || stack.getCount() > fuelSource.getStack().getCount())) {
                fuelRank = rank;
                fuelSource = slot;
                fuelTicks = ticks;
            }
        }
        return queueFurnaceLoad(batch, furnaceCount, source, input, fuelSource, fuel, fuelTicks,
            (item, ignored) -> allowance.free(item, furnaceStock(client.player.getInventory(), item)), actions);
    }

    static FurnaceBatch.Load queueFurnaceLoad(FurnaceBatch batch, int requested, Slot source, Slot input,
            Slot fuelSource, Slot fuel, int fuelTicks, Allowance allowance, ArrayDeque<GuiAction> actions) {
        int availableFuel = fuelSource == null ? 0 : Math.min(available(fuelSource, allowance),
            fuel.getMaxItemCount(fuelSource.getStack()) - fuel.getStack().getCount());
        var plan = batch.plan(requested, source == null ? 0 : available(source, allowance), availableFuel, fuelTicks);
        if (plan == null) return null;
        // Fill fuel first so it cannot burn away underneath a sequence of split clicks.
        if (plan.fuel() > 0) moveIntoFurnace(fuelSource, fuel, plan.fuel(), input.hasStack(), actions);
        if (plan.input() > 0) moveIntoFurnace(source, input, plan.input(), false, actions);
        return plan;
    }

    private static int available(Slot slot, Allowance allowance) {
        var stack = slot.getStack();
        return Math.min(stack.getCount(), allowance.free(stack.getItem(), stack.getCount()));
    }

    private static void moveIntoFurnace(Slot source, Slot destination, int amount, boolean refueling,
                                        ArrayDeque<GuiAction> actions) {
        ItemStack stack = source.getStack().copy();
        int count = stack.getCount(), stored = destination.getStack().getCount();
        int half = (count + 1) / 2;
        int held = amount <= half ? half : count;
        actions.add(new GuiAction(source, held == half ? ClickKind.RIGHT : ClickKind.LEFT, stack, ItemStack.EMPTY));
        if (held - amount <= amount || refueling) {
            while (held > amount) {
                actions.add(new GuiAction(source, ClickKind.RIGHT, stack, count - held, held));
                held--;
            }
            actions.add(new GuiAction(destination, ClickKind.LEFT, stack, stored, held));
        } else {
            for (int i = 0; i < amount; i++) {
                actions.add(new GuiAction(destination, ClickKind.RIGHT, stack, stored + i, held - i));
            }
            actions.add(new GuiAction(source, ClickKind.LEFT, stack, count - held, held - amount));
        }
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

    private static int fuelRank(ItemStack stack) {
        if (stack.isOf(Items.COAL) || stack.isOf(Items.CHARCOAL)) return 4;
        if (stack.isIn(ItemTags.PLANKS)) return 3;
        if (stack.isIn(ItemTags.LOGS)) return 2;
        return stack.isOf(Items.STICK) ? 1 : 0;
    }

    static int countFuelUnits(ClientPlayerEntity player) {
        int ticks = 0;
        var fuels = player.getWorld().getFuelRegistry();
        for (int i = 0; i < 36; i++) {
            ItemStack stack = player.getInventory().getStack(i);
            if (!stack.isEmpty() && fuelRank(stack) > 0) ticks += fuels.getFuelTicks(stack) * stack.getCount();
        }
        return ticks / 200;
    }

    // One emergency serving has to fit in one load, even if the same
    // remaining fuel allowance is visible through several stacks.
    static int singleLoadFuel(Inventory pack, Allowance allowance, java.util.function.ToIntFunction<ItemStack> burn) {
        int ticks = 0;
        for (int i = 0; i < Math.min(PlayerInventory.MAIN_SIZE, pack.size()); i++) {
            ItemStack stack = pack.getStack(i);
            if (stack.isEmpty() || fuelRank(stack) == 0) continue;
            int units = Math.min(stack.getCount(), allowance.free(stack.getItem(), furnaceStock(pack, stack.getItem())));
            ticks = Math.max(ticks, burn.applyAsInt(stack) * units);
        }
        return ticks / 200;
    }

    // Upper bound only. A change of input can waste even a whole cook.
    static int reservedCooks(Inventory pack, java.util.function.ToIntFunction<ItemStack> burn) {
        int cooks = 0;
        var empty = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        for (int i = 0; i < Math.min(PlayerInventory.MAIN_SIZE, pack.size()); i++) {
            var stack = pack.getStack(i);
            if (stack.isEmpty() || fuelRank(stack) == 0) continue;
            int heat = burn.applyAsInt(stack);
            if (heat <= 0) continue;
            if (stack.isIn(ItemTags.LOGS)) heat = RecipeId.PLANKS.batch * FurnaceBatch.PLANK_TICKS;
            var load = empty.plan(64, 64, stack.getCount(), heat);
            if (load != null) cooks += load.input();
            if (cooks >= 64) return 64;
        }
        return cooks;
    }

    /** Price a one-shot idle permission, not an explicit smelting order.
     * An intervening pickup, unload or menu can use up the previous flame.
     * Reuse the single-load planner and debit only a scratch pack. */
    static boolean coldLoads(PlayerInventory pack, Item[] inputs, int needed,
                             java.util.function.ToIntFunction<ItemStack> burn) {
        var stock = new CraftCapacity(pack);
        var cold = new FurnaceBatch(0, 0, 0, 0, 0, 200);
        int previousLogs = Integer.MAX_VALUE;
        for (Item input : inputs) {
            while (needed > 0) {
                int raw = -1, available = 0, fuel = -1, priority = 0, heat = 0, logs = 0, planks = 0;
                // Furnace menus visit the backpack before the hotbar.
                for (int n = 0; n < PlayerInventory.MAIN_SIZE; n++) {
                    int i = (n + 9) % PlayerInventory.MAIN_SIZE;
                    int count = stock.count(i);
                    if (count == 0) continue;
                    var stack = stock.stack(i);
                    if (stack.isOf(input)) {
                        if (raw < 0 || count > stock.count(raw)) raw = i;
                        available += count;
                        continue;
                    }
                    int rank = fuelRank(stack);
                    if (rank == 0) continue;
                    int ticks = burn.applyAsInt(stack);
                    if (ticks <= 0) continue;
                    if (stack.isIn(ItemTags.LOGS)) logs += count;
                    if (stack.isIn(ItemTags.PLANKS)) planks += count;
                    if (fuel < 0 || rank > priority || rank == priority && count > stock.count(fuel)) {
                        priority = rank;
                        fuel = i;
                        heat = ticks;
                    }
                }
                if (raw < 0) break;
                if (fuel < 0) return false;
                // prepareSmeltFuel asks for one plank recipe at a time,
                // based on this raw type alone. A log cannot also be fuel.
                if (priority < 4 && FurnaceBatch.needsPlanks(Math.min(needed, available), logs, planks, false, 0)) {
                    if (logs >= previousLogs) return false;
                    previousLogs = logs;
                    var craft = CraftGestures.allocate(stock, RecipeId.PLANKS, 1);
                    if (craft == null || !craft.storeResult(stock)) return false;
                    continue;
                }
                var load = cold.plan(needed, stock.count(raw), stock.count(fuel), heat);
                if (load == null) return false;
                stock.consume(raw, load.input());
                stock.consume(fuel, load.fuel());
                needed -= load.input();
                if (needed == 0) return true;
            }
        }
        return false;
    }

    static int furnaceStock(Inventory pack, Item item) {
        int count = 0;
        for (int i = 0; i < Math.min(PlayerInventory.MAIN_SIZE, pack.size()); i++) {
            var stack = pack.getStack(i);
            if (stack.isOf(item)) count += stack.getCount();
        }
        return count;
    }

    static boolean needsFuelPlanks(ClientPlayerEntity player, Item input, int requested, int paidTicks) {
        var fuels = player.getWorld().getFuelRegistry();
        int planks = 0, logs = 0;
        boolean cookingLogs = input.getRegistryEntry().isIn(ItemTags.LOGS);
        for (int i = 0; i < 36; i++) {
            ItemStack stack = player.getInventory().getStack(i);
            if (stack.isEmpty() || !fuels.isFuel(stack)) continue;
            if (stack.isOf(Items.COAL) || !cookingLogs && stack.isOf(Items.CHARCOAL)) return false;
            if (stack.isIn(ItemTags.LOGS)) logs += stack.getCount();
            if (stack.isIn(ItemTags.PLANKS)) planks += stack.getCount();
        }
        return FurnaceBatch.needsPlanks(requested, logs, planks, cookingLogs, paidTicks);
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
