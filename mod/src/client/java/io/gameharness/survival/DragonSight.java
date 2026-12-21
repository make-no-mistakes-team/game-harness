package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.AreaEffectCloudEntity;
import net.minecraft.entity.boss.dragon.EnderDragonEntity;
import net.minecraft.entity.boss.dragon.phase.PhaseType;
import net.minecraft.entity.decoration.EndCrystalEntity;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.World;

/** Observations for the opt-in End fight. References are usable only on the current client tick. */
final class DragonSight {
    // Arena targeting only. Never change the client's render distance.
    private static final double MAX_SIGHT_BLOCKS = 40;
    private double range;
    private static final int DRAGON_MEMORY_TICKS = 100;
    private static final int CRYSTAL_MEMORY_TICKS = 1200;
    private ClientWorld world;
    private ClientPlayerEntity player;
    private int tick;
    private EnderDragonEntity dragon;
    private Vec3d head, dragonAim, danger;
    private boolean perched, defeated;
    private final List<EndCrystalEntity> crystals = new ArrayList<>();
    private final Map<Integer, Vec3d> crystalAims = new LinkedHashMap<>();
    private final Map<Integer, CrystalObservation> crystalMemory = new LinkedHashMap<>();
    private final Map<Integer, Integer> crystalAttacks = new LinkedHashMap<>();
    private final Map<Integer, Vec3d> clearedCrystalMemory = new LinkedHashMap<>();
    private final TowerSight towers = new TowerSight();
    private DragonObservation lastDragon;
    private JsonArray clouds = new JsonArray();
    private List<Breath> hazards = List.of();
    private final BreathMemory breathMemory = new BreathMemory();
    record Breath(Vec3d center, double radius) {
        boolean near(Vec3d point) {
            Vec3d delta = point.subtract(center);
            return Math.abs(delta.y) <= 2 && delta.horizontalLengthSquared() <= radius * radius;
        }
    }

    /** Retain only the last witnessed circle through a short turn away from it. */
    static final class BreathMemory {
        private record Observation(Breath area, int tick) {}
        private final Map<Integer, Observation> observations = new LinkedHashMap<>();

        void note(int id, Breath area, int tick) {
            observations.remove(id);
            observations.put(id, new Observation(area, tick));
            while (observations.size() > 16) observations.remove(observations.keySet().iterator().next());
        }

        void expire(int now) {
            observations.values().removeIf(observation -> now < observation.tick || now - observation.tick > 30);
        }

        List<Breath> areas() { return observations.values().stream().map(Observation::area).toList(); }
        void clear() { observations.clear(); }
    }

    record Seen(Vec3d position, Vec3d velocity, int tick) {
        boolean fresh(int now, int lifetime) { return now >= tick && now - tick <= lifetime; }
    }
    private record DragonObservation(int entityId, Seen seen, Vec3d head, float health, float maxHealth,
                                     boolean perched, String phase, boolean dying) {}
    private record CrystalObservation(Seen seen, Box bounds, boolean caged) {}

    static double sightRange(int viewChunks) {
        return Math.min(MAX_SIGHT_BLOCKS, Math.max(0, viewChunks) * 16.0);
    }

    static boolean inRange(Vec3d eye, Vec3d position, double range) {
        return eye.squaredDistanceTo(position) <= range * range;
    }

    double range() { return range; }

