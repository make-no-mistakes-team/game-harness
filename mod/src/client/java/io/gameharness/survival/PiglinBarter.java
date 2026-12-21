package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.mob.PiglinActivity;
import net.minecraft.entity.mob.PiglinBrain;
import net.minecraft.entity.mob.PiglinEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

/** One local exchange at a time with the same witnessed adult. The order
 * authorizes a maximum spend, never a search for another trader or more gold. */
final class PiglinBarter {
    private static final int RANGE = 12;
    // Vanilla admires gold for 119 ticks. Leave room for sync, flight and pickup.
    private static final int SETTLE_TICKS = 220;
    private static final Set<Item> RETURNS = Set.of(Items.ENCHANTED_BOOK, Items.IRON_BOOTS, Items.POTION,
        Items.SPLASH_POTION, Items.IRON_NUGGET, Items.ENDER_PEARL, Items.STRING, Items.QUARTZ,
        Items.OBSIDIAN, Items.CRYING_OBSIDIAN, Items.FIRE_CHARGE, Items.LEATHER, Items.SOUL_SAND,
        Items.NETHER_BRICK, Items.SPECTRAL_ARROW, Items.GRAVEL, Items.BLACKSTONE);

    private final MinecraftClient client;
    private final Motor motor;
    private final Perception sight;
    private final GuiHands gui;
    private final TaskRunner.Task task;
    private final BiPredicate<BlockPos, BlockPos> dryApproach;
    private final Budget budget;
    private final Set<Integer> oldDrops = new HashSet<>();
    private int trader = -1, preparing, unseen;
    private Vec3d lastSeen;
    private LootOrder.Sighting lastDrop;
    private boolean swapping, interrupted;
    private String status;

    PiglinBarter(MinecraftClient client, Motor motor, Perception sight, GuiHands gui,
                 TaskRunner.Task task, BiPredicate<BlockPos, BlockPos> dryApproach) {
        this.client = client;
        this.motor = motor;
        this.sight = sight;
        this.gui = gui;
        this.task = task;
        this.dryApproach = dryApproach;
        budget = new Budget(task.count());
    }

    String status() { return status; }
    boolean spent() { return budget.offered > 0; }
    boolean committed() { return budget.pending() || swapping; }
    void interrupt(ClientPlayerEntity player) {
        interrupted = true;
        // Reflexes can own the controls longer than the payment timeout.
        // Record a settled debit without aiming, moving or offering again.
        if (client.currentScreen == null && !gui.isBusy() && player.currentScreenHandler == player.playerScreenHandler
                && player.playerScreenHandler.getCursorStack().isEmpty()) budget.payment(player.getInventory());
    }
    String report(String reason) { return reason + ", " + budget.report(); }

    /** Client interaction predicts success only after sending the packet.
     * Charge the authorization before sending, even on PASS. Account for the
     * inventory debit separately from both the offer and a possible return. */
    static final class Budget {
        final int limit;
        private final Map<Item, Integer> gains = new LinkedHashMap<>();
        private final Map<Item, Integer> before = new HashMap<>();
        private int offered, paid, goldBefore, sentAt = -1;
        private boolean admired, released;
        private Item expected;

        Budget(int limit) { this.limit = limit; }

        boolean pending() { return sentAt >= 0; }
        boolean complete() { return !pending() && offered == limit; }

        boolean reserve(int tick, int gold, boolean retiring, int remaining) {
            if (retiring || pending() || gold < 1 || offered >= limit || limit > 64 || remaining < SETTLE_TICKS)
                return false;
            offered++;
            goldBefore = gold;
            sentAt = tick;
            admired = released = false;
            expected = null;
            return true;
        }

        boolean expired(int tick) {
            return tick - sentAt > SETTLE_TICKS || paid < offered && tick - sentAt > 40;
        }

        void payment(Inventory inventory) {
            if (pending() && inventory.count(Items.GOLD_INGOT) == goldBefore - 1) paid = offered;
        }

        void observe(Inventory inventory, boolean admiringGold, boolean emptyHand, Item visibleReturn) {
            if (!pending()) return;
            payment(inventory);
            if (admiringGold && !released) {
                admired = true;
                // A pickup before the toss is not a return. Keep the last
                // witnessed baseline, including stacks the player already had.
                before.clear();
                for (int i = 0; i < inventory.size(); i++) {
                    var stack = inventory.getStack(i);
                    if (RETURNS.contains(stack.getItem())) before.merge(stack.getItem(), stack.getCount(), Integer::sum);
                }
            }
            if (admired && emptyHand) released = true;
            if (!released) return;
            if (expected == null) expected = visibleReturn;
            if (paid != offered) return;
            // A close toss can be picked up before the next entity sighting.
            // Require a real stock increase even when we did see the drop.
            boolean collected = false;
            for (Item item : RETURNS) {
                if (expected != null && item != expected) continue;
                int gain = inventory.count(item) - before.getOrDefault(item, 0);
                if (gain <= 0) continue;
                gains.merge(item, gain, Integer::sum);
                collected = true;
            }
            if (collected) sentAt = -1;
        }

