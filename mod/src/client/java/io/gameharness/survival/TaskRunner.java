package io.gameharness.survival;

import com.google.gson.JsonObject;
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
import net.minecraft.registry.RegistryKey;
import net.minecraft.world.World;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.FurnaceScreen;
import net.minecraft.client.gui.screen.ingame.GenericContainerScreen;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.EndermanEntity;
import net.minecraft.entity.passive.AnimalEntity;
import net.minecraft.entity.vehicle.AbstractBoatEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.BoatItem;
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
        CLEAR_BLOCK,
        HUNT_ENTITY,
        PLACE_BLOCK,
        INTERACT_BLOCK,
        USE_ITEM,
        RECOVER_ITEMS,
        SLEEP,
        CAMP,
        BARTER,
        TRADE,
        ENGAGE,
        SEARCH_ROOMS,
        EYE
    }

    record Task(
        String id,
        TaskKind kind,
        String target,     // recipe name, ore kind ("coal"|"iron"|"diamond"), smelt input ("raw_iron"|"raw_meat")
        int count,         // target total inventory count, blocks/distance, or maximum ingots for BARTER
        BlockPos pos,      // optional explicit target coordinate
        boolean safeMode,  // safe staircase vs fast
        String source,      // "model" queue, "field" conditional model work or "local" execution
        String prerequisite
    ) {
        Task(String id, TaskKind kind, String target, int count, BlockPos pos, boolean safeMode, String source) {
            this(id, kind, target, count, pos, safeMode, source, null);
        }
    }

    record TaskReceipt(String id, String kind, String target, String outcome, String detail, int tick, String reasonCode) {
        TaskReceipt(String id, String kind, String target, String outcome, String detail, int tick) {
            this(id, kind, target, outcome, detail, tick, "");
        }
    }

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
    final EyeSearch eyes;
    private final StrongholdRooms rooms = new StrongholdRooms();
    private final StrongholdDescent stronghold = new StrongholdDescent();
    final RangedSkill ranged;
    private PiglinBarter barter;
    private FletcherTrade trade;
    private FurnaceBatch.FirstLoad firstLoad = new FurnaceBatch.FirstLoad();
    private int nextEquipTick;
    private boolean equippingArmor;
    private DeathMemory deathMemory;
    private ProgressMonitor progressMonitor;
    private BehaviorTracer tracer;

    private final ArrayDeque<Task> queue = new ArrayDeque<>();
    private final ArrayDeque<TaskReceipt> recentReceipts = new ArrayDeque<>();
    private final OrderLedger orders = new OrderLedger();
    private final EndBranches branches = new EndBranches();
    java.util.function.Consumer<TaskReceipt> receiptObserver = receipt -> {};
    private Task effortTask;
    private int effortTick = -1;
    private boolean dispatchStopped;
    private boolean openingAvailable, continuationOpening;
    private int openingStart;
    private String openingGate, openingSurvey;
    private String openingFollowup;
    private int openingBasis;
    private boolean openingWalkOnly;
    private int openingView = -1;
    final FieldWork fieldWork = new FieldWork();
    private final FastWork fast = new FastWork();
    private FastWork.Attempt settlingFast;
    private FastWork.Option releasedPickup;
    private int releasedAt;
    final Encounter encounters = new Encounter();
    private Pathfinder.Plan encounterRoute;
    private long encounterAim = -1;
    private String pendingEncounterParent;
    private int pendingEncounterTicks;
    private final LocalObservation observation = new LocalObservation();
    private PortalOptions portalOptions = PortalOptions.EMPTY;

    PortalOptions portalOptions() { return portalOptions; }
    private final Set<BlockPos> blacklistedTargets = new HashSet<>();
    private final Set<Integer> ignoredDrops = new HashSet<>();
    private final java.util.Map<Integer, Integer> dropChaseCounts = new java.util.HashMap<>();

    private Task active;
    private boolean changingPlan;
    private int finishResourceUntil;
    private final TaskPolicy.Workspace torchWorkspace = new TaskPolicy.Workspace();
    private final TaskPolicy.Workspace pickWorkspace = new TaskPolicy.Workspace();
    private final LootOrder.Leads lootLeads = new LootOrder.Leads();
    private LootOrder loot;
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
    private String diagnosticOrder;
    private boolean diagnosticSubmitted;
    private int localSeq;

    // Task-specific transient state
    private BlockPos activeTargetBlock;
    private BlockPos placedTablePos;
    private final WorkstationPlacement placement = new WorkstationPlacement();
    private final PlacementClearance placementClearance = new PlacementClearance();
    private final CraftBatch craftBatch = new CraftBatch();
    private BlockPos placedFurnacePos;
    private int smeltReadyTick = -1;
    private int smeltWaitTick = -1;
    private int smeltOpenTick = -1;
    private int smeltPlacementTick = -1;
    private int smeltFurnacesBefore;
    private boolean smeltOwnsFurnace;
    private FurnaceWindow furnaceWindow = new FurnaceWindow();
    private FurnaceWindow.Held heldFurnace;
    private boolean smeltRecovery;
    private boolean smeltFuelFailed;
    private FurnaceBatch.Output smeltOutput = new FurnaceBatch.Output();
    private record SmeltClaim(String target, int count, Item input, Item output, boolean placed, int observed) {}
    private final Map<BlockPos, SmeltClaim> unfinishedSmelts = new HashMap<>();
    private int smeltRetryTick;
    private boolean smeltLoaded;
    private boolean smeltCollecting;
    private Item smeltInputItem;
    private Item smeltOutputItem;
    private WorkstationRecovery packing;
    private PickupClaim flintClaim;
    private int lastGravelCut = -100;
    private int workstationOpenStuckTicks;
    private int branchDirIndex;
    private BlockPos branchWaypoint;
    private final BranchMine branch = new BranchMine();
    private int descentLateralTicks;
    private int surfaceClimbDetourTicks;
    private BlockPos surfaceClimbDetourTarget;
    private BlockPos surfaceClimbDetourOrigin;
    private int surfaceClimbNextDetourTick;
    private final StairApproach stairApproach = new StairApproach();
    private ShoreExit shoreExit = new ShoreExit();
    private BoatCrossing crossing = new BoatCrossing();
    private BoatCourse sailing;
    private final BoatLaunch boatLaunch = new BoatLaunch();
    private final BoatReturn boatReturn = new BoatReturn();
    private record FloatingBoat(Task owner, int id, BlockPos bank, double onward, int started) {}
    private FloatingBoat floatingBoat;
    private Task crossingRequest;
    private double exploreHeadingRad = 0.7;
    private Vec3d escapeHeading;
    private int escapedAt;
    private double surfaceMacroHeadingRad = 0.7;
    private boolean surfaceMacroHeadingSet;
    private SurfaceSurvey survey = new SurfaceSurvey();
    private final SurfaceCourse course = new SurfaceCourse();
    private final SeekProgress seeks = new SeekProgress();
    private ResourceExpedition expedition = seeks.surface();
    private final CaveJourney caveJourney = seeks.cave;
    private Identifier expeditionDimension;
    private final TerrainPassage passage = new TerrainPassage();
    private Pathfinder.Plan passagePlan;
    private BlockPos rimProbe;
    private boolean rimAbove;
    private int nextRimProbe, nextPassageTick, nextBlockSwap, nextDetourCheck;
    private final TravelProgress travelProgress = new TravelProgress();
    private HuntPursuit hunt = new HuntPursuit();
    private Identifier preyDimension;
    private final FoodRecovery foodRecovery;
    private HarvestPickup harvestPickup;
    private BlockPos pursuitRoute;
    private final LedgeExit.Search shelfSearch = new LedgeExit.Search();
    private BlockPos ledgeExit;
    private BlockPos ledgeCut;
    private int ledgeCutUntil;
    private BlockPos blockedLedgeFloor;
    private int blockedLedgeUntil;
    private int ledgeSearchTicks;
    private int ledgeRetryTick;
    private int huntLootAtStart;
    private boolean overlandWaypoint;
    private int overlandDetourUntil;
    private int surveyRecenterTick;
    private int sideStepUntil;
    private Pathfinder.Plan sideStepPlan;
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
    private final OreRecovery quarry = new OreRecovery();
    private BlockPos oreStep;
    private Task oreAttempt;
    private int oreBeforeAttempt;
    private int oreThreatTick = -1;
    private List<CombatPlanner.ThreatInfo> oreThreats = List.of();
    private final TreeApproach treeApproach = new TreeApproach();
    private final TrunkAccess trunkAccess = new TrunkAccess();
    private LeafPickup leafPickup;
    private Vec3d ledgeLastPos;
    private int ledgeStuckTicks;
    private int dropChaseEntityId = -1;
    private PickupPassage.Sighting lowPickup;
    private final java.util.Map<Integer, PickupPassage.Refusal> refusedPockets = new java.util.HashMap<>();
    private boolean clearedThisTask;
    private int rockBrokenCount;
    private int soilBlocksBroken;
    private int lastAutoTriageTick = -240;
    private int nextTrimCheck;
    private int lastAutoTorchTick = -300;
    private int nextLightingStop;
    private boolean autoTorchSessionActive;
    private List<InventoryTriage.Discard> pendingDropSlots;
    private float pendingDropAimYaw;
    private float pendingTravelYaw;
    private boolean pendingBulkTrim;
    private InventoryTriage.Pocket pendingPocket;
    private int pocketSide, pocketInspectTicks;
    private int pendingDropAimTicks;
    private int useItemAttemptTicks;
    private ItemUse pendingUse;
    private BlockPos pouredWater;
    private Task miningWaterOwner;
    private final ObsidianCut obsidianCut = new ObsidianCut();
    private BlockPos openedFurnace;
    private Item furnacePickup;
    private int smeltDryRetryTicks;
    private int lastHeadingBadFlipTick = -100;
    private int headingBadFlipStreak;
    private final ChestVisit.Memory containers = new ChestVisit.Memory();
    private final ChestVisit.Approach chestApproach = new ChestVisit.Approach();
    private ChestVisit chestVisit;
    private int waterFillAimStableTicks;
    private final WaterSearch waterSearch = new WaterSearch();
    private int waterFillCooldownTicks;
    private int waterFillStuckTicks;
    private BlockPos placedGravelPos;
    private final MiningFace.Pursuit minePursuit = new MiningFace.Pursuit();
    private final OreAccess oreAccess = new OreAccess();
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
        this.foodRecovery = reflexes.foodRecovery;
        this.descent = descent;
        this.caves = caves;
        this.portal = portal;
        this.goal = goal;
        this.camp = new Camp(client, motor, perception, gui, this::spareStock);
        eyes = new EyeSearch(client, motor, perception, gui);
        ranged = new RangedSkill(client, motor, perception, gui);
        pathfinder.setFloodResponse(reflexes.flood);
        pathfinder.setRouteMemory(route.memory());
        route.setFloodResponse(reflexes.flood);
        route.setPickStaging(this::stageTravelPick);
        reflexes.flood.setPortal(portal);
    }

    static boolean expectedTransfer(Task task, RegistryKey<World> from, RegistryKey<World> to,
                                    boolean enteringCast, boolean gateObserved) {
        if (task.kind() == TaskKind.CAST_PORTAL)
            return enteringCast && from == World.OVERWORLD && to == World.NETHER;
        if (!gateObserved) return false;
        Block field = gate(task);
        if (field == Blocks.NETHER_PORTAL)
            return from == World.OVERWORLD && to == World.NETHER || from == World.NETHER && to == World.OVERWORLD;
        return field == Blocks.END_PORTAL && (from == World.OVERWORLD && to == World.END
            || from == World.END && to == World.OVERWORLD);
    }

    void dimensionChanged(int tick, RegistryKey<World> from, RegistryKey<World> to) {
        recentReceipts.clear();
        openingAvailable = false;
        var entry = portal != null && from == World.OVERWORLD && to == World.NETHER ? portal.entryAt(tick) : null;
        if (active != null) {
            var field = gate(active);
            boolean matchingTarget = activeTargetBlock != null;
            if (entry != null && field != null) {
                matchingTarget = field == Blocks.NETHER_PORTAL && matchingTarget
                    && entry.interiorCells().contains(activeTargetBlock);
                if (!matchingTarget) entry = null;
            }
            if (entry != null && active.kind() == TaskKind.CAST_PORTAL && !entry.equals(portal.site())) entry = null;
            boolean crossing = expectedTransfer(active, from, to,
                entry != null && portal.enteringBuiltPortal(), matchingTarget);
            if (crossing && active.id().equals(openingGate)) {
                openingStart = tick;
                openingView = -1;
                openingAvailable = true;
            }
            finishActive(crossing ? "completed" : "replaced", crossing
                ? "entered " + to.getValue() : "unexpected transfer to " + to.getValue(), tick);
        }
        openingGate = openingSurvey = null;
        resetWork(false, entry);
    }

    void resetForLife() {
        openingAvailable = false;
        openingGate = openingSurvey = null;
        recentReceipts.clear();
        resetWork(true, null);
    }

    private void resetWork(boolean respawned, PortalCaster.ShoreSite entered) {
        standing.reset();
        acceptedOrdinaryWork = false;
        nextOptions = nextReview = 0;
        localEvaluation = null;
        openingFollowup = null;
        openingWalkOnly = false;
        reflexes.cancelShelterRequest();
        eyes.resetForLife();
        rooms.reset();
        stronghold.reset();
        ranged.reset();
        barter = null;
        trade = null;
        route.memory().reset();
        stairApproach.clear();
        travelWatch.reset();
        changingPlan = false;
        torchWorkspace.clear();
        route.lighting.reset();
        pickWorkspace.clear();
        lastAutoTorchTick = -300;
        nextLightingStop = 0;
        lastAutoTriageTick = -240;
        nextTrimCheck = 0;
        pickupRouteId = -1;
        loot = null;
        reflexes.enderman = null;
        lootLeads.clear();
        pursuitGoal = null;
        orders.clear();
        encounters.clear();
        encounterRoute = null;
        encounterAim = -1;
        pendingEncounterParent = null;
        pendingEncounterTicks = 0;
        reflexes.followHunt(null, null);
        branches.clear();
        effortTask = null;
        effortTick = -1;
        if (portal != null) portal.replacingWith(null, -1);
        chestVisit = null;
        containers.clear();
        chestApproach.clear();
        fieldWork.clear();
        fast.reset();
        releasedPickup = null;
        settlingFast = null;
        observation.clear();
        portalOptions = PortalOptions.EMPTY;
        queue.clear();
        active = null;
        activeTargetBlock = null;
        resetMiningFace();
        if (respawned) camp.onRespawn();
        else camp.cancel();
        nextEquipTick = 0;
        escapeHeading = null;
        equippingArmor = false;
        placedTablePos = null;
        placement.reset();
        placementClearance.clear();
        craftBatch.clear();
        resetSmelt();
        unfinishedSmelts.clear();
        heldFurnace = null;
        smeltRetryTick = 0;
        packing = null;
        workstationOpenStuckTicks = 0;
        branchWaypoint = null;
        branch.reset();
        descentLateralTicks = 0;
        route.clear();
        gui.abort();
        blacklistedTargets.clear();
        trunkAccess.clear();
        obsidianCut.reset();
        ignoredDrops.clear();
        refusedPockets.clear();
        gui.discarded.clear();
        dropChaseCounts.clear();
        autoTorchSessionActive = false;
        pendingDropSlots = null;
        pendingDropAimTicks = 0;
        useItemAttemptTicks = 0;
        pendingUse = null;
        pouredWater = openedFurnace = null;
        miningWaterOwner = null;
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
        if (portal != null) portal.endVisit(entered);
    }

    void setSafeExcavationMode(boolean safe) { this.safeExcavationMode = safe; }
    boolean isSafeExcavationMode() { return safeExcavationMode; }
    String statusText() { return statusText; }

    // Only copy checks already performed for a real dispatch. A diagnostic
    // must not launch its own search, consume a rule or retire a sighting.
    private final StandingWork standing = new StandingWork();
    private final boolean rankAdvice = Boolean.getBoolean("gh.agent.immediate_work");
    private boolean acceptedOrdinaryWork;
    private int nextOptions, nextReview;
    private JsonObject localEvaluation;
    private String dispatchReason = "not sampled";

    void publishStanding(JsonObject root, int tick) {
        var running = standing.current(active);
        if (running != null) root.add("standby", running.snapshot(tick));
        if (standing.armed(active)) root.addProperty("delegatedJob", active.id());
        var safety = reflexes.safetyProgress();
        if (safety.active()) {
            var guard = new JsonObject();
            guard.addProperty("method", safety.method());
            guard.addProperty("effect", safety.effect());
            guard.addProperty("effectTick", safety.effectTick());
            guard.addProperty("stalledTicks", safety.stalledTicks());
            guard.addProperty("revisions", safety.revisions());
            guard.addProperty("reconsider", safety.reconsider());
            guard.addProperty("urgent", safety.urgent());
            root.add("safetyProgress", guard);
        }
        var measured = motor.locomotion().outcome();
        if (measured != null && measured.progress().status() != MotionProgress.Status.CLEAR) {
            var sample = measured.progress();
            var motion = new JsonObject();
            motion.addProperty("status", sample.status().name());
            motion.addProperty("contacts", sample.contacts());
            motion.addProperty("vetoes", sample.vetoes());
            motion.addProperty("pathMm", Math.round(1000 * sample.path()));
            motion.addProperty("netMm", Math.round(1000 * sample.net()));
            motion.addProperty("reflex", measured.reflex());
            root.add("motionProgress", motion);
        }
    }
    void explainDispatch(com.google.gson.JsonObject row) {
        row.addProperty("dispatch", row.get("safety").getAsBoolean() ? "reflex" : dispatchReason);
        publishStanding(row, lastTick);
        row.addProperty("queueDepth", queue.size());
        if (!queue.isEmpty()) row.addProperty("queueHead", queue.getFirst().id());
        row.addProperty("fieldPending", fieldWork.pending());
        row.addProperty("branchPending", branches.pending());
        row.addProperty("branchReady", branches.ready());
        row.addProperty("branchDeferred", branches.deferred());
        row.addProperty("fastPending", fast.pending());
        row.addProperty("fastChoices", fast.offered().size());
        if (localEvaluation != null) row.add("localEvaluation", localEvaluation);
        row.addProperty("switching", changingPlan);
        row.addProperty("stopped", dispatchStopped);
    }

    void traceOptions(com.google.gson.JsonObject snapshot, int tick) {
        if (tracer == null) return;
        var choices = new com.google.gson.JsonObject();
        choices.addProperty("tick", tick);
        choices.addProperty("monoNs", Long.toString(System.nanoTime()));
        for (String key : List.of("onEnd", "lastBranch", "fieldWork", "fastOptions", "appliedPlan"))
            if (snapshot.has(key)) choices.add(key, snapshot.get(key));
        tracer.event("dispatch_options", choices);
    }
    void arriving(String status) { statusText = status; }
    Task activeTask() { return active != null ? active : fast.task(); }
    // A critical observation gap invalidates all future work, including
    // permissions that could otherwise start in the next life.
    void stopDispatch() {
        if (dispatchStopped) return;
        dispatchStopped = true;
        branches.clear();
        dismissFast(lastTick, "dispatch stopped");
        cancelEncounter();
        revokeEffects(lastTick);
        if (active != null) {
            changingPlan = true;
            finishResourceUntil = 0;
        }
    }

    Task effortTask(int tick) { return tick == effortTick ? effortTask : null; }

    void enableOpening() { openingAvailable = true; }

    void enableContinuation() { continuationOpening = openingAvailable = true; }
    boolean continuationOpening() { return continuationOpening; }
    boolean openingContact() {
        return active != null && active.id().equals(openingGate) && activeTargetBlock != null && !changingPlan;
    }

    boolean openingOffered(int tick) {
        return openingView >= 0 && canStart(tick);
    }

    static boolean distantOnly(List<CombatPlanner.ThreatInfo> contacts) {
        return contacts.stream().allMatch(t -> Double.isFinite(t.dist()) && t.dist() > 40
            && !t.occluded() && !t.firingLine() && !t.rangedDrawing() && !t.primed() && !t.tridentRisk());
    }

    // Loss of sight is not an approach. For a short reversible walk
    // charge the full uncertainty in a remembered contact's position to
    // the stand-off, even when its last velocity was directed away.
    static boolean distantMemory(List<Perception.RememberedHostile> missing, Vec3d here, int tick) {
        for (var contact : missing) {
            int age = tick - contact.lastSeenTick();
            if (age < 0 || contact.lastCreeperSwelling() || contact.lastRangedDrawing()
                    || contact.lastCreeperFuse() > 0) return false;
            double uncertainty = age * Math.max(.5, contact.lastVel().length());
            double closest = contact.lastPos().distanceTo(here) - uncertainty;
            if (!Double.isFinite(closest) || closest <= 40) return false;
        }
        return true;
    }

    private boolean quietFooting(ClientPlayerEntity player, int tick) {
        return !perception.isCombatFlowActive() && !perception.hasIncomingArrow()
            && distantMemory(perception.occludedHostiles(), player.getPos(), tick) && perception.canSurvey(player)
            && distantOnly(perception.activeThreats(player)) && safeForFood(player, tick)
            && tick - perception.lastHurtTick() >= 40;
    }

    private boolean canCheckFooting(int tick) {
        if (!continuationOpening || !awaitingOpening(tick) || client == null || client.world == null
                || client.world.getRegistryKey() != World.NETHER) return false;
        var player = client.player;
        return ActorObservations.stableBody(player, this, perception)
            && player.getHealth() >= 14 && player.getHungerManager().getFoodLevel() >= 10
            && quietFooting(player, tick) && portalStep(player) == null && exitRoute(player, 12) != null;
    }

    boolean footingOffered(int tick) { return openingView >= 0 && canCheckFooting(tick); }

    private boolean leavingPortal() {
        if (openingStart == 0 || client == null || client.player == null || client.world == null
                || client.world.getRegistryKey() != World.OVERWORLD) return false;
        var field = perception.getObserved(client.player.getBlockPos());
        return field != null && field.isOf(Blocks.NETHER_PORTAL);
    }

    boolean awaitingOpening(int tick) {
        return openingAvailable && tick > 0 && tick >= openingStart && tick - openingStart <= 120 && !diagnosticOrderOnly() && !dispatchStopped
            && !changingPlan && queue.isEmpty() && (active == null || "local".equals(active.source()));
    }

    boolean canStart(int tick) {
        return awaitingOpening(tick) && !leavingPortal() && client != null && client.world != null
            && (client.world.getRegistryKey() == World.OVERWORLD
                || continuationOpening && client.world.getRegistryKey() == World.NETHER)
            && ActorObservations.canStart(client.player, this, perception)
            && (!continuationOpening || client.player.getHealth() >= 14 && client.player.getHungerManager().getFoodLevel() >= 10);
    }

    boolean portableRest(ClientPlayerEntity player) {
        return client.world.getRegistryKey() == World.OVERWORLD && BedRest.night(client.world.getTimeOfDay())
            && camp.canPlaceBed(player);
    }

    boolean openPassage(ClientPlayerEntity player) {
        return client.world.getRegistryKey() == World.NETHER && perception.canSurvey(player)
            && perception.outlook.openHere(player.getBlockPos());
    }

    Pathfinder.Plan exitRoute(ClientPlayerEntity player, int budget) {
        if (!player.isOnGround() || !perception.canSurvey(player)
                || client.world.getRegistryKey() != World.NETHER && !isUndergroundOrRoofed(player, client.world))
            return null;
        return exitRoute("", perception.walkingFeet(player), player.getRotationVec(1), budget);
    }

    private Pathfinder.Plan exitRoute(String id, BlockPos feet, Vec3d look, int budget) {
        return observation.exits.find(id, perception, pathfinder, feet, look, budget,
            p -> !behindRetreat(feet, p) && !reflexes.flood.near(p) && !portal.protects(p)
                && (client == null || !camp.owns(p)));
    }

    BlockPos portalStep(ClientPlayerEntity player) {
        return portalStep(perception.walkingFeet(player), player.getPos(), perception::getObserved);
    }

    // Only the field at the feet or an adjacent supported step, including
    // partial-height floors. No approach path, corners, digging or bridging.
    static BlockPos portalStep(BlockPos feet, Vec3d pos, java.util.function.Function<BlockPos, BlockState> seen) {
        for (int i = -1; i < BRANCH_DIRECTIONS.length; i++) {
            var p = i < 0 ? feet : feet.offset(BRANCH_DIRECTIONS[i]);
            if (p.toBottomCenterPos().squaredDistanceTo(pos) > 1.55 * 1.55) continue;
            var low = seen.apply(p);
            if (low == null || !low.isOf(Blocks.NETHER_PORTAL)) continue;
            var head = seen.apply(p.up());
            if (head != null && head.isOf(Blocks.NETHER_PORTAL) && Perception.isSolidSupport(seen.apply(p.down())))
                return p;
        }
        return null;
    }

    // Give the host the first usable stance. A discretionary scout can jump
    // off that stance before the reply crosses the two asynchronous mailboxes.
    // The short grace applies only to scouting. Never delay rescue or real work.
    boolean firstOpeningView(int tick) {
        if (openingView >= 0 || !canStart(tick) && !canCheckFooting(tick)) return false;
        openingView = tick;
        return true;
    }

    boolean reserveOpeningStance(int tick) {
        return awaitingOpening(tick) && !leavingPortal() && (openingView < 0 ? tick - openingStart <= 24 : tick - openingView < 12);
    }

    String openingRefusal(StrategistBridge.IncomingPlan plan, int tick) {
        var work = plan.tasks().getFirst();
        boolean footing = work.kind() == TaskKind.EXPLORE && LocalObservation.FOOTING.equals(work.target());
        if (continuationOpening != (plan.openingStock() != null) || plan.basisTick() < openingStart
                || plan.basisVisit() != (openingStart == 0 ? 1 : 2)) return "opening scope changed";
        if (footing) {
            if (openingView < 0 || !continuationOpening || !awaitingOpening(tick) || client == null
                    || client.world == null || client.world.getRegistryKey() != World.NETHER)
                return "opening walk expired or another job started";
            var body = client.player;
            if (!ActorObservations.stableBody(body, this, perception)
                    || body.getHealth() < 14 || body.getHungerManager().getFoodLevel() < 10)
                return "opening walk needs stable inventory and dry healthy footing";
            if (!quietFooting(body, tick)) return "opening walk lost its safety margin";
            if (portalStep(body) != null) return "a portal is in the opening path";
        } else if (!openingOffered(tick)) return "opening no longer matches the live spawn";
        var player = client.player;
        if (continuationOpening) {
            var stock = plan.openingStock();
            if (stock.armor() != player.getArmor() || stock.meals() != GuiHands.countEdibleFood(player, false)) return "opening supplies changed";
            if (footing) return exitRoute(player, work.count()) != null ? "" : "no reversible opening route within budget";
            if (work.kind() == TaskKind.INTERACT_BLOCK) return openingStart == 0 && portalStep(player) != null ? "" : "lost portal step";
            if (work.kind() == TaskKind.SLEEP) return portableRest(player) ? "" : "bed site changed";
            if (work.kind() == TaskKind.EXPLORE && LocalObservation.EXITS.equals(work.target()))
                return exitRoute(player, work.count()) != null ? "" : "no opening exit in range";
            if (client.world.getRegistryKey() == World.NETHER) return openPassage(player) ? "" : "lost opening passage";
        }
        BlockPos feet = player.getBlockPos();
        // Every directly reachable log comes from this same observed set.
        // Avoid another aim or path search just to recheck the lead.
        boolean logLead = perception.nearestObserved(perception.observedLogs(), feet, 96, null) != null;
        boolean surface = (continuationOpening || !logLead) && client.world.getLightLevel(net.minecraft.world.LightType.SKY, feet) >= 12
            && client.world.isSkyVisible(feet.up()) && !belowSurfaceRim(player);
        return plan.matchesOpening(logLead, surface, GuiHands.countLogs(player)) ? "" : "opening no longer matches the live spawn";
    }

    List<Task> queuedTasks() { return new ArrayList<>(queue); }
    boolean emptyContainer(BlockPos at) { return at != null && containers.depleted(at); }
    List<OrderLedger.Disposition> liveOrders() { return orders.liveOrders(); }
    List<TaskReceipt> executionReceipts() { return orders.executionReceipts(); }

    private void cancelEncounter() {
        if (!encounters.bound()) return;
        encounters.pause();
        releaseEncounterRoute();
        reflexes.followHunt(null, null);
        releaseEncounterAim();
    }

    void acceptEncounter(String planId, Encounter.Grant grant, boolean replace, int tick) {
        if (replace || grant != null) cancelEncounter();
        encounters.accept(planId, grant, replace, tick);
        encounterReceipt(tick);
    }

    com.google.gson.JsonObject encounterState(int tick) { return encounters.state(tick); }

    /** Revisit a replacement delayed by an airborne tick even if combat
     * still owns movement on landing. Keep all normal commitment checks. */
    Task beforeReflexes(int tick) {
        if (standing.visitStart < 0) standing.visitStart = tick;
        if (changingPlan && !dispatchStopped && !queue.isEmpty() && (queue.getFirst().kind() == TaskKind.BUILD_SHELTER
                || BlazeVolley.hunting(queue.getFirst()) || encounters.follows(queue.getFirst())))
            yieldToPlan(tick);
        // A pickup can release the next order. Give that order its own
        // baseline before the same tick's defensive movement.
        if (reconcileLoot(physicalOrder(), tick)) reconcileLoot(physicalOrder(), tick);
        if (dispatchStopped) encounters.stop("observation gap", tick);
        else if (encounters.open() && client != null && client.player != null)
            observeEncounter(client.player, physicalOrder(), tick);
        encounterReceipt(tick);
        var work = combatOrder();
        if (standing.current(work) != null) {
            // The retained order may still receive a late pickup, but a
            // search for evidence cannot start an offensive action.
            reflexes.followHunt(null, null);
            reflexes.enderman = null;
            releaseEncounterAim();
            return null;
        }
        var scoped = encounters.owns(work);
        if (!scoped) releaseEncounterAim();
        reflexes.followHunt(work, scoped ? encounters : null);
        var claim = blazeWork();
        if (claim != null && !scoped && client != null && client.player != null && client.world != null
                && client.world.getRegistryKey() == World.NETHER
                && BlazeHunt.knownSite(perception, perception.walkingFeet(client.player), work.pos()))
            claim.blaze.observeSite(tick, client.player.getPos(), claim.pursuit, perception.activeThreats(client.player));
        if (claim != null && client != null && client.player != null && inventorySettled()
                && !fieldWork.beyondReach(work, client.player.getBlockPos(), tick)
                && !mustFinishAction(tick) && !motor.isMining() && canPickUp(client.player, claim.item().getDefaultStack())) {
            if (!scoped) {
                for (var drop : perception.visibleDrops()) {
                    if (!drop.isAlive() || !drop.getStack().isOf(claim.item()) || ignoredDrops.contains(drop.getId())
                            || gui.discarded.near(claim.item(), drop.getBlockPos(), client.player.age)) continue;
                    claim.sight(claim.item(), drop.getId(), drop.getPos(), tick, item -> GuiHands.countItem(client.player, item));
                    break;
                }
            }
            reflexes.followBlaze(claim, () -> blazeWork() == claim);
        }
        reflexes.enderman = scoped ? encounters.claim().enderman
            : loot != null && loot.owner == work ? loot.enderman : null;
        return work;
    }

    private boolean reconcileLoot(Task work, int tick) {
        if (changingPlan || !LootOrder.applies(work) || client == null || client.player == null || !inventorySettled())
            return false;
        if (loot != null && loot.owner == work) {
            loot.observeDeath(tick, id -> client.world.getEntityById(id) instanceof LivingEntity mob
                && mob.isDead() && !mob.isRemoved()
                && Registries.ENTITY_TYPE.getId(mob.getType()).getPath().equals(FoodRecovery.target(work)));
        }
        return settleLoot(work, item -> GuiHands.countItem(client.player, item), tick);
    }

    /** The head can already be fighting before foreground dispatch. Never
     * transfer its baseline or a pickup to a later identical order. */
    boolean settleLoot(Task work, java.util.function.ToIntFunction<Item> count, int tick) {
        if (changingPlan || !LootOrder.applies(work) || work != physicalOrder()) return false;
        if (loot == null || loot.owner != work) loot = new LootOrder(work, count, tick);
        if (!loot.acquired(count, tick)) return false;
        if (active == null) active = queue.removeFirst();
        finishActive("completed", loot.report(), tick);
        return true;
    }

    Task combatOrder() { return encounters.order(physicalOrder()); }

    /** The head must have its own pickup baseline before elective movement.
     * A paused encounter returns its travel parent, never a new hunt. */
    LootOrder blazeWork() {
        var order = combatOrder();
        if (!BlazeVolley.hunting(order)) return null;
        if (encounters.owns(order)) return encounters.claim();
        return loot != null && loot.owner == order && ("model".equals(order.source()) || "field".equals(order.source()))
            ? loot : null;
    }

    private Task physicalOrder() {
        // A pending landing or paid transfer can keep the old task alive
        // after replacement. Only self-defense remains authorized meanwhile.
        if (changingPlan || dispatchStopped) return null;
        return active != null ? active : queue.peekFirst();
    }

    private void releaseEncounterRoute() {
        if (encounterRoute != null && route.currentPlan() == encounterRoute) route.clear();
        encounterRoute = null;
    }

    private void releaseEncounterAim() {
        if (encounterAim >= 0 && motor.aimRevision() == encounterAim) motor.clearAim();
        encounterAim = -1;
    }

    private void encounterReceipt(int tick) {
        var receipt = encounters.takeReceipt();
        if (receipt == null) return;
        releaseEncounterRoute();
        recordReceipt(receipt);
        if (tracer != null) tracer.event("encounter_finish", encounters.state(tick));
    }

    private void observeEncounter(ClientPlayerEntity player, Task parent, int tick) {
        if (!encounters.follows(parent) && !encounters.bound()) {
            if (queue.stream().noneMatch(encounters::follows)) encounters.stop("parent journey ended", tick);
            return;
        }
        boolean pending = !encounters.bound();
        var mob = encounters.visible(perception, player.getPos());
        encounters.observe(parent, tick, player.getPos(), Encounter.sighting(mob),
            inventorySettled() ? item -> GuiHands.countItem(player, item) : null);
        if (!encounters.bound()) return;
        if (pending && tracer != null) tracer.event("encounter_bound", encounters.state(tick));
        if (!encounters.controls(parent)) return;
        int elapsed = active == parent ? effectiveActiveTicks(activeTicks, climbTicksSpent)
            : parent.id().equals(pendingEncounterParent) ? pendingEncounterTicks : 0;
        if (elapsed >= taskLimit(parent, perception.isDiagnosticRevealOres())
                || fieldWork.beyondReach(parent, player.getBlockPos(), tick)) {
            encounters.stop("journey budget exhausted", tick);
            return;
        }
        var claim = encounters.claim();
        for (var drop : perception.visibleDrops()) {
            if (!drop.isAlive() || !drop.getStack().isOf(claim.item()) || !encounters.acceptsDrop(drop.getPos())
                    || ignoredDrops.contains(drop.getId()) || gui.discarded.near(claim.item(), drop.getBlockPos(), player.age))
                continue;
            claim.sight(claim.item(), drop.getId(), drop.getPos(), tick, item -> GuiHands.countItem(player, item));
            encounters.stop("collecting witnessed drop", tick);
            break;
        }
        if (mob == null || !encounters.allows(claim.owner, mob.getId(), tick)) return;
        // A real attacker may interrupt even a continuously visible opportunity.
        // Revise permission before reflexes decide which threat needs defense.
        if (mustFinishAction(tick) || motor.isMining() || !player.isOnGround() || player.hasVehicle()
                || player.isOnFire() || player.isTouchingWater() || player.isInLava() || perception.hasIncomingArrow()
                || perception.activeThreats(player).stream().anyMatch(t -> t.entityId() != mob.getId()
                    && (t.dist() < 10 || SurvivalReflexes.shouldPreemptForThreat(t, false,
                        tick - perception.lastAttackTick() <= 60, player.getHealth())))) {
            encounters.pause();
            return;
        }
        BlockPos feet = player.getBlockPos(), target = mob.getBlockPos();
        if (reflexes.combatStance() == CombatPlanner.CombatStance.FLEE
                || reflexes.combatStance() == CombatPlanner.CombatStance.SHELTER
                || player.getHealth() < 12 || player.getHungerManager().getFoodLevel() <= 6
                || reflexes.disengaged(mob.getId(), tick) || behindRetreat(feet, target)
                || reflexes.flood.near(feet) || reflexes.flood.near(target) || !Encounter.exit(perception, feet, target)) {
            encounters.stop("unsafe stance or no clear disengagement", tick);
        } else if (!canPickUp(player, claim.item().getDefaultStack())) {
            encounters.stop("no room for encounter loot", tick);
        } else if (BlazeVolley.hunting(claim.owner)) {
            var landing = Encounter.landing(perception, target);
            if (landing == null || encounters.walk(pathfinder, perception, feet, landing) == null)
                encounters.stop("no witnessed walk to the likely drop", tick);
            else if (Motor.bestHotbarWeaponScore(player) < 6.5 && (GuiHands.countItem(player, Items.BOW) == 0
                    || !encounters.canShoot(claim.owner, mob.getId(), tick, GuiHands.countItem(player, Items.ARROW))))
                encounters.stop("no suitable weapon or authorized shot", tick);
        }
    }
    List<TaskReceipt> recentReceipts() { return new ArrayList<>(recentReceipts); }
    int rockBrokenCount() { return rockBrokenCount; }
    int soilBlocksBroken() { return soilBlocksBroken; }
    BlockPos activeSmeltFurnacePos() { return smeltLoaded ? placedFurnacePos : null; }
    int activeSmeltRemainingTicks(int currentTick) { return smeltLoaded ? Math.max(0, smeltReadyTick - currentTick) : 0; }

    boolean confirmedSmeltWait(int tick) { return smeltWaitTick == tick && smeltCooking(tick); }

    private boolean smeltCooking(int tick) { return smeltLoaded && tick < smeltReadyTick; }

    java.util.function.Consumer<JsonObject> effectObserver = fact -> {};
    private final JsonObject observedEffects = new JsonObject();
    private int effectSequence;

    /** Observe prior inputs even while a reflex, fall or menu owns this tick. */
    void observeEffects(int tick) {
        observation.beginTick(tick);
        var player = client.player;
        if (player == null) return;
        var used = player.getActiveItem();
        int hunger = player.getHungerManager().getFoodLevel();
        var meal = foodRecovery.meal;
        boolean urgent = FoodRecovery.needed(player.getHealth(), hunger);
        meal.observe(tick, player.isUsingItem() && Motor.foodScore(used, true) > 0 ? used.getItem() : null,
            item -> GuiHands.countItem(player, item), hunger, urgent, inventorySettled());
        boolean shortMeal = urgent && !dispatchStopped && inventorySettled() && GuiHands.countEdibleFood(player, false) == 0
            && foodRecovery.canPrepare(tick) && !changingPlan && !smeltCommitted()
            && !isLocalTaskOnCooldown(TaskKind.SMELT, "raw_meat", tick);
        boolean supplied = shortMeal && spareMeat(player) != null;
        var known = supplied ? perception.nearestObserved(perception.observedFurnaces(),
            player.getBlockPos(), 12, unfinishedSmelts.keySet()) : null;
        meal.canStart(shortMeal, 0, supplied ? 1 : 0, supplied && (GuiHands.countItem(player, Items.FURNACE) > 0
            || known != null && !camp.reservesFurnace(known)),
            supplied ? GuiHands.singleLoadFuel(player.getInventory(), this::spareStock, client.world.getFuelRegistry()::getFuelTicks) : 0);
        var now = effects(tick);
        for (String area : List.of("meal", "camp", "inventory", "furnace")) {
            var value = now.getAsJsonObject(area);
            if (value.equals(observedEffects.get(area))) continue;
            observedEffects.add(area, value);
            var delta = value.deepCopy();
            delta.addProperty("area", area);
            delta.addProperty("sequence", ++effectSequence);
            effectObserver.accept(delta);
        }
    }

    JsonObject effects(int tick) {
        var out = new JsonObject();
        var player = client.player;
        out.addProperty("sequence", effectSequence);
        out.add("meal", foodRecovery.meal.describe(GuiHands.countEdibleFood(player, false), countRawMeat(player),
            FoodRecovery.needed(player.getHealth(), player.getHungerManager().getFoodLevel()),
            FoodRecovery.cooking(active) || foodRecovery.mealExpected(tick)));
        out.add("camp", camp.effects());
        out.add("inventory", gui.effects());
        var fire = new JsonObject();
        fire.addProperty("phase", smeltCollecting ? "collecting" : smeltLoaded ? "cooking"
            : smeltPlacementTick >= 0 ? "placing" : smeltCommitted() ? "checking" : "idle");
        if (placedFurnacePos != null) fire.add("site", Camp.coordinates(placedFurnacePos));
        if (smeltInputItem != null) fire.addProperty("item", Registries.ITEM.getId(smeltInputItem).getPath());
        if (active != null && active.kind() == TaskKind.SMELT) fire.addProperty("count", active.count());
        fire.addProperty("collected", smeltOutput.collected());
        var outstanding = new com.google.gson.JsonArray();
        unfinishedSmelts.forEach((site, claim) -> {
            var entry = new JsonObject();
            entry.add("site", Camp.coordinates(site));
            entry.addProperty("item", Registries.ITEM.getId(claim.input()).getPath());
            entry.addProperty("phase", claim.observed() < 0 ? "unconfirmed" : "observed");
            entry.addProperty("count", Math.max(0, claim.observed()));
            outstanding.add(entry);
        });
        fire.add("outstanding", outstanding);
        out.add("furnace", fire);
        return out;
    }

    /** The scheduler invokes this only after accepting the supersession. */
    void revokeEffects(int tick) {
        camp.retire(tick);
        if (trade != null) trade.interrupt();
        foodRecovery.releasePreparation();
        pendingDropSlots = null;
        pendingPocket = null;
        autoTorchSessionActive = false;
        if (active != null && (active.kind() == TaskKind.GATHER_FOOD || FoodRecovery.hunt(active))) hunt.release();
        gui.retire(this::protectedStock);
    }

    private int spareStock(Item item, int held) {
        return SupplyReserve.free(item, held, foodRecovery.owns(active) || camp.active() ? null : active,
            queue, client.player.getInventory());
    }

    private Item spareMeat(ClientPlayerEntity player) {
        for (Item item : RawFood.MEATS)
            if (spareStock(item, GuiHands.furnaceStock(player.getInventory(), item)) > 0) return item;
        return null;
    }

    private boolean smeltCommitted() {
        return active != null && active.kind() == TaskKind.SMELT && placedFurnacePos != null
            && (smeltPlacementTick >= 0 || smeltOwnsFurnace || unfinishedSmelts.containsKey(placedFurnacePos));
    }

    private static String smeltGoal(String target) {
        String id = target.trim().toLowerCase().replace("minecraft:", "");
        return switch (id) {
            case "iron", "raw_iron" -> "iron_ingot";
            case "gold", "raw_gold" -> "gold_ingot";
            case "food", "meat" -> "raw_meat";
            default -> id;
        };
    }

    static boolean sameSmelt(Task current, Task next) {
        return current.kind() == TaskKind.SMELT && next != null && next.kind() == TaskKind.SMELT
            && current.target() != null && next.target() != null && Objects.equals(current.pos(), next.pos())
            && smeltGoal(current.target()).equals(smeltGoal(next.target()));
    }

    // Replacing a quota doesn't replace the paid fire, its timer or the transfer
    // receipt. A smaller request still collects anything already in the furnace.
    private boolean reviseSmelt(Task next) {
        if (smeltRecovery || !sameSmelt(active, next)) return false;
        active = next;
        var claim = unfinishedSmelts.get(placedFurnacePos);
        if (claim != null) claimSmelt(claim.observed());
        return true;
    }

    private void claimSmelt(int observed) {
        unfinishedSmelts.put(placedFurnacePos,
            new SmeltClaim(active.target(), active.count(), smeltInputItem, smeltOutputItem, smeltOwnsFurnace, observed));
    }

    static boolean reuseFurnace(Task next, BlockPos site, int input, int carried) {
        return next != null && next.kind() == TaskKind.SMELT && (next.pos() == null || next.pos().equals(site))
            && input > 0 && carried < Math.max(1, next.count());
    }

    private boolean canReuseFurnace(ClientPlayerEntity player, int tick) {
        Task next = queue.peekFirst();
        if (active != null || packing.item != Items.FURNACE || !packing.fresh()
                || changingPlan || dispatchStopped || player.getBlockPos().getSquaredDistance(packing.site) > 36
                || !client.world.getBlockState(packing.site).isOf(Blocks.FURNACE)
                || camp.reservesFurnace(packing.site)
                || unfinishedSmelts.containsKey(packing.site)) return false;
        if (next == null && !branches.ready() && !diagnosticOrderOnly() && fieldWork.waitingBatch(r -> true)
                && !camp.active() && !foodRecovery.meal.available() && !FoodRecovery.needed(player.getHealth(),
                    player.getHungerManager().getFoodLevel())) {
            var here = handoff(player, tick);
            if (!here.settling() && here.blocked().isEmpty() && !here.incoming()) {
                next = fieldWork.chooseBatch(here.feet(), tick, fieldConditions(player, tick, here, false));
                if (next != null) {
                    queue.addFirst(next);
                    if (tracer != null) tracer.event("field_order", "id", next.id(), "kind", "smelt",
                        "target", next.target(), "count", next.count());
                }
            }
        }
        if (next == null || next.kind() != TaskKind.SMELT) return false;
        Item input = resolveSmeltInput(next.target(), player);
        Item output = resolveSmeltOutput(input);
        if (output == null || !reuseFurnace(next, packing.site, GuiHands.countItem(player, input),
                smeltOutputCount(player, next.target(), output))) return false;
        smeltInputItem = input;
        smeltOutputItem = output;
        return true;
    }

    private void resetSmelt() {
        // Pausing an unrelated smelt can happen after the serving was admitted.
        if (foodRecovery.owns(active)) foodRecovery.releasePreparation();
        foodRecovery.endCooking();
        placedFurnacePos = null;
        smeltLoaded = smeltCollecting = smeltOwnsFurnace = smeltRecovery = smeltFuelFailed = false;
        smeltReadyTick = smeltWaitTick = smeltOpenTick = smeltPlacementTick = -1;
        smeltOutput = new FurnaceBatch.Output();
        furnaceWindow = new FurnaceWindow();
        firstLoad = new FurnaceBatch.FirstLoad();
        smeltInputItem = smeltOutputItem = null;
        smeltDryRetryTicks = 0;
    }

    // Keep ownership, never a timer, across an interruption. Only a fresh look at this
    // exact furnace can resume a paid batch. Don't chase a distant site during a retreat.
    private Task recoverSmeltTask(ClientPlayerEntity player, int tick) {
        // Only canReuseFurnace can defer pickup here. Keep ownership, but
        // re-open and verify a clean furnace before touching the next batch.
        if (packing != null) {
            placedFurnacePos = packing.site;
            smeltOwnsFurnace = true;
            endRecovery();
            return queue.removeFirst();
        }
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
        if (route != null) route.lighting.attachTracer(tracer);
        if (portal != null) portal.attachTracer(tracer);
    }

    /** Prepared fixtures wait for their single explicit order. They still use
     * the same admission, safety, interruption and recovery paths. */
    void useDiagnosticOrderOnly(String order) {
        diagnosticOrder = Objects.requireNonNull(order);
    }

    boolean diagnosticOrderOnly() { return diagnosticOrder != null; }

    boolean authorizeSubmission(StrategistBridge.IncomingPlan plan) {
        if (!diagnosticOrderOnly()) return !plan.prepared();
        if (diagnosticSubmitted || !plan.matchesFixture(diagnosticOrder)) return false;
        diagnosticSubmitted = true;
        return true;
    }

    boolean inventorySettled() {
        return !autoTorchSessionActive && (trade == null || !trade.committed()) && gui.workspaceSettled();
    }

    /** Keep an input in flight, not the unrelated task that happened to issue it.
     * Re-evaluate on every dispatch so a reply received during a click, a jump or
     * an individual cut doesn't sit behind several minutes of excavation. */
    private boolean mustFinishAction(int tick) {
        return finishingLanding() || gui.isBusy() || pendingDropSlots != null || pendingUse != null || furnacePickup != null || chestVisit != null
            || ledgeCut != null && tick < ledgeCutUntil
            || barter != null && barter.committed() || trade != null && trade.committed()
            || eyes.committed() || camp.settling() || smeltCommitted() || passageCommitted() || route.isMidPillar() || route.isMidBridge()
            || crossing.active() || course.swimming() || descent.isActivelyDescending() || !portal.canPause()
            || miningFace.working(tick) || committedOreWork() || foodRecoveryCommitted()
            || obsidianCut.committed(tick)
            || active != null && active.kind() == TaskKind.CRAFT && gui.state() != GuiHands.State.IDLE
            || client != null && client.player != null && !client.player.isOnGround() && !client.player.isTouchingWater()
                && !client.player.hasVehicle();
    }

    private boolean finishingLanding() {
        if (active == null || client == null || client.player == null || client.player.isTouchingWater()
                || client.player.isInLava() || client.player.isOnFire()) return false;
        return (stoneTask() || active.kind() == TaskKind.DIG_DOWN || active.kind() == TaskKind.EXPLORE_CAVE)
            && route.overLanding(client.player.getBlockPos());
    }

    private void yieldToPlan(int tick) {
        if (!changingPlan || mustFinishAction(tick)) return;
        if (tick < finishResourceUntil && !oreTask() && (activeTargetBlock != null || hunt.committed(tick))) return;
        if (autoTorchSessionActive) {
            gui.abort();
            autoTorchSessionActive = false;
        }
        finishActive("replaced", "released after committed action", tick);
    }

    boolean reserveSearch(String plan, FieldWork.Rule rule, int basis) {
        if (dispatchStopped || changingPlan || branches.pending() || active != null && "field".equals(active.source())
                && orders.finalSearch(rule.after()) == null) return false;
        if (!fieldWork.reserve(plan, rule, basis, orders)) return false;
        dismissFast(lastTick, "strategic alternative");
        return true;
    }

    OrderLedger.Admission applyModelPlan(List<Task> tasks, boolean replaceQueue, Boolean safeMode,
            SafeDescent.Method descentMethod, int basisTick, int currentTick) {
        return applyModelPlan(tasks, replaceQueue, safeMode, descentMethod, basisTick, currentTick, null);
    }

    OrderLedger.Admission applyModelPlan(List<Task> tasks, boolean replaceQueue, Boolean safeMode,
            SafeDescent.Method descentMethod, int basisTick, int currentTick, Set<String> seenIds) {
        return applyModelPlan(tasks, replaceQueue, safeMode, descentMethod, basisTick, currentTick, seenIds, null);
    }

    OrderLedger.Admission applyModelPlan(List<Task> tasks, boolean replaceQueue, Boolean safeMode,
            SafeDescent.Method descentMethod, int basisTick, int currentTick, Set<String> seenIds,
            StrategistBridge.IncomingPlan plan) {
        if (dispatchStopped) return OrderLedger.decline(tasks, "observation gap, dispatch stopped").admission();
        // A plan can arrive on the same tick as the inventory update. Settle
        // the old physical order first so a delayed retry cannot spend it twice.
        if (loot != null && loot.owner == combatOrder()) reconcileLoot(loot.owner, currentTick);
        Task current = changingPlan ? null : active;
        // The order ID survives completion of the frame and ignition. A
        // replacement based on an unfinished frame has not seen this change.
        // A fresh revision may still choose to postpone the crossing.
        if (replaceQueue && current != null && current.kind() == TaskKind.CAST_PORTAL
                && tasks != null && !tasks.isEmpty() && portal != null && portal.finishingSince(basisTick, currentTick)) {
            return OrderLedger.decline(tasks, "portal finishing or igniting, reassess current site").admission();
        }
        boolean firstOrder = queue.isEmpty() && (current == null || FieldWork.observation(current));
        if (portal != null && tasks != null && tasks.stream().anyMatch(t -> portal.expiredFrame(t, basisTick)))
            return OrderLedger.decline(tasks, "portal quote expired, reassess the frame").admission();
        Task previous = queue.isEmpty() ? current : queue.getLast();
        var proposal = plan == null || plan.onEnd() == null ? null
            : plan.onEnd().stream().map(rule -> rule.bind(perception)).toList();
        class Checked {
            boolean expiredEncounter;
            boolean omitSettledEncounter;
            String omission = "";
            List<EndBranches.Rule> alternatives;
        }
        var checked = new Checked();
        var change = orders.admit(active, changingPlan, queue, tasks == null ? List.of() : tasks, replaceQueue,
            seenIds, basisTick, currentTick, this::satisfiedNow, this::recordReceipt, (jobs, replacing, slots) -> {
                if (plan == null) return "";
                var alternatives = EndBranches.resolve(proposal, plan.tasks(), jobs, replacing, slots);
                if (!plan.goalComplete() && plan.tasks().isEmpty() && alternatives == null && plan.encounter() == null
                        && plan.fieldWork() == null && seenIds.stream().anyMatch(id -> !id.startsWith("fast-"))
                        && jobs.stream().noneMatch(job -> seenIds.contains(job.id())))
                    return "retained work has ended";
                var grant = plan.encounter();
                checked.expiredEncounter = grant != null && !grant.revoke() && !replaceQueue && tasks.isEmpty()
                    && plan.basisWorkIds().contains(grant.job()) && jobs.stream().allMatch(FieldWork::observation)
                    && branches.settledJourney(grant.job(), basisTick, alternatives);
                // A paid shot can settle after the journey and during the
                // next decision. Keep the newly ordered trip, without
                // granting combat on a pre-settlement stock observation.
                checked.omitSettledEncounter = grant != null && !grant.revoke() && !encounters.open()
                    && recentReceipts.stream().anyMatch(r -> r.tick() > basisTick && "encounter".equals(r.kind()))
                    && !plan.basisWorkIds().contains(grant.job())
                    && slots.stream().anyMatch(d -> d.id().equals(grant.job()) && "waiting".equals(d.status()))
                    && jobs.stream().anyMatch(j -> j.id().equals(grant.job()) && Encounter.travel(j));
                String refusal = checked.omitSettledEncounter ? ""
                    : encounters.refusal(grant, basisTick, jobs, checked.expiredEncounter);
                if (!refusal.isEmpty()) return refusal;
                Task newTail = !jobs.isEmpty() && slots.stream().anyMatch(d ->
                    "waiting".equals(d.status()) && d.id().equals(jobs.getLast().id())) ? jobs.getLast() : null;
                boolean keepField = plan.appendIdle() || !replacing && plan.fieldWork() == null;
                var selection = newTail == null ? branches.amendment(alternatives, jobs, replacing, basisTick)
                    : EndBranches.independent(alternatives, newTail,
                    rule -> fieldWork.repeats(rule, plan.fieldWork(), keepField),
                    id -> plan.basisWorkIds().contains(id) && jobs.stream().noneMatch(t -> t.id().equals(id))
                        && recentReceipts.stream().anyMatch(r -> r.id().equals(id) && r.tick() > basisTick
                            && !"interrupted".equals(r.outcome())));
                checked.alternatives = selection.rules();
                checked.omission = selection.notice();
                var options = selection.rules() == null && !replacing && newTail == null ? branches.rules() : selection.rules();
                if (options != null && options.stream().anyMatch(rule -> fieldWork.repeats(rule, plan.fieldWork(), keepField)))
                    return "outcome duplicates field work";
                return branches.refusal(selection.rules(), replacing, jobs, basisTick,
                    fieldWork.conditional() && keepField, newTail);
            });
        if (!change.admission().accepted()) return change.admission();
        if (!diagnosticOrderOnly() && (perception == null || !perception.isDiagnosticRevealOres())) {
            standing.admit(plan == null ? List.of() : plan.intents(), change, queue);
            if (plan != null && !plan.prepared() && !plan.intents().isEmpty() && change.admission().addsOrders())
                acceptedOrdinaryWork = true;
        }
        dismissFast(currentTick, "strategic revision");
        if (change.replacing() || change.admission().addsOrders()) fast.supersede();
        openingAvailable = false;
        if (plan != null && plan.openingStock() != null && change.admission().addsOrders()) {
            var work = plan.tasks().getFirst();
            if (work.kind() == TaskKind.INTERACT_BLOCK) openingGate = work.id();
            if (work.kind() == TaskKind.EXPLORE) openingSurvey = work.id();
            if (plan.tasks().size() == 2) {
                openingFollowup = plan.tasks().getLast().id();
                openingBasis = basisTick;
            }
        } else openingGate = null;
        var alternatives = checked.alternatives;
        branches.revise(alternatives, change.replacing() || plan != null && plan.goalComplete(),
            change.retained(), queue, currentTick);
        if (alternatives != null) orders.forgetPartial();
        if (change.admission().addsOrders()) fieldWork.ordersAdded(orders);

        if (safeMode != null) safeExcavationMode = safeMode;
        if (descent != null && descentMethod != null) descent.setPreferredMethod(descentMethod);
        if (change.replacing()) {
            waterSearch.stop.clear();
            seeks.replaced(change.retained(), queue);
        }
        if (change.refill() != null) waterSearch.stop.appended(previous, change.refill());

        Task retained = change.retained();
        if (portal != null && change.admission().addsOrders()) {
            portal.bindQueuedFrames(tasks, queue, basisTick);
            if (change.replacing() || firstOrder && !queue.isEmpty()) {
                portal.replacingWith(change.replacing() && retained != null ? retained : queue.peekFirst(), basisTick);
            }
        }
        if (revokeSmeltSpend(current, change) && gui.revokeFurnaceSpend(this::protectedStock)) {
            // A split deposit may have committed only some clicks. Keep
            // the claim and inspect it again before any revised load.
            smeltOpenTick = -1;
        }
        if (retained != null && retained != current) {
            if (TaskPolicy.lavaSurvey(retained)) {
                active = retained;
                if (client != null && client.player != null) requestSurfaceSurvey(active, client.player.getPos());
                if (passage.target() == null && !route.isMidPillar()) route.clear();
            } else if (!reviseSmelt(retained)) {
                active = retained;
            }
        }
        if (current != null && change.replacing() && retained == null) {
            revokeEffects(currentTick);
            Task first = queue.getFirst();
            var it = queue.iterator();
            it.next();
            boolean recoveryOrder = FoodRecovery.alternative(first, it.hasNext() ? it.next() : null);
            var player = client == null ? null : client.player;
            // A withdrawn field grant may settle a committed action, but it
            // cannot use the optional grace period to start another cut.
            boolean finishResource = !recoveryOrder && !"field".equals(current.source()) && player != null
                && (shouldPreserveLockedResourceTask(current.kind(), activeTargetBlock != null, first.kind(),
                    player.getHealth(), activeTargetBlock == null ? Double.POSITIVE_INFINITY
                        : player.getBlockPos().getSquaredDistance(activeTargetBlock))
                    || preserveSurfaceWork(first, currentTick));
            changingPlan = true;
            finishResourceUntil = finishResource ? currentTick + 40 : currentTick;
            yieldToPlan(currentTick);
        } else if (!replaceQueue && current != null && "local".equals(current.source())
                && (current.kind() == TaskKind.EXPLORE || current.kind() == TaskKind.EXPLORE_CAVE)
                && change.admission().dispositions().stream().anyMatch(d -> "waiting".equals(d.status()))) {
            changingPlan = true;
            finishResourceUntil = currentTick;
            yieldToPlan(currentTick);
        }
        if (checked.expiredEncounter) {
            return new OrderLedger.Admission(true, "journey ended, encounter expired, matched its outcome",
                change.admission().dispositions());
        }
        if (checked.omitSettledEncounter)
            return new OrderLedger.Admission(true, "earlier encounter settled, travel accepted without new combat",
                change.admission().dispositions());
        if (plan != null) acceptEncounter(plan.planId(), plan.encounter(),
            replaceQueue && (change.admission().addsOrders() || plan.goalComplete()), currentTick);
        if (!checked.omission.isEmpty())
            return new OrderLedger.Admission(true, checked.omission,
                change.admission().dispositions());
        return change.admission();
    }

    private void recordReceipt(TaskReceipt receipt) {
        recentReceipts.addLast(receipt);
        while (recentReceipts.size() > 24) recentReceipts.removeFirst();
        receiptObserver.accept(receipt);
    }

    private boolean satisfiedNow(Task task) {
        ClientPlayerEntity player = client.player;
        if (player == null || !gui.stockSettled()) return false;
        int target = Math.max(1, task.count());
        String item = task.target() == null ? "" : VanillaRecipeCatalog.stripNamespace(
            task.target().trim().toLowerCase(java.util.Locale.ROOT));
        return switch (task.kind()) {
            case GATHER_WOOD -> GuiHands.countLogs(player) >= target;
            case MINE_STONE -> GuiHands.countStone(player) >= target;
            case GATHER_FLINT -> GuiHands.countItem(player, Items.FLINT) >= target;
            case FILL_WATER -> GuiHands.countItem(player, Items.WATER_BUCKET) > 0;
            case GATHER_FOOD -> GuiHands.countEdibleFood(player, false) + countRawMeat(player) >= target;
            case CLEAR_INVENTORY -> InventoryTriage.freeSlots(player) >= target;
            case MINE_ORE -> {
                Perception.OreKind ore = gatherOreKind(item);
                yield ore != null && GuiHands.countItem(player, OreRecovery.drop(miningKind(ore))) >= target;
            }
            case GATHER_BLOCK -> {
                if (TrunkAccess.aggregate(item)) yield GuiHands.countLogs(player) >= target;
                if (isStoneRequest(item)) yield GuiHands.countStone(player) >= target;
                Item drop = gatheredOreDrop(item);
                if (drop != null) yield GuiHands.countItem(player, drop) >= target;
                yield GuiHands.inventoryCounts(player).getOrDefault(item, 0) >= target;
            }
            case SMELT -> {
                Item output = active != null && sameSmelt(active, task) && smeltOutputItem != null
                    ? smeltOutputItem : resolveSmeltOutput(resolveSmeltInput(item, player));
                yield FurnaceBatch.Output.stocked(target, smeltOutputCount(player, item, output));
            }
            case CRAFT -> {
                GuiHands.RecipeId recipe = parseRecipe(item);
                if (item.equals("planks")) yield GuiHands.countPlanks(player) >= target;
                if (item.equals("boat")) yield SafeDescent.countBoats(player) >= target;
                if (recipe != null && recipe.output != null) yield GuiHands.countItem(player, recipe.output) >= target;
                yield GuiHands.inventoryCounts(player).getOrDefault(item, 0) >= target;
            }
            case NAVIGATE -> {
                double radius = Math.max(1.5, task.count() > 0 ? task.count() : 2.5);
                yield atWaypoint(player, task.pos(), radius);
            }
            default -> false;
        };
    }

    com.google.gson.JsonObject campState(int tick) { return camp.describe(tick); }

    private void applyFloodPivot(ClientPlayerEntity player, int tick) {
        if (reflexes.flood.takeBreathRecovery()) {
            route.clear();
            route.clearStairHint();
            replanCooldown = 0;
            if (shoreExit.active()) shoreExit.reject(tick);
            if (course.swimming()) course.stopSwim(tick);
        }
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
        if (!camp.active()) {
            route.clear();
            camp.begin(active, tick);
        }
        Camp.Result result = camp.tick(player, tick);
        statusText = camp.status();
        if (result != Camp.Result.RUNNING) {
            finishActive(result.outcome(), statusText, tick);
        } else if (camp.destination() != null) {
            BlockPos destination = camp.destination();
            var nav = navigateToward(player, Pathfinder.Goal.near(destination, camp.pickupPending() ? 0.5 : 1.65),
                Pathfinder.Options.surface(camp.settling() ? 0 : scaffoldCount(player), !camp.settling() && player.getHealth() > 10f), tick);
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

    private boolean leavingPursuit(int tick) { return escapeHeading != null && tick - escapedAt < 100; }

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
            ledgeExit = null;
            hunt.release();
            activeTargetBlock = lastChoppedLogPos = null;
            treeApproach.clear();
            // Drop the route, not the inventory baseline or an unsettled break receipt.
            endMiningTask();
            exploreHeadingRad = surfaceMacroHeadingRad = Math.atan2(heading.z, heading.x);
            surfaceMacroHeadingSet = true;
        }
        if (escapeHeading == null || tick - escapedAt >= 300 || smeltLoaded || packing != null
                || descent.isActivelyDescending() || portal.isActive() || client.currentScreen != null) return false;
        Task work = active != null ? active : queue.peekFirst();
        if (work != null) {
            switch (work.kind()) {
                case GATHER_WOOD, MINE_STONE, MINE_ORE, EXPLORE, EXPLORE_CAVE, NAVIGATE,
                     GATHER_BLOCK, GATHER_FLINT, GATHER_FOOD, HUNT_ENTITY, COLLECT_DROPS -> { }
                default -> { return false; }
            }
            if (work.kind() == TaskKind.NAVIGATE && behindRetreat(player.getBlockPos(), work.pos())) {
                if (active == null) active = queue.pollFirst();
                finishActive("partial", "waypoint leads back toward pursuers", tick);
            }
        }
        if (!leavingPursuit(tick)) return false;
        // A quiet, defended return to a named site has a destination. Do
        // not turn a short withdrawal into another open-ended expedition.
        if (BlazeVolley.hunting(work) && world.getRegistryKey() == World.NETHER
                && BlazeHunt.knownSite(perception, perception.walkingFeet(player), work.pos())
                && quietForSpawner(player, tick) && tick - escapedAt >= 16
                && BlazeHunt.equipped(reflexes.combatStance(), player.getHealth(), player.getHungerManager().getFoodLevel(),
                    Motor.bestHotbarWeaponScore(player), Motor.isShieldReady(player))) return false;
        exploreForResources(player, world, tick, "leaving the pursuit area");
        return true;
    }

    void observeTravel(ClientPlayerEntity player, boolean safetyActive, int tick) {
        if (player.getVehicle() instanceof AbstractBoatEntity boat)
            boatReturn.mounted(boat, crossing.mountedBoat(boat), tick);
        else boatReturn.expire(crossing, tick);
        if (safetyActive) dismissFast(tick, "safety took control");
        settleFast(player, tick);
        if (encounters.bound()) {
            if (safetyActive) encounters.claim().defense(tick);
            encounters.defensiveHit(motor.attackedId());
        }
        Task parent = physicalOrder();
        if (encounters.acted(tick) && encounters.follows(parent)) {
            if (encounters.owns(combatOrder())) encounterAim = motor.aimRevision();
            effortTick = tick;
            effortTask = parent;
            if (active == parent) activeTicks++;
            else {
                if (!parent.id().equals(pendingEncounterParent)) pendingEncounterTicks = 0;
                pendingEncounterParent = parent.id();
                pendingEncounterTicks++;
            }
            safetyActive = true; // Exclude the detour from expedition displacement.
        }
        if (safetyActive && player.isOnGround() && !route.isMidPillar() && !route.isMidBridge()
                && !motor.isMining() && (uphill.owns(route.currentPlan())
                    || travelProgress.displacedReturn(route.currentPlan(), travelFeet(player)))) {
            route.clear();
        }
        if (!safetyActive && player.isOnGround() && tick % 5 == 0 && pouredWater == null
                && !player.isTouchingWater() && !player.isInLava() && !player.hasVehicle()
                && !descent.isActivelyDescending() && !portal.isActive())
            perception.rememberWaterBank(player.getBlockPos());
        if (!safetyActive && tick % 15 == 0 && inventorySettled()) {
            portalOptions = PortalOptions.observe(player, client.world, perception, portal, caves.lava, tick,
                isUndergroundOrRoofed(player, client.world));
        }
        observePrey(player, tick);
        if (safetyActive && barter != null) barter.interrupt(player);
        if (safetyActive && trade != null) trade.interrupt();
        if (safetyActive && !changingPlan && loot != null && loot.owner == combatOrder()) {
            // The reflex can do the whole fight before the first task tick.
            loot.defense(tick);
            if (loot.owner.kind() == TaskKind.HUNT_ENTITY) observeQuarry(player, tick);
            if (loot.any() && loot.item() == null && inventorySettled()) {
                var drop = findNearbyValuableDrop(player, 8);
                if (drop != null) loot.sight(drop.getStack().getItem(), drop.getId(), drop.getPos(), tick,
                    item -> GuiHands.countItem(player, item));
            } else if (loot.item() != null) {
                for (ItemEntity seen : perception.visibleDrops()) {
                    if (!seen.isAlive() || !seen.getStack().isOf(loot.item()) || ignoredDrops.contains(seen.getId())
                            || gui.discarded.near(loot.item(), seen.getBlockPos(), player.age)) continue;
                    loot.sight(loot.item(), seen.getId(), seen.getPos(), tick, item -> GuiHands.countItem(player, item));
                    break;
                }
            }
        }
        if (motor.lastBrokenTick() == tick) branch.cut(route.currentPlan(), motor.lastBrokenBlock());
        // A break can settle while reflexes own the controls. Keep the receipt without steering back.
        if (obsidianCut.block() != null) {
            obsidianCut.confirm(motor.lastBrokenBlock(), motor.lastBrokenTick());
            // Shore exit and safety can own several successive ticks while
            // a drop is swept away. Refresh its sighting without steering.
            if (obsidianCut.committed(tick)) observeCutDrop(tick);
        }
        if (loot != null && loot.owner == combatOrder() && !changingPlan) loot.attacked(motor.attackedId(), tick);
        if (!safetyActive) observeSurfaceSurvey(player, tick);
        else expedition.pause();
        boolean tendingWater = portal != null && portal.tendingWater(tick);
        if (progressMonitor != null) progressMonitor.observeWork(active,
            safetyActive || tendingWater || gui.isBusy() || smeltCooking(tick) || barter != null && barter.committed()
                || packing != null || player.isSleeping()
                || player.isUsingItem() || descent.isActivelyDescending() || shoreExit.active(),
            motor.breakingProgress(), motor.lastBrokenTick(), tick);
        // Sample actual travel only. Mining a wall or circling a workstation is
        // not an expedition; crossing the edge of a ravine still is.
        if (!safetyActive && !tendingWater && terrainTask() && !caveJourney.active() && client.currentScreen == null && !player.isSleeping()
                && !motor.isMining() && !committedOreWork() && !hunt.committed(tick)
                && (player.hasVehicle() || !isUndergroundOrRoofed(player, client.world) || belowSurfaceRim(player))) {
            course.tick(player.getPos(), tick);
            if (player.isOnGround() && !player.isTouchingWater() && !player.hasVehicle()
                    && client.world.isSkyVisible(player.getBlockPos()) && !belowSurfaceRim(player)
                    && ShoreExit.dry(player.getBlockPos(), this::shoreCell)) {
                passage.walkedOutside(player.getBlockPos(), tick);
                if (surfaceClimbDetourTicks > 0 && !route.isMidPillar() && !route.isMidBridge()
                        && !reflexes.flood.near(player.getBlockPos())) {
                    surfaceClimbDetourTicks = 0;
                    surfaceClimbDetourOrigin = surfaceClimbDetourTarget = null;
                }
            }
            if (directedSurfaceLeg()) {
                course.observeAxis(player.getPos(), surfaceBearing(player),
                    player.isOnGround() || player.hasVehicle() || player.isTouchingWater(), tick);
            }
        }
        boolean gathering = loot != null && loot.owner == active
            && (loot.pursuit.committed(tick) || loot.recent(tick) != null || loot.blaze != null && loot.blaze.watching(tick));
        boolean travelling = !safetyActive && !tendingWater && !gathering && active != null && !gui.isBusy() && client.currentScreen == null
            && !(FieldWork.observation(active) && "inspect".equals(active.target()))
            && !shoreExit.active()
            && !hunt.committed(tick) && !smeltCooking(tick)
            && !committedOreWork() && passage.target() == null && !course.swimming() && !crossing.active()
            && !player.isUsingItem() && !player.isSleeping() && !player.hasVehicle()
            && !motor.isMining() && !miningFace.working(tick) && !descent.isActivelyDescending()
            && !route.isMidPillar() && packing == null && switch (active.kind()) {
                case EYE -> overlandWaypoint;
                case EXPLORE, EXPLORE_CAVE, NAVIGATE, DIG_DOWN, GATHER_FLINT, GATHER_FOOD,
                        GATHER_WOOD, MINE_STONE, MINE_ORE, GATHER_BLOCK, HUNT_ENTITY -> true;
                default -> false;
            };
        if (progressMonitor != null) progressMonitor.observeApproach(player.getBlockPos(), travelling, tick);
        var response = travelWatch.observe(travelling, player.getX(), player.getY(), player.getZ(),
            player.isOnGround() || player.isTouchingWater());
        if (response == ProgressMonitor.TravelWatch.Response.NONE) return;
        if (progressMonitor != null) progressMonitor.recordRouteStuck(tick);
        route.clear();
        replanCooldown = 0;
        branchWaypoint = null;
        if (caves.activeFrontier() != null) caves.markFrontierUnreachable(caves.activeFrontier());
        if (response == ProgressMonitor.TravelWatch.Response.ABANDON) {
            if (progressMonitor != null) progressMonitor.recordFailedApproach(player.getBlockPos(), active.kind(), tick);
            if (obsidianTask()) rejectObsidian(activeTargetBlock != null ? activeTargetBlock : active.pos(), player, tick);
            // A failed tread is not a reason to reverse a critical ascent.
            // Keep the same order and the actual trail, but change the approach.
            if (!changingPlan && player.isOnGround() && active.kind() == TaskKind.GATHER_FOOD
                    && foodRecovery.criticalClimb(active, queue.peekFirst(), player.getHealth(),
                        player.getHungerManager().getFoodLevel(), isUndergroundOrRoofed(player, client.world))
                    && safeForFood(player, tick) && foodRecovery.ascent.reroute(active, tick)) {
                route.clearStairHint();
                branchDirIndex = (branchDirIndex + 1) & 3;
                startClimbDetour(player.getBlockPos(), tick);
                return;
            }
            finishActive("partial", "no physical progress after a fresh approach", tick);
        }
    }

    void tick(int currentTick) { tick(currentTick, null); }

    void tick(int currentTick, WorkEffort preceding) {
        dispatchReason = active == null ? "settling_or_recovery" : "foreground";
        effortTick = currentTick;
        effortTask = active;
        var player = client.player;
        var world = client.world;
        if (player == null || world == null || !player.isAlive()) return;
        lastTick = currentTick;
        if (fast.expired(currentTick)) dismissFast(currentTick, "choice expired");
        if (fast.current() != null && !fastBoundary(player, currentTick))
            dismissFast(currentTick, perception.canSurvey(player) ? "handoff changed" : "unsafe to survey");
        if (replanCooldown > 0) replanCooldown--;
        route.memory().expire(currentTick);
        // The entity list can still be empty while joining or changing
        // dimensions. Don't spend approach or pickup attempts on that view.
        if (client.currentScreen instanceof net.minecraft.client.gui.screen.DownloadingTerrainScreen) return;
        // A slot on the cursor is still carried. Compare balances only
        // outside a menu so an ordinary stack move cannot appear as a gain.
        if (client.currentScreen == null && !gui.isBusy())
            gui.discarded.observe(player.getInventory(), player.getBlockPos(), player.age);
        if (!containers.visited().isEmpty())
            containers.observe(player.getBlockPos(), InventoryTriage.freeSlots(player), perception::getObserved);
        // Consume a visit before generic menu cleanup, new jobs or plan release.
        // The successful transfer usually closed its screen on the previous tick.
        if (chestVisit != null && tickChestVisit(player, currentTick)) return;
        if (trade != null && trade.committed() && !gui.isBusy()) {
            tickTrade(player, currentTick);
            return;
        }

        // 0. If GUI hands are currently active (crafting/furnace/hotbar swap/inventory triage), let GUI finish smoothly!
        if (gui.isBusy()) {
            gui.tick();
            statusText = trade == null ? "using inventory/workstation" : trade.status();
            return;
        }
        if (gui.finishedDiscard() && !clearedThisTask) gui.acknowledgeDone();
        if (equippingArmor) {
            equippingArmor = false;
            if (gui.state() == GuiHands.State.FAILED) nextEquipTick = currentTick + 120;
            gui.acknowledgeDone();
        }
        if (portal != null && portal.settleDeparture(player, world, currentTick)) return;
        yieldToPlan(currentTick);
        if (dispatchStopped && active == null) return;
        // The feet cross the lip before vanilla releases the heel. Finish
        // this step before selecting a face, a field detour or a new stair.
        if (finishingLanding()) {
            route.tick(currentTick, true);
            statusText = "finishing the step down";
            return;
        }
        if (!changingPlan && !dispatchStopped && standing.current(active) != null) {
            tickStanding(player, currentTick);
            return;
        }
        // This review runs before every ordinary skill, not only after
        // a terminal receipt. Keep the current method if there is no
        // verified improvement. Never interrupt a paid effect or reflex.
        if (preceding != null && standing.armed(active) && activeTicks >= 12
                && currentTick >= nextReview && !changingPlan && !dispatchStopped
                && !route.isMidPillar() && !route.isMidBridge() && !smeltCooking(currentTick)
                && !committedOreWork() && !hunt.committed(currentTick) && !miningFace.working(currentTick)
                && !descent.isActivelyDescending() && !course.swimming() && !crossing.active()) {
            var last = motor.locomotion().outcome();
            if (last != null && !last.reflex() && preceding.reconsider(active, last.progress().status(), currentTick)) {
                nextReview = currentTick + 10;
                if (tryStanding("partial", "no progress with " + last.progress().status(), currentTick, true)) return;
            }
        }
        if (changingPlan && active != null && active.kind() == TaskKind.CAST_PORTAL) {
            // Only reconcile the already-issued use. A jump or other reason
            // to defer the handoff does not authorize another payment.
            if (!portal.canPause()) tickCastPortal(player, world, currentTick);
            return;
        }
        if (client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?> && !gui.canCloseScreen()) {
            gui.recoverWorkspace(this::protectedStock);
            statusText = "restoring inventory workspace";
            return;
        }
        // 0a. Close any stray container/workstation screen opened accidentally (e.g. pillaring/placing on a crafting table)
        //     so Motor.applyKeys() never freezes movement indefinitely — while preserving intentionally open crafting sessions!
        Task upcomingTask = active != null ? active : queue.peekFirst();
        boolean expectsWorkstationScreen = autoTorchSessionActive
            || camp.active()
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
            } else if (caves != null && caves.descendingToEntrance()) {
                tickCaveDescent(player, world, currentTick);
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
        if (ledgeCut != null && continueLedgeCut(player, currentTick)) return;
        applyFloodPivot(player, currentTick);
        if (camp.active() && active != null) {
            tickCamp(player, currentTick);
            return;
        }
        if (player.isSleeping()) return;
        if (tickShoreTravel(player, world, currentTick)) return;
        if (continueAfterFlight(player, world, currentTick)) return;
        if (tryTravelScoop(player, world, currentTick)) return;
        if (continuePassage(player, currentTick)) {
            if (active != null) activeTicks++;
            return;
        }
        if (encounters.controls(physicalOrder())) {
            boolean engaged = tickEncounter(player, currentTick);
            encounterReceipt(currentTick);
            if (engaged) return;
        }
        releaseEncounterRoute();
        boolean handlingItem = packing != null || active != null && switch (active.kind()) {
            case USE_ITEM, FILL_WATER, INTERACT_BLOCK, CLEAR_BLOCK, CLEAR_INVENTORY, COLLECT_DROPS, BARTER, TRADE, ENGAGE, EYE -> true;
            default -> false;
        };
        if (fast.current() == null && !handlingItem && currentTick >= nextEquipTick && client.currentScreen == null && !motor.isMining()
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
                    if (gui.startHotbarSwap(st -> st.getItem() instanceof ShovelItem)) return;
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
        if (fast.current() == null && !changingPlan && !committedOreWork() && !route.isMidBridge() && tickAutoTriage(player, currentTick, handlingItem)) return;
        if (fast.current() == null && surfaceSupplies(world.getRegistryKey()) && tickAutoTorch(player, world, currentTick, criticalBusy)) return;

        // 1. Always pick up reachable valuable dropped items right next to us (<= 6m, cumulative cap so jumping never resets it!)
        if (active != null && !smeltCooking(currentTick)) activeTicks++;
        if (continueMiningFace(player, world, currentTick)) return;
        if (harvestPickup != null && followHarvest(player, currentTick)) return;
        if (active != null && active.kind() == TaskKind.GATHER_FLINT && collectFlint(player, currentTick)) return;
        boolean allowDropPickup = fast.current() == null && settlingFast == null && !changingPlan && packing == null && !committedOreWork()
            && (!diagnosticOrderOnly() || active != null)
            && !encounters.controls(physicalOrder()) && !LootOrder.applies(combatOrder())
            && (active != null || queue.isEmpty() || queue.peekFirst().kind() != TaskKind.HUNT_ENTITY)
            && !route.isMidPillar() && !route.isMidBridge() && (active == null
            || (!handlingItem && active.kind() != TaskKind.CRAFT
                && active.kind() != TaskKind.RECOVER_ITEMS
                && active.kind() != TaskKind.DESCEND_DROP
                && active.kind() != TaskKind.CAST_PORTAL
                && active.kind() != TaskKind.SMELT));
        if (allowDropPickup) {
            ItemEntity nearbyValuable = findNearbyValuableDrop(player, 6.0);
            if (tickLowPickup(player, world, nearbyValuable, currentTick)) return;
            if (tickLeafPickup(player, world, nearbyValuable, currentTick)) return;
            if (nearbyValuable != null && woodTask() && nearbyValuable.getStack().isIn(ItemTags.LOGS)) {
                var item = nearbyValuable.getStack().getItem();
                harvestPickup = new HarvestPickup(active, nearbyValuable.getBlockPos(), item,
                    GuiHands.countItem(player, item), currentTick, false);
                harvestPickup.observe(item, nearbyValuable.getId(), nearbyValuable.getPos(),
                    nearbyValuable.getBoundingBox(), currentTick, nearbyValuable.isOnGround(), nearbyValuable.isTouchingWater());
                pickupRouteId = -1;
                route.clear();
                replanCooldown = 0;
                if (followHarvest(player, currentTick)) return;
            } else if (nearbyValuable != null) {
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
                    boolean excavation = highValue && !nearbyValuable.getStack().isOf(Items.OBSIDIAN)
                        && !nearbyValuable.getStack().isOf(Items.COAL);
                    boolean allowDig = excavation && total > 24;
                    Pathfinder.Options opts = allowDig
                        ? Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, safeExcavationMode)
                        : Pathfinder.Options.surface(scaffoldCount(player), player.getHealth() > 10f);
                    RouteExecutor.Status dst = navigateToward(player, Pathfinder.Goal.near(nearbyValuable.getBlockPos(), 0.5), opts, currentTick);
                    statusText = "retrieving " + nearbyValuable.getStack().getItem().getName().getString();
                    if (dst == RouteExecutor.Status.STUCK) {
                        if (!allowDig && excavation) {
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
        if (placedTablePos != null || packing != null) updateTableRecovery(player, world, currentTick);
        if (packing != null && !canReuseFurnace(player, currentTick) && tickRecovery(player, world, currentTick)) return;
        // A table has its own recovery. Restore the exact furnace only
        // once that recovery releases the hands, before any departure.
        if (heldFurnace != null && packing == null && heldFurnace.due(active, queue.peekFirst())) {
            packing = heldFurnace.furnace();
            heldFurnace = null;
            if (!canReuseFurnace(player, currentTick) && tickRecovery(player, world, currentTick)) return;
        }

        // Do not wait for a model round trip to address a missing recovery meal.
        Task meal = null;
        if (!smeltCommitted() && !eyes.committed() && !route.isMidPillar() && packing == null && !foodRecoveryCommitted()
                && !committedOreWork() && !miningFace.working(currentTick) && !descent.isActivelyDescending()
                && !portal.isCommitted() && !player.isUsingItem() && player.isOnGround() && !player.isTouchingWater()
                && client.currentScreen == null && pendingUse == null && furnacePickup == null) {
            meal = foodRecoveryTask(player, currentTick);
            if (meal != null && active != null) pauseForMeal(currentTick);
        }
        Task sideTrip = null;
        boolean lateBranch = branches.ready() && FieldWork.unassigned(active, queue.isEmpty());
        if (meal == null && FieldWork.travel(active) && (lateBranch || fieldWork.pending() && (currentTick % 5 == 0 || fast.pending()))
                && !mustFinishAction(currentTick) && !motor.isMining() && !changingPlan
                && !hunt.committed(currentTick) && !smeltCooking(currentTick)) {
            sideTrip = lateBranch ? dispatchOrder(currentTick, () -> handoff(player, currentTick))
                : fieldTask(player, currentTick, FieldWork.unassigned(active, queue.isEmpty()));
            if (sideTrip != null) {
                fieldWork.interrupted(active, sideTrip);
                if (!"local".equals(active.source())) queue.addFirst(active);
                finishActive("replaced", "taking authorized " + sideTrip.kind().name().toLowerCase()
                    + " opportunity", currentTick);
            }
        }
        if (acceptedOrdinaryWork && !fast.pending() && FieldWork.unassigned(active, queue.isEmpty())
                && fast.available() && currentTick >= nextOptions && fastBoundary(player, currentTick)) {
            nextOptions = currentTick + 5;
            fastOptions(player, currentTick);
            var sites = fastSites(perception.walkingFeet(player));
            fast.selectLocal(currentTick, rankAdvice, option -> fastLive(option, sites, player, currentTick));
        }
        if (fast.pending() && FieldWork.unassigned(active, queue.isEmpty()) && fastBoundary(player, currentTick)) {
            var sites = fastSites(perception.walkingFeet(player));
            var option = fast.pendingOption();
            if (fastLive(option, sites, player, currentTick)) endObservation(currentTick);
            else dismissFast(currentTick, sites.reaches(option.stand()) ? "opportunity changed" : "dry approach lost");
        }
        if (active == null) {
            active = sideTrip != null ? sideTrip : meal != null ? meal : recoverSmeltTask(player, currentTick);
            if (active == null && camp.resupplyAfterRespawn(player))
                active = localTask(TaskKind.CAMP, "resupply", 1, null);
            if (fieldWork.takeArrival() && active == null && !queue.isEmpty()) {
                portalOptions = PortalOptions.observe(player, world, perception, portal, caves.lava, currentTick,
                    isUndergroundOrRoofed(player, world));
                active = fieldTask(player, currentTick, false);
            }
            if (active == null) active = dispatchOrder(currentTick, () -> handoff(player, currentTick));
            if (active == null && branches.ready() && !branches.deferred()) {
                dispatchReason = "awaiting_safe_departure";
                return;
            }
            if (active == null && fieldWork.pending()) active = fieldTask(player, currentTick, true);
            if (branches.deferred()) {
                if (active == null) {
                    dispatchReason = "departure_deferred_by_threat";
                    seekScreen(player, currentTick);
                    return;
                }
                if ("field".equals(active.source())) branches.supersedeHeld(currentTick);
            }
            if (active != null) dismissFast(currentTick, "earlier work is ready");
            else if (tickFast(player, currentTick)) {
                dispatchReason = "tactical";
                return;
            }
            if (active == null && tryBoatReturn(player, currentTick)) return;
            if (active == null) {
                dispatchReason = "no_executable_order";
                active = observeWhileWaiting(player);
            }
            if (active == null) return;
            dispatchReason = active.source();
            if (active != null && active.kind() == TaskKind.FILL_WATER)
                active = waterSearch.admit(active, perception, travelProgress, player.getPos(),
                    !isUndergroundOrRoofed(player, world), currentTick);
            if (active != null) active = fundNearbyCraft(active, player, world, currentTick);
            if (active != null) active = admitSurfaceTask(active, player, world, currentTick);
            if (active != null) active = prepareWorkstation(active, player, world, currentTick);
            pursuitGoal = null;
            activeTargetBlock = null;
            workstationOpenStuckTicks = 0;
            branchWaypoint = null;
            if (!reflexes.flood.near(player.getBlockPos())) descentLateralTicks = 0;
            climbTicksSpent = 0;
            activeTicks = seeks.begin(active, travelProgress, travelFeet(player), currentTick);
            if (active != null && active.id().equals(pendingEncounterParent)) {
                activeTicks += pendingEncounterTicks;
                pendingEncounterParent = null;
                pendingEncounterTicks = 0;
            }
            if (!reflexes.flood.near(player.getBlockPos())) {
                surfaceClimbDetourTicks = 0;
                surfaceClimbDetourTarget = null;
                surfaceClimbDetourOrigin = null;
            }
            route.clear();
            // A boat we already paid for can satisfy a stock request even
            // if we no longer have enough wood to make a replacement.
            if (active != null && (tryBoatReturn(player, currentTick) || staleOrder(player, world, currentTick))) return;
        }

        effortTask = active;
        if (active == null) {
            statusText = "awaiting orders";
            return;
        }
        // A passage check is a walk only. Ordinary expedition prerequisites
        // (tools, torches, excavation and descent) have no authority here.
        if (active.kind() == TaskKind.EXPLORE && (LocalObservation.EXITS.equals(active.target())
                && (active.id().equals(openingSurvey) || "field".equals(active.source()))
                || LocalObservation.FOOTING.equals(active.target()) && active.id().equals(openingSurvey))) {
            tickExitWalk(player, currentTick);
            return;
        }
        if (active.id().equals(openingFollowup) && openingBasis >= 0) {
            var bound = world.getRegistryKey() == World.OVERWORLD && ActorObservations.canStart(player, this, perception)
                    && player.getHealth() >= 14 && player.getHungerManager().getFoodLevel() >= 10
                    && perception.canSurvey(player) && safeForFood(player, currentTick)
                ? LocalObservation.bindMasonry(active, perception, perception.walkingFeet(player), openingBasis) : null;
            if (bound == null) {
                finishActive("blocked", "no safe witnessed masonry beside the passage", currentTick);
                return;
            }
            openingWalkOnly = bound != active;
            active = effortTask = bound;
            openingBasis = -1;
        }

        // Settle the interrupted search before choosing new chores or
        // re-acquiring the same deposit as a pass-by opportunity.
        if (active.kind() == TaskKind.EXPLORE_CAVE && !descent.isActivelyDescending() && fieldWork.filledSearch(active)) {
            finishActive("completed", "collected the authorized " + active.target() + " stock", currentTick);
            return;
        }
        if (active.kind() == TaskKind.GATHER_FOOD) observeFoodGathering(player);
        boolean climbing = (isSurfaceSeekingTask(active.kind()) || active.kind() == TaskKind.EXPLORE
            || active.kind() == TaskKind.HUNT_ENTITY) && !caveJourney.active() && isUndergroundOrRoofed(player, world);
        if (climbing && motor.lastBrokenTick() == currentTick && motor.lastBrokenState() != null
                && motor.lastBrokenState().isToolRequired() && !hasAnyPickaxe(player)) travelProgress.bareHandedCut();
        climbTicksSpent = travelProgress.observe(travelFeet(player), player.isOnGround(), currentTick, activeTicks, climbing);
        if (active.kind() == TaskKind.GATHER_FOOD)
            climbTicksSpent = Math.max(climbTicksSpent, foodRecovery.ascent.travelCredit(active, activeTicks));
        if (caves != null && player.isOnGround()) caves.lava.recordTread(perception, player.getBlockPos());
        if (active.kind() == TaskKind.NAVIGATE || active.kind() == TaskKind.GATHER_WOOD || ResourceExpedition.measured(active)) {
            int net = caveJourney.active() ? caveJourney.creditedBlocks() : expedition.travelBlocks();
            climbTicksSpent = travelProgress.journeyCredit(net, activeTicks);
        }
        if (TaskPolicy.lavaSurvey(active))
            climbTicksSpent = Math.max(climbTicksSpent, survey.travelCredit(activeTicks));

        if (fieldWork.beyondReach(active, player.getBlockPos(), currentTick) && !mustFinishAction(currentTick)) {
            finishActive("partial", "local lead did not pay within the authorized search", currentTick);
            return;
        }
        int maxTicks = taskLimit(active, perception.isDiagnosticRevealOres());
        if (!committedOreWork() && (portal == null || portal.canPause())
                && !(active.kind() == TaskKind.EYE && mustFinishAction(currentTick))
                && effectiveActiveTicks(activeTicks, climbTicksSpent) > maxTicks) {
            if (descent != null && descent.isActivelyDescending()) descent.clearActive();
            if (portal != null && portal.isActive()) portal.clearActive();
            if (oreTask()) finishOreAttempt(player, "mining time limit", currentTick);
            else if ((active.kind() == TaskKind.NAVIGATE || climbing) && travelProgress.advanced(travelFeet(player)))
                finishActive("partial", "made progress but did not reach destination", currentTick);
            else finishActive("timeout", "task exceeded time limit", currentTick);
            return;
        }

        if (!changingPlan && !handlingItem && !"local".equals(active.source()) && switch (active.kind()) {
                case GATHER_BLOCK, GATHER_WOOD, GATHER_FOOD, MINE_ORE, MINE_STONE,
                     NAVIGATE, EXPLORE, EXPLORE_CAVE, FILL_WATER -> true;
                default -> false;
            } && portal != null && portal.leavePlatform(player, world, currentTick)) {
            statusText = portal.statusText();
            return;
        }

        // 3b. Never stay stranded underground without a pickaxe while carrying stone + wood for a replacement!
        if (!handlingItem && !changingPlan && !committedOreWork() && !TaskPolicy.recoveryRoute(active)
                && !conditionalTravel(active) && !active.id().equals(openingFollowup) && !branches.authorizesRoom(active)
                && active.kind() != TaskKind.CRAFT && active.kind() != TaskKind.SMELT
                && active.kind() != TaskKind.CLEAR_INVENTORY && active.kind() != TaskKind.BUILD_SHELTER
                && isUndergroundOrRoofed(player, world)
                && bestPickaxeTier(player) < 1
                && canCraftStonePickaxeNow(player)
                && !isLocalTaskOnCooldown(TaskKind.CRAFT, "stone_pickaxe", currentTick)) {
            queueStonePickAndResume(currentTick);
            return;
        }

        if (progressMonitor != null && progressMonitor.needsEscape() && !mustFinishAction(currentTick)
                && !hunt.committed(currentTick) && !motor.isMining() && !smeltCooking(currentTick)
                && !player.isUsingItem() && switch (active.kind()) {
                    case EXPLORE, EXPLORE_CAVE, NAVIGATE, GATHER_WOOD, GATHER_BLOCK, GATHER_FOOD,
                         MINE_STONE, MINE_ORE, DIG_DOWN, GATHER_FLINT -> true;
                    default -> false;
                } && recoverLedge(player, world, currentTick)) {
            route.clear();
            return;
        }

        // A short-lived local route failure can still use a cheaper steering repair.
        if (progressMonitor != null && progressMonitor.localEscapeDue(active) && !committedOreWork()
                && !hunt.committed(currentTick) && !LootOrder.applies(active)
                && !course.committed() && !course.selecting() && passage.target() == null && !course.swimming() && !crossing.active()
                && !miningFace.working(currentTick)
                && active.kind() != TaskKind.CRAFT && active.kind() != TaskKind.SMELT
                && active.kind() != TaskKind.CAST_PORTAL && active.kind() != TaskKind.DESCEND_DROP) {
            var snap = progressMonitor.latest();
            progressMonitor.recordLocalEscapeHandled(player.getBlockPos(), snap.diagnosis(), currentTick);
            if (activeTargetBlock != null) {
                if (woodTask() && perception.observedLogs().contains(activeTargetBlock)) {
                    trunkAccess.failed(activeTargetBlock, player.getBlockPos(), false, currentTick);
                    course.retireTree(activeTargetBlock, currentTick);
                } else blacklistedTargets.add(activeTargetBlock);
                activeTargetBlock = null;
            }
            route.clear();
            replanCooldown = 0;
            surfaceClimbDetourTicks = 0;
            surfaceClimbDetourTarget = null;
            branchDirIndex = (branchDirIndex + 1) & 3;
            if (caveJourney.active()) caveJourney.reject();
            else {
                exploreHeadingRad = pickBestDryHeading(player, world, exploreHeadingRad + Math.PI * 0.72, true);
                exploreFallbackUntilTick = currentTick + 90;
            }
        }

        if (active.kind() == TaskKind.TRADE) {
            tickTrade(player, currentTick);
            return;
        }

        if (active.kind() == TaskKind.BARTER) {
            if (barter == null) barter = new PiglinBarter(client, motor, perception, gui, active, this::dryApproach);
            String result = barter.tick(player, currentTick, safeForFood(player, currentTick), changingPlan,
                maxTicks - activeTicks);
            statusText = barter.status();
            if (result != null) finishActive(result, statusText, currentTick);
            return;
        }

        if (active.kind() == TaskKind.EYE) {
            tickEye(player, world, currentTick);
            return;
        }
        if (StrongholdDescent.requested(active)) {
            tickStrongholdDescent(player, world, currentTick);
            return;
        }
        if (active.kind() == TaskKind.SEARCH_ROOMS) {
            Task owner = active;
            String outcome = rooms.tick(owner, player, world, perception, motor, currentTick, branches,
                () -> active == owner && !changingPlan && !dispatchStopped && client.world == world && client.player == player
                    && (StrongholdRooms.authorized(owner) || branches.authorizesRoom(owner)),
                cut -> canMineNow(player) && safeMineSite(player, cut) && !portal.protects(cut)
                    && hasPocketTool(player, world.getBlockState(cut)) && !reflexes.flood.near(player.getBlockPos()));
            statusText = rooms.status();
            if (outcome != null) finishActive(outcome, statusText, currentTick);
            return;
        }
        if (active.kind() == TaskKind.ENGAGE) {
            String result = ranged.tick(active, player, world, currentTick);
            statusText = ranged.status();
            if (result != null) finishActive(result, statusText, currentTick);
            return;
        }

        // Incidental container, ore and water checks retain the current work.
        if (isBoatUse(active) && tickBoatUse(player, world, currentTick)) return;
        if (tryOpportunisticNearbyResource(player, world, currentTick)) {
            return;
        }

        if (active.kind() == TaskKind.EXPLORE && "local".equals(active.source()) && "inspect".equals(active.target())) {
            if (active.pos() != null) {
                inspectWorksite(player, currentTick);
                return;
            }
            BlockPos view = observation.passage();
            if (view == null || activeTicks >= LocalObservation.LOOK_TICKS || perception.witnessedSince(view, currentTick - 1)) {
                endObservation(currentTick);
                return;
            }
            statusText = "checking nearby cave passage";
            motor.lookAtPoint(Vec3d.ofCenter(view), Motor.LookMode.SCAN);
            return;
        }
        if (FieldWork.observation(active) && "surface".equals(active.target())
                && !route.isMidPillar() && !route.isMidBridge() && player.isOnGround()
                && LocalObservation.keepBank(portalOptions.casting())) {
            endObservation(currentTick);
            return;
        }
        if (world.getRegistryKey() == World.NETHER && (caveJourney.active() || active.kind() == TaskKind.NAVIGATE)
                && !route.hasPlan() && !changingPlan && !handlingItem && !motor.isMining()
                && !descent.isActivelyDescending() && player.isOnGround() && !player.isUsingItem()
                && safeForFood(player, currentTick) && perception.canSurvey(player)) {
            var wall = perception.inspectBricks(player, caveJourney.active() ? null : active.pos());
            if (wall != null) {
                motor.lookAtPoint(wall, Motor.LookMode.SCAN);
                statusText = "looking up the brickwork for an upper level";
                return;
            }
        }
        if (caveJourney.active()) {
            tickCaveJourney(player, world, currentTick);
            return;
        }
        if (overlandWaypoint && active.kind() == TaskKind.NAVIGATE
                && tryDestinationSwim(player, active.pos(), currentTick)) return;
        if (trySurfaceChannel(player, world, currentTick)) return;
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
            case BUILD_SHELTER -> tickBuildShelter(player, currentTick);
            case GATHER_BLOCK -> tickGatherBlock(player, world, currentTick);
            case CLEAR_BLOCK -> tickClearBlock(player, world, currentTick);
            case HUNT_ENTITY -> tickHuntEntity(player, world, currentTick);
            case PLACE_BLOCK -> tickPlaceBlock(player, world, currentTick);
            case INTERACT_BLOCK -> tickInteractBlock(player, world, currentTick);
            case USE_ITEM -> tickUseItem(player, world, currentTick);
            case RECOVER_ITEMS -> tickRecoverItems(player, world, currentTick);
            case CAMP, SLEEP -> tickCamp(player, currentTick);
        }
    }

    // Close a small shortfall before paying for a furnace and placing a table.
    // A missing vein isn't permission to abandon the queue and start prospecting.
    private Task fundNearbyCraft(Task work, ClientPlayerEntity player, ClientWorld world, int tick) {
        boolean smelting = work.kind() == TaskKind.SMELT && "iron_ingot".equals(smeltGoal(work.target()));
        Task craft = smelting ? queue.peekFirst() : work;
        if (craft == null || craft.kind() != TaskKind.CRAFT || smeltRecovery || !unfinishedSmelts.isEmpty()
                || client.currentScreen != null || !player.isOnGround() || player.isTouchingWater()
                || !perception.visibleHostiles().isEmpty() || perception.hasIncomingArrow()
                || isLocalTaskOnCooldown(TaskKind.MINE_ORE, "iron", tick)) return work;
        GuiHands.RecipeId recipe = parseRecipe(craft.target());
        if (recipe == null || recipe.output == null || GuiHands.countItem(player, recipe.output) >= craft.count()) return work;
        int cost = TaskPolicy.ingredientCount(recipe.rows, 'i');
        if (cost == 0 || bestPickaxeTier(player) < 2) return work;
        int raw = TaskPolicy.rawForNextCraft(GuiHands.countItem(player, Items.IRON_INGOT),
            GuiHands.countItem(player, Items.RAW_IRON), cost, smelting ? work.count() : cost);
        if (raw == 0 || !roomForOre(player, Items.RAW_IRON)) return work;
        BlockPos iron = reachableOre(player, world, MiningFace.Kind.IRON, false, null);
        if (iron == null || behindRetreat(player.getBlockPos(), iron)) return work;
        queue.addFirst(work);
        return localTask(TaskKind.MINE_ORE, "iron", raw, iron);
    }

    private boolean prepareLighting(ClientPlayerEntity player, int tick, PassageLighting.Supply supply) {
        if (tick < nextLightingStop || activeTicks < 40 || !unfinishedSmelts.isEmpty() || motor.isMining()
                || oreTask() && (activeTargetBlock != null || minePursuit.site(active.pos()) != null)
                || player.getHealth() <= 12 || player.getHungerManager().getFoodLevel() <= 12
                || descent.isActivelyDescending() || portal.isActive() || perception.hasIncomingArrow()
                || reflexes.flood.near(player.getBlockPos())) return false;
        // Stock and threats need not be rescanned every dark tick.
        nextLightingStop = tick + 20;
        int left = caveJourney.active() && caveJourney.excavating() && route.cuttingFrom(player.getBlockPos())
            ? active.count() > 0 ? Math.max(0, active.count() - caveJourney.creditedBlocks()) : 12 : 0;
        int batch = supply.charcoal(active, player.getBlockY(), queue, left);
        if (batch == 0 || isLocalTaskOnCooldown(TaskKind.SMELT, "charcoal", tick)
                || !perception.activeThreats(player).isEmpty()
                || perception.isNearKnownLava(player.getBlockX(), player.getBlockY(), player.getBlockZ())) return false;
        // Do not interrupt this route or clear inventory for an optional
        // furnace if the only available placement would close the exit.
        if (findNearbyWorkstation(player, client.world, Blocks.FURNACE, 14.0) == null
                && findPlacementSpotNearPlayer(player, client.world, null, true) == null) return false;
        if (InventoryTriage.freeSlots(player) < InventoryTriage.WORKSPACE_SLOTS) return startWorkspaceClear(player, tick);
        nextLightingStop = tick + 1200;
        queue.addFirst(active);
        queue.addFirst(localTask(TaskKind.SMELT, "charcoal", batch, null));
        finishActive("replaced", "preparing charcoal for an unlit passage", tick);
        return true;
    }

    private boolean tickAutoTorch(ClientPlayerEntity player, ClientWorld world, int tick, boolean busy) {
        BlockPos placed = route.lighting.pending();
        if (placed != null && route.lighting.observe(world.getBlockState(placed), tick) && tracer != null) {
            tracer.event("torch_placed", "pos", placed.toShortString(), "remaining", PassageLighting.carried(player.getInventory()),
                "temporary", route.lighting.working());
        }
        if (autoTorchSessionActive) {
            if (gui.state() == GuiHands.State.FAILED) {
                torchWorkspace.failed(InventoryTriage.freeSlots(player));
                lastAutoTorchTick = tick;
                autoTorchSessionActive = false;
                gui.abort();
                return true;
            }
            if (gui.state() == GuiHands.State.DONE) gui.acknowledgeDone();
            if (busy || changingPlan || !player.isOnGround() || player.isTouchingWater()
                    || player.isOnFire() || player.isInLava() || perception.hasIncomingArrow()
                    || !perception.visibleHostiles().isEmpty()) {
                gui.closeOpenScreen();
                autoTorchSessionActive = false;
                return false;
            }
        } else if (busy || changingPlan || client.currentScreen != null || gui.isBusy() || gui.finishedFurnaceJob()
                || gui.state() == GuiHands.State.FAILED || committedOreWork() || route.isMidBridge() || route.lighting.working()
                || !player.isOnGround() || player.isTouchingWater() || player.isOnFire() || player.isInLava()
                || player.isUsingItem() || motor.isMining() || miningFace.working(tick) || obsidianCut.pending()
                || player.hurtTime > 0 || FoodRecovery.critical(player.getHealth(), player.getHungerManager().getFoodLevel())
                || perception.isCombatFlowActive() || reflexes.flood.near(player.getBlockPos())
                || !perception.visibleHostiles().isEmpty() || perception.hasIncomingArrow()
                || !PassageLighting.lightRoute(active, PassageLighting.visibleSky(
                    world.getLightLevel(net.minecraft.world.LightType.SKY, player.getBlockPos()), world.getAmbientDarkness()),
                    world.getLightLevel(net.minecraft.world.LightType.BLOCK, player.getBlockPos()))) return false;
        int torches = PassageLighting.carried(player.getInventory());
        boolean woodNext = queue.peekFirst() != null && queue.peekFirst().kind() == TaskKind.GATHER_WOOD;
        if (!autoTorchSessionActive) {
            int spare = PassageLighting.spare(torches, queue);
            if (spare > 0) {
                route.lighting.offer(tick, spare);
                if (route.lighting.canPlace(tick, player.getBlockPos()) && motor.findHotbarItem(Items.TORCH) < 0
                        && (PassageLighting.tunnel(active) || route.hasPlan())
                        && (!route.isMidPillar() || route.cuttingFrom(player.getBlockPos()))
                        && PassageLighting.canStage(player.getInventory(), player.playerScreenHandler, route.remainingPlacements())
                        && gui.startHotbarSwap(stack -> stack.isOf(Items.TORCH),
                            slot -> PassageLighting.canFree(slot, route.remainingPlacements()))) {
                    statusText = "moving torches to hotbar";
                    return true;
                }
                if (!route.hasPlan() && PassageLighting.miningFace(active) && route.lightPassage(tick, null)) {
                    statusText = "lighting the mining face";
                    return true;
                }
                // Let the route place a carried torch before pausing to make more.
                if (route.hasPlan() && world.getLightLevel(net.minecraft.world.LightType.BLOCK, player.getBlockPos()) <= 7)
                    return false;
            }
            // A carried light can accompany a climb to find wood. Never
            // insert a furnace stop or spend reserved stock on that escape.
            if (conditionalTravel(active) || route.isMidPillar() || TaskPolicy.recoveryRoute(active) && active.kind() != TaskKind.NAVIGATE
                    || TaskPolicy.recoveryRoute(queue.peekFirst()) && queue.peekFirst().kind() != TaskKind.NAVIGATE
                        && !(woodNext && route.cuttingFrom(player.getBlockPos())))
                return false;
            if (tick - lastAutoTorchTick < 60 || torches > 2 || torches > 0 && !PassageLighting.tunnel(active)) return false;
            if (oreTask() && requestedOreKind() == Perception.OreKind.COAL) return false;
        }
        var supply = new PassageLighting.Supply(player.getInventory(), world.getFuelRegistry()::getFuelTicks);
        if (!autoTorchSessionActive && !woodNext && !fieldWork.limited(active) && prepareLighting(player, tick, supply)) return true;
        int batches = supply.torches(torches, queue);
        int free = InventoryTriage.freeSlots(player);
        if (batches < 1 || !torchWorkspace.available(free)) {
            if (autoTorchSessionActive) gui.closeOpenScreen();
            autoTorchSessionActive = false;
            return false;
        }
        var step = CraftCapacity.nextStep(player.getInventory(), player.currentScreenHandler,
            GuiHands.RecipeId.TORCH, batches, false, false);
        // Only a single funded recipe can precede a wood stop. No extra
        // planks, sticks, inventory clearing or speculative future logs.
        if (woodNext && (step.blocker() != null || step.recipe() != GuiHands.RecipeId.TORCH)) {
            if (autoTorchSessionActive) gui.closeOpenScreen();
            autoTorchSessionActive = false;
            return false;
        }
        if (step.blocker() != null) {
            if (autoTorchSessionActive) gui.closeOpenScreen();
            autoTorchSessionActive = false;
            lastAutoTorchTick = tick;
            if (CraftCapacity.FULL.equals(step.blocker())) {
                torchWorkspace.failed(free);
                return startWorkspaceClear(player, tick);
            }
            return false;
        }
        lastAutoTorchTick = tick;
        autoTorchSessionActive = gui.startCraft(step.recipe(), step.executions(), step.recipe() != GuiHands.RecipeId.TORCH);
        if (!autoTorchSessionActive) return false;
        gui.tick();
        statusText = "crafting torches for dark tunnel";
        return true;
    }

    private InventoryTriage.Stock protectedStock() {
        var stock = new InventoryTriage.Stock(goal);
        if (client.player != null) stock.recovery(client.player.getHealth(), client.player.getHungerManager().getFoodLevel());
        stock.reserve(active);
        for (Task task : queue) stock.reserve(task);
        fieldWork.protectSmelts(stock);
        return stock;
    }

    List<String> discardCandidates(ClientPlayerEntity player) {
        return InventoryTriage.summarizeDiscardCandidates(player, protectedStock(), 6, gui.discarded);
    }

    private boolean staleOrder(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (active.kind() == TaskKind.SMELT && !smeltRecovery && unfinishedSmelts.isEmpty()
                && TaskPolicy.deferBatch(active, player.getHealth(), player.getHungerManager().getFoodLevel(),
                    GuiHands.countEdibleFood(player, false), countRawMeat(player))) {
            if (smeltOwnsFurnace) recoverEmptyFurnace();
            finishActive("blocked", "need food to heal before starting another batch", tick);
            return true;
        }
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
        boolean table = recipe.needsTable && (client.currentScreen instanceof CraftingScreen
            || findNearbyWorkstation(player, world, Blocks.CRAFTING_TABLE, 10) != null);
        String missing = GuiHands.craftBlocker(player, recipe, 1, table);
        if ("inventory_full".equals(missing) && startWorkspaceClear(player, tick)) return true;
        if (missing == null) return false;
        finishCraft(world, tick, "blocked", "cannot craft " + active.target() + ": need " + missing);
        return true;
    }

    private void stageTableWork(ClientPlayerEntity player, ClientWorld world, int tick) {
        Task next = queue.peekFirst();
        if (next != null && next.kind() == TaskKind.SMELT && unfinishedSmelts.isEmpty()
                && GuiHands.countStone(player) >= 8) {
            // A funded furnace prerequisite belongs in this table session, before packing.
            queue.removeFirst();
            queue.addFirst(prepareWorkstation(next, player, world, tick));
        }
    }

    private void finishCraft(ClientWorld world, int tick, String outcome, String detail) {
        if (gui.state() == GuiHands.State.DONE || gui.state() == GuiHands.State.FAILED) gui.acknowledgeDone();
        if ("completed".equals(outcome) && placedTablePos != null) stageTableWork(client.player, world, tick);
        boolean keepOpen = "completed".equals(outcome) && nextQueuedCraftUsesSameScreen(client.currentScreen instanceof CraftingScreen);
        if (!keepOpen && client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?>) {
            gui.closeOpenScreen();
        }
        Task next = queue.peekFirst();
        boolean nearbyWork = placedTablePos != null && "completed".equals(outcome)
            && !WorkstationPlacement.inDescent(client.player.getBlockPos(), placedTablePos,
                route.stairHintDx(tick), route.stairHintDz(tick))
            && craftBatch.resume(active, next, tick);
        if (!nearbyWork) {
            craftBatch.clear();
            if (!keepOpen && !needsTable(next)) packTable(world);
        }
        finishActive(outcome, detail, tick);
    }

    private static boolean needsTable(Task next) {
        if (next == null || next.kind() != TaskKind.CRAFT) return false;
        var recipe = parseRecipe(next.target());
        return recipe == null || recipe.needsTable;
    }

    private void packTable(ClientWorld world) {
        if (placedTablePos == null) return;
        if (world.getBlockState(placedTablePos).isOf(Blocks.CRAFTING_TABLE)) {
            beginRecovery(placedTablePos, Items.CRAFTING_TABLE);
        }
        placedTablePos = null;
        craftBatch.clear();
    }

    private void updateTableRecovery(ClientPlayerEntity player, ClientWorld world, int tick) {
        Task work = active != null ? active : queue.peekFirst();
        if (packing != null) {
            // A new order can reclaim an intact table, never interrupt a swing or pickup.
            if (packing.item == Items.CRAFTING_TABLE && packing.fresh() && needsTable(work)
                    && world.getBlockState(packing.site).isOf(Blocks.CRAFTING_TABLE)) {
                placedTablePos = packing.site;
                endRecovery();
            }
            return;
        }
        if (work != null && work.kind() == TaskKind.CRAFT) return;
        if (craftBatch.nearby(work, tick, player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(placedTablePos)))) {
            Task next = queue.peekFirst();
            if (active != null && !changingPlan && (CraftBatch.picks(next)
                    || queue.size() > 1 && next.kind() == TaskKind.MINE_STONE)
                    && !mustFinishAction(tick) && motor.breakingProgress() <= 0
                    && craftBatch.promoteFollowUp(active, queue, GuiHands.countStone(player),
                        GuiHands.countItem(player, Items.STONE_PICKAXE))) {
                finishActive("partial", "crafting ordered spare pickaxes", tick);
            }
            return;
        }
        if (route.isMidPillar() || route.isMidBridge() || committedOreWork() || motor.breakingProgress() > 0
                || smeltCommitted() || foodRecoveryCommitted()) return;
        packTable(world);
    }

    private void mergeQueuedCrafts() {
        if (!changingPlan && CraftBatch.picks(active)) {
            if ("local".equals(active.source()) && !gui.isBusy() && queue.size() > 1
                    && craftBatch.replacingBefore(queue.peekFirst())) {
                active = craftBatch.extend(active, queue, GuiHands.countStone(client.player));
            }
        }
    }

    /** Supply missing tools for the requested operation, never a hard-coded objective sequence. */
    private Task prepareWorkstation(Task work, ClientPlayerEntity player, ClientWorld world, int tick) {
        if (work.kind() == TaskKind.CRAFT) {
            GuiHands.RecipeId recipe = parseRecipe(work.target());
            if (recipe == null || recipe.output == null || GuiHands.countItem(player, recipe.output) >= work.count()) return work;
            int have = GuiHands.countItem(player, Items.IRON_INGOT);
            int availableIron = have + GuiHands.countItem(player, Items.RAW_IRON);
            int cost = TaskPolicy.ingredientCount(recipe.rows, 'i');
            if (cost == 0 || availableIron < cost || isLocalTaskOnCooldown(TaskKind.SMELT, "iron_ingot", tick)) return work;
            int iron = TaskPolicy.fundedIron(0, availableIron, cost, work.count() - GuiHands.countItem(player, recipe.output));
            // Fund the adjacent requested crafts in one batch, never speculative gear.
            for (Task next : queue) {
                if (next.kind() != TaskKind.CRAFT) break;
                GuiHands.RecipeId following = parseRecipe(next.target());
                if (following == null || following.output == null || following == recipe) break;
                int nextCost = TaskPolicy.ingredientCount(following.rows, 'i');
                if (nextCost == 0) break;
                int additional = next.count() - GuiHands.countItem(player, following.output);
                iron = TaskPolicy.fundedIron(iron, availableIron, nextCost, additional);
                if (additional > 0 && availableIron - iron < nextCost) break;
            }
            if (iron <= have) return work;
            queue.addFirst(work);
            work = localTask(TaskKind.SMELT, "iron_ingot", iron, null);
        }
        if (work.kind() != TaskKind.SMELT || foodRecovery.owns(work) || placedFurnacePos != null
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

    private static boolean woodTask(Task task) {
        return task != null && (task.kind() == TaskKind.GATHER_WOOD
            || task.kind() == TaskKind.GATHER_BLOCK && TrunkAccess.aggregate(task.target()));
    }

    private static BlockPos requestedGrove(Task task) {
        return woodTask(task) && task.kind() == TaskKind.GATHER_BLOCK ? task.pos() : null;
    }

    private boolean woodTask() { return woodTask(active); }
    private BlockPos requestedGrove() { return requestedGrove(active); }

    private boolean haveWood(ClientPlayerEntity player, int logs) {
        return haveWood(active, logs, GuiHands.countPlanks(player));
    }

    static boolean haveWood(Task order, int logs, int planks) {
        int target = Math.max(1, order.count());
        return logs >= target || order.kind() == TaskKind.GATHER_WOOD && order.source().equals("local")
            && logs + planks / 4 >= target;
    }

    private void choppedLog(BlockPos log) {
        lastChoppedLogPos = log;
        trunkAccess.opened(log);
        blacklistedTargets.add(log);
        activeTargetBlock = null;
        treeApproach.clear();
        noMineProgressTicks = replanCooldown = 0;
        route.clear();
    }

    private void tickGatherWood(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (route.isMidPillar()) {
            route.tick(currentTick, true);
            return;
        }
        int haveLogs = GuiHands.countLogs(player);
        if (haveWood(player, haveLogs)) {
            expedition.reset();
            finishActive("completed", "gathered " + haveLogs + " logs", currentTick);
            return;
        }
        // If carrying an axe in the backpack, move it into the hotbar so we never chop bare-handed while owning an axe!
        if (hasAxe(player) && !ensureToolInHotbar(player, st -> st.getItem() instanceof net.minecraft.item.AxeItem)) {
            statusText = "moving axe to hotbar";
            return;
        }

        BlockPos feet = player.getBlockPos();
        if (ledgeExit != null && atLedge(player) && descendFromLedge(player, world)) {
            statusText = "descending to a lower tread";
            return;
        }
        // A single exposed stair is not the surface. Keep the actual ascent leg across
        // alternating roof/sky cells, unless a trunk comes directly into reach.
        boolean underground = treeApproach.ascending(route.currentPlan()) || isUndergroundOrRoofed(player, world);
        BlockPos site = requestedGrove();
        BlockPos previous = activeTargetBlock;
        // The break receipt arrives before the next task tick. A vanished log is not a failed route.
        if (previous != null && previous.equals(motor.lastBrokenBlock()) && motor.lastBrokenTick() == currentTick) {
            choppedLog(previous);
        } else if (previous != null && (!perception.observedLogs().contains(previous)
                || !TrunkAccess.atSite(previous, site) || !safeMineSite(player, previous) || behindRetreat(feet, previous)
                || !TrunkAccess.local(previous, feet) && course.avoidTree(previous, player.getPos(), currentTick))) {
            activeTargetBlock = null;
        } else if (!treeApproach.canPursue(previous, feet, underground, route.currentPlan())) {
            course.retireTree(previous, currentTick);
            activeTargetBlock = null;
        }
        // A trunk in hand beats a distant destination. Never switch between reachable faces mid-cut.
        boolean settled = player.isOnGround() && !player.isTouchingWater() && !player.isInLava();
        if (settled && !course.swimming() && (activeTargetBlock == null || currentTick % 6 == 0 && !motor.isMining()
                && !treeApproach.closing(route.currentPlan()) && !TrunkAccess.beside(feet, activeTargetBlock)
                && !canAimAt(player, activeTargetBlock))) {
            boolean directOnly = treeApproach.ascending(route.currentPlan())
                || activeTargetBlock != null && TrunkAccess.local(activeTargetBlock, feet);
            BlockPos immediate = nearbyTrunk(player, world, site, directOnly);
            if (immediate != null) {
                if (tracer != null && !immediate.equals(previous)) {
                    tracer.event("nearby_trunk", "pos", immediate.toShortString(),
                        "reachable", canAimAt(player, immediate), "excluded", blacklistedTargets.contains(immediate),
                        "avoidedArea", course.avoidTree(immediate, player.getPos(), currentTick));
                }
                activeTargetBlock = immediate;
            }
        }
        // Check the lip once, before committing to travel. Never interrupt a trunk or foliage route.
        if (!underground && site == null && activeTargetBlock == null && treeApproach.target == null && atLedge(player)
                && descendFromLedge(player, world)) {
            statusText = "descending to a lower tread";
            return;
        }
        if (activeTargetBlock == null && !treeApproach.ascending(route.currentPlan())
                && (currentTick >= exploreFallbackUntilTick || underground)) {
            activeTargetBlock = findBestLogTarget(player, underground);
        }
        if (!Objects.equals(previous, activeTargetBlock)) {
            treeApproach.clear();
            noMineProgressTicks = replanCooldown = 0;
            route.clear();
        }
        if (activeTargetBlock == null && site == null && currentTick < exploreFallbackUntilTick && !underground) {
            exploreForResources(player, world, currentTick, "repositioning for reachable trees");
            return;
        }

        if (activeTargetBlock == null) {
            if (site != null) {
                if (TrunkAccess.local(site, feet) && !behindRetreat(feet, site) && minePursuit.inspect()) {
                    var view = Vec3d.ofCenter(site);
                    motor.lookAtPoint(view, Motor.LookMode.NORMAL);
                    perception.inspectChannelPoint(view);
                    statusText = "checking the requested trunk";
                    return;
                }
                finishActive(haveLogs > 0 ? "partial" : "blocked", "no safe log approach left near "
                    + site.toShortString() + ", carrying " + haveLogs + " logs", currentTick);
                return;
            }
            // Swim out first under a coastal overhang. Else keep one ascent route, even without a pick.
            if (underground && !(player.isTouchingWater() && feet.getY() >= 60)) {
                if (treeApproach.target != null) {
                    treeApproach.clear();
                    route.clear();
                    replanCooldown = 0;
                }
                // The strategist can weigh the ascent against the cost
                // of a top-up. Spare sticks cannot satisfy a log order.
                climbToSurface(player, world, currentTick, "climbing to surface for wood");
                treeApproach.climbing(route.hasPlan() ? route.currentPlan() : null);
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
        if (treeApproach.closing(route.currentPlan()) && walkToTrunk(log, currentTick)) return;
        if (settled && player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(log)) <= (Motor.REACH + .87) * (Motor.REACH + .87)) {
            boolean direct = canAimAt(player, log);
            if (!direct && !motor.isMining()) {
                var under = TrunkAccess.underTrunk(feet, log, this::checkedTread);
                if (under != null && !behindRetreat(feet, under) && safeQuarry(player, under)
                        && treeApproach.shift()) {
                    route.clear();
                    motor.moveToward(Vec3d.ofBottomCenter(under), false, false, false, false);
                    motor.lookAtPoint(Vec3d.ofCenter(log), Motor.LookMode.NORMAL);
                    statusText = "stepping under the trunk";
                    return;
                }
            }
            BlockPos cut = direct ? log : findSafeOccludingBlock(player, world, log, true);
            if (direct && !world.getBlockState(log).isIn(BlockTags.LOGS)) {
                blacklistedTargets.add(log);
                activeTargetBlock = null;
                treeApproach.clear();
                route.clear();
                return;
            }
            if (direct || cut != null && canCutLeaf(player, cut)) {
                if (direct && !TrunkAccess.beside(feet, log)) {
                    closeOnTrunk(player, log, currentTick);
                    return;
                }
                if (!direct && !treeApproach.clearScreen(cut, motor.breakingProgress(cut),
                        client.crosshairTarget instanceof net.minecraft.util.hit.BlockHitResult hit
                            && hit.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK && cut.equals(hit.getBlockPos()))) {
                    retireTree(log, false, currentTick);
                    return;
                }
                if (direct) expedition.foundWood(log);
                if (route.hasPlan()) route.clear();
                motor.mineForHarvest(cut);
                if (direct) {
                    var item = world.getBlockState(log).getBlock().asItem();
                    harvestPickup = new HarvestPickup(active, log, item, GuiHands.countItem(player, item), currentTick, true);
                }
                statusText = direct ? "chopping wood" : "clearing view to trunk";
                if (motor.breakingProgress(cut) > 0.01f) noMineProgressTicks = 0;
                else if (++noMineProgressTicks > 45) retireTree(log, false, currentTick, direct);
                return;
            }
        }
        noMineProgressTicks = 0;
        approachTree(player, world, log, false, underground, currentTick);
    }

    private void closeOnTrunk(ClientPlayerEntity player, BlockPos log, int tick) {
        var feet = player.getBlockPos();
        if (!treeApproach.advance(log, feet)) {
            retireTree(log, false, tick, true);
            return;
        }
        var goal = TrunkAccess.besideTrunk(feet, log, p ->
            dryMiningRim(p) && safeQuarry(player, p) && !behindRetreat(feet, p));
        var walk = pathfinder.search(perception, player, feet, goal, HarvestPickup.WALK);
        if (walk.complete() && !walk.isEmpty() && walk.steps().size() <= 6) {
            treeApproach.close = walk;
            route.setPlan(walk);
            walkToTrunk(log, tick);
            return;
        }
        // Even a two-block swing can drop the log across an unwalkable gap.
        route.clear();
        if (++treeApproach.inspections > 5) {
            retireTree(log, false, tick, true);
        } else {
            var base = Vec3d.ofCenter(log.withY(Math.min(feet.getY(), log.getY()) - 1));
            var view = base.lerp(Vec3d.ofCenter(feet.down()), .1 * treeApproach.inspections);
            motor.lookAtPoint(view, Motor.LookMode.NORMAL);
            perception.inspectChannelPoint(view);
            statusText = "checking footing near the trunk";
        }
    }

    private boolean walkToTrunk(BlockPos log, int tick) {
        var result = route.tick(tick, false);
        statusText = "walking up to the trunk";
        if (result == RouteExecutor.Status.RUNNING) return true;
        route.clear();
        treeApproach.close = null;
        if (result == RouteExecutor.Status.COMPLETE) return false;
        retireTree(log, false, tick, true);
        return true;
    }

    /** One destination owns both the walk and the construction fallback, even across a leaf/soil edge. */
    static final class TreeApproach {
        private final MiningFace.Pursuit stance = new MiningFace.Pursuit();
        private BlockPos target;
        private double closest;
        private int stalled;
        private boolean building;
        private Pathfinder.Plan ascent;
        private Pathfinder.Plan close;
        private int inspections;
        private int shifts, screens, stalledHits;
        private BlockPos leaf;
        private float damage;

        boolean shift() { return ++shifts <= 12; }

        // A modest opening is worthwhile. Repeated contact without increased
        // damage is a failed cut, even if the crosshair never moved.
        boolean clearScreen(BlockPos cut, float progress, boolean onFace) {
            if (!cut.equals(leaf)) {
                if (++screens > 2) return false;
                leaf = cut.toImmutable();
                damage = 0;
                stalledHits = 0;
            }
            if (progress > damage) {
                damage = progress;
                stalledHits = 0;
            } else if (onFace) stalledHits++;
            return stalledHits <= 12;
        }

        boolean closing(Pathfinder.Plan leg) { return close != null && leg == close; }

        void climbing(Pathfinder.Plan leg) { ascent = leg; }

        boolean ascending(Pathfinder.Plan leg) { return ascent != null && leg == ascent; }

        boolean canPursue(BlockPos goal, BlockPos feet, boolean roofed, Pathfinder.Plan leg) {
            return goal == null || !ascending(leg) && (!roofed || feet.getSquaredDistance(goal) <= 49);
        }

        void clear() {
            target = null;
            ascent = null;
            close = null;
            inspections = 0;
            leaf = null;
            shifts = screens = stalledHits = 0;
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
        if (!underground) {
            course.pursueTree(goal, tick);
            if (tryDestinationSwim(player, goal, tick)) return;
        }
        Pathfinder.Goal destination = foliage ? Pathfinder.Goal.near(goal, 5)
            : treeApproach.stance.stance(goal, false, null);
        int blocks = scaffoldCount(player);
        boolean healthy = player.getHealth() > 10f;
        boolean build = treeApproach.building;
        statusText = foliage ? "heading toward visible trees" : build ? "climbing toward tree" : "approaching tree";
        RouteExecutor.Status result = stalled ? RouteExecutor.Status.STUCK : navigateToward(player, destination,
            build ? Pathfinder.Options.access(blocks) : Pathfinder.Options.travel(blocks, healthy), tick);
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
        retireTree(goal, foliage, tick, false);
    }

    private void retireTree(BlockPos goal, boolean foliage, int tick, boolean direct) {
        course.retireTree(goal, tick);
        if (foliage) blacklistNearbyObserved(perception.observedLeaves(), goal, 4, 6);
        else {
            BlockPos feet = client.player.getBlockPos();
            trunkAccess.failed(goal, feet, direct, tick);
            if (tracer != null) tracer.event("trunk_refusal", "pos", goal.toShortString(),
                "feet", feet.toShortString(), "direct", direct);
        }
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
        if (dy == 5 && horizDist <= Math.sqrt(2) && !lowerTrunk) return true;
        if (horizDist <= 3.5 && dy > 4) return !lowerTrunk && dy <= 4 + Math.min(scaffolds, 3);
        return horizDist <= 4.0 || !lowerTrunk;
    }

    private BlockPos findBestLogTarget(ClientPlayerEntity player) {
        return findBestLogTarget(player, false);
    }

    private BlockPos findBestLogTarget(ClientPlayerEntity player, boolean underground) {
        BlockPos feet = player.getBlockPos();
        BlockPos site = requestedGrove();
        int scaffolds = scaffoldCount(player);
        BlockPos best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (BlockPos pos : perception.observedLogs()) {
            if (!treeApproach.canPursue(pos, feet, underground, route.currentPlan())) continue;
            if (!TrunkAccess.atSite(pos, site) || !trunkAccess.permits(pos, feet, false, lastTick)) continue;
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

    private int miningQuota() { return Math.max(1, active.count()); }

    private void tickMineStone(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        int targetStone = miningQuota();
        int have = GuiHands.countStone(player);
        if (have >= targetStone) {
            finishActive("completed", "carrying " + have + " stone crafting blocks", currentTick);
            return;
        }
        // A newly activated order can reach dispatch before continueMiningFace
        // has had a safe tick to resolve the preceding order's cuts.
        if (quarry.wantsPickup()) {
            if (miningExit(player, world, currentTick)) return;
            if (quarry.blockedQuarry() || oreThreatened(player.getBlockPos(), quarry.first().pos())
                    || activeTicks > 0 && !quarry.committed(currentTick)
                        && (player.getHealth() < 13 || !perception.visibleHostiles().isEmpty())) {
                stopQuarry(player, "no safe pickup approach", currentTick);
            } else {
                statusText = "waiting for safe stone pickup";
            }
            return;
        }

        boolean retry = quarry.changingWall();
        if (changingPlan || dispatchStopped) {
            activeTargetBlock = null;
            miningFace.abandonTarget();
            return;
        }
        if (retry && !safeOreStep(player.getBlockPos())) {
            stopQuarry(player, "no safe alternative stone face", currentTick);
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
            activeTargetBlock = !retry && requested != null && isObservedStone(requested)
                    && safeMineSite(player, requested) && !MiningFace.quarryRim(requested, perception)
                ? requested : findBestStoneTarget(player, world, false);
            if (!Objects.equals(prev, activeTargetBlock)) {
                route.clear();
            }
        }
        if (currentTick < exploreFallbackUntilTick) {
            activeTargetBlock = null;
        }

        if (retry && quarry.retryExpired(currentTick, activeTargetBlock != null)) {
            stopQuarry(player, "no safe alternative stone face", currentTick);
            return;
        }
        if (activeTargetBlock != null) {
            if (MiningFace.acrossLavaCorner(player.getBlockPos(), activeTargetBlock, perception::getObserved)) {
                abandonMineTarget(activeTargetBlock);
                return;
            }
            if (player.isSubmergedInWater() || (player.isTouchingWater() && !player.isOnGround())) {
                clearRouteForExplore();
                exploreForResources(player, world, currentTick, "getting onto dry land before mining stone");
                return;
            }
            if (!player.isOnGround() && route.hasPlan()) {
                route.tick(currentTick, true);
                return;
            }
            boolean below = !MiningFace.quarryHeight(activeTargetBlock, player.getBlockY());
            if (!below && quarryReach(player, activeTargetBlock) && canAimAt(player, activeTargetBlock)) {
                workMineFace(player, world, activeTargetBlock, "mining stone");
                return;
            }
            if (!retry && below && openSurface(player, world)
                    && tryLowerTread(player, world, activeTargetBlock, currentTick)) return;
            boolean trySurfaceWalk = !isUndergroundOrRoofed(player, world)
                && activeTargetBlock.getSquaredDistance(player.getBlockPos()) > 5.0 * 5.0
                && activeTargetBlock.getY() >= player.getBlockY() - 8;
            // Step onto an exposed stair before mining its walls. Walking onto
            // the target turns it into support; select another face on landing.
            boolean tread = below && activeTargetBlock.getSquaredDistance(player.getBlockPos()) <= 6
                && dryMiningRim(activeTargetBlock.up()) && safeOreStep(activeTargetBlock.up());
            if (tread && oreThreatened(player.getBlockPos(), activeTargetBlock)) {
                abandonMineTarget(activeTargetBlock);
                return;
            }
            Pathfinder.Goal stance = MiningFace.quarryApproach(activeTargetBlock, perception, retry
                ? p -> dryMiningRim(p) && safeOreStep(p) && !oreThreatened(player.getBlockPos(), p) : null);
            int scaffolds = below ? 0 : scaffoldCount(player);
            Pathfinder.Options opts = retry || tread ? OreRecovery.QUARRY_WALK : trySurfaceWalk
                ? Pathfinder.Options.surface(scaffolds, player.getHealth() > 10f)
                : Pathfinder.Options.mining(scaffolds, player.getHealth() > 10f, true);
            RouteExecutor.Status st = navigateToward(player, stance, opts, currentTick);
            if (st == RouteExecutor.Status.STUCK && trySurfaceWalk && !retry) {
                replanCooldown = 0;
                route.clear();
                st = navigateToward(player, stance,
                    Pathfinder.Options.mining(scaffolds, player.getHealth() > 10f, true), currentTick);
            }
            statusText = tread ? "stepping down to stone" : "walking to stone";
            if (retry && (st == RouteExecutor.Status.COMPLETE || st == RouteExecutor.Status.STUCK)) {
                abandonMineTarget(activeTargetBlock);
                return;
            }
            if (st == RouteExecutor.Status.COMPLETE) {
                if (MiningFace.supports(player.getBoundingBox(), activeTargetBlock)) {
                    activeTargetBlock = null;
                    route.clear();
                } else clearMineOcclusion(player, world, activeTargetBlock);
            } else if (st == RouteExecutor.Status.STUCK) {
                if (tread) {
                    abandonMineTarget(activeTargetBlock);
                    return;
                }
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

        if (retry) {
            statusText = "checking for delayed stone pickup";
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
        Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
        int goalY = Math.min(player.getBlockY() - 6, 56);
        if (approachStair(player, world, "stone", goalY, currentTick)) return;
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.reachY(goalY), opts, currentTick);
        statusText = "digging down to stone";
        if (st == RouteExecutor.Status.STUCK) {
            route.clear();
            if (progressMonitor != null && openSurface(player, world)) {
                var feet = player.getBlockPos();
                progressMonitor.observeDepth(feet, goalY, player.isOnGround() && dryMiningRim(feet), currentTick);
                if (player.isOnGround() && dryMiningRim(feet)) progressMonitor.descentBlocked(true);
            }
            exploreForResources(player, world, currentTick, "seeking dry inland ground for stone");
        }
    }

    private boolean oreThreatened(BlockPos feet, BlockPos target) {
        if (perception.hasIncomingArrow()) return true;
        if (oreThreatTick != lastTick) {
            oreThreatTick = lastTick;
            oreThreats = perception.isCombatFlowActive() || !perception.visibleHostiles().isEmpty()
                ? perception.activeThreats(client.player) : List.of();
        }
        return MiningFace.threatened(feet, target, escapeHeading, lastTick - escapedAt, oreThreats);
    }

    private boolean witnessedOre(MiningFace.Kind kind, BlockPos pos) {
        BlockState state = perception.getObserved(pos);
        return state != null && miningKind(state) == kind;
    }

    boolean availableOre(BlockPos feet, BlockPos pos) {
        return safeMineLocation(pos, false) && !oreThreatened(feet, pos) && !repeatOreMiss(feet, pos);
    }

    private boolean accessibleOre(ClientPlayerEntity player, BlockPos feet, BlockPos pos, int tick) {
        return availableOre(feet, pos) && oreAccess.offered(pathfinder, perception, player, feet, pos,
            OreAccess.stock(player.getInventory()), tick, p -> safeOreStep(p) && !oreThreatened(feet, p));
    }

    private boolean repeatOreMiss(BlockPos feet, BlockPos pos) {
        var owner = active == null ? queue.peekFirst() : active;
        return fieldWork.repeatsMiss(owner, pos, miss -> miss.holds(perception, feet,
            bestPickaxeTier(client.player), scaffoldCount(client.player)));
    }

    private List<OreDeposits.Refusal> refusedOre() {
        var player = client == null ? null : client.player;
        return player == null ? List.of() : OreDeposits.Refusal.after(perception, minePursuit,
            active.pos(), activeTargetBlock, player.getBlockPos(), bestPickaxeTier(player), scaffoldCount(player));
    }

    private BlockPos remainingOre(MiningFace.Kind kind, BlockPos requested, BlockPos feet) {
        return miningFace.remainingOre(kind, requested, feet, observedOre(kind),
            p -> witnessedOre(kind, p) && availableOre(feet, p));
    }

    private boolean committedOreWork() {
        return oreRecovery.committed(lastTick)
            || stoneTask() && quarry.committed(lastTick)
            || miningFace.working(lastTick) && miningFace.targetKind().ore()
            || oreTask() && (minePursuit.committed(lastTick, changingPlan) || miningFace.working(lastTick));
    }

    private boolean oreTask() {
        return active != null && (active.kind() == TaskKind.MINE_ORE || active.kind() == TaskKind.GATHER_BLOCK)
            && requestedOreKind() != null;
    }

    private void finishOreAttempt(ClientPlayerEntity player, String reason, int tick) {
        if (!oreTask()) {
            finishActive("failed", reason, tick);
            return;
        }
        MiningFace.Kind kind = miningKind(requestedOreKind());
        Item drop = OreRecovery.drop(kind);
        int have = GuiHands.countItem(player, drop);
        String outcome = oreRecovery.outcome(kind, oreAttempt == active ? oreBeforeAttempt : have, have, miningQuota(), tick);
        if (outcome == null) {
            statusText = "waiting for " + drop.getName().getString() + " pickup";
            return;
        }
        if ("completed".equals(outcome)) miningFace.fulfilled(kind);
        String total = "carrying " + have + " of " + miningQuota() + " " + Registries.ITEM.getId(drop).getPath();
        BlockPos site = minePursuit.site(active.pos());
        if (site != null && !site.equals(active.pos())) total += ", nearer target " + site.toShortString();
        finishActive(outcome, outcome.equals("completed") ? total : reason + "; " + total, tick);
    }

    private void tickMineOre(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        // Paid cuts and drops are reconciled by continueMiningFace. A
        // replacement can wait for the landing, never for a new approach.
        if (changingPlan && !miningFace.working(currentTick)) {
            if (route.hasPlan()) route.settleOreStep(currentTick);
            return;
        }
        Perception.OreKind oreKind = requestedOreKind();
        if (oreKind == null) {
            finishActive("blocked", "mine_ore needs coal, iron or diamond", currentTick);
            return;
        }
        if (tickCaveDescent(player, world, currentTick)) return;
        MiningFace.Kind kind = miningKind(oreKind);
        Item drop = OreRecovery.drop(kind);
        int have = GuiHands.countItem(player, drop);
        // A suspended task resumes with its original baseline, not the contents after a replacement craft.
        if (oreAttempt != active) {
            oreAttempt = active;
            oreBeforeAttempt = have;
        }
        if (oreRecovery.settling(kind, currentTick)) {
            statusText = "waiting for " + drop.getName().getString() + " pickup";
            return;
        }
        if (have >= miningQuota()) {
            // Same-vein work runs before drop collection; never extend the quota to an unrelated deposit.
            finishOreAttempt(player, "", currentTick);
            return;
        }
        BlockPos feet = player.getBlockPos();
        BlockPos requested = minePursuit.site(active.pos());
        if (requested != null && activeTargetBlock == null && active.kind() == TaskKind.MINE_ORE
                && !perception.isDiagnosticRevealOres() && !miningFace.mined(kind, requested)) {
            requested = minePursuit.chooseSite(requested, feet, observedOre(kind),
                p -> witnessedOre(kind, p) && availableOre(feet, p));
        }
        BlockPos intent = activeTargetBlock != null ? activeTargetBlock : requested;
        if (intent != null && oreThreatened(feet, intent)) {
            miningFace.abandonTarget();
            route.clear();
            finishOreAttempt(player, "leaving " + active.target() + " approach exposed to hostiles", currentTick);
            return;
        }
        if (intent != null && (requested != null || !perception.isDiagnosticRevealOres())
                && !Perception.isOreWithinRange(feet, intent, Perception.MAX_ORE_TARGET_DIST)) {
            finishOreAttempt(player, "requested ore is beyond local pursuit range", currentTick);
            return;
        }

        if (!roomForOre(player, drop)) {
            if (!startWorkspaceClear(player, currentTick)) finishOreAttempt(player, "no room for " + active.target(), currentTick);
            return;
        }
        int reqTier = kind.requiredTier();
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
            if (requested != null && observedOre(kind).contains(requested) && witnessedOre(kind, requested)
                    && safeMineLocation(requested, false)) {
                activeTargetBlock = requested;
            } else if (requested != null || miningFace.vein() == kind) {
                activeTargetBlock = remainingOre(kind, requested, feet);
            }
            if (activeTargetBlock == null && canMineNow(player) && oreRecovery.first() == null
                    && perception.visibleHostiles().isEmpty() && player.hurtTime == 0 && player.getHealth() >= 13) {
                Vec3d opening = miningFace.inspectOpening(kind, requested, feet, perception, currentTick);
                if (opening != null && !oreThreatened(feet, BlockPos.ofFloored(opening))) {
                    // The view from the pickup edge can hide the side walls. Take at most one
                    // witnessed, level tread into the pocket; never open a block just to check.
                    BlockPos last = miningFace.last();
                    BlockPos step = new BlockPos(last.getX(), feet.getY(), last.getZ());
                    if (!player.horizontalCollision && feet.getSquaredDistance(step) == 1
                            && dryApproach(feet, step) && safeOreStep(step) && !oreThreatened(feet, step)) {
                        motor.moveToward(Vec3d.ofBottomCenter(step), false, false, true, false);
                    }
                    motor.lookAtPoint(opening, Motor.LookMode.NORMAL);
                    perception.inspectChannelPoint(opening);
                    statusText = "checking newly exposed " + active.target() + " faces";
                    return;
                }
            }
            if (activeTargetBlock == null && requested == null && canMineNow(player)) {
                activeTargetBlock = reachableOre(player, world, kind, false, null);
            }
            if (activeTargetBlock == null && requested == null && CaveProspect.ordinary(active, oreKind,
                    perception.isDiagnosticRevealOres())) {
                var deposits = new OreDeposits(perception, player.getPos(), player.isOnGround(), reflexes.flood::protects);
                activeTargetBlock = deposits.prospect(oreKind, true, blacklistedTargets,
                    p -> accessibleOre(player, feet, p, currentTick));
                if (activeTargetBlock == null)
                    activeTargetBlock = deposits.prospect(oreKind, false, blacklistedTargets,
                        p -> accessibleOre(player, feet, p, currentTick));
            } else if (activeTargetBlock == null && (requested == null || perception.isDiagnosticRevealOres())) {
                BlockPos origin = requested != null ? requested : feet;
                BlockPos site = requested;
                activeTargetBlock = perception.nearestMatchingOre(oreKind, origin, blacklistedTargets,
                    candidate -> miningFace.atSite(kind, site, candidate)
                        && (perception.isDiagnosticRevealOres() || witnessedOre(kind, candidate))
                        && availableOre(feet, candidate));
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
        if (!minePursuit.canSearchElsewhere(requested)) {
            inspectMineSite(player, world, currentTick);
            return;
        }
        if (CaveProspect.ordinary(active, oreKind, perception.isDiagnosticRevealOres())) {
            tickProspect(player, world, oreKind, feet.getY(), currentTick);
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
        queueStonePickAndResume(tick, 0);
    }

    private void queueStonePickAndResume(int tick, int held) {
        if (changingPlan) return;
        if (queue.isEmpty() || !queue.peekFirst().id().equals(active.id())) queue.addFirst(active);
        craftBatch.interrupt(queue.peekFirst());
        queue.addFirst(held > 0 ? localTask(TaskKind.CRAFT, "stone_pickaxe", held + 1, null)
            : replacementPick(queue, tick, GuiHands.countStone(client.player)));
        finishActive("partial", "crafting replacement stone pickaxe", tick);
    }

    private boolean miningExit(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (player.isTouchingWater() && !shoreExit.active() && obsidianTask()
                && canWade(player, world, activeTargetBlock)) return false;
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
        BlockPos site = minePursuit.site(active.pos());
        if (site == null || blacklistedTargets.contains(site) || reflexes.flood.protects(site)
                || oreTask() && !safeMineLocation(site, false)) {
            String reason = "no further exposed " + active.target() + " observed at the mining site";
            if (oreTask()) {
                MiningFace.Kind kind = miningKind(requestedOreKind());
                if (site != null && !miningFace.mined(kind, site)) {
                    reason = (!safeMineCut(site, false) ? "unsafe cut at "
                        : minePursuit.declined(site) ? "no supported mining stance at " : "no remaining target at ")
                        + site.toShortString();
                } else {
                    BlockPos seen = miningFace.remainingOre(kind, site, player.getBlockPos(), observedOre(kind),
                        p -> witnessedOre(kind, p));
                    if (seen != null) {
                        reason = "observed " + active.target() + " remains outside safe reach at " + seen.toShortString();
                    }
                }
            }
            finishOreAttempt(player, reason, tick);
            return;
        }
        approachMine(player, world, site, true, tick);
    }

    private boolean tryAnotherOreFace(BlockPos feet, BlockPos retired) {
        BlockPos site = minePursuit.site(active.pos() != null ? active.pos() : retired);
        BlockPos other = remainingOre(miningKind(requestedOreKind()), site, feet);
        if (other == null) return false;
        activeTargetBlock = other;
        minePursuit.focus(other, feet);
        return true;
    }

    private void approachMine(ClientPlayerEntity player, ClientWorld world, BlockPos target, boolean landmark, int tick) {
        BlockPos feet = player.getBlockPos();
        BlockState observed = perception.getObserved(target);
        boolean ore = !landmark && (oreTask() || observed != null && miningKind(observed).ore());
        boolean deposit = ore || landmark && oreTask();
        if (changingPlan && deposit) {
            if (route.hasPlan()) route.settleOreStep(tick);
            return;
        }
        if (!minePursuit.advance(target, player.isOnGround() ? feet : null, route.blocksBrokenCount(), tick)) {
            abandonMineTarget(target);
            if (landmark || ore && oreTask()) finishOreAttempt(player, "approach stalled before reaching " + target.toShortString(), tick);
            return;
        }
        if (deposit && minePursuit.scanning(tick)) {
            lookForOrePassage(player, target, tick);
            return;
        }
        int blocks = scaffoldCount(player);
        Pathfinder.Goal stance;
        RouteExecutor.Status st;
        boolean intermediate = false;
        boolean priced = deposit && !perception.isDiagnosticRevealOres() && oreAccess.handles(feet, target);
        if (priced) {
            stance = minePursuit.oreStance(target, perception, this::safeOreStep);
            st = landmark ? RouteExecutor.Status.STUCK : pricedApproach(player, feet, target, tick);
        } else if (deposit) {
            int missing = landmark ? 0 : Math.max(0, target.getY() - feet.getY() - 1 - blocks);
            if (!route.hasPlan() && player.isOnGround() && (blocks < 4 || missing > 0)
                    && stagePassageBlocks(player, tick, missing)) return;
            var approach = minePursuit.approach(feet, target, perception,
                p -> safeOreStep(p) && !oreThreatened(feet, p), blocks,
                landmark, shoreExit.recentWater(tick) != null);
            stance = approach.goal();
            intermediate = approach.intermediate();
            st = navigateToward(player, stance, approach.options(), tick);
        } else {
            boolean hard = isHardBlock(observed);
            boolean aboveWater = hard && perception.isNearKnownFluidAboveOrSide(target.getX(), target.getY(), target.getZ());
            stance = landmark ? Pathfinder.Goal.interactReach(target, 3.4)
                : minePursuit.stance(target, aboveWater, hard ? this::dryMiningRim : null);
            var opts = landmark || hard ? Pathfinder.Options.travel(blocks, player.getHealth() > 10f)
                : Pathfinder.Options.mining(blocks, player.getHealth() > 10f, true);
            st = navigateToward(player, stance, opts, tick);
        }
        statusText = "approaching " + active.target() + " at " + target.toShortString();
        if (st == RouteExecutor.Status.STUCK) {
            route.clear();
            if (deposit && minePursuit.retry(tick)) lookForOrePassage(player, target, tick);
            else {
                abandonMineTarget(target);
                if (ore && oreTask() && tryAnotherOreFace(feet, target)) return;
                if (ore && oreTask() || landmark) {
                    String reason = landmark ? "could not reach a viewpoint for " : priced
                        ? "no funded return route to a pickup stance for " : "no supported mining stance for ";
                    finishOreAttempt(player, reason + active.target() + " at " + target.toShortString(), tick);
                }
            }
        } else if (st == RouteExecutor.Status.COMPLETE && player.isOnGround()) {
            route.clear();
            if (deposit && (intermediate || !stance.isSatisfied(feet.getX(), feet.getY(), feet.getZ()))) return;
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

    private RouteExecutor.Status pricedApproach(ClientPlayerEntity player, BlockPos feet, BlockPos target, int tick) {
        int stock = OreAccess.stock(player.getInventory());
        java.util.function.Predicate<BlockPos> safe = p -> safeOreStep(p) && !oreThreatened(feet, p);
        if (!route.hasPlan() || !oreAccess.owns(route.currentPlan())) {
            if (!player.isOnGround()) return RouteExecutor.Status.RUNNING;
            route.clear();
            var plan = oreAccess.start(pathfinder, perception, player, feet, target, stock, minePursuit, safe);
            if (plan == null) return RouteExecutor.Status.STUCK;
            if (plan.isEmpty()) return RouteExecutor.Status.COMPLETE;
            route.setPlan(plan);
        }
        if (!oreAccess.keep(perception, target, stock, safe)
                || !OreAccess.equipped(player.getInventory(), perception, target, route.currentPlan())) {
            if (route.isMidBridge() || route.isMidPillar() || !player.isOnGround()) {
                route.settleOreStep(tick);
                return RouteExecutor.Status.RUNNING;
            }
            route.clear();
            return RouteExecutor.Status.STUCK;
        }
        var result = route.tick(tick, true);
        return result == RouteExecutor.Status.INVALIDATED ? RouteExecutor.Status.STUCK : result;
    }

    private void lookForOrePassage(ClientPlayerEntity player, BlockPos target, int tick) {
        double dx = target.getX() + .5 - player.getX(), dz = target.getZ() + .5 - player.getZ();
        double range = Math.hypot(dx, dz);
        float yaw = range < .5 ? player.getYaw() : (float) Math.toDegrees(Math.atan2(dz, dx)) - 90;
        // Sweep across the lip we need to see, not the floor below an overhead seam.
        float pitch = oreTask() ? (float) Math.clamp(Math.toDegrees(Math.atan2(player.getEyeY() - target.getY() - .5,
            Math.max(1.5, range))), -65, 65) : 26;
        motor.lookAroundHumanized(yaw + minePursuit.scanOffset(), pitch, 22, 12, tick, Motor.LookMode.SCAN);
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
    static boolean shouldFinishExposedOreVein(MiningFace.Kind ore, int pickTier, boolean needCoal, int freeSlots) {
        return freeSlots >= 2 && ore.ore() && pickTier >= ore.requiredTier()
            && (ore != MiningFace.Kind.COAL || needCoal);
    }

    private boolean safeMineSite(ClientPlayerEntity player, BlockPos pos) {
        return !MiningFace.supports(player.getBoundingBox(), pos) && safeMineLocation(pos, false);
    }

    private boolean safeMineLocation(BlockPos pos, boolean obsidian) {
        return !blacklistedTargets.contains(pos) && !minePursuit.declined(pos) && safeMineCut(pos, obsidian);
    }

    private boolean safeMineCut(BlockPos pos, boolean obsidian) {
        if (obsidian && portal.protects(pos) || reflexes.flood.protects(pos) || camp.owns(pos)
                || pos.equals(placedTablePos) || pos.equals(placedFurnacePos)) return false;
        BlockPos above = pos.up();
        if (above.equals(placedTablePos) || above.equals(placedFurnacePos)) return false;
        BlockState top = perception.getObserved(above);
        if (top != null && (top.hasBlockEntity() || top.isOf(Blocks.CRAFTING_TABLE) || top.isIn(BlockTags.BEDS)
                || top.getBlock() instanceof net.minecraft.block.FallingBlock)) return false;
        if (obsidian) return ObsidianCut.protection(perception, pos) != ObsidianCut.Protection.UNSAFE;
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
        return observed != null && isStoneBlock(observed) && !quarry.missedNearby(pos, lastTick);
    }

    private BlockPos findBestStoneTarget(ClientPlayerEntity player, ClientWorld world, boolean adjacentOnly) {
        BlockPos feet = player.getBlockPos();
        BlockPos best = null, rim = null;
        double rimScore = Double.POSITIVE_INFINITY;
        double bestScore = Double.POSITIVE_INFINITY;
        BlockPos approach = null;
        double approachCost = Double.POSITIVE_INFINITY;
        for (BlockPos pos : perception.observedStone()) {
            if (behindRetreat(feet, pos)) continue;
            int dy = pos.getY() - feet.getY();
            if (adjacentOnly && (dy < 0 || dy > 1 || pos.getSquaredDistance(miningFace.last()) > 3)) continue;
            double distance = pos.getSquaredDistance(feet);
            if (distance > 48 * 48 || blacklistedTargets.contains(pos)) continue;
            if (distance > 8 * 8 && (best != null || adjacentOnly || quarry.changingWall() || distance >= approachCost)) continue;
            if (!isObservedStone(pos) || !safeMineSite(player, pos)) continue;
            BlockState upper = perception.getObserved(pos.getX(), feet.getY() + 1, pos.getZ());
            boolean upperSolid = upper != null && !Perception.isPassable(upper);
            if (dy < 0 && upperSolid) continue;
            double score = mineScore(player, pos, upperSolid);
            if (oreThreatened(feet, pos) || MiningFace.acrossLavaCorner(feet, pos, perception::getObserved)
                    || quarry.changingWall() && portal.protects(pos)) continue;
            boolean close = MiningFace.pickupReach(pos, perception, feet.getX(), feet.getY(), feet.getZ());
            if (MiningFace.quarryRim(pos, perception)) {
                // Don't extend an unpaid batch along the lip. The original
                // request may still use an otherwise safe face as a last resort.
                if (!adjacentOnly && !quarry.changingWall() && close && score < rimScore
                        && canAimAt(player, pos) && isStoneBlock(world.getBlockState(pos))) {
                    rim = pos;
                    rimScore = score;
                }
                continue;
            }
            if (close && score < bestScore && canAimAt(player, pos) && isStoneBlock(world.getBlockState(pos))) {
                best = pos;
                bestScore = score;
            } else if (!adjacentOnly && best == null && distance < approachCost) {
                approach = pos;
                approachCost = distance;
            }
        }
        return best != null ? best : approach != null ? approach : rim;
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
        if (state.isOf(Blocks.DEEPSLATE) || state.isOf(Blocks.COBBLED_DEEPSLATE)) return MiningFace.Kind.DEEPSLATE;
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
            if (!witnessedOre(kind, pos) || !availableOre(player.getBlockPos(), pos)) continue;
            double score = mineScore(player, pos, false);
            if (score >= bestScore || !atOreStance(player, pos) || MiningFace.supports(player.getBoundingBox(), pos)
                    || !canAimAt(player, pos)) continue;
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
                if (!miningFace.connected(ore) || !availableOre(feet, ore) || MiningFace.supports(player.getBoundingBox(), ore)
                        || !witnessedOre(miningFace.vein(), ore) || atOreStance(player, ore)) continue;
                Vec3d center = Vec3d.ofCenter(ore);
                double distance = eye.squaredDistanceTo(center);
                if (distance > (Motor.REACH + 1.5) * (Motor.REACH + 1.5)) continue;
                for (Direction side : Direction.Type.HORIZONTAL) {
                    BlockPos next = feet.offset(side);
                    double cost = Vec3d.ofBottomCenter(next).add(0, eye.y - player.getY(), 0).squaredDistanceTo(center);
                    if (cost >= best || cost >= distance || next.down().equals(ore) || !dryApproach(feet, next)
                            || !safeOreStep(next) || !MiningFace.pickupReach(ore, perception, next.getX(), next.getY(), next.getZ())) continue;
                    best = cost;
                    step = next;
                }
            }
            if (step == null) return false;
            miningFace.approach(step);
        }
        if (!dryApproach(feet, step) || !safeOreStep(step) || oreThreatened(feet, step)
                || player.getPos().squaredDistanceTo(Vec3d.ofBottomCenter(step)) < 0.05) return false;
        motor.moveToward(Vec3d.ofBottomCenter(step), false, false, true, false);
        statusText = "stepping closer to exposed vein";
        return true;
    }

    private static boolean isStoneRequest(String target) {
        if (target == null) return false;
        String clean = VanillaRecipeCatalog.stripNamespace(target.trim().toLowerCase(java.util.Locale.ROOT));
        return clean.equals("stone") || clean.equals("cobblestone");
    }

    private boolean stoneTask() {
        return stoneTask(active);
    }

    private static boolean stoneTask(Task work) {
        return work != null && (work.kind() == TaskKind.MINE_STONE
            || work.kind() == TaskKind.GATHER_BLOCK && isStoneRequest(work.target()));
    }

    static boolean mayCutStone(Task owner, Task current, boolean retiring, int have, int requested) {
        return !retiring && owner == current && stoneTask(owner) && have < requested;
    }

    private boolean quarryReach(ClientPlayerEntity player, BlockPos target) {
        return MiningFace.pickupReach(target, perception, player.getBlockX(), player.getBlockY(), player.getBlockZ())
            && !MiningFace.acrossLavaCorner(player.getBlockPos(), target, perception::getObserved);
    }

    private void stopQuarry(ClientPlayerEntity player, String reason, int tick) {
        stopOreStep();
        finishActive("blocked", reason + ", carrying " + GuiHands.countStone(player)
            + " of " + miningQuota() + " stone crafting blocks", tick);
    }

    private Perception.OreKind requestedOreKind() {
        return requestedOreKind(active);
    }

    private static Perception.OreKind requestedOreKind(Task work) {
        String target = work.target() == null ? "" : work.target().trim().toLowerCase(java.util.Locale.ROOT);
        return gatherOreKind(VanillaRecipeCatalog.stripNamespace(target));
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
        if (!oreTask() || GuiHands.countItem(player, OreRecovery.drop(miningKind(requestedOreKind()))) < miningQuota()) return false;
        finishOreAttempt(player, "", tick);
        return true;
    }

    private static boolean roomForOre(ClientPlayerEntity player, Item drop) {
        return InventoryTriage.freeSlots(player) > 0
            || InventoryTriage.canAccept(player.getInventory(), drop.getDefaultStack(), false);
    }

    private boolean recoverOre(ClientPlayerEntity player, int tick) {
        return recoverMiningDrop(player, tick, oreRecovery);
    }

    private boolean tryQuarryWall(ClientPlayerEntity player, BlockPos feet, BlockPos failed) {
        if (changingPlan || !stoneTask() || !canMineNow(player) || !dryMiningRim(feet)
                || !safeOreStep(feet) || oreThreatened(feet, failed)) return false;
        var world = client.world;
        BlockPos wall = quarry.sideCut(feet, p -> {
            if (Math.abs(p.getX() - feet.getX()) + Math.abs(p.getZ() - feet.getZ()) != 1
                    || p.getY() < feet.getY() || p.getY() > feet.getY() + 1
                    || !isObservedStone(p) || MiningFace.quarryRim(p, perception)
                    || portal.protects(p) || oreThreatened(feet, p)
                    || !isSafePassageBlocker(player, world, p)) return false;
            BlockPos floor = p.down();
            if (p.getY() > feet.getY() && Pathfinder.dry(perception.getObserved(floor))) floor = floor.down();
            return Perception.isSolidSupport(perception.getObserved(floor))
                && quarry.roomForQuarryCut(player.getInventory(), miningKind(perception.getObserved(p)));
        });
        if (wall == null) return false;
        activeTargetBlock = wall;
        BlockState state = world.getBlockState(wall);
        strikeMineCut(player, wall, miningKind(state), wall, state, "mining a reachable side of the quarry");
        return true;
    }

    private boolean leaveStonePocket(ClientPlayerEntity player, OreRecovery drops, int tick) {
        // Refuse the approach immediately. A falling or late stack can
        // still reach the pack without taking a step toward the hazard.
        stopOreStep();
        route.clear();
        activeTargetBlock = null;
        miningFace.abandonTarget();
        switch (drops.unsafeLanding(tick)) {
            case WAIT -> statusText = "waiting for stone pickup from safe ground";
            case RESELECT -> statusText = "leaving an unsafe stone pocket";
            case STOP -> stopQuarry(player, "stone pickup approaches exhausted", tick);
        }
        return true;
    }

    private boolean recoverMiningDrop(ClientPlayerEntity player, int tick, OreRecovery drops) {
        OreRecovery.Cut cut = drops.first();
        if (cut == null) return false;
        BlockPos feet = player.getBlockPos();
        boolean stone = drops == quarry;
        if (stone && drops.blockedQuarry()) {
            if (tryQuarryWall(player, feet, cut.pos())) return true;
            if (!changingPlan && !dispatchStopped && stoneTask() && canMineNow(player)
                    && dryMiningRim(feet) && !oreThreatened(feet, cut.pos()))
                return leaveStonePocket(player, drops, tick);
            stopQuarry(player, "stone pickup approaches exhausted", tick);
            return true;
        }
        while (feet.getSquaredDistance(cut.pos()) > (stone ? 8 * 8 : 12 * 12) || reflexes.flood.protects(cut.pos())) {
            stopOreStep();
            drops.abandonFirst();
            cut = drops.first();
            if (cut == null) return false;
        }
        Vec3d aim = drops.aim(feet.getY(), tick, p -> Perception.isSolidSupport(perception.getObserved(p)));
        BlockPos landing = BlockPos.ofFloored(aim);
        boolean threatened = oreThreatened(feet, cut.pos()) || oreThreatened(feet, landing);
        if (threatened || !safeOreStep(landing) || stone && (Perception.isHazardBlock(perception.getObserved(landing))
                || MiningFace.acrossLavaCorner(feet, landing, perception::getObserved))) {
            stopOreStep();
            if (!stone) return false;
            if (threatened) {
                stopQuarry(player, "stone pickup threatened", tick);
                return true;
            }
            return leaveStonePocket(player, drops, tick);
        }
        Item drop = OreRecovery.drop(cut.kind());
        if (!roomForOre(player, drop)) {
            stopOreStep();
            if (tick - lastAutoTriageTick < 40) {
                statusText = "waiting for room for " + drop.getName().getString();
                return true;
            }
            if (startWorkspaceClear(player, tick)) return true;
            if (stone) {
                stopQuarry(player, "no room for stone drops", tick);
                return true;
            }
            drops.abandonFirst();
            return false;
        }
        statusText = "collecting " + drop.getName().getString();
        if (!drops.pursue(player.isOnGround() ? feet : null, route.blocksBrokenCount(), tick)
                || cut != drops.first()) {
            stopOreStep();
            return drops.first() != null;
        }
        if (oreStep == null || player.isOnGround() && !landing.equals(oreStep)) {
            route.clear();
            replanCooldown = 0;
            oreStep = landing;
        }
        Pathfinder.Goal contact = drops.contact(aim, step -> safeOreStep(step)
            && (!stone || dryMiningRim(step) && !oreThreatened(feet, step)));
        if (player.isOnGround() && contact.isSatisfied(feet.getX(), feet.getY(), feet.getZ())) {
            route.clear();
            Vec3d center = Vec3d.ofBottomCenter(feet);
            Vec3d point = center.add(Math.clamp(aim.x - center.x, -.2, .2), 0, Math.clamp(aim.z - center.z, -.2, .2));
            if (point.squaredDistanceTo(player.getPos()) > .025) motor.moveToward(point, false, false, true, false);
            drops.inspect(feet);
        } else {
            boolean valuable = !stone && cut.kind() != MiningFace.Kind.COAL;
            boolean access = valuable && bestPickaxeTier(player) > 0;
            if (access && !route.hasPlan() && player.isOnGround()) {
                if (!ensureToolInHotbar(player, stack -> pickaxeTier(stack.getItem()) > 0)) return true;
                if (scaffoldCount(player) < 4 && stagePassageBlocks(player, tick)) return true;
            }
            // A quarry should get closer on witnessed ground. No scaffolds,
            // new mining or hypothetical floors just to collect loose rock.
            var result = navigateToward(player, contact, stone ? OreRecovery.QUARRY_WALK : access
                ? Pathfinder.Options.access(scaffoldCount(player)) : Pathfinder.Options.surface(0, false), tick);
            if (result == RouteExecutor.Status.RUNNING && route.hasPlan()) return true;
            if (result == RouteExecutor.Status.STUCK) {
                route.clear();
                if (stone && player.isOnGround()) {
                    var view = quarry.quarryView(feet, aim,
                        p -> safeOreStep(p) && dryMiningRim(p) && !oreThreatened(feet, p));
                    var closer = pathfinder.search(perception, player, feet, view, OreRecovery.QUARRY_WALK);
                    if (closer.complete() && !closer.isEmpty()) {
                        route.setPlan(closer);
                        statusText = "stepping closer to the stone drop";
                        return true;
                    }
                }
                // A broken pick does not prevent walking over a drop. Replace it only for blocked access.
                if (!changingPlan && valuable && !access && active != null && active.kind() != TaskKind.SMELT
                        && canCraftStonePickaxeNow(player) && !isLocalTaskOnCooldown(TaskKind.CRAFT, "stone_pickaxe", tick)) {
                    stopOreStep();
                    queueStonePickAndResume(tick);
                    return true;
                }
                drops.routeFailed();
                if (cut != drops.first()) stopOreStep();
            }
        }
        if (stone && aim.y < player.getY()) perception.inspectChannelPoint(Vec3d.ofCenter(landing.down()));
        motor.lookAtPoint(aim.add(0, .15, 0), Motor.LookMode.NORMAL);
        return true;
    }

    private void resetMiningFace() {
        oreAccess.release();
        miningFace.clear();
        oreRecovery.clear();
        quarry.clear();
        oreStep = null;
        oreAttempt = null;
        minePursuit.reset();
        travelProgress.forgetDescent();
    }

    private void endMiningTask() {
        oreAccess.release();
        miningFace.endTask();
        oreStep = null;
        minePursuit.reset();
    }

    private void reconcileMiningDrops(OreRecovery drops, ClientPlayerEntity player, int tick) {
        OreRecovery.Cut previous = drops.first();
        if (previous == null || !inventorySettled()) return;
        drops.reconcile(player.getInventory(), player.getPos(), tick);
        if (previous != drops.first() && (drops != quarry || stoneTask())) stopOreStep();
        if (drops.first() == null) return;
        for (ItemEntity item : perception.visibleDrops()) {
            if (item.squaredDistanceTo(player) <= 64 && !gui.discarded.near(item.getStack().getItem(), item.getBlockPos(), player.age)) {
                drops.observe(item.getStack().getItem(), item.getId(), item.getPos(), tick);
            }
        }
    }

    // A queued job must reach dispatch, even if it's another order for
    // this deposit. Its own quota and location will be checked there.
    static boolean yieldVein(MiningFace face, Task active, Task queued, boolean changing,
                             int carried, int pending) {
        if (face.target() != null && !face.targetKind().ore()) return false;
        // Aiming can precede the very first confirmed break. A new task
        // still owns the next uncommitted swing at that point.
        if (face.vein() == null && face.target() == null) return false;
        if (changing) return true;
        boolean waiting = queued != null && !FieldWork.observation(queued);
        if (active == null || FieldWork.observation(active)) return waiting;
        if (face.vein() == null) return false;
        if (active.kind() == TaskKind.MINE_ORE || active.kind() == TaskKind.GATHER_BLOCK) {
            var requested = requestedOreKind(active);
            if (requested == null) return face.paidQuota();
            if (miningKind(requested) != face.vein()) return false;
            // Loose drops justify pausing to collect. Only the inventory
            // check in finishOreAttempt can pay the order.
            return (waiting || face.paidQuota()) && carried + pending >= Math.max(1, active.count());
        }
        return face.paidQuota() && active.kind() != TaskKind.SMELT
            && (face.target() == null || face.paidFace(face.targetKind(), face.target()));
    }

    /** Reconcile the previous vanilla attack before either a drop chase or target revalidation can erase it. */
    private boolean continueMiningFace(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        BlockPos broken = motor.lastBrokenBlock();
        if (broken != null) quarry.confirmQuarry(miningKind(motor.lastBrokenState()), broken, motor.lastBrokenTick());
        boolean gathering = active != null && active.kind() == TaskKind.GATHER_BLOCK && !woodTask()
            && !isStoneRequest(active.target()) && !oreTask();
        if (miningFace.confirm(broken, motor.lastBrokenTick())) {
            rockBrokenCount++;
            obsidianCut.confirm(broken, motor.lastBrokenTick());
            if (!gathering && broken.equals(activeTargetBlock)) activeTargetBlock = null;
            if (miningFace.wasOreCut()) {
                oreRecovery.confirm(miningFace.vein(), broken, motor.lastBrokenTick());
                minePursuit.cutOre(broken);
                perception.markOreRetired(broken);
                blacklistedTargets.add(broken);
            }
            if (tracer != null) tracer.event("mining_cut", "pos", broken.toShortString(),
                "block", Registries.BLOCK.getId(motor.lastBrokenState().getBlock()).getPath());
        }
        reconcileMiningDrops(oreRecovery, player, currentTick);
        reconcileMiningDrops(quarry, player, currentTick);
        if (miningFace.vein() != null && bestPickaxeTier(player) < miningFace.vein().requiredTier()) {
            miningFace.replacingPick(currentTick);
        }
        miningFace.expire(currentTick);
        // Clear an unstarted ore target even when a menu, a missing pick
        // or a wet landing will bypass the ordinary mining dispatch below.
        if (miningFace.target() != null && miningFace.targetKind().ore()
                && (changingPlan || active == null || FieldWork.observation(active))
                && yieldVein(miningFace, active, queue.peekFirst(), changingPlan, 0, 0)) {
            miningFace.releaseForHandoff(motor.breakingProgress(miningFace.cut()));
        }
        if (obsidianCut.pending()) {
            recoverObsidian(player, world, currentTick);
            return true;
        }
        if (pendingUse != null && active != null && active.kind() == TaskKind.GATHER_BLOCK) {
            checkItemUse(player, world, "water_bucket", currentTick);
            return true;
        }
        if (active != null && (active.kind() == TaskKind.MINE_ORE || active.kind() == TaskKind.GATHER_BLOCK && !woodTask())
                && activeTicks <= maxTaskTicks(active.kind(), perception.isDiagnosticRevealOres())
                && miningExit(player, world, currentTick)) return true;
        boolean stone = stoneTask();
        int carried = stone ? GuiHands.countStone(player) : 0;
        boolean unpaidStone = stone && carried < miningQuota() && quarry.wantsPickup();
        if (miningFace.target() == null && miningFace.last() == null && oreRecovery.first() == null && !unpaidStone) return false;
        if (client.currentScreen != null || !perception.visibleHostiles().isEmpty()
                || player.getHealth() < 13 || player.hurtTime > 0
                || descent != null && descent.isActivelyDescending() || portal != null && portal.isActive()) {
            stopOreStep();
            return false;
        }
        if (!canMineNow(player) && !(obsidianTask() && canWade(player, world, activeTargetBlock))) {
            if (oreStep != null && !player.isOnGround() && !player.isTouchingWater() && !player.isInLava()
                    && player.getAir() >= 280) return recoverMiningDrop(player, currentTick, unpaidStone ? quarry : oreRecovery);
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
        if (active != null && active.kind() == TaskKind.SMELT) {
            stopOreStep();
            return false;
        }
        if (next != null && next.kind() == TaskKind.CRAFT && (active != null || bestPickaxeTier(player) < 1)) return false;
        if (unpaidStone && (miningFace.last() == null || !quarry.batchStone(carried, miningQuota())
                || bestPickaxeTier(player) < 1 || changingPlan)) {
            return recoverMiningDrop(player, currentTick, quarry);
        }
        BlockPos target = miningFace.target();
        if (stone && target != null && miningFace.targetKind().stone()
                && (quarry.missedNearby(target, currentTick) || !quarryReach(player, target))) {
            miningFace.abandonTarget();
            return false;
        }
        if (target != null && miningFace.targetKind().ore()
                && (oreThreatened(player.getBlockPos(), target) || repeatOreMiss(player.getBlockPos(), target))) {
            miningFace.abandonTarget();
            route.clear();
            return false;
        }
        if (gathering) {
            if (recoverOre(player, currentTick)) return true;
            if (target == null || !target.equals(activeTargetBlock)) return false;
            tickGatherBlock(player, world, currentTick);
            return true;
        }
        MiningFace.Kind vein = miningFace.vein();
        if (oreTask()) {
            MiningFace.Kind requested = miningKind(requestedOreKind());
            BlockPos site = minePursuit.site(active.pos());
            boolean sameSeam = vein == requested && (site == null || miningFace.connected(site));
            if (!sameSeam && (target == null || miningFace.targetKind() != requested
                    || site != null && target.getSquaredDistance(site) > 3)) {
                return recoverOrFinishOre(player, currentTick);
            }
        }
        if (target != null && miningFace.targetKind().ore()
                && bestPickaxeTier(player) < miningFace.targetKind().requiredTier()) {
            return recoverOrFinishOre(player, currentTick);
        }
        boolean handoff = vein != null && (yieldVein(miningFace, active, queue.peekFirst(), changingPlan,
            GuiHands.countItem(player, OreRecovery.drop(vein)), oreRecovery.pending(vein))
            || (active == null || FieldWork.observation(active) || oreTask() && satisfiedNow(active)) && queue.isEmpty()
                && fieldWork.waitingBatch(r -> suppliedBatch(player, r.target(), r.count(), currentTick)));
        if (handoff && miningFace.releaseForHandoff(motor.breakingProgress(miningFace.cut()))) {
            return recoverOrFinishOre(player, currentTick);
        }
        if (target != null && (miningFace.targetKind().ore() || stone && carried < miningQuota())) {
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
        if (!handoff && vein != null && canFinishVein(player, vein)) {
            BlockPos ore = reachableOre(player, world, vein, true, null);
            if (ore != null) {
                workMineFace(player, world, ore, "finishing exposed ore vein");
                return true;
            }
            // Optical rays interleave over four phases. Give a newly opened face one sweep, not a blind dig.
            if (miningFace.wasOreCut() && miningFace.freshOpening(currentTick)) {
                statusText = "checking exposed ore face";
                return true;
            }
            if (oreRecovery.first() == null && stepCloserToVein(player, currentTick)) return true;
        }
        if (recoverOrFinishOre(player, currentTick)) return true;
        if (unpaidStone) {
            BlockPos nearby = findBestStoneTarget(player, world, true);
            if (nearby != null) {
                activeTargetBlock = nearby;
                workMineFace(player, world, nearby, "mining stone");
                return true;
            }
            if (miningFace.freshOpening(currentTick)) {
                statusText = "checking exposed stone face";
                return true;
            }
            return recoverMiningDrop(player, currentTick, quarry);
        }
        return false;
    }

    private boolean canFinishVein(ClientPlayerEntity player, MiningFace.Kind vein) {
        boolean coal = vein == MiningFace.Kind.COAL && needsCoal(player);
        return shouldFinishExposedOreVein(vein, bestPickaxeTier(player), coal, InventoryTriage.freeSlots(player));
    }

    private boolean needsCoal(ClientPlayerEntity player) {
        int requested = oreTask() && requestedOreKind() == Perception.OreKind.COAL ? miningQuota() : 0;
        return MiningFace.needsCoal(GuiHands.countItem(player, Items.COAL), oreRecovery.pending(MiningFace.Kind.COAL),
            requested, GuiHands.countItem(player, Items.CHARCOAL), GuiHands.countItem(player, Items.TORCH));
    }

    private void abandonMineTarget(BlockPos pos) {
        if (oreTask()) {
            minePursuit.decline(pos);
        } else {
            blacklistedTargets.add(pos);
        }
        if (pos.equals(activeTargetBlock)) activeTargetBlock = null;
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
        if (oreThreatened(player.getBlockPos(), target)) {
            route.clear();
            return;
        }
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
        boolean obsidian = obsidianTask() && (actual.isOf(Blocks.OBSIDIAN) || actual.isOf(Blocks.CRYING_OBSIDIAN));
        if (!canMineNow(player) && !(obsidian && canWade(player, client.world, cut))) return;
        stopOreStep();
        MiningFace.Kind material = miningKind(actual);
        if (material.ore() && !atOreStance(player, cut)) return;
        float progress = motor.breakingProgress(cut);
        if (goal.ore() && changingPlan && progress <= 0) return;
        if (goal.stone() && stoneTask() && (changingPlan || dispatchStopped)) return;
        if (goal.stone() && stoneTask() && MiningFace.acrossLavaCorner(player.getBlockPos(), cut, perception::getObserved)) {
            abandonMineTarget(target);
            return;
        }
        if (goal.stone() && quarry.changingWall() && stoneTask()
                && (!target.equals(cut) || quarry.retryExpired(lastTick, true)
                    || MiningFace.quarryRim(cut, perception) || oreThreatened(player.getBlockPos(), cut))) {
            abandonMineTarget(target);
            return;
        }
        if (!miningFace.request(target, goal, cut, material, lastTick, progress)) {
            abandonMineTarget(target);
            return;
        }
        if ((material == MiningFace.Kind.COAL || material == MiningFace.Kind.IRON)
                && GuiHands.countItem(player, Items.STONE_PICKAXE) > 0
                && !ensureToolInHotbar(player, st -> st.isOf(Items.STONE_PICKAXE))) {
            statusText = "preparing stone pickaxe";
            return;
        }
        if (actual.isToolRequired() && !ensureToolInHotbar(player, st -> st.isSuitableFor(actual))) {
            statusText = "preparing mining tool";
            return;
        }
        if (material.ore()) oreRecovery.beginCut(material, player.getInventory());
        if (material.stone() && goal.stone() && stoneTask()) {
            if (!quarry.roomForQuarryCut(player.getInventory(), material)) {
                if (quarry.wantsPickup()) {
                    miningFace.abandonTarget();
                    recoverMiningDrop(player, lastTick, quarry);
                    return;
                }
                if (!startWorkspaceClear(player, lastTick)) stopQuarry(player, "no room for stone drops", lastTick);
                return;
            }
            quarry.armQuarry(material, cut, player.getInventory(), lastTick);
        }
        // Never swing at an arbitrary crosshair obstruction while turning toward the chosen face.
        if (obsidian) {
            Task owner = active;
            motor.mineGuarded(cut, () -> active == owner && cut.equals(activeTargetBlock)
                && player.getMainHandStack().isSuitableFor(actual) && readyForObsidian(player, client.world, cut));
        } else if (goal.stone() && material.stone() && stoneTask()) {
            Task owner = active;
            int quota = miningQuota();
            motor.minePassage(cut, () -> mayCutStone(owner, active, changingPlan || dispatchStopped,
                    GuiHands.countStone(player), quota) && canMineNow(player) && safeMineSite(player, cut)
                && !oreThreatened(player.getBlockPos(), cut)
                && !MiningFace.acrossLavaCorner(player.getBlockPos(), cut, LavaBreach.sight(client, perception))
                && (!quarry.changingWall() || !portal.protects(cut) && !MiningFace.quarryRim(cut, perception))
                && MiningFace.pickupReach(cut, perception, player.getBlockX(), player.getBlockY(), player.getBlockZ(),
                    client.world::getBlockState) && player.getMainHandStack().isSuitableFor(actual));
        } else motor.mineBlock(cut, false, false);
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
        if (activeTicks == 0 || gui.state() == GuiHands.State.DONE) mergeQueuedCrafts();
        GuiHands.RecipeId recipe = parseRecipe(active.target());
        if (recipe == null) {
            tickDynamicCraft(player, world, currentTick);
            return;
        }
        int desiredTotal = Math.max(1, active.count());
        int have = recipe == GuiHands.RecipeId.PLANKS ? GuiHands.countPlanks(player)
            : recipe == GuiHands.RecipeId.BOAT ? SafeDescent.countBoats(player) : GuiHands.countItem(player, recipe.output);
        if (settleCraft(world, currentTick, have, desiredTotal)) return;

        boolean inTable = client.currentScreen instanceof CraftingScreen;
        if (recipe.needsTable && !inTable) {
            BlockPos nearbyTable = findNearbyWorkstation(player, world, Blocks.CRAFTING_TABLE, 10.0);
            if (nearbyTable != null || GuiHands.countItem(player, Items.CRAFTING_TABLE) > 0) {
                // Recheck after transfers, before spending a table setup on a now-unfunded job.
                if (nearbyTable == null && placement.target() == null) {
                    String blocker = GuiHands.craftBlocker(player, recipe, 1, false);
                    if (blocker != null) {
                        craftShortfall(world, currentTick, have, desiredTotal, blocker);
                        return;
                    }
                }
                openCraftTable(player, world, nearbyTable, currentTick);
                return;
            }
        }

        // Fund only useful whole batches, then reevaluate the real pack after each receipt.
        if (inTable) workstationOpenStuckTicks = 0;
        int requested = Math.ceilDiv(desiredTotal - have, recipe.batch);
        CraftCapacity.Step step = CraftCapacity.nextStep(player.getInventory(), player.currentScreenHandler,
            recipe, requested, inTable, placedTablePos != null);
        if (step.blocker() != null) {
            craftShortfall(world, currentTick, have, desiredTotal, step.blocker());
            return;
        }
        boolean intermediate = step.recipe() != recipe;
        boolean keepOpen = intermediate ? step.recipe() != GuiHands.RecipeId.CRAFTING_TABLE
            : step.executions() < requested || nextQueuedCraftUsesSameScreen(inTable)
                || inTable && recipe == GuiHands.RecipeId.STONE_PICKAXE;
        gui.startCraft(step.recipe(), step.executions(), keepOpen);
        statusText = "crafting " + step.recipe().name().toLowerCase();
    }

    private boolean settleCraft(ClientWorld world, int tick, int have, int requested) {
        if (have >= requested) {
            finishCraft(world, tick, "completed", (activeTicks == 0 ? "already carrying " : "crafted ") + active.target());
            return true;
        }
        if (gui.state() == GuiHands.State.FAILED) {
            String reason = gui.failReason();
            if (CraftCapacity.FULL.equals(reason) || "ingredients_changed".equals(reason)) {
                craftShortfall(world, tick, have, requested, reason);
            } else {
                finishCraft(world, tick, "failed", "craft gui failed: " + reason);
            }
            return true;
        }
        if (changingPlan) {
            finishCraft(world, tick, "replaced", "released after crafting step");
            return true;
        }
        if (gui.state() == GuiHands.State.DONE) gui.acknowledgeDone();
        return false;
    }

    private void craftShortfall(ClientWorld world, int tick, int have, int requested, String reason) {
        String need = CraftCapacity.FULL.equals(reason) ? "inventory space" : reason;
        finishCraft(world, tick, have > 0 ? "partial" : "blocked",
            "carrying " + have + "/" + requested + " " + active.target() + "; need " + need);
    }

    private void openCraftTable(ClientPlayerEntity player, ClientWorld world, BlockPos nearbyTable, int currentTick) {
        if (client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?>) {
            gui.closeOpenScreen();
            return;
        }
        if (nearbyTable != null) {
            approachAndInteractWorkstation(player, world, nearbyTable, currentTick, "walking to crafting table", "opening crafting table");
            return;
        }
        if (!ensureToolInHotbar(player, st -> st.isOf(Items.CRAFTING_TABLE))) return;
        int slot = motor.findHotbarItem(Items.CRAFTING_TABLE);
        BlockPos spot = placeWorkstation(player, world, slot, currentTick, "crafting table");
        if (spot != null) {
            placedTablePos = spot;
            perception.recordObserved(spot, world.getBlockState(spot), false);
        }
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
        if (settleCraft(world, currentTick, haveTarget, desiredTotal)) return;
        VanillaRecipeCatalog.PlannedCraftStep step = catalog.findNextCraftStep(targetClean, invCounts);
        if (step == null) {
            craftShortfall(world, currentTick, haveTarget, desiredTotal, catalog.resolveTargetIds(targetClean).isEmpty()
                ? "a known vanilla recipe" : "ingredients for " + targetClean);
            return;
        }
        VanillaRecipeCatalog.CraftingRecipe r = step.recipe();
        boolean inTable = client.currentScreen instanceof CraftingScreen;
        if (inTable) workstationOpenStuckTicks = 0;
        BlockPos table = !inTable && (r.needsTable() || !step.isFinalTarget())
            ? findNearbyWorkstation(player, world, Blocks.CRAFTING_TABLE, 10.0) : null;
        int requested = step.isFinalTarget() ? Math.ceilDiv(desiredTotal - haveTarget, r.outputCount()) : step.executions();
        int execs = Math.min(requested, r.outputCount() >= 4 ? 4 : 1);
        String blocker;
        do {
            blocker = CraftCapacity.dynamicBlocker(player.getInventory(), player.currentScreenHandler, targetClean,
                step, execs, table != null || inTable, placedTablePos != null);
        } while (blocker != null && --execs > 0);
        if (blocker != null) {
            craftShortfall(world, currentTick, haveTarget, desiredTotal, blocker);
            return;
        }
        if (r.needsTable() && !inTable) {
            if (table != null || GuiHands.countItem(player, Items.CRAFTING_TABLE) > 0) {
                openCraftTable(player, world, table, currentTick);
            } else {
                boolean logs = GuiHands.countPlanks(player) < 4;
                gui.startCraft(logs ? GuiHands.RecipeId.PLANKS : GuiHands.RecipeId.CRAFTING_TABLE, 1, logs);
                statusText = logs ? "crafting planks for table" : "crafting crafting_table";
            }
            return;
        }
        boolean keepOpen = !step.isFinalTarget() || execs < requested || nextQueuedCraftUsesSameScreen(inTable);
        gui.startDynamicCraft(r, execs, keepOpen);
        statusText = "crafting " + r.outputId();
    }

    // On the very next tick a reflex can replace the GUI result and eat the output.
    void settleFurnaceJob(ClientPlayerEntity player, int tick) {
        if (active == null || !gui.finishedFurnaceJob()) return;
        if (active.kind() == TaskKind.CAMP && camp.active()) {
            tickCamp(player, tick);
        } else if (active.kind() == TaskKind.INTERACT_BLOCK && furnacePickup != null) {
            finishFurnacePickup(tick);
        } else if (active.kind() == TaskKind.SMELT) {
            smeltCollecting = false;
            var result = gui.cacheResult();
            if (gui.state() == GuiHands.State.FAILED && ("furnace_load_unavailable".equals(gui.failReason())
                    || "furnace_transfer_unconfirmed".equals(gui.failReason()))) {
                smeltFuelFailed = true; // Reinspect and return any stalled input before giving up.
                if (foodRecovery.owns(active)) foodRecovery.preparationFailed(tick);
            }
            gui.acknowledgeDone();
            if (result == null) return; // Load, refuel or interrupted transfer.
            if (!result.empty()) {
                if (result.full() && startWorkspaceClear(player, tick)) return;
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
        if (smeltOutput.remaining(active.count(), have) == 0 || changingPlan || smeltRecovery || smeltFuelFailed
                || foodRecovery.owns(active)) {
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

    private boolean prepareSmeltFuel(ClientPlayerEntity player, int needed, int paidTicks) {
        int toSmelt = Math.min(GuiHands.countItem(player, smeltInputItem), needed);
        if (foodRecovery.owns(active) || !GuiHands.needsFuelPlanks(player, smeltInputItem, toSmelt, paidTicks)) return false;
        if (client.currentScreen instanceof FurnaceScreen) gui.closeOpenScreen();
        // The craft can consume the last log of one species.
        smeltInputItem = smeltOutputItem = null;
        gui.startCraft(GuiHands.RecipeId.PLANKS, 1);
        statusText = "crafting planks for furnace fuel";
        return true;
    }

    static boolean revokeSmeltSpend(Task current, OrderLedger.Change change) {
        return current != null && current.kind() == TaskKind.SMELT && change.replacing()
            && (change.retained() == null || change.retained().count() < current.count());
    }

    // A positive number authorizes starting one GUI load. Recovery and
    // handoff can inspect or retrieve the claimed contents, never top them up.
    static int furnaceLoad(FurnaceBatch batch, FurnaceBatch.Action action, boolean settling,
                           int outstanding, int available, int outputLimit) {
        if (settling) return 0;
        return switch (action) {
            case LOAD -> Math.max(0, outstanding);
            case REFUEL -> 1;
            case UNLOAD -> batch.extension(outstanding, available, outputLimit);
            default -> 0;
        };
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
            if (smeltOwnsFurnace && !unfinishedSmelts.containsKey(placedFurnacePos)) recoverEmptyFurnace();
            finishActive("failed", "smelt preparation failed: " + reason, currentTick);
            return;
        } else if (gui.state() == GuiHands.State.DONE || gui.state() == GuiHands.State.FAILED) {
            gui.acknowledgeDone(); // swaps, planks and triage are not furnace evidence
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
        boolean claimed = unfinishedSmelts.containsKey(placedFurnacePos);
        boolean settling = changingPlan || smeltRecovery || smeltFuelFailed;
        if (settling && !claimed) {
            if (smeltOwnsFurnace) recoverEmptyFurnace();
            finishActive(changingPlan ? "replaced" : "blocked", "no confirmed furnace batch to recover", currentTick);
            return;
        }
        if (smeltInputItem == null) {
            smeltInputItem = foodRecovery.owns(active) ? spareMeat(player) : resolveSmeltInput(active.target(), player);
            smeltOutputItem = resolveSmeltOutput(smeltInputItem);
        }
        int needed = claimed ? 1 : smeltOutput.remaining(active.count(), smeltOutputCount(player));
        if (!claimed && needed <= 0) {
            if (smeltOwnsFurnace) recoverEmptyFurnace();
            finishActive("completed", "already carrying requested output", currentTick);
            return;
        }
        if (!claimed && (smeltInputItem == null || smeltOutputItem == null || GuiHands.countItem(player, smeltInputItem) == 0)) {
            if (smeltOwnsFurnace) recoverEmptyFurnace();
            finishActive("blocked", "missing smelt input for " + active.target(), currentTick);
            return;
        }

        if (placedFurnacePos == null) {
            BlockPos nearby = findNearbyWorkstation(player, world, Blocks.FURNACE, 14.0);
            if (!unfinishedSmelts.containsKey(nearby)) placedFurnacePos = nearby;
        }
        BlockPos furnace = placedFurnacePos;
        if (furnace == null) {
            if (PassageLighting.optionalFurnace(active) && placement.target() == null
                    && findPlacementSpotNearPlayer(player, world, null, true) == null) {
                finishActive("blocked", "no safe furnace site for passage lighting", currentTick);
                return;
            }
            if (client.currentScreen == null && prepareSmeltFuel(player, needed, 0)) return;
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
            smeltFurnacesBefore = GuiHands.countItem(player, Items.FURNACE);
            BlockPos placed = placeWorkstation(player, world, slot, currentTick, "furnace");
            if (placed != null) {
                placedFurnacePos = placed;
                smeltPlacementTick = currentTick;
            }
            return;
        }

        if (smeltCooking(currentTick) && client.currentScreen == null) {
            int remTicks = smeltReadyTick - currentTick;
            if (workDuringCook(player, world, furnace, currentTick, remTicks, claimed && !settling)) return;
            double distToFurnaceSq = player.getBlockPos().getSquaredDistance(furnace);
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

        furnaceWindow.stop();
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
        if (claimed) claimSmelt(batch.raw() + batch.cooked());
        // The opening slot packet can briefly precede the flame/cooking properties.
        if ((action == FurnaceBatch.Action.REFUEL || action == FurnaceBatch.Action.LOAD || action == FurnaceBatch.Action.EMPTY)
                && currentTick - smeltOpenTick < 4) return;
        if (!settling && !foodRecovery.owns(active) && action == FurnaceBatch.Action.EMPTY && !handler.getSlot(1).hasStack()
                && firstLoad.retry(batch, GuiHands.countItem(player, smeltInputItem), currentTick - smeltOpenTick,
                    smeltLoaded || smeltOutput.collected() != 0)) {
            unfinishedSmelts.remove(furnace);
            statusText = "resuming interrupted furnace load";
            return;
        }
        // An emergency meal can consume the only fuel after an idle
        // smelt has been chosen. Reprice the first unpaid load at the
        // actual furnace. Never abandon the contents of a paid batch.
        if (!settling && action == FurnaceBatch.Action.LOAD && smeltOutput.collected() == 0
                && !fundedFirstLoad(active, smeltInputItem, needed, player.getInventory(),
                    world.getFuelRegistry()::getFuelTicks)) {
            gui.closeOpenScreen();
            if (smeltOwnsFurnace) recoverEmptyFurnace();
            finishActive("blocked", "supplies changed before starting the idle batch", currentTick);
            return;
        }
        if (!settling && !foodRecovery.owns(active) && action == FurnaceBatch.Action.LOAD
                && prepareSmeltFuel(player, needed, batch.burnTicks())) return;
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
            if (isMeatSmeltTarget(active.target())) foodRecovery.expectMeal(smeltReadyTick);
            smeltOpenTick = -1;
            gui.closeOpenScreen();
            statusText = "smelting " + batch.raw() + " remaining";
            return;
        }
        boolean firstBite = foodRecovery.owns(active);
        int load = furnaceLoad(batch, action, settling || firstBite && action != FurnaceBatch.Action.LOAD,
            smeltOutput.remaining(active.count(), smeltOutputCount(player)),
            GuiHands.countItem(player, smeltInputItem), handler.getSlot(2).getStack().getMaxCount());
        if (load > 0) {
            if (gui.startFurnaceLoad(smeltInputItem, firstBite ? 1 : load, true,
                    firstBite ? this::spareStock : GuiHands.UNLIMITED)) {
                if (action == FurnaceBatch.Action.LOAD)
                    firstLoad.started(GuiHands.countItem(player, smeltInputItem));
                // Recheck the site even if only a fuel click reaches the game.
                // A requested quantity is not evidence that any input arrived.
                claimSmelt(-1);
                statusText = action == FurnaceBatch.Action.REFUEL ? "refueling furnace"
                    : action == FurnaceBatch.Action.UNLOAD ? "adding " + load + " to the hot furnace" : "loading furnace";
            }
            return;
        }
        if (action == FurnaceBatch.Action.EMPTY && !handler.getSlot(1).hasStack()) {
            gui.closeOpenScreen();
            settleEmptyFurnace(player, currentTick);
            return;
        }
        // An unfunded or retired batch may return raw input instead of refueling.
        smeltFuelFailed |= batch.raw() > 0;
        smeltCollecting = gui.startFurnaceUnload(smeltOutput);
        if (smeltCollecting) {
            smeltOutput.expect(batch.cooked(), GuiHands.countItem(player, smeltOutputItem));
            if (isMeatSmeltTarget(active.target())) smeltOutput.countMeals(smeltOutputCount(player));
        }
        smeltOpenTick = -1;
        statusText = "collecting furnace contents";
    }

    private boolean workDuringCook(ClientPlayerEntity player, ClientWorld world, BlockPos site, int tick,
                                   int remaining, boolean authorized) {
        var feet = player.getBlockPos();
        if (!authorized || dispatchStopped || diagnosticOrderOnly() || foodRecovery.owns(active)
                || !player.isOnGround() || player.isTouchingWater() || player.isUsingItem() || player.hurtTime > 0
                || player.getHealth() < 15 || player.getHungerManager().getFoodLevel() < 15
                || FoodRecovery.needed(player.getHealth(), player.getHungerManager().getFoodLevel()) || !safeForFood(player, tick)
                || !perception.canSurvey(player) || !inventorySettled() || !dryMiningRim(feet)
                || !world.getBlockState(site).isOf(Blocks.FURNACE) || route.hasPlan()) {
            furnaceWindow.stop();
            return false;
        }
        Task travel = FurnaceWindow.journey(queue, player.getInventory());
        if (!furnaceWindow.out()) {
            if (remaining < 100 || motor.isMining() || feet.getSquaredDistance(site) > 10
                    || motor.findAimPoint(site) == null) return false;
            Item stage = furnaceWindow.stage(queue, player.getInventory(), remaining,
                perception.nearestObserved(perception.observedTables(), feet, 10, null) != null);
            if (stage != null && gui.startHotbarSwap(stack -> stack.isOf(stage))) {
                statusText = "preparing " + stage.getName().getString() + " while the furnace cooks";
                return true;
            }
            if (!furnaceWindow.mayLook(travel, tick, remaining)) return false;
            var sites = fastSites(feet);
            var need = FastSites.Needs.from(travel, GuiHands.countStone(player), GuiHands.countLogs(player),
                GuiHands.countPlanks(player), GuiHands.countItem(player, Items.STICK),
                GuiHands.countEdibleFood(player, false), player.getHungerManager().getFoodLevel(), player.getHealth());
            var look = sites.view(need, tick, player.getRotationVec(1), o ->
                o.stand().getSquaredDistance(site) <= 36 && (travel.pos() == null
                    || travel.pos().getSquaredDistance(o.focus()) < travel.pos().getSquaredDistance(feet)));
            if (look == null) {
                for (var side : Direction.Type.HORIZONTAL) {
                    var near = sites.inspection(side);
                    if (near != null && (travel.pos() == null
                            || travel.pos().getSquaredDistance(near.focus()) < travel.pos().getSquaredDistance(feet))) {
                        look = near;
                        break;
                    }
                }
            }
            if (look == null) return false;
            furnaceWindow.start(travel, look, feet, tick);
            if (tracer != null) tracer.event("furnace_survey", "order", travel.id(),
                "from", feet.toShortString(), "view", look.focus().toShortString(), "remaining", remaining);
        }
        var focus = furnaceWindow.focus();
        boolean aligned = focus != null && player.getRotationVec(1)
            .dotProduct(Vec3d.ofCenter(focus).subtract(player.getEyePos()).normalize()) > .98;
        var move = furnaceWindow.advance(travel, fastSites(feet), feet, tick, remaining, aligned);
        switch (move.action()) {
            case STEP, BACK -> {
                var step = move.target();
                if (!FastSites.dry(world.getBlockState(step.down()), world.getBlockState(step), world.getBlockState(step.up()))) {
                    furnaceWindow.stop();
                    return false;
                }
                motor.moveToward(Vec3d.ofBottomCenter(step), false, false, false, true);
                statusText = move.action() == FurnaceWindow.Action.STEP
                    ? "scouting the next route while the furnace cooks" : "returning to the cooking furnace";
            }
            case LOOK -> {
                motor.lookAtPoint(Vec3d.ofCenter(move.target()), Motor.LookMode.SCAN);
                statusText = "checking unexplored ground for the next route";
            }
            default -> { return false; }
        }
        return true;
    }

    private int smeltOutputCount(ClientPlayerEntity player) {
        return smeltOutputCount(player, active.target(), smeltOutputItem);
    }

    private static int smeltOutputCount(ClientPlayerEntity player, String target, Item output) {
        if (target != null && "raw_meat".equals(smeltGoal(target))) return countCookedMeat(player);
        return output == null ? 0 : GuiHands.countItem(player, output);
    }

    private void recoverEmptyFurnace() {
        beginRecovery(placedFurnacePos, Items.FURNACE);
    }

    private void finishSmelt(int have, int tick) {
        String outcome = FurnaceBatch.Output.stocked(active.count(), have) ? "completed" : "partial";
        if (smeltOwnsFurnace) {
            recoverEmptyFurnace();
            if ("completed".equals(outcome) && !changingPlan && !dispatchStopped && !smeltRecovery
                    && !foodRecovery.owns(active) && heldFurnace == null && unfinishedSmelts.isEmpty()
                    && queue.peekFirst() != null && queue.peekFirst().kind() == TaskKind.CRAFT
                    && client.player.getBlockPos().getSquaredDistance(placedFurnacePos) <= 16) {
                heldFurnace = FurnaceWindow.hold(queue, packing,
                    job -> fundedAtFurnace(client.player, job.target(), job.count()),
                    queue.size() == 1 && fieldWork.waitingBatch(r -> fundedAtFurnace(client.player, r.target(), r.count())));
                if (heldFurnace != null) packing = null;
            }
        }
        finishActive(outcome, "furnace emptied; collected " + smeltOutput.collected()
            + ", carrying " + have + " of " + active.count() + " requested", tick);
    }

    private void observePrey(ClientPlayerEntity player, int tick) {
        Identifier dimension = player.getWorld().getRegistryKey().getValue();
        if (!dimension.equals(preyDimension)) {
            preyDimension = dimension;
            lootLeads.clear();
            hunt = new HuntPursuit();
            pursuitRoute = null;
        }
        for (LivingEntity animal : perception.visibleLiving()) {
            if (animal.squaredDistanceTo(player) > 40 * 40) break;
            String species = Registries.ENTITY_TYPE.getId(animal.getType()).getPath();
            if (Perception.isFoodAnimal(animal) || FoodRecovery.fishing(species)) {
                hunt.remember(species, animal.getId(), animal.getPos(), tick);
            } else if (animal instanceof net.minecraft.entity.mob.MobEntity) {
                lootLeads.mob(species, animal.getId(), animal.getPos(), tick);
            }
        }
        for (ItemEntity seen : perception.visibleDrops()) {
            if (!seen.isAlive() || ignoredDrops.contains(seen.getId())
                    || gui.discarded.near(seen.getStack().getItem(), seen.getBlockPos(), player.age)) continue;
            lootLeads.drop(seen.getStack().getItem(), seen.getId(), seen.getPos(), tick);
        }
    }

    private boolean safeForFood(ClientPlayerEntity player, int tick) {
        BlockPos feet = player.getBlockPos();
        return !player.isOnFire() && !player.isInLava() && !player.hasVehicle()
            // Turning to face dinner must not make a nearby pursuer disappear.
            && !perception.isCombatFlowActive() && !perception.hasIncomingArrow()
            && tick - perception.lastAttackTick() >= 40
            && (escapeHeading == null || tick - escapedAt >= 100)
            && (perception.visibleHostiles().isEmpty() || perception.visibleHostiles().getFirst().squaredDistanceTo(player) > 18 * 18)
            && !reflexes.flood.near(feet) && !perception.isNearKnownLava(feet.getX(), feet.getY(), feet.getZ());
    }

    private boolean tryFloatingMeal(ClientPlayerEntity player, int tick) {
        if (!FoodRecovery.canHunt(active, changingPlan)
                || player.getAir() < 260 || player.isSubmergedInWater() || !player.isTouchingWater() && !player.isOnGround()
                || shoreExit.active() || !perception.visibleHostiles().isEmpty() || !safeForFood(player, tick)) return false;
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
        if (!player.isTouchingWater() || !hunt.fishing() || !hunt.committed(tick)) return false;
        String species = active.kind() == TaskKind.HUNT_ENTITY ? FoodRecovery.target(active) : null;
        return pursueFood(player, client.world, tick, species != null && FoodRecovery.fishing(species) ? species : null);
    }

    private boolean edibleDrop(ClientPlayerEntity player, ItemEntity item) {
        ItemStack stack = item.getStack();
        BlockPos p = item.getBlockPos();
        var refusal = refusedPockets.get(item.getId());
        if (refusal != null && refusal.holds(player.getBlockPos(), lastTick)) return false;
        if (!safeQuarry(player, p) || !HuntPursuit.Mode.FORAGE.affordable(false, false,
                player.distanceTo(item), item.getY() - player.getY(), player.getHealth())) return false;
        if (active != null && active.kind() == TaskKind.HUNT_ENTITY) {
            Item requested = huntMeat(FoodRecovery.target(active));
            if (requested != null && !stack.isOf(requested)) return false;
        }
        return !stack.isOf(Items.ROTTEN_FLESH) && Motor.foodScore(stack, true) > 0 && canPickUp(player, stack)
            && !gui.discarded.near(stack.getItem(), p, player.age);
    }

    private boolean followHarvest(ClientPlayerEntity player, int tick) {
        var pickup = harvestPickup;
        boolean cut = pickup.waitingForBreak();
        if (!pickup.confirmed(motor.lastBrokenBlock(), motor.lastBrokenTick(), motor.lastBrokenState())) {
            harvestPickup = null;
            return false;
        }
        if (cut && pickup.timber && active == pickup.owner && pickup.plant.equals(activeTargetBlock)) {
            choppedLog(pickup.plant);
        }
        boolean safe = !changingPlan && active == pickup.owner && safeForFood(player, tick)
            && !player.isTouchingWater() && !player.isUsingItem() && player.hurtTime == 0
            && client.currentScreen == null && !route.isMidPillar() && !route.isMidBridge()
            && (!pickup.timber || HarvestPickup.canCollectTimber(player.getHealth(), player.getHungerManager().getFoodLevel()))
            && !descent.isActivelyDescending() && safeQuarry(player, pickup.plant);
        var prior = BlockPos.ofFloored(pickup.aim());
        boolean wasWaterborne = pickup.waterborne();
        ItemEntity seen = null;
        if (safe) {
            for (var item : perception.visibleDrops()) {
                if (!item.isAlive() || ignoredDrops.contains(item.getId())
                        || gui.discarded.near(item.getStack().getItem(), item.getBlockPos(), player.age)) continue;
                var refusal = refusedPockets.get(item.getId());
                if (pickup.timber && refusal != null && refusal.holds(player.getBlockPos(), tick)) continue;
                if (pickup.observe(item.getStack().getItem(), item.getId(), item.getPos(), item.getBoundingBox(),
                        tick, item.isOnGround(), item.isTouchingWater())) {
                    seen = item;
                    break;
                }
            }
        }
        var aim = pickup.aim();
        var feet = player.getBlockPos();
        var result = pickup.update(active, GuiHands.countItem(player, pickup.item), player.getPos(),
            player.getBoundingBox(), tick, safe && safeQuarry(player, BlockPos.ofFloored(aim)));
        if (result != HarvestPickup.Result.GAINED && !canPickUp(player, pickup.item.getDefaultStack()))
            result = HarvestPickup.Result.RELEASE;
        boolean raised = pickup.aboveLeaves(perception, player.getY());
        boolean canLower = raised && seen != null && canLowerDrop(player, seen);
        if (raised && !canLower && seen != null && seen.isOnGround() && tick - pickup.started > 8
                && result == HarvestPickup.Result.APPROACH) result = HarvestPickup.Result.EXPIRED;
        if (result == HarvestPickup.Result.RELEASE || result == HarvestPickup.Result.EXPIRED
                || result == HarvestPickup.Result.GAINED) {
            if (tracer != null) tracer.event("harvest_pickup", "item", Registries.ITEM.getId(pickup.item).getPath(),
                "result", result.name(), "gained", pickup.gained(), "ticks", tick - pickup.started);
            if (result == HarvestPickup.Result.EXPIRED && pickup.id() >= 0) ignoreLowPickup(pickup.id(), feet, tick);
            if (pickup.timber) leafPickup = null;
            harvestPickup = null;
            if (!route.isMidPillar() && !route.isMidBridge()) route.clear();
            return false;
        }
        if (wasWaterborne != pickup.waterborne() || !prior.equals(BlockPos.ofFloored(aim))) route.clear();
        if (pickup.timber) {
            // A raised stack can justify exactly the same checked support cut
            // as any other leaf pickup. Don't route onto the crown to fetch it.
            if (leafPickup != null || canLower) {
                if (tickLeafPickup(player, client.world, raised && !canLower ? null : seen, tick)) return true;
            }
            if (pickup.waitForTimber(tick, player.getBoundingBox(), player.isOnGround(), raised, view -> {
                motor.lookAtPoint(view, Motor.LookMode.NORMAL);
                perception.inspectChannelPoint(view);
            })) {
                route.clear();
                statusText = "waiting for the log to land";
                return true;
            }
        }
        if (result == HarvestPickup.Result.WAIT) {
            route.clear();
            motor.requestSneak();
            statusText = pickup.timber ? "checking log pickup" : "checking harvested food pickup";
            return true;
        }
        var goal = pickup.contact(player.getPos(), player.getBoundingBox(),
            p -> dryMiningRim(p) && safeQuarry(player, p) && !behindRetreat(feet, p));
        if (player.isOnGround() && goal.isSatisfied(feet.getX(), feet.getY(), feet.getZ())) {
            route.clear();
            motor.moveToward(pickup.contactPoint(feet), false, false, true, false);
        } else {
            var status = navigateToward(player, goal, HarvestPickup.WALK, tick);
            if (status == RouteExecutor.Status.RUNNING && route.hasPlan()) {
                statusText = pickup.timber ? "collecting a dropped log" : "approaching harvested food";
                return true;
            }
            if (status == RouteExecutor.Status.STUCK) {
                pickup.routeFailed();
                route.clear();
            }
        }
        motor.lookAtPoint(aim.add(0, .15, 0), Motor.LookMode.NORMAL);
        perception.inspectChannelPoint(aim);
        statusText = pickup.timber ? "checking footing near the log" : "checking footing near harvested food";
        return true;
    }

    /** Extend the ordinary nearby pickup to visible food farther away, including drops beside thorns. */
    private boolean gatherFoodDrop(ClientPlayerEntity player, int tick) {
        for (ItemEntity item : perception.visibleDrops()) {
            if (ignoredDrops.contains(item.getId()) || !edibleDrop(player, item)) continue;
            BlockPos p = item.getBlockPos();
            BlockState state = perception.getObserved(p);
            boolean thorns = state != null && state.isOf(Blocks.SWEET_BERRY_BUSH);
            if (thorns) {
                if (player.squaredDistanceTo(item) <= 36) {
                    Item drop = item.getStack().getItem();
                    harvestPickup = new HarvestPickup(active, p, drop, GuiHands.countItem(player, drop), tick, false);
                    route.clear();
                    return followHarvest(player, tick);
                }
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
            var st = navigateToward(player, Pathfinder.Goal.near(p, thorns ? 3 : .5),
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

    private boolean reachableForage(ClientPlayerEntity player, BlockPos pos) {
        BlockState plant = perception.getObserved(pos);
        if (plant == null || !Perception.ripeForage(plant) || !safeQuarry(player, pos) || !canAimAt(player, pos)) return false;
        return plant.isOf(Blocks.SWEET_BERRY_BUSH) || plant.isOf(Blocks.CAVE_VINES) || plant.isOf(Blocks.CAVE_VINES_PLANT)
            || safeMineSite(player, pos);
    }

    private boolean harvestForage(ClientPlayerEntity player, ClientWorld world, int tick, boolean passBy) {
        var plants = perception.observedForage();
        if (plants.isEmpty()) return false;
        BlockPos pos = !passBy && activeTargetBlock != null && plants.contains(activeTargetBlock) && !blacklistedTargets.contains(activeTargetBlock)
            ? activeTargetBlock : perception.nearestObserved(plants, player.getBlockPos(),
                passBy ? Motor.REACH + 1 : player.getHealth() <= 6 ? 10 : 24, blacklistedTargets);
        if (pos == null) return false;
        if (passBy && !reachableForage(player, pos)) return false;
        if (!passBy && !pos.equals(activeTargetBlock)) {
            activeTargetBlock = pos;
            route.clear();
        }
        BlockState plant = perception.getObserved(pos);
        if (plant != null && Perception.ripeForage(plant) && (passBy || safeQuarry(player, pos))) {
            if (passBy || canAimAt(player, pos)) {
                BlockState seen = world.getBlockState(pos);
                if (seen.isOf(plant.getBlock()) && Perception.ripeForage(seen)) {
                    Item produce = HarvestPickup.produce(seen);
                    if (produce == null || !canPickUp(player, produce.getDefaultStack())) return false;
                    int carried = GuiHands.countItem(player, produce);
                    if (seen.isOf(Blocks.SWEET_BERRY_BUSH) || seen.isOf(Blocks.CAVE_VINES) || seen.isOf(Blocks.CAVE_VINES_PLANT)) {
                        if (motor.interactBlock(pos)) {
                            harvestPickup = new HarvestPickup(active, pos, produce, carried, tick, false);
                            route.clear();
                            if (pos.equals(activeTargetBlock)) activeTargetBlock = null;
                            blacklistedTargets.add(pos);
                            if (passBy && tracer != null) tracer.event("opportunistic_resource", "kind", "berries", "pos", pos.toShortString());
                        }
                        statusText = "harvesting ripe berries";
                        return true;
                    }
                    if (safeMineSite(player, pos)) {
                        harvestPickup = new HarvestPickup(active, pos, produce, carried, tick, true);
                        route.clear();
                        motor.mineBlock(pos, false);
                        statusText = "harvesting ripe produce";
                        return true;
                    }
                }
            } else if (player.getHealth() > 6 || Math.abs(pos.getY() - player.getBlockY()) <= 2) {
                var st = approachSupply(player, world, Pathfinder.Goal.interactReach(pos, 3.0), tick, false);
                statusText = "approaching ripe food";
                if (st == RouteExecutor.Status.RUNNING || st == RouteExecutor.Status.COMPLETE
                        && handleOccludedTargetComplete(player, world, pos, false, "clearing view to ripe food")) return true;
            }
        }
        if (passBy) {
            // A reachable plant that was already harvested is not a fresh lead.
            perception.recordObserved(pos, world.getBlockState(pos), false);
            return false;
        }
        blacklistedTargets.add(pos);
        activeTargetBlock = null;
        route.clear();
        return false;
    }

    void pauseForMeal(int tick) {
        if (barter != null && barter.spent()) {
            finishActive("partial", "stopped bartering for food and recovery", tick);
            return;
        }
        // Keep the issued trip, including its original range and time
        // limits. Reissuing the permission could fund a second detour.
        if (!changingPlan && ("model".equals(active.source()) || "field".equals(active.source()))) queue.addFirst(active);
        finishActive("replaced", "pausing for food and recovery", tick);
    }

    private boolean foodRecoveryCommitted() {
        return !changingPlan && foodRecovery.committed(active, lastTick);
    }

    /** Called at the safe work boundary, not from combat or in the middle of a paid action. */
    private Task foodRecoveryTask(ClientPlayerEntity player, int tick) {
        Task work = active != null ? active : queue.peekFirst();
        if (changingPlan || !foodRecovery.meal.available() || !safeForFood(player, tick)
                || route.isMidBridge() || passageCommitted() || crossing.active() || course.swimming()) return null;
        Task next = queue.peekFirst();
        if (active == null && next != null) {
            var it = queue.iterator();
            it.next();
            next = it.hasNext() ? it.next() : null;
        }
        if (work != null && work.kind() == TaskKind.CRAFT
                && "local".equals(work.source()) && "stone_pickaxe".equals(work.target())) return null;
        if (GuiHands.countEdibleFood(player, false) > 0 || FoodRecovery.preparing(work, queue)
                || !foodRecovery.mayInterrupt(work, next, !exploreClimbingOut && !caveJourney.active())) return null;
        return prepareMeal(player, tick);
    }

    private boolean foodInSight(ClientPlayerEntity player, int tick) {
        if (hunt.committed(tick)) return true;
        BlockPos feet = player.getBlockPos();
        BlockPos plant = perception.nearestObserved(perception.observedForage(), feet, Motor.REACH + 1, blacklistedTargets);
        if (plant != null && reachableForage(player, plant)) return true;
        for (LivingEntity animal : perception.visibleLiving()) {
            if (animal.squaredDistanceTo(player) > 12 * 12) break;
            boolean fish = FoodRecovery.fishing(Registries.ENTITY_TYPE.getId(animal.getType()).getPath());
            if ((fish || Perception.isFoodAnimal(animal)) && affordableQuarry(player, animal, fish,
                    HuntPursuit.Mode.PASS_BY, tick)) return true;
        }
        for (ItemEntity item : perception.visibleDrops()) {
            if (!ignoredDrops.contains(item.getId()) && edibleDrop(player, item) && dryMiningRim(item.getBlockPos())) return true;
        }
        return false;
    }

    /** One cook from a held raw serving, held fuel and an existing stove.
     * Mining, crafting a stove, foraging or a second load need their own order. */
    private Task prepareMeal(ClientPlayerEntity player, int tick) {
        if (changingPlan || !foodRecovery.meal.available() || !foodRecovery.canPrepare(tick)
                || !player.isOnGround() || player.isTouchingWater() || !dryMiningRim(player.getBlockPos())
                || spareMeat(player) == null || GuiHands.singleLoadFuel(player.getInventory(),
                    this::spareStock, client.world.getFuelRegistry()::getFuelTicks) <= 0) return null;
        foodRecovery.meal.start();
        return foodRecovery.commit(localTask(TaskKind.SMELT, "raw_meat", countCookedMeat(player) + 1, null), tick);
    }

    private void observeFoodGathering(ClientPlayerEntity player) {
        if (foodRecovery.observe(active, GuiHands.countEdibleFood(player, false), countRawMeat(player),
                player.getHungerManager().getFoodLevel())) hunt.forgetQuarry();
    }

    private int ascentCost(ClientPlayerEntity player, ClientWorld world) {
        return WaterSearch.ascentCost(player.getBlockY(),
            world.getLightLevel(net.minecraft.world.LightType.SKY, player.getBlockPos()), hasAnyPickaxe(player));
    }

    private void tickGatherFood(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (active.kind() == TaskKind.HUNT_ENTITY) observeFoodGathering(player);
        int raw = foodRecovery.raw();
        int ready = foodRecovery.ready();
        int hunger = player.getHungerManager().getFoodLevel();
        boolean urgent = ready == 0 && FoodRecovery.needed(player.getHealth(), hunger);
        boolean stocked = foodRecovery.stocked(active);
        if (!FoodRecovery.canHunt(active, changingPlan)) {
            hunt.release();
            finishActive("partial", "foraging permission ended", currentTick);
            return;
        }
        boolean underground = isUndergroundOrRoofed(player, world);
        boolean critical = foodRecovery.criticalClimb(active, queue.peekFirst(), player.getHealth(), hunger, underground);
        boolean spent = !net.minecraft.world.World.OVERWORLD.equals(world.getRegistryKey())
            || (critical ? !foodRecovery.ascent.observe(active, currentTick, activeTicks, player.getBlockY(), player.isOnGround())
                : foodRecovery.searchSpent(effectiveActiveTicks(activeTicks, climbTicksSpent), player.getPos(), underground, queue));
        int cost = underground ? ascentCost(player, world) : 0;
        boolean safe = safeForFood(player, currentTick);
        if (safe && raw > 0 && (urgent || stocked || !hunt.committed(currentTick)
                && (ready == 0 && hunger < 17 || spent || FoodRecovery.deferSearch(ready + raw, hunger, cost, foodInSight(player, currentTick))))) {
            Task next = queue.peekFirst();
            Item meat = FoodRecovery.cooking(next) ? resolveSmeltInput(next.target(), player) : null;
            boolean queued = FoodRecovery.cooking(next) ? meat != null && GuiHands.countItem(player, meat) > 0
                : FoodRecovery.preparing(next, queue)
                    || next != null && next.kind() == TaskKind.USE_ITEM && FoodRecovery.alternative(next, null);
            Task prep = queued || !urgent ? null : prepareMeal(player, currentTick);
            if (queued || prep != null) {
                if (prep != null) queue.addFirst(prep);
                hunt.release();
                finishActive(stocked ? "completed" : "partial", "preparing the catch before hunting further", currentTick);
                return;
            }
        }
        if (stocked) {
            hunt.release();
            finishActive("completed", "gathered food", currentTick);
            return;
        }

        if (!safe) {
            hunt.release();
            finishActive("partial", "unsafe to forage; leaving the area to survival reflexes", currentTick);
            return;
        }
        boolean lead = tryFloatingMeal(player, currentTick) || gatherFoodDrop(player, currentTick)
            || hunt.tracking() && pursueFood(player, world, currentTick, null)
            || harvestForage(player, world, currentTick, true)
            || pursueFood(player, world, currentTick, null)
            || harvestForage(player, world, currentTick, false);
        if (FoodRecovery.deferSearch(ready, hunger, cost, lead)) {
            finishActive("partial", "no local food lead; keeping " + ready + " ready meals rather than making a detour", currentTick);
            return;
        }
        if (lead) return;
        if (spent) {
            finishActive("partial", (underground ? "still underground while looking for food" : "no further safe food lead")
                + "; stocked " + (ready + raw) + " of " + active.count(), currentTick);
            return;
        }
        if (underground) climbToSurface(player, world, currentTick, "climbing to surface to find food", critical);
        else exploreForResources(player, world, currentTick, "looking for food");
    }

    /**
     * Generalized opportunistic nearby resource pickup (NOT hardcoded to food alone!):
     * While safely traversing or gathering, grabs arm's-reach high-value opportunities encountered along the way:
     *  1) Unopened loot chests / barrels (ruined portals, villages, dungeons, mineshafts)
     *  2) Exposed valuable ores directly within reach when carrying a suitable pickaxe (diamond, gold, iron, coal)
     *  3) Still water within reach when carrying an empty bucket (and 0 water buckets)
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
        if (player.isTouchingWater() || player.isInLava() || client.currentScreen != null) {
            hunt.release();
            return false;
        }
        if (!perception.visibleHostiles().isEmpty()) return false;
        boolean healthyForNonFood = player.getHealth() >= 13.0f;

        BlockPos feet = player.getBlockPos();

        // 1. Unopened chest/barrel directly within reach (<= 4.5m): open & loot free gear/resources!
        BlockPos nearChest = healthyForNonFood
            ? perception.nearestObserved(perception.observedContainers(), feet, 4.5, containers.visited())
            : null;
        if (nearChest != null && !changingPlan && !blacklistedTargets.contains(nearChest)
                && player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(nearChest)) <= Motor.REACH_SQ
                && ChestVisit.passBy(nearChest, world.getBlockState(nearChest), queue, camp::owns)
                && motor.findAimPoint(nearChest) != null) {
            motor.lookAtPoint(Vec3d.ofCenter(nearChest), Motor.LookMode.FINE);
            BlockState offer = world.getBlockState(nearChest);
            if (motor.interactBlock(nearChest)) {
                chestVisit = new ChestVisit(active, nearChest, offer, currentTick);
                if (tracer != null) tracer.event("opportunistic_resource", "kind", "container", "pos", nearChest.toShortString());
            }
            statusText = "opening nearby loot container";
            return true;
        }

        // Never interrupt an active cut or its pickup cycle to start an unrelated deposit.
        if (healthyForNonFood && !FoodRecovery.needed(player.getHealth(), player.getHungerManager().getFoodLevel())
                && k != TaskKind.GATHER_WOOD && k != TaskKind.MINE_STONE
                && (descent == null || !descent.isActivelyDescending()) && InventoryTriage.freeSlots(player) >= 2
                && player.isOnGround() && !motor.isMining()) {
            BlockPos ore = findArmReachOpportunisticOre(player, world, bestPickaxeTier(player));
            if (ore != null && !miningFace.paidFace(miningKind(world.getBlockState(ore)), ore)) {
                if (tracer != null) tracer.event("opportunistic_resource", "kind", "ore",
                    "block", Registries.BLOCK.getId(world.getBlockState(ore).getBlock()).getPath(),
                    "pos", ore.toShortString());
                workMineFace(player, world, ore, "mining nearby exposed ore");
                return true;
            }
        }

        if (waterSearch.scoopTarget() == null && tryPassByWater(player, world, currentTick)) return true;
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
        return pickTier >= 1 && needsCoal(player)
            ? reachableOre(player, world, MiningFace.Kind.COAL, false, null) : null;
    }

    // Recheck the bank and the player at the handoff, not when a delayed
    // order arrives during cooking, retreat or an already committed cut.
    private boolean tryTravelScoop(ClientPlayerEntity player, ClientWorld world, int tick) {
        Task refill = waterSearch.stop.due(queue, active, player.getBlockY());
        if (refill != null && !changingPlan && !autoTorchSessionActive && !mustFinishAction(tick)
                && (escapeHeading == null || tick - escapedAt >= 300) && passByBuckets(player, tick) > 0
                && waterSearch.canStop(perception, player.getBlockPos(), refill.pos(), tick)) {
            waterSearch.stop.promote(queue, active);
            if (active != null) finishActive("replaced", "pausing descent for nearby water", tick);
            // Normal dispatch still gives survival and workstation recovery first refusal.
            return false;
        }
        return passage.target() != null && terrainTask() && active.kind() != TaskKind.FILL_WATER
            && !passageCommitted() && tryPassByWater(player, world, tick);
    }

    private int passByBuckets(ClientPlayerEntity player, int tick) {
        if (waterFillCooldownTicks > 0 || pouredWater != null || portal != null && portal.reservesBucket(player.getBlockPos())
                || perception.observedWater().isEmpty()
                || !player.isOnGround() || player.isTouchingWater() || player.isInLava() || player.isOnFire()
                || player.getHealth() < 13 || player.getHungerManager().getFoodLevel() <= 10
                || client.currentScreen != null || gui.isBusy() || player.isUsingItem() || motor.isMining()
                || route.isMidPillar() || route.isMidBridge() || descent.isActivelyDescending() || hunt.tracking()
                || player.hasVehicle() || crossing.active() || shoreExit.active() || course.swimming()
                || escapeHeading != null && tick - escapedAt < 100 || reflexes.inShelter()
                || packing != null || committedOreWork() || foodRecoveryCommitted()
                || miningFace.awaitingDrop(tick) || miningFace.working(tick)
                || !perception.visibleHostiles().isEmpty() || perception.hasIncomingArrow()
                || tick - perception.lastAttackTick() < 40 || reflexes.flood.near(player.getBlockPos())) return 0;
        if (active != null && active.kind() == TaskKind.GATHER_FOOD && (!perception.visibleFoodAnimals().isEmpty()
                || perception.nearestObserved(perception.observedBerries(), player.getBlockPos(), 20, blacklistedTargets) != null)) return 0;
        int buckets = GuiHands.countItem(player, Items.BUCKET);
        if (buckets == 0 || GuiHands.countItem(player, Items.WATER_BUCKET) > 0
                || buckets > 1 && InventoryTriage.freeSlots(player) == 0 || WaterSearch.reserved(queue)
                || !perception.occludedHostiles().isEmpty()) return 0;
        BlockPos feet = player.getBlockPos();
        if (perception.isNearKnownLava(feet.getX(), feet.getY(), feet.getZ())
                || Pathfinder.isAdjacentToOpenLavaDrop(perception, feet.getX(), feet.getY(), feet.getZ())) return 0;
        return buckets;
    }

    private boolean tryPassByWater(ClientPlayerEntity player, ClientWorld world, int tick) {
        int buckets = passByBuckets(player, tick);
        if (buckets == 0) return false;
        BlockPos feet = player.getBlockPos();
        var water = findArmReachStillWater(player, world, tick);
        if (water == null) {
            if (active.kind() != TaskKind.EXPLORE || route.hasPlan() || passage.target() != null
                    || ledgeExit != null || Pathfinder.besideCliff(perception, feet)) return false;
            BlockPos step = waterSearch.nearbyStep(perception, feet, tick);
            if (step == null || behindRetreat(feet, step)
                    || !Pathfinder.dry(world.getBlockState(step)) || !Pathfinder.dry(world.getBlockState(step.up()))
                    || !Perception.isSolidSupport(world.getBlockState(step.down()))) return false;
            motor.moveToward(Vec3d.ofBottomCenter(step), false, false, false, true);
            statusText = "stepping to nearby water";
            return true;
        }
        scoopWater(water, buckets, tick, false);
        return true;
    }

    private void scoopWater(WaterSearch.Contact contact, int buckets, int tick, boolean explicit) {
        BlockPos water = contact.cell();
        if (Pathfinder.besideCliff(perception, client.player.getBlockPos())) motor.requestSneak();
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
        return waterSearch.reachable(perception, eye, pouredWater, tick, pos -> waterContact(player, world, eye, pos));
    }

    private static WaterSearch.Contact waterContact(ClientPlayerEntity player, ClientWorld world, Vec3d eye, BlockPos pos) {
        return WaterSearch.contact(eye, pos, point -> sourceHit(player, world, eye, pos, Blocks.WATER, point));
    }

    private static boolean reachableSource(ClientPlayerEntity player, ClientWorld world, Vec3d eye, BlockPos pos, Block fluid) {
        return WaterSearch.contact(eye, pos, point -> sourceHit(player, world, eye, pos, fluid, point)) != null;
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

    // The automatic supply and light checks assume a daylight surface
    // above a dark tunnel. Neither inference applies in other dimensions.
    static boolean surfaceSupplies(RegistryKey<World> dimension) {
        return dimension == World.OVERWORLD;
    }

    static int taskLimit(Task task, boolean diagnostic) {
        // Long overland approaches are bounded separately by actual closing distance.
        if (EyeSearch.searching(task)) return 30000;
        int limit = maxTaskTicks(task.kind(), diagnostic);
        // A dry obsidian cut alone costs about 188 ticks with diamond.
        if (task.kind() == TaskKind.GATHER_BLOCK && task.target() != null
                && "obsidian".equals(VanillaRecipeCatalog.stripNamespace(task.target())))
            limit += 200 * Math.clamp(task.count(), 1, 64);
        return limit;
    }

    // The host can prepare the next order during a final approach. This
    // describes the current physical task, never the length of the game.
    boolean handoffDue() {
        return !changingPlan && handoffDue(active, effectiveActiveTicks(activeTicks, climbTicksSpent),
            perception.isDiagnosticRevealOres(), caveJourney.active());
    }

    static boolean handoffDue(Task work, int elapsed, boolean diagnostic, boolean caveTrip) {
        if (work == null || !"model".equals(work.source()) && !conditionalTravel(work)) return false;
        int limit = taskLimit(work, diagnostic);
        switch (work.kind()) {
            case EXPLORE -> { if (!caveTrip) limit = scoutLimit(work); }
            case EYE -> { if (!EyeSearch.searching(work)) return false; }
            case GATHER_WOOD, GATHER_FOOD, GATHER_FLINT, GATHER_BLOCK, MINE_STONE,
                 MINE_ORE, EXPLORE_CAVE, NAVIGATE, DIG_DOWN, FILL_WATER, HUNT_ENTITY, SEARCH_ROOMS -> { }
            default -> { return false; }
        }
        return limit > 240 && elapsed >= limit - 240;
    }

    private static int scoutLimit(Task task) {
        // Distance and patience are different units. Charge an ordinary
        // scout for a lack of new ground, never finish it on a timer.
        if (ResourceExpedition.surfaceScout(task)) return 480;
        if (ResourceExpedition.directed(task) || TaskPolicy.lavaSurvey(task)) return 1800;
        return task.count() > 0 ? Math.max(200, Math.min(90, task.count()) * 20) : 300;
    }

    static int maxTaskTicks(TaskKind kind, boolean diagnosticRevealOres) {
        if (kind == TaskKind.SEARCH_ROOMS) return 7200;
        if (kind == TaskKind.RECOVER_ITEMS) return DeathMemory.DESPAWN_TICKS;
        if (kind == TaskKind.EXPLORE_CAVE && !diagnosticRevealOres) return 10800;
        if (kind == TaskKind.MINE_ORE && !diagnosticRevealOres) return 9000;
        if (kind == TaskKind.MINE_ORE || kind == TaskKind.DIG_DOWN
                || kind == TaskKind.DESCEND_DROP || kind == TaskKind.EXPLORE_CAVE
                || kind == TaskKind.CAST_PORTAL) {
            return 6000;
        }
        return kind == TaskKind.MINE_STONE ? 3600 : 2400;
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

    private boolean canCraftStonePickaxeNow(ClientPlayerEntity player) {
        return canCraftStonePicksNow(player, 1);
    }

    private boolean canCraftStonePicksNow(ClientPlayerEntity player, int count) {
        if (changingPlan || isLocalTaskOnCooldown(TaskKind.CRAFT, "stone_pickaxe", lastTick)
                || !pickWorkspace.available(InventoryTriage.freeSlots(player))) return false;
        boolean near = findNearbyWorkstation(player, client.world, Blocks.CRAFTING_TABLE, 10.0) != null;
        return GuiHands.craftBlocker(player, GuiHands.RecipeId.STONE_PICKAXE, count, near) == null;
    }

    // A replacement may be needed before the queued batch. Do the already requested
    // work in one table session, but don't jump over a recipe that may need the stock.
    static Task replacementPick(ArrayDeque<Task> pending, int tick, int stone) {
        Task batch = CraftBatch.takePicks(pending, stone);
        if (batch != null) return batch;
        return singleReplacementPick(tick);
    }

    static Task singleReplacementPick(int tick) {
        return new Task("local-repick-" + tick, TaskKind.CRAFT, "stone_pickaxe", 1, null, true, "local");
    }

    private final WaypointTools travelPicks = new WaypointTools();

    // Recheck the belt on every new route cut. A long journey can outlive
    // several picks without ever passing through the ordinary mining task.
    private boolean stageTravelPick(BlockState face) {
        var player = client.player;
        if (active == null || changingPlan || player == null || !player.isOnGround()
                || player.isTouchingWater() || player.isUsingItem() || player.hurtTime > 0
                || motor.breakingProgress() > 0 || !inventorySettled() || route.isMidBridge()
                || route.overLanding(player.getBlockPos()) || descent.isActivelyDescending()
                || !safeForFood(player, lastTick)) return false;
        travelPicks.begin(active, false);
        Item pick = travelPicks.sparePick(player.getInventory(), face);
        if (pick == null) return false;
        return gui.startHotbarSwap(stack -> stack.isOf(pick),
            slot -> WaypointTools.canFree(slot, route.remainingPlacements()));
    }

    private boolean preparePassagePick(ClientPlayerEntity player, int currentTick) {
        if (activeTicks >= 20 && !fieldWork.limited(active) && !conditionalTravel(active)
                && route.hasPlan() && player.isOnGround() && !player.isTouchingWater() && !player.isOnFire()
                && !motor.isMining() && !player.isUsingItem() && !route.isMidPillar() && !route.isMidBridge()
                && !descent.isActivelyDescending() && !changingPlan && !reflexes.flood.near(player.getBlockPos())
                && player.getHealth() > 12 && player.getHungerManager().getFoodLevel() > 12
                && !perception.hasIncomingArrow() && perception.visibleHostiles().isEmpty()
                && PassageLighting.needsSpare(active, player.getBlockY(), player.getInventory(), queue, GuiHands.countStone(player))
                && PassageLighting.rockAhead(route.currentPlan(), player.getBlockPos(), perception::getObserved)
                && (GuiHands.countItem(player, Items.STICK) >= 4
                    || GuiHands.countPlanks(player) + GuiHands.countLogs(player) * 4 >= 4)
                && !perception.isNearKnownLava(player.getBlockX(), player.getBlockY(), player.getBlockZ())
                && canCraftStonePickaxeNow(player)) {
            queueStonePickAndResume(currentTick, GuiHands.countItem(player, Items.STONE_PICKAXE));
            return true;
        }
        return false;
    }

    private boolean ensureMiningPickaxeOrCraft(ClientPlayerEntity player, int currentTick) {
        int tier = bestPickaxeTier(player);
        if (tier >= 2 && preparePassagePick(player, currentTick)) return false;
        boolean canCraftStonePick = tier < 2 && canCraftStonePickaxeNow(player);
        if (tier < 1 || (tier < 2 && player.getBlockY() <= 48 && canCraftStonePick)) {
            if (canCraftStonePick) {
                queueStonePickAndResume(currentTick);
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

    private void tickStrongholdDescent(ClientPlayerEntity player, ClientWorld world, int tick) {
        BlockPos feet = perception.walkingFeet(player);
        var lead = eyes.descentLead();
        if (!StrongholdDescent.authorized(active, lead, feet, world.getRegistryKey() == World.OVERWORLD)) {
            finishActive("blocked", "need a direct descent near a witnessed Eye dive or measured bearing estimate", tick);
            return;
        }
        if (player.hasVehicle() || player.isTouchingWater() || player.isInLava() || player.isOnFire()) {
            finishActive("blocked", "need dry footing to follow the " + lead.label(), tick);
            return;
        }
        if (route.hasPlan() && !stronghold.owns(route.currentPlan())) route.clear();
        // Keep the landing, including a trailing foot still on the upper lip.
        // Never start the next cut on the strength of the old route.
        if (!player.isOnGround() || route.overLanding(feet)) {
            if (route.hasPlan() && stronghold.cleared(perception)) route.tick(tick, false);
            statusText = "settling on the next stair below the " + lead.label();
            return;
        }
        if (changingPlan || dispatchStopped) return;
        if (!dryMiningRim(feet) || !RoomTrail.floor(perception.remembered(feet.down()))) {
            finishActive("blocked", "unsafe landing at " + feet.toShortString() + " below " + lead.label(), tick);
            return;
        }
        var result = stronghold.landing(active, lead, feet, Direction.fromHorizontalDegrees(player.getYaw()),
            perception, tick, cut -> canMineNow(player) && safeMineSite(player, cut) && !portal.protects(cut)
                && hasPocketTool(player, perception.remembered(cut)) && !reflexes.flood.near(feet));
        if (result != null) {
            finishActive(result.outcome(), result.detail(), tick);
            return;
        }
        if (!ensureMiningPickaxeOrCraft(player, tick)) return;
        if (!route.hasPlan()) {
            if (replanCooldown > 0) return;
            var options = StrongholdDescent.STAIRS.withStairHint(route.stairHintDx(tick), route.stairHintDz(tick));
            var path = pathfinder.search(perception, player, feet, stronghold.goal(feet, perception), options);
            if (!path.isEmpty()) route.setPlan(stronghold.first(path));
        }
        statusText = stronghold.status();
        String reason = null;
        if (route.hasPlan()) {
            var check = stronghold.check(feet, player.getBoundingBox(), perception,
                p -> safeMineSite(player, p) && !portal.protects(p));
            switch (check.action()) {
                case CENTER -> {
                    // Keep the face in view and move the boots clear of the
                    // lower cut. The dry rim and ordinary movement guard apply.
                    motor.moveToward(Vec3d.ofBottomCenter(feet), false, false, true, false);
                    statusText = "stepping back from the next stair cut";
                    return;
                }
                case INSPECT -> {
                    var face = Vec3d.ofCenter(check.at());
                    motor.inspectFooting(face);
                    perception.inspectWaterline(face);
                    statusText = "checking the exposed stair face";
                    return;
                }
                case REPLAN -> reason = check.reason();
                case EXECUTE -> {
                    var progress = route.tick(tick, true);
                    if (progress == RouteExecutor.Status.RUNNING) return;
                    if (progress == RouteExecutor.Status.COMPLETE) {
                        route.clear();
                        return;
                    }
                    reason = progress == RouteExecutor.Status.INVALIDATED ? "stair failed live checks" : "stair approach stalled";
                }
            }
        }
        route.clear();
        replanCooldown = 1;
        var failure = stronghold.blocked(feet, reason);
        if (failure != null) finishActive(failure.outcome(), failure.detail(), tick);
    }

    private void tickDigDown(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        int targetY = active.pos() != null ? active.pos().getY() : active.count();
        if (tickCaveDescent(player, world, currentTick)) return;
        if (depthReached(player.getBlockY(), targetY, player.isOnGround() && dryPassage(player.getBlockPos()),
                player.isTouchingWater() || player.isInLava())) {
            finishActive("completed", "reached y=" + player.getBlockY(), currentTick);
            return;
        }
        if (player.getBlockY() <= targetY && !player.isTouchingWater()) {
            if (player.isOnGround()) finishActive("partial", "landed without a dry working ledge", currentTick);
            else statusText = "waiting for a landing below y=" + targetY;
            return;
        }
        if (!ensureMiningPickaxeOrCraft(player, currentTick)) {
            return;
        }
        if (activeTicks > 10 && !travelProgress.retracing(route.currentPlan())
                && tryStartCaveSafeDescent(player, world, targetY)) return;
        // A dig order is for a depth. Use safe natural drops and directional evidence
        // along the way, but never replace the order with a count of remembered air cells.
        if (caves != null && caves.mode() != CaveExplorer.Mode.DEEP_BRANCH_MINE) {
            caves.setMode(CaveExplorer.Mode.DEEP_BRANCH_MINE, currentTick);
            caveLightTarget = null;
        }
        tickDescentAndBranchMine(player, world, active.target(), targetY, currentTick);
    }

    static boolean depthReached(int y, int requested, boolean supported, boolean inFluid) {
        return y <= requested && supported && !inFluid;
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
            if (SafeDescent.alreadyDown(player.getBlockY(), desiredY, player.isOnGround() && !player.isInLava())) {
                finishActive("completed", "already on the lower shelf at y=" + player.getBlockY(), currentTick);
                return;
            }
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
    SurfaceCourse.Snapshot surfaceCourse() { return course.snapshot(crossing.active()); }
    boolean undergroundJourney() { return caveJourney.active(); }
    int tunnelCuts() { return caveJourney.blindCuts(); }
    ResourceExpedition.Snapshot resourceExpedition() {
        if (caveJourney.active()) return caveJourney.snapshot();
        return expedition.snapshot(resourceSearch(), course);
    }

    private boolean resourceSearch() {
        return !caveJourney.active() && ResourceExpedition.supports(active) && harvestPickup == null
            && activeTargetBlock == null && treeApproach.target == null
            && (escapeHeading == null || lastTick - escapedAt >= 300) && !hunt.committed(lastTick);
    }
    boolean circlingOnSurface(int tick) { return course.loopDetected(tick); }

    private void noteFailedBank(ClientPlayerEntity player, double failedBearingRadians, int tick, String reason) {
        course.failedBank(player.getPos(), failedBearingRadians, tick, reason);
        route.clear();
        sideStepUntil = overlandDetourUntil = replanCooldown = 0;
        if (tracer != null) tracer.event("crossing_failed", "reason", reason, "bank", player.getBlockPos().toShortString());
    }


    private void resetSurfaceWork() {
        flintClaim = null;
        lastGravelCut = -100;
        course.reset();
        seeks.reset();
        expedition = seeks.surface();
        expeditionDimension = null;
        passage.reset();
        passagePlan = null;
        rimProbe = null;
        nextPassageTick = nextBlockSwap = 0;
        foodRecovery.reset();
        shoreExit = new ShoreExit();
        crossing = new BoatCrossing();
        sailing = null;
        boatReturn.reset();
        crossingRequest = null;
        survey = new SurfaceSurvey();
        hunt = new HuntPursuit();
        shelfSearch.clear();
        pursuitRoute = ledgeExit = ledgeCut = null;
        outdatedDrop = null;
        ledgeLastPos = exploreLastPos = null;
        blockedLedgeFloor = null;
        blockedLedgeUntil = 0;
        ledgeSearchTicks = ledgeStuckTicks = ledgeRetryTick = 0;
        exploreFlipCount = exploreClimbTicks = exploreStuckTicks = 0;
        exploreClimbingOut = overlandWaypoint = false;
        overlandDetourUntil = surveyRecenterTick = 0;
        sideStepUntil = 0;
    }

    private boolean hasNearbyLavaSources(ClientPlayerEntity player, int minimum) {
        return perception.observedLava().size() >= minimum
            && LavaSearch.bestClusterSize(perception, player.getBlockPos(), 40) >= minimum;
    }

    private BlockPos surfaceWaypoint() {
        if (!overlandWaypoint || active == null) return null;
        if (active.kind() != TaskKind.EYE) return active.pos();
        var leg = eyes.leg();
        return leg == null ? null : BlockPos.ofFloored(leg.x(), client.player.getY(), leg.z());
    }

    private double surfaceBearing(ClientPlayerEntity player) {
        BlockPos at = surfaceWaypoint();
        if (at != null) {
            return Math.atan2(at.getZ() + .5 - player.getZ(), at.getX() + .5 - player.getX());
        }
        if (survey.pending() && survey.hasBearing()) return survey.bearing();
        if (resourceSearch() && expedition.hasBearing()) return expedition.bearing();
        return surfaceMacroHeadingSet ? surfaceMacroHeadingRad : exploreHeadingRad;
    }

    void requestSurfaceSurvey(Task task, Vec3d from) {
        if (seeks.startLava(task)) survey = new SurfaceSurvey();
        boolean resuming = !survey.pending();
        boolean redirected = survey.request(task.count(), from, task.pos());
        if (redirected) {
            shoreExit.cancelSurvey();
            if (!resuming) perception.surfaceLava().redirect(BlockPos.ofFloored(from), survey.bearing());
        }
        if (!survey.hasBearing() || !resuming && !redirected) return;
        course.orient(survey.bearing());
        surfaceMacroHeadingRad = survey.bearing();
        surfaceMacroHeadingSet = true;
        exploreHeadingRad = course.bearingOr(surfaceMacroHeadingRad);
    }

    // Called after movement arbitration, including early-return passage and crossing ticks.
    private void observeSurfaceSurvey(ClientPlayerEntity player, int tick) {
        boolean busy = gui.isBusy() || client.currentScreen != null || player.isSleeping()
            || packing != null || descent.isActivelyDescending();
        if (!busy && resourceSearch() && !player.isInLava() && !committedOreWork()
                && (crossing.active() || course.swimming() || shoreExit.active() || passage.target() != null
                    || !player.hasVehicle() && !isUndergroundOrRoofed(player, client.world))) {
            expedition.observe(player.getPos(), client.world.getBiome(player.getBlockPos()).getKey()
                .map(k -> k.getValue().getPath()).orElse("unknown"), tick);
        } else {
            expedition.pause();
        }
        if (busy || !TaskPolicy.lavaSurvey(active) || !survey.pending()) return;
        boolean dry = !player.isTouchingWater() && !player.isInLava() && !player.hasVehicle()
            && (route.isMidPillar() && passage.target() != null || !isUndergroundOrRoofed(player, client.world));
        recordSurveyStep(player.getPos(), tick, dry, surfaceBearing(player));
    }

    void recordSurveyStep(Vec3d pos, int tick, boolean dry, double bearing) {
        // Forced travel after a retreat is not a survey step. A gap in
        // observations reconciles backtracking on the next dry stride.
        if (leavingPursuit(tick)) return;
        survey.observe(pos, tick, dry, bearing);
    }

    private Task admitSurfaceTask(Task task, ClientPlayerEntity player, ClientWorld world, int tick) {
        overlandWaypoint = false;
        overlandDetourUntil = 0;
        sideStepUntil = 0;
        if (task == null) return null;
        if (!surfaceMacroHeadingSet && !ResourceExpedition.supports(task)) exploreHeadingRad = Math.toRadians(player.getYaw() + 90);
        Identifier dimension = world.getRegistryKey().getValue();
        if (!dimension.equals(expeditionDimension)) {
            seeks.reset();
            course.reset();
            passage.reset();
            survey = new SurfaceSurvey();
            expeditionDimension = dimension;
        }
        boolean underground = isUndergroundOrRoofed(player, world);
        boolean changed = seeks.admit(task, player.getPos(), underground && !belowSurfaceRim(player),
            world.getRegistryKey() == World.NETHER);
        expedition = seeks.surface();
        boolean caveLeg = caveJourney.active();
        overlandWaypoint = (task.kind() == TaskKind.NAVIGATE || waterSearch.overland(task))
            && SurfaceSurvey.overland(player.getBlockPos(), task.pos()) && !underground;
        boolean fresh = !caveLeg && terrainTask() && course.beginLeg(task, player.getPos(), tick);
        if (fresh) {
            shoreExit.cancelSurvey();
            exploreAnchorTicks = exploreStuckTicks = exploreFlipCount = headingBadFlipStreak = 0;
            exploreProgressAnchor = exploreLastPos = player.getPos();
            pitAnchorPos = null;
            surfaceMacroHeadingSet = false;
            exploreHeadingRad = Math.toRadians(player.getYaw() + 90);
        }
        if (changed) shoreExit.cancelSurvey();
        if ((changed || fresh) && resourceSearch() && expedition.hasBearing()) {
            course.orient(expedition.bearing());
            exploreHeadingRad = course.bearingOr(expedition.bearing());
        }
        exploreClimbingOut = false;
        if (task.kind() == TaskKind.HUNT_ENTITY) {
            hunt.beginOrder();
            String target = task.target() == null ? "" : VanillaRecipeCatalog.stripNamespace(task.target().trim().toLowerCase());
            Item meat = huntMeat(target);
            huntLootAtStart = meat == null ? 0 : GuiHands.countItem(player, meat);
        }
        if (TaskPolicy.lavaSurvey(task)) {
            requestSurfaceSurvey(task, player.getPos());
        } else if (overlandWaypoint) {
            double direct = Math.atan2(task.pos().getZ() + .5 - player.getZ(), task.pos().getX() + .5 - player.getX());
            course.orient(direct);
            exploreHeadingRad = surfaceMacroHeadingRad = direct;
            surfaceMacroHeadingSet = true;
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

    boolean finishSurveyDistance(int tick) {
        if (!TaskPolicy.lavaSurvey(active) || !survey.reached()) return false;
        finishActive("completed", "reached requested survey distance: " + survey.snapshot().netBlocks() + " net blocks", tick);
        return true;
    }

    // A landmark can end a search for that landmark. The same sighting
    // cannot satisfy a separate expedition, even if it is still in view.
    boolean finishSurfaceSurvey(int tick, boolean landed, java.util.function.BooleanSupplier castableBank) {
        if (ResourceExpedition.measured(active)) {
            if (!expedition.reached() || !landed || route.isMidBridge() || route.isMidPillar() || passageCommitted())
                return false;
            String subject = ResourceExpedition.directed(active) ? active.target().substring(5) : active.target();
            finishActive("completed", "requested distance reached: " + expedition.creditedBlocks()
                + " net blocks; check observations for " + subject, tick);
            return true;
        }
        if (TaskPolicy.lavaSurvey(active)) {
            if (!castableBank.getAsBoolean()) return finishSurveyDistance(tick);
            survey.poolFound(true);
            finishActive("completed", "found a castable lava pool during the overland survey", tick);
            return true;
        }
        if (FieldWork.observation(active) && "surface".equals(active.target()) && !survey.pending()
                && !(resourceSearch() && expedition.needsWood()) && castableBank.getAsBoolean()) {
            endObservation(tick);
            return true;
        }
        return false;
    }

    private boolean tickSurfaceTravel(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (descent != null && descent.isActivelyDescending()) return false;
        if (active == outdatedDrop) {
            outdatedDrop = null;
            finishActive("partial", "old overlook no longer applies after pursuing food", tick);
            return true;
        }
        if (active.kind() == TaskKind.FILL_WATER) return false; // only the bucket receipt can finish a refill
        if (!overlandWaypoint && active.kind() != TaskKind.EXPLORE) return false;
        if (TaskPolicy.lavaSurvey(active)) {
            boolean underground = isUndergroundOrRoofed(player, world);
            boolean land = !underground && !player.isTouchingWater() && !player.isInLava() && !player.hasVehicle();
            if (land && !survey.hasBearing()) {
                double preferred = surfaceMacroHeadingSet ? surfaceMacroHeadingRad : Math.toRadians(player.getYaw() + 90);
                double step = pickBestDryHeading(player, world, preferred, false, false);
                boolean committed = course.committed() || course.selecting() || escapeHeading != null && tick - escapedAt < 100
                    || caves.lava.bearing(perception, player.getBlockPos(), tick) != null || hasNearbyLavaSources(player, 1);
                exploreHeadingRad = survey.opening(perception, player.getBlockPos(), step, committed);
                if (step != exploreHeadingRad) course.orient(exploreHeadingRad);
                surfaceMacroHeadingRad = exploreHeadingRad;
                surfaceMacroHeadingSet = true;
            }
            if (land && caves != null) caves.resumeSurfaceScout(tick);
            if (finishSurfaceSurvey(tick, land, () -> perception.observedLava().size() >= MIN_PORTAL_LAVA_SOURCES
                    && portal != null && tick >= portalRetryAfterTick && portal.hasObservedLavaPoolSite(player, world))) return true;
            if (inspectCoveredBank(player, world, tick)) return true;
            if (surveyLavaRim(player, tick, underground)) return true;
            if (inspectSurfaceLava(player, tick, land)) return true;
        }
        if (!overlandWaypoint) {
            if (!ResourceExpedition.supports(active) && course.takeImpasse()) {
                // This pocket has no good dry detour, not the whole survey. Resume the
                // requested axis, leaving the failed banks and the land trail intact.
                survey.obstruction(exploreHeadingRad, true);
                exploreHeadingRad = surfaceBearing(player);
                exploreAnchorTicks = headingBadFlipStreak = 0;
            }
            return false;
        }
        BlockPos dest = active.pos();
        double range = active.count() > 0 ? Math.max(1.5, active.count()) : 2.5;
        if (atWaypoint(player, dest, range)) {
            finishActive("completed", "arrived at surface destination", tick);
            return true;
        }
        boolean distant = Math.hypot(dest.getX() - player.getX(), dest.getZ() - player.getZ()) > range + 8;
        if (!distant && !player.isTouchingWater()) {
            tickNavigate(player, world, tick);
            return true;
        }
        if (recoverWaypoint(player, range, tick, false)) return true;
        return walkOverland(player, world, tick, dest, range);
    }

    private void tickEye(ClientPlayerEntity player, ClientWorld world, int tick) {
        var before = eyes.leg();
        Vec3d priorDrop = eyes.pickup(tick);
        var priorStance = eyes.stance();
        boolean landed = player.isOnGround() && !player.isTouchingWater() && !player.hasVehicle()
            && !route.isMidPillar() && !route.isMidBridge() && !passageCommitted();
        boolean retiring = changingPlan || dispatchStopped;
        String result = eyes.tick(active, player, world, tick, retiring, landed);
        statusText = eyes.status();
        if (result != null) {
            finishActive(result, statusText, tick);
            return;
        }
        if (retiring) return;
        var leg = eyes.leg();
        Vec3d drop = eyes.pickup(tick);
        if (leg != before || !Objects.equals(priorStance, eyes.stance()) || (priorDrop == null) != (drop == null)
                || drop != null && priorDrop != null && drop.subtract(priorDrop).horizontalLengthSquared() > 1) {
            route.clear();
            replanCooldown = overlandDetourUntil = 0;
            overlandWaypoint = leg != null;
            if (overlandWaypoint) {
                course.beginLeg(active, player.getPos(), tick);
                exploreHeadingRad = surfaceBearing(player);
                course.orient(exploreHeadingRad);
            }
        }
        if (leg != null) {
            BlockPos destination = surfaceWaypoint();
            if (behindRetreat(player.getBlockPos(), destination)) {
                finishActive("partial", "Eye bearing leads back toward pursuers", tick);
                return;
            }
            if (!trySurfaceChannel(player, world, tick))
                walkOverland(player, world, tick, destination, leg.radius());
            return;
        }
        if (eyes.stance() != null) {
            BlockPos stand = eyes.stance();
            if (behindRetreat(player.getBlockPos(), stand)
                    || perception.isNearKnownLava(stand.getX(), stand.getY(), stand.getZ())
                    || navigateToward(player, Pathfinder.Goal.near(stand, .5), HarvestPickup.WALK, tick)
                        == RouteExecutor.Status.STUCK) {
                route.clear();
                eyes.rejectStance();
            }
            return;
        }
        // Keep the flight in view on a walking approach. A visible falling
        // stack changes the target to contact, with no mining or building.
        Vec3d target = drop != null ? drop : eyes.approach(tick);
        if (target == null || !safeForFood(player, tick)) return;
        BlockPos at = BlockPos.ofFloored(target);
        if (behindRetreat(player.getBlockPos(), at) || perception.isNearKnownLava(at.getX(), at.getY(), at.getZ())) return;
        if (drop != null && dryApproach(player.getBlockPos(), at) && !player.horizontalCollision) {
            route.clear();
            if (drop.subtract(player.getPos()).horizontalLengthSquared() > .25)
                motor.moveToward(drop, false, false, false, false);
            return;
        }
        var goal = EyeFlight.contact(player.getBlockPos(), at, drop != null);
        var walk = player.getHealth() > 10
            ? new Pathfinder.Options(false, true, false, false, false, true, 2, 0) : HarvestPickup.WALK;
        if (navigateToward(player, goal, walk, tick) != RouteExecutor.Status.RUNNING) route.clear();
    }

    private boolean walkOverland(ClientPlayerEntity player, ClientWorld world, int tick, BlockPos dest, double range) {
        double direct = surfaceBearing(player);
        course.orient(direct);
        if (tick < overlandDetourUntil || player.isTouchingWater() || ledgeExit != null
                || atLedge(player)) {
            exploreForResources(player, world, tick, "skirting terrain toward surface waypoint");
            return true;
        }
        if (boatJourney(active, overlandWaypoint) && !route.hasPlan()
                && tryBoatCrossing(player, world, tick, direct)) return true;
        Pathfinder.Goal waypoint = Pathfinder.Goal.nearXZ(dest.getX(), dest.getZ(), range);
        // A partial approach cannot spend blocks. The crossing planner
        // below handles a funded bridge to observed land if needed.
        RouteExecutor.Status st = navigateToward(player, waypoint, Pathfinder.Options.travel(0, player.getHealth() > 10), tick);
        statusText = "walking overland to " + dest.toShortString();
        if (st == RouteExecutor.Status.STUCK || st == RouteExecutor.Status.COMPLETE) {
            route.clear();
            if (st == RouteExecutor.Status.COMPLETE) return true;
            if (tryTerrainPassage(player, world, null, tick)) return true;
            exploreHeadingRad = pickBestDryHeading(player, world, direct, true, true);
            overlandDetourUntil = tick + 35;
        }
        return true;
    }

    private boolean inspectSurfaceLava(ClientPlayerEntity player, int tick, boolean land) {
        SurfaceLava look = perception.surfaceLava();
        BlockPos feet = player.getBlockPos();
        boolean own = look.plan() != null && route.currentPlan() == look.plan();
        if (passage.target() != null || route.isMidPillar() || route.isMidBridge()
                || ledgeExit != null || player.hasVehicle() || crossing.active() || shoreExit.active()
                || player.isTouchingWater() || player.isInLava() || player.getHealth() <= 10
                || !perception.visibleHostiles().isEmpty() || perception.hasIncomingArrow()
                || motor.isMining() || player.isUsingItem() || reflexes.flood.near(feet)
                || escapeHeading != null && tick - escapedAt < 100
                || !look.begin(active, feet, tick, land && player.isOnGround())
                || behindRetreat(feet, look.focus()) || !look.charge(player.isOnGround())) {
            if (own) {
                route.clear();
                look.displaced();
            }
            return false;
        }
        if (own && player.isOnGround() && !look.onLeg(feet)) {
            route.clear();
            own = false;
        }
        if (!own && look.plan() != null) look.displaced();
        if (!own && !player.isOnGround()) return false;
        Vec3d focus = Vec3d.ofCenter(look.focus());
        if (look.look(player.getRotationVec(1).dotProduct(focus.subtract(player.getEyePos()).normalize()) > .84)) {
            route.clear();
            motor.lookAtPoint(focus, Motor.LookMode.SCAN);
            perception.inspectSurfaceLava(look.focus(), look.phase());
            statusText = "rechecking a distant lava sighting";
            return true;
        }
        if (!look.advance(perception, feet, p -> !behindRetreat(feet, p))) return false;
        if (!own) route.setPlan(look.plan());
        statusText = look.returning() ? "returning from the lava overlook" : "approaching a distant lava sighting";
        var result = SurfaceLava.safe(perception, look.plan()) ? route.tick(tick, false) : RouteExecutor.Status.INVALIDATED;
        if (result != RouteExecutor.Status.RUNNING) route.clear();
        look.settled(feet, result);
        return true;
    }

    private boolean inspectCoveredBank(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (caves == null || world.getRegistryKey() != World.OVERWORLD || changingPlan
                || !canMineNow(player) || player.isOnFire() || player.isUsingItem() || player.hasVehicle()
                || route.isMidBridge() || route.isMidPillar() || committedOreWork()
                || player.getHealth() <= 10 || perception.hasIncomingArrow()
                || !perception.activeThreats(player).isEmpty() || reflexes.flood.near(player.getBlockPos())) return false;
        var window = caves.lava.window;
        var view = window.next(perception, player.getBlockPos(), tick,
            v -> v.equipped(perception, player.getInventory()));
        if (view == null) return false;
        var live = LavaBreach.sight(client, perception);
        var cut = view.cut(perception::getObserved);
        if (!view.safe(live) || cut != null && (!hasPocketTool(player, perception.getObserved(cut))
                || portal.protects(cut) || camp.owns(cut) || !canAimAt(player, cut))) {
            window.reject();
            return false;
        }
        route.clear();
        branchWaypoint = null;
        if (window.checkBehind(cut)) {
            var beyond = Vec3d.ofCenter(view.head()).add(Vec3d.of(view.source().up().subtract(view.feet())));
            motor.lookAtPoint(beyond, Motor.LookMode.NORMAL);
            perception.inspectChannelPoint(beyond);
            statusText = "checking behind the bank wall";
            return true;
        }
        if (cut == null) {
            var look = Vec3d.ofCenter(view.source()).add(0, .35, 0);
            motor.lookAtPoint(look, Motor.LookMode.SCAN);
            if (player.getRotationVec(1).dotProduct(look.subtract(player.getEyePos()).normalize()) >= .88) {
                perception.inspectLavaRim(view.source(), window.phase());
                window.looked();
            }
            statusText = "looking through the opening above lava";
            return true;
        }
        statusText = "uncovering the edge of a lava bank";
        Task owner = active;
        motor.minePassage(cut, () -> client.world == world && client.player == player && active == owner
            && !changingPlan && !fieldWork.beyondReach(owner, player.getBlockPos(), lastTick)
            && window.owns(view) && canMineNow(player) && player.getBlockPos().equals(view.feet())
            && view.safe(LavaBreach.sight(client, perception)) && cut.equals(view.cut(live))
            && !portal.protects(cut) && !camp.owns(cut) && !reflexes.flood.near(view.feet())
            && (!world.getBlockState(cut).isToolRequired() || player.getMainHandStack().isSuitableFor(world.getBlockState(cut))));
        return true;
    }

    private boolean surveyLavaRim(ClientPlayerEntity player, int tick, boolean underground) {
        if (caves == null || player.isTouchingWater() || player.isInLava() || descentLateralTicks > 0) return false;
        BlockPos feet = player.getBlockPos();
        LavaSearch search = caves.lava;
        var old = search.active();
        if (old == null && !player.isOnGround()) return false;
        var lead = search.next(perception, feet, perception.recentLavaSound(feet, tick), tick, underground);
        if (lead != old) {
            if (lead != null) {
                if (tracer != null) tracer.event("lava_view", "from", feet.toShortString(),
                    "stand", lead.stand().toShortString(), "focus", lead.focus().toShortString(), "reason", search.summary());
                caves.abandonProbeLeg();
                caves.setActiveFrontier(null);
                caveLightTarget = null;
            }
            route.clear();
            branchWaypoint = null;
        }
        if (lead == null) return false;
        if (search.inspect(perception, feet, player.isOnGround(), player.getEyePos(), player.getRotationVec(1))) {
            route.clear();
            motor.lookAtPoint(Vec3d.ofCenter(lead.focus()), Motor.LookMode.SCAN);
            statusText = lead.audio() ? "checking the passage toward lava sounds"
                : lead.approach() ? "checking the ground toward the bank" : "inspecting the upper lava rim";
            return true;
        }
        statusText = lead.audio() ? "following lava sounds" : "approaching a dry flank above lava";
        var plan = route.currentPlan();
        if (!route.hasPlan() || !lead.stand().equals(plan.bestNode())) {
            plan = search.takeWalk(feet);
            if (plan == null) plan = pathfinder.search(perception, player, feet,
                Pathfinder.Goal.near(lead.stand(), 0), search.options(underground));
            if (!plan.isEmpty() && plan.complete()) route.setPlan(plan);
        }
        if (plan.isEmpty() || !search.admit(perception, plan, tick, PortalSurvey.Stock.carried(player).pickUses())) {
            search.retire();
            route.clear();
            statusText = search.summary();
            return true;
        }
        // A short backstep after opening the lip is still part of the
        // inspection. Don't look up to the horizon for half a stride.
        Vec3d view = !lead.audio() && feet.getSquaredDistance(lead.stand()) <= 4
            && feet.getSquaredDistance(lead.focus()) <= 16 ? Vec3d.ofCenter(lead.focus()) : null;
        var result = route.tick(tick, true, null, view);
        if (result == RouteExecutor.Status.INVALIDATED || result == RouteExecutor.Status.STUCK) {
            route.clear();
            if (result == RouteExecutor.Status.STUCK) search.retire();
        }
        return true;
    }

    private RouteExecutor.Status navigateProbe(ClientPlayerEntity player, BlockPos stand, Pathfinder.Options opts, int tick) {
        var goal = Pathfinder.Goal.near(stand, 1);
        if (!route.hasPlan()) {
            var plan = pathfinder.search(perception, player, player.getBlockPos(), goal, opts);
            if (plan.isEmpty()) return plan.complete() ? RouteExecutor.Status.COMPLETE : RouteExecutor.Status.STUCK;
            route.setPlan(plan);
        }
        if (!LavaSearch.safeRoute(perception, route.currentPlan())) {
            route.clear();
            return RouteExecutor.Status.STUCK;
        }
        return navigateToward(player, goal, opts, tick);
    }

    private int nextOreCheck;

    private void tickExploreCave(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (tickCaveDescent(player, world, currentTick)) return;
        boolean branchOrder = CaveProspect.branch(active);
        if (!branchOrder && active.target() != null && active.target().startsWith("branch:")) {
            finishActive("blocked", "a branch needs an explicit model order, ore and layer", currentTick);
            return;
        }
        boolean lavaSearch = SurfaceSurvey.lava(active.target());
        if (lavaSearch) {
            if (!ensureMiningPickaxeOrCraft(player, currentTick)) return;
            if (portal != null && currentTick >= portalRetryAfterTick && portal.hasObservedLavaPoolSite(player, world)) {
                survey.poolFound(true);
                finishActive("completed", "spotted lava pool for portal casting", currentTick);
                return;
            }
            if (inspectCoveredBank(player, world, currentTick)) return;
            if (surveyLavaRim(player, currentTick, isUndergroundOrRoofed(player, world))) return;
            if ("local".equals(active.source()) || fieldWork.limited(active)) {
                finishActive("partial", "local lava lead ended without a witnessed casting site", currentTick);
                return;
            }
            tickCaveSearch(player, world, "lava", active.count() != 0 ? active.count() : -54, currentTick);
            return;
        }
        String material = branchOrder ? active.target().substring(7) : active.target();
        Perception.OreKind oreKind = parseOreKind(material);
        if (branchOrder || activeTicks <= 1 || currentTick >= nextOreCheck) {
            var feet = player.getBlockPos();
            var deposit = new OreDeposits(perception, player.getPos(), false, reflexes.flood::protects)
                .prospect(oreKind, false, blacklistedTargets, p -> !branchOrder && CaveProspect.common(oreKind)
                    ? accessibleOre(player, feet, p, currentTick) : availableOre(feet, p));
            if (deposit != null) {
                if (queue.isEmpty() && fieldWork.handoffPending(active, currentTick)) {
                    statusText = "checking footing toward " + active.target();
                    return;
                }
                String evidence = perception.isDiagnosticRevealOres() ? "diagnostic" : "observed exposed";
                finishActive("completed", evidence + " " + material + " ore at " + deposit.toShortString(), currentTick);
                return;
            }
            nextOreCheck = currentTick + 5;
        }
        if (branchOrder) tickBranchSurvey(player, world, oreKind, currentTick);
        else if (CaveProspect.ordinary(active, oreKind, perception.isDiagnosticRevealOres()))
            tickProspect(player, world, oreKind, active.count(), currentTick);
        else {
            if (!ensureMiningPickaxeOrCraft(player, currentTick)) return;
            int targetY = active.count() != 0 ? active.count() : switch (oreKind) {
                case COAL -> 48;
                case IRON -> 16;
                case DIAMOND -> -54;
            };
            tickCaveSearch(player, world, oreKind.name().toLowerCase(java.util.Locale.ROOT), targetY, currentTick);
        }
    }

    private void tickBranchSurvey(ClientPlayerEntity player, ClientWorld world, Perception.OreKind kind, int tick) {
        var feet = perception.walkingFeet(player);
        int sky = world.getLightLevel(net.minecraft.world.LightType.SKY, feet);
        if (caves == null || !CaveProspect.atLayer(active, feet, sky, hasRockRoofAbove(world, feet))) {
            finishActive("partial", "branch survey needs an underground start near y=" + active.count()
                + ". Reach that layer first with a separate descent or navigation order", tick);
            return;
        }
        if (player.isTouchingWater() || reflexes.flood.near(feet)) {
            finishActive("partial", "no dry branch from " + feet.toShortString(), tick);
            return;
        }
        if (!player.isOnGround()) {
            if (route.hasPlan()) route.tick(tick, true);
            return;
        }
        var wet = perception.nearestMatchingOre(kind, feet, blacklistedTargets, p -> perception.remembered(p) != null
            && perception.isNearKnownFluidAboveOrSide(p.getX(), p.getY(), p.getZ()));
        if (wet != null && !motor.isMining()) {
            finishActive("partial", "saw ore at " + wet.toShortString() + " beside fluid. Check the bank first", tick);
            return;
        }
        if (!ensureMiningPickaxeOrCraft(player, tick)) return;
        caves.setMode(CaveExplorer.Mode.DEEP_BRANCH_MINE, tick);
        var preferred = CaveExplorer.branchDirection(Math.toRadians(player.getYaw() + 90), BRANCH_DIRECTIONS[branchDirIndex]);
        var end = caves.probeWaypoint(active.target(), active.count(), feet, route.blocksBrokenCount(), preferred, perception);
        if (end == null) {
            finishActive("partial", "no further safe branch for " + active.target().substring(7) + " near y="
                + active.count() + " from " + feet.toShortString(), tick);
            return;
        }
        if (!end.equals(branchWaypoint)) {
            branchWaypoint = end;
            route.clear();
        }
        if (!route.hasPlan()) {
            var direction = CaveExplorer.branchDirection(Math.atan2(end.getZ() - feet.getZ(), end.getX() - feet.getX()), preferred);
            var leg = new BranchMine.Leg(feet, direction, end);
            var plan = pathfinder.search(perception, player, feet, leg, Pathfinder.Options.mining(0, false, true));
            if (plan.isEmpty() || !LavaSearch.safeRoute(perception, plan) || oreThreatened(feet, end)) {
                caves.abandonProbeLeg();
                return;
            }
            route.setPlan(plan);
        }
        statusText = "checking a short branch at y=" + active.count();
        var result = route.tick(tick, true);
        if (result == RouteExecutor.Status.STUCK || result == RouteExecutor.Status.INVALIDATED) caves.abandonProbeLeg();
        if (result != RouteExecutor.Status.RUNNING) route.clear();
    }

    private void tickProspect(ClientPlayerEntity player, ClientWorld world, Perception.OreKind kind, int hint, int tick) {
        if (caves == null) {
            finishActive("partial", "no cave observations available", tick);
            return;
        }
        var feet = perception.walkingFeet(player);
        var search = caves.prospect;
        if (player.isTouchingWater() || shoreExit.active()) {
            if (!leaveWater(player, tick)) motor.requestJump();
            return;
        }
        if (!player.isOnGround() || route.isMidBridge() || route.isMidPillar() || motor.isMining() && route.hasPlan()) {
            if (route.hasPlan()) search.settled(feet, route.tick(tick, true));
            return;
        }
        boolean inside = CaveProspect.entered(perception, feet, true,
            world.getLightLevel(net.minecraft.world.LightType.SKY, feet), hasRockRoofAbove(world, feet));
        search.observe(perception, feet, kind, player.getYaw(), inside);
        if (search.plan() != null && (!search.owns(route.currentPlan()) || !search.onLeg(feet)))
            search.settled(feet, RouteExecutor.Status.INVALIDATED);
        if (!route.hasPlan() || tick % 5 == 0)
            search.reconsiderOre(perception, feet, blacklistedTargets, p -> oreThreatened(feet, p));
        if (!search.owns(route.currentPlan())) route.clear();
        var action = search.next(pathfinder, perception, player, caves, feet, hint, tick,
            p -> !safeOreStep(p) || oreThreatened(feet, p), p -> safeMineCut(p, false) && !portal.protects(p));
        var lead = search.lead();
        if (inside) {
            if (caves.mode() != CaveExplorer.Mode.EXPLORING_CAVE) caves.beginExploringCave(feet, tick);
        } else if (lead == null) {
            caves.resumeSurfaceScout(tick);
        } else if (caves.activeEntrance() == null || !lead.face().equals(caves.activeEntrance().pos)
                || caves.mode() != CaveExplorer.Mode.APPROACHING_ENTRANCE) {
            caves.beginApproachEntrance(new CaveExplorer.Entrance(lead.face(), lead.face().getY(), lead.ravine(), tick), tick);
        }
        switch (action) {
            case LOOK -> {
                if (descent != null && descent.lastDecision() != null
                        && search.canDescend(feet, descent.lastOverlook(), descent.lastDecision().method())
                        && tryStartCaveSafeDescent(player, world, lead.stand().getY())) {
                    search.startDrop();
                    caves.startEntranceDrop(feet);
                    return;
                }
                var point = search.look();
                motor.lookAtPoint(point, Motor.LookMode.SCAN);
                perception.inspectChannelPoint(point);
                perception.inspectChannelPoint(point.add(0, -1, 0));
                search.inspectFloor(perception);
                search.looked(player.getRotationVec(1).dotProduct(point.subtract(player.getEyePos()).normalize()) > .9);
                statusText = lead == null ? "looking along the exposed rock"
                    : lead.ore() ? "checking the ore from dry ground" : "checking the opening for a safe way in";
            }
            case WALK -> {
                if (!search.owns(route.currentPlan())) {
                    route.setPlan(search.plan());
                    if (tracer != null) tracer.event("cave_view", "from", feet.toShortString(),
                        "landing", search.plan().bestNode().toShortString(),
                        "lead", lead == null ? "" : lead.face().toShortString());
                }
                statusText = (search.followingPassage() ? "following the open passage to "
                    : lead == null ? "checking another shelf near " : lead.ore()
                    ? "approaching an ore viewpoint at " : "taking a dry approach to ") + search.plan().bestNode().toShortString();
                var result = route.tick(tick, true);
                search.settled(feet, result);
                if (result != RouteExecutor.Status.RUNNING) route.clear();
            }
            case REPORT -> {
                if (oreTask()) finishOreAttempt(player, search.report(feet), tick);
                else finishActive("partial", search.report(feet), tick);
            }
        }
    }

    private boolean tickCaveDescent(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (descent == null || !descent.isActivelyDescending()) return false;
        SafeDescent.RunStatus result = descent.tickActiveDescent(player, world, tick);
        statusText = descent.statusText();
        if (result != SafeDescent.RunStatus.RUNNING) {
            boolean landed = result == SafeDescent.RunStatus.COMPLETED;
            safeDescentCooldownUntilTick = tick + (landed ? 80 : 300);
            if (landed && caves != null && caves.descendingToEntrance()) {
                var feet = player.getBlockPos();
                boolean dry = player.isOnGround() && !player.isTouchingWater() && dryMiningRim(feet);
                if (caves.landedBelow(feet, dry, player.isTouchingWater(), tick)) {
                    caves.beginGlance(player.getYaw(), 14);
                    statusText = "checking passages at the foot of the drop";
                }
            } else if (!landed && caves != null) {
                caves.markFrontierUnreachable(caves.activeFrontier());
                caves.markFrontierUnreachable(caveLightTarget);
                caves.finishCaveIntoDeepMine(player.getBlockPos(), tick);
                caveLightTarget = null;
                route.clearStairHint();
            }
            route.clear();
        }
        return true;
    }

    private boolean swimOutAtEntrance(ClientPlayerEntity player, BlockPos feet, int tick) {
        boolean wet = player.isTouchingWater();
        if (!wet && (!caves.swimming(route.currentPlan()) || player.isOnGround())) return false;
        if (wet && !player.hasVehicle()) motor.requestJump();
        if (player.isSubmergedInWater() || player.getAir() < 200 || player.isInLava()
                || player.hasVehicle() || reflexes.flood.near(feet) || perception.hasIncomingArrow()
                || !perception.activeThreats(player).isEmpty()) {
            route.clear();
            statusText = "surfacing before approaching the cave";
            return true;
        }
        if (!route.hasPlan() || !caves.swimming(route.currentPlan())
                || !caves.clearSwim(perception, feet, p -> oreThreatened(feet, p))) {
            route.clear();
            var swim = wet ? caves.swimToBank(pathfinder, perception, feet, p -> oreThreatened(feet, p)) : null;
            if (swim == null) {
                if (wet) motor.lookAroundHumanized(player.getYaw(), 8, 40, 8, tick, Motor.LookMode.SCAN);
                statusText = "checking for a dry cave bank";
                return true;
            }
            route.setPlan(swim);
        }
        statusText = "swimming to a dry cave bank";
        if (route.tick(tick, false) != RouteExecutor.Status.RUNNING) route.clear();
        return true;
    }

    /** A dead end is evidence about the pocket, not a reason to start
     * an upward mining route. The walk and the next search are one decision. */
    static Pathfinder.Plan resolvePocket(CaveExplorer caves, Perception sight, BlockPos feet, String purpose,
                                         int targetY, int tick, CaveExplorer.CaveVerdict verdict,
                                         java.util.function.Predicate<BlockPos> avoid) {
        if (verdict == CaveExplorer.CaveVerdict.CONTINUE_EXPLORING) return null;
        if (verdict == CaveExplorer.CaveVerdict.EXIT_SHALLOW_CAVE) {
            var walk = caves.departure(sight, feet, purpose, targetY, tick, avoid);
            if (walk != null) return walk;
        }
        caves.finishCaveIntoDeepMine(feet, tick);
        return null;
    }

    private void tickCaveSearch(ClientPlayerEntity player, ClientWorld world,
                                String purpose, int targetY, int currentTick) {
        if (tickCaveDescent(player, world, currentTick)) return;
        if (caves == null) {
            tickDescentAndBranchMine(player, world, purpose, targetY, currentTick);
            return;
        }
        if (caves.prospect.leave()) {
            caves.resumeSurfaceScout(currentTick);
            caveLightTarget = null;
        }
        BlockPos feet = player.getBlockPos();
        int skyLight = world.getLightLevel(net.minecraft.world.LightType.SKY, feet);
        boolean insideCave = CaveExplorer.isInsideNaturalCave(feet.getY(), skyLight, hasRockRoofAbove(world, feet));

        caves.trackSearchProgress(feet, route.blocksBrokenCount());
        if (caves.takeSearchBlockage()) {
            caves.finishCaveIntoDeepMine(feet, currentTick);
            route.clearStairHint();
            branchDirIndex = (branchDirIndex + 1) & 3;
            finishActive("partial", "no safe progress from y=" + feet.getY() + " seeking " + purpose, currentTick);
            return;
        }
        if (caves.searchStalled() && caves.mode() != CaveExplorer.Mode.DEEP_BRANCH_MINE) {
            caves.markFrontierUnreachable(caves.activeFrontier());
            caves.markFrontierUnreachable(caveLightTarget);
            caveLightTarget = null;
            caves.finishCaveIntoDeepMine(feet, currentTick);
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
                if (swimOutAtEntrance(player, feet, currentTick)) return;
                double distSq = feet.getSquaredDistance(ent.pos);
                // Reached the cave mouth or ravine lip? Enter and scan the interior!
                if (caves.atEntrance(feet, player.isOnGround() && dryMiningRim(feet))) {
                    caves.beginExploringCave(feet, currentTick);
                    caves.beginGlance(player.getYaw(), 14);
                    route.clear();
                    statusText = ent.ravineLike ? "inspecting ravine opening" : "entering cave mouth";
                    return;
                }
                // Check SafeDescent if we arrived right at a ravine rim overlooking a deep drop
                if (tryStartCaveSafeDescent(player, world, targetY)) {
                    caves.startEntranceDrop(feet);
                    return;
                }

                Pathfinder.Options opts = Pathfinder.Options.travel(scaffoldCount(player), player.getHealth() > 10f);
                var landing = CaveExplorer.entranceGoal(ent.pos, this::dryMiningRim);
                RouteExecutor.Status st = navigateToward(player, landing, opts, currentTick);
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
                Double lavaAudioRad = caves.lava.bearing(perception, player.getBlockPos(), currentTick);
                if (caveLightTarget != null && (!perception.stillLit(caveLightTarget, currentTick)
                        || LavaSearch.explainedGlow(perception, caveLightTarget))) {
                    caveLightTarget = null;
                    route.clear();
                }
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
                BlockPos visibleGlow = caves.nearbyGlow(perception, feet, blacklistedTargets, currentTick);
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
                    frontier = caves.selectBestCaveFrontier(perception, feet, player.getYaw(), targetY,
                        lavaAudioRad, visibleGlow, currentTick);
                    if (frontier != null) {
                        caves.setActiveFrontier(frontier);
                        route.clear();
                    }
                }

                CaveExplorer.CaveVerdict verdict = caves.evaluateCurrentCave(
                    feet.getY(), targetY, frontier != null, false, visibleGlow != null, currentTick);
                if (verdict != CaveExplorer.CaveVerdict.CONTINUE_EXPLORING) {
                    if (!player.isOnGround() && !player.isTouchingWater() || route.isMidPillar() || route.isMidBridge()) {
                        if (route.hasPlan()) route.tick(currentTick, true);
                        return;
                    }
                    route.clear();
                    replanCooldown = 0;
                    var walk = resolvePocket(caves, perception, feet, purpose, targetY, currentTick, verdict,
                        p -> oreThreatened(feet, p));
                    if (walk != null) {
                        route.setPlan(walk);
                        statusText = "taking an open passage toward y=" + walk.bestNode().getY();
                    } else {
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
                var path = route.currentPlan();
                boolean grounded = player.isOnGround() && !player.isTouchingWater() && !player.isInLava();
                boolean outside = grounded && !insideCave && skyLight >= 12 && world.isSkyVisible(feet)
                    && !belowSurfaceRim(player);
                var state = caves.advanceDeparture(perception, feet, purpose, targetY, currentTick, path,
                    grounded, outside, path == null || oreThreatened(feet, path.bestNode()));
                if (state == CaveExplorer.Mode.EXITING_SHALLOW_CAVE) {
                    statusText = "following a known passage toward y=" + path.bestNode().getY();
                    var result = route.tick(currentTick, false);
                    if (result == RouteExecutor.Status.RUNNING
                            || result == RouteExecutor.Status.COMPLETE && !grounded) return;
                    caves.finishCaveIntoDeepMine(feet, currentTick);
                }
                route.clear();
                replanCooldown = 0;
                if (state == CaveExplorer.Mode.SURFACE_SCOUT) {
                    statusText = "reached open ground by the cave entrance";
                } else if (state == CaveExplorer.Mode.EXPLORING_CAVE) {
                    caves.beginGlance(player.getYaw(), 14);
                    statusText = "checking the lower cave passage";
                } else {
                    statusText = "resuming the search from current footing";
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
                if (insideCave || SurfaceSurvey.lava(purpose)
                        || player.isOnGround() && openSurface(player, world) && StairApproach.thin(perception, feet)) {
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
                if (!travelProgress.retracing(route.currentPlan()) && !caves.searchStalled()
                        && (currentTick % 8 == 0 || !route.hasPlan() || atDepth && branchWaypoint == null)) {
                    if (tryStartCaveSafeDescent(player, world, targetY)) return;
                    if (tryBranchLead(player, feet, player.getYaw(), targetY, currentTick,
                            Pathfinder.Options.travel(scaffoldCount(player), player.getHealth() > 10f))) return;
                    if (!insideCave && caves.readyForLead(feet, currentTick)) {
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

    boolean tryBranchLead(ClientPlayerEntity player, BlockPos feet, float yaw, int targetY, int currentTick,
                          Pathfinder.Options options) {
        BlockPos glow = caves.readyForLead(feet, currentTick)
            ? caves.nearbyGlow(perception, feet, blacklistedTargets, currentTick) : null;
        BlockPos passage = glow == null ? caves.breakthrough(perception.observedCaveSights(), perception,
            feet, yaw, targetY, currentTick) : null;
        BlockPos lead = glow != null ? glow : passage;
        if (lead != null) {
            var approach = pathfinder.search(perception, player, feet, Pathfinder.Goal.near(lead, glow != null ? 3.5 : 2.2),
                options);
            if (CaveExplorer.opensPassage(approach, feet, lead, targetY)) {
                caves.beginExploringCave(feet, currentTick, true);
                caves.setActiveFrontier(passage);
                caveLightTarget = glow;
                caveLightTargetTicks = 0;
                route.setPlan(approach);
                statusText = glow != null ? "spotted cave light; exploring cavern" : "broke into cave; exploring passages";
                return true;
            }
            caves.markFrontierUnreachable(lead);
        }
        return false;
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
                if (p.getSquaredDistance(feet) <= 7.5 * 7.5 && safeMineSite(player, p) && !oreThreatened(feet, p)) {
                    return p;
                }
            }
        }
        // Incidental fuel isn't worth cutting a second passage or spending scaffolds.
        if (!"coal".equals(purpose) && pickTier >= 1 && needsCoal(player)) {
            List<BlockPos> coal = perception.nearestOreTargets(Perception.OreKind.COAL, feet, 2, blacklistedTargets);
            for (BlockPos p : coal) {
                if (atOreStance(player, p) && safeMineSite(player, p) && !oreThreatened(feet, p) && canAimAt(player, p)) {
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

    /** Permit a dry lateral approach, including a short climb over a pocket,
     * only as part of a plan to get below the failed tread. */
    static Pathfinder.Goal bypassStair(BlockPos tip, int lowerY, Perception sight) {
        return bypassStair(tip, lowerY, sight, null);
    }

    static Pathfinder.Goal bypassStair(BlockPos tip, int lowerY, Perception sight, RouteRecovery.Descent watch) {
        int ceiling = (watch == null ? tip : watch.tip()).getY() + 3;
        return new Pathfinder.Goal() {
            public boolean isSatisfied(int x, int y, int z) { return y <= lowerY; }
            public double heuristic(int x, int y, int z) { return Math.max(0, y - lowerY) * 42.0; }
            public boolean acceptsPartial(int x, int y, int z) { return false; }
            public boolean allowsStep(Pathfinder.Step step) {
                BlockPos to = step.to();
                if (to.getY() > ceiling || to.getSquaredDistance(tip) > 16 * 16
                        || step.kind() == Pathfinder.MoveKind.SWIM || step.kind() == Pathfinder.MoveKind.DIG_DOWN
                        || !step.toPlace().isEmpty()) return false;
                if (watch != null && !watch.preservesExit(step)) return false;
                // Do not turn a detour back into the same wet stair mouth.
                if (to.getSquaredDistance(tip) <= 4 && to.getSquaredDistance(tip) < step.from().getSquaredDistance(tip))
                    return false;
                if (!LavaSearch.safeColumn(sight, to)) return false;
                for (BlockPos cut : step.toBreak()) {
                    if (sight.isNearKnownFluidAboveOrSide(cut.getX(), cut.getY(), cut.getZ())) return false;
                }
                return true;
            }
        };
    }

    static Pathfinder.Options bypassOptions(boolean healthy) {
        return new Pathfinder.Options(true, true, false, true, false, true, healthy ? 3 : 2, 0);
    }

    private void bypassBlockedStair(ClientPlayerEntity player, RouteRecovery.Descent watch, int tick) {
        // A depth timeout may arrive mid-cut. Settle that one input before
        // replacing its route. The route executor still bounds the step.
        if (route.isMidPillar() || route.isMidBridge() || route.hasPlan() && motor.breakingProgress() > 0
                && (watch.refused() || !watch.owns(route.currentPlan()))) {
            route.tick(tick, true);
            return;
        }
        if (watch.refused()) {
            if (!player.isOnGround()) return;
            route.clear();
            finishActive("partial", "no safe route below y=" + watch.tip().getY()
                + " from this stair. " + watch.nextAction(), tick);
            return;
        }
        if (!route.hasPlan() || !watch.owns(route.currentPlan())) {
            if (!player.isOnGround()) return;
            travelProgress.forgetDescent();
            route.clearStairHint();
            route.clear();
            branchWaypoint = null;
            var goal = bypassStair(watch.entrance(), watch.lowerGoal(), perception, watch);
            var plan = pathfinder.search(perception, player, player.getBlockPos(), goal,
                bypassOptions(player.getHealth() > 10));
            if (plan.isEmpty() || !plan.complete()) {
                progressMonitor.descentBlocked(true);
                statusText = "no dry stair past the obstruction";
                return;
            }
            route.setPlan(plan);
            watch.follow(plan);
        }
        statusText = "taking a different stair below y=" + watch.tip().getY();
        var proposed = route.currentPlan();
        var result = route.tick(tick, true);
        if (result != RouteExecutor.Status.RUNNING) {
            route.clear();
            if (result != RouteExecutor.Status.COMPLETE) {
                if (tracer != null) tracer.event("stair_bypass_replan", "result", result.name(),
                    "feet", player.getBlockPos().toShortString(), "firstStep", proposed.steps().getFirst().to().toShortString(),
                    "lowerGoal", watch.lowerGoal());
                progressMonitor.descentBlocked(false);
            }
        }
    }

    private void tickDescentAndBranchMine(ClientPlayerEntity player, ClientWorld world,
                                          String oreLabel, int targetY, int currentTick) {
        boolean digging = active.kind() == TaskKind.DIG_DOWN;
        boolean exploring = active.kind() == TaskKind.EXPLORE_CAVE;
        int descentThreshold = digging || exploring ? targetY : targetY + 3;
        if (player.getBlockY() > descentThreshold
                && approachStair(player, world, oreLabel, descentThreshold, currentTick)) return;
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
        BlockPos feet = player.getBlockPos();
        Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f,
            digging ? active.safeMode() : safeExcavationMode);
        RouteRecovery.Descent depth = progressMonitor == null ? null
            : progressMonitor.observeDepth(feet, descentThreshold, player.isOnGround() && dryMiningRim(feet), currentTick);
        // Flood escape has its own live safety checks. Resume the requested depth
        // only after it has moved clear of the actual breach.
        if (depth != null && depth.bypass() && descentLateralTicks <= 0 && feet.getY() > descentThreshold) {
            bypassBlockedStair(player, depth, currentTick);
            return;
        }
        if (exploring && descentLateralTicks <= 0 && feet.getY() >= targetY - 4
                && (feet.getY() <= targetY || branchWaypoint != null && feet.getY() <= targetY + 2)) {
            BlockPos probe = caves == null ? null : caves.probeWaypoint(oreLabel, targetY, feet,
                route.blocksBrokenCount(), CaveExplorer.branchDirection(caves.lava.bearing(perception, player.getBlockPos(), currentTick),
                    BRANCH_DIRECTIONS[branchDirIndex]), perception);
            if (probe == null) {
                finishActive("partial", "no further safe leads for " + oreLabel + " near y=" + targetY, currentTick);
                return;
            }
            if (!probe.equals(branchWaypoint)) {
                branchWaypoint = probe;
                route.clear();
            }
            RouteExecutor.Status st = navigateProbe(player, probe, opts, currentTick);
            statusText = "probing a new face at y=" + targetY + " for " + oreLabel;
            if (st == RouteExecutor.Status.STUCK) {
                caves.abandonProbeLeg();
                route.clear();
            }
            return;
        }
        if (player.getBlockY() > descentThreshold && descentLateralTicks <= 0) {
            if (player.isOnGround()) {
                if (route.hasPlan()) {
                    travelProgress.recordDescent(world.getRegistryKey(), feet, route.currentPlan(), currentTick);
                } else if (replanCooldown == 0) {
                    var resume = travelProgress.resumeDescent(pathfinder, perception, player, world.getRegistryKey(),
                        feet, targetY, currentTick);
                    if (resume != null && !oreThreatened(feet, resume.bestNode())) route.setPlan(resume);
                }
            }
            if (route.hasPlan() && travelProgress.retracing(route.currentPlan())
                    && followStairs(player, null, 0, currentTick)) return;
            opts = travelProgress.descentHeading(opts, world.getRegistryKey(), feet, currentTick);
            if (caves != null) {
                caves.recordManualDescentProgress(player.getBlockPos(), rockBrokenCount + soilBlocksBroken + route.blocksBrokenCount(), currentTick);
            }
            Double bearing = caves.lava.bearing(perception, player.getBlockPos(), currentTick);
            if (bearing != null && caves != null && route.hasPlan() && !motor.isMining() && !route.isMidPillar()
                    && caves.turnStairTowardSound(feet, route.currentPlan().bestNode(), bearing, currentTick)) {
                route.clear();
            }
            var goal = CaveExplorer.stairGoal(feet, targetY, bearing);
            RouteExecutor.Status st = navigateToward(player, goal, opts, currentTick);
            statusText = (digging ? "digging staircase to y=" + targetY : "descending to y=" + targetY + " for " + oreLabel)
                + (bearing == null ? "" : " toward lava sounds");
            if (st == RouteExecutor.Status.STUCK) {
                // A blocked face is not a useful resume point after a sideways move.
                travelProgress.forgetDescent();
                route.clearStairHint();
                branchWaypoint = null;
                route.clear();
                if (depth != null) progressMonitor.descentBlocked(false);
                else descentLateralTicks = 160;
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
        } else if (descentLateralTicks > 0) {
            descentLateralTicks--;
            if (branchWaypoint == null || feet.getSquaredDistance(branchWaypoint) <= 2.5 * 2.5
                    || Math.abs(branchWaypoint.getY() - feet.getY()) > 4) {
                branchWaypoint = feet.offset(BRANCH_DIRECTIONS[branchDirIndex], 6).up();
                route.clear();
            }
            RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.near(branchWaypoint, 2.2), opts, currentTick);
            statusText = "routing around hazard for " + oreLabel;
            if (st == RouteExecutor.Status.STUCK) branchDirIndex = (branchDirIndex + 1) & 3;
            if (st != RouteExecutor.Status.RUNNING) {
                branchWaypoint = null;
                route.clear();
            }
        } else {
            advanceGallery(player, feet, oreLabel, targetY, opts, currentTick);
        }
    }

    private void advanceGallery(ClientPlayerEntity player, BlockPos feet, String oreLabel, int targetY,
                                Pathfinder.Options opts, int tick) {
        if (!player.isOnGround() || route.isMidPillar() || route.isMidBridge()) {
            if (route.hasPlan()) route.tick(tick, true);
            return;
        }
        var old = branch.current();
        Direction fallback = CaveExplorer.branchDirection(Math.toRadians(player.getYaw() + 90), BRANCH_DIRECTIONS[branchDirIndex]);
        var bearing = caves == null ? null : caves.lava.bearing(perception, feet, tick);
        var leg = branch.next(perception, feet, targetY, CaveExplorer.branchDirection(bearing, fallback), tick);
        if (leg == null) {
            route.clear();
            branchWaypoint = null;
            if (active.kind() == TaskKind.EXPLORE_CAVE)
                finishActive("partial", "no fresh safe gallery for " + oreLabel + " near y=" + targetY, tick);
            else finishOreAttempt(player, "no fresh safe mining face at this level", tick);
            return;
        }
        if (leg != old || !leg.end().equals(branchWaypoint)) {
            route.clear();
            branchWaypoint = leg.end();
            replanCooldown = 0;
            if (tracer != null) tracer.event("gallery", "from", feet.toShortString(),
                "target", branchWaypoint.toShortString(), "cuts", route.blocksBrokenCount());
        }
        var result = navigateToward(player, leg, opts, tick);
        branch.following(route.currentPlan());
        statusText = "branch mining at y=" + feet.getY() + " for " + oreLabel;
        if (result == RouteExecutor.Status.STUCK) branch.failed(tick);
        if (result != RouteExecutor.Status.RUNNING) route.clear();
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
                if (motor.breakingProgress(activeTargetBlock) > 0.01f) {
                    noMineProgressTicks = 0;
                } else if (++noMineProgressTicks > 45) {
                    blacklistedTargets.add(activeTargetBlock);
                    activeTargetBlock = null;
                    noMineProgressTicks = 0;
                }
                return;
            }
            var st = approachSupply(player, world, Pathfinder.Goal.interactReach(activeTargetBlock, 3.3), currentTick, true);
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
        if (route.isMidPillar() || route.isMidBridge()) {
            route.tick(currentTick, true);
            return;
        }
        if (!player.isOnGround() && !route.hasPlan() && !player.isTouchingWater()) {
            statusText = "waiting for footing before filling bucket";
            return;
        }
        BlockPos feet = player.getBlockPos();
        if (escapeHeading != null && currentTick - escapedAt < 100) {
            finishActive("partial", "leaving the bank to continue retreat", currentTick);
            return;
        }
        boolean fit = player.getHealth() >= 13 && player.getHungerManager().getFoodLevel() > 10
            && perception.visibleHostiles().isEmpty() && !perception.hasIncomingArrow() && !reflexes.flood.near(feet);
        boolean stop = waterSearch.stop.detour(active);
        if (stop && (!fit || player.isOnFire() || player.isInLava() || !perception.occludedHostiles().isEmpty()
                || currentTick - perception.lastAttackTick() < 40 || activeTicks > 220)) {
            finishActive("partial", "deferring the water stop before descent", currentTick);
            return;
        }
        var direct = player.isOnGround() && !player.isSubmergedInWater()
            ? findArmReachStillWater(player, world, currentTick) : null;
        if (direct != null) {
            route.clear();
            scoopWater(direct, buckets, currentTick, true);
            return;
        }
        if (overlandWaypoint && waterSearch.overland(active)) {
            var action = waterSearch.surfaceReturn(active, perception, feet, activeTicks, currentTick,
                fit && !player.isOnFire() && !player.isInLava(), pos -> behindRetreat(feet, pos));
            if (action == WaterSearch.Return.WALK) {
                walkOverland(player, world, currentTick, active.pos(), 10);
                return;
            }
            route.clear();
            if (action == WaterSearch.Return.LOOK) {
                Vec3d aim = WaterSearch.aim(active.pos());
                motor.lookAtPoint(aim, Motor.LookMode.SCAN);
                perception.inspectChannelPoint(aim);
                statusText = "rechecking the remembered water bank";
                return;
            }
            overlandWaypoint = false;
            if (action == WaterSearch.Return.STOP) {
                finishActive("partial", "could not safely return to the water sighting", currentTick);
                return;
            }
        }
        if (waterSearch.expired(fit, activeTicks, climbTicksSpent)) {
            if (activeTargetBlock != null && waterSearch.frontier() == null) waterSearch.reject(activeTargetBlock, currentTick);
            finishActive("partial", "no safe bucket contact on this approach", currentTick);
            return;
        }
        waterFillAimStableTicks = 0;
        var current = route.hasPlan() ? route.currentPlan() : null;
        boolean retracing = travelProgress.retracing(current);
        var approach = waterSearch.destination(active, perception, travelProgress, pathfinder, player,
            feet, pouredWater, fit, currentTick, current, pos -> behindRetreat(feet, pos));
        if (approach.stairs() != null) {
            if (current != approach.stairs()) {
                route.clear();
                activeTargetBlock = null;
                waterSearch.finishInspection();
                route.setPlan(approach.stairs());
            }
            followStairs(player, active.pos(), 0, currentTick);
            return;
        }
        if (retracing) route.clear();
        BlockPos target = approach.target();
        if (behindRetreat(feet, target)) {
            finishActive("partial", "water bank leads back toward pursuers", currentTick);
            return;
        }
        if (target == null) {
            if (stop || !fit || waterSearch.triedLead()) {
                finishActive("partial", "no safe nearby bank for a bucket; deferring water search", currentTick);
            } else scoutForWater(player, world, currentTick);
            return;
        }
        if (!target.equals(activeTargetBlock)) {
            waterSearch.finishInspection();
            activeTargetBlock = target;
            waterFillStuckTicks = 0;
            if (tracer != null) tracer.event("water_approach", "feet", feet.toShortString(),
                "target", target.toShortString(), "source", WaterSearch.source(perception.getObserved(target)));
            route.clear();
            replanCooldown = 0;
        }
        BlockState observed = perception.getObserved(target);
        boolean stream = WaterSearch.stream(observed);
        statusText = stream ? "following visible water upstream"
            : WaterSearch.source(observed) ? "approaching the water source" : "checking the water waypoint";
        int inspecting = waterSearch.inspectBank(feet);
        if (inspecting > 0) {
            if (fit && player.isOnGround() && !player.isTouchingWater()
                    && inspectWaterBank(player, world, feet, target, observed, inspecting)) return;
            waterSearch.finishInspection();
        }
        var st = approachWater(player, feet, target, fit, currentTick);
        if (st != RouteExecutor.Status.COMPLETE && st != RouteExecutor.Status.STUCK) return;
        route.clear();
        // A step can fail while the player is still landing on a different shelf.
        // Re-evaluate the live bucket ray and the new view before retiring the lead.
        if (!player.isOnGround() && !player.isTouchingWater()) return;
        if (fit && waterSearch.changeBank(feet)) return;
        if (tracer != null) tracer.event("water_rejected", "feet", feet.toShortString(),
            "target", target.toShortString(), "route", st.name(),
            "reach", Math.round(player.getEyePos().distanceTo(WaterSearch.aim(target)) * 100) / 100.);
        waterSearch.reject(target, currentTick);
    }

    private boolean inspectWaterBank(ClientPlayerEntity player, ClientWorld world, BlockPos feet, BlockPos target,
                                     BlockState observed, int ticks) {
        if (Pathfinder.besideCliff(perception, feet)) motor.requestSneak();
        if (ticks <= 16) {
            BlockPos look = WaterSearch.stream(observed)
                ? WaterSearch.upstreamGaze(target, observed, perception::getObserved) : target;
            Vec3d aim = WaterSearch.aim(look);
            if (ticks > 9 && target.getY() < feet.getY() - 3) {
                // Look at the near lip, not just the distant pool, to expose the next tread.
                double dx = aim.x - player.getX(), dz = aim.z - player.getZ();
                double scale = 2 / Math.max(2, Math.hypot(dx, dz));
                aim = player.getPos().add(dx * scale, -1, dz * scale);
            }
            motor.lookAtPoint(aim, Motor.LookMode.FINE);
            if (dryMiningRim(feet) && player.getPos().squaredDistanceTo(Vec3d.ofBottomCenter(feet)) > .04)
                motor.moveToward(Vec3d.ofBottomCenter(feet), false, false, true, false);
            statusText = "checking the water bank";
            return true;
        }
        if (ticks > 90 || !dryMiningRim(feet)) return false;
        BlockPos cap = WaterSearch.bankObstruction(perception, player.getEyePos(), target);
        if (cap == null) return false;
        BlockState obstruction = perception.getObserved(cap);
        if (Motor.isClearableMask(obstruction)) {
            if (Perception.isHazardBlock(obstruction) || !safeMineSite(player, cap)
                    || !canAimAt(player, cap) || !obstruction.equals(world.getBlockState(cap))) return false;
        } else if (!Pathfinder.travelObstacle(obstruction, player) || !isSafePassageBlocker(player, world, cap)) return false;
        motor.mineBlock(cap, false);
        statusText = "clearing the lip above water";
        return true;
    }

    private RouteExecutor.Status approachWater(ClientPlayerEntity player, BlockPos feet, BlockPos target, boolean fit, int tick) {
        if (!route.hasPlan()) {
            int blocks = scaffoldCount(player);
            var plan = waterSearch.approach(pathfinder, perception, player, feet, target, fit, blocks, active);
            if (plan == null) {
                if (fit && blocks < 2 && feet.getSquaredDistance(target) <= 144 && stagePassageBlocks(player, tick))
                    return RouteExecutor.Status.RUNNING;
                return RouteExecutor.Status.STUCK;
            }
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
        var cue = waterSearch.cue(perception, feet, tick);
        var action = waterSearch.scout(feet, player.getYaw(), ascent, true, cue, tick,
            perception.observedCaveSights(), pos -> caves.observedTread(perception, pos), this::dryMiningRim);
        if (!Objects.equals(activeTargetBlock, waterSearch.frontier())) {
            activeTargetBlock = waterSearch.frontier();
            route.clear();
            replanCooldown = 0;
        }
        switch (action) {
            case LOOK -> {
                // Surface water often lies below the apparent horizon, especially at a cliff.
                motor.lookAtAngles(waterSearch.scanYaw(), underground ? 6 : 24, Motor.LookMode.SCAN);
                statusText = cue != null ? "looking toward running water"
                    : underground ? "checking cave walls for water" : "looking down the slope for water";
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
        int wantFree = active.count() > 0 ? Math.min(36, active.count()) : InventoryTriage.TARGET_SLOTS;
        int free = InventoryTriage.freeSlots(player);
        if (gui.finishedDiscard()) {
            gui.acknowledgeDone();
            if (clearedThisTask) {
                finishActive(free >= wantFree ? "completed" : "partial",
                    "inventory has " + free + " free slots; requested " + wantFree, currentTick);
                return;
            }
        }
        var toDrop = InventoryTriage.chooseSlotsToDiscard(player, protectedStock(), wantFree, gui.discarded);
        if (toDrop.isEmpty()) {
            finishActive(free >= wantFree ? "completed" : "partial",
                "inventory has " + free + " free slots; no more disposable stock", currentTick);
            return;
        }
        if (!startTurnAwayDrop(player, toDrop)) {
            if (activeTicks < 16 && !player.isTouchingWater() && perception.visibleHostiles().isEmpty()) {
                statusText = "settling on dry footing to clear inventory";
                return;
            }
            finishActive("partial", "unsafe footing for an inventory throw", currentTick);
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
        if (!portal.isActive() && !portal.beginOrder(active)) {
            finishActive("blocked", "paid frame belongs to the pending method change", currentTick);
            return;
        }
        if (!portal.isActive()) {
            if (world.getRegistryKey() != World.OVERWORLD) {
                finishActive("blocked", "construction requires an Overworld site", currentTick);
                return;
            }
            var price = portal.quote(player, world, frame);
            if (price.inProgress() && !price.ready()) {
                finishActive("blocked", price.reason(), currentTick);
                return;
            }
            // A paid attempt rechecks its actual footprint at the dock. Requiring
            // a new kit here would strand the material already placed.
            if (!price.inProgress() && !PortalOptions.startable(price)) {
                if (!frame && price.needPick() && !ensureMiningPickaxeOrCraft(player, currentTick)) return;
                if (price.validSite() || frame && !PortalCaster.hasFrameKit(player)
                        || !frame && !portal.canInspectBank(player)) {
                    finishActive("blocked", price.reason(), currentTick);
                    return;
                }
                // A plausible bank or ten carried blocks permit a short live
                // inspection. The caster re-prices before it spends anything.
            }
            portal.start(player, world, frame);
            if (!portal.isActive()) {
                finishActive("blocked", portal.statusText(), currentTick);
                return;
            }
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

    private void tickCaveJourney(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (tickCaveDescent(player, world, tick)) return;
        BlockPos feet = travelFeet(player);
        double heading = Math.toRadians(player.getYaw() + 90);
        boolean nether = world.getRegistryKey() == World.NETHER;
        if (nether) {
            caveJourney.observeView(feet, perception.outlook.openHere(feet), motor.lastBrokenTick() == tick, tick);
            if (caveJourney.surveying()) heading = perception.outlook.course(heading);
        }
        caveJourney.observe(player.getPos(), world.getBiome(feet).getKey().map(k -> k.getValue().getPath()).orElse("unknown"),
            heading, tick);
        // Yield at a grounded cut boundary. Do not start a second
        // excavation just because the bearing or task label changed.
        if (caveJourney.excavating() && caveJourney.hasLeg() && caveJourney.needsBearing(feet)
                && player.isOnGround() && !route.isMidPillar() && !route.isMidBridge()
                && !route.overLanding(feet) && motor.breakingProgress() <= 0) {
            route.clear();
            caveJourney.arrive();
            replanCooldown = 0;
        }
        if (caveJourney.reached() && player.isOnGround() && !route.isMidPillar() && !route.isMidBridge()
                && !route.overLanding(feet)) {
            finishActive("completed", "underground search covered " + caveJourney.netBlocks() + " net blocks", tick);
            return;
        }
        if (uphill.owns(route.currentPlan()) || !route.hasPlan() && caveJourney.wantsRise(feet, active)) {
            double bearing = caveJourney.heading();
            if (climbToward(player, caveJourney.level(), Math.cos(bearing), Math.sin(bearing),
                    tick, hasAnyPickaxe(player))) return;
        }
        if (!caveJourney.hasLeg()) {
            if (player.isOnGround() && !player.isTouchingWater() && !motor.isMining()
                    && !route.isMidPillar() && !route.isMidBridge()) {
                var glimpse = nether ? null : caveJourney.glance(feet, caves.lava.bearing(perception, feet, tick), tick);
                if (glimpse != null) {
                    var aim = Vec3d.ofCenter(glimpse);
                    motor.lookAtPoint(aim, Motor.LookMode.SCAN);
                    perception.inspectChannelPoint(aim);
                    perception.inspectChannelPoint(aim.add(0, tick % 3 - 1, 0));
                    statusText = "checking a sound along the underground route";
                    return;
                }
            }
            var drop = descent == null ? null : descent.lastOverlook();
            if (drop != null && caveJourney.alongCourse(feet, drop.dropCol())
                    && tryStartCaveSafeDescent(player, world, caveJourney.level())) return;
            caveJourney.plan(feet, perception.observedCaveSights(), pos -> caves.observedTread(perception, pos),
                pos -> LavaSearch.safeColumn(perception, pos) && !behindRetreat(feet, pos),
                !active.id().equals(openingSurvey) && !caveJourney.exhausted() && hasAnyPickaxe(player) && !reflexes.flood.near(feet), perception);
            if (tracer != null && caveJourney.hasLeg()) tracer.event("cave_leg", "from", feet.toShortString(),
                "target", caveJourney.target().toShortString(), "cut", caveJourney.excavating());
            if (!caveJourney.hasLeg()) {
                boolean blind = caveJourney.needsBearing(feet);
                String reason = blind
                    ? "no opening after " + caveJourney.blindCuts() + " cuts near y=" + feet.getY()
                        + ", reconsider elevation, route or directed excavation"
                    : "no safe underground passage along this bearing";
                finishActive(blind ? "blind" : "partial", reason, tick);
                return;
            }
            route.clear();
            replanCooldown = 0;
        }
        BlockPos target = caveJourney.target();
        if (caveJourney.stalled(feet, route.blocksBrokenCount()) && !motor.isMining()
                && !route.isMidPillar() && !route.isMidBridge() && player.isOnGround()) {
            caveJourney.reject();
            route.clear();
            statusText = "checking a different approach along the cave bearing";
            return;
        }
        var goal = caveJourney.goal(feet, perception, p -> LavaSearch.safeColumn(perception, p) && !behindRetreat(feet, p));
        // With an empty belt the pathfinder cannot even price a tunnel.
        // Do this only once a walk has given way to actual excavation.
        if (caveJourney.excavating() && !route.hasPlan() && stageTravelPick(null)) {
            statusText = "equipping the pickaxe for the passage";
            return;
        }
        if (caveJourney.excavating() && preparePassagePick(player, tick)) return;
        RouteExecutor.Status st = active.id().equals(openingSurvey)
            ? navigateToward(player, goal, new Pathfinder.Options(false, false, false, false, false, true, 1, 0), tick)
            : caveJourney.excavating()
            ? navigateToward(player, goal, Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10, true), tick)
            : navigateWalkFirstInOpenCave(player, goal, tick);
        statusText = (caveJourney.excavating() ? "cutting a cave passage for " : "following cave passages for ")
            + active.target().substring(5);
        if (st == RouteExecutor.Status.COMPLETE || st == RouteExecutor.Status.STUCK) {
            if (!caveJourney.excavating()) {
                if (st == RouteExecutor.Status.COMPLETE)
                    caves.markFrontierVisited(feet.getSquaredDistance(target) <= 3.24 ? target : feet);
                else if (!caveJourney.surveying()) caves.markFrontierUnreachable(target);
            }
            if (tracer != null) tracer.event("cave_arrival", "feet", feet.toShortString(),
                "target", target.toShortString(), "result", st.name());
            if (st == RouteExecutor.Status.COMPLETE) caveJourney.arrive();
            else caveJourney.reject();
            route.clear();
        }
    }

    private void tickExplore(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        // Directed journeys have their own route. A free survey in the
        // Nether cannot use an Overworld shore, pit or daylight controller.
        if (world.getRegistryKey() == World.NETHER) {
            if (FieldWork.observation(active)) endObservation(currentTick);
            else finishActive("partial", "no surface exit in the Nether, use a seek bearing or a landmark", currentTick);
            return;
        }
        boolean journey = ResourceExpedition.directed(active);
        boolean surfaceScout = journey || "surface".equalsIgnoreCase(active.target()) || SurfaceSurvey.lava(active.target());
        // Sustained searches spend a stall budget; only a local scout is timed.
        int maxExploreTicks = scoutLimit(active);
        int elapsed = effectiveActiveTicks(activeTicks, climbTicksSpent);
        if (isUndergroundOrRoofed(player, world)) {
            if (elapsed > Math.max(650, maxExploreTicks)) {
                finishActive("partial", "still climbing toward the surface", currentTick);
                return;
            }
            if (belowSurfaceRim(player) && tryTerrainPassage(player, world, null, currentTick)) return;
            climbToSurface(player, world, currentTick, "climbing out to surface to explore");
            return;
        }
        if (!TaskPolicy.lavaSurvey(active) && finishSurfaceSurvey(currentTick,
                player.isOnGround() && !player.isTouchingWater(),
                () -> portal != null && currentTick >= portalRetryAfterTick && portal.hasObservedLavaPoolSite(player, world))) return;
        if (FieldWork.observation(active) && resourceSearch() && expedition.needsWood()
                && player.isOnGround() && !player.isTouchingWater()
                && expedition.foundWood(findImmediateReachableLog(player, world))) {
            finishActive("completed", "found a reachable trunk while scouting", currentTick);
            return;
        }
        if (surfaceScout && caves != null && caves.mode() != CaveExplorer.Mode.SURFACE_SCOUT) {
            caves.resumeSurfaceScout(currentTick);
        }
        if (!survey.pending() && surfaceScout && onIslandLikely && islandConfinedTicks >= 160 && SafeDescent.countBoats(player) == 0) {
            islandConfinedTicks = 0;
            finishActive("partial", "surrounded by ocean (small island — craft a boat to cross open water or explore underground)", currentTick);
            return;
        }
        if (elapsed > maxExploreTicks) {
            if (survey.pending()) finishActive("partial", "overland survey stalled after "
                + survey.snapshot().netBlocks() + " net blocks; reconsider course", currentTick);
            else if (journey) finishActive("partial", "no further net progress: " + expedition.netBlocks()
                + " blocks; reconsider course", currentTick);
            else if (FieldWork.observation(active)) endObservation(currentTick);
            else if (!passageCommitted() && !route.isMidPillar() && !route.isMidBridge() && player.isOnGround())
                finishActive("partial", "survey made no further progress after " + expedition.creditedBlocks()
                    + " net blocks", currentTick);
            else exploreForResources(player, world, currentTick, "finishing the current crossing");
            return;
        }
        exploreForResources(player, world, currentTick, journey ? "traveling for " + active.target().substring(5)
            : surfaceScout ? "scouting surface terrain" : "exploring surroundings");
    }

    private final WaypointTools waypointTools = new WaypointTools();
    private final UphillRoute uphill = new UphillRoute();

    private BlockPos travelFeet(ClientPlayerEntity player) {
        return active != null && (active.kind() == TaskKind.NAVIGATE || caveJourney.active())
            ? perception.walkingFeet(player) : player.getBlockPos();
    }

    private boolean atWaypoint(ClientPlayerEntity player, BlockPos dest, double range) {
        var mount = player.getVehicle();
        boolean supported = player.isOnGround() || player.isTouchingWater()
            || mount != null && (mount.isOnGround() || mount.isTouchingWater());
        return atWaypoint(route, perception.walkingFeet(player), dest, range, supported);
    }

    // Test the same landed position at plan admission and at completion.
    // The apex of a jump can briefly put the feet inside the requested sphere.
    static boolean atWaypoint(RouteExecutor route, BlockPos feet, BlockPos dest, double range, boolean supported) {
        return supported && dest != null && !route.isMidPillar() && !route.isMidBridge() && !route.overLanding(feet)
            && feet.getSquaredDistance(dest) <= range * range;
    }

    // Both waypoint travel and a directed climb can use the same leg.
    // Reaching its landing never completes the order.
    private boolean climbToward(ClientPlayerEntity player, int targetY, double dx, double dz, int tick, boolean allowCuts) {
        if (route.hasPlan() && !uphill.owns(route.currentPlan())) return false;
        var feet = travelFeet(player);
        WaypointTools tools = active.kind() == TaskKind.NAVIGATE ? waypointTools : null;
        if (tools != null) tools.begin(active, false);
        if (!route.hasPlan()) {
            if (!player.isOnGround() || player.isTouchingWater() || player.isInLava() || player.hasVehicle()) return false;
            var plan = uphill.plan(pathfinder, perception, player, feet, targetY, dx, dz,
                allowCuts && !reflexes.flood.near(feet), p -> !behindRetreat(feet, p));
            if (plan == null) {
                var face = uphill.missingPick();
                if (face == null) return false;
                if (stageTravelPick(face)) {
                    statusText = "equipping the pickaxe for the climb";
                    return true;
                }
                if (tools == null || tools.permits(face, player.getInventory())) return false;
                recoverWaypointTool(player, tick);
                return true;
            }
            route.setPlan(plan);
            if (tracer != null) tracer.event("uphill_leg", "from", feet.toShortString(),
                "target", plan.bestNode().toShortString(), "level", targetY, "cut", !plan.observedTravel());
        }
        statusText = "climbing toward y=" + targetY + " via " + route.currentPlan().bestNode().toShortString();
        var result = route.tick(tick, true, tools);
        if (tools != null && tools.missing() != null) {
            recoverWaypointTool(player, tick);
            return true;
        }
        if (result != RouteExecutor.Status.RUNNING) {
            route.clear();
            replanCooldown = 0;
        }
        return true;
    }

    private void tickNavigate(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (active.pos() == null) {
            finishActive("failed", "missing destination", currentTick);
            return;
        }
        double range = Math.max(1.5, active.count() > 0 ? active.count() : 2.5);
        BlockPos feet = travelFeet(player), dest = active.pos();
        if (atWaypoint(player, dest, range)) {
            finishActive("completed", "arrived at destination", currentTick);
            return;
        }
        if (recoverWaypoint(player, range, currentTick, false)) return;
        if (!overlandWaypoint && rejoinWalkedStairs(player, feet, dest, range, currentTick)) return;
        boolean climb = active.kind() == TaskKind.NAVIGATE && UphillRoute.highLandmark(feet, dest, range)
            && !player.isTouchingWater() && !player.isInLava() && !player.hasVehicle()
            && (hasAnyPickaxe(player) || !WaypointTools.emergencyAscent(feet, dest,
                isUndergroundOrRoofed(player, world), player.getHealth(), player.getHungerManager().getFoodLevel()));
        boolean ledge = atLedge(player);
        if (ledgeExit != null && !player.isOnGround()) {
            motor.moveToward(Vec3d.ofBottomCenter(ledgeExit), false, false, false, true);
            statusText = "landing below the ledge";
            return;
        }
        if (!ledge) ledgeExit = null;
        if (ledgeExit != null || travelProgress.scanning(currentTick)) {
            double bearing = Math.atan2(dest.getZ() - feet.getZ(), dest.getX() - feet.getX());
            statusText = "checking footing toward " + dest.toShortString();
            if (ledge) {
                exploreHeadingRad = bearing;
                if (descendFromLedge(player, world)) return;
            }
            if (travelProgress.scanning(currentTick)) {
                float yaw = (float) Math.toDegrees(bearing) - 90 + travelProgress.scanOffset();
                motor.lookAtAngles(yaw, climb ? -20 : ledge || dest.getY() < feet.getY() ? 48 : 25, Motor.LookMode.SCAN);
                return;
            }
        }
        // A surface coordinate only permits short cuts through observed obstacles.
        boolean surface = overlandWaypoint || ledge;
        if ((travelProgress.retracing(route.currentPlan()) || !overlandWaypoint && dest.getY() < feet.getY()
                || !surface && dest.getY() > feet.getY() && isUndergroundOrRoofed(player, world))
                && followStairs(player, dest, range, currentTick)) return;
        if (uphill.owns(route.currentPlan()) || climb && !route.hasPlan()) {
            if (!route.hasPlan() && !player.isOnGround()) {
                statusText = "settling before climbing";
                return;
            }
            if (climbToward(player, dest.getY(), dest.getX() - feet.getX(), dest.getZ() - feet.getZ(),
                    currentTick, !surface)) return;
        }
        // A bank can start beyond the local climb. Keep ordinary detours,
        // but do not spend a stack pillaring into air to chase an altitude.
        int blocks = climb && !surface ? 0 : scaffoldCount(player);
        boolean healthy = player.getHealth() > 10;
        Pathfinder.Options opts = surface ? Pathfinder.Options.travel(blocks, healthy)
            : Pathfinder.Options.mining(blocks, healthy, safeExcavationMode);
        boolean escape = !surface && dest.getY() > feet.getY() && !hasAnyPickaxe(player)
            && WaypointTools.emergencyAscent(feet, dest, isUndergroundOrRoofed(player, world),
                player.getHealth(), player.getHungerManager().getFoodLevel());
        if (escape) opts = opts.withBareHandedEscape();
        waypointTools.begin(active, escape);
        Pathfinder.Goal goal = travelProgress.approach(feet, dest, range, surface);
        RouteExecutor.Status st = navigateToward(player, goal, opts, currentTick, waypointTools);
        if (waypointTools.missing() != null) {
            recoverWaypointTool(player, currentTick);
            return;
        }
        statusText = "navigating to " + dest.toShortString();
        if (st == RouteExecutor.Status.COMPLETE) {
            // A flank or short climb is not arrival. Recheck the actual destination next tick.
            route.clear();
            replanCooldown = 0;
        } else if (st == RouteExecutor.Status.STUCK && !travelProgress.tryAnotherApproach(currentTick)) {
            if (!recoverWaypoint(player, range, currentTick, true)) route.clear();
        }
    }

    private void recoverWaypointTool(ClientPlayerEntity player, int tick) {
        if (changingPlan) return;
        BlockState face = waypointTools.missing();
        boolean safe = player.isOnGround() && !player.isTouchingWater() && !player.isUsingItem()
            && player.hurtTime == 0 && !route.isMidPillar() && !route.isMidBridge()
            && !descent.isActivelyDescending() && safeForFood(player, tick)
            && client.currentScreen == null && !gui.isBusy();
        var action = waypointTools.repair(player.getInventory(), safe,
            () -> !fieldWork.limited(active) && !conditionalTravel(active) && player.getHealth() > 8
                && !FoodRecovery.needed(player.getHealth(), player.getHungerManager().getFoodLevel())
                && canCraftStonePickaxeNow(player));
        switch (action) {
            case STAGE -> {
                gui.startHotbarSwap(stack -> stack.isSuitableFor(face));
                statusText = "moving a suitable pickaxe to the hotbar";
            }
            case REPLACE -> {
                waypointTools.suspendForPick(queue, tick, count -> canCraftStonePicksNow(player, count));
                craftBatch.interrupt(active);
                finishActive("partial", "crafting replacement stone pickaxe", tick);
            }
            case BLOCKED -> finishActive("blocked", "cannot equip a suitable pickaxe for "
                + Registries.BLOCK.getId(face.getBlock()).getPath() + " on the route to "
                + active.pos().toShortString(), tick);
            case CONTINUE -> { }
        }
    }

    private boolean rejoinWalkedStairs(ClientPlayerEntity player, BlockPos feet, BlockPos dest,
                                       double range, int tick) {
        if (player.isTouchingWater() || player.hasVehicle() || ledgeExit != null && !player.isOnGround()) return false;
        var back = travelProgress.returnToward(perception, feet, dest, range, tick);
        if (back == null) return false;
        if (route.hasPlan() && !back.owns(route.currentPlan())) return false;
        if (!route.hasPlan()) {
            if (!player.isOnGround()) {
                statusText = "settling before rejoining the staircase";
                return true;
            }
            if (back.stopped()) {
                route.clear();
                travelProgress.blockWaypoint(feet, range, tick);
                finishActive("partial", "could not rejoin the walked staircase from " + feet.toShortString()
                    + " toward " + dest.toShortString(), tick);
                return true;
            }
            var plan = back.plan(pathfinder, perception, player, feet, scaffoldCount(player), tick);
            if (plan == null) {
                if (back.focus() != null) {
                    var aim = Vec3d.ofCenter(back.focus());
                    motor.lookAtPoint(aim, Motor.LookMode.SCAN);
                    perception.inspectChannelPoint(aim);
                }
                statusText = "checking the next landing on the remembered staircase";
                return true;
            }
            if (behindRetreat(feet, plan.bestNode())) {
                finishActive("partial", "stair approach leads back toward pursuers", tick);
                return true;
            }
            route.setPlan(plan);
        }
        statusText = "rejoining walked stairs via " + route.currentPlan().bestNode().toShortString();
        waypointTools.begin(active, false);
        var result = route.tick(tick, true, waypointTools);
        if (waypointTools.missing() != null) {
            recoverWaypointTool(player, tick);
            return true;
        }
        if (result != RouteExecutor.Status.RUNNING) {
            if (result != RouteExecutor.Status.COMPLETE) back.failed(tick);
            route.clear();
        }
        return true;
    }

    private boolean recoverWaypoint(ClientPlayerEntity player, double range, int tick, boolean exhausted) {
        BlockPos feet = travelFeet(player);
        if (!travelProgress.repairing(route.currentPlan())) {
            if (!player.isOnGround() || player.isTouchingWater() || player.hasVehicle() || route.isMidPillar()
                    || route.isMidBridge() || motor.isMining() || passage.target() != null
                    || course.swimming() || crossing.active() || shoreExit.active()) return false;
            if (travelProgress.blocked(feet, range, tick)) {
                finishWaypointShort(feet, range, tick);
                return true;
            }
            if (!exhausted && !travelProgress.looping()) return false;
            route.clear();
            replanCooldown = 0;
            if (travelProgress.inspectLanding(progressMonitor, tick)) {
                statusText = "looking for a landing toward " + active.pos().toShortString();
                motor.lookAtPoint(Vec3d.ofBottomCenter(active.pos()), Motor.LookMode.SCAN);
                return true;
            }
            var plan = travelProgress.repairRoute(pathfinder, perception, player, feet, range, scaffoldCount(player));
            if (plan == null || behindRetreat(feet, plan.bestNode())) {
                travelProgress.blockWaypoint(feet, range, tick);
                finishWaypointShort(feet, range, tick);
                return true;
            }
            route.setPlan(plan);
        }
        statusText = "taking an observed passage to " + route.currentPlan().bestNode().toShortString();
        var result = route.tick(tick, true);
        if (result != RouteExecutor.Status.RUNNING) {
            route.clear();
            if (result != RouteExecutor.Status.COMPLETE) {
                travelProgress.blockWaypoint(feet, range, tick);
                finishWaypointShort(feet, range, tick);
            }
        }
        return true;
    }

    private void finishWaypointShort(BlockPos feet, double range, int tick) {
        double distance = Math.sqrt(feet.getSquaredDistance(active.pos()));
        finishActive(travelProgress.advanced(feet) ? "partial" : "blocked",
            "no safe approach from " + feet.toShortString() + " to " + active.pos().toShortString()
                + "; " + Math.ceil(distance * 10) / 10 + " blocks away, requested radius " + range, tick);
    }

    private boolean pickupRim(ClientPlayerEntity player, BlockPos pocket) {
        BlockPos feet = player.getBlockPos();
        return PickupPassage.adjacent(feet, pocket) && canMineNow(player) && dryMiningRim(feet)
            && !player.hasVehicle() && !player.isUsingItem() && client.currentScreen == null
            && !player.isOnFire() && player.getHealth() >= 12 && player.hurtTime == 0
            && !reflexes.flood.protects(pocket) && !oreThreatened(feet, pocket)
            && !perception.isNearKnownLava(pocket.getX(), pocket.getY(), pocket.getZ());
    }

    private void inspectPocket(BlockPos pocket) {
        perception.inspectChannelPoint(Vec3d.ofCenter(pocket.down()));
        for (Direction side : Direction.Type.HORIZONTAL) {
            var step = pocket.offset(side);
            perception.inspectChannelPoint(Vec3d.ofCenter(step));
            perception.inspectChannelPoint(Vec3d.ofCenter(step.up()));
        }
    }

    private boolean mayOpenPocket(ClientPlayerEntity player, ClientWorld world, BlockPos pocket, BlockPos wall) {
        return player == client.player && world == client.world && pickupRim(player, pocket)
            && wall.equals(PickupPassage.blocker(perception, player.getBlockPos(), pocket))
            && PickupPassage.exit(perception, pocket, p -> clearSheetStep(world, p))
            && !portal.protects(wall) && isSafePassageBlocker(player, world, wall)
            && hasPocketTool(player, perception.getObserved(wall))
            && PickupPassage.stable(perception, world::getBlockState, wall)
            && ObsidianCut.unchanged(perception, world::getBlockState, pocket.up());
    }

    private boolean openPocket(ClientPlayerEntity player, ClientWorld world, BlockPos pocket,
                               java.util.function.BooleanSupplier claim) {
        BlockPos wall = PickupPassage.blocker(perception, player.getBlockPos(), pocket);
        if (wall == null || !claim.getAsBoolean() || !mayOpenPocket(player, world, pocket, wall)) return false;
        route.clear();
        Task owner = active;
        statusText = "clearing pickup headroom at " + wall.toShortString();
        motor.minePassage(wall, () -> active == owner && claim.getAsBoolean() && mayOpenPocket(player, world, pocket, wall));
        return true;
    }

    // The entity ID can veto a stale sighting. It never supplies a new target.
    private boolean stillAtPocket(PickupPassage.Sighting sighting, ClientPlayerEntity player, ClientWorld world) {
        return lowPickup == sighting && world.getEntityById(sighting.id()) instanceof ItemEntity item
            && item.isAlive() && sighting.matches(item.getId(), item.getStack().getItem(), item.getBlockPos())
            && sighting.valid(lastTick, player.getBlockPos(), GuiHands.countItem(player, sighting.item()));
    }

    private void ignoreLowPickup(int id, BlockPos feet, int tick) {
        refusedPockets.entrySet().removeIf(e -> tick - e.getValue().tick() >= 160);
        refusedPockets.put(id, new PickupPassage.Refusal(feet.toImmutable(), tick));
        dropChaseCounts.remove(id);
    }

    private boolean tickLowPickup(ClientPlayerEntity player, ClientWorld world, ItemEntity candidate, int tick) {
        var feet = player.getBlockPos();
        if (candidate != null && isHighValueDrop(candidate.getStack().getItem())
                && PickupPassage.adjacent(feet, candidate.getBlockPos())) {
            var it = candidate.getStack().getItem();
            lowPickup = new PickupPassage.Sighting(candidate.getId(), it, candidate.getBlockPos(),
                GuiHands.countItem(player, it), tick);
        }
        var drop = lowPickup;
        if (drop == null) return false;
        if (ignoredDrops.contains(drop.id()) || !stillAtPocket(drop, player, world)
                || !pickupRim(player, drop.at())) {
            lowPickup = null;
            return candidate != null && candidate.getId() == drop.id();
        }
        int attempts = dropChaseCounts.merge(drop.id(), 1, Integer::sum);
        if (attempts > 64) {
            lowPickup = null;
            ignoreLowPickup(drop.id(), feet, tick);
            route.clear();
            return true;
        }
        var pocket = drop.at();
        inspectPocket(pocket);
        if (openPocket(player, world, pocket, () -> stillAtPocket(drop, player, world))) return true;
        statusText = "checking footing below " + Registries.ITEM.getId(drop.item()).getPath();
        motor.lookAtPoint(Vec3d.ofCenter(pocket), Motor.LookMode.NORMAL);
        if (ObsidianCut.canDescendToCut(perception, feet, pocket, p -> clearSheetStep(world, p),
                p -> ObsidianCut.unchanged(perception, world::getBlockState, p))) {
            route.clear();
            motor.moveToLanding(pocket, false);
            statusText = "stepping down to collect " + Registries.ITEM.getId(drop.item()).getPath();
            return true;
        }
        if (attempts < 9) return true;
        // Do not feed the same refused drop to an unconstrained pathfinder.
        ignoreLowPickup(drop.id(), feet, tick);
        lowPickup = null;
        route.clear();
        return true;
    }

    static Item requestedDrop(Task task) {
        if (task == null || task.kind() != TaskKind.COLLECT_DROPS || task.target() == null) return null;
        String request = FoodRecovery.target(task);
        if (request.isEmpty() || request.equals("drops") || request.equals("any")) return null;
        Identifier id = Identifier.tryParse(request);
        return id == null ? Items.AIR : Registries.ITEM.get(id);
    }

    private void tickCollectDrops(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (changingPlan || settleLoot(active, item -> GuiHands.countItem(player, item), currentTick)) return;
        if (loot.item() == Items.AIR) {
            finishActive("blocked", "unknown dropped item " + active.target(), currentTick);
            return;
        }
        if (activeTicks <= 180 && (collectFloatingBoat(player, currentTick) || pursueLoot(player, world, currentTick)
                || lookAfterDefense(player, currentTick))) return;
        if (activeTicks <= 180 && loot.item() != null && loot.checking(currentTick)) {
            checkLootBearing(player, currentTick);
            statusText = "checking pickup";
            return;
        }
        finishActive("partial", loot.report() + ", no more safe pickups in reach", currentTick);
    }

    private boolean collectingBoat() {
        return active != null && active.kind() == TaskKind.COLLECT_DROPS && loot != null
            && loot.owner == active && loot.item() instanceof BoatItem;
    }

    private boolean collectFloatingBoat(ClientPlayerEntity player, int tick) {
        if (!collectingBoat() || changingPlan || dispatchStopped || !BoatRecovery.safe(player, perception)
                || !player.isOnGround() && !player.isTouchingWater() || route.isMidBridge() || route.isMidPillar()
                || reflexes.flood.near(player.getBlockPos())) return false;
        if (floatingBoat != null && floatingBoat.owner() != active) floatingBoat = null;
        boolean wet = player.isTouchingWater();
        if (wet && floatingBoat == null || floatingBoat != null && tick - floatingBoat.started() >= 24) return false;
        for (var item : perception.visibleDrops()) {
            if (!item.isAlive() || !item.getStack().isOf(loot.item()) || !item.isTouchingWater()
                    || ignoredDrops.contains(item.getId()) || !canPickUp(player, item.getStack())
                    || floatingBoat != null && floatingBoat.id() != item.getId()
                    || behindRetreat(player.getBlockPos(), item.getBlockPos())) continue;
            var bank = floatingBoat == null ? player.getBlockPos() : floatingBoat.bank();
            double inward = floatingBoat == null ? Math.atan2(bank.getZ() + .5 - item.getZ(), bank.getX() + .5 - item.getX())
                : floatingBoat.onward();
            var reach = BoatRecovery.reach(player.getPos(), item.getPos(), bank, inward, wet, this::recoveryCell);
            if (reach == null) continue;
            if (floatingBoat == null) floatingBoat = new FloatingBoat(active, item.getId(), bank, inward, tick);
            loot.sight(loot.item(), item.getId(), item.getPos(), tick, type -> GuiHands.countItem(player, type));
            route.clear();
            if (wet) motor.requestJump();
            if (reach.point() != null) motor.moveToward(reach.point(), false, wet, !reach.enterWater(), false);
            statusText = "reaching for the floating boat";
            return true;
        }
        return false;
    }

    // A sight check does not move toward the shooter or authorize an attack.
    // The last seen Blaze can be over fire or a gap. Check our own stance.
    static Vec3d guardedLook(LootOrder work, Vec3d from, int tick, boolean otherUse, boolean safe,
                             List<CombatPlanner.ThreatInfo> threats) {
        if (otherUse || !safe || work.blaze == null || work.interruptedDrop() != null) return null;
        for (var t : threats) {
            if (t.occluded() && t.kind() == CombatPlanner.ThreatKind.BLAZE) continue;
            if (t.firingLine() || t.blastRisk() || t.tridentRisk() || t.dist() <= 12) return null;
        }
        return work.blaze.lookAfterDefense(from, tick);
    }

    private boolean lookAfterDefense(ClientPlayerEntity player, int tick) {
        if (!player.isOnGround() || player.isTouchingWater() || player.isInLava() || player.isOnFire()
                || player.hasVehicle() || perception.hasIncomingArrow() || changingPlan || dispatchStopped) return false;
        var drop = loot.interruptedDrop();
        Vec3d point;
        if (drop == null && loot.blaze != null) {
            if (loot.owner != active || physicalOrder() != active) return false;
            var feet = perception.walkingFeet(player);
            point = guardedLook(loot, player.getPos(), tick,
                player.isUsingItem() && !player.getActiveItem().isOf(Items.SHIELD),
                !reflexes.flood.near(feet) && LavaSurvey.tread(perception, feet)
                    && LavaSearch.safeColumn(perception, feet), perception.activeThreats(player));
            if (point == null) return false;
        } else {
            if (player.isUsingItem()) return false;
            point = loot.lookAfterDefense(player.getPos(), tick);
            if (point == null || !safeQuarry(player, BlockPos.ofFloored(point))) return false;
        }
        if (drop != null) {
            var refused = refusedPockets.get(drop.id());
            if (ignoredDrops.contains(drop.id()) || refused != null && refused.holds(player.getBlockPos(), tick)
                    || !canPickUp(player, loot.item().getDefaultStack())) return false;
        }
        route.clear();
        motor.lookAtPoint(point, Motor.LookMode.NORMAL);
        statusText = drop != null ? "checking the drop after combat" : "checking the last sighting after combat";
        return true;
    }

    private void checkLootBearing(ClientPlayerEntity player, int tick) {
        if (loot.sawDrop() || activeTicks > 20) return;
        Vec3d point = lootLeads.bearing(loot, player.getPos(), tick);
        int range = loot.enderman == null ? 28 : 56;
        if (point == null && active.pos() != null && active.pos().getSquaredDistance(player.getBlockPos()) <= range * range)
            point = Vec3d.ofCenter(active.pos());
        if (point != null && !behindRetreat(player.getBlockPos(), BlockPos.ofFloored(point)))
            motor.lookAtPoint(point, Motor.LookMode.NORMAL);
    }

    /** Explicit collection and a material hunt use the same pickup and recovery checks. */
    private boolean pursueLoot(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (player.isOnFire() || player.isInLava() || player.hasVehicle() || perception.hasIncomingArrow()) return false;
        ItemEntity drop = findNearbyValuableDrop(player, loot.any() ? 8 : 18);
        if (drop != null) {
            loot.sight(drop.getStack().getItem(), drop.getId(), drop.getPos(), tick, item -> GuiHands.countItem(player, item));
        }
        if (drop == null && loot.interruptedDrop() != null) {
            // Previous stance and support checks cannot authorize movement
            // after defense. Reacquire the stack in sight before a new approach.
            lowPickup = null;
            leafPickup = null;
        } else if (tickLowPickup(player, world, drop, tick) || tickLeafPickup(player, world, drop, tick)) return true;
        if (drop == null) {
            if (dropChaseEntityId != -1) {
                route.clear();
                dropChaseEntityId = -1;
                pursuitGoal = null;
            }
            var last = loot.recent(tick);
            if (last == null || loot.interruptedDrop() != null || ignoredDrops.contains(last.id())) return false;
            BlockPos at = BlockPos.ofFloored(last.position());
            var refused = refusedPockets.get(last.id());
            if (!safeQuarry(player, at) || !canPickUp(player, loot.item().getDefaultStack())
                    || refused != null && refused.holds(player.getBlockPos(), tick)) return false;
            // Do not fetch a hidden entity's current position. Only close a short
            // witnessed lane, otherwise look back and allow the inventory to settle.
            if (player.getPos().distanceTo(last.position()) > .7 && !player.horizontalCollision
                    && dryApproach(player.getBlockPos(), at)) {
                motor.moveToward(last.position(), false, false, false, true);
            } else motor.lookAtPoint(last.position(), Motor.LookMode.NORMAL);
            statusText = "checking the last drop sighting";
            return true;
        }
        if (dropChaseEntityId != drop.getId() || !drop.getBlockPos().equals(pursuitGoal)) {
            route.clear();
            pursuitGoal = drop.getBlockPos().toImmutable();
            dropChaseEntityId = drop.getId();
        }
        int attempts = dropChaseCounts.merge(drop.getId(), 1, Integer::sum);
        if (attempts > 100) {
            ignoreLowPickup(drop.getId(), player.getBlockPos(), tick);
            loot.forgetDrop();
            route.clear();
        } else if (safeDirectPickup(player, drop) && !player.horizontalCollision) {
            route.clear();
            if (player.distanceTo(drop) >= .65) motor.moveToward(drop.getPos(), false, false, false, true);
        } else if (navigateToward(player, Pathfinder.Goal.near(drop.getBlockPos(), .5),
                Pathfinder.Options.surface(0, false), tick) == RouteExecutor.Status.STUCK) {
            ignoreLowPickup(drop.getId(), player.getBlockPos(), tick);
            loot.forgetDrop();
            route.clear();
        }
        statusText = "collecting " + drop.getStack().getItem().getName().getString();
        return true;
    }

    private void resetDropCollection() {
        harvestPickup = null;
        lowPickup = null;
        leafPickup = null;
        dropChaseEntityId = -1;
        clearedThisTask = false;
    }

    /** A safety action can run to its conclusion before foreground dispatch.
     * Settle only its exact active order or the same still-authorized queue head. */
    boolean settleShelter(int tick) {
        Task work = combatOrder();
        if (work == null || work.kind() != TaskKind.BUILD_SHELTER) return false;
        var result = reflexes.shelterRequest.result(work);
        if (result == null) return false;
        if (active == null) active = queue.removeFirst();
        statusText = result.detail();
        finishActive(result.outcome(), result.detail(), tick);
        return true;
    }

    private void tickBuildShelter(ClientPlayerEntity player, int currentTick) {
        if (settleShelter(currentTick)) return;
        if (!player.isOnGround() && !player.isTouchingWater()) {
            statusText = "waiting for shelter footing";
            return;
        }
        if (Motor.countShelterBlocks(player) <= 0) {
            finishActive("failed", "no shelter blocks carried", currentTick);
        } else if (!reflexes.shelterWarranted(player)) {
            finishActive("partial", "shelter no longer warranted here", currentTick);
        } else {
            // Admission belongs to the reflex, including on the first safe tick
            // after a fall. Waiting for that check is not a construction receipt.
            statusText = "checking shelter opportunity";
        }
    }

    // ===================== COMPOSABLE V3 SURVIVAL PRIMITIVES =====================

    /** Mine ANY observed block matching active.target() (obsidian, gold_ore, ancient_debris, netherrack, sand, etc.). */
    /** A clearance order names one witnessed obstruction. Stock and adjacent
     * drops cannot establish that the specified cell is actually open. */
    private void tickClearBlock(ClientPlayerEntity player, ClientWorld world, int tick) {
        BlockPos at = active.pos();
        if (at == null || player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(at)) > 5.4 * 5.4) {
            finishActive("blocked", "get within reach of the named obstruction", tick);
            return;
        }
        String result = TaskPolicy.clearance(active, perception.getObserved(at),
            perception.witnessedSince(at, tick - Math.min(20, activeTicks)));
        if ("blocked".equals(result)) {
            finishActive("blocked", "named obstruction changed at " + at.toShortString(), tick);
            return;
        }
        if (placementClearance.workingAt(at)
                || "cut".equals(result) && PlacementClearance.candidate(at, perception.getObserved(at))) {
            var owner = active;
            var action = placementClearance.tick(player, world, perception, motor, route, at, tick, true,
                p -> active == owner && !changingPlan && "cut".equals(TaskPolicy.clearance(owner, perception.getObserved(at),
                        perception.witnessedSince(at, tick - 20)))
                    && canMineNow(player) && !oreThreatened(player.getBlockPos(), p)
                    && !portal.protects(p) && !camp.owns(p) && !reflexes.flood.protects(p));
            if (action == null) finishActive("completed", "observed air at " + at.toShortString(), tick);
            else if (action.blocked()) finishActive("blocked", action.detail(), tick);
            else statusText = action.detail();
            return;
        }
        if ("checking".equals(result) && activeTicks <= 30) {
            var point = Vec3d.ofCenter(at);
            motor.lookAtPoint(point, Motor.LookMode.FINE);
            perception.inspectWaterline(point);
            statusText = "checking clearance at " + at.toShortString();
            return;
        }
        if ("clear".equals(result)) {
            if (at.equals(motor.lastBrokenBlock()) && tick - motor.lastBrokenTick() < 4) {
                statusText = "confirming the open cell";
                return;
            }
            finishActive("completed", "observed air at " + at.toShortString(), tick);
            return;
        }
        if (!"cut".equals(result) || !canMineNow(player) || !isSafePassageBlocker(player, world, at)
                || portal.protects(at) || oreThreatened(player.getBlockPos(), at) || activeTicks > 120) {
            finishActive("blocked", "cannot safely remove the named obstruction at " + at.toShortString(), tick);
            return;
        }
        motor.mineBlock(at, false);
        statusText = "clearing " + active.target() + " at " + at.toShortString();
    }

    private boolean obsidianTask() {
        if (active == null || active.kind() != TaskKind.GATHER_BLOCK || active.target() == null) return false;
        String item = VanillaRecipeCatalog.stripNamespace(active.target());
        return item.equals("obsidian") || item.equals("crying_obsidian");
    }

    private void rejectObsidian(BlockPos pos, ClientPlayerEntity player, int tick) {
        if (pos == null) return;
        obsidianCut.reject(pos, player.getBlockPos(), ObsidianCut.protection(perception, pos), tick);
        minePursuit.decline(pos);
        activeTargetBlock = null;
        miningFace.abandonTarget();
        route.clear();
    }

    private boolean clearSheetStep(ClientWorld world, BlockPos feet) {
        return !reflexes.flood.protects(feet) && !oreThreatened(client.player.getBlockPos(), feet)
            && ObsidianCut.unchanged(perception, world::getBlockState, feet)
            && ObsidianCut.unchanged(perception, world::getBlockState, feet.down())
            && ObsidianCut.unchanged(perception, world::getBlockState, feet.up());
    }

    private boolean canWade(ClientPlayerEntity player, ClientWorld world, BlockPos cut) {
        var feet = player.getBlockPos();
        return player.isOnGround() && player.isTouchingWater() && !player.isSubmergedInWater() && !player.isInLava()
            && !player.isOnFire() && player.getAir() >= 280 && player.getHealth() >= 14 && player.hurtTime == 0
            && !perception.hasIncomingArrow() && perception.visibleHostiles().isEmpty()
            && ObsidianCut.landing(perception, feet) && clearSheetStep(world, feet)
            && (Pathfinder.dry(perception.getObserved(feet))
                || ObsidianCut.sheetStep(perception, feet, cut, true, p -> clearSheetStep(world, p)) != null);
    }

    private boolean readyForObsidian(ClientPlayerEntity player, ClientWorld world, BlockPos pos) {
        var feet = player.getBlockPos();
        if (portal.protects(pos) || reflexes.flood.protects(pos) || oreThreatened(feet, pos)
                || MiningFace.supports(player.getBoundingBox(), pos) || !clearSheetStep(world, feet)
                || !ObsidianCut.liveCover(perception, world::getBlockState, pos)) return false;
        if (canMineNow(player)) return ObsidianCut.stance(perception, pos, feet, false, false,
            p -> ObsidianCut.unchanged(perception, world::getBlockState, p));
        return canWade(player, world, pos) && ObsidianCut.balanced(feet, player.getPos(), player.getVelocity())
            && ObsidianCut.wetStance(perception, pos, feet, p -> clearSheetStep(world, p));
    }

    private void tickGatherBlock(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        String target = active.target() == null ? "" : active.target().trim().toLowerCase();
        String cleanTarget = VanillaRecipeCatalog.stripNamespace(target);
        if (TrunkAccess.aggregate(cleanTarget)) {
            tickGatherWood(player, world, currentTick);
            return;
        }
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
        boolean obsidian = cleanTarget.equals("obsidian") || cleanTarget.equals("crying_obsidian");
        boolean hard = obsidian || cleanTarget.equals("ancient_debris") || cleanTarget.equals("debris");
        if (hard && bestPickaxeTier(player) < 4) {
            finishActive("failed", "need diamond_pickaxe to mine " + cleanTarget, currentTick);
            return;
        }
        if (obsidian && activeTargetBlock == null && active.pos() != null
                && ObsidianCut.distant(player.getBlockPos(), active.pos()) && !portal.protects(active.pos())
                && !blacklistedTargets.contains(active.pos()) && !minePursuit.declined(active.pos())
                && !obsidianCut.exhausted(active.pos(), player.getBlockPos(),
                    ObsidianCut.protection(perception, active.pos()), currentTick)
                && (perception.getObserved(active.pos()) == null
                    || matchesGatherTarget(perception.getObserved(active.pos()), cleanTarget))) {
            approachObsidian(player, active.pos(), false, currentTick);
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
                    if (!obsidian && candidate.equals(requested)) {
                        activeTargetBlock = candidate;
                        break;
                    }
                    double score = candidate.getSquaredDistance(player.getBlockPos());
                    if (obsidian) {
                        var cover = ObsidianCut.protection(perception, candidate);
                        if (obsidianCut.exhausted(candidate, player.getBlockPos(), cover, currentTick)
                                || oreThreatened(player.getBlockPos(), candidate)) continue;
                        if (candidate.equals(requested)) score -= 2;
                        if (obsidianCut.missedNearby(candidate, cleanTarget.equals("obsidian") ? Items.OBSIDIAN : Items.CRYING_OBSIDIAN,
                                have, currentTick) && !candidate.up().equals(pouredWater)
                                && !Perception.isSolidSupport(perception.getObserved(candidate.down()))) continue;
                        if (ObsidianCut.stance(perception, candidate, player.getBlockPos(), false, false)) score -= 12;
                        if (cover == ObsidianCut.Protection.POUR) score += 8;
                        if (cover == ObsidianCut.Protection.INSPECT) score += 5;
                        if (ObsidianCut.wetStance(perception, candidate, player.getBlockPos(), p -> clearSheetStep(world, p))) score -= 8;
                    }
                    if (MiningFace.supports(player.getBoundingBox(), candidate)) score += 32;
                    if (miningFace.last() != null && candidate.getSquaredDistance(miningFace.last()) <= 3) score -= 6;
                    if (score < best) {
                        best = score;
                        activeTargetBlock = candidate;
                    }
                }
            }
            if (obsidian && (activeTargetBlock == null || requested == null
                    && ObsidianCut.distant(player.getBlockPos(), activeTargetBlock))) {
                // A new pour takes time to spread. Give the observed shore one
                // short inspection before leaving for an older, distant patch.
                var spot = pouredWater != null && !ObsidianCut.distant(player.getBlockPos(), pouredWater)
                    ? pouredWater.down() : requested;
                if (spot != null && !ObsidianCut.distant(player.getBlockPos(), spot) && !portal.protects(spot)
                        && player.isOnGround() && !oreThreatened(player.getBlockPos(), spot)
                        && obsidianCut.inspectSheet(spot, currentTick)) {
                    activeTargetBlock = null;
                    motor.lookAtPoint(Vec3d.ofCenter(spot), Motor.LookMode.NORMAL);
                    perception.inspectLavaRim(spot, currentTick % 12);
                    statusText = "checking the cooled surface for " + cleanTarget;
                    return;
                }
            }
            if (activeTargetBlock == null) {
                if (obsidian && !minePursuit.canSearchElsewhere(requested)) {
                    finishActive(have > 0 ? "partial" : "blocked", "no remaining protected approach to "
                        + cleanTarget + ", carrying " + have, currentTick);
                    return;
                }
                if (!minePursuit.canSearchElsewhere(requested)) inspectMineSite(player, world, currentTick);
                else exploreForResources(player, world, currentTick, "searching for " + target);
                return;
            }
            minePursuit.focus(activeTargetBlock, player.getBlockPos());
            route.clear();
        }
        BlockPos pos = activeTargetBlock;
        if (obsidian) {
            if (!prepareObsidian(player, world, pos, currentTick)) return;
        } else if (!canMineNow(player) || MiningFace.supports(player.getBoundingBox(), pos) || !canAimAt(player, pos)) {
            approachMine(player, world, pos, false, currentTick);
            return;
        }
        BlockState state = world.getBlockState(pos);
        if (!matchesGatherTarget(state, cleanTarget) || !state.getFluidState().isEmpty()
                || Perception.isUnbreakable(state) || Perception.isHazardBlock(state)) {
            abandonMineTarget(pos);
            return;
        }
        if (obsidian) {
            Item drop = state.getBlock().asItem();
            if (!roomForOre(player, drop)) {
                if (!startWorkspaceClear(player, currentTick)) finishActive("blocked", "no room for " + cleanTarget, currentTick);
                return;
            }
            obsidianCut.begin(pos, drop, have, currentTick);
        }
        strikeMineCut(player, pos, miningKind(state), pos, state, "mining " + cleanTarget);
    }

    private void approachObsidian(ClientPlayerEntity player, BlockPos target, boolean pouring, int tick) {
        BlockPos feet = player.getBlockPos();
        ClientWorld world = client.world;
        double distance = feet.getSquaredDistance(target);
        boolean distant = ObsidianCut.distant(feet, target);
        if (distance > 64 * 64 || !minePursuit.advance(target, player.isOnGround() ? feet : null, route.blocksBrokenCount(), tick)) {
            rejectObsidian(target, player, tick);
            finishActive("partial", "no safe approach to " + active.target() + "; still " + Math.round(Math.sqrt(distance)) + "m away", tick);
            return;
        }
        if (!pouring && !distant && feet.getY() == target.getY() + 1 && player.isOnGround()
                && player.getHealth() >= 14 && player.hurtTime == 0 && !player.isOnFire()
                && perception.visibleHostiles().isEmpty() && !perception.hasIncomingArrow()
                && ObsidianCut.protection(perception, target) == ObsidianCut.Protection.CUT_READY) {
            BlockPos step = ObsidianCut.sheetStep(perception, feet, target, false, p -> clearSheetStep(world, p));
            if (step != null) {
                route.clear();
                motor.lookAtPoint(Vec3d.ofCenter(target), Motor.LookMode.NORMAL);
                moveOnSheet(player, step);
                statusText = "moving beside covered " + active.target();
                return;
            }
        }
        if (player.isTouchingWater() && !Pathfinder.dry(perception.getObserved(feet))) {
            var exit = ObsidianCut.sheetStep(perception, feet, target, true, p -> clearSheetStep(world, p));
            if (exit != null) {
                route.clear();
                moveOnSheet(player, exit);
                statusText = "returning to the dry bank beside " + active.target();
                return;
            }
        }
        if (minePursuit.scanning(tick)) {
            lookForOrePassage(player, target, tick);
            return;
        }
        if (!route.hasPlan() && scaffoldCount(player) < 2 && stagePassageBlocks(player, tick)) return;
        var goal = ObsidianCut.bounded(ObsidianCut.approach(perception, minePursuit, feet, target, pouring),
            feet, target, portal::protects);
        var options = !distant ? Pathfinder.Options.access(Math.min(3, scaffoldCount(player)))
            : minePursuit.retrying() ? Pathfinder.Options.passage(scaffoldCount(player))
            : Pathfinder.Options.travel(scaffoldCount(player), false);
        var result = navigateToward(player, goal, options, tick);
        statusText = "approaching a pickup ledge for " + active.target();
        if (result == RouteExecutor.Status.COMPLETE) {
            route.clear();
            if (!distant && player.isOnGround() && goal.isSatisfied(feet.getX(), feet.getY(), feet.getZ())) {
                if (MiningFace.supports(player.getBoundingBox(), target)) {
                    motor.moveToward(Vec3d.ofBottomCenter(feet), false, false, true, false);
                } else if (!minePursuit.anotherStance(feet)) rejectObsidian(target, player, tick);
            }
        } else if (result == RouteExecutor.Status.STUCK) {
            route.clear();
            if (minePursuit.retry(tick)) lookForOrePassage(player, target, tick);
            else {
                rejectObsidian(target, player, tick);
                if (distant) finishActive("partial", "no safe route to the observed " + active.target()
                    + "; still " + Math.round(Math.sqrt(distance)) + "m away", tick);
            }
        }
    }

    private void moveOnSheet(ClientPlayerEntity player, BlockPos step) {
        var shift = Vec3d.ofBottomCenter(step).subtract(player.getPos()).subtract(player.getVelocity().multiply(2));
        if (shift.horizontalLengthSquared() > .005)
            motor.moveRelativeToYaw(shift.x, shift.z, false, step.getY() > player.getBlockY());
    }

    private boolean prepareObsidian(ClientPlayerEntity player, ClientWorld world, BlockPos pos, int tick) {
        var cover = ObsidianCut.protection(perception, pos);
        if (portal.protects(pos) || cover == ObsidianCut.Protection.UNSAFE || oreThreatened(player.getBlockPos(), pos)) {
            rejectObsidian(pos, player, tick);
            return false;
        }
        boolean pour = cover == ObsidianCut.Protection.POUR;
        BlockPos feet = player.getBlockPos();
        if (cover == ObsidianCut.Protection.CUT_READY && pickupRim(player, pos) && canAimAt(player, pos)) {
            inspectPocket(pos);
            if (openPocket(player, world, pos, () -> pos.equals(activeTargetBlock) && obsidianTask()
                    && ObsidianCut.unchanged(perception, world::getBlockState, pos)
                    && ObsidianCut.protection(perception, pos) == ObsidianCut.Protection.CUT_READY)) return false;
        }
        boolean dry = canMineNow(player) && ObsidianCut.stance(perception, pos, feet, pour, false);
        boolean wet = !dry && canWade(player, world, pos)
            && ObsidianCut.wetStance(perception, pos, feet, p -> clearSheetStep(world, p));
        if (wet && !ObsidianCut.balanced(feet, player.getPos(), player.getVelocity())) {
            moveOnSheet(player, feet);
            statusText = "steadying beside covered " + active.target();
            return false;
        }
        if (!dry && !wet || MiningFace.supports(player.getBoundingBox(), pos) || !canAimAt(player, pos)) {
            approachObsidian(player, pos, pour, tick);
            return false;
        }
        route.clear();
        if (cover == ObsidianCut.Protection.CUT_READY) {
            if (readyForObsidian(player, world, pos)) {
                if (wet) moveOnSheet(player, feet);
                return true;
            }
            // A receding sheet can expose the next cut between optical sweeps.
            cover = ObsidianCut.Protection.INSPECT;
        }
        if (cover == ObsidianCut.Protection.INSPECT) {
            Vec3d view = Vec3d.ofCenter(ObsidianCut.inspectionCell(perception, pos));
            motor.lookAtPoint(view, Motor.LookMode.NORMAL);
            perception.inspectChannelPoint(view);
            statusText = "checking water cover above " + active.target();
            if (!minePursuit.inspect()) rejectObsidian(pos, player, tick);
            return false;
        }
        if (GuiHands.countItem(player, Items.WATER_BUCKET) == 0 || world.getDimension().ultrawarm()) {
            finishActive("blocked", "need water cover before cutting over lava", tick);
            return false;
        }
        if (!ensureToolInHotbar(player, stack -> stack.isOf(Items.WATER_BUCKET))) return false;
        statusText = "covering the cut with water from a dry ledge";
        if (!minePursuit.inspect()) rejectObsidian(pos, player, tick);
        else pourBucket(player, world, Items.WATER_BUCKET, pos.up(), tick);
        return false;
    }

    private void observeCutDrop(int tick) {
        for (var drop : perception.visibleDrops()) {
            if (!drop.isAlive()) continue;
            Vec3d prior = obsidianCut.aim();
            obsidianCut.observe(drop.getStack().getItem(), drop.getId(), drop.getPos(), drop.getBoundingBox(), tick);
            if (tracer != null && !BlockPos.ofFloored(prior).equals(BlockPos.ofFloored(obsidianCut.aim())))
                tracer.event("cut_drop", "pos", BlockPos.ofFloored(obsidianCut.aim()).toShortString(),
                    "from", obsidianCut.block().toShortString());
        }
    }

    private void recoverObsidian(ClientPlayerEntity player, ClientWorld world, int tick) {
        BlockPos cut = obsidianCut.block();
        int have = GuiHands.countItem(player, obsidianCut.item());
        boolean collected = obsidianCut.collected(have);
        if (player.isSubmergedInWater() || player.getAir() < 280 || player.isInLava() || player.isOnFire()
                || player.hurtTime > 0 || player.getHealth() < 12 || perception.hasIncomingArrow()
                || !perception.visibleHostiles().isEmpty() || reflexes.flood.protects(cut)
                || player.isTouchingWater() && !canWade(player, world, cut)
                || !obsidianCut.committed(tick)) {
            finishActive(collected && have >= active.count() ? "completed" : "partial",
                collected ? "collected " + have + " " + active.target() : "cut " + active.target()
                    + " but no safe pickup confirmed; change approach", tick);
            return;
        }
        if (pendingUse != null) {
            checkItemUse(player, world, "bucket", tick);
            return;
        }
        observeCutDrop(tick);
        if (changingPlan && obsidianCut.drifted() && player.isOnGround() && !player.isTouchingWater()) {
            finishActive(collected && have >= active.count() ? "completed" : "replaced",
                "releasing the bank after the water retreat", tick);
            return;
        }
        // Watch the floor from the dry rim before going after the item. On
        // a sealed cut removing our own water prevents it fighting the pickup.
        if (ObsidianCut.sameCover(cut, pouredWater, active == miningWaterOwner) && obsidianCut.age(tick) < 70
                && GuiHands.countItem(player, Items.BUCKET) > 0) {
            statusText = "letting the water cool the opening";
            if (obsidianCut.age(tick) < 10) {
                var floor = Vec3d.ofBottomCenter(cut).add(0, -.05, 0);
                motor.lookAtPoint(floor, Motor.LookMode.FINE);
                perception.inspectChannelPoint(floor);
                return;
            }
            var contact = collected || ObsidianCut.sealedCut(perception, cut, world::getBlockState)
                ? waterContact(player, world, player.getEyePos(), pouredWater) : null;
            if (contact != null) {
                if (!ensureToolInHotbar(player, stack -> stack.isOf(Items.BUCKET))) return;
                motor.lookAtPoint(contact.point(), Motor.LookMode.FINE);
                int buckets = GuiHands.countItem(player, Items.BUCKET);
                int water = GuiHands.countItem(player, Items.WATER_BUCKET);
                if (motor.useBucket(motor.findHotbarItem(Items.BUCKET), pouredWater)) {
                    pendingUse = new ItemUse(Items.BUCKET, buckets, 0, -1, Items.WATER_BUCKET, water, pouredWater, tick);
                }
                statusText = "reclaiming water above the cut";
                return;
            }
        }
        if (collected) {
            blacklistedTargets.add(cut);
            activeTargetBlock = null;
            obsidianCut.clear();
            route.clear();
            if (have >= active.count()) finishActive("completed", "gathered " + have + " " + active.target(), tick);
            else statusText = "collected " + have + " " + active.target();
            return;
        }
        Vec3d aim = obsidianCut.aim();
        if (obsidianCut.drifted()) {
            followDriftingDrop(player, world, tick, have);
            return;
        }
        BlockPos landing = BlockPos.ofFloored(aim).equals(cut.down()) ? cut.down() : cut;
        if (obsidianCut.stillInCut() && obsidianCut.age(tick) >= 3 && pickupRim(player, landing)) {
            inspectPocket(landing);
            if (openPocket(player, world, landing, () -> obsidianCut.pending() && cut.equals(obsidianCut.block())
                    && obsidianCut.stillInCut() && !obsidianCut.collected(GuiHands.countItem(player, obsidianCut.item())))) return;
        }
        // Aiming at the item from directly above can turn the camera through
        // half a revolution during the last metre of the fall.
        if (player.getPos().subtract(aim).horizontalLengthSquared() >= .65 * .65)
            motor.lookAtPoint(aim, Motor.LookMode.NORMAL);
        perception.inspectChannelPoint(Vec3d.ofCenter(cut.down()));
        statusText = "retrieving " + active.target() + " from the cut";
        if (obsidianCut.age(tick) < 5 || !player.isOnGround() && !player.isTouchingWater()) return;
        BlockPos feet = player.getBlockPos();
        if (canMineNow(player) && BlockPos.ofFloored(aim).equals(landing)
                && ObsidianCut.canDescendToCut(perception, feet, landing, p -> clearSheetStep(world, p),
                    p -> ObsidianCut.unchanged(perception, world::getBlockState, p))) {
            statusText = "stepping down to collect " + active.target();
            motor.moveToLanding(landing, false);
            return;
        }
        BlockPos next = ObsidianCut.pickupStep(perception, feet, aim);
        if (!player.isTouchingWater() && player.isOnGround()
                && obsidianCut.draining(tick, perception.getObserved(next))) {
            // Moving onto an active sheet triggers the swimming controller.
            // Track the drop from the dry ledge until this tread has drained.
            statusText = "watching the drop as the water recedes";
            perception.inspectChannelPoint(Vec3d.ofCenter(next));
            return;
        }
        if (next.equals(feet) && player.isOnGround() && dryMiningRim(feet)) {
            Vec3d edge = ObsidianCut.contactPoint(feet, aim);
            if (edge.squaredDistanceTo(player.getPos()) > .025) motor.moveToward(edge, false, false, true, false);
            return;
        }
        if (!next.equals(feet) && !next.down().equals(cut) && clearSheetStep(world, next)
                && (Pathfinder.dry(perception.getObserved(next))
                    || ObsidianCut.sheetStep(perception, next, cut, true, p -> clearSheetStep(world, p)) != null)) {
            if (player.isTouchingWater() || !Pathfinder.dry(perception.getObserved(next))) moveOnSheet(player, next);
            else if (next.getY() < feet.getY()) motor.moveToLanding(next, false);
            else motor.moveToward(Vec3d.ofBottomCenter(next), false, false, false, false);
        } else if (player.isTouchingWater() && ObsidianCut.landing(perception, feet)) {
            moveOnSheet(player, feet);
        }
    }

    static boolean stageDriftLanding(RouteExecutor route, Pathfinder.Plan drop, int tick) {
        route.memory().expire(tick);
        if (route.memory().blocks(drop.steps().getFirst())) return false;
        if (route.currentPlan() != drop) route.setPlan(drop);
        return true;
    }

    private void followDriftingDrop(ClientPlayerEntity player, ClientWorld world, int tick, int have) {
        if (shoreExit.active() || player.hasVehicle()) return;
        var feet = player.getBlockPos();
        var prior = obsidianCut.descent();
        if (!player.isOnGround()) {
            // Once airborne only the landing owns steering. Do not look
            // back to the moving item before the feet are supported.
            if (!player.isTouchingWater() && prior != null && route.currentPlan() == prior)
                route.tick(tick, false);
            return;
        }
        if (player.isTouchingWater()) {
            // Only the checked retreat may steer on a wet sheet.
            var exit = ObsidianCut.sheetStep(perception, feet, obsidianCut.block(), true, p -> clearSheetStep(world, p));
            if (exit != null) moveOnSheet(player, exit);
            statusText = "returning to the dry bank";
            return;
        }
        var aim = obsidianCut.aim();
        var held = obsidianCut.heldRim(player.getBoundingBox());
        var next = obsidianCut.followDrift(perception, player.getPos(), player.getBoundingBox(), tick, have,
            canMineNow(player), p -> clearSheetStep(world, p),
            p -> ObsidianCut.unchanged(perception, world::getBlockState, p));
        var drop = obsidianCut.descent();
        if (prior != null && prior != drop && route.currentPlan() == prior) route.clear();
        if (next != null && drop != null) {
            // Use the ordinary live landing checks, turn and guarded keys.
            // A second camera goal toward the item can cancel this turn.
            if (stageDriftLanding(route, drop, tick)) {
                statusText = "stepping down toward the drifting stack";
                if (route.tick(tick, false) == RouteExecutor.Status.RUNNING) return;
            }
            next = null;
        }
        if (next == null && (drop != null || held != null)) {
            // No current pickup authorization. Brace on the actual support
            // and recover the rim when the intended landing is no longer safe.
            motor.requestSneak();
            var rim = held != null ? held : obsidianCut.heldRim(player.getBoundingBox());
            if (rim != null && !feet.equals(rim) && ObsidianCut.landing(perception, rim)
                    && Pathfinder.dry(perception.getObserved(rim)) && clearSheetStep(world, rim))
                motor.moveToward(Vec3d.ofBottomCenter(rim), false, false, true, false);
        }
        if (player.getPos().subtract(aim).horizontalLengthSquared() >= .65 * .65)
            motor.lookAtPoint(aim, Motor.LookMode.NORMAL);
        if (next == null) {
            statusText = "checking for a dry way to the drop";
            perception.inspectChannelPoint(aim.add(0, -.2, 0));
            return;
        }
        statusText = "collecting " + active.target() + " from the bank";
        if (next.equals(feet)) {
            if (obsidianCut.touching(player.getBoundingBox())) return;
            var point = ObsidianCut.contactPoint(feet, aim);
            motor.moveToward(point, false, false, true, false);
            return;
        }
        var point = ObsidianCut.walkPoint(player.getPos(), next);
        motor.moveToward(point, false, false, false, false);
    }

    static Perception.OreKind gatherOreKind(String target) {
        return switch (target) {
            case "iron", "iron_ore", "deepslate_iron_ore", "raw_iron" -> Perception.OreKind.IRON;
            case "coal", "coal_ore", "deepslate_coal_ore" -> Perception.OreKind.COAL;
            case "diamond", "diamond_ore", "deepslate_diamond_ore" -> Perception.OreKind.DIAMOND;
            default -> null;
        };
    }

    static Item gatheredOreDrop(String target) {
        Perception.OreKind ore = gatherOreKind(target);
        if (ore != null) return OreRecovery.drop(miningKind(ore));
        return switch (target) {
            case "gold", "gold_ore", "deepslate_gold_ore", "raw_gold" -> Items.RAW_GOLD;
            case "nether_gold_ore" -> Items.GOLD_NUGGET;
            case "copper", "copper_ore", "deepslate_copper_ore", "raw_copper" -> Items.RAW_COPPER;
            case "redstone", "redstone_ore", "deepslate_redstone_ore" -> Items.REDSTONE;
            case "lapis", "lapis_ore", "deepslate_lapis_ore" -> Items.LAPIS_LAZULI;
            case "quartz", "nether_quartz_ore" -> Items.QUARTZ;
            case "emerald", "emerald_ore", "deepslate_emerald_ore" -> Items.EMERALD;
            default -> null;
        };
    }

    private static boolean isHardBlock(BlockState st) {
        return st != null && (st.isOf(Blocks.OBSIDIAN) || st.isOf(Blocks.CRYING_OBSIDIAN) || st.isOf(Blocks.ANCIENT_DEBRIS));
    }

    static boolean matchesGatherTarget(BlockState st, String target) {
        if (st == null) return false;
        if (TrunkAccess.exact(target)) return Registries.BLOCK.getId(st.getBlock()).getPath().equals(target);
        // The Nether ore pays nuggets. Mining it cannot satisfy a raw gold order.
        if (st.isOf(Blocks.NETHER_GOLD_ORE)) return target.equals("nether_gold_ore");
        if (target.equals("raw_copper")) return st.isOf(Blocks.COPPER_ORE) || st.isOf(Blocks.DEEPSLATE_COPPER_ORE);
        if (target.equals("emerald")) return st.isOf(Blocks.EMERALD_ORE) || st.isOf(Blocks.DEEPSLATE_EMERALD_ORE);
        // Crying obsidian is not an interchangeable portal building block.
        return target.equals("obsidian") ? st.isOf(Blocks.OBSIDIAN) : Perception.matchesBlockTarget(st, target);
    }

    /** The journey stays in place. A fresh sighting may justify one short,
     * walk-only detour. A remembered position can justify only a look. */
    private boolean tickEncounter(ClientPlayerEntity player, int tick) {
        var claim = encounters.claim();
        if (mustFinishAction(tick) || player.isUsingItem() || player.hasVehicle() || !inventorySettled()
                || player.isOnFire() || player.isTouchingWater() || player.isInLava() || perception.hasIncomingArrow())
            return false;
        if (encounters.checkingGain()) {
            releaseEncounterRoute();
            statusText = "confirming encounter pickup";
            encounters.acting(tick);
            return true;
        }
        if (!encounters.canCollect(physicalOrder(), player.getPos(), tick)) {
            releaseEncounterRoute();
            return false;
        }
        var drop = claim.recent(tick);
        if (drop != null && drop.tick() == tick) {
            BlockPos dest = BlockPos.ofFloored(drop.position());
            if (safeQuarry(player, dest) && !behindRetreat(player.getBlockPos(), dest)
                    && canPickUp(player, claim.item().getDefaultStack())) {
                statusText = "collecting encounter loot";
                if (!player.horizontalCollision && dryApproach(player.getBlockPos(), dest)) {
                    releaseEncounterRoute();
                    if (player.getPos().distanceTo(drop.position()) >= .65)
                        motor.moveToward(drop.position(), false, false, false, true);
                    encounters.acting(tick);
                    return true;
                }
                return approachEncounter(player, dest, tick);
            }
            releaseEncounterRoute();
            return false;
        }
        var mob = encounters.visible(perception, player.getPos());
        if (mob == null || encounters.settling()) {
            releaseEncounterRoute();
            var point = claim.lookAfterDefense(player.getPos(), tick);
            if (point == null && !encounters.settling() && claim.pursuit.committed(tick))
                point = claim.pursuit.lastSeen().add(0, .35, 0);
            if (point == null && drop != null && claim.interruptedDrop() == null) point = drop.position();
            if (point == null || !safeQuarry(player, BlockPos.ofFloored(point))) return false;
            motor.lookAtPoint(point, Motor.LookMode.NORMAL);
            encounters.acting(tick);
            statusText = "checking last encounter sighting";
            return true;
        }
        if (!encounters.permits(claim.owner, mob, player, perception, tick)) return false;
        double reach = Motor.distanceToBox(player.getEyePos(), mob.getBoundingBox());
        if (!claim.pursuit.closing(reach, tick)) {
            encounters.stop("no progress against target", tick);
            releaseEncounterRoute();
            return false;
        }
        encounters.acting(tick);
        if (mob instanceof EndermanEntity enderman && tickEnderman(player, enderman, reach, tick, claim)) return true;
        statusText = "approaching " + claim.owner.target();
        var target = claim.enderman != null ? mob.getBlockPos() : Encounter.landing(perception, mob.getBlockPos());
        return target != null && approachEncounter(player, target, tick);
    }

    private boolean approachEncounter(ClientPlayerEntity player, BlockPos dest, int tick) {
        if (encounterRoute == null || encounterRoute != route.currentPlan() || !dest.equals(encounterRoute.bestNode())) {
            var walk = encounters.walk(pathfinder, perception, player.getBlockPos(), dest);
            if (walk == null) {
                releaseEncounterRoute();
                encounters.refusedWalk("no witnessed approach", tick);
                return false;
            }
            encounterRoute = walk;
            route.setPlan(walk);
        }
        encounters.acting(tick);
        var status = route.tick(tick, false);
        if (status == RouteExecutor.Status.INVALIDATED || status == RouteExecutor.Status.STUCK) {
            releaseEncounterRoute();
            encounters.refusedWalk("encounter approach blocked", tick);
        }
        return true;
    }

    private boolean quietForSpawner(ClientPlayerEntity player, int tick) {
        if (player.hurtTime > 0 || tick - perception.lastAttackTick() <= 24 || perception.hasIncomingArrow()) return false;
        for (var t : perception.activeThreats(player)) {
            if (t.occluded() && t.memoryAgeTicks() > 24) continue;
            if (t.tridentRisk() || t.blastRisk() || t.dist() <= 10 || t.firingLine() && t.rangedDrawing()) return false;
        }
        return true;
    }

    private boolean mayOpenSpawnerStep(Task owner, ClientPlayerEntity player, ClientWorld world,
                                       BlazeAccess.Opening step, int tick) {
        if (active != owner || physicalOrder() != owner || loot == null || loot.owner != owner
                || loot.blaze == null || !loot.blaze.atSite(tick) || world != client.world || player != client.player
                || world.getRegistryKey() != World.NETHER || !player.isAlive() || player.isOnFire() || player.hasVehicle()
                || player.isUsingItem() || !canMineNow(player) || !inventorySettled() || !quietForSpawner(player, tick)
                || !step.from().equals(perception.walkingFeet(player))
                || !BlazeHunt.knownSite(perception, step.from(), owner.pos())
                || !BlazeHunt.equipped(reflexes.combatStance(), player.getHealth(), player.getHungerManager().getFoodLevel(),
                    Motor.bestHotbarWeaponScore(player), Motor.isShieldReady(player))) return false;
        var cut = step.first();
        var state = perception.getObserved(cut);
        var live = LavaBreach.sight(client, perception);
        var support = live.apply(step.to().down());
        return BlazeAccess.terrain(state) && Double.isFinite(BlazeAccess.price(player.getInventory(), state))
            && !portal.protects(cut) && !reflexes.flood.near(step.to()) && Perception.isSolidSupport(support)
            && support == perception.getObserved(step.to().down()) && isSafePassageBlocker(player, world, cut)
            && !LavaBreach.exposes(step.from(), cut, step.from().down(), live, true, false);
    }

    private boolean returnToSpawner(ClientPlayerEntity player, ClientWorld world, int tick) {
        var hunt = loot.blaze;
        var site = active.pos();
        var feet = perception.walkingFeet(player);
        if (hunt == null || !hunt.atSite(tick) || world.getRegistryKey() != World.NETHER
                || !BlazeHunt.knownSite(perception, feet, site) || physicalOrder() != active
                || player.isOnFire() || player.isTouchingWater() || player.hasVehicle()
                || perception.hasIncomingArrow() || reflexes.flood.near(site)
                || !BlazeHunt.equipped(reflexes.combatStance(), player.getHealth(), player.getHungerManager().getFoodLevel(),
                    Motor.bestHotbarWeaponScore(player), Motor.isShieldReady(player))) return false;
        boolean walking = hunt.approach != null && route.currentPlan() == hunt.approach && route.hasPlan();
        if (player.isOnGround() && !route.overLanding(player.getBlockPos())) {
            if (BlazeAccess.canWatch(perception, feet, site)) {
                if (!hunt.watch(tick)) return false;
                route.clear();
                hunt.approach = null;
                motor.lookAtPoint(Vec3d.ofCenter(site), Motor.LookMode.NORMAL);
                statusText = "watching the observed spawner for blazes";
                return true;
            }
            if (behindRetreat(feet, site) && !quietForSpawner(player, tick)) return false;
            if (!walking) {
                hunt.approach = BlazeAccess.walk(pathfinder, perception, feet, site, true);
                if (hunt.approach == null) {
                    if (!quietForSpawner(player, tick)) return false;
                    var step = hunt.access.opening(perception, feet, site,
                        state -> BlazeAccess.price(player.getInventory(), state),
                        p -> safeMineSite(player, p) && !portal.protects(p));
                    if (step == null) {
                        var unknown = hunt.access.inspect(perception, feet, site);
                        if (unknown != null && hunt.inspect(tick)) {
                            var point = Vec3d.ofCenter(unknown);
                            motor.lookAtPoint(point, Motor.LookMode.NORMAL);
                            perception.inspectChannelPoint(point);
                            statusText = "checking clearance toward the spawner";
                            return true;
                        }
                        finishActive("partial", loot.report() + ", no supported approach or safe short cut to the spawner", tick);
                        return true;
                    }
                    var cut = step.first();
                    if (player.getActiveItem().isOf(Items.SHIELD)) {
                        motor.lookAtPoint(Vec3d.ofCenter(cut), Motor.LookMode.NORMAL);
                        statusText = "lining up the next passage cut";
                        return true;
                    }
                    Task owner = active;
                    if (!mayOpenSpawnerStep(owner, player, world, step, tick)) {
                        hunt.access.reject(cut);
                        return false;
                    }
                    if (!hunt.access.begin(cut, tick)) return false;
                    route.clear();
                    motor.minePassage(cut, () -> mayOpenSpawnerStep(owner, player, world, step, tick));
                    statusText = "clearing a step toward the observed spawner";
                    return true;
                }
                route.setPlan(hunt.approach);
            }
        } else if (!walking) return false;
        var walkingStatus = route.tick(tick, false);
        if (walkingStatus != RouteExecutor.Status.RUNNING) {
            route.clear();
            hunt.approach = null;
            if (walkingStatus != RouteExecutor.Status.COMPLETE && !hunt.access.retry()) {
                finishActive("partial", loot.report() + ", spawner approach blocked", tick);
                return true;
            }
        }
        statusText = "approaching the observed spawner";
        return true;
    }

    /** Hunt or engage ANY visible living entity matching active.target() (cow, sheep, blaze, enderman, spider, etc.). */
    private void tickHuntEntity(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        String target = FoodRecovery.target(active);
        if (target.isEmpty() || target.equals("food") || target.equals("animal") || target.equals("meat")) {
            tickGatherFood(player, world, currentTick);
            return;
        }
        Item meat = huntMeat(target);
        if (meat != null) {
            int gained = hunt.collected(GuiHands.countItem(player, meat) - huntLootAtStart);
            if (gained >= Math.max(1, active.count())) {
                hunt.release();
                finishActive("completed", "gained " + gained + " " + Registries.ITEM.getId(meat).getPath(), currentTick);
                return;
            }
            if (!safeForFood(player, currentTick)) {
                hunt.release();
                finishActive("partial", "unsafe to pursue " + target + "; collected " + gained, currentTick);
                return;
            }
            if (gained > 0 && FoodRecovery.needed(player.getHealth(), player.getHungerManager().getFoodLevel())
                    && GuiHands.countEdibleFood(player, false) == 0) {
                hunt.release();
                finishActive("partial", "taking a meal break after collecting " + gained + " " + target, currentTick);
                return;
            }
            if (tryFloatingMeal(player, currentTick) || gatherFoodDrop(player, currentTick)
                    || pursueFood(player, world, currentTick, target)) return;
            if (gained > 0 || hunt.sawTarget()) {
                finishActive("partial", "sighted " + target + "; no further safe approach; collected " + gained, currentTick);
            } else if (FoodRecovery.fishing(target)) {
                // A stale fish order isn't a reason to walk into a river or start climbing out of a mine.
                BlockPos water = perception.nearestObserved(perception.observedWater(), player.getBlockPos(), 24, null);
                if (water != null && activeTicks < 32 && !behindRetreat(player.getBlockPos(), water)) {
                    motor.lookAtPoint(Vec3d.ofCenter(water), Motor.LookMode.SCAN);
                    statusText = "checking the water for " + target;
                } else finishActive("partial", "no current " + target + " lead at the waterline", currentTick);
            } else if (activeTicks > 500) {
                finishActive("partial", "no current " + target + " lead", currentTick);
            } else if (isUndergroundOrRoofed(player, world)) {
                climbToSurface(player, world, currentTick, "returning to the surface to hunt");
            } else {
                exploreForResources(player, world, currentTick, "searching for " + target);
            }
            return;
        }
        if (changingPlan || settleLoot(active, item -> GuiHands.countItem(player, item), currentTick)) return;
        LivingEntity quarry = observeQuarry(player, currentTick);
        boolean fighting = quarry instanceof EndermanEntity enderman && enderman.isAngry();
        if (!fighting && loot.item() != null && pursueLoot(player, world, currentTick)) return;
        if (loot.item() != null && !canPickUp(player, loot.item().getDefaultStack())) {
            finishActive("partial", loot.report() + ", no room for more", currentTick);
            return;
        }
        if (loot.enderman != null && loot.enderman.build != null) {
            tickEndermanRoof(player, quarry, currentTick);
            return;
        }
        var pursuit = loot.pursuit;
        if (loot.blaze != null && loot.blaze.atSite(currentTick) && loot.recent(currentTick) == null
                && BlazeHunt.knownSite(perception, perception.walkingFeet(player), active.pos())
                && world.getRegistryKey() == World.NETHER && !player.isTouchingWater() && !player.isOnFire()
                && !player.hasVehicle() && !perception.hasIncomingArrow()
                && BlazeHunt.equipped(reflexes.combatStance(), player.getHealth(), player.getHungerManager().getFoodLevel(),
                    Motor.bestHotbarWeaponScore(player), Motor.isShieldReady(player))) {
            if ((quarry == null || quietForSpawner(player, currentTick))
                    && returnToSpawner(player, world, currentTick)) return;
            if (loot.blaze.inspect(currentTick)) {
                route.clear();
                if (quarry != null) motor.aimAtEntity(quarry, false);
                else motor.lookAtPoint(Vec3d.ofCenter(active.pos()), Motor.LookMode.NORMAL);
                statusText = "checking the firing lanes at the observed spawner";
                return;
            }
        }
        if (quarry == null) {
            route.clear();
            pursuitGoal = null;
            if (loot.enderman != null && finishEndermanPanel(player, currentTick)) return;
            if (lookAfterDefense(player, currentTick)) return;
            // A new order can arrive just after the shooter ducks behind
            // a corner. Peek across the line, never route to the estimate.
            if (loot.blaze != null && !loot.sawDrop() && !pursuit.sawTarget()
                    && ("model".equals(active.source()) || "field".equals(active.source()))
                    && loot.owner == active && physicalOrder() == active && !dispatchStopped
                    && !fieldWork.beyondReach(active, player.getBlockPos(), currentTick)
                    && !mustFinishAction(currentTick) && !motor.isMining() && inventorySettled()
                    && player.isOnGround() && !player.isTouchingWater() && !player.isInLava() && !player.isOnFire()
                    && !player.hasVehicle() && !perception.hasIncomingArrow() && !leavingPursuit(currentTick)
                    && currentTick - perception.lastAttackTick() > 12 && client.currentScreen == null
                    && (!player.isUsingItem() || player.getActiveItem().isOf(Items.SHIELD))
                    && BlazeHunt.equipped(reflexes.combatStance(), player.getHealth(), player.getHungerManager().getFoodLevel(),
                        Motor.bestHotbarWeaponScore(player), Motor.isShieldReady(player))) {
                var view = loot.blaze.peek.choose(currentTick, player.getPos(), player.getYaw(), player.isBlocking(),
                    perception.activeThreats(player), perception.combatFlowProbe(),
                    p -> !reflexes.flood.near(p) && !fieldWork.beyondReach(active, p, currentTick)
                        && Encounter.dry(perception, p) && !Pathfinder.isAdjacentToOpenLavaDrop(perception,
                            p.getX(), p.getY(), p.getZ()));
                if (view != null && motor.selectShieldFriendlyMainHand()) {
                    motor.lookAtPoint(view.point(), Motor.LookMode.COMBAT);
                    motor.requestHoldUse();
                    if (view.step() != null)
                        motor.moveRelativeToYaw(view.step().dx(), view.step().dz(), false, false);
                    statusText = "checking around cover for the blaze";
                    return;
                }
            }
            if (loot.enderman != null && loot.enderman.waiting(currentTick) && pursuit.tracking()) {
                motor.lookAtPoint(pursuit.lastSeen().add(0, .6, 0), Motor.LookMode.NORMAL);
                statusText = "watching for the enderman to return";
                return;
            }
            if (pursuit.committed(currentTick) && !loot.interruptedQuarry(currentTick)) {
                motor.lookAtPoint(pursuit.lastSeen().add(0, .35, 0), Motor.LookMode.NORMAL);
                statusText = "checking last " + target + " sighting for drops";
                return;
            }
            if (loot.sawDrop() || pursuit.sawTarget() || activeTicks > 20) {
                String reason = loot.blaze != null && active.pos() != null
                    ? ", no safe approach from the current spawner lookout"
                    : ", no further " + target + " in sight";
                finishActive("partial", loot.report() + reason, currentTick);
                return;
            }
            // A delayed order can name a sighting that just went out of view.
            // Check that bearing briefly without walking to an unseen hostile.
            checkLootBearing(player, currentTick);
            statusText = "checking for " + target;
            return;
        }
        // The Blaze controller or the bow owns all pursuit and strikes. A
        // refusal must not fall through to generic pursuit of a flying mob.
        if (loot.blaze != null) {
            finishActive("partial", loot.report() + ", no safe opening to approach the blaze", currentTick);
            return;
        }
        BlockPos here = player.getBlockPos();
        BlockPos dest = quarry.getBlockPos();
        if (!TaskPolicy.canPursue(player.getHealth(), player.isOnFire(), player.isInLava() || player.isTouchingWater(),
                perception.isNearKnownLava(here.getX(), here.getY(), here.getZ())
                    || perception.isNearKnownLava(dest.getX(), dest.getY(), dest.getZ()),
                !(quarry instanceof AnimalEntity), reflexes.disengaged(quarry.getId(), currentTick))
                || behindRetreat(here, dest) || reflexes.flood.near(dest) || perception.hasIncomingArrow()) {
            finishActive("partial", loot.report() + ", unsafe pursuit of " + target, currentTick);
            return;
        }
        double reach = Motor.distanceToBox(player.getEyePos(), quarry.getBoundingBox());
        if (!pursuit.closing(reach, currentTick) && !(loot.enderman != null && loot.enderman.building(currentTick))) {
            finishActive("partial", loot.report() + ", no progress against " + target, currentTick);
            return;
        }
        if (quarry instanceof EndermanEntity enderman) {
            if (tickEnderman(player, enderman, reach, currentTick, loot)) return;
        } else if (reach <= 3.0 && player.canInteractWithEntityIn(quarry.getBoundingBox(), 0)) {
            route.clear();
            pursuitGoal = null;
            pursuit.contact(currentTick);
            motor.selectBestWeapon();
            motor.attackEntity(quarry, .88f, false);
            statusText = "fighting " + target;
            return;
        }
        if (pursuitGoal == null || dest.getSquaredDistance(pursuitGoal) > 2) {
            route.clear();
            pursuitGoal = dest.toImmutable();
        }
        var approach = navigateToward(player, Pathfinder.Goal.near(pursuitGoal, 1.6),
            HuntPursuit.incidentalPath(), currentTick);
        if (approach == RouteExecutor.Status.STUCK || approach == RouteExecutor.Status.COMPLETE) {
            finishActive("partial", loot.report() + ", no safe melee approach to " + target, currentTick);
            return;
        }
        statusText = "approaching " + target;
    }

    /** Return false only for an ordinary dry approach to a visible, calm mob. */
    private boolean tickEnderman(ClientPlayerEntity player, EndermanEntity mob, double reach, int tick, LootOrder work) {
        BlockPos feet = player.getBlockPos();
        boolean scoped = encounters.owns(work.owner);
        if (work.enderman == null || player.hasVehicle() || reflexes.flood.near(feet)
                || reflexes.combatStance() == CombatPlanner.CombatStance.FLEE
                || reflexes.combatStance() == CombatPlanner.CombatStance.SHELTER
                || perception.activeThreats(player).stream().anyMatch(t -> t.entityId() != mob.getId()
                    && (t.dist() < 10 || t.kind().isRanged() || t.blastRisk() || t.tridentRisk()))) {
            if (scoped) encounters.stop("unsafe to challenge enderman", tick);
            else finishActive("partial", work.report() + ", unsafe to challenge enderman", tick);
            return true;
        }
        if (!player.isOnGround() && route.hasPlan() && !mob.isAngry() && !player.isUsingItem()) return false;
        if (!player.isOnGround() || player.isUsingItem()) {
            statusText = "waiting for steady footing";
            return true;
        }
        var gear = EndermanHunt.gear(player.getInventory(), player.getHealth(), player.getHungerManager().getFoodLevel(),
            player.getArmor(), player.getOffHandStack(), Motor.isShieldReady(player));
        // A one-shot grant pays for the stated arrows only. Use existing
        // cover or protective equipment without spending the parent's blocks.
        var stance = scoped ? EndermanHunt.stance(feet, perception::getObserved, p -> false) : endermanStance(feet);
        var supply = scoped ? new EndermanHunt.Supply(-1, 0) : endermanSupply(player);
        boolean melee = reach <= 3 && player.canInteractWithEntityIn(mob.getBoundingBox(), 0);
        if (!mob.isAngry() && gear.ready() && !stance.roof()) {
            var roof = EndermanHunt.nearby(feet, perception::getObserved);
            if (roof != null && !reflexes.flood.near(roof) && !behindRetreat(feet, roof)
                    && (!scoped || encounters.acceptsDrop(Vec3d.ofBottomCenter(roof)))
                    && !perception.isNearKnownLava(roof.getX(), roof.getY(), roof.getZ())) {
                if (scoped) releaseEncounterRoute();
                else route.clear();
                pursuitGoal = null;
                motor.moveToward(Vec3d.ofBottomCenter(roof), false, false, false, false);
                statusText = "stepping under low cover";
                return true;
            }
            if (!scoped && !melee && stance.level() && stance.panel() == null
                    && EndermanHunt.canDraw(player, mob, perception)
                    && work.enderman.startRoof(work.owner, feet, mob.getPos(), perception::getObserved,
                        this::endermanSite, supply.count(), tick)) {
                tickEndermanRoof(player, mob, tick);
                return true;
            }
        }
        var action = work.enderman.choose(tick, gear, stance, supply.count(), EndermanHunt.centered(player.getPos()),
            melee, player.distanceTo(mob), EndermanHunt.canDraw(player, mob, perception), mob.isAngry());
        if (action == EndermanHunt.Act.APPROACH) return false;
        if (scoped) releaseEncounterRoute();
        else route.clear();
        pursuitGoal = null;
        switch (action) {
            case CENTER -> {
                motor.moveToward(Vec3d.ofBottomCenter(feet), false, false, false, false);
                statusText = "stepping into position for enderman";
            }
            case PATCH -> extendEndermanCover(stance, supply, tick);
            case LOOK -> {
                if (scoped && !encounters.permits(work.owner, mob, player, perception, tick)) return true;
                motor.selectBestWeapon();
                motor.meetGaze(mob);
                if (scoped) encounters.challenged();
                statusText = "drawing the enderman in";
            }
            case HOLD -> {
                motor.selectBestWeapon();
                EndermanHunt.faceBody(motor, mob);
                statusText = "waiting for enderman to close";
            }
            case HIT -> {
                work.pursuit.contact(tick);
                if (work.enderman.strike(player, mob, perception, motor, scoped
                        ? () -> encounters.permits(work.owner, mob, player, perception, tick)
                        : () -> physicalOrder() == work.owner && perception.visibleLiving().contains(mob)) && scoped)
                    encounters.struck();
                statusText = "striking enderman";
            }
            case STOP -> {
                String reason = "need a safe low roof or stronger gear for enderman";
                if (scoped) encounters.stop(reason, tick);
                else finishActive("partial", work.report() + ", " + reason, tick);
            }
        }
        return true;
    }

    private int spareCover(Item item) {
        return spareStock(item, GuiHands.furnaceStock(client.player.getInventory(), item));
    }

    private EndermanHunt.Supply endermanSupply(ClientPlayerEntity player) {
        return EndermanHunt.supply(player.getInventory(), this::spareCover);
    }

    private boolean readyCover() {
        return gui.state() != GuiHands.State.FAILED && gui.startHotbarSwap(stack ->
            EndermanHunt.disposable(stack) && spareCover(stack.getItem()) > 0);
    }

    private boolean endermanSite(BlockPos at) {
        return !portal.protects(at) && !camp.owns(at) && !reflexes.flood.protects(at)
            && !perception.isNearKnownLava(at.getX(), at.getY(), at.getZ());
    }

    /** A face can leave the quarry outside the camera. Finish that one aim
     * only, then reacquire the same mob before starting another placement. */
    private void tickEndermanRoof(ClientPlayerEntity player, LivingEntity quarry, int tick) {
        var hunt = loot.enderman;
        var roof = hunt.build;
        var here = player.getBlockPos();
        route.clear();
        pursuitGoal = null;
        if (physicalOrder() != loot.owner || !roof.current(tick) || !hunt.waiting(tick)
                || !safeForFood(player, tick) || !inventorySettled() || player.isUsingItem() || player.isTouchingWater()
                || player.getHealth() < 14 || player.getHungerManager().getFoodLevel() <= 6
                || reflexes.combatStance() == CombatPlanner.CombatStance.FLEE
                || reflexes.combatStance() == CombatPlanner.CombatStance.SHELTER
                || !endermanSite(roof.center) || !endermanSite(roof.stand)
                || player.getPos().squaredDistanceTo(Vec3d.ofBottomCenter(roof.center)) > 6
                || quarry != null && (quarry.squaredDistanceTo(player) > 20 * 20 || behindRetreat(here, quarry.getBlockPos()))) {
            finishActive("partial", loot.report() + ", lost a safe stance for low cover", tick);
            return;
        }
        var supply = endermanSupply(player);
        if (roof.pending()) {
            statusText = "checking the new cover block";
            var placed = roof.next();
            var state = client.world.getBlockState(placed);
            if (!roof.observe(tick, supply.count(), state))
                finishActive("partial", loot.report() + ", cover placement unconfirmed", tick);
            else if (!roof.pending()) perception.recordObserved(placed, state, false);
            return;
        }
        var next = roof.next();
        var stand = next == null ? roof.center : roof.stand;
        boolean jumping = roof.post.up(2).equals(next);
        if (!player.isOnGround() && !jumping) {
            statusText = "landing beside the new cover";
            return;
        }
        if (!roof.funded(supply.count()) || next != null && !endermanSite(next)
                || !dryApproach(here.withY(stand.getY()), stand) || behindRetreat(here, stand)) {
            finishActive("partial", loot.report() + ", cover materials or footing changed", tick);
            return;
        }
        if (next != null && quarry == null && !roof.aiming(tick)) {
            motor.lookAtPoint(loot.pursuit.lastSeen().add(0, .8, 0), Motor.LookMode.NORMAL);
            statusText = "checking the enderman before building further";
            return;
        }
        if (!here.withY(stand.getY()).equals(stand) || !EndermanHunt.centered(player.getPos())) {
            if (player.isOnGround()) motor.moveToward(Vec3d.ofBottomCenter(stand), false, false, false, false);
            statusText = next == null ? "moving under the finished roof" : "stepping back for a low roof";
            return;
        }
        if (next == null) {
            if (EndermanHunt.stance(here, perception::getObserved, p -> false).roof()) hunt.sheltered(tick);
            else finishActive("partial", loot.report() + ", cover still has a gap", tick);
            return;
        }
        if (supply.slot() < 0) {
            statusText = "readying blocks for low cover";
            if (!readyCover())
                finishActive("partial", loot.report() + ", no ready blocks for low cover", tick);
            return;
        }
        if (!roof.aim(tick, quarry != null) || !client.world.getBlockState(next).isAir()
                || player.getBoundingBox().intersects(new net.minecraft.util.math.Box(next))) {
            finishActive("partial", loot.report() + ", cover face obstructed", tick);
            return;
        }
        statusText = jumping ? "raising the corner support" : "building low cover for enderman";
        if (jumping && player.isOnGround()) {
            // The top of a two-block post is above a standing player's
            // eyes. Line up the descending ray before jumping in place.
            motor.lookAtPoint(Vec3d.ofBottomCenter(next).add(0, -1.1, 0), Motor.LookMode.FINE);
            if (motor.hasJumpHeadroom(player) && player.getVelocity().horizontalLengthSquared() < .001
                    && motor.currentAimErrorDeg() < 5 && roof.jump(tick)) motor.requestJump();
            return;
        }
        var hit = motor.findPlacementHit(next);
        if (hit == null || !endermanSite(hit.support())) return;
        var support = perception.getObserved(hit.support());
        if (support == null || support.hasBlockEntity() || SurvivalReflexes.isInteractiveBlockForUse(support)
                || support != client.world.getBlockState(hit.support())) return;
        if (motor.placeBlockAgainst(hit.support(), hit.face(), hit.point(), supply.slot()))
            roof.placed(tick, supply.count());
    }

    private EndermanHunt.Stance endermanStance(BlockPos feet) {
        return EndermanHunt.stance(feet, perception::getObserved, cap -> {
            if (portal.protects(cap) || camp.owns(cap) || reflexes.flood.protects(cap)) return false;
            var hit = motor.findPlacementHit(cap);
            var support = hit == null ? null : perception.getObserved(hit.support());
            return support != null && !support.hasBlockEntity() && !SurvivalReflexes.isInteractiveBlockForUse(support);
        });
    }

    private boolean finishEndermanPanel(ClientPlayerEntity player, int tick) {
        if (!loot.enderman.working(tick) || !player.isOnGround() || !EndermanHunt.centered(player.getPos())
                || reflexes.combatStance() == CombatPlanner.CombatStance.FLEE
                || reflexes.combatStance() == CombatPlanner.CombatStance.SHELTER
                || player.isOnFire() || player.isTouchingWater() || player.isInLava() || player.hasVehicle()
                || player.isUsingItem() || player.getHealth() < 14 || reflexes.flood.near(player.getBlockPos())
                || perception.hasIncomingArrow() || !perception.activeThreats(player).isEmpty()) return false;
        var stance = endermanStance(player.getBlockPos());
        var supply = endermanSupply(player);
        if (!loot.enderman.finishPanel(tick, stance, supply.count())) return false;
        extendEndermanCover(stance, supply, tick);
        return true;
    }

    private void extendEndermanCover(EndermanHunt.Stance stance, EndermanHunt.Supply supply, int tick) {
        statusText = "extending low cover for enderman";
        if (supply.slot() >= 0) motor.placeBlockAt(stance.panel(), supply.slot());
        else if (!readyCover())
            finishActive("partial", loot.report() + ", no ready blocks for low cover", tick);
    }

    /** Keep one sighted target through short gaps and safety interruptions.
     * A remembered position can guide a look, never an attack. */
    private LivingEntity observeQuarry(ClientPlayerEntity player, int tick) {
        var pursuit = loot.pursuit;
        if (pursuit.tracking() && !pursuit.committed(tick) && !loot.checkingQuarry(tick)
                && !(loot.blaze != null && (loot.blaze.pursuing(tick) || loot.blaze.atSite(tick)))
                && !(loot.enderman != null && loot.enderman.waiting(tick))) {
            pursuit.retire(tick);
            pursuitGoal = null;
        }
        String species = FoodRecovery.target(loot.owner);
        int range = loot.enderman == null ? 28 : 56;
        for (LivingEntity seen : perception.visibleLiving()) {
            if (seen.squaredDistanceTo(player) > range * range) break;
            if (!(seen instanceof net.minecraft.entity.mob.MobEntity) || !seen.isAlive() || !seen.canHit()
                    || !pursuit.accepts(seen.getId(), tick)
                    || !species.equals(Registries.ENTITY_TYPE.getId(seen.getType()).getPath())) continue;
            loot.seeQuarry(seen.getId(), seen.getPos(), tick);
            if (loot.enderman != null && seen instanceof EndermanEntity enderman) {
                loot.enderman.sight(enderman.getId(), enderman.isAngry(), tick);
                if (enderman.isAngry() && player.canInteractWithEntityIn(enderman.getBoundingBox(), 0))
                    pursuit.contact(tick);
            }
            pursuit.observeHealth(seen.getHealth(), tick);
            return seen;
        }
        return null;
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

    private boolean safeQuarry(ClientPlayerEntity player, BlockPos target) {
        return !oreThreatened(player.getBlockPos(), target) && !reflexes.flood.near(target)
            && !perception.isNearKnownLava(target.getX(), target.getY(), target.getZ());
    }

    private boolean affordableQuarry(ClientPlayerEntity player, LivingEntity animal, boolean fish,
                                     HuntPursuit.Mode mode, int tick) {
        if (!hunt.accepts(animal.getId(), tick)
                || fish && (hunt.avoidedSchool(animal.getPos(), tick) || player.getAir() < 260)) return false;
        double distance = player.distanceTo(animal);
        boolean reachable = distance < 5 && Motor.distanceToBox(player.getEyePos(), animal.getBoundingBox()) <= 3;
        return mode.affordable(fish, reachable, distance, animal.getY() - player.getY(), player.getHealth())
            && safeQuarry(player, animal.getBlockPos());
    }

    private boolean pursueFood(ClientPlayerEntity player, ClientWorld world, int tick, String species) {
        Task permit = active;
        if (!FoodRecovery.canHunt(permit, changingPlan)) return false;
        if (hunt.tracking() && !hunt.committed(tick)) {
            hunt.retire(tick);
            route.clear();
        }
        var mode = species != null ? HuntPursuit.Mode.SPECIES : HuntPursuit.Mode.FORAGE;
        boolean wet = player.isTouchingWater();
        boolean fishing = false;
        LivingEntity quarry = null;
        double bestScore = Double.POSITIVE_INFINITY;
        for (LivingEntity animal : perception.visibleLiving()) {
            if (!animal.isAlive()) continue;
            String type = Registries.ENTITY_TYPE.getId(animal.getType()).getPath();
            boolean fish = FoodRecovery.fishing(type);
            if (species != null && !species.equals(type) || !fish && !Perception.isFoodAnimal(animal)) continue;
            if (species != null) hunt.spotted();
            if (!affordableQuarry(player, animal, fish, mode, tick)) continue;
            double distance = player.distanceTo(animal);
            double dy = animal.getY() - player.getY();
            boolean substantial = type.equals("pig") || type.equals("cow");
            double score = HuntPursuit.score(distance, dy, substantial)
                + (fish && species == null ? 8 : 0)
                + (type.equals("chicken") && player.getHungerManager().getFoodLevel() <= 6 ? 4 : 0);
            if (score < bestScore) {
                quarry = animal;
                fishing = fish;
                bestScore = score;
            }
        }
        if (quarry != null) {
            if (!hunt.tracking()) {
                route.clear();
                pursuitRoute = null;
            }
            hunt.sight(quarry.getId(), quarry.getPos(), tick, false, fishing);
            hunt.observeHealth(quarry.getHealth(), tick);
        } else if (!hunt.tracking()) {
            if (wet) return false;
            HuntPursuit.Lead lead = hunt.recall(species, player.getPos(), tick, player.getHealth());
            if (lead == null) return false;
            hunt.check(lead, tick);
            route.clear();
            pursuitRoute = null;
        }

        Vec3d point = hunt.lastSeen();
        BlockPos target = BlockPos.ofFloored(point);
        double distance = player.getPos().distanceTo(point);
        boolean inReach = quarry != null && Motor.distanceToBox(player.getEyePos(), quarry.getBoundingBox()) <= 3.0;
        if (inReach) hunt.contact(tick);
        if (!mode.affordable(hunt.fishing(), inReach, distance, point.y - player.getY(), player.getHealth())
                || !hunt.closing(distance, tick) || !safeQuarry(player, target)) {
            hunt.retire(tick);
            route.clear();
            return false;
        }
        statusText = quarry == null ? "checking last sighting for prey or drops"
            : "hunting " + quarry.getType().getName().getString();
        if (!wet && hunt.inspecting(tick)) {
            motor.lookAtPoint(point, Motor.LookMode.SCAN);
            return true;
        }
        if (hunt.fishing()) {
            if (inReach) {
                route.clear();
                if (wet) motor.requestJump();
                motor.selectBestWeapon();
                motor.attackEntity(quarry, .9f, false, () -> active == permit && FoodRecovery.canHunt(active, changingPlan));
                return true;
            }
            double bearing = Math.atan2(point.z - player.getZ(), point.x - player.getX());
            if (quarry != null && player.getAir() >= 260 && !player.isSubmergedInWater()
                    && (wet || player.isOnGround()) && !shoreExit.active() && !shoreExit.avoidsReturn(tick, bearing)
                    && perception.visibleHostiles().isEmpty() && HuntPursuit.waterline(player.getPos(), point, shoreExit, tick, this::channelCell)) {
                route.clear();
                motor.moveToward(point, false, wet, false, true);
                statusText = "closing on fish at the surface";
                return true;
            }
            if (wet) return false;
            statusText = "approaching the last fish sighting from land";
        }
        if (inReach || (quarry == null && distance <= 1.8)) {
            route.clear();
            pursuitRoute = null;
            if (quarry != null) {
                motor.selectBestWeapon();
                motor.attackEntity(quarry, .9f, false,
                    () -> active == permit && FoodRecovery.canHunt(active, changingPlan));
            } else {
                motor.lookAtPoint(point.add(0, 0.3, 0), Motor.LookMode.NORMAL);
            }
            // Close the last metre after a hit so vanilla can pick up the drop;
            // never run through the animal or over a ledge while the axe recharges.
            if (distance <= 1.6 || quarry != null && distance <= 2.4) return true;
        }
        double heading = Math.atan2(point.z - player.getZ(), point.x - player.getX());
        if (!hunt.fishing() && player.getHealth() > 6 && !wet
                && StridePassage.directPursuit(perception, player.getPos(), point, quarry != null,
                    player.isOnGround(), player.horizontalCollision, pursuitRoute != null && route.hasPlan())
                && !isHeadingIntoWaterOrWall(player, world, heading)) {
            route.clear();
            pursuitRoute = null;
            if (!inReach) motor.aimAtEntity(quarry, false);
            motor.moveToward(point, distance > 4.5 && player.getHungerManager().getFoodLevel() > 6,
                false, false, false);
            return true;
        }
        if (inReach) return true;
        if (pursuitRoute == null || player.isOnGround() && pursuitRoute.getSquaredDistance(target) > 4) {
            route.clear();
            pursuitRoute = target;
        }
        // Prefer a supported walk. Never excavate a blind shortcut to an
        // old sighting, and keep a committed step through touchdown.
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.near(target, hunt.fishing() ? 2.2 : 1.6),
            quarry == null && !wet ? TerrainPassage.WALK : player.getHealth() <= 6
                ? Pathfinder.Options.surface(0, false) : Pathfinder.Options.travel(0, !hunt.fishing() && player.getHealth() > 10f), tick,
            null, !wet);
        if (st == RouteExecutor.Status.STUCK || st == RouteExecutor.Status.COMPLETE) {
            hunt.retire(tick);
            route.clear();
            if (species != null && activeTicks < 500) {
                for (LivingEntity other : perception.visibleLiving()) {
                    if (other.squaredDistanceTo(player) > 40 * 40) break;
                    if (!hunt.accepts(other.getId(), tick) || !species.equals(Registries.ENTITY_TYPE.getId(other.getType()).getPath())
                            || FoodRecovery.fishing(species) && hunt.avoidedSchool(other.getPos(), tick)
                            || !safeQuarry(player, other.getBlockPos())) continue;
                    motor.aimAtEntity(other, false);
                    statusText = "checking another approach to " + species;
                    return true;
                }
            }
            return false;
        }
        return true;
    }

    /** Place any carried block matching active.target() at active.pos() (or an adjacent spot if pos is null). */
    private void tickPlaceBlock(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        String target = VanillaRecipeCatalog.stripNamespace(active.target() == null ? "" : active.target().trim().toLowerCase());
        Item item = Registries.ITEM.get(Identifier.ofVanilla(target));
        if (activeTargetBlock != null) {
            motor.requestSneak();
            BlockState placed = world.getBlockState(activeTargetBlock);
            if (BlockRepair.confirmed(item, placed)) {
                perception.recordObserved(activeTargetBlock, placed, false);
                finishActive("completed", "placed " + target + " at " + activeTargetBlock.toShortString(), currentTick);
            } else if (++useItemAttemptTicks >= 8) {
                finishActive("failed", "placement not confirmed at " + activeTargetBlock.toShortString(), currentTick);
            } else statusText = "checking placement of " + target;
            return;
        }
        if (item == Items.AIR || GuiHands.countItem(player, item) <= 0) {
            finishActive("failed", "not carrying block " + target, currentTick);
            return;
        }
        if (!ensureToolInHotbar(player, st -> st.isOf(item))) {
            statusText = "moving " + target + " to hotbar";
            return;
        }
        int slot = motor.findHotbarItem(item);
        if (active.pos() == null && (item == Items.CRAFTING_TABLE || item == Items.FURNACE)) {
            BlockPos placed = placeWorkstation(player, world, slot, currentTick, target);
            if (placed != null) {
                perception.recordObserved(placed, world.getBlockState(placed), false);
                finishActive("completed", "placed " + target + " at " + placed.toShortString(), currentTick);
            }
            return;
        }
        BlockPos spot = active.pos() != null ? active.pos() : findPlacementSpotNearPlayer(player, world);
        if (spot == null) {
            finishActive("failed", "no valid placement spot for " + target, currentTick);
            return;
        }
        if (player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(spot)) > 4.2 * 4.2) {
            Pathfinder.Options opts = active.pos() != null && Motor.isNonFlammableScaffoldItem(item)
                ? new Pathfinder.Options(false, false, false, false, false, true, 1, 0)
                : Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
            RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.interactReach(spot, 3.5), opts, currentTick);
            statusText = "moving near placement spot for " + target;
            if (st == RouteExecutor.Status.STUCK) {
                finishActive("failed", "cannot reach placement spot for " + target, currentTick);
            }
            return;
        }
        var occupant = world.getBlockState(spot);
        if (active.pos() != null && item instanceof net.minecraft.item.BlockItem
                && item != occupant.getBlock().asItem() && (!occupant.isAir() || placementClearance.workingAt(spot))) {
            var owner = active;
            var result = placementClearance.tick(player, world, perception, motor, route, spot, currentTick, false,
                p -> active == owner && !changingPlan && canMineNow(player) && !oreThreatened(player.getBlockPos(), p)
                    && !portal.protects(p) && !camp.owns(p) && !reflexes.flood.protects(p));
            if (result != null) {
                statusText = result.detail();
                if (result.blocked()) finishActive("blocked", statusText, currentTick);
                return;
            }
        }
        if (!occupant.isReplaceable()) {
            finishActive("blocked", "placement cell occupied by " + PlacementClearance.describe(spot, perception.getObserved(spot)), currentTick);
            return;
        }
        Motor.PlacementHit hit = motor.findPlacementHit(spot, item == Items.TORCH);
        if (hit != null) {
            route.clear();
            if (BlockRepair.place(player, motor, hit, slot)) {
                activeTargetBlock = spot;
                useItemAttemptTicks = 0;
                return;
            }
        } else if (active.pos() != null && Motor.isNonFlammableScaffoldItem(item)) {
            BlockRepair.approach(player, world, motor, route, PortalCaster.observedProbe(perception), spot, currentTick);
        }
        if (activeTicks > 120) {
            finishActive("failed", "failed to place " + target + " at " + spot.toShortString(), currentTick);
            return;
        }
        statusText = "placing " + target;
    }

    private void finishFurnacePickup(int tick) {
        boolean gained = gui.finishedFurnaceJob() && gui.state() == GuiHands.State.DONE;
        gui.acknowledgeDone();
        finishActive(gained ? "completed" : "partial", gained ? "collected " + Registries.ITEM.getId(furnacePickup).getPath()
            + " from furnace" : "furnace output not received", tick);
    }

    private static Block gate(Task task) {
        if (task.kind() != TaskKind.INTERACT_BLOCK || task.target() == null) return null;
        return switch (VanillaRecipeCatalog.stripNamespace(task.target())) {
            case "nether_portal" -> Blocks.NETHER_PORTAL;
            case "end_portal" -> Blocks.END_PORTAL;
            default -> null;
        };
    }

    // Neither kind of portal is a right-click interaction. Approach the
    // witnessed field itself (not an empty frame), then wait for a real transfer.
    private void enterGate(ClientPlayerEntity player, Block block, int tick) {
        if (active.id().equals(openingGate)) {
            var step = portalStep(player);
            if (step == null || activeTargetBlock != null && !activeTargetBlock.equals(step) || activeTicks > 120) {
                finishActive("blocked", "adjacent portal step lost or transfer not observed", tick);
                return;
            }
            activeTargetBlock = step;
        }
        if (activeTargetBlock == null) {
            var targets = perception.findNearestObservedBlocks(s -> s.isOf(block), player.getBlockPos(), 48, 48, null);
            for (BlockPos candidate : targets) {
                if (active.pos() != null && active.pos().getSquaredDistance(candidate) > 16) continue;
                if (block == Blocks.NETHER_PORTAL && !Perception.isSolidSupport(perception.getObserved(candidate.down()))) continue;
                activeTargetBlock = candidate;
                break;
            }
        }
        BlockPos at = activeTargetBlock;
        BlockState observed = at == null ? null : perception.getObserved(at);
        if (observed == null || !observed.isOf(block) || activeTicks > 600) {
            finishActive("blocked", activeTicks > 600 ? "portal transfer not observed" : "no observed active portal entrance", tick);
            return;
        }
        Vec3d center = Vec3d.ofBottomCenter(at);
        double distance = player.getPos().subtract(center).horizontalLengthSquared();
        double rise = at.getY() - player.getY();
        if (distance > 1.55 * 1.55 || rise > 1.05 || rise < -1.5) {
            var step = navigateToward(player, Pathfinder.Goal.near(at, 1.45),
                Pathfinder.Options.travel(scaffoldCount(player), false), tick);
            if (step == RouteExecutor.Status.STUCK) finishActive("blocked", "cannot reach portal rim", tick);
            else statusText = "approaching portal";
            return;
        }
        route.clear();
        if (distance > .08) motor.moveToward(center, false, rise > .55 && player.isOnGround(), false, true);
        statusText = "entering " + active.target();
    }

    private void tickTrade(ClientPlayerEntity player, int tick) {
        if (trade == null) {
            var owner = active;
            trade = new FletcherTrade(client, motor, perception, gui, owner, this::dryApproach,
                () -> active == owner && !dispatchStopped && !changingPlan && safeForFood(player, lastTick),
                (item, held) -> SupplyReserve.free(item, held, null, queue, player.getInventory()));
        }
        String outcome = trade.tick(player, tick);
        statusText = trade.status();
        if (outcome != null) finishActive(outcome, statusText, tick);
    }

    private boolean tickChestVisit(ClientPlayerEntity player, int tick) {
        ChestVisit visit = chestVisit;
        if (changingPlan || active != visit.owner) visit.cancel("container order retired");
        if (visit.opening()) {
            if (visit.expired(tick)) visit.cancel("container did not open");
            else if (client.currentScreen == null) {
                statusText = "waiting for container";
                return true;
            } else if (camp.owns(visit.site) || !visit.matches(client.world.getBlockState(visit.site))
                    || !gui.startLootOpenContainer(visit, tick)) {
                visit.cancel("unexpected container or menu");
            }
        }
        if (visit.result() == null && gui.isBusy()) return false;
        if (visit.result() == null) visit.cancel("container transfer interrupted");
        gui.releaseLoot(visit);
        chestVisit = null;
        containers.remember(visit, InventoryTriage.freeSlots(player));
        var result = visit.result();
        statusText = result.detail();
        if (visit.direct() && active == visit.owner) {
            finishActive(result.outcome(), result.detail(), tick);
        } else if (!visit.direct()) {
            // A pass-by pickup is not the outcome of the interrupted journey.
            Task local = localTask(TaskKind.INTERACT_BLOCK, "container", 1, visit.site);
            recordReceipt(new TaskReceipt(local.id(), "interact_block", local.target(),
                result.outcome(), result.detail(), tick));
        }
        return true;
    }

    private void tickInteractBlock(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        Block portalBlock = gate(active);
        if (portalBlock != null) {
            enterGate(player, portalBlock, currentTick);
            return;
        }
        if (furnacePickup != null) {
            finishFurnacePickup(currentTick);
            return;
        }
        if (client.currentScreen instanceof GenericContainerScreen) {
            gui.closeOpenScreen();
            statusText = "closing unmatched container";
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
        String target = FoodRecovery.target(active);
        boolean container = ChestVisit.requested(target);
        if (client.currentScreen instanceof net.minecraft.client.gui.screen.ingame.HandledScreen<?>) {
            player.closeHandledScreen();
            client.setScreen(null);
            if (container) finishActive("partial", "unexpected menu while opening " + target, currentTick);
            else finishActive("completed", "interacted with " + active.target(), currentTick);
            return;
        }
        if (!container && activeTicks > 220) {
            finishActive("partial", "timed out interacting with " + active.target(), currentTick);
            return;
        }
        BlockPos bp = active.pos();
        if (bp == null) {
            List<BlockPos> near = perception.findNearestObservedBlocks(
                st -> Perception.matchesBlockTarget(st, target), player.getBlockPos(), 40.0,
                container ? containers.visited().size() + 2 : 2, blacklistedTargets
            );
            bp = near.stream().filter(p -> !container || !containers.depleted(p) && !camp.owns(p)).findFirst().orElse(null);
            if (bp == null && container && near.stream().anyMatch(containers::depleted)) {
                finishActive("partial", "nearby containers already checked empty", currentTick);
                return;
            }
        }
        if (bp == null) {
            finishActive("failed", "no observed " + target + " to interact with", currentTick);
            return;
        }
        if (container && (containers.depleted(bp) || chestApproach.stalled(player.getBlockPos(), bp, activeTicks))) {
            finishActive("partial", (containers.depleted(bp) ? "previously observed empty container at "
                : "no closer approach to container at ") + bp.toShortString(), currentTick);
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
        BlockState offer = world.getBlockState(bp);
        BlockPos other = ChestVisit.partner(bp, offer);
        if (camp.owns(bp) || other != null && camp.owns(other) || offer.getBlock() instanceof net.minecraft.block.BedBlock) {
            finishActive("refused", "use camp or sleep for protected equipment", currentTick);
            return;
        }
        if (container && !Perception.matchesBlockTarget(offer, target)) {
            finishActive("blocked", "requested container no longer present", currentTick);
            return;
        }
        motor.lookAtPoint(Vec3d.ofCenter(bp), Motor.LookMode.FINE);
        if (motor.interactBlock(bp)) {
            if (container) {
                chestVisit = new ChestVisit(active, bp, offer, currentTick);
                statusText = "opening " + target;
                return;
            }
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

    // An automatic upgrade may have finished while the plan was in flight.
    // Worn stacks count as owned but cannot be moved from the backpack.
    boolean finishWornArmor(Inventory inv, Item item, int tick) {
        if (active.pos() != null || !ArmorKit.wearing(inv, item)) return false;
        finishActive("completed", "already wearing " + active.target(), tick);
        return true;
    }

    /** Select and use a carried item. */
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
        if (finishWornArmor(player.getInventory(), item, currentTick)) return;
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
            boolean canCook = reflexes.canCookMealSoon(player, currentTick);
            boolean safer = GuiHands.countEdibleFood(player, false) > 0
                || ItemUse.risky(stack) && countRawMeat(player) > GuiHands.countItem(player, Items.CHICKEN);
            if (!ItemUse.canEat(stack, player.getHealth(), food, canCook, safer,
                    player.hasStatusEffect(net.minecraft.entity.effect.StatusEffects.HUNGER))) {
                finishActive("refused", "not hungry or not safe to eat " + target, currentTick);
                return;
            }
            pos = null; // Food uses the hand, never an incidental workstation or planting surface.
        }
        boolean bucket = item instanceof net.minecraft.item.BucketItem;
        BlockState observed = pos == null ? null : perception.getObserved(pos);
        if (bucket && item != Items.BUCKET && pos != null && observed == null
                && Perception.isSolidSupport(perception.getObserved(pos.down()))
                && player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(pos)) <= Motor.REACH_SQ) {
            motor.lookAtPoint(Vec3d.ofBottomCenter(pos), Motor.LookMode.FINE);
            statusText = "checking the space above the bucket support";
            return;
        }
        if (bucket && (pos == null || item == Items.BUCKET && !ItemUse.validBucketTarget(item, observed)
                || item != Items.BUCKET && !Perception.isSolidSupport(observed) && !BucketPlacement.accepts(item, observed))) {
            finishActive("refused", "bucket needs a witnessed source or clear placement face", currentTick);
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
        if (bucket && item != Items.BUCKET) {
            pourBucket(player, world, item, pos, currentTick);
            return;
        }
        Item result = bucket ? (observed.isOf(Blocks.WATER) ? Items.WATER_BUCKET : Items.LAVA_BUCKET) : null;
        int damage = stack.getDamage();
        int prior = result == null ? 0 : GuiHands.countItem(player, result);
        boolean accepted;
        if (pos == null) {
            if (food < 0) motor.lookAtAngles(player.getYaw(), -12.0f, Motor.LookMode.FINE);
            if (food < 0 && activeTicks < 6) return;
            player.getInventory().selectedSlot = slot;
            accepted = motor.requestUseOnce();
            if (accepted && food >= 0) motor.requestHoldUse();
        } else if (bucket) {
            Block fluid = observed.getBlock();
            Vec3d eye = player.getEyePos();
            BlockPos source = pos;
            var contact = WaterSearch.contact(eye, source, point -> sourceHit(player, world, eye, source, fluid, point));
            if (contact == null) {
                motor.lookAtPoint(WaterSearch.aim(pos), Motor.LookMode.FINE);
                return;
            }
            motor.lookAtPoint(contact.point(), Motor.LookMode.FINE);
            accepted = motor.useBucket(slot, pos);
        } else {
            accepted = motor.useItemOnBlock(pos, slot);
        }
        if (accepted) pendingUse = new ItemUse(item, count, damage, food, result, prior, pos, currentTick);
    }

    private void pourBucket(ClientPlayerEntity player, ClientWorld world, Item item, BlockPos requested, int tick) {
        var face = BucketPlacement.find(perception, item, requested, cell -> motor.findPlacementHit(cell, true));
        if (face == null) {
            // Re-observe the support and its adjoining cell instead of clicking a different side mid-turn.
            motor.lookAtPoint(Vec3d.ofCenter(requested), Motor.LookMode.FINE);
            statusText = "checking bucket placement face";
            return;
        }
        BlockPos cell = face.support().offset(face.face());
        motor.lookAtPoint(face.point(), Motor.LookMode.FINE);
        if (!BucketPlacement.accepts(item, world.getBlockState(cell))) return;
        if (item == Items.LAVA_BUCKET && player.getBoundingBox().expand(1).intersects(new net.minecraft.util.math.Box(cell))) {
            finishActive("refused", "lava placement too close to player", tick);
            return;
        }
        int carried = GuiHands.countItem(player, item);
        int empty = GuiHands.countItem(player, Items.BUCKET);
        if (motor.useBucket(motor.findHotbarItem(item), cell)) {
            pendingUse = new ItemUse(item, carried, 0, -1, Items.BUCKET, empty, cell, tick);
        }
    }

    private void checkItemUse(ClientPlayerEntity player, ClientWorld world, String target, int tick) {
        ItemUse use = pendingUse;
        ItemStack held = player.getMainHandStack();
        int damage = held.isOf(use.item()) ? held.getDamage() : 0;
        int received = use.exchangedFor() == null ? 0 : GuiHands.countItem(player, use.exchangedFor());
        // Equipping armor changes its slot without reducing the carried count.
        boolean confirmed = use.cell() == null && use.item() instanceof net.minecraft.item.ArmorItem
            ? ArmorKit.wearing(player.getInventory(), use.item())
            : use.confirmed(GuiHands.countItem(player, use.item()), damage,
                player.getHungerManager().getFoodLevel(), received);
        if (confirmed && use.exchangedFor() == Items.BUCKET) {
            // Check the actual clicked cell. A consumed bucket alone doesn't prove a source (e.g. evaporation).
            confirmed = reachableSource(player, world, player.getEyePos(), use.cell(),
                use.item() == Items.LAVA_BUCKET ? Blocks.LAVA : Blocks.WATER);
            if (confirmed) {
                perception.recordObserved(use.cell(), world.getBlockState(use.cell()), false);
                if (use.item() == Items.WATER_BUCKET) {
                    pouredWater = use.cell();
                    miningWaterOwner = obsidianTask() ? active : null;
                }
            }
        }
        if (confirmed) {
            if (use.item() == Items.BUCKET && use.cell().equals(pouredWater)) {
                if (active == miningWaterOwner) obsidianCut.reclaimed(tick);
                pouredWater = null;
                miningWaterOwner = null;
            }
            if (active.kind() == TaskKind.GATHER_BLOCK) {
                pendingUse = null;
                return;
            }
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

    private final DeathMemory.ReturnJourney returnJourney = new DeathMemory.ReturnJourney();

    /** Approach observed ground, then sweep for the supplies still unaccounted for. */
    private void tickRecoverItems(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        BlockPos targetPos = active.pos();
        String dimension = world.getRegistryKey().getValue().toString();
        var rec = deathMemory == null ? null : deathMemory.deathAt(targetPos, dimension);
        if (rec != null) {
            if (rec.recovered()) {
                finishActive("completed", "inventory gains account for all recorded supplies", currentTick);
                return;
            }
            if (rec.itemsBurnedLikely() || !rec.dimension().equals(dimension)) {
                finishActive("failed", "death supplies likely destroyed or in another dimension", currentTick);
                return;
            }
            targetPos = rec.pos();
        }
        if (targetPos == null) {
            finishActive("failed", "no death coordinates recorded", currentTick);
            return;
        }
        BlockPos feet = player.getBlockPos();
        // Drowned items can float or spill onto the bank. Do not route down
        // to the old head-under-water coordinate, even with full air.
        boolean bank = rec != null && rec.cause().equals("drowning");
        double distance = bank ? Math.hypot(feet.getX() - targetPos.getX(), feet.getZ() - targetPos.getZ())
            : Math.sqrt(feet.getSquaredDistance(targetPos));
        var result = returnJourney.observe(active, rec, distance, activeTicks, currentTick);
        if (result == DeathMemory.ReturnJourney.Result.EXPIRED) {
            finishActive("timeout", "estimated drop lifetime elapsed", currentTick);
            return;
        }
        boolean nearby = distance <= DeathMemory.SCATTER_RADIUS;
        if (result == DeathMemory.ReturnJourney.Result.STALLED || player.isSubmergedInWater()
                || player.getAir() < 240 || player.getHealth() <= 6 || player.isOnFire() || player.isInLava()
                || perception.hasIncomingArrow() || behindRetreat(feet, targetPos)
                || threatenedDuringRecovery(player)) {
            String reason = result == DeathMemory.ReturnJourney.Result.STALLED
                ? recoveryStall(distance) : "unsafe to continue recovery";
            finishActive("partial", reason + (rec == null ? "" : "; missing " + rec.missingItems()), currentTick);
            return;
        }
        if (nearby && recoverVisibleDrop(player, targetPos, rec, currentTick)) return;
        if (dropChaseEntityId != -1) {
            dropChaseEntityId = -1;
            route.clear();
            replanCooldown = 0;
        }
        if (distance <= 4.5 || nearby && returnJourney.searching()) {
            route.clear();
            float towardSite = (float) Math.toDegrees(Math.atan2(targetPos.getZ() + .5 - player.getZ(),
                targetPos.getX() + .5 - player.getX())) - 90;
            int sector = returnJourney.searchTicks(activeTicks) / 26 % 4;
            motor.lookAroundHumanized(towardSite + sector * 90, bank ? 38 : 24, 28, 16, currentTick, Motor.LookMode.SCAN);
            statusText = "checking for scattered supplies" + (rec != null && rec.partial() ? " (partial recovery)" : "");
            return;
        }
        if (!nearby && tryLowerTread(player, world, targetPos, currentTick)) return;
        if (!nearby && (currentTick < overlandDetourUntil || ledgeExit != null)) {
            exploreForResources(player, world, currentTick, "traveling overland toward death site");
            return;
        }
        var goal = bank ? Pathfinder.Goal.nearXZ(targetPos.getX(), targetPos.getZ(), 3.0) : Pathfinder.Goal.near(targetPos, 3.0);
        RouteExecutor.Status st = navigateToward(player, goal, Pathfinder.Options.travel(scaffoldCount(player), false), currentTick);
        statusText = "returning to death site (" + Math.round(distance) + "m)";
        if (st == RouteExecutor.Status.STUCK) {
            // Commit through the planner cooldown so a failed approach doesn't turn into
            // one movement tick followed by five idle ticks against the same obstacle.
            route.clear();
            if (nearby) {
                returnJourney.beginSearch(activeTicks);
                return;
            }
            double rad = Math.atan2(targetPos.getZ() - feet.getZ(), targetPos.getX() - feet.getX());
            exploreHeadingRad = pickBestDryHeading(player, world, rad, true, true);
            overlandDetourUntil = currentTick + 40;
            exploreForResources(player, world, currentTick, "traveling overland toward death site");
        }
    }

    static String recoveryStall(double distance) {
        return distance <= DeathMemory.SCATTER_RADIUS ? "no further safe progress at death site"
            : "recovery route stalled " + Math.round(distance) + "m from death site";
    }

    private boolean threatenedDuringRecovery(ClientPlayerEntity player) {
        for (var hostile : perception.visibleHostiles()) {
            if (hostile.isAlive() && hostile.squaredDistanceTo(player) <= 100) return true;
        }
        return false;
    }

    private boolean recoverVisibleDrop(ClientPlayerEntity player, BlockPos site, DeathMemory.DeathRecord rec, int tick) {
        BlockPos feet = player.getBlockPos();
        ItemEntity best = null;
        BlockPos stance = null;
        double bestCost = Double.POSITIVE_INFINITY;
        ItemEntity inspect = null;
        double inspectCost = Double.POSITIVE_INFINITY;
        for (ItemEntity drop : perception.visibleDrops()) {
            BlockPos pos = drop.getBlockPos();
            if (!drop.isAlive() || ignoredDrops.contains(drop.getId()) || behindRetreat(feet, pos)
                    || pos.getSquaredDistance(site) > DeathMemory.SCATTER_RADIUS * DeathMemory.SCATTER_RADIUS
                    || !canPickUp(player, drop.getStack()) || gui.discarded.near(drop.getStack().getItem(), pos, player.age)) continue;
            Item item = drop.getStack().getItem();
            if (rec != null && !rec.notableItems().isEmpty()
                    && !rec.missingItems().containsKey(Registries.ITEM.getId(item).getPath())) continue;
            double cost = player.squaredDistanceTo(drop) - (isHighValueDrop(item) ? 36 : 0);
            if (drop.getId() == dropChaseEntityId) cost -= 100;
            if (cost >= bestCost || perception.isNearKnownLava(pos.getX(), pos.getY(), pos.getZ())) continue;
            BlockPos approach = recoveryStance(feet, pos, this::dryMiningRim);
            if (approach == null) {
                if (cost < inspectCost && dropChaseCounts.getOrDefault(drop.getId(), 0) < 12) {
                    inspect = drop;
                    inspectCost = cost;
                }
                continue;
            }
            if (behindRetreat(feet, approach)) continue;
            bestCost = cost;
            best = drop;
            stance = approach;
        }
        // An entity sighting alone doesn't tell us whether there's a floor.
        // Look for a stance briefly without walking into the unknown.
        if (best == null && inspect != null) {
            route.clear();
            dropChaseCounts.merge(inspect.getId(), 1, Integer::sum);
            motor.lookAtPoint(inspect.getPos(), Motor.LookMode.SCAN);
            statusText = "checking footing near scattered supplies";
            return true;
        }
        if (best == null) return false;
        int id = best.getId();
        if (dropChaseEntityId != id) {
            route.clear();
            replanCooldown = 0;
            dropChaseEntityId = id;
        }
        if (dropChaseCounts.merge(id, 1, Integer::sum) > 80) {
            ignoredDrops.add(id);
            route.clear();
        } else if (safeDirectPickup(player, best) && !player.horizontalCollision) {
            route.clear();
            if (player.distanceTo(best) > .65) motor.moveToward(best.getPos(), false, false, false, true);
        } else if (navigateToward(player, Pathfinder.Goal.near(stance, .5),
                Pathfinder.Options.travel(0, false), tick) == RouteExecutor.Status.STUCK) {
            ignoredDrops.add(id);
            route.clear();
        }
        statusText = "recovering " + best.getStack().getItem().getName().getString();
        return true;
    }

    /** A floating or hazardous drop may be within pickup reach from an observed dry lip. */
    static BlockPos recoveryStance(BlockPos feet, BlockPos drop, java.util.function.Predicate<BlockPos> dry) {
        if (dry.test(drop)) return drop;
        BlockPos best = null;
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos edge = drop.offset(side);
            if (dry.test(edge) && (best == null || edge.getSquaredDistance(feet) < best.getSquaredDistance(feet))) best = edge;
        }
        return best;
    }

    private static int countMatchingItemByName(ClientPlayerEntity player, String target) {
        String clean = VanillaRecipeCatalog.stripNamespace(target);
        if (clean.equals("obsidian")) return GuiHands.countItem(player, Items.OBSIDIAN);
        Item drop = gatheredOreDrop(clean);
        if (drop != null) return GuiHands.countItem(player, drop);
        return gatheredBlockCount(GuiHands.inventoryCounts(player), clean);
    }

    static int gatheredBlockCount(Map<String, Integer> counts, String clean) {
        if (TrunkAccess.exact(clean)) return counts.getOrDefault(clean, 0);
        if (counts.containsKey(clean)) return counts.get(clean);
        int total = 0;
        for (var e : counts.entrySet()) {
            if (e.getKey().contains(clean)) total += e.getValue();
        }
        return total;
    }

    // Keep tactical work outside the strategic ledger. Its presence or
    // disappearance can never retire an order or invalidate a macro reply.
    private boolean fastIdle(int tick) {
        return fastIdle(tick, false);
    }

    private boolean fastIdle(int tick, boolean takingCover) {
        return !dispatchStopped && !diagnosticOrderOnly() && perception != null && !perception.isDiagnosticRevealOres()
            && ("custom".equals(goal) ? !reserveOpeningStance(tick) : !awaitingOpening(tick))
            && !changingPlan && queue.isEmpty() && (!branches.ready() || takingCover && branches.deferred())
            && settlingFast == null
            && (active == null || FieldWork.observation(active));
    }

    private boolean fastBoundary(ClientPlayerEntity player, int tick) {
        if (!fastIdle(tick) || !player.isAlive() || player.isSleeping() || player.isUsingItem()
                || !player.isOnGround() || player.getHealth() <= 10 || player.hurtTime > 0
                || !inventorySettled() || mustFinishAction(tick) || smeltLoaded || smeltRecovery
                || packing != null || harvestPickup != null || leafPickup != null || hunt.committed(tick)
                || foodRecovery.meal.available() || fast.current() == null && motor.isMining()) return false;
        if (fastCanWalk(player, tick)) return true;
        // A worksite, supported water or residual combat timer can forbid
        // travel without ruling out a stationary check of an unresolved exit.
        if (!"custom".equals(goal) || active != null || fast.current() != null && !fast.current().option.stationary()
                || player.isSubmergedInWater() || player.getAir() < 280 || player.isOnFire() || player.isInLava()
                || player.hasVehicle() || player.getVelocity().horizontalLengthSquared() >= .001
                || tick - perception.lastAttackTick() < 40 || tick - perception.lastHurtTick() < 20
                || perception.hasIncomingArrow() || !perception.activeThreats(player).isEmpty()
                || perception.visibleLiving().stream().anyMatch(EndermanEntity.class::isInstance)) return false;
        BlockPos feet = perception.walkingFeet(player);
        return !reflexes.flood.near(feet) && !perception.isNearKnownLava(feet.getX(), feet.getY(), feet.getZ())
            && (dryMiningRim(feet) || FastSites.shallow(perception.remembered(feet.down()),
                perception.remembered(feet), perception.remembered(feet.up())));
    }

    private boolean fastCanWalk(ClientPlayerEntity player, int tick) {
        return !player.isTouchingWater() && placedTablePos == null && !camp.active() && !portal.isActive()
            && !reflexes.inShelter() && !reserveBankForWork(portalOptions.casting())
            && !shoreExit.active() && safeForFood(player, tick)
            && perception.canSurvey(player) && dryMiningRim(perception.walkingFeet(player));
    }

    // A sighted but unfunded pool may coexist with a supply shortfall.
    // Nearby dry opportunities remain useful until the setup is paid or
    // ready. Every step still excludes the project and dangerous terrain.
    static boolean reserveBankForWork(PortalCaster.Quote bank) {
        return bank != null && (bank.inProgress() || PortalOptions.startable(bank));
    }

    boolean newFastChoice(int tick) {
        return rankAdvice && fast.needsRanking(tick);
    }

    boolean offerFast(String id, int basis, int tick) {
        if (!fastIdle(tick)) return false;
        if (!fast.select(id, basis, tick)) return false;
        if (!"custom".equals(goal) || fast.permitsCustom(fast.pendingOption(), tick)) return true;
        fast.invalidate();
        return false;
    }

    private FastSites fastSites(BlockPos feet) {
        return new FastSites(perception, feet, p -> !reflexes.flood.near(p)
            && !behindRetreat(feet, p) && !portal.protects(p) && !camp.owns(p)
            && !portal.protects(p.down()) && !camp.owns(p.down()));
    }

    private FastSites.Needs fastNeeds(ClientPlayerEntity player, int tick) {
        var intent = fast.intent(tick);
        var need = FastSites.Needs.from(intent, GuiHands.countStone(player), GuiHands.countLogs(player),
            GuiHands.countPlanks(player), GuiHands.countItem(player, Items.STICK),
            GuiHands.countEdibleFood(player, false) + countRawMeat(player),
            player.getHungerManager().getFoodLevel(), player.getHealth());
        if (!"custom".equals(goal)) return need;
        return new FastSites.Needs(need.stone() && intent != null && intent.kind() == TaskKind.MINE_STONE,
            need.wood() && intent != null && intent.kind() == TaskKind.GATHER_WOOD,
            need.food() && intent != null && intent.kind() == TaskKind.GATHER_FOOD, need.lava(), need.water());
    }

    private boolean fastDrop(ItemEntity item, ClientPlayerEntity player, FastSites.Needs need, int tick) {
        if (!item.isAlive() || ignoredDrops.contains(item.getId())
                || gui.discarded.near(item.getStack().getItem(), item.getBlockPos(), player.age)
                || !canPickUp(player, item.getStack())) return false;
        var route = fast.route(tick);
        if ("custom".equals(goal) && route != null && route.recover(item.getStack().getItem()))
            return item.isOnGround() || item.isTouchingWater();
        if (!item.isOnGround() || item.isTouchingWater()) return false;
        return need.food() && edibleDrop(player, item)
            || need.stone() && item.getStack().isOf(Items.COBBLESTONE)
            || need.wood() && item.getStack().isIn(ItemTags.LOGS);
    }

    private boolean fastResource(FastWork.Option option, ClientPlayerEntity player, int tick) {
        BlockPos at = option.site();
        if (blacklistedTargets.contains(at) || !canPickUp(player, option.output().getDefaultStack())
                || !perception.witnessedSince(at, tick - 240) || portal.protects(at) || camp.owns(at)
                || behindRetreat(player.getBlockPos(), at) || !safeQuarry(player, at)
                || isLocalTaskOnCooldown(option.kind(), option.berry() ? "food" : option.target(), tick)) return false;
        var pack = player.getInventory();
        if (!option.berry() && (!safeMineSite(player, at)
                || !FastSites.equipped(pack, pack.selectedSlot, option.witness()))) return false;
        return !option.berry() || player.getMainHandStack().isEmpty()
            || player.getMainHandStack().isIn(ItemTags.PICKAXES) || player.getMainHandStack().isIn(ItemTags.AXES);
    }

    com.google.gson.JsonArray fastOptions(ClientPlayerEntity player, int tick) {
        if (fast.expired(tick)) dismissFast(tick, "choice expired");
        if (!fast.available() || !fastBoundary(player, tick)) {
            if (tracer != null) {
                localEvaluation = new JsonObject();
                localEvaluation.addProperty("tick", tick);
                localEvaluation.addProperty("reason", !fast.available() ? "busy_or_spent"
                    : !fastIdle(tick) ? "work_reserved" : "unsafe_or_committed");
            }
            return fast.publish(List.of(), tick);
        }
        var sites = fastSites(perception.walkingFeet(player));
        var need = fastNeeds(player, tick);
        var choices = new ArrayList<FastWork.Option>();
        // Moving through a voluntary look can change which option scores
        // highest. Keep the same ID while the actual site is still usable.
        for (var option : fast.offered())
            if (fastLive(option, sites, player, tick)) choices.add(option);
        boolean custom = "custom".equals(goal);
        boolean walk = fastCanWalk(player, tick);
        if (walk) for (var item : perception.visibleDrops()) {
            if (choices.stream().anyMatch(FastWork.Option::pickup)) break;
            if (!fastDrop(item, player, need, tick)) continue;
            var stand = sites.pickup(item.getPos(), item.isTouchingWater());
            if (stand == null) continue;
            var option = new FastWork.Option(TaskKind.COLLECT_DROPS, Registries.ITEM.getId(item.getStack().getItem()).getPath(),
                item.getBlockPos(), stand, null, null, null, item.getStack().getItem(), item.getId(),
                "Recover a visible supply from dry ground", 60);
            if ((!custom || fast.permitsCustom(option, tick)) && fast.fresh(option, tick)) {
                choices.add(option);
                break;
            }
        }
        if (walk) sites.resources(need, choices, o -> (!custom || fast.permitsCustom(o, tick))
            && fast.fresh(o, tick) && fastResource(o, player, tick));
        var trip = fast.route(tick);
        if (custom && trip != null && choices.stream().noneMatch(FastWork.Option::routeView)) {
            var next = sites.onward(trip, player.getRotationVec(1), walk, o -> fast.fresh(o, tick)
                && (o.stationary() ? active == null && player.getVelocity().horizontalLengthSquared() < .001
                    : !FieldWork.observation(active) || sites.ahead(o, player.getVelocity(), true)));
            if (next != null) choices.add(next);
        }
        if (walk && choices.stream().noneMatch(FastWork.Option::view)
                && (!custom || fast.intent(tick) != null && fast.intent(tick).kind() == TaskKind.EXPLORE)) {
            var view = sites.view(need, tick, player.getRotationVec(1), o -> fast.fresh(o, tick)
                && (!FieldWork.observation(active) || sites.ahead(o, player.getVelocity(), true)));
            if (view != null && (!custom || fast.permitsCustom(view, tick))) choices.add(view);
        }
        if (custom && active == null && player.getVelocity().horizontalLengthSquared() < .001
                && choices.stream().allMatch(FastWork.Option::inspection)) {
            for (var side : Direction.Type.HORIZONTAL) {
                var check = sites.inspection(side);
                if (check == null || !fast.fresh(check, tick)
                        || choices.stream().anyMatch(o -> o.survey().side() == side)) continue;
                Vec3d direction = Vec3d.ofCenter(check.focus()).subtract(player.getEyePos()).normalize();
                if (player.getRotationVec(1).dotProduct(direction) < .94) choices.add(check);
            }
        }
        fast.publish(choices, tick);
        var ranking = fast.rankingOptions();
        if (tracer != null) {
            localEvaluation = new JsonObject();
            localEvaluation.addProperty("tick", tick);
            localEvaluation.addProperty("walk", walk);
            localEvaluation.addProperty("trip", trip == null ? "" : trip.order().kind().name());
            localEvaluation.addProperty("visibleDrops", perception.visibleDrops().size());
            localEvaluation.addProperty("needsMaterial", need.food() || need.wood() || need.stone());
            localEvaluation.addProperty("opportunities", choices.size());
            localEvaluation.addProperty("ranked", ranking.size());
            localEvaluation.addProperty("reason", !ranking.isEmpty() ? "tie"
                : !choices.isEmpty() ? "local" : !walk ? "no_stationary_check" : "no_fresh_action");
        }
        return ranking;
    }

    private boolean fastLive(FastWork.Option o, FastSites sites, ClientPlayerEntity player, int tick) {
        if ("custom".equals(goal) && !fast.permitsCustom(o, tick)) return false;
        if (!o.stationary() && !fastCanWalk(player, tick)) return false;
        if (o.routeView()) return sites.onwardLive(o)
            && (o.stationary() ? active == null && player.getVelocity().horizontalLengthSquared() < .001
                : !FieldWork.observation(active) || sites.ahead(o, player.getVelocity(), false));
        if (o.inspection()) {
            if (active != null || !perception.walkingFeet(player).equals(o.stand())
                    || player.getVelocity().horizontalLengthSquared() >= .001 || sites.revealed(o)) return false;
            var fresh = sites.inspection(o.survey().side());
            return fresh != null && fresh.focus().equals(o.focus());
        }
        if (!sites.reaches(o.stand())) return false;
        var need = fastNeeds(player, tick);
        if (o.view()) return sites.stillUseful(o, need, tick)
            && (!FieldWork.observation(active) || sites.ahead(o, player.getVelocity(), false));
        if (o.pickup()) {
            for (var drop : perception.visibleDrops())
                if (drop.getId() == o.entity() && drop.getBlockPos().equals(o.site())
                        && drop.getStack().isOf(o.output()) && fastDrop(drop, player, need, tick)
                        && o.stand().equals(sites.pickup(drop.getPos(), drop.isTouchingWater()))) return true;
            return false;
        }
        return o.equals(sites.resource(need, o.stand(), o.site())) && fastResource(o, player, tick);
    }

    private void fastReceipt(FastWork.Attempt run, String result, String evidence, int tick) {
        var receipt = run.receipt(result, evidence, tick);
        receiptObserver.accept(receipt);
        if (tracer != null) tracer.event("fast_finish", "tick", tick, "id", receipt.id(), "outcome", result, "detail", evidence);
    }

    private boolean finishFast(String outcome, String reason, int tick) {
        var run = fast.current();
        if (run == null) return false;
        fast.finish();
        if (motor != null && run.aim == motor.aimRevision()) motor.clearAim();
        fastReceipt(run, outcome, reason, tick);
        return false;
    }

    private void dismissFast(int tick, String reason) {
        if (fast.pending() && tracer != null)
            tracer.event("fast_withdrawn", "tick", tick, "id", fast.pendingId(), "reason", reason);
        fast.invalidate();
        var run = fast.current();
        if (run == null) return;
        // Do not hand the same item to incidental collecting on the
        // next tick. A new explicit collection still has authority.
        if (run.option.output() != null) {
            releasedPickup = run.option;
            releasedAt = tick;
        }
        // A release may arrive before the next break event. Never swing or
        // steer again for this job. Reconcile only the issued effect.
        if (run.committed >= 0 || run.lastSwing >= 0 && tick - run.lastSwing <= 2) {
            fast.finish();
            if (motor != null && run.aim == motor.aimRevision()) motor.clearAim();
            settlingFast = run;
            if (tracer != null) tracer.event("fast_release", "id", run.task.id(), "reason", reason);
        } else finishFast("replaced", reason, tick);
    }

    private void fastBreak(FastWork.Attempt run) {
        if (run.lastSwing >= 0 && run.committed < 0 && motor.lastBrokenTick() >= run.start
                && run.option.site().equals(motor.lastBrokenBlock()) && motor.lastBrokenState() == run.option.witness())
            run.committed = motor.lastBrokenTick();
    }

    private void settleFast(ClientPlayerEntity player, int tick) {
        var run = settlingFast;
        if (run == null) return;
        fastBreak(run);
        if (run.committed >= 0 && inventorySettled() && player.getBlockPos().getSquaredDistance(run.option.site()) <= 9
                && run.gained(item -> GuiHands.countItem(player, item))) {
            fastReceipt(run, "completed", "nearby inventory gain after release", tick);
        } else if (run.committed >= 0 ? tick - run.committed > 20 : tick - run.lastSwing > 2) {
            fastReceipt(run, "partial", "released without a confirmed pickup", tick);
        } else return;
        settlingFast = null;
    }

    private boolean seekScreen(ClientPlayerEntity player, int tick) {
        if (escapeHeading == null || tick - escapedAt < 100 || tick - escapedAt >= 300
                || !fastIdle(tick, true) || active != null || !player.isAlive() || player.isSleeping() || player.isUsingItem()
                || !player.isOnGround() || player.hasVehicle() || player.isTouchingWater() || player.isOnFire() || player.isInLava()
                || player.hurtTime > 0 || !inventorySettled() || mustFinishAction(tick) || motor.isMining()
                || smeltLoaded || smeltRecovery || packing != null || harvestPickup != null || leafPickup != null || hunt.committed(tick)
                || placedTablePos != null || shoreExit.active() || reserveBankForWork(portalOptions.casting())
                || camp.active() || portal.isActive() || reflexes.inShelter()
                || foodRecovery.meal.available() || perception.isCombatFlowActive() || perception.hasIncomingArrow()
                || tick - perception.lastAttackTick() < 40 || tick - perception.lastHurtTick() < 20) return false;
        var mob = FastWork.AfterFlight.closing(perception.activeThreats(player));
        if (mob == null) return false;
        var sites = fastSites(perception.walkingFeet(player));
        var next = fast.cover.next(sites, player.getPos(), escapedAt, tick, mob);
        if (next == null || !FastSites.dry(client.world.getBlockState(next.down()),
                client.world.getBlockState(next), client.world.getBlockState(next.up()))) return false;
        motor.moveToward(Vec3d.ofBottomCenter(next), false, false, false, false);
        statusText = "moving behind observed cover";
        return true;
    }

    private boolean tickFast(ClientPlayerEntity player, int tick) {
        boolean local = fast.current() == null && !fast.pending();
        if (local && seekScreen(player, tick)) return true;
        if (local && active != null) return false;
        // A missing adviser never disables consideration of approved local
        // opportunities. Observe only on an ordinary, admitted visit.
        if (local && acceptedOrdinaryWork && fast.available() && tick >= nextOptions) {
            nextOptions = tick + 5;
            fastOptions(player, tick);
        }
        if (local && !fast.canContinue(tick) && fast.offered().isEmpty()) return false;
        if (!fastBoundary(player, tick)) {
            if (!local) dismissFast(tick, "unsafe to start");
            return false;
        }
        var feet = perception.walkingFeet(player);
        var sites = fastSites(feet);
        if (local && !fast.selectLocal(tick, rankAdvice, option -> (acceptedOrdinaryWork || option.inspection())
                && fastLive(option, sites, player, tick))
                && (!fastCanWalk(player, tick) || !perception.visibleDrops().isEmpty()
                || !fast.continueRoute(sites, player.getRotationVec(1), tick, o -> !behindRetreat(feet, o.focus())
                    && sites.ahead(o, player.getVelocity(), false)))) return false;
        var run = fast.current();
        if (run == null) {
            String pending = fast.pendingId();
            boolean advised = fast.advised();
            run = fast.claim(tick, o -> fastLive(o, sites, player, tick), item -> GuiHands.countItem(player, item));
            if (run == null) {
                if (tracer != null) tracer.event("fast_withdrawn", "tick", tick, "id", pending, "reason", "opportunity changed");
                return false;
            }
            route.clear();
            if (tracer != null) {
                var start = new com.google.gson.JsonObject();
                start.addProperty("tick", tick);
                start.addProperty("id", run.task.id());
                start.addProperty("monoNs", Long.toString(System.nanoTime()));
                start.addProperty("selectedBy", advised ? "adviser" : "actor");
                start.addProperty("kind", run.task.kind().name().toLowerCase());
                start.addProperty("target", run.task.target());
                start.addProperty("pos", run.task.pos().toShortString());
                if (run.option.view()) start.addProperty("bearing", run.option.survey().side().asString());
                var trip = fast.route(tick);
                if (trip != null && (run.option.routeView() || run.option.pickup())) {
                    start.addProperty("after", trip.order().id());
                    start.addProperty("priorOutcome", trip.receipt().outcome());
                }
                tracer.event("fast_start", start);
            }
        }
        effortTask = run.task;
        boolean working = fastStep(run, sites, player, tick);
        if (working) run.aim = motor.aimRevision();
        return working;
    }

    private boolean fastStep(FastWork.Attempt run, FastSites sites, ClientPlayerEntity player, int tick) {
        var option = run.option;
        BlockPos at = option.site(), feet = perception.walkingFeet(player);
        fastBreak(run);
        if (option.view() && sites.revealed(option))
            return finishFast("completed", "new terrain witnessed", tick);
        if (!option.view() && run.gained(i -> GuiHands.countItem(player, i))) {
            if (at.getSquaredDistance(feet) > 9 || !option.pickup() && run.committed < 0)
                return finishFast("partial", "inventory changed before collection", tick);
            return finishFast("completed", "nearby inventory gain", tick);
        }
        if (tick - run.start >= option.maxTicks()) return finishFast("partial", "local attempt expired", tick);
        if (run.committed >= 0) {
            if (tick - run.committed > 20) return finishFast("partial", "pickup unconfirmed", tick);
            statusText = "waiting for the harvested drop";
            for (var drop : perception.visibleDrops()) {
                if (!drop.isAlive() || !drop.getStack().isOf(option.output()) || !drop.isOnGround()
                        || at.getSquaredDistance(drop.getBlockPos()) > 4 || !sites.reaches(drop.getBlockPos())
                        || !safeDirectPickup(player, drop) || gui.discarded.near(option.output(), drop.getBlockPos(), player.age)) continue;
                if (player.distanceTo(drop) > .65) motor.moveToward(drop.getPos(), false, false, false, true);
                statusText = "collecting the harvested drop";
                break;
            }
            return true;
        }
        if (!fastLive(option, sites, player, tick)) return finishFast("partial", "opportunity changed", tick);
        if (!feet.equals(option.stand())) {
            BlockPos step = sites.step(option.stand());
            if (step == null || run.stalled(tick, player.getPos().distanceTo(Vec3d.ofBottomCenter(option.stand())))
                    || !FastSites.dry(client.world.getBlockState(step.down()), client.world.getBlockState(step),
                        client.world.getBlockState(step.up()))) return finishFast("blocked", "dry approach interrupted", tick);
            motor.moveToward(Vec3d.ofBottomCenter(step), false, false, false, true);
            statusText = option.view() ? "approaching a new viewpoint" : "approaching nearby supplies";
            return true;
        }
        if (run.arrived < 0) run.arrived = tick;
        if ("dry_flank".equals(option.target()))
            return finishFast("completed", "reached dry ground past the obstruction", tick);
        if (option.view()) {
            Vec3d focus = Vec3d.ofCenter(option.focus());
            boolean aligned = player.getRotationVec(1).dotProduct(focus.subtract(player.getEyePos()).normalize()) > .98;
            run.looking = aligned ? run.looking + 1 : 0;
            // One full four-phase sight fan is enough once aimed.
            if (run.looking >= 4 || tick - run.arrived > 22)
                return finishFast("partial", "no new sight line", tick);
            motor.lookAtPoint(focus, Motor.LookMode.SCAN);
            statusText = "checking beyond the observed approach";
            return true;
        }
        if (option.pickup()) {
            if (tick - run.arrived > 12) return finishFast("partial", "drop stayed out of reach", tick);
            statusText = "collecting a nearby supply";
            motor.moveToward(Vec3d.ofBottomCenter(option.stand()), false, false, false, true);
            return true;
        }
        if (client.world.getBlockState(at) != option.witness() || !canAimAt(player, at))
            return finishFast("blocked", "no safe contact", tick);
        if (option.berry()) {
            statusText = "picking ripe berries";
            var ray = player.raycast(Math.min(player.getBlockInteractionRange(), Motor.REACH), 1, false);
            if (ray instanceof net.minecraft.util.hit.BlockHitResult hit
                    && ray.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK && hit.getBlockPos().equals(at)) {
                if (motor.interactBlock(at)) run.committed = tick;
            } else motor.lookAtPoint(Vec3d.ofCenter(at), Motor.LookMode.FINE);
            return true;
        }
        statusText = "gathering a nearby " + (option.kind() == TaskKind.MINE_STONE ? "stone block" : "log");
        motor.minePassage(at, () -> fast.current() == run && fastIdle(tick)
            && perception.walkingFeet(player).equals(option.stand()) && canMineNow(player) && safeForFood(player, tick)
            && safeMineSite(player, at) && !portal.protects(at) && FastSites.usableTool(player.getMainHandStack(), option.witness()));
        if (motor.isMining()) run.lastSwing = tick;
        return true;
    }

    private static boolean conditionalTravel(Task work) {
        return work != null && "field".equals(work.source()) && FieldWork.travel(work);
    }

    private TravelHandoff handoff(ClientPlayerEntity player, int tick) {
        boolean settling = changingPlan || !inventorySettled() || player.isUsingItem()
            || !player.isOnGround() && !player.isTouchingWater() && !player.isInLava() && !player.hasVehicle();
        String blocked = "";
        if (dispatchStopped) blocked = "dispatch stopped";
        else if (player.hasVehicle() || player.isTouchingWater() || player.isInLava() || player.isOnFire()
                || player.getHealth() <= 10 || player.hurtTime > 0 || tick - perception.lastAttackTick() < 20)
            blocked = "unsafe departure";
        return new TravelHandoff(perception.walkingFeet(player), blocked, perception.hasIncomingArrow(),
            perception.activeThreats(player), settling);
    }

    private String refusal(Task next, TravelHandoff here) {
        if (behindRetreat(here.feet(), next.pos())) return "route leads back toward pursuers";
        return here.refusal(next, perception, route);
    }

    private String refusal(EndBranches.Rule rule, TravelHandoff here) {
        if (branches.ready() && "blind".equals(rule.when()) && perception.outlook.openHere(here.feet()))
            return "a new opening is visible";
        if (rule.next().kind() == TaskKind.NAVIGATE) {
            if (rule.landmark() == null && rule.landing() == null) return "waypoint not observed at admission";
            var seen = perception.getObserved(rule.next().pos());
            if (rule.landmark() != null && (seen == null || !seen.isOf(rule.landmark())))
                return "waypoint changed since admission";
            if (rule.landing() != null) {
                if (behindRetreat(here.feet(), rule.next().pos()) || behindRetreat(here.feet(), rule.landing()))
                    return "route leads back toward pursuers";
                return here.refusal(rule.next(), perception, route, rule.landing());
            }
        }
        String denied = refusal(rule.next(), here);
        if (denied.isEmpty() && rule.next().kind() == TaskKind.SEARCH_ROOMS) {
            if (client == null || client.world == null || client.world.getRegistryKey() != World.OVERWORLD)
                return "masonry probe requires an Overworld landing";
            var player = client.player;
            if (!ActorObservations.canStart(player, this, perception) || player.getHealth() < 14
                    || player.getHungerManager().getFoodLevel() < 10 || !safeForFood(player, lastTick)
                    || !perception.canSurvey(player) || !LocalObservation.ExitWalk.tread(perception, here.feet()))
                return "unsafe to check masonry";
            if (!observation.canApproachMasonry(perception, here.feet(),
                    p -> !behindRetreat(here.feet(), p) && !reflexes.flood.near(p)
                        && !portal.protects(p) && !camp.owns(p)))
                return "no witnessed dry approach to masonry in this visit";
            if (!hasPocketTool(player, Blocks.STONE_BRICKS.getDefaultState())) return "no usable pick for masonry";
        }
        if (denied.isEmpty() && rule.next().kind() == TaskKind.EXPLORE && LocalObservation.EXITS.equals(rule.next().target())) {
            var player = client == null ? null : client.player;
            if (player != null && (!player.isOnGround() || player.getHealth() < 14 || !perception.canSurvey(player)
                    || !safeForFood(player, lastTick) || player.getHungerManager().getFoodLevel() < 10))
                return "unsafe to check passage exits";
            if (exitRoute(rule.next().id(), here.feet(), player == null ? Vec3d.ZERO : player.getRotationVec(1),
                    rule.next().count()) == null) return "no new exit on observed ground";
        }
        return denied;
    }

    void publishBranches(com.google.gson.JsonObject root, ClientPlayerEntity player, int tick) {
        var here = handoff(player, tick);
        boolean idle = queue.isEmpty() && (active == null || FieldWork.observation(active));
        root.add("fieldWork", fieldWork.summary(idle, FieldWork.travel(active) && !here.settling(),
            fieldConditions(player, tick, here.forecast(idle), true)));
        publishBranches(root, here);
    }

    void publishBranches(com.google.gson.JsonObject root, TravelHandoff here) {
        if (fieldWork.departureTick() >= 0) root.addProperty("fieldDepartureTick", fieldWork.departureTick());
        branches.publish(root, this, next -> refusal(next, here));
    }

    private FieldWork.Conditions fieldConditions(ClientPlayerEntity player, int tick, TravelHandoff here, boolean preview) {
        return new FieldWork.Conditions(safeExcavationMode, this::satisfiedNow,
            request -> resolveFieldTask(request, player, tick, preview), task -> refusal(task, here));
    }

    Task dispatchOrder(int tick, java.util.function.Supplier<TravelHandoff> view) {
        if (dispatchStopped) return null;
        if (!queue.isEmpty() || !branches.ready()) return queue.pollFirst();
        var here = view.get();
        if (here.settling()) return null;
        var next = branches.take(tick, here.feet(), task -> refusal(task, here));
        if (next == null && branches.ready()) statusText = "rechecking departure after danger";
        if (next != null) {
            fieldWork.departed(tick);
            if (tracer != null) tracer.event("field_order", "id", next.id(), "kind", next.kind().name().toLowerCase(),
                "target", next.target(), "count", next.count());
        }
        return next;
    }

    private Task fieldTask(ClientPlayerEntity player, int tick, boolean idle) {
        var here = handoff(player, tick);
        if (here.settling() || !here.blocked().isEmpty() || here.incoming()) return null;
        Task next = fieldWork.choose(idle, player.getBlockPos(), tick, fieldConditions(player, tick, here, false));
        if (next != null && tracer != null) {
            tracer.event("field_order", "id", next.id(), "kind", next.kind().name().toLowerCase(),
                "target", next.target(), "count", next.count());
        }
        return next;
    }

    private boolean suppliedBatch(ClientPlayerEntity player, String target, int count, int tick) {
        if (!inventorySettled() || !unfinishedSmelts.isEmpty() || smeltRecovery || changingPlan
                || player.getHealth() <= 10 || reflexes.flood.near(player.getBlockPos())
                || isLocalTaskOnCooldown(TaskKind.SMELT, target, tick)) return false;
        if (packing != null && packing.item == Items.FURNACE && packing.fresh()
                && player.getBlockPos().getSquaredDistance(packing.site) <= 36
                && player.getWorld().getBlockState(packing.site).isOf(Blocks.FURNACE)
                && !camp.reservesFurnace(packing.site)) return fundedAtFurnace(player, target, count);
        return suppliedBatch(player.getInventory(), target, count, resolveSmeltInput(target, player),
            player.getWorld().getFuelRegistry()::getFuelTicks);
    }

    private boolean fundedAtFurnace(ClientPlayerEntity player, String target, int count) {
        return suppliedBatch(player.getInventory(), target, count, resolveSmeltInput(target, player),
            player.getWorld().getFuelRegistry()::getFuelTicks, true);
    }

    static boolean suppliedBatch(net.minecraft.entity.player.PlayerInventory pack, String target, int count,
                                 Item input, java.util.function.ToIntFunction<ItemStack> burn) {
        return suppliedBatch(pack, target, count, input, burn, false);
    }

    static boolean suppliedBatch(net.minecraft.entity.player.PlayerInventory pack, String target, int count,
                                 Item input, java.util.function.ToIntFunction<ItemStack> burn, boolean placed) {
        var output = resolveSmeltOutput(input);
        if (input == null || output == null) return false;
        boolean meals = "raw_meat".equals(target);
        Item[] inputs = meals ? RawFood.MEATS : new Item[]{input};
        int raw = 0, carried = meals ? 0 : pack.count(output);
        for (Item item : inputs) {
            raw += GuiHands.furnaceStock(pack, item);
            if (meals) carried += pack.count(cookedOf(item));
        }
        return FurnaceBatch.supplied(count, carried, raw, GuiHands.reservedCooks(pack, burn),
            placed || GuiHands.furnaceStock(pack, Items.FURNACE) > 0)
            && GuiHands.coldLoads(pack, inputs, count - carried, burn);
    }

    static boolean fundedFirstLoad(Task work, Item input, int needed, net.minecraft.entity.player.PlayerInventory pack,
                                   java.util.function.ToIntFunction<ItemStack> burn) {
        if (!"field".equals(work.source())) return true;
        return GuiHands.coldLoads(pack, "raw_meat".equals(work.target()) ? RawFood.MEATS : new Item[]{input}, needed, burn);
    }

    private Task resolveFieldTask(Task task, ClientPlayerEntity player, int tick, boolean preview) {
        if (isLocalTaskOnCooldown(task.kind(), task.target(), tick)) return null;
        // A clear departure can still be too soon to turn away from a
        // pursuer. Apply the actual skill's guard before spending the grant.
        if (task.kind() == TaskKind.GATHER_FOOD) return safeForFood(player, tick) ? task : null;
        var feet = player.getBlockPos();
        BlockPos at;
        switch (task.kind()) {
            case CRAFT -> {
                if (!inventorySettled() || changingPlan || !unfinishedSmelts.isEmpty() || smeltRecovery) return null;
                var recipe = parseRecipe(task.target());
                if (recipe == null || recipe.batch != task.count()) return null;
                if (recipe == GuiHands.RecipeId.FURNACE && findNearbyWorkstation(player, client.world, Blocks.FURNACE, 10.0) != null)
                    return null;
                boolean table = (recipe.needsTable || recipe == GuiHands.RecipeId.CRAFTING_TABLE)
                    && findNearbyWorkstation(player, client.world, Blocks.CRAFTING_TABLE, 10.0) != null;
                return CraftCapacity.readyForReserve(player.getInventory(), player.currentScreenHandler, recipe, table)
                    ? task : null;
            }
            case SMELT -> {
                return suppliedBatch(player, task.target(), task.count(), tick) ? task : null;
            }
            case CAST_PORTAL -> {
                if (portal.isActive() || portalOptions.choose(task.target()) == null)
                    return null;
                if (preview && tick - portalOptions.tick() > 30) return null;
                var price = preview ? portalOptions : PortalOptions.observe(player, client.world, perception, portal, caves.lava, tick,
                    isUndergroundOrRoofed(player, client.world));
                String method = price.choose(task.target());
                if (tick < portalRetryAfterTick && !"frame".equals(method)) return null;
                return method == null ? null : new Task(task.id(), task.kind(), method, 1, null, task.safeMode(), task.source());
            }
            case EXPLORE_CAVE -> {
                if (active != null && (TaskPolicy.lavaSurvey(active)
                        || active.kind() == TaskKind.EXPLORE_CAVE && SurfaceSurvey.lava(active.target()))) return null;
                var view = portalOptions.lead();
                return view != null && view.available() && tick - portalOptions.tick() < 30
                    && hasAnyPickaxe(player) ? task : null;
            }
            case MINE_ORE -> {
                var kind = gatherOreKind(task.target());
                if (kind == null || OreDeposits.suitableUses(kind, player.getInventory()) == 0) return null;
                at = new OreDeposits(perception, player.getPos(), canMineNow(player), reflexes.flood::protects)
                    .prospect(kind, true, blacklistedTargets,
                        p -> !MiningFace.supports(player.getBoundingBox(), p) && accessibleOre(player, feet, p, tick));
            }
            case FILL_WATER -> {
                if (GuiHands.countItem(player, Items.BUCKET) == 0) return null;
                at = perception.observedWater().stream().filter(p -> p.getSquaredDistance(feet) <= 12 * 12)
                    .filter(p -> {
                        var seen = perception.getObserved(p);
                        return seen != null && seen.getFluidState().isStill()
                            && seen.getFluidState().isIn(net.minecraft.registry.tag.FluidTags.WATER);
                    }).min(java.util.Comparator.comparingDouble(feet::getSquaredDistance)).orElse(null);
            }
            case GATHER_WOOD -> at = findImmediateReachableLog(player, client.world);
            case GATHER_FLINT -> at = perception.nearestObserved(perception.observedGravel(), feet, 12, blacklistedTargets);
            case MINE_STONE -> {
                if (!hasAnyPickaxe(player)) return null;
                at = perception.nearestObserved(perception.observedStone(), feet, 6, blacklistedTargets);
            }
            default -> { return null; }
        }
        if (at == null || behindRetreat(feet, at)) return null;
        return new Task(task.id(), task.kind(), task.target(), task.count(), at, task.safeMode(), task.source());
    }

    private LocalObservation.Site worksiteView(BlockPos pad) {
        var site = portal.site();
        if (site == null) return null;
        BlockPos focus = site.a2().up();
        BlockState observed = perception.getObserved(focus);
        return new LocalObservation.Site(pad, focus, portal.frameBlocks(), portal.ignited(),
            observed == null ? null : observed.getBlock());
    }

    private void tickExitWalk(ClientPlayerEntity player, int tick) {
        var walk = observation.exits;
        // Admission uses the walking surface. Using the block containing
        // the feet here rejects the very same stance on recessed ground.
        var feet = perception.walkingFeet(player);
        if (changingPlan || dispatchStopped || !perception.canSurvey(player) || !safeForFood(player, tick)
                || LocalObservation.FOOTING.equals(active.target()) && !quietFooting(player, tick)
                || player.isTouchingWater() || player.getHealth() < 14 || player.getHungerManager().getFoodLevel() < 10
                || !inventorySettled() || player.isUsingItem() || activeTicks > 300) {
            finishActive("partial", "passage check interrupted", tick);
            return;
        }
        if (caveJourney.active()) caveJourney.observe(player.getPos(),
            client.world.getBiome(feet).getKey().map(k -> k.getValue().getPath()).orElse("unknown"),
            Math.toRadians(player.getYaw() + 90), tick);
        if (!route.hasPlan() || !walk.owns(route.currentPlan())) {
            if (!player.isOnGround()) return;
            if (caveJourney.active() && caveJourney.reached()) {
                finishActive("completed", "covered the requested passage distance", tick);
                return;
            }
            var next = exitRoute(active.id(), feet, player.getRotationVec(1), active.count());
            if (next == null) {
                finishActive("partial", "no further witnessed exit within the walk budget", tick);
                return;
            }
            walk.start(active.id(), next);
            route.setPlan(next);
        }
        var target = route.currentPlan().bestNode();
        if (!LocalObservation.ExitWalk.tread(perception, target) || behindRetreat(feet, target)) {
            finishActive("partial", "passage landing changed", tick);
            return;
        }
        statusText = "checking an exit along observed ground";
        var status = route.tick(tick, false);
        if (status == RouteExecutor.Status.INVALIDATED || status == RouteExecutor.Status.STUCK)
            finishActive("partial", "passage walk blocked", tick);
    }

    private void endObservation(int tick) {
        statusText = "awaiting route at last safe footing";
        finishActive("replaced", statusText, tick);
    }

    private void inspectWorksite(ClientPlayerEntity player, int tick) {
        BlockPos pad = active.pos();
        var view = portal == null || !pad.equals(portal.nearbyWorksite(player.getBlockPos())) ? null : worksiteView(pad);
        if (view == null || activeTicks >= 80 || perception.witnessedSince(view.focus(), tick - 1)) {
            // A first sighting during this check belongs to this same look.
            if (view != null) observation.inspect(view);
            endObservation(tick);
            return;
        }
        // Re-establish a view without paying for another attempt. Only the
        // model can authorize further construction or travel to another site.
        if (player.getBlockPos().getSquaredDistance(pad) > 4 && activeTicks < 60) {
            statusText = "returning to view the unfinished worksite";
            navigateToward(player, Pathfinder.Goal.near(pad, 1.5),
                new Pathfinder.Options(false, false, false, false, false, true, 1, 0), tick);
        } else if (observation.takeSiteLook()) {
            statusText = "checking the unfinished worksite";
            route.clear();
            Vec3d point = Vec3d.ofCenter(view.focus());
            motor.lookAtPoint(point, Motor.LookMode.SCAN);
            perception.inspectChannelPoint(point);
        } else {
            endObservation(tick);
        }
    }

    /** A gap can settle a pickup or inspect a new view. Only explicit orders
     * can start another search, supply run or construction project. */
    private Task observeWhileWaiting(ClientPlayerEntity player) {
        statusText = diagnosticOrderOnly() ? "awaiting diagnostic order" : "awaiting route at last safe footing";
        if (diagnosticOrderOnly()) return null;
        if (client.world != null && findNearbyValuableDrop(player, 8.0) != null) {
            return localTask(TaskKind.COLLECT_DROPS, "drops", 1, null);
        }
        if (client.world == null || !surfaceSupplies(client.world.getRegistryKey())) return null;
        BlockPos feet = player.getBlockPos();
        BlockPos unfinished = portal == null ? null : portal.nearbyWorksite(feet);
        if (unfinished != null) {
            return observation.inspect(worksiteView(unfinished))
                ? localTask(TaskKind.EXPLORE, "inspect", 1, unfinished) : null;
        }
        if (isUndergroundOrRoofed(player, client.world)) {
            // A nearby sound is useful evidence, not an instruction to abandon this site.
            if (caves == null || !observation.checkPassages(lastTick)) return null;
            BlockPos view = caves.selectBestCaveFrontier(perception, feet, player.getYaw(),
                player.getBlockY(), null, perception.nearestCaveLight(feet, 24, null), lastTick);
            return observation.inspectPassage(view) ? localTask(TaskKind.EXPLORE, "inspect", 1, null) : null;
        }
        var price = portalOptions.casting();
        return !reserveOpeningStance(lastTick) && observation.scout(feet, LocalObservation.keepBank(price))
            ? localTask(TaskKind.EXPLORE, "surface", 12, null) : null;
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
        if (world.getRegistryKey() == World.OVERWORLD && belowSurfaceRim(player)) return true;
        return CaveExplorer.isInsideNaturalCave(feet.getY(),
            world.getLightLevel(net.minecraft.world.LightType.SKY, feet), hasRockRoofAbove(world, feet));
    }

    private void beginRecovery(BlockPos site, Item item) {
        packing = new WorkstationRecovery(site, item, GuiHands.countItem(client.player, item));
    }

    private void endRecovery() {
        packing = null;
        route.clear();
    }

    private void releaseWorkstation(String reason) {
        if (tracer != null) tracer.event("workstation_release", "item", Registries.ITEM.getId(packing.item).getPath(),
            "reason", reason, "pos", packing.site.toShortString());
        endRecovery();
    }

    private boolean tickRecovery(ClientPlayerEntity player, ClientWorld world, int tick) {
        var job = packing;
        BlockPos site = job.site;
        if (job.takeSwap() && (gui.state() == GuiHands.State.DONE || gui.state() == GuiHands.State.FAILED))
            gui.acknowledgeDone();
        if (job.item == Items.FURNACE && (unfinishedSmelts.containsKey(site) || camp.reservesFurnace(site))) {
            releaseWorkstation("reserved furnace");
            return false;
        }
        // A retreat can put the old site well beyond a local approach.
        if (player.getBlockPos().getSquaredDistance(site) > 16 * 16) {
            releaseWorkstation("out of range");
            return false;
        }
        BlockState block = world.getBlockState(site);
        boolean reachable = block.getBlock().asItem() == job.item && motor.findAimPoint(site) != null;
        var step = job.next(block, player.getInventory(), reachable, motor.breakingProgress(site));
        switch (step) {
            case COLLECT -> {
                ItemEntity drop = observedDrop(job.item, site, 5);
                if (pursueDrop(player, job.claim(), job.item, drop, job.pickupTicks())) return true;
            }
            case PREPARE_PICK -> {
                gui.startHotbarSwap(stack -> stack.isSuitableFor(block));
                statusText = "preparing pickaxe for furnace";
                return true;
            }
            case MAKE_ROOM -> {
                // Packing suppresses background triage. Ask for just the one
                // actual vacancy, with the usual safe turn and live click guard.
                if (canTurnToDiscard(player) && !route.isMidPillar() && !route.isMidBridge()
                        && !perception.hasIncomingArrow()) {
                    var slots = InventoryTriage.chooseSlotsToDiscard(player, protectedStock(), 1, gui.discarded);
                    if (!slots.isEmpty() && startTurnAwayDrop(player, List.of(slots.getFirst()))) {
                        statusText = "making room for workstation";
                        return true;
                    }
                }
                // Recheck the block and inventory before releasing the site.
                return true;
            }
            case STRIKE -> {
                motor.minePassage(site, () -> packing == job && job.permits(block, player.getMainHandStack(), player.getInventory()));
                statusText = "picking up workstation";
                return true;
            }
            case CONFIRM -> {
                statusText = "checking workstation break";
                return true;
            }
            case APPROACH -> {
                boolean close = player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(site)) <= 3.8 * 3.8;
                var goal = close ? Pathfinder.Goal.near(site, 1.45) : Pathfinder.Goal.interactReach(site, 3.4);
                var result = navigateToward(player, goal,
                    Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true), tick);
                if (result == RouteExecutor.Status.STUCK || result == RouteExecutor.Status.COMPLETE) {
                    BlockPos blocker = findSafeOccludingBlock(player, world, site);
                    if (blocker != null) {
                        motor.mineBlock(blocker, true, false);
                        statusText = "clearing view to workstation";
                        return true;
                    }
                    var after = job.approachResult(result);
                    if (after == WorkstationRecovery.Step.CONFIRM) {
                        statusText = "checking workstation break";
                        return true;
                    }
                    if (after == WorkstationRecovery.Step.STALLED) {
                        releaseWorkstation("no approach");
                        return true;
                    }
                }
                statusText = "approaching workstation to recover";
                return true;
            }
            case CHANGED, STALLED, NO_TOOL, FULL -> {
                releaseWorkstation(step.name());
                return false;
            }
        }
        endRecovery();
        return false;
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

    private boolean pursueDrop(ClientPlayerEntity player, PickupClaim claim, Item item, ItemEntity visible, int claimTick) {
        BlockPos at = visible == null ? claim.target() : visible.getBlockPos();
        Vec3d spot = visible == null ? Vec3d.ofBottomCenter(at) : visible.getPos();
        PickupClaim.Result result = claim.observe(claimTick, GuiHands.countItem(player, item), visible == null ? null : at,
            player.getPos().squaredDistanceTo(spot) < .75 * .75);
        if (result == PickupClaim.Result.COLLECTED || result == PickupClaim.Result.EXPIRED) {
            // A full pack does not make an item unreachable. Check the
            // witnessed stack too, since its components may prevent a merge.
            if (result == PickupClaim.Result.EXPIRED && visible != null && canPickUp(player, visible.getStack()))
                ignoredDrops.add(visible.getId());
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
                Pathfinder.Options.surface(scaffoldCount(player), false), lastTick);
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

    private boolean followStairs(ClientPlayerEntity player, BlockPos destination, double range, int tick) {
        if (route.hasPlan()) {
            if (!travelProgress.retracing(route.currentPlan())) return false;
        } else {
            if (!player.isOnGround() || player.isTouchingWater() || replanCooldown > 0) return false;
            BlockPos feet = travelFeet(player);
            var plan = destination != null && destination.getY() < feet.getY()
                ? travelProgress.descentRoute(pathfinder, perception, player, feet, destination, range, tick)
                : travelProgress.stairRoute(pathfinder, perception, player, feet, destination, tick);
            if (plan == null || behindRetreat(player.getBlockPos(), plan.bestNode())) return false;
            route.setPlan(plan);
        }
        statusText = "retracing the stairs to " + route.currentPlan().bestNode().toShortString();
        RouteExecutor.Status st = route.tick(tick, true);
        if (st != RouteExecutor.Status.RUNNING) {
            if (st != RouteExecutor.Status.COMPLETE) travelProgress.blockStairs(tick);
            route.clear();
            replanCooldown = 0;
        }
        return true;
    }

    private boolean leaveSurfaceOverhang(ClientPlayerEntity player, int tick) {
        if (!terrainTask() || overlandWaypoint || route.hasPlan() || passage.target() != null
                || player.isTouchingWater() || player.isInLava() || player.hasVehicle()
                || player.isUsingItem() || motor.isMining() || committedOreWork() || hunt.committed(tick)
                || reflexes.flood.near(player.getBlockPos()) || perception.hasIncomingArrow()
                || !perception.visibleHostiles().isEmpty() || client.world.isSkyVisible(player.getBlockPos())
                || !hasRockRoofAbove(client.world, player.getBlockPos())) return false;
        // Don't start an excavation in the middle of the jump into cover.
        if (!player.isOnGround()) {
            if (player.isClimbing() || !passage.nearExterior(player.getBlockPos(), tick)) return false;
            statusText = "settling on the ledge under cover";
            return true;
        }
        var plan = passage.leaveCover(pathfinder, perception, player, player.getBlockPos(), tick,
            surfaceBearing(player), course);
        if (plan == null) return false;
        if (behindRetreat(player.getBlockPos(), plan.bestNode())) {
            passage.clear();
            return false;
        }
        sideStepUntil = replanCooldown = 0;
        exploreClimbingOut = false;
        passagePlan = plan;
        route.setPlan(plan);
        return continuePassage(player, tick);
    }

    private final WaypointTools ascentTools = new WaypointTools();

    private void climbToSurface(ClientPlayerEntity player, ClientWorld world, int currentTick, String label) {
        climbToSurface(player, world, currentTick, label, false);
    }

    private void climbToSurface(ClientPlayerEntity player, ClientWorld world, int currentTick, String label, boolean critical) {
        if (!surfaceSupplies(world.getRegistryKey())) {
            finishActive("partial", "no daylight surface here, choose another supply source or route", currentTick);
            return;
        }
        statusText = label;
        if (surfaceClimbDetourTicks == 0 && leaveSurfaceOverhang(player, currentTick)) return;
        if (surfaceClimbDetourTicks == 0 && followStairs(player, null, 0, currentTick)) return;
        ascentTools.begin(active, false);
        if (!changingPlan && !route.isMidPillar() && !route.isMidBridge() && motor.breakingProgress() == 0
                && player.isOnGround() && !player.isTouchingWater() && !player.isUsingItem()
                && inventorySettled() && safeForFood(player, currentTick)) {
            Item pick = ascentTools.sparePick(player.getInventory());
            if (pick != null && gui.startHotbarSwap(stack -> stack.isOf(pick))) {
                statusText = "equipping the pickaxe for the way out";
                return;
            }
            if (!critical && !route.hasPlan() && player.hurtTime == 0 && gui.state() != GuiHands.State.FAILED
                    && player.getHealth() > 8 && player.getHungerManager().getFoodLevel() > 10
                    && currentTick >= nextBlockSwap && saveClimbWood(player.getInventory(), player.playerScreenHandler)
                    && stagePassageBlocks(player, currentTick)) return;
        }
        // Preserve the walked route before considering any gear expense.
        Pathfinder.Options opts = Pathfinder.Options.mining(scaffoldCount(player), player.getHealth() > 10f, true);
        Pathfinder.Options climbOpts = hasAnyPickaxe(player) ? opts : opts.withBareHandedEscape();
        WaypointTools tools = critical ? ascentTools : null;
        BlockPos feet = player.getBlockPos();

        // If an overhead waterfall/aquifer blocked vertical climbing, route laterally away first before resuming climb!
        if (surfaceClimbDetourTicks > 0 && surfaceClimbDetourTarget != null) {
            surfaceClimbDetourTicks--;
            RouteExecutor.Status dst = navigateToward(player, Pathfinder.Goal.near(surfaceClimbDetourTarget, 2.2),
                climbOpts, currentTick, tools);
            if (tools != null && repairAscentTool(player, currentTick)) return;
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

        // A short horizon gives walked exits another chance at each replan. Bare-handed
        // cuts already cost more in A*; don't start with an impossible pick-only search.
        RouteExecutor.Status st = navigateToward(player, Pathfinder.Goal.climbToY(feet.getY() + 6), climbOpts, currentTick, tools);
        if (tools != null && repairAscentTool(player, currentTick)) return;
        boolean startDetour = st == RouteExecutor.Status.STUCK;
        if (currentTick >= surfaceClimbNextDetourTick && travelProgress.riseStalled(currentTick)
                && !route.isMidPillar() && !motor.isMining() && currentTick - motor.lastBrokenTick() >= 30) {
            // No upward Y gain for 7s (e.g., blocked by a wide aquifer ceiling): march further out in the same direction!
            startDetour = true;
        }
        if (startDetour) startClimbDetour(feet, currentTick);
    }

    private void startClimbDetour(BlockPos feet, int tick) {
        int[][] dirs = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};
        int[] d = dirs[branchDirIndex & 3];
        surfaceClimbDetourOrigin = feet.toImmutable();
        surfaceClimbDetourTarget = feet.add(d[0] * 16, 1, d[1] * 16);
        surfaceClimbDetourTicks = 200;
        surfaceClimbNextDetourTick = tick + 200;
        route.clear();
        replanCooldown = 0;
        statusText = "detouring around overhead hazard";
    }

    private boolean repairAscentTool(ClientPlayerEntity player, int tick) {
        BlockState face = ascentTools.missing();
        if (face == null) return false;
        if (changingPlan || !player.isOnGround() || player.isTouchingWater() || player.isUsingItem()
                || player.hurtTime > 0 || !safeForFood(player, tick) || !inventorySettled()) return true;
        switch (ascentTools.repair(player.getInventory(), true, () -> canCraftStonePickaxeNow(player))) {
            case STAGE -> {
                gui.startHotbarSwap(stack -> stack.isSuitableFor(face));
                statusText = "equipping the pickaxe for the way out";
            }
            case REPLACE -> {
                // One replacement for the observed obstruction. Do not consume
                // a queued model quota or replace the interrupted search.
                ascentTools.suspendForPick(queue, tick, count -> canCraftStonePicksNow(player, count));
                finishActive("partial", "crafting a pickaxe for the way out", tick);
            }
            case BLOCKED -> {
                if (!ascentTools.allowHandEscape()) startClimbDetour(player.getBlockPos(), tick);
            }
            case CONTINUE -> { return false; }
        }
        return true;
    }

    private RouteExecutor.Status approachSupply(ClientPlayerEntity player, ClientWorld world, Pathfinder.Goal goal,
                                               int tick, boolean gravel) {
        var feet = player.getBlockPos();
        boolean healthy = player.getHealth() > 10;
        if (world.getRegistryKey() != World.OVERWORLD || CaveExplorer.isInsideNaturalCave(feet.getY(),
                world.getLightLevel(net.minecraft.world.LightType.SKY, feet), hasRockRoofAbove(world, feet))) {
            return navigateToward(player, goal, gravel ? Pathfinder.Options.mining(scaffoldCount(player), healthy, true)
                : Pathfinder.Options.travel(scaffoldCount(player), healthy), tick);
        }
        int blocks = route.hasPlan() ? 0 : SurfaceCrossing.supply(player.getInventory(), false, queue).equipped();
        return navigateToward(player, goal, Pathfinder.Options.travel(blocks, healthy), tick, null, true);
    }

    private RouteExecutor.Status navigateToward(ClientPlayerEntity player, Pathfinder.Goal navGoal,
                                                Pathfinder.Options opts, int currentTick) {
        return navigateToward(player, navGoal, opts, currentTick, null);
    }

    private RouteExecutor.Status navigateToward(ClientPlayerEntity player, Pathfinder.Goal navGoal,
                                               Pathfinder.Options opts, int currentTick, WaypointTools tools) {
        return navigateToward(player, navGoal, opts, currentTick, tools, false);
    }

    private RouteExecutor.Status navigateToward(ClientPlayerEntity player, Pathfinder.Goal navGoal,
                                               Pathfinder.Options opts, int currentTick, WaypointTools tools,
                                               boolean surfaceSupply) {
        if (!route.hasPlan()) {
            if (replanCooldown > 0) return RouteExecutor.Status.RUNNING;
            Pathfinder.Options effectiveOpts = opts.allowTerrainDigging() && opts.preferStairDx() == 0 && opts.preferStairDz() == 0
                ? opts.withStairHint(route.stairHintDx(currentTick), route.stairHintDz(currentTick))
                : opts;
            var feet = travelFeet(player);
            Pathfinder.Plan plan = surfaceSupply
                ? ForestTravel.approach(pathfinder, perception, player, feet, navGoal, effectiveOpts)
                : pathfinder.search(perception, player, feet, navGoal, effectiveOpts);
            if (plan.isEmpty()) {
                if (plan.complete()) return RouteExecutor.Status.COMPLETE;
                if (tools != null && effectiveOpts.allowHypotheses() && !effectiveOpts.allowBareHandedRock()
                        && !Pathfinder.hasSuitableHotbarTool(player, Blocks.STONE.getDefaultState())) {
                    var probe = pathfinder.search(perception, player, feet, navGoal,
                        effectiveOpts.withBareHandedEscape());
                    tools.inspectFirstCut(probe, perception, player.getInventory());
                    if (tools.missing() != null) return RouteExecutor.Status.RUNNING;
                }
                replanCooldown = 6;
                if (progressMonitor != null) progressMonitor.recordRouteStuck(currentTick);
                return RouteExecutor.Status.STUCK;
            }
            replanCooldown = 6;
            consecutivePlanFailures = 0;
            if (surfaceSupply) route.setSurfacePlan(plan, false, queue);
            else route.setPlan(plan);
        }
        RouteExecutor.Status st = route.tick(currentTick, true, tools);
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
        if (rimProbe == null || rimProbe.getY() != feet.getY() || rimProbe.getSquaredDistance(feet) > 4 || lastTick >= nextRimProbe) {
            rimProbe = feet;
            nextRimProbe = lastTick + 20;
            rimAbove = client.world.getLightLevel(net.minecraft.world.LightType.SKY, feet) >= 9
                && (feet.getY() < 54 || TerrainPassage.belowRim(feet, this::shoreCell));
        }
        return rimAbove && !passage.openBank(feet, lastTick, client.world.isSkyVisible(feet), this::shoreCell);
    }

    /** Stage stock before planning. Never let a backpack count authorize a placement. */
    private boolean stagePassageBlocks(ClientPlayerEntity player, int tick) {
        return stagePassageBlocks(player, tick, 0);
    }

    /** A plank used for the first jump can cost the next four handles.
     * Check the actual swap before interrupting an otherwise usable climb. */
    static boolean saveClimbWood(net.minecraft.entity.player.PlayerInventory inventory,
                                 net.minecraft.screen.PlayerScreenHandler screen) {
        boolean wood = false;
        for (int i = 0; i < 9; i++) {
            var item = inventory.getStack(i).getItem();
            if (Motor.isNonFlammableScaffoldItem(item)) return false;
            if (Motor.isScaffoldItem(item)) wood = true;
        }
        if (!wood) return false;
        int best = passageStack(inventory, 0);
        if (best < 9) return false;
        var chosen = inventory.getStack(best);
        if (!Motor.isNonFlammableScaffoldItem(chosen.getItem())) return false;
        var swap = GuiHands.InventorySwap.find(screen, inventory,
            stack -> stack.isOf(chosen.getItem()) && stack.getCount() >= chosen.getCount(), false);
        return swap != null && pickaxeTier(swap.displaced().getItem()) == 0;
    }

    private boolean stagePassageBlocks(ClientPlayerEntity player, int tick, int missing) {
        if (tick < nextBlockSwap || client.currentScreen != null || gui.isBusy() || !player.isOnGround()
                || player.isUsingItem() || motor.isMining() || route.isMidPillar()) return false;
        var inventory = player.getInventory();
        int best = passageStack(inventory, missing);
        if (best < 9) return false;
        ItemStack chosen = inventory.getStack(best);
        Item item = chosen.getItem();
        int count = chosen.getCount();
        nextBlockSwap = tick + 80;
        statusText = "preparing blocks for passage";
        return gui.startHotbarSwap(s -> s.isOf(item) && s.getCount() >= count);
    }

    static int passageStack(net.minecraft.inventory.Inventory inventory, int missing) {
        int best = -1, rank = Integer.MAX_VALUE;
        // A single cheap block already on the bar can't fund a continuous climb.
        // Stage the cheapest stack that covers the deficit; count again after the swap.
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inventory.getStack(i);
            if (stack.isEmpty()) continue;
            int value = Motor.scaffoldDisposableRank(stack.getItem());
            if (value == Integer.MAX_VALUE) continue;
            if (missing > 0 && (i < 9 || stack.getCount() < missing)) value += 100;
            if (value < rank || value == rank && stack.getCount() > inventory.getStack(best).getCount()) {
                best = i;
                rank = value;
            }
        }
        return best;
    }

    private boolean terrainTask() {
        return active != null && !caveJourney.active() && switch (active.kind()) {
            case EXPLORE, GATHER_FOOD -> true;
            case GATHER_WOOD, GATHER_BLOCK -> woodTask();
            case NAVIGATE, FILL_WATER, EYE -> overlandWaypoint;
            default -> false;
        };
    }

    private boolean passageCommitted() {
        return passage.target() != null && passagePlan == route.currentPlan() && route.hasPlan()
            && (route.isMidPillar() || route.isMidBridge() || motor.isMining()
                || client.player != null && !client.player.isOnGround());
    }

    private boolean directedSurfaceLeg() {
        return !overlandWaypoint && (survey.pending() && survey.hasBearing()
            || resourceSearch() && expedition.hasBearing());
    }

    /** Prefer a through route to a single nearby step, especially when that step
     * only drops us back to the base of a recently climbed ridge. */
    static Pathfinder.Plan onwardPassage(Pathfinder paths, Perception sight, ClientPlayerEntity player,
                                         TerrainPassage passage, SurfaceCourse course, ShoreExit.Probe probe,
                                         BlockPos feet, double axis, int supply, int tick) {
        var goal = passage.onward(feet, axis, course, probe, tick, false);
        var plan = paths.search(sight, player, feet, goal, Pathfinder.Options.passage(Math.min(6, supply)));
        boolean useful = TerrainPassage.useful(plan, feet, axis);
        if (useful && plan.steps().stream().allMatch(s -> s.toPlace().isEmpty() && s.toBreak().isEmpty())) return plan;
        // A shorter walk around a cliff may miss the farther search horizon.
        // Look for that contour before spending blocks on a bridge or a tower.
        var walk = paths.search(sight, player, feet, passage.onward(feet, axis, course, probe, tick, true),
            TerrainPassage.WALK);
        if (TerrainPassage.useful(walk, feet, axis)) return walk;
        return useful ? plan : null;
    }

    // An incomplete search can also mean unseen ground or a blocked wall.
    // Price one possible swap, then discard the quote. Only the next search
    // with an actual equipped stack can authorize a crossing.
    static int passageDeficit(Pathfinder paths, Perception sight, ClientPlayerEntity player, BlockPos feet,
                              BlockPos site, boolean tree, int supply, net.minecraft.inventory.Inventory inventory,
                              boolean directed, double axis) {
        return passageDeficit(paths, sight, player, feet, site, tree, supply,
            SurfaceCrossing.supply(inventory, false).extra(), directed, axis, false);
    }

    private static int passageDeficit(Pathfinder paths, Perception sight, ClientPlayerEntity player, BlockPos feet,
                                      BlockPos site, boolean tree, int supply, int extra,
                                      boolean directed, double axis, boolean emergency) {
        if (extra == 0) return 0;
        var quote = paths.search(sight, player, feet,
            tree ? Pathfinder.Goal.interactReach(site, 3.1) : Pathfinder.Goal.near(site, 0),
            tree ? Pathfinder.Options.access(supply + extra) : Pathfinder.Options.passage(supply + extra));
        if (!quote.complete() || directed && !TerrainPassage.useful(quote, feet, axis)
                || !emergency && !SurfaceCrossing.fundedRoute(quote, sight)) return 0;
        int missing = -supply;
        for (var step : quote.steps()) missing += step.toPlace().size();
        return Math.max(0, missing);
    }

    private Pathfinder.Plan groundInstead(ClientPlayerEntity player, BlockPos site, Pathfinder.Step proposed,
                                         boolean climbing, boolean directed, double axis, int tick) {
        var feet = player.getBlockPos();
        var walk = passage.groundApproach(pathfinder, perception, player, feet, site,
            proposed == null ? null : proposed.from(), climbing, course, tick);
        if (walk == null && !climbing && proposed != null) {
            var drop = passage.coveredLanding(perception, feet, site, proposed, course, tick, client.world::getBlockState);
            if (drop != null && !route.memory().blocks(drop) && !reflexes.flood.blocks(drop))
                walk = new Pathfinder.Plan(List.of(drop), true, drop.to(), true);
        }
        if (walk == null || directed && !TerrainPassage.useful(walk, feet, axis)) return null;
        double turn = Math.atan2(walk.bestNode().getZ() + .5 - player.getZ(),
            walk.bestNode().getX() + .5 - player.getX());
        return shoreExit.avoidsReturn(tick, turn) ? null : walk;
    }

    private boolean swimBeforeBuilding(ClientPlayerEntity player, BlockPos site, Pathfinder.Step step, int tick) {
        if (step.kind() != Pathfinder.MoveKind.BRIDGE || changingPlan || !channelTravel() || smeltLoaded
                || packing != null || player.isUsingItem() || !unfinishedSmelts.isEmpty()
                || !SurfaceCrossing.swim(course, shoreExit, player.getBlockPos(), site, step,
                    channelCondition(player, tick), this::swimCell, tick)) return false;
        passage.clear();
        passagePlan = null;
        route.clear();
        tickChannelSwim(player, tick);
        return true;
    }

    private boolean tryTerrainPassage(ClientPlayerEntity player, ClientWorld world, BlockPos trunk, int tick) {
        if (passage.target() != null) return continuePassage(player, tick);
        boolean directed = trunk == null && directedSurfaceLeg();
        if (!terrainTask() || tick < nextPassageTick || !player.isOnGround() || player.isTouchingWater()
                || player.hasVehicle() || route.hasPlan() || motor.isMining() || client.currentScreen != null
                || course.swimming() || crossing.active() || shoreExit.active()
                || ledgeExit != null || !directed && atLedge(player)
                || hunt.committed(tick) || committedOreWork() || reflexes.flood.near(player.getBlockPos())
                || !perception.visibleHostiles().isEmpty() || (escapeHeading != null && tick - escapedAt < 100)) return false;
        if (trunk == null && woodTask()
                && (activeTargetBlock != null || treeApproach.target != null)) return false;
        BlockPos feet = player.getBlockPos();
        boolean climbing = belowSurfaceRim(player);
        if (trunk == null && !climbing && isUndergroundOrRoofed(player, world)) return false;
        nextPassageTick = tick + 12;
        BlockPos waypoint = surfaceWaypoint();
        double heading = trunk == null ? surfaceBearing(player)
            : Math.atan2(trunk.getZ() + .5 - player.getZ(), trunk.getX() + .5 - player.getX());
        if (tryChannelSwim(player, tick, heading)) return true;
        var available = SurfaceCrossing.supply(player.getInventory(), climbing, queue);
        int supply = available.equipped();
        double axis = heading;
        Pathfinder.Plan path = directed && !climbing ? onwardPassage(pathfinder, perception, player, passage, course,
            this::shoreCell, feet, axis, supply, tick) : null;
        BlockPos site = path != null ? path.bestNode() : trunk != null ? trunk
            : passage.select(feet, heading, waypoint, climbing, course, this::shoreCell, tick);
        if (site == null || site.getSquaredDistance(feet) > 36 * 36) return false;
        heading = Math.atan2(site.getZ() + .5 - player.getZ(), site.getX() + .5 - player.getX());
        if (shoreExit.avoidsReturn(tick, heading)) return false;
        if (path == null) {
            Pathfinder.Goal goal = trunk == null ? Pathfinder.Goal.near(site, 0) : Pathfinder.Goal.interactReach(site, 3.1);
            path = pathfinder.search(perception, player, feet, goal,
                trunk == null ? Pathfinder.Options.passage(supply) : Pathfinder.Options.access(supply));
        }
        Pathfinder.Step build = null;
        for (var step : path.steps()) if (!step.toPlace().isEmpty()) {
            build = step;
            break;
        }
        if (build != null || !path.complete() || !climbing && ForestTravel.canopyWork(path, perception)) {
            var walk = groundInstead(player, path.complete() ? path.bestNode() : site, build, climbing, directed, axis, tick);
            if (walk == null && build != null && !climbing) walk = SurfaceCrossing.walkToBank(path, build, this::swimCell);
            if (walk != null) {
                path = walk;
                heading = Math.atan2(walk.bestNode().getZ() + .5 - player.getZ(),
                    walk.bestNode().getX() + .5 - player.getX());
            } else if (build != null && !climbing) {
                if (swimBeforeBuilding(player, site, build, tick)) return true;
                if (!SurfaceCrossing.fundedRoute(path, perception)) return false;
            }
        }
        if (directed && path.complete() && !TerrainPassage.useful(path, feet, axis)) {
            passage.rejectedRoute(feet, site, tick);
            return false;
        }
        if (!path.complete() || path.isEmpty()) {
            int missing = !path.complete() && tick >= nextBlockSwap
                ? passageDeficit(pathfinder, perception, player, feet, site, trunk != null, supply,
                    available.extra(), directed, axis, climbing) : 0;
            if (missing > 0 && stagePassageBlocks(player, tick, missing)) {
                nextPassageTick = tick + 1;
                return true;
            }
            if (!path.complete() && trunk == null) passage.rejectedRoute(feet, site, tick);
            return false;
        }
        for (var step : path.steps()) {
            if (step.toPlace().isEmpty()) continue;
            if (stagePassageBlocks(player, tick)) {
                nextPassageTick = tick + 1;
                return true;
            }
            break;
        }
        if (trunk == null) {
            if (course.selecting()) course.commit(player.getPos(), heading, axis);
            exploreHeadingRad = heading;
        }
        sideStepUntil = replanCooldown = 0;
        exploreClimbingOut = false;
        passage.begin(feet, path.bestNode(), tick);
        route.setSurfacePlan(path, climbing, queue);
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
        boolean wet = player.isTouchingWater() || player.hasVehicle() || course.swimming()
            || crossing.active() || shoreExit.active();
        if (passagePlan != route.currentPlan() || !terrainTask() || wet || reflexes.flood.near(player.getBlockPos())
                || woodTask() && !passageCommitted()
                    && nearbyTrunk(player, client.world, requestedGrove(), true) != null
                || TaskPolicy.lavaSurvey(active) && !passage.leavingCover() && !passageCommitted()
                    && (survey.reached() || Math.cos(passage.heading() - surfaceBearing(player)) < 0)) {
            if (passagePlan == route.currentPlan()) route.clear();
            passagePlan = null;
            if (wet) passage.failed(site, tick);
            else passage.clear();
            return false;
        }
        BlockPos feet = player.getBlockPos();
        var build = player.isOnGround() && !motor.isMining() && !passage.leavingCover()
            ? route.approachingBuild(feet) : null;
        if (build != null) {
            boolean climbing = belowSurfaceRim(player);
            var walk = groundInstead(player, site, build, climbing,
                directedSurfaceLeg(), surfaceBearing(player), tick);
            if (walk != null) {
                if (!walk.bestNode().equals(site)) {
                    site = walk.bestNode();
                    passage.begin(feet, site, tick);
                }
                passagePlan = walk;
                route.setPlan(walk);
            } else if (!climbing && swimBeforeBuilding(player, site, build, tick)) return true;
        }
        boolean progressing = !player.isOnGround() || route.isMidPillar() || passage.advancing(player.getBlockPos(), tick);
        RouteExecutor.Status result = progressing && route.hasPlan() ? route.tick(tick, false) : RouteExecutor.Status.STUCK;
        boolean alongBank = course.shoreline.owns(passagePlan);
        if (result == RouteExecutor.Status.RUNNING) {
            statusText = alongBank ? course.shoreline.status()
                : passage.leavingCover() ? "walking back out from under the overhang"
                : "crossing to observed land at " + site.toShortString();
            return true;
        }
        // A disproved edge isn't a disproved destination. Try one complete route
        // around the newly retired step, without restarting the passage budget.
        if (result == RouteExecutor.Status.INVALIDATED && !alongBank && !passage.leavingCover()
                && player.isOnGround() && passage.retryEdge()) {
            boolean climbing = belowSurfaceRim(player);
            var stock = SurfaceCrossing.supply(player.getInventory(), climbing, queue);
            Pathfinder.Plan alternate = pathfinder.search(perception, player, player.getBlockPos(),
                Pathfinder.Goal.near(site, 0), Pathfinder.Options.passage(stock.equipped()));
            if (alternate.complete() && !alternate.isEmpty() && (climbing || SurfaceCrossing.fundedRoute(alternate, perception))
                    && (!directedSurfaceLeg()
                    || TerrainPassage.useful(alternate, player.getBlockPos(), surfaceBearing(player)))) {
                passagePlan = alternate;
                route.setSurfacePlan(alternate, climbing, queue);
                return true;
            }
        }
        boolean arrived = result == RouteExecutor.Status.COMPLETE && player.getBlockPos().getSquaredDistance(site) <= 2;
        if (tracer != null) tracer.event("terrain_passage_end", "target", site.toShortString(), "result", arrived ? "arrived" : result.name());
        route.clear();
        passagePlan = null;
        if (arrived) {
            if (passage.leavingCover()) course.failedPassage(player.getPos(), passage.heading() + Math.PI, tick);
            else if (directedSurfaceLeg() && Math.cos(passage.heading() - surfaceBearing(player)) >= .5) course.rejoined();
            passage.arrived(tick);
            exploreLastPos = player.getPos();
            exploreStuckTicks = headingBadFlipStreak = overlandDetourUntil = 0;
            exploreHeadingRad = surfaceBearing(player);
            nextPassageTick = tick + 20;
        } else {
            if (!woodTask()) course.failedPassage(player.getPos(), passage.heading(), tick);
            passage.failed(site, tick);
        }
        return true;
    }

    private void prepareResourceCourse(ClientPlayerEntity player, ClientWorld world, int tick) {
        Vec3d pos = player.getPos();
        BlockPos feet = player.getBlockPos();
        if (active.kind() == TaskKind.GATHER_WOOD && !expedition.needsWood()) expedition.request(active, pos);
        boolean blocked = expedition.reconsider(pos, course);
        if (!blocked && active.kind() == TaskKind.EXPLORE && expedition.needsWood() && tick % 16 == 0) {
            // A scout can continue a wood search without inventing a gather order.
            BlockPos log = findBestLogTarget(player);
            BlockPos clue = log != null ? log : perception.nearestObserved(perception.observedLeaves(), feet, 120, blacklistedTargets);
            if (clue != null && !behindRetreat(feet, clue) && !course.avoidTree(clue, pos, tick)
                    && expedition.follow(pos, clue, log != null)) {
                course.orient(expedition.bearing());
                exploreHeadingRad = course.bearingOr(expedition.bearing());
            }
        }
        if (!blocked && expedition.hasBearing()) return;
        double next = scoreDryHeadings(player, world, exploreHeadingRad, false, false);
        if (!Double.isFinite(next)) {
            course.confined(pos);
            return;
        }
        expedition.choose(next);
        course.orient(next);
        exploreHeadingRad = next;
    }

    private void exploreForResources(ClientPlayerEntity player, ClientWorld world, int currentTick, String label) {
        statusText = label;
        BlockPos feet = player.getBlockPos();

        if (surfaceClimbDetourTicks > 0 && reflexes.flood.near(feet) && !player.isTouchingWater()) {
            climbToSurface(player, world, currentTick, "moving clear of the flooded shaft");
            return;
        }
        // A patch of visible sky on the last flight isn't a reason to abandon it.
        if (route.hasPlan() && travelProgress.retracing(route.currentPlan())
                && !player.isTouchingWater() && !shoreExit.active() && !overlandWaypoint
                && (escapeHeading == null || currentTick - escapedAt >= 100)
                && followStairs(player, null, 0, currentTick)) return;
        if ((player.isTouchingWater() || shoreExit.active()) && leaveWater(player, currentTick)) return;

        if (ledgeExit != null && !player.isOnGround()) {
            motor.moveToward(Vec3d.ofBottomCenter(ledgeExit), false, false, false, true);
            statusText = "landing below the ledge";
            return;
        }
        boolean seeking = directedSurfaceLeg() && (escapeHeading == null || currentTick - escapedAt >= 100);
        boolean lip = atLedge(player);
        if (seeking && (lip || course.drifting(currentTick) || course.selecting())) {
            boolean ready = currentTick >= nextPassageTick;
            if (tryTerrainPassage(player, world, null, currentTick)) return;
            if (ready && nextPassageTick > currentTick && course.stalledAxis(currentTick)
                    && active.kind() == TaskKind.EXPLORE) {
                finishActive("partial", course.axisReport(), currentTick);
                return;
            }
            if (lip && ledgeExit == null) {
                double requested = surfaceBearing(player);
                BlockPos tread = ledgeTread(player);
                BlockPos lower = tread == null ? null : ledgePlan(player, tread, requested, false).target();
                // A lower ledge back in the valley is a failed approach, not the
                // next step of this journey. Keep looking along the actual axis.
                lip = lower != null && TerrainPassage.advances(tread, lower, requested)
                    && !course.revisits(lower, currentTick);
                if (lip) exploreHeadingRad = requested;
            }
        }
        if (lip) {
            exploreClimbingOut = false;
            sideStepUntil = 0;
            exploreClimbCooldownUntilTick = currentTick + 100;
            if (descendFromLedge(player, world)) {
                statusText = "descending to a lower tread";
                return;
            }
            // No witnessed landing yet. Move to a supported vantage on the shelf,
            // without letting the ground detour planner turn us back at the lip.
            if (isHeadingIntoWaterOrWall(player, world, exploreHeadingRad)) {
                exploreHeadingRad = pickBestDryHeading(player, world, exploreHeadingRad, true, true);
            }
            walkDryHeading(player, world, exploreHeadingRad, currentTick, "looking for a lower landing");
            return;
        } else if (player.isOnGround() && ledgeLastPos != null) {
            ledgeExit = null;
            ledgeLastPos = null;
            ledgeSearchTicks = ledgeStuckTicks = 0;
            exploreFlipCount = exploreStuckTicks = 0;
            exploreClimbCooldownUntilTick = currentTick + 120;
        }
        boolean resources = resourceSearch();
        if (resources) prepareResourceCourse(player, world, currentTick);
        if (active != null && active.kind() == TaskKind.EXPLORE && !route.hasPlan() && !exploreClimbingOut
                && tryBoatCrossing(player, world, currentTick, surfaceBearing(player))) return;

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
        double axis = surfaceBearing(player);
        boolean directed = overlandWaypoint || survey.pending() || resources;
        // A climb or other interrupted route may have replaced this walk.
        // Its timer cannot confer ownership of the new plan.
        if (sideStepUntil != 0 && !SurfaceCrossing.ownsDetour(sideStepPlan, route.currentPlan())) sideStepUntil = 0;
        if (!retreating && sideStepUntil == 0 && (course.selecting() || course.committed())
                && !isUndergroundOrRoofed(player, world)) {
            if (directed && player.isOnGround() && !shoreExit.avoidsReturn(currentTick, axis)
                    && course.rejoin(player.getPos(), axis, currentTick, this::shoreCell)) {
                exploreHeadingRad = axis;
                exploreFlipCount = exploreStuckTicks = headingBadFlipStreak = 0;
            }
            course.advance(player.getPos());
            if (course.selecting()) {
                route.clear();
                sideStepUntil = replanCooldown = 0;
                double next = scoreDryHeadings(player, world, exploreHeadingRad, false, false);
                if (!Double.isFinite(next)) {
                    if (tryTerrainPassage(player, world, null, currentTick)) return;
                    statusText = "looking for a walkable exit";
                    motor.lookAroundHumanized((float) Math.toDegrees(axis) - 90, 26, 68, 12, currentTick, Motor.LookMode.SCAN);
                    return;
                }
                traceHeadingChange("detour", exploreHeadingRad, next, false);
                course.commit(player.getPos(), next, axis);
                if (!directed) surfaceMacroHeadingRad = next;
                if (!resources) surfaceMacroHeadingSet = true;
                exploreHeadingRad = next;
                exploreStuckTicks = exploreFlipCount = exploreAnchorTicks = headingBadFlipStreak = 0;
                exploreProgressAnchor = exploreLastPos = player.getPos();
                lastHeadingBadFlipTick = currentTick;
            }
        }
        if (sideStepUntil != 0 && route.hasPlan()) {
            statusText = "walking around a surface obstacle";
            BlockPos end = route.currentPlan().bestNode();
            boolean committed = route.isMidBridge() || route.isMidPillar() || motor.isMining() || !player.isOnGround();
            RouteExecutor.Status result = currentTick < sideStepUntil || committed
                ? route.tick(currentTick, true) : RouteExecutor.Status.STUCK;
            if (result == RouteExecutor.Status.RUNNING) return;
            if (!retreating && result != RouteExecutor.Status.COMPLETE) {
                course.failedPassage(player.getPos(), Math.atan2(end.getZ() + .5 - player.getZ(),
                    end.getX() + .5 - player.getX()), currentTick);
            }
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
        if (currentTick >= exploreClimbCooldownUntilTick && (enclosedPit || confinedInHole)) {
            if (!retreating && tryTerrainPassage(player, world, null, currentTick)) return;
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
        if (circling && channelTravel() && !retreating && course.confined(curPos)) return;
        boolean rawHeadingBad = isHeadingIntoWaterOrWall(player, world, exploreHeadingRad);
        if (rawHeadingBad && tryChannelSwim(player, currentTick, retreating ? exploreHeadingRad : axis)) return;
        if (!retreating && (stuck || circling || rawHeadingBad
                && (headingBadFlipStreak >= 1 || isUnjumpableObstacleAhead(player, world, exploreHeadingRad)))
                && tryTerrainPassage(player, world, null, currentTick)) return;
        boolean wideWaterAhead = rawHeadingBad && isHeadingIntoWideWater(player, exploreHeadingRad);
        // A river several strides away warrants a look, not alternating
        // left/right turns on every stride along its still-walkable bank.
        boolean immediate = rawHeadingBad && (player.horizontalCollision
            || hasDangerousDropAhead((int) Math.floor(player.getX() + Math.cos(exploreHeadingRad) * 1.15),
                feet.getY(), (int) Math.floor(player.getZ() + Math.sin(exploreHeadingRad) * 1.15)));
        boolean headingBad = rawHeadingBad && currentTick - lastHeadingBadFlipTick >= (immediate ? 8 : 32)
            && shouldFlipForHeadingBad(currentTick, lastHeadingBadFlipTick, wideWaterAhead);
        if (survey.underway() && (stuck || circling || wideWaterAhead && headingBad)) {
            survey.obstruction(exploreHeadingRad, boxedByTerrain(player));
        }
        if (stuck) {
            exploreFlipCount++;
            // Route around a blocked flank before abandoning the overland axis.
            if ((stalled || exploreFlipCount >= 2) && !enclosedPit) {
                double preferred = course.bearingOr(directed ? axis : surfaceMacroHeadingRad);
                double bearing = shoreExit.avoidsReturn(currentTick, preferred) ? shoreExit.heading() : preferred;
                int x = (int) Math.floor(curPos.x + Math.cos(bearing) * 9);
                int z = (int) Math.floor(curPos.z + Math.sin(bearing) * 9);
                route.clear();
                var detour = ForestTravel.approach(pathfinder, perception, player, feet,
                    Pathfinder.Goal.nearXZ(x, z, 2), Pathfinder.Options.travel(0, player.getHealth() > 10));
                double gain = (detour.bestNode().getX() - feet.getX()) * Math.cos(bearing)
                    + (detour.bestNode().getZ() - feet.getZ()) * Math.sin(bearing);
                if (!detour.isEmpty() && (gain >= 3 || gain >= 1 && detour.bestNode().getY() > feet.getY())
                        && (!seeking || course.backingOut() || TerrainPassage.useful(detour, feet, axis)
                            && ShoreExit.dry(detour.bestNode(), this::shoreCell))
                        && (retreating || course.allows(curPos, bearing, currentTick)
                            && !course.revisits(detour.bestNode(), currentTick))) {
                    route.setPlan(detour);
                    if (seeking && !course.backingOut()) {
                        // This proved an actual destination. Renew its movement
                        // budget on a lower remaining distance or a new riser.
                        passage.begin(feet, detour.bestNode(), currentTick);
                        passagePlan = detour;
                        continuePassage(player, currentTick);
                        return;
                    }
                    if (route.tick(currentTick, true) == RouteExecutor.Status.RUNNING) {
                        sideStepUntil = currentTick + 90;
                        sideStepPlan = detour;
                        exploreStuckTicks = exploreFlipCount = 0;
                        return;
                    }
                    route.clear();
                }
            }
            if (exploreFlipCount >= 2 && !retreating && terrainTask()) {
                course.failedPassage(curPos, exploreHeadingRad, currentTick);
                exploreFlipCount = exploreStuckTicks = 0;
                return;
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
            if (!resources) {
                surfaceMacroHeadingRad = directed ? axis : course.bearingOr(exploreHeadingRad);
                surfaceMacroHeadingSet = true;
            }
            lastHeadingBadFlipTick = currentTick;
            headingBadFlipStreak = 0;
            traceHeadingChange("circling", prevRad, exploreHeadingRad, false);
            exploreProgressAnchor = curPos;
            exploreAnchorTicks = 0;
            exploreFlipCount = 0;
        } else if (!resources && !surfaceMacroHeadingSet || headingBad || currentTick % 360 == 0
                || (!retreating && !course.allows(curPos, exploreHeadingRad, currentTick))
                || resources && !expedition.allows(exploreHeadingRad, course.committed())
                || ((directed || course.committed()) && currentTick >= surveyRecenterTick
                    && Math.abs(wrapAngleRad(exploreHeadingRad - axis)) > 0.28)) {
            // NEVER trigger a 1-tick flip-flop between two blocked angles!
            // Rate-limit headingBad flips, and if 3+ flips happen in quick succession, widen to a fresh open macro heading.
            if (headingBad) {
                headingBadFlipStreak = (currentTick - lastHeadingBadFlipTick <= 55) ? (headingBadFlipStreak + 1) : 1;
                lastHeadingBadFlipTick = currentTick;
            } else {
                headingBadFlipStreak = 0;
            }
            boolean forceFreshMacro = headingBadFlipStreak >= 3 && !directed && !course.committed();
            boolean preserve = !forceFreshMacro && surfaceMacroHeadingSet;
            double prevRad = exploreHeadingRad;
            String reason = !surfaceMacroHeadingSet ? "init" : (wideWaterAhead ? "wideWater" : (headingBad ? "headingBad" : "periodic"));
            exploreHeadingRad = pickBestDryHeading(player, world, exploreHeadingRad, headingBad, preserve);
            if (!resources && (!surfaceMacroHeadingSet || forceFreshMacro)) {
                surfaceMacroHeadingRad = directed ? axis : course.bearingOr(exploreHeadingRad);
                surfaceMacroHeadingSet = true;
                if (headingBadFlipStreak >= 3) headingBadFlipStreak = 0;
            }
            traceHeadingChange(reason, prevRad, exploreHeadingRad, preserve);
        }

        if ((directed || course.committed()) && (stuck || circling || headingBad || currentTick >= surveyRecenterTick)) {
            surveyRecenterTick = currentTick + 46;
        }
        if (!retreating && (!course.allows(curPos, exploreHeadingRad, currentTick)
                || resources && !expedition.allows(exploreHeadingRad, course.committed())
                || !resources && directed && !course.backingOut() && Math.cos(exploreHeadingRad - axis) < -.05)) {
            if (tryTerrainPassage(player, world, null, currentTick)) return;
            if (player.isOnGround() && terrainTask()) course.confined(curPos);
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
        if (escapeHeading != null && lastTick - escapedAt < 100) return true;
        // A quarry is not a request to cross the river. Committed crossings
        // finish independently in tickChannelSwim; unplanned contact exits.
        return !caveJourney.active() && !hunt.committed(lastTick)
            && (terrainTask() || active != null && active.kind() == TaskKind.COLLECT_DROPS && !collectingBoat());
    }

    static boolean boatJourney(Task task, boolean overland) {
        return task != null && (task.kind() == TaskKind.EXPLORE || overland
            && (task.kind() == TaskKind.NAVIGATE || task.kind() == TaskKind.EYE));
    }

    /** Give the requested channel a look before a dry detour can turn us back uphill. */
    private boolean trySurfaceChannel(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (changingPlan || dispatchStopped || !boatJourney(active, overlandWaypoint)
                || !player.isOnGround() || player.isTouchingWater() || player.hasVehicle()
                || shoreExit.active() || crossing.active() || course.swimming() || route.hasPlan()
                || passage.target() != null || ledgeExit != null || hunt.committed(tick) || motor.isMining()
                || committedOreWork() || packing != null || smeltLoaded || !unfinishedSmelts.isEmpty()
                || player.getAir() < 200 || player.isInLava() || player.isUsingItem() || portal.isActive()
                || (escapeHeading != null && tick - escapedAt < 100) || !perception.visibleHostiles().isEmpty()
                || perception.hasIncomingArrow() || perception.observedWater().isEmpty()) return false;
        BlockPos waypoint = surfaceWaypoint();
        if (waypoint != null && Math.hypot(waypoint.getX() - player.getX(), waypoint.getZ() - player.getZ())
                <= Math.max(active.kind() == TaskKind.EYE ? eyes.leg().radius() : active.count(), 2.5) + 8) return false;
        double bearing = surfaceBearing(player);
        BlockPos feet = player.getBlockPos();
        if (shoreExit.avoidsReturn(tick, bearing) || reflexes.flood.near(feet)
                || isUndergroundOrRoofed(player, world)) return false;
        boolean wide = (waypoint != null || ResourceExpedition.directed(active)
                && expedition.hasBearing() && !expedition.reached())
            && channelCondition(player, tick).ready() && ShoreExit.dry(feet, this::swimCell)
            && Shoreline.wide(feet, bearing, this::channelCell);
        if (!wide && atLedge(player)) return false;
        // A newly equipped boat or a real landing always beats more walking
        // along the same edge, even if a recent look has not expired.
        boolean boat = SafeDescent.countBoats(player) > 0;
        if (course.allowsWater(player.getPos(), bearing, tick)
                && (wide || shoreExit.survey(feet, bearing, tick, this::channelCell, boat) != null)
                && tryChannelSwim(player, tick, bearing)) return true;
        if (!wide) return false;
        var shore = course.shoreline;
        var walk = shore.approach(pathfinder, perception, player, feet, bearing, boat, tick, this::swimCell,
            p -> !passage.avoids(p, tick) && !course.revisits(p, tick) && !behindRetreat(feet, p)
                && !shoreExit.avoidsReturn(tick, Math.atan2(p.getZ() - feet.getZ(), p.getX() - feet.getX())));
        if (walk != null) {
            shoreExit.cancelSurvey();
            sideStepUntil = replanCooldown = overlandDetourUntil = 0;
            passage.begin(feet, walk.bestNode(), tick);
            passagePlan = walk;
            route.setPlan(walk);
            if (tracer != null) tracer.event("terrain_passage", "target", walk.bestNode().toShortString(),
                "placements", 0, "cuts", 0, "from", feet.toShortString());
            return continuePassage(player, tick);
        }
        if (!shore.blocked()) return false;
        finishActive(active.kind() == TaskKind.EXPLORE ? "partial" : "blocked", shore.report(), tick);
        return true;
    }

    private ChannelSwim.Condition channelCondition(ClientPlayerEntity player, int tick) {
        return new ChannelSwim.Condition(player.getHealth(), player.getHungerManager().getFoodLevel(),
            player.getAir(), player.isInLava() || player.isOnFire() || perception.hasIncomingArrow()
                || !perception.activeThreats(player).isEmpty(), player.hurtTime > 0 || tick - perception.lastHurtTick() < 60);
    }

    static boolean channelObjective(Task order, BlockPos treeTarget, BlockPos goal, boolean overland,
                                    boolean tree, boolean dry) {
        if (order == null || goal == null) return false;
        return switch (order.kind()) {
            case GATHER_WOOD, GATHER_BLOCK -> woodTask(order) && tree && goal.equals(treeTarget)
                && TrunkAccess.atSite(goal, requestedGrove(order));
            case NAVIGATE -> overland && goal.equals(order.pos()) && (tree || dry);
            default -> false;
        };
    }

    /** The ledger still replaces the quota. Only the trip to a common
     * destination can finish for a pending order, never the old cut. */
    static boolean sameChannel(Task current, Task pending, BlockPos goal) {
        if (goal == null || !woodTask(current) || !woodTask(pending) || current.safeMode() != pending.safeMode())
            return false;
        return TrunkAccess.atSite(goal, requestedGrove(current)) && TrunkAccess.atSite(goal, requestedGrove(pending))
            && (Objects.equals(current.pos(), pending.pos()) || TrunkAccess.atSite(goal, pending.pos()));
    }

    private boolean channelObjective(BlockPos goal) {
        if (goal == null || behindRetreat(client.player.getBlockPos(), goal)) return false;
        if (changingPlan && (!course.channel.committed()
                || !course.channel.entered() && !client.player.isTouchingWater()
                || !sameChannel(active, queue.peekFirst(), goal) || satisfiedNow(queue.peekFirst()))) return false;
        BlockState seen = perception.getObserved(goal);
        boolean tree = seen != null && (seen.isIn(BlockTags.LOGS) || seen.getBlock() instanceof LeavesBlock);
        return channelObjective(active, activeTargetBlock == null ? treeApproach.target : activeTargetBlock,
            goal, overlandWaypoint, tree, ShoreExit.dry(goal, this::shoreCell));
    }

    private ShoreExit.Cell swimCell(BlockPos p) {
        var cell = channelCell(p);
        if (cell == ShoreExit.Cell.BLOCKED || perception.isNearKnownLava(p.getX(), p.getY(), p.getZ()))
            return ShoreExit.Cell.BLOCKED;
        if (cell == ShoreExit.Cell.SOLID && LedgeExit.cell(perception.getObserved(p)) != LedgeExit.Cell.GROUND)
            return ShoreExit.Cell.BLOCKED;
        // Outside the immediate body and normal vision the channel planner
        // has no fresh state. Never probe the far shore through the world.
        return cell;
    }

    private boolean tryDestinationSwim(ClientPlayerEntity player, BlockPos goal, int tick) {
        if (!channelTravel() || !channelObjective(goal)
                || !player.isOnGround() || player.hasVehicle() || player.isTouchingWater() || player.isUsingItem()
                || client.currentScreen != null || shoreExit.active() || crossing.active() || passage.target() != null
                || ledgeExit != null || motor.isMining() || route.isMidPillar() || route.isMidBridge()
                || route.hasPlan() && route.currentPlan().complete() || smeltLoaded || !unfinishedSmelts.isEmpty()
                || packing != null || committedOreWork() || reflexes.flood.near(player.getBlockPos())
                || escapeHeading != null && tick - escapedAt < 100 || perception.observedWater().isEmpty()) return false;
        var choice = destinationChannel(active, course, shoreExit, player.getPos(), goal, tick,
            channelCondition(player, tick), this::swimCell, entry -> pathfinder.search(perception, player,
                player.getBlockPos(), Pathfinder.Goal.near(entry, 0), TerrainPassage.WALK));
        if (choice == null) return false;
        if (choice.tread() != null) return followBank(player, choice.tread());
        shoreExit.cancelSurvey();
        route.clear();
        if (choice.walk() != null) route.setPlan(choice.walk());
        sideStepUntil = replanCooldown = 0;
        return tickChannelSwim(player, tick);
    }

    /** An admitted crossing owns its optional approach walk. Only a dry
     * detour has a single shoreline tread instead of a crossing. */
    record ChannelApproach(Pathfinder.Plan walk, BlockPos tread) {
        static final ChannelApproach CROSS = new ChannelApproach(null, null);
    }

    static ChannelApproach destinationChannel(Task order, SurfaceCourse course, ShoreExit shore, Vec3d pos,
            BlockPos goal, int tick, ChannelSwim.Condition condition, ShoreExit.Probe probe,
            java.util.function.Function<BlockPos, Pathfinder.Plan> approach) {
        BlockPos feet = BlockPos.ofFloored(pos);
        double bearing = Math.atan2(goal.getZ() + .5 - pos.z, goal.getX() + .5 - pos.x);
        if (!condition.ready() || !course.canInspectChannel(tick) || !course.allowsWater(pos, bearing, tick)
                || shore.avoidsReturn(tick, bearing)
                || !course.bankWalk.following(goal) && feet.getSquaredDistance(goal) < 14 * 14
                || order.kind() == TaskKind.NAVIGATE
                    && Math.sqrt(feet.getSquaredDistance(goal)) <= Math.max(order.count(), 2.5) + 4) return null;
        // The landmark can lie well inland. A fully witnessed crossing with
        // onward footing beats a speculative survey beside the landmark,
        // including after a long survey has failed at this launch.
        if (course.startSwim(feet, bearing, tick, probe, goal)) {
            if (!shore.avoidsReturn(tick, course.swimBearing())) return ChannelApproach.CROSS;
            course.stopSwim(tick);
            return null;
        }
        BlockPos entry = ChannelSwim.entry(feet, goal, probe);
        if (entry != null) {
            var walk = entry.equals(feet) ? null : approach.apply(entry);
            boolean reachable = entry.equals(feet) || walk != null && walk.complete() && !walk.isEmpty()
                && entry.equals(walk.bestNode()) && walk.steps().size() <= 5;
            if (reachable && course.channel.begin(entry, goal, tick, condition, probe))
                return new ChannelApproach(walk, null);
        }
        BlockPos tread = course.bankWalk.step(pos, goal, tick, probe);
        return tread == null ? null : new ChannelApproach(null, tread);
    }

    private boolean followBank(ClientPlayerEntity player, BlockPos tread) {
        if (behindRetreat(player.getBlockPos(), tread)) return false;
        course.bankWalk.inspect(perception::inspectWaterline);
        shoreExit.cancelSurvey();
        route.clear();
        sideStepUntil = replanCooldown = 0;
        treeApproach.stalled = 0;
        if (course.bankWalk.inspection() != null) {
            statusText = "checking for a lower step along the bank";
            motor.lookAtPoint(course.bankWalk.inspection(), Motor.LookMode.NORMAL);
            return true;
        }
        statusText = "following the bank toward a crossing or dry approach";
        // The next tread is close enough to strafe to. Look several
        // blocks along the bank so that the next waterline is visible.
        motor.lookAlongTravel(course.bankWalk.yaw(), 18, 5);
        motor.moveToward(Vec3d.ofBottomCenter(tread), false, tread.getY() > player.getBlockY(), false, false);
        return true;
    }

    static BlockPos launchTrunk(SurfaceCourse course, Task order, boolean grounded, int tick,
                                java.util.function.Function<BlockPos, BlockPos> reachable) {
        if (!grounded || !woodTask(order) || !course.approachingWater()) return null;
        BlockPos log = reachable.apply(requestedGrove(order));
        if (log == null || !TrunkAccess.atSite(log, requestedGrove(order))) return null;
        if (course.channel.active()) course.channel.end(tick);
        else course.stopSwim(tick);
        return log;
    }

    private boolean turnToLaunchTrunk(ClientPlayerEntity player, boolean grounded, int tick) {
        if (changingPlan) return false;
        BlockPos direct = launchTrunk(course, active, grounded, tick,
            site -> nearbyTrunk(player, client.world, site, true));
        if (direct == null) return false;
        route.clear();
        treeApproach.clear();
        activeTargetBlock = direct;
        noMineProgressTicks = replanCooldown = 0;
        statusText = "turning to a reachable trunk";
        return true;
    }

    private boolean tickDestinationSwim(ClientPlayerEntity player, int tick) {
        var crossing = course.channel;
        boolean wet = player.isTouchingWater();
        boolean grounded = player.isOnGround() && !wet;
        var condition = channelCondition(player, tick);
        boolean committed = crossing.committed();
        if (!route.hasPlan() && !condition.threatened() && condition.air() >= 180)
            crossing.inspect(player.getPos(), perception);
        // This runs before tickGatherWood during both the approach walk and
        // the bank survey. Recheck direct reach until the feet actually leave.
        if (condition.ready() && turnToLaunchTrunk(player, grounded, tick)) return true;
        boolean wanted = channelObjective(crossing.objective());
        if (!crossing.committed() && route.hasPlan()) {
            boolean valid = wanted && !wet && condition.ready() && crossing.launch().equals(route.currentPlan().bestNode());
            if (valid && route.tick(tick, false) == RouteExecutor.Status.RUNNING) {
                statusText = "walking to a low entry beside the channel";
                return true;
            }
            route.clear();
            if (!valid || !grounded || !player.getBlockPos().equals(crossing.launch())) {
                crossing.end(tick);
                return false;
            }
        }
        var step = crossing.tick(player.getPos(), grounded, wet, tick, condition, wanted, this::swimCell);
        switch (step.action()) {
            case ABORT -> {
                if (committed) course.stopSwim(tick);
                if (wet) motor.requestJump();
                return false;
            }
            case LAND -> {
                course.bankWalk.reset();
                course.stopSwim(tick);
                treeApproach.stalled = 0;
                shoreExit.land(step.target(), step.bearing(), tick);
                return leaveWater(player, tick);
            }
            case LOOK -> {
                statusText = wet ? "checking the next stretch of water" : "checking the bank near the destination";
                float pitch = wet ? 13 : 20;
                motor.lookAtAngles((float) Math.toDegrees(step.bearing()) - 90, pitch, Motor.LookMode.SCAN);
                if (wet) motor.requestJump();
            }
            case SWIM, RETURN -> {
                statusText = step.action() == ChannelSwim.Action.RETURN
                    ? "returning along the verified channel" : "swimming toward the destination bank";
                motor.moveToward(Vec3d.ofBottomCenter(step.target()), false, wet, false, true);
            }
        }
        return true;
    }

    private boolean tryChannelSwim(ClientPlayerEntity player, int tick, double heading) {
        boolean wet = player.isTouchingWater();
        if (!channelTravel() || !wet && !player.isOnGround() || player.hasVehicle() || crossing.active()
                || player.getAir() < 200
                || player.isInLava() || smeltLoaded || packing != null || route.isMidPillar()
                || shoreExit.active() || shoreExit.avoidsReturn(tick, heading) || perception.observedWater().isEmpty()) return false;
        BlockPos feet = player.getBlockPos();
        if (wet) {
            feet = ShoreExit.surface(feet, this::channelCell);
            if (!ShoreExit.breathable(feet, this::channelCell)) return false;
        }
        BlockPos requested = wet || active == null ? null : woodTask()
            ? (activeTargetBlock != null ? activeTargetBlock : treeApproach.target)
            : surfaceWaypoint();
        if (!course.startSwim(feet, heading, tick, this::channelCell,
                channelObjective(requested) ? requested : null)) {
            if (wet || hunt.committed(tick) || escapeHeading != null && tick - escapedAt < 100
                    || !course.allowsWater(player.getPos(), heading, tick)) return false;
            if (boatJourney(active, overlandWaypoint)
                    && tryBoatCrossing(player, client.world, tick, heading)) return true;
            return surveyRunout(player, heading, tick);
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
                && !perception.hasIncomingArrow()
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
        if (course.channel.active()) return tickDestinationSwim(player, tick);
        if (!course.swimming()) return false;
        // A new task or waypoint cannot turn a committed surface crossing into a U-turn.
        if (player.getAir() < 140 || behindRetreat(player.getBlockPos(), course.swimBank())
                || player.getHealth() <= 5 && (player.getAir() < 220 || !perception.visibleHostiles().isEmpty())) {
            if (player.isTouchingWater()) motor.requestJump();
            course.stopSwim(tick);
            return false;
        }
        boolean grounded = player.isOnGround() && !player.isTouchingWater();
        if (grounded && course.approachingWater()) {
            var condition = channelCondition(player, tick);
            if (changingPlan || condition.threatened() || condition.hurt()) {
                course.stopSwim(tick);
                return false;
            }
            if (condition.ready() && turnToLaunchTrunk(player, true, tick)) return true;
        }
        BlockPos bank = course.swimBank();
        if (course.preparingSwim()) {
            if (prepareChannel(player, bank, tick)) return true;
            if (!course.swimming()) return false;
        }
        BlockPos target = course.swimTarget(player.getPos(), grounded, player.isTouchingWater(), tick, this::channelCell);
        if (target == null) {
            if (grounded && course.landedAfterSwim(player.getBlockPos(), bank, this::channelCell)) {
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
        walkDryHeading(player, world, headingRad, currentTick, label, null);
    }

    private void walkDryHeading(ClientPlayerEntity player, ClientWorld world, double headingRad, int currentTick,
                                String label, BlockPos landmark) {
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
            motor.inspectFooting(new Vec3d(nx + 0.5, player.getY() - 1, nz + 0.5));
            exploreStuckTicks += 2;
            return;
        }
        Vec3d target = player.getPos().add(dx * 10.0, 0, dz * 10.0);

        // A collision against a trunk or shoulder says nothing about the
        // ceiling. Let a witnessed route own any cut and its following step.
        var feet = player.getBlockPos();
        var clearance = StridePassage.check(perception, player.getPos(), dx * 1.15, dz * 1.15);
        boolean tree = ForestTravel.obstructed(perception, feet, new BlockPos(nx, feet.getY(), nz));
        boolean obstructed = tree || clearance == StridePassage.Clearance.BLOCKED;
        if (obstructed && currentTick >= nextDetourCheck && player.isOnGround() && !route.hasPlan()
                && !motor.isMining() && !player.isUsingItem() && !changingPlan && !committedOreWork()
                && (terrainTask() || active != null && active.kind() == TaskKind.GATHER_FLINT)
                && !reflexes.flood.near(feet) && !perception.hasIncomingArrow()
                && perception.visibleHostiles().isEmpty() && (escapeHeading == null || currentTick - escapedAt >= 100)) {
            nextDetourCheck = currentTick + 8;
            var walk = ForestTravel.through(pathfinder, perception, player, feet, headingRad, course, currentTick);
            if (walk != null && !behindRetreat(feet, walk.bestNode())) {
                route.setPlan(walk);
                if (route.tick(currentTick, false) == RouteExecutor.Status.RUNNING) {
                    sideStepPlan = walk;
                    sideStepUntil = currentTick + 90;
                    return;
                }
                route.clear();
            }
        }

        // Ground contact alone cannot authorize a jump. A lateral scrape
        // or a low ceiling must leave control with obstacle navigation.
        boolean unjumpableAhead = obstructed || isUnjumpableObstacleAhead(player, world, headingRad);
        if (directedSurfaceLeg() && !course.backingOut() && (unjumpableAhead
                || Math.cos(headingRad - surfaceBearing(player)) < .5)
                && tryTerrainPassage(player, world, null, currentTick)) return;
        if (unjumpableAhead && player.horizontalCollision) {
            exploreStuckTicks += 4; // sidestep in ~0.25s instead of rubbing against an unjumpable wall/fence!
        }
        boolean stepUpAhead = !unjumpableAhead && motor.hasJumpHeadroom(player)
            && shouldStepUpAlongHeading(player, world, headingRad);
        boolean jump = stepUpAhead || player.isTouchingWater();

        // Read the next rise in the direction of travel. A new course or
        // actual change of vantage can move the look while marching.
        float moveYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        if (landmark != null)
            motor.lookAlongTravel(moveYaw, 8, Math.sqrt(landmark.getSquaredDistance(player.getBlockPos())));
        else motor.lookAlongTravel(moveYaw, Motor.gradePitch(stepUpAhead ? 1 : 0), Double.POSITIVE_INFINITY);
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
        return !Perception.isPassable(world.getBlockState(ahead.up()))
            || !Perception.isPassable(stFeet) && (!Perception.isPassable(world.getBlockState(ahead.up(2)))
                || !Perception.isPassable(world.getBlockState(player.getBlockPos().up(2))));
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

    /** A dry detour cannot spend a turn's cooldown sprinting into the very pond it is avoiding. */
    private boolean hasDangerousDropAhead(int bx, int by, int bz) {
        return hasDangerousDropAhead(perception, bx, by, bz);
    }

    private static boolean hasDangerousDropAhead(Perception perception, int bx, int by, int bz) {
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
        return isHeadingIntoWaterOrWall(perception, player.getPos(), world, rad);
    }

    static boolean isHeadingIntoWaterOrWall(Perception perception, Vec3d pos, ClientWorld world, double rad) {
        double dx = Math.cos(rad);
        double dz = Math.sin(rad);
        int by = BlockPos.ofFloored(pos).getY();
        if (StridePassage.check(perception, pos, dx * 1.15, dz * 1.15) == StridePassage.Clearance.BLOCKED)
            return true;
        // Immediate 1-block sheer wall or >=4-block cliff drop check (never sprint off mountain cliffs or ravines!)
        int bx1 = (int) Math.floor(pos.x + dx * 1.15);
        int bz1 = (int) Math.floor(pos.z + dz * 1.15);
        BlockState atFeet = perception.getObserved(bx1, by, bz1);
        BlockState atHead = perception.getObserved(bx1, by + 1, bz1);
        if (atFeet == null || atFeet.getCollisionShape(world, new BlockPos(bx1, by, bz1)).getMax(Direction.Axis.Y) > 1.25) return true;
        if (!Perception.isPassable(atFeet) && !Perception.isPassable(atHead)) return true;
        if (hasDangerousDropAhead(perception, bx1, by, bz1)) return true;
        int bx2 = (int) Math.floor(pos.x + dx * 2.15);
        int bz2 = (int) Math.floor(pos.z + dz * 2.15);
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
                    && hasDangerousDropAhead(perception, bx2, step1Y, bz2)) return true;
        }

        // Track surface elevation step-by-step so gentle 1-block-per-step hillsides are climbable while sheer cliffs & water are avoided!
        int prevY = by;
        for (int dist = 2; dist <= 6; dist += 2) {
            int bx = (int) Math.floor(pos.x + dx * dist);
            int bz = (int) Math.floor(pos.z + dz * dist);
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
        if (Double.isFinite(best)) return best;
        return overlandWaypoint || survey.pending() ? surfaceBearing(player) : course.bearingOr(currentRad);
    }

    private double scoreDryHeadings(ClientPlayerEntity player, ClientWorld world, double currentRad,
                                    boolean avoidCurrent, boolean preserveMacro) {
        double bestRad = Double.NaN;
        boolean retreating = escapeHeading != null && lastTick - escapedAt < 100;
        boolean detour = !retreating && (course.selecting() || course.committed());
        boolean resources = resourceSearch();
        boolean directed = !retreating && (overlandWaypoint || survey.pending());
        double axis = directed ? surfaceBearing(player) : currentRad;
        double bestScore = Double.NEGATIVE_INFINITY;
        boolean reversing = true;
        int by = player.getBlockY();
        Double lavaAudioRad = resources ? null : caves.lava.bearing(perception, player.getBlockPos(), lastTick);
        double center = resources && expedition.hasBearing() ? expedition.bearing() : currentRad;
        int[] farDists = {20, 28, 36, 44};
        for (int i = 0; i < 16; i++) {
            double rad = center + (i * Math.PI * 2.0 / 16.0);
            if (shoreExit.avoidsReturn(lastTick, rad)) continue;
            if (!retreating && !course.allows(player.getPos(), rad, lastTick)) continue;
            if ((directed || resources && expedition.hasBearing()) && !course.backingOut() && !course.canBackOut()
                    && Math.cos(rad - (resources ? expedition.bearing() : axis)) < -.05) continue;
            if (resources && !expedition.allows(rad, detour)) continue;
            if (!retreating && (resources && expedition.hasBearing() || directed) && course.drifting(lastTick)
                    && !course.canBackOut() && !course.backingOut()
                    && Math.cos(rad - (resources ? expedition.bearing() : axis)) < .3) continue;
            boolean reverse = !detour && !directed && !resources && Math.cos(rad - currentRad) < -0.5;
            if (reverse && !reversing) continue;
            double dx = Math.cos(rad);
            double dz = Math.sin(rad);
            double score = detour ? course.headingScore(player.getPos(), rad)
                : resources ? 5 * Math.cos(rad - currentRad)
                : headingContinuityScore(rad, currentRad, surfaceMacroHeadingRad, surfaceMacroHeadingSet, avoidCurrent, preserveMacro);
            if (retreating) score += 60 * (dx * escapeHeading.x + dz * escapeHeading.z);
            else if (resources) score += expedition.headingScore(player.getPos(), rad, detour);
            else if (directed) {
                score += survey.headingScore(player.getPos(), rad);
                score += (overlandWaypoint ? 90 : 54) * Math.cos(rad - axis);
            }
            if (!detour && !retreating && !overlandWaypoint) score += course.headingScore(player.getPos(), rad);

            // The bearing cannot override a blocked jump, an unrevealed drop or a hazard.
            int bx1 = (int) Math.floor(player.getX() + dx * 0.95);
            int bz1 = (int) Math.floor(player.getZ() + dz * 0.95);
            BlockState f = perception.getObserved(bx1, by, bz1);
            BlockState h = perception.getObserved(bx1, by + 1, bz1);
            if (!Perception.isPassable(h) || !h.getFluidState().isEmpty() || hasDangerousDropAhead(bx1, by, bz1)) continue;
            if (!Perception.isPassable(f) && (!Perception.isSolidSupport(f)
                    || !Perception.isPassable(perception.getObserved(bx1, by + 2, bz1)))) continue;
            if (avoidCurrent && (detour || survey.underway() || resources) && Math.abs(wrapAngleRad(rad - currentRad)) < 0.55) score -= 50;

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
                        score += resources ? -24 : 35;
                        matched = true;
                        break;
                    }
                    if (Perception.isSolidSupport(st)) {
                        score += 6.0;
                        if (resources && expedition.needsWood()) {
                            if (st.isIn(BlockTags.LOGS) || st.isIn(BlockTags.LEAVES)) score += 21;
                            else if (st.isOf(Blocks.GRASS_BLOCK) || st.isOf(Blocks.PODZOL) || st.isOf(Blocks.MOSS_BLOCK)) score += 7;
                        }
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
                score += course.committed() || directed || resources && expedition.hasBearing() ? novelty * 0.18 : novelty;
            }
            if (reverse != reversing || score > bestScore) {
                reversing = reverse;
                bestScore = score;
                bestRad = rad;
            }
        }
        return bestRad;
    }

    private static boolean openSurface(ClientPlayerEntity player, ClientWorld world) {
        return player.getBlockY() >= 60 && world.getLightLevel(net.minecraft.world.LightType.SKY, player.getBlockPos()) >= 12;
    }

    static boolean seekStairSite(Perception sight, BlockPos feet, boolean permitted, LedgeExit.Probe probe) {
        return !permitted || StairApproach.thin(sight, feet) || StairApproach.wet(sight, feet)
            || !StairApproach.ready(sight, feet) && LedgeExit.hasLip(feet, probe);
    }

    static StairApproach.Action stairAction(StairApproach search, Perception sight, BlockPos feet,
                                             boolean grounded, float yaw, int tick,
                                             java.util.function.Predicate<BlockPos> accept,
                                             java.util.function.Predicate<BlockPos> descend) {
        // Firm footing may still be a rejected stair entrance. Let the
        // same acceptance check choose both when to dig and when to leave.
        var action = search.next(sight, feet, grounded, yaw, tick, accept);
        if (grounded && action != StairApproach.Action.DIG && descend.test(search.target()))
            return StairApproach.Action.DESCEND;
        return action;
    }

    private boolean approachStair(ClientPlayerEntity player, ClientWorld world, String purpose, int threshold, int tick) {
        BlockPos feet = player.getBlockPos();
        boolean surface = openSurface(player, world);
        if (route.isMidPillar() || route.isMidBridge() || motor.breakingProgress() > 0
                || reflexes.flood.near(feet) || !surface) {
            if (stairApproach.owns(route.currentPlan())) route.clear();
            if (!surface) stairApproach.clear();
            return false;
        }
        if ((player.isTouchingWater() || shoreExit.active()) && leaveWater(player, tick)) return true;
        if (!stairApproach.active() && (!player.isOnGround() || !seekStairSite(perception, feet,
                progressMonitor == null || progressMonitor.permitsStair(feet, threshold, tick), this::ledgeCell))) return false;
        var previous = stairApproach.target();
        var action = stairAction(stairApproach, perception, feet, player.isOnGround() && !player.isTouchingWater(),
            player.getYaw(), tick, at -> (progressMonitor == null || progressMonitor.permitsStair(at, threshold, tick))
                && !oreThreatened(feet, at), target -> tryLowerTread(player, world, target, tick));
        if (action == StairApproach.Action.DESCEND) return true;
        if (tracer != null && (!java.util.Objects.equals(previous, stairApproach.target())
                || action == StairApproach.Action.BLOCKED)) {
            tracer.event("stair_site", "action", action.name(), "from", feet.toShortString(),
                "target", stairApproach.target() == null ? "" : stairApproach.target().toShortString(),
                "bearingOnly", stairApproach.target() != null && stairApproach.hint());
        }
        if (!stairApproach.owns(route.currentPlan())) route.clear();
        switch (action) {
            case DIG -> {
                replanCooldown = 0;
                return false;
            }
            case LOOK -> {
                motor.lookAtAngles(stairApproach.turn(), 12, Motor.LookMode.SCAN);
                statusText = "looking for solid ground to mine " + purpose;
            }
            case SCOUT -> exploreForResources(player, world, tick, "seeking an inland approach for " + purpose);
            case BLOCKED -> finishActive("partial", "could not reach firm ground for " + purpose
                + " from this patch. Try another shore or an observed cave", tick);
            case APPROACH -> {
                BlockPos goal = stairApproach.target();
                statusText = "returning to firm ground for " + purpose;
                if (player.isOnGround() && !route.hasPlan() && replanCooldown <= 0) {
                    var plan = pathfinder.search(perception, player, feet, Pathfinder.Goal.near(goal, 0), TerrainPassage.WALK);
                    if (!plan.isEmpty() && (plan.complete()
                            || plan.bestNode().getSquaredDistance(goal) < feet.getSquaredDistance(goal))) {
                        stairApproach.follow(plan);
                        route.setPlan(plan);
                    } else replanCooldown = 8;
                }
                if (route.hasPlan()) {
                    var state = route.tick(tick, false);
                    if (state != RouteExecutor.Status.RUNNING) route.clear();
                    if (state == RouteExecutor.Status.STUCK) stairApproach.reject();
                } else if (goal.getY() < feet.getY() - 1
                        && Math.hypot(goal.getX() - feet.getX(), goal.getZ() - feet.getZ()) <= 3) {
                    statusText = "checking the lower approach to firm ground";
                    motor.lookAtPoint(Vec3d.ofCenter(goal), Motor.LookMode.SCAN);
                    perception.inspectWaterline(Vec3d.ofCenter(goal.down()));
                } else {
                    double bearing = Math.atan2(goal.getZ() - feet.getZ(), goal.getX() - feet.getX());
                    walkDryHeading(player, world, bearing, tick, statusText, goal);
                }
            }
        }
        return true;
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

    private boolean warningExit(ClientPlayerEntity player, int tick) {
        if (!player.isTouchingWater() || player.isSubmergedInWater() || player.getAir() < 250
                || course.swimming() || perception.bears.warning() == null) return false;
        if (shoreExit.active()) return true;
        var probe = bankChoices(player);
        var water = ShoreExit.surface(player.getBlockPos(), probe);
        return shoreExit.findBank(water, tick, waterBearing(player), probe) != null;
    }

    private static boolean isBoatUse(Task task) {
        if (task == null || task.kind() != TaskKind.USE_ITEM || task.target() == null) return false;
        String item = VanillaRecipeCatalog.stripNamespace(task.target().trim().toLowerCase(java.util.Locale.ROOT));
        return item.equals("boat") || item.endsWith("_boat") || item.endsWith("_raft");
    }

    private boolean tryBoatReturn(ClientPlayerEntity player, int tick) {
        Task work = active;
        if (work == null && boatReturn.canHandOff(queue.peekFirst())) return false;
        if (!boatReturn.running() && work != null && work.kind() != TaskKind.CRAFT && !isBoatUse(work)) return false;
        boolean returned = boatReturn.returned(work, client);
        boolean claimed = boatReturn.tick(client, perception, motor, route, shoreExit, this::recoveryCell,
            p -> !behindRetreat(player.getBlockPos(), p) && !reflexes.flood.near(p), work,
            () -> active == work && client.player == player && !changingPlan && !dispatchStopped
                && (work != null || queue.isEmpty() && !diagnosticOrderOnly() && !branches.ready()
                    && !fieldWork.pending() && !fast.pending() && fast.current() == null)
                && client.currentScreen == null && inventorySettled() && !smeltLoaded && packing == null
                && !portal.isActive() && !crossing.active() && !course.swimming() && !shoreExit.active()
                && !route.isMidPillar() && !route.isMidBridge() && !motor.isMining()
                && perception.visibleHostiles().isEmpty() && !reflexes.flood.near(player.getBlockPos())
                && (escapeHeading == null || lastTick - escapedAt >= 100), tick);
        if (returned && work.kind() == TaskKind.CRAFT && !changingPlan && satisfiedNow(work)) {
            finishCraft(client.world, tick, "completed", "recovered the deployed boat");
            return true;
        }
        if (claimed) {
            statusText = boatReturn.status();
            if (work != null) activeTicks++;
        }
        return claimed;
    }

    private boolean tickBoatUse(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (!isBoatUse(active)) return false;
        boatLaunch.begin(active);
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
        if (destination == null && next != null && (next.kind() == TaskKind.NAVIGATE
                || next.kind() == TaskKind.EXPLORE)) destination = next.pos();
        if (destination == null) destination = water;
        double bearing = destination == null ? course.bearingOr(exploreHeadingRad)
            : Math.atan2(destination.getZ() + 0.5 - player.getZ(), destination.getX() + 0.5 - player.getX());
        if (activeTicks >= 180 || !BoatRecovery.safe(player, perception) || changingPlan || dispatchStopped
                || reflexes.flood.near(player.getBlockPos())) {
            finishActive("failed", "no safe approach to a clear boat launch", tick);
            return true;
        }
        if (boatLaunch.owns(route.currentPlan()) && route.hasPlan()) {
            statusText = "walking to a clear boat launch";
            var result = route.tick(tick, false);
            if (result == RouteExecutor.Status.RUNNING) return true;
            if (result != RouteExecutor.Status.COMPLETE) boatLaunch.interrupted();
            route.clear();
        }
        if (!player.isTouchingWater() && !player.isOnGround()) return true;
        // A short roof over the launch stance need not cover the water.
        // The hull still needs its whole observed lane and a live use ray.
        boolean daylight = world.getRegistryKey() == World.OVERWORLD
            && world.getLightLevel(net.minecraft.world.LightType.SKY, player.getBlockPos()) > 0;
        if ((daylight || !isUndergroundOrRoofed(player, world)) && beginCrossing(player, tick, bearing, true)) return true;
        if (!player.isTouchingWater()) {
            statusText = "checking clearance along the boat course";
            if (boatLaunch.inspect(player.getPos(), tick, perception, motor)) return true;
            var feet = player.getBlockPos();
            var walk = boatLaunch.approach(perception, feet, bearing, this::swimCell,
                p -> !behindRetreat(feet, p) && !reflexes.flood.near(p));
            if (walk != null) {
                if (!walk.isEmpty()) route.setPlan(walk);
                else boatLaunch.inspect(player.getPos(), tick, perception, motor);
                return true;
            }
        }
        // An unsuccessful survey is not a failed boat placement. Keep an
        // adjacent approach eligible when new evidence becomes available.
        finishActive("failed", "no verified open boat lane from reachable shore", tick);
        return true;
    }

    private boolean tryBoatCrossing(ClientPlayerEntity player, ClientWorld world, int tick, double bearing) {
        if (changingPlan || dispatchStopped || caveJourney.active() || hunt.committed(tick)
                || escapeHeading != null && tick - escapedAt < 100) return false;
        if (!crossing.ready(tick) || player.hasVehicle() || course.excludesLaunch(player.getPos(), tick)
                || !player.isTouchingWater() && (!player.isOnGround() || route.hasPlan())
                || !perception.visibleHostiles().isEmpty() || perception.hasIncomingArrow()
                || !course.allowsWater(player.getPos(), bearing, tick)
                || player.isSubmergedInWater() || !unfinishedSmelts.isEmpty()
                || packing != null || smeltLoaded || route.isMidPillar() || perception.observedWater().isEmpty()
                || shoreExit.avoidsReturn(tick, bearing) || SafeDescent.countBoats(player) == 0
                || isUndergroundOrRoofed(player, world)) return false;
        if (player.getHealth() <= 10 || player.getAir() < 200) return false;
        return beginCrossing(player, tick, bearing, false);
    }

    private boolean surveyRunout(ClientPlayerEntity player, double bearing, int tick) {
        if (!perception.visibleHostiles().isEmpty()) return false;
        Vec3d runout = shoreExit.survey(player.getBlockPos(), bearing, tick, this::channelCell,
            SafeDescent.countBoats(player) > 0);
        if (runout == null) return false;
        statusText = "checking the far bank for a way inland";
        motor.lookAtPoint(shoreExit.focus(player.getPos()), Motor.LookMode.NORMAL);
        shoreExit.inspectRunout(player.getPos(), player.getYaw(), player.getPitch(), tick, perception);
        return true;
    }

    private boolean beginCrossing(ClientPlayerEntity player, int tick, double bearing, boolean explicit) {
        return beginCrossing(player, tick, BoatCrossing.launch(player.getPos(), bearing, explicit, this::channelCell), explicit);
    }

    private boolean beginCrossing(ClientPlayerEntity player, int tick, BoatCrossing.Launch launch, boolean explicit) {
        if (launch == null || shoreExit.avoidsReturn(tick, launch.bearing())
                || !course.allowsWater(player.getPos(), launch.bearing(), tick)) return false;
        int remaining = active != null && active.kind() == TaskKind.EXPLORE
            ? active.count() - (resourceSearch() ? expedition.creditedBlocks()
                : survey.pending() ? survey.snapshot().netBlocks() : 0) : 0;
        if (!BoatCourse.canDepart(active, remaining, launch.destination() != null)) return false;
        boolean equipped = ensureToolInHotbar(player, SafeDescent::isBoatStack);
        if (!equipped && !gui.isBusy()) return false;
        route.clear();
        if (course.swimming()) course.stopSwim(tick);
        sideStepUntil = 0;
        crossingRequest = explicit ? active : null;
        sailing = BoatCourse.begin(active, player.getPos(), launch, remaining, eyes.leg(), tick);
        if (shoreExit.active()) shoreExit = new ShoreExit();
        crossing.start(launch, SafeDescent.countBoats(player), tick);
        if (!equipped) {
            statusText = "moving boat to hotbar";
            return true;
        }
        return continueCrossing(player, tick);
    }

    private boolean guideBoat(ClientPlayerEntity player, int tick) {
        if (sailing == null || !crossing.rowing(player)) return false;
        var hull = player.getVehicle();
        boolean retired = changingPlan || dispatchStopped || !sailing.owns(active);
        sailing.update(active, retired, hull.getPos(), tick);
        if (sailing.reading() || sailing.owns(active) && eyes.reading()) {
            crossing.restOars(player, motor);
            if (!eyes.reading() && (sailing.readingExpired(tick) || !perception.canSurvey(player)
                    || player.getHealth() <= 10 || player.isOnFire() || player.isSubmergedInWater())) {
                sailing.land("partial", "unsafe to measure from open water");
            } else if (!eyes.reading() && hull.getVelocity().horizontalLengthSquared() > .0064) {
                statusText = "coasting to a stop for an Eye bearing";
                return true;
            } else {
                String result = eyes.afloat(active, player, client.world, tick, retired);
                statusText = eyes.status();
                if (result != null) sailing.land(result, statusText);
                else if (eyes.leg() != null) {
                    sailing.follow(eyes.leg(), tick);
                    course.beginLeg(active, player.getPos(), tick);
                    exploreHeadingRad = surfaceBearing(player);
                    course.orient(exploreHeadingRad);
                } else return true;
            }
        }
        crossing.aimCourse(sailing.heading(hull.getPos(), hull.getBlockY(), perception.observedGround(), tick));
        return false;
    }

    private boolean continueCrossing(ClientPlayerEntity player, int tick) {
        if (guideBoat(player, tick)) return true;
        crossing.tick(client, motor, perception, crossing.recovering() ? this::recoveryCell : this::channelCell, tick);
        statusText = crossing.status();
        if (crossing.active()) {
            if (sailing != null && sailing.landing() && crossing.rowing(player))
                statusText = "seeking a landing after the boat leg";
            return true;
        }
        var finished = sailing;
        sailing = null;
        if (finished != null && finished.owns(active) && EyeSearch.searching(active)
                && finished.result() != null) {
            finishActive(finished.result(), finished.reason(), tick);
        }
        if (crossing.failure() != null) {
            noteFailedBank(player, crossing.bearing(), tick, crossing.failure());
            if (crossingRequest != null && active == crossingRequest) finishActive("failed", crossing.failure(), tick);
            crossingRequest = null;
            return true;
        }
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
        if (boatReturn.running() && tryBoatReturn(player, tick)) return true;
        // A shallow work sheet has its own verified footing and retreat.
        // Keep the crossing controller available on actual loss of either.
        if (obsidianTask() && !shoreExit.active() && obsidianCut.committed(tick)
                && canWade(player, world, obsidianCut.block())) return false;
        // Respond at the waterline through the same swimmer that owns
        // the jump and landing. Don't turn back mid-crossing or delay air.
        if (warningExit(player, tick)) return leaveWater(player, tick);
        if (tickChannelSwim(player, tick)) return true;
        if (shoreExit.active() && (!shoreExit.inChannel() || crossingRequest != null
                || shoreExit.stalledTicks() > 0)) return leaveWater(player, tick);
        if (isBoatUse(active != null ? active : queue.peekFirst()) && !player.isSubmergedInWater()) {
            if (player.isTouchingWater()) motor.requestJump();
            return false;
        }
        if (!player.isTouchingWater() && shoreExit.surveying(tick) && !shoreExit.active()
                && tryChannelSwim(player, tick, shoreExit.surveyBearing())) return true;
        if (player.isTouchingWater() && tryFloatingMeal(player, tick)) return true;
        if (player.isTouchingWater() && !shoreExit.active() && collectingBoat()) {
            if (collectFloatingBoat(player, tick)) return true;
            if (floatingBoat != null && floatingBoat.owner() == active && tick - floatingBoat.started() <= 28
                    && floatingBoat.bank().getSquaredDistance(player.getBlockPos()) <= 16
                    && ShoreExit.dry(floatingBoat.bank(), this::recoveryCell))
                shoreExit.land(floatingBoat.bank(), floatingBoat.onward(), tick);
            return leaveWater(player, tick);
        }
        if (player.isTouchingWater() && !shoreExit.active() && tryChannelSwim(player, tick, waterBearing(player))) return true;
        if (player.isTouchingWater()) course.enteredWater(player.getPos(), tick);
        if (player.isTouchingWater() && (!shoreExit.active() || shoreExit.inChannel() && tick % 8 == 0)
                && boatJourney(active, overlandWaypoint)
                && tryBoatCrossing(player, world, tick, waterBearing(player))) return true;
        if (shoreExit.active() || player.isTouchingWater() && !isUndergroundOrRoofed(player, world)) {
            return leaveWater(player, tick);
        }
        if (ledgeExit != null && !player.isOnGround() && player.getBlockPos().getSquaredDistance(ledgeExit) <= 49) {
            motor.moveToward(Vec3d.ofBottomCenter(ledgeExit), false, false, false, true);
            statusText = "landing below the ledge";
            return true;
        }
        if (ledgeExit != null && player.isOnGround()) {
            // Complete the selected step after a cut or a change of task, while the
            // cells are still safe. Stop at touchdown, even on a second ledge.
            if (!LedgeExit.aboveLanding(player.getBlockPos(), ledgeExit) || player.isOnFire()
                    || perception.hasIncomingArrow() || !perception.activeThreats(player).isEmpty()
                    || route.isMidBridge() || route.isMidPillar()) {
                ledgeExit = null;
            } else if (descendFromLedge(player, world)) {
                statusText = "stepping down to observed footing";
                return true;
            }
        }
        return false;
    }

    private double waterBearing(ClientPlayerEntity player) {
        if (escapeHeading != null && lastTick - escapedAt < 100) return Math.atan2(escapeHeading.z, escapeHeading.x);
        if (hunt.committed(lastTick)) return Math.atan2(hunt.lastSeen().z - player.getZ(), hunt.lastSeen().x - player.getX());
        if (woodTask() && activeTargetBlock != null) {
            return Math.atan2(activeTargetBlock.getZ() + 0.5 - player.getZ(), activeTargetBlock.getX() + 0.5 - player.getX());
        }
        if (active != null && active.kind() == TaskKind.NAVIGATE && active.pos() != null) {
            return Math.atan2(active.pos().getZ() + 0.5 - player.getZ(), active.pos().getX() + 0.5 - player.getX());
        }
        return boatJourney(active, overlandWaypoint) ? surfaceBearing(player) : course.bearingOr(exploreHeadingRad);
    }

    private ShoreExit.Probe bankChoices(ClientPlayerEntity player) {
        return ShoreExit.bankChoices(this::checkedShore, perception.bears, player.isSubmergedInWater(), player.getAir());
    }

    private ShoreExit.Cell recoveryCell(BlockPos p) {
        return checkedShore(p) == ShoreExit.Cell.BLOCKED ? ShoreExit.Cell.BLOCKED : swimCell(p);
    }

    private ShoreExit.Cell checkedShore(BlockPos p) {
        BlockState seen = perception.getObserved(p);
        if (seen == null || !seen.equals(client.world.getBlockState(p))
                || perception.isNearKnownLava(p.getX(), p.getY(), p.getZ())
                || seen.isOf(Blocks.POINTED_DRIPSTONE) || seen.isOf(Blocks.SLIME_BLOCK)
                || seen.isOf(Blocks.NETHER_PORTAL) || seen.isOf(Blocks.END_PORTAL)) return ShoreExit.Cell.BLOCKED;
        return terrainCell(seen);
    }

    static boolean shoreCutSafe(BlockPos water, BlockPos cut, BlockPos bank, LavaBreach.Sight sight) {
        if (water == null || bank == null || bank.getY() != water.getY() + 1
                || bank.down().getSquaredDistance(water) != 1
                || !cut.equals(bank) && !cut.equals(bank.up())) return false;
        BlockState wall = sight.apply(cut), cap = sight.apply(cut.up());
        return terrainCell(sight.apply(water)) == ShoreExit.Cell.WATER
            && LedgeExit.cell(sight.apply(bank.down())) == LedgeExit.Cell.GROUND
            && LedgeExit.cell(wall) == LedgeExit.Cell.GROUND
            && !Pathfinder.protectedBlock(wall) && !Perception.isUnbreakable(wall)
            && cap != null && !Pathfinder.protectedBlock(cap) && !Perception.isHazardBlock(cap)
            && !cap.isOf(Blocks.POINTED_DRIPSTONE)
            && !(cap.getBlock() instanceof net.minecraft.block.FallingBlock)
            && !LavaBreach.exposes(sight.feet(), cut, bank.down(), sight, true, false);
    }

    private boolean canOpenBank(ClientPlayerEntity player, BlockPos cut, BlockPos bank) {
        if (client.player != player || client.world != player.getWorld() || player.isSubmergedInWater()
                || player.getAir() < 240 || player.isInLava() || player.isOnFire() || player.isUsingItem()
                || player.hasVehicle() || perception.hasIncomingArrow() || !perception.activeThreats(player).isEmpty()
                || !safeMineSite(player, cut)) return false;
        BlockState wall = perception.getObserved(cut);
        return wall != null && wall == client.world.getBlockState(cut) && hasPocketTool(player, wall)
            && shoreCutSafe(shoreExit.waterline(), cut, bank, LavaBreach.sight(client, perception));
    }

    static boolean shoreCraftReady(Task task, GuiHands.State guiState, boolean workspaceSettled,
                                    java.util.function.Predicate<Task> supplied) {
        return task != null && task.kind() == TaskKind.CRAFT && guiState == GuiHands.State.DONE
            && workspaceSettled && supplied.test(task);
    }

    private boolean leaveWater(ClientPlayerEntity player, int tick) {
        // A completed inventory recipe may have closed its menu on the very
        // tick water took over movement. Preserve the normal order receipt.
        if (shoreCraftReady(active, gui.state(), placedTablePos == null && !autoTorchSessionActive
                && client.currentScreen == null && player.currentScreenHandler == player.playerScreenHandler
                && player.currentScreenHandler.getCursorStack().isEmpty(), this::satisfiedNow)) {
            finishCraft(client.world, tick, "completed", "carrying requested " + active.target());
        }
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
            ledgeExit = null;
            exploreClimbingOut = false;
            sideStepUntil = 0;
        }
        ShoreExit.Step step = shoreExit.tick(player.getPos(), player.isTouchingWater(), player.isOnGround(),
            tick, waterBearing(player), bankChoices(player));
        if (progressMonitor != null) progressMonitor.observeShore(shoreExit, player.getBlockPos(), tick);
        if (step == null) {
            exploreHeadingRad = shoreExit.heading();
            exploreProgressAnchor = exploreLastPos = player.getPos();
            exploreAnchorTicks = exploreStuckTicks = exploreFlipCount = headingBadFlipStreak = 0;
            exploreClimbCooldownUntilTick = surveyRecenterTick = tick + 60;
            lastHeadingBadFlipTick = tick;
            if (shoreExit.arrived()) course.crossed();
            if (crossingRequest != null) {
                if (active == crossingRequest) {
                    if (shoreExit.arrived()) finishActive("completed", "crossed by boat and reached dry land, "
                        + (crossing.recovered() ? "boat recovered" : "boat recovery unconfirmed"), tick);
                    else finishActive("failed", "could not secure the planned boat landing", tick);
                }
                crossingRequest = null;
                return true;
            }
            return false;
        }
        if (step.cut() != null) {
            BlockPos cut = step.cut();
            if (!canOpenBank(player, cut, step.target()) || motor.findAimPoint(cut) == null) {
                shoreExit.reject(tick);
                motor.requestJump();
                statusText = "bank step unsafe or out of reach";
                return true;
            }
            shoreExit.cutting(cut, tick, motor.breakingProgress(cut));
            motor.mineGuarded(cut, () -> canOpenBank(player, cut, step.target()));
            if (player.isSubmergedInWater() || !player.isOnGround()) motor.requestJump();
            statusText = "cutting a step above the waterline";
            return true;
        }
        if (step.target() == null) {
            if (!shoreExit.blocked()) motor.lookAroundHumanized((float) Math.toDegrees(shoreExit.heading()) - 90,
                24, 55, 10, tick, Motor.LookMode.SCAN);
        } else {
            // Correct the body toward the tread without turning the camera
            // back toward its centre as a jump carries us over the lip.
            motor.lookAtAngles((float) Math.toDegrees(shoreExit.steering()) - 90, 10, Motor.LookMode.NORMAL);
            if (!step.jump() && player.isTouchingWater() && !player.isSubmergedInWater()) {
                // Reach the open column before jumping. A normal swim request
                // would automatically push the head back into the low ceiling.
                motor.moveRelativeToYaw(step.target().getX() + .5 - player.getX(),
                    step.target().getZ() + .5 - player.getZ(), false, false);
            } else motor.moveToward(Vec3d.ofBottomCenter(step.target()), false, step.jump(), false, false);
        }
        if (step.jump()) motor.requestJump();
        statusText = shoreExit.blocked() ? "no verified exit from this waterline"
            : step.target() == null ? "looking for a clear bank"
            : shoreCell(step.target()) == ShoreExit.Cell.WATER ? "swimming along the bank" : "climbing out of water";
        return true;
    }

    BlockPos findImmediateReachableLog(ClientPlayerEntity player, ClientWorld world) {
        return nearbyTrunk(player, world, null, true);
    }

    private BlockPos nearbyTrunk(ClientPlayerEntity player, ClientWorld world, BlockPos site, boolean directOnly) {
        BlockPos feet = player.getBlockPos();
        int blocks = scaffoldCount(player);
        return trunkAccess.nearby(perception.observedLogs(), feet, site, lastChoppedLogPos, lastTick, directOnly,
            p -> !behindRetreat(feet, p) && !minePursuit.declined(p) && (portal == null || !portal.protects(p))
                && !MiningFace.supports(player.getBoundingBox(), p) && safeMineCut(p, false),
            p -> canAimAt(player, p) && world.getBlockState(p).isIn(BlockTags.LOGS),
            p -> !blacklistedTargets.contains(p) && isSelectableTreeLog(Math.hypot(p.getX() - feet.getX(), p.getZ() - feet.getZ()),
                p.getY() - feet.getY(), perception.observedLogs().contains(p.down()), blocks));
    }

    enum LedgeAction { KEEP_ROUTE, STEP, CUT, INSPECT }
    record LedgePlan(LedgeAction action, BlockPos target) {}

    /** Surface travel and cross-plan recovery share this choice. Only a verified
     * failure may displace a route that is already taking us somewhere. */
    static LedgePlan ledgePlan(BlockPos tread, double heading, float health, boolean followingRoute,
                               boolean recovering, LedgeExit.Probe probe,
                               java.util.function.Predicate<BlockPos> canCut) {
        if (!recovering && (followingRoute || !LedgeExit.elevated(tread, probe)
                && !LedgeExit.endsAhead(tread, heading, probe))) return new LedgePlan(LedgeAction.KEEP_ROUTE, null);
        return lowerPlan(tread, heading, health, recovering, probe, canCut, p -> false);
    }

    private static LedgePlan lowerPlan(BlockPos tread, double heading, float health, boolean recovering,
                                      LedgeExit.Probe probe, java.util.function.Predicate<BlockPos> canCut,
                                      java.util.function.Predicate<BlockPos> visited) {
        BlockPos landing = LedgeExit.choose(tread, heading, health, probe, visited);
        if (landing != null) return new LedgePlan(LedgeAction.STEP, landing);
        BlockPos notch = LedgeExit.stepCut(tread, heading, health, probe, canCut);
        if (notch != null) return new LedgePlan(LedgeAction.CUT, notch);
        return new LedgePlan(recovering || LedgeExit.elevated(tread, probe)
            ? LedgeAction.INSPECT : LedgeAction.KEEP_ROUTE, null);
    }

    private LedgePlan ledgePlan(ClientPlayerEntity player, BlockPos tread, double heading, boolean recovering) {
        return ledgePlan(tread, heading, player.getHealth(), route.hasPlan(), recovering,
            p -> lastTick < blockedLedgeUntil && p.equals(blockedLedgeFloor) ? LedgeExit.Cell.BLOCKED : ledgeCell(p),
            p -> canCutStep(player, p));
    }

    /** A distant destination can be correct even if the current partial
     * path only returns to the same shelf. Keep complete routes and let
     * ordinary travel establish progress before considering a side exit. */
    static LedgePlan lowerTread(LedgeExit.Search search, BlockPos tread, BlockPos destination, double fallback, float health,
                                int tick, Pathfinder.Plan path, LedgeExit.Probe probe,
                                java.util.function.Predicate<BlockPos> canCut,
                                java.util.function.Predicate<BlockPos> unseen) {
        var keep = new LedgePlan(LedgeAction.KEEP_ROUTE, null);
        if (!search.confined(tread, tick) || path != null && path.complete()
                || !LedgeExit.hasLip(tread, probe)) return keep;
        double heading = destination == null ? fallback
            : Math.atan2(destination.getZ() - tread.getZ(), destination.getX() - tread.getX());
        var plan = lowerPlan(tread, heading, health, true, probe, canCut, search::visited);
        if (plan.action() != LedgeAction.INSPECT) return plan;
        BlockPos edge = search.inspection(tread, heading, probe, unseen);
        return edge == null ? keep : new LedgePlan(LedgeAction.INSPECT, edge);
    }

    private boolean tryLowerTread(ClientPlayerEntity player, ClientWorld world, BlockPos destination, int tick) {
        if (changingPlan || !canMineNow(player) || player.isUsingItem() || player.hasVehicle() || player.isOnFire()
                || route.isMidPillar() || route.isMidBridge() || motor.isMining() || committedOreWork()
                || passage.target() != null || course.swimming() || crossing.active() || shoreExit.active()
                || ledgeExit != null || ledgeCut != null || tick < ledgeRetryTick || reflexes.flood.near(player.getBlockPos())
                || descent.preferredMethod() == SafeDescent.Method.AVOID || perception.hasIncomingArrow()
                || !perception.activeThreats(player).isEmpty() || escapeHeading != null && tick - escapedAt < 100) return false;
        BlockPos tread = ledgeTread(player);
        if (tread == null) return false;
        var plan = lowerTread(shelfSearch, tread, destination, exploreHeadingRad, player.getHealth(), tick,
            route.hasPlan() ? route.currentPlan() : null,
            p -> tick < blockedLedgeUntil && p.equals(blockedLedgeFloor) ? LedgeExit.Cell.BLOCKED : ledgeCell(p),
            p -> canCutStep(player, p), p -> perception.getObserved(p) == null);
        if (plan.action() == LedgeAction.KEEP_ROUTE || behindRetreat(tread, plan.target())) return false;
        route.clear();
        replanCooldown = sideStepUntil = overlandDetourUntil = 0;
        if (plan.action() == LedgeAction.INSPECT) {
            BlockPos edge = plan.target();
            BlockPos vantage = LedgeExit.vantage(tread, edge, this::checkedTread);
            if (vantage == null) return false;
            Vec3d center = Vec3d.ofBottomCenter(vantage);
            if (!tread.equals(vantage)) {
                motor.moveToward(center, false, false, false, true);
                statusText = "walking to a supported view of the ledge";
                return true;
            }
            Vec3d direction = Vec3d.ofBottomCenter(edge).subtract(center);
            // Stay inside the support while bringing the fall column into
            // view. Only first-hit rays can supply the missing evidence.
            motor.moveToward(center.add(direction.multiply(.32)), false, false, true, false);
            motor.lookAtPoint(Vec3d.ofCenter(edge.down(3)), Motor.LookMode.SCAN);
            for (int down = 2; down <= 4; down++) perception.inspectWaterline(Vec3d.ofCenter(edge.down(down)));
            statusText = "checking footing below the ledge";
            return true;
        }
        if (plan.action() == LedgeAction.CUT) return beginLedgeCut(player, plan.target(), tick);
        shelfSearch.issued(plan.target());
        ledgeExit = plan.target();
        ledgeLastPos = player.getPos();
        ledgeStuckTicks = 0;
        statusText = "stepping down to observed footing";
        return descendFromLedge(player, world);
    }

    private boolean recoverLedge(ClientPlayerEntity player, ClientWorld world, int tick) {
        BlockPos tread = ledgeTread(player);
        if (tread == null || !canMineNow(player) || player.hasVehicle() || player.isOnFire()
                || perception.hasIncomingArrow() || !perception.activeThreats(player).isEmpty()
                || descent.preferredMethod() == SafeDescent.Method.AVOID) return false;
        double heading = active.pos() == null ? exploreHeadingRad
            : Math.atan2(active.pos().getZ() - tread.getZ(), active.pos().getX() - tread.getX());
        LedgePlan plan = ledgePlan(player, tread, heading, true);
        if (plan.action() == LedgeAction.STEP) {
            ledgeExit = plan.target();
            ledgeLastPos = player.getPos();
            ledgeStuckTicks = 0;
            progressMonitor.recordLocalEscapeHandled(tread, "lower_tread", tick);
            if (!descendFromLedge(player, world)) return false;
            statusText = "taking a lower step past the obstruction";
            return true;
        }
        if (plan.action() == LedgeAction.CUT) {
            progressMonitor.recordLocalEscapeHandled(tread, "cut_lower_step", tick);
            return beginLedgeCut(player, plan.target(), tick);
        }
        if (!descent.tryShortDrop(player, world, tick, progressMonitor)) return false;
        statusText = descent.statusText();
        return true;
    }

    private boolean beginLedgeCut(ClientPlayerEntity player, BlockPos step, int tick) {
        ledgeCut = step;
        ledgeCutUntil = tick + 65;
        return continueLedgeCut(player, tick);
    }

    private boolean canCutStep(ClientPlayerEntity player, BlockPos step) {
        if (portal != null && portal.protects(step)) return false;
        BlockState seen = perception.getObserved(step);
        if (LedgeExit.dryLeaf(seen)) return canCutLeaf(player, step);
        return seen != null && (disposableWall(seen) || seen.isIn(BlockTags.DIRT))
            && hasPocketTool(player, seen) && canMineNow(player) && safeMineSite(player, step)
            && !oreThreatened(player.getBlockPos(), step) && canAimAt(player, step)
            && client.world.getBlockState(step).equals(seen);
    }

    private boolean continueLedgeCut(ClientPlayerEntity player, int tick) {
        BlockPos step = ledgeCut;
        BlockPos tread = ledgeTread(player);
        if (tread != null && canMineNow(player) && tick < ledgeCutUntil && !player.isOnFire()
                && !player.isUsingItem() && !player.hasVehicle() && client.currentScreen == null
                && descent.preferredMethod() != SafeDescent.Method.AVOID
                && !perception.hasIncomingArrow() && perception.activeThreats(player).isEmpty()) {
            if (step.equals(motor.lastBrokenBlock()) && motor.lastBrokenTick() >= tick - 1
                    && LedgeExit.valid(tread, step, player.getHealth(), this::checkedTread)) {
                ledgeCut = null;
                ledgeExit = step;
                ledgeLastPos = player.getPos();
                ledgeStuckTicks = 0;
                motor.moveToLanding(step);
                statusText = "stepping onto the exposed tread";
                return true;
            }
            if (step.equals(LedgeExit.stepCut(tread, exploreHeadingRad, player.getHealth(), this::checkedTread,
                    p -> p.equals(step) && canCutStep(player, p)))) {
                motor.mineBlock(step, false, false);
                statusText = "opening a step at the ledge";
                return true;
            }
        }
        blockedLedgeFloor = step;
        blockedLedgeUntil = tick + 100;
        ledgeCut = null;
        if (progressMonitor != null) progressMonitor.escapeRefused("side_step_unconfirmed");
        return false;
    }

    private BlockPos ledgeTread(ClientPlayerEntity player) {
        return LedgeExit.support(player.getBlockPos(), player.getBoundingBox(), this::checkedTread);
    }

    private boolean atLedge(ClientPlayerEntity player) {
        if (!player.isOnGround() || player.isTouchingWater() || route.isMidPillar() || route.isMidBridge()) return false;
        BlockPos feet = player.getBlockPos();
        if (LedgeExit.aboveLanding(feet, ledgeExit)) return true;
        if (route.hasPlan() || progressMonitor != null && progressMonitor.unresolvedEscape()) return false;
        BlockPos tread = ledgeTread(player);
        return tread != null && ledgePlan(player, tread, exploreHeadingRad, false).action() != LedgeAction.KEEP_ROUTE;
    }

    private LedgeExit.Cell ledgeCell(BlockPos pos) {
        LedgeExit.Cell cell = LedgeExit.cell(perception.getObserved(pos));
        if (cell == LedgeExit.Cell.OPEN && perception.isNearKnownLava(pos.getX(), pos.getY(), pos.getZ()))
            return LedgeExit.Cell.BLOCKED;
        return cell;
    }

    // Live checks can veto a witnessed step but never reveal a new one.
    private LedgeExit.Cell checkedTread(BlockPos pos) {
        LedgeExit.Cell seen = ledgeCell(pos);
        if (seen == LedgeExit.Cell.BLOCKED || seen != LedgeExit.cell(client.world.getBlockState(pos)))
            return LedgeExit.Cell.BLOCKED;
        return seen;
    }

    private boolean canCutLeaf(ClientPlayerEntity player, BlockPos leaf) {
        BlockState seen = perception.getObserved(leaf);
        return LedgeExit.dryLeaf(seen)
            && canMineNow(player) && safeMineSite(player, leaf) && !oreThreatened(player.getBlockPos(), leaf)
            && canAimAt(player, leaf) && client.world.getBlockState(leaf).equals(seen);
    }

    /** Commit to a sighted landing until touchdown. Never probe or cut through an unseen roof. */
    private boolean descendFromLedge(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        Vec3d pos = player.getPos();
        if (ledgeLastPos == null || Math.hypot(pos.x - ledgeLastPos.x, pos.z - ledgeLastPos.z) > 0.6
                || player.isOnGround() && pos.y < ledgeLastPos.y - 0.5) {
            ledgeLastPos = pos;
            ledgeStuckTicks = 0;
        } else {
            ledgeStuckTicks++;
        }
        BlockPos tread = ledgeTread(player);
        if (ledgeExit != null && (tread == null || !LedgeExit.aboveLanding(feet, ledgeExit) || ledgeStuckTicks >= 22)) {
            if (ledgeStuckTicks >= 22) {
                if (progressMonitor != null && progressMonitor.unresolvedEscape()) progressMonitor.escapeRefused("lower_step_unconfirmed");
                blockedLedgeFloor = ledgeExit.down();
                blockedLedgeUntil = lastTick + 100;
                ledgeStuckTicks = 0;
            }
            ledgeExit = null;
            ledgeRetryTick = lastTick + 12;
        }
        if (ledgeExit == null && lastTick >= ledgeRetryTick) {
            if (tread == null) return false;
            LedgePlan plan = ledgePlan(player, tread, exploreHeadingRad, false);
            if (plan.action() == LedgeAction.KEEP_ROUTE) return false;
            if (plan.action() == LedgeAction.CUT) return beginLedgeCut(player, plan.target(), lastTick);
            ledgeExit = plan.target();
            ledgeRetryTick = lastTick + 4;
        }
        if (ledgeExit != null) {
            if (!LedgeExit.valid(tread, ledgeExit, player.getHealth(), this::checkedTread)) {
                if (progressMonitor != null && progressMonitor.unresolvedEscape()) progressMonitor.escapeRefused("lower_step_unconfirmed");
                blockedLedgeFloor = ledgeExit.down();
                blockedLedgeUntil = lastTick + 100;
                ledgeExit = null;
                ledgeRetryTick = lastTick + 1;
                return true;
            }
            ledgeSearchTicks = 0;
            motor.moveToLanding(ledgeExit);
            return true;
        }
        if (ledgeStuckTicks >= 30) {
            exploreHeadingRad = pickBestDryHeading(player, world, exploreHeadingRad, true, true);
            ledgeStuckTicks = 0;
        }
        if (ledgeSearchTicks++ % 48 < 14) {
            float yaw = (float) Math.toDegrees(exploreHeadingRad) - 90
                + (ledgeSearchTicks / 48 % 3 - 1) * 65;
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
                if (broken || motor.breakingProgress(blocker) > 0.01f) {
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
        if (block == Blocks.CRAFTING_TABLE && placedTablePos != null
                && placedTablePos.getSquaredDistance(feet) < bestSq && world.getBlockState(placedTablePos).isOf(block)) {
            return placedTablePos;
        }
        for (BlockPos pos : set) {
            double dSq = pos.getSquaredDistance(feet);
            if (dSq < bestSq && !camp.reservesFurnace(pos) && world.getBlockState(pos).isOf(block)) {
                bestSq = dSq;
                best = pos;
            }
        }
        return best;
    }

    private BlockPos placeWorkstation(ClientPlayerEntity player, ClientWorld world, int slot, int tick, String label) {
        if (slot < 0) {
            finishActive("blocked", label + " is not available in the hotbar", tick);
            return null;
        }
        boolean keepExit = PassageLighting.optionalFurnace(active);
        if (!placement.begin(player.getBlockPos(), tick)) {
            if (!keepExit) foodRecovery.preparationFailed(tick);
            finishActive("blocked", "cannot place " + label + " from this stance; move to clear ground", tick);
            return null;
        }
        BlockPos spot = placement.target();
        if (spot != null && (!world.getBlockState(spot).isReplaceable()
                || !world.getFluidState(spot).isEmpty() || motor.findPlacementHit(spot) == null
                || keepExit && !leavesFurnaceExit(world, player.getBlockPos(), spot))) {
            placement.reject();
            spot = null;
        }
        if (spot == null) {
            spot = findPlacementSpotNearPlayer(player, world, placement, keepExit);
            if (spot == null) {
                if (keepExit) {
                    finishActive("blocked", "no safe furnace site for passage lighting", tick);
                    return null;
                }
                if (clearAlcoveForWorkstation(player, world)) statusText = "clearing space for " + label;
                else exploreForResources(player, world, tick, "finding space for " + label);
                return null;
            }
            if (tracer != null) tracer.event("placement_target", "item", label, "cell", spot.toShortString());
        }
        // Looking around can change which drops are visible and thus the scores.
        // Keep the chosen cell while turning instead of steering at a new winner each tick.
        placement.aim(spot);
        statusText = "placing " + label;
        Block expected = player.getInventory().getStack(slot).getItem() == Items.CRAFTING_TABLE
            ? Blocks.CRAFTING_TABLE : Blocks.FURNACE;
        if (!motor.placeBlockAt(spot, slot)) return null;
        if (!world.getBlockState(spot).isOf(expected)) {
            // Clicking an interactive support can open a screen without placing anything.
            placement.reject();
            return null;
        }
        placement.reset();
        return spot;
    }

    private BlockPos findPlacementSpotNearPlayer(ClientPlayerEntity player, ClientWorld world) {
        return findPlacementSpotNearPlayer(player, world, null, false);
    }

    private boolean leavesFurnaceExit(ClientWorld world, BlockPos feet, BlockPos site) {
        return WorkstationPlacement.leavesExit(feet, site, pos -> {
            var seen = perception.getObserved(pos);
            return seen != null && seen.equals(world.getBlockState(pos)) ? seen : null;
        });
    }

    private BlockPos findPlacementSpotNearPlayer(ClientPlayerEntity player, ClientWorld world,
                                                 WorkstationPlacement attempt, boolean keepExit) {
        BlockPos feet = player.getBlockPos();
        BlockPos bestSpot = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        int[] dyOrder = {0, -1, 1};
        for (int r = 1; r <= 2; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    for (int dy : dyOrder) {
                        BlockPos cand = feet.add(dx, dy, dz);
                        if (attempt != null && attempt.excluded(cand)) continue;
                        BlockState st = world.getBlockState(cand);
                        if (!st.isAir() && !st.isReplaceable()) continue;
                        if (!st.getFluidState().isEmpty()) continue;
                        boolean solidFloor = Perception.isSolidSupport(world.getBlockState(cand.down()));
                        if (!solidFloor && dy < 0) continue;
                        if (keepExit && !leavesFurnaceExit(world, feet, cand)) continue;
                        if (motor.findPlacementHit(cand) == null) continue;
                        if (keepExit && attempt == null) return cand; // Only checking room before the stop.
                        double score = scoreWorkstationPlacement(player, world, cand, solidFloor);
                        if (attempt != null && craftBatch.replacingBefore(queue.peekFirst())
                                && WorkstationPlacement.inDescent(feet, cand, route.stairHintDx(lastTick), route.stairHintDz(lastTick))) {
                            score -= 32;
                        }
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
            || it == Items.BLAZE_ROD || it == Items.ENDER_PEARL || it == Items.ENDER_EYE
            || it == Items.CRAFTING_TABLE || it == Items.FURNACE;
    }

    private boolean onRaisedLeaves(ClientPlayerEntity player, ItemEntity item) {
        return item.getY() - player.getY() > .5 && LedgeExit.dryLeaf(perception.getObserved(item.getBlockPos().down()));
    }

    private boolean canLowerDrop(ClientPlayerEntity player, ItemEntity item) {
        if (!canMineNow(player) || player.hasVehicle() || player.isUsingItem() || ledgeExit != null
                || client.currentScreen != null || !item.isAlive() || !item.isOnGround()
                || item.getVelocity().horizontalLengthSquared() > .0004
                || oreThreatened(player.getBlockPos(), item.getBlockPos())) return false;
        if (LeafPickup.touching(player.getBoundingBox(), item.getBoundingBox())) return true;
        BlockPos leaf = item.getBlockPos().down();
        return canCutLeaf(player, leaf) && LeafPickup.landing(player.getBlockPos(), player.getBoundingBox(),
            item.getBoundingBox(), leaf, item.isOnGround(), this::checkedTread) != null;
    }

    private boolean tickLeafPickup(ClientPlayerEntity player, ClientWorld world, ItemEntity candidate, int tick) {
        boolean raised = candidate != null && onRaisedLeaves(player, candidate);
        if (leafPickup == null) {
            if (!raised) return false;
            Item item = candidate.getStack().getItem();
            int before = GuiHands.countItem(player, item);
            leafPickup = new LeafPickup(candidate.getId(), item, candidate.getBlockPos().down(), before, tick);
            route.clear();
            pickupRouteId = -1;
            replanCooldown = 0;
        }
        LeafPickup pickup = leafPickup;
        BlockPos feet = player.getBlockPos();
        if (!canMineNow(player) || player.hasVehicle() || player.isUsingItem() || client.currentScreen != null
                || ledgeExit != null || feet.getSquaredDistance(pickup.leaf) > 49 || oreThreatened(feet, pickup.leaf)) {
            leafPickup = null;
            return raised;
        }
        boolean gone = world.getBlockState(pickup.leaf).isAir();
        ItemEntity visible = candidate != null && candidate.getId() == pickup.id ? candidate : null;
        if (gone && visible == null) {
            // An airborne item has no walkable floor yet. Never aim at another stack in its place.
            for (ItemEntity seen : perception.visibleDrops()) {
                if (seen.getId() == pickup.id && seen.isAlive() && seen.getStack().isOf(pickup.item)) {
                    visible = seen;
                    break;
                }
            }
        }
        BlockPos at = visible == null ? null : visible.getBlockPos();
        var action = pickup.next(tick, GuiHands.countItem(player, pickup.item), gone, at,
            visible != null && LeafPickup.touching(player.getBoundingBox(), visible.getBoundingBox()));
        switch (action) {
            case CUT -> {
                // Only the just-validated, still visible candidate may authorize a swing.
                if (!raised || !candidate.getStack().isOf(pickup.item)) {
                    leafPickup = null;
                    return raised;
                }
                motor.mineForHarvest(pickup.leaf);
                statusText = "clearing leaves under " + pickup.item.getName().getString();
            }
            case WALK -> {
                if (!visible.isOnGround()) {
                    statusText = "watching the drop land";
                    return true;
                }
                if (candidate != visible || !at.equals(pickup.leaf.withY(feet.getY()))
                        || !LedgeExit.levelPath(feet, at, this::checkedTread)) {
                    leafPickup = null;
                    return raised;
                }
                motor.moveToward(visible.getPos(), false, false, false, true);
                statusText = "collecting " + pickup.item.getName().getString();
            }
            case WAIT -> statusText = "checking pickup";
            case EXPIRED, RELEASE, COLLECTED -> {
                if (action == LeafPickup.Action.EXPIRED) ignoredDrops.add(pickup.id);
                if (tracer != null) tracer.event("pickup_claim", "item", Registries.ITEM.getId(pickup.item).getPath(),
                    "result", action.name(), "pos", pickup.leaf.toShortString());
                leafPickup = null;
                return raised;
            }
        }
        return true;
    }

    boolean releasedFastDrop(Item item, BlockPos at, int tick) {
        return releasedPickup != null && tick - releasedAt <= 100 && item == releasedPickup.output()
            && releasedPickup.site().getSquaredDistance(at) <= 9;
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
        Item match = requestedDrop(active);
        if (active != null && active.kind() == TaskKind.HUNT_ENTITY) {
            String species = FoodRecovery.target(active);
            match = FoodRecovery.hunt(active) ? huntMeat(species) : LootOrder.material(species);
        }
        for (ItemEntity item : perception.visibleDrops()) {
            if (!item.isAlive() || match != null && !item.getStack().isOf(match)
                    || loot != null && loot.owner == active && !loot.accepts(item.getStack().getItem(), lastTick)) continue;
            if (ignoredDrops.contains(item.getId())) continue;
            double dSq = item.squaredDistanceTo(player);
            if (dSq > rSq) continue;
            // A high drop needs a reachable support cut, never a route to the top of the leaves.
            double dy = item.getY() - player.getY();
            boolean raised = onRaisedLeaves(player, item);
            if (dy < -2.4 || dy > 1.5 && !raised) continue;
            BlockPos dropPos = item.getBlockPos();
            if (LootOrder.applies(active) && !safeQuarry(player, dropPos)) continue;
            Item it = item.getStack().getItem();
            if (releasedFastDrop(it, dropPos, lastTick) && !LootOrder.applies(active) && it != match) continue;
            boolean high = isHighValueDrop(it);
            boolean timber = woodTask() && item.getStack().isIn(ItemTags.LOGS);
            if (timber && (!TrunkAccess.atSite(dropPos, requestedGrove()) || !safeForFood(player, lastTick)
                    || !HarvestPickup.canCollectTimber(player.getHealth(), player.getHungerManager().getFoodLevel())
                    || player.isTouchingWater() || player.isUsingItem() || player.hurtTime > 0
                    || !safeQuarry(player, dropPos) || course.swimming()
                    || ledgeExit != null || motor.isMining() && leafPickup == null
                    || haveWood(player, GuiHands.countLogs(player)))) continue;
            if (gui.discarded.near(it, dropPos, player.age)) continue;
            boolean stoneDrop = it == Items.COBBLESTONE || it == Items.COBBLED_DEEPSLATE || it == Items.BLACKSTONE;
            if (stoneDrop && (quarry.missedNearby(dropPos, lastTick)
                    || MiningFace.acrossLavaCorner(player.getBlockPos(), dropPos, perception::getObserved))) continue;
            if ((stoneDrop || OreRecovery.isOreDrop(it))
                    && (oreThreatened(player.getBlockPos(), dropPos) || !safeOreStep(dropPos))) continue;
            boolean food = Motor.foodScore(item.getStack(), true) > 0;
            if (food && (behindRetreat(player.getBlockPos(), dropPos) || !safeForFood(player, lastTick))) continue;
            boolean low = high && PickupPassage.adjacent(player.getBlockPos(), dropPos);
            var refused = refusedPockets.get(item.getId());
            if (refused != null && refused.holds(player.getBlockPos(), lastTick)) continue;
            if (low && !pickupRim(player, dropPos)) continue;
            if (!low && dy < -1.4 && !PickupPassage.exit(perception, dropPos, p -> clearSheetStep(client.world, p))) continue;
            boolean floatingLog = timber && player.isOnGround() && item.isTouchingWater()
                && HarvestPickup.atWaterline(item.getBoundingBox(), player.getY());
            if (!raised && !low && !floatingLog && !dryPassage(dropPos)
                    || (food || low || it == Items.OBSIDIAN) && perception.isNearKnownLava(dropPos.getX(), dropPos.getY(), dropPos.getZ())) continue;
            boolean requested = timber || it == match || active != null && active.kind() == TaskKind.GATHER_BLOCK && active.target() != null
                && !isStoneRequest(active.target())
                && Registries.ITEM.getId(it).getPath().equals(VanillaRecipeCatalog.stripNamespace(active.target()));
            if ((raised || !requested) && InventoryTriage.isJunkItem(it)) continue;
            if (it == Items.COAL && dSq > 9 && !requested && GuiHands.countItem(player, Items.COAL) >= 8
                    && (active == null || active.kind() != TaskKind.MINE_ORE && active.kind() != TaskKind.COLLECT_DROPS)) continue;
            boolean meal = food && it != Items.ROTTEN_FLESH && (FoodRecovery.hunt(active)
                || active != null && active.kind() == TaskKind.GATHER_FOOD
                || FoodRecovery.needed(player.getHealth(), player.getHungerManager().getFoodLevel()));
            if (lockedFace && !high && !requested && !meal) continue;
            boolean supply = wantGravel && it == Items.GRAVEL
                || wantStone && (it == Items.COBBLESTONE || it == Items.COBBLED_DEEPSLATE || it == Items.BLACKSTONE);
            boolean valuable = high || requested || supply
                || item.getStack().isIn(ItemTags.LOGS)
                || (item.getStack().isIn(ItemTags.WOOL) || item.getStack().isIn(ItemTags.BEDS))
                    && !camp.canRest(player)
                || food;
            // Don't spend the last workspace on incidental wool or snacks.
            boolean incidental = !high && !requested && !supply && !meal && !item.getStack().isIn(ItemTags.LOGS);
            if (!valuable || !InventoryTriage.canAccept(player.getInventory(), item.getStack(), incidental)) continue;
            double score = dSq - (meal ? 150.0 : high ? 100.0 : timber ? 40.0 : 0.0) - (wantGravel && it == Items.FLINT ? 100.0 : 0.0)
                - (low ? 3.0 : 0);
            if (score < bestScore && (!raised || canLowerDrop(player, item))) {
                bestScore = score;
                best = item;
            }
        }
        return best;
    }

    private static boolean canPickUp(ClientPlayerEntity player, ItemStack drop) {
        return InventoryTriage.canAccept(player.getInventory(), drop, false);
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

    private StandingActions opportunities(StandingWork.Session session, ClientPlayerEntity player) {
        Item drop = switch (session.work.kind()) {
            case MINE_STONE -> Items.COBBLESTONE;
            case GATHER_FLINT -> Items.FLINT;
            case MINE_ORE -> gatheredOreDrop(session.work.target());
            case HUNT_ENTITY, COLLECT_DROPS -> loot != null && loot.owner == session.work ? loot.item() : null;
            default -> null;
        };
        return new StandingActions(standing, perception, pathfinder, player,
            p -> !reflexes.flood.near(p) && !behindRetreat(session.origin, p)
                && !portal.protects(p) && !camp.owns(p),
            e -> !ignoredDrops.contains(e.getId()) && canPickUp(player, e.getStack())
                && !gui.discarded.near(e.getStack().getItem(), e.getBlockPos(), player.age), drop);
    }

    private boolean freeForStanding(ClientPlayerEntity player, int tick) {
        return !changingPlan && !dispatchStopped && !diagnosticOrderOnly() && !perception.isDiagnosticRevealOres()
            && !encounters.bound() && !mustFinishAction(tick) && !motor.isMining()
            && !player.isTouchingWater() && !player.hasVehicle() && !player.isOnFire() && !player.isInLava()
            && !player.isUsingItem() && player.getHealth() >= 14 && player.getHungerManager().getFoodLevel() >= 10
            && !portal.isActive() && !camp.active() && !reflexes.inShelter() && !shoreExit.active()
            && inventorySettled() && client.currentScreen == null && perception.canSurvey(player)
            && safeForFood(player, tick);
    }

    private void traceStanding(StandingWork.Session session, int tick) {
        if (tracer == null) return;
        var state = session.snapshot(tick);
        state.addProperty("tick", tick);
        state.addProperty("monoNs", Long.toString(System.nanoTime()));
        if (session.current != null) state.addProperty("to", session.current.at().toShortString());
        tracer.event("intent", state);
    }

    // Only the active physical job can change methods. A new task has
    // priority over a recovery, as does a specific paid handoff.
    private boolean tryStanding(String outcome, String detail, int tick, boolean proactive) {
        if (active == null || !standing.armed(active) || effortTick != tick || active != physicalOrder()
                || StandingWork.hasIndependentWork(active, queue) || changingPlan || dispatchStopped
                || client == null || client.player == null || encounters.bound()
                || active.id().equals(openingSurvey) && (LocalObservation.FOOTING.equals(active.target())
                    || LocalObservation.EXITS.equals(active.target()))
                || !freeForStanding(client.player, tick) || !client.player.isOnGround()
                || satisfiedNow(active)) return false;
        var session = standing.begin(active, perception.walkingFeet(client.player), tick, outcome, detail);
        if (session == null) return false;
        if ("blind".equals(outcome) && caveJourney.surveying() && branches.rules().stream().noneMatch(
                rule -> rule.job().equals(active.id()) && rule.matches("blind")))
            session.lastView = caveJourney.lastView();
        if (proactive) {
            var methods = opportunities(session, client.player);
            if (!session.choose(methods, session.origin, tick)) {
                traceStanding(session, tick);
                standing.declinePreview(session);
                return false;
            }
            // tickStanding owns the first route dispatch and view debit.
            session.prepared = true;
        }
        // Never allow an unsuccessful alternative to clear the original
        // physical receipt or manufacture a stock delta.
        route.clear();
        tickStanding(client.player, tick);
        return true;
    }

    private void tickStanding(ClientPlayerEntity player, int tick) {
        var session = standing.current(active);
        dispatchReason = "standing";
        if (session == null) return;
        var feet = perception.walkingFeet(player);
        if (satisfiedNow(active)) {
            finishActive("completed", "confirmed original target after an alternate approach", tick);
            return;
        }
        if (loot != null && loot.owner == active && inventorySettled()
                && settleLoot(active, item -> GuiHands.countItem(player, item), tick)) return;
        if (!player.isOnGround() && session.current != null && route.hasPlan()
                && route.currentPlan() == session.current.path() && !player.hasVehicle() && !player.isTouchingWater()) {
            route.tick(tick, false);
            return;
        }
        if (StandingWork.hasIndependentWork(active, queue) || !player.isOnGround() || !freeForStanding(player, tick)) {
            session.exhaust("handoff or unsafe stance");
        } else {
            var options = opportunities(session, player);
            // A rejected method releases the hands immediately. Try a
            // different physical option in this same tick if one exists.
            for (int i = 0; i < 3; i++) {
                var old = session.current;
                if (old != null && old.view() != null && standing.views.gained(old.view(), perception, session.issued + 1)) {
                    route.clear();
                    session.reject("view confirmed");
                    traceStanding(session, tick);
                    // An observed passage can now be searched under the
                    // original walk-only grant. Never renew a paid probe.
                    if (active.kind() == TaskKind.SEARCH_ROOMS && active.target().equals("portal_room")) {
                        standing.resume();
                        return;
                    }
                }
                if (!session.choose(options, feet, tick)) break;
                var next = session.current;
                if (next != old || session.prepared) {
                    session.prepared = false;
                    if (next.view() != null) standing.views.start(next.view());
                    route.setPlan(next.path());
                    traceStanding(session, tick);
                }
                if (next.at().equals(feet)) {
                    if (session.arrived < 0) session.arrived = tick;
                    if (next.method() == StandingWork.Method.RETURN_TO_VIEW) {
                        session.exhaust("returned to the last observed opening");
                        break;
                    }
                    if (next.source() != null && tick - session.arrived < 16) {
                        session.phase = StandingWork.Phase.OBSERVING;
                        statusText = "checking an alternate source of " + active.target();
                        if (perception.witnessedSince(next.source(), session.arrived)) {
                            session.reason = "source confirmed";
                            traceStanding(session, tick);
                            route.clear();
                            standing.resume();
                            return;
                        }
                        var point = Vec3d.ofCenter(next.source());
                        motor.lookAtPoint(point, Motor.LookMode.SCAN);
                        perception.inspectChannelPoint(point);
                        return;
                    }
                    if (next.view() != null && tick - session.arrived < 16) {
                        session.phase = StandingWork.Phase.OBSERVING;
                        statusText = "checking past the obstruction";
                        var focus = Vec3d.ofCenter(next.view().focus());
                        motor.lookAtPoint(focus, Motor.LookMode.SCAN);
                        perception.inspectChannelPoint(focus);
                        return;
                    }
                    if (next.entity() >= 0 && tick - session.arrived < 8) {
                        statusText = "closing the last step to a witnessed drop";
                        motor.moveToward(Vec3d.ofBottomCenter(feet), false, false, false, false);
                        return;
                    }
                    session.reject("no change at destination");
                } else if (session.stalled(tick, player.getPos(), player.isOnGround())
                        || route.currentPlan() != next.path()) {
                    session.reject("lost approach");
                } else {
                    statusText = switch (next.method()) {
                        case INSPECT -> "walking to check the other side of a corner";
                        case REACH -> "trying another supported approach to the waypoint";
                        case RETURN_TO_VIEW -> "returning to open ground after an unproductive probe";
                        case APPROACH_SOURCE -> "approaching an exposed source of " + active.target();
                        case RECOVER_DROP -> "recovering requested material";
                    };
                    var result = route.tick(tick, false);
                    if (result == RouteExecutor.Status.RUNNING) return;
                    session.reject("route " + result.name());
                }
                route.clear();
                traceStanding(session, tick);
            }
        }
        if (session.phase != StandingWork.Phase.EXHAUSTED) session.exhaust("no remaining route");
        traceStanding(session, tick);
        route.clear();
        finishActive(session.original.outcome(), session.original.detail() + ", recovery: " + session.reason, tick);
    }

    private void finishActive(String outcome, String detail, int tick) {
        if (tryStanding(outcome, detail, tick, false)) return;
        if (active != null && !queue.contains(active)) standing.finish(active);
        boolean retiring = changingPlan;
        placementClearance.clear();
        if (active != null && active.kind() == TaskKind.BUILD_SHELTER) reflexes.cancelShelterRequest();
        if (chestVisit != null) {
            gui.releaseLoot(chestVisit);
            chestVisit = null;
        }
        chestApproach.clear();
        if (obsidianCut.block() != null) {
            int have = client.player == null ? 0 : GuiHands.countItem(client.player, obsidianCut.item());
            obsidianCut.endTask(have, tick);
        }
        if (active != null && active.kind() == TaskKind.GATHER_FOOD) detail = foodRecovery.report(active, detail);
        if (barter != null) {
            detail = barter.report(detail);
            barter = null;
        }
        if (trade != null) {
            detail = trade.report(detail);
            trade = null;
        }
        if (loot != null && active == loot.owner && !queue.contains(active)) loot = null;
        pendingDropSlots = null;
        pendingPocket = null;
        treeApproach.clear();
        passage.clear();
        passagePlan = null;
        flintClaim = null;
        placedGravelPos = null;
        changingPlan = false;
        if (portal != null && active != null && active.kind() == TaskKind.CAST_PORTAL) {
            if (portal.isActive()) portal.clearActive();
            if (queue.stream().noneMatch(task -> task == active)) portal.releaseOrder(active);
        }
        if (active != null) {
            boolean observing = FieldWork.observation(active);
            if (observing && "surface".equals(active.target()) && client != null && client.player != null)
                observation.endScout(client.player.getBlockPos());
            var lastLeg = EyeSearch.searching(active) ? eyes.leg() : null;
            if (active.kind() == TaskKind.EYE) {
                detail = eyes.report(detail);
                overlandWaypoint = false;
                eyes.finish(active, queue.contains(active));
            }
            if (active.kind() == TaskKind.SEARCH_ROOMS) detail = rooms.finish(active, detail);
            if (openingWalkOnly && active.id().equals(openingFollowup))
                detail = "roof unconfirmed, passages only, " + detail;
            if (active.kind() == TaskKind.ENGAGE) ranged.reset();
            var watched = branches.watchedTail(queue);
            var physical = orders.finish(active, queue, outcome, detail, tick, this::satisfiedNow, this::recordReceipt);
            if (TaskPolicy.lavaSurvey(active)) {
                if (physical != null && "interrupted".equals(physical.outcome())) survey.suspendForDetour();
                else survey.pause();
            }
            seeks.finish(active, physical, travelProgress, activeTicks);
            if (physical != null) {
                outcome = physical.outcome();
                // Publish the end of an unused permission in the same snapshot
                // as its journey. A queued resumption or a bound claim still
                // owns the ordinary encounter settlement path.
                if (encounters.follows(active) && !encounters.bound()
                        && !"interrupted".equals(outcome) && queue.stream().noneMatch(encounters::follows)) {
                    encounters.stop("parent journey ended", tick);
                    encounterReceipt(tick);
                }
                if (!retiring) fast.remember(active, physical, lastLeg);
                if (!retiring) branches.finish(active, physical, queue, watched);
                if (branches.ready()) orders.forgetPartial();
                // The ledger distinguishes a terminal miss from an interrupted
                // repair. Snapshot the failed approach before endMiningTask.
                fieldWork.finish(active, outcome, this::refusedOre);
            }
            fieldWork.reconcile(orders);
            if (!observing && tracer != null) {
                var result = new com.google.gson.JsonObject();
                result.addProperty("id", active.id());
                result.addProperty("source", active.source());
                result.addProperty("kind", active.kind().name().toLowerCase(java.util.Locale.ROOT));
                result.addProperty("target", active.target());
                result.addProperty("outcome", outcome);
                if (physical != null && !physical.reasonCode().isEmpty()) result.addProperty("reasonCode", physical.reasonCode());
                result.addProperty("detail", detail);
                tracer.event("task_finish", result);
            }
            if (!observing && !"completed".equals(outcome) && !"replaced".equals(outcome)
                    && !"interrupted".equals(outcome) && "local".equals(active.source())) {
                localTaskFailureCooldownUntil.put(
                    localCooldownKey(active.kind(), active.target()),
                    tick + LOCAL_TASK_FAILURE_COOLDOWN_TICKS);
            }
            if (active.kind() == TaskKind.CRAFT && "stone_pickaxe".equals(active.target())
                    && ("failed".equals(outcome) || "blocked".equals(outcome)) && client.player != null
                    && InventoryTriage.freeSlots(client.player) < InventoryTriage.WORKSPACE_SLOTS) {
                pickWorkspace.failed(InventoryTriage.freeSlots(client.player));
            }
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

    /** Frontier approaches may open a short passage, but don't tunnel blindly toward air. */
    private RouteExecutor.Status navigateWalkFirstInOpenCave(ClientPlayerEntity player, Pathfinder.Goal goal, int currentTick) {
        return navigateToward(player, goal, Pathfinder.Options.travel(scaffoldCount(player), player.getHealth() > 10f), currentTick);
    }

    /** Pure helper: prevent 1-tick headingBad ping-pong in tight terrain while reacting immediately to wide water. */
    static boolean shouldFlipForHeadingBad(int currentTick, int lastFlipTick, boolean wideWaterAhead) {
        if (wideWaterAhead) return true;
        return currentTick - lastFlipTick >= 12;
    }

    private boolean tickAutoTriage(ClientPlayerEntity player, int tick, boolean handlingItem) {
        Task work = active != null ? active : queue.peekFirst();
        if (handlingItem && (work == null || work.kind() != TaskKind.COLLECT_DROPS)
                || work != null && switch (work.kind()) {
                    case CLEAR_INVENTORY, CAST_PORTAL, DESCEND_DROP, BUILD_SHELTER, SLEEP, RECOVER_ITEMS -> true;
                    default -> false;
                }
                || autoTorchSessionActive || smeltLoaded || smeltCollecting || packing != null
                || route.isMidPillar() || portal.isActive() || descent.isActivelyDescending()
                || motor.isMining() || gui.state() != GuiHands.State.IDLE || !canTurnToDiscard(player)
                || tick < nextTrimCheck || tick - lastAutoTriageTick < 80 || !InventoryTriage.isCluttered(player)
                || gui.discarded.recentlyCleared(player.age) && InventoryTriage.freeSlots(player) > 1) return false;
        // A refused optional trim must not delay a real workspace request.
        nextTrimCheck = tick + 80;
        return startWorkspaceClear(player, tick, true);
    }

    private boolean startWorkspaceClear(ClientPlayerEntity player, int tick) {
        return startWorkspaceClear(player, tick, false);
    }

    private boolean startWorkspaceClear(ClientPlayerEntity player, int tick, boolean opportunistic) {
        if (pendingDropSlots != null || tick - lastAutoTriageTick < 40 || !canTurnToDiscard(player)) return false;
        var drops = InventoryTriage.chooseSlotsToDiscard(player, protectedStock(), InventoryTriage.TARGET_SLOTS, gui.discarded);
        if (opportunistic) drops = gui.discarded.automatic(player.getInventory(), drops, InventoryTriage.freeSlots(player));
        boolean turning = startTurnAwayDrop(player, drops, opportunistic);
        if (!opportunistic || turning) lastAutoTriageTick = tick;
        if (!turning) return false;
        statusText = "making room for supplies and crafting";
        return true;
    }

    private boolean clearThrowHead(BlockPos pos) {
        BlockPos feet = client.player.getBlockPos();
        if (pos.getX() == feet.getX() && pos.getZ() == feet.getZ() && pos.getY() == feet.getY() + 1) return true;
        BlockState head = perception.getObserved(pos);
        return Perception.isPassable(head) && head.getFluidState().isEmpty();
    }

    private float travelYawForDrop(ClientPlayerEntity player, boolean requireCourse) {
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
        return requireCourse ? Float.NaN : player.getYaw();
    }

    private boolean canTurnToDiscard(ClientPlayerEntity player) {
        return player.isOnGround() && safeToDiscard(player);
    }

    private boolean safeToDiscard(ClientPlayerEntity player) {
        return !player.isTouchingWater() && !player.hasVehicle()
            && client.currentScreen == null && !gui.isBusy() && perception.visibleHostiles().isEmpty()
            && !player.isUsingItem() && !player.isInLava() && !player.isOnFire() && player.hurtTime == 0;
    }

    private boolean startTurnAwayDrop(ClientPlayerEntity player, List<Integer> drops) {
        return startTurnAwayDrop(player, drops, false);
    }

    private Pathfinder.Plan discardRoute() {
        return route.hasPlan() ? route.currentPlan() : null;
    }

    private boolean startTurnAwayDrop(ClientPlayerEntity player, List<Integer> drops, boolean opportunistic) {
        if (drops.isEmpty() || !canTurnToDiscard(player)) return false;
        // Preserve the actual course before coasting stops. Pick a lane only
        // after settling; walking even half a block can invalidate a narrow throw.
        int free = InventoryTriage.freeSlots(player);
        pendingBulkTrim = opportunistic && InventoryTriage.bulkOnly(free, drops.size());
        pendingTravelYaw = travelYawForDrop(player, pendingBulkTrim);
        if (opportunistic && !InventoryTriage.canTrim(free, drops.size(), player.getPos(),
                pendingTravelYaw, this::clearThrowHead, discardRoute())) return false;
        pendingDropSlots = new ArrayList<>(drops.size());
        for (int index : drops) {
            pendingDropSlots.add(new InventoryTriage.Discard(index, player.getInventory().getStack(index).copy()));
        }
        pendingDropAimYaw = Float.NaN;
        pendingPocket = null;
        pocketSide = pocketInspectTicks = pendingDropAimTicks = 0;
        return true;
    }

    private boolean tickPendingDrop(ClientPlayerEntity player, int tick) {
        if (pendingDropSlots == null) return false;
        if (packing != null && !packing.needsRoom(player.getInventory())) {
            pendingDropSlots = null;
            pendingPocket = null;
            return false;
        }
        if (safeToDiscard(player) && ++pendingDropAimTicks <= 120) {
            if (!player.isOnGround() || player.getVelocity().horizontalLengthSquared() > 0.0004 || player.isSneaking()) {
                statusText = "steadying before discarding clutter";
                if (pendingDropAimTicks <= 12) return true;
            } else if (prepareThrow(player)) {
                if (!Float.isNaN(pendingDropAimYaw)) {
                    motor.lookAtAngles(pendingDropAimYaw, -7f, Motor.LookMode.FINE);
                    statusText = "turning away to discard clutter";
                    if (Math.abs(net.minecraft.util.math.MathHelper.wrapDegrees(pendingDropAimYaw - player.getYaw())) <= 2
                            && Math.abs(player.getPitch() + 7f) <= 3
                            && clearDropLane(player.getPos(), player.getYaw())) {
                        var job = packing;
                        gui.startDropSlots(pendingDropSlots, () -> {
                            var stock = protectedStock();
                            if (job != null && (packing != job || !job.needsRoom(player.getInventory()))) stock.keepAll();
                            return stock;
                        });
                        pendingDropSlots = null;
                        lastAutoTriageTick = tick;
                        gui.tick();
                    }
                }
                return true;
            }
        }
        pendingDropSlots = null;
        lastAutoTriageTick = tick;
        if (clearedThisTask && active != null && active.kind() == TaskKind.CLEAR_INVENTORY) {
            finishActive("partial", "could not secure a dry discard lane", tick);
            return true;
        }
        return false;
    }

    private boolean clearDropLane(Vec3d feet, float yaw) {
        return InventoryTriage.clearThrowLane(feet, yaw, this::clearThrowHead)
            && (!pendingBulkTrim || InventoryTriage.awayFromPath(feet, yaw, discardRoute()));
    }

    /** Prefer a clear lane. In a one-wide staircase inspect a side wall and,
     * only on actual sight and contact, hollow a short shelf above the tread. */
    private boolean prepareThrow(ClientPlayerEntity player) {
        Vec3d feet = player.getPos();
        if (!Float.isNaN(pendingDropAimYaw)) {
            if (clearDropLane(feet, pendingDropAimYaw)) return true;
            pendingDropAimYaw = Float.NaN;
        }
        if (pendingBulkTrim) {
            pendingDropAimYaw = InventoryTriage.sideYaw(feet, pendingTravelYaw, this::clearThrowHead, discardRoute());
            return !Float.isNaN(pendingDropAimYaw);
        }
        if (pendingPocket == null) {
            pendingDropAimYaw = InventoryTriage.throwYaw(feet, pendingTravelYaw, this::clearThrowHead);
            if (!Float.isNaN(pendingDropAimYaw)) return true;
            if (pocketSide >= 2 || !clearedThisTask && InventoryTriage.freeSlots(player) > InventoryTriage.WORKSPACE_SLOTS)
                return false;
            pendingPocket = new InventoryTriage.Pocket(feet, pendingTravelYaw, pocketSide++);
            pocketInspectTicks = 0;
        }
        perception.inspectChannelPoint(Vec3d.ofCenter(pendingPocket.second()));
        BlockPos cut = pendingPocket.obstruction(this::clearThrowHead);
        if (cut == null) {
            if (InventoryTriage.clearThrowLane(feet, pendingPocket.yaw(), this::clearThrowHead)) {
                pendingDropAimYaw = pendingPocket.yaw();
            }
            pendingPocket = null;
            return true;
        }
        BlockState seen = perception.getObserved(cut);
        if (seen == null) {
            motor.lookAtPoint(Vec3d.ofCenter(cut), Motor.LookMode.NORMAL);
            statusText = "checking a side pocket for clutter";
            if (++pocketInspectTicks > 18) pendingPocket = null;
            return true;
        }
        if (disposableWall(seen) && isSafePassageBlocker(player, client.world, cut)
                && hasPocketTool(player, seen)) {
            motor.mineBlock(cut, false, false);
            statusText = "cutting a side pocket for clutter";
            return true;
        }
        pendingPocket = null;
        return true;
    }

    static boolean disposableWall(BlockState seen) {
        return seen.isOf(Blocks.STONE) || seen.isOf(Blocks.DEEPSLATE) || seen.isOf(Blocks.TUFF)
            || seen.isOf(Blocks.ANDESITE) || seen.isOf(Blocks.GRANITE) || seen.isOf(Blocks.DIORITE)
            || seen.isOf(Blocks.DIRT) || seen.isOf(Blocks.NETHERRACK);
    }

    private static boolean hasPocketTool(ClientPlayerEntity player, BlockState seen) {
        if (!seen.isToolRequired()) return true;
        for (int i = 0; i < 9; i++) {
            ItemStack tool = player.getInventory().getStack(i);
            if (tool.isSuitableFor(seen) && tool.getMaxDamage() - tool.getDamage() > 2) return true;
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

    static boolean matchesOreBlock(BlockState st, Perception.OreKind kind) {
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
        for (Item item : RawFood.MEATS) if (GuiHands.furnaceStock(p.getInventory(), item) > 0) return item;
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

    static Item cookedOf(Item raw) {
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
