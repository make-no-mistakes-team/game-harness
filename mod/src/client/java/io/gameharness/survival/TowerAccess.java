package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.List;
import java.util.function.BiConsumer;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.decoration.EndCrystalEntity;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import net.minecraft.util.hit.HitResult;

/** Physical access to a witnessed tower. The model chooses crystal work. No assumed tower coordinates. */
final class TowerAccess {
    enum Phase { IDLE, APPROACH, ASCEND, SURVEY, OPEN, FIRE, CHECK_NEARBY, MELEE, DESCEND, LANDING, RECOVER }
    record Site(Vec3d pillar, Vec3d stance, BlockPos cage) {}
    private record Tried(Vec3d pos, int until) {}

    private final MinecraftClient client;
    private final Motor motor;
    private final DragonSight sight;
    private final DragonBow bow;
    private final RouteExecutor route;
    private final SafeDescent descent;
    private final CrystalMelee crystalMelee;
    private final TowerEscape escape;
    private final ArrayDeque<Tried> tried = new ArrayDeque<>();
    private final ArrayDeque<BlockPos> placed = new ArrayDeque<>();
    private Phase phase = Phase.IDLE;
    private Site site, firingLane;
    private int laneUntil;
    private boolean inspectingOpening, surveyed, melee;
    private BlockPos base, next, bar, cutting;
    private int tick, started, changed, nextTry, nextLook, shotId = -1, released, opened, built;
    private int climbs, gained, highest, barsBroken, elevatedShots, confirmed, descents;
    private int waterExits, inspectUntil;
    private final ArrayDeque<Vec3d> checked = new ArrayDeque<>();
    private Vec3d nearby;
    private String status = "off the tower";

    TowerAccess(MinecraftClient client, Motor motor, Perception perception, DragonSight sight,
                DragonBow bow, SafeDescent descent) {
        this.client = client;
        this.motor = motor;
        this.sight = sight;
        this.bow = bow;
        this.descent = descent;
        crystalMelee = new CrystalMelee(client, motor, sight);
        escape = new TowerEscape(client, motor, sight);
        route = new RouteExecutor(client, motor, perception, () -> TowerSupply.hotbar(client.player.getInventory()));
    }

    boolean busy() { return phase != Phase.IDLE; }
    boolean committed() { return busy() && phase != Phase.APPROACH; }
    boolean canPause() { return phase != Phase.LANDING && next == null && !descent.ownsDescentMovement(); }
    String status() { return status; }
    int shots() { return elevatedShots; }
    int confirmed() { return confirmed; }

    void describe(JsonObject out) {
        JsonObject state = new JsonObject();
        state.addProperty("phase", phase.name().toLowerCase(java.util.Locale.ROOT));
        state.addProperty("climbs", climbs);
        state.addProperty("blocksPlaced", gained);
        state.addProperty("highestClimb", highest);
        state.addProperty("barsBroken", barsBroken);
        state.addProperty("shots", elevatedShots);
        state.addProperty("cleared", confirmed);
        state.addProperty("descents", descents);
        state.addProperty("waterExits", waterExits);
        state.addProperty("meleeCrystal", melee);
        if (site != null) {
            state.addProperty("targetX", site.pillar.x);
            state.addProperty("targetZ", site.pillar.z);
            state.addProperty("cage", site.cage != null);
        }
        out.add("towerAccess", state);
    }

    private boolean eligible(Vec3d point) {
        return uncleared(point) && tried.stream().noneMatch(t -> ArenaSearch.horizontal(point, t.pos) < 10);
    }

    private boolean uncleared(Vec3d point) {
        return sight.clearedCrystals().stream().noneMatch(p -> ArenaSearch.horizontal(p, point) < 7);
    }

    static Direction facing(Vec3d from, Vec3d toward) {
        double dx = toward.x - from.x, dz = toward.z - from.z;
        if (Math.abs(dx) >= Math.abs(dz)) return dx > 0 ? Direction.EAST : Direction.WEST;
        return dz > 0 ? Direction.SOUTH : Direction.NORTH;
    }

