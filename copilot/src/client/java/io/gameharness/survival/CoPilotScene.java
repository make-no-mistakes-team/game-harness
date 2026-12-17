package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** A bounded scene of witnessed places. Routes are advice, never keyboard commands. */
final class CoPilotScene {
    record Landmark(String id, String kind, BlockPos pos, Vec3d point, boolean visible,
                    boolean reachable, double distance, double bearing, Vec3d approach,
                    String source, int ageTicks, double height, List<String> risks) {}
    private static final int MEMORY_TICKS = 2400;
    private static final int MAX_PLACES = 96;
    private final MinecraftClient client;
    private final Perception sight;
    private final Pathfinder pathfinder = new Pathfinder();
    private CaveExplorer caves = new CaveExplorer();
    private final Map<String, Place> memory = new LinkedHashMap<>();
    private final Map<String, Integer> entitiesByRef = new HashMap<>();
    private final Map<String, Integer> rejected = new HashMap<>();
    private final Map<String, Integer> inspections = new HashMap<>();
    private final int[] viewedAt = new int[12];
    private final Vec3d[] viewedFrom = new Vec3d[12];
    private List<Landmark> landmarks = List.of();
    private JsonObject snapshot = empty();
    private Object world;
    private String dimension, preferredRoute;
    private int sequence, tick, nextUpdate, nextRoute;

    private static final class Place {
        final String id, kind, key;
        BlockPos pos, routedFrom;
        Vec3d point, approach;
        String source;
        int seen = -1, refreshed, routed = -1000;
        boolean visible, reachable;
        List<String> risks = List.of();
        Place(String id, String key, String kind, BlockPos pos, Vec3d point, String source, int tick) {
            this.id = id; this.key = key; this.kind = kind; this.pos = pos.toImmutable();
            this.point = point; this.source = source; refreshed = tick;
        }
    }

    CoPilotScene(MinecraftClient client, Perception sight) { this.client = client; this.sight = sight; }
    List<Landmark> landmarks() { return landmarks; }
    Landmark find(String id) { return landmarks.stream().filter(p -> p.id().equals(id)).findFirst().orElse(null); }
    int entityId(String ref) {
        return find(ref) == null ? -2 : entitiesByRef.getOrDefault(ref, -2);
    }
    void refresh() { nextUpdate = 0; }
    void preferRoute(String id) { preferredRoute = id; }
    void markInspected(String id, int now) { inspections.put(id, now); }
    boolean inspected(String ref, int now) {
        Integer at = inspections.get(ref);
        return at != null && now - at <= 200;
    }

    JsonObject snapshot() { return snapshot.deepCopy(); }

    void reject(String id, int now) {
        rejected.put(id, now + 1200);
        nextUpdate = 0;
    }

    void reset() {
        memory.clear(); rejected.clear(); inspections.clear(); entitiesByRef.clear(); landmarks = List.of(); snapshot = empty();
        java.util.Arrays.fill(viewedFrom, null);
        caves = new CaveExplorer(); world = null; dimension = null;
        preferredRoute = null;
        nextUpdate = nextRoute = 0;
        // Never reuse an ID from an invalidated scene in a late model response.
    }

    private static JsonObject empty() {
        var out = new JsonObject(); out.add("landmarks", new JsonArray()); return out;
    }

