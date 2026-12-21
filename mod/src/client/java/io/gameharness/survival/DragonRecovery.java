package io.gameharness.survival;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import net.minecraft.client.MinecraftClient;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.entity.EquipmentSlot;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ArmorItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.PickaxeItem;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** Recover witnessed losses through ordinary walking, pickup and inventory transactions. */
final class DragonRecovery {
    enum Supply { WEAPON, PICK, WATER, RANGED, FOOD, BLOCKS, AMMO, HEAD, CHEST, LEGS, FEET }
    private static final List<Supply> HOTBAR = List.of(Supply.WEAPON, Supply.PICK, Supply.WATER,
            Supply.FOOD, Supply.BLOCKS, Supply.RANGED);
    private final MinecraftClient client;
    private final Motor motor;
    private final Perception perception;
    private final GuiHands gui;
    private final DragonSight sight;
    private final Pathfinder pathfinder = new Pathfinder();
    private final RouteExecutor route;
    private final Map<Integer, Integer> retryAfter = new HashMap<>();
    private PickupClaim pickup;
    private int wanted, replan;
    private final List<Vec3d> sites = new ArrayList<>();
    private Set<Supply> observed = EnumSet.noneOf(Supply.class), expected = EnumSet.noneOf(Supply.class);
    private boolean active, failed;
    private int deathTick, searched, siteIndex, nextEquip;
    private String status = "no equipment recovery pending";

    DragonRecovery(MinecraftClient client, Motor motor, Perception perception, GuiHands gui, DragonSight sight) {
        this.client = client;
        this.motor = motor;
        this.perception = perception;
        this.gui = gui;
        this.sight = sight;
        route = new RouteExecutor(client, motor, perception);
        pathfinder.setRouteMemory(route.memory());
    }

    /** Call on the first death tick. Repeated deaths preserve the original loss clock. */
    void begin(Vec3d lastPosition, int tick) {
        if (failed) return;
        pickup = null;
        route.clear();
        retryAfter.clear();
        boolean again = active;
        if (!again) {
            expected = EnumSet.noneOf(Supply.class);
            expected.addAll(observed.isEmpty() && client.player != null ? supplies(client.player.getInventory()) : observed);
            deathTick = tick;
            sites.clear();
        }
        if (lastPosition == null || !finite(lastPosition) || expected.isEmpty()) {
            fail("equipment before death was not observed");
            return;
        }
        if (client.world != null && lastPosition.y < client.world.getBottomY() - 2) {
            if (!again || !observed.isEmpty()) lost();
            return;
        }
        // An empty second corpse does not replace the original equipment destination.
        if (!again || !observed.isEmpty()) {
            sites.addFirst(lastPosition);
            if (sites.size() > 4) sites.removeLast();
        }
        active = true;
        siteIndex = searched = 0;
        status = "returning for lost equipment";
    }

    void lost() { fail("equipment lost in the void"); }
    boolean active() { return active; }
    boolean failed() { return failed; }
    String status() { return status; }

    /** Invoke while alive, including inactive ticks, to preserve the pre-death equipment snapshot. */
    boolean tick(int tick, BiConsumer<Vec3d, Boolean> walk, boolean underAttack) {
        var player = client.player;
        if (player == null || client.world == null || !player.isAlive()) return active;
        observed = supplies(player.getInventory());
        if (!active) return false;
        if (expired(deathTick, tick)) {
            fail("lost equipment could not be recovered before its drop lifetime elapsed");
            return true;
        }
        int stock = usefulCount(player.getInventory());
        if (gui.isBusy()) {
            gui.tick();
            status = "putting recovered equipment back into use";
            return true;
        }
        if (client.currentScreen != null) return true;
        if (!underAttack && tick >= nextEquip && player.isOnGround() && !player.isUsingItem()) {
            if (ArmorKit.tryEquip(player, gui)) {
                nextEquip = tick + 10;
                status = "equipping recovered armor";
                return true;
            }
            for (Supply category : HOTBAR) {
                if (!observed.contains(category) || has(player.getInventory(), category, 9)) continue;
                if (gui.startHotbarSwap(stack -> matches(category, stack))) {
                    nextEquip = tick + 10;
                    status = "restoring recovered tools to the hotbar";
                    return true;
                }
            }
        }
        if (ready(player.getInventory(), expected)) {
            active = false;
            route.clear();
            pickup = null;
            sites.clear();
            status = "recovered equipment and resumed the fight";
            return false;
        }
        Vec3d here = player.getPos();
        retryAfter.values().removeIf(until -> until <= tick);
        var drop = perception.visibleDrops().stream().filter(item -> item.isAlive() && !item.getStack().isEmpty())
                .filter(item -> pickup == null ? !retryAfter.containsKey(item.getId()) : item.getId() == wanted)
                .filter(item -> !sight.unsafe(item.getPos()))
                .filter(item -> missing(suppliesOf(item.getStack()), expected, observed))
                .filter(item -> sites.stream().anyMatch(site -> horizontal(site, item.getPos()) <= DeathMemory.SCATTER_RADIUS))
                .min(Comparator.comparingDouble(item -> item.squaredDistanceTo(player)
                        - (matches(Supply.WEAPON, item.getStack()) ? 36 : 0))).orElse(null);
        if (drop != null && pickup == null) {
            pickup = new PickupClaim(drop.getBlockPos(), stock, tick);
            wanted = drop.getId();
            replan = tick;
        }
        if (pickup != null) {
            status = "collecting visible lost equipment";
            var result = pickup.observe(tick, stock, drop == null ? null : drop.getBlockPos(),
                    drop != null && LeafPickup.touching(player.getBoundingBox(), drop.getBoundingBox()));
            if (result == PickupClaim.Result.COLLECTED || result == PickupClaim.Result.EXPIRED) {
                if (result == PickupClaim.Result.EXPIRED) retryAfter.put(wanted, tick + 80);
                pickup = null;
                route.clear();
            } else if (result == PickupClaim.Result.APPROACH) {
                // A step down can be closer than the straight path to the item.
                // Use the ordinary pickup planner and its live footing rechecks.
                BlockPos at = pickup.target();
                if (tick >= replan && player.isOnGround() && !route.hasPlan()) {
                    var plan = pathfinder.search(perception, player, player.getBlockPos(),
                            Pathfinder.Goal.near(at, .6), HarvestPickup.WALK);
                    if (safeApproach(plan, sight.hazards())) route.setPlan(plan);
                    replan = tick + 10;
                }
                if (route.hasPlan() && !safeApproach(route.currentPlan(), sight.hazards())) route.clear();
                if (route.hasPlan()) {
                    if (route.tick(tick, false) != RouteExecutor.Status.RUNNING) route.clear();
                } else walk.accept(drop == null ? Vec3d.ofBottomCenter(at) : drop.getPos(), true);
            }
        } else {
            Vec3d site = sites.get(siteIndex);
            double distance = horizontal(here, site);
            if (distance > 4) {
                walk.accept(new Vec3d(site.x, here.y, site.z), true);
                status = "returning to the remembered death location";
            } else {
                float bearing = (float) Math.toDegrees(Math.atan2(site.z - here.z, site.x - here.x)) - 90;
                int sector = searched / 35 % 4;
                motor.lookAroundHumanized(bearing + sector * 90, 24, 20, 10, tick, Motor.LookMode.SCAN);
                status = "checking the death site for scattered equipment";
                if (++searched >= 160 && sites.size() > 1) {
                    siteIndex = (siteIndex + 1) % sites.size();
                    searched = 0;
                }
            }
        }
        return true;
    }

