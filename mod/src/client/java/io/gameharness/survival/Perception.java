package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.ObjIntConsumer;
import java.util.function.Predicate;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.CaveVines;
import net.minecraft.block.CropBlock;
import net.minecraft.block.EndPortalFrameBlock;
import net.minecraft.block.FenceBlock;
import net.minecraft.block.FenceGateBlock;
import net.minecraft.block.SweetBerryBushBlock;
import net.minecraft.block.WallBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EyeOfEnderEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.boss.dragon.EnderDragonEntity;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.entity.decoration.EndCrystalEntity;
import net.minecraft.entity.mob.AbstractSkeletonEntity;
import net.minecraft.entity.mob.BlazeEntity;
import net.minecraft.entity.mob.CreeperEntity;
import net.minecraft.entity.mob.DrownedEntity;
import net.minecraft.entity.mob.EndermanEntity;
import net.minecraft.entity.mob.GhastEntity;
import net.minecraft.entity.mob.HostileEntity;
import net.minecraft.entity.mob.Monster;
import net.minecraft.entity.mob.PiglinActivity;
import net.minecraft.entity.mob.PiglinEntity;
import net.minecraft.entity.mob.PillagerEntity;
import net.minecraft.entity.mob.SpiderEntity;
import net.minecraft.entity.mob.WitchEntity;
import net.minecraft.entity.mob.ZombieEntity;
import net.minecraft.entity.mob.ZombifiedPiglinEntity;
import net.minecraft.entity.passive.AnimalEntity;
import net.minecraft.entity.passive.ChickenEntity;
import net.minecraft.entity.passive.CowEntity;
import net.minecraft.entity.passive.PigEntity;
import net.minecraft.entity.passive.PolarBearEntity;
import net.minecraft.entity.passive.RabbitEntity;
import net.minecraft.entity.passive.SheepEntity;
import net.minecraft.entity.projectile.PersistentProjectileEntity;
import net.minecraft.entity.projectile.ProjectileEntity;
import net.minecraft.entity.projectile.AbstractFireballEntity;
import net.minecraft.entity.projectile.FireballEntity;
import net.minecraft.entity.projectile.SmallFireballEntity;
import net.minecraft.entity.projectile.TridentEntity;
import net.minecraft.fluid.FluidState;
import net.minecraft.item.CrossbowItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.World;
import net.minecraft.world.chunk.WorldChunk;

/**
 * Non-cheaty player perception & belief map:
 * - Frustum/raycast optical sight (transmitting through leaves/glass via AgentOpticalSight)
 * - Physical contact awareness (immediately adjacent blocks)
 * - Encounter-scoped combat-flow geometry (nearest surfaces within radius 4, stopping at first solid barrier)
 * - Explicit diagnostic-only ore coordinate target reveal (strictly gated behind -Dgh.agent.reveal_ores=true)
 */
final class Perception {
    private static final int MEMORY_LIMIT = 96_000;
    private static final double SIGHT_RANGE = 64.0;
    private static final double MAX_RENDER_SIGHT_RANGE = 192.0;
    static final double TREE_MEMORY_RANGE = MAX_RENDER_SIGHT_RANGE;
    private static final int COMBAT_FLOW_TICKS = 100;
    private static final int COMBAT_FLOW_RADIUS = 4;
    private static final int HOSTILE_MEMORY_TICKS = 90; // 4.5s short-term occlusion memory
    private static final int AUDIO_CUE_TTL_TICKS = 220; // ~11s rolling auditory awareness

    /** Honest directional sound cue matching vanilla subtitles (coarse bearing + proximity bucket, never exact coords). */
    record AudioCue(String category, String direction, double bearingRad, String proximity, int tick) {}

    static double computeRenderSightRange(int viewDistanceChunks) {
        return Math.max(SIGHT_RANGE, Math.min(MAX_RENDER_SIGHT_RANGE, viewDistanceChunks * 16.0 - 8.0));
    }

    static String quantizeCompass8(double dx, double dz) {
        double deg = Math.toDegrees(Math.atan2(dz, dx)); // 0=E, 90=S, -90=N, +-180=W
        int sector = (int) Math.floor((deg + 202.5) / 45.0) & 7;
        return switch (sector) {
            case 0 -> "W";
            case 1 -> "NW";
            case 2 -> "N";
            case 3 -> "NE";
            case 4 -> "E";
            case 5 -> "SE";
            case 6 -> "S";
            default -> "SW";
        };
    }

    static double quantizeBearingRad(double dx, double dz) {
        double raw = Math.atan2(dz, dx);
        double step = Math.PI / 8.0; // 22.5-deg coarse human auditory quantization
        return Math.round(raw / step) * step;
    }

    enum OreKind { COAL, IRON, DIAMOND }

    record ObservedBlock(BlockState state, int tick, boolean combatFlow) {}

    /** Genuinely sight-observed cave opening, ravine chasm, or underground passage air cell. */
    record CaveSight(BlockPos pos, int minFloorY, int skyLight, boolean ravineLike, int tick) {}

    record RememberedHostile(
        int entityId,
        CombatPlanner.ThreatKind kind,
        Vec3d lastPos,
        Vec3d lastVel,
        int lastSeenTick,
        float lastCreeperFuse,
        boolean lastCreeperSwelling,
        boolean lastRangedDrawing,
        int clearSpotTicks
    ) {
        Vec3d estimatedPos(int currentTick) {
            int dt = Math.min(12, Math.max(0, currentTick - lastSeenTick));
            return lastPos.add(lastVel.multiply(dt * 0.55));
        }

        RememberedHostile withClearSpotTicks(int ticks) {
            return new RememberedHostile(
                entityId, kind, lastPos, lastVel, lastSeenTick,
                lastCreeperFuse, lastCreeperSwelling, lastRangedDrawing, ticks
            );
        }
    }

    private final MinecraftClient client;
    private final AgentOpticalSight opticalSight;
    private final boolean diagnosticRevealOres;

    // BlockPos and chunk keys have no dimension. Swap the entire terrain, including
    // every derived index, before recording the first observation after a transfer.
    private static final class Terrain {
        final Map<Long, ObservedBlock> memory = new HashMap<>(8192);
        final WalkedStairs stairs = new WalkedStairs();
        final Map<BlockPos, String> landmarks = new HashMap<>();
        final Set<BlockPos> frames = new HashSet<>();
        final Set<BlockPos> logs = new HashSet<>();
        final Set<BlockPos> leaves = new HashSet<>();
        final Set<BlockPos> stone = new HashSet<>();
        final Set<BlockPos> coal = new HashSet<>();
        final Set<BlockPos> iron = new HashSet<>();
        final Set<BlockPos> gold = new HashSet<>();
        final Set<BlockPos> diamond = new HashSet<>();
        final Set<BlockPos> water = new HashSet<>();
        final WaterBanks banks = new WaterBanks();
        final LinkedHashSet<BlockPos> ground = new LinkedHashSet<>();
        final Set<BlockPos> lava = new HashSet<>();
        // Keep a small sample beyond the local resource index for return trips.
        final LinkedHashSet<BlockPos> lavaHistory = new LinkedHashSet<>();
        final SurfaceLava surfaceLava = new SurfaceLava();
        final Set<BlockPos> gravel = new HashSet<>();
        final Set<BlockPos> berries = new HashSet<>();
        final Set<BlockPos> forage = new HashSet<>();
        final Set<BlockPos> containers = new HashSet<>();
        final Set<BlockPos> tables = new HashSet<>();
        final Set<BlockPos> furnaces = new HashSet<>();
        final Set<BlockPos> torches = new HashSet<>();
        final Map<Long, CaveLight> caveLights = new HashMap<>(128);
        final Map<Long, CaveSight> caveSights = new HashMap<>(256);

        // Diagnostic targets are separate from observations, but dimension-local too.
        final Set<BlockPos> diagCoal = new HashSet<>();
        final Set<BlockPos> diagIron = new HashSet<>();
        final Set<BlockPos> diagDiamond = new HashSet<>();
        final Set<Long> scannedDiagChunks = new HashSet<>();
        final Set<Long> retiredDiagOres = new HashSet<>();
    }

    private final Map<RegistryKey<World>, Terrain> dimensions = new HashMap<>();
    private RegistryKey<World> dimension;
    final Outlook outlook = new Outlook();
    final MasonryView masonry = new MasonryView();
    private Terrain terrain = new Terrain();
    private final Map<Long, BlockState> combatFlowMemory = new HashMap<>(256);
    private final Map<Long, CombatPlanner.CellKind> physicalGeometry = new HashMap<>(32);
    private final ArrayDeque<AudioCue> audioCues = new ArrayDeque<>();
    // Keep the listener's position, not the sound's. A bearing from another part of a cave is misleading.
    interface Hearing {
        AudioCue cue();
        BlockPos heardAt();

        default double alongBearing(BlockPos pos) {
            return (pos.getX() - heardAt().getX()) * Math.cos(cue().bearingRad())
                + (pos.getZ() - heardAt().getZ()) * Math.sin(cue().bearingRad());
        }

        default boolean sameSector(Hearing other) {
            return Math.abs(heardAt().getY() - other.heardAt().getY()) < 2
                && heardAt().getSquaredDistance(other.heardAt()) < 9
                && cue().proximity().equals(other.cue().proximity())
                && Math.cos(cue().bearingRad() - other.cue().bearingRad()) > .92;
        }
    }

    record WaterSound(AudioCue cue, BlockPos heardAt) implements Hearing {
        AudioCue nearby(BlockPos feet, int now) {
            return now - cue.tick() <= AUDIO_CUE_TTL_TICKS && heardAt.getSquaredDistance(feet) <= 12 * 12
                ? cue : null;
        }
    }
    private final List<WaterSound> waterSounds = new ArrayList<>();
    private final List<LavaSearch.Sound> lavaSounds = new ArrayList<>();
    // Views belong to this life and dimension. A remembered bank survives
    // travel, but crossing the local search radius does not reset its views.
    private List<LavaSearch.Trial> lavaTrials = new ArrayList<>();
    List<LavaSearch.Trial> lavaTrials() { return lavaTrials; }

    private int searchEpoch;

    int searchEpoch() { return searchEpoch; }

    // One recent sample per listening position, direction and distance band. Repeated
    // pops in the same sector shouldn't evict the other side of a fork.
    synchronized void hear(AudioCue cue, BlockPos feet) {
        if ("water".equals(cue.category())) retain(waterSounds, new WaterSound(cue, feet.toImmutable()));
        if ("lava".equals(cue.category())) retain(lavaSounds, new LavaSearch.Sound(cue, feet.toImmutable()));
        audioCues.addLast(cue);
        while (audioCues.size() > 16) audioCues.pollFirst();
    }

    private <T extends Hearing> void retain(List<T> history, T sample) {
        history.removeIf(prior -> {
            if (!sample.sameSector(prior)) return false;
            // Do not let a sequence of small turns or single steps move one
            // sample all the way around a fork. Keep the existing size and TTL.
            if (sample instanceof LavaSearch.Sound next && !next.sameBin(prior)) return false;
            audioCues.remove(prior.cue());
            return true;
        });
        history.addFirst(sample);
        if (history.size() > 16) history.removeLast();
    }

    private net.minecraft.client.sound.SoundInstanceListener soundListener;

    private ObjIntConsumer<Vec3d> explosionListener;

    // Live entity observations (visible or recently contacted — NEVER X-ray through solid walls!)
    private final List<LivingEntity> visibleHostiles = new ArrayList<>();
    private final Map<Integer, RememberedHostile> hostileMemory = new HashMap<>();
    private final List<Entity> incomingProjectiles = new ArrayList<>();
    private final List<AnimalEntity> visibleFoodAnimals = new ArrayList<>();
    private final List<LivingEntity> visibleLiving = new ArrayList<>();
    private final List<ItemEntity> visibleDrops = new ArrayList<>();
    private final List<EndCrystalEntity> visibleCrystals = new ArrayList<>();
    private final List<EyeOfEnderEntity> visibleEyes = new ArrayList<>();
    private final Set<Integer> seenHostileIds = new HashSet<>();
    private int observedHostileKills;

    private int tick;
    private int combatFlowUntilTick = -1;
    private float lastHealth = Float.NaN;
    private DamageSource previousSource;
    private DamageHistory damage = new DamageHistory();
    final PolarBearSafety bears = new PolarBearSafety();
    private int raySweepPhase;

    /** A health change by itself says nothing about an attacker or its location. */
    static final class DamageHistory {
        int lastHurtTick = -1000;
        int lastAttackTick = -1000;
        private int lastFireTick = -1000;
        private String cause = "unknown";

        void record(int tick, String cause, boolean selfInflicted) {
            this.cause = cause;
            lastHurtTick = tick;
            switch (cause) {
                case "on_fire", "in_fire", "lava", "campfire" -> lastFireTick = tick;
                case "mob_attack", "mob_attack_no_aggro", "player_attack", "sting", "mace_smash",
                     "arrow", "trident", "mob_projectile", "spit", "wind_charge", "fireball",
                     "wither_skull", "thrown", "indirect_magic", "player_explosion", "sonic_boom" -> {
                    if (!selfInflicted) lastAttackTick = tick;
                }
            }
        }

