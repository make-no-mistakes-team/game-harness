package io.gameharness.survival;

import io.gameharness.survival.mixin.AgentKeyboardAccess;
import io.gameharness.survival.mixin.AgentMiningAccess;
import io.gameharness.survival.mixin.AgentSprintAccess;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import net.fabricmc.fabric.api.event.client.player.ClientPlayerBlockBreakEvents;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.block.LeavesBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.Window;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.enchantment.Enchantments;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.AxeItem;
import net.minecraft.item.BlockItem;
import net.minecraft.item.BucketItem;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.item.PickaxeItem;
import net.minecraft.item.ShovelItem;
import net.minecraft.item.SwordItem;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;
import net.minecraft.world.RaycastContext;

import static org.lwjgl.glfw.GLFW.GLFW_KEY_F;
import static org.lwjgl.glfw.GLFW.GLFW_PRESS;
import static org.lwjgl.glfw.GLFW.GLFW_RELEASE;
import static org.lwjgl.glfw.GLFW.glfwGetKeyScancode;

/**
 * Human-like 60fps camera steering, continuous 360-degree locomotion,
 * off-center face aiming, early-strike mining overlap, and hotbar tool selection.
 */
final class Motor {
    static final double REACH = 4.35;
    static final double REACH_SQ = REACH * REACH;

    enum LookMode { NORMAL, FINE, COMBAT, SCAN }

    private final MinecraftClient client;
    private final Perception perception;
    private final FootingGuard footing;
    private final long seed = ThreadLocalRandom.current().nextLong();

    // Smooth angular velocity state (deg/s) carried across frames and gestures
    private boolean focused;
    private boolean working;
    private final WorkStance workStance = new WorkStance();
    private final MiningStance miningStance = new MiningStance(seed ^ 0x4D494E45L);
    private boolean walkingWorkPad;
    private boolean releaseForStep;
    private int tick;
    private long aimRevision;
    private final CameraMotion motion = new CameraMotion();
    private CameraTrace cameraTrace;
    final RouteAim routeAim = new RouteAim(seed);
    // Humanized discrete saccade-and-fixation glance state (eliminates all robotic sine-wave camera pans!)
    private float glanceYawOffset;
    private float glancePitchOffset;
    private int glanceHoldUntilTick = -1;
    private boolean glanceOnSide;
    private int glanceLastSide = 1;
    private float glanceAnchorBaseYaw = Float.NaN;
    private int glanceLastTick = -100;
    private long gestureSeq;
    private long lastFrameNs;

    // Stable off-center aim cache per block so crosshair never jitters left-right
    private BlockPos cachedAimBlock;
    private Direction cachedAimFace;
    private Vec3d cachedAimPoint;

    // Humanized entity aim tracker (lagged position, off-center body bias, deadzone & saccade cadence)
    private int trackedEntityId = -1;
    private Vec3d trackedEntityPos;
    private Vec3d trackedAimOffset = Vec3d.ZERO;
    private int trackedAimResampleTicks;
    private int trackedReactionCooldown;
    private int coarseGlanceCooldown;
    private long aimNoiseSeed = 0x5EED1234L;

    // Desired per-tick controls
    private final SprintCadence gait = new SprintCadence();
    private boolean wantForward;
    private boolean wantBack;
    private boolean wantLeft;
    private boolean wantRight;
    private boolean wantJump;
    private boolean wantSprint;
    private boolean shortApproach;
    private boolean routeRunway;
    private boolean openHeading;
    private String pace;
    String pace() { return pace; }
    private boolean wantSneak;
    private BlockPos landing;
    private boolean committedLaunch;
    private final HeldMining.Binding mining = new HeldMining.Binding();
    private boolean wantUse;

    // Telemetry
    private int attackedId = -1;
    private int attackCooldownTicks;
    private int useCooldownTicks;
    private int bucketRetryTicks;
    private int jumpCooldownTicks;
    private int swapCooldownTicks;
    private double totalYawTravel;
    private double totalPitchTravel;
    private final CutHistory cuts = new CutHistory();
    private ClientWorld miningWorld;
    private BlockState lastCutState;

    Motor(MinecraftClient client, Perception perception) {
        this.client = client;
        this.perception = perception;
        footing = new FootingGuard(pos -> client.world.getBlockState(pos), perception::getObserved);
        // AFTER is synchronous inside the vanilla break. Credit only the contact
        // admitted at handleBlockBreaking, including a deliberately cleared mask.
        ClientPlayerBlockBreakEvents.AFTER.register((world, player, pos, state) -> {
            if (mining.confirm(tick, world, player, pos, state)) {
                cuts.confirm(pos);
                lastCutState = state;
            }
        });
    }

    /** Called at the held-input boundary, after vanilla updates the crosshair. Do
     * not touch clicks, or any held input that the motor didn't issue. */
    boolean consumeHeldMining(boolean pressed) {
        HeldMining cut = mining.armed();
        if (mining.consume(pressed, this::validContact)) return true;
        if (!mining.owned()) return false;
        client.options.attackKey.setPressed(false);
        // Vanilla ordinarily cancels on false, but skips that branch while using an item.
        if (cut != null && client.player == cut.player() && client.world == cut.world()
                && client.player.isUsingItem() && client.interactionManager != null
                && cut.target().equals(((AgentMiningAccess) client.interactionManager).agent$breakingPos())) {
            client.interactionManager.cancelBlockBreaking();
        }
        return false;
    }

    private boolean validContact(HeldMining cut) {
        var player = client.player;
        var world = client.world;
        if (player != cut.player() || world != cut.world() || player.getWorld() != world || !player.isAlive()
                || player.isRemoved() || player.isSleeping() || player.isUsingItem() || player.hasVehicle()
                || client.interactionManager == null || client.interactionManager.getCurrentGameMode() != GameMode.SURVIVAL
                || client.currentScreen != null || client.getOverlay() != null || !client.isWindowFocused()
                || player.isInLava()
                || !cut.matches(tick, world, player, cut.target(), world.getBlockState(cut.target()))) return false;
        double reach = Math.min(REACH, player.getBlockInteractionRange());
        if (!cut.ready(client.crosshairTarget, player.raycast(reach, 1, false), player.getEyePos(), reach,
                player.getPos(), player.getPose(), player.isOnGround(), HeldMining.Support.under(world, player),
                player.getInventory().selectedSlot, player.getMainHandStack())) return false;
        return cut.safeCut(LavaBreach.sight(client, perception), world.getDimension().ultrawarm(),
                player.isTouchingWater(), player.isOnFire())
            && (cut.purpose() != HeldMining.Purpose.ROUTE || world.getBlockState(cut.target().up()).getFluidState().isEmpty());
    }

    static final class CutHistory {
        private BlockPos pending;
        private BlockPos lastBlock;
        private int lastTick = -1;

        void confirm(BlockPos pos) { pending = pos.toImmutable(); }

        void beginTick(int tick) {
            if (pending == null) return;
            lastBlock = pending;
            lastTick = tick;
            pending = null;
        }

        BlockPos lastBlock() { return lastBlock; }
        int lastTick() { return lastTick; }

        void reset() {
            pending = lastBlock = null;
            lastTick = -1;
        }
    }

    int attackedId() { return attackedId; }
    BlockPos lastBrokenBlock() { return cuts.lastBlock(); }
    int lastBrokenTick() { return cuts.lastTick(); }
    BlockState lastBrokenState() { return lastCutState; }

    void resetForLife() {
        attackedId = -1;
        cuts.reset();
        footing.reset();
        workStance.reset();
        miningStance.reset();
        gait.reset();
        motion.reset();
        glanceHoldUntilTick = -1;
        lastCutState = null;
        miningWorld = client.world;
        mining.release();
        cachedAimBlock = null;
        wantUse = false;
        attackCooldownTicks = useCooldownTicks = bucketRetryTicks = jumpCooldownTicks = swapCooldownTicks = 0;
    }

    /** Called at the start of every client tick before setting new desires. */
    void beginTick(int currentTick) {
        if (miningWorld != client.world) resetForLife();
        tick = currentTick;
        mining.beginTick(currentTick);
        motion.observe(client.player.getPos(), client.player.getYaw());
        focused = shortApproach = routeRunway = openHeading = working = walkingWorkPad = releaseForStep = false;
        pace = null;
        lastGuard = null;
        attackedId = -1;
        cuts.beginTick(currentTick);
        wantForward = false;
        wantBack = false;
        wantLeft = false;
        wantRight = false;
        wantJump = false;
        wantSprint = false;
        wantSneak = false;
        landing = null;
        committedLaunch = false;
        wantUse = false;
        if (bucketRetryTicks > 0) bucketRetryTicks--;
        if (attackCooldownTicks > 0) attackCooldownTicks--;
        if (useCooldownTicks > 0) useCooldownTicks--;
        if (jumpCooldownTicks > 0) jumpCooldownTicks--;
        if (swapCooldownTicks > 0) swapCooldownTicks--;
        if (trackedReactionCooldown > 0) trackedReactionCooldown--;
        if (trackedAimResampleTicks > 0) trackedAimResampleTicks--;
        if (coarseGlanceCooldown > 0) coarseGlanceCooldown--;
    }

    /** Called at the end of every client tick to push controls to vanilla KeyBindings. */
    void applyKeys() {
        // A preview owns only the stride that asked for it. In particular a
        // reflex or a quiet wait must not finish turning toward abandoned work.
        motion.releaseUnclaimedTravel(tick);
        if (client.currentScreen != null) {
            releaseKeys();
            return;
        }
        var opts = client.options;
        var player = client.player;
        if (player != null && !player.hasVehicle() && !player.isInLava()) guardMovement(player);
        else workStance.reset();
        if (wantSneak) wantSprint = false;
        boolean safeJump = wantJump && (player == null || player.isTouchingWater() || hasJumpHeadroom(player));
        opts.forwardKey.setPressed(wantForward);
        opts.backKey.setPressed(wantBack);
        opts.leftKey.setPressed(wantLeft);
        opts.rightKey.setPressed(wantRight);
        opts.jumpKey.setPressed(safeJump);
        AgentSprintAccess driver = player == null || player.hasVehicle() ? null : (AgentSprintAccess) player;
        sprintKey(sprintInput(driver, wantForward, wantSprint));
        sneakKey(wantSneak);
        opts.attackKey.setPressed(mining.owned());
        opts.useKey.setPressed(wantUse);
    }

    static boolean sprintInput(AgentSprintAccess driver, boolean forward, boolean sprint) {
        // A strafe, jump, or short correction may contain two genuine forward
        // presses. Disarm only the alternative sprint gesture, never the stride.
        if (driver != null && forward && !sprint) driver.agent$setSprintTapTicks(0);
        return forward && sprint;
    }

    private void sneakKey(boolean down) {
        var opts = client.options;
        if (opts.sneakKey.isPressed() != down)
            opts.sneakKey.setPressed(down || opts.getSneakToggled().getValue());
    }

    private void sprintKey(boolean down) {
        var opts = client.options;
        if (opts.sprintKey.isPressed() != down) {
            opts.sprintKey.setPressed(down || opts.getSprintToggled().getValue());
        }
    }

    private FootingGuard.Action lastGuard;
    FootingGuard.Action lastGuard() { return lastGuard; }

    private void guardMovement(ClientPlayerEntity player) {
        boolean wet = player.isTouchingWater();
        boolean earlyRise = false;
        boolean atWork = working && player.isOnGround() && !wet && !committedLaunch
            && !wantJump && landing == null && !releaseForStep;
        if (!atWork) workStance.reset();
        if (!committedLaunch && (wet || player.isOnGround() || !footing.recovering(player.getPos()))) {
            double forward = wantForward ? 1 : wantBack ? -1 : 0;
            double right = wantRight ? 1 : wantLeft ? -1 : 0;
            double yaw = Math.toRadians(player.getYaw());
            double sin = Math.sin(yaw), cos = Math.cos(yaw);
            double length = forward != 0 && right != 0 ? Math.sqrt(.5) : 1;
            double dx = (-forward * sin - right * cos) * length;
            double dz = (forward * cos - right * sin) * length;
            Vec3d v = player.getVelocity();
            if (openHeading && wantSprint && !wantJump && !wantSneak && player.isSprinting()
                    && player.getHealth() > 10 && player.getHungerManager().getFoodLevel() > 10
                    && !wet && !player.horizontalCollision && canJumpNow(player)
                    && DryJump.runningRise(player.getPos(), v, dx, dz, -sin, cos,
                        perception::getObserved, client.world::getBlockState)) {
                wantJump = earlyRise = true;
                jumpCooldownTicks = 1;
            }
            // Only a dry work walk may relax a route's general proximity
            // warning. The actual stride vetoes below always take precedence.
            if (atWork) wantSneak = workStance.hold(footing, player.getPos(), v, dx, dz, wantSneak, walkingWorkPad);
            lastGuard = footing.check(player.getPos(), v, dx, dz, wet, wantJump, landing, player.isOnGround(), player.getHealth());
            switch (lastGuard) {
                case FREE -> {}
                case WALK -> wantSprint = false;
                case BRAKE -> {
                    wantForward = wantBack = wantLeft = wantRight = wantSprint = wantJump = false;
                    wantSneak = true;
                }
                case EDGE -> {
                    // Keep the displacement keys: vanilla sneak permits backing up and
                    // leaning over a bridge edge, but a jump would defeat its clamp.
                    wantSneak = true;
                    wantSprint = wantJump = false;
                }
                case RECOVER -> recoverWater(player, v);
                case STEER -> {
                    Vec3d steer = footing.steering();
                    wantForward = wantBack = wantLeft = wantRight = wantJump = wantSprint = false;
                    moveRelativeToYaw(steer.x, steer.z, false, false);
                }
            }
            if (!wet && player.isOnGround() && wantSprint && !player.isSprinting()
                    && (shortApproach && !routeRunway || wantJump
                        || !(openHeading ? clearTerrainRunway(perception, player.getPos(), dx, dz)
                            : clearRunway(perception, player.getPos(), dx, dz)))) {
                wantSprint = false;
                if (pace != null) pace = "launch_blocked";
            }
        } else if (committedLaunch) {
            footing.reset();
        } else {
            recoverWater(player, player.getVelocity());
        }
        if (wantSneak) wantSprint = false;
        if (wet || committedLaunch) {
            // Swimming and a verified running jump have their own timing.
            gait.reset();
        } else {
            boolean candidate = wantSprint && wantForward && (player.isOnGround() || player.isSprinting());
            wantSprint = gait.sprint(candidate,
                player.isSprinting(), player.horizontalCollision || attackCooldownTicks > 0
                    || player.isUsingItem() || wantUse || mining.owned(), routeRunway);
            if (pace != null && candidate) pace = !wantSprint ? "arming" : earlyRise ? "sprint_rise" : "sprint";
        }
        // Releasing only the sprint key leaves vanilla sprinting until forward is
        // released. Brake for one input tick before a slow move or a normal leap.
        if (releaseSprint(player.isSprinting(), wantSprint, wet) && player.isOnGround() && !committedLaunch) {
            wantForward = wantJump = false;
        }
    }