    void update(int now) {
        if (client.player == null || client.world == null) { if (world != null) reset(); return; }
        String current = client.world.getRegistryKey().getValue().toString();
        if (world != client.world || !current.equals(dimension)) {
            reset(); world = client.world; dimension = current;
        }
        tick = now;
        var player = client.player;
        int sector = sector(player.getYaw());
        viewedAt[sector] = now;
        viewedFrom[sector] = player.getPos();
        if (now < nextUpdate) return;
        nextUpdate = now + 10;
        rejected.values().removeIf(until -> until <= now);
        inspections.values().removeIf(at -> now - at > 200);
        memory.values().removeIf(p -> now - p.refreshed > MEMORY_TICKS ||
            p.pos.getSquaredDistance(player.getBlockPos()) > 96 * 96 ||
            (p.key.startsWith("entity:") || p.source.equals("viewpoint") && !inspected(p.id, now)) && now - p.refreshed > 40 ||
            p.key.startsWith("block:") && changed(p));
        for (Place p : memory.values()) { p.visible = p.reachable = false; }

        blocks(sight.observedLogs()); blocks(sight.observedStone()); blocks(sight.observedCoal());
        blocks(sight.observedIron()); blocks(sight.observedDiamond()); blocks(sight.observedGold());
        blocks(sight.observedTables()); blocks(sight.observedFurnaces()); blocks(sight.observedContainers());
        blocks(sight.observedForage()); blocks(sight.observedWater()); blocks(sight.observedLava());
        blocks(sight.observedGravel());
        blocks(sight.findNearestObservedBlocks(state -> state.isIn(BlockTags.DIRT), player.getBlockPos(), 16, 24, null));
        // Preserve individual faces near the captain. A cluster representative cannot authorize a cut.
        for (var dir : net.minecraft.util.math.Direction.Type.HORIZONTAL) {
            var adjacent = player.getBlockPos().offset(dir);
            for (int dy = -1; dy <= 1; dy++) {
                BlockPos pos = adjacent.up(dy);
                if (CoPilotBlocks.naturalObstacle(sight.getObserved(pos))) block(pos, Vec3d.ofCenter(pos));
            }
        }
        crosshair();
        entitiesByRef.clear();
        entities(sight.visibleDrops(), "drop");
        entities(sight.visibleHostiles(), "threat");
        entities(sight.visibleFoodAnimals(), "animal");
        int sky = client.world.getLightLevel(net.minecraft.world.LightType.SKY, player.getBlockPos());
        caves.recordPlayerPosition(player.getBlockPos(), sky, now);
        caves.ingestObservations(sight.observedCaveSights(), player.getBlockPos(), sky, now);
        var cave = caves.pickBestSurfaceEntrance(player.getBlockPos());
        if (cave != null) {
            var p = remember("cave:" + cave.pos.asLong(), "cave", cave.pos, Vec3d.ofCenter(cave.pos), "remembered");
            p.seen = Math.max(p.seen, cave.discoveredTick);
            p.visible = inView(p.point) && clearRay(p.point, null);
            if (p.visible) p.seen = now;
            p.risks = cave.ravineLike ? List.of("ravine", "unverified_descent") : List.of("unverified_entrance");
        }
        viewpoints();
        while (memory.size() > MAX_PLACES) {
            Place leastUseful = memory.values().stream().max(Comparator.comparingDouble(p ->
                priority(p.kind, p.visible, p.seen < 0 ? -1 : now - p.seen,
                    player.getPos().distanceTo(p.point), p.source, p.risks))).orElseThrow();
            memory.remove(leastUseful.key);
        }
        for (Place p : memory.values()) {
            var risks = new java.util.ArrayList<>(p.risks);
            risks.remove("lava_on_direct_approach");
            if (!p.kind.equals("lava") && sight.observedLava().stream().anyMatch(lava ->
                    corridorHazard(player.getPos(), Vec3d.ofBottomCenter(p.pos), Vec3d.ofCenter(lava))))
                risks.add("lava_on_direct_approach");
            p.risks = List.copyOf(risks);
        }
        List<Place> candidates = memory.values().stream().filter(p -> !rejected.containsKey(p.id)).toList();
        if (now >= nextRoute && !candidates.isEmpty()) {
            nextRoute = now + 20;
            List<Place> routes = candidates.stream().sorted(Comparator.comparingDouble(p ->
                p.id.equals(preferredRoute) ? -1 : Math.sqrt(p.pos.getSquaredDistance(player.getBlockPos()))
                    + (p.source.equals("viewpoint") ? 12 : 0)))
                .toList();
            for (Place p : routes) {
                if (p.kind.startsWith("threat:") || p.kind.startsWith("animal:") || p.kind.equals("lava") ||
                        inspected(p.id, now) || p.reachable ||
                        player.getBlockPos().equals(p.routedFrom) && tick - p.routed < (p.approach == null ? 160 : 60) ||
                        p.pos.getSquaredDistance(player.getBlockPos()) > 48 * 48) continue;
                route(p);
                break;
            }
        }
        preferredRoute = null;
        var eye = player.getEyePos();
        landmarks = candidates.stream().map(p -> new Landmark(p.id, p.kind, p.pos, p.point, p.visible, p.reachable,
            eye.distanceTo(p.point), relativeBearing(player.getYaw(), eye, p.point),
            now - p.routed <= 80 && p.approach != null && player.getBlockPos().equals(p.routedFrom)
                && walkable(BlockPos.ofFloored(p.approach)) ? p.approach : null,
            p.visible ? "visible" : p.source.equals("visible") ? "remembered" : p.source,
            p.seen < 0 ? -1 : now - p.seen, p.point.y - eye.y, p.risks))
            .sorted(Comparator.comparingDouble(CoPilotScene::priority)).toList();
        buildSnapshot(sky);
    }

