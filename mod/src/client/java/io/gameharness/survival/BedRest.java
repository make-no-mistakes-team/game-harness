package io.gameharness.survival;

import java.util.function.Predicate;
import net.minecraft.block.BedBlock;
import net.minecraft.block.BlockState;
import net.minecraft.block.enums.BedPart;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.item.BedItem;
import net.minecraft.item.Item;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.EmptyBlockView;
import net.minecraft.world.World;

/** A local, witnessed sleep attempt. Never claims a bed just because one is nearby. */
final class BedRest {
    enum Result { RUNNING, COMPLETED, FAILED }
    private enum Phase { FIND, PLACE, CONFIRM, USE, ENTER, PACK, PICKUP }
    private static final Pathfinder.Options WALK = new Pathfinder.Options(
        false, false, false, false, false, true, 1, 0);

    record Site(BlockPos foot, Direction facing) {
        BlockPos head() { return foot.offset(facing); }
        Vec3d aim() { return foot.toBottomCenterPos().offset(facing, 0.20); }

        // The server uses player yaw, not the side clicked, to extend the bed.
        boolean aligned(Vec3d eye) {
            Vec3d delta = aim().subtract(eye);
            double forward = delta.x * facing.getOffsetX() + delta.z * facing.getOffsetZ();
            double side = delta.z * facing.getOffsetX() - delta.x * facing.getOffsetZ();
            return forward > Math.abs(side) * 1.15 && delta.lengthSquared() <= Motor.REACH_SQ;
        }

        boolean matches(BlockPos pos, BedPart part, Direction direction) {
            return direction == facing && pos.equals(part == BedPart.FOOT ? foot : head());
        }
    }

    private final MinecraftClient client;
    private final Motor motor;
    private final Perception perception;
    private final GuiHands gui;
    private final RouteExecutor route;
    private final Pathfinder pathfinder = new Pathfinder();
    private Result result = Result.FAILED;
    private String status = "";
    private Phase phase;
    private SleepReceipt sleep;
    private int ticks;
    private boolean portable, swapping, retired;
    private float scanYaw;
    private Site site;
    private Item item;
    private int countBefore;
    private BlockPos retained, cut;

    BedRest(MinecraftClient client, Motor motor, Perception perception, GuiHands gui) {
        this.client = client;
        this.motor = motor;
        this.perception = perception;
        this.gui = gui;
        route = new RouteExecutor(client, motor, perception);
    }

    void begin(boolean portable, BlockPos knownOwnedBed) {
        reset();
        this.portable = portable;
        retained = knownOwnedBed == null ? null : knownOwnedBed.toImmutable();
        result = Result.RUNNING;
        advance(retained == null ? Phase.FIND : Phase.USE, "checking sleeping spot");
    }

    BlockPos retainedBed() { return retained; }
    String status() { return status; }

    void retire() { retired = true; }

    void reset() {
        if (swapping && !retired) gui.abort();
        retired = false;
        swapping = false;
        route.clear();
        retained = cut = null;
        site = null;
        sleep = null;
        item = null;
        result = Result.FAILED;
        status = "";
    }

    static boolean night(long timeOfDay) {
        long time = Math.floorMod(timeOfDay, 24000L);
        return time >= 12542 && time < 23460;
    }

    /** A sleep pose at this bed followed by an awake, daylight tick is the receipt.
     * The server can process a use without sleeping, and wake before the time sync. */
    static final class SleepReceipt {
        private final BlockPos head;
        private boolean entered;
        private int waiting;

        SleepReceipt(BlockPos head) { this.head = head; }

        Result observe(boolean sleeping, BlockPos sleepingAt, boolean dark) {
            if (sleeping) {
                entered |= head.equals(sleepingAt);
                waiting = 0;
                return Result.RUNNING;
            }
            if (entered && !dark) return Result.COMPLETED;
            return ++waiting <= 40 ? Result.RUNNING : Result.FAILED;
        }
    }

