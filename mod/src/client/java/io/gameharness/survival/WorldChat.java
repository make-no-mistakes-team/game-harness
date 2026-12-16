package io.gameharness.survival;

import com.google.gson.JsonObject;
import com.mojang.authlib.GameProfile;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.UUID;
import java.util.function.ToIntFunction;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.PlayerListEntry;
import net.minecraft.network.message.MessageType;
import net.minecraft.network.message.SignedMessage;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.text.Text;
import net.minecraft.text.TranslatableTextContent;

/** Main-thread chat for a player-hosted world. Chat packets never become console or Minecraft commands. */
final class WorldChat {
    private static final String REPLY_PREFIX = "↪ ";
    private static final Pattern CYRILLIC = Pattern.compile("\\p{IsCyrillic}");
    record Message(int id, UUID speaker, String text, boolean ru, int workRevision, int life, String dimension) {}
    record Reply(int id, int goalRevision, int workRevision, int life, String dimension, ChatIntent intent, String text) {
        boolean matches(int work, int currentLife, String currentDimension) {
            return workRevision == work && life == currentLife && dimension.equals(currentDimension);
        }
    }

    private final ArrayDeque<Message> inbox = new ArrayDeque<>();
    private final PlayerTasks tasks = new PlayerTasks();
    private int sequence, nextReplyTick, currentLife = 1;
    private Message waiting;
    private long waitStarted;
    private int waitingWork, waitingLife;
    private String waitingDimension;
    private Message previous;
    private String previousReply;
    private boolean stop;