    private Place remember(String key, String kind, BlockPos pos, Vec3d point, String source) {
        Place p = memory.get(key);
        if (p == null) { p = new Place("l" + ++sequence, key, kind, pos, point, source, tick); memory.put(key, p); }
        p.pos = pos.toImmutable(); p.point = point; p.refreshed = tick;
        return p;
    }

    private boolean changed(Place p) {
        BlockState observed = sight.getObserved(p.pos);
        return observed != null && !Registries.BLOCK.getId(observed.getBlock()).getPath().equals(p.kind);
    }

    private void blocks(Collection<BlockPos> positions) {
        var player = client.player;
        var chosen = new java.util.ArrayList<BlockPos>();
        // Nearby clusters in different directions are more useful than three cells in one trunk.
        for (BlockPos pos : positions.stream().filter(p -> p.getSquaredDistance(player.getBlockPos()) <= 64 * 64)
                .sorted(Comparator.comparingDouble(p -> p.getSquaredDistance(player.getBlockPos()))).toList()) {
            double bearing = relativeBearing(player.getYaw(), player.getEyePos(), Vec3d.ofCenter(pos));
            if (chosen.stream().anyMatch(other -> other.getSquaredDistance(pos) < 16 ||
                Math.abs(MathHelper.wrapDegrees(relativeBearing(player.getYaw(), player.getEyePos(), Vec3d.ofCenter(other)) - bearing)) < 22)) continue;
            if (block(pos, Vec3d.ofCenter(pos)) != null) chosen.add(pos);
            if (chosen.size() == 3) break;
        }
    }

    private Place block(BlockPos pos, Vec3d point) {
        var player = client.player;
        BlockState state = sight.getObserved(pos);
        if (state == null || state.isAir()) return null;
        String kind = Registries.BLOCK.getId(state.getBlock()).getPath();
        Place p = remember("block:" + pos.asLong(), kind, pos, point, "remembered");
        p.visible = inView(point) && clearRay(point, pos);
        if (p.visible) { p.seen = tick; p.source = "visible"; }
        else if (p.seen < 0 && Math.abs(pos.getX() - player.getBlockX()) <= 1 &&
                Math.abs(pos.getZ() - player.getBlockZ()) <= 1 && pos.getY() >= player.getBlockY() - 1 &&
                pos.getY() <= player.getBlockY() + 2) p.source = "contact";
        p.reachable = p.visible && player.getEyePos().distanceTo(point) <= player.getBlockInteractionRange();
        p.risks = state.getFluidState().isEmpty() ? List.of() :
            state.getFluidState().isIn(net.minecraft.registry.tag.FluidTags.LAVA) ? List.of("lava") : List.of("water");
        if (pos.equals(player.getBlockPos().down())) p.risks = List.of("supporting_player");
        return p;
    }

