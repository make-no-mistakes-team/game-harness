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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/**
 * Clean asynchronous file mailbox between the Java survival player and the
 * TypeScript provider-agnostic LLM strategist. Never blocks the Minecraft tick loop.
 */
final class StrategistBridge {
    record OpeningStock(int armor, int meals) {
        OpeningStock {
            if (armor < 0 || armor > 20 || meals < 0 || meals > 41 * 64) throw new IllegalArgumentException();
        }
    }

    record IncomingPlan(
        String planId,
        int basisTick,
        int basisLife,
        String basisDimension,
        int basisVisit,
        Set<String> basisWorkIds,
        String rationale,
        boolean replaceQueue,
        Boolean safeExcavation,
        String combatStance,
        SafeDescent.Method descentMethod,
        String waitStyle,
        boolean goalComplete,
        List<TaskRunner.Task> tasks,
        List<FieldWork.Rule> fieldWork,
        boolean appendIdle,
        List<EndBranches.Rule> onEnd,
        Encounter.Grant encounter,
        boolean opening,
        OpeningStock openingStock,
        List<StandingWork.Grant> intents,
        String invalid
    ) {
        boolean matches(int life, String dimension, int visit) {
            return basisLife == life && dimension.equals(basisDimension) && basisVisit == visit;
        }

        boolean prepared() { return "diagnostic".equals(planId); }

        boolean matchesOpening(boolean logLead, boolean surface, int carriedLogs) {
            if (!opening || tasks.size() != 1) return false;
            var task = tasks.getFirst();
            if (task.kind() == TaskRunner.TaskKind.GATHER_WOOD)
                return carriedLogs == 0 && (logLead || surface);
            return task.kind() == TaskRunner.TaskKind.EXPLORE && (openingStock != null || !logLead) && surface;
        }

        // Match the exact launch grant before consulting the ordinary ledger.
        // The combat arena requests reflexes only and supplies no foreground work.
        boolean matchesFixture(String expected) {
            if (!prepared() || opening || goalComplete || fieldWork != null || appendIdle || onEnd != null || encounter != null
                    || !Boolean.TRUE.equals(safeExcavation) || !"auto".equals(combatStance)
                    || !basisWorkIds.isEmpty() || !waitStyle.isEmpty()) return false;
            if (tasks.isEmpty()) return !replaceQueue && descentMethod == null && "combat:auto".equals(expected);
            if (tasks.size() != 1 || !replaceQueue) return false;
            var order = tasks.getFirst();
            String method = order.kind() == TaskRunner.TaskKind.DESCEND_DROP ? order.target() : null;
            return order.pos() == null && java.util.Objects.equals(method, descentMethod == null ? null : descentMethod.wireName())
                && expected.equals(order.kind().name().toLowerCase(Locale.ROOT) + ":" + order.target() + ":" + order.count());
        }

        OrderLedger.Admission admit(TaskRunner actor, int life, String dimension, int visit, int tick) {
            String refusal = invalid;
            if (refusal.isEmpty() && (!matches(life, dimension, visit) || basisTick < 0 || basisTick > tick)) {
                refusal = "the observation no longer matches this visit";
            }
            if (refusal.isEmpty() && !actor.authorizeSubmission(this)) refusal = "order outside the selected launch";
            if (refusal.isEmpty() && opening && !actor.permitsOpening(this, tick))
                refusal = "opening no longer matches the live spawn";
            // The alternative can start between the host's final observation
            // and admission. An idle-only grant also changes the new branch.
            if (refusal.isEmpty() && actor.fieldWork.switchedSince(basisTick)) {
                refusal = "a fallback journey started, reassess before revising work";
            }
            if (refusal.isEmpty() && appendIdle && !actor.fieldWork.canAppendIdle(fieldWork, basisTick)) {
                refusal = "landing alternatives overlap existing work or exceed the three-rule limit";
            }
            if (refusal.isEmpty() && !appendIdle && fieldWork != null
                    && fieldWork.stream().anyMatch(rule -> actor.fieldWork.spentSince(rule, basisTick))) {
                refusal = "field work already used since the observation, reassess current stock";
            }
            if (refusal.isEmpty() && fieldWork != null && !fieldWork.isEmpty()
                    && fieldWork.getFirst().when() == FieldWork.When.IF_PARTIAL) {
                if (actor.reserveSearch(planId, fieldWork.getFirst(), basisTick))
                    return new OrderLedger.Admission(true, "", List.of());
                refusal = "search has changed, already has a fallback, or no permission slot remains";
            }
            if (refusal.isEmpty()) {
                var result = actor.applyModelPlan(tasks, replaceQueue, safeExcavation, descentMethod,
                    basisTick, tick, basisWorkIds, this);
                if (result.accepted()) {
                    boolean replacing = replaceQueue && (result.addsOrders() || goalComplete);
                    if (replacing || fieldWork != null || onEnd != null || result.addsOrders()) actor.fieldWork.revisedAt(tick);
                    if (appendIdle) actor.fieldWork.append(planId, fieldWork);
                    else actor.fieldWork.accept(planId, replacing, fieldWork);
                }
                return result;
            }
            String reason = refusal;
            return new OrderLedger.Admission(false, reason, tasks.stream()
                .map(task -> new OrderLedger.Disposition(task.id(), "declined", "", reason)).toList());
        }
    }

