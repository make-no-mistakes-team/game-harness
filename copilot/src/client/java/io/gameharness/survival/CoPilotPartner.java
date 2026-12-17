package io.gameharness.survival;

import com.google.gson.Gson;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.ingame.CraftingScreen;
import net.minecraft.client.gui.screen.ingame.FurnaceScreen;
import net.minecraft.client.gui.screen.ingame.InventoryScreen;
import net.minecraft.registry.Registries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static io.gameharness.survival.CoPilotPlan.Step;

/** Owns one world and one life. The human controls movement. The model proposes, the live client verifies. */
final class CoPilotPartner implements AutoCloseable {
    private static final Gson JSON = new Gson();
    private static final Logger LOG = LoggerFactory.getLogger("CoPilot");
    private final MinecraftClient client;
    private final Motor motor;
    private final Perception sight;
    private final CoPilotScene scene;
    private final CoPilotTerrain terrain;
    private final CoPilotCamera camera;
    private final CoPilotBlocks blocks;
    private final CoPilotCrafting crafting;
    private final CoPilotSurvival survival;
    private final String objective;
    private final ArrayDeque<String> recent = new ArrayDeque<>();
    private final ArrayDeque<Step> steps = new ArrayDeque<>();
    private final CoPilotDialogue dialogue = new CoPilotDialogue();
    private CoPilotAdvisor advisor;
    private Map<String, Integer> inventory = Map.of();
    private String intent = "", status = "idle", screen = "world", equipment = "", reason = "delegated";
    private int tick, revision, stepSince, nextReview, lastSlot = -1, humanSlotUntil;
    private boolean offline, emergency, suspended = true, autoPlacing;
    private final CoPilotProgress progress = new CoPilotProgress();
    private int firstObservation, lastRequest, lastDiscovery, recentLooks, stockChangedAt;
    private boolean risk;
    private Set<String> nearby = Set.of();
    private int slot() { return client.player.getInventory().selectedSlot; }

    CoPilotPartner(MinecraftClient client, Motor motor, Perception sight) {
        this.client = client;
        this.motor = motor;
        this.sight = sight;
        objective = System.getProperty("gh.copilot.goal", "survival").strip();
        scene = new CoPilotScene(client, sight);
        terrain = new CoPilotTerrain(client, sight);
        camera = new CoPilotCamera(client, motor, sight);
        blocks = new CoPilotBlocks(client, sight, motor, camera, scene);
        crafting = new CoPilotCrafting(client);
        survival = new CoPilotSurvival(client, motor, sight, camera);
    }

    private void relinquishStep() {
        blocks.reset();
        progress.reset();
        survival.interrupt();
        crafting.interrupt();
        autoPlacing = false;
        equipment = "";
        stepSince = tick;
        status = "idle";
        revision++;
    }

    void suspend() {
        if (suspended) return;
        suspended = true;
        if (!steps.isEmpty()) remember("interrupted " + steps.getFirst().label());
        steps.clear();
        relinquishStep();
        camera.reset();
        advisor.close();
        advisor = null;
        dialogue.hide();
        lastSlot = -1;
        emergency = false;
        offline = false;
        reason = "control_resumed_recheck_world";
    }

    @Override public void close() {
        suspend();
        crafting.close();
        sight.close();
    }

    void renderFrame() {
        if (suspended) return;
        if (client.currentScreen == null) camera.steerFrame();
        else crafting.frame();
    }

    boolean miningTargetUnderCursor() { return !suspended && blocks.underCursor(); }
    boolean holdingUse() { return !suspended && survival.holdingUse(); }
    String screenMessage() { return dialogue.banner(tick, screen); }

