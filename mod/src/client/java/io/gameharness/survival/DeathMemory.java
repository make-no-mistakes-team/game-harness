package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.block.Blocks;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;

/**
 * Client-side memory of the player's last death across respawns.
 * Captures pre-death inventory, location, dimension, and likely cause from
 * honest local observations so the agent can decide whether a corpse run is
 * worthwhile, safe, and reachable before items despawn.
 */
final class DeathMemory {
    static final int DESPAWN_TICKS = 6000; // 5 minutes in loaded chunks

    record DeathRecord(
        int life,
        int deathTick,
        BlockPos pos,
        String dimension,
        String cause,
        boolean itemsBurnedLikely,
        Map<String, Integer> notableItems,
        int worthScore,
        boolean surfaceAccessible,
        boolean recovered
    ) {
        int remainingTicks(int tick) {
            return Math.max(0, DESPAWN_TICKS - Math.max(0, tick - deathTick));
        }

        DeathRecord withRecovered() {
            return new DeathRecord(life, deathTick, pos, dimension, cause,
                itemsBurnedLikely, notableItems, worthScore, surfaceAccessible, true);
        }
    }

    /** The drop clock runs during combat, but only foreground work consumes the approach budget. */
    static final class ReturnJourney {
        enum Result { CONTINUE, EXPIRED, STALLED }
        private TaskRunner.Task order;
        private double closest;
        private int lastApproach;

        Result observe(TaskRunner.Task task, DeathRecord death, double distance, int activeTicks, int tick) {
            if (death != null && death.remainingTicks(tick) == 0) return Result.EXPIRED;
            if (task != order || distance <= closest - 2 || closest > 4.5 && distance <= 4.5) {
                order = task;
                closest = distance;
                lastApproach = activeTicks;
            }
            // Allow time to go around a ravine. Near the drop site, bound the
            // search for missing or unreachable items more tightly.
            int allowance = closest <= 4.5 ? 160 : 600;
            return activeTicks - lastApproach >= allowance ? Result.STALLED : Result.CONTINUE;
        }

        int searchTicks(int activeTicks) {
            return activeTicks - lastApproach;
        }
    }

    // Rolling pre-death snapshot updated while alive (inventory clears before DeathScreen appears!)
    private BlockPos lastAlivePos;
    private String lastAliveDim = "minecraft:overworld";
    private Map<String, Integer> lastAliveInv = Map.of();
    private boolean lastInLava;
    private boolean lastInFire;
    private boolean lastInCactus;
    private boolean lastSubmergedLowAir;
    private boolean lastVoidFall;
    private float lastFallDistance;
    private String lastNearbyThreat = "";
    private int lastNearbyThreatTick = -1000;
    private boolean lastSurfaceAccessible;

    private DeathRecord lastDeath;
    private int ticksNearDeathSite;
    private boolean pickedUpKit;

