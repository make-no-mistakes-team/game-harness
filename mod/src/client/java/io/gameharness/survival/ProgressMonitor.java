package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import net.minecraft.block.BlockState;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/**
 * Subsystem-agnostic real-time stall, oscillation, and loop detector.
 * Tracks a rolling 90-second trajectory and meaningful progress signature,
 * diagnoses the local physical blocker from honest observations, maintains
 * temporary avoidance zones for Tier-1 local recovery, and raises structured
 * Tier-2 stall alerts to wake the async LLM commander.
 */
final class ProgressMonitor {
    record Sample(
        int tick,
        BlockPos feet,
        int meaningfulInvHash,
        String taskKind,
        String status,
        boolean legitimateWait
    ) {}

    record AvoidZone(BlockPos center, int radius, int expiresTick, String reason) {
        boolean contains(BlockPos pos, int currentTick) {
            if (currentTick >= expiresTick) return false;
            int dx = pos.getX() - center.getX();
            int dy = pos.getY() - center.getY();
            int dz = pos.getZ() - center.getZ();
            return dx * dx + dz * dz <= radius * radius && Math.abs(dy) <= radius;
        }
    }

    record StallSnapshot(
        boolean active,
        boolean localEscapeDue,
        int durationSec,
        int bboxSpan,
        int ySpan,
        boolean loopDetected,
        String diagnosis,
        BlockPos stuckPos,
        int tier1EscapesRecent
    ) {}

    record MacroSample(
        int tick,
        int x,
        int y,
        int z,
        String dimension,
        int meaningfulInvHash,
        String taskKind
    ) {}

    record MacroLoopSnapshot(
        boolean active,
        int seq,
        int minutesWithoutProgress,
        int regionSpanBlocks,
        int ySpanBlocks,
        String repeatedFailedKind,
        int repeatedFailedCount,
        String diagnosis
    ) {}

    private static final int MAX_SAMPLES = 90;
    private static final int MAX_MACRO_SAMPLES = 36; // 6 minutes @ 10s cadence
    private static final int AVOID_ZONE_TTL_TICKS = 6000; // 5 minutes

    private final Deque<Sample> samples = new ArrayDeque<>(MAX_SAMPLES);
    private final Deque<MacroSample> macroSamples = new ArrayDeque<>(MAX_MACRO_SAMPLES);
    private final List<AvoidZone> avoidZones = new ArrayList<>();
    private final Deque<Integer> routeStuckTicks = new ArrayDeque<>();
    private final Deque<Integer> tier1EscapeTicks = new ArrayDeque<>();

    private SearchPassage passage = new SearchPassage();
    private RouteRecovery recovery = new RouteRecovery();
    private RouteRecovery.Descent depth = new RouteRecovery.Descent();
    private int currentTick;
    private int recoveryInventory = Integer.MIN_VALUE;
    private boolean cutSinceSample;
    private int lastSampleTick = -100;
    private int lastMacroSampleTick = -400;
    private BlockPos progressAnchor;
    private int lowestTread, highestTread;
    private TaskRunner.Task foreground;
    private TaskRunner.TaskKind lastKind;
    private float bestCrack;
    private boolean workSinceSample, courseWarning;
    private BlockPos warnedAt;
    private int lastMeaningfulInvHash = Integer.MIN_VALUE;
    private int lastPortalFrameBlocks = -1;
    private int lastProgressTick;
    private int lastLocalEscapeTick = -1000;
    private int lastAlertSequence;
    private int lastMacroAlertSequence;
    private static final StallSnapshot QUIET = new StallSnapshot(false, false, 0, 0, 0, false, "none", BlockPos.ORIGIN, 0);
    private StallSnapshot latest = QUIET;
    private BlockPos breathAnchor;
    private int breathSince;
    private StallSnapshot trapped = QUIET;
    private StallSnapshot shore = QUIET;
    private int shoreTick = -100;
    private MacroLoopSnapshot latestMacro = new MacroLoopSnapshot(false, 0, 0, 0, 0, "", 0, "none");

