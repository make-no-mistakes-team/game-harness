package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** Fresh work faces and bounded landmarks from first-hit pillar and cage observations. */
final class TowerSight {
    enum Kind { OBSIDIAN, BARS }
    record Face(BlockPos pos, Direction outward, int tick) {}
    private final Map<BlockPos, Face> faces = new LinkedHashMap<>();
    private final Map<BlockPos, Face> bars = new LinkedHashMap<>();
    private final Map<BlockPos, Face> landmarks = new LinkedHashMap<>();
    private int tick;

    void observe(MinecraftClient client, int now, double range) {
        expire(now);
        if (now % 4 != 0 || client.player == null || client.world == null) return;
        var player = client.player;
        Vec3d eye = player.getEyePos(), forward = player.getRotationVec(1);
        // Level and upward rays can find the side of a tall pillar without seeing its top.
        // The gaze check still excludes a structure behind the current camera.
        for (int yaw : new int[]{-48, -32, -16, 0, 16, 32, 48}) {
            for (float pitch : new float[]{player.getPitch() - 30, player.getPitch() - 15, player.getPitch(),
                    player.getPitch() + 15, player.getPitch() + 30, 0, -20, -40, -60}) {
                if (pitch < -85 || pitch > 85) continue;
                Vec3d direction = Vec3d.fromPolar(pitch, player.getYaw() + yaw);
                if (direction.dotProduct(forward) < .15) continue;
                var hit = client.world.raycast(new RaycastContext(eye, eye.add(direction.multiply(Math.min(40, range))),
                        RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.ANY, player));
                if (hit.getType() != HitResult.Type.BLOCK) continue;
                var state = client.world.getBlockState(hit.getBlockPos());
                if (state.isOf(Blocks.OBSIDIAN)) note(Kind.OBSIDIAN, hit.getBlockPos(), hit.getSide(), now);
                else if (state.isOf(Blocks.IRON_BARS)) note(Kind.BARS, hit.getBlockPos(), hit.getSide(), now);
            }
        }
    }

    void note(Kind kind, BlockPos position, Direction outward, int now) {
        if (kind == Kind.OBSIDIAN && outward.getAxis().isVertical()) return;
        var memory = kind == Kind.OBSIDIAN ? faces : bars;
        BlockPos pos = position.toImmutable();
        memory.remove(pos);
        memory.put(pos, new Face(pos, outward, now));
        rememberLandmark(new Face(pos, outward, now));
        int bound = kind == Kind.OBSIDIAN ? 24 : 32;
        while (memory.size() > bound) memory.remove(memory.keySet().iterator().next());
    }

    void expire(int now) {
        if (now < tick) clear();
        tick = now;
        faces.values().removeIf(face -> now < face.tick || now - face.tick > 200);
        bars.values().removeIf(face -> now < face.tick || now - face.tick > 200);
    }

    private void rememberLandmark(Face seen) {
        // A cluster is a witnessed structure, not an inferred crystal or tower centre.
        BlockPos key = landmarks.keySet().stream()
                .filter(p -> horizontalSq(p, seen.pos) <= 100)
                .min(java.util.Comparator.comparingDouble(p -> horizontalSq(p, seen.pos))).orElse(null);
        Face old = key == null ? null : landmarks.remove(key);
        Face highest = old != null && old.pos.getY() > seen.pos.getY() ? old : seen;
        landmarks.put(key == null ? seen.pos : key, highest);
        while (landmarks.size() > 24) landmarks.remove(landmarks.keySet().iterator().next());
    }

    private static double horizontalSq(BlockPos a, BlockPos b) {
        double x = a.getX() - b.getX(), z = a.getZ() - b.getZ();
        return x * x + z * z;
    }

    void clear() { faces.clear(); bars.clear(); landmarks.clear(); }
    List<Face> faces() { return List.copyOf(faces.values()); }
    List<BlockPos> bars() { return List.copyOf(bars.keySet()); }
    List<Face> landmarks() { return List.copyOf(landmarks.values()); }

    JsonObject snapshot() {
        JsonObject out = new JsonObject();
        out.add("pillarFaces", records(faces));
        out.add("cageBars", records(bars));
        out.add("towerLandmarks", records(landmarks));
        return out;
    }

    private JsonArray records(Map<BlockPos, Face> observations) {
        JsonArray out = new JsonArray();
        for (var face : observations.values()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("x", face.pos.getX());
            entry.addProperty("y", face.pos.getY());
            entry.addProperty("z", face.pos.getZ());
            entry.addProperty("outward", face.outward.asString());
            entry.addProperty("ageTicks", Math.max(0, tick - face.tick));
            out.add(entry);
        }
        return out;
    }
}
