package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.event.client.player.ClientPlayerBlockBreakEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.DeathScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.world.GameMode;

/**
 * Clean, modular Fabric 1.21.4 Survival Agent entrypoint.
 * Coordinates 60fps smooth motor/GUI rendering, 20tps perception, A* navigation,
 * autonomous survival reflexes, high-level tasks, and async LLM strategy.
 */
public final class AgentClient implements ClientModInitializer {
    private static final boolean REPORT_GUI_SLOTS = Boolean.getBoolean("gh.agent.gui_slots");
    private static AgentClient active;

    private Path directory;
    private Path runnerStopMarker;
    private String goal;
    private int goalRevision;
    private Path goalRequest;
    private GoalAdmission goalAdmission;
    private boolean goalAlreadyCarried;
    private String rejectedCommandId = "";
    private JoinedPlayerIdentity joinedPlayer;
    private boolean diagnosticRevealOres;
    private boolean allowRespawn;

    private LocalLanJoin lanJoin;
    private WorldChat chat;
    private Motor motor;
    private FurnacePastime pastime;
    private Perception perception;
    private Pathfinder pathfinder;
    private RouteExecutor route;
    private GuiHands gui;
    private SafeDescent descent;
    private CaveExplorer caves;
    private PortalCaster portal;
    private SurvivalReflexes reflexes;
    private TaskRunner tasks;
    private DeathMemory deathMemory;
    private ProgressMonitor progressMonitor;
    private StrategistBridge strategist;
    private BehaviorTracer tracer;
    private AgentPauseEpisodes pauses;
    private boolean modelDeclaredGoalComplete;

    private long tick;
    private int life = 1;
    private int deaths;
    private int respawns;
    private boolean wasDead;
    private boolean ended;
    private long startWallMs;
    private long lastProgressWriteMs;
    private float lastYaw = Float.NaN;
    private float lastPitch = Float.NaN;
    private double lastX = Double.NaN, lastY = Double.NaN, lastZ = Double.NaN;