    void tick(MinecraftClient client, int now) {
        if (world != client.world || player != client.player || now < tick) {
            // One DragonSight belongs to one diagnostic. Respawn invalidates entity
            // references, but a witnessed explosion still happened on this island.
            boolean sameFight = now >= tick && world != null && client.world != null
                    && world.getRegistryKey() == World.END && client.world.getRegistryKey() == World.END;
            if (!sameFight) clearedCrystalMemory.clear();
            reset();
        }
        world = client.world;
        player = client.player;
        tick = now;
        dragon = null;
        head = dragonAim = danger = null;
        perched = false;
        crystals.clear();
        crystalAims.clear();
        clouds = new JsonArray();
        hazards = List.of();
        breathMemory.expire(tick);
        towers.expire(tick);
        if (lastDragon != null && !lastDragon.seen.fresh(tick, DRAGON_MEMORY_TICKS)) lastDragon = null;
        crystalMemory.entrySet().removeIf(e -> !e.getValue().seen.fresh(tick, CRYSTAL_MEMORY_TICKS));
        crystalAttacks.entrySet().removeIf(e -> tick - e.getValue() > 200
                || !crystalMemory.containsKey(e.getKey()) && !clearedCrystalMemory.containsKey(e.getKey()));
        if (world == null || player == null || !player.isAlive()
                || !World.END.equals(world.getRegistryKey())) return;

        range = sightRange(client.options.getClampedViewDistance());
        Vec3d eye = player.getEyePos();
        towers.observe(client, tick, range);
        for (var entity : world.getEntities()) {
            // A nearby wing or neck must not reveal a more distant dragon position.
            if (!inRange(eye, entity.getPos(), range)) continue;
            if (entity instanceof EnderDragonEntity candidate) observeDragon(candidate);
            else if (entity instanceof EndCrystalEntity crystal && crystal.isAlive()) observeCrystal(crystal);
            else if (entity instanceof AreaEffectCloudEntity cloud && cloud.isAlive()) observeCloud(cloud);
        }
        hazards = breathMemory.areas();
        for (Breath area : hazards) {
            if (area.near(player.getPos()) && (danger == null
                    || player.squaredDistanceTo(area.center) < player.squaredDistanceTo(danger))) danger = area.center;
        }
        if (tick % 2 == 0) {
            for (int id : List.copyOf(crystalMemory.keySet())) confirmCrystalMissing(id);
        }
    }

    private void reset() {
        lastDragon = null;
        crystalMemory.clear();
        towers.clear();
        breathMemory.clear();
        hazards = List.of();
        crystalAttacks.clear();
        defeated = false;
    }

    private void observeDragon(EnderDragonEntity candidate) {
        var type = candidate.getPhaseManager().getCurrent().getType();
        boolean sitting = type == PhaseType.SITTING_SCANNING || type == PhaseType.SITTING_ATTACKING
                || type == PhaseType.SITTING_FLAMING;
        Vec3d visibleHead = sight(candidate.head.getBoundingBox(), null);
        Vec3d aim = sitting ? visibleHead : null;
        if (aim == null) {
            for (var part : candidate.getBodyParts()) {
                if (!part.name.equals("body") && !part.name.equals("neck")) continue;
                aim = sight(part.getBoundingBox(), null);
                if (aim != null) break;
            }
        }
        if (aim == null) aim = visibleHead;
        if (aim == null) return;
        dragon = candidate;
        head = visibleHead;
        dragonAim = aim;
        perched = sitting;
        boolean dying = candidate.ticksSinceDeath > 0 && candidate.getHealth() <= 0;
        if (dying) defeated = true;
        Seen prior = lastDragon != null && lastDragon.entityId == candidate.getId() ? lastDragon.seen : null;
        lastDragon = new DragonObservation(candidate.getId(), new Seen(candidate.getPos(), observedVelocity(prior, candidate.getPos(), tick), tick),
                visibleHead, candidate.getHealth(), candidate.getMaxHealth(), perched, type.toString(), dying);
    }

    static Vec3d observedVelocity(Seen prior, Vec3d position, int now) {
        if (prior == null || now - prior.tick != 1) return Vec3d.ZERO;
        Vec3d step = position.subtract(prior.position);
        if (step.lengthSquared() < .0001 || step.lengthSquared() > 16) return Vec3d.ZERO;
        return step.multiply(.7).add(prior.velocity.multiply(.3));
    }

