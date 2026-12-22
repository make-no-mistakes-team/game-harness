package io.gameharness.survival;

import com.google.gson.JsonObject;
import io.gameharness.survival.ActorJournal.Scope;
import io.gameharness.survival.ActorJournal.Tier;
import java.util.HashMap;
import java.util.Map;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.Item;
import net.minecraft.registry.Registries;
import net.minecraft.util.math.BlockPos;

/** Tick-local projection of existing observations. No additional rays, world
 * lookups or scans of old terrain. Client objects never reach the writer. */
final class ActorObservations {
    private final ActorJournal journal;
    private final ContactHistory contacts;
    private Perception sight;
    private Scope scope, lastPosition;
    private WorkEffort effort;
    private int landmarks, removals, omitted;
    private Body body;
    private int minAir;
    private final Map<Item, Integer> high = new HashMap<>();
    private final Map<Item, Integer> previous = new HashMap<>(), current = new HashMap<>();
    private boolean sampled, stable, baseline;
    private int pickUses;
    private int published;
    private boolean changedWork;

    ActorObservations(ActorJournal journal) {
        this.journal = journal;
        contacts = new ContactHistory((critical, data) ->
            send(critical ? Tier.SAFETY : Tier.ORDINARY, "contact", "visible", data));
    }

    void attach(TaskRunner runner, Perception sight) {
        this.sight = sight;
        runner.receiptObserver = r -> {
            var data = receipt(r);
            effort.addHistory(r.id(), data);
            send(Tier.WORK, "receipt", "execution", data);
        };
        runner.effectObserver = data -> send(Tier.EFFECT, "effect", "execution", data);
        sight.landmarkObserver = this::landmark;
    }

    Scope scope() { return scope; }

    private void send(Tier tier, String kind, String source, JsonObject data) {
        if (tier == Tier.WORK || tier == Tier.EFFECT) changedWork = true;
        journal.publish(scope, tier, kind, source, data);
    }

    // Let a handoff, terminal receipt or stable gain wake the strategist
    // quickly without doing a full assessment on every scan or inventory click.
    boolean due() { return (changedWork || !canAdmit()) && scope.tick() - published >= 5; }

    boolean canAdmit() { return journal.canAdmit(); }

    void terminal(ClientPlayerEntity player, TaskRunner runner, Perception sight) {
        body(Body.from(player, sight.hasIncomingArrow()));
        inventory(player, runner);
    }

    private static double tenth(double value) { return Math.round(value * 10) / 10.0; }

    void begin(ClientPlayerEntity player, int life, int visit, int tick) {
        begin(new Scope(life, player.getWorld().getRegistryKey().getValue().toString(), visit, tick,
            tenth(player.getX()), tenth(player.getY()), tenth(player.getZ())));
    }

    void begin(Scope now) {
        if (scope != null && scope.visit() == now.visit()) {
            scope = now;
            return;
        }
        var data = new JsonObject();
        data.addProperty("reason", scope == null ? "spawn" : scope.life() != now.life() ? "respawn" : "transfer");
        scope = lastPosition = now;
        body = null;
        effort = new WorkEffort(now.tick());
        contacts.reset();
        high.clear();
        previous.clear();
        sampled = stable = baseline = false;
        pickUses = landmarks = removals = omitted = 0;
        send(Tier.VISIT, "visit", "client", data);
    }

    void death(ClientPlayerEntity player) {
        body(Body.from(player, false));
        send(Tier.VISIT, "death", "client", new JsonObject());
    }

    void admission(String planId, OrderLedger.Admission result) {
        var data = new JsonObject();
        data.addProperty("planId", planId);
        data.addProperty("accepted", result.accepted());
        data.addProperty("reason", result.reason());
        data.add("dispositions", StrategistBridge.dispositions(result.dispositions()));
        send(Tier.WORK, "admission", "execution", data);
    }