    // Test the actual key-bearing, not just the intended destination. Only
    // launch a sprint across known, level ground; normal walking still explores.
    static boolean clearRunway(Perception perception, Vec3d pos, double dx, double dz) {
        int y = perception.walkingFeet(BlockPos.ofFloored(pos), pos.y, true).getY();
        for (int d = 1; d <= 3; d++) {
            int x = MathHelper.floor(pos.x + dx * d);
            int z = MathHelper.floor(pos.z + dz * d);
            if (!perception.isSolidGeometry(x, y - 1, z)
                    || !perception.isDryPassable(x, y, z)
                    || !perception.isDryPassable(x, y + 1, z)) return false;
        }
        return true;
    }

    // Open-country travel crosses gentle dunes and slopes (+/- 1 block steps).
    // Permit grounded sprint launches across verified single-block terrain steps
    // while still rejecting cliffs, water, lava, cactus, fire, and unknown cells.
    static boolean clearTerrainRunway(Perception perception, Vec3d pos, double dx, double dz) {
        int y = perception.walkingFeet(BlockPos.ofFloored(pos), pos.y, true).getY();
        for (int d = 1; d <= 3; d++) {
            int x = MathHelper.floor(pos.x + dx * d);
            int z = MathHelper.floor(pos.z + dz * d);
            if (safeDryStep(perception, x, y, z)) continue;
            if (safeDryStep(perception, x, y - 1, z) && perception.isDryPassable(x, y + 1, z)) continue;
            if (safeDryStep(perception, x, y + 1, z) && perception.isSolidGeometry(x, y, z)) continue;
            return false;
        }
        return true;
    }

    private static boolean safeDryStep(Perception perception, int x, int y, int z) {
        return perception.isSolidGeometry(x, y - 1, z) && !perception.isHazardGeometry(x, y - 1, z)
            && perception.isDryPassable(x, y, z) && perception.isDryPassable(x, y + 1, z);
    }

    private void recoverWater(ClientPlayerEntity player, Vec3d v) {
        BlockPos water = footing.waterContact();
        moveRelativeToYaw(water.getX() + .5 - player.getX() - 3 * v.x,
            water.getZ() + .5 - player.getZ() - 3 * v.z, false, wantJump);
    }

    static boolean releaseSprint(boolean sprinting, boolean requested, boolean wet) {
        return sprinting && !requested && !wet;
    }

    /** Filter starts, never extend a sprint across a walk, crouch or footing veto. */
    static final class SprintCadence {
        private int clearTicks;
        private int restartDelay;
        private boolean pressed, deliberateBrake;
        private int runningTicks;

        boolean sprint(boolean requested, boolean sprinting, boolean interrupted) {
            return sprint(requested, sprinting, interrupted, false);
        }

        boolean sprint(boolean requested, boolean sprinting, boolean interrupted, boolean runway) {
            if (interrupted || pressed && (!sprinting || !requested) || !pressed && sprinting) {
                // A failed launch or short burst is evidence that this lane
                // isn't open. Don't retry on each landing or weapon cooldown.
                deliberateBrake = !interrupted && pressed && sprinting && !requested && runningTicks >= 8;
                restartDelay = runningTicks < 8 ? 24 : 12;
            } else if (restartDelay > 0) restartDelay--;
            clearTicks = requested && !interrupted && !sprinting ? Math.min(8, clearTicks + 1) : 0;
            // A voluntary brake at the end of one leg need not cost the
            // next leg. Require fresh forward input over checked ground.
            // Collisions, hits, failed launches and brief bursts still rest.
            if (deliberateBrake && runway && clearTicks >= 4) restartDelay = 0;
            pressed = requested && !interrupted && restartDelay == 0
                && (pressed && sprinting || clearTicks >= (runway ? 3 : 8));
            runningTicks = pressed ? Math.min(8, runningTicks + 1) : 0;
            return pressed;
        }

        void reset() {
            clearTicks = restartDelay = runningTicks = 0;
            pressed = deliberateBrake = false;
        }
    }

    void releaseKeys() {
        mining.release();
        gait.reset();
        clearAim();
        glanceHoldUntilTick = -1;
        lastFrameNs = 0;
        var opts = client.options;
        if (opts == null) return;
        opts.forwardKey.setPressed(false);
        opts.backKey.setPressed(false);
        opts.leftKey.setPressed(false);
        opts.rightKey.setPressed(false);
        opts.jumpKey.setPressed(false);
        sprintKey(false);
        sneakKey(false);
        workStance.reset();
        opts.attackKey.setPressed(false);
        opts.useKey.setPressed(false);
        wantForward = wantBack = wantLeft = wantRight = wantJump = wantSprint = wantSneak = wantUse = false;
    }

    long aimRevision() { return aimRevision; }

    void clearAim() {
        motion.stop();
    }

    void deliberateWork() { working = true; }
    void walkOnWorkPad() { walkingWorkPad = true; }
    void releaseForStep() {
        releaseForStep = true;
        if (walkingWorkPad) wantSneak = false;
    }

    /** A bucket must see the same pose that will be held through the use.
     * The caller separately checks the live ray and consecutive eye samples. */
    boolean workPoseReady() {
        var player = client.player;
        if (player == null || !working || !player.isOnGround() || player.isTouchingWater()
                || player.isInLava() || player.hasVehicle() || wantJump || landing != null || committedLaunch
                || wantForward || wantBack || wantLeft || wantRight || releaseForStep) return false;
        boolean brace = workStance.stationary(footing, player.getPos(), player.getVelocity(), wantSneak);
        return player.isSneaking() == brace;
    }

    /** A placement or controlled cut requests its own pose. Keep the extra
     * clearance at a lip, but recheck it even if the player hasn't moved. */
    static final class WorkStance {
        private boolean braced;
        private double lastDx, lastDz;

        void reset() {
            lastDx = lastDz = 0;
            braced = false;
        }

        boolean stationary(FootingGuard footing, Vec3d pos, Vec3d velocity, boolean requested) {
            return requested || footing.workEdge(pos, velocity, 0, 0, braced);
        }

        boolean hold(FootingGuard footing, Vec3d pos, Vec3d velocity, double dx, double dz,
                     boolean requested, boolean walkingPad) {
            if (walkingPad) {
                // A tiny yaw correction can switch the actual keys between
                // parallel and diagonal. Recheck both neighboring bearings
                // before releasing. A stop, reversal or new floor wins now.
                double alignment = dx * lastDx + dz * lastDz;
                braced = footing.workEdge(pos, velocity, dx, dz, braced)
                    || braced && alignment > .5 && (dx != lastDx || dz != lastDz)
                        && footing.workEdge(pos, velocity, lastDx, lastDz, true);
                lastDx = dx;
                lastDz = dz;
            } else {
                lastDx = lastDz = 0;
                braced = dx == 0 && dz == 0 ? stationary(footing, pos, velocity, requested) : requested;
            }
            return braced;
        }
    }

    /** Short lateral steps can use the movement keys without looking away
     * from the face. Keep the last bearing if the work remains in view. */
    void keepWorkInView(Vec3d point) {
        var player = client.player;
        if (player == null || focused) return;
        focused = true;
        Vec3d eye = player.getEyePos();
        if (previewNeeded(eye, player.getRotationVec(1), point)) aimPoint(point, LookMode.NORMAL, true);
    }

    static boolean previewNeeded(Vec3d eye, Vec3d forward, Vec3d point) {
        var to = point.subtract(eye);
        if (to.horizontalLengthSquared() < .75 * .75 || to.lengthSquared() > 5 * 5) return false;
        return forward.dotProduct(to.normalize()) < .80;
    }

    /** Set a smooth camera goal in degrees. */
    void lookAtAngles(float yaw, float pitch, LookMode mode) {
        if (mode == LookMode.SCAN) {
            if (focused || client.player == null) return;
            yaw = motion.scanYaw(client.player.getYaw(), yaw);
        } else {
            focused = true;
        }
        setAim(yaw, pitch, mode, false);
    }

    void lookAlongTravel(float yaw, float pitch, double distance) {
        var player = client.player;
        if (focused || player == null || distance < .85) return;
        motion.focusTravel(player.getPos(), player.getYaw(), yaw, pitch, distance, tick, mix(seed ^ tick));
        setAim(motion.travelYaw, motion.travelPitch, LookMode.NORMAL, true);
    }

    void lookAlongEdge(float yaw, float pitch) {
        if (focused || client.player == null) return;
        setAim(motion.travelYaw(client.player.getYaw(), yaw, Double.POSITIVE_INFINITY, tick),
            pitch, LookMode.NORMAL, true);
    }

    static float gradePitch(double rise) {
        return (float) (8.5 - (rise > 0 ? 3.8 : 4.2) * Math.clamp(rise, -2.5, 2.5));
    }

    private void setAim(float yaw, float pitch, LookMode mode, boolean travel) {
        pitch = MathHelper.clamp(pitch, -89.5f, 89.5f);
        var player = client.player;
        if (player == null) return;
        motion.aim(player.getYaw(), player.getPitch(), yaw, pitch, mode, travel, working, tick,
            mix(seed + ++gestureSeq * 0x9e3779b97f4a7c15L));
        aimRevision++;
    }

    /** Smoothly look at a 3D world point. */
    void lookAtPoint(Vec3d point, LookMode mode) {
        aimPoint(point, mode, false);
    }

    void previewWork(Vec3d point) {
        if (!focused) aimPoint(point, LookMode.NORMAL, true);
    }

