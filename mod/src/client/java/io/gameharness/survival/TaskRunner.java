package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.LeavesBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.FurnaceScreen;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.passive.AnimalEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.ShovelItem;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/**
 * Mine-AI-inspired high-level action runner with an async macro task queue.
 * Guarantees continuous purposeful play with ZERO pauses while waiting for LLM replies.
 */
final class TaskRunner {
    enum TaskKind {
        GATHER_WOOD,
        MINE_STONE,
        MINE_ORE,
        CRAFT,
        SMELT,
        GATHER_FOOD,
        GATHER_FLINT,
        FILL_WATER,
        CLEAR_INVENTORY,
        DIG_DOWN,
        DESCEND_DROP,
        EXPLORE_CAVE,
        CAST_PORTAL,
        EXPLORE,
        NAVIGATE,
        COLLECT_DROPS,
        BUILD_SHELTER,
        GATHER_BLOCK,
        HUNT_ENTITY,
        PLACE_BLOCK,
        INTERACT_BLOCK,
        USE_ITEM,
        RECOVER_ITEMS,
        SLEEP,
        CAMP
    }

    record Task(
        String id,
        TaskKind kind,
        String target,     // recipe name, ore kind ("coal"|"iron"|"diamond"), smelt input ("raw_iron"|"raw_meat")
        int count,         // target total inventory count (or blocks/distance)
        BlockPos pos,      // optional explicit target coordinate
        boolean safeMode,  // safe staircase vs fast
        String source      // "model" or "local"
    ) {}

    record TaskReceipt(String id, String kind, String target, String outcome, String detail, int tick) {}

    private final MinecraftClient client;
    private final Motor motor;
    private final Perception perception;
    private final Pathfinder pathfinder;
    private final RouteExecutor route;
    private final GuiHands gui;
    private final SurvivalReflexes reflexes;
    private final SafeDescent descent;
    private final CaveExplorer caves;
    private final PortalCaster portal;
    private final String goal;
    private final Camp camp;
    private int nextEquipTick;
    private boolean equippingArmor;
    private DeathMemory deathMemory;
    private ProgressMonitor progressMonitor;
    private BehaviorTracer tracer;

    private final ArrayDeque<Task> queue = new ArrayDeque<>();
    private final ArrayDeque<TaskReceipt> recentReceipts = new ArrayDeque<>();
    private final Set<BlockPos> blacklistedTargets = new HashSet<>();
    private final Set<Integer> ignoredDrops = new HashSet<>();
    private final java.util.Map<Integer, Integer> dropChaseCounts = new java.util.HashMap<>();

    private Task active;
    private int activeTicks;
    private int replanCooldown;
    private int consecutivePlanFailures;
    private int consecutiveRouteInvalidations;
    private int exploreFallbackUntilTick;
    private int noMineProgressTicks;
    private int occludedTargetTicks;
    private BlockPos lastOccludedTarget;
    private String statusText = "starting";
    private boolean safeExcavationMode = true;
    private boolean modelControlled = false;
    private int localSeq;

    // Task-specific transient state
    private BlockPos activeTargetBlock;
    private BlockPos placedTablePos;
    private BlockPos placedFurnacePos;
    private int smeltReadyTick = -1;
    private int smeltBatchSize;
    private boolean smeltLoaded;
    private boolean smeltCollecting;
    private boolean smeltCraftingFuelPlanks;
    private Item smeltInputItem;
    private Item smeltOutputItem;
    private BlockPos smeltChoreTarget;
    private boolean recoveringWorkstation;
    private BlockPos workstationToRecover;
    private int workstationRecoverTicks;
    private int workstationOpenStuckTicks;
    private int branchDirIndex;
    private BlockPos branchWaypoint;
    private int branchLegSegments;
    private int descentLateralTicks;
    private int surfaceClimbDetourTicks;
    private BlockPos surfaceClimbDetourTarget;
    private BlockPos surfaceClimbDetourOrigin;
    private int surfaceClimbNextDetourTick;
    private int dryInlandSeekTicks;
    private int exitCaveTicks;
    private double exploreHeadingRad = 0.7;
    private Vec3d escapeHeading;
    private int escapedAt;
    private double surfaceMacroHeadingRad = 0.7;
    private boolean surfaceMacroHeadingSet;
    private SurfaceSurvey survey = new SurfaceSurvey();
    private HuntPursuit hunt = new HuntPursuit();
    private BlockPos pursuitRoute;
    private BlockPos canopyExit;
    private BlockPos blockedCanopyFloor;
    private int blockedCanopyUntil;
    private int canopySearchTicks;
    private int canopyRetryTick;
    private int huntLootAtStart;
    private boolean overlandWaypoint;
    private int overlandDetourUntil;
    private int surveyRecenterTick;
    private int sideStepUntil;
    private BlockPos surveyedPool;
    private Task outdatedDrop;
    private int exploreFlipCount;
    private Vec3d exploreLastPos;
    private int exploreStuckTicks;
    private boolean exploreClimbingOut;
    private int exploreClimbTargetY;
    private int exploreClimbTicks;
    private int exploreClimbCooldownUntilTick;
    private final Map<Long, Integer> exploredSurfaceSectors = new HashMap<>();
    private final Map<Long, Integer> exploredSurfaceRegions = new HashMap<>();
    private long lastExploredSectorKey = Long.MIN_VALUE;
    private long lastExploredRegionKey = Long.MIN_VALUE;
    private int ticksInExploredSector;
    private Vec3d exploreProgressAnchor;
    private int exploreAnchorTicks;
    private int exploreAnchorStalls;
    private boolean onIslandLikely;
    private int islandConfinedTicks;
    private BlockPos caveLightTarget;
    private int caveLightTargetTicks;
    private BlockPos pitAnchorPos;
    private int pitConfinedTicks;
    private BlockPos lastChoppedLogPos;
    private final MiningFace miningFace = new MiningFace();
    private BlockPos lastLogMiningFallbackTarget;
    private Vec3d canopyLastPos;
    private int canopyStuckTicks;
    private int dropChaseEntityId = -1;
    private int dropChaseTicks;
    private int rockBrokenCount;
    private int soilBlocksBroken;
    private int lastAutoTriageTick = -200;
    private int lastAutoTorchTick = -300;
    private boolean autoTorchSessionActive;
    private List<Integer> pendingDropSlots;
    private float pendingDropAimYaw;
    private int pendingDropAimTicks;
    private int useItemAttemptTicks;
    private int smeltDryRetryTicks;
    private int lastHeadingBadFlipTick = -100;
    private int headingBadFlipStreak;
    private final Set<BlockPos> lootedContainers = new HashSet<>();
    private int waterFillAimStableTicks;
    private int waterFillCooldownTicks;
    private int waterFillStuckTicks;
    private BlockPos placedGravelPos;
    private int oreTargetTicks;
    private int logTargetTicks;
    private int lavaSurveyTicks;
    private BlockPos lavaSurveyTarget;
    private int lavaSurveyTargetTicks;
    private final List<BlockPos> visitedLavaRimSpots = new ArrayList<>();
    private int climbTicksSpent;
    private int climbBestY = Integer.MIN_VALUE;
    private int climbLastProgressTick;
    private int lastTick;
    private int portalRetryAfterTick;
    private int safeDescentCooldownUntilTick;
    private final Map<String, Integer> localTaskFailureCooldownUntil = new HashMap<>();
    private static final int LOCAL_TASK_FAILURE_COOLDOWN_TICKS = 200;
    private static final int PORTAL_RETRY_COOLDOWN_TICKS = 1200;
    private static final int MIN_PORTAL_LAVA_SOURCES = 10;
    private static final int MAX_CLIMB_EXTENSION_TICKS = 7200;
    private static final int CLIMB_STALL_WINDOW_TICKS = 900;

    TaskRunner(MinecraftClient client, Motor motor, Perception perception,
               Pathfinder pathfinder, RouteExecutor route, GuiHands gui,
               SurvivalReflexes reflexes, SafeDescent descent, CaveExplorer caves, PortalCaster portal, String goal) {
        this.client = client;
        this.motor = motor;
        this.perception = perception;
        this.pathfinder = pathfinder;
        this.route = route;
        this.gui = gui;
        this.reflexes = reflexes;
        this.descent = descent;
        this.caves = caves;
        this.portal = portal;
        this.goal = goal;
        this.camp = new Camp(client, motor, perception, gui);
        pathfinder.setFloodResponse(reflexes.flood);
        route.setFloodResponse(reflexes.flood);
        reflexes.flood.setPortal(portal);
    }

    void resetForLife() {
        queue.clear();
        active = null;
        activeTargetBlock = null;
        resetMiningFace();
        camp.onRespawn();
        nextEquipTick = 0;
        escapeHeading = null;
        equippingArmor = false;
        smeltCraftingFuelPlanks = false;
        placedTablePos = null;
        placedFurnacePos = null;
        smeltLoaded = false;
        smeltCollecting = false;
        smeltCraftingFuelPlanks = false;
        smeltReadyTick = -1;
        smeltInputItem = null;
        smeltOutputItem = null;
        recoveringWorkstation = false;
        workstationToRecover = null;
        workstationRecoverTicks = 0;
        workstationOpenStuckTicks = 0;
        branchWaypoint = null;
        branchLegSegments = 0;
        descentLateralTicks = 0;
        exitCaveTicks = 0;
        route.clear();
        gui.abort();
        blacklistedTargets.clear();
        ignoredDrops.clear();
        dropChaseCounts.clear();
        autoTorchSessionActive = false;
        pendingDropSlots = null;
        pendingDropAimTicks = 0;
        useItemAttemptTicks = 0;
        smeltDryRetryTicks = 0;
        lastHeadingBadFlipTick = -100;
        headingBadFlipStreak = 0;
        resetSurfaceWork();
        dropChaseEntityId = -1;
        dropChaseTicks = 0;
        noMineProgressTicks = 0;
        waterFillAimStableTicks = 0;
        waterFillCooldownTicks = 0;
        waterFillStuckTicks = 0;
        placedGravelPos = null;
        lavaSurveyTicks = 0;
        lavaSurveyTarget = null;
        lavaSurveyTargetTicks = 0;
        visitedLavaRimSpots.clear();
        climbTicksSpent = 0;
        climbBestY = Integer.MIN_VALUE;
        climbLastProgressTick = 0;
        surfaceClimbDetourTicks = 0;
        surfaceClimbDetourTarget = null;
        surfaceClimbDetourOrigin = null;
        surfaceClimbNextDetourTick = 0;
        exploredSurfaceSectors.clear();
        exploredSurfaceRegions.clear();
        localTaskFailureCooldownUntil.clear();
        exploreClimbCooldownUntilTick = 0;
        safeDescentCooldownUntilTick = 0;
        lastExploredSectorKey = Long.MIN_VALUE;
        lastExploredRegionKey = Long.MIN_VALUE;
        surfaceMacroHeadingSet = false;
        onIslandLikely = false;
        islandConfinedTicks = 0;
        caveLightTarget = null;
        caveLightTargetTicks = 0;
        ticksInExploredSector = 0;
        exploreProgressAnchor = null;
        exploreAnchorTicks = 0;
        exploreAnchorStalls = 0;
        pitAnchorPos = null;
        pitConfinedTicks = 0;
        lastChoppedLogPos = null;
        lastLogMiningFallbackTarget = null;
        portalRetryAfterTick = 0;
        if (descent != null) descent.resetForLife();
        if (caves != null) caves.resetForLife();
        if (portal != null) portal.resetForLife();
    }

    void setSafeExcavationMode(boolean safe) { this.safeExcavationMode = safe; }
    boolean isSafeExcavationMode() { return safeExcavationMode; }
    String statusText() { return statusText; }
    Task activeTask() { return active; }
    List<Task> queuedTasks() { return new ArrayList<>(queue); }
    List<TaskReceipt> recentReceipts() { return new ArrayList<>(recentReceipts); }
    int rockBrokenCount() { return rockBrokenCount; }
    int soilBlocksBroken() { return soilBlocksBroken; }
    BlockPos activeSmeltFurnacePos() { return smeltLoaded ? placedFurnacePos : null; }
    int activeSmeltRemainingTicks(int currentTick) { return smeltLoaded ? Math.max(0, smeltReadyTick - currentTick) : 0; }

    void attachMonitors(DeathMemory deathMemory, ProgressMonitor progressMonitor) {
        this.deathMemory = deathMemory;
        this.progressMonitor = progressMonitor;
    }

    void attachTracer(BehaviorTracer tracer) {
        this.tracer = tracer;
    }

    void setModelControlled(boolean modelControlled) {
        this.modelControlled = modelControlled;
    }

    boolean isModelControlled() {
        return modelControlled;
    }

    /** Accept a new macro plan from the asynchronous LLM strategist without stalling! */
    void applyModelPlan(List<Task> tasks, boolean replaceQueue, Boolean safeMode, SafeDescent.Method descentMethod, int currentTick) {
        this.modelControlled = true;
        if (progressMonitor != null) progressMonitor.acknowledgePlanApplied(currentTick);
        if (safeMode != null) this.safeExcavationMode = safeMode;
        if (descent != null && descentMethod != null) {
            descent.setPreferredMethod(descentMethod);
        }
        if (tasks == null || tasks.isEmpty()) return;
        int startIndex = 0;
        if (replaceQueue) {
            queue.clear();
            // Interrupt active task cleanly when strategist explicitly replaces the queue
            // (never abort mid-GUI click, loaded furnace, or mid-air/mid-descent maneuver!)
            boolean descentBusy = descent != null && descent.isActivelyDescending();
            boolean portalBusy = portal != null && portal.isActive();
            if (active != null) {
                Task firstNew = tasks.get(0);
                boolean sameActive = active.kind() == firstNew.kind()
                    && java.util.Objects.equals(active.target(), firstNew.target())
                    && java.util.Objects.equals(active.pos(), firstNew.pos());
                double targetDistSq = (activeTargetBlock != null && client.player != null)
                    ? client.player.getBlockPos().getSquaredDistance(activeTargetBlock)
                    : Double.POSITIVE_INFINITY;
                float playerHp = client.player != null ? client.player.getHealth() : 20.0f;
                boolean preserveLockedResource = shouldPreserveLockedResourceTask(
                    active.kind(), activeTargetBlock != null, firstNew.kind(), playerHp, targetDistSq);
                if (sameActive) {
                    // Already executing this exact task — avoid duplicating it at the head of queue!
                    startIndex = 1;
                } else if (preserveLockedResource || preserveSurfaceWork(firstNew, currentTick)
                        || camp.committed()) {
                    // Active resource task already locked onto a visible target (e.g. approaching/chopping a tree)
                    // during the LLM's async latency — let it grab the target instead of letting a stale explore/navigate yank it away!
                    if (tracer != null) {
                        tracer.event("plan_preserved_active",
                            "active", active.kind().name().toLowerCase(),
                            "incoming", firstNew.kind().name().toLowerCase());
                    }
                } else if (!gui.isBusy() && !smeltLoaded && !descentBusy && !portalBusy) {
                    finishActive("replaced", "superseded by model plan", currentTick);
                }
            }
        }
        for (int i = startIndex; i < tasks.size(); i++) {
            if (queue.size() < 8) queue.addLast(tasks.get(i));
        }
    }

    com.google.gson.JsonObject campState(int tick) { return camp.describe(tick); }

    private void applyFloodPivot(ClientPlayerEntity player, int tick) {
        int pivot = reflexes.flood.takePivot();
        if (pivot < 0) return;
        route.clear();
        route.clearStairHint();
        resetMiningFace();
        replanCooldown = 0;
        branchDirIndex = pivot;
        branchWaypoint = null;
        descentLateralTicks = 160;
        exploreClimbingOut = false;
        pitConfinedTicks = 0;
        exploreClimbCooldownUntilTick = tick + 200;
        if (activeTargetBlock != null && reflexes.flood.protects(activeTargetBlock)) activeTargetBlock = null;
        surfaceClimbDetourOrigin = player.getBlockPos();
        Direction heading = switch (pivot) {
            case 0 -> Direction.EAST;
            case 1 -> Direction.SOUTH;
            case 2 -> Direction.WEST;
            default -> Direction.NORTH;
        };
        exploreHeadingRad = Math.atan2(heading.getOffsetZ(), heading.getOffsetX());
        surfaceClimbDetourTarget = surfaceClimbDetourOrigin.offset(heading, 12);
        surfaceClimbDetourTicks = 200;
        surfaceClimbNextDetourTick = tick + 200;
    }

    private void tickCamp(ClientPlayerEntity player, int tick) {
        if (!camp.committed()) {
            route.clear();
            camp.begin(active, tick);
        }
        Camp.Result result = camp.tick(player, tick);
        statusText = camp.status();
        if (result != Camp.Result.RUNNING) {
            finishActive(result == Camp.Result.COMPLETED ? "completed" : "failed", statusText, tick);
        } else if (camp.destination() != null) {
            BlockPos destination = camp.destination();
            var nav = navigateToward(player, Pathfinder.Goal.near(destination, camp.pickupPending() ? 0.5 : 1.65),
                Pathfinder.Options.surface(scaffoldCount(player), player.getHealth() > 10f), tick);
            if (nav == RouteExecutor.Status.STUCK) {
                camp.cancel();
                finishActive("failed", "no safe route to remembered camp", tick);
            }
        } else {
            route.clear();
        }
    }

    static boolean backtracksIntoThreat(Vec3d heading, int elapsed, double dx, double dz) {
        if (heading == null || elapsed >= 300) return false;
        double along = heading.x * dx + heading.z * dz;
        return along < -1.5 && along * along > 0.16 * (dx * dx + dz * dz);
    }

    private boolean behindRetreat(BlockPos feet, BlockPos target) {
        return target != null && backtracksIntoThreat(escapeHeading, lastTick - escapedAt,
            target.getX() - feet.getX(), target.getZ() - feet.getZ());
    }

    private boolean continueAfterFlight(ClientPlayerEntity player, ClientWorld world, int tick) {
        Vec3d heading = reflexes.consumeRetreatHeading(tick);
        if (heading != null) {
            escapeHeading = heading;
            escapedAt = tick;
            route.clear();
            route.clearStairHint();
            replanCooldown = 0;
            exploreClimbingOut = false;
            exploreStuckTicks = pitConfinedTicks = 0;
            canopyExit = null;
            hunt.release();
            activeTargetBlock = lastChoppedLogPos = lastLogMiningFallbackTarget = null;
            logTargetTicks = 0;
            resetMiningFace();
            exploreHeadingRad = surfaceMacroHeadingRad = Math.atan2(heading.z, heading.x);
            surfaceMacroHeadingSet = true;
        }
        if (escapeHeading == null || tick - escapedAt >= 300 || smeltLoaded || recoveringWorkstation
                || descent.isActivelyDescending() || portal.isActive() || client.currentScreen != null) return false;
        Task work = active != null ? active : queue.peekFirst();
        if (work != null) {
            switch (work.kind()) {
                case GATHER_WOOD, MINE_STONE, MINE_ORE, EXPLORE, EXPLORE_CAVE, NAVIGATE,
                     GATHER_BLOCK, GATHER_FLINT, HUNT_ENTITY, COLLECT_DROPS -> { }
                default -> { return false; }
            }
            if (work.kind() == TaskKind.NAVIGATE && behindRetreat(player.getBlockPos(), work.pos())) {
                if (active == null) active = queue.pollFirst();
                finishActive("partial", "waypoint leads back toward pursuers", tick);
            }
        }
        if (tick - escapedAt >= 100) return false;
        exploreForResources(player, world, tick, "leaving the pursuit area");
        return true;
    }

    void tick(int currentTick) {
        var player = client.player;
        var world = client.world;
        if (player == null || world == null || !player.isAlive()) return;
        lastTick = currentTick;
        if (replanCooldown > 0) replanCooldown--;

        // 0. If GUI hands are currently active (crafting/furnace/hotbar swap/inventory triage), let GUI finish smoothly!
        if (gui.isBusy()) {
            gui.tick();
            statusText = "using inventory/workstation";
            return;
        }
        if (equippingArmor) {
            equippingArmor = false;
            if (gui.state() == GuiHands.State.FAILED) nextEquipTick = currentTick + 120;
            gui.acknowledgeDone();
        }
        // 0a. Close any stray container/workstation screen opened accidentally (e.g. pillaring/placing on a crafting table)
        //     so Motor.applyKeys() never freezes movement indefinitely — while preserving intentionally open crafting sessions!
        Task upcomingTask = active != null ? active : queue.peekFirst();
        boolean expectsWorkstationScreen = autoTorchSessionActive
            || camp.committed()
            || (upcomingTask != null
                && (upcomingTask.kind() == TaskKind.CRAFT || upcomingTask.kind() == TaskKind.SMELT
                    || upcomingTask.kind() == TaskKind.INTERACT_BLOCK));
        if (!expectsWorkstationScreen && client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?>) {
            player.closeHandledScreen();
            client.setScreen(null);
            return;
        }
        if (waterFillCooldownTicks > 0) waterFillCooldownTicks--;
        if (descent.ownsDescentMovement()) {
            if (active != null && active.kind() == TaskKind.DESCEND_DROP) {
                tickDescendDrop(player, world, currentTick);
            } else {
                var result = descent.tickActiveDescent(player, world, currentTick);
                statusText = descent.statusText();
                if (result != SafeDescent.RunStatus.RUNNING) {
                    route.clear();
                    safeDescentCooldownUntilTick = currentTick + 80;
                }
            }
            return;
        }
        applyFloodPivot(player, currentTick);
        if (camp.committed() && active != null) {
            tickCamp(player, currentTick);
            return;
        }
        if (player.isSleeping()) return;
        if (continueAfterFlight(player, world, currentTick)) return;
        if (currentTick >= nextEquipTick && client.currentScreen == null && !motor.isMining()
                && !player.isUsingItem() && player.isOnGround() && !player.isTouchingWater()
                && !route.isMidPillar() && !smeltLoaded && !portal.isActive()
                && gui.state() == GuiHands.State.IDLE && perception.visibleHostiles().isEmpty()) {
            nextEquipTick = currentTick + 20;
            if (ArmorKit.tryEquip(player, gui)) {
                equippingArmor = true;
                statusText = "equipping armor";
                return;
            }
        }

        // Track soil/gravel breaking while mining so we anticipate crafting a shovel when digging through earth!
        // Also move a carried backpack shovel into the hotbar automatically once we start digging soil/gravel/sand.
        if (motor.isMining() && client.crosshairTarget instanceof net.minecraft.util.hit.BlockHitResult bhr
                && bhr.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK
                && world.getBlockState(bhr.getBlockPos()).isIn(BlockTags.SHOVEL_MINEABLE)) {
            if (motor.breakingProgress() > 0.72f && currentTick % 6 == 0) {
                soilBlocksBroken++;
            }
            if (hasShovel(player) && !gui.isBusy() && client.currentScreen == null) {
                boolean shovelInHotbar = false;
                for (int i = 0; i < 9; i++) {
                    if (player.getInventory().getStack(i).getItem() instanceof ShovelItem) {
                        shovelInHotbar = true;
                        break;
                    }
                }
                if (!shovelInHotbar) {
                    gui.startHotbarSwap(st -> st.getItem() instanceof ShovelItem);
                }
            }
        }

        // 0b. If we are turning away to discard inventory clutter behind us (so we don't immediately re-pickup
        //     thrown cobblestone/deepslate on the very next step down a staircase!), finish the brief turn first.
        if (pendingDropSlots != null && !pendingDropSlots.isEmpty()) {
            if (client.currentScreen != null || !perception.visibleHostiles().isEmpty()) {
                pendingDropSlots = null;
                pendingDropAimTicks = 0;
            } else {
                pendingDropAimTicks++;
                motor.lookAtAngles(pendingDropAimYaw, -16.0f, Motor.LookMode.NORMAL);
                double yawErr = Math.abs(net.minecraft.util.math.MathHelper.wrapDegrees(pendingDropAimYaw - player.getYaw()));
                if (yawErr <= 18.0 || pendingDropAimTicks >= 16) {
                    List<Integer> drops = pendingDropSlots;
                    pendingDropSlots = null;
                    pendingDropAimTicks = 0;
                    lastAutoTriageTick = currentTick;
                    gui.startDropSlots(drops);
                    gui.tick();
                }
                statusText = "clearing cluttered inventory";
                return;
            }
        }

        // 0c. Automatic inventory clutter protection: if <= 2 free slots remain during safe non-critical tasks,
        //     turn briefly behind travel direction and discard low-value junk / excess stacks in ONE session!
        boolean criticalBusy = active != null && (active.kind() == TaskKind.CAST_PORTAL
            || active.kind() == TaskKind.DESCEND_DROP
            || active.kind() == TaskKind.CRAFT
            || active.kind() == TaskKind.SMELT
            || active.kind() == TaskKind.CLEAR_INVENTORY);
        if (!criticalBusy && client.currentScreen == null && currentTick - lastAutoTriageTick >= 240
                && InventoryTriage.isCluttered(player)) {
            List<Integer> drops = InventoryTriage.chooseSlotsToDiscard(player, goal, 7);
            if (!drops.isEmpty()) {
                startTurnAwayDrop(player, drops);
                statusText = "clearing cluttered inventory";
                return;
            }
        }

        // 0d. Automatic 2x2 torch crafting when entering pitch-dark underground/mountain caves with coal + wood:
        //     batches planks -> sticks -> torches inside ONE single InventoryScreen open!
        if (autoTorchSessionActive && gui.state() == GuiHands.State.DONE) {
            gui.acknowledgeDone();
        } else if (autoTorchSessionActive && gui.state() == GuiHands.State.FAILED) {
            gui.abort();
            autoTorchSessionActive = false;
            lastAutoTorchTick = currentTick;
        }
        boolean autoTorchScreenOk = client.currentScreen == null
            || (autoTorchSessionActive && client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.InventoryScreen);
        if (!criticalBusy && autoTorchScreenOk
                && (autoTorchSessionActive || currentTick - lastAutoTorchTick >= 120)
                && world.getLightLevel(net.minecraft.world.LightType.SKY, player.getBlockPos()) == 0
                && world.getLightLevel(net.minecraft.world.LightType.BLOCK, player.getBlockPos()) <= 3
                && GuiHands.countItem(player, Items.TORCH) == 0
                && (GuiHands.countItem(player, Items.COAL) + GuiHands.countItem(player, Items.CHARCOAL)) >= 1) {
            int sticks = GuiHands.countItem(player, Items.STICK);
            int planks = GuiHands.countPlanks(player);
            int logs = GuiHands.countLogs(player);
            if (sticks >= 1) {
                lastAutoTorchTick = currentTick;
                autoTorchSessionActive = false;
                int batch = Math.min(2, Math.min(sticks, GuiHands.countItem(player, Items.COAL) + GuiHands.countItem(player, Items.CHARCOAL)));
                if (gui.startCraft(GuiHands.RecipeId.TORCH, Math.max(1, batch), false)) {
                    gui.tick();
                    statusText = "crafting torches for dark tunnel";
                    return;
                }
            } else if (planks >= 2) {
                autoTorchSessionActive = true;
                if (gui.startCraft(GuiHands.RecipeId.STICK, 1, true)) {
                    gui.tick();
                    statusText = "crafting sticks for torches";
                    return;
                }
            } else if (logs >= 1) {
                autoTorchSessionActive = true;
                if (gui.startCraft(GuiHands.RecipeId.PLANKS, 1, true)) {
                    gui.tick();
                    statusText = "crafting planks for torches";
                    return;
                }
            } else if (autoTorchSessionActive) {
                autoTorchSessionActive = false;
                gui.closeOpenScreen();
            }
        } else if (autoTorchSessionActive) {
            autoTorchSessionActive = false;
            gui.closeOpenScreen();
        }

        // 1. Always pick up reachable valuable dropped items right next to us (<= 6m, cumulative cap so jumping never resets it!)
        //    Also collect drops while a furnace is actively smelting with >5s left (so drops from smelt chores never pile up!).
        if (active != null) activeTicks++;
        if (continueMiningFace(player, world, currentTick)) return;
        boolean allowDropPickup = active == null
            || (active.kind() != TaskKind.CRAFT
                && active.kind() != TaskKind.DESCEND_DROP
                && active.kind() != TaskKind.CAST_PORTAL
                && (active.kind() != TaskKind.SMELT
                    || (smeltLoaded && !smeltCollecting && client.currentScreen == null && currentTick < smeltReadyTick - 100)));
        if (allowDropPickup) {
            ItemEntity nearbyValuable = findNearbyValuableDrop(player, 6.0);
            if (nearbyValuable != null) {
                int eid = nearbyValuable.getId();
                boolean highValue = isHighValueDrop(nearbyValuable.getStack().getItem());
                int maxChase = highValue ? 80 : 42;
                int total = dropChaseCounts.getOrDefault(eid, 0) + 1;
                dropChaseCounts.put(eid, total);
                if (total > maxChase || player.distanceTo(nearbyValuable) < 0.75) {
                    ignoredDrops.add(eid);
                    route.clear();
                } else if (total > 10 || player.horizontalCollision || !safeDirectPickup(player, nearbyValuable)) {
                    // Drop may sit behind a furnace/table or inside a 1-block mining pocket:
                    // walk around obstacles first, and only dig if high-value & no walkable detour exists!
                    boolean allowDig = highValue && total > 24;
                    Pathfinder.Options opts = allowDig
                        ? Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, safeExcavationMode)
                        : Pathfinder.Options.surface(scaffoldCount(player), player.getHealth() > 10f);
                    RouteExecutor.Status dst = navigateToward(player, Pathfinder.Goal.near(nearbyValuable.getBlockPos(), 0.5), opts, currentTick);
                    statusText = "retrieving " + nearbyValuable.getStack().getItem().getName().getString();
                    if (dst == RouteExecutor.Status.STUCK) {
                        if (!allowDig && highValue) {
                            route.clear();
                            replanCooldown = 0;
                            dropChaseCounts.put(eid, Math.max(total, 25));
                        } else {
                            ignoredDrops.add(eid);
                            route.clear();
                        }
                    }
                    return;
                } else {
                    motor.moveToward(nearbyValuable.getPos(), false, player.horizontalCollision, false, miningFace.last() == null);
                    statusText = "picking up " + nearbyValuable.getStack().getItem().getName().getString();
                    return;
                }
            }
        }

