package io.gameharness.survival;

import io.gameharness.survival.PortalExchange.Use;
import io.gameharness.survival.PortalWorksite.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.NetherPortalBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/**
 * Local execution of a requested portal build. The compact shore cast shares its
 * upper mold and ignition with a freestanding bucket cast and a mined frame.
 */
final class PortalCaster {
    enum RunStatus { RUNNING, COMPLETED, FAILED }

    enum Stage {
        IDLE,
        SCAN_SITE,
        APPROACH_SITE,
        CHECK_SUPPLY,
        CLEAR_BANK,
        PREPARE_DRY,
        PLACE_FRAME, RECOVER_FRAME_WATER,
        OPEN_MOLD_LEFT, POUR_MOLD_LEFT, OPEN_MOLD_RIGHT, POUR_MOLD_RIGHT,
        // A shallow edge uses one divider to form both feet and the pool-side pad.
        PLACE_DIVIDER, WET_BASE, WAIT_NEAR_FOOT, OPEN_DIVIDER, WAIT_FAR_FOOT,
        // Irregular banks can require two independent pockets.
        MINE_FOOT0_PIT,
        WATER_FOOT0,
        WAIT_FOOT0,
        RECLAIM_FOOT0,
        MINE_FOOT1_PIT,
        WATER_FOOT1,
        WAIT_FOOT1,
        RECLAIM_FOOT1,
        // Enclosed threshold.
        PLACE_S1,
        PLACE_S2,
        MINE_S1,
        WATER_BACK1,
        WAIT_BACK1,
        RECLAIM_BACK1,
        MINE_S2,
        WATER_BACK2,
        WAIT_BACK2,
        RECLAIM_BACK2,
        MINE_TRENCH,
        WATER_TRENCH,
        CAST_BASE,
        RECLAIM_TRENCH,
        WATERFALL_SUPPORTS, CROSS_THRESHOLD, FEED_WATERFALL, CAST_WATERFALL, RECOVER_WATERFALL,
        // Finish only after the field has drained and the frame is intact.
        DRAIN_INTERIOR,
        IGNITE,
        ENTER_PORTAL
    }

    /** Pure block probe used by unit-testable ShoreSite planning. */
    interface CellProbe {
        boolean isStillLava(BlockPos pos);
        boolean isSolid(BlockPos pos);
        default BlockState observed(BlockPos pos) { return null; }
        default boolean exposedDrop(BlockPos from, BlockPos to) {
            for (var feet : List.of(from, to)) {
                for (var side : Direction.Type.HORIZONTAL) {
                    var p = feet.offset(side);
                    for (int i = 0; i <= 8; i++, p = p.down()) {
                        if (isStillLava(p)) return true;
                        if (!isWalkableSpace(p)) break;
                    }
                }
            }
            return false;
        }
        default boolean isGuideSupport(BlockPos pos) { return isSolid(pos); }
        boolean isPassableAir(BlockPos pos);
        default boolean isWalkableSpace(BlockPos pos) { return isPassableAir(pos); }
        default boolean isClearableDryBlock(BlockPos pos) { return false; }
        default boolean unknown(BlockPos pos) { return false; }
        default boolean isSubsurfaceFloorOrLava(BlockPos pos) { return isSolid(pos) || isStillLava(pos); }
    }

    /**
     * Cardinal geometry shared by the bank and dry-pad methods.
     * - foot0 = a0 at lava surface poolY
     * - along = horizontal direction of the 4-wide portal base (a0..a3)
     * - inward = horizontal direction into the lava pool (perpendicular to along)
     * - shore = inward.getOpposite() onto dry walkable bank at poolY + 1
     */
    record ShoreSite(BlockPos foot0, Direction along, Direction inward) {
        Direction shore() { return inward.getOpposite(); }
        Direction backAlong() { return along.getOpposite(); }

        BlockPos a0() { return foot0; }
        BlockPos a1() { return foot0.offset(along, 1); }
        BlockPos a2() { return foot0.offset(along, 2); }
        BlockPos a3() { return foot0.offset(along, 3); }

        List<BlockPos> passiveCells() {
            return List.of(a0(), a3());
        }

        List<BlockPos> pouredCells() {
            return List.of(
                a1().down(),
                a2().down(),
                a0().up(1),
                a0().up(2),
                a3().up(1),
                a3().up(2),
                a1().up(3),
                a2().up(3)
            );
        }

        List<BlockPos> allFrameCells() {
            List<BlockPos> all = new ArrayList<>(10);
            all.addAll(passiveCells());
            all.addAll(pouredCells());
            return all;
        }

        List<BlockPos> interiorCells() {
            return List.of(
                a1(), a2(),
                a1().up(1), a2().up(1),
                a1().up(2), a2().up(2)
            );
        }

        // Mold, curb and temporary support locations.
        BlockPos s1() { return a1(); }
        BlockPos s2() { return a2(); }

        // Water source cells used to prepare an irregular bank.
        BlockPos waterFoot0() { return a0().offset(shore()); }
        BlockPos waterFoot1() { return a3().offset(shore()); }
        BlockPos waterBack1() { return a1(); }
        BlockPos waterBack2() { return a2(); }
        BlockPos waterTrench() { return a1(); }

        boolean isFrameOrInterior(BlockPos pos) {
            int y = pos.getY() - foot0.getY();
            if (y < -1 || y > 3) return false;
            BlockPos base = pos.down(y);
            return base.equals(a1()) || base.equals(a2()) || y >= 0 && y <= 2 && (base.equals(a0()) || base.equals(a3()));
        }

        /** Shore work-pad floor cells (bank1 + bank2 at y=poolY, plus outer pocket curbs on curved rims) that must be solid dry ground before casting. */
        List<BlockPos> bankFillCells() {
            List<BlockPos> out = new ArrayList<>(14);
            // Plug deep lava under bank1 cells first if needed so water pockets have solid floors
            for (int i = 0; i < 4; i++) {
                out.add(foot0.offset(along, i).offset(shore()).down());
            }
            for (int i = 0; i < 4; i++) {
                out.add(foot0.offset(along, i).offset(shore(), 2));
            }
            for (int i = 0; i < 4; i++) {
                out.add(foot0.offset(along, i).offset(shore()));
            }
            // Outer containment curbs beside waterFoot0/waterFoot1 (no-op on straight shores where these are already solid!)
            out.add(waterFoot0().offset(backAlong()));
            out.add(waterFoot1().offset(along));
            return out;
        }

        /** Ordered top-down list of work-pad & overhead cells that must be clear air before casting. */
        List<BlockPos> bankClearCells() {
            List<BlockPos> out = new ArrayList<>(36);
            // Clear shore row 2 first (standing pad), then shore row 1, then overhead above lava base — top-down!
            for (int up = 2; up >= 1; up--) {
                for (int i = 0; i < 4; i++) {
                    out.add(foot0.offset(along, i).offset(shore(), 2).up(up));
                }
            }
            for (int up = 3; up >= 1; up--) {
                for (int i = 0; i < 4; i++) {
                    out.add(foot0.offset(along, i).offset(shore()).up(up));
                }
            }
            for (int up = 4; up >= 1; up--) {
                for (int i = 0; i < 4; i++) {
                    out.add(foot0.offset(along, i).up(up));
                }
            }
            return out;
        }
    }

    private record BucketPlaceAim(BlockPos support, Direction face, Vec3d point) {}

    private static final Direction[] HORIZONTALS = {
        Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST
    };

    private final MinecraftClient client;
    private final Motor motor;
    private final Perception perception;
    private final Pathfinder pathfinder;
    private final RouteExecutor route;
    private final GuiHands gui;

    private Stage stage = Stage.IDLE;
    private ShoreSite site;
    private PortalWorksite work;
    private boolean frameRequested;
    private boolean committed;
    private int currentTick;
    private final Set<ShoreSite> rejectedSites = new HashSet<>();
    private final Set<BlockPos> blockedSupports = new HashSet<>();
    private final Set<BlockPos> surveyedRims = new HashSet<>();
    private int nextRimTick;
    private int bankRetries;
    private BlockPos rejectedFrom;
    private BlockPos preparationTarget;
    private int preparationSince;
    private final CarriedFrame frameBuilder = new CarriedFrame();
    private PortalSupply.Approach approach;
    private boolean checkedSupply;
    private final PortalCarry carry = new PortalCarry();
    private final CutTool cutTool = new CutTool();
    private BlockPos padTarget;
    private int blockedAimTicks;
    private BlockPos recheckSource;
    private Stage afterPour;
    private final PortalHandoff handoff = new PortalHandoff();
    private TaskRunner.Task handOrder;
    private ShoreSite handSite;
    private final java.util.IdentityHashMap<TaskRunner.Task, ShoreSite> queuedFrames = new java.util.IdentityHashMap<>();
    private BlockPos pendingPlacement;
    private Item pendingMaterial;
    private PortalFrameUse handUse;
    private boolean handProgress;
    private BlockPos correctedPlacement;
    private final PortalGuide.Placement placement = new PortalGuide.Placement();
    private int materialBefore;
    private boolean rechecking;
    private String unresolved;
    private int stageTicks;
    private final ShoreWaterfall.Approach guide = new ShoreWaterfall.Approach();
    private final PlacementClearance clearance = new PlacementClearance();
    private final java.util.Map<PortalWorksite, PlacementClearance.Barrier> barriers = new java.util.HashMap<>();
    private BlockPos selectedPour;
    private int totalTicks;
    private int bucketCooldownTicks;
    private PortalExchange.Aim previousAim;
    private PortalExchange exchange;
    private BlockPos reclaimedWater;
    private int scanTicks;
    private final PortalOpening openings = new PortalOpening();
    private int bankLookTicks;
    private BlockPos inspectedLeft, inspectedRight;
    private int lastDrainChange;
    private List<BlockState> aperture = List.of();
    private BlockPos activeWaterPos;
    private BlockPos activeRouteDest;
    private BehaviorTracer tracer;

    private int lavaScoopStuckTicks;
    private int dividerRetries;
    private final Set<BlockPos> skippedLavaCells = new HashSet<>();
    private String statusText = "";

    // Latched live telemetry (preserved cleanly across Overworld -> Nether dimension transition!)
    private final LinkedHashSet<BlockPos> observedPassiveCells = new LinkedHashSet<>();
    private final LinkedHashSet<BlockPos> observedPouredCells = new LinkedHashSet<>();
    private int latchedFrameBlocks;
    private List<BlockPos> plannedFrame = List.of();
    private boolean latchedIgnited;
    private boolean usedShoreCast;
    record Quote(boolean validSite, boolean ready, boolean inProgress, String method, String reason,
                 int supports, int missingSupports, int sources, int missingSources, int missingObsidian,
                 boolean needWater, boolean needIgniter, boolean needPick, BlockPos anchor, boolean relocate,
                 boolean canPrepare, Quote alternative) {
        Quote(boolean validSite, boolean ready, boolean inProgress, String method, String reason,
              int supports, int missingSupports, int sources, int missingSources, int missingObsidian,
              boolean needWater, boolean needIgniter, boolean needPick, BlockPos anchor, boolean relocate,
              boolean canPrepare) {
            this(validSite, ready, inProgress, method, reason, supports, missingSupports, sources, missingSources,
                missingObsidian, needWater, needIgniter, needPick, anchor, relocate, canPrepare, null);
        }

        Quote withAlternative(Quote other) {
            return new Quote(validSite, ready, inProgress, method, reason, supports, missingSupports, sources,
                missingSources, missingObsidian, needWater, needIgniter, needPick, anchor, relocate, canPrepare, other);
        }

        Quote(boolean validSite, boolean ready, boolean inProgress, String method, String reason,
              int supports, int missingSupports, int sources, int missingSources, int missingObsidian,
              boolean needWater, boolean needIgniter, boolean needPick, BlockPos anchor, boolean relocate) {
            this(validSite, ready, inProgress, method, reason, supports, missingSupports, sources, missingSources,
                missingObsidian, needWater, needIgniter, needPick, anchor, relocate, false);
        }
    }

    private record CachedSurvey(ClientWorld world, BlockPos feet, PortalSurvey.Stock stock, int age,
                                int lavaCount, Stage stage, PortalSurvey survey) {}

    private CachedSurvey castSurvey;
    private CachedSurvey frameSurvey;
    private final PortalProjects projects = new PortalProjects();
    private PortalProjects.Saved departure;
    private PortalExchange exitUse;
    private int departureSince;
    private int drainingUntil;
    private int waterWorkTick = -1;
    private final Set<PortalSupply.Approach> failedApproaches = new HashSet<>();
    private final Set<BlockPos> paidSupports = new HashSet<>();
    private final Set<BlockPos> placedFrame = new HashSet<>();
    private PortalProjects.Saved contact;
    private int contactTick;
    private boolean moldCast;

    PortalCaster(MinecraftClient client, Motor motor, Perception perception,
                 Pathfinder pathfinder, RouteExecutor route, GuiHands gui) {
        this.client = client;
        this.motor = motor;
        this.perception = perception;
        this.pathfinder = pathfinder;
        this.route = route;
        this.gui = gui;
    }

    void resetForLife() {
        contact = null;
        latchedFrameBlocks = 0;
        latchedIgnited = usedShoreCast = moldCast = frameRequested = false;
        observedPassiveCells.clear();
        observedPouredCells.clear();
        stage = Stage.IDLE;
        site = null;
        stageTicks = 0;
        work = null;
        plannedFrame = List.of();
        committed = false;
        projects.clear();
        placedFrame.clear();
        handOrder = null;
        handSite = null;
        queuedFrames.clear();
        barriers.clear();
        clearance.clear();
        departure = null;
        exitUse = null;
        drainingUntil = 0;
        waterWorkTick = -1;
        rechecking = false;
        unresolved = null;
        pendingMaterial = null;
        handUse = null;
        handProgress = false;
        correctedPlacement = null;
        pendingPlacement = reclaimedWater = null;
        afterPour = null;
        handoff.clear();
        exchange = null;
        failedApproaches.clear();
        paidSupports.clear();
        placedFrame.clear();
        rejectedSites.clear();
        blockedSupports.clear();
        castSurvey = frameSurvey = null;
        lastScanReport = ScanReport.EMPTY;
        totalTicks = 0;
        bucketCooldownTicks = 0;
        previousAim = null;
        scanTicks = 0;
        openings.reset();
        activeWaterPos = null;
        approach = null;
        activeRouteDest = null;
        lavaScoopStuckTicks = blockedAimTicks = 0;
        carry.reset();
        skippedLavaCells.clear();
        statusText = "";
    }

    void attachTracer(BehaviorTracer tracer) { this.tracer = tracer; }
    boolean isActive() { return stage != Stage.IDLE; }

    /** A construction receipt ends a bout of local walking, just as a
     * completed bridge step does. A repeated observation buys no time
     * and confirmed obstructions still apply to the next walk. */
    void placed(BlockPos cell, boolean frame) {
        if ((frame ? placedFrame : paidSupports).add(cell)) route.memory().worked();
    }
    boolean isCommitted() { return isActive() && (committed || pendingMaterial != null); }
    boolean hasActiveWater() {
        return isActive() && (activeWaterPos != null || exchange != null && exchange.use() == Use.PLACE_WATER);
    }

    boolean reservesBucket(BlockPos feet) {
        return isActive() && (activeWaterPos != null || exchange != null) || projects.hasWaterNear(feet);
    }

    BlockPos nearbyWorksite(BlockPos feet) {
        return !isActive() && invested() && feet.getSquaredDistance(work.dock()) <= 24 * 24
            ? work.dock() : null;
    }

    boolean finishingSince(int basisTick, int tick) {
        return isActive() && handoff.requiresFreshDecision(basisTick, tick, latchedFrameBlocks,
            pendingMaterial == Items.OBSIDIAN || exchange != null && exchange.use() == Use.POUR_LAVA);
    }

    ShoreSite quotedCast(PortalSurvey frame) {
        if (frame == null || !frame.quote().inProgress() || frame.work() == null) return null;
        var target = frame.work().site();
        if (isActive() && invested() && target.equals(site)) return target;
        return projects.at(target) == null ? null : target;
    }

    void published(int tick, PortalOptions options) {
        projects.published(tick, options.quotedCast());
    }

    boolean expiredFrame(TaskRunner.Task next, int basisTick) {
        return next.kind() == TaskRunner.TaskKind.CAST_PORTAL && "frame".equalsIgnoreCase(next.target())
            && projects.expired(basisTick);
    }

    /** A quote can arrive with a gather or return leg ahead of it. Only
     * bind newly admitted physical jobs. An alias cannot move an old job. */
    void bindQueuedFrames(List<TaskRunner.Task> offered, Collection<TaskRunner.Task> queue, int basisTick) {
        queuedFrames.keySet().removeIf(t -> queue.stream().noneMatch(job -> job == t));
        // A retained order may now be behind a repair. Keep its original
        // quote before replacingWith hands the foreground to the repair.
        if (handOrder != null && queue.stream().anyMatch(job -> job == handOrder))
            queuedFrames.put(handOrder, handSite);
        var cast = projects.quoted(basisTick);
        if (cast == null) return;
        for (var t : offered) {
            if (t.kind() == TaskRunner.TaskKind.CAST_PORTAL && "frame".equalsIgnoreCase(t.target())
                    && queue.stream().anyMatch(job -> job == t)) queuedFrames.put(t, cast);
        }
    }

    boolean beginOrder(TaskRunner.Task owner) {
        if (!permitsOrder(owner)) return false;
        if (handOrder == null && queuedFrames.containsKey(owner)) replacingWith(owner, -1);
        return true;
    }

    /** Only the accepted physical replacement can inherit the active
     * bank. A survey, alias or a later order with the same text cannot. */
    void replacingWith(TaskRunner.Task next, int basisTick) {
        if (next == handOrder) return;
        handSite = null;
        handOrder = null;
        frameSurvey = null;
        if (next == null || next.kind() != TaskRunner.TaskKind.CAST_PORTAL
                || !"frame".equalsIgnoreCase(next.target())) return;
        handSite = queuedFrames.remove(next);
        if (handSite == null) handSite = projects.quoted(basisTick);
        if (handSite == null && isActive() && !frameRequested && invested()
                && castFrameBlocks() > 0 && castFrameBlocks() < 10) handSite = site;
        if (handSite != null) handOrder = next;
    }

    boolean permitsOrder(TaskRunner.Task owner) { return handOrder == null || handOrder == owner; }

    void releaseOrder(TaskRunner.Task owner) {
        queuedFrames.remove(owner);
        if (handOrder == owner) replacingWith(null, -1);
    }

    // A placed, contained water source stays on the suspended worksite.
    // A superseded order cannot keep scooping and spending the next bucket.
    boolean canPause() { return exitUse == null && (!isActive() || exchange == null && pendingMaterial == null); }
    boolean tendingWater(int tick) { return waterWorkTick == tick; }

    /** A new trip off the cooled platform may need the water back first.
     * Only scoop our own verified source. This does not reactivate casting. */
    boolean leavePlatform(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (isActive() || !committed || site == null || exchange != null || exitUse != null
                || !perception.visibleHostiles().isEmpty()
                || perception.hasIncomingArrow() || player.isUsingItem()) return false;
        if (drainingUntil > tick && departure != null && departure.work().site().equals(site)) {
            var feet = player.getBlockPos();
            if (work.dock().equals(feet) || !PortalWorksite.nearBank(site, feet)) {
                drainingUntil = 0;
                route.clear();
                return false;
            }
            currentTick = tick;
            motor.deliberateWork();
            var wet = site.interiorCells().stream()
                .filter(p -> world.getBlockState(p).getFluidState().isIn(FluidTags.WATER)).findFirst();
            if (wet.isPresent()) {
                waterWorkTick = tick;
                statusText = "waiting for the waterfall to clear the way back";
                motor.lookAtPoint(Vec3d.ofCenter(wet.get()), Motor.LookMode.FINE);
            } else {
                statusText = "walking back through the cooled threshold";
                navigateDryAroundPool(player, world, work.dock());
            }
            return true;
        }
        if (!dryFooting(player, world)) return false;
        var saved = projects.at(site);
        if (saved == null || !saved.atWetExit(player.getBlockPos()) || !saved.water().equals(activeWaterPos)
                || !inPack(player, Items.BUCKET) || !isStillWater(world, activeWaterPos)) return false;
        var fall = new ShoreWaterfall(site);
        if (!fall.canStand(player.getBlockPos(), world::getBlockState) || !fall.formed(world::getBlockState)) return false;
        if (departure != saved) {
            departure = saved;
            departureSince = tick;
            previousAim = null;
            route.clear();
        }
        if (tick - departureSince > 50) return false;
        currentTick = tick;
        waterWorkTick = tick;
        motor.deliberateWork();
        statusText = "retrieving the waterfall to leave the platform";
        if (bucketCooldownTicks > 0) {
            bucketCooldownTicks--;
            return true;
        }
        if (ensureItemInHotbar(player, Items.BUCKET) < 0) return gui.isBusy();
        if (!canSeeLiquidSource(player, world, activeWaterPos, true)) {
            BlockPos other = player.getBlockPos().equals(fall.pad()) ? fall.alternate() : fall.pad();
            if (!fall.canStand(other, world::getBlockState)) return false;
            motor.walkOnWorkPad();
            motor.moveToward(Vec3d.ofBottomCenter(other), false, false, true, false);
        } else if (tryScoopLiquid(player, world, activeWaterPos, true)) {
            exitUse = exchange;
            exchange = null;
        }
        return true;
    }

