package io.gameharness.survival;

import java.util.List;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.LightType;

/**
 * Continuous, human-like 3D route executor over Pathfinder.Plan.
 * Uses multi-step lookahead so the player walks/sprints smoothly at arbitrary bearings
 * without stopping at every grid cell, while validating terrain hypotheses as blocks open.
 */
final class RouteExecutor {
    enum Status { RUNNING, COMPLETE, INVALIDATED, STUCK }

    private final MinecraftClient client;
    private final Motor motor;
    private final Perception perception;
    private FloodResponse flood;

    private Pathfinder.Plan plan;
    private int stepIndex;
    private int ticksOnStep;
    private int totalStuckTicks;
    private Vec3d lastProgressPos;
    private int lastTorchTick = -200;
    private int torchAimTicks;
    private int lastStairDx;
    private int lastStairDz;
    private int lastStairTick = -1000;
    private int blocksBrokenCount;

    RouteExecutor(MinecraftClient client, Motor motor, Perception perception) {
        this.client = client;
        this.motor = motor;
        this.perception = perception;
    }

    void setFloodResponse(FloodResponse flood) {
        this.flood = flood;
    }

    int blocksBrokenCount() {
        return blocksBrokenCount;
    }

    int stairHintDx(int currentTick) {
        return currentTick - lastStairTick <= 240 ? lastStairDx : 0;
    }

    int stairHintDz(int currentTick) {
        return currentTick - lastStairTick <= 240 ? lastStairDz : 0;
    }

    void clearStairHint() {
        lastStairDx = 0;
        lastStairDz = 0;
        lastStairTick = -1000;
    }

    void setPlan(Pathfinder.Plan newPlan) {
        this.plan = newPlan;
        this.stepIndex = 0;
        this.ticksOnStep = 0;
        this.totalStuckTicks = 0;
        this.lastProgressPos = client.player == null ? null : client.player.getPos();
    }

    void clear() {
        this.plan = null;
        this.stepIndex = 0;
        this.ticksOnStep = 0;
        this.totalStuckTicks = 0;
    }

    boolean hasPlan() {
        return plan != null && !plan.isEmpty() && stepIndex < plan.steps().size();
    }

    /** True while actively executing a PILLAR step so mid-jump skyLight shifts never abort block placement at apex! */
    boolean isMidPillar() {
        return hasPlan() && plan.steps().get(stepIndex).kind() == Pathfinder.MoveKind.PILLAR;
    }

    Pathfinder.Plan currentPlan() { return plan; }

