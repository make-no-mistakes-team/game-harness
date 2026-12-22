package io.gameharness.player;

import io.gameharness.player.mixin.WorkshopOrigin;
import io.gameharness.player.mixin.WorkshopPointer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.screen.AbstractCraftingScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;

/** Execute a single paid recipe using ordinary, individually verified slot
 * actions. The game supplies the result. Losing the screen invalidates all
 * pending clicks, even if another instance uses the same slot numbers. */
public final class Workshop {
    private static final Policy EMPTY = new Policy(0,List.of(),java.util.Set.of(),Map.of(),Map.of());
    private record Click(Slot slot, int button, ItemStack before, ItemStack cursor, ItemStack after, ItemStack carried) {
        boolean valid(AbstractCraftingScreenHandler handler) {
            return ItemStack.areEqual(slot.getStack(),before) && ItemStack.areEqual(handler.getCursorStack(),cursor);
        }
        boolean applied(AbstractCraftingScreenHandler handler) {
            return ItemStack.areEqual(slot.getStack(),after) && ItemStack.areEqual(handler.getCursorStack(),carried);
        }
    }

    private final ArrayDeque<Click> pending = new ArrayDeque<>();
    private HandledScreen<?> screen;
    private AbstractCraftingScreenHandler grid;
    private Provision.Recipe batch;
    private Click previous;
    private Exchange exchange;
    private record Exchange(Slot source,Slot destination,ItemStack from,ItemStack to) {
        boolean consistent(boolean issued) {
            return ItemStack.areEqual(source.getStack(),issued ? to : from)
                && ItemStack.areEqual(destination.getStack(),issued ? from : to);
        }
    }
    private int started, lastClick, life, visit, baseline;
    private int collected = -1;
    private Slot aiming;
    private HandMotion path;
    private int pointerX, pointerY;
    private boolean visible, arrived, revoked;
    private String status = "idle";
    private Policy grant;

    public boolean busy() { return screen != null; }
    public String status() { return status; }
    public void cancel() { revoked = true; }

    public void reset() {
        pending.clear();
        previous = null;
        exchange = null;
        aiming = null;
        path = null;
        batch = null;
        grant = null;
        visible = arrived = revoked = false;
        screen = null;
        grid = null;
        collected = -1;
        status = "idle";
    }

    private void close(MinecraftClient client,String result) {
        boolean owned = busy() && screen == client.currentScreen && client.player != null
            && grid == client.player.currentScreenHandler;
        reset();
        status = result;
        // Vanilla's close transaction reconciles in-flight ingredients.
        // Never send an outside click or continue into another player's UI.
        if (owned) client.player.closeHandledScreen();
    }

    /** True only when the item can be selected without a menu. */
    public static boolean onBelt(MinecraftClient client,String item) {
        if (client.player==null || item==null || item.isEmpty()) return false;
        for (int i=0;i<9;i++) if (item.equals(id(client.player.getInventory().getStack(i)))) return true;
        return false;
    }

    /** Use the vanilla number-key exchange. Moving the cursor to the source
     * is cancellable and the subsequent exchange never holds a carried stack. */
    public boolean stage(MinecraftClient client,Scene scene,String item,Policy policy) {
        if (busy() || client.player==null || item==null || item.isEmpty() || policy==null
                || client.currentScreen!=null || client.getOverlay()!=null || unsafe(scene) || onBelt(client,item)
                || client.player.currentScreenHandler!=client.player.playerScreenHandler) return false;
        var pack = client.player.getInventory();
        var handler = client.player.playerScreenHandler;
        if (!handler.getCursorStack().isEmpty() || handler.getInputSlots().stream().anyMatch(Slot::hasStack)) return false;
        Slot source = null, destination = null;
        int best = Integer.MAX_VALUE;
        for (var slot : handler.slots) {
            if (slot.inventory!=pack || !slot.isEnabled() || slot.getIndex()>=36) continue;
            var old = slot.getStack();
            if (slot.getIndex()>=9) {
                if (item.equals(id(old)) && slot.canTakeItems(client.player)) source = slot;
                continue;
            }
            int penalty = old.isEmpty() ? 0 : old.isDamageable() || id(old).equals("shield") ? 10 : 1;
            if (slot.getIndex()==pack.selectedSlot && !old.isEmpty()) penalty += 20;
            if (penalty<best) {
                destination = slot;
                best = penalty;
            }
        }
        if (source==null || destination==null) return false;
        var menu = new InventoryScreen(client.player);
        client.setScreen(menu);
        if (client.currentScreen!=menu || client.player.currentScreenHandler!=handler) return false;
        reset();
        grid = handler;
        screen = menu;
        grant = policy;
        life = scene.life();
        visit = scene.visit();
        started = lastClick = scene.tick();
        exchange = new Exchange(source,destination,source.getStack().copy(),destination.getStack().copy());
        status = "moving "+item+" to hotbar";
        return true;
    }