        boolean checkBehind(int tick) {
            return lastAttackTick == lastHurtTick && tick - lastAttackTick < 10;
        }

        boolean recentFireDamage(int tick) { return tick - lastFireTick <= 40; }
    }

    Perception(MinecraftClient client, boolean diagnosticRevealOres) {
        this.client = client;
        this.opticalSight = new AgentOpticalSight(client);
        this.diagnosticRevealOres = diagnosticRevealOres;
        attachSoundListener();
    }

    void onExplosion(ObjIntConsumer<Vec3d> listener) {
        explosionListener = listener;
    }

    private void attachSoundListener() {
        if (client == null || client.getSoundManager() == null || soundListener != null) return;
        soundListener = (sound, soundSet, range) -> {
            var player = client.player;
            if (player == null || sound == null || sound.getId() == null) return;
            String path = sound.getId().getPath();
            if (path.equals("entity.generic.explode") && explosionListener != null
                    && player.getWorld().getRegistryKey() == dimension) {
                Vec3d origin = new Vec3d(sound.getX(), sound.getY(), sound.getZ());
                if (player.getEyePos().squaredDistanceTo(origin) <= range * range) {
                    explosionListener.accept(origin, tick);
                }
                return;
            }
            String category = classifyAudioCue(path);
            if (category == null) return;
            double dx = sound.getX() - player.getX();
            double dz = sound.getZ() - player.getZ();
            double dist = Math.hypot(dx, dz);
            if (dist < 1.5 || dist > 48.0) return;
            if (!"food_animal".equals(category)) {
                dist = Math.hypot(dist, sound.getY() - player.getEyeY());
                if (dist > range) return;
            }
            String prox = dist <= 12.0 ? "close" : (dist <= 24.0 ? "medium" : "far");
            AudioCue cue = new AudioCue(category, quantizeCompass8(dx, dz), quantizeBearingRad(dx, dz), prox, tick);
            if (player.getWorld().getRegistryKey() != dimension) return;
            hear(cue, player.getBlockPos());
        };
        client.getSoundManager().registerListener(soundListener);
    }

    void close() {
        explosionListener = null;
        if (client != null && client.getSoundManager() != null && soundListener != null) {
            client.getSoundManager().unregisterListener(soundListener);
            soundListener = null;
        }
    }

    static String classifyAudioCue(String soundPath) {
        if (soundPath == null) return null;
        if (soundPath.contains("lava.pop") || soundPath.contains("lava.ambient")) return "lava";
        if (soundPath.contains("water.ambient")) return "water";
        if (soundPath.equals("entity.blaze.ambient") || soundPath.equals("entity.blaze.shoot")) return "blaze";
        if (soundPath.equals("entity.enderman.ambient") || soundPath.equals("entity.enderman.scream")) return "enderman";
        if (soundPath.equals("entity.ghast.ambient")) return "ghast";
        if (soundPath.contains("cow.ambient") || soundPath.contains("sheep.ambient")
                || soundPath.contains("pig.ambient") || soundPath.contains("chicken.ambient")) {
            return "food_animal";
        }
        return null;
    }

    synchronized List<AudioCue> recentAudioCues(int currentTick) {
        List<AudioCue> out = new ArrayList<>();
        for (AudioCue c : audioCues) {
            if (currentTick - c.tick() <= AUDIO_CUE_TTL_TICKS) {
                out.add(c);
            }
        }
        return out;
    }

    AudioCue recentWaterAudio(int currentTick) {
        if (client == null || client.player == null) return null;
        var sounds = recentWaterSounds(client.player.getBlockPos(), currentTick);
        return sounds.isEmpty() ? null : sounds.getFirst().cue();
    }

    synchronized List<WaterSound> recentWaterSounds(BlockPos feet, int currentTick) {
        return waterSounds.stream().filter(s -> s.nearby(feet, currentTick) != null).toList();
    }

    synchronized List<LavaSearch.Sound> recentLavaSounds(BlockPos feet, int currentTick) {
        return lavaSounds.stream().filter(s -> s.nearby(feet, currentTick) != null).toList();
    }

    synchronized LavaSearch.Sound recentLavaSound(BlockPos feet, int currentTick) {
        for (var sound : lavaSounds) if (sound.nearby(feet, currentTick) != null) return sound;
        return null;
    }

    Double recentLavaAudioBearing(int currentTick) {
        if (client == null || client.player == null) return null;
        var heard = recentLavaSound(client.player.getBlockPos(), currentTick);
        return heard == null ? null : heard.cue().bearingRad();
    }

    record CaveLight(BlockPos pos, BlockPos witness, int level, int tick) {
        boolean recent(int now) { return now - tick <= 240; }
    }

    Collection<CaveLight> observedCaveLights() {
        return terrain.caveLights.values();
    }

    boolean stillLit(BlockPos pos, int now) {
        var sample = terrain.caveLights.get(lightBucket(pos));
        return sample != null && sample.recent(now) && Pathfinder.dry(remembered(pos));
    }

    BlockPos nearestCaveLight(BlockPos from, double maxDist, Set<BlockPos> skip) {
        if (from == null || terrain.caveLights.isEmpty()) return null;
        double bestSq = maxDist * maxDist;
        BlockPos best = null;
        for (var sample : terrain.caveLights.values()) {
            BlockPos p = sample.pos();
            if (!sample.recent(tick)) continue;
            if (skip != null && skip.contains(p)) continue;
            double sq = p.getSquaredDistance(from);
            if (sq < bestSq && sq >= 4.0 * 4.0) {
                bestSq = sq;
                best = p;
            }
        }
        return best;
    }

    double renderSightRange() {
        if (client == null || client.options == null) return SIGHT_RANGE;
        return computeRenderSightRange(client.options.getClampedViewDistance());
    }

    boolean isDiagnosticRevealOres() { return diagnosticRevealOres; }

    synchronized void resetForLife() {
        outlook.reset();
        masonry.reset();
        searchEpoch++;
        terrain.caveLights.clear();
        lavaTrials = new ArrayList<>();
        terrain.surfaceLava.interrupt();
        terrain.banks.leaveVisit(tick);
        terrain.stairs.endVisit();
        audioCues.clear();
        waterSounds.clear();
        lavaSounds.clear();
        combatFlowMemory.clear();
        physicalGeometry.clear();
        combatFlowUntilTick = -1;
        visibleHostiles.clear();
        hostileMemory.clear();
        incomingProjectiles.clear();
        visibleFoodAnimals.clear();
        visibleLiving.clear();
        visibleDrops.clear();
        visibleCrystals.clear();
        visibleEyes.clear();
        seenHostileIds.clear();
        bears.reset();
        damage = new DamageHistory();
        previousSource = null;
        lastHealth = Float.NaN;
    }

    boolean enterDimension(RegistryKey<World> current) {
        if (current == dimension) return false;
        if (dimension == null) {
            dimensions.put(current, terrain);
        } else {
            resetForLife();
            terrain = dimensions.computeIfAbsent(current, key -> new Terrain());
        }
        dimension = current;
        if (current == World.NETHER) terrain.stairs.rememberLevelRoutes();
        return true;
    }

    void tick(int currentTick) {
        this.tick = currentTick;
        var player = client.player;
        var world = client.world;
        if (player == null || world == null) return;
        boolean transferred = enterDimension(world.getRegistryKey());

        bears.beginTick(currentTick);
        float hp = player.getHealth();
        // Vanilla creates a new DamageSource per client damage event, then caches it for
        // 40 ticks. Never apply that stale arrow to a later fall or periodic burn.
        DamageSource source = player.getRecentDamageSource();
        if (source != null && source != previousSource) {
            String cause = source.getTypeRegistryEntry().getKey()
                .map(key -> key.getValue().getPath()).orElse("unknown");
            damage.record(currentTick, cause, source.getAttacker() == player);
            if (damage.lastAttackTick == currentTick) {
                combatFlowUntilTick = currentTick + COMBAT_FLOW_TICKS;
                if (source.getAttacker() != null && source.getSource() != null) {
                    bears.hit(currentTick, cause, source.getAttacker().getId(), source.getSource().getId());
                }
            }
        } else if (hp < lastHealth - 0.01f && currentTick - damage.lastHurtTick > 2) {
            // Metadata and health can arrive a tick or two apart.
            damage.record(currentTick, player.isInLava() ? "lava" : player.isOnFire() ? "on_fire" : "unknown", false);
        }
        previousSource = source;
        lastHealth = hp;

        // 1. Refresh optical sight asset cache once per tick
        opticalSight.prepare();

        // 2. Observe blocks physically touching/immediately surrounding the player
        observePhysicalNeighborhood(world, player, transferred);
        if (player.isOnGround() && !player.hasVehicle() && !player.isTouchingWater() && !player.isInLava())
            recordTread(walkingFeet(player));

        // 3. Cast frustum/optical sight rays from player eye
        castSightFan(world, player);

        // 4. Refresh visible entities (hostiles, food animals, dropped items)
        scanVisibleEntities(world, player);

        // 5. If in active hostile encounter, refresh combat-flow nearest-surface geometry
        combatFlowMemory.clear();
        physicalGeometry.clear();
        if (!incomingProjectiles.isEmpty() || (!visibleHostiles.isEmpty()
                && visibleHostiles.get(0).distanceTo(player) <= 18.0)) {
            combatFlowUntilTick = currentTick + COMBAT_FLOW_TICKS;
        }
        if (currentTick <= combatFlowUntilTick) {
            scanCombatFlowGeometry(world, player);
        }

        // 6. Diagnostic-only ore target scan (strictly gated, off by default!)
        if (diagnosticRevealOres && currentTick % 10 == 0) {
            scanDiagnosticOreTargets(world, player);
        }

        // 7. Revalidate a few cached landmarks that are currently within close sight or broken
        if (currentTick % 20 == 0) {
            pruneStaleResources(world, player);
        }
        if (terrain.memory.size() > MEMORY_LIMIT && currentTick % 40 == 0) {
            trimOldMemory(player.getBlockPos(), tick);
        }
    }

    static boolean isFullPhysicalCell(int dx, int dy, int dz) {
        if (dy == -1 || dy == 2) return dx == 0 && dz == 0;
        return (dy == 0 || dy == 1) && Math.abs(dx) + Math.abs(dz) <= 1;
    }

    static CombatPlanner.CellKind classifyCellKind(BlockState st) {
        if (st == null) return CombatPlanner.CellKind.UNKNOWN;
        if (isHazardBlock(st)) return CombatPlanner.CellKind.HAZARD;
        if (st.getFluidState().isIn(FluidTags.WATER)) return CombatPlanner.CellKind.WATER;
        if (isSolidSupport(st)) return CombatPlanner.CellKind.SOLID;
        if (isPassable(st)) return CombatPlanner.CellKind.PASSABLE;
        return CombatPlanner.CellKind.UNKNOWN;
    }

