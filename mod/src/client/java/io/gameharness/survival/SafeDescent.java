package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.attribute.EntityAttributes;
import net.minecraft.entity.vehicle.AbstractBoatEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.BoatItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/**
 * Perception-honest multi-method safe high-drop & giant-cave descent engine.
 *
 * All drop assessments use ONLY observed geometry from Perception.getObserved(...)
 * and observed entities — never peeking into unseen loaded world chunks.
 *
 * Supported descent methods:
 *  1. WATER_CLUTCH : intentional & reactive MLG water-bucket fall clutch + water reclaim
 *  2. WATER_POUR   : pour at the lip, recover the source, ride the receding stream to the floor
 *  3. BOAT_DROP    : place & mount wooden boat, steer off ledge (0 fall dmg), dismount & recover boat
 *  4. CLIFF_STAIR  : hug solid cliff wall & carve covered walkable switchback staircase downward
 *  5. EDGE_BLOCKS  : sneak edge block-placement (shelf bridging & wall-side step-down shelves)
 *  6. AVOID        : refuse unsafe/lava drops, step back safely, curb/reroute away from hazard
 */
final class SafeDescent {
    enum Method {
        AUTO, WATER_POUR, WATER_CLUTCH, BOAT_DROP, CLIFF_STAIR, EDGE_BLOCKS, AVOID;

        static Method parse(String raw) {
            if (raw == null || raw.isBlank()) return AUTO;
            String clean = raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
            return switch (clean) {
                case "water_pour", "waterfall" -> WATER_POUR;
                case "water_clutch", "mlg", "mlg_water" -> WATER_CLUTCH;
                case "boat_drop", "boat" -> BOAT_DROP;
                case "cliff_stair", "cliff_staircase", "stair", "staircase" -> CLIFF_STAIR;
                case "edge_blocks", "edge_step", "bridge", "shelf" -> EDGE_BLOCKS;
                case "avoid", "refuse" -> AVOID;
                default -> AUTO;
            };
        }