    /** Once the click went out, settle even if the departing task was replaced. */
    boolean settleDeparture(ClientPlayerEntity player, ClientWorld world, int tick) {
        if (exitUse == null) return false;
        waterWorkTick = tick;
        BlockPos source = exitUse.target();
        boolean still = isStillWater(world, source);
        var result = exitUse.check(tick, PortalExchange.Counts.read(player), !still, still);
        if (result != PortalExchange.Result.WAIT) {
            projects.save(departure.afterExit(result));
            if (result == PortalExchange.Result.CONFIRMED) {
                perception.recordObserved(source, world.getBlockState(source), false);
                activeWaterPos = null;
                drainingUntil = tick + 180;
            }
            castSurvey = frameSurvey = null;
            exitUse = null;
        }
        return true;
    }
    boolean enteringBuiltPortal() { return stage == Stage.ENTER_PORTAL && latchedIgnited && latchedFrameBlocks == 10; }
    boolean protects(BlockPos cell) {
        return projects.protects(cell) || invested() && (paidSupports.contains(cell) || plannedFrame.contains(cell)
            || work.fill().contains(cell) || cell.equals(activeWaterPos));
    }
    boolean hasWork(boolean frame) {
        return frame == frameRequested && work != null && isActive() || projects.has(frame)
            || frame && (handSite != null || projects.canFinishByHand() || isActive() && latchedFrameBlocks > 0);
    }
    String castMethod() { return moldCast ? "mold" : "shore"; }
    Stage stage() { return stage; }
    ShoreSite site() { return site; }
    String statusText() { return statusText; }
    boolean usedShoreCast() { return usedShoreCast; }
    int frameBlocks() { return latchedFrameBlocks; }
    boolean ignited() { return latchedIgnited; }
    int castPassiveBlocks() { return observedPassiveCells.size(); }
    int castLavaDeposits() { return observedPouredCells.size(); }
    int castFrameBlocks() { return castPassiveBlocks() + castLavaDeposits() + castPlacedCells().size(); }

    /** A world-loading gap does not advance the actor tick. A further living
     * Overworld tick always replaces this sample, even after leaving the site. */
    ShoreSite entryAt(int transferTick) {
        return contact != null && contactTick == transferTick - 1 ? contact.work().site() : null;
    }

    /** Preserve only the matching contact's payments. No terrain, work or water
     * reservations travel with the player. */
    void endVisit(ShoreSite entered) {
        var paid = contact;
        resetForLife();
        if (paid != null && paid.work().site().equals(entered)) {
            restorePayments(paid);
            latchedFrameBlocks = paid.paid();
            latchedIgnited = true;
        }
    }

    List<BlockPos> castPlacedCells() {
        if (!frameRequested || !usedShoreCast) return List.of();
        return placedFrame.stream().filter(p -> !observedPassiveCells.contains(p)
            && !observedPouredCells.contains(p)).toList();
    }
    List<BlockPos> castPassiveCells() { return new ArrayList<>(observedPassiveCells); }
    List<BlockPos> castPouredCells() { return new ArrayList<>(observedPouredCells); }

    static boolean hasFrameKit(ClientPlayerEntity player) {
        return player != null && GuiHands.countItem(player, Items.OBSIDIAN) >= 10
            && GuiHands.countItem(player, Items.FLINT_AND_STEEL) > 0;
    }

    /** General readiness for a survey. The actual worksite price governs spending. */
    static boolean hasCastingKit(ClientPlayerEntity player) {
        if (player == null) return false;
        boolean hasBucket = GuiHands.countItem(player, Items.WATER_BUCKET) > 0;
        boolean hasFlint = GuiHands.countItem(player, Items.FLINT_AND_STEEL) > 0;
        boolean hasPick = TaskRunner.bestPickaxeTier(player) >= 1;
        boolean hasBlocks = countSupportBlocks(player) >= 7;
        return hasBucket && hasFlint && hasPick && hasBlocks;
    }

