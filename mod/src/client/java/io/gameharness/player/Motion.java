package io.gameharness.player;

import java.util.Objects;
import net.minecraft.block.Blocks;
import net.minecraft.block.Block;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.util.ActionResult;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;

import static io.gameharness.player.Frame.Action.*;

/** Game-thread consumer of one coherent request. Issuance is never
 * confirmation of damage, stock, placement, or a successful transition. */
public final class Motion {
    public record Applied(int forward, int right, boolean jump, boolean sprint, boolean sneak,
                          Frame.Action action, String result) {
        Applied hands(Frame.Action next, String outcome) {
            return new Applied(forward,right,jump,sprint,sneak,next,outcome);
        }
    }

    private static final Applied IDLE = new Applied(0,0,false,false,false,NONE,"released");
    private static Motion mining;
    private final MotionGesture gesture = new MotionGesture();
    private ClientPlayerEntity owner;
    private Frame held, used;
    private long rendered;
    record Sample(long ns,int tick,float yaw,float pitch,Frame.Mode mode,Frame.Action intent) {}
    private final java.util.ArrayList<Sample> samples=new java.util.ArrayList<>();
    private int tick;

    java.util.List<Sample> takeSamples() {
        var result=java.util.List.copyOf(samples);
        samples.clear();
        return result;
    }
    private int life, visit;
    private Applied applied = IDLE;

    void profile(GazeProfile value) { gesture.profile(value); }

    public Applied applied() { return applied; }

    private static boolean playable(MinecraftClient client) {
        return client.player != null && client.world != null && client.player.getWorld() == client.world
            && client.player.isAlive() && !client.player.isSpectator() && !client.player.isSleeping()
            && client.interactionManager != null && !client.isPaused()
            && client.getOverlay() == null && client.currentScreen == null;
    }

    public void render(MinecraftClient client) {
        if (owner == null) return;
        if (!playable(client) || owner != client.player) {
            release(client);
            return;
        }
        long now = System.nanoTime();
        var delta = gesture.advance((now-rendered)*1e-9,owner.getYaw(),owner.getPitch());
        rendered = now;
        if (delta.yaw()!=0 || delta.pitch()!=0)
            owner.changeLookDirection(delta.yaw() / .15, delta.pitch() / .15);
        if(held!=null) samples.add(new Sample(now,tick,owner.getYaw(),owner.getPitch(),held.mode(),held.action()));
    }

    public void apply(MinecraftClient client, Scene scene, Frame frame) {
        if (scene.menu() || !playable(client)) {
            release(client);
            return;
        }
        if (owner != client.player || life != scene.life() || visit != scene.visit()) {
            release(client);
            owner = client.player;
            life = scene.life();
            visit = scene.visit();
            rendered = System.nanoTime();
        }
        tick=scene.tick();
        gesture.target(scene,frame);
        var velocity = owner.getVelocity();
        applied = stride(scene,frame,velocity.x,velocity.z,applied);
        keys(client,applied);

        // A held use key must not initiate an unintended second click.
        client.options.useKey.setPressed(false);
        client.options.attackKey.setPressed(false);
        if (mining == this && (frame.action()!=MINE || !Objects.equals(held.block(),frame.block())))
            stopMining(client);
        if (owner.isUsingItem() && held != null && (held.action() == BLOCK || held.action() == EAT)
                && !sameEffect(frame, held)) client.interactionManager.stopUsingItem(owner);
        if (!sameEffect(frame,used)) used = null;
        held = frame;
        applied = hands(client,frame);
        if (mining == this && !client.options.attackKey.isPressed()) stopMining(client);
    }

    static boolean sameEffect(Frame a, Frame b) {
        return b != null && a.action()==b.action() && Objects.equals(a.item(),b.item())
            && (a.action()==EAT || a.action()==BLOCK
                || a.entity()==b.entity() && Objects.equals(a.block(),b.block()));
    }

    private static int chord(double value) { return value > .382683 ? 1 : value < -.382683 ? -1 : 0; }

