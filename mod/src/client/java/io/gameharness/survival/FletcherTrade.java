package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.function.BiPredicate;
import java.util.function.BooleanSupplier;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.MerchantScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.item.Items;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.village.VillagerProfession;

/** A single local visit to one witnessed villager. No offer is known
 * until their actual trading screen has opened and rendered. */
final class FletcherTrade {
    private static final int RANGE = 12;
    private final MinecraftClient client;
    private final Motor motor;
    private final Perception sight;
    private final GuiHands gui;
    private final TaskRunner.Task task;
    private final FletcherMenu.Budget budget;
    private final BiPredicate<BlockPos, BlockPos> dryApproach;
    private final BooleanSupplier authorized;
    private final GuiHands.Allowance allowance;

    private VillagerEntity trader;
    private Vec3d lastSeen;
    private int approaching, unseen, requested = -1, closed = -1;
    private FletcherMenu menu;
    private boolean interrupted, settled;
    private String status = "looking for the Fletcher";

    FletcherTrade(MinecraftClient client, Motor motor, Perception sight, GuiHands gui, TaskRunner.Task task,
                  BiPredicate<BlockPos, BlockPos> dryApproach, BooleanSupplier authorized, GuiHands.Allowance allowance) {
        this.client = client;
        this.motor = motor;
        this.sight = sight;
        this.gui = gui;
        this.task = task;
        this.budget = FletcherMenu.Budget.parse(task.target(), task.count());
        this.dryApproach = dryApproach;
        this.authorized = authorized;
        this.allowance = allowance;
    }

    static boolean fletcher(LivingEntity seen) {
        return seen instanceof VillagerEntity mob && mob.getVillagerData().getProfession() == VillagerProfession.FLETCHER;
    }

    private static boolean available(VillagerEntity mob, ClientPlayerEntity player, Perception sight) {
        return fletcher(mob) && mob.isAlive() && !mob.isBaby() && !mob.isSleeping() && !mob.isAttacking()
            && !mob.isInvisibleTo(player) && mob.canHit() && mob.hurtTime == 0 && !mob.isOnFire() && !mob.isInLava()
            && mob.squaredDistanceTo(player) <= RANGE * RANGE
            && !sight.isNearKnownLava(mob.getBlockX(), mob.getBlockY(), mob.getBlockZ());
    }

    static JsonArray nearby(ClientPlayerEntity player, Perception sight) {
        var result = new JsonArray();
        for (var seen : sight.visibleLiving()) {
            if (!(seen instanceof VillagerEntity mob) || !available(mob, player, sight)) continue;
            var at = new JsonObject();
            at.addProperty("x", mob.getBlockX());
            at.addProperty("y", mob.getBlockY());
            at.addProperty("z", mob.getBlockZ());
            at.addProperty("distance", Math.round(mob.distanceTo(player)));
            at.addProperty("reachable", player.canInteractWithEntityIn(mob.getBoundingBox(), 0));
            result.add(at);
            if (result.size() >= 3) break;
        }
        return result;
    }

    // Dirt paths put the player a sixteenth below the adjoining grass.
    private static BlockPos feet(ClientPlayerEntity player) {
        return BlockPos.ofFloored(player.getPos().add(0, .1, 0));
    }

    private boolean safe(ClientPlayerEntity player) {
        return !interrupted && authorized.getAsBoolean() && player.isAlive() && !player.isCreative()
            && !player.isSpectator() && player.isOnGround() && !player.isTouchingWater()
            && player.hurtTime == 0 && player.getHealth() > 8 && !player.isUsingItem()
            && dryApproach.test(feet(player), feet(player));
    }

    private boolean stillHere(ClientPlayerEntity player) {
        return sight.visibleLiving().contains(trader) && available(trader, player, sight)
            && player.canInteractWithEntityIn(trader.getBoundingBox(), 0);
    }

    boolean committed() { return requested >= 0; }
    void interrupt() { interrupted = true; }
    String status() { return gui.trading(menu) && gui.isBusy() ? menu.reason() : status; }

    String report(String detail) {
        if (menu == null) return detail;
        return detail + ", " + (settled ? menu.report() : "final trade balance unconfirmed");
    }

    private String blocked(String reason) {
        status = reason;
        return "blocked";
    }