    void resetForLife() {
        passage = new SearchPassage();
        recovery = new RouteRecovery();
        depth = new RouteRecovery.Descent();
        recoveryInventory = Integer.MIN_VALUE;
        cutSinceSample = false;
        samples.clear();
        macroSamples.clear();
        avoidZones.clear();
        routeStuckTicks.clear();
        tier1EscapeTicks.clear();
        lastSampleTick = -100;
        lastMacroSampleTick = -400;
        progressAnchor = null;
        foreground = null;
        lastKind = null;
        bestCrack = 0;
        workSinceSample = courseWarning = false;
        warnedAt = null;
        lastMeaningfulInvHash = Integer.MIN_VALUE;
        lastPortalFrameBlocks = -1;
        lastProgressTick = 0;
        lastLocalEscapeTick = -1000;
        latest = QUIET;
        breathAnchor = null;
        trapped = shore = QUIET;
        shoreTick = -100;
        latestMacro = new MacroLoopSnapshot(false, lastMacroAlertSequence, 0, 0, 0, "", 0, "none");
    }

    RouteRecovery.Descent observeDepth(BlockPos feet, int threshold, boolean grounded, int tick) {
        currentTick = tick;
        boolean alert = depth.alert(), refused = depth.refused();
        depth.observe(feet, threshold, grounded, tick);
        if (!alert && depth.alert() || !refused && depth.refused()) lastAlertSequence++;
        return depth;
    }

    boolean permitsStair(BlockPos feet, int threshold, int tick) {
        return depth.permitsStart(feet, threshold, tick);
    }

    void descentBlocked(boolean noRoute) {
        boolean alert = depth.alert(), refused = depth.refused();
        depth.failed(noRoute);
        if (!alert && depth.alert() || !refused && depth.refused()) lastAlertSequence++;
    }

    void recordFailedApproach(BlockPos feet, TaskRunner.TaskKind kind, int tick) {
        int revision = recovery.revision();
        recovery.failure(feet, kind, tick);
        if (revision != recovery.revision()) lastAlertSequence++;
    }

    void observeApproach(BlockPos feet, boolean travelling, int tick) {
        int revision = recovery.revision();
        passage.travel(travelling, tick);
        recovery.travel(feet, travelling, foreground, tick);
        if (revision != recovery.revision()) lastAlertSequence++;
    }

    void escapeRefused(String reason) {
        int revision = recovery.revision();
        recovery.refused(reason);
        if (revision != recovery.revision()) lastAlertSequence++;
    }

    boolean needsEscape() {
        return !trapped.active() && !depth.recent(currentTick) && recovery.localRetry();
    }

    boolean visitedDuringStall(BlockPos tread) {
        return recovery.visited(tread);
    }

    boolean unresolvedEscape() {
        return recovery.active();
    }

    void recordRouteStuck(int currentTick) {
        routeStuckTicks.addLast(currentTick);
        pruneOld(routeStuckTicks, currentTick - 600);
    }

    // The waypoint controller sees grounded landings between one-second
    // samples, including loops that repeatedly place and remove a scaffold.
    void recordWaypointLoop(List<BlockPos> treads, BlockPos feet, int elapsed) {
        int minX = feet.getX(), maxX = minX, minY = feet.getY(), maxY = minY, minZ = feet.getZ(), maxZ = minZ;
        for (BlockPos p : treads) {
            minX = Math.min(minX, p.getX());
            maxX = Math.max(maxX, p.getX());
            minY = Math.min(minY, p.getY());
            maxY = Math.max(maxY, p.getY());
            minZ = Math.min(minZ, p.getZ());
            maxZ = Math.max(maxZ, p.getZ());
        }
        if (!latest.active()) lastAlertSequence++;
        latest = new StallSnapshot(true, false, elapsed / 20, Math.max(maxX - minX, maxZ - minZ),
            maxY - minY, true, "repeated_waypoint_approach", feet, tier1EscapeTicks.size());
    }

    void recordLocalEscapeHandled(BlockPos pos, String reason, int currentTick) {
        recovery.attempt();
        lastLocalEscapeTick = currentTick;
        tier1EscapeTicks.addLast(currentTick);
        pruneOld(tier1EscapeTicks, currentTick - 2400);
        if (pos != null) {
            avoidZones.add(new AvoidZone(pos.toImmutable(), 7, currentTick + AVOID_ZONE_TTL_TICKS, reason));
            while (avoidZones.size() > 12) avoidZones.remove(0);
        }
        // Immediately consume localEscapeDue so TaskRunner does not fire it 20 times before the next 1s sample!
        latest = new StallSnapshot(
            latest.active(), false, latest.durationSec(), latest.bboxSpan(), latest.ySpan(),
            latest.loopDetected(), latest.diagnosis(), latest.stuckPos(), tier1EscapeTicks.size()
        );
    }