    // Quantize relative to the actual heading, preserving the world course
    // through a look. Account for residual motion when centering a step.
    static Applied stride(Scene scene, Frame frame, double vx, double vz, Applied prior) {
        int f=0, r=0;
        if (frame.move()!=null) {
            double x=frame.move().x()-scene.position().x(), z=frame.move().z()-scene.position().z();
            double d=Math.hypot(x,z);
            double carry=scene.grounded() && !frame.jump() ? 1.65 : .7;
            double remaining=d == 0 ? 0 : d-carry*(vx*x+vz*z)/d;
            if (d>.085 && (remaining>.045 || frame.jump())) {
                x -= vx*carry;
                z -= vz*carry;
                double yaw = Math.toRadians(scene.yaw());
                double a = z*Math.cos(yaw)-x*Math.sin(yaw);
                double b = -x*Math.cos(yaw)-z*Math.sin(yaw);
                double norm=Math.max(1e-6,Math.hypot(a,b));
                f=chord(a/norm);
                r=chord(b/norm);
                if (!scene.collision() && d>.45 && !frame.jump()) {
                    if (Math.abs(Math.abs(a/norm)-.382683)<.045 && f*prior.forward()>=0) f=prior.forward();
                    if (Math.abs(Math.abs(b/norm)-.382683)<.045 && r*prior.right()>=0) r=prior.right();
                }
            }
        }
        boolean sprint = frame.sprint() && f>0 && !frame.sneak() && scene.food()>6
            && frame.action()!=BLOCK && frame.action()!=EAT && !scene.using();
        return new Applied(f,r,frame.jump(),sprint,frame.sneak(),NONE,"no interaction");
    }

    private static void set(KeyBinding key, boolean pressed, boolean toggle) {
        if (key.isPressed()!=pressed) key.setPressed(toggle || pressed);
    }

    private static void keys(MinecraftClient client, Applied frame) {
        var o = client.options;
        o.forwardKey.setPressed(frame.forward()>0);
        o.backKey.setPressed(frame.forward()<0);
        o.rightKey.setPressed(frame.right()>0);
        o.leftKey.setPressed(frame.right()<0);
        o.jumpKey.setPressed(frame.jump());
        set(o.sprintKey,frame.sprint(),o.getSprintToggled().getValue());
        set(o.sneakKey,frame.sneak(),o.getSneakToggled().getValue());
        if (!frame.sprint() && client.player!=null && client.player.isSprinting())
            client.player.setSprinting(false);
    }

    private static boolean matches(ItemStack stack, String item) {
        if (item == null) return true;
        var id = Registries.ITEM.getId(stack.getItem());
        return id.toString().equals(item) || "minecraft".equals(id.getNamespace()) && id.getPath().equals(item);
    }

    private Hand select(Frame frame) {
        var name = frame.item();
        if (frame.action()==BLOCK) {
            if (owner.getOffHandStack().isOf(Items.SHIELD)) return Hand.OFF_HAND;
            name = "shield";
        }
        var pack=owner.getInventory();
        if(name==null && frame.action()==MINE && owner.getMainHandStack().isDamageable()) {
            for(int i=0;i<9;i++)if(!pack.getStack(i).isDamageable()) {
                pack.setSelectedSlot(i);
                break;
            }
        }
        if (matches(owner.getMainHandStack(),name)) return Hand.MAIN_HAND;
        for (int i=0; i<9; i++) {
            if (!matches(pack.getStack(i),name)) continue;
            pack.setSelectedSlot(i);
            return Hand.MAIN_HAND;
        }
        return null;
    }

    static boolean matchesHit(Frame frame, HitResult hit) {
        if (frame.block()!=null) {
            if (!(hit instanceof BlockHitResult b) || hit.getType()!=HitResult.Type.BLOCK) return false;
            var p = b.getBlockPos();
            return frame.block().equals(new Cell(p.getX(),p.getY(),p.getZ()));
        }
        return frame.entity()>=0 && hit instanceof EntityHitResult e && e.getEntity().getId()==frame.entity();
    }

    private boolean contact(MinecraftClient client, Frame frame) {
        var hit = client.crosshairTarget;
        if (!matchesHit(frame,hit)) return false;
        if (hit instanceof BlockHitResult b)
            return owner.canInteractWithBlockAt(b.getBlockPos(),0)
                && !client.world.getBlockState(b.getBlockPos()).isAir();
        var e=((EntityHitResult)hit).getEntity();
        return e.isAlive() && !e.isRemoved() && owner.canInteractWithEntity(e,0);
    }

    static boolean clearTop(BlockHitResult target, Box body) {
        return target.getType()==HitResult.Type.BLOCK && target.getSide()==Direction.UP
            && !body.intersects(new Box(target.getBlockPos().up()));
    }

    static boolean supportsStation(VoxelShape collision) {
        return Block.isFaceFullSquare(collision,Direction.UP);
    }

