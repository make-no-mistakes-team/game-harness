package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.EndPortalFrameBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.Items;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.World;

/** Single uses stay separate from an explicitly budgeted overland search. */
final class EyeSearch {
    private final MinecraftClient client;
    private final Motor motor;
    private final Perception perception;
    private final GuiHands gui;
    private final List<EyeFlight.Bearing> bearings = new ArrayList<>();
    private Search search, suspended;
    private TaskRunner.Task paused;
    private EyeFlight previous;
    private EyeFlight flight;
    private Insertion insertion;
    private EndActivation activation, pausedActivation;
    private BlockPos frame;
    private boolean swapping;
    private int preparing;
    private float yaw;
    private String status = "ready";

    EyeSearch(MinecraftClient client, Motor motor, Perception perception, GuiHands gui) {
        this.client = client;
        this.motor = motor;
        this.perception = perception;
        this.gui = gui;
    }

    StrongholdDescent.Lead descentLead() { return StrongholdDescent.lead(previous, bearings); }

    String status() { return status; }
    boolean committed() { return swapping || flight != null || insertion != null || activation != null && activation.committed(); }

    static boolean searching(TaskRunner.Task task) {
        return task != null && task.kind() == TaskRunner.TaskKind.EYE && task.target() != null
            && task.target().startsWith("search:");
    }

    static final class Search {
        final int maxThrows, keepEyes;
        int throwsUsed, debits, recovered;
        EyeFlight.Leg leg;
        EyeLaunch launch = new EyeLaunch();
        private EyeFlight.Leg onward;
        private int detours;
        private double closest;
        private int advancedAt;

        private Search(int maxThrows, int keepEyes) {
            this.maxThrows = maxThrows;
            this.keepEyes = keepEyes;
        }

        static Search authorize(TaskRunner.Task task) {
            if (!searching(task) || !"model".equals(task.source()) || task.pos() != null
                    || task.count() < 1 || task.count() > 8 || !task.target().matches("search:(0|[1-9][0-9]?)"))
                return null;
            int reserve = Integer.parseInt(task.target().substring(7));
            return reserve <= 64 ? new Search(task.count(), reserve) : null;
        }

        boolean funded(int carried) {
            return leg == null && throwsUsed < maxThrows && carried > keepEyes;
        }

        String settle(EyeFlight flight, int carried, List<EyeFlight.Bearing> rays, int tick, boolean retiring) {
            if (!flight.paid()) return "failed";
            debits++;
            if (flight.recovered(carried)) recovered++;
            if (retiring) return "partial";
            if (flight.descending()) return "completed";
            if (flight.bearing() == null || flight.bearing().span() < EyeFlight.DIRECTION_SPAN) return "partial";
            launch = new EyeLaunch();
            travel(EyeFlight.nextLeg(rays), tick);
            return leg != null ? null : "partial";
        }

        void travel(EyeFlight.Leg next, int tick) {
            leg = next;
            onward = null;
            detours = 0;
            closest = Double.POSITIVE_INFINITY;
            advancedAt = tick;
        }

        boolean stalled(Vec3d pos, int tick) {
            double remaining = leg.remaining(pos);
            if (remaining < closest - 3) {
                closest = remaining;
                advancedAt = tick;
            }
            return tick - advancedAt > 160;
        }

        // Try the flanks of a stalled approach, then resume the same sighting.
        // Neither the detour nor its completion grants a throw.
        boolean detour(Vec3d pos, int tick) {
            if (detours >= 2) return false;
            if (onward == null) onward = leg;
            double distance = onward.remaining(pos);
            if (distance <= onward.radius() + 1.5) return false;
            double dx = (onward.x() - pos.x) / distance, dz = (onward.z() - pos.z) / distance;
            double side = ++detours == 1 ? 14 : -18;
            double along = Math.min(20, distance * .5);
            leg = new EyeFlight.Leg(pos.x + dx * along - dz * side, pos.z + dz * along + dx * side, 4, false);
            closest = Double.POSITIVE_INFINITY;
            advancedAt = tick;
            return true;
        }

        void arrived(int tick) {
            leg = onward;
            onward = null;
            closest = Double.POSITIVE_INFINITY;
            advancedAt = tick;
        }

        String report(String detail) {
            return detail + " (" + throwsUsed + "/" + maxThrows + " throws, " + debits
                + " debits, " + recovered + " recovered, reserve " + keepEyes + ")";
        }
    }