    void observeAlive(ClientPlayerEntity player, ClientWorld world, Perception perception, int currentTick) {
        if (player == null || world == null || !player.isAlive() || player.getHealth() <= 0f) return;
        BlockPos feet = player.getBlockPos();
        lastAlivePos = feet.toImmutable();
        lastAliveDim = world.getRegistryKey().getValue().toString();
        lastInLava = player.isInLava()
            || world.getBlockState(feet).isOf(Blocks.LAVA)
            || world.getBlockState(feet.down()).isOf(Blocks.LAVA);
        lastInFire = world.getBlockState(feet).isOf(Blocks.FIRE)
            || world.getBlockState(feet).isOf(Blocks.SOUL_FIRE)
            || world.getBlockState(feet.down()).isOf(Blocks.MAGMA_BLOCK);
        lastInCactus = world.getBlockState(feet).isOf(Blocks.CACTUS);
        lastSubmergedLowAir = player.isSubmergedInWater() && player.getAir() <= 20;
        lastVoidFall = player.getY() < world.getBottomY() - 2;
        lastFallDistance = player.fallDistance;
        lastSurfaceAccessible = feet.getY() >= 52
            || world.getLightLevel(net.minecraft.world.LightType.SKY, feet) >= 6;

        // Track closest visible hostile so death cause is accurate
        if (perception != null && !perception.visibleHostiles().isEmpty()) {
            LivingEntity nearest = null;
            double bestSq = 20.0 * 20.0;
            for (LivingEntity h : perception.visibleHostiles()) {
                if (h == null || !h.isAlive()) continue;
                double dSq = h.squaredDistanceTo(player);
                if (dSq < bestSq) {
                    bestSq = dSq;
                    nearest = h;
                }
            }
            if (nearest != null) {
                lastNearbyThreat = Registries.ENTITY_TYPE.getId(nearest.getType()).getPath();
                lastNearbyThreatTick = currentTick;
            }
        }

        // Snapshot inventory every 5 ticks or whenever hurt/low health
        if (currentTick % 5 == 0 || player.getHealth() <= 10.0f || lastAliveInv.isEmpty()) {
            Map<String, Integer> snap = new LinkedHashMap<>();
            var inv = player.getInventory();
            for (int i = 0; i < inv.size(); i++) {
                ItemStack st = inv.getStack(i);
                if (st.isEmpty()) continue;
                String id = Registries.ITEM.getId(st.getItem()).getPath();
                snap.merge(id, st.getCount(), Integer::sum);
            }
            if (!pickedUpKit && lastDeath != null && !lastDeath.recovered() && lastDeath.remainingTicks(currentTick) > 0
                    && lastDeath.dimension().equals(lastAliveDim) && feet.getSquaredDistance(lastDeath.pos()) <= 14 * 14) {
                pickedUpKit = kitGain(lastDeath, lastAliveInv, snap);
            }
            lastAliveInv = snap;
        }

        // Check if we returned to the previous death site and cleared its drops
        if (pickedUpKit && lastDeath != null && !lastDeath.recovered()
                && lastDeath.dimension().equals(lastAliveDim)
                && feet.getSquaredDistance(lastDeath.pos()) <= 6.5 * 6.5) {
            boolean anyDropsNearby = false;
            if (perception != null) {
                for (var drop : perception.visibleDrops()) {
                    if (drop != null && drop.isAlive()
                            && drop.getBlockPos().getSquaredDistance(lastDeath.pos()) <= 10.0 * 10.0) {
                        anyDropsNearby = true;
                        break;
                    }
                }
            }
            if (!anyDropsNearby) {
                ticksNearDeathSite++;
                if (ticksNearDeathSite >= 25) {
                    lastDeath = lastDeath.withRecovered();
                    ticksNearDeathSite = 0;
                }
            } else {
                ticksNearDeathSite = 0;
            }
        } else {
            ticksNearDeathSite = 0;
        }
    }

    void recordDeath(int life, int currentTick, BlockPos fallbackPos, String fallbackDim) {
        BlockPos pos = lastAlivePos != null ? lastAlivePos : (fallbackPos != null ? fallbackPos.toImmutable() : BlockPos.ORIGIN);
        String dim = lastAliveDim != null ? lastAliveDim : (fallbackDim != null ? fallbackDim : "minecraft:overworld");
        boolean recentHostile = !lastNearbyThreat.isEmpty() && (currentTick - lastNearbyThreatTick) <= 100;
        String cause = classifyDeathCause(
            lastInLava, lastVoidFall, lastInFire, lastInCactus,
            lastSubmergedLowAir, lastFallDistance, recentHostile ? lastNearbyThreat : ""
        );
        boolean burned = areItemsLikelyDestroyed(cause);
        Map<String, Integer> notable = extractNotableItems(lastAliveInv);
        int worth = scoreInventoryWorth(lastAliveInv, burned);
        if (!shouldPreservePreviousDeath(lastDeath, worth, burned, currentTick)) {
            lastDeath = new DeathRecord(
                life, currentTick, pos, dim, cause, burned, notable, worth, lastSurfaceAccessible, false
            );
        }
        pickedUpKit = false;
        ticksNearDeathSite = 0;
    }