    private void crosshair() {
        if (!(client.crosshairTarget instanceof net.minecraft.util.hit.BlockHitResult hit) ||
                hit.getType() != HitResult.Type.BLOCK) return;
        Place p = block(hit.getBlockPos(), hit.getPos());
        if (p == null) return;
        // This is the actual camera hit. Contact-only memory never gets this provenance.
        p.visible = true; p.seen = tick; p.source = "visible";
        p.reachable = client.player.getEyePos().distanceTo(hit.getPos()) <= client.player.getBlockInteractionRange();
    }

    private void entities(Collection<? extends Entity> entities, String category) {
        entities.stream().limit(5).forEach(e -> {
            if (!e.isAlive() || e.isRemoved()) return;
            String item = e instanceof ItemEntity drop ? Registries.ITEM.getId(drop.getStack().getItem()).getPath()
                : Registries.ENTITY_TYPE.getId(e.getType()).getPath();
            Place p = remember("entity:" + e.getId(), category + ":" + item, e.getBlockPos(),
                e.getBoundingBox().getCenter(), "visible");
            entitiesByRef.put(p.id, e.getId());
            p.visible = true; p.seen = tick;
            p.reachable = client.player.getEyePos().distanceTo(p.point) <= client.player.getEntityInteractionRange();
            p.risks = category.equals("threat") ? List.of("hostile") : List.of();
        });
    }

    private boolean inView(Vec3d point) {
        Vec3d delta = point.subtract(client.player.getEyePos());
        return delta.lengthSquared() < .01 || client.player.getRotationVec(1).dotProduct(delta.normalize()) > .55;
    }

    private boolean clearRay(Vec3d point, BlockPos expected) {
        var player = client.player;
        var hit = client.world.raycast(new RaycastContext(player.getEyePos(), point,
            RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.ANY, player));
        return expected == null ? hit.getType() == HitResult.Type.MISS :
            hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(expected);
    }

    private boolean walkable(BlockPos pos) {
        BlockState feet = sight.getObserved(pos), head = sight.getObserved(pos.up()), floor = sight.getObserved(pos.down());
        return feet != null && head != null && feet.getFluidState().isEmpty() && head.getFluidState().isEmpty() &&
            Perception.isPassable(feet) && Perception.isPassable(head) && Perception.isSolidSupport(floor);
    }

    private void route(Place p) {
        var player = client.player;
        p.approach = null; p.routed = tick; p.routedFrom = player.getBlockPos().toImmutable();
        var opts = new Pathfinder.Options(false, false, false, false, false, true, 1, 0);
        var goal = p.source.equals("viewpoint") ? Pathfinder.Goal.near(p.pos, .7) : Pathfinder.Goal.interactReach(p.pos, 3.2);
        var plan = pathfinder.search(sight, player, player.getBlockPos(), goal, opts);
        for (Pathfinder.Step step : plan.steps()) {
            if (!safeStep(step) || !walkable(step.to())) break;
            p.approach = Vec3d.ofBottomCenter(step.to());
            break; // show only the next supported step, not an uncertain destination
        }
    }

    static boolean safeStep(Pathfinder.Step step) {
        if (!step.toBreak().isEmpty() || !step.toPlace().isEmpty()) return false;
        return switch (step.kind()) {
            case WALK, DIAGONAL, STEP_UP -> Math.abs(step.to().getY() - step.from().getY()) <= 1;
            case DROP -> step.from().getY() - step.to().getY() == 1;
            default -> false;
        };
    }

