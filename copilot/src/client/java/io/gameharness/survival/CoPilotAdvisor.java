package io.gameharness.survival;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/** One asynchronous planner per delegation. Only skills still feasible in the current world are accepted. */
final class CoPilotAdvisor implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger("CoPilot");
    private static final Gson JSON = new com.google.gson.GsonBuilder().serializeNulls().create();
    private final String model = System.getProperty("gh.copilot.model", "");
    private final ExecutorService io = Executors.newSingleThreadExecutor(
        Thread.ofPlatform().daemon().name("copilot-advice").factory());
    private final AtomicReference<JsonObject> response = new AtomicReference<>();
    private volatile Process worker;
    private volatile boolean closed;
    private BufferedReader replies;
    private BufferedWriter requests;
    private CoPilotPlan.Basis pending;
    private int nextRequest;
    private int decisions, sent;
    private boolean offline;

    boolean enabled() { return !model.isBlank() && !closed; }
    boolean offline() { return offline; }
    boolean ready(int tick) { return enabled() && pending == null && tick >= nextRequest; }

    void submit(JsonObject observation, CoPilotPlan.Basis basis) {
        if (!ready(basis.tick())) return;
        pending = basis;
        sent++;
        nextRequest = basis.tick() + 60;
        String line = JSON.toJson(observation);
        io.execute(() -> exchange(line));
    }

    record Proposal(CoPilotPlan plan, CoPilotPlan.Basis basis) {}
    Proposal poll(int tick) {
        var answer = response.getAndSet(null);
        if (answer == null || pending == null) return null;
        var basis = pending;
        pending = null;
        if (answer.has("rejected")) {
            offline = false;
            LOG.warn("Model returned an ungrounded or malformed proposal, rechecking the scene");
            nextRequest = tick + 80;
            return null;
        }
        if (answer.has("failed") || answer.has("retry")) {
            offline = true;
            int seconds = answer.has("retry") ? Math.clamp(answer.get("retry").getAsInt(), 5, 600) : 30;
            nextRequest = tick + 20 * seconds;
            LOG.warn("Model unavailable, HTTP status {}, retry delay {}s",
                answer.has("status") ? answer.get("status") : "unknown", seconds);
            return null;
        }
        try {
            var proposal = CoPilotPlan.parse(answer, basis.witnessed());
            offline = false;
            return new Proposal(proposal, basis);
        } catch (RuntimeException invalid) {
            LOG.warn("Rejected malformed mouse plan");
            nextRequest = tick + 80;
            return null;
        }
    }

    void accepted() { decisions++; }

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
            if (worker != null) worker.destroy();
            worker = null;
            var failed = new JsonObject();
            failed.addProperty("failed", true);
            response.set(failed);
        }
    }

    private JsonObject read() throws IOException {
        String raw = replies.readLine();
        if (raw == null || raw.length() > 4096) throw new IOException("Missing response");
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