    private void aimPoint(Vec3d point, LookMode mode, boolean preview) {
        var player = client.player;
        if (player == null || point == null) return;
        Vec3d eye = player.getEyePos();
        double dx = point.x - eye.x;
        double dy = point.y - eye.y;
        double dz = point.z - eye.z;
        double horiz = Math.hypot(dx, dz);
        float yaw = horiz < .08 ? player.getYaw() : (float) Math.toDegrees(Math.atan2(-dx, dz));
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, Math.max(1e-6, horiz)));
        // Don't feed a vertical stroke's bow back into its own bearing.
        // A nearby lip still needs its own exact yaw.
        if (horiz < .25 && motion.active && Math.abs(pitch) > 70
                && Math.abs(MathHelper.wrapDegrees(yaw - player.getYaw())) < .01
                && Math.abs(MathHelper.wrapDegrees(yaw - motion.targetYaw)) < 4) yaw = motion.targetYaw;
        if (preview) {
            focused = true;
            setAim(yaw, pitch, mode, true);
        } else {
            lookAtAngles(yaw, pitch, mode);
        }
    }

    void attachCameraTrace(CameraTrace trace) {
        cameraTrace = trace;
    }

    /**
     * Per-render-frame smooth human-like camera controller.
     * Uses velocity-carrying bounded acceleration/braking, natural effort variation,
     * and subtle perpendicular arc curvature so camera movement feels organic, never robotic.
     */
    void steerFrame() {
        long now = System.nanoTime();
        if (lastFrameNs == 0) {
            if (cameraTrace != null) cameraTrace.gap();
            lastFrameNs = now;
            return;
        }
        double dt = Math.min(0.05, Math.max(0.001, (now - lastFrameNs) * 1e-9));
        lastFrameNs = now;

        var player = client.player;
        boolean record = cameraTrace != null && player != null && client.currentScreen == null
            && !client.isPaused() && client.getOverlay() == null && player.isAlive()
            && player.getWorld() == client.world;
        if (cameraTrace != null && !record) cameraTrace.gap();
        if (player == null || client.currentScreen != null || !motion.active) {
            motion.damp(Math.max(0, 1 - dt * 14));
            if (record) cameraTrace.sample(now, tick, null, false, player.getYaw(), player.getPitch(),
                player.getYaw(), player.getPitch(), 0, 0);
            return;
        }

        float curYaw = player.getYaw();
        float curPitch = player.getPitch();
        double dy = motion.yawError(curYaw, motion.targetYaw);
        double dp = motion.targetPitch - curPitch;
        motion.step(dy, dp, dt);
        if (motion.yawStep != 0 || motion.pitchStep != 0) {
            // Vanilla changeLookDirection multiplies cursor units by 0.15 degrees.
            player.changeLookDirection(motion.yawStep / .15, motion.pitchStep / .15);
            totalYawTravel += Math.abs(motion.yawStep);
            totalPitchTravel += Math.abs(motion.pitchStep);
        }
        if (record) cameraTrace.sample(now, tick, motion.mode(), motion.travel(), curYaw, curPitch,
            player.getYaw(), player.getPitch(), dy, dp);
    }

    /**
     * Humanized discrete saccade-and-fixation looking around:
     * Holds each gaze fixation STILL for a varied human dwell (never drags along a robotic sine wave!),
     * then flicks with curved wrist-arc motion to a new discrete yaw+pitch point (natural vertical variation,
     * never a flat straight horizontal line!).
     */
    void lookAroundHumanized(float baseYaw, float basePitch, float maxYawOffset, float pitchSpread,
                             int currentTick, LookMode mode) {
        if (focused || client.player == null) return;
        // Some callers ask to glance around the current view. Do not feed
        // the previous glance's own offset back into the next baseline.
        if (currentTick >= glanceLastTick && currentTick - glanceLastTick <= 8
                && !Float.isNaN(glanceAnchorBaseYaw) && baseYaw == client.player.getYaw()) {
            baseYaw = glanceAnchorBaseYaw;
        }
        boolean reset = glanceHoldUntilTick < 0
            || currentTick < glanceLastTick
            || currentTick - glanceLastTick > 8
            || Float.isNaN(glanceAnchorBaseYaw)
            || Math.abs(MathHelper.wrapDegrees(baseYaw - glanceAnchorBaseYaw)) > 38.0f;
        glanceLastTick = currentTick;
        if (reset || currentTick >= glanceHoldUntilTick) {
            long h1 = mix(seed ^ (currentTick * 0x9e3779b97f4a7c15L) ^ (gestureSeq * 0xbf58476d1ce4e5b9L));
            long h2 = mix(h1 ^ 0x94d049bb133111ebL);
            long h3 = mix(h2 ^ 0x517cc1b727220a95L);
            double uYaw = ((h1 >>> 11) & ((1L << 53) - 1)) * 0x1.0p-53;
            double uPitch = ((h2 >>> 11) & ((1L << 53) - 1)) * 0x1.0p-53;
            double uHold = ((h3 >>> 11) & ((1L << 53) - 1)) * 0x1.0p-53;

            glanceAnchorBaseYaw = baseYaw;
            if (reset || glanceOnSide) {
                // Return to a natural forward fixation (small organic offset + varied pitch, hold 1.1-2.5s)
                glanceOnSide = false;
                glanceYawOffset = (float) ((uYaw - 0.5) * Math.min(18.0, maxYawOffset * 0.35));
                glancePitchOffset = (float) ((uPitch - 0.5) * pitchSpread * 1.1);
                glanceHoldUntilTick = currentTick + 22 + (int) Math.round(uHold * 28.0);
            } else {
                // Flick to a discrete left or right side glance with organic vertical pitch variation, hold 0.55-1.15s
                glanceOnSide = true;
                if (((h3 >>> 2) & 3L) != 0L) {
                    glanceLastSide = -glanceLastSide;
                }
                double frac = 0.48 + 0.52 * uYaw;
                glanceYawOffset = (float) (glanceLastSide * maxYawOffset * frac);
                glancePitchOffset = (float) ((uPitch - 0.45) * 2.0 * pitchSpread);
                glanceHoldUntilTick = currentTick + 11 + (int) Math.round(uHold * 12.0);
            }
        }
        float yaw = glanceAnchorBaseYaw + glanceYawOffset;
        float pitch = basePitch + glancePitchOffset;
        if (mode == LookMode.NORMAL) {
            setAim(motion.travelYaw(client.player.getYaw(), yaw, Double.POSITIVE_INFINITY, tick), pitch, mode, true);
        } else lookAtAngles(yaw, pitch, mode);
    }

    private static long mix(long v) {
        v = (v ^ (v >>> 30)) * 0xbf58476d1ce4e5b9L;
        v = (v ^ (v >>> 27)) * 0x94d049bb133111ebL;
        return v ^ (v >>> 31);
    }

    static double angleDist(float yaw1, float pitch1, float yaw2, float pitch2) {
        return Math.hypot(MathHelper.wrapDegrees(yaw1 - yaw2), pitch1 - pitch2);
    }

    double currentAimErrorDeg() {
        var player = client.player;
        if (player == null || !motion.active) return 0;
        return angleDist(player.getYaw(), player.getPitch(), motion.targetYaw, motion.targetPitch);
    }

    /** A witnessed, bounded step down. No other column inherits its fall allowance. */
    void moveToLanding(BlockPos destination) {
        moveToLanding(destination, true);
    }

    void moveToLanding(BlockPos destination, boolean steerLook) {
        moveToward(Vec3d.ofBottomCenter(destination), false, false, false, steerLook);
        var player = client.player;
        if (player != null && (player.getHealth() > 10 || player.getY() - destination.getY() <= 3)) {
            landing = destination;
        }
    }

    /** Continuous downhill/slope steering that keeps multi-step lookahead while authorizing this witnessed landing. */
    void followSlope(Vec3d target, BlockPos destination, boolean sprint, boolean steerLook) {
        moveToward(target, sprint, false, false, steerLook);
        var player = client.player;
        if (player != null && (player.getHealth() > 10 || player.getY() - destination.getY() <= 3)) {
            landing = destination;
        }
    }

    /** Only for a verified running jump, bucket clutch or prepared waterfall ride. */
    void commitLaunch() { committedLaunch = true; }

    /**
     * Continuous 360-degree movement toward a world XZ target.
     * Supports arbitrary bearings using smooth forward/back/strafe keys (never restricted to 90-deg turns).
     */
    void followRoute(Vec3d target, boolean runway, boolean jump, boolean sneak, boolean steerLook) {
        moveToward(target, runway, jump, sneak, steerLook);
        // The steering point can be close on a long route. Keep the
        // actual key-direction and live footing checks in guardMovement.
        routeRunway = runway && wantSprint;
        pace = !runway ? "walk" : routeRunway ? "runway" : "turn";
    }

    // Open-country travel often has a bearing without an A* plan. Give
    // a sustained stride the same start as a routed one. guardMovement
    // still checks the requested keys and observed ground before launch.
    void followHeading(Vec3d target, boolean dry, boolean jump) {
        moveToward(target, dry, jump, false, false);
        routeRunway = dry && wantSprint && !shortApproach && !jump;
        openHeading = routeRunway;
        pace = !dry ? "wet" : routeRunway ? "bearing" : jump ? "rise" : "turn";
    }

    void moveToward(Vec3d target, boolean sprint, boolean jump, boolean sneak, boolean steerLook) {
        routeRunway = openHeading = false;
        var player = client.player;
        if (player == null || target == null) return;
        landing = null;
        committedLaunch = false;
        double dx = target.x - player.getX();
        double dz = target.z - player.getZ();
        double horiz = Math.hypot(dx, dz);
        if (horiz < 0.05) {
            wantForward = wantBack = wantLeft = wantRight = wantSprint = false;
            wantJump = jump;
            wantSneak = sneak;
            return;
        }

        float desiredYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        if (steerLook && horiz >= .85) {
            double dy = target.y - player.getY();
            float desiredPitch = gradePitch(dy * Math.min(1, 4 / horiz));
            lookAlongTravel(desiredYaw, desiredPitch, horiz);
        }

        WalkKeys keys = walkKeys(desiredYaw, player.getYaw());
        wantForward = keys.forward() > 0;
        wantBack = keys.forward() < 0;
        wantRight = keys.right() > 0;
        wantLeft = keys.right() < 0;

        wantSneak = sneak;
        shortApproach |= horiz < 3.25;
        wantSprint = sprint && wantForward && !sneak && !wantBack
            && player.getHungerManager().getFoodLevel() > 6
            && (!player.horizontalCollision || jump);

        if (player.isTouchingWater()) {
            if (jump || waterStroke(player, target, .20)) wantJump = true;
        } else if (jump && canJumpNow(player)) {
            wantJump = true;
            if (player.isOnGround()) jumpCooldownTicks = 1;
        }
    }

    record WalkKeys(int forward, int right) {}

    static WalkKeys walkKeys(float desiredYaw, float yaw) {
        double relative = Math.toRadians(MathHelper.wrapDegrees(desiredYaw - yaw));
        double forward = Math.cos(relative), right = Math.sin(relative);
        return new WalkKeys(forward > .25 ? 1 : forward < -.35 ? -1 : 0,
            right > .32 ? 1 : right < -.32 ? -1 : 0);
    }

    boolean waterStroke(ClientPlayerEntity player, Vec3d target, double rise) {
        return waterStroke(footing, walkingWorkPad, player.isOnGround(), player.horizontalCollision,
            player.isSubmergedInWater() || player.isSwimming(), player.getPos(), target, rise);
    }

    static boolean waterStroke(FootingGuard footing, boolean onPad, boolean grounded, boolean blocked,
                               boolean swimming, Vec3d pos, Vec3d target, double rise) {
        if (swimming || !grounded || blocked) return true;
        return pos.y < target.y + rise && !(onPad && footing.dryStep(pos, target));
    }

    /** Strafe/retreat away from a point while keeping camera on a separate target (great for combat!). */
    void moveRelativeToYaw(double worldDx, double worldDz, boolean sprint, boolean jump) {
        routeRunway = openHeading = false;
        var player = client.player;
        if (player == null) return;
        double len = Math.hypot(worldDx, worldDz);
        if (len < 1e-4) return;
        landing = null;
        committedLaunch = false;
        float desiredYaw = (float) (Math.toDegrees(Math.atan2(worldDz, worldDx)) - 90.0);
        double relRad = Math.toRadians(MathHelper.wrapDegrees(desiredYaw - player.getYaw()));
        double fwd = Math.cos(relRad);
        double side = Math.sin(relRad);
        wantForward = fwd > 0.25;
        wantBack = fwd < -0.25;
        wantRight = side > 0.28;
        wantLeft = side < -0.28;
        wantSprint = sprint && wantForward && !wantBack && player.getHungerManager().getFoodLevel() > 6;
        wantJump = jump && (canJumpNow(player) || player.isTouchingWater());
    }

    private boolean canJumpNow(ClientPlayerEntity player) {
        if (player.isTouchingWater()) return true;
        return player.isOnGround() && jumpCooldownTicks <= 0 && hasJumpHeadroom(player);
    }

    /** Vanilla-exact collision check: never jump when a solid ceiling sits directly above the player's head! */
    boolean hasJumpHeadroom(ClientPlayerEntity player) {
        var world = client.world;
        if (player == null || world == null) return true;
        if (player.isTouchingWater()) return true;
        return world.isSpaceEmpty(player, player.getBoundingBox().offset(0, 0.30, 0));
    }

    void requestJump() { wantJump = true; }
    void requestSneak() {
        wantSneak = true;
        walkingWorkPad = false;
    }
    void requestHoldUse() {
        // Buckets are one-shot, ray-checked interactions, never continuous shield/food gestures.
        wantUse = client.player != null && !(client.player.getMainHandStack().getItem() instanceof BucketItem);
    }

    /** Direct boat steering controls (boats turn via left/right keys and row via forward/back). */
    void steerBoat(boolean forward, boolean back, boolean left, boolean right) {
        wantForward = forward;
        wantBack = back;
        wantLeft = left;
        wantRight = right;
        wantSprint = false;
        wantJump = false;
        wantSneak = false;
    }

    static Vec3d columnAim(Vec3d eye, BlockPos pos, float yaw) {
        if (Math.abs(eye.x - pos.getX() - .5) > .35 || Math.abs(eye.z - pos.getZ() - .5) > .35) return null;
        boolean above = eye.y > pos.getY() + 1;
        if (!above && eye.y >= pos.getY()) return null;
        double angle = Math.toRadians(yaw);
        return new Vec3d(eye.x - .10 * Math.sin(angle), pos.getY() + (above ? .99 : .01),
            eye.z + .10 * Math.cos(angle));
    }

    /** Shared by a movement preview and the later, ray-checked action. */
    record RouteAim(long seed) {
        Vec3d pillar(Vec3d eye, BlockPos support, float yaw) {
            double reach = .11 + .09 * ((mix(seed ^ support.asLong()) & 255) / 255.0);
            double bearing = Math.toRadians(yaw);
            return new Vec3d(eye.x - reach * Math.sin(bearing), support.getY() + .99,
                eye.z + reach * Math.cos(bearing));
        }

        Vec3d cut(Vec3d eye, BlockPos pos, Pathfinder.Step step, float yaw) {
            Vec3d vertical = columnAim(eye, pos, yaw);
            if (vertical != null) return vertical;
            long sample = mix(seed ^ pos.asLong());
            double offset = .30 + .40 * ((sample >>> 8 & 255) / 255.0);
            // One side of a tread for consecutive cuts, not the same center
            // line for the entire tunnel or an alternating left/right sweep.
            double side = ((mix(seed ^ step.to().asLong()) & 255) - 127.5) * .0007;
            return routeCutPoint(eye, pos, step, offset, side);
        }
    }

    /**
     * Find a natural, reachable, off-center point on a visible face of `pos`.
     * Uses raycasting so we only aim at genuinely visible faces, never dead-center unless required.
     */
    Vec3d findAimPoint(BlockPos pos) {
        var player = client.player;
        var world = client.world;
        if (player == null || world == null || pos == null) return null;

        Vec3d eye = player.getEyePos();
        // Headroom and floor cuts are vertical gestures. Prefer a reachable
        // point along the existing sight plane, even if an old aim was cached.
        Vec3d vertical = columnAim(eye, pos, player.getYaw());
        if (vertical != null && eye.squaredDistanceTo(vertical) <= REACH_SQ
                && rayHitsBlock(world, player, eye, vertical, pos)) return vertical;
        // Reuse cached point if still visible and within reach (prevents aim jitter!)
        if (pos.equals(cachedAimBlock) && cachedAimPoint != null && eye.squaredDistanceTo(cachedAimPoint) <= REACH_SQ) {
            if (rayHitsBlock(world, player, eye, cachedAimPoint, pos)) {
                return cachedAimPoint;
            }
        }

        // Deterministic slight off-center offset per block (0.28..0.72 range)
        long h = mix(pos.asLong() ^ seed);
        double uOff = 0.30 + 0.40 * (((h >>> 8) & 0xFF) / 255.0);
        double vOff = 0.30 + 0.40 * (((h >>> 16) & 0xFF) / 255.0);

        Vec3d center = Vec3d.ofCenter(pos);
        // Sort candidate faces by dot product toward player eye
        Direction[] faces = Direction.values();
        Vec3d bestPoint = null;
        Direction bestFace = null;
        double bestScore = Double.POSITIVE_INFINITY;

        for (Direction face : faces) {
            Vec3d normal = Vec3d.of(face.getVector());
            // Face should generally face the eye
            double facing = normal.dotProduct(eye.subtract(center));
            if (facing < -0.35) continue;

            // Try natural off-center point first, then slightly inset center
            double[][] candidates = {
                {uOff, vOff},
                {0.5, 0.5},
                {0.22, 0.5}, {0.78, 0.5}, {0.5, 0.22}, {0.5, 0.78}
            };
            for (double[] uv : candidates) {
                Vec3d pt = pointOnFace(pos, face, uv[0], uv[1]);
                double dSq = eye.squaredDistanceTo(pt);
                if (dSq > REACH_SQ) continue;
                if (rayHitsBlock(world, player, eye, pt, pos)) {
                    double score = dSq + (uv[0] == 0.5 && uv[1] == 0.5 ? 0.25 : 0.0);
                    if (score < bestScore) {
                        bestScore = score;
                        bestPoint = pt;
                        bestFace = face;
                    }
                    break; // found a good point on this face
                }
            }
        }

        // The six cube faces miss inset outlines such as torches. Use the
        // witnessed shape only, and still require an unobstructed live hit.
        if (bestPoint == null && perception != null) {
            bestPoint = outlineAim(pos, eye, perception.getObserved(pos),
                point -> rayHitsBlock(world, player, eye, point, pos));
        }
        if (bestPoint != null) {
            cachedAimBlock = pos.toImmutable();
            cachedAimFace = bestFace;
            cachedAimPoint = bestPoint;
        }
        return bestPoint;
    }

    static Vec3d outlineAim(BlockPos pos, Vec3d eye, BlockState seen,
                            java.util.function.Predicate<Vec3d> firstHit) {
        if (seen == null || seen.isAir() || !seen.getFluidState().isEmpty()) return null;
        var shape = seen.getOutlineShape(net.minecraft.world.EmptyBlockView.INSTANCE, pos);
        if (shape.isEmpty() || shape == net.minecraft.util.shape.VoxelShapes.fullCube()) return null;
        for (Box box : shape.getBoundingBoxes()) {
            Vec3d point = box.getCenter().add(Vec3d.of(pos));
            if (eye.squaredDistanceTo(point) <= REACH_SQ && firstHit.test(point)) return point;
        }
        return null;
    }

    /** Find a visible face point on a support block to place a new block at `placePos`. */
    record PlacementHit(BlockPos support, Direction face, Vec3d point) {}

    /** Choose the ray from the pose that will be held through a click.
     * A standing-only ray over a lip is not a usable crouched contact. */
    record WorkHit(PlacementHit contact, boolean crouch) {
        static WorkHit choose(boolean brace, java.util.function.Function<Boolean, PlacementHit> ray,
                              java.util.function.Predicate<BlockPos> needsSneak) {
            if (!brace) {
                var upright = ray.apply(false);
                if (upright != null && !needsSneak.test(upright.support())) return new WorkHit(upright, false);
            }
            var low = ray.apply(true);
            return low == null ? null : new WorkHit(low, true);
        }
    }

    WorkHit workHit(BlockPos target) {
        var player = client.player;
        var world = client.world;
        if (player == null || world == null) return null;
        boolean brace = workStance.stationary(footing, player.getPos(), player.getVelocity(), wantSneak);
        return WorkHit.choose(brace, low -> {
            var pose = low ? net.minecraft.entity.EntityPose.CROUCHING : net.minecraft.entity.EntityPose.STANDING;
            if (player.getPose() == pose) return findPlacementHit(target);
            if (!low && !world.isSpaceEmpty(player, player.getDimensions(pose).getBoxAt(player.getPos()))) return null;
            var eye = player.getPos().add(0, player.getEyeHeight(pose), 0);
            return findPlacementHit(target, false, eye);
        }, p -> {
            var state = world.getBlockState(p);
            return state.hasBlockEntity() || SurvivalReflexes.isInteractiveBlockForUse(state)
                || !state.isFullCube(world, p);
        });
    }

    boolean placeWork(WorkHit placement, int slot) {
        var player = client.player;
        var hit = placement.contact();
        if (placement.crouch()) requestSneak();
        var pose = placement.crouch() ? net.minecraft.entity.EntityPose.CROUCHING : net.minecraft.entity.EntityPose.STANDING;
        if (player == null || player.getPose() != pose || !workPoseReady()) {
            lookAtPoint(hit.point(), LookMode.FINE);
            return false;
        }
        return placeBlockAgainst(hit.support(), hit.face(), hit.point(), slot);
    }

    PlacementHit findPlacementHit(BlockPos placePos) {
        return findPlacementHit(placePos, false);
    }

    PlacementHit findPlacementHit(BlockPos placePos, boolean nonSolid) {
        var player = client.player;
        return player == null ? null : findPlacementHit(placePos, nonSolid, player.getEyePos());
    }

    private PlacementHit findPlacementHit(BlockPos placePos, boolean nonSolid, Vec3d eye) {
        var player = client.player;
        var world = client.world;
        if (player == null || world == null) return null;

        // Check if player body overlaps placePos (non-solid blocks like torches CAN be placed at player feet!)
        if (!nonSolid) {
            Box blockBox = new Box(placePos);
            if (player.getBoundingBox().intersects(blockBox)) return null;
        }

        // Prefer placing against bottom (top face of block below), then horizontal neighbors, then top
        long sample = mix(seed ^ placePos.asLong());
        double u = .39 + .22 * ((sample & 255) / 255.0);
        double v = .37 + .26 * ((sample >>> 8 & 255) / 255.0);
        Direction[] order = {Direction.DOWN, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.UP};
        for (Direction dir : order) {
            BlockPos support = placePos.offset(dir);
            BlockState st = world.getBlockState(support);
            if (st.isAir() || !st.getFluidState().isEmpty() || st.isReplaceable()) continue;
            Direction clickFace = dir.getOpposite();
            Vec3d vertical = columnAim(eye, support, player.getYaw());
            if (vertical != null && eye.squaredDistanceTo(vertical) <= REACH_SQ) {
                BlockHitResult hit = raycastBlock(world, player, eye, vertical);
                if (hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(support)
                        && hit.getSide() == clickFace) return new PlacementHit(support, clickFace, vertical);
            }
            // While leaning over a lip, even a small lateral offset can
            // demand a near quarter-turn. Aim back along the support normal.
            double across = u;
            if (clickFace.getAxis().isHorizontal()) {
                boolean xFace = clickFace.getAxis() == Direction.Axis.X;
                double normal = xFace ? eye.x - support.getX() - .5 : eye.z - support.getZ() - .5;
                double lateral = xFace ? eye.z - support.getZ() : eye.x - support.getX();
                if (Math.abs(normal) < .85 && lateral > .08 && lateral < .92) across = lateral;
            }
            double[][] uvs = {
                {across, v}, {0.5, 0.5}, {0.5, 0.80}, {0.32, 0.62}, {0.68, 0.38},
                {0.5, 0.22}, {0.2, 0.2}, {0.8, 0.8}, {0.5, 0.15}, {0.5, 0.85}
            };
            for (double[] uv : uvs) {
                Vec3d pt = pointOnFace(support, clickFace, uv[0], uv[1]);
                if (eye.squaredDistanceTo(pt) > REACH_SQ) continue;
                BlockHitResult hit = raycastBlock(world, player, eye, pt);
                if (hit.getType() == HitResult.Type.BLOCK
                        && hit.getBlockPos().equals(support)
                        && hit.getSide() == clickFace) {
                    return new PlacementHit(support, clickFace, pt);
                }
            }
        }
        return null;
    }

    private static Vec3d pointOnFace(BlockPos pos, Direction face, double u, double v) {
        double x = pos.getX();
        double y = pos.getY();
        double z = pos.getZ();
        double eps = 0.01;
        return switch (face) {
            case DOWN -> new Vec3d(x + u, y + eps, z + v);
            case UP -> new Vec3d(x + u, y + 1.0 - eps, z + v);
            case NORTH -> new Vec3d(x + u, y + v, z + eps);
            case SOUTH -> new Vec3d(x + u, y + v, z + 1.0 - eps);
            case WEST -> new Vec3d(x + eps, y + v, z + u);
            case EAST -> new Vec3d(x + 1.0 - eps, y + v, z + u);
        };
    }

    private static BlockHitResult raycastBlock(ClientWorld world, ClientPlayerEntity player, Vec3d eye, Vec3d point) {
        Vec3d dir = point.subtract(eye);
        Vec3d end = eye.add(dir.multiply(1.03));
        return world.raycast(new RaycastContext(eye, end, RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, player));
    }

    private static boolean rayHitsBlock(ClientWorld world, ClientPlayerEntity player, Vec3d eye, Vec3d point, BlockPos target) {
        BlockHitResult hit = raycastBlock(world, player, eye, point);
        return hit.getType() == HitResult.Type.BLOCK && hit.getBlockPos().equals(target);
    }

    /**
     * Smoothly aim at and mine a block with early-strike overlap:
     * begins holding attack as soon as the live crosshair touches the target block
     * (or an obstructing leaf/foliage directly in front of it), even before camera settles!
     * Returns true if the block is already air/broken.
     */
    boolean mineBlock(BlockPos pos, boolean allowClearMask) {
        return mineBlock(pos, allowClearMask, false);
    }

    boolean mineBlock(BlockPos pos, boolean allowClearMask, boolean allowDigObstructor) {
        return mineBlock(pos, allowClearMask, allowDigObstructor, null, HeldMining.Purpose.ORDINARY, () -> true);
    }

    void minePassage(BlockPos pos, BooleanSupplier guard) {
        mineBlock(pos, false, false, null, HeldMining.Purpose.ORDINARY, guard);
    }

    void mineForHarvest(BlockPos pos) {
        mineBlock(pos, false, false, null, HeldMining.Purpose.HARVEST, () -> true);
    }

    void putOutFire(BlockPos pos) {
        if (!FireContact.flame(client.world.getBlockState(pos))) return;
        mineBlock(pos, false, false, null, HeldMining.Purpose.PUT_OUT_FIRE,
            () -> FireContact.flame(client.world.getBlockState(pos)));
    }

    /** The guard must verify live containment and retreat for this exact cut without acting. */
    void mineGuarded(BlockPos pos, BooleanSupplier guard) {
        mineBlock(pos, false, false, null, HeldMining.Purpose.CONTAINED, guard);
    }

    void clearEmbeddedBlock(BlockPos pos) {
        mineBlock(pos, false, false, null, HeldMining.Purpose.UNBURY, () -> true);
    }

    static Vec3d routeCutPoint(Vec3d eye, BlockPos pos, Pathfinder.Step step, double offset, double side) {
        BlockPos from = step.from(), to = step.to();
        int dx = to.getX() - from.getX(), dz = to.getZ() - from.getZ();
        if (Math.abs(dx) + Math.abs(dz) != 1) return null;
        double lateral = dx == 0 ? eye.x - pos.getX() : eye.z - pos.getZ();
        if (lateral < .08 || lateral > .92) return null;
        if (pos.getX() == from.getX() && pos.getZ() == from.getZ() && eye.y < pos.getY()) {
            // Headroom directly above us: aim a little ahead on the underside.
            return new Vec3d(MathHelper.clamp(eye.x + .2 * dx, pos.getX() + .04, pos.getX() + .96),
                pos.getY() + .01, MathHelper.clamp(eye.z + .2 * dz, pos.getZ() + .04, pos.getZ() + .96));
        }
        if (pos.getX() != to.getX() || pos.getZ() != to.getZ()) return null;
        boolean top = eye.y > pos.getY() + 1;
        // Keep paired level cuts close to the seam. The upper block
        // presents its front face, the lower one its newly exposed top.
        if (step.kind() == Pathfinder.MoveKind.DIG_WALK && to.getY() == from.getY()) {
            double reach = (pos.getX() + .5 - eye.x) * dx + (pos.getZ() + .5 - eye.z) * dz;
            if (top) offset = .66 + .4 * offset;
            else offset = MathHelper.clamp(eye.y - pos.getY() - Math.max(.25, reach - .5) * (.25 - .29 * offset), .2, .8);
        }
        double along = top ? offset - .5 : -.49;
        double depth = (pos.getX() + .5 - eye.x) * dx + (pos.getZ() + .5 - eye.z) * dz + along;
        double limit = .11 * Math.max(0, depth);
        double cross = MathHelper.clamp(lateral + MathHelper.clamp(side, -limit, limit), .08, .92) - lateral;
        return new Vec3d(dx == 0 ? eye.x + cross : pos.getX() + .5 + along * dx,
            pos.getY() + (top ? .99 : offset), dz == 0 ? eye.z + cross : pos.getZ() + .5 + along * dz);
    }

    void mineRouteBlock(BlockPos pos, Pathfinder.Step step, BooleanSupplier guard) {
        mineBlock(pos, false, false, step, HeldMining.Purpose.ROUTE, guard);
    }

    private boolean mineBlock(BlockPos pos, boolean allowClearMask, boolean allowDigObstructor,
                              Pathfinder.Step step, HeldMining.Purpose purpose, BooleanSupplier guard) {
        var player = client.player;
        var world = client.world;
        if (player == null || world == null || player.hasVehicle()) return false;
        BlockState state = world.getBlockState(pos);
        if (state.isAir() || !state.getFluidState().isEmpty()) {
            cachedAimBlock = null;
            return true;
        }

        Vec3d aim = null;
        if (step != null) {
            Vec3d eye = player.getEyePos();
            Vec3d candidate = routeAim.cut(eye, pos, step, player.getYaw());
            if (candidate != null && eye.squaredDistanceTo(candidate) <= REACH_SQ
                    && rayHitsBlock(world, player, eye, candidate, pos)) aim = candidate;
        }
        if (purpose == HeldMining.Purpose.PUT_OUT_FIRE) aim = FireContact.contact(pos);
        if (aim == null) aim = findAimPoint(pos);
        boolean occluded = (aim == null);
        if (aim == null) {
            aim = Vec3d.ofCenter(pos);
        }
        lookAtPoint(aim, purpose == HeldMining.Purpose.PUT_OUT_FIRE ? LookMode.COMBAT : LookMode.NORMAL);

        if (!(client.crosshairTarget instanceof BlockHitResult hit) || hit.getType() != HitResult.Type.BLOCK
                || player.getEyePos().squaredDistanceTo(hit.getPos()) > REACH_SQ) return false;
        BlockPos hitPos = hit.getBlockPos();
        BlockState contact = hitPos.equals(pos) ? state : world.getBlockState(hitPos);
        if (!hitPos.equals(pos)) {
            // A leaf or soft block swept past during a turn is not necessarily in our way.
            if (!occluded || !(allowClearMask && isClearableMask(contact)
                    || allowDigObstructor && isSafeObstructorToDig(contact))
                    || !rayHitsBlock(world, player, player.getEyePos(), aim, hitPos)) return false;
        }
        var inv = player.getInventory();
        var previous = mining.consumed();
        boolean continuing = previous != null && previous.matches(tick - 1, world, player, hitPos, contact)
            && previous.slot() == inv.selectedSlot
            && ItemStack.areItemsAndComponentsEqual(previous.hand(), player.getMainHandStack());
        int slot = purpose == HeldMining.Purpose.PUT_OUT_FIRE ? inv.selectedSlot
            : miningSlot(inv, inv.selectedSlot, contact, contact.getHardness(world, hitPos), continuing, purpose);
        if (slot < 0 || !HeldMining.permits(contact, inv.getStack(slot), purpose, player.getBlockPos(), hitPos))
            return false;
        if (slot != inv.selectedSlot) inv.selectedSlot = slot;
        boolean startedDrift = false;
        if (hitPos.equals(pos) && (purpose == HeldMining.Purpose.ORDINARY
                || purpose == HeldMining.Purpose.HARVEST || purpose == HeldMining.Purpose.ROUTE)) {
            Vec3d center = Vec3d.ofCenter(pos);
            miningStance.observeBreak(pos, tick, player.getPos(), center, step != null);
            boolean canShift = player.isOnGround() && !wantSneak && !player.isTouchingWater() && !player.isInLava()
                && !player.isOnFire() && !wantForward && !wantBack && !wantLeft && !wantRight && !wantJump
                && (perception == null || !perception.isCombatFlowActive());
            Vec3d activeAim = aim;
            MiningStance.Move shift = miningStance.decideMove(tick, pos, player.getPos(), center,
                canShift, m -> safeMiningStep(world, player, pos, activeAim, m));
            if (shift != null) {
                moveRelativeToYaw(shift.dx(), shift.dz(), false, false);
            }
            if (cachedAimBlock != null && cachedAimBlock.equals(pos) && cachedAimFace != null && cachedAimPoint != null) {
                double[] uv = miningStance.nextFaceDrift(tick, pos, cachedAimFace);
                if (uv != null) {
                    Vec3d drifted = pointOnFace(pos, cachedAimFace, uv[0], uv[1]);
                    Vec3d mid = cachedAimPoint.lerp(drifted, 0.5);
                    Vec3d eye = player.getEyePos();
                    Vec3d toCur = cachedAimPoint.subtract(eye).normalize();
                    Vec3d toNew = drifted.subtract(eye).normalize();
                    double driftDeg = Math.toDegrees(Math.acos(MathHelper.clamp(toCur.dotProduct(toNew), -1.0, 1.0)));
                    if (driftDeg <= 5.0 && eye.squaredDistanceTo(drifted) <= REACH_SQ
                            && rayHitsBlock(world, player, eye, mid, pos)
                            && rayHitsBlock(world, player, eye, drifted, pos)) {
                        cachedAimPoint = drifted;
                        working = true;
                        lookAtPoint(drifted, LookMode.NORMAL);
                        startedDrift = true;
                    }
                }
            }
        }
        // Let an acquired face hold the swing. A missed ray on the next
        // tick acquires it again; a leaf on the way is not the final target.
        if (!startedDrift && hitPos.equals(pos) && currentAimErrorDeg() <= 2.5) clearAim();
        mining.request(HeldMining.arm(tick, world, player, hitPos, contact, purpose, guard));
        return false;
    }

    private boolean safeMiningStep(ClientWorld world, ClientPlayerEntity player, BlockPos target,
                                   Vec3d aimPoint, MiningStance.Move move) {
        BlockPos feet = player.getBlockPos();
        BlockState hereBelow = world.getBlockState(feet.down());
        if (hereBelow.isAir() || !hereBelow.getFluidState().isEmpty()
                || hereBelow.getBlock() instanceof LeavesBlock || Perception.isHazardBlock(hereBelow)
                || !hereBelow.isSideSolidFullSquare(world, feet.down(), Direction.UP)) {
            return false;
        }
        for (double dist : new double[]{0.38, 0.68}) {
            double nx = player.getX() + move.dx() * dist;
            double nz = player.getZ() + move.dz() * dist;
            BlockPos cell = BlockPos.ofFloored(nx, player.getY(), nz);
            if (cell.equals(target) || cell.up().equals(target)) return false;
            BlockState atFeet = world.getBlockState(cell);
            BlockState atHead = world.getBlockState(cell.up());
            BlockState below = world.getBlockState(cell.down());
            if (!Perception.isPassable(atFeet) || !atFeet.getFluidState().isEmpty() || Perception.isHazardBlock(atFeet))
                return false;
            if (!Perception.isPassable(atHead) || !atHead.getFluidState().isEmpty() || Perception.isHazardBlock(atHead))
                return false;
            if (below.isAir() || !below.getFluidState().isEmpty() || below.getBlock() instanceof LeavesBlock
                    || Perception.isHazardBlock(below) || !below.isSideSolidFullSquare(world, cell.down(), Direction.UP))
                return false;
            if (perception != null && perception.isNearKnownLava(cell.getX(), cell.getY(), cell.getZ()))
                return false;
        }
        double maxReach = REACH - 0.35;
        for (double dist : new double[]{0.35, 0.65}) {
            Vec3d candEye = player.getEyePos().add(move.dx() * dist, 0, move.dz() * dist);
            if (candEye.squaredDistanceTo(aimPoint) > maxReach * maxReach
                    || !rayHitsBlock(world, player, candEye, aimPoint, target)) return false;
        }
        return true;
    }

    private static boolean isSafeObstructorToDig(BlockState state) {
        if (state.isAir() || !state.getFluidState().isEmpty()) return false;
        if (Perception.isHazardBlock(state) || Perception.isUnbreakable(state)) return false;
        if (state.getBlock() instanceof net.minecraft.block.ChestBlock || state.getBlock() instanceof net.minecraft.block.BedBlock) return false;
        if (state.isOf(Blocks.CRAFTING_TABLE) || state.isOf(Blocks.FURNACE) || state.isOf(Blocks.OBSIDIAN)) return false;
        return state.getHardness(null, BlockPos.ORIGIN) <= 5.0f;
    }

    static boolean isClearableMask(BlockState state) {
        return !state.isAir() && state.getFluidState().isEmpty()
            && (state.getBlock() instanceof LeavesBlock || state.isReplaceable()
                || state.isOf(Blocks.SNOW) || state.isOf(Blocks.VINE) || state.isOf(Blocks.COBWEB));
    }

    /**
     * Aim first; commit the hotbar selection only when the placement can be attempted.
     * Returns true once the block is placed (or placePos is already solid).
     */
    boolean placeBlockAt(BlockPos placePos, int hotbarSlot) {
        var player = client.player;
        var world = client.world;
        if (player == null || world == null) return false;
        BlockState existing = world.getBlockState(placePos);
        if (!existing.isAir() && !existing.isReplaceable()) return true;
        if (hotbarSlot < 0 || hotbarSlot > 8) return false;

        boolean nonSolid = player.getInventory().getStack(hotbarSlot).isOf(Items.TORCH);
        PlacementHit hit = findPlacementHit(placePos, nonSolid);
        return hit != null && placeBlockAgainst(hit.support(), hit.face(), hit.point(), hotbarSlot);
    }

    /** Place a block from `hotbarSlot` directly against an explicit visible support face point. */
    boolean placeBlockAgainst(BlockPos support, Direction face, Vec3d aimPoint, int hotbarSlot) {
        var player = client.player;
        var world = client.world;
        if (player == null || world == null || support == null || face == null || aimPoint == null) return false;
        if (hotbarSlot < 0 || hotbarSlot > 8) return false;

        lookAtPoint(aimPoint, LookMode.FINE);
        BlockHitResult hit = readyPlacement(client.crosshairTarget, support, face, useCooldownTicks, player.isUsingItem());
        if (hit == null || client.interactionManager == null) return false;
        player.getInventory().selectedSlot = hotbarSlot;
        var result = client.interactionManager.interactBlock(player, Hand.MAIN_HAND, hit);
        if (!result.isAccepted()) return false;
        clearAim();
        player.swingHand(Hand.MAIN_HAND);
        useCooldownTicks = 3;
        return true;
    }

    static BlockHitResult readyPlacement(HitResult crosshair, BlockPos support, Direction face,
                                         int cooldown, boolean usingItem) {
        if (cooldown > 0 || usingItem || !(crosshair instanceof BlockHitResult hit)
                || hit.getType() != HitResult.Type.BLOCK || !hit.getBlockPos().equals(support)
                || hit.getSide() != face) return null;
        return hit;
    }

    /** Right-click an interactive block (crafting table, furnace, door, etc.). */
    boolean interactBlock(BlockPos pos) {
        var player = client.player;
        var world = client.world;
        if (player == null || world == null) return false;
        Vec3d aim = findAimPoint(pos);
        if (world.getBlockState(pos).getBlock() instanceof net.minecraft.block.BedBlock
                && !net.minecraft.world.World.OVERWORLD.equals(world.getRegistryKey())) return false;
        if (aim == null) return false;
        lookAtPoint(aim, LookMode.FINE);
        HitResult ch = client.crosshairTarget;
        if (ch instanceof BlockHitResult bhr
                && bhr.getType() == HitResult.Type.BLOCK
                && bhr.getBlockPos().equals(pos)
                && useCooldownTicks <= 0) {
            if (client.interactionManager != null) {
                var res = client.interactionManager.interactBlock(player, Hand.MAIN_HAND, bhr);
                if (res.isAccepted()) {
                    player.swingHand(Hand.MAIN_HAND);
                    useCooldownTicks = 5;
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Right-click a specific block or target air/fluid cell with the hotbar item in `slot`
     * (e.g. water_bucket, lava_bucket, bucket, flint_and_steel, ender_eye on frame).
     * Handles both `interactBlock` items and vanilla `BucketItem` (`interactItem`) cleanly,
     * resolving an adjacent solid support face whenever `pos` is an air/fluid cell.
     */
    boolean useItemOnBlock(BlockPos pos, int slot) {
        var player = client.player;
        var world = client.world;
        if (player == null || world == null || client.interactionManager == null || pos == null || slot < 0 || slot >= 9) {
            return false;
        }
        ItemStack held = player.getInventory().getStack(slot);
        BlockState targetState = world.getBlockState(pos);

        if (held.getItem() instanceof BucketItem) {
            // Empty bucket scooping a fluid source
            if (held.isOf(Items.BUCKET)) {
                if (!targetState.getFluidState().isStill()) return false;
                lookAtPoint(Vec3d.ofCenter(pos), LookMode.FINE);
                return useBucket(slot, pos);
            }
            // Filled water/lava bucket pouring into an air/replaceable/fluid cell OR against a solid block
            BlockPos clickBlock;
            Direction expectedFace = null;
            Vec3d aim;
            if (targetState.isAir() || targetState.isReplaceable() || !targetState.getFluidState().isEmpty()) {
                PlacementHit hit = findPlacementHit(pos, true);
                if (hit == null) return false;
                clickBlock = hit.support();
                expectedFace = hit.face();
                aim = hit.point();
            } else {
                aim = findAimPoint(pos);
                if (aim == null) return false;
                clickBlock = pos;
            }
            lookAtPoint(aim, LookMode.FINE);
            HitResult ch = client.crosshairTarget;
            if (ch instanceof BlockHitResult bhr
                    && bhr.getType() == HitResult.Type.BLOCK
                    && bhr.getBlockPos().equals(clickBlock)
                    && (expectedFace == null || bhr.getSide() == expectedFace)) {
                return useBucket(slot, clickBlock.offset(bhr.getSide()));
            }
            return false;
        }

        // Non-bucket items: if target cell is air/replaceable (e.g. flint_and_steel on an air cell), aim at support face
        BlockPos clickBlock = pos;
        Vec3d aim = null;
        if (targetState.isAir() || targetState.isReplaceable()) {
            PlacementHit hit = findPlacementHit(pos, true);
            if (hit != null) {
                clickBlock = hit.support();
                aim = hit.point();
            }
        }
        if (aim == null) {
            aim = findAimPoint(clickBlock);
        }
        if (aim == null) return false;
        lookAtPoint(aim, LookMode.FINE);
        HitResult ch = client.crosshairTarget;
        if (ch instanceof BlockHitResult bhr
                && bhr.getType() == HitResult.Type.BLOCK
                && bhr.getBlockPos().equals(clickBlock)
                && useCooldownTicks <= 0) {
            player.getInventory().selectedSlot = slot;
            var res = client.interactionManager.interactBlock(player, Hand.MAIN_HAND, bhr);
            if (res.isAccepted()) {
                player.swingHand(Hand.MAIN_HAND);
                useCooldownTicks = 5;
                return true;
            }
            var itemRes = client.interactionManager.interactItem(player, Hand.MAIN_HAND);
            if (itemRes.isAccepted()) {
                player.swingHand(Hand.MAIN_HAND);
                useCooldownTicks = 6;
                return true;
            }
        }
        return false;
    }

    /** A bucket must never fall through to vanilla's offhand use, even on a missed scoop. */
    boolean useBucket(int slot, BlockPos expectedCell) {
        var player = client.player;
        var world = client.world;
        var interactions = client.interactionManager;
        if (player == null || world == null || interactions == null || client.currentScreen != null
                || expectedCell == null || slot < 0 || slot >= 9) return false;
        var inv = player.getInventory();
        var stack = inv.getStack(slot);
        if (!(stack.getItem() instanceof BucketItem) || player.getItemCooldownManager().isCoolingDown(stack)) return false;
        boolean scoop = stack.isOf(Items.BUCKET);
        boolean clutch = stack.isOf(Items.WATER_BUCKET) && !player.isOnGround() && player.getVelocity().y < -0.15;
        if (bucketRetryTicks > 0 && !clutch) return false;
        Vec3d eye = player.getEyePos();
        Vec3d end = eye.add(player.getRotationVec(1.0f).multiply(player.getBlockInteractionRange()));
        var hit = world.raycast(new RaycastContext(eye, end, RaycastContext.ShapeType.OUTLINE,
            scoop ? RaycastContext.FluidHandling.SOURCE_ONLY : RaycastContext.FluidHandling.NONE, player));
        if (!matchesBucketHit(hit, expectedCell, scoop, scoop && hit.getType() == HitResult.Type.BLOCK
                && world.getFluidState(hit.getBlockPos()).isStill())) return false;
        if (player.isUsingItem()) {
            if (!player.getActiveItem().isOf(Items.SHIELD)) return false;
            interactions.stopUsingItem(player);
        }
        wantUse = false;
        inv.selectedSlot = slot;
        var result = interactions.interactItem(player, Hand.MAIN_HAND);
        bucketRetryTicks = 3;
        if (!result.isAccepted()) return false;
        player.swingHand(Hand.MAIN_HAND);
        useCooldownTicks = 6;
        return true;
    }

    static boolean matchesBucketHit(BlockHitResult ray, BlockPos expectedCell, boolean scoop, boolean stillSource) {
        if (ray.getType() != HitResult.Type.BLOCK) return false;
        return scoop ? stillSource && expectedCell.equals(ray.getBlockPos())
            : expectedCell.equals(ray.getBlockPos().offset(ray.getSide()));
    }

    /** Trigger a single main-hand item use (e.g. throwing an ender eye or ender pearl). */
    boolean requestUseOnce() {
        var player = client.player;
        if (player == null || client.interactionManager == null || useCooldownTicks > 0) return false;
        var res = client.interactionManager.interactItem(player, Hand.MAIN_HAND);
        if (res.isAccepted()) {
            player.swingHand(Hand.MAIN_HAND);
            useCooldownTicks = 6;
        }
        return res.isAccepted();
    }

    /** Smoothly aim at and attack an entity when weapon cooldown is ready. */
    boolean attackEntity(Entity target) {
        return attackEntity(target, 0.90f, false);
    }

    boolean attackEntity(Entity target, float minCooldown) {
        return attackEntity(target, minCooldown, true);
    }

    /**
     * Calm, human-like directional gaze for shield blocking, peeking, or glancing at distant/occluded
     * threats. Holds the mouse completely still inside a wide `deadzoneDeg` cone (shields block the
     * entire 180-deg front arc!) instead of locking onto exact entity or flying-arrow coordinates.
     */
    void faceDirectionCoarse(Vec3d point, double deadzoneDeg) {
        var player = client.player;
        if (player == null || point == null) return;
        Vec3d eye = player.getEyePos();
        double dx = point.x - eye.x;
        double dy = point.y - eye.y;
        double dz = point.z - eye.z;
        double horiz = Math.hypot(dx, dz);
        float desiredYaw = horiz < 0.08 ? player.getYaw() : (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float desiredPitch = MathHelper.clamp((float) -Math.toDegrees(Math.atan2(dy, Math.max(1e-6, horiz))), -22.0f, 26.0f);

        double yawErr = Math.abs(MathHelper.wrapDegrees(desiredYaw - player.getYaw()));
        double pitchErr = Math.abs(desiredPitch - player.getPitch());
        double err = Math.hypot(yawErr, pitchErr * 0.6);
        if (err < deadzoneDeg) {
            focused = true;
            clearAim();
            return;
        }
        if (motion.active && angleDist(desiredYaw, desiredPitch, motion.targetYaw, motion.targetPitch) < deadzoneDeg) {
            focused = true;
            return;
        }
        // Bypass calm glance cooldown ONLY when threat is outside our front shield cone (> 45 deg off yaw!)
        if (coarseGlanceCooldown > 0 && yawErr < 45.0 && err < deadzoneDeg * 2.0) {
            return;
        }
        float jYaw = (float) ((nextAimRandom() - 0.5) * 10.0);
        float jPitch = (float) ((nextAimRandom() - 0.5) * 7.0);
        lookAtAngles(
            desiredYaw + jYaw,
            MathHelper.clamp(desiredPitch + jPitch, -24.0f, 28.0f),
            yawErr > 50.0 ? LookMode.COMBAT : LookMode.NORMAL
        );
        coarseGlanceCooldown = 6 + (int) (nextAimRandom() * 5);
    }

    /**
     * Humanized discrete flick-and-hold entity aiming:
     * - Tracks a perceptually lagged position so fast juking mobs briefly pull ahead of the crosshair.
     * - Aims across the full torso/shoulders/head (not magnetically pinned to dead center).
     * - Comes completely to REST when the crosshair already intersects the mob silhouette (zero glue!).
     * - Moves in discrete human hand flicks (with slight ballistic overshoot/imprecision) separated by
     *   200-450ms human re-evaluation pauses instead of 20Hz continuous servo tracking.
     */
    void aimAtEntity(Entity target, boolean urgentHostile) {
        var player = client.player;
        if (player == null || target == null || !target.isAlive()) return;
        Box box = target.getBoundingBox();
        Vec3d actualCenter = entityAimPoint(target);

        boolean freshTarget = target.getId() != trackedEntityId || trackedEntityPos == null;
        if (freshTarget) {
            trackedEntityId = target.getId();
            trackedEntityPos = actualCenter;
            trackedAimOffset = sampleEntityBodyOffset(box, urgentHostile);
            trackedAimResampleTicks = urgentHostile ? 9 : 14;
            // Brief natural target-acquisition reaction delay on new targets (50-150ms)
            trackedReactionCooldown = urgentHostile ? (1 + (int) (nextAimRandom() * 2)) : (2 + (int) (nextAimRandom() * 3));
        } else {
            double lagAlpha = urgentHostile ? 0.22 : 0.14;
            trackedEntityPos = stepTrackedPosition(trackedEntityPos, actualCenter, lagAlpha);
            if (trackedAimResampleTicks <= 0) {
                Vec3d nextOffset = sampleEntityBodyOffset(box, urgentHostile);
                trackedAimOffset = trackedAimOffset.lerp(nextOffset, 0.72);
                trackedAimResampleTicks = (urgentHostile ? 8 : 12) + (int) (nextAimRandom() * (urgentHostile ? 8 : 10));
            }
        }

        Vec3d aimPoint = trackedEntityPos.add(trackedAimOffset);
        Vec3d eye = player.getEyePos();
        double dx = aimPoint.x - eye.x;
        double dy = aimPoint.y - eye.y;
        double dz = aimPoint.z - eye.z;
        double horiz = Math.hypot(dx, dz);
        shortApproach |= horiz < 6.5;
        focused = true;
        float desiredYaw = horiz < 0.08 ? player.getYaw() : (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float desiredPitch = MathHelper.clamp((float) -Math.toDegrees(Math.atan2(dy, Math.max(1e-6, horiz))), -89.5f, 89.5f);

        double errDeg = angleDist(desiredYaw, desiredPitch, player.getYaw(), player.getPitch());
        boolean crosshairOnTarget = client.crosshairTarget instanceof EntityHitResult ehr && ehr.getEntity() == target;

        // If crosshair is ALREADY resting on the mob's silhouette, stop moving the mouse completely!
        if (crosshairOnTarget) {
            clearAim();
            return;
        }
        if (!shouldUpdateEntityAim(errDeg, crosshairOnTarget, urgentHostile, trackedReactionCooldown)) {
            return;
        }

        // Discrete human hand flick: slight natural overshoot on large turns (> 26 deg) + wrist imperfection
        // sized to land across the mob's silhouette without dead-center aimbot lock!
        double yawDelta = MathHelper.wrapDegrees(desiredYaw - player.getYaw());
        double pitchDelta = desiredPitch - player.getPitch();
        float overshootYaw = 0f;
        float overshootPitch = 0f;
        if (errDeg > 26.0) {
            double roll = nextAimRandom();
            double overFrac = roll < 0.50
                ? (0.03 + 0.06 * nextAimRandom())   // slight ballistic overshoot (1.5..4.5 deg)
                : (roll < 0.75 ? -(0.03 + 0.05 * nextAimRandom()) : 0.0);
            overshootYaw = (float) MathHelper.clamp(yawDelta * overFrac, -4.5, 4.5);
            overshootPitch = (float) MathHelper.clamp(pitchDelta * overFrac, -3.0, 3.0);
        }
        float jitterScale = urgentHostile ? 1.5f : 2.8f;
        float jYaw = (float) ((nextAimRandom() - 0.5) * 2.0 * jitterScale);
        float jPitch = (float) ((nextAimRandom() - 0.5) * 2.0 * (jitterScale * 0.7f));

        // Resample body aim point slightly on each discrete flick so we never lock to one fixed pixel
        trackedAimOffset = sampleEntityBodyOffset(box, urgentHostile);
        lookAtAngles(
            desiredYaw + overshootYaw + jYaw,
            desiredPitch + overshootPitch + jPitch,
            urgentHostile ? LookMode.COMBAT : LookMode.NORMAL
        );
        // Human hand pause between discrete corrective flicks (150-250ms combat, 300-550ms passive)
        trackedReactionCooldown = urgentHostile
            ? (3 + (int) (nextAimRandom() * 3))
            : (6 + (int) (nextAimRandom() * 5));
    }

    static Vec3d stepTrackedPosition(Vec3d prevPos, Vec3d actualPos, double lagAlpha) {
        if (prevPos == null) return actualPos;
        double a = MathHelper.clamp(lagAlpha, 0.05, 1.0);
        return prevPos.lerp(actualPos, a);
    }

    static boolean shouldUpdateEntityAim(double errDeg, boolean crosshairOnTarget, boolean urgentHostile, int reactionCooldown) {
        double deadzone = urgentHostile
            ? (crosshairOnTarget ? 12.0 : 3.4)
            : (crosshairOnTarget ? 15.0 : 5.5);
        if (errDeg < deadzone) return false;
        // Wait for human reaction/flick cadence; only cut short on huge sudden flank turns (> 34 deg)
        if (reactionCooldown > 0 && errDeg < (urgentHostile ? 34.0 : 40.0)) return false;
        return true;
    }

    private Vec3d sampleEntityBodyOffset(Box box, boolean urgentHostile) {
        double halfW = Math.max(0.15, (box.maxX - box.minX) * 0.5);
        double halfH = Math.max(0.20, (box.maxY - box.minY) * 0.5);
        double spread = urgentHostile ? 0.45 : 0.65;
        double ox = (nextAimRandom() - 0.5) * 2.0 * halfW * spread;
        double oy = (nextAimRandom() - 0.5) * 2.0 * halfH * (urgentHostile ? 0.44 : 0.58);
        double oz = (nextAimRandom() - 0.5) * 2.0 * halfW * spread;
        return new Vec3d(ox, oy, oz);
    }

    private double nextAimRandom() {
        long x = aimNoiseSeed;
        x ^= (x << 13);
        x ^= (x >>> 7);
        x ^= (x << 17);
        aimNoiseSeed = x;
        return ((x >>> 11) & 0x1fffffL) / (double) 0x200000L;
    }

    /** Humanized melee attack: aims naturally onto the entity silhouette and swings only when crosshair is genuinely on target. */
    boolean attackEntity(Entity target, float minCooldown, boolean urgentHostile) {
        var player = client.player;
        if (player == null || target == null || !target.isAlive()) return false;
        aimAtEntity(target, urgentHostile);

        double boxDist = distanceToBox(player.getEyePos(), target.getBoundingBox());
        if (boxDist > 3.15) return false;

        // Attack when cooldown >= minCooldown and crosshair genuinely intersects the entity hitbox
        // (allow narrow point-blank fallback only when a hostile is practically overlapping the camera)
        if (!wantUse && player.getAttackCooldownProgress(0.5f) >= minCooldown && attackCooldownTicks <= 0) {
            HitResult ch = client.crosshairTarget;
            Entity hitEntity = null;
            if (ch instanceof EntityHitResult ehr) {
                Entity hit = ehr.getEntity();
                if (hit == target) {
                    hitEntity = target;
                } else if (urgentHostile && hit instanceof net.minecraft.entity.mob.HostileEntity hostile && hostile.isAlive()
                        && perception.findVisibleHostileById(hostile.getId()) == hostile) {
                    // In multi-mob fights, never freeze waiting for a mob standing behind another hostile!
                    boolean avoidSwellingCreeper = hostile instanceof net.minecraft.entity.mob.CreeperEntity c
                        && c.getFuseSpeed() > 0;
                    if (!avoidSwellingCreeper) {
                        hitEntity = hostile;
                    }
                }
            }
            boolean pointBlankHostile = !(ch instanceof EntityHitResult) && urgentHostile
                && boxDist <= 1.45 && currentAimErrorDeg() < 12.0;
            if (pointBlankHostile) {
                hitEntity = target;
            }
            if (hitEntity != null) {
                if (client.interactionManager != null) {
                    client.interactionManager.attackEntity(player, hitEntity);
                    attackedId = hitEntity.getId();
                    player.swingHand(Hand.MAIN_HAND);
                    attackCooldownTicks = 4;
                    return true;
                }
            }
        }
        return false;
    }

    /** Aim at exact bounding-box center for small/low mobs (baby zombies, spiders), upper center for tall mobs. */
    static Vec3d entityAimPoint(Entity target) {
        Box box = target.getBoundingBox();
        Vec3d center = box.getCenter();
        // Keep swings clear of a low roof and below the Enderman's gaze.
        if (target instanceof net.minecraft.entity.mob.EndermanEntity)
            return center.subtract(0, target.getHeight() * .16, 0);
        if (target.getHeight() < 1.15f) {
            return center;
        }
        return center.add(0, target.getHeight() * 0.10, 0);
    }

    /** Exact Euclidean distance from point `p` to the nearest point on axis-aligned box `b`. */
    static double distanceToBox(Vec3d p, Box b) {
        double dx = Math.max(b.minX - p.x, Math.max(0.0, p.x - b.maxX));
        double dy = Math.max(b.minY - p.y, Math.max(0.0, p.y - b.maxY));
        double dz = Math.max(b.minZ - p.z, Math.max(0.0, p.z - b.maxZ));
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /** Trigger vanilla swap-hands key (F) to move a hotbar shield cleanly into the offhand. */
    boolean swapHands(int shieldSlot) {
        if (client.currentScreen != null || swapCooldownTicks > 0 || client.player == null
                || shieldSlot < 0 || shieldSlot >= 9 || !client.player.getInventory().getStack(shieldSlot).isOf(Items.SHIELD)) {
            return false;
        }
        client.player.getInventory().selectedSlot = shieldSlot;
        Window win = client.getWindow();
        int scan = glfwGetKeyScancode(GLFW_KEY_F);
        ((AgentKeyboardAccess) client.keyboard).agent$onKey(win.getHandle(), GLFW_KEY_F, scan, GLFW_PRESS, 0);
        ((AgentKeyboardAccess) client.keyboard).agent$onKey(win.getHandle(), GLFW_KEY_F, scan, GLFW_RELEASE, 0);
        swapCooldownTicks = 12;
        return true;
    }

    int findHotbarShield() {
        return findHotbarItem(Items.SHIELD);
    }

    static boolean hasShieldEquipped(ClientPlayerEntity player) {
        return player != null && (player.getOffHandStack().isOf(Items.SHIELD) || player.getMainHandStack().isOf(Items.SHIELD));
    }

    static boolean isShieldReady(ClientPlayerEntity player) {
        if (player == null) return false;
        ItemStack shield = player.getOffHandStack().isOf(Items.SHIELD) ? player.getOffHandStack()
            : (player.getMainHandStack().isOf(Items.SHIELD) ? player.getMainHandStack() : ItemStack.EMPTY);
        if (shield.isEmpty()) return false;
        return !player.getItemCooldownManager().isCoolingDown(shield);
    }

    /**
     * Select a main-hand slot that will NOT consume/place on right-click, so holding useKey
     * unambiguously raises an offhand shield! Prefers best melee weapon.
     */
    boolean selectShieldFriendlyMainHand() {
        var player = client.player;
        if (player == null) return false;
        if (player.getMainHandStack().isOf(Items.SHIELD)) return true;
        selectBestWeapon();
        ItemStack cur = player.getMainHandStack();
        if (isShieldFriendlyMainHand(cur)) return true;
        for (int i = 0; i < 9; i++) {
            if (isShieldFriendlyMainHand(player.getInventory().getStack(i))) {
                player.getInventory().selectedSlot = i;
                return true;
            }
        }
        return false;
    }

    private static boolean isShieldFriendlyMainHand(ItemStack st) {
        if (st.isEmpty()) return true;
        Item item = st.getItem();
        if (item instanceof SwordItem || item instanceof AxeItem || item instanceof PickaxeItem || item instanceof ShovelItem) {
            return true;
        }
        if (item == Items.SHIELD) return true;
        if (st.get(DataComponentTypes.FOOD) != null) return false;
        if (item instanceof BlockItem) return false;
        return item != Items.WATER_BUCKET && item != Items.LAVA_BUCKET && item != Items.BUCKET
            && item != Items.FLINT_AND_STEEL && item != Items.BOW && item != Items.CROSSBOW;
    }

    /** Find best non-falling solid building block in hotbar for emergency shelter walls/roof. */
    int findHotbarShelterBlock() {
        int scaf = findHotbarScaffold();
        if (scaf >= 0) return scaf;
        var player = client.player;
        if (player == null) return -1;
        for (int i = 0; i < 9; i++) {
            if (isShelterBlock(player.getInventory().getStack(i))) return i;
        }
        return -1;
    }

    static boolean isShelterBlock(ItemStack st) {
        if (st.isEmpty() || !(st.getItem() instanceof BlockItem bi)) return false;
        Block b = bi.getBlock();
        if (b instanceof FallingBlock) return false; // never sand/gravel for overhead shelter caps!
        if (b == Blocks.CRAFTING_TABLE || b == Blocks.FURNACE || b == Blocks.CHEST || b == Blocks.TNT) return false;
        BlockState def = b.getDefaultState();
        return def.blocksMovement() && def.isFullCube(net.minecraft.world.EmptyBlockView.INSTANCE, BlockPos.ORIGIN);
    }

    static int countShelterBlocks(ClientPlayerEntity player) {
        if (player == null) return 0;
        int total = 0;
        var inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            ItemStack st = inv.getStack(i);
            if (isShelterBlock(st)) total += st.getCount();
        }
        return total;
    }

    static boolean hasDigTool(ClientPlayerEntity player) {
        if (player == null) return false;
        var inv = player.getInventory();
        for (int i = 0; i < inv.size(); i++) {
            Item item = inv.getStack(i).getItem();
            if (item instanceof PickaxeItem || item instanceof ShovelItem) return true;
        }
        return false;
    }

    static double bestHotbarWeaponScore(ClientPlayerEntity player) {
        if (player == null) return 1.0;
        double best = 1.0;
        for (int i = 0; i < 9; i++) {
            best = Math.max(best, weaponScore(player.getInventory().getStack(i)));
        }
        return best;
    }

    static double bestBackpackWeaponScore(ClientPlayerEntity player) {
        if (player == null) return 1.0;
        double best = 1.0;
        for (int i = 9; i < 36; i++) {
            best = Math.max(best, weaponScore(player.getInventory().getStack(i)));
        }
        return best;
    }

    static String bestHotbarWeaponName(ClientPlayerEntity player) {
        if (player == null) return "hand";
        int bestSlot = -1;
        double best = 1.0;
        for (int i = 0; i < 9; i++) {
            double s = weaponScore(player.getInventory().getStack(i));
            if (s > best) {
                best = s;
                bestSlot = i;
            }
        }
        if (bestSlot < 0) return "hand";
        return net.minecraft.registry.Registries.ITEM.getId(player.getInventory().getStack(bestSlot).getItem()).getPath();
    }

    // The old rendered hit can briefly point at freshly broken air. It is replaceable,
    // but isn't a mask to attack. Real zero-hardness masks cost no tool durability.
    static int miningSlot(Inventory inv, int selected, BlockState contact, float hardness, boolean continuing) {
        return miningSlot(inv, selected, contact, hardness, continuing, HeldMining.Purpose.ORDINARY);
    }

    static int miningSlot(Inventory inv, int selected, BlockState contact, float hardness, boolean continuing,
                          HeldMining.Purpose purpose) {
        if (contact.isAir() || !contact.getFluidState().isEmpty() || hardness < 0) return -1;
        if (hardness == 0) return selected;
        var held = inv.getStack(selected);
        // Keep a valid cut through pickups. A newly available harvest tool
        // still matters if finishing with this hand would lose the drop.
        if (continuing && (!contact.isToolRequired() || held.isSuitableFor(contact))) return selected;
        boolean spare = !continuing && (needlessWear(held, contact) || isWorkstationItem(held));
        int best = selected;
        double bestScore = toolScore(held, contact);
        for (int i = 0; i < 9; i++) {
            if (i == selected) continue;
            var stack = inv.getStack(i);
            double candidate = toolScore(stack, contact);
            if (candidate > bestScore + 0.05
                    || spare && candidate == bestScore && cutHand(stack) > cutHand(inv.getStack(best))) {
                bestScore = candidate;
                best = i;
            }
        }
        // Save the weapon during routine harvests. Keep shears and hoes,
        // and keep the faster hand for route clearing or getting unstuck.
        if (purpose == HeldMining.Purpose.HARVEST && contact.getBlock() instanceof LeavesBlock
                && inv.getStack(best).getItem() instanceof SwordItem) {
            if (!held.isDamageable()) return selected;
            int hand = selected;
            for (int i = 0; i < 9; i++) if (cutHand(inv.getStack(i)) > cutHand(inv.getStack(hand))) hand = i;
            if (hand != selected) return hand;
        }
        // A step can span several blocks. The tool that paid for the
        // first one may be gone by the time the second comes into reach.
        if (purpose == HeldMining.Purpose.ROUTE && WaypointTools.rock(contact)
                && !inv.getStack(best).isSuitableFor(contact) && WaypointTools.upgrade(inv, contact) != null)
            return -1;
        return best;
    }

    private static boolean isWorkstationItem(ItemStack stack) {
        if (stack.isEmpty()) return false;
        Item it = stack.getItem();
        return it == Items.CRAFTING_TABLE || it == Items.FURNACE || it == Items.BLAST_FURNACE
            || it == Items.SMOKER || it == Items.CHEST || it == Items.BARREL
            || (it instanceof BlockItem bi && bi.getBlock() instanceof net.minecraft.block.BedBlock);
    }

    // Break ties only when already putting a tool away. A free hand or
    // building block is preferable to digging with food or a workstation.
    private static int cutHand(ItemStack stack) {
        if (stack.isEmpty()) return 3;
        if (stack.isDamageable()) return 0;
        return isNonFlammableScaffoldItem(stack.getItem()) ? 2 : 1;
    }

    private static boolean needlessWear(ItemStack held, BlockState contact) {
        var tool = held.get(DataComponentTypes.TOOL);
        if (tool == null || tool.damagePerBlock() <= 0 || !held.isDamageable()
                || held.isSuitableFor(contact) || held.getMiningSpeedMultiplier(contact) > 1) return false;
        // Some drops depend on the held item even at ordinary hand speed.
        if (held.isOf(Items.SHEARS)) return false;
        for (var enchantment : held.getEnchantments().getEnchantments()) {
            if (enchantment.matchesKey(Enchantments.SILK_TOUCH) || enchantment.matchesKey(Enchantments.FORTUNE)) return false;
        }
        return true;
    }

    static float toolScore(ItemStack stack, BlockState state) {
        float speed = stack.getMiningSpeedMultiplier(state);
        boolean suitable = !state.isToolRequired() || stack.isSuitableFor(state);
        if (!suitable) return 0.1f;
        // Prefer the matching tool type; conserve iron/diamond pickaxes on stone-tier rock when carrying a stone pickaxe!
        if (state.isIn(BlockTags.PICKAXE_MINEABLE)) {
            if (stack.getItem() instanceof PickaxeItem) {
                boolean stoneTierRock = state.isOf(Blocks.STONE) || state.isOf(Blocks.COBBLESTONE)
                    || state.isOf(Blocks.DEEPSLATE) || state.isOf(Blocks.COBBLED_DEEPSLATE)
                    || state.isOf(Blocks.ANDESITE) || state.isOf(Blocks.DIORITE)
                    || state.isOf(Blocks.GRANITE) || state.isOf(Blocks.TUFF)
                    || state.isOf(Blocks.DRIPSTONE_BLOCK) || state.isOf(Blocks.CALCITE)
                    || state.isOf(Blocks.SMOOTH_BASALT) || state.isOf(Blocks.BASALT)
                    || state.isOf(Blocks.COAL_ORE) || state.isOf(Blocks.DEEPSLATE_COAL_ORE)
                    || state.isOf(Blocks.IRON_ORE) || state.isOf(Blocks.DEEPSLATE_IRON_ORE)
                    || state.isOf(Blocks.COPPER_ORE) || state.isOf(Blocks.DEEPSLATE_COPPER_ORE);
                if (stoneTierRock && stack.isOf(Items.STONE_PICKAXE)) return 25.0f;
                if (stoneTierRock && stack.isOf(Items.IRON_PICKAXE)) {
                    int remaining = stack.getMaxDamage() - stack.getDamage();
                    if (remaining <= 16) return 4.0f; // preserve nearly-broken iron pickaxe for diamonds!
                }
                return 10.0f + speed;
            }
        } else if (state.isIn(BlockTags.AXE_MINEABLE)) {
            if (stack.getItem() instanceof AxeItem) return 10.0f + speed;
        } else if (state.isIn(BlockTags.SHOVEL_MINEABLE)) {
            if (stack.getItem() instanceof ShovelItem) return 10.0f + speed;
        }
        return speed;
    }

    /** Equip best melee weapon in hotbar (swords and axes are both first-class melee weapons). */
    void selectBestWeapon() {
        var player = client.player;
        if (player == null) return;
        PlayerInventory inv = player.getInventory();
        int bestSlot = inv.selectedSlot;
        double bestScore = weaponScore(inv.getStack(bestSlot));
        for (int i = 0; i < 9; i++) {
            double s = weaponScore(inv.getStack(i));
            if (s > bestScore) {
                bestScore = s;
                bestSlot = i;
            }
        }
        inv.selectedSlot = bestSlot;
    }

    static double weaponScore(ItemStack stack) {
        if (stack.isEmpty()) return 1.0;
        Item item = stack.getItem();
        // In Minecraft Java Edition, axes deal high single-hit damage (7-9 dmg) alongside swords (4-7 dmg)
        // while also doubling as fast wood/crafting-table tools; treat both as first-class combat weapons.
        if (item == Items.DIAMOND_SWORD) return 10.0;
        if (item == Items.DIAMOND_AXE) return 9.9;
        if (item == Items.IRON_SWORD) return 9.2;
        if (item == Items.IRON_AXE) return 9.1;
        if (item == Items.STONE_AXE) return 8.3;
        if (item == Items.STONE_SWORD) return 8.2;
        if (item == Items.WOODEN_AXE) return 7.1;
        if (item == Items.WOODEN_SWORD) return 7.0;
        if (item == Items.DIAMOND_PICKAXE) return 5.5;
        if (item == Items.IRON_PICKAXE) return 5.0;
        if (item == Items.STONE_PICKAXE) return 4.5;
        if (item == Items.WOODEN_PICKAXE) return 3.5;
        return 1.0;
    }

    int findHotbarItem(Item item) {
        var player = client.player;
        if (player == null) return -1;
        if (player.getMainHandStack().isOf(item)) return player.getInventory().selectedSlot;
        for (int i = 0; i < 9; i++) {
            if (player.getInventory().getStack(i).isOf(item)) return i;
        }
        return -1;
    }

    int findHotbarBoat() {
        var player = client.player;
        if (player == null) return -1;
        for (int i = 0; i < 9; i++) {
            if (SafeDescent.isBoatStack(player.getInventory().getStack(i))) return i;
        }
        return -1;
    }

    /**
     * Disposable-first ranking for movement scaffolding (pillaring, bridging, descending, shelters, molds):
     * lower rank = more "useless" / disposable block (used FIRST), preserving cobblestone and wood planks!
     * Returns Integer.MAX_VALUE if the item is not a safe solid scaffold block.
     */
    static int scaffoldDisposableRank(Item item) {
        if (item == null) return Integer.MAX_VALUE;
        return scaffoldDisposableRankById(net.minecraft.registry.Registries.ITEM.getId(item).getPath());
    }

    /** Pure, registry-free disposable ranking by vanilla item path (e.g. "dirt", "granite", "cobblestone"). */
    static int scaffoldDisposableRankById(String path) {
        if (path == null || path.isEmpty()) return Integer.MAX_VALUE;
        if (path.equals("dirt")) return 0;
        if (path.equals("coarse_dirt") || path.equals("rooted_dirt") || path.equals("mud")) return 1;
        if (path.equals("netherrack")) return 2;
        if (path.equals("granite") || path.equals("diorite") || path.equals("andesite")
                || path.equals("tuff") || path.equals("calcite") || path.equals("dripstone_block")
                || path.equals("basalt") || path.equals("smooth_basalt")) {
            return 3;
        }
        if (path.equals("terracotta") || path.endsWith("_terracotta")
                || path.equals("sandstone") || path.equals("red_sandstone")) {
            return 4;
        }
        if (path.equals("stone") || path.equals("deepslate")) return 5;
        if (path.equals("cobbled_deepslate") || path.equals("blackstone")) return 10;
        if (path.equals("cobblestone")) return 20;
        if (path.endsWith("_planks")) return 40;
        return Integer.MAX_VALUE;
    }

    static boolean isNonFlammableScaffoldItem(Item item) {
        return scaffoldDisposableRank(item) <= 20;
    }

    static boolean isNonFlammableScaffoldPath(String path) {
        return scaffoldDisposableRankById(path) <= 20;
    }

    static boolean isScaffoldItem(Item item) {
        return scaffoldDisposableRank(item) < Integer.MAX_VALUE;
    }

    private String reservedScaffoldTarget;

    void setReservedScaffoldTarget(String cleanTarget) {
        if (cleanTarget == null || cleanTarget.isBlank()) {
            this.reservedScaffoldTarget = null;
        } else {
            this.reservedScaffoldTarget = VanillaRecipeCatalog.stripNamespace(cleanTarget.trim().toLowerCase(java.util.Locale.ROOT));
        }
    }

    String reservedScaffoldTarget() {
        return reservedScaffoldTarget;
    }

    static boolean isReservedScaffold(Item item, String reserved) {
        if (reserved == null || reserved.isEmpty() || item == null) return false;
        String clean = VanillaRecipeCatalog.stripNamespace(reserved.trim().toLowerCase(java.util.Locale.ROOT));
        return net.minecraft.registry.Registries.ITEM.getId(item).getPath().equals(clean);
    }

    int findHotbarScaffold() {
        return findHotbarScaffold(false, null);
    }

    int findHotbarRouteScaffold() {
        return findHotbarScaffold(false, reservedScaffoldTarget);
    }

    int findHotbarNonFlammableScaffold() {
        return findHotbarScaffold(true, null);
    }

    private int findHotbarScaffold(boolean nonFlammableOnly, String exclude) {
        var player = client.player;
        if (player == null) return -1;
        int bestSlot = -1;
        int bestRank = Integer.MAX_VALUE;
        for (int i = 0; i < 9; i++) {
            ItemStack st = player.getInventory().getStack(i);
            if (st.isEmpty() || isReservedScaffold(st.getItem(), exclude)) continue;
            int rank = scaffoldDisposableRank(st.getItem());
            if (nonFlammableOnly && rank > 20) continue;
            if (rank < bestRank) {
                bestRank = rank;
                bestSlot = i;
            }
        }
        return bestSlot;
    }

    /** Prefer ready meals. Poisonous foods are never recovery candidates. */
    int findHotbarFood(boolean allowEmergencyRaw) {
        var player = client.player;
        if (player == null) return -1;
        int bestSlot = -1;
        int bestScore = -1;
        for (int i = 0; i < 9; i++) {
            int score = foodScore(player.getInventory().getStack(i), allowEmergencyRaw);
            if (score > bestScore) {
                bestScore = score;
                bestSlot = i;
            }
        }
        return bestSlot;
    }

    static int foodScore(ItemStack stack, boolean allowEmergencyRaw) {
        if (stack.isEmpty()) return -1;
        var food = stack.get(DataComponentTypes.FOOD);
        if (food == null) return -1;
        Item item = stack.getItem();
        if (item == Items.SPIDER_EYE || item == Items.PUFFERFISH || item == Items.POISONOUS_POTATO
                || item == Items.CHORUS_FRUIT || item == Items.SUSPICIOUS_STEW) {
            return -1;
        }
        // Both risk Hunger. Flesh feeds more and leaves the chicken for a furnace.
        if (item == Items.ROTTEN_FLESH) return allowEmergencyRaw ? 2 : -1;
        if (item == Items.CHICKEN) return allowEmergencyRaw ? 1 : -1;
        if (item == Items.BEEF || item == Items.PORKCHOP || item == Items.MUTTON || item == Items.RABBIT || item == Items.COD || item == Items.SALMON) {
            // Save cookable raw meat for the furnace unless on the verge of starving or critically hurt without cooking!
            return allowEmergencyRaw ? 3 : -1;
        }
        return 10 + food.nutrition() * 2;
    }

    boolean isMining() {
        return mining.owned() || breakingProgress() > 0f;
    }

    float breakingProgress() {
        return mining.consumed() == null ? 0f : breakingProgress(mining.consumed().target());
    }

    float breakingProgress(BlockPos expected) {
        HeldMining consumedCut = mining.consumed();
        if (expected == null || consumedCut == null || client.world == null
                || client.interactionManager == null || !client.interactionManager.isBreakingBlock()) return 0f;
        var access = (AgentMiningAccess) client.interactionManager;
        if (!expected.equals(access.agent$breakingPos())
                || !consumedCut.matches(tick - 1, client.world, client.player, expected, client.world.getBlockState(expected))) return 0f;
        return access.agent$breakingProgress();
    }

    boolean anyMovementKey() {
        return wantForward || wantBack || wantLeft || wantRight || wantJump || mining.owned() || wantUse;
    }

    double totalYawTravel() { return totalYawTravel; }
    double totalPitchTravel() { return totalPitchTravel; }
}