    void tick(int now) {
        tick = now;
        if (suspended) {
            suspended = false;
            sight.resetForLife();
            motor.resetForLife();
            advisor = new CoPilotAdvisor();
            if (!advisor.enabled()) CoPilotClient.status(client, "copilot.local");
            nextReview = tick;
            firstObservation = tick;
            scene.refresh();
        }
        motor.beginTick(tick);
        blocks.disarm();
        String actual = client.currentScreen == null ? "world" : client.currentScreen instanceof InventoryScreen
            ? "inventory" : client.currentScreen instanceof CraftingScreen ? "crafting_table" : "furnace";
        if (!actual.equals(screen)) {
            screen = actual;
            revision++;
            motor.clearAim();
            if (client.currentScreen == null) crafting.screenClosed(tick);
            else survival.interrupt();
            remember("screen " + screen);
            reason = "screen_changed";
        }
        if (client.currentScreen == null) {
            sight.tick(tick);
            scene.update(tick);
        }
        camera.update(tick);
        if (client.currentScreen == null) {
            if (risk != camera.dangerAhead()) {
                risk = camera.dangerAhead();
                if (risk) {
                    revision++;
                    reason = "hazard_on_course";
                    remember(reason);
                }
            }
            if (tick % 10 == 0) observeChanges();
        }
        if (lastSlot >= 0 && lastSlot != slot()) {
            humanSlotUntil = tick + 40;
            remember("human selected " + held());
            reason = "human_slot_change";
            revision++;
        }
        if (tick % 5 == 0 || inventory.isEmpty()) checkInventory();
        var proposal = advisor.poll(tick);
        if (advisor.offline() != offline) {
            offline = advisor.offline();
            CoPilotClient.status(client, offline ? "copilot.unavailable" : "copilot.connected");
        }
        if (proposal != null) consider(proposal);
        boolean urgent = survival.urgent();
        if (urgent != emergency) {
            emergency = urgent;
            revision++;
            reason = urgent ? "immediate_risk" : "risk_changed";
            remember(reason);
        }

        Step step = steps.peek();
        if (urgent && !blocks.committed()) {
            String result = survival.emergency(tick, tick >= humanSlotUntil);
            setStatus("reflex_" + result);
        } else if (step != null) {
            String result = execute(step);
            boolean moreInMenu = "need_close".equals(result) && equipment.isEmpty() && steps.size() > 1
                && steps.stream().skip(1).findFirst().orElseThrow().canContinueIn(screen)
                && client.player.currentScreenHandler.getCursorStack().isEmpty() && !crafting.busy();
            if ("done".equals(result) || moreInMenu) {
                if (step.view()) recentLooks++;
                else recentLooks = 0;
                remember("confirmed " + step.label());
                LOG.info("Confirmed {} at tick {}", step.label(), tick);
                steps.removeFirst();
                relinquishStep();
                reason = steps.isEmpty() ? "plan_completed" : "";
                nextReview = tick + 160;
            } else setStatus(result);
        } else if (client.currentScreen == null) {
            // Inspect briefly, then let the view settle before asking for direction.
            if (camera.moving() || tick - firstObservation < 24 || !advisor.enabled() || advisor.offline())
                camera.survey();
            else motor.clearAim();
        }
        lastSlot = slot();
        if (tick - firstObservation >= 24 && advisor.ready(tick) && !committed() &&
                !status.equals("busy") && !status.equals("selecting") && shouldRequest()) submit();
    }

    private void observeChanges() {
        var visible = scene.landmarks().stream().filter(CoPilotScene.Landmark::visible)
            .map(CoPilotScene.Landmark::kind).collect(Collectors.toUnmodifiableSet());
        Step current = steps.peek();
        if (current != null && (current.view() || status.equals("searching") || status.equals("waiting"))
                && tick - lastDiscovery > 80 && tick - lastRequest > 50 && !nearby.containsAll(visible)) {
            reason = "new_landmarks";
            lastDiscovery = tick;
        }
        nearby = visible;
    }

    private void checkInventory() {
        var next = GuiHands.inventoryCounts(client.player);
        if (next.equals(inventory)) return;
        Set<String> keys = new java.util.TreeSet<>(next.keySet());
        keys.addAll(inventory.keySet());
        for (String id : keys) {
            int change = next.getOrDefault(id, 0) - inventory.getOrDefault(id, 0);
            if (change != 0 && !inventory.isEmpty()) remember("inventory " + id + " " + change);
        }
        inventory = next;
        stockChangedAt = tick;
        recentLooks = 0;
    }

    private boolean committed() {
        return blocks.committed() || crafting.busy() || survival.holdingUse() || blocks.cutting();
    }

    private boolean shouldRequest() {
        if (!reason.isEmpty()) return true;
        if (tick < nextReview) return false;
        reason = "review_progress";
        return true;
    }