    String report(String detail) {
        if (activation != null) return activation.report(detail);
        return search == null ? detail : search.report(detail);
    }
    EyeFlight.Leg leg() { return search == null ? null : search.leg; }
    BlockPos stance() { return search == null ? null : search.launch.stance(); }
    void rejectStance() { search.launch.reject(); }
    Vec3d approach(int tick) {
        return search == null || flight == null || !flight.view.moving(tick) ? null : flight.approach();
    }
    Vec3d pickup(int tick) { return flight == null ? null : flight.pickup(tick); }

    private void rememberFlight() {
        if (flight != null && flight.paid()) {
            previous = flight;
            var bearing = flight.bearing();
            if (bearing != null) {
                if (bearings.size() >= 5) bearings.removeFirst();
                bearings.add(bearing);
            }
        }
        flight = null;
    }

    void finish(TaskRunner.Task task, boolean interrupted) {
        if (interrupted && activation != null && activation.owner == task) {
            activation.pause();
            pausedActivation = activation;
        }
        activation = null;
        if (interrupted && search != null) {
            suspended = search;
            paused = task;
        }
        rememberFlight();
        search = null;
        insertion = null;
        frame = null;
        swapping = false;
        preparing = 0;
    }

    // Only the original physical job can resume its grant after a meal.
    Search begin(TaskRunner.Task task, Vec3d from, int tick) {
        if (paused == task && suspended != null) {
            search = suspended;
            if (search.leg != null) search.advancedAt = tick;
        } else {
            search = Search.authorize(task);
            if (search != null && previous != null && !previous.descending() && previous.bearing() != null) {
                // Reuse a nearby deliberate locate instead of paying to repeat it.
                var ray = previous.bearing();
                if (Math.hypot(from.x - ray.x(), from.z - ray.z()) < 20)
                    search.travel(EyeFlight.nextLeg(bearings), tick);
            }
        }
        paused = null;
        suspended = null;
        return search;
    }

    void resetForLife() {
        finish(null, false);
        pausedActivation = null;
        paused = null;
        suspended = null;
        bearings.clear();
        previous = null;
        status = "ready";
    }

    boolean reading() { return flight != null; }

    /** The caller owns the ridden hull and has stopped inside the selected
     * measurement area. No new order, extra throw or new budget is created. */
    String afloat(TaskRunner.Task task, ClientPlayerEntity player, ClientWorld world, int tick, boolean retiring) {
        if (search == null || !searching(task)) return blocked("no active Eye search");
        if (search.leg != null && !retiring && flight == null) {
            search.arrived(tick);
            if (search.leg != null) return null;
        }
        return tick(task, player, world, tick, retiring, true, true);
    }

    String tick(TaskRunner.Task task, ClientPlayerEntity player, ClientWorld world, int tick, boolean retiring, boolean landed) {
        return tick(task, player, world, tick, retiring, landed, false);
    }