    static boolean missing(Set<Supply> stack, Set<Supply> expected, Set<Supply> have) {
        return stack.stream().anyMatch(k -> expected.contains(k) && !have.contains(k));
    }

    static boolean safeApproach(Pathfinder.Plan plan, Iterable<DragonSight.Breath> clouds) {
        if (plan == null || plan.isEmpty()) return false;
        for (var step : plan.steps())
            if (BreathAvoidance.clearance(Vec3d.ofBottomCenter(step.to()), clouds) <= 0) return false;
        return true;
    }

    static boolean expired(int deathTick, int tick) {
        return tick < deathTick || tick - deathTick >= DeathMemory.DESPAWN_TICKS;
    }

    static boolean ready(Inventory pack, Set<Supply> expected) {
        if (expected.isEmpty() || !supplies(pack).containsAll(expected)) return false;
        for (Supply category : HOTBAR) if (expected.contains(category) && !has(pack, category, 9)) return false;
        return ArmorKit.bestSwap(pack) == null;
    }

    static Set<Supply> supplies(Inventory pack) {
        var out = EnumSet.noneOf(Supply.class);
        for (int i = 0; i < pack.size(); i++) out.addAll(suppliesOf(pack.getStack(i)));
        return out;
    }

    private static Set<Supply> suppliesOf(ItemStack stack) {
        var out = EnumSet.noneOf(Supply.class);
        for (Supply type : Supply.values()) if (matches(type, stack)) out.add(type);
        return out;
    }

    static boolean matches(Supply type, ItemStack stack) {
        if (stack.isEmpty()) return false;
        var equip = stack.get(DataComponentTypes.EQUIPPABLE);
        return switch (type) {
            case WEAPON -> Motor.weaponScore(stack) >= 9;
            case PICK -> stack.getItem() instanceof PickaxeItem;
            case WATER -> stack.isOf(Items.WATER_BUCKET);
            case RANGED -> stack.isOf(Items.BOW) || stack.isOf(Items.CROSSBOW);
            case FOOD -> Motor.foodScore(stack, false) > 0;
            case BLOCKS -> stack.isOf(Items.END_STONE) || Motor.scaffoldDisposableRank(stack.getItem()) < Integer.MAX_VALUE;
            case AMMO -> stack.isOf(Items.ARROW) || stack.isOf(Items.SPECTRAL_ARROW) || stack.isOf(Items.TIPPED_ARROW);
            case HEAD, CHEST, LEGS, FEET -> stack.getItem() instanceof ArmorItem && equip != null
                    && equip.slot() == switch (type) {
                        case HEAD -> EquipmentSlot.HEAD;
                        case CHEST -> EquipmentSlot.CHEST;
                        case LEGS -> EquipmentSlot.LEGS;
                        default -> EquipmentSlot.FEET;
                    };
        };
    }

    private static boolean has(Inventory pack, Supply type, int end) {
        for (int i = 0; i < Math.min(end, pack.size()); i++) if (matches(type, pack.getStack(i))) return true;
        return false;
    }

    private static int usefulCount(Inventory pack) {
        int count = 0;
        for (int i = 0; i < pack.size(); i++) if (!suppliesOf(pack.getStack(i)).isEmpty()) count += pack.getStack(i).getCount();
        return count;
    }

    private static double horizontal(Vec3d a, Vec3d b) { return Math.hypot(a.x - b.x, a.z - b.z); }
    private static boolean finite(Vec3d value) {
        return Double.isFinite(value.x) && Double.isFinite(value.y) && Double.isFinite(value.z);
    }
    private void fail(String reason) {
        failed = true;
        active = false;
        status = reason;
    }
}
