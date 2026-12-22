package io.gameharness.survival;

import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import com.google.gson.JsonArray;
import java.time.Instant;
import java.util.UUID;
import net.minecraft.util.math.Vec3d;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.PlayerListEntry;
import net.minecraft.entity.LivingEntity;
import net.minecraft.network.message.MessageType;
import net.minecraft.network.message.SignedMessage;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.text.Text;
import net.minecraft.text.TranslatableTextContent;

/** Main-thread chat for a player-hosted world. Chat packets never become console or Minecraft commands. */
final class WorldChat {
    private static final String REPLY_PREFIX = "↪ ";
    record Reply(int id, int goalRevision, int workRevision, int life, String dimension,
                 ChatDecision decision, String error) {
        boolean matches(int work, int currentLife, String currentDimension) {
            return workRevision == work && life == currentLife && dimension.equals(currentDimension);
        }
    }

    private final ChatInbox inbox = new ChatInbox();
    private final ChatCombat combat = new ChatCombat();
    private final PlayerTasks tasks = new PlayerTasks();
    private final java.util.Map<UUID, SpeakerTrail> sightings = new java.util.LinkedHashMap<>();
    private int nextReplyTick, nextRouteNotice, currentLife = 1;
    private String currentDimension;
    private boolean stop, overloaded;
    boolean needsPublication() { return inbox.dirty(); }

    PlayerTasks.Work active() { return tasks.active(); }
    PlayerTasks.Work overrideFor(String baseGoal) { return tasks.overrideFor(baseGoal); }
    int revision() { return tasks.revision(); }
    boolean stopping() { return stop; }
    private void record(UUID speaker, ChatPlan.Sighting evidence) {
        if (sightings.size() >= 64 && !sightings.containsKey(speaker))
            sightings.remove(sightings.keySet().iterator().next());
        sightings.computeIfAbsent(speaker, ignored -> new SpeakerTrail()).note(evidence);
    }

    /** Called only by the player label renderer. Keep an approximate position, never the displayed text. */
    void label(MinecraftClient client, net.minecraft.client.render.entity.state.PlayerEntityRenderState label, int tick) {
        if (client.world == null || client.player == null || client.currentScreen != null || !MinecraftClient.isHudEnabled()
                || !SpeakerTrail.readable(label.sneaking, label.invisible, label.spectator, label.squaredDistanceToCamera)
                || !(client.world.getEntityById(label.id) instanceof net.minecraft.entity.player.PlayerEntity other)
                || other == client.player || !other.isAlive() || other.isInvisibleTo(client.player) || other.isSneaky()) return;
        // A renderer can submit a label just outside the viewport. Clip its anchor before accepting it.
        var camera = client.gameRenderer.getCamera();
        var pos = new net.minecraft.util.math.Vec3d(label.x, label.y, label.z);
        var delta = pos.add(label.nameLabelPos).add(0, .5, 0).subtract(camera.getPos());
        var point = new org.joml.Vector4f((float) delta.x, (float) delta.y, (float) delta.z, 1);
        point.rotate(new org.joml.Quaternionf(camera.getRotation()).conjugate());
        com.mojang.blaze3d.systems.RenderSystem.getProjectionMatrix().transform(point);
        if (!SpeakerTrail.onScreen(point.x, point.y, point.z, point.w)) return;
        var cell = net.minecraft.util.math.BlockPos.ofFloored(pos);
        record(other.getUuid(), new ChatPlan.Sighting(net.minecraft.util.math.Vec3d.ofBottomCenter(cell), label.id,
            client.world.getRegistryKey().getValue().toString(), tick, false));
    }

    void attacked(LivingEntity mob, int tick) {
        ChatPlan plan = active() == null ? null : active().request.plan();
        if (inbox.first() != null || plan != null && !plan.done() && plan.step().kind().equals("hunt_entity"))
            combat.attack(mob.getId(), mob.getUuid(), Registries.ENTITY_TYPE.getId(mob.getType()).getPath(),
                tick, System.nanoTime(), plan);
    }

    void observe(ClientPlayerEntity player, Perception sight, int tick) {
        String here = player.getWorld().getRegistryKey().getValue().toString();
        sightings.entrySet().removeIf(entry -> !entry.getValue().latest().usable(here, tick)
            || player.networkHandler.getPlayerListEntry(entry.getKey()) == null);
        for (var entity : sight.visibleLiving()) {
            if (entity instanceof net.minecraft.entity.player.PlayerEntity other && other != player
                    && !other.isSpectator() && !other.isInvisibleTo(player) && other.isAlive()) {
                record(other.getUuid(), new ChatPlan.Sighting(other.getPos(), other.getId(), here, tick));
            }
        }
        ChatPlan plan = active() == null ? null : active().request.plan();
        combat.observe(tick, id -> player.getWorld().getEntityById(id) instanceof LivingEntity mob && !mob.isRemoved()
            ? new ChatCombat.Observation(mob.getUuid(), mob.isDead()) : null, plan, inbox.first());
        if (plan != null) {
            plan.trail = sightings.get(plan.speaker);
            plan.observe(plan.trail == null ? null : plan.trail.latest());
            // Reflexes may own the body, but the foreground hunt still gets its sightings.
            if (plan.hunt.started() && !plan.done() && plan.step().kind().equals("hunt_entity")) {
                for (LivingEntity mob : sight.visibleLiving()) {
                    if (mob instanceof net.minecraft.entity.player.PlayerEntity || !mob.isAlive()
                            || mob.isInvisibleTo(player) || mob.squaredDistanceTo(player) >= 28 * 28) continue;
                    if (!Registries.ENTITY_TYPE.getId(mob.getType()).getPath().equals(plan.step().target())) continue;
                    plan.hunt.sighted(mob.getId(), mob.getPos(), tick);
                    break;
                }
            }
        }
    }