        String wireName() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    enum LandingSurface {
        DRY_SOLID, WATER, LAVA, HAZARD, UNSEEN;

        String wireName() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    enum RunStatus {
        RUNNING, COMPLETED, REFUSED, FAILED
    }

    /** Pure input snapshot for unit-testable descent method selection & hazard refusal. */
    record AssessmentInput(
        int dropDepth,
        boolean floorObserved,
        boolean landingLava,
        boolean landingHazard,
        boolean landingWater,
        boolean landingSolidDry,
        int landingHostiles,
        boolean hasCliffWall,
        boolean hasSteppedShelf,
        boolean hasWaterBucket,
        boolean hasBoat,
        boolean canCraftBoat,
        boolean hasPickaxe,
        int scaffoldBlocks,
        float health,
        boolean wantDescend,
        int waterBucketCount
    ) {
        AssessmentInput(
            int dropDepth, boolean floorObserved, boolean landingLava, boolean landingHazard,
            boolean landingWater, boolean landingSolidDry, int landingHostiles,
            boolean hasCliffWall, boolean hasSteppedShelf,
            boolean hasWaterBucket, boolean hasBoat, boolean canCraftBoat, boolean hasPickaxe,
            int scaffoldBlocks, float health, boolean wantDescend
        ) {
            this(dropDepth, floorObserved, landingLava, landingHazard, landingWater, landingSolidDry,
                landingHostiles, hasCliffWall, hasSteppedShelf, hasWaterBucket, hasBoat, canCraftBoat,
                hasPickaxe, scaffoldBlocks, health, wantDescend, hasWaterBucket ? 1 : 0);
        }

        boolean usableWater() {
            return hasWaterBucket && waterBucketCount > 0;
        }

        boolean hasSpareWaterBucket() {
            return usableWater() && waterBucketCount >= 2;
        }
    }

    /** Pure decision result from evaluateBestMethod. */
    record Decision(
        Method method,
        boolean shouldDescend,
        String refusedReason,
        String rationale
    ) {}

    /** Observed overlook geometry near the player (derived strictly from Perception). */
    record Overlook(
        BlockPos takeoffPos,      // walkable feet cell at edge
        Direction dropDir,        // direction from takeoffPos into the drop column
        BlockPos dropCol,         // air cell directly off the lip (takeoffPos.offset(dropDir))
        int landingY,             // feet Y of observed floor (or Integer.MIN_VALUE if unseen)
        int dropDepth,            // takeoffPos.getY() - landingY (or estimated depth if unseen)
        boolean floorObserved,
        LandingSurface landingSurface,
        boolean landingLava,
        boolean landingHazard,
        int landingHostiles,
        Direction cliffWallDir,   // adjacent solid cliff wall suitable for stair carving (nullable)
        BlockPos steppedShelf,    // lower reachable dry shelf across/below gap (nullable)
        boolean hasSteppedShelf
    ) {}

    private enum Phase {
        IDLE,
        PEEKING, SHORT_DROP,
        // Water clutch
        CLUTCH_PREP, CLUTCH_JUMP, CLUTCH_FALL, CLUTCH_RECLAIM,
        // Water pour
        POUR_APPROACH, POUR_PLACE, POUR_WAIT_STREAM, POUR_RECLAIM, POUR_RIDE, POUR_EXIT,
        // Boat drop
        BOAT_PREP, BOAT_PLACE, BOAT_MOUNT, BOAT_STEER_OFF, BOAT_FALL, BOAT_DISMOUNT, BOAT_BREAK, BOAT_COLLECT,
        // Cliff staircase
        STAIR_CARVE,
        // Edge blocks
        EDGE_PLACE_STEP,
        // Avoid / refusal
        AVOID_RETREAT
    }

    private final MinecraftClient client;
    private final Motor motor;
    private final Perception perception;
    private final GuiHands gui;

    // Strategist preference (AUTO unless model/task overrides)
    private Method preferredMethod = Method.AUTO;

    // Latest overlook assessment (refreshed periodically for strategist & telemetry)
    private Overlook lastOverlook;
    private Decision lastDecision = new Decision(Method.AVOID, false, "", "no drop nearby");

    // Active descent execution state
    private Phase phase = Phase.IDLE;
    private ShortDrop shortDrop;
    private BlockPos inspectedLedge;
    private final java.util.Set<BlockPos> rejectedLandings = new java.util.HashSet<>();
    private Method activeMethod = Method.AUTO;
    private Method requestedMethod = Method.AUTO;
    private Overlook activeOverlook;
    private int targetFloorY = Integer.MIN_VALUE;
    private int startY;
    private int phaseTicks;
    private int totalTicks;
    private final Progress progress = new Progress();
    private int peekTicks;
    private int peekBrinkTicks;
    private String statusText = "";

    // A placed bucket is recovered from its exact source, using the slot emptied by the pour.
    private WaterPickup pickup;
    private int clutchSettleTicks;
    private boolean reactiveClutchActive;

    // Water pour state
    private boolean rodeStream;
    private boolean waterLanding;

    // Boat drop state
    private int placedBoatEntityId = -1;
    private int boatLandedTicks;
    private int boatBreakHits;
    private int boatHitCooldown;
    private Vec3d boatContact;
    private Item boatItem;
    private int boatsBefore;
    private boolean abortBoat;

    // Cliff stair state
    private Direction stairHeading;
    private BlockPos stairNextStep;
    private boolean triedStairTool;
    private int stairStepTicks;
    private int stairStepsCarved;
    private final java.util.Set<BlockPos> blockedStairs = new java.util.HashSet<>();
    private int stairBestY, stairLevelTicks;

    // Edge blocks state
    private Direction edgeDir;
    private BlockPos edgeTargetBlock;
    private int edgeBlocksPlaced;
    private int edgeStepTicks;
    private int edgeDescendDepth;
    private final java.util.Set<BlockPos> failedEdgeTargets = new java.util.HashSet<>();

    // Telemetry & verification receipts
    private String lastExecutedMethod = "none";
    private String refusedHazard = "";
    private boolean descentCompletedEver;
    private boolean waterClutchLandedEver;
    private boolean waterReclaimedEver;
    private boolean boatDroppedEver;
    private boolean boatReclaimedEver;

    // Damage & altitude tracking
    private float lastTrackedHealth = Float.NaN;
    private boolean wasAirborneHigh;
    private float peakFallDistance;
    private int recentLandingTicks;
    private float fallDamageTaken;
    private float totalDamageTaken;
    private double minY = Double.POSITIVE_INFINITY;
    private double maxY = Double.NEGATIVE_INFINITY;

    SafeDescent(MinecraftClient client, Motor motor, Perception perception, GuiHands gui) {
        this.client = client;
        this.motor = motor;
        this.perception = perception;
        this.gui = gui;
    }

    // ===================== PURE DECISION ENGINE (UNIT-TESTABLE!) =====================

    /**
     * Evaluates observed drop conditions, hazards, and player inventory to choose
     * the safest, most human-like descent method — or refuse lethal drops.
     * Safety invariants (lava refusal, unseen-floor jump refusal, low-HP swarm refusal)
     * CANNOT be overridden even if a caller requests water_clutch or boat_drop.
     */
    static Decision evaluateBestMethod(AssessmentInput in, Method preferredOverride) {
        Method pref = preferredOverride == null ? Method.AUTO : preferredOverride;

        // 0. Trivial drop (<= 3 blocks) onto observed safe ground needs no high-drop maneuver
        if (in.dropDepth() <= 3 && in.floorObserved() && !in.landingLava() && !in.landingHazard()) {
            return new Decision(Method.AVOID, false, "", "drop <= 3 blocks (ordinary walk/drop)");
        }

        // 1. HARD SAFETY INVARIANT: Never jump/clutch/boat directly into observed LAVA!
        if (in.landingLava()) {
            if (pref == Method.CLIFF_STAIR && in.hasCliffWall() && in.hasPickaxe()) {
                return new Decision(Method.CLIFF_STAIR, true, "lava_landing",
                    "refused direct jump into lava; carving sheltered cliff staircase away from lava");
            }
            return new Decision(Method.AVOID, false, "lava_landing",
                "refused direct drop into observed lava floor");
        }

        // 2. HARD SAFETY INVARIANT: Never jump/clutch/boat onto fire/magma/hazard
        if (in.landingHazard()) {
            if (in.hasCliffWall() && in.hasPickaxe()) {
                return new Decision(Method.CLIFF_STAIR, true, "hazard_landing",
                    "avoiding landing hazard via cliff-side staircase");
            }
            return new Decision(Method.AVOID, false, "hazard_landing",
                "refused drop onto observed hazard");
        }

        // 3. Explicit AVOID always honored
        if (pref == Method.AVOID || !in.wantDescend()) {
            return new Decision(Method.AVOID, false, pref == Method.AVOID ? "policy_avoid" : "",
                "avoiding drop per strategy");
        }

        // 4. Low HP + visible hostile swarm at landing -> refuse open drop!
        if (in.landingHostiles() >= 2 && in.health() < 12.0f) {
            if (in.hasCliffWall() && in.hasPickaxe() && pref != Method.WATER_CLUTCH && pref != Method.BOAT_DROP) {
                return new Decision(Method.CLIFF_STAIR, true, "hostile_swarm_low_hp",
                    "low HP over hostile swarm; preferring sheltered cliff staircase");
            }
            return new Decision(Method.AVOID, false, "hostile_swarm_low_hp",
                "refused open drop into hostile swarm at low HP");
        }

        // 5. Unobserved / occluded floor -> NEVER blindly leap with water_clutch or boat_drop!
        //    Also NEVER auto-strand our sole water bucket on a high cliff via WATER_POUR unless carrying >= 2 buckets
        //    or explicitly requested by the strategist!
        if (!in.floorObserved()) {
            if (pref == Method.WATER_POUR && in.usableWater()) {
                return new Decision(Method.WATER_POUR, true, "",
                    "floor unseen; pouring waterfall per explicit strategy");
            }
            if (pref == Method.AUTO && in.hasSpareWaterBucket()) {
                return new Decision(Method.WATER_POUR, true, "",
                    "floor unseen; pouring waterfall using spare water bucket");
            }
            if ((pref == Method.CLIFF_STAIR || pref == Method.AUTO) && in.hasCliffWall() && in.hasPickaxe()) {
                return new Decision(Method.CLIFF_STAIR, true, "",
                    "floor unseen; carving covered cliff-side staircase");
            }
            if ((pref == Method.EDGE_BLOCKS || pref == Method.AUTO) && in.scaffoldBlocks() >= 6) {
                return new Decision(Method.EDGE_BLOCKS, true, "",
                    "floor unseen; stepping down carefully with edge blocks");
            }
            return new Decision(Method.AVOID, false, "unseen_floor",
                "refused blind jump into unobserved cavern floor");
        }

        // 6. Honor explicit safe strategist/task overrides when required gear is carried!
        if (pref != Method.AUTO) {
            switch (pref) {
                case WATER_CLUTCH -> {
                    if (in.usableWater() && (in.landingSolidDry() || in.landingWater())) {
                        return new Decision(Method.WATER_CLUTCH, true, "", "water-bucket MLG fall clutch selected");
                    }
                }
                case WATER_POUR -> {
                    if (in.usableWater()) {
                        return new Decision(Method.WATER_POUR, true, "", "water-pour waterfall descent selected");
                    }
                }
                case BOAT_DROP -> {
                    if (in.hasBoat() && (in.landingSolidDry() || in.landingWater())) {
                        return new Decision(Method.BOAT_DROP, true, "", "boat drop descent selected");
                    }
                }
                case CLIFF_STAIR -> {
                    if (in.hasPickaxe()) {
                        return new Decision(Method.CLIFF_STAIR, true, "", "cliff-side covered staircase selected");
                    }
                }
                case EDGE_BLOCKS -> {
                    if (in.scaffoldBlocks() >= 2) {
                        return new Decision(Method.EDGE_BLOCKS, true, "", "edge block-placement descent selected");
                    }
                }
                default -> {}
            }
            // If requested method lacked gear, fall through to best available safe alternative!
        }

        // 7. AUTO selection: pick best human-like safe descent method for terrain + gear!
        if (in.usableWater()) {
            // Very clear dry landing + healthy + no hostiles + drop >= 8..36 -> crisp MLG clutch (immediately reclaims water at bottom!)
            if (in.landingSolidDry() && in.landingHostiles() == 0 && in.health() >= 14.0f
                    && in.dropDepth() >= 8 && in.dropDepth() <= 36 && !in.hasSteppedShelf()) {
                return new Decision(Method.WATER_CLUTCH, true, "",
                    "clear observed dry floor with water bucket -> MLG water clutch");
            }
            // Keep a reserve for AUTO: even a careful source recovery can be interrupted.
            if (in.hasSpareWaterBucket()) {
                return new Decision(Method.WATER_POUR, true, "",
                    "spare water bucket available -> safe waterfall descent");
            }
        }

        if (in.hasBoat() && (in.landingSolidDry() || in.landingWater()) && in.landingHostiles() <= 1) {
            return new Decision(Method.BOAT_DROP, true, "",
                "wooden boat carried over clear cavern floor -> zero-damage boat drop");
        }

        if (in.hasSteppedShelf() && in.scaffoldBlocks() >= 4 && in.dropDepth() <= 18) {
            return new Decision(Method.EDGE_BLOCKS, true, "",
                "stepped ledge/chasm with scaffold blocks -> edge block step-down");
        }

        if (in.hasCliffWall() && in.hasPickaxe()) {
            return new Decision(Method.CLIFF_STAIR, true, "",
                "solid cliff wall + pickaxe -> covered cliff-side staircase");
        }

        if (in.scaffoldBlocks() >= 6) {
            return new Decision(Method.EDGE_BLOCKS, true, "",
                "scaffold blocks available -> controlled edge step-down");
        }

        if (in.hasPickaxe()) {
            return new Decision(Method.CLIFF_STAIR, true, "",
                "pickaxe available -> carving sheltered staircase");
        }

        return new Decision(Method.AVOID, false, "insufficient_gear",
            "no safe descent gear for high drop");
    }

    // ===================== PUBLIC STATE & TELEMETRY =====================

    void resetForLife() {
        clearActive();
        inspectedLedge = null;
        rejectedLandings.clear();
        preferredMethod = Method.AUTO;
        lastOverlook = null;
        reactiveClutchActive = false;
        clutchSettleTicks = 0;
        lastTrackedHealth = Float.NaN;
        wasAirborneHigh = false;
        peakFallDistance = 0f;
        recentLandingTicks = 0;
    }

    void setPreferredMethod(Method method) {
        if (method != null) this.preferredMethod = method;
    }

    Method preferredMethod() { return preferredMethod; }
    Overlook lastOverlook() { return lastOverlook; }
    Decision lastDecision() { return lastDecision; }
    boolean isActivelyDescending() { return phase != Phase.IDLE; }

    /** Critical movement only. Scouting, gearing up and working on solid ground remain interruptible. */
    boolean ownsDescentMovement() {
        return switch (phase) {
            case SHORT_DROP, POUR_PLACE, POUR_WAIT_STREAM, POUR_RECLAIM, POUR_RIDE,
                 CLUTCH_JUMP, CLUTCH_FALL, BOAT_STEER_OFF, BOAT_FALL, BOAT_DISMOUNT -> true;
            default -> false;
        };
    }

    boolean isInBoatDrop() { return activeMethod == Method.BOAT_DROP && phase != Phase.IDLE; }
    boolean isReactiveClutchActive() { return reactiveClutchActive; }
    String activePhaseName() { return phase.name().toLowerCase(Locale.ROOT); }
    String activeMethodName() {
        if (phase == Phase.SHORT_DROP) return "short_drop";
        return phase == Phase.IDLE ? lastExecutedMethod : activeMethod.wireName();
    }
    String statusText() { return statusText; }
    String refusedHazard() { return refusedHazard; }
    boolean descentCompletedEver() { return descentCompletedEver; }
    boolean waterClutchLandedEver() { return waterClutchLandedEver; }
    boolean waterReclaimedEver() { return waterReclaimedEver; }
    boolean boatDroppedEver() { return boatDroppedEver; }
    boolean boatReclaimedEver() { return boatReclaimedEver; }
    int stairStepsCarved() { return stairStepsCarved; }
    int edgeBlocksPlaced() { return edgeBlocksPlaced; }
    float fallDamageTaken() { return fallDamageTaken; }
    float totalDamageTaken() { return totalDamageTaken; }
    double minY() { return Double.isFinite(minY) ? minY : 0.0; }
    double maxY() { return Double.isFinite(maxY) ? maxY : 0.0; }

    /** Called every tick by AgentClient to maintain damage/altitude telemetry and passive overlook assessment. */
    void tickTelemetry(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (player == null || world == null || !player.isAlive()) return;
        // Relinquish an inspection before reflexes run, even if an attacker appears at the lip.
        if (shortDrop != null && player.isOnGround() && ShortDrop.exposed(player, perception, currentTick)
                && player.getY() >= shortDrop.origin().getY()) {
            clearActive();
        }
        double y = player.getY();
        if (y < minY) minY = y;
        if (y > maxY) maxY = y;

        // Track fall distance & attribute landing HP drops accurately to fallDamageTaken
        if (!player.isOnGround() && !player.isTouchingWater() && !player.hasVehicle()) {
            if (player.fallDistance > peakFallDistance) peakFallDistance = player.fallDistance;
            if (player.fallDistance > 2.5f) wasAirborneHigh = true;
            recentLandingTicks = 0;
        } else {
            if (wasAirborneHigh) {
                recentLandingTicks++;
                if (recentLandingTicks > 6) {
                    wasAirborneHigh = false;
                    peakFallDistance = 0f;
                    recentLandingTicks = 0;
                }
            }
        }

        float hp = player.getHealth();
        if (Float.isFinite(lastTrackedHealth) && hp < lastTrackedHealth - 0.01f) {
            float loss = lastTrackedHealth - hp;
            totalDamageTaken += loss;
            boolean likelyFall = (wasAirborneHigh || peakFallDistance > 3.0f || recentLandingTicks > 0)
                && !player.isInLava() && !player.isOnFire() && player.getAttacker() == null;
            if (likelyFall) {
                fallDamageTaken += loss;
            }
        }
        lastTrackedHealth = hp;

        // Refresh passive overlook assessment every 8 ticks (cheap, purely from Perception)
        if (currentTick % 8 == 0 || lastOverlook == null) {
            lastOverlook = scanOverlook(player, world, 0, 0);
            if (lastOverlook != null) {
                AssessmentInput input = buildInput(player, lastOverlook, true);
                lastDecision = evaluateBestMethod(input, preferredMethod);
            } else {
                lastDecision = new Decision(Method.AVOID, false, "", "no high drop nearby");
            }
        }
    }

    // ===================== REACTIVE WATER-BUCKET MLG FALL CLUTCH =====================

    /**
     * Called by SurvivalReflexes every tick.
     * Handles unexpected falls (> 3.2 blocks) when carrying a hotbar water bucket,
     * AND reclaims clutch water cleanly after landing.
     * Never interferes with an active intentional descent (e.g. BOAT_DROP or WATER_POUR).
     */
    boolean tickReactiveFallClutch(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        return tickReactiveFallClutch(player, world, currentTick, player == null ? 0 : player.fallDistance);
    }

    boolean tickReactiveFallClutch(ClientPlayerEntity player, ClientWorld world, int currentTick,
                                   double observedDrop) {
        if (player == null || world == null || !player.isAlive()) return false;
        // Let intentional SafeDescent own the body if it is currently running!
        if (phase != Phase.IDLE || world.getDimension().ultrawarm()) {
            reactiveClutchActive = false;
            return false;
        }
        // Never trigger water clutch while riding a boat!
        if (player.hasVehicle()) {
            reactiveClutchActive = false;
            return false;
        }

        // 1. Reclaim water placed by a reactive clutch once landed safely!
        if (pickup != null) {
            if (stepReclaimClutchWater(player) == RunStatus.RUNNING) {
                reactiveClutchActive = true;
                statusText = "reclaiming clutch water";
                return true;
            }
            reactiveClutchActive = false;
            return false;
        }

        // 2. Detect unexpected fall
        if (!player.isOnGround() && !player.isTouchingWater()
                && player.getVelocity().y < -0.46 && observedDrop > 3.2f) {
            int waterSlot = motor.findHotbarItem(Items.WATER_BUCKET);
            if (waterSlot >= 0) {
                if (stepMidAirWaterClutch(player, world, waterSlot)) {
                    motor.commitLaunch();
                    reactiveClutchActive = true;
                    lastExecutedMethod = Method.WATER_CLUTCH.wireName();
                    statusText = "water-bucket fall clutch";
                    return true;
                }
            }
        }
        reactiveClutchActive = false;
        return false;
    }

    /** A cut in this stair pocket is physical progress even with both feet planted. */
    static final class Progress {
        private Vec3d lastPos;
        private int idle;

        void reset() {
            lastPos = null;
            idle = 0;
        }

        boolean stalled(Vec3d pos, boolean mining, BlockPos step, BlockPos cut) {
            boolean cleared = step != null && cut != null && step.getX() == cut.getX() && step.getZ() == cut.getZ()
                && cut.getY() >= step.getY() && cut.getY() <= step.getY() + 2;
            if (cleared || lastPos == null || pos.squaredDistanceTo(lastPos) > .12) {
                lastPos = pos;
                idle = 0;
                return false;
            }
            return ++idle > (mining ? 180 : 70);
        }
    }

    // ===================== INTENTIONAL DESCENT LIFECYCLE =====================

    static boolean alreadyDown(int feetY, int requestedY, boolean landed) {
        return landed && requestedY != Integer.MIN_VALUE && feetY <= requestedY;
    }

    void startDescent(ClientPlayerEntity player, ClientWorld world, Method methodRequest, int desiredFloorY, BlockPos hintPos) {
        clearActive();
        refusedHazard = "";
        this.requestedMethod = (methodRequest == null || methodRequest == Method.AUTO) ? preferredMethod : methodRequest;
        this.targetFloorY = desiredFloorY;
        this.startY = player.getBlockY();
        int hintDx = hintPos == null ? 0 : hintPos.getX() - player.getBlockPos().getX();
        int hintDz = hintPos == null ? 0 : hintPos.getZ() - player.getBlockPos().getZ();
        this.activeOverlook = scanOverlook(player, world, hintDx, hintDz);
        this.peekTicks = 0;
        this.peekBrinkTicks = 0;
        this.phaseTicks = 0;
        this.totalTicks = 0;
        this.phase = Phase.PEEKING;
        this.statusText = "inspecting cavern drop";
    }

    static boolean boatDeck(BlockPos tread, LedgeExit.Probe probe) {
        for (Direction side : Direction.Type.HORIZONTAL) {
            if (LedgeExit.levelPath(tread, tread.offset(side, 2), probe)) return true;
        }
        return false;
    }

    private LedgeExit.Risk shortDropRisk(ClientPlayerEntity player, int tick) {
        // Walking and a reachable side cut have already been checked. A pick,
        // spare planks or loose blocks alone do not establish another descent.
        BlockPos tread = ShortDrop.support(player, perception);
        boolean equipped = usableWaterBuckets(player) > 0 || countBoats(player) > 0 && tread != null
            && boatDeck(tread, p -> LedgeExit.cell(perception.getObserved(p)));
        return new LedgeExit.Risk(player.getHealth(), player.getHungerManager().getFoodLevel(),
            player.getAttributeValue(EntityAttributes.SAFE_FALL_DISTANCE),
            player.getAttributeValue(EntityAttributes.FALL_DAMAGE_MULTIPLIER),
            ShortDrop.exposed(player, perception, tick), equipped || preferredMethod == Method.AVOID);
    }

    boolean tryShortDrop(ClientPlayerEntity player, ClientWorld world, int tick, ProgressMonitor monitor) {
        if (phase != Phase.IDLE || !monitor.needsEscape() || !player.isOnGround() || player.isUsingItem()
                || player.isSleeping() || client.currentScreen != null || gui.isBusy()) return false;
        BlockPos origin = ShortDrop.support(player, perception);
        if (origin == null) return false;
        var seen = ShortDrop.corridor(perception, world);
        if (!LedgeExit.stranded(origin, seen, monitor::visitedDuringStall)) return false;
        var risk = shortDropRisk(player, tick);
        if (!risk.allows(4)) {
            monitor.escapeRefused(risk.equipped() ? "prefer_equipped_descent_or_avoid"
                : risk.threatened() ? "unsafe_ledge_exposure" : "insufficient_fall_reserve");
            return false;
        }
        // Retire only the failed approach. A newly witnessed landing can reopen
        // this method without replaying the same inspection or launch.
        if (!origin.equals(inspectedLedge)) rejectedLandings.clear();
        else if (LedgeExit.drop(origin, risk, seen, rejectedLandings, monitor::visitedDuringStall) == null) return false;
        clearActive();
        shortDrop = new ShortDrop(motor, perception, monitor, origin,
            Direction.fromHorizontalDegrees(player.getYaw()), rejectedLandings, tick);
        monitor.recordLocalEscapeHandled(origin, "inspect_ledge", tick);
        setPhase(Phase.SHORT_DROP);
        statusText = shortDrop.status();
        refusedHazard = "";
        motor.requestSneak();
        return true;
    }

    private RunStatus tickShortDrop(ClientPlayerEntity player, ClientWorld world, int tick) {
        RunStatus result = shortDrop.tick(player, world, shortDropRisk(player, tick), tick);
        statusText = shortDrop.status();
        if (result != RunStatus.RUNNING) {
            if (result == RunStatus.COMPLETED) {
                descentCompletedEver = true;
                lastExecutedMethod = "short_drop";
            } else {
                inspectedLedge = shortDrop.origin();
                if (shortDrop.target() != null) rejectedLandings.add(shortDrop.target().landing());
            }
            clearActive();
        }
        return result;
    }

    void clearActive() {
        shortDrop = null;
        phase = Phase.IDLE;
        activeMethod = Method.AUTO;
        activeOverlook = null;
        phaseTicks = 0;
        totalTicks = 0;
        peekTicks = 0;
        pickup = null;
        clutchSettleTicks = 0;
        rodeStream = false;
        waterLanding = false;
        placedBoatEntityId = -1;
        boatLandedTicks = 0;
        boatBreakHits = 0;
        boatHitCooldown = 0;
        boatContact = null;
        boatItem = null;
        boatsBefore = 0;
        abortBoat = false;
        stairHeading = null;
        stairNextStep = null;
        stairStepTicks = 0;
        edgeDir = null;
        edgeTargetBlock = null;
        edgeStepTicks = 0;
        edgeDescendDepth = 0;
        failedEdgeTargets.clear();
        progress.reset();
        statusText = "";
    }

    /**
     * Advance active intentional descent by one 20-TPS tick.
     * Returns RUNNING while in progress, COMPLETED on safe arrival, REFUSED on hazard refusal, or FAILED.
     */
    RunStatus tickActiveDescent(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (player == null || world == null || !player.isAlive()) {
            clearActive();
            return RunStatus.FAILED;
        }
        if (phase == Phase.IDLE) return RunStatus.FAILED;

        totalTicks++;
        phaseTicks++;

        // Generous timeout for carving staircases/shelves, tighter for fast drops
        int maxAllowed = (activeMethod == Method.CLIFF_STAIR || activeMethod == Method.EDGE_BLOCKS) ? 2600 : 900;
        if (totalTicks > maxAllowed && phase != Phase.BOAT_DISMOUNT) {
            if (isInBoatDrop() && player.hasVehicle()) return refuseBoat("boat_drop_timeout");
            clearActive();
            return RunStatus.FAILED;
        }

        // Wait cleanly if GuiHands is swapping bucket/boat/blocks to hotbar
        if (gui.isBusy()) {
            gui.tick();
            statusText = "equipping descent gear";
            return RunStatus.RUNNING;
        }

        // Between blocks vanilla briefly reports no breaking progress. Use the
        // actual cut receipt, not a held attack or a more generous travel timeout.
        if (phase != Phase.PEEKING && phase != Phase.SHORT_DROP && phase != Phase.BOAT_DISMOUNT
                && phase != Phase.POUR_WAIT_STREAM && phase != Phase.POUR_RECLAIM) {
            BlockPos cut = motor.lastBrokenTick() == currentTick ? motor.lastBrokenBlock() : null;
            if (progress.stalled(player.getPos(), motor.isMining(), stairNextStep, cut)) {
                if (isInBoatDrop() && player.hasVehicle()) return refuseBoat("boat_drop_stalled");
                clearActive();
                return RunStatus.FAILED;
            }
        }

        // A hit can knock us off the lip before we choose to leave. Don't keep backing into
        // the wall trying to scoop an unreachable source or hand movement back to combat.
        if ((phase == Phase.POUR_WAIT_STREAM || phase == Phase.POUR_RECLAIM)
                && player.getY() < activeOverlook.takeoffPos().getY() - 0.75) {
            if (!pickup.sent || recoverSource(player) != RunStatus.COMPLETED) {
                refusedHazard = "displaced_before_recovery";
                pickup = null;
            }
            setPhase(Phase.POUR_RIDE);
        }

        return switch (phase) {
            case SHORT_DROP -> tickShortDrop(player, world, currentTick);
            case PEEKING -> tickPeeking(player, world);
            case CLUTCH_PREP -> tickClutchPrep(player, world);
            case CLUTCH_JUMP -> tickClutchJump(player, world);
            case CLUTCH_FALL -> tickClutchFall(player, world);
            case CLUTCH_RECLAIM -> tickClutchReclaim(player);
            case POUR_APPROACH -> tickPourApproach(player, world);
            case POUR_PLACE -> tickPourPlace(player);
            case POUR_WAIT_STREAM -> tickPourWaitStream(player);
            case POUR_RECLAIM -> tickPourReclaim(player);
            case POUR_RIDE -> tickPourRide(player, world);
            case POUR_EXIT -> tickPourExit(player);
            case BOAT_PREP -> tickBoatPrep(player, world);
            case BOAT_PLACE -> tickBoatPlace(player, world);
            case BOAT_MOUNT -> tickBoatMount(player, world);
            case BOAT_STEER_OFF -> tickBoatSteerOff(player, world);
            case BOAT_FALL -> tickBoatFall(player, world);
            case BOAT_DISMOUNT -> tickBoatDismount(player, world);
            case BOAT_BREAK -> tickBoatBreak(player, world);
            case BOAT_COLLECT -> tickBoatCollect(player, world);
            case STAIR_CARVE -> tickStairCarve(player, world);
            case EDGE_PLACE_STEP -> tickEdgePlaceStep(player, world);
            case AVOID_RETREAT -> tickAvoidRetreat(player, world);
            default -> RunStatus.FAILED;
        };
    }

    // ===================== PHASE 0: CAUTIOUS SNEAK-PEEK & ASSESSMENT =====================

    private RunStatus tickPeeking(ClientPlayerEntity player, ClientWorld world) {
        peekTicks++;
        // Re-scan observed overlook every tick while peeking down over the ledge!
        Overlook ov = scanOverlook(player, world, 0, 0);
        if (ov != null) activeOverlook = ov;

        // Walk smoothly to the cliff brink (sneaking once within 1.15m of edge!), and ONLY begin
        // counting peek observation ticks once our eyes are actually at the lip looking down into the cavern!
        if (activeOverlook != null) {
            Vec3d lipEdge = Vec3d.ofBottomCenter(activeOverlook.takeoffPos())
                .add(activeOverlook.dropDir().getOffsetX() * 0.52, 0, activeOverlook.dropDir().getOffsetZ() * 0.52);
            double distToLip = Math.hypot(player.getX() - lipEdge.x, player.getZ() - lipEdge.z);
            float lookYaw = dirToYaw(activeOverlook.dropDir());

            if (distToLip > 0.32 && peekTicks < 75) {
                boolean nearEdge = distToLip <= 1.25;
                motor.moveToward(lipEdge, false, false, nearEdge, false);
                motor.lookAtAngles(lookYaw, nearEdge ? 58f : 38f, Motor.LookMode.NORMAL);
                statusText = "approaching cavern brink to inspect drop";
                return RunStatus.RUNNING;
            }

            motor.requestSneak();
            peekBrinkTicks++;
            float sweepPitch = peekBrinkTicks < 10 ? 54f : (peekBrinkTicks < 22 ? 68f : 79f);
            motor.lookAroundHumanized(lookYaw, sweepPitch, 22f, 6f, peekBrinkTicks, Motor.LookMode.SCAN);

            boolean seenEnough = (activeOverlook.floorObserved() && peekBrinkTicks >= 12)
                || (activeOverlook.landingLava() && peekBrinkTicks >= 6)
                || peekBrinkTicks >= 34
                || peekTicks >= 110;
            if (!seenEnough) {
                statusText = "peeking over cavern edge";
                return RunStatus.RUNNING;
            }
        } else {
            // Discrete curved glances downward to locate nearby drop edge (never a robotic turntable spin!)
            motor.lookAroundHumanized(player.getYaw(), 46f, 65f, 10f, peekTicks, Motor.LookMode.SCAN);
            if (peekTicks < 32) {
                statusText = "scanning for cavern overlook";
                return RunStatus.RUNNING;
            }
            // No sheer drop found; if pickaxe carried and targetFloorY is below us, carve staircase anyway!
            if (targetFloorY != Integer.MIN_VALUE && targetFloorY < player.getBlockY() - 3 && hasAnyPickaxe(player)) {
                activeMethod = Method.CLIFF_STAIR;
                lastExecutedMethod = activeMethod.wireName();
                initCliffStair(player, world, null);
                setPhase(Phase.STAIR_CARVE);
                return RunStatus.RUNNING;
            }
            clearActive();
            return RunStatus.FAILED;
        }

        // Now evaluate using strictly observed geometry!
        AssessmentInput input = buildInput(player, activeOverlook, true);
        Decision dec = evaluateBestMethod(input, requestedMethod);
        lastDecision = dec;
        if (!dec.refusedReason().isEmpty()) {
            refusedHazard = dec.refusedReason();
        }

        // Determine target floor Y from observed floor if not explicitly set
        if (targetFloorY == Integer.MIN_VALUE && activeOverlook.floorObserved()) {
            targetFloorY = activeOverlook.landingY();
        } else if (targetFloorY == Integer.MIN_VALUE) {
            targetFloorY = player.getBlockY() - Math.max(8, activeOverlook.dropDepth());
        }

        activeMethod = dec.method();
        lastExecutedMethod = activeMethod.wireName();

        if (!dec.shouldDescend() || activeMethod == Method.AVOID) {
            setPhase(Phase.AVOID_RETREAT);
            statusText = "refusing unsafe drop (" + (dec.refusedReason().isEmpty() ? "avoid" : dec.refusedReason()) + ")";
            return RunStatus.RUNNING;
        }

        switch (activeMethod) {
            case WATER_CLUTCH -> setPhase(Phase.CLUTCH_PREP);
            case WATER_POUR -> setPhase(Phase.POUR_APPROACH);
            case BOAT_DROP -> setPhase(Phase.BOAT_PREP);
            case CLIFF_STAIR -> {
                initCliffStair(player, world, activeOverlook);
                setPhase(Phase.STAIR_CARVE);
            }
            case EDGE_BLOCKS -> {
                initEdgeBlocks(player, world, activeOverlook);
                setPhase(Phase.EDGE_PLACE_STEP);
            }
            default -> setPhase(Phase.AVOID_RETREAT);
        }
        return RunStatus.RUNNING;
    }

    // ===================== METHOD 1: WATER-BUCKET MLG FALL CLUTCH =====================

    private RunStatus tickClutchPrep(ClientPlayerEntity player, ClientWorld world) {
        statusText = "preparing water-bucket clutch";
        if (phaseTicks > 45 || activeOverlook == null) return refuseWaterDescent("unconfirmed_launch");
        if (world.getDimension().ultrawarm()) return refuseWaterDescent("water_evaporates");
        if (client.currentScreen != null || player.isUsingItem()) return refuseWaterDescent("hands_occupied");
        if (!ensureItemInHotbar(player, st -> st.isOf(Items.WATER_BUCKET))) {
            if (usableWaterBuckets(player) <= 0) return refuseWaterDescent("water_unavailable");
            return RunStatus.RUNNING;
        }
        int waterSlot = motor.findHotbarItem(Items.WATER_BUCKET);
        if (waterSlot < 0) return refuseWaterDescent("water_unavailable");
        player.getInventory().selectedSlot = waterSlot;
        Direction side = activeOverlook.dropDir();
        Vec3d lip = Vec3d.ofBottomCenter(activeOverlook.takeoffPos()).add(
            .63 * side.getOffsetX(), 0, .63 * side.getOffsetZ());
        if (!player.isOnGround() || player.isTouchingWater() || player.hasVehicle()
                || player.getBlockY() != activeOverlook.takeoffPos().getY()
                || player.getPos().squaredDistanceTo(lip) > 2.25) return refuseWaterDescent("off_launch_tread");
        motor.lookAtAngles(dirToYaw(side), 89.5f, Motor.LookMode.FINE);
        motor.moveToward(lip, false, false, true, false);
        if (phaseTicks >= 4 && clutchReady(player, world, true)) setPhase(Phase.CLUTCH_JUMP);
        return RunStatus.RUNNING;
    }

    static boolean clutchAligned(Vec3d pos, Vec3d velocity, BlockPos takeoff, Direction side,
                                 boolean first, boolean sprinting) {
        Vec3d delta = pos.subtract(Vec3d.ofBottomCenter(takeoff));
        double along = delta.x * side.getOffsetX() + delta.z * side.getOffsetZ();
        double across = delta.x * side.getOffsetZ() - delta.z * side.getOffsetX();
        return !sprinting && Math.abs(delta.y) <= .01 && Math.abs(across) <= .1
            && along >= .54 && along <= .81 && velocity.y <= 0
            && velocity.horizontalLengthSquared() <= (first ? .0016 : .0225);
    }

    static boolean clutchFloor(Overlook ov, BlockPos floor, Direction face, BlockState surface) {
        return ov.floorObserved() && !ov.landingHazard() && !ov.landingLava()
            && face == Direction.UP && floor.equals(ov.dropCol().withY(ov.landingY() - 1))
            && (ov.landingSurface() == LandingSurface.WATER
                ? surface != null && surface.getFluidState().isIn(FluidTags.WATER)
                : ov.landingSurface() == LandingSurface.DRY_SOLID && LedgeExit.cell(surface) == LedgeExit.Cell.GROUND);
    }

    private boolean clutchReady(ClientPlayerEntity player, ClientWorld world, boolean first) {
        Overlook ov = activeOverlook;
        if (ov == null || !player.isOnGround() || player.isUsingItem() || client.currentScreen != null
                || player.isTouchingWater() || player.hasVehicle() || player.isOnFire()
                || perception.hasIncomingArrow() || !perception.activeThreats(player).isEmpty()
                || preferredMethod == Method.AVOID || player.getPitch() < 87
                || Math.abs(MathHelper.wrapDegrees(player.getYaw() - dirToYaw(ov.dropDir()))) > 8
                || !clutchAligned(player.getPos(), player.getVelocity(),
                    ov.takeoffPos(), ov.dropDir(), first, player.isSprinting())) return false;
        BlockPos support = ov.takeoffPos().down();
        var tread = ShortDrop.checked(support, perception::getObserved, world::getBlockState);
        if (!Perception.isSolidSupport(tread) || tread.getBlock().getSlipperiness() > .6f
                || !tread.isFullCube(world, support)) return false;
        // A distant shelf in the overlook fan cannot vouch for the actual drop column.
        BlockHitResult sight = raycastPlayerLook(player, world, 50, RaycastContext.FluidHandling.ANY);
        if (sight.getType() != HitResult.Type.BLOCK) return false;
        BlockPos floor = sight.getBlockPos();
        BlockState surface = world.getBlockState(floor);
        perception.recordObserved(floor, surface, false);
        return clutchFloor(ov, floor, sight.getSide(), surface) && !isLandingLavaObserved(ov.dropCol(), ov.landingY());
    }

    private RunStatus tickClutchJump(ClientPlayerEntity player, ClientWorld world) {
        if (!player.isOnGround()) {
            setPhase(Phase.CLUTCH_FALL);
            return tickClutchFall(player, world);
        }
        statusText = "stepping off for a water clutch";
        int waterSlot = motor.findHotbarItem(Items.WATER_BUCKET);
        if (!canLaunchWithWater(world.getDimension().ultrawarm(), waterSlot)) {
            return refuseWaterDescent("water_unavailable");
        }
        if (phaseTicks > 8 || !clutchReady(player, world, phaseTicks == 1)) {
            return refuseWaterDescent("launch_or_landing_changed");
        }
        player.getInventory().selectedSlot = waterSlot;
        motor.lookAtAngles(dirToYaw(activeOverlook.dropDir()), 89.5f, Motor.LookMode.FINE);
        motor.moveToward(Vec3d.ofBottomCenter(activeOverlook.dropCol()), false, false, false, false);
        motor.commitLaunch();
        return RunStatus.RUNNING;
    }

    private RunStatus tickClutchFall(ClientPlayerEntity player, ClientWorld world) {
        statusText = "executing MLG water clutch";
        int waterSlot = motor.findHotbarItem(Items.WATER_BUCKET);

        // If water was already placed and we landed safely in water or on ground -> reclaim!
        if (pickup != null) {
            if (player.isTouchingWater() || player.isOnGround()) {
                if (player.isTouchingWater()) waterClutchLandedEver = true;
                clutchSettleTicks++;
                // Wait 4 ticks in water so server registers 0 fall damage before scooping!
                if (clutchSettleTicks >= 4) {
                    setPhase(Phase.CLUTCH_RECLAIM);
                }
            }
            return RunStatus.RUNNING;
        }

        // If we already landed in water (e.g. pond) or safely on ground without placing
        if (player.isTouchingWater() || (player.isOnGround() && player.getY() < startY - 3.5)) {
            waterClutchLandedEver = player.isTouchingWater();
            descentCompletedEver = true;
            clearActive();
            return RunStatus.COMPLETED;
        }

        if (activeOverlook != null) {
            Vec3d pad = Vec3d.ofBottomCenter(activeOverlook.dropCol());
            Vec3d v = player.getVelocity();
            double dx = pad.x - player.getX() - 4 * v.x;
            double dz = pad.z - player.getZ() - 4 * v.z;
            if (dx * dx + dz * dz > .025) motor.moveRelativeToYaw(dx, dz, false, false);
            motor.commitLaunch();
        }

        if (waterSlot >= 0) {
            stepMidAirWaterClutch(player, world, waterSlot);
        }

        if (phaseTicks > 180) {
            clearActive();
            return RunStatus.FAILED;
        }
        return RunStatus.RUNNING;
    }

    private RunStatus tickClutchReclaim(ClientPlayerEntity player) {
        statusText = "reclaiming clutch water";
        RunStatus result = stepReclaimClutchWater(player);
        if (result != RunStatus.RUNNING) {
            if (result == RunStatus.COMPLETED) descentCompletedEver = true;
            clearActive();
        }
        return result;
    }

    /**
     * Core mid-air water-bucket clutch controller shared by both intentional and reactive falls.
     * Smoothly tracks the solid block directly below the player's falling trajectory via
     * Motor.LookMode.COMBAT (no snap!) and right-clicks within vanilla block reach (~4.45m from eye).
     */
    private boolean stepMidAirWaterClutch(ClientPlayerEntity player, ClientWorld world, int waterSlot) {
        if (!canLaunchWithWater(world.getDimension().ultrawarm(), waterSlot)) return false;
        // Predict landing block directly below current/next-tick XZ using observed blocks (or immediate vertical column)
        double predX = player.getX() + player.getVelocity().x * 1.5;
        double predZ = player.getZ() + player.getVelocity().z * 1.5;
        BlockPos landing = findFallingLandingBlock(player, predX, predZ);
        if (landing == null) {
            landing = findFallingLandingBlock(player, player.getX(), player.getZ());
        }
        if (landing == null && player.getPitch() > 60f) {
            BlockHitResult sight = raycastPlayerLook(player, world, 8.0, RaycastContext.FluidHandling.ANY);
            if (sight.getType() == HitResult.Type.BLOCK && sight.getSide() == Direction.UP) {
                BlockPos hit = sight.getBlockPos();
                BlockState state = world.getBlockState(hit);
                perception.recordObserved(hit, state, false);
                if (Perception.isSolidSupport(state) || observedWater(hit)) landing = hit;
            }
        }
        if (landing != null && (observedWater(landing) || observedWater(landing.up()))) return false;
        // Cancel an active draw and close a matching menu before any slot change.
        if (!SurvivalReflexes.prepareClutch(client, gui, player, world, waterSlot)) return true;
        if (landing == null) {
            // Look down to acquire the real landing rather than probing unobserved terrain.
            player.getInventory().selectedSlot = waterSlot;
            motor.lookAtAngles(player.getYaw(), 86.5f, Motor.LookMode.COMBAT);
            return true;
        }

        player.getInventory().selectedSlot = waterSlot;
        // Aim at exact horizontal foot position clamped to top face of landing block
        double aimX = MathHelper.clamp(player.getX(), landing.getX() + 0.12, landing.getX() + 0.88);
        double aimZ = MathHelper.clamp(player.getZ(), landing.getZ() + 0.12, landing.getZ() + 0.88);
        Vec3d aim = new Vec3d(aimX, landing.getY() + 1.0, aimZ);
        motor.lookAtPoint(aim, Motor.LookMode.COMBAT);

        double feetDistToGround = player.getY() - (landing.getY() + 1.0);
        double eyeDistToGround = player.getEyePos().distanceTo(aim);
        // Vanilla block reach is 4.5 blocks from eye (~2.88 blocks from feet straight down).
        // Trigger as soon as we're within reach (<= 4.45m from eye or <= 3.1m from feet) and aiming down!
        if ((eyeDistToGround <= 4.45 || feetDistToGround <= 3.1) && player.getPitch() > 60f) {
            BlockPos source = landing.up();
            if (motor.useBucket(waterSlot, source)) {
                pickup = new WaterPickup(waterSlot, source);
                clutchSettleTicks = 0;
            }
        }
        return true;
    }

    /** An accepted click is not a receipt. In particular, never re-use the refilled bucket. */
    static final class WaterPickup {
        enum Step { WAIT, SCOOP, CONFIRMED, EXPIRED }

        final int slot;
        final BlockPos source;
        private boolean sent;
        private int ticks;

        WaterPickup(int slot, BlockPos source) {
            this.slot = slot;
            this.source = source;
        }

        void accepted() { sent = true; }

        Step next(boolean emptyInSlot, boolean waterInSlot, boolean stillSource) {
            if (sent && waterInSlot && !stillSource) return Step.CONFIRMED;
            if (++ticks > 45) return Step.EXPIRED;
            return !sent && emptyInSlot && stillSource ? Step.SCOOP : Step.WAIT;
        }
    }

    private RunStatus recoverSource(ClientPlayerEntity player) {
        var stack = player.getInventory().getStack(pickup.slot);
        BlockState source = perception.getObserved(pickup.source);
        boolean still = source != null && source.getFluidState().isIn(FluidTags.WATER)
            && source.getFluidState().isStill();
        WaterPickup.Step step = pickup.next(stack.isOf(Items.BUCKET),
            source != null && stack.isOf(Items.WATER_BUCKET), still);
        if (step == WaterPickup.Step.CONFIRMED) {
            waterReclaimedEver = true;
            pickup = null;
            return RunStatus.COMPLETED;
        }
        if (step == WaterPickup.Step.EXPIRED) {
            pickup = null;
            return RunStatus.FAILED;
        }
        if (step == WaterPickup.Step.SCOOP && motor.useBucket(pickup.slot, pickup.source)) {
            pickup.accepted();
        } else if (!pickup.sent) {
            // Don't spin back toward our feet if the existing ray already collected the source.
            motor.lookAtPoint(Vec3d.ofCenter(pickup.source), Motor.LookMode.FINE);
        }
        return RunStatus.RUNNING;
    }

    private RunStatus stepReclaimClutchWater(ClientPlayerEntity player) {
        // Never scoop the cushion out from under an airborne player.
        if (!player.isTouchingWater() && !player.isOnGround()) {
            if (++clutchSettleTicks <= 20) return RunStatus.RUNNING;
            pickup = null;
            return RunStatus.FAILED;
        }
        if (++clutchSettleTicks < 4) return RunStatus.RUNNING;
        return recoverSource(player);
    }

    private BlockPos findFallingLandingBlock(ClientPlayerEntity player, double x, double z) {
        int bx = MathHelper.floor(x);
        int bz = MathHelper.floor(z);
        int startBy = player.getBlockY();
        for (int dy = 1; dy <= 38; dy++) {
            int y = startBy - dy;
            BlockState st = perception.getObserved(bx, y, bz);
            if (st == null) continue;
            if (st.getFluidState().isIn(FluidTags.WATER)) return new BlockPos(bx, y, bz);
            if (Perception.isSolidSupport(st)) return new BlockPos(bx, y, bz);
        }
        return null;
    }

    // ===================== METHOD 2: WATER-POUR WATERFALL DESCENT =====================

    private RunStatus tickPourApproach(ClientPlayerEntity player, ClientWorld world) {
        statusText = "approaching edge to pour waterfall";
        if (world.getDimension().ultrawarm()) return refuseWaterDescent("water_evaporates");
        if (!ensureItemInHotbar(player, st -> st.isOf(Items.WATER_BUCKET))) {
            if (GuiHands.countItem(player, Items.WATER_BUCKET) <= 0) {
                clearActive();
                return RunStatus.FAILED;
            }
            return RunStatus.RUNNING;
        }
        if (activeOverlook == null) {
            clearActive();
            return RunStatus.FAILED;
        }

        // A shelf seen several blocks out, or the task's requested Y, is not our landing.
        // Peek straight down the actual column before the waterfall obscures it.
        holdPourPosition(player, 0.63);
        motor.lookAtAngles(dirToYaw(activeOverlook.dropDir()), 89.2f, Motor.LookMode.FINE);
        if (phaseTicks > 65) return refuseWaterDescent("unseen_floor");
        if (!player.isOnGround() || player.getPitch() < 80f) return RunStatus.RUNNING;
        BlockHitResult sight = raycastPlayerLook(player, world, 50.0, RaycastContext.FluidHandling.ANY);
        BlockPos floor = sight.getBlockPos();
        BlockPos col = activeOverlook.dropCol();
        if (sight.getType() != HitResult.Type.BLOCK || sight.getSide() != Direction.UP
                || floor.getX() != col.getX() || floor.getZ() != col.getZ()) return RunStatus.RUNNING;
        BlockState surface = world.getBlockState(floor);
        perception.recordObserved(floor, surface, false);
        if (surface.getFluidState().isIn(FluidTags.LAVA)) return refuseWaterDescent("lava_landing");
        waterLanding = surface.getFluidState().isIn(FluidTags.WATER);
        if (!waterLanding && !Perception.isSolidSupport(surface)) return refuseWaterDescent("hazard_landing");
        targetFloorY = floor.getY() + 1;
        if (col.getY() - targetFloorY < 4) return refuseWaterDescent("shallow_drop");
        setPhase(Phase.POUR_PLACE);
        return RunStatus.RUNNING;
    }

    private RunStatus tickPourPlace(ClientPlayerEntity player) {
        statusText = "pouring waterfall at edge";
        holdPourPosition(player, 0.0);
        BlockPos lip = activeOverlook.takeoffPos();
        int slot = motor.findHotbarItem(Items.WATER_BUCKET);
        if (!canLaunchWithWater(client.world.getDimension().ultrawarm(), slot) || phaseTicks > 45)
            return refuseWaterDescent("pour_unavailable");
        if (!player.isOnGround() || player.getPos().squaredDistanceTo(Vec3d.ofBottomCenter(lip)) > 0.08) {
            return RunStatus.RUNNING;
        }
        String hazard = pourHazard(player);
        if (!hazard.isEmpty()) return refuseWaterDescent(hazard);
        BlockState cell = perception.getObserved(lip);
        if (cell == null || !cell.isAir() || !Perception.isSolidSupport(perception.getObserved(lip.down()))) {
            return refuseWaterDescent("unsafe_lip");
        }
        motor.lookAtAngles(dirToYaw(activeOverlook.dropDir()), 86f, Motor.LookMode.FINE);
        if (motor.useBucket(slot, lip)) {
            pickup = new WaterPickup(slot, lip);
            setPhase(Phase.POUR_WAIT_STREAM);
        }
        return RunStatus.RUNNING;
    }

    /** Crouch at the edge and counter the current without Motor.moveToward's automatic swim jump. */
    private void holdPourPosition(ClientPlayerEntity player, double forward) {
        motor.requestSneak();
        BlockPos lip = activeOverlook.takeoffPos();
        Direction dir = activeOverlook.dropDir();
        steerInWater(player, lip.getX() + 0.5 + dir.getOffsetX() * forward,
            lip.getZ() + 0.5 + dir.getOffsetZ() * forward);
    }

    private void steerInWater(ClientPlayerEntity player, double x, double z) {
        // Brake before reaching center. Waiting for an overshoot can take us out of a one-block stream.
        Vec3d v = player.getVelocity();
        double lead = player.isTouchingWater() ? 3.5 : 1.5;
        double dx = x - player.getX() - lead * v.x;
        double dz = z - player.getZ() - lead * v.z;
        if (dx * dx + dz * dz > 0.008) motor.moveRelativeToYaw(dx, dz, false, false);
    }

    private boolean observedWater(BlockPos pos) {
        BlockState state = perception.getObserved(pos);
        return state != null && state.getFluidState().isIn(FluidTags.WATER);
    }

    private String pourHazard(ClientPlayerEntity player) {
        BlockPos col = activeOverlook.dropCol();
        if (isLandingLavaObserved(col, targetFloorY)) return "lava_landing";
        for (int y = col.getY(); y >= targetFloorY - 1; y--) {
            BlockState state = perception.getObserved(col.getX(), y, col.getZ());
            if (Perception.isHazardBlock(state)) return "hazard_landing";
        }
        int nearby = 0;
        for (LivingEntity mob : perception.visibleHostiles()) {
            if (mob.squaredDistanceTo(player) < 3.0 * 3.0) return "hostile_at_lip";
            if (mob.squaredDistanceTo(col.getX() + 0.5, targetFloorY, col.getZ() + 0.5) <= 49.0) nearby++;
        }
        if (player.getHealth() < 12f && (nearby > 0 || perception.hasIncomingArrow())) return "hostile_landing_low_hp";
        return "";
    }

    private RunStatus refuseWaterDescent(String reason) {
        motor.requestSneak();
        refusedHazard = reason;
        clearActive();
        return RunStatus.REFUSED;
    }

    static boolean streamReady(int elapsed, int depth, boolean overEdge, boolean belowLip) {
        // Five ticks to spread onto the adjacent cell, then five per block down.
        return overEdge && belowLip && elapsed >= (depth + 1) * 5 + 5;
    }

    private RunStatus tickPourWaitStream(ClientPlayerEntity player) {
        statusText = "waiting for waterfall stream";
        holdPourPosition(player, 0.36);
        motor.lookAtAngles(dirToYaw(activeOverlook.dropDir()), 79f, Motor.LookMode.SCAN);
        BlockPos col = activeOverlook.dropCol();
        int depth = col.getY() - targetFloorY;
        String hazard = pourHazard(player);
        if (!hazard.isEmpty()) refusedHazard = hazard;
        boolean belowLip = observedWater(col.down());
        if (phaseTicks > depth * 5 + 40 || (phaseTicks > 30 && (!observedWater(pickup.source) || !belowLip))) {
            refusedHazard = "missing_waterfall";
        }
        if (!refusedHazard.isEmpty() || streamReady(phaseTicks, depth, observedWater(col), belowLip)) {
            setPhase(Phase.POUR_RECLAIM);
        }
        return RunStatus.RUNNING;
    }

    private RunStatus tickPourReclaim(ClientPlayerEntity player) {
        statusText = "reclaiming waterfall source";
        if (refusedHazard.isEmpty()) refusedHazard = pourHazard(player);
        holdPourPosition(player, refusedHazard.isEmpty() ? 0.45 : 0.0);
        RunStatus result = recoverSource(player);
        if (result == RunStatus.RUNNING) return result;
        if (result == RunStatus.FAILED) return refuseWaterDescent("water_pickup_unconfirmed");
        if (!refusedHazard.isEmpty()) return refuseWaterDescent(refusedHazard);
        if (!observedWater(activeOverlook.dropCol().down())) return refuseWaterDescent("missing_waterfall");
        setPhase(Phase.POUR_RIDE);
        return RunStatus.RUNNING;
    }

    static boolean landedFromWaterfall(boolean rodeStream, boolean supported, double y, int landingY) {
        return rodeStream && supported && y <= landingY + 0.5;
    }

    private RunStatus tickPourRide(ClientPlayerEntity player, ClientWorld world) {
        statusText = "riding waterfall into cavern";
        BlockPos col = activeOverlook.dropCol();
        boolean belowLip = player.getY() < col.getY() - 0.75;
        if (belowLip && player.isTouchingWater()) rodeStream = true;
        boolean inPool = waterLanding && player.isTouchingWater() && player.getY() <= targetFloorY;
        if (landedFromWaterfall(rodeStream, player.isOnGround() || inPool, player.getY(), targetFloorY)) {
            setPhase(Phase.POUR_EXIT);
            return RunStatus.RUNNING;
        }
        if (player.isOnGround()) {
            if (belowLip || phaseTicks > 25) return refuseWaterDescent("blocked_waterfall");
            if (!canLaunchWithWater(world.getDimension().ultrawarm(), motor.findHotbarItem(Items.WATER_BUCKET)))
                return refuseWaterDescent("water_unavailable");
            String hazard = pourHazard(player);
            if (!hazard.isEmpty()) return refuseWaterDescent(hazard);
            if (!observedWater(col.down())) return refuseWaterDescent("missing_waterfall");
        }
        steerInWater(player, col.getX() + 0.5, col.getZ() + 0.5);
        motor.commitLaunch();
        if (!player.isTouchingWater() && player.fallDistance > 2.5f) {
            // Stay centered if we catch the stream again before needing an emergency clutch.
            int slot = motor.findHotbarItem(Items.WATER_BUCKET);
            if (slot >= 0 && stepMidAirWaterClutch(player, world, slot)) {
                if (pickup != null) {
                    activeMethod = Method.WATER_CLUTCH;
                    lastExecutedMethod = activeMethod.wireName();
                    setPhase(Phase.CLUTCH_FALL);
                }
                return RunStatus.RUNNING;
            }
        }
        motor.lookAtAngles(dirToYaw(activeOverlook.dropDir()), 71f, Motor.LookMode.NORMAL);
        // Release sneak to cross the lip, then sink with the receding front instead of swimming up.
        if (belowLip && player.isTouchingWater()) motor.requestSneak();
        return RunStatus.RUNNING;
    }

    static RunStatus waterfallExit(boolean grounded, boolean inPool, boolean submerged, int exitTicks) {
        // A swim stroke out of the column briefly lifts the player off the floor.
        // Neither the jump nor wet feet alone are evidence of a failed or completed exit.
        if (!submerged && (grounded || inPool)) return RunStatus.COMPLETED;
        return exitTicks < 60 ? RunStatus.RUNNING : RunStatus.FAILED;
    }

    private RunStatus tickPourExit(ClientPlayerEntity player) {
        statusText = "exiting waterfall onto cavern floor";
        if (player.isTouchingWater() && phaseTicks <= 25) {
            BlockPos dry = findAdjacentDryFloor(player.getBlockPos());
            if (dry != null) {
                motor.moveToward(Vec3d.ofBottomCenter(dry), false, player.horizontalCollision, false, true);
                return RunStatus.RUNNING;
            }
            if (waterLanding) motor.requestJump();
        }
        RunStatus settled = waterfallExit(player.isOnGround(), waterLanding && player.isTouchingWater(),
            player.isSubmergedInWater(), phaseTicks);
        if (settled == RunStatus.RUNNING) return settled;
        clearActive();
        if (settled == RunStatus.FAILED || !refusedHazard.isEmpty()) return RunStatus.FAILED;
        descentCompletedEver = true;
        return RunStatus.COMPLETED;
    }

    // ===================== METHOD 3: BOAT DROP DESCENT =====================

    private boolean clearBoatLane(ClientWorld world) {
        return BoatDrop.clear(activeOverlook,
            pos -> ShortDrop.checked(pos, perception::getObserved, world::getBlockState));
    }

    private RunStatus refuseBoat(String reason) {
        refusedHazard = reason;
        if (client.player != null && client.player.getVehicle() instanceof AbstractBoatEntity boat
                && boat.getId() == placedBoatEntityId) {
            motor.steerBoat(false, false, false, false);
            abortBoat = true;
            setPhase(Phase.BOAT_DISMOUNT);
            return RunStatus.RUNNING;
        }
        clearActive();
        return RunStatus.REFUSED;
    }

    private RunStatus tickBoatPrep(ClientPlayerEntity player, ClientWorld world) {
        statusText = "preparing boat drop";
        if (!clearBoatLane(world) || player.hasVehicle()) return refuseBoat("unsafe_boat_lane");
        if (!ensureItemInHotbar(player, SafeDescent::isBoatStack)) {
            if (countBoats(player) <= 0) return refuseBoat("missing_boat");
            return RunStatus.RUNNING;
        }
        motor.lookAtPoint(Vec3d.ofBottomCenter(activeOverlook.takeoffPos()), Motor.LookMode.FINE);
        if (!BoatDrop.aligned(activeOverlook, player.getPos(), player.isOnGround())) {
            if (phaseTicks >= 60) return refuseBoat("boat_stance_unreachable");
            motor.moveToward(Vec3d.ofBottomCenter(BoatDrop.stance(activeOverlook)), false, false, true, false);
            return RunStatus.RUNNING;
        }
        setPhase(Phase.BOAT_PLACE);
        return RunStatus.RUNNING;
    }

    private RunStatus tickBoatPlace(ClientPlayerEntity player, ClientWorld world) {
        statusText = "placing boat near ledge";
        int slot = motor.findHotbarBoat();
        if (phaseTicks > 45 || slot < 0 || player.hasVehicle() || client.currentScreen != null || player.isUsingItem()
                || !BoatDrop.aligned(activeOverlook, player.getPos(), player.isOnGround()))
            return refuseBoat("unconfirmed_boat_launch");
        motor.lookAtPoint(Vec3d.ofBottomCenter(activeOverlook.takeoffPos()), Motor.LookMode.FINE);
        if (player.isSneaking() || client.interactionManager == null || client.crosshairTarget instanceof EntityHitResult)
            return RunStatus.RUNNING;
        var hit = raycastPlayerLook(player, world, player.getBlockInteractionRange(), RaycastContext.FluidHandling.ANY);
        if (!BoatDrop.launch(activeOverlook, player.getPos(), player.isOnGround(), player.getYaw(), hit,
                p -> ShortDrop.checked(p, perception::getObserved, world::getBlockState))
                || !world.isSpaceEmpty(BoatCrossing.hull(hit.getPos()))) return RunStatus.RUNNING;
        player.getInventory().selectedSlot = slot;
        boatItem = player.getMainHandStack().getItem();
        boatsBefore = countBoats(player);
        if (!client.interactionManager.interactItem(player, Hand.MAIN_HAND).isAccepted())
            return refuseBoat("boat_use_rejected");
        player.swingHand(Hand.MAIN_HAND);
        boatContact = hit.getPos();
        setPhase(Phase.BOAT_MOUNT);
        return RunStatus.RUNNING;
    }

    private RunStatus tickBoatMount(ClientPlayerEntity player, ClientWorld world) {
        statusText = "mounting boat";
        if (player.hasVehicle()) {
            if (player.getVehicle().getId() != placedBoatEntityId) return refuseBoat("wrong_vehicle");
            setPhase(Phase.BOAT_STEER_OFF);
            return RunStatus.RUNNING;
        }
        if (phaseTicks > 45 || !clearBoatLane(world)
                || !BoatDrop.aligned(activeOverlook, player.getPos(), player.isOnGround()))
            return refuseBoat("unsafe_boat_mount");

        // A predicted item use is not proof of a launch. Wait for one inventory
        // debit and the matching new hull. Never board a convenient nearby boat.
        motor.lookAtPoint(BoatCrossing.boardingPoint(player.getEyePos(), boatContact), Motor.LookMode.FINE);
        if (!(client.crosshairTarget instanceof EntityHitResult hit) || !(hit.getEntity() instanceof AbstractBoatEntity boat)
                || !boat.isAlive() || boat.hasPassengers() || player.isSneaking() || player.isUsingItem()
                || client.currentScreen != null || !player.canInteractWithEntity(boat, 0)
                || client.interactionManager == null || phaseTicks % 3 != 1) return RunStatus.RUNNING;
        if (placedBoatEntityId < 0 && BoatCrossing.newHull(boatContact, boat.getPos(), boat.age,
                phaseTicks, boatsBefore, countBoats(player)) && boat.getPickBlockStack().isOf(boatItem))
            placedBoatEntityId = boat.getId();
        if (boat.getId() == placedBoatEntityId && boat.getPos().squaredDistanceTo(boatContact) < .09
                && client.interactionManager.interactEntity(player, boat, Hand.MAIN_HAND).isAccepted())
            player.swingHand(Hand.MAIN_HAND);
        return RunStatus.RUNNING;
    }

    private RunStatus tickBoatSteerOff(ClientPlayerEntity player, ClientWorld world) {
        statusText = "steering boat off ledge";
        if (!player.hasVehicle() || !(player.getVehicle() instanceof AbstractBoatEntity boat)) {
            return refuseBoat("lost_boat");
        }
        if (boat.getId() != placedBoatEntityId || !BoatDrop.onCourse(activeOverlook, boat.getPos()) || !clearBoatLane(world))
            return refuseBoat("boat_lane_changed");

        // Steer the boat nose toward the drop column (remember: boats turn with LEFT/RIGHT keys, row with FORWARD!)
        double targetX = activeOverlook.dropCol().getX() + 0.5 + activeOverlook.dropDir().getOffsetX() * 2.0;
        double targetZ = activeOverlook.dropCol().getZ() + 0.5 + activeOverlook.dropDir().getOffsetZ() * 2.0;
        double dx = targetX - boat.getX();
        double dz = targetZ - boat.getZ();
        float desiredYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float yawDiff = MathHelper.wrapDegrees(desiredYaw - boat.getYaw());

        boolean turnRight = yawDiff > 8.0f;
        boolean turnLeft = yawDiff < -8.0f;
        boolean rowFwd = Math.abs(yawDiff) < 12.0f;
        motor.steerBoat(rowFwd, false, turnLeft, turnRight);

        // Player camera smoothly looks over the drop toward the cavern floor!
        Vec3d floorLook = new Vec3d(targetX, activeOverlook.landingY() + 0.5, targetZ);
        motor.lookAtPoint(floorLook, Motor.LookMode.NORMAL);

        // Once the boat leaves the ledge and starts falling, transition to BOAT_FALL!
        if (!boat.isOnGround() && (boat.getY() < startY - 1.2 || boat.getVelocity().y < -0.18)) {
            boatLandedTicks = 0;
            setPhase(Phase.BOAT_FALL);
        } else if (phaseTicks > 180) {
            return refuseBoat("boat_launch_stalled");
        }
        return RunStatus.RUNNING;
    }

    private RunStatus tickBoatFall(ClientPlayerEntity player, ClientWorld world) {
        statusText = "dropping to cavern floor in boat";
        if (!player.hasVehicle() || !(player.getVehicle() instanceof AbstractBoatEntity boat)) {
            // Dismounted early or landed
            if (!player.hasVehicle() && BoatDrop.landed(startY, player.getY(), player.isOnGround() || player.isTouchingWater())) {
                boatDroppedEver = true;
                setPhase(Phase.BOAT_BREAK);
                return RunStatus.RUNNING;
            }
            clearActive();
            return RunStatus.FAILED;
        }

        if (boat.getId() != placedBoatEntityId) return refuseBoat("wrong_vehicle");

        // Look gently ahead/down toward landing
        Vec3d floorLook = new Vec3d(
            boat.getX() + activeOverlook.dropDir().getOffsetX() * 2.0,
            Math.min(boat.getY() - 2.0, activeOverlook.landingY() + 0.5),
            boat.getZ() + activeOverlook.dropDir().getOffsetZ() * 2.0
        );
        motor.lookAtPoint(floorLook, Motor.LookMode.NORMAL);

        // Slight forward nudge right after clearing lip so boat doesn't catch on the cliff edge
        if (boat.getY() > startY - 3.5 && BoatDrop.onCourse(activeOverlook, boat.getPos())) {
            motor.steerBoat(true, false, false, false);
        }

        if (BoatDrop.landed(startY, boat.getY(), boat.isOnGround() || boat.isTouchingWater())) {
            boatLandedTicks++;
            if (boatLandedTicks >= 6) {
                boatDroppedEver = true;
                setPhase(Phase.BOAT_DISMOUNT);
            }
        } else {
            boatLandedTicks = 0;
        }

        if (phaseTicks > 240) return refuseBoat("boat_landing_unconfirmed");
        return RunStatus.RUNNING;
    }

    private RunStatus tickBoatDismount(ClientPlayerEntity player, ClientWorld world) {
        statusText = "dismounting boat";
        if (player.hasVehicle()) {
            if (!(player.getVehicle() instanceof AbstractBoatEntity boat) || boat.getId() != placedBoatEntityId)
                return refuseBoat("wrong_vehicle");
            if (BoatEscape.supported(boat, perception)) motor.requestSneak();
            return RunStatus.RUNNING;
        }
        if (abortBoat) {
            clearActive();
            return RunStatus.REFUSED;
        }
        boatBreakHits = 0;
        boatHitCooldown = 0;
        setPhase(Phase.BOAT_BREAK);
        return RunStatus.RUNNING;
    }

    private RunStatus tickBoatBreak(ClientPlayerEntity player, ClientWorld world) {
        statusText = "breaking boat to recover";
        if (countBoats(player) >= boatsBefore && getTrackedBoat(world) == null) {
            boatReclaimedEver = true;
            descentCompletedEver = true;
            clearActive();
            return RunStatus.COMPLETED;
        }

        AbstractBoatEntity boat = getTrackedBoat(world);
        if (boat == null || !boat.isAlive()) {
            setPhase(Phase.BOAT_COLLECT);
            return RunStatus.RUNNING;
        }

        motor.selectBestWeapon();
        Vec3d aim = boat.getBoundingBox().getCenter();
        motor.lookAtPoint(aim, Motor.LookMode.NORMAL);
        double dist = player.getEyePos().distanceTo(aim);
        if (dist > 3.1) {
            motor.moveToward(boat.getPos(), false, player.horizontalCollision, false, false);
            return RunStatus.RUNNING;
        }

        if (boatHitCooldown > 0) {
            boatHitCooldown--;
        } else if (motor.currentAimErrorDeg() < 18.0 && client.interactionManager != null) {
            client.interactionManager.attackEntity(player, boat);
            player.swingHand(Hand.MAIN_HAND);
            boatBreakHits++;
            boatHitCooldown = 5;
        }
        if (phaseTicks > 120) {
            setPhase(Phase.BOAT_COLLECT);
        }
        return RunStatus.RUNNING;
    }

    private RunStatus tickBoatCollect(ClientPlayerEntity player, ClientWorld world) {
        statusText = "collecting recovered boat";
        if (countBoats(player) >= boatsBefore && getTrackedBoat(world) == null) {
            boatReclaimedEver = true;
            descentCompletedEver = true;
            clearActive();
            return RunStatus.COMPLETED;
        }
        // Look for dropped boat ItemEntity within 8 blocks!
        ItemEntity drop = findNearbyBoatDrop(player, world, 8.0);
        if (drop != null) {
            motor.moveToward(drop.getPos(), false, player.horizontalCollision, false, true);
        } else if (phaseTicks > 45) {
            descentCompletedEver = true;
            clearActive();
            return RunStatus.COMPLETED;
        }
        return RunStatus.RUNNING;
    }

    // ===================== METHOD 4: CLIFF-SIDE COVERED STAIRCASE CARVING =====================

    private void initCliffStair(ClientPlayerEntity player, ClientWorld world, Overlook ov) {
        stairBestY = player.getBlockY();
        triedStairTool = false;
        stairLevelTicks = 0;
        blockedStairs.clear();
        stairNextStep = null;
        stairStepTicks = 0;
        // Prefer carving into the solid cliff wall flanking the drop so a solid rock lip shields us from the abyss!
        if (ov != null && ov.cliffWallDir() != null) {
            // Step into the cliff wall first, then run parallel or inward!
            stairHeading = ov.cliffWallDir();
        } else {
            // Find whichever cardinal direction has solid rock/dirt at feet or feet-1
            stairHeading = findBestCliffDigHeading(player, world, ov == null ? null : ov.dropDir());
        }
    }

    private RunStatus tickStairCarve(ClientPlayerEntity player, ClientWorld world) {
        statusText = "carving covered cliff staircase";
        if (player.isSubmergedInWater()) {
            clearActive();
            return RunStatus.FAILED;
        }
        BlockPos feet = player.getBlockPos();

        if (player.isOnGround() && feet.getY() < stairBestY) {
            stairBestY = feet.getY();
            triedStairTool = false;
            stairLevelTicks = 0;
            blockedStairs.clear();
        } else if (++stairLevelTicks > 320) {
            clearActive();
            statusText = "cliff staircase has no safe descending step";
            return RunStatus.FAILED;
        }

        // Check completion: reached targetFloorY (or within 1 block on solid floor!)
        if (feet.getY() <= targetFloorY + 1 && player.isOnGround()
                && !perception.isNearKnownLava(feet.getX(), feet.getY(), feet.getZ())) {
            descentCompletedEver = true;
            clearActive();
            return RunStatus.COMPLETED;
        }

        // Ensure pickaxe is in hotbar!
        if (!ensureItemInHotbar(player, st -> st.getItem() instanceof net.minecraft.item.PickaxeItem)) {
            if (!hasAnyPickaxe(player)) {
                clearActive();
                return RunStatus.FAILED;
            }
            return RunStatus.RUNNING;
        }

        // If we are within 2 blocks of a safe observed cavern floor right next to us, step cleanly out onto it!
        if (feet.getY() <= targetFloorY + 3 && stairNextStep == null) {
            BlockPos exit = findSafeFloorExit(player, world, targetFloorY);
            if (exit != null) {
                motor.moveToLanding(exit);
                statusText = "exiting cliff staircase onto cavern floor";
                if (feet.getY() <= targetFloorY + 1 && player.isOnGround()) {
                    descentCompletedEver = true;
                    clearActive();
                    return RunStatus.COMPLETED;
                }
                return RunStatus.RUNNING;
            }
        }

        // A pick can break partway through the column, or a previously
        // covered face can change. A missing tool does not retire the ground.
        var stairs = new StairView(world::getBlockState, perception, player.getInventory());
        if (stairNextStep != null && stairs.missingTool(feet, stairNextStep) != null) stairNextStep = null;
        if (stairNextStep == null) {
            var choice = stairs.choose(feet, stairHeading, blockedStairs,
                activeOverlook == null ? null : activeOverlook.dropCol(), targetFloorY);
            stairNextStep = choice.step();
            stairHeading = choice.heading();
            stairStepTicks = 0;
            if (stairNextStep == null) {
                if (choice.missing() != null) {
                    if (player.isOnGround() && stairs.canStage(choice, triedStairTool)
                            && gui.startHotbarSwap(stack -> stack.isSuitableFor(choice.missing()))) {
                        triedStairTool = true;
                        statusText = "equipping a suitable pick for the stair";
                        return RunStatus.RUNNING;
                    }
                    refusedHazard = "stair_requires_suitable_hotbar_tool";
                    clearActive();
                    return RunStatus.REFUSED;
                }
                clearActive();
                return RunStatus.FAILED;
            }
        }

        stairStepTicks++;
        if (stairStepTicks > 180) {
            // Switchback direction if a step gets blocked (e.g. unbreakable or lava)
            blockedStairs.add(stairNextStep);
            stairHeading = stairHeading.rotateYClockwise();
            stairNextStep = null;
            stairStepTicks = 0;
            return RunStatus.RUNNING;
        }

        // Check if we arrived on stairNextStep!
        double horiz = Math.hypot(player.getX() - (stairNextStep.getX() + 0.5), player.getZ() - (stairNextStep.getZ() + 0.5));
        if (horiz <= 0.48 && Math.abs(player.getY() - stairNextStep.getY()) <= 0.55 && player.isOnGround()) {
            stairStepsCarved++;
            stairNextStep = null;
            stairStepTicks = 0;
            return RunStatus.RUNNING;
        }

        // Clear only the planned column, top to bottom. A level turn needs
        // two cells of clearance, a descending stair three.
        int topY = StairView.topY(feet, stairNextStep);
        for (int by = topY; by >= stairNextStep.getY(); by--) {
            BlockPos bp = new BlockPos(stairNextStep.getX(), by, stairNextStep.getZ());
            BlockState st = world.getBlockState(bp);
            if (!st.getFluidState().isEmpty()) {
                blockedStairs.add(stairNextStep);
                stairNextStep = null;
                return RunStatus.RUNNING;
            }
            if (!Perception.isPassable(st)) {
                if (Perception.isUnbreakable(st) || Perception.isHazardBlock(st)
                        || perception.isNearKnownLava(bp.getX(), bp.getY(), bp.getZ())
                        || perception.isNearKnownFluidAboveOrSide(bp.getX(), bp.getY(), bp.getZ())) {
                    // Turn away from hazard/bedrock/aquifer water!
                    blockedStairs.add(stairNextStep);
                    stairHeading = stairHeading.rotateYClockwise();
                    stairNextStep = null;
                    return RunStatus.RUNNING;
                }
                // Nudge slightly toward the front of our standing cell while sneaking so the lower stair block is never occluded!
                Vec3d mineStance = Vec3d.ofBottomCenter(feet).lerp(Vec3d.ofBottomCenter(stairNextStep), 0.22);
                if (Math.hypot(player.getX() - mineStance.x, player.getZ() - mineStance.z) > 0.28) {
                    motor.moveToward(mineStance, false, false, true, false);
                } else {
                    motor.requestSneak();
                }
                motor.mineBlock(bp, false, false);
                return RunStatus.RUNNING;
            }
        }

        // 2. Before stepping onto stairNextStep, verify floor (stairNextStep.down()) is solid & safe!
        BlockPos floorPos = stairNextStep.down();
        BlockState floorSt = world.getBlockState(floorPos);
        perception.recordObserved(floorPos, floorSt, false);
        if (Perception.isHazardBlock(floorSt) || !floorSt.getFluidState().isEmpty()
                || perception.isNearKnownLava(floorPos.getX(), floorPos.getY(), floorPos.getZ())) {
            blockedStairs.add(stairNextStep);
            stairHeading = stairHeading.rotateYClockwise();
            stairNextStep = null;
            return RunStatus.RUNNING;
        }
        BlockPos landing = stairLanding(stairNextStep, floorSt, perception::getObserved);
        if (landing == null && floorSt.isReplaceable() && stairNextStep.getY() >= feet.getY() - 1) {
            int slot = motor.findHotbarScaffold();
            if (slot >= 0 && motor.findPlacementHit(floorPos) != null) {
                motor.requestSneak();
                motor.placeBlockAt(floorPos, slot);
                statusText = "supporting the exposed stair";
                return RunStatus.RUNNING;
            }
        }
        if (landing == null || feet.getY() - landing.getY() > 3
                || !Perception.isSolidSupport(world.getBlockState(landing.down()))
                || perception.isNearKnownLava(landing.getX(), landing.getY(), landing.getZ())) {
            blockedStairs.add(stairNextStep);
            stairHeading = stairHeading.rotateYClockwise();
            stairNextStep = null;
            return RunStatus.RUNNING;
        }
        // A shelf can be one or two blocks below the planned tread. Aim for
        // the actual landing or we never recognize arrival on the lower floor.
        stairNextStep = landing;
        boolean lower = landing.getY() < feet.getY();
        if (lower && !alignedForStair(player.getPos(), stairHeading, landing)) {
            // Line up while still on the upper block. Vanilla sneak prevents
            // stepping down at all, even if the abyss is beside the route.
            Vec3d center = Vec3d.ofBottomCenter(landing);
            boolean alongX = stairHeading.getOffsetX() != 0;
            motor.moveToward(new Vec3d(alongX ? player.getX() : center.x, player.getY(),
                alongX ? center.z : player.getZ()), false, false, true, false);
        } else if (lower) {
            motor.moveToLanding(landing);
        } else {
            motor.moveToward(Vec3d.ofBottomCenter(landing), false, false, Pathfinder.besideCliff(perception, landing), true);
        }
        return RunStatus.RUNNING;
    }

    static boolean alignedForStair(Vec3d pos, Direction heading, BlockPos landing) {
        return Math.abs(heading.getOffsetX() == 0 ? pos.x - landing.getX() - .5 : pos.z - landing.getZ() - .5) <= .18;
    }

    static BlockPos stairLanding(BlockPos target, BlockState support, Function<BlockPos, BlockState> observed) {
        for (int extra = 0; extra <= 2; extra++) {
            if (support == null || !support.getFluidState().isEmpty() || Perception.isHazardBlock(support)) return null;
            if (Perception.isSolidSupport(support)) return target;
            if (extra == 2 || !Perception.isPassable(support)) break;
            target = target.down();
            support = observed.apply(target.down());
        }
        return null;
    }

    static boolean canPrepareStep(BlockPos step, BlockState face, Function<BlockPos, BlockState> observed) {
        // Rock may continue under this cut. Do not query through it or assume
        // the same thing about open air. The exposed floor is checked before walking.
        BlockState floor = observed.apply(step.down());
        return floor == null ? Perception.isSolidSupport(face) : stairLanding(step, floor, observed) != null;
    }

    record StairChoice(BlockPos step, Direction heading, BlockState missing) {}

    record StairView(Function<BlockPos, BlockState> local, Perception sight, Inventory gear) {
        static int topY(BlockPos feet, BlockPos step) {
            return Math.max(feet.getY(), step.getY()) + 1;
        }

        boolean canStage(StairChoice choice, boolean attempted) {
            return !attempted && choice.missing() != null && inPack(choice.missing());
        }

        private boolean inPack(BlockState state) {
            for (int i = 9; i < Math.min(gear.size(), 36); i++) {
                if (gear.getStack(i).isSuitableFor(state)) return true;
            }
            return false;
        }

        BlockState missingTool(BlockPos feet, BlockPos step) {
            for (int y = topY(feet, step); y >= step.getY(); y--) {
                BlockPos pos = step.withY(y);
                BlockState state = local.apply(pos);
                if (!HeldMining.needsHarvest(state)) continue;
                boolean ready = false;
                for (int i = 0; i < 9 && !ready; i++) {
                    ready = HeldMining.permits(state, gear.getStack(i), HeldMining.Purpose.ORDINARY, feet, pos);
                }
                if (!ready) return state;
            }
            return null;
        }

        private boolean safe(BlockPos feet, BlockPos step) {
            if (step.getY() < feet.getY()) {
                if (!canPrepareStep(step, local.apply(step), sight::getObserved)) return false;
            } else if (!Perception.isSolidSupport(local.apply(step.down()))) return false;
            for (int y = topY(feet, step); y >= step.getY(); y--) {
                var pos = step.withY(y);
                var state = local.apply(pos);
                if (Perception.isUnbreakable(state) || Perception.isHazardBlock(state) || !state.getFluidState().isEmpty()
                        || sight.isNearKnownLava(pos.getX(), y, pos.getZ())) return false;
            }
            return true;
        }

        StairChoice choose(BlockPos feet, Direction heading, Set<BlockPos> blocked, BlockPos drop, int targetY) {
            Direction[] order = {heading, heading.rotateYClockwise(), heading.rotateYCounterclockwise(), heading.getOpposite()};
            BlockState missing = null;
            // Exhaust descending routes before considering a level switchback.
            for (int depth = 1; depth >= 0; depth--) {
                for (Direction dir : order) {
                    BlockPos step = feet.offset(dir).down(depth);
                    if (blocked.contains(step) || depth > 0 && drop != null && step.getX() == drop.getX()
                            && step.getZ() == drop.getZ() && step.getY() > targetY + 2) continue;
                    if (!safe(feet, step)) continue;
                    var needed = missingTool(feet, step);
                    if (needed == null) return new StairChoice(step, dir, null);
                    if (missing == null || !inPack(missing) && inPack(needed)) missing = needed;
                }
            }
            return new StairChoice(null, heading, missing);
        }
    }

    private BlockPos findSafeFloorExit(ClientPlayerEntity player, ClientWorld world, int floorY) {
        BlockPos feet = player.getBlockPos();
        for (Direction d : Direction.Type.HORIZONTAL) {
            BlockPos adj = feet.offset(d);
            if (!Perception.isPassable(world.getBlockState(adj)) || !Perception.isPassable(world.getBlockState(adj.up()))) continue;
            BlockPos land = stairLanding(adj, world.getBlockState(adj.down()), perception::getObserved);
            if (land != null && land.getY() <= floorY + 1
                    && !perception.isNearKnownLava(land.getX(), land.getY(), land.getZ())) return land;
        }
        return null;
    }

    // ===================== METHOD 5: EDGE BLOCK-PLACEMENT / STEPPED SHELF DESCENT =====================

    private void initEdgeBlocks(ClientPlayerEntity player, ClientWorld world, Overlook ov) {
        edgeDir = ov != null ? ov.dropDir() : Direction.fromHorizontalDegrees(player.getYaw());
        edgeTargetBlock = null;
        edgeStepTicks = 0;
        edgeDescendDepth = 0;
        failedEdgeTargets.clear();
    }

    private RunStatus tickEdgePlaceStep(ClientPlayerEntity player, ClientWorld world) {
        statusText = "descending via edge block placement";
        BlockPos feet = player.getBlockPos();

        // Done once we reach target floor Y (on solid ground!)
        if (feet.getY() <= targetFloorY + 1 && player.isOnGround()
                && !perception.isNearKnownLava(feet.getX(), feet.getY(), feet.getZ())) {
            descentCompletedEver = true;
            clearActive();
            return RunStatus.COMPLETED;
        }

        // Ensure scaffold blocks in hotbar (preferring disposable dirt/granite/andesite before cobblestone)!
        if (motor.findHotbarScaffold() < 0) {
            if (!ensureItemInHotbar(player, st -> !st.isEmpty() && Motor.scaffoldDisposableRank(st.getItem()) < 20)
                    && !ensureItemInHotbar(player, SafeDescent::isScaffoldStack)) {
                if (TaskRunner.scaffoldCount(player) <= 0) {
                    // Out of scaffolds: if already descended onto a lower shelf, complete cleanly!
                    if (feet.getY() <= startY - 3 && player.isOnGround()) {
                        descentCompletedEver = true;
                        clearActive();
                        return RunStatus.COMPLETED;
                    }
                    clearActive();
                    return RunStatus.FAILED;
                }
                return RunStatus.RUNNING;
            }
        }
        int scafSlot = motor.findHotbarScaffold();
        if (scafSlot < 0) {
            clearActive();
            return RunStatus.FAILED;
        }

        // 1. Check if there is an immediate safe step-down (1..3 blocks drop onto observed dry solid ledge) right next to us!
        // Note: do NOT hold sneak when stepping off onto a verified safe lower shelf (vanilla sneak blocks stepping off edges!)
        BlockPos safeStepDown = findSafeStepDownLedge(player, world, feet, targetFloorY);
        if (safeStepDown != null && edgeTargetBlock == null) {
            double horiz = Math.hypot(player.getX() - (safeStepDown.getX() + 0.5), player.getZ() - (safeStepDown.getZ() + 0.5));
            motor.moveToLanding(safeStepDown);
            statusText = "stepping down onto lower ledge";
            if (horiz < 0.45 && Math.abs(player.getY() - safeStepDown.getY()) <= 0.6) {
                edgeDescendDepth = startY - player.getBlockY();
            }
            return RunStatus.RUNNING;
        }

        // 1b. If not yet at the drop edge (the next cell along edgeDir has solid dry ground), walk cleanly to the brink!
        if (edgeTargetBlock == null && edgeDir != null) {
            BlockPos ahead = feet.offset(edgeDir);
            if (Perception.isPassable(world.getBlockState(ahead))
                    && Perception.isPassable(world.getBlockState(ahead.up()))
                    && Perception.isSolidSupport(world.getBlockState(ahead.down()))
                    && !perception.isNearKnownLava(ahead.getX(), ahead.getY(), ahead.getZ())) {
                motor.moveToward(Vec3d.ofBottomCenter(ahead), false, false, true, true);
                statusText = "advancing along ledge to next edge";
                return RunStatus.RUNNING;
            }
        }

        // 2. Plan next edge block to place:
        //    Priority A: Bridge 1 block horizontally at feet.down() toward a lower observed shelf/ledge across a chasm!
        //    Priority B: A protruding step-block against an adjacent vertical wall 2 blocks below feet (wall-side descending shelf!)
        if (edgeTargetBlock == null) {
            edgeTargetBlock = findNextBridgePlacement(player, world, feet);
            edgeStepTicks = 0;
            if (edgeTargetBlock == null) {
                edgeTargetBlock = findNextDescendingShelfPlacement(player, world, feet);
            }
            if (edgeTargetBlock == null) {
                if (feet.getY() <= targetFloorY + 2 && player.isOnGround()) {
                    descentCompletedEver = true;
                    clearActive();
                    return RunStatus.COMPLETED;
                }
                clearActive();
                return RunStatus.FAILED;
            }
        }

        edgeStepTicks++;
        if (edgeStepTicks > 45) {
            failedEdgeTargets.add(edgeTargetBlock.toImmutable());
            edgeTargetBlock = null;
            edgeStepTicks = 0;
            return RunStatus.RUNNING;
        }

        // If the target block is already solid (just placed!), step carefully onto it!
        BlockState curSt = world.getBlockState(edgeTargetBlock);
        if (Perception.isSolidSupport(curSt)) {
            BlockPos standOn = edgeTargetBlock.up();
            double horiz = Math.hypot(player.getX() - (standOn.getX() + 0.5), player.getZ() - (standOn.getZ() + 0.5));
            if (horiz <= 0.46 && Math.abs(player.getY() - standOn.getY()) <= 0.6 && player.isOnGround()) {
                edgeTargetBlock = null;
                edgeStepTicks = 0;
                return RunStatus.RUNNING;
            }
            // Vanilla sneak refuses to walk off an edge: only sneak for same-level bridge steps,
            // never when the placed shelf sits below our feet (that would stall until timeout).
            boolean stepDown = standOn.getY() < feet.getY();
            if (stepDown) motor.moveToLanding(standOn);
            else motor.moveToward(Vec3d.ofBottomCenter(standOn), false, false, true, true);
            statusText = "stepping onto placed shelf block";
            return RunStatus.RUNNING;
        }

        // Sneak carefully toward the edge closest to edgeTargetBlock so we have clear line of sight to the support face!
        Motor.PlacementHit hit = findEdgePlacementHit(player, world, edgeTargetBlock);
        if (hit != null) {
            motor.requestSneak();
            if (motor.placeBlockAgainst(hit.support(), hit.face(), hit.point(), scafSlot)) {
                edgeBlocksPlaced++;
                perception.recordObserved(edgeTargetBlock, world.getBlockState(edgeTargetBlock), false);
            }
            statusText = "placing edge step block";
            return RunStatus.RUNNING;
        }

        // Lean carefully toward edgeTargetBlock while sneaking (vanilla sneak stops us from falling off!)
        // Aim at the side face of our standing floor block (feet.down()) so crosshair settles right on the bridge anchor!
        Vec3d edgeLean = Vec3d.ofBottomCenter(feet).lerp(Vec3d.ofBottomCenter(edgeTargetBlock.up()), 0.72);
        motor.moveToward(edgeLean, false, false, true, false);
        Vec3d sideAnchor = Vec3d.ofCenter(feet.down()).lerp(Vec3d.ofCenter(edgeTargetBlock), 0.48);
        motor.lookAtPoint(sideAnchor, Motor.LookMode.FINE);
        statusText = "sneaking to ledge edge";
        return RunStatus.RUNNING;
    }

    /** Finds an adjacent 1..3 block drop onto solid safe ground that moves us closer to targetFloorY. */
    private BlockPos findSafeStepDownLedge(ClientPlayerEntity player, ClientWorld world, BlockPos feet, int floorY) {
        BlockPos best = null;
        int bestY = feet.getY();
        for (Direction d : Direction.Type.HORIZONTAL) {
            BlockPos adj = feet.offset(d);
            if (!Perception.isPassable(world.getBlockState(adj)) || !Perception.isPassable(world.getBlockState(adj.up()))) continue;
            for (int drop = 1; drop <= 3; drop++) {
                BlockPos land = adj.down(drop);
                BlockState at = world.getBlockState(land);
                BlockState below = world.getBlockState(land.down());
                if (Perception.isHazardBlock(at) || Perception.isHazardBlock(below)) break;
                if (!Perception.isPassable(at)) break;
                if (Perception.isSolidSupport(below)) {
                    if (land.getY() >= floorY - 1 && land.getY() < bestY) {
                        bestY = land.getY();
                        best = land;
                    }
                    break;
                }
            }
        }
        return best;
    }

    /**
     * Finds a valid air cell 2..3 blocks below feet (adjacent horizontally to feet) that has
     * a solid vertical wall face right beside it so we can place a protruding descending step block!
     */
    private BlockPos findNextDescendingShelfPlacement(ClientPlayerEntity player, ClientWorld world, BlockPos feet) {
        // Check drop cells 1 step horizontally from feet, at y = feet.Y - 3 (drop 2) or feet.Y - 2 (drop 1)
        Direction[] dirs = {edgeDir, edgeDir.rotateYClockwise(), edgeDir.rotateYCounterclockwise(), edgeDir.getOpposite()};
        for (int dropFloorOffset : new int[]{3, 2}) {
            for (Direction d : dirs) {
                BlockPos col = feet.offset(d);
                // Column from feet down to target shelf must be passable (headroom!)
                if (!Perception.isPassable(world.getBlockState(col)) || !Perception.isPassable(world.getBlockState(col.up()))) continue;
                BlockPos shelfPos = col.down(dropFloorOffset);
                if (failedEdgeTargets.contains(shelfPos)) continue;
                if (shelfPos.getY() < targetFloorY - 1) continue;
                if (!world.getBlockState(shelfPos).isAir() && !world.getBlockState(shelfPos).isReplaceable()) continue;
                if (!Perception.isPassable(world.getBlockState(shelfPos.up()))) continue;
                if (dropFloorOffset == 3 && !Perception.isPassable(world.getBlockState(shelfPos.up(2)))) continue;
                if (perception.isNearKnownLava(shelfPos.getX(), shelfPos.getY(), shelfPos.getZ())) continue;

                // Must have at least one solid horizontal neighbor (cliff wall face!) to attach the shelf block onto
                boolean hasWallAnchor = false;
                for (Direction wd : Direction.Type.HORIZONTAL) {
                    if (Perception.isSolidSupport(world.getBlockState(shelfPos.offset(wd)))) {
                        hasWallAnchor = true;
                        break;
                    }
                }
                if (hasWallAnchor) return shelfPos;
            }
        }
        return null;
    }

    /** Finds a horizontal bridge block at (feet + dir, feet.Y - 1) leading toward an observed lower shelf! */
    private BlockPos findNextBridgePlacement(ClientPlayerEntity player, ClientWorld world, BlockPos feet) {
        Direction bestDir = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Direction d : Direction.Type.HORIZONTAL) {
            BlockPos next = feet.offset(d);
            BlockPos underNext = next.down();
            if (failedEdgeTargets.contains(underNext)) continue;
            if (!Perception.isPassable(world.getBlockState(next)) || !Perception.isPassable(world.getBlockState(next.up()))) continue;
            if (!world.getBlockState(underNext).isAir() && !world.getBlockState(underNext).isReplaceable()) continue;
            if (perception.isNearKnownLava(underNext.getX(), underNext.getY(), underNext.getZ())) continue;

            // Score higher if a lower observed shelf (1..3 blocks down) lies within 2..6 blocks in this direction!
            double score = d == edgeDir ? 2.0 : 0.0;
            for (int dist = 2; dist <= 6; dist++) {
                BlockPos probe = feet.offset(d, dist);
                for (int dy = -1; dy >= -4; dy--) {
                    BlockState st = perception.getObserved(probe.getX(), feet.getY() + dy, probe.getZ());
                    if (st != null && Perception.isSolidSupport(st)) {
                        score += 15.0 - dist * 1.5;
                        break;
                    }
                }
            }
            if (score > bestScore) {
                bestScore = score;
                bestDir = d;
            }
        }
        if (bestDir != null) {
            edgeDir = bestDir;
            return feet.offset(bestDir).down();
        }
        return null;
    }

