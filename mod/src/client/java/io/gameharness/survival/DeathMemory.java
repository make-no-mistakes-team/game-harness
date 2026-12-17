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
 * Pre-death equipment and estimated losses. Inventory gains near a site are
 * evidence of recovery; losing sight of a pile isn't.
 */
final class DeathMemory {
    static final int DESPAWN_TICKS = 6000; // 5 minutes in loaded chunks
    static final int SCATTER_RADIUS = 14;
    private static final int MAX_SITES = 4;

    record DeathRecord(
        int life,
        int deathTick,
        BlockPos pos,
        String dimension,
        String cause,
        boolean surfaceAccessible,
        Map<String, Integer> notableItems,
        Map<String, Integer> missingItems
    ) {
        int remainingTicks(int tick) {
            return Math.max(0, DESPAWN_TICKS - Math.max(0, tick - deathTick));
        }

        boolean itemsBurnedLikely() { return areItemsLikelyDestroyed(cause); }
        int worthScore() { return scoreInventoryWorth(missingItems, itemsBurnedLikely()); }
        boolean recovered() { return !notableItems.isEmpty() && missingItems.isEmpty(); }
        boolean partial() { return !missingItems.isEmpty() && !notableItems.equals(missingItems); }

        DeathRecord credit(Map<String, Integer> gains) {
            var remaining = new LinkedHashMap<>(missingItems);
            gains.forEach((id, n) -> remaining.computeIfPresent(id, (key, lost) -> lost > n ? lost - n : null));
            return new DeathRecord(life, deathTick, pos, dimension, cause, surfaceAccessible, notableItems, remaining);
        }
    }

    static DeathRecord loss(int life, int tick, BlockPos pos, String dimension, String cause,
                            boolean surfaceAccessible, Map<String, Integer> inventory) {
        var notable = extractNotableItems(inventory);
        return new DeathRecord(life, tick, pos.toImmutable(), dimension, cause, surfaceAccessible, notable, notable);
    }

    /** The drop clock runs during combat, but only foreground work consumes the approach budget. */
    static final class ReturnJourney {
        enum Result { CONTINUE, EXPIRED, STALLED }
        private TaskRunner.Task order;
        private double closest;
        private int lastApproach;
        private int searchStart = -1;
        private DeathRecord previous;

        Result observe(TaskRunner.Task task, DeathRecord death, double distance, int activeTicks, int tick) {
            if (death != null && death.remainingTicks(tick) == 0) return Result.EXPIRED;
            if (task != order) searchStart = -1;
            if (task != order || !searching() && distance <= closest - 2) {
                order = task;
                closest = distance;
                lastApproach = activeTicks;
            }
            if (distance <= 4.5) beginSearch(activeTicks);
            // Only confirmed gains extend a sweep. A changing route, a glimpse
            // of a stack or an interrupted approach cannot keep it alive.
            if (searching() && previous != death && death != null && death.partial()) lastApproach = activeTicks;
            previous = death;
            if (searching() && activeTicks - searchStart >= 400) return Result.STALLED;
            return activeTicks - lastApproach >= (searching() ? 160 : 600) ? Result.STALLED : Result.CONTINUE;
        }

        void beginSearch(int activeTicks) {
            if (searching()) return;
            searchStart = lastApproach = activeTicks;
        }

        boolean searching() { return searchStart >= 0; }

        int searchTicks(int activeTicks) {
            return activeTicks - searchStart;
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

    private final List<DeathRecord> sites = new ArrayList<>();
    private final Map<String, Integer> creditedStock = new LinkedHashMap<>();
    private int observationTick;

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
            ItemStack cursor = player.currentScreenHandler.getCursorStack();
            if (!cursor.isEmpty()) snap.merge(Registries.ITEM.getId(cursor.getItem()).getPath(), cursor.getCount(), Integer::sum);
            observeInventory(feet, lastAliveDim, currentTick, snap);
        }
    }

    void observeInventory(BlockPos feet, String dimension, int tick, Map<String, Integer> inventory) {
        observationTick = tick;
        // Attribute a gain only once, to the nearest matching site first. A
        // drop/re-pick of the same stack must not settle a second loss.
        List<DeathRecord> nearby = null;
        for (var site : sites) {
            if (site.missingItems().isEmpty() || site.itemsBurnedLikely() || site.remainingTicks(tick) == 0
                    || !dimension.equals(site.dimension())
                    || feet.getSquaredDistance(site.pos()) > SCATTER_RADIUS * SCATTER_RADIUS) continue;
            if (nearby == null) nearby = new ArrayList<>();
            nearby.add(site);
        }
        if (nearby != null) {
            if (nearby.size() > 1) nearby.sort(Comparator.comparingDouble(s -> feet.getSquaredDistance(s.pos())));
            for (var site : nearby) {
                Map<String, Integer> gains = null;
                for (var e : site.missingItems().entrySet()) {
                    String id = e.getKey();
                    int before = Math.max(lastAliveInv.getOrDefault(id, 0), creditedStock.getOrDefault(id, 0));
                    int n = Math.min(e.getValue(), inventory.getOrDefault(id, 0) - before);
                    if (n <= 0) continue;
                    if (gains == null) gains = new LinkedHashMap<>();
                    gains.put(id, n);
                    creditedStock.put(id, before + n);
                }
                if (gains != null) sites.set(sites.indexOf(site), site.credit(gains));
            }
        }
        lastAliveInv = inventory;
    }

