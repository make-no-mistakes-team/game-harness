package io.gameharness.survival;

import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import net.minecraft.block.Blocks;
import net.minecraft.entity.LivingEntity;
import net.minecraft.server.integrated.IntegratedServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Uuids;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** One arrival for the invited guest. Retain vanilla inventory, bed and death respawns. */
final class TogetherArrival {
    private static final String GUEST = "HarnessAgent";
    private final IntegratedServer server;
    private final UUID owner;
    private ServerPlayerEntity joining;
    private int attempts;
    private boolean used;

    TogetherArrival(IntegratedServer server, UUID owner) {
        this.server = server;
        this.owner = owner;
    }

    static boolean guest(String name, UUID id, SocketAddress address) {
        return GUEST.equals(name) && Uuids.getOfflinePlayerUuid(GUEST).equals(id)
                && address instanceof InetSocketAddress inet && inet.getAddress() != null
                && inet.getAddress().isLoopbackAddress();
    }

    void join(ServerPlayerEntity player) {
        if (used || player.getServer() != server || player.getUuid().equals(owner)
                || !guest(player.getGameProfile().getName(), player.getUuid(),
                          player.networkHandler.getConnectionAddress())) return;
        used = true;
        joining = player;
    }

    void tick(IntegratedServer current) {
        if (current != server || joining == null) return;
        var players = server.getPlayerManager();
        var host = players.getPlayer(owner);
        if (host == null || players.getPlayer(joining.getUuid()) != joining || !joining.isAlive()) {
            joining = null;
            return;
        }
        // Check the host's current position, including movement while the second client loaded.
        if (attempts++ % 5 != 0) return;
        ServerWorld world = host.getServerWorld();
        BlockPos at = host.isAlive() && !host.isSpectator()
                ? choose(host.getPos(), host.getYaw(), pos -> safe(world, host, joining, pos)) : null;
        if (at != null) {
            Vec3d spot = Vec3d.ofBottomCenter(at);
            float yaw = (float) Math.toDegrees(Math.atan2(spot.x - host.getX(), host.getZ() - spot.z));
            if (joining.teleport(world, spot.x, spot.y, spot.z, Set.of(), yaw, 0, true)) {
                joining.onLanding();
                joining = null;
                return;
            }
        }
        if (attempts == 1) host.sendMessage(Text.literal("Move to open ground so HarnessAgent can join beside you."), false);
        if (attempts >= 201) {
            host.sendMessage(Text.literal("No safe spot nearby. HarnessAgent stayed at " + joining.getBlockPos().toShortString() + "."), false);
            joining = null;
        }
    }

    /** Prefer visible floor a couple of blocks ahead, but allow a tight path or a step. */
    static BlockPos choose(Vec3d host, float yaw, Predicate<BlockPos> safe) {
        Vec3d ideal = host.add(Vec3d.fromPolar(0, yaw).multiply(2.4));
        BlockPos center = BlockPos.ofFloored(host);
        BlockPos best = null;
        double score = Double.POSITIVE_INFINITY;
        for (BlockPos candidate : BlockPos.iterate(center.add(-3, -1, -3), center.add(3, 1, 3))) {
            Vec3d feet = Vec3d.ofBottomCenter(candidate);
            double distance = feet.subtract(host).horizontalLengthSquared();
            if (distance < .81 || distance > 12.25 || Math.abs(feet.y - host.y) > 1.25) continue;
            double cost = feet.squaredDistanceTo(ideal) + 2 * Math.abs(feet.y - host.y);
            if (cost < score && safe.test(candidate)) {
                best = candidate.toImmutable();
                score = cost;
            }
        }
        return best;
    }

    private static boolean safe(ServerWorld world, ServerPlayerEntity host, ServerPlayerEntity agent, BlockPos feet) {
        BlockPos ground = feet.down();
        if (!world.isPosLoaded(feet) || !world.isInBuildLimit(ground) || !world.isInBuildLimit(feet.up())) return false;
        var surface = world.getBlockState(ground);
        if (!Perception.isSolidSupport(surface) || !surface.isSideSolidFullSquare(world, ground, Direction.UP)
                || surface.isOf(Blocks.POINTED_DRIPSTONE)) return false;
        for (BlockPos cell : new BlockPos[]{feet, feet.up()}) {
            var state = world.getBlockState(cell);
            if (!state.isAir() && (!state.isReplaceable() || Perception.isHazardBlock(state)
                    || !state.getFluidState().isEmpty())) return false;
        }
        Vec3d spot = Vec3d.ofBottomCenter(feet);
        Box room = new Box(spot.x - .31, spot.y, spot.z - .31, spot.x + .31, spot.y + 1.85, spot.z + .31);
        if (!world.getWorldBorder().contains(room) || !world.isSpaceEmpty(agent, room)
                || !world.getOtherEntities(agent, room, e -> e instanceof LivingEntity).isEmpty()) return false;
        return world.raycast(new RaycastContext(host.getEyePos(), spot.add(0, 1.4, 0),
                RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, host))
                .getType() == HitResult.Type.MISS;
    }
}