    /** Enhanced edge placement finder that checks upper side-face points for smooth sneak-bridging. */
    private Motor.PlacementHit findEdgePlacementHit(ClientPlayerEntity player, ClientWorld world, BlockPos placePos) {
        Motor.PlacementHit std = motor.findPlacementHit(placePos, false);
        if (std != null) return std;

        Vec3d eye = player.getEyePos();
        Box blockBox = new Box(placePos);
        if (player.getBoundingBox().intersects(blockBox)) return null;

        Direction[] order = {Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN, Direction.UP};
        double[][] uvs = {{0.5, 0.85}, {0.5, 0.72}, {0.35, 0.82}, {0.65, 0.82}, {0.5, 0.5}};
        for (Direction dir : order) {
            BlockPos support = placePos.offset(dir);
            BlockState st = world.getBlockState(support);
            if (st.isAir() || !st.getFluidState().isEmpty() || st.isReplaceable()) continue;
            Direction clickFace = dir.getOpposite();
            for (double[] uv : uvs) {
                Vec3d pt = pointOnFace(support, clickFace, uv[0], uv[1]);
                if (eye.squaredDistanceTo(pt) > Motor.REACH_SQ) continue;
                Vec3d end = eye.add(pt.subtract(eye).multiply(1.03));
                BlockHitResult hit = world.raycast(new RaycastContext(eye, end,
                    RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, player));
                if (hit.getType() == HitResult.Type.BLOCK
                        && hit.getBlockPos().equals(support)
                        && hit.getSide() == clickFace) {
                    return new Motor.PlacementHit(support, clickFace, pt);
                }
            }
        }
        return null;
    }