    static JsonObject receipt(TaskRunner.TaskReceipt r) {
        var data = new JsonObject();
        data.addProperty("id", r.id());
        data.addProperty("kind", r.kind());
        data.addProperty("target", r.target());
        data.addProperty("outcome", r.outcome());
        data.addProperty("detail", r.detail());
        data.addProperty("tick", r.tick());
        if (!r.reasonCode().isEmpty()) data.addProperty("reasonCode", r.reasonCode());
        return data;
    }

    void perceive(ClientPlayerEntity player, Perception sight) {
        body(Body.from(player, sight.hasIncomingArrow()));
        int tick = scope.tick();
        var living = sight.visibleLiving();
        var drops = sight.visibleDrops();
        // Hostiles also occur in visibleLiving. A duplicate id counts once.
        for (int i = 0; i < Math.min(ContactHistory.LIMIT, sight.visibleHostiles().size()); i++)
            living(player, sight.visibleHostiles().get(i), "hostile");
        for (int i = 0; i < Math.min(ContactHistory.LIMIT, living.size()); i++)
            living(player, living.get(i), "living");
        for (int i = 0; i < Math.min(ContactHistory.LIMIT, drops.size()); i++) {
            var drop = drops.get(i);
            if (drop.getStack().isEmpty()) continue;
            contacts.visible(tick, drop.getId(), Registries.ITEM.getId(drop.getStack().getItem()).getPath(),
                "drop", drop.getPos(), player.getPos().distanceTo(drop.getPos()));
        }
        int skipped = living.size() + drops.size() - ContactHistory.LIMIT;
        contacts.endScan(tick, skipped <= 0);
        if (skipped > 0) coverage("contacts", skipped);
    }

    private void living(ClientPlayerEntity player, LivingEntity entity, String type) {
        String subject = FletcherTrade.fletcher(entity) ? "fletcher" : Registries.ENTITY_TYPE.getId(entity.getType()).getPath();
        contacts.visible(scope.tick(), entity.getId(), subject, type, entity.getPos(), player.getPos().distanceTo(entity.getPos()));
    }

    void landmark(BlockPos at, String subject, boolean present) {
        // A wall of masonry can coincide with the first sight of a spawner.
        // Leave room for distinct sites and for observed contradictions.
        if (present ? landmarks >= 32 || landmarks >= 24 && subject.endsWith("_clue") : removals >= 32) {
            omitted++;
            return;
        }
        if (present) landmarks++;
        else removals++;
        var data = new JsonObject();
        data.addProperty("subject", subject);
        data.addProperty("change", present ? "seen" : "removed");
        data.addProperty("x", at.getX());
        data.addProperty("y", at.getY());
        data.addProperty("z", at.getZ());
        send(Tier.ORDINARY, "landmark", "observed", data);
    }

    private void coverage(String subject, int count) {
        var data = new JsonObject();
        data.addProperty("subject", subject);
        data.addProperty("omitted", count);
        send(Tier.ORDINARY, "coverage", "perception", data);
    }

    record Body(double health, int food, int air, boolean fire, boolean lava, boolean falling,
                boolean submerged, boolean incoming) {
        static Body from(ClientPlayerEntity player, boolean incoming) {
            return new Body(tenth(player.getHealth()), player.getHungerManager().getFoodLevel(),
                player.getAir(), player.isOnFire(), player.isInLava(), player.fallDistance > 2.5,
                player.isSubmergedInWater(), incoming);
        }
    }

    void body(Body next) {
        minAir = body == null ? next.air : Math.min(minAir, next.air);
        double loss = body == null ? 0 : tenth(body.health - next.health);
        boolean urgent = body == null || loss > 0 || body.fire != next.fire || body.lava != next.lava
            || body.falling != next.falling || body.incoming != next.incoming
            || body.submerged != next.submerged || (body.air <= 60) != (next.air <= 60);
        if (!urgent && loss == 0 && body.food == next.food && body.air / 20 == next.air / 20) return;
        var data = new JsonObject();
        data.addProperty("health", next.health);
        data.addProperty("food", next.food);
        data.addProperty("air", next.air);
        data.addProperty("minAir", minAir);
        data.addProperty("fire", next.fire);
        data.addProperty("lava", next.lava);
        data.addProperty("falling", next.falling);
        data.addProperty("submerged", next.submerged);
        data.addProperty("incoming", next.incoming);
        data.addProperty("damage", Math.max(0, loss));
        data.addProperty("healed", Math.max(0, -loss));
        send(urgent ? Tier.SAFETY : Tier.ORDINARY, "body", "client", data);
        minAir = next.air;
        body = next;
    }

