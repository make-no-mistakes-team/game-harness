package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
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
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.CreditsScreen;
import net.minecraft.client.gui.screen.DeathScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.world.GameMode;

import static org.lwjgl.glfw.GLFW.GLFW_KEY_ESCAPE;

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
    private boolean diagnosticRevealOres;
    private boolean allowRespawn;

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
    private CameraTrace cameraTrace;
    private AgentPauseEpisodes pauses;
    private final CampaignProof campaign = new CampaignProof();
    private final PortalArrival arrival = new PortalArrival();

    private long tick;
    private int life = 1;
    private int visit = 1;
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
        if (Boolean.getBoolean("gh.agent.continuous")) return;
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
        runnerStopMarker = directory.resolve("runner-stop-" + directory.getFileName());
        diagnosticRevealOres = Boolean.parseBoolean(System.getProperty("gh.agent.reveal_ores", "false"));
        allowRespawn = Files.isRegularFile(directory.resolve("allow-vanilla-respawn"), LinkOption.NOFOLLOW_LINKS);
        startWallMs = System.currentTimeMillis();
        active = this;

        ClientTickEvents.END_CLIENT_TICK.register(this::onTick);
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            shutdown("actor_exit");
            if (strategist != null) strategist.finishShutdown();
        });
    }

    /** Recheck a held mining action against the actual ray just before vanilla consumes it. */
    public static boolean allowHeldMining(boolean pressed) {
        AgentClient a = active;
        if (a == null || a.motor == null || a.ended) return pressed;
        return a.motor.consumeHeldMining(pressed);
    }

    /** Called every render frame from AgentRenderMixin before camera update. */
    public static void steerFrame() {
        AgentClient a = active;
        if (a == null || a.ended) return;
        if (MinecraftClient.getInstance().currentScreen == null) a.arrival.rendered(a.tick);
        if (a.gui != null && a.gui.isBusy()) {
            if (a.motor != null) a.motor.suspendCamera();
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
        String prepared = System.getProperty("gh.agent.diagnostic_order");
        if (prepared != null) tasks.useDiagnosticOrderOnly(prepared);
        else if (!diagnosticRevealOres && Boolean.getBoolean("gh.agent.fresh")) tasks.enableOpening();
        else if (!diagnosticRevealOres && Boolean.getBoolean("gh.agent.continuation_opening")) tasks.enableContinuation();
        tasks.attachMonitors(deathMemory, progressMonitor);
        perception.onExplosion(tasks.ranged::explosion);
        tracer = new BehaviorTracer(directory, startWallMs);
        gui.attachTracer(tracer);
        pastime.attachTracer(tracer);
        tasks.attachTracer(tracer);
        strategist = StrategistBridge.open(directory, goal, prepared != null, diagnosticRevealOres);
        if (strategist == null) throw new IllegalStateException("No authorized work channel for this launch.");
        strategist.observations.attach(tasks, perception);
        pauses = new AgentPauseEpisodes(directory, 0);
        cameraTrace = new CameraTrace(directory, startWallMs);
        motor.attachCameraTrace(cameraTrace);
    }

    private void onTick(MinecraftClient client) {
        // Keep a terminal snapshot intact until the owner requests client shutdown.
        if (Files.exists(runnerStopMarker, LinkOption.NOFOLLOW_LINKS)) {
            if (!ended) {
                if (tick > 0 && (wasDead || client.world != null && client.player != null && client.player.isAlive())) {
                    if (!wasDead && client.player.getWorld() == client.world && !client.player.isRemoved()
                            && client.world.getRegistryKey() == campaign.dimension()) {
                        strategist.observations.begin(client.player, life, visit, (int) tick);
                        publishFinalStrategy(client);
                    }
                    publishProgress(client, "stopping for runner", false, wasDead ? "death_screen" : "playing");
                }
                shutdown("runner_stop");
            }
            client.scheduleStop();
            return;
        }
        if (ended) return;

        if (pastime != null) pastime.beforeTick();
        boolean outsideSurvival = client.interactionManager != null
            && client.interactionManager.getCurrentGameMode() != GameMode.SURVIVAL;
        boolean endCredits = !outsideSurvival && campaign.observeScreen(client.currentScreen);
        // A removed player with positive health is not a death. During a portal
        // handoff, wait for the live player and world to agree before acting.
        if (client.world == null || client.player == null || client.player.getWorld() != client.world
                || client.interactionManager == null || outsideSurvival
                || client.player.isRemoved() && !client.player.isDead() && !(client.currentScreen instanceof DeathScreen)) {
            if (motor != null) motor.releaseKeys();
            if (gui != null) gui.revoke();
            if (strategist != null) strategist.invalidateFast((int) tick);
            return;
        }

        initSubsystems(client);
        tick++;
        ClientPlayerEntity player = client.player;

        // 1. Handle death & vanilla respawn cleanly!
        if (player.isDead() || client.currentScreen instanceof DeathScreen) {
            strategist.invalidateFast((int) tick);
            pastime.cancel();
            motor.releaseKeys();
            if (!wasDead) {
                strategist.observations.begin(player, life, visit, (int) tick);
                strategist.observations.death(player);
                gui.revoke();
                reflexes.cancelShelterRequest();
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

        boolean respawned = wasDead;
        var dimension = client.world.getRegistryKey();
        var previousDimension = campaign.dimension();
        boolean transferred = campaign.observeAlive(dimension, respawned);
        // A transfer can settle work immediately, before the next perception pass.
        strategist.observations.begin(player, respawned ? life + 1 : life,
            respawned || transferred ? visit + 1 : visit, (int) tick);
        if (tick == 1 || transferred || respawned) caves.enterDimension(dimension);
        if (respawned || transferred) {
            visit++;
            arrival.clear();
            if (transferred && !respawned && dimension == net.minecraft.world.World.NETHER) arrival.begin(tick);
            pastime.cancel();
            gui.revoke();
            motor.releaseKeys();
            perception.resetForLife();
            motor.resetForLife();
            reflexes.resetForLife();
            if (respawned) tasks.resetForLife();
            else tasks.dimensionChanged((int) tick, previousDimension, dimension);
            progressMonitor.resetForLife();
            lastX = lastY = lastZ = Double.NaN;
            lastYaw = lastPitch = Float.NaN;
        }
        if (respawned) {
            wasDead = false;
            respawns++;
            life = respawns + 1;
            writeLifeReceipt(true, "playing");
            appendEvent("respawn", "Respawned into life " + life);
        } else if (transferred) {
            appendEvent("dimension_changed", dimension.getValue().toString());
        }

        // 2. Check goal victory!
        boolean arriving = arrival.active(tick);
        if (!arriving && hasAchievedGoal(player)) {
            // A transfer can end the attempt before the next periodic state.
            perception.enterDimension(dimension);
            tasks.observeEffects((int) tick);
            publishFinalStrategy(client);
            publishProgress(client, "goal reached: " + goal, true, "playing");
            appendEvent("goal_won", "Achieved goal " + goal + " at tick " + tick);
            shutdown("goal_completed");
            return;
        }
        if (endCredits && client.currentScreen instanceof CreditsScreen credits) {
            strategist.invalidateFast((int) tick);
            motor.releaseKeys();
            publishProgress(client, "viewing End credits", false, "playing");
            // Only a campaign stops at the poem. For other objectives use
            // vanilla Escape to return to play after recording the observation.
            if (campaign.creditsSeen() && !"beat_game".equals(goal)) credits.keyPressed(GLFW_KEY_ESCAPE, 0, 0);
            return;
        }

        // 3. Tick perception (sight rays + optical sight + combat flow + optional diagnostic ore scan)
        perception.tick((int) tick);
        strategist.observations.perceive(player, perception);
        tasks.observeEffects((int) tick);
        if (deathMemory != null) deathMemory.observeAlive(player, client.world, perception, (int) tick);
        descent.tickTelemetry(player, client.world, (int) tick);
        if (portal != null) portal.tickTelemetry(client.world, (int) tick);
        int skyLight = client.world.getLightLevel(net.minecraft.world.LightType.SKY, player.getBlockPos());
        boolean rockRoof = TaskRunner.hasRockRoofAbove(client.world, player.getBlockPos());
        caves.recordPlayerPosition(player.getBlockPos(), skyLight, rockRoof, (int) tick);
        if (tick % 4 == 0) {
            caves.ingestObservations(perception.observedCaveSights(), player.getBlockPos(), skyLight, (int) tick);
        }
        if (progressMonitor != null) {
            progressMonitor.tick(player, client.world, perception, tasks, reflexes, portal, (int) tick);
        }

        boolean decided = false;
        if (strategist != null && !player.isSleeping() && !arriving) {
            StrategistBridge.IncomingPlan plan = strategist.pollNewPlan();
            if (plan != null) {
                var result = strategist.observations.canAdmit()
                    ? plan.admit(tasks, life, dimension.getValue().toString(), visit, (int) tick)
                    : OrderLedger.decline(plan.tasks(), "critical observation history incomplete").admission();
                strategist.acknowledge(plan.planId(), tick, result);
                strategist.observations.admission(plan.planId(), result);
                decided = true;
                if (!result.accepted()) {
                    appendEvent(tasks.diagnosticOrderOnly() ? "diagnostic_plan_declined" : "model_plan_declined", plan.planId() + " " + result.reason());
                    plan = null;
                }
            }
            if (plan != null) {
                if (plan.combatStance() != null && !plan.combatStance().isEmpty()) {
                    reflexes.setCombatStance(CombatPlanner.CombatStance.parse(plan.combatStance()));
                }
                if (!plan.waitStyle().isEmpty()) pastime.prefer(plan.waitStyle());
                appendEvent(tasks.diagnosticOrderOnly() ? "diagnostic_plan_applied" : "model_plan_applied", plan.planId()
                    + " [stance=" + (plan.combatStance().isEmpty() ? "unchanged" : plan.combatStance())
                    + ", descent=" + (plan.descentMethod() == null ? "unchanged" : plan.descentMethod().wireName())
                    + "]: " + plan.rationale());
                if (CampaignProof.acceptsReport(goal, plan.goalComplete())) {
                    // Don't wait for the periodic snapshot: the host needs this
                    // plan's acknowledgment to attach the unverified report.
                    publishFinalStrategy(client);
                    publishProgress(client, "model reported completion (unverified)", true, "playing");
                    shutdown("goal_completed");
                    return;
                }
            }
        }

        // A fast reply selects only an offered fallback. Recheck it on the actor
        // after macro admission and leave this tick's safety dispatch intact.
        boolean allowFast = !decided && !respawned && !transferred && !arriving && !player.isSleeping()
            && client.currentScreen == null && !gui.isBusy() && strategist.observations.canAdmit();
        if (!allowFast) strategist.invalidateFast((int) tick);
        else if (strategist.pollFast(tasks, tracer, life, visit, dimension.getValue().toString(), (int) tick)) decided = true;

        // 5. Run motor tick -> survival reflexes -> foreground tasks!
        if (!strategist.observations.canAdmit()) tasks.stopDispatch();
        motor.beginTick((int) tick);
        gui.beginTick();
        boolean reflexActive = !player.isSleeping() && reflexes.tick((int) tick, tasks.beforeReflexes((int) tick));
        if (reflexActive) {
            motor.locomotion().protectReflex();
            motor.protectReflexView();
        }
        boolean settledShelter = tasks.settleShelter((int) tick);
        if (reflexActive) {
            tasks.ranged.interrupt();
        } else if (arriving) {
            tasks.arriving(arrival.tick(player, perception, motor));
        } else if (!settledShelter) {
            tasks.tick((int) tick, strategist.observations.effort());
        }
        tasks.settleFurnaceJob(player, (int) tick);
        if (!reflexActive && tasks.confirmedSmeltWait((int) tick) && !gui.isBusy() && client.currentScreen == null) {
            pastime.tick((int) tick, tasks.activeSmeltFurnacePos(), (int) tick + tasks.activeSmeltRemainingTicks((int) tick));
        } else {
            pastime.cancel();
        }
        if (client.world.getRegistryKey() == net.minecraft.world.World.NETHER && strategist != null) {
            boolean waiting = tasks.confirmedSmeltWait((int) tick)
                ? tasks.activeSmeltRemainingTicks((int) tick) > 40
                : tasks.activeTask() == null && tasks.queuedTasks().isEmpty();
            boolean free = waiting && !arriving && !reflexActive && !settledShelter && !gui.isBusy()
                && client.currentScreen == null && player.isOnGround() && !player.isUsingItem()
                && !player.isOnFire() && !player.isInLava() && !player.hasVehicle() && !motor.isMining()
                && player.getVelocity().horizontalLengthSquared() < .001
                && perception.canSurvey(player);
            var wall = free ? perception.inspectBricks(player, null) : null;
            if (wall != null) motor.lookAtPoint(wall, Motor.LookMode.SCAN);
            Float heading = perception.outlook.survey(player.getYaw(), player.getPitch(), free && wall == null);
            if (heading != null) motor.lookAtAngles(heading, 6, Motor.LookMode.SCAN);
        }
        tasks.observeTravel(player, reflexActive, (int) tick);
        motor.applyKeys();
        strategist.observations.observeWork(player, tasks, motor, reflexActive,
            arriving || settledShelter || player.isSleeping() || tasks.confirmedSmeltWait((int) tick));

        // 6. Publish pause-timeline evidence & structured behavior trace
        samplePauseTimeline(player, reflexActive);
        if (tracer != null) {
            tracer.checkContinuity(tick, life, visit, strategist.observations.effort(), tasks,
                reflexActive ? reflexes.activeStatus() : tasks.statusText(), reflexActive, motor.isMining(),
                gui.isBusy(), tasks.confirmedSmeltWait((int) tick), arriving || player.isSleeping());
            tracer.sample(client, player, perception, tasks, reflexes, caves, portal, motor.locomotion(),
                reflexActive, life, visit, tick);
        }

        // 7. Periodically publish state to LLM strategist & progress.json to run.ts!
        boolean firstFooting = !arriving && !reflexActive && tasks.firstOpeningView((int) tick);
        if (firstFooting || decided || transferred || respawned || tick % 15 == 0 || tick <= 2
                || strategist.observations.due() || allowFast && tasks.newFastChoice((int) tick))
            publishStrategy(client, allowFast && !decided && !reflexActive && !settledShelter);
        long nowMs = System.currentTimeMillis();
        if (transferred || respawned || tick % 5 == 0 || nowMs - lastProgressWriteMs >= 250) {
            lastProgressWriteMs = nowMs;
            String st = reflexes.activeStatus() != null ? reflexes.activeStatus() : tasks.statusText();
            publishProgress(client, st, false, "playing");
        }
    }

    private void publishFinalStrategy(MinecraftClient client) {
        strategist.observations.terminal(client.player, tasks, perception);
        publishStrategy(client, false);
    }

    private void publishStrategy(MinecraftClient client, boolean allowFast) {
        strategist.publishState(client.player, client.world, perception, tasks, reflexes, descent, caves, portal,
            deathMemory, progressMonitor, campaign, life, visit, tick, allowFast);
    }

    private boolean hasAchievedGoal(ClientPlayerEntity player) {
        return switch (goal) {
            case "wooden_pickaxe" -> GuiHands.countItem(player, Items.WOODEN_PICKAXE) > 0;
            case "stone_pickaxe" -> GuiHands.countItem(player, Items.STONE_PICKAXE) > 0;
            case "iron_pickaxe" -> GuiHands.countItem(player, Items.IRON_PICKAXE) > 0;
            case "diamond" -> GuiHands.countItem(player, Items.DIAMOND) > 0;
            case "diamond_pickaxe" -> GuiHands.countItem(player, Items.DIAMOND_PICKAXE) > 0;
            default -> campaign.dimensionGoalReached(goal);
        };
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

    static void addPortalProgress(JsonObject obj, PortalCaster portal, String goal) {
        if (portal == null || !portal.usedShoreCast() && !"nether_portal".equals(goal) && !"beat_game".equals(goal)) return;
        obj.addProperty("frame_blocks", portal.frameBlocks());
        obj.addProperty("ignited", portal.ignited());
        if (!portal.usedShoreCast()) return;
        obj.addProperty("cast_method", portal.castMethod());
        obj.addProperty("cast_frame_blocks", portal.castFrameBlocks());
        obj.addProperty("cast_passive_blocks", portal.castPassiveBlocks());
        obj.addProperty("cast_lava_deposits", portal.castLavaDeposits());
        obj.add("cast_passive_cells", portalCells(portal.castPassiveCells()));
        obj.add("cast_poured_cells", portalCells(portal.castPouredCells()));
        var manual = portal.castPlacedCells();
        if (!manual.isEmpty()) obj.add("cast_placed_cells", portalCells(manual));
    }

    private static JsonArray portalCells(java.util.List<net.minecraft.util.math.BlockPos> cells) {
        JsonArray result = new JsonArray();
        for (var p : cells) {
            JsonArray xyz = new JsonArray(3);
            xyz.add(p.getX());
            xyz.add(p.getY());
            xyz.add(p.getZ());
            result.add(xyz);
        }
        return result;
    }

    private void publishProgress(MinecraftClient client, String status, boolean complete, String lifePhase) {
        ClientPlayerEntity player = client.player;
        boolean alive = "playing".equals(lifePhase) && player != null && player.isAlive() && player.getHealth() > 0f;
        JsonObject obj = new JsonObject();
        obj.addProperty("tick", Math.max(1L, tick));
        obj.addProperty("goal", goal);
        obj.addProperty("status", status);
        campaign.addProgress(obj, goal, complete && alive);
        obj.addProperty("alive", alive);
        obj.addProperty("wall_ms", System.currentTimeMillis() - startWallMs);
        obj.addProperty("deaths", deaths);
        obj.addProperty("respawns", respawns);
        obj.addProperty("life", respawns + 1);
        obj.addProperty("visit", visit);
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
        addPortalProgress(obj, portal, goal);
        if (alive) {
            obj.addProperty("armor_points", player.getArmor());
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
        if (ended) return;
        ended = true;
        if (motor != null) motor.releaseKeys();
        if (pastime != null) pastime.cancel();
        if (gui != null) gui.revoke();
        if (perception != null) perception.close();
        if (strategist != null) strategist.close();
        if (tracer != null) tracer.close();
        if (pauses != null) pauses.close(reason);
        if (cameraTrace != null) cameraTrace.close();
    }
}