    boolean isInAvoidZone(BlockPos pos, int currentTick) {
        if (pos == null) return false;
        for (AvoidZone z : avoidZones) {
            if (z.contains(pos, currentTick)) return true;
        }
        return false;
    }

    /** A new waypoint, heading or plan is not physical progress. Count only uninterrupted
     * foreground travel, never time spent in a screen, in combat or on a long cut. */
    static final class TravelWatch {
        enum Response { NONE, REPLAN, ABANDON }
        private double x, y, z;
        private int stationary;
        private record Crossing(BlockPos from, BlockPos to) {}
        private final ArrayDeque<Crossing> recent = new ArrayDeque<>();

        void reset() {
            stationary = 0;
            recent.clear();
        }

        Response observe(boolean travelling, double px, double py, double pz) {
            return observe(travelling, px, py, pz, true);
        }

        Response observe(boolean travelling, double px, double py, double pz, boolean supported) {
            if (!travelling) {
                reset();
                return Response.NONE;
            }
            double dx = px - x, dy = py - y, dz = pz - z;
            // Count a return trip once in its own direction. Bouncing
            // over the same pair of steps cannot renew the clock.
            if (stationary == 0 || supported && dx * dx + dy * dy + dz * dz >= 0.64) {
                var leg = new Crossing(BlockPos.ofFloored(x, y, z), BlockPos.ofFloored(px, py, pz));
                x = px;
                y = py;
                z = pz;
                if (stationary == 0 || !leg.from().equals(leg.to()) && !recent.contains(leg)) {
                    if (stationary != 0) {
                        if (recent.size() == 24) recent.removeFirst();
                        recent.addLast(leg);
                    }
                    stationary = 1;
                    return Response.NONE;
                }
            }
            if (!supported && (stationary == 59 || stationary == 119)) return Response.NONE;
            if (++stationary == 60) return Response.REPLAN;
            if (stationary >= 120) {
                reset();
                return Response.ABANDON;
            }
            return Response.NONE;
        }
    }

    /** Called after foreground execution, before the next strategist publication. */
    void observeWork(TaskRunner.Task task, boolean occupied, float crack, int lastCutTick, int tick) {
        if (task != foreground) {
            // Withdraw the previous order's decision, not its physical trajectory.
            if (task != null && task.kind() != lastKind) {
                lastKind = task.kind();
                lastProgressTick = tick;
                routeStuckTicks.clear();
                warnedAt = null;
            }
            foreground = task;
            latest = QUIET;
        }
        // A held mouse button or repeatedly restarting the same cut is not work.
        boolean cut = lastCutTick == tick;
        passage.work(task, occupied, cut, tick);
        cutSinceSample |= cut;
        if (cut || occupied || crack > bestCrack) {
            recovery.pause();
            workSinceSample = true;
            latest = QUIET;
            if (latestMacro.active()) clearMacro();
        }
        bestCrack = cut ? 0 : Math.max(bestCrack, crack);
    }

    boolean localEscapeDue(TaskRunner.Task task) {
        return task != null && task == foreground && !trapped.active() && !depth.recent(currentTick)
            && (recovery.active() ? recovery.localRetry() : latest.localEscapeDue());
    }

    private void clearMacro() {
        macroSamples.clear();
        if (!latestMacro.active() && latestMacro.minutesWithoutProgress() == 0
                && latestMacro.repeatedFailedCount() == 0) return;
        latestMacro = new MacroLoopSnapshot(false, lastMacroAlertSequence, 0, 0, 0, "", 0, "none");
    }