    private void viewpoints() {
        var player = client.player;
        for (Place p : memory.values()) {
            if (!p.kind.equals("viewpoint") || inspected(p.id, tick)) continue;
            Vec3d delta = p.point.subtract(player.getEyePos());
            if (delta.lengthSquared() > .1 && player.getRotationVec(1).dotProduct(delta.normalize()) > .95) {
                inspections.put(p.id, tick);
                p.risks = List.of("already_inspected");
                p.seen = tick;
            }
        }
        for (int sector = 0; sector < 12; sector++) {
            String key = "view:" + (player.getBlockX() >> 3) + ":" + (player.getBlockZ() >> 3) + ":" + sector;
            if (viewedFrom[sector] != null && viewedFrom[sector].squaredDistanceTo(player.getPos()) < 36 && tick - viewedAt[sector] < 600) {
                Place previous = memory.get(key);
                if (previous != null && !inspected(previous.id, tick)) {
                    inspections.put(previous.id, tick);
                    previous.risks = List.of("already_inspected");
                    previous.seen = tick;
                }
                continue;
            }
            double yaw = sector * 30.0;
            double x = -Math.sin(Math.toRadians(yaw)), z = Math.cos(Math.toRadians(yaw));
            BlockPos stand = player.getBlockPos();
            // A vantage may be suggested only when the supporting ground was already observed.
            for (int distance : new int[]{3, 6, 9}) {
                BlockPos candidate = BlockPos.ofFloored(player.getX() + x * distance, player.getY(), player.getZ() + z * distance);
                if (walkable(candidate)) { stand = candidate; break; }
            }
            Vec3d point = Vec3d.ofBottomCenter(stand).add(x * 12, 1.3, z * 12);
            Place p = remember(key, "viewpoint", stand, point, "viewpoint");
            p.visible = false; p.reachable = false; p.risks = List.of("unexamined_direction");
        }
    }

    /** Select a compact scene without letting nearby dirt bury a previously used workstation. */
    static List<Landmark> select(List<Landmark> values, int limit) {
        var selected = new java.util.ArrayList<Landmark>();
        var clusters = new java.util.HashMap<String, Integer>();
        for (Landmark p : values.stream().sorted(Comparator.comparingDouble(CoPilotScene::priority)).toList()) {
            String group = p.kind + ":" + (p.pos.getX() >> 3) + ":" + (p.pos.getY() >> 2) + ":" + (p.pos.getZ() >> 3);
            int allowance = p.reachable || p.kind.startsWith("threat:") || p.kind.startsWith("drop:") ? 3 : 1;
            if (clusters.getOrDefault(group, 0) >= allowance) continue;
            clusters.merge(group, 1, Integer::sum);
            selected.add(p);
            if (selected.size() == limit) break;
        }
        return List.copyOf(selected);
    }

    private static double priority(Landmark p) {
        return priority(p.kind, p.visible, p.ageTicks, p.distance, p.source, p.risks);
    }

    private static double priority(String kind, boolean visible, int age, double distance, String source, List<String> risks) {
        double rank = switch (kind) {
            case "crafting_table", "furnace", "chest", "barrel", "cave" -> 5;
            case "lava", "water" -> 10;
            case "viewpoint" -> risks.contains("already_inspected") ? 95 : 65;
            case "dirt", "grass_block", "podzol", "coarse_dirt", "rooted_dirt", "sand", "gravel" -> 70;
            default -> kind.startsWith("threat:") ? 0 : kind.startsWith("drop:") ? 12 :
                kind.contains("ore") || kind.endsWith("_log") || kind.endsWith("_stem") ? 20 :
                kind.equals("stone") || kind.equals("deepslate") || kind.equals("blackstone") ? 25 : 45;
        };
        return rank + Math.min(distance, 96) * .12 + (visible ? -7 : 4) + (age < 0 ? 2 : Math.min(age / 1200., 4));
    }

    /** Test the direct approach corridor only. This never claims a safe path around the hazard. */
    static boolean corridorHazard(Vec3d from, Vec3d to, Vec3d hazard) {
        Vec3d delta = to.subtract(from);
        double length = delta.horizontalLengthSquared();
        if (length < .1) return false;
        double along = ((hazard.x - from.x) * delta.x + (hazard.z - from.z) * delta.z) / length;
        if (along < 0 || along > 1) return false;
        Vec3d onRoute = from.add(delta.multiply(along));
        return Math.abs(hazard.y - onRoute.y) < 3 &&
            Math.hypot(hazard.x - onRoute.x, hazard.z - onRoute.z) < 1.8;
    }