    static boolean stable(ClientPlayerEntity player, TaskRunner runner) {
        return player.currentScreenHandler == player.playerScreenHandler
            && player.currentScreenHandler.getCursorStack().isEmpty() && runner.inventorySettled();
    }

    /** Recheck this on admission, after the current tick's perception pass. */
    static boolean canStart(ClientPlayerEntity player, TaskRunner runner, Perception sight) {
        return settledLanding(player, runner, sight) && sight.visibleHostiles().isEmpty();
    }

    static boolean settledLanding(ClientPlayerEntity player, TaskRunner runner, Perception sight) {
        return stableBody(player, runner, sight) && sight.occludedHostiles().isEmpty();
    }

    static boolean stableBody(ClientPlayerEntity player, TaskRunner runner, Perception sight) {
        return player != null && player.isAlive() && !player.isRemoved() && player.isOnGround()
            && !player.hasVehicle() && !player.isSleeping() && !player.isUsingItem() && player.hurtTime == 0
            && !player.isOnFire() && !player.isInLava() && !player.isTouchingWater() && !player.isSubmergedInWater()
            && stable(player, runner) && !sight.isCombatFlowActive() && !sight.hasIncomingArrow();
    }

    private boolean inventory(ClientPlayerEntity player, TaskRunner runner) {
        if (!stable(player, runner)) return inventory(null, pickUses);
        int uses = 0;
        current.clear();
        var pack = player.getInventory();
        for (int i = 0; i < pack.size(); i++) {
            var stack = pack.getStack(i);
            if (stack.isEmpty()) continue;
            current.merge(stack.getItem(), stack.getCount(), Integer::sum);
            if (TaskRunner.pickaxeTier(stack.getItem()) > 0)
                uses += Math.max(0, stack.getMaxDamage() - stack.getDamage());
        }
        return inventory(current, uses);
    }

    /** Null denotes unsettled custody. Count from the last stable baseline,
     * so cursor contents cannot create a spend followed by a phantom gain. */
    boolean inventory(Map<Item, Integer> pack, int uses) {
        boolean settled = pack != null;
        boolean changed = settled && !previous.equals(pack);
        if (sampled && settled == stable && !changed && pickUses == uses) return false;
        var delta = new JsonObject();
        boolean gain = false;
        if (settled) {
            for (var entry : pack.entrySet()) {
                Item item = entry.getKey();
                int count = entry.getValue(), amount = count - previous.getOrDefault(item, 0);
                if (baseline && amount != 0) delta.addProperty(Registries.ITEM.getId(item).getPath(), amount);
                if (count > high.getOrDefault(item, 0)) {
                    high.put(item, count);
                    if (baseline && !ProgressMonitor.isBulkMiningByproduct(item)) gain = true;
                }
            }
            for (var entry : previous.entrySet()) {
                if (!pack.containsKey(entry.getKey()))
                    delta.addProperty(Registries.ITEM.getId(entry.getKey()).getPath(), -entry.getValue());
            }
            previous.clear();
            previous.putAll(pack);
        }
        var data = new JsonObject();
        data.addProperty("stable", settled);
        data.addProperty("baseline", settled && !baseline);
        data.add("delta", delta);
        data.addProperty("pickUses", uses);
        send(!sampled || changed || settled != stable ? Tier.EFFECT : Tier.ORDINARY, "inventory", "inventory", data);
        sampled = true;
        baseline |= settled;
        stable = settled;
        pickUses = uses;
        return gain;
    }