    /** Record the 12 directly touching body cells as full block states and the
     * remaining 24 corner/outer cells of the 3x3x4 neighborhood as geometric
     * passability/hazard classes only, never feeding unseen materials into resource memory. */
    void recordPhysicalNeighborhood(BlockPos feet, java.util.function.Function<BlockPos, BlockState> worldBlocks) {
        physicalGeometry.clear();
        BlockPos.Mutable m = new BlockPos.Mutable();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = -1; dy <= 2; dy++) {
                    m.set(feet.getX() + dx, feet.getY() + dy, feet.getZ() + dz);
                    BlockState state = worldBlocks.apply(m);
                    if (isFullPhysicalCell(dx, dy, dz)) {
                        recordObserved(m.toImmutable(), state, false);
                    } else {
                        physicalGeometry.put(m.asLong(), classifyCellKind(state));
                    }
                }
            }
        }
    }

    private void observePhysicalNeighborhood(ClientWorld world, ClientPlayerEntity player, boolean transferred) {
        recordPhysicalNeighborhood(player.getBlockPos(), world::getBlockState);
        // The last rendered crosshair can still refer to the previous dimension.
        if (!transferred && client.crosshairTarget instanceof BlockHitResult bhr && bhr.getType() == HitResult.Type.BLOCK
                && player.getEyePos().distanceTo(bhr.getPos()) <= player.getBlockInteractionRange()) {
            BlockPos bp = bhr.getBlockPos();
            recordObserved(bp, world.getBlockState(bp), false);
            BlockPos adj = bp.offset(bhr.getSide());
            recordObserved(adj, world.getBlockState(adj), false);
        }
    }

    private void castSightFan(ClientWorld world, ClientPlayerEntity player) {
        Vec3d eye = player.getEyePos();
        float yaw = player.getYaw();
        float pitch = player.getPitch();
        boolean survey = dimension == World.NETHER;
        boolean openHorizon = false;
        if (survey) outlook.begin(player.getBlockPos(), tick, yaw);

        // Interleave slightly across 4 phases so full FOV is densely observed within 0.2s
        raySweepPhase = (raySweepPhase + 1) & 3;
        float yawJitter = (raySweepPhase - 1.5f) * 2.2f;
        float pitchJitter = ((raySweepPhase & 1) == 0 ? -1.4f : 1.4f);

        // 11 yaw columns x 7 pitch rows = 77 rays per tick within 100deg x 72deg FOV
        for (int yi = -5; yi <= 5; yi++) {
            float ry = yaw + yi * 9.5f + yawJitter;
            for (int pi = -3; pi <= 3; pi++) {
                float rp = MathHelper.clamp(pitch + pi * 10.5f + pitchJitter, -88f, 88f);
                double length = castSingleSightRay(world, player, eye, ry, rp, SIGHT_RANGE);
                if (survey) outlook.ray(ry, rp, length);
                if (Math.abs(rp) <= 10 && length >= SIGHT_RANGE) openHorizon = true;
            }
        }
        // A look from the apex of a jump is not a stance to walk back to.
        if (survey && player.isOnGround() && !player.isInLava()) outlook.finish(player.getBlockPos());
        // Trace the near-horizontal band at finer pitch spacing. Far-bank footing,
        // the water surface and the two air cells above it are different observations.
        if (pitch >= -14 && pitch <= 26) {
            for (int i = 0; i < 6; i++) {
                float down = (i + raySweepPhase * .25f) * 2.5f;
                castSingleSightRay(world, player, eye, yaw, down, 28.0);
            }
        }
        // Close-range ground/step rays in front of the feet.
        for (int yi = -2; yi <= 2; yi++) {
            castSingleSightRay(world, player, eye, yaw + yi * 14f, MathHelper.clamp(pitch + 28f, -60f, 82f), 10.0);
        }

        // Long-range render-distance vantage sweep (24 rays/tick, 4-phase interleaved = 96 angles every 0.2s)
        // Strictly LOS-raycasted inside camera FOV up to client render distance (spots distant valleys, oceans, lava lakes, cave lights!)
        double vantageRange = renderSightRange();
        if (vantageRange > SIGHT_RANGE + 8.0) {
            float farYawJitter = (raySweepPhase - 1.5f) * 3.8f;
            float farPitchJitter = ((raySweepPhase & 1) == 0 ? -2.2f : 2.2f);
            for (int yi = -2; yi <= 3; yi++) {
                float ry = yaw + (yi - 0.5f) * 16.5f + farYawJitter;
                for (int pi = -1; pi <= 2; pi++) {
                    float rp = MathHelper.clamp(pitch + (pi - 0.3f) * 14.0f + farPitchJitter, -75f, 82f);
                    castSingleSightRay(world, player, eye, ry, rp, vantageRange);
                }
            }
            if (survey) outlook.horizon(player.getBlockPos(), yaw, pitch,
                (azimuth, elevation) -> castSingleSightRay(world, player, eye, azimuth, elevation, vantageRange));
            else if (dimension == World.OVERWORLD && openHorizon && terrain.logs.isEmpty()) {
                // Sparse crowns on a distant ridge can fit between the wide fan's rows.
                // These are the same in-frame rays, never a search of terrain data.
                Outlook.sweep(tick, yaw, pitch,
                    (azimuth, elevation) -> castSingleSightRay(world, player, eye, azimuth, elevation, vantageRange));
            }
        }
    }

    // Fill sparse samples around a witnessed edge during a deliberate inspection.
    // These are normal first-hit rays restricted to the current field of view.
    void inspectLavaRim(BlockPos edge, int phase) {
        if (client == null) return;
        Direction side = Direction.fromHorizontalDegrees(90 * phase);
        var sample = edge.offset(side, 1 + phase / 4);
        inspectChannelPoint(Vec3d.ofCenter(edge).add(0, .35, 0));
        inspectChannelPoint(Vec3d.ofCenter(sample).add(0, .35, 0));
        inspectChannelPoint(Vec3d.ofCenter(sample.up()));
    }

    // At an intermediate lookout, check the missing ground between us
    // and the pool as well as the pool. Reuse the in-view first-hit rays.
    void inspectBankApproach(BlockPos edge, int phase) {
        if (client == null || client.player == null) return;
        Vec3d feet = client.player.getPos();
        Vec3d direction = Vec3d.ofCenter(edge).subtract(feet).multiply(1, 0, 1).normalize();
        double d = 2 + phase % 7;
        var target = feet.add(direction.multiply(d));
        if (phase >= 7) target = target.add(direction.z, 0, -direction.x).add(0, -1, 0);
        inspectWaterline(target.add(0, -.5, 0));
        inspectWaterline(target.add(0, .5, 0));
        inspectWaterline(target.add(0, 1.5, 0));
    }

    /** Fill gaps in the ordinary fan while actually looking along a channel. The
     * requested point is not an observation: the first surface can hide it. */
    void inspectChannelPoint(Vec3d target) {
        inspectPoint(target, 28);
    }

    // Recheck the actual ray from the current viewpoint. Neither the old sighting
    // nor the adjacent samples reveal the far side of the first opaque surface.
    void inspectSurfaceLava(BlockPos sighting, int phase) {
        Vec3d target = Vec3d.ofCenter(sighting);
        inspectPoint(target, renderSightRange());
        inspectPoint(Vec3d.ofCenter(sighting.offset(Direction.fromHorizontalDegrees(90 * phase))), renderSightRange());
        Vec3d eye = client.player.getEyePos();
        Vec3d ahead = target.subtract(eye).multiply(1, 0, 1).normalize();
        Vec3d tread = eye.add(ahead.multiply(2 + phase % 6)).add(0, -2.7, 0);
        inspectChannelPoint(tread);
        inspectChannelPoint(tread.add(0, 1, 0));
    }

    /** A distant waterline may be visible beyond the dense near-field air fan.
     * Only the particular point reached by this in-view ray may add air. */
    void inspectWaterline(Vec3d target) {
        inspectPoint(target, Math.min(72, renderSightRange()), true);
    }

    private void inspectPoint(Vec3d target, double limit) {
        inspectPoint(target, limit, false);
    }

    private void inspectPoint(Vec3d target, double limit, boolean verifyAir) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.world == null) return;
        Vec3d eye = player.getEyePos();
        Vec3d delta = target.subtract(eye);
        double distance = delta.length();
        if (distance > limit) return;
        float yaw = (float) Math.toDegrees(Math.atan2(delta.z, delta.x)) - 90;
        float pitch = (float) -Math.toDegrees(Math.atan2(delta.y, Math.hypot(delta.x, delta.z)));
        if (Math.abs(MathHelper.wrapDegrees(yaw - player.getYaw())) > 47 || Math.abs(pitch - player.getPitch()) > 31) return;
        double clear = castSingleSightRay(client.world, player, eye, yaw, pitch, Math.min(limit, distance + 1));
        if (verifyAir && clear > distance + .01) {
            BlockPos p = BlockPos.ofFloored(target);
            BlockState cell = client.world.getBlockState(p);
            if (cell.isAir()) recordSight(player, p, cell);
        }
    }

    // A long ray can witness the empty space needed for a bridge, never the
    // ground beneath it. Stop before contact, including on fractional hits.
    private void observeRaySpace(ClientWorld world, Vec3d eye, Vec3d dir, double distance) {
        double limit = Math.min(28, distance);
        BlockPos.Mutable cell = new BlockPos.Mutable();
        for (int step = 1; step < limit; step++) {
            cell.set(eye.x + dir.x * step, eye.y + dir.y * step, eye.z + dir.z * step);
            BlockState state = world.getBlockState(cell);
            if (!state.isAir() && !state.isReplaceable()) continue;
            ObservedBlock previous = terrain.memory.get(cell.asLong());
            if (previous != null && previous.state() == state && !previous.combatFlow() && tick - previous.tick() < 20) continue;
            if (state.isAir() && (previous == null || previous.state().isAir())) {
                terrain.memory.put(cell.asLong(), new ObservedBlock(state, tick, false));
            } else {
                recordObserved(cell, state, false);
            }
        }
    }

    private double castSingleSightRay(ClientWorld world, ClientPlayerEntity player, Vec3d eye, float yawDeg, float pitchDeg, double range) {
        Vec3d dir = Vec3d.fromPolar(pitchDeg, yawDeg);
        Vec3d end = eye.add(dir.multiply(range));

        // 1. Standard outline+fluid raycast to see solid surfaces, leaves, water, lava
        BlockHitResult solidHit = world.raycast(new RaycastContext(
            eye, end, RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.ANY, player));
        if (solidHit.getType() == HitResult.Type.BLOCK) {
            BlockPos hitPos = solidHit.getBlockPos();
            BlockState hitState = world.getBlockState(hitPos);
            recordSight(player, hitPos, hitState);
            // Air/space immediately in front of the hit face is also clearly seen along the ray
            BlockPos front = hitPos.offset(solidHit.getSide());
            BlockState frontState = world.getBlockState(front);
            recordSight(player, front, frontState);

            // Honest cave mouth, ravine, and underground passage detection from visible rock + air faces!
            // Require genuine rock walls (or very dark sky<=5) so shaded dirt under dark oak trees is never mistaken for a cave!
            if (isCaveWallBlock(hitState, dimension) && frontState.isAir() && frontState.getFluidState().isEmpty()) {
                int sky = world.getLightLevel(net.minecraft.world.LightType.SKY, front);
                int blkLight = world.getLightLevel(net.minecraft.world.LightType.BLOCK, front);
                recordCaveFace(hitState, front, player.getBlockPos(), eye, sky, blkLight, tick);
            }
            observeRaySpace(world, eye, dir, eye.distanceTo(solidHit.getPos()));

            // 2. If hit was leaves/glass/water, also cast an optical-sight ray through it!
            if (hitState.isIn(BlockTags.LEAVES) || hitState.isOf(Blocks.GLASS) || !hitState.getFluidState().isEmpty()) {
                BlockHitResult optHit = opticalSight.raycast(world, eye, end, net.minecraft.block.ShapeContext.of(player));
                if (optHit.getType() == HitResult.Type.BLOCK && !optHit.getBlockPos().equals(hitPos)) {
                    BlockPos op = optHit.getBlockPos();
                    recordSight(player, op, world.getBlockState(op));
                }
            }
            return eye.distanceTo(solidHit.getPos());
        } else {
            observeRaySpace(world, eye, dir, range);
            return range;
        }
    }

    /**
     * Encounter-scoped combat-flow geometry:
     * Casts short rays in all directions up to radius 4 (including behind the player),
     * stopping strictly at the FIRST solid obstacle so hidden rooms/ores/mobs stay completely unknown.
     */
    private void scanCombatFlowGeometry(ClientWorld world, ClientPlayerEntity player) {
        Vec3d eye = player.getEyePos();
        float[] pitches = {-45f, -20f, 0f, 18f, 36f, 54f, 72f};
        for (int yi = 0; yi < 16; yi++) {
            float ry = yi * 22.5f;
            for (float rp : pitches) {
                Vec3d dir = Vec3d.fromPolar(rp, ry);
                Vec3d end = eye.add(dir.multiply(COMBAT_FLOW_RADIUS + 0.35));
                BlockHitResult hit = world.raycast(new RaycastContext(
                    eye, end, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.ANY, player));
                double maxD = hit.getType() == HitResult.Type.BLOCK
                    ? Math.min(COMBAT_FLOW_RADIUS + 0.35, eye.distanceTo(hit.getPos()))
                    : COMBAT_FLOW_RADIUS;
                for (double d = 0.45; d < maxD; d += 0.5) {
                    BlockPos bp = BlockPos.ofFloored(eye.add(dir.multiply(d)));
                    if (bp.getSquaredDistance(player.getBlockPos()) <= (COMBAT_FLOW_RADIUS + 1) * (COMBAT_FLOW_RADIUS + 1)) {
                        combatFlowMemory.put(bp.asLong(), world.getBlockState(bp));
                    }
                }
                if (hit.getType() == HitResult.Type.BLOCK) {
                    BlockPos hp = hit.getBlockPos();
                    if (hp.getSquaredDistance(player.getBlockPos()) <= (COMBAT_FLOW_RADIUS + 1) * (COMBAT_FLOW_RADIUS + 1)) {
                        combatFlowMemory.put(hp.asLong(), world.getBlockState(hp));
                    }
                }
            }
        }
    }

    private void scanVisibleEntities(ClientWorld world, ClientPlayerEntity player) {
        Set<Integer> prevVisibleIds = new HashSet<>();
        for (LivingEntity e : visibleHostiles) prevVisibleIds.add(e.getId());

        visibleHostiles.clear();
        incomingProjectiles.clear();
        visibleFoodAnimals.clear();
        visibleLiving.clear();
        visibleDrops.clear();
        visibleCrystals.clear();
        visibleEyes.clear();

        Vec3d eye = player.getEyePos();
        Vec3d look = player.getRotationVec(1.0f);
        boolean flowActive = tick <= combatFlowUntilTick;
        Set<Integer> currentlyVisibleIds = new HashSet<>();

        double vantageRange = renderSightRange();
        double animalRange = Math.min(96.0, vantageRange * 0.55);
        double defaultRange = Math.min(64.0, vantageRange * 0.45);
        double aerialRange = Math.min(96.0, vantageRange);
        for (Entity entity : world.getEntities()) {
            if (entity == player) continue;
            if (!entity.isAlive()) {
                if (seenHostileIds.remove(entity.getId()) || prevVisibleIds.contains(entity.getId())) {
                    observedHostileKills++;
                }
                hostileMemory.remove(entity.getId());
                continue;
            }
            double distSq = entity.squaredDistanceTo(player);
            boolean isFoodMob = isFoodAnimal(entity);
            double maxRange = entity instanceof EndCrystalEntity || entity instanceof EnderDragonEntity
                ? aerialRange : isFoodMob ? animalRange : defaultRange;
            if (distSq > maxRange * maxRange || entity.isInvisibleTo(player)) continue;

            if (entity instanceof ProjectileEntity proj && distSq <= 18.0 * 18.0
                    && (proj instanceof PersistentProjectileEntity || proj instanceof AbstractFireballEntity)) {
                if (isIncomingProjectile(world, player, eye, proj)) {
                    incomingProjectiles.add(proj);
                }
            } else if (entity instanceof ItemEntity item && distSq <= 18.0 * 18.0) {
                if (canSeeEntity(world, player, eye, look, entity, false)) {
                    visibleDrops.add(item);
                }
            } else if (entity instanceof EyeOfEnderEntity flyingEye) {
                // A just-thrown Eye starts at the player's body and can fly behind them.
                if (canSeeEntity(world, player, eye, look, flyingEye, distSq <= 1.5 * 1.5)) visibleEyes.add(flyingEye);
            } else if (entity instanceof EndCrystalEntity crystal) {
                if (canSeeEntity(world, player, eye, look, crystal, false)) visibleCrystals.add(crystal);
            } else if (isHostileThreat(entity, world, player)) {
                LivingEntity mob = (LivingEntity) entity;
                // Combat-flow allows 360-deg angle awareness at close range, but STILL strictly requires LOS (never X-ray!)
                boolean allowPeripheral = distSq <= 25.0 || (flowActive && distSq <= 49.0);
                if (canSeeEntity(world, player, eye, look, mob, allowPeripheral)) {
                    if (mob instanceof PolarBearEntity bear) observeBear(bear, player);
                    visibleHostiles.add(mob);
                    visibleLiving.add(mob);
                    currentlyVisibleIds.add(mob.getId());
                    seenHostileIds.add(mob.getId());
                    hostileMemory.put(mob.getId(), new RememberedHostile(
                        mob.getId(),
                        classifyThreat(mob),
                        mob.getPos(),
                        mob.getVelocity(),
                        tick,
                        creeperFuse(mob),
                        isCreeperSwelling(mob),
                        isRangedDrawing(mob),
                        0
                    ));
                }
            } else if (isFoodMob) {
                AnimalEntity animal = (AnimalEntity) entity;
                if (!animal.isBaby() && canSeeEntity(world, player, eye, look, animal, false)) {
                    visibleFoodAnimals.add(animal);
                    visibleLiving.add(animal);
                }
            } else if (entity instanceof LivingEntity living && canSeeEntity(world, player, eye, look, living, false)) {
                visibleLiving.add(living);
                if (living instanceof PolarBearEntity bear) observeBear(bear, player);
                // A visible calm piglin or Enderman supersedes its earlier attack pose.
                hostileMemory.remove(living.getId());
                seenHostileIds.remove(living.getId());
            }
        }

        bears.finishScan();
        if (dimension == World.NETHER) {
            for (var living : visibleLiving) {
                if (living instanceof BlazeEntity) {
                    masonry.blaze(living.getBlockPos(), tick);
                    break;
                }
            }
        }
        // Update / prune short-term occluded hostile memory (never X-ray; expire if old or if last spot is clearly empty)
        var it = hostileMemory.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            int id = entry.getKey();
            RememberedHostile rem = entry.getValue();
            if (currentlyVisibleIds.contains(id)) continue;

            Entity live = world.getEntityById(id);
            if (live == null) {
                if (prevVisibleIds.contains(id)) {
                    // Entity disappeared immediately after we saw it low/fighting (e.g. killed or despawned)
                    if (seenHostileIds.remove(id)) observedHostileKills++;
                }
                it.remove();
                continue;
            }
            if (!live.isAlive()) {
                if (seenHostileIds.remove(id)) observedHostileKills++;
                it.remove();
                continue;
            }
            if (tick - rem.lastSeenTick() > HOSTILE_MEMORY_TICKS) {
                it.remove();
                continue;
            }
            // If we have direct clear LOS to the last-seen spot right now and the mob is NOT visible, count clear ticks
            Vec3d spot = rem.lastPos().add(0, 0.85, 0);
            Vec3d toSpot = spot.subtract(eye);
            double d = toSpot.length();
            if (d > 0.5 && d < 18.0 && look.dotProduct(toSpot.multiply(1.0 / d)) > 0.45) {
                BlockHitResult hit = world.raycast(new RaycastContext(
                    eye, spot, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, player));
                if (hit.getType() == HitResult.Type.MISS || eye.squaredDistanceTo(hit.getPos()) >= d * d - 0.5) {
                    int nextClear = rem.clearSpotTicks() + 1;
                    if (nextClear >= 14) {
                        it.remove();
                    } else {
                        entry.setValue(rem.withClearSpotTicks(nextClear));
                    }
                }
            }
        }

        visibleHostiles.sort(Comparator.comparingDouble(e -> e.squaredDistanceTo(player)));
        visibleFoodAnimals.sort(Comparator.comparingDouble(e -> e.squaredDistanceTo(player)));
        visibleLiving.sort(Comparator.comparingDouble(e -> e.squaredDistanceTo(player)));
        visibleDrops.sort(Comparator.comparingDouble(e -> e.squaredDistanceTo(player)));
        visibleCrystals.sort(Comparator.comparingDouble(e -> e.squaredDistanceTo(player)));
        visibleEyes.sort(Comparator.comparingDouble(e -> e.squaredDistanceTo(player)));
    }

    static boolean approaching(Vec3d vel, Vec3d toPlayer, boolean fireball) {
        double speed = vel.length();
        // Fireballs launch slowly and accelerate along their ray.
        if (speed < (fireball ? .05 : .25)) return false;
        double dist = toPlayer.length();
        if (dist < 0.2 || dist > 18.0) return false;
        return vel.dotProduct(toPlayer) >= .55 * speed * dist;
    }

    static boolean nearBlastPath(Vec3d velocity, Vec3d toPlayer) {
        if (!approaching(velocity, toPlayer, true)) return false;
        // Include impacts against nearby terrain, but not shots across the valley.
        return toPlayer.crossProduct(velocity.normalize()).lengthSquared() <= 3.5 * 3.5;
    }

    private boolean isIncomingProjectile(ClientWorld world, ClientPlayerEntity player, Vec3d eye, ProjectileEntity proj) {
        if (proj.isOnGround() || proj.getOwner() == player) return false;
        var toPlayer = player.getBoundingBox().getCenter().subtract(proj.getPos());
        if (proj instanceof FireballEntity) {
            if (!nearBlastPath(proj.getVelocity(), toPlayer)) return false;
        } else if (!approaching(proj.getVelocity(), toPlayer, proj instanceof SmallFireballEntity)) return false;
        // Require unobstructed line-of-sight to the airborne projectile
        BlockHitResult hit = world.raycast(new RaycastContext(
            eye, proj.getPos(), RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, player));
        return hit.getType() == HitResult.Type.MISS || eye.squaredDistanceTo(hit.getPos()) >= eye.squaredDistanceTo(proj.getPos()) - 0.6;
    }

    private boolean canSeeEntity(ClientWorld world, ClientPlayerEntity player, Vec3d eye, Vec3d look, Entity entity, boolean allowPeripheral) {
        if (entity instanceof EnderDragonEntity dragon) {
            for (var part : dragon.getBodyParts()) {
                if (canSeeEntity(world, player, eye, look, part, allowPeripheral)) return true;
            }
            return false;
        }
        Vec3d center = entity.getBoundingBox().getCenter();
        Vec3d to = center.subtract(eye);
        double dist = to.length();
        if (dist < 1e-4) return true;
        double dot = look.dotProduct(to.multiply(1.0 / dist));
        if (!allowPeripheral && dot < 0.12) return false;
        if (hasClearRay(world, player, eye, center)) return true;
        Vec3d head = new Vec3d(entity.getX(), entity.getEyeY(), entity.getZ());
        if (hasClearRay(world, player, eye, head)) return true;
        Vec3d low = new Vec3d(entity.getX(), entity.getY() + Math.min(0.35, entity.getHeight() * 0.45), entity.getZ());
        return hasClearRay(world, player, eye, low);
    }

    private static boolean hasClearRay(ClientWorld world, ClientPlayerEntity player, Vec3d eye, Vec3d target) {
        double distSq = eye.squaredDistanceTo(target);
        BlockHitResult hit = world.raycast(new RaycastContext(
            eye, target, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, player));
        return hit.getType() == HitResult.Type.MISS || eye.squaredDistanceTo(hit.getPos()) >= distSq - 0.65;
    }

    private void observeBear(PolarBearEntity bear, ClientPlayerEntity player) {
        bears.observe(tick, bear.getId(), bear.getBoundingBox(), bear.isBaby(),
            bear.isWarning() || bear.isAttacking(), player.getPos());
    }

    boolean isHostileThreat(Entity e, ClientWorld world, ClientPlayerEntity player) {
        if (!(e instanceof LivingEntity)) return false;
        if (e instanceof PolarBearEntity bear) {
            return bears.attacker(tick, bear.getId(), bear.isBaby(), bear.isWarning() || bear.isAttacking(),
                bear.squaredDistanceTo(player));
        }
        if (e instanceof EndermanEntity enderman) return enderman.isAngry();
        if (e instanceof ZombifiedPiglinEntity piglin) return piglin.isAttacking();
        if (e instanceof PiglinEntity piglin) {
            return piglin.isAttacking() || piglin.getActivity() == PiglinActivity.CROSSBOW_CHARGE;
        }
        if (e instanceof SpiderEntity spider) {
            boolean night = world != null && world.getAmbientDarkness() >= 4;
            boolean recentlyHurtNear = player != null && tick - lastAttackTick() <= 100 && spider.squaredDistanceTo(player) <= 100.0;
            return night || spider.getTarget() != null || spider.isAttacking()
                || spider.getBrightnessAtEyes() < 0.5f || recentlyHurtNear;
        }
        return e instanceof HostileEntity || e instanceof CreeperEntity || e instanceof Monster;
    }

    static CombatPlanner.ThreatKind classifyThreat(LivingEntity mob) {
        if (mob instanceof CreeperEntity) return CombatPlanner.ThreatKind.CREEPER;
        if (mob instanceof DrownedEntity && (mob.getMainHandStack().isOf(Items.TRIDENT)
                || mob.getOffHandStack().isOf(Items.TRIDENT))) return CombatPlanner.ThreatKind.TRIDENT_DROWNED;
        if (mob instanceof ZombieEntity z && z.isBaby()) return CombatPlanner.ThreatKind.BABY_ZOMBIE;
        if (mob.isBaby() && mob instanceof HostileEntity) return CombatPlanner.ThreatKind.BABY_ZOMBIE;
        if (mob instanceof AbstractSkeletonEntity) {
            return mob.isHolding(Items.BOW) || mob.isHolding(Items.CROSSBOW)
                ? CombatPlanner.ThreatKind.SKELETON : CombatPlanner.ThreatKind.MELEE_OTHER;
        }
        if (mob instanceof BlazeEntity) return CombatPlanner.ThreatKind.BLAZE;
        if (mob instanceof PiglinEntity && mob.isHolding(Items.CROSSBOW)) return CombatPlanner.ThreatKind.CROSSBOW_PIGLIN;
        if (mob instanceof PillagerEntity || mob instanceof WitchEntity || mob instanceof GhastEntity) {
            return CombatPlanner.ThreatKind.RANGED_OTHER;
        }
        if (mob instanceof SpiderEntity) return CombatPlanner.ThreatKind.SPIDER;
        if (mob instanceof ZombieEntity) return CombatPlanner.ThreatKind.ZOMBIE;
        return CombatPlanner.ThreatKind.MELEE_OTHER;
    }

    static float creeperFuse(LivingEntity mob) {
        if (mob instanceof CreeperEntity c) {
            return Math.max(0f, c.getClientFuseTime(1.0f));
        }
        return 0f;
    }

    static boolean isCreeperSwelling(LivingEntity mob) {
        if (mob instanceof CreeperEntity c) {
            return c.getFuseSpeed() > 0 || c.getClientFuseTime(1.0f) > 0.05f;
        }
        return false;
    }

    static boolean isRangedDrawing(LivingEntity mob) {
        if (mob instanceof BlazeEntity blaze) return blaze.isOnFire();
        if (mob instanceof GhastEntity ghast) return ghast.isShooting();
        if (mob instanceof PiglinEntity piglin && piglin.getActivity() == PiglinActivity.CROSSBOW_CHARGE) return true;
        if (mob instanceof AbstractSkeletonEntity skeleton && skeleton.isHolding(Items.BOW) && skeleton.isAttacking()) return true;
        return mob.isUsingItem() || chargedCrossbow(mob.getMainHandStack()) || chargedCrossbow(mob.getOffHandStack());
    }

    private static boolean chargedCrossbow(ItemStack stack) {
        return stack.isOf(Items.CROSSBOW) && CrossbowItem.isCharged(stack);
    }

    /** Build unified ThreatInfo list (visible hostiles + fresh short-term occluded memories). */
    List<CombatPlanner.ThreatInfo> activeThreats(ClientPlayerEntity player) {
        List<CombatPlanner.ThreatInfo> list = new ArrayList<>();
        Set<Integer> visIds = new HashSet<>();
        for (LivingEntity mob : visibleHostiles) {
            if (!mob.isAlive()) continue;
            visIds.add(mob.getId());
            Vec3d vel = mob.getVelocity();
            list.add(new CombatPlanner.ThreatInfo(
                mob.getId(),
                classifyThreat(mob),
                mob.getX(), mob.getY(), mob.getZ(),
                vel.x, vel.y, vel.z,
                mob.distanceTo(player),
                creeperFuse(mob),
                isCreeperSwelling(mob),
                isRangedDrawing(mob),
                false,
                0
            ));
        }
        for (RememberedHostile rem : hostileMemory.values()) {
            if (visIds.contains(rem.entityId())) continue;
            int age = Math.max(0, tick - rem.lastSeenTick());
            if (age > HOSTILE_MEMORY_TICKS) continue;
            Vec3d est = rem.estimatedPos(tick);
            double dist = est.distanceTo(player.getPos());
            if (dist > 18.0) continue;
            list.add(new CombatPlanner.ThreatInfo(
                rem.entityId(),
                rem.kind(),
                est.x, est.y, est.z,
                rem.lastVel().x, rem.lastVel().y, rem.lastVel().z,
                dist,
                rem.lastCreeperFuse(),
                rem.lastCreeperSwelling(),
                rem.lastRangedDrawing(),
                true,
                age
            ));
        }
        return list;
    }

    List<RememberedHostile> occludedHostiles() {
        Set<Integer> visIds = new HashSet<>();
        for (LivingEntity m : visibleHostiles) visIds.add(m.getId());
        List<RememberedHostile> out = new ArrayList<>();
        for (RememberedHostile rem : hostileMemory.values()) {
            if (!visIds.contains(rem.entityId()) && tick - rem.lastSeenTick() <= HOSTILE_MEMORY_TICKS) {
                out.add(rem);
            }
        }
        return out;
    }

    LivingEntity findVisibleHostileById(int entityId) {
        for (LivingEntity m : visibleHostiles) {
            if (m.getId() == entityId && m.isAlive()) return m;
        }
        return null;
    }

    CombatPlanner.CellProbe combatFlowProbe() {
        return this::getCellKind;
    }

    List<Entity> incomingProjectiles() { return incomingProjectiles; }
    boolean hasIncomingArrow() { return !incomingProjectiles.isEmpty(); }

    Vec3d incomingFireballBearing() {
        for (Entity projectile : incomingProjectiles) {
            if (projectile instanceof SmallFireballEntity)
                return projectile.getPos().subtract(projectile.getVelocity().multiply(4));
        }
        return null;
    }

    /** A bearing along an admitted flight, not the location or identity of an unseen owner. */
    Vec3d incomingTridentBearing() {
        for (Entity projectile : incomingProjectiles) {
            if (projectile instanceof TridentEntity) {
                return projectile.getPos().subtract(projectile.getVelocity().multiply(4));
            }
        }
        return null;
    }

    int observedHostileKills() { return observedHostileKills; }

    static boolean isFoodAnimal(Entity e) {
        return e instanceof PigEntity || e instanceof CowEntity || e instanceof SheepEntity
            || e instanceof ChickenEntity || e instanceof RabbitEntity;
    }

    static boolean ripeForage(BlockState state) {
        Block b = state.getBlock();
        if (b == Blocks.SWEET_BERRY_BUSH) return state.get(SweetBerryBushBlock.AGE) >= 2;
        if (b == Blocks.CAVE_VINES || b == Blocks.CAVE_VINES_PLANT) return state.get(CaveVines.BERRIES);
        if (b == Blocks.CARROTS || b == Blocks.POTATOES || b == Blocks.BEETROOTS) return ((CropBlock) b).isMature(state);
        return b == Blocks.MELON || b == Blocks.HAY_BLOCK;
    }

    SurfaceLava surfaceLava() { return terrain.surfaceLava; }

    private void recordSight(ClientPlayerEntity player, BlockPos pos, BlockState state) {
        if (state.isOf(Blocks.LAVA)) {
            var observer = player.getBlockPos();
            recordLavaSight(observer, pos, state,
                player.getWorld().getLightLevel(net.minecraft.world.LightType.SKY, observer));
        } else recordObserved(pos, state, false);
    }

    void recordLavaSight(BlockPos observer, BlockPos pos, BlockState state, int skyLight) {
        boolean known = terrain.lavaHistory.contains(pos);
        recordObserved(pos, state, false);
        if (dimension == World.OVERWORLD && state.isOf(Blocks.LAVA) && state.getFluidState().isStill()
                && skyLight >= 6 && (!known || terrain.surfaceLava.remembers(pos)))
            terrain.surfaceLava.seen(observer, pos, tick);
    }

    /** Record an observed block and index notable resources/landmarks. */
    void recordObserved(BlockPos pos, BlockState state, boolean combatFlow) {
        BlockPos imm = pos.toImmutable();
        ObservedBlock old = terrain.memory.put(imm.asLong(), new ObservedBlock(state, tick, combatFlow));
        Block b = state.getBlock();
        if (old == null || old.state() != state || old.combatFlow() != combatFlow) {
            String kind = combatFlow ? null : classifyNotablePoi(state);
            if (kind != null) terrain.landmarks.put(imm, kind);
            else if (old != null) terrain.landmarks.remove(imm);
            if (b == Blocks.LAVA && !combatFlow && state.getFluidState().isStill()) {
                if (terrain.lavaHistory.add(imm) && terrain.lavaHistory.size() > 256)
                    terrain.lavaHistory.removeFirst();
            } else if (old != null && old.state().isOf(Blocks.LAVA)) {
                terrain.lavaHistory.remove(imm);
                terrain.surfaceLava.remove(imm);
            }
            updateIndex(terrain.frames, imm, !combatFlow && b == Blocks.END_PORTAL_FRAME);
            updateIndex(terrain.torches, imm, b == Blocks.TORCH || b == Blocks.WALL_TORCH);
            // Rays in the same scan may encounter the source after the
            // illuminated wall. Retire that evidence even if it later goes out.
            if (!terrain.caveLights.isEmpty() && !combatFlow) {
                if (b == Blocks.TORCH || b == Blocks.WALL_TORCH)
                    terrain.caveLights.values().removeIf(g -> imm.getSquaredDistance(g.pos()) <= 8 * 8);
                else if (state.getLuminance() > 0 && state.isIn(BlockTags.REDSTONE_ORES))
                    terrain.caveLights.values().removeIf(g -> state.getLuminance() >= g.level() + imm.getManhattanDistance(g.pos()));
                if (!state.isAir()) forgetGlow(imm);
            }
            // A bounded sample of possible land, including shores without trees.
            // A sighting supplies a bearing, never proof of a walk or a safe cut.
            if (imm.getY() >= 59 && !combatFlow && StairApproach.terrain(state)) {
                if (terrain.ground.add(imm) && terrain.ground.size() > 512) terrain.ground.removeFirst();
            } else if (old != null) terrain.ground.remove(imm);
        }

        // Even an unchanged block may have aged out of a local resource index.
        updateIndex(terrain.logs, imm, state.isIn(BlockTags.LOGS));
        updateIndex(terrain.leaves, imm, state.isIn(BlockTags.LEAVES));
        updateIndex(terrain.stone, imm, b == Blocks.STONE || b == Blocks.COBBLESTONE || b == Blocks.DEEPSLATE);
        updateIndex(terrain.coal, imm, b == Blocks.COAL_ORE || b == Blocks.DEEPSLATE_COAL_ORE);
        updateIndex(terrain.iron, imm, b == Blocks.IRON_ORE || b == Blocks.DEEPSLATE_IRON_ORE);
        updateIndex(terrain.gold, imm, b == Blocks.GOLD_ORE || b == Blocks.DEEPSLATE_GOLD_ORE || b == Blocks.NETHER_GOLD_ORE);
        updateIndex(terrain.diamond, imm, b == Blocks.DIAMOND_ORE || b == Blocks.DEEPSLATE_DIAMOND_ORE);
        if (dimension == World.OVERWORLD && !combatFlow && imm.getY() >= 54 && WaterSearch.source(state))
            terrain.banks.seen(imm, tick);
        else if (old != null && old.state() != state && WaterSearch.source(old.state()) && !WaterSearch.source(state))
            terrain.banks.removed(imm);
        updateIndex(terrain.water, imm, state.getFluidState().isIn(FluidTags.WATER));
        updateIndex(terrain.lava, imm, state.getFluidState().isIn(FluidTags.LAVA));
        updateIndex(terrain.gravel, imm, b == Blocks.GRAVEL);
        updateIndex(terrain.containers, imm, b == Blocks.CHEST || b == Blocks.TRAPPED_CHEST || b == Blocks.BARREL);
        updateIndex(terrain.tables, imm, b == Blocks.CRAFTING_TABLE);
        updateIndex(terrain.furnaces, imm, b == Blocks.FURNACE);
        boolean forage = ripeForage(state);
        updateIndex(terrain.berries, imm, forage && b == Blocks.SWEET_BERRY_BUSH);
        updateIndex(terrain.forage, imm, forage);

        // If a diagnostic ore cell was observed and is no longer that ore, retire it!
        if (diagnosticRevealOres) {
            long key = imm.asLong();
            if (terrain.diagCoal.contains(imm) && !(b == Blocks.COAL_ORE || b == Blocks.DEEPSLATE_COAL_ORE)) {
                terrain.diagCoal.remove(imm);
                terrain.retiredDiagOres.add(key);
            }
            if (terrain.diagIron.contains(imm) && !(b == Blocks.IRON_ORE || b == Blocks.DEEPSLATE_IRON_ORE)) {
                terrain.diagIron.remove(imm);
                terrain.retiredDiagOres.add(key);
            }
            if (terrain.diagDiamond.contains(imm) && !(b == Blocks.DIAMOND_ORE || b == Blocks.DEEPSLATE_DIAMOND_ORE)) {
                terrain.diagDiamond.remove(imm);
                terrain.retiredDiagOres.add(key);
            }
        }
    }

    private static void updateIndex(Set<BlockPos> set, BlockPos pos, boolean present) {
        if (present) set.add(pos);
        else set.remove(pos);
    }

    /**
     * Explicitly gated diagnostic-only ore coordinate scan.
     * Scans loaded chunks within 4 chunks of the player for coal, iron, and diamond ore coordinates ONLY.
     * Does NOT reveal intervening terrain, caves, water, or lava!
     */
    private void scanDiagnosticOreTargets(ClientWorld world, ClientPlayerEntity player) {
        ChunkPos center = player.getChunkPos();
        int chunksThisTick = 0;
        for (int cx = center.x - 4; cx <= center.x + 4 && chunksThisTick < 4; cx++) {
            for (int cz = center.z - 4; cz <= center.z + 4 && chunksThisTick < 4; cz++) {
                long cKey = ChunkPos.toLong(cx, cz);
                if (terrain.scannedDiagChunks.contains(cKey)) continue;
                WorldChunk chunk = world.getChunkManager().getWorldChunk(cx, cz);
                if (chunk == null) continue;
                terrain.scannedDiagChunks.add(cKey);
                chunksThisTick++;

                int baseX = cx << 4;
                int baseZ = cz << 4;
                int minY = world.getBottomY();
                int maxY = Math.min(128, world.getTopYInclusive());
                BlockPos.Mutable m = new BlockPos.Mutable();
                for (int y = minY; y <= maxY; y++) {
                    for (int lx = 0; lx < 16; lx++) {
                        for (int lz = 0; lz < 16; lz++) {
                            m.set(baseX + lx, y, baseZ + lz);
                            BlockState st = chunk.getBlockState(m);
                            Block b = st.getBlock();
                            if (b == Blocks.DIAMOND_ORE || b == Blocks.DEEPSLATE_DIAMOND_ORE) {
                                if (!terrain.retiredDiagOres.contains(m.asLong())) terrain.diagDiamond.add(m.toImmutable());
                            } else if (b == Blocks.IRON_ORE || b == Blocks.DEEPSLATE_IRON_ORE) {
                                if (!terrain.retiredDiagOres.contains(m.asLong())) terrain.diagIron.add(m.toImmutable());
                            } else if (b == Blocks.COAL_ORE || b == Blocks.DEEPSLATE_COAL_ORE) {
                                if (!terrain.retiredDiagOres.contains(m.asLong())) terrain.diagCoal.add(m.toImmutable());
                            }
                        }
                    }
                }
            }
        }
    }

    void markOreRetired(BlockPos pos) {
        if (pos == null) return;
        if (diagnosticRevealOres) {
            terrain.retiredDiagOres.add(pos.asLong());
            terrain.diagCoal.remove(pos);
            terrain.diagIron.remove(pos);
            terrain.diagDiamond.remove(pos);
        }
        terrain.coal.remove(pos);
        terrain.iron.remove(pos);
        terrain.diamond.remove(pos);
    }

    void pruneTrees(BlockPos p) {
        // Keep witnessed trunks and foliage between sweeps even when the
        // route begins outside the short-range fan. Corrections still win.
        terrain.logs.removeIf(pos -> pos.getSquaredDistance(p) > TREE_MEMORY_RANGE * TREE_MEMORY_RANGE
            || remembered(pos) == null);
        terrain.leaves.removeIf(pos -> pos.getSquaredDistance(p) > TREE_MEMORY_RANGE * TREE_MEMORY_RANGE
            || remembered(pos) == null);
    }

    private void pruneStaleResources(ClientWorld world, ClientPlayerEntity player) {
        BlockPos p = player.getBlockPos();
        // Prune far-away observed entries so queries stay fast
        pruneTrees(p);
        terrain.stone.removeIf(pos -> pos.getSquaredDistance(p) > 48 * 48);
        terrain.banks.recheck(this, tick);
        terrain.water.removeIf(pos -> pos.getSquaredDistance(p) > 64 * 64);
        terrain.lava.removeIf(pos -> pos.getSquaredDistance(p) > 64 * 64);
        terrain.gravel.removeIf(pos -> pos.getSquaredDistance(p) > 56 * 56);
        terrain.berries.removeIf(pos -> pos.getSquaredDistance(p) > 64 * 64);
        terrain.forage.removeIf(pos -> pos.getSquaredDistance(p) > 64 * 64);
        terrain.caveSights.entrySet().removeIf(e ->
            e.getValue().pos().getSquaredDistance(p) > 128 * 128 || (tick - e.getValue().tick()) > 3600);
        terrain.caveLights.values().removeIf(g ->
            !g.recent(tick) || g.pos().getSquaredDistance(p) > 128 * 128 || isNearKnownTorch(g.pos(), 8.0));
    }

    private boolean isNearKnownTorch(BlockPos pos, double radius) {
        double rSq = radius * radius;
        for (BlockPos t : terrain.torches) {
            if (t.getSquaredDistance(pos) <= rSq) return true;
        }
        return false;
    }

    private static long lightBucket(BlockPos pos) {
        return BlockPos.asLong(pos.getX() >> 2, pos.getY() >> 2, pos.getZ() >> 2);
    }

    private void forgetGlow(BlockPos pos) {
        long key = lightBucket(pos);
        var previous = terrain.caveLights.get(key);
        if (previous != null && previous.pos().equals(pos)) terrain.caveLights.remove(key);
    }

    // Lit redstone emits nine. Only remembered ore within two faces can
    // account for a level-seven sample. Never query unobserved neighbors.
    private boolean litOre(BlockPos front, int level) {
        if (level >= 9) return false;
        for (BlockPos p : BlockPos.iterateOutwards(front, 2, 2, 2)) {
            int distance = p.getManhattanDistance(front);
            if (distance + level > 9) break;
            BlockState seen = remembered(p);
            if (seen != null && seen.getLuminance() >= distance + level && seen.isIn(BlockTags.REDSTONE_ORES))
                return true;
        }
        return false;
    }

    void recordCaveFace(BlockState wall, BlockPos front, BlockPos feet, Vec3d eye, int sky, int level, int now) {
        boolean natural = isNaturalCaveRock(wall);
        boolean ravineDrop = natural && front.getY() <= feet.getY() - 5 && front.getY() <= 60;
        if (natural && sky <= 10 || sky <= 5 || ravineDrop)
            recordCaveSight(front, sky, ravineDrop, now);
        if (sky > 4 || level < 7 || isNearKnownTorch(front, 8) || litOre(front, level)) {
            if (!terrain.caveLights.isEmpty()) forgetGlow(front);
            return;
        }
        if (eye.squaredDistanceTo(Vec3d.ofCenter(front)) < 6 * 6) return;
        long bucket = lightBucket(front);
        CaveLight prior = terrain.caveLights.get(bucket);
        if (terrain.caveLights.size() >= 128 && prior == null) return;
        // Repeated looks from farther away refresh the sighting, but do
        // not make the same light a discovery from the more distant stance.
        BlockPos witness = prior != null && prior.recent(now)
            && prior.witness().getSquaredDistance(front) <= feet.getSquaredDistance(front) ? prior.witness() : feet;
        terrain.caveLights.put(bucket, new CaveLight(front.toImmutable(), witness.toImmutable(), level, now));
    }

    private void recordCaveSight(BlockPos front, int skyLight, boolean ravineLike, int now) {
        // Quantize to 2x2x2 cells so cave memory stays compact & fast while keeping crisp geometry
        long bucket = BlockPos.asLong(front.getX() >> 1, front.getY() >> 1, front.getZ() >> 1);
        CaveSight prev = terrain.caveSights.get(bucket);
        int floorY = prev == null ? front.getY() : Math.min(prev.minFloorY(), front.getY());
        boolean ravine = ravineLike || (prev != null && prev.ravineLike());
        int bestSky = prev == null ? skyLight : Math.min(prev.skyLight(), skyLight);
        if (terrain.caveSights.size() < 900 || prev != null) {
            terrain.caveSights.put(bucket, new CaveSight(front.toImmutable(), floorY, bestSky, ravine, now));
        }
    }

    private static boolean isNaturalCaveRock(BlockState st) {
        Block b = st.getBlock();
        return b == Blocks.STONE || b == Blocks.DEEPSLATE || b == Blocks.TUFF
            || b == Blocks.ANDESITE || b == Blocks.DIORITE || b == Blocks.GRANITE
            || b == Blocks.CALCITE || b == Blocks.DRIPSTONE_BLOCK || b == Blocks.GRAVEL
            || b == Blocks.COAL_ORE || b == Blocks.DEEPSLATE_COAL_ORE
            || b == Blocks.IRON_ORE || b == Blocks.DEEPSLATE_IRON_ORE
            || b == Blocks.COPPER_ORE || b == Blocks.DEEPSLATE_COPPER_ORE
            || b == Blocks.GOLD_ORE || b == Blocks.DEEPSLATE_GOLD_ORE
            || b == Blocks.DIAMOND_ORE || b == Blocks.DEEPSLATE_DIAMOND_ORE;
    }

    static boolean isCaveWallBlock(BlockState st, RegistryKey<World> dimension) {
        if (isNaturalCaveRock(st)) return true;
        Block b = st.getBlock();
        if (dimension == World.NETHER && (b == Blocks.NETHERRACK || b == Blocks.BASALT || b == Blocks.BLACKSTONE
                || b == Blocks.SOUL_SOIL || b == Blocks.SOUL_SAND || b == Blocks.WARPED_NYLIUM
                || b == Blocks.CRIMSON_NYLIUM || b == Blocks.NETHER_BRICKS || b == Blocks.NETHER_QUARTZ_ORE
                || b == Blocks.NETHER_GOLD_ORE)) return true;
        if (dimension == World.END && b == Blocks.END_STONE) return true;
        return b == Blocks.DIRT || b == Blocks.COARSE_DIRT || b == Blocks.CLAY || b == Blocks.SANDSTONE;
    }

    // On soul sand, mud and other low floors getBlockPos() can be the
    // support itself. Paths and walked landings both use the dry cell above it.
    BlockPos walkingFeet(ClientPlayerEntity player) {
        return walkingFeet(player.getBlockPos(), player.getY(), player.isOnGround()
            && !player.hasVehicle() && !player.isTouchingWater() && !player.isInLava());
    }

    BlockPos walkingFeet(BlockPos feet, double height, boolean grounded) {
        if (!grounded || height <= feet.getY()) return feet;
        var support = getObserved(feet);
        if (!isSolidSupport(support)) return feet;
        double top = support.getCollisionShape(EmptyBlockView.INSTANCE, feet).getMax(Direction.Axis.Y);
        if (top < .5 || top >= 1 || Math.abs(height - (feet.getY() + top)) > 1e-5) return feet;
        var stand = feet.up();
        return LavaSurvey.tread(this, stand) ? stand : feet;
    }

    void recordTread(BlockPos feet) {
        if (LavaSurvey.tread(this, feet)) terrain.stairs.record(feet);
    }

    WalkedStairs stairs() { return terrain.stairs; }

    void trimOldMemory(BlockPos playerPos, int tick) {
        var retained = terrain.stairs.retainedCells();
        int cutoff = tick - 600;
        terrain.memory.entrySet().removeIf(e -> {
            if (e.getValue().tick() >= cutoff || retained.contains(e.getKey())) return false;
            BlockPos bp = BlockPos.fromLong(e.getKey());
            if (bp.getSquaredDistance(playerPos) <= 40 * 40) return false;
            if (terrain.banks.retains(bp)) return false;
            Block b = e.getValue().state().getBlock();
            // Return gates and key discoveries must outlive the intervening journey.
            if (b == Blocks.NETHER_PORTAL || b == Blocks.END_PORTAL || b == Blocks.END_PORTAL_FRAME
                    || b == Blocks.END_GATEWAY || b == Blocks.SPAWNER || b == Blocks.TRIAL_SPAWNER
                    || b == Blocks.BELL || terrain.containers.contains(bp) || terrain.lavaHistory.contains(bp)
                    || b == Blocks.LAVA && terrain.surfaceLava.remembers(bp)) return false;
            terrain.landmarks.remove(bp);
            return true;
        });
    }

    /** Query observed block state (combat-flow geometry + observed voxel memory). Returns null if unobserved. */
    BlockState getObserved(int x, int y, int z) {
        long key = BlockPos.asLong(x, y, z);
        BlockState cf = combatFlowMemory.get(key);
        if (cf != null) return cf;
        ObservedBlock ob = terrain.memory.get(key);
        return ob == null ? null : ob.state();
    }

    BlockState getObserved(BlockPos pos) {
        return getObserved(pos.getX(), pos.getY(), pos.getZ());
    }

    CombatPlanner.CellKind getPhysicalKind(int x, int y, int z) {
        return physicalGeometry.getOrDefault(BlockPos.asLong(x, y, z), CombatPlanner.CellKind.UNKNOWN);
    }

    CombatPlanner.CellKind getCellKind(int x, int y, int z) {
        BlockState st = getObserved(x, y, z);
        if (st != null) return classifyCellKind(st);
        return getPhysicalKind(x, y, z);
    }

    boolean isDryPassable(int x, int y, int z) {
        BlockState st = getObserved(x, y, z);
        if (st != null) return isPassable(st) && st.getFluidState().isEmpty();
        return getPhysicalKind(x, y, z) == CombatPlanner.CellKind.PASSABLE;
    }

    boolean isSolidGeometry(int x, int y, int z) {
        BlockState st = getObserved(x, y, z);
        if (st != null) return isSolidSupport(st);
        return getPhysicalKind(x, y, z) == CombatPlanner.CellKind.SOLID;
    }

    boolean isWaterGeometry(int x, int y, int z) {
        BlockState st = getObserved(x, y, z);
        if (st != null) return st.getFluidState().isIn(FluidTags.WATER);
        return getPhysicalKind(x, y, z) == CombatPlanner.CellKind.WATER;
    }

    boolean isHazardGeometry(int x, int y, int z) {
        BlockState st = getObserved(x, y, z);
        if (st != null) return isHazardBlock(st);
        return getPhysicalKind(x, y, z) == CombatPlanner.CellKind.HAZARD;
    }

    // A combat sweep can contradict an old observation but cannot supply
    // a missing floor, an exposed ore face or a new deposit for the model.
    BlockState remembered(BlockPos pos) {
        ObservedBlock saved = terrain.memory.get(pos.asLong());
        return saved != null && !saved.combatFlow() && saved.state() == getObserved(pos) ? saved.state() : null;
    }

    boolean witnessedSince(BlockPos pos, int since) {
        ObservedBlock observation = terrain.memory.get(pos.asLong());
        return observation != null && !observation.combatFlow() && observation.tick() >= since;
    }

    boolean isCombatFlowActive() { return tick <= combatFlowUntilTick; }

    boolean canSurvey(ClientPlayerEntity player) {
        return !isCombatFlowActive() && Outlook.safeToLook(activeThreats(player), hasIncomingArrow())
            && visibleLiving.stream().noneMatch(EndermanEntity.class::isInstance);
    }
    int lastHurtTick() { return damage.lastHurtTick; }
    int lastAttackTick() { return damage.lastAttackTick; }
    String lastDamageCause() { return damage.cause; }
    boolean checkBehind(int currentTick) { return damage.checkBehind(currentTick); }
    boolean recentFireDamage(int currentTick) { return damage.recentFireDamage(currentTick); }

    List<LivingEntity> visibleHostiles() { return visibleHostiles; }
    List<AnimalEntity> visibleFoodAnimals() { return visibleFoodAnimals; }
    List<LivingEntity> visibleLiving() { return visibleLiving; }
    List<ItemEntity> visibleDrops() { return visibleDrops; }
    List<EndCrystalEntity> visibleCrystals() { return visibleCrystals; }
    List<EyeOfEnderEntity> visibleEyes() { return visibleEyes; }

    /** Search ONLY genuinely observed voxel memory for any matching block within maxDist (100% honest, zero X-ray). */
    List<BlockPos> findNearestObservedBlocks(
        Predicate<BlockState> match,
        BlockPos from,
        double maxDist,
        int limit,
        Set<BlockPos> skip
    ) {
        if (match == null || from == null) return List.of();
        double maxSq = maxDist * maxDist;
        List<BlockPos> found = new ArrayList<>();
        for (var e : terrain.memory.entrySet()) {
            BlockState st = e.getValue().state();
            if (st == null || st.isAir() || !match.test(st)) continue;
            BlockPos bp = BlockPos.fromLong(e.getKey());
            if (skip != null && skip.contains(bp)) continue;
            if (bp.getSquaredDistance(from) <= maxSq) {
                found.add(bp);
            }
        }
        found.sort(Comparator.comparingDouble(p -> p.getSquaredDistance(from)));
        return found.size() > limit ? found.subList(0, limit) : found;
    }

    /** Match a flexible block target string (exact id, tag alias, or suffix like "iron_ore", "logs", "obsidian"). */
    static boolean matchesBlockTarget(BlockState st, String rawTarget) {
        if (st == null || st.isAir() || rawTarget == null || rawTarget.isBlank()) return false;
        String t = VanillaRecipeCatalog.stripNamespace(rawTarget.trim().toLowerCase());
        Block b = st.getBlock();
        String id = Registries.BLOCK.getId(b).getPath();
        if (id.equals(t)) return true;
        return switch (t) {
            case "obsidian", "end_portal", "end_portal_frame", "nether_portal" -> false; // exact IDs only
            case "log", "logs", "wood" -> st.isIn(BlockTags.LOGS);
            case "stone", "cobblestone" -> b == Blocks.STONE || b == Blocks.COBBLESTONE || b == Blocks.DEEPSLATE || b == Blocks.COBBLED_DEEPSLATE;
            case "coal", "coal_ore" -> b == Blocks.COAL_ORE || b == Blocks.DEEPSLATE_COAL_ORE;
            case "iron", "iron_ore", "raw_iron" -> b == Blocks.IRON_ORE || b == Blocks.DEEPSLATE_IRON_ORE;
            case "gold", "gold_ore", "raw_gold" -> b == Blocks.GOLD_ORE || b == Blocks.DEEPSLATE_GOLD_ORE || b == Blocks.NETHER_GOLD_ORE;
            case "diamond", "diamond_ore" -> b == Blocks.DIAMOND_ORE || b == Blocks.DEEPSLATE_DIAMOND_ORE;
            case "copper", "copper_ore" -> b == Blocks.COPPER_ORE || b == Blocks.DEEPSLATE_COPPER_ORE;
            case "redstone", "redstone_ore" -> b == Blocks.REDSTONE_ORE || b == Blocks.DEEPSLATE_REDSTONE_ORE;
            case "lapis", "lapis_ore" -> b == Blocks.LAPIS_ORE || b == Blocks.DEEPSLATE_LAPIS_ORE;
            case "quartz", "nether_quartz_ore" -> b == Blocks.NETHER_QUARTZ_ORE;
            case "ancient_debris", "debris" -> b == Blocks.ANCIENT_DEBRIS;
            case "chest", "container" -> b == Blocks.CHEST || b == Blocks.TRAPPED_CHEST || b == Blocks.BARREL;
            case "bed" -> st.isIn(BlockTags.BEDS);
            case "wool" -> st.isIn(BlockTags.WOOL);
            case "leaves" -> st.isIn(BlockTags.LEAVES);
            default -> id.endsWith("_" + t) || id.contains(t);
        };
    }

    /**
     * Build a compact, 100% honest local spatial summary from observed voxels and visible entities
     * so the async LLM commander understands local geometry, fluids, blockers, entities, and POIs.
     */
    JsonObject buildSpatialSummary(ClientPlayerEntity player, ClientWorld world, Predicate<BlockPos> reserved) {
        JsonObject out = new JsonObject();
        if (player == null || world == null) return out;
        BlockPos feet = player.getBlockPos();
        out.addProperty("skyLight", world.getLightLevel(net.minecraft.world.LightType.SKY, feet));
        out.addProperty("blockLight", world.getLightLevel(net.minecraft.world.LightType.BLOCK, feet));
        out.addProperty("underSky", world.isSkyVisible(feet));
        out.addProperty("inWater", player.isTouchingWater());
        out.addProperty("inLava", player.isInLava());
        out.addProperty("onFire", player.isOnFire());
        if (lastHurtTick() >= 0) {
            out.addProperty("lastDamageCause", lastDamageCause());
            out.addProperty("damageAgeTicks", tick - lastHurtTick());
        }
        world.getBiome(feet).getKey().ifPresent(k -> out.addProperty("biome", k.getValue().getPath()));

        // Immediate cardinal + vertical terrain status (strictly from observed blocks)
        BlockPos stand = walkingFeet(player);
        JsonObject dirs = new JsonObject();
        Direction[] card = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};
        String[] labels = {"N", "E", "S", "W"};
        for (int i = 0; i < 4; i++) {
            dirs.addProperty(labels[i], summarizeDirection(stand, card[i]));
        }
        BlockState above2 = getObserved(stand.up(2));
        BlockState above3 = getObserved(stand.up(3));
        String upSummary = "open";
        if (above2 != null && !above2.getFluidState().isEmpty() || above3 != null && !above3.getFluidState().isEmpty()) {
            upSummary = "overhead_fluid";
        } else if (above2 != null && !isPassable(above2)) {
            upSummary = "solid_" + Registries.BLOCK.getId(above2.getBlock()).getPath();
        }
        dirs.addProperty("up", upSummary);
        BlockState below = getObserved(stand.down());
        dirs.addProperty("down", below == null ? "unseen" : Registries.BLOCK.getId(below.getBlock()).getPath());
        out.add("directions", dirs);

        // Visible living entities (compact type@dist list)
        JsonArray ents = new JsonArray();
        for (int i = 0; i < Math.min(8, visibleLiving.size()); i++) {
            LivingEntity le = visibleLiving.get(i);
            String eid = Registries.ENTITY_TYPE.getId(le.getType()).getPath();
            int dist = (int) Math.round(Math.sqrt(le.squaredDistanceTo(player)));
            ents.add(eid + "@" + dist + "m");
        }
        out.add("visibleEntities", ents);

        out.add("notablePOIs", nearestLandmarks(feet, true, reserved));
        return out;
    }

    String summarizeDirection(BlockPos feet, Direction d) {
        BlockPos p1 = feet.offset(d);
        BlockState sFeet = getObserved(p1);
        BlockState sHead = getObserved(p1.up());
        BlockState sFloor = getObserved(p1.down());
        if (sFeet == null && sHead == null) return "unseen";
        if (sFeet != null && sFeet.getFluidState().isIn(FluidTags.LAVA)) return "lava";
        if (sFeet != null && sFeet.getFluidState().isIn(FluidTags.WATER)) return "water";
        if (sFeet != null && !isPassable(sFeet)) {
            BlockState sUp2 = getObserved(p1.up(2));
            if (sHead != null && isPassable(sHead) && (sUp2 == null || isPassable(sUp2))) {
                return "step_up";
            }
            return "wall";
        }
        if (sFloor != null && sFloor.getFluidState().isIn(FluidTags.LAVA)) return "lava_drop";
        if (sFloor != null && isPassable(sFloor)) {
            BlockState sFloor2 = getObserved(p1.down(2));
            if (sFloor2 != null && sFloor2.getFluidState().isIn(FluidTags.LAVA)) return "lava_drop";
            if (sFloor2 != null && isPassable(sFloor2)) return "drop";
            return "step_down";
        }
        return "open";
    }

    JsonObject travelLeadsFrom(BlockPos feet) {
        return travelLeadsFrom(feet, pos -> false);
    }

    MasonryView.Profile brickProfile(BlockPos feet) {
        return dimension == World.NETHER ? MasonryView.sample(feet, terrain.landmarks, this::remembered) : null;
    }

    Vec3d inspectBricks(ClientPlayerEntity player, BlockPos destination) {
        var feet = walkingFeet(player);
        var profile = brickProfile(feet);
        boolean relevant = profile != null && (destination == null
            || destination.getSquaredDistance(profile.near()) <= 16 * 16
            || destination.getSquaredDistance(profile.highest()) <= 16 * 16);
        boolean fresh = relevant && (witnessedSince(profile.near(), tick - 30)
            || witnessedSince(profile.highest(), tick - 30));
        return masonry.inspect(profile, feet, player.getYaw(), player.getPitch(), tick,
            relevant && (fresh || masonry.inspecting()));
    }

    JsonObject travelLeadsFrom(BlockPos feet, Predicate<BlockPos> reserved) {
        JsonObject out = new JsonObject();
        out.add("nearest", nearestLandmarks(feet, false, reserved));
        var bricks = brickProfile(feet);
        if (bricks != null) out.add("masonry", masonry.describe(bricks, tick,
            p -> tick - terrain.memory.get(p.asLong()).tick()));
        var banks = terrain.banks.describe(this, feet, tick);
        if (!banks.isEmpty()) out.add("waterBanks", banks);
        return out;
    }

    // A landmark is a witnessed block, not a structure lookup or a prediction of its contents.
    JsonArray nearestLandmarks(BlockPos feet, boolean local, Predicate<BlockPos> reserved) {
        Map<String, BlockPos> nearest = new TreeMap<>();
        for (var entry : terrain.landmarks.entrySet()) {
            String kind = entry.getValue();
            BlockPos pos = entry.getKey();
            double distance = pos.getSquaredDistance(feet);
            if (local ? distance > 56 * 56 : kind.equals("lava")) continue;
            if (kind.equals("end_fountain_clue") && !hasBedrockRim(pos)) continue;
            // A paid frame is a return landmark. It must not hide a farther
            // exposed deposit or direct a mining order back into the frame.
            if (kind.equals("obsidian")) {
                if (!hasExposedFace(pos)) continue;
                if (reserved.test(pos)) kind = "reserved_obsidian";
            }
            BlockPos previous = nearest.get(kind);
            if (previous != null) {
                double best = previous.getSquaredDistance(feet);
                if (distance > best || distance == best && pos.compareTo(previous) >= 0) continue;
            }
            nearest.put(kind, pos);
        }
        var bank = local ? null : LavaSurvey.returnBank(this, terrain.lavaHistory, feet);
        if (bank != null) nearest.put("lava_bank_clue", bank.getFirst());
        var glimpse = local ? null : terrain.surfaceLava.nearest(feet, tick, false);
        if (glimpse != null) nearest.put("lava_sighting", glimpse.pos);
        JsonArray result = new JsonArray();
        for (var entry : nearest.entrySet()) {
            BlockPos p = entry.getValue();
            ObservedBlock seen = terrain.memory.get(p.asLong());
            JsonObject point = new JsonObject();
            point.addProperty("kind", entry.getKey());
            point.addProperty("x", p.getX());
            point.addProperty("y", p.getY());
            point.addProperty("z", p.getZ());
            point.addProperty("dist", Math.round(Math.sqrt(p.getSquaredDistance(feet))));
            if (!local) {
                point.addProperty("block", Registries.BLOCK.getId(seen.state().getBlock()).getPath());
                int age = tick - seen.tick();
                if (glimpse != null && entry.getKey().equals("lava_sighting")) {
                    point.addProperty("needsRecheck", glimpse.retired == null);
                    point.addProperty("approach", glimpse.status());
                }
                if (bank != null && entry.getKey().equals("lava_bank_clue")) {
                    for (var cell : bank) age = Math.max(age, tick - terrain.memory.get(cell.asLong()).tick());
                    point.addProperty("previouslySeenStill", bank.size());
                    point.addProperty("needsRecheck", true);
                }
                point.addProperty("ageTicks", age);
            }
            if (seen.state().isOf(Blocks.END_PORTAL_FRAME)) point.addProperty("eye", seen.state().get(EndPortalFrameBlock.EYE));
            result.add(point);
        }
        return result;
    }

    // The fountain has a broad bedrock footprint. A spike cap is a single
    // block and a gateway's cross spans at most three blocks.
    private boolean hasBedrockRim(BlockPos pos) {
        for (Direction side : Direction.Type.HORIZONTAL) {
            for (int d = 3; d <= 6; d++) {
                if ("end_fountain_clue".equals(terrain.landmarks.get(pos.offset(side, d)))) return true;
            }
        }
        return false;
    }

    private boolean hasExposedFace(BlockPos pos) {
        for (Direction side : Direction.values()) {
            BlockState adjacent = getObserved(pos.offset(side));
            if (adjacent != null && isPassable(adjacent)) return true;
        }
        return false;
    }

    private String classifyNotablePoi(BlockState st) {
        Block b = st.getBlock();
        if (b == Blocks.CHEST || b == Blocks.TRAPPED_CHEST || b == Blocks.BARREL) return "chest";
        if (b == Blocks.NETHER_PORTAL) return "nether_portal";
        if (b == Blocks.END_PORTAL) return dimension == World.END ? "end_exit" : "end_portal";
        if (b == Blocks.END_PORTAL_FRAME) return "end_portal_frame";
        if (b == Blocks.END_GATEWAY) return "end_gateway";
        if (b == Blocks.SPAWNER) return "spawner";
        if (b == Blocks.TRIAL_SPAWNER) return "trial_spawner";
        if (b == Blocks.VAULT) return "vault";
        if (b == Blocks.OBSIDIAN) return "obsidian";
        if (b == Blocks.CRYING_OBSIDIAN) return "crying_obsidian";
        if (b == Blocks.LAVA) return "lava";
        if (b == Blocks.GOLD_ORE || b == Blocks.DEEPSLATE_GOLD_ORE || b == Blocks.NETHER_GOLD_ORE) return "gold_ore";
        if (b == Blocks.ANCIENT_DEBRIS) return "ancient_debris";
        if (b == Blocks.BREWING_STAND) return "brewing_stand";
        if (b == Blocks.ENCHANTING_TABLE) return "enchanting_table";
        if (st.isIn(BlockTags.BEDS)) return "bed";
        if (dimension == World.NETHER) {
            if (b == Blocks.NETHER_BRICKS || b == Blocks.NETHER_BRICK_FENCE || b == Blocks.NETHER_BRICK_STAIRS) {
                return "nether_fortress_clue";
            }
            if (b == Blocks.GILDED_BLACKSTONE) return "bastion_clue";
        } else if (dimension == World.OVERWORLD) {
            if (st.isIn(BlockTags.PLANKS)) return "planks";
            if (b == Blocks.STONE_BRICKS || b == Blocks.CRACKED_STONE_BRICKS || b == Blocks.MOSSY_STONE_BRICKS
                    || b == Blocks.STONE_BRICK_STAIRS) return "stronghold_clue";
            if (b == Blocks.BELL) return "village_clue";
            // A roof, window or door is visible from directions where a bell
            // is hidden. Report the material even when it could be our own.
            if (st.isIn(BlockTags.WOODEN_STAIRS) || st.isIn(BlockTags.WOODEN_DOORS)
                    || b == Blocks.GLASS_PANE || b == Blocks.LANTERN) return "building_clue";
            if (b == Blocks.HAY_BLOCK) return "hay_block";
            if (b == Blocks.FARMLAND || b == Blocks.COMPOSTER) return "farm_clue";
            if (b == Blocks.REINFORCED_DEEPSLATE) return "ancient_city_clue";
            if (b == Blocks.RAIL) return "rail";
        } else if (dimension == World.END) {
            if (b == Blocks.BEDROCK) return "end_fountain_clue";
            if (b == Blocks.PURPUR_BLOCK || b == Blocks.PURPUR_PILLAR) return "end_city_clue";
        }
        return null;
    }

    Set<BlockPos> observedLogs() { return terrain.logs; }
    Set<BlockPos> observedLeaves() { return terrain.leaves; }
    Set<BlockPos> observedStone() { return terrain.stone; }
    Set<BlockPos> observedCoal() { return terrain.coal; }
    Set<BlockPos> observedIron() { return terrain.iron; }
    Set<BlockPos> observedGold() { return terrain.gold; }
    Set<BlockPos> observedDiamond() { return terrain.diamond; }
    Set<BlockPos> observedContainers() { return terrain.containers; }
    boolean recentSurfaceWater(BlockPos cell, int now) {
        return dimension == World.OVERWORLD && terrain.banks.recent(this, cell, now);
    }
    void rememberWaterBank(BlockPos stand) { terrain.banks.note(this, stand, tick); }
    Set<BlockPos> observedWater() { return terrain.water; }
    Set<BlockPos> observedGround() { return terrain.ground; }
    Set<BlockPos> observedLava() { return terrain.lava; }
    Set<BlockPos> observedGravel() { return terrain.gravel; }
    Set<BlockPos> observedBerries() { return terrain.berries; }
    Set<BlockPos> observedForage() { return terrain.forage; }
    Set<BlockPos> observedTables() { return terrain.tables; }
    Set<BlockPos> observedFurnaces() { return terrain.furnaces; }
    Set<BlockPos> observedEndFrames() { return terrain.frames; }
    Collection<CaveSight> observedCaveSights() { return terrain.caveSights.values(); }

    static final double MAX_ORE_TARGET_DIST = 64.0;

    static boolean isOreWithinRange(BlockPos from, BlockPos target, double maxDist) {
        return from != null && target != null && from.getSquaredDistance(target) <= maxDist * maxDist;
    }

    /** Returns nearest observed ore of `kind` within local pursuit range (64m), or diagnostic ore if diagnostic reveal is active. */
    List<BlockPos> nearestOreTargets(OreKind kind, BlockPos from, int limit, Set<BlockPos> skip) {
        return nearestOreTargets(kind, from, limit, skip, MAX_ORE_TARGET_DIST);
    }

    List<BlockPos> nearestOreTargets(OreKind kind, BlockPos from, int limit, Set<BlockPos> skip, double radius) {
        return nearestOreTargets(kind, from, limit, skip, radius, null);
    }

    BlockPos nearestMatchingOre(OreKind kind, BlockPos from, Set<BlockPos> skip, Predicate<BlockPos> eligible) {
        var best = nearestOreTargets(kind, from, 1, skip, MAX_ORE_TARGET_DIST, eligible);
        return best.isEmpty() ? null : best.getFirst();
    }

    private List<BlockPos> nearestOreTargets(OreKind kind, BlockPos from, int limit, Set<BlockPos> skip,
                                             double radius, Predicate<BlockPos> eligible) {
        if (limit <= 0 || radius < 0) return List.of();
        radius = Math.min(radius, MAX_ORE_TARGET_DIST);
        Set<BlockPos> observed = switch (kind) {
            case COAL -> terrain.coal;
            case IRON -> terrain.iron;
            case DIAMOND -> terrain.diamond;
        };
        if (observed.isEmpty() && !diagnosticRevealOres) return List.of();
        // Most callers need only one or a handful of entries. Keep a
        // stable prefix without sorting or retaining the whole ore index.
        int capacity = diagnosticRevealOres ? limit : Math.min(limit, observed.size());
        double[] scores = capacity <= OreDeposits.SAMPLE ? new double[capacity] : null;
        List<BlockPos> candidates = new ArrayList<>(scores == null ? 16 : capacity);
        for (BlockPos pos : observed) {
            if (isOreWithinRange(from, pos, radius) && (skip == null || !skip.contains(pos))) {
                offerOre(candidates, scores, from, pos, true, eligible);
            }
        }
        if (diagnosticRevealOres) {
            Set<BlockPos> diag = switch (kind) {
                case COAL -> terrain.diagCoal;
                case IRON -> terrain.diagIron;
                case DIAMOND -> terrain.diagDiamond;
            };
            for (BlockPos pos : diag) {
                if ((radius == MAX_ORE_TARGET_DIST || isOreWithinRange(from, pos, radius))
                        && (skip == null || !skip.contains(pos)) && !observed.contains(pos)) {
                    offerOre(candidates, scores, from, pos, false, eligible);
                }
            }
        }
        // Score prefers targets closer horizontally and not way above the player
        if (scores == null) candidates.sort(Comparator.comparingDouble(pos -> oreScore(from, pos, observed.contains(pos))));
        return candidates.size() <= limit ? candidates : candidates.subList(0, limit);
    }

    private static void offerOre(List<BlockPos> keep, double[] scores, BlockPos from, BlockPos pos, boolean observed,
                                 Predicate<BlockPos> eligible) {
        if (scores == null) {
            if (eligible == null || eligible.test(pos)) keep.add(pos);
            return;
        }
        double score = oreScore(from, pos, observed);
        int size = keep.size(), lo = 0, hi = size;
        if (size == scores.length && score >= scores[size - 1]) return;
        if (eligible != null && !eligible.test(pos)) return;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (scores[mid] <= score) lo = mid + 1;
            else hi = mid;
        }
        if (size == scores.length) keep.remove(--size);
        System.arraycopy(scores, lo, scores, lo + 1, size - lo);
        scores[lo] = score;
        keep.add(lo, pos);
    }

    private static double oreScore(BlockPos from, BlockPos pos, boolean alreadySeen) {
        double horiz = Math.hypot(pos.getX() - from.getX(), pos.getZ() - from.getZ());
        int dy = pos.getY() - from.getY();
        double vert = dy < 0 ? (-dy) * 1.6 : dy * 2.4;
        return horiz + vert - (alreadySeen ? 12.0 : 0.0);
    }

    BlockPos nearestObserved(Set<BlockPos> set, BlockPos from, double maxDist, Set<BlockPos> skip) {
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        double maxSq = maxDist * maxDist;
        for (BlockPos pos : set) {
            if (skip != null && skip.contains(pos)) continue;
            double dSq = pos.getSquaredDistance(from);
            if (dSq > maxSq) continue;
            // Slightly prefer reachable/same-height blocks over high canopy blocks
            double score = Math.sqrt(dSq) + Math.abs(pos.getY() - from.getY()) * 0.8;
            if (score < bestScore) {
                bestScore = score;
                best = pos;
            }
        }
        return best;
    }

    boolean isNearKnownLava(int x, int y, int z) {
        for (Direction d : Direction.values()) {
            BlockState st = getObserved(x + d.getOffsetX(), y + d.getOffsetY(), z + d.getOffsetZ());
            if (st != null && st.getFluidState().isIn(FluidTags.LAVA)) return true;
        }
        return false;
    }

    boolean isNearKnownFluidAboveOrSide(int x, int y, int z) {
        BlockState above = getObserved(x, y + 1, z);
        if (above != null ? !above.getFluidState().isEmpty()
                : getPhysicalKind(x, y + 1, z) == CombatPlanner.CellKind.WATER) return true;
        for (Direction d : Direction.Type.HORIZONTAL) {
            int nx = x + d.getOffsetX(), nz = z + d.getOffsetZ();
            BlockState side = getObserved(nx, y, nz);
            if (side != null ? !side.getFluidState().isEmpty()
                    : getPhysicalKind(nx, y, nz) == CombatPlanner.CellKind.WATER) return true;
        }
        return false;
    }

    static boolean isHazardBlock(BlockState st) {
        if (st == null) return false;
        FluidState fs = st.getFluidState();
        if (fs.isIn(FluidTags.LAVA)) return true;
        Block b = st.getBlock();
        return b == Blocks.FIRE || b == Blocks.SOUL_FIRE || b == Blocks.MAGMA_BLOCK
            || b == Blocks.CACTUS || b == Blocks.CAMPFIRE || b == Blocks.SOUL_CAMPFIRE
            || b == Blocks.SWEET_BERRY_BUSH || b == Blocks.POWDER_SNOW || b == Blocks.WITHER_ROSE;
    }

    static boolean isSolidSupport(BlockState st) {
        if (st == null || st.isAir() || !st.getFluidState().isEmpty()) return false;
        if (isHazardBlock(st)) return false;
        Block b = st.getBlock();
        if (b == Blocks.COBWEB || b == Blocks.BIG_DRIPLEAF || b == Blocks.SCAFFOLDING) return false;
        if (b instanceof FenceBlock || b instanceof WallBlock || b instanceof FenceGateBlock) return false;
        return st.blocksMovement();
    }

    static boolean isPassable(BlockState st) {
        if (st == null) return false;
        if (isHazardBlock(st) || st.isOf(Blocks.COBWEB)) return false;
        if (!st.getFluidState().isEmpty()) return st.getFluidState().isIn(FluidTags.WATER);
        if (st.isOf(Blocks.SNOW) && st.contains(net.minecraft.block.SnowBlock.LAYERS)
                && st.get(net.minecraft.block.SnowBlock.LAYERS) <= 2) return true;
        return st.isAir() || !st.blocksMovement();
    }

    static boolean isUnbreakable(BlockState st) {
        if (st == null) return false;
        Block b = st.getBlock();
        return b == Blocks.BEDROCK || b == Blocks.BARRIER || b == Blocks.END_PORTAL_FRAME
            || b == Blocks.END_PORTAL || b == Blocks.NETHER_PORTAL || b == Blocks.WATER || b == Blocks.LAVA;
    }
}