    Status tick(int currentTick, boolean allowTorches) {
        var player = client.player;
        var world = client.world;
        if (player == null || world == null || plan == null || stepIndex >= plan.steps().size()) {
            return Status.COMPLETE;
        }

        // Track genuine horizontal or grounded-elevation progress so jumping up and down in place
        // against a 2+ block high wall NEVER resets totalStuckTicks!
        Vec3d pos = player.getPos();
        if (lastProgressPos == null
                || hasMadeRealRouteProgress(lastProgressPos, pos, player.isOnGround(), motor.isMining())) {
            lastProgressPos = pos;
            totalStuckTicks = 0;
        } else {
            totalStuckTicks++;
            if (totalStuckTicks > 32) {
                clear();
                return Status.STUCK;
            }
        }

        // Advance stepIndex if we already arrived at step.to (or skipped ahead naturally while sprinting!)
        advanceArrivedSteps(player, world, currentTick);
        if (stepIndex >= plan.steps().size()) {
            return Status.COMPLETE;
        }

        Pathfinder.Step step = plan.steps().get(stepIndex);
        if (flood != null && flood.blocks(step)) {
            clear();
            return Status.INVALIDATED;
        }
        ticksOnStep++;
        int stepTimeout = (step.kind() == Pathfinder.MoveKind.BRIDGE
                || (step.kind() == Pathfinder.MoveKind.PILLAR && step.toBreak().isEmpty())) ? 55
            : (step.toBreak().isEmpty() ? (player.isTouchingWater() ? 75 : 42)
                : (TaskRunner.hasAnyPickaxe(player) ? 180 : (240 * step.toBreak().size() + 120)));
        if (ticksOnStep > stepTimeout) {
            clear();
            return Status.STUCK;
        }

        // 1. Validate live safety of the upcoming step (catches disproved underground hypotheses immediately!)
        if (!validateStepSafety(world, step)) {
            BlockPos to = step.to();
            perception.recordObserved(to, world.getBlockState(to), false);
            perception.recordObserved(to.up(), world.getBlockState(to.up()), false);
            perception.recordObserved(to.down(), world.getBlockState(to.down()), false);
            clear();
            return Status.INVALIDATED;
        }

        // 2. Break any obstructing blocks in step.toBreak (in order!)
        for (BlockPos bp : step.toBreak()) {
            BlockState st = world.getBlockState(bp);
            if (!Perception.isPassable(st) && st.getFluidState().isEmpty()) {
                // Safety recheck: never break into newly visible lava or water (allow side escape if already in water!)
                boolean waterUnsafe = player.isTouchingWater()
                    ? !world.getBlockState(bp.up()).getFluidState().isEmpty()
                    : perception.isNearKnownFluidAboveOrSide(bp.getX(), bp.getY(), bp.getZ());
                if (perception.isNearKnownLava(bp.getX(), bp.getY(), bp.getZ()) || waterUnsafe) {
                    perception.recordObserved(bp, st, false);
                    perception.recordObserved(bp.up(), world.getBlockState(bp.up()), false);
                    clear();
                    return Status.INVALIDATED;
                }
                // If out of reach, nudge closer to step.from
                if (player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(bp)) > Motor.REACH_SQ) {
                    motor.moveToward(Vec3d.ofBottomCenter(step.from()), false, false, false, false);
                }
                if (motor.mineBlock(bp, true, true)) {
                    blocksBrokenCount++;
                }
                return Status.RUNNING;
            }
        }

        // Light a dark passage between cuts, never by interrupting a swing or a bridge.
        if (allowTorches && currentTick - lastTorchTick >= 40 && player.isOnGround()
                && step.toPlace().isEmpty() && !motor.isMining() && !player.isUsingItem()) {
            BlockPos feet = player.getBlockPos();
            if (world.getLightLevel(LightType.SKY, feet) == 0
                    && world.getLightLevel(LightType.BLOCK, feet) <= 2
                    && world.getBlockState(feet).isAir()
                    && Perception.isSolidSupport(world.getBlockState(feet.down()))) {
                int torchSlot = motor.findHotbarItem(Items.TORCH);
                if (torchSlot >= 0) {
                    if (motor.placeBlockAt(feet, torchSlot) || ++torchAimTicks >= 14) {
                        lastTorchTick = currentTick;
                        torchAimTicks = 0;
                    }
                    return Status.RUNNING;
                }
            }
        }
        torchAimTicks = 0;