    private Applied hands(MinecraftClient client, Frame frame) {
        if (used != null) return applied.hands(NONE,"already issued");
        var hand=select(frame);
        if (hand==null) return applied.hands(NONE,"item unavailable");
        if (frame.action()==NONE) return applied;
        var interaction=client.interactionManager;
        if (frame.action()==EAT || frame.action()==BLOCK) {
            if (frame.action()==EAT && !owner.getStackInHand(hand).contains(DataComponentTypes.FOOD))
                return applied.hands(NONE,"not edible");
            if (owner.isUsingItem() && owner.getActiveHand()!=hand)
                interaction.stopUsingItem(owner);
            if (!owner.isUsingItem() && !interaction.interactItem(owner,hand).isAccepted())
                return applied.hands(NONE,"use refused");
            if (owner.isUsingItem()) client.options.useKey.setPressed(true);
            return applied.hands(frame.action(),"holding");
        }
        boolean freeUse = frame.action()==USE && frame.block()==null && frame.entity()<0 && frame.item()!=null;
        if (!freeUse) {
            client.gameRenderer.updateCrosshairTarget(1f);
            if (!contact(client,frame)) return applied.hands(NONE,"acquiring contact");
        }
        if (owner.isUsingItem()) return applied.hands(NONE,"hand occupied");
        switch (frame.action()) {
            case MINE -> {
                if (frame.block()==null || !client.mouse.isCursorLocked()) return applied.hands(NONE,"no mining focus");
                mining = this;
                client.options.attackKey.setPressed(true);
                return applied.hands(NONE,"awaiting mining contact");
            }
            case ATTACK -> {
                if (!(client.crosshairTarget instanceof EntityHitResult hit) || !hit.getEntity().canHit())
                    return applied.hands(NONE,"no quarry");
                if (owner.getAttackCooldownProgress(.5f)<.93f) return applied.hands(NONE,"recovering strike");
                interaction.attackEntity(owner,hit.getEntity());
                owner.swingHand(hand);
            }
            case USE -> {
                ActionResult result;
                if (freeUse) result = interaction.interactItem(owner,hand);
                else if (client.crosshairTarget instanceof BlockHitResult b) {
                    var support=b.getBlockPos();
                    if (frame.item()!=null && (owner.getStackInHand(hand).isOf(Items.CRAFTING_TABLE) || owner.getStackInHand(hand).isOf(Items.FURNACE))) {
                        var base=client.world.getBlockState(support);
                        if (!owner.isOnGround() || !clearTop(b,owner.getBoundingBox()))
                            return applied.hands(NONE,"need unobstructed top contact");
                        if (!client.world.getBlockState(support.up()).isAir())
                            return applied.hands(NONE,"placement occupied");
                        if (!base.getFluidState().isEmpty() || !supportsStation(base.getCollisionShape(client.world,support)))
                            return applied.hands(NONE,"missing support");
                    }
                    if (frame.item()==null && !client.world.getBlockState(support).isOf(Blocks.CRAFTING_TABLE)
                            && !client.world.getBlockState(support).isOf(Blocks.FURNACE))
                        return applied.hands(NONE,"station changed");
                    result = interaction.interactBlock(owner,hand,b);
                }
                else result = interaction.interactEntity(owner,((EntityHitResult)client.crosshairTarget).getEntity(),hand);
                if (!result.isAccepted()) return applied.hands(NONE,"use refused");
                if (result instanceof ActionResult.Success s && s.swingSource()==ActionResult.SwingSource.CLIENT)
                    owner.swingHand(hand);
                used = frame;
            }
            default -> throw new IllegalStateException();
        }
        return applied.hands(frame.action(),"issued");
    }

    public static boolean permitMining(MinecraftClient client, boolean pressed) {
        var m = mining;
        if (m == null) return pressed;
        boolean permit = pressed && playable(client) && m.owner==client.player && m.held!=null && m.held.action()==MINE
            && matches(m.owner.getMainHandStack(),m.held.item()) && m.contact(client,m.held);
        m.applied = m.applied.hands(permit ? MINE : NONE,permit ? "held mining" : "mining contact changed");
        return permit;
    }

    private void stopMining(MinecraftClient client) {
        mining = null;
        if (owner==client.player && client.interactionManager!=null && client.interactionManager.isBreakingBlock())
            client.interactionManager.cancelBlockBreaking();
    }

    public void release(MinecraftClient client) {
        if (mining==this) stopMining(client);
        if (owner!=null) {
            keys(client,IDLE);
            client.options.attackKey.setPressed(false);
            client.options.useKey.setPressed(false);
            if (owner==client.player && owner.isUsingItem() && client.interactionManager!=null
                    && held!=null && (held.action()==BLOCK || held.action()==EAT))
                client.interactionManager.stopUsingItem(owner);
        }
        owner=null;
        held=used=null;
        gesture.clear();
        applied=IDLE;
    }
}
