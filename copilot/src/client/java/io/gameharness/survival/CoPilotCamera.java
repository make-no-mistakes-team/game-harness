package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.block.BlockState;
import net.minecraft.client.MinecraftClient;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** View guidance for a keyboard captain. This class never sets a key or moves the player. */
final class CoPilotCamera {
    enum Risk { CLEAR, UNKNOWN, OBSTACLE, EDGE, HAZARD }
    private final MinecraftClient client;
    private final Motor motor;
    private final Perception sight;
    private final Map<Long, boolean[]> surveyed = new LinkedHashMap<>();
    private CoPilotMotion.Axes axes = new CoPilotMotion.Axes(0, 0);
    private Vec3d velocity = Vec3d.ZERO, travel = Vec3d.ZERO;
    private Vec3d lastPoint;
    private double targetDistance = Double.NaN, closingSpeed;
    private int tick, stableSince, slotChanged = -100, directionChanged = -100, yieldUntil;
    private int selectedSlot = -1, surveyDwell;
    private float routeYaw, lastYaw, surveyYaw = Float.NaN, proposedYaw, proposedPitch;
    private boolean initialized, locomotion, unstable, jumping, sneaking, available;
    private boolean keepHeading, inspecting;
    private boolean hazardousProposal;
    private Risk risk = Risk.UNKNOWN;
    private String mode = "idle";

    CoPilotCamera(MinecraftClient client, Motor motor, Perception sight) {
        this.client = client;
        this.motor = motor;
        this.sight = sight;
    }

    void reset() {
        initialized = available = locomotion = false;
        keepHeading = inspecting = false;
        hazardousProposal = false;
        unstable = jumping = sneaking = false;
        risk = Risk.UNKNOWN;
        axes = new CoPilotMotion.Axes(0, 0);
        velocity = travel = Vec3d.ZERO;
        surveyYaw = Float.NaN;
        surveyed.clear();
        lastPoint = null;
        targetDistance = Double.NaN;
        closingSpeed = 0;
        tick = stableSince = surveyDwell = 0;
        proposedYaw = proposedPitch = 0;
        routeYaw = lastYaw = 0;
        selectedSlot = -1;
        slotChanged = directionChanged = -100;
        yieldUntil = 0;
        mode = "idle";
        motor.clearAim();
    }

    void update(int tick) {
        this.tick = tick;
        inspecting = false;
        var player = client.player;
        boolean resuming = !available;
        available = player != null && client.world != null && player.isAlive() && client.isWindowFocused()
            && !client.isPaused() && client.currentScreen == null && client.getOverlay() == null;
        if (!available) {
            motor.clearAim();
            keepHeading = false;
            locomotion = false;
            mode = "suspended";
            return;
        }
        var input = client.options;
        var next = new CoPilotMotion.Axes((input.forwardKey.isPressed() ? 1 : 0) - (input.backKey.isPressed() ? 1 : 0),
            (input.rightKey.isPressed() ? 1 : 0) - (input.leftKey.isPressed() ? 1 : 0));
        velocity = player.getVelocity();
        jumping = input.jumpKey.isPressed();
        sneaking = input.sneakKey.isPressed();
        boolean changed = !axes.equals(next);
        if (!initialized || changed || resuming) {
            routeYaw = player.getYaw();
            stableSince = tick;
            // Cancel an unfinished scan immediately when the keyboard direction changes.
            motor.clearAim();
            if (initialized) {
                directionChanged = tick;
                yieldUntil = tick + (axes.held() && next.held() ? 12 : 5);
            }
            surveyYaw = Float.NaN;
        }
        if (selectedSlot != player.getInventory().selectedSlot) {
            if (selectedSlot >= 0) slotChanged = tick;
            selectedSlot = player.getInventory().selectedSlot;
        }
        if (initialized && !resuming && Math.abs(CoPilotMotion.difference(player.getYaw(), lastYaw)) > 25) {
            // External rotation, a handback, teleport or a different aim owner invalidates our old heading.
            routeYaw = player.getYaw();
            yieldUntil = tick + 10;
            surveyYaw = Float.NaN;
        }
        lastYaw = player.getYaw();
        axes = next;
        locomotion = next.held() || velocity.horizontalLengthSquared() > .001;
        unstable = !player.isOnGround() || jumping || player.isTouchingWater() || player.hasVehicle()
            || player.isClimbing() || player.hurtTime > 0;
        travel = CoPilotMotion.projectedTravel(axes, player.getYaw(), velocity);
        risk = warning(player.getYaw());
        hazardousProposal = false;
        if (lastPoint != null) {
            double distance = player.getPos().distanceTo(lastPoint);
            closingSpeed = Double.isFinite(targetDistance) ? targetDistance - distance : 0;
            targetDistance = distance;
        }
        boolean[] seen = sectors();
        if (player.getPitch() > -40 && player.getPitch() < 55) seen[sector(player.getYaw())] = true;
        initialized = true;
        mode = "observing";
    }

