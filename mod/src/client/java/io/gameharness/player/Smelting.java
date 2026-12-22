package io.gameharness.player;

import io.gameharness.player.Provision.Need;
import io.gameharness.player.mixin.WorkshopOrigin;
import io.gameharness.player.mixin.WorkshopPointer;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ingame.FurnaceScreen;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.screen.FurnaceScreenHandler;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;

/** The furnace works without owning hands. A deadline wakes a future
 * inspection; only actual collection and stock can finish the job. */
public final class Smelting {
    private static String raw(String product) {
        return switch (product) {
            case "iron_ingot" -> "raw_iron";
            case "gold_ingot" -> "raw_gold";
            case "copper_ingot" -> "raw_copper";
            default -> "";
        };
    }

    record Fuel(String item,int count) {}
    static Fuel fuel(Map<String,Integer> free,int inputs) {
        for (String id : List.of("coal","charcoal"))
            if (free.getOrDefault(id,0)>0) return new Fuel(id,1);
        // Keep two boards if handles still need crafting. Count only
        // unreserved stock. Do not spend the table, logs or tools.
        int need=(2*Math.max(1,inputs)+2)/3;
        int handles=free.getOrDefault("stick",0)>=2 ? 0:2;
        int total=0;
        String best=null;
        for(var e:free.entrySet())if(e.getKey().endsWith("_planks")
                && !e.getKey().equals("warped_planks") && !e.getKey().equals("crimson_planks")) {
            total+=e.getValue();
            if(e.getValue()>=need)best=e.getKey();
        }
        return best!=null && total>=need+handles ? new Fuel(best,need):null;
    }

    private String requested;
    private int requestedTotal;
    int requestedCount(String product) {
        if(batch!=null && batch.product().equals(product))return batch.target();
        return product!=null && product.equals(requested) ? requestedTotal : 0;
    }

    record Batch(String product,int target,Cell site,String dimension,int life,int visit,int wakeTick) {
        boolean sameScope(Scene s) {
            return s.dimension().equals(dimension) && s.life()==life && s.visit()==visit;
        }
    }

    private Batch batch;
    private Cell site;
    private String status = "idle";
    private int unavailableUntil;
    private boolean needsFuel;
    private boolean revoked;
    public String status() { return status; }
    public Cell site() { return site; }
    public String activeProduct() { return batch == null ? null : batch.product(); }
    public int activeCount() { return batch == null ? 0 : batch.target(); }
    boolean cooking(Scene scene) {
        return batch!=null && batch.sameScope(scene) && !needsFuel && scene.tick()<batch.wakeTick();
    }
    public boolean busy() { return menu != null; }
    public void cancel() { revoked=true; }

    public void invalidate(Cell destroyed) {
        if (destroyed==null || !destroyed.equals(site)) return;
        batch = null;
        site = null;
        needsFuel = false;
        revoked = true;
    }

