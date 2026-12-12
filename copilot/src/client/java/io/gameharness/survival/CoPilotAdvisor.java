package io.gameharness.survival;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.client.MinecraftClient;
import net.minecraft.registry.Registries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static io.gameharness.survival.CoPilotPlan.Work;

/** One asynchronous planner per delegation. Only skills still feasible in the current world are accepted. */
final class CoPilotAdvisor implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger("CoPilot");
    private static final Gson JSON = new Gson();
    private final String model = System.getProperty("gh.copilot.model", "");
    private final ExecutorService io = Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("copilot-advice").factory());
    private final AtomicReference<JsonObject> response = new AtomicReference<>();
    private volatile Process worker;
    private volatile boolean closed;
    private BufferedReader replies;
    private BufferedWriter requests;
    private boolean busy;
    private int nextRequest;
    private int submitted;
    private int decisions;
    private int sent;
    private boolean offline;
    private String previous;
    private String basis;
    private Work selected;
    private String tip;

    Work choose(MinecraftClient client, Work goal, String movement, List<Work> options, Map<Work, Double> nearby, int tick) {
        Work first = options.getFirst();
        if (model.isBlank() || closed) return first;
        var player = client.player;
        var held = Registries.ITEM.getId(player.getMainHandStack().getItem()).getPath();
        var inventory = GuiHands.inventoryCounts(player);
        String context = first + ":" + inventory + ":" + held;
        String observation = context + movement + nearby.keySet() + player.getBlockPos() + player.getHorizontalFacing();
        if (!context.equals(basis)) selected = null;
        var answer = response.getAndSet(null);
        if (answer != null) {
            busy = false;
            if (!answer.has("retry") && (!answer.has("action") || !answer.has("message"))) {
                CoPilotClient.say(client, "Модель недоступна. Продолжу локально.");
                close();
                return first;
            }
            if (answer.has("retry")) {
                nextRequest = tick + 20 * answer.get("retry").getAsInt();
                if (!offline) CoPilotClient.say(client, answer.has("quota") && answer.get("quota").getAsBoolean()
                    ? "Лимит модели исчерпан. Помогаю локально, подключусь при восстановлении доступа."
                    : "Модель не ответила. Пока помогаю локально.");
                offline = true;
                LOG.info("Model unavailable, HTTP status {}, retry delay {}s",
                    answer.has("status") ? answer.get("status") : "unknown", answer.get("retry"));
            } else if (context.equals(basis) && tick - submitted < 500) {
                String choice = answer.get("action").getAsString();
                selected = options.stream().filter(work -> work.id().equals(choice)).findFirst().orElse(null);
                if (selected != null) {
                    decisions++;
                    if (offline) CoPilotClient.say(client, "Модель снова на связи.");
                    offline = false;
                    tip = answer.get("message").getAsString().strip();
                    LOG.info("Model selected {} at tick {}", selected.id(), tick);
                }
            }
        }
        if (!busy && tick >= nextRequest && (sent == 0 || offline ||
                !observation.equals(previous) && (options.size() > 1 || !context.equals(basis)))) {
            var state = new JsonObject();
            state.addProperty("goal", goal.id());
            state.addProperty("held", held);
            state.addProperty("movement", movement);
            state.addProperty("heading", player.getHorizontalFacing().asString());
            state.addProperty("health", player.getHealth());
            state.addProperty("hunger", player.getHungerManager().getFoodLevel());
            state.addProperty("depth", player.getBlockY());
            state.add("inventory", JSON.toJsonTree(inventory));
            var visible = new JsonObject();
            nearby.forEach((work, distance) -> visible.addProperty(work.id(), Math.round(distance)));
            state.add("nearby", visible);
            state.add("options", JSON.toJsonTree(options.stream().map(Work::id).toList()));
            state.addProperty("preferred", first.id());
            busy = true;
            previous = observation;
            submitted = tick;
            nextRequest = tick + 240;
            basis = context;
            sent++;
            io.execute(() -> exchange(state.toString()));
        }
        return selected != null && options.contains(selected) ? selected : first;
    }

    String takeTip() {
        String value = tip;
        tip = null;
        return value;
    }

    private void exchange(String state) {
        try {
            if (closed) return;
            if (worker == null) {
                String script = System.getProperty("gh.copilot.worker");
                var process = new ProcessBuilder("bun", script, model).redirectError(ProcessBuilder.Redirect.DISCARD).start();
                worker = process;
                if (closed) { process.destroy(); return; }
                replies = process.inputReader(StandardCharsets.UTF_8);
                requests = process.outputWriter(StandardCharsets.UTF_8);
                if (!read().get("ready").getAsBoolean()) throw new IOException("Model unavailable");
                LOG.info("Co-Pilot connected to {}", model);
            }
            requests.write(state);
            requests.newLine();
            requests.flush();
            response.set(read());
        } catch (IOException | RuntimeException e) {
            var failed = new JsonObject();
            failed.addProperty("failed", true);
            response.set(failed);
        }
    }

    private JsonObject read() throws IOException {
        String raw = replies.readLine();
        if (raw == null || raw.length() > 2000) throw new IOException("Missing response");
        return JsonParser.parseString(raw).getAsJsonObject();
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (worker != null) worker.destroy();
        io.shutdown();
        if (!model.isBlank()) LOG.info("Co-Pilot submitted {} observations, accepted {} model decisions", sent, decisions);
    }
}