    void mined(BlockState state) {
        if (active() == null) return;
        if (state.isIn(BlockTags.LOGS)) tasks.mined(PlayerTasks.Job.LOGS);
        else if (TaskRunner.isStoneBlock(state) || state.isOf(Blocks.BLACKSTONE)) tasks.mined(PlayerTasks.Job.STONE);
    }

    static String addressed(String text, String name, int players) {
        String clean = text.strip();
        Matcher mention = Pattern.compile("^@?" + Pattern.quote(name) + "(?:\\s*[,!:;]\\s*|\\s+|$)",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE).matcher(clean);
        if (mention.find()) clean = clean.substring(mention.end()).strip();
        else if (players != 2 || clean.startsWith("@")) return "";
        return clean.startsWith(REPLY_PREFIX) || clean.startsWith("/") ? "" : clean;
    }

    void receive(Text decorated, SignedMessage signed, GameProfile sender, MessageType.Parameters params, Instant timestamp) {
        MinecraftClient client = MinecraftClient.getInstance();
        var net = client.getNetworkHandler();
        if (stop || client.player == null || net == null || !params.type().matchesKey(MessageType.CHAT)) return;
        String body;
        // An offline LAN host may relay vanilla profileless chat. Use its structured player name
        // and message argument, never parse rendered system messages or the "<name>" prefix.
        if (signed != null && sender != null) {
            if (!signed.getSender().equals(sender.getId())) return;
            body = signed.filterMask().filter(signed.getSignedContent());
        } else {
            PlayerListEntry entry = net.getPlayerListEntry(params.name().getString());
            if (entry == null || !(decorated.getContent() instanceof TranslatableTextContent format)
                    || !format.getKey().equals("chat.type.text") || format.getArgs().length != 2) return;
            sender = entry.getProfile();
            Object content = format.getArgs()[1];
            body = content instanceof Text t ? t.getString() : content instanceof String s ? s : null;
        }
        if (body == null || body.length() > 256 || sender.getId().equals(client.player.getUuid())
                || net.getPlayerListEntry(sender.getId()) == null) return;
        body = addressed(body, client.player.getGameProfile().getName(), net.getPlayerList().size());
        if (!body.isBlank() && !inbox.offer(new ChatInbox.Message(sender.getId(), body, currentLife,
                client.world.getRegistryKey().getValue().toString(), System.nanoTime(),
                client.player.getPos(), client.player.getYaw()))) overloaded = true;
    }

    JsonObject modelMessage(ClientPlayerEntity player, Perception sight, int tick) {
        var request = inbox.snapshot();
        if (request == null) return null;
        UUID speaker = inbox.pending().message().speaker();
        request.addProperty("ownsRequest", active() != null && active().request.ownedBy(speaker));
        var trail = sightings.get(speaker);
        if (trail != null) {
            var last = trail.latest();
            var contact = new JsonObject();
            contact.addProperty("source", last.direct() ? "body" : "label");
            contact.addProperty("ageTicks", tick - last.tick());
            contact.addProperty("distance", Math.round(player.getPos().distanceTo(last.pos()) * 10) / 10.0);
            contact.addProperty("heightDifference", Math.round(last.pos().y - player.getY()));
            request.add("speakerContact", contact);
        }

        // Supply actual registry types for references to nearby mobs. Never forward a name or UUID.
        var creatures = new JsonArray();
        for (var entity : sight.visibleLiving()) {
            if (entity instanceof net.minecraft.entity.player.PlayerEntity || !entity.isAlive() || entity.isInvisibleTo(player)) continue;
            var creature = new JsonObject();
            creature.addProperty("kind", Registries.ENTITY_TYPE.getId(entity.getType()).getPath());
            creature.addProperty("hostile", sight.visibleHostiles().contains(entity));
            creature.addProperty("distance", Math.round(player.distanceTo(entity) * 10) / 10.0);
            creatures.add(creature);
            if (creatures.size() == 16) break;
        }
        request.add("visibleCreatures", creatures);
        return request;
    }