    private String tick(TaskRunner.Task task, ClientPlayerEntity player, ClientWorld world,
                        int tick, boolean retiring, boolean landed, boolean afloat) {
        if (!World.OVERWORLD.equals(world.getRegistryKey())) return blocked("Eyes need the Overworld");
        int carried = GuiHands.countItem(player, Items.ENDER_EYE);
        // A use can consume the last Eye. Settle it before asking for another item or slot.
        if (flight != null) return watch(player, tick, carried, retiring);
        if (insertion != null) return confirmFrame(tick, carried);
        if (activation != null && activation.committed()) {
            var stack = player.getInventory().getStack(activation.issuedSlot());
            int count = stack.isEmpty() ? 0 : stack.isOf(Items.ENDER_EYE) ? stack.getCount() : -1;
            perception.inspectChannelPoint(Vec3d.ofCenter(activation.issuedTarget()));
            var result = activation.settle(tick, carried, count, EndRing.Sight.of(perception), retiring);
            status = activation.status();
            return result;
        }
        if (gui.isBusy() || client.currentScreen != null) return null;
        int slot = motor.findHotbarItem(Items.ENDER_EYE);
        if (swapping) {
            swapping = false;
            gui.acknowledgeDone();
            if (search != null) search.launch.resetAim();
            if (slot < 0) return blocked("could not move an Eye to the hotbar");
        }
        if (retiring) return null;
        if (EndActivation.requested(task)) {
            if (!perception.observedEndFrames().contains(task.pos())) return blocked("need an observed End frame");
            if (activation == null && startActivation(task) == null) return blocked("invalid frame activation order");
            return activate(player, world, tick, carried, slot, landed);
        }
        if (search == null && searching(task) && begin(task, player.getPos(), tick) == null)
            return blocked("invalid Eye search budget");
        boolean locate = search != null || "locate".equals(task.target());
        if (!locate && !"insert".equals(task.target())) return blocked("choose locate, search or insert");
        if (search != null) {
            if (search.leg != null) {
                var leg = search.leg;
                if (!landed || leg.remaining(player.getPos()) > leg.radius() + 1.5) {
                    if (landed && search.stalled(player.getPos(), tick)) {
                        if (!search.detour(player.getPos(), tick))
                            return blocked("no nearer safe approach after trying both sides of the Eye bearing");
                        status = "skirting an obstacle on the Eye bearing";
                        return null;
                    }
                    status = leg.estimate() ? "approaching the crossing of Eye bearings"
                        : "moving off the first bearing for another sighting";
                    return null;
                }
                search.arrived(tick);
                if (search.leg != null) {
                    status = "resuming the Eye bearing";
                    return null;
                }
            }
            if (!search.funded(carried)) {
                status = search.throwsUsed >= search.maxThrows ? "Eye throw budget exhausted"
                    : "keeping the authorized Eye reserve";
                return search.throwsUsed > 0 ? "partial" : "blocked";
            }
            if (!perception.canSurvey(player) || player.isOnFire() || player.hurtTime > 0)
                return blocked("unsafe to follow another Eye");
            if (search.launch.walking(player.getBlockPos(), landed, tick)) {
                status = "walking to clearer ground for an Eye";
                return null;
            }
        }
        if (carried == 0) return blocked("no Eye of Ender in inventory");
        if (locate && (previous != null && previous.stillFlying(tick) || !perception.visibleEyes().isEmpty())) {
            return blocked("wait for the previous Eye to finish its flight");
        }
        if (++preparing > 60) return blocked(locate ? "no clear air for a throw" : "could not line up the frame");
        if (preparing == 1) {
            yaw = bearings.isEmpty() ? player.getYaw() : (float) bearings.getLast().degrees() - 90;
        }
        if (afloat && (player.getVehicle() == null || !world.isSkyVisible(player.getBlockPos().up())
                || player.isSubmergedInWater() || !locate)) return blocked("no clear Eye sightline from the boat");
        if (!afloat && (!player.isOnGround() || player.hasVehicle() || player.isTouchingWater())
                || player.isInLava() || player.getVelocity().horizontalLengthSquared() > .0025 || player.isUsingItem()) {
            status = "waiting for steady footing and a free hand";
            return null;
        }
        if (search != null) {
            // The boat limits how far a passenger can turn. Aim within
            // its forward arc. The throw itself does not use this bearing.
            if (afloat) {
                float bow = player.getVehicle().getYaw();
                yaw = bow + Math.clamp(net.minecraft.util.math.MathHelper.wrapDegrees(yaw - bow), -72f, 72f);
            }
            if (!search.launch.prepare(player.getBlockPos(), yaw, afloat || world.isSkyVisible(player.getBlockPos()),
                    !bearings.isEmpty(), tick, (y, p) -> clearFlight(player, world, y, p), perception::getObserved))
                return blocked("no clear Eye sightline from reachable ground");
            if (search.launch.stance() != null) {
                if (afloat) return blocked("no open throwing angle from the boat");
                preparing = 0;
                status = "seeking an open view for an Eye";
                return null;
            }
        }
        if (!locate && frame == null) {
            frame = chooseFrame(task.pos(), player.getEyePos(), perception.observedEndFrames(),
                perception::getObserved, pos -> motor.findAimPoint(pos) != null);
            if (frame == null) return blocked("need an observed empty End portal frame within reach and in clear sight");
        }
        if (slot < 0) {
            swapping = gui.startHotbarSwap(stack -> stack.isOf(Items.ENDER_EYE));
            status = "moving an Eye of Ender to the hotbar";
            return null;
        }
        player.getInventory().selectedSlot = slot;
        if (player.getItemCooldownManager().isCoolingDown(player.getMainHandStack())) {
            status = "waiting for Eye cooldown";
            return null;
        }
        if (!locate) {
            if (!emptyFrame(perception.getObserved(frame))) return blocked("frame no longer observed empty");
            status = "aiming at an empty End portal frame";
            // Block-only interaction: never fall back to throwing an Eye when insertion fails.
            if (motor.interactBlock(frame)) insertion = new Insertion(tick, carried);
            return null;
        }
        status = "aiming into clear air";
        if (search == null) motor.lookAtAngles(yaw, preparing < 30 ? -22 : -50, Motor.LookMode.NORMAL);
        else motor.lookAtAngles(search.launch.aim().yaw(), search.launch.aim().pitch(), Motor.LookMode.NORMAL);
        if (motor.currentAimErrorDeg() > 5 || client.crosshairTarget == null
                || client.crosshairTarget.getType() != HitResult.Type.MISS
                || player.raycast(player.getBlockInteractionRange(), 1, false).getType() != HitResult.Type.MISS) return null;
        if (motor.requestUseOnce()) {
            if (search != null) search.throwsUsed++;
            flight = new EyeFlight(new Vec3d(player.getX(), player.getBodyY(.5), player.getZ()), tick, carried);
            status = "watching for the released Eye";
        }
        return null;
    }