    // ===================== METHOD 6: HAZARD REFUSAL & AVOIDANCE =====================

    private RunStatus tickAvoidRetreat(ClientPlayerEntity player, ClientWorld world) {
        statusText = "refusing unsafe drop (" + (refusedHazard.isEmpty() ? "avoid" : refusedHazard) + ")";
        if (activeOverlook != null) {
            Direction back = activeOverlook.dropDir().getOpposite();
            BlockPos safeBack = activeOverlook.takeoffPos().offset(back, 2);
            if (!Perception.isSolidSupport(world.getBlockState(safeBack.down()))) {
                safeBack = activeOverlook.takeoffPos().offset(back);
            }
            double dist = Math.hypot(player.getX() - (safeBack.getX() + 0.5), player.getZ() - (safeBack.getZ() + 0.5));
            if (dist > 0.55 && phaseTicks < 45) {
                motor.moveToward(Vec3d.ofBottomCenter(safeBack), false, false, true, false);
                // Keep glancing back toward the refused drop so footage clearly shows awareness!
                motor.lookAtPoint(Vec3d.ofCenter(activeOverlook.dropCol()).add(0, -4.0, 0), Motor.LookMode.NORMAL);
                return RunStatus.RUNNING;
            }
            // Optional safety curb block at the lava-facing lip if carrying scaffolds!
            int scaf = motor.findHotbarScaffold();
            BlockPos curbPos = activeOverlook.takeoffPos();
            if (scaf >= 0 && phaseTicks < 75 && dist <= 0.9
                    && !player.getBoundingBox().intersects(new Box(curbPos))
                    && world.getBlockState(curbPos).isAir()
                    && Perception.isSolidSupport(world.getBlockState(curbPos.down()))) {
                if (motor.placeBlockAt(curbPos, scaf)) {
                    edgeBlocksPlaced++;
                }
                return RunStatus.RUNNING;
            }
        }

        if (phaseTicks >= 20) {
            clearActive();
            return RunStatus.REFUSED;
        }
        return RunStatus.RUNNING;
    }

