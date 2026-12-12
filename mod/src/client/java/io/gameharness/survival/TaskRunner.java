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

/** Local execution of queued model work and its immediate physical prerequisites. */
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
    private final TaskPolicy.History workHistory = new TaskPolicy.History();
    private final Set<BlockPos> blacklistedTargets = new HashSet<>();
    private final Set<Integer> ignoredDrops = new HashSet<>();
    private final java.util.Map<Integer, Integer> dropChaseCounts = new java.util.HashMap<>();

    private Task active;
    private boolean yieldAfterCut;
    private boolean shelterRequested;
    private int pursuitId = -1;
    private BlockPos pursuitGoal;
    private int pickupRouteId = -1;
    private final ProgressMonitor.TravelWatch travelWatch = new ProgressMonitor.TravelWatch();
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
    private int smeltWaitTick = -1;
    private int smeltOpenTick = -1;
    private int smeltPlacementTick = -1;
    private int smeltFurnacesBefore;
    private boolean smeltOwnsFurnace;
    private boolean smeltRecovery;
    private boolean smeltFuelFailed;
    private FurnaceBatch.Output smeltOutput = new FurnaceBatch.Output();
    private record SmeltClaim(String target, int count, Item input, Item output, boolean placed) {}
    private final Map<BlockPos, SmeltClaim> unfinishedSmelts = new HashMap<>();
    private int smeltRetryTick;
    private boolean smeltLoaded;
    private boolean smeltCollecting;
    private Item smeltInputItem;
    private Item smeltOutputItem;
    private BlockPos smeltChoreTarget;
    private boolean recoveringWorkstation;
    private BlockPos workstationToRecover;
    private int workstationRecoverTicks;
    private Item workstationItem;
    private int workstationBefore;
    private PickupClaim workstationClaim, flintClaim;
    private int lastGravelCut = -100;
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
    private ShoreExit shoreExit = new ShoreExit();
    private BoatCrossing crossing = new BoatCrossing();
    private Task crossingRequest;
    private int exitCaveTicks;
    private double exploreHeadingRad = 0.7;
    private Vec3d escapeHeading;
    private int escapedAt;
    private double surfaceMacroHeadingRad = 0.7;
    private boolean surfaceMacroHeadingSet;
    private SurfaceSurvey survey = new SurfaceSurvey();
    private final SurfaceCourse course = new SurfaceCourse();
    private final TerrainPassage passage = new TerrainPassage();
    private Pathfinder.Plan passagePlan;
    private BlockPos rimProbe;
    private boolean rimAbove;
    private int nextRimProbe, nextPassageTick, nextBlockSwap;
    private final TravelProgress travelProgress = new TravelProgress();
    private HuntPursuit hunt = new HuntPursuit();
    private final FoodRecovery foodRecovery = new FoodRecovery();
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
    private final OreRecovery oreRecovery = new OreRecovery();
    private BlockPos oreStep;
    private Task oreAttempt;
    private int oreBeforeAttempt;
    private int oreBeforeCut;
    private final TreeApproach treeApproach = new TreeApproach();
    private Vec3d canopyLastPos;
    private int canopyStuckTicks;
    private int dropChaseEntityId = -1;
    private int dropChaseTicks;
    private Item collectingItem;
    private int collectingBefore;
    private boolean clearedThisTask;
    private int rockBrokenCount;
    private int soilBlocksBroken;
    private int lastAutoTriageTick = -240;
    private int lastAutoTorchTick = -300;
    private boolean autoTorchSessionActive;
    private List<InventoryTriage.Discard> pendingDropSlots;
    private float pendingDropAimYaw;
    private int pendingDropAimTicks;
    private int useItemAttemptTicks;
    private ItemUse pendingUse;
    private BlockPos pouredWater;
    private BlockPos openedFurnace;
    private Item furnacePickup;
    private int smeltDryRetryTicks;
    private int lastHeadingBadFlipTick = -100;
    private int headingBadFlipStreak;
    private final Set<BlockPos> lootedContainers = new HashSet<>();
    private int waterFillAimStableTicks;
    private final WaterSearch waterSearch = new WaterSearch();
    private int waterFillCooldownTicks;
    private int waterFillStuckTicks;
    private BlockPos placedGravelPos;
    private final MiningFace.Pursuit minePursuit = new MiningFace.Pursuit();
    private int lavaSurveyTicks;
    private BlockPos lavaSurveyTarget;
    private int lavaSurveyTargetTicks;
    private final List<BlockPos> visitedLavaRimSpots = new ArrayList<>();
    private int climbTicksSpent;
    private int lastTick;
    private int portalRetryAfterTick;
    private int safeDescentCooldownUntilTick;
    private final Map<String, Integer> localTaskFailureCooldownUntil = new HashMap<>();
    private static final int LOCAL_TASK_FAILURE_COOLDOWN_TICKS = 200;
    private static final int PORTAL_RETRY_COOLDOWN_TICKS = 1200;
    private static final int MIN_PORTAL_LAVA_SOURCES = 10;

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
        pathfinder.setRouteMemory(route.memory());
        route.setFloodResponse(reflexes.flood);
        reflexes.flood.setPortal(portal);
    }

    void resetForLife() {
        route.memory().reset();
        yieldAfterCut = false;
        pickupRouteId = pursuitId = -1;
        pursuitGoal = null;
        queue.clear();
        active = null;
        activeTargetBlock = null;
        resetMiningFace();
        camp.onRespawn();
        nextEquipTick = 0;
        escapeHeading = null;
        equippingArmor = false;
        placedTablePos = null;
        resetSmelt();
        unfinishedSmelts.clear();
        smeltRetryTick = 0;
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
        gui.discarded.clear();
        dropChaseCounts.clear();
        autoTorchSessionActive = false;
        pendingDropSlots = null;
        pendingDropAimTicks = 0;
        useItemAttemptTicks = 0;
        pendingUse = null;
        pouredWater = openedFurnace = null;
        furnacePickup = null;
        lastHeadingBadFlipTick = -100;
        headingBadFlipStreak = 0;
        resetSurfaceWork();
        resetDropCollection();
        noMineProgressTicks = 0;
        waterFillAimStableTicks = 0;
        waterFillCooldownTicks = 0;
        waterFillStuckTicks = 0;
        waterSearch.reset();
        placedGravelPos = null;
        lavaSurveyTicks = 0;
        lavaSurveyTarget = null;
        lavaSurveyTargetTicks = 0;
        visitedLavaRimSpots.clear();
        climbTicksSpent = 0;
        travelProgress.reset();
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
        treeApproach.clear();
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

    boolean confirmedSmeltWait(int tick) { return smeltWaitTick == tick && smeltCooking(tick); }

    private boolean smeltCooking(int tick) { return smeltLoaded && tick < smeltReadyTick; }

    private boolean smeltCommitted() {
        return active != null && active.kind() == TaskKind.SMELT && placedFurnacePos != null
            && (smeltPlacementTick >= 0 || smeltOwnsFurnace || unfinishedSmelts.containsKey(placedFurnacePos));
    }

    private void resetSmelt() {
        placedFurnacePos = null;
        smeltLoaded = smeltCollecting = smeltOwnsFurnace = smeltRecovery = smeltFuelFailed = false;
        smeltReadyTick = smeltWaitTick = smeltOpenTick = smeltPlacementTick = -1;
        smeltOutput = new FurnaceBatch.Output();
        smeltChoreTarget = null;
        smeltInputItem = smeltOutputItem = null;
        smeltDryRetryTicks = 0;
    }

    // Keep ownership, never a timer, across an interruption. Only a fresh look at this
    // exact furnace can resume a paid batch. Don't chase a distant site during a retreat.
    private Task recoverSmeltTask(ClientPlayerEntity player, int tick) {
        if (unfinishedSmelts.isEmpty() || tick < smeltRetryTick || !perception.visibleHostiles().isEmpty()) return null;
        for (var entry : unfinishedSmelts.entrySet()) {
            if (player.getBlockPos().getSquaredDistance(entry.getKey()) > 16 * 16) continue;
            SmeltClaim claim = entry.getValue();
            placedFurnacePos = entry.getKey();
            smeltOwnsFurnace = claim.placed();
            smeltInputItem = claim.input();
            smeltOutputItem = claim.output();
            smeltRecovery = true;
            return localTask(TaskKind.SMELT, claim.target(), claim.count(), placedFurnacePos);
        }
        return null;
    }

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
    void applyModelPlan(List<Task> tasks, boolean replaceQueue, Boolean safeMode, SafeDescent.Method descentMethod,
                        int basisTick, int currentTick) {
        this.modelControlled = true;
        if (safeMode != null) this.safeExcavationMode = safeMode;
        if (descent != null && descentMethod != null) {
            descent.setPreferredMethod(descentMethod);
        }
        if (tasks == null || tasks.isEmpty()) return;
        int startIndex = workHistory.firstPending(tasks, basisTick);
        if (startIndex == tasks.size()) return;
        if (replaceQueue) {
            yieldAfterCut = false;
            queue.clear();
            // Interrupt active task cleanly when strategist explicitly replaces the queue
            // (never abort mid-GUI click, loaded furnace, or mid-air/mid-descent maneuver!)
            boolean descentBusy = descent != null && descent.isActivelyDescending();
            boolean portalBusy = portal != null && portal.isCommitted();
            if (active != null) {
                Task firstNew = tasks.get(startIndex);
                Task secondNew = startIndex + 1 < tasks.size() ? tasks.get(startIndex + 1) : null;
                boolean recoveryOrder = FoodRecovery.alternative(firstNew, secondNew);
                boolean sameActive = TaskPolicy.sameWork(active, firstNew);
                double targetDistSq = (activeTargetBlock != null && client.player != null)
                    ? client.player.getBlockPos().getSquaredDistance(activeTargetBlock)
                    : Double.POSITIVE_INFINITY;
                float playerHp = client.player != null ? client.player.getHealth() : 20.0f;
                boolean preserveLockedResource = shouldPreserveLockedResourceTask(
                    active.kind(), activeTargetBlock != null, firstNew.kind(), playerHp, targetDistSq);
                if (TaskPolicy.lavaSurvey(active) && TaskPolicy.lavaSurvey(firstNew) && client.player != null) {
                    if (!sameActive) {
                        active = firstNew;
                        survey.request(active.count(), client.player.getPos(), active.pos());
                        exploreHeadingRad = surfaceMacroHeadingRad = course.bearingOr(survey.bearing());
                        if (passage.target() == null && !route.isMidPillar()) route.clear();
                    }
                    startIndex++;
                } else if (sameActive) {
                    startIndex++;
                } else if (camp.committed() || route.isMidPillar() || crossing.active() || course.swimming()
                        || passage.target() != null || !recoveryOrder && (foodRecoveryCommitted()
                            || committedOreWork() || preserveLockedResource || preserveSurfaceWork(firstNew, currentTick))) {
                    // Finish the physical action before changing goals; a meal can interrupt resource work.
                    if (tracer != null) {
                        tracer.event("plan_preserved_active",
                            "active", active.kind().name().toLowerCase(),
                            "incoming", firstNew.kind().name().toLowerCase());
                    }
                } else if (!gui.isBusy() && !smeltCommitted() && !descentBusy && !portalBusy
                        && pendingUse == null && furnacePickup == null) {
                    if (miningFace.working(currentTick)) yieldAfterCut = true;
                    else finishActive("replaced", "superseded by model plan", currentTick);
                }
            }
        }
        for (int i = startIndex; i < tasks.size(); i++) {
            TaskPolicy.append(queue, active, tasks.get(i));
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
            activeTargetBlock = lastChoppedLogPos = null;
            treeApproach.clear();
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

    void observeTravel(ClientPlayerEntity player, boolean safetyActive, int tick) {
        // Sample actual travel only. Mining a wall or circling a workstation is
        // not an expedition; crossing the edge of a ravine still is.
        if (!safetyActive && terrainTask() && client.currentScreen == null && !player.isSleeping()
                && !motor.isMining() && !committedOreWork() && !hunt.committed(tick)
                && (player.hasVehicle() || !isUndergroundOrRoofed(player, client.world) || belowSurfaceRim(player))) {
            course.tick(player.getPos(), tick);
        }
        boolean travelling = !safetyActive && active != null && !gui.isBusy() && client.currentScreen == null
            && !committedOreWork() && passage.target() == null && !course.swimming() && !crossing.active()
            && !player.isUsingItem() && !player.isSleeping() && !player.hasVehicle()
            && !motor.isMining() && !miningFace.working(tick) && !descent.isActivelyDescending()
            && !route.isMidPillar() && !recoveringWorkstation && switch (active.kind()) {
                case EXPLORE, EXPLORE_CAVE, NAVIGATE, DIG_DOWN, GATHER_FLINT, GATHER_FOOD,
                        GATHER_WOOD, MINE_STONE, MINE_ORE, GATHER_BLOCK, HUNT_ENTITY -> true;
                default -> false;
            };
        var response = travelWatch.observe(travelling, player.getX(), player.getY(), player.getZ());
        if (response == ProgressMonitor.TravelWatch.Response.NONE) return;
        if (progressMonitor != null) progressMonitor.recordRouteStuck(tick);
        route.clear();
        replanCooldown = 0;
        branchWaypoint = null;
        if (caves.activeFrontier() != null) caves.markFrontierUnreachable(caves.activeFrontier());
        if (response == ProgressMonitor.TravelWatch.Response.ABANDON) {
            finishActive("partial", "no physical progress after a fresh approach", tick);
        }
    }

    void tick(int currentTick) {
        var player = client.player;
        var world = client.world;
        if (player == null || world == null || !player.isAlive()) return;
        lastTick = currentTick;
        if (replanCooldown > 0) replanCooldown--;
        route.memory().expire(currentTick);

        // 0. If GUI hands are currently active (crafting/furnace/hotbar swap/inventory triage), let GUI finish smoothly!
        if (gui.isBusy()) {
            gui.tick();
            statusText = "using inventory/workstation";
            return;
        }
        if (gui.finishedDiscard() && !clearedThisTask) gui.acknowledgeDone();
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
        if (tickShoreTravel(player, world, currentTick)) return;
        if (continueAfterFlight(player, world, currentTick)) return;
        if (continuePassage(player, currentTick)) return;
        boolean handlingItem = recoveringWorkstation || active != null && switch (active.kind()) {
            case USE_ITEM, FILL_WATER, INTERACT_BLOCK, CLEAR_INVENTORY, COLLECT_DROPS -> true;
            default -> false;
        };
        if (!handlingItem && currentTick >= nextEquipTick && client.currentScreen == null && !motor.isMining()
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
        if (tickPendingDrop(player, currentTick)) return;

        boolean criticalBusy = handlingItem || active != null && (active.kind() == TaskKind.CAST_PORTAL
            || active.kind() == TaskKind.DESCEND_DROP
            || active.kind() == TaskKind.CRAFT
            || active.kind() == TaskKind.SMELT
            || active.kind() == TaskKind.CLEAR_INVENTORY);
        boolean gatheringBulk = active != null && active.count() > 128
            && (active.kind() == TaskKind.MINE_STONE || active.kind() == TaskKind.GATHER_BLOCK);
        if (!criticalBusy && !gatheringBulk && client.currentScreen == null && currentTick - lastAutoTriageTick >= 240
                && InventoryTriage.freeSlots(player) <= 1) {
            var drops = InventoryTriage.chooseSlotsToDiscard(player, protectedStock(), 5, gui.discarded);
            lastAutoTriageTick = currentTick;
            if (startTurnAwayDrop(player, drops)) {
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
        if (yieldAfterCut && !miningFace.working(currentTick)) {
            finishActive("replaced", "finished current cut before changing plans", currentTick);
        }
        if (active != null && !smeltCooking(currentTick)) activeTicks++;
        if (continueMiningFace(player, world, currentTick)) return;
        if (active != null && active.kind() == TaskKind.GATHER_FLINT && collectFlint(player, currentTick)) return;
        boolean allowDropPickup = !recoveringWorkstation && !committedOreWork() && !route.isMidPillar() && (active == null
            || (!handlingItem && active.kind() != TaskKind.CRAFT
                && active.kind() != TaskKind.DESCEND_DROP
                && active.kind() != TaskKind.CAST_PORTAL
                && (active.kind() != TaskKind.SMELT
                    || (smeltLoaded && !smeltCollecting && client.currentScreen == null && currentTick < smeltReadyTick - 100))));
        if (allowDropPickup) {
            ItemEntity nearbyValuable = findNearbyValuableDrop(player, 6.0);
            if (nearbyValuable != null) {
                int eid = nearbyValuable.getId();
                if (pickupRouteId != eid) {
                    route.clear();
                    pickupRouteId = eid;
                }
                boolean highValue = isHighValueDrop(nearbyValuable.getStack().getItem());
                int maxChase = highValue ? 80 : 42;
                int total = dropChaseCounts.getOrDefault(eid, 0) + 1;
                dropChaseCounts.put(eid, total);
                if (player.distanceTo(nearbyValuable) < .75 && total <= 16) {
                    route.clear();
                    statusText = "waiting for pickup";
                    return;
                }
                if (total > maxChase || player.distanceTo(nearbyValuable) < .75) {
                    ignoredDrops.add(eid);
                    route.clear();
                } else if (total > 10 || player.horizontalCollision || !safeDirectPickup(player, nearbyValuable)) {
                    // Drop may sit behind a furnace/table or inside a 1-block mining pocket:
                    // walk around obstacles first, and only dig if high-value & no walkable detour exists!
                    boolean allowDig = highValue && total > 24 && !nearbyValuable.getStack().isOf(Items.OBSIDIAN);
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
        if (pickupRouteId != -1) {
            pickupRouteId = -1;
            route.clear();
            replanCooldown = 0;
        }

        // 2. If we finished crafting/smelting and want to pick up our temporary workstation, recover it cleanly
        //    (and step over to pick up its dropped item entity so we never abandon our crafting table/furnace!)
        if (recoveringWorkstation && workstationToRecover != null) {
            workstationRecoverTicks++;
            BlockState st = world.getBlockState(workstationToRecover);
            if (workstationRecoverTicks > 140) {
                endRecovery();
            } else if (!st.isOf(Blocks.CRAFTING_TABLE) && !st.isOf(Blocks.FURNACE)) {
                if (workstationClaim == null) workstationClaim = new PickupClaim(workstationToRecover, workstationBefore, currentTick);
                ItemEntity drop = observedDrop(workstationItem, workstationToRecover, 5);
                if (pursueDrop(player, workstationClaim, workstationItem, drop, currentTick)) return;
                endRecovery();
            } else if (st.getBlock().asItem() != workstationItem) {
                endRecovery();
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
                    if (recSt == RouteExecutor.Status.STUCK) endRecovery();
                }
                statusText = "approaching workstation to recover";
                return;
            }
        }

        // Do not wait for a model round trip to address a missing recovery meal.
        Task meal = null;
        if (!smeltCommitted() && !route.isMidPillar() && !recoveringWorkstation && !foodRecoveryCommitted()
                && !committedOreWork() && !miningFace.working(currentTick) && !descent.isActivelyDescending()
                && !portal.isCommitted() && !player.isUsingItem() && player.isOnGround() && !player.isTouchingWater()
                && client.currentScreen == null && pendingUse == null && furnacePickup == null) {
            meal = foodRecoveryTask(player, world, currentTick);
            if (meal != null && active != null) {
                if ("model".equals(active.source())) queue.addFirst(active);
                finishActive("replaced", "pausing for food and recovery", currentTick);
            }
        }
        if (active == null) {
            active = meal != null ? meal : recoverSmeltTask(player, currentTick);
            if (active == null) active = nextCampChore(player, currentTick);
            if (active == null) active = queue.pollFirst();
            if (active == null) {
                active = planNextLocalTask(player);
            }
            if (active != null) active = admitSurfaceTask(active, player, world, currentTick);
            if (active != null) active = prepareWorkstation(active, player, world, currentTick);
            if (active != null && staleOrder(player, world, currentTick)) return;
            shelterRequested = false;
            pursuitId = -1;
            pursuitGoal = null;
            activeTicks = 0;
            activeTargetBlock = null;
            workstationOpenStuckTicks = 0;
            branchWaypoint = null;
            branchLegSegments = 0;
            if (!reflexes.flood.near(player.getBlockPos())) descentLateralTicks = 0;
            climbTicksSpent = 0;
            travelProgress.begin(player.getBlockPos(), active != null && active.kind() == TaskKind.NAVIGATE ? active.pos() : null, currentTick);
            if (!reflexes.flood.near(player.getBlockPos())) {
                surfaceClimbDetourTicks = 0;
                surfaceClimbDetourTarget = null;
                surfaceClimbDetourOrigin = null;
            }
            route.clear();
        }

        if (active == null) {
            statusText = "goal complete";
            return;
        }

        boolean climbing = (isSurfaceSeekingTask(active.kind()) || active.kind() == TaskKind.EXPLORE
            || active.kind() == TaskKind.HUNT_ENTITY) && isUndergroundOrRoofed(player, world);
        climbTicksSpent = travelProgress.observe(player.getBlockPos(), player.isOnGround(), currentTick, activeTicks, climbing);

        int maxTicks = maxTaskTicks(active.kind(), perception.isDiagnosticRevealOres());
        if (active.kind() == TaskKind.GATHER_BLOCK && active.target() != null
                && "obsidian".equals(VanillaRecipeCatalog.stripNamespace(active.target()))) {
            // A dry, uninterrupted obsidian cut alone costs about 188 ticks with diamond.
            maxTicks += 200 * Math.min(64, Math.max(1, active.count()));
        }
        if (!committedOreWork() && effectiveActiveTicks(activeTicks, climbTicksSpent) > maxTicks) {
            if (descent != null && descent.isActivelyDescending()) descent.clearActive();
            if (portal != null && portal.isActive()) portal.clearActive();
            if (oreTask()) finishOreAttempt(player, "mining time limit", currentTick);
            else if ((active.kind() == TaskKind.NAVIGATE || climbing) && travelProgress.advanced(player.getBlockPos()))
                finishActive("partial", "made progress but did not reach destination", currentTick);
            else finishActive("timeout", "task exceeded time limit", currentTick);
            return;
        }

        // 3b. Never stay stranded underground without a pickaxe while carrying stone + wood for a replacement!
        if (!handlingItem && active.kind() != TaskKind.CRAFT && active.kind() != TaskKind.SMELT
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
        if (progressMonitor != null && progressMonitor.latest().localEscapeDue() && !committedOreWork()
                && !miningFace.working(currentTick)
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
        if (isBoatUse(active) && tickBoatUse(player, world, currentTick)) return;
        if (tryOpportunisticNearbyResource(player, world, currentTick)) {
            return;
        }

        if (terrainTask() && currentTick >= nextPassageTick && (course.selecting() || course.committed() || belowSurfaceRim(player))
                && (active.kind() != TaskKind.GATHER_FOOD || perception.visibleFoodAnimals().isEmpty()
                    && perception.nearestObserved(perception.observedForage(), player.getBlockPos(), 24, blacklistedTargets) == null)
                && (active.kind() != TaskKind.GATHER_WOOD || findImmediateReachableLog(player, world) == null)
                && tryTerrainPassage(player, world, null, currentTick)) return;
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

    private String protectedStock() {
        return active != null && active.kind() == TaskKind.GATHER_BLOCK && active.target() != null
            ? VanillaRecipeCatalog.stripNamespace(active.target()) : goal;
    }

    List<String> discardCandidates(ClientPlayerEntity player) {
        return InventoryTriage.summarizeDiscardCandidates(player, protectedStock(), 6, gui.discarded);
    }

    private boolean staleOrder(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (active.kind() == TaskKind.FILL_WATER && GuiHands.countItem(player, Items.BUCKET) == 0) {
            boolean filled = GuiHands.countItem(player, Items.WATER_BUCKET) > 0;
            finishActive(filled ? "completed" : "blocked", filled ? "already carrying water" : "need an empty bucket", tick);
            return true;
        }
        if (active.kind() == TaskKind.SLEEP && !BedRest.night(world.getTimeOfDay())) {
            finishActive("skipped", "sleep window closed", tick);
            return true;
        }
        if (active.kind() != TaskKind.CRAFT) return false;
        GuiHands.RecipeId recipe = parseRecipe(active.target());
        if (recipe == null) return false;
        int have = recipe == GuiHands.RecipeId.PLANKS ? GuiHands.countPlanks(player)
            : recipe == GuiHands.RecipeId.BOAT ? SafeDescent.countBoats(player) : GuiHands.countItem(player, recipe.output);
        if (have >= Math.max(1, active.count())) return false; // close or hand off the previous screen normally
        boolean table = !recipe.needsTable || GuiHands.countItem(player, Items.CRAFTING_TABLE) > 0
            || client.currentScreen instanceof CraftingScreen || findNearbyWorkstation(player, world, Blocks.CRAFTING_TABLE, 10) != null;
        String missing = TaskPolicy.missingIngredient(recipe.rows, recipe.needsTable, table,
            GuiHands.countLogs(player), GuiHands.countPlanks(player), GuiHands.countItem(player, Items.STICK),
            GuiHands.countStone(player), GuiHands.countItem(player, Items.IRON_INGOT), GuiHands.countItem(player, Items.DIAMOND),
            GuiHands.countItem(player, Items.FLINT), GuiHands.countItem(player, Items.COAL) + GuiHands.countItem(player, Items.CHARCOAL));
        if (missing == null) return false;
        finishCraft(world, tick, "blocked", "cannot craft " + active.target() + ": need " + missing);
        return true;
    }

    private void finishCraft(ClientWorld world, int tick, String outcome, String detail) {
        if (gui.state() == GuiHands.State.DONE) gui.acknowledgeDone();
        boolean keepOpen = nextQueuedCraftUsesSameScreen(client.currentScreen instanceof CraftingScreen);
        if (!keepOpen && client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?>) {
            gui.closeOpenScreen();
        }
        Task next = queue.peekFirst();
        boolean nextNeedsTable = next != null && next.kind() == TaskKind.CRAFT
            && (parseRecipe(next.target()) == null || parseRecipe(next.target()).needsTable);
        if (!keepOpen && !nextNeedsTable && placedTablePos != null && world.getBlockState(placedTablePos).isOf(Blocks.CRAFTING_TABLE)) {
            beginRecovery(placedTablePos, Items.CRAFTING_TABLE);
            placedTablePos = null;
        }
        finishActive(outcome, detail, tick);
    }

    /** Supply missing tools for the requested operation, never a hard-coded objective sequence. */
    private Task prepareWorkstation(Task requested, ClientPlayerEntity player, ClientWorld world, int tick) {
        Task work = requested;
        if (work.kind() == TaskKind.CRAFT) {
            GuiHands.RecipeId recipe = parseRecipe(work.target());
            if (recipe == null || recipe.output == null || GuiHands.countItem(player, recipe.output) >= work.count()) return work;
            int iron = TaskPolicy.ingredientCount(recipe.rows, 'i');
            int have = GuiHands.countItem(player, Items.IRON_INGOT);
            if (iron <= have || iron > have + GuiHands.countItem(player, Items.RAW_IRON)
                    || isLocalTaskOnCooldown(TaskKind.SMELT, "iron_ingot", tick)) return work;
            queue.addFirst(work);
            work = localTask(TaskKind.SMELT, "iron_ingot", iron, null);
        }
        if (work.kind() != TaskKind.SMELT || placedFurnacePos != null
                || GuiHands.countItem(player, Items.FURNACE) > 0) return work;
        Item input = resolveSmeltInput(work.target(), player);
        Item output = resolveSmeltOutput(input);
        int stone = GuiHands.countStone(player);
        boolean available = findNearbyWorkstation(player, world, Blocks.FURNACE, 12) != null;
        boolean canMine = hasAnyPickaxe(player) && !isLocalTaskOnCooldown(TaskKind.MINE_STONE, "stone", tick);
        if (!TaskPolicy.needFurnace(available, input != null && GuiHands.countItem(player, input) > 0,
                output == null ? 0 : GuiHands.countItem(player, output), work.count(), stone, canMine,
                isLocalTaskOnCooldown(TaskKind.CRAFT, "furnace", tick))) return work;
        queue.addFirst(work);
        Task furnace = localTask(TaskKind.CRAFT, "furnace", 1, null);
        if (stone >= 8) return furnace;
        queue.addFirst(furnace);
        return localTask(TaskKind.MINE_STONE, "stone", 8, null);
    }

    // ===================== TASK IMPLEMENTATIONS =====================

    private void tickGatherWood(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (route.isMidPillar()) {
            route.tick(currentTick, true);
            return;
        }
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

        BlockPos feet = player.getBlockPos();
        if (canopyExit != null && onTreeCanopy(player, world) && descendFromTreeCanopy(player, world)) {
            statusText = "descending from tree canopy";
            return;
        }
        boolean underground = isUndergroundOrRoofed(player, world);
        BlockPos previous = activeTargetBlock;
        // The break receipt arrives before the next task tick. A vanished log is not a failed route.
        if (previous != null && previous.equals(motor.lastBrokenBlock())) {
            lastChoppedLogPos = previous;
            blacklistedTargets.add(previous);
            activeTargetBlock = null;
        } else if (previous != null && (!perception.observedLogs().contains(previous)
                || !safeMineSite(player, previous) || behindRetreat(feet, previous)
                || course.avoidTree(previous, player.getPos(), currentTick))) {
            activeTargetBlock = null;
        }
        // A trunk in hand beats a distant destination. Never switch between reachable faces mid-cut.
        boolean settled = player.isOnGround() && !player.isTouchingWater() && !player.isInLava();
        if (settled && (activeTargetBlock == null || currentTick % 6 == 0 && !motor.isMining()
                && !canAimAt(player, activeTargetBlock))) {
            BlockPos immediate = findImmediateReachableLog(player, world);
            if (immediate != null) activeTargetBlock = immediate;
        }
        // Check a real crown once, before committing to travel. Never interrupt a trunk or foliage route.
        if (activeTargetBlock == null && treeApproach.target == null && onTreeCanopy(player, world)
                && descendFromTreeCanopy(player, world)) {
            statusText = "descending from tree canopy";
            return;
        }
        if (activeTargetBlock == null && (currentTick >= exploreFallbackUntilTick || underground)) {
            activeTargetBlock = findBestLogTarget(player);
        }
        if (!Objects.equals(previous, activeTargetBlock)) {
            treeApproach.clear();
            noMineProgressTicks = replanCooldown = 0;
            route.clear();
        }
        if (activeTargetBlock == null && currentTick < exploreFallbackUntilTick && !underground) {
            exploreForResources(player, world, currentTick, "repositioning for reachable trees");
            return;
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
            BlockPos leaves = treeApproach.target;
            if (leaves == null || !perception.observedLeaves().contains(leaves)) {
                leaves = perception.nearestObserved(perception.observedLeaves(), feet, 120.0, blacklistedTargets);
            }
            if (leaves != null && !behindRetreat(feet, leaves) && !course.avoidTree(leaves, player.getPos(), currentTick)) {
                if (leaves.getSquaredDistance(feet) > 36.0) {
                    approachTree(player, world, leaves, true, false, currentTick);
                    return;
                }
                blacklistNearbyObserved(perception.observedLeaves(), leaves, 5, 6);
            }
            if (treeApproach.target != null) {
                treeApproach.clear();
                route.clear();
            }
            exploreForResources(player, world, currentTick, "searching for trees");
            return;
        }

        if (player.isTouchingWater() || player.isSubmergedInWater()) {
            clearRouteForExplore();
            if (tryChannelSwim(player, currentTick, waterBearing(player))) return;
            exploreForResources(player, world, currentTick, "getting onto dry land before chopping wood");
            return;
        }

        BlockPos log = activeTargetBlock;
        if (settled && player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(log)) <= (Motor.REACH + .87) * (Motor.REACH + .87)) {
            boolean direct = canAimAt(player, log);
            BlockPos cut = direct ? log : findSafeOccludingBlock(player, world, log, true);
            if (direct && !world.getBlockState(log).isIn(BlockTags.LOGS)) {
                blacklistedTargets.add(log);
                activeTargetBlock = null;
                treeApproach.clear();
                route.clear();
                return;
            }
            if (direct || cut != null && isSafePassageBlocker(player, world, cut)) {
                if (route.hasPlan()) route.clear();
                motor.mineBlock(cut, false, false);
                statusText = direct ? "chopping wood" : "clearing view to trunk";
                if (motor.breakingProgress() > 0.01f) noMineProgressTicks = 0;
                else if (++noMineProgressTicks > 45) retireTree(log, false, currentTick);
                return;
            }
        }
        noMineProgressTicks = 0;
        approachTree(player, world, log, false, underground, currentTick);
    }

    /** One destination owns both the walk and the construction fallback, even across a leaf/soil edge. */
    static final class TreeApproach {
        private final MiningFace.Pursuit stance = new MiningFace.Pursuit();
        private BlockPos target;
        private double closest;
        private int stalled;
        private boolean building;

        void clear() {
            target = null;
            stance.reset();
            building = false;
        }

        boolean advance(BlockPos goal, BlockPos feet) {
            double distance = goal.getSquaredDistance(feet);
            if (!goal.equals(target)) {
                clear();
                target = goal;
                closest = Double.POSITIVE_INFINITY;
            }
            if (distance < closest) {
                closest = distance;
                stalled = 0;
            }
            return ++stalled <= 90;
        }
    }

    private void approachTree(ClientPlayerEntity player, ClientWorld world, BlockPos goal,
                              boolean foliage, boolean underground, int tick) {
        if (!goal.equals(treeApproach.target)) {
            route.clear();
            replanCooldown = 0;
        }
        boolean stalled = !treeApproach.advance(goal, player.getBlockPos());
        if (!underground) course.pursueTree(goal, tick);
        Pathfinder.Goal destination = foliage ? Pathfinder.Goal.near(goal, 5)
            : treeApproach.stance.stance(goal, false, null);
        int blocks = scaffoldCount(player);
        boolean healthy = player.getHealth() > 10f;
        boolean build = underground || treeApproach.building;
        statusText = foliage ? "heading toward visible trees" : build ? "climbing toward tree" : "approaching tree";
        RouteExecutor.Status result = stalled ? RouteExecutor.Status.STUCK : navigateToward(player, destination,
            underground ? Pathfinder.Options.mining(blocks, healthy, true)
                : build ? Pathfinder.Options.access(blocks) : Pathfinder.Options.travel(blocks, healthy), tick);
        if (result == RouteExecutor.Status.STUCK) {
            route.clear();
            replanCooldown = 0;
            if (!underground && tryTerrainPassage(player, world, goal, tick)) {
                treeApproach.stalled = 0;
                return;
            }
            if (!build && !foliage) {
                treeApproach.building = true;
                treeApproach.stalled = 0;
                result = navigateToward(player, destination, Pathfinder.Options.access(blocks), tick);
                statusText = "climbing toward tree";
            }
        }
        if (result == RouteExecutor.Status.RUNNING || !player.isOnGround()) return;
        // Inside nominal reach but with no usable ray or safe cut: change stance, not the log.
        if (result == RouteExecutor.Status.COMPLETE && !foliage && treeApproach.stance.anotherStance(player.getBlockPos())) {
            route.clear();
            replanCooldown = 0;
            return;
        }
        retireTree(goal, foliage, tick);
    }

    private void retireTree(BlockPos goal, boolean foliage, int tick) {
        course.retireTree(goal, tick);
        if (foliage) blacklistNearbyObserved(perception.observedLeaves(), goal, 4, 6);
        else blacklistedTargets.add(goal);
        activeTargetBlock = null;
        treeApproach.clear();
        route.clear();
        replanCooldown = noMineProgressTicks = 0;
        if (++consecutivePlanFailures >= 3) {
            consecutivePlanFailures = 0;
            exploreFallbackUntilTick = tick + 60;
        }
    }

    /** Prefer the trunk base. Building a few steps is worthwhile for a nearby exposed upper trunk. */
    static boolean isSelectableTreeLog(double horizDist, int dy, boolean lowerTrunk, int scaffolds) {
        if (horizDist <= 3.5 && dy > 4) return !lowerTrunk && dy <= 4 + Math.min(scaffolds, 3);
        return horizDist <= 4.0 || !lowerTrunk;
    }

    private BlockPos findBestLogTarget(ClientPlayerEntity player) {
        BlockPos feet = player.getBlockPos();
        int scaffolds = scaffoldCount(player);
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (BlockPos pos : perception.observedLogs()) {
            if (behindRetreat(feet, pos)) continue;
            if (course.avoidTree(pos, player.getPos(), lastTick) || !safeMineSite(player, pos)) continue;
            int dy = pos.getY() - feet.getY();
            double horiz = Math.hypot(pos.getX() - feet.getX(), pos.getZ() - feet.getZ());
            BlockPos belowLog = pos.down();
            boolean lower = perception.observedLogs().contains(belowLog) && safeMineSite(player, belowLog);
            if (!isSelectableTreeLog(horiz, dy, lower, scaffolds)) continue;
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

    private boolean committedOreWork() {
        return oreRecovery.committed(lastTick)
            || oreTask() && (minePursuit.committed(lastTick) || miningFace.working(lastTick));
    }

    private boolean oreTask() {
        return active != null && (active.kind() == TaskKind.MINE_ORE
            || active.kind() == TaskKind.GATHER_BLOCK && gatheredOreKind() != null);
    }

    private void finishOreAttempt(ClientPlayerEntity player, String reason, int tick) {
        if (!oreTask()) {
            finishActive("failed", reason, tick);
            return;
        }
        Item drop = OreRecovery.drop(miningKind(requestedOreKind()));
        int have = GuiHands.countItem(player, drop);
        String outcome = OreRecovery.outcome(oreAttempt == active ? oreBeforeAttempt : have, have, active.count());
        String total = "carrying " + have + " of " + active.count() + " " + Registries.ITEM.getId(drop).getPath();
        finishActive(outcome, outcome.equals("completed") ? total : reason + "; " + total, tick);
    }

    private void tickMineOre(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        Perception.OreKind oreKind = requestedOreKind();
        int have = GuiHands.countItem(player, OreRecovery.drop(miningKind(oreKind)));
        // A suspended task resumes with its original baseline, not the contents after a replacement craft.
        if (oreAttempt != active) {
            oreAttempt = active;
            oreBeforeAttempt = have;
        }
        if (have >= active.count()) {
            // Same-vein work runs before drop collection; never extend the quota to an unrelated deposit.
            finishOreAttempt(player, "", currentTick);
            return;
        }

        // Verify required pickaxe tier is carried & in hotbar!
        int reqTier = miningKind(oreKind).requiredTier();
        if (bestPickaxeTier(player) < reqTier) {
            if (reqTier <= 2 && canCraftStonePickaxeNow(player)
                    && !isLocalTaskOnCooldown(TaskKind.CRAFT, "stone_pickaxe", currentTick)) {
                queueStonePickAndResume(currentTick);
                return;
            }
            finishOreAttempt(player, "need higher tier pickaxe for " + active.target(), currentTick);
            return;
        }
        if (!ensureToolInHotbar(player, st -> pickaxeTier(st.getItem()) >= reqTier)) {
            return; // hotbar swap in progress
        }
        if (miningExit(player, world, currentTick)) return;
        if (activeTargetBlock != null) {
            BlockState seen = perception.getObserved(activeTargetBlock);
            if ((seen != null && !matchesOreBlock(seen, oreKind)) || !safeMineLocation(activeTargetBlock, false)) {
                abandonMineTarget(activeTargetBlock);
            }
        }
        if (activeTargetBlock == null) {
            BlockPos requested = active.pos();
            BlockPos feet = player.getBlockPos();
            if (requested != null && !Perception.isOreWithinRange(feet, requested, Perception.MAX_ORE_TARGET_DIST)) {
                finishOreAttempt(player, "requested ore is beyond local pursuit range", currentTick);
                return;
            }
            MiningFace.Kind kind = miningKind(oreKind);
            if (requested != null && observedOre(kind).contains(requested) && safeMineLocation(requested, false)) {
                activeTargetBlock = requested;
            } else if (requested == null && canMineNow(player)) {
                activeTargetBlock = reachableOre(player, world, kind, false, null);
            }
            if (activeTargetBlock == null) {
                BlockPos origin = requested != null ? requested : feet;
                for (BlockPos candidate : perception.nearestOreTargets(oreKind, origin, 12, blacklistedTargets)) {
                    if (requested != null && candidate.getSquaredDistance(requested) > 3
                            && !(miningFace.vein() == kind && miningFace.connected(requested)
                                && miningFace.connected(candidate))) continue;
                    if (!perception.isDiagnosticRevealOres()
                            && !Perception.isOreWithinRange(feet, candidate, Perception.MAX_ORE_TARGET_DIST)) continue;
                    if (!safeMineLocation(candidate, false)) continue;
                    activeTargetBlock = candidate;
                    break;
                }
            }
            if (activeTargetBlock != null) {
                minePursuit.focus(activeTargetBlock, feet);
                branchWaypoint = null;
                route.clear();
            }
        }
        if (activeTargetBlock != null) {
            BlockPos target = activeTargetBlock;
            if (canMineNow(player) && atOreStance(player, target) && safeMineSite(player, target) && canAimAt(player, target)
                    && perception.getObserved(target) != null && matchesOreBlock(world.getBlockState(target), oreKind)) {
                workMineFace(player, world, target, "mining " + active.target());
            } else {
                approachMine(player, world, target, false, currentTick);
            }
            return;
        }
        if (!minePursuit.canSearchElsewhere(active.pos())) {
            inspectMineSite(player, world, currentTick);
            return;
        }

        // Spare tools and torches are for prospecting, not a reason to interrupt a witnessed seam.
        if (oreKind == Perception.OreKind.DIAMOND && GuiHands.countItem(player, Items.STONE_PICKAXE) > 0
                && !ensureToolInHotbar(player, st -> st.isOf(Items.STONE_PICKAXE))) {
            statusText = "moving stone pickaxe to hotbar";
            return;
        }
        if (oreKind == Perception.OreKind.DIAMOND && bestPickaxeTier(player) == 3
                && GuiHands.countItem(player, Items.STONE_PICKAXE) == 0
                && canCraftStonePickaxeNow(player) && remainingIronPickDurability(player) < 90
                && !isLocalTaskOnCooldown(TaskKind.CRAFT, "stone_pickaxe", currentTick)) {
            queueStonePickAndResume(currentTick);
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

        int targetY = switch (oreKind) {
            case COAL -> 48;
            case IRON -> 16;
            case DIAMOND -> -54;
        };
        if (!perception.isDiagnosticRevealOres() && caves != null) {
            tickCaveSearch(player, world, oreKind.name().toLowerCase(java.util.Locale.ROOT), targetY, currentTick);
        } else {
            tickDescentAndBranchMine(player, world, oreKind.name().toLowerCase(), targetY, currentTick);
        }
    }

    private static boolean canMineNow(ClientPlayerEntity player) {
        return MiningFace.readyToCut(player.isOnGround(), player.isTouchingWater() || player.isSubmergedInWater(),
            player.isInLava(), player.getAir());
    }

    private void queueStonePickAndResume(int tick) {
        if (queue.isEmpty() || !queue.peekFirst().id().equals(active.id())) queue.addFirst(active);
        queue.addFirst(new Task("local-repick-" + tick, TaskKind.CRAFT, "stone_pickaxe", 1, null, true, "local"));
        finishActive("partial", "crafting replacement stone pickaxe", tick);
    }

    private boolean miningExit(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (oreTask() && player.isTouchingWater() && !shoreExit.active() && route.hasPlan()) {
            // Remember the actual failed lip, not every ore visible across this pool.
            BlockPos wet = player.getBlockPos();
            for (var step : route.currentPlan().steps()) {
                if (step.to().getX() == wet.getX() && step.to().getZ() == wet.getZ()
                        && Math.abs(step.to().getY() - wet.getY()) <= 2) {
                    route.memory().block(step, tick);
                    break;
                }
            }
        }
        if (player.isTouchingWater() || player.isSubmergedInWater() || shoreExit.active()) {
            stopOreStep();
            if (miningFace.cut() != null) miningFace.abandonTarget();
            clearRouteForExplore();
            exploreForResources(player, world, tick, "leaving water before mining");
            return true;
        }
        if (player.getAir() >= 280 && !player.isInLava()) return false;
        stopOreStep();
        statusText = "recovering before mining";
        return true;
    }

    /** A position can be a landmark, not proof of a mineable block. Look there once, without wandering away. */
    private void inspectMineSite(ClientPlayerEntity player, ClientWorld world, int tick) {
        BlockPos site = active.pos();
        if (site == null || blacklistedTargets.contains(site) || reflexes.flood.protects(site)) {
            finishOreAttempt(player, "no safe " + active.target() + " remains at the mining site", tick);
            return;
        }
        approachMine(player, world, site, true, tick);
    }

    private void approachMine(ClientPlayerEntity player, ClientWorld world, BlockPos target, boolean landmark, int tick) {
        BlockPos feet = player.getBlockPos();
        BlockState observed = perception.getObserved(target);
        boolean ore = !landmark && (oreTask() || observed != null && miningKind(observed).ore());
        if (!minePursuit.advance(target, player.isOnGround() ? feet : null, route.blocksBrokenCount(), tick)) {
            if (landmark || ore && oreTask()) finishOreAttempt(player, "no progress toward " + active.target() + " site", tick);
            else abandonMineTarget(target);
            return;
        }
        if (ore && minePursuit.scanning(tick)) {
            lookForOrePassage(player, target, tick);
            return;
        }
        boolean hard = isHardBlock(perception.getObserved(target));
        boolean aboveWater = hard && perception.isNearKnownFluidAboveOrSide(target.getX(), target.getY(), target.getZ());
        Pathfinder.Goal stance = landmark ? Pathfinder.Goal.interactReach(target, 3.4)
            : ore ? minePursuit.oreStance(target, perception, this::safeOreStep)
            : minePursuit.stance(target, aboveWater, hard ? this::dryMiningRim : null);
        // A distant face rarely has a completely witnessed path. Walk the visible segment;
        // after a failed edge or swim, build to a nearer dry bank instead of revisiting it.
        boolean local = feet.getSquaredDistance(target) <= 8 * 8;
        boolean crossing = ore && !local && (minePursuit.retrying() || shoreExit.recentWater(tick) != null);
        if (crossing) stance = minePursuit.nearerBank(feet, target, this::safeOreStep);
        if (ore && !route.hasPlan() && player.isOnGround() && scaffoldCount(player) < 4
                && stagePassageBlocks(player, tick)) return;
        Pathfinder.Options opts = ore && local && !minePursuit.tryWalk()
            ? Pathfinder.Options.access(scaffoldCount(player))
            : crossing ? Pathfinder.Options.passage(scaffoldCount(player))
            : ore || landmark || hard ? Pathfinder.Options.travel(scaffoldCount(player), !ore && player.getHealth() > 10f)
            : Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
        RouteExecutor.Status st = navigateToward(player, stance, opts, tick);
        statusText = "approaching " + active.target() + " at " + target.toShortString();
        if (st == RouteExecutor.Status.STUCK) {
            route.clear();
            if (ore && minePursuit.retry(tick)) lookForOrePassage(player, target, tick);
            else if (ore && oreTask() || landmark) finishOreAttempt(player, "could not reach " + active.target() + " site", tick);
            else abandonMineTarget(target);
        } else if (st == RouteExecutor.Status.COMPLETE && player.isOnGround()) {
            route.clear();
            if (ore && (crossing || !stance.isSatisfied(feet.getX(), feet.getY(), feet.getZ()))) return;
            if (landmark || perception.getObserved(target) == null) {
                if (!minePursuit.inspect()) {
                    finishOreAttempt(player, "no accessible " + active.target() + " observed at " + target.toShortString(), tick);
                    return;
                }
                motor.lookAtPoint(Vec3d.ofCenter(target), Motor.LookMode.NORMAL);
                statusText = "checking " + active.target() + " site";
            } else if (MiningFace.supports(player.getBoundingBox(), target) && dryPassage(feet)) {
                motor.moveToward(Vec3d.ofBottomCenter(feet), false, false, true, false);
            } else if (ore && canAimAt(player, target)) {
                // The path goal is cell-based. Center on the tread before committing to the hit.
                motor.moveToward(Vec3d.ofBottomCenter(feet), false, false, true, false);
            } else {
                clearMineOcclusion(player, world, target);
            }
        }
    }

    private void lookForOrePassage(ClientPlayerEntity player, BlockPos target, int tick) {
        float yaw = (float) Math.toDegrees(Math.atan2(target.getZ() + .5 - player.getZ(), target.getX() + .5 - player.getX())) - 90;
        motor.lookAroundHumanized(yaw + minePursuit.scanOffset(), 26, 22, 12, tick, Motor.LookMode.SCAN);
        statusText = "checking footing toward " + active.target();
    }

    private boolean atOreStance(ClientPlayerEntity player, BlockPos ore) {
        BlockPos feet = player.getBlockPos();
        return MiningFace.pickupReach(ore, perception, feet.getX(), feet.getY(), feet.getZ())
            && Math.abs(ore.getX() + .5 - player.getX()) <= 1.3
            && Math.abs(ore.getZ() + .5 - player.getZ()) <= 1.3
            && safeOreStep(feet);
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
        return freeSlots >= 2 && ore.ore() && pickTier >= ore.requiredTier()
            && (ore != MiningFace.Kind.COAL || coal < 16);
    }

    private boolean safeMineSite(ClientPlayerEntity player, BlockPos pos) {
        return !MiningFace.supports(player.getBoundingBox(), pos) && safeMineLocation(pos, false);
    }

    private boolean safeMineLocation(BlockPos pos, boolean allowWater) {
        if (blacklistedTargets.contains(pos) || reflexes.flood.protects(pos) || camp.owns(pos)
                || pos.equals(placedTablePos) || pos.equals(placedFurnacePos)) return false;
        BlockPos above = pos.up();
        if (above.equals(placedTablePos) || above.equals(placedFurnacePos)) return false;
        BlockState top = perception.getObserved(above);
        if (top != null && (top.hasBlockEntity() || top.isOf(Blocks.CRAFTING_TABLE) || top.isIn(BlockTags.BEDS)
                || top.getBlock() instanceof net.minecraft.block.FallingBlock)) return false;
        return !perception.isNearKnownLava(pos.getX(), pos.getY(), pos.getZ())
            && (allowWater || !perception.isNearKnownFluidAboveOrSide(pos.getX(), pos.getY(), pos.getZ()));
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
                || st.hasBlockEntity() || st.isOf(Blocks.CRAFTING_TABLE) || st.isIn(BlockTags.BEDS) || isHardBlock(st)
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

    private boolean dryMiningRim(BlockPos feet) {
        return dryPassage(feet) && !perception.isNearKnownLava(feet.getX(), feet.getY(), feet.getZ());
    }

    private boolean usefulPassageCut(ClientPlayerEntity player, ClientWorld world, BlockPos pos, BlockPos target) {
        BlockState state = perception.getObserved(pos);
        if (state == null || !isSafePassageBlocker(player, world, pos)) return false;
        // A visible face doesn't justify stripping unrelated ores to widen the passage.
        if (!state.isToolRequired() || isStoneBlock(state) || state.isIn(BlockTags.BASE_STONE_OVERWORLD)) return true;
        BlockState goal = perception.getObserved(target);
        MiningFace.Kind kind = miningKind(state);
        return goal != null && kind.ore() && kind == miningKind(goal) && pos.getSquaredDistance(target) <= 3
            && atOreStance(player, pos);
    }

    /** Clear the near column first, headroom before foot level, for a walkable passage to drops. */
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
        if (dy >= -1 && (dy <= 0 || dy == 1 && horizManhattan >= 2)) {
            if (!frontHead.equals(target) && usefulPassageCut(player, world, frontHead, target)) return frontHead;
        }
        if (horizManhattan >= 2 && dy >= -1 && dy <= 1) {
            boolean frontFootSafe = !frontFoot.equals(target) && usefulPassageCut(player, world, frontFoot, target);
            boolean frontFloorSolid = Perception.isSolidSupport(perception.getObserved(frontFoot.down()));
            boolean canStepOver = Perception.isPassable(perception.getObserved(feet.up(2)))
                && Perception.isPassable(perception.getObserved(frontHead))
                && Perception.isPassable(perception.getObserved(frontHead.up()));
            if (shouldClearFrontFootBlocker(horizManhattan, dy, frontFootSafe, frontFloorSolid, canStepOver)) {
                return frontFoot;
            }
        }
        if (dy == 0) {
            BlockPos targetHead = target.up();
            if (!targetHead.equals(frontHead) && usefulPassageCut(player, world, targetHead, target)) return targetHead;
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

    private static MiningFace.Kind miningKind(Perception.OreKind kind) {
        return switch (kind) {
            case COAL -> MiningFace.Kind.COAL;
            case IRON -> MiningFace.Kind.IRON;
            case DIAMOND -> MiningFace.Kind.DIAMOND;
        };
    }

    private static MiningFace.Kind miningKind(BlockState state) {
        if (isHardBlock(state)) return MiningFace.Kind.HARD;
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
            if (score >= bestScore || !atOreStance(player, pos) || !safeMineSite(player, pos) || !canAimAt(player, pos)) continue;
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
                        || !body.getFluidState().isEmpty() || !head.getFluidState().isEmpty()
                        || perception.isNearKnownLava(x, y, z)) return false;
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

    private Perception.OreKind gatheredOreKind() {
        String target = active.target() == null ? "" : active.target().trim().toLowerCase(java.util.Locale.ROOT);
        return gatherOreKind(VanillaRecipeCatalog.stripNamespace(target));
    }

    private Perception.OreKind requestedOreKind() {
        Perception.OreKind kind = gatheredOreKind();
        return kind != null ? kind : parseOreKind(active.target());
    }

    private void stopOreStep() {
        if (oreStep == null) return;
        oreStep = null;
        route.clear();
        replanCooldown = 0;
    }

    private boolean safeOreStep(BlockPos step) {
        // This is a goal filter, not permission to move. A* may first need to open the cell
        // or build its floor; RouteExecutor checks live support and the entire player footprint.
        return !reflexes.flood.protects(step) && !perception.isNearKnownLava(step.getX(), step.getY(), step.getZ());
    }

    private boolean recoverOrFinishOre(ClientPlayerEntity player, int tick) {
        if (recoverOre(player, tick)) return true;
        if (!oreTask() || GuiHands.countItem(player, OreRecovery.drop(miningKind(requestedOreKind()))) < active.count()) return false;
        finishOreAttempt(player, "", tick);
        return true;
    }

    private boolean recoverOre(ClientPlayerEntity player, int tick) {
        if (oreRecovery.first() != null && !route.hasPlan() && player.isOnGround() && bestPickaxeTier(player) > 0
                && !ensureToolInHotbar(player, stack -> pickaxeTier(stack.getItem()) > 0)) return true;
        OreRecovery.Cut cut = oreRecovery.first();
        if (cut == null) return false;
        BlockPos feet = player.getBlockPos();
        if (!oreRecovery.pursue(player.isOnGround() ? feet : null, route.blocksBrokenCount(), tick)) {
            stopOreStep();
            return false;
        }
        if (cut != oreRecovery.first()) {
            stopOreStep();
            cut = oreRecovery.first();
        }
        while (feet.getSquaredDistance(cut.pos()) > 12 * 12 || reflexes.flood.protects(cut.pos())) {
            stopOreStep();
            oreRecovery.abandonFirst();
            cut = oreRecovery.first();
            if (cut == null) return false;
        }
        statusText = "collecting " + OreRecovery.drop(cut.kind()).getName().getString();
        Vec3d aim = oreRecovery.aim(feet.getY(), tick, p -> Perception.isSolidSupport(perception.getObserved(p)));
        BlockPos landing = BlockPos.ofFloored(aim);
        if (oreStep == null || player.isOnGround() && !landing.equals(oreStep)) {
            route.clear();
            replanCooldown = 0;
            oreStep = landing;
        }
        Pathfinder.Goal contact = oreRecovery.contact(aim, this::safeOreStep);
        if (player.isOnGround() && contact.isSatisfied(feet.getX(), feet.getY(), feet.getZ())) {
            route.clear();
            Vec3d center = Vec3d.ofBottomCenter(feet);
            Vec3d point = center.add(Math.clamp(aim.x - center.x, -.2, .2), 0, Math.clamp(aim.z - center.z, -.2, .2));
            if (point.squaredDistanceTo(player.getPos()) > .025) motor.moveToward(point, false, false, true, false);
            oreRecovery.inspect(feet);
        } else {
            if (!route.hasPlan() && player.isOnGround() && scaffoldCount(player) < 4 && stagePassageBlocks(player, tick)) return true;
            var result = navigateToward(player, contact, Pathfinder.Options.access(scaffoldCount(player)), tick);
            if (result == RouteExecutor.Status.RUNNING && route.hasPlan()) return true;
            if (result == RouteExecutor.Status.STUCK) {
                route.clear();
                oreRecovery.routeFailed();
                if (cut != oreRecovery.first()) stopOreStep();
            }
        }
        motor.lookAtPoint(aim.add(0, .15, 0), Motor.LookMode.NORMAL);
        return true;
    }

    private void resetMiningFace() {
        miningFace.clear();
        oreRecovery.clear();
        oreStep = null;
        oreAttempt = null;
        smeltChoreTarget = null;
        minePursuit.reset();
    }

    private void endMiningTask() {
        miningFace.endTask();
        oreStep = null;
        minePursuit.reset();
        smeltChoreTarget = null;
    }

    /** Reconcile the previous vanilla attack before either a drop chase or target revalidation can erase it. */
    private boolean continueMiningFace(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        BlockPos broken = motor.lastBrokenBlock();
        boolean gathering = active != null && active.kind() == TaskKind.GATHER_BLOCK
            && !isStoneRequest(active.target()) && !oreTask();
        if (miningFace.confirm(broken, motor.lastBrokenTick())) {
            rockBrokenCount++;
            if (!gathering && broken.equals(activeTargetBlock)) activeTargetBlock = null;
            if (broken.equals(smeltChoreTarget)) smeltChoreTarget = null;
            if (miningFace.wasOreCut()) {
                oreRecovery.confirm(miningFace.vein(), broken, motor.lastBrokenTick(), oreBeforeCut);
                perception.markOreRetired(broken);
                blacklistedTargets.add(broken);
            }
            if (tracer != null) tracer.event("mining_cut", "pos", broken.toShortString(),
                "block", Registries.BLOCK.getId(motor.lastBrokenState().getBlock()).getPath());
        }
        if (oreRecovery.first() != null) {
            OreRecovery.Cut previous = oreRecovery.first();
            oreRecovery.reconcile(player.getInventory(), player.getPos(), currentTick);
            if (previous != oreRecovery.first()) stopOreStep();
            if (oreRecovery.first() != null) {
                for (ItemEntity item : perception.visibleDrops()) {
                    if (item.squaredDistanceTo(player) <= 64 && !gui.discarded.near(item.getStack().getItem(), item.getBlockPos(), player.age)) {
                        oreRecovery.observe(item.getStack().getItem(), item.getId(), item.getPos(), currentTick);
                    }
                }
            }
        }
        if (miningFace.vein() != null && bestPickaxeTier(player) < miningFace.vein().requiredTier()) {
            miningFace.replacingPick(currentTick);
        }
        miningFace.expire(currentTick);
        if (active != null && (active.kind() == TaskKind.MINE_ORE || active.kind() == TaskKind.GATHER_BLOCK)
                && activeTicks <= maxTaskTicks(active.kind(), perception.isDiagnosticRevealOres())
                && miningExit(player, world, currentTick)) return true;
        if (miningFace.target() == null && miningFace.last() == null && oreRecovery.first() == null) return false;
        if (client.currentScreen != null || !perception.visibleHostiles().isEmpty()
                || player.getHealth() < 13 || player.hurtTime > 0
                || descent != null && descent.isActivelyDescending() || portal != null && portal.isActive()) {
            stopOreStep();
            return false;
        }
        if (!canMineNow(player)) {
            if (oreStep != null && !player.isOnGround() && !player.isTouchingWater() && !player.isInLava()
                    && player.getAir() >= 280) return recoverOre(player, currentTick);
            stopOreStep();
            return false;
        }
        Task next = active != null ? active : queue.peekFirst();
        if (next != null && (next.kind() == TaskKind.BUILD_SHELTER || next.kind() == TaskKind.GATHER_FOOD
                || next.kind() == TaskKind.USE_ITEM || next.kind() == TaskKind.RECOVER_ITEMS)) {
            stopOreStep();
            miningFace.clear();
            return false;
        }
        boolean smelting = active != null && active.kind() == TaskKind.SMELT;
        if (smelting && (!smeltLoaded || smeltCollecting || currentTick >= smeltReadyTick - 140
                || placedFurnacePos == null || placedFurnacePos.getSquaredDistance(player.getBlockPos()) > 12 * 12)) {
            stopOreStep();
            return false;
        }
        if (next != null && next.kind() == TaskKind.CRAFT && (active != null || bestPickaxeTier(player) < 1)) return false;
        if (oreTask() && oreRecovery.first() != null && bestPickaxeTier(player) < 1
                && canCraftStonePickaxeNow(player) && !isLocalTaskOnCooldown(TaskKind.CRAFT, "stone_pickaxe", currentTick)) {
            stopOreStep();
            queueStonePickAndResume(currentTick);
            return true;
        }
        boolean stone = active != null && (active.kind() == TaskKind.MINE_STONE
            || active.kind() == TaskKind.GATHER_BLOCK && isStoneRequest(active.target()));
        int carried = stone ? GuiHands.countStone(player) : 0;
        BlockPos target = miningFace.target();
        if (gathering) {
            if (recoverOre(player, currentTick)) return true;
            if (target == null || !target.equals(activeTargetBlock)) return false;
            tickGatherBlock(player, world, currentTick);
            return true;
        }
        MiningFace.Kind vein = miningFace.vein();
        if (oreTask()) {
            MiningFace.Kind requested = miningKind(requestedOreKind());
            boolean sameSeam = vein == requested && (active.pos() == null || miningFace.connected(active.pos()));
            if (!sameSeam && (target == null || miningFace.targetKind() != requested
                    || active.pos() != null && target.getSquaredDistance(active.pos()) > 3)) {
                return recoverOrFinishOre(player, currentTick);
            }
        }
        if (target != null && miningFace.targetKind().ore()
                && bestPickaxeTier(player) < miningFace.targetKind().requiredTier()) {
            return recoverOrFinishOre(player, currentTick);
        }
        if (target != null && (miningFace.targetKind().ore() || stone && carried < active.count() || smelting)) {
            BlockPos cut = miningFace.cut();
            if (cut != null && !cut.equals(target) && safeMineSite(player, target)
                    && usefulPassageCut(player, world, cut, target)) {
                strikeMineCut(player, target, miningFace.targetKind(), cut, world.getBlockState(cut), "clearing view to mining face");
                return true;
            }
            if ((!miningFace.targetKind().ore() || atOreStance(player, target)) && safeMineSite(player, target) && canAimAt(player, target)
                    && miningKind(world.getBlockState(target)) == miningFace.targetKind()) {
                workMineFace(player, world, target, miningFace.targetKind().ore() ? "mining exposed ore" : "mining stone");
                return true;
            }
            miningFace.abandonTarget();
        }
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
            if (oreRecovery.first() == null && !smelting && stepCloserToVein(player, currentTick)) return true;
        }
        if (recoverOrFinishOre(player, currentTick)) return true;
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
        if (blocker == null || !usefulPassageCut(player, world, blocker, target)) {
            if (target.equals(activeTargetBlock) && active != null
                    && (active.kind() == TaskKind.MINE_ORE || active.kind() == TaskKind.GATHER_BLOCK)
                    && minePursuit.anotherStance(player.getBlockPos())) {
                route.clear();
                return;
            }
            abandonMineTarget(target);
            return;
        }
        BlockState goal = perception.getObserved(target);
        if (goal != null) strikeMineCut(player, target, miningKind(goal), blocker, world.getBlockState(blocker),
            "clearing view to mining face");
    }

    private void workOreChore(ClientPlayerEntity player, ClientWorld world, BlockPos target, String label, int tick) {
        if (canMineNow(player) && atOreStance(player, target)) {
            if (canAimAt(player, target)) workMineFace(player, world, target, label);
            else clearMineOcclusion(player, world, target);
            return;
        }
        if (route.hasPlan() && !route.currentPlan().observedTravel()) route.clear();
        if (!route.hasPlan() && scaffoldCount(player) < 4 && stagePassageBlocks(player, tick)) return;
        var goal = minePursuit.oreStance(target, perception, this::safeOreStep);
        var result = navigateToward(player, goal, Pathfinder.Options.access(scaffoldCount(player)), tick);
        statusText = "approaching exposed ore";
        if (result == RouteExecutor.Status.STUCK) abandonMineTarget(target);
        else if (result == RouteExecutor.Status.COMPLETE && player.isOnGround()) {
            motor.moveToward(Vec3d.ofBottomCenter(player.getBlockPos()), false, false, true, false);
        }
    }

    private void workMineFace(ClientPlayerEntity player, ClientWorld world, BlockPos target, String label) {
        if (!canMineNow(player)) return;
        if (!isSafePassageBlocker(player, world, target)) {
            abandonMineTarget(target);
            return;
        }
        BlockState state = world.getBlockState(target);
        MiningFace.Kind kind = miningKind(state);
        if (kind.ore() && !atOreStance(player, target)) {
            approachMine(player, world, target, false, lastTick);
            return;
        }
        BlockPos cut = target.equals(miningFace.target()) ? miningFace.cut() : null;
        if (cut == null) {
            cut = kind.ore() ? target : findFrontPassageBlocker(player, world, target);
            if (cut == null) cut = target;
        } else if (!target.equals(cut) && !usefulPassageCut(player, world, cut, target)) {
            miningFace.abandonTarget();
            return;
        }
        strikeMineCut(player, target, kind, cut, world.getBlockState(cut), label);
    }

    private void strikeMineCut(ClientPlayerEntity player, BlockPos target, MiningFace.Kind goal,
                               BlockPos cut, BlockState actual, String label) {
        if (!canMineNow(player)) return;
        stopOreStep();
        MiningFace.Kind material = miningKind(actual);
        if (material.ore() && !atOreStance(player, cut)) return;
        if (material.ore() && !cut.equals(miningFace.cut())) oreBeforeCut = GuiHands.countItem(player, OreRecovery.drop(material));
        if (!miningFace.request(target, goal, cut, material, lastTick, motor.breakingProgress())) {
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
            finishCraft(world, currentTick, "completed", (activeTicks == 0 ? "already carrying " : "crafted ") + active.target());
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
            finishCraft(world, currentTick, "completed", (activeTicks == 0 ? "already carrying " : "crafted ") + active.target());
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

    // On the very next tick a reflex can replace the GUI result and eat the output.
    void settleFurnaceJob(ClientPlayerEntity player, int tick) {
        if (active == null || !gui.finishedFurnaceJob()) return;
        if (active.kind() == TaskKind.CAMP && camp.committed()) {
            tickCamp(player, tick);
        } else if (active.kind() == TaskKind.INTERACT_BLOCK && furnacePickup != null) {
            finishFurnacePickup(tick);
        } else if (active.kind() == TaskKind.SMELT) {
            smeltCollecting = false;
            var result = gui.cacheResult();
            if (gui.state() == GuiHands.State.FAILED && ("furnace_load_unavailable".equals(gui.failReason())
                    || "furnace_transfer_unconfirmed".equals(gui.failReason()))) {
                smeltFuelFailed = true; // Reinspect and return any stalled input before giving up.
            }
            gui.acknowledgeDone();
            if (result == null) return; // Load, refuel or interrupted transfer.
            if (!result.empty()) {
                if (result.full()) {
                    var drops = InventoryTriage.chooseSlotsToDiscard(player, goal, 3, gui.discarded);
                    if (startTurnAwayDrop(player, drops)) return;
                }
                finishActive(smeltOutput.collected() > 0 ? "partial" : "failed",
                    "furnace collection incomplete; check inventory space", tick);
                return;
            }
            settleEmptyFurnace(player, tick);
        }
    }

    private void settleEmptyFurnace(ClientPlayerEntity player, int tick) {
        unfinishedSmelts.remove(placedFurnacePos);
        if (!smeltOutput.reconcileEmpty(GuiHands.countItem(player, smeltOutputItem)) || smeltOutput.collected() == 0) {
            if (smeltOwnsFurnace) recoverEmptyFurnace();
            finishActive("failed", smeltFuelFailed ? "insufficient furnace fuel" : "furnace empty; no collection confirmed", tick);
            return;
        }
        int have = smeltOutputCount(player);
        if (smeltOutput.remaining(active.count(), have) == 0 || smeltRecovery || smeltFuelFailed) {
            finishSmelt(have, tick);
            return;
        }
        // A stack-limited load may have left another stack (or another meat) to cook.
        smeltInputItem = resolveSmeltInput(active.target(), player);
        if (smeltInputItem == null || GuiHands.countItem(player, smeltInputItem) == 0) {
            finishSmelt(have, tick);
            return;
        }
        smeltOutputItem = resolveSmeltOutput(smeltInputItem);
    }

    private void tickSmelt(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (gui.finishedFurnaceJob()) {
            settleFurnaceJob(player, currentTick);
            return;
        }
        // An interrupted unload must inspect the same furnace again. Confirmed
        // moves survive that inspection, even if a different GUI job ran meanwhile.
        smeltCollecting = false;
        if (gui.failedFuelCraft()) {
            String reason = gui.failReason();
            gui.acknowledgeDone();
            finishActive("failed", "smelt preparation failed: " + reason, currentTick);
            return;
        } else if (gui.state() == GuiHands.State.DONE || gui.state() == GuiHands.State.FAILED) {
            gui.acknowledgeDone(); // swaps, planks and triage are not furnace evidence
        }

        if (smeltInputItem == null) {
            smeltInputItem = resolveSmeltInput(active.target(), player);
            smeltOutputItem = resolveSmeltOutput(smeltInputItem);
        }
        boolean claimed = unfinishedSmelts.containsKey(placedFurnacePos);
        int needed = claimed ? 1 : smeltOutput.remaining(active.count(), smeltOutputCount(player));
        if (!claimed && needed <= 0) {
            finishActive("completed", "already carrying requested output", currentTick);
            return;
        }
        if (!claimed && (smeltInputItem == null || smeltOutputItem == null || GuiHands.countItem(player, smeltInputItem) == 0)) {
            finishActive("blocked", "missing smelt input for " + active.target(), currentTick);
            return;
        }
        if (!claimed && client.currentScreen == null) {
            int toSmelt = Math.min(GuiHands.countItem(player, smeltInputItem), needed);
            if (GuiHands.needsFuelPlanks(player, smeltInputItem, toSmelt)) {
                gui.startCraft(GuiHands.RecipeId.PLANKS, 1);
                statusText = "crafting planks for furnace fuel";
                return;
            }
        }

        if (smeltPlacementTick >= 0) {
            if (currentTick - smeltPlacementTick < 3) return;
            if (GuiHands.countItem(player, Items.FURNACE) >= smeltFurnacesBefore
                    || !world.getBlockState(placedFurnacePos).isOf(Blocks.FURNACE)) {
                if (currentTick - smeltPlacementTick > 30) finishActive("failed", "furnace placement not confirmed", currentTick);
                return;
            }
            smeltPlacementTick = -1;
            smeltOwnsFurnace = true;
            perception.recordObserved(placedFurnacePos, world.getBlockState(placedFurnacePos), false);
        }
        if (placedFurnacePos == null) {
            BlockPos nearby = findNearbyWorkstation(player, world, Blocks.FURNACE, 14.0);
            if (!unfinishedSmelts.containsKey(nearby)) placedFurnacePos = nearby;
        }
        BlockPos furnace = placedFurnacePos;
        if (furnace == null) {
            if (GuiHands.countFuelUnits(player) == 0) {
                finishActive("failed", "no usable furnace fuel", currentTick);
                return;
            }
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
            smeltFurnacesBefore = GuiHands.countItem(player, Items.FURNACE);
            if (motor.placeBlockAt(spot, slot)) {
                placedFurnacePos = spot;
                smeltPlacementTick = currentTick;
            }
            statusText = "placing furnace";
            return;
        }

        // While smelting: if >7s remain and healthy, do productive nearby work within ~11m of the furnace
        // (mine nearby coal/iron ore, chop nearby logs, or mine nearby stone/widen workspace), then return in time!
        if (smeltCooking(currentTick) && client.currentScreen == null) {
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
            if (!player.isTouchingWater() && player.isOnGround() && !motor.isMining()) smeltWaitTick = currentTick;
            statusText = "waiting for furnace (" + Math.max(0, remTicks / 20) + "s)";
            return;
        }
        smeltChoreTarget = null;

        smeltLoaded = false;
        smeltReadyTick = -1;
        if (!(client.currentScreen instanceof FurnaceScreen screen)) {
            if (client.currentScreen != null) {
                gui.closeOpenScreen();
                return;
            }
            BlockState observed = perception.getObserved(furnace);
            if (observed != null && !observed.isOf(Blocks.FURNACE)) {
                unfinishedSmelts.remove(furnace);
                finishActive("failed", "furnace no longer present", currentTick);
                return;
            }
            if (approachAndInteractWorkstation(player, world, furnace, currentTick, "walking to furnace", "opening furnace")) {
                smeltOpenTick = currentTick;
            }
            return;
        }
        workstationOpenStuckTicks = 0;

        if (smeltOpenTick < 0 || player.currentScreenHandler != screen.getScreenHandler()) {
            gui.closeOpenScreen();
            return;
        }
        var handler = screen.getScreenHandler();
        FurnaceBatch batch = gui.readFurnace(handler);
        if (batch == null) return;
        var action = batch.action(claimed);
        if (batch.raw() > 0 && !handler.getSlot(0).getStack().isOf(smeltInputItem)
                || batch.cooked() > 0 && !handler.getSlot(2).getStack().isOf(smeltOutputItem)
                || action == FurnaceBatch.Action.OCCUPIED || !claimed && handler.getSlot(1).hasStack()) {
            gui.closeOpenScreen();
            finishActive("failed", "furnace contains a different batch", currentTick);
            return;
        }
        // The opening slot packet can briefly precede the flame/cooking properties.
        if (action == FurnaceBatch.Action.REFUEL && currentTick - smeltOpenTick < 4) return;
        if (action == FurnaceBatch.Action.SYNC) {
            if (currentTick - smeltOpenTick > 30) {
                gui.closeOpenScreen();
                finishActive("failed", "furnace cooking progress unconfirmed", currentTick);
            }
            return;
        }
        if (action == FurnaceBatch.Action.CHECK_LATER) {
            smeltFuelFailed = false;
            smeltLoaded = true;
            smeltReadyTick = currentTick + batch.nextCheckTicks();
            smeltOpenTick = -1;
            gui.closeOpenScreen();
            statusText = "smelting " + batch.raw() + " remaining";
            return;
        }
        if (action == FurnaceBatch.Action.LOAD || action == FurnaceBatch.Action.REFUEL && !smeltFuelFailed) {
            if (gui.startFurnaceLoad(smeltInputItem, Math.max(1, needed), true)) {
                unfinishedSmelts.put(furnace, new SmeltClaim(active.target(), active.count(), smeltInputItem, smeltOutputItem, smeltOwnsFurnace));
                statusText = action == FurnaceBatch.Action.REFUEL ? "refueling furnace" : "loading furnace";
            }
            return;
        }
        if (action == FurnaceBatch.Action.EMPTY && !handler.getSlot(1).hasStack()) {
            gui.closeOpenScreen();
            settleEmptyFurnace(player, currentTick);
            return;
        }
        // Only withdraw unfinished input if the fire really stalled and refueling failed.
        smeltFuelFailed |= batch.raw() > 0;
        smeltCollecting = gui.startFurnaceUnload(smeltOutput);
        if (smeltCollecting) {
            smeltOutput.expect(batch.cooked(), GuiHands.countItem(player, smeltOutputItem));
            if (isMeatSmeltTarget(active.target())) smeltOutput.countMeals(smeltOutputCount(player));
        }
        smeltOpenTick = -1;
        statusText = "collecting furnace contents";
    }

    private int smeltOutputCount(ClientPlayerEntity player) {
        String target = active.target() == null ? "" : active.target().toLowerCase().replace("minecraft:", "").trim();
        if (target.equals("raw_meat") || target.equals("meat") || target.equals("food")) return countCookedMeat(player);
        return smeltOutputItem == null ? 0 : GuiHands.countItem(player, smeltOutputItem);
    }

    private void recoverEmptyFurnace() {
        beginRecovery(placedFurnacePos, Items.FURNACE);
    }

    private void finishSmelt(int have, int tick) {
        if (smeltOwnsFurnace) recoverEmptyFurnace();
        String outcome = smeltOutput.remaining(active.count(), have) == 0 ? "completed" : "partial";
        finishActive(outcome, "furnace emptied; collected " + smeltOutput.collected()
            + ", carrying " + have + " of " + active.count() + " requested", tick);
    }

    private boolean tryFloatingMeal(ClientPlayerEntity player, int tick) {
        if (active == null || active.kind() != TaskKind.GATHER_FOOD && !FoodRecovery.hunt(active)
                || player.getAir() < 260 || player.isSubmergedInWater() || !player.isTouchingWater() && !player.isOnGround()
                || shoreExit.active() || !perception.visibleHostiles().isEmpty() || perception.hasIncomingArrow()) return false;
        for (ItemEntity item : perception.visibleDrops()) {
            if (item.squaredDistanceTo(player) > 12 || ignoredDrops.contains(item.getId())
                    || !edibleDrop(player, item)) continue;
            BlockPos water = item.getBlockPos();
            if (channelCell(water) != ShoreExit.Cell.WATER) water = water.down();
            if (behindRetreat(player.getBlockPos(), water) || !FoodRecovery.floatingReach(player.getPos(), item.getPos(), water, this::channelCell)
                    || shoreExit.findBank(water, tick, waterBearing(player), this::channelCell) == null) continue;
            if (dropChaseCounts.merge(item.getId(), 1, Integer::sum) > 45) {
                ignoredDrops.add(item.getId());
                continue;
            }
            route.clear();
            if (player.distanceTo(item) > .65) motor.moveToward(item.getPos(), false, player.isTouchingWater(), false, true);
            else if (player.isTouchingWater()) motor.requestJump();
            statusText = "retrieving food at the waterline";
            return true;
        }
        return false;
    }

    private boolean edibleDrop(ClientPlayerEntity player, ItemEntity item) {
        ItemStack stack = item.getStack();
        BlockPos p = item.getBlockPos();
        return !stack.isOf(Items.ROTTEN_FLESH) && Motor.foodScore(stack, true) > 0 && canPickUp(player, stack)
            && !gui.discarded.near(stack.getItem(), p, player.age) && !perception.isNearKnownLava(p.getX(), p.getY(), p.getZ());
    }

    /** Extend the ordinary nearby pickup to visible food farther away, including drops beside thorns. */
    private boolean gatherFoodDrop(ClientPlayerEntity player, int tick) {
        for (ItemEntity item : perception.visibleDrops()) {
            if (ignoredDrops.contains(item.getId()) || !edibleDrop(player, item)) continue;
            BlockPos p = item.getBlockPos();
            if (behindRetreat(player.getBlockPos(), p)) continue;
            BlockState state = perception.getObserved(p);
            if (state != null && state.isOf(Blocks.SWEET_BERRY_BUSH)) {
                BlockPos edge = null;
                for (Direction side : Direction.Type.HORIZONTAL) {
                    BlockPos next = p.offset(side);
                    if (dryMiningRim(next) && (edge == null || next.getSquaredDistance(player.getBlockPos()) < edge.getSquaredDistance(player.getBlockPos()))) edge = next;
                }
                if (edge == null) continue;
                p = edge;
            } else if (!dryMiningRim(p)) continue;
            if (!foodRecovery.pursueDrop(item.getId(), tick)) {
                ignoredDrops.add(item.getId());
                route.clear();
                continue;
            }
            if (!p.equals(activeTargetBlock)) {
                route.clear();
                activeTargetBlock = p;
            }
            var st = navigateToward(player, Pathfinder.Goal.near(p, .5),
                Pathfinder.Options.travel(scaffoldCount(player), player.getHealth() > 10f), tick);
            if (st == RouteExecutor.Status.STUCK) {
                ignoredDrops.add(item.getId());
                route.clear();
                continue;
            }
            statusText = "collecting visible food";
            return true;
        }
        return false;
    }

    private boolean harvestForage(ClientPlayerEntity player, ClientWorld world, int tick) {
        var plants = perception.observedForage();
        BlockPos pos = activeTargetBlock != null && plants.contains(activeTargetBlock) && !blacklistedTargets.contains(activeTargetBlock)
            ? activeTargetBlock : perception.nearestObserved(plants, player.getBlockPos(), 24, blacklistedTargets);
        if (pos == null) return false;
        if (!pos.equals(activeTargetBlock)) {
            activeTargetBlock = pos;
            route.clear();
        }
        BlockState plant = perception.getObserved(pos);
        if (plant != null && Perception.ripeForage(plant) && !behindRetreat(player.getBlockPos(), pos)
                && !perception.isNearKnownLava(pos.getX(), pos.getY(), pos.getZ())) {
            if (canAimAt(player, pos)) {
                BlockState seen = world.getBlockState(pos);
                if (seen.isOf(plant.getBlock()) && Perception.ripeForage(seen)) {
                    if (seen.isOf(Blocks.SWEET_BERRY_BUSH) || seen.isOf(Blocks.CAVE_VINES) || seen.isOf(Blocks.CAVE_VINES_PLANT)) {
                        if (motor.interactBlock(pos)) blacklistedTargets.add(pos);
                        statusText = "harvesting ripe berries";
                        return true;
                    }
                    if (safeMineSite(player, pos)) {
                        motor.mineBlock(pos, false);
                        statusText = "harvesting ripe produce";
                        return true;
                    }
                }
            } else {
                var st = navigateToward(player, Pathfinder.Goal.interactReach(pos, 3.0),
                    Pathfinder.Options.travel(scaffoldCount(player), player.getHealth() > 10f), tick);
                statusText = "approaching ripe food";
                if (st == RouteExecutor.Status.RUNNING || st == RouteExecutor.Status.COMPLETE
                        && handleOccludedTargetComplete(player, world, pos, false, "clearing view to ripe food")) return true;
            }
        }
        blacklistedTargets.add(pos);
        activeTargetBlock = null;
        route.clear();
        return false;
    }

    private boolean foodRecoveryCommitted() {
        return foodRecovery.committed(active, lastTick);
    }

    /** Called at the safe work boundary, not from combat or in the middle of a paid action. */
    private Task foodRecoveryTask(ClientPlayerEntity player, ClientWorld world, int tick) {
        float hp = player.getHealth();
        int hunger = player.getHungerManager().getFoodLevel();
        if (!FoodRecovery.needed(hp, hunger)) return null;
        Task work = active != null ? active : queue.peekFirst();
        Task next = queue.peekFirst();
        if (active == null && next != null) {
            var it = queue.iterator();
            it.next();
            next = it.hasNext() ? it.next() : null;
        }
        if (FoodRecovery.alternative(work, next) || work != null && work.kind() == TaskKind.CRAFT
                && "local".equals(work.source()) && "stone_pickaxe".equals(work.target())) return null;
        int ready = GuiHands.countEdibleFood(player, false);
        if (ready > 0) return null;
        int raw = countRawMeat(player);
        if (raw > 0) {
            // prepareWorkstation may have inserted stone and a table/furnace before this smelt.
            if (work != null && (work.kind() == TaskKind.MINE_STONE && next != null && "furnace".equals(next.target())
                    || work.kind() == TaskKind.GATHER_WOOD && GuiHands.countFuelUnits(player) == 0
                    || work.kind() == TaskKind.CRAFT && ("furnace".equals(work.target()) || "crafting_table".equals(work.target()))
                    || work.kind() == TaskKind.MINE_ORE && "coal".equals(work.target()) && GuiHands.countFuelUnits(player) == 0)) {
                return null;
            }
            Task prep = prepareMeal(player, world, tick, raw, true);
            if (work != null && prep != null && prep.kind() == TaskKind.GATHER_WOOD && work.kind() == prep.kind()) return null;
            if (prep != null) return foodRecovery.commit(prep, tick);
        }
        boolean sighting = foodInSight(player, tick);
        if (!foodRecovery.shouldSearch(tick, hp, hunger, ready, sighting)
                || !sighting && (!net.minecraft.world.World.OVERWORLD.equals(world.getRegistryKey())
                    || isLocalTaskOnCooldown(TaskKind.GATHER_FOOD, "food", tick))) return null;
        return foodRecovery.commit(localTask(TaskKind.GATHER_FOOD, "food", 2, null), tick);
    }

    private boolean foodInSight(ClientPlayerEntity player, int tick) {
        if (hunt.committed(tick) || perception.nearestObserved(perception.observedForage(),
                player.getBlockPos(), 24, blacklistedTargets) != null) return true;
        for (LivingEntity animal : perception.visibleLiving()) {
            if (!hunt.accepts(animal.getId(), tick)) continue;
            if (Perception.isFoodAnimal(animal) || animal.squaredDistanceTo(player) <= 100
                    && FoodRecovery.fishing(Registries.ENTITY_TYPE.getId(animal.getType()).getPath())) return true;
        }
        for (ItemEntity item : perception.visibleDrops()) {
            if (!ignoredDrops.contains(item.getId()) && edibleDrop(player, item)) return true;
        }
        return false;
    }

    private Task prepareMeal(ClientPlayerEntity player, ClientWorld world, int tick, int raw, boolean urgent) {
        if (isLocalTaskOnCooldown(TaskKind.SMELT, "raw_meat", tick) || !player.isOnGround()
                || player.isTouchingWater() || !dryMiningRim(player.getBlockPos())) return null;
        boolean furnace = GuiHands.countItem(player, Items.FURNACE) > 0
            || findNearbyWorkstation(player, world, Blocks.FURNACE, 12) != null;
        boolean make = !furnace && !isLocalTaskOnCooldown(TaskKind.CRAFT, "furnace", tick)
            && (GuiHands.countStone(player) >= 8 || hasAnyPickaxe(player)
                && !isLocalTaskOnCooldown(TaskKind.MINE_STONE, "stone", tick)
                && perception.nearestObserved(perception.observedStone(), player.getBlockPos(), 8, blacklistedTargets) != null);
        boolean table = furnace || GuiHands.countItem(player, Items.CRAFTING_TABLE) > 0
            || findNearbyWorkstation(player, world, Blocks.CRAFTING_TABLE, 10) != null;
        int logs = GuiHands.countLogs(player);
        var prep = FoodRecovery.prepare(furnace, make, table, GuiHands.countPlanks(player), logs,
            GuiHands.countFuelUnits(player), urgent && !isLocalTaskOnCooldown(TaskKind.GATHER_WOOD, "logs", tick));
        return switch (prep) {
            case NONE -> null;
            case FUEL -> localTask(TaskKind.GATHER_WOOD, "logs", logs + 1, null);
            // Collect the first meal promptly. Cooking a whole herd before taking a bite can take a minute.
            case COOK -> localTask(TaskKind.SMELT, "raw_meat", countCookedMeat(player) + (urgent ? 1 : Math.min(raw, 6)), null);
        };
    }

    private void tickGatherFood(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        int raw = countRawMeat(player);
        int ready = GuiHands.countEdibleFood(player, false);
        int hunger = player.getHungerManager().getFoodLevel();
        boolean urgent = ready == 0 && FoodRecovery.needed(player.getHealth(), hunger);
        boolean stocked = ready + raw >= Math.max(2, active.count());
        if (foodRecovery.owns(active) && !urgent) {
            hunt.release();
            finishActive("completed", "no longer short of a recovery meal", currentTick);
            return;
        }
        if (raw > 0 && (urgent || stocked || ready == 0 && hunger < 17 && !hunt.committed(currentTick))) {
            Task next = queue.peekFirst();
            Item meat = FoodRecovery.cooking(next) ? resolveSmeltInput(next.target(), player) : null;
            boolean queued = meat != null && GuiHands.countItem(player, meat) > 0;
            Task prep = queued ? null : prepareMeal(player, world, currentTick, raw, urgent);
            if (queued || prep != null) {
                if (prep != null) queue.addFirst(urgent ? foodRecovery.commit(prep, currentTick) : prep);
                hunt.release();
                finishActive(stocked ? "completed" : "partial", "preparing the catch before hunting further", currentTick);
                return;
            }
        }
        if (stocked && !urgent) {
            hunt.release();
            finishActive("completed", "gathered food", currentTick);
            return;
        }

        if (tryFloatingMeal(player, currentTick) || gatherFoodDrop(player, currentTick)) return;
        if (hunt.tracking() && pursueFood(player, world, currentTick, null, false)) return;
        if (harvestForage(player, world, currentTick) || pursueFood(player, world, currentTick, null, false)) return;

        boolean underground = isUndergroundOrRoofed(player, world);
        if (!net.minecraft.world.World.OVERWORLD.equals(world.getRegistryKey())
                || effectiveActiveTicks(activeTicks, climbTicksSpent) > (underground ? 750 : 500)) {
            foodRecovery.exhausted(currentTick);
            finishActive("partial", underground ? "still underground while looking for food" : "no nearby food found", currentTick);
            return;
        }
        if (underground) climbToSurface(player, world, currentTick, "climbing to surface to find food");
        else exploreForResources(player, world, currentTick, "looking for food");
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
        // A pass-by scoop never starts a water search or replaces the model's food order.
        if ((k == TaskKind.GATHER_FOOD || eligibleTask && waterSearch.scoopTarget() != null)
                && tryPassByWater(player, world, currentTick)) return true;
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

        if (waterSearch.scoopTarget() == null && tryPassByWater(player, world, currentTick)) return true;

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
        return pickTier >= 1 && GuiHands.countItem(player, Items.COAL) < 12
            ? reachableOre(player, world, MiningFace.Kind.COAL, false, null) : null;
    }

    private boolean tryPassByWater(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (waterFillCooldownTicks > 0 || pouredWater != null || perception.observedWater().isEmpty()
                || !player.isOnGround() || player.isTouchingWater() || player.isInLava() || player.isOnFire()
                || player.getHealth() < 13 || player.getHungerManager().getFoodLevel() <= 10
                || client.currentScreen != null || gui.isBusy() || player.isUsingItem() || motor.isMining()
                || route.isMidPillar() || descent.isActivelyDescending() || hunt.tracking()
                || miningFace.awaitingDrop(tick) || miningFace.working(tick)
                || !perception.visibleHostiles().isEmpty() || perception.hasIncomingArrow()
                || tick - perception.lastAttackTick() < 40 || reflexes.flood.near(player.getBlockPos())) return false;
        if (active.kind() == TaskKind.GATHER_FOOD && (!perception.visibleFoodAnimals().isEmpty()
                || perception.nearestObserved(perception.observedBerries(), player.getBlockPos(), 20, blacklistedTargets) != null)) return false;
        int buckets = GuiHands.countItem(player, Items.BUCKET);
        if (buckets == 0 || GuiHands.countItem(player, Items.WATER_BUCKET) > 0
                || buckets > 1 && InventoryTriage.freeSlots(player) == 0 || WaterSearch.reserved(queue)
                || !perception.occludedHostiles().isEmpty() || Pathfinder.besideCliff(perception, player.getBlockPos())) return false;
        var water = findArmReachStillWater(player, world, tick);
        if (water == null) return false;
        scoopWater(water, buckets, tick, false);
        return true;
    }

    private void scoopWater(WaterSearch.Contact contact, int buckets, int tick, boolean explicit) {
        BlockPos water = contact.cell();
        if (!water.equals(waterSearch.scoopTarget())) waterFillAimStableTicks = waterFillStuckTicks = 0;
        int slot = motor.findHotbarItem(Items.BUCKET);
        if (waterSearch.swapPending()) gui.acknowledgeDone();
        var action = waterSearch.prepareScoop(water, slot);
        if (action == WaterSearch.Scoop.SWAP) {
            gui.startHotbarSwap(stack -> stack.isOf(Items.BUCKET));
            statusText = "moving bucket to hotbar";
            return;
        }
        if (action == WaterSearch.Scoop.FAILED) {
            if (explicit) finishActive("failed", "could not move empty bucket to hotbar", tick);
            else {
                waterSearch.endTask();
                waterFillCooldownTicks = 120;
            }
            return;
        }
        statusText = explicit ? "filling water bucket" : "scooping nearby water into bucket";
        motor.lookAtPoint(contact.point(), Motor.LookMode.FINE);
        if (motor.currentAimErrorDeg() > 2.2) waterFillAimStableTicks = 0;
        else if (++waterFillAimStableTicks >= 2 && motor.useBucket(slot, water)) {
            if (explicit) pendingUse = new ItemUse(Items.BUCKET, buckets, 0, -1, Items.WATER_BUCKET, 0, water, tick);
            else {
                waterSearch.endTask();
                waterFillCooldownTicks = 20;
                if (tracer != null) tracer.event("bucket_attempt", "kind", "water_bucket", "pos", water.toShortString());
            }
            return;
        }
        if (++waterFillStuckTicks > 45) {
            waterSearch.reject(water, tick);
            waterFillStuckTicks = waterFillAimStableTicks = 0;
            if (!explicit) waterFillCooldownTicks = 120;
        }
    }

    private WaterSearch.Contact findArmReachStillWater(ClientPlayerEntity player, ClientWorld world, int tick) {
        Vec3d eye = player.getEyePos();
        if (pouredWater != null && waterSearch.canScoop(pouredWater, tick)) {
            var contact = waterContact(player, world, eye, pouredWater);
            if (contact != null) return contact;
        }
        BlockPos locked = waterSearch.scoopTarget();
        if (locked != null && WaterSearch.source(perception.getObserved(locked))) {
            var contact = waterContact(player, world, eye, locked);
            if (contact != null) return contact;
        }
        // A fill order wants water, not a particular pool. Prefer an actual item-use ray
        // here over walking to a coordinate supplied several seconds ago.
        WaterSearch.Contact best = null;
        double bestSq = WaterSearch.PROBE_RANGE_SQ;
        for (BlockPos w : perception.observedWater()) {
            double d = eye.squaredDistanceTo(w.getX() + 0.5, w.getY() + 0.85, w.getZ() + 0.5);
            if (d >= bestSq || w.equals(pouredWater) || w.equals(locked)
                    || !WaterSearch.source(perception.getObserved(w)) || !waterSearch.canScoop(w, tick)) continue;
            var contact = waterContact(player, world, eye, w);
            if (contact == null) continue;
            bestSq = d;
            best = contact;
        }
        return best;
    }

    private static WaterSearch.Contact waterContact(ClientPlayerEntity player, ClientWorld world, Vec3d eye, BlockPos pos) {
        return WaterSearch.contact(eye, pos, point -> sourceHit(player, world, eye, pos, Blocks.WATER, point));
    }

    private static boolean reachableSource(ClientPlayerEntity player, ClientWorld world, Vec3d eye, BlockPos pos, Block fluid) {
        return sourceHit(player, world, eye, pos, fluid, WaterSearch.aim(pos));
    }

    private static boolean sourceHit(ClientPlayerEntity player, ClientWorld world, Vec3d eye, BlockPos pos, Block fluid, Vec3d aim) {
        if (eye.squaredDistanceTo(aim) > Motor.REACH_SQ) return false;
        var hit = world.raycast(new net.minecraft.world.RaycastContext(eye, aim,
            net.minecraft.world.RaycastContext.ShapeType.OUTLINE, net.minecraft.world.RaycastContext.FluidHandling.SOURCE_ONLY, player));
        return hit.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK && hit.getBlockPos().equals(pos)
            && world.getBlockState(pos).isOf(fluid) && world.getFluidState(pos).isStill();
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
        if (activeTicks > 10 && tryStartCaveSafeDescent(player, world, targetY)) return;
        if (isWetSurfaceSpot(player, world)) {
            clearRouteForExplore();
            exploreForResources(player, world, currentTick, "moving to dry land before descending");
            return;
        }
        // If digging down breaks into (or is right beside) an open natural cave/ravine with unvisited passages,
        // visible cave light, or lava, IMMEDIATELY stop burying through solid stone and explore the natural cave!
        BlockPos feet = player.getBlockPos();
        if (caves != null && activeTicks > 20 && world.getLightLevel(net.minecraft.world.LightType.SKY, feet) <= 6) {
            BlockPos glow = caves.nearbyGlow(perception.observedCaveLights(), feet, blacklistedTargets);
            BlockPos nearLava = perception.nearestObserved(perception.observedLava(), feet, 32.0, null);
            int openFrontiers = caves.countNearbyUnvisitedFrontiers(perception, feet, 34.0);
            boolean canEnter = caves.canBreakIntoCave(currentTick);
            CaveExplorer.Entrance nearRavine = canEnter ? caves.pickBestSurfaceEntrance(feet) : null;
            boolean closeUnexploredRavine = nearRavine != null && nearRavine.ravineLike
                && nearRavine.pos.getSquaredDistance(feet) <= 28.0 * 28.0
                && nearRavine.minSeenY < feet.getY() - 3;
            boolean hasUnvisitedGlow = glow != null;
            if (caves.readyForLead(feet, currentTick)
                    && shouldBreakIntoOpenCaveFromDigDown(hasUnvisitedGlow, nearLava != null, openFrontiers, canEnter, closeUnexploredRavine)
                    && (hasUnvisitedGlow || closeUnexploredRavine
                        || caves.selectBestCaveFrontier(perception, feet, player.getYaw(), targetY) != null)) {
                if (closeUnexploredRavine && openFrontiers < 4) {
                    caves.beginApproachEntrance(nearRavine, currentTick);
                } else {
                    caves.beginExploringCave(feet, currentTick, true);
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
    SurfaceCourse.Snapshot surfaceCourse() { return course.snapshot(); }
    boolean circlingOnSurface(int tick) { return course.loopDetected(tick); }

    private void noteFailedBank(ClientPlayerEntity player, double failedBearingRadians, int tick, String reason) {
        course.failedBank(player.getPos(), failedBearingRadians, tick, reason);
        route.clear();
        sideStepUntil = overlandDetourUntil = replanCooldown = 0;
        if (tracer != null) tracer.event("crossing_failed", "reason", reason, "bank", player.getBlockPos().toShortString());
    }


    private void resetSurfaceWork() {
        flintClaim = workstationClaim = null;
        lastGravelCut = -100;
        course.reset();
        passage.reset();
        passagePlan = null;
        rimProbe = null;
        nextPassageTick = nextBlockSwap = 0;
        foodRecovery.reset();
        workHistory.clear();
        shoreExit = new ShoreExit();
        crossing = new BoatCrossing();
        crossingRequest = null;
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
        // Only model-free play chooses between land and caves here.
        boolean caveLead = isUndergroundOrRoofed(player, client.world) || hasNearbyLavaSources(player, 4)
            || caves.pickBestSurfaceEntrance(player.getBlockPos()) != null || course.loopDetected(lastTick)
            || survey.snapshot().phase().equals("impasse");
        return caveLead ? localTask(TaskKind.EXPLORE_CAVE, "lava", -54, null)
            : localTask(TaskKind.EXPLORE, "lava", 0, null);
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
        if (TaskPolicy.lavaSurvey(task)) {
            survey.request(task.count(), player.getPos(), task.pos());
            if (survey.hasBearing()) {
                exploreHeadingRad = surfaceMacroHeadingRad = course.bearingOr(survey.bearing());
                surfaceMacroHeadingSet = true;
            }
        } else {
            survey.pause();
        }
        return task;
    }

    private boolean preserveSurfaceWork(Task incoming, int tick) {
        if (active == null || client.player == null || client.player.getHealth() <= 8) return false;
        if (!hunt.committed(tick)) return false;
        boolean travel = switch (incoming.kind()) {
            case DESCEND_DROP, EXPLORE, EXPLORE_CAVE, NAVIGATE, DIG_DOWN -> true;
            default -> false;
        };
        if (travel && incoming.kind() == TaskKind.DESCEND_DROP) outdatedDrop = incoming;
        return travel;
    }

    private boolean tickSurfaceTravel(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (descent != null && descent.isActivelyDescending()) return false;
        if (active == outdatedDrop) {
            outdatedDrop = null;
            finishActive("partial", "old overlook no longer applies after pursuing food", tick);
            return true;
        }
        if (!overlandWaypoint && active.kind() != TaskKind.EXPLORE) return false;
        if (TaskPolicy.lavaSurvey(active)) {
            boolean underground = isUndergroundOrRoofed(player, world);
            boolean land = !underground && !player.isTouchingWater() && !player.isInLava() && !player.hasVehicle();
            if (land && !survey.hasBearing()) {
                double preferred = surfaceMacroHeadingSet ? surfaceMacroHeadingRad : Math.toRadians(player.getYaw() + 90);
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
            if (survey.reached()) {
                finishActive("completed", "reached requested survey distance: " + survey.snapshot().netBlocks() + " net blocks", tick);
                return true;
            }
            if (hasNearbyLavaSources(player, 4) && surveyLavaRim(player, tick, underground)) return true;
        }
        if (course.takeImpasse()) {
            if (TaskPolicy.lavaSurvey(active)) survey.blocked();
            finishActive("partial", "surface route exhausted: " + course.snapshot().reason(), tick);
            return true;
        }
        if (!overlandWaypoint) return false;
        BlockPos dest = active.pos();
        double range = active.count() > 0 ? Math.max(1.5, active.count()) : 2.5;
        if (player.getBlockPos().getSquaredDistance(dest) <= range * range) {
            finishActive("completed", "arrived at surface destination", tick);
            return true;
        }
        boolean distant = Math.hypot(dest.getX() - player.getX(), dest.getZ() - player.getZ()) > range + 8;
        if (!distant && !player.isTouchingWater()) {
            tickNavigate(player, world, tick);
            return true;
        }
        if (tick < overlandDetourUntil || player.isTouchingWater() || canopyExit != null
                || onTreeCanopy(player, world)) {
            exploreForResources(player, world, tick, "skirting terrain toward surface waypoint");
            return true;
        }
        double direct = Math.atan2(dest.getZ() - player.getZ(), dest.getX() - player.getX());
        if (tryBoatCrossing(player, world, tick, course.bearingOr(direct))) return true;
        Pathfinder.Goal waypoint = Pathfinder.Goal.nearXZ(dest.getX(), dest.getZ(), range);
        RouteExecutor.Status st = navigateToward(player, waypoint, Pathfinder.Options.travel(scaffoldCount(player), player.getHealth() > 10), tick);
        statusText = "walking overland to " + dest.toShortString();
        if (st == RouteExecutor.Status.STUCK || st == RouteExecutor.Status.COMPLETE) {
            route.clear();
            exploreHeadingRad = pickBestDryHeading(player, world, course.bearingOr(direct), true, true);
            overlandDetourUntil = tick + 35;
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
        if (tickCaveDescent(player, world, currentTick)) return;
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
            tickCaveSearch(player, world, "lava", active.count() != 0 ? active.count() : -54, currentTick);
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
        tickCaveSearch(player, world, oreKind.name().toLowerCase(java.util.Locale.ROOT), targetY, currentTick);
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

    private boolean tickCaveDescent(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (descent == null || !descent.isActivelyDescending()) return false;
        SafeDescent.RunStatus result = descent.tickActiveDescent(player, world, tick);
        statusText = descent.statusText();
        if (result != SafeDescent.RunStatus.RUNNING) {
            boolean landed = result == SafeDescent.RunStatus.COMPLETED;
            safeDescentCooldownUntilTick = tick + (landed ? 80 : 300);
            if (!landed && caves != null) {
                caves.markFrontierUnreachable(caves.activeFrontier());
                caves.markFrontierUnreachable(caveLightTarget);
                caves.finishCaveIntoDeepMine(perception, player.getBlockPos(), tick);
                caveLightTarget = null;
                route.clearStairHint();
            }
            route.clear();
        }
        return true;
    }

    private void tickCaveSearch(ClientPlayerEntity player, ClientWorld world,
                                String purpose, int targetY, int currentTick) {
        if (tickCaveDescent(player, world, currentTick)) return;
        if (caves == null) {
            tickDescentAndBranchMine(player, world, purpose, targetY, currentTick);
            return;
        }
        BlockPos feet = player.getBlockPos();
        int skyLight = world.getLightLevel(net.minecraft.world.LightType.SKY, feet);
        boolean insideCave = CaveExplorer.isInsideNaturalCave(feet.getY(), skyLight, hasRockRoofAbove(world, feet));

        caves.trackSearchProgress(feet, route.blocksBrokenCount());
        if (caves.takeSearchBlockage()) {
            caves.finishCaveIntoDeepMine(perception, feet, currentTick);
            route.clearStairHint();
            branchDirIndex = (branchDirIndex + 1) & 3;
            finishActive("partial", "no safe progress from y=" + feet.getY() + " seeking " + purpose, currentTick);
            return;
        }
        if (caves.searchStalled() && caves.mode() != CaveExplorer.Mode.DEEP_BRANCH_MINE) {
            caves.markFrontierUnreachable(caves.activeFrontier());
            caves.markFrontierUnreachable(caveLightTarget);
            caveLightTarget = null;
            caves.finishCaveIntoDeepMine(perception, feet, currentTick);
            route.clear();
            route.clearStairHint();
            replanCooldown = 0;
        }

        // 1. Opportunistically mine close visible useful coal or iron inside a cave so shallow caves still pay off!
        if (insideCave && caves.mode() == CaveExplorer.Mode.EXPLORING_CAVE) {
            BlockPos bonusOre = findOpportunisticCaveOre(player, purpose);
            if (bonusOre != null) {
                workOreChore(player, world, bonusOre, "mining exposed cave ore", currentTick);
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

                Pathfinder.Options opts = Pathfinder.Options.travel(scaffoldCount(player), player.getHealth() > 10f);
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
                BlockPos visibleGlow = caves.nearbyGlow(perception.observedCaveLights(), feet, blacklistedTargets);
                if (caveLightTarget != null) {
                    if (caves.isVisitedOrUnreachable(caveLightTarget) || blacklistedTargets.contains(caveLightTarget)
                            || feet.getSquaredDistance(caveLightTarget) <= 4.5 * 4.5
                            || feet.getSquaredDistance(caveLightTarget) > 32 * 32) {
                        caves.markFrontierUnreachable(caveLightTarget);
                        caveLightTarget = null;
                        caveLightTargetTicks = 0;
                        route.clear();
                        caves.beginGlance(player.getYaw(), 10);
                    }
                }
                if (caveLightTarget == null && visibleGlow != null && caves.activeFrontier() == null) {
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
                } else if (frontier != null && !frontier.equals(caves.observedTread(perception, frontier))) {
                    caves.markFrontierUnreachable(frontier);
                    frontier = null;
                    route.clear();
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
                if (verdict != CaveExplorer.CaveVerdict.CONTINUE_EXPLORING || frontier == null) {
                    route.clear();
                    replanCooldown = 0;
                    if (verdict == CaveExplorer.CaveVerdict.EXIT_SHALLOW_CAVE && feet.getY() >= 54
                            && caves.exhaustedCaveCount() < 2 && !SurfaceSurvey.lava(purpose)) {
                        caves.markCavePocketExhausted(perception.observedCaveSights(), feet, currentTick);
                        exitCaveTicks = 0;
                        caves.setMode(CaveExplorer.Mode.EXITING_SHALLOW_CAVE, currentTick);
                        statusText = "leaving shallow dead-end cave";
                    } else {
                        caves.finishCaveIntoDeepMine(perception, feet, currentTick);
                        tickDescentAndBranchMine(player, world, purpose, targetY, currentTick);
                    }
                    return;
                }

                int fTicks = caves.incrementFrontierTicks();
                RouteExecutor.Status st = navigateWalkFirstInOpenCave(player, Pathfinder.Goal.near(frontier, 2.2), currentTick);
                statusText = "exploring cave toward y=" + frontier.getY() + " (" + purpose + ")";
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
                if (insideCave && caves.readyForLead(feet, currentTick)
                        && !caves.isNearExhaustedEntrance(feet, 18.0)) {
                    caves.beginExploringCave(feet, currentTick, feet.getY() < 54);
                    caves.beginGlance(player.getYaw(), 10);
                    route.clear();
                    return;
                }
                CaveExplorer.Entrance ent = insideCave ? null : caves.pickBestSurfaceEntrance(feet);
                if (ent != null) {
                    caves.beginApproachEntrance(ent, currentTick);
                    route.clear();
                    statusText = ent.ravineLike ? "spotted ravine!" : "spotted cave mouth!";
                    return;
                }
                if (insideCave || SurfaceSurvey.lava(purpose)) {
                    caves.setMode(CaveExplorer.Mode.DEEP_BRANCH_MINE, currentTick);
                    route.clear();
                    tickDescentAndBranchMine(player, world, purpose, targetY, currentTick);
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
                // Reopen only on an actionable lead, not a count of still-visible air cells.
                boolean atDepth = feet.getY() <= targetY + 3 && feet.getY() >= targetY - 4;
                if (!caves.searchStalled() && caves.readyForLead(feet, currentTick)
                        && (currentTick % 8 == 0 || !route.hasPlan() || atDepth && branchWaypoint == null)) {
                    if (tryStartCaveSafeDescent(player, world, targetY)) return;
                    BlockPos glow = caves.nearbyGlow(perception.observedCaveLights(), feet, blacklistedTargets);
                    BlockPos passage = glow == null ? caves.selectBestCaveFrontier(perception, feet, player.getYaw(),
                        targetY, perception.recentLavaAudioBearing(currentTick), null) : null;
                    if (glow != null || passage != null) {
                        caves.beginExploringCave(feet, currentTick, true);
                        caves.setActiveFrontier(passage);
                        route.clear();
                        statusText = glow != null ? "spotted cave light; exploring cavern" : "broke into cave; exploring passages";
                        return;
                    }
                    if (!insideCave) {
                        CaveExplorer.Entrance ent = caves.pickBestSurfaceEntrance(feet);
                        if (ent != null && ent.pos.getSquaredDistance(feet) <= 44 * 44 && ent.minSeenY < feet.getY() - 2) {
                            caves.beginApproachEntrance(ent, currentTick);
                            route.clear();
                            statusText = "approaching newly seen cave";
                            return;
                        }
                    }
                }
                tickDescentAndBranchMine(player, world, purpose, targetY, currentTick);
            }
        }
    }

    private static final Direction[] BRANCH_DIRECTIONS = {Direction.EAST, Direction.SOUTH, Direction.WEST, Direction.NORTH};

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
        if (caves != null && !caves.readyForLead(player.getBlockPos(), lastTick)) return false;
        SafeDescent.Overlook ov = descent.lastOverlook();
        if (ov == null || ov.dropDepth() < 5 || ov.landingLava() || ov.landingHazard() || !ov.floorObserved()) return false;
        if (ov.landingY() < targetY - 14) return false;
        SafeDescent.Decision dec = descent.lastDecision();
        if (!dec.shouldDescend() || !dec.refusedReason().isEmpty()) return false;
        route.clear();
        descent.startDescent(player, world, dec.method(), ov.landingY(), ov.dropCol());
        statusText = descent.statusText().isEmpty() ? "safely descending into cavern" : descent.statusText();
        return true;
    }

    private BlockPos findOpportunisticCaveOre(ClientPlayerEntity player, String purpose) {
        if (player.isTouchingWater() || player.isInLava() || player.getHealth() < 13
                || !perception.visibleHostiles().isEmpty() || InventoryTriage.freeSlots(player) < 2) return null;
        if (SurfaceSurvey.lava(purpose) && PortalCaster.hasCastingKit(player)) return null;
        BlockPos feet = player.getBlockPos();
        int pickTier = bestPickaxeTier(player);
        // Grab nearby exposed iron while caving for diamonds if low on iron (useful for shield/bucket/spare pickaxe)
        if ("diamond".equals(purpose) && pickTier >= 2
                && GuiHands.countItem(player, Items.RAW_IRON) + GuiHands.countItem(player, Items.IRON_INGOT) < 4) {
            List<BlockPos> iron = perception.nearestOreTargets(Perception.OreKind.IRON, feet, 2, blacklistedTargets);
            for (BlockPos p : iron) {
                if (p.getSquaredDistance(feet) <= 7.5 * 7.5 && safeMineSite(player, p)) {
                    return p;
                }
            }
        }
        // Grab nearby exposed coal ONLY when low on coal & torches (never waste time on extra coal!)
        if (!"coal".equals(purpose) && pickTier >= 1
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
        int descentThreshold = active.kind() == TaskKind.EXPLORE_CAVE ? targetY : targetY + 3;
        boolean atDepth = player.getBlockY() <= descentThreshold && player.getBlockY() >= targetY - 4;
        if (atDepth && active.kind() == TaskKind.EXPLORE_CAVE
                && (caves == null || !caves.allowExplorationProbe(oreLabel, targetY, player.getBlockPos(), route.blocksBrokenCount()))) {
            finishActive("partial", "no open passage to " + oreLabel + " near requested y=" + targetY, currentTick);
            return;
        }
        Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, safeExcavationMode);
        if (player.getBlockY() > descentThreshold && descentLateralTicks <= 0) {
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
            BlockPos feet = player.getBlockPos();
            if (branchWaypoint == null || feet.getSquaredDistance(branchWaypoint) <= 2.5 * 2.5
                    || Math.abs(branchWaypoint.getY() - feet.getY()) > 4) {
                if (branchWaypoint != null && descentLateralTicks <= 0 && ++branchLegSegments >= 4) {
                    // Every ~64m, jog sideways 4 blocks and reverse direction (classic parallel strip mine!)
                    branchDirIndex = (branchDirIndex + 1) & 3;
                    branchLegSegments = 0;
                    branchWaypoint = feet.offset(BRANCH_DIRECTIONS[branchDirIndex], 4);
                    branchDirIndex = (branchDirIndex + 1) & 3;
                } else {
                    Direction direction = BRANCH_DIRECTIONS[branchDirIndex];
                    int desiredY = branchWaypointY(feet.getY(), targetY, descentLateralTicks > 0, false);
                    int length = descentLateralTicks > 0 ? 6 : 16;
                    branchWaypoint = feet.add(direction.getOffsetX() * length, desiredY - feet.getY(), direction.getOffsetZ() * length);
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
        if (GuiHands.countItem(player, Items.FLINT) >= want) {
            finishActive("completed", "carrying " + GuiHands.countItem(player, Items.FLINT) + " flint", currentTick);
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
                motor.mineBlock(placedGravelPos, false, false);
                statusText = "re-mining gravel for flint";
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
                motor.mineBlock(activeTargetBlock, false, false);
                statusText = "mining gravel for flint";
                if (motor.breakingProgress() > 0.01f) {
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
            tickCaveSearch(player, world, "flint", 24, currentTick);
            statusText = "searching open cave for gravel";
        } else if (isUndergroundOrRoofed(player, world)) {
            climbToSurface(player, world, currentTick, "climbing to surface to find gravel banks");
        } else {
            exploreForResources(player, world, currentTick, "scouting surface & banks for gravel");
        }
    }

    private void tickFillWater(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (pendingUse != null) {
            checkItemUse(player, world, "bucket", currentTick);
            return;
        }
        if (GuiHands.countItem(player, Items.WATER_BUCKET) > 0) {
            finishActive("completed", "already carrying a water bucket", currentTick);
            return;
        }
        int buckets = GuiHands.countItem(player, Items.BUCKET);
        if (buckets <= 0) {
            finishActive("failed", "no empty bucket carried", currentTick);
            return;
        }
        if (buckets > 1 && InventoryTriage.freeSlots(player) == 0) {
            finishActive("partial", "need room for the filled bucket before splitting an empty stack", currentTick);
            return;
        }
        if (route.isMidPillar()) {
            route.tick(currentTick, true);
            return;
        }
        if (!player.isOnGround() && !route.hasPlan() && !player.isTouchingWater()) {
            statusText = "waiting for footing before filling bucket";
            return;
        }
        BlockPos feet = player.getBlockPos();
        boolean fit = player.getHealth() >= 13 && player.getHungerManager().getFoodLevel() > 10
            && perception.visibleHostiles().isEmpty() && !reflexes.flood.near(feet);
        if (activeTicks > (fit ? 440 : 55)) {
            if (activeTargetBlock != null && waterSearch.frontier() == null) waterSearch.reject(activeTargetBlock, currentTick);
            finishActive("partial", "no safe bucket contact on this approach", currentTick);
            return;
        }
        var direct = player.isOnGround() && !player.isSubmergedInWater()
            ? findArmReachStillWater(player, world, currentTick) : null;
        if (direct != null) {
            route.clear();
            scoopWater(direct, buckets, currentTick, true);
            return;
        }
        waterFillAimStableTicks = 0;
        BlockPos target = waterSearch.choose(feet, pouredWater, active.pos(), perception.observedWater(),
            perception::getObserved, fit, currentTick);
        if (target == null) {
            if (!fit || active.pos() != null || waterSearch.triedLead()) {
                finishActive("partial", "no safe nearby bank for a bucket; deferring water search", currentTick);
            } else scoutForWater(player, world, currentTick);
            return;
        }
        if (!target.equals(activeTargetBlock)) {
            activeTargetBlock = target;
            waterFillStuckTicks = 0;
            route.clear();
            replanCooldown = 0;
        }
        BlockState observed = perception.getObserved(target);
        boolean stream = WaterSearch.stream(observed);
        statusText = stream ? "following visible water upstream"
            : WaterSearch.source(observed) ? "approaching the water source" : "checking the water waypoint";
        var st = approachWater(player, feet, target, fit, currentTick);
        if (st == RouteExecutor.Status.COMPLETE) {
            // Look up the stream or around the lip, then try another witnessed bank before giving up.
            BlockPos look = stream ? WaterSearch.upstreamGaze(target, observed, perception::getObserved) : target;
            motor.lookAtPoint(WaterSearch.aim(look), Motor.LookMode.FINE);
            if (++waterFillStuckTicks <= 14) return;
            waterFillStuckTicks = 0;
            route.clear();
            if (waterSearch.changeBank(feet)) return;
        } else if (st != RouteExecutor.Status.STUCK) return;
        waterSearch.reject(target, currentTick);
        route.clear();
    }

    private RouteExecutor.Status approachWater(ClientPlayerEntity player, BlockPos feet, BlockPos target, boolean fit, int tick) {
        if (!route.hasPlan()) {
            var plan = waterSearch.approach(pathfinder, perception, player, feet, target, fit, scaffoldCount(player));
            if (plan == null) return RouteExecutor.Status.STUCK;
            if (plan.isEmpty()) return RouteExecutor.Status.COMPLETE;
            route.setPlan(plan);
        }
        if (!fit && !WaterSearch.safeWhenHurt(perception, route.currentPlan())) {
            route.clear();
            return RouteExecutor.Status.STUCK;
        }
        var result = route.tick(tick, true);
        if (result == RouteExecutor.Status.COMPLETE && !route.currentPlan().complete()) {
            route.clear();
            return RouteExecutor.Status.RUNNING;
        }
        return result;
    }

    private void scoutForWater(ClientPlayerEntity player, ClientWorld world, int tick) {
        BlockPos feet = player.getBlockPos();
        boolean underground = isUndergroundOrRoofed(player, world);
        int ascent = underground ? WaterSearch.ascentCost(feet.getY(),
            world.getLightLevel(net.minecraft.world.LightType.SKY, feet), hasAnyPickaxe(player)) : 0;
        var cue = perception.recentWaterAudio(tick);
        var action = waterSearch.scout(feet, player.getYaw(), ascent, true, cue, tick,
            perception.observedCaveSights(), pos -> caves.observedTread(perception, pos), this::dryMiningRim);
        if (!Objects.equals(activeTargetBlock, waterSearch.frontier())) {
            activeTargetBlock = waterSearch.frontier();
            route.clear();
            replanCooldown = 0;
        }
        switch (action) {
            case LOOK -> {
                motor.lookAtAngles(waterSearch.scanYaw(), 6, Motor.LookMode.SCAN);
                statusText = cue == null ? "checking cave walls for water" : "looking toward running water";
            }
            case WALK -> {
                var st = navigateToward(player, Pathfinder.Goal.near(activeTargetBlock, 1.5),
                    Pathfinder.Options.travel(0, false), tick);
                statusText = cue == null ? "checking an open cave passage for water" : "following the sound of running water";
                if (st == RouteExecutor.Status.COMPLETE || st == RouteExecutor.Status.STUCK) {
                    waterSearch.endLeg(st == RouteExecutor.Status.COMPLETE);
                    route.clear();
                }
            }
            case SURFACE, DEFER -> finishActive("partial", "no water found from nearby passages or running water sounds", tick);
        }
    }

    private void tickClearInventory(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        int wantFree = active.count() > 0 ? Math.min(36, active.count()) : 6;
        int free = InventoryTriage.freeSlots(player);
        if (gui.finishedDiscard()) {
            gui.acknowledgeDone();
            if (clearedThisTask) {
                finishActive(free >= wantFree ? "completed" : "partial",
                    "inventory has " + free + " free slots; requested " + wantFree, currentTick);
                return;
            }
        }
        if (free >= wantFree) {
            finishActive("completed", "inventory already has " + free + " free slots", currentTick);
            return;
        }
        if (free > 0 && gui.discarded.recentlyCleared(player.age)) {
            finishActive("partial", "inventory recently cleared; " + free + " slots free", currentTick);
            return;
        }
        List<Integer> toDrop = InventoryTriage.chooseSlotsToDiscard(player, goal, wantFree, gui.discarded);
        if (toDrop.isEmpty()) {
            finishActive("partial", "no discardable clutter found", currentTick);
            return;
        }
        if (!startTurnAwayDrop(player, toDrop)) {
            finishActive("partial", "no clear space away from travel to discard items", currentTick);
            return;
        }
        clearedThisTask = true;
        statusText = "discarding low-value inventory clutter";
    }

    private void tickCastPortal(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (portal == null) {
            finishActive("failed", "portal caster unavailable", currentTick);
            return;
        }
        boolean frame = "frame".equalsIgnoreCase(active.target());
        if (!portal.isActive()) {
            if (frame && !PortalCaster.hasFrameKit(player)) {
                finishActive("failed", "need ten obsidian and flint and steel for a placed frame", currentTick);
                return;
            }
            if (!frame) {
                if (!portal.hasObservedLavaPoolSite(player, world)
                        && !hasNearbyLavaSources(player, MIN_PORTAL_LAVA_SOURCES)) {
                    finishActive("partial", "no viable casting site: " + portal.lastScanReport().summary(), currentTick);
                    return;
                }
                if (!ensureMiningPickaxeOrCraft(player, currentTick)) return;
                if (!PortalCaster.hasCastingKit(player)) {
                    finishActive("partial", "casting requires a water bucket, supports, pickaxe and igniter", currentTick);
                    return;
                }
            }
            portal.start(player, world, frame);
        }
        PortalCaster.RunStatus st = portal.tick(player, world, currentTick);
        statusText = portal.statusText();
        if (st == PortalCaster.RunStatus.COMPLETED) {
            finishActive("completed", "built, ignited, and entered nether portal", currentTick);
        } else if (st == PortalCaster.RunStatus.FAILED) {
            if (!frame) portalRetryAfterTick = currentTick + PORTAL_RETRY_COOLDOWN_TICKS;
            finishActive("failed", statusText, currentTick);
        }
    }

    private void tickExplore(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        boolean surfaceScout = "surface".equalsIgnoreCase(active.target()) || SurfaceSurvey.lava(active.target());
        // A time slice is a progress report, never a compulsory reason to switch to caves.
        int maxExploreTicks = TaskPolicy.lavaSurvey(active) ? 1800
            : active.count() > 0 ? Math.max(200, Math.min(90, active.count()) * 20) : 300;
        int elapsed = effectiveActiveTicks(activeTicks, climbTicksSpent);
        if (isUndergroundOrRoofed(player, world)) {
            if (elapsed > Math.max(650, maxExploreTicks)) {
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
        if (!survey.pending() && surfaceScout && onIslandLikely && islandConfinedTicks >= 160 && SafeDescent.countBoats(player) == 0) {
            islandConfinedTicks = 0;
            finishActive("partial", "surrounded by ocean (small island — craft a boat to cross open water or explore underground)", currentTick);
            return;
        }
        if (elapsed > maxExploreTicks) {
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
        BlockPos feet = player.getBlockPos(), dest = active.pos();
        if (feet.getSquaredDistance(dest) <= range * range && !route.isMidPillar()) {
            finishActive("completed", "arrived at destination", currentTick);
            return;
        }
        boolean canopy = onTreeCanopy(player, world);
        if (canopyExit != null && !player.isOnGround()) {
            motor.moveToward(Vec3d.ofBottomCenter(canopyExit), false, false, false, true);
            statusText = "landing below the canopy";
            return;
        }
        if (!canopy) canopyExit = null;
        if (canopyExit != null || travelProgress.scanning(currentTick)) {
            double bearing = Math.atan2(dest.getZ() - feet.getZ(), dest.getX() - feet.getX());
            statusText = "checking footing toward " + dest.toShortString();
            if (canopy) {
                exploreHeadingRad = bearing;
                if (descendFromTreeCanopy(player, world)) return;
            }
            if (travelProgress.scanning(currentTick)) {
                float yaw = (float) Math.toDegrees(bearing) - 90 + travelProgress.scanOffset();
                motor.lookAtAngles(yaw, canopy || dest.getY() < feet.getY() ? 48 : 25, Motor.LookMode.SCAN);
                return;
            }
        }
        // A surface coordinate only permits short cuts through observed obstacles.
        boolean surface = overlandWaypoint || canopy;
        int blocks = scaffoldCount(player);
        boolean healthy = player.getHealth() > 10;
        Pathfinder.Options opts = surface ? Pathfinder.Options.travel(blocks, healthy)
            : Pathfinder.Options.mining(blocks, healthy, safeExcavationMode);
        if (!surface && dest.getY() > feet.getY() && !hasAnyPickaxe(player) && isUndergroundOrRoofed(player, world)) {
            opts = opts.withBareHandedEscape();
        }
        Pathfinder.Goal goal = travelProgress.approach(feet, dest, range, surface);
        RouteExecutor.Status st = navigateToward(player, goal, opts, currentTick);
        statusText = "navigating to " + dest.toShortString();
        if (st == RouteExecutor.Status.COMPLETE) {
            // A flank or short climb is not arrival. Recheck the actual destination next tick.
            route.clear();
            replanCooldown = 0;
        } else if (st == RouteExecutor.Status.STUCK && !travelProgress.tryAnotherApproach(currentTick)) {
            finishActive(travelProgress.advanced(feet) ? "partial" : "failed",
                "no safe approach to waypoint from " + feet.toShortString(), currentTick);
        }
    }

    private void tickCollectDrops(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (collectingItem != null) {
            int gained = GuiHands.countItem(player, collectingItem) - collectingBefore;
            if (gained > 0) {
                finishActive("completed", "gained " + gained + " " + Registries.ITEM.getId(collectingItem).getPath(), currentTick);
                return;
            }
        }
        ItemEntity drop = findNearbyValuableDrop(player, 8);
        if (drop == null || activeTicks > 180) {
            if (collectingItem != null && activeTicks <= 180 && ++dropChaseTicks <= 5) {
                statusText = "checking pickup";
                return;
            }
            finishActive("partial", "no eligible pickup confirmed", currentTick);
            return;
        }
        dropChaseTicks = 0;
        if (dropChaseEntityId != drop.getId()) {
            route.clear();
            dropChaseEntityId = drop.getId();
            collectingItem = drop.getStack().getItem();
            collectingBefore = GuiHands.countItem(player, collectingItem);
        }
        int attempts = dropChaseCounts.merge(drop.getId(), 1, Integer::sum);
        if (attempts > 80) {
            ignoredDrops.add(drop.getId());
            route.clear();
        } else if (safeDirectPickup(player, drop) && !player.horizontalCollision) {
            if (player.distanceTo(drop) >= 0.65) motor.moveToward(drop.getPos(), false, false, false, true);
        } else if (navigateToward(player, Pathfinder.Goal.near(drop.getBlockPos(), 0.5),
                Pathfinder.Options.surface(0, false), currentTick) == RouteExecutor.Status.STUCK) {
            ignoredDrops.add(drop.getId());
            route.clear();
        }
        statusText = "collecting " + drop.getStack().getItem().getName().getString();
    }

    private void resetDropCollection() {
        dropChaseEntityId = -1;
        dropChaseTicks = 0;
        collectingItem = null;
        clearedThisTask = false;
    }

    private void tickBuildShelter(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (Motor.countShelterBlocks(player) <= 0) {
            finishActive("failed", "no shelter blocks carried", currentTick);
            return;
        }
        if (!shelterRequested) {
            if (!reflexes.shelterWarranted(player)) {
                finishActive("partial", "shelter no longer needed", currentTick);
                return;
            }
            int holdSec = active.count() > 0 ? Math.min(30, active.count()) : 10;
            reflexes.requestManualShelter(holdSec * 20);
            shelterRequested = true;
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
        if (gatherOreKind(cleanTarget) != null) {
            tickMineOre(player, world, currentTick);
            return;
        }
        int have = countMatchingItemByName(player, cleanTarget);
        if (have >= Math.max(1, active.count())) {
            finishActive("completed", "gathered " + have + " " + target, currentTick);
            return;
        }
        if (miningExit(player, world, currentTick)) return;
        boolean hard = cleanTarget.equals("obsidian") || cleanTarget.equals("crying_obsidian")
            || cleanTarget.equals("ancient_debris") || cleanTarget.equals("debris");
        if (hard && bestPickaxeTier(player) < 4) {
            finishActive("failed", "need diamond_pickaxe to mine " + cleanTarget, currentTick);
            return;
        }
        if (activeTargetBlock != null && activeTargetBlock.equals(motor.lastBrokenBlock())) {
            if (miningFace.awaitingDrop(currentTick)) {
                statusText = "collecting " + cleanTarget;
                return;
            }
            blacklistedTargets.add(activeTargetBlock);
            activeTargetBlock = null;
        }
        boolean obsidian = cleanTarget.equals("obsidian") || cleanTarget.equals("crying_obsidian");
        if (activeTargetBlock != null && (!matchesGatherTarget(perception.getObserved(activeTargetBlock), cleanTarget)
                || !safeMineLocation(activeTargetBlock, obsidian))) abandonMineTarget(activeTargetBlock);
        if (activeTargetBlock == null) {
            BlockPos requested = active.pos();
            if (minePursuit.surveyDue(currentTick)) {
                BlockPos origin = requested != null ? requested : player.getBlockPos();
                double best = Double.POSITIVE_INFINITY;
                for (BlockPos candidate : perception.findNearestObservedBlocks(st -> matchesGatherTarget(st, cleanTarget),
                        origin, requested == null ? 56 : 6, 48, blacklistedTargets)) {
                    if (!safeMineLocation(candidate, obsidian)) continue;
                    if (candidate.equals(requested)) {
                        activeTargetBlock = candidate;
                        break;
                    }
                    double score = candidate.getSquaredDistance(player.getBlockPos());
                    if (MiningFace.supports(player.getBoundingBox(), candidate)) score += 32;
                    if (miningFace.last() != null && candidate.getSquaredDistance(miningFace.last()) <= 3) score -= 6;
                    if (score < best) {
                        best = score;
                        activeTargetBlock = candidate;
                    }
                }
            }
            if (activeTargetBlock == null) {
                if (!minePursuit.canSearchElsewhere(requested)) inspectMineSite(player, world, currentTick);
                else exploreForResources(player, world, currentTick, "searching for " + target);
                return;
            }
            minePursuit.focus(activeTargetBlock, player.getBlockPos());
            route.clear();
        }
        BlockPos pos = activeTargetBlock;
        boolean dryRim = !obsidian || dryMiningRim(player.getBlockPos())
            && (player.getBlockY() > pos.getY() || !perception.isNearKnownFluidAboveOrSide(pos.getX(), pos.getY(), pos.getZ()));
        if (!canMineNow(player) || !dryRim || MiningFace.supports(player.getBoundingBox(), pos) || !canAimAt(player, pos)) {
            approachMine(player, world, pos, false, currentTick);
            return;
        }
        BlockState state = world.getBlockState(pos);
        if (!matchesGatherTarget(state, cleanTarget) || !state.getFluidState().isEmpty()
                || Perception.isUnbreakable(state) || Perception.isHazardBlock(state)) {
            abandonMineTarget(pos);
            return;
        }
        strikeMineCut(player, pos, miningKind(state), pos, state, "mining " + cleanTarget);
    }

    static Perception.OreKind gatherOreKind(String target) {
        return switch (target) {
            case "iron", "iron_ore", "deepslate_iron_ore", "raw_iron" -> Perception.OreKind.IRON;
            case "coal", "coal_ore", "deepslate_coal_ore" -> Perception.OreKind.COAL;
            case "diamond", "diamond_ore", "deepslate_diamond_ore" -> Perception.OreKind.DIAMOND;
            default -> null;
        };
    }

    private static boolean isHardBlock(BlockState st) {
        return st != null && (st.isOf(Blocks.OBSIDIAN) || st.isOf(Blocks.CRYING_OBSIDIAN) || st.isOf(Blocks.ANCIENT_DEBRIS));
    }

    private static boolean matchesGatherTarget(BlockState st, String target) {
        // Crying obsidian is not an interchangeable portal building block.
        return target.equals("obsidian") ? st != null && st.isOf(Blocks.OBSIDIAN) : Perception.matchesBlockTarget(st, target);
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
            BlockPos here = player.getBlockPos();
            BlockPos dest = best.getBlockPos();
            if (!TaskPolicy.canPursue(player.getHealth(), player.isOnFire(), player.isInLava() || player.isTouchingWater(),
                    perception.isNearKnownLava(here.getX(), here.getY(), here.getZ())
                        || perception.isNearKnownLava(dest.getX(), dest.getY(), dest.getZ()),
                    !(best instanceof AnimalEntity), reflexes.disengaged(best.getId(), currentTick))) {
                finishActive("partial", "unsafe pursuit; leaving immediate defense to reflexes", currentTick);
                return;
            }
            motor.selectBestWeapon();
            // Chase only over witnessed, traversable ground. A line of sight can cross a lava lake.
            double dist = Math.sqrt(bestSq);
            if (dist <= 3.1) {
                motor.aimAtEntity(best, false);
                motor.attackEntity(best, 0.88f, false);
                statusText = "fighting " + target;
            } else {
                if (pursuitId != best.getId() || pursuitGoal == null || dest.getSquaredDistance(pursuitGoal) > 4) {
                    route.clear();
                    pursuitId = best.getId();
                    pursuitGoal = dest.toImmutable();
                }
                if (navigateToward(player, Pathfinder.Goal.near(pursuitGoal, 2.2),
                        Pathfinder.Options.surface(0, false), currentTick) == RouteExecutor.Status.STUCK) {
                    finishActive("partial", "no safe walking route to " + target, currentTick);
                    return;
                }
                statusText = "approaching " + target;
            }
            return;
        }
        BlockPos here = player.getBlockPos();
        if (pursuitId != -1 || player.getHealth() <= 8 || player.isTouchingWater()
                || perception.isNearKnownLava(here.getX(), here.getY(), here.getZ()) || activeTicks > 500) {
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
        for (LivingEntity animal : perception.visibleLiving()) {
            if (!animal.isAlive() || !hunt.accepts(animal.getId(), tick)) continue;
            String type = Registries.ENTITY_TYPE.getId(animal.getType()).getPath();
            boolean fish = FoodRecovery.fishing(type);
            if (species != null && !species.equals(type) || !fish && !Perception.isFoodAnimal(animal)) continue;
            double distance = player.distanceTo(animal);
            double dy = animal.getY() - player.getY();
            if (distance > range || Math.abs(dy) > (opportunistic ? 4 : 8)) continue;
            // Fish from shore or a safe surface; don't follow a submerged school into the depths.
            if (fish && (distance > 10 || dy < -2.5 || player.getAir() < 240)) continue;
            BlockPos pos = animal.getBlockPos();
            if (perception.isNearKnownLava(pos.getX(), pos.getY(), pos.getZ()) || behindRetreat(player.getBlockPos(), pos)) continue;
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
        if (distance > 3 && !route.hasPlan() && tryChannelSwim(player, tick, heading)) return true;
        if (pursuitRoute == null || pursuitRoute.getSquaredDistance(target) > 4) {
            route.clear();
            pursuitRoute = target;
        }
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.near(target, 1.6),
            Pathfinder.Options.travel(scaffoldCount(player), player.getHealth() > 10f), tick);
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

    private void finishFurnacePickup(int tick) {
        boolean gained = gui.finishedFurnaceJob() && gui.state() == GuiHands.State.DONE;
        gui.acknowledgeDone();
        finishActive(gained ? "completed" : "partial", gained ? "collected " + Registries.ITEM.getId(furnacePickup).getPath()
            + " from furnace" : "furnace output not received", tick);
    }

    private void tickInteractBlock(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (furnacePickup != null) {
            finishFurnacePickup(currentTick);
            return;
        }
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
        if (client.currentScreen instanceof FurnaceScreen screen) {
            if (openedFurnace == null || unfinishedSmelts.containsKey(openedFurnace) || camp.reservesFurnace(openedFurnace)) {
                gui.closeOpenScreen();
                finishActive("refused", "unrelated or reserved furnace", currentTick);
                return;
            }
            var batch = gui.readFurnace(screen.getScreenHandler());
            if (batch == null && activeTicks <= 220) return;
            if (batch == null || batch.raw() > 0 || batch.cooked() == 0) {
                gui.closeOpenScreen();
                finishActive("partial", "no finished furnace batch available", currentTick);
                return;
            }
            Item output = screen.getScreenHandler().getSlot(2).getStack().getItem();
            if (gui.startFurnaceCollect()) {
                furnacePickup = output;
            }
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
            if (world.getBlockState(bp).isOf(Blocks.FURNACE)) {
                openedFurnace = bp;
                statusText = "opening furnace";
                return;
            }
            if (!target.contains("chest") && !target.contains("barrel") && !target.contains("furnace")) {
                finishActive("completed", "interacted with " + target, currentTick);
            }
        }
        statusText = "interacting with " + target;
    }

    /** Select and right-click/use a carried item (ender_eye, water_bucket, flint_and_steel, ender_pearl, etc.). */
    private void tickUseItem(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        String target = VanillaRecipeCatalog.stripNamespace(active.target() == null ? "" : active.target().trim().toLowerCase());
        if (pendingUse != null) {
            checkItemUse(player, world, target, currentTick);
            return;
        }
        if (activeTicks > 240 || ++useItemAttemptTicks > 100) {
            finishActive("failed", "timed out using " + target, currentTick);
            return;
        }
        Identifier id = Identifier.tryParse("minecraft:" + target);
        Item item = id == null ? Items.AIR : Registries.ITEM.get(id);
        int count = GuiHands.countItem(player, item);
        if (item == Items.AIR || count <= 0) {
            finishActive("failed", "not carrying item " + target, currentTick);
            return;
        }
        if (!ensureToolInHotbar(player, st -> st.isOf(item))) {
            statusText = "moving " + target + " to hotbar";
            return;
        }
        int slot = motor.findHotbarItem(item);
        ItemStack stack = player.getInventory().getStack(slot);
        int food = -1;
        BlockPos pos = active.pos();
        if (stack.get(net.minecraft.component.DataComponentTypes.FOOD) != null) {
            food = player.getHungerManager().getFoodLevel();
            boolean canCook = !player.isOnFire() && (GuiHands.countItem(player, Items.FURNACE) > 0 || GuiHands.countStone(player) >= 8)
                && GuiHands.countFuelUnits(player) >= 1;
            if (!ItemUse.canEat(stack, player.getHealth(), food, canCook, GuiHands.countEdibleFood(player, false) > 0)) {
                finishActive("refused", "not hungry or not safe to eat " + target, currentTick);
                return;
            }
            pos = null; // Food uses the hand, never an incidental workstation or planting surface.
        }
        boolean bucket = item instanceof net.minecraft.item.BucketItem;
        BlockState observed = pos == null ? null : perception.getObserved(pos);
        if (bucket && !ItemUse.validBucketTarget(item, observed)) {
            finishActive("refused", "bucket needs a witnessed source or dry placement face", currentTick);
            return;
        }
        if (pos != null && player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(pos)) > 4.4 * 4.4) {
            Pathfinder.Options opts = bucket ? Pathfinder.Options.travel(0, false)
                : Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
            RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.interactReach(pos, 3.4), opts, currentTick);
            statusText = "approaching target for " + target;
            if (st == RouteExecutor.Status.STUCK) finishActive("failed", "cannot reach target to use " + target, currentTick);
            return;
        }
        statusText = "using " + target;
        Item result = null;
        BlockPos cell = pos;
        if (bucket) {
            if (item == Items.BUCKET) {
                result = observed.isOf(Blocks.WATER) ? Items.WATER_BUCKET : Items.LAVA_BUCKET;
            } else {
                result = Items.BUCKET;
                if (!observed.isReplaceable() && !observed.isAir()) {
                    Vec3d aim = motor.findAimPoint(pos);
                    if (aim == null) return;
                    motor.lookAtPoint(aim, Motor.LookMode.FINE);
                    if (!(client.crosshairTarget instanceof net.minecraft.util.hit.BlockHitResult hit)
                            || hit.getType() != net.minecraft.util.hit.HitResult.Type.BLOCK || !pos.equals(hit.getBlockPos())) return;
                    cell = pos.offset(hit.getSide());
                }
                BlockState destination = perception.getObserved(cell);
                if (!ItemUse.validBucketTarget(item, destination) || !destination.isReplaceable()) {
                    finishActive("refused", "bucket destination is not clear", currentTick);
                    return;
                }
            }
        }
        int damage = stack.getDamage();
        int prior = result == null ? 0 : GuiHands.countItem(player, result);
        boolean accepted;
        if (pos == null) {
            if (food < 0) motor.lookAtAngles(player.getYaw(), -12.0f, Motor.LookMode.FINE);
            if (food < 0 && activeTicks < 6) return;
            player.getInventory().selectedSlot = slot;
            accepted = motor.requestUseOnce();
            if (accepted && food >= 0) motor.requestHoldUse();
        } else {
            accepted = motor.useItemOnBlock(pos, slot);
        }
        if (accepted) pendingUse = new ItemUse(item, count, damage, food, result, prior, cell, currentTick);
    }

    private void checkItemUse(ClientPlayerEntity player, ClientWorld world, String target, int tick) {
        ItemUse use = pendingUse;
        ItemStack held = player.getMainHandStack();
        int damage = held.isOf(use.item()) ? held.getDamage() : 0;
        int received = use.exchangedFor() == null ? 0 : GuiHands.countItem(player, use.exchangedFor());
        boolean confirmed = use.confirmed(GuiHands.countItem(player, use.item()), damage,
            player.getHungerManager().getFoodLevel(), received);
        if (confirmed && use.exchangedFor() == Items.BUCKET) {
            // Check the actual clicked cell. A consumed bucket alone doesn't prove a source (e.g. evaporation).
            confirmed = reachableSource(player, world, player.getEyePos(), use.cell(),
                use.item() == Items.LAVA_BUCKET ? Blocks.LAVA : Blocks.WATER);
            if (confirmed && use.item() == Items.WATER_BUCKET) pouredWater = use.cell();
        }
        if (confirmed) {
            if (use.item() == Items.BUCKET && use.cell().equals(pouredWater)) pouredWater = null;
            finishActive("completed", (use.food() >= 0 ? "ate " : "used ") + target
                + (use.cell() == null ? "" : " at " + use.cell().toShortString()), tick);
        } else if (tick - use.tick() > (use.food() >= 0 ? 65 : 20)) {
            if (active.kind() == TaskKind.FILL_WATER && GuiHands.countItem(player, Items.BUCKET) > 0) {
                waterSearch.reject(use.cell(), tick);
                pendingUse = null;
                waterFillStuckTicks = waterFillAimStableTicks = 0;
            } else finishActive("failed", "no confirmed effect from " + target, tick);
        } else {
            if (use.food() >= 0 && player.isUsingItem() && player.getActiveItem().isOf(use.item())) motor.requestHoldUse();
            statusText = "checking " + target + " use";
        }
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
        if (currentTick < overlandDetourUntil || canopyExit != null) {
            exploreForResources(player, world, currentTick, "traveling overland toward death site");
            return;
        }
        Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.near(targetPos, 3.0), opts, currentTick);
        statusText = "returning to death site (" + Math.round(Math.sqrt(feet.getSquaredDistance(targetPos))) + "m)";
        if (st == RouteExecutor.Status.STUCK) {
            // Commit through the planner cooldown so a failed approach doesn't turn into
            // one movement tick followed by five idle ticks against the same obstacle.
            route.clear();
            double rad = Math.atan2(targetPos.getZ() - feet.getZ(), targetPos.getX() - feet.getX());
            exploreHeadingRad = pickBestDryHeading(player, world, rad, true, true);
            overlandDetourUntil = currentTick + 40;
            exploreForResources(player, world, currentTick, "traveling overland toward death site");
        }
    }

    private static int countMatchingItemByName(ClientPlayerEntity player, String target) {
        String clean = VanillaRecipeCatalog.stripNamespace(target);
        if (clean.equals("obsidian")) return GuiHands.countItem(player, Items.OBSIDIAN);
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
                return localTask(TaskKind.MINE_ORE, "iron", ironNeeded - ironIngots, null);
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
            return localTask(TaskKind.MINE_ORE, "iron", 3 - ironIngots, null);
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

    private void beginRecovery(BlockPos site, Item item) {
        workstationToRecover = site;
        workstationItem = item;
        workstationBefore = GuiHands.countItem(client.player, item);
        workstationClaim = null;
        workstationRecoverTicks = 0;
        recoveringWorkstation = true;
    }

    private void endRecovery() {
        recoveringWorkstation = false;
        workstationClaim = null;
        workstationToRecover = null;
        workstationItem = null;
        route.clear();
    }

    private ItemEntity observedDrop(Item expected, BlockPos origin, double range) {
        ItemEntity best = null;
        double bestSq = range * range;
        for (ItemEntity item : perception.visibleDrops()) {
            if (!item.isAlive() || !item.getStack().isOf(expected) || ignoredDrops.contains(item.getId())) continue;
            double d = item.getBlockPos().getSquaredDistance(origin);
            if (d < bestSq) {
                bestSq = d;
                best = item;
            }
        }
        return best;
    }

    private boolean pursueDrop(ClientPlayerEntity player, PickupClaim claim, Item item, ItemEntity visible, int tick) {
        BlockPos at = visible == null ? claim.target() : visible.getBlockPos();
        Vec3d spot = visible == null ? Vec3d.ofBottomCenter(at) : visible.getPos();
        PickupClaim.Result result = claim.observe(tick, GuiHands.countItem(player, item), visible == null ? null : at,
            player.getPos().squaredDistanceTo(spot) < .75 * .75);
        if (result == PickupClaim.Result.COLLECTED || result == PickupClaim.Result.EXPIRED) {
            if (result == PickupClaim.Result.EXPIRED && visible != null) ignoredDrops.add(visible.getId());
            if (tracer != null) tracer.event("pickup_claim", "item", Registries.ITEM.getId(item).getPath(),
                "result", result.name(), "pos", at.toShortString());
            route.clear();
            return false;
        }
        statusText = "collecting " + item.getName().getString();
        if (result == PickupClaim.Result.WAIT) {
            route.clear();
        } else if (dryApproach(player.getBlockPos(), at) && !player.horizontalCollision) {
            motor.moveToward(spot, false, false, false, false);
        } else {
            var st = navigateToward(player, Pathfinder.Goal.near(at, .6),
                Pathfinder.Options.surface(scaffoldCount(player), false), tick);
            if (st == RouteExecutor.Status.STUCK || st == RouteExecutor.Status.COMPLETE)
                motor.lookAtPoint(spot, Motor.LookMode.NORMAL);
        }
        return true;
    }

    private boolean collectFlint(ClientPlayerEntity player, int tick) {
        int carried = GuiHands.countItem(player, Items.FLINT);
        if (carried >= Math.max(1, active.count())) return false;
        BlockPos broken = motor.lastBrokenBlock();
        if (broken != null && motor.lastBrokenTick() > lastGravelCut
                && (broken.equals(placedGravelPos) || broken.equals(activeTargetBlock))
                && motor.lastBrokenState().isOf(Blocks.GRAVEL)) {
            lastGravelCut = motor.lastBrokenTick();
            soilBlocksBroken++;
            placedGravelPos = activeTargetBlock = null;
            route.clear();
        }
        ItemEntity visible = observedDrop(Items.FLINT, flintClaim == null ? player.getBlockPos() : flintClaim.target(),
            flintClaim == null ? 6 : 3);
        if (flintClaim == null && visible != null) {
            route.clear();
            flintClaim = new PickupClaim(visible.getBlockPos(), carried, tick);
        }
        if (flintClaim != null) {
            if (pursueDrop(player, flintClaim, Items.FLINT, visible, tick)) return true;
            flintClaim = null;
        }
        if (tick - lastGravelCut >= 12) return false;
        statusText = "checking gravel drop";
        return true;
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
        } else if (currentTick >= surfaceClimbNextDetourTick && travelProgress.riseStalled(currentTick)
                && !route.isMidPillar() && !motor.isMining() && currentTick - motor.lastBrokenTick() >= 30) {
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

    // A view of sky in an open shaft is not yet a useful surface exit. Cache the
    // observed rim only briefly: climbing and new sightings change it quickly.
    boolean belowSurfaceRim(ClientPlayerEntity player) {
        BlockPos feet = player.getBlockPos();
        if (feet.getY() >= 64 || player.isTouchingWater()) return false;
        if (rimProbe == null || rimProbe.getSquaredDistance(feet) > 4 || lastTick >= nextRimProbe) {
            rimProbe = feet;
            nextRimProbe = lastTick + 20;
            rimAbove = client.world.getLightLevel(net.minecraft.world.LightType.SKY, feet) >= 9
                && (feet.getY() < 54 || TerrainPassage.belowRim(feet, this::shoreCell));
        }
        return rimAbove;
    }

    /** Stage stock before planning. Never let a backpack count authorize a placement. */
    private boolean stagePassageBlocks(ClientPlayerEntity player, int tick) {
        if (tick < nextBlockSwap || client.currentScreen != null || gui.isBusy() || !player.isOnGround()
                || player.isUsingItem() || motor.isMining() || route.isMidPillar()) return false;
        var inventory = player.getInventory();
        int best = -1, rank = Integer.MAX_VALUE;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inventory.getStack(i);
            if (stack.isEmpty()) continue;
            int value = Motor.scaffoldDisposableRank(stack.getItem());
            if (value == Integer.MAX_VALUE) continue;
            if (value < rank || value == rank && stack.getCount() > inventory.getStack(best).getCount()) {
                best = i;
                rank = value;
            }
        }
        if (best < 9) return false;
        ItemStack chosen = inventory.getStack(best);
        Item item = chosen.getItem();
        int count = chosen.getCount();
        nextBlockSwap = tick + 80;
        statusText = "preparing blocks for passage";
        return gui.startHotbarSwap(s -> s.isOf(item) && s.getCount() >= count);
    }

    private boolean terrainTask() {
        return active != null && switch (active.kind()) {
            case EXPLORE, GATHER_WOOD, GATHER_FOOD -> true;
            case NAVIGATE -> overlandWaypoint;
            default -> false;
        };
    }

    private boolean tryTerrainPassage(ClientPlayerEntity player, ClientWorld world, BlockPos trunk, int tick) {
        if (passage.target() != null) return continuePassage(player, tick);
        if (!terrainTask() || tick < nextPassageTick || !player.isOnGround() || player.isTouchingWater()
                || player.hasVehicle() || route.isMidPillar() || motor.isMining() || client.currentScreen != null
                || hunt.committed(tick) || committedOreWork() || reflexes.flood.near(player.getBlockPos())
                || !perception.visibleHostiles().isEmpty() || (escapeHeading != null && tick - escapedAt < 100)) return false;
        BlockPos feet = player.getBlockPos();
        boolean climbing = belowSurfaceRim(player);
        if (trunk == null && !climbing && isUndergroundOrRoofed(player, world)) return false;
        nextPassageTick = tick + 12;
        double heading = course.bearingOr(survey.underway() ? survey.bearing() : exploreHeadingRad);
        if (trunk == null && overlandWaypoint && active.pos() != null && !course.committed()) {
            heading = Math.atan2(active.pos().getZ() - player.getZ(), active.pos().getX() - player.getX());
        }
        BlockPos site = trunk != null ? trunk : passage.select(feet, heading, climbing, course, this::shoreCell, tick);
        if (site != null) heading = Math.atan2(site.getZ() + .5 - player.getZ(), site.getX() + .5 - player.getX());
        if (!course.allows(player.getPos(), heading, tick)) return false;
        if (!climbing && tryChannelSwim(player, tick, heading)) return true;
        if (site == null || passage.avoids(site, tick) || site.getSquaredDistance(feet) > 36 * 36) return false;
        if (stagePassageBlocks(player, tick)) return true;
        Pathfinder.Goal goal = trunk == null ? Pathfinder.Goal.near(site, 0) : Pathfinder.Goal.interactReach(site, 3.1);
        int supply = scaffoldCount(player);
        Pathfinder.Plan path = pathfinder.search(perception, player, feet, goal,
            trunk == null ? Pathfinder.Options.passage(supply) : Pathfinder.Options.access(supply));
        if (!path.complete() || path.isEmpty()) {
            if (!path.complete()) passage.failed(site, tick);
            return false;
        }
        if (course.selecting()) {
            course.commit(player.getPos(), heading);
            survey.redirect(heading);
        }
        exploreHeadingRad = surfaceMacroHeadingRad = heading;
        surfaceMacroHeadingSet = true;
        sideStepUntil = replanCooldown = 0;
        exploreClimbingOut = false;
        passage.begin(feet, path.bestNode(), tick);
        route.clear();
        route.setPlan(path);
        passagePlan = path;
        if (tracer != null) {
            int placed = 0, broken = 0;
            for (var step : path.steps()) {
                placed += step.toPlace().size();
                broken += step.toBreak().size();
            }
            tracer.event("terrain_passage", "target", path.bestNode().toShortString(), "placements", placed,
                "cuts", broken, "from", feet.toShortString());
        }
        return continuePassage(player, tick);
    }

    private boolean continuePassage(ClientPlayerEntity player, int tick) {
        BlockPos site = passage.target();
        if (site == null) return false;
        if (passagePlan != route.currentPlan() || !terrainTask() || player.isTouchingWater()
                || player.hasVehicle() || reflexes.flood.near(player.getBlockPos())) {
            if (passagePlan == route.currentPlan()) route.clear();
            passagePlan = null;
            passage.clear();
            return false;
        }
        boolean progressing = !player.isOnGround() || route.isMidPillar() || passage.advancing(player.getBlockPos(), tick);
        RouteExecutor.Status result = progressing && route.hasPlan() ? route.tick(tick, false) : RouteExecutor.Status.STUCK;
        if (result == RouteExecutor.Status.RUNNING) {
            statusText = "crossing to observed land at " + site.toShortString();
            return true;
        }
        boolean arrived = result == RouteExecutor.Status.COMPLETE && player.getBlockPos().getSquaredDistance(site) <= 2;
        if (tracer != null) tracer.event("terrain_passage_end", "target", site.toShortString(), "result", arrived ? "arrived" : result.name());
        route.clear();
        passagePlan = null;
        if (arrived) {
            passage.clear();
            exploreLastPos = exploreProgressAnchor = player.getPos();
            exploreAnchorTicks = exploreStuckTicks = 0;
            nextPassageTick = tick + 6;
        } else {
            passage.failed(site, tick);
            course.failedPassage(player.getPos(), exploreHeadingRad, tick);
        }
        return true;
    }

    private void exploreForResources(ClientPlayerEntity player, ClientWorld world, int currentTick, String label) {
        statusText = label;
        BlockPos feet = player.getBlockPos();

        if (surfaceClimbDetourTicks > 0 && reflexes.flood.near(feet) && !player.isTouchingWater()) {
            climbToSurface(player, world, currentTick, "moving clear of the flooded shaft");
            return;
        }
        if ((player.isTouchingWater() || shoreExit.active()) && leaveWater(player, currentTick)) return;

        if (canopyExit != null && !player.isOnGround()) {
            motor.moveToward(Vec3d.ofBottomCenter(canopyExit), false, false, false, true);
            statusText = "landing below the canopy";
            return;
        }
        boolean onCanopy = onTreeCanopy(player, world);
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
        if (!onCanopy && active != null && active.kind() == TaskKind.EXPLORE && !course.selecting()
                && tryBoatCrossing(player, world, currentTick, course.bearingOr(survey.underway() ? survey.bearing() : exploreHeadingRad))) return;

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
            onIslandLikely = feet.getY() <= 78 && !belowSurfaceRim(player) && surroundedByWater(player);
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

        boolean retreating = escapeHeading != null && currentTick - escapedAt < 100;
        if (!onCanopy && !retreating && (course.selecting() || course.committed()) && !isUndergroundOrRoofed(player, world)) {
            course.advance(player.getPos());
            if (course.selecting()) {
                route.clear();
                sideStepUntil = replanCooldown = 0;
                double next = scoreDryHeadings(player, world, exploreHeadingRad, false, false);
                if (!Double.isFinite(next)) {
                    if (tryChannelSwim(player, currentTick, exploreHeadingRad)) return;
                    statusText = "looking for a walkable exit";
                    float yaw = (float) Math.toDegrees(exploreHeadingRad) - 90 + (currentTick / 20 % 4) * 90;
                    motor.lookAroundHumanized(yaw, 32, 24, 8, currentTick, Motor.LookMode.SCAN);
                    return;
                }
                traceHeadingChange("detour", exploreHeadingRad, next, false);
                course.commit(player.getPos(), next);
                survey.redirect(next);
                surfaceMacroHeadingSet = true;
                surfaceMacroHeadingRad = exploreHeadingRad = next;
                exploreStuckTicks = exploreFlipCount = exploreAnchorTicks = headingBadFlipStreak = 0;
                exploreProgressAnchor = exploreLastPos = player.getPos();
                lastHeadingBadFlipTick = currentTick;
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
        boolean enclosedPit = isEnclosedInPit(player);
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

        boolean stalled = route.memory().stalled(curPos, player.isOnGround(), currentTick);
        boolean stuck = exploreStuckTicks >= 20 || stalled;
        boolean circling = exploreAnchorTicks >= 160;
        if (circling && channelTravel() && !onCanopy && !retreating && course.confined(curPos)) return;
        boolean rawHeadingBad = isHeadingIntoWaterOrWall(player, world, exploreHeadingRad);
        double axis = course.bearingOr(survey.underway() ? survey.bearing() : exploreHeadingRad);
        if (!retreating && (stuck || circling || rawHeadingBad && headingBadFlipStreak >= 1)
                && tryTerrainPassage(player, world, null, currentTick)) return;
        if (rawHeadingBad && tryChannelSwim(player, currentTick, retreating ? exploreHeadingRad : axis)) return;
        boolean wideWaterAhead = rawHeadingBad && isHeadingIntoWideWater(player, exploreHeadingRad);
        boolean headingBad = rawHeadingBad && currentTick - lastHeadingBadFlipTick >= 8
            && shouldFlipForHeadingBad(currentTick, lastHeadingBadFlipTick, wideWaterAhead);
        if (survey.underway() && (stuck || circling || wideWaterAhead && headingBad)) {
            survey.obstruction(exploreHeadingRad, boxedByTerrain(player));
        }
        if (stuck) {
            exploreFlipCount++;
            // Route around a blocked flank before abandoning the overland axis.
            if ((stalled || exploreFlipCount >= 2) && !onCanopy && !enclosedPit) {
                double preferred = course.bearingOr(surfaceMacroHeadingRad);
                double bearing = shoreExit.avoidsReturn(currentTick, preferred) ? shoreExit.heading() : preferred;
                int x = (int) Math.floor(curPos.x + Math.cos(bearing) * 9);
                int z = (int) Math.floor(curPos.z + Math.sin(bearing) * 9);
                route.clear();
                Pathfinder.Plan detour = pathfinder.search(perception, player, feet, Pathfinder.Goal.nearXZ(x, z, 2),
                    Pathfinder.Options.travel(scaffoldCount(player), player.getHealth() > 10));
                double gain = (detour.bestNode().getX() - feet.getX()) * Math.cos(bearing)
                    + (detour.bestNode().getZ() - feet.getZ()) * Math.sin(bearing);
                if (!detour.isEmpty() && gain >= 1 && (retreating || course.allows(curPos, bearing, currentTick))) {
                    route.setPlan(detour);
                    if (route.tick(currentTick, true) == RouteExecutor.Status.RUNNING) {
                        sideStepUntil = currentTick + 90;
                        exploreStuckTicks = exploreFlipCount = 0;
                        return;
                    }
                    route.clear();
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
            surfaceMacroHeadingRad = course.bearingOr(survey.underway() ? survey.bearing() : exploreHeadingRad);
            surfaceMacroHeadingSet = true;
            lastHeadingBadFlipTick = currentTick;
            headingBadFlipStreak = 0;
            traceHeadingChange("circling", prevRad, exploreHeadingRad, false);
            exploreProgressAnchor = curPos;
            exploreAnchorTicks = 0;
            exploreFlipCount = 0;
        } else if (!surfaceMacroHeadingSet || headingBad || currentTick % 360 == 0
                || (!retreating && !course.allows(curPos, exploreHeadingRad, currentTick))
                || ((survey.underway() || course.committed()) && currentTick >= surveyRecenterTick
                    && Math.abs(wrapAngleRad(exploreHeadingRad - axis)) > 0.28)) {
            // NEVER trigger a 1-tick flip-flop between two blocked angles!
            // Rate-limit headingBad flips, and if 3+ flips happen in quick succession, widen to a fresh open macro heading.
            if (headingBad) {
                headingBadFlipStreak = (currentTick - lastHeadingBadFlipTick <= 55) ? (headingBadFlipStreak + 1) : 1;
                lastHeadingBadFlipTick = currentTick;
            } else {
                headingBadFlipStreak = 0;
            }
            boolean forceFreshMacro = headingBadFlipStreak >= 3 && !survey.underway() && !course.committed();
            boolean preserve = !forceFreshMacro && surfaceMacroHeadingSet;
            double prevRad = exploreHeadingRad;
            String reason = !surfaceMacroHeadingSet ? "init" : (wideWaterAhead ? "wideWater" : (headingBad ? "headingBad" : "periodic"));
            exploreHeadingRad = pickBestDryHeading(player, world, exploreHeadingRad, headingBad, preserve);
            if (!surfaceMacroHeadingSet || forceFreshMacro) {
                surfaceMacroHeadingRad = course.bearingOr(survey.underway() ? survey.bearing() : exploreHeadingRad);
                surfaceMacroHeadingSet = true;
                if (headingBadFlipStreak >= 3) headingBadFlipStreak = 0;
            }
            traceHeadingChange(reason, prevRad, exploreHeadingRad, preserve);
        }

        if ((survey.underway() || course.committed()) && (stuck || circling || headingBad || currentTick >= surveyRecenterTick)) {
            surveyRecenterTick = currentTick + 46;
        }
        if (!retreating && !course.allows(curPos, exploreHeadingRad, currentTick)) {
            motor.lookAroundHumanized((float) Math.toDegrees(axis) - 90, 30, 65, 12, currentTick, Motor.LookMode.SCAN);
            return;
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
    private boolean isEnclosedInPit(ClientPlayerEntity player) {
        BlockPos feet = player.getBlockPos();
        BlockState headroom = perception.getObserved(feet.up(2));
        if (headroom != null && headroom.getBlock() instanceof LeavesBlock) return false;
        boolean selfHeadroom = Perception.isPassable(headroom);
        int[][] cardinals = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] d : cardinals) {
            BlockPos adj = feet.add(d[0], 0, d[1]);
            BlockState f = perception.getObserved(adj);
            BlockState h = perception.getObserved(adj.up());
            if (f == null || h == null) return false;
            if (f.getBlock() instanceof LeavesBlock || h.getBlock() instanceof LeavesBlock
                    || f.isIn(BlockTags.LOGS) || h.isIn(BlockTags.LOGS)) return false;
            if (Perception.isPassable(f) && Perception.isPassable(h)) {
                return false; // open flat exit
            }
            if (selfHeadroom && Perception.isSolidSupport(f)
                    && Perception.isPassable(h) && Perception.isPassable(perception.getObserved(adj.up(2)))) {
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

    private ShoreExit.Cell channelCell(BlockPos pos) {
        ShoreExit.Cell cell = shoreCell(pos);
        return cell == ShoreExit.Cell.WATER && !perception.getObserved(pos).getFluidState().isStill()
            ? ShoreExit.Cell.BLOCKED : cell;
    }

    private boolean channelTravel() {
        return terrainTask() || hunt.committed(lastTick) || escapeHeading != null && lastTick - escapedAt < 100
            || active != null && (active.kind() == TaskKind.HUNT_ENTITY || active.kind() == TaskKind.COLLECT_DROPS);
    }

    private boolean tryChannelSwim(ClientPlayerEntity player, int tick, double heading) {
        boolean wet = player.isTouchingWater();
        if (!channelTravel() || !wet && !player.isOnGround() || player.hasVehicle() || crossing.active()
                || player.getAir() < 200
                || player.isInLava() || smeltLoaded || recoveringWorkstation || route.isMidPillar()
                || shoreExit.active() || shoreExit.avoidsReturn(tick, heading) || perception.observedWater().isEmpty()) return false;
        BlockPos feet = player.getBlockPos();
        if (wet) {
            for (int i = 0; i < 2 && channelCell(feet.up()) == ShoreExit.Cell.WATER; i++) feet = feet.up();
            if (!ShoreExit.breathable(feet, this::channelCell)) return false;
        }
        if (!course.startSwim(feet, heading, tick, this::channelCell)) {
            return !wet && !hunt.committed(tick) && (escapeHeading == null || tick - escapedAt >= 100)
                && course.allows(player.getPos(), heading, tick) && surveyRunout(player, heading, tick);
        }
        if (shoreExit.avoidsReturn(tick, course.swimBearing())) {
            course.stopSwim(tick);
            return false;
        }
        return tickChannelSwim(player, tick);
    }

    private boolean prepareChannel(ClientPlayerEntity player, BlockPos bank, int tick) {
        BlockPos feet = player.getBlockPos();
        if (player.isOnGround() && !player.isTouchingWater() && crossing.ready(tick)
                && !course.excludesLaunch(player.getPos(), tick) && perception.visibleHostiles().isEmpty()
                && unfinishedSmelts.isEmpty() && SafeDescent.countBoats(player) > 0) {
            var launch = BoatCrossing.channelLaunch(player.getPos(), bank, course.swimLevel(), this::channelCell);
            if (launch != null && beginCrossing(player, tick, launch, false)) return true;
        }
        if (!SurfaceCourse.safeSwim(player.getHealth(), player.getAir(), !perception.visibleHostiles().isEmpty(),
                Math.hypot(feet.getX() - bank.getX(), feet.getZ() - bank.getZ()), feet.getY() - course.swimLevel())) {
            course.stopSwim(tick);
            return false;
        }
        route.clear();
        sideStepUntil = 0;
        return false;
    }

    private boolean tickChannelSwim(ClientPlayerEntity player, int tick) {
        if (!course.swimming()) return false;
        // A new task or waypoint cannot turn a committed surface crossing into a U-turn.
        if (player.getAir() < 140 || behindRetreat(player.getBlockPos(), course.swimBank())
                || player.getHealth() <= 5 && (player.getAir() < 220 || !perception.visibleHostiles().isEmpty())) {
            if (player.isTouchingWater()) motor.requestJump();
            course.stopSwim(tick);
            return false;
        }
        boolean grounded = player.isOnGround() && !player.isTouchingWater();
        BlockPos bank = course.swimBank();
        if (course.preparingSwim()) {
            if (prepareChannel(player, bank, tick)) return true;
            if (!course.swimming()) return false;
        }
        BlockPos target = course.swimTarget(player.getPos(), grounded, tick, this::channelCell);
        if (target == null) {
            if (grounded && Math.hypot(bank.getX() + 0.5 - player.getX(), bank.getZ() + 0.5 - player.getZ()) < 0.8) {
                shoreExit.land(bank, course.swimBearing(), tick);
                return leaveWater(player, tick);
            }
            return false;
        }
        statusText = "crossing to a clear bank";
        exploreHeadingRad = course.swimBearing();
        motor.moveToward(Vec3d.ofBottomCenter(target), false, player.isTouchingWater(), false, true);
        return true;
    }

    private void walkDryHeading(ClientPlayerEntity player, ClientWorld world, double headingRad, int currentTick, String label) {
        statusText = label;
        if ((player.isTouchingWater() || shoreExit.active()) && leaveWater(player, currentTick)) return;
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
            headingRad = Math.atan2(dz, dx);
        }
        int nx = (int) Math.floor(player.getX() + dx * 0.95);
        int nz = (int) Math.floor(player.getZ() + dz * 0.95);
        if (player.isOnGround() && hasDangerousDropAhead(nx, player.getBlockY(), nz)) {
            if (tryTerrainPassage(player, world, null, currentTick)) return;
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

    /** A dry detour cannot spend a turn's cooldown sprinting into the very pond it is avoiding. */
    private boolean hasDangerousDropAhead(int bx, int by, int bz) {
        BlockState at = perception.getObserved(bx, by, bz);
        if (at == null || Perception.isHazardBlock(at) || !at.getFluidState().isEmpty()) return true;
        if (!Perception.isPassable(at)) return false;
        for (int drop = 1; drop <= 3; drop++) {
            BlockState below = perception.getObserved(bx, by - drop, bz);
            if (below == null || Perception.isHazardBlock(below) || !below.getFluidState().isEmpty()) return true;
            if (Perception.isSolidSupport(below)) return false;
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
        BlockState atFeet = perception.getObserved(bx1, by, bz1);
        BlockState atHead = perception.getObserved(bx1, by + 1, bz1);
        if (atFeet == null || atFeet.getCollisionShape(world, new BlockPos(bx1, by, bz1)).getMax(Direction.Axis.Y) > 1.25) return true;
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

    private boolean surroundedByWater(ClientPlayerEntity player) {
        int water = 0, dry = 0;
        BlockPos feet = player.getBlockPos();
        for (int i = 0; i < 8; i++) {
            double angle = i * Math.PI / 4;
            if (isHeadingIntoWideWater(player, angle)) water++;
            int x = feet.getX() + (int) Math.round(16 * Math.cos(angle));
            int z = feet.getZ() + (int) Math.round(16 * Math.sin(angle));
            for (int y = feet.getY() - 2; y <= feet.getY() + 5; y++) {
                if (ShoreExit.dry(new BlockPos(x, y, z), this::shoreCell)) {
                    dry++;
                    break;
                }
            }
        }
        return TerrainPassage.island(water, dry);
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
        double best = scoreDryHeadings(player, world, currentRad, avoidCurrent, preserveMacro);
        return Double.isFinite(best) ? best : course.bearingOr(currentRad);
    }

    private double scoreDryHeadings(ClientPlayerEntity player, ClientWorld world, double currentRad,
                                    boolean avoidCurrent, boolean preserveMacro) {
        double bestRad = Double.NaN;
        boolean retreating = escapeHeading != null && lastTick - escapedAt < 100;
        boolean detour = !retreating && (course.selecting() || course.committed());
        double bestScore = Double.NEGATIVE_INFINITY;
        boolean reversing = true;
        int by = player.getBlockY();
        Double lavaAudioRad = perception.recentLavaAudioBearing(lastTick);
        int[] farDists = {20, 28, 36, 44};
        for (int i = 0; i < 16; i++) {
            double rad = currentRad + (i * Math.PI * 2.0 / 16.0);
            if (shoreExit.avoidsReturn(lastTick, rad)) continue;
            if (!retreating && !course.allows(player.getPos(), rad, lastTick)) continue;
            boolean reverse = !detour && Math.cos(rad - currentRad) < -0.5;
            if (reverse && !reversing) continue;
            double dx = Math.cos(rad);
            double dz = Math.sin(rad);
            double score = detour ? course.headingScore(player.getPos(), rad)
                : headingContinuityScore(rad, currentRad, surfaceMacroHeadingRad, surfaceMacroHeadingSet, avoidCurrent, preserveMacro);
            if (retreating) score += 60 * (dx * escapeHeading.x + dz * escapeHeading.z);
            else if (!detour) score += survey.headingScore(player.getPos(), rad);

            // The bearing cannot override a blocked jump, an unrevealed drop or a hazard.
            int bx1 = (int) Math.floor(player.getX() + dx * 0.95);
            int bz1 = (int) Math.floor(player.getZ() + dz * 0.95);
            BlockState f = perception.getObserved(bx1, by, bz1);
            BlockState h = perception.getObserved(bx1, by + 1, bz1);
            if (!Perception.isPassable(h) || !h.getFluidState().isEmpty() || hasDangerousDropAhead(bx1, by, bz1)) continue;
            if (!Perception.isPassable(f) && (!Perception.isSolidSupport(f)
                    || !Perception.isPassable(perception.getObserved(bx1, by + 2, bz1)))) continue;
            if (avoidCurrent && (detour || survey.underway()) && Math.abs(wrapAngleRad(rad - currentRad)) < 0.55) score -= 50;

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
            if (!detour && lavaAudioRad != null && !hitWaterClose) {
                score += Math.cos(rad - lavaAudioRad) * 32.0;
            }

            // Coarse 32x32 overland region novelty (prevents backtracking across already-traversed tracts
            // WITHOUT combing tiny 8x8 patches in a tight radius!)
            for (int nd = 28; nd <= 56; nd += 28) {
                int sx = (int) Math.floor(player.getX() + dx * nd);
                int sz = (int) Math.floor(player.getZ() + dz * nd);
                int visits = exploredSurfaceRegions.getOrDefault(surfaceRegionKey(sx, sz), 0);
                double novelty = visits <= 0 ? 10.0 : -14.0 * Math.min(5, visits);
                score += course.committed() ? novelty * 0.18 : novelty;
            }
            if (reverse != reversing || score > bestScore) {
                reversing = reverse;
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
                if (shoreCell(feet.add(dx, 0, dz)) == ShoreExit.Cell.WATER
                        || shoreCell(feet.add(dx, -1, dz)) == ShoreExit.Cell.WATER
                        || shoreCell(feet.add(dx, -2, dz)) == ShoreExit.Cell.WATER) {
                    wetNeighbors++;
                    if (wetNeighbors >= threshold) return true;
                }
            }
        }
        return false;
    }

    private ShoreExit.Cell shoreCell(BlockPos pos) {
        return terrainCell(perception.getObserved(pos));
    }

    static ShoreExit.Cell terrainCell(BlockState state) {
        if (state == null || Perception.isHazardBlock(state)) return ShoreExit.Cell.BLOCKED;
        if (!state.getFluidState().isEmpty()) {
            return state.getFluidState().isIn(net.minecraft.registry.tag.FluidTags.WATER) && !state.blocksMovement()
                ? ShoreExit.Cell.WATER : ShoreExit.Cell.BLOCKED;
        }
        if (Perception.isPassable(state)) return ShoreExit.Cell.OPEN;
        return Perception.isSolidSupport(state) && !(state.getBlock() instanceof LeavesBlock)
            ? ShoreExit.Cell.SOLID : ShoreExit.Cell.BLOCKED;
    }

    private BlockPos findNearestDryShore(ClientPlayerEntity player, ClientWorld world) {
        return shoreExit.findBank(player.getBlockPos(), lastTick, exploreHeadingRad, this::shoreCell);
    }

    private static boolean isBoatUse(Task task) {
        if (task == null || task.kind() != TaskKind.USE_ITEM || task.target() == null) return false;
        String item = VanillaRecipeCatalog.stripNamespace(task.target().trim().toLowerCase(java.util.Locale.ROOT));
        return item.equals("boat") || item.endsWith("_boat") || item.endsWith("_raft");
    }

    private boolean tickBoatUse(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (!isBoatUse(active)) return false;
        if (course.excludesLaunch(player.getPos(), tick)) {
            finishActive("failed", "moving away from a blocked boat launch", tick);
            return true;
        }
        if (player.hasVehicle() || !crossing.ready(tick) || SafeDescent.countBoats(player) == 0) {
            finishActive("failed", "no boat ready for a crossing", tick);
            return true;
        }
        BlockPos destination = active.pos();
        BlockPos water = destination != null && shoreCell(destination) == ShoreExit.Cell.WATER ? destination
            : perception.nearestObserved(perception.observedWater(), player.getBlockPos(), 16, null);
        Task next = queue.peekFirst();
        if (destination == null && next != null && next.kind() == TaskKind.NAVIGATE) destination = next.pos();
        if (destination == null) destination = water;
        double bearing = destination == null ? course.bearingOr(exploreHeadingRad)
            : Math.atan2(destination.getZ() + 0.5 - player.getZ(), destination.getX() + 0.5 - player.getX());
        if (activeTicks >= 100 || isUndergroundOrRoofed(player, world)) {
            String reason = "no reachable open water to launch a boat";
            if (water != null && player.getBlockPos().getSquaredDistance(water) <= 25) {
                noteFailedBank(player, bearing, tick, reason);
            }
            finishActive("failed", reason, tick);
            return true;
        }
        if (beginCrossing(player, tick, bearing, true)) return true;
        statusText = "looking for open water to launch the boat";
        if (!player.isTouchingWater() && surveyRunout(player, bearing, tick)) return true;
        if (water != null && player.getBlockPos().getSquaredDistance(water) > 9) {
            if (navigateToward(player, Pathfinder.Goal.near(water, 2.8),
                    Pathfinder.Options.travel(0, player.getHealth() > 10), tick) == RouteExecutor.Status.STUCK) {
                String reason = "could not reach the water's edge";
                noteFailedBank(player, bearing, tick, reason);
                finishActive("failed", reason, tick);
            }
        } else {
            motor.lookAroundHumanized((float) Math.toDegrees(bearing) - 90, 26, 55, 14, tick, Motor.LookMode.SCAN);
        }
        return true;
    }

    private boolean tryBoatCrossing(ClientPlayerEntity player, ClientWorld world, int tick, double bearing) {
        bearing = course.bearingOr(bearing);
        if (!crossing.ready(tick) || player.hasVehicle() || course.excludesLaunch(player.getPos(), tick)
                || !player.isTouchingWater() && (!player.isOnGround() || tick % 3 != 0)
                || player.isSubmergedInWater() || !unfinishedSmelts.isEmpty()
                || recoveringWorkstation || smeltLoaded || route.isMidPillar() || perception.observedWater().isEmpty()
                || shoreExit.avoidsReturn(tick, bearing) || SafeDescent.countBoats(player) == 0
                || isUndergroundOrRoofed(player, world)) return false;
        if (!player.isTouchingWater() && tryChannelSwim(player, tick, bearing)) return true;
        if (player.getHealth() <= 10 || player.getAir() < 200) return false;
        return beginCrossing(player, tick, bearing, false);
    }

    private boolean surveyRunout(ClientPlayerEntity player, double bearing, int tick) {
        if (!perception.visibleHostiles().isEmpty()) return false;
        Vec3d runout = shoreExit.survey(player.getBlockPos(), bearing, tick, this::channelCell);
        if (runout == null) return false;
        statusText = "checking the far bank for a way inland";
        motor.lookAtPoint(runout, Motor.LookMode.SCAN);
        return true;
    }

    private boolean beginCrossing(ClientPlayerEntity player, int tick, double bearing, boolean explicit) {
        return beginCrossing(player, tick, BoatCrossing.launch(player.getPos(), bearing, explicit, this::channelCell), explicit);
    }

    private boolean beginCrossing(ClientPlayerEntity player, int tick, BoatCrossing.Launch launch, boolean explicit) {
        if (launch == null) return false;
        if (!ensureToolInHotbar(player, SafeDescent::isBoatStack)) {
            statusText = "moving boat to hotbar";
            return gui.isBusy();
        }
        route.clear();
        if (course.swimming()) course.stopSwim(tick);
        sideStepUntil = 0;
        crossingRequest = explicit ? active : null;
        if (shoreExit.active()) shoreExit = new ShoreExit();
        crossing.start(launch, SafeDescent.countBoats(player), tick);
        return continueCrossing(player, tick);
    }

    private boolean continueCrossing(ClientPlayerEntity player, int tick) {
        crossing.tick(client, motor, perception, this::channelCell, tick);
        statusText = crossing.status();
        if (!crossing.active() && crossing.failure() != null) {
            noteFailedBank(player, crossing.bearing(), tick, crossing.failure());
        }
        if (crossingRequest != null && (crossing.aboard() || !crossing.active())) {
            if (active == crossingRequest) {
                if (crossing.aboard()) finishActive("completed", "launched and boarded the boat", tick);
                else finishActive("failed", crossing.failure(), tick);
            }
            crossingRequest = null;
        }
        if (crossing.active() || crossing.failure() != null) return true;
        exploreHeadingRad = crossing.bearing();
        if (crossing.arrival() != null) shoreExit.land(crossing.arrival(), crossing.bearing(), tick);
        exploreProgressAnchor = exploreLastPos = player.getPos();
        exploreAnchorTicks = exploreStuckTicks = islandConfinedTicks = 0;
        return false;
    }

    private boolean tickShoreTravel(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (player.isInLava() || portal.isActive() || descent.isActivelyDescending()
                || client.currentScreen != null || smeltLoaded || reflexes.flood.near(player.getBlockPos())) return false;
        if (crossing.active() && continueCrossing(player, tick)) return true;
        if (player.hasVehicle()) return false;
        if (tickChannelSwim(player, tick)) return true;
        if (isBoatUse(active != null ? active : queue.peekFirst()) && !player.isSubmergedInWater()) {
            if (player.isTouchingWater()) motor.requestJump();
            return false;
        }
        if (!player.isTouchingWater() && shoreExit.surveying(tick) && !shoreExit.active()
                && tryChannelSwim(player, tick, shoreExit.surveyBearing())) return true;
        if (player.isTouchingWater() && tryFloatingMeal(player, tick)) return true;
        if (player.isTouchingWater() && !shoreExit.active() && tryChannelSwim(player, tick, waterBearing(player))) return true;
        if (player.isTouchingWater()) course.enteredWater(player.getPos(), tick);
        if (player.isTouchingWater() && active != null && (!shoreExit.active() || shoreExit.inChannel() && tick % 8 == 0)
                && (active.kind() == TaskKind.EXPLORE || active.kind() == TaskKind.NAVIGATE && overlandWaypoint)
                && tryBoatCrossing(player, world, tick, waterBearing(player))) return true;
        if (shoreExit.active() || player.isTouchingWater() && !isUndergroundOrRoofed(player, world)) {
            return leaveWater(player, tick);
        }
        if (canopyExit != null && !player.isOnGround() && player.getBlockPos().getSquaredDistance(canopyExit) <= 49) {
            motor.moveToward(Vec3d.ofBottomCenter(canopyExit), false, false, false, true);
            statusText = "landing below the canopy";
            return true;
        }
        if (canopyExit != null && player.isOnGround()
                && !(world.getBlockState(player.getBlockPos().down()).getBlock() instanceof LeavesBlock)) {
            canopyExit = null;
        }
        return false;
    }

    private double waterBearing(ClientPlayerEntity player) {
        if (escapeHeading != null && lastTick - escapedAt < 100) return Math.atan2(escapeHeading.z, escapeHeading.x);
        if (hunt.committed(lastTick)) return Math.atan2(hunt.lastSeen().z - player.getZ(), hunt.lastSeen().x - player.getX());
        if (active != null && active.kind() == TaskKind.GATHER_WOOD && activeTargetBlock != null) {
            return Math.atan2(activeTargetBlock.getZ() + 0.5 - player.getZ(), activeTargetBlock.getX() + 0.5 - player.getX());
        }
        if (active != null && active.kind() == TaskKind.NAVIGATE && active.pos() != null) {
            return course.bearingOr(Math.atan2(active.pos().getZ() + 0.5 - player.getZ(),
                active.pos().getX() + 0.5 - player.getX()));
        }
        return course.bearingOr(survey.underway() ? survey.bearing() : exploreHeadingRad);
    }

    private boolean leaveWater(ClientPlayerEntity player, int tick) {
        if (!shoreExit.active()) {
            // Unplanned wet contact disproves the incoming approach. Record that edge
            // before clearing the plan so a fresh search cannot immediately replay it.
            if (player.isTouchingWater() && route.hasPlan()) {
                BlockPos feet = player.getBlockPos();
                for (Pathfinder.Step step : route.currentPlan().steps()) {
                    if (step.to().getX() == feet.getX() && step.to().getZ() == feet.getZ()
                            && Math.abs(step.to().getY() - feet.getY()) <= 1) {
                        route.memory().block(step, tick);
                        break;
                    }
                }
            }
            route.clear();
            canopyExit = null;
            exploreClimbingOut = false;
            sideStepUntil = 0;
        }
        ShoreExit.Step step = shoreExit.tick(player.getPos(), player.isTouchingWater(), player.isOnGround(),
            tick, waterBearing(player), this::shoreCell);
        if (step == null) {
            exploreHeadingRad = shoreExit.heading();
            exploreProgressAnchor = exploreLastPos = player.getPos();
            exploreAnchorTicks = exploreStuckTicks = exploreFlipCount = headingBadFlipStreak = 0;
            exploreClimbCooldownUntilTick = surveyRecenterTick = tick + 60;
            lastHeadingBadFlipTick = tick;
            return false;
        }
        if (step.cut() != null) {
            BlockPos cut = step.cut();
            BlockState wall = perception.getObserved(cut);
            if (!safeMineSite(player, cut) || wall == null || wall.hasBlockEntity() || Perception.isUnbreakable(wall)
                    || wall.isToolRequired() && !hasAnyPickaxe(player) || motor.findAimPoint(cut) == null) {
                shoreExit.reject(tick);
                motor.requestJump();
                return true;
            }
            motor.mineBlock(cut, true, true);
            if (player.isSubmergedInWater() || !player.isOnGround()) motor.requestJump();
            statusText = "cutting a step above the waterline";
            return true;
        }
        if (step.target() == null) {
            motor.lookAroundHumanized((float) Math.toDegrees(shoreExit.heading()) - 90, 24, 55, 10, tick, Motor.LookMode.SCAN);
        } else {
            motor.moveToward(Vec3d.ofBottomCenter(step.target()), false, step.jump(), false, true);
        }
        if (step.jump()) motor.requestJump();
        statusText = step.target() == null ? "looking for a clear bank"
            : shoreCell(step.target()) == ShoreExit.Cell.WATER ? "swimming along the bank" : "climbing out of water";
        return true;
    }

    private BlockPos findImmediateReachableLog(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        BlockPos best = null;
        double score = Double.POSITIVE_INFINITY;
        for (BlockPos p : perception.observedLogs()) {
            double distance = feet.getSquaredDistance(p);
            if (distance > 49 || behindRetreat(feet, p)) continue;
            boolean sameTrunk = lastChoppedLogPos != null && p.getX() == lastChoppedLogPos.getX()
                && p.getZ() == lastChoppedLogPos.getZ();
            double cost = scoreLogTarget(Math.sqrt(distance), p.getY() - feet.getY(), 0, sameTrunk);
            if (cost >= score || !safeMineSite(player, p) || !canAimAt(player, p)
                    || !world.getBlockState(p).isIn(BlockTags.LOGS)) continue;
            best = p;
            score = cost;
        }
        return best;
    }

    private boolean onTreeCanopy(ClientPlayerEntity player, ClientWorld world) {
        if (!player.isOnGround() || player.isTouchingWater() || route.isMidPillar()) return false;
        BlockPos feet = player.getBlockPos();
        return world.getBlockState(feet.down()).getBlock() instanceof LeavesBlock
            && (canopyExit != null || CanopyExit.elevated(feet, this::canopyCell));
    }

    private CanopyExit.Cell canopyCell(BlockPos pos) {
        BlockState state = perception.getObserved(pos);
        if (state == null || !state.getFluidState().isEmpty() || Perception.isHazardBlock(state)) return CanopyExit.Cell.BLOCKED;
        if (state.getBlock() instanceof LeavesBlock || state.isIn(BlockTags.LOGS)) return CanopyExit.Cell.LEAF;
        if (Perception.isSolidSupport(state)) return CanopyExit.Cell.GROUND;
        return Perception.isPassable(state) ? CanopyExit.Cell.OPEN : CanopyExit.Cell.BLOCKED;
    }

    /** Commit to a sighted landing until touchdown. Never probe or cut through an unseen roof. */
    private boolean descendFromTreeCanopy(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        Vec3d pos = player.getPos();
        if (canopyLastPos == null || Math.hypot(pos.x - canopyLastPos.x, pos.z - canopyLastPos.z) > 0.6
                || player.isOnGround() && pos.y < canopyLastPos.y - 0.5) {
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
                return canopyCell(p);
            });
            canopyRetryTick = lastTick + 4;
        }
        if (canopyExit != null) {
            canopySearchTicks = 0;
            motor.moveToLanding(canopyExit);
            return true;
        }
        // Look over the lip to acquire an actual floor. On a continuous crown, move
        // to another supported vantage rather than drilling down or pillaring up.
        if (canopyStuckTicks >= 30) {
            exploreHeadingRad = pickBestDryHeading(player, world, exploreHeadingRad, true, true);
            canopyStuckTicks = 0;
        }
        if (canopySearchTicks++ % 48 < 14) {
            float yaw = (float) Math.toDegrees(exploreHeadingRad) - 90
                + (canopySearchTicks / 48 % 3 - 1) * 65;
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
    private boolean approachAndInteractWorkstation(ClientPlayerEntity player, ClientWorld world, BlockPos pos,
                                                int currentTick, String walkLabel, String openLabel) {
        double eyeDistSq = player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(pos));
        boolean inReach = eyeDistSq <= Motor.REACH_SQ;
        boolean hasLos = inReach && motor.findAimPoint(pos) != null;

        if (hasLos && workstationOpenStuckTicks < 35) {
            workstationOpenStuckTicks++;
            statusText = openLabel;
            return motor.interactBlock(pos);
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
            statusText = openLabel;
            return motor.interactBlock(pos);
        }

        // If already within reach & route couldn't move closer while line-of-sight is still blocked by a corner stone/dirt block,
        // clear that single safe obstructing corner block to restore direct view of the workstation!
        if (!hasLos && inReach && (st == RouteExecutor.Status.COMPLETE || st == RouteExecutor.Status.STUCK)) {
            BlockPos blocker = findSafeOccludingBlock(player, world, pos);
            if (blocker != null) {
                motor.mineBlock(blocker, true, false);
                statusText = "clearing corner to reach workstation";
                return false;
            }
        }
        if (st == RouteExecutor.Status.COMPLETE) {
            workstationOpenStuckTicks = 0;
        }
        statusText = walkLabel;
        return false;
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
        BlockState observed = perception.getObserved(smeltChoreTarget);
        if (observed != null && miningKind(observed).ore()) {
            workOreChore(player, world, smeltChoreTarget, "mining nearby while smelting (" + remSec + "s)", currentTick);
            return true;
        }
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
            || it == Items.GOLD_INGOT || it == Items.EMERALD || it == Items.OBSIDIAN || it == Items.ANCIENT_DEBRIS
            || it == Items.BUCKET || it == Items.WATER_BUCKET || it == Items.FLINT_AND_STEEL || it == Items.SHIELD
            || it instanceof net.minecraft.item.PickaxeItem || it instanceof net.minecraft.item.ArmorItem
            || it == Items.COAL || it == Items.FLINT
            || it == Items.CRAFTING_TABLE || it == Items.FURNACE;
    }

    private ItemEntity findNearbyValuableDrop(ClientPlayerEntity player, double radius) {
        if (perception.visibleDrops().isEmpty()) return null;
        double rSq = radius * radius;
        ItemEntity best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        int stone = GuiHands.countStone(player);
        boolean wantStone = stone < InventoryTriage.STONE_RESERVE || active != null && (
            active.kind() == TaskKind.SMELT && stone < 32
            || (active.kind() == TaskKind.MINE_STONE || active.kind() == TaskKind.GATHER_BLOCK && isStoneRequest(active.target()))
                && stone < active.count());
        boolean lockedFace = active != null && activeTargetBlock != null
            && (active.kind() == TaskKind.MINE_ORE || active.kind() == TaskKind.GATHER_BLOCK);
        boolean wantGravel = active != null && active.kind() == TaskKind.GATHER_FLINT;
        for (ItemEntity item : perception.visibleDrops()) {
            if (ignoredDrops.contains(item.getId())) continue;
            double dSq = item.squaredDistanceTo(player);
            if (dSq > rSq) continue;
            // Don't chase drops perched high up in tree canopies, deep pits, or sitting inside hazard blocks (berry bushes/cacti/lava)!
            double dy = item.getY() - player.getY();
            if (dy > 1.5 || dy < -2.4) continue;
            BlockPos dropPos = item.getBlockPos();
            Item it = item.getStack().getItem();
            boolean high = isHighValueDrop(it);
            if (!high && gui.discarded.near(it, dropPos, player.age)) continue;
            boolean food = Motor.foodScore(item.getStack(), true) > 0;
            if (!dryPassage(dropPos)
                    || (food || it == Items.OBSIDIAN) && perception.isNearKnownLava(dropPos.getX(), dropPos.getY(), dropPos.getZ())) continue;
            boolean requested = active != null && active.kind() == TaskKind.GATHER_BLOCK && active.target() != null
                && !isStoneRequest(active.target())
                && Registries.ITEM.getId(it).getPath().equals(VanillaRecipeCatalog.stripNamespace(active.target()));
            if (!requested && InventoryTriage.isJunkItem(it)) continue;
            boolean meal = food && FoodRecovery.needed(player.getHealth(), player.getHungerManager().getFoodLevel());
            if (lockedFace && !high && !requested && !meal) continue;
            boolean valuable = high || requested
                || item.getStack().isIn(ItemTags.LOGS)
                || (item.getStack().isIn(ItemTags.WOOL) || item.getStack().isIn(ItemTags.BEDS))
                    && !camp.canRest(player)
                || food
                || (wantGravel && it == Items.GRAVEL)
                || (wantStone && (it == Items.COBBLESTONE || it == Items.COBBLED_DEEPSLATE || it == Items.BLACKSTONE));
            if (!valuable || !canPickUp(player, item.getStack())) continue;
            double score = dSq - (meal ? 150.0 : high ? 100.0 : 0.0) - (wantGravel && it == Items.FLINT ? 100.0 : 0.0);
            if (score < bestScore) {
                bestScore = score;
                best = item;
            }
        }
        return best;
    }

    private static boolean canPickUp(ClientPlayerEntity player, ItemStack drop) {
        for (int i = 0; i < 36; i++) {
            ItemStack slot = player.getInventory().getStack(i);
            if (slot.isEmpty() || slot.getCount() < slot.getMaxCount() && ItemStack.areItemsAndComponentsEqual(slot, drop)) return true;
        }
        return false;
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
        treeApproach.clear();
        passage.clear();
        passagePlan = null;
        flintClaim = null;
        placedGravelPos = null;
        yieldAfterCut = false;
        if (TaskPolicy.lavaSurvey(active)) survey.pause();
        if (active != null && active.kind() == TaskKind.CAST_PORTAL && portal.isActive()) portal.clearActive();
        if (active != null) {
            if (tracer != null) {
                tracer.event("task_finish",
                    "kind", active.kind().name().toLowerCase(),
                    "target", active.target(),
                    "outcome", outcome,
                    "detail", detail);
            }
            if (!"completed".equals(outcome) && !"replaced".equals(outcome) && "local".equals(active.source())) {
                localTaskFailureCooldownUntil.put(
                    localCooldownKey(active.kind(), active.target()),
                    tick + LOCAL_TASK_FAILURE_COOLDOWN_TICKS);
            }
            workHistory.record(active, tick, outcome);
            recentReceipts.addLast(new TaskReceipt(active.id(), active.kind().name().toLowerCase(),
                active.target(), outcome, detail, tick));
            while (recentReceipts.size() > 8) recentReceipts.removeFirst();
        }
        if (active != null && active.kind() == TaskKind.SMELT) {
            if (smeltRecovery && unfinishedSmelts.containsKey(placedFurnacePos)) smeltRetryTick = tick + 1200;
            resetSmelt();
        }
        active = null;
        activeTargetBlock = null;
        endMiningTask();
        useItemAttemptTicks = 0;
        waterSearch.endTask();
        waterFillAimStableTicks = waterFillStuckTicks = 0;
        pendingUse = null;
        openedFurnace = null;
        furnacePickup = null;
        resetDropCollection();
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

    /** Frontier approaches may open a short passage, but don't tunnel blindly toward air. */
    private RouteExecutor.Status navigateWalkFirstInOpenCave(ClientPlayerEntity player, Pathfinder.Goal goal, int currentTick) {
        return navigateToward(player, goal, Pathfinder.Options.travel(scaffoldCount(player), player.getHealth() > 10f), currentTick);
    }

    /** Pure helper: prevent 1-tick headingBad ping-pong in tight terrain while reacting immediately to wide water. */
    static boolean shouldFlipForHeadingBad(int currentTick, int lastFlipTick, boolean wideWaterAhead) {
        if (wideWaterAhead) return true;
        return currentTick - lastFlipTick >= 12;
    }

    private boolean clearThrowColumn(BlockPos pos) {
        BlockState body = perception.getObserved(pos);
        BlockState head = perception.getObserved(pos.getX(), pos.getY() + 1, pos.getZ());
        return Perception.isPassable(body) && body.getFluidState().isEmpty()
            && Perception.isPassable(head) && head.getFluidState().isEmpty();
    }

    private float travelYawForDrop(ClientPlayerEntity player) {
        Vec3d motion = player.getVelocity();
        if (motion.horizontalLengthSquared() > 0.0025) return (float) Math.toDegrees(Math.atan2(-motion.x, motion.z));
        BlockPos target = route.hasPlan() ? route.currentPlan().bestNode() : activeTargetBlock;
        if (target != null && !target.equals(player.getBlockPos())) {
            return (float) Math.toDegrees(Math.atan2(player.getX() - target.getX() - 0.5,
                target.getZ() + 0.5 - player.getZ()));
        }
        if (survey.underway() || active != null && active.kind() == TaskKind.NAVIGATE) {
            return (float) Math.toDegrees(waterBearing(player)) - 90;
        }
        return player.getYaw();
    }

    private boolean canTurnToDiscard(ClientPlayerEntity player) {
        return player.isOnGround() && !player.isTouchingWater() && !player.hasVehicle()
            && client.currentScreen == null && perception.visibleHostiles().isEmpty()
            && !player.isOnFire() && player.hurtTime == 0;
    }

    private boolean startTurnAwayDrop(ClientPlayerEntity player, List<Integer> drops) {
        if (drops.isEmpty() || !canTurnToDiscard(player)) return false;
        float yaw = InventoryTriage.throwYaw(player.getPos(), travelYawForDrop(player), this::clearThrowColumn);
        if (Float.isNaN(yaw)) return false;
        pendingDropSlots = new ArrayList<>(drops.size());
        for (int index : drops) {
            pendingDropSlots.add(new InventoryTriage.Discard(index, player.getInventory().getStack(index).copy()));
        }
        pendingDropAimYaw = yaw;
        pendingDropAimTicks = 0;
        motor.lookAtAngles(yaw, -4f, Motor.LookMode.NORMAL);
        return true;
    }

    private boolean tickPendingDrop(ClientPlayerEntity player, int tick) {
        if (pendingDropSlots == null) return false;
        if (canTurnToDiscard(player) && ++pendingDropAimTicks <= 24) {
            motor.lookAtAngles(pendingDropAimYaw, -4f, Motor.LookMode.NORMAL);
            statusText = "turning away to discard clutter";
            if (Math.abs(net.minecraft.util.math.MathHelper.wrapDegrees(pendingDropAimYaw - player.getYaw())) > 4
                    || Math.abs(player.getPitch() + 4f) > 5 || player.getVelocity().horizontalLengthSquared() > 0.0025) {
                return true;
            }
            if (InventoryTriage.clearThrowLane(player.getPos(), player.getYaw(), this::clearThrowColumn)) {
                gui.startDropSlots(pendingDropSlots);
                pendingDropSlots = null;
                lastAutoTriageTick = tick;
                gui.tick();
                return true;
            }
        }
        // A timeout or interrupted turn never grants permission to throw.
        pendingDropSlots = null;
        lastAutoTriageTick = tick;
        if (clearedThisTask && active != null && active.kind() == TaskKind.CLEAR_INVENTORY) {
            finishActive("partial", "discard interrupted before a clear throw", tick);
        }
        return false;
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
            || clean.contains("chicken") || clean.contains("rabbit")
            || clean.equals("cod") || clean.equals("cooked_cod") || clean.equals("salmon") || clean.equals("cooked_salmon");
    }

    private static Item resolveSmeltInput(String target, ClientPlayerEntity p) {
        if (isMeatSmeltTarget(target)) {
            String clean = target.toLowerCase().replace("minecraft:", "").trim();
            if (clean.contains("beef")) return Items.BEEF;
            if (clean.contains("pork")) return Items.PORKCHOP;
            if (clean.contains("mutton")) return Items.MUTTON;
            if (clean.contains("chicken")) return Items.CHICKEN;
            if (clean.contains("rabbit")) return Items.RABBIT;
            if (clean.endsWith("cod")) return Items.COD;
            if (clean.endsWith("salmon")) return Items.SALMON;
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
        // Absence of ingredients is not permission to silently turn an unrelated request into iron.
        if (target == null) return null;
        String id = target.toLowerCase().replace("minecraft:", "").trim();
        if (id.equals("iron") || id.equals("iron_ingot")) return Items.RAW_IRON;
        if (id.equals("gold") || id.equals("gold_ingot")) return Items.RAW_GOLD;
        if (VanillaRecipeCatalog.get().smeltOutputFor(id) == null) return null;
        return Registries.ITEM.get(Identifier.ofVanilla(id));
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
        for (Item item : RawFood.MEATS) if (GuiHands.countItem(p, item) > 0) return item;
        return null;
    }

    private static final class RawFood {
        static final Item[] MEATS = {Items.BEEF, Items.PORKCHOP, Items.MUTTON, Items.SALMON, Items.COD, Items.RABBIT, Items.CHICKEN};
    }

    private static int countRawMeat(ClientPlayerEntity p) {
        int count = 0;
        for (Item item : RawFood.MEATS) count += GuiHands.countItem(p, item);
        return count;
    }

    private static int countCookedMeat(ClientPlayerEntity p) {
        int count = 0;
        for (Item item : RawFood.MEATS) count += GuiHands.countItem(p, cookedOf(item));
        return count;
    }

    private static Item cookedOf(Item raw) {
        if (raw == Items.BEEF) return Items.COOKED_BEEF;
        if (raw == Items.PORKCHOP) return Items.COOKED_PORKCHOP;
        if (raw == Items.MUTTON) return Items.COOKED_MUTTON;
        if (raw == Items.CHICKEN) return Items.COOKED_CHICKEN;
        if (raw == Items.RABBIT) return Items.COOKED_RABBIT;
        if (raw == Items.COD) return Items.COOKED_COD;
        if (raw == Items.SALMON) return Items.COOKED_SALMON;
        return null;
    }
}