    Result tick(int currentTick) {
        if (result != Result.RUNNING) return result;
        var player = client.player;
        var world = client.world;
        if (player == null || !player.isAlive() || world == null || world.getRegistryKey() != World.OVERWORLD
                || !world.getDimension().bedWorks()) return fail("sleep requires the Overworld");
        ticks++;
        boolean dark = night(world.getTimeOfDay());
        if (phase == Phase.ENTER) {
            // Never dismiss the sleeping chat screen or send a second click.
            Result receipt = sleep.observe(player.isSleeping(), player.getSleepingPosition().orElse(null), dark);
            if (receipt == Result.FAILED) {
                return fail(sleep.entered ? "woke before dawn" : "sleep rejected: check for monsters or obstruction");
            }
            if (receipt == Result.RUNNING) {
                if (sleep.entered) status = "sleeping until dawn";
                return result;
            }
            if (retired || !portable) return complete("slept until dawn, left camp bed in place");
            advance(Phase.PACK, "packing bed after dawn");
        }
        if (player.isSleeping()) return result;
        // Account for the previous action even when a new threat prevents the next one.
        if (phase == Phase.CONFIRM && GuiHands.countItem(player, item) < countBefore && matches(site.foot())) {
            retained = site.foot();
        }
        if (phase == Phase.PACK && cut != null && !matches(cut)) {
            retained = null;
            advance(Phase.PICKUP, "collecting dropped bed");
        }
        if (phase == Phase.PICKUP && GuiHands.countItem(player, item) > countBefore) {
            route.clear();
            return complete("slept until dawn and recovered bed");
        }
        if (retired && phase != Phase.PICKUP) {
            if (phase == Phase.CONFIRM && retained == null && ticks <= 36) return result;
            return fail("sleep order retired");
        }
        if (!dark && phase != Phase.PACK && phase != Phase.PICKUP) return fail("not nighttime");
        if (player.isOnFire() || player.isInLava() || player.isTouchingWater() || player.hasVehicle()
                || player.hurtTime > 0 || currentTick - perception.lastHurtTick() < 40
                || perception.isCombatFlowActive() || perception.hasIncomingArrow()
                || hazard(player.getBlockPos()) || threatened(player)) return fail("unsafe to tend bed");
        if (swapping) {
            if (gui.isBusy()) {
                gui.tick();
                return result;
            }
            if (gui.state() != GuiHands.State.DONE) return fail("could not move bed to hotbar");
            gui.acknowledgeDone();
            swapping = false;
            ticks = 1;
        }
        if (ticks > 120) return fail(status + " timed out");
        if (client.currentScreen != null || player.isUsingItem() || gui.isBusy()) return result;
        if (route.hasPlan()) {
            var movement = route.tick(currentTick, false);
            if (movement == RouteExecutor.Status.INVALIDATED || movement == RouteExecutor.Status.STUCK) {
                return fail("bed approach blocked");
            }
            return result;
        }
        if (!player.isOnGround()) return result;
        return switch (phase) {
            case FIND -> find(player);
            case PLACE -> place(player);
            case CONFIRM -> confirm(player);
            case USE, PACK -> tend(player);
            case PICKUP -> pickup(player);
            default -> throw new IllegalStateException("unexpected sleep phase: " + phase);
        };
    }

    private boolean threatened(ClientPlayerEntity player) {
        BlockPos target = site != null ? site.head() : retained;
        for (var mob : perception.visibleHostiles()) {
            if (mob.squaredDistanceTo(player) <= 16 * 16 || target != null
                    && mob.squaredDistanceTo(target.toBottomCenterPos()) <= 14 * 14) return true;
        }
        return false;
    }

    private boolean hazard(BlockPos pos) {
        for (int x = pos.getX() - 1; x <= pos.getX() + 1; x++) {
            for (int y = pos.getY() - 1; y <= pos.getY() + 1; y++) {
                for (int z = pos.getZ() - 1; z <= pos.getZ() + 1; z++) {
                    if (Perception.isHazardBlock(perception.getObserved(x, y, z))) return true;
                }
            }
        }
        return false;
    }

    boolean canPlace(ClientPlayerEntity player) {
        return !hazard(player.getBlockPos())
            && chooseSite(player.getEyePos(), player.getBlockPos(), player.getYaw(), this::free) != null;
    }