    static Site cageSite(BlockPos seen, Vec3d here) {
        Vec3d aim = Vec3d.ofCenter(seen);
        Direction side = facing(aim, here);
        return new Site(aim, Vec3d.ofBottomCenter(seen.offset(side, 2)), seen);
    }

    static Site outsideOpening(Site cage) {
        Vec3d away = ArenaSearch.bearing(cage.pillar, cage.stance);
        return new Site(cage.pillar, cage.pillar.add(away.multiply(14)), null);
    }

    boolean start(int now) {
        return start(now, null, false);
    }

    boolean startMelee(int now, EndCrystalEntity crystal) {
        if (crystal != null && !sight.crystals().contains(crystal)) return false;
        return start(now, crystal, true);
    }

    private boolean start(int now, EndCrystalEntity crystal, boolean closeAttack) {
        var player = client.player;
        if (busy() || now < nextTry || !player.isOnGround() || player.getHealth() < 12
                || TowerSupply.hotbar(player.getInventory()) < 0 || TowerSupply.stock(player.getInventory()) < 5
                || motor.findHotbarItem(Items.WATER_BUCKET) < 0) return false;
        nextTry = now + 12;
        melee = closeAttack;
        crystalMelee.reset();
        escape.reset();
        tried.removeIf(t -> t.until <= now);
        Vec3d here = player.getPos();
        BlockPos bars = sight.cageBars().stream().filter(p -> eligible(Vec3d.ofCenter(p)))
                .min(Comparator.comparingDouble(p -> Vec3d.ofCenter(p).squaredDistanceTo(here))).orElse(null);
        inspectingOpening = !melee && firingLane != null && now < laneUntil && uncleared(firingLane.pillar)
                && ArenaSearch.horizontal(here, firingLane.pillar) <= sight.range();
        if (melee && crystal != null && eligible(crystal.getPos())) {
            site = meleeSite(crystal.getPos(), here);
        } else if (inspectingOpening) {
            site = firingLane;
            firingLane = null;
        } else if (bars != null) {
            site = cageSite(bars, here);
        } else {
            var face = sight.towerFaces().stream()
                    .filter(f -> f.pos().getY() > player.getY() + 5 && eligible(Vec3d.ofCenter(f.pos())))
                    .filter(f -> now - f.tick() < 70)
                    .min(Comparator.comparingDouble(f -> Math.abs(ArenaSearch.horizontal(here, Vec3d.ofCenter(f.pos())) - 14)))
                    .orElse(null);
            if (face == null) return false;
            Vec3d pillar = Vec3d.ofCenter(face.pos());
            Vec3d away = ArenaSearch.bearing(pillar, here);
            if (away.lengthSquared() < .9) return false;
            // Keep space for a bow shot and for the explosion. Raise the viewpoint in short stages.
            site = melee ? new Site(pillar, Vec3d.ofBottomCenter(face.pos().offset(face.outward())), null)
                    : new Site(pillar, pillar.add(away.multiply(13)), null);
        }
        base = next = bar = cutting = null;
        opened = built = 0;
        inspectUntil = 0;
        checked.clear();
        nearby = null;
        surveyed = false;
        shotId = -1;
        placed.clear();
        bow.reset();
        started = tick = now;
        set(Phase.APPROACH);
        return true;
    }

    static Site meleeSite(Vec3d crystal, Vec3d here) {
        Direction side = facing(crystal, here);
        return new Site(crystal, Vec3d.ofBottomCenter(BlockPos.ofFloored(crystal).offset(side, 4)), null);
    }

    private void set(Phase nextPhase) {
        phase = nextPhase;
        changed = tick;
        if (phase != Phase.FIRE) bow.reset();
    }

    private void end(String message, int cooldown) {
        if (opened > 0 && !melee) {
            // Return to the side we actually opened, at a distance safe for a bow shot.
            firingLane = outsideOpening(site);
            laneUntil = tick + 800;
        }
        if (site != null && cooldown > 0) {
            tried.addLast(new Tried(site.pillar, tick + cooldown));
            if (tried.size() > 24) tried.removeFirst();
        }
        status = message;
        site = null;
        crystalMelee.reset();
        escape.reset();
        placed.clear();
        route.clear();
        base = next = cutting = bar = null;
        set(Phase.IDLE);
        nextTry = tick + 20;
    }

