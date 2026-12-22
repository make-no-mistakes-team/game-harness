package io.gameharness.survival;

import java.util.function.Predicate;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.entity.vehicle.AbstractBoatEntity;
import net.minecraft.item.Item;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

/** Surface transport only. A boat drop and its recovery belong exclusively to SafeDescent. */
final class BoatCrossing {
    record Launch(BlockPos water, double bearing, BlockPos destination, double course) {
        Launch(BlockPos water, double bearing, BlockPos destination) {
            this(water, bearing, destination, bearing);
        }
    }
    private enum Phase { IDLE, AIM, BOARD, ROW, LEAVE, RECOVER }
    private static final double[] OFFSETS = { 0, 0.30, -0.30 };
    private static final double HALF_WIDTH = 1.375 / 2;
    private static final double HEIGHT = 0.5625;
    private Phase phase = Phase.IDLE;
    private Launch launch;
    private BlockPos water;
    private BlockPos arrival;
    private Vec3d approach;
    private Vec3d contact;
    private Item launchedItem;
    private int carried;
    private BoatRecovery recovery;
    private boolean recovered;
    private int aimSince;
    private int steps;
    private int attempts;
    private float lastYaw;
    private String failure;
    private int since;
    private int retryAfter;
    private int boatId;
    private int boatsBefore;
    private Vec3d boatPos;
    private double bearing;
    private int stalled;
    private String status;

    boolean active() { return phase != Phase.IDLE; }
    boolean ready(int tick) { return !active() && tick >= retryAfter; }
    String status() { return status; }
    double bearing() { return arrival == null ? bearing : launch.course(); }
    String failure() { return failure; }
    BlockPos arrival() { return arrival; }
    boolean rowing(ClientPlayerEntity player) {
        return phase == Phase.ROW && player.getVehicle() instanceof AbstractBoatEntity boat && boat.getId() == boatId;
    }

    void aimCourse(double axis) {
        if (phase != Phase.ROW || launch.destination() != null) return;
        // Don't continue on the previous tangent after a large revision.
        if (Math.cos(bearing - axis) < .7) bearing = axis;
        launch = new Launch(launch.water(), launch.bearing(), null, axis);
    }

    void restOars(ClientPlayerEntity player, Motor motor) {
        if (!rowing(player)) return;
        motor.steerBoat(false, false, false, false);
        stalled = 0;
        lastYaw = player.getVehicle().getYaw();
        boatPos = player.getVehicle().getPos();
    }

    boolean recovering() { return phase == Phase.RECOVER; }
    boolean recovered() { return recovered; }

    /** Only the hull matched to our placement debit and actual boarding. */
    Item mountedBoat(AbstractBoatEntity boat) {
        return (phase == Phase.ROW || phase == Phase.LEAVE) && boat.getId() == boatId ? launchedItem : null;
    }

    /** A player can stand anywhere in the launch cell. In each row the
     * hull extends half a width sideways and sweeps up to another whole
     * row plus half a width along the oblique bearing. */
    static int surveyWidth(double slope) {
        return (int) Math.ceil(HALF_WIDTH + (1 + HALF_WIDTH) * slope);
    }

    static Launch channelLaunch(Vec3d pos, BlockPos bank, int waterY, ShoreExit.Probe probe) {
        double dx = bank.getX() + 0.5 - pos.x, dz = bank.getZ() + 0.5 - pos.z;
        double distance = Math.hypot(dx, dz);
        if (distance < 10) return null;
        double angle = Math.atan2(dz, dx);
        if (!ShoreExit.dry(bank, probe) || !ShoreExit.continuation(bank, angle, probe)) return null;
        Vec3d approach = Vec3d.ofBottomCenter(bank).add(-1.8 * dx / distance, 0, -1.8 * dz / distance);
        return lane(pos, angle, waterY, approach, bank, probe);
    }