    private void tickExchange(MinecraftClient client,int tick) {
        if (!grid.getCursorStack().isEmpty() || tick-started>30) {
            close(client,"hotbar exchange interrupted");
        } else if (collected>=0) {
            if (tick-collected>=3 && exchange.consistent(true)) close(client,"hotbar ready");
            else if (tick-collected>10) close(client,"check hotbar exchange");
        } else if (!exchange.consistent(false)) {
            close(client,"changed hotbar");
        } else if (atTarget(client,exchange.source())) {
            client.interactionManager.clickSlot(grid.syncId,exchange.source().id,
                exchange.destination().getIndex(),SlotActionType.SWAP,client.player);
            collected = tick;
        }
    }

    public void tick(MinecraftClient client, Scene scene, String recipe) {
        tick(client,scene,recipe,busy() ? grant : EMPTY);
    }

    public void tick(MinecraftClient client, Scene scene, String recipe, Policy policy) {
        if (client.player == null || client.interactionManager == null || !client.player.isAlive()) {
            reset();
            return;
        }
        if (!busy()) {
            if (recipe != null) begin(client,scene,recipe,policy);
            return;
        }
        int tick = scene.tick();
        if (client.currentScreen != screen || grid != client.player.currentScreenHandler
                || scene.life() != life || scene.visit()!=visit) {
            reset();
            status = "workstation changed";
            return;
        }
        if (revoked || unsafe(scene) || policy == null || (exchange == null && !policy.permits("craft"))
                || !policy.forbidden().equals(grant.forbidden()) || !policy.reserve().equals(grant.reserve())
                || tick-started>180 || tick<started) {
            close(client,"inventory action interrupted, reconcile stock");
            return;
        }
        if (exchange!=null) {
            tickExchange(client,tick);
            return;
        }
        if (collected >= 0) {
            if (tick-collected < 3) return;
            if (count(client,batch.result()) >= baseline + batch.yield() && grid.getCursorStack().isEmpty()
                    && grid.getInputSlots().stream().noneMatch(Slot::hasStack)) {
                close(client,"collected "+batch.result());
            } else if (tick-collected > 12) close(client,"unconfirmed craft, check stock");
            return;
        }
        if (previous != null) {
            if (!previous.applied(grid)) {
                if (tick-lastClick>8) close(client,"transfer not confirmed");
                return;
            }
            previous = null;
        }
        Click next = pending.peekFirst();
        Slot target = next == null ? grid.getOutputSlot() : next.slot();
        if (!target.isEnabled() || next != null && !next.valid(grid)) {
            close(client,"inventory changed before click");
            return;
        }
        if (!atTarget(client,target)) return;
        if (next == null) {
            if (!readyToCollect()) {
                if (tick-lastClick>24) close(client,"recipe result not confirmed");
                return;
            }
            // Every input contains exactly one unit. Shift-click can pay for
            // exactly one batch. Never repeat an ambiguous result click.
            client.interactionManager.clickSlot(grid.syncId,target.id,0,SlotActionType.QUICK_MOVE,client.player);
            collected = tick;
            status = "verifying "+batch.result();
        } else {
            client.interactionManager.clickSlot(grid.syncId,target.id,next.button(),SlotActionType.PICKUP,client.player);
            previous = pending.removeFirst();
            lastClick = tick;
        }
        path = null;
        aiming = null;
        arrived = false;
    }

    private static boolean unsafe(Scene scene) {
        return !scene.grounded() || scene.hurt() || scene.burning() || scene.wet() || scene.using()
            || scene.contacts().stream().anyMatch(c -> c.hostile() && (c.attacking()
                || c.position().distance(scene.position()) < 8));
    }

    private static int count(MinecraftClient client,String item) {
        int count = 0;
        for (var stack : client.player.getInventory().main) if (item.equals(id(stack))) count += stack.getCount();
        return count;
    }

    private static String id(ItemStack stack) {
        return stack.isEmpty() ? "" : Registries.ITEM.getId(stack.getItem()).getPath();
    }

    private void begin(MinecraftClient client, Scene scene, String item, Policy policy) {
        reset();
        var recipe = Provision.recipe(item);
        if (recipe == null || policy == null || !policy.permits("craft") || unsafe(scene)
                || client.getOverlay()!=null) {
            status = "cannot start crafting";
            return;
        }
        if (client.currentScreen == null && !recipe.table()
                && client.player.currentScreenHandler == client.player.playerScreenHandler)
            client.setScreen(new InventoryScreen(client.player));
        if (!(client.currentScreen instanceof CraftingScreen || client.currentScreen instanceof InventoryScreen)
                || !(client.player.currentScreenHandler instanceof AbstractCraftingScreenHandler handler)
                || ((HandledScreen<?>)client.currentScreen).getScreenHandler() != handler) {
            status = recipe.table() ? "need a crafting table" : "another screen owns the cursor";
            return;
        }
        screen = (HandledScreen<?>)client.currentScreen;
        grid = handler;
        batch = recipe;
        life = scene.life();
        visit = scene.visit();
        started = lastClick = scene.tick();
        grant = policy;
        baseline = count(client,item);
        if (!grid.getCursorStack().isEmpty() || grid.getInputSlots().stream().anyMatch(Slot::hasStack)
                || grid.getWidth() < (batch.table() ? 3 : 2) || grid.getWidth()!=grid.getHeight()
                || client.player.getInventory().main.stream().noneMatch(ItemStack::isEmpty)
                || !prepare(client,Provision.spendable(scene,policy))) {
            close(client,"need empty, funded workspace");
            return;
        }
        status = "crafting "+batch.result();
    }