    void recordDeath(int life, int currentTick, BlockPos fallbackPos, String fallbackDim) {
        BlockPos pos = lastAlivePos != null ? lastAlivePos : (fallbackPos != null ? fallbackPos.toImmutable() : BlockPos.ORIGIN);
        String dim = lastAliveDim != null ? lastAliveDim : (fallbackDim != null ? fallbackDim : "minecraft:overworld");
        boolean recentHostile = !lastNearbyThreat.isEmpty() && (currentTick - lastNearbyThreatTick) <= 100;
        String cause = classifyDeathCause(
            lastInLava, lastVoidFall, lastInFire, lastInCactus,
            lastSubmergedLowAir, lastFallDistance, recentHostile ? lastNearbyThreat : ""
        );
        remember(loss(life, currentTick, pos, dim, cause, lastSurfaceAccessible, lastAliveInv));
    }

    void remember(DeathRecord loss) {
        observationTick = loss.deathTick();
        sites.removeIf(s -> s.missingItems().isEmpty() || s.itemsBurnedLikely() || s.remainingTicks(observationTick) == 0);
        sites.addFirst(loss);
        if (sites.size() > MAX_SITES) sites.removeLast();
        creditedStock.clear();
        lastAliveInv = Map.of();
        lastNearbyThreat = "";
    }

    /** Player-only planning can still prefer an earlier kit over a cheap second death. */
    DeathRecord lastDeath() {
        if (sites.isEmpty()) return null;
        DeathRecord best = sites.getFirst();
        for (int i = 1; i < sites.size(); i++) {
            DeathRecord old = sites.get(i);
            if (old.dimension().equals(lastAliveDim) && old.remainingTicks(observationTick) > 300
                    && old.worthScore() >= 25 && (best.worthScore() < 20 || best.worthScore() * 2 < old.worthScore())) {
                best = old;
            }
        }
        return best;
    }

    /** A model's unqualified last_death always means the most recent death it was shown. */
    DeathRecord deathAt(BlockPos requested, String dimension) {
        if (requested == null) return sites.isEmpty() ? null : sites.getFirst();
        DeathRecord nearest = null;
        double best = 4.5 * 4.5;
        for (var site : sites) {
            double distance = requested.getSquaredDistance(site.pos());
            if (distance > 4.5 * 4.5) continue;
            boolean local = site.dimension().equals(dimension);
            if (nearest != null && !local && nearest.dimension().equals(dimension)) continue;
            // Two deaths can share a block. Explicit coordinates can still
            // select the first pile after the second is empty or accounted for.
            if (nearest == null || local && !nearest.dimension().equals(dimension) || distance < best
                    || local && site.pos().equals(nearest.pos()) && !site.missingItems().isEmpty()
                        && (nearest.missingItems().isEmpty() || nearest.itemsBurnedLikely())) {
                nearest = site;
                best = distance;
            }
        }
        return nearest;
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
            } else if (id.endsWith("_pickaxe") || id.endsWith("_axe") || id.endsWith("_sword")
                    || id.endsWith("_shovel") || id.endsWith("_hoe") || id.endsWith("_helmet")
                    || id.endsWith("_boots") || id.endsWith("_chestplate") || id.endsWith("_leggings")
                    || id.endsWith("_bed") || id.equals("crafting_table") || id.equals("furnace")
                    || id.equals("blast_furnace") || id.equals("smoker") || id.equals("coal")
                    || id.equals("charcoal") || id.equals("torch")) {
                score += 3 * Math.min(n, 8);
            } else if (id.endsWith("_log") || id.endsWith("_planks") || id.equals("cobblestone")) {
                score += Math.min(n, 16) / 4;
            }
        }
        return score;
    }

    static Map<String, Integer> extractNotableItems(Map<String, Integer> inv) {
        Map<String, Integer> out = new LinkedHashMap<>();
        if (inv == null || inv.isEmpty()) return out;
        List<Map.Entry<String, Integer>> ranked = new ArrayList<>();
        for (var e : inv.entrySet()) {
            int single = scoreInventoryWorth(Map.of(e.getKey(), e.getValue()), false);
            if (single > 0 && !e.getKey().equals("cobblestone") && !e.getKey().endsWith("_log")
                    && !e.getKey().endsWith("_planks")) ranked.add(e);
        }
        ranked.sort(Comparator.comparingInt(
            (Map.Entry<String, Integer> e) -> scoreInventoryWorth(Map.of(e.getKey(), e.getValue()), false)
        ).reversed());
        for (var entry : ranked) out.put(entry.getKey(), entry.getValue());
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

    void addDeathState(JsonObject root, BlockPos currentPos, String currentDim, int currentTick, boolean hasPickaxe) {
        if (sites.isEmpty()) return;
        root.add("lastDeath", toJson(sites.getFirst(), currentPos, currentDim, currentTick, hasPickaxe));
        if (sites.size() == 1) return;
        var earlier = new JsonArray();
        for (int i = 1; i < sites.size(); i++) {
            var site = sites.get(i);
            if (!site.missingItems().isEmpty() && site.remainingTicks(currentTick) > 0) {
                earlier.add(toJson(site, currentPos, currentDim, currentTick, hasPickaxe));
            }
        }
        if (!earlier.isEmpty()) root.add("earlierUnresolvedDeaths", earlier);
    }

    private static JsonObject toJson(DeathRecord lastDeath, BlockPos currentPos, String currentDim,
                                     int currentTick, boolean hasPickaxe) {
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
        o.addProperty("partial", lastDeath.partial());
        var missing = new JsonObject();
        lastDeath.missingItems().forEach(missing::addProperty);
        o.add("missingItems", missing);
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
