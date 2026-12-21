package io.gameharness.survival;

import io.gameharness.survival.PortalExchange.Use;
import io.gameharness.survival.PortalWorksite.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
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
        PLACE_FRAME,
        WATER_MOLD_LEFT, POUR_MOLD_LEFT, RECLAIM_MOLD_LEFT,
        WATER_MOLD_RIGHT, POUR_MOLD_RIGHT, RECLAIM_MOLD_RIGHT,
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
        POUR_BOTTOM1,
        POUR_BOTTOM2,
        RECLAIM_TRENCH,
        WATERFALL_SUPPORTS, CROSS_THRESHOLD, FEED_WATERFALL, CAST_WATERFALL, RECOVER_WATERFALL,
        // Separate dry mold. Its supply can be on a different bank.
        MINE_DRAIN1,
        MINE_DRAIN2,
        PLACE_S3,
        WATER_LEFT1,
        POUR_LEFT1,
        RECLAIM_LEFT1,
        PLACE_S4,
        WATER_LEFT2,
        POUR_LEFT2,
        RECLAIM_LEFT2,
        PLACE_S5,
        WATER_RIGHT1,
        POUR_RIGHT1,
        RECLAIM_RIGHT1,
        PLACE_S6,
        WATER_RIGHT2,
        POUR_RIGHT2,
        RECLAIM_RIGHT2,
        // Stage 4: 1-high shore step (#7), back column top (#8), corner (#9) + lintel pours #1 & #2
        PLACE_S7,
        PLACE_S8,
        PLACE_S9,
        WATER_LINTEL1,
        POUR_LINTEL1,
        RECLAIM_LINTEL1,
        WATER_LINTEL2,
        POUR_LINTEL2,
        RECLAIM_LINTEL2,
        // Stage 5: wait for interior water to drain, ignite with flint & steel, step into Nether!
        DRAIN_INTERIOR,
        IGNITE,
        ENTER_PORTAL
    }

    /** Pure block probe used by unit-testable ShoreSite planning. */
    interface CellProbe {
        boolean isStillLava(BlockPos pos);
        boolean isSolid(BlockPos pos);
        boolean isPassableAir(BlockPos pos);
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

        BlockPos dryStep() { return a0().offset(shore(), 2); }
        BlockPos dryTower() { return a1().offset(shore(), 2).up(); }

        List<BlockPos> frameBuildOrder() {
            return List.of(a1().down(), a2().down(), a0(), a3(), a0().up(), a3().up(),
                dryTower().down(), a0().up(2), a3().up(2), dryStep(), dryTower(), s9(), a1().up(3), a2().up(3));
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
        BlockPos s3() { return a1().offset(inward).up(1); }
        BlockPos s4() { return a1().offset(inward).up(2); }
        BlockPos s5() { return a2().offset(inward).up(1); }
        BlockPos s6() { return a2().offset(inward).up(2); }
        BlockPos s7() { return a1().offset(shore(), 2).up(1); }
        BlockPos s8() { return a2().offset(inward).up(3); }
        BlockPos s9() { return a0().up(3); }

        List<BlockPos> allSupportCells() {
            return List.of(s1(), s2(), s3(), s4(), s5(), s6(), s7(), s8(), s9());
        }

        // Water source cells for enclosed pockets and separate dry molds.
        BlockPos waterFoot0() { return a0().offset(shore()); }
        BlockPos waterFoot1() { return a3().offset(shore()); }
        BlockPos waterBack1() { return a1(); }
        BlockPos waterBack2() { return a2(); }
        BlockPos waterTrench() { return a1(); }
        BlockPos waterLeft1() { return a1().up(1); }
        BlockPos waterLeft2() { return a1().up(2); }
        BlockPos waterRight1() { return a2().up(1); }
        BlockPos waterRight2() { return a2().up(2); }
        BlockPos waterLintel1() { return a2().up(3); }
        BlockPos waterLintel2() { return a3().up(3); }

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
    private int frameIndex;
    private List<BlockPos> frameOrder = List.of();
    private PortalSupply.Approach approach;
    private boolean checkedSupply;
    private boolean returning;
    private BlockPos padTarget;
    private int blockedAimTicks;
    private BlockPos pendingPour;
    private BlockPos pendingPlacement;
    private Item pendingMaterial;
    private int materialBefore;
    private boolean rechecking;
    private String unresolved;
    private int stageTicks;
    private int totalTicks;
    private int bucketCooldownTicks;
    private PortalExchange.Aim previousAim;
    private PortalExchange exchange;
    private BlockPos reclaimedWater;
    private int scanTicks;
    private int bankLookTicks;
    private BlockPos inspectedLeft, inspectedRight;
    private int lastDrainChange;
    private List<BlockState> aperture = List.of();
    private BlockPos activeWaterPos;
    private BlockPos activeRouteDest;
    private int lavaScoopStuckTicks;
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
                 boolean needWater, boolean needIgniter, boolean needPick, BlockPos anchor, boolean relocate) {}

    private record CachedSurvey(ClientWorld world, BlockPos feet, PortalSurvey.Stock stock, int age,
                                int lavaCount, Stage stage, PortalSurvey survey) {}

    private CachedSurvey castSurvey;
    private CachedSurvey frameSurvey;
    private Stage suspended;
    private final Set<PortalSupply.Approach> failedApproaches = new HashSet<>();
    private final Set<BlockPos> paidSupports = new HashSet<>();
    private final Set<BlockPos> placedFrame = new HashSet<>();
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
        stage = Stage.IDLE;
        site = null;
        stageTicks = 0;
        work = null;
        plannedFrame = frameOrder = List.of();
        committed = false;
        suspended = null;
        rechecking = false;
        unresolved = null;
        pendingMaterial = null;
        pendingPlacement = pendingPour = reclaimedWater = null;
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
        activeWaterPos = null;
        approach = null;
        activeRouteDest = null;
        lavaScoopStuckTicks = blockedAimTicks = 0;
        returning = false;
        skippedLavaCells.clear();
        statusText = "";
    }

    boolean isActive() { return stage != Stage.IDLE; }
    boolean isCommitted() { return isActive() && (committed || pendingMaterial != null); }
    boolean hasActiveWater() {
        return isActive() && (activeWaterPos != null || exchange != null && exchange.use() == Use.PLACE_WATER);
    }

    boolean canPause() { return !isActive() || exchange == null && pendingMaterial == null && !hasActiveWater(); }
    boolean enteringBuiltPortal() { return stage == Stage.ENTER_PORTAL && latchedIgnited && latchedFrameBlocks == 10; }
    boolean protects(BlockPos cell) {
        return invested() && (paidSupports.contains(cell) || plannedFrame.contains(cell)
            || work.fill().contains(cell) || cell.equals(activeWaterPos));
    }
    boolean hasWork(boolean frame) {
        return frame == frameRequested && work != null && (isActive() || suspended != null);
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
    int castFrameBlocks() { return Math.min(10, observedPassiveCells.size() + observedPouredCells.size()); }
    List<BlockPos> castPassiveCells() { return new ArrayList<>(observedPassiveCells); }
    List<BlockPos> castPouredCells() { return new ArrayList<>(observedPouredCells); }

    static boolean hasFrameKit(ClientPlayerEntity player) {
        return player != null && GuiHands.countItem(player, Items.OBSIDIAN) >= 10
            && GuiHands.countItem(player, Items.FLINT_AND_STEEL) > 0;
    }

    /** True if the player carries the core shore-casting kit (bucket w/ water, flint & steel, pickaxe, >= 9 cobble/blocks). */
    static boolean hasCastingKit(ClientPlayerEntity player) {
        if (player == null) return false;
        boolean hasBucket = GuiHands.countItem(player, Items.WATER_BUCKET) > 0;
        boolean hasFlint = GuiHands.countItem(player, Items.FLINT_AND_STEEL) > 0;
        boolean hasPick = TaskRunner.bestPickaxeTier(player) >= 1;
        boolean hasBlocks = countSupportBlocks(player) >= 9;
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

    Quote quote(ClientPlayerEntity player, ClientWorld world, boolean frame) {
        if (world == null || player == null || !net.minecraft.world.World.OVERWORLD.equals(world.getRegistryKey())) {
            return PortalSurvey.unavailable("need an Overworld worksite", ScanReport.EMPTY).quote();
        }
        var stock = PortalSurvey.Stock.carried(player);
        var cached = frame ? frameSurvey : castSurvey;
        BlockPos feet = player.getBlockPos();
        int lavaCount = perception.observedLava().size();
        if (cached != null && cached.world == world && cached.feet.equals(feet) && cached.stock.equals(stock)
                && cached.stage == stage && cached.lavaCount == lavaCount && player.age - cached.age < 8) {
            return cached.survey.quote();
        }
        var result = survey(player, frame, stock);
        cached = new CachedSurvey(world, feet, stock, player.age, lavaCount, stage, result);
        if (frame) frameSurvey = cached;
        else castSurvey = cached;
        return result.quote();
    }

    private boolean invested() {
        return work != null && (pendingMaterial != null || committed || activeWaterPos != null);
    }

    void start(ClientPlayerEntity player, ClientWorld world, boolean frame) {
        if (isActive()) return;
        if (suspended != null && frame == frameRequested && work != null) {
            setStage(suspended);
            suspended = null;
            totalTicks = 0;
            rechecking = true;
            statusText = "rechecking paid portal work";
            return;
        }
        frameRequested = frame;
        rechecking = false;
        unresolved = null;
        suspended = null;
        work = null;
        site = null;
        committed = false;
        paidSupports.clear();
        placedFrame.clear();
        castSurvey = frameSurvey = null;
        setStage(Stage.SCAN_SITE);
        totalTicks = scanTicks = bucketCooldownTicks = frameIndex = 0;
        activeWaterPos = pendingPour = pendingPlacement = preparationTarget = reclaimedWater = null;
        exchange = null;
        pendingMaterial = null;
        surveyedRims.clear();
        nextRimTick = 16;
        bankLookTicks = 0;
        inspectedLeft = inspectedRight = null;
        bankRetries = 0;
        skippedLavaCells.clear();
        statusText = frame ? "surveying a dry frame site" : "scanning lava pool shore";
    }

    void clearActive() {
        if (isActive() && invested()) {
            // End control, retain intent and paid cells until the next grant for this method.
            suspended = stage;
        } else if (suspended == null) {
            committed = false;
            site = null;
            work = null;
            plannedFrame = frameOrder = List.of();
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
            public boolean isPassableAir(BlockPos pos) {
                BlockState st = perception.getObserved(pos);
                return st != null && (st.isAir() || st.isReplaceable() && st.getFluidState().isEmpty()
                    && !Perception.isHazardBlock(st));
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

    /** Count only intact, witnessed payments at this site. Freeze the last result across transfer. */
    void tickTelemetry(ClientWorld world) {
        if (world == null || site == null || !committed || client.player == null
                || !net.minecraft.world.World.OVERWORLD.equals(world.getRegistryKey())
                || work.dock().getSquaredDistance(client.player.getBlockPos()) > 8 * 8) return;
        int intact = 0;
        for (BlockPos p : plannedFrame) {
            boolean paid = frameRequested ? placedFrame.contains(p)
                : observedPassiveCells.contains(p) || observedPouredCells.contains(p);
            if (paid && world.getBlockState(p).isOf(Blocks.OBSIDIAN)) intact++;
        }
        latchedFrameBlocks = intact;
        latchedIgnited = intact == 10 && site.interiorCells().stream()
            .allMatch(p -> world.getBlockState(p).isOf(Blocks.NETHER_PORTAL));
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
        tickTelemetry(world);
        if (latchedFrameBlocks != (frameRequested ? placedFrame.size() : castFrameBlocks()))
            return fail("paid frame has changed, inspect the damaged site");
        if (activeWaterPos != null && !isStillWater(world, activeWaterPos))
            return fail("the paid water source has disappeared");
        var quote = survey(player, frameRequested, PortalSurvey.Stock.carried(player)).quote();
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
        if (bucketCooldownTicks > 0) bucketCooldownTicks--;
        totalTicks++;
        stageTicks++;

        if (totalTicks > 6000 || stageTicks > 420 && stage != Stage.CLEAR_BANK) {
            return fail("no progress while " + statusText);
        }
        if (gui.isBusy()) {
            gui.tick();
            statusText = "equipping portal gear";
            return RunStatus.RUNNING;
        }
        if (exchange != null) return settleExchange(player, world);
        if (pendingMaterial != null) {
            motor.requestSneak();
            BlockState placed = world.getBlockState(pendingPlacement);
            if (BlockRepair.confirmed(pendingMaterial, placed)
                    && (pendingMaterial != Items.OBSIDIAN || GuiHands.countItem(player, pendingMaterial) == materialBefore - 1)) {
                perception.recordObserved(pendingPlacement, placed, false);
                committed = true;
                if (pendingMaterial == Items.OBSIDIAN) placedFrame.add(pendingPlacement);
                else paidSupports.add(pendingPlacement);
            } else if (bucketCooldownTicks > 0) {
                return RunStatus.RUNNING;
            } else {
                pendingPlacement = null;
            }
            pendingMaterial = null;
        }
        if (rechecking) return resume(player, world);

        tickTelemetry(world);

        RunStatus res = switch (stage) {
            case IDLE, SCAN_SITE -> tickScanSite(player, world);
            case APPROACH_SITE -> tickApproachSite(player, world);
            case CHECK_SUPPLY -> tickCheckSupply(player, world);
            case CLEAR_BANK -> tickClearBank(player, world);
            case PREPARE_DRY -> tickPrepareDry(player, world);
            case PLACE_FRAME -> tickPlaceFrame(player, world);
            case WATER_MOLD_LEFT -> tickPlaceWater(player, world, site.a1(), site.a1().offset(site.inward()), site.shore(),
                site.a1().offset(site.shore(), 2), null, null, Stage.POUR_MOLD_LEFT, "wetting left mold");
            case POUR_MOLD_LEFT -> tickPourLavaCell(player, world, site.a0(), site.a0().down(), Direction.UP,
                site.a0().offset(site.shore(), 2), null, null, false, Stage.RECLAIM_MOLD_LEFT, "casting left foot");
            case RECLAIM_MOLD_LEFT -> tickReclaimWater(player, world, site.a1(), site.a1().offset(site.shore(), 2),
                null, null, Stage.WATER_MOLD_RIGHT, "reclaiming left mold water");
            case WATER_MOLD_RIGHT -> tickPlaceWater(player, world, site.a2(), site.a2().offset(site.inward()), site.shore(),
                site.a2().offset(site.shore(), 2), null, null, Stage.POUR_MOLD_RIGHT, "wetting right mold");
            case POUR_MOLD_RIGHT -> tickPourLavaCell(player, world, site.a3(), site.a3().down(), Direction.UP,
                site.a3().offset(site.shore(), 2), null, null, false, Stage.RECLAIM_MOLD_RIGHT, "casting right foot");
            case RECLAIM_MOLD_RIGHT -> tickReclaimWater(player, world, site.a2(), site.a2().offset(site.shore(), 2),
                null, null, Stage.PLACE_S3, "reclaiming right mold water");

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
                needsTrenchFloorMine(world) ? Stage.MINE_TRENCH : Stage.POUR_BOTTOM1, "pouring enclosed trench water");
            case POUR_BOTTOM1 -> tickPourLavaCell(player, world, site.a1().down(), site.a1().down().offset(site.inward()), site.shore(),
                workStand(site.a2(), 1), null, null, true, Stage.POUR_BOTTOM2, "casting bottom threshold #1");
            case POUR_BOTTOM2 -> tickPourLavaCell(player, world, site.a2().down(), site.a2().down().offset(site.inward()), site.shore(),
                workStand(site.a2(), 1), null, null, true, Stage.RECLAIM_TRENCH, "casting bottom threshold #2");
            case RECLAIM_TRENCH -> tickReclaimWater(player, world, site.waterTrench(), workStand(site.a1(), 1), null, null,
                moldCast ? Stage.MINE_DRAIN1 : Stage.WATERFALL_SUPPORTS, "reclaiming trench water");

            case WATERFALL_SUPPORTS, CROSS_THRESHOLD, FEED_WATERFALL, CAST_WATERFALL, RECOVER_WATERFALL ->
                tickWaterfall(player, world, new ShoreWaterfall(site));

            // The dry mold has no in-pool working platform.
            case MINE_DRAIN1 -> tickMineSingleBlock(player, world, workStand(site.a1(), 1).down(), moldCast ? work.dock() : workStand(site.a1(), 2), Stage.MINE_DRAIN2, "digging drain gutter #1");
            case MINE_DRAIN2 -> tickMineSingleBlock(player, world, workStand(site.a2(), 1).down(), workStand(site.a2(), 2), moldCast ? Stage.WATER_MOLD_LEFT : Stage.PLACE_S3, "digging drain gutter #2");
            case PLACE_S3 -> tickPlaceCobble(player, world, site.s3(), workStand(site.a1(), 2), null, null, false, Stage.WATER_LEFT1, "placing left waterfall backstop #1");
            case WATER_LEFT1 -> tickPlaceWater(player, world, site.waterLeft1(), site.s3(), site.shore(),
                workStand(site.a1(), 2), null, null, Stage.POUR_LEFT1, "pouring left pillar water #1");
            case POUR_LEFT1 -> tickPourLavaCell(player, world, site.a0().up(1), site.a0(), Direction.UP,
                workStand(site.a0(), 2), null, null, false, Stage.RECLAIM_LEFT1, "casting left pillar #1");
            case RECLAIM_LEFT1 -> tickReclaimWater(player, world, site.waterLeft1(), workStand(site.a1(), 2), null, null, Stage.PLACE_S4, "reclaiming left pillar water #1");
            case PLACE_S4 -> tickPlaceCobble(player, world, site.s4(), workStand(site.a1(), 2), moldCast ? step() : null, null, false, Stage.WATER_LEFT2, "placing left waterfall backstop #2");
            case WATER_LEFT2 -> tickPlaceWater(player, world, site.waterLeft2(), site.s4(), site.shore(),
                workStand(site.a1(), 2), null, null, Stage.POUR_LEFT2, "pouring left pillar water #2");
            case POUR_LEFT2 -> tickPourLavaCell(player, world, site.a0().up(2), site.a0().up(1), Direction.UP,
                workStand(site.a0(), 2), moldCast ? step() : null, null, false, Stage.RECLAIM_LEFT2, "casting left pillar #2");
            case RECLAIM_LEFT2 -> tickReclaimWater(player, world, site.waterLeft2(), workStand(site.a1(), 2), null, null, Stage.PLACE_S5, "reclaiming left pillar water #2");

            // Stage 3b: cast right pillar layer-by-layer (y=64 then y=65) so ZERO water crosses a3!
            case PLACE_S5 -> tickPlaceCobble(player, world, site.s5(), workStand(site.a2(), 2), null, null, false, Stage.WATER_RIGHT1, "placing right waterfall backstop #1");
            case WATER_RIGHT1 -> tickPlaceWater(player, world, site.waterRight1(), site.s5(), site.shore(),
                workStand(site.a2(), 2), null, null, Stage.POUR_RIGHT1, "pouring right pillar water #1");
            case POUR_RIGHT1 -> tickPourLavaCell(player, world, site.a3().up(1), site.a3(), Direction.UP,
                workStand(site.a3(), 2), null, null, false, Stage.RECLAIM_RIGHT1, "casting right pillar #1");
            case RECLAIM_RIGHT1 -> tickReclaimWater(player, world, site.waterRight1(), workStand(site.a2(), 2), null, null, Stage.PLACE_S6, "reclaiming right pillar water #1");
            case PLACE_S6 -> tickPlaceCobble(player, world, site.s6(), workStand(site.a2(), 2), moldCast ? step() : null, null, false, Stage.WATER_RIGHT2, "placing right waterfall backstop #2");
            case WATER_RIGHT2 -> tickPlaceWater(player, world, site.waterRight2(), site.s6(), site.shore(),
                workStand(site.a2(), 2), null, null, Stage.POUR_RIGHT2, "pouring right pillar water #2");
            case POUR_RIGHT2 -> tickPourLavaCell(player, world, site.a3().up(2), site.a3().up(1), Direction.UP,
                workStand(site.a3(), 2), moldCast ? step() : null, null, false, Stage.RECLAIM_RIGHT2, "casting right pillar #2");
            case RECLAIM_RIGHT2 -> tickReclaimWater(player, world, site.waterRight2(), workStand(site.a2(), 2), null, null, Stage.PLACE_S7, "reclaiming right pillar water #2");

            // A recessed shore already gives one block of elevation; dry molds need a second step.
            case PLACE_S7 -> moldCast ? buildDryStair(player, world)
                : tickPlaceCobble(player, world, step(), workStand(site.a2(), 2), null, null, false, Stage.PLACE_S8, "placing shore step-up block");
            case PLACE_S8 -> tickPlaceCobble(player, world, site.s8(), site.s7().up(), upperStep(), upperTower(), false, Stage.PLACE_S9, "placing lintel waterfall backstop");
            case PLACE_S9 -> tickPlaceCobble(player, world, site.s9(), site.s7().up(), upperStep(), upperTower(), false, Stage.WATER_LINTEL1, "placing upper corner support");
            case WATER_LINTEL1 -> tickPlaceWater(player, world, site.waterLintel1(), site.s8(), site.shore(),
                site.s7().up(), upperStep(), upperTower(), Stage.POUR_LINTEL1, "pouring drained lintel waterfall #1");
            case POUR_LINTEL1 -> tickPourLavaCell(player, world, site.a1().up(3), site.s9(), site.along(),
                workStand(site.a2(), 2), null, null, false, Stage.RECLAIM_LINTEL1, "casting top lintel #1");
            case RECLAIM_LINTEL1 -> tickReclaimWater(player, world, site.waterLintel1(), workStand(site.a2(), 2), upperStep(), upperTower(), Stage.WATER_LINTEL2, "reclaiming lintel water #1");
            case WATER_LINTEL2 -> tickPlaceWater(player, world, site.waterLintel2(), site.a3().up(2), Direction.UP,
                site.s7().up(), upperStep(), upperTower(), Stage.POUR_LINTEL2, "pouring final lintel water");
            case POUR_LINTEL2 -> tickPourLavaCell(player, world, site.a2().up(3), site.a1().up(3), site.along(),
                workStand(site.a3(), 2), null, null, false, Stage.RECLAIM_LINTEL2, "casting top lintel #2");
            case RECLAIM_LINTEL2 -> tickReclaimWater(player, world, site.waterLintel2(), workStand(site.a3(), 2), upperStep(), upperTower(), Stage.DRAIN_INTERIOR, "reclaiming final water");

            // Stage 5: drain, ignite, enter Nether!
            case DRAIN_INTERIOR -> tickDrainInterior(player, world);
            case IGNITE -> tickIgnite(player, world);
            case ENTER_PORTAL -> tickEnterPortal(player, world);
        };

        // Hard lava-edge safety clamp: whenever directly adjacent to LAVA (never harmless 1-deep dry stone pits!),
        // engage vanilla sneak so it is physically impossible to step off a rim into lava!
        if (stage != Stage.ENTER_PORTAL && stage != Stage.IDLE && stage != Stage.SCAN_SITE
                && isDirectlyAdjacentToLava(world, player.getBlockPos()) && !isJumpingOntoStep(player)) {
            motor.requestSneak();
        }
        return res;
    }

    private RunStatus tickWaterfall(ClientPlayerEntity player, ClientWorld world, ShoreWaterfall fall) {
        var feet = player.getBlockPos();
        if (stage == Stage.WATERFALL_SUPPORTS) {
            // Deep or irregular sites can contain temporary shore pits. Refill
            // them before placing either end of the water guide.
            for (var lip : List.of(site.waterFoot0(), site.waterFoot1())) {
                if (!isSolidBackstop(world, lip))
                    return tickPlaceCobble(player, world, lip, lip.offset(site.shore()).up(), null, null, true,
                        Stage.WATERFALL_SUPPORTS, "restoring dry footing for the water guide");
            }
            for (BlockPos p : fall.supports()) {
                if (fall.arm().equals(p) || isSolidBackstop(world, p)) continue;
                var stand = work.dock();
                if (p.equals(fall.tower().up(3)) && (!dryFooting(player, world)
                        || !feet.equals(fall.step().up()))) {
                    statusText = "stepping onto the low curb to reach the tower";
                    climbOneStepBlock(player, world, fall.step());
                    return RunStatus.RUNNING;
                }
                if (underfoot(player, p) || player.getBoundingBox().intersects(new net.minecraft.util.math.Box(p))) {
                    statusText = "backing away from the support face";
                    navigateDryAroundPool(player, world, stand);
                    return RunStatus.RUNNING;
                }
                return tickPlaceCobble(player, world, p, stand, null, null, false, Stage.WATERFALL_SUPPORTS,
                    "building a single waterfall guide");
            }
            setStage(Stage.CROSS_THRESHOLD);
            return RunStatus.RUNNING;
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
        if (!fall.canStand(feet, world::getBlockState)) {
            if (stageTicks > 100) return fail("lost the cooled platform");
            statusText = "returning to the cooled platform";
            navigateDryAroundPool(player, world, fall.pad());
            return RunStatus.RUNNING;
        }
        motor.requestSneak();
        if (stage == Stage.FEED_WATERFALL) {
            if (!isSolidBackstop(world, fall.arm())) {
                return tickPlaceCobble(player, world, fall.arm(), fall.pad(), null, null, false,
                    Stage.FEED_WATERFALL, "extending the arm over the corner");
            }
            return tickPlaceWater(player, world, fall.source(), fall.tower().up(3), site.backAlong(),
                fall.alternate(), null, null, Stage.CAST_WATERFALL, "feeding the channel behind the frame");
        }
        if (stage == Stage.RECOVER_WATERFALL) {
            return tickReclaimWater(player, world, fall.source(), fall.alternate(), null, null,
                Stage.DRAIN_INTERIOR, "reclaiming the waterfall");
        }
        BlockPos target = fall.next(observedPouredCells);
        if (target == null) {
            setStage(Stage.RECOVER_WATERFALL);
            return RunStatus.RUNNING;
        }
        if (padTarget != null && !padTarget.equals(feet)) {
            if (!fall.canStand(padTarget, world::getBlockState)) return fail("blocked second casting stance");
            motor.moveToward(Vec3d.ofBottomCenter(padTarget), false, false, true, false);
            statusText = "adjusting the casting angle";
            return RunStatus.RUNNING;
        }
        BlockPos support = fall.contact(target);
        Direction face = support.equals(target.down()) ? Direction.UP : site.backAlong();
        BlockPos other = feet.equals(fall.pad()) ? fall.alternate() : fall.pad();
        return tickPourLavaCell(player, world, target, support, face, other, null, null, false,
            Stage.CAST_WATERFALL, "casting " + (target.getY() == fall.arm().getY() ? "lintel" : "pillar")
                + " from the cooled platform");
    }

    private BlockPos workStand(BlockPos base, int depth) {
        BlockPos pad = base.offset(site.shore(), depth);
        return work.method() == Method.SHORE ? pad.up() : pad;
    }

    private BlockPos step() {
        return workStand(site.a1(), 2);
    }

    private BlockPos upperStep() { return moldCast ? site.dryStep() : step(); }
    private BlockPos upperTower() { return moldCast ? site.dryTower() : null; }

    private RunStatus buildDryStair(ClientPlayerEntity player, ClientWorld world) {
        if (!isSolidBackstop(world, site.dryStep())) return prepareCell(player, world, site.dryStep(), true);
        if (!isSolidBackstop(world, site.dryTower())) return prepareCell(player, world, site.dryTower(), true);
        setStage(Stage.PLACE_S8);
        return RunStatus.RUNNING;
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
        returning = false;
        padTarget = null;
        preparationTarget = null;
        route.clear();
    }

    // ===================== STAGE 0: SCAN OBSERVED LAVA POOL =====================

    private PortalSurvey survey(ClientPlayerEntity player, boolean frame, PortalSurvey.Stock stock) {
        CellProbe probe = observedProbe();
        if (work != null && frameRequested == frame) {
            var progress = new PortalSurvey.Progress(placedFrame.size(), observedPouredCells.size() + (pendingPour == null ? 0 : 1),
                paidSupports.size(), activeWaterPos != null, latchedIgnited,
                (suspended == null ? stage : suspended).ordinal() <= Stage.MINE_DRAIN2.ordinal());
            var supply = PortalSupply.from(work, probe, perception.observedLava(), skippedLavaCells, failedApproaches);
            String obstacle = work.dock().getSquaredDistance(player.getBlockPos()) > 24 * 24
                ? "return to the paid portal worksite" : unresolved;
            if (suspended != null && latchedFrameBlocks != (frame ? placedFrame.size() : castFrameBlocks()))
                obstacle = "inspect damaged paid frame";
            return PortalSurvey.price(work, stock, supply, lastScanReport, progress, obstacle);
        }
        // A timeout does not repair a curb. Reconsider site-level access only from
        // another approach, and require a changed support even for overlapping pads.
        if (rejectedFrom != null && rejectedFrom.getSquaredDistance(player.getBlockPos()) > 4) {
            rejectedSites.clear();
            rejectedFrom = null;
        }
        blockedSupports.removeIf(probe::isSolid);
        var result = PortalSurvey.find(probe, perception.observedLava(), player.getBlockPos(), stock, frame,
            rejectedSites, blockedSupports, skippedLavaCells, failedApproaches);
        if (!frame) {
            ScanReport r = result.report();
            lastScanReport = new ScanReport(r.observedLavaTotal(), r.stillLavaCount(), r.candidatesChecked(),
                r.rejectedFloor(), r.rejectedFeet(), r.rejectedCeiling(), r.rejectedBank(),
                r.rejectedNearbyLava(), r.rejectedPrepLimit(), result.quote().validSite());
        }
        return result;
    }

    private RunStatus tickScanSite(ClientPlayerEntity player, ClientWorld world) {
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
            var proposal = survey(player, frameRequested, PortalSurvey.Stock.carried(player));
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

    private static boolean isSolidBackstop(ClientWorld world, BlockPos pos) {
        BlockState st = world.getBlockState(pos);
        return Perception.isSolidSupport(st) && st.getFluidState().isEmpty();
    }

    private RunStatus tickApproachSite(ClientPlayerEntity player, ClientWorld world) {
        statusText = "walking to the surveyed portal pad";
        if (player.isOnGround() && player.getBlockPos().equals(work.dock())) {
            if (!dryFooting(player, world)) return fail("lost dry pad on approach");
            var price = survey(player, frameRequested, PortalSurvey.Stock.carried(player));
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
            if (supply.sources().size() < needed) return fail("insufficient usable lava after checking the rim");
            approach = supply.limiting(needed);
            if (approach == null) {
                setStage(Stage.APPROACH_SITE);
                return RunStatus.RUNNING;
            }
        }
        if (!player.getBlockPos().equals(approach.stand())) {
            navigateDryAroundPool(player, world, approach.stand());
        } else {
            motor.requestSneak();
            motor.lookAtPoint(Vec3d.ofCenter(approach.source()), Motor.LookMode.FINE);
            if (player.isSneaking() && dryFooting(player, world)) {
                if (canSeeLiquidSource(player, world, approach.source(), false)) {
                    checkedSupply = true;
                    setStage(Stage.APPROACH_SITE);
                } else if (++blockedAimTicks > 8) abandonAngle();
            }
        }
        return RunStatus.RUNNING;
    }

    private void abandonAngle() {
        failedApproaches.add(approach);
        castSurvey = null;
        approach = null;
        lavaScoopStuckTicks = blockedAimTicks = 0;
        route.clear();
    }

    private RunStatus tickClearBank(ClientPlayerEntity player, ClientWorld world) {
        if (!PortalWorksite.nearBank(site, player.getBlockPos())) return rejectBank("left work pad before preparation", null);
        CellProbe probe = observedProbe();
        BlockPos occluded = null;
        for (BlockPos p : work.clear()) {
            if (probe.unknown(p) || probe.isPassableAir(p)) continue;
            if (!probe.isClearableDryBlock(p)) return rejectBank("unsafe bank obstruction at " + p.toShortString(), null);
            if (underfoot(player, p) || motor.findAimPoint(p) == null) {
                if (occluded == null) occluded = p;
                continue;
            }
            return prepareCell(player, world, p, false);
        }
        List<BlockPos> patches = new ArrayList<>();
        BlockPos inspect = null;
        for (BlockPos p : work.fill()) {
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
            setStage(simple ? Stage.PLACE_DIVIDER : Stage.MINE_FOOT0_PIT);
        } else setStage(Stage.PREPARE_DRY);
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
            if (world.getBlockState(target).isToolRequired() && TaskRunner.bestPickaxeTier(player) > 0) {
                boolean equipped = false;
                for (int i = 0; i < 9; i++) {
                    if (TaskRunner.pickaxeTier(player.getInventory().getStack(i).getItem()) > 0) {
                        equipped = true;
                        break;
                    }
                }
                if (!equipped && gui.startHotbarSwap(stack -> TaskRunner.pickaxeTier(stack.getItem()) > 0)) {
                    return RunStatus.RUNNING;
                }
            }
            motor.requestSneak();
            motor.mineBlock(target, false, false);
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
        Motor.PlacementHit hit = motor.findPlacementHit(target);
        if (hit == null) return;
        pendingMaterial = client.player.getInventory().getStack(slot).getItem();
        pendingPlacement = target;
        materialBefore = GuiHands.countItem(client.player, pendingMaterial);
        if (BlockRepair.place(client.player, motor, hit, slot)) {
            bucketCooldownTicks = 5;
        } else {
            pendingMaterial = null;
            pendingPlacement = null;
        }
    }

    private RunStatus tickPrepareDry(ClientPlayerEntity player, ClientWorld world) {
        for (BlockPos base : List.of(site.a1(), site.a2())) {
            BlockPos threshold = base.down();
            if (!world.getBlockState(threshold).isAir()) return prepareCell(player, world, threshold, false);
            if (!Perception.isSolidSupport(world.getBlockState(threshold.down()))) {
                return fail("exposed unsafe threshold floor at " + threshold.toShortString());
            }
        }
        if (frameRequested) {
            frameOrder = site.frameBuildOrder();
            setStage(Stage.PLACE_FRAME);
        } else {
            for (BlockPos base : List.of(site.a1(), site.a2())) {
                BlockPos back = base.offset(site.inward());
                if (!isSolidBackstop(world, back)) return prepareCell(player, world, back, true);
            }
            if (!isSolidBackstop(world, step())) return prepareCell(player, world, step(), true);
            setStage(Stage.WATER_TRENCH);
        }
        return RunStatus.RUNNING;
    }

    private RunStatus tickPlaceFrame(ClientPlayerEntity player, ClientWorld world) {
        if (frameIndex == frameOrder.size()) {
            setStage(Stage.DRAIN_INTERIOR);
            return RunStatus.RUNNING;
        }
        BlockPos target = frameOrder.get(frameIndex);
        boolean support = !site.isFrameOrInterior(target);
        BlockState state = world.getBlockState(target);
        if (target.getY() <= site.a0().getY() && !Perception.isSolidSupport(world.getBlockState(target.down()))) {
            return fail("lost frame footing at " + target.toShortString());
        }
        if (support ? Perception.isSolidSupport(state) : state.isOf(Blocks.OBSIDIAN)) {
            if (!support && !placedFrame.contains(target)) return fail("unexpected existing obsidian");
            frameIndex++;
            setStage(Stage.PLACE_FRAME);
            return RunStatus.RUNNING;
        }
        if (!state.isReplaceable() || !state.getFluidState().isEmpty()) return fail("blocked frame at " + target.toShortString());
        statusText = (support ? "placing frame support " : "placing obsidian ") + target.toShortString();
        int slot = support ? ensureCobbleHotbar(player) : ensureItemInHotbar(player, Items.OBSIDIAN);
        if (slot < 0) return gui.isBusy() ? RunStatus.RUNNING : fail("missing material for " + statusText);
        if (motor.findPlacementHit(target) != null) {
            motor.requestSneak();
            place(target, slot);
        } else if (target.equals(site.s9())) {
            climbTwoStepTower(player, world, site.dryStep(), site.dryTower());
        } else if (target.getY() == site.a0().getY() + 2) {
            climbOneStepBlock(player, world, step());
        } else {
            BlockPos stand = workStand(target.down(target.getY() - site.a0().getY()), 2);
            if (support || stand.equals(step())) stand = workStand(site.a2(), 2);
            moveToDryGroundSpot(player, world, stand, false, false);
        }
        return RunStatus.RUNNING;
    }

    // ===================== GENERIC PLACE / WATER / POUR / RECLAIM STEPS =====================

    private RunStatus tickPlaceCobble(ClientPlayerEntity player, ClientWorld world, BlockPos targetPos,
                                      BlockPos standPos, BlockPos climbStep, BlockPos climbTower,
                                      boolean rimPeek, Stage nextStage, String label) {
        statusText = label;
        BlockState existing = world.getBlockState(targetPos);
        if (Perception.isSolidSupport(existing)) {
            setStage(nextStage);
            return RunStatus.RUNNING;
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
            if ((foot || stage == Stage.MINE_DRAIN1 || stage == Stage.MINE_DRAIN2)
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

    private RunStatus controlledCut(ClientPlayerEntity player, ClientWorld world, BlockPos p) {
        motor.requestSneak();
        if (!player.isSneaking() || !dryFooting(player, world)) return RunStatus.RUNNING;
        if ((stage == Stage.MINE_DRAIN1 || stage == Stage.MINE_DRAIN2) && stageTicks < 24
                && world.getBlockState(p.offset(site.inward())).isOf(Blocks.WATER)) {
            statusText = "waiting for trench water to recede";
            return RunStatus.RUNNING;
        }
        if (!containment(world).canCut(stage, p, activeWaterPos) || !escape(player, world, p))
            return fail("lost containment or retreat at " + p.toShortString());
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
        if (world.getBlockState(targetPos).isOf(Blocks.OBSIDIAN)) {
            if (passiveFoot) {
                observedPassiveCells.add(targetPos);
                tickTelemetry(world);
            }
            setStage(nextStage);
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
        if (climbTower != null || climbStep != null || rimPeek) motor.requestSneak();
        tryScoopLiquid(player, world, waterPos, true);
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
                BlockPos dryStand = p.equals(site.a1())
                    ? site.a1().offset(site.shore()).up()
                    : site.a2().offset(site.shore()).up();
                Vec3d aim = motor.findAimPoint(p);
                if (!canCut(st)) return fail("blocked threshold basin");
                if (aim == null || underfoot(player, p)) {
                    moveToDryGroundSpot(player, world, dryStand, false, true);
                    motor.requestSneak();
                } else {
                    motor.requestSneak();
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
                setStage(Stage.POUR_BOTTOM1);
            } else {
                statusText = "sealing deep lava trench walls";
                motor.requestSneak();
            }
            return RunStatus.RUNNING;
        }

        // Stand safely sneaking at the dry stone lip directly opposite nextMine so we look cleanly down into the trench!
        BlockPos dryStand = nextMine.equals(site.a1().down())
            ? site.a1().offset(site.shore()).up()
            : site.a2().offset(site.shore()).up();
        Vec3d aim = motor.findAimPoint(nextMine);
        if (!canCut(world.getBlockState(nextMine))) return fail("cannot open threshold trench");
        if (aim == null || underfoot(player, nextMine)) {
            moveToDryGroundSpot(player, world, dryStand, false, true);
            motor.requestSneak();
        } else {
            motor.requestSneak();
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
            if (!targetCell.equals(pendingPour)) return fail("obsidian formed before a verified pour at " + targetCell.toShortString());
            pendingPour = null;
            observedPouredCells.add(targetCell);
            tickTelemetry(world);
            setStage(nextStage);
            return RunStatus.RUNNING;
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

        if (returning) {
            if (stage != Stage.CAST_WATERFALL && !player.getBlockPos().equals(work.dock())
                    && !(dryFooting(player, world) && findAnyBucketPlaceAim(player, world, targetCell) != null)) {
                statusText = "carrying lava back to the mold";
                navigateDryAroundPool(player, world, work.dock());
                return RunStatus.RUNNING;
            }
            returning = false;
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
            motor.requestSneak();
            motor.lookAtPoint(Vec3d.ofCenter(targetCell), Motor.LookMode.FINE);
            if (stageTicks > 100) return fail("no cooling water for " + label);
        } else if (aim != null && (climbTower == null && climbStep == null || player.getBlockY() >= standPos.getY())) {
            tryPlaceBucket(player, world, lavaSlot, targetCell, aim, Use.POUR_LAVA);
        } else if (stage == Stage.CAST_WATERFALL) {
            if (padTarget == null) padTarget = standPos;
            else if (stageTicks > 100) return fail("no pouring face from either side of the platform");
            motor.moveToward(Vec3d.ofBottomCenter(padTarget), false, false, true, false);
        } else {
            positionForAction(player, world, standPos, climbStep, climbTower, rimPeek);
        }
        return RunStatus.RUNNING;
    }

    private RunStatus tickScoopLava(ClientPlayerEntity player, ClientWorld world, String parentLabel) {
        statusText = "scooping lava for " + parentLabel;
        if (bucketCooldownTicks > 0) return RunStatus.RUNNING;
        int emptySlot = ensureItemInHotbar(player, Items.BUCKET);
        if (emptySlot < 0) {
            if (gui.isBusy() || stageTicks < 20) return RunStatus.RUNNING;
            return fail("need an empty bucket to fetch lava: " + statusText);
        }

        boolean platform = stage == Stage.CAST_WATERFALL;
        if (dryFooting(player, world) && (approach == null || !player.getBlockPos().equals(approach.stand()))) {
            // The chosen path is an estimate. A safe, paid stance with a
            // current bucket ray needs no walk out to a nominated rim cell.
            BlockPos direct = reachableSource(player, world);
            if (direct != null && (platform || currentSupply().returnPaths().containsKey(player.getBlockPos()))) {
                route.clear();
                approach = new PortalSupply.Approach(direct, player.getBlockPos());
                blockedAimTicks = lavaScoopStuckTicks = 0;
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
            var supply = currentSupply();
            int needed = (moldCast ? 10 : 8) - observedPouredCells.size();
            if (supply.sources().size() < needed) {
                return fail("need " + (needed - supply.sources().size()) + " more serviceable lava sources");
            }
            approach = supply.next(player.getBlockPos());
            lavaScoopStuckTicks = blockedAimTicks = 0;
        }
        BlockPos source = approach.source();
        if (++lavaScoopStuckTicks > 190 || !observedProbe().isStillLava(source)) {
            abandonAngle();
        } else if (!player.getBlockPos().equals(approach.stand())) {
            navigateDryAroundPool(player, world, approach.stand());
        } else if (canSeeLiquidSource(player, world, source, false)) {
            motor.requestSneak();
            tryScoopLiquid(player, world, source, false);
        } else {
            motor.requestSneak();
            motor.lookAtPoint(Vec3d.ofCenter(source), Motor.LookMode.FINE);
            if (++blockedAimTicks > 12) abandonAngle();
        }
        return RunStatus.RUNNING;
    }

    private BlockPos reachableSource(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        Vec3d eye = player.getEyePos();
        Vec3d gaze = player.getRotationVec(1);
        BlockPos best = null;
        double cost = Double.POSITIVE_INFINITY;
        for (BlockPos p : perception.observedLava()) {
            if (p.getSquaredDistance(feet) > 25 || !work.suppliesPour(p) || skippedLavaCells.contains(p)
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

    private RunStatus tickDrainInterior(ClientPlayerEntity player, ClientWorld world) {
        statusText = "waiting for portal interior to drain";
        // Walk calmly to dry shore in front of the open a2 portal lane while water finishes draining
        BlockPos stand = !moldCast && !frameRequested
                && new ShoreWaterfall(site).canStand(player.getBlockPos(), world::getBlockState)
            ? player.getBlockPos() : workStand(site.a2(), 2);
        if (!player.getBlockPos().equals(stand)) {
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
        if (!dryFooting(player, world) || bucketCooldownTicks > 0) return RunStatus.RUNNING;
        int flintSlot = ensureItemInHotbar(player, Items.FLINT_AND_STEEL);
        if (flintSlot < 0) {
            if (gui.isBusy()) return RunStatus.RUNNING;
            return fail("missing flint and steel: " + statusText);
        }

        // Stand directly on open dry shore in front of the drain gutter a2.offset(shore, 2).up() (or inside dry gutter a2.offset(shore))
        BlockPos stand = workStand(site.a2(), 2);
        BucketPlaceAim aim = findExplicitFaceAim(player, world, site.a2().down(), Direction.UP);
        if (aim == null) aim = findExplicitFaceAim(player, world, site.a1().down(), Direction.UP);
        if (aim == null) aim = findExplicitFaceAim(player, world, site.a3(), site.backAlong());
        if (aim == null) {
            navigateDryAroundPool(player, world, stand);
            return RunStatus.RUNNING;
        }
        motor.requestSneak();
        if (motor.placeBlockAgainst(aim.support(), aim.face(), aim.point(), flintSlot)) {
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
        if (launchDist > 0.72 && Math.hypot(player.getX() - safeTop.x, player.getZ() - safeTop.z) > 1.25) {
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

    private void navigateDryAroundPool(ClientPlayerEntity player, ClientWorld world, BlockPos dest) {
        if (!dest.equals(activeRouteDest)) {
            route.clear();
            activeRouteDest = dest.toImmutable();
        } else if (!route.hasPlan() && stageTicks % 8 != 0 && !player.getBlockPos().equals(dest)) {
            motor.lookAtPoint(Vec3d.ofCenter(dest), Motor.LookMode.SCAN);
            return;
        }
        // A missing route is not permission to walk straight off a ledge toward a waypoint.
        if (!route.hasPlan()) {
            Pathfinder.Options opts = new Pathfinder.Options(false, false, false, false, false, true, 1, 0);
            Pathfinder.Plan plan = pathfinder.search(perception, player, player.getBlockPos(), Pathfinder.Goal.near(dest, 0.75), opts);
            if (!plan.isEmpty()) {
                route.setPlan(plan);
            } else {
                if (player.getBlockPos().equals(dest)) motor.moveToward(shoreBiasedPoint(dest), false, false, true, false);
                else motor.lookAtPoint(Vec3d.ofCenter(dest), Motor.LookMode.SCAN);
                return;
            }
        }
        RouteExecutor.Status st = route.tick(currentTick, false);
        if (st == RouteExecutor.Status.COMPLETE || st == RouteExecutor.Status.STUCK || st == RouteExecutor.Status.INVALIDATED) {
            route.clear();
            activeRouteDest = null;
        }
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
        motor.requestSneak();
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
                    case POUR_LAVA -> pendingPour = p;
                    case TAKE_WATER -> {
                        activeWaterPos = null;
                        reclaimedWater = p;
                    }
                    case TAKE_LAVA -> {
                        skippedLavaCells.add(p);
                        returning = true;
                        approach = null;
                        route.clear();
                    }
                }
            }
        }
        exchange = null;
        unresolved = null;
        castSurvey = frameSurvey = null;
        return RunStatus.RUNNING;
    }

    private boolean tryUseBucket(ClientPlayerEntity player, ClientWorld world, BlockPos target,
                                 Use use, BlockHitResult hit) {
        motor.requestSneak();
        if (client.interactionManager == null || exchange != null || bucketCooldownTicks > 0
                || !player.getMainHandStack().isOf(use.held()) || !player.isSneaking()
                || !dryFooting(player, world) || player.isUsingItem()) return false;
        var sample = new PortalExchange.Aim(currentTick, player.getInventory().selectedSlot,
            use, hit.getBlockPos(), hit.getSide(), player.getEyePos());
        boolean stable = sample.follows(previousAim);
        previousAim = sample;
        if (!stable) return false;
        if (use == Use.TAKE_LAVA) {
            boolean local = stage == Stage.CAST_WATERFALL
                ? new ShoreWaterfall(site).canStand(player.getBlockPos(), world::getBlockState)
                : currentSupply().returnPaths().containsKey(player.getBlockPos());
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
        motor.requestSneak();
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

    /** Probes multiple points across a water/lava source surface so a shore lip never blocks bucket scooping. */
    private Vec3d findLiquidAimPoint(ClientPlayerEntity player, ClientWorld world, BlockPos sourcePos, boolean water) {
        if (water ? !isStillWater(world, sourcePos) : !isStillLava(world, sourcePos)) return null;
        Vec3d eye = player.getEyePos();
        double[] ys = water ? new double[] { 0.88, 0.72, 0.55, 0.35 } : new double[] { 0.86, 0.70, 0.52 };
        double[][] xzs = { { 0.5, 0.5 }, { 0.32, 0.5 }, { 0.68, 0.5 }, { 0.5, 0.32 }, { 0.5, 0.68 } };
        for (double dy : ys) {
            for (double[] xz : xzs) {
                Vec3d candidate = new Vec3d(sourcePos.getX() + xz[0], sourcePos.getY() + dy, sourcePos.getZ() + xz[1]);
                if (eye.squaredDistanceTo(candidate) > 4.35 * 4.35) continue;
                BlockHitResult hit = world.raycast(new RaycastContext(
                    eye, candidate, RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.SOURCE_ONLY, player));
                if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(sourcePos)) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private boolean tryScoopLiquid(ClientPlayerEntity player, ClientWorld world, BlockPos sourcePos, boolean water) {
        int emptySlot = motor.findHotbarItem(Items.BUCKET);
        if (emptySlot < 0) return false;
        player.getInventory().selectedSlot = emptySlot;
        Vec3d aim = findLiquidAimPoint(player, world, sourcePos, water);
        if (aim == null) {
            aim = new Vec3d(sourcePos.getX() + 0.5, sourcePos.getY() + 0.86, sourcePos.getZ() + 0.5);
        }
        motor.lookAtPoint(aim, Motor.LookMode.FINE);
        if (bucketCooldownTicks > 0) return false;
        BlockHitResult hit = raycastPlayerLook(player, world, 4.45, RaycastContext.FluidHandling.SOURCE_ONLY);
        boolean onTarget = hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(sourcePos)
            && (water ? isStillWater(world, sourcePos) : isStillLava(world, sourcePos))
            && motor.currentAimErrorDeg() < 2.2;
        motor.requestSneak();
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

    private boolean isJumpingOntoStep(ClientPlayerEntity player) {
        if (site == null) return false;
        boolean needStep = stage == Stage.PLACE_S8 || stage == Stage.PLACE_S9
            || stage == Stage.WATER_LINTEL1 || stage == Stage.WATER_LINTEL2
            || stage == Stage.RECLAIM_LINTEL1 || stage == Stage.RECLAIM_LINTEL2;
        return (needStep || stage == Stage.PLACE_FRAME || stage == Stage.WATERFALL_SUPPORTS
            || stage == Stage.CROSS_THRESHOLD) && player.getBlockY() <= site.s7().getY();
    }

    private static boolean isDirectlyAdjacentToLava(ClientWorld world, BlockPos feet) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                if (world.getBlockState(feet.add(dx, -1, dz)).getFluidState().isIn(FluidTags.LAVA)
                        || world.getBlockState(feet.add(dx, 0, dz)).getFluidState().isIn(FluidTags.LAVA)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isStillWater(ClientWorld world, BlockPos pos) {
        var fs = world.getBlockState(pos).getFluidState();
        return fs.isIn(FluidTags.WATER) && fs.isStill();
    }

    private static boolean isStillLava(ClientWorld world, BlockPos pos) {
        var fs = world.getBlockState(pos).getFluidState();
        return fs.isIn(FluidTags.LAVA) && fs.isStill();
    }

    private int ensureItemInHotbar(ClientPlayerEntity player, Item item) {
        int slot = motor.findHotbarItem(item);
        if (slot >= 0) return slot;
        if (GuiHands.countItem(player, item) > 0 && !gui.isBusy()) {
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