    void interrupted(int now) {
        if (!busy()) return;
        tick = now;
        end("left scaffold after interruption", 100);
    }

    /** A successful clutch can leave the player on a fragment of the original pillar. */
    void fallStarted(int now) {
        if (!committed() || base == null) {
            interrupted(now);
            return;
        }
        if (phase == Phase.LANDING) return;
        if (escape.stepping() && !client.player.isOnGround()) waterExits++;
        tick = now;
        route.clear();
        escape.reset();
        next = null;
        set(Phase.LANDING);
    }

    static Phase afterFall(int heightAboveBase, boolean supported, boolean ownScaffold) {
        if (!supported) return Phase.LANDING;
        if (heightAboveBase <= 2) return Phase.IDLE;
        return ownScaffold ? Phase.DESCEND : Phase.RECOVER;
    }

    static boolean shouldDescend(Phase phase, boolean pendingPlacement, boolean changedGoal, boolean danger) {
        return phase != Phase.IDLE && phase != Phase.APPROACH && phase != Phase.DESCEND && phase != Phase.RECOVER
                && !pendingPlacement && (changedGoal || danger);
    }

    void tick(int now, BiConsumer<Vec3d, Boolean> walk, boolean replaced, int outstanding) {
        tick = now;
        var player = client.player;
        if (!busy()) return;
        if (phase == Phase.LANDING) {
            BlockPos floor = player.getBlockPos().down();
            Phase nextPhase = afterFall(player.getBlockY() - base.getY(), player.isOnGround(),
                    placed.contains(floor) && TowerSupply.support(client.world.getBlockState(floor)));
            if (nextPhase == Phase.LANDING) {
                if (player.isTouchingWater() && player.getBlockY() <= base.getY() + 2)
                    end("landed in water below the tower", 70);
                else status = "checking footing after the fall";
                return;
            }
            if (nextPhase == Phase.IDLE) {
                if (built > 0) descents++;
                end("landed below the tower", 70);
                return;
            }
            if (nextPhase == Phase.DESCEND) {
                while (!placed.isEmpty() && !placed.peek().equals(floor)) placed.pop();
            }
            set(nextPhase);
        }
        if (base != null && phase != Phase.APPROACH && (player.isOnGround() || escape.active())
                && (sight.danger() != null || escape.active())) {
            // Mining our column is too slow while breath is damaging us. A supported
            // lateral exit lets the shared fall controller protect the following drop.
            bow.reset();
            route.clear();
            if (player.isOnGround()) next = null;
            if (escape.leave(base, tick)) {
                status = "leaving the scaffold for an observed safe landing";
                return;
            }
            if (sight.danger() != null && player.isOnGround()) {
                status = "looking for a safe landing outside dragon breath";
                return;
            }
        }
        if (phase == Phase.RECOVER) {
            recover();
            return;
        }
        if (base != null && (ArenaSearch.horizontal(player.getPos(), Vec3d.ofBottomCenter(base)) > 1.15
                || player.getY() < base.getY() - .6)) {
            if (player.getY() > base.getY() + 2) fallStarted(now);
            else end("knocked away from scaffold", 70);
            return;
        }
        boolean withdraw = tick - started > 1050 || player.getHealth() < 9 || sight.danger() != null
                || phase != Phase.FIRE && phase != Phase.MELEE && phase != Phase.CHECK_NEARBY && !uncleared(site.pillar);
        if (shouldDescend(phase, next != null, replaced, withdraw)) set(Phase.DESCEND);
        switch (phase) {
            case APPROACH -> approach(walk);
            case ASCEND -> ascend();
            case SURVEY -> survey();
            case OPEN -> open();
            case FIRE -> fire(outstanding);
            case CHECK_NEARBY -> checkNearby();
            case MELEE -> melee();
            case DESCEND -> descend();
            default -> { }
        }
    }