    private Result find(ClientPlayerEntity player) {
        if (item == null) {
            scanYaw = player.getYaw();
            for (int i = 0; i < 36; i++) {
                var stack = player.getInventory().getStack(i);
                if (stack.getItem() instanceof BedItem) {
                    item = stack.getItem();
                    break;
                }
            }
            if (item == null) return fail("no bed in inventory");
            if (motor.findHotbarItem(item) < 0) {
                status = "moving bed to hotbar";
                swapping = gui.startHotbarSwap(stack -> stack.isOf(item));
                return swapping ? result : fail("could not start bed swap");
            }
        }
        if (ticks > 72) return fail("no clear supported two-block sleeping spot");
        site = chooseSite(player.getEyePos(), player.getBlockPos(), player.getYaw(), this::free);
        if (site == null) {
            status = "looking for level ground for bed";
            motor.lookAtAngles(scanYaw + 90 * ((ticks - 1) / 18), 29, Motor.LookMode.SCAN);
            return result;
        }
        return advance(Phase.PLACE, "placing bed");
    }

    static Site chooseSite(Vec3d eye, BlockPos feet, float yaw, Predicate<BlockPos> free) {
        Site best = null;
        double score = Double.POSITIVE_INFINITY;
        for (Direction facing : Direction.Type.HORIZONTAL) {
            double turn = Math.abs(MathHelper.wrapDegrees(yaw - facing.getPositiveHorizontalDegrees()));
            for (int distance = 1; distance <= 2; distance++) {
                BlockPos middle = feet.offset(facing, distance);
                for (int side = -1; side <= 1; side++) {
                    double cost = turn + distance * 30 + Math.abs(side) * 15;
                    if (cost >= score) continue;
                    Site candidate = new Site(middle.offset(facing.rotateYClockwise(), side), facing);
                    if (candidate.aligned(eye) && free.test(candidate.foot()) && free.test(candidate.head())) {
                        best = candidate;
                        score = cost;
                    }
                }
            }
        }
        return best;
    }

    private boolean free(BlockPos pos) {
        BlockState cell = perception.getObserved(pos);
        if (cell == null || !cell.isAir() || !clearAbove(pos)) return false;
        BlockPos floor = pos.down();
        BlockState ground = perception.getObserved(floor);
        if (!Perception.isSolidSupport(ground)
                || !ground.isSideSolidFullSquare(EmptyBlockView.INSTANCE, floor, Direction.UP)) return false;
        Box space = new Box(pos);
        if (client.player.getBoundingBox().intersects(space) || hazard(pos)) return false;
        for (var entity : perception.visibleLiving()) if (entity.getBoundingBox().intersects(space)) return false;
        return true;
    }

    private boolean clearAbove(BlockPos pos) {
        BlockState above = perception.getObserved(pos.up());
        return above != null && above.isAir();
    }

    private Result place(ClientPlayerEntity player) {
        int slot = motor.findHotbarItem(item);
        if (slot < 0 || !free(site.foot()) || !free(site.head()) || !site.aligned(player.getEyePos())) {
            return fail("bed placement no longer clear");
        }
        if (ticks > 40) return fail("could not reach bed support");
        // Sneak only for placement, so a workstation floor can't steal the click.
        motor.requestSneak();
        motor.lookAtPoint(site.aim(), Motor.LookMode.FINE);
        if (!player.isSneaking() || player.getHorizontalFacing() != site.facing()
                || motor.currentAimErrorDeg() > 3 || !onTarget(player, site.foot().down())) return result;
        countBefore = GuiHands.countItem(player, item);
        if (motor.placeBlockAgainst(site.foot().down(), Direction.UP, site.aim(), slot)) {
            return advance(Phase.CONFIRM, "checking bed placement");
        }
        return result;
    }

    private Result confirm(ClientPlayerEntity player) {
        if (ticks > 36) return fail("bed placement unconfirmed");
        if (ticks >= 3 && retained != null && matches(site.foot()) && matches(site.head())
                && GuiHands.countItem(player, item) < countBefore) return advance(Phase.USE, "settling into bed");
        motor.lookAtPoint((retained == null ? site.foot() : site.head()).toCenterPos(), Motor.LookMode.FINE);
        return result;
    }

    private boolean matches(BlockPos pos) {
        BlockState state = perception.getObserved(pos);
        return state != null && state.getBlock() instanceof BedBlock bed && bed.asItem() == item
            && site.matches(pos, state.get(BedBlock.PART), state.get(BedBlock.FACING));
    }

    private boolean onTarget(ClientPlayerEntity player, BlockPos pos) {
        return client.crosshairTarget instanceof BlockHitResult hit && hit.getType() == HitResult.Type.BLOCK
            && hit.getBlockPos().equals(pos) && player.getEyePos().squaredDistanceTo(hit.getPos()) <= Motor.REACH_SQ;
    }