        String report() {
            StringBuilder result = new StringBuilder("offered ").append(offered).append('/').append(limit)
                .append(" gold, confirmed spent ").append(paid);
            if (gains.isEmpty()) result.append(", no confirmed pickup");
            gains.forEach((item, count) -> result.append(", gained ").append(count).append(' ')
                .append(Registries.ITEM.getId(item).getPath()));
            return result.toString();
        }
    }

    static boolean available(EntityType<?> type, boolean baby, boolean attacking, PiglinActivity pose, boolean emptyHand) {
        return type == EntityType.PIGLIN && !baby && !attacking && pose == PiglinActivity.DEFAULT && emptyHand;
    }

    private static boolean ready(PiglinEntity mob) {
        return available(mob.getType(), mob.isBaby(), mob.isAttacking(), mob.getActivity(), mob.getOffHandStack().isEmpty())
            && mob.hurtTime == 0 && !mob.isOnFire() && !mob.isInLava();
    }

    private static boolean local(ClientPlayerEntity player, PiglinEntity mob) {
        return mob.isAlive() && !mob.isInvisibleTo(player) && mob.canHit() && mob.squaredDistanceTo(player) <= RANGE * RANGE;
    }

    static JsonArray nearby(ClientPlayerEntity player, Perception sight) {
        var result = new JsonArray();
        for (var seen : sight.visibleLiving()) {
            if (!(seen instanceof PiglinEntity mob) || !local(player, mob) || !ready(mob)) continue;
            var item = new JsonObject();
            item.addProperty("x", mob.getBlockX());
            item.addProperty("y", mob.getBlockY());
            item.addProperty("z", mob.getBlockZ());
            item.addProperty("distance", Math.round(mob.distanceTo(player)));
            item.addProperty("reachable", player.canInteractWithEntityIn(mob.getBoundingBox(), 0));
            item.addProperty("equippedToTrade", player.getInventory().count(Items.GOLD_INGOT) > 0
                && InventoryTriage.freeSlots(player) > 0 && (PiglinBrain.isWearingPiglinSafeArmor(player)
                    || ArmorKit.bestSwap(player.getInventory(), ArmorKit.Purpose.BARTER) != null));
            result.add(item);
            if (result.size() >= 3) break;
        }
        return result;
    }

    private PiglinEntity visible(ClientPlayerEntity player) {
        for (var seen : sight.visibleLiving()) {
            if (!(seen instanceof PiglinEntity mob) || !local(player, mob)) continue;
            if (trader >= 0) {
                if (trader != mob.getId()) continue;
            } else if (!ready(mob) || task.pos() != null && task.pos().getSquaredDistance(mob.getBlockPos()) > 25) continue;
            trader = mob.getId();
            lastSeen = mob.getBoundingBox().getCenter();
            unseen = 0;
            return mob;
        }
        return null;
    }