    PlayerTasks.Work active() { return tasks.active(); }
    int revision() { return tasks.revision(); }
    boolean stopping() { return stop; }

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
        if (!body.isBlank()) enqueue(inbox, new Message(++sequence, sender.getId(), body, CYRILLIC.matcher(body).find(), revision(), currentLife, client.world.getRegistryKey().getValue().toString()), waiting);
    }

    void baseChanged(ClientPlayerEntity player) {
        if (tasks.active() != null) {
            say(player, tasks.active().request.russian() ? "Цель изменена в панели, перехожу к ней." : "Switching to the goal set in the panel.");
        }
        tasks.clear();
        inbox.clear();
        waiting = previous = null;
    }

    JsonObject modelMessage() {
        if (waiting == null) return null;
        JsonObject obj = new JsonObject();
        obj.addProperty("id", waiting.id());
        obj.addProperty("text", waiting.text());
        obj.addProperty("workRevision", waitingWork);
        obj.addProperty("life", waitingLife);
        obj.addProperty("dimension", waitingDimension);
        if (previous != null && previous.speaker().equals(waiting.speaker())) {
            obj.addProperty("previousMessage", previous.text());
            obj.addProperty("previousReply", previousReply);
        }
        return obj;
    }

    void tick(ClientPlayerEntity player, String goal, int goalRevision, int tick, int life, StrategistBridge strategist,
              boolean safeToSwitch) {
        currentLife = life;
        ToIntFunction<PlayerTasks.Job> inventory = job -> job.measure(player);
        handleMessage(player, goal, goalRevision, tick, life, strategist, inventory);
        PlayerTasks.Request finished = tasks.complete(inventory, safeToSwitch);
        if (finished != null) {
            boolean ru = finished.russian();
            stop = finished.stopAfter();
            say(player, (ru ? "Готово («" : "Finished (") + finished.label(ru) + (ru ? "»). " : "). ")
                + (stop ? (ru ? "Останавливаюсь." : "Stopping here.") : nextGoal(goal, ru)));
        }
    }

    private void handleMessage(ClientPlayerEntity player, String goal, int goalRevision, int tick, int life, StrategistBridge strategist,
                               ToIntFunction<PlayerTasks.Job> inventory) {
        Message msg = nextMessage(inbox);
        if (msg == null) return;
        ChatIntent intent = ChatIntent.parse(msg.text());
        if (intent == null && tick < nextReplyTick) return;
        String answer = null;
        if (intent == null && strategist != null) {
            if (waiting == null) {
                waiting = msg;
                waitStarted = System.nanoTime();
                waitingWork = msg.workRevision();
                waitingLife = msg.life();
                waitingDimension = msg.dimension();
            }
            Reply reply = strategist.pollChatReply();
            if (reply != null && reply.id() == msg.id() && reply.goalRevision() == goalRevision) {
                boolean current = reply.matches(revision(), life, player.getWorld().getRegistryKey().getValue().toString());
                intent = current ? reply.intent() : null;
                answer = current ? reply.text() : msg.ru() ? "Ситуация изменилась, оставляю текущую задачу." : "The situation changed. Keeping the current task.";
            } else if (System.nanoTime() - waitStarted < 90_000_000_000L) {
                return;
            }
        }
        if (intent != null) answer = act(intent, msg.ru(), goal, inventory);
        if (answer == null || answer.isBlank()) answer = help(msg.ru());
        say(player, answer);
        inbox.remove(msg);
        previous = msg;
        previousReply = answer;
        if (waiting == msg) waiting = null;
        nextReplyTick = tick + 20;
    }

    static boolean enqueue(ArrayDeque<Message> inbox, Message incoming, Message waiting) {
        ChatIntent intent = ChatIntent.parse(incoming.text());
        boolean cancel = intent != null && intent.action() == ChatIntent.Action.CANCEL;
        if (inbox.size() >= 8) {
            if (!cancel) return false;
            // Preserve a model question already in flight; evict the newest unprocessed entry.
            var queued = inbox.descendingIterator();
            while (queued.hasNext()) {
                if (queued.next() != waiting) { queued.remove(); break; }
            }
        }
        if (cancel) inbox.addFirst(incoming);
        else inbox.addLast(incoming);
        return true;
    }

    static Message nextMessage(ArrayDeque<Message> inbox) {
        for (Message message : inbox) {
            ChatIntent local = ChatIntent.parse(message.text());
            if (local != null) return message;
        }
        return inbox.peek();
    }

    private String nextGoal(String goal, boolean ru) {
        PlayerTasks.Work work = active();
        String label = work == null ? PlayerTasks.Job.sessionLabel(goal, ru) : work.request.label(ru);
        return (ru ? "Возвращаюсь к задаче «" : "Back to ") + label + (ru ? "»." : ".");
    }

    private String act(ChatIntent intent, boolean ru, String goal, ToIntFunction<PlayerTasks.Job> inventory) {
        String base = PlayerTasks.Job.sessionLabel(goal, ru);
        return switch (intent.action()) {
            case HELLO -> ru ? "Привет! Чем помочь?" : "Hi! What can I help with?";
            case THANKS -> ru ? "Пожалуйста!" : "You’re welcome!";
            case STATUS -> active() == null ? (ru ? "Моя цель — " : "My goal is ") + base + "."
                : (ru ? "Сейчас выполняю «" : "Working on ") + active().request.label(ru)
                    + (ru ? "». Основная цель — " : ". My main goal is ") + base + ".";
            case HELP -> help(ru);
            case CANCEL -> {
                if (active() == null) yield ru ? "Активных просьб нет." : "There's no active player request.";
                tasks.cancel(inventory);
                yield (ru ? "Отменено. " : "Cancelled. ") + nextGoal(goal, ru);
            }
            case ASSIGN -> {
                var request = new PlayerTasks.Request(intent.job(), intent.count(), intent.stopAfter(), ru);
                if (!tasks.add(request, inventory)) yield ru ? "Список просьб полон." : "The request list is full.";
                yield (ru ? "Беру задачу «" : "Taking on ") + request.label(ru) + (ru ? "». " : ". ")
                    + (request.stopAfter() ? (ru ? "Когда закончу, остановлюсь." : "I'll stop after that.")
                        : (ru ? "Потом продолжу прежнюю задачу." : "I'll resume my previous task afterwards."));
            }
        };
    }

    private static String help(boolean ru) {
        return ru ? "Попробуй «сруби 4 бревна», «добудь камень, потом остановись», «что делаешь?» или «отмени просьбу»."
            : "Try “chop 4 logs”, “mine stone then stop”, “what are you doing?” or “cancel request”.";
    }

    private static void say(ClientPlayerEntity player, String body) {
        String text = body.replaceAll("[\\p{Cc}\\p{Cf}§]", " ").replaceAll("\\s+", " ").strip();
        if (text.isEmpty() || text.startsWith("/")) return;
        if (text.length() > 240) text = text.substring(0, Character.isHighSurrogate(text.charAt(238)) ? 238 : 239) + "…";
        player.networkHandler.sendChatMessage(REPLY_PREFIX + text);
    }
}