    void tick(ClientPlayerEntity player, int goalRevision, int tick, int life, StrategistBridge strategist,
              boolean safeToSwitch) {
        String here = player.getWorld().getRegistryKey().getValue().toString();
        if (currentLife != life || currentDimension != null && !currentDimension.equals(here)) {
            if (inbox.first() != null) notice(player, "changed");
            inbox.clear();
            sightings.clear();
            tasks.forgetHunts();
            combat.clear();
        }
        currentLife = life;
        currentDimension = here;
        ToIntFunction<PlayerTasks.Job> inventory = job -> job.measure(player);
        handleMessage(player, goalRevision, tick, life, here, strategist, inventory);
        ChatPlan plan = active() == null ? null : active().request.plan();
        if (plan != null && plan.routeNotice && !plan.failed() && !plan.done() && tick >= nextRouteNotice) {
            plan.routeNotice = false;
            nextRouteNotice = tick + 600;
            notice(player, plan.lastSeen == null || tick - plan.seenTick > 160 ? "searching" : "blocked");
        }
        if (plan != null && plan.failed() && safeToSwitch) {
            tasks.cancel(inventory);
            notice(player, switch (plan.failureCode()) {
                case "pickup", "unconfirmed" -> "unconfirmed";
                case "route", "lost", "left" -> "unreachable";
                case "unsafe" -> "unsafe";
                case "hunt_missing", "hunt_lost", "hunt_route" -> plan.failureCode();
                default -> "failed";
            });
            return;
        }
        PlayerTasks.Request finished = tasks.complete(inventory, safeToSwitch);
        if (finished != null) {
            stop = finished.stopAfter();
            if (!finished.onComplete().isBlank()) say(player, finished.onComplete());
        }
    }

    private void handleMessage(ClientPlayerEntity player, int goalRevision, int tick, int life, String here,
                               StrategistBridge strategist, ToIntFunction<PlayerTasks.Job> inventory) {
        if (tick < nextReplyTick) return;
        if (overloaded) {
            overloaded = false;
            notice(player, "busy");
        }
        var msg = inbox.first();
        if (msg == null) return;
        long now = System.nanoTime();
        if (msg.life() != life || !here.equals(msg.dimension()) || player.networkHandler.getPlayerListEntry(msg.speaker()) == null) {
            reject(player, "changed", tick);
            return;
        }
        if (strategist == null || inbox.expired(now)) {
            reject(player, strategist == null ? "offline" : "timeout", tick);
            return;
        }
        var turn = inbox.dispatch(revision(), now);
        Reply reply = strategist.pollChatReply();
        if (reply == null || reply.id() != turn.id()) return;
        if (reply.goalRevision() != goalRevision || reply.life() != life || !here.equals(reply.dimension())) {
            reject(player, "changed", tick);
        } else if (reply.error() != null) {
            // Provider failure is independent of task progress. Don't hide it behind a stale-plan warning.
            reject(player, reply.error(), tick);
        } else if (!reply.matches(revision(), life, here)) {
            // Only refresh if the original task finished naturally. Never retarget a delayed cancellation.
            if (reply.decision().action() != ChatDecision.Action.CANCEL
                    && reply.decision().action() != ChatDecision.Action.REPLACE && inbox.refresh(revision(), now)) return;
            reject(player, "changed", tick);
        } else {
            var decision = reply.decision();
            String failure = apply(tasks, msg.speaker(), decision, inventory);
            if (failure != null) {
                reject(player, failure, tick);
                return;
            }
            if (decision.action() == ChatDecision.Action.PLAN || decision.action() == ChatDecision.Action.REPLACE) {
                ChatPlan assigned = active().request.plan();
                ChatStep first = decision.steps().getFirst();
                if (first.kind().equals("hunt_entity") && (!assigned.hunt.started() || first.bearing() != null))
                    assigned.hunt.start(first.pos() == null ? msg.position() : Vec3d.ofBottomCenter(first.pos()),
                            msg.yaw(), first.bearing());
                combat.assigned(assigned, msg.received());
            }
            say(player, decision.reply());
            inbox.finish(decision.reply());
            nextReplyTick = tick + 5;
        }
    }

    /** Dispatch a validated action. Only the local client can bind an order to a recipient. */
    static String apply(PlayerTasks tasks, UUID speaker, ChatDecision decision, ToIntFunction<PlayerTasks.Job> inventory) {
        return switch (decision.action()) {
            case SAY -> null;
            case CANCEL -> {
                if (tasks.active() == null || !tasks.active().request.ownedBy(speaker)) yield "no_request";
                tasks.cancel(inventory);
                yield null;
            }
            case REPLACE -> tasks.replaceCurrent(decision.request(speaker), inventory) ? null : "no_request";
            case ASSIGN, PLAN -> tasks.add(decision.request(speaker), inventory) ? null : "busy";
        };
    }

    private void reject(ClientPlayerEntity player, String reason, int tick) {
        inbox.finish(null);
        notice(player, reason);
        nextReplyTick = tick + 10;
    }

    private static void notice(ClientPlayerEntity player, String reason) {
        // Technical delivery status is distinct from the partner's model-authored conversation.
        say(player, "[GameHarness] " + Text.translatable("gameharness.chat." + reason).getString());
    }

    private static void say(ClientPlayerEntity player, String body) {
        if (ChatDecision.validLine(body)) player.networkHandler.sendChatMessage(REPLY_PREFIX + body);
    }
}