    @Override
    public void onInitializeClient() {
        String outDir = System.getProperty("gh.agent.dir", System.getenv("GH_AGENT_DIR"));
        goal = System.getProperty("gh.agent.goal", System.getenv("GH_AGENT_GOAL"));
        if (outDir == null && goal == null) return;
        if (outDir == null || goal == null || goal.isBlank()) {
            throw new IllegalArgumentException("Expected valid gh.agent.dir and non-empty gh.agent.goal");
        }
        directory = Path.of(outDir).toAbsolutePath();
        if (!Files.isDirectory(directory)) {
            throw new IllegalStateException("Missing private agent directory: " + directory);
        }
        goalRequest = directory.resolve("goal-request.json");
        runnerStopMarker = directory.resolve("runner-stop-" + directory.getFileName());
        diagnosticRevealOres = Boolean.parseBoolean(System.getProperty("gh.agent.reveal_ores", "false"));
        allowRespawn = Files.isRegularFile(directory.resolve("allow-vanilla-respawn"), LinkOption.NOFOLLOW_LINKS);
        Integer port = Integer.getInteger("gh.agent.localLanPort");
        if (port != null) lanJoin = new LocalLanJoin(port);
        if (Integer.getInteger("gh.agent.ownedSinglePlayerPort") == null) {
            joinedPlayer = new JoinedPlayerIdentity(directory);
            ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
                try {
                    joinedPlayer.beginConnection();
                    joinedPlayer.observe(client.player == null ? null : client.player.getUuid());
                } catch (IOException failure) {
                    throw new IllegalStateException("Could not record the connected player identity", failure);
                }
            });
        }
        startWallMs = System.currentTimeMillis();
        active = this;

        if (Boolean.getBoolean("gh.agent.playerChat")) {
            chat = new WorldChat();
            ClientReceiveMessageEvents.CHAT.register(chat::receive);
            ClientPlayerBlockBreakEvents.AFTER.register((world, player, pos, state) -> chat.mined(state));
        }

        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> shutdown("actor_exit"));
    }

    /** Called every render frame from AgentRenderMixin BEFORE camera update (60fps!). */
    public static void steerFrame() {
        AgentClient a = active;
        if (a == null || a.ended) return;
        if (a.gui != null && a.gui.isBusy()) {
            a.gui.renderFrame();
        } else if (a.motor != null) {
            a.motor.steerFrame();
        }
    }

    private void initSubsystems(MinecraftClient client) {
        if (motor != null) return;
        perception = new Perception(client, diagnosticRevealOres);
        motor = new Motor(client, perception);
        pastime = new FurnacePastime(client, motor, perception);
        pathfinder = new Pathfinder();
        route = new RouteExecutor(client, motor, perception);
        gui = new GuiHands(client);
        descent = new SafeDescent(client, motor, perception, gui);
        caves = new CaveExplorer();
        portal = new PortalCaster(client, motor, perception, pathfinder, route, gui);
        reflexes = new SurvivalReflexes(client, motor, perception, gui, descent);
        deathMemory = new DeathMemory();
        progressMonitor = new ProgressMonitor();
        tasks = new TaskRunner(client, motor, perception, pathfinder, route, gui, reflexes, descent, caves, portal, goal);
        tasks.attachMonitors(deathMemory, progressMonitor);
        tracer = new BehaviorTracer(directory, startWallMs);
        gui.attachTracer(tracer);
        pastime.attachTracer(tracer);
        tasks.attachTracer(tracer);
        strategist = StrategistBridge.open(directory, goal);
        if (strategist != null) {
            tasks.setModelControlled(true);
        }
        pauses = new AgentPauseEpisodes(directory, 0);
    }

    private void onTick(MinecraftClient client) {
        if (ended) return;

        // Respect clean runner stop marker immediately
        if (Files.exists(runnerStopMarker, LinkOption.NOFOLLOW_LINKS)) {
            if (motor != null) motor.releaseKeys();
            if (tick > 0) publishProgress(client, "stopping for runner", false, wasDead ? "death_screen" : "playing");
            shutdown("runner_stop");
            return;
        }

        if (pastime != null) pastime.beforeTick();
        if (lanJoin != null && client.world == null) lanJoin.tick(client);
        if (client.world == null || client.player == null) return;
        if (client.interactionManager == null || client.interactionManager.getCurrentGameMode() != GameMode.SURVIVAL) return;

        tick++;
        ClientPlayerEntity player = client.player;
        if (goalAdmission == null) {
            // The local inventory starts empty until the server's full slot packet arrives.
            if (!((AgentPlayerInventorySync) player.playerScreenHandler).agent$inventorySynced()) return;
            goalAdmission = new GoalAdmission(job -> job.measure(player));
            if (Integer.getInteger("gh.agent.ownedSinglePlayerPort") != null &&
                    goalAdmission.rejects(goal, job -> job.measure(player))) {
                goalAlreadyCarried = true;
                publishProgress(client, "choose a goal requiring new work; target item already carried", false, "playing");
                shutdown("goal_already_carried");
                return;
            }
        }
        initSubsystems(client);
        if (player.isAlive() && tick % 5 == 0) acceptGoalRequest();

        // 1. Handle death & vanilla respawn cleanly!
        if (!player.isAlive() || player.getHealth() <= 0f || client.currentScreen instanceof DeathScreen) {
            pastime.cancel();
            motor.releaseKeys();
            gui.abort();
            if (!wasDead) {
                wasDead = true;
                deaths++;
                if (deathMemory != null) {
                    String dim = client.world.getRegistryKey().getValue().toString();
                    deathMemory.recordDeath(life, (int) tick, player.getBlockPos(), dim);
                }
                writeLifeReceipt(false, "death_screen");
                appendEvent("death", "Player died at " + player.getBlockPos().toShortString());
            }
            if (allowRespawn && client.currentScreen instanceof DeathScreen ds) {
                gui.tickDeathScreen(ds);
                publishProgress(client, "respawning", false, "death_screen");
            } else {
                publishProgress(client, "dead", false, "death_screen");
            }
            return;
        }

        if (wasDead) {
            wasDead = false;
            respawns++;
            life = respawns + 1;
            perception.resetForLife();
            motor.resetForLife();
            reflexes.resetForLife();
            tasks.resetForLife();
            if (progressMonitor != null) progressMonitor.resetForLife();
            writeLifeReceipt(true, "playing");
            appendEvent("respawn", "Respawned into life " + life);
        }

        if (chat != null) {
            int before = chat.revision();
            chat.tick(player, goal, goalRevision, (int) tick, life, strategist, tasks.canReplaceTask((int) tick));
            if (chat.stopping()) {
                publishProgress(client, "finished player request", false, "playing");
                shutdown("player_task_completed");
                return;
            }
            if (chat.revision() != before) {
                String next = chat.active() == null ? goal : chat.active().request.job().id();
                tasks.setGoal(next, (int) tick);
                appendEvent("player_task_changed", next);
            }
        }

        // A temporary assignment takes precedence even if the primary goal becomes achievable.
        if ((chat == null || chat.active() == null) && hasAchievedGoal(player)) {
            motor.releaseKeys();
            publishProgress(client, "goal verified: " + goal, true, "playing");
            appendEvent("goal_won", "Achieved goal " + goal + " at tick " + tick);
            ended = true;
            shutdown("goal_completed");
            return;
        }

        // 3. Tick perception (sight rays + optical sight + combat flow + optional diagnostic ore scan)
        perception.tick((int) tick);
        if (deathMemory != null) deathMemory.observeAlive(player, client.world, perception, (int) tick);
        descent.tickTelemetry(player, client.world, (int) tick);
        if (portal != null) portal.tickTelemetry(client.world);
        int skyLight = client.world.getLightLevel(net.minecraft.world.LightType.SKY, player.getBlockPos());
        boolean rockRoof = TaskRunner.hasRockRoofAbove(client.world, player.getBlockPos());
        caves.recordPlayerPosition(player.getBlockPos(), skyLight, rockRoof, (int) tick);
        if (tick % 4 == 0) {
            caves.ingestObservations(perception.observedCaveSights(), player.getBlockPos(), skyLight, (int) tick);
        }
        if (progressMonitor != null) {
            progressMonitor.tick(player, client.world, perception, tasks, reflexes, portal, (int) tick);
        }

        // 4. Poll any new macro plan from the async LLM strategist!
        if (strategist != null && !player.isSleeping() && (chat == null || chat.active() == null)) {
            StrategistBridge.IncomingPlan plan = strategist.pollNewPlan(tick, life, client.world.getRegistryKey().getValue().toString(),
                chat == null ? 0 : chat.revision());
            if (plan != null) {
                if (plan.goalComplete() && !PlayerTasks.Job.sessionGoal(goal)) {
                    modelDeclaredGoalComplete = true;
                }
                if (plan.combatStance() != null && !plan.combatStance().isEmpty()) {
                    reflexes.setCombatStance(CombatPlanner.CombatStance.parse(plan.combatStance()));
                }
                if (!plan.waitStyle().isEmpty()) pastime.prefer(plan.waitStyle());
                tasks.applyModelPlan(plan.tasks(), plan.replaceQueue(), plan.safeExcavation(), plan.descentMethod(), plan.basisTick(), (int) tick);
                appendEvent("model_plan_applied", plan.planId()
                    + " [stance=" + (plan.combatStance().isEmpty() ? "unchanged" : plan.combatStance())
                    + ", descent=" + (plan.descentMethod() == null ? "unchanged" : plan.descentMethod().wireName())
                    + "]: " + plan.rationale());
            }
        }

        // 5. Run motor tick -> survival reflexes -> foreground tasks!
        motor.beginTick((int) tick);
        boolean reflexActive = !player.isSleeping() && reflexes.tick((int) tick);
        if (!reflexActive) {
            tasks.tick((int) tick, chat == null ? null : chat.active());
        }
        tasks.settleFurnaceJob(player, (int) tick);
        if (!reflexActive && tasks.confirmedSmeltWait((int) tick) && !gui.isBusy() && client.currentScreen == null) {
            pastime.tick((int) tick, tasks.activeSmeltFurnacePos(), (int) tick + tasks.activeSmeltRemainingTicks((int) tick));
        } else {
            pastime.cancel();
        }
        tasks.observeTravel(player, reflexActive, (int) tick);
        motor.applyKeys();

        // 6. Publish pause-timeline evidence & structured behavior trace
        samplePauseTimeline(player, reflexActive);
        if (tracer != null) {
            tracer.sample(client, player, perception, tasks, reflexes, caves, portal, tick);
        }

        // 7. Periodically publish state to LLM strategist & progress.json to run.ts!
        if (strategist != null && (tick % 15 == 0 || tick <= 2)) {
            strategist.publishState(player, client.world, perception, tasks, reflexes, descent, caves, portal,
                deathMemory, progressMonitor, life, tick, chat);
        }
        long nowMs = System.currentTimeMillis();
        if (tick % 5 == 0 || nowMs - lastProgressWriteMs >= 250) {
            lastProgressWriteMs = nowMs;
            String st = reflexes.activeStatus() != null ? reflexes.activeStatus() : tasks.statusText();
            publishProgress(client, st, false, "playing");
        }
    }

    private boolean hasAchievedGoal(ClientPlayerEntity player) {
        PlayerTasks.Job job = PlayerTasks.Job.named(goal);
        return job != null && !job.counted() ? job.measure(player) > 0 : modelDeclaredGoalComplete;
    }

    private void samplePauseTimeline(ClientPlayerEntity player, boolean reflexActive) {
        if (pauses == null) return;
        boolean moved = Double.isFinite(lastX)
            && Math.hypot(player.getX() - lastX, player.getZ() - lastZ) > 0.03;
        boolean camMoved = Float.isFinite(lastYaw)
            && (Math.abs(player.getYaw() - lastYaw) > 0.1 || Math.abs(player.getPitch() - lastPitch) > 0.1);
        AgentPauseEpisodes.Work work = null;
        if (motor.isMining()) work = AgentPauseEpisodes.Work.CRACK;
        else if (gui.isBusy()) work = AgentPauseEpisodes.Work.GUI;
        else if (reflexActive) work = AgentPauseEpisodes.Work.SAFETY;
        else if (tasks.confirmedSmeltWait((int) tick)) work = AgentPauseEpisodes.Work.MECHANICAL_WAIT;
        else if (moved) work = AgentPauseEpisodes.Work.ROUTE;

        pauses.sample(tick, work, motor.anyMovementKey() || gui.isBusy(), camMoved, false);
        lastX = player.getX();
        lastY = player.getY();
        lastZ = player.getZ();
        lastYaw = player.getYaw();
        lastPitch = player.getPitch();
    }

    private void acceptGoalRequest() {
        if (!Files.isRegularFile(goalRequest, LinkOption.NOFOLLOW_LINKS)) return;
        try (var input = Files.newInputStream(goalRequest, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(1025);
            if (bytes.length > 1024) return;
            var request = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!directory.getFileName().toString().equals(request.get("run").getAsString())
                    || !Integer.toString(goalRevision + 1).equals(request.get("revision").getAsString())) return;
            String next = request.get("goal").getAsString();
            String commandId = request.get("commandId").getAsString();
            if (commandId.isEmpty() || commandId.length() > 128 || commandId.equals(rejectedCommandId) ||
                    !PlayerTasks.Job.sessionGoal(next) || next.equals(goal)) return;
            var player = MinecraftClient.getInstance().player;
            if (Integer.getInteger("gh.agent.ownedSinglePlayerPort") != null && goalAdmission != null &&
                    goalAdmission.rejects(next, job -> job.measure(player))) {
                JsonObject refusal = new JsonObject();
                refusal.addProperty("run", directory.getFileName().toString());
                refusal.addProperty("goal", next);
                refusal.addProperty("revision", goalRevision + 1);
                refusal.addProperty("commandId", commandId);
                refusal.addProperty("reason", "already_carried");
                Path temporary = directory.resolve(".goal-rejected.tmp");
                Files.writeString(temporary, refusal + "\n", StandardCharsets.UTF_8);
                Files.move(temporary, directory.resolve("goal-rejected.json"),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                rejectedCommandId = commandId;
                return;
            }
            if (chat != null) chat.baseChanged(MinecraftClient.getInstance().player);
            tasks.setGoal(next, (int) tick);
            goal = next;
            modelDeclaredGoalComplete = false;
            goalRevision++;
            if (strategist != null) strategist.setGoal(next, goalRevision);
            lastProgressWriteMs = 0;
        } catch (IOException | RuntimeException ignored) {
            // An absent or incomplete request leaves the current objective active.
        }
    }

    private void publishProgress(MinecraftClient client, String status, boolean won, String lifePhase) {
        ClientPlayerEntity player = client.player;
        boolean alive = "playing".equals(lifePhase) && player != null && player.isAlive() && player.getHealth() > 0f;
        JsonObject obj = new JsonObject();
        obj.addProperty("tick", Math.max(1L, tick));
        obj.addProperty("goal", goal);
        if (goalAlreadyCarried) obj.addProperty("goalAlreadyCarried", true);
        if (joinedPlayer != null) {
            try { joinedPlayer.observe(player == null ? null : player.getUuid()); }
            catch (IOException failure) { throw new IllegalStateException("Could not record the connected player identity", failure); }
        }
        obj.addProperty("goalRevision", goalRevision);
        if (chat != null && chat.stopping()) obj.addProperty("playerTaskStop", true);
        obj.addProperty("status", status);
        obj.addProperty("won", won && alive);
        obj.addProperty("alive", alive);
        obj.addProperty("wall_ms", System.currentTimeMillis() - startWallMs);
        obj.addProperty("deaths", deaths);
        obj.addProperty("respawns", respawns);
        obj.addProperty("life", respawns + 1);
        obj.addProperty("life_phase", alive ? "playing" : "death_screen");
        obj.addProperty("rock_broken", tasks == null ? 0 : tasks.rockBrokenCount());
        if (descent != null) {
            SafeDescent.Overlook ov = descent.lastOverlook();
            obj.addProperty("descent_method", descent.activeMethodName());
            obj.addProperty("descent_phase", descent.activePhaseName());
            obj.addProperty("descent_preferred", descent.preferredMethod().wireName());
            obj.addProperty("descent_completed", descent.descentCompletedEver());
            obj.addProperty("descent_refused", descent.refusedHazard());
            obj.addProperty("descent_drop_depth", ov == null ? 0 : ov.dropDepth());
            obj.addProperty("descent_landing_surface", ov == null ? "none" : ov.landingSurface().wireName());
            obj.addProperty("water_clutch_landed", descent.waterClutchLandedEver());
            obj.addProperty("water_reclaimed", descent.waterReclaimedEver());
            obj.addProperty("boat_dropped", descent.boatDroppedEver());
            obj.addProperty("boat_reclaimed", descent.boatReclaimedEver());
            obj.addProperty("stair_steps_carved", descent.stairStepsCarved());
            obj.addProperty("edge_blocks_placed", descent.edgeBlocksPlaced());
            obj.addProperty("fall_damage_taken", Math.round(descent.fallDamageTaken() * 100.0) / 100.0);
            obj.addProperty("descent_damage_taken", Math.round(descent.totalDamageTaken() * 100.0) / 100.0);
            obj.addProperty("min_y", Math.round(descent.minY() * 100.0) / 100.0);
            obj.addProperty("max_y", Math.round(descent.maxY() * 100.0) / 100.0);
        }
        if (portal != null && (portal.usedShoreCast() || "nether_portal".equals(goal))) {
            obj.addProperty("frame_blocks", portal.frameBlocks());
            obj.addProperty("ignited", portal.ignited());
            if (portal.usedShoreCast()) {
                obj.addProperty("cast_method", portal.castMethod());
                obj.addProperty("cast_frame_blocks", portal.castFrameBlocks());
                obj.addProperty("cast_passive_blocks", portal.castPassiveBlocks());
                obj.addProperty("cast_lava_deposits", portal.castLavaDeposits());
                JsonArray passiveArr = new JsonArray();
                for (net.minecraft.util.math.BlockPos p : portal.castPassiveCells()) {
                    JsonArray c = new JsonArray(3);
                    c.add(p.getX());
                    c.add(p.getY());
                    c.add(p.getZ());
                    passiveArr.add(c);
                }
                obj.add("cast_passive_cells", passiveArr);
                JsonArray pouredArr = new JsonArray();
                for (net.minecraft.util.math.BlockPos p : portal.castPouredCells()) {
                    JsonArray c = new JsonArray(3);
                    c.add(p.getX());
                    c.add(p.getY());
                    c.add(p.getZ());
                    pouredArr.add(c);
                }
                obj.add("cast_poured_cells", pouredArr);
            }
        }
        if (alive) {
            obj.addProperty("x", player.getX());
            obj.addProperty("y", player.getY());
            obj.addProperty("z", player.getZ());
            obj.addProperty("health", player.getHealth());
            obj.addProperty("food", player.getHungerManager().getFoodLevel());
            obj.addProperty("dimension", player.getWorld().getRegistryKey().getValue().toString());
            if (reflexes != null) {
                obj.addProperty("combat_stance", reflexes.combatStance().wireName());
                obj.addProperty("combat_action", reflexes.activeActionName());
                obj.addProperty("shield_equipped", Motor.hasShieldEquipped(player));
                obj.addProperty("blocking", player.isBlocking());
                obj.addProperty("shield_blocks", reflexes.shieldBlocks());
                obj.addProperty("shield_blocking_ticks", reflexes.shieldBlockingTicks());
                obj.addProperty("damage_taken", Math.round(reflexes.damageTaken() * 10.0) / 10.0);
                obj.addProperty("in_shelter", reflexes.inShelter());
                obj.addProperty("shelter_sealed", reflexes.shelterSealed());
                obj.addProperty("shelter_roofed", reflexes.shelterRoofed());
                obj.addProperty("shelter_ever_sealed", reflexes.shelterEverSealed());
                obj.addProperty("shelter_ever_roofed", reflexes.shelterEverRoofed());
                obj.addProperty("shelter_blocks_placed", reflexes.shelterBlocksPlaced());
                obj.addProperty("trapped", reflexes.lastEscape().trapped());
            }
            if (perception != null) {
                obj.addProperty("visible_hostiles", perception.visibleHostiles().size());
                obj.addProperty("occluded_hostiles", perception.occludedHostiles().size());
                obj.addProperty("mobs_killed", perception.observedHostileKills());
            }
            JsonObject inv = new JsonObject();
            JsonArray slots = REPORT_GUI_SLOTS ? new JsonArray(41) : null;
            var pinv = player.getInventory();
            for (int i = 0; i < pinv.size(); i++) {
                ItemStack st = pinv.getStack(i);
                if (st.isEmpty()) {
                    if (slots != null) slots.add(com.google.gson.JsonNull.INSTANCE);
                    continue;
                }
                String id = Registries.ITEM.getId(st.getItem()).toString();
                inv.addProperty(id, st.getCount() + (inv.has(id) ? inv.get(id).getAsInt() : 0));
                if (slots != null) slots.add(slotData(id, st.getCount()));
            }
            obj.add("inventory", inv);
            if (slots != null) {
                obj.add("slots", slots);
                // Persistent player handler only: result then 2x2 inputs. Never open a screen.
                JsonArray craftingSlots = new JsonArray(5);
                for (int i = 0; i < 5; i++) {
                    ItemStack st = player.playerScreenHandler.getSlot(i).getStack();
                    craftingSlots.add(st.isEmpty() ? com.google.gson.JsonNull.INSTANCE
                        : slotData(Registries.ITEM.getId(st.getItem()).toString(), st.getCount()));
                }
                obj.add("craftingSlots", craftingSlots);
            }
        }
        try {
            Path tmp = directory.resolve(".progress.tmp");
            Files.writeString(tmp, obj.toString() + "\n", StandardCharsets.UTF_8);
            Files.move(tmp, directory.resolve("progress.json"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ignored) {}
    }

    private static JsonObject slotData(String id, int count) {
        JsonObject slot = new JsonObject();
        slot.addProperty("id", id);
        slot.addProperty("count", count);
        return slot;
    }

    private void writeLifeReceipt(boolean alive, String phase) {
        if (deaths <= 0) return;
        JsonObject obj = new JsonObject();
        obj.addProperty("tick", Math.max(1L, tick));
        obj.addProperty("wall_ms", System.currentTimeMillis() - startWallMs);
        obj.addProperty("alive", alive);
        obj.addProperty("deaths", deaths);
        obj.addProperty("respawns", respawns);
        obj.addProperty("life", respawns + 1);
        obj.addProperty("life_phase", phase);
        try {
            Path file = directory.resolve("lives.jsonl");
            boolean existed = Files.exists(file, LinkOption.NOFOLLOW_LINKS);
            Files.writeString(file, obj + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            if (!existed) {
                Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            }
        } catch (IOException ignored) {}
    }

    private void appendEvent(String event, String detail) {
        JsonObject obj = new JsonObject();
        obj.addProperty("tick", tick);
        obj.addProperty("wall_ms", System.currentTimeMillis() - startWallMs);
        obj.addProperty("event", event);
        obj.addProperty("detail", detail);
        try {
            Files.writeString(directory.resolve("events.jsonl"), obj + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException ignored) {}
    }

    private void shutdown(String reason) {
        ended = true;
        if (motor != null) motor.releaseKeys();
        if (pastime != null) pastime.cancel();
        if (gui != null && gui.isBusy()) gui.abort();
        if (perception != null) perception.close();
        if (lanJoin != null) lanJoin.close();
        if (strategist != null) strategist.close();
        if (tracer != null) tracer.close();
        if (pauses != null) pauses.close(reason);
    }
}