        // 3. Place any required scaffold blocks (PILLAR / BRIDGE)
        if (!step.toPlace().isEmpty()) {
            int scaffoldSlot = motor.findHotbarScaffold();
            if (scaffoldSlot < 0) {
                clear();
                return Status.STUCK;
            }
            for (BlockPos placePos : step.toPlace()) {
                BlockState st = world.getBlockState(placePos);
                // If falling gravel/sand already filled our PILLAR feet cell while our legs are embedded inside it,
                // mine it immediately instead of falsely treating it as a completed pillar underneath us!
                if (step.kind() == Pathfinder.MoveKind.PILLAR
                        && Perception.isSolidSupport(st)
                        && player.getY() < placePos.getY() + 0.55
                        && !Perception.isUnbreakable(st) && !Perception.isHazardBlock(st)) {
                    motor.mineBlock(placePos, true, false);
                    return Status.RUNNING;
                }
                // Clear non-solid dry obstructions (torches, and for PILLAR also replaceable plants/snow like short grass
                // whose hitbox intercepts the downward raycast onto placePos.down()!).
                boolean clearForPillar = step.kind() == Pathfinder.MoveKind.PILLAR
                    && !Perception.isSolidSupport(st) && !st.isAir() && st.getFluidState().isEmpty();
                if (clearForPillar || (!Perception.isSolidSupport(st) && !st.isAir() && !st.isReplaceable() && st.getFluidState().isEmpty())) {
                    motor.mineBlock(placePos, true, false);
                    return Status.RUNNING;
                }
                if (st.isAir() || st.isReplaceable()) {
                    if (step.kind() == Pathfinder.MoveKind.PILLAR) {
                        // Center tightly (<0.15) over block so hitbox (0.30) never clips adjacent ceiling corners!
                        Vec3d center = Vec3d.ofBottomCenter(step.from());
                        double centerDist = Math.hypot(player.getX() - center.x, player.getZ() - center.z);
                        BlockPos overhead = placePos.up(2);
                        BlockState overSt = world.getBlockState(overhead);
                        boolean overheadBlocked = shouldCheckPillarHeadroom(
                            player.isOnGround(), Perception.isPassable(overSt) && motor.hasJumpHeadroom(player));
                        if (centerDist > 0.15) {
                            motor.moveToward(center, false, false, true, false);
                        } else if (overheadBlocked) {
                            // Never hang silently on the ground when a cobweb or solid ceiling sits at placePos.up(2)
                            // (only check while on ground — in mid-air near y+1.16, a ceiling at placePos.up(3)
                            // would falsely trip offset(0, 0.30, 0) and abort right before placing the block!):
                            if (!Perception.isPassable(overSt) && overSt.getFluidState().isEmpty()
                                    && !Perception.isUnbreakable(overSt) && !Perception.isHazardBlock(overSt)
                                    && (flood == null || !flood.protects(overhead))
                                    && !perception.isNearKnownLava(overhead.getX(), overhead.getY(), overhead.getZ())) {
                                motor.mineBlock(overhead, true, false);
                            } else if (centerDist > 0.06) {
                                motor.moveToward(center, false, false, true, false);
                            } else {
                                clear();
                                return Status.STUCK;
                            }
                        } else {
                            // Select the scaffold only when placing it at the jump apex.
                            // Using 89 deg avoids sneak-eye-height pitch shortfalls and gimbal yaw flips.
                            Vec3d downPoint = new Vec3d(placePos.getX() + 0.5, placePos.getY() - 0.01, placePos.getZ() + 0.5);
                            motor.lookAtAngles(player.getYaw(), 89.0f, Motor.LookMode.FINE);
                            boolean aimedAtFloor = isPillarFloorAimed(
                                player.getPitch(),
                                client.crosshairTarget instanceof net.minecraft.util.hit.BlockHitResult bhr
                                    && bhr.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK
                                    && ((bhr.getBlockPos().equals(placePos.down()) && bhr.getSide() == net.minecraft.util.math.Direction.UP)
                                        || (bhr.getBlockPos().equals(placePos) && st.isReplaceable()))
                            );
                            if (aimedAtFloor) {
                                if (player.isOnGround()) {
                                    motor.requestJump();
                                }
                                if (player.getY() >= placePos.getY() + 1.01) {
                                    motor.placeBlockAgainst(placePos.down(), net.minecraft.util.math.Direction.UP, downPoint, scaffoldSlot);
                                }
                            } else if (ticksOnStep > 16 && centerDist > 0.06) {
                                motor.moveToward(center, false, false, true, false);
                            }
                        }
                    } else {
                        // BRIDGE: sneak past the block edge (0.72 past from-center; vanilla sneak catches at ~0.79)
                        // so the player's eye crosses the 0.50 edge and has a clear line-of-sight to the side face!
                        Vec3d edge = bridgeEdgeTarget(step.from(), step.to());
                        if (!motor.placeBlockAt(placePos, scaffoldSlot)) {
                            motor.moveToward(edge, false, false, true, false);
                            Vec3d sideAnchor = Vec3d.ofCenter(step.from().down()).lerp(Vec3d.ofCenter(placePos), 0.48);
                            motor.lookAtPoint(sideAnchor, Motor.LookMode.FINE);
                        }
                    }
                    return Status.RUNNING;
                }
            }
        }