    // ===================== OVERLOOK SCANNER (STRICTLY OBSERVED GEOMETRY!) =====================

    /**
     * Scans walkable edges around the player (radius 0..4) using ONLY Perception.getObserved(...).
     * Never reads unobserved world chunks!
     */
    Overlook scanOverlook(ClientPlayerEntity player, ClientWorld world, int hintDx, int hintDz) {
        BlockPos feet = player.getBlockPos();
        Overlook best = null;
        double bestScore = Double.NEGATIVE_INFINITY;

        for (int dx = -4; dx <= 4; dx++) {
            for (int dz = -4; dz <= 4; dz++) {
                if (dx * dx + dz * dz > 20) continue;
                BlockPos takeoff = feet.add(dx, 0, dz);
                BlockState tfFeet = perception.getObserved(takeoff);
                BlockState tfHead = perception.getObserved(takeoff.up());
                BlockState tfBelow = perception.getObserved(takeoff.down());
                if (tfFeet == null || tfHead == null || tfBelow == null) continue;
                if (!Perception.isPassable(tfFeet) || !Perception.isPassable(tfHead) || !Perception.isSolidSupport(tfBelow)) {
                    continue;
                }

                for (Direction dir : Direction.Type.HORIZONTAL) {
                    BlockPos dropCol = takeoff.offset(dir);
                    BlockState dFeet = perception.getObserved(dropCol);
                    BlockState dHead = perception.getObserved(dropCol.up());
                    if (dFeet == null || dHead == null || !Perception.isPassable(dFeet) || !Perception.isPassable(dHead)) {
                        continue;
                    }
                    // Check at least 4 blocks of open air below dropCol (sharp drop > 3 blocks!)
                    BlockState d1 = perception.getObserved(dropCol.down(1));
                    BlockState d2 = perception.getObserved(dropCol.down(2));
                    BlockState d3 = perception.getObserved(dropCol.down(3));
                    BlockState d4 = perception.getObserved(dropCol.down(4));
                    if (isSolidOrFluid(d1) || isSolidOrFluid(d2) || isSolidOrFluid(d3)) continue;
                    // Need at least 2 observed air cells down the drop to know it's a real cliff
                    if (d1 == null && d2 == null) continue;
                    if (isSolidOrFluid(d4)) continue;

                    // Trace down the observed drop & landing fan (forward 1..6 blocks along dropDir,
                    // strictly using Perception.getObserved — because standing at a cliff brink naturally
                    // sees the cavern floor 2..6 blocks out past the lip edge!).
                    int landingY = Integer.MIN_VALUE;
                    boolean floorObserved = false;
                    LandingSurface surface = LandingSurface.UNSEEN;
                    boolean landingLava = false;
                    boolean landingHazard = false;
                    int deepestAir = 4;

                    // First check direct vertical drop column & forward landing fan (fwd = 0..4 from dropCol)
                    for (int dy = 1; dy <= 48; dy++) {
                        int py = takeoff.getY() - dy;
                        BlockState st = perception.getObserved(dropCol.getX(), py, dropCol.getZ());
                        if (st != null && Perception.isPassable(st)) {
                            deepestAir = Math.max(deepestAir, dy);
                        }
                        // Probe forward landing zone along dropDir (where a player peeking/jumping sees the floor!)
                        BlockState foundSurface = null;
                        for (int fwd = 0; fwd <= 5; fwd++) {
                            int fx = dropCol.getX() + dir.getOffsetX() * fwd;
                            int fz = dropCol.getZ() + dir.getOffsetZ() * fwd;
                            BlockState cand = perception.getObserved(fx, py, fz);
                            if (cand == null) continue;
                            if (cand.getFluidState().isIn(FluidTags.LAVA)) {
                                foundSurface = cand;
                                break;
                            }
                            if (foundSurface == null && (Perception.isHazardBlock(cand)
                                    || cand.getFluidState().isIn(FluidTags.WATER)
                                    || Perception.isSolidSupport(cand))) {
                                // Only treat forward solid floor as landing if space directly above it is observed air
                                // (ignores overhanging ledges/walls near the top!)
                                if (dy >= 4) {
                                    BlockState above1 = perception.getObserved(fx, py + 1, fz);
                                    if (above1 == null || Perception.isPassable(above1)) {
                                        foundSurface = cand;
                                    }
                                }
                            }
                        }
                        if (foundSurface == null) continue;
                        if (foundSurface.getFluidState().isIn(FluidTags.LAVA)) {
                            floorObserved = true;
                            landingY = py + 1;
                            surface = LandingSurface.LAVA;
                            landingLava = true;
                            break;
                        }
                        if (Perception.isHazardBlock(foundSurface)) {
                            floorObserved = true;
                            landingY = py + 1;
                            surface = LandingSurface.HAZARD;
                            landingHazard = true;
                            break;
                        }
                        if (foundSurface.getFluidState().isIn(FluidTags.WATER)) {
                            floorObserved = true;
                            landingY = py + 1;
                            surface = LandingSurface.WATER;
                            break;
                        }
                        if (Perception.isSolidSupport(foundSurface)) {
                            floorObserved = true;
                            landingY = py + 1;
                            surface = LandingSurface.DRY_SOLID;
                            break;
                        }
                    }

                    int depth = floorObserved ? (takeoff.getY() - landingY) : deepestAir;
                    if (depth <= 3) continue;

                    // Check observed lava anywhere in the cavern pit basin directly below the overlook (fwd 0..7, lat -2..+2)!
                    if (!landingLava) {
                        Direction lat = dir.rotateYClockwise();
                        for (int fwd = 0; fwd <= 7 && !landingLava; fwd++) {
                            for (int l = -2; l <= 2 && !landingLava; l++) {
                                int bx = dropCol.getX() + dir.getOffsetX() * fwd + lat.getOffsetX() * l;
                                int bz = dropCol.getZ() + dir.getOffsetZ() * fwd + lat.getOffsetZ() * l;
                                for (int dy = 4; dy <= 42; dy++) {
                                    BlockState s = perception.getObserved(bx, takeoff.getY() - dy, bz);
                                    if (s == null) continue;
                                    if (s.getFluidState().isIn(FluidTags.LAVA)) {
                                        landingLava = true;
                                        floorObserved = true;
                                        landingY = takeoff.getY() - dy + 1;
                                        depth = takeoff.getY() - landingY;
                                        surface = LandingSurface.LAVA;
                                        break;
                                    }
                                    if (Perception.isSolidSupport(s)) break;
                                }
                            }
                        }
                    }

                    // Count visible hostiles near landing!
                    int landingHostiles = 0;
                    if (floorObserved) {
                        Vec3d landCenter = new Vec3d(dropCol.getX() + 0.5, landingY + 0.5, dropCol.getZ() + 0.5);
                        for (LivingEntity mob : perception.visibleHostiles()) {
                            if (mob.getPos().squaredDistanceTo(landCenter) <= 7.0 * 7.0) {
                                landingHostiles++;
                            }
                        }
                    }

                    // Detect flanking cliff wall (solid wall beside takeoffPos suitable for cliff-stair carving)
                    Direction cliffWallDir = findCliffWallDir(takeoff, dir);

                    // Detect stepped shelf across gap or along cliff wall (suitable for edge block placement)
                    BlockPos shelf = findObservedSteppedShelf(takeoff, dir);

                    // Score overlook: prefer closest to player, aligned with hint/gaze, and observed floor
                    double dist = Math.hypot(dx, dz);
                    double align = 0.0;
                    if (hintDx != 0 || hintDz != 0) {
                        double hl = Math.hypot(hintDx, hintDz);
                        align = (dir.getOffsetX() * hintDx + dir.getOffsetZ() * hintDz) / hl * 3.0;
                    } else {
                        Vec3d look = player.getRotationVec(1.0f);
                        align = (dir.getOffsetX() * look.x + dir.getOffsetZ() * look.z) * 2.5;
                    }
                    double score = -dist * 2.2 + align + (floorObserved ? 4.0 : 0.0) + Math.min(depth, 24) * 0.15;
                    if (score > bestScore) {
                        bestScore = score;
                        best = new Overlook(takeoff, dir, dropCol, landingY, depth, floorObserved,
                            surface, landingLava, landingHazard, landingHostiles, cliffWallDir, shelf, shelf != null);
                    }
                }
            }
        }
        return best;
    }

