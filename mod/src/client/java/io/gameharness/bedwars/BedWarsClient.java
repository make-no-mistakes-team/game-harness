package io.gameharness.bedwars;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.GlStateManager;
import io.gameharness.bedwars.mixin.BedWarsClientAccess;
import java.io.IOException;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.SimpleFramebuffer;
import net.minecraft.client.gui.screen.DeathScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.util.ScreenshotRecorder;
import net.minecraft.registry.Registries;
import net.minecraft.text.TranslatableTextContent;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;

/** One model-controlled avatar. This bridge applies finite input and reports only its own view. */
public final class BedWarsClient implements ClientModInitializer {
    private static BedWarsClient active;
    private final ArrayDeque<String> messages = new ArrayDeque<>();
    private final AtomicBoolean capturePending = new AtomicBoolean();
    private final ExecutorService imageWriter = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "bedwars-image-writer");
        thread.setDaemon(true);
        return thread;
    });
    private Path directory;
    private String matchId, slotId, address;
    private final String clientBootId = UUID.randomUUID().toString();
    private long observationSequence;
    private long tick, lifeId = 1, highestSequence, outcomeSequence;
    private long nextCaptureNs, lastSteerNs;
    private boolean wasDead, ended, eliminated, respawnReady;
    private String outcomeStatus = "idle", outcomeReason = "";
    private volatile String frameError;
    private BedWarsCommand command;
    private BedWarsSkill skill;
    private BedWarsTargets targets;
    private boolean guardedLedge;
    private int commandTicks;
    private float remainingYaw, remainingPitch;
    private volatile JsonObject frameInfo = new JsonObject();
    private JsonArray visibleGround = new JsonArray();
    private long groundSampleTick = -10;
    private long frameSequence;
    private NativeRecording recording;

    @Override
    public void onInitializeClient() {
        if (!Boolean.getBoolean("gh.bedwars.client")) { imageWriter.shutdown(); return; }
        directory = Path.of(required("gh.bedwars.directory")).toAbsolutePath();
        matchId = required("gh.bedwars.match");
        slotId = required("gh.bedwars.slot");
        targets = new BedWarsTargets(slotId);
        address = required("gh.bedwars.address");
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
            || !address.matches("127\\.0\\.0\\.1:[0-9]{1,5}"))
            throw new IllegalArgumentException("Invalid BedWars client directory or loopback address");
        active = this;
        String recordingPort = System.getProperty("gh.bedwars.recordingPort");
        if (recordingPort != null) {
            String token = required("gh.bedwars.recordingToken");
            int port = Integer.parseInt(recordingPort);
            if (port < 1 || port > 65535 || !token.matches("[a-f0-9]{64}"))
                throw new IllegalArgumentException("Invalid native recording endpoint");
            recording = new NativeRecording(port, token);
        }
        ClientTickEvents.START_CLIENT_TICK.register(this::tick);
        ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
            String text = message.getString();
            if (text.equals("BedWars: you are eliminated")) eliminated = true;
            if (text.equals("BedWars: respawn ready")) respawnReady = true;
            messages.addLast(text.substring(0, Math.min(text.length(), 500)));
            while (messages.size() > 16) messages.removeFirst();
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> shutdown(client, "client_stopped"));
        publish(MinecraftClient.getInstance());
    }

    private static String required(String property) {
        String value = System.getProperty(property);
        if (value == null || value.isBlank() || value.length() > 4096)
            throw new IllegalArgumentException("Missing BedWars client property " + property);
        return value;
    }

    private boolean connected(MinecraftClient client) {
        return client.player != null && client.world != null && client.getCurrentServerEntry() != null
            && address.equals(client.getCurrentServerEntry().address);
    }

    private String life(MinecraftClient client) {
        if (!connected(client)) return "loading";
        if (eliminated || client.player.isSpectator()) return "eliminated";
        return !client.player.isAlive() || client.currentScreen instanceof DeathScreen ? "dead" : "alive";
    }

    private void tick(MinecraftClient client) {
        if (ended) return;
        tick++;
        if (Files.exists(directory.resolve("stop"), LinkOption.NOFOLLOW_LINKS)) {
            shutdown(client, "host_stopped");
            client.scheduleStop();
            return;
        }
        String state = life(client);
        if (state.equals("dead") && !wasDead) { wasDead = true; respawnReady = false; }
        if (state.equals("alive") && wasDead) { lifeId++; wasDead = false; respawnReady = false; }
        if (command != null) {
            if (System.currentTimeMillis() >= command.expiresAt()) finish(client, "rejected", "command_expired");
            else if (command.kind().equals("respawn")) {
                if (state.equals("alive") && lifeId > command.lifeId()) finish(client, "applied", "new_life_observed");
                else if (state.equals("eliminated")) finish(client, "rejected", "eliminated");
                else respawn(client);
            } else if (!state.equals("alive") || command.lifeId() != lifeId || client.currentScreen != null) {
                finish(client, "rejected", "player_scope_changed");
            } else if (skill != null) {
                var result = skill.tick(client, tick);
                if (result != null) finish(client, result.applied() ? "applied" : "rejected", result.reason());
            } else if (commandTicks-- <= 0) {
                finish(client, "applied", guardedLedge ? "input_guarded_at_ledge" : "input_interval_ended");
            } else apply(client);
        }
        if (command == null && state.equals("alive") && client.currentScreen == null)
            client.options.sneakKey.setPressed(BedWarsMotion.brakingAtLedge(client));
        if (tick % 2 == 0) readCommand(client);
        if (tick % 4 == 0) publish(client);
    }

    private void readCommand(MinecraftClient client) {
        Path file = directory.resolve("command.json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return;
        long selected = 0;
        try (var stream = Files.newInputStream(file)) {
            byte[] bytes = stream.readNBytes(8193);
            if (bytes.length > 8192) throw new IllegalArgumentException("command_too_large");
            JsonObject json = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!json.has("match_id") || !json.has("slot_id") || !json.has("client_boot_id")
                || !matchId.equals(json.get("match_id").getAsString())
                || !slotId.equals(json.get("slot_id").getAsString())
                || !clientBootId.equals(json.get("client_boot_id").getAsString())) return;
            selected = json.get("sequence").getAsLong();
            if (selected <= highestSequence) return;
            BedWarsCommand next = BedWarsCommand.parse(json, matchId, slotId, clientBootId, System.currentTimeMillis());
            highestSequence = next.sequence();
            outcomeSequence = next.sequence();
            if (command != null) { outcomeStatus = "rejected"; outcomeReason = "busy"; publish(client); return; }
            if (next.lifeId() != lifeId || !connected(client)) throw new IllegalArgumentException("stale_life");
            String state = life(client);
            if (next.kind().equals("respawn") ? !state.equals("dead") : !state.equals("alive") || client.currentScreen != null)
                throw new IllegalArgumentException("player_unavailable");
            skill = switch (next.kind()) {
                case "bridge" -> new BedWarsBridge(next.direction(), next.blocks());
                case "get_wool" -> new BedWarsSupplies();
                case "fight" -> {
                    var opponent = client.world.getPlayers().stream()
                        .filter(player -> player.getGameProfile().getName().equals(next.opponent())
                            && BedWarsTargets.visibleOpponent(client, player)).findFirst();
                    yield opponent.<BedWarsSkill>map(BedWarsFight::new)
                        .orElse((game, now) -> new BedWarsSkill.Result(false, "opponent_not_visible"));
                }
                case "break_bed" -> targets.hasSeenBed(next.bed()) ? new BedWarsRaid(next.bed())
                    : (game, now) -> new BedWarsSkill.Result(false, "bed_not_observed");
                case "survey" -> new BedWarsTargets.Survey();
                default -> null;
            };
            if (skill != null) release(client);
            command = next;
            guardedLedge = false;
            commandTicks = next.ticks();
            remainingYaw = next.yawDelta();
            remainingPitch = next.pitchDelta();
            lastSteerNs = System.nanoTime();
            outcomeStatus = "running";
            outcomeReason = "";
            if (next.slot() >= 0) client.player.getInventory().selectedSlot = next.slot();
            publish(client);
        } catch (Exception error) {
            if (selected > highestSequence) highestSequence = selected;
            if (selected > 0) outcomeSequence = selected;
            outcomeStatus = "rejected";
            outcomeReason = error instanceof IllegalArgumentException ? "invalid_command_or_scope" : "command_read_failed";
            publish(client);
        }
    }

    private void apply(MinecraftClient client) {
        var keys = client.options;
        double radians = Math.toRadians(client.player.getYaw());
        int forward = (command.forward() ? 1 : 0) - (command.back() ? 1 : 0);
        int sideways = (command.left() ? 1 : 0) - (command.right() ? 1 : 0);
        double dx = -Math.sin(radians) * forward + Math.cos(radians) * sideways;
        double dz = Math.cos(radians) * forward + Math.sin(radians) * sideways;
        boolean ledge = BedWarsMotion.nearLedge(client, dx, dz) || BedWarsMotion.brakingAtLedge(client);
        guardedLedge |= ledge;
        keys.forwardKey.setPressed(command.forward()); keys.backKey.setPressed(command.back());
        keys.leftKey.setPressed(command.left()); keys.rightKey.setPressed(command.right());
        keys.jumpKey.setPressed(command.jump() && !ledge); keys.sneakKey.setPressed(command.sneak() || ledge);
        keys.sprintKey.setPressed(command.sprint() && !ledge); keys.attackKey.setPressed(command.attack());
        keys.useKey.setPressed(command.use());
        if (commandTicks % 4 == 0) {
            var access = (BedWarsClientAccess) client;
            if (command.attack()) access.bedwars$attack();
            if (command.use()) access.bedwars$use();
        }
    }

    private static void release(MinecraftClient client) {
        var keys = client.options;
        if (keys == null) return;
        keys.forwardKey.setPressed(false); keys.backKey.setPressed(false);
        keys.leftKey.setPressed(false); keys.rightKey.setPressed(false);
        keys.jumpKey.setPressed(false); keys.sneakKey.setPressed(false); keys.sprintKey.setPressed(false);
        keys.attackKey.setPressed(false); keys.useKey.setPressed(false);
        if (client.interactionManager != null) client.interactionManager.cancelBlockBreaking();
    }

    private void respawn(MinecraftClient client) {
        release(client);
        if (!respawnReady) return;
        if (!(client.currentScreen instanceof DeathScreen screen)) return;
        for (var widget : Screens.getButtons(screen)) {
            if (widget instanceof ButtonWidget button && button.visible && button.active
                && button.getMessage().getContent() instanceof TranslatableTextContent text
                && text.getKey().equals("deathScreen.respawn")) {
                button.onPress();
                break;
            }
        }
    }

    private void finish(MinecraftClient client, String status, String reason) {
        release(client);
        if (command != null && command.sequence() == outcomeSequence) {
            outcomeStatus = status;
            outcomeReason = reason;
        }
        command = null;
        skill = null;
        remainingYaw = remainingPitch = 0;
        publish(client);
    }

    public static void steerFrame() {
        BedWarsClient self = active;
        MinecraftClient client = MinecraftClient.getInstance();
        if (self == null || self.ended || self.command == null || System.currentTimeMillis() >= self.command.expiresAt()
            || !self.command.kind().equals("input")
            || !self.life(client).equals("alive") || client.currentScreen != null) return;
        long now = System.nanoTime();
        double elapsed = Math.min(0.1, Math.max(0, (now - self.lastSteerNs) / 1e9));
        self.lastSteerNs = now;
        double remainingSeconds = Math.max(0.05, self.commandTicks / 20.0);
        float yaw = (float) MathHelper.clamp(self.remainingYaw * elapsed / remainingSeconds, -180 * elapsed, 180 * elapsed);
        float pitch = (float) MathHelper.clamp(self.remainingPitch * elapsed / remainingSeconds, -120 * elapsed, 120 * elapsed);
        client.player.setYaw(client.player.getYaw() + yaw);
        client.player.setPitch(MathHelper.clamp(client.player.getPitch() + pitch, -89.5f, 89.5f));
        self.remainingYaw -= yaw; self.remainingPitch -= pitch;
    }

    public static void captureFrame() {
        BedWarsClient self = active;
        MinecraftClient client = MinecraftClient.getInstance();
        if (self == null || self.ended || !self.connected(client)) return;
        if (self.recording != null) self.recording.capture(client);
        if (System.nanoTime() < self.nextCaptureNs
            || !self.capturePending.compareAndSet(false, true)) return;
        self.nextCaptureNs = System.nanoTime() + 500_000_000L;
        try {
            var framebuffer = client.getFramebuffer();
            if (framebuffer.textureWidth < 1 || framebuffer.textureHeight < 1
                || framebuffer.textureWidth > 1920 || framebuffer.textureHeight > 1080) {
                self.capturePending.set(false); self.frameError = "frame_size_exceeded"; return;
            }
            NativeImage image = ScreenshotRecorder.takeScreenshot(framebuffer);
            if (image.getWidth() > 1920 || image.getHeight() > 1080) {
                image.close(); self.capturePending.set(false); self.frameError = "frame_size_exceeded"; return;
            }
            long sequence = ++self.frameSequence, capturedAt = System.currentTimeMillis(), capturedLife = self.lifeId;
            String capturedScreen = self.screen(client);
            self.imageWriter.execute(() -> {
                Path temporary = self.directory.resolve("frame.tmp.png");
                try (image) {
                    image.apply(color -> color | 0xff000000);
                    image.writeTo(temporary);
                    if (Files.size(temporary) > 8 * 1024 * 1024) throw new IOException("frame_size_exceeded");
                    String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(temporary)));
                    Files.move(temporary, self.directory.resolve("frame.png"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    JsonObject info = new JsonObject();
                    info.addProperty("sequence", sequence); info.addProperty("captured_at", capturedAt);
                    info.addProperty("width", image.getWidth()); info.addProperty("height", image.getHeight());
                    info.addProperty("life_id", capturedLife); info.addProperty("client_boot_id", self.clientBootId);
                    info.addProperty("match_id", self.matchId); info.addProperty("slot_id", self.slotId);
                    info.addProperty("screen", capturedScreen); info.addProperty("sha256", hash);
                    self.frameInfo = info;
                    self.frameError = null;
                } catch (Exception error) { self.frameError = "frame_write_failed"; }
                finally { self.capturePending.set(false); }
            });
        } catch (Exception error) { self.capturePending.set(false); self.frameError = "capture_failed"; }
    }

    private void publish(MinecraftClient client) {
        JsonObject state = new JsonObject();
        state.addProperty("match_id", matchId); state.addProperty("slot_id", slotId);
        state.addProperty("client_boot_id", clientBootId); state.addProperty("sequence", ++observationSequence);
        state.addProperty("observed_at", System.currentTimeMillis()); state.addProperty("tick", tick);
        state.addProperty("connected", connected(client)); state.addProperty("life", life(client));
        state.addProperty("life_id", lifeId); state.addProperty("stopped", ended);
        state.addProperty("screen", screen(client)); state.addProperty("can_respawn", respawnReady && life(client).equals("dead"));
        state.add("frame", frameInfo.deepCopy()); state.addProperty("frame_error", frameError);
        JsonObject outcome = new JsonObject();
        outcome.addProperty("sequence", outcomeSequence); outcome.addProperty("status", outcomeStatus);
        outcome.addProperty("reason", outcomeReason);
        outcome.addProperty("active_sequence", command == null ? 0 : command.sequence());
        state.add("command", outcome);
        JsonArray chat = new JsonArray(); messages.forEach(chat::add); state.add("messages", chat);
        if (connected(client)) {
            var player = client.player;
            state.addProperty("health", player.getHealth()); state.addProperty("food", player.getHungerManager().getFoodLevel());
            state.addProperty("yaw", player.getYaw()); state.addProperty("pitch", player.getPitch());
            state.addProperty("selected_slot", player.getInventory().selectedSlot);
            JsonObject position = new JsonObject();
            position.addProperty("x", player.getX()); position.addProperty("y", player.getY()); position.addProperty("z", player.getZ());
            state.add("position", position);
            JsonArray inventory = new JsonArray();
            for (int slot = 0; slot < player.getInventory().size(); slot++) {
                var stack = player.getInventory().getStack(slot);
                if (stack.isEmpty()) continue;
                JsonObject item = new JsonObject(); item.addProperty("slot", slot);
                item.addProperty("item", Registries.ITEM.getId(stack.getItem()).toString()); item.addProperty("count", stack.getCount());
                inventory.add(item);
            }
            state.add("inventory", inventory);
            JsonObject crosshair = new JsonObject();
            HitResult hit = client.crosshairTarget;
            if (hit instanceof BlockHitResult block && hit.getType() == HitResult.Type.BLOCK) {
                crosshair.addProperty("kind", "block");
                crosshair.addProperty("block", Registries.BLOCK.getId(client.world.getBlockState(block.getBlockPos()).getBlock()).toString());
                crosshair.addProperty("x", block.getBlockPos().getX()); crosshair.addProperty("y", block.getBlockPos().getY());
                crosshair.addProperty("z", block.getBlockPos().getZ()); crosshair.addProperty("face", block.getSide().asString());
            } else if (hit instanceof EntityHitResult entity) {
                crosshair.addProperty("kind", "entity"); crosshair.addProperty("type", Registries.ENTITY_TYPE.getId(entity.getEntity().getType()).toString());
            } else crosshair.addProperty("kind", "miss");
            state.add("crosshair", crosshair);
            if (tick - groundSampleTick >= 10) {
                visibleGround = sampleVisibleGround(client);
                if (player.isAlive() && !player.isSpectator()) targets.sampleBeds(client);
                groundSampleTick = tick;
            }
            state.add("visible_distant_ground", visibleGround);
            var opponents = new JsonArray();
            for (var opponent : client.world.getPlayers()) {
                if (!BedWarsTargets.visibleOpponent(client, opponent)) continue;
                var seen = new JsonObject();
                seen.addProperty("name", opponent.getGameProfile().getName());
                seen.addProperty("distance", Math.round(player.distanceTo(opponent) * 10) / 10.0);
                opponents.add(seen);
            }
            state.add("visible_opponents", opponents);
            state.add("seen_enemy_beds", targets.beds());
        }
        try {
            Path temporary = directory.resolve("observation.tmp.json");
            Files.writeString(temporary, state.toString(), StandardCharsets.UTF_8);
            Files.move(temporary, directory.resolve("observation.json"), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException error) {
            release(client); ended = true; command = null;
            skill = null;
            System.err.println("BEDWARS_CLIENT_FAULT observation_write_failed");
        }
    }

    private record GroundHit(BlockPos pos, double distance) { }

    private static JsonArray sampleVisibleGround(MinecraftClient client) {
        var player = client.player;
        Vec3d eye = player.getEyePos();
        var hits = new EnumMap<Direction, GroundHit>(Direction.class);
        for (int yaw = -36; yaw <= 36; yaw += 9) for (int pitch = -20; pitch <= 20; pitch += 4) {
            Vec3d look = Vec3d.fromPolar(player.getPitch() + pitch, player.getYaw() + yaw);
            BlockHitResult hit = BedWarsMotion.sight(client, eye.add(look.multiply(42)));
            if (hit.getType() != HitResult.Type.BLOCK || hit.getSide() != Direction.UP) continue;
            Vec3d offset = hit.getPos().subtract(eye);
            double distance = offset.horizontalLength();
            if (distance < 11) continue;
            Direction bearing = Math.abs(offset.x) > Math.abs(offset.z)
                ? (offset.x > 0 ? Direction.EAST : Direction.WEST)
                : (offset.z > 0 ? Direction.SOUTH : Direction.NORTH);
            if (!hits.containsKey(bearing) || distance < hits.get(bearing).distance())
                hits.put(bearing, new GroundHit(hit.getBlockPos(), distance));
        }
        var result = new JsonArray();
        hits.forEach((bearing, hit) -> {
            var ground = new JsonObject();
            ground.addProperty("direction", bearing.asString());
            ground.addProperty("distance", Math.round(hit.distance()));
            ground.addProperty("x", hit.pos().getX());
            ground.addProperty("y", hit.pos().getY());
            ground.addProperty("z", hit.pos().getZ());
            result.add(ground);
        });
        return result;
    }

    private String screen(MinecraftClient client) {
        return client.currentScreen == null ? "none" : client.currentScreen instanceof DeathScreen ? "death" : "menu";
    }

    private void shutdown(MinecraftClient client, String reason) {
        ended = true;
        finish(client, "rejected", reason);
        imageWriter.shutdown();
        if (recording != null) recording.close();
    }

    /** Fixed-size render-thread readback and one in-flight socket write. */
    private static final class NativeRecording {
        private static final int WIDTH = 640, HEIGHT = 360;
        private final AtomicBoolean pending = new AtomicBoolean();
        private final ExecutorService writer = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "bedwars-native-recording");
            thread.setDaemon(true);
            return thread;
        });
        private final ByteBuffer pixels = BufferUtils.createByteBuffer(WIDTH * HEIGHT * 4);
        private final IntBuffer viewport = BufferUtils.createIntBuffer(4);
        private final FloatBuffer clearColor = BufferUtils.createFloatBuffer(4);
        private final byte[] transfer = new byte[WIDTH * HEIGHT * 4];
        private final Socket socket = new Socket();
        private volatile DataOutputStream output;
        private volatile boolean closed;
        private SimpleFramebuffer target;
        private long nextCapture;
        private int sequence;

        NativeRecording(int port, String token) {
            writer.execute(() -> {
                try {
                    socket.connect(new InetSocketAddress("127.0.0.1", port), 5000);
                    socket.setTcpNoDelay(true);
                    socket.setSendBufferSize(65536);
                    DataOutputStream stream = new DataOutputStream(socket.getOutputStream());
                    stream.write((token + "\n").getBytes(StandardCharsets.US_ASCII));
                    output = stream;
                } catch (IOException failure) { close(); }
            });
        }

        void capture(MinecraftClient client) {
            long now = System.nanoTime();
            if (closed || output == null || now < nextCapture || !pending.compareAndSet(false, true)) return;
            nextCapture = now + 33_333_333L;
            int read = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
            int draw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
            int pack = GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
            int align = GL11.glGetInteger(GL11.GL_PACK_ALIGNMENT);
            int row = GL11.glGetInteger(GL12.GL_PACK_ROW_LENGTH);
            int skipRows = GL11.glGetInteger(GL12.GL_PACK_SKIP_ROWS);
            int skipPixels = GL11.glGetInteger(GL12.GL_PACK_SKIP_PIXELS);
            int texture = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
            boolean scissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
            viewport.clear(); clearColor.clear();
            GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
            GL11.glGetFloatv(GL11.GL_COLOR_CLEAR_VALUE, clearColor);
            boolean captured = false;
            try {
                if (target == null) target = new SimpleFramebuffer(WIDTH, HEIGHT, false);
                var source = client.getFramebuffer();
                GL11.glDisable(GL11.GL_SCISSOR_TEST);
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, source.fbo);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, target.fbo);
                GL30.glBlitFramebuffer(0, 0, source.textureWidth, source.textureHeight,
                    0, 0, WIDTH, HEIGHT, GL11.GL_COLOR_BUFFER_BIT, GL11.GL_LINEAR);
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, target.fbo);
                GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
                GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
                GL11.glPixelStorei(GL12.GL_PACK_ROW_LENGTH, 0);
                GL11.glPixelStorei(GL12.GL_PACK_SKIP_ROWS, 0);
                GL11.glPixelStorei(GL12.GL_PACK_SKIP_PIXELS, 0);
                pixels.clear();
                GL11.glReadPixels(0, 0, WIDTH, HEIGHT, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixels);
                pixels.get(transfer);
                captured = true;
            } catch (RuntimeException failure) {
                close();
            } finally {
                GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, read);
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, draw);
                GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pack);
                GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, align);
                GL11.glPixelStorei(GL12.GL_PACK_ROW_LENGTH, row);
                GL11.glPixelStorei(GL12.GL_PACK_SKIP_ROWS, skipRows);
                GL11.glPixelStorei(GL12.GL_PACK_SKIP_PIXELS, skipPixels);
                GlStateManager._bindTexture(texture);
                GL11.glViewport(viewport.get(0), viewport.get(1), viewport.get(2), viewport.get(3));
                GL11.glClearColor(clearColor.get(0), clearColor.get(1), clearColor.get(2), clearColor.get(3));
                if (scissor) GL11.glEnable(GL11.GL_SCISSOR_TEST);
                if (!captured) pending.set(false);
            }
            if (!captured) return;
            final long capturedAt = System.currentTimeMillis();
            final int frameSequence = ++sequence;
            try { writer.execute(() -> {
                try {
                    DataOutputStream stream = output;
                    if (closed || stream == null) return;
                    stream.writeInt(0x47484252);
                    stream.writeInt(frameSequence);
                    stream.writeLong(capturedAt);
                    stream.writeShort(WIDTH);
                    stream.writeShort(HEIGHT);
                    stream.writeInt(transfer.length);
                    stream.write(transfer);
                } catch (IOException failure) { close(); }
                finally { pending.set(false); }
            }); } catch (RejectedExecutionException stopped) { pending.set(false); }
        }

        void close() {
            closed = true;
            output = null;
            try { socket.close(); } catch (IOException ignored) { }
            writer.shutdown();
        }
    }
}