    /** Shore steering precedes foreground dispatch. Its clock belongs to the
     * crossing, including when a recipe or a pickup is waiting for dry land. */
    void observeShore(ShoreExit exit, BlockPos feet, int tick) {
        currentTick = shoreTick = tick;
        int elapsed = exit.stalledTicks();
        if (elapsed == 0) {
            shore = QUIET;
            return;
        }
        String diagnosis = elapsed >= 180 ? "shore_exit_unconfirmed" : "shore_exit_stalled";
        if (!diagnosis.equals(shore.diagnosis())) lastAlertSequence++;
        shore = new StallSnapshot(true, false, elapsed / 20, 0, 0, false, diagnosis,
            feet.toImmutable(), tier1EscapeTicks.size());
    }

    StallSnapshot latest() {
        if (trapped.active()) return trapped;
        if (shore.active() && currentTick - shoreTick <= 1) return shore;
        if (depth.recent(currentTick) && depth.alert()) {
            return new StallSnapshot(true, false, depth.elapsed() / 20, latest.bboxSpan(), latest.ySpan(),
                false, depth.refused() ? "no_safe_lower_route" : "descent_stalled", depth.tip(), tier1EscapeTicks.size());
        }
        if (!recovery.active()) {
            if (passage.active() && !latest.active() && !latest.localEscapeDue())
                return passage.snapshot(tier1EscapeTicks.size());
            return latest;
        }
        return new StallSnapshot(true, recovery.localRetry(), recovery.duration(), latest.bboxSpan(),
            latest.ySpan(), latest.loopDetected(), recovery.diagnosis(), recovery.anchor(), tier1EscapeTicks.size());
    }

    // Safety reflexes suspend normal travel accounting. A failed search for air
    // needs a separate clock: neither head bobbing nor taking damage is progress.
    void observeBreath(BlockPos feet, boolean submerged, int air, int tick) {
        if (!submerged || air >= 240) {
            breathAnchor = null;
            trapped = QUIET;
        } else if (breathAnchor == null || breathAnchor.getSquaredDistance(feet) >= 4) {
            breathAnchor = feet.toImmutable();
            breathSince = tick;
            trapped = QUIET;
        } else if (tick - breathSince >= 40) {
            if (!trapped.active()) lastAlertSequence++;
            trapped = new StallSnapshot(true, false, (tick - breathSince) / 20, 0,
                Math.abs(feet.getY() - breathAnchor.getY()), false, "trapped_underwater", feet, tier1EscapeTicks.size());
        }
    }

    int alertSequence() {
        return lastAlertSequence;
    }

    void tick(
        ClientPlayerEntity player,
        ClientWorld world,
        Perception perception,
        TaskRunner tasks,
        SurvivalReflexes reflexes,
        PortalCaster portal,
        int currentTick
    ) {
        if (player == null || world == null) return;
        this.currentTick = currentTick;
        if (currentTick - lastSampleTick < 20) return;
        lastSampleTick = currentTick;

        // Prune expired avoidance zones & rolling counters
        avoidZones.removeIf(z -> currentTick >= z.expiresTick());
        pruneOld(routeStuckTicks, currentTick - 600);
        pruneOld(tier1EscapeTicks, currentTick - 2400);

        BlockPos feet = player.getBlockPos();
        observeBreath(feet, player.isSubmergedInWater(), player.getAir(), currentTick);
        String taskKind = tasks != null && tasks.activeTask() != null
            ? tasks.activeTask().kind().name().toLowerCase() : "idle";
        boolean includeBulkMining = taskKind.equals("mine_stone") || taskKind.equals("gather_block")
            || taskKind.equals("gather_flint") || taskKind.equals("dig_down");
        int invHash = computeMeaningfulInventoryHash(player, includeBulkMining);
        String status = reflexes != null && reflexes.activeStatus() != null
            ? reflexes.activeStatus()
            : (tasks != null ? tasks.statusText() : "");
        boolean legitimateWait = (tasks != null && tasks.confirmedSmeltWait(currentTick - 1))
            || reflexes != null && reflexes.shelterSealed();

        int portalFrames = portal != null ? portal.frameBlocks() : 0;

        if (portal != null && portal.isActive() || reflexes != null && reflexes.activeStatus() != null
                || player.hasVehicle() || player.isTouchingWater()) {
            passage.clear();
        } else if (tasks != null && passage.searching()) {
            passage.outcomes(item -> GuiHands.countItem(player, item), tasks.executionReceipts());
        }
        boolean surfaceWarning = tasks != null && tasks.circlingOnSurface(currentTick)
            && switch (taskKind) {
                case "explore", "navigate", "gather_wood", "gather_food", "fill_water", "use_item" -> true;
                default -> false;
            };
        boolean paused = workSinceSample || legitimateWait;
        observeSample(new Sample(currentTick, feet.toImmutable(), invHash, taskKind, status, legitimateWait),
            player.isOnGround(), portalFrames, surfaceWarning, player, perception);
        if (paused) return;
        if (currentTick - lastMacroSampleTick >= 200) {
            lastMacroSampleTick = currentTick;
            String dim = world.getRegistryKey().getValue().toString();
            int macroInvHash = includeBulkMining ? computeMeaningfulInventoryHash(player, false) : invHash;
            macroSamples.addLast(new MacroSample(currentTick, feet.getX(), feet.getY(), feet.getZ(), dim, macroInvHash, taskKind));
            while (macroSamples.size() > MAX_MACRO_SAMPLES) macroSamples.removeFirst();

            List<TaskRunner.TaskReceipt> receipts = tasks != null ? tasks.executionReceipts() : List.of();
            boolean wasMacroActive = latestMacro.active();
            MacroLoopSnapshot evaluated = analyzeMacroLoop(macroSamples, receipts, currentTick, lastMacroAlertSequence);
            if (evaluated.active() && !wasMacroActive) {
                lastMacroAlertSequence++;
                evaluated = new MacroLoopSnapshot(
                    evaluated.active(), lastMacroAlertSequence, evaluated.minutesWithoutProgress(),
                    evaluated.regionSpanBlocks(), evaluated.ySpanBlocks(),
                    evaluated.repeatedFailedKind(), evaluated.repeatedFailedCount(), evaluated.diagnosis()
                );
            }
            latestMacro = evaluated;
        }
    }