    public Need next(Scene s, Policy p, String ingot, int count, Cell knownFurnace) {
        if (batch!=null && !batch.sameScope(s)) invalidate(site);
        if (ingot==null || count<1 || raw(ingot).isEmpty()) return new Need("blocked",ingot,0,"unknown furnace goal");
        if (s.count(ingot)>=count) {
            if (ingot.equals(activeProduct()) && s.count(ingot)>=activeCount()) invalidate(site);
            return new Need("ready",ingot,count,"confirmed inventory");
        }
        if (!p.permits("smelt") || !p.permits("craft"))
            return new Need("blocked",ingot,count,"smelting not permitted");
        var free = Provision.spendable(s,p);
        int amount=Math.min(8,count-s.count(ingot));
        if (batch != null) {
            if (!batch.product().equals(ingot)) return new Need("blocked",ingot,count,"another batch in this furnace");
            if (needsFuel && fuel(free,amount)==null)
                return new Need("stock","coal",s.count("coal")+1,"fuel the outstanding input");
            if (s.tick()<batch.wakeTick()) return new Need("pending",ingot,count,"cooking off the clock for hands");
            return new Need("use",ingot,batch.target(),"recheck paid furnace");
        }
        if (s.tick()<unavailableUntil) return new Need("blocked",ingot,count,"workstation changed or unavailable");
        if (free.getOrDefault(raw(ingot),0)==0)
            return new Need("stock",raw(ingot),s.count(raw(ingot))+count-s.count(ingot),"fund furnace input");
        if (fuel(free,amount)==null) return new Need("stock","coal",s.count("coal")+1,"preserve tool materials");
        site = knownFurnace;requested=ingot;requestedTotal=count;
        if (site!=null) return new Need("use",ingot,count,"load a nearby furnace");
        if (!p.permits("build") || !p.permits("place"))
            return new Need("blocked",ingot,count,"need an existing furnace");
        if (free.getOrDefault("furnace",0)==0)
            return new Need("stock","furnace",s.count("furnace")+1,"prepare a furnace");
        return new Need("place","furnace",1,"prepare a reachable worksite");
    }

    static int load(Scene s,Policy p,String product,int count,int available) {
        if (!p.permits("smelt") || !p.permits("craft")) return 0;
        int free = Provision.spendable(s,p).getOrDefault(raw(product),0);
        return Math.max(0, Math.min(8,Math.min(free,Math.min(available,count-s.count(product)))));
    }

    void mark(Scene s,String item,int count,Cell at,int ticks,boolean cold) {
        site = at;
        batch = new Batch(item,count,at,s.dimension(),s.life(),s.visit(),s.tick()+ticks);
        needsFuel = cold;
    }

    private record Move(Slot slot,int button,ItemStack before,ItemStack cursor,int cursorAfter) {}
    private final ArrayDeque<Move> moves = new ArrayDeque<>();
    private FurnaceScreen menu;
    private FurnaceScreenHandler handler;
    private Policy grant;
    private String product;
    private int target, started, clickTick, before;
    private int transferred;
    private boolean taking, loaded;
    private Move expected;
    private HandMotion path;
    private int px,py;
    private boolean reached,visible;

    public void reset() {
        clearHands();
        batch=null;
        site=null;
        needsFuel=false;
        unavailableUntil=0;
        status="idle";
    }

    private void clearHands() {
        moves.clear();
        menu=null;
        handler=null;
        grant=null;
        path=null;
        expected=null;
        reached=visible=revoked=taking=loaded=false;
        transferred=0;
    }

    private void close(MinecraftClient client,String reason) {
        boolean owned=menu!=null && client.currentScreen==menu && client.player!=null
            && client.player.currentScreenHandler==handler;
        clearHands();
        status=reason;
        if (owned) client.player.closeHandledScreen();
    }

    private void interrupted(MinecraftClient client,Scene scene,String reason) {
        if (batch!=null && site!=null && batch.sameScope(scene)) mark(scene,product,target,site,12,false);
        unavailableUntil=scene.tick()+30;
        close(client,reason);
    }

    private static String id(ItemStack stack) {
        return stack.isEmpty() ? "" : Registries.ITEM.getId(stack.getItem()).getPath();
    }

    private Slot source(MinecraftClient client,String item) {
        Slot best = null;
        for (var slot : handler.slots) {
            if (slot.inventory!=client.player.getInventory() || slot.getIndex()>=36 || !slot.isEnabled()
                    || !slot.hasStack() || !item.equals(id(slot.getStack())) || !slot.canTakeItems(client.player)) continue;
            if (best==null || best.getStack().getCount()<slot.getStack().getCount()) best=slot;
        }
        return best;
    }

    private void transfer(Slot from,Slot to,int quantity) {
        var stack=from.getStack().copy();
        moves.add(new Move(from,0,stack,ItemStack.EMPTY,stack.getCount()));
        for (int i=0;i<quantity;i++)
            moves.add(new Move(to,1,stack.copyWithCount(i),stack.copyWithCount(stack.getCount()-i),stack.getCount()-i-1));
        if (quantity<stack.getCount())
            moves.add(new Move(from,0,ItemStack.EMPTY,stack.copyWithCount(stack.getCount()-quantity),0));
    }

