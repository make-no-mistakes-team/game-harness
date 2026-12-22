package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Objects;
import java.util.Set;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.LightType;

/**
 * Lightweight, structured per-run behavior tracer writing NDJSON to `<runDir>/behavior-trace.jsonl`.
 * Captures:
 *  - Every state transition (active task, status text, reflex, open GUI screen, cave mode, portal stage)
 *  - 1-second periodic heartbeats (pos, yaw/pitch, vitals, held item, nearby resource/entity counts)
 *  - Explicit discrete decision events (exploration heading changes & reasons, GUI craft session steps,
 *    opportunistic food grabs, cave break-ins, target picks/blacklists, task receipts)
 * Keys sampled after the motor commits are requests for the next input tick.
 * Pose, velocity and contact refer to the current tick.
 */
final class BehaviorTracer {
    private final long startWallMs;
    private BufferedWriter writer;
    private boolean failed;
    private long lastTick;
    private FootingGuard.Action lastGuard;
    private final MovementTrace movement = new MovementTrace();
    private final ContinuityWatch continuity = new ContinuityWatch();

    void checkContinuity(long tick, int life, int visit, WorkEffort effort, TaskRunner tasks, String ownerStatus,
                         boolean safety, boolean mining, boolean gui, boolean smelting, boolean landing) {
        if (writer == null || failed || effort == null) return;
        var evidence = continuity.inspect(System.nanoTime(), life, visit, effort, safety, ownerStatus,
            mining, gui, smelting, landing);
        if (evidence == null) return;
        var row = base("continuity", tick);
        for (var entry : evidence.entrySet()) row.add(entry.getKey(), entry.getValue());
        tasks.explainDispatch(row);
        writeLine(row, evidence.get("alertSeconds").getAsInt() >= 3);
    }

    // Last-seen transition state
    private String lastTaskKey = "";
    private String lastStatus = "";
    private String lastReflex = "";
    private String lastScreen = "";
    private String lastCaveMode = "";
    private String lastPortalStage = "";
    private long lastHeartbeatTick = -20;
    private int lastSlot = -1;
    private boolean lastSprintKey, lastSprinting, lastSneakKey, lastSneaking;
    private int lastWalk;
    private String lastPace;
    private boolean lastWet, lastContact, lastGround;

