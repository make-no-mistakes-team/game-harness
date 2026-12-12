package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;

/**
 * Clean asynchronous file mailbox between the Java survival player and the
 * TypeScript provider-agnostic LLM strategist. Never blocks the Minecraft tick loop.
 */
final class StrategistBridge {
    record IncomingPlan(
        String planId,
        int basisTick,
        int basisLife,
        String basisDimension,
        String goal,
        int goalRevision,
        int workRevision,
        String rationale,
        boolean replaceQueue,
        Boolean safeExcavation,
        String combatStance,
        SafeDescent.Method descentMethod,
        String waitStyle,
        boolean goalComplete,
        List<TaskRunner.Task> tasks
    ) {
        boolean matches(int life, String dimension) {
            return basisLife == life && dimension.equals(basisDimension);
        }
    }

    private final Path dir;
    private final Path stateFile;
    private final Path planFile;
    private final Path replyFile;
    private final String runId;
    private String goal;
    private int goalRevision;
    private final ScheduledExecutorService io;
    private final AtomicReference<String> pendingStateJson = new AtomicReference<>();
    private final AtomicReference<WorldChat.Reply> incomingReply = new AtomicReference<>();
    private int lastReadReply;
    private volatile int awaitedReply;
    private final AtomicReference<IncomingPlan> incomingPlan = new AtomicReference<>();

    private volatile String lastAppliedPlanId = "";
    private String lastAppliedRationale = "";
    private long lastAppliedTick = -1;
    private volatile boolean closed;