    String tick(ClientPlayerEntity player, int tick, boolean safe, boolean retiring, int remaining) {
        if (swapping) {
            swapping = false;
            boolean failed = gui.state() == GuiHands.State.FAILED;
            gui.acknowledgeDone();
            if (failed) return stop("could not equip barter supplies");
        }
        if (!"piglin".equals(task.target()) || player.getWorld().getRegistryKey() != World.NETHER)
            return stop("need an ordinary adult piglin in the Nether");
        PiglinEntity mob = visible(player);
        int gold = player.getInventory().count(Items.GOLD_INGOT);
        ItemEntity drop = null;
        if (budget.pending()) {
            if (budget.expired(tick)) return stop(budget.paid < budget.offered
                ? "gold payment not confirmed" : "no confirmed return from last offer");
            drop = visibleReturn(player);
            budget.observe(player.getInventory(), mob != null && mob.getOffHandStack().isOf(Items.GOLD_INGOT),
                mob != null && mob.getOffHandStack().isEmpty(), drop == null ? null : drop.getStack().getItem());
            if (budget.complete()) {
                status = "barter limit reached";
                return "completed";
            }
        }
        if (!safe || player.getHealth() <= 8 || player.hurtTime > 0 || !player.isOnGround()
                || player.isTouchingWater() || !dryApproach.test(player.getBlockPos(), player.getBlockPos())
                || player.isUsingItem() || player.isCreative() || player.isSpectator()
                || client.currentScreen != null || client.interactionManager == null
                || player.currentScreenHandler != player.playerScreenHandler
                || !player.playerScreenHandler.getCursorStack().isEmpty()) return stop("unsafe to barter");
        if (mob != null && (mob.isAttacking() || mob.hurtTime > 0 || mob.isOnFire()
                || sight.isNearKnownLava(mob.getBlockX(), mob.getBlockY(), mob.getBlockZ())))
            return stop("piglin in danger or hostile");
        if (budget.pending()) return settle(player, mob, drop, tick);
        if (retiring || interrupted) return stop("barter interrupted");
        if (remaining < SETTLE_TICKS) return stop("no time to settle another offer");
        if (gold == 0) return stop("no more gold ingots");
        if (InventoryTriage.freeSlots(player) == 0) return stop("need space for a return");
        if (++preparing > 100) return stop("no clear approach or crosshair hit on piglin");
        if (mob == null) return lookAgain(player);
        if (!ready(mob)) return stop("piglin no longer ready to barter");
        if (!PiglinBrain.isWearingPiglinSafeArmor(player)) {
            var swap = ArmorKit.bestSwap(player.getInventory(), ArmorKit.Purpose.BARTER);
            if (swap == null || !gui.startEquipArmor(swap.sourceIndex(), swap.armorIndex()))
                return stop("need wearable gold armor");
            swapping = true;
            status = "putting on gold armor";
            return null;
        }
        int slot = motor.findHotbarItem(Items.GOLD_INGOT);
        if (slot < 0) {
            swapping = gui.startHotbarSwap(stack -> stack.isOf(Items.GOLD_INGOT));
            if (!swapping) return stop("cannot equip a gold ingot");
            status = "moving gold to the hotbar";
            return null;
        }
        player.getInventory().selectedSlot = slot;
        motor.aimAtEntity(mob, false);
        if (!player.canInteractWithEntityIn(mob.getBoundingBox(), 0)) {
            status = "approaching a visible adult piglin";
            return step(player, mob.getPos());
        }
        status = "lining up an offer";
        if (player.isSneaking() || player.getVelocity().horizontalLengthSquared() > .0025
                || !player.getMainHandStack().isOf(Items.GOLD_INGOT)
                || !(client.crosshairTarget instanceof EntityHitResult hit) || hit.getEntity() != mob
                || !hit.getPos().isInRange(player.getEyePos(), player.getEntityInteractionRange())) return null;
        if (!budget.reserve(tick, gold, retiring, remaining)) return stop("no further gold authorized");
        oldDrops.clear();
        lastDrop = null;
        for (var prior : sight.visibleDrops()) oldDrops.add(prior.getId());
        if (client.interactionManager.interactEntity(player, mob, Hand.MAIN_HAND).isAccepted())
            player.swingHand(Hand.MAIN_HAND);
        preparing = 0;
        status = "checking gold payment";
        return null;
    }

    private ItemEntity visibleReturn(ClientPlayerEntity player) {
        for (ItemEntity drop : sight.visibleDrops()) {
            Item item = drop.getStack().getItem();
            if (!drop.isAlive() || oldDrops.contains(drop.getId()) || !RETURNS.contains(item)
                    || budget.expected != null && item != budget.expected
                    || drop.getPos().squaredDistanceTo(lastSeen) > 25 || drop.squaredDistanceTo(player) > 25) continue;
            return drop;
        }
        return null;
    }

    private String settle(ClientPlayerEntity player, PiglinEntity mob, ItemEntity drop, int tick) {
        if (budget.released) {
            if (drop != null) {
                lastDrop = new LootOrder.Sighting(drop.getId(), drop.getPos(), tick);
                status = "collecting " + Registries.ITEM.getId(drop.getStack().getItem()).getPath();
                if (drop.isOnGround() && drop.squaredDistanceTo(player) > .64) {
                    motor.lookAtPoint(drop.getPos(), Motor.LookMode.NORMAL);
                    return step(player, drop.getPos());
                }
                return null;
            }
            if (lastDrop != null && tick - lastDrop.tick() < 16)
                motor.lookAtPoint(lastDrop.position(), Motor.LookMode.NORMAL);
            status = "checking for a barter pickup";
            return null;
        }
        if (mob == null) return lookAgain(player);
        motor.faceDirectionCoarse(lastSeen, 16);
        status = budget.paid < budget.offered ? "checking gold payment" : "waiting for the piglin to finish inspecting gold";
        return null;
    }

    private String lookAgain(ClientPlayerEntity player) {
        Vec3d point = lastSeen != null ? lastSeen : task.pos() == null ? null : Vec3d.ofCenter(task.pos());
        if (point == null || point.squaredDistanceTo(player.getPos()) > RANGE * RANGE || ++unseen > 24)
            return stop("no visible calm adult piglin at this site");
        motor.lookAtPoint(point, Motor.LookMode.NORMAL);
        status = "checking the last piglin sighting";
        return null;
    }

    private String step(ClientPlayerEntity player, Vec3d target) {
        Vec3d delta = target.subtract(player.getPos()).multiply(1, 0, 1);
        BlockPos next = BlockPos.ofFloored(player.getPos().add(delta.normalize().multiply(.85)));
        if (Math.abs(target.y - player.getY()) > 1 || !dryApproach.test(player.getBlockPos(), next))
            return stop("no observed dry footing for barter");
        motor.moveToward(target, false, false, false, false);
        return null;
    }

    private String stop(String reason) {
        status = reason;
        return spent() ? "partial" : "blocked";
    }
}