    boolean moving() { return locomotion; }
    boolean dangerAhead() { return available && (dangerous(risk) || hazardousProposal); }

    /** Render through this boundary so pitch-only inspection cannot alter WASD's world direction. */
    void steerFrame() {
        var player = client.player;
        if (!available || player == null || !player.isAlive() || client.currentScreen != null || client.isPaused()
                || !client.isWindowFocused() || client.getOverlay() != null) {
            motor.clearAim();
            return;
        }
        var input = client.options;
        var now = new CoPilotMotion.Axes((input.forwardKey.isPressed() ? 1 : 0) - (input.backKey.isPressed() ? 1 : 0),
            (input.rightKey.isPressed() ? 1 : 0) - (input.leftKey.isPressed() ? 1 : 0));
        if (!axes.equals(now) || input.jumpKey.isPressed() != jumping) {
            // Keyboard events can arrive between ticks. Cancel the previous standing scan immediately.
            motor.clearAim();
            return;
        }
        var before = new CoPilotMotion.Yaw(player.getYaw(), player.prevYaw);
        motor.steerFrame();
        // Other mouse skills may have supplied a Motor target after guide(). Recheck this frame's turn too.
        boolean leavingDanger = !locomotion && dangerous(risk) && !keepHeading
            && !dangerous(warning(proposedYaw))
            && Math.abs(CoPilotMotion.difference(player.getYaw(), proposedYaw))
                < Math.abs(CoPilotMotion.difference(before.current(), proposedYaw));
        boolean denyTurn = !leavingDanger && Math.abs(CoPilotMotion.difference(player.getYaw(), before.current())) > .01
            && unsafeTurn(before.current(), player.getYaw());
        hazardousProposal |= denyTurn;
        var after = CoPilotMotion.frameYaw(before, new CoPilotMotion.Yaw(player.getYaw(), player.prevYaw), keepHeading || denyTurn);
        if (keepHeading || denyTurn) {
            player.setYaw(after.current());
            player.prevYaw = after.previous();
        }
    }

    /** Allow a stationary look over an edge, without offering it as the next route. */
    void inspect(Vec3d point) {
        if (!available) return;
        inspecting = !locomotion && !unstable && tick >= yieldUntil;
        surveyYaw = Float.NaN;
        point(point, "inspect");
    }

    void guide(Vec3d point, Vec3d approach) {
        if (!available || point == null) return;
        surveyYaw = Float.NaN;
        if (lastPoint == null || lastPoint.squaredDistanceTo(point) > 1) targetDistance = Double.NaN;
        lastPoint = point;
        // When the landmark is far away, show its usable approach before its mining face.
        if (approach != null && client.player.getPos().squaredDistanceTo(point) > 25) {
            Vec3d direction = approach.subtract(client.player.getPos());
            float pitch = direction.y < -.5 ? 30 : direction.y > .5 ? 4 : 14;
            turn(CoPilotMotion.bearing(direction), pitch, "showing_approach");
        } else point(point, "guide");
    }

