package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.Vec3d;

/** Mouse actions share Survival's food, threat, aiming and use checks. This class never moves the player. */
final class CoPilotSurvival {
    private final MinecraftClient client;
    private final Motor motor;
    private final Perception sight;
    private final CoPilotCamera camera;
    private ItemUse pending;
    private net.minecraft.client.network.ClientPlayerEntity usePlayer;
    private net.minecraft.client.world.ClientWorld useWorld;
    private HeldUse heldUse;
    private Hand hand;
    private int slot = -1;
    private int started;
    private String purpose = "";
    private String status = "idle";
    private int victim = -1;
    private LivingEntity observedVictim;
    private int nextClick;
    private String previousAction = "";

    CoPilotSurvival(MinecraftClient client, Motor motor, Perception sight, CoPilotCamera camera) {
        this.client = client;
        this.motor = motor;
        this.sight = sight;
        this.camera = camera;
    }

    static boolean criticalHunger(float health, int hunger) {
        return hunger < 20 && FoodRecovery.needed(health, hunger) && (hunger <= 6 || health <= 8);
    }

    static boolean safeUtility(String target) {
        return List.of("shield", "spyglass", "milk_bucket", "bucket").contains(target);
    }

    boolean urgent() {
        var player = client.player;
        if (player == null || !player.isAlive() || client.currentScreen != null) return false;
        return pending != null && purpose.equals("eat") || sight.hasIncomingArrow()
            || sight.activeThreats(player).stream().anyMatch(t -> t.blastRisk() || !t.occluded() && t.dist() <= 3.2)
            || criticalHunger(player.getHealth(), player.getHungerManager().getFoodLevel())
                && motor.findHotbarFood(SurvivalReflexes.shouldAllowEmergencyRawFood(player.getHealth(),
                    player.getHungerManager().getFoodLevel(), false)) >= 0;
    }

    String emergency(int tick, boolean allowSlotSwitch) {
        if (!urgent()) return "idle";
        var player = client.player;
        boolean immediate = sight.hasIncomingArrow() || sight.activeThreats(player).stream()
            .anyMatch(t -> t.blastRisk() || !t.occluded() && t.dist() <= 3.2);
        if (pending != null) {
            if (immediate ? purpose.equals("shield") : purpose.equals("eat")) return finishUse(tick);
            interrupt();
        }
        return act(immediate ? "defend" : "eat", immediate ? "hostile" : "food", tick, allowSlotSwitch);
    }

    String act(String action, String target, int tick, boolean allowSlotSwitch) {
        return act(action, target, tick, allowSlotSwitch, -1);
    }

    String act(String action, String target, int tick, boolean allowSlotSwitch, int entityId) {
        var player = client.player;
        if (player == null || client.world == null || client.interactionManager == null || !player.isAlive()) {
            interrupt();
            return status = "blocked_world";
        }
        if (client.currentScreen != null) {
            interrupt();
            return status = "blocked_screen";
        }
        if (entityId < -1) return status = "blocked_entity_target";
        String selection = action + ":" + target + ":" + entityId;
        if (pending != null) {
            if (selection.equals(previousAction)) return finishUse(tick);
            interrupt();
        }
        if (player.isUsingItem()) return status = "blocked_player_use";
        if (!selection.equals(previousAction)) { victim = -1; observedVictim = null; }
        previousAction = selection;
        return status = switch (action) {
            case "eat" -> eat(target, tick, allowSlotSwitch);
            case "defend", "hunt" -> combat(action.equals("defend"), target, tick, allowSlotSwitch, entityId);
            case "use" -> utility(target, tick, allowSlotSwitch);
            default -> "blocked_action";
        };
    }