    void observeSample(Sample s, boolean onGround, int portalFrames, boolean surfaceWarning,
                       ClientPlayerEntity player, Perception perception) {
        BlockPos feet = s.feet();
        int tick = s.tick();
        boolean paused = workSinceSample || s.legitimateWait();
        workSinceSample = false;
        // Keep the same inventory basis across tasks (including switches into and out of bulk mining).
        int inventory = player == null ? s.meaningfulInvHash() : computeMeaningfulInventoryHash(player, true);
        boolean progress = cutSinceSample || recoveryInventory != Integer.MIN_VALUE
            && (inventory != recoveryInventory || portalFrames > lastPortalFrameBlocks);
        if (passage.sample(feet, tick, onGround, s.legitimateWait()
                || lastPortalFrameBlocks >= 0 && portalFrames != lastPortalFrameBlocks)) lastAlertSequence++;
        recovery.sample(feet, onGround, paused, progress, tick);
        cutSinceSample = false;
        recoveryInventory = inventory;
        boolean gained = progressAnchor != null && (lastMeaningfulInvHash != s.meaningfulInvHash()
            || portalFrames > lastPortalFrameBlocks);
        lastMeaningfulInvHash = s.meaningfulInvHash();
        lastPortalFrameBlocks = portalFrames;
        // A surface warning is latched for a minute. Don't re-issue it after the
        // player has already escaped, gathered supplies or stopped to work.
        if (!surfaceWarning) warnedAt = null;
        else if (!courseWarning) warnedAt = feet;
        courseWarning = surfaceWarning;
        if (progressAnchor == null || paused || gained) {
            progressAnchor = feet;
            lastProgressTick = tick;
            lowestTread = highestTread = feet.getY();
            samples.clear();
            routeStuckTicks.clear();
            if (paused || gained) {
                warnedAt = null;
                clearMacro();
            }
        }
        if (paused) {
            latest = QUIET;
            return;
        }

        // A new grounded level counts even on a one-block-wide staircase.
        // Returning to the same bank or jumping in place cannot renew this credit.
        boolean newLevel = onGround && (feet.getY() < lowestTread || feet.getY() > highestTread);
        if (newLevel) {
            lowestTread = Math.min(lowestTread, feet.getY());
            highestTread = Math.max(highestTread, feet.getY());
        }
        boolean displaced = Math.hypot(feet.getX() - progressAnchor.getX(), feet.getZ() - progressAnchor.getZ()) >= 6;
        if (newLevel || displaced) {
            if (displaced && onGround) lowestTread = highestTread = feet.getY();
            progressAnchor = feet;
            lastProgressTick = tick;
            routeStuckTicks.clear();
            if (newLevel) clearMacro();
        }
        if (warnedAt != null && (newLevel || feet.getSquaredDistance(warnedAt) >= 64)) warnedAt = null;
        samples.addLast(s);
        while (samples.size() > MAX_SAMPLES) samples.removeFirst();
        LoopMetrics loop = analyzeLoop(samples, 25);
        int idleSeconds = Math.max(0, (tick - lastProgressTick) / 20);
        boolean stuckRouteBurst = routeStuckTicks.size() >= 5;
        boolean circling = warnedAt != null || loop.loopDetected();
        boolean escape = !surfaceWarning && tick - lastLocalEscapeTick >= 500
            && (idleSeconds >= 20 || circling || stuckRouteBurst);
        // Past detours are telemetry, not evidence that the present task is stuck.
        boolean alert = circling || idleSeconds >= 35;
        String diagnosis = surfaceWarning && circling ? "repeated_surface_approach" : (escape || alert)
            ? diagnoseBlocker(feet, player, perception, s.status(), s.taskKind(), circling, stuckRouteBurst)
            : "none";
        if (alert && !latest.active() && !recovery.active()) lastAlertSequence++;
        latest = new StallSnapshot(alert, escape, circling ? Math.max(idleSeconds, loop.windowSec()) : idleSeconds,
            loop.bboxSpan(), loop.ySpan(), circling, diagnosis, feet, tier1EscapeTicks.size());
    }