    static int countSupportBlocks(ClientPlayerEntity player) {
        if (player == null) return 0;
        int total = 0;
        var inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.getStack(i);
            if (!st.isEmpty() && Motor.isNonFlammableScaffoldItem(st.getItem())) {
                total += st.getCount();
            }
        }
        return total;
    }

    boolean hasObservedLavaPoolSite(ClientPlayerEntity player, ClientWorld world) {
        return quote(player, world, false).validSite();
    }

    boolean canInspectBank(ClientPlayerEntity player) {
        return PortalSurvey.worthInspecting(observedProbe(), perception.observedLava(),
            player.getBlockPos(), PortalSurvey.Stock.carried(player).lava());
    }

    Quote quote(ClientPlayerEntity player, ClientWorld world, boolean frame) {
        return estimate(player, world, frame).quote();
    }

    PortalSurvey estimate(ClientPlayerEntity player, ClientWorld world, boolean frame) {
        if (world == null || player == null || !net.minecraft.world.World.OVERWORLD.equals(world.getRegistryKey())) {
            return PortalSurvey.unavailable("need an Overworld worksite", ScanReport.EMPTY);
        }
        var stock = PortalSurvey.Stock.carried(player);
        var cached = frame ? frameSurvey : castSurvey;
        BlockPos feet = player.getBlockPos();
        int lavaCount = perception.observedLava().size();
        if (cached != null && cached.world == world && cached.feet.equals(feet) && cached.stock.equals(stock)
                && cached.stage == stage && cached.lavaCount == lavaCount
                && player.age - cached.age < (hasWork(frame) ? 1 : 8)) {
            return cached.survey;
        }
        var result = survey(feet, frame, stock);
        cached = new CachedSurvey(world, feet, stock, player.age, lavaCount, stage, result);
        if (frame) frameSurvey = cached;
        else castSurvey = cached;
        return result;
    }

    private boolean invested() {
        return work != null && (pendingMaterial != null || committed || activeWaterPos != null);
    }

    void start(ClientPlayerEntity player, ClientWorld world, boolean frame) {
        if (isActive()) return;
        if (hasWork(frame)) start(player.getBlockPos(), frame, PortalSurvey.Stock.carried(player));
        else beginSurvey(frame);
    }

    void start(BlockPos feet, boolean frame, PortalSurvey.Stock stock) {
        if (isActive()) return;
        if (hasWork(frame)) {
            var price = survey(feet, frame, stock);
            if (!PortalOptions.startable(price.quote()) && (price.quote().inProgress() || price.quote().validSite()
                    || frame && handSite != null)) {
                statusText = price.quote().reason();
                return;
            }
            if (price.quote().inProgress()) {
                var resume = projects.take(price.work().site());
                if (resume != null) {
                    drainingUntil = 0;
                    restore(frame && !resume.frame() ? resume.handFinish() : resume);
                    return;
                }
            }
        }
        beginSurvey(frame);
    }

    private void beginSurvey(boolean frame) {
        drainingUntil = 0;
        frameRequested = frame;
        handoff.clear();
        rechecking = false;
        unresolved = null;
        work = null;
        site = null;
        committed = false;
        paidSupports.clear();
        placedFrame.clear();
        failedApproaches.clear();
        castSurvey = frameSurvey = null;
        setStage(Stage.SCAN_SITE);
        totalTicks = scanTicks = bucketCooldownTicks = 0;
        openings.reset();
        frameBuilder.clear();
        activeWaterPos = pendingPlacement = preparationTarget = reclaimedWater = null;
        afterPour = null;
        exchange = null;
        pendingMaterial = null;
        handUse = null;
        handProgress = false;
        correctedPlacement = null;
        surveyedRims.clear();
        nextRimTick = 16;
        bankLookTicks = 0;
        inspectedLeft = inspectedRight = null;
        bankRetries = 0;
        skippedLavaCells.clear();
        statusText = frame ? "surveying a dry frame site" : "scanning lava pool shore";
    }

    private void restorePayments(PortalProjects.Saved paid) {
        frameRequested = paid.frame();
        moldCast = paid.work().method() == Method.MOLD || frameRequested && !paid.poured().isEmpty() && paid.passive().isEmpty();
        usedShoreCast = !frameRequested || !paid.poured().isEmpty() || !paid.passive().isEmpty();
        placedFrame.clear();
        placedFrame.addAll(paid.placed());
        observedPassiveCells.clear();
        observedPassiveCells.addAll(paid.passive());
        observedPouredCells.clear();
        observedPouredCells.addAll(paid.poured());
    }

    void restore(PortalProjects.Saved paid) {
        work = paid.work();
        site = work.site();
        restorePayments(paid);
        plannedFrame = site.allFrameCells();
        frameBuilder.clear();
        paidSupports.clear();
        paidSupports.addAll(paid.supports());
        skippedLavaCells.clear();
        skippedLavaCells.addAll(paid.spent());
        failedApproaches.clear();
        activeWaterPos = paid.water();
        reclaimedWater = paid.reclaimed();
        latchedFrameBlocks = paid.intact();
        latchedIgnited = paid.lit();
        handoff.clear();
        unresolved = paid.obstruction();
        exchange = null;
        pendingMaterial = null;
        handUse = null;
        handProgress = false;
        correctedPlacement = null;
        afterPour = null;
        pendingPlacement = null;
        totalTicks = bucketCooldownTicks = 0;
        committed = rechecking = true;
        setStage(paid.stage());
        statusText = "rechecking paid portal work";
    }

    private PortalProjects.Saved snapshot() {
        var obstacle = unresolved != null ? unresolved
            : pendingMaterial != null || exchange != null ? "unresolved site payment" : null;
        Stage next = correctedPlacement != null && stage.ordinal() > Stage.PLACE_FRAME.ordinal()
            && activeWaterPos == null ? Stage.PLACE_FRAME : stage;
        return new PortalProjects.Saved(work, next, paidSupports, placedFrame,
            observedPassiveCells, observedPouredCells, skippedLavaCells, activeWaterPos, reclaimedWater,
            obstacle, latchedFrameBlocks, latchedIgnited);
    }

    void clearActive() {
        if (!isActive()) return;
        openings.release();
        clearance.clear();
        if (invested()) {
            projects.save(snapshot());
        } else {
            committed = false;
            site = null;
            work = null;
            plannedFrame = List.of();
            activeWaterPos = null;
            skippedLavaCells.clear();
        }
        stage = Stage.IDLE;
        castSurvey = frameSurvey = null;
        activeRouteDest = null;
        route.clear();
    }

    private RunStatus fail(String reason) {
        statusText = failure(stage, reason);
        if (site != null && !invested()) {
            rejectedSites.add(site);
            rejectedFrom = client.player == null ? null : client.player.getBlockPos();
        }
        clearActive();
        return RunStatus.FAILED;
    }

    /** Preparation is reversible. Don't abandon the kit, or shift the same failed curb into another pad. */
    private RunStatus rejectBank(String reason, BlockPos blocked) {
        if (blocked != null) blockedSupports.add(blocked);
        castSurvey = frameSurvey = null;
        if (stage != Stage.CLEAR_BANK || ++bankRetries > 2) return fail(reason);
        if (blocked == null) rejectedSites.add(site);
        rejectedFrom = client.player.getBlockPos();
        site = null;
        work = null;
        committed = false;
        plannedFrame = List.of();
        scanTicks = 0;
        nextRimTick = 16;
        statusText = reason + "; looking for another pad";
        setStage(Stage.SCAN_SITE);
        return RunStatus.RUNNING;
    }

    static String failure(Stage stage, String reason) {
        return "portal " + stage.name().toLowerCase(java.util.Locale.ROOT) + ": " + reason;
    }

    record ScanReport(
        int observedLavaTotal,
        int stillLavaCount,
        int candidatesChecked,
        int rejectedFloor,
        int rejectedFeet,
        int rejectedCeiling,
        int rejectedBank,
        int rejectedNearbyLava,
        int rejectedPrepLimit,
        boolean siteFound
    ) {
        static final ScanReport EMPTY = new ScanReport(0, 0, 0, 0, 0, 0, 0, 0, 0, false);

        String summary() {
            if (siteFound) return "candidate worksite (" + stillLavaCount + " still lava observed)";
            if (stillLavaCount < 10) {
                return "only " + stillLavaCount + " still lava sources observed (need >=10; " + observedLavaTotal + " total lava incl. flowing)";
            }
            return "no valid shore among " + stillLavaCount + " still lava (checked=" + candidatesChecked
                + ", floor=" + rejectedFloor + ", feet=" + rejectedFeet + ", ceiling=" + rejectedCeiling
                + ", bank=" + rejectedBank + ", nearby=" + rejectedNearbyLava + ", prep=" + rejectedPrepLimit + ")";
        }
    }

    private ScanReport lastScanReport = ScanReport.EMPTY;

    ScanReport lastScanReport() { return lastScanReport; }

    /** Pure, unit-testable shore-site planner over genuinely observed lava cells. */
    static ShoreSite findBestShoreSite(CellProbe probe, Collection<BlockPos> observedLava, BlockPos playerFeet) {
        return findBestShoreSiteDetailed(probe, observedLava, playerFeet).site();
    }

    record SiteSearchResult(ShoreSite site, ScanReport report) {}

    static SiteSearchResult findBestShoreSiteDetailed(CellProbe probe, Collection<BlockPos> observedLava, BlockPos playerFeet) {
        return findBestShoreSiteDetailed(probe, observedLava, playerFeet, site -> true);
    }

    static SiteSearchResult findBestShoreSiteDetailed(CellProbe probe, Collection<BlockPos> observedLava,
                                                               BlockPos playerFeet, Predicate<ShoreSite> eligible) {
        int totalObs = observedLava == null ? 0 : observedLava.size();
        if (probe == null || observedLava == null || playerFeet == null) {
            return new SiteSearchResult(null, new ScanReport(totalObs, 0, 0, 0, 0, 0, 0, 0, 0, false));
        }

        // Collect all still lava sources by Y level
        Set<BlockPos> stillLava = new HashSet<>();
        for (BlockPos p : observedLava) {
            if (probe.isStillLava(p)) stillLava.add(p.toImmutable());
        }
        if (stillLava.size() < 10) {
            return new SiteSearchResult(null, new ScanReport(totalObs, stillLava.size(), 0, 0, 0, 0, 0, 0, 0, false));
        }

        ShoreSite best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        int checked = 0, rejFloor = 0, rejFeet = 0, rejCeiling = 0, rejBank = 0, rejNearby = 0, rejPrep = 0;

        for (BlockPos candidateA0 : stillLava) {
            int poolY = candidateA0.getY();
            for (Direction inward : HORIZONTALS) {
                checked++;
                Direction along = inward.rotateYCounterclockwise(); // right-handed: e.g. inward=SOUTH -> along=EAST!
                ShoreSite cand = new ShoreSite(candidateA0, along, inward);
                if (!PortalWorksite.nearBank(cand, playerFeet)) {
                    rejNearby++;
                    continue;
                }
                int prepCost = countRequiredBankPrep(probe, cand, stillLava, poolY);
                if (prepCost < 0) {
                    switch (prepCost) {
                        case -1 -> rejFloor++;
                        case -2 -> rejFeet++;
                        case -3 -> rejCeiling++;
                        case -4 -> rejBank++;
                        case -5 -> rejPrep++;
                        default -> rejBank++;
                    }
                    continue;
                }

                // Score: prefer close to player, flat air banks (0 prep), centered along pool rim, and rich in nearby lava sources
                double dist = Math.sqrt(cand.a1().getSquaredDistance(playerFeet));
                int nearbyLava = 0;
                for (BlockPos lv : stillLava) {
                    if (lv.getSquaredDistance(cand.a1()) <= 20 * 20) nearbyLava++;
                }
                if (nearbyLava < 10 || !eligible.test(cand)) {
                    rejNearby++;
                    continue;
                }
                double centerBonus = probe.isStillLava(cand.a0().offset(cand.backAlong()))
                    && probe.isStillLava(cand.a3().offset(along)) ? -2.5 : 0.0;
                double score = dist + prepCost * 2.5 - Math.min(20, nearbyLava) * 0.15 + centerBonus;
                if (score < bestScore) {
                    bestScore = score;
                    best = cand;
                }
            }
        }
        ScanReport report = new ScanReport(totalObs, stillLava.size(), checked, rejFloor, rejFeet, rejCeiling, rejBank, rejNearby, rejPrep, best != null);
        return new SiteSearchResult(best, report);
    }

    /**
     * Returns weighted shore-preparation cost (cleared blocks + 2 * floor fills + curb/deep-lava penalties),
     * or a negative rejection code (-1 floor, -2 feet/inward, -3 ceiling, -4 bank, -5 prep limit).
     * Strongly prefers 0-prep flat pools (such as diagnose:pool), while also supporting curved natural
     * surface pools and irregular low-ceiling underground y=-54 lava lakes via CLEAR_BANK cobble prep!
     */
    private static int countRequiredBankPrep(CellProbe probe, ShoreSite s, Set<BlockPos> stillLava, int poolY) {
        int clearBlocks = 0;
        int floorFills = 0;
        int deepLavaPenalty = 0;
        boolean hasSolidBankAnchor = false;

        // 0. Passive water pocket floors & shore curb cells: prefer solid rock, but allow plugging deep still lava
        //    under bank1 during CLEAR_BANK (common along natural y=-54 lava lake shorelines!).
        for (int i = 0; i < 4; i++) {
            BlockPos sub = s.foot0().offset(s.along(), i).offset(s.shore()).down();
            if (!probe.isSolid(sub) && !probe.unknown(sub)) {
                if (probe.isSubsurfaceFloorOrLava(sub)) {
                    floorFills++;
                    deepLavaPenalty += 4;
                } else {
                    return -1;
                }
            }
        }
        // Curved shores: if outer curb beside waterFoot0/waterFoot1 is lava/air, CLEAR_BANK places a containment curb block!
        BlockPos leftCurb = s.waterFoot0().offset(s.backAlong());
        if (!probe.isSolid(leftCurb) && !(probe.unknown(leftCurb) && probe.isClearableDryBlock(leftCurb.up()))) {
            if (stillLava.contains(leftCurb) || (probe.isPassableAir(leftCurb) && probe.isSubsurfaceFloorOrLava(leftCurb.down()))) {
                floorFills++;
                deepLavaPenalty += 4;
            } else {
                return -4;
            }
        }
        BlockPos rightCurb = s.waterFoot1().offset(s.along());
        if (!probe.isSolid(rightCurb) && !(probe.unknown(rightCurb) && probe.isClearableDryBlock(rightCurb.up()))) {
            if (stillLava.contains(rightCurb) || (probe.isPassableAir(rightCurb) && probe.isSubsurfaceFloorOrLava(rightCurb.down()))) {
                floorFills++;
                deepLavaPenalty += 4;
            } else {
                return -4;
            }
        }

        // 1. Passive feet a0 & a3 must be still lava (floor below a0/a3 can be solid OR deeper lava!).
        //    Interior base cells a1 & a2 may be still lava, passable air, OR clearable dry rock (always mined for trench!),
        //    with solid rock OR deep still lava at poolY-1/poolY-2 (deep y=-55 lava lakes are plugged & sealed via overhead trench water!).
        for (int i = 0; i < 4; i++) {
            BlockPos base = s.foot0().offset(s.along(), i);
            if (i == 0 || i == 3) {
                if (!stillLava.contains(base)) return -2;
            } else {
                if (!stillLava.contains(base) && !probe.isPassableAir(base) && !probe.isClearableDryBlock(base)) {
                    return -2;
                }
                if (!probe.isSubsurfaceFloorOrLava(base.down(1)) || !probe.isSubsurfaceFloorOrLava(base.down(2))) {
                    return -1;
                }
                if (!probe.unknown(base.down()) && !probe.isSolid(base.down())) deepLavaPenalty += 2;
                if (!probe.unknown(base.down(2)) && !probe.isSolid(base.down(2))) deepLavaPenalty++;
            }
            if (!probe.unknown(base.up()) && !probe.isPassableAir(base.up(1))) {
                if (probe.isClearableDryBlock(base.up(1))) clearBlocks++;
                else return -3;
            }
            for (int up = 2; up <= 4; up++) {
                BlockPos overhead = base.up(up);
                if (probe.unknown(overhead) || probe.isPassableAir(overhead)) continue;
                if (probe.isClearableDryBlock(overhead)) {
                    clearBlocks++;
                } else {
                    return -3;
                }
            }
            // Dry solid shore directly behind each base cell (2-deep apron; prefer dry ground,
            // allow bridging over curved/narrow lava edges via CLEAR_BANK when at least one solid anchor exists!)
            BlockPos bank1 = base.offset(s.shore());
            BlockPos bank2 = base.offset(s.shore(), 2);
            if (probe.isSolid(bank2) || probe.unknown(bank2) && probe.isClearableDryBlock(bank2.up())) {
                hasSolidBankAnchor = true;
            } else if (probe.isPassableAir(bank2) && probe.isSolid(bank2.down())) {
                floorFills++;
            } else if (probe.isStillLava(bank2)) {
                floorFills++;
                deepLavaPenalty += 6;
            } else {
                return -4;
            }
            if (probe.isSolid(bank1) || probe.unknown(bank1) && probe.isClearableDryBlock(bank1.up())) {
                hasSolidBankAnchor = true;
            } else if (probe.isPassableAir(bank1) && probe.isSolid(bank1.down())) {
                floorFills++;
            } else if (probe.isStillLava(bank1)) {
                floorFills++;
                deepLavaPenalty += 5;
            } else {
                return -4;
            }
            for (int up = 1; up <= 3; up++) {
                BlockPos b1 = bank1.up(up);
                if (!probe.unknown(b1) && !probe.isPassableAir(b1)) {
                    if (probe.isClearableDryBlock(b1)) clearBlocks++;
                    else return -3;
                }
                if (up <= 2) {
                    BlockPos b2 = bank2.up(up);
                    if (!probe.unknown(b2) && !probe.isPassableAir(b2)) {
                        if (probe.isClearableDryBlock(b2)) clearBlocks++;
                        else return -3;
                    }
                }
            }
            if (clearBlocks > 56 || floorFills > 12) return -5;
        }
        if (!hasSolidBankAnchor) return -4;
        // 2. Backstop floor beneath a1.offset(inward) & a2.offset(inward) may be solid rock OR deep still lava
        //    (overhead water during MINE_TRENCH solidifies adjacent deep still lava into obsidian in 5 ticks!).
        BlockPos bs1Down = s.a1().offset(s.inward()).down();
        BlockPos bs2Down = s.a2().offset(s.inward()).down();
        if (!probe.isSubsurfaceFloorOrLava(bs1Down) || !probe.isSubsurfaceFloorOrLava(bs2Down)) {
            return -1;
        }
        if (!probe.isSolid(bs1Down)) deepLavaPenalty += 2;
        if (!probe.isSolid(bs2Down)) deepLavaPenalty += 2;
        return clearBlocks + floorFills * 2 + deepLavaPenalty;
    }

    private CellProbe observedProbe() {
        return observedProbe(perception);
    }

    static CellProbe observedProbe(Perception perception) {
        return new CellProbe() {
            @Override
            public boolean unknown(BlockPos pos) { return perception.getObserved(pos) == null; }

            @Override
            public boolean isStillLava(BlockPos pos) {
                BlockState st = perception.getObserved(pos);
                if (st == null) return false;
                return st.getFluidState().isIn(FluidTags.LAVA) && st.getFluidState().isStill();
            }

            @Override
            public boolean isSolid(BlockPos pos) {
                BlockState st = perception.getObserved(pos);
                return Perception.isSolidSupport(st);
            }

            @Override
            public BlockState observed(BlockPos pos) { return perception.getObserved(pos); }

            @Override
            public boolean exposedDrop(BlockPos from, BlockPos to) {
                return PortalWorksite.exposedDrop(perception, from, to);
            }

            @Override
            public boolean isGuideSupport(BlockPos pos) { return ShoreWaterfall.solid(observed(pos), pos); }

            @Override
            public boolean isPassableAir(BlockPos pos) {
                BlockState st = perception.getObserved(pos);
                return st != null && (st.isAir() || st.isReplaceable() && st.getFluidState().isEmpty()
                    && !Perception.isHazardBlock(st));
            }

            @Override
            public boolean isWalkableSpace(BlockPos pos) {
                var st = perception.getObserved(pos);
                return isPassableAir(pos) || st != null && (st.isOf(Blocks.TORCH) || st.isOf(Blocks.WALL_TORCH));
            }

            @Override
            public boolean isClearableDryBlock(BlockPos pos) {
                BlockState st = perception.getObserved(pos);
                return canCut(st) && !perception.isNearKnownFluidAboveOrSide(pos.getX(), pos.getY(), pos.getZ());
            }

            @Override
            public boolean isSubsurfaceFloorOrLava(BlockPos pos) {
                BlockState st = perception.getObserved(pos);
                // Covered rock may continue under a bank. This is a hypothesis, never a tread.
                return st == null || Perception.isSolidSupport(st)
                    || (st.getFluidState().isIn(FluidTags.LAVA) && st.getFluidState().isStill());
            }
        };
    }

    private static boolean canCut(BlockState st) {
        return st != null && !st.isAir() && st.getFluidState().isEmpty() && !st.hasBlockEntity()
            && !st.isOf(Blocks.CRAFTING_TABLE) && !(st.getBlock() instanceof net.minecraft.block.BedBlock)
            && !Perception.isUnbreakable(st) && !Perception.isHazardBlock(st)
            && !st.isOf(Blocks.OBSIDIAN) && st.getHardness(null, BlockPos.ORIGIN) <= 5;
    }

    void tickTelemetry(ClientWorld world, int tick) {
        if (world == null || !net.minecraft.world.World.OVERWORLD.equals(world.getRegistryKey())
                || client.player == null || !client.player.isAlive()) return;
        var player = client.player;
        if (isActive() && handUse != null) {
            observePayment(player.getBlockPos(), player.getBoundingBox(), world::getBlockState, tick,
                GuiHands.countItem(player, Items.OBSIDIAN), PortalFrameUse.held(player.getInventory().getStack(handUse.slot())));
        } else observeOverworld(player.getBlockPos(), player.getBoundingBox(), world::getBlockState, tick);
    }

    void observePayment(BlockPos feet, Box body, Function<BlockPos, BlockState> blocks, int tick, int total, int held) {
        if (isActive() && handUse != null) observeHandUse(tick, blocks.apply(handUse.target()), total, held);
        observeOverworld(feet, body, blocks, tick);
    }

    /** A lit build is progress. To attribute the next transfer also require
     * physical contact, independently of who currently owns movement. */
    void observeOverworld(BlockPos feet, Box body, Function<BlockPos, BlockState> blocks, int tick) {
        contact = null;
        contactTick = tick;
        if (site != null && committed && work.dock().getSquaredDistance(feet) <= 8 * 8) {
            int intact = 0;
            for (BlockPos p : plannedFrame) {
                boolean paid = frameRequested ? placedFrame.contains(p)
                    : observedPassiveCells.contains(p) || observedPouredCells.contains(p);
                if (!paid) continue;
                var cell = blocks.apply(p);
                if (cell.isOf(Blocks.OBSIDIAN)) intact++;
                else if (frameRequested && !observedPassiveCells.contains(p) && !observedPouredCells.contains(p)) {
                    // A correction invalidates this exact hand receipt. A
                    // later block at this coordinate cannot recreate it.
                    placedFrame.remove(p);
                    if (isActive()) correctedPlacement = p;
                    else {
                        var saved = projects.at(site);
                        if (saved != null && saved.frame()) projects.save(saved.withoutPlacement(p));
                    }
                    frameSurvey = null;
                    if (perception != null) perception.recordObserved(p, cell, false);
                }
            }
            latchedFrameBlocks = intact;
            latchedIgnited = intact == 10 && site.interiorCells().stream()
                .allMatch(p -> field(blocks.apply(p), site));
            if (frameRequested && !isActive()) {
                var saved = projects.at(site);
                if (saved != null && saved.frame() && (saved.intact() != intact || saved.lit() != latchedIgnited))
                    projects.save(saved.inspected(intact, latchedIgnited));
            }
            handoff.observe(tick, intact, latchedIgnited);
            if (isActive() && latchedIgnited && touches(site, body, blocks)) contact = snapshot();
        }
        // A later order may have archived this project or started work elsewhere.
        // Query only an already paid site at the player's body.
        for (var paid : projects.suspended()) {
            var gate = paid.work().site();
            if (paid.paid() != 10 || !touches(gate, body, blocks)
                    || !gate.allFrameCells().stream().allMatch(p -> blocks.apply(p).isOf(Blocks.OBSIDIAN))) continue;
            if (contact != null) {
                contact = null; // Ambiguous contact must not borrow either site's receipts.
                return;
            }
            contact = paid;
        }
    }

    private static boolean field(BlockState state, ShoreSite gate) {
        return state.isOf(Blocks.NETHER_PORTAL) && state.get(NetherPortalBlock.AXIS) == gate.along().getAxis();
    }

    private static boolean touches(ShoreSite gate, Box body, Function<BlockPos, BlockState> blocks) {
        var cells = gate.interiorCells();
        if (cells.stream().noneMatch(p -> body.intersects(new Box(p)))) return false;
        boolean touching = false;
        for (var p : cells) {
            var state = blocks.apply(p);
            if (!field(state, gate)) return false;
            var shape = state.getOutlineShape(net.minecraft.world.EmptyBlockView.INSTANCE, p);
            if (!shape.isEmpty() && body.intersects(shape.getBoundingBox().offset(p))) touching = true;
        }
        return touching;
    }

    /** Rejoin the paid build only after visiting its pad and checking the recorded work. */
    private RunStatus resume(ClientPlayerEntity player, ClientWorld world) {
        if (work.dock().getSquaredDistance(player.getBlockPos()) > 24 * 24)
            return fail("return to the paid portal worksite");
        if (!PortalWorksite.nearBank(site, player.getBlockPos()) || !dryFooting(player, world)) {
            statusText = "returning to the paid portal pad";
            navigateDryAroundPool(player, world, work.dock());
            return RunStatus.RUNNING;
        }
        tickTelemetry(world, currentTick);
        if (latchedFrameBlocks != (frameRequested ? placedFrame.size() : castFrameBlocks()))
            return fail("paid frame has changed, inspect the damaged site");
        if (activeWaterPos != null && !isStillWater(world, activeWaterPos)
                && stage != Stage.RECOVER_FRAME_WATER) {
            var repair = PortalProjects.restoreWater(site, stage, activeWaterPos);
            if (repair == null || !world.getBlockState(activeWaterPos).isAir()
                    || !containment(world).canWater(repair, activeWaterPos)) {
                unresolved = "missing coolant, recheck containment before resuming";
                return fail(unresolved);
            }
            activeWaterPos = null;
            setStage(repair);
        }
        var quote = survey(player.getBlockPos(), frameRequested, PortalSurvey.Stock.carried(player)).quote();
        if (!quote.ready()) return fail(quote.reason());
        rechecking = false;
        if (stage == Stage.ENTER_PORTAL && !latchedIgnited) setStage(Stage.DRAIN_INTERIOR);
        return RunStatus.RUNNING;
    }

    /** Advance portal shore-casting by one 20-TPS tick. */
    RunStatus tick(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        this.currentTick = currentTick;
        if (player == null || world == null || !player.isAlive()) {
            return fail("player or world unavailable");
        }
        if (!net.minecraft.world.World.OVERWORLD.equals(world.getRegistryKey())) {
            if (!net.minecraft.world.World.NETHER.equals(world.getRegistryKey()) || !enteringBuiltPortal())
                return fail("changed dimension outside portal entry");
            statusText = "arrived in the nether";
            clearActive();
            return RunStatus.COMPLETED;
        }
        motor.deliberateWork();
        if (bucketCooldownTicks > 0) bucketCooldownTicks--;
        totalTicks++;
        stageTicks++;

        if (gui.isBusy()) {
            gui.tick();
            statusText = "equipping portal gear";
            return RunStatus.RUNNING;
        }
        if (exchange != null) return settleExchange(player, world);
        if (pendingMaterial != null) {
            if (stage != Stage.PLACE_FRAME || player.isSneaking()) motor.requestSneak();
            BlockState placed = world.getBlockState(pendingPlacement);
            int now = GuiHands.countItem(player, pendingMaterial);
            if (handUse != null) {
                var result = settleHandUse(currentTick, placed, now,
                    PortalFrameUse.held(player.getInventory().getStack(handUse.slot())));
                if (result == RunStatus.RUNNING && handUse == null) tickTelemetry(world, currentTick);
                return result;
            }
            if (settleSupport(currentTick, placed, now)) tickTelemetry(world, currentTick);
            return RunStatus.RUNNING;
        }
        if (correctedPlacement != null)
            return fail("manual placement changed at " + correctedPlacement.toShortString());
        if (handProgress) {
            if (work.dock().getSquaredDistance(player.getBlockPos()) > 8 * 8) rechecking = true;
            route.memory().worked();
            handProgress = false;
        }
        if (totalTicks > 6000 || carry.expired(stageTicks) && stage != Stage.CLEAR_BANK) {
            return fail("no progress while " + statusText);
        }
        if (rechecking) return resume(player, world);

        tickTelemetry(world, currentTick);

        return switch (stage) {
            case IDLE, SCAN_SITE -> tickScanSite(player, world);
            case APPROACH_SITE -> tickApproachSite(player, world);
            case CHECK_SUPPLY -> tickCheckSupply(player, world);
            case CLEAR_BANK -> tickClearBank(player, world);
            case PREPARE_DRY -> tickPrepareDry(player, world);
            case PLACE_FRAME -> tickPlaceFrame(player, world);
            case RECOVER_FRAME_WATER -> recoverFrameWater(player, world);
            case OPEN_MOLD_LEFT -> tickMineSingleBlock(player, world, site.a0(), workStand(site.a1(), 1),
                Stage.POUR_MOLD_LEFT, "opening left foot pocket");
            case POUR_MOLD_LEFT -> tickPourLavaCell(player, world, site.a0(), site.a0().down(), Direction.UP,
                workStand(site.a1(), 1), null, null, false, Stage.CAST_BASE, "casting left foot");
            case OPEN_MOLD_RIGHT -> tickMineSingleBlock(player, world, site.a3(), workStand(site.a2(), 1),
                Stage.POUR_MOLD_RIGHT, "opening right foot pocket");
            case POUR_MOLD_RIGHT -> tickPourLavaCell(player, world, site.a3(), site.a3().down(), Direction.UP,
                workStand(site.a2(), 1), null, null, false, Stage.CAST_BASE, "casting right foot");

            case PLACE_DIVIDER -> tickPlaceCobble(player, world, site.a2(), workStand(site.a2(), 1),
                null, null, true, Stage.WET_BASE, "placing a temporary divider");
            case WET_BASE -> tickPlaceWater(player, world, site.waterTrench(), site.a2(), site.backAlong(),
                workStand(site.a1(), 1), null, null, Stage.WAIT_NEAR_FOOT, "cooling the first foot and pad");
            case WAIT_NEAR_FOOT -> tickWaitObsidian(player, world, site.a0(), true, Stage.OPEN_DIVIDER, "checking the first foot");
            case OPEN_DIVIDER -> tickMineSingleBlock(player, world, site.a2(), workStand(site.a2(), 1),
                Stage.WAIT_FAR_FOOT, "opening the divider for the second foot");
            case WAIT_FAR_FOOT -> tickWaitObsidian(player, world, site.a3(), true, Stage.MINE_TRENCH, "checking the second foot");

            // Separate foot pockets for the irregular basin.
            case MINE_FOOT0_PIT -> tickMineSingleBlock(player, world, site.waterFoot0(), site.a0().offset(site.shore(), 2).up(), Stage.WATER_FOOT0, "digging left shore water pocket");
            case WATER_FOOT0 -> tickPlaceWater(player, world, site.waterFoot0(), site.waterFoot0().down(), Direction.UP,
                site.a0().offset(site.shore(), 2).up(), null, null, Stage.WAIT_FOOT0, "pouring water for left passive foot");
            case WAIT_FOOT0 -> tickWaitObsidian(player, world, site.a0(), true, Stage.RECLAIM_FOOT0, "forming left passive obsidian foot");
            case RECLAIM_FOOT0 -> tickReclaimWater(player, world, site.waterFoot0(), site.a0().offset(site.shore(), 2).up(), null, null, Stage.MINE_FOOT1_PIT, "reclaiming water after left foot");

            case MINE_FOOT1_PIT -> tickMineSingleBlock(player, world, site.waterFoot1(), site.a3().offset(site.shore(), 2).up(), Stage.WATER_FOOT1, "digging right shore water pocket");
            case WATER_FOOT1 -> tickPlaceWater(player, world, site.waterFoot1(), site.waterFoot1().down(), Direction.UP,
                site.a3().offset(site.shore(), 2).up(), null, null, Stage.WAIT_FOOT1, "pouring water for right passive foot");
            case WAIT_FOOT1 -> tickWaitObsidian(player, world, site.a3(), true, Stage.RECLAIM_FOOT1, "forming right passive obsidian foot");
            case RECLAIM_FOOT1 -> tickReclaimWater(player, world, site.waterFoot1(), site.a3().offset(site.shore(), 2).up(), null, null,
                isStillLava(world, site.a1()) || isStillLava(world, site.a2()) ? Stage.PLACE_S1
                : backstopResumeStage(isSolidBackstop(world, site.a1().offset(site.inward())),
                    isSolidBackstop(world, site.a2().offset(site.inward())), isStillLava(world, site.a2())),
                "reclaiming water after right foot");

            // Complete the work pad before opening the bottom of the frame.
            // On deep y=-55 lava lakes, plug deep lava at a1.down()/a2.down() before WATER_BACK1/2 so it never forms premature passive obsidian!
            case PLACE_S1 -> (!Perception.isSolidSupport(world.getBlockState(site.a1().down()))
                    && !world.getBlockState(site.a1().down()).isOf(Blocks.OBSIDIAN))
                ? tickPlaceCobble(player, world, site.a1().down(), site.a1().offset(site.shore()).up(), null, null, true, Stage.PLACE_S1, "plugging deep lava floor #1")
                : tickPlaceCobble(player, world, site.s1(), site.a1().offset(site.shore()).up(), null, null, true, Stage.PLACE_S2, "clearing interior lava #1");
            case PLACE_S2 -> (!Perception.isSolidSupport(world.getBlockState(site.a2().down()))
                    && !world.getBlockState(site.a2().down()).isOf(Blocks.OBSIDIAN))
                ? tickPlaceCobble(player, world, site.a2().down(), site.a2().offset(site.shore()).up(), null, null, true, Stage.PLACE_S2, "plugging deep lava floor #2")
                : tickPlaceCobble(player, world, site.s2(), site.a2().offset(site.shore()).up(), null, null, true, Stage.MINE_S1, "clearing interior lava #2");
            case MINE_S1 -> tickMineSingleBlock(player, world, site.s1(), site.a1().offset(site.shore()).up(),
                isSolidBackstop(world, site.a1().offset(site.inward())) ? Stage.MINE_S2 : Stage.WATER_BACK1, "opening basin #1 for backstop");
            case WATER_BACK1 -> tickPlaceWater(player, world, site.waterBack1(), site.a1().down(), Direction.UP,
                site.a1().offset(site.shore()).up(), null, null, Stage.WAIT_BACK1, "casting obsidian backstop #1");
            case WAIT_BACK1 -> tickWaitObsidian(player, world, site.a1().offset(site.inward()), false, Stage.RECLAIM_BACK1, "solidifying obsidian backstop #1");
            case RECLAIM_BACK1 -> tickReclaimWater(player, world, site.waterBack1(), site.a1().offset(site.shore()).up(), null, null, Stage.MINE_S2, "reclaiming backstop #1 water");
            case MINE_S2 -> tickMineSingleBlock(player, world, site.s2(), site.a2().offset(site.shore()).up(),
                isSolidBackstop(world, site.a2().offset(site.inward())) ? Stage.MINE_TRENCH : Stage.WATER_BACK2, "opening basin #2 for backstop");
            case WATER_BACK2 -> tickPlaceWater(player, world, site.waterBack2(), site.a2().down(), Direction.UP,
                site.a2().offset(site.shore()).up(), null, null, Stage.WAIT_BACK2, "casting obsidian backstop #2");
            case WAIT_BACK2 -> tickWaitObsidian(player, world, site.a2().offset(site.inward()), false, Stage.RECLAIM_BACK2, "solidifying obsidian backstop #2");
            case RECLAIM_BACK2 -> tickReclaimWater(player, world, site.waterBack2(), site.a2().offset(site.shore()).up(), null, null, Stage.MINE_TRENCH, "reclaiming backstop #2 water");
            case MINE_TRENCH -> tickMineTrench(player, world);
            case WATER_TRENCH -> tickPlaceWater(player, world, site.waterTrench(), site.a1().offset(site.inward()), site.shore(),
                workStand(site.a1(), 1), null, null,
                needsTrenchFloorMine(world) ? Stage.MINE_TRENCH : Stage.CAST_BASE, "pouring enclosed trench water");
            case CAST_BASE -> tickBase(player, world);
            case RECLAIM_TRENCH -> tickReclaimWater(player, world, site.waterTrench(), workStand(site.a1(), 1), null, null,
                Stage.WATERFALL_SUPPORTS, "reclaiming trench water");

            case WATERFALL_SUPPORTS, CROSS_THRESHOLD, FEED_WATERFALL, CAST_WATERFALL, RECOVER_WATERFALL ->
                tickWaterfall(player, world, new ShoreWaterfall(site));


            case DRAIN_INTERIOR -> tickDrainInterior(player, world);
            case IGNITE -> tickIgnite(player, world);
            case ENTER_PORTAL -> tickEnterPortal(player, world);
        };
    }

    private RunStatus tickBase(ClientPlayerEntity player, ClientWorld world) {
        var ends = List.of(site.a1().down(), site.a2().down());
        if (observedPouredCells.containsAll(ends)) {
            if (!moldCast || observedPouredCells.containsAll(site.passiveCells())) {
                setStage(Stage.RECLAIM_TRENCH);
            } else {
                var end = site.passiveCells().stream().filter(p -> !observedPouredCells.contains(p))
                    .min(java.util.Comparator.comparingDouble(p -> player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(p))
                        + (motor.findAimPoint(p) == null ? 16 : 0))).orElseThrow();
                setStage(end.equals(site.a0()) ? Stage.OPEN_MOLD_LEFT : Stage.OPEN_MOLD_RIGHT);
            }
            return RunStatus.RUNNING;
        }
        if (!inPack(player, Items.LAVA_BUCKET)) return tickScoopLava(player, world, "the threshold");
        if (selectedPour == null) {
            var guard = containment(world);
            selectedPour = ends.stream().filter(p -> !observedPouredCells.contains(p))
                .min(java.util.Comparator.comparingDouble(p -> player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(p))
                    + (findAnyBucketPlaceAim(player, world, p) == null ? 32 : 0)
                    + (guard.canPour(p, activeWaterPos) ? 0 : 64))).orElseThrow();
        }
        return tickPourLavaCell(player, world, selectedPour, selectedPour.offset(site.inward()), site.shore(),
            workStand(selectedPour.up(), 1), null, null, true, Stage.CAST_BASE,
            "casting threshold at " + selectedPour.toShortString());
    }

    /** A correction can arrive even after the placement appeared stable.
     * Keep the paid frame and reclaim the source before repairing a wet guide. */
    boolean recheckGuide(BlockPos feet, Function<BlockPos, BlockState> blocks) {
        if (work.dock().getSquaredDistance(feet) > 8 * 8) return false;
        var missing = PortalGuide.missing(new ShoreWaterfall(site), stage, blocks);
        if (missing == null) return false;
        openings.release();
        setStage(activeWaterPos == null ? Stage.WATERFALL_SUPPORTS : Stage.RECOVER_WATERFALL);
        statusText = "rechecking guide support at " + missing.toShortString();
        return true;
    }

    private RunStatus tickWaterfall(ClientPlayerEntity player, ClientWorld world, ShoreWaterfall fall) {
        var feet = player.getBlockPos();
        if (recheckGuide(feet, world::getBlockState)) return RunStatus.RUNNING;
        if (stage == Stage.WATERFALL_SUPPORTS) {
            if (activeWaterPos != null) return fail("recover the active water before guide repair");
            if (route.overLanding(feet) && activeRouteDest != null) {
                navigateDryAroundPool(player, world, activeRouteDest);
                return RunStatus.RUNNING;
            }
            // Deep or irregular sites can contain temporary shore pits. Refill
            // them before placing either end of the water guide.
            for (var lip : List.of(site.waterFoot0(), site.waterFoot1())) {
                if (!ShoreWaterfall.solid(world.getBlockState(lip), lip))
                    return tickPlaceCobble(player, world, lip, lip.offset(site.shore()).up(), null, null, true,
                        Stage.WATERFALL_SUPPORTS, "restoring dry footing for the water guide");
            }
            var eye = player.getEyePos();
            var look = player.getRotationVec(1);
            var p = fall.nextSupport(guide, world::getBlockState, target -> {
                var hit = motor.findPlacementHit(target);
                var delta = (hit == null ? Vec3d.ofCenter(target) : hit.point()).subtract(eye);
                return (hit == null ? 24 : 0) + delta.length() - 3 * look.dotProduct(delta.normalize())
                    + (player.getBoundingBox().intersects(new Box(target)) ? 36 : 0);
            });
            if (p != null) {
                var stand = work.dock();
                boolean raised = guide.needsStep(fall, p, motor.findPlacementHit(p) != null, stageTicks);
                if (guide.expired(stageTicks)) return placementBlocked(player, p, "no verified guide placement");
                if (ShoreWaterfall.flame(world.getBlockState(p)) && motor.findAimPoint(p) != null) {
                    // A nearby pool can relight a cleared block. A fresh contact
                    // with the flame is required, never swing at its backstop.
                    statusText = "extinguishing fire at " + p.toShortString();
                    motor.requestSneak();
                    motor.mineBlock(p, false);
                    return RunStatus.RUNNING;
                }
                if (clearance.workingAt(p) || PlacementClearance.companion(p, perception.getObserved(p)) != null
                        || !world.getBlockState(p).isAir() && motor.findAimPoint(p) != null) {
                    var action = clearPlacement(player, world, p);
                    if (action != null) return action;
                }
                var walking = route.hasPlan() && stand.equals(activeRouteDest) ? route.currentPlan() : null;
                var alternate = guide.alternative(stageTicks, feet, observedProbe(), stand, walking, candidate ->
                    !candidate.equals(fall.channel()) && !candidate.equals(fall.source())
                        && pathfinder.search(perception, player, feet, PortalWorksite.dryApproach(perception, candidate),
                            DRY_WALK).complete());
                if (alternate != null) {
                    if (!feet.equals(alternate)) {
                        statusText = "trying another dry guide angle";
                        if (!navigateDryAroundPool(player, world, alternate))
                            return placementBlocked(player, p, "alternate guide approach blocked");
                        return RunStatus.RUNNING;
                    }
                    stand = alternate;
                    raised = false;
                }
                if (raised && (!dryFooting(player, world) || !feet.equals(fall.step().up()))) {
                    if (!Pathfinder.dry(world.getBlockState(fall.step().up()))
                            || !Pathfinder.dry(world.getBlockState(fall.step().up(2))))
                        return fail("blocked headroom above guide step at " + fall.step().toShortString());
                    statusText = "stepping onto the low curb to reach " + p.toShortString();
                    climbOneStepBlock(player, world, fall.step());
                    return RunStatus.RUNNING;
                }
                if (!PlacementClearance.outsideBody(p, player.supportingBlockPos.orElse(feet.down()), player.getBoundingBox())) {
                    statusText = "backing away from the support face";
                    navigateDryAroundPool(player, world, stand);
                    return RunStatus.RUNNING;
                }
                return tickPlaceCobble(player, world, p, stand, raised ? fall.step() : null, null, false,
                    Stage.WATERFALL_SUPPORTS, "building the water guide at " + p.toShortString());
            }
            setStage(Stage.CROSS_THRESHOLD);
            return RunStatus.RUNNING;
        }
        if (checkingPaidPad() && activeWaterPos == null) {
            if (openings.active() != null) return tickOpening(player, world);
            var blocked = fall.blockedTread(world::getBlockState);
            if (blocked != null) {
                if (stageTicks > 100) return fail("working platform still obstructed at " + blocked.toShortString());
                var seen = perception.getObserved(blocked);
                if (!fall.canClearLight(blocked, seen, world::getBlockState)) {
                    if (++blockedAimTicks > 24) return fail("no current view of the obstructed platform");
                    statusText = "rechecking clearance on the cooled platform";
                    motor.lookAtPoint(Vec3d.ofCenter(blocked), Motor.LookMode.FINE);
                    perception.inspectChannelPoint(Vec3d.ofCenter(blocked));
                    return RunStatus.RUNNING;
                }
                blockedAimTicks = 0;
                var direct = new PortalOpening.Step(feet, blocked, true);
                if (!openings.available(direct) || underfoot(player, blocked) || motor.findAimPoint(blocked) == null) {
                    var probe = observedProbe();
                    var walks = PortalWorksite.walks(probe, feet, 5, Set.of(fall.pad(), fall.alternate()));
                    direct = openings.next(probe, walks, List.of(blocked), true);
                }
                if (direct == null) return fail("no safe contact with the light on the working platform");
                openings.begin(direct, currentTick);
                return tickOpening(player, world);
            }
        }
        if (stage == Stage.CROSS_THRESHOLD) {
            statusText = "checking the cooled working platform";
            if (!fall.openChannel(world::getBlockState)) {
                motor.lookAtPoint(Vec3d.ofCenter(site.a2()), Motor.LookMode.FINE);
                if (stageTicks > 50) return fail("blocked water channel, threshold or working platform");
                return RunStatus.RUNNING;
            }
            // Enter the dry, one-deep aperture on the open side. The two
            // cooled cells form a level platform with a clear way back.
            if (!feet.equals(fall.pad()) || !dryFooting(player, world)) {
                if (stageTicks > 120) return fail("no safe step onto the cooled platform");
                statusText = "crossing the dry threshold";
                navigateDryAroundPool(player, world, fall.pad());
                return RunStatus.RUNNING;
            }
            setStage(Stage.FEED_WATERFALL);
        }
        // A blocked pickup angle doesn't put lava in the bucket. Choose
        // another observed rim from here instead of walking back empty.
        if (moldCast && stage == Stage.CAST_WATERFALL && carry.fetching() && !inPack(player, Items.LAVA_BUCKET))
            return tickScoopLava(player, world, "a remaining frame block");
        if (!fall.canStand(feet, world::getBlockState)) {
            if (carry.lost(stageTicks, feet, fall.pad(), dryFooting(player, world)))
                return fail("no closer dry footing on the way back to the cooled platform");
            statusText = "returning to the cooled platform";
            navigateDryAroundPool(player, world, fall.pad());
            return RunStatus.RUNNING;
        }
        if (carry.returning() && dryFooting(player, world)) {
            carry.arrived(stageTicks);
            route.clear();
        }
        if (stage == Stage.FEED_WATERFALL) {
            if (!ShoreWaterfall.solid(world.getBlockState(fall.arm()), fall.arm())) {
                guide.needsStep(fall, fall.arm(), motor.findPlacementHit(fall.arm()) != null, stageTicks);
                if (guide.expired(stageTicks)) return placementBlocked(player, fall.arm(), "no verified corner support");
                var other = guide.alternative(stageTicks, feet, observedProbe(), p -> fall.canStand(p, world::getBlockState));
                return tickPlaceCobble(player, world, fall.arm(), other == null ? fall.pad() : other, null, null, false,
                    Stage.FEED_WATERFALL, "extending the arm over the corner");
            }
            return tickPlaceWater(player, world, fall.source(), fall.tower().up(3), site.backAlong(),
                fall.alternate(), null, null, Stage.CAST_WATERFALL, "feeding the channel behind the frame");
        }
        if (stage == Stage.RECOVER_WATERFALL) {
            return tickReclaimWater(player, world, fall.source(), fall.alternate(), null, null,
                PortalGuide.afterWater(fall, observedPouredCells), "reclaiming the waterfall");
        }
        if (observedPouredCells.containsAll(fall.upper())) {
            setStage(Stage.RECOVER_WATERFALL);
            return RunStatus.RUNNING;
        }
        if (padTarget != null && (!padTarget.equals(feet) || player.isTouchingWater())) {
            if (!fall.canStand(padTarget, world::getBlockState)) return fail("blocked second casting stance");
            motor.walkOnWorkPad();
            motor.moveToward(Vec3d.ofBottomCenter(padTarget), false, false, true, false);
            statusText = "adjusting the casting angle";
            return RunStatus.RUNNING;
        }
        if (!inPack(player, Items.LAVA_BUCKET))
            return tickScoopLava(player, world, "a remaining frame block");
        var eye = player.getEyePos();
        var forward = player.getRotationVec(1);
        selectedPour = fall.select(observedPouredCells, selectedPour, world::getBlockState, p -> {
            if (player.getBoundingBox().intersects(new Box(p))) return Double.POSITIVE_INFINITY;
            var hit = findAnyBucketPlaceAim(player, world, p);
            if (hit == null) return Double.POSITIVE_INFINITY;
            var ray = hit.point().subtract(eye);
            return 1 - forward.dotProduct(ray.normalize()) + .04 * ray.length();
        });
        BlockPos target = selectedPour;
        if (target == null) {
            statusText = "checking cooled faces from the working platform";
            if (carry.atFace(stageTicks) > 100) return fail("no visible cooled face on remaining frame");
            if (carry.atFace(stageTicks) >= 12 && padTarget == null) {
                padTarget = feet.equals(fall.pad()) ? fall.alternate() : fall.pad();
            }
            return RunStatus.RUNNING;
        }
        BucketPlaceAim hit = findAnyBucketPlaceAim(player, world, target);
        if (hit == null) return RunStatus.RUNNING;
        BlockPos other = feet.equals(fall.pad()) ? fall.alternate() : fall.pad();
        return tickPourLavaCell(player, world, target, hit.support(), hit.face(), other, null, null, false,
            Stage.CAST_WATERFALL, "casting " + (target.getY() == fall.arm().getY() ? "lintel" : "pillar")
                + " from the cooled platform");
    }

    private BlockPos workStand(BlockPos base, int depth) {
        if (moldCast) return base.offset(site.inward(), depth).up();
        BlockPos pad = base.offset(site.shore(), depth);
        return work.method() == Method.SHORE ? pad.up() : pad;
    }

    /**
     * Pure resume decision for the stage-2 backstop sequence. Interior cell a2 must be plugged with
     * cobble (PLACE_S2) before MINE_S2 whenever it still holds lava; otherwise WATER_BACK2 would pour
     * onto interior lava and turn a portal interior cell into obsidian.
     */
    static Stage backstopResumeStage(boolean a1BackstopSolid, boolean a2BackstopSolid, boolean a2StillLava) {
        if (!a1BackstopSolid) return Stage.PLACE_S1;
        if (!a2BackstopSolid) return a2StillLava ? Stage.PLACE_S2 : Stage.MINE_S2;
        return Stage.MINE_TRENCH;
    }

    private void setStage(Stage next) {
        stage = next;
        cutTool.clear();
        if (next == Stage.PLACE_DIVIDER) dividerRetries = 0;
        selectedPour = null;
        recheckSource = null;
        guide.clear();
        clearance.clear();
        if (next == Stage.DRAIN_INTERIOR) {
            aperture = List.of();
            lastDrainChange = 0;
        }
        castSurvey = frameSurvey = null;
        stageTicks = 0;
        previousAim = null;
        approach = null;
        activeRouteDest = null;
        lavaScoopStuckTicks = blockedAimTicks = 0;
        carry.reset();
        padTarget = null;
        preparationTarget = null;
        route.clear();
    }

    // ===================== STAGE 0: SCAN OBSERVED LAVA POOL =====================

    /** A placement order may replace an interrupted cast. Recover the known
     * coolant and let the flow settle before choosing any new block. */
    private RunStatus recoverFrameWater(ClientPlayerEntity player, ClientWorld world) {
        if (activeWaterPos != null && isStillWater(world, activeWaterPos)) {
            var fall = new ShoreWaterfall(site);
            var stand = activeWaterPos.equals(fall.source()) ? fall.alternate() : work.dock();
            return tickReclaimWater(player, world, activeWaterPos, stand, null, null,
                Stage.RECOVER_FRAME_WATER, "recovering coolant before placing obsidian");
        }
        activeWaterPos = null;
        var wet = java.util.stream.Stream.concat(plannedFrame.stream(), site.interiorCells().stream())
            .filter(p -> world.getBlockState(p).getFluidState().isIn(FluidTags.WATER)).findFirst();
        if (wet.isPresent()) {
            statusText = "waiting for water to clear at " + wet.get().toShortString();
            return stageTicks > 180 ? fail("water still covering the frame") : RunStatus.RUNNING;
        }
        setStage(Stage.PLACE_FRAME);
        return RunStatus.RUNNING;
    }

    private PortalSurvey framePrice(PortalWorksite plan, Set<BlockPos> paid, CellProbe probe,
                                   PortalSurvey.Stock stock, PortalSurvey.Progress progress, String obstacle,
                                   Stage phase, BlockPos feet) {
        obstacle = placementObstacle(plan, feet, obstacle);
        for (var p : plan.site().allFrameCells()) {
            if (paid.contains(p)) continue;
            var state = probe.observed(p);
            if (state != null && state.isOf(Blocks.OBSIDIAN)) {
                obstacle = (obstacle == null ? "" : obstacle + ", ")
                    + "obsidian without a confirmed placement at " + p.toShortString();
                break;
            }
        }
        int cost = CarriedFrame.remaining(plan, probe, paid);
        if (cost < 0) obstacle = (obstacle == null ? "" : obstacle + ", ")
            + "no reachable support arrangement for the remaining frame";
        var priced = new PortalWorksite(plan.site(), Method.FRAME, plan.clear(), plan.fill(),
            Math.max(0, cost), plan.dockOverride());
        var left = new PortalSurvey.Progress(paid.size(), 0, 0, progress.wet(), progress.lit(), false);
        return PortalSurvey.price(priced, stock, PortalSupply.EMPTY, lastScanReport, left, obstacle,
            0, probe, phase, paid);
    }

    /** Work already on a cooled tread need not cross a running waterfall
     * to prove it can stand on the far side. Elsewhere require the same
     * complete dry approach used to return to the dock. */
    private boolean paidAccess(PortalWorksite plan, BlockPos feet) {
        if (feet.equals(plan.dock())) return true;
        if (plan.method() != Method.FRAME || plan.dockOverride() != null) {
            var fall = new ShoreWaterfall(plan.site());
            if (feet.equals(fall.pad()) || feet.equals(fall.alternate())) return true;
        }
        return pathfinder.search(perception, null, feet,
            PortalWorksite.dryApproach(perception, plan.dock()), DRY_WALK).complete();
    }

    private String paidObstacle(PortalProjects.Saved candidate, BlockPos feet, CellProbe probe) {
        var obstacle = placementObstacle(candidate.work(), feet, candidate.problem(probe));
        if (obstacle == null && candidate.near(feet) && !paidAccess(candidate.work(), feet))
            return "no witnessed route to the paid portal pad";
        return obstacle;
    }

    private PortalSurvey handPrice(PortalProjects.Saved cast, BlockPos feet, CellProbe probe, PortalSurvey.Stock stock) {
        var finish = cast.frame() ? cast : cast.handFinish();
        if (finish == null) {
            var reason = cast.problem(probe);
            if (reason == null) reason = "recheck the quoted cast before changing methods";
            var quote = new Quote(false, false, true, "frame", reason, 0, 0, 0, 0, 0,
                false, false, false, cast.work().dock(), false);
            return new PortalSurvey(cast.work(), quote, lastScanReport, Integer.MAX_VALUE);
        }
        var obstacle = paidObstacle(finish, feet, probe);
        return framePrice(finish.work(), finish.placed(), probe, stock, finish.progress(),
            obstacle != null ? obstacle : finish.obstacle(feet), finish.stage(), feet);
    }

    PortalSurvey survey(BlockPos feet, boolean frame, PortalSurvey.Stock stock) {
        CellProbe probe = observedProbe();
        if (isActive() && work != null && frameRequested == frame) {
            var progress = new PortalSurvey.Progress(placedFrame.size(), observedPouredCells.size(),
                paidSupports.size(), activeWaterPos != null, latchedIgnited,
                stage.ordinal() < Stage.WATERFALL_SUPPORTS.ordinal());
            var supply = PortalSupply.from(work, probe, perception.observedLava(), skippedLavaCells, failedApproaches);
            String obstacle = handUse == null ? unresolved : "checking the pending obsidian placement";
            if (correctedPlacement != null) obstacle = "manual placement changed at " + correctedPlacement.toShortString();
            if (obstacle == null && work.dock().getSquaredDistance(feet) > 24 * 24)
                obstacle = "return to the paid portal worksite and recheck access";
            if (frame) return framePrice(work, placedFrame, probe, stock, progress, obstacle, stage, feet);
            return PortalSurvey.price(work, stock, supply, lastScanReport, progress,
                placementObstacle(work, feet, obstacle), 0, probe, stage, observedPouredCells);
        }
        PortalSurvey paid = null;
        boolean blocked = false;
        if (frame && !frameRequested && isActive() && invested() && latchedFrameBlocks > 0)
            return handPrice(snapshot(), feet, probe, stock);
        if (frame && handSite != null && !isActive()) {
            var cast = projects.at(handSite);
            if (cast == null) return PortalSurvey.unavailable("quoted portal cast is no longer available", lastScanReport);
            return handPrice(cast, feet, probe, stock);
        }
        if (!isActive() && hasWork(frame)) {
            for (var candidate : projects.options(frame, feet)) {
                var obstacle = paidObstacle(candidate, feet, probe);
                boolean impaired = obstacle != null;
                if (obstacle == null) obstacle = candidate.obstacle(feet);
                var price = frame
                    ? framePrice(candidate.work(), candidate.placed(), probe, stock,
                        candidate.progress(), obstacle, candidate.stage(), feet)
                    : PortalSurvey.price(candidate.work(), stock,
                        PortalSupply.from(candidate.work(), probe, perception.observedLava(),
                            candidate.spent(), Set.of()), lastScanReport,
                        candidate.progress(), obstacle, 0, probe, candidate.stage(), candidate.poured());
                if (price.quote().ready()) return price;
                if (paid == null || (blocked != impaired ? blocked : price.betterThan(paid))) {
                    paid = price;
                    blocked = impaired;
                }
            }
        }
        // A timeout does not repair a curb. Reconsider site-level access only from
        // another approach, and require a changed support even for overlapping pads.
        if (rejectedFrom != null && rejectedFrom.getSquaredDistance(feet) > 4) {
            rejectedSites.clear();
            rejectedFrom = null;
        }
        blockedSupports.removeIf(probe::isSolid);
        var result = PortalSurvey.find(probe, perception.observedLava(), feet, stock, frame,
            rejectedSites, blockedSupports, skippedLavaCells, failedApproaches, projects::separate, openings);
        if (!frame) {
            ScanReport r = result.report();
            lastScanReport = new ScanReport(r.observedLavaTotal(), r.stillLavaCount(), r.candidatesChecked(),
                r.rejectedFloor(), r.rejectedFeet(), r.rejectedCeiling(), r.rejectedBank(),
                r.rejectedNearbyLava(), r.rejectedPrepLimit(), result.quote().validSite());
        }
        var selected = blocked && result.work() != null ? result : PortalProjects.choose(paid, result, feet);
        var other = selected == paid ? result : paid;
        if (other == null || other.work() == null && other.opening() == null) return selected;
        return new PortalSurvey(selected.work(), selected.quote().withAlternative(other.quote()),
            selected.report(), selected.cost(), selected.opening());
    }

    private RunStatus tickScanSite(ClientPlayerEntity player, ClientWorld world) {
        if (openings.active() != null) return tickOpening(player, world);
        if (player.isOnGround() && !player.isTouchingWater() && !player.isInLava() && !route.hasPlan()) {
            var tread = PortalWorksite.surveyTread(observedProbe(), player.getBlockPos(),
                player.supportingBlockPos.orElse(null), player.getBoundingBox());
            if (tread != null && isSolidBackstop(world, tread.down())) {
                if (++scanTicks > 100) return fail("could not regain footing to survey the bank");
                statusText = "stepping back onto the bank";
                motor.moveToward(Vec3d.ofBottomCenter(tread), false, false, true, false);
                return RunStatus.RUNNING;
            }
        }
        scanTicks++;
        if (bankLookTicks > 0) {
            // A whole row of proposed lava plugs can be a sign we have not seen
            // both ends of a cheaper natural lip. Inspect both from this tread.
            motor.requestSneak();
            motor.lookAtPoint(Vec3d.ofCenter(bankLookTicks > 18 ? inspectedLeft : inspectedRight), Motor.LookMode.SCAN);
            statusText = "checking the natural rim before filling the pool";
            if (--bankLookTicks == 0) scanTicks = 11;
            return RunStatus.RUNNING;
        }
        if (player.isOnGround() && (scanTicks == 1 || scanTicks % 12 == 0)) {
            var proposal = survey(player.getBlockPos(), frameRequested, PortalSurvey.Stock.carried(player));
            if (proposal.opening() != null) {
                openings.begin(proposal, currentTick);
                route.clear();
                return tickOpening(player, world);
            }
            if (proposal.quote().validSite() && !proposal.quote().ready()) return fail(proposal.quote().reason());
            if (proposal.quote().ready()) {
                if (inspectedLeft == null && proposal.work().displacesBank(observedProbe())) {
                    var candidate = proposal.work().site();
                    inspectedLeft = candidate.a0().offset(candidate.backAlong()).offset(candidate.shore(), 2);
                    inspectedRight = candidate.a3().offset(candidate.along()).offset(candidate.shore(), 2);
                    bankLookTicks = 36;
                    route.clear();
                    return RunStatus.RUNNING;
                }
                work = proposal.work();
                placedFrame.clear();
                paidSupports.clear();
                site = work.site();
                plannedFrame = site.allFrameCells();
                usedShoreCast = !frameRequested;
                moldCast = work.method() == Method.MOLD;
                observedPassiveCells.clear();
                observedPouredCells.clear();
                latchedFrameBlocks = 0;
                latchedIgnited = false;
                statusText = "preparing " + (frameRequested ? "frame" : castMethod()) + " site";
                checkedSupply = false;
                setStage(Stage.APPROACH_SITE);
                return RunStatus.RUNNING;
            }
        }
        BlockPos feet = player.getBlockPos();
        BlockPos lava = frameRequested ? null : perception.nearestObserved(perception.observedLava(), feet, 48, null);
        if (lava != null && !route.hasPlan() && player.isOnGround() && scanTicks >= nextRimTick && scanTicks <= 100
                && surveyedRims.size() < 5) {
            surveyedRims.add(feet);
            CellProbe probe = observedProbe();
            var approach = PortalWorksite.nextRim(probe, perception.observedLava(), feet, surveyedRims);
            nextRimTick = scanTicks + 24;
            if (approach != null) {
                surveyedRims.add(approach.bestNode());
                route.setPlan(approach);
            }
        }
        if (route.hasPlan() && surveyedRims.contains(route.currentPlan().bestNode())) {
            statusText = "checking another dry view of the lava bank";
            if (route.tick(currentTick, false) != RouteExecutor.Status.RUNNING) {
                route.clear();
                nextRimTick = scanTicks + 20;
            }
            return RunStatus.RUNNING;
        }
        if (lava != null && feet.getSquaredDistance(lava) > 5.5 * 5.5) {
            statusText = "seeking a witnessed route to the lava rim";
            if (!route.hasPlan() && (scanTicks == 1 || scanTicks % 20 == 0)) {
                Pathfinder.Plan plan = pathfinder.search(perception, player, feet, Pathfinder.Goal.near(lava.up(), 3),
                    Pathfinder.Options.travel(0, false));
                if (!plan.isEmpty()) route.setPlan(plan);
                else return fail("no witnessed approach to lava rim; elevation difference "
                    + Math.abs(feet.getY() - lava.getY()) + " blocks");
            }
            if (route.hasPlan()) {
                RouteExecutor.Status st = route.tick(currentTick, false);
                if (st == RouteExecutor.Status.STUCK || st == RouteExecutor.Status.INVALIDATED) {
                    return fail("blocked approach to lava rim");
                }
                if (st == RouteExecutor.Status.COMPLETE) route.clear();
            } else motor.lookAtPoint(Vec3d.ofCenter(lava), Motor.LookMode.SCAN);
        } else {
            statusText = frameRequested ? "surveying a dry frame pad" : "checking dry paths to lava sources";
            float yaw = lava == null ? player.getYaw() : (float) Math.toDegrees(
                Math.atan2(player.getX() - lava.getX() - .5, lava.getZ() + .5 - player.getZ()));
            motor.lookAroundHumanized(yaw, 38f, 42f, 14f, currentTick, Motor.LookMode.SCAN);
            if (scanTicks > 100 && (surveyedRims.isEmpty() || scanTicks >= nextRimTick)) return fail(frameRequested
                ? "no safe dry pad with room for a recessed threshold, step and corner supports"
                : "no reachable, supplied shore or mold; " + lastScanReport.summary());
        }
        return RunStatus.RUNNING;
    }

    private boolean checkingPaidPad() {
        return stage == Stage.CROSS_THRESHOLD || stage == Stage.FEED_WATERFALL;
    }

    private boolean permittedOpening(BlockPos p, ClientWorld world) {
        return !checkingPaidPad() || activeWaterPos == null && new ShoreWaterfall(site)
            .canClearLight(p, perception.getObserved(p), world::getBlockState);
    }

    private RunStatus tickOpening(ClientPlayerEntity player, ClientWorld world) {
        var step = openings.active();
        Stage preparing = stage;
        var probe = observedProbe();
        var p = step.target();
        var feet = player.getBlockPos();
        boolean changed = step.cut() ? probe.isPassableAir(p) : !probe.unknown(p);
        boolean lowering = step.cut() && p.getY() < step.stand().getY();
        boolean exposed = lowering && changed && probe.unknown(p.down());
        if (openings.awaitingLight()) {
            boolean empty = world.getBlockState(p).isAir();
            boolean confirmed = openings.cleared(currentTick, changed && empty);
            if ((changed || empty) && !confirmed) {
                if (openings.expired(currentTick) || openings.stalled(currentTick, 0)) return finishOpening(false);
                motor.requestSneak();
                statusText = "confirming torch clearance at " + p.toShortString();
                perception.inspectChannelPoint(Vec3d.ofCenter(p));
                return RunStatus.RUNNING;
            }
        }
        if (changed && !exposed || openings.expired(currentTick) || projects.protects(p)
                || !changed && step.cut() && (!probe.isClearableDryBlock(p) || !permittedOpening(p, world))) {
            return finishOpening(changed);
        }
        if (!feet.equals(step.stand())) {
            statusText = "approaching the dry side of the bank";
            if (!route.hasPlan() && player.isOnGround()) {
                var walks = PortalWorksite.walks(probe, feet, 12);
                if (!walks.containsKey(step.stand())) return failedOpeningWalk();
                route.setPlan(PortalWorksite.path(walks, step.stand()));
            }
            if (route.hasPlan()) {
                var result = route.tick(currentTick, false);
                if (result == RouteExecutor.Status.INVALIDATED || result == RouteExecutor.Status.STUCK)
                    return failedOpeningWalk();
                if (result != RouteExecutor.Status.RUNNING) route.clear();
            }
            return RunStatus.RUNNING;
        }
        route.clear();
        motor.requestSneak();
        if (openings.stalled(currentTick, motor.breakingProgress(p))) return finishOpening(changed);
        if (exposed || !step.cut() || motor.findAimPoint(p) == null) {
            if (openings.inspected()) return finishOpening(changed);
            var target = exposed ? p.down() : p;
            boolean cut = step.cut() && !exposed;
            var point = exposed ? PortalOpening.floorView(feet, target, openings.views()) : step.aim(openings.views());
            statusText = (cut ? "checking cut angle at " : "checking dry floor at ") + target.toShortString();
            motor.lookAtPoint(point, Motor.LookMode.FINE);
            if (player.getRotationVec(1).dotProduct(point.subtract(player.getEyePos()).normalize()) > .94) {
                perception.inspectChannelPoint(point);
                openings.sample();
            }
            return RunStatus.RUNNING;
        }
        if (!dryFooting(player, world) || !player.isSneaking()) return RunStatus.RUNNING;
        if (lowering && underfoot(player, p) && isSolidBackstop(world, step.stand().down())) {
            motor.moveToward(cutRetreat(step.stand(), p), false, false, true, false);
            return RunStatus.RUNNING;
        }
        if (!safeCut(world, p) || underfoot(player, p) || !escape(player, world, p)
                || lowering && !isSolidBackstop(world, p.down())) {
            return finishOpening(false);
        }
        RunStatus tools = prepareCut(player, world, p);
        if (tools != null) return tools;
        if (ShoreWaterfall.light(perception.getObserved(p))) openings.removingLight();
        statusText = "opening dry access at " + p.toShortString();
        motor.minePassage(p, () -> stage == preparing && openings.active() == step
            && dryFooting(player, world) && !underfoot(player, p) && safeCut(world, p)
            && (!lowering || isSolidBackstop(world, p.down()))
            && !projects.protects(p) && permittedOpening(p, world) && escape(player, world, p));
        return RunStatus.RUNNING;
    }

    private RunStatus failedOpeningWalk() {
        openings.walkFailed();
        return endOpening();
    }

    private RunStatus finishOpening(boolean changed) {
        if (!changed && !client.player.getBlockPos().equals(openings.active().stand())) return failedOpeningWalk();
        openings.finish(changed);
        return endOpening();
    }

    private RunStatus endOpening() {
        scanTicks = 0;
        if (checkingPaidPad()) route.clear();
        else setStage(stage);
        return RunStatus.RUNNING;
    }

    private static boolean isSolidBackstop(ClientWorld world, BlockPos pos) {
        BlockState st = world.getBlockState(pos);
        return Perception.isSolidSupport(st) && st.getFluidState().isEmpty();
    }

    private RunStatus tickApproachSite(ClientPlayerEntity player, ClientWorld world) {
        statusText = "walking to the surveyed portal pad";
        if (player.isOnGround() && player.getBlockPos().equals(work.dock())) {
            if (!dryFooting(player, world)) return fail("lost dry pad on approach");
            var price = survey(player.getBlockPos(), frameRequested, PortalSurvey.Stock.carried(player));
            if (!price.quote().ready()) return fail(price.quote().reason());
            int needed = (moldCast ? 10 : 8) - GuiHands.countItem(player, Items.LAVA_BUCKET);
            if (!frameRequested && !checkedSupply && price.quote().sources() == needed && needed > 0) {
                setStage(Stage.CHECK_SUPPLY);
            } else setStage(Stage.CLEAR_BANK);
        } else if (stageTicks > 160) {
            return fail("blocked approach to the surveyed pad");
        } else {
            navigateDryAroundPool(player, world, work.dock());
        }
        return RunStatus.RUNNING;
    }

    private PortalSupply currentSupply() {
        return PortalSupply.from(work, observedProbe(), perception.observedLava(), skippedLavaCells, failedApproaches);
    }

    /** Inspect the most marginal approach on an exactly supplied pad before the first irreversible edit. */
    private RunStatus tickCheckSupply(ClientPlayerEntity player, ClientWorld world) {
        statusText = "checking last available bucket angle";
        if (approach == null) {
            var supply = currentSupply();
            int needed = (moldCast ? 10 : 8) - GuiHands.countItem(player, Items.LAVA_BUCKET);
            if (supply.missing(needed, !moldCast) > 0) return fail("insufficient usable lava after checking the rim");
            approach = supply.limiting(needed, recheckSource);
            recheckSource = null;
            if (approach == null) {
                checkedSupply = true;
                setStage(Stage.APPROACH_SITE);
                return RunStatus.RUNNING;
            }
        }
        if (!approach.accessible(observedProbe())) {
            abandonAngle();
        } else if (!player.getBlockPos().equals(approach.stand())) {
            if (!navigateDryAroundPool(player, world, approach.stand())) abandonAngle();
        } else {
            motor.lookAtPoint(Vec3d.ofCenter(approach.source()), Motor.LookMode.FINE);
            if (motor.workPoseReady() && dryFooting(player, world)) {
                if (!currentSupply().canReturn(work, player.getBlockPos(), observedProbe(), world::getBlockState)) {
                    abandonAngle();
                } else if (canSeeLiquidSource(player, world, approach.source(), false)) {
                    checkedSupply = true;
                    setStage(Stage.APPROACH_SITE);
                } else if (++blockedAimTicks > 8) abandonAngle();
            }
        }
        return RunStatus.RUNNING;
    }

    private void abandonAngle() {
        if (stage == Stage.CHECK_SUPPLY) recheckSource = approach.source();
        failedApproaches.add(approach);
        activeRouteDest = null;
        previousAim = null;
        castSurvey = null;
        approach = null;
        lavaScoopStuckTicks = blockedAimTicks = 0;
        route.clear();
    }

    private RunStatus tickClearBank(ClientPlayerEntity player, ClientWorld world) {
        if (!PortalWorksite.nearBank(site, player.getBlockPos())) return rejectBank("left work pad before preparation", null);
        CellProbe probe = observedProbe();
        if (moldCast && openings.active() != null) return tickOpening(player, world);
        // Revealing the wall of a recess may expose more rock or a missing
        // floor. Recompute the footprint before paying for the basin.
        // The cap may just have been cut. Inspect the newly exposed floor
        // before rejecting it or treating the old fill estimate as permission.
        var covered = new ArrayList<BlockPos>();
        var pad = moldCast ? PortalWorksite.basin(probe, site, covered) : work;
        if (pad == null) return rejectBank("lost dry floor while opening the mold", null);
        BlockPos occluded = null;
        var cuts = moldCast ? PortalOpening.nearGaze(pad.clear(), player.getEyePos(), player.getRotationVec(1)) : pad.clear();
        for (BlockPos p : cuts) {
            if (probe.unknown(p) || probe.isPassableAir(p)) continue;
            if (!probe.isClearableDryBlock(p)) return rejectBank("unsafe bank obstruction at " + p.toShortString(), null);
            var direct = new PortalOpening.Step(player.getBlockPos(), p, true);
            if (underfoot(player, p) || motor.findAimPoint(p) == null || moldCast && !openings.available(direct)) {
                if (occluded == null) occluded = p;
                continue;
            }
            if (moldCast) {
                openings.begin(direct, currentTick);
                return tickOpening(player, world);
            }
            return prepareCell(player, world, p, false);
        }
        List<BlockPos> patches = new ArrayList<>();
        BlockPos inspect = null;
        for (BlockPos p : pad.fill()) {
            if (probe.isSolid(p)) continue;
            // A covered pocket is inaccessible until the pit or drain is opened.
            if (work.method() == Method.SHORE && p.getY() < site.a0().getY() && probe.isSolid(p.up())) continue;
            if (probe.unknown(p)) {
                // Covered subfloors are checked on exposure. Never step onto the cap
                // hypothesis or place into an unobserved hole.
                if (work.method() == Method.SHORE && p.getY() < site.a0().getY()) continue;
                if (inspect == null) inspect = p;
                continue;
            }
            boolean patchable = work.method() == Method.SHORE
                ? probe.isPassableAir(p) || probe.isStillLava(p)
                : probe.isPassableAir(p) && probe.isSolid(p.down());
            if (!patchable) return rejectBank("unsafe floor at " + p.toShortString(), p);
            // Don't cap a deep, exposed pocket before plugging its floor.
            if (patches.contains(p.down())) continue;
            patches.add(p);
        }
        if (!patches.isEmpty()) {
            if (patches.contains(preparationTarget)) return prepareCell(player, world, preparationTarget, true);
            for (BlockPos p : patches) {
                if (motor.findPlacementHit(p) != null) return prepareCell(player, world, p, true);
            }
            BlockRepair repair = BlockRepair.choose(probe, player.getBlockPos(), patches);
            if (repair != null) return prepareCell(player, world, repair.target(), true);
        }
        if (moldCast && (occluded != null || !covered.isEmpty())) {
            var walks = PortalWorksite.walks(probe, player.getBlockPos(), 5);
            var step = openings.next(probe, walks, pad.clear(), true);
            if (step == null) step = openings.next(probe, walks, covered, false);
            if (step == null) return rejectBank("no dry view of the remaining mold clearance", null);
            openings.begin(step, currentTick);
            return tickOpening(player, world);
        }
        if (occluded != null) return prepareCell(player, world, occluded, false);
        if (inspect != null) {
            if (probe.isClearableDryBlock(inspect.up())) return prepareCell(player, world, inspect.up(), false);
            if (!inspect.equals(preparationTarget)) {
                preparationTarget = inspect;
                preparationSince = totalTicks;
            }
            if (totalTicks - preparationSince > 30) return rejectBank("cannot verify bank floor at " + inspect.toShortString(), inspect);
            motor.lookAtPoint(Vec3d.ofCenter(inspect), Motor.LookMode.SCAN);
            statusText = "inspecting exposed bank floor";
            return RunStatus.RUNNING;
        }
        if (!patches.isEmpty()) {
            return prepareCell(player, world, patches.getFirst(), true);
        }
        if (work.method() == Method.SHORE) {
            if (!probe.isStillLava(site.a0()) || !probe.isStillLava(site.a3())) return rejectBank("passive foot source lost", null);
            BlockPos stand = workStand(site.a0(), 2);
            if (!player.getBlockPos().equals(stand)) {
                if (!stand.equals(preparationTarget)) {
                    preparationTarget = stand;
                    preparationSince = totalTicks;
                    route.clear();
                }
                if (totalTicks - preparationSince > 100) return rejectBank("no safe route to the prepared bank", null);
                statusText = "approaching the prepared bank";
                navigateDryAroundPool(player, world, stand);
                return RunStatus.RUNNING;
            }
            boolean simple = probe.isStillLava(site.a1()) && probe.isStillLava(site.a2())
                && new ShoreWaterfall(site).containedBase(world::getBlockState);
            int minimum = new ShoreWaterfall(site).supports().size() + (simple ? 1 : 2
                + (probe.isSolid(site.a1()) ? 0 : 1) + (probe.isSolid(site.a2()) ? 0 : 1));
            if (PortalSurvey.Stock.carried(player).supports() < minimum)
                return rejectBank("bank needs " + minimum + " remaining supports", null);
            setStage(simple ? Stage.PLACE_DIVIDER : Stage.MINE_FOOT0_PIT);
        } else {
            var stock = PortalSurvey.Stock.carried(player);
            var cost = PortalMaterials.remaining(pad, probe, Stage.PREPARE_DRY, Set.of(), stock, PortalSurvey.Progress.NEW);
            if (cost.toolProblem() != null) return fail(cost.toolProblem());
            if (moldCast) {
                var supply = currentSupply();
                int need = 10 - GuiHands.countItem(player, Items.LAVA_BUCKET);
                if (supply.missing(need, false) != 0)
                    return rejectBank("dry return to the supplied mold changed during clearance", null);
                if (!player.getBlockPos().equals(work.dock())) {
                    if (!work.dock().equals(preparationTarget)) {
                        preparationTarget = work.dock();
                        preparationSince = totalTicks;
                    }
                    if (totalTicks - preparationSince > 120) return rejectBank("cannot return to the cleared mold", null);
                    statusText = "returning to the dry side of the cleared mold";
                    navigateDryAroundPool(player, world, work.dock());
                    return RunStatus.RUNNING;
                }
                if (!dryFooting(player, world)) return RunStatus.RUNNING;
                if (countSupportBlocks(player) < pad.supports()) return fail("resupply the exposed mold supports");
            }
            setStage(Stage.PREPARE_DRY);
        }
        return RunStatus.RUNNING;
    }

    private RunStatus prepareCell(ClientPlayerEntity player, ClientWorld world, BlockPos target, boolean fill) {
        if (!target.equals(preparationTarget)) {
            preparationTarget = target;
            preparationSince = totalTicks;
            route.clear();
        } else if (totalTicks - preparationSince > (frameRequested && !fill ? 340 : 100)) {
            return rejectBank("cannot reach " + (fill ? "support" : "safe cut") + " at " + target.toShortString(),
                fill && stage == Stage.CLEAR_BANK ? target : null);
        }
        statusText = (fill ? "leveling work pad " : "clearing work pad ") + target.toShortString();
        if (fill) {
            int slot = ensureCobbleHotbar(player);
            if (slot < 0) return gui.isBusy() ? RunStatus.RUNNING : fail("missing support for work pad");
            if (motor.findPlacementHit(target) != null) {
                motor.requestSneak();
                route.clear();
                place(target, slot);
                return RunStatus.RUNNING;
            }
            boolean pocket = work.method() == Method.SHORE && target.getY() < site.a0().getY();
            if (stage == Stage.CLEAR_BANK || pocket) {
                BlockRepair.approach(player, world, motor, route, observedProbe(), pocket ? target.up() : target, currentTick);
                return RunStatus.RUNNING;
            }
        } else if (!underfoot(player, target) && motor.findAimPoint(target) != null) {
            if (!dryFooting(player, world)) return RunStatus.RUNNING;
            if (!safeCut(world, target)) return rejectBank("unsafe cut at " + target.toShortString(), null);
            RunStatus tools = prepareCut(player, world, target);
            if (tools != null) return tools;
            motor.requestSneak();
            if (moldCast && stage == Stage.CLEAR_BANK) {
                if (projects.protects(target) || !escape(player, world, target))
                    return rejectBank("lost safe clearance at " + target.toShortString(), null);
                motor.minePassage(target, () -> stage == Stage.CLEAR_BANK && dryFooting(player, world)
                    && !underfoot(player, target) && safeCut(world, target) && !projects.protects(target)
                    && escape(player, world, target));
            } else motor.mineBlock(target, false, false);
            return RunStatus.RUNNING;
        }
        BlockPos stand = workStand(site.a1(), 2);
        if (stand.equals(player.getBlockPos()) || target.equals(stand.down()) || target.equals(stand)) stand = workStand(site.a2(), 2);
        navigateDryAroundPool(player, world, stand);
        return RunStatus.RUNNING;
    }

    private static boolean underfoot(ClientPlayerEntity player, BlockPos p) {
        return underfoot(player.getBoundingBox(), p);
    }

    static boolean underfoot(Box body, BlockPos p) {
        return body.offset(0, -0.1, 0).intersects(new Box(p));
    }

    static Vec3d cutRetreat(BlockPos stand, BlockPos cut) {
        Vec3d center = Vec3d.ofBottomCenter(stand);
        return center.add(center.subtract(Vec3d.ofBottomCenter(cut)).multiply(1, 0, 1).normalize().multiply(.14));
    }

    private boolean safeCut(ClientWorld world, BlockPos target) {
        BlockState above = world.getBlockState(target.up());
        return canCut(world.getBlockState(target)) && !(above.getBlock() instanceof net.minecraft.block.FallingBlock)
            && above.getFluidState().isEmpty()
            && !perception.isNearKnownFluidAboveOrSide(target.getX(), target.getY(), target.getZ());
    }

    private void place(BlockPos target, int slot) {
        if (bucketCooldownTicks > 0 || !dryFooting(client.player, client.world)) return;
        var stack = client.player.getInventory().getStack(slot);
        var material = stack.getItem();
        int before = GuiHands.countItem(client.player, material);
        int held = stack.getCount();
        boolean manual = material == Items.OBSIDIAN;
        if (manual != (frameRequested && stage == Stage.PLACE_FRAME && plannedFrame.contains(target))) return;
        if (stage == Stage.PLACE_FRAME) {
            var placement = motor.workHit(target);
            if (placement == null || !motor.placeWork(placement, slot)) return;
        } else {
            var hit = motor.findPlacementHit(target);
            if (hit == null || !BlockRepair.place(client.player, motor, hit, slot)) return;
        }
        if (manual) {
            sentHandUse(new PortalFrameUse(target, slot, before, held, currentTick));
            return;
        }
        sentSupport(target, material, before);
    }

    void sentSupport(BlockPos target, Item material, int before) {
        placement.reset();
        pendingMaterial = material;
        pendingPlacement = target;
        materialBefore = before;
        bucketCooldownTicks = stage == Stage.WATERFALL_SUPPORTS || stage == Stage.FEED_WATERFALL ? 10 : 5;
    }

    boolean settleSupport(int tick, BlockState placed, int now) {
        // The pad, frame scaffold and water guide can all be predicted
        // by the client before the server has consumed the material.
        if (placement.confirmed(tick, pendingPlacement, pendingMaterial, placed, materialBefore, now)) {
            bucketCooldownTicks = Math.min(bucketCooldownTicks, 2);
            perception.recordObserved(pendingPlacement, placed, false);
            committed = true;
            placed(pendingPlacement, false);
        } else if (bucketCooldownTicks > 0) return false;
        pendingPlacement = null;
        pendingMaterial = null;
        castSurvey = frameSurvey = null;
        return true;
    }

    void sentHandUse(PortalFrameUse use) {
        frameSurvey = null;
        handUse = use;
        pendingPlacement = use.target();
        pendingMaterial = Items.OBSIDIAN;
        bucketCooldownTicks = 5;
    }

    /** Receipt observation runs before safety and can repeat on the
     * foreground tick. It never issues inputs or resets another route. */
    private void observeHandUse(int tick, BlockState cell, int total, int held) {
        if (!isActive() || handUse == null || !frameRequested || stage != Stage.PLACE_FRAME) return;
        var target = handUse.target();
        if (!plannedFrame.contains(target) || handUse.check(tick, cell, total, held) != PortalExchange.Result.CONFIRMED) return;
        perception.recordObserved(target, cell, false);
        committed = true;
        handProgress = placedFrame.add(target);
        clearHandUse();
    }

    private void clearHandUse() {
        handUse = null;
        pendingMaterial = null;
        pendingPlacement = null;
        frameSurvey = castSurvey = null;
    }

    RunStatus settleHandUse(int tick, BlockState cell, int total, int held) {
        observeHandUse(tick, cell, total, held);
        if (handUse == null || !isActive()) return RunStatus.RUNNING;
        var use = handUse;
        var result = use.result();
        var target = use.target();
        if (result == PortalExchange.Result.WAIT) {
            statusText = "checking obsidian placement at " + target.toShortString();
            return RunStatus.RUNNING;
        }
        perception.recordObserved(target, cell, false);
        clearHandUse();
        if (result != PortalExchange.Result.RETRY || !use.unchanged(total, held)
                || !cell.isReplaceable() || !cell.getFluidState().isEmpty()) {
            String detail = "unconfirmed obsidian placement at " + target.toShortString();
            if (use.conflictingDebit() || !use.unchanged(total, held)) unresolved = detail;
            return fail(detail);
        }
        return RunStatus.RUNNING;
    }

    private RunStatus tickPrepareDry(ClientPlayerEntity player, ClientWorld world) {
        if (moldCast) {
            // Start the channel below boot level. A surface water source
            // escapes across a flat work area and can consume the supply.
            if (!new ShoreWaterfall(site).containedBase(world::getBlockState))
                return fail("incomplete dry basin floor at " + site.a1().toShortString());
            setStage(Stage.MINE_TRENCH);
            return RunStatus.RUNNING;
        }
        frameBuilder.clear();
        setStage(Stage.PLACE_FRAME);
        return RunStatus.RUNNING;
    }

    private RunStatus tickPlaceFrame(ClientPlayerEntity player, ClientWorld world) {
        if (latchedFrameBlocks != placedFrame.size()) return fail("paid frame has changed");
        if (placedFrame.size() == 10 && placedFrame.containsAll(plannedFrame)) {
            setStage(Stage.DRAIN_INTERIOR);
            return RunStatus.RUNNING;
        }
        if (route.overLanding(player.getBlockPos()) || !dryFooting(player, world)) {
            if (route.hasPlan()) {
                if (activeRouteDest != null) navigateDryAroundPool(player, world, activeRouteDest);
                else route.tick(currentTick, false);
            }
            return RunStatus.RUNNING;
        }
        if (frameBuilder.changed(placedFrame.size() + paidSupports.size())) setStage(Stage.PLACE_FRAME);
        BlockPos cut = null;
        double cutCost = Double.POSITIVE_INFINITY;
        for (BlockPos cell : plannedFrame) {
            if (placedFrame.contains(cell)) continue;
            BlockState state = world.getBlockState(cell);
            if (state.isOf(Blocks.OBSIDIAN))
                return placementBlocked(player, cell, "obsidian without a confirmed placement");
            if (clearance.workingAt(cell) || PlacementClearance.candidate(cell, state)) {
                var action = clearPlacement(player, world, cell);
                if (action != null) return action;
            }
            boolean recessed = cell.getY() < site.a0().getY();
            if ((recessed && !state.isAir()) || (work.dockOverride() != null && !state.isReplaceable())) {
                if (!safeCut(world, cell)) return fail("unsafe frame cut at " + cell.toShortString());
                Vec3d hit = underfoot(player, cell) ? null : motor.findAimPoint(cell);
                double cost = hit == null ? 100 : player.getEyePos().squaredDistanceTo(hit);
                if (cost < cutCost) {
                    cutCost = cost;
                    cut = cell;
                }
                continue;
            }
            if (!state.isReplaceable() || !state.getFluidState().isEmpty()) return fail("blocked frame at " + cell.toShortString());
            if (cell.getY() <= site.a0().getY() && !isSolidBackstop(world, cell.down())
                    && !work.fill().contains(cell.down())) return fail("lost frame footing at " + cell.toShortString());
        }
        if (cut != null) return prepareCell(player, world, cut, false);
        var probe = observedProbe();
        var access = CarriedFrame.access(work, probe, placedFrame);
        if (access == null) return fail("no dry footing for the remaining frame");
        if (access.cost() > PortalSurvey.Stock.carried(player).supports()) return fail("resupply the missing frame supports");
        var goal = frameBuilder.choose(probe, site, placedFrame, access, player.getBlockPos(),
            player.getBoundingBox(), player.getEyePos(), player.getRotationVec(1), currentTick, p -> {
                var hit = motor.workHit(p);
                return hit == null ? null : hit.contact().point();
            });
        if (goal == null) {
            if (stageTicks > 60) return fail("no reachable face or dry approach to the remaining frame");
            var inspect = plannedFrame.stream().filter(p -> !placedFrame.contains(p))
                .min(java.util.Comparator.comparingDouble(p -> player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(p))));
            statusText = "checking the remaining frame";
            inspect.ifPresent(p -> motor.lookAtPoint(Vec3d.ofCenter(p), Motor.LookMode.SCAN));
            return RunStatus.RUNNING;
        }
        BlockPos target = goal.target();
        boolean support = !plannedFrame.contains(target);
        if (projects.protects(target)) return fail("another paid site needs " + target.toShortString());
        if (player.getBoundingBox().intersects(new Box(target)) || motor.workHit(target) == null) {
            statusText = "finding a dry angle for " + target.toShortString();
            navigateDryAroundPool(player, world, goal.stand());
            return RunStatus.RUNNING;
        }
        BlockState state = world.getBlockState(target);
        if (!state.isReplaceable() || !state.getFluidState().isEmpty()
                || target.getY() <= site.a0().getY() && !isSolidBackstop(world, target.down()))
            return fail("changed frame placement at " + target.toShortString());
        statusText = (support ? "placing frame support " : "placing obsidian ") + target.toShortString();
        int slot = support ? ensureCobbleHotbar(player) : ensureItemInHotbar(player, Items.OBSIDIAN);
        if (slot < 0) return gui.isBusy() ? RunStatus.RUNNING : fail("missing material for " + statusText);
        route.clear();
        place(target, slot);
        return RunStatus.RUNNING;
    }

    // ===================== GENERIC PLACE / WATER / POUR / RECLAIM STEPS =====================

    private String placementObstacle(PortalWorksite plan, BlockPos feet, String existing) {
        if (existing != null) return existing;
        if (isActive() && work == plan && clearance.obstacle() != null) return clearance.obstacle();
        var barrier = barriers.get(plan);
        if (barrier == null) return null;
        return barrier.obstacle(feet, perception.getObserved(barrier.target()));
    }

    private RunStatus placementBlocked(ClientPlayerEntity player, BlockPos target, String reason) {
        var seen = perception.getObserved(target);
        String detail = reason.contains(target.toShortString()) ? reason
            : reason + " (" + PlacementClearance.describe(target, seen) + ")";
        String problem = detail + "; recheck from another angle";
        barriers.put(work, new PlacementClearance.Barrier(target, seen, player.getBlockPos(), problem));
        castSurvey = frameSurvey = null;
        return fail(problem);
    }

    private RunStatus clearPlacement(ClientPlayerEntity player, ClientWorld world, BlockPos target) {
        var owner = stage;
        var bank = site;
        boolean working = clearance.workingAt(target);
        var result = clearance.tick(player, world, perception, motor, route, target, currentTick, false,
            p -> stage == owner && site == bank && activeWaterPos == null && !projects.protects(p)
                && !paidSupports.contains(p) && !placedFrame.contains(p) && !observedPouredCells.contains(p)
                && !observedPassiveCells.contains(p) && dryFooting(player, world) && escape(player, world, p));
        if (result == null) {
            if (working) {
                guide.clear();
                barriers.remove(work);
                castSurvey = frameSurvey = null;
            }
            return null;
        }
        if (!working) castSurvey = frameSurvey = null;
        if (result.blocked()) return placementBlocked(player, target, result.detail());
        statusText = result.detail();
        return RunStatus.RUNNING;
    }

    private RunStatus tickPlaceCobble(ClientPlayerEntity player, ClientWorld world, BlockPos targetPos,
                                      BlockPos standPos, BlockPos climbStep, BlockPos climbTower,
                                      boolean rimPeek, Stage nextStage, String label) {
        statusText = label;
        BlockState existing = world.getBlockState(targetPos);
        boolean guideCell = stage == Stage.WATERFALL_SUPPORTS || stage == Stage.FEED_WATERFALL;
        if (guideCell ? ShoreWaterfall.solid(existing, targetPos) : Perception.isSolidSupport(existing)) {
            setStage(nextStage);
            return RunStatus.RUNNING;
        }
        if (guideCell && (!existing.isAir() || clearance.workingAt(targetPos))) {
            var action = clearPlacement(player, world, targetPos);
            if (action != null) return action;
        }
        int cobbleSlot = ensureCobbleHotbar(player);
        if (cobbleSlot < 0) {
            if (gui.isBusy()) return RunStatus.RUNNING;
            return fail("missing support for " + label);
        }

        // If we already have a clean unobstructed placement raycast right now, hold steady and place!
        if (motor.findPlacementHit(targetPos) != null) {
            if (climbTower != null || climbStep != null || rimPeek) motor.requestSneak();
            place(targetPos, cobbleSlot);
            return RunStatus.RUNNING;
        }
        if (rimPeek && targetPos.getY() == site.a0().getY()) {
            BlockRepair.approach(player, world, motor, route, observedProbe(), targetPos, currentTick);
            return RunStatus.RUNNING;
        }

        boolean positioned = positionForAction(player, world, standPos, climbStep, climbTower, rimPeek);
        if (positioned) {
            if (climbTower != null || climbStep != null || rimPeek) motor.requestSneak();
            place(targetPos, cobbleSlot);
        }
        return RunStatus.RUNNING;
    }

    private RunStatus tickPlaceWater(ClientPlayerEntity player, ClientWorld world,
                                     BlockPos waterPos, BlockPos supportPos, Direction clickFace,
                                     BlockPos standPos, BlockPos climbStep, BlockPos climbTower,
                                     Stage nextStage, String label) {
        statusText = label;
        if (isStillWater(world, waterPos)) {
            if (!waterPos.equals(activeWaterPos)) return fail("unattributed water at " + waterPos.toShortString());
            setStage(nextStage);
            return RunStatus.RUNNING;
        }
        if (!containment(world).canWater(stage, waterPos)) {
            return fail("unsafe water boundary at " + waterPos.toShortString());
        }
        // Wait for server block updates before issuing another placement.
        if (bucketCooldownTicks > 0) {
            if (climbTower != null || climbStep != null) motor.requestSneak();
            return RunStatus.RUNNING;
        }
        int waterSlot = ensureItemInHotbar(player, Items.WATER_BUCKET);
        if (waterSlot < 0) {
            if (gui.isBusy()) return RunStatus.RUNNING;
            return fail("water bucket unavailable: " + statusText);
        }

        BucketPlaceAim aim = findExplicitFaceAim(player, world, supportPos, clickFace);
        if (aim == null) {
            aim = findAnyBucketPlaceAim(player, world, waterPos);
        }
        if (aim != null && (climbTower == null && climbStep == null || player.getBlockY() >= standPos.getY())) {
            tryPlaceBucket(player, world, waterSlot, waterPos, aim, Use.PLACE_WATER);
        } else {
            boolean rimPeek = climbTower == null && climbStep == null && waterPos.getY() <= site.foot0().getY();
            positionForAction(player, world, standPos, climbStep, climbTower, rimPeek);
        }
        if (stageTicks > 220) {
            return fail("no safe water placement ray: " + statusText);
        }
        return RunStatus.RUNNING;
    }

    private RunStatus tickMineSingleBlock(ClientPlayerEntity player, ClientWorld world, BlockPos targetPos,
                                          BlockPos standPos, Stage nextStage, String label) {
        statusText = label;
        boolean foot = stage == Stage.MINE_FOOT0_PIT || stage == Stage.MINE_FOOT1_PIT;
        if (foot) {
            if (!isStillLava(world, targetPos.offset(site.inward()))) return fail("passive foot source changed");
            if (!isSolidBackstop(world, standPos.down()) || !Perception.isPassable(world.getBlockState(standPos))
                    || !world.getBlockState(standPos).getFluidState().isEmpty()) return fail("lost dry pocket stance");
            boolean leaning = player.getBlockPos().equals(targetPos.up())
                && RouteExecutor.supportsPlayer(player.getBoundingBox(), standPos.down())
                && world.getBlockState(targetPos).isReplaceable();
            if (!player.isOnGround() || !player.getBlockPos().equals(standPos) && !leaning) {
                if (stageTicks > 100) return fail("cannot reach dry pocket stance");
                navigateDryAroundPool(player, world, standPos);
                return RunStatus.RUNNING;
            }
        }
        BlockState st = world.getBlockState(targetPos);
        if (st.isAir() || !st.getFluidState().isEmpty()) {
            if (foot
                    && !Perception.isSolidSupport(world.getBlockState(targetPos.down()))) {
                BlockPos bottom = targetPos.down();
                if (work.method() == Method.SHORE && (world.getBlockState(bottom).isAir() || isStillLava(world, bottom))) {
                    return prepareCell(player, world, bottom, true);
                }
                return fail("unsafe pocket floor at " + targetPos.toShortString());
            }
            setStage(nextStage);
            return RunStatus.RUNNING;
        }
        Vec3d aim = motor.findAimPoint(targetPos);
        if (underfoot(player, targetPos)) {
            // A rim peek overhangs the block we are about to remove. Pull both boots
            // onto the neighboring tread before acquiring the cut.
            if (player.getBlockPos().equals(standPos) && isSolidBackstop(world, standPos.down())) {
                motor.moveToward(cutRetreat(standPos, targetPos), false, false, true, false);
                motor.lookAtPoint(Vec3d.ofCenter(targetPos), Motor.LookMode.FINE);
            } else navigateDryAroundPool(player, world, standPos);
        } else if (aim == null) {
            moveToDryGroundSpot(player, world, standPos, false, true);
        } else {
            motor.requestSneak();
            if (!canCut(st) || world.getBlockState(targetPos.up()).getBlock() instanceof net.minecraft.block.FallingBlock) {
                return fail("unsafe pocket cut at " + targetPos.toShortString());
            }
            return controlledCut(player, world, targetPos);
        }
        if (stageTicks > 120) {
            return fail("no safe mining stance: " + statusText);
        }
        return RunStatus.RUNNING;
    }

    private PortalContainment containment(ClientWorld world) {
        return new PortalContainment(site, moldCast, world::getBlockState);
    }

    private RunStatus prepareCut(ClientPlayerEntity player, ClientWorld world, BlockPos p) {
        return switch (cutTool.prepare(player.getInventory(), world.getBlockState(p), p, gui::startHotbarSwap)) {
            case READY -> null;
            case STAGE -> {
                statusText = "equipping the tool for " + p.toShortString();
                yield RunStatus.RUNNING;
            }
            case MISSING -> fail("need a suitable tool for " + p.toShortString());
        };
    }

    private RunStatus controlledCut(ClientPlayerEntity player, ClientWorld world, BlockPos p) {
        motor.requestSneak();
        if (!player.isSneaking() || !dryFooting(player, world)) return RunStatus.RUNNING;

        if (!containment(world).canCut(stage, p, activeWaterPos) || !escape(player, world, p))
            return fail("lost containment or retreat at " + p.toShortString());
        RunStatus tools = prepareCut(player, world, p);
        if (tools != null) return tools;
        Stage requested = stage;
        ShoreSite bank = site;
        motor.mineGuarded(p, () -> stage == requested && site == bank && player.isSneaking()
            && dryFooting(player, world) && !underfoot(player, p) && escape(player, world, p)
            && containment(world).canCut(requested, p, activeWaterPos));
        return RunStatus.RUNNING;
    }

    private static boolean escape(ClientPlayerEntity player, ClientWorld world, BlockPos cut) {
        BlockPos feet = player.getBlockPos();
        for (Direction side : HORIZONTALS) {
            BlockPos neighbor = feet.offset(side);
            if (!neighbor.down().equals(cut) && isSolidBackstop(world, neighbor.down())
                    && Pathfinder.dry(world.getBlockState(neighbor)) && Pathfinder.dry(world.getBlockState(neighbor.up())))
                return true;
            if (!neighbor.down(2).equals(cut) && isSolidBackstop(world, neighbor.down(2))
                    && Pathfinder.dry(world.getBlockState(neighbor.down())) && Pathfinder.dry(world.getBlockState(neighbor))
                    && Pathfinder.dry(world.getBlockState(neighbor.up()))) return true;
        }
        return false;
    }

    private RunStatus tickWaitObsidian(ClientPlayerEntity player, ClientWorld world, BlockPos targetPos,
                                       boolean passiveFoot, Stage nextStage, String label) {
        statusText = label;
        motor.lookAtPoint(Vec3d.ofCenter(targetPos), Motor.LookMode.FINE);
        var state = world.getBlockState(targetPos);
        if (state.isOf(Blocks.OBSIDIAN)) {
            if (passiveFoot) {
                perception.recordObserved(targetPos, state, false);
                observedPassiveCells.add(targetPos);
                tickTelemetry(world, currentTick);
            }
            setStage(nextStage);
            return RunStatus.RUNNING;
        }
        if (stage == Stage.WAIT_FAR_FOOT && stageTicks >= 5 && dividerRetries < 3
                && new ShoreWaterfall(site).canReopen(world::getBlockState)) {
            dividerRetries++;
            setStage(Stage.OPEN_DIVIDER);
            return RunStatus.RUNNING;
        }
        if (stageTicks > 55) return fail("obsidian did not form at " + targetPos.toShortString());
        return RunStatus.RUNNING;
    }

    private RunStatus tickReclaimWater(ClientPlayerEntity player, ClientWorld world, BlockPos waterPos,
                                       BlockPos standPos, BlockPos climbStep, BlockPos climbTower,
                                       Stage nextStage, String label) {
        statusText = label;
        if (waterPos.equals(reclaimedWater)) {
            reclaimedWater = null;
            setStage(nextStage);
            return RunStatus.RUNNING;
        }
        if (bucketCooldownTicks > 0) {
            if (climbTower != null || climbStep != null) motor.requestSneak();
            return RunStatus.RUNNING;
        }
        if (!waterPos.equals(activeWaterPos) || !isStillWater(world, waterPos)) {
            if (stageTicks > 25) return fail("lost water source while " + label);
            return RunStatus.RUNNING;
        }
        int emptySlot = ensureItemInHotbar(player, Items.BUCKET);
        if (emptySlot < 0) {
            if (gui.isBusy() || stageTicks < 20) return RunStatus.RUNNING;
            return fail("no empty bucket for water: " + statusText);
        }

        // First try scooping directly from current position if water source is in clean unobstructed reach!
        if (canSeeLiquidSource(player, world, waterPos, true)) {
            if (climbTower != null || climbStep != null) motor.requestSneak();
            tryScoopLiquid(player, world, waterPos, true);
            if (stageTicks > 180) {
                return fail("cannot recover source water: " + statusText);
            }
            return RunStatus.RUNNING;
        }

        // If the designated standPos is slightly occluded by a shore lip after 30 ticks, step closer to the pit rim!
        BlockPos effectiveStand = standPos;
        if (stageTicks > 30 && climbTower == null && climbStep == null && site != null) {
            BlockPos closerRim = waterPos.offset(site.shore()).up();
            if (Perception.isSolidSupport(world.getBlockState(closerRim.down()))
                    && Perception.isPassable(world.getBlockState(closerRim))
                    && Perception.isPassable(world.getBlockState(closerRim.up()))) {
                effectiveStand = closerRim;
            }
        }

        // Otherwise move/climb to the designated vantage point and scoop!
        boolean rimPeek = climbTower == null && climbStep == null && waterPos.getY() <= site.foot0().getY();
        positionForAction(player, world, effectiveStand, climbStep, climbTower, rimPeek);
        if (stageTicks > 180) {
            return fail("water source out of reach: " + statusText);
        }
        return RunStatus.RUNNING;
    }

    // ===================== STAGE 2: TRENCH MINING =====================

    private boolean needsTrenchFloorMine(ClientWorld world) {
        for (BlockPos p : new BlockPos[] { site.a1().down(), site.a2().down() }) {
            BlockState st = world.getBlockState(p);
            if (!st.isAir() && st.getFluidState().isEmpty() && !st.isOf(Blocks.OBSIDIAN)) {
                return true;
            }
        }
        return false;
    }

    private RunStatus tickMineTrench(ClientPlayerEntity player, ClientWorld world) {
        statusText = "mining 2-deep threshold trench";
        // 1. Ensure upper basin cells a1 & a2 are open before pouring overhead trench water.
        for (BlockPos p : new BlockPos[] { site.a1(), site.a2() }) {
            BlockState st = world.getBlockState(p);
            if (!st.isAir() && st.getFluidState().isEmpty() && !st.isOf(Blocks.OBSIDIAN)) {
                BlockPos dryStand = workStand(p, 1);
                Vec3d aim = motor.findAimPoint(p);
                if (!canCut(st)) return fail("blocked threshold basin");
                if (aim == null || underfoot(player, p)) {
                    moveToDryGroundSpot(player, world, dryStand, false, true);
                } else {
                    return controlledCut(player, world, p);
                }
                return RunStatus.RUNNING;
            }
        }
        // Only the intended source over a contained trench permits this wet cut.
        if (!isStillWater(world, site.waterTrench())) {
            if (activeWaterPos != null) return fail("lost trench water before cutting");
            setStage(Stage.WATER_TRENCH);
            return RunStatus.RUNNING;
        }
        BlockPos nextMine = null;
        for (BlockPos p : new BlockPos[] { site.a1().down(), site.a2().down() }) {
            BlockState st = world.getBlockState(p);
            if (!st.isAir() && st.getFluidState().isEmpty() && !st.isOf(Blocks.OBSIDIAN)) {
                nextMine = p;
                break;
            }
        }
        if (nextMine == null) {
            boolean sealed = isSolidBackstop(world, site.a1().down().offset(site.inward()))
                && isSolidBackstop(world, site.a2().down().offset(site.inward()));
            if (sealed) {
                setStage(Stage.CAST_BASE);
            } else {
                statusText = "sealing deep lava trench walls";
                motor.requestSneak();
            }
            return RunStatus.RUNNING;
        }

        // Stand safely sneaking at the dry stone lip directly opposite nextMine so we look cleanly down into the trench!
        BlockPos dryStand = workStand(nextMine.up(), 1);
        Vec3d aim = motor.findAimPoint(nextMine);
        if (!canCut(world.getBlockState(nextMine))) return fail("cannot open threshold trench");
        if (aim == null || underfoot(player, nextMine)) {
            moveToDryGroundSpot(player, world, dryStand, false, true);
        } else {
            return controlledCut(player, world, nextMine);
        }
        return RunStatus.RUNNING;
    }

    // ===================== LAVA SCOOP & POUR =====================

    private RunStatus tickPourLavaCell(ClientPlayerEntity player, ClientWorld world,
                                       BlockPos targetCell, BlockPos preferredSupport, Direction preferredFace,
                                       BlockPos standPos, BlockPos climbStep, BlockPos climbTower,
                                       boolean rimPeek, Stage nextStage, String label) {
        if (world.getBlockState(targetCell).isOf(Blocks.OBSIDIAN)) {
            return fail("obsidian formed before a verified pour at " + targetCell.toShortString());
        }

        if (activeWaterPos == null || !isStillWater(world, activeWaterPos)) {
            return fail("lost casting water before " + label);
        }
        // Step A: Need a lava bucket? Go scoop one safely from an untouched pool source!
        int lavaSlot = ensureItemInHotbar(player, Items.LAVA_BUCKET);
        if (lavaSlot < 0) {
            if (gui.isBusy()) return RunStatus.RUNNING;
            return tickScoopLava(player, world, label);
        }

        if (carry.returning()) {
            if (stage != Stage.CAST_WATERFALL && !player.getBlockPos().equals(work.dock())
                    && !(dryFooting(player, world) && findAnyBucketPlaceAim(player, world, targetCell) != null)) {
                if (carry.lost(stageTicks, player.getBlockPos(), work.dock(), dryFooting(player, world)))
                    return fail("no closer dry footing on the way back to the mold");
                statusText = "carrying lava back to the mold";
                navigateDryAroundPool(player, world, work.dock());
                return RunStatus.RUNNING;
            }
            if (!dryFooting(player, world)) return RunStatus.RUNNING;
            carry.arrived(stageTicks);
            route.clear();
        }
        statusText = label;
        if (player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(targetCell)) > 5.5 * 5.5) {
            positionForAction(player, world, standPos, climbStep, climbTower, rimPeek);
            return RunStatus.RUNNING;
        }
        if (player.getBoundingBox().intersects(new net.minecraft.util.math.Box(targetCell))) {
            navigateDryAroundPool(player, world, standPos);
            return RunStatus.RUNNING;
        }
        BucketPlaceAim aim = findExplicitFaceAim(player, world, preferredSupport, preferredFace);
        if (aim == null) {
            aim = findAnyBucketPlaceAim(player, world, targetCell);
        }

        if (!containment(world).canPour(targetCell, activeWaterPos)) {
            motor.lookAtPoint(Vec3d.ofCenter(targetCell), Motor.LookMode.FINE);
            if (carry.atFace(stageTicks) > 100) return fail("no cooling water for " + label);
        } else if (aim != null && (climbTower == null && climbStep == null || player.getBlockY() >= standPos.getY())) {
            tryPlaceBucket(player, world, lavaSlot, targetCell, aim, Use.POUR_LAVA);
            if (exchange != null && exchange.use() == Use.POUR_LAVA) afterPour = nextStage;
        } else if (stage == Stage.CAST_WATERFALL) {
            if (padTarget == null) padTarget = standPos;
            else if (carry.atFace(stageTicks) > 100) return fail("no pouring face from either side of the platform");
            motor.walkOnWorkPad();
            motor.moveToward(Vec3d.ofBottomCenter(padTarget), false, false, true, false);
        } else {
            positionForAction(player, world, standPos, climbStep, climbTower, rimPeek);
        }
        return RunStatus.RUNNING;
    }

    private RunStatus tickScoopLava(ClientPlayerEntity player, ClientWorld world, String parentLabel) {
        statusText = "scooping lava for " + parentLabel;
        carry.fetch();
        if (bucketCooldownTicks > 0) return RunStatus.RUNNING;
        int emptySlot = ensureItemInHotbar(player, Items.BUCKET);
        if (emptySlot < 0) {
            if (gui.isBusy() || stageTicks < 20) return RunStatus.RUNNING;
            return fail("need an empty bucket to fetch lava: " + statusText);
        }

        boolean platform = !moldCast && stage == Stage.CAST_WATERFALL;
        PortalSupply rim = null;
        if (dryFooting(player, world) && (approach == null || !player.getBlockPos().equals(approach.stand()))) {
            // The chosen path is an estimate. A safe, paid stance with a
            // current bucket ray needs no walk out to a nominated rim cell.
            if (!platform) rim = currentSupply();
            BlockPos direct = reachableSource(player, world, rim);
            if (direct != null && (platform || rim.roundTrip(player.getBlockPos()))) {
                route.clear();
                approach = new PortalSupply.Approach(direct, player.getBlockPos());
                blockedAimTicks = lavaScoopStuckTicks = 0;
            } else if (rim != null && approach != null && !rim.roundTrip(approach.stand())) {
                abandonAngle();
                return RunStatus.RUNNING;
            }
        }
        if (platform && approach == null) {
            var fall = new ShoreWaterfall(site);
            if (padTarget != null) return fail("no verified lava within reach of either cooled tread");
            padTarget = player.getBlockPos().equals(fall.pad()) ? fall.alternate() : fall.pad();
            return RunStatus.RUNNING;
        }
        if (approach == null) {
            if (!player.isOnGround()) return RunStatus.RUNNING;
            var supply = rim == null ? currentSupply() : rim;
            int needed = (moldCast ? 10 : 8) - observedPouredCells.size();
            int shortfall = supply.missing(needed, !moldCast);
            if (shortfall > 0) {
                return fail("need " + shortfall + " more serviceable lava sources");
            }
            approach = supply.next(player.getBlockPos(), !moldCast);
            if (approach == null) return fail("remaining lava reserved for upper pours");
            lavaScoopStuckTicks = blockedAimTicks = 0;
        }
        BlockPos source = approach.source();
        if (++lavaScoopStuckTicks > 190 || !observedProbe().isStillLava(source)) {
            abandonAngle();
        } else if (!player.getBlockPos().equals(approach.stand())) {
            if (!approach.accessible(observedProbe()) || !navigateDryAroundPool(player, world, approach.stand()))
                abandonAngle();
        } else {
            Vec3d aim = findLiquidAimPoint(player, world, source, false);
            if (aim == null) {
                motor.lookAtPoint(Vec3d.ofCenter(source), Motor.LookMode.FINE);
                if (++blockedAimTicks > 12) abandonAngle();
            } else if (!scoopAt(player, world, source, false, aim) && approach != null
                    && motor.workPoseReady() && motor.currentAimErrorDeg() <= CameraMotion.FINE_TOLERANCE) {
                // A plausible point isn't a usable ray. Once the turn settles,
                // count missed contacts separately from time walking to the rim.
                if (previousAim != null && previousAim.tick() == currentTick) blockedAimTicks = 0;
                else if (++blockedAimTicks >= 4) {
                    if (tracer != null) tracer.event("portal_miss", "stage", stage.name(),
                        "from", player.getBlockPos().toShortString(), "target", source.toShortString(),
                        "reason", "no contact after turn");
                    abandonAngle();
                }
            }
        }
        return RunStatus.RUNNING;
    }

    private BlockPos reachableSource(ClientPlayerEntity player, ClientWorld world, PortalSupply rim) {
        BlockPos feet = player.getBlockPos();
        Vec3d eye = player.getEyePos();
        Vec3d gaze = player.getRotationVec(1);
        BlockPos best = null;
        double cost = Double.POSITIVE_INFINITY;
        for (BlockPos p : perception.observedLava()) {
            if (p.getSquaredDistance(feet) > 25 || !work.suppliesPour(p) || skippedLavaCells.contains(p)
                    || rim != null && !rim.canSpendAtRim(p, !moldCast)
                    || failedApproaches.contains(new PortalSupply.Approach(p, feet))
                    || !observedProbe().isStillLava(p)) continue;
            Vec3d delta = Vec3d.ofCenter(p).subtract(eye);
            double score = delta.length() + 1.6 * (1 - delta.normalize().dotProduct(gaze));
            if (score >= cost || !canSeeLiquidSource(player, world, p, false)) continue;
            cost = score;
            best = p;
        }
        return best;
    }

    // ===================== STAGE 5: DRAIN, IGNITE, ENTER NETHER =====================

    private BlockPos ignitionApproach(ClientPlayerEntity player) {
        var approach = route.hasPlan() || !player.isOnGround() ? activeRouteDest : null;
        return CarriedFrame.ignition(work, observedProbe(), player.getBlockPos(), approach);
    }

    private RunStatus tickDrainInterior(ClientPlayerEntity player, ClientWorld world) {
        statusText = "waiting for portal interior to drain";
        // Keep the cooled stance during drainage. If displaced, find an
        // accessible face again with the installed guide in the way.
        BlockPos stand = !frameRequested
                && new ShoreWaterfall(site).canStand(player.getBlockPos(), world::getBlockState)
            ? player.getBlockPos() : ignitionApproach(player);
        if (!player.getBlockPos().equals(stand)) {
            statusText = "approaching an ignition face from " + stand.toShortString();
            navigateDryAroundPool(player, world, stand);
        } else {
            motor.lookAtPoint(Vec3d.ofCenter(site.a2()), Motor.LookMode.FINE);
        }

        var interior = site.interiorCells();
        var now = interior.stream().map(world::getBlockState).toList();
        if (!now.equals(aperture)) {
            aperture = now;
            lastDrainChange = stageTicks;
        }
        if (latchedFrameBlocks != 10) return fail("only " + latchedFrameBlocks + " intact paid frame cells");
        if (latchedIgnited) {
            setStage(Stage.ENTER_PORTAL);
            return RunStatus.RUNNING;
        }
        for (int i = 0; i < interior.size(); i++) {
            BlockState st = now.get(i);
            if (st.isAir()) continue;
            BlockPos p = interior.get(i);
            if (canCut(st) && safeCut(world, p)) return prepareCell(player, world, p, false);
            String obstacle = net.minecraft.registry.Registries.BLOCK.getId(st.getBlock()).getPath()
                + " at " + p.toShortString();
            if (!st.getFluidState().isEmpty()) obstacle += " level " + st.getFluidState().getLevel();
            statusText = "waiting for portal opening, " + obstacle;
            if (drainStalled(stageTicks, lastDrainChange)) return fail("portal opening blocked by " + obstacle);
            return RunStatus.RUNNING;
        }
        if (player.getBlockPos().equals(stand) && dryFooting(player, world)) {
            setStage(Stage.IGNITE);
        } else if (stageTicks > 180) return fail("no dry ignition stance at " + stand.toShortString());
        return RunStatus.RUNNING;
    }

    static boolean drainStalled(int elapsed, int lastChange) {
        return elapsed > 300 || elapsed - lastChange > 120;
    }

    private RunStatus tickIgnite(ClientPlayerEntity player, ClientWorld world) {
        statusText = "igniting nether portal";
        if (latchedFrameBlocks != 10) return fail("lost frame before ignition");
        if (latchedIgnited) {
            setStage(Stage.ENTER_PORTAL);
            return RunStatus.RUNNING;
        }
        if (!dryFooting(player, world)) {
            if (route.hasPlan() && activeRouteDest != null)
                navigateDryAroundPool(player, world, activeRouteDest);
            return RunStatus.RUNNING;
        }
        if (bucketCooldownTicks > 0) return RunStatus.RUNNING;
        int flintSlot = ensureItemInHotbar(player, Items.FLINT_AND_STEEL);
        if (flintSlot < 0) {
            if (gui.isBusy()) return RunStatus.RUNNING;
            return fail("missing flint and steel: " + statusText);
        }

        BucketPlaceAim aim = findExplicitFaceAim(player, world, site.a2().down(), Direction.UP);
        if (aim == null) aim = findExplicitFaceAim(player, world, site.a1().down(), Direction.UP);
        if (aim == null) aim = findExplicitFaceAim(player, world, site.a3(), site.backAlong());
        if (aim == null) aim = findExplicitFaceAim(player, world, site.a0(), site.along());
        if (aim == null) {
            BlockPos stand = ignitionApproach(player);
            navigateDryAroundPool(player, world, stand);
            return RunStatus.RUNNING;
        }
        motor.requestSneak();
        if (motor.placeBlockAgainst(aim.support(), aim.face(), aim.point(), flintSlot)) {
            handoff.attemptedIgnition(currentTick);
            bucketCooldownTicks = 5;
        }
        return RunStatus.RUNNING;
    }

    private RunStatus tickEnterPortal(ClientPlayerEntity player, ClientWorld world) {
        statusText = "entering nether portal";
        if (!latchedIgnited || latchedFrameBlocks != 10) return fail("portal field changed before transfer");
        // Walk through the open a2 lane straight into a2 and hold still until teleported!
        Vec3d portalTarget = new Vec3d(site.a2().getX() + 0.5, site.a2().getY(), site.a2().getZ() + 0.5);
        double horiz = Math.hypot(player.getX() - portalTarget.x, player.getZ() - portalTarget.z);
        if (horiz > 0.25) {
            boolean jump = moldCast && player.getBlockY() < site.a2().getY() && player.isOnGround();
            motor.moveToward(portalTarget, false, jump, false, true);
        } else {
            // Stand still inside the swirling purple portal while vanilla charges teleport (~80 ticks)
            motor.lookAtPoint(portalTarget.add(site.inward().getOffsetX() * 2.0, 1.5, site.inward().getOffsetZ() * 2.0), Motor.LookMode.FINE);
        }
        return RunStatus.RUNNING;
    }

    // ===================== POSITIONING & STAIR CLIMBING =====================

    /**
     * Positions the player cleanly at either a ground spot (`climbStep == null`),
     * a 1-high step-up block (`climbStep != null, climbTower == null`),
     * or a 2-high shore tower (`climbStep != null, climbTower != null`).
     * Returns true when safely arrived and centered.
     */
    private boolean positionForAction(ClientPlayerEntity player, ClientWorld world,
                                      BlockPos standPos, BlockPos climbStep, BlockPos climbTower, boolean rimPeek) {
        if (climbTower != null && climbStep != null) {
            return climbTwoStepTower(player, world, climbStep, climbTower);
        }
        if (climbStep != null) {
            return climbOneStepBlock(player, world, climbStep);
        }
        return moveToDryGroundSpot(player, world, standPos, !rimPeek, rimPeek);
    }

    static boolean needsLaunchStep(int feetY, int stepY, double launchDistance, double topDistance) {
        // The threshold trench is horizontally close but two blocks below
        // the curb. A normal jump cannot clear it from there.
        return feetY < stepY || launchDistance > .72 && topDistance > 1.25;
    }

    private boolean climbOneStepBlock(ClientPlayerEntity player, ClientWorld world, BlockPos stepBlock) {
        BlockPos topFeet = stepBlock.up();
        Vec3d safeTop = shoreBiasedPoint(topFeet);
        double horiz = Math.hypot(player.getX() - safeTop.x, player.getZ() - safeTop.z);
        if (player.getBlockY() == topFeet.getY() && horiz < 0.38 && player.isOnGround()) {
            motor.requestSneak();
            return true;
        }
        if (player.getBlockY() == topFeet.getY() && horiz <= 1.4) {
            motor.moveToward(safeTop, false, false, true, false);
            return horiz < 0.45;
        }
        BlockPos launch = stepBlock.offset(site.shore());
        if (!Perception.isSolidSupport(perception.getObserved(launch.down()))) {
            launch = stepBlock.offset(site.inward());
        }
        Vec3d launchPt = Vec3d.ofBottomCenter(launch);
        double launchDist = Math.hypot(player.getX() - launchPt.x, player.getZ() - launchPt.z);
        if (player.getBlockY() > topFeet.getY() && horiz <= 1.4) {
            // Standing higher (e.g. on tower) — step cleanly onto stepBlock
            motor.moveToward(safeTop, false, false, true, false);
            return false;
        }
        if (needsLaunchStep(player.getBlockY(), stepBlock.getY(), launchDist, horiz)) {
            navigateDryAroundPool(player, world, launch);
            return false;
        }
        // Jump crisply onto stepBlock!
        boolean closeForJump = horiz < 1.35;
        motor.moveToward(safeTop, false, closeForJump && player.isOnGround(), false, false);
        return false;
    }

    private boolean climbTwoStepTower(ClientPlayerEntity player, ClientWorld world, BlockPos stepBlock, BlockPos towerTop) {
        BlockPos finalFeet = towerTop.up();
        Vec3d safeFinal = shoreBiasedPoint(finalFeet);
        double finalHoriz = Math.hypot(player.getX() - safeFinal.x, player.getZ() - safeFinal.z);
        if (player.getBlockY() == finalFeet.getY() && finalHoriz < 0.38 && player.isOnGround()) {
            motor.requestSneak();
            return true;
        }
        if (player.getBlockY() == finalFeet.getY() && finalHoriz <= 1.4) {
            motor.moveToward(safeFinal, false, false, true, false);
            return finalHoriz < 0.45;
        }
        // If already standing on stepBlock.up(), jump laterally along the shore onto towerTop.up()!
        BlockPos midFeet = stepBlock.up();
        if (player.getBlockY() == midFeet.getY()) {
            Vec3d midCenter = shoreBiasedPoint(midFeet);
            if (Math.hypot(player.getX() - midCenter.x, player.getZ() - midCenter.z) < 0.85 || finalHoriz < 1.35) {
                motor.moveToward(safeFinal, false, player.isOnGround(), false, false);
                return false;
            }
        }
        // Otherwise climb onto stepBlock first!
        climbOneStepBlock(player, world, stepBlock);
        return false;
    }

    private boolean moveToDryGroundSpot(ClientPlayerEntity player, ClientWorld world, BlockPos standFeet,
                                        boolean shoreBias, boolean rimPeek) {
        boolean deepEdgePeek = rimPeek && (stage == Stage.PLACE_S1 || stage == Stage.PLACE_S2)
            && (!Perception.isSolidSupport(world.getBlockState(site.a1().down()))
                || !Perception.isSolidSupport(world.getBlockState(site.a2().down())));
        double peekOffset = deepEdgePeek ? 0.68 : 0.24;
        Vec3d target = rimPeek
            ? new Vec3d(
                standFeet.getX() + 0.5 + site.inward().getOffsetX() * peekOffset,
                standFeet.getY(),
                standFeet.getZ() + 0.5 + site.inward().getOffsetZ() * peekOffset)
            : (shoreBias ? shoreBiasedPoint(standFeet) : Vec3d.ofBottomCenter(standFeet));
        double horiz = Math.hypot(player.getX() - target.x, player.getZ() - target.z);
        if (player.getBlockY() == standFeet.getY() && horiz < (deepEdgePeek ? .09 : .32)) {
            if (rimPeek) motor.requestSneak();
            return true;
        }
        if (rimPeek && (player.getBlockPos().equals(standFeet) || deepEdgePeek && player.isOnGround()
                && RouteExecutor.supportsPlayer(player.getBoundingBox(), standFeet.down()))) {
            if (deepEdgePeek && (!Pathfinder.dry(world.getBlockState(standFeet.offset(site.inward())))
                    || !Pathfinder.dry(world.getBlockState(standFeet.offset(site.inward()).up())))) {
                motor.requestSneak();
                return false;
            }
            // Sneak smoothly right up to the stone lip so feet never slip off into lava!
            motor.moveToward(target, false, false, true, false);
            return false;
        }
        navigateDryAroundPool(player, world, standFeet);
        return false;
    }

    private static final Pathfinder.Options DRY_WALK =
        new Pathfinder.Options(false, false, false, false, false, true, 1, 0);

    /** False means the nominated stance needs a different approach now. */
    private boolean navigateDryAroundPool(ClientPlayerEntity player, ClientWorld world, BlockPos dest) {
        if (!dest.equals(activeRouteDest)) {
            route.clear();
            activeRouteDest = dest.toImmutable();
        } else if (!route.hasPlan() && currentTick % 8 != 0 && !player.getBlockPos().equals(dest)) {
            motor.lookAtPoint(Vec3d.ofCenter(dest), Motor.LookMode.SCAN);
            return true;
        }
        // A missing route is not permission to walk straight off a ledge toward a waypoint.
        if (!route.hasPlan()) {
            var supported = player.isOnGround() && !player.isTouchingWater()
                ? PortalWorksite.surveyTread(observedProbe(), player.getBlockPos(),
                    player.supportingBlockPos.orElse(null), player.getBoundingBox()) : null;
            if (supported != null && isSolidBackstop(world, supported.down())) {
                motor.moveToward(Vec3d.ofBottomCenter(supported), false, false, true, false);
                return true;
            }
            Pathfinder.Plan plan = pathfinder.search(perception, player, player.getBlockPos(),
                PortalWorksite.dryApproach(perception, dest), DRY_WALK);
            if (tracer != null && !player.getBlockPos().equals(dest)) {
                var steps = plan.steps().stream().limit(12).map(s -> s.to().toShortString()).toList();
                tracer.event("portal_walk", "stage", stage.name(), "from", player.getBlockPos().toShortString(),
                    "to", dest.toShortString(), "steps", String.join(" / ", steps) + (plan.complete() ? "" : " ..."));
            }
            if (!plan.isEmpty()) {
                route.setPlan(plan);
            } else {
                if (player.getBlockPos().equals(dest)) {
                    motor.walkOnWorkPad();
                    motor.moveToward(shoreBiasedPoint(dest), false, false, true, false);
                } else motor.lookAtPoint(Vec3d.ofCenter(dest), Motor.LookMode.SCAN);
                return player.getBlockPos().equals(dest) || !player.isOnGround();
            }
        }
        Vec3d view = null;
        if (site != null && player.getBlockPos().getSquaredDistance(dest) <= 3.5 * 3.5) {
            view = approach != null ? Vec3d.ofCenter(approach.source())
                : Vec3d.ofCenter(site.a1()).lerp(Vec3d.ofCenter(site.a2()), .5);
        }
        if (!route.isMidBridge() && !route.isMidPillar()) motor.walkOnWorkPad();
        boolean whole = route.currentPlan().complete();
        RouteExecutor.Status st = route.tick(currentTick, false, null, view);
        if (st == RouteExecutor.Status.COMPLETE || st == RouteExecutor.Status.STUCK || st == RouteExecutor.Status.INVALIDATED) {
            if (tracer != null) tracer.event("portal_landing", "stage", stage.name(), "target", dest.toShortString(),
                "feet", player.getBlockPos().toShortString(), "result",
                st == RouteExecutor.Status.COMPLETE && !whole ? "PARTIAL" : st.name());
            route.clear();
            activeRouteDest = null;
        }
        return st != RouteExecutor.Status.STUCK && st != RouteExecutor.Status.INVALIDATED;
    }

    private Vec3d shoreBiasedPoint(BlockPos feetPos) {
        return new Vec3d(
            feetPos.getX() + 0.5 + site.shore().getOffsetX() * 0.14,
            feetPos.getY(),
            feetPos.getZ() + 0.5 + site.shore().getOffsetZ() * 0.14
        );
    }

    // ===================== BUCKET & RAYCAST PRIMITIVES =====================

    private RunStatus settleExchange(ClientPlayerEntity player, ClientWorld world) {
        BlockPos p = exchange.target();
        BlockState actual = world.getBlockState(p);
        boolean changed = switch (exchange.use()) {
            case TAKE_LAVA -> !isStillLava(world, p);
            case TAKE_WATER -> !isStillWater(world, p);
            case PLACE_WATER -> isStillWater(world, p);
            case POUR_LAVA -> actual.isOf(Blocks.OBSIDIAN);
        };
        boolean unchanged = switch (exchange.use()) {
            case TAKE_LAVA, TAKE_WATER -> !changed;
            case PLACE_WATER, POUR_LAVA -> actual.isAir() || actual.isOf(Blocks.WATER) && !isStillWater(world, p);
        };
        switch (exchange.check(currentTick, PortalExchange.Counts.read(player), changed, unchanged)) {
            case WAIT -> { return RunStatus.RUNNING; }
            case UNRESOLVED -> {
                unresolved = "unconfirmed " + exchange.use() + " at " + p.toShortString();
                return fail(unresolved);
            }
            case RETRY -> { previousAim = null; }
            case CONFIRMED -> {
                perception.recordObserved(p, actual, false);
                switch (exchange.use()) {
                    case PLACE_WATER -> activeWaterPos = p;
                    case POUR_LAVA -> {
                        if (afterPour == null || !plannedFrame.contains(p)) return fail("unexpected lava receipt");
                        if (observedPouredCells.add(p)) route.memory().worked();
                        tickTelemetry(world, currentTick);
                        setStage(afterPour);
                    }
                    case TAKE_WATER -> {
                        activeWaterPos = null;
                        reclaimedWater = p;
                    }
                    case TAKE_LAVA -> {
                        skippedLavaCells.add(p);
                        carry.filled(stageTicks, moldCast
                            ? PortalSupply.returns(work, observedProbe())
                            : java.util.Map.of());
                        padTarget = null;
                        approach = null;
                        route.clear();
                    }
                }
            }
        }
        exchange = null;
        afterPour = null;
        unresolved = null;
        castSurvey = frameSurvey = null;
        return RunStatus.RUNNING;
    }

    private boolean tryUseBucket(ClientPlayerEntity player, ClientWorld world, BlockPos target,
                                 Use use, BlockHitResult hit) {
        if (client.interactionManager == null || exchange != null || bucketCooldownTicks > 0
                || !player.getMainHandStack().isOf(use.held()) || !motor.workPoseReady()
                || !dryFooting(player, world) || player.isUsingItem()) return false;
        var sample = new PortalExchange.Aim(currentTick, player.getInventory().selectedSlot,
            use, hit.getBlockPos(), hit.getSide(), player.getEyePos());
        boolean stable = sample.follows(previousAim);
        previousAim = sample;
        if (!stable) return false;
        if (use == Use.TAKE_LAVA) {
            boolean local;
            if (!moldCast && stage == Stage.CAST_WATERFALL) {
                local = new ShoreWaterfall(site).canStand(player.getBlockPos(), world::getBlockState);
            } else {
                var supply = currentSupply();
                local = supply.canSpendAtRim(target, !moldCast)
                    && supply.canReturn(work, player.getBlockPos(), observedProbe(), world::getBlockState);
            }
            if (!local || !work.suppliesPour(target) || !observedProbe().isStillLava(target)
                    || activeWaterPos == null || !isStillWater(world, activeWaterPos)) {
                abandonAngle();
                return false;
            }
        }
        previousAim = null;
        exchange = new PortalExchange(use, target, PortalExchange.Counts.read(player), currentTick);
        var res = client.interactionManager.interactItem(player, Hand.MAIN_HAND);
        if (!res.isAccepted()) {
            exchange = null;
            return false;
        }
        player.swingHand(Hand.MAIN_HAND);
        bucketCooldownTicks = 5;
        committed = true;
        return true;
    }

    private void tryPlaceBucket(ClientPlayerEntity player, ClientWorld world, int slot,
                                BlockPos target, BucketPlaceAim aim, Use use) {
        if (SurvivalReflexes.isInteractiveBlockForUse(world.getBlockState(aim.support()))) motor.requestSneak();
        player.getInventory().selectedSlot = slot;
        motor.lookAtPoint(aim.point(), Motor.LookMode.FINE);
        BlockHitResult hit = raycastPlayerLook(player, world, 4.45, RaycastContext.FluidHandling.NONE);
        if (hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(aim.support())
                || hit.getSide() != aim.face() || !aim.support().offset(aim.face()).equals(target)
                || motor.currentAimErrorDeg() >= 1.8) return;
        BlockState state = world.getBlockState(target);
        if (!state.isAir() && !state.isOf(Blocks.WATER) && !state.isReplaceable()) return;
        if (use == Use.PLACE_WATER && (world.getBlockState(aim.support()).getBlock()
                instanceof net.minecraft.block.FluidFillable || !containment(world).canWater(stage, target)
                || stage != Stage.WET_BASE && !BucketPlacement.accepts(Items.WATER_BUCKET, state))) return;
        if (use == Use.POUR_LAVA && (!containment(world).canPour(target, activeWaterPos)
                || Perception.isHazardBlock(state))) return;
        tryUseBucket(player, world, target, use, hit);
    }

    private static boolean dryFooting(ClientPlayerEntity player, ClientWorld world) {
        if (!player.isOnGround() || player.isInLava() || player.isTouchingWater()) return false;
        BlockPos feet = player.getBlockPos();
        if (isSolidBackstop(world, feet.down())) return true;
        for (Direction side : HORIZONTALS) {
            BlockPos floor = feet.down().offset(side);
            if (RouteExecutor.supportsPlayer(player.getBoundingBox(), floor) && isSolidBackstop(world, floor)) return true;
        }
        return false;
    }

    private Vec3d findLiquidAimPoint(ClientPlayerEntity player, ClientWorld world, BlockPos sourcePos, boolean water) {
        if (water ? !isStillWater(world, sourcePos) : !isStillLava(world, sourcePos)) return null;
        Vec3d eye = player.getEyePos();
        boolean reclaim = water && (stage == Stage.RECOVER_WATERFALL || stage == Stage.RECOVER_FRAME_WATER
            || stage == Stage.IDLE && departure != null) && site != null;
        var low = reclaim ? new ShoreWaterfall(site).reclaimAim() : null;
        return BucketSight.find(eye, sourcePos, water, low, point -> {
            var hit = world.raycast(new RaycastContext(eye, point, RaycastContext.ShapeType.OUTLINE,
                RaycastContext.FluidHandling.SOURCE_ONLY, player));
            return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(sourcePos);
        });
    }

    private boolean tryScoopLiquid(ClientPlayerEntity player, ClientWorld world, BlockPos sourcePos, boolean water) {
        Vec3d aim = findLiquidAimPoint(player, world, sourcePos, water);
        return aim != null && scoopAt(player, world, sourcePos, water, aim);
    }

    private boolean scoopAt(ClientPlayerEntity player, ClientWorld world, BlockPos sourcePos, boolean water, Vec3d aim) {
        int emptySlot = motor.findHotbarItem(Items.BUCKET);
        if (emptySlot < 0) return false;
        player.getInventory().selectedSlot = emptySlot;
        motor.lookAtPoint(aim, Motor.LookMode.FINE);
        if (bucketCooldownTicks > 0) return false;
        BlockHitResult hit = raycastPlayerLook(player, world, 4.45, RaycastContext.FluidHandling.SOURCE_ONLY);
        boolean onTarget = hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(sourcePos)
            && (water ? isStillWater(world, sourcePos) : isStillLava(world, sourcePos))
            && motor.currentAimErrorDeg() < 2.2;
        return onTarget && tryUseBucket(player, world, sourcePos, water ? Use.TAKE_WATER : Use.TAKE_LAVA, hit);
    }

    private boolean canSeeLiquidSource(ClientPlayerEntity player, ClientWorld world, BlockPos sourcePos, boolean water) {
        return findLiquidAimPoint(player, world, sourcePos, water) != null;
    }

    private static BlockHitResult raycastPlayerLook(ClientPlayerEntity player, ClientWorld world,
                                                    double range, RaycastContext.FluidHandling fluidMode) {
        Vec3d eye = player.getEyePos();
        Vec3d look = player.getRotationVec(1.0f);
        Vec3d end = eye.add(look.multiply(range));
        return world.raycast(new RaycastContext(eye, end, RaycastContext.ShapeType.OUTLINE, fluidMode, player));
    }

    private BucketPlaceAim findExplicitFaceAim(ClientPlayerEntity player, ClientWorld world, BlockPos support, Direction face) {
        if (support == null || face == null) return null;
        BlockState st = world.getBlockState(support);
        if (st.isAir() || !st.getFluidState().isEmpty() || st.isReplaceable()) return null;
        Vec3d eye = player.getEyePos();
        double[][] uvs = { {0.5, 0.5}, {0.5, 0.65}, {0.35, 0.5}, {0.65, 0.5}, {0.5, 0.30}, {0.5, 0.78}, {0.25, 0.25}, {0.75, 0.75} };
        for (double[] uv : uvs) {
            Vec3d pt = pointOnFace(support, face, uv[0], uv[1]);
            if (eye.squaredDistanceTo(pt) > Motor.REACH_SQ) continue;
            Vec3d end = eye.add(pt.subtract(eye).multiply(1.03));
            BlockHitResult hit = world.raycast(new RaycastContext(
                eye, end, RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, player));
            if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(support) && hit.getSide() == face) {
                return new BucketPlaceAim(support, face, pt);
            }
        }
        return null;
    }

    private BucketPlaceAim findAnyBucketPlaceAim(ClientPlayerEntity player, ClientWorld world, BlockPos targetCell) {
        Direction[] order = { Direction.DOWN, site.inward(), site.along(), site.backAlong(), site.shore(), Direction.UP };
        for (Direction offsetDir : order) {
            BlockPos support = targetCell.offset(offsetDir);
            Direction clickFace = offsetDir.getOpposite();
            BucketPlaceAim aim = findExplicitFaceAim(player, world, support, clickFace);
            if (aim != null) return aim;
        }
        return null;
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

    // ===================== LAVA SOURCE & DRY STANDING SEARCH =====================

    private static boolean isStillWater(ClientWorld world, BlockPos pos) {
        var fs = world.getBlockState(pos).getFluidState();
        return fs.isIn(FluidTags.WATER) && fs.isStill();
    }

    private static boolean isStillLava(ClientWorld world, BlockPos pos) {
        var fs = world.getBlockState(pos).getFluidState();
        return fs.isIn(FluidTags.LAVA) && fs.isStill();
    }

    private static boolean inPack(ClientPlayerEntity player, Item item) {
        for (int i = 0; i < 36; i++) if (player.getInventory().getStack(i).isOf(item)) return true;
        return false;
    }

    private int ensureItemInHotbar(ClientPlayerEntity player, Item item) {
        int slot = motor.findHotbarItem(item);
        if (slot >= 0) return slot;
        if (inPack(player, item) && !gui.isBusy()) {
            gui.startHotbarSwap(st -> st.isOf(item));
        }
        return -1;
    }

    private int ensureCobbleHotbar(ClientPlayerEntity player) {
        int slot = motor.findHotbarNonFlammableScaffold();
        if (slot >= 0) return slot;
        if (countSupportBlocks(player) > 0 && !gui.isBusy()) {
            boolean hasCheapInBackpack = false;
            var inv = player.getInventory();
            for (int i = 9; i < 36; i++) {
                ItemStack st = inv.getStack(i);
                if (!st.isEmpty() && Motor.scaffoldDisposableRank(st.getItem()) < 20) {
                    hasCheapInBackpack = true;
                    break;
                }
            }
            if (hasCheapInBackpack) {
                gui.startHotbarSwap(st -> !st.isEmpty() && Motor.scaffoldDisposableRank(st.getItem()) < 20);
            } else {
                gui.startHotbarSwap(st -> !st.isEmpty() && Motor.isNonFlammableScaffoldItem(st.getItem()));
            }
        }
        return -1;
    }
}