    private void point(Vec3d point, String purpose) {
        var player = client.player;
        Vec3d delta = point.subtract(player.getEyePos());
        float desiredYaw = delta.horizontalLengthSquared() < .001 ? player.getYaw() : CoPilotMotion.bearing(delta);
        float pitch = (float) -Math.toDegrees(Math.atan2(delta.y, Math.max(.03, delta.horizontalLength())));
        turn(desiredYaw, pitch, purpose);
    }

    private void turn(float desiredYaw, float desiredPitch, String purpose) {
        var player = client.player;
        boolean yielding = tick < yieldUntil;
        // A pitch-only Motor target can retain yaw momentum from its previous gesture.
        // With no target steerFrame decays rates without changing the player's view.
        if (yielding || unstable) {
            motor.clearAim();
            keepHeading = false;
            proposedYaw = player.getYaw();
            proposedPitch = player.getPitch();
            mode = yielding ? "yielding_to_movement" : "preserving_landing_view";
            return;
        }
        float yaw = CoPilotMotion.constrainedYaw(player.getYaw(), desiredYaw, routeYaw, axes,
            locomotion, unstable || locomotion && dangerous(risk), yielding);
        Risk candidate = warning(yaw);
        boolean unsafe = unsafeTurn(player.getYaw(), yaw);
        hazardousProposal |= unsafe;
        boolean previousLock = keepHeading;
        keepHeading = unsafe || locomotion && (!axes.held() || candidate != Risk.CLEAR);
        if (keepHeading) yaw = player.getYaw();
        // Discard the old gesture when changing between view guidance and ground inspection.
        if (previousLock != keepHeading) motor.clearAim();
        float pitch = CoPilotMotion.pitch(desiredPitch, locomotion || unsafe,
            keepHeading && (risk == Risk.UNKNOWN || risk == Risk.EDGE || candidate == Risk.UNKNOWN || candidate == Risk.EDGE));
        if (unsafe && dangerous(risk)) pitch = Math.max(pitch, 35);
        if (inspecting && candidate == Risk.EDGE) pitch = Math.max(pitch, 24);
        proposedYaw = yaw;
        proposedPitch = pitch;
        mode = unsafe ? "observed_hazard" : keepHeading ? "inspecting_travel_ground" : purpose;
        motor.lookAtAngles(yaw, pitch, keepHeading ? Motor.LookMode.FINE :
            "examining_unseen_view".equals(purpose) ? Motor.LookMode.SCAN : Motor.LookMode.NORMAL);
    }

    /** Inspect unseen headings at this vantage. Once the useful arc is known, wait without spinning. */
    void survey() {
        if (!available) return;
        lastPoint = null;
        targetDistance = Double.NaN;
        var player = client.player;
        if (locomotion || unstable || tick < yieldUntil) {
            surveyYaw = Float.NaN;
            turn(player.getYaw(), risk == Risk.CLEAR ? 10 : 24, "watching_travel");
            return;
        }
        if (tick - stableSince < 8 || tick < surveyDwell) {
            motor.clearAim();
            mode = "observing_current_view";
            return;
        }
        boolean[] seen = sectors();
        if (Float.isNaN(surveyYaw)) {
            int next = CoPilotMotion.nextSurvey(seen, player.getYaw(), i -> {
                float yaw = i * 30f;
                if (unsafeTurn(player.getYaw(), yaw)) return -100;
                Vec3d direction = new CoPilotMotion.Axes(1, 0).direction(yaw);
                int unknown = 0;
                for (int range : new int[]{3, 6, 10}) {
                    BlockPos sample = BlockPos.ofFloored(player.getEyePos().add(direction.multiply(range)));
                    if (sight.getObserved(sample) == null) unknown++;
                }
                return unknown;
            });
            if (next >= 0 && !unsafeTurn(player.getYaw(), next * 30f)) surveyYaw = next * 30f;
        }
        if (Float.isNaN(surveyYaw)) { motor.clearAim(); mode = "awaiting_new_vantage"; return; }
        turn(surveyYaw, 8, "examining_unseen_view");
        if (Math.abs(CoPilotMotion.difference(player.getYaw(), surveyYaw)) < 5) {
            seen[sector(surveyYaw)] = true;
            surveyYaw = Float.NaN;
            surveyDwell = tick + 16;
            motor.clearAim();
        }
    }