    EndActivation startActivation(TaskRunner.Task task) {
        activation = pausedActivation != null && pausedActivation.owner == task
            ? pausedActivation : EndActivation.begin(task);
        pausedActivation = null;
        return activation;
    }

    private String activate(ClientPlayerEntity player, ClientWorld world, int tick, int carried, int slot, boolean landed) {
        if (player.hasVehicle() || player.isTouchingWater() || player.isInLava() || player.isOnFire())
            return blocked("lost dry footing near the portal");
        if (!landed) {
            var next = activation.walkingTo();
            if (next != null) {
                var steer = Vec3d.ofBottomCenter(next).subtract(player.getVelocity().multiply(4, 0, 4));
                motor.moveToward(steer, false, false, false, false);
            }
            return null;
        }
        if (player.hurtTime > 0 || !Outlook.safeToLook(perception.activeThreats(player), perception.hasIncomingArrow()))
            return blocked("secure the room before filling the portal");
        var feet = perception.walkingFeet(player);
        var at = perception.remembered(feet);
        if (at != null && at.getBlock() instanceof net.minecraft.block.StairsBlock
                && player.getY() - feet.getY() >= .49) feet = feet.up();
        var action = activation.decide(tick, feet, player.getEyePos(), player.getRotationVec(1), EndRing.Sight.of(perception), carried,
            p -> motor.findAimPoint(p) != null);
        status = activation.status();
        var target = action.at();
        switch (action.kind()) {
            case STOP -> { return action.outcome(); }
            case LOOK -> {
                motor.lookAtPoint(Vec3d.ofCenter(target), Motor.LookMode.NORMAL);
                activation.inspect(perception);
            }
            case WALK -> {
                var dir = Direction.fromVector(target.getX() - feet.getX(), 0, target.getZ() - feet.getZ(), null);
                if (dir == null || !target.equals(EndRing.stride(feet, dir, perception::remembered))
                        || !target.equals(EndRing.stride(feet, dir, world::getBlockState))) {
                    activation.rejectStep();
                    return null;
                }
                boolean jump = target.getY() - player.getY() > .61
                    && (!(perception.remembered(target.down()).getBlock() instanceof net.minecraft.block.StairsBlock)
                        || player.horizontalCollision);
                boolean rim = EndRing.frame(perception.remembered(feet.down()))
                    || EndRing.frame(perception.remembered(target.down()));
                if (target.getY() < feet.getY()) motor.moveToLanding(target);
                else motor.moveToward(Vec3d.ofBottomCenter(target), false, jump, rim && !jump, true);
            }
            case INSERT -> {
                if (!activation.outside(player.getPos())) {
                    // A turn can leave a shoulder over the inner edge. Ease
                    // back to the middle of the witnessed rim before aiming.
                    motor.moveToward(Vec3d.ofBottomCenter(feet), false, false, true, false);
                    return null;
                }
                if (slot < 0) {
                    swapping = gui.startHotbarSwap(stack -> stack.isOf(Items.ENDER_EYE));
                    if (!swapping) return blocked("need a free hotbar slot for Eyes");
                    status = "moving Eyes to the hotbar";
                    return null;
                }
                player.getInventory().selectedSlot = slot;
                var hand = player.getMainHandStack();
                var point = motor.findAimPoint(target);
                if (point == null) return null;
                motor.lookAtPoint(point, Motor.LookMode.FINE);
                boolean aligned = !player.isUsingItem() && player.getVelocity().horizontalLengthSquared() < .001
                    && hand.isOf(Items.ENDER_EYE) && !player.getItemCooldownManager().isCoolingDown(hand)
                    && gui.stockSettled() && activation.outside(player.getPos())
                    && hits(target, client.crosshairTarget) && hits(target, player.raycast(Motor.REACH, 1, false))
                    && EyeSearch.emptyFrame(perception.remembered(target))
                    && world.getBlockState(target) == perception.remembered(target)
                    && world.getBlockState(feet.down()) == perception.remembered(feet.down());
                int before = hand.getCount();
                if (activation.ready(tick, slot, aligned) && motor.interactBlock(target))
                    activation.issued(tick, carried, slot, before);
            }
        }
        return null;
    }

