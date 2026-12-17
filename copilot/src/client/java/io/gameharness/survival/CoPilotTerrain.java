package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.util.function.Function;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;

/** Read-only terrain facts. Neither an observed floor nor an empty cell grants permission to step. */
final class CoPilotTerrain {
    private final MinecraftClient client;
    private final Perception sight;
    private final SafeDescent probe;

    CoPilotTerrain(MinecraftClient client, Perception sight) {
        this.client = client;
        this.sight = sight;
        // scanOverlook uses only Perception and player pose. No motor or GUI capability is supplied.
        this.probe = new SafeDescent(client, null, sight, null);
    }

    JsonObject snapshot() {
        var out = new JsonObject();
        var player = client.player;
        if (player == null || client.world == null) return out;
        var adjacent = new JsonArray();
        for (Direction direction : Direction.Type.HORIZONTAL)
            adjacent.add(neighbor(sight::getObserved, player.getBlockPos(), direction, player.getYaw()));
        out.add("neighbors", adjacent);
        out.add("overlook", overlook(probe.scanOverlook(player, client.world, 0, 0), player.getYaw()));
        return out;
    }

    static JsonObject neighbor(Function<BlockPos, BlockState> observed, BlockPos feet, Direction direction, float yaw) {
        BlockPos at = feet.offset(direction);
        BlockState body = observed.apply(at), head = observed.apply(at.up()),
            floor = observed.apply(at.down()), below = observed.apply(at.down(2)), above = observed.apply(at.up(2));
        var out = new JsonObject();
        out.addProperty("direction", direction.asString());
        out.addProperty("bearing", bearing(direction, yaw));
        out.add("position", vector(at));
        var risks = new JsonArray();
        for (BlockState state : new BlockState[]{body, head, floor, below, above}) {
            String risk = hazard(state);
            if (risk != null && !risks.asList().stream().anyMatch(value -> value.getAsString().equals(risk))) risks.add(risk);
        }
        String terrain = "unknown";
        Integer delta = null;
        BlockState support = null;
        boolean clearance = false;
        if (dry(body) && dry(head)) {
            clearance = true;
            if (Perception.isSolidSupport(floor)) { terrain = "level_ground"; delta = 0; support = floor; }
            else if (dry(floor) && Perception.isSolidSupport(below)) {
                terrain = "one_block_down"; delta = -1; support = below;
            } else if (dry(floor) && dry(below)) terrain = "open_below";
        } else if (Perception.isSolidSupport(body) && dry(head) && dry(above)) {
            terrain = "one_block_up"; delta = 1; support = body; clearance = true;
        } else if ((body != null && !Perception.isPassable(body)) || (head != null && !Perception.isPassable(head))) {
            terrain = "blocked";
        }
        if (!risks.isEmpty()) terrain = "hazard_or_fluid";
        out.addProperty("terrain", terrain);
        out.addProperty("clearanceObserved", clearance);
        out.add("landingHeightDelta", delta == null ? JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(delta));
        if (support == null) out.add("support", JsonNull.INSTANCE);
        else out.addProperty("support", Registries.BLOCK.getId(support.getBlock()).getPath());
        out.add("risks", risks);
        return out;
    }

    static com.google.gson.JsonElement overlook(SafeDescent.Overlook value, float yaw) {
        if (value == null) return JsonNull.INSTANCE;
        var out = new JsonObject();
        out.add("takeoff", vector(value.takeoffPos()));
        out.add("dropColumn", vector(value.dropCol()));
        out.addProperty("direction", value.dropDir().asString());
        out.addProperty("bearing", bearing(value.dropDir(), yaw));
        out.addProperty("depthEstimate", value.dropDepth());
        out.addProperty("floorObserved", value.floorObserved());
        out.add("landingY", value.floorObserved() && value.landingY() != Integer.MIN_VALUE
            ? new com.google.gson.JsonPrimitive(value.landingY()) : JsonNull.INSTANCE);
        out.addProperty("landingSurface", value.landingSurface().wireName());
        out.addProperty("landingLava", value.landingLava());
        out.addProperty("landingHazard", value.landingHazard());
        out.addProperty("landingHostiles", value.landingHostiles());
        if (value.cliffWallDir() == null) out.add("cliffWallDirection", JsonNull.INSTANCE);
        else out.addProperty("cliffWallDirection", value.cliffWallDir().asString());
        out.add("observedShelf", value.steppedShelf() == null ? JsonNull.INSTANCE : vector(value.steppedShelf()));
        return out;
    }

    static double bearing(Direction direction, float yaw) {
        return MathHelper.wrapDegrees(Math.toDegrees(Math.atan2(-direction.getOffsetX(), direction.getOffsetZ())) - yaw);
    }

    private static boolean dry(BlockState state) {
        return state != null && state.getFluidState().isEmpty() && Perception.isPassable(state);
    }

    private static String hazard(BlockState state) {
        if (state == null) return null;
        if (state.isOf(Blocks.LAVA) || state.getFluidState().isIn(FluidTags.LAVA)) return "lava";
        if (state.isOf(Blocks.WATER) || state.getFluidState().isIn(FluidTags.WATER)) return "water";
        return Perception.isHazardBlock(state) ? "hazard" : null;
    }

    private static JsonArray vector(BlockPos pos) {
        var out = new JsonArray(); out.add(pos.getX()); out.add(pos.getY()); out.add(pos.getZ()); return out;
    }
}