    private String eat(String target, int tick, boolean allowSlotSwitch) {
        var player = client.player;
        int hunger = player.getHungerManager().getFoodLevel();
        if (hunger >= 20) return "done";
        boolean safeFood = GuiHands.countEdibleFood(player, false) > 0;
        boolean canCook = GuiHands.countItem(player, Items.FURNACE) > 0 || !sight.observedFurnaces().isEmpty();
        Predicate<ItemStack> edible = stack -> (target.equals("food") || target.isBlank()
            || Registries.ITEM.getId(stack.getItem()).getPath().equals(target))
            && ItemUse.canEat(stack, player.getHealth(), hunger, canCook, safeFood);
        String chosen = select(edible, allowSlotSwitch, true);
        if (chosen != null) return chosen;
        var threats = sight.activeThreats(player);
        boolean underFire = sight.hasIncomingArrow() || sight.lastAttackTick() >= tick - 6;
        if (!threats.isEmpty() && !CombatPlanner.canFinishBite(player.getX(), player.getBlockY(), player.getZ(),
                threats, sight.combatFlowProbe(), 32, underFire) || threats.isEmpty() && underFire)
            return "blocked_threat";
        var stack = player.getMainHandStack();
        var evidence = new ItemUse(stack.getItem(), GuiHands.countItem(player, stack.getItem()),
            stack.getDamage(), hunger, null, 0, null, tick);
        if (tick < nextClick || !motor.requestUseOnce()) return "busy";
        own(evidence, Hand.MAIN_HAND, "eat", tick);
        return "busy";
    }

    static int selectedEntity(boolean defend, int requested, int prior, int primary) {
        return requested >= 0 ? requested : defend ? primary : prior;
    }

    private String combat(boolean defend, String target, int tick, boolean allowSlotSwitch, int entityId) {
        var player = client.player;
        if (victim >= 0 && observedVictim != null) {
            if (observedVictim.isDead()) { victim = -1; observedVictim = null; return "done"; }
            var current = client.world.getEntityById(victim);
            // Client entity removal may mean loss of visibility or range, never a proven kill.
            if (current != observedVictim && (!defend || entityId >= 0)) return "blocked_lost_target";
        }
        var threats = sight.activeThreats(player);
        var highest = CombatPlanner.pickPrimaryThreat(threats);
        int chosen = selectedEntity(defend, entityId, victim, highest == null ? -1 : highest.entityId());
        var primary = threats.stream().filter(t -> t.entityId() == chosen).findFirst().orElse(null);
        LivingEntity entity = null;
        if (defend && primary != null && !primary.occluded()) {
            entity = sight.visibleHostiles().stream().filter(e -> e.getId() == primary.entityId()).findFirst().orElse(null);
        } else if (!defend) {
            entity = sight.visibleFoodAnimals().stream().filter(e -> !e.isBaby() && (chosen < 0 || e.getId() == chosen)
                && (target.equals("animal") || target.equals("food")
                    || Registries.ENTITY_TYPE.getId(e.getType()).getPath().equals(target)))
                .findFirst().orElse(null);
        }
        if (entity == null) {
            if (entityId >= 0 || !defend && victim >= 0) return "blocked_lost_target";
            if (defend && sight.hasIncomingArrow()) return shield(tick, allowSlotSwitch);
            victim = -1;
            observedVictim = null;
            return "searching";
        }
        victim = entity.getId();
        observedVictim = entity;
        Vec3d aim = Motor.entityAimPoint(entity);
        camera.guide(aim, null);
        boolean blast = defend && primary != null && primary.blastRisk();
        if (defend && (blast || sight.hasIncomingArrow())) {
            String result = shield(tick, allowSlotSwitch);
            if (!result.startsWith("blocked_") && !result.startsWith("need_inventory:")) return result;
            if (blast) return "blocked_retreat_required";
        }
        if (entity.distanceTo(player) > 3.15f) return "blocked_out_of_reach";
        int best = player.getInventory().selectedSlot;
        for (int i = 0; i < 9; i++)
            if (Motor.weaponScore(player.getInventory().getStack(i)) > Motor.weaponScore(player.getInventory().getStack(best))) best = i;
        if (allowSlotSwitch && best != player.getInventory().selectedSlot) {
            CoPilotWheel.select(client, best);
            nextClick = tick + 2;
            return "busy";
        }
        if (tick < nextClick || !camera.canInteract(aim)) return "busy";
        motor.attackEntity(entity, .9f);
        return "busy";
    }