    boolean canInteract(Vec3d aim) {
        if (!available || aim == null || unstable || tick < yieldUntil || tick - slotChanged < 5) return false;
        var player = client.player;
        Vec3d delta = aim.subtract(player.getEyePos());
        if (delta.lengthSquared() > player.getBlockInteractionRange() * player.getBlockInteractionRange()) return false;
        if (!locomotion) {
            BlockPos feet = player.getBlockPos();
            return !dangerous(observedRisk(sight.getObserved(feet.down()), sight.getObserved(feet), sight.getObserved(feet.up())));
        }
        if (dangerAhead()) return false;
        if (risk != Risk.CLEAR || tick - stableSince < 8 || velocity.horizontalLength() > .16 || axes.forward() < 0) return false;
        float yaw = CoPilotMotion.bearing(delta);
        float pitch = (float) -Math.toDegrees(Math.atan2(delta.y, delta.horizontalLength()));
        if (Math.abs(CoPilotMotion.difference(yaw, player.getYaw())) > 12 || Math.abs(pitch - player.getPitch()) > 12) return false;
        // An approaching target may remain usable, while a passing target soon becomes out of reach.
        return player.getEyePos().add(velocity.multiply(4)).squaredDistanceTo(aim) <= Motor.REACH_SQ;
    }

    private Risk warning(float yaw) {
        boolean jump = jumping || !client.player.isOnGround() || velocity.y > .05;
        Vec3d forward = CoPilotMotion.warningTravel(axes, yaw, velocity, jump, !locomotion);
        Risk path = corridor(forward, jump);
        if (locomotion && velocity.horizontalLengthSquared() > .001) {
            Risk momentum = corridor(CoPilotMotion.warningTravel(new CoPilotMotion.Axes(0, 0), yaw, velocity, jump, false), jump);
            if (momentum.ordinal() > path.ordinal()) path = momentum;
        }
        return path;
    }

    private static boolean dangerous(Risk value) { return value == Risk.EDGE || value == Risk.HAZARD; }

    static boolean blocksHeading(Risk risk, boolean inspecting, boolean moving) {
        return risk == Risk.HAZARD || risk == Risk.EDGE && (!inspecting || moving);
    }

    private boolean unsafeTurn(float from, float to) {
        if (blocksHeading(warning(to), inspecting, locomotion)) return true;
        // Check a stationary course change against the destination. steerFrame checks progress.
        if (!locomotion && dangerous(warning(from))) return false;
        float angle = CoPilotMotion.difference(to, from);
        int samples = Math.max(1, (int) Math.ceil(Math.abs(angle) / 12));
        for (int i = 1; i < samples; i++) if (blocksHeading(warning(from + angle * i / samples), inspecting, locomotion)) return true;
        return false;
    }

    private Risk corridor(Vec3d displacement, boolean jump) {
        Risk worst = Risk.CLEAR;
        for (Vec3d sample : CoPilotMotion.corridorSamples(client.player.getPos(), displacement, jump)) {
            BlockPos feet = BlockPos.ofFloored(sample);
            BlockState ground = sight.getObserved(feet.down()), body = sight.getObserved(feet), head = sight.getObserved(feet.up());
            Risk at = observedRisk(ground, body, head);
            if (at == Risk.EDGE) at = landingRisk(at, observedRisk(sight.getObserved(feet.down(2)), ground, body));
            if (!Perception.isSolidSupport(ground)) {
                // Look below a witnessed edge, without discovering blocks through a solid floor.
                int clear = 0;
                for (int depth = 1; depth <= 4; depth++) {
                    BlockState below = sight.getObserved(feet.down(depth));
                    if (below == null) continue;
                    if (Perception.isHazardBlock(below)) { at = Risk.HAZARD; break; }
                    if (Perception.isSolidSupport(below)) break;
                    if (below.isAir() || below.isReplaceable()) clear++;
                }
                if (clear >= 2 && at.ordinal() < Risk.EDGE.ordinal()) at = Risk.EDGE;
            }
            if (at.ordinal() > worst.ordinal()) worst = at;
        }
        return worst;
    }