    private static Launch lane(Vec3d pos, double angle, int level, Vec3d end, BlockPos bank, ShoreExit.Probe probe) {
        double dx = Math.cos(angle), dz = Math.sin(angle);
        // The hull can fit off-center in the first water column even though its
        // center would overlap the bank. Up to two witnessed steps precede use.
        for (double d = 2.1; d <= 3.6; d += 0.5) {
            Vec3d start = pos.add(dx * d, 0, dz * d);
            BlockPos water = BlockPos.ofFloored(start.x, level, start.z);
            if (openWater(water, probe) && ShoreExit.clearLane(start, end, level, HALF_WIDTH, true, probe)) {
                return new Launch(water, angle, bank);
            }
        }
        return null;
    }

    static Launch launch(Vec3d pos, double bearing, boolean explicit, ShoreExit.Probe probe) {
        // Pick a course from witnessed water. The click itself is selected separately:
        // the first visible surface may be too close to the bank for a 1.375-wide hull.
        // A request to use a boat still needs room to row out of the bay.
        // Try the closer headings first. Keep the requested course even
        // when only an angled launch can get the bow clear of the shore.
        for (int i = 0; i <= (explicit ? 8 : 4); i++) {
            double angle = bearing + (i % 2 == 0 ? 1 : -1) * ((i + 1) / 2) * Math.PI / (explicit ? 16 : 8);
            double dx = Math.cos(angle), dz = Math.sin(angle);
            Vec3d end = pos.add(dx * 10, 0, dz * 10);
            for (int dy = 0; dy >= -2; dy--) {
                Launch plan = lane(pos, angle, (int) Math.floor(pos.y) + dy, end, null, probe);
                if (plan != null) return new Launch(plan.water(), angle, null, bearing);
            }
        }
        return null;
    }

    private static boolean openWater(BlockPos p, ShoreExit.Probe probe) {
        return ShoreExit.breathable(p, probe);
    }

    // BoatItem creates the hull with its bottom at the actual ray contact, not at
    // the center of the water block. It then settles with its rim just above water.
    static Box hull(Vec3d p) {
        return new Box(p.x - HALF_WIDTH, p.y, p.z - HALF_WIDTH, p.x + HALF_WIDTH, p.y + HEIGHT, p.z + HALF_WIDTH);
    }

    static Vec3d boardingPoint(Vec3d eye, Vec3d p) {
        return p.add(MathHelper.clamp(eye.x - p.x, -0.56, 0.56), 0.055,
            MathHelper.clamp(eye.z - p.z, -0.56, 0.56));
    }

    private static boolean boardable(Vec3d eye, Vec3d p, double reach) {
        return Math.max(Math.abs(eye.x - p.x), Math.abs(eye.z - p.z)) > HALF_WIDTH + 0.35
            && eye.squaredDistanceTo(boardingPoint(eye, p)) < reach * reach;
    }

    static Vec3d findAim(Vec3d eye, BlockPos water, double height, double blockReach,
                         double entityReach, Predicate<Vec3d> clear) {
        Vec3d center = Vec3d.ofBottomCenter(water).add(0, height, 0);
        for (double x : OFFSETS) for (double z : OFFSETS) {
            Vec3d p = center.add(x, 0, z);
            if (eye.y > p.y && eye.squaredDistanceTo(p) <= blockReach * blockReach
                    && boardable(eye, p, entityReach) && clear.test(p)) return p;
        }
        return null;
    }

    static boolean matchesTop(BlockHitResult hit, BlockPos water) {
        return hit.getType() == HitResult.Type.BLOCK && hit.getSide() == Direction.UP
            && !hit.isInsideBlock() && hit.getBlockPos().equals(water);
    }