    static int sector(float yaw) { return Math.floorMod(Math.round(yaw / 30), 12); }
    static double relativeBearing(float yaw, Vec3d eye, Vec3d point) {
        Vec3d delta = point.subtract(eye);
        if (delta.horizontalLengthSquared() < .0001) return 0;
        return MathHelper.wrapDegrees(Math.toDegrees(Math.atan2(-delta.x, delta.z)) - yaw);
    }

    private static JsonArray vector(Vec3d p) {
        var out = new JsonArray(); out.add(p.x); out.add(p.y); out.add(p.z); return out;
    }

    private void buildSnapshot(int sky) {
        var out = empty();
        out.add("feet", vector(client.player.getPos()));
        out.addProperty("yaw", client.player.getYaw());
        out.addProperty("pitch", client.player.getPitch());
        out.addProperty("tick", tick); out.addProperty("dimension", dimension);
        out.addProperty("bearingConvention", "degrees relative to view; positive right");
        var array = out.getAsJsonArray("landmarks");
        for (Landmark p : select(landmarks, 40)) {
            var item = new JsonObject();
            item.addProperty("id", p.id()); item.addProperty("kind", p.kind());
            item.add("position", vector(Vec3d.ofCenter(p.pos()))); item.add("point", vector(p.point()));
            item.addProperty("visible", p.visible()); item.addProperty("reachable", p.reachable());
            item.addProperty("distance", p.distance()); item.addProperty("bearing", p.bearing());
            item.addProperty("height", p.height()); item.addProperty("source", p.source());
            item.addProperty("inspected", inspected(p.id(), tick));
            if (p.visible && p.reachable && !p.kind.contains(":") && p.risks.isEmpty()
                    && CoPilotBlocks.naturalObstacle(sight.getObserved(p.pos)))
                item.addProperty("clearable", true);
            if (p.ageTicks() < 0) item.add("ageTicks", JsonNull.INSTANCE); else item.addProperty("ageTicks", p.ageTicks());
            item.add("approach", p.approach() == null ? JsonNull.INSTANCE : vector(p.approach()));
            var risks = new JsonArray(); p.risks().forEach(risks::add); item.add("risks", risks);
            array.add(item);
        }
        var env = sight.buildSpatialSummary(client.player, client.world);
        var feet = client.player.getBlockPos();
        client.world.getBiome(feet).getKey().ifPresent(key -> env.addProperty("biome", key.getValue().getPath()));
        env.addProperty("skyLight", sky);
        env.addProperty("timeOfDay", client.world.getTimeOfDay() % 24000L);
        env.addProperty("unexploredCaves", caves.countUnexploredEntrances());
        out.add("environment", env);
        var hazards = new JsonArray();
        sight.observedLava().stream().sorted(Comparator.comparingDouble(pos -> pos.getSquaredDistance(feet))).limit(6).forEach(pos -> {
            var value = new JsonObject();
            Vec3d point = Vec3d.ofCenter(pos);
            value.addProperty("kind", "lava");
            value.addProperty("bearing", relativeBearing(client.player.getYaw(), client.player.getEyePos(), point));
            value.addProperty("distance", client.player.getEyePos().distanceTo(point));
            value.addProperty("height", point.y - client.player.getEyeY());
            value.addProperty("source", inView(point) && clearRay(point, pos) ? "visible" : "remembered");
            hazards.add(value);
        });
        out.add("directionalHazards", hazards);
        var sounds = new JsonArray();
        for (var cue : sight.recentAudioCues(tick)) {
            var value = new JsonObject(); value.addProperty("kind", cue.category());
            value.addProperty("bearing", MathHelper.wrapDegrees(Math.toDegrees(cue.bearingRad()) - 90 - client.player.getYaw()));
            value.addProperty("proximity", cue.proximity()); value.addProperty("ageTicks", tick - cue.tick());
            sounds.add(value);
        }
        out.add("sounds", sounds); snapshot = out;
    }
}