    private void observeCrystal(EndCrystalEntity crystal) {
        boolean[] bars = { false };
        Vec3d aim = sight(crystal.getBoundingBox(), bars);
        if (aim == null) return;
        crystals.add(crystal);
        clearedCrystalMemory.remove(crystal.getId());
        crystalAims.put(crystal.getId(), aim);
        // A cage is identified only when a sight ray actually hits its bars.
        crystalMemory.put(crystal.getId(), new CrystalObservation(new Seen(crystal.getPos(), Vec3d.ZERO, tick), crystal.getBoundingBox(), bars[0]));
        while (crystalMemory.size() > 32) crystalMemory.remove(crystalMemory.keySet().iterator().next());
    }

    private void observeCloud(AreaEffectCloudEntity cloud) {
        if (cloud.getParticleType().getType() != ParticleTypes.DRAGON_BREATH || cloud.isWaiting()) return;
        Breath area = new Breath(cloud.getPos(), cloud.getRadius() + 1.5);
        boolean touching = cloud.getBoundingBox().intersects(player.getBoundingBox());
        if (!touching && sight(cloud.getBoundingBox(), null) == null) return;
        breathMemory.note(cloud.getId(), area, tick);
        JsonObject obj = new JsonObject();
        obj.add("position", vector(cloud.getPos()));
        obj.addProperty("radius", cloud.getRadius());
        clouds.add(obj);
    }

    private Vec3d sight(Box box, boolean[] bars) {
        Vec3d eye = player.getEyePos();
        return visiblePoint(eye, player.getRotationVec(1), box, range, point -> {
            var hit = world.raycast(new RaycastContext(eye, point, RaycastContext.ShapeType.COLLIDER,
                    RaycastContext.FluidHandling.NONE, player));
            if (hit.getType() == HitResult.Type.MISS) return true;
            if (bars != null && world.getBlockState(hit.getBlockPos()).isOf(Blocks.IRON_BARS)) bars[0] = true;
            return hit.getPos().squaredDistanceTo(eye) >= point.squaredDistanceTo(eye) - 0.01;
        });
    }

    static Vec3d visiblePoint(Vec3d eye, Vec3d look, Box box, double range, Predicate<Vec3d> clearRay) {
        Vec3d center = box.getCenter();
        double x = (box.maxX - box.minX) * .35, y = (box.maxY - box.minY) * .35,
                z = (box.maxZ - box.minZ) * .35;
        // From below a pillar, only the upper near corner may clear the rim.
        for (Vec3d point : List.of(center, center.add(x, 0, 0), center.add(-x, 0, 0),
                center.add(0, y, 0), center.add(0, -y, 0), center.add(0, 0, z), center.add(0, 0, -z),
                center.add(x, y, z), center.add(x, y, -z), center.add(-x, y, z), center.add(-x, y, -z))) {
            Vec3d delta = point.subtract(eye);
            double distance = delta.length();
            if (distance > range || distance > 5 && look.dotProduct(delta.multiply(1 / distance)) < .15) continue;
            if (clearRay.test(point)) return point;
        }
        return null;
    }

    EnderDragonEntity dragon() { return dragon; }
    Vec3d recentDragon() { return lastDragon == null ? null : lastDragon.seen.position; }
    boolean unsafe(Vec3d point) {
        for (Breath area : hazards) if (area.near(point)) return true;
        return false;
    }
    Iterable<Breath> hazards() { return hazards; }
    Vec3d head() { return head; }
    Vec3d dragonAim() { return dragonAim; }
    Vec3d dragonVelocity() { return dragon != null && lastDragon != null ? lastDragon.seen.velocity : Vec3d.ZERO; }
    boolean perched() { return perched; }
    List<EndCrystalEntity> crystals() { return List.copyOf(crystals); }
    List<TowerSight.Face> towerLandmarks() { return towers.landmarks(); }
    List<TowerSight.Face> towerFaces() { return towers.faces(); }
    List<BlockPos> cageBars() { return towers.bars(); }
    List<Vec3d> clearedCrystals() { return List.copyOf(clearedCrystalMemory.values()); }
    Vec3d recentCrystal() {
        CrystalObservation latest = null;
        for (var entry : crystalMemory.entrySet()) {
            if (crystalAttacks.containsKey(entry.getKey())) continue;
            var candidate = entry.getValue();
            if (latest == null || candidate.seen.tick > latest.seen.tick) latest = candidate;
        }
        return latest == null ? null : latest.bounds.getCenter();
    }
    Vec3d crystalAim(EndCrystalEntity crystal) { return crystalAims.get(crystal.getId()); }
    void crystalAttacked(int id) {
        if (crystalAims.containsKey(id)) crystalAttacks.put(id, tick);
    }
    boolean crystalGone(int id) {
        var attacked = crystalAttacks.get(id);
        if (attacked == null || tick <= attacked || tick - attacked > 200) return false;
        if (!clearedCrystalMemory.containsKey(id) && !confirmCrystalMissing(id)) return false;
        crystalAttacks.remove(id);
        return true;
    }