    private String utility(String target, int tick, boolean allowSlotSwitch) {
        if (target.startsWith("minecraft:")) target = target.substring(10);
        final String item = target;
        if (target.equals("food")) return eat(target, tick, allowSlotSwitch);
        for (int i = 0; i < 36; i++) {
            var carried = client.player.getInventory().getStack(i);
            if (Motor.foodScore(carried, false) > 0 && Registries.ITEM.getId(carried.getItem()).getPath().equals(target))
                return eat(target, tick, allowSlotSwitch);
        }
        if (target.equals("shield")) return shield(tick, allowSlotSwitch);
        if (!safeUtility(target)) return "blocked_use_target";
        String selection = select(s -> Registries.ITEM.getId(s.getItem()).getPath().equals(item), allowSlotSwitch, false);
        if (selection != null) return selection;
        var player = client.player;
        var stack = player.getMainHandStack();
        ItemUse evidence = new ItemUse(stack.getItem(), GuiHands.countItem(player, stack.getItem()), stack.getDamage(),
            -1, target.equals("milk_bucket") ? Items.BUCKET : target.equals("bucket") ? Items.WATER_BUCKET : null,
            target.equals("milk_bucket") ? GuiHands.countItem(player, Items.BUCKET) : GuiHands.countItem(player, Items.WATER_BUCKET), null, tick);
        if (target.equals("bucket")) {
            if (!(client.crosshairTarget instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK
                    || sight.getObserved(hit.getBlockPos()) == null || !sight.getObserved(hit.getBlockPos()).isOf(Blocks.WATER)
                    || !sight.getObserved(hit.getBlockPos()).getFluidState().isStill()) return "blocked_water_source";
            if (!camera.canInteract(hit.getPos()) || !motor.useBucket(player.getInventory().selectedSlot, hit.getBlockPos())) return "busy";
        } else if (!motor.requestUseOnce()) return "busy";
        own(evidence, Hand.MAIN_HAND, target, tick);
        return "busy";
    }

    private String shield(int tick, boolean allowSlotSwitch) {
        var player = client.player;
        Hand use = player.getOffHandStack().isOf(Items.SHIELD) ? Hand.OFF_HAND : Hand.MAIN_HAND;
        if (use == Hand.MAIN_HAND) {
            String selection = select(s -> s.isOf(Items.SHIELD), allowSlotSwitch, false);
            if (selection != null) return selection;
        }
        var stack = player.getStackInHand(use);
        if (player.getItemCooldownManager().isCoolingDown(stack)) return "blocked_cooldown";
        if (tick < nextClick || !client.interactionManager.interactItem(player, use).isAccepted()) return "busy";
        own(new ItemUse(Items.SHIELD, 1, stack.getDamage(), -1, null, 0, null, tick), use, "shield", tick);
        return "busy";
    }

    private String select(Predicate<ItemStack> accepts, boolean allowed, boolean food) {
        var inv = client.player.getInventory();
        int selected = inv.selectedSlot;
        if (accepts.test(inv.getStack(selected))) return null;
        int found = -1;
        for (int i = 0; i < 9; i++) {
            var stack = inv.getStack(i);
            if (!accepts.test(stack)) continue;
            if (found < 0 || food && Motor.foodScore(stack, true) > Motor.foodScore(inv.getStack(found), true)) found = i;
        }
        if (found >= 0) {
            if (!allowed) return "blocked_slot_override";
            CoPilotWheel.select(client, found);
            return "busy";
        }
        for (int i = 9; i < 36; i++) if (accepts.test(inv.getStack(i)))
            return "need_inventory:" + Registries.ITEM.getId(inv.getStack(i).getItem()).getPath();
        return food ? "blocked_no_food" : "blocked_missing_item";
    }

    private void own(ItemUse evidence, Hand hand, String purpose, int tick) {
        pending = evidence;
        this.hand = hand;
        this.purpose = purpose;
        started = tick;
        slot = client.player.getInventory().selectedSlot;
        usePlayer = client.player;
        useWorld = client.world;
        heldUse = purpose.equals("shield") || purpose.equals("spyglass")
            ? new HeldUse(tick, purpose.equals("shield") ? 16 : 30) : null;
        nextClick = tick + 6;
    }

    boolean holdingUse() { return client.currentScreen == null && ownedUsing(); }

    private boolean ownedUsing() {
        var player = client.player;
        return pending != null && player != null && player == usePlayer && client.world == useWorld && player.isUsingItem()
            && player.getActiveHand() == hand && player.getActiveItem().isOf(pending.item())
            && (hand == Hand.OFF_HAND || player.getInventory().selectedSlot == slot);
    }

    private String finishUse(int tick) {
        var player = client.player;
        if (player == null || player != usePlayer || client.world != useWorld || !player.isAlive() || client.currentScreen != null
                || hand == Hand.MAIN_HAND && player.getInventory().selectedSlot != slot) {
            interrupt();
            return status = "blocked_use_interrupted";
        }
        if (purpose.equals("eat") && !CombatPlanner.canFinishBite(player.getX(), player.getBlockY(), player.getZ(),
                sight.activeThreats(player), sight.combatFlowProbe(), player.getItemUseTimeLeft(), sight.hasIncomingArrow())) {
            interrupt();
            return status = "blocked_threat";
        }
        if (heldUse != null) {
            String result = heldUse.observe(tick, holdingUse());
            if (!result.equals("busy")) interrupt();
            return status = result;
        }
        int count = GuiHands.countItem(player, pending.item());
        int received = pending.exchangedFor() == null ? 0 : GuiHands.countItem(player, pending.exchangedFor());
        if (pending.confirmed(count, player.getStackInHand(hand).getDamage(), player.getHungerManager().getFoodLevel(), received)) {
            interrupt();
            return status = "done";
        }
        if (tick - started > 60 || tick - started > 3 && !holdingUse() && !purpose.equals("bucket")) {
            interrupt();
            return status = "blocked_use_unconfirmed";
        }
        return status = "busy";
    }

    void interrupt() {
        if (ownedUsing() && client.interactionManager != null) client.interactionManager.stopUsingItem(client.player);
        pending = null;
        usePlayer = null;
        useWorld = null;
        heldUse = null;
        purpose = "";
        hand = null;
        slot = -1;
        victim = -1;
        observedVictim = null;
        previousAction = "";
    }

    /** Count observed held ticks. Elapsed time across an interruption is insufficient. */
    static final class HeldUse {
        private final int started, required;
        private int last = -1, observed;
        HeldUse(int started, int required) { this.started = started; this.required = required; }
        String observe(int tick, boolean held) {
            if (tick - started > 60 || tick < started || last >= 0 && tick > last + 1)
                return "blocked_use_interrupted";
            if (!held) return observed == 0 && tick - started <= 3 ? "busy" : "blocked_use_interrupted";
            if (tick != last) observed++;
            last = tick;
            return observed >= required ? "done" : "busy";
        }
    }

    JsonObject snapshot() {
        var obj = new JsonObject();
        obj.addProperty("status", status);
        obj.addProperty("using", holdingUse());
        obj.addProperty("urgent", urgent());
        var uses = new JsonArray();
        for (String id : List.of("shield", "spyglass", "milk_bucket", "bucket", "food")) uses.add(id);
        obj.add("useTargets", uses);
        obj.addProperty("bucketRequiresVisibleWaterSource", true);
        var player = client.player;
        if (player == null) return obj;
        var edibleIds = new java.util.LinkedHashSet<String>();
        for (int i = 0; i < 36; i++) {
            var stack = player.getInventory().getStack(i);
            if (Motor.foodScore(stack, false) > 0) edibleIds.add(Registries.ITEM.getId(stack.getItem()).getPath());
        }
        edibleIds.forEach(uses::add);
        obj.addProperty("readyFood", GuiHands.countEdibleFood(player, false));
        obj.addProperty("needsFood", FoodRecovery.needed(player.getHealth(), player.getHungerManager().getFoodLevel()));
        obj.addProperty("hasShield", Motor.hasShieldEquipped(player) || GuiHands.countItem(player, Items.SHIELD) > 0);
        obj.addProperty("weapon", Motor.bestHotbarWeaponName(player));
        obj.addProperty("incomingProjectile", sight.hasIncomingArrow());
        obj.addProperty("canRetreatOnlyWithHuman", true);
        var suggestions = new JsonArray();
        if (GuiHands.countEdibleFood(player, false) == 0) suggestions.add("food");
        if (!sight.visibleHostiles().isEmpty() && !Motor.hasShieldEquipped(player)) suggestions.add("shield");
        obj.add("supplies", suggestions);
        return obj;
    }
}