    private boolean isLandingLavaObserved(BlockPos dropCol, int landingY) {
        if (landingY == Integer.MIN_VALUE) return false;
        for (int dx = -2; dx <= 2; dx++) {
            for (int dz = -2; dz <= 2; dz++) {
                for (int dy = -1; dy <= 0; dy++) {
                    BlockState st = perception.getObserved(dropCol.getX() + dx, landingY + dy, dropCol.getZ() + dz);
                    if (st != null && st.getFluidState().isIn(FluidTags.LAVA)) return true;
                }
            }
        }
        return false;
    }

    private Direction findCliffWallDir(BlockPos takeoff, Direction dropDir) {
        Direction[] cands = {dropDir.rotateYClockwise(), dropDir.rotateYCounterclockwise(), dropDir.getOpposite()};
        for (Direction d : cands) {
            BlockPos wall1 = takeoff.offset(d);
            BlockState atFeet = perception.getObserved(wall1);
            BlockState below = perception.getObserved(wall1.down());
            BlockState below2 = perception.getObserved(wall1.down(2));
            if (Perception.isSolidSupport(atFeet) || (Perception.isSolidSupport(below) && Perception.isSolidSupport(below2))) {
                return d;
            }
        }
        return null;
    }

    private BlockPos findObservedSteppedShelf(BlockPos takeoff, Direction dropDir) {
        for (int dist = 2; dist <= 6; dist++) {
            BlockPos col = takeoff.offset(dropDir, dist);
            for (int dy = 1; dy <= 5; dy++) {
                BlockState below = perception.getObserved(col.getX(), takeoff.getY() - dy - 1, col.getZ());
                BlockState feet = perception.getObserved(col.getX(), takeoff.getY() - dy, col.getZ());
                if (below != null && Perception.isSolidSupport(below)
                        && (feet == null || Perception.isPassable(feet))) {
                    return new BlockPos(col.getX(), takeoff.getY() - dy, col.getZ());
                }
            }
        }
        return null;
    }