    /**
     * Never let an empty or low-value death during a corpse run overwrite an active,
     * unrecovered, unburned high-value death record that still has time before despawn.
     */
    static boolean shouldPreservePreviousDeath(
        DeathRecord prev,
        int newWorth,
        boolean newBurned,
        int currentTick
    ) {
        if (prev == null || prev.recovered() || prev.itemsBurnedLikely()) return false;
        if (prev.worthScore() < 25) return false;
        if (prev.remainingTicks(currentTick) <= 300) return false;
        return newBurned || newWorth < 20 || newWorth * 2 < prev.worthScore();
    }

    static boolean kitGain(DeathRecord death, Map<String, Integer> before, Map<String, Integer> after) {
        for (String id : death.notableItems().keySet()) {
            if (after.getOrDefault(id, 0) > before.getOrDefault(id, 0)) return true;
        }
        return false;
    }

    DeathRecord lastDeath() {
        return lastDeath;
    }

    static String classifyDeathCause(
        boolean inLava,
        boolean voidFall,
        boolean inFire,
        boolean inCactus,
        boolean submergedLowAir,
        float fallDistance,
        String recentHostile
    ) {
        if (voidFall) return "void";
        if (inLava) return "lava";
        if (inCactus) return "cactus";
        if (submergedLowAir) return "drowning";
        if (fallDistance >= 5.0f) return "fall";
        if (recentHostile != null && !recentHostile.isEmpty()) return recentHostile;
        if (inFire) return "fire";
        return "unknown";
    }

    static boolean areItemsLikelyDestroyed(String cause) {
        if (cause == null) return false;
        return switch (cause) {
            case "lava", "void", "cactus" -> true;
            default -> false;
        };
    }

    /** Compute how worthwhile dropped items are to recover (0 = skip, >=30 = solid kit, >=70 = high-value gear). */
    static int scoreInventoryWorth(Map<String, Integer> inv, boolean itemsDestroyed) {
        if (itemsDestroyed || inv == null || inv.isEmpty()) return 0;
        int score = 0;
        for (var e : inv.entrySet()) {
            String id = e.getKey();
            int n = e.getValue();
            if (n <= 0) continue;
            if (id.contains("netherite_") || id.equals("elytra") || id.equals("totem_of_undying")
                    || id.equals("dragon_egg") || id.equals("nether_star")) {
                score += 120 * Math.min(n, 3);
            } else if (id.contains("diamond_") || id.equals("diamond") || id.equals("ender_eye")
                    || id.equals("blaze_rod") || id.equals("blaze_powder") || id.equals("obsidian")
                    || id.equals("ancient_debris") || id.equals("enchanting_table")) {
                score += 35 * Math.min(n, 8);
            } else if (id.equals("water_bucket") || id.equals("bucket") || id.equals("lava_bucket")
                    || id.equals("flint_and_steel") || id.equals("shield") || id.equals("ender_pearl")
                    || id.startsWith("iron_") || id.equals("bow") || id.equals("golden_apple")) {
                score += 22 * Math.min(n, 6);
            } else if (id.equals("raw_iron") || id.equals("raw_gold") || id.equals("gold_ingot")
                    || id.equals("flint") || id.equals("cooked_beef") || id.equals("cooked_porkchop")
                    || id.equals("cooked_mutton") || id.equals("cooked_chicken") || id.equals("bread")) {
                score += 6 * Math.min(n, 16);
            } else if (id.startsWith("stone_") || id.equals("furnace") || id.equals("coal")
                    || id.equals("charcoal") || id.equals("torch")) {
                score += 3 * Math.min(n, 8);
            } else if (id.endsWith("_log") || id.endsWith("_planks") || id.equals("cobblestone")) {
                score += Math.min(n, 16) / 4;
            }
            // Wooden tools, dirt, gravel, seeds, saplings intentionally score 0 (faster to recraft!)
        }
        return score;
    }

