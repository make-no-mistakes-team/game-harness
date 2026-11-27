package io.gameharness.bedwars;

import static io.gameharness.bedwars.BedWarsArena.FLOOR;
import static io.gameharness.bedwars.BedWarsArena.ISLAND_RADIUS;
import static io.gameharness.bedwars.BedWarsArena.generator;
import static io.gameharness.bedwars.BedWarsArena.shop;

import com.google.gson.JsonArray;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.AttackEntityCallback;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.block.BedBlock;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.enums.BedPart;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.damage.DamageSource;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.ActionResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.world.GameMode;
import net.minecraft.world.GameRules;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** A property-gated match referee. All decisions about playing remain in clients. */
public final class BedWarsServer implements DedicatedServerModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger(BedWarsServer.class);
    private static BedWarsServer active;
    private static final Block[] BEDS = {Blocks.RED_BED, Blocks.BLUE_BED, Blocks.GREEN_BED, Blocks.YELLOW_BED};
    private static final Block[] WOOL = {Blocks.RED_WOOL, Blocks.BLUE_WOOL, Blocks.GREEN_WOOL, Blocks.YELLOW_WOOL};
    private static final String[] COLORS = {"red", "blue", "green", "yellow"};
    private final Set<String> joined = new HashSet<>();
    private final boolean[] readyAnnounced = new boolean[4];
    private final boolean[] reachedCenter = new boolean[4];
    private final long[] lastPurchase = {-20, -20, -20, -20};
    private BedWarsRules rules;
    private MinecraftServer server;
    private long tick, sequence;
    private int durationSeconds;
    private boolean allReady;

    @Override public void onInitializeServer() {
        if (!Boolean.getBoolean("gh.bedwars.server")) return;
        durationSeconds = Integer.parseInt(System.getProperty("gh.bedwars.durationSeconds", "300"));
        if (durationSeconds < 1 || durationSeconds > 3600) throw new IllegalArgumentException("BedWars duration must be 1..3600 seconds");
        rules = new BedWarsRules(Arrays.asList(System.getProperty("gh.bedwars.players", "").split(",", -1)),
            durationSeconds * 20L, 100);
        active = this;
        CommandRegistrationCallback.EVENT.register((dispatcher, registry, environment) -> {
            dispatcher.register(CommandManager.literal("bedwars-start").requires(source -> source.hasPermissionLevel(4))
                .executes(context -> start() ? 1 : 0));
            dispatcher.register(CommandManager.literal("bedwars")
                .then(CommandManager.literal("buy").then(CommandManager.literal("blocks")
                    .executes(context -> buy(context.getSource().getPlayerOrThrow()) ? 1 : 0))));
        });
        ServerLifecycleEvents.SERVER_STARTED.register(this::prepare);
        ServerTickEvents.END_SERVER_TICK.register(ignored -> advance());
        ServerPlayConnectionEvents.JOIN.register((handler, sender, current) -> join(handler.player));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, current) -> {
            String name = handler.player.getGameProfile().getName();
            if (!joined.remove(name)) return;
            event("player_left", rules.team(name));
            if (rules.phase() == BedWarsRules.Phase.RUNNING) finish(rules.abort("disconnect"));
            allReady = false;
        });
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, damage) -> {
            if (entity instanceof ServerPlayerEntity player) death(player, damage);
        });
        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, baseDamage, damage, blocked) -> {
            if (damage <= 0 || blocked || !(entity instanceof ServerPlayerEntity target)
                || !(source.getAttacker() instanceof ServerPlayerEntity attacker) || !playing(attacker)) return;
            int targetTeam = team(target);
            if (targetTeam < 0 || targetTeam == team(attacker)) return;
            var hit = eventData("combat_hit", targetTeam);
            hit.addProperty("by", attacker.getGameProfile().getName());
            hit.addProperty("damage", damage);
            publish(hit);
        });
        ServerPlayerEvents.AFTER_RESPAWN.register((oldPlayer, newPlayer, alive) -> {
            int team = team(newPlayer);
            if (team < 0) return;
            if (rules.respawn(team, tick)) {
                placePlayer(newPlayer, team, true);
                readyAnnounced[team] = false;
                event("respawn", team);
                announce(newPlayer.getGameProfile().getName() + " respawned.");
            } else newPlayer.changeGameMode(GameMode.SPECTATOR);
        });
        PlayerBlockBreakEvents.BEFORE.register((world, player, pos, state, blockEntity) -> {
            if (!(player instanceof ServerPlayerEntity actor)) return true;
            int team = team(actor), bedOwner = bedOwner(pos);
            if (!playing(actor) || !inside(pos)) return false;
            if (bedOwner >= 0) return team != bedOwner && rules.bedAlive(bedOwner);
            return Arrays.stream(WOOL).anyMatch(state::isOf);
        });
        PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, blockEntity) -> {
            if (!(player instanceof ServerPlayerEntity actor)) return;
            int owner = bedOwner(pos), attacker = team(actor);
            if (owner >= 0 && attacker >= 0 && rules.destroyBed(owner, attacker)) {
                var detail = eventData("bed_destroyed", owner);
                detail.addProperty("by", rules.players().get(attacker));
                publish(detail);
                announce(COLORS[owner] + " bed destroyed by " + actor.getGameProfile().getName() + ".");
            } else if (attacker >= 0 && rules.phase() == BedWarsRules.Phase.RUNNING) {
                var broken = eventData("block_broken", attacker);
                position(broken, pos);
                publish(broken);
            }
        });
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (!(player instanceof ServerPlayerEntity actor)) return ActionResult.PASS;
            if (!playing(actor)) return ActionResult.FAIL;
            if (shopOwner(hit.getBlockPos()) >= 0) { buy(actor); return ActionResult.SUCCESS; }
            BlockPos destination = hit.getBlockPos().offset(hit.getSide());
            return inside(destination) && destination.getY() >= FLOOR && destination.getY() <= FLOOR + 16
                ? ActionResult.PASS : ActionResult.FAIL;
        });
        AttackEntityCallback.EVENT.register((player, world, hand, entity, hit) -> {
            if (!(player instanceof ServerPlayerEntity actor)) return ActionResult.PASS;
            return playing(actor) && entity instanceof ServerPlayerEntity target && playing(target)
                ? ActionResult.PASS : ActionResult.FAIL;
        });
        ServerLifecycleEvents.SERVER_STOPPING.register(current -> finish(rules.abort("operator_stop")));
        ServerLifecycleEvents.SERVER_STOPPED.register(current -> { active = null; server = null; });
    }

    private void prepare(MinecraftServer current) {
        server = current;
        ServerWorld world = current.getOverworld();
        world.getGameRules().get(GameRules.DO_DAYLIGHT_CYCLE).set(false, current);
        world.getGameRules().get(GameRules.DO_WEATHER_CYCLE).set(false, current);
        world.getGameRules().get(GameRules.DO_MOB_SPAWNING).set(false, current);
        world.getGameRules().get(GameRules.KEEP_INVENTORY).set(false, current);
        world.setTimeOfDay(6000);
        world.setWeather(0, 6000, false, false);
        for (int x = -38; x <= 38; x++) for (int z = -38; z <= 38; z++) {
            for (int y = FLOOR - 8; y <= FLOOR + 17; y++) {
                var pos = new BlockPos(x, y, z);
                if (!world.getBlockState(pos).isAir()) world.setBlockState(pos, Blocks.AIR.getDefaultState(), Block.NOTIFY_ALL);
            }
        }
        island(world, 0, 0, Blocks.SMOOTH_STONE);
        for (int team = 0; team < 4; team++) {
            BlockPos base = BedWarsArena.base(team);
            island(world, base.getX(), base.getZ(), Blocks.OAK_PLANKS);
            BlockPos foot = bed(team), head = foot.south();
            var state = BEDS[team].getDefaultState().with(BedBlock.FACING, Direction.SOUTH);
            world.setBlockState(foot, state.with(BedBlock.PART, BedPart.FOOT), Block.NOTIFY_ALL);
            world.setBlockState(head, state.with(BedBlock.PART, BedPart.HEAD), Block.NOTIFY_ALL);
            world.setBlockState(shop(team), Blocks.GOLD_BLOCK.getDefaultState(), Block.NOTIFY_ALL);
            world.setBlockState(generator(team).down(), Blocks.IRON_BLOCK.getDefaultState(), Block.NOTIFY_ALL);
        }
        var prepared = eventData("arena_ready", -1);
        prepared.addProperty("map_version", "cross-islands-v1");
        prepared.addProperty("rules_version", 1);
        prepared.addProperty("floor_y", FLOOR);
        publish(prepared);
    }

    private void island(ServerWorld world, int x, int z, Block material) {
        for (int dx = -ISLAND_RADIUS; dx <= ISLAND_RADIUS; dx++) for (int dz = -ISLAND_RADIUS; dz <= ISLAND_RADIUS; dz++)
            world.setBlockState(new BlockPos(x + dx, FLOOR, z + dz), material.getDefaultState(), Block.NOTIFY_ALL);
    }

    private void join(ServerPlayerEntity player) {
        int team = team(player);
        if (team < 0 || rules.phase() != BedWarsRules.Phase.PREPARING) {
            player.networkHandler.disconnect(Text.literal("This match is reserved for its configured participants."));
            return;
        }
        joined.add(player.getGameProfile().getName());
        placePlayer(player, team, false);
        event("player_joined", team);
        if (joined.size() == 4 && !allReady) {
            allReady = true;
            var ready = eventData("ready", -1);
            ready.add("players", names());
            publish(ready);
        }
    }

    private boolean start() {
        if (server == null || !rules.start(tick, List.copyOf(joined))) return false;
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            int team = team(player);
            if (team >= 0) placePlayer(player, team, true);
        }
        var started = eventData("started", -1);
        started.add("players", names());
        started.addProperty("duration_seconds", durationSeconds);
        publish(started);
        announce("BedWars started. Four solo teams. Protect your bed and eliminate the other teams. Iron appears at your base. Right-click a gold shop block to buy 16 wool for 4 iron. Respawn after five seconds while eligible.");
        return true;
    }

    private void placePlayer(ServerPlayerEntity player, int team, boolean playing) {
        player.getInventory().clear();
        player.setHealth(20);
        player.getHungerManager().setFoodLevel(20);
        player.setVelocity(0, 0, 0);
        player.setInvulnerable(!playing);
        BlockPos base = BedWarsArena.base(team);
        player.teleport(server.getOverworld(), base.getX() + 0.5, FLOOR + 1, base.getZ() + 0.5,
            Set.of(), team * 90, 0, true);
        player.changeGameMode(playing ? GameMode.SURVIVAL : GameMode.ADVENTURE);
        if (playing) player.getInventory().insertStack(new ItemStack(Items.WOODEN_SWORD));
        player.sendMessage(Text.literal("Your team is " + COLORS[team] + ". Your bed is at your base."), false);
    }

    private void advance() {
        if (server == null) return;
        tick++;
        if (rules.phase() == BedWarsRules.Phase.PREPARING) {
            for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
                int team = team(player);
                if (team >= 0) {
                    BlockPos base = BedWarsArena.base(team);
                    player.teleport(server.getOverworld(), base.getX() + .5, FLOOR + 1, base.getZ() + .5,
                        Set.of(), team * 90, 0, true);
                }
            }
            return;
        }
        if (rules.phase() != BedWarsRules.Phase.RUNNING) return;
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            int team = team(player);
            if (team < 0) continue;
            if (rules.life(team) == BedWarsRules.Life.ALIVE && player.isAlive() &&
                (player.getY() < FLOOR - 6 || Math.abs(player.getX()) > 40 || Math.abs(player.getZ()) > 40))
                player.kill(server.getOverworld());
            if (!reachedCenter[team] && playing(player) && player.isOnGround() &&
                player.getY() >= FLOOR + 1 && Math.abs(player.getX() - .5) < ISLAND_RADIUS + .45 &&
                Math.abs(player.getZ() - .5) < ISLAND_RADIUS + .45) {
                reachedCenter[team] = true;
                var arrival = eventData("center_reached", team);
                position(arrival, player.getBlockPos());
                publish(arrival);
            }
            if (rules.canRespawn(team, tick) && !readyAnnounced[team]) {
                readyAnnounced[team] = true;
                event("respawn_ready", team);
                player.sendMessage(Text.literal("BedWars: respawn ready"), false);
            }
            if (tick % 40 == 0 && rules.life(team) != BedWarsRules.Life.ELIMINATED) {
                BlockPos pos = generator(team);
                var nearby = server.getOverworld().getEntitiesByType(EntityType.ITEM, new Box(pos).expand(3), item -> item.getStack().isOf(Items.IRON_INGOT));
                if (nearby.stream().mapToInt(item -> item.getStack().getCount()).sum() < 32)
                    server.getOverworld().spawnEntity(new ItemEntity(server.getOverworld(), pos.getX() + .5, pos.getY() + .5, pos.getZ() + .5, new ItemStack(Items.IRON_INGOT)));
            }
        }
        finish(rules.endTick(tick));
    }

    private void death(ServerPlayerEntity player, DamageSource source) {
        int team = team(player);
        if (team < 0 || !rules.die(team, tick)) return;
        var death = eventData("death", team);
        if (source.getAttacker() instanceof ServerPlayerEntity attacker && team(attacker) >= 0)
            death.addProperty("by", attacker.getGameProfile().getName());
        death.addProperty("can_respawn", rules.life(team) == BedWarsRules.Life.WAITING);
        death.addProperty("respawn_at_tick", rules.respawnAt(team));
        publish(death);
        if (rules.life(team) == BedWarsRules.Life.ELIMINATED) {
            event("eliminated", team);
            announce(player.getGameProfile().getName() + " is eliminated.");
            player.sendMessage(Text.literal("BedWars: you are eliminated"), false);
        } else {
            announce(player.getGameProfile().getName() + " died and may respawn in five seconds.");
            player.sendMessage(Text.literal("BedWars: respawn available in 5 seconds"), false);
        }
    }

    private boolean buy(ServerPlayerEntity player) {
        if (!playing(player)) return false;
        int team = team(player);
        boolean atShop = false;
        for (int owner = 0; owner < 4; owner++)
            atShop |= player.squaredDistanceTo(shop(owner).toCenterPos()) <= 16;
        if (!atShop || tick - lastPurchase[team] < 5) return false;
        int iron = player.getInventory().count(Items.IRON_INGOT);
        if (iron < 4) { player.sendMessage(Text.literal("16 wool costs 4 iron."), false); return false; }
        int capacity = 0;
        for (int slot = 0; slot < 36; slot++) {
            ItemStack stack = player.getInventory().getStack(slot);
            if (stack.isEmpty()) capacity += 64;
            else if (stack.isOf(WOOL[team].asItem())) capacity += stack.getMaxCount() - stack.getCount();
        }
        if (capacity < 16) {
            player.sendMessage(Text.literal("Make room for 16 wool before buying."), false);
            return false;
        }
        int remaining = 4;
        for (int slot = 0; slot < player.getInventory().size() && remaining > 0; slot++) {
            ItemStack stack = player.getInventory().getStack(slot);
            if (!stack.isOf(Items.IRON_INGOT)) continue;
            int count = Math.min(remaining, stack.getCount());
            stack.decrement(count);
            remaining -= count;
        }
        ItemStack wool = new ItemStack(WOOL[team].asItem(), 16);
        player.getInventory().insertStack(wool);
        if (!wool.isEmpty()) player.dropItem(wool, false);
        player.getInventory().markDirty();
        player.currentScreenHandler.sendContentUpdates();
        lastPurchase[team] = tick;
        var purchase = eventData("purchase", team);
        purchase.addProperty("item", COLORS[team] + "_wool");
        purchase.addProperty("count", 16);
        purchase.addProperty("cost", 4);
        publish(purchase);
        player.sendMessage(Text.literal("Bought 16 wool for 4 iron."), false);
        return true;
    }

    private void finish(BedWarsRules.Result result) {
        if (result == null) return;
        var outcome = eventData("finished", -1);
        if (result.winner() == null) outcome.add("winner", JsonNull.INSTANCE);
        else outcome.addProperty("winner", rules.players().get(result.winner()));
        outcome.addProperty("reason", result.reason());
        publish(outcome);
        if (server != null) {
            announce(result.winner() == null ? "Match ended: " + result.reason() : rules.players().get(result.winner()) + " wins!");
            for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) player.changeGameMode(GameMode.SPECTATOR);
        }
    }

    public static boolean allowRespawn(ServerPlayerEntity player) {
        if (active == null) return true;
        // Vanilla schedules packets onto the server thread after the mixin HEAD.
        if (active.server == null || !active.server.isOnThread()) return true;
        int team = active.team(player);
        return team >= 0 && active.rules.canRespawn(team, active.tick);
    }
    public static void placed(ServerPlayerEntity player, BlockPos pos) {
        if (active == null || !active.playing(player)) return;
        var placed = active.eventData("block_placed", active.team(player));
        active.position(placed, pos);
        active.publish(placed);
    }
    private void position(JsonObject event, BlockPos pos) {
        event.addProperty("x", pos.getX());
        event.addProperty("y", pos.getY());
        event.addProperty("z", pos.getZ());
    }
    private int team(ServerPlayerEntity player) { return rules.team(player.getGameProfile().getName()); }
    private boolean playing(ServerPlayerEntity player) {
        int team = team(player);
        return team >= 0 && rules.phase() == BedWarsRules.Phase.RUNNING && rules.life(team) == BedWarsRules.Life.ALIVE && player.isAlive();
    }
    private boolean inside(BlockPos pos) { return Math.abs(pos.getX()) <= 38 && Math.abs(pos.getZ()) <= 38; }
    private BlockPos bed(int team) { return BedWarsArena.base(team).add(-2, 1, -2); }
    private int bedOwner(BlockPos pos) {
        for (int team = 0; team < 4; team++) if (pos.equals(bed(team)) || pos.equals(bed(team).south())) return team;
        return -1;
    }
    private int shopOwner(BlockPos pos) {
        for (int team = 0; team < 4; team++) if (pos.equals(shop(team))) return team;
        return -1;
    }
    private void announce(String message) { server.getPlayerManager().broadcast(Text.literal(message), false); }
    private JsonArray names() {
        var names = new JsonArray();
        rules.players().forEach(names::add);
        return names;
    }
    private JsonObject eventData(String type, int team) {
        var event = new JsonObject();
        event.addProperty("schema_version", 1);
        event.addProperty("sequence", ++sequence);
        event.addProperty("tick", tick);
        event.addProperty("type", type);
        if (team >= 0) { event.addProperty("team", team); event.addProperty("player", rules.players().get(team)); }
        return event;
    }
    private void event(String type, int team) { publish(eventData(type, team)); }
    private void publish(JsonObject event) { LOGGER.info("BEDWARS_EVENT {}", event); }
}