    private static boolean hits(BlockPos target, HitResult hit) {
        return hit instanceof BlockHitResult block && block.getType() == HitResult.Type.BLOCK && target.equals(block.getBlockPos());
    }

    private static boolean clearFlight(ClientPlayerEntity player, ClientWorld world, float yaw, float pitch) {
        Vec3d eye = player.getEyePos();
        Vec3d end = eye.add(Vec3d.fromPolar(pitch, yaw).multiply(9));
        return world.raycast(new RaycastContext(eye, end, RaycastContext.ShapeType.OUTLINE,
            RaycastContext.FluidHandling.ANY, player)).getType() == HitResult.Type.MISS;
    }

    private void glance(ClientPlayerEntity player, int tick, boolean falling) {
        var view = flight.glance(tick, player.getYaw(), player.getPitch(), falling);
        if (view == null) motor.holdView();
        else motor.lookAtAngles(view.yaw(), view.pitch(), Motor.LookMode.NORMAL);
    }

    private String watch(ClientPlayerEntity player, int tick, int carried, boolean retiring) {
        for (var eye : perception.visibleEyes()) flight.observe(eye.getId(), eye.age, eye.getPos(), tick);
        String result = flight.advance(tick, carried);
        if (flight.paid()) {
            if (retiring) {
                status = "settled the last Eye release";
                rememberFlight();
                return search == null ? "partial" : search.settle(previous, carried, bearings, tick, true);
            }
            if (!flight.descending() && flight.last() != null && !player.hasVehicle()) {
                for (var item : perception.visibleDrops()) {
                    if (item.getStack().isOf(Items.ENDER_EYE)) flight.observeDrop(item.getId(), item.getPos(), tick, item.isOnGround());
                }
                // A single locate may collect its own visible drop. It
                // grants neither movement on a prediction nor another use.
                if (flight.closingOnDrop(tick, player.getPos(), carried)) {
                    status = "recovering the dropped Eye";
                    glance(player, tick, true);
                    return null;
                }
                // Follow through an occlusion until the drop could arrive.
                if (tick < flight.nextThrowTick() + 5 && !flight.recovered(carried)
                        && (search != null || flight.bearing() != null && result != null && tick + 10 >= flight.nextThrowTick()))
                    result = null;
            }
        }
        if (result == null) {
            if (!retiring && flight.paid()) {
                glance(player, tick, false);
                status = flight.last() == null ? "watching for the released Eye" : "reading the Eye bearing";
            }
        } else if (!flight.paid()) {
            status = "Eye release not confirmed by inventory";
        } else if (flight.descending()) {
            status = "Eye descended; the stronghold may be close";
        } else if (flight.bearing() == null) {
            status = "spent an Eye but lost sight before measuring a bearing";
        } else {
            status = ("partial".equals(result) ? "lost the Eye early; short track " : "observed Eye bearing ")
                + flight.bearing().degrees() + " degrees (east 0, south 90)"
                + (flight.recovered(carried) ? ", recovered Eye" : "");
        }
        if (result != null) {
            rememberFlight();
            if (search != null && !"failed".equals(result)) {
                preparing = 0;
                return search.settle(previous, carried, bearings, tick, false);
            }
        }
        return result;
    }

    static boolean emptyFrame(BlockState state) {
        return state != null && state.isOf(Blocks.END_PORTAL_FRAME) && !state.get(EndPortalFrameBlock.EYE);
    }