    private final Path dir;
    private final Path stateFile;
    private final Path planFile;
    private final FastWorkMailbox fast;
    private final String runId;
    private final String goal;
    private final ScheduledExecutorService io;
    private final AtomicReference<JsonObject> pendingState = new AtomicReference<>();
    private final ScheduledExecutorService factWriter;
    private final ActorJournal journal;
    final ActorObservations observations;
    private final AtomicReference<IncomingPlan> incomingPlan = new AtomicReference<>();

    private volatile String decided = "";
    private JsonObject decision;
    private volatile boolean closed;

    static StrategistBridge open(Path runDir, String goal) {
        return open(runDir, goal, false, false);
    }

    static StrategistBridge open(Path runDir, String goal, boolean prepared, boolean revealed) {
        Path sub = runDir.resolve("strategist");
        if (!Files.isDirectory(sub, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        return new StrategistBridge(sub, runDir.getFileName().toString(), goal,
            FastWorkMailbox.enabled(prepared, revealed, Boolean.getBoolean("gh.agent.immediate_work")));
    }

    private StrategistBridge(Path dir, String runId, String goal, boolean enableFast) {
        this.dir = dir;
        this.stateFile = dir.resolve("state.json");
        this.planFile = dir.resolve("plan.json");
        this.fast = enableFast ? new FastWorkMailbox(dir, runId, this::mayAdmitFast) : null;
        this.runId = runId;
        this.goal = goal;
        this.journal = new ActorJournal(dir, runId);
        this.observations = new ActorObservations(journal);
        this.factWriter = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().name("survival-fact-writer").daemon().factory());
        this.factWriter.scheduleWithFixedDelay(() -> journal.flush(null), 0, 100, TimeUnit.MILLISECONDS);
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
                      CampaignProof campaign, int life, int visit, long tick, boolean allowFast) {
        if (closed || player == null || world == null) return;
        JsonObject root = new JsonObject();
        root.addProperty("v", 2);
        root.addProperty("run", runId);
        root.addProperty("life", life);
        root.addProperty("visit", visit);
        root.addProperty("tick", tick);
        root.addProperty("goal", goal);
        boolean canStart = life == 1 && observations.canAdmit() && runner.openingOffered((int) tick);
        root.addProperty("canStart", canStart);
        if (runner.openingContact()) root.addProperty("openingContact", true);
        root.addProperty("health", Math.round(player.getHealth() * 10.0) / 10.0);
        root.addProperty("maxHealth", player.getMaxHealth());
        root.addProperty("food", player.getHungerManager().getFoodLevel());
        root.addProperty("x", Math.round(player.getX() * 10.0) / 10.0);
        root.addProperty("y", Math.round(player.getY() * 10.0) / 10.0);
        root.addProperty("z", Math.round(player.getZ() * 10.0) / 10.0);
        root.addProperty("timeOfDay", world.getTimeOfDay() % 24000L);
        root.addProperty("dimension", world.getRegistryKey().getValue().toString());
        if (campaign.endVisited()) {
            root.addProperty("endVisited", true);
            root.addProperty("creditsSeen", campaign.creditsSeen());
        }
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
        int readyMeals = 0, rawMeat = 0;
        for (int i = 0; i < pinv.size(); i++) {
            ItemStack st = pinv.getStack(i);
            if (st.isEmpty()) continue;
            if (Motor.foodScore(st, false) > 0) readyMeals += st.getCount();
            else if (TaskRunner.cookedOf(st.getItem()) != null) rawMeat += st.getCount();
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
            JsonObject current = taskJson(active, runner);
            if (runner.handoffDue()) current.addProperty("endingSoon", true);
            root.add("activeTask", current);
        }
        JsonArray q = new JsonArray();
        for (TaskRunner.Task t : runner.queuedTasks()) q.add(taskJson(t, runner));
        root.add("queuedTasks", q);
        root.add("modelOrders", dispositions(runner.liveOrders()));
        runner.publishBranches(root, player, (int) tick);
        root.add("effects", runner.effects((int) tick));
        var encounter = runner.encounterState((int) tick);
        if (encounter != null) root.add("encounter", encounter);

        // Recent receipts
        JsonArray receipts = new JsonArray();
        for (TaskRunner.TaskReceipt r : runner.recentReceipts()) receipts.add(ActorObservations.receipt(r));
        root.add("recentReceipts", receipts);
        java.util.function.Predicate<BlockPos> reserved = p -> portal != null && portal.protects(p);
        root.add("travelLeads", perception.travelLeadsFrom(player.getBlockPos(), reserved));
        root.add("eyes", runner.eyes.snapshot(player));
        root.add("targets", runner.ranged.targets(player));

        // Observed environment summary
        BlockPos feet = player.getBlockPos();
        JsonObject env = new JsonObject();
        env.addProperty("rememberedLogs", perception.observedLogs().size());
        BlockPos immediate = runner.findImmediateReachableLog(player, world);
        env.addProperty("logInReach", immediate != null);
        BlockPos timber = immediate != null ? immediate : perception.nearestObserved(perception.observedLogs(), feet, 96, null);
        if (timber != null) {
            JsonObject candidate = new JsonObject();
            candidate.addProperty("x", timber.getX());
            candidate.addProperty("y", timber.getY());
            candidate.addProperty("z", timber.getZ());
            candidate.addProperty("dist", Math.round(Math.sqrt(timber.getSquaredDistance(feet))));
            env.add("logLead", candidate);
        }
        env.addProperty("visibleStone", perception.observedStone().size());
        env.addProperty("visibleWater", perception.observedWater().size());
        env.addProperty("visibleLava", perception.observedLava().size());
        env.addProperty("visibleGravel", perception.observedGravel().size());
        env.addProperty("visibleBerries", perception.observedBerries().size());
        env.addProperty("observedForage", perception.observedForage().size());
        env.addProperty("visibleHostiles", perception.visibleHostiles().size());
        env.addProperty("visibleFoodAnimals", perception.visibleFoodAnimals().size());
        var enderman = EndermanHunt.calmSighting(player, perception);
        if (enderman != null) env.add("calmEnderman", enderman);
        env.add("nearbyPiglins", PiglinBarter.nearby(player, perception));
        var fletchers = FletcherTrade.nearby(player, perception);
        if (!fletchers.isEmpty()) env.add("nearbyFletchers", fletchers);
        env.addProperty("visibleDrops", perception.visibleDrops().size());
        JsonArray nearbyDrops = new JsonArray();
        for (var drop : perception.visibleDrops()) {
            if (nearbyDrops.size() == 8) break;
            if (drop.isAlive() && !drop.getStack().isEmpty())
                nearbyDrops.add(describeDrop(drop.getStack(), drop.getPos(), player.getPos()));
        }
        env.add("nearbyDrops", nearbyDrops);
        env.addProperty("nearbyTables", perception.observedTables().size());
        env.addProperty("nearbyFurnaces", perception.observedFurnaces().size());
        var offers = perception.observedContainers().stream()
            .filter(p -> !runner.emptyContainer(p)).collect(java.util.stream.Collectors.toSet());
        env.addProperty("visibleContainers", offers.size());
        BlockPos nearChest = perception.nearestObserved(offers, feet, 48.0, null);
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
        var expedition = runner.resourceExpedition();
        if (expedition != null) {
            JsonObject search = new JsonObject();
            search.addProperty("phase", expedition.phase());
            search.addProperty("terrain", runner.undergroundJourney() ? "underground" : "surface");
            if (runner.undergroundJourney() && world.getRegistryKey() == net.minecraft.world.World.NETHER)
                search.addProperty("cutsWithoutView", runner.tunnelCuts());
            search.addProperty("need", expedition.need());
            search.addProperty("bearingDegrees", expedition.bearingDegrees());
            search.addProperty("netBlocks", expedition.netBlocks());
            search.addProperty("creditedBlocks", expedition.creditedBlocks());
            search.addProperty("bestNetBlocks", expedition.bestNetBlocks());
            search.addProperty("targetBlocks", expedition.targetBlocks());
            search.addProperty("reason", expedition.reason());
            search.addProperty("startBiome", expedition.startBiome());
            search.addProperty("biomeChanges", expedition.biomeChanges());
            if (expedition.previousBiome() != null) search.addProperty("previousBiome", expedition.previousBiome());
            root.add("resourceExpedition", search);
        }
        env.addProperty("onIslandLikely", runner.isOnIslandLikely());
        env.addProperty("canSleepNow", world.getRegistryKey() == net.minecraft.world.World.OVERWORLD
            && BedRest.night(world.getTimeOfDay()) && !perception.isCombatFlowActive());
        if (canStart && runner.continuationOpening()) {
            env.addProperty("portalStep", runner.portalStep(player) != null);
            env.addProperty("portableRest", runner.portableRest(player));
            env.addProperty("openPassage", runner.openPassage(player));
            env.addProperty("passageStep", runner.exitRoute(player, 24) != null);
        }
        if (life == 1 && observations.canAdmit() && runner.footingOffered((int) tick))
            env.addProperty("netherFooting", true);
        env.addProperty("sightRangeBlocks", Math.round(perception.renderSightRange()));
        if (world.getRegistryKey() == net.minecraft.world.World.NETHER)
            env.add("outlook", perception.outlook.summary(feet));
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

        oreSummary(env, perception, player.getPos(), pinv,
            MiningFace.readyToCut(player.isOnGround(), player.isTouchingWater(), player.isInLava(), player.getAir()),
            reflexes.flood::protects, p -> runner.availableOre(feet, p));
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
        // A stack of rotten flesh cannot support a retreat or a long expedition.
        combat.addProperty("hasFood", readyMeals > 0);
        combat.addProperty("foodCount", readyMeals);
        combat.addProperty("rawMeat", rawMeat);
        combat.addProperty("needsMeal", readyMeals == 0
            && FoodRecovery.needed(player.getHealth(), player.getHungerManager().getFoodLevel()));
        combat.addProperty("scaffoldBlocks", Motor.countShelterBlocks(player));
        combat.addProperty("trapped", reflexes.lastEscape().trapped());
        combat.addProperty("openEscapeBearings", reflexes.lastEscape().openBearings());
        combat.addProperty("inShelter", reflexes.inShelter());
        combat.addProperty("shelterWarranted", reflexes.shelterWarrantedAt((int) tick));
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
                ne.addProperty("ageTicks", Math.max(0, tick - nearestEnt.lastSeenTick));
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
            runner.portalOptions().describe(pObj);
            portal.published((int) tick, runner.portalOptions());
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
        tools.addProperty("stable", ActorObservations.stable(player, runner));
        tools.addProperty("pickaxes", pickaxes);
        tools.addProperty("pickUses", pickUses);
        tools.addProperty("woodPlanks", GuiHands.countPlanks(player) + 4 * GuiHands.countLogs(player));
        tools.addProperty("hasShovel", TaskRunner.hasShovel(player));
        tools.addProperty("hasAxe", TaskRunner.hasAxe(player));
        tools.addProperty("soilBroken", runner.soilBlocksBroken());
        root.add("tools", tools);

        // V3: Honest spatial compass summary, death-item recovery memory, and universal stall/loop alert
        root.add("spatial", perception.buildSpatialSummary(player, world, reserved));
        if (deathMemory != null) {
            deathMemory.addDeathState(root, feet, world.getRegistryKey().getValue().toString(),
                (int) tick, TaskRunner.hasAnyPickaxe(player));
        }
        if (progressMonitor != null) {
            root.add("stallAlert", progressMonitor.toAlertJson());
            root.add("macroLoopAlert", progressMonitor.toMacroLoopJson());
        }

        if (decision != null) root.add("appliedPlan", decision);
        if (fast != null) {
            JsonArray options = allowFast && observations.canAdmit()
                ? runner.fastOptions(player, (int) tick) : new JsonArray();
            fast.offered(options);
            root.add("fastOptions", options);
        }

        runner.publishStanding(root, (int) tick);
        runner.traceOptions(root, (int) tick);
        observations.snapshot(root);
        // All attached values are detached snapshots. Serialize only the
        // newest complete tree on the mailbox thread.
        pendingState.set(root);
    }

    IncomingPlan pollNewPlan() {
        IncomingPlan p = incomingPlan.getAndSet(null);
        return p == null || p.planId().equals(decided) ? null : p;
    }

    void invalidateFast(int tick) {
        if (fast != null) fast.invalidate(tick);
    }

    private boolean mayAdmitFast() {
        var pending = incomingPlan.get();
        return !closed && (pending == null || pending.planId().equals(decided)) && observations.canAdmit();
    }

    boolean pollFast(TaskRunner runner, BehaviorTracer tracer, int life, int visit, String dimension, int tick) {
        if (fast == null || closed) return false;
        var choice = fast.poll(life, visit, dimension, tick);
        if (choice == null) return false;
        boolean accepted = runner.offerFast(choice.id(), choice.basisTick(), tick);
        if (tracer != null) tracer.event("fast_work", "tick", tick, "id", choice.id(),
            "basisTick", choice.basisTick(), "accepted", accepted);
        return true;
    }

    // The host waits for a decision, including for a rejected or superseded plan.
    // Snapshotting a file or parsing its contents does not admit a single order.
    void acknowledge(String planId, long tick, OrderLedger.Admission admission) {
        invalidateFast((int) tick);
        JsonObject app = new JsonObject();
        app.addProperty("planId", planId);
        app.addProperty("tick", tick);
        app.addProperty("accepted", admission.accepted());
        app.addProperty("reason", admission.reason());
        app.add("dispositions", dispositions(admission.dispositions()));
        decision = app;
        decided = planId;
    }

    /** A visible stack can still be falling or out of reach. */
    static JsonObject describeDrop(ItemStack stack, Vec3d at, Vec3d from) {
        BlockPos cell = BlockPos.ofFloored(at);
        var drop = new JsonObject();
        drop.addProperty("item", Registries.ITEM.getId(stack.getItem()).getPath());
        drop.addProperty("count", stack.getCount());
        drop.addProperty("x", cell.getX());
        drop.addProperty("y", cell.getY());
        drop.addProperty("z", cell.getZ());
        drop.addProperty("distance", Math.round(from.distanceTo(at) * 10) / 10.0);
        return drop;
    }

    static JsonArray dispositions(List<OrderLedger.Disposition> orders) {
        JsonArray array = new JsonArray(orders.size());
        for (OrderLedger.Disposition order : orders) {
            JsonObject entry = new JsonObject();
            entry.addProperty("id", order.id());
            entry.addProperty("status", order.status());
            entry.addProperty("workId", order.workId());
            entry.addProperty("reason", order.reason());
            array.add(entry);
        }
        return array;
    }

    void close() {
        if (closed) return;
        closed = true;
        var last = observations.scope();
        factWriter.execute(() -> journal.flush(last));
        factWriter.shutdown();
        io.execute(this::exchange);
        io.shutdown();
    }

    /** Called only by CLIENT_STOPPING, after live play has ended. */
    void finishShutdown() {
        try {
            factWriter.awaitTermination(2, TimeUnit.SECONDS);
            io.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    private void exchange() {
        JsonObject state = pendingState.getAndSet(null);
        if (state != null) {
            try {
                Path tmp = Files.createTempFile(dir, ".state-", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                try {
                    Files.writeString(tmp, state + "\n", StandardCharsets.UTF_8);
                    Files.move(tmp, stateFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    if (fast != null && !closed) fast.committed(state);
                } finally {
                    Files.deleteIfExists(tmp);
                }
            } catch (IOException ignored) {}
        }

        if (Files.isRegularFile(planFile, LinkOption.NOFOLLOW_LINKS)) {
            try {
                String raw = Files.readString(planFile, StandardCharsets.UTF_8);
                IncomingPlan parsed = parsePlan(raw, runId);
                if (parsed != null && !parsed.planId().equals(decided)) {
                    incomingPlan.set(parsed);
                }
            } catch (IOException | RuntimeException ignored) {}
        }
        if (fast != null && !closed) fast.exchange();
    }

    static IncomingPlan parsePlan(String raw, String runId) {
        JsonObject obj = JsonParser.parseString(raw).getAsJsonObject();
        if (!runId.equals(str(obj, "run"))) return null;
        String planId = str(obj, "planId");
        if (planId.isEmpty()) return null;
        try {
            return decode(obj, planId);
        } catch (RuntimeException malformed) {
            // An acknowledged rejection lets the producer correct an invalid
            // envelope. Never shift ordinals by dropping one task and using the rest.
            return new IncomingPlan(planId, -1, -1, "", -1, Set.of(), "", false, null, "",
                null, "", false, List.of(), null, false, null, null, false, null, List.of(), "invalid plan envelope or task");
        }
    }

    private static IncomingPlan decode(JsonObject obj, String planId) {
        if (integer(obj, "v") != 2 || !obj.get("tasks").isJsonArray() || obj.getAsJsonArray("tasks").size() > 5)
            throw new IllegalArgumentException();
        var seen = new HashSet<String>();
        for (JsonElement id : obj.getAsJsonArray("basisWorkIds")) {
            if (!id.isJsonPrimitive() || !id.getAsJsonPrimitive().isString() || id.getAsString().isBlank())
                throw new IllegalArgumentException();
            seen.add(id.getAsString());
        }
        String rationale = str(obj, "rationale");
        boolean replace = flag(obj, "replaceQueue");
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
        for (JsonElement el : obj.getAsJsonArray("tasks")) {
            tasks.add(decodeTask(el.getAsJsonObject(), planId + "-" + (tasks.size() + 1), safeMode,
                tasks.isEmpty() ? null : tasks.getLast().id(), false));
        }
        boolean goalComplete = flag(obj, "goalComplete");
        if (goalComplete && !tasks.isEmpty() || !goalComplete && replace && tasks.isEmpty()) throw new IllegalArgumentException();
        List<FieldWork.Rule> field = null;
        if (obj.has("fieldWork") && !obj.get("fieldWork").isJsonNull()) {
            var rules = new ArrayList<FieldWork.Rule>();
            for (var entry : obj.getAsJsonArray("fieldWork")) {
                var item = entry.getAsJsonObject();
                if (item.has("after") && !item.getAsJsonPrimitive("after").isString()) throw new IllegalArgumentException();
                var rule = new FieldWork.Rule(FieldWork.When.valueOf(str(item, "when").toUpperCase(Locale.ROOT)),
                    TaskRunner.TaskKind.valueOf(str(item, "kind").toUpperCase(Locale.ROOT)),
                    str(item, "target"), integer(item, "count"), item.has("after") ? str(item, "after") : null);
                if (goalComplete || rules.size() == 3 || rules.contains(rule)) throw new IllegalArgumentException();
                rules.add(rule);
            }
            field = List.copyOf(rules);
        }
        boolean appendIdle = obj.has("appendIdle") && flag(obj, "appendIdle");
        var encounter = Encounter.parse(obj.get("encounter"));
        var parents = new HashSet<>(seen);
        for (var task : tasks) parents.add(task.id());
        if (encounter != null && !encounter.revoke() && (!parents.contains(encounter.job()) || goalComplete))
            throw new IllegalArgumentException();
        List<EndBranches.Rule> branches = null;
        if (obj.has("onEnd") && !obj.get("onEnd").isJsonNull()) {
            var rules = new ArrayList<EndBranches.Rule>();
            var roots = new HashSet<String>();
            for (var entry : obj.getAsJsonArray("onEnd")) {
                var item = entry.getAsJsonObject();
                if (goalComplete || rules.size() == 3 || !item.keySet().equals(Set.of("job", "when", "next"))
                        || !item.getAsJsonPrimitive("job").isString())
                    throw new IllegalArgumentException();
                var next = item.getAsJsonObject("next");
                String id = planId + "-end-" + (rules.size() + 1);
                // Only prior first-level options in this exact revision
                // can own follow-ups. They confer no encounter authority.
                String job = str(item, "job");
                if (parents.contains(id)) throw new IllegalArgumentException();
                if (parents.contains(job)) roots.add(id);
                else if (!roots.contains(job)) throw new IllegalArgumentException();
                var rule = new EndBranches.Rule(str(item, "job"), str(item, "when"),
                    decodeTask(next, id, safeMode, null, true));
                if (rule.next().kind() == TaskRunner.TaskKind.SEARCH_ROOMS
                        && !"minecraft:overworld".equals(str(obj, "basisDimension"))) throw new IllegalArgumentException();
                if (rules.stream().anyMatch(rule::overlaps)) throw new IllegalArgumentException();
                rules.add(rule);
            }
            branches = rules.stream().filter(r -> roots.contains(r.next().id())).map(r ->
                r.withChildren(rules.stream().filter(child -> child.job().equals(r.next().id())).toList())).toList();
        }
        if (field != null && field.stream().anyMatch(rule -> rule.when() == FieldWork.When.IF_PARTIAL)
                && (field.size() != 1 || !seen.contains(field.getFirst().after()) || replace || !tasks.isEmpty()
                    || appendIdle || branches != null || encounter != null
                    || safeMode != null || !combatStance.isEmpty() || descentMethod != null
                    || !str(obj, "waitStyle").isEmpty())) throw new IllegalArgumentException();
        if (appendIdle && (replace || goalComplete || encounter != null || branches != null
                || safeMode != null || !combatStance.isEmpty()
                || descentMethod != null || !str(obj, "waitStyle").isEmpty() || field == null || field.isEmpty()
                || field.stream().anyMatch(rule -> rule.when() != FieldWork.When.IDLE))) throw new IllegalArgumentException();
        boolean opening = obj.has("opening") && flag(obj, "opening");
        OpeningStock stock = null;
        if (obj.has("openingStock")) {
            if (!opening) throw new IllegalArgumentException();
            var value = obj.getAsJsonObject("openingStock");
            stock = new OpeningStock(integer(value, "armor"), integer(value, "meals"));
        }
        if (opening) {
            var visit = integer(obj, "basisVisit");
            boolean home = "minecraft:overworld".equals(str(obj, "basisDimension"));
            boolean inspect = home && stock != null && tasks.size() == 2
                && tasks.getFirst().kind() == TaskRunner.TaskKind.EXPLORE
                && LocalObservation.EXITS.equals(tasks.getFirst().target())
                && StrongholdRooms.authorized(tasks.getLast())
                && Set.of("portal_room", "portal_room:roof", "portal_room:probe").contains(tasks.getLast().target())
                && tasks.getFirst().id().equals(tasks.getLast().prerequisite());
            if ("diagnostic".equals(planId) || (tasks.size() != 1 && !inspect) || field != null || appendIdle || replace
                    || encounter != null || branches != null || goalComplete || !Boolean.TRUE.equals(safeMode)
                    || !"auto".equals(combatStance) || !"auto".equals(str(obj, "descentMethod"))
                    || !"auto".equals(str(obj, "waitStyle")) || integer(obj, "basisTick") < 1
                    || integer(obj, "basisLife") != 1 || visit != 1 && !(visit == 2 && stock != null)
                    || !home && !(stock != null && "minecraft:the_nether".equals(str(obj, "basisDimension"))))
                throw new IllegalArgumentException();
            var task = tasks.getFirst();
            if (task.pos() != null || task.count() < 1 || !switch (task.kind()) {
                case GATHER_WOOD -> home && "logs".equals(task.target()) && task.count() <= 12;
                case EXPLORE -> task.count() <= 24 && ((home ? "surface" : "seek:Open passages").equals(task.target())
                    || stock != null && LocalObservation.EXITS.equals(task.target())
                    || !home && stock != null && LocalObservation.FOOTING.equals(task.target())
                        && Set.of(4, 8, 12).contains(task.count()));
                case INTERACT_BLOCK -> stock != null && visit == 1 && "nether_portal".equals(task.target()) && task.count() == 1;
                case SLEEP -> stock != null && home && "portable".equals(task.target()) && task.count() == 1;
                default -> false;
            }) throw new IllegalArgumentException();
        }
        return new IncomingPlan(planId, integer(obj, "basisTick"), integer(obj, "basisLife"), str(obj, "basisDimension"),
            integer(obj, "basisVisit"), Set.copyOf(seen), rationale, replace, safeMode, combatStance, descentMethod,
            str(obj, "waitStyle"), goalComplete, List.copyOf(tasks), field, appendIdle, branches, encounter, opening, stock,
            StandingWork.parse(obj.get("intents"), tasks, "diagnostic".equals(planId) || goalComplete), "");
    }

    private static TaskRunner.Task decodeTask(JsonObject task, String id, Boolean safeMode,
                                              String previous, boolean conditional) {
        if (conditional && (!id.equals(str(task, "id")) || !task.keySet().equals(
                Set.of("id", "kind", "target", "count", "x", "y", "z", "dependsOnPrevious"))))
            throw new IllegalArgumentException();
        var kind = TaskRunner.TaskKind.valueOf(str(task, "kind").toUpperCase(Locale.ROOT));
        if (!task.getAsJsonPrimitive("target").isString()) throw new IllegalArgumentException();
        String target = str(task, "target");
        int count = integer(task, "count");
        boolean noPos = task.get("x").isJsonNull() && task.get("y").isJsonNull() && task.get("z").isJsonNull();
        var pos = noPos ? null : new BlockPos(integer(task, "x"), integer(task, "y"), integer(task, "z"));
        boolean depends = flag(task, "dependsOnPrevious");
        if (depends && previous == null || noPos && kind == TaskRunner.TaskKind.NAVIGATE
                || kind == TaskRunner.TaskKind.EYE && "activate".equals(target)
                    && (conditional || noPos || count < 1 || count > 12)
                || kind == TaskRunner.TaskKind.DIG_DOWN && "stronghold".equals(target)
                    && (conditional || !noPos || count < -64 || count > 320)
                || kind == TaskRunner.TaskKind.SEARCH_ROOMS && (conditional && !"portal_room:probe".equals(target) || !noPos || count != 1
                    || !StrongholdRooms.validTarget(target))
                || kind == TaskRunner.TaskKind.CLEAR_BLOCK && (noPos || count != 1)
                || kind == TaskRunner.TaskKind.TRADE && (conditional || FletcherMenu.Budget.parse(target, count) == null)
                || kind == TaskRunner.TaskKind.BARTER && (!"piglin".equals(target) || count < 1 || count > 64))
            throw new IllegalArgumentException();
        return new TaskRunner.Task(id, kind, target, count, pos, safeMode == null || safeMode,
            conditional ? "field" : "model", depends ? previous : null);
    }

    private static int integer(JsonObject o, String key) {
        var n = o.getAsJsonPrimitive(key);
        if (!n.isNumber()) throw new IllegalArgumentException();
        return n.getAsBigDecimal().intValueExact();
    }

    private static boolean flag(JsonObject o, String key) {
        var b = o.getAsJsonPrimitive(key);
        if (!b.isBoolean()) throw new IllegalArgumentException();
        return b.getAsBoolean();
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : "";
    }

    static JsonObject taskJson(TaskRunner.Task t, TaskRunner runner) {
        JsonObject o = new JsonObject();
        o.addProperty("id", t.id());
        o.addProperty("kind", t.kind().name().toLowerCase());
        o.addProperty("target", t.target());
        o.addProperty("count", t.count());
        o.addProperty("source", t.source());
        if (t.kind() == TaskRunner.TaskKind.INTERACT_BLOCK && ChestVisit.requested(t.target())
                && runner.emptyContainer(t.pos())) o.addProperty("knownEmpty", true);
        if (t.prerequisite() != null) o.addProperty("prerequisite", t.prerequisite());
        if (t.pos() != null) {
            JsonArray p = new JsonArray(3);
            p.add(t.pos().getX());
            p.add(t.pos().getY());
            p.add(t.pos().getZ());
            o.add("pos", p);
        }
        return o;
    }

    static void oreSummary(JsonObject env, Perception sight, Vec3d position, Inventory pack, boolean grounded,
                           Predicate<BlockPos> protectedCell, Predicate<BlockPos> available) {
        var feet = BlockPos.ofFloored(position);
        var ores = new JsonObject();
        var deposits = new JsonObject();
        var brief = new OreDeposits(sight, position, grounded, protectedCell);
        for (var kind : Perception.OreKind.values()) {
            String name = kind.name().toLowerCase(Locale.ROOT);
            var nearest = sight.nearestOreTargets(kind, feet, OreDeposits.SAMPLE, null);
            ores.add(name, oreArray(nearest.subList(0, Math.min(3, nearest.size())), feet));
            if (!nearest.isEmpty() && !sight.isDiagnosticRevealOres())
                deposits.add(name, brief.describe(kind, nearest, pack, available));
        }
        env.add("ores", ores);
        if (!deposits.isEmpty()) env.add("oreDeposits", deposits);
    }

    private static JsonArray oreArray(List<BlockPos> list, BlockPos from) {
        JsonArray arr = new JsonArray();
        for (BlockPos bp : list) {
            JsonObject o = new JsonObject();
            o.addProperty("x", bp.getX());
            o.addProperty("y", bp.getY());
            o.addProperty("z", bp.getZ());
            o.addProperty("dist", Math.round(Math.sqrt(bp.getSquaredDistance(from))));
            o.addProperty("heightChange", bp.getY() - from.getY());
            arr.add(o);
        }
        return arr;
    }
}