    BehaviorTracer(Path runDirectory, long startWallMs) {
        this.startWallMs = startWallMs;
        try {
            var channel = FileChannel.open(runDirectory.resolve("behavior-trace.jsonl"),
                Set.of(StandardOpenOption.WRITE, StandardOpenOption.CREATE_NEW),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            writer = new BufferedWriter(Channels.newWriter(channel, StandardCharsets.UTF_8));
        } catch (IOException | UnsupportedOperationException | SecurityException ignored) {
            writer = null;
        }
    }

    /** Record tick-level transitions (immediately) and 1-second heartbeats (every 20 ticks). */
    void sample(
        MinecraftClient client,
        ClientPlayerEntity player,
        Perception perception,
        TaskRunner tasks,
        SurvivalReflexes reflexes,
        CaveExplorer caves,
        PortalCaster portal,
        Locomotion locomotion,
        boolean reflexActive,
        int life,
        int visit,
        long tick
    ) {
        if (writer == null || failed || player == null) return;
        this.lastTick = tick;
        var guard = locomotion.guard();
        String pace = locomotion.pace();

        TaskRunner.Task active = tasks != null ? tasks.activeTask() : null;
        String taskKey = active == null ? "none"
            : active.kind().name().toLowerCase() + ":" + (active.target() == null ? "" : active.target()) + ":" + active.count();
        String status = (reflexes != null && reflexes.activeStatus() != null)
            ? reflexes.activeStatus()
            : (tasks != null ? tasks.statusText() : "");
        String reflex = reflexes != null && reflexes.activeStatus() != null ? reflexes.activeStatus() : "";
        String screen = client != null && client.currentScreen != null
            ? client.currentScreen.getClass().getSimpleName() : "none";
        String caveMode = caves != null ? caves.mode().wireName() : "none";
        String portalStage = portal != null ? portal.stage().name().toLowerCase() : "none";

        int slot = player.getInventory().selectedSlot;
        boolean sprintKey = client != null && client.options.sprintKey.isPressed();
        boolean sneakKey = client != null && client.options.sneakKey.isPressed();
        int walk = client == null ? 0
            : (client.options.forwardKey.isPressed() ? 1 : 0) | (client.options.backKey.isPressed() ? 2 : 0)
            | (client.options.leftKey.isPressed() ? 4 : 0) | (client.options.rightKey.isPressed() ? 8 : 0)
            | (client.options.jumpKey.isPressed() ? 16 : 0);
        boolean atSite = !"idle".equals(portalStage) && !"none".equals(portalStage);
        boolean contact = player.horizontalCollision, wet = player.isTouchingWater(), ground = player.isOnGround();
        boolean changed = slot != lastSlot || !Objects.equals(taskKey, lastTaskKey)
            || atSite && (walk != lastWalk || contact != lastContact || wet != lastWet || ground != lastGround
                || guard != lastGuard)
            || sprintKey != lastSprintKey || player.isSprinting() != lastSprinting
            || sneakKey != lastSneakKey || player.isSneaking() != lastSneaking
            || !Objects.equals(status, lastStatus)
            || !Objects.equals(reflex, lastReflex)
            || !Objects.equals(screen, lastScreen)
            || !Objects.equals(caveMode, lastCaveMode)
            || !Objects.equals(portalStage, lastPortalStage);
        boolean heartbeat = (tick - lastHeartbeatTick) >= 20;

        boolean stride = !Objects.equals(pace, lastPace) || walk != lastWalk || contact != lastContact
            || wet != lastWet || ground != lastGround || guard != lastGuard;
        var previous = movement.observe(tick, life, visit, player.getPos(), locomotion, reflexActive,
            walk | (sprintKey ? 32 : 0) | (sneakKey ? 64 : 0));
        if (!changed && !heartbeat && !stride && previous == null) return;

        lastTaskKey = taskKey;
        lastSlot = slot;
        lastSprintKey = sprintKey;
        lastWalk = walk;
        lastPace = pace;
        lastGuard = guard;
        lastGround = ground;
        lastWet = wet;
        lastContact = contact;
        lastSprinting = player.isSprinting();
        lastSneakKey = sneakKey;
        lastSneaking = player.isSneaking();
        lastStatus = status;
        lastReflex = reflex;
        lastScreen = screen;
        lastCaveMode = caveMode;
        lastPortalStage = portalStage;
        if (heartbeat) lastHeartbeatTick = tick;

        JsonObject obj = base(changed ? "transition" : heartbeat ? "heartbeat" : "stride", tick);
        if (previous != null) obj.add("previousStride", previous);
        if (pace != null) obj.addProperty("pace", pace);
        if (!changed && !heartbeat) {
            // Preserve key edges and the effective cost of stopping at a
            // local waypoint without duplicating a full state on every turn.
            obj.addProperty("keys", walk);
            obj.addProperty("ground", ground);
            if (contact) obj.addProperty("collision", true);
            if (wet) obj.addProperty("wet", true);
            if (guard != null && guard != FootingGuard.Action.FREE) obj.addProperty("footing", guard.name());
            writeLine(obj, false);
            return;
        }
        JsonArray pos = new JsonArray();
        pos.add(Math.round(player.getX() * 10.0) / 10.0);
        pos.add(Math.round(player.getY() * 10.0) / 10.0);
        pos.add(Math.round(player.getZ() * 10.0) / 10.0);
        obj.add("pos", pos);
        var feet = player.getBlockPos();
        obj.addProperty("skyLight", player.getWorld().getLightLevel(LightType.SKY, feet));
        obj.addProperty("blockLight", player.getWorld().getLightLevel(LightType.BLOCK, feet));
        obj.addProperty("yaw", Math.round(player.getYaw()));
        obj.addProperty("pitch", Math.round(player.getPitch()));
        obj.addProperty("hp", Math.round(player.getHealth() * 10.0) / 10.0);
        obj.addProperty("food", player.getHungerManager().getFoodLevel());
        ItemStack held = player.getMainHandStack();
        obj.addProperty("slot", slot);
        obj.addProperty("sprintKey", sprintKey);
        obj.addProperty("sprinting", lastSprinting);
        obj.addProperty("sneakKey", lastSneakKey);
        obj.addProperty("sneaking", lastSneaking);
        obj.addProperty("forward", (walk & 1) - ((walk >> 1) & 1));
        obj.addProperty("right", ((walk >> 3) & 1) - ((walk >> 2) & 1));
        obj.addProperty("jumpKey", (walk & 16) != 0);
        obj.addProperty("ground", ground);
        obj.addProperty("wet", wet);
        obj.addProperty("collision", contact);
        if (guard != null && guard != FootingGuard.Action.FREE) obj.addProperty("footing", guard.name());
        obj.addProperty("eyeHeight", Math.round(player.getEyeHeight(player.getPose()) * 1_000.0) / 1_000.0);
        obj.addProperty("air", player.getAir());
        obj.addProperty("armor", player.getArmor());
        obj.addProperty("held", held.isEmpty() ? "empty" : Registries.ITEM.getId(held.getItem()).getPath());
        obj.addProperty("task", taskKey);
        obj.addProperty("status", status);
        if (!reflex.isEmpty()) obj.addProperty("reflex", reflex);
        obj.addProperty("screen", screen);
        obj.addProperty("caveMode", caveMode);
        if (atSite) {
            obj.addProperty("portalStage", portalStage);
            JsonArray velocity = new JsonArray();
            var v = player.getVelocity();
            velocity.add(Math.round(v.x * 1000) / 1000.);
            velocity.add(Math.round(v.y * 1000) / 1000.);
            velocity.add(Math.round(v.z * 1000) / 1000.);
            obj.add("velocity", velocity);
        }
        if (perception != null) {
            obj.addProperty("logs", perception.observedLogs().size());
            obj.addProperty("stone", perception.observedStone().size());
            obj.addProperty("lava", perception.observedLava().size());
            if (heartbeat && !perception.observedLava().isEmpty()) {
                recordBank(obj, perception, player.getBlockPos());
                if (caves != null) obj.addProperty("lavaSurvey", caves.lava.summary());
            }
            obj.addProperty("water", perception.observedWater().size());
            obj.addProperty("caveLights", perception.observedCaveLights().size());
            obj.addProperty("animals", perception.visibleFoodAnimals().size());
            obj.addProperty("hostiles", perception.visibleHostiles().size());
        }
        writeLine(obj, heartbeat);
    }

    // The total includes waterfalls. Record the closest still cell and
    // what was actually observed above it, without probing the world.
    static void recordBank(JsonObject out, Perception sight, BlockPos feet) {
        BlockPos first = null;
        double nearest = Double.POSITIVE_INFINITY;
        int sources = 0;
        for (var point : sight.observedLava()) {
            double distance = point.getSquaredDistance(feet);
            if (distance > 32 * 32 || !LavaSurvey.source(sight, point)) continue;
            sources++;
            if (distance < nearest) {
                nearest = distance;
                first = point;
            }
        }
        out.addProperty("nearbySources", sources);
        if (first == null) return;
        out.addProperty("nearestSource", first.toShortString());
        var top = sight.getObserved(first.up());
        out.addProperty("aboveSource", top == null ? "unknown" : Registries.BLOCK.getId(top.getBlock()).getPath());
    }

    /** Emit a structured decision event (e.g. heading_change, gui_craft, task_finish, opportunistic_food). */
    void event(String kind, JsonObject fields) {
        if (writer == null || failed) return;
        JsonObject obj = base(kind, lastTick);
        if (fields != null) {
            for (var entry : fields.entrySet()) {
                obj.add(entry.getKey(), entry.getValue());
            }
        }
        writeLine(obj, false);
    }

    void event(String kind, String k1, Object v1) {
        if (writer == null || failed) return;
        JsonObject f = new JsonObject();
        putField(f, k1, v1);
        event(kind, f);
    }

    void event(String kind, String k1, Object v1, String k2, Object v2) {
        if (writer == null || failed) return;
        JsonObject f = new JsonObject();
        putField(f, k1, v1);
        putField(f, k2, v2);
        event(kind, f);
    }

    void event(String kind, String k1, Object v1, String k2, Object v2, String k3, Object v3) {
        if (writer == null || failed) return;
        JsonObject f = new JsonObject();
        putField(f, k1, v1);
        putField(f, k2, v2);
        putField(f, k3, v3);
        event(kind, f);
    }

    void event(String kind, String k1, Object v1, String k2, Object v2, String k3, Object v3, String k4, Object v4) {
        if (writer == null || failed) return;
        JsonObject f = new JsonObject();
        putField(f, k1, v1);
        putField(f, k2, v2);
        putField(f, k3, v3);
        putField(f, k4, v4);
        event(kind, f);
    }

    // Key bits 0..4 follow the existing stride field, 5 and 6 are sprint
    // and sneak. A displacement is the next observed result, not a claim
    // that the keys caused it (coast, damage and collisions still matter).
    static final class MovementTrace {
        private record Sample(long tick, int life, int visit, Vec3d pos, Locomotion.Mode mode, boolean reflex,
                              int requested, int pressed, int replacements, FootingGuard.Action guard) {}
        private Sample last;

        JsonObject observe(long tick, int life, int visit, Vec3d pos, Locomotion movement, boolean reflex, int pressed) {
            var before = last;
            var request = movement.request();
            int requested = request.keys().mask();
            last = new Sample(tick, life, visit, pos, request.mode(), reflex, requested, pressed,
                movement.replacements(), movement.guard());
            if (before == null || before.tick + 1 != tick || before.life != life || before.visit != visit) return null;
            // Releasing the keys in flight is still part of the jump. Keep
            // zero-input displacement, and round endpoints so the per-tick
            // readings sum to the measured change across the whole trip.
            long dx = Math.round(pos.x * 1000) - Math.round(before.pos.x * 1000);
            long dy = Math.round(pos.y * 1000) - Math.round(before.pos.y * 1000);
            long dz = Math.round(pos.z * 1000) - Math.round(before.pos.z * 1000);
            if ((before.pressed | before.requested | before.replacements) == 0
                    && dx == 0 && dy == 0 && dz == 0) return null;
            var result = new JsonObject();
            result.addProperty("tick", before.tick);
            result.addProperty("mode", before.mode.name());
            if (before.reflex) result.addProperty("reflex", true);
            result.addProperty("requested", before.requested);
            result.addProperty("pressed", before.pressed);
            if (before.replacements > 0) result.addProperty("replaced", before.replacements);
            if (before.guard != null && before.guard != FootingGuard.Action.FREE)
                result.addProperty("guard", before.guard.name());
            var delta = new JsonArray();
            delta.add(dx);
            delta.add(dy);
            delta.add(dz);
            result.add("deltaMm", delta);
            return result;
        }
    }

    private static void putField(JsonObject obj, String k, Object v) {
        if (v == null) return;
        if (v instanceof Number n) obj.addProperty(k, n);
        else if (v instanceof Boolean b) obj.addProperty(k, b);
        else obj.addProperty(k, v.toString());
    }

    private JsonObject base(String kind, long tick) {
        JsonObject obj = new JsonObject();
        obj.addProperty("t", kind);
        obj.addProperty("tick", tick);
        obj.addProperty("wallMs", Math.max(0L, System.currentTimeMillis() - startWallMs));
        return obj;
    }

    private void writeLine(JsonObject obj, boolean flush) {
        if (writer == null || failed) return;
        String line = obj.toString() + "\n";
        try {
            writer.write(line);
            if (flush) writer.flush();
        } catch (IOException ignored) {
            failed = true;
        }
    }

    void close() {
        if (writer == null) return;
        // An absent footer denotes an interrupted trace, even if the
        // final state transition was long before the world closed.
        if (!failed) writeLine(base("trace_end", lastTick), false);
        try {
            writer.close();
        } catch (IOException ignored) {}
        writer = null;
    }
}
