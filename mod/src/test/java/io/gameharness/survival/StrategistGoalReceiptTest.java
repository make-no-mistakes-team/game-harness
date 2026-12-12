package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class StrategistGoalReceiptTest {
    @TempDir Path directory;

    private void writePlan(String id, String goal, int revision) throws Exception {
        var plan = new JsonObject();
        plan.addProperty("run", directory.getFileName().toString());
        plan.addProperty("planId", id);
        plan.addProperty("goal", goal);
        plan.addProperty("goalRevision", revision);
        plan.addProperty("basisLife", 1);
        plan.addProperty("basisTick", 30);
        plan.addProperty("basisDimension", "minecraft:overworld");
        plan.addProperty("rationale", "Gather nearby timber.");
        var task = new JsonObject();
        task.addProperty("kind", "gather_wood");
        task.addProperty("target", "logs");
        task.addProperty("count", 4);
        var tasks = new JsonArray(); tasks.add(task); plan.add("tasks", tasks);
        Files.writeString(directory.resolve("strategist/plan.json"), plan.toString());
    }

    private StrategistBridge.IncomingPlan applied(StrategistBridge bridge, long tick) throws Exception {
        long deadline = System.nanoTime() + 3_000_000_000L;
        while (System.nanoTime() < deadline) {
            var plan = bridge.pollNewPlan(tick, 1, "minecraft:overworld", 0);
            if (plan != null) return plan;
            Thread.sleep(10);
        }
        fail("The ordinary file exchange did not publish the requested plan");
        return null;
    }

    @Test
    void aGoalChangePreservesTheAppliedReceiptUntilAnotherPlanIsApplied() throws Exception {
        Files.createDirectory(directory.resolve("strategist"));
        var bridge = StrategistBridge.open(directory, "diamond");
        assertNotNull(bridge);
        try {
            writePlan("first", "diamond", 0);
            assertEquals("first", applied(bridge, 44).planId());
            bridge.setGoal("iron_pickaxe", 1);
            assertEquals("first", bridge.lastAppliedPlanId());
            assertEquals("Gather nearby timber.", bridge.lastAppliedRationale());
            var tick = StrategistBridge.class.getDeclaredField("lastAppliedTick");
            tick.setAccessible(true);
            assertEquals(44L, tick.getLong(bridge));
            assertNull(bridge.pollNewPlan(45, 1, "minecraft:overworld", 0));
            writePlan("second", "iron_pickaxe", 1);
            assertEquals("second", applied(bridge, 59).planId());
            assertEquals("second", bridge.lastAppliedPlanId());
            assertEquals(59L, tick.getLong(bridge));
        } finally { bridge.close(); }
    }
}