    static Risk landingRisk(Risk at, Risk lower) {
        if (at != Risk.EDGE) return at;
        // Only a witnessed, unobstructed one-block descent can relax an edge warning.
        return lower == Risk.CLEAR || lower == Risk.HAZARD ? lower : Risk.EDGE;
    }

    static Risk observedRisk(BlockState ground, BlockState body, BlockState head) {
        if (ground != null && Perception.isHazardBlock(ground) || body != null && Perception.isHazardBlock(body)
                || head != null && Perception.isHazardBlock(head)) return Risk.HAZARD;
        if (ground == null || body == null || head == null) return Risk.UNKNOWN;
        if (!ground.getFluidState().isEmpty() || !body.getFluidState().isEmpty()) return Risk.HAZARD;
        if (!Perception.isSolidSupport(ground)) return Risk.EDGE;
        if (!Perception.isPassable(body) || !Perception.isPassable(head)) return Risk.OBSTACLE;
        return Risk.CLEAR;
    }

    private boolean[] sectors() {
        var p = client.player.getBlockPos();
        long key = BlockPos.asLong(Math.floorDiv(p.getX(), 6), Math.floorDiv(p.getY(), 4), Math.floorDiv(p.getZ(), 6));
        if (surveyed.size() > 96) surveyed.remove(surveyed.keySet().iterator().next());
        return surveyed.computeIfAbsent(key, ignored -> new boolean[12]);
    }

    private static int sector(float yaw) { return Math.floorMod(Math.round(yaw / 30), 12); }

    JsonObject snapshot() {
        var result = new JsonObject();
        result.addProperty("forward", axes.forward());
        result.addProperty("strafeRight", axes.right());
        result.addProperty("moving", locomotion);
        result.addProperty("jumping", jumping);
        result.addProperty("sneaking", sneaking);
        result.addProperty("stableTicks", Math.max(0, tick - stableSince));
        result.addProperty("directionChangedTicksAgo", tick - directionChanged);
        result.addProperty("slotChangedTicksAgo", tick - slotChanged);
        result.addProperty("trajectoryRisk", risk.name().toLowerCase(java.util.Locale.ROOT));
        result.addProperty("dangerAhead", dangerAhead());
        result.addProperty("hazardousViewProposal", hazardousProposal);
        result.addProperty("unstable", unstable);
        result.addProperty("preservingMovementHeading", keepHeading);
        result.addProperty("viewMode", mode);
        result.addProperty("proposedYaw", proposedYaw);
        result.addProperty("proposedPitch", proposedPitch);
        result.addProperty("routeAnchorYaw", routeYaw);
        if (client.player != null) {
            result.addProperty("actualYaw", client.player.getYaw());
            result.addProperty("actualPitch", client.player.getPitch());
        }
        if (Double.isFinite(targetDistance)) {
            result.addProperty("guidanceDistance", Math.round(targetDistance * 10) / 10.0);
            result.addProperty("guidanceClosingSpeed", Math.round(closingSpeed * 1000) / 1000.0);
        }
        result.addProperty("humanAgreement", "unknown");
        JsonArray motion = new JsonArray(); motion.add(velocity.x); motion.add(velocity.y); motion.add(velocity.z);
        result.add("velocity", motion);
        JsonArray corridor = new JsonArray(); corridor.add(travel.x); corridor.add(travel.z);
        result.add("projectedDisplacement", corridor);
        return result;
    }
}