    /** Pure, unit-testable multi-minute macro loop detector. */
    static MacroLoopSnapshot analyzeMacroLoop(
        Deque<MacroSample> history,
        List<TaskRunner.TaskReceipt> receipts,
        int currentTick,
        int seq
    ) {
        // Count repeated failures of the same task kind within the last 3 minutes (3600 ticks)
        java.util.Map<String, Integer> failCounts = new java.util.HashMap<>();
        String topFailKind = "";
        int topFailCount = 0;
        if (receipts != null) {
            for (TaskRunner.TaskReceipt r : receipts) {
                if (currentTick - r.tick() > 3600) continue;
                if ("completed".equals(r.outcome())) failCounts.remove(r.kind());
                if ("failed".equals(r.outcome()) || "timeout".equals(r.outcome())
                        || "navigate".equals(r.kind()) && "blocked".equals(r.outcome())) {
                    failCounts.merge(r.kind(), 1, Integer::sum);
                }
            }
            for (var entry : failCounts.entrySet()) {
                if (entry.getValue() > topFailCount) {
                    topFailCount = entry.getValue();
                    topFailKind = entry.getKey();
                }
            }
        }

        int regionSpan = 0;
        int ySpan = 0;
        int idleMins = 0;
        boolean regionStuck = false;
        if (history != null && history.size() >= 21) { // >= 3.5 minutes of 10s samples
            List<MacroSample> list = new ArrayList<>(history);
            int window = Math.min(24, list.size()); // last 4 minutes
            int start = list.size() - window;
            int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
            int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
            int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
            Set<String> dims = new HashSet<>();
            Set<Integer> invHashes = new HashSet<>();
            for (int i = start; i < list.size(); i++) {
                MacroSample s = list.get(i);
                minX = Math.min(minX, s.x());
                maxX = Math.max(maxX, s.x());
                minY = Math.min(minY, s.y());
                maxY = Math.max(maxY, s.y());
                minZ = Math.min(minZ, s.z());
                maxZ = Math.max(maxZ, s.z());
                dims.add(s.dimension());
                invHashes.add(s.meaningfulInvHash());
            }
            regionSpan = Math.max(maxX - minX, maxZ - minZ);
            ySpan = maxY - minY;
            int spanTicks = list.get(list.size() - 1).tick() - list.get(start).tick();
            idleMins = Math.max(1, Math.round(spanTicks / 1200f));
            regionStuck = dims.size() == 1 && invHashes.size() == 1 && regionSpan <= 40 && ySpan <= 14;
        }

        boolean active = regionStuck || topFailCount >= 3;
        String diag = "none";
        if (topFailCount >= 3 && regionStuck) {
            diag = "repeated_" + topFailKind + "_failures_in_stalled_region";
        } else if (topFailCount >= 3) {
            diag = "repeated_" + topFailKind + "_failures";
        } else if (regionStuck) {
            diag = "multi_minute_region_stall";
        }
        return new MacroLoopSnapshot(active, seq, idleMins, regionSpan, ySpan, topFailKind, topFailCount, diag);
    }

