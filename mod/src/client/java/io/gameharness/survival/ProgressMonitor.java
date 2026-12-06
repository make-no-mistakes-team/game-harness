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
        int x,
        int y,
        int z,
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

    private static final int MAX_SAMPLES = 90;
    private static final int AVOID_ZONE_TTL_TICKS = 6000; // 5 minutes

    private final Deque<Sample> samples = new ArrayDeque<>(MAX_SAMPLES);
    private final List<AvoidZone> avoidZones = new ArrayList<>();
    private final Deque<Integer> routeStuckTicks = new ArrayDeque<>();
    private final Deque<Integer> tier1EscapeTicks = new ArrayDeque<>();

    private int lastSampleTick = -100;
    private BlockPos progressAnchor;
    private int lastMeaningfulInvHash = Integer.MIN_VALUE;
    private int lastPortalFrameBlocks = -1;
    private int lastProgressTick;
    private int lastLocalEscapeTick = -1000;
    private int lastAlertSequence;
    private StallSnapshot latest = new StallSnapshot(false, false, 0, 0, 0, false, "none", BlockPos.ORIGIN, 0);

    void resetForLife() {
        samples.clear();
        avoidZones.clear();
        routeStuckTicks.clear();
        tier1EscapeTicks.clear();
        lastSampleTick = -100;
        progressAnchor = null;
        lastMeaningfulInvHash = Integer.MIN_VALUE;
        lastPortalFrameBlocks = -1;
        lastProgressTick = 0;
        lastLocalEscapeTick = -1000;
        latest = new StallSnapshot(false, false, 0, 0, 0, false, "none", BlockPos.ORIGIN, 0);
    }

    void recordRouteStuck(int currentTick) {
        routeStuckTicks.addLast(currentTick);
        pruneOld(routeStuckTicks, currentTick - 600);
    }

    void recordLocalEscapeHandled(BlockPos pos, String reason, int currentTick) {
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

    void acknowledgePlanApplied(int currentTick) {
        // Give a newly applied LLM plan a clean 15s grace window before re-alerting
        lastProgressTick = Math.max(lastProgressTick, currentTick - 100);
    }

    StallSnapshot latest() {
        return latest;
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
        if (currentTick - lastSampleTick < 20) return;
        lastSampleTick = currentTick;

        // Prune expired avoidance zones & rolling counters
        avoidZones.removeIf(z -> currentTick >= z.expiresTick());
        pruneOld(routeStuckTicks, currentTick - 600);
        pruneOld(tier1EscapeTicks, currentTick - 2400);

        BlockPos feet = player.getBlockPos();
        String taskKind = tasks != null && tasks.activeTask() != null
            ? tasks.activeTask().kind().name().toLowerCase() : "idle";
        boolean includeBulkMining = taskKind.equals("mine_stone") || taskKind.equals("gather_block")
            || taskKind.equals("gather_flint") || taskKind.equals("dig_down");
        int invHash = computeMeaningfulInventoryHash(player, includeBulkMining);
        String status = reflexes != null && reflexes.activeStatus() != null
            ? reflexes.activeStatus()
            : (tasks != null ? tasks.statusText() : "");
        boolean furnaceActive = tasks != null && tasks.activeSmeltFurnacePos() != null;
        boolean legitimateWait = furnaceActive || isLegitimateWaitStatus(status, reflexes);

        int portalFrames = portal != null ? portal.frameBlocks() : 0;

        if (progressAnchor == null) {
            progressAnchor = feet.toImmutable();
            lastMeaningfulInvHash = invHash;
            lastPortalFrameBlocks = portalFrames;
            lastProgressTick = currentTick;
        }

        // Check genuine progress signals
        boolean movedAway = Math.hypot(feet.getX() - progressAnchor.getX(), feet.getZ() - progressAnchor.getZ()) >= 6.0
            || Math.abs(feet.getY() - progressAnchor.getY()) >= 3;
        boolean meaningfulInvChanged = invHash != lastMeaningfulInvHash;
        boolean portalAdvanced = portalFrames > lastPortalFrameBlocks;

        if (legitimateWait || meaningfulInvChanged || portalAdvanced) {
            lastProgressTick = currentTick;
            progressAnchor = feet.toImmutable();
            lastMeaningfulInvHash = invHash;
            lastPortalFrameBlocks = portalFrames;
        } else if (movedAway) {
            // Displacement resets stationary stall timer (loop detection separately catches circling!)
            lastProgressTick = currentTick;
            progressAnchor = feet.toImmutable();
        }

        samples.addLast(new Sample(currentTick, feet.getX(), feet.getY(), feet.getZ(),
            invHash, taskKind, status, legitimateWait));
        while (samples.size() > MAX_SAMPLES) samples.removeFirst();

        // Analyze rolling 45s window for spatial loops (e.g. square-detour loop under aquifer or surface circling!)
        LoopMetrics loop = analyzeLoop(samples, 45);
        int noProgressSec = Math.max(0, (currentTick - lastProgressTick) / 20);
        boolean stuckRouteBurst = routeStuckTicks.size() >= 5;
        boolean loopStall = loop.loopDetected() && !legitimateWait;

        int effectiveStallSec = loopStall ? Math.max(noProgressSec, loop.windowSec()) : noProgressSec;
        boolean localEscapeDue = !legitimateWait
            && (currentTick - lastLocalEscapeTick >= 500)
            && (noProgressSec >= 20 || loopStall || stuckRouteBurst);
        boolean llmAlertActive = !legitimateWait
            && (noProgressSec >= 35 || (loopStall && loop.windowSec() >= 40) || tier1EscapeTicks.size() >= 2);

        String diagnosis = (localEscapeDue || llmAlertActive)
            ? diagnoseBlocker(player, world, perception, status, taskKind, loopStall, stuckRouteBurst)
            : "none";

        boolean wasActive = latest.active();
        latest = new StallSnapshot(
            llmAlertActive,
            localEscapeDue,
            effectiveStallSec,
            loop.bboxSpan(),
            loop.ySpan(),
            loopStall,
            diagnosis,
            feet.toImmutable(),
            tier1EscapeTicks.size()
        );
        if (llmAlertActive && !wasActive) {
            lastAlertSequence++;
        }
    }

    record LoopMetrics(boolean loopDetected, int windowSec, int bboxSpan, int ySpan, double revisitRatio) {}

    static LoopMetrics analyzeLoop(Deque<Sample> history, int windowSeconds) {
        if (history == null || history.size() < windowSeconds) {
            return new LoopMetrics(false, 0, 0, 0, 0.0);
        }
        List<Sample> recent = new ArrayList<>(windowSeconds);
        Iterator<Sample> it = history.descendingIterator();
        while (it.hasNext() && recent.size() < windowSeconds) {
            recent.add(it.next());
        }
        int minX = Integer.MAX_VALUE, maxX = Integer.MIN_VALUE;
        int minY = Integer.MAX_VALUE, maxY = Integer.MIN_VALUE;
        int minZ = Integer.MAX_VALUE, maxZ = Integer.MIN_VALUE;
        Set<Long> coarseCells = new HashSet<>();
        int distinctInvHashes = 0;
        int prevInv = Integer.MIN_VALUE;
        int waitCount = 0;
        for (Sample s : recent) {
            if (s.legitimateWait()) waitCount++;
            minX = Math.min(minX, s.x());
            maxX = Math.max(maxX, s.x());
            minY = Math.min(minY, s.y());
            maxY = Math.max(maxY, s.y());
            minZ = Math.min(minZ, s.z());
            maxZ = Math.max(maxZ, s.z());
            long cell = (((long) (s.x() >> 2)) << 40) ^ (((long) (s.y() >> 2)) << 20) ^ (s.z() >> 2);
            coarseCells.add(cell);
            if (prevInv != Integer.MIN_VALUE && s.meaningfulInvHash() != prevInv) {
                distinctInvHashes++;
            }
            prevInv = s.meaningfulInvHash();
        }
        int bboxSpan = Math.max(maxX - minX, maxZ - minZ);
        int ySpan = maxY - minY;
        double revisitRatio = 1.0 - (coarseCells.size() / (double) recent.size());
        // If spent >= 45s inside a tight <=16x16x6 box with no meaningful inventory progress and not legitimately waiting
        boolean loop = waitCount < 10
            && bboxSpan <= 16
            && ySpan <= 6
            && distinctInvHashes == 0
            && revisitRatio >= 0.65;
        return new LoopMetrics(loop, recent.size(), bboxSpan, ySpan, revisitRatio);
    }

    private static boolean isLegitimateWaitStatus(String status, SurvivalReflexes reflexes) {
        if (status != null) {
            String lo = status.toLowerCase();
            if (lo.startsWith("waiting for furnace") || lo.contains("while smelting")
                    || lo.contains("healing inside sealed shelter")
                    || lo.contains("eating inside sealed shelter")) {
                return true;
            }
        }
        return reflexes != null && reflexes.shelterSealed();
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
            h = 31 * h + Item.getRawId(item);
            h = 31 * h + st.getCount();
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
        ClientPlayerEntity player,
        ClientWorld world,
        Perception perception,
        String status,
        String taskKind,
        boolean loopStall,
        boolean stuckRouteBurst
    ) {
        BlockPos feet = player.getBlockPos();
        // Check for overhead water/lava ceiling while underground
        if (feet.getY() < 60 && perception != null) {
            for (int dy = 2; dy <= 4; dy++) {
                BlockPos above = feet.up(dy);
                if (perception.isNearKnownFluidAboveOrSide(above.getX(), above.getY(), above.getZ())
                        || !world.getBlockState(above).getFluidState().isEmpty()) {
                    return "overhead_fluid_ceiling";
                }
            }
        }
        // Check for confined 2-high pit without non-falling scaffolds
        int blockedSides = 0;
        for (Direction d : new Direction[]{Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST}) {
            BlockState s0 = world.getBlockState(feet.offset(d));
            BlockState s1 = world.getBlockState(feet.up().offset(d));
            if (!Perception.isPassable(s0) && !Perception.isPassable(s1)) {
                blockedSides++;
            }
        }
        if (blockedSides == 4 && Motor.countShelterBlocks(player) == 0) {
            return "confined_pit_no_scaffolds";
        }
        if (status != null && status.toLowerCase().contains("lava")) {
            return "lava_rim_no_site";
        }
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
        if (latest.active()) {
            JsonArray trail = new JsonArray();
            List<Sample> list = new ArrayList<>(samples);
            int step = Math.max(1, list.size() / 6);
            for (int i = Math.max(0, list.size() - step * 6); i < list.size(); i += step) {
                Sample s = list.get(i);
                trail.add(s.x() + "," + s.y() + "," + s.z());
            }
            o.add("recentTrail", trail);
        }
        return o;
    }
}