    private boolean unsafe(Scene s) {
        return s.burning() || s.wet() || s.hurt() || !s.grounded() || s.using()
            || s.contacts().stream().anyMatch(c->c.hostile() && (c.attacking() || c.position().distance(s.position())<8));
    }

    public void tick(MinecraftClient client,Scene s,Policy policy,String item,int count,Cell at) {
        var player=client.player;
        if (player==null || !player.isAlive() || client.interactionManager==null) {reset();return;}
        if (menu==null) {
            if (!(client.currentScreen instanceof FurnaceScreen f) || player.currentScreenHandler!=f.getScreenHandler()
                    || item==null || raw(item).isEmpty() || count<1 || at==null || !at.equals(site)
                    || batch!=null && (!batch.sameScope(s) || !batch.product().equals(item))) return;
            menu=f;
            handler=f.getScreenHandler();
            grant=policy;
            product=item;
            target=count;
            revoked=false;
            started=clickTick=s.tick();
            status="checking the furnace";
        }
        if (client.currentScreen!=menu || player.currentScreenHandler!=handler || revoked || unsafe(s)
                || policy==null || !policy.permits("smelt") || !policy.permits("craft")
                || !policy.reserve().equals(grant.reserve()) || s.eye().distance(site.center())>5
                || s.tick()-started>145 || s.tick()<started) {
            interrupted(client,s,"furnace interrupted");
            return;
        }
        if (s.tick()-started<3) return;
        var cursor=handler.getCursorStack();
        Slot input=handler.getSlot(0),fuelSlot=handler.getSlot(1),out=handler.getOutputSlot();
        if (taking) {
            if (s.tick()-clickTick<3) return;
            if (s.count(product)>before && cursor.isEmpty()) {
                if (input.hasStack()) mark(s,product,target,site,200*input.getStack().getCount(),false);
                else {batch=null;needsFuel=false;}
                close(client,"collected "+product);
            } else if (s.tick()-clickTick>12) interrupted(client,s,"unconfirmed collection");
            return;
        }
        if (expected!=null) {
            if (cursor.getCount()!=expected.cursorAfter()) {
                if (s.tick()-clickTick>8) interrupted(client,s,"furnace cursor changed");
                return;
            }
            expected=null;
        }
        if (!moves.isEmpty()) {
            Move m=moves.getFirst();
            // Vanilla consumes the first unit as soon as the furnace
            // ignites. Account for that one debit on subsequent clicks.
            boolean consumed=m.slot()==fuelSlot && handler.isBurning() && m.before().getCount()>0
                && ItemStack.areEqual(m.before().copyWithCount(m.before().getCount()-1),fuelSlot.getStack());
            if (!ItemStack.areEqual(m.cursor(),cursor) || !consumed && !ItemStack.areEqual(m.before(),m.slot().getStack())
                    || !m.slot().isEnabled()) {
                interrupted(client,s,"furnace contents changed");
                return;
            }
            if (!aimed(client,m.slot())) return;
            client.interactionManager.clickSlot(handler.syncId,m.slot().id,m.button(),SlotActionType.PICKUP,player);
            if (m.slot()==input) {
                transferred++;
                mark(s,product,target,site,12,false);
            }
            clickTick=s.tick();
            path=null;
            reached=false;
            expected=moves.removeFirst();
            return;
        }
        if (!cursor.isEmpty()) { interrupted(client,s,"furnace cursor occupied"); return; }
        if (out.hasStack()) {
            if (!product.equals(id(out.getStack())) || player.getInventory().main.stream().noneMatch(ItemStack::isEmpty)) {
                interrupted(client,s,"need clear workspace for output");
                return;
            }
            if (!aimed(client,out)) return;
            before=s.count(product);
            client.interactionManager.clickSlot(handler.syncId,out.id,0,SlotActionType.QUICK_MOVE,player);
            taking=true;
            clickTick=s.tick();
            return;
        }
        if (input.hasStack() && !raw(product).equals(id(input.getStack()))) {
            interrupted(client,s,"furnace is occupied");
            return;
        }
        if (!input.hasStack()) {
            if (transferred>0 || batch!=null) {
                batch=null;
                interrupted(client,s,"could not confirm loaded input");
                return;
            }
            var ore=source(client,raw(product));
            int amount=load(s,policy,product,target,ore==null ? 0 : ore.getStack().getCount());
            if (amount==0 || !input.canInsert(ore.getStack())) {
                interrupted(client,s,"no spare furnace input");
                return;
            }
            transfer(ore,input,amount);
            status="loading "+amount+" "+raw(product);
            return;
        }
        if (handler.isBurning()) {
            int remaining=Math.min(8,input.getStack().getCount());
            int delay=Math.max(10, Math.round(200*(remaining-handler.getCookProgress())));
            mark(s,product,target,site,delay,false);
            close(client,"furnace running, hands available");
            return;
        }
        if (loaded || fuelSlot.hasStack()) {
            if (s.tick()-clickTick>10) interrupted(client,s,"fuel not confirmed");
            return;
        }
        var choice=fuel(Provision.spendable(s,policy),input.getStack().getCount());
        var fuel=choice==null ? null : source(client,choice.item());
        if (fuel==null || !fuelSlot.canInsert(fuel.getStack())) {
            mark(s,product,target,site,0,true);
            close(client,"need safe furnace fuel");
            return;
        }
        if(fuel.getStack().getCount()<choice.count()) {
            interrupted(client,s,"not enough fuel in one stack");
            return;
        }
        transfer(fuel,fuelSlot,choice.count());
        loaded=true;
        status="adding "+choice.count()+" "+choice.item();
    }