    private Direction findBestCliffDigHeading(ClientPlayerEntity player, ClientWorld world, Direction avoidDropDir) {
        BlockPos feet = player.getBlockPos();
        for (Direction d : Direction.Type.HORIZONTAL) {
            if (d == avoidDropDir) continue;
            BlockPos adj = feet.offset(d);
            if (Perception.isSolidSupport(world.getBlockState(adj)) || Perception.isSolidSupport(world.getBlockState(adj.down()))) {
                return d;
            }
        }
        return avoidDropDir != null ? avoidDropDir.getOpposite() : Direction.NORTH;
    }

    static boolean canLaunchWithWater(boolean ultrawarm, int waterSlot) {
        return !ultrawarm && waterSlot >= 0 && waterSlot < 9;
    }

    private static int usableWaterBuckets(ClientPlayerEntity player) {
        if (player.getWorld().getDimension().ultrawarm()) return 0;
        int buckets = 0;
        for (int i = 0; i < 36; i++) {
            if (player.getInventory().getStack(i).isOf(Items.WATER_BUCKET)) buckets++;
        }
        return buckets;
    }

    AssessmentInput buildInput(ClientPlayerEntity player, Overlook ov, boolean wantDescend) {
        int waterBuckets = usableWaterBuckets(player);
        return new AssessmentInput(
            ov.dropDepth(),
            ov.floorObserved(),
            ov.landingLava(),
            ov.landingHazard(),
            ov.landingSurface() == LandingSurface.WATER,
            ov.landingSurface() == LandingSurface.DRY_SOLID,
            ov.landingHostiles(),
            ov.cliffWallDir() != null,
            ov.hasSteppedShelf(),
            waterBuckets > 0,
            countBoats(player) > 0 && BoatDrop.clear(ov, perception::getObserved),
            canCraftBoat(player),
            hasAnyPickaxe(player),
            TaskRunner.scaffoldCount(player),
            player.getHealth(),
            wantDescend,
            waterBuckets
        );
    }