    private void setStatus(String result) {
        if (!status.equals(result)) {
            status = result;
            if (status.startsWith("blocked_") || status.startsWith("need_") || status.equals("awaiting_pickup")) {
                // Pickups often settle on the next ticks. Do not send a speculative request at every cut.
                if (status.equals("awaiting_pickup")) nextReview = tick + 38;
                else reason = status;
                remember(status + " " + blocks.focus());
            }
        }
        var focus = scene.find(blocks.focus());
        if (focus != null && !committed() && (status.equals("approaching") || status.equals("checking_memory") ||
                status.equals("observing"))) {
            double distance = client.player.getEyePos().distanceTo(focus.point());
            if (progress.abandoned(focus.id(), distance, tick, camera.moving())) {
                scene.reject(focus.id(), tick);
                remember("changed course away from " + focus.id());
                steps.clear();
                relinquishStep();
                reason = "try_another_approach";
            }
        }
    }

    private String execute(Step step) {
        String action = step.action();
        String target = step.target();
        boolean allow = tick >= humanSlotUntil;
        if (status.equals("blocked_unconfirmed")) return status;
        if (blocks.committed()) {
            String result = blocks.receipt(tick, screen);
            if (!result.equals("done") || !step.gui()) return result;
            // The station opened or was placed. The recipe itself still needs verification.
            blocks.reset();
            scene.refresh();
            autoPlacing = false;
            return "checking_station";
        }
        if (client.currentScreen != null) {
            if (equipment.isEmpty() && !step.canContinueIn(screen)) return "need_close";
            if (!equipment.isEmpty()) crafting.plan("equip", equipment, 1, false, tick);
            else crafting.plan(action, target, step.count(), tableNearby(), tick);
            crafting.tick(tick);
            return crafting.status();
        }

        if (!equipment.isEmpty()) {
            String request = crafting.plan("equip", equipment, 1, false, tick);
            if (!request.equals("done")) return request;
            equipment = "";
            crafting.interrupt();
        }
        String result = switch (action) {
            case "survey", "guide", "inspect" -> blocks.observe(step, tick - stepSince, tick);
            case "clear" -> blocks.clear(step, tick, allow);
            case "mine", "collect" -> blocks.gather(step, tick, allow);
            case "place" -> blocks.place(target, tick, allow);
            case "interact" -> blocks.interact(target, step.ref(), tick);
            case "equip" -> blocks.equip(target, allow);
            case "craft", "smelt" -> workstation(step, allow);
            case "eat", "defend", "hunt", "use" -> survival.act(action, target, tick, allow,
                step.ref().isEmpty() ? -1 : scene.entityId(step.ref()));
            default -> { motor.clearAim(); yield "waiting"; }
        };
        if (result.startsWith("need_inventory:")) {
            equipment = result.substring("need_inventory:".length());
            return crafting.plan("equip", equipment, 1, false, tick);
        }
        return result;
    }

    private boolean tableNearby() {
        var table = blocks.closest("crafting_table");
        return table != null && table.distance() < 9;
    }

    private String workstation(Step step, boolean allow) {
        String result = crafting.plan(step.action(), step.target(), step.count(), tableNearby(), tick);
        if (!result.equals("need_table") && !result.equals("need_furnace")) return result;
        String station = result.equals("need_table") ? "crafting_table" : "furnace";
        if (autoPlacing || blocks.closest(station) == null) {
            if (!autoPlacing && !inventory.containsKey(station)) return result;
            autoPlacing = true;
            return blocks.place(station, tick, allow);
        }
        String interaction = blocks.interact(station, "", tick);
        if (interaction.equals("checking_interaction")) crafting.expectStation(tick);
        return interaction;
    }