        // 4. For STAIR_DOWN / DIG_WALK: verify observed floor beneath destination before stepping in!
        if (step.kind() == Pathfinder.MoveKind.STAIR_DOWN || step.kind() == Pathfinder.MoveKind.DIG_WALK) {
            BlockPos floorPos = step.to().down();
            BlockState floorState = world.getBlockState(floorPos);
            if (!Perception.isSolidSupport(floorState)) {
                // Hypothesis disproved (opened into a cave/void/lava)! Replan immediately!
                perception.recordObserved(floorPos, floorState, false);
                clear();
                return Status.INVALIDATED;
            }
        }

        // 4b. Immediate physical jumpability & live obstruction check (detects 2+ high walls & 1.5-block fences/walls in 1 tick!)
        if (step.kind() != Pathfinder.MoveKind.PILLAR) {
            BlockPos to = step.to();
            BlockPos floorBelowTo = to.down();
            BlockState floorState = world.getBlockState(floorBelowTo);
            double floorTopY = floorBelowTo.getY()
                + Math.max(1.0, floorState.getCollisionShape(world, floorBelowTo).getMax(net.minecraft.util.math.Direction.Axis.Y));
            // Physically impossible to jump onto a ledge > 1.25 blocks above grounded/swimming feet (e.g. 2-high ledge or 1.5-tall fence/wall!)
            if ((player.isOnGround() || player.isTouchingWater())
                    && isPhysicallyUnjumpableSurface(player.getY(), floorTopY)) {
                perception.recordObserved(to, world.getBlockState(to), false);
                perception.recordObserved(floorBelowTo, floorState, false);
                clear();
                return Status.INVALIDATED;
            }
            // All planned blocks in step.toBreak() are already broken, yet destination feet or head is STILL solid!
            BlockState toFeet = world.getBlockState(to);
            BlockState toHead = world.getBlockState(to.up());
            if ((!Perception.isPassable(toFeet) && toFeet.getFluidState().isEmpty())
                    || (!Perception.isPassable(toHead) && toHead.getFluidState().isEmpty())) {
                perception.recordObserved(to, toFeet, false);
                perception.recordObserved(to.up(), toHead, false);
                clear();
                return Status.INVALIDATED;
            }
        }

        // 5. Continuous human-like locomotion with multi-step lookahead!
        Vec3d steerTarget = computeLookaheadTarget(stepIndex);
        // If brushing low leaves overhead while stepping up onto raised terrain, clear the leaf block cleanly!
        if (step.kind() == Pathfinder.MoveKind.STEP_UP && player.horizontalCollision) {
            BlockPos headLeaf = step.to().up();
            BlockPos aboveSelf = player.getBlockPos().up(2);
            if (world.getBlockState(headLeaf).getBlock() instanceof net.minecraft.block.LeavesBlock) {
                motor.mineBlock(headLeaf, true, false);
                return Status.RUNNING;
            }
            if (world.getBlockState(aboveSelf).getBlock() instanceof net.minecraft.block.LeavesBlock) {
                motor.mineBlock(aboveSelf, true, false);
                return Status.RUNNING;
            }
        }
        // If a STEP_UP has been snagged against the ledge edge for > 18 ticks, briefly step back toward step.from
        // to get clean run-up alignment instead of rubbing endlessly against the corner!
        if (step.kind() == Pathfinder.MoveKind.STEP_UP && ticksOnStep >= 18 && ticksOnStep % 24 < 5
                && !player.isTouchingWater() && player.getY() < step.to().getY() - 0.15) {
            motor.moveToward(Vec3d.ofBottomCenter(step.from()), false, false, false, true);
            return Status.RUNNING;
        }
        boolean needJump = shouldJump(player, world, step);
        boolean nextIsBridge = plan != null && stepIndex + 1 < plan.steps().size()
            && plan.steps().get(stepIndex + 1).kind() == Pathfinder.MoveKind.BRIDGE;
        boolean nearLavaDrop = hasOpenLavaDropAdjacent(world, step.to())
            || hasOpenLavaDropAdjacent(world, player.getBlockPos());
        boolean canSprint = !nextIsBridge && !nearLavaDrop && canSprintSegment(player, stepIndex);
        boolean sneak = (step.kind() == Pathfinder.MoveKind.BRIDGE
                && !Perception.isSolidSupport(world.getBlockState(step.to().down(2))))
            || nextIsBridge
            || nearLavaDrop;
        if (nearLavaDrop) {
            // Never cut diagonally across a lava-ledge corner via multi-step lookahead!
            steerTarget = Vec3d.ofBottomCenter(step.to());
        }