    // ===================== HELPERS =====================

    private void setPhase(Phase next) {
        this.phase = next;
        this.phaseTicks = 0;
    }

    private boolean ensureItemInHotbar(ClientPlayerEntity player, java.util.function.Predicate<ItemStack> pred) {
        for (int i = 0; i < 9; i++) {
            if (pred.test(player.getInventory().getStack(i))) return true;
        }
        for (int i = 9; i < 36; i++) {
            if (pred.test(player.getInventory().getStack(i))) {
                gui.startHotbarSwap(pred);
                return false;
            }
        }
        return false;
    }

    private BlockHitResult raycastPlayerLook(ClientPlayerEntity player, ClientWorld world, double range,
                                             RaycastContext.FluidHandling fluid) {
        Vec3d eye = player.getEyePos();
        Vec3d end = eye.add(player.getRotationVec(1.0f).multiply(range));
        return world.raycast(new RaycastContext(eye, end, RaycastContext.ShapeType.OUTLINE, fluid, player));
    }

    private BlockPos findAdjacentDryFloor(BlockPos feet) {
        for (Direction direction : Direction.Type.HORIZONTAL) {
            BlockPos cand = feet.offset(direction);
            BlockState f = perception.getObserved(cand);
            BlockState h = perception.getObserved(cand.up());
            if (f != null && f.isAir() && h != null && h.isAir()
                    && Perception.isSolidSupport(perception.getObserved(cand.down()))
                    && !perception.isNearKnownLava(cand.getX(), cand.getY(), cand.getZ())) return cand;
        }
        return null;
    }

    private AbstractBoatEntity getTrackedBoat(ClientWorld world) {
        if (placedBoatEntityId >= 0) {
            Entity e = world.getEntityById(placedBoatEntityId);
            if (e instanceof AbstractBoatEntity b && b.isAlive()) return b;
        }
        return null;
    }

    private ItemEntity findNearbyBoatDrop(ClientPlayerEntity player, ClientWorld world, double radius) {
        ItemEntity best = null;
        double bestSq = radius * radius;
        for (Entity e : world.getEntities()) {
            if (e instanceof ItemEntity item && item.isAlive() && isBoatStack(item.getStack())) {
                double sq = item.squaredDistanceTo(player);
                if (sq < bestSq) {
                    bestSq = sq;
                    best = item;
                }
            }
        }
        return best;
    }

    static boolean isBoatStack(ItemStack st) {
        return !st.isEmpty() && st.getItem() instanceof BoatItem;
    }

    static boolean isScaffoldStack(ItemStack st) {
        return !st.isEmpty() && Motor.isScaffoldItem(st.getItem());
    }

    static int countBoats(ClientPlayerEntity player) {
        int total = 0;
        var inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.getStack(i);
            if (isBoatStack(st)) total += st.getCount();
        }
        return total;
    }

    static boolean canCraftBoat(ClientPlayerEntity player) {
        return GuiHands.countPlanks(player) >= 5 || GuiHands.countLogs(player) >= 2;
    }

    private static boolean hasAnyPickaxe(ClientPlayerEntity player) {
        return TaskRunner.hasAnyPickaxe(player);
    }

    private static boolean isSolidOrFluid(BlockState st) {
        return st != null && (!Perception.isPassable(st) || !st.getFluidState().isEmpty());
    }

    private static float dirToYaw(Direction dir) {
        return switch (dir) {
            case SOUTH -> 0f;
            case WEST -> 90f;
            case NORTH -> 180f;
            case EAST -> -90f;
            default -> 0f;
        };
    }

    private static Vec3d pointOnFace(BlockPos pos, Direction face, double u, double v) {
        double x = pos.getX(), y = pos.getY(), z = pos.getZ(), eps = 0.01;
        return switch (face) {
            case DOWN -> new Vec3d(x + u, y + eps, z + v);
            case UP -> new Vec3d(x + u, y + 1.0 - eps, z + v);
            case NORTH -> new Vec3d(x + u, y + v, z + eps);
            case SOUTH -> new Vec3d(x + u, y + v, z + 1.0 - eps);
            case WEST -> new Vec3d(x + eps, y + v, z + u);
            case EAST -> new Vec3d(x + 1.0 - eps, y + v, z + u);
        };
    }
}