    private void approach(BiConsumer<Vec3d, Boolean> walk) {
        var player = client.player;
        Vec3d here = player.getPos();
        if (tick - started > 200 || !uncleared(site.pillar) || player.getHealth() < 10) {
            end("tower approach unavailable", 140);
            return;
        }
        if (site.cage == null) {
            BlockPos cage = nearbyCage();
            if (cage != null && !inspectingOpening) site = cageSite(cage, here);
            else if (target() != null && !melee && !inspectingOpening) {
                end("crystal now visible from the ground", 0);
                return;
            }
        }
        Vec3d foot = new Vec3d(site.stance.x, here.y, site.stance.z);
        if (ArenaSearch.horizontal(here, foot) > (site.cage == null && !melee ? 1.8 : .35)) {
            walk.accept(foot, true);
            status = site.cage == null ? "approaching an observed tower" : "approaching the iron cage";
            return;
        }
        if (!player.isOnGround()) return;
        BlockPos feet = player.getBlockPos();
        if (!Perception.isSolidSupport(client.world.getBlockState(feet.down()))
                || !client.world.getBlockState(feet.up(2)).isAir() || sight.unsafe(here)) {
            end("no safe base for scaffolding", 60);
            return;
        }
        base = feet;
        var crystal = target();
        if (melee && crystal != null && CrystalMelee.withinReach(player.getEyePos(), crystal.getBoundingBox())) {
            shotId = crystal.getId();
            set(Phase.MELEE);
            return;
        }
        nextLook = 5;
        set(Phase.ASCEND);
        status = "aligning with scaffold base";
    }

    private BlockPos nearbyCage() {
        return sight.cageBars().stream().filter(p -> ArenaSearch.horizontal(Vec3d.ofCenter(p), site.pillar) < 8)
            .min(Comparator.comparingDouble(p -> Vec3d.ofCenter(p).squaredDistanceTo(client.player.getEyePos()))).orElse(null);
    }

    private EndCrystalEntity target() {
        return sight.crystals().stream().filter(c -> ArenaSearch.horizontal(c.getPos(), site.pillar) < 8)
                .min(Comparator.comparingDouble(c -> c.squaredDistanceTo(client.player))).orElse(null);
    }

    static Pathfinder.Plan pillarStep(BlockPos feet) {
        var step = new Pathfinder.Step(feet, feet.up(), Pathfinder.MoveKind.PILLAR, List.of(), List.of(feet), 1);
        return new Pathfinder.Plan(List.of(step), true, feet.up(), true);
    }

    private void ascend() {
        var player = client.player;
        if (next == null) {
            if (!player.isOnGround()) return;
            var crystal = target();
            if (melee && crystal != null && CrystalMelee.withinReach(player.getEyePos(), crystal.getBoundingBox())) {
                shotId = crystal.getId();
                set(Phase.MELEE);
                return;
            }
            if (site.cage != null && player.getY() >= site.cage.getY() - 2) {
                bar = site.cage;
                set(Phase.OPEN);
                return;
            }
            if (placed.size() >= nextLook && site.cage == null) {
                set(Phase.SURVEY);
                return;
            }
            BlockPos feet = player.getBlockPos();
            if (!feet.equals(base.up(placed.size())) || placed.size() >= 42
                    || TowerSupply.hotbar(player.getInventory()) < 0 || !client.world.getBlockState(feet.up(2)).isAir()
                    || !client.world.getBlockState(feet.up(3)).isAir()) {
                set(Phase.DESCEND);
                return;
            }
            next = feet;
            route.setPlan(pillarStep(feet));
        }
        status = "building a perch beside the tower";
        var result = route.tick(tick, false);
        if (result == RouteExecutor.Status.RUNNING) return;
        route.clear();
        if (player.isOnGround() && player.getBlockPos().equals(next.up())
                && TowerSupply.support(client.world.getBlockState(next))) {
            if (built == 0) climbs++;
            built++;
            placed.push(next);
            gained++;
            highest = Math.max(highest, placed.size());
        } else set(Phase.DESCEND);
        next = null;
    }

