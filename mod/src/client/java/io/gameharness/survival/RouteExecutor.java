package io.gameharness.survival;

import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.FallingBlock;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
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
    private Predicate<BlockState> equipPick = face -> false;

    private Pathfinder.Plan plan;
    private List<PolarBearSafety.Family> plannedFamilies = List.of();
    private int stepIndex;
    private int ticksOnStep, turnAllowance;
    private final RouteMemory memory = new RouteMemory();
    private BlockPos pendingCut;
    private int pendingTick = -1;
    private float bestCutProgress;
    final PassageLighting lighting = new PassageLighting();
    private int lastStairDx;
    private int lastStairDz;
    private int lastStairTick = -1000;
    private int blocksBrokenCount;
    private Motor.PlacementHit bridgeHit;
    private Pathfinder.Step openedDoor;

    RouteExecutor(MinecraftClient client, Motor motor, Perception perception) {
        this.client = client;
        this.motor = motor;
        this.perception = perception;
    }

    void setFloodResponse(FloodResponse flood) {
        this.flood = flood;
    }

    void setPickStaging(Predicate<BlockState> stage) {
        equipPick = stage;
    }

    // Test the witnessed material before opening inventory. Pricing a
    // second stone after the first cut must allow a carried replacement.
    enum CutTool { READY, STAGING, REFUSE }

    static CutTool routeTool(BlockState block, boolean observedTravel, boolean equipped,
                             boolean breaking, Predicate<BlockState> stage) {
        if (observedTravel && !Pathfinder.travelObstacle(block, true)) return CutTool.REFUSE;
        if (!breaking && WaypointTools.rock(block) && stage.test(block)) return CutTool.STAGING;
        if (observedTravel && !Pathfinder.travelObstacle(block, equipped)) return CutTool.REFUSE;
        return CutTool.READY;
    }

    RouteMemory memory() { return memory; }

    private void updateCutProgress() {
        if (pendingCut == null) return;
        if (motor.lastBrokenTick() == pendingTick + 1 && pendingCut.equals(motor.lastBrokenBlock())) {
            blocksBrokenCount++;
            pendingCut = null;
            bestCutProgress = 0;
            memory.worked();
        }
    }

    int blocksBrokenCount() {
        updateCutProgress();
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
        updateCutProgress();
        lighting.release();
        pendingCut = null;
        bestCutProgress = 0;
        this.plan = newPlan;
        plannedFamilies = perception == null ? List.of() : perception.bears.families();
        bridgeHit = null;
        openedDoor = null;
        this.stepIndex = 0;
        ticksOnStep = turnAllowance = 0;
    }

    // Give the planner one chance to skirt newly witnessed danger. The
    // replacement may still need the same tread in a one-way passage.
    boolean newlyExposed(Pathfinder.Step step) {
        var now = perception.bears.families();
        if (now.isEmpty()) return false;
        double cost = PolarBearSafety.cost(now, step.to());
        return cost > PolarBearSafety.cost(now, step.from())
            && cost > PolarBearSafety.cost(plannedFamilies, step.to()) + 3;
    }

    void clear() {
        lighting.release();
        pendingCut = null;
        bridgeHit = null;
        bestCutProgress = 0;
        this.plan = null;
        openedDoor = null;
        this.stepIndex = 0;
        ticksOnStep = turnAllowance = 0;
    }

    boolean hasPlan() {
        return plan != null && !plan.isEmpty() && stepIndex < plan.steps().size();
    }

    /** True while actively executing a PILLAR step so mid-jump skyLight shifts never abort block placement at apex! */
    boolean isMidPillar() {
        return hasPlan() && plan.steps().get(stepIndex).kind() == Pathfinder.MoveKind.PILLAR;
    }

    boolean isMidBridge() {
        return hasPlan() && plan.steps().get(stepIndex).kind() == Pathfinder.MoveKind.BRIDGE;
    }

    Pathfinder.Plan currentPlan() { return plan; }

    // A few level strides to a block are part of the same hand action.
    // Looking up to the horizon here only forces a second, opposite turn.
    Vec3d approachView(Pathfinder.Goal goal, Vec3d eye) {
        return approachView(plan, stepIndex, goal.workTarget(), eye);
    }

    static Vec3d approachView(Pathfinder.Plan plan, int index, BlockPos block, Vec3d eye) {
        if (block == null || plan == null || !plan.complete() || index >= plan.steps().size()
                || plan.steps().size() - index > 5) return null;
        var point = Vec3d.ofCenter(block);
        var to = point.subtract(eye);
        if (to.lengthSquared() > 36 || to.horizontalLengthSquared() < .75 * .75) return null;
        for (int i = index; i < plan.steps().size(); i++) {
            var step = plan.steps().get(i);
            if (!flat(step) || !step.toBreak().isEmpty() || !step.toPlace().isEmpty()) return null;
            var stride = step.to().subtract(step.from());
            if (stride.getX() * to.x + stride.getZ() * to.z < 0) return null;
        }
        return point;
    }

    int remainingPlacements() {
        int blocks = 0;
        if (hasPlan()) {
            for (int i = stepIndex; i < plan.steps().size(); i++) blocks += plan.steps().get(i).toPlace().size();
        }
        return blocks;
    }

    boolean cuttingFrom(BlockPos feet) {
        if (!hasPlan()) return false;
        var step = plan.steps().get(stepIndex);
        if (!step.from().equals(feet)) return false;
        for (var cut : step.toBreak()) {
            var state = perception.getObserved(cut);
            if (state == null || Perception.isPassable(state)) continue;
            return state.getFluidState().isEmpty() && !Perception.isHazardBlock(state)
                && !Perception.isUnbreakable(state) && !Pathfinder.protectedBlock(state);
        }
        return false;
    }

    /** A face can flash into reach as the center crosses a lip, before
     * vanilla releases the trailing foot. Preserve the intended landing. */
    boolean overLanding(BlockPos feet) {
        if (!hasPlan()) return false;
        var step = plan.steps().get(stepIndex);
        var to = step.to();
        return (step.kind() == Pathfinder.MoveKind.DROP || step.kind() == Pathfinder.MoveKind.STAIR_DOWN)
            && feet.getY() > to.getY()
            && feet.getX() == to.getX() && feet.getZ() == to.getZ();
    }

    private boolean safeToLight(ClientPlayerEntity player) {
        return player.isOnGround() && !player.isTouchingWater() && !player.isOnFire() && !player.isInLava()
            && !player.isUsingItem() && !player.hasVehicle() && !motor.isMining() && client.currentScreen == null
            && player.hurtTime == 0 && !FoodRecovery.critical(player.getHealth(), player.getHungerManager().getFoodLevel())
            && !perception.isCombatFlowActive() && !perception.hasIncomingArrow() && perception.visibleHostiles().isEmpty()
            && (flood == null || !flood.near(player.getBlockPos()));
    }

    boolean lightPassage(int tick, Pathfinder.Step step) {
        var player = client.player;
        var world = client.world;
        if (player == null || world == null) return false;
        BlockPos feet = player.getBlockPos();
        if (!lighting.canPlace(tick, feet) || !safeToLight(player)
                || !PassageLighting.dark(world.getLightLevel(LightType.SKY, feet), world.getLightLevel(LightType.BLOCK, feet))
                || !world.getBlockState(feet).isAir()) return false;
        int slot = motor.findHotbarItem(Items.TORCH);
        if (slot < 0) return false;
        var next = step != null && stepIndex + 1 < plan.steps().size() ? plan.steps().get(stepIndex + 1) : null;
        var mount = PassageLighting.mount(feet, player.getEyePos(), player.getYaw(), step, next, perception::getObserved);
        if (mount == null || !world.getBlockState(mount.cell()).isAir()
                || !world.getBlockState(mount.support()).equals(perception.getObserved(mount.support()))) return false;
        Vec3d aim;
        if (mount.face() == Direction.UP) {
            var hit = motor.findPlacementHit(mount.cell(), true);
            if (hit == null || hit.face() != Direction.UP) return false;
            aim = hit.point();
        } else {
            aim = motor.findAimPoint(mount.support());
            if (aim == null) return false;
        }
        boolean placed = motor.placeBlockAgainst(mount.support(), mount.face(), aim, slot);
        lighting.attempt(mount, tick, placed, blocksBrokenCount);
        return true;
    }

    private boolean collectLight(ClientPlayerEntity player, ClientWorld world, Pathfinder.Step step, int tick) {
        if (!safeToLight(player)) {
            lighting.release();
            return false;
        }
        var feet = player.getBlockPos();
        var action = lighting.pickup(step, feet, world.getBlockState(feet),
            PassageLighting.carried(player.getInventory()), tick, blocksBrokenCount);
        if (action == PassageLighting.Pickup.BREAK) {
            if (!InventoryTriage.canAccept(player.getInventory(), Items.TORCH.getDefaultStack(), false)
                    || motor.findAimPoint(feet) == null) {
                lighting.release();
                return false;
            }
            motor.minePassage(feet, () -> lighting.owns(step, feet, world.getBlockState(feet)));
            return true;
        }
        if (action != PassageLighting.Pickup.WAIT) return false;
        motor.previewWork(pillarTarget(player, feet));
        return true;
    }

    /** A ceiling supporting loose material can bury a player on the next
     * physics tick. Check the same local neighbor before pressing and at use. */
    static boolean fallingRisk(float health, BlockPos feet, BlockPos cut, BlockState above) {
        return health <= 6 && cut.getY() >= feet.getY() && above.getBlock() instanceof FallingBlock;
    }

    Status tick(int currentTick, boolean allowTorches) {
        return tick(currentTick, allowTorches, null);
    }

    Status tick(int currentTick, boolean allowTorches, WaypointTools tools) {
        return tick(currentTick, allowTorches, tools, null);
    }

    Status tick(int currentTick, boolean allowTorches, WaypointTools tools, Vec3d workView) {
        var player = client.player;
        var world = client.world;
        if (player == null || world == null || plan == null || stepIndex >= plan.steps().size()) {
            return Status.COMPLETE;
        }

        updateCutProgress();
        float progress = motor.breakingProgress(pendingCut);
        boolean cutting = progress > bestCutProgress;
        if (cutting) bestCutProgress = progress;

        // Advance stepIndex if we already arrived at step.to (or skipped ahead naturally while sprinting!)
        advanceArrivedSteps(player, world, currentTick);
        if (stepIndex >= plan.steps().size()) {
            return Status.COMPLETE;
        }

        Pathfinder.Step step = plan.steps().get(stepIndex);
        boolean exposed = step.kind() == Pathfinder.MoveKind.DROP
            && PortalWorksite.exposedDrop(perception, step.from(), step.to());
        boolean align = liningUp(step, exposed || step.kind() == Pathfinder.MoveKind.DROP
            && nearLavaEdge(player.getBlockPos()), player.isOnGround(), player.isTouchingWater(), player.getY());
        if (align) motor.requestSneak();
        // A bridge lean is deliberately stationary while the camera turns onto
        // the support face. Its bounded placement timeout owns this step.
        if (!cutting && step.kind() != Pathfinder.MoveKind.BRIDGE
                && memory.stalled(player.getPos(), player.isOnGround(), currentTick,
                    align ? step : null, player.getYaw())) {
            return failedApproach(step, currentTick);
        }
        if (!cutting && player.isOnGround() && !player.isTouchingWater()
                && step.toPlace().isEmpty() && newlyExposed(step)) {
            clear();
            return Status.INVALIDATED;
        }
        if (flood != null && flood.blocks(step)) {
            clear();
            return Status.INVALIDATED;
        }
        int stepTimeout = (!step.toPlace().isEmpty() && step.toBreak().isEmpty()) ? 55
            : (step.toBreak().isEmpty() ? (player.isTouchingWater() ? 75 : 42)
                : (TaskRunner.hasAnyPickaxe(player) ? 180 : (240 * step.toBreak().size() + 120)));
        if (stepTimedOut(step, stepTimeout)) {
            return failedApproach(step, currentTick);
        }

        if (Doorway.enters(step)) return crossDoor(player, world, step, currentTick);

        // 1. Validate live safety of the upcoming step (catches disproved underground hypotheses immediately!)
        if (!validateStepSafety(world, step)) {
            BlockPos to = step.to();
            perception.recordObserved(to, world.getBlockState(to), false);
            perception.recordObserved(to.up(), world.getBlockState(to.up()), false);
            perception.recordObserved(to.down(), world.getBlockState(to.down()), false);
            return failedApproach(step, currentTick);
        }
        if (step.kind() == Pathfinder.MoveKind.RUN_JUMP) {
            if ((ticksOnStep == 1 && !player.isOnGround())
                    || (player.isOnGround() && !DryJump.safe(world::getBlockState, step.from(), step.to()))
                    || !DryJump.steer(player, motor, step)) return failedApproach(step, currentTick);
            return Status.RUNNING;
        }

        if (allowTorches && step.toBreak().isEmpty() && step.toPlace().isEmpty()
                && lightPassage(currentTick, step)) return Status.RUNNING;

        // 2. Break any obstructing blocks in step.toBreak (in order!)
        for (BlockPos bp : step.toBreak()) {
            BlockState st = world.getBlockState(bp);
            if (!Perception.isPassable(st) && st.getFluidState().isEmpty()) {
                // Safety recheck: never break into newly visible lava or water (allow side escape if already in water!)
                BlockState above = world.getBlockState(bp.up());
                boolean waterUnsafe = !above.getFluidState().isEmpty() || (!player.isTouchingWater()
                    && perception.isNearKnownFluidAboveOrSide(bp.getX(), bp.getY(), bp.getZ()));
                if (Perception.isHazardBlock(st) || Perception.isUnbreakable(st)
                        || Pathfinder.risksMelt(st, player.isTouchingWater())
                        || fallingRisk(player.getHealth(), player.getBlockPos(), bp, above)
                        || Pathfinder.protectedBlock(st) || Pathfinder.protectedBlock(above)
                        || (step.kind() != Pathfinder.MoveKind.DIG_DOWN && supportsPlayer(player.getBoundingBox(), bp))
                        || (plan.observedTravel() && (above.getBlock() instanceof FallingBlock
                            || !st.equals(perception.getObserved(bp))))
                        || perception.isNearKnownLava(bp.getX(), bp.getY(), bp.getZ()) || waterUnsafe) {
                    perception.recordObserved(bp, st, false);
                    perception.recordObserved(bp.up(), above, false);
                    return failedApproach(step, currentTick);
                }
                // A step can outlive the tool that made its original price valid.
                var tool = routeTool(st, plan.observedTravel(), Pathfinder.hasSuitableHotbarTool(player, st),
                    progress > 0, equipPick);
                if (tool == CutTool.STAGING) return Status.RUNNING;
                if (tool == CutTool.REFUSE) return failedApproach(step, currentTick);
                if (tools != null && !tools.permits(st, player.getInventory())) return Status.RUNNING;
                if (HeldMining.needsHarvest(st) && !Pathfinder.hasSuitableHotbarTool(player, st)) {
                    perception.recordObserved(bp, st, false);
                    perception.recordObserved(bp.up(), above, false);
                    return failedApproach(step, currentTick);
                }
                // Light a real, permitted cut. A cleared step must never
                // put the recovered torch back ahead of the same jump.
                if (allowTorches && lightPassage(currentTick, step)) return Status.RUNNING;
                // If out of reach, nudge closer to step.from
                if (player.getEyePos().squaredDistanceTo(Vec3d.ofCenter(bp)) > Motor.REACH_SQ) {
                    motor.moveToward(Vec3d.ofBottomCenter(step.from()), false, false, false, false);
                }
                if (!bp.equals(pendingCut)) bestCutProgress = 0;
                pendingCut = bp;
                pendingTick = currentTick;
                // A route authorizes only its ordered cuts, not an arbitrary occluder under the cursor.
                var owner = plan;
                int index = stepIndex;
                motor.mineRouteBlock(bp, step, () -> plan == owner && stepIndex == index
                    && bp.equals(pendingCut) && validateStepSafety(world, step)
                    && !Pathfinder.risksMelt(world.getBlockState(bp), player.isTouchingWater())
                    && !fallingRisk(player.getHealth(), player.getBlockPos(), bp, world.getBlockState(bp.up())));
                return Status.RUNNING;
            }
        }

        if (allowTorches && lighting.clearing(step) && collectLight(player, world, step, currentTick)) return Status.RUNNING;

        // Keep working at pick reach instead of walking up to every face.
        // The current step is still owed. Never step into the next column
        // until its own live clearance, support and hazard checks run.
        if (!plan.observedTravel() && tools == null && player.isOnGround() && !player.isTouchingWater()
                && !perception.isCombatFlowActive() && stepIndex + 1 < plan.steps().size()
                && step.kind() == Pathfinder.MoveKind.DIG_WALK && step.from().equals(player.getBlockPos())
                && !nearLavaEdge(step.to())) {
            var next = plan.steps().get(stepIndex + 1);
            var face = nextTunnelCut(step, next, perception);
            if (face != null && (flood == null || !flood.blocks(next))
                    && world.getBlockState(face) == perception.getObserved(face)
                    && Pathfinder.hasSuitableHotbarTool(player, world.getBlockState(face))
                    && motor.findAimPoint(face) != null) {
                if (!face.equals(pendingCut)) bestCutProgress = 0;
                pendingCut = face;
                pendingTick = currentTick;
                var owner = plan;
                int index = stepIndex;
                motor.mineRouteBlock(face, next, () -> plan == owner && stepIndex == index
                    && face.equals(pendingCut) && validateStepSafety(world, step)
                    && face.equals(nextTunnelCut(step, next, perception)));
                return Status.RUNNING;
            }
        }

        // The last hotbar block may already have been consumed by a successful placement.
        if (!step.toPlace().isEmpty()) {
            for (BlockPos placePos : step.toPlace()) {
                BlockState st = world.getBlockState(placePos);
                if (Perception.isSolidSupport(st)) {
                    if (step.kind() == Pathfinder.MoveKind.PILLAR && player.getY() < placePos.getY() + .55) {
                        if (!(st.getBlock() instanceof FallingBlock)) return failedApproach(step, currentTick);
                        motor.mineBlock(placePos, false);
                        return Status.RUNNING;
                    }
                    continue;
                }
                int scaffoldSlot = motor.findHotbarRouteScaffold();
                if (scaffoldSlot < 0) {
                    clear();
                    return Status.STUCK;
                }
                if (step.kind() == Pathfinder.MoveKind.PLACE_STEP) {
                    if (!Pathfinder.dry(st) || !st.isReplaceable()
                            || !Perception.isSolidSupport(world.getBlockState(placePos.down()))) {
                        return failedApproach(step, currentTick);
                    }
                    Vec3d center = Vec3d.ofBottomCenter(step.from());
                    if (Math.hypot(player.getX() - center.x, player.getZ() - center.z) > .18) {
                        motor.moveToward(center, false, false, true, false);
                        motor.previewWork(Vec3d.ofBottomCenter(placePos));
                    } else {
                        motor.placeBlockAt(placePos, scaffoldSlot);
                    }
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
                            if (!overheadBlocked) motor.previewWork(pillarTarget(player, placePos));
                        } else if (overheadBlocked) {
                            // Never hang silently on the ground when a cobweb or solid ceiling sits at placePos.up(2)
                            // (only check while on ground — in mid-air near y+1.16, a ceiling at placePos.up(3)
                            // would falsely trip offset(0, 0.30, 0) and abort right before placing the block!):
                            if (!plan.observedTravel() && !Perception.isPassable(overSt) && overSt.getFluidState().isEmpty()
                                    && !Perception.isUnbreakable(overSt) && !Perception.isHazardBlock(overSt)
                                    && (flood == null || !flood.protects(overhead))
                                    && !perception.isNearKnownLava(overhead.getX(), overhead.getY(), overhead.getZ())) {
                                BlockState above = world.getBlockState(overhead.up());
                                if (fallingRisk(player.getHealth(), player.getBlockPos(), overhead, above)) {
                                    perception.recordObserved(overhead.up(), above, false);
                                    return failedApproach(step, currentTick);
                                }
                                if (progress == 0 && WaypointTools.rock(overSt) && equipPick.test(overSt)) return Status.RUNNING;
                                if (tools != null && !tools.permits(overSt, player.getInventory())) return Status.RUNNING;
                                var owner = plan;
                                int index = stepIndex;
                                motor.mineRouteBlock(overhead, step, () -> plan == owner && stepIndex == index
                                    && !fallingRisk(player.getHealth(), player.getBlockPos(), overhead, world.getBlockState(overhead.up())));
                            } else if (centerDist > 0.06) {
                                motor.moveToward(center, false, false, true, false);
                            } else {
                                clear();
                                return Status.STUCK;
                            }
                        } else {
                            Vec3d floor = pillarTarget(player, placePos);
                            motor.lookAtPoint(floor, Motor.LookMode.FINE);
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
                                    motor.placeBlockAgainst(placePos.down(), Direction.UP, floor, scaffoldSlot);
                                }
                            } else if (ticksOnStep > 16 && centerDist > 0.06) {
                                motor.moveToward(center, false, false, true, false);
                            }
                        }
                    } else {
                        // Keep the selected visible face until the real crosshair reaches
                        // it. A false interaction result also means "still aiming"; it
                        // isn't permission to overwrite that aim with a different face.
                        motor.requestSneak();
                        Motor.PlacementHit hit = motor.findPlacementHit(placePos);
                        if (hit != null) {
                            if (motor.placeBlockAgainst(hit.support(), hit.face(), hit.point(), scaffoldSlot)) {
                                bridgeHit = hit;
                            }
                        } else {
                            motor.moveToward(bridgeEdgeTarget(step.from(), step.to()), false, false, true, false);
                            motor.previewWork(bridgePreview(step, player.getEyePos(), null));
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
                return failedApproach(step, currentTick);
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
                return failedApproach(step, currentTick);
            }
            // All planned blocks in step.toBreak() are already broken, yet destination feet or head is STILL solid!
            BlockState toFeet = world.getBlockState(to);
            BlockState toHead = world.getBlockState(to.up());
            if ((!Perception.isPassable(toFeet) && toFeet.getFluidState().isEmpty())
                    || (!Perception.isPassable(toHead) && toHead.getFluidState().isEmpty())) {
                perception.recordObserved(to, toFeet, false);
                perception.recordObserved(to.up(), toHead, false);
                return failedApproach(step, currentTick);
            }
        }

        // A drop can own the next turn. Letting both the preview and the
        // alignment write a camera goal restarts the same stroke every tick.
        boolean nearLavaDrop = exposed || nearLavaEdge(step.to()) || nearLavaEdge(player.getBlockPos());
        boolean cliff = Pathfinder.besideCliff(perception, step.to())
            || Pathfinder.besideCliff(perception, player.getBlockPos());
        if (!align && !cliff && !nearLavaDrop && workView != null) motor.keepWorkInView(workView);
        boolean steerLook = !align && !lookAhead(player, step, nearLavaDrop || cliff);

        // A broad landing can carry the stride through a rise. A lone
        // stair or an exposed lip still needs the ordinary landing brake.
        boolean through = !nearLavaDrop && !cliff && step.kind() == Pathfinder.MoveKind.STEP_UP
            && riseLane(plan.steps(), stepIndex, player.getPos(), player.getYaw(), perception::getObserved, flood);
        boolean smoothSlope = !nearLavaDrop && !cliff && !align && !player.isTouchingWater()
            && slopeFlow(plan.steps(), stepIndex, perception, flood);
        Vec3d slopeTarget = smoothSlope ? slopeLookahead(plan.steps(), stepIndex, perception, flood) : null;
        // Stay with the landing until contact. Continuing to press forward until the
        // center is underfoot carries a jumping player off a one-block-wide tread.
        if (!player.isOnGround() && !player.isTouchingWater()
                && (isAscent(step) || step.kind() == Pathfinder.MoveKind.DROP
                    || step.kind() == Pathfinder.MoveKind.STAIR_DOWN)) {
            if (through) motor.followRoute(Vec3d.ofBottomCenter(plan.steps().get(stepIndex + 3).to()),
                player.isSprinting(), false, false, false);
            else if (smoothSlope && slopeTarget != null) {
                if (step.kind() == Pathfinder.MoveKind.DROP) motor.followSlope(slopeTarget, step.to(), false, false);
                else motor.followRoute(slopeTarget, false, false, false, false);
            } else motor.moveToward(flightTarget(step, player.getVelocity()), false, false, false, false);
            return Status.RUNNING;
        }

        // If a STEP_UP has been snagged against the ledge edge for > 18 ticks, briefly step back toward step.from
        // to get clean run-up alignment instead of rubbing endlessly against the corner!
        if (isAscent(step) && ticksOnStep >= 18 && ticksOnStep % 24 < 5
                && !player.isTouchingWater() && player.getY() < step.to().getY() - 0.15) {
            motor.moveToward(Vec3d.ofBottomCenter(step.from()), false, false, false, false);
            return Status.RUNNING;
        }
        Vec3d steerTarget = slopeTarget != null ? slopeTarget
            : computeLookaheadTarget(plan.steps(), stepIndex, player.isTouchingWater(), flood);
        boolean needJump = shouldJump(player, step);
        boolean nextIsBridge = plan != null && stepIndex + 1 < plan.steps().size()
            && plan.steps().get(stepIndex + 1).kind() == Pathfinder.MoveKind.BRIDGE;
        boolean canSprint = !nextIsBridge && !nearLavaDrop && !cliff && canSprintSegment(player, stepIndex);
        if (isAscent(step)) canSprint &= through;
        boolean sneak = step.kind() == Pathfinder.MoveKind.BRIDGE
            || nextIsBridge
            || nearLavaDrop || cliff && !isAscent(step) && step.kind() != Pathfinder.MoveKind.SWIM;
        if (nearLavaDrop || cliff) {
            // Never cut diagonally across a lava-ledge corner via multi-step lookahead!
            steerTarget = Vec3d.ofBottomCenter(step.to());
        }

        if (align) {
            // Keep the guard and its residual-motion checks. Only the
            // witnessed, aligned forward stride may leave the rim.
            motor.lookAtAngles(landingYaw(step), 22, Motor.LookMode.NORMAL);
            var input = landingInput(step, player.getPos(), player.getBoundingBox(), player.getVelocity(),
                player.getYaw(), perception::getObserved, world::getBlockState);
            if (input == LandingInput.CENTER) {
                motor.moveToward(Vec3d.ofBottomCenter(step.from()), false, false, true, false);
            } else if (input == LandingInput.ADVANCE) {
                motor.releaseForStep();
                motor.moveToward(landingStride(step, player.getPos()), false, false, false, false);
            }
            return Status.RUNNING;
        }

        Vec3d clearance = player.isOnGround() && !player.isTouchingWater()
            ? cornerClearance(step, player.getPos(), player.getVelocity(), perception::getObserved) : null;
        if (clearance != null) {
            motor.moveToward(clearance, false, false, sneak, false);
        } else if (!nearLavaDrop && !player.isTouchingWater()
                && (step.kind() == Pathfinder.MoveKind.DROP || step.kind() == Pathfinder.MoveKind.STAIR_DOWN)) {
            if (smoothSlope && slopeTarget != null) motor.followSlope(slopeTarget, step.to(), false, steerLook);
            else motor.moveToLanding(step.to(), false);
        } else {
            motor.followRoute(steerTarget, canSprint, needJump, sneak && !player.isTouchingWater(), steerLook);
        }
        return Status.RUNNING;
    }

    private Status crossDoor(ClientPlayerEntity player, ClientWorld world, Pathfinder.Step step, int tick) {
        var live = LavaBreach.sight(client, perception);
        var panel = live.apply(step.to());
        var action = Doorway.check(step.from(), step.to(), live, step.kind() == Pathfinder.MoveKind.OPEN_DOOR);
        if (action == Doorway.Action.BLOCKED || player.isTouchingWater()
                || !Doorway.safe(step, live, world.getDimension().ultrawarm())
                || !Perception.isSolidSupport(live.apply(step.from().down()))) return failedApproach(step, tick);
        if (!player.isOnGround()) return Status.RUNNING;
        if (action == Doorway.Action.OPEN) {
            if (openedDoor != step && step.from().equals(perception.walkingFeet(player))
                    && !player.isSneaking() && !player.isUsingItem() && panel == perception.getObserved(step.to())
                    && motor.interactBlock(step.to().up())) openedDoor = step;
            return Status.RUNNING;
        }
        motor.lookAlongEdge(landingYaw(step), 6);
        var target = Doorway.steer(step, panel, player.getPos(), player.getVelocity());
        motor.moveToward(target, false, false, Pathfinder.besideCliff(perception, step.from())
            || Pathfinder.besideCliff(perception, step.to()), false);
        return Status.RUNNING;
    }

    private Vec3d pillarTarget(ClientPlayerEntity player, BlockPos place) {
        return motor.routeAim.pillar(player.getEyePos(), place.down(), player.getYaw());
    }

    private boolean lookAhead(ClientPlayerEntity player, Pathfinder.Step step, boolean exposed) {
        List<Pathfinder.Step> steps = plan.steps();
        Vec3d point = workPreview(steps, stepIndex, player.getEyePos(), player.getYaw(), bridgeHit, motor.routeAim);
        if (point != null) {
            motor.previewWork(point);
            return true;
        }
        int idx = stepIndex;
        if (!passage(step)) {
            if (step.kind() != Pathfinder.MoveKind.BRIDGE && step.kind() != Pathfinder.MoveKind.PILLAR) return false;
            if (++idx == steps.size() || !passage(steps.get(idx))) return true;
        }
        var first = steps.get(idx);
        if (exposed || idx != stepIndex || step.from().getY() - step.to().getY() > 1) {
            // Read the immediate footing. A guarded landing has its own
            // alignment above and a construction preview has first refusal.
            float pitch = Math.max(12, travelPitch(steps, idx));
            motor.lookAlongEdge(travelYaw(first, player.getPos()), pitch);
        } else {
            double distance = idx + 1 < steps.size() ? Double.POSITIVE_INFINITY
                : Math.sqrt(player.getPos().subtract(Vec3d.ofBottomCenter(first.to())).horizontalLengthSquared());
            motor.lookAlongTravel(travelYaw(steps, idx, player.getPos()), travelPitch(steps, idx), distance);
        }
        return true;
    }

    static BlockPos nextTunnelCut(Pathfinder.Step step, Pathfinder.Step next, Perception sight) {
        var tread = step.to();
        if (step.kind() != Pathfinder.MoveKind.DIG_WALK || next.kind() != Pathfinder.MoveKind.DIG_WALK
                || !tread.equals(next.from()) || !next.to().subtract(tread).equals(tread.subtract(step.from()))
                || !step.toPlace().isEmpty() || !next.toPlace().isEmpty()
                || !LavaSurvey.tread(sight, tread) || !LavaSearch.safeColumn(sight, tread)) return null;
        var floor = sight.getObserved(next.to().down());
        if (floor != null && !Perception.isSolidSupport(floor)) return null;
        for (var cut : next.toBreak()) {
            var state = sight.getObserved(cut);
            if (state == null) return null;
            if (state.isAir()) continue;
            var above = sight.getObserved(cut.up());
            if (!(state.isOf(Blocks.NETHERRACK) || state.isOf(Blocks.BASALT) || state.isOf(Blocks.BLACKSTONE))
                    || above != null && (above.getBlock() instanceof FallingBlock || Pathfinder.protectedBlock(above))
                    || sight.isNearKnownFluidAboveOrSide(cut.getX(), cut.getY(), cut.getZ())
                    || sight.isNearKnownLava(cut.getX(), cut.getY(), cut.getZ())) return null;
            return cut;
        }
        return null;
    }

    static Vec3d workPreview(List<Pathfinder.Step> steps, int idx, Vec3d eye, float yaw,
                             Motor.PlacementHit last, Motor.RouteAim aim) {
        if (idx + 1 >= steps.size()) return null;
        Pathfinder.Step step = steps.get(idx), next = steps.get(idx + 1);
        if (step.kind() == Pathfinder.MoveKind.SWIM || next.toBreak().isEmpty() && next.toPlace().isEmpty()) return null;
        int dx = step.to().getX() - step.from().getX(), dz = step.to().getZ() - step.from().getZ();
        int nx = next.to().getX() - next.from().getX(), nz = next.to().getZ() - next.from().getZ();
        if (dx * nx + dz * nz < 0) return null;
        if (!next.toBreak().isEmpty()) {
            BlockPos cut = next.toBreak().getFirst();
            Vec3d point = aim.cut(eye, cut, next, yaw);
            return point != null ? point : Vec3d.ofCenter(cut);
        }
        BlockPos place = next.toPlace().getFirst();
        return switch (next.kind()) {
            case BRIDGE -> step.kind() == Pathfinder.MoveKind.BRIDGE
                ? bridgePreview(next, eye, last) : Vec3d.ofCenter(place);
            case PILLAR -> aim.pillar(eye, place.down(), yaw);
            default -> Vec3d.ofBottomCenter(place);
        };
    }

    static Vec3d bridgePreview(Pathfinder.Step step, Vec3d eye, Motor.PlacementHit last) {
        int dx = step.to().getX() - step.from().getX(), dz = step.to().getZ() - step.from().getZ();
        if (last != null && last.support().offset(last.face()).equals(step.from().down())
                && last.face().getOffsetX() * dx + last.face().getOffsetZ() * dz == 0) {
            // A wall or lower shelf can continue along the span. Translate
            // its last contact; the next live ray still decides what to use.
            return last.point().add(dx, 0, dz);
        }
        // Back out looking at the exposed lip. A fixed world target here
        // flips yaw by 180 degrees as soon as the eye passes over the lip.
        return new Vec3d(eye.x - .18 * dx, step.from().getY() - .45, eye.z - .18 * dz);
    }

    // Keep earned turn time through the short flight. RouteMemory
    // starts measuring a new stance before the landing is complete.
    boolean stepTimedOut(Pathfinder.Step step, int limit) {
        turnAllowance = Math.max(turnAllowance, memory.alignmentTicks(step));
        return ++ticksOnStep > limit + turnAllowance;
    }

    private Status failedApproach(Pathfinder.Step step, int tick) {
        boolean repeated = memory.block(step, tick);
        clear();
        return repeated ? Status.STUCK : Status.INVALIDATED;
    }

    static boolean supportsPlayer(Box box, BlockPos pos) {
        return pos.getY() < box.minY && pos.getY() + 1 >= box.minY - .1
            && pos.getX() < box.maxX && pos.getX() + 1 > box.minX
            && pos.getZ() < box.maxZ && pos.getZ() + 1 > box.minZ;
    }

    /** A diagonal key can carry the far shoulder over a stream at
     * the end of a recessed step even with a dry center and both sides.
     * Align before release. The final stride check still has veto power. */
    static boolean cornerFlow(Perception sight, BlockPos from, BlockPos to) {
        int dx = to.getX() - from.getX(), dz = to.getZ() - from.getZ();
        if (from.getY() - to.getY() != 1 || Math.abs(dx) + Math.abs(dz) != 1) return false;
        var end = to.add(dx, 0, dz);
        for (int side = -1; side <= 1; side += 2) {
            var corner = end.add(side * dz, 0, -side * dx);
            for (int height = 0; height <= 1; height++) {
                var cell = sight.getObserved(corner.up(height));
                if (cell != null && cell.getFluidState().isIn(FluidTags.LAVA)) return true;
            }
        }
        return false;
    }

    static boolean liningUp(Pathfinder.Step step, boolean exposed, boolean grounded, boolean wet, double height) {
        return exposed && step.kind() == Pathfinder.MoveKind.DROP && grounded && !wet
            && step.from().getY() - step.to().getY() == 1 && height > step.to().getY() + .65;
    }

    static boolean onApproach(Pathfinder.Step step, Vec3d pos) {
        BlockPos from = step.from();
        int dx = step.to().getX() - from.getX(), dz = step.to().getZ() - from.getZ();
        double x = pos.x - from.getX() - .5, z = pos.z - from.getZ() - .5;
        return Math.abs(dx) + Math.abs(dz) == 1 && Math.abs(pos.y - from.getY()) < .05
            && x * dx + z * dz >= -.2 && x * dx + z * dz <= 1
            && Math.abs(x * dz - z * dx) <= .12;
    }

    static Vec3d flightTarget(Pathfinder.Step step, Vec3d velocity) {
        return Vec3d.ofBottomCenter(step.to()).add(-3 * velocity.x, 0, -3 * velocity.z);
    }

    // Follow the step axis. Aiming the movement at the landing center
    // from just above it can turn a small lateral error into a strafe.
    static Vec3d landingStride(Pathfinder.Step step, Vec3d pos) {
        return pos.add(step.to().getX() - step.from().getX(), 0, step.to().getZ() - step.from().getZ());
    }

    enum LandingInput { HOLD, CENTER, ADVANCE }

    static float landingYaw(Pathfinder.Step step) {
        return (float) Math.toDegrees(Math.atan2(step.from().getX() - step.to().getX(),
            step.to().getZ() - step.from().getZ()));
    }

    static LandingInput landingInput(Pathfinder.Step step, Vec3d pos, Box body, Vec3d velocity, float yaw,
                                     Function<BlockPos, BlockState> seen, Function<BlockPos, BlockState> live) {
        if (!supportsPlayer(body, step.from().down()) || !dryTread(step.from(), seen)
                || !dryTread(step.from(), live)) return LandingInput.HOLD;
        if (!onApproach(step, pos)) return LandingInput.CENTER;
        if (!terraceAligned(step, pos, velocity, yaw) || !dryTerrace(step, seen, live))
            return LandingInput.HOLD;
        return LandingInput.ADVANCE;
    }

    static boolean terraceAligned(Pathfinder.Step step, Vec3d pos, Vec3d velocity, float yaw) {
        int dx = step.to().getX() - step.from().getX(), dz = step.to().getZ() - step.from().getZ();
        return onApproach(step, pos) && Math.abs(velocity.x * dz - velocity.z * dx) <= .02
            && Math.abs(MathHelper.wrapDegrees(yaw - landingYaw(step))) <= 4;
    }

    static boolean dryTerrace(Pathfinder.Step step, Function<BlockPos, BlockState> seen,
                              Function<BlockPos, BlockState> live) {
        BlockPos to = step.to();
        int dx = to.getX() - step.from().getX(), dz = to.getZ() - step.from().getZ();
        return dryLane(to, dx, dz, seen, live)
            && (dryLane(to.add(-dz, 0, dx), dx, dz, seen, live)
                || dryLane(to.add(dz, 0, -dx), dx, dz, seen, live));
    }

    private static boolean dryLane(BlockPos to, int dx, int dz, Function<BlockPos, BlockState> seen,
                                   Function<BlockPos, BlockState> live) {
        BlockPos beyond = to.add(dx, 0, dz);
        return dryTread(to, seen) && protectedEnd(beyond, seen)
            && dryTread(to, live) && protectedEnd(beyond, live);
    }

    // At the bottom of a one-block trough a full riser arrests the walk.
    // Check at head height too, including a stream over a solid block.
    private static boolean protectedEnd(BlockPos feet, Function<BlockPos, BlockState> block) {
        if (dryTread(feet, block)) return true;
        var face = block.apply(feet);
        var above = block.apply(feet.up());
        return Perception.isSolidSupport(face) && !(face.getBlock() instanceof FallingBlock)
            && face.getFluidState().isEmpty() && face.isFullCube(net.minecraft.world.EmptyBlockView.INSTANCE, feet)
            && above != null && above.getFluidState().isEmpty() && !Perception.isHazardBlock(above)
            && (Pathfinder.dry(above) || Perception.isSolidSupport(above));
    }

    private static boolean dryTread(BlockPos feet, Function<BlockPos, BlockState> block) {
        return Perception.isSolidSupport(block.apply(feet.down()))
            && Pathfinder.dry(block.apply(feet)) && Pathfinder.dry(block.apply(feet.up()));
    }

    private static boolean dryTread(Perception sight, BlockPos feet) {
        return sight.isSolidGeometry(feet.getX(), feet.getY() - 1, feet.getZ())
            && sight.isDryPassable(feet.getX(), feet.getY(), feet.getZ())
            && sight.isDryPassable(feet.getX(), feet.getY() + 1, feet.getZ());
    }

    private static boolean passage(Pathfinder.Step step) {
        return flat(step) || isAscent(step) || step.kind() == Pathfinder.MoveKind.DIG_WALK
            || step.kind() == Pathfinder.MoveKind.STAIR_DOWN || step.kind() == Pathfinder.MoveKind.DROP;
    }

    // View the corridor across several strides. A one-block step is a
    // small change of vantage even when its immediate grade is 45 degrees.
    static float travelPitch(List<Pathfinder.Step> steps, int idx) {
        Pathfinder.Step first = steps.get(idx);
        int drop = first.from().getY() - first.to().getY();
        if (drop > 1) return Math.min(42, 18 + 5 * drop);
        int dx = first.to().getX() - first.from().getX(), dz = first.to().getZ() - first.from().getZ();
        double rise = 0, weight = 1;
        for (int i = idx; i < Math.min(idx + 5, steps.size()); i++) {
            Pathfinder.Step step = steps.get(i);
            int sx = step.to().getX() - step.from().getX(), sz = step.to().getZ() - step.from().getZ();
            if (!passage(step) || sx * dx + sz * dz < 0 || !step.toPlace().isEmpty()) break;
            rise += weight * (step.to().getY() - step.from().getY());
            weight *= .81;
        }
        return Motor.gradePitch(rise);
    }

    static float travelYaw(List<Pathfinder.Step> steps, int idx, Vec3d pos) {
        Pathfinder.Step step = steps.get(idx);
        float yaw = travelYaw(step, pos);
        int dx = step.to().getX() - step.from().getX(), dz = step.to().getZ() - step.from().getZ();
        double along = dx * dx + dz * dz, across = 0, weight = .85;
        for (int i = idx + 1; i < Math.min(idx + 5, steps.size()); i++) {
            var next = steps.get(i);
            int nx = next.to().getX() - next.from().getX(), nz = next.to().getZ() - next.from().getZ();
            int forward = dx * nx + dz * nz;
            if (forward < 0 || !passage(next) || !next.toBreak().isEmpty() || !next.toPlace().isEmpty()) break;
            along += weight * forward;
            across += weight * (dx * nz - dz * nx);
            weight *= .85;
        }
        return yaw + (float) Math.clamp(Math.toDegrees(Math.atan2(across, along)), -45, 45);
    }

    static float travelYaw(Pathfinder.Step step, Vec3d pos) {
        BlockPos from = step.from();
        int dx = step.to().getX() - from.getX(), dz = step.to().getZ() - from.getZ();
        double lateral = ((pos.x - from.getX() - .5) * dz - (pos.z - from.getZ() - .5) * dx) / Math.hypot(dx, dz);
        // Ignore small centering errors. For larger drift look back toward the
        // lane two blocks ahead, never at the target passing under our feet.
        double correction = Math.copySign(Math.max(0, Math.abs(lateral) - .12), lateral);
        return (float) Math.toDegrees(Math.atan2(-dx, dz) + Math.atan2(correction, 2));
    }

    private static boolean flat(Pathfinder.Step step) {
        return step.kind() == Pathfinder.MoveKind.WALK || step.kind() == Pathfinder.MoveKind.DIAGONAL;
    }

    private static boolean isAscent(Pathfinder.Step step) {
        return step.kind() == Pathfinder.MoveKind.STEP_UP || step.kind() == Pathfinder.MoveKind.PLACE_STEP;
    }

    private void advanceArrivedSteps(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        List<Pathfinder.Step> steps = plan.steps();
        // Check if we're already at a slightly later step along a pure walking segment
        int lookMax = afterRise(steps, stepIndex);
        while (flat(steps.get(stepIndex)) && lookMax < stepIndex + 2 && lookMax + 1 < steps.size()
                && flat(steps.get(lookMax)) && flat(steps.get(lookMax + 1))) lookMax++;
        for (int i = lookMax; i >= stepIndex; i--) {
            Pathfinder.Step s = steps.get(i);
            // Never mark a PILLAR/BRIDGE step complete in mid-air before its scaffold block is actually placed!
            if (i == stepIndex && !allPlacementsSolid(world, s)) continue;
            if (i + 1 < steps.size() && steps.get(i + 1).kind() == Pathfinder.MoveKind.RUN_JUMP
                    && !player.isOnGround()) continue;
            boolean tightTurn = flat(s) && i + 1 < steps.size() && needsCenter(s, steps.get(i + 1));
            boolean afloat = player.isTouchingWater()
                && (s.kind() == Pathfinder.MoveKind.SWIM || s.kind() == Pathfinder.MoveKind.DROP)
                && world.getFluidState(s.to()).isIn(FluidTags.WATER);
            boolean slopeGlide = !player.isOnGround() && !player.isTouchingWater()
                && i == stepIndex && i + 1 < steps.size()
                && s.kind() == Pathfinder.MoveKind.DROP && s.from().getY() - s.to().getY() == 1
                && !PortalWorksite.exposedDrop(perception, s.from(), s.to())
                && slopeFlow(steps, i, perception, flood)
                && Math.hypot(player.getX() - (s.to().getX() + 0.5), player.getZ() - (s.to().getZ() + 0.5)) <= 0.58
                && player.getY() <= s.to().getY() + 0.85 && player.getY() >= s.to().getY() - 0.5;
            if (slopeGlide || reached(player.getPos(), player.isOnGround() || afloat, s, tightTurn, i + 1 == steps.size())) {
                if (s.kind() == Pathfinder.MoveKind.STAIR_DOWN) {
                    int dx = s.to().getX() - s.from().getX();
                    int dz = s.to().getZ() - s.from().getZ();
                    if (dx != 0 || dz != 0) {
                        lastStairDx = dx;
                        lastStairDz = dz;
                        lastStairTick = currentTick;
                    }
                } else if (isAscent(s) || s.kind() == Pathfinder.MoveKind.PILLAR) {
                    clearStairHint();
                }
                if (!s.toPlace().isEmpty()) memory.worked();
                stepIndex = i + 1;
                ticksOnStep = turnAllowance = 0;
                return;
            }
        }
    }

    // On touchdown the center may already be past the first upper
    // block. Only skip through uninterrupted level ground, never a cut,
    // a placement, a turn, or another rise. reached() still needs support.
    static int afterRise(List<Pathfinder.Step> steps, int idx) {
        var first = steps.get(idx);
        if (first.kind() != Pathfinder.MoveKind.STEP_UP || !first.toBreak().isEmpty()
                || !first.toPlace().isEmpty()) return idx;
        var dir = first.to().subtract(first.from()).down();
        if (dir.getManhattanDistance(BlockPos.ORIGIN) != 1) return idx;
        int last = idx;
        while (last + 1 < steps.size() && last < idx + 3) {
            var next = steps.get(last + 1);
            if (next.kind() != Pathfinder.MoveKind.WALK || !next.toBreak().isEmpty() || !next.toPlace().isEmpty()
                    || !next.from().equals(steps.get(last).to()) || !next.to().equals(next.from().add(dir))) break;
            last++;
        }
        return last;
    }

    static boolean riseLane(List<Pathfinder.Step> steps, int idx, Vec3d pos, float yaw,
                            Function<BlockPos, BlockState> seen, FloodResponse flood) {
        if (afterRise(steps, idx) < idx + 3) return false;
        var first = steps.get(idx);
        BlockPos from = first.from();
        int dx = first.to().getX() - from.getX(), dz = first.to().getZ() - from.getZ();
        if (Math.abs(MathHelper.wrapDegrees(yaw - landingYaw(first))) > 12
                || Math.abs((pos.x - from.getX() - .5) * dz - (pos.z - from.getZ() - .5) * dx) > .27) return false;
        for (int i = idx; i <= idx + 3; i++) {
            var step = steps.get(i);
            var p = step.to();
            if (flood != null && flood.blocks(step) || !dryTread(p, seen)
                    || !protectedEnd(p.add(-dz, 0, dx), seen) || !protectedEnd(p.add(dz, 0, -dx), seen)
                    || i <= idx + 1 && !Pathfinder.dry(seen.apply(p.up(2)))) return false;
        }
        return true;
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

    private static boolean needsCenter(Pathfinder.Step step, Pathfinder.Step next) {
        boolean oneDrop = next.kind() == Pathfinder.MoveKind.DROP && next.from().getY() - next.to().getY() == 1
            && next.toBreak().isEmpty() && next.toPlace().isEmpty();
        if (!flat(next) && !isAscent(next) && !oneDrop || !next.toPlace().isEmpty()) return true;
        int dx = step.to().getX() - step.from().getX(), dz = step.to().getZ() - step.from().getZ();
        return dx * (next.to().getX() - step.to().getX()) + dz * (next.to().getZ() - step.to().getZ()) <= 0;
    }

    static boolean openSlopeStep(Pathfinder.Step step) {
        if (!step.toBreak().isEmpty() || !step.toPlace().isEmpty()) return false;
        return flat(step) || step.kind() == Pathfinder.MoveKind.STEP_UP
            || step.kind() == Pathfinder.MoveKind.DROP && step.from().getY() - step.to().getY() == 1;
    }

    /** True on an unexposed, continuous 1-block hillside slope so movement flows smoothly instead of braking on every block. */
    static boolean slopeFlow(List<Pathfinder.Step> steps, int idx, Perception sight, FloodResponse flood) {
        if (sight == null || idx < 0 || idx + 1 >= steps.size()) return false;
        Pathfinder.Step first = steps.get(idx);
        Pathfinder.Step next = steps.get(idx + 1);
        if (!openSlopeStep(first) || !openSlopeStep(next)) return false;
        if (first.kind() == Pathfinder.MoveKind.WALK || first.kind() == Pathfinder.MoveKind.DIAGONAL) {
            if (next.kind() != Pathfinder.MoveKind.DROP && next.kind() != Pathfinder.MoveKind.STEP_UP) return false;
        }
        if (flood != null && (flood.blocks(first) || flood.blocks(next))) return false;
        int dx = first.to().getX() - first.from().getX(), dz = first.to().getZ() - first.from().getZ();
        int ndx = next.to().getX() - next.from().getX(), ndz = next.to().getZ() - next.from().getZ();
        if (dx * ndx + dz * ndz <= 0) return false;
        for (BlockPos p : List.of(first.from(), first.to(), next.to())) {
            if (Pathfinder.besideCliff(sight, p)
                    || Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ())
                    || !dryTread(sight, p)) return false;
        }
        return !PortalWorksite.exposedDrop(sight, first.from(), first.to());
    }

    static Vec3d slopeLookahead(List<Pathfinder.Step> steps, int idx, Perception sight, FloodResponse flood) {
        Pathfinder.Step first = steps.get(idx);
        BlockPos best = first.to();
        int baseDx = first.to().getX() - first.from().getX(), baseDz = first.to().getZ() - first.from().getZ();
        int prevDx = baseDx, prevDz = baseDz;
        for (int i = idx + 1; i < Math.min(steps.size(), idx + 4); i++) {
            Pathfinder.Step next = steps.get(i);
            if (!openSlopeStep(next) || flood != null && flood.blocks(next)) break;
            int ndx = next.to().getX() - next.from().getX(), ndz = next.to().getZ() - next.from().getZ();
            if (baseDx * ndx + baseDz * ndz <= 0 || prevDx * ndx + prevDz * ndz <= 0) break;
            BlockPos p = next.to();
            if (Pathfinder.besideCliff(sight, p)
                    || Pathfinder.isAdjacentToOpenLavaDrop(sight, p.getX(), p.getY(), p.getZ())
                    || !dryTread(sight, p)) break;
            best = p;
            prevDx = ndx;
            prevDz = ndz;
        }
        return Vec3d.ofBottomCenter(best);
    }

    static boolean reached(Vec3d pos, boolean supported, Pathfinder.Step step, boolean tightTurn, boolean terminal) {
        if (!supported) return false;
        BlockPos dest = step.to();
        Pathfinder.MoveKind kind = step.kind();
        double dx = pos.x - (dest.getX() + 0.5);
        double dz = pos.z - (dest.getZ() + 0.5);
        double dy = pos.y - dest.getY();
        if (kind == Pathfinder.MoveKind.PILLAR) {
            return (dx * dx + dz * dz) <= 0.44 * 0.44 && dy >= -0.05 && dy <= 0.65;
        }
        if (kind == Pathfinder.MoveKind.RUN_JUMP) {
            int sx = (dest.getX() - step.from().getX()) / 2, sz = (dest.getZ() - step.from().getZ()) / 2;
            return Math.abs(dy) <= .1 && Math.abs(dx * sz - dz * sx) <= .48
                && dx * sx + dz * sz >= -.48 && dx * sx + dz * sz <= 1.48;
        }
        // The lookahead tolerance can straddle two cells. At a segment end this would
        // replan from the old cell or report COMPLETE outside the waypoint radius.
        double horizTol = tightTurn ? .21 : !flat(step) ? .44 : terminal ? .48 : .58;
        return (dx * dx + dz * dz) <= horizTol * horizTol && Math.abs(dy) <= 0.65;
    }

    // At a bend, a point two steps ahead can ask for straight-ahead keys
    // while the shoulder is still against the corner. Account for residual
    // sideways motion before committing to the next one-block opening.
    static Vec3d cornerClearance(Pathfinder.Step step, Vec3d pos, Vec3d velocity,
                                 Function<BlockPos, BlockState> seen) {
        if (step.kind() != Pathfinder.MoveKind.WALK) return null;
        BlockPos from = step.from(), to = step.to();
        int dx = to.getX() - from.getX(), dz = to.getZ() - from.getZ();
        if (Math.abs(dx) + Math.abs(dz) != 1 || Math.abs(pos.y - from.getY()) > .05) return null;
        double x = pos.x - from.getX() - .5, z = pos.z - from.getZ() - .5;
        double along = x * dx + z * dz, cross = z * dx - x * dz;
        if (along < -.6 || along > .30 || Math.abs(cross) > .95) return null;
        double coast = cross + 1.8 * (velocity.z * dx - velocity.x * dz);
        // A 0.6-block body fits with 0.2 blocks to either side of center.
        if (Math.abs(coast) <= .16 || Math.abs(cross) < .07 && Math.abs(coast) < .20) return null;
        int side = coast > 0 ? 1 : -1;
        BlockPos corner = to.add(-dz * side, 0, dx * side);
        if (dryTread(corner, seen) || !dryTread(from, seen) || !dryTread(to, seen)
                || !dryTread(from.add(-dz * side, 0, dx * side), seen)) return null;
        double ahead = Math.min(.18, along + .08);
        return Vec3d.ofBottomCenter(from).add(ahead * dx, 0, ahead * dz);
    }

    static Vec3d computeLookaheadTarget(List<Pathfinder.Step> steps, int idx, boolean wet, FloodResponse flood) {
        Pathfinder.Step first = steps.get(idx);
        // Check a possible swimming stroke against this tread in both
        // controllers, even with a long row of clear steps ahead.
        if (!flat(first) || wet) {
            return Vec3d.ofBottomCenter(first.to());
        }
        // Look ahead up to 3 pure movement steps if they remain nearly collinear & same elevation!
        BlockPos best = first.to();
        int baseDx = first.to().getX() - first.from().getX();
        int baseDz = first.to().getZ() - first.from().getZ();
        for (int i = idx + 1; i < Math.min(steps.size(), idx + 4); i++) {
            Pathfinder.Step next = steps.get(i);
            if (flood != null && flood.blocks(next)) break;
            if (!flat(next)) break;
            if (next.to().getY() != first.to().getY()) break;
            int ndx = next.to().getX() - next.from().getX();
            int ndz = next.to().getZ() - next.from().getZ();
            // A curve across unlike edges can cut through a wall or cross a missing corner.
            if (baseDx != ndx || baseDz != ndz) break;
            best = next.to();
        }
        return Vec3d.ofBottomCenter(best);
    }

    private boolean shouldJump(ClientPlayerEntity player, Pathfinder.Step step) {
        if (player.isTouchingWater()) {
            return step.kind() == Pathfinder.MoveKind.STEP_UP
                || motor.waterStroke(player, Vec3d.ofBottomCenter(step.to()), .25);
        }
        if (isAscent(step)) {
            if (!motor.hasJumpHeadroom(player)) return false;
            double dist = Math.hypot(player.getX() - (step.to().getX() + 0.5), player.getZ() - (step.to().getZ() + 0.5));
            boolean belowLedge = player.getY() < step.to().getY() - 0.08;
            // Jump crisply right as we reach the ledge edge (0.25..1.18m) or on contact — never prematurely!
            return belowLedge && ((dist < 1.25 && dist > 0.25) || player.horizontalCollision);
        }
        // Proactive seamless jump when the NEXT step is a STEP_UP and we're closing in smoothly
        if (flat(step) && stepIndex + 1 < plan.steps().size()) {
            Pathfinder.Step next = plan.steps().get(stepIndex + 1);
            if (next.kind() == Pathfinder.MoveKind.STEP_UP && next.toBreak().isEmpty()
                    && !needsCenter(step, next) && !Pathfinder.besideCliff(perception, next.to())
                    && (flood == null || !flood.blocks(next))) {
                double nextDist = Math.hypot(player.getX() - (next.to().getX() + 0.5), player.getZ() - (next.to().getZ() + 0.5));
                if (player.getY() < next.to().getY() - 0.08 && nextDist < 1.10 && player.isOnGround()
                        && motor.hasJumpHeadroom(player)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean canSprintSegment(ClientPlayerEntity player, int idx) {
        if (player.getHungerManager().getFoodLevel() <= 6 || player.isTouchingWater()) return false;
        List<Pathfinder.Step> steps = plan.steps();
        boolean running = player.isSprinting();
        if (!sprintRunway(steps, idx, running)) return false;
        for (int i = idx + 1; i < Math.min(steps.size(), idx + (running ? 2 : 4)); i++) {
            Pathfinder.Step next = steps.get(i);
            if (flood != null && flood.blocks(next) || Pathfinder.besideCliff(perception, next.to())
                    || nearLavaEdge(next.to())) return false;
            if (isAscent(next) && !riseLane(steps, i, player.getPos(), player.getYaw(),
                    perception::getObserved, flood)) return false;
        }
        return true;
    }

    static boolean sprintRunway(List<Pathfinder.Step> steps, int idx, boolean running) {
        // A three-step leg can still have a clear launch. When the next
        // step is known, also check it for a turn, drop or worksite.
        if (idx + (running ? 2 : 3) > steps.size()) return false;
        int end = Math.min(steps.size(), idx + (running ? 2 : 4));
        for (int i = idx; i < end; i++) {
            Pathfinder.Step step = steps.get(i);
            if (!flat(step) && !(running && isAscent(step))
                    || !step.toBreak().isEmpty() || !step.toPlace().isEmpty()) return false;
            int dx = step.to().getX() - step.from().getX();
            int dz = step.to().getZ() - step.from().getZ();
            // A shallow bearing often alternates diagonal and straight
            // steps. Reject a right angle, zigzag or reversal anywhere in it.
            for (int j = idx; j < i; j++) {
                var prior = steps.get(j);
                if (dx * (prior.to().getX() - prior.from().getX())
                        + dz * (prior.to().getZ() - prior.from().getZ()) <= 0) return false;
            }
            if (i > idx) {
                Pathfinder.Step prev = steps.get(i - 1);
                if (!prev.to().equals(step.from()) || needsCenter(prev, step)) return false;
            }
        }
        return true;
    }

    private boolean nearLavaEdge(BlockPos feet) {
        return Pathfinder.isAdjacentToOpenLavaDrop(perception, feet.getX(), feet.getY(), feet.getZ());
    }

    private boolean validateStepSafety(ClientWorld world, Pathfinder.Step step) {
        BlockPos to = step.to();
        // A dry square can still be in the path of a fall of lava. Don't walk
        // straight back into it once the reflex has made room to turn away.
        if (LavaBreach.threat(to, LavaBreach.sight(client, perception), world.getDimension().ultrawarm()) != null) {
            return false;
        }
        BlockState dstFeet = world.getBlockState(to);
        BlockState dstHead = world.getBlockState(to.up());
        BlockState dstBelow = world.getBlockState(to.down());
        if (Perception.isHazardBlock(dstFeet) || Perception.isHazardBlock(dstHead) || Perception.isHazardBlock(dstBelow)) {
            return false;
        }
        if (!step.toBreak().contains(to) && !Perception.isPassable(dstFeet)) return false;
        if (!step.toBreak().contains(to.up()) && !Perception.isPassable(dstHead)) return false;
        boolean wetStep = dstFeet.getFluidState().isIn(FluidTags.WATER)
            && (step.kind() == Pathfinder.MoveKind.SWIM || (step.kind() == Pathfinder.MoveKind.DROP && !plan.observedTravel()));
        if (!wetStep && (!dstFeet.getFluidState().isEmpty() || !dstHead.getFluidState().isEmpty())) return false;
        if (!wetStep && step.toPlace().isEmpty() && !Perception.isSolidSupport(dstBelow)) return false;
        if (step.kind() == Pathfinder.MoveKind.BRIDGE && !dstBelow.isReplaceable()
                && !Perception.isSolidSupport(dstBelow)) return false;
        if (isAscent(step)) {
            BlockPos overhead = step.from().up(2);
            if (!step.toBreak().contains(overhead) && !Pathfinder.dry(world.getBlockState(overhead))) return false;
        }
        if (step.kind() == Pathfinder.MoveKind.DROP) {
            for (int dy = 2; dy <= step.from().getY() - to.getY() + 1; dy++) {
                if (!Pathfinder.dry(world.getBlockState(to.up(dy)))) return false;
            }
        }
        if (step.from().getX() != to.getX() && step.from().getZ() != to.getZ()) {
            BlockPos a = new BlockPos(step.from().getX(), step.from().getY(), to.getZ());
            BlockPos b = new BlockPos(to.getX(), step.from().getY(), step.from().getZ());
            if (!safeCorner(world, a, isAscent(step), to.getY()) || !safeCorner(world, b, isAscent(step), to.getY())) return false;
        }
        return true;
    }

    private static boolean safeCorner(ClientWorld world, BlockPos pos, boolean ascending, int destY) {
        if (!Pathfinder.dry(world.getBlockState(pos)) || !Pathfinder.dry(world.getBlockState(pos.up()))
                || ascending && !Pathfinder.dry(world.getBlockState(pos.up(2)))) return false;
        int maxDown = Math.max(1, pos.getY() - destY + 1);
        for (int d = 1; d <= maxDown; d++) {
            BlockState st = world.getBlockState(pos.down(d));
            if (Perception.isHazardBlock(st) || !st.getFluidState().isEmpty()) return false;
            if (Perception.isSolidSupport(st)) return true;
            if (!Pathfinder.dry(st)) return false;
        }
        return false;
    }
}