    static BlockPos bankStep(BlockPos feet, BlockPos water, ShoreExit.Probe probe) {
        BlockPos best = null;
        double distance = feet.getSquaredDistance(water);
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos p = feet.offset(side);
            if (!ShoreExit.dry(p, probe)) {
                if (probe.at(p.up()) != ShoreExit.Cell.OPEN || !ShoreExit.dry(p.down(), probe)) continue;
                p = p.down();
            }
            if (p.getSquaredDistance(water) < distance) {
                distance = p.getSquaredDistance(water);
                best = p;
            }
        }
        return best;
    }

    // At a high lip the item ray may clear the bank while the shorter ray to the
    // near rim still hits dirt. Edge forward on the same supported tile, crouched.
    static Vec3d approach(Vec3d pos, BlockPos water, ShoreExit.Probe probe) {
        BlockPos feet = BlockPos.ofFloored(pos);
        BlockPos step = bankStep(feet, water, probe);
        if (step == null) {
            if (!ShoreExit.dry(feet, probe)) return null;
            step = feet;
        }
        if (step.getY() < feet.getY()) return Vec3d.ofBottomCenter(step);
        Vec3d goal = Vec3d.ofBottomCenter(step).add(0.27 * Integer.signum(water.getX() - step.getX()),
            0, 0.27 * Integer.signum(water.getZ() - step.getZ()));
        return goal.squaredDistanceTo(pos) > 0.04 ? goal : null;
    }

    static boolean newHull(Vec3d contact, Vec3d boat, int boatAge, int elapsed, int before, int now) {
        return before - now == 1 && boatAge <= elapsed + 1 && Math.abs(boat.y - contact.y) < 0.8
            && Math.hypot(boat.x - contact.x, boat.z - contact.z) < 0.75;
    }

    static Vec3d recoveryAim(Vec3d feet, Vec3d hull, double onward) {
        // Dismount can leave us standing on the hull. Looking straight down
        // at its centre makes a few centimetres of drift reverse the camera.
        if (Math.hypot(feet.x - hull.x, feet.z - hull.z) >= .35) return hull;
        return hull.add(.5 * Math.cos(onward), 0, .5 * Math.sin(onward));
    }

    static float steeringError(float delta, float yaw, float previousYaw) {
        // Steering accelerates the hull; counter-steer before the bow overshoots.
        return delta - MathHelper.wrapDegrees(yaw - previousYaw) * 4;
    }

    static BlockPos landing(Vec3d pos, int y, double bearing, ShoreExit.Probe probe) {
        for (int d = 1; d <= 4; d++) {
            BlockPos p = BlockPos.ofFloored(pos.x + Math.cos(bearing) * d, y, pos.z + Math.sin(bearing) * d);
            if (openWater(p, probe)) continue;
            // The exposed upper support can hide its own submerged base. It
            // still needs two open cells above it and a witnessed onward tread.
            if (probe.at(p.up()) == ShoreExit.Cell.SOLID) p = p.up(2);
            else if (probe.at(p) == ShoreExit.Cell.SOLID) p = p.up();
            return ShoreExit.dry(p, probe) && ShoreExit.continuation(p, bearing, probe) ? p : null;
        }
        return null;
    }

    static BlockPos nearbyLanding(Vec3d pos, int y, double bearing, ShoreExit.Probe probe) {
        for (int i = 0; i <= 6; i++) {
            double angle = bearing + (i % 2 == 0 ? 1 : -1) * ((i + 1) / 2) * Math.PI / 8;
            BlockPos bank = landing(pos, y, angle, probe);
            if (bank == null) continue;
            Vec3d end = Vec3d.ofBottomCenter(bank);
            double dx = end.x - pos.x, dz = end.z - pos.z;
            double distance = Math.hypot(dx, dz);
            if (distance <= 1.9 || ShoreExit.clearLane(pos, end.add(-1.4 * dx / distance, 0, -1.4 * dz / distance),
                    y, HALF_WIDTH, true, probe)) return bank;
        }
        return null;
    }

    private static boolean roomToRow(Vec3d pos, int level, double angle, ShoreExit.Probe probe) {
        double dx = Math.cos(angle), dz = Math.sin(angle);
        return ShoreExit.clearLane(pos.add(.7 * dx, 0, .7 * dz),
            pos.add(3.5 * dx, 0, 3.5 * dz), level, HALF_WIDTH, true, probe);
    }

    record Helm(double bearing, BlockPos bank) {}

    /** A landing beside open water is not an interruption to an onward
     * course. Use the flanks to get past a headland or to exit a real stop. */
    static Helm helm(Vec3d pos, Launch launch, double current, int stalled, ShoreExit.Probe probe) {
        int level = launch.water().getY();
        double axis = launch.destination() == null ? launch.course()
            : Math.atan2(launch.destination().getZ() + .5 - pos.z, launch.destination().getX() + .5 - pos.x);
        if (stalled < 24 && roomToRow(pos, level, axis, probe)) return new Helm(axis, null);
        double heading = launch.destination() == null ? current : axis;
        if (stalled != 24 && stalled != 48 && roomToRow(pos, level, heading, probe)) return new Helm(heading, null);
        BlockPos bank = landing(pos, level, heading, probe);
        boolean offCourse = Math.cos(heading - axis) < .94;
        if (launch.destination() == null && (bank == null || offCourse) && stalled < 50) {
            for (int i = 1; i <= 4; i++) {
                double flank = axis + (i % 2 == 0 ? 1 : -1) * ((i + 1) / 2) * Math.PI / 8;
                if (stalled >= 24 && Math.cos(flank - current) > .98) continue;
                if (roomToRow(pos, level, flank, probe)) return new Helm(flank, null);
            }
        }
        BlockPos bow = BlockPos.ofFloored(pos.x + Math.cos(heading), level, pos.z + Math.sin(heading));
        if (bank == null && (stalled >= 20 || !openWater(bow, probe))) {
            bank = nearbyLanding(pos, level, axis, probe);
        }
        // Never turn straight back to the launch lip on an incomplete
        // first view. If the hull really is stuck, allow a safe way off.
        if (bank != null && launch.destination() == null && stalled < 20
                && TerrainPassage.gain(launch.water(), bank, launch.course()) < 4) bank = null;
        if (bank != null) heading = Math.atan2(bank.getZ() + .5 - pos.z, bank.getX() + .5 - pos.x);
        return new Helm(heading, bank);
    }

    void start(Launch plan, int boats, int tick) {
        launch = plan;
        bearing = plan.bearing();
        boatsBefore = boats;
        boatId = -1;
        recovery = null;
        recovered = false;
        phase = Phase.AIM;
        since = tick;
        water = arrival = null;
        approach = contact = null;
        aimSince = tick + 5;
        failure = null;
        steps = attempts = 0;
        stalled = 0;
    }

    private void stop(int tick) {
        phase = Phase.IDLE;
        retryAfter = tick + (failure == null ? 120 : 10);
    }

    private void fail(int tick, String reason) {
        status = failure = reason;
        stop(tick);
    }

    private static BlockHitResult useRay(ClientPlayerEntity player, Vec3d eye, Vec3d direction) {
        return player.getWorld().raycast(new RaycastContext(eye, eye.add(direction.multiply(player.getBlockInteractionRange())),
            RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.ANY, player));
    }

    private static boolean clearLaunch(ClientPlayerEntity player, Vec3d eye, Vec3d hit) {
        if (!boardable(eye, hit, player.getEntityInteractionRange())
                || !player.getWorld().isSpaceEmpty(hull(hit))) return false;
        return player.getWorld().raycast(new RaycastContext(eye, boardingPoint(eye, hit),
            RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, player)).getType() == HitResult.Type.MISS;
    }

    private boolean clearBow(Vec3d point, ShoreExit.Probe probe) {
        return ShoreExit.clearLane(point, point.add(Math.cos(bearing), 0, Math.sin(bearing)),
            launch.water().getY(), HALF_WIDTH, true, probe);
    }

    private boolean choosePoint(ClientPlayerEntity player, Perception sight, ShoreExit.Probe probe) {
        Vec3d eye = player.getEyePos();
        for (BlockPos candidate : BlockPos.iterateOutwards(launch.water(), 2, 0, 2)) {
            if (candidate.equals(water) || !openWater(candidate, probe)) continue;
            double forward = (candidate.getX() + 0.5 - eye.x) * Math.cos(bearing)
                + (candidate.getZ() + 0.5 - eye.z) * Math.sin(bearing);
            if (forward < 0.7) continue;
            double height = sight.getObserved(candidate).getFluidState().getHeight();
            Vec3d point = findAim(eye, candidate, height, player.getBlockInteractionRange(),
                player.getEntityInteractionRange(), p -> {
                    var hit = useRay(player, eye, p.subtract(eye).normalize());
                    return matchesTop(hit, candidate) && clearBow(hit.getPos(), probe) && clearLaunch(player, eye, hit.getPos());
                });
            if (point == null) continue;
            water = candidate.toImmutable();
            contact = point;
            return true;
        }
        return false;
    }

    private void aim(MinecraftClient client, Motor motor, Perception sight, ShoreExit.Probe probe, int tick) {
        ClientPlayerEntity player = client.player;
        int slot = motor.findHotbarBoat();
        if (slot < 0 || client.interactionManager == null) {
            fail(tick, "boat no longer available to launch");
            return;
        }
        player.getInventory().selectedSlot = slot;
        if (approach != null) {
            Vec3d goal = approach;
            if (!ShoreExit.dry(BlockPos.ofFloored(goal), probe) || tick - aimSince >= 32) {
                fail(tick, "boat launch step blocked");
                return;
            }
            if (!player.isOnGround() || player.getPos().squaredDistanceTo(goal) > 0.035) {
                status = "stepping to a clear boat launch";
                motor.moveToward(goal, false, false, player.getY() == goal.y, true);
                return;
            }
            approach = null;
            water = null;
            aimSince = tick + 3;
        }
        if (tick < aimSince) {
            // Let walking momentum and crouched eye height settle while acquiring the lip.
            status = "checking boat launch clearance";
            motor.lookAtPoint(Vec3d.ofBottomCenter(launch.water()).add(0, 0.89, 0), Motor.LookMode.FINE);
            return;
        }
        if (contact == null || tick - aimSince >= 18) {
            if (attempts >= 3) {
                fail(tick, "boat launch blocked: no clear water hit");
                return;
            }
            aimSince = tick;
            if (!choosePoint(player, sight, probe)) {
                if (player.isOnGround() && steps < 2 && !player.isTouchingWater()) {
                    approach = approach(player.getPos(), launch.water(), probe);
                }
                if (approach == null) {
                    fail(tick, "boat launch blocked: no reachable clear hull");
                } else {
                    steps++;
                    status = "repositioning for boat launch";
                    contact = null;
                }
                return;
            }
            attempts++;
        }
        status = "aiming at clear water for boat launch";
        motor.lookAtPoint(contact, Motor.LookMode.FINE);
        Vec3d eye = player.getEyePos();
        var hit = useRay(player, eye, player.getRotationVector(player.getPitch(), player.getYaw()));
        if (!matchesTop(hit, water) || hit.getPos().squaredDistanceTo(contact) > 0.10
                || !openWater(water, probe) || !client.world.getFluidState(water).isIn(FluidTags.WATER)
                || !clearBow(hit.getPos(), probe) || !clearLaunch(player, eye, hit.getPos()) || client.crosshairTarget instanceof EntityHitResult
                || player.isUsingItem() || player.isSneaking()) return;
        launchedItem = player.getMainHandStack().getItem();
        carried = GuiHands.countItem(player, launchedItem);
        if (!client.interactionManager.interactItem(player, Hand.MAIN_HAND).isAccepted()) {
            contact = null;
            status = "boat placement rejected; changing launch point";
            return;
        }
        player.swingHand(Hand.MAIN_HAND);
        contact = hit.getPos();
        phase = Phase.BOARD;
        since = tick;
    }

    private void board(MinecraftClient client, Motor motor, int tick) {
        ClientPlayerEntity player = client.player;
        motor.lookAtPoint(boardingPoint(player.getEyePos(), contact), Motor.LookMode.FINE);
        status = "waiting for the launched boat";
        int count = SafeDescent.countBoats(player);
        if (count != boatsBefore - 1) return;
        status = "boarding the launched boat";
        if (!(client.crosshairTarget instanceof EntityHitResult hit) || !(hit.getEntity() instanceof AbstractBoatEntity boat)
                || !boat.isAlive() || boat.hasPassengers() || player.isSneaking()
                || !player.canInteractWithEntity(boat, 0) || client.interactionManager == null) return;
        if (boatId == -1 && newHull(contact, boat.getPos(), boat.age, tick - since, boatsBefore, count)
                && boat.getPickBlockStack().isOf(launchedItem)) boatId = boat.getId();
        if (boat.getId() == boatId && (tick - since) % 3 == 1
                && client.interactionManager.interactEntity(player, boat, Hand.MAIN_HAND).isAccepted()) {
            player.swingHand(Hand.MAIN_HAND);
        }
    }

    void tick(MinecraftClient client, Motor motor, Perception sight, ShoreExit.Probe probe, int tick) {
        ClientPlayerEntity player = client.player;
        int age = tick - since;
        if (phase == Phase.AIM || phase == Phase.BOARD) {
            // A successful client-side item use is only a prediction. Never click
            // again while waiting for the inventory debit, new hull and mount.
            if (player.getVehicle() instanceof AbstractBoatEntity boat && boat.getId() == boatId) {
                phase = Phase.ROW;
                since = tick;
                boatPos = boat.getPos();
                lastYaw = boat.getYaw();
                status = "boarded the launched boat";
                return;
            }
            if (age > (phase == Phase.AIM ? 90 : 42) || player.hasVehicle()) {
                fail(tick, phase == Phase.AIM ? "boat launch approach stalled"
                    : SafeDescent.countBoats(player) == boatsBefore ? "boat placement not confirmed"
                    : "launched boat could not be boarded");
                return;
            }
            if (player.isTouchingWater()) motor.requestJump();
            if (phase == Phase.AIM) aim(client, motor, sight, probe, tick);
            else board(client, motor, tick);
            return;
        }
        if (player.getVehicle() instanceof AbstractBoatEntity boat && boat.getId() == boatId) {
            Vec3d pos = boat.getPos();
            int level = launch.water().getY();
            if (phase == Phase.ROW) {
                double look = (tick & 3) == 0 ? launch.course() : bearing;
                ShoreExit.inspectBand(pos, level, look, (tick & 1) == 0 ? 1 : 4, sight);
            }
            var steer = helm(pos, launch, bearing, stalled, probe);
            BlockPos bank = steer.bank();
            bearing = steer.bearing();
            if (Math.hypot(pos.x - boatPos.x, pos.z - boatPos.z) >= 1.5) {
                boatPos = pos;
                stalled = 0;
            } else stalled++;
            boolean landed = bank != null && Math.hypot(bank.getX() + 0.5 - pos.x, bank.getZ() + 0.5 - pos.z)
                <= (stalled > 5 ? 1.9 : 1.6);
            if (phase == Phase.LEAVE || stalled > 80 || landed) {
                if (phase != Phase.LEAVE && landed) arrival = bank;
                if (phase != Phase.LEAVE && !landed) failure = "boat passage blocked; seeking a bank";
                status = "dismounting the boat";
                phase = Phase.LEAVE;
                boatPos = boat.getBoundingBox().getCenter();
                motor.requestSneak();
                return;
            }
            status = "rowing across open water";
            float delta = MathHelper.wrapDegrees((float) Math.toDegrees(bearing) - 90 - boat.getYaw());
            float turn = steeringError(delta, boat.getYaw(), lastYaw);
            lastYaw = boat.getYaw();
            BlockPos bow = BlockPos.ofFloored(pos.x + Math.cos(bearing), launch.water().getY(), pos.z + Math.sin(bearing));
            boolean open = openWater(bow, probe);
            motor.steerBoat((open || bank != null) && Math.abs(delta) < 38, false, turn < -5, turn > 5);
            // The hull is controlled by the paddles, not the crosshair.
            // Look down the course and notice a landing without tracking
            // every small steering correction or vertical wave.
            if (bank != null) motor.inspectFooting(Vec3d.ofBottomCenter(bank));
            else motor.lookAlongTravel((float) Math.toDegrees(bearing) - 90, open ? 6 : 16, 12);
            return;
        }
        if (phase != Phase.RECOVER) {
            if (arrival == null && failure == null) failure = "lost the boat before reaching a clear bank";
            phase = Phase.RECOVER;
            since = tick;
            age = 0;
            recovery = new BoatRecovery(boatId, launchedItem, boatPos, arrival, launch.course());
        }
        recovered = GuiHands.countItem(player, launchedItem) >= carried;
        if (recovered || !recovery.tick(client, motor, sight, probe, tick, age)) stop(tick);
        else status = recovery.status();
    }
}