    String tick(ClientPlayerEntity player, int tick) {
        if (menu != null) return settle(tick);
        if (committed()) return bind(player, tick);
        if (budget == null || !"model".equals(task.source())) return blocked("no direct arrow budget");
        if (!gui.workspaceSettled()) return blocked("inventory is not ready for trading");
        if (player.getInventory().count(Items.ARROW) >= budget.stock()) {
            status = "already carrying the requested arrows";
            return "completed";
        }
        if (!safe(player) || client.interactionManager == null) return blocked("unsafe to approach a Fletcher");
        if (++approaching > 120) return blocked("could not reach the Fletcher");
        if (trader == null) {
            double best = 16;
            for (var seen : sight.visibleLiving()) {
                if (!(seen instanceof VillagerEntity mob) || !available(mob, player, sight)) continue;
                // Sight is sorted by player distance. A specific site takes precedence.
                double distance = task.pos() == null ? 0 : task.pos().getSquaredDistance(mob.getBlockPos());
                if (distance > best || trader != null && distance == best) continue;
                trader = mob;
                best = distance;
                if (best == 0) break;
            }
        }
        if (trader == null || !sight.visibleLiving().contains(trader)) {
            var point = lastSeen != null ? lastSeen : task.pos() == null ? null : Vec3d.ofCenter(task.pos());
            if (point == null || !point.isInRange(player.getPos(), RANGE) || ++unseen > 20)
                return blocked("no visible adult Fletcher at this site");
            motor.lookAtPoint(point, Motor.LookMode.NORMAL);
            status = "checking the last Fletcher sighting";
            return null;
        }
        if (!available(trader, player, sight)) return blocked("Fletcher unavailable");
        unseen = 0;
        lastSeen = trader.getBoundingBox().getCenter();
        motor.aimAtEntity(trader, false);
        if (!player.canInteractWithEntityIn(trader.getBoundingBox(), 0)) {
            var toward = trader.getPos().subtract(player.getPos()).multiply(1, 0, 1).normalize();
            var step = BlockPos.ofFloored(player.getPos().add(toward.multiply(.85))).withY(feet(player).getY());
            if (Math.abs(trader.getY() - player.getY()) > 1.1 || !dryApproach.test(feet(player), step))
                return blocked("no short dry approach to the Fletcher");
            motor.moveToward(trader.getPos(), false, false, false, false);
            status = "approaching the Fletcher";
            return null;
        }
        status = "facing the Fletcher";
        if (player.isSneaking() || player.getVelocity().horizontalLengthSquared() > .0025
                || !(client.crosshairTarget instanceof EntityHitResult hit) || hit.getEntity() != trader
                || !hit.getPos().isInRange(player.getEyePos(), player.getEntityInteractionRange())) return null;
        var held = player.getMainHandStack();
        if (held.isOf(Items.NAME_TAG) || held.isOf(Items.LEAD)) return blocked("unsafe item in hand for trading");
        requested = tick;
        if (client.interactionManager.interactEntity(player, trader, Hand.MAIN_HAND).isAccepted())
            player.swingHand(Hand.MAIN_HAND);
        status = "waiting for Fletcher offers";
        return null;
    }

    private String bind(ClientPlayerEntity player, int tick) {
        if (tick - requested > 40) return blocked("Fletcher did not open a trading screen");
        if (client.currentScreen == null) return null;
        if (!(client.currentScreen instanceof MerchantScreen screen) || player.currentScreenHandler != screen.getScreenHandler())
            return blocked("unexpected trading screen");
        if (!safe(player) || !stillHere(player)) {
            gui.closeOpenScreen();
            return blocked("Fletcher visit interrupted");
        }
        menu = new FletcherMenu(screen.getScreenHandler(), player.getInventory(), budget, allowance,
            () -> player == client.player && safe(player) && stillHere(player));
        if (!gui.startTrade(menu)) return blocked("could not bind trading screen");
        return null;
    }

    // Vanilla returns unused payment stacks on the server when the menu
    // closes. Do not count those stacks as spent while awaiting the update.
    private String settle(int tick) {
        if (closed < 0) {
            closed = tick;
            status = "checking returned trade items";
            if (gui.trading(menu)) {
                if (gui.state() == GuiHands.State.FAILED) status = gui.failReason();
                else status = menu.reason();
                gui.acknowledgeDone();
            } else interrupted = true;
        }
        if (tick - closed < 2) return null;
        settled = gui.workspaceSettled() && menu.confirm(true);
        if (!settled && tick - closed < 30 && client.currentScreen == null) return null;
        if (interrupted) status = "Fletcher visit interrupted";
        if (settled && menu.enough() && menu.purchased()) return "completed";
        return menu.spent() ? "partial" : "blocked";
    }
}
