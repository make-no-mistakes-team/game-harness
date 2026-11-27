package io.gameharness.bedwars;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.LinkedHashSet;
import net.minecraft.block.BedBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.registry.Registries;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

final class BedWarsTargets {
    private static final int[] BED_RAY_DEPTHS = {3, 5, 8, 12, 17, 23, 30, 38};
    private final LinkedHashSet<BlockPos> beds = new LinkedHashSet<>();
    private final String team;

    BedWarsTargets(String team) { this.team = team; }

    boolean hasSeenBed(BlockPos pos) { return beds.contains(pos); }

    void sampleBeds(MinecraftClient client) {
        var player = client.player;
        Vec3d eye = player.getEyePos();
        double sampleY = BedWarsMotion.floor(player).getY() + 1.16;
        for (int angle = -42; angle <= 42; angle += 2) {
            Vec3d heading = Vec3d.fromPolar(0, player.getYaw() + angle);
            for (int depth : BED_RAY_DEPTHS) {
                double pitch = Math.toDegrees(Math.atan2(eye.y - sampleY, depth));
                if (Math.abs(pitch - player.getPitch()) > 28) continue;
                var hit = BedWarsMotion.sight(client, new Vec3d(eye.x + heading.x * depth, sampleY, eye.z + heading.z * depth));
                if (hit.getType() != HitResult.Type.BLOCK) continue;
                BlockPos pos = hit.getBlockPos();
                var block = client.world.getBlockState(pos).getBlock();
                if (block instanceof BedBlock && !Registries.BLOCK.getId(block).getPath().equals(team + "_bed")) {
                    beds.add(pos);
                    if (beds.size() > 12) beds.removeFirst();
                }
            }
        }
        beds.removeIf(pos -> {
            Vec3d point = bedAim(pos);
            return inView(client, point) && clearSight(client, point)
                && !(client.world.getBlockState(pos).getBlock() instanceof BedBlock);
        });
    }

    JsonArray beds() {
        var result = new JsonArray();
        beds.forEach(pos -> {
            var value = new JsonObject();
            value.addProperty("x", pos.getX()); value.addProperty("y", pos.getY()); value.addProperty("z", pos.getZ());
            result.add(value);
        });
        return result;
    }

    static Vec3d bedAim(BlockPos bed) { return Vec3d.ofCenter(bed).add(0, -.14, 0); }

    static Vec3d opponentAim(PlayerEntity opponent) { return opponent.getBoundingBox().getCenter().add(0, .14, 0); }

    static boolean visibleOpponent(MinecraftClient client, PlayerEntity opponent) {
        if (opponent == client.player || !opponent.isAlive() || opponent.isSpectator()) return false;
        Vec3d point = opponentAim(opponent);
        return inView(client, point) && clearSight(client, point);
    }

    static boolean clearSight(MinecraftClient client, Vec3d point) {
        return BedWarsMotion.sight(client, point).getType() == HitResult.Type.MISS;
    }

    static final class Survey implements BedWarsSkill {
        private int rotated;

        @Override public Result tick(MinecraftClient client, long tick) {
            BedWarsMotion.move(client, false, false, BedWarsMotion.brakingAtLedge(client));
            if (rotated >= 360) return new Result(true, "survey_complete");
            BedWarsMotion.turn(client.player, client.player.getYaw() + 6, 7);
            rotated += 6;
            return null;
        }
    }

    private static boolean inView(MinecraftClient client, Vec3d point) {
        Vec3d delta = point.subtract(client.player.getEyePos());
        if (delta.lengthSquared() > 42 * 42) return false;
        return client.player.getRotationVec(1).dotProduct(delta.normalize()) >= .67;
    }
}