    private Result tend(ClientPlayerEntity player) {
        if (player.getPos().squaredDistanceTo(retained.toBottomCenterPos()) > 8) {
            return approach(player, retained, 1.5);
        }
        BlockState known = perception.getObserved(retained);
        if (known == null || !(known.getBlock() instanceof BedBlock bed)) {
            motor.lookAtPoint(retained.toCenterPos(), Motor.LookMode.FINE);
            if (known != null && (retained.getSquaredDistance(player.getBlockPos()) <= 1
                    || onTarget(player, retained) || onTarget(player, retained.down()))) {
                retained = null;
                return fail("remembered bed missing");
            }
            return result;
        }
        if (site == null) {
            Direction facing = known.get(BedBlock.FACING);
            site = new Site(known.get(BedBlock.PART) == BedPart.FOOT ? retained : retained.offset(facing.getOpposite()), facing);
            item = bed.asItem();
        }
        BlockPos foot = site.foot(), head = site.head();
        if (hazard(foot) || hazard(head)) return fail("hazard next to bed");
        for (int half = 0; half < 2; half++) {
            BlockPos pos = half == 0 ? foot : head;
            if (!matches(pos) || !clearAbove(pos) || perception.getObserved(pos).get(BedBlock.OCCUPIED)) {
                // The occupied flag can lag wake-up, especially on the farther half.
                motor.lookAtPoint(pos.toCenterPos(), Motor.LookMode.FINE);
                return ticks > 60 ? fail("bed changed, occupied or obstructed") : result;
            }
        }
        BlockPos target = cut != null ? cut : motor.findAimPoint(foot) != null ? foot : head;
        motor.lookAtPoint(target.toCenterPos(), Motor.LookMode.FINE);
        if (!onTarget(player, target) || player.isSneaking()) return result;
        if (phase == Phase.USE) {
            if (motor.interactBlock(target)) {
                motor.clearAim();
                sleep = new SleepReceipt(head);
                return advance(Phase.ENTER, "waiting for sleep confirmation");
            }
        } else {
            if (player.getInventory().getEmptySlot() < 0) return fail("inventory full; left bed in place");
            if (cut == null) {
                cut = target;
                countBefore = GuiHands.countItem(player, item);
            }
            motor.minePassage(cut, () -> !retired && phase == Phase.PACK && target.equals(cut)
                && player.getInventory().getEmptySlot() >= 0);
        }
        return result;
    }

    private Result pickup(ClientPlayerEntity player) {
        if (ticks > 80) return fail("bed pickup unconfirmed");
        Vec3d target = cut.toBottomCenterPos();
        for (var drop : perception.visibleDrops()) {
            if (drop.getStack().isOf(item) && drop.squaredDistanceTo(target) <= 9) {
                target = drop.getPos();
                break;
            }
        }
        motor.lookAtPoint(target, Motor.LookMode.NORMAL);
        // A dropped bed pops upward before settling; don't route to midair.
        if (ticks < 12) return result;
        BlockPos cell = BlockPos.ofFloored(target);
        if (!cell.equals(player.getBlockPos())) return approach(player, cell, 0);
        motor.moveToward(target, false, false, false, false);
        return result;
    }

    private Result approach(ClientPlayerEntity player, BlockPos target, double range) {
        if (target.getSquaredDistance(player.getBlockPos()) > 12 * 12) return fail("bed too far away");
        var plan = pathfinder.search(perception, player, player.getBlockPos(), Pathfinder.Goal.near(target, range), WALK);
        if (!plan.complete() || plan.isEmpty() || plan.steps().size() > 16) return fail("no safe path to bed");
        for (var step : plan.steps()) {
            if (step.kind() == Pathfinder.MoveKind.SWIM || hazard(step.to())) return fail("unsafe path to bed");
        }
        route.setPlan(plan);
        return result;
    }

    private Result advance(Phase next, String message) {
        phase = next;
        ticks = 0;
        status = message;
        return result;
    }

    private Result fail(String reason) {
        if (swapping) gui.abort();
        swapping = false;
        route.clear();
        status = reason;
        return result = Result.FAILED;
    }

    private Result complete(String message) {
        status = message;
        return result = Result.COMPLETED;
    }
}