    private void consider(CoPilotAdvisor.Proposal response) {
        var basis = response.basis();
        if (!basis.current(tick, revision, screen) || committed()) {
            reason = "state_changed";
            return;
        }
        CoPilotPlan plan = response.plan();
        Step first = plan.steps().getFirst();
        if (!first.ref().isBlank() && scene.find(first.ref()) == null && !scene.inspected(first.ref(), tick)) {
            reason = "landmark_lost";
            return;
        }
        var player = client.player;
        boolean relevant = basis.supportsSpeech(player.getPos(), player.getYaw(), held());
        if (!relevant && !first.view() && !first.gui() && !first.action().equals("wait")) {
            reason = "recheck_route";
            return;
        }
        if (relevant && dialogue.offer(plan, status, screen, tick)) CoPilotClient.say(client, plan.message());
        // A completed gesture can hand its still-open workspace to a compatible new operation.
        if (status.equals("need_close") && client.currentScreen != null &&
                (first.equals(steps.peek()) || !first.canContinueIn(screen)) ||
                first.action().equals("wait") && status.startsWith("need_")) {
            nextReview = tick + 240;
            reason = "";
            return;
        }
        if (!first.equals(steps.peek()) || status.equals("blocked_unconfirmed")
                || status.equals("blocked_screen_changed") && client.currentScreen == null) relinquishStep();
        steps.clear();
        steps.addAll(plan.steps());
        intent = plan.intent();
        reason = "";
        nextReview = tick + 180;
        advisor.accepted();
        LOG.info("Plan {} at tick {} ({} ticks since observation), message shown {}",
            first.label(), tick, tick - basis.tick(), dialogue.shownAt(tick));
    }

    private String held() { return Registries.ITEM.getId(client.player.getMainHandStack().getItem()).getPath(); }

    private void remember(String event) {
        if (recent.size() == 12) recent.removeFirst();
        recent.addLast(tick + " " + event);
    }

    private void submit() {
        var player = client.player;
        var state = new JsonObject();
        state.addProperty("tick", tick);
        state.addProperty("goal", objective.isBlank() ? "survival" : objective.substring(0, Math.min(400, objective.length())));
        state.addProperty("dimension", client.world.getRegistryKey().getValue().toString());
        state.addProperty("health", player.getHealth());
        state.addProperty("hunger", player.getHungerManager().getFoodLevel());
        state.addProperty("held", held());
        state.add("inventory", JSON.toJsonTree(GuiHands.inventoryCounts(player)));
        var hotbar = new com.google.gson.JsonArray();
        for (int i = 0; i < 9; i++) hotbar.add(Registries.ITEM.getId(player.getInventory().getStack(i).getItem()).getPath());
        state.add("hotbar", hotbar);
        var surroundings = scene.snapshot();
        if (client.currentScreen == null) surroundings.add("terrain", terrain.snapshot());
        surroundings.addProperty("completedViewsSinceWork", recentLooks);
        surroundings.addProperty("ticksSinceInventoryChange", tick - stockChangedAt);
        state.add("scene", surroundings);
        state.add("motion", camera.snapshot());
        var vitals = survival.snapshot();
        vitals.add("armor", ArmorKit.describe(player));
        vitals.addProperty("pickaxeTier", TaskRunner.bestPickaxeTier(player));
        vitals.addProperty("scaffolds", TaskRunner.scaffoldCount(player));
        vitals.addProperty("fuelUnits", GuiHands.countFuelUnits(player));
        vitals.addProperty("freeSlots", InventoryTriage.freeSlots(player));
        state.add("survival", vitals);
        state.addProperty("screen", screen);
        state.add("crafting", crafting.snapshot());
        if (steps.isEmpty()) state.add("current", JsonNull.INSTANCE);
        else {
            var current = JSON.toJsonTree(steps.getFirst()).getAsJsonObject();
            current.addProperty("intent", intent);
            current.addProperty("status", status);
            current.add("remaining", JSON.toJsonTree(steps.stream().skip(1).toList()));
            state.add("current", current);
        }
        state.add("recent", JSON.toJsonTree(recent));
        state.addProperty("lastMessage", dialogue.last());
        var bindings = new JsonObject();
        bindings.addProperty("inventory", CoPilotClient.keyName(client.options.inventoryKey));
        state.add("bindings", bindings);
        state.addProperty("reason", reason);
        var ids = scene.landmarks().stream().map(CoPilotScene.Landmark::id).collect(Collectors.toUnmodifiableSet());
        lastRequest = tick;
        advisor.submit(state, new CoPilotPlan.Basis(tick, revision, screen, player.getPos(), player.getYaw(), held(), ids));
        LOG.info("Observation {} at tick {}, {} landmarks, {}", reason, tick, ids.size(), status);
        reason = "";
        nextReview = tick + 220;
    }
}