    /** A known crystal can disappear after a teammate's hit. This records the visible result, not a kill credit. */
    private boolean confirmCrystalMissing(int id) {
        var memory = crystalMemory.get(id);
        if (world == null || player == null || !player.isAlive() || memory == null
                || !memory.seen.fresh(tick, 200)
                || !inRange(player.getEyePos(), memory.seen.position, range)
                || world.getEntityById(id) != null || !world.isPosLoaded(BlockPos.ofFloored(memory.seen.position))) return false;
        if (sight(memory.bounds, null) == null) return false;
        crystalMemory.remove(id);
        clearedCrystalMemory.put(id, memory.seen.position);
        while (clearedCrystalMemory.size() > 16) clearedCrystalMemory.remove(clearedCrystalMemory.keySet().iterator().next());
        return true;
    }
    boolean caged(EndCrystalEntity crystal) {
        var observation = crystalMemory.get(crystal.getId());
        return observation != null && observation.caged;
    }
    Vec3d danger() { return danger; }
    boolean defeated() { return defeated; }

    JsonObject snapshot() {
        JsonObject root = new JsonObject();
        root.addProperty("sightRangeBlocks", range);
        root.addProperty("inEnd", world != null && World.END.equals(world.getRegistryKey()));
        root.addProperty("defeated", defeated);
        if (lastDragon != null) {
            JsonObject observation = new JsonObject();
            observation.add("position", vector(lastDragon.seen.position));
            observation.add("velocity", vector(lastDragon.seen.velocity));
            observation.addProperty("ageTicks", tick - lastDragon.seen.tick);
            observation.addProperty("visible", dragon != null);
            observation.addProperty("health", lastDragon.health);
            observation.addProperty("maxHealth", lastDragon.maxHealth);
            observation.addProperty("perched", lastDragon.perched);
            observation.addProperty("phase", lastDragon.phase);
            observation.addProperty("dying", lastDragon.dying);
            if (lastDragon.head != null) observation.add("head", vector(lastDragon.head));
            root.add("dragon", observation);
        }
        JsonArray observedCrystals = new JsonArray();
        for (var entry : crystalMemory.entrySet()) {
            var remembered = entry.getValue();
            JsonObject observation = new JsonObject();
            observation.add("position", vector(remembered.seen.position));
            observation.addProperty("ageTicks", tick - remembered.seen.tick);
            observation.addProperty("visible", crystalAims.containsKey(entry.getKey()));
            observation.addProperty("caged", remembered.caged);
            observedCrystals.add(observation);
        }
        root.add("crystals", observedCrystals);
        root.add("arenaStructures", towers.snapshot());
        JsonArray cleared = new JsonArray();
        for (Vec3d position : clearedCrystals()) cleared.add(vector(position));
        root.add("clearedCrystals", cleared);
        root.add("breathClouds", clouds.deepCopy());
        return root;
    }

    private static JsonArray vector(Vec3d value) {
        JsonArray result = new JsonArray();
        result.add(Math.round(value.x * 100) / 100.0);
        result.add(Math.round(value.y * 100) / 100.0);
        result.add(Math.round(value.z * 100) / 100.0);
        return result;
    }
}