        motor.moveToward(steerTarget, canSprint, needJump, sneak, true);
        return Status.RUNNING;
    }

    private void advanceArrivedSteps(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        List<Pathfinder.Step> steps = plan.steps();
        // Check if we're already at a slightly later step along a pure walking segment
        int lookMax = Math.min(steps.size() - 1, stepIndex + 2);
        for (int i = lookMax; i >= stepIndex; i--) {
            Pathfinder.Step s = steps.get(i);
            if (i > stepIndex && (!s.toBreak().isEmpty() || !s.toPlace().isEmpty())) continue;
            // Never mark a PILLAR/BRIDGE step complete in mid-air before its scaffold block is actually placed!
            if (i == stepIndex && !allPlacementsSolid(world, s)) continue;
            if (reached(player, s.to(), s.kind())) {
                if (s.kind() == Pathfinder.MoveKind.STAIR_DOWN) {
                    int dx = s.to().getX() - s.from().getX();
                    int dz = s.to().getZ() - s.from().getZ();
                    if (dx != 0 || dz != 0) {
                        lastStairDx = dx;
                        lastStairDz = dz;
                        lastStairTick = currentTick;
                    }
                } else if (s.kind() == Pathfinder.MoveKind.STEP_UP || s.kind() == Pathfinder.MoveKind.PILLAR) {
                    clearStairHint();
                }
                stepIndex = i + 1;
                ticksOnStep = 0;
                return;
            }
        }
    }

    /**
     * Pure helper: vertical jumping in place against a 2+ block high wall must NEVER count as progress.
     * Only horizontal displacement (>= 0.35m) or grounded elevation change (>= 0.75m) or active mining resets stuck ticks!
     */
    static boolean hasMadeRealRouteProgress(Vec3d lastPos, Vec3d curPos, boolean onGround, boolean isMining) {
        if (isMining || lastPos == null || curPos == null) return true;
        double dx = curPos.x - lastPos.x;
        double dz = curPos.z - lastPos.z;
        if (dx * dx + dz * dz > 0.12) return true;
        return onGround && Math.abs(curPos.y - lastPos.y) >= 0.75;
    }

    /** Vanilla Minecraft max jump height is ~1.25 blocks; any non-pillar surface > 1.30 blocks above feet (2-high ledge or 1.5-tall fence/wall) is unjumpable. */
    static boolean isPhysicallyUnjumpableSurface(double playerY, double destSurfaceTopY) {
        return (destSurfaceTopY - playerY) > 1.30;
    }

    static boolean isPhysicallyUnjumpableLedge(double playerY, int destBlockY) {
        return isPhysicallyUnjumpableSurface(playerY, destBlockY);
    }

    /** Pure helper: once crosshair raycast confirms UP face of floor below feet, accept any downward pitch >= 70 deg. */
    static boolean isPillarFloorAimed(float pitchDeg, boolean crosshairHitsFloorUp) {
        return crosshairHitsFloorUp && pitchDeg >= 70.0f;
    }

    /** Pure helper: only check jump headroom before leaving the ground, never mid-jump under a y+3 ceiling. */
    static boolean shouldCheckPillarHeadroom(boolean onGround, boolean hasJumpHeadroom) {
        return onGround && !hasJumpHeadroom;
    }

    static Vec3d bridgeEdgeTarget(BlockPos from, BlockPos to) {
        return Vec3d.ofBottomCenter(from).lerp(Vec3d.ofBottomCenter(to), 0.72);
    }

    private static boolean allPlacementsSolid(ClientWorld world, Pathfinder.Step s) {
        for (BlockPos p : s.toPlace()) {
            if (!Perception.isSolidSupport(world.getBlockState(p))) return false;
        }
        return true;
    }

    private static boolean reached(ClientPlayerEntity player, BlockPos dest, Pathfinder.MoveKind kind) {
        double dx = player.getX() - (dest.getX() + 0.5);
        double dz = player.getZ() - (dest.getZ() + 0.5);
        double dy = player.getY() - dest.getY();
        if (kind == Pathfinder.MoveKind.PILLAR) {
            return (dx * dx + dz * dz) <= 0.44 * 0.44 && dy >= -0.05 && dy <= 0.65;
        }
        double horizTol = (kind == Pathfinder.MoveKind.WALK || kind == Pathfinder.MoveKind.DIAGONAL) ? 0.58 : 0.44;
        return (dx * dx + dz * dz) <= horizTol * horizTol && Math.abs(dy) <= 0.65;
    }

    private Vec3d computeLookaheadTarget(int idx) {
        List<Pathfinder.Step> steps = plan.steps();
        Pathfinder.Step first = steps.get(idx);
        if (!first.toBreak().isEmpty() || !first.toPlace().isEmpty()
                || first.kind() == Pathfinder.MoveKind.PILLAR
                || first.kind() == Pathfinder.MoveKind.BRIDGE) {
            return Vec3d.ofBottomCenter(first.to());
        }
        // Look ahead up to 3 pure movement steps if they remain nearly collinear & same elevation!
        BlockPos best = first.to();
        int baseDx = first.to().getX() - first.from().getX();
        int baseDz = first.to().getZ() - first.from().getZ();
        for (int i = idx + 1; i < Math.min(steps.size(), idx + 4); i++) {
            Pathfinder.Step next = steps.get(i);
            if (flood != null && flood.blocks(next)) break;
            if (!next.toBreak().isEmpty() || !next.toPlace().isEmpty()) break;
            if (next.kind() != Pathfinder.MoveKind.WALK && next.kind() != Pathfinder.MoveKind.DIAGONAL) break;
            if (next.to().getY() != first.to().getY()) break;
            int ndx = next.to().getX() - next.from().getX();
            int ndz = next.to().getZ() - next.from().getZ();
            // Keep smooth curve: dot product >= 0 (no sharp reversal)
            if (baseDx * ndx + baseDz * ndz <= 0) break;
            best = next.to();
        }
        return Vec3d.ofBottomCenter(best);
    }

    private boolean shouldJump(ClientPlayerEntity player, ClientWorld world, Pathfinder.Step step) {
        if (player.isTouchingWater()) {
            return step.kind() == Pathfinder.MoveKind.STEP_UP
                || !player.isOnGround()
                || player.getY() < step.to().getY() + 0.25
                || player.horizontalCollision;
        }
        if (step.kind() == Pathfinder.MoveKind.STEP_UP) {
            if (!motor.hasJumpHeadroom(player)) return false;
            double dist = Math.hypot(player.getX() - (step.to().getX() + 0.5), player.getZ() - (step.to().getZ() + 0.5));
            boolean belowLedge = player.getY() < step.to().getY() - 0.08;
            // Jump crisply right as we reach the ledge edge (0.25..1.18m) or on contact — never prematurely!
            return belowLedge && ((dist < 1.18 && dist > 0.25) || player.horizontalCollision);
        }
        // Proactive seamless jump when the NEXT step is a STEP_UP and we're closing in smoothly
        if (plan != null && stepIndex + 1 < plan.steps().size()) {
            Pathfinder.Step next = plan.steps().get(stepIndex + 1);
            if (next.kind() == Pathfinder.MoveKind.STEP_UP && next.toBreak().isEmpty()
                    && (flood == null || !flood.blocks(next))) {
                double nextDist = Math.hypot(player.getX() - (next.to().getX() + 0.5), player.getZ() - (next.to().getZ() + 0.5));
                if (player.getY() < next.to().getY() - 0.08 && nextDist < 1.10 && player.isOnGround()
                        && motor.hasJumpHeadroom(player)) {
                    return true;
                }
            }
        }
        if (player.horizontalCollision && player.isOnGround() && step.toBreak().isEmpty()) {
            // Only jump on collision if there's genuine bounding-box headroom above us!
            return motor.hasJumpHeadroom(player);
        }
        return false;
    }

    private boolean canSprintSegment(ClientPlayerEntity player, int idx) {
        if (player.getHungerManager().getFoodLevel() <= 6 || player.isTouchingWater()) return false;
        Pathfinder.Step step = plan.steps().get(idx);
        if (step.kind() == Pathfinder.MoveKind.BRIDGE || step.kind() == Pathfinder.MoveKind.PILLAR
                || step.kind() == Pathfinder.MoveKind.STAIR_DOWN || step.kind() == Pathfinder.MoveKind.DIG_DOWN) {
            return false;
        }
        if (idx + 1 < plan.steps().size()) {
            Pathfinder.Step next = plan.steps().get(idx + 1);
            if (flood != null && flood.blocks(next)) return false;
            Pathfinder.MoveKind nextKind = next.kind();
            if (nextKind == Pathfinder.MoveKind.BRIDGE || nextKind == Pathfinder.MoveKind.PILLAR
                    || nextKind == Pathfinder.MoveKind.DROP) {
                return false;
            }
        }
        // Sprint smoothly on open flat/diagonal/step-up paths!
        return step.toBreak().isEmpty() && step.toPlace().isEmpty();
    }

    /** True when an open drop directly into lava sits on any cardinal edge next to `pos`. */
    private static boolean hasOpenLavaDropAdjacent(ClientWorld world, BlockPos pos) {
        for (var dir : net.minecraft.util.math.Direction.Type.HORIZONTAL) {
            BlockPos adj = pos.offset(dir);
            if (!Perception.isPassable(world.getBlockState(adj))) continue;
            if (Perception.isSolidSupport(world.getBlockState(adj.down()))) continue;
            for (int drop = 1; drop <= 8; drop++) {
                BlockState below = world.getBlockState(adj.down(drop));
                if (below.getFluidState().isIn(net.minecraft.registry.tag.FluidTags.LAVA)
                        || below.isOf(net.minecraft.block.Blocks.FIRE)) {
                    return true;
                }
                if (Perception.isSolidSupport(below)) break;
            }
        }
        return false;
    }

    private boolean validateStepSafety(ClientWorld world, Pathfinder.Step step) {
        BlockPos to = step.to();
        BlockState dstFeet = world.getBlockState(to);
        BlockState dstHead = world.getBlockState(to.up());
        BlockState dstBelow = world.getBlockState(to.down());
        if (Perception.isHazardBlock(dstFeet) || Perception.isHazardBlock(dstHead) || Perception.isHazardBlock(dstBelow)) {
            return false;
        }
        // Check if a walking step suddenly became obstructed by a new block (e.g., falling gravel!)
        if (step.toBreak().isEmpty() && !Perception.isPassable(dstFeet)) {
            return false;
        }
        if (step.toBreak().isEmpty() && !Perception.isPassable(dstHead)) {
            return false;
        }
        return true;
    }
}