    MacroLoopSnapshot latestMacro() { return latestMacro; }

    JsonObject toMacroLoopJson() {
        JsonObject o = new JsonObject();
        o.addProperty("active", latestMacro.active());
        o.addProperty("seq", latestMacro.seq());
        o.addProperty("minutesWithoutProgress", latestMacro.minutesWithoutProgress());
        o.addProperty("regionSpanBlocks", latestMacro.regionSpanBlocks());
        o.addProperty("ySpanBlocks", latestMacro.ySpanBlocks());
        if (!latestMacro.repeatedFailedKind().isEmpty()) {
            o.addProperty("repeatedFailedKind", latestMacro.repeatedFailedKind());
            o.addProperty("repeatedFailedCount", latestMacro.repeatedFailedCount());
        }
        o.addProperty("diagnosis", latestMacro.diagnosis());
        JsonArray macroTrail = new JsonArray();
        List<MacroSample> list = new ArrayList<>(macroSamples);
        int step = Math.max(1, list.size() / 8);
        for (int i = Math.max(0, list.size() - step * 8); i < list.size(); i += step) {
            MacroSample s = list.get(i);
            macroTrail.add("y=" + s.y() + "@(" + s.x() + "," + s.z() + ")[" + s.taskKind() + "]");
        }
        o.add("trajectory", macroTrail);
        return o;
    }

    record LoopMetrics(boolean loopDetected, int windowSec, int bboxSpan, int ySpan, double revisitRatio) {}

    static LoopMetrics analyzeLoop(Deque<Sample> history, int windowSeconds) {
        if (history == null || history.size() < windowSeconds) {
            return new LoopMetrics(false, 0, 0, 0, 0.0);
        }
        Iterator<Sample> it = history.descendingIterator();
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        Set<Long> coarseCells = new HashSet<>();
        Sample newest = history.getLast();
        BlockPos anchor = newest.feet();
        double path = 0;
        for (int i = 0; i < windowSeconds; i++) {
            Sample s = it.next();
            if (s.legitimateWait() || s.meaningfulInvHash() != newest.meaningfulInvHash()) {
                return new LoopMetrics(false, 0, 0, 0, 0);
            }
            BlockPos p = s.feet();
            double stepSq = p.getSquaredDistance(anchor);
            if (stepSq >= 9) {
                path += Math.sqrt(stepSq);
                anchor = p;
            }
            minX = Math.min(minX, p.getX());
            maxX = Math.max(maxX, p.getX());
            minY = Math.min(minY, p.getY());
            maxY = Math.max(maxY, p.getY());
            minZ = Math.min(minZ, p.getZ());
            maxZ = Math.max(maxZ, p.getZ());
            coarseCells.add(BlockPos.asLong(p.getX() >> 2, p.getY() >> 2, p.getZ() >> 2));
        }
        int bboxSpan = Math.max(maxX - minX, maxZ - minZ);
        int ySpan = maxY - minY;
        double revisitRatio = 1.0 - coarseCells.size() / (double) windowSeconds;
        // Require actual excursions, not just many samples in one cell. This
        // catches repeated short climbs and returns but not a slow one-way cut.
        boolean loop = bboxSpan <= 16 && ySpan <= 6 && revisitRatio >= 0.65
            && path >= 20 && path >= 3 * Math.max(bboxSpan, ySpan);
        return new LoopMetrics(loop, windowSeconds, bboxSpan, ySpan, revisitRatio);
    }