    void observeWork(ClientPlayerEntity player, TaskRunner runner, Motor motor, boolean safety, boolean settling) {
        int tick = scope.tick();
        String owner = effort.owner(), workId = effort.workId();
        BlockPos cut = motor.lastBrokenTick() == tick ? motor.lastBrokenBlock() : null;
        var journey = runner.resourceExpedition();
        // A scoped encounter can own a reflex input even before the queue
        // head becomes active. An unrelated defensive tick has no dispatch.
        var dispatched = runner.effortTask(tick);
        var active = safety && dispatched != null ? dispatched : runner.activeTask();
        boolean changed = effort.observe(tick, dispatched, active, safety && dispatched == null, settling,
            player.getBlockPos(), player.isOnGround() || player.hasVehicle(), cut,
            journey == null ? 0 : journey.creditedBlocks(), inventory(player, runner));
        double moved = Math.hypot(scope.x() - lastPosition.x(), scope.z() - lastPosition.z());
        double height = Math.abs(scope.y() - lastPosition.y());
        if (moved >= 3 || height >= 2 || (changed || tick - lastPosition.tick() >= 20) && (moved > 0 || height > 0)) {
            var data = new JsonObject();
            data.addProperty("fromTick", lastPosition.tick());
            data.addProperty("fromX", lastPosition.x());
            data.addProperty("fromY", lastPosition.y());
            data.addProperty("fromZ", lastPosition.z());
            data.addProperty("owner", owner);
            if (workId != null && owner.equals("work")) data.addProperty("workId", workId);
            data.addProperty("grounded", player.isOnGround());
            send(Tier.ORDINARY, "movement", "movement", data);
            lastPosition = scope;
        }
        if (changed) {
            lastPosition = scope;
            send(Tier.WORK, "owner", "execution", effort.snapshot());
        }
        finishScan();
    }

    private void finishScan() {
        if (omitted > 0) coverage("landmarks", omitted);
        omitted = landmarks = removals = 0;
    }

    private void reported(JsonObject point, String subject) {
        if (point == null) return;
        var at = new BlockPos(point.get("x").getAsInt(), point.get("y").getAsInt(), point.get("z").getAsInt());
        sight.reportedResource(at, subject, point, scope.tick());
    }

    // Track the exact assessed representatives only. An ore index entry
    // alone does not establish exposure, and a frame is not spare stock.
    private void rememberReports(JsonObject root) {
        var env = root.getAsJsonObject("environment");
        if (env != null) {
            reported(env.getAsJsonObject("logLead"), "log");
            var deposits = env.getAsJsonObject("oreDeposits");
            if (deposits != null && !sight.isDiagnosticRevealOres()) {
                for (String subject : deposits.keySet()) {
                    for (var entry : deposits.getAsJsonObject(subject).getAsJsonArray("sites")) {
                        var site = entry.getAsJsonObject();
                        var pos = site.getAsJsonArray("pos");
                        var at = new BlockPos(pos.get(0).getAsInt(), pos.get(1).getAsInt(), pos.get(2).getAsInt());
                        sight.reportedResource(at, subject, site, scope.tick());
                    }
                }
            }
        }
        var fluids = root.getAsJsonObject("nearbyFluids");
        if (fluids != null) {
            reported(fluids.getAsJsonObject("nearestStillWater"), "still_water");
            reported(fluids.getAsJsonObject("nearestStillLava"), "still_lava");
        }
        var leads = root.getAsJsonObject("travelLeads");
        if (leads == null) return;
        for (var entry : leads.getAsJsonArray("nearest")) {
            var point = entry.getAsJsonObject();
            String kind = point.get("kind").getAsString();
            switch (kind) {
                case "reserved_obsidian", "obsidian", "gold_ore", "ancient_debris", "lava_sighting",
                     "lava_bank_clue" -> reported(point, kind);
            }
        }
    }

    WorkEffort effort() { return effort; }

    void snapshot(JsonObject root) {
        finishScan();
        if (sight != null) rememberReports(root);
        root.add("effort", effort.snapshot());
        root.add("facts", journal.snapshot());
        published = scope.tick();
        changedWork = false;
    }
}