    static Map<String, Integer> extractNotableItems(Map<String, Integer> inv) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (inv == null || inv.isEmpty()) return out;
        List<Map.Entry<String, Integer>> ranked = new ArrayList<>();
        for (var e : inv.entrySet()) {
            int single = scoreInventoryWorth(Map.of(e.getKey(), e.getValue()), false);
            if (single > 0) ranked.add(e);
        }
        ranked.sort(Comparator.comparingInt(
            (Map.Entry<String, Integer> e) -> scoreInventoryWorth(Map.of(e.getKey(), e.getValue()), false)
        ).reversed());
        for (int i = 0; i < Math.min(10, ranked.size()); i++) {
            out.put(ranked.get(i).getKey(), ranked.get(i).getValue());
        }
        return out;
    }

    /**
     * Evaluate whether attempting a corpse run is sensible right now based on
     * survival of items, value, proximity, despawn window, and reachability.
     */
    static boolean isRecoveryRecommended(
        DeathRecord rec,
        BlockPos currentPos,
        String currentDim,
        int currentTick
    ) {
        return isRecoveryRecommended(rec, currentPos, currentDim, currentTick, true);
    }

    static boolean isRecoveryRecommended(
        DeathRecord rec,
        BlockPos currentPos,
        String currentDim,
        int currentTick,
        boolean hasPickaxe
    ) {
        if (rec == null || rec.recovered()) return false;
        if (!rec.dimension().equals(currentDim)) return false;
        if (rec.itemsBurnedLikely()) return false;
        if (rec.worthScore() < 25) return false;
        // Do not send a naked freshly-respawned player to stare down a deep underground cave/ravine drop!
        if (!rec.surfaceAccessible() && !hasPickaxe && (currentPos.getY() - rec.pos().getY()) > 16) {
            return false;
        }
        int remainingSec = rec.remainingTicks(currentTick) / 20;
        if (remainingSec < 40) return false;
        double dist = Math.sqrt(currentPos.getSquaredDistance(rec.pos()));
        if ((!rec.surfaceAccessible() && dist > 95) || (rec.worthScore() < 70 && dist > 180)) return false;
        // A valuable surface kit can warrant a longer trip. Allow for broken
        // terrain, detours and fights rather than assuming uninterrupted sprinting.
        double speed = rec.surfaceAccessible() ? 1.2 : 1.0;
        return (dist / speed) + 15.0 < remainingSec;
    }

    JsonObject toJson(BlockPos currentPos, String currentDim, int currentTick, boolean hasPickaxe) {
        if (lastDeath == null) return null;
        JsonObject o = new JsonObject();
        o.addProperty("life", lastDeath.life());
        o.addProperty("x", lastDeath.pos().getX());
        o.addProperty("y", lastDeath.pos().getY());
        o.addProperty("z", lastDeath.pos().getZ());
        o.addProperty("dimension", lastDeath.dimension());
        o.addProperty("sameDimension", lastDeath.dimension().equals(currentDim));
        double dist = Math.hypot(currentPos.getX() - lastDeath.pos().getX(), currentPos.getZ() - lastDeath.pos().getZ());
        o.addProperty("dist", Math.round(dist));
        int ageSec = Math.max(0, (currentTick - lastDeath.deathTick()) / 20);
        o.addProperty("ageSec", ageSec);
        o.addProperty("despawnRemainingSec", lastDeath.remainingTicks(currentTick) / 20);
        o.addProperty("cause", lastDeath.cause());
        o.addProperty("itemsBurnedLikely", lastDeath.itemsBurnedLikely());
        o.addProperty("worthScore", lastDeath.worthScore());
        o.addProperty("surfaceAccessible", lastDeath.surfaceAccessible());
        o.addProperty("recovered", lastDeath.recovered());
        boolean needsPick = !lastDeath.surfaceAccessible() && !hasPickaxe && (currentPos.getY() - lastDeath.pos().getY()) > 16;
        o.addProperty("needsPickaxeForUnderground", needsPick);
        o.addProperty("recoveryRecommended", isRecoveryRecommended(lastDeath, currentPos, currentDim, currentTick, hasPickaxe));
        JsonArray items = new JsonArray();
        for (var e : lastDeath.notableItems().entrySet()) {
            items.add(e.getKey() + "x" + e.getValue());
        }
        o.add("notableItems", items);
        return o;
    }
}