    static BlockPos chooseFrame(BlockPos requested, Vec3d eye, Iterable<BlockPos> observed,
            Function<BlockPos, BlockState> states, Predicate<BlockPos> reachable) {
        BlockPos best = null;
        double nearest = (Motor.REACH + 1) * (Motor.REACH + 1);
        for (BlockPos pos : observed) {
            if (requested != null && !requested.equals(pos)) continue;
            double distance = pos.getSquaredDistance(eye);
            if (distance < nearest && emptyFrame(states.apply(pos)) && reachable.test(pos)) {
                nearest = distance;
                best = pos;
            }
        }
        return best;
    }

    record Insertion(int tick, int before) {
        String result(int now, int carried, BlockState state) {
            boolean filled = state != null && state.isOf(Blocks.END_PORTAL_FRAME) && state.get(EndPortalFrameBlock.EYE);
            if (filled && carried < before) return "completed";
            if (now - tick < 30) return null;
            return filled || carried < before ? "partial" : "failed";
        }
    }

    private String confirmFrame(int tick, int carried) {
        String result = insertion.result(tick, carried, perception.getObserved(frame));
        status = result == null ? "checking the End portal frame"
            : "completed".equals(result) ? "confirmed an Eye in the selected frame"
            : carried < insertion.before() ? "spent an Eye but could not confirm the frame"
            : "Eye insertion not confirmed by inventory";
        return result;
    }

    private String blocked(String reason) {
        status = reason;
        return "blocked";
    }

    JsonObject snapshot(ClientPlayerEntity player) {
        JsonObject out = new JsonObject();
        if (!World.OVERWORLD.equals(player.getWorld().getRegistryKey())) return out;
        if (committed() || search != null || activation != null) out.addProperty("pending", status);
        if (activation != null) {
            out.addProperty("confirmedInsertions", activation.confirmed());
            out.addProperty("maxEyes", activation.owner.count());
        }
        if (search != null) {
            JsonObject progress = new JsonObject();
            progress.addProperty("maxThrows", search.maxThrows);
            progress.addProperty("keepEyes", search.keepEyes);
            progress.addProperty("throwsUsed", search.throwsUsed);
            progress.addProperty("debits", search.debits + (flight != null && flight.paid() ? 1 : 0));
            progress.addProperty("recovered", search.recovered);
            if (search.leg != null) {
                JsonObject waypoint = new JsonObject();
                waypoint.addProperty("x", Math.round(search.leg.x()));
                waypoint.addProperty("z", Math.round(search.leg.z()));
                progress.add("nextBearingAt", waypoint);
            }
            out.add("search", progress);
        }
        if (previous != null) {
            out.addProperty("nextThrowTick", previous.nextThrowTick());
            if (previous.last() != null) out.add("lastFlightSighting", position(BlockPos.ofFloored(previous.last())));
            out.addProperty("descended", previous.descending());
        }
        if (!bearings.isEmpty()) {
            JsonArray rays = new JsonArray();
            for (var b : bearings) {
                JsonObject ray = new JsonObject();
                ray.addProperty("x", Math.round(b.x()));
                ray.addProperty("z", Math.round(b.z()));
                ray.addProperty("bearingDegrees", b.degrees());
                ray.addProperty("direction", Perception.quantizeCompass8(b.dx(), b.dz()));
                ray.addProperty("observedBlocks", Math.round(b.span()));
                rays.add(ray);
            }
            out.add("bearings", rays);
            var estimate = EyeFlight.estimate(bearings);
            if (estimate != null && !previous.descending()) {
                JsonObject target = new JsonObject();
                target.addProperty("x", Math.round(estimate.x()));
                target.addProperty("z", Math.round(estimate.z()));
                out.add("estimatedStronghold", target);
            }
        }
        if (!perception.observedEndFrames().isEmpty()) {
            JsonArray empty = new JsonArray(), filled = new JsonArray();
            for (var pos : perception.observedEndFrames()) {
                if (pos.getSquaredDistance(player.getBlockPos()) > 64 * 64) continue;
                BlockState state = perception.getObserved(pos);
                if (state == null || !state.isOf(Blocks.END_PORTAL_FRAME)) continue;
                (emptyFrame(state) ? empty : filled).add(position(pos));
            }
            out.add("emptyFrames", empty);
            out.add("filledFrames", filled);
        }
        return out;
    }

    private static JsonObject position(BlockPos pos) {
        JsonObject out = new JsonObject();
        out.addProperty("x", pos.getX());
        out.addProperty("y", pos.getY());
        out.addProperty("z", pos.getZ());
        return out;
    }
}