        // 2. If we finished crafting/smelting and want to pick up our temporary workstation, recover it cleanly
        //    (and step over to pick up its dropped item entity so we never abandon our crafting table/furnace!)
        if (recoveringWorkstation && workstationToRecover != null) {
            workstationRecoverTicks++;
            BlockState st = world.getBlockState(workstationToRecover);
            if (workstationRecoverTicks > 140) {
                recoveringWorkstation = false;
                workstationToRecover = null;
                workstationRecoverTicks = 0;
                route.clear();
            } else if (st.isAir() || (!st.isOf(Blocks.CRAFTING_TABLE) && !st.isOf(Blocks.FURNACE))) {
                ItemEntity wsDrop = findNearbyWorkstationDrop(workstationToRecover);
                if (wsDrop != null && workstationRecoverTicks <= 125) {
                    motor.moveToward(wsDrop.getPos(), false, player.horizontalCollision, false, true);
                    statusText = "collecting recovered workstation";
                    return;
                }
                recoveringWorkstation = false;
                workstationToRecover = null;
                workstationRecoverTicks = 0;
                route.clear();
            } else if (player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(workstationToRecover)) <= Motor.REACH_SQ
                    && motor.findAimPoint(workstationToRecover) != null) {
                motor.mineBlock(workstationToRecover, true);
                statusText = "picking up workstation";
                return;
            } else {
                boolean closeOccluded = player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(workstationToRecover)) <= 3.8 * 3.8;
                Pathfinder.Goal recGoal = closeOccluded
                    ? Pathfinder.Goal.near(workstationToRecover, 1.45)
                    : Pathfinder.Goal.interactReach(workstationToRecover, 3.4);
                RouteExecutor.Status recSt = navigateToward(player, recGoal,
                    Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true), currentTick);
                if (recSt == RouteExecutor.Status.STUCK || recSt == RouteExecutor.Status.COMPLETE) {
                    BlockPos blocker = findSafeOccludingBlock(player, world, workstationToRecover);
                    if (blocker != null) {
                        motor.mineBlock(blocker, true, false);
                        statusText = "clearing view to workstation";
                        return;
                    }
                    if (recSt == RouteExecutor.Status.STUCK) {
                        recoveringWorkstation = false;
                        workstationToRecover = null;
                        workstationRecoverTicks = 0;
                        route.clear();
                    }
                }
                statusText = "approaching workstation to recover";
                return;
            }
        }

        // 3. Dequeue next task or pick smart local continuity step (ZERO pauses!)
        if (active == null) {
            active = nextCampChore(player, currentTick);
            if (active == null) active = queue.pollFirst();
            if (active == null) {
                active = planNextLocalTask(player);
            }
            if (active != null) active = admitSurfaceTask(active, player, world, currentTick);
            activeTicks = 0;
            activeTargetBlock = null;
            smeltLoaded = false;
            smeltCollecting = false;
            smeltInputItem = null;
            smeltOutputItem = null;
            workstationOpenStuckTicks = 0;
            branchWaypoint = null;
            branchLegSegments = 0;
            if (!reflexes.flood.near(player.getBlockPos())) descentLateralTicks = 0;
            climbTicksSpent = 0;
            climbBestY = player.getBlockY();
            climbLastProgressTick = currentTick;
            if (!reflexes.flood.near(player.getBlockPos())) {
                surfaceClimbDetourTicks = 0;
                surfaceClimbDetourTarget = null;
                surfaceClimbDetourOrigin = null;
                surfaceClimbNextDetourTick = currentTick + 140;
            }
            route.clear();
        }

        if (active == null) {
            statusText = "goal complete";
            return;
        }

        if (isSurfaceSeekingTask(active.kind()) && isUndergroundOrRoofed(player, world)) {
            int curY = player.getBlockY();
            if (curY > climbBestY) {
                climbBestY = curY;
                climbLastProgressTick = currentTick;
            }
            if (currentTick - climbLastProgressTick <= CLIMB_STALL_WINDOW_TICKS
                    && climbTicksSpent < MAX_CLIMB_EXTENSION_TICKS) {
                climbTicksSpent++;
            }
        }

        int maxTicks = maxTaskTicks(active.kind(), perception.isDiagnosticRevealOres());
        if (effectiveActiveTicks(activeTicks, climbTicksSpent) > maxTicks) {
            if (descent != null && descent.isActivelyDescending()) descent.clearActive();
            if (portal != null && portal.isActive()) portal.clearActive();
            finishActive("timeout", "task exceeded time limit", currentTick);
            return;
        }

        // 3b. Never stay stranded underground without a pickaxe while carrying stone + wood for a replacement!
        if (active.kind() != TaskKind.CRAFT && active.kind() != TaskKind.SMELT
                && active.kind() != TaskKind.CLEAR_INVENTORY && active.kind() != TaskKind.BUILD_SHELTER
                && isUndergroundOrRoofed(player, world)
                && bestPickaxeTier(player) < 1
                && canCraftStonePickaxeNow(player)
                && !isLocalTaskOnCooldown(TaskKind.CRAFT, "stone_pickaxe", currentTick)) {
            Task resume = active;
            if (queue.isEmpty() || !queue.peekFirst().id().equals(resume.id())) {
                queue.addFirst(resume);
            }
            queue.addFirst(new Task("local-repick-" + currentTick, TaskKind.CRAFT, "stone_pickaxe", 1, null, true, "local"));
            finishActive("partial", "crafting replacement stone pickaxe", currentTick);
            return;
        }

        // 3c. Universal Tier-1 anti-stall / loop escape (from ProgressMonitor) before executing active task!
        if (progressMonitor != null && progressMonitor.latest().localEscapeDue()
                && active.kind() != TaskKind.CRAFT && active.kind() != TaskKind.SMELT
                && active.kind() != TaskKind.CAST_PORTAL && active.kind() != TaskKind.DESCEND_DROP) {
            var snap = progressMonitor.latest();
            progressMonitor.recordLocalEscapeHandled(player.getBlockPos(), snap.diagnosis(), currentTick);
            if (activeTargetBlock != null) {
                blacklistedTargets.add(activeTargetBlock);
                activeTargetBlock = null;
            }
            route.clear();
            replanCooldown = 0;
            surfaceClimbDetourTicks = 0;
            surfaceClimbDetourTarget = null;
            branchDirIndex = (branchDirIndex + 1) & 3;
            exploreHeadingRad = pickBestDryHeading(player, world, exploreHeadingRad + Math.PI * 0.72, true);
            exploreFallbackUntilTick = currentTick + 90;
        }

        // 3d. Generalized opportunistic nearby resource grab (NOT hardcoded to food only!):
        //     When safe during traversal/gathering, grab arm's-reach chests/barrels, exposed valuable ores
        //     (diamond/gold/iron/coal with suitable pickaxe), still water with an empty bucket, wood if nearly woodless,
        //     or nearby berries/food animals when low on food!
        if (tryOpportunisticNearbyResource(player, world, currentTick)) {
            return;
        }

        if (tickSurfaceTravel(player, world, currentTick)) return;
        // 4. Execute active task!
        switch (active.kind()) {
            case GATHER_WOOD -> tickGatherWood(player, world, currentTick);
            case MINE_STONE -> tickMineStone(player, world, currentTick);
            case MINE_ORE -> tickMineOre(player, world, currentTick);
            case CRAFT -> tickCraft(player, world, currentTick);
            case SMELT -> tickSmelt(player, world, currentTick);
            case GATHER_FOOD -> tickGatherFood(player, world, currentTick);
            case GATHER_FLINT -> tickGatherFlint(player, world, currentTick);
            case FILL_WATER -> tickFillWater(player, world, currentTick);
            case CLEAR_INVENTORY -> tickClearInventory(player, world, currentTick);
            case DIG_DOWN -> tickDigDown(player, world, currentTick);
            case DESCEND_DROP -> tickDescendDrop(player, world, currentTick);
            case EXPLORE_CAVE -> tickExploreCave(player, world, currentTick);
            case CAST_PORTAL -> tickCastPortal(player, world, currentTick);
            case EXPLORE -> tickExplore(player, world, currentTick);
            case NAVIGATE -> tickNavigate(player, world, currentTick);
            case COLLECT_DROPS -> tickCollectDrops(player, world, currentTick);
            case BUILD_SHELTER -> tickBuildShelter(player, world, currentTick);
            case GATHER_BLOCK -> tickGatherBlock(player, world, currentTick);
            case HUNT_ENTITY -> tickHuntEntity(player, world, currentTick);
            case PLACE_BLOCK -> tickPlaceBlock(player, world, currentTick);
            case INTERACT_BLOCK -> tickInteractBlock(player, world, currentTick);
            case USE_ITEM -> tickUseItem(player, world, currentTick);
            case RECOVER_ITEMS -> tickRecoverItems(player, world, currentTick);
            case CAMP, SLEEP -> tickCamp(player, currentTick);
        }
    }

    // ===================== TASK IMPLEMENTATIONS =====================

    private void tickGatherWood(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        int targetLogs = Math.max(1, active.count());
        int haveLogs = GuiHands.countLogs(player);
        int haveWoodEquiv = haveLogs + GuiHands.countPlanks(player) / 4;
        if (haveLogs >= targetLogs || (active.source().equals("local") && haveWoodEquiv >= targetLogs)) {
            finishActive("completed", "gathered " + haveLogs + " logs", currentTick);
            return;
        }
        // If carrying an axe in the backpack, move it into the hotbar so we never chop bare-handed while owning an axe!
        if (hasAxe(player) && !ensureToolInHotbar(player, st -> st.getItem() instanceof net.minecraft.item.AxeItem)) {
            statusText = "moving axe to hotbar";
            return;
        }

        // If standing on top of a tree canopy (e.g. dark oak forest roof spawn), drop safely to the forest floor first!
        BlockPos feet = player.getBlockPos();
        if (world.getBlockState(feet.down()).getBlock() instanceof LeavesBlock) {
            BlockPos immediateLog = findImmediateReachableLog(player, world);
            if (immediateLog != null) {
                motor.mineBlock(immediateLog, true, false);
                statusText = "chopping canopy log";
                return;
            }
            if (descendFromTreeCanopy(player, world)) {
                statusText = "descending from tree canopy";
                return;
            }
        }
        boolean underground = isUndergroundOrRoofed(player, world);
        if (currentTick < exploreFallbackUntilTick && !underground) {
            activeTargetBlock = null;
            exploreForResources(player, world, currentTick, "repositioning for reachable trees");
            return;
        }
        if (activeTargetBlock == null || !world.getBlockState(activeTargetBlock).isIn(BlockTags.LOGS)) {
            BlockPos prev = activeTargetBlock;
            activeTargetBlock = findBestLogTarget(player, world);
            if (!Objects.equals(prev, activeTargetBlock)) {
                logTargetTicks = 0;
                route.clear();
            }
        }

        if (activeTargetBlock == null) {
            // If underground inside a cave/tunnel/pocket, climb/staircase back up to the surface instead of walking into walls!
            // Never try to climb straight up while floating in sea-level water under a coastal cliff overhang: swim out first!
            if (underground && !(player.isTouchingWater() && feet.getY() >= 60)) {
                if (currentTick < exploreFallbackUntilTick) {
                    exploreForResources(player, world, currentTick, "seeking cavern exit for wood");
                    return;
                }
                Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
                int surfaceY = Math.max(feet.getY() + 8, 66);
                RouteExecutor.Status cst = navigateToward(player, Pathfinder.Goal.climbToY(surfaceY), opts, currentTick);
                statusText = "climbing to surface for wood";
                if (cst == RouteExecutor.Status.STUCK && !hasAnyPickaxe(player)) {
                    // Trapped bare-handed in a stone tunnel/dead-end: allow emergency bare-handed pillar/step escape!
                    route.clear();
                    replanCooldown = 0;
                    RouteExecutor.Status esc = navigateToward(player, Pathfinder.Goal.climbToY(surfaceY),
                        opts.withBareHandedEscape(), currentTick);
                    if (esc == RouteExecutor.Status.RUNNING) {
                        statusText = "punching out to surface for wood";
                        return;
                    }
                    cst = esc;
                }
                if (cst == RouteExecutor.Status.STUCK) {
                    // Walk continuously along floor for 50 ticks to find a dirt slope or cave exit (never 1-of-7 tick stall!)
                    route.clear();
                    replanCooldown = 0;
                    exploreFallbackUntilTick = currentTick + 50;
                    exploreForResources(player, world, currentTick, "seeking ravine exit for wood");
                }
                return;
            }
            // If we spotted distant tree leaves (up to render-distance vantage range), navigate straight toward them
            // via surface A* instead of handing off to exploreForResources (which could turn away from uphill groves)!
            BlockPos leaves = perception.nearestObserved(perception.observedLeaves(), feet, 120.0, blacklistedTargets);
            if (leaves != null && !behindRetreat(feet, leaves)) {
                double leafDistSq = leaves.getSquaredDistance(feet);
                if (leafDistSq <= 36.0) {
                    // Already right next to this leaf canopy and still zero logs visible — it's an already-chopped floating canopy!
                    blacklistNearbyObserved(perception.observedLeaves(), leaves, 5, 6);
                } else {
                    RouteExecutor.Status lst = navigateToward(player, Pathfinder.Goal.near(leaves, 5.0),
                        Pathfinder.Options.surface(scaffoldCount(player), player.getHealth() > 10f), currentTick);
                    statusText = "heading toward visible trees";
                    if (lst != RouteExecutor.Status.STUCK) {
                        return;
                    }
                    blacklistNearbyObserved(perception.observedLeaves(), leaves, 4, 6);
                    route.clear();
                }
            }
            // Smoothly look around & walk over dry land to spot trees!
            exploreForResources(player, world, currentTick, "searching for trees");
            return;
        }

        // Never float or submerge in water while chopping riverbank wood; do NOT wipe A* coastal swim routes to distant trees!
        double logEyeDistSq = player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(activeTargetBlock));
        if (player.isSubmergedInWater()
                || (logEyeDistSq <= 6.0 * 6.0 && player.isTouchingWater()
                    && (!player.isOnGround() || findNearestDryShore(player, world) != null))) {
            clearRouteForExplore();
            exploreForResources(player, world, currentTick, "getting onto dry land before chopping wood");
            return;
        }

        // Check if log is directly within reach!
        if (logEyeDistSq <= Motor.REACH_SQ) {
            logTargetTicks = 0;
            if (motor.findAimPoint(activeTargetBlock) == null) {
                BlockPos occluder = findSafeOccludingBlock(player, world, activeTargetBlock);
                if (occluder != null) {
                    boolean cleared = motor.mineBlock(occluder, true, false);
                    statusText = "clearing leaves to reach trunk";
                    if (cleared || motor.breakingProgress() > 0.01f) {
                        noMineProgressTicks = 0;
                    } else if (++noMineProgressTicks > 45) {
                        blacklistedTargets.add(activeTargetBlock);
                        activeTargetBlock = null;
                        noMineProgressTicks = 0;
                        route.clear();
                    }
                    return;
                }
            }
            boolean broken = motor.mineBlock(activeTargetBlock, true, false);
            statusText = "chopping wood";
            if (broken) {
                BlockPos brokenPos = activeTargetBlock;
                lastChoppedLogPos = brokenPos.toImmutable();
                noMineProgressTicks = 0;
                // Immediately continue upward along the trunk we just exposed instead of abandoning the tree after 1 log!
                BlockPos above = brokenPos.up();
                if (above.getY() - feet.getY() <= 4
                        && world.getBlockState(above).isIn(BlockTags.LOGS)
                        && !blacklistedTargets.contains(above)
                        && (motor.findAimPoint(above) != null || findSafeOccludingBlock(player, world, above) != null)) {
                    activeTargetBlock = above;
                } else {
                    // Finished the reachable trunk: blacklist nearby floating leaves so exploration never loops back to them!
                    blacklistNearbyObserved(perception.observedLeaves(), brokenPos, 4, 6);
                    activeTargetBlock = null;
                }
            } else if (motor.breakingProgress() > 0.01f) {
                noMineProgressTicks = 0;
            } else if (++noMineProgressTicks > 45) {
                blacklistedTargets.add(activeTargetBlock);
                activeTargetBlock = null;
                noMineProgressTicks = 0;
                route.clear();
            }
            return;
        }
        noMineProgressTicks = 0;
        if (++logTargetTicks > 320) {
            blacklistNearbyObserved(perception.observedLogs(), activeTargetBlock, 3, 8);
            activeTargetBlock = null;
            logTargetTicks = 0;
            route.clear();
            exploreFallbackUntilTick = currentTick + 60;
            exploreForResources(player, world, currentTick, "seeking reachable trees");
            return;
        }

        // Navigate toward log (use mining pathfinder if underground OR inside a pit where surface route can't climb out!)
        Pathfinder.Options opts = underground
            ? Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true)
            : Pathfinder.Options.surface(scaffoldCount(player), player.getHealth() > 10f);
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.interactReach(activeTargetBlock, 3.6), opts, currentTick);
        statusText = "approaching tree";
        if (st == RouteExecutor.Status.COMPLETE) {
            if (!handleOccludedTargetComplete(player, world, activeTargetBlock, true, "clearing view to tree")) {
                activeTargetBlock = null;
            }
        } else if (st == RouteExecutor.Status.STUCK) {
            if (!underground && !Objects.equals(lastLogMiningFallbackTarget, activeTargetBlock)) {
                // Try mining fallback at most ONCE per log target so an unsolvable route never loops infinitely!
                lastLogMiningFallbackTarget = activeTargetBlock;
                replanCooldown = 0;
                RouteExecutor.Status esc = navigateToward(player, Pathfinder.Goal.interactReach(activeTargetBlock, 3.6),
                    Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true), currentTick);
                if (esc == RouteExecutor.Status.RUNNING) {
                    statusText = "climbing out toward tree";
                    return;
                }
            }
            lastLogMiningFallbackTarget = null;
            blacklistNearbyObserved(perception.observedLogs(), activeTargetBlock, 2, 8);
            activeTargetBlock = null;
            route.clear();
            if (++consecutivePlanFailures >= 3) {
                consecutivePlanFailures = 0;
                replanCooldown = 0;
                exploreFallbackUntilTick = currentTick + 60;
                if (!underground) {
                    exploreForResources(player, world, currentTick, "repositioning for reachable trees");
                }
            } else {
                replanCooldown = 1;
            }
        }
    }

    /** True if a sighted log should be considered reachable (never rejects trees standing uphill!). */
    static boolean isSelectableTreeLog(double horizDist, int dy, boolean hasObservedLogDirectlyBelow) {
        // Right beside a tree: skip unreachable floating branches >4 blocks straight overhead
        if (horizDist <= 3.5 && dy > 4) return false;
        // For distant trees, target the bottom of the trunk rather than upper canopy logs
        if (horizDist > 4.0 && hasObservedLogDirectlyBelow) return false;
        return true;
    }

    private BlockPos findBestLogTarget(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        // First check immediate reach for any observed log (including trunk below if on canopy!)
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (BlockPos pos : perception.observedLogs()) {
            if (behindRetreat(feet, pos)) continue;
            if (blacklistedTargets.contains(pos)) continue;
            // Verify if close enough to be in loaded memory
            if (pos.getSquaredDistance(feet) <= 25 && !world.getBlockState(pos).isIn(BlockTags.LOGS)) continue;
            int dy = pos.getY() - feet.getY();
            double horiz = Math.hypot(pos.getX() - feet.getX(), pos.getZ() - feet.getZ());
            if (!isSelectableTreeLog(horiz, dy, perception.observedLogs().contains(pos.down()))) continue;
            double waterPenalty = 0.0;
            outerWater:
            for (int wx = -1; wx <= 1; wx++) {
                for (int wz = -1; wz <= 1; wz++) {
                    for (int d = 0; d <= 3; d++) {
                        BlockState below = perception.getObserved(pos.getX() + wx, pos.getY() - d, pos.getZ() + wz);
                        if (below != null && !below.getFluidState().isEmpty()) {
                            waterPenalty = 26.0;
                            break outerWater;
                        }
                    }
                }
            }
            boolean sameTreeTrunk = lastChoppedLogPos != null
                && Math.abs(pos.getX() - lastChoppedLogPos.getX()) <= 1
                && Math.abs(pos.getZ() - lastChoppedLogPos.getZ()) <= 1
                && dy <= 4;
            double score = scoreLogTarget(Math.sqrt(pos.getSquaredDistance(feet)), dy, waterPenalty, sameTreeTrunk);
            if (score < bestScore) {
                bestScore = score;
                best = pos;
            }
        }
        return best;
    }

    static double scoreLogTarget(double dist, int dy, double waterPenalty, boolean sameTreeTrunk) {
        return dist + Math.abs(dy) * 1.1 + waterPenalty - (sameTreeTrunk ? 12.0 : 0.0);
    }

    private void tickMineStone(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        int targetStone = Math.max(1, active.count());
        int have = GuiHands.countStone(player);
        if (have >= targetStone) {
            finishActive("completed", "collected " + have + " cobblestone", currentTick);
            return;
        }

        // Ensure highest-tier carried pickaxe is in hotbar (never settle for wooden_pickaxe while stone/iron/diamond sits in backpack!)
        int bestPickTier = bestPickaxeTier(player);
        if (bestPickTier <= 0) {
            finishActive("failed", "no pickaxe carried", currentTick);
            return;
        }
        if (!ensureToolInHotbar(player, st -> pickaxeTier(st.getItem()) >= bestPickTier)) {
            return; // hotbar swap in progress
        }

        if (currentTick >= exploreFallbackUntilTick
                && (activeTargetBlock == null || !safeMineSite(player, activeTargetBlock)
                    || !isObservedStone(activeTargetBlock))) {
            BlockPos prev = activeTargetBlock;
            BlockPos requested = active.pos();
            activeTargetBlock = requested != null && isObservedStone(requested) && safeMineSite(player, requested)
                ? requested : findBestStoneTarget(player, world, null, false);
            if (!Objects.equals(prev, activeTargetBlock)) {
                route.clear();
            }
        }
        if (currentTick < exploreFallbackUntilTick) {
            activeTargetBlock = null;
        }

        if (activeTargetBlock != null) {
            if (player.isSubmergedInWater() || (player.isTouchingWater() && !player.isOnGround())) {
                clearRouteForExplore();
                exploreForResources(player, world, currentTick, "getting onto dry land before mining stone");
                return;
            }
            if (canAimAt(player, activeTargetBlock)) {
                workMineFace(player, world, activeTargetBlock, "mining stone");
                return;
            }
            boolean trySurfaceWalk = !isUndergroundOrRoofed(player, world)
                && activeTargetBlock.getSquaredDistance(player.getBlockPos()) > 5.0 * 5.0
                && activeTargetBlock.getY() >= player.getBlockY() - 8;
            Pathfinder.Options opts = trySurfaceWalk
                ? Pathfinder.Options.surface(scaffoldCount(player), player.getHealth() > 10f)
                : Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
            RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.interactReach(activeTargetBlock, 3.4), opts, currentTick);
            if (st == RouteExecutor.Status.STUCK && trySurfaceWalk) {
                replanCooldown = 0;
                route.clear();
                st = navigateToward(player, Pathfinder.Goal.interactReach(activeTargetBlock, 3.4),
                    Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true), currentTick);
            }
            statusText = "walking to stone";
            if (st == RouteExecutor.Status.COMPLETE) {
                clearMineOcclusion(player, world, activeTargetBlock);
            } else if (st == RouteExecutor.Status.STUCK) {
                blacklistNearbyObserved(perception.observedStone(), activeTargetBlock, 2, 2);
                activeTargetBlock = null;
                route.clear();
                if (++consecutivePlanFailures >= 3) {
                    consecutivePlanFailures = 0;
                    replanCooldown = 0;
                    exploreFallbackUntilTick = currentTick + 50;
                } else {
                    replanCooldown = 1;
                }
            }
            return;
        }

        // 2. No exposed stone spotted yet:
        //    First check if a nearby surface cave mouth/ravine is already in sight (walk around into it instead of digging dirt right beside it!)
        BlockPos feetPos = player.getBlockPos();
        if (!isUndergroundOrRoofed(player, world) && caves != null) {
            CaveExplorer.Entrance nearEnt = caves.pickBestSurfaceEntrance(feetPos);
            if (nearEnt != null && nearEnt.pos.getSquaredDistance(feetPos) <= 28.0 * 28.0
                    && nearEnt.pos.getSquaredDistance(feetPos) > 3.5 * 3.5) {
                RouteExecutor.Status est = navigateToward(player, Pathfinder.Goal.near(nearEnt.pos, 2.5),
                    Pathfinder.Options.surface(scaffoldCount(player), player.getHealth() > 10f), currentTick);
                statusText = "walking to nearby cave entrance for stone";
                if (est != RouteExecutor.Status.STUCK) {
                    return;
                }
                caves.markActiveEntranceExhausted(currentTick);
                route.clear();
            }
        }
        //    Avoid burning a wooden pickaxe through 30+ layers of actual Badlands terracotta!
        BlockState groundUnder = world.getBlockState(feetPos.down());
        boolean onHighTerracotta = bestPickaxeTier(player) == 1
            && groundUnder.isIn(BlockTags.TERRACOTTA)
            && activeTicks < 520;
        if (onHighTerracotta) {
            clearRouteForExplore();
            exploreForResources(player, world, currentTick, "scouting downhill for exposed stone");
            return;
        }
        // Ensure we're on DRY inland ground (not a waterlogged sea-level beach!) before digging a staircase down!
        if (dryInlandSeekTicks > 0) {
            dryInlandSeekTicks--;
            exploreForResources(player, world, currentTick, "moving inland to dry ground for stone");
            return;
        }
        if (isWetSurfaceSpot(player, world)) {
            dryInlandSeekTicks = 60;
            clearRouteForExplore();
            exploreForResources(player, world, currentTick, "moving to dry ground before digging");
            return;
        }
        Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
        int goalY = Math.min(player.getBlockY() - 6, 56);
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.reachY(goalY), opts, currentTick);
        statusText = "digging down to stone";
        if (st == RouteExecutor.Status.STUCK) {
            // Commit to walking inland for ~4.5s before retrying downward excavation so we leave wet/sandy shorelines cleanly!
            dryInlandSeekTicks = 90;
            route.clear();
            exploreForResources(player, world, currentTick, "seeking dry inland ground for stone");
        }
    }

    private void tickMineOre(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        Perception.OreKind oreKind = requestedOreKind();
        Item dropItem = switch (oreKind) {
            case COAL -> Items.COAL;
            case IRON -> Items.RAW_IRON;
            case DIAMOND -> Items.DIAMOND;
        };
        int have = GuiHands.countItem(player, dropItem);
        // For iron, also count smelted iron ingots + iron pickaxe if local check
        if (oreKind == Perception.OreKind.IRON) {
            have += GuiHands.countItem(player, Items.IRON_INGOT);
        }
        if (have >= active.count()) {
            // Same-vein work runs before drop collection; never extend the quota to an unrelated deposit.
            finishActive("completed", "collected " + have + " " + active.target(), currentTick);
            return;
        }

        // Verify required pickaxe tier is carried & in hotbar!
        int reqTier = switch (oreKind) {
            case COAL -> 1;    // wooden+
            case IRON -> 2;    // stone+
            case DIAMOND -> 3; // iron+
        };
        if (bestPickaxeTier(player) < reqTier) {
            if (reqTier <= 2 && canCraftStonePickaxeNow(player)) {
                Task resume = active;
                if (resume != null && (queue.isEmpty() || !queue.peekFirst().id().equals(resume.id()))) {
                    queue.addFirst(resume);
                }
                queue.addFirst(new Task("local-repick-" + currentTick, TaskKind.CRAFT, "stone_pickaxe", 1, null, true, "local"));
                finishActive("partial", "crafting replacement stone pickaxe", currentTick);
                return;
            }
            finishActive("failed", "need higher tier pickaxe for " + active.target(), currentTick);
            return;
        }
        if (!ensureToolInHotbar(player, st -> pickaxeTier(st.getItem()) >= reqTier)) {
            return; // hotbar swap in progress
        }
        // When mining diamonds, keep a stone pickaxe in hotbar too (if carried in backpack) to preserve iron pickaxe durability on deepslate!
        if (oreKind == Perception.OreKind.DIAMOND && GuiHands.countItem(player, Items.STONE_PICKAXE) > 0
                && motor.findHotbarItem(Items.STONE_PICKAXE) < 0) {
            if (!ensureToolInHotbar(player, st -> st.isOf(Items.STONE_PICKAXE))) {
                statusText = "moving stone pickaxe to hotbar";
                return;
            }
        }
        // If unassisted diamond branch-mining burns through our spare stone pickaxe and iron pickaxe is getting low,
        // pause cleanly to craft a fresh stone pickaxe from carried cobblestone + wood instead of breaking our iron pickaxe!
        if (oreKind == Perception.OreKind.DIAMOND && activeTargetBlock == null
                && GuiHands.countItem(player, Items.STONE_PICKAXE) == 0
                && canCraftStonePickaxeNow(player)
                && remainingIronPickDurability(player) < 90) {
            finishActive("partial", "crafting spare stone pickaxe to preserve iron pickaxe", currentTick);
            return;
        }

        // Keep torches in hotbar when underground so RouteExecutor can light dark tunnels
        if ((player.getBlockY() < 64 || world.getLightLevel(net.minecraft.world.LightType.SKY, player.getBlockPos()) == 0)
                && GuiHands.countItem(player, Items.TORCH) > 0
                && motor.findHotbarItem(Items.TORCH) < 0) {
            if (!ensureToolInHotbar(player, st -> st.isOf(Items.TORCH))) {
                statusText = "moving torches to hotbar";
                return;
            }
        }

        // Pick target ore block: explicit pos (if not already mined/blacklisted), else same vein near active.pos(), else nearest ore!
        if (activeTargetBlock == null) {
            if (active.pos() != null && !blacklistedTargets.contains(active.pos())) {
                BlockState explicitObs = perception.getObserved(active.pos());
                if (explicitObs != null && !matchesOreBlock(explicitObs, oreKind)) {
                    perception.markOreRetired(active.pos());
                    blacklistedTargets.add(active.pos());
                } else {
                    activeTargetBlock = active.pos();
                }
            }
            if (activeTargetBlock == null) {
                BlockPos searchOrigin = (active.pos() != null && active.pos().getSquaredDistance(player.getBlockPos()) <= 16 * 16)
                    ? active.pos() : player.getBlockPos();
                List<BlockPos> cands = perception.nearestOreTargets(oreKind, searchOrigin, 6, blacklistedTargets);
                if (cands.isEmpty() && !searchOrigin.equals(player.getBlockPos())) {
                    cands = perception.nearestOreTargets(oreKind, player.getBlockPos(), 6, blacklistedTargets);
                }
                if (!cands.isEmpty()) {
                    activeTargetBlock = cands.get(0);
                }
            }
            // Only reset the active route when we actually acquired a concrete ore target!
            // Clearing route while activeTargetBlock == null would wipe descent/branch-mining every tick!
            if (activeTargetBlock != null) {
                branchWaypoint = null;
                oreTargetTicks = 0;
                route.clear();
            }
        }

        // Skip & blacklist targets that are already mined OR submerged/adjacent to water or lava (prevents riverbed yo-yo!)
        if (activeTargetBlock != null) {
            BlockState observed = perception.getObserved(activeTargetBlock);
            if ((observed != null && !matchesOreBlock(observed, oreKind)) || !safeMineSite(player, activeTargetBlock)) {
                if (observed != null && !matchesOreBlock(observed, oreKind)) {
                    perception.markOreRetired(activeTargetBlock);
                }
                blacklistedTargets.add(activeTargetBlock);
                activeTargetBlock = null;
                oreTargetTicks = 0;
                route.clear();
                statusText = "selecting next " + active.target() + " ore";
                return;
            }
        }

        if (activeTargetBlock == null) {
            int targetY = switch (oreKind) {
                case COAL -> 48;
                case IRON -> 16;
                case DIAMOND -> -54;
            };
            // In honest unassisted mode, scout surface for cave mouths & ravines, explore deep caves for exposed ore,
            // exit shallow dead-end caves to seek bigger caves/ravines, and fall back to deep branch mining when appropriate!
            if (!perception.isDiagnosticRevealOres() && caves != null) {
                tickCaveSearch(player, world, oreKind, targetY, currentTick);
                return;
            }
            tickDescentAndBranchMine(player, world, oreKind.name().toLowerCase(), targetY, currentTick);
            return;
        }

        BlockPos immediate = findImmediateReachableOre(player, world, oreKind);
        if (immediate != null) {
            workMineFace(player, world, immediate, "mining " + active.target() + " ore");
            return;
        }
        if (player.isSubmergedInWater() || player.isTouchingWater() && !player.isOnGround()) {
            clearRouteForExplore();
            exploreForResources(player, world, currentTick, "getting onto dry land before mining ore");
            return;
        }

        // Bound pursuit of any single unreachable or shoreline-blocked ore target so we never yo-yo!
        if (++oreTargetTicks > 400) {
            blacklistedTargets.add(activeTargetBlock);
            activeTargetBlock = null;
            oreTargetTicks = 0;
            route.clear();
            statusText = "deferring unreachable " + active.target() + " ore";
            return;
        }

        // Never start digging down into rock from inside water or a flooded swamp shoreline!
        if (activeTargetBlock.getY() < player.getBlockY() - 1 && isWetSurfaceSpot(player, world)) {
            clearRouteForExplore();
            exploreForResources(player, world, currentTick, "moving to dry land before mining " + active.target());
            return;
        }

        // Navigate via 3D A* (with underground terrain hypotheses + safe staircase + torches!) right to the ore!
        Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, safeExcavationMode);
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.interactReach(activeTargetBlock, 3.4), opts, currentTick);
        int dy = activeTargetBlock.getY() - player.getBlockY();
        int dist = (int) Math.round(Math.sqrt(activeTargetBlock.getSquaredDistance(player.getBlockPos())));
        statusText = "mining route to " + active.target() + " (" + dist + "m, dy=" + dy + ")";
        if (st == RouteExecutor.Status.COMPLETE) {
            clearMineOcclusion(player, world, activeTargetBlock);
        } else if (st == RouteExecutor.Status.STUCK) {
            // If stuck on one target, defer it and try the next nearest ore!
            blacklistedTargets.add(activeTargetBlock);
            activeTargetBlock = null;
            oreTargetTicks = 0;
            route.clear();
            replanCooldown = 1;
        }
    }

    /**
     * Pure decision helper: when mining a target block at least 2 blocks away horizontally, decide whether a solid
     * foot-level block directly in front of the player must be broken FIRST so we carve front-to-back into a walkable
     * passage and can step forward to pick up drops instead of reaching over a waist/shin wall.
     */
    static boolean shouldClearFrontFootBlocker(int horizManhattan, int targetDy, boolean frontFootSolidSafe,
                                               boolean frontFloorSolid, boolean canStepOverFrontFoot) {
        if (horizManhattan < 2 || !frontFootSolidSafe || !frontFloorSolid) return false;
        if (targetDy <= 0) return true;
        return targetDy == 1 && !canStepOverFrontFoot;
    }

    /** A quota is a minimum, not a reason to interrupt an exposed iron seam. MiningFace bounds detours. */
    static boolean shouldFinishExposedOreVein(MiningFace.Kind ore, int pickTier, int coal, int freeSlots) {
        if (freeSlots < 2) return false;
        return switch (ore) {
            case IRON -> pickTier >= 2;
            case DIAMOND, GOLD -> pickTier >= 3;
            case COAL -> pickTier >= 1 && coal < 16;
            default -> false;
        };
    }

    private boolean safeMineSite(ClientPlayerEntity player, BlockPos pos) {
        if (blacklistedTargets.contains(pos) || reflexes.flood.protects(pos)
                || pos.equals(placedTablePos) || pos.equals(placedFurnacePos)) return false;
        // Feet can straddle two blocks. Never remove either side of the player's support.
        var box = player.getBoundingBox();
        if (pos.getY() < box.minY && pos.getY() + 1 >= box.minY - 0.1
                && pos.getX() < box.maxX && pos.getX() + 1 > box.minX
                && pos.getZ() < box.maxZ && pos.getZ() + 1 > box.minZ) return false;
        BlockPos above = pos.up();
        if (above.equals(placedTablePos) || above.equals(placedFurnacePos)) return false;
        BlockState top = perception.getObserved(above);
        if (top != null && (top.hasBlockEntity() || top.isOf(Blocks.CRAFTING_TABLE) || top.isIn(BlockTags.BEDS)
                || top.getBlock() instanceof net.minecraft.block.FallingBlock)) return false;
        return !perception.isNearKnownLava(pos.getX(), pos.getY(), pos.getZ())
            && !perception.isNearKnownFluidAboveOrSide(pos.getX(), pos.getY(), pos.getZ());
    }

    private boolean canAimAt(ClientPlayerEntity player, BlockPos pos) {
        // The visible face, not the block centre, must be inside vanilla reach.
        return player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(pos)) <= (Motor.REACH + 0.87) * (Motor.REACH + 0.87)
            && motor.findAimPoint(pos) != null;
    }

    private boolean isSafePassageBlocker(ClientPlayerEntity player, ClientWorld world, BlockPos cand) {
        BlockState st = perception.getObserved(cand);
        if (st == null || Perception.isPassable(st) || !st.getFluidState().isEmpty()
                || Perception.isUnbreakable(st) || Perception.isHazardBlock(st)
                || st.hasBlockEntity() || st.isOf(Blocks.CRAFTING_TABLE) || st.isIn(BlockTags.BEDS) || st.isOf(Blocks.OBSIDIAN)
                || !safeMineSite(player, cand) || !canAimAt(player, cand)
                || !world.getBlockState(cand).isOf(st.getBlock())) return false;
        if (!st.isToolRequired()) return true;
        for (int i = 0; i < 36; i++) {
            if (player.getInventory().getStack(i).isSuitableFor(st)) return true;
        }
        return false;
    }

    static BlockPos passageStep(BlockPos feet, int dx, int dz, java.util.function.Predicate<BlockPos> clear) {
        BlockPos x = feet.add(Integer.signum(dx), 0, 0);
        BlockPos z = feet.add(0, 0, Integer.signum(dz));
        if (dx == 0) return z;
        if (dz == 0) return x;
        // A diagonal target can already have an open approach on one side of the corner.
        // Don't cut an unrelated wall on the other side just because X won a tie.
        BlockPos primary = Math.abs(dx) >= Math.abs(dz) ? x : z;
        BlockPos other = primary == x ? z : x;
        return !clear.test(primary) && clear.test(other) ? other : primary;
    }

    private boolean dryPassage(BlockPos foot) {
        BlockState body = perception.getObserved(foot);
        BlockState head = perception.getObserved(foot.up());
        return Perception.isPassable(body) && body.getFluidState().isEmpty()
            && Perception.isPassable(head) && head.getFluidState().isEmpty()
            && Perception.isSolidSupport(perception.getObserved(foot.down()));
    }

    /**
     * Ensures front-to-back mining into a walkable 2-high opening:
     * 1) When mining at or below feet level ahead, clears blocking headroom first so we never dig a 1-high mousehole.
     * 2) When reaching >= 2 blocks horizontally across a closer foot-level solid block directly in front of us,
     *    clears that closer front column (headroom then foot block) FIRST so drops behind it are immediately walkable!
     */
    private BlockPos findFrontPassageBlocker(ClientPlayerEntity player, ClientWorld world, BlockPos target) {
        BlockPos feet = player.getBlockPos();
        int dx = target.getX() - feet.getX();
        int dz = target.getZ() - feet.getZ();
        int dy = target.getY() - feet.getY();
        if (dx == 0 && dz == 0) return null;

        BlockPos frontFoot = passageStep(feet, dx, dz, this::dryPassage);
        BlockPos frontHead = frontFoot.up();
        // Finish the near column before aiming at the far column's head.
        int horizManhattan = Math.abs(dx) + Math.abs(dz);
        if (dy <= 0 || dy == 1 && horizManhattan >= 2) {
            if (!frontHead.equals(target) && isSafePassageBlocker(player, world, frontHead)) return frontHead;
        }
        if (horizManhattan >= 2 && dy >= -1 && dy <= 1) {
            boolean frontFootSafe = !frontFoot.equals(target) && isSafePassageBlocker(player, world, frontFoot);
            boolean frontFloorSolid = Perception.isSolidSupport(perception.getObserved(frontFoot.down()));
            boolean canStepOver = Perception.isPassable(perception.getObserved(feet.up(2)))
                && Perception.isPassable(perception.getObserved(frontHead))
                && Perception.isPassable(perception.getObserved(frontHead.up()));
            if (shouldClearFrontFootBlocker(horizManhattan, dy, frontFootSafe, frontFloorSolid, canStepOver)) {
                return frontFoot;
            }
        }
        if (dy <= 0) {
            BlockPos targetHead = new BlockPos(target.getX(), feet.getY() + 1, target.getZ());
            if (!targetHead.equals(frontHead) && isSafePassageBlocker(player, world, targetHead)) return targetHead;
        }
        return null;
    }

    private boolean isObservedStone(BlockPos pos) {
        BlockState observed = perception.getObserved(pos);
        return observed != null && isStoneBlock(observed);
    }

    private BlockPos findBestStoneTarget(ClientPlayerEntity player, ClientWorld world, BlockPos furnace, boolean adjacentOnly) {
        BlockPos feet = player.getBlockPos();
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        BlockPos approach = null;
        double approachCost = Double.POSITIVE_INFINITY;
        for (BlockPos pos : perception.observedStone()) {
            if (behindRetreat(feet, pos)) continue;
            int dy = pos.getY() - feet.getY();
            if (furnace != null && (dy < 0 || dy > 2 || pos.getSquaredDistance(furnace) > 7.5 * 7.5
                    || pos.equals(furnace.down()))) continue;
            if (adjacentOnly && (dy < 0 || dy > 1 || pos.getSquaredDistance(miningFace.last()) > 3)) continue;
            double distance = pos.getSquaredDistance(feet);
            if (distance > 48 * 48 || blacklistedTargets.contains(pos)) continue;
            if (distance > 8 * 8 && (best != null || adjacentOnly || distance >= approachCost)) continue;
            if (!isObservedStone(pos) || !safeMineSite(player, pos)) continue;
            BlockState upper = perception.getObserved(pos.getX(), feet.getY() + 1, pos.getZ());
            boolean upperSolid = upper != null && !Perception.isPassable(upper);
            if (dy < 0 && upperSolid) continue;
            double score = mineScore(player, pos, upperSolid);
            if (score < bestScore && canAimAt(player, pos) && isStoneBlock(world.getBlockState(pos))) {
                best = pos;
                bestScore = score;
            } else if (!adjacentOnly && best == null && distance < approachCost) {
                approach = pos;
                approachCost = distance;
            }
        }
        return best != null ? best : approach;
    }

    private double mineScore(ClientPlayerEntity player, BlockPos pos, boolean upperSolid) {
        return MiningFace.score(miningFace.last(), pos, player.getX(), player.getBlockY(), player.getZ(), player.getYaw(), upperSolid);
    }

    /**
     * Column-first stone scoring: mines the nearest horizontal column (face then feet) completely before
     * reaching deeper into farther columns so the player naturally walks forward and collects drops.
     */
    static double scoreStoneTarget(double horizDist, int dy, boolean upperSolid) {
        return scoreAdjacentMineTarget(horizDist, dy, upperSolid, Double.POSITIVE_INFINITY, false);
    }

    /**
     * Within reach, finishing an open column or the face beside it beats a slightly closer unrelated wall.
     */
    static double scoreAdjacentMineTarget(double horizDist, int dy, boolean upperSolid,
                                          double distToLastMined, boolean sameColumnAsLastMined) {
        double colCost = horizDist * 2.6;
        double heightPenalty;
        if (dy == 1) {
            heightPenalty = 0.0;
        } else if (dy == 0) {
            heightPenalty = upperSolid ? 2.6 : 0.15;
        } else if (dy == 2) {
            heightPenalty = 2.4;
        } else if (dy < 0) {
            heightPenalty = 4.8;
        } else {
            heightPenalty = 3.5;
        }
        double continuityBonus = 0.0;
        if (distToLastMined <= 1.05) {
            continuityBonus = sameColumnAsLastMined ? -18 : -14;
        } else if (distToLastMined <= 1.75) {
            continuityBonus = -8;
        } else if (distToLastMined <= 2.3) {
            continuityBonus = -2;
        }
        return colCost + heightPenalty + continuityBonus;
    }

    private BlockPos findImmediateReachableOre(ClientPlayerEntity player, ClientWorld world, Perception.OreKind kind) {
        if (player.isSubmergedInWater() || player.isTouchingWater() && !player.isOnGround()) return null;
        return reachableOre(player, world, miningKind(kind), false, null);
    }

    private static MiningFace.Kind miningKind(Perception.OreKind kind) {
        return switch (kind) {
            case COAL -> MiningFace.Kind.COAL;
            case IRON -> MiningFace.Kind.IRON;
            case DIAMOND -> MiningFace.Kind.DIAMOND;
        };
    }

    private static MiningFace.Kind miningKind(BlockState state) {
        if (matchesOreBlock(state, Perception.OreKind.IRON)) return MiningFace.Kind.IRON;
        if (matchesOreBlock(state, Perception.OreKind.COAL)) return MiningFace.Kind.COAL;
        if (matchesOreBlock(state, Perception.OreKind.DIAMOND)) return MiningFace.Kind.DIAMOND;
        if (state.isOf(Blocks.GOLD_ORE) || state.isOf(Blocks.DEEPSLATE_GOLD_ORE)) return MiningFace.Kind.GOLD;
        return isStoneBlock(state) ? MiningFace.Kind.STONE : MiningFace.Kind.OTHER;
    }

    private Set<BlockPos> observedOre(MiningFace.Kind kind) {
        return switch (kind) {
            case COAL -> perception.observedCoal();
            case IRON -> perception.observedIron();
            case DIAMOND -> perception.observedDiamond();
            case GOLD -> perception.observedGold();
            default -> throw new IllegalArgumentException("Expected ore");
        };
    }

    private BlockPos reachableOre(ClientPlayerEntity player, ClientWorld world, MiningFace.Kind kind,
                                  boolean sameVein, BlockPos furnace) {
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (BlockPos pos : observedOre(kind)) {
            if (pos.getSquaredDistance(player.getBlockPos()) > 8 * 8 || sameVein && !miningFace.connected(pos)
                    || furnace != null && pos.getSquaredDistance(furnace) > 9.5 * 9.5) continue;
            double score = mineScore(player, pos, false);
            if (score >= bestScore || !safeMineSite(player, pos) || !canAimAt(player, pos)) continue;
            if (miningKind(world.getBlockState(pos)) != kind) continue;
            bestScore = score;
            best = pos;
        }
        return best;
    }

    /** Keep direct movement to a short, witnessed dry floor. Let the route planner handle steps and pits. */
    private boolean safeDirectPickup(ClientPlayerEntity player, ItemEntity item) {
        return dryApproach(player.getBlockPos(), item.getBlockPos());
    }

    private boolean dryApproach(BlockPos feet, BlockPos end) {
        if (end.getY() != feet.getY() || end.getSquaredDistance(feet) > 4) return false;
        for (int x = Math.min(feet.getX(), end.getX()); x <= Math.max(feet.getX(), end.getX()); x++) {
            for (int z = Math.min(feet.getZ(), end.getZ()); z <= Math.max(feet.getZ(), end.getZ()); z++) {
                int y = feet.getY();
                BlockState floor = perception.getObserved(x, y - 1, z);
                BlockState body = perception.getObserved(x, y, z);
                BlockState head = perception.getObserved(x, y + 1, z);
                if (!Perception.isSolidSupport(floor) || !Perception.isPassable(body) || !Perception.isPassable(head)
                        || !body.getFluidState().isEmpty() || !head.getFluidState().isEmpty()) return false;
            }
        }
        return true;
    }

    private boolean stepCloserToVein(ClientPlayerEntity player, int tick) {
        if (!miningFace.canAdjust(tick) || player.horizontalCollision) return false;
        BlockPos feet = player.getBlockPos();
        BlockPos step = miningFace.approach();
        if (step == null) {
            double best = Double.POSITIVE_INFINITY;
            Vec3d eye = player.getEyePos();
            for (BlockPos ore : observedOre(miningFace.vein())) {
                if (!miningFace.connected(ore) || !safeMineSite(player, ore)) continue;
                Vec3d center = Vec3d.ofCenter(ore);
                double distance = eye.squaredDistanceTo(center);
                if (distance <= Motor.REACH_SQ || distance > (Motor.REACH + 1.5) * (Motor.REACH + 1.5)) continue;
                for (Direction side : Direction.Type.HORIZONTAL) {
                    BlockPos next = feet.offset(side);
                    double cost = Vec3d.ofBottomCenter(next).add(0, eye.y - player.getY(), 0).squaredDistanceTo(center);
                    if (cost >= best || cost >= distance || next.down().equals(ore) || !dryApproach(feet, next)) continue;
                    best = cost;
                    step = next;
                }
            }
            if (step == null) return false;
            miningFace.approach(step);
        }
        if (!dryApproach(feet, step) || player.getPos().squaredDistanceTo(Vec3d.ofBottomCenter(step)) < 0.05) return false;
        motor.moveToward(Vec3d.ofBottomCenter(step), false, false, true, false);
        statusText = "stepping closer to exposed vein";
        return true;
    }

    private static boolean isStoneRequest(String target) {
        if (target == null) return false;
        String clean = VanillaRecipeCatalog.stripNamespace(target);
        return clean.equals("stone") || clean.equals("cobblestone");
    }

    private Perception.OreKind requestedOreKind() {
        return parseOreKind(active.target() == null ? null : VanillaRecipeCatalog.stripNamespace(active.target()));
    }

    private void resetMiningFace() {
        miningFace.clear();
        smeltChoreTarget = null;
        oreTargetTicks = 0;
    }

    private void endMiningTask() {
        miningFace.endTask();
        smeltChoreTarget = null;
    }

    /** Reconcile the previous vanilla attack before either a drop chase or target revalidation can erase it. */
    private boolean continueMiningFace(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        BlockPos broken = motor.lastBrokenBlock();
        if (miningFace.confirm(broken, motor.lastBrokenTick())) {
            rockBrokenCount++;
            if (broken.equals(activeTargetBlock)) activeTargetBlock = null;
            if (broken.equals(smeltChoreTarget)) smeltChoreTarget = null;
            if (miningFace.wasOreCut()) {
                perception.markOreRetired(broken);
                blacklistedTargets.add(broken);
            }
            if (tracer != null) tracer.event("mining_cut", "pos", broken.toShortString());
        }
        miningFace.expire(currentTick);
        if (miningFace.target() == null && miningFace.last() == null) return false;
        if (client.currentScreen != null || player.isTouchingWater() || player.isInLava()
                || !player.isOnGround() || !perception.visibleHostiles().isEmpty()
                || player.getHealth() < 13 || player.hurtTime > 0
                || descent != null && descent.isActivelyDescending() || portal != null && portal.isActive()) return false;
        Task next = active != null ? active : queue.peekFirst();
        if (next != null && (next.kind() == TaskKind.BUILD_SHELTER || next.kind() == TaskKind.GATHER_FOOD
                || next.kind() == TaskKind.USE_ITEM || next.kind() == TaskKind.RECOVER_ITEMS)) {
            miningFace.clear();
            return false;
        }
        boolean smelting = active != null && active.kind() == TaskKind.SMELT;
        if (smelting && (!smeltLoaded || smeltCollecting || currentTick >= smeltReadyTick - 140
                || placedFurnacePos == null || placedFurnacePos.getSquaredDistance(player.getBlockPos()) > 12 * 12)) return false;
        boolean stone = active != null && (active.kind() == TaskKind.MINE_STONE
            || active.kind() == TaskKind.GATHER_BLOCK && isStoneRequest(active.target()));
        int carried = stone ? GuiHands.countStone(player) : 0;
        BlockPos target = miningFace.target();
        if (target != null && (miningFace.targetKind().ore() || stone && carried < active.count() || smelting)) {
            if (safeMineSite(player, target) && canAimAt(player, target)
                    && miningKind(world.getBlockState(target)) == miningFace.targetKind()) {
                workMineFace(player, world, target, miningFace.targetKind().ore() ? "mining exposed ore" : "mining stone");
                return true;
            }
            miningFace.abandonTarget();
        }
        MiningFace.Kind vein = miningFace.vein();
        if (vein != null && canFinishVein(player, vein)) {
            BlockPos ore = reachableOre(player, world, vein, true, smelting ? placedFurnacePos : null);
            if (ore != null) {
                workMineFace(player, world, ore, "finishing exposed ore vein");
                return true;
            }
            // Optical rays interleave over four phases. Give a newly opened face one sweep, not a blind dig.
            if (miningFace.wasOreCut() && miningFace.freshOpening(currentTick)) {
                statusText = "checking exposed ore face";
                return true;
            }
            if (!smelting && stepCloserToVein(player, currentTick)) return true;
        }
        if (stone && miningFace.batchStone(carried, active.count()) && bestPickaxeTier(player) > 0) {
            BlockPos nearby = findBestStoneTarget(player, world, null, true);
            if (nearby != null) {
                activeTargetBlock = nearby;
                workMineFace(player, world, nearby, "mining stone");
                return true;
            }
            if (miningFace.freshOpening(currentTick)) {
                statusText = "checking exposed stone face";
                return true;
            }
        }
        miningFace.allowPickup();
        return false;
    }

    private boolean canFinishVein(ClientPlayerEntity player, MiningFace.Kind vein) {
        int coal = vein == MiningFace.Kind.COAL ? GuiHands.countItem(player, Items.COAL) : 0;
        return shouldFinishExposedOreVein(vein, bestPickaxeTier(player), coal, InventoryTriage.freeSlots(player));
    }

    private void abandonMineTarget(BlockPos pos) {
        blacklistedTargets.add(pos);
        if (pos.equals(activeTargetBlock)) activeTargetBlock = null;
        if (pos.equals(smeltChoreTarget)) smeltChoreTarget = null;
        miningFace.abandonTarget();
        route.clear();
    }

    private void clearMineOcclusion(ClientPlayerEntity player, ClientWorld world, BlockPos target) {
        BlockPos blocker = findSafeOccludingBlock(player, world, target, true);
        if (blocker == null || !isSafePassageBlocker(player, world, blocker)) {
            abandonMineTarget(target);
            return;
        }
        workMineFace(player, world, blocker, "clearing view to mining face");
    }

    private void workMineFace(ClientPlayerEntity player, ClientWorld world, BlockPos target, String label) {
        if (!isSafePassageBlocker(player, world, target)) {
            abandonMineTarget(target);
            return;
        }
        BlockState state = world.getBlockState(target);
        BlockPos cut = target.equals(miningFace.target()) ? miningFace.cut() : null;
        if (cut == null) {
            cut = findFrontPassageBlocker(player, world, target);
            if (cut == null) cut = target;
        } else if (!target.equals(cut) && !isSafePassageBlocker(player, world, cut)) {
            miningFace.abandonTarget();
            return;
        }
        BlockState actual = world.getBlockState(cut);
        if (!miningFace.request(target, miningKind(state), cut, miningKind(actual), lastTick, motor.breakingProgress())) {
            abandonMineTarget(target);
            return;
        }
        if (actual.isToolRequired() && !ensureToolInHotbar(player, st -> st.isSuitableFor(actual))) {
            statusText = "preparing mining tool";
            return;
        }
        // Never swing at an arbitrary crosshair obstruction while turning toward the chosen face.
        motor.mineBlock(cut, false, false);
        statusText = cut.equals(target) ? label : "clearing passage to mining face";
    }

    /** True if the very next queued task is also a CRAFT that can reuse the currently open screen. */
    private boolean nextQueuedCraftUsesSameScreen(boolean currentlyInCraftingTable) {
        Task next = queue.peekFirst();
        if (next == null || next.kind() != TaskKind.CRAFT) return false;
        if (currentlyInCraftingTable) {
            // A 3x3 CraftingScreen can craft BOTH 3x3 and 2x2 recipes in the same session!
            return true;
        }
        GuiHands.RecipeId nextRecipe = parseRecipe(next.target());
        return nextRecipe != null && !nextRecipe.needsTable;
    }

    private void tickCraft(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        GuiHands.RecipeId recipe = parseRecipe(active.target());
        if (recipe == null) {
            tickDynamicCraft(player, world, currentTick);
            return;
        }
        int desiredTotal = Math.max(1, active.count());
        boolean alreadyComplete = (recipe.output != null && GuiHands.countItem(player, recipe.output) >= desiredTotal)
            || (recipe == GuiHands.RecipeId.PLANKS && GuiHands.countPlanks(player) >= desiredTotal)
            || (recipe == GuiHands.RecipeId.BOAT && SafeDescent.countBoats(player) >= desiredTotal);
        if (alreadyComplete) {
            if (gui.state() == GuiHands.State.DONE) {
                gui.acknowledgeDone();
            }
            boolean inTable = client.currentScreen instanceof CraftingScreen;
            boolean keepOpen = nextQueuedCraftUsesSameScreen(inTable);
            if (!keepOpen && client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?>) {
                gui.closeOpenScreen();
            }
            Task next = queue.peekFirst();
            boolean nextNeedsTable = next != null && next.kind() == TaskKind.CRAFT
                && (parseRecipe(next.target()) == null || parseRecipe(next.target()).needsTable);
            if (!keepOpen && !nextNeedsTable && placedTablePos != null && world.getBlockState(placedTablePos).isOf(Blocks.CRAFTING_TABLE)) {
                workstationToRecover = placedTablePos;
                recoveringWorkstation = true;
                placedTablePos = null;
            }
            finishActive("completed", "crafted " + active.target(), currentTick);
            return;
        }

        // Handle GUI outcome if we just finished a craft sub-step (keeping the screen open for the next step!)
        if (gui.state() == GuiHands.State.DONE) {
            gui.acknowledgeDone();
            return; // re-check counts next tick inside the SAME open screen!
        }
        if (gui.state() == GuiHands.State.FAILED) {
            String reason = gui.failReason();
            gui.abort();
            finishActive("failed", "craft gui failed: " + reason, currentTick);
            return;
        }

        // Check whether a crafting table is already available (placed nearby or carried) for a 3x3 recipe.
        // If so, open the crafting table FIRST so planks + sticks + all queued 3x3/2x2 items craft in ONE single session!
        BlockPos nearbyTable = recipe.needsTable ? findNearbyWorkstation(player, world, Blocks.CRAFTING_TABLE, 10.0) : null;
        boolean hasTableReady = nearbyTable != null || GuiHands.countItem(player, Items.CRAFTING_TABLE) > 0;

        // Fail fast before placing a crafting table if we don't even have the wood intermediates needed
        if (needsPlanksFor(recipe, player) && GuiHands.countLogs(player) <= 0) {
            gui.closeOpenScreen();
            finishActive("failed", "need logs to craft " + active.target(), currentTick);
            return;
        }
        if (needsSticksFor(recipe, player) && GuiHands.countPlanks(player) < 2 && GuiHands.countLogs(player) <= 0) {
            gui.closeOpenScreen();
            finishActive("failed", "need planks for sticks", currentTick);
            return;
        }

        if (recipe.needsTable && hasTableReady) {
            if (nearbyTable == null) {
                if (client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?>) {
                    gui.closeOpenScreen();
                    return;
                }
                if (!ensureToolInHotbar(player, st -> st.isOf(Items.CRAFTING_TABLE))) return;
                int slot = motor.findHotbarItem(Items.CRAFTING_TABLE);
                BlockPos spot = findPlacementSpotNearPlayer(player, world);
                if (spot == null) {
                    if (clearAlcoveForWorkstation(player, world)) {
                        statusText = "clearing space for crafting table";
                        return;
                    }
                    exploreForResources(player, world, currentTick, "finding space to place crafting table");
                    return;
                }
                if (motor.placeBlockAt(spot, slot)) {
                    placedTablePos = spot;
                    perception.recordObserved(spot, Blocks.CRAFTING_TABLE.getDefaultState(), false);
                }
                statusText = "placing crafting table";
                return;
            }
            if (!(client.currentScreen instanceof CraftingScreen)) {
                if (client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?>) {
                    gui.closeOpenScreen();
                    return;
                }
                approachAndInteractWorkstation(player, world, nearbyTable, currentTick, "walking to crafting table", "opening crafting table");
                return;
            }
            workstationOpenStuckTicks = 0;
        }

        boolean inTable = client.currentScreen instanceof CraftingScreen;

        int haveNow = recipe == GuiHands.RecipeId.PLANKS ? GuiHands.countPlanks(player)
            : recipe == GuiHands.RecipeId.BOAT ? SafeDescent.countBoats(player)
            : (recipe.output != null ? GuiHands.countItem(player, recipe.output) : 0);
        int missing = Math.max(1, desiredTotal - haveNow);
        int execs = Math.max(1, (missing + recipe.batch - 1) / recipe.batch);
        // Cap stick/plank pre-crafting for multi-execution batches (e.g. craft:torch:16) to what non-wood inputs support
        int stickPreExecs = execs;
        if (recipe == GuiHands.RecipeId.TORCH) {
            int coalAvail = GuiHands.countItem(player, Items.COAL) + GuiHands.countItem(player, Items.CHARCOAL);
            stickPreExecs = Math.max(1, Math.min(execs, Math.max(1, coalAvail)));
        }
        int neededSticksTotal = sticksPerExec(recipe) * stickPreExecs;
        int currentSticks = GuiHands.countItem(player, Items.STICK);
        boolean needSticksNow = recipe != GuiHands.RecipeId.STICK && recipe != GuiHands.RecipeId.PLANKS
            && neededSticksTotal > 0 && currentSticks < neededSticksTotal;
        int stickCraftExecs = needSticksNow ? Math.max(1, ((neededSticksTotal - currentSticks) + 3) / 4) : 0;

        // Craft missing wooden intermediates (planks -> sticks -> crafting_table) ALL in ONE single open GUI session!
        if (needsPlanksFor(recipe, player)) {
            boolean needMoreInSameScreen = inTable || !recipe.needsTable || needSticksNow || !hasTableReady;
            gui.startCraft(GuiHands.RecipeId.PLANKS, Math.min(GuiHands.countLogs(player), 4), needMoreInSameScreen);
            statusText = "crafting planks";
            return;
        }
        if (needSticksNow) {
            int planksForSticks = stickCraftExecs * 2;
            if (GuiHands.countPlanks(player) < planksForSticks && GuiHands.countLogs(player) > 0) {
                int logBatches = Math.min(GuiHands.countLogs(player), Math.max(1, ((planksForSticks - GuiHands.countPlanks(player)) + 3) / 4));
                gui.startCraft(GuiHands.RecipeId.PLANKS, logBatches, true);
                statusText = "crafting planks for sticks";
                return;
            }
            if (GuiHands.countPlanks(player) >= 2) {
                int actualStickExecs = Math.max(1, Math.min(stickCraftExecs, GuiHands.countPlanks(player) / 2));
                boolean needMoreInSameScreen = inTable || !recipe.needsTable || !hasTableReady;
                gui.startCraft(GuiHands.RecipeId.STICK, actualStickExecs, needMoreInSameScreen);
                statusText = "crafting sticks";
                return;
            }
        }

        // If 3x3 recipe still needs a crafting_table crafted in 2x2 inventory, craft it in the SAME inventory session,
        // then close ONCE so we can place it!
        if (recipe.needsTable && !hasTableReady) {
            if (GuiHands.countPlanks(player) < 4) {
                if (GuiHands.countLogs(player) > 0) {
                    gui.startCraft(GuiHands.RecipeId.PLANKS, 1, true);
                    statusText = "crafting planks for table";
                    return;
                }
                gui.closeOpenScreen();
                finishActive("failed", "need planks for crafting table", currentTick);
                return;
            }
            // Close InventoryScreen once crafting_table is done so we can immediately place it in the world
            gui.startCraft(GuiHands.RecipeId.CRAFTING_TABLE, 1, false);
            statusText = "crafting crafting_table";
            return;
        }

        // Keep screen open if the next queued craft uses this same screen!
        boolean keepOpen = nextQueuedCraftUsesSameScreen(inTable || recipe.needsTable);
        gui.startCraft(recipe, execs, keepOpen);
        statusText = "crafting " + active.target();
    }

    private void tickDynamicCraft(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        String targetClean = VanillaRecipeCatalog.stripNamespace(active.target().trim().toLowerCase());
        int desiredTotal = Math.max(1, active.count());
        Map<String, Integer> invCounts = GuiHands.inventoryCounts(player);
        VanillaRecipeCatalog catalog = VanillaRecipeCatalog.get();

        int haveTarget = 0;
        for (String outId : catalog.resolveTargetIds(targetClean)) {
            haveTarget += invCounts.getOrDefault(outId, 0);
        }
        if (haveTarget >= desiredTotal) {
            if (gui.state() == GuiHands.State.DONE) {
                gui.acknowledgeDone();
            }
            boolean inTable = client.currentScreen instanceof CraftingScreen;
            boolean keepOpen = nextQueuedCraftUsesSameScreen(inTable);
            if (!keepOpen && client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?>) {
                gui.closeOpenScreen();
            }
            Task next = queue.peekFirst();
            boolean nextNeedsTable = next != null && next.kind() == TaskKind.CRAFT
                && (parseRecipe(next.target()) == null || parseRecipe(next.target()).needsTable);
            if (!keepOpen && !nextNeedsTable && placedTablePos != null && world.getBlockState(placedTablePos).isOf(Blocks.CRAFTING_TABLE)) {
                workstationToRecover = placedTablePos;
                recoveringWorkstation = true;
                placedTablePos = null;
            }
            finishActive("completed", "crafted " + active.target(), currentTick);
            return;
        }

        if (gui.state() == GuiHands.State.DONE) {
            gui.acknowledgeDone();
            return;
        }
        if (gui.state() == GuiHands.State.FAILED) {
            String reason = gui.failReason();
            gui.abort();
            finishActive("failed", "dynamic craft gui failed: " + reason, currentTick);
            return;
        }

        VanillaRecipeCatalog.PlannedCraftStep step = catalog.findNextCraftStep(targetClean, invCounts);
        if (step == null) {
            gui.closeOpenScreen();
            finishActive("failed", "missing ingredients or unknown vanilla recipe for " + active.target(), currentTick);
            return;
        }
        VanillaRecipeCatalog.CraftingRecipe r = step.recipe();
        if (r.needsTable()) {
            BlockPos table = findNearbyWorkstation(player, world, Blocks.CRAFTING_TABLE, 10.0);
            if (table == null) {
                if (GuiHands.countItem(player, Items.CRAFTING_TABLE) <= 0) {
                    if (GuiHands.countPlanks(player) < 4) {
                        if (GuiHands.countLogs(player) > 0) {
                            gui.startCraft(GuiHands.RecipeId.PLANKS, 1, true);
                            statusText = "crafting planks for table";
                            return;
                        }
                        gui.closeOpenScreen();
                        finishActive("failed", "need planks for crafting table to craft " + active.target(), currentTick);
                        return;
                    }
                    gui.startCraft(GuiHands.RecipeId.CRAFTING_TABLE, 1, false);
                    statusText = "crafting crafting_table";
                    return;
                }
                if (client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?>) {
                    gui.closeOpenScreen();
                    return;
                }
                if (!ensureToolInHotbar(player, st -> st.isOf(Items.CRAFTING_TABLE))) return;
                int slot = motor.findHotbarItem(Items.CRAFTING_TABLE);
                BlockPos spot = findPlacementSpotNearPlayer(player, world);
                if (spot == null) {
                    if (clearAlcoveForWorkstation(player, world)) {
                        statusText = "clearing space for crafting table";
                        return;
                    }
                    exploreForResources(player, world, currentTick, "finding space to place crafting table");
                    return;
                }
                if (motor.placeBlockAt(spot, slot)) {
                    placedTablePos = spot;
                    perception.recordObserved(spot, Blocks.CRAFTING_TABLE.getDefaultState(), false);
                }
                statusText = "placing crafting table";
                return;
            }
            if (!(client.currentScreen instanceof CraftingScreen)) {
                if (client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?>) {
                    gui.closeOpenScreen();
                    return;
                }
                approachAndInteractWorkstation(player, world, table, currentTick, "walking to crafting table", "opening crafting table");
                return;
            }
            workstationOpenStuckTicks = 0;
        }
        int missing = step.isFinalTarget() ? Math.max(1, desiredTotal - haveTarget) : 1;
        int execs = Math.max(1, (missing + Math.max(1, r.outputCount()) - 1) / Math.max(1, r.outputCount()));
        boolean inTable = r.needsTable() || (client.currentScreen instanceof CraftingScreen);
        boolean keepOpen = !step.isFinalTarget() || nextQueuedCraftUsesSameScreen(inTable);
        gui.startDynamicCraft(r, execs, keepOpen);
        statusText = "crafting " + r.outputId();
    }

    private void tickSmelt(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        boolean meatTarget = isMeatSmeltTarget(active.target());
        if (smeltInputItem == null || (!smeltLoaded && GuiHands.countItem(player, smeltInputItem) <= 0)) {
            smeltInputItem = resolveSmeltInput(active.target(), player);
            smeltOutputItem = resolveSmeltOutput(smeltInputItem);
        }
        Item inputItem = smeltInputItem;
        Item outputItem = smeltOutputItem;
        int targetOut = Math.max(1, active.count());
        int haveOut = meatTarget
            ? countCookedMeat(player)
            : (outputItem == null ? 0 : GuiHands.countItem(player, outputItem));

        if (haveOut >= targetOut && !smeltLoaded) {
            if (placedFurnacePos != null && world.getBlockState(placedFurnacePos).isOf(Blocks.FURNACE)) {
                workstationToRecover = placedFurnacePos;
                recoveringWorkstation = true;
                placedFurnacePos = null;
            }
            finishActive("completed", "smelted " + (outputItem != null ? outputItem.getName().getString() : active.target()), currentTick);
            return;
        }

        if (gui.state() == GuiHands.State.DONE) {
            gui.abort();
            if (smeltCraftingFuelPlanks) {
                smeltCraftingFuelPlanks = false;
                return;
            }
            if (smeltCollecting) {
                smeltCollecting = false;
                smeltLoaded = false;
                int nowOut = meatTarget
                    ? countCookedMeat(player)
                    : (outputItem == null ? 0 : GuiHands.countItem(player, outputItem));
                int remIn = meatTarget
                    ? countRawMeat(player)
                    : (inputItem == null ? 0 : GuiHands.countItem(player, inputItem));
                smeltInputItem = null;
                smeltOutputItem = null;
                if (nowOut >= targetOut || remIn <= 0) {
                    if (placedFurnacePos != null && world.getBlockState(placedFurnacePos).isOf(Blocks.FURNACE)) {
                        workstationToRecover = placedFurnacePos;
                        recoveringWorkstation = true;
                        placedFurnacePos = null;
                    }
                    finishActive(nowOut >= targetOut ? "completed" : "partial",
                        "collected " + nowOut + " " + (outputItem == null ? "items" : outputItem.getName().getString()), currentTick);
                }
            } else {
                smeltLoaded = true;
                smeltReadyTick = currentTick + Math.max(1, smeltBatchSize) * 205 + 20;
            }
            return;
        }
        if (gui.state() == GuiHands.State.FAILED) {
            String reason = gui.failReason();
            gui.abort();
            smeltCraftingFuelPlanks = false;
            finishActive("failed", "furnace gui failed: " + reason, currentTick);
            return;
        }

        // Convert 1 log -> 4 planks before smelting without coal (4x more burn time per log, keeping spare logs for pickaxes!)
        if (!smeltLoaded && !smeltCollecting && client.currentScreen == null && !gui.isBusy()
                && inputItem != null && GuiHands.countItem(player, inputItem) > 0
                && GuiHands.countItem(player, Items.COAL) == 0 && GuiHands.countItem(player, Items.CHARCOAL) == 0
                && GuiHands.countLogs(player) > 0) {
            int toSmelt = Math.min(GuiHands.countItem(player, inputItem), Math.max(1, targetOut - haveOut));
            int planksNeeded = Math.max(1, (toSmelt * 200 + 299) / 300);
            if (GuiHands.countPlanks(player) < planksNeeded) {
                smeltCraftingFuelPlanks = true;
                gui.startCraft(GuiHands.RecipeId.PLANKS, 1);
                statusText = "crafting planks for furnace fuel";
                return;
            }
        }

        // Find or place a furnace!
        BlockPos furnace = findNearbyWorkstation(player, world, Blocks.FURNACE, 14.0);
        if (furnace == null) {
            if (GuiHands.countItem(player, Items.FURNACE) <= 0) {
                finishActive("failed", "no furnace carried", currentTick);
                return;
            }
            // Avoid placing a furnace while floating/standing in water: climb onto a dry ledge first!
            if (player.isTouchingWater() && smeltDryRetryTicks < 60) {
                smeltDryRetryTicks++;
                RouteExecutor.Status wst = navigateToward(player,
                    Pathfinder.Goal.climbToY(player.getBlockY() + 2),
                    Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true),
                    currentTick);
                if (wst == RouteExecutor.Status.STUCK) {
                    motor.requestJump();
                }
                statusText = "climbing onto dry ground to place furnace";
                return;
            }
            if (!ensureToolInHotbar(player, st -> st.isOf(Items.FURNACE))) return;
            int slot = motor.findHotbarItem(Items.FURNACE);
            BlockPos spot = findPlacementSpotNearPlayer(player, world);
            if (spot == null) {
                if (clearAlcoveForWorkstation(player, world)) {
                    statusText = "clearing space for furnace";
                    return;
                }
                exploreForResources(player, world, currentTick, "finding space for furnace");
                return;
            }
            if (motor.placeBlockAt(spot, slot)) {
                placedFurnacePos = spot;
                perception.recordObserved(spot, Blocks.FURNACE.getDefaultState(), false);
            }
            statusText = "placing furnace";
            return;
        }

        // While smelting: if >7s remain and healthy, do productive nearby work within ~11m of the furnace
        // (mine nearby coal/iron ore, chop nearby logs, or mine nearby stone/widen workspace), then return in time!
        if (smeltLoaded && currentTick < smeltReadyTick) {
            int remTicks = smeltReadyTick - currentTick;
            double distToFurnaceSq = player.getBlockPos().getSquaredDistance(furnace);
            boolean canDoProductiveChore = remTicks > 140
                && player.getHealth() >= 13.0f
                && !player.isTouchingWater()
                && perception.visibleHostiles().isEmpty()
                && distToFurnaceSq <= 12.0 * 12.0;

            if (canDoProductiveChore && doProductiveSmeltChore(player, world, furnace, currentTick, remTicks)) {
                return;
            }

            // Otherwise (<= 7s left, low HP, or no useful chore nearby): walk back into clear sight of the furnace!
            smeltChoreTarget = null;
            if (distToFurnaceSq > 3.2 * 3.2 || motor.findAimPoint(furnace) == null) {
                Pathfinder.Goal retGoal = distToFurnaceSq <= 3.8 * 3.8
                    ? Pathfinder.Goal.near(furnace, 1.45)
                    : Pathfinder.Goal.interactReach(furnace, 3.0);
                navigateToward(player, retGoal,
                    Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true), currentTick);
                statusText = "returning to furnace (" + Math.max(0, remTicks / 20) + "s)";
                return;
            }
            // If standing/floating in water while waiting, gently tread water so we never sink and loop `surfacing for air`!
            if (player.isTouchingWater()) {
                BlockPos headPos = BlockPos.ofFloored(player.getX(), player.getEyeY(), player.getZ());
                if (player.isSubmergedInWater()
                        || !world.getBlockState(headPos).getFluidState().isEmpty()
                        || player.getVelocity().y < -0.02) {
                    motor.requestJump();
                }
            }
            motor.lookAroundHumanized(player.getYaw(), 2.0f, 22.0f, 5.0f, currentTick, Motor.LookMode.SCAN);
            statusText = "waiting for furnace (" + Math.max(0, remTicks / 20) + "s)";
            return;
        }
        smeltChoreTarget = null;

        // Walk into clear line-of-sight & reach of the furnace and open it!
        if (!(client.currentScreen instanceof FurnaceScreen)) {
            approachAndInteractWorkstation(player, world, furnace, currentTick, "walking to furnace", "opening furnace");
            return;
        }
        workstationOpenStuckTicks = 0;

        if (smeltLoaded) {
            smeltCollecting = true;
            gui.startFurnaceCollect();
            statusText = "collecting smelted items";
        } else {
            if (inputItem == null || GuiHands.countItem(player, inputItem) <= 0) {
                finishActive("failed", "no smelt input carried", currentTick);
                return;
            }
            int toSmelt = Math.min(GuiHands.countItem(player, inputItem),
                Math.max(1, targetOut - haveOut));
            smeltBatchSize = toSmelt;
            gui.startFurnaceLoad(inputItem, toSmelt);
            statusText = meatTarget ? "cooking food in furnace" : "loading furnace";
        }
    }

    private void tickGatherFood(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        int wantFood = Math.max(2, active.count());
        int rawMeat = countRawMeat(player);
        int ready = GuiHands.countEdibleFood(player, false);
        int hunger = player.getHungerManager().getFoodLevel();
        boolean cookNow = rawMeat > 0 && ready == 0 && (hunger <= 12
            || (hunger < 17 && !hunt.committed(currentTick) && perception.visibleFoodAnimals().isEmpty()));
        if (ready + rawMeat >= wantFood || cookNow) {
            boolean hasFurnace = GuiHands.countItem(player, Items.FURNACE) > 0
                || findNearbyWorkstation(player, world, Blocks.FURNACE, 12.0) != null;
            Task next = queue.peekFirst();
            boolean nextCooksMeat = next != null && next.kind() == TaskKind.SMELT && isMeatSmeltTarget(next.target());
            boolean canCook = rawMeat > 0 && hasFurnace && GuiHands.countFuelUnits(player) >= 1;
            if (canCook && !nextCooksMeat) {
                // Immediately cook freshly hunted raw meat into steak/porkchops rather than eating it raw!
                int cookTarget = countCookedMeat(player) + Math.min(rawMeat, 6);
                queue.addFirst(localTask(TaskKind.SMELT, "raw_meat", cookTarget, null));
            }
            if (ready + rawMeat >= wantFood || nextCooksMeat || canCook) {
                hunt.release();
                finishActive(ready + rawMeat >= wantFood ? "completed" : "partial",
                    cookNow ? "cooking the catch before hunting further" : "gathered food", currentTick);
                return;
            }
        }

        if (hunt.tracking() && pursueFood(player, world, currentTick, null, false)) return;

        // 1. Check visible sweet berry bushes first (quick, safe food — keep clear of thorns!)
        BlockPos berry = perception.nearestObserved(perception.observedBerries(), player.getBlockPos(), 20.0, blacklistedTargets);
        if (berry != null) {
            BlockState bstState = world.getBlockState(berry);
            boolean ripe = bstState.isOf(Blocks.SWEET_BERRY_BUSH)
                && bstState.contains(net.minecraft.block.SweetBerryBushBlock.AGE)
                && bstState.get(net.minecraft.block.SweetBerryBushBlock.AGE) >= 2;
            if (!ripe) {
                blacklistedTargets.add(berry);
            } else if (player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(berry)) <= Motor.REACH_SQ
                    && motor.findAimPoint(berry) != null) {
                if (motor.interactBlock(berry)) {
                    blacklistedTargets.add(berry);
                }
                statusText = "harvesting sweet berries";
                return;
            } else {
                RouteExecutor.Status bst = navigateToward(player, Pathfinder.Goal.interactReach(berry, 3.0),
                    Pathfinder.Options.surface(scaffoldCount(player), player.getHealth() > 10f), currentTick);
                statusText = "walking to berry bush";
                if (bst == RouteExecutor.Status.STUCK || bst == RouteExecutor.Status.COMPLETE) {
                    if (bst == RouteExecutor.Status.STUCK || !handleOccludedTargetComplete(player, world, berry, false, "clearing view to berry bush")) {
                        blacklistedTargets.add(berry);
                        route.clear();
                    }
                }
                return;
            }
        }

        if (pursueFood(player, world, currentTick, null, false)) return;

        // 3. Explore surface to find food animals/berries (climb up all the way into open daylight if underground/roofed!)
        int effFoodTicks = effectiveActiveTicks(activeTicks, climbTicksSpent);
        if (isUndergroundOrRoofed(player, world)) {
            if (effFoodTicks > 750) {
                finishActive("partial", "still underground while looking for food", currentTick);
                return;
            }
            climbToSurface(player, world, currentTick, "climbing to surface to find food");
            return;
        }
        if (effFoodTicks > 500) {
            finishActive("partial", "no food animals spotted nearby", currentTick);
            return;
        }
        exploreForResources(player, world, currentTick, "looking for food");
    }

    /**
     * Generalized opportunistic nearby resource pickup (NOT hardcoded to food alone!):
     * While safely traversing or gathering, grabs arm's-reach high-value opportunities encountered along the way:
     *  1) Unopened loot chests / barrels (ruined portals, villages, dungeons, mineshafts)
     *  2) Exposed valuable ores directly within reach when carrying a suitable pickaxe (diamond, gold, iron, coal)
     *  3) Still water within reach when carrying an empty bucket (and 0 water buckets)
     *  4) Ripe sweet berries or passive food animals right beside us when low on food
     *  5) A nearby log when critically short on wood
     */
    private boolean tryOpportunisticNearbyResource(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (active == null) return false;
        TaskKind k = active.kind();
        boolean eligibleTask = k == TaskKind.EXPLORE || k == TaskKind.GATHER_WOOD
            || k == TaskKind.MINE_STONE || k == TaskKind.NAVIGATE
            || k == TaskKind.GATHER_FLINT || k == TaskKind.EXPLORE_CAVE;
        if (!eligibleTask) {
            if (k != TaskKind.GATHER_FOOD && k != TaskKind.HUNT_ENTITY) hunt.release();
            return false;
        }
        if (player.isTouchingWater() || player.isInLava()
                || !perception.visibleHostiles().isEmpty()
                || client.currentScreen != null) {
            hunt.release();
            return false;
        }
        boolean healthyForNonFood = player.getHealth() >= 13.0f;

        // If a loot container screen was just opened opportunistically, shift-loot it cleanly!
        if (client.currentScreen instanceof GenericContainerScreen) {
            gui.startLootOpenContainer();
            gui.tick();
            statusText = "looting nearby container";
            return true;
        }

        BlockPos feet = player.getBlockPos();

        // 1. Unopened chest/barrel directly within reach (<= 4.5m): open & loot free gear/resources!
        BlockPos nearChest = healthyForNonFood
            ? perception.nearestObserved(perception.observedContainers(), feet, 4.5, lootedContainers)
            : null;
        if (nearChest != null && !camp.owns(nearChest) && !blacklistedTargets.contains(nearChest)
                && player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(nearChest)) <= Motor.REACH_SQ
                && motor.findAimPoint(nearChest) != null) {
            motor.lookAtPoint(Vec3d.ofCenter(nearChest), Motor.LookMode.FINE);
            if (motor.interactBlock(nearChest)) {
                lootedContainers.add(nearChest.toImmutable());
                if (tracer != null) tracer.event("opportunistic_resource", "kind", "container", "pos", nearChest.toShortString());
            }
            statusText = "opening nearby loot container";
            return true;
        }

        // Never interrupt an active cut or its pickup cycle to start an unrelated deposit.
        if (healthyForNonFood && k != TaskKind.GATHER_WOOD && k != TaskKind.MINE_STONE
                && (descent == null || !descent.isActivelyDescending()) && InventoryTriage.freeSlots(player) >= 2
                && player.isOnGround() && !motor.isMining()) {
            BlockPos ore = findArmReachOpportunisticOre(player, world, bestPickaxeTier(player));
            if (ore != null) {
                if (tracer != null) tracer.event("opportunistic_resource", "kind", "ore",
                    "block", Registries.BLOCK.getId(world.getBlockState(ore).getBlock()).getPath(),
                    "pos", ore.toShortString());
                workMineFace(player, world, ore, "mining nearby exposed ore");
                return true;
            }
        }

        // 3. Still water directly within reach while carrying an empty bucket (and 0 water buckets): fill it on the spot!
        if (healthyForNonFood && GuiHands.countItem(player, Items.BUCKET) > 0 && GuiHands.countItem(player, Items.WATER_BUCKET) == 0
                && motor.findHotbarItem(Items.BUCKET) >= 0) {
            BlockPos water = findArmReachStillWater(player, world);
            if (water != null) {
                int slot = motor.findHotbarItem(Items.BUCKET);
                motor.lookAtPoint(Vec3d.ofCenter(water), Motor.LookMode.FINE);
                if (motor.currentAimErrorDeg() <= 8.0 && motor.useBucket(slot, water)) {
                    if (tracer != null) tracer.event("opportunistic_resource", "kind", "water_bucket", "pos", water.toShortString());
                }
                statusText = "scooping nearby water into bucket";
                return true;
            }
        }

        // Continue a short committed chase through intermittent optical sightings.
        if ((hunt.tracking() || !perception.visibleFoodAnimals().isEmpty() || !perception.observedBerries().isEmpty())
                && !isUndergroundOrRoofed(player, world)
                && HuntPursuit.needsFood(GuiHands.countEdibleFood(player, false), countRawMeat(player),
                    player.getHungerManager().getFoodLevel())) {
            if (hunt.tracking() && pursueFood(player, world, currentTick, null, true)) return true;
            BlockPos nearBerry = (player.getHealth() >= 8.0f || player.getHungerManager().getFoodLevel() <= 6)
                ? perception.nearestObserved(perception.observedBerries(), feet, 4.2, blacklistedTargets)
                : null;
            if (nearBerry != null && player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(nearBerry)) <= Motor.REACH_SQ
                    && motor.findAimPoint(nearBerry) != null) {
                BlockState bSt = world.getBlockState(nearBerry);
                boolean ripe = bSt.isOf(Blocks.SWEET_BERRY_BUSH)
                    && bSt.contains(net.minecraft.block.SweetBerryBushBlock.AGE)
                    && bSt.get(net.minecraft.block.SweetBerryBushBlock.AGE) >= 2;
                if (!ripe) {
                    blacklistedTargets.add(nearBerry);
                } else {
                    if (motor.interactBlock(nearBerry)) {
                        blacklistedTargets.add(nearBerry);
                        if (tracer != null) tracer.event("opportunistic_resource", "kind", "sweet_berries", "pos", nearBerry.toShortString());
                    }
                    statusText = "grabbing nearby sweet berries";
                    return true;
                }
            }

            return pursueFood(player, world, currentTick, null, true);
        } else if (hunt.tracking()) {
            hunt.release();
            route.clear();
        }
        return false;
    }

    private BlockPos findArmReachOpportunisticOre(ClientPlayerEntity player, ClientWorld world, int pickTier) {
        if (pickTier >= 3) {
            BlockPos diamond = reachableOre(player, world, MiningFace.Kind.DIAMOND, false, null);
            if (diamond != null) return diamond;
        }
        if (pickTier >= 2 && GuiHands.countItem(player, Items.RAW_IRON) + GuiHands.countItem(player, Items.IRON_INGOT) < 16) {
            BlockPos iron = reachableOre(player, world, MiningFace.Kind.IRON, false, null);
            if (iron != null) return iron;
        }
        if (pickTier >= 3) {
            BlockPos gold = reachableOre(player, world, MiningFace.Kind.GOLD, false, null);
            if (gold != null) return gold;
        }
        return pickTier >= 1 && GuiHands.countItem(player, Items.COAL) < 12
            ? reachableOre(player, world, MiningFace.Kind.COAL, false, null) : null;
    }

    private BlockPos findArmReachStillWater(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        for (BlockPos w : perception.observedWater()) {
            if (w.getSquaredDistance(feet) > 4.2 * 4.2) continue;
            var fs = world.getBlockState(w).getFluidState();
            if (fs.isIn(net.minecraft.registry.tag.FluidTags.WATER) && fs.isStill()
                    && player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(w)) <= Motor.REACH_SQ) {
                return w;
            }
        }
        return null;
    }

    /**
     * Prevents a stale async explore/navigate plan (computed ~7s earlier before a tree/ore/stone was spotted)
     * from yanking the player off a concrete nearby resource target it has already locked onto,
     * while always yielding immediately when hurt (HP < 12) or targeting something far away (> 14m)!
     */
    static boolean shouldPreserveLockedResourceTask(TaskKind activeKind, boolean hasLockedTargetBlock, TaskKind incomingHeadKind) {
        return shouldPreserveLockedResourceTask(activeKind, hasLockedTargetBlock, incomingHeadKind, 20.0f, 0.0);
    }

    static boolean shouldPreserveLockedResourceTask(TaskKind activeKind, boolean hasLockedTargetBlock,
                                                    TaskKind incomingHeadKind, float playerHealth, double targetDistSq) {
        if (!hasLockedTargetBlock || activeKind == null || incomingHeadKind == null) return false;
        if (playerHealth < 12.0f || targetDistSq > 14.0 * 14.0) return false;
        boolean incomingIsGenericMove = incomingHeadKind == TaskKind.EXPLORE || incomingHeadKind == TaskKind.NAVIGATE;
        if (!incomingIsGenericMove) return false;
        return activeKind == TaskKind.GATHER_WOOD
            || activeKind == TaskKind.MINE_STONE
            || activeKind == TaskKind.MINE_ORE
            || activeKind == TaskKind.GATHER_BLOCK
            || activeKind == TaskKind.GATHER_FLINT;
    }

    static boolean isSurfaceSeekingTask(TaskKind kind) {
        return kind == TaskKind.GATHER_WOOD
            || kind == TaskKind.GATHER_FOOD
            || kind == TaskKind.GATHER_FLINT
            || kind == TaskKind.FILL_WATER;
    }

    static int effectiveActiveTicks(int activeTicks, int climbTicksSpent) {
        return Math.max(0, activeTicks - Math.max(0, climbTicksSpent));
    }

    static int maxTaskTicks(TaskKind kind, boolean diagnosticRevealOres) {
        if (kind == TaskKind.EXPLORE_CAVE && !diagnosticRevealOres) return 10800;
        if (kind == TaskKind.MINE_ORE && !diagnosticRevealOres) return 9000;
        if (kind == TaskKind.MINE_ORE || kind == TaskKind.DIG_DOWN
                || kind == TaskKind.DESCEND_DROP || kind == TaskKind.EXPLORE_CAVE
                || kind == TaskKind.CAST_PORTAL) {
            return 6000;
        }
        return kind == TaskKind.MINE_STONE ? 3600 : 2400;
    }

    static boolean needsSpareWoodBeforeLavaCaving(int playerY, int woodUnits) {
        return playerY >= 48 && woodUnits < 12;
    }

    /**
     * Exact wood + crafting-table feasibility check for crafting recipes:
     * each 4-stick batch needs 2 planks, a missing 3x3 crafting table needs 4 planks,
     * and each log converts to 4 planks. Prevents local fallback loops like trying to
     * craft stone_axe with 1 stick + 1 plank + 0 logs (which fails "need planks for sticks").
     */
    static boolean hasWoodForRecipe(int neededSticks, int neededPlanks, boolean needsTable,
                                    int sticks, int planks, int logs, boolean hasTable) {
        int plankSupply = planks + logs * 4;
        int stickBatches = neededSticks > sticks ? ((neededSticks - sticks + 3) / 4) : 0;
        int plankNeed = neededPlanks + stickBatches * 2 + (needsTable && !hasTable ? 4 : 0);
        return plankSupply >= plankNeed;
    }

    /**
     * Pure feasibility check for crafting one stone pickaxe from carried materials:
     * 3 rock, 2 sticks (or 2 planks to make them), and a crafting table that is carried, nearby,
     * or craftable from 4 more planks. Logs count as 4 planks each.
     */
    static boolean canCraftStonePickaxe(int stone, int sticks, int planks, int logs, boolean hasTable) {
        return stone >= 3 && hasWoodForRecipe(2, 0, true, sticks, planks, logs, hasTable);
    }

    private boolean canCraftStonePickaxeNow(ClientPlayerEntity player) {
        boolean hasTable = GuiHands.countItem(player, Items.CRAFTING_TABLE) > 0
            || findNearbyWorkstation(player, client.world, Blocks.CRAFTING_TABLE, 10.0) != null;
        return canCraftStonePickaxe(GuiHands.countStone(player), GuiHands.countItem(player, Items.STICK),
            GuiHands.countPlanks(player), GuiHands.countLogs(player), hasTable);
    }

    /** True if a portal cast is running, or a real pool candidate exists and no recent scan failed. */
    private boolean portalLavaCandidate(ClientPlayerEntity player) {
        if (portal == null) return false;
        if (portal.isActive()) return true;
        if (lastTick < portalRetryAfterTick) return false;
        return portal.hasObservedLavaPoolSite(player, client.world)
            || hasNearbyLavaSources(player, MIN_PORTAL_LAVA_SOURCES);
    }

    private boolean ensureMiningPickaxeOrCraft(ClientPlayerEntity player, int currentTick) {
        int tier = bestPickaxeTier(player);
        boolean canCraftStonePick = canCraftStonePickaxeNow(player);
        if (tier < 1 || (tier < 2 && player.getBlockY() <= 48 && canCraftStonePick)) {
            if (canCraftStonePick) {
                Task resume = active;
                if (resume != null && (queue.isEmpty() || !queue.peekFirst().id().equals(resume.id()))) {
                    queue.addFirst(resume);
                }
                queue.addFirst(new Task("local-repick-" + currentTick, TaskKind.CRAFT, "stone_pickaxe", 1, null, true, "local"));
                finishActive("partial", "crafting replacement stone pickaxe", currentTick);
                return false;
            }
            if (tier < 1) {
                finishActive("failed", "out of pickaxes; need replacement pickaxe", currentTick);
                return false;
            }
        }
        int bestPickTier = bestPickaxeTier(player);
        if (!ensureToolInHotbar(player, st -> pickaxeTier(st.getItem()) >= Math.max(1, bestPickTier))) {
            statusText = "moving pickaxe to hotbar";
            return false;
        }
        return true;
    }

    private void tickDigDown(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        int targetY = active.pos() != null ? active.pos().getY() : active.count();
        if (player.getBlockY() <= targetY) {
            if (descent != null && descent.isActivelyDescending()) descent.clearActive();
            finishActive("completed", "reached y=" + player.getBlockY(), currentTick);
            return;
        }
        if (!ensureMiningPickaxeOrCraft(player, currentTick)) {
            return;
        }
        if (player.getBlockY() <= 54
                && GuiHands.countItem(player, Items.TORCH) > 0
                && motor.findHotbarItem(Items.TORCH) < 0) {
            if (!ensureToolInHotbar(player, st -> st.isOf(Items.TORCH))) {
                statusText = "moving torches to hotbar";
                return;
            }
        }
        // If already executing a SafeDescent maneuver into an encountered giant cavern/drop, let it finish!
        if (descent != null && descent.isActivelyDescending()) {
            SafeDescent.RunStatus ds = descent.tickActiveDescent(player, world, currentTick);
            statusText = descent.statusText();
            if (ds == SafeDescent.RunStatus.COMPLETED || ds == SafeDescent.RunStatus.REFUSED || ds == SafeDescent.RunStatus.FAILED) {
                safeDescentCooldownUntilTick = currentTick + (ds == SafeDescent.RunStatus.COMPLETED ? 80 : 300);
                route.clear();
            }
            return;
        }
        // If we encounter a real observed sharp cavern drop (> 4 blocks) while digging down, evaluate SafeDescent!
        if (descent != null && currentTick >= safeDescentCooldownUntilTick
                && player.getBlockY() > targetY + 4 && activeTicks > 10) {
            SafeDescent.Overlook ov = descent.lastOverlook();
            if (ov != null && ov.dropDepth() >= 5 && (!ov.floorObserved() || ov.landingY() >= targetY - 12)) {
                SafeDescent.Decision dec = descent.lastDecision();
                if (dec.shouldDescend() || ov.landingLava()) {
                    route.clear();
                    descent.startDescent(player, world, descent.preferredMethod(), targetY, active.pos());
                    statusText = descent.statusText();
                    return;
                }
            }
        }
        if (isWetSurfaceSpot(player, world)) {
            clearRouteForExplore();
            exploreForResources(player, world, currentTick, "moving to dry land before descending");
            return;
        }
        // If digging down breaks into (or is right beside) an open natural cave/ravine with unvisited passages,
        // visible cave light, or lava, IMMEDIATELY stop burying through solid stone and explore the natural cave!
        BlockPos feet = player.getBlockPos();
        if (activeTicks > 20 && world.getLightLevel(net.minecraft.world.LightType.SKY, feet) <= 6) {
            BlockPos glow = perception.nearestCaveLight(feet, 72.0, blacklistedTargets);
            BlockPos nearLava = perception.nearestObserved(perception.observedLava(), feet, 32.0, null);
            int openFrontiers = caves != null ? caves.countNearbyUnvisitedFrontiers(perception, feet, 34.0) : 0;
            boolean canEnter = caves == null || caves.canBreakIntoCave(currentTick);
            CaveExplorer.Entrance nearRavine = (caves != null && canEnter) ? caves.pickBestSurfaceEntrance(feet) : null;
            boolean closeUnexploredRavine = nearRavine != null && nearRavine.ravineLike
                && nearRavine.pos.getSquaredDistance(feet) <= 28.0 * 28.0
                && nearRavine.minSeenY < feet.getY() - 3;
            boolean hasUnvisitedGlow = glow != null && (caves == null || !caves.isVisitedOrUnreachable(glow));
            if (shouldBreakIntoOpenCaveFromDigDown(hasUnvisitedGlow, nearLava != null, openFrontiers, canEnter, closeUnexploredRavine)) {
                if (caves != null) {
                    if (closeUnexploredRavine && openFrontiers < 4) {
                        caves.beginApproachEntrance(nearRavine, currentTick);
                    } else {
                        caves.beginExploringCave(feet, currentTick, true);
                    }
                }
                String reason = hasUnvisitedGlow ? "with visible distant cave light"
                    : (nearLava != null ? "with nearby lava"
                        : (closeUnexploredRavine ? "beside an unexplored deep ravine"
                            : "with " + openFrontiers + " open cave passages"));
                finishActive("partial",
                    "broke into open natural cave at y=" + feet.getY() + " " + reason + " — explore_cave recommended",
                    currentTick);
                return;
            }
        }
        Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, active.safeMode());
        if (caves != null) {
            caves.recordManualDescentProgress(feet, rockBrokenCount + soilBlocksBroken + route.blocksBrokenCount(), currentTick);
        }
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.reachY(targetY), opts, currentTick);
        statusText = "digging staircase to y=" + targetY;
        if (st == RouteExecutor.Status.STUCK) {
            finishActive("partial", "stuck digging down at y=" + player.getBlockY(), currentTick);
        }
    }

    private void tickDescendDrop(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (descent == null) {
            finishActive("failed", "descent subsystem unavailable", currentTick);
            return;
        }
        if (!descent.isActivelyDescending()) {
            SafeDescent.Method req = SafeDescent.Method.parse(active.target());
            int desiredY = active.pos() != null ? active.pos().getY()
                : (active.count() != 0 ? active.count() : Integer.MIN_VALUE);
            descent.startDescent(player, world, req, desiredY, active.pos());
        }
        SafeDescent.RunStatus ds = descent.tickActiveDescent(player, world, currentTick);
        statusText = descent.statusText().isEmpty() ? "descending cavern drop" : descent.statusText();
        switch (ds) {
            case COMPLETED -> finishActive("completed",
                "descended via " + descent.activeMethodName() + " to y=" + player.getBlockY(), currentTick);
            case REFUSED -> finishActive("refused",
                "refused unsafe drop: " + descent.refusedHazard(), currentTick);
            case FAILED -> finishActive("failed",
                "descent failed at y=" + player.getBlockY(), currentTick);
            default -> {}
        }
    }

    SurfaceSurvey.Snapshot surfaceSurvey() { return survey.snapshot(); }

    private void resetSurfaceWork() {
        survey = new SurfaceSurvey();
        hunt = new HuntPursuit();
        pursuitRoute = canopyExit = surveyedPool = null;
        outdatedDrop = null;
        canopyLastPos = exploreLastPos = null;
        blockedCanopyFloor = null;
        blockedCanopyUntil = 0;
        canopySearchTicks = canopyStuckTicks = canopyRetryTick = 0;
        exploreFlipCount = exploreClimbTicks = exploreStuckTicks = 0;
        exploreClimbingOut = overlandWaypoint = false;
        overlandDetourUntil = surveyRecenterTick = 0;
        sideStepUntil = 0;
    }

    private Task localLavaSearch(ClientPlayerEntity player) {
        survey.request();
        return survey.pending() && !hasNearbyLavaSources(player, 4)
            ? localTask(TaskKind.EXPLORE, "surface", 90, null)
            : localTask(TaskKind.EXPLORE_CAVE, "lava", -54, null);
    }

    private boolean hasNearbyLavaSources(ClientPlayerEntity player, int minimum) {
        if (perception.observedLava().size() < minimum) return false;
        BlockPos feet = player.getBlockPos();
        int sources = 0;
        for (BlockPos p : perception.observedLava()) {
            if (p.getSquaredDistance(feet) > 40 * 40) continue;
            BlockState seen = perception.getObserved(p);
            if (seen != null && seen.getFluidState().isIn(net.minecraft.registry.tag.FluidTags.LAVA)
                    && seen.getFluidState().isStill() && ++sources >= minimum) return true;
        }
        return false;
    }

    private Task admitSurfaceTask(Task task, ClientPlayerEntity player, ClientWorld world, int tick) {
        overlandWaypoint = false;
        overlandDetourUntil = 0;
        sideStepUntil = 0;
        if (task == null) return null;
        if (task.kind() == TaskKind.HUNT_ENTITY) {
            hunt.release();
            String target = task.target() == null ? "" : VanillaRecipeCatalog.stripNamespace(task.target().trim().toLowerCase());
            Item meat = huntMeat(target);
            huntLootAtStart = meat == null ? 0 : GuiHands.countItem(player, meat);
        }
        boolean navigate = task.kind() == TaskKind.NAVIGATE && task.pos() != null;
        overlandWaypoint = navigate && SurfaceSurvey.overland(player.getBlockPos(), task.pos())
            && !isUndergroundOrRoofed(player, world);
        boolean fallback = SurfaceSurvey.fallbackOrder(task.kind(), task.target());
        boolean lava = (fallback || task.kind() == TaskKind.EXPLORE) && SurfaceSurvey.lava(task.target());
        boolean leadsToSearch = navigate && task.pos().getY() < 54 && (survey.underway() || queue.stream().anyMatch(next ->
            next.kind() == TaskKind.EXPLORE_CAVE && SurfaceSurvey.lava(next.target())));
        if (lava || leadsToSearch || ("nether_portal".equals(goal) && PortalCaster.hasCastingKit(player)
                && (fallback || overlandWaypoint || task.kind() == TaskKind.EXPLORE))) {
            survey.request();
            survey.poolFound(false); // revalidate any old shore before relying on it again
        }
        // A drop or descent waypoint chosen from a stale overlook is not reusable after
        // walking hundreds of blocks. Survey first; ask for a fresh approach afterwards.
        boolean unsupportedCast = task.kind() == TaskKind.CAST_PORTAL && portal != null && !portal.isActive()
            && perception.observedLava().size() < MIN_PORTAL_LAVA_SOURCES;
        if (survey.pending() && (leadsToSearch || task.kind() == TaskKind.DESCEND_DROP || unsupportedCast)
                && !hasNearbyLavaSources(player, 4) && (descent == null || !descent.isActivelyDescending())) {
            finishActive("partial", "deferred until the surface lava survey has a destination", tick);
            return localTask(TaskKind.EXPLORE, "surface", 90, null);
        }
        return task;
    }

    private boolean preserveSurfaceWork(Task incoming, int tick) {
        if (active == null || client.player == null || client.player.getHealth() <= 8) return false;
        boolean fallback = SurfaceSurvey.fallbackOrder(incoming.kind(), incoming.target());
        if (hunt.committed(tick) && (fallback || incoming.kind() == TaskKind.EXPLORE || incoming.kind() == TaskKind.NAVIGATE)) {
            if (incoming.kind() == TaskKind.DESCEND_DROP) outdatedDrop = incoming;
            return true;
        }
        return fallback && survey.pending() && !hasNearbyLavaSources(client.player, 4)
            && (overlandWaypoint || active.kind() == TaskKind.EXPLORE
                || SurfaceSurvey.fallbackOrder(active.kind(), active.target()));
    }

    private boolean tickSurfaceTravel(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (descent != null && descent.isActivelyDescending()) return false;
        if (active == outdatedDrop) {
            outdatedDrop = null;
            finishActive("partial", "old overlook no longer applies after pursuing food", tick);
            return true;
        }
        boolean fallback = SurfaceSurvey.fallbackOrder(active.kind(), active.target());
        boolean explore = active.kind() == TaskKind.EXPLORE;
        if (!overlandWaypoint && !explore && !fallback) return false;
        if (survey.pending()) {
            boolean underground = isUndergroundOrRoofed(player, world);
            boolean land = !underground && !player.isTouchingWater() && !player.isInLava();
            if (land && !survey.underway()) {
                double preferred = overlandWaypoint
                    ? Math.atan2(active.pos().getZ() - player.getZ(), active.pos().getX() - player.getX())
                    : surfaceMacroHeadingSet ? surfaceMacroHeadingRad : Math.toRadians(player.getYaw() + 90);
                exploreHeadingRad = pickBestDryHeading(player, world, preferred, false, false);
                surfaceMacroHeadingRad = exploreHeadingRad;
                surfaceMacroHeadingSet = true;
            }
            survey.observe(player.getPos(), tick, land, exploreHeadingRad);
            if (land && caves != null) caves.resumeSurfaceScout(tick);
            if (perception.observedLava().size() >= MIN_PORTAL_LAVA_SOURCES && portal != null
                    && tick >= portalRetryAfterTick && portal.hasObservedLavaPoolSite(player, world)) {
                survey.poolFound(true);
                finishActive("completed", "found a castable lava pool during the overland survey", tick);
                return true;
            }
            if (hasNearbyLavaSources(player, 4) && surveyLavaRim(player, tick, underground)) return true;
            if (!survey.pending()) {
                route.clear();
                if (explore) {
                    SurfaceSurvey.Snapshot result = survey.snapshot();
                    finishActive("completed", "surface survey: " + result.phase() + ", " + result.netBlocks() + " net blocks", tick);
                    return true;
                }
            } else if (fallback) {
                if (underground) climbToSurface(player, world, tick, "returning to land for lava survey");
                else exploreForResources(player, world, tick, "surveying overland for lava");
                return true;
            }
        }
        if (!overlandWaypoint) return false;
        BlockPos dest = active.pos();
        double range = active.count() > 0 ? Math.max(1.5, active.count()) : 2.5;
        if (player.getBlockPos().getSquaredDistance(dest) <= range * range) {
            finishActive("completed", "arrived at surface destination", tick);
            return true;
        }
        if (tick < overlandDetourUntil || player.isTouchingWater() || canopyExit != null
                || world.getBlockState(player.getBlockPos().down()).getBlock() instanceof LeavesBlock) {
            exploreForResources(player, world, tick, "skirting terrain toward surface waypoint");
            return true;
        }
        // The altitude of a distant waypoint is not a request to tunnel under every hill.
        boolean distant = Math.hypot(dest.getX() - player.getX(), dest.getZ() - player.getZ()) > range + 8;
        Pathfinder.Goal waypoint = distant ? Pathfinder.Goal.nearXZ(dest.getX(), dest.getZ(), range)
            : Pathfinder.Goal.near(dest, range);
        RouteExecutor.Status st = navigateToward(player, waypoint, Pathfinder.Options.surface(0, player.getHealth() > 10), tick);
        statusText = "walking overland to " + dest.toShortString();
        if (st == RouteExecutor.Status.STUCK || st == RouteExecutor.Status.COMPLETE) {
            route.clear();
            if (!distant) {
                finishActive("partial", "no walkable surface approach to waypoint", tick);
            } else {
                double direct = Math.atan2(dest.getZ() - player.getZ(), dest.getX() - player.getX());
                exploreHeadingRad = pickBestDryHeading(player, world, direct, true, true);
                overlandDetourUntil = tick + 35;
            }
        }
        return true;
    }

    private boolean surveyLavaRim(ClientPlayerEntity player, int tick, boolean underground) {
        BlockPos feet = player.getBlockPos();
        BlockPos nearest = perception.nearestObserved(perception.observedLava(), feet, 40, null);
        if (nearest == null) return false;
        if (surveyedPool == null || nearest.getSquaredDistance(surveyedPool) > 24 * 24) {
            surveyedPool = nearest.toImmutable();
            lavaSurveyTarget = null;
            visitedLavaRimSpots.clear();
            lavaSurveyTicks = 0;
        }
        if (lavaSurveyTicks >= 900 || visitedLavaRimSpots.size() >= 8) return false;
        if (lavaSurveyTarget == null) {
            lavaSurveyTarget = pickNextLavaRimTarget(feet);
            if (lavaSurveyTarget == null) return false;
            lavaSurveyTargetTicks = 0;
            route.clear();
        }
        lavaSurveyTicks++;
        lavaSurveyTargetTicks++;
        Pathfinder.Options opts = underground ? Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true)
            : Pathfinder.Options.surface(0, player.getHealth() > 10f);
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.near(lavaSurveyTarget.up(), 3.8), opts, tick);
        statusText = "surveying observed lava for a casting shore";
        if (st == RouteExecutor.Status.STUCK || st == RouteExecutor.Status.COMPLETE
                || lavaSurveyTargetTicks >= 160 || lavaSurveyTicks >= 900 || feet.getSquaredDistance(lavaSurveyTarget) <= 4.5 * 4.5) {
            visitedLavaRimSpots.add(lavaSurveyTarget);
            visitedLavaRimSpots.add(feet.toImmutable());
            lavaSurveyTarget = null;
            route.clear();
        }
        return true;
    }

    private void tickExploreCave(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (!ensureMiningPickaxeOrCraft(player, currentTick)) {
            return;
        }
        if (player.getBlockY() <= 54
                && GuiHands.countItem(player, Items.TORCH) > 0
                && motor.findHotbarItem(Items.TORCH) < 0) {
            if (!ensureToolInHotbar(player, st -> st.isOf(Items.TORCH))) {
                statusText = "moving torches to hotbar";
                return;
            }
        }
        boolean lavaSearch = SurfaceSurvey.lava(active.target());
        if (lavaSearch) {
            if (portal != null && currentTick >= portalRetryAfterTick && portal.hasObservedLavaPoolSite(player, world)) {
                survey.poolFound(true);
                finishActive("completed", "spotted lava pool for portal casting", currentTick);
                return;
            }
            if (hasNearbyLavaSources(player, 4) && surveyLavaRim(player, currentTick, isUndergroundOrRoofed(player, world))) return;
            int targetY = active.count() != 0 ? active.count() : -54;
            if (caves == null) {
                tickDescentAndBranchMine(player, world, "lava", targetY, currentTick);
                return;
            }
            BlockPos feet = player.getBlockPos();
            int skyLight = world.getLightLevel(net.minecraft.world.LightType.SKY, feet);
            boolean insideCave = CaveExplorer.isInsideNaturalCave(feet.getY(), skyLight, hasRockRoofAbove(world, feet));
            BlockPos visibleGlow = perception.nearestCaveLight(feet, 96.0, blacklistedTargets);
            boolean hasUnvisitedGlow = visibleGlow != null && !caves.isVisitedOrUnreachable(visibleGlow);
            int openFrontiers = caves.countNearbyUnvisitedFrontiers(perception, feet, 48.0);
            boolean hasOpenCave = caves.mode() == CaveExplorer.Mode.EXPLORING_CAVE
                || hasUnvisitedGlow
                || (insideCave && openFrontiers >= 3);
            if (insideCave && hasOpenCave && caves.mode() != CaveExplorer.Mode.EXPLORING_CAVE) {
                caves.beginExploringCave(feet, currentTick, true);
                route.clear();
            }
            // Only bypass cave search to staircase directly down when we are NOT in an open cave with passages or light ahead!
            if (!hasOpenCave && caves.mode() != CaveExplorer.Mode.APPROACHING_ENTRANCE && !insideCave) {
                CaveExplorer.Entrance entrance = caves.pickBestSurfaceEntrance(feet);
                if (entrance != null) {
                    caves.beginApproachEntrance(entrance, currentTick);
                    route.clear();
                }
            }
            if (!hasOpenCave && caves.mode() != CaveExplorer.Mode.APPROACHING_ENTRANCE && player.getBlockY() > targetY + 12) {
                tickDescentAndBranchMine(player, world, "lava", targetY, currentTick);
                return;
            }
            tickCaveSearch(player, world, Perception.OreKind.DIAMOND, targetY, currentTick);
            return;
        }
        Perception.OreKind oreKind = parseOreKind(active.target());
        int targetY = active.count() != 0 ? active.count() : switch (oreKind) {
            case COAL -> 48;
            case IRON -> 16;
            case DIAMOND -> -54;
        };
        // If we already spotted visible target ore while exploring, finish cleanly so mine_ore grabs it!
        if (!perception.nearestOreTargets(oreKind, player.getBlockPos(), 1, blacklistedTargets).isEmpty()) {
            finishActive("completed", "spotted visible " + active.target() + " ore in cave", currentTick);
            return;
        }
        if (caves == null) {
            tickDescentAndBranchMine(player, world, active.target(), targetY, currentTick);
            return;
        }
        tickCaveSearch(player, world, oreKind, targetY, currentTick);
    }

    /** Picks an unvisited viewpoint along the perimeter of the currently observed lava lake. */
    private BlockPos pickNextLavaRimTarget(BlockPos feet) {
        Set<BlockPos> observed = perception.observedLava();
        if (observed.size() < 4) return null;
        BlockPos nearest = perception.nearestObserved(observed, feet, 32.0, null);
        if (nearest == null) return null;
        if (visitedLavaRimSpots.isEmpty() && feet.getSquaredDistance(nearest) > 5.0 * 5.0) {
            return nearest.toImmutable();
        }
        int poolY = nearest.getY();
        BlockPos best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (BlockPos lv : observed) {
            if (Math.abs(lv.getY() - poolY) > 2) continue;
            double distSq = feet.getSquaredDistance(lv);
            if (distSq > 32.0 * 32.0 || distSq < 4.5 * 4.5) continue;
            boolean tooCloseToVisited = false;
            for (BlockPos v : visitedLavaRimSpots) {
                if (v.getSquaredDistance(lv) < 5.5 * 5.5) {
                    tooCloseToVisited = true;
                    break;
                }
            }
            if (tooCloseToVisited) continue;

            boolean isRimEdge = false;
            boolean hasSolidShore = false;
            for (Direction d : Direction.Type.HORIZONTAL) {
                BlockPos adj = lv.offset(d);
                if (!observed.contains(adj)) {
                    isRimEdge = true;
                    BlockState st = perception.getObserved(adj);
                    if (st != null && Perception.isSolidSupport(st)) {
                        hasSolidShore = true;
                    }
                }
            }
            double dist = Math.sqrt(distSq);
            double score = (isRimEdge ? 8.0 : 0.0)
                + (hasSolidShore ? 4.0 : 0.0)
                - Math.abs(dist - 10.0) * 0.6;
            if (score > bestScore) {
                bestScore = score;
                best = lv.toImmutable();
            }
        }
        return best;
    }

    /**
     * Human-like cave & ravine search loop (100% perception-honest):
     * 1) Scout surface for shaded cave mouths & deep ravines (preferring ravines and deep openings)
     * 2) Enter caves, opportunistically mine useful nearby exposed coal/iron along the way, and follow deep frontiers
     * 3) Use SafeDescent when encountering deep safe cavern/ravine drops
     * 4) Exit shallow dead-end caves back to surface to find larger/deeper caves or ravines
     * 5) Transition cleanly to cardinal branch-mining once already deep underground or after surface scouting times out
     */
    private void tickCaveSearch(ClientPlayerEntity player, ClientWorld world,
                                Perception.OreKind desiredOre, int targetY, int currentTick) {
        BlockPos feet = player.getBlockPos();
        int skyLight = world.getLightLevel(net.minecraft.world.LightType.SKY, feet);
        boolean insideCave = CaveExplorer.isInsideNaturalCave(feet.getY(), skyLight, hasRockRoofAbove(world, feet));

        // 0. If currently executing a SafeDescent into a cavern or ravine, let it finish cleanly!
        if (descent != null && descent.isActivelyDescending()) {
            SafeDescent.RunStatus ds = descent.tickActiveDescent(player, world, currentTick);
            statusText = descent.statusText();
            if (ds == SafeDescent.RunStatus.COMPLETED || ds == SafeDescent.RunStatus.REFUSED || ds == SafeDescent.RunStatus.FAILED) {
                safeDescentCooldownUntilTick = currentTick + (ds == SafeDescent.RunStatus.COMPLETED ? 80 : 300);
                route.clear();
            }
            return;
        }

        // 1. Opportunistically mine close visible useful coal or iron inside a cave so shallow caves still pay off!
        if (insideCave && caves.mode() == CaveExplorer.Mode.EXPLORING_CAVE) {
            BlockPos bonusOre = findOpportunisticCaveOre(player, world, desiredOre);
            if (bonusOre != null) {
                if (canAimAt(player, bonusOre)) {
                    workMineFace(player, world, bonusOre, "mining exposed cave ore");
                    return;
                }
                RouteExecutor.Status bst = navigateToward(player, Pathfinder.Goal.interactReach(bonusOre, 3.3),
                    Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true), currentTick);
                statusText = "approaching exposed cave ore";
                if (bst == RouteExecutor.Status.COMPLETE) {
                    clearMineOcclusion(player, world, bonusOre);
                } else if (bst == RouteExecutor.Status.STUCK) {
                    blacklistedTargets.add(bonusOre);
                    route.clear();
                }
                return;
            }
        }

        switch (caves.mode()) {
            case APPROACHING_ENTRANCE -> {
                CaveExplorer.Entrance ent = caves.activeEntrance();
                if (ent == null || ent.exhausted) {
                    caves.setMode(CaveExplorer.Mode.SURFACE_SCOUT, currentTick);
                    route.clear();
                    return;
                }
                double distSq = feet.getSquaredDistance(ent.pos);
                // Reached the cave mouth or ravine lip? Enter and scan the interior!
                if (insideCave || distSq <= 4.5 * 4.5) {
                    caves.beginExploringCave(feet, currentTick);
                    caves.beginGlance(player.getYaw(), 14);
                    route.clear();
                    statusText = ent.ravineLike ? "inspecting ravine opening" : "entering cave mouth";
                    return;
                }
                // Check SafeDescent if we arrived right at a ravine rim overlooking a deep drop
                if (tryStartCaveSafeDescent(player, world, targetY)) return;

                Pathfinder.Options opts = distSq <= 12.0 * 12.0
                    ? Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true)
                    : Pathfinder.Options.surface(scaffoldCount(player), player.getHealth() > 10f);
                RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.near(ent.pos, 2.8), opts, currentTick);
                statusText = ent.ravineLike
                    ? "heading to ravine (" + (int) Math.round(Math.sqrt(distSq)) + "m)"
                    : "heading to cave entrance (" + (int) Math.round(Math.sqrt(distSq)) + "m)";
                if (st == RouteExecutor.Status.STUCK) {
                    caves.markActiveEntranceExhausted(currentTick);
                    caves.setMode(CaveExplorer.Mode.SURFACE_SCOUT, currentTick);
                    route.clear();
                }
            }

            case EXPLORING_CAVE -> {
                // Brief natural pause-glance at cave bends to map dark branches & ores on walls
                if (caves.tickGlance()) {
                    motor.lookAroundHumanized(caves.glanceBaseYaw(), 12.0f, 48.0f, 9.0f, currentTick, Motor.LookMode.SCAN);
                    statusText = "scanning cave passages (y=" + feet.getY() + ")";
                    return;
                }

                // If overlooking a safe deep cavern/ravine drop, use SafeDescent (waterfall / boat / cliff stair / edge blocks)!
                if (tryStartCaveSafeDescent(player, world, targetY)) return;

                // Prioritize investigating visible distant cave light glows (often underground lava pools!)
                Double lavaAudioRad = perception.recentLavaAudioBearing(currentTick);
                BlockPos visibleGlow = perception.nearestCaveLight(feet, 96.0, blacklistedTargets);
                if (visibleGlow != null && caves.isVisitedOrUnreachable(visibleGlow)) {
                    visibleGlow = null;
                }
                if (caveLightTarget != null) {
                    if (caves.isVisitedOrUnreachable(caveLightTarget) || blacklistedTargets.contains(caveLightTarget)
                            || feet.getSquaredDistance(caveLightTarget) <= 4.5 * 4.5) {
                        caves.markFrontierUnreachable(caveLightTarget);
                        caveLightTarget = null;
                        caveLightTargetTicks = 0;
                        route.clear();
                        caves.beginGlance(player.getYaw(), 10);
                    }
                }
                if (caveLightTarget == null && visibleGlow != null
                        && feet.getSquaredDistance(visibleGlow) <= 28.0 * 28.0) {
                    caveLightTarget = visibleGlow.toImmutable();
                    caveLightTargetTicks = 0;
                    route.clear();
                }
                if (caveLightTarget != null) {
                    caveLightTargetTicks++;
                    RouteExecutor.Status lst = navigateWalkFirstInOpenCave(player, Pathfinder.Goal.near(caveLightTarget, 3.5), currentTick);
                    int lDist = (int) Math.round(Math.sqrt(feet.getSquaredDistance(caveLightTarget)));
                    statusText = "investigating distant cave light (" + lDist + "m)";
                    if (lst == RouteExecutor.Status.STUCK || caveLightTargetTicks > 200) {
                        caves.markFrontierUnreachable(caveLightTarget);
                        blacklistedTargets.add(caveLightTarget);
                        caveLightTarget = null;
                        caveLightTargetTicks = 0;
                        route.clear();
                    } else if (lst == RouteExecutor.Status.COMPLETE) {
                        caves.markFrontierUnreachable(caveLightTarget);
                        caveLightTarget = null;
                        caveLightTargetTicks = 0;
                        caves.beginGlance(player.getYaw(), 10);
                        route.clear();
                    }
                    return;
                }

                BlockPos frontier = caves.activeFrontier();
                if (frontier != null && (caves.isVisitedOrUnreachable(frontier) || feet.getSquaredDistance(frontier) <= 2.6 * 2.6)) {
                    caves.markFrontierVisited(frontier);
                    frontier = null;
                    route.clear();
                    caves.beginGlance(player.getYaw(), 10);
                }
                if (frontier == null) {
                    frontier = caves.selectBestCaveFrontier(perception, feet, player.getYaw(), targetY, lavaAudioRad, visibleGlow);
                    if (frontier != null) {
                        caves.setActiveFrontier(frontier);
                        route.clear();
                    }
                }

                CaveExplorer.CaveVerdict verdict = caves.evaluateCurrentCave(
                    feet.getY(), targetY, frontier != null, false, visibleGlow != null, currentTick);
                if (verdict == CaveExplorer.CaveVerdict.EXIT_SHALLOW_CAVE) {
                    caves.markCavePocketExhausted(perception.observedCaveSights(), feet, currentTick);
                    if (caves.exhaustedCaveCount() >= 3) {
                        caves.setMode(CaveExplorer.Mode.DEEP_BRANCH_MINE, currentTick);
                        statusText = "3 shallow caves checked; digging staircase";
                    } else {
                        exitCaveTicks = 0;
                        caves.setMode(CaveExplorer.Mode.EXITING_SHALLOW_CAVE, currentTick);
                        statusText = "leaving shallow dead-end cave";
                    }
                    route.clear();
                    return;
                }
                if (verdict == CaveExplorer.CaveVerdict.TRANSITION_DEEP_MINE) {
                    caves.finishCaveIntoDeepMine(perception, feet, currentTick);
                    route.clear();
                    statusText = "cave pocket ended; digging staircase";
                    return;
                }

                if (frontier == null) {
                    // Brief look around to discover any newly visible passage before re-evaluating
                    caves.beginGlance(player.getYaw() + 90f, 12);
                    statusText = "checking cave branches";
                    return;
                }

                int fTicks = caves.incrementFrontierTicks();
                RouteExecutor.Status st = navigateWalkFirstInOpenCave(player, Pathfinder.Goal.near(frontier, 2.2), currentTick);
                statusText = "exploring cave toward y=" + frontier.getY() + " (" + desiredOre.name().toLowerCase() + ")";
                if (st == RouteExecutor.Status.STUCK || fTicks > 220) {
                    caves.markFrontierUnreachable(frontier);
                    route.clear();
                } else if (st == RouteExecutor.Status.COMPLETE) {
                    caves.markFrontierVisited(frontier);
                    caves.beginGlance(player.getYaw(), 10);
                    route.clear();
                }
            }

            case EXITING_SHALLOW_CAVE -> {
                exitCaveTicks++;
                boolean onSurface = (skyLight >= 11 && feet.getY() >= 56)
                    || (feet.getY() >= 62 && !hasRockRoofAbove(world, feet));
                if (onSurface) {
                    exitCaveTicks = 0;
                    caves.finishExitToSurface(currentTick);
                    exploreHeadingRad += Math.PI * 0.65;
                    route.clear();
                    statusText = "exited shallow cave; scouting surface";
                    return;
                }
                if (exitCaveTicks > 240) {
                    // Thick mountain roof or slow exit — don't stall; start descending cleanly to prime ore depth!
                    exitCaveTicks = 0;
                    caves.setMode(CaveExplorer.Mode.DEEP_BRANCH_MINE, currentTick);
                    route.clear();
                    statusText = "deep roof above; digging down instead";
                    return;
                }
                Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
                BlockPos exitPos = caves.caveEntryPos();
                boolean useEntry = exitPos != null && exitCaveTicks < 120
                    && feet.getSquaredDistance(exitPos) > 4.0 * 4.0 && exitPos.getY() >= feet.getY() - 2;
                Pathfinder.Goal exitGoal = useEntry
                    ? Pathfinder.Goal.near(exitPos, 2.5)
                    : Pathfinder.Goal.climbToY(Math.max(feet.getY() + 10, 66));
                RouteExecutor.Status st = navigateToward(player, exitGoal, opts, currentTick);
                statusText = "climbing out of shallow cave (y=" + feet.getY() + ")";
                if (st == RouteExecutor.Status.STUCK) {
                    if (useEntry) {
                        // Switch to direct upward staircase on next tick
                        exitCaveTicks = 120;
                        route.clear();
                    } else {
                        exitCaveTicks = 0;
                        caves.setMode(CaveExplorer.Mode.DEEP_BRANCH_MINE, currentTick);
                        route.clear();
                    }
                } else if (st == RouteExecutor.Status.COMPLETE && useEntry) {
                    exitCaveTicks = 120;
                    route.clear();
                }
            }

            case SURFACE_SCOUT -> {
                if (insideCave && (feet.getY() <= 46 || !caves.isNearExhaustedEntrance(feet, 18.0))) {
                    caves.beginExploringCave(feet, currentTick);
                    route.clear();
                    return;
                }
                CaveExplorer.Entrance ent = caves.pickBestSurfaceEntrance(feet);
                if (ent != null) {
                    caves.beginApproachEntrance(ent, currentTick);
                    route.clear();
                    statusText = ent.ravineLike ? "spotted ravine!" : "spotted cave mouth!";
                    return;
                }
                // After ~45s of surface scouting without spotting a cave/ravine (or 3 exhausted shallow caves,
                // or repeated coastal peninsula exploration stalls), transition cleanly into a safe staircase & branch mine!
                if (caves.surfaceScoutTimedOut(currentTick, 900) || caves.exhaustedCaveCount() >= 3
                        || (exploreAnchorStalls >= 3 && caves.surfaceScoutTimedOut(currentTick, 400))) {
                    exploreAnchorStalls = 0;
                    caves.setMode(CaveExplorer.Mode.DEEP_BRANCH_MINE, currentTick);
                    route.clear();
                    statusText = "no deep caves nearby; digging staircase";
                    return;
                }
                exploreForResources(player, world, currentTick, "scouting surface for caves & ravines");
                // Discrete curved downward glances over hillsides/cliffs so cave mouths and ravines pop right into sight!
                float moveYaw = (float) (Math.toDegrees(Math.atan2(Math.sin(exploreHeadingRad), Math.cos(exploreHeadingRad))) - 90.0);
                motor.lookAroundHumanized(moveYaw, 12.0f, 42.0f, 7.0f, currentTick, Motor.LookMode.NORMAL);
            }

            case DEEP_BRANCH_MINE -> {
                // ALWAYS prefer exploring an open natural cave/ravine over digging solid rock!
                Double lavaAudioRad = perception.recentLavaAudioBearing(currentTick);
                BlockPos visibleGlow = perception.nearestCaveLight(feet, 80.0, blacklistedTargets);
                boolean hasUnvisitedGlow = visibleGlow != null && !caves.isVisitedOrUnreachable(visibleGlow);
                if (hasUnvisitedGlow
                        || (caves.canBreakIntoCave(currentTick) && caves.countNearbyUnvisitedFrontiers(perception, feet, 42.0) >= 4)) {
                    BlockPos openCave = caves.selectBestCaveFrontier(
                        perception, feet, player.getYaw(), targetY, lavaAudioRad, hasUnvisitedGlow ? visibleGlow : null);
                    if (openCave != null && (hasUnvisitedGlow || openCave.getY() <= feet.getY() + 8)) {
                        caves.beginExploringCave(feet, currentTick, true);
                        caves.setActiveFrontier(openCave);
                        route.clear();
                        statusText = hasUnvisitedGlow ? "spotted cave light; exploring cavern" : "broke into cave; exploring passages";
                        return;
                    }
                }
                if (caves.canBreakIntoCave(currentTick)) {
                    CaveExplorer.Entrance nearEnt = caves.pickBestSurfaceEntrance(feet);
                    if (nearEnt != null && nearEnt.pos.getSquaredDistance(feet) <= 44.0 * 44.0
                            && (nearEnt.ravineLike || nearEnt.minSeenY < feet.getY() - 2)) {
                        caves.beginApproachEntrance(nearEnt, currentTick);
                        route.clear();
                        statusText = nearEnt.ravineLike ? "heading into nearby ravine" : "entering nearby natural cave";
                        return;
                    }
                }
                tickDescentAndBranchMine(player, world, desiredOre.name().toLowerCase(), targetY, currentTick);
            }
        }
    }

    /** True if a genuine stone/deepslate/dirt cave roof sits above `feet` (ignoring tree leaves/logs). */
    static boolean hasRockRoofAbove(ClientWorld world, BlockPos feet) {
        for (int dy = 2; dy <= 14; dy++) {
            BlockState st = world.getBlockState(feet.up(dy));
            if (st.isAir() || st.getBlock() instanceof LeavesBlock || st.isIn(BlockTags.LOGS)) continue;
            if (st.blocksMovement()) return true;
        }
        return false;
    }

    private boolean tryStartCaveSafeDescent(ClientPlayerEntity player, ClientWorld world, int targetY) {
        if (descent == null || lastTick < safeDescentCooldownUntilTick || player.getBlockY() <= targetY + 4) return false;
        SafeDescent.Overlook ov = descent.lastOverlook();
        if (ov == null || ov.dropDepth() < 5 || ov.landingLava() || !ov.floorObserved()) return false;
        if (ov.landingY() < targetY - 14) return false;
        SafeDescent.Decision dec = descent.lastDecision();
        if (!dec.shouldDescend()) return false;
        route.clear();
        descent.startDescent(player, world, descent.preferredMethod(), targetY, null);
        statusText = descent.statusText().isEmpty() ? "safely descending into cavern" : descent.statusText();
        return true;
    }

    private BlockPos findOpportunisticCaveOre(ClientPlayerEntity player, ClientWorld world, Perception.OreKind desired) {
        if (player.isTouchingWater() || player.isInLava() || player.getHealth() < 13
                || !perception.visibleHostiles().isEmpty() || InventoryTriage.freeSlots(player) < 2) return null;
        if (active != null
                && ("lava".equalsIgnoreCase(active.target()) || "lava_pool".equalsIgnoreCase(active.target()))
                && PortalCaster.hasCastingKit(player)) {
            return null;
        }
        BlockPos feet = player.getBlockPos();
        int pickTier = bestPickaxeTier(player);
        // Grab nearby exposed iron while caving for diamonds if low on iron (useful for shield/bucket/spare pickaxe)
        if (desired == Perception.OreKind.DIAMOND && pickTier >= 2
                && GuiHands.countItem(player, Items.RAW_IRON) + GuiHands.countItem(player, Items.IRON_INGOT) < 4) {
            List<BlockPos> iron = perception.nearestOreTargets(Perception.OreKind.IRON, feet, 2, blacklistedTargets);
            for (BlockPos p : iron) {
                if (p.getSquaredDistance(feet) <= 7.5 * 7.5 && safeMineSite(player, p)) {
                    return p;
                }
            }
        }
        // Grab nearby exposed coal ONLY when low on coal & torches (never waste time on extra coal!)
        if (desired != Perception.OreKind.COAL && pickTier >= 1
                && GuiHands.countItem(player, Items.COAL) < 6 && GuiHands.countItem(player, Items.TORCH) < 8) {
            List<BlockPos> coal = perception.nearestOreTargets(Perception.OreKind.COAL, feet, 2, blacklistedTargets);
            for (BlockPos p : coal) {
                if (p.getSquaredDistance(feet) <= 7.5 * 7.5 && safeMineSite(player, p)) {
                    return p;
                }
            }
        }
        return null;
    }

    /** Pure helper: never pull a hazard-detour lateral waypoint back downward into an aquifer/lava pocket. */
    static int branchWaypointY(int feetY, int targetY, boolean detouringHazard, boolean inWater) {
        if (inWater) return feetY + 3;
        if (detouringHazard) return feetY + 1;
        return Math.max(feetY - 3, Math.min(feetY + 3, targetY));
    }

    private void tickDescentAndBranchMine(ClientPlayerEntity player, ClientWorld world,
                                          String oreLabel, int targetY, int currentTick) {
        // Never start digging down from water or a flooded surface shoreline!
        if (isWetSurfaceSpot(player, world)) {
            clearRouteForExplore();
            exploreForResources(player, world, currentTick, "moving to dry land before mining " + oreLabel);
            return;
        }
        // Never keep descending or looping inside a flooded underground aquifer; climb straight onto dry rock first!
        if (player.isSubmergedInWater() || player.isTouchingWater()) {
            BlockPos feet = player.getBlockPos();
            if (descentLateralTicks < 160) {
                branchDirIndex = (branchDirIndex + 1) & 3;
                descentLateralTicks = 180;
                branchWaypoint = null;
            }
            Pathfinder.Options climbOpts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
            RouteExecutor.Status est = navigateToward(player, Pathfinder.Goal.climbToY(feet.getY() + 3), climbOpts, currentTick);
            if (est == RouteExecutor.Status.STUCK || player.isSubmergedInWater()) {
                // Directly swim/step toward any adjacent solid dry step-up block if A* cannot climb straight out
                BlockPos dryStep = findAdjacentDryStepOut(world, feet);
                if (dryStep != null) {
                    motor.moveToward(Vec3d.ofBottomCenter(dryStep), false, true, false, false);
                } else {
                    motor.requestJump();
                }
            }
            statusText = "climbing out of flooded aquifer";
            return;
        }
        Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, safeExcavationMode);
        if (player.getBlockY() > targetY + 3 && descentLateralTicks <= 0) {
            if (caves != null) {
                caves.recordManualDescentProgress(player.getBlockPos(), rockBrokenCount + soilBlocksBroken + route.blocksBrokenCount(), currentTick);
            }
            RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.reachY(targetY), opts, currentTick);
            statusText = "descending to y=" + targetY + " for " + oreLabel;
            if (st == RouteExecutor.Status.STUCK) {
                // Hit lava/water aquifer or unbreakable barrier while descending: step laterally above the hazard before continuing down!
                branchDirIndex = (branchDirIndex + 1) & 3;
                descentLateralTicks = 160;
                branchWaypoint = null;
                route.clear();
            }
        } else if (player.getBlockY() < targetY - 4 && descentLateralTicks <= 0) {
            RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.climbToY(targetY), opts, currentTick);
            statusText = "climbing to y=" + targetY + " for " + oreLabel;
            if (st == RouteExecutor.Status.STUCK) {
                branchDirIndex = (branchDirIndex + 1) & 3;
                descentLateralTicks = 160;
                branchWaypoint = null;
                route.clear();
            }
        } else {
            if (descentLateralTicks > 0) descentLateralTicks--;
            // Cardinal 1x2 branch-mining gallery (2x faster & half the pickaxe wear of diagonal tunnels!)
            int[][] dirs = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};
            BlockPos feet = player.getBlockPos();
            if (branchWaypoint == null || feet.getSquaredDistance(branchWaypoint) <= 2.5 * 2.5
                    || Math.abs(branchWaypoint.getY() - feet.getY()) > 4) {
                if (branchWaypoint != null && descentLateralTicks <= 0 && ++branchLegSegments >= 4) {
                    // Every ~64m, jog sideways 4 blocks and reverse direction (classic parallel strip mine!)
                    branchDirIndex = (branchDirIndex + 1) & 3;
                    branchLegSegments = 0;
                    int[] side = dirs[branchDirIndex];
                    branchWaypoint = feet.add(side[0] * 4, 0, side[1] * 4);
                    branchDirIndex = (branchDirIndex + 1) & 3;
                } else {
                    int[] d = dirs[branchDirIndex];
                    int desiredY = branchWaypointY(feet.getY(), targetY, descentLateralTicks > 0, player.isTouchingWater());
                    branchWaypoint = new BlockPos(feet.getX() + d[0] * 16, desiredY, feet.getZ() + d[1] * 16);
                }
                route.clear();
            }
            RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.near(branchWaypoint, 2.2), opts, currentTick);
            statusText = descentLateralTicks > 0
                ? "routing around hazard for " + oreLabel
                : "branch mining at y=" + feet.getY() + " for " + oreLabel;
            if (st == RouteExecutor.Status.STUCK) {
                // Turn 90 degrees cleanly around lava lake / cave wall / fluid pocket!
                branchDirIndex = (branchDirIndex + 1) & 3;
                branchLegSegments = 0;
                branchWaypoint = null;
                route.clear();
            } else if (st == RouteExecutor.Status.COMPLETE) {
                branchWaypoint = null;
                route.clear();
            }
        }
    }

    private void tickGatherFlint(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        int want = Math.max(1, active.count());
        if (GuiHands.countItem(player, Items.FLINT) >= want || GuiHands.countItem(player, Items.FLINT_AND_STEEL) > 0) {
            placedGravelPos = null;
            finishActive("completed", "obtained flint", currentTick);
            return;
        }

        // Keep a carried shovel in hotbar when digging gravel for flint!
        if (hasShovel(player) && !ensureToolInHotbar(player, st -> st.getItem() instanceof ShovelItem)) {
            statusText = "moving shovel to hotbar";
            return;
        }

        // 1. If we placed a gravel block right next to us to re-mine for flint, break it!
        if (placedGravelPos != null) {
            if (world.getBlockState(placedGravelPos).isOf(Blocks.GRAVEL)
                    && player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(placedGravelPos)) <= Motor.REACH_SQ) {
                boolean broken = motor.mineBlock(placedGravelPos, true, false);
                statusText = "re-mining gravel for flint";
                if (broken) {
                    soilBlocksBroken++;
                    placedGravelPos = null;
                }
                return;
            }
            placedGravelPos = null;
        }

        // 2. If carrying gravel blocks in inventory, place one on the ground right next to us and re-mine until flint drops!
        if (GuiHands.countItem(player, Items.GRAVEL) > 0) {
            if (!ensureToolInHotbar(player, st -> st.isOf(Items.GRAVEL))) {
                statusText = "moving gravel to hotbar";
                return;
            }
            int gravelSlot = motor.findHotbarItem(Items.GRAVEL);
            BlockPos spot = findPlacementSpotNearPlayer(player, world);
            if (gravelSlot >= 0 && spot != null) {
                if (motor.placeBlockAt(spot, gravelSlot)) {
                    placedGravelPos = spot;
                }
                statusText = "placing gravel to farm flint";
                return;
            }
        }

        // 3. Otherwise mine nearest observed natural gravel (riverbanks, beaches, caves, underground!)
        if (currentTick < exploreFallbackUntilTick) {
            activeTargetBlock = null;
        } else if (activeTargetBlock == null || !world.getBlockState(activeTargetBlock).isOf(Blocks.GRAVEL)) {
            BlockPos prev = activeTargetBlock;
            activeTargetBlock = perception.nearestObserved(perception.observedGravel(), player.getBlockPos(), 44.0, blacklistedTargets);
            if (!Objects.equals(prev, activeTargetBlock)) {
                route.clear();
            }
        }
        if (activeTargetBlock != null) {
            if (player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(activeTargetBlock)) <= Motor.REACH_SQ
                    && motor.findAimPoint(activeTargetBlock) != null) {
                boolean broken = motor.mineBlock(activeTargetBlock, true, false);
                statusText = "mining gravel for flint";
                if (broken) {
                    soilBlocksBroken++;
                    activeTargetBlock = null;
                    noMineProgressTicks = 0;
                } else if (motor.breakingProgress() > 0.01f) {
                    noMineProgressTicks = 0;
                } else if (++noMineProgressTicks > 45) {
                    blacklistedTargets.add(activeTargetBlock);
                    activeTargetBlock = null;
                    noMineProgressTicks = 0;
                }
                return;
            }
            Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
            RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.interactReach(activeTargetBlock, 3.3), opts, currentTick);
            statusText = "approaching gravel for flint";
            if (st == RouteExecutor.Status.COMPLETE) {
                if (!handleOccludedTargetComplete(player, world, activeTargetBlock, true, "clearing view to gravel")) {
                    activeTargetBlock = null;
                }
            } else if (st == RouteExecutor.Status.STUCK) {
                blacklistNearbyObserved(perception.observedGravel(), activeTargetBlock, 2, 2);
                activeTargetBlock = null;
                route.clear();
                if (++consecutivePlanFailures >= 3) {
                    consecutivePlanFailures = 0;
                    replanCooldown = 0;
                    exploreFallbackUntilTick = currentTick + 60;
                } else {
                    replanCooldown = 1;
                }
            }
            return;
        }

        // 4. No gravel observed yet:
        //    - If genuinely inside an open cave with unvisited frontiers, explore the cave for gravel veins!
        //    - If underground in a man-made shaft with NO open cave frontiers, climb back up to the sunny surface
        //      where riverbanks, beaches, gravel hills, water sources, and surface caves/lava pools are abundant!
        //    - Otherwise scout the surface for riverbanks & gravel patches!
        BlockPos feet = player.getBlockPos();
        if (activeTicks < 900 && caves != null && (caves.mode() == CaveExplorer.Mode.EXPLORING_CAVE
                || caves.countNearbyUnvisitedFrontiers(perception, feet, 24.0) > 0)) {
            tickCaveSearch(player, world, Perception.OreKind.IRON, 24, currentTick);
            statusText = "searching open cave for gravel";
        } else if (isUndergroundOrRoofed(player, world)) {
            climbToSurface(player, world, currentTick, "climbing to surface to find gravel banks");
        } else {
            exploreForResources(player, world, currentTick, "scouting surface & banks for gravel");
        }
    }

    private void tickFillWater(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (GuiHands.countItem(player, Items.WATER_BUCKET) > 0) {
            waterFillAimStableTicks = 0;
            waterFillStuckTicks = 0;
            finishActive("completed", "filled water bucket", currentTick);
            return;
        }
        if (GuiHands.countItem(player, Items.BUCKET) <= 0) {
            finishActive("failed", "no empty bucket carried", currentTick);
            return;
        }
        if (!ensureToolInHotbar(player, st -> st.isOf(Items.BUCKET))) {
            statusText = "moving bucket to hotbar";
            return;
        }
        int bucketSlot = motor.findHotbarItem(Items.BUCKET);

        // Prefer any directly visible, unobstructed STILL water source within reach first
        // (avoids staring at a bank-occluded water block right under the grass edge!).
        BlockPos directWater = null;
        double bestDirectSq = 4.2 * 4.2;
        BlockPos waterTarget = null;
        double bestSq = 48.0 * 48.0;
        BlockPos feet = player.getBlockPos();
        Vec3d eye = player.getEyePos();
        for (BlockPos w : perception.observedWater()) {
            if (blacklistedTargets.contains(w)) continue;
            var fs = world.getBlockState(w).getFluidState();
            if (!fs.isIn(net.minecraft.registry.tag.FluidTags.WATER) || !fs.isStill()) continue;
            Vec3d surfaceAim = new Vec3d(w.getX() + 0.5, w.getY() + 0.85, w.getZ() + 0.5);
            double eyeSq = eye.squaredDistanceTo(surfaceAim);
            if (eyeSq <= bestDirectSq) {
                var losHit = world.raycast(new net.minecraft.world.RaycastContext(
                    eye, surfaceAim, net.minecraft.world.RaycastContext.ShapeType.OUTLINE,
                    net.minecraft.world.RaycastContext.FluidHandling.SOURCE_ONLY, player));
                if (losHit.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK) {
                    var hitFs = world.getBlockState(losHit.getBlockPos()).getFluidState();
                    if (hitFs.isIn(net.minecraft.registry.tag.FluidTags.WATER) && hitFs.isStill()) {
                        bestDirectSq = eyeSq;
                        directWater = losHit.getBlockPos().toImmutable();
                    }
                }
            }
            double dSq = w.getSquaredDistance(feet);
            if (dSq < bestSq) {
                bestSq = dSq;
                waterTarget = w;
            }
        }
        if (directWater != null) {
            Vec3d aim = new Vec3d(directWater.getX() + 0.5, directWater.getY() + 0.85, directWater.getZ() + 0.5);
            motor.lookAtPoint(aim, Motor.LookMode.FINE);
            statusText = "filling water bucket";
            Vec3d end = eye.add(player.getRotationVec(1.0f).multiply(4.4));
            var hit = world.raycast(new net.minecraft.world.RaycastContext(
                eye, end, net.minecraft.world.RaycastContext.ShapeType.OUTLINE,
                net.minecraft.world.RaycastContext.FluidHandling.SOURCE_ONLY, player));
            boolean ok = hit.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK
                && world.getBlockState(hit.getBlockPos()).getFluidState().isIn(net.minecraft.registry.tag.FluidTags.WATER)
                && world.getBlockState(hit.getBlockPos()).getFluidState().isStill()
                && motor.currentAimErrorDeg() < 2.2;
            if (ok) {
                waterFillAimStableTicks++;
                if (waterFillAimStableTicks >= 2 && waterFillCooldownTicks <= 0 && client.interactionManager != null) {
                    if (motor.useBucket(bucketSlot, hit.getBlockPos())) {
                        waterFillCooldownTicks = 6;
                        waterFillAimStableTicks = 0;
                        waterFillStuckTicks = 0;
                    }
                }
            } else {
                waterFillAimStableTicks = 0;
                if (++waterFillStuckTicks > 40) {
                    blacklistedTargets.add(directWater);
                    waterFillStuckTicks = 0;
                }
            }
            return;
        }
        if (waterTarget == null || currentTick < exploreFallbackUntilTick) {
            if (isUndergroundOrRoofed(player, world)) {
                climbToSurface(player, world, currentTick, "climbing to surface to find water");
            } else {
                exploreForResources(player, world, currentTick, "searching for water source");
            }
            return;
        }

        waterFillAimStableTicks = 0;
        waterFillStuckTicks = 0;
        boolean underground = isUndergroundOrRoofed(player, world);
        Pathfinder.Options opts = underground
            ? Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true)
            : Pathfinder.Options.surface(scaffoldCount(player), player.getHealth() > 10f);
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.near(waterTarget.up(), 1.8), opts, currentTick);
        statusText = "walking to water source";
        if (st == RouteExecutor.Status.COMPLETE) {
            // Arrived right next to waterTarget yet still no unobstructed SOURCE_ONLY raycast — blacklist & try next water block!
            blacklistedTargets.add(waterTarget);
            route.clear();
        } else if (st == RouteExecutor.Status.STUCK) {
            if (!underground) {
                replanCooldown = 0;
                RouteExecutor.Status esc = navigateToward(player, Pathfinder.Goal.near(waterTarget.up(), 1.8),
                    Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true), currentTick);
                if (esc == RouteExecutor.Status.RUNNING) {
                    statusText = "climbing out toward water source";
                    return;
                }
            }
            blacklistNearbyObserved(perception.observedWater(), waterTarget, 3, 1);
            route.clear();
            if (++consecutivePlanFailures >= 3) {
                consecutivePlanFailures = 0;
                replanCooldown = 0;
                exploreFallbackUntilTick = currentTick + 60;
                if (!underground) {
                    exploreForResources(player, world, currentTick, "repositioning for reachable water");
                }
            } else {
                replanCooldown = 1;
            }
        }
    }

    private void tickClearInventory(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        int wantFree = Math.max(4, active.count() > 0 ? active.count() : 6);
        if (gui.state() == GuiHands.State.DONE || gui.state() == GuiHands.State.FAILED) {
            gui.abort();
            finishActive("completed", "freed inventory space (free=" + InventoryTriage.freeSlots(player) + ")", currentTick);
            return;
        }
        if (InventoryTriage.freeSlots(player) >= wantFree) {
            finishActive("completed", "inventory already has " + InventoryTriage.freeSlots(player) + " free slots", currentTick);
            return;
        }
        List<Integer> toDrop = InventoryTriage.chooseSlotsToDiscard(player, goal, wantFree);
        if (toDrop.isEmpty()) {
            finishActive("partial", "no discardable clutter found", currentTick);
            return;
        }
        startTurnAwayDrop(player, toDrop);
        statusText = "discarding low-value inventory clutter";
    }

    private void tickCastPortal(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (portal == null) {
            finishActive("failed", "portal caster unavailable", currentTick);
            return;
        }
        if (!portal.isActive() && !ensureMiningPickaxeOrCraft(player, currentTick)) {
            return;
        }
        if (!portal.isActive()) {
            portal.start(player, world);
        }
        PortalCaster.RunStatus st = portal.tick(player, world, currentTick);
        statusText = portal.statusText();
        if (st == PortalCaster.RunStatus.COMPLETED) {
            finishActive("completed", "cast, ignited, and entered nether portal", currentTick);
        } else if (st == PortalCaster.RunStatus.FAILED) {
            portalRetryAfterTick = currentTick + PORTAL_RETRY_COOLDOWN_TICKS;
            String scanDetail = portal.lastScanReport() != null ? " — " + portal.lastScanReport().summary() : "";
            finishActive("failed", "portal casting failed at " + portal.stage().name().toLowerCase() + scanDetail, currentTick);
        }
    }

    private void tickExplore(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        boolean surfaceScout = "surface".equalsIgnoreCase(active.target()) || SurfaceSurvey.lava(active.target());
        int maxExploreTicks = active.count() > 0 ? Math.max(200, Math.min(1800, active.count() * 20)) : 300;
        if (isUndergroundOrRoofed(player, world)) {
            if (activeTicks > Math.max(650, maxExploreTicks)) {
                finishActive("partial", "still climbing toward the surface", currentTick);
                return;
            }
            climbToSurface(player, world, currentTick, "climbing out to surface to explore");
            return;
        }
        if (surfaceScout && caves != null && caves.mode() != CaveExplorer.Mode.SURFACE_SCOUT) {
            caves.resumeSurfaceScout(currentTick);
        }
        if (!survey.pending() && surfaceScout && portal != null && currentTick >= portalRetryAfterTick
                && portal.hasObservedLavaPoolSite(player, world)) {
            finishActive("completed", "spotted castable surface lava pool while scouting", currentTick);
            return;
        }
        if (!survey.pending() && surfaceScout && onIslandLikely && islandConfinedTicks >= 160) {
            islandConfinedTicks = 0;
            finishActive("partial", "surrounded by ocean (small island — craft a boat to cross open water or explore underground)", currentTick);
            return;
        }
        if (activeTicks > maxExploreTicks) {
            if (survey.pending()) finishActive("partial", "continuing overland lava survey; " + survey.snapshot().netBlocks() + " net blocks", currentTick);
            else finishActive("completed", surfaceScout ? "scouted surface terrain" : "explored terrain", currentTick);
            return;
        }
        exploreForResources(player, world, currentTick, surfaceScout ? "scouting surface terrain" : "exploring surroundings");
    }

    private void tickNavigate(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (active.pos() == null) {
            finishActive("failed", "missing destination", currentTick);
            return;
        }
        double range = Math.max(1.5, active.count() > 0 ? active.count() : 2.5);
        if (player.getBlockPos().getSquaredDistance(active.pos()) <= range * range) {
            finishActive("completed", "arrived at destination", currentTick);
            return;
        }
        Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, safeExcavationMode);
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.near(active.pos(), range), opts, currentTick);
        statusText = "navigating to " + active.pos().toShortString();
        if (st == RouteExecutor.Status.STUCK) {
            finishActive("failed", "route stuck", currentTick);
        }
    }

    private void tickCollectDrops(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        List<ItemEntity> drops = perception.visibleDrops();
        if (drops.isEmpty() || activeTicks > 180) {
            finishActive("completed", "collected drops", currentTick);
            return;
        }
        ItemEntity nearest = drops.get(0);
        motor.moveToward(nearest.getPos(), player.distanceTo(nearest) > 4.0, player.horizontalCollision, false, true);
        statusText = "collecting drops";
    }

    private void tickBuildShelter(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (Motor.countShelterBlocks(player) <= 0) {
            finishActive("failed", "no shelter blocks carried", currentTick);
            return;
        }
        if (activeTicks <= 2) {
            boolean useful = SurvivalReflexes.isShelterUseful(
                perception.activeThreats(player).size(),
                perception.hasIncomingArrow(),
                player.getHealth(),
                player.getHungerManager().getFoodLevel(),
                GuiHands.countEdibleFood(player, true)
            );
            if (!useful) {
                finishActive("partial", "no threat or food to heal; skipping shelter", currentTick);
                return;
            }
            int holdSec = active.count() > 0 ? Math.min(30, active.count()) : 10;
            reflexes.requestManualShelter(holdSec * 20);
            statusText = "starting emergency shelter";
            return;
        }
        if (!reflexes.inShelter()) {
            finishActive(reflexes.shelterEverSealed() ? "completed" : "partial",
                reflexes.shelterEverSealed() ? "built and exited shelter" : "shelter build ended", currentTick);
            return;
        }
        statusText = "building shelter";
    }

    // ===================== COMPOSABLE V3 SURVIVAL PRIMITIVES =====================

    /** Mine ANY observed block matching active.target() (obsidian, gold_ore, ancient_debris, netherrack, sand, etc.). */
    private void tickGatherBlock(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        String target = active.target() == null ? "" : active.target().trim().toLowerCase();
        String cleanTarget = VanillaRecipeCatalog.stripNamespace(target);
        if (isStoneRequest(cleanTarget)) {
            tickMineStone(player, world, currentTick);
            return;
        }
        if (cleanTarget.equals("iron_ore") || cleanTarget.equals("coal_ore") || cleanTarget.equals("diamond_ore")) {
            tickMineOre(player, world, currentTick);
            return;
        }
        if ((cleanTarget.equals("obsidian") || cleanTarget.equals("crying_obsidian") || cleanTarget.equals("ancient_debris"))
                && bestPickaxeTier(player) < 4) {
            finishActive("failed", "need diamond_pickaxe to mine " + cleanTarget, currentTick);
            return;
        }
        int desired = Math.max(1, active.count());
        int have = countMatchingItemByName(player, target);
        if (have >= desired) {
            finishActive("completed", "gathered " + have + " " + target, currentTick);
            return;
        }
        BlockPos feet = player.getBlockPos();
        // Wait at the opening through the vanilla pickup delay. Walking off immediately
        // strands the drop and can turn the camera away before we see the inflow.
        BlockPos cut = motor.lastBrokenBlock();
        if (cut != null && (cut.equals(activeTargetBlock) || cut.equals(active.pos()))) {
            if (currentTick - motor.lastBrokenTick() <= 14) {
                statusText = "collecting " + cleanTarget;
                return;
            }
            if (reflexes.flood.protects(cut)) {
                finishActive("partial", "left inaccessible drop behind sealed water breach", currentTick);
                return;
            }
        }
        if (activeTargetBlock == null || !Perception.matchesBlockTarget(world.getBlockState(activeTargetBlock), target)) {
            BlockPos prev = activeTargetBlock;
            if (active.pos() != null && !reflexes.flood.protects(active.pos()) && !camp.owns(active.pos())
                    && Perception.matchesBlockTarget(perception.getObserved(active.pos()), target)
                    && !blacklistedTargets.contains(active.pos())) {
                activeTargetBlock = active.pos();
            } else {
                List<BlockPos> near = perception.findNearestObservedBlocks(
                    st -> Perception.matchesBlockTarget(st, target), feet, 56.0, 4, blacklistedTargets
                );
                activeTargetBlock = null;
                for (BlockPos candidate : near) {
                    if (!reflexes.flood.protects(candidate) && !camp.owns(candidate)) {
                        activeTargetBlock = candidate;
                        break;
                    }
                }
            }
            if (!Objects.equals(prev, activeTargetBlock)) {
                route.clear();
                noMineProgressTicks = 0;
            }
        }
        if (activeTargetBlock != null) {
            if (player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(activeTargetBlock)) <= Motor.REACH_SQ
                    && motor.findAimPoint(activeTargetBlock) != null) {
                boolean broken = motor.mineBlock(activeTargetBlock, true, false);
                statusText = "mining " + target;
                if (broken) {
                    activeTargetBlock = null;
                    noMineProgressTicks = 0;
                } else if (motor.breakingProgress() > 0.01f) {
                    noMineProgressTicks = 0;
                } else if (++noMineProgressTicks > 55) {
                    blacklistedTargets.add(activeTargetBlock);
                    activeTargetBlock = null;
                    noMineProgressTicks = 0;
                }
                return;
            }
            Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, active.safeMode());
            RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.interactReach(activeTargetBlock, 3.3), opts, currentTick);
            statusText = "approaching " + target;
            if (st == RouteExecutor.Status.COMPLETE) {
                if (!handleOccludedTargetComplete(player, world, activeTargetBlock, true, "clearing view to " + target)) {
                    blacklistedTargets.add(activeTargetBlock);
                    activeTargetBlock = null;
                }
            } else if (st == RouteExecutor.Status.STUCK) {
                blacklistedTargets.add(activeTargetBlock);
                activeTargetBlock = null;
                route.clear();
            }
            return;
        }
        if (active.pos() != null && feet.getSquaredDistance(active.pos()) > 6.0 * 6.0) {
            Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, active.safeMode());
            RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.near(active.pos(), 4.0), opts, currentTick);
            statusText = "traveling toward " + target;
            if (st == RouteExecutor.Status.STUCK) {
                finishActive("partial", "could not reach " + target + " area", currentTick);
            }
            return;
        }
        exploreForResources(player, world, currentTick, "searching for " + target);
    }

    /** Hunt or engage ANY visible living entity matching active.target() (cow, sheep, blaze, enderman, spider, etc.). */
    private void tickHuntEntity(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        String target = VanillaRecipeCatalog.stripNamespace(active.target() == null ? "food" : active.target().trim().toLowerCase());
        if (target.equals("food") || target.equals("animal") || target.equals("meat")) {
            tickGatherFood(player, world, currentTick);
            return;
        }
        Item meat = huntMeat(target);
        if (meat != null) {
            int gained = GuiHands.countItem(player, meat) - huntLootAtStart;
            if (gained >= Math.max(1, active.count())) {
                hunt.release();
                finishActive("completed", "collected " + gained + " from " + target, currentTick);
                return;
            }
            if (pursueFood(player, world, currentTick, target, false)) return;
            if (gained > 0) {
                finishActive("partial", "collected " + gained + "; no more " + target + " in sight", currentTick);
            } else if (activeTicks > 500) {
                finishActive("partial", "no " + target + " spotted nearby", currentTick);
            } else if (isUndergroundOrRoofed(player, world)) {
                climbToSurface(player, world, currentTick, "returning to the surface to hunt");
            } else {
                exploreForResources(player, world, currentTick, "searching for " + target);
            }
            return;
        }
        LivingEntity best = null;
        double bestSq = 28.0 * 28.0;
        for (LivingEntity le : perception.visibleLiving()) {
            if (le == null || !le.isAlive()) continue;
            String eid = Registries.ENTITY_TYPE.getId(le.getType()).getPath();
            if (!eid.equals(target)) continue;
            double dSq = le.squaredDistanceTo(player);
            if (dSq < bestSq) {
                bestSq = dSq;
                best = le;
            }
        }
        if (best != null) {
            motor.selectBestWeapon();
            motor.aimAtEntity(best, false);
            double dist = Math.sqrt(bestSq);
            if (dist <= 3.1) {
                motor.attackEntity(best, 0.88f, false);
                statusText = "fighting " + target;
            } else {
                motor.moveToward(best.getPos(), dist > 4.5, player.horizontalCollision, false, true);
                statusText = "approaching " + target;
            }
            return;
        }
        if (activeTicks > 500) {
            finishActive("partial", "no " + target + " spotted nearby", currentTick);
            return;
        }
        exploreForResources(player, world, currentTick, "searching for " + target);
    }

    private static Item huntMeat(String target) {
        return switch (target) {
            case "pig" -> Items.PORKCHOP;
            case "cow" -> Items.BEEF;
            case "sheep" -> Items.MUTTON;
            case "chicken" -> Items.CHICKEN;
            case "rabbit" -> Items.RABBIT;
            case "salmon" -> Items.SALMON;
            case "cod" -> Items.COD;
            default -> null;
        };
    }

    private boolean pursueFood(ClientPlayerEntity player, ClientWorld world, int tick, String species, boolean opportunistic) {
        if (hunt.tracking() && !hunt.committed(tick)) {
            hunt.retire(tick);
            route.clear();
        }
        double range = opportunistic ? 12 : 26;
        LivingEntity quarry = null;
        double bestScore = Double.POSITIVE_INFINITY;
        List<? extends LivingEntity> animals = "salmon".equals(species) || "cod".equals(species)
            ? perception.visibleLiving() : perception.visibleFoodAnimals();
        for (LivingEntity animal : animals) {
            if (!animal.isAlive() || !hunt.accepts(animal.getId(), tick)) continue;
            String type = Registries.ENTITY_TYPE.getId(animal.getType()).getPath();
            if (species != null && !species.equals(type)) continue;
            double distance = player.distanceTo(animal);
            double dy = animal.getY() - player.getY();
            if (distance > range || Math.abs(dy) > (opportunistic ? 4 : 8)) continue;
            double score = HuntPursuit.score(distance, dy, type.equals("pig") || type.equals("cow"));
            if (score < bestScore) {
                quarry = animal;
                bestScore = score;
            }
        }
        if (quarry != null) {
            if (!hunt.tracking()) {
                route.clear();
                pursuitRoute = null;
                if (tracer != null && opportunistic) tracer.event("opportunistic_resource", "kind", "food_animal",
                    "animal", quarry.getType().getName().getString(), "dist", Math.round(player.distanceTo(quarry) * 10) / 10.0);
            }
            hunt.sight(quarry.getId(), quarry.getPos(), tick, opportunistic);
        } else if (!hunt.tracking()) {
            return false;
        }

        Vec3d point = hunt.lastSeen();
        BlockPos target = BlockPos.ofFloored(point);
        double distance = player.getPos().distanceTo(point);
        boolean inReach = quarry != null && Motor.distanceToBox(player.getEyePos(), quarry.getBoundingBox()) <= 3.0;
        statusText = quarry == null ? "checking last sighting for prey or drops"
            : "hunting " + quarry.getType().getName().getString();
        if (inReach || (quarry == null && distance <= 1.8)) {
            route.clear();
            pursuitRoute = null;
            if (quarry != null) {
                motor.selectBestWeapon();
                motor.attackEntity(quarry, 0.9f, false);
            } else {
                motor.lookAtPoint(point.add(0, 0.3, 0), Motor.LookMode.NORMAL);
            }
            // Close the last metre after a hit so vanilla can pick up the drop;
            // never run through the animal or over a ledge while the axe recharges.
            if (distance <= 1.6 || quarry != null && distance <= 2.4) return true;
        }
        double heading = Math.atan2(point.z - player.getZ(), point.x - player.getX());
        if (Math.abs(point.y - player.getY()) <= 1.3 && !player.horizontalCollision
                && !isHeadingIntoWaterOrWall(player, world, heading)) {
            route.clear();
            pursuitRoute = null;
            if (quarry != null && !inReach) motor.aimAtEntity(quarry, false);
            motor.moveToward(point, distance > 4.5 && player.getHungerManager().getFoodLevel() > 6,
                shouldStepUpAlongHeading(player, world, heading), false, quarry == null);
            return true;
        }
        if (inReach) return true;
        if (pursuitRoute == null || pursuitRoute.getSquaredDistance(target) > 4) {
            route.clear();
            pursuitRoute = target;
        }
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.near(target, 1.6),
            Pathfinder.Options.surface(0, player.getHealth() > 10f), tick);
        if (st == RouteExecutor.Status.STUCK || st == RouteExecutor.Status.COMPLETE) {
            hunt.retire(tick);
            route.clear();
            return false;
        }
        return true;
    }

    /** Place any carried block matching active.target() at active.pos() (or an adjacent spot if pos is null). */
    private void tickPlaceBlock(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        String target = VanillaRecipeCatalog.stripNamespace(active.target() == null ? "" : active.target().trim().toLowerCase());
        Item item = Registries.ITEM.get(Identifier.ofVanilla(target));
        if (item == Items.AIR || GuiHands.countItem(player, item) <= 0) {
            finishActive("failed", "not carrying block " + target, currentTick);
            return;
        }
        if (!ensureToolInHotbar(player, st -> st.isOf(item))) {
            statusText = "moving " + target + " to hotbar";
            return;
        }
        int slot = motor.findHotbarItem(item);
        BlockPos spot = active.pos() != null ? active.pos() : findPlacementSpotNearPlayer(player, world);
        if (spot == null) {
            finishActive("failed", "no valid placement spot for " + target, currentTick);
            return;
        }
        if (player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(spot)) > 4.2 * 4.2) {
            Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
            RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.interactReach(spot, 3.5), opts, currentTick);
            statusText = "moving near placement spot for " + target;
            if (st == RouteExecutor.Status.STUCK) {
                finishActive("failed", "cannot reach placement spot for " + target, currentTick);
            }
            return;
        }
        if (motor.placeBlockAt(spot, slot)) {
            perception.recordObserved(spot, world.getBlockState(spot), false);
            finishActive("completed", "placed " + target + " at " + spot.toShortString(), currentTick);
            return;
        }
        statusText = "placing " + target;
        if (activeTicks > 120) {
            finishActive("failed", "failed to place " + target + " at " + spot.toShortString(), currentTick);
        }
    }

    private Task nextCampChore(ClientPlayerEntity player, int tick) {
        if (camp.resupplyAfterRespawn(player)) return localTask(TaskKind.CAMP, "resupply", 1, null);
        if (modelControlled || !queue.isEmpty() || player.isTouchingWater()
                || !player.isOnGround() || !perception.visibleHostiles().isEmpty()) return null;
        if (camp.readyNearby(player, tick) && !isLocalTaskOnCooldown(TaskKind.CAMP, "return", tick)) {
            return localTask(TaskKind.CAMP, "return", 1, null);
        }
        String sleep = camp.sleepChoice(player);
        if (sleep == null || isLocalTaskOnCooldown(TaskKind.SLEEP, sleep, tick)) return null;
        if (!camp.canRest(player)) {
            if (!isLocalTaskOnCooldown(TaskKind.CRAFT, "bed", tick)
                    && VanillaRecipeCatalog.get().findCraftableRecipe("bed", GuiHands.inventoryCounts(player)) != null) {
                return localTask(TaskKind.CRAFT, "bed", 1, null);
            }
            return null;
        }
        return localTask(TaskKind.SLEEP, sleep, 1, null);
    }

    private void tickInteractBlock(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (client.currentScreen instanceof GenericContainerScreen) {
            if (gui.state() == GuiHands.State.DONE) {
                gui.abort();
                finishActive("completed", "looted " + active.target(), currentTick);
                return;
            }
            if (gui.state() == GuiHands.State.FAILED) {
                gui.abort();
                finishActive("partial", "container loot ended", currentTick);
                return;
            }
            gui.startLootOpenContainer();
            statusText = "looting container";
            return;
        }
        if (client.currentScreen instanceof FurnaceScreen) {
            if (gui.state() == GuiHands.State.DONE) {
                gui.abort();
                finishActive("completed", "collected from furnace", currentTick);
                return;
            }
            if (gui.state() == GuiHands.State.FAILED) {
                gui.abort();
                finishActive("partial", "furnace check ended", currentTick);
                return;
            }
            gui.startFurnaceCollect();
            statusText = "checking furnace output";
            return;
        }
        if (client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?>) {
            player.closeHandledScreen();
            client.setScreen(null);
            finishActive("completed", "interacted with " + active.target(), currentTick);
            return;
        }
        if (activeTicks > 220) {
            finishActive("partial", "timed out interacting with " + active.target(), currentTick);
            return;
        }
        String target = active.target() == null ? "" : active.target().trim().toLowerCase();
        BlockPos bp = active.pos();
        if (bp == null) {
            List<BlockPos> near = perception.findNearestObservedBlocks(
                st -> Perception.matchesBlockTarget(st, target), player.getBlockPos(), 40.0, 2, blacklistedTargets
            );
            bp = near.isEmpty() ? null : near.get(0);
        }
        if (bp == null) {
            finishActive("failed", "no observed " + target + " to interact with", currentTick);
            return;
        }
        if (player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(bp)) > 3.8 * 3.8 || motor.findAimPoint(bp) == null) {
            Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
            RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.interactReach(bp, 3.2), opts, currentTick);
            statusText = "approaching " + target;
            if (st == RouteExecutor.Status.STUCK) {
                finishActive("failed", "cannot reach " + target, currentTick);
            }
            return;
        }
        if (camp.owns(bp) || world.getBlockState(bp).getBlock() instanceof net.minecraft.block.BedBlock) {
            finishActive("refused", "use camp or sleep for protected equipment", currentTick);
            return;
        }
        motor.lookAtPoint(Vec3d.ofCenter(bp), Motor.LookMode.FINE);
        if (motor.interactBlock(bp)) {
            if (!target.contains("chest") && !target.contains("barrel") && !target.contains("furnace")) {
                finishActive("completed", "interacted with " + target, currentTick);
            }
        }
        statusText = "interacting with " + target;
    }

    /** Select and right-click/use a carried item (ender_eye, water_bucket, flint_and_steel, ender_pearl, etc.). */
    private void tickUseItem(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        String target = VanillaRecipeCatalog.stripNamespace(active.target() == null ? "" : active.target().trim().toLowerCase());
        Item item = Registries.ITEM.get(Identifier.ofVanilla(target));
        if (item == Items.AIR || GuiHands.countItem(player, item) <= 0) {
            finishActive("failed", "not carrying item " + target, currentTick);
            return;
        }
        if (!ensureToolInHotbar(player, st -> st.isOf(item))) {
            statusText = "moving " + target + " to hotbar";
            return;
        }
        int slot = motor.findHotbarItem(item);
        if (slot < 0) {
            finishActive("failed", "failed selecting " + target, currentTick);
            return;
        }
        if (activeTicks > 240) {
            finishActive("failed", "timed out using " + target, currentTick);
            return;
        }
        if (active.pos() != null) {
            if (player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(active.pos())) > 4.4 * 4.4) {
                Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
                RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.interactReach(active.pos(), 3.4), opts, currentTick);
                statusText = "approaching target for " + target;
                if (st == RouteExecutor.Status.STUCK) {
                    finishActive("failed", "cannot reach target to use " + target + " at " + active.pos().toShortString(), currentTick);
                }
                return;
            }
            if (motor.useItemOnBlock(active.pos(), slot)) {
                finishActive("completed", "used " + target + " on " + active.pos().toShortString(), currentTick);
                return;
            }
            if (++useItemAttemptTicks > 45) {
                finishActive("failed", "unable to aim/use " + target + " at " + active.pos().toShortString(), currentTick);
                return;
            }
        } else {
            motor.lookAtAngles(player.getYaw(), -12.0f, Motor.LookMode.FINE);
            if (activeTicks >= 6) {
                player.getInventory().selectedSlot = slot;
                motor.requestUseOnce();
                finishActive("completed", "used " + target, currentTick);
                return;
            }
        }
        statusText = "using " + target;
    }

    /** Corpse run: travel to last death location, sweep all visible drops, and clear DeathMemory when recovered. */
    private void tickRecoverItems(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        BlockPos targetPos = active.pos();
        if (targetPos == null && deathMemory != null && deathMemory.lastDeath() != null) {
            var rec = deathMemory.lastDeath();
            if (rec.recovered() || rec.itemsBurnedLikely()) {
                finishActive("completed", "nothing left to recover at death site", currentTick);
                return;
            }
            targetPos = rec.pos();
        }
        if (targetPos == null) {
            finishActive("failed", "no death coordinates recorded", currentTick);
            return;
        }
        BlockPos feet = player.getBlockPos();
        // Always vacuum any visible item drops along the way near the death site — clearing thorny bushes first!
        if (feet.getSquaredDistance(targetPos) <= 14.0 * 14.0 && !perception.visibleDrops().isEmpty()) {
            ItemEntity nearestDrop = perception.visibleDrops().get(0);
            if (nearestDrop.getBlockPos().getSquaredDistance(targetPos) <= 14.0 * 14.0) {
                BlockPos dp = nearestDrop.getBlockPos();
                BlockState dpSt = world.getBlockState(dp);
                if (dpSt.isOf(Blocks.SWEET_BERRY_BUSH)) {
                    if (player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(dp)) <= Motor.REACH_SQ) {
                        motor.mineBlock(dp, true, false);
                        statusText = "clearing berry bush around dropped items";
                        return;
                    }
                } else if (Perception.isHazardBlock(dpSt) || Perception.isHazardBlock(world.getBlockState(dp.down()))) {
                    // Never walk into lava/fire/cactus to grab a drop
                } else {
                    Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
                    navigateToward(player, Pathfinder.Goal.near(dp, 1.2), opts, currentTick);
                    statusText = "collecting dropped items from death site";
                    return;
                }
            }
        }
        if (feet.getSquaredDistance(targetPos) <= 4.5 * 4.5) {
            if (deathMemory != null) deathMemory.markRecovered();
            finishActive("completed", "reached death location and collected drops", currentTick);
            return;
        }
        Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.near(targetPos, 3.0), opts, currentTick);
        statusText = "returning to death site (" + Math.round(Math.sqrt(feet.getSquaredDistance(targetPos))) + "m)";
        if (st == RouteExecutor.Status.STUCK) {
            // Walk overland toward the death bearing if local A* hit a temporary horizon edge
            double rad = Math.atan2(targetPos.getZ() - feet.getZ(), targetPos.getX() - feet.getX());
            walkDryHeading(player, world, rad, currentTick, "traveling overland toward death site");
        }
    }

    private static int countMatchingItemByName(ClientPlayerEntity player, String target) {
        String clean = VanillaRecipeCatalog.stripNamespace(target);
        Map<String, Integer> counts = GuiHands.inventoryCounts(player);
        if (counts.containsKey(clean)) return counts.get(clean);
        int total = 0;
        for (var e : counts.entrySet()) {
            String k = e.getKey();
            if (clean.equals("iron_ore") && (k.equals("raw_iron") || k.equals("iron_ingot"))) total += e.getValue();
            else if (clean.equals("gold_ore") && (k.equals("raw_gold") || k.equals("gold_ingot"))) total += e.getValue();
            else if (clean.equals("copper_ore") && (k.equals("raw_copper") || k.equals("copper_ingot"))) total += e.getValue();
            else if (clean.equals("diamond_ore") && k.equals("diamond")) total += e.getValue();
            else if (clean.equals("coal_ore") && k.equals("coal")) total += e.getValue();
            else if (clean.equals("redstone_ore") && k.equals("redstone")) total += e.getValue();
            else if (clean.equals("lapis_ore") && k.equals("lapis_lazuli")) total += e.getValue();
            else if (clean.equals("nether_quartz_ore") && k.equals("quartz")) total += e.getValue();
            else if (k.contains(clean)) total += e.getValue();
        }
        return total;
    }

    // ===================== SMART LOCAL CONTINUITY PLANNER =====================

    /**
     * Produces the next logical survival task whenever the LLM queue is empty,
     * guaranteeing ZERO idle pauses during model latency or model-free play!
     */
    private Task planNextLocalTask(ClientPlayerEntity player) {
        // In model-driven runs, Java NEVER injects hardcoded goal recipes or material counts.
        // While awaiting the next async model plan, only perform pure, goal-agnostic continuity
        // (pick up nearby drops or gently survey surroundings so the player never freezes).
        if (modelControlled) {
            if (client.world != null && findNearbyValuableDrop(player, 8.0) != null) {
                return localTask(TaskKind.COLLECT_DROPS, "drops", 1, null);
            }
            String mode = (client.world != null && !isUndergroundOrRoofed(player, client.world)) ? "surface" : "explore";
            return localTask(TaskKind.EXPLORE, mode, 12, null);
        }
        int logs = GuiHands.countLogs(player);
        int planks = GuiHands.countPlanks(player);
        int sticks = GuiHands.countItem(player, Items.STICK);
        int stone = GuiHands.countStone(player);
        int rawIron = GuiHands.countItem(player, Items.RAW_IRON);
        int ironIngots = GuiHands.countItem(player, Items.IRON_INGOT);
        int coal = GuiHands.countItem(player, Items.COAL) + GuiHands.countItem(player, Items.CHARCOAL);
        int torches = GuiHands.countItem(player, Items.TORCH);
        int diamonds = GuiHands.countItem(player, Items.DIAMOND);
        int pickTier = bestPickaxeTier(player);
        boolean hasTable = GuiHands.countItem(player, Items.CRAFTING_TABLE) > 0
            || findNearbyWorkstation(player, client.world, Blocks.CRAFTING_TABLE, 10.0) != null;
        boolean hasFurnace = GuiHands.countItem(player, Items.FURNACE) > 0
            || findNearbyWorkstation(player, client.world, Blocks.FURNACE, 12.0) != null;

        // 00. Corpse-run recovery: if we died nearby with valuable unburned gear, go grab it first!
        if (deathMemory != null && client.world != null
                && !isLocalTaskOnCooldown(TaskKind.RECOVER_ITEMS, "last_death", lastTick)) {
            String dim = client.world.getRegistryKey().getValue().toString();
            if (DeathMemory.isRecoveryRecommended(deathMemory.lastDeath(), player.getBlockPos(), dim, lastTick, hasAnyPickaxe(player))) {
                return localTask(TaskKind.RECOVER_ITEMS, "last_death", 1, deathMemory.lastDeath().pos());
            }
        }

        if (pickTier >= 2 && player.getHealth() >= 12 && player.getHungerManager().getFoodLevel() > 10
                && !"stone_pickaxe".equals(goal) && !"iron_pickaxe".equals(goal)
                && !("nether_portal".equals(goal) && portalLavaCandidate(player) && PortalCaster.hasCastingKit(player))) {
            String piece = ArmorKit.nextCraft(player);
            if (piece != null && (hasTable || logs * 4 + planks >= 4)
                    && !isLocalTaskOnCooldown(TaskKind.CRAFT, piece, lastTick)) {
                return localTask(TaskKind.CRAFT, piece, 1, null);
            }
            int target = ArmorKit.ironTarget(player);
            if (target > ironIngots && target <= rawIron + ironIngots && hasFurnace
                    && GuiHands.countFuelUnits(player) >= target - ironIngots
                    && !isLocalTaskOnCooldown(TaskKind.SMELT, "raw_iron", lastTick)) {
                return localTask(TaskKind.SMELT, "raw_iron", target, null);
            }
        }

        // 0a. Nether portal goal shortcut: if carrying the complete shore-casting kit (water_bucket, flint_and_steel, pickaxe, >=9 blocks)
        //     and a lava pool is observed (or portal cast is already underway), cast the shore portal immediately!
        if ("nether_portal".equals(goal) && portal != null && PortalCaster.hasCastingKit(player)
                && (GuiHands.countItem(player, Items.WATER_BUCKET) > 0 || portal.isActive())) {
            if (portalLavaCandidate(player)) {
                return localTask(TaskKind.CAST_PORTAL, "shore", 1, null);
            }
            // Before diving deep for a lava lake at y=-54, carry spare wood + torches + spare stone pickaxe so we never run dry underground!
            int woodReserve = logs * 4 + planks + sticks;
            if (needsSpareWoodBeforeLavaCaving(player.getBlockY(), woodReserve)) {
                return localTask(TaskKind.GATHER_WOOD, "logs", 4, null);
            }
            if (torches < 4 && coal >= 2
                    && hasWoodForRecipe(1, 0, false, sticks, planks, logs, hasTable)
                    && !isLocalTaskOnCooldown(TaskKind.CRAFT, "torch", lastTick)) {
                return localTask(TaskKind.CRAFT, "torch", 8, null);
            }
            if (player.getBlockY() >= 48 && pickTier < 3
                    && GuiHands.countItem(player, Items.STONE_PICKAXE) < 2
                    && canCraftStonePickaxe(stone, sticks, planks, logs, hasTable)
                    && !isLocalTaskOnCooldown(TaskKind.CRAFT, "stone_pickaxe", lastTick)) {
                return localTask(TaskKind.CRAFT, "stone_pickaxe", 2, null);
            }
            // Carrying full casting kit + underground caving reserves: scout surface for lava pools & ravines/caves (and descend to Y=-54 lava lakes!)
            return localLavaSearch(player);
        }

        // 0. Food acquisition & cooking:
        //    - If injured/hungry with no food, grab visible food immediately
        //    - When armed on the surface with < 4 edible food and animals/berries right in sight, stock up before caving!
        //    - When carrying raw meat + furnace + fuel (and low on cooked food), cook it into high-saturation cooked meat!
        int edibleFood = GuiHands.countEdibleFood(player, true);
        int rawMeat = countRawMeat(player);
        int cookedMeat = countCookedMeat(player);
        boolean hungryOrHurt = player.getHealth() < 12f || player.getHungerManager().getFoodLevel() <= 10;
        if (hungryOrHurt && edibleFood == 0
                && (!perception.visibleFoodAnimals().isEmpty() || !perception.observedBerries().isEmpty())) {
            return localTask(TaskKind.GATHER_FOOD, "food", 4, null);
        }
        if (hasFurnace && rawMeat > 0 && (hungryOrHurt || (pickTier >= 1 && rawMeat >= 2)) && cookedMeat < 6
                && GuiHands.countFuelUnits(player) >= 2) {
            return localTask(TaskKind.SMELT, "raw_meat", cookedMeat + Math.min(rawMeat, 6), null);
        }
        if (pickTier >= 2 && player.getBlockY() >= 54 && edibleFood < 4
                && (!perception.visibleFoodAnimals().isEmpty() || !perception.observedBerries().isEmpty())) {
            return localTask(TaskKind.GATHER_FOOD, "food", 4, null);
        }

        // 1. Stone pickaxe immediately whenever we already carry cobblestone + enough wood
        //    (e.g. if our stone pickaxe broke deep underground while still holding logs/sticks & cobble!)
        if (pickTier < 2 && canCraftStonePickaxe(stone, sticks, planks, logs, hasTable)
                && !isLocalTaskOnCooldown(TaskKind.CRAFT, "stone_pickaxe", lastTick)) {
            if (!hasTable && !isLocalTaskOnCooldown(TaskKind.CRAFT, "crafting_table", lastTick)) {
                return localTask(TaskKind.CRAFT, "crafting_table", 1, null);
            }
            return localTask(TaskKind.CRAFT, "stone_pickaxe", 1, null);
        }

        // 1b. Early wood & wooden pickaxe
        if (pickTier < 1) {
            if (!hasWoodForRecipe(2, 3, true, sticks, planks, logs, hasTable)
                    || (logs * 4 + planks < 12 && !hasTable)) {
                return localTask(TaskKind.GATHER_WOOD, "logs", 4, null);
            }
            if (!hasTable && !isLocalTaskOnCooldown(TaskKind.CRAFT, "crafting_table", lastTick)) {
                return localTask(TaskKind.CRAFT, "crafting_table", 1, null);
            }
            if (!isLocalTaskOnCooldown(TaskKind.CRAFT, "wooden_pickaxe", lastTick)) {
                return localTask(TaskKind.CRAFT, "wooden_pickaxe", 1, null);
            }
            return localTask(TaskKind.GATHER_WOOD, "logs", 4, null);
        }
        if ("wooden_pickaxe".equals(goal)) return null;

        // 2. Cobblestone & stone pickaxe (+ furnace & stone sword!)
        if (pickTier < 2) {
            if (stone < 3) return localTask(TaskKind.MINE_STONE, "stone", 14, null);
            if (!canCraftStonePickaxe(stone, sticks, planks, logs, hasTable)
                    || isLocalTaskOnCooldown(TaskKind.CRAFT, "stone_pickaxe", lastTick)) {
                return localTask(TaskKind.GATHER_WOOD, "logs", 3, null);
            }
            return localTask(TaskKind.CRAFT, "stone_pickaxe", 1, null);
        }
        if ("stone_pickaxe".equals(goal)) return null;

        // 3. Preparation before going deep underground: furnace, stone sword, spare wood, torches
        if (!hasFurnace && rawIron + ironIngots < 3) {
            if (stone < 8) return localTask(TaskKind.MINE_STONE, "stone", 12, null);
            if (!hasWoodForRecipe(0, 0, true, sticks, planks, logs, hasTable)
                    || isLocalTaskOnCooldown(TaskKind.CRAFT, "furnace", lastTick)) {
                return localTask(TaskKind.GATHER_WOOD, "logs", 2, null);
            }
            return localTask(TaskKind.CRAFT, "furnace", 1, null);
        }
        if (Math.max(Motor.bestHotbarWeaponScore(player), Motor.bestBackpackWeaponScore(player)) < 7.0
                && stone >= 2 && hasWoodForRecipe(1, 0, true, sticks, planks, logs, hasTable)
                && !isLocalTaskOnCooldown(TaskKind.CRAFT, "stone_sword", lastTick)) {
            return localTask(TaskKind.CRAFT, "stone_sword", 1, null);
        }
        if (torches < 4 && coal >= 2 && hasWoodForRecipe(1, 0, false, sticks, planks, logs, hasTable)
                && !isLocalTaskOnCooldown(TaskKind.CRAFT, "torch", lastTick)) {
            return localTask(TaskKind.CRAFT, "torch", 8, null);
        }
        // Anticipate shovel / axe when digging significant dirt/gravel or gathering bulk wood!
        boolean needFlintSoon = "nether_portal".equals(goal)
            && GuiHands.countItem(player, Items.FLINT_AND_STEEL) == 0 && GuiHands.countItem(player, Items.FLINT) == 0;
        if (!hasShovel(player) && stone >= 1 && hasWoodForRecipe(2, 0, true, sticks, planks, logs, hasTable)
                && !isLocalTaskOnCooldown(TaskKind.CRAFT, "stone_shovel", lastTick)
                && (soilBlocksBroken >= 6 || (needFlintSoon && (!perception.observedGravel().isEmpty() || GuiHands.countItem(player, Items.GRAVEL) > 0)))) {
            return localTask(TaskKind.CRAFT, "stone_shovel", 1, null);
        }
        if (!hasAxe(player) && stone >= 3 && hasWoodForRecipe(2, 0, true, sticks, planks, logs, hasTable)
                && !isLocalTaskOnCooldown(TaskKind.CRAFT, "stone_axe", lastTick)
                && player.getBlockY() >= 54 && logs < 3 && (logs * 4 + planks < 12) && !perception.observedLogs().isEmpty()) {
            return localTask(TaskKind.CRAFT, "stone_axe", 1, null);
        }

        // 3b. Fresh-world Nether portal shore-casting tech tree (bucket + flint_and_steel + water_bucket + cobblestone + lava pool!)
        if ("nether_portal".equals(goal)) {
            if (player.getBlockY() >= 48 && (logs * 4 + planks + sticks) < 8) {
                return localTask(TaskKind.GATHER_WOOD, "logs", 4, null);
            }
            boolean hasAnyBucket = GuiHands.countItem(player, Items.BUCKET) > 0
                || GuiHands.countItem(player, Items.WATER_BUCKET) > 0
                || GuiHands.countItem(player, Items.LAVA_BUCKET) > 0;
            boolean hasWaterBucket = GuiHands.countItem(player, Items.WATER_BUCKET) > 0;
            boolean hasFlintAndSteel = GuiHands.countItem(player, Items.FLINT_AND_STEEL) > 0;
            boolean hasFlint = GuiHands.countItem(player, Items.FLINT) > 0;
            int ironNeeded = (hasAnyBucket ? 0 : 3) + (hasFlintAndSteel ? 0 : 1);

            if (ironIngots < ironNeeded) {
                if (rawIron + ironIngots >= ironNeeded) {
                    if (!hasFurnace) {
                        if (stone < 8) return localTask(TaskKind.MINE_STONE, "stone", 12, null);
                        if (!hasWoodForRecipe(0, 0, true, sticks, planks, logs, hasTable)) {
                            return localTask(TaskKind.GATHER_WOOD, "logs", 2, null);
                        }
                        return localTask(TaskKind.CRAFT, "furnace", 1, null);
                    }
                    if (GuiHands.countFuelUnits(player) < ironNeeded) {
                        if (coal == 0 && !perception.nearestOreTargets(Perception.OreKind.COAL, player.getBlockPos(), 1, blacklistedTargets).isEmpty()) {
                            return localTask(TaskKind.MINE_ORE, "coal", 4, null);
                        }
                        return localTask(TaskKind.GATHER_WOOD, "logs", 3, null);
                    }
                    return localTask(TaskKind.SMELT, "raw_iron", ironNeeded, null);
                }
                return localTask(TaskKind.MINE_ORE, "iron", ironNeeded + 1, null);
            }
            if (!hasAnyBucket) {
                if (!hasWoodForRecipe(0, 0, true, sticks, planks, logs, hasTable)) {
                    return localTask(TaskKind.GATHER_WOOD, "logs", 2, null);
                }
                return localTask(TaskKind.CRAFT, "bucket", 1, null);
            }
            if (!hasFlintAndSteel) {
                if (!hasFlint) {
                    return localTask(TaskKind.GATHER_FLINT, "flint", 1, null);
                }
                return localTask(TaskKind.CRAFT, "flint_and_steel", 1, null);
            }
            if (!hasWaterBucket && GuiHands.countItem(player, Items.BUCKET) > 0) {
                return localTask(TaskKind.FILL_WATER, "water", 1, null);
            }
            if (PortalCaster.countSupportBlocks(player) < 12) {
                return localTask(TaskKind.MINE_STONE, "stone", 16, null);
            }
            if (portalLavaCandidate(player)) {
                return localTask(TaskKind.CAST_PORTAL, "shore", 1, null);
            }
            return localLavaSearch(player);
        }

        // 4. Iron ore -> smelt -> iron pickaxe
        if (pickTier < 3) {
            if (ironIngots >= 3) {
                if (!hasWoodForRecipe(2, 0, true, sticks, planks, logs, hasTable)) {
                    return localTask(TaskKind.GATHER_WOOD, "logs", 2, null);
                }
                return localTask(TaskKind.CRAFT, "iron_pickaxe", 1, null);
            }
            if (rawIron + ironIngots >= 3) {
                if (!hasFurnace) {
                    if (stone < 8) return localTask(TaskKind.MINE_STONE, "stone", 8, null);
                    if (!hasWoodForRecipe(0, 0, true, sticks, planks, logs, hasTable)) {
                        return localTask(TaskKind.GATHER_WOOD, "logs", 2, null);
                    }
                    return localTask(TaskKind.CRAFT, "furnace", 1, null);
                }
                if (GuiHands.countFuelUnits(player) < 3) {
                    if (coal == 0 && !perception.nearestOreTargets(Perception.OreKind.COAL, player.getBlockPos(), 1, blacklistedTargets).isEmpty()) {
                        return localTask(TaskKind.MINE_ORE, "coal", 4, null);
                    }
                    return localTask(TaskKind.GATHER_WOOD, "logs", 3, null);
                }
                return localTask(TaskKind.SMELT, "raw_iron", 3, null);
            }
            // Grab a bit of coal first if very close, then mine iron ore!
            if (coal < 3 && torches < 4) {
                List<BlockPos> nearCoal = perception.nearestOreTargets(Perception.OreKind.COAL, player.getBlockPos(), 1, blacklistedTargets);
                if (!nearCoal.isEmpty() && nearCoal.get(0).getSquaredDistance(player.getBlockPos()) < 22 * 22) {
                    return localTask(TaskKind.MINE_ORE, "coal", 4, nearCoal.get(0));
                }
            }
            return localTask(TaskKind.MINE_ORE, "iron", 4, null);
        }
        if ("iron_pickaxe".equals(goal)) return null;

        // 5. Diamonds -> diamond pickaxe!
        int needDiamonds = "diamond".equals(goal) ? 1 : 3;
        if (diamonds < needDiamonds) {
            // Keep a spare stone pickaxe for digging down through hundreds of blocks of stone so iron pickaxe stays fresh!
            if (GuiHands.countItem(player, Items.STONE_PICKAXE) == 0 && canCraftStonePickaxe(stone, sticks, planks, logs, hasTable)
                    && !isLocalTaskOnCooldown(TaskKind.CRAFT, "stone_pickaxe", lastTick)) {
                return localTask(TaskKind.CRAFT, "stone_pickaxe", 1, null);
            }
            // Keep torches handy for dark underground tunnels
            if (torches < 4 && coal >= 1 && hasWoodForRecipe(1, 0, false, sticks, planks, logs, hasTable)
                    && !isLocalTaskOnCooldown(TaskKind.CRAFT, "torch", lastTick)) {
                return localTask(TaskKind.CRAFT, "torch", 8, null);
            }
            // Keep enough wood for replacement stone pickaxes + final diamond_pickaxe underground!
            int woodUnits = logs * 4 + planks + sticks;
            if (!hasWoodForRecipe(2, 0, true, sticks, planks, logs, hasTable)) {
                return localTask(TaskKind.GATHER_WOOD, "logs", 4, null);
            }
            if (!perception.isDiagnosticRevealOres() && player.getBlockY() > 40 && woodUnits < 8) {
                return localTask(TaskKind.GATHER_WOOD, "logs", 4, null);
            }
            return localTask(TaskKind.MINE_ORE, "diamond", needDiamonds, null);
        }
        if ("diamond".equals(goal)) return null;

        if ("diamond_pickaxe".equals(goal)) {
            if (GuiHands.countItem(player, Items.DIAMOND_PICKAXE) < 1) {
                if (!hasWoodForRecipe(2, 0, true, sticks, planks, logs, hasTable)) {
                    return localTask(TaskKind.GATHER_WOOD, "logs", 2, null);
                }
                return localTask(TaskKind.CRAFT, "diamond_pickaxe", 1, null);
            }
            return null;
        }

        return localTask(TaskKind.EXPLORE, "explore", 16, null);
    }

    private static String localCooldownKey(TaskKind kind, String target) {
        return kind.name() + ":" + (target == null ? "" : target.toLowerCase());
    }

    private boolean isLocalTaskOnCooldown(TaskKind kind, String target, int tick) {
        Integer until = localTaskFailureCooldownUntil.get(localCooldownKey(kind, target));
        return until != null && tick < until;
    }

    private Task localTask(TaskKind kind, String target, int count, BlockPos pos) {
        localSeq++;
        return new Task("local-" + localSeq, kind, target, count, pos, safeExcavationMode, "local");
    }

    // ===================== NAVIGATION & HELPERS =====================

    /** True whenever the player is underground OR under a dirt/stone roof (never stops short or aborts mid-pillar!). */
    private boolean isUndergroundOrRoofed(ClientPlayerEntity player, ClientWorld world) {
        if (route.isMidPillar()) return true;
        BlockPos feet = player.getBlockPos();
        if (player.isTouchingWater() && feet.getY() >= 60 && !hasRockRoofAbove(world, feet)) return false;
        return CaveExplorer.isInsideNaturalCave(feet.getY(),
            world.getLightLevel(net.minecraft.world.LightType.SKY, feet), hasRockRoofAbove(world, feet));
    }

    private ItemEntity findNearbyWorkstationDrop(BlockPos origin) {
        if (origin == null) return null;
        Vec3d center = Vec3d.ofCenter(origin);
        ItemEntity best = null;
        double bestSq = 25.0;
        for (ItemEntity item : perception.visibleDrops()) {
            if (!item.isAlive()) continue;
            var stack = item.getStack();
            if (!stack.isOf(Items.CRAFTING_TABLE) && !stack.isOf(Items.FURNACE)) continue;
            double dSq = item.squaredDistanceTo(center);
            if (dSq < bestSq) {
                bestSq = dSq;
                best = item;
            }
        }
        return best;
    }

    /** Keep marching straight across wide overhead aquifers; only rotate heading when a detour hits a blockage. */
    static int nextSurfaceClimbDetourDir(int currentDir, boolean blocked, double horizontalProgress) {
        return (blocked || horizontalProgress < 4.5) ? ((currentDir + 1) & 3) : (currentDir & 3);
    }

    private void climbToSurface(ClientPlayerEntity player, ClientWorld world, int currentTick, String label) {
        statusText = label;
        Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
        Pathfinder.Options climbOpts = hasAnyPickaxe(player) ? opts : opts.withBareHandedEscape();
        BlockPos feet = player.getBlockPos();

        // If an overhead waterfall/aquifer blocked vertical climbing, route laterally away first before resuming climb!
        if (surfaceClimbDetourTicks > 0 && surfaceClimbDetourTarget != null) {
            surfaceClimbDetourTicks--;
            RouteExecutor.Status dst = navigateToward(player, Pathfinder.Goal.near(surfaceClimbDetourTarget, 2.2), climbOpts, currentTick);
            statusText = "detouring around overhead hazard";
            boolean done = dst == RouteExecutor.Status.COMPLETE
                || dst == RouteExecutor.Status.STUCK
                || feet.getSquaredDistance(surfaceClimbDetourTarget) <= 2.5 * 2.5
                || surfaceClimbDetourTicks == 0;
            if (done) {
                double moved = surfaceClimbDetourOrigin == null ? 0.0
                    : Math.hypot(feet.getX() - surfaceClimbDetourOrigin.getX(), feet.getZ() - surfaceClimbDetourOrigin.getZ());
                branchDirIndex = nextSurfaceClimbDetourDir(branchDirIndex, dst == RouteExecutor.Status.STUCK, moved);
                surfaceClimbDetourTicks = 0;
                surfaceClimbDetourTarget = null;
                surfaceClimbDetourOrigin = null;
                surfaceClimbNextDetourTick = currentTick + 120;
                route.clear();
            }
            return;
        }

        int surfaceTargetY = Math.max(66, feet.getY() + 6);
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.climbToY(surfaceTargetY), opts, currentTick);
        if (st == RouteExecutor.Status.STUCK && !hasAnyPickaxe(player)) {
            route.clear();
            replanCooldown = 0;
            st = navigateToward(player, Pathfinder.Goal.climbToY(surfaceTargetY), opts.withBareHandedEscape(), currentTick);
        }
        boolean startDetour = false;
        if (st == RouteExecutor.Status.STUCK) {
            // Try a nearer upward step, and if still blocked (e.g., overhead waterfall/aquifer), detour laterally!
            route.clear();
            replanCooldown = 0;
            RouteExecutor.Status shortSt = navigateToward(player, Pathfinder.Goal.climbToY(feet.getY() + 4), climbOpts, currentTick);
            if (shortSt == RouteExecutor.Status.STUCK) {
                startDetour = true;
            }
        } else if (currentTick >= surfaceClimbNextDetourTick && currentTick - climbLastProgressTick >= 140) {
            // No upward Y gain for 7s (e.g., blocked by a wide aquifer ceiling): march further out in the same direction!
            startDetour = true;
        }
        if (startDetour) {
            int[][] dirs = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};
            int[] d = dirs[branchDirIndex & 3];
            surfaceClimbDetourOrigin = feet.toImmutable();
            surfaceClimbDetourTarget = new BlockPos(
                feet.getX() + d[0] * 16, Math.min(62, feet.getY() + 1), feet.getZ() + d[1] * 16);
            surfaceClimbDetourTicks = 200;
            surfaceClimbNextDetourTick = currentTick + 200;
            route.clear();
            replanCooldown = 0;
            statusText = "detouring around overhead hazard";
        }
    }

    private RouteExecutor.Status navigateToward(ClientPlayerEntity player, Pathfinder.Goal navGoal,
                                                Pathfinder.Options opts, int currentTick) {
        if (!route.hasPlan()) {
            if (replanCooldown > 0) return RouteExecutor.Status.RUNNING;
            Pathfinder.Options effectiveOpts = opts.allowTerrainDigging()
                ? opts.withStairHint(route.stairHintDx(currentTick), route.stairHintDz(currentTick))
                : opts;
            Pathfinder.Plan plan = pathfinder.search(perception, player, player.getBlockPos(), navGoal, effectiveOpts);
            if (plan.isEmpty()) {
                if (plan.complete()) return RouteExecutor.Status.COMPLETE;
                replanCooldown = 6;
                if (progressMonitor != null) progressMonitor.recordRouteStuck(currentTick);
                return RouteExecutor.Status.STUCK;
            }
            replanCooldown = 6;
            consecutivePlanFailures = 0;
            route.setPlan(plan);
        }
        RouteExecutor.Status st = route.tick(currentTick, true);
        if (st == RouteExecutor.Status.INVALIDATED) {
            if (++consecutiveRouteInvalidations >= 4) {
                consecutiveRouteInvalidations = 0;
                replanCooldown = 6;
                return RouteExecutor.Status.STUCK;
            }
            replanCooldown = 0; // immediately replan on next tick!
            return RouteExecutor.Status.RUNNING;
        }
        consecutiveRouteInvalidations = 0;
        if (st == RouteExecutor.Status.COMPLETE && !route.currentPlan().complete()) {
            // Partial segment finished — seamlessly plan next segment!
            route.clear();
            replanCooldown = 0;
            return RouteExecutor.Status.RUNNING;
        }
        return st;
    }

    /** Clears an unrelated task route before handing off to exploration without wiping an active explore climb-out route. */
    private void clearRouteForExplore() {
        if (!exploreClimbingOut) {
            route.clear();
        }
    }

    private void exploreForResources(ClientPlayerEntity player, ClientWorld world, int currentTick, String label) {
        statusText = label;
        BlockPos feet = player.getBlockPos();

        if (surfaceClimbDetourTicks > 0 && reflexes.flood.near(feet) && !player.isTouchingWater()) {
            climbToSurface(player, world, currentTick, "moving clear of the flooded shaft");
            return;
        }
        // 1. If in water, climb out onto a reachable low dry shore (dy 0..1), or swim along open water / carve a step out if walled in!
        if (player.isTouchingWater()) {
            Vec3d wPos = player.getPos();
            if (exploreLastPos == null || Math.hypot(wPos.x - exploreLastPos.x, wPos.z - exploreLastPos.z) > 1.2) {
                exploreLastPos = wPos;
                exploreStuckTicks = 0;
            } else {
                exploreStuckTicks++;
            }

            BlockPos dryShore = findNearestDryShore(player, world);
            if (exploreStuckTicks >= 32) {
                if (dryShore != null) blacklistedTargets.add(dryShore);
                // Steep stone/dirt wall blocking water exit: carve a 2-high walkable step (headroom + feet) if diggable!
                BlockPos aheadFeet = BlockPos.ofFloored(
                    player.getX() + Math.cos(exploreHeadingRad) * 1.15,
                    player.getY() + 1.0,
                    player.getZ() + Math.sin(exploreHeadingRad) * 1.15);
                BlockPos aheadHead = aheadFeet.up();
                BlockPos carvePos = !Perception.isPassable(world.getBlockState(aheadHead)) ? aheadHead
                    : (!Perception.isPassable(world.getBlockState(aheadFeet)) ? aheadFeet : null);
                BlockState wallSt = carvePos == null ? null : world.getBlockState(carvePos);
                if (carvePos != null && !wallSt.isAir() && wallSt.getFluidState().isEmpty()
                        && !Perception.isUnbreakable(wallSt) && !Perception.isHazardBlock(wallSt)
                        && bestPickaxeTier(player) >= 1) {
                    motor.mineBlock(carvePos, true, true);
                    // Only hold jump if submerged; in shallow water staying planted avoids the 5x floating mining penalty!
                    boolean needSwimUp = player.isSubmergedInWater() || player.getAir() < 260;
                    motor.moveToward(Vec3d.ofBottomCenter(aheadFeet), false, needSwimUp, false, false);
                    statusText = "carving exit out of water";
                    int carveLimit = motor.breakingProgress() > 0.01f ? 220 : 95;
                    if (exploreStuckTicks > carveLimit) {
                        exploreHeadingRad = pickOpenWaterHeading(player, world, exploreHeadingRad);
                        exploreStuckTicks = 0;
                        exploreLastPos = wPos;
                    }
                    return;
                }
                exploreHeadingRad = pickOpenWaterHeading(player, world, exploreHeadingRad);
                exploreStuckTicks = 0;
                exploreLastPos = wPos;
                dryShore = findNearestDryShore(player, world);
            }

            if (dryShore != null) {
                exploreHeadingRad = Math.atan2(dryShore.getZ() + 0.5 - player.getZ(), dryShore.getX() + 0.5 - player.getX());
                motor.moveToward(Vec3d.ofBottomCenter(dryShore), false, true, false, true);
                statusText = "climbing out of water";
                return;
            }
            // Open water: keep ONE steady open-water heading (never splash into a vertical cliff!)
            Vec3d target = player.getPos().add(Math.cos(exploreHeadingRad) * 12.0, 0, Math.sin(exploreHeadingRad) * 12.0);
            motor.moveToward(target, false, true, false, true);
            statusText = "swimming toward land";
            return;
        }

        if (canopyExit != null && !player.isOnGround()) {
            motor.moveToward(Vec3d.ofBottomCenter(canopyExit), false, false, false, true);
            statusText = "landing below the canopy";
            return;
        }
        boolean onCanopy = world.getBlockState(feet.down()).getBlock() instanceof LeavesBlock;
        if (onCanopy && !route.isMidPillar()) {
            if (exploreClimbingOut) {
                route.clear();
                exploreClimbingOut = false;
            }
            exploreClimbCooldownUntilTick = currentTick + 100;
            if (descendFromTreeCanopy(player, world)) {
                statusText = "descending from tree canopy";
                return;
            }
        } else if (player.isOnGround() && canopyLastPos != null) {
            canopyExit = null;
            canopyLastPos = null;
            canopySearchTicks = canopyStuckTicks = 0;
            exploreFlipCount = exploreStuckTicks = 0;
            exploreClimbCooldownUntilTick = currentTick + 120;
        }

        // 2b. Record coarse 32x32 surface regions (and 8x8 local sectors) so overland travel strides into new lands
        //     instead of combing every small patch in a tight radius!
        long sectorKey = surfaceSectorKey(feet.getX(), feet.getZ());
        if (sectorKey != lastExploredSectorKey) {
            lastExploredSectorKey = sectorKey;
            ticksInExploredSector = 0;
            exploredSurfaceSectors.merge(sectorKey, 1, (a, b) -> Math.min(12, a + b));
        } else if (++ticksInExploredSector >= 45) {
            ticksInExploredSector = 0;
            exploredSurfaceSectors.merge(sectorKey, 1, (a, b) -> Math.min(12, a + b));
        }
        long regionKey = surfaceRegionKey(feet.getX(), feet.getZ());
        if (regionKey != lastExploredRegionKey) {
            lastExploredRegionKey = regionKey;
            exploredSurfaceRegions.merge(regionKey, 1, (a, b) -> Math.min(12, a + b));
        }
        if (currentTick % 40 == 0) {
            int dryDirs = countDryLandDirections(player, world);
            onIslandLikely = feet.getY() <= 78 && dryDirs <= 2;
        }
        if (onIslandLikely) {
            islandConfinedTicks++;
        } else {
            islandConfinedTicks = 0;
        }

        // 2c. If latched into climbing out of a pit/overhang, finish climbing ALL the way out into open sky before resuming walking!
        if (exploreClimbingOut) {
            exploreClimbTicks++;
            boolean clearSky = feet.getY() >= exploreClimbTargetY && !isUndergroundOrRoofed(player, world);
            if (clearSky || exploreClimbTicks > 200) {
                exploreClimbCooldownUntilTick = currentTick + 100;
                exploreClimbingOut = false;
                exploreClimbTicks = 0;
                exploreFlipCount = 0;
                exploreStuckTicks = 0;
                pitConfinedTicks = 0;
                pitAnchorPos = null;
                exploreLastPos = player.getPos();
                exploreHeadingRad = pickBestDryHeading(player, world, exploreHeadingRad + Math.PI * 0.5, true);
                route.clear();
            } else {
                Pathfinder.Options climbOpts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
                RouteExecutor.Status cst = navigateToward(player, Pathfinder.Goal.climbToY(exploreClimbTargetY), climbOpts, currentTick);
                statusText = "climbing out of tight terrain";
                if (cst == RouteExecutor.Status.COMPLETE || cst == RouteExecutor.Status.STUCK) {
                    exploreClimbCooldownUntilTick = currentTick + 100;
                    exploreClimbingOut = false;
                    exploreClimbTicks = 0;
                    exploreFlipCount = 0;
                    exploreStuckTicks = 0;
                    pitConfinedTicks = 0;
                    pitAnchorPos = null;
                    exploreLastPos = player.getPos();
                    exploreHeadingRad = pickBestDryHeading(player, world, exploreHeadingRad + Math.PI * 0.75, true);
                    route.clear();
                }
                return;
            }
        }

        if (sideStepUntil > currentTick && route.hasPlan() && !onCanopy) {
            statusText = "walking around a surface obstacle";
            if (route.tick(currentTick, true) == RouteExecutor.Status.RUNNING) return;
            route.clear();
        }
        if (sideStepUntil != 0) {
            sideStepUntil = 0;
            route.clear();
        }

        // 3. Fast pit/hole detection (never jump for 20s inside a 2-block dug hole before pillaring or carving a step out!)
        Vec3d curPos = player.getPos();
        if (pitAnchorPos == null
                || Math.hypot(curPos.x - (pitAnchorPos.getX() + 0.5), curPos.z - (pitAnchorPos.getZ() + 0.5)) > 3.2
                || feet.getY() > pitAnchorPos.getY()) {
            pitAnchorPos = feet.toImmutable();
            pitConfinedTicks = 0;
        } else {
            pitConfinedTicks++;
        }
        boolean enclosedPit = isEnclosedInPit(player, world);
        boolean confinedInHole = pitConfinedTicks >= 60 && countSurroundingHighWalls(player, world) >= 3;
        if (!onCanopy && currentTick >= exploreClimbCooldownUntilTick && (enclosedPit || confinedInHole)) {
            exploreClimbingOut = true;
            exploreClimbTargetY = feet.getY() + 2;
            exploreClimbTicks = 0;
            pitConfinedTicks = 0;
            pitAnchorPos = null;
            route.clear();
            replanCooldown = 0;
            Pathfinder.Options climbOpts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
            navigateToward(player, Pathfinder.Goal.climbToY(exploreClimbTargetY), climbOpts, currentTick);
            statusText = "climbing out of pit";
            return;
        }

        // 3b. Net-displacement anti-circling watchdog: must genuinely travel >= 14m away within ~8s or force an unvisited inland bearing!
        if (exploreProgressAnchor == null
                || Math.hypot(curPos.x - exploreProgressAnchor.x, curPos.z - exploreProgressAnchor.z) >= 14.0) {
            exploreProgressAnchor = curPos;
            exploreAnchorTicks = 0;
        } else {
            exploreAnchorTicks++;
        }

        // 3c. Track immediate horizontal progress so we NEVER jam against a 2-block hillside/corner!
        if (exploreLastPos == null || Math.hypot(curPos.x - exploreLastPos.x, curPos.z - exploreLastPos.z) > 1.4) {
            exploreLastPos = curPos;
            exploreStuckTicks = 0;
            exploreFlipCount = 0;
        } else {
            exploreStuckTicks++;
        }

        boolean stuck = exploreStuckTicks >= 20;
        boolean circling = exploreAnchorTicks >= 160;
        boolean rawHeadingBad = isHeadingIntoWaterOrWall(player, world, exploreHeadingRad);
        boolean wideWaterAhead = rawHeadingBad && isHeadingIntoWideWater(player, exploreHeadingRad);
        boolean headingBad = rawHeadingBad && shouldFlipForHeadingBad(currentTick, lastHeadingBadFlipTick, wideWaterAhead);
        if (survey.underway() && (stuck || circling || wideWaterAhead && headingBad)) {
            survey.obstruction(exploreHeadingRad, boxedByTerrain(player));
        }
        if (stuck) {
            exploreFlipCount++;
            // A trunk or a tight bend is not a pit. Route around it at ground level
            // before considering any elevation change; mining is never a steering aid.
            if (exploreFlipCount >= 2 && !onCanopy && !enclosedPit) {
                int x = (int) Math.floor(curPos.x + Math.cos(surfaceMacroHeadingRad) * 9);
                int z = (int) Math.floor(curPos.z + Math.sin(surfaceMacroHeadingRad) * 9);
                route.clear();
                if (navigateToward(player, Pathfinder.Goal.nearXZ(x, z, 2),
                        Pathfinder.Options.surface(0, player.getHealth() > 10), currentTick) == RouteExecutor.Status.RUNNING
                        && route.hasPlan()) {
                    sideStepUntil = currentTick + 44;
                    exploreStuckTicks = exploreFlipCount = 0;
                    return;
                }
            }
            // First sidestep smoothly around the local obstacle while preserving our committed overland direction!
            double prevRad = exploreHeadingRad;
            exploreHeadingRad = pickBestDryHeading(player, world, exploreHeadingRad, true, true);
            lastHeadingBadFlipTick = currentTick;
            traceHeadingChange("stuck", prevRad, exploreHeadingRad, true);
            exploreStuckTicks = 0;
            exploreLastPos = curPos;
        } else if (circling) {
            // Truly blocked/looping in a 14m pocket: pick a NEW open dry-land macro heading (preferring flanks over 180-deg backtrack)!
            exploreAnchorStalls++;
            double prevRad = exploreHeadingRad;
            exploreHeadingRad = pickBestDryHeading(player, world, exploreHeadingRad, true, false);
            surfaceMacroHeadingRad = survey.underway() ? survey.bearing() : exploreHeadingRad;
            surfaceMacroHeadingSet = true;
            lastHeadingBadFlipTick = currentTick;
            headingBadFlipStreak = 0;
            traceHeadingChange("circling", prevRad, exploreHeadingRad, false);
            exploreProgressAnchor = curPos;
            exploreAnchorTicks = 0;
            exploreFlipCount = 0;
        } else if (!surfaceMacroHeadingSet || activeTicks == 1 || headingBad || activeTicks % 360 == 0
                || (survey.underway() && currentTick >= surveyRecenterTick
                    && Math.abs(wrapAngleRad(exploreHeadingRad - survey.bearing())) > 0.28)) {
            // NEVER trigger a 1-tick flip-flop between two blocked angles!
            // Rate-limit headingBad flips, and if 3+ flips happen in quick succession, widen to a fresh open macro heading.
            if (headingBad) {
                headingBadFlipStreak = (currentTick - lastHeadingBadFlipTick <= 55) ? (headingBadFlipStreak + 1) : 1;
                lastHeadingBadFlipTick = currentTick;
            } else {
                headingBadFlipStreak = 0;
            }
            boolean forceFreshMacro = wideWaterAhead || headingBadFlipStreak >= 3;
            boolean preserve = !forceFreshMacro && surfaceMacroHeadingSet;
            double prevRad = exploreHeadingRad;
            String reason = !surfaceMacroHeadingSet ? "init" : (wideWaterAhead ? "wideWater" : (headingBad ? "headingBad" : "periodic"));
            exploreHeadingRad = pickBestDryHeading(player, world, exploreHeadingRad, headingBad, preserve);
            if (!surfaceMacroHeadingSet || forceFreshMacro) {
                surfaceMacroHeadingRad = survey.underway() ? survey.bearing() : exploreHeadingRad;
                surfaceMacroHeadingSet = true;
                if (headingBadFlipStreak >= 3) headingBadFlipStreak = 0;
            }
            traceHeadingChange(reason, prevRad, exploreHeadingRad, preserve);
        }

        if (survey.underway() && (stuck || circling || headingBad || currentTick >= surveyRecenterTick)) {
            surveyRecenterTick = currentTick + 46;
        }
        walkDryHeading(player, world, exploreHeadingRad, currentTick, label);
    }

    boolean isOnIslandLikely() {
        return onIslandLikely;
    }

    static long surfaceSectorKey(int blockX, int blockZ) {
        return (((long) (blockX >> 3)) << 32) | ((blockZ >> 3) & 0xffffffffL);
    }

    static long surfaceRegionKey(int blockX, int blockZ) {
        return (((long) (blockX >> 5)) << 32) | ((blockZ >> 5) & 0xffffffffL);
    }

    static double surfaceSectorScore(int visits) {
        return visits <= 0 ? 9.0 : -11.0 * Math.min(6, visits);
    }

    /** True if all 4 cardinal directions immediately around feet are 2+ block high walls (or blocked headroom) with no walkable exit. */
    private boolean isEnclosedInPit(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        BlockState headroom = perception.getObserved(feet.up(2));
        if (headroom != null && headroom.getBlock() instanceof LeavesBlock) return false;
        boolean selfHeadroom = Perception.isPassable(headroom);
        int[][] cardinals = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : cardinals) {
            BlockPos adj = feet.add(d[0], 0, d[1]);
            BlockState f = world.getBlockState(adj);
            BlockState h = world.getBlockState(adj.up());
            if (f.getBlock() instanceof LeavesBlock || h.getBlock() instanceof LeavesBlock
                    || f.isIn(BlockTags.LOGS) || h.isIn(BlockTags.LOGS)) return false;
            if (Perception.isPassable(f) && Perception.isPassable(h)) {
                return false; // open flat exit
            }
            if (selfHeadroom && Perception.isSolidSupport(f)
                    && Perception.isPassable(h) && Perception.isPassable(world.getBlockState(adj.up(2)))) {
                return false; // walkable 1-block step-up exit
            }
        }
        return true;
    }

    /** Counts how many of the 4 cardinal directions hit a 2+ block high wall within 1..2 blocks (characteristic of a dug pit). */
    private int countSurroundingHighWalls(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        int[][] cardinals = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        int walls = 0;
        for (int[] d : cardinals) {
            for (int dist = 1; dist <= 2; dist++) {
                BlockPos p = feet.add(d[0] * dist, 0, d[1] * dist);
                BlockState lower = perception.getObserved(p), upper = perception.getObserved(p.up());
                if (Perception.isSolidSupport(lower) && Perception.isSolidSupport(upper)
                        && !(lower.getBlock() instanceof LeavesBlock) && !(upper.getBlock() instanceof LeavesBlock)
                        && !lower.isIn(BlockTags.LOGS) && !upper.isIn(BlockTags.LOGS)) {
                    walls++;
                    break;
                }
            }
        }
        return walls;
    }

    private void walkDryHeading(ClientPlayerEntity player, ClientWorld world, double headingRad, int currentTick, String label) {
        statusText = label;
        if (player.isTouchingWater()) {
            BlockPos shore = findNearestDryShore(player, world);
            if (shore != null) {
                motor.moveToward(Vec3d.ofBottomCenter(shore), false, true, false, true);
                return;
            }
        }
        double dx = Math.cos(headingRad);
        double dz = Math.sin(headingRad);
        // Calmly skirt around ambient outdoor night hostiles (7.5-15m) instead of freezing or boxing up!
        Vec3d repulse = reflexes != null ? reflexes.softHostileRepulsion(player) : Vec3d.ZERO;
        if (repulse.lengthSquared() > 1e-4) {
            dx = dx * 0.72 + repulse.x * 0.45;
            dz = dz * 0.72 + repulse.z * 0.45;
            double len = Math.max(1e-4, Math.hypot(dx, dz));
            dx /= len;
            dz /= len;
        }
        int nx = (int) Math.floor(player.getX() + dx * 0.95);
        int nz = (int) Math.floor(player.getZ() + dz * 0.95);
        if (player.isOnGround() && hasDangerousDropAhead(nx, player.getBlockY(), nz)) {
            motor.lookAtPoint(new Vec3d(nx + 0.5, player.getY() - 1, nz + 0.5), Motor.LookMode.NORMAL);
            exploreStuckTicks += 2;
            return;
        }
        Vec3d target = player.getPos().add(dx * 10.0, 0, dz * 10.0);

        // If a low tree leaf block right over a 1-block grass step is blocking headroom, clear it cleanly in 1 swing!
        BlockPos obstructingLeaf = findLowStepLeafBlocker(player, world, dx, dz);
        if (obstructingLeaf != null) {
            motor.mineBlock(obstructingLeaf, true, false);
            motor.moveToward(target, false, false, false, false);
            return;
        }

        // Crisp 3-point shoulder-width proactive jump over 1-block ledges (never jump uselessly into 2-high walls or 1.5-tall fences/walls!)
        boolean headroomClear = motor.hasJumpHeadroom(player);
        boolean unjumpableAhead = isUnjumpableObstacleAhead(player, world, headingRad);
        if (unjumpableAhead && player.horizontalCollision) {
            exploreStuckTicks += 4; // sidestep in ~0.25s instead of rubbing against an unjumpable wall/fence!
        }
        boolean stepUpAhead = headroomClear && !unjumpableAhead && shouldStepUpAlongHeading(player, world, headingRad);
        boolean jump = stepUpAhead || (!unjumpableAhead && player.horizontalCollision && headroomClear) || player.isTouchingWater();

        // Humanized discrete curved glances left/right while marching along the committed dry-land heading
        // (holds each gaze fixation still instead of robotic continuous sine-wave camera panning!)
        float moveYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        motor.lookAroundHumanized(moveYaw, 4.0f, 52.0f, 8.0f, currentTick, Motor.LookMode.NORMAL);
        motor.moveToward(target, !player.isTouchingWater(), jump, false, false);
    }

    /** True when an unjumpable obstacle sits immediately ahead: 2+ block solid wall OR >1.25-block collision shape (fences, stone walls, closed gates). */
    private boolean isUnjumpableObstacleAhead(ClientPlayerEntity player, ClientWorld world, double headingRad) {
        double dx = Math.cos(headingRad);
        double dz = Math.sin(headingRad);
        int by = player.getBlockY();
        BlockPos ahead = BlockPos.ofFloored(player.getX() + dx * 0.95, by, player.getZ() + dz * 0.95);
        BlockState stFeet = world.getBlockState(ahead);
        if (stFeet.getCollisionShape(world, ahead).getMax(Direction.Axis.Y) > 1.25) {
            return true;
        }
        return !Perception.isPassable(stFeet)
            && !Perception.isPassable(world.getBlockState(ahead.up()));
    }

    /** 3-point shoulder-width check for a clean climbable 1-block step-up directly along headingRad. */
    private boolean shouldStepUpAlongHeading(ClientPlayerEntity player, ClientWorld world, double headingRad) {
        double dx = Math.cos(headingRad);
        double dz = Math.sin(headingRad);
        double px = -dz;
        double pz = dx;
        double[] dists = {0.68, 1.05};
        double[] offsets = {0.0, 0.26, -0.26};
        int by = player.getBlockY();
        if (!Perception.isPassable(world.getBlockState(player.getBlockPos().up(2)))) {
            return false;
        }
        for (double dist : dists) {
            for (double off : offsets) {
                BlockPos ahead = BlockPos.ofFloored(
                    player.getX() + dx * dist + px * off,
                    by,
                    player.getZ() + dz * dist + pz * off);
                if (Perception.isSolidSupport(world.getBlockState(ahead))
                        && Perception.isPassable(world.getBlockState(ahead.up()))
                        && Perception.isPassable(world.getBlockState(ahead.up(2)))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Detects low tree leaves directly above a 1-block step-up that would cause head-bonking under a canopy. */
    private BlockPos findLowStepLeafBlocker(ClientPlayerEntity player, ClientWorld world, double dx, double dz) {
        int by = player.getBlockY();
        BlockPos selfTop = player.getBlockPos().up(2);
        if (player.horizontalCollision && world.getBlockState(selfTop).getBlock() instanceof LeavesBlock) {
            return selfTop;
        }
        BlockPos ahead = BlockPos.ofFloored(player.getX() + dx * 0.95, by, player.getZ() + dz * 0.95);
        if (Perception.isSolidSupport(world.getBlockState(ahead)) && Perception.isPassable(world.getBlockState(ahead.up()))) {
            BlockPos leaf = ahead.up(2);
            if (world.getBlockState(leaf).getBlock() instanceof LeavesBlock
                    && player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(leaf)) <= Motor.REACH_SQ) {
                return leaf;
            }
        }
        return null;
    }

    /** True when stepping onto (bx, by, bz) drops >=4 blocks onto dry ground/abyss (mountain cliff or ravine rim). */
    private boolean hasDangerousDropAhead(int bx, int by, int bz) {
        BlockState at = perception.getObserved(bx, by, bz);
        if (Perception.isHazardBlock(at)) return true;
        if (!Perception.isPassable(at)) return false;
        for (int drop = 1; drop <= 3; drop++) {
            BlockState below = perception.getObserved(bx, by - drop, bz);
            if (below == null || Perception.isHazardBlock(below)) return true;
            if (Perception.isSolidSupport(below) || below.getFluidState().isIn(net.minecraft.registry.tag.FluidTags.WATER)) {
                return false;
            }
        }
        return true;
    }

    private boolean isHeadingIntoWaterOrWall(ClientPlayerEntity player, ClientWorld world, double rad) {
        double dx = Math.cos(rad);
        double dz = Math.sin(rad);
        int by = player.getBlockY();
        // Immediate 1-block sheer wall or >=4-block cliff drop check (never sprint off mountain cliffs or ravines!)
        int bx1 = (int) Math.floor(player.getX() + dx * 1.15);
        int bz1 = (int) Math.floor(player.getZ() + dz * 1.15);
        BlockState atFeet = world.getBlockState(new BlockPos(bx1, by, bz1));
        BlockState atHead = world.getBlockState(new BlockPos(bx1, by + 1, bz1));
        if (atFeet.getCollisionShape(world, new BlockPos(bx1, by, bz1)).getMax(Direction.Axis.Y) > 1.25) return true;
        if (!Perception.isPassable(atFeet) && !Perception.isPassable(atHead)) return true;
        if (hasDangerousDropAhead(bx1, by, bz1)) return true;
        int bx2 = (int) Math.floor(player.getX() + dx * 2.15);
        int bz2 = (int) Math.floor(player.getZ() + dz * 2.15);
        if (Perception.isPassable(atFeet)) {
            // Compute actual ground level at step 1 so gentle 1-2 block/step descending hillsides
            // are NEVER misclassified as 4-block sheer cliffs!
            int step1Y = by;
            for (int drop = 1; drop <= 3; drop++) {
                BlockState below = perception.getObserved(bx1, by - drop, bz1);
                if (Perception.isSolidSupport(below)) {
                    step1Y = by - drop + 1;
                    break;
                }
            }
            // Sparse air samples beyond the next step are a reason to look down,
            // not evidence of a cliff that should immediately reverse the march.
            if (perception.getObserved(bx2, step1Y - 1, bz2) != null
                    && hasDangerousDropAhead(bx2, step1Y, bz2)) return true;
        }

        // Track surface elevation step-by-step so gentle 1-block-per-step hillsides are climbable while sheer cliffs & water are avoided!
        int prevY = by;
        for (int dist = 2; dist <= 6; dist += 2) {
            int bx = (int) Math.floor(player.getX() + dx * dist);
            int bz = (int) Math.floor(player.getZ() + dz * dist);
            for (int dy = 3; dy >= -3; dy--) {
                BlockState st = perception.getObserved(bx, prevY + dy, bz);
                if (st == null) continue;
                if (!st.getFluidState().isEmpty()) return true;
                if (Perception.isSolidSupport(st)) {
                    int surfY = prevY + dy + 1;
                    // Sheer cliff rising >= 3 blocks over 2 horizontal blocks (with solid wall above)?
                    if (surfY - prevY >= 3 && Perception.isSolidSupport(perception.getObserved(bx, surfY, bz))) return true;
                    prevY = surfY;
                    break;
                }
            }
        }
        return false;
    }

    /** Wide water or a sustained sheer face, not just a single tree or an unseen horizon. */
    private boolean boxedByTerrain(ClientPlayerEntity player) {
        int blocked = 0;
        for (int i = 0; i < 8; i++) {
            double angle = i * Math.PI / 4;
            if (isHeadingIntoWideWater(player, angle)) {
                blocked++;
                continue;
            }
            int cliffs = 0;
            for (int d = 3; d <= 9; d += 3) {
                int x = (int) Math.floor(player.getX() + Math.cos(angle) * d);
                int z = (int) Math.floor(player.getZ() + Math.sin(angle) * d);
                BlockState wall = perception.getObserved(x, player.getBlockY() + 2, z);
                if (Perception.isSolidSupport(wall) && !(wall.getBlock() instanceof LeavesBlock) && !wall.isIn(BlockTags.LOGS)) cliffs++;
            }
            if (cliffs >= 2) blocked++;
        }
        return blocked >= 6;
    }

    /** Counts how many of 8 compass directions have continuous dry land rather than open ocean/water. */
    private int countDryLandDirections(ClientPlayerEntity player, ClientWorld world) {
        int by = player.getBlockY();
        int dryCount = 0;
        int[] probeDists = {6, 14, 24, 36};
        for (int i = 0; i < 8; i++) {
            double rad = i * (Math.PI / 4.0);
            double dx = Math.cos(rad);
            double dz = Math.sin(rad);
            int waterHits = 0;
            int dryHits = 0;
            for (int dist : probeDists) {
                int bx = (int) Math.floor(player.getX() + dx * dist);
                int bz = (int) Math.floor(player.getZ() + dz * dist);
                for (int dy = 8; dy >= -10; dy--) {
                    BlockState st = perception.getObserved(bx, by + dy, bz);
                    if (st == null) continue;
                    if (st.getFluidState().isIn(net.minecraft.registry.tag.FluidTags.WATER)) {
                        waterHits++;
                        break;
                    }
                    if (Perception.isSolidSupport(st)) {
                        dryHits++;
                        break;
                    }
                }
            }
            if (waterHits == 0 && dryHits > 0) {
                dryCount++;
            } else if (waterHits == 0 && dryHits == 0) {
                // Unobserved direction — don't falsely call it ocean
                dryCount++;
            }
        }
        return dryCount;
    }

    /** True when observed blocks 6..28m along `rad` show open water/ocean rather than a small local rock/tree. */
    private boolean isHeadingIntoWideWater(ClientPlayerEntity player, double rad) {
        double dx = Math.cos(rad);
        double dz = Math.sin(rad);
        int by = player.getBlockY();
        int waterHits = 0;
        int[] dists = {6, 12, 20, 28};
        for (int dist : dists) {
            int bx = (int) Math.floor(player.getX() + dx * dist);
            int bz = (int) Math.floor(player.getZ() + dz * dist);
            for (int dy = 4; dy >= -8; dy--) {
                BlockState st = perception.getObserved(bx, by + dy, bz);
                if (st == null) continue;
                if (st.getFluidState().isIn(net.minecraft.registry.tag.FluidTags.WATER)) {
                    waterHits++;
                    break;
                }
                if (Perception.isSolidSupport(st)) break;
            }
        }
        return waterHits >= 2;
    }

    static double wrapAngleRad(double a) {
        while (a > Math.PI) a -= Math.PI * 2.0;
        while (a < -Math.PI) a += Math.PI * 2.0;
        return a;
    }

    /**
     * Pure heading-continuity scorer that NEVER rewards irrational 180-degree U-turns:
     * - When dodging a local obstacle (`preserveMacro=true`), keeps pulling forward along `macroRad`
     *   while penalizing only the narrow blocked cone around `currentRad` (smooth 45-65 deg sidestep).
     * - When switching macro direction (`avoidBlockedCone=true, preserveMacro=false`), prefers open
     *   +-90 deg flanks over 180-deg backtracking.
     */
    static double headingContinuityScore(double candidateRad, double currentRad, double macroRad,
                                         boolean hasMacro, boolean avoidBlockedCone, boolean preserveMacro) {
        double curDiff = Math.abs(wrapAngleRad(candidateRad - currentRad));
        if (avoidBlockedCone && preserveMacro && hasMacro) {
            double score = Math.cos(candidateRad - macroRad) * 20.0;
            if (curDiff < 0.60) {
                score -= 28.0; // sidestep around local tree/rock without abandoning macro heading!
            }
            return score;
        }
        if (avoidBlockedCone) {
            double forwardPenalty = Math.max(0.0, Math.cos(candidateRad - currentRad)) * 22.0;
            double backtrackPenalty = Math.max(0.0, -Math.cos(candidateRad - currentRad)) * 8.0;
            return -forwardPenalty - backtrackPenalty;
        }
        if (hasMacro) {
            return Math.cos(candidateRad - macroRad) * 24.0 + Math.cos(candidateRad - currentRad) * 4.0;
        }
        return Math.cos(candidateRad - currentRad) * 6.0;
    }

    private double pickBestDryHeading(ClientPlayerEntity player, ClientWorld world, double currentRad, boolean avoidCurrent) {
        return pickBestDryHeading(player, world, currentRad, avoidCurrent, false);
    }

    private double pickBestDryHeading(ClientPlayerEntity player, ClientWorld world, double currentRad,
                                      boolean avoidCurrent, boolean preserveMacro) {
        double bestRad = currentRad;
        double bestScore = Double.NEGATIVE_INFINITY;
        int by = player.getBlockY();
        Double lavaAudioRad = perception.recentLavaAudioBearing(lastTick);
        int[] farDists = {20, 28, 36, 44};
        for (int i = 0; i < 16; i++) {
            double rad = currentRad + (i * Math.PI * 2.0 / 16.0);
            double dx = Math.cos(rad);
            double dz = Math.sin(rad);
            double score = headingContinuityScore(
                rad, currentRad, surfaceMacroHeadingRad, surfaceMacroHeadingSet, avoidCurrent, preserveMacro);
            if (escapeHeading != null && lastTick - escapedAt < 100) {
                score += 60 * (dx * escapeHeading.x + dz * escapeHeading.z);
            } else score += survey.headingScore(player.getPos(), rad);

            // The bearing cannot override a blocked jump, an unrevealed drop or a hazard.
            int bx1 = (int) Math.floor(player.getX() + dx * 0.95);
            int bz1 = (int) Math.floor(player.getZ() + dz * 0.95);
            BlockState f = perception.getObserved(bx1, by, bz1);
            BlockState h = perception.getObserved(bx1, by + 1, bz1);
            if (!Perception.isPassable(h) || hasDangerousDropAhead(bx1, by, bz1)) continue;
            if (!Perception.isPassable(f) && (!Perception.isSolidSupport(f)
                    || !Perception.isPassable(perception.getObserved(bx1, by + 2, bz1)))) continue;
            if (avoidCurrent && survey.underway() && Math.abs(wrapAngleRad(rad - currentRad)) < 0.55) score -= 50;

            // Follow close terrain elevation progressively (2..14 blocks)
            int colY = by;
            boolean hitWaterClose = false;
            for (int dist = 2; dist <= 14; dist += 2) {
                int bx = (int) Math.floor(player.getX() + dx * dist);
                int bz = (int) Math.floor(player.getZ() + dz * dist);
                boolean foundSurface = false;
                for (int dy = 3; dy >= -4; dy--) {
                    BlockState st = perception.getObserved(bx, colY + dy, bz);
                    if (st == null) continue;
                    if (!st.getFluidState().isEmpty()) {
                        score -= 22.0; // strongly avoid ocean/rivers!
                        hitWaterClose = true;
                        foundSurface = true;
                        break;
                    }
                    if (Perception.isSolidSupport(st)) {
                        int surfY = colY + dy + 1;
                        if (st.getBlock() instanceof LeavesBlock) score -= 7;
                        int stepRise = surfY - colY;
                        if (stepRise >= 3) {
                            score -= 8.0; // sheer cliff
                        } else {
                            score += 4.5;
                            if (surfY > colY && by > 95) {
                                score -= (by > 125 ? 5 : 2.5) * Math.min(3, surfY - colY);
                            }
                        }
                        colY = surfY;
                        foundSurface = true;
                        break;
                    }
                }
                if (!foundSurface) {
                    score -= 3.0;
                }
            }

            // Long-range land-vs-ocean probe (20..44 blocks) using honest optical memory so we march across continents
            // and turn decisively away from wide oceans!
            for (int dist : farDists) {
                int bx = (int) Math.floor(player.getX() + dx * dist);
                int bz = (int) Math.floor(player.getZ() + dz * dist);
                boolean matched = false;
                for (int dy = 10; dy >= -10; dy--) {
                    BlockState st = perception.getObserved(bx, colY + dy, bz);
                    if (st == null) continue;
                    if (st.getFluidState().isIn(net.minecraft.registry.tag.FluidTags.WATER)) {
                        score -= 20.0;
                        matched = true;
                        break;
                    }
                    if (st.getFluidState().isIn(net.minecraft.registry.tag.FluidTags.LAVA)) {
                        score += 35.0; // spotted surface lava in that direction!
                        matched = true;
                        break;
                    }
                    if (Perception.isSolidSupport(st)) {
                        score += 6.0;
                        matched = true;
                        break;
                    }
                }
                if (!matched) {
                    score += 1.5; // open unseen horizon beats backtracking
                }
            }

            // Bias strongly toward directional vanilla lava audio cues ("Lava pops") when not blocked by water
            if (lavaAudioRad != null && !hitWaterClose) {
                score += Math.cos(rad - lavaAudioRad) * 32.0;
            }

            // Coarse 32x32 overland region novelty (prevents backtracking across already-traversed tracts
            // WITHOUT combing tiny 8x8 patches in a tight radius!)
            int[] regionDists = {28, 56};
            for (int nd : regionDists) {
                int sx = (int) Math.floor(player.getX() + dx * nd);
                int sz = (int) Math.floor(player.getZ() + dz * nd);
                int visits = exploredSurfaceRegions.getOrDefault(surfaceRegionKey(sx, sz), 0);
                score += visits <= 0 ? 10.0 : -14.0 * Math.min(5, visits);
            }
            if (score > bestScore) {
                bestScore = score;
                bestRad = rad;
            }
        }
        return bestRad;
    }

    /** True when player is in water or on a flooded OPEN-SURFACE shoreline (never triggers inside underground caves!). */
    private boolean isWetSurfaceSpot(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        // Inside a shaded cave/tunnel or below sea level, mining pathfinder handles nearby puddles directly —
        // NEVER divert underground branch-mining into surface "swimming toward land"!
        if (feet.getY() < 60 || world.getLightLevel(net.minecraft.world.LightType.SKY, feet) < 12) {
            return false;
        }
        if (player.isTouchingWater() || player.isSubmergedInWater()) return true;
        boolean onBeachSand = feet.getY() <= 65 && (world.getBlockState(feet.down()).isOf(Blocks.SAND)
            || world.getBlockState(feet.down()).isOf(Blocks.GRAVEL));
        int radius = onBeachSand ? 3 : 2;
        int threshold = onBeachSand ? 2 : 4;
        int wetNeighbors = 0;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                if (!world.getFluidState(feet.add(dx, 0, dz)).isEmpty()
                        || !world.getFluidState(feet.add(dx, -1, dz)).isEmpty()
                        || !world.getFluidState(feet.add(dx, -2, dz)).isEmpty()) {
                    wetNeighbors++;
                    if (wetNeighbors >= threshold) return true;
                }
            }
        }
        return false;
    }

    private double pickOpenWaterHeading(ClientPlayerEntity player, ClientWorld world, double currentRad) {
        double bestRad = currentRad + Math.PI * 0.75;
        double bestScore = Double.NEGATIVE_INFINITY;
        int by = player.getBlockY();
        for (int i = 0; i < 12; i++) {
            double rad = currentRad + (i * Math.PI * 2.0 / 12.0);
            double dx = Math.cos(rad);
            double dz = Math.sin(rad);
            // Strongly turn away from the jammed wall direction
            double score = -Math.cos(rad - currentRad) * 5.0;
            for (int dist = 1; dist <= 6; dist++) {
                int bx = (int) Math.floor(player.getX() + dx * dist);
                int bz = (int) Math.floor(player.getZ() + dz * dist);
                BlockState atWater = world.getBlockState(new BlockPos(bx, by, bz));
                BlockState above = world.getBlockState(new BlockPos(bx, by + 1, bz));
                if (!Perception.isPassable(above)) {
                    score -= 22.0; // vertical wall rising above water surface!
                    break;
                }
                if (Perception.isSolidSupport(atWater) && Perception.isPassable(above)
                        && Perception.isPassable(world.getBlockState(new BlockPos(bx, by + 2, bz)))) {
                    score += 16.0; // low 1-block walkable dry bank!
                    break;
                }
                if (atWater.getFluidState().isIn(net.minecraft.registry.tag.FluidTags.WATER)) {
                    score += 3.5; // open swimmable water channel
                }
            }
            if (score > bestScore) {
                bestScore = score;
                bestRad = rad;
            }
        }
        return bestRad;
    }

    private BlockPos findNearestDryShore(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int dx = -12; dx <= 12; dx++) {
            for (int dz = -12; dz <= 12; dz++) {
                // Only dy = 0..1! A player in water CANNOT jump onto a dy = +2 cliff ledge!
                for (int dy = 0; dy <= 1; dy++) {
                    BlockPos cand = feet.add(dx, dy, dz);
                    if (blacklistedTargets.contains(cand)) continue;
                    BlockState st = perception.getObserved(cand);
                    BlockState head = perception.getObserved(cand.up());
                    BlockState below = perception.getObserved(cand.down());
                    if (st != null && head != null && below != null
                            && Perception.isPassable(st) && st.getFluidState().isEmpty()
                            && Perception.isPassable(head) && head.getFluidState().isEmpty()
                            && Perception.isSolidSupport(below)) {
                        // Prefer genuine walkable shoreline over isolated 1-block rocks next to vertical cliffs!
                        int dryNeighbors = 0;
                        for (int[] d : dirs) {
                            for (int ndy = -1; ndy <= 1; ndy++) {
                                BlockPos n = cand.add(d[0], ndy, d[1]);
                                BlockState ns = perception.getObserved(n);
                                BlockState nh = perception.getObserved(n.up());
                                BlockState nb = perception.getObserved(n.down());
                                if (Perception.isPassable(ns) && ns.getFluidState().isEmpty()
                                        && Perception.isPassable(nh) && nh.getFluidState().isEmpty()
                                        && Perception.isSolidSupport(nb)) {
                                    dryNeighbors++;
                                    break;
                                }
                            }
                        }
                        double dSq = cand.getSquaredDistance(feet);
                        double score = dSq + (dryNeighbors == 0 ? 250.0 : -dryNeighbors * 18.0);
                        if (score < bestScore) {
                            bestScore = score;
                            best = cand;
                        }
                    }
                }
            }
        }
        return best;
    }

    private BlockPos findImmediateReachableLog(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        for (int dy = -2; dy <= 3; dy++) {
            for (int dx = -2; dx <= 2; dx++) {
                for (int dz = -2; dz <= 2; dz++) {
                    BlockPos p = feet.add(dx, dy, dz);
                    if (blacklistedTargets.contains(p) || behindRetreat(feet, p)) continue;
                    if (world.getBlockState(p).isIn(BlockTags.LOGS)
                            && player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(p)) <= Motor.REACH_SQ
                            && motor.findAimPoint(p) != null) {
                        return p;
                    }
                }
            }
        }
        return null;
    }

    /** Commit to a sighted landing until touchdown. Never probe or cut through an unseen roof. */
    private boolean descendFromTreeCanopy(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        Vec3d pos = player.getPos();
        if (canopyLastPos == null || pos.squaredDistanceTo(canopyLastPos) > 0.36) {
            canopyLastPos = pos;
            canopyStuckTicks = 0;
        } else {
            canopyStuckTicks++;
        }
        if (canopyExit != null && (feet.getSquaredDistance(canopyExit) > 7 * 7 || canopyStuckTicks >= 22
                || feet.equals(canopyExit) || !Perception.isSolidSupport(perception.getObserved(canopyExit.down())))) {
            if (canopyStuckTicks >= 22) {
                blockedCanopyFloor = canopyExit.down();
                blockedCanopyUntil = lastTick + 100;
                canopyStuckTicks = 0;
            }
            canopyExit = null;
            canopyRetryTick = lastTick + 12;
        }
        if (canopyExit == null && lastTick >= canopyRetryTick) {
            canopyExit = CanopyExit.choose(feet, exploreHeadingRad, player.getHealth(), p -> {
                if (lastTick < blockedCanopyUntil && p.equals(blockedCanopyFloor)) return CanopyExit.Cell.BLOCKED;
                BlockState state = perception.getObserved(p);
                if (state == null || !state.getFluidState().isEmpty() || Perception.isHazardBlock(state)) return CanopyExit.Cell.BLOCKED;
                if (state.getBlock() instanceof LeavesBlock || state.isIn(BlockTags.LOGS)) return CanopyExit.Cell.LEAF;
                if (Perception.isSolidSupport(state)) return CanopyExit.Cell.GROUND;
                return Perception.isPassable(state) ? CanopyExit.Cell.OPEN : CanopyExit.Cell.BLOCKED;
            });
            canopyRetryTick = lastTick + 4;
        }
        if (canopyExit != null) {
            canopySearchTicks = 0;
            motor.moveToward(Vec3d.ofBottomCenter(canopyExit), false, false, false, true);
            return true;
        }
        // Look over the lip to acquire an actual floor. On a continuous crown, move
        // to another supported vantage rather than drilling down or pillaring up.
        if (canopySearchTicks++ % 48 < 14) {
            float yaw = (float) Math.toDegrees(exploreHeadingRad) - 90;
            motor.lookAroundHumanized(yaw, 49, 42, 8, lastTick, Motor.LookMode.SCAN);
            return true;
        }
        return false;
    }

    private boolean ensureToolInHotbar(ClientPlayerEntity player, java.util.function.Predicate<ItemStack> pred) {
        for (int i = 0; i < 9; i++) {
            if (pred.test(player.getInventory().getStack(i))) return true;
        }
        // Check backpack slots 9..35
        for (int i = 9; i < 36; i++) {
            if (pred.test(player.getInventory().getStack(i))) {
                gui.startHotbarSwap(pred);
                return false;
            }
        }
        return false;
    }

    /**
     * Approach a workstation (furnace or crafting table) until BOTH within reach AND in unobstructed line-of-sight,
     * walking around corners or carving an obstructing corner rock if occluded, so opening NEVER stalls behind a wall!
     */
    private void approachAndInteractWorkstation(ClientPlayerEntity player, ClientWorld world, BlockPos pos,
                                                int currentTick, String walkLabel, String openLabel) {
        double eyeDistSq = player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(pos));
        boolean inReach = eyeDistSq <= Motor.REACH_SQ;
        boolean hasLos = inReach && motor.findAimPoint(pos) != null;

        if (hasLos && workstationOpenStuckTicks < 35) {
            workstationOpenStuckTicks++;
            motor.interactBlock(pos);
            statusText = openLabel;
            return;
        }

        // Either out of reach, occluded behind a corner block, or failed to open from current angle:
        // route right next to the workstation using mining-capable A* so we walk around corners cleanly!
        boolean closeOccluded = eyeDistSq <= 3.8 * 3.8;
        Pathfinder.Goal wsGoal = closeOccluded
            ? Pathfinder.Goal.near(pos, 1.45)
            : Pathfinder.Goal.interactReach(pos, 3.1);
        RouteExecutor.Status st = navigateToward(player, wsGoal,
            Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true), currentTick);

        if (workstationOpenStuckTicks >= 35 && hasLos && st == RouteExecutor.Status.COMPLETE) {
            workstationOpenStuckTicks = 0;
            motor.interactBlock(pos);
            statusText = openLabel;
            return;
        }

        // If already within reach & route couldn't move closer while line-of-sight is still blocked by a corner stone/dirt block,
        // clear that single safe obstructing corner block to restore direct view of the workstation!
        if (!hasLos && inReach && (st == RouteExecutor.Status.COMPLETE || st == RouteExecutor.Status.STUCK)) {
            BlockPos blocker = findSafeOccludingBlock(player, world, pos);
            if (blocker != null) {
                motor.mineBlock(blocker, true, false);
                statusText = "clearing corner to reach workstation";
                return;
            }
        }
        if (st == RouteExecutor.Status.COMPLETE) {
            workstationOpenStuckTicks = 0;
        }
        statusText = walkLabel;
    }

    /** Raycast from eye to target workstation center to find a single safe diggable corner block blocking sight. */
    private BlockPos findSafeOccludingBlock(ClientPlayerEntity player, ClientWorld world, BlockPos target) {
        return findSafeOccludingBlock(player, world, target, false);
    }

    private BlockPos findSafeOccludingBlock(ClientPlayerEntity player, ClientWorld world, BlockPos target, boolean allowBelowTarget) {
        Vec3d eye = player.getEyePos();
        Vec3d center = Vec3d.ofCenter(target);
        net.minecraft.util.hit.BlockHitResult hit = world.raycast(new net.minecraft.world.RaycastContext(
            eye, center, net.minecraft.world.RaycastContext.ShapeType.OUTLINE,
            net.minecraft.world.RaycastContext.FluidHandling.NONE, player));
        if (hit.getType() != net.minecraft.util.hit.HitResult.Type.BLOCK) return null;
        BlockPos hp = hit.getBlockPos();
        if (hp.equals(target) || (!allowBelowTarget && hp.equals(target.down()))) return null;
        if (eye.squaredDistanceTo(Vec3d.ofCenter(hp)) > Motor.REACH_SQ) return null;
        if (motor.findAimPoint(hp) == null) return null;
        BlockState st = world.getBlockState(hp);
        if (st.isAir() || !st.getFluidState().isEmpty()) return null;
        if (Perception.isUnbreakable(st) || Perception.isHazardBlock(st)) return null;
        if (st.isOf(Blocks.CRAFTING_TABLE) || st.isOf(Blocks.FURNACE) || st.isOf(Blocks.CHEST) || st.isOf(Blocks.OBSIDIAN)) {
            return null;
        }
        if (perception.isNearKnownLava(hp.getX(), hp.getY(), hp.getZ())) return null;
        if (perception.isNearKnownFluidAboveOrSide(hp.getX(), hp.getY(), hp.getZ())) return null;
        return hp;
    }

    /**
     * Handles the case where Goal.interactReach(target) returns COMPLETE (already inside reach radius)
     * yet motor.findAimPoint(target) is null because an adjacent corner block occludes line of sight.
     * Clears one safe occluding block or blacklists target so we never stall forever on an occluded target!
     * Returns true if still actively clearing occlusion, false if target was blacklisted & abandoned.
     */
    private boolean handleOccludedTargetComplete(ClientPlayerEntity player, ClientWorld world,
                                                 BlockPos target, boolean allowDigBlocker, String label) {
        if (lastOccludedTarget == null || !lastOccludedTarget.equals(target)) {
            lastOccludedTarget = target;
            occludedTargetTicks = 0;
        }
        if (allowDigBlocker) {
            BlockPos blocker = findSafeOccludingBlock(player, world, target, true);
            if (blocker != null) {
                boolean broken = motor.mineBlock(blocker, true, false);
                statusText = label;
                if (broken || motor.breakingProgress() > 0.01f) {
                    occludedTargetTicks = 0;
                    return true;
                }
            }
        }
        if (++occludedTargetTicks > 35) {
            blacklistedTargets.add(target);
            occludedTargetTicks = 0;
            lastOccludedTarget = null;
            route.clear();
            return false;
        }
        return true;
    }

    private static int remainingIronPickDurability(ClientPlayerEntity player) {
        int best = 0;
        var inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.getStack(i);
            if (st.isOf(Items.IRON_PICKAXE)) {
                best = Math.max(best, st.getMaxDamage() - st.getDamage());
            }
        }
        return best;
    }

    private BlockPos findNearbyWorkstation(ClientPlayerEntity player, ClientWorld world, Block block, double radius) {
        if (world == null) return null;
        Set<BlockPos> set = block == Blocks.CRAFTING_TABLE ? perception.observedTables() : perception.observedFurnaces();
        BlockPos best = null;
        double bestSq = radius * radius;
        BlockPos feet = player.getBlockPos();
        for (BlockPos pos : set) {
            if (camp.reservesFurnace(pos)) continue;
            if (!world.getBlockState(pos).isOf(block)) continue;
            double dSq = pos.getSquaredDistance(feet);
            if (dSq < bestSq) {
                bestSq = dSq;
                best = pos;
            }
        }
        return best;
    }

    /**
     * Productive opportunistic work while a furnace is actively cooking nearby:
     * mines nearby coal/iron ore, chops nearby logs if low on wood, or widens nearby stone within 10m of the furnace.
     * Returns true if productive work was executed this tick; false to fall back to waiting by the furnace.
     */
    private boolean doProductiveSmeltChore(ClientPlayerEntity player, ClientWorld world,
                                           BlockPos furnace, int currentTick, int remTicks) {
        // Validate existing chore target (must stay close to furnace and still be a valid mineable block)
        if (smeltChoreTarget != null) {
            BlockState st = perception.getObserved(smeltChoreTarget);
            if (st == null || st.isAir() || !st.getFluidState().isEmpty() || !safeMineSite(player, smeltChoreTarget)
                    || smeltChoreTarget.equals(furnace)
                    || smeltChoreTarget.equals(furnace.down())
                    || smeltChoreTarget.equals(placedTablePos)
                    || smeltChoreTarget.getSquaredDistance(furnace) > 10.5 * 10.5) {
                smeltChoreTarget = null;
                route.clear();
            }
        }

        if (smeltChoreTarget == null) {
            smeltChoreTarget = pickProductiveSmeltChoreTarget(player, world, furnace);
            if (smeltChoreTarget != null) {
                route.clear();
            }
        }
        if (smeltChoreTarget == null) return false;

        int remSec = Math.max(0, remTicks / 20);
        if (canAimAt(player, smeltChoreTarget)) {
            workMineFace(player, world, smeltChoreTarget, "mining nearby while smelting (" + remSec + "s)");
            return true;
        }

        Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.interactReach(smeltChoreTarget, 3.2), opts, currentTick);
        statusText = "gathering nearby while smelting (" + remSec + "s)";
        if (st == RouteExecutor.Status.COMPLETE) {
            clearMineOcclusion(player, world, smeltChoreTarget);
        } else if (st == RouteExecutor.Status.STUCK) {
            blacklistedTargets.add(smeltChoreTarget);
            smeltChoreTarget = null;
            route.clear();
        }
        return true;
    }

    private BlockPos pickProductiveSmeltChoreTarget(ClientPlayerEntity player, ClientWorld world, BlockPos furnace) {
        BlockPos feet = player.getBlockPos();
        int pickTier = bestPickaxeTier(player);

        // 1. Nearby visible/revealed iron ore (if stone+ pickaxe) or coal ore (if wooden+ pickaxe) within 9.5m of furnace
        if (pickTier >= 2) {
            BlockPos bestIron = pickBestNearbyOreForSmeltChore(player, furnace, Perception.OreKind.IRON);
            if (bestIron != null) return bestIron;
        }
        if (pickTier >= 1 && GuiHands.countItem(player, Items.COAL) < 12) {
            BlockPos bestCoal = pickBestNearbyOreForSmeltChore(player, furnace, Perception.OreKind.COAL);
            if (bestCoal != null) return bestCoal;
        }
        // 2. Nearby visible logs if carrying fewer than 6 logs
        if (GuiHands.countLogs(player) < 6) {
            BlockPos log = perception.nearestObserved(perception.observedLogs(), furnace, 9.5, blacklistedTargets);
            if (log != null && Math.abs(log.getY() - feet.getY()) <= 3 && safeMineSite(player, log)) {
                return log;
            }
        }
        // 3. Nearby exposed stone ONLY if genuinely low on cobblestone (< 20): natural furnace waits need no pointless rock chewing!
        return pickTier >= 1 && GuiHands.countStone(player) < 20
            ? findBestStoneTarget(player, world, furnace, false) : null;
    }

    private BlockPos pickBestNearbyOreForSmeltChore(ClientPlayerEntity player, BlockPos furnace, Perception.OreKind kind) {
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (BlockPos pos : perception.nearestOreTargets(kind, player.getBlockPos(), 8, blacklistedTargets)) {
            if (pos.getSquaredDistance(furnace) > 9.5 * 9.5 || !safeMineSite(player, pos)) continue;
            double score = mineScore(player, pos, false);
            if (score < bestScore) {
                bestScore = score;
                best = pos;
            }
        }
        return best;
    }

    private BlockPos findPlacementSpotNearPlayer(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        BlockPos bestSpot = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        int[] dyOrder = {0, -1, 1};
        for (int r = 1; r <= 2; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    for (int dy : dyOrder) {
                        BlockPos cand = feet.add(dx, dy, dz);
                        BlockState st = world.getBlockState(cand);
                        if (!st.isAir() && !st.isReplaceable()) continue;
                        if (!st.getFluidState().isEmpty()) continue;
                        boolean solidFloor = Perception.isSolidSupport(world.getBlockState(cand.down()));
                        if (!solidFloor && dy < 0) continue;
                        if (motor.findPlacementHit(cand) == null) continue;
                        double score = scoreWorkstationPlacement(player, world, cand, solidFloor);
                        if (score > bestScore) {
                            bestScore = score;
                            bestSpot = cand;
                        }
                    }
                }
            }
        }
        return bestSpot;
    }

    private double scoreWorkstationPlacement(ClientPlayerEntity player, ClientWorld world, BlockPos cand, boolean hasSolidFloor) {
        double score = hasSolidFloor ? 12.0 : 0.0;
        BlockPos feet = player.getBlockPos();
        int dy = cand.getY() - feet.getY();
        if (dy == 0) score += 3.0;
        else if (dy == -1) score += 1.0;
        else score -= 1.0;
        score -= Math.sqrt(cand.getSquaredDistance(feet)) * 0.8;

        // Avoid plugging a narrow 1-wide corridor/mined doorway when an open wall-side cell exists!
        boolean nsOpen = Perception.isPassable(world.getBlockState(cand.north())) && Perception.isPassable(world.getBlockState(cand.south()));
        boolean ewOpen = Perception.isPassable(world.getBlockState(cand.east())) && Perception.isPassable(world.getBlockState(cand.west()));
        boolean nsWall = !Perception.isPassable(world.getBlockState(cand.north())) && !Perception.isPassable(world.getBlockState(cand.south()));
        boolean ewWall = !Perception.isPassable(world.getBlockState(cand.east())) && !Perception.isPassable(world.getBlockState(cand.west()));
        if ((nsOpen && ewWall) || (ewOpen && nsWall)) {
            score -= 14.0;
        } else {
            int passableSides = 0;
            if (Perception.isPassable(world.getBlockState(cand.north()))) passableSides++;
            if (Perception.isPassable(world.getBlockState(cand.south()))) passableSides++;
            if (Perception.isPassable(world.getBlockState(cand.east()))) passableSides++;
            if (Perception.isPassable(world.getBlockState(cand.west()))) passableSides++;
            if (passableSides >= 2) score += 2.5;
        }

        // Strongly avoid placing a workstation on top of or directly in front of uncollected item drops!
        Vec3d candCenter = Vec3d.ofCenter(cand);
        Vec3d pPos = player.getPos();
        for (ItemEntity drop : perception.visibleDrops()) {
            if (ignoredDrops.contains(drop.getId())) continue;
            double dropDistSq = drop.getPos().squaredDistanceTo(candCenter);
            if (dropDistSq <= 1.6 * 1.6) {
                score -= 45.0;
            } else if (dropDistSq <= 3.2 * 3.2) {
                Vec3d toDrop = drop.getPos().subtract(pPos);
                Vec3d toCand = candCenter.subtract(pPos);
                if (toDrop.x * toCand.x + toDrop.z * toCand.z > 0.25 && toCand.horizontalLengthSquared() < toDrop.horizontalLengthSquared()) {
                    score -= 35.0;
                } else {
                    score -= 12.0;
                }
            }
        }
        return score;
    }

    /** When in a tight 1x2 tunnel with no free placement cell, carve a 1-block wall alcove for our workstation! */
    private boolean clearAlcoveForWorkstation(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos column = feet.offset(side);
            for (int dy = 1; dy >= 0; dy--) {
                BlockPos wall = column.up(dy);
                if (!isSafePassageBlocker(player, world, wall)) continue;
                double score = wall.equals(miningFace.target()) ? Double.NEGATIVE_INFINITY : mineScore(player, wall, false);
                if (score < bestScore) {
                    best = wall;
                    bestScore = score;
                }
            }
        }
        if (best == null) return false;
        workMineFace(player, world, best, "clearing workstation alcove");
        return true;
    }

    private static boolean isHighValueDrop(Item it) {
        return it == Items.DIAMOND || it == Items.RAW_IRON || it == Items.RAW_GOLD || it == Items.IRON_INGOT
            || it == Items.COAL || it == Items.FLINT
            || it == Items.CRAFTING_TABLE || it == Items.FURNACE;
    }

    private ItemEntity findNearbyValuableDrop(ClientPlayerEntity player, double radius) {
        double rSq = radius * radius;
        ItemEntity best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        boolean wantStone = (active != null && active.kind() == TaskKind.MINE_STONE)
            || (active != null && active.kind() == TaskKind.GATHER_BLOCK && isStoneRequest(active.target()))
            || (active != null && active.kind() == TaskKind.SMELT && GuiHands.countStone(player) < 32)
            || GuiHands.countStone(player) < 14;
        boolean wantGravel = active != null && active.kind() == TaskKind.GATHER_FLINT;
        for (ItemEntity item : perception.visibleDrops()) {
            if (ignoredDrops.contains(item.getId())) continue;
            double dSq = item.squaredDistanceTo(player);
            if (dSq > rSq) continue;
            // Don't chase drops perched high up in tree canopies, deep pits, or sitting inside hazard blocks (berry bushes/cacti/lava)!
            double dy = item.getY() - player.getY();
            if (dy > 1.5 || dy < -2.4) continue;
            BlockPos dropPos = item.getBlockPos();
            if (client.world != null
                    && (Perception.isHazardBlock(client.world.getBlockState(dropPos))
                        || Perception.isHazardBlock(client.world.getBlockState(dropPos.down())))) {
                continue;
            }
            Item it = item.getStack().getItem();
            boolean requested = active != null && active.kind() == TaskKind.GATHER_BLOCK
                && Registries.ITEM.getId(it).getPath().equals(VanillaRecipeCatalog.stripNamespace(active.target()));
            if (!requested && InventoryTriage.isJunkItem(it)) continue;
            boolean high = isHighValueDrop(it);
            boolean valuable = high || requested
                || item.getStack().isIn(ItemTags.LOGS)
                || item.getStack().isIn(ItemTags.WOOL) || item.getStack().isIn(ItemTags.BEDS)
                || Motor.foodScore(item.getStack(), true) > 0
                || (wantGravel && it == Items.GRAVEL)
                || (wantStone && (it == Items.COBBLESTONE || it == Items.COBBLED_DEEPSLATE));
            if (!valuable) continue;
            double score = dSq - (high ? 100.0 : 0.0);
            if (score < bestScore) {
                bestScore = score;
                best = item;
            }
        }
        return best;
    }

    private void traceHeadingChange(String reason, double oldRad, double newRad, boolean preserveMacro) {
        if (tracer == null) return;
        double diffDeg = Math.abs(Math.toDegrees(wrapAngleRad(newRad - oldRad)));
        if (diffDeg < 12.0 && !"init".equals(reason)) return;
        tracer.event("heading_change",
            "reason", reason,
            "oldDeg", Math.round(Math.toDegrees(wrapAngleRad(oldRad))),
            "newDeg", Math.round(Math.toDegrees(wrapAngleRad(newRad))),
            "macroDeg", Math.round(Math.toDegrees(wrapAngleRad(surfaceMacroHeadingRad))));
    }

    private void finishActive(String outcome, String detail, int tick) {
        if (active != null) {
            if (tracer != null) {
                tracer.event("task_finish",
                    "kind", active.kind().name().toLowerCase(),
                    "target", active.target(),
                    "outcome", outcome,
                    "detail", detail);
            }
            if ("failed".equals(outcome) && "local".equals(active.source())) {
                localTaskFailureCooldownUntil.put(
                    localCooldownKey(active.kind(), active.target()),
                    tick + LOCAL_TASK_FAILURE_COOLDOWN_TICKS);
            }
            recentReceipts.addLast(new TaskReceipt(active.id(), active.kind().name().toLowerCase(),
                active.target(), outcome, detail, tick));
            while (recentReceipts.size() > 8) recentReceipts.removeFirst();
        }
        active = null;
        activeTargetBlock = null;
        endMiningTask();
        smeltCraftingFuelPlanks = false;
        useItemAttemptTicks = 0;
        smeltDryRetryTicks = 0;
        consecutivePlanFailures = 0;
        exploreFallbackUntilTick = 0;
        route.clear();
    }

    /** Pure helper: dig_down must immediately yield to explore_cave when breaking into any real natural cave/ravine. */
    static boolean shouldBreakIntoOpenCaveFromDigDown(boolean hasUnvisitedGlow, boolean hasNearLava,
                                                      int openFrontiers, boolean canBreakIntoCave,
                                                      boolean closeUnexploredRavine) {
        if (hasUnvisitedGlow) return true;
        if (hasNearLava && openFrontiers >= 4) return true;
        if (canBreakIntoCave && (openFrontiers >= 8 || closeUnexploredRavine)) return true;
        return false;
    }

    /**
     * Inside open natural caves, prefer a 100% walkable natural path (stepping down ledges without breaking stone!)
     * and ONLY fall back to terrain-mining A* when no walkable path exists!
     */
    private RouteExecutor.Status navigateWalkFirstInOpenCave(ClientPlayerEntity player, Pathfinder.Goal goal, int currentTick) {
        if (!route.hasPlan() && replanCooldown <= 0) {
            Pathfinder.Options walkOpts = Pathfinder.Options.surface(scaffoldCount(player), player.getHealth() > 10f);
            Pathfinder.Plan walkPlan = pathfinder.search(perception, player, player.getBlockPos(), goal, walkOpts);
            if (!walkPlan.isEmpty() && walkPlan.complete()) {
                replanCooldown = 6;
                consecutivePlanFailures = 0;
                route.setPlan(walkPlan);
            }
        }
        Pathfinder.Options mineOpts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
        return navigateToward(player, goal, mineOpts, currentTick);
    }

    /** Pure helper: prevent 1-tick headingBad ping-pong in tight terrain while reacting immediately to wide water. */
    static boolean shouldFlipForHeadingBad(int currentTick, int lastFlipTick, boolean wideWaterAhead) {
        if (wideWaterAhead) return true;
        return currentTick - lastFlipTick >= 12;
    }

    /** Begin a brief turn (~165 deg behind travel yaw, pitched slightly up) before dropping clutter stacks. */
    private void startTurnAwayDrop(ClientPlayerEntity player, List<Integer> drops) {
        pendingDropSlots = new ArrayList<>(drops);
        pendingDropAimYaw = net.minecraft.util.math.MathHelper.wrapDegrees(player.getYaw() + 165.0f);
        pendingDropAimTicks = 0;
        motor.lookAtAngles(pendingDropAimYaw, -16.0f, Motor.LookMode.NORMAL);
    }

    /** Find an adjacent dry step-up or open dry cell when escaping a flooded underground aquifer pocket. */
    private static BlockPos findAdjacentDryStepOut(ClientWorld world, BlockPos feet) {
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int dy = 0; dy <= 1; dy++) {
            for (int[] d : dirs) {
                BlockPos cand = feet.add(d[0], dy, d[1]);
                BlockState f = world.getBlockState(cand);
                BlockState h = world.getBlockState(cand.up());
                BlockState below = world.getBlockState(cand.down());
                if (f.getFluidState().isEmpty() && h.getFluidState().isEmpty()
                        && Perception.isPassable(f) && Perception.isPassable(h)
                        && Perception.isSolidSupport(below)) {
                    return cand;
                }
            }
        }
        return null;
    }

    private static int sticksPerExec(GuiHands.RecipeId r) {
        if (r == null || r == GuiHands.RecipeId.STICK || r == GuiHands.RecipeId.PLANKS) return 0;
        int need = 0;
        for (String row : r.rows) for (char c : row.toCharArray()) if (c == 's') need++;
        return need;
    }

    private void blacklistNearbyObserved(Set<BlockPos> observed, BlockPos center, int rXZ, int rY) {
        if (center == null) return;
        blacklistedTargets.add(center);
        if (observed == null || observed.isEmpty()) return;
        for (BlockPos pos : observed) {
            if (Math.abs(pos.getX() - center.getX()) <= rXZ
                    && Math.abs(pos.getZ() - center.getZ()) <= rXZ
                    && Math.abs(pos.getY() - center.getY()) <= rY) {
                blacklistedTargets.add(pos);
            }
        }
    }

    static int bestPickaxeTier(ClientPlayerEntity player) {
        int best = 0;
        var inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            best = Math.max(best, pickaxeTier(inv.getStack(i).getItem()));
        }
        return best;
    }

    static boolean hasAnyPickaxe(ClientPlayerEntity player) { return bestPickaxeTier(player) > 0; }

    static boolean hasShovel(ClientPlayerEntity player) {
        if (player == null) return false;
        var inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            if (inv.getStack(i).getItem() instanceof net.minecraft.item.ShovelItem) return true;
        }
        return false;
    }

    static boolean hasAxe(ClientPlayerEntity player) {
        if (player == null) return false;
        var inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            if (inv.getStack(i).getItem() instanceof net.minecraft.item.AxeItem) return true;
        }
        return false;
    }

    static int pickaxeTier(Item item) {
        if (item == Items.NETHERITE_PICKAXE) return 5;
        if (item == Items.DIAMOND_PICKAXE) return 4;
        if (item == Items.IRON_PICKAXE) return 3;
        if (item == Items.STONE_PICKAXE) return 2;
        if (item == Items.WOODEN_PICKAXE || item == Items.GOLDEN_PICKAXE) return 1;
        return 0;
    }

    static int scaffoldCount(ClientPlayerEntity player) {
        if (player == null) return 0;
        // Count ONLY hotbar slots (0..8) matching Motor.isScaffoldItem so Pathfinder never plans PILLAR/BRIDGE
        // when Motor.findHotbarScaffold() would return -1 and spin in an INVALIDATED replan loop!
        int total = 0;
        for (int i = 0; i < 9; i++) {
            ItemStack st = player.getInventory().getStack(i);
            if (!st.isEmpty() && Motor.isScaffoldItem(st.getItem())) {
                total += st.getCount();
            }
        }
        return total;
    }

    private static boolean isStoneBlock(BlockState st) {
        Block b = st.getBlock();
        return b == Blocks.STONE || b == Blocks.COBBLESTONE || b == Blocks.DEEPSLATE || b == Blocks.COBBLED_DEEPSLATE;
    }

    private static boolean matchesOreBlock(BlockState st, Perception.OreKind kind) {
        Block b = st.getBlock();
        return switch (kind) {
            case COAL -> b == Blocks.COAL_ORE || b == Blocks.DEEPSLATE_COAL_ORE;
            case IRON -> b == Blocks.IRON_ORE || b == Blocks.DEEPSLATE_IRON_ORE;
            case DIAMOND -> b == Blocks.DIAMOND_ORE || b == Blocks.DEEPSLATE_DIAMOND_ORE;
        };
    }

    private static Perception.OreKind parseOreKind(String name) {
        if (name == null) return Perception.OreKind.IRON;
        return switch (name.toLowerCase()) {
            case "coal", "coal_ore" -> Perception.OreKind.COAL;
            case "diamond", "diamond_ore" -> Perception.OreKind.DIAMOND;
            default -> Perception.OreKind.IRON;
        };
    }

    static GuiHands.RecipeId parseRecipe(String name) {
        if (name == null) return null;
        String clean = name.toLowerCase().replace("minecraft:", "").trim();
        for (GuiHands.RecipeId r : GuiHands.RecipeId.values()) {
            if (r.name().equalsIgnoreCase(clean)) return r;
        }
        if (clean.endsWith("_planks")) return GuiHands.RecipeId.PLANKS;
        if (clean.endsWith("_boat")) return GuiHands.RecipeId.BOAT;
        return null;
    }

    private static boolean needsPlanksFor(GuiHands.RecipeId r, ClientPlayerEntity p) {
        if (r == GuiHands.RecipeId.PLANKS) return false;
        int need = 0;
        for (String row : r.rows) for (char c : row.toCharArray()) if (c == 'p') need++;
        return need > 0 && GuiHands.countPlanks(p) < need;
    }

    private static boolean needsSticksFor(GuiHands.RecipeId r, ClientPlayerEntity p) {
        if (r == GuiHands.RecipeId.STICK || r == GuiHands.RecipeId.PLANKS) return false;
        int need = 0;
        for (String row : r.rows) for (char c : row.toCharArray()) if (c == 's') need++;
        return need > 0 && GuiHands.countItem(p, Items.STICK) < need;
    }

    static boolean isMeatSmeltTarget(String target) {
        if (target == null) return false;
        String clean = target.toLowerCase().replace("minecraft:", "").trim();
        return clean.equals("raw_meat") || clean.equals("meat") || clean.equals("food")
            || clean.contains("beef") || clean.contains("pork") || clean.contains("mutton")
            || clean.contains("chicken") || clean.contains("rabbit");
    }

    private static Item resolveSmeltInput(String target, ClientPlayerEntity p) {
        if (isMeatSmeltTarget(target)) {
            String clean = target.toLowerCase().replace("minecraft:", "").trim();
            if (clean.contains("beef") && GuiHands.countItem(p, Items.BEEF) > 0) return Items.BEEF;
            if (clean.contains("pork") && GuiHands.countItem(p, Items.PORKCHOP) > 0) return Items.PORKCHOP;
            if (clean.contains("mutton") && GuiHands.countItem(p, Items.MUTTON) > 0) return Items.MUTTON;
            if (clean.contains("chicken") && GuiHands.countItem(p, Items.CHICKEN) > 0) return Items.CHICKEN;
            if (clean.contains("rabbit") && GuiHands.countItem(p, Items.RABBIT) > 0) return Items.RABBIT;
            return findBestRawMeat(p);
        }
        // Dynamic vanilla smelting lookup for ANY smeltable item (raw_iron, raw_gold, sand->glass, log->charcoal, ancient_debris, etc.)!
        Map<String, Integer> inv = GuiHands.inventoryCounts(p);
        VanillaRecipeCatalog.SmeltingRecipe sr = VanillaRecipeCatalog.get().findSmeltingRecipe(target, inv);
        if (sr != null) {
            String pickedId = sr.pickInputFrom(inv);
            if (pickedId != null) {
                Item item = Registries.ITEM.get(Identifier.ofVanilla(pickedId));
                if (item != Items.AIR) return item;
            }
        }
        return Items.RAW_IRON;
    }

    private static Item resolveSmeltOutput(Item input) {
        if (input == null) return null;
        if (input == Items.RAW_IRON) return Items.IRON_INGOT;
        Item meat = cookedOf(input);
        if (meat != null) return meat;
        String inId = Registries.ITEM.getId(input).getPath();
        String outId = VanillaRecipeCatalog.get().smeltOutputFor(inId);
        if (outId != null) {
            Item out = Registries.ITEM.get(Identifier.ofVanilla(outId));
            if (out != Items.AIR) return out;
        }
        return null;
    }

    private static Item findBestRawMeat(ClientPlayerEntity p) {
        Item[] raw = {Items.BEEF, Items.PORKCHOP, Items.MUTTON, Items.CHICKEN, Items.RABBIT};
        for (Item item : raw) if (GuiHands.countItem(p, item) > 0) return item;
        return null;
    }

    private static int countRawMeat(ClientPlayerEntity p) {
        return GuiHands.countItem(p, Items.BEEF) + GuiHands.countItem(p, Items.PORKCHOP)
            + GuiHands.countItem(p, Items.MUTTON) + GuiHands.countItem(p, Items.CHICKEN)
            + GuiHands.countItem(p, Items.RABBIT);
    }

    private static int countCookedMeat(ClientPlayerEntity p) {
        return GuiHands.countItem(p, Items.COOKED_BEEF) + GuiHands.countItem(p, Items.COOKED_PORKCHOP)
            + GuiHands.countItem(p, Items.COOKED_MUTTON) + GuiHands.countItem(p, Items.COOKED_CHICKEN)
            + GuiHands.countItem(p, Items.COOKED_RABBIT);
    }

    private static Item cookedOf(Item raw) {
        if (raw == Items.BEEF) return Items.COOKED_BEEF;
        if (raw == Items.PORKCHOP) return Items.COOKED_PORKCHOP;
        if (raw == Items.MUTTON) return Items.COOKED_MUTTON;
        if (raw == Items.CHICKEN) return Items.COOKED_CHICKEN;
        if (raw == Items.RABBIT) return Items.COOKED_RABBIT;
        return null;
    }
}