    private void survey() {
        status = "checking the tower from higher ground";
        Vec3d here = client.player.getPos();
        double above = tick - changed < 9 ? 12 : 3;
        motor.lookAtPoint(new Vec3d(site.pillar.x, here.y + above, site.pillar.z), Motor.LookMode.NORMAL);
        if (tick - changed < 12) return;
        var crystal = target();
        if (melee && crystal != null && CrystalMelee.withinReach(client.player.getEyePos(), crystal.getBoundingBox())) {
            shotId = crystal.getId();
            set(Phase.MELEE);
        } else if (!melee && crystal != null && crystal.squaredDistanceTo(client.player) > 121) {
            shotId = crystal.getId();
            released = 0;
            set(Phase.FIRE);
        } else if (nearbyCage() != null && !inspectingOpening) {
            set(Phase.DESCEND);
        } else if (tick - changed >= 20) {
            // Look for a wall still extending above us. Do not infer the tower height from the seed.
            int seenHeight = sight.towerFaces().stream()
                .filter(f -> tick - f.tick() <= 16 && ArenaSearch.horizontal(Vec3d.ofCenter(f.pos()), site.pillar) < 9)
                .mapToInt(f -> f.pos().getY()).max().orElse(Integer.MIN_VALUE);
            nextLook = nextSurvey(placed.size(), client.player.getBlockY(), seenHeight);
            surveyed = nextLook <= placed.size() && crystal == null;
            set(nextLook <= placed.size() ? Phase.DESCEND : Phase.ASCEND);
        }
    }

    static int nextSurvey(int height, int feetY, int seenHeight) {
        if (height >= 42 || height >= 20 && seenHeight < feetY) return height;
        return Math.min(42, height + 5);
    }