    private boolean prepare(MinecraftClient client,Map<String,Integer> free) {
        var required = new ArrayList<>(batch.grid(grid.getWidth()));
        var inputs = grid.getInputSlots();
        if (inputs.size()!=required.size()) return false;
        for (var source : grid.slots) {
            if (source.inventory != client.player.getInventory() || source.getIndex()>=36
                    || !source.isEnabled() || !source.hasStack() || !source.canTakeItems(client.player)) continue;
            var stack = source.getStack();
            String item = id(stack);
            int budget = free.getOrDefault(item,0);
            if (budget<=0) continue;
            ItemStack held = stack.copy();
            boolean taken = false;
            for (int i=0;i<required.size() && budget>0 && !held.isEmpty();i++) {
                if (!Provision.matches(required.get(i),item)) continue;
                if (!taken) {
                    pending.addLast(new Click(source,0,stack.copy(),ItemStack.EMPTY,ItemStack.EMPTY,stack.copy()));
                    taken = true;
                }
                Slot to = inputs.get(i);
                if (!to.isEnabled() || !to.canInsert(held)) return false;
                var rest = held.copyWithCount(held.getCount()-1);
                pending.addLast(new Click(to,1,ItemStack.EMPTY,held,held.copyWithCount(1),rest));
                held = rest;
                required.set(i,"");
                budget--;
            }
            free.put(item,budget);
            if (taken && !held.isEmpty()) pending.addLast(new Click(source,0,ItemStack.EMPTY,held,held,ItemStack.EMPTY));
        }
        return !pending.isEmpty() && required.stream().allMatch(String::isEmpty);
    }

    private boolean readyToCollect() {
        if (!grid.getCursorStack().isEmpty()) return false;
        var output = grid.getOutputSlot().getStack();
        if (!batch.result().equals(id(output)) || output.getCount()!=batch.yield()) return false;
        var cells = batch.grid(grid.getWidth());
        var inputs = grid.getInputSlots();
        for (int i=0;i<cells.size();i++) {
            var stack = inputs.get(i).getStack();
            if (cells.get(i).isEmpty() ? !stack.isEmpty() :
                    stack.getCount()!=1 || !Provision.matches(cells.get(i),id(stack))) return false;
        }
        return true;
    }

    private boolean atTarget(MinecraftClient client,Slot slot) {
        var origin = (WorkshopOrigin)screen;
        int x = origin.gameharness$left()+slot.x+8, y = origin.gameharness$top()+slot.y+8;
        var window = client.getWindow();
        double mx = client.mouse.getX()*window.getScaledWidth()/window.getWidth();
        double my = client.mouse.getY()*window.getScaledHeight()/window.getHeight();
        if (targetMoved(slot,x,y) || arrived && Math.hypot(mx-x,my-y)>=6) {
            aiming = slot;
            path = HandMotion.reach(mx,my,x,y,System.nanoTime());
            arrived = false;
        }
        return arrived && visible && origin.gameharness$slotAt(mx,my) == slot
            && Math.hypot(mx-x,my-y) < 6 && client.getOverlay() == null;
    }

    private boolean targetMoved(Slot slot,int x,int y) {
        return aiming != slot || path == null || path.endX()!=x || path.endY()!=y;
    }

    public void render(MinecraftClient client) {
        visible = false;
        if (!busy() || screen!=client.currentScreen || client.getOverlay()!=null || client.mouse.isCursorLocked()) return;
        var window = client.getWindow();
        int w = window.getScaledWidth(), h = window.getScaledHeight();
        if (w<=0 || h<=0) return;
        long now = System.nanoTime();
        if (path!=null) {
            var point = path.sample(now,w,h);
            ((WorkshopPointer)client.mouse).gameharness$moveCursor(window.getHandle(),
                point.x()*window.getWidth()/w,point.y()*window.getHeight()/h);
            arrived = path.settled(now);
        }
        pointerX = (int)(client.mouse.getX()*w/window.getWidth());
        pointerY = (int)(client.mouse.getY()*h/window.getHeight());
        visible = true;
    }

    public void draw(DrawContext context) {
        if (!busy() || !visible) return;
        for (int i=0;i<9;i++) {
            context.fill(pointerX,pointerY+i,pointerX+1+i*2/3,pointerY+i+1,0xff121212);
            if (i>=3 && i<8)
                context.fill(pointerX+1,pointerY+i,pointerX+i*2/3,pointerY+i+1,0xfff6f7f5);
        }
    }
}