    /** Hash inventory items; exclude bulk stone/dirt unless the active task is explicitly mining stone/blocks/staircases. */
    private static int computeMeaningfulInventoryHash(ClientPlayerEntity player, boolean includeBulkMining) {
        int h = 1;
        var inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.getStack(i);
            if (st.isEmpty()) continue;
            Item item = st.getItem();
            if (!includeBulkMining && isBulkMiningByproduct(item)) continue;
            // Inventory transfers, stack splits and hotbar swaps are not acquisitions.
            int key = Item.getRawId(item) * 0x9e3779b9;
            h += (key ^ (key >>> 16)) * st.getCount();
        }
        return h;
    }

    private static boolean isBulkMiningByproduct(Item item) {
        return item == Items.COBBLESTONE || item == Items.COBBLED_DEEPSLATE
            || item == Items.DIRT || item == Items.DIORITE || item == Items.GRANITE
            || item == Items.ANDESITE || item == Items.TUFF || item == Items.GRAVEL
            || item == Items.SAND || item == Items.NETHERRACK || item == Items.SOUL_SAND
            || item == Items.SOUL_SOIL || item == Items.BASALT || item == Items.BLACKSTONE;
    }

    private static String diagnoseBlocker(
        BlockPos feet,
        ClientPlayerEntity player,
        Perception perception,
        String status,
        String taskKind,
        boolean loopStall,
        boolean stuckRouteBurst
    ) {
        // Check for overhead water/lava ceiling while underground
        if (feet.getY() < 60 && perception != null) {
            for (int dy = 2; dy <= 4; dy++) {
                BlockPos above = feet.up(dy);
                if (perception.isNearKnownFluidAboveOrSide(above.getX(), above.getY(), above.getZ())) {
                    return "overhead_fluid_ceiling";
                }
            }
        }
        // Check for confined 2-high pit without non-falling scaffolds
        int blockedSides = 0;
        for (Direction d : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
            if (perception == null) break;
            BlockState s0 = perception.getObserved(feet.offset(d));
            BlockState s1 = perception.getObserved(feet.up().offset(d));
            if (s0 != null && s1 != null && !Perception.isPassable(s0) && !Perception.isPassable(s1)) {
                blockedSides++;
            }
        }
        if (blockedSides == 4 && Motor.countShelterBlocks(player) == 0) {
            return "confined_pit_no_scaffolds";
        }
        if ("cast_portal".equals(taskKind)) return "portal_build_blocked";
        if (status != null && status.startsWith("surveying observed lava")) return "lava_rim_no_site";
        if (loopStall) {
            return "spatial_loop_trapped";
        }
        if (stuckRouteBurst) {
            return "repeated_route_failure";
        }
        return "no_progress_" + (taskKind == null || taskKind.isEmpty() ? "idle" : taskKind);
    }

    private static void pruneOld(Deque<Integer> q, int cutoffTick) {
        while (!q.isEmpty() && q.peekFirst() < cutoffTick) {
            q.removeFirst();
        }
    }

    JsonObject toAlertJson() {
        StallSnapshot latest = latest();
        JsonObject o = new JsonObject();
        o.addProperty("active", latest.active());
        o.addProperty("seq", lastAlertSequence);
        o.addProperty("durationSec", latest.durationSec());
        o.addProperty("diagnosis", latest.diagnosis());
        o.addProperty("loopDetected", latest.loopDetected());
        o.addProperty("bboxSpan", latest.bboxSpan());
        o.addProperty("ySpan", latest.ySpan());
        o.addProperty("tier1EscapesRecent", latest.tier1EscapesRecent());
        o.addProperty("avoidZones", avoidZones.size());
        if (depth.recent(currentTick)) o.add("descent", depth.json());
        if (recovery.tracked()) o.add("recovery", recovery.json());
        if (latest.active()) {
            boolean retracing = SearchPassage.DIAGNOSIS.equals(latest.diagnosis());
            if (retracing) o.add("passage", passage.json());
            JsonArray trail = new JsonArray();
            List<BlockPos> list = retracing ? passage.trail() : samples.stream().map(Sample::feet).toList();
            int step = Math.max(1, list.size() / 6);
            for (int i = Math.max(0, list.size() - step * 6); i < list.size(); i += step) {
                BlockPos feet = list.get(i);
                trail.add(feet.getX() + "," + feet.getY() + "," + feet.getZ());
            }
            o.add("recentTrail", trail);
        }
        return o;
    }
}