    private void open() {
        status = "opening an observed iron cage";
        var player = client.player;
        motor.requestSneak();
        if (cutting != null && client.world.getBlockState(cutting).isAir()) {
            if (cutting.equals(motor.lastBrokenBlock()) && motor.lastBrokenTick() >= changed) {
                barsBroken++;
                opened++;
            }
            bar = cutting = null;
        }
        var crystal = target();
        if (melee && crystal != null && CrystalMelee.withinReach(player.getEyePos(), crystal.getBoundingBox())) {
            shotId = crystal.getId();
            set(Phase.MELEE);
            return;
        }
        if (opened >= (melee ? 5 : 2) || tick - changed > (melee ? 160 : 110)) {
            set(Phase.DESCEND);
            return;
        }
        if (bar == null) {
            bar = sight.cageBars().stream().filter(pos -> Vec3d.ofCenter(pos).squaredDistanceTo(player.getEyePos()) < 4.3 * 4.3)
                .filter(pos -> client.world.getBlockState(pos).isOf(Blocks.IRON_BARS))
                .min(Comparator.comparingDouble(pos -> Vec3d.ofCenter(pos).distanceTo(Vec3d.ofCenter(site.cage)))).orElse(null);
        }
        if (bar == null) {
            motor.lookAtPoint(Vec3d.ofCenter(site.cage), Motor.LookMode.NORMAL);
            if (opened > 0 && tick - changed > 36) set(Phase.DESCEND);
            return;
        }
        if (player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(bar)) > 4.4 * 4.4) {
            set(Phase.DESCEND);
            return;
        }
        motor.lookAtPoint(Vec3d.ofCenter(bar), Motor.LookMode.COMBAT);
        if (client.world.getBlockState(bar).isOf(Blocks.IRON_BARS)) {
            cutting = bar;
            motor.mineBlock(bar, false, false);
        } else bar = cutting = null;
    }

    static boolean worthChecking(Vec3d here, Vec3d face, double range, Iterable<Vec3d> checked) {
        double distance = ArenaSearch.horizontal(here, face);
        if (distance < 11 || distance > range || here.y - face.y > range) return false;
        for (Vec3d point : checked) if (ArenaSearch.horizontal(point, face) < 10) return false;
        return true;
    }

    /** Give the current perch a short second look toward witnessed neighbors, not a blind spin. */
    private void checkNearby() {
        var player = client.player;
        motor.requestSneak();
        var visible = sight.crystals().stream().filter(c -> player.squaredDistanceTo(c) >= 121 && !sight.caged(c))
                .min(Comparator.comparingDouble(c -> player.squaredDistanceTo(c))).orElse(null);
        if (visible != null) {
            shotId = visible.getId();
            released = 0;
            set(Phase.FIRE);
            return;
        }
        Vec3d here = player.getPos();
        if (nearby == null || tick - changed >= 14) {
            if (checked.size() >= 2) {
                set(Phase.DESCEND);
                return;
            }
            nearby = sight.towerLandmarks().stream().map(f -> Vec3d.ofCenter(f.pos()))
                    .filter(p -> uncleared(p) && worthChecking(here, p, sight.range(), checked))
                    .min(Comparator.comparingDouble(p -> here.squaredDistanceTo(p))).orElse(null);
            if (nearby == null) {
                set(Phase.DESCEND);
                return;
            }
            checked.add(nearby);
            changed = tick;
        }
        status = "checking a neighboring tower from this perch";
        motor.lookAtPoint(new Vec3d(nearby.x, Math.max(here.y, nearby.y) + 4, nearby.z), Motor.LookMode.NORMAL);
    }

    private void fire(int outstanding) {
        var player = client.player;
        motor.requestSneak();
        status = "lining up an elevated shot";
        if (sight.crystalGone(shotId)) {
            confirmed++;
            nearby = null;
            set(outstanding > 1 && bow.hasAmmo() && player.getHealth() >= 12 ? Phase.CHECK_NEARBY : Phase.DESCEND);
            return;
        }
        var crystal = sight.crystals().stream().filter(c -> c.getId() == shotId).findFirst().orElse(null);
        if (crystal == null || player.squaredDistanceTo(crystal) < 121
                || tick - changed > 120 || sight.danger() != null) {
            set(Phase.DESCEND);
            return;
        }
        if (released > 0 && tick - released < 26) return;
        int before = bow.shots();
        status = bow.tick(sight.crystalAim(crystal), Vec3d.ZERO, tick);
        if (bow.shots() != before) {
            elevatedShots++;
            released = tick;
            sight.crystalAttacked(shotId);
        } else if (bow.obstructed() && tick - changed > 12) {
            nextLook = placed.size() + 3;
            set(uncleared(site.pillar) ? Phase.ASCEND : Phase.DESCEND);
        }
    }

    private void melee() {
        motor.requestSneak();
        if (sight.crystalGone(shotId)) {
            confirmed++;
            set(Phase.DESCEND);
            return;
        }
        var crystal = target();
        if (tick - changed > 140 || sight.danger() != null) {
            set(Phase.DESCEND);
            return;
        }
        status = crystalMelee.tick(crystal != null && crystal.getId() == shotId ? crystal : null, tick);
        if (crystalMelee.failed()) set(Phase.DESCEND);
    }

    static boolean safeToRemove(BlockPos floor, BlockPos lastPlaced, BlockPos feet, boolean grounded,
                                boolean scaffold, boolean supported, boolean otherPlayer) {
        return grounded && floor.equals(lastPlaced) && feet.down().equals(floor) && scaffold && supported && !otherPlayer;
    }

    private void descend() {
        status = "recovering scaffold on the way down";
        var player = client.player;
        if (escape.stepping()) {
            if (!player.isOnGround()) {
                fallStarted(tick);
                status = "dropping beside the scaffold with water ready";
                return;
            }
            // On the last grounded tick the heels can already be past the edge.
            // Do not reverse into the column or start mining while gravity takes over.
            if (tick < inspectUntil && !placed.isEmpty()
                    && ArenaSearch.horizontal(player.getPos(), Vec3d.ofBottomCenter(placed.peek().up())) > .80) {
                motor.commitLaunch();
                status = "stepping off for a water landing";
                return;
            }
        }
        if (!placed.isEmpty() && placed.peek().equals(motor.lastBrokenBlock()) && motor.lastBrokenTick() >= changed
                && client.world.getBlockState(placed.peek()).isAir()) {
            placed.pop();
            changed = tick;
        }
        if (tick - changed > 85) {
            set(Phase.RECOVER);
            return;
        }
        if (!player.isOnGround()) return;
        if (placed.isEmpty()) {
            if (player.getBlockY() == base.getY() && built > 0) descents++;
            end("back on solid ground", opened > 0 ? 240 : surveyed ? 3000 : 500);
            return;
        }
        var world = client.world;
        BlockPos top = placed.peek().up();
        if (top.getY() == player.getBlockY() && TowerSupply.support(world.getBlockState(top.down()))
                && ArenaSearch.horizontal(player.getPos(), Vec3d.ofBottomCenter(top)) <= .86
                && TowerEscape.canSpareColumn(top.getY() - base.getY(), TowerSupply.stock(player.getInventory()),
                    opened > 0 || shotId >= 0 || !uncleared(site.pillar),
                    motor.findHotbarItem(Items.WATER_BUCKET) >= 0, sight.range())) {
            if (inspectUntil == 0) inspectUntil = tick + 48;
            Direction side = facing(site.pillar, Vec3d.ofBottomCenter(top));
            if (tick < inspectUntil && escape.stepDown(top, side, base.getY())) {
                status = escape.stepping() ? "stepping off for a water landing" : "checking the drop beside the scaffold";
                return;
            }
        }
        // The player's heels can still be on the column with the crosshair over air.
        if (inspectUntil != 0 && top.getY() == player.getBlockY()) {
            escape.reset();
            if (ArenaSearch.horizontal(player.getPos(), Vec3d.ofBottomCenter(top)) > .16) {
                motor.moveToward(Vec3d.ofBottomCenter(top), false, false, true, false);
                return;
            }
        }
        BlockPos floor = player.getBlockPos().down();
        // Keep the last safe block underfoot while observed breath covers the next landing.
        if (!sight.unsafe(player.getPos()) && sight.unsafe(Vec3d.ofBottomCenter(floor))) {
            changed = tick;
            status = "waiting above dragon breath";
            return;
        }
        boolean shared = world.getOtherEntities(player, player.getBoundingBox().expand(.25, .6, .25),
                e -> e instanceof net.minecraft.entity.player.PlayerEntity).size() > 0;
        if (!safeToRemove(floor, placed.peek(), player.getBlockPos(), true,
                TowerSupply.support(world.getBlockState(floor)),
                Perception.isSolidSupport(world.getBlockState(floor.down())), shared)) {
            if (shared && tick - changed < 40) return;
            set(Phase.RECOVER);
            return;
        }
        Vec3d center = Vec3d.ofBottomCenter(floor.up());
        if (ArenaSearch.horizontal(player.getPos(), center) > .16) {
            motor.moveToward(center, false, false, true, false);
        } else {
            motor.mineBlock(floor, false, false);
        }
    }

    /** A dragon can destroy blocks lower down the scaffold. Keep control until safe footing. */
    private void recover() {
        var player = client.player;
        if (!descent.isActivelyDescending()) {
            if (!player.isOnGround() && !player.isTouchingWater()) return;
            if (player.getY() <= base.getY() + 2) {
                end("reached ground after a damaged scaffold", 160);
                return;
            }
            descent.startDescent(player, client.world, SafeDescent.Method.WATER_POUR, base.getY(), null);
        }
        var result = descent.tickActiveDescent(player, client.world, tick);
        status = descent.statusText();
        if (result == SafeDescent.RunStatus.RUNNING) return;
        descent.clearActive();
        if (result == SafeDescent.RunStatus.COMPLETED && (player.isOnGround() || player.isTouchingWater())) {
            descents++;
            end("descended from a damaged scaffold", 160);
        } else {
            // A blocked landing must not release an elevated agent to an ordinary walking order.
            set(Phase.DESCEND);
        }
    }
}