    private boolean aimed(MinecraftClient client,Slot slot) {
        var origin=(WorkshopOrigin)menu;
        var window=client.getWindow();
        int x=origin.gameharness$left()+slot.x+8, y=origin.gameharness$top()+slot.y+8;
        double mx=client.mouse.getX()*window.getScaledWidth()/window.getWidth();
        double my=client.mouse.getY()*window.getScaledHeight()/window.getHeight();
        if (path==null || path.endX()!=x || path.endY()!=y || reached && Math.hypot(mx-x,my-y)>=6) {
            path=HandMotion.reach(mx,my,x,y,System.nanoTime());
            reached=false;
        }
        return visible && reached && origin.gameharness$slotAt(mx,my)==slot && client.getOverlay()==null;
    }

    public void render(MinecraftClient client) {
        visible=false;
        if (menu==null || menu!=client.currentScreen || client.getOverlay()!=null || client.mouse.isCursorLocked()) return;
        var window=client.getWindow();
        int width=window.getScaledWidth(), height=window.getScaledHeight();
        if (width<=0 || height<=0) return;
        long now=System.nanoTime();
        if (path!=null) {
            var point=path.sample(now,width,height);
            ((WorkshopPointer)client.mouse).gameharness$moveCursor(window.getHandle(),point.x()*window.getWidth()/width,
                point.y()*window.getHeight()/height);
            reached=path.settled(now);
        }
        px=(int)(client.mouse.getX()*width/window.getWidth());
        py=(int)(client.mouse.getY()*height/window.getHeight());
        visible=true;
    }

    public void draw(DrawContext context) {
        if (!visible || !busy()) return;
        for (int i=0;i<9;i++) {
            context.fill(px,py+i,px+1+i*2/3,py+i+1,0xff121212);
            if (i>=3 && i<8) context.fill(px+1,py+i,px+i*2/3,py+i+1,0xfff6f7f5);
        }
    }
}