    static StrategistBridge open(Path runDir, String goal) {
        Path sub = runDir.resolve("strategist");
        if (!Files.isDirectory(sub, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return new StrategistBridge(sub, runDir.getFileName().toString(), goal);
    }

    private StrategistBridge(Path dir, String runId, String goal) {
        this.dir = dir;
        this.stateFile = dir.resolve("state.json");
        this.planFile = dir.resolve("plan.json");
        this.replyFile = dir.resolve("chat-reply.json");
        this.runId = runId;
        this.goal = goal;
        this.io = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "survival-strategist-io");
            t.setDaemon(true);
            return t;
        });
        this.io.scheduleWithFixedDelay(this::exchange, 0, 150, TimeUnit.MILLISECONDS);
    }

    void publishState(ClientPlayerEntity player, ClientWorld world, Perception perception,
                      TaskRunner runner, SurvivalReflexes reflexes, SafeDescent descent, CaveExplorer caves,
                      PortalCaster portal, DeathMemory deathMemory, ProgressMonitor progressMonitor,
                      int life, long tick, WorldChat chat) {
        if (closed || player == null || world == null) return;
        JsonObject root = new JsonObject();
        root.addProperty("v", 2);
        root.addProperty("run", runId);
        root.addProperty("life", life);
        root.addProperty("tick", tick);
        root.addProperty("goal", goal);
        root.addProperty("goalRevision", goalRevision);
        if (chat != null) {
            root.addProperty("workRevision", chat.revision());
            if (chat.active() != null) root.addProperty("playerTask", chat.active().request.label(false));
            JsonObject message = chat.modelMessage();
            awaitedReply = message == null ? 0 : message.get("id").getAsInt();
            if (message != null) root.add("playerChat", message);
        }
        root.addProperty("health", Math.round(player.getHealth() * 10.0) / 10.0);
        root.addProperty("maxHealth", player.getMaxHealth());
        root.addProperty("food", player.getHungerManager().getFoodLevel());
        root.addProperty("x", Math.round(player.getX() * 10.0) / 10.0);
        root.addProperty("y", Math.round(player.getY() * 10.0) / 10.0);
        root.addProperty("z", Math.round(player.getZ() * 10.0) / 10.0);
        root.addProperty("timeOfDay", world.getTimeOfDay() % 24000L);
        root.addProperty("dimension", world.getRegistryKey().getValue().toString());
        root.addProperty("status", reflexes.activeStatus() != null ? reflexes.activeStatus() : runner.statusText());
        root.addProperty("safeExcavation", runner.isSafeExcavationMode());
        root.addProperty("combatFlowActive", perception.isCombatFlowActive());
        root.addProperty("diagnosticOreReveal", perception.isDiagnosticRevealOres());
        BlockPos cookingPos = runner.activeSmeltFurnacePos();
        if (cookingPos != null) {
            JsonObject f = new JsonObject();
            f.addProperty("x", cookingPos.getX());
            f.addProperty("y", cookingPos.getY());
            f.addProperty("z", cookingPos.getZ());
            f.addProperty("remainingSec", runner.activeSmeltRemainingTicks((int) tick) / 20);
            root.add("activeFurnace", f);
        }

        // Inventory counts
        JsonObject inv = new JsonObject();
        var pinv = player.getInventory();
        int pickaxes = 0, pickUses = 0;
        for (int i = 0; i < pinv.size(); i++) {
            ItemStack st = pinv.getStack(i);
            if (st.isEmpty()) continue;
            if (TaskRunner.pickaxeTier(st.getItem()) > 0) {
                pickaxes++;
                pickUses += Math.max(0, st.getMaxDamage() - st.getDamage());
            }
            String id = Registries.ITEM.getId(st.getItem()).getPath();
            inv.addProperty(id, st.getCount() + (inv.has(id) ? inv.get(id).getAsInt() : 0));
        }
        root.add("inventory", inv);
        root.add("armor", ArmorKit.describe(player));
        root.add("camp", runner.campState((int) tick));
        var survey = runner.surfaceSurvey();
        JsonObject surface = new JsonObject();
        surface.addProperty("phase", survey.phase());
        surface.addProperty("netBlocks", survey.netBlocks());
        if (survey.targetBlocks() > 0) surface.addProperty("targetBlocks", survey.targetBlocks());
        surface.addProperty("distanceWalked", survey.distanceWalked());
        surface.addProperty("bestNetBlocks", survey.bestNetBlocks());
        surface.addProperty("activeSeconds", survey.activeSeconds());
        surface.addProperty("secondsWithoutGain", survey.secondsWithoutGain());
        surface.addProperty("sectorsVisited", survey.sectorsVisited());
        surface.addProperty("newTerrainRecently", survey.newTerrainRecently());
        surface.addProperty("bearingDegrees", survey.bearingDegrees());
        surface.addProperty("blockedBearings", survey.blockedBearings());
        var course = runner.surfaceCourse();
        surface.addProperty("course", course.phase());
        surface.addProperty("courseBearingDegrees", course.bearingDegrees());
        surface.addProperty("recentNetBlocks", course.recentNetBlocks());
        surface.addProperty("recentPathBlocks", course.recentPathBlocks());
        surface.addProperty("loops", course.loops());
        surface.addProperty("bankFailures", course.bankFailures());
        surface.addProperty("escapeAttempts", course.attempts());
        surface.addProperty("obstacle", course.reason());
        root.add("surfaceSurvey", surface);

        // Active & queued tasks
        TaskRunner.Task active = runner.activeTask();
        if (active != null) {
            root.add("activeTask", taskJson(active));
        }
        JsonArray q = new JsonArray();
        for (TaskRunner.Task t : runner.queuedTasks()) q.add(taskJson(t));
        root.add("queuedTasks", q);

        // Recent receipts
        JsonArray receipts = new JsonArray();
        for (TaskRunner.TaskReceipt r : runner.recentReceipts()) {
            JsonObject ro = new JsonObject();
            ro.addProperty("id", r.id());
            ro.addProperty("kind", r.kind());
            ro.addProperty("target", r.target());
            ro.addProperty("outcome", r.outcome());
            ro.addProperty("detail", r.detail());
            ro.addProperty("tick", r.tick());
            receipts.add(ro);
        }
        root.add("recentReceipts", receipts);

        // Observed environment summary
        BlockPos feet = player.getBlockPos();
        JsonObject env = new JsonObject();
        env.addProperty("visibleLogs", perception.observedLogs().size());
        env.addProperty("visibleStone", perception.observedStone().size());
        env.addProperty("visibleWater", perception.observedWater().size());
        env.addProperty("visibleLava", perception.observedLava().size());
        env.addProperty("visibleGravel", perception.observedGravel().size());
        env.addProperty("visibleBerries", perception.observedBerries().size());
        env.addProperty("observedForage", perception.observedForage().size());
        env.addProperty("visibleHostiles", perception.visibleHostiles().size());
        env.addProperty("visibleFoodAnimals", perception.visibleFoodAnimals().size());
        env.addProperty("visibleDrops", perception.visibleDrops().size());
        env.addProperty("nearbyTables", perception.observedTables().size());
        env.addProperty("nearbyFurnaces", perception.observedFurnaces().size());
        env.addProperty("visibleContainers", perception.observedContainers().size());
        BlockPos nearChest = perception.nearestObserved(perception.observedContainers(), feet, 48.0, null);
        if (nearChest != null) {
            JsonObject nc = new JsonObject();
            nc.addProperty("x", nearChest.getX());
            nc.addProperty("y", nearChest.getY());
            nc.addProperty("z", nearChest.getZ());
            nc.addProperty("dist", Math.round(Math.sqrt(nearChest.getSquaredDistance(feet))));
            env.add("nearestContainer", nc);
        }
        int envSky = world.getLightLevel(net.minecraft.world.LightType.SKY, feet);
        boolean onSurface = envSky >= 12 && world.isSkyVisible(feet.up());
        long tod = world.getTimeOfDay() % 24000L;
        String timePhase = tod < 11500 ? "day" : (tod < 13000 ? "dusk" : (tod < 22800 ? "night" : "dawn"));
        boolean belowRim = runner.belowSurfaceRim(player);
        env.addProperty("onSurface", onSurface && !belowRim);
        env.addProperty("belowRim", belowRim);
        env.addProperty("skyLight", envSky);
        env.addProperty("timePhase", timePhase);
        String biomeName = world.getBiome(feet).getKey().map(k -> k.getValue().getPath()).orElse("unknown");
        env.addProperty("biome", biomeName);
        env.addProperty("onIslandLikely", runner.isOnIslandLikely());
        env.addProperty("canSleepNow", world.getRegistryKey() == net.minecraft.world.World.OVERWORLD
            && BedRest.night(world.getTimeOfDay()) && !perception.isCombatFlowActive());
        env.addProperty("sightRangeBlocks", Math.round(perception.renderSightRange()));
        env.addProperty("observedCaveLights", perception.observedCaveLights().size());
        BlockPos nearLight = perception.nearestCaveLight(feet, 96.0, null);
        if (nearLight != null) {
            JsonObject nl = new JsonObject();
            nl.addProperty("x", nearLight.getX());
            nl.addProperty("y", nearLight.getY());
            nl.addProperty("z", nearLight.getZ());
            nl.addProperty("dist", Math.round(Math.sqrt(nearLight.getSquaredDistance(feet))));
            env.add("nearestCaveLight", nl);
        }
        List<Perception.AudioCue> cues = perception.recentAudioCues((int) tick);
        if (!cues.isEmpty()) {
            JsonArray cueArr = new JsonArray();
            int startIdx = Math.max(0, cues.size() - 6);
            for (int i = startIdx; i < cues.size(); i++) {
                Perception.AudioCue c = cues.get(i);
                JsonObject co = new JsonObject();
                co.addProperty("kind", c.category());
                co.addProperty("dir", c.direction());
                co.addProperty("proximity", c.proximity());
                co.addProperty("ageSec", Math.max(0, (int) ((tick - c.tick()) / 20)));
                cueArr.add(co);
            }
            env.add("audioCues", cueArr);
        }

        // Nearest ore targets (observed, or diagnostic targets if explicitly enabled!)
        JsonObject ores = new JsonObject();
        ores.add("coal", oreArray(perception.nearestOreTargets(Perception.OreKind.COAL, feet, 3, null), feet));
        ores.add("iron", oreArray(perception.nearestOreTargets(Perception.OreKind.IRON, feet, 3, null), feet));
        ores.add("diamond", oreArray(perception.nearestOreTargets(Perception.OreKind.DIAMOND, feet, 3, null), feet));
        env.add("ores", ores);
        root.add("environment", env);

        // Rich combat & survival shelter telemetry
        JsonObject combat = new JsonObject();
        combat.addProperty("stance", reflexes.combatStance().wireName());
        combat.addProperty("activeAction", reflexes.activeActionName());
        double weaponScore = Motor.bestHotbarWeaponScore(player);
        combat.addProperty("armed", weaponScore >= 6.5);
        combat.addProperty("weapon", Motor.bestHotbarWeaponName(player));
        combat.addProperty("weaponScore", weaponScore);
        combat.addProperty("hasShield", GuiHands.countItem(player, net.minecraft.item.Items.SHIELD) > 0 || Motor.hasShieldEquipped(player));
        combat.addProperty("shieldEquipped", Motor.hasShieldEquipped(player));
        combat.addProperty("blocking", player.isBlocking());
        combat.addProperty("shieldBlocks", reflexes.shieldBlocks());
        combat.addProperty("armor", player.getArmor());
        int foodCount = GuiHands.countEdibleFood(player, true);
        combat.addProperty("hasFood", foodCount > 0);
        combat.addProperty("foodCount", foodCount);
        combat.addProperty("needsMeal", FoodRecovery.needed(player.getHealth(), player.getHungerManager().getFoodLevel())
            && (foodCount == 0 || GuiHands.countEdibleFood(player, false) == 0));
        combat.addProperty("scaffoldBlocks", Motor.countShelterBlocks(player));
        combat.addProperty("trapped", reflexes.lastEscape().trapped());
        combat.addProperty("openEscapeBearings", reflexes.lastEscape().openBearings());
        combat.addProperty("inShelter", reflexes.inShelter());
        combat.addProperty("shelterSealed", reflexes.shelterSealed());
        combat.addProperty("shelterRoofed", reflexes.shelterRoofed());
        List<CombatPlanner.ThreatInfo> threats = perception.activeThreats(player);
        int visCount = 0;
        int occCount = 0;
        JsonArray threatArr = new JsonArray();
        for (CombatPlanner.ThreatInfo t : threats) {
            if (t.occluded()) occCount++;
            else visCount++;
            if (threatArr.size() < 8) {
                JsonObject to = new JsonObject();
                to.addProperty("kind", t.kind().wireName());
                to.addProperty("dist", Math.round(t.dist() * 10.0) / 10.0);
                to.addProperty("occluded", t.occluded());
                if (t.kind() == CombatPlanner.ThreatKind.CREEPER) {
                    to.addProperty("fuse", Math.round(t.creeperFuse() * 100.0) / 100.0);
                    to.addProperty("swelling", t.creeperSwelling());
                }
                if (t.kind().isRanged()) {
                    to.addProperty("drawing", t.rangedDrawing());
                }
                threatArr.add(to);
            }
        }
        combat.addProperty("visibleThreatCount", visCount);
        combat.addProperty("occludedThreatCount", occCount);
        combat.addProperty("incomingArrow", perception.hasIncomingArrow());
        combat.add("threats", threatArr);
        root.add("combat", combat);

        // High-drop / cavern overlook assessment & descent gear telemetry (strictly observed geometry!)
        if (descent != null) {
            JsonObject dObj = new JsonObject();
            SafeDescent.Overlook ov = descent.lastOverlook();
            SafeDescent.Decision dec = descent.lastDecision();
            dObj.addProperty("nearbyDrop", ov != null && ov.dropDepth() > 3);
            dObj.addProperty("dropDepth", ov == null ? 0 : ov.dropDepth());
            dObj.addProperty("floorObserved", ov != null && ov.floorObserved());
            dObj.addProperty("landingSurface", ov == null ? "none" : ov.landingSurface().wireName());
            dObj.addProperty("landingY", ov != null && ov.floorObserved() ? ov.landingY() : (int) Math.floor(player.getY()));
            dObj.addProperty("landingLava", ov != null && ov.landingLava());
            dObj.addProperty("landingHazard", ov != null && ov.landingHazard());
            dObj.addProperty("landingHostiles", ov == null ? 0 : ov.landingHostiles());
            dObj.addProperty("hasCliffWall", ov != null && ov.cliffWallDir() != null);
            dObj.addProperty("hasSteppedShelf", ov != null && ov.hasSteppedShelf());
            dObj.addProperty("recommendedMethod", ov == null ? "none" : dec.method().wireName());
            dObj.addProperty("preferredMethod", descent.preferredMethod().wireName());
            dObj.addProperty("activeMethod", descent.activeMethodName());
            dObj.addProperty("activePhase", descent.activePhaseName());
            dObj.addProperty("refusedHazard", descent.refusedHazard());

            JsonObject gear = new JsonObject();
            gear.addProperty("waterBucket", GuiHands.countItem(player, net.minecraft.item.Items.WATER_BUCKET) > 0);
            gear.addProperty("boat", SafeDescent.countBoats(player) > 0);
            gear.addProperty("canCraftBoat", SafeDescent.canCraftBoat(player));
            gear.addProperty("pickaxe", TaskRunner.hasAnyPickaxe(player));
            gear.addProperty("scaffolds", TaskRunner.scaffoldCount(player));
            dObj.add("gear", gear);
            root.add("descent", dObj);
        }

        // Honest cave mouth, ravine, and underground frontier telemetry
        if (caves != null) {
            JsonObject cObj = new JsonObject();
            cObj.addProperty("mode", caves.mode().wireName());
            boolean inCave = CaveExplorer.isInsideNaturalCave(feet.getY(), envSky, TaskRunner.hasRockRoofAbove(world, feet));
            cObj.addProperty("inCave", inCave);
            cObj.addProperty("unexploredEntrances", caves.countUnexploredEntrances());
            cObj.addProperty("unvisitedFrontiers", caves.countUnvisitedFrontiers(perception, feet));
            cObj.addProperty("deepestSeenY", caves.deepestObservedCaveY(perception));
            cObj.addProperty("exhaustedCaves", caves.exhaustedCaveCount());
            CaveExplorer.Entrance nearestEnt = caves.pickBestSurfaceEntrance(feet);
            if (nearestEnt != null) {
                JsonObject ne = new JsonObject();
                ne.addProperty("x", nearestEnt.pos.getX());
                ne.addProperty("y", nearestEnt.pos.getY());
                ne.addProperty("z", nearestEnt.pos.getZ());
                ne.addProperty("dist", Math.round(Math.sqrt(nearestEnt.pos.getSquaredDistance(feet))));
                ne.addProperty("ravineLike", nearestEnt.ravineLike);
                ne.addProperty("minSeenY", nearestEnt.minSeenY);
                cObj.add("nearestEntrance", ne);
            }
            List<CaveExplorer.DugStaircase> shafts = caves.dugStaircases();
            if (!shafts.isEmpty()) {
                List<CaveExplorer.DugStaircase> sorted = new ArrayList<>(shafts);
                sorted.sort((a, b) -> Double.compare(
                    a.entryPos.getSquaredDistance(feet), b.entryPos.getSquaredDistance(feet)));
                JsonArray sArr = new JsonArray();
                int limit = Math.min(4, sorted.size());
                for (int i = 0; i < limit; i++) {
                    CaveExplorer.DugStaircase ds = sorted.get(i);
                    JsonObject so = new JsonObject();
                    JsonObject entry = new JsonObject();
                    entry.addProperty("x", ds.entryPos.getX());
                    entry.addProperty("y", ds.entryPos.getY());
                    entry.addProperty("z", ds.entryPos.getZ());
                    so.add("entry", entry);
                    JsonObject deepest = new JsonObject();
                    deepest.addProperty("x", ds.deepestPos.getX());
                    deepest.addProperty("y", ds.deepestPos.getY());
                    deepest.addProperty("z", ds.deepestPos.getZ());
                    so.add("deepest", deepest);
                    so.addProperty("depthDrop", ds.depthDrop());
                    so.addProperty("distToEntry", Math.round(Math.sqrt(ds.entryPos.getSquaredDistance(feet))));
                    so.addProperty("distToDeepest", Math.round(Math.sqrt(ds.deepestPos.getSquaredDistance(feet))));
                    sArr.add(so);
                }
                cObj.add("dugStaircases", sArr);
            }
            root.add("caves", cObj);
        }

        if (portal != null) {
            JsonObject pObj = new JsonObject();
            pObj.addProperty("active", portal.isActive());
            pObj.addProperty("stage", portal.stage().name().toLowerCase());
            pObj.addProperty("committed", portal.isCommitted());
            pObj.addProperty("hasFrameKit", PortalCaster.hasFrameKit(player));
            pObj.addProperty("frameBlocks", portal.frameBlocks());
            pObj.addProperty("ignited", portal.ignited());
            pObj.addProperty("hasKit", PortalCaster.hasCastingKit(player));
            pObj.addProperty("hasBucket", GuiHands.countItem(player, net.minecraft.item.Items.BUCKET) > 0
                || GuiHands.countItem(player, net.minecraft.item.Items.WATER_BUCKET) > 0
                || GuiHands.countItem(player, net.minecraft.item.Items.LAVA_BUCKET) > 0);
            pObj.addProperty("hasWaterBucket", GuiHands.countItem(player, net.minecraft.item.Items.WATER_BUCKET) > 0);
            pObj.addProperty("hasFlint", GuiHands.countItem(player, net.minecraft.item.Items.FLINT) > 0);
            pObj.addProperty("hasFlintAndSteel", GuiHands.countItem(player, net.minecraft.item.Items.FLINT_AND_STEEL) > 0);
            pObj.addProperty("lavaPoolObserved", portal.hasObservedLavaPoolSite(player, world));
            if (portal.lastScanReport() != null) {
                pObj.addProperty("lastScan", portal.lastScanReport().summary());
            }
            root.add("portal", pObj);
        }

        // Honest observed fluid summary (helps the model distinguish still vs flowing lava/water!)
        JsonObject fluids = new JsonObject();
        int stillLava = 0, flowingLava = 0, stillWater = 0, flowingWater = 0;
        BlockPos nearStillLava = null;
        double nearStillLavaSq = Double.POSITIVE_INFINITY;
        for (BlockPos lp : perception.observedLava()) {
            var observed = perception.getObserved(lp);
            if (observed == null) continue;
            var fs = observed.getFluidState();
            if (!fs.isIn(net.minecraft.registry.tag.FluidTags.LAVA)) continue;
            if (fs.isStill()) {
                stillLava++;
                double sq = lp.getSquaredDistance(feet);
                if (sq < nearStillLavaSq) { nearStillLavaSq = sq; nearStillLava = lp; }
            } else {
                flowingLava++;
            }
        }
        BlockPos nearStillWater = null;
        double nearStillWaterSq = Double.POSITIVE_INFINITY;
        for (BlockPos wp : perception.observedWater()) {
            var observed = perception.getObserved(wp);
            if (WaterSearch.stream(observed)) flowingWater++;
            if (!WaterSearch.source(observed)) continue;
            stillWater++;
            double sq = wp.getSquaredDistance(feet);
            if (sq < nearStillWaterSq) { nearStillWaterSq = sq; nearStillWater = wp; }
        }
        fluids.addProperty("stillLavaCount", stillLava);
        fluids.addProperty("flowingLavaCount", flowingLava);
        if (nearStillLava != null) {
            JsonObject nl = new JsonObject();
            nl.addProperty("x", nearStillLava.getX());
            nl.addProperty("y", nearStillLava.getY());
            nl.addProperty("z", nearStillLava.getZ());
            nl.addProperty("dist", Math.round(Math.sqrt(nearStillLavaSq)));
            fluids.add("nearestStillLava", nl);
        }
        fluids.addProperty("stillWaterCount", stillWater);
        fluids.addProperty("flowingWaterCount", flowingWater);
        var waterSound = perception.recentWaterAudio((int) tick);
        if (waterSound != null) {
            fluids.addProperty("waterSoundDirection", waterSound.direction());
            fluids.addProperty("waterSoundAgeSec", (tick - waterSound.tick()) / 20);
        }
        if (nearStillWater != null) {
            JsonObject nw = new JsonObject();
            nw.addProperty("x", nearStillWater.getX());
            nw.addProperty("y", nearStillWater.getY());
            nw.addProperty("z", nearStillWater.getZ());
            nw.addProperty("dist", Math.round(Math.sqrt(nearStillWaterSq)));
            fluids.add("nearestStillWater", nw);
        }
        root.add("nearbyFluids", fluids);

        // Inventory clutter & tool context so the strategist can coordinate cleanup and shovels/axes!
        JsonObject invSpace = new JsonObject();
        invSpace.addProperty("usedSlots", InventoryTriage.usedSlots(player));
        invSpace.addProperty("freeSlots", InventoryTriage.freeSlots(player));
        invSpace.addProperty("cluttered", InventoryTriage.isCluttered(player));
        JsonArray candArr = new JsonArray();
        for (String c : runner.discardCandidates(player)) candArr.add(c);
        invSpace.add("discardCandidates", candArr);
        root.add("inventorySpace", invSpace);

        JsonObject tools = new JsonObject();
        tools.addProperty("stable", player.currentScreenHandler == player.playerScreenHandler
            && player.currentScreenHandler.getCursorStack().isEmpty() && runner.inventorySettled());
        tools.addProperty("pickaxes", pickaxes);
        tools.addProperty("pickUses", pickUses);
        tools.addProperty("woodPlanks", GuiHands.countPlanks(player) + 4 * GuiHands.countLogs(player));
        tools.addProperty("hasShovel", TaskRunner.hasShovel(player));
        tools.addProperty("hasAxe", TaskRunner.hasAxe(player));
        tools.addProperty("soilBroken", runner.soilBlocksBroken());
        root.add("tools", tools);

        // V3: Honest spatial compass summary, death-item recovery memory, and universal stall/loop alert
        root.add("spatial", perception.buildSpatialSummary(player, world));
        if (deathMemory != null) {
            JsonObject ld = deathMemory.toJson(feet, world.getRegistryKey().getValue().toString(), (int) tick, TaskRunner.hasAnyPickaxe(player));
            if (ld != null) root.add("lastDeath", ld);
        }
        if (progressMonitor != null) {
            root.add("stallAlert", progressMonitor.toAlertJson());
            root.add("macroLoopAlert", progressMonitor.toMacroLoopJson());
        }

        if (!lastAppliedPlanId.isEmpty()) {
            JsonObject app = new JsonObject();
            app.addProperty("planId", lastAppliedPlanId);
            app.addProperty("tick", lastAppliedTick);
            root.add("appliedPlan", app);
        }

        pendingStateJson.set(root.toString());
    }

    void setGoal(String next, int revision) {
        goal = next;
        goalRevision = revision;
        incomingPlan.set(null);
        lastAppliedPlanId = "";
        lastAppliedRationale = "";
        lastAppliedTick = -1;
    }

    WorldChat.Reply pollChatReply() { return incomingReply.getAndSet(null); }

    IncomingPlan pollNewPlan(long currentTick, int life, String dimension, int workRevision) {
        IncomingPlan p = incomingPlan.getAndSet(null);
        if (p == null || p.goalRevision() != goalRevision || p.workRevision() != workRevision || p.planId().equals(lastAppliedPlanId)
                || !(goal.equals(p.goal()) || goalRevision == 0 && p.goal().isEmpty())) return null;
        if (!p.matches(life, dimension)) return null;
        lastAppliedPlanId = p.planId();
        lastAppliedRationale = p.rationale();
        lastAppliedTick = currentTick;
        return p;
    }

    String lastAppliedPlanId() { return lastAppliedPlanId; }
    String lastAppliedRationale() { return lastAppliedRationale; }

    void close() {
        closed = true;
        io.execute(this::exchange);
        io.shutdown();
    }

    private void exchange() {
        String state = pendingStateJson.getAndSet(null);
        if (state != null) {
            try {
                Path tmp = Files.createTempFile(dir, ".state-", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                try {
                    Files.writeString(tmp, state + "\n", StandardCharsets.UTF_8);
                    Files.move(tmp, stateFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } finally {
                    Files.deleteIfExists(tmp);
                }
            } catch (IOException ignored) {}
        }

        if (awaitedReply > lastReadReply && Files.isRegularFile(replyFile, LinkOption.NOFOLLOW_LINKS)) {
            try (var input = Files.newInputStream(replyFile, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(4097);
                if (bytes.length <= 4096) {
                    var obj = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
                    int id = obj.get("id").getAsInt();
                    if (runId.equals(str(obj, "run")) && id > lastReadReply) {
                        WorldChat.Reply reply = parseChatReply(obj, id);
                        incomingReply.set(reply);
                        lastReadReply = id;
                    }
                }
            } catch (IOException | RuntimeException ignored) {}
        }

        if (Files.isRegularFile(planFile, LinkOption.NOFOLLOW_LINKS)) {
            try {
                String raw = Files.readString(planFile, StandardCharsets.UTF_8);
                IncomingPlan parsed = parsePlan(raw);
                if (parsed != null && !parsed.planId().equals(lastAppliedPlanId)) {
                    incomingPlan.set(parsed);
                }
            } catch (IOException | RuntimeException ignored) {}
        }
    }

    private WorldChat.Reply parseChatReply(JsonObject obj, int id) {
        int revision = obj.get("goalRevision").getAsInt();
        var job = PlayerTasks.Job.named(str(obj, "job"));
        ChatIntent intent = switch (str(obj, "action")) {
            case "assign" -> {
                int count = obj.get("count").getAsInt();
                String after = str(obj, "after");
                if (job == null || count < 1 || count > (job.counted() ? 64 : 1)
                        || !("resume".equals(after) || "stop".equals(after))) yield null;
                yield new ChatIntent(ChatIntent.Action.ASSIGN, job, count, "stop".equals(after));
            }
            case "cancel" -> new ChatIntent(ChatIntent.Action.CANCEL, null, 0, false);
            case "status" -> new ChatIntent(ChatIntent.Action.STATUS, null, 0, false);
            default -> null;
        };
        return new WorldChat.Reply(id, revision, obj.get("workRevision").getAsInt(), obj.get("life").getAsInt(), str(obj, "dimension"), intent, "say".equals(str(obj, "action")) ? str(obj, "reply") : "");
    }

    private IncomingPlan parsePlan(String raw) {
        JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
        if (!runId.equals(str(obj, "run"))) return null;
        String planId = str(obj, "planId");
        if (planId.isEmpty()) return null;
        String rationale = str(obj, "rationale");
        boolean replace = obj.has("replaceQueue") && obj.get("replaceQueue").getAsBoolean();
        Boolean safeMode = null;
        if (obj.has("excavationMode") && !obj.get("excavationMode").isJsonNull()) {
            String m = obj.get("excavationMode").getAsString();
            if ("safe_staircase".equals(m)) safeMode = true;
            else if ("fast".equals(m)) safeMode = false;
        }
        String combatStance = str(obj, "combatStance");
        SafeDescent.Method descentMethod = null;
        if (obj.has("descentMethod") && !obj.get("descentMethod").isJsonNull()) {
            descentMethod = SafeDescent.Method.parse(obj.get("descentMethod").getAsString());
        }
        List<TaskRunner.Task> tasks = new ArrayList<>();
        if (obj.has("tasks") && obj.get("tasks").isJsonArray()) {
            int idx = 0;
            for (JsonElement el : obj.getAsJsonArray("tasks")) {
                if (!el.isJsonObject()) continue;
                JsonObject to = el.getAsJsonObject();
                TaskRunner.TaskKind kind = parseKind(str(to, "kind"));
                if (kind == null) continue;
                String target = str(to, "target");
                int count = to.has("count") && to.get("count").isJsonPrimitive() ? to.get("count").getAsInt() : 1;
                BlockPos pos = null;
                if (to.has("x") && to.has("y") && to.has("z")
                        && !to.get("x").isJsonNull() && !to.get("y").isJsonNull() && !to.get("z").isJsonNull()) {
                    pos = new BlockPos(to.get("x").getAsInt(), to.get("y").getAsInt(), to.get("z").getAsInt());
                }
                boolean safe = safeMode != null ? safeMode : true;
                tasks.add(new TaskRunner.Task(planId + "-" + (++idx), kind, target, count, pos, safe, "model"));
            }
        }
        boolean goalComplete = obj.has("goalComplete") && obj.get("goalComplete").isJsonPrimitive()
            && obj.get("goalComplete").getAsBoolean();
        int basisLife = obj.get("basisLife").getAsInt();
        return new IncomingPlan(planId, obj.get("basisTick").getAsInt(), basisLife, str(obj, "basisDimension"),
            str(obj, "goal"), obj.has("goalRevision") ? obj.get("goalRevision").getAsInt() : 0,
            obj.has("workRevision") ? obj.get("workRevision").getAsInt() : 0, rationale, replace,
            safeMode, combatStance, descentMethod, str(obj, "waitStyle"), goalComplete, tasks);
    }

    private static TaskRunner.TaskKind parseKind(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return TaskRunner.TaskKind.valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    private static JsonObject taskJson(TaskRunner.Task t) {
        JsonObject o = new JsonObject();
        o.addProperty("id", t.id());
        o.addProperty("kind", t.kind().name().toLowerCase());
        o.addProperty("target", t.target());
        o.addProperty("count", t.count());
        o.addProperty("source", t.source());
        if (t.pos() != null) {
            JsonArray p = new JsonArray(3);
            p.add(t.pos().getX());
            p.add(t.pos().getY());
            p.add(t.pos().getZ());
            o.add("pos", p);
        }
        return o;
    }

    private static JsonArray oreArray(List<BlockPos> list, BlockPos from) {
        JsonArray arr = new JsonArray();
        for (BlockPos bp : list) {
            JsonObject o = new JsonObject();
            o.addProperty("x", bp.getX());
            o.addProperty("y", bp.getY());
            o.addProperty("z", bp.getZ());
            o.addProperty("dist", Math.round(Math.sqrt(bp.getSquaredDistance(from))));
            arr.add(o);
        }
        return arr;
    }
}
