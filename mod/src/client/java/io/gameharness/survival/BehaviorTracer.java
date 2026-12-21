package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Objects;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;

/**
 * Lightweight, structured per-run behavior tracer writing NDJSON to `<runDir>/behavior-trace.jsonl`.
 * Captures:
 *  - Every state transition (active task, status text, reflex, open GUI screen, cave mode, portal stage)
 *  - 1-second periodic heartbeats (pos, yaw/pitch, vitals, held item, nearby resource/entity counts)
 *  - Explicit discrete decision events (exploration heading changes & reasons, GUI craft session steps,
 *    opportunistic food grabs, cave break-ins, target picks/blacklists, task receipts)
 * Makes post-run root-cause analysis from any video timestamp exact to the single tick.
 */
final class BehaviorTracer {
    private static final long MAX_BYTES = 32L * 1024L * 1024L; // 32 MB hard cap

    private final Path file;
    private final long startWallMs;
    private BufferedWriter writer;
    private long bytesWritten;
    private boolean capped;
    private long lastTick;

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
    private String lastArenaStatus = "";
    private long lastArenaHeartbeat = -20, arenaDetailUntil = -1;
    private boolean lastArenaDanger, lastArenaRetreat;

    BehaviorTracer(Path runDirectory, long startWallMs) {
        this.file = runDirectory.resolve("behavior-trace.jsonl");
        this.startWallMs = startWallMs;
        try {
            boolean existed = Files.exists(file);
            this.writer = Files.newBufferedWriter(
                file, StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (!existed) {
                try {
                    Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
                } catch (UnsupportedOperationException | IOException ignored) {}
            }
        } catch (IOException ignored) {
            this.writer = null;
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
        long tick
    ) {
        if (writer == null || capped || player == null) return;
        this.lastTick = tick;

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
        boolean changed = slot != lastSlot || !Objects.equals(taskKey, lastTaskKey)
            || sprintKey != lastSprintKey || player.isSprinting() != lastSprinting
            || sneakKey != lastSneakKey || player.isSneaking() != lastSneaking
            || !Objects.equals(status, lastStatus)
            || !Objects.equals(reflex, lastReflex)
            || !Objects.equals(screen, lastScreen)
            || !Objects.equals(caveMode, lastCaveMode)
            || !Objects.equals(portalStage, lastPortalStage);
        boolean heartbeat = (tick - lastHeartbeatTick) >= 20;

        if (!changed && !heartbeat) return;

        lastTaskKey = taskKey;
        lastSlot = slot;
        lastSprintKey = sprintKey;
        lastSprinting = player.isSprinting();
        lastSneakKey = sneakKey;
        lastSneaking = player.isSneaking();
        lastStatus = status;
        lastReflex = reflex;
        lastScreen = screen;
        lastCaveMode = caveMode;
        lastPortalStage = portalStage;
        if (heartbeat) lastHeartbeatTick = tick;

        JsonObject obj = base(changed ? "transition" : "heartbeat", tick);
        JsonArray pos = new JsonArray();
        pos.add(Math.round(player.getX() * 10.0) / 10.0);
        pos.add(Math.round(player.getY() * 10.0) / 10.0);
        pos.add(Math.round(player.getZ() * 10.0) / 10.0);
        obj.add("pos", pos);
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
        obj.addProperty("eyeHeight", Math.round(player.getEyeHeight(player.getPose()) * 1_000.0) / 1_000.0);
        obj.addProperty("air", player.getAir());
        obj.addProperty("armor", player.getArmor());
        obj.addProperty("held", held.isEmpty() ? "empty" : Registries.ITEM.getId(held.getItem()).getPath());
        obj.addProperty("task", taskKey);
        obj.addProperty("status", status);
        if (!reflex.isEmpty()) obj.addProperty("reflex", reflex);
        obj.addProperty("screen", screen);
        obj.addProperty("caveMode", caveMode);
        if (!"idle".equals(portalStage) && !"none".equals(portalStage)) {
            obj.addProperty("portalStage", portalStage);
        }
        if (perception != null) {
            obj.addProperty("logs", perception.observedLogs().size());
            obj.addProperty("stone", perception.observedStone().size());
            obj.addProperty("lava", perception.observedLava().size());
            obj.addProperty("water", perception.observedWater().size());
            obj.addProperty("caveLights", perception.observedCaveLights().size());
            obj.addProperty("animals", perception.visibleFoodAnimals().size());
            obj.addProperty("hostiles", perception.visibleHostiles().size());
        }
        writeLine(obj, heartbeat);
    }

    /** Local arena evidence, with tick resolution around breath and one-second samples elsewhere. */
    void sampleArena(ClientPlayerEntity player, DragonFight fight, DragonSight sight, long tick) {
        if (writer == null || capped || player == null) return;
        lastTick = tick;
        double clearance = BreathAvoidance.clearance(player.getPos(), sight.hazards());
        boolean danger = sight.danger() != null, retreat = fight.retreating();
        if (clearance <= 3 || danger || retreat) arenaDetailUntil = tick + 20;
        String status = fight.status();
        boolean changed = !Objects.equals(status, lastArenaStatus)
                || danger != lastArenaDanger || retreat != lastArenaRetreat;
        boolean heartbeat = tick - lastArenaHeartbeat >= 20;
        if (!changed && !heartbeat && tick > arenaDetailUntil) return;
        lastArenaStatus = status;
        lastArenaDanger = danger;
        lastArenaRetreat = retreat;
        if (heartbeat) lastArenaHeartbeat = tick;

        JsonObject obj = base("arena", tick);
        JsonArray pos = new JsonArray();
        pos.add(player.getX());
        pos.add(player.getY());
        pos.add(player.getZ());
        obj.add("pos", pos);
        obj.addProperty("yaw", player.getYaw());
        obj.addProperty("pitch", player.getPitch());
        obj.addProperty("hp", player.getHealth());
        obj.addProperty("status", status);
        obj.addProperty("danger", danger);
        obj.addProperty("retreating", retreat);
        if (Double.isFinite(clearance)) obj.addProperty("breathClearance", clearance);
        writeLine(obj, heartbeat);
    }

    /** Emit a structured decision event (e.g. heading_change, gui_craft, task_finish, opportunistic_food). */
    void event(String kind, JsonObject fields) {
        if (writer == null || capped) return;
        JsonObject obj = base(kind, lastTick);
        if (fields != null) {
            for (var entry : fields.entrySet()) {
                obj.add(entry.getKey(), entry.getValue());
            }
        }
        writeLine(obj, false);
    }

    void event(String kind, String k1, Object v1) {
        if (writer == null || capped) return;
        JsonObject f = new JsonObject();
        putField(f, k1, v1);
        event(kind, f);
    }

    void event(String kind, String k1, Object v1, String k2, Object v2) {
        if (writer == null || capped) return;
        JsonObject f = new JsonObject();
        putField(f, k1, v1);
        putField(f, k2, v2);
        event(kind, f);
    }

    void event(String kind, String k1, Object v1, String k2, Object v2, String k3, Object v3) {
        if (writer == null || capped) return;
        JsonObject f = new JsonObject();
        putField(f, k1, v1);
        putField(f, k2, v2);
        putField(f, k3, v3);
        event(kind, f);
    }

    void event(String kind, String k1, Object v1, String k2, Object v2, String k3, Object v3, String k4, Object v4) {
        if (writer == null || capped) return;
        JsonObject f = new JsonObject();
        putField(f, k1, v1);
        putField(f, k2, v2);
        putField(f, k3, v3);
        putField(f, k4, v4);
        event(kind, f);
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
        if (writer == null || capped) return;
        String line = obj.toString() + "\n";
        long nextBytes = bytesWritten + line.length();
        if (nextBytes > MAX_BYTES) {
            capped = true;
            try {
                writer.flush();
            } catch (IOException ignored) {}
            return;
        }
        try {
            writer.write(line);
            bytesWritten = nextBytes;
            if (flush) writer.flush();
        } catch (IOException ignored) {
            capped = true;
        }
    }

    void close() {
        if (writer == null) return;
        try {
            writer.flush();
            writer.close();
        } catch (IOException ignored) {}
        writer = null;
    }
}
