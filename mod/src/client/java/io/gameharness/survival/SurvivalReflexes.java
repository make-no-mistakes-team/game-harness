package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.mob.EndermanEntity;
import net.minecraft.entity.passive.PolarBearEntity;
import net.minecraft.entity.vehicle.AbstractBoatEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.CrossbowItem;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.hit.EntityHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/**
 * 20 TPS autonomous survival reflexes with clean foreground preemption:
 *  1. Lava / fire escape
 *  2. Drowning / breath escape
 *  3. Water-bucket MLG fall clutch (and reclaim)
 *  4. Emergency shelter / burrow-in build, heal-inside, and safe unseal
 *  5. Hostile mob combat, active shield blocking, tactical retreat, and occluded-mob guard
 *  6. Auto-eating carried food when injured or hungry
 */
final class SurvivalReflexes {
    enum ShelterState { NONE, BUILDING, SEALED_HEALING, TUNNEL_ESCAPE, UNSEALING }

    private static final Direction[] CARDINALS = {
        Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST
    };

    private final MinecraftClient client;
    private final Motor motor;
    private final Perception perception;
    private final GuiHands gui;
    private final SafeDescent descent;
    private final LavaBreach breach = new LavaBreach();
    private final BoatEscape boatEscape = new BoatEscape();

    private String activeStatus;
    private boolean recoverySwap;
    private int eatingTicks;
    private final MealSight mealSight = new MealSight();
    final FoodRecovery foodRecovery = new FoodRecovery();
    EndermanHunt enderman;
    private int hurtLookTicks;
    private float hurtLookYaw;
    private int equipAutoCooldownTicks;

    // Combat state & telemetry
    private CombatPlanner.CombatStance combatStance = CombatPlanner.CombatStance.AUTO;
    private CombatPlanner.TacticalAction lastAction = CombatPlanner.TacticalAction.FIGHT;
    private CombatPlanner.EscapeAssessment lastEscape = new CombatPlanner.EscapeAssessment(1, 0, 10.0, 8, false);
    private int creeperRetreatTicks;
    private final RetreatCourse retreat = new RetreatCourse();
    private int blockedFightLatchUntilTick = -1;
    private int shelterWarrantedAt = -1;
    private int mealRetryTick;
    private TaskRunner.Task foregroundMeal;
    private int strafeSign = 1;
    private final CombatPursuit pursuit = new CombatPursuit();
    private final SafetyProgress safety = new SafetyProgress();
    private String safetyMethod;
    SafetyProgress.Snapshot safetyProgress() { return safety.snapshot(); }
    private final MeleeGuard meleeGuard = new MeleeGuard();
    private final RangedSkill huntBow;
    private boolean usingHuntBow;
    private TaskRunner.Task huntOrder;
    private LootOrder blazeClaim;
    private BooleanSupplier blazePermit;
    private Encounter encounter;
    private final RangedCover cover = new RangedCover();
    private final BlazeDefense blazeDefense = new BlazeDefense();
    private final ShieldRetreat breakout = new ShieldRetreat();
    private boolean underPressure;
    private final MeleeStandoff standoff = new MeleeStandoff();
    private boolean exposedArcher;
    private boolean combatSwap;
    private Entity incomingShot;
    private int lastShieldDamage = -1;
    private float lastTrackedHealth = Float.NaN;
    private float damageTaken;
    private int shieldBlocks;
    private int shieldBlockingTicks;

    // Emergency shelter / burrow-in state & telemetry
    private ShelterState shelterState = ShelterState.NONE;
    private CombatPlanner.ShelterMode shelterMode = CombatPlanner.ShelterMode.NONE;
    private BlockPos shelterAnchor;
    private int shelterStartY;
    private int shelterBuildTicks;
    private int shelterBlockedTicks;
    private int shelterSealedTicks;
    private int shelterUnsealTicks;
    private int shelterCooldownTicks;
    private int manualShelterTicks;
    final ShelterRequest shelterRequest = new ShelterRequest();
    private int shelterBlocksPlaced;
    private boolean shelterEverSealed;
    private boolean shelterEverRoofed;
    private Direction unsealDir = Direction.NORTH;
    private BlockPos burrowPillarBase;
    private int burrowRoofWaitTicks;
    private double shelterThreatDirX;
    private double shelterThreatDirZ;
    private boolean shelterThreatKnown;
    private BlockPos tunnelOrigin;
    private TunnelSafety tunnel;
    private final java.util.EnumSet<Direction> failedExits = java.util.EnumSet.noneOf(Direction.class);
    private BlockPos tunnelPlug;
    private BlockPos stairLanding;
    private int tunnelTargetSteps;

    SurvivalReflexes(MinecraftClient client, Motor motor, Perception perception, GuiHands gui, SafeDescent descent) {
        this.client = client;
        this.motor = motor;
        this.perception = perception;
        this.gui = gui;
        this.descent = descent;
        huntBow = new RangedSkill(client, motor, perception, gui);
    }

    void resetForLife() {
        shelterWarrantedAt = -1;
        enderman = null;
        huntOrder = null;
        blazeClaim = null;
        blazePermit = null;
        encounter = null;
        flood.reset();
        breach.reset();
        boatEscape.reset();
        activeStatus = null;
        combatStance = CombatPlanner.CombatStance.AUTO;
        recoverySwap = false;
        eatingTicks = 0;
        mealSight.reset();
        breathEscape.reset();
        pursuit.reset();
        safety.reset();
        meleeGuard.clear();
        huntBow.reset();
        usingHuntBow = false;
        cover.reset();
        blazeDefense.reset();
        breakout.reset();
        underPressure = false;
        standoff.reset();
        exposedArcher = false;
        hurtLookTicks = 0;
        equipAutoCooldownTicks = 0;
        creeperRetreatTicks = 0;
        retreat.reset();
        lastAction = CombatPlanner.TacticalAction.FIGHT;
        lastEscape = new CombatPlanner.EscapeAssessment(1, 0, 10.0, 8, false);
        blockedFightLatchUntilTick = -1;
        mealRetryTick = 0;
        foregroundMeal = null;
        combatSwap = false;
        incomingShot = null;
        lastShieldDamage = -1;
        lastTrackedHealth = Float.NaN;
        shelterState = ShelterState.NONE;
        shelterMode = CombatPlanner.ShelterMode.NONE;
        shelterAnchor = null;
        shelterBuildTicks = 0;
        shelterBlockedTicks = 0;
        shelterSealedTicks = 0;
        shelterUnsealTicks = 0;
        shelterCooldownTicks = 0;
        cancelShelterRequest();
        burrowPillarBase = null;
        burrowRoofWaitTicks = 0;
        shelterThreatDirX = 0.0;
        shelterThreatDirZ = 0.0;
        shelterThreatKnown = false;
        tunnelOrigin = null;
        tunnel = null;
        tunnelPlug = null;
        stairLanding = null;
        failedExits.clear();
        tunnelTargetSteps = 5;
        emergencyWater = null;
        quenchAimTicks = 0;
    }

    String activeStatus() { return activeStatus; }
    CombatPlanner.CombatStance combatStance() { return combatStance; }
    void setCombatStance(CombatPlanner.CombatStance stance) {
        this.combatStance = stance == null ? CombatPlanner.CombatStance.AUTO : stance;
    }
    String activeActionName() { return lastAction.name().toLowerCase(); }
    CombatPlanner.EscapeAssessment lastEscape() { return lastEscape; }
    Vec3d consumeRetreatHeading(int currentTick) { return retreat.consumeHeading(currentTick); }
    boolean disengaged(int entityId, int currentTick) { return pursuit.disengaged(entityId, currentTick); }
    int shieldBlocks() { return shieldBlocks; }
    int shieldBlockingTicks() { return shieldBlockingTicks; }
    float damageTaken() { return damageTaken; }
    boolean inShelter() { return shelterState != ShelterState.NONE; }
    boolean shelterSealed() {
        var p = client.player;
        var w = client.world;
        return p != null && w != null && isShelterSealed(w, p.getBlockPos());
    }
    boolean shelterRoofed() {
        var p = client.player;
        var w = client.world;
        return p != null && w != null && isShelterRoofed(w, p.getBlockPos());
    }
    boolean shelterEverSealed() { return shelterEverSealed; }
    boolean shelterEverRoofed() { return shelterEverRoofed; }
    int shelterBlocksPlaced() { return shelterBlocksPlaced; }

    boolean shelterWarranted(ClientPlayerEntity player) {
        return shelterWarranted(player, filterReachableThreats(perception.activeThreats(player), lastTickSeen));
    }

    boolean shelterWarrantedAt(int tick) { return tick == shelterWarrantedAt; }

    private boolean shelterWarranted(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats) {
        if (player.isOnFire() || player.isInLava() || player.isTouchingWater()
                || perception.recentFireDamage(lastTickSeen) || player.getHealth() >= 14
                || retreat.tridentSource() != null || perception.hasIncomingArrow()
                || shelterCooldownTicks > 0 || CombatPlanner.shelterBreach(threats, false, false)) return false;
        int visible = 0;
        for (var t : threats) {
            if (t.occluded() || !shouldPreemptForThreat(t, false, false, player.getHealth())) continue;
            if (t.creeperSwelling() || t.creeperFuse() > 0.05f) return false;
            if (t.kind() == CombatPlanner.ThreatKind.SKELETON && t.dist() <= 9.5
                    && player.getHealth() >= 11 && Motor.bestHotbarWeaponScore(player) >= 6.5) return false;
            visible++;
        }
        return isShelterUseful(visible, perception.hasIncomingArrow(), player.getHealth(),
            player.getHungerManager().getFoodLevel(), GuiHands.countEdibleFood(player, true));
    }

    void cancelShelterRequest() {
        shelterRequest.reset();
        manualShelterTicks = 0;
    }

    private boolean tryRequestedShelter(ClientPlayerEntity player, ClientWorld world,
                                        List<CombatPlanner.ThreatInfo> threats) {
        if (!shelterRequest.waiting()) return false;
        boolean safe = !player.hasVehicle() && !player.isUsingItem() && client.currentScreen == null
            && !gui.isBusy() && lastTickSeen - perception.lastAttackTick() > 3
            && shelterWarranted(player, threats) && canLowerGuard(player, threats)
            && Motor.countShelterBlocks(player) > 0;
        manualShelterTicks = shelterRequest.admit(player.isOnGround(), safe, () -> beginShelter(player, world, threats));
        return manualShelterTicks > 0;
    }

    /** A replacement with the same species is still a new bow owner. Cancel
     * the old draw before the replacement or a safety action touches use. */
    void followHunt(TaskRunner.Task order, Encounter grant) {
        var next = order != null && order.kind() == TaskRunner.TaskKind.HUNT_ENTITY ? order : null;
        if (next != huntOrder) huntBow.reset();
        huntOrder = next;
        encounter = grant;
        blazeClaim = null;
        blazePermit = null;
    }

    void followBlaze(LootOrder claim, BooleanSupplier permit) {
        blazeClaim = claim;
        blazePermit = permit;
    }

    /**
     * Evaluates urgent survival reflexes.
     * Returns true if a reflex claimed the body this tick (preempting ordinary foreground work).
     */
    boolean tick(int currentTick, TaskRunner.Task order) {
        var player = client.player;
        if (player == null || client.world == null || !player.isAlive()) {
            safety.reset();
            activeStatus = null;
            huntBow.interrupt();
            return false;
        }
        var body = new SafetyProgress.Body(player.getPos(), player.isOnGround(), player.getHealth(),
            player.getHungerManager().getFoodLevel(), player.getAir(), player.isSubmergedInWater(),
            player.isOnFire(), player.isInLava(), player.isInsideWall());
        var hazards = perception.activeThreats(player);
        lastTickSeen = currentTick;
        safety.observe(currentTick, body, hazards, t -> ShieldRetreat.screened(body.pos(), t,
            at -> isSolidWall(perception.getObserved(at))), this::visibleHealth);
        if (!gui.isBusy() && client.currentScreen == null)
            safety.settle(currentTick, item -> GuiHands.countItem(player, item),
                at -> isSolidWall(perception.getObserved(at)));
        safetyMethod = "escape";
        usingHuntBow = false;
        boolean acted = react(currentTick, order, hazards);
        // A fall, lost sighting, changed order or new attacker cancels a held
        // draw before vanilla can release an arrow on the next key update.
        if (!usingHuntBow) huntBow.interrupt();
        int target = usingHuntBow ? huntBow.releasedTarget(currentTick) : motor.attackedId();
        if (target >= 0) {
            var health = visibleHealth(target);
            if (health != null) safety.issued(currentTick, target, health,
                usingHuntBow ? huntBow.flightTicks(currentTick) : 0);
        }
        boolean urgent = player.isOnFire() || player.isInLava() || body.embedded()
            || player.isSubmergedInWater() && player.getAir() < 150 || perception.hasIncomingArrow()
            || inShelter() || retreat.tridentSource() != null || pursuit.blaze.bearing(currentTick) != null
            || hazards.stream().anyMatch(t -> t.blastRisk() || t.tridentRisk()
                || !t.occluded() && (t.dist() <= 7 || t.firingLine() && t.rangedDrawing()));
        safety.finish(currentTick, body, acted, safetyMethod, urgent);
        return acted;
    }

    private Float visibleHealth(int id) {
        for (var mob : perception.visibleLiving()) if (mob.getId() == id) return mob.getHealth();
        return client.world.getEntityById(id) instanceof LivingEntity mob && mob.isDead() && !mob.isRemoved()
            ? 0f : null;
    }

    private boolean react(int currentTick, TaskRunner.Task order, List<CombatPlanner.ThreatInfo> remembered) {
        activeStatus = null;
        if (shelterRequest.follow(order)) manualShelterTicks = 0;
        foregroundMeal = order != null && order.kind() == TaskRunner.TaskKind.USE_ITEM ? order : null;
        var player = client.player;
        var world = client.world;
        if (player == null || world == null || !player.isAlive()) return false;

        flood.advance(currentTick);
        boolean committedDrop = descent != null && descent.ownsDescentMovement();
        int blocksBefore = shieldBlocks;
        trackVitalsAndShield(player);
        if (creeperRetreatTicks > 0) creeperRetreatTicks--;
        if (shelterCooldownTicks > 0) shelterCooldownTicks--;
        if (manualShelterTicks > 0) manualShelterTicks--;
        if (equipAutoCooldownTicks > 0) equipAutoCooldownTicks--;

        boolean burning = player.isOnFire();
        if (emergencyWater != null && currentTick - waterPlacedAt >= 100) emergencyWater = null;
        if (!gui.isBusy()) {
            if (recoverySwap && gui.state() == GuiHands.State.FAILED) {
                // Give workspace recovery and an ordered clear a turn before
                // trying the same backpack exchange again.
                mealRetryTick = currentTick + 20;
            }
            recoverySwap = combatSwap = false;
        }
        if (player.isInLava() || burning) {
            manualShelterTicks = 0;
            abortShelter(40);
            if (!recoverySwap || player.isInLava()) escapeMenu();
            if (player.isInLava()) {
                breach.reset();
                if (descent != null && descent.isActivelyDescending()) descent.clearActive();
                handleLavaEscape(player, world, currentTick);
                activeStatus = "escaping lava";
                return true;
            }
        } else {
            quenchAimTicks = 0;
        }

        // 1. Reactive water-bucket MLG fall clutch & reclaim (delegated to SafeDescent; skips active intentional descent / boat rides!)
        if (descent != null && descent.tickReactiveFallClutch(player, world, currentTick)) {
            if (inShelter()) abortShelter(40);
            activeStatus = descent.statusText();
            return true;
        }

        // 1b. Falling gravel/sand suffocation or embedded-feet emergency — mine the obstructing block!
        BlockPos feetPos = player.getBlockPos();
        BlockState feetSt = world.getBlockState(feetPos);
        boolean insideWall = player.isInsideWall();
        boolean feetEmbedded = isFeetEmbeddedInSolid(
            feetSt.isAir() || !feetSt.getFluidState().isEmpty() || !feetSt.isFullCube(world, feetPos),
            Perception.isUnbreakable(feetSt) || Perception.isHazardBlock(feetSt),
            feetSt.getCollisionShape(world, feetPos).getMax(Direction.Axis.Y),
            player.getY(),
            feetPos.getY()
        );
        if (player.getVehicle() instanceof AbstractBoatEntity boat) {
            boolean suffocating = insideWall || feetEmbedded
                || "in_wall".equals(perception.lastDamageCause()) && currentTick - perception.lastHurtTick() < 10;
            var top = new Vec3d(boat.getX(), boat.getBoundingBox().maxY, boat.getZ());
            var escape = boatEscape.decide(currentTick, boat.getId(), suffocating,
                BoatEscape.supported(boat, perception), top, boat.getWidth(), player.getWidth(),
                player.getYaw(), boat.getYaw(), LavaBreach.sight(client, perception));
            if (escape.action() != BoatEscape.Action.NONE) {
                if (descent != null && descent.isInBoatDrop()) descent.clearActive();
                abortShelter(60);
                escapeMenu();
                motor.steerBoat(false, false, false, false);
                switch (escape.action()) {
                    case FACE -> {
                        motor.lookAtAngles(escape.yaw(), 5, Motor.LookMode.COMBAT);
                        activeStatus = "facing a clear boat exit";
                    }
                    case DISMOUNT -> {
                        motor.clearAim();
                        motor.requestSneak();
                        activeStatus = "dismounting a trapped boat";
                    }
                    default -> activeStatus = "waiting for boat contact before dismounting";
                }
                return true;
            }
        } else boatEscape.reset();
        if (!player.hasVehicle() && (insideWall || feetEmbedded)) {
            if (committedDrop) descent.clearActive();
            abortShelter(60);
            escapeMenu();
            BlockPos headPos = feetPos.up();
            BlockState headSt = world.getBlockState(headPos);
            boolean headSolid = insideWall && !headSt.isAir() && headSt.getFluidState().isEmpty()
                && !Perception.isUnbreakable(headSt);
            BlockPos toDig = headSolid ? headPos : feetPos;
            motor.clearEmbeddedBlock(toDig);
            activeStatus = headSolid ? "clearing suffocating block" : "digging out embedded feet";
            return true;
        }

        if (committedDrop || player.hasVehicle() || player.isSubmergedInWater()) breach.reset();
        else if (escapeSpill(player, world, currentTick)) return true;

        if (burning && !committedDrop && !player.hasVehicle() && !player.isTouchingWater()
                && leaveFire(player, world, currentTick)) return true;

        // A fire continues for seconds after reaching dry ground. Stay put to aim at
        // the floor instead of repeatedly jumping away from the last lava sighting.
        if (burning && !committedDrop && !player.isSubmergedInWater() && !recoverySwap
                && tickExtinguish(player, world, currentTick)) return true;

        // A cactus can damage the edge of the player's box while both feet and
        // head cells are air. Recenter on the supported tread, not into the cactus.
        if (currentTick - perception.lastHurtTick() < 5 && "cactus".equals(perception.lastDamageCause())
                && isObservedBreathableAir(feetPos) && Perception.isSolidSupport(perception.getObserved(feetPos.down()))) {
            closeScreenIfOpen();
            motor.moveToward(Vec3d.ofBottomCenter(feetPos), false, false, false, false);
            activeStatus = "stepping away from cactus";
            return true;
        }

        // 1c. Contact hazard block escape (sweet berry bush, cactus, powder snow, campfire, magma, wither rose):
        //     step immediately onto adjacent safe ground (or clear the berry bush at feet) instead of standing in thorns!
        if (isStandingInContactHazard(world, feetPos)) {
            closeScreenIfOpen();
            BlockPos safeStep = findAdjacentSafeExitFromHazard(world, feetPos);
            if (safeStep != null) {
                boolean stepUp = safeStep.getY() > feetPos.getY();
                motor.moveToward(Vec3d.ofBottomCenter(safeStep), false, stepUp, false, false);
            } else if (feetSt.isOf(Blocks.SWEET_BERRY_BUSH)) {
                motor.mineBlock(feetPos, true, false);
            } else {
                motor.requestJump();
            }
            activeStatus = "stepping out of hazard block";
            return true;
        }

        // A committed drop owns the body, even if a hostile appears mid-stream.
        if (committedDrop) {
            if (inShelter()) abortShelter(40);
            if (!player.isSubmergedInWater() || player.getAir() >= 80) return false;
            descent.clearActive();
        }
        if (handleFlood(player, currentTick)) return true;

        if (handleBreath(player, currentTick, false)) return true;

        // 3b. Active emergency shelter / burrow-in state machine (or explicit SHELTER stance!)
        pursuit.expire(currentTick);
        safetyMethod = "recover";
        exposedArcher = exposedArcher(player.getBlockPos(), remembered, coverProbe());
        List<CombatPlanner.ThreatInfo> threats = filterReachableThreats(remembered, currentTick);
        boolean incomingArrow = perception.hasIncomingArrow();
        incomingShot = incomingArrow ? firstImpact(player) : null;
        retreat.watchTrident(currentTick, CombatPlanner.tridentThreat(threats), perception.incomingTridentBearing());
        boolean openOutdoors = world.getLightLevel(net.minecraft.world.LightType.SKY, player.getBlockPos()) >= 10
            && player.getBlockY() >= 55;
        boolean recentlyHurt = currentTick - perception.lastAttackTick() <= 60;
        boolean seekingBlaze = blazeClaim != null && !blazeClaim.blaze.exhausted(currentTick)
            && (blazeClaim.recent(currentTick) == null || blazeClaim.recent(currentTick).tick() != currentTick);
        var contacts = combatContacts(threats, player.getBlockX(), player.getBlockY(), player.getBlockZ(),
            openOutdoors, recentlyHurt, player.getHealth(), coverProbe(), seekingBlaze,
            encounter == null ? -1 : encounter.entity());
        var primary = pursuit.focus(contacts, currentTick);
        meleeGuard.observe(currentTick, primary, contacts, incomingArrow,
            shieldBlocks > blocksBefore || perception.lastAttackTick() == currentTick);
        var crossing = order != null && (order.kind() == TaskRunner.TaskKind.EXPLORE
                || order.kind() == TaskRunner.TaskKind.EXPLORE_CAVE || order.kind() == TaskRunner.TaskKind.NAVIGATE)
            ? BlazeVolley.crossing(remembered) : null;
        pursuit.watchFire(currentTick, player.getPos(), contacts, incomingArrow ? firingLine() : null,
            perception.incomingFireballBearing(), crossing);
        if (player.isOnGround()) cover.observe(player.getBlockPos(), currentTick,
            incomingArrow || !contacts.isEmpty() || retreat.tridentSource() != null);
        underPressure = breakout.pressured(currentTick, player.getPos(), contacts, incomingArrow);
        retreat.watchPressure(currentTick, player.getPos(), contacts,
            incomingArrow || currentTick == perception.lastAttackTick());
        boolean blast = primary != null && primary.blastRisk();

        // A bite belongs to the held item, not to whichever tactic started it.
        // Re-evaluate the *remaining* time before stance changes, swaps or lost footing.
        if (!inShelter() && usingFood(player)) {
            if (safeMealWindow(player, threats, player.getItemUseTimeLeft())) {
                retreat.pause(currentTick);
                motor.requestHoldUse();
                activeStatus = "eating food to recover";
                return true;
            }
            if (client.interactionManager != null) RangedSkill.interruptUse(player, client.interactionManager);
            eatingTicks = 0;
            mealRetryTick = currentTick + 16;
        }
        if (recoverySwap && gui.isBusy()) {
            if (safeMealWindow(player, threats, 32)) {
                retreat.pause(currentTick);
                gui.tick();
                activeStatus = "moving recovery supplies to hotbar";
                return true;
            }
            closeScreenIfOpen();
        }
        // Publish this check from the same contacts. Filtering contacts a
        // second time while writing state would mutate pursuit history.
        if (shelterWarranted(player, threats) && Motor.countShelterBlocks(player) > 0) shelterWarrantedAt = currentTick;
        if (combatStance == CombatPlanner.CombatStance.SHELTER && !shelterWarrantedAt(currentTick)) {
            combatStance = CombatPlanner.CombatStance.AUTO;
        }
        if (shelterState != ShelterState.NONE) {
            if (tickShelter(player, world, currentTick, threats)) {
                return true;
            }
        } else if (tryRequestedShelter(player, world, threats)
                || combatStance == CombatPlanner.CombatStance.SHELTER && canLowerGuard(player, contacts)
                    && beginShelter(player, world, threats)) {
            if (tickShelter(player, world, currentTick, threats)) return true;
        }

        // A corner can buy a whole bite before a retreat covers five
        // blocks. Recheck the screen at the stance, not at a route goal.
        if (currentTick >= mealRetryTick && player.isOnGround() && !player.isTouchingWater()
                && !player.hasVehicle() && !gui.isBusy() && client.currentScreen == null
                && needsFood(player.getHealth(), player.getHungerManager().getFoodLevel(), burning)
                && motor.findHotbarFood(false) >= 0
                && RangedCover.protectedMeal(player.getPos(), threats, perception.combatFlowProbe(),
                    at -> isSolidWall(perception.getObserved(at)))
                && safeMealWindow(player, threats, 32, true) && tickEating(player, world, burning)) {
            retreat.pause(currentTick);
            lastAction = CombatPlanner.TacticalAction.RETREAT_EAT;
            return true;
        }

        // 4. Hostile mob combat, shielding, tactical retreat, or autonomous emergency shelter!
        safetyMethod = "guard";
        // A distant bystander must neither renew a retreat nor cancel one
        // when the pursuer slips out of sight.
        boolean fleeLatched = retreat.active(currentTick, nearestThreatDist(contacts))
            || keepMovingBeforeCraft(retreat, currentTick, player.getPos(), order == null ? null : order.kind(),
                client.currentScreen != null, gui.state());
        if (!fleeLatched && retreat.steering()) retreat.release(currentTick);
        boolean threatLocated = incomingArrow || retreat.tridentSource() != null || primary != null && !primary.occluded();
        if (blast || fleeLatched || threatLocated || !perception.checkBehind(currentTick)
                || player.isSubmergedInWater() || player.fallDistance >= 2.0f) {
            hurtLookTicks = 0;
        } else if (currentTick == perception.lastAttackTick()) {
            hurtLookYaw = player.getYaw() + 145f;
            hurtLookTicks = 10;
        }
        boolean hasNearbyThreat = blast || incomingArrow || retreat.tridentSource() != null || fleeLatched
            || (primary != null && (threatLocated || recentlyHurt || !retreat.handingOff(currentTick)));

        Vec3d volley = pursuit.blaze.bearing(currentTick);
        boolean pack = blazeDefense.observe(currentTick, player.getPos(), threats,
            perception.incomingFireballBearing() != null);
        if (hasNearbyThreat && !blast && retreat.tridentSource() == null && !combatSwap
                && !usingHuntBow && !inShelter() && !gui.isBusy() && client.currentScreen == null
                && player.isOnGround() && !player.isTouchingWater() && !player.isInLava() && !burning
                && !player.hasVehicle() && !motor.isMining()
                && (!player.isUsingItem() || player.getActiveItem().isOf(Items.SHIELD))
                && reconsiderSafety(player, threats, incomingArrow, pack, currentTick)) return true;
        if (pack && !blast && retreat.tridentSource() == null && !combatSwap && !gui.isBusy()
                && client.currentScreen == null && !player.hasVehicle() && !player.isTouchingWater()
                && !player.isInLava() && Motor.isShieldReady(player)
                && (blazeDefense.building(currentTick) || combatStance == CombatPlanner.CombatStance.FLEE
                    || combatStance == CombatPlanner.CombatStance.SHELTER || player.getHealth() < 14
                    || !seekingBlaze || nearestThreatDist(threats) > 16)
                && screenBlazePack(player, threats, incomingArrow, currentTick)) return true;
        if (blazeClaim != null && encounter == null && (hasNearbyThreat || volley != null)
                && blazeClaim.owner == huntOrder && blazePermit.getAsBoolean())
            blazeClaim.blaze.rememberBearing(threats, currentTick);
        if (crossing != null && !fleeLatched && !blast && retreat.tridentSource() == null
                && !recentlyHurt && player.getHealth() >= 16 && player.getHungerManager().getFoodLevel() > 6
                && !burning && !player.isTouchingWater() && !player.hasVehicle() && Motor.isShieldReady(player)
                && combatStance != CombatPlanner.CombatStance.FLEE && combatStance != CombatPlanner.CombatStance.SHELTER
                && !gui.isBusy() && client.currentScreen == null && !combatSwap) {
            if (pursuit.blaze.guardingCrossing(currentTick, crossing, incomingArrow)) {
                var step = player.isOnGround() ? screenedStep(player, List.of(crossing)) : null;
                raiseShield(player, RetreatCourse.shieldAim(player.getPos(), crossing, List.of(crossing),
                    incomingArrow ? firingLine() : volley));
                if (step != null) motor.moveRelativeToYaw(step.dx(), step.dz(), false, false);
                lastAction = CombatPlanner.TacticalAction.SHIELD_HOLD;
                activeStatus = step == null ? "blocking distant blaze fire" : "sidestepping distant blaze fire";
                return true;
            }
            // Return the hands to the route during the early charge. A
            // continuously lit, stalled attacker falls back to normal combat.
            if (crossing.rangedDrawing() && !incomingArrow && pursuit.blaze.canCommit(currentTick, 12)) {
                lastAction = CombatPlanner.TacticalAction.CAUTIOUS_PEEK;
                return false;
            }
        }
        boolean finishGuard = incomingArrow && perception.incomingFireballBearing() != null
            && !recentlyHurt && !burning && !player.isTouchingWater() && !player.hasVehicle()
            && pursuit.blaze.finishGuard(currentTick, threats, combatStance, player.getHealth(),
                fleeLatched, Motor.isShieldReady(player));
        if (volley != null && (!incomingArrow || finishGuard) && !blast && retreat.tridentSource() == null
                && (primary == null || primary.occluded())) {
            closeScreenIfOpen();
            if (Motor.isShieldReady(player)) {
                raiseShield(player, incomingArrow ? firingLine() : volley);
                lastAction = CombatPlanner.TacticalAction.SHIELD_HOLD;
                activeStatus = "guarding the rest of the fireball volley";
            } else if (!placeCover(player, world, volley, false, "fireballs")) {
                motor.faceDirectionCoarse(volley, 16);
                activeStatus = "watching the fireball bearing";
            }
            return true;
        }

        if (enderman != null && primary != null && contacts.size() == 1 && !fleeLatched
                && !blast && !incomingArrow && volley == null && retreat.tridentSource() == null && !combatSwap
                && holdEndermanCover(player, primary, currentTick)) return true;

        if (hasNearbyThreat && !blast && !incomingArrow && retreat.tridentSource() == null && !combatSwap
                && (!BlazeVolley.hunting(order) || seekingBlaze)
                && canContinueAttack(player, order, contacts, currentTick, fleeLatched)) {
            if (fleeLatched) retreat.counter(currentTick);
            if (BlazeVolley.hunting(order)) {
                var quarry = perception.findVisibleHostileById(primary.entityId());
                if (huntBow.shootQuarry(order, quarry, player, world, currentTick, encounter)) {
                    safetyMethod = "ranged";
                    if (encounter != null) encounter.acting(currentTick);
                    usingHuntBow = true;
                    lastAction = CombatPlanner.TacticalAction.FIGHT;
                    activeStatus = huntBow.status();
                    return true;
                }
            } else {
                return false;
            }
        }

        if (blazeClaim != null && !blast && retreat.tridentSource() == null && !combatSwap
                && pursueBlaze(player, threats, incomingArrow, currentTick)) return true;

        if (hurtLookTicks > 0) {
            closeScreenIfOpen();
            hurtLookTicks--;
            motor.lookAtAngles(hurtLookYaw, 4f, Motor.LookMode.COMBAT);
            if (Motor.hasShieldEquipped(player) && Motor.isShieldReady(player)) {
                motor.selectShieldFriendlyMainHand();
                motor.requestHoldUse();
            }
            activeStatus = "checking behind after hit";
            return true;
        }

        if (combatSwap && gui.isBusy()) {
            if (canResupply(player, threats)) {
                gui.tick();
                activeStatus = "readying combat supplies";
                return true;
            }
            closeScreenIfOpen();
        }
        if (hasNearbyThreat) {
            if (player.getActiveItem().isOf(Items.BOW) && client.interactionManager != null) {
                RangedSkill.interruptUse(player, client.interactionManager);
            }
            // A distant quarry can justify preparing a bow. It cannot turn a
            // failed shot into emergency construction or unbounded pursuit.
            boolean elective = encounter != null && !fleeLatched && !incomingArrow && volley == null
                && retreat.tridentSource() == null && primary != null && primary.entityId() == encounter.entity()
                && !shouldPreemptForThreat(primary, openOutdoors, recentlyHurt, player.getHealth());
            if (!blast && !incomingArrow && retreat.tridentSource() == null
                    && tryCombatResupply(player, threats, order, elective)) return true;
            if (elective) return false;
            // Equip carried hotbar shield into offhand in 1 tick via vanilla F-key swap!
            if ((!blast || !Motor.hasShieldEquipped(player)) && tryQuickEquipShield(player, threats)) {
                activeStatus = "equipping shield to offhand";
                return true;
            }
            closeScreenIfOpen();
            handleHostileEncounter(player, world, threats, contacts, primary, incomingArrow, currentTick, fleeLatched);
            return true;
        }

        // A rearing or charging adult may be after another animal. Give it
        // space without offering a combat target or overriding other threats.
        var warning = perception.bears.warning();
        if (warning != null && !player.hasVehicle() && !burning && !player.isTouchingWater()
                && player.isOnGround() && giveBearSpace(player, warning)) return true;

        safetyMethod = "recover";
        if (emergencyWater != null) {
            if (!burning && currentTick - perception.lastAttackTick() > 10 && tickReclaimEmergencyWater(player)) {
                activeStatus = "reclaiming emergency water";
                return true;
            }
            // Let the placed source and empty bucket arrive before starting a bite
            // or walking away with the only source still on the ground.
            if (currentTick - waterPlacedAt < 5) {
                activeStatus = "settling in emergency water";
                return true;
            }
        }
        if (currentTick >= mealRetryTick && safeMealWindow(player, threats, 32)
                && tickEating(player, world, burning || perception.recentFireDamage(currentTick))) return true;
        if (burning) {
            activeStatus = "waiting for fire to go out";
            return true;
        }

        // 4a. When out of immediate danger, equip carried shield to offhand and move best melee weapon to hotbar!
        if (client.currentScreen == null && !gui.isBusy()) {
            if (!player.getOffHandStack().isOf(Items.SHIELD)) {
                int hs = motor.findHotbarShield();
                if (hs >= 0) {
                    if (motor.swapHands(hs)) {
                        activeStatus = "equipping shield";
                        return true;
                    }
                } else if (equipAutoCooldownTicks <= 0 && GuiHands.countItem(player, Items.SHIELD) > 0) {
                    equipAutoCooldownTicks = 40;
                    gui.startEquipOffhand(st -> st.isOf(Items.SHIELD));
                    gui.tick();
                    activeStatus = "equipping shield";
                    return true;
                }
            }
            if (equipAutoCooldownTicks <= 0) {
                double backpackWeapon = Motor.bestBackpackWeaponScore(player);
                double hotbarWeapon = Motor.bestHotbarWeaponScore(player);
                if (backpackWeapon >= 6.5 && backpackWeapon > hotbarWeapon + 0.05) {
                    equipAutoCooldownTicks = 40;
                    double targetScore = backpackWeapon;
                    gui.startHotbarSwap(st -> Motor.weaponScore(st) >= targetScore - 0.01);
                    gui.tick();
                    activeStatus = "moving weapon to hotbar";
                    return true;
                }
            }
        }

        return false;
    }

    static boolean needsFood(float health, int foodLevel, boolean recoveringFromFire) {
        return foodLevel < 20 && (recoveringFromFire || health < 16 || FoodRecovery.needed(health, foodLevel));
    }

    /** A pursuit can delay starting a new recipe. Only actual danger interrupts
     * a menu already in use or the accounting for a completed action. */
    static boolean keepMovingBeforeCraft(RetreatCourse course, int tick, Vec3d pos, TaskRunner.TaskKind task,
                                         boolean screenOpen, GuiHands.State state) {
        return task == TaskRunner.TaskKind.CRAFT && !screenOpen && state == GuiHands.State.IDLE
            && course.steering() && !course.canStopForWork(tick, pos);
    }

    private static boolean usingFood(ClientPlayerEntity player) {
        return player.isUsingItem() && Motor.foodScore(player.getActiveItem(), true) > 0;
    }

    // A shooter may age out of active steering before it is safe to stop for food.
    // Use the ordinary, bounded threat memory only to veto a pause on an open line.
    static boolean exposedArcher(BlockPos feet, List<CombatPlanner.ThreatInfo> threats, CombatPlanner.CellProbe probe) {
        for (var t : threats) {
            if (t.occluded() && t.firingLine() && t.rangedDrawing()
                    && !CombatPlanner.breaksSight(feet.getX(), feet.getY(), feet.getZ(), t, probe)) return true;
        }
        return false;
    }

    private boolean safeMealWindow(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats, int remaining) {
        return safeMealWindow(player, threats, remaining, false);
    }

    private boolean safeMealWindow(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats, int remaining,
                                   boolean protectedCorner) {
        if (!protectedCorner && remaining >= 32 && !usingFood(player) && !player.isOnFire()
                && !retreat.quietForBite(lastTickSeen)) return false;
        boolean underFire = exposedArcher || perception.hasIncomingArrow() || retreat.tridentSource() != null
            || pursuit.blaze.bearing(lastTickSeen) != null
            || lastTickSeen - perception.lastAttackTick() <= 6;
        return threats.isEmpty() ? !underFire : CombatPlanner.canFinishBite(player.getX(), combatFloor(player),
            player.getZ(), threats, coverProbe(), remaining, underFire);
    }

    private boolean tickEating(ClientPlayerEntity player, ClientWorld world, boolean recoveringFromFire) {
        int foodLevel = player.getHungerManager().getFoodLevel();
        if (!needsFood(player.getHealth(), foodLevel, recoveringFromFire)) {
            eatingTicks = 0;
            mealSight.reset();
            return false;
        }
        if ((client.currentScreen != null || gui.isBusy()) && eatingTicks == 0
                && !player.isOnFire() && foodLevel > 4) return false;
        int slot = mealSlot(player, foodLevel, false);
        // The authorized use tracks its own debit. Let it issue the bite and
        // confirm the inventory change before considering another serving.
        if (slot >= 0 && foregroundMeal != null && FoodRecovery.target(foregroundMeal).equals(
                Registries.ITEM.getId(player.getInventory().getStack(slot).getItem()).getPath())) return false;
        if (slot < 0) {
            eatingTicks = 0;
            return false;
        }
        if (player.getInventory().getStack(slot).isOf(Items.ROTTEN_FLESH)
                && (!player.isOnGround() || player.isTouchingWater() || player.isOnFire() || player.hurtTime > 0)) return false;
        if (slot >= 9) {
            eatingTicks = 0;
            var item = player.getInventory().getStack(slot).getItem();
            if (!startRecoverySwap(player, st -> st.isOf(item), false)) return false;
            activeStatus = "moving food to hotbar";
            return true;
        }
        closeScreenIfOpen();
        if (player.isUsingItem() && client.interactionManager != null) RangedSkill.interruptUse(player, client.interactionManager);
        player.getInventory().selectedSlot = slot;
        boolean open = client.currentScreen != null;
        boolean ready = !shouldTurnAwayBeforeEating(open,
            !MealSight.clearHit(client.crosshairTarget, world::getBlockState), eatingTicks, player.isUsingItem());
        var step = mealSight.check(lastTickSeen, player.getYaw(), player.getPitch(), open, ready,
            (yaw, pitch) -> MealSight.clear(player, world, yaw, pitch));
        if (step == MealSight.Step.LOOK) {
            var aim = mealSight.aim();
            motor.lookAtAngles(aim.yaw(), aim.pitch(), Motor.LookMode.NORMAL);
        } else {
            // Do not finish a previous turn while waiting for the crosshair or eating.
            motor.clearAim();
        }
        if (step == MealSight.Step.READY) {
            motor.requestHoldUse();
            eatingTicks++;
            activeStatus = "eating food";
        } else {
            eatingTicks = 0;
            if (step == MealSight.Step.RETRY) {
                mealRetryTick = lastTickSeen + 20;
                return false;
            }
            activeStatus = "looking away from workstation to eat";
        }
        return true;
    }

    private int mealSlot(ClientPlayerEntity player, int foodLevel, boolean sheltered) {
        int ready = motor.findHotbarFood(false);
        if (ready >= 0) return ready;
        boolean considerRaw = foodLevel <= 6 || player.getHealth() < 12 && foodLevel < 18;
        boolean canCook = considerRaw && !sheltered && canCookMealSoon(player, lastTickSeen);
        return recoveryFoodSlot(player.getInventory(), player.getHealth(), foodLevel, canCook,
            player.hasStatusEffect(net.minecraft.entity.effect.StatusEffects.HUNGER));
    }

    /** Compare hotbar and backpack before risking Hunger. Offhand and cursor can't be swapped here. */
    static int recoveryFoodSlot(Inventory inventory, float health, int hunger, boolean canCook) {
        return recoveryFoodSlot(inventory, health, hunger, canCook, false);
    }

    static int recoveryFoodSlot(Inventory inventory, float health, int hunger, boolean canCook, boolean hungerEffect) {
        int best = -1;
        int bestScore = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = inventory.getStack(i);
            int score = Motor.foodScore(stack, true);
            if (score > bestScore && ItemUse.canEat(stack, health, hunger, canCook, false, hungerEffect)) {
                bestScore = score;
                best = i;
            }
        }
        return best;
    }

    static boolean hasCookingInput(Inventory inventory) {
        for (int i = 0; i < 36; i++) {
            if (TaskRunner.cookedOf(inventory.getStack(i).getItem()) != null) return true;
        }
        return false;
    }

    boolean canCookMealSoon(ClientPlayerEntity player, int tick) {
        return !player.isOnFire() && foodRecovery.canCookSoon(tick);
    }

    private boolean startRecoverySwap(ClientPlayerEntity player, Predicate<ItemStack> wanted, boolean extinguish) {
        if (!extinguish && !retreat.canStopForWork(lastTickSeen, player.getPos())) return false;
        // GuiHands can only swap backpack stacks, not offhand or cursor contents.
        for (int i = 9; i < 36; i++) {
            if (!wanted.test(player.getInventory().getStack(i))) continue;
            closeScreenIfOpen();
            recoverySwap = extinguish ? gui.startWaterRescueSwap() : gui.startHotbarSwap(wanted);
            if (!recoverySwap && !extinguish) {
                mealRetryTick = lastTickSeen + 20;
                return false;
            }
            gui.tick();
            return true;
        }
        return false;
    }

    /** Pure helper: true when auto-eat must close/turn away instead of holding right-click into a workstation. */
    static boolean shouldTurnAwayBeforeEating(boolean screenOpen, boolean crosshairInteractive,
                                              int eatingTicks, boolean playerUsingItem) {
        return screenOpen || crosshairInteractive || (eatingTicks >= 8 && !playerUsingItem);
    }

    /** True for blocks whose right-click action opens a screen or toggles state instead of eating food. */
    static boolean isInteractiveBlockForUse(BlockState st) {
        if (st == null || st.isAir()) return false;
        var b = st.getBlock();
        return st.isOf(Blocks.FURNACE) || st.isOf(Blocks.BLAST_FURNACE) || st.isOf(Blocks.SMOKER)
            || st.isOf(Blocks.CRAFTING_TABLE) || st.isOf(Blocks.CHEST) || st.isOf(Blocks.TRAPPED_CHEST)
            || st.isOf(Blocks.BARREL) || st.isOf(Blocks.ENDER_CHEST)
            || st.isOf(Blocks.ANVIL) || st.isOf(Blocks.CHIPPED_ANVIL) || st.isOf(Blocks.DAMAGED_ANVIL)
            || st.isOf(Blocks.ENCHANTING_TABLE) || st.isOf(Blocks.BREWING_STAND)
            || st.isOf(Blocks.LOOM) || st.isOf(Blocks.CARTOGRAPHY_TABLE) || st.isOf(Blocks.SMITHING_TABLE)
            || st.isOf(Blocks.GRINDSTONE) || st.isOf(Blocks.STONECUTTER) || st.isOf(Blocks.LECTERN)
            || st.isOf(Blocks.DISPENSER) || st.isOf(Blocks.DROPPER) || st.isOf(Blocks.HOPPER)
            || b instanceof net.minecraft.block.DoorBlock
            || b instanceof net.minecraft.block.TrapdoorBlock
            || b instanceof net.minecraft.block.FenceGateBlock
            || b instanceof net.minecraft.block.BedBlock
            || b instanceof net.minecraft.block.ButtonBlock
            || b instanceof net.minecraft.block.LeverBlock;
    }

    private void trackVitalsAndShield(ClientPlayerEntity player) {
        float hp = player.getHealth();
        if (Float.isFinite(lastTrackedHealth) && hp < lastTrackedHealth - 0.01f && lastTrackedHealth > 0f) {
            damageTaken += (lastTrackedHealth - hp);
        }
        lastTrackedHealth = hp;

        if (player.isBlocking()) {
            shieldBlockingTicks++;
        }

        ItemStack shield = player.getOffHandStack().isOf(Items.SHIELD)
            ? player.getOffHandStack()
            : (player.getMainHandStack().isOf(Items.SHIELD) ? player.getMainHandStack() : ItemStack.EMPTY);
        if (!shield.isEmpty()) {
            int dmg = shield.getDamage();
            if (lastShieldDamage >= 0 && dmg > lastShieldDamage) {
                shieldBlocks++;
            }
            lastShieldDamage = dmg;
        } else {
            lastShieldDamage = -1;
        }
    }

    private boolean tryQuickEquipShield(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats) {
        if (player.getOffHandStack().isOf(Items.SHIELD)) return false;
        int hotbarShield = motor.findHotbarShield();
        if (hotbarShield >= 0 && client.currentScreen == null) {
            if (motor.swapHands(hotbarShield)) {
                return true;
            }
        }
        // If shield is in backpack and nearest threat is still > 7.5m away, equip via inventory screen (and let it finish if > 5.5m)!
        if (hotbarShield < 0 && GuiHands.countItem(player, Items.SHIELD) > 0 && !perception.hasIncomingArrow()
                && !blazeVolleyImminent(threats)) {
            double nearest = Double.POSITIVE_INFINITY;
            for (CombatPlanner.ThreatInfo t : threats) nearest = Math.min(nearest, t.dist());
            if (gui.isEquippingOffhand() && nearest > 5.5) {
                gui.tick();
                return true;
            }
            if (!gui.isBusy() && equipAutoCooldownTicks <= 0 && nearest > 7.5) {
                equipAutoCooldownTicks = 40;
                gui.startEquipOffhand(st -> st.isOf(Items.SHIELD));
                gui.tick();
                return true;
            }
        }
        return false;
    }

    private boolean blazeVolleyImminent(List<CombatPlanner.ThreatInfo> threats) {
        if (pursuit.blaze.bearing(lastTickSeen) != null) return true;
        if (pursuit.blaze.canCommit(lastTickSeen, 12)) return false;
        for (var t : threats) {
            if (t.kind() == CombatPlanner.ThreatKind.BLAZE && t.firingLine() && t.rangedDrawing()) return true;
        }
        return false;
    }

    private boolean canResupply(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats) {
        return player.isOnGround() && !player.isTouchingWater() && !perception.hasIncomingArrow()
            && !blazeVolleyImminent(threats)
            && retreat.tridentSource() == null && (safeMealWindow(player, threats, 10)
                // A swap needs time to open, move the pointer and close.
                // Recheck each tick, but never start at the tail of a reload.
                || pursuit.opening(lastTickSeen, combatSwap && gui.isBusy() ? 0 : 24)
                    && nearestThreatDist(threats) > 5.5 && !exposedArcher);
    }

    private boolean tryCombatResupply(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats,
                                      TaskRunner.Task order, boolean bowOnly) {
        if (equipAutoCooldownTicks > 0 || gui.isBusy() || client.currentScreen != null || !canResupply(player, threats)) {
            return false;
        }
        boolean bow = BlazeVolley.hunting(order) && pursuit.blaze.canCommit(lastTickSeen, 35)
            && (encounter == null || encounter.canShoot(order, encounter.entity(), lastTickSeen,
                GuiHands.countItem(player, Items.ARROW)))
            && player.getHealth() >= 12 && !player.isOnFire() && nearestThreatDist(threats) >= 6
            && combatStance != CombatPlanner.CombatStance.FLEE && combatStance != CombatPlanner.CombatStance.SHELTER
            && motor.findHotbarItem(Items.BOW) < 0 && GuiHands.countItem(player, Items.BOW) > 0
            && GuiHands.countItem(player, Items.ARROW) > 0;
        if (bowOnly && !bow) return false;
        boolean cover = !bow && pursuit.pinned(lastTickSeen) && motor.findHotbarNonFlammableScaffold() < 0
            && player.getInventory().main.stream().anyMatch(RangedCover::material);
        if (cover && (!RangedCover.needsBlocks(threats, Motor.isShieldReady(player), lastEscape.trapped())
                || screenedStep(player, threats) != null)) return false;
        if (!bow && !cover && (Motor.bestHotbarWeaponScore(player) >= 6.5 || Motor.bestBackpackWeaponScore(player) < 6.5)) {
            return false;
        }
        combatSwap = gui.startHotbarSwap(bow ? stack -> stack.isOf(Items.BOW)
            : cover ? RangedCover::material : stack -> Motor.weaponScore(stack) >= 6.5);
        if (!combatSwap) return false;
        equipAutoCooldownTicks = 30;
        gui.tick();
        activeStatus = bow ? "readying bow" : cover ? "readying blocks for cover" : "readying a replacement weapon";
        return true;
    }

    private boolean canLowerGuard(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats) {
        return !perception.hasIncomingArrow() && (pursuit.opening(lastTickSeen)
            || CombatPlanner.firingThreat(threats) == null || !Motor.isShieldReady(player));
    }

    /** The normal melee step can walk right out from under a low roof.
     * Hold only against the one attacker we challenged, while the roof works. */
    private boolean holdEndermanCover(ClientPlayerEntity player, CombatPlanner.ThreatInfo target, int tick) {
        if (combatStance == CombatPlanner.CombatStance.FLEE || combatStance == CombatPlanner.CombatStance.SHELTER
                || player.getHealth() <= 8 || tick - perception.lastAttackTick() <= 8 || player.isOnFire()
                || player.isTouchingWater() || !player.isOnGround() || player.hasVehicle() || player.isUsingItem()
                || client.currentScreen != null || gui.isBusy() || !EndermanHunt.centered(player.getPos())
                || !enderman.guard(target.entityId(), tick, target.occluded(),
                    EndermanHunt.stance(player.getBlockPos(), perception::getObserved, p -> false))) return false;
        if (target.occluded()) {
            activeStatus = "watching for the enderman under cover";
            return true;
        }
        if (!(perception.findVisibleHostileById(target.entityId()) instanceof EndermanEntity mob)) return false;
        if (encounter != null && !encounter.permits(huntOrder, mob, player, perception, tick)) return false;
        double reach = Motor.distanceToBox(player.getEyePos(), mob.getBoundingBox());
        pursuit.observe(mob.getId(), tick, reach, mob.getHealth(), true);
        if (pursuit.stalled(mob.getId(), tick, true)) return false;
        lastAction = CombatPlanner.TacticalAction.FIGHT;
        if (reach <= 3 && player.canInteractWithEntityIn(mob.getBoundingBox(), 0)) {
            if (enderman.strike(player, mob, perception, motor, encounter == null ? null
                    : () -> encounter.permits(huntOrder, mob, player, perception, tick)) && encounter != null)
                encounter.struck();
        } else EndermanHunt.faceBody(motor, mob);
        if (encounter != null) encounter.acting(tick);
        activeStatus = "fighting enderman from low cover";
        return true;
    }

    /** Elective progress against Blazes is tied to the live physical order,
     * not to a danger bearing or a generic permission to counterattack. */
    private boolean pursueBlaze(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> hazards,
                                boolean incoming, int tick) {
        var claim = blazeClaim;
        if (claim == null || !blazePermit.getAsBoolean() || claim.owner != huntOrder || claim.blaze.exhausted(tick)
                || player.isTouchingWater() || player.isOnFire() || player.isInLava()
                || player.hasVehicle() || client.currentScreen != null || gui.isBusy() || tick - perception.lastAttackTick() <= 8
                || player.isUsingItem() && !player.getActiveItem().isOf(Items.SHIELD)
                || !BlazeHunt.equipped(combatStance, player.getHealth(), player.getHungerManager().getFoodLevel(),
                    Motor.bestHotbarWeaponScore(player), Motor.isShieldReady(player))) return false;
        var seen = claim.recent(tick);
        var drop = seen != null && seen.tick() == tick ? seen.position() : null;
        var quarry = hazards.stream().filter(t -> t.kind() == CombatPlanner.ThreatKind.BLAZE && !t.occluded()
            && claim.pursuit.accepts(t.entityId(), tick) && (encounter == null || encounter.allows(huntOrder, t.entityId(), tick)))
            .findFirst().orElse(null);
        if (quarry == null && drop == null) return false;
        LivingEntity mob = quarry == null ? null : perception.findVisibleHostileById(quarry.entityId());
        if (drop == null && (mob == null || !mob.isAlive() || !mob.canHit()
                || encounter != null && !encounter.permits(huntOrder, mob, player, perception, tick))) return false;
        var probe = perception.combatFlowProbe();
        BlockPos feet = RangedCover.groundedFeet(player.getPos(), probe);
        Predicate<BlockPos> safe = at -> !flood.near(at) && Encounter.dry(perception, at)
            && (encounter == null || encounter.acceptsDrop(Vec3d.ofBottomCenter(at)));
        var course = claim.blaze.course;
        var shooter = CombatPlanner.firingThreat(hazards);
        // Finalize a witnessed landing before evaluating an exit from the
        // player's airborne or partially occupied column. Never carry a
        // previous step across a change in quarry, payment or firing line.
        if (encounter == null && drop == null && shooter == quarry && !incoming
                && pursuit.blaze.bearing(tick) == null && !quarry.rangedDrawing()
                && hazards.stream().noneMatch(t -> t != quarry && (t.firingLine() || t.dist() < 10 || t.blastRisk()))) {
            var step = course.continueStep(tick, quarry.entityId(), player.getPos(), player.getVelocity(),
                player.isOnGround(), probe, safe);
            if (step != null) {
                motor.aimAtEntity(mob, false);
                motor.moveRelativeToYaw(step.dx(), step.dz(), false, false);
                activeStatus = "settling the approach to a blaze";
                return true;
            }
        }
        if (!player.isOnGround() || !CombatCourse.exit(feet, BlockPos.ofFloored(drop != null ? drop : mob.getPos()),
                probe, safe)) return false;
        var move = claim.blaze.choose(tick, player.getPos(), player.getYaw(), quarry,
            mob == null ? 0 : mob.getHealth(), mob == null ? Double.POSITIVE_INFINITY
                : Motor.distanceToBox(player.getEyePos(), mob.getBoundingBox()),
            drop, hazards, incoming || pursuit.blaze.bearing(tick) != null, player.isBlocking(),
            probe, safe,
            at -> isSolidWall(perception.getObserved(at)));
        if (move == null) return false;
        safetyMethod = move.action().name().toLowerCase(java.util.Locale.ROOT);
        if (move.action() == BlazeHunt.Action.GUARD && encounter == null && drop == null
                && player.isBlocking() && stepBehindCover(player, hazards, incoming)) return true;
        if (encounter != null) encounter.acting(tick);
        retreat.counter(tick);
        if (drop == null) claim.seeQuarry(mob.getId(), mob.getPos(), tick);
        lastAction = CombatPlanner.TacticalAction.SHIELD_HOLD;
        if (move.action() == BlazeHunt.Action.STRIKE) {
            claim.pursuit.contact(tick);
            boolean sweep = sweepRisk(player, mob);
            int slot = sweep ? CombatWeapon.singleTargetSlot(player.getInventory()) : -1;
            boolean ready = (!sweep || slot >= 0) && player.getAttackCooldownProgress(.5f) >= .96f
                && player.canInteractWithEntityIn(mob.getBoundingBox(), 0)
                && client.crosshairTarget instanceof EntityHitResult hit && hit.getEntity() == mob;
            if (ready && client.interactionManager != null) {
                if (player.isUsingItem()) RangedSkill.interruptUse(player, client.interactionManager);
                if (slot >= 0) player.getInventory().selectedSlot = slot;
                else motor.selectBestWeapon();
                if (motor.attackEntity(mob, .96f, false, () -> blazePermit.getAsBoolean() && !perception.hasIncomingArrow()
                        && perception.findVisibleHostileById(mob.getId()) == mob && claim.owner == huntOrder
                        && (encounter == null || encounter.permits(huntOrder, mob, player, perception, tick)))) {
                    if (encounter != null) encounter.struck();
                    lastAction = CombatPlanner.TacticalAction.FIGHT;
                    activeStatus = "striking a blaze between volleys";
                    return true;
                }
            }
            raiseShield(player, mob.getEyePos());
            motor.aimAtEntity(mob, false);
            activeStatus = "lining up a guarded blaze strike";
            return true;
        }
        if (move.action() == BlazeHunt.Action.ADVANCE) {
            motor.aimAtEntity(mob, false);
            lastAction = CombatPlanner.TacticalAction.RUSH;
            activeStatus = "closing on a blaze between volleys";
        } else {
            if (shooter == null) return false;
            raiseShield(player, CombatCourse.guard(player.getPos(), shooter, hazards, incoming ? firingLine() : null));
            if (move.step() != null) lastAction = CombatPlanner.TacticalAction.SHIELD_ADVANCE;
            activeStatus = drop != null ? "guarding a blaze rod pickup"
                : move.step() == null ? "blocking the blaze volley" : "approaching a blaze behind the shield";
        }
        if (move.step() != null) {
            if (encounter == null && drop == null)
                course.advance(tick, quarry.entityId(), player.getPos(), move.step(), probe);
            motor.moveRelativeToYaw(move.step().dx(), move.step().dz(), false, move.step().jump());
        }
        return true;
    }

    private boolean canContinueAttack(ClientPlayerEntity player, TaskRunner.Task order,
                                      List<CombatPlanner.ThreatInfo> contacts, int tick, boolean fleeing) {
        if (order == null || contacts.size() != 1 || player.isTouchingWater() || !player.isOnGround()
                || player.isOnFire() || tick - perception.lastAttackTick() <= 8
                || combatStance == CombatPlanner.CombatStance.FLEE || combatStance == CombatPlanner.CombatStance.SHELTER) {
            return false;
        }
        var target = contacts.getFirst();
        if (encounter != null && !encounter.allows(order, target.entityId(), tick)) return false;
        boolean huntShot = BlazeVolley.hunting(order);
        boolean ranged = order.kind() == TaskRunner.TaskKind.ENGAGE || huntShot;
        if ((!ranged && order.kind() != TaskRunner.TaskKind.HUNT_ENTITY) || target.occluded()) return false;
        if (target.kind() == CombatPlanner.ThreatKind.BLAZE) {
            int drawn = player.getActiveItem().isOf(Items.BOW) ? player.getItemUseTime() : 0;
            if (!pursuit.blaze.canDraw(tick, target, drawn, huntShot)) return false;
            // A hunt falls back to shield and melee on missing ammunition. Do not
            // return it to ordinary ground pursuit of a flying target.
            if (huntShot) {
                int slot = motor.findHotbarItem(Items.BOW);
                if (slot < 0 || gui.isBusy() || client.currentScreen != null
                        || player.getProjectileType(player.getInventory().getStack(slot)).isEmpty()) return false;
                if (encounter != null && !encounter.canShoot(order, target.entityId(), tick,
                        GuiHands.countItem(player, Items.ARROW))) return false;
            }
        }
        var live = perception.findVisibleHostileById(target.entityId());
        if (live == null || !Registries.ENTITY_TYPE.getId(live.getType()).getPath().equals(FoodRecovery.target(order))
                || chargedCrossbow(live) || !ranged && Motor.bestHotbarWeaponScore(player) < 6.5) return false;
        boolean dragon = live.getType() == net.minecraft.entity.EntityType.ENDER_DRAGON;
        boolean regrouped = ranged && pursuit.isolated(tick) && !target.rangedDrawing()
            && tick - perception.lastAttackTick() > 30 && player.getHealth() >= 16;
        if (!attackAllowed(target, ranged, player.getHealth(), fleeing && !regrouped, pursuit.opening(tick), dragon)) return false;
        return pursuit.attackWindow(tick, target, live.getHealth(), ranged);
    }

    static boolean attackAllowed(CombatPlanner.ThreatInfo target, boolean ranged, float hp,
                                 boolean fleeing, boolean opening, boolean dragon) {
        if (hp < 12 || target.occluded() || target.blastRisk() || target.tridentRisk()) return false;
        if (target.kind().isRanged() && !opening && (target.rangedDrawing() || !ranged)) return false;
        // Only the explicit skill can hit an exposed part of a perched dragon.
        if (dragon) return ranged && !fleeing;
        if (ranged) return target.dist() >= 5 && (!fleeing || opening);
        return !fleeing && target.dist() > 3.2 && target.kind() != CombatPlanner.ThreatKind.CREEPER;
    }

    /** A calm sighting is not the same as a live attack lane, even underground. */
    static boolean shouldPreemptForThreat(
        CombatPlanner.ThreatInfo t,
        boolean openOutdoors,
        boolean recentlyHurt,
        float health
    ) {
        if (t == null) return false;
        double d = t.dist();
        if (t.blastRisk() || t.tridentRisk()) return true;
        if (t.occluded()) {
            if (staleGuard(t)) return false;
            return t.memoryAgeTicks() <= 12 && d <= (t.kind().isRanged() && t.rangedDrawing() ? 9 : 4.5);
        }
        if (t.kind() == CombatPlanner.ThreatKind.CREEPER) return d <= 6 || (t.primed() && d <= 7.5);
        if (t.kind() == CombatPlanner.ThreatKind.BLAZE && t.rangedDrawing()) return t.firingLine();
        if (t.kind().isRanged()) return d <= (t.rangedDrawing() ? 18 : recentlyHurt ? 16 : 10);
        double limit = t.kind().isFast() ? 8.5 : openOutdoors ? 6.5 : 7;
        return d <= limit + (health < 12 || recentlyHurt ? 1.5 : 0);
    }

    private static boolean staleGuard(CombatPlanner.ThreatInfo t) {
        return !t.blastRisk() && !t.tridentRisk()
            && t.memoryAgeTicks() > (t.kind() == CombatPlanner.ThreatKind.CREEPER ? 8 : 24);
    }

    static double nearestThreatDist(List<CombatPlanner.ThreatInfo> threats) {
        double best = Double.POSITIVE_INFINITY;
        if (threats == null) return best;
        for (CombatPlanner.ThreatInfo t : threats) {
            if (t != null && t.dist() < best) best = t.dist();
        }
        return best;
    }

    /** A lost sight line is not confirmed separation. The flight lease still expires without fresh contact. */
    static boolean shouldHoldFleeHysteresis(int currentTick, int fleeLatchUntilTick, double nearestThreatDist) {
        return currentTick < fleeLatchUntilTick && (nearestThreatDist < 20.0 || nearestThreatDist == Double.POSITIVE_INFINITY);
    }

    /** Keep the wider hazard set intact for eating and digging. Only actionable
     * contacts can steer the escape, count as crossfire or take the crosshair. */
    static List<CombatPlanner.ThreatInfo> combatContacts(List<CombatPlanner.ThreatInfo> threats,
            int x, int y, int z, boolean openOutdoors, boolean recentlyHurt, float health, CombatPlanner.CellProbe probe,
            boolean huntingBlaze) {
        return combatContacts(threats, x, y, z, openOutdoors, recentlyHurt, health, probe, huntingBlaze, -1);
    }

    static List<CombatPlanner.ThreatInfo> combatContacts(List<CombatPlanner.ThreatInfo> threats,
            int x, int y, int z, boolean openOutdoors, boolean recentlyHurt, float health, CombatPlanner.CellProbe probe,
            boolean huntingBlaze, int quarry) {
        var contacts = combatContacts(threats, x, y, z, openOutdoors, recentlyHurt, health, probe);
        if (huntingBlaze && contacts.isEmpty()) {
            // Perception returns sightings nearest first. Distant idle neighbors
            // are not crossfire and an order never displaces a real attacker.
            for (var t : threats) {
                if ((quarry == -1 || quarry == t.entityId()) && !t.occluded()
                        && t.kind() == CombatPlanner.ThreatKind.BLAZE && t.firingLine()) return List.of(t);
            }
        }
        return contacts;
    }

    static List<CombatPlanner.ThreatInfo> combatContacts(List<CombatPlanner.ThreatInfo> threats,
            int x, int y, int z, boolean openOutdoors, boolean recentlyHurt, float health, CombatPlanner.CellProbe probe) {
        List<CombatPlanner.ThreatInfo> contacts = null;
        for (int i = 0; i < threats.size(); i++) {
            var t = threats.get(i);
            if (!shouldPreemptForThreat(t, openOutdoors, recentlyHurt, health)
                    || t.occluded() && !t.blastRisk() && !t.tridentRisk() && CombatPlanner.breaksSight(x, y, z, t, probe)) {
                if (contacts == null) {
                    contacts = new ArrayList<>(threats.size() - 1);
                    for (int j = 0; j < i; j++) contacts.add(threats.get(j));
                }
            } else if (contacts != null) {
                contacts.add(t);
            }
        }
        return contacts == null ? threats : contacts;
    }

    private boolean giveBearSpace(ClientPlayerEntity player, Vec3d warning) {
        var step = bearBackstep(player.getPos(), player.getYaw(), warning, perception.combatFlowProbe());
        boolean shield = Motor.hasShieldEquipped(player) && Motor.isShieldReady(player);
        if (step == null && !shield) return false;
        closeScreenIfOpen();
        if (player.getActiveItem().isOf(Items.BOW) && client.interactionManager != null) {
            RangedSkill.interruptUse(player, client.interactionManager);
        }
        if (shield) raiseShield(player, warning);
        if (step != null) takeCombatStep(player, step, false);
        activeStatus = "giving a warning bear space";
        return true;
    }

    static CombatPlanner.Approach bearBackstep(Vec3d pos, float yaw, Vec3d warning, CombatPlanner.CellProbe probe) {
        var away = pos.subtract(warning);
        int y = (int) Math.floor(pos.y);
        var lane = CombatPlanner.evaluateEscapeBearings(pos.x, y, pos.z, List.of(), probe, null, yaw, away.x, away.z);
        // Before combat the player may only have seen one safe tread.
        // Ask the normal key and footing checks for a single step away.
        if (lane.trapped() && away.horizontalLengthSquared() > .001) {
            double length = away.horizontalLength();
            lane = new CombatPlanner.EscapeAssessment(away.x / length, away.z / length, -100, 0, true);
        }
        var step = CombatPlanner.escapeInput(pos.x, y, pos.z, yaw, lane, List.of(), probe);
        return step != null && step.dx() * away.x + step.dz() * away.z > 0 ? step : null;
    }

    /** Compute a soft horizontal repulsion vector away from ambient outdoor hostiles (7.5-15m) so navigation skirts them cleanly. */
    Vec3d softHostileRepulsion(ClientPlayerEntity player) {
        if (player == null) return Vec3d.ZERO;
        double rx = 0.0, rz = 0.0;
        for (LivingEntity h : perception.visibleHostiles()) {
            if (h == null || !h.isAlive()) continue;
            double dx = player.getX() - h.getX();
            double dz = player.getZ() - h.getZ();
            double dist = Math.hypot(dx, dz);
            if (dist > 0.25 && dist <= 15.0) {
                double weight = (15.0 - dist) / 15.0;
                rx += (dx / dist) * weight;
                rz += (dz / dist) * weight;
            }
        }
        for (var pair : perception.bears.families()) {
            var gap = player.getPos().subtract(pair.adult());
            if (Math.abs(gap.y) > 5 || gap.horizontalLengthSquared() > 15 * 15) continue;
            double distance = Math.max(.25, gap.horizontalLength());
            rx += gap.x / distance;
            rz += gap.z / distance;
        }
        double len = Math.hypot(rx, rz);
        return len > 1e-3 ? new Vec3d(rx / len, 0.0, rz / len) : Vec3d.ZERO;
    }

    // ===================== COMBAT ENGINE =====================

    private int combatFloor(ClientPlayerEntity player) {
        return player.isOnGround() && !player.isTouchingWater()
            ? RangedCover.groundedFeet(player.getPos(), perception.combatFlowProbe()).getY() : player.getBlockY();
    }

    private void handleHostileEncounter(
        ClientPlayerEntity player,
        ClientWorld world,
        List<CombatPlanner.ThreatInfo> hazards,
        List<CombatPlanner.ThreatInfo> threats,
        CombatPlanner.ThreatInfo primary,
        boolean incomingArrow,
        int currentTick,
        boolean fleeLatched
    ) {
        Vec3d velocity = incomingArrow ? incomingShot.getVelocity() : Vec3d.ZERO;
        lastEscape = CombatPlanner.evaluateEscapeBearings(
            player.getX(), combatFloor(player), player.getZ(), threats, perception.combatFlowProbe(),
            fleeLatched || retreat.tridentSource() != null ? retreat : null, player.getYaw(), velocity.x, velocity.z
        );
        if (fleeLatched && lastEscape.trapped() && primary != null && primary.blastRisk()) {
            // A failed course must not blacklist every fresh escape from a new blast.
            retreat.release(currentTick);
            lastEscape = CombatPlanner.evaluateEscapeBearings(player.getX(), combatFloor(player), player.getZ(),
                threats, perception.combatFlowProbe());
        }

        boolean hasShield = Motor.hasShieldEquipped(player);
        boolean shieldReady = Motor.isShieldReady(player);
        int shelterBlocks = Motor.countShelterBlocks(player);
        boolean hasDigTool = Motor.hasDigTool(player);
        boolean hasFood = GuiHands.countEdibleFood(player, true) > 0;

        CombatPlanner.CombatContext ctx = new CombatPlanner.CombatContext(
            player.getHealth(),
            player.getMaxHealth(),
            player.getHungerManager().getFoodLevel(),
            hasFood,
            Motor.bestHotbarWeaponScore(player),
            hasShield,
            shieldReady,
            player.getArmor(),
            shelterBlocks,
            hasDigTool,
            lastEscape.trapped(),
            lastEscape.bestScore(),
            combatStance,
            threats,
            incomingArrow
        );

        boolean counter = (retreat.sustained(currentTick, 24) || pursuit.pinned(currentTick))
            && primary != null && pursuit.isolated(currentTick)
            && pursuit.canCounter(primary.entityId(), currentTick)
            && (retreat.guardSource(currentTick) == null || pursuit.opening(currentTick))
            && !retreat.seekingBank() && player.isOnGround()
            && !player.isTouchingWater() && currentTick - perception.lastAttackTick() > 8;
        var action = CombatPlanner.decideAction(ctx, fleeLatched, retreat.tridentSource() != null, primary, counter);
        if (action == CombatPlanner.TacticalAction.EMERGENCY_SHELTER && !canLowerGuard(player, threats)) {
            action = CombatPlanner.TacticalAction.FLEE;
        }
        if (action == CombatPlanner.TacticalAction.FLEE && retreat.sustained(currentTick, 100)
                && !incomingArrow && shelterBlocks > 0 && shelterCooldownTicks == 0 && CombatPlanner.canTakeRefuge(hazards)) {
            action = CombatPlanner.TacticalAction.EMERGENCY_SHELTER;
        }
        boolean mealOpportunity = action == CombatPlanner.TacticalAction.RETREAT_EAT
            || (action == CombatPlanner.TacticalAction.EMERGENCY_SHELTER && (primary == null || primary.occluded()))
            || (action == CombatPlanner.TacticalAction.FLEE && retreat.canRecover(currentTick));
        if (mealOpportunity && hasFood && currentTick >= mealRetryTick && safeMealWindow(player, hazards, 32)
                && tickEating(player, world, false)) {
            retreat.pause(currentTick);
            lastAction = CombatPlanner.TacticalAction.RETREAT_EAT;
            return;
        }
        if (action == CombatPlanner.TacticalAction.EMERGENCY_SHELTER && retreat.displaced()
                && !hasFood && !incomingArrow && (primary == null || primary.occluded())) {
            action = CombatPlanner.TacticalAction.FLEE;
        }
        LivingEntity liveTarget = primary == null ? null : perception.findVisibleHostileById(primary.entityId());
        if (liveTarget instanceof PolarBearEntity) action = PolarBearSafety.defend(ctx, action);
        if (action != CombatPlanner.TacticalAction.EVADE_TRIDENT && liveTarget != null
                && primary.kind() != CombatPlanner.ThreatKind.CREEPER) {
            int id = primary.entityId();
            double range = Motor.distanceToBox(player.getEyePos(), liveTarget.getBoundingBox());
            if (fleeLatched && action == CombatPlanner.TacticalAction.FIGHT && range > 2.95
                    && CombatPlanner.counterApproach(player.getX(), combatFloor(player), player.getZ(), player.getYaw(),
                        primary, perception.combatFlowProbe(), false, strafeSign) == null) {
                pursuit.failedApproach(id, currentTick);
                action = CombatPlanner.TacticalAction.FLEE;
            }
            boolean closing = action == CombatPlanner.TacticalAction.RUSH || action == CombatPlanner.TacticalAction.SHIELD_ADVANCE;
            if (closing && (!pursuit.canCounter(id, currentTick) || player.isTouchingWater()
                    || primary.kind() == CombatPlanner.ThreatKind.BLAZE && player.isOnFire()
                    || retreat.seekingBank() && !player.isOnGround())) {
                action = CombatPlanner.TacticalAction.FLEE;
                closing = false;
            }
            // Seeing an archer while swimming away isn't a failed melee chase.
            if (closing || action == CombatPlanner.TacticalAction.FIGHT) {
                pursuit.observe(id, currentTick, range, liveTarget.getHealth(), player.isOnGround());
            }
            if (primary.kind().isRanged() && closing && range <= 2.95) action = CombatPlanner.TacticalAction.FIGHT;
            boolean stalled = pursuit.stalled(id, currentTick, hasShield && shieldReady);
            if ((closing || action == CombatPlanner.TacticalAction.FIGHT)
                    && (stalled || threats.size() > 1 && pursuit.packStalled(currentTick))) {
                if (!primary.kind().isRanged() && range > 2.95 && stalled) {
                    pursuit.retire(id, currentTick);
                    if (threats.size() == 1 && !incomingArrow) {
                        lastAction = CombatPlanner.TacticalAction.FLEE;
                        activeStatus = "leaving unreachable " + primary.kind().wireName();
                        return;
                    }
                }
                pursuit.failedApproach(id, currentTick);
                action = CombatPlanner.TacticalAction.FLEE;
            }
        }
        lastAction = action;
        safetyMethod = action.name().toLowerCase(java.util.Locale.ROOT);

        switch (action) {
            case EVADE_TRIDENT -> executeTridentRetreat(player, threats, hasShield && shieldReady, incomingArrow);
            case EMERGENCY_SHELTER -> {
                beginShelter(player, world, hazards);
                if (shelterState != ShelterState.NONE && tickShelter(player, world, currentTick, hazards)) {
                    return;
                }
                executeFlee(player, threats, hasShield && shieldReady, incomingArrow);
            }
            case CREEPER_BLOCK -> {
                executeCreeperBlock(player, primary, liveTarget, threats);
            }
            case CREEPER_KITE -> {
                executeCreeperKite(player, primary, liveTarget, threats);
            }
            case RETREAT_EAT -> {
                executeRetreatEat(player, world, threats, hasShield && shieldReady, incomingArrow);
            }
            case FLEE -> {
                executeFlee(player, threats, hasShield && shieldReady, incomingArrow);
            }
            case SHIELD_HOLD -> {
                if (fleeLatched || underPressure || primary == null) {
                    executeFlee(player, threats, true, incomingArrow);
                } else if (!escapeToBank(player, threats, primary, true, incomingArrow)) {
                    executeShieldHold(player, primary, threats, incomingArrow);
                }
            }
            case RUSH, SHIELD_ADVANCE -> {
                executeApproach(player, primary, liveTarget, threats, action == CombatPlanner.TacticalAction.SHIELD_ADVANCE);
            }
            case CAUTIOUS_PEEK -> {
                executeCautiousPeek(player, primary, hasShield && shieldReady);
            }
            case FIGHT -> {
                if (fleeLatched) retreat.counter(currentTick);
                executeMeleeFight(player, primary, liveTarget, threats, hasShield && shieldReady);
            }
        }
    }

    private void executeCreeperBlock(ClientPlayerEntity player, CombatPlanner.ThreatInfo primary, LivingEntity liveTarget,
                                     List<CombatPlanner.ThreatInfo> threats) {
        Vec3d source = liveTarget != null ? liveTarget.getEyePos() : new Vec3d(primary.x(), primary.y() + 0.9, primary.z());
        retreat.guard(lastTickSeen, source);
        raiseShield(player, source);
        if (!lastEscape.trapped() && !primary.primed()) {
            followRetreat(player, threats, false);
            moveAlongEscape(player, threats, true);
        } else {
            retreat.pause(lastTickSeen);
            motor.requestSneak();
        }
        activeStatus = "blocking creeper blast with shield";
    }

    private void executeCreeperKite(
        ClientPlayerEntity player,
        CombatPlanner.ThreatInfo primary,
        LivingEntity liveTarget,
        List<CombatPlanner.ThreatInfo> threats
    ) {
        if (liveTarget == null || primary == null) {
            executeFlee(player, threats, Motor.hasShieldEquipped(player) && Motor.isShieldReady(player), false);
            return;
        }
        double dist = primary.dist();
        if (creeperRetreatTicks <= 0) {
            // Crisp sprint-knockback strike, then IMMEDIATELY sprint outside blast radius!
            motor.selectBestWeapon();
            motor.aimAtEntity(liveTarget, true);
            if (dist > 2.65) {
                double dx = liveTarget.getX() - player.getX();
                double dz = liveTarget.getZ() - player.getZ();
                double len = Math.max(1e-4, Math.hypot(dx, dz));
                if (isSafeCombatStep(player, dx / len, dz / len, threats, liveTarget.getId())) {
                    motor.moveRelativeToYaw(dx, dz, true, false);
                }
            }
            if (motor.attackEntity(liveTarget, 0.85f, true)) {
                creeperRetreatTicks = 28;
            }
            activeStatus = "sprint-kiting creeper";
            return;
        }

        executeFlee(player, threats, Motor.hasShieldEquipped(player) && Motor.isShieldReady(player), false);
    }

    private void executeTridentRetreat(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats,
                                        boolean shieldUsable, boolean incoming) {
        Vec3d source = retreat.tridentSource();
        if (!lastEscape.trapped()) {
            if (shieldUsable) raiseShield(player, source);
            followRetreat(player, threats, incoming);
            moveAlongEscape(player, threats, shieldUsable);
            activeStatus = shieldUsable ? "guarding against trident fire" : "leaving the trident firing line";
            return;
        }
        if (player.isTouchingWater() || retreat.seekingBank()) {
            if (escapeToBank(player, threats, CombatPlanner.tridentThreat(threats), shieldUsable, incoming)) return;
            if (player.isTouchingWater()) {
                if (shieldUsable) raiseShield(player, source);
                motor.requestJump();
                activeStatus = "staying afloat under trident fire";
                return;
            }
        }
        if (!player.isOnGround()) {
            if (shieldUsable) raiseShield(player, source);
            steerLanding(player);
            activeStatus = "landing under trident fire";
            return;
        }
        // A one-step lateral escape can reveal the next landing even when
        // there is no long course. Keep failed headings across volleys.
        var step = CombatPlanner.escapeStep(player.getX(), combatFloor(player), player.getZ(), player.getYaw(),
            threats, perception.combatFlowProbe(), retreat, true);
        if (step != null) {
            lastEscape = step;
            if (shieldUsable) raiseShield(player, source);
            followRetreat(player, threats, incoming);
            moveAlongEscape(player, threats, shieldUsable);
            activeStatus = "sidestepping trident fire";
            return;
        }
        // A projectile bearing remains useful even after the thrower disappears.
        // A ready shield may be lowered briefly only after a witnessed volley.
        if ((!shieldUsable || !incoming && retreat.betweenThrows(lastTickSeen))
                && improviseCover(player, source, shieldUsable)) {
            retreat.pause(lastTickSeen);
            return;
        }
        if (shieldUsable) raiseShield(player, source);
        else motor.faceDirectionCoarse(source, 12);
        activeStatus = shieldUsable ? "guarding against trident fire" : "watching the blocked firing line";
    }

    private boolean improviseCover(ClientPlayerEntity player, Vec3d source, boolean shieldUsable) {
        if (placeCover(player, client.world, source, false, "trident fire")) return true;
        if (shieldUsable) return false;
        BlockPos feet = player.getBlockPos();
        BlockPos wall = RangedCover.wall(feet, source);
        if (isSolidWall(perception.getObserved(wall)) && isSolidWall(perception.getObserved(wall.up()))) return false;
        if (clearFiringLaneExit(player, source.x, source.z)) return true;
        return motor.findHotbarShelterBlock() >= 0 && clearObstruction(
            RangedCover.recess(feet, source, perception.combatFlowProbe()));
    }

    private void executeFlee(
        ClientPlayerEntity player,
        List<CombatPlanner.ThreatInfo> threats,
        boolean shieldUsable,
        boolean incomingArrow
    ) {
        var primary = CombatPlanner.pickPrimaryThreat(threats);
        boolean blast = primary != null && primary.blastRisk();
        if (blast && lastEscape.trapped()) {
            // A single obstruction between feet and fuse can help even when there
            // isn't time to enclose a shelter. Never turn down to dig a shaft.
            if (shieldUsable) {
                executeCreeperBlock(player, primary, perception.findVisibleHostileById(primary.entityId()), threats);
            } else if (!placeCover(player, client.world, primary)) {
                var target = perception.findVisibleHostileById(primary.entityId());
                if (target != null && primary.dist() <= 3.2) {
                    // No safe step, shield or placement face. Try knockback without closing.
                    motor.selectBestWeapon();
                    motor.attackEntity(target, 0.8f, true);
                    activeStatus = "knocking back a cornering creeper";
                } else {
                    motor.faceDirectionCoarse(new Vec3d(primary.x(), primary.y() + 0.9, primary.z()), 18);
                    activeStatus = "guarding the blast direction";
                }
            }
            return;
        }
        if (!blast && escapeToBank(player, threats, primary, shieldUsable, incomingArrow)) return;
        var shooter = CombatPlanner.firingThreat(threats);
        boolean opening = pursuit.opening(lastTickSeen) || !incomingArrow && allReloading(threats);
        boolean pinned = pursuit.pinned(lastTickSeen);
        if (shieldUsable && !blast && retreat.tridentSource() == null && shooter != null
                && shooter.kind() == CombatPlanner.ThreatKind.SKELETON && player.isOnGround()
                && !player.isTouchingWater() && !player.hasVehicle()
                && recoverShieldFooting(player, threats, shooter, incomingArrow)) return;
        // Keep moving through the reload instead of dropping the shield for
        // a wall when a short, witnessed step already screens the firing line.
        if (!blast && shooter != null && (!shieldUsable || lastEscape.trapped() || underPressure
                || shooter.kind() == CombatPlanner.ThreatKind.BLAZE)
                && retreat.tridentSource() == null
                && player.isOnGround() && !player.isTouchingWater() && !player.hasVehicle()) {
            if (stepBehindCover(player, threats, incomingArrow)) return;
        }
        if (shieldUsable && !incomingArrow && shooter == null && !blast && retreat.tridentSource() == null
                && !lastEscape.trapped() && meleeGuard.underAttack(lastTickSeen, primary)) {
            // A close pursuer can overtake a walking retreat. A single
            // counter after contact may create room. Never advance for it.
            boolean counter = false;
            if (meleeGuard.canAnswer(lastTickSeen, primary) && player.isOnGround()
                    && client.crosshairTarget instanceof EntityHitResult hit
                    && hit.getEntity() instanceof LivingEntity mob && mob.getId() == primary.entityId()
                    && mob.isAlive() && !mob.isBlocking() && client.interactionManager != null
                    && player.getAttackCooldownProgress(.5f) >= .9f
                    && Motor.distanceToBox(player.getEyePos(), mob.getBoundingBox()) <= 2.95
                    && !sweepRisk(player, mob)) {
                if (player.isUsingItem()) RangedSkill.interruptUse(player, client.interactionManager);
                motor.selectBestWeapon();
                counter = motor.attackEntity(mob, .9f, false);
                if (counter) meleeGuard.answered();
            }
            Vec3d source = new Vec3d(primary.x(), primary.y() + 1.1, primary.z());
            if (!counter) raiseShield(player, source);
            followRetreat(player, threats, false);
            moveAlongEscape(player, threats, true);
            activeStatus = counter ? "knocking back a close pursuer" : "covering a melee retreat";
            return;
        }
        if (!blast && shieldUsable && !opening) {
            Vec3d flight = null;
            if (incomingArrow) {
                Vec3d v = incomingShot.getVelocity();
                if (lastEscape.trapped() && shooter == null || CombatPlanner.turnForShot(incomingShot.getX() - player.getX(),
                        incomingShot.getZ() - player.getZ(), v.x, v.z, player.getYaw())) flight = firingLine();
            }
            if (flight != null || shooter != null) {
                var focus = primary != null && primary.dist() < 3.2 ? primary : shooter;
                retreat.guardLine(lastTickSeen, player.getPos(), focus, threats, flight);
            } else if (lastTickSeen == perception.lastAttackTick() && primary != null && !primary.occluded()
                    && primary.dist() <= 3.8) {
                retreat.guard(lastTickSeen, new Vec3d(primary.x(), primary.y() + 1.1, primary.z()));
            }
        }
        Vec3d guard = shieldUsable && !blast && !opening ? retreat.guardSource(lastTickSeen) : null;
        if (guard != null && underPressure && shooter != null && !blast && retreat.tridentSource() == null
                && shieldBreakout(player, threats, shooter, guard, incomingArrow)) return;
        if (guard != null && !lastEscape.trapped()) {
            raiseShield(player, guard);
            followRetreat(player, threats, incomingArrow);
            moveAlongEscape(player, threats, true);
            activeStatus = "guarding the firing line during retreat";
            return;
        }
        if ((pinned || retreat.sustained(lastTickSeen, 80)) && shooter != null && !blast && !incomingArrow
                && (opening || !shieldUsable) && nearestThreatDist(threats) > (pinned ? 3.8 : 6)
                && placeCover(player, client.world, shooter)) {
            retreat.pause(lastTickSeen);
            return;
        }
        if (!blast && (lastEscape.trapped() || lastTickSeen < blockedFightLatchUntilTick)) {
            LivingEntity liveTarget = primary == null ? null : perception.findVisibleHostileById(primary.entityId());
            double reach = liveTarget == null ? Double.POSITIVE_INFINITY
                : Motor.distanceToBox(player.getEyePos(), liveTarget.getBoundingBox());
            if (shouldFightInsteadOfBlockedFlee(true, liveTarget != null, reach,
                    primary != null && primary.creeperSwelling())) {
                if (lastEscape.trapped()) blockedFightLatchUntilTick = Math.max(blockedFightLatchUntilTick, lastTickSeen + 18);
                retreat.pause(lastTickSeen);
                executeMeleeFight(player, primary, liveTarget, threats, shieldUsable);
                return;
            }
        }
        if (lastEscape.trapped()) {
            if (!player.isOnGround() && !player.isTouchingWater()) {
                if (guard != null) raiseShield(player, guard);
                steerLanding(player);
                activeStatus = "landing during retreat";
                return;
            }
            if (guard == null && incomingArrow && player.isOnGround() && !player.isTouchingWater()) {
                var dodge = dodgeShot(player, null, threats);
                if (dodge != null) {
                    motor.clearAim();
                    takeCombatStep(player, dodge, false);
                    activeStatus = "dodging a shot at a blocked exit";
                    return;
                }
            }
            boolean lost = primary == null || primary.occluded();
            if (lost && guard == null && retreat.inspectFloor()) {
                float bearing = (float) Math.toDegrees(Math.atan2(-retreat.dirX(), retreat.dirZ()));
                motor.lookAtAngles(bearing, 32f, Motor.LookMode.NORMAL);
                activeStatus = "checking retreat footing";
                return;
            }
            if (lost && guard == null && !incomingArrow) retreat.release(lastTickSeen);
            if (retreat.handingOff(lastTickSeen) && lost && guard == null && !incomingArrow) {
                activeStatus = "leaving pursuit behind";
                return;
            }
            if (guard == null && !incomingArrow && primary != null && !primary.occluded() && primary.kind().isRanged()
                    && placeCover(player, client.world, primary)) return;
            if (guard == null && primary != null && !primary.occluded() && (player.getHealth() < 14 || pinned)
                    && shelterCooldownTicks == 0 && Motor.countShelterBlocks(player) > 0) {
                beginShelter(player, client.world, filterReachableThreats(perception.activeThreats(player), lastTickSeen));
                if (shelterState != ShelterState.NONE) {
                    activeStatus = "sealing shelter after blocked retreat";
                    return;
                }
            }
            if (guard == null && !incomingArrow && primary != null && !primary.kind().isRanged()
                    && resolveStandoff(player, primary)) return;
            // A single tread may expose a route around the corner. Don't count it
            // as a clear runway or turn back across the same strip every tick.
            var step = CombatPlanner.escapeStep(player.getX(), combatFloor(player), player.getZ(),
                player.getYaw(), threats, perception.combatFlowProbe(), retreat, pinned);
            if (step != null && primary != null && standoff.failedStep(lastTickSeen, player.getPos(), step, primary)) step = null;
            if (guard != null) {
                raiseShield(player, guard);
                activeStatus = "guarding a blocked exit";
            }
            if (step != null) {
                lastEscape = step;
                followRetreat(player, threats, incomingArrow);
                moveAlongEscape(player, threats, guard != null);
                activeStatus = "sidestepping a blocked retreat";
            } else if (guard == null) {
                if (shooter != null && shooter.dist() > 5 && (pinned && opening || !shieldUsable && player.getHealth() <= 6)
                        && clearFiringLaneExit(player, shooter.x(), shooter.z())) return;
                if (standoff.waiting(lastTickSeen)) {
                    motor.clearAim();
                    activeStatus = "guarding a blocked approach with no safe exit";
                    return;
                }
                float yaw = retreat.steering() ? retreat.travelYaw(lastTickSeen, player.getYaw(), false) : player.getYaw();
                motor.lookAtAngles(yaw, 28, Motor.LookMode.NORMAL);
                activeStatus = "checking for a way out";
            }
            return;
        }
        followRetreat(player, threats, incomingArrow);
        moveAlongEscape(player, threats, false);
        activeStatus = "retreating from hostile";
    }

    private boolean recoverShieldFooting(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats,
                                          CombatPlanner.ThreatInfo shooter, boolean incoming) {
        boolean opening = !incoming && pursuit.opening(lastTickSeen, 8);
        var step = breakout.recoverEdge(lastTickSeen, player.getPos(), player.getYaw(), threats,
            coverProbe(), lastEscape.trapped(), opening);
        if (step == null) return false;
        retreat.guardLine(lastTickSeen, player.getPos(), shooter, threats, incoming ? firingLine() : null);
        Vec3d source = retreat.guardSource(lastTickSeen);
        if (opening) {
            if (player.isUsingItem() && client.interactionManager != null)
                RangedSkill.interruptUse(player, client.interactionManager);
            motor.faceDirectionCoarse(source, 12);
        } else raiseShield(player, source);
        lastEscape = new CombatPlanner.EscapeAssessment(step.dx(), step.dz(), 1, 1, true);
        // Shield plus sneak is slower than the retreat course's walking threshold.
        if (!step.jump()) retreat.pause(lastTickSeen);
        followRetreat(player, threats, incoming);
        if (step.jump()) takeCombatStep(player, step, false);
        else {
            motor.requestSneak();
            motor.moveRelativeToYaw(step.dx(), step.dz(), false, false);
        }
        activeStatus = step.jump() ? "climbing out between shots" : "recovering footing at the edge";
        return true;
    }

    /** An ineffective defense may hand off the body but cannot grant a
     * fresh hunt, spend ammunition or waive a check on the next step. */
    private boolean reconsiderSafety(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> hazards,
                                      boolean incoming, boolean pack, int tick) {
        if (!safety.reviewing(tick)) return false;
        var threats = hazards.stream().filter(t -> t.firingLine() || t.dist() <= 12 || t.blastRisk()).toList();
        if (threats.isEmpty() || threats.stream().anyMatch(t -> t.blastRisk() || t.tridentRisk())) return false;
        var primary = CombatPlanner.pickPrimaryThreat(threats);
        if (primary == null || primary.occluded()) return false;
        boolean guarded = Motor.isShieldReady(player);
        var shooter = CombatPlanner.firingThreat(threats);
        // A genuine close counter, current bow draw or commissioned action
        // must continue to pass the normal caller's ownership checks.
        if (player.getActiveItem().isOf(Items.BOW) || enderman != null && primary.dist() <= 4) return false;
        return safety.reselect(tick, option -> {
            switch (option) {
                case SCREEN -> {
                    if (shooter == null || !stepBehindCover(player, threats, incoming)) return false;
                }
                case COVER -> {
                    if (!pack || !guarded || shooter == null || nearestThreatDist(threats) < 7
                            || !buildPackCover(player, threats, incoming, tick)) return false;
                }
                case WITHDRAW -> {
                    if (!guarded && incoming || primary.dist() < 3.2 && player.getHealth() >= 12
                            && combatStance != CombatPlanner.CombatStance.FLEE) return false;
                    var lane = breakout.choose(player.getPos(), player.getYaw(), threats, perception.combatFlowProbe(),
                        at -> isSolidWall(perception.getObserved(at)), retreat);
                    if (lane == null || lane.gain() < 1 && lane.screened() == 0) return false;
                    var step = lane.input();
                    if (step.jump() && (incoming || pursuit.blaze.bearing(tick) != null)) return false;
                    if (guarded) {
                        var line = RetreatCourse.shieldAim(player.getPos(), primary, threats, incoming ? firingLine() : null);
                        raiseShield(player, line);
                        retreat.guard(tick, line);
                    }
                    lastAction = CombatPlanner.TacticalAction.FLEE;
                    lastEscape = new CombatPlanner.EscapeAssessment(step.dx(), step.dz(), lane.score(), 1, false);
                    followRetreat(player, threats, incoming);
                    retreat.expectLanding(player.getPos(), step, tick);
                    motor.moveRelativeToYaw(step.dx(), step.dz(), false, step.jump());
                    safetyMethod = "flee";
                    activeStatus = "taking a different escape lane";
                }
                case COUNTER -> {
                    if (threats.size() != 1 || encounter != null || incoming || pursuit.blaze.bearing(tick) != null
                            || combatStance == CombatPlanner.CombatStance.FLEE
                            || combatStance == CombatPlanner.CombatStance.SHELTER
                            || player.getHealth() < 14 || player.getHungerManager().getFoodLevel() <= 6
                            || Motor.bestHotbarWeaponScore(player) < 6.5 || tick - perception.lastAttackTick() <= 8
                            || primary.kind() == CombatPlanner.ThreatKind.CREEPER) return false;
                    var mob = perception.findVisibleHostileById(primary.entityId());
                    if (mob == null || !mob.isAlive() || !mob.canHit()
                            || !player.canInteractWithEntityIn(mob.getBoundingBox(), 0)
                            || Motor.distanceToBox(player.getEyePos(), mob.getBoundingBox()) > 2.95
                            || sweepRisk(player, mob)) return false;
                    lastAction = CombatPlanner.TacticalAction.FIGHT;
                    safetyMethod = "fight";
                    executeMeleeFight(player, primary, mob, threats, guarded);
                }
            }
            return true;
        });
    }

    /** A sustained pack stays a pack when individual shooters cool.
     * Favor a witnessed corner. A funded wall comes before another
     * retreat across open ground, with a guarded exit as the fallback. */
    private boolean screenBlazePack(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats,
                                    boolean incoming, int tick) {
        var lanes = threats.stream().filter(t -> t.firingLine() && !t.occluded()).toList();
        var shooter = CombatPlanner.firingThreat(lanes);
        if (shooter == null) return false;
        var source = CombatCourse.guard(player.getPos(), shooter, lanes, incoming ? firingLine() : null);
        if (!player.isOnGround()) {
            raiseShield(player, source);
            steerLanding(player);
            activeStatus = "landing under blaze fire";
            return true;
        }
        if (!safety.reviewing(tick) && !blazeDefense.building(tick) && stepBehindCover(player, lanes, incoming))
            return true;
        if (buildPackCover(player, lanes, incoming, tick)) return true;
        var lane = breakout.choose(player.getPos(), player.getYaw(), lanes, perception.combatFlowProbe(),
            at -> isSolidWall(perception.getObserved(at)), retreat);
        if (lane == null) return false;
        var step = lane.input();
        raiseShield(player, source);
        retreat.guard(tick, source);
        lastAction = CombatPlanner.TacticalAction.FLEE;
        lastEscape = new CombatPlanner.EscapeAssessment(step.dx(), step.dz(), lane.score(), 1, false);
        followRetreat(player, lanes, incoming);
        retreat.expectLanding(player.getPos(), step, tick);
        motor.moveRelativeToYaw(step.dx(), step.dz(), false, step.jump());
        activeStatus = "withdrawing from the blaze group";
        safetyMethod = "flee";
        return true;
    }

    private boolean buildPackCover(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> lanes,
                                   boolean incoming, int tick) {
        var shooter = CombatPlanner.firingThreat(lanes);
        if (shooter == null) return false;
        var work = blazeDefense.build(client, perception, motor, tick, lanes,
            at -> !flood.near(at) && Encounter.dry(perception, at));
        lastAction = CombatPlanner.TacticalAction.SHIELD_HOLD;
        if (work == BlazeDefense.Work.PLACED) {
            blazeDefense.recordPayment(safety, tick);
            safetyMethod = "cover";
            shelterBlocksPlaced++;
            activeStatus = "placing cover across blaze fire";
            return true;
        }
        if (work == BlazeDefense.Work.AIM) {
            safetyMethod = "cover";
            activeStatus = "lining up cover against blazes";
            return true;
        }
        if (work == BlazeDefense.Work.GUARD) {
            raiseShield(player, CombatCourse.guard(player.getPos(), shooter, lanes, incoming ? firingLine() : null));
            activeStatus = "guarding the blaze cover position";
            return true;
        }
        return false;
    }

    private boolean stepBehindCover(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats, boolean incoming) {
        var shooter = CombatPlanner.firingThreat(threats);
        if (shooter == null) return false;
        var step = screenedStep(player, threats);
        if (step == null) return false;
        boolean shield = Motor.isShieldReady(player);
        if (shield) {
            retreat.guardLine(lastTickSeen, player.getPos(), shooter, threats, incoming ? firingLine() : null);
            raiseShield(player, retreat.guardSource(lastTickSeen));
        } else motor.clearAim();
        lastAction = CombatPlanner.TacticalAction.FLEE;
        lastEscape = new CombatPlanner.EscapeAssessment(step.dx(), step.dz(), 1, 1, true);
        followRetreat(player, threats, incoming);
        motor.moveRelativeToYaw(step.dx(), step.dz(), false, false);
        activeStatus = shield ? "stepping behind cover under shield" : "breaking sight behind cover";
        safetyMethod = "screen";
        return true;
    }

    private CombatPlanner.Approach screenedStep(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats) {
        return RangedCover.screenedStep(player.getPos(), player.getYaw(), threats, perception.combatFlowProbe(),
            p -> isSolidWall(perception.getObserved(p)), retreat);
    }

    /** A nominally open bearing is not enough if the pack is closing faster
     * than we backpedal. Pick a verified escape before considering a swing. */
    private boolean shieldBreakout(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats,
                                   CombatPlanner.ThreatInfo shooter, Vec3d guard, boolean incoming) {
        if (!player.isOnGround() || player.isTouchingWater() || player.hasVehicle()
                || player.isUsingItem() && !player.getActiveItem().isOf(Items.SHIELD)) return false;
        var lane = breakout.choose(player.getPos(), player.getYaw(), threats, perception.combatFlowProbe(),
            p -> isSolidWall(perception.getObserved(p)), retreat);
        boolean lull = ShieldRetreat.lull(perception.activeThreats(player), incoming, t -> {
            var mob = perception.findVisibleHostileById(t.entityId());
            if (mob == null || !mob.isHolding(Items.BOW)) return -1;
            return !mob.isUsingItem() ? 0 : mob.getActiveItem().isOf(Items.BOW) ? mob.getItemUseTime() : -1;
        });
        if (!lull) breakout.rearm();
        if (lull && client.crosshairTarget instanceof EntityHitResult hit
                && hit.getEntity() instanceof LivingEntity target && target.getId() == shooter.entityId()
                && shooter.kind() == CombatPlanner.ThreatKind.SKELETON && target.isAlive()
                && client.interactionManager != null && !target.isBlocking()
                && ShieldRetreat.finishingHit(lane, Motor.distanceToBox(player.getEyePos(), target.getBoundingBox()),
                    player.getAttackCooldownProgress(.5f),
                    player.getAttributeValue(net.minecraft.entity.attribute.EntityAttributes.ATTACK_DAMAGE),
                    target.getHealth() + target.getAbsorptionAmount(), target.getArmor(), true)
                && breakout.release(lastTickSeen, true)) {
            if (player.isUsingItem()) RangedSkill.interruptUse(player, client.interactionManager);
            breakout.rearm();
            if (motor.attackEntity(target, .99f, false)) {
                activeStatus = "striking a close archer blocking retreat";
                return true;
            }
        }
        if (!incoming && (lane == null || lane.depth() <= 1)
                && shieldWall(player, threats, shooter, guard, lull)) return true;
        if (lane == null) return false;

        var step = lane.input();
        boolean run = breakout.release(lastTickSeen, lull && lane.depth() >= 2 && !step.jump());
        if (run) {
            if (player.isUsingItem() && client.interactionManager != null)
                RangedSkill.interruptUse(player, client.interactionManager);
            // Keep the firing arc in view, so a fresh shot can reclaim the guard.
            motor.faceDirectionCoarse(guard, 12);
        } else raiseShield(player, guard);
        lastEscape = new CombatPlanner.EscapeAssessment(step.dx(), step.dz(), lane.score(), 1, false);
        followRetreat(player, threats, incoming);
        retreat.expectLanding(player.getPos(), step, lastTickSeen);
        // Shield walking is already slow. The motor still checks actual edges,
        // missing support and knockback before allowing this step.
        motor.moveRelativeToYaw(step.dx(), step.dz(), run && lane.depth() >= 3, step.jump());
        activeStatus = lane.screened() > 0 ? "moving behind cover from archers"
            : run ? "escaping between volleys" : "opening distance under shield";
        return true;
    }

    private boolean shieldWall(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats,
                               CombatPlanner.ThreatInfo shooter, Vec3d guard, boolean lull) {
        int slot = motor.findHotbarNonFlammableScaffold();
        if (slot < 0 || nearestThreatDist(threats) < 3.2 || client.interactionManager == null) return false;
        BlockPos wall = RangedCover.wall(player.getBlockPos(), new Vec3d(shooter.x(), shooter.y(), shooter.z()));
        Vec3d toWall = Vec3d.ofCenter(wall).subtract(player.getPos());
        Vec3d line = guard.subtract(player.getPos());
        if (line.x * toWall.x + line.z * toWall.z < .55 * line.horizontalLength() * toWall.horizontalLength()) return false;
        // A head panel can block the next arrow even above a missing sill.
        for (BlockPos target : List.of(wall.up(), wall)) {
            var space = perception.getObserved(target);
            if (space == null || !space.isReplaceable() || !Pathfinder.dry(space)) continue;
            var hit = motor.findPlacementHit(target);
            if (hit == null || Pathfinder.protectedBlock(perception.getObserved(hit.support()))) continue;
            if (!cover.allow(target, lastTickSeen)) continue;
            if (!lull || Motor.readyPlacement(client.crosshairTarget, hit.support(), hit.face(), 0, false) == null) {
                if (!player.isBlocking()) return false;
                motor.requestHoldUse();
                motor.lookAtPoint(hit.point(), Motor.LookMode.FINE);
                activeStatus = "lining up cover behind the shield";
                return true;
            }
            if (!breakout.release(lastTickSeen, true)) return false;
            if (player.isUsingItem()) RangedSkill.interruptUse(player, client.interactionManager);
            breakout.rearm();
            if (!payDefense(target, slot,
                    () -> motor.placeBlockAgainst(hit.support(), hit.face(), hit.point(), slot))) return false;
            shelterBlocksPlaced++;
            perception.recordObserved(target, client.world.getBlockState(target), false);
            activeStatus = "placing cover between volleys";
            return true;
        }
        return false;
    }

    private boolean resolveStandoff(ClientPlayerEntity player, CombatPlanner.ThreatInfo primary) {
        var feet = player.getBlockPos();
        boolean wet = player.isTouchingWater();
        boolean supported = !player.isOnFire() && !player.isSubmergedInWater() && !player.hasVehicle()
            && !player.isUsingItem() && client.currentScreen == null && (wet
                || player.isOnGround() && Perception.isSolidSupport(perception.getObserved(feet.down())));
        if (!standoff.ready(lastTickSeen, player.getPos(), supported,
                exposedArcher || retreat.tridentSource() != null || lastTickSeen - perception.lastAttackTick() <= 60,
                primary, perception.activeThreats(player))) return false;
        if (wet) {
            var stroke = standoff.due(lastTickSeen) ? standoff.wet(lastTickSeen, player.getPos(), primary,
                p -> TaskRunner.terrainCell(perception.getObserved(p)), perception.combatFlowProbe()) : null;
            if (stroke != null && stroke.kind() == MeleeStandoff.Kind.INSPECT) {
                motor.requestJump();
                motor.lookAtPoint(Vec3d.ofCenter(stroke.target()), Motor.LookMode.NORMAL);
                activeStatus = "checking clearance at the bank";
            } else if (stroke != null) {
                motor.moveToward(Vec3d.ofBottomCenter(stroke.target()), false, true, false, true);
                activeStatus = "taking a clear side stroke toward the bank";
            } else {
                motor.requestJump();
                activeStatus = "staying afloat with no clear bank";
            }
            return true;
        }
        if (!standoff.due(lastTickSeen)) return false;
        var probe = perception.combatFlowProbe();
        int slot = motor.findHotbarNonFlammableScaffold();
        var action = standoff.next(lastTickSeen, player.getPos(), primary, probe, slot >= 0);
        if (action == null) {
            if (slot < 0 || shelterCooldownTicks > 0
                    || !MeleeStandoff.canSeal(feet, coverProbe(), player.getInventory().getStack(slot).getCount())) return false;
            beginShelter(player, client.world, perception.activeThreats(player));
            if (!inShelter()) return false;
            activeStatus = "fortifying a blocked retreat";
            return true;
        }
        var target = action.target();
        switch (action.kind()) {
            case BARRIER -> {
                // Hold sneak on a workstation anchor rather than opening a menu.
                motor.requestSneak();
                if (!player.isSneaking()) {
                    activeStatus = "bracing to wall off a blocked approach";
                    return true;
                }
                if (!placeCover(player, client.world, new Vec3d(primary.x(), primary.y() + 1.4, primary.z()),
                        false, primary.kind().wireName(), slot)) {
                    standoff.reject(action);
                    return false;
                }
            }
            case STEP -> {
                if (target.getY() < feet.getY()) motor.moveToLanding(target);
                else motor.moveToward(Vec3d.ofBottomCenter(target), false, false, true, true);
                activeStatus = "edging onto a clear side tread";
            }
            case CUT -> {
                if (!clearObstruction(target)) {
                    standoff.reject(action);
                    return false;
                }
            }
            case INSPECT -> {
                motor.lookAtPoint(Vec3d.ofCenter(target), Motor.LookMode.NORMAL);
                activeStatus = "checking the floor beyond the opening";
            }
        }
        return true;
    }

    private boolean clearFiringLaneExit(ClientPlayerEntity player, double sourceX, double sourceZ) {
        var feet = player.getBlockPos();
        var probe = perception.combatFlowProbe();
        for (var side : CARDINALS) {
            int y = CombatPlanner.exitObstruction(feet.getX(), feet.getY(), feet.getZ(),
                side.getOffsetX(), side.getOffsetZ(), sourceX, sourceZ, probe);
            if (y == Integer.MIN_VALUE) continue;
            if (clearObstruction(feet.offset(side).withY(y))) return true;
        }
        return false;
    }

    private boolean clearObstruction(BlockPos cut) {
        if (cut == null) return false;
        var state = perception.getObserved(cut);
        if (state == null || !Pathfinder.travelObstacle(state, client.player) || Pathfinder.protectedBlock(state)
                || Pathfinder.protectedBlock(perception.getObserved(cut.up()))
                || client.world.getBlockState(cut.up()).getBlock() instanceof net.minecraft.block.FallingBlock
                || !isSafeTunnelBlock(client.world, cut) || motor.findAimPoint(cut) == null) return false;
        motor.mineBlock(cut, false, false);
        activeStatus = "clearing a side exit under fire";
        return true;
    }

    private boolean escapeToBank(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats,
                                 CombatPlanner.ThreatInfo primary, boolean shieldUsable, boolean incomingArrow) {
        if (!retreat.seekingBank() && (!lastEscape.trapped() || !player.isTouchingWater())) return false;
        var step = retreat.bankStep(player.getPos(), player.isTouchingWater(), player.isOnGround(), lastTickSeen,
            threats, p -> TaskRunner.terrainCell(perception.getObserved(p)));
        if (step == null || step.target() == null && !player.isTouchingWater()) return false;
        Vec3d incomingLine = retreat.tridentSource();
        boolean guard = shieldUsable && (incomingLine != null || !canLowerGuard(player, threats));
        if (guard && incomingLine != null) raiseShield(player, incomingLine);
        else if (guard) executeShieldHold(player, primary, threats, incomingArrow);
        if (step.target() == null) {
            if (incomingLine == null && primary != null && !primary.occluded() && !incomingArrow) {
                var target = perception.findVisibleHostileById(primary.entityId());
                if (target != null && Motor.distanceToBox(player.getEyePos(), target.getBoundingBox()) <= 2.95) {
                    executeMeleeFight(player, primary, target, threats, shieldUsable);
                    motor.requestJump();
                    return true;
                }
            }
            if (!guard && incomingLine == null && primary != null && !incomingArrow
                    && resolveStandoff(player, primary)) return true;
            if (!guard) {
                float yaw = primary == null ? player.getYaw()
                    : (float) Math.toDegrees(Math.atan2(primary.x() - player.getX(), player.getZ() - primary.z()));
                motor.lookAroundHumanized(yaw, 20, 60, 10, lastTickSeen, Motor.LookMode.SCAN);
            }
            motor.requestJump();
            activeStatus = "looking for a bank under fire";
            return true;
        }
        Vec3d target = Vec3d.ofBottomCenter(step.target());
        double dx = target.x - player.getX(), dz = target.z - player.getZ();
        double length = Math.hypot(dx, dz);
        if (length > 0.05) {
            lastEscape = new CombatPlanner.EscapeAssessment(dx / length, dz / length, 0, 1, false);
            // ShoreExit measures progress toward the bank at swimming speed.
            retreat.pause(lastTickSeen);
            followRetreat(player, threats, incomingArrow);
        }
        motor.moveToward(target, false, step.jump(), false, !guard);
        activeStatus = "escaping to the bank under fire";
        return true;
    }

    private void followRetreat(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats, boolean incomingArrow) {
        boolean contact = incomingArrow;
        for (CombatPlanner.ThreatInfo t : threats) {
            if (!t.occluded()) {
                contact = true;
                break;
            }
        }
        retreat.follow(lastEscape, lastTickSeen, player.getX(), player.getZ(), contact);
    }

    private Entity firstImpact(ClientPlayerEntity player) {
        if (perception.incomingProjectiles().size() == 1) return perception.incomingProjectiles().getFirst();
        var center = player.getBoundingBox().getCenter();
        Entity first = null;
        double soonest = Double.POSITIVE_INFINITY;
        for (var shot : perception.incomingProjectiles()) {
            var velocity = shot.getVelocity();
            double time = center.subtract(shot.getPos()).dotProduct(velocity) / velocity.lengthSquared();
            if (time < soonest) {
                first = shot;
                soonest = time;
            }
        }
        return first;
    }

    private Vec3d firingLine() {
        return incomingShot.getPos().subtract(incomingShot.getVelocity().multiply(4));
    }

    private CombatPlanner.Approach dodgeShot(ClientPlayerEntity player, CombatPlanner.EscapeAssessment route,
                                             List<CombatPlanner.ThreatInfo> threats) {
        Vec3d velocity = incomingShot.getVelocity();
        return CombatPlanner.escapeInput(player.getX(), combatFloor(player), player.getZ(), player.getYaw(),
            route, threats, perception.combatFlowProbe(), velocity.x, velocity.z);
    }

    private void moveAlongEscape(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats, boolean guarding) {
        if (steerLanding(player)) return;
        var probe = perception.combatFlowProbe();
        var danger = CombatPlanner.pickPrimaryThreat(threats);
        boolean blast = danger != null && danger.blastRisk();
        var step = !guarding && !blast && perception.hasIncomingArrow() && retreat.tridentSource() == null
            ? dodgeShot(player, lastEscape, threats)
            : CombatPlanner.escapeInput(player.getX(), combatFloor(player), player.getZ(), player.getYaw(),
                lastEscape, threats, probe);
        if (!guarding && (blast || !retreat.watchingLine(lastTickSeen))) {
            // A jump can briefly change the whole set of apparent exits.
            // Don't turn the camera to follow a different one mid-air.
            boolean runway = player.isOnGround() && (step == null || step.runout());
            float yaw = blast && danger.primed() ? (float) Math.toDegrees(Math.atan2(-lastEscape.dirX(), lastEscape.dirZ()))
                : retreat.travelYaw(lastTickSeen, player.getYaw(), runway);
            motor.lookAtAngles(yaw, 8, Motor.LookMode.NORMAL);
        }
        if (step != null) {
            boolean sprint = !guarding && !lastEscape.trapped() && step.runout() && !step.jump()
                && CombatPlanner.hasRunout(player.getX(), combatFloor(player), player.getZ(), lastEscape, probe);
            takeCombatStep(player, step, sprint);
        } else if (player.isTouchingWater()) {
            motor.requestJump();
        }
    }

    private boolean steerLanding(ClientPlayerEntity player) {
        if (player.isOnGround() || player.isTouchingWater()) return false;
        Vec3d correction = retreat.airControl(player.getPos(), player.getVelocity(), lastTickSeen);
        if (correction != null) motor.moveRelativeToYaw(correction.x, correction.z, false, false);
        return true;
    }

    private void takeCombatStep(ClientPlayerEntity player, CombatPlanner.Approach step, boolean sprint) {
        if (steerLanding(player)) return;
        if (!player.isTouchingWater()) {
            retreat.expectLanding(player.getPos(), step, lastTickSeen);
            if (!step.runout() && !step.jump()) motor.requestSneak();
        }
        motor.moveRelativeToYaw(step.dx(), step.dz(), sprint, step.jump() || player.isTouchingWater());
    }

    /** A short wall, not a full shelter. A bad placement face cannot consume the entire encounter. */
    private boolean payDefense(BlockPos at, int slot, BooleanSupplier place) {
        if (safety.pending(at) || slot < 0 || !client.world.getBlockState(at).isReplaceable()) return false;
        var item = client.player.getInventory().getStack(slot).getItem();
        int before = GuiHands.countItem(client.player, item);
        if (!place.getAsBoolean()) return false;
        safety.placed(lastTickSeen, at, item, before);
        return true;
    }

    private boolean placeDefense(BlockPos at, int slot) {
        return payDefense(at, slot, () -> motor.placeBlockAt(at, slot));
    }

    private boolean placeCover(ClientPlayerEntity player, ClientWorld world, CombatPlanner.ThreatInfo danger) {
        if (!danger.blastRisk() && danger.dist() < 3.2) return false;
        if (danger.kind() == CombatPlanner.ThreatKind.BLAZE) {
            // An unblocked retreat beats constructing a wall in the open.
            if (Motor.isShieldReady(player) && !lastEscape.trapped()) return false;
            int slot = motor.findHotbarNonFlammableScaffold();
            if (slot < 0) return false;
            var wall = RangedCover.wall(player.getBlockPos(), new Vec3d(danger.x(), danger.y(), danger.z()));
            int height = danger.y() + 1.4 > player.getBlockY() + 2.4 ? 3 : 2;
            if (!cover.canBuild(wall, lastTickSeen)
                    || !RangedCover.screens(player.getPos(), danger, wall, height,
                        player.getInventory().getStack(slot).getCount(),
                        p -> isSolidWall(perception.getObserved(p)), p -> {
                            var block = perception.getObserved(p);
                            return block != null && block.isReplaceable() && Pathfinder.dry(block)
                                && !player.getBoundingBox().intersects(new Box(p));
                        })) return false;
        }
        return placeCover(player, world, new Vec3d(danger.x(), danger.y() + 1.4, danger.z()),
            danger.blastRisk(), danger.kind().wireName());
    }

    private boolean placeCover(ClientPlayerEntity player, ClientWorld world, Vec3d source, boolean blast, String label) {
        return placeCover(player, world, source, blast, label,
            blast ? motor.findHotbarShelterBlock() : motor.findHotbarNonFlammableScaffold());
    }

    private boolean placeCover(ClientPlayerEntity player, ClientWorld world, Vec3d source, boolean blast, String label, int slot) {
        if (slot < 0 || !player.isOnGround() || player.isTouchingWater()) return false;
        BlockPos feet = player.getBlockPos();
        BlockPos wall = RangedCover.wall(feet, source);
        int height = source.y > feet.getY() + 2.4 ? 3 : 2;
        BlockPos pos = blast ? wall : RangedCover.next(wall, height,
            p -> isSolidWall(perception.getObserved(p)),
            p -> {
                if (!cover.available(p, lastTickSeen)) return false;
                var state = perception.getObserved(p);
                if (state == null || !state.isReplaceable() || Perception.isHazardBlock(state)) return false;
                for (LivingEntity mob : perception.visibleHostiles()) {
                    if (mob.getBoundingBox().intersects(new Box(p))) return false;
                }
                return player.getBoundingBox().intersects(new Box(p)) || motor.findPlacementHit(p) != null;
            }, p -> Pathfinder.dry(perception.getObserved(p)));
        if (pos == null || !blast && !cover.allow(pos, lastTickSeen)) return false;
        if (!blast && player.getBoundingBox().intersects(new Box(pos))
                && Perception.isSolidSupport(perception.getObserved(feet.down()))) {
            motor.moveToward(Vec3d.ofBottomCenter(feet), false, false, true, false);
            activeStatus = "making room for cover";
            return true;
        }
        if (blast) {
            if (isSolidWall(perception.getObserved(pos)) || motor.findPlacementHit(pos) == null) return false;
            for (LivingEntity mob : perception.visibleHostiles()) {
                if (mob.getBoundingBox().intersects(new Box(pos))) return false;
            }
        }
        safetyMethod = "cover";
        if (placeDefense(pos, slot)) {
            shelterBlocksPlaced++;
            perception.recordObserved(pos, world.getBlockState(pos), false);
            if (!blast) cover.placed(wall, lastTickSeen);
        }
        activeStatus = "placing cover against " + label;
        return true;
    }

    /** Stay on the escape course until there is room for a whole bite or a witnessed wall. */
    private void executeRetreatEat(
        ClientPlayerEntity player,
        ClientWorld world,
        List<CombatPlanner.ThreatInfo> threats,
        boolean shieldUsable,
        boolean incomingArrow
    ) {
        double nearestMelee = Double.POSITIVE_INFINITY;
        CombatPlanner.ThreatInfo closestVisibleRanged = null;
        for (CombatPlanner.ThreatInfo t : threats) {
            if (t.kind().isRanged()) {
                if (!t.occluded() && t.dist() <= 16 && (closestVisibleRanged == null || t.dist() < closestVisibleRanged.dist())) {
                    closestVisibleRanged = t;
                }
            } else {
                nearestMelee = Math.min(nearestMelee, t.dist());
            }
        }

        if (canLowerGuard(player, threats) && (!shieldUsable || lastTickSeen - perception.lastAttackTick() > 8)
                && nearestMelee > 7.5 && closestVisibleRanged != null
                && placeCover(player, world, closestVisibleRanged)) {
            retreat.pause(lastTickSeen);
            return;
        }

        executeFlee(player, threats, shieldUsable, incomingArrow);
    }

    /** A single arrow says nothing about the next member of a patrol. If every
     * crossbow is visibly loading, however, there's time to move at full speed. */
    private boolean allReloading(List<CombatPlanner.ThreatInfo> threats) {
        if (threats.isEmpty()) return false;
        for (var t : threats) {
            if (t.occluded() || t.kind() != CombatPlanner.ThreatKind.RANGED_OTHER) return false;
            LivingEntity mob = perception.findVisibleHostileById(t.entityId());
            if (mob == null || !mob.getActiveItem().isOf(Items.CROSSBOW)) return false;
        }
        return true;
    }

    private void raiseShield(ClientPlayerEntity player, Vec3d source) {
        if (player.isUsingItem() && !player.getActiveItem().isOf(Items.SHIELD) && client.interactionManager != null) {
            RangedSkill.interruptUse(player, client.interactionManager);
        }
        motor.faceDirectionCoarse(source, 12);
        if (motor.selectShieldFriendlyMainHand()) motor.requestHoldUse();
    }

    private void executeShieldHold(
        ClientPlayerEntity player,
        CombatPlanner.ThreatInfo primary,
        List<CombatPlanner.ThreatInfo> threats,
        boolean incomingArrow
    ) {
        raiseShield(player, RetreatCourse.shieldAim(player.getPos(), primary, threats, incomingArrow ? firingLine() : null));
        // Gently backpedal / sidestep if a melee threat is right on us and footing is safe
        if (primary != null && !primary.kind().isRanged() && primary.dist() < 2.8) {
            double bx = player.getX() - primary.x();
            double bz = player.getZ() - primary.z();
            double len = Math.max(1e-4, Math.hypot(bx, bz));
            if (isSafeCombatStep(player, bx / len, bz / len, threats, primary.entityId())) {
                motor.moveRelativeToYaw(bx, bz, false, false);
            }
        }
        activeStatus = incomingArrow ? "blocking incoming arrow" : "holding shield";
    }

    private void executeApproach(ClientPlayerEntity player, CombatPlanner.ThreatInfo primary,
                                 LivingEntity target, List<CombatPlanner.ThreatInfo> threats, boolean guarded) {
        int id = target.getId();
        boolean flank = pursuit.flank(id, lastTickSeen);
        boolean block = guarded && !pursuit.opening(lastTickSeen) && !allReloading(threats);
        boolean blaze = primary.kind() == CombatPlanner.ThreatKind.BLAZE;
        if (blaze && !guarded && !pursuit.blaze.canCommit(lastTickSeen, (int) Math.ceil(primary.dist() * 5))) {
            lastAction = CombatPlanner.TacticalAction.FLEE;
            executeFlee(player, threats, false, perception.hasIncomingArrow());
            return;
        }
        int side = (id & 1) == 0 ? 1 : -1;
        boolean counter = retreat.steering()
            || lastEscape.trapped() && primary.kind() == CombatPlanner.ThreatKind.SKELETON && threats.size() == 1;
        int floor = combatFloor(player);
        var step = counter
            ? CombatPlanner.counterApproach(player.getX(), floor, player.getZ(), player.getYaw(),
                primary, perception.combatFlowProbe(), flank, side)
            : CombatPlanner.approach(player.getX(), floor, player.getZ(), player.getYaw(),
                primary, threats, perception.combatFlowProbe(), flank, side);
        if (guarded && step == null && player.isOnGround() && !player.isTouchingWater()) {
            step = CombatPlanner.guardedFlank(player.getX(), floor, player.getZ(), player.getYaw(),
                primary, threats, perception.combatFlowProbe(), side);
            if (step == null && blaze && !counter && threats.size() == 1 && player.getHealth() >= 14
                    && !perception.hasIncomingArrow() && pursuit.blaze.bearing(lastTickSeen) == null) {
                Predicate<BlockPos> safe = at -> !flood.near(at) && Encounter.dry(perception, at);
                step = BlazeHunt.shelf(player.getPos(), player.getYaw(), primary, perception.combatFlowProbe(),
                    safe);
                if (step == null && player.isBlocking())
                    step = pursuit.approach.detour(lastTickSeen, player.getPos(), player.getYaw(), primary,
                        perception.combatFlowProbe(), safe);
            }
            if (step != null) {
                block = true;
                flank = true;
            }
        }
        if (player.isTouchingWater() || (player.isOnGround() && step == null && (counter || flank || !guarded || blaze))) {
            pursuit.failedApproach(id, lastTickSeen);
            lastAction = CombatPlanner.TacticalAction.FLEE;
            executeFlee(player, threats, guarded, perception.hasIncomingArrow());
            return;
        }
        if (block) {
            raiseShield(player, target.getEyePos());
        } else {
            motor.selectBestWeapon();
            motor.aimAtEntity(target, true);
        }
        if (step != null) {
            if (counter) retreat.counter(lastTickSeen);
            takeCombatStep(player, step, !block && step.runout() && !step.jump() && (!blaze || primary.dist() > 4));
        } else if (blaze) steerLanding(player);
        activeStatus = (step == null ? "checking footing near " : flank ? "flanking " : block
            ? "shield-advancing on " : "rushing ") + primary.kind().wireName();
    }

    private void executeCautiousPeek(ClientPlayerEntity player, CombatPlanner.ThreatInfo primary, boolean shieldUsable) {
        if (primary != null) {
            Vec3d aim = new Vec3d(primary.x(), primary.y() + 1.0, primary.z());
            motor.faceDirectionCoarse(aim, 16.0);
            if (shieldUsable) {
                motor.selectShieldFriendlyMainHand();
                motor.requestHoldUse();
            }
            if (primary.kind() == CombatPlanner.ThreatKind.CREEPER || primary.kind().isRanged()) {
                activeStatus = "guarding last sight of " + primary.kind().wireName();
                return;
            }
            // Gently strafe sideways to peek around cover pillar/tree without turning our back!
            double dx = primary.x() - player.getX();
            double dz = primary.z() - player.getZ();
            double len = Math.max(1e-4, Math.hypot(dx, dz));
            double px = (-dz / len) * strafeSign;
            double pz = (dx / len) * strafeSign;
            if (isSafeCombatStep(player, px, pz, List.of(), -1)) {
                motor.moveRelativeToYaw(px, pz, false, false);
            } else if (isSafeCombatStep(player, -px, -pz, List.of(), -1)) {
                strafeSign = -strafeSign;
                motor.moveRelativeToYaw(-px, -pz, false, false);
            }
            activeStatus = "cautious peek for occluded " + primary.kind().wireName();
        } else if (perception.hasIncomingArrow()) {
            // Look back along the witnessed flight, not at a hidden owner or a made-up escape bearing.
            var velocity = incomingShot.getVelocity();
            if (CombatPlanner.turnForShot(incomingShot.getX() - player.getX(), incomingShot.getZ() - player.getZ(),
                    velocity.x, velocity.z, player.getYaw())) motor.faceDirectionCoarse(firingLine(), 16);
            var dodge = dodgeShot(player, null, List.of());
            if (dodge != null) takeCombatStep(player, dodge, false);
            activeStatus = "locating incoming fire";
        } else {
            activeStatus = "holding guard";
        }
    }

    private boolean sweepRisk(ClientPlayerEntity player, LivingEntity target) {
        return CombatWeapon.bystander(player, target, perception, encounter != null);
    }

    private void executeMeleeFight(
        ClientPlayerEntity player,
        CombatPlanner.ThreatInfo primary,
        LivingEntity target,
        List<CombatPlanner.ThreatInfo> threats,
        boolean shieldUsable
    ) {
        if (target == null || primary == null) {
            executeCautiousPeek(player, primary, shieldUsable);
            return;
        }

        int closeThreats = 0;
        double nearestMeleeDist = Double.POSITIVE_INFINITY;
        boolean shooter = false;
        boolean aboutToFire = false;
        for (CombatPlanner.ThreatInfo t : threats) {
            if (!t.occluded() && t.dist() <= 8.5) closeThreats++;
            if (!t.occluded() && t.firingLine()) {
                shooter = true;
                LivingEntity visible = perception.findVisibleHostileById(t.entityId());
                if (t.kind() == CombatPlanner.ThreatKind.BLAZE && pursuit.blaze.guardStrike(lastTickSeen, t)) {
                    aboutToFire = true;
                }
                if (visible != null && (chargedCrossbow(visible)
                        || visible.getActiveItem().isOf(Items.BOW) && visible.getItemUseTime() >= 10)) {
                    aboutToFire = true;
                }
            }
            if (!t.occluded() && !t.kind().isRanged() && t.dist() < nearestMeleeDist) {
                nearestMeleeDist = t.dist();
            }
        }

        boolean isBaby = primary.kind() == CombatPlanner.ThreatKind.BABY_ZOMBIE;
        boolean isRanged = primary.kind().isRanged();
        boolean blaze = primary.kind() == CombatPlanner.ThreatKind.BLAZE;
        boolean scoped = encounter != null && threats.size() == 1 && !perception.hasIncomingArrow()
            && encounter.allows(huntOrder, target.getId(), lastTickSeen);
        boolean avoidSweep = sweepRisk(player, target);
        int singleTarget = avoidSweep ? CombatWeapon.singleTargetSlot(player.getInventory()) : -1;
        double boxDist = Motor.distanceToBox(player.getEyePos(), target.getBoundingBox());
        // Even while charging the next swing, do not give an archer a free retreat out of reach.
        float cooldown = player.getAttackCooldownProgress(0.5f);
        float minSwingCooldown = isRanged ? 0.96f : (isBaby && boxDist < 2.2) ? 0.80f : 0.88f;
        boolean recentlyHurt = (lastTickSeen - perception.lastAttackTick()) <= 25;

        boolean incomingArrow = perception.hasIncomingArrow();
        boolean closing = MeleeGuard.approaching(primary);
        boolean aligned = client.crosshairTarget instanceof EntityHitResult hit && hit.getEntity() == target;
        boolean readyToStrike = cooldown >= minSwingCooldown && boxDist <= 2.95 && (!avoidSweep || singleTarget >= 0)
            && (!closing || !shieldUsable || aligned || boxDist <= 1.45);
        boolean wantBlockNow = shieldUsable && CombatPlanner.guardMelee(incomingArrow, aboutToFire,
            shooter && !pursuit.opening(lastTickSeen), readyToStrike,
            closeThreats >= 2 || closing || isBaby || nearestMeleeDist < 3.6 || recentlyHurt);
        if (wantBlockNow) {
            raiseShield(player, RetreatCourse.shieldAim(player.getPos(), primary, threats,
                incomingArrow ? firingLine() : null));
            if (closing && !incomingArrow && !shooter && !aligned) motor.aimAtEntity(target, true);
            if (singleTarget >= 0) player.getInventory().selectedSlot = singleTarget;
        } else if (avoidSweep && singleTarget < 0) {
            motor.aimAtEntity(target, true);
        } else {
            if (readyToStrike && player.getActiveItem().isOf(Items.SHIELD) && client.interactionManager != null) {
                RangedSkill.interruptUse(player, client.interactionManager);
            }
            if (singleTarget >= 0) player.getInventory().selectedSlot = singleTarget;
            else motor.selectBestWeapon();
            if (scoped) {
                if (motor.attackEntity(target, minSwingCooldown, false,
                        () -> encounter.permits(huntOrder, target, player, perception, lastTickSeen))) encounter.struck();
                encounter.acting(lastTickSeen);
            } else motor.attackEntity(target, minSwingCooldown, !blaze);
        }

        if (!player.isTouchingWater()) {
            var step = incomingArrow && !shieldUsable ? dodgeShot(player, null, threats)
                : CombatPlanner.meleeStep(player.getX(), combatFloor(player), player.getZ(), player.getYaw(),
                    primary, threats, perception.combatFlowProbe(), boxDist, cooldown,
                    pursuit.flank(target.getId(), lastTickSeen), strafeSign);
            if (step != null) {
                boolean sprint = !wantBlockNow && closeThreats < 2 && boxDist > 3.5 && step.runout() && !step.jump();
                takeCombatStep(player, step, sprint);
            }
        }

        activeStatus = (wantBlockNow ? "guarding against " : (closeThreats >= 2 ? "fighting pack (" + closeThreats + ") " : "fighting "))
            + target.getType().getName().getString();
    }

    // ===================== EMERGENCY SHELTER / BURROW-IN =====================

    private void leaveShelter(ClientPlayerEntity player, int cooldownTicks) {
        shelterRequest.exited(player.getBlockPos(), player.isOnGround());
        abortShelter(cooldownTicks);
    }

    private void abortShelter(int cooldownTicks) {
        shelterRequest.interrupted();
        shelterState = ShelterState.NONE;
        manualShelterTicks = 0;
        shelterBuildTicks = 0;
        shelterBlockedTicks = 0;
        tunnel = null;
        tunnelPlug = null;
        stairLanding = null;
        tunnelOrigin = null;
        burrowPillarBase = null;
        burrowRoofWaitTicks = 0;
        shelterCooldownTicks = Math.max(shelterCooldownTicks, cooldownTicks);
        if (combatStance == CombatPlanner.CombatStance.SHELTER) {
            combatStance = CombatPlanner.CombatStance.AUTO;
        }
    }

    private boolean beginShelter(ClientPlayerEntity player, ClientWorld world, List<CombatPlanner.ThreatInfo> threats) {
        if (player == null || world == null || shelterCooldownTicks > 0 || !player.isOnGround()
                || player.isTouchingWater() || player.isOnFire() || player.isInLava()
                || retreat.tridentSource() != null || perception.hasIncomingArrow()
                || CombatPlanner.shelterBreach(threats, false, lastTickSeen - perception.lastAttackTick() <= 3)) return false;
        BlockPos feet = player.getBlockPos();
        int blocks = Motor.countShelterBlocks(player);
        boolean hasDig = Motor.hasDigTool(player);
        boolean floorDiggable = CombatPlanner.safeToBurrow(threats,
            perception.hasIncomingArrow() || lastTickSeen - perception.lastAttackTick() <= 12) && canBurrowDown(world, feet);

        CombatPlanner.ShelterMode mode = CombatPlanner.chooseShelterMode(
            feet.getX(), feet.getY(), feet.getZ(), blocks, hasDig, floorDiggable, coverProbe()
        );
        if (mode == CombatPlanner.ShelterMode.NONE) {
            return false;
        }
        retreat.release(lastTickSeen);
        manualShelterTicks = 0;
        shelterState = ShelterState.BUILDING;
        shelterMode = mode;
        shelterAnchor = feet.toImmutable();
        shelterStartY = feet.getY();
        shelterBuildTicks = 0;
        shelterBlockedTicks = 0;
        shelterSealedTicks = 0;
        shelterUnsealTicks = 0;
        burrowPillarBase = null;
        burrowRoofWaitTicks = 0;
        tunnelOrigin = null;
        tunnel = null;
        tunnelPlug = null;
        stairLanding = null;
        failedExits.clear();
        shelterThreatKnown = false;
        tunnelTargetSteps = 5;
        recordShelterThreatVector(player, threats);
        return true;
    }

    private void recordShelterThreatVector(ClientPlayerEntity player, List<CombatPlanner.ThreatInfo> threats) {
        if (player == null) return;
        double tx = 0.0, tz = 0.0;
        for (CombatPlanner.ThreatInfo t : threats) {
            double dx = t.x() - player.getX();
            double dz = t.z() - player.getZ();
            double d = Math.max(0.5, Math.hypot(dx, dz));
            if (d <= 16.0) {
                double w = 1.0 / d;
                tx += (dx / d) * w;
                tz += (dz / d) * w;
            }
        }
        double len = Math.hypot(tx, tz);
        if (len > 1e-3) {
            shelterThreatDirX = tx / len;
            shelterThreatDirZ = tz / len;
            shelterThreatKnown = true;
        }
    }

    private boolean tickShelter(ClientPlayerEntity player, ClientWorld world, int currentTick,
                                List<CombatPlanner.ThreatInfo> threats) {
        BlockPos feet = player.getBlockPos();
        boolean exiting = shelterState == ShelterState.TUNNEL_ESCAPE || shelterState == ShelterState.UNSEALING;
        boolean belowRim = shelterMode == CombatPlanner.ShelterMode.BURROW_DOWN && feet.getY() < shelterStartY;
        boolean sealed = isShelterSealed(world, feet);
        boolean hit = currentTick - perception.lastAttackTick() <= 3;
        boolean exposedDig = !belowRim && shelterState == ShelterState.BUILDING
            && shelterMode == CombatPlanner.ShelterMode.BURROW_DOWN
            && !CombatPlanner.safeToBurrow(threats, perception.hasIncomingArrow() || currentTick - perception.lastAttackTick() <= 12);
        if (findVisibleShelterIntruder(feet, shelterState != ShelterState.SEALED_HEALING) != null
                || exposedDig || ((exiting || !sealed || hit) && CombatPlanner.shelterBreach(threats, exiting,
                    hit || perception.hasIncomingArrow() || (retreat.tridentSource() != null && (exiting || !belowRim)),
                    belowRim ? shelterStartY : Integer.MAX_VALUE))) {
            // The mouth of the passage matters, not just the single cell containing the player.
            // Hand off immediately, before any more digging, GUI work, or re-burrowing.
            abortShelter(120);
            blockedFightLatchUntilTick = currentTick + 18;
            hurtLookTicks = 0;
            if (gui.isBusy()) gui.abort();
            return false;
        }
        // Allow GuiHands hotbar swaps (for blocks or food) inside shelter!
        if (gui.isBusy()) {
            gui.tick();
            activeStatus = "preparing shelter supplies";
            return true;
        }
        if (gui.state() == GuiHands.State.DONE || gui.state() == GuiHands.State.FAILED) {
            gui.abort();
        }

        if (sealed) {
            if (!exiting && player.isOnGround()) shelterRequest.sealed(feet);
            shelterEverSealed = true;
            if (isShelterRoofed(world, feet)) shelterEverRoofed = true;
            if (shelterState == ShelterState.BUILDING) {
                shelterState = ShelterState.SEALED_HEALING;
                shelterAnchor = feet.toImmutable();
                shelterSealedTicks = 0;
            }
        }

        switch (shelterState) {
            case BUILDING -> {
                shelterBuildTicks++;
                if (shelterBuildTicks > 180) {
                    // Timed out trying to build — reset SHELTER stance & add cooldown so we don't loop on an unsealable tile!
                    abortShelter(100);
                    return false;
                }
                return tickShelterBuild(player, world);
            }
            case SEALED_HEALING -> {
                return tickShelterSealedHealing(player, world);
            }
            case TUNNEL_ESCAPE -> {
                return tickShelterTunnelEscape(player, world);
            }
            case UNSEALING -> {
                return tickShelterUnseal(player, world);
            }
            default -> {
                return false;
            }
        }
    }

    private boolean tickShelterBuild(ClientPlayerEntity player, ClientWorld world) {
        if (shelterAnchor == null) shelterAnchor = player.getBlockPos().toImmutable();

        // Ensure a shelter building block is in hotbar (if carried in backpack, swap!)
        int blockSlot = motor.findHotbarShelterBlock();
        if (blockSlot < 0) {
            if (Motor.countShelterBlocks(player) > 0) {
                gui.startHotbarSwap(Motor::isShelterBlock);
                gui.tick();
                activeStatus = "grabbing shelter blocks";
                return true;
            }
            abortShelter(0);
            return false;
        }

        if (shelterMode == CombatPlanner.ShelterMode.BURROW_DOWN) {
            return tickBurrowDown(player, world, blockSlot);
        }
        return tickBoxOrCorner(player, world, blockSlot);
    }

    private boolean tickBoxOrCorner(ClientPlayerEntity player, ClientWorld world, int blockSlot) {
        BlockPos feet = shelterAnchor;
        // If knocked to a different cell, re-anchor cleanly if we haven't sealed walls yet
        if (player.getBlockPos().getSquaredDistance(feet) > 1.5) {
            shelterAnchor = player.getBlockPos().toImmutable();
            feet = shelterAnchor;
        }

        // The builder can re-anchor after knockback or inherit a burrow.
        // Recheck the whole enclosure before closing any remaining doorway.
        if (!canBuildBoxAt(feet, world::getBlockState)) {
            abortShelter(100);
            activeStatus = "leaving an unsealable shelter site";
            return false;
        }

        // Center cleanly over shelterAnchor so player bounding box never overlaps adjacent wall cells!
        double cx = feet.getX() + 0.5;
        double cz = feet.getZ() + 0.5;
        double offX = cx - player.getX();
        double offZ = cz - player.getZ();
        if (Math.hypot(offX, offZ) > 0.18) {
            motor.moveRelativeToYaw(offX, offZ, false, false);
            motor.requestSneak();
        }

        // Order cardinal directions closest to primary visible threat FIRST (immediate barrier!)
        final BlockPos anchorPos = feet;
        Vec3d threatPos = null;
        if (!perception.visibleHostiles().isEmpty()) {
            threatPos = perception.visibleHostiles().get(0).getPos();
        }
        List<Direction> dirs = new ArrayList<>(List.of(CARDINALS));
        if (threatPos != null) {
            final Vec3d tp = threatPos;
            dirs.sort(Comparator.comparingDouble(d -> Vec3d.ofCenter(anchorPos.offset(d)).squaredDistanceTo(tp)));
        }

        // Phase 1: Seal threat-facing direction FULL 2-high FIRST (immediately blocks BOTH melee & skeleton arrows!),
        // then seal remaining cardinal feet-level and head-level walls!
        List<BlockPos> wallOrder = new ArrayList<>(8);
        if (!dirs.isEmpty()) {
            Direction primaryDir = dirs.get(0);
            wallOrder.add(feet.offset(primaryDir));
            wallOrder.add(feet.up().offset(primaryDir));
        }
        for (int dy = 0; dy <= 1; dy++) {
            for (int i = 1; i < dirs.size(); i++) {
                wallOrder.add(feet.up(dy).offset(dirs.get(i)));
            }
        }
        int unplaceableWalls = 0;
        for (BlockPos target : wallOrder) {
            if (isSolidWall(world.getBlockState(target))) continue;

            // Check if a hostile mob is standing inside this target wall cell!
            for (LivingEntity blocker : perception.visibleHostiles()) {
                if (blocker.isAlive() && blocker.getBoundingBox().intersects(new Box(target))) {
                    abortShelter(100);
                    return false;
                }
            }

            // Skip wall cells hanging over air/ravine with no adjacent placement face so we seal supported walls first!
            if (!world.getBlockState(target).isReplaceable() || motor.findPlacementHit(target) == null) {
                unplaceableWalls++;
                continue;
            }

            if (placeDefense(target, blockSlot)) {
                shelterRequest.placed(target);
                shelterBlocksPlaced++;
                shelterBlockedTicks = 0;
                perception.recordObserved(target, world.getBlockState(target), false);
            } else {
                shelterBlockedTicks++;
                if (shelterBlockedTicks > 24 && canBurrowDown(world, feet)) {
                    shelterMode = CombatPlanner.ShelterMode.BURROW_DOWN;
                    shelterStartY = feet.getY();
                    shelterBlockedTicks = 0;
                    activeStatus = "switching to emergency burrow";
                    return true;
                }
                if (shelterBlockedTicks > 48) {
                    abortShelter(100);
                    activeStatus = "leaving unsealable ledge";
                    return false;
                }
            }
            activeStatus = "sealing emergency shelter walls";
            return true;
        }
        // Remaining open walls hang over a drop with no placement face: burrow down into rock ledge or exit cleanly!
        if (unplaceableWalls > 0) {
            shelterBlockedTicks++;
            if (canBurrowDown(world, feet)) {
                shelterMode = CombatPlanner.ShelterMode.BURROW_DOWN;
                shelterStartY = feet.getY();
                shelterBlockedTicks = 0;
                activeStatus = "burrowing into ledge for shelter";
                return true;
            }
            if (shelterBlockedTicks > 30) {
                abortShelter(100);
                activeStatus = "leaving unsealable ledge";
                return false;
            }
        }

        // Phase 2: Spider-proof & arrow-proof ROOF at feet.up(2)!
        BlockPos roof = feet.up(2);
        if (!isSolidWall(world.getBlockState(roof))) {
            if (!world.getBlockState(roof).isReplaceable()) {
                abortShelter(100);
                activeStatus = "leaving an incomplete shelter roof";
                return false;
            }
            if (motor.findPlacementHit(roof) != null) {
                if (placeDefense(roof, blockSlot)) {
                    shelterRequest.placed(roof);
                    shelterBlocksPlaced++;
                    perception.recordObserved(roof, world.getBlockState(roof), false);
                }
                activeStatus = "capping emergency shelter roof";
                return true;
            }
            // No 3-high wall adjacent to roof yet: jump and place ONE support block at feet.up(2).offset(dir)!
            for (Direction d : dirs) {
                BlockPos wallTop = feet.up(1).offset(d);
                BlockPos supportCap = feet.up(2).offset(d);
                if (isSolidWall(world.getBlockState(wallTop)) && world.getBlockState(supportCap).isReplaceable()) {
                    motor.requestJump();
                    Vec3d aim = Vec3d.ofCenter(wallTop).add(0, 0.48, 0);
                    motor.lookAtPoint(aim, Motor.LookMode.FINE);
                    if (placeDefense(supportCap, blockSlot)) {
                        shelterBlocksPlaced++;
                    }
                    activeStatus = "raising shelter roof support";
                    return true;
                }
            }
            // Fallback: burrow 1 block down so walls are naturally 3 high around roof!
            if (canBurrowDown(world, feet)) {
                shelterMode = CombatPlanner.ShelterMode.BURROW_DOWN;
                shelterStartY = feet.getY();
                return true;
            }
        }

        // Check sealed!
        if (isShelterSealed(world, feet)) {
            shelterEverSealed = true;
            shelterEverRoofed = true;
            shelterState = ShelterState.SEALED_HEALING;
            shelterSealedTicks = 0;
            activeStatus = "emergency shelter sealed";
            return true;
        }
        activeStatus = "building emergency shelter";
        return true;
    }

    private boolean tickBurrowDown(ClientPlayerEntity player, ClientWorld world, int blockSlot) {
        BlockPos feet = player.getBlockPos();
        int depth = shelterStartY - feet.getY();

        // Center cleanly over feet column
        double offX = (feet.getX() + 0.5) - player.getX();
        double offZ = (feet.getZ() + 0.5) - player.getZ();
        if (Math.hypot(offX, offZ) > 0.16) {
            motor.moveRelativeToYaw(offX, offZ, false, false);
            motor.requestSneak();
        }

        // A falling player can briefly occupy the intended depth before
        // landing. Never cap that column over a changed or partial floor.
        if (!player.isOnGround()) {
            activeStatus = "settling on the burrow floor";
            return true;
        }
        if (!isSolidWall(world.getBlockState(feet.down()))) {
            abortShelter(100);
            activeStatus = "leaving an unsupported burrow open";
            return false;
        }

        // Check if we already have solid surrounding walls AND a side support for roof at feet.up(2)!
        boolean wallsClosed = allCardinalWallsSolid(world::getBlockState, feet, 0) && allCardinalWallsSolid(world::getBlockState, feet, 1);
        boolean canCapNow = wallsClosed && motor.findPlacementHit(feet.up(2)) != null;

        // A two-deep trench on level ground has sky over its first horizontal cut.
        // Prefer a third layer when the pressure has eased; otherwise take the immediate cap.
        boolean needDeeperCover = depth == 2 && shelterThreatKnown && perception.visibleHostiles().isEmpty()
            && player.getHungerManager().getFoodLevel() < 18 && GuiHands.countEdibleFood(player, true) == 0
            && lastTickSeen - perception.lastAttackTick() > 30 && !perception.hasIncomingArrow();
        if (depth >= 3 || (canCapNow && (!needDeeperCover || !canBurrowDown(world, feet)))) {
            BlockPos roof = feet.up(2);
            if (!isSolidWall(world.getBlockState(roof))) {
                if (world.getBlockState(roof).isReplaceable() && placeDefense(roof, blockSlot)) {
                    shelterRequest.placed(roof);
                    shelterBlocksPlaced++;
                    shelterBlockedTicks = 0;
                    perception.recordObserved(roof, world.getBlockState(roof), false);
                } else {
                    shelterBlockedTicks++;
                    if (shelterBlockedTicks > 28) {
                        abortShelter(100);
                        activeStatus = "leaving blocked burrow";
                        return false;
                    }
                }
                activeStatus = "capping emergency burrow";
                return true;
            }
            if (isShelterSealed(world, feet)) {
                shelterEverSealed = true;
                shelterEverRoofed = true;
                shelterAnchor = feet.toImmutable();
                shelterState = ShelterState.SEALED_HEALING;
                shelterSealedTicks = 0;
                activeStatus = "emergency burrow sealed";
                return true;
            }
            // Any side still open (e.g. stepped down into a hillside) -> finish sealing with BOX_OR_CORNER
            shelterMode = CombatPlanner.ShelterMode.BOX_OR_CORNER;
            shelterAnchor = feet.toImmutable();
            return true;
        }

        // Dig next block directly underfoot (checking safety first!)
        BlockPos under = feet.down();
        if (!canBurrowDown(world, feet)) {
            shelterMode = CombatPlanner.ShelterMode.BOX_OR_CORNER;
            shelterAnchor = feet.toImmutable();
            return true;
        }
        motor.mineBlock(under, true, false);
        activeStatus = "burrowing emergency shelter (" + depth + "/3)";
        return true;
    }

    private boolean tickShelterSealedHealing(ClientPlayerEntity player, ClientWorld world) {
        shelterSealedTicks++;
        BlockPos feet = player.getBlockPos();

        // Repair any breached wall or roof immediately (e.g. if a creeper damaged a wall)
        if (!isShelterSealed(world, feet)) {
            shelterState = ShelterState.BUILDING;
            shelterAnchor = feet.toImmutable();
            shelterMode = CombatPlanner.ShelterMode.BOX_OR_CORNER;
            return tickShelterBuild(player, world);
        }

        // Eat carried food to recover health & hunger safely inside!
        if (usingFood(player)) {
            motor.requestHoldUse();
            activeStatus = "eating inside sealed shelter";
            return true;
        }
        int foodLevel = player.getHungerManager().getFoodLevel();
        float hp = player.getHealth();
        int foodSlot = foodLevel < 20 ? mealSlot(player, foodLevel, true) : -1;
        boolean canEatNow = foodLevel < 20 && (hp < 18.5f || foodLevel <= 16);
        if (canEatNow && foodSlot >= 0) {
            if (foodSlot < 9) {
                player.getInventory().selectedSlot = foodSlot;
                motor.requestHoldUse();
                activeStatus = "eating inside sealed shelter";
                return true;
            }
            var item = player.getInventory().getStack(foodSlot).getItem();
            gui.startHotbarSwap(st -> st.isOf(item));
            gui.tick();
            activeStatus = "grabbing food in shelter";
            return true;
        }

        boolean canHealInside = foodLevel >= 18 || foodSlot >= 0;
        boolean recoveringHp = hp < 16.5f && canHealInside;
        boolean holdForStrategist = (combatStance == CombatPlanner.CombatStance.SHELTER || manualShelterTicks > 0)
            && hp < 14 && (canHealInside || perception.hasIncomingArrow() || lastTickSeen - perception.lastAttackTick() < 30);
        boolean burrowed = feet.getY() < shelterStartY;
        // If we burrowed down with NO food to heal, don't sit idle for 5 seconds healing 0 HP —
        // immediately dig an underground escape tunnel away from the mobs!
        boolean holdMinSafety = shelterSealedTicks < (hp < 14 && canHealInside ? 60 : 20);

        if ((holdForStrategist || recoveringHp || holdMinSafety) && shelterSealedTicks < 320) {
            // Discrete natural glances inside shelter while regenerating HP (never sinusoidal!)
            motor.lookAroundHumanized(player.getYaw(), 4f, 14f, 4f, shelterSealedTicks, Motor.LookMode.SCAN);
            activeStatus = recoveringHp ? "healing inside sealed shelter" : "holding inside sealed shelter";
            return true;
        }

        // Choose exit direction AWAY from live + remembered threats!
        unsealDir = pickSafeUnsealDir(player, world, feet);
        if (unsealDir == null) {
            abortShelter(100);
            return false;
        }
        burrowPillarBase = null;
        burrowRoofWaitTicks = 0;

        // If burrowed underground and threats were overhead/nearby (or we couldn't heal up to >= 16 HP),
        // dig a clean horizontal escape tunnel away from the mobs and surface elsewhere instead of popping straight back into them!
        if (burrowed && (shelterThreatKnown || hp < 16.0f || !canHealInside)) {
            shelterState = ShelterState.TUNNEL_ESCAPE;
            tunnelOrigin = feet.toImmutable();
            tunnel = new TunnelSafety();
            tunnelTargetSteps = hp < 14.0f ? 6 : 4;
            activeStatus = "tunneling away from threats (" + unsealDir.getName() + ")";
            return true;
        }

        // Ready to safely unseal and exit away from threats!
        shelterState = ShelterState.UNSEALING;
        shelterUnsealTicks = 0;
        activeStatus = "unsealing shelter away from threats";
        return true;
    }

    /**
     * Dig a 2-high horizontal escape tunnel away from the enemies, then staircase cleanly back up
     * to `shelterStartY` several blocks away from where we burrowed!
     */
    private boolean tickShelterTunnelEscape(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        int distance = Math.abs(feet.getX() - tunnelOrigin.getX()) + Math.abs(feet.getZ() - tunnelOrigin.getZ());
        if (feet.getY() >= shelterStartY && distance >= 3 && player.isOnGround()) {
            leaveShelter(player, 40);
            return false;
        }
        if (player.isTouchingWater() || feet.getY() < tunnelOrigin.getY()) {
            abortShelter(100);
            return false;
        }
        if (tunnelPlug != null) return resealTunnel(player, world, feet);
        if (!player.isOnGround()) {
            if (stairLanding != null) {
                motor.moveToward(Vec3d.ofBottomCenter(stairLanding), false, false, false, true);
            }
            activeStatus = "landing on escape stair";
            return true;
        }
        stairLanding = null;

        BlockPos next = feet.offset(unsealDir);
        if (distance >= tunnelTargetSteps) return climbEscapeStair(player, world, feet, next);
        BlockPos ceiling = feet.up(2);
        if (tunnelCover(world, ceiling) != CombatPlanner.CellKind.SOLID) {
            if (!tunnel.allow(TunnelSafety.Action.CAP, ceiling.asLong()) || !placeTunnelCover(world, ceiling)) {
                abortShelter(100);
                return false;
            }
            activeStatus = "repairing escape tunnel roof";
            return true;
        }

        // Only inspect the next ceiling once its underside is exposed. Previously witnessed
        // open sky is a reason to turn before removing even the top half of the wall.
        BlockPos head = next.up(), roof = head.up();
        CombatPlanner.CellKind headKind = tunnelFace(world, head);
        CombatPlanner.CellKind feetKind = tunnelFace(world, next);
        boolean openHead = headKind == CombatPlanner.CellKind.PASSABLE;
        boolean openFeet = feetKind == CombatPlanner.CellKind.PASSABLE;
        CombatPlanner.CellKind cover = openHead ? exposedCover(player, world, roof, Direction.DOWN)
            : perception.combatFlowProbe().probe(roof.getX(), roof.getY(), roof.getZ());
        TunnelSafety.Action action = TunnelSafety.next(headKind, feetKind, cover,
            openHead && closedTunnelSides(player, world, head),
            openFeet && closedTunnelSides(player, world, next)
                && exposedCover(player, world, next.down(), Direction.UP) == CombatPlanner.CellKind.SOLID);
        if (action == TunnelSafety.Action.RESEAL || !tunnel.allow(action, next.asLong())) {
            tunnelPlug = next;
            return resealTunnel(player, world, feet);
        }
        switch (action) {
            case CAP -> {
                if (!placeTunnelCover(world, roof)) {
                    tunnelPlug = next;
                    return resealTunnel(player, world, feet);
                }
                activeStatus = "covering exposed tunnel roof";
            }
            case CUT_HEAD, CUT_FEET -> {
                motor.mineBlock(action == TunnelSafety.Action.CUT_HEAD ? head : next, false, false);
                activeStatus = "digging escape tunnel (" + distance + "/" + tunnelTargetSteps + ")";
            }
            case ADVANCE -> {
                motor.moveToward(Vec3d.ofBottomCenter(next), false, false, false, true);
                activeStatus = "moving through covered escape tunnel";
            }
        }
        return true;
    }

    private CombatPlanner.CellKind tunnelFace(ClientWorld world, BlockPos pos) {
        if (!isSafeTunnelBlock(world, pos)) return CombatPlanner.CellKind.HAZARD;
        return Perception.isPassable(world.getBlockState(pos)) ? CombatPlanner.CellKind.PASSABLE : CombatPlanner.CellKind.SOLID;
    }

    private static CombatPlanner.CellKind tunnelCover(ClientWorld world, BlockPos pos) {
        BlockState state = world.getBlockState(pos);
        if (isSolidWall(state)) return CombatPlanner.CellKind.SOLID;
        if (state.getFluidState().isEmpty() && !Perception.isHazardBlock(state)
                && (state.isAir() || state.isReplaceable())) return CombatPlanner.CellKind.PASSABLE;
        return CombatPlanner.CellKind.HAZARD;
    }

    private static CombatPlanner.CellKind exposedCover(ClientPlayerEntity player, ClientWorld world,
                                                        BlockPos pos, Direction face) {
        Vec3d end = Vec3d.ofCenter(pos).add(Vec3d.of(face.getVector()).multiply(0.48));
        BlockHitResult hit = world.raycast(new net.minecraft.world.RaycastContext(player.getEyePos(), end,
            net.minecraft.world.RaycastContext.ShapeType.COLLIDER, net.minecraft.world.RaycastContext.FluidHandling.ANY, player));
        if (hit.getType() == HitResult.Type.BLOCK && !hit.getBlockPos().equals(pos)) return CombatPlanner.CellKind.UNKNOWN;
        return tunnelCover(world, pos);
    }

    private boolean closedTunnelSides(ClientPlayerEntity player, ClientWorld world, BlockPos exposed) {
        for (Direction side : CARDINALS) {
            if (side == unsealDir.getOpposite()) continue;
            if (exposedCover(player, world, exposed.offset(side), side.getOpposite()) != CombatPlanner.CellKind.SOLID) return false;
        }
        return true;
    }

    /** A use receipt is not a roof. The caller must observe a solid block on a later tick. */
    private boolean placeTunnelCover(ClientWorld world, BlockPos pos) {
        int slot = motor.findHotbarShelterBlock();
        if (slot < 0 || !world.getBlockState(pos).isReplaceable() || motor.findPlacementHit(pos) == null) return false;
        if (placeDefense(pos, slot) && tunnelCover(world, pos) == CombatPlanner.CellKind.SOLID) {
            shelterBlocksPlaced++;
            perception.recordObserved(pos, world.getBlockState(pos), false);
        }
        return true;
    }

    private boolean resealTunnel(ClientPlayerEntity player, ClientWorld world, BlockPos feet) {
        for (int dy = 1; dy >= 0; dy--) {
            BlockPos gap = tunnelPlug.up(dy);
            if (tunnelCover(world, gap) == CombatPlanner.CellKind.SOLID) continue;
            if (!tunnel.allow(TunnelSafety.Action.RESEAL, gap.asLong()) || !placeTunnelCover(world, gap)) {
                abortShelter(100);
                return false;
            }
            activeStatus = "closing breached escape tunnel";
            return true;
        }
        // Never uncap the original burrow as the automatic fallback to a failed dig.
        tunnelPlug = null;
        failedExits.add(unsealDir);
        unsealDir = pickSafeUnsealDir(player, world, feet);
        if (unsealDir == null) {
            abortShelter(100);
            return false;
        }
        activeStatus = "rerouting covered escape";
        return true;
    }

    private boolean climbEscapeStair(ClientPlayerEntity player, ClientWorld world, BlockPos feet, BlockPos step) {
        BlockPos landing = step.up();
        if (!isSolidWall(world.getBlockState(step)) || !isSafeTunnelBlock(world, landing)
                || !isSafeTunnelBlock(world, feet.up(2))) {
            tunnelPlug = step;
            return resealTunnel(player, world, feet);
        }
        BlockPos cut = !Perception.isPassable(world.getBlockState(landing)) ? landing
            : !Perception.isPassable(world.getBlockState(feet.up(2))) ? feet.up(2) : landing.up();
        if (!isSafeTunnelBlock(world, cut)) {
            tunnelPlug = step;
            return resealTunnel(player, world, feet);
        }
        boolean walk = Perception.isPassable(world.getBlockState(cut));
        if (!tunnel.allow(walk ? TunnelSafety.Action.ADVANCE : TunnelSafety.Action.CLEAR_STAIR, cut.asLong())) {
            tunnelPlug = step;
            return resealTunnel(player, world, feet);
        }
        if (walk) {
            stairLanding = landing;
            motor.moveToward(Vec3d.ofBottomCenter(landing), false, true, false, true);
            activeStatus = "climbing escape staircase";
        } else {
            motor.mineBlock(cut, false, false);
            activeStatus = "digging escape staircase up";
        }
        return true;
    }

    private boolean isSafeTunnelBlock(ClientWorld world, BlockPos pos) {
        BlockState st = world.getBlockState(pos);
        if (Perception.isUnbreakable(st) || Perception.isHazardBlock(st)) return false;
        if (!st.getFluidState().isEmpty()) return false;
        return !perception.isNearKnownLava(pos.getX(), pos.getY(), pos.getZ())
            && !perception.isNearKnownFluidAboveOrSide(pos.getX(), pos.getY(), pos.getZ());
    }

    /** True when a hostile bounding box overlaps the player's 1x1 shelter column (optionally including the roof cell). */
    static boolean isIntruderInShelterColumn(
        double minX, double minY, double minZ,
        double maxX, double maxY, double maxZ,
        int feetX, int feetY, int feetZ,
        boolean includeRoof
    ) {
        double colMaxY = feetY + (includeRoof ? 2.95 : 1.95);
        return maxX > feetX - 0.15 && minX < feetX + 1.15
            && maxY > feetY - 0.20 && minY < colMaxY
            && maxZ > feetZ - 0.15 && minZ < feetZ + 1.15;
    }

    /** True when trapped with an in-reach visible non-swelling hostile and unable to shelter — fight back instead of bumping into walls! */
    static boolean shouldFightInsteadOfBlockedFlee(
        boolean trapped, boolean hasLiveTarget, double rangeToBox, boolean creeperSwelling
    ) {
        return trapped && hasLiveTarget && !creeperSwelling && rangeToBox <= 2.95;
    }

    private LivingEntity findVisibleShelterIntruder(BlockPos feet, boolean includeRoof) {
        for (LivingEntity e : perception.visibleHostiles()) {
            if (e == null || !e.isAlive()) continue;
            Box box = e.getBoundingBox();
            if (isIntruderInShelterColumn(
                    box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ,
                    feet.getX(), feet.getY(), feet.getZ(), includeRoof)) {
                return e;
            }
        }
        return null;
    }

    static boolean shouldPlaceBurrowPillarBlock(double playerY, BlockPos pillarBase) {
        return pillarBase != null && playerY >= pillarBase.getY() + 1.01;
    }

    /** Wait briefly after breaking a burrow roof so the falling item drop reaches inventory before pillar-out checks. */
    static boolean shouldWaitForUnsealedRoofDrop(int hotbarBlockSlot, int roofWaitTicks) {
        return hotbarBlockSlot < 0 && roofWaitTicks < 16;
    }

    /** True only when sheltering actually protects against a present threat or allows healing (food >= 18 or carried food). */
    static boolean isShelterUseful(int visibleThreats, boolean incomingArrow, float health, int foodLevel, int edibleFood) {
        if (visibleThreats > 0 || incomingArrow) return true;
        return health < 12.0f && (foodLevel >= 18 || edibleFood > 0);
    }

    /** Only allow eating raw meat in genuine starvation or critical-HP emergencies when cooking isn't immediately available. */
    static boolean shouldAllowEmergencyRawFood(float health, int foodLevel, boolean canCookSoon) {
        if (foodLevel <= 4) return true;
        return health <= 7.0f && foodLevel < 18 && !canCookSoon;
    }

    private boolean tickShelterUnseal(ClientPlayerEntity player, ClientWorld world) {
        shelterUnsealTicks++;
        BlockPos feet = player.getBlockPos();
        boolean escapedBox = shelterAnchor != null && feet.getY() >= shelterStartY && feet.getSquaredDistance(shelterAnchor) >= 3.5;
        if (escapedBox && player.isOnGround()) {
            leaveShelter(player, 0);
            return false;
        }
        if (shelterUnsealTicks > 140) {
            abortShelter(0);
            return false;
        }

        // If burrowed underground (startY > feet.y) or mid-jump on the final pillar step, break overhead cap and pillar out!
        if (feet.getY() < shelterStartY || burrowPillarBase != null) {
            if (burrowPillarBase != null) {
                boolean placedSolid = Perception.isSolidSupport(world.getBlockState(burrowPillarBase));
                boolean landedHigher = player.isOnGround() && feet.getY() > burrowPillarBase.getY();
                if (placedSolid || landedHigher) {
                    burrowPillarBase = null;
                    if (feet.getY() >= shelterStartY && player.isOnGround()) {
                        leaveShelter(player, 0);
                        return false;
                    }
                    activeStatus = "pillaring out of burrow";
                    return true;
                }
            }
            if (burrowPillarBase == null) {
                if (feet.getY() >= shelterStartY) {
                    leaveShelter(player, 0);
                    return false;
                }
                if (!player.isOnGround()) {
                    activeStatus = "pillaring out of burrow";
                    return true;
                }
                burrowPillarBase = feet.toImmutable();
            }

            BlockPos roof = burrowPillarBase.up(2);
            if (!Perception.isPassable(world.getBlockState(roof))) {
                burrowRoofWaitTicks = 0;
                motor.mineBlock(roof, true, false);
                activeStatus = "unsealing burrow roof";
                return true;
            }
            int blockSlot = motor.findHotbarShelterBlock();
            if (blockSlot < 0 && Motor.countShelterBlocks(player) > 0) {
                gui.startHotbarSwap(Motor::isShelterBlock);
                gui.tick();
                activeStatus = "grabbing pillar block";
                return true;
            }
            if (shouldWaitForUnsealedRoofDrop(blockSlot, burrowRoofWaitTicks)) {
                burrowRoofWaitTicks++;
                activeStatus = "collecting unsealed roof block";
                return true;
            }
            if (blockSlot >= 0) {
                burrowRoofWaitTicks = 0;
                Vec3d center = Vec3d.ofBottomCenter(burrowPillarBase);
                if (Math.hypot(player.getX() - center.x, player.getZ() - center.z) > 0.15) {
                    motor.moveToward(center, false, false, true, false);
                } else {
                    Vec3d downPoint = new Vec3d(burrowPillarBase.getX() + 0.5, burrowPillarBase.getY() - 0.01, burrowPillarBase.getZ() + 0.5);
                    motor.lookAtPoint(downPoint, Motor.LookMode.FINE);
                    boolean aimedAtFloor = player.getPitch() >= 84.0f
                        && client.crosshairTarget instanceof net.minecraft.util.hit.BlockHitResult bhr
                        && bhr.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK
                        && bhr.getBlockPos().equals(burrowPillarBase.down())
                        && bhr.getSide() == Direction.UP;
                    if (aimedAtFloor) {
                        if (player.isOnGround()) {
                            motor.requestJump();
                        }
                        if (shouldPlaceBurrowPillarBlock(player.getY(), burrowPillarBase)) {
                            payDefense(burrowPillarBase, blockSlot,
                                () -> motor.placeBlockAgainst(burrowPillarBase.down(), Direction.UP, downPoint, blockSlot));
                        }
                    }
                }
                activeStatus = "pillaring out of burrow";
                return true;
            }
            // No shelter block available even after waiting for the roof drop: carve a 2-high side exit instead of
            // abandoning the player at the bottom of the burrow!
            burrowPillarBase = null;
            shelterAnchor = feet.toImmutable();
            shelterStartY = feet.getY();
        }

        // Surface box/corner: break 2-high exit on unsealDir and walk out!
        BlockPos exitHead = shelterAnchor.up().offset(unsealDir);
        BlockPos exitFeet = shelterAnchor.offset(unsealDir);
        if (!Perception.isPassable(world.getBlockState(exitHead))) {
            motor.mineBlock(exitHead, true, false);
            activeStatus = "unsealing shelter exit";
            return true;
        }
        if (!Perception.isPassable(world.getBlockState(exitFeet))) {
            motor.mineBlock(exitFeet, true, false);
            activeStatus = "unsealing shelter exit";
            return true;
        }
        motor.moveToward(Vec3d.ofBottomCenter(exitFeet.offset(unsealDir)), false, player.horizontalCollision, false, true);
        activeStatus = "exiting shelter";
        return true;
    }

    private Direction pickSafeUnsealDir(ClientPlayerEntity player, ClientWorld world, BlockPos feet) {
        // Prefer breaking out / tunneling OPPOSITE both live threats and the remembered threat vector when we sealed!
        List<CombatPlanner.ThreatInfo> threats = perception.activeThreats(player);
        Direction best = null;
        float bestScore = Float.POSITIVE_INFINITY;
        for (Direction d : CARDINALS) {
            if (failedExits.contains(d)) continue;
            BlockPos p0 = feet.offset(d);
            BlockPos p1 = feet.up().offset(d);
            BlockState s0 = world.getBlockState(p0);
            BlockState s1 = world.getBlockState(p1);
            if (!failedExits.isEmpty() && (!isSolidWall(s0) || !isSolidWall(s1))) continue;
            if (!isSafeTunnelBlock(world, p0) || !isSafeTunnelBlock(world, p1)) continue;
            float score = s0.getHardness(world, p0) + s1.getHardness(world, p1);
            if (s0.isToolRequired() && !Motor.hasDigTool(player)) score += 30.0f;
            if (s1.isToolRequired() && !Motor.hasDigTool(player)) score += 30.0f;
            if (shelterThreatKnown) {
                // Strong penalty for heading back toward where the enemies were when we entered shelter!
                double memDot = shelterThreatDirX * d.getOffsetX() + shelterThreatDirZ * d.getOffsetZ();
                score += (float) (memDot * 80.0);
            }
            for (CombatPlanner.ThreatInfo t : threats) {
                double dx = t.x() - player.getX();
                double dz = t.z() - player.getZ();
                double len = Math.hypot(dx, dz);
                if (len > 0.2 && len < 14.0) {
                    double dot = (dx * d.getOffsetX() + dz * d.getOffsetZ()) / len;
                    if (dot > 0.1) {
                        score += (float) (dot * 75.0);
                    }
                }
            }
            if (score < bestScore) {
                bestScore = score;
                best = d;
            }
        }
        return best;
    }

    private boolean canBurrowDown(ClientWorld world, BlockPos feet) {
        BlockPos under = feet.down();
        BlockState st = world.getBlockState(under);
        if (!isSolidWall(st) || Perception.isUnbreakable(st)) {
            return false;
        }
        // Never burrow through tree canopies (leaves) or 1-block-thick bridges/ledges with air underneath!
        if (st.isIn(net.minecraft.registry.tag.BlockTags.LEAVES)) {
            return false;
        }
        BlockState under2 = world.getBlockState(feet.down(2));
        if (!isSolidWall(under2) || under2.isIn(net.minecraft.registry.tag.BlockTags.LEAVES)) {
            return false;
        }
        if (perception.isNearKnownLava(under.getX(), under.getY(), under.getZ())
                || perception.isNearKnownFluidAboveOrSide(under.getX(), under.getY(), under.getZ())) {
            return false;
        }
        return st.getHardness(world, under) <= 5.0f;
    }

    static boolean isSolidWall(BlockState st) {
        return Perception.isSolidSupport(st)
            && st.isFullCube(net.minecraft.world.EmptyBlockView.INSTANCE, BlockPos.ORIGIN);
    }

    /** Walking support can be a slab or stair. Only use full collision
     * cubes to break an archer's line or establish a sealed shelter. */
    private CombatPlanner.CellProbe coverProbe() {
        var terrain = perception.combatFlowProbe();
        return (x, y, z) -> {
            var cell = terrain.probe(x, y, z);
            if (cell == CombatPlanner.CellKind.SOLID && !isSolidWall(perception.getObserved(x, y, z)))
                return CombatPlanner.CellKind.UNKNOWN;
            return cell;
        };
    }

    static boolean canBuildBoxAt(BlockPos feet, Function<BlockPos, BlockState> blocks) {
        if (!isSolidWall(blocks.apply(feet.down())) || !canEnclose(blocks.apply(feet.up(2)))) return false;
        for (Direction side : CARDINALS) {
            BlockPos wall = feet.offset(side);
            if (!canEnclose(blocks.apply(wall)) || !canEnclose(blocks.apply(wall.up()))) return false;
        }
        return true;
    }

    private static boolean canEnclose(BlockState state) {
        return isSolidWall(state) || Pathfinder.dry(state) && state.isReplaceable();
    }

    private static boolean allCardinalWallsSolid(Function<BlockPos, BlockState> blocks, BlockPos feet, int dy) {
        for (Direction d : CARDINALS) {
            if (!isSolidWall(blocks.apply(feet.up(dy).offset(d)))) return false;
        }
        return true;
    }

    static boolean isShelterRoofed(ClientWorld world, BlockPos feet) {
        return isSolidWall(world.getBlockState(feet.up(2)));
    }

    static boolean isShelterSealed(ClientWorld world, BlockPos feet) {
        return sealedAt(feet, world::getBlockState);
    }

    static boolean sealedAt(BlockPos feet, Function<BlockPos, BlockState> blocks) {
        return isSolidWall(blocks.apply(feet.down())) && isSolidWall(blocks.apply(feet.up(2)))
            && allCardinalWallsSolid(blocks, feet, 0) && allCardinalWallsSolid(blocks, feet, 1);
    }

    // ===================== ENVIRONMENT / STEP SAFETY HELPERS =====================

    private void closeScreenIfOpen() {
        if (client.currentScreen != null || gui.isBusy()) {
            recoverySwap = false;
            combatSwap = false;
            if (gui.state() == GuiHands.State.IDLE) gui.closeOpenScreen();
            else gui.abort();
        }
    }

    private boolean escapeMenu() {
        if (client.currentScreen == null && !gui.isBusy()
                && client.player.currentScreenHandler == client.player.playerScreenHandler) return true;
        recoverySwap = combatSwap = false;
        return gui.escapeDanger();
    }

    /** A last-tick clutch cannot wait for the foreground task's later interrupt.
     * Cancel a draw with its original slot still selected. Only close this menu. */
    static boolean prepareClutch(MinecraftClient client, GuiHands gui, ClientPlayerEntity player,
                                 ClientWorld world, int slot) {
        var interaction = client.interactionManager;
        var menu = client.currentScreen;
        var handler = player.currentScreenHandler;
        return prepareClutch(
            () -> interaction != null && interaction == client.interactionManager
                && client.player == player && client.world == world && player.getWorld() == world
                && player.isAlive() && !player.isRemoved() && !world.getDimension().ultrawarm()
                && slot >= 0 && slot < 9 && player.getInventory().getStack(slot).isOf(Items.WATER_BUCKET),
            () -> {
                if (player.isUsingItem()) RangedSkill.interruptUse(player, interaction);
            },
            () -> client.currentScreen == menu && player.currentScreenHandler == handler && gui.escapeDanger(),
            () -> client.currentScreen == null && player.currentScreenHandler == player.playerScreenHandler
                && !player.isUsingItem());
    }

    static boolean prepareClutch(BooleanSupplier current, Runnable release, BooleanSupplier close,
                                 BooleanSupplier ready) {
        if (!current.getAsBoolean()) return false;
        release.run();
        return current.getAsBoolean() && close.getAsBoolean() && current.getAsBoolean() && ready.getAsBoolean();
    }

    private boolean escapeSpill(ClientPlayerEntity player, ClientWorld world, int tick) {
        var escape = breach.escape(player.getPos(), player.isOnGround(),
            LavaBreach.sight(client, perception), world.getDimension().ultrawarm());
        if (escape == null) return false;
        abortShelter(40);
        if (!escapeMenu()) {
            activeStatus = "closing menu to escape lava";
            return true;
        }
        if (player.isUsingItem() && client.interactionManager != null) {
            RangedSkill.interruptUse(player, client.interactionManager);
        }
        BlockPos step = escape.step();
        if (step != null) {
            // Hold the view while backing down a stair or strafing. Keep the usual
            // footing guard in charge of the actual stride, including the landing.
            motor.clearAim();
            motor.moveRelativeToYaw(step.getX() + .5 - player.getX(), step.getZ() + .5 - player.getZ(), false, false);
            activeStatus = "moving clear of spreading lava";
        } else {
            motor.requestSneak();
            if (player.isOnGround() && tryQuench(player, world, tick)) activeStatus = "quenching incoming lava";
            else activeStatus = "no dry step away from lava";
        }
        return true;
    }

    private SafeDescent.WaterPickup emergencyWater;
    private int waterPlacedAt;
    private int quenchAimTicks;

    private boolean hasCloseHostileThreat(ClientPlayerEntity player, double maxDist) {
        if (perception == null || player == null) return false;
        double maxSq = maxDist * maxDist;
        for (var m : perception.visibleHostiles()) {
            if (m != null && m.isAlive() && player.squaredDistanceTo(m) <= maxSq) {
                return true;
            }
        }
        return false;
    }

    /** Picks a solid adjacent block (rim or floor) to pour quench water onto instead of aiming straight into lava. */
    static BlockPos findLavaEscapeWaterSupport(BlockPos feet, java.util.function.Predicate<BlockPos> isSolidSupport,
                                               java.util.function.Predicate<BlockPos> isLava) {
        if (!isLava.test(feet) && isSolidSupport.test(feet.down())) {
            return feet.down();
        }
        for (Direction d : Direction.Type.HORIZONTAL) {
            BlockPos side = feet.offset(d);
            if (isSolidSupport.test(side)) return side;
        }
        for (Direction d : Direction.Type.HORIZONTAL) {
            BlockPos rimFloor = feet.offset(d).down();
            if (!isLava.test(feet.offset(d)) && isSolidSupport.test(rimFloor)) return rimFloor;
        }
        for (Direction d : Direction.Type.HORIZONTAL) {
            BlockPos sideUp = feet.offset(d).up();
            if (isSolidSupport.test(sideUp)) return sideUp;
        }
        return null;
    }

    private void handleLavaEscape(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        tryQuench(player, world, currentTick);
        // A dry rim bordering lava is exactly where we need to go. Always hold
        // jump while swimming in lava, including when not touching the bottom.
        Vec3d bank = findSafeEscapeDirection(player.getBlockPos());
        if (bank != null) motor.moveToward(bank, true, true, false, false);
        motor.requestJump();
    }

    private boolean leaveFire(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        var sight = LavaBreach.sight(client, perception);
        BlockPos flame = FireContact.touching(player.getBoundingBox(), sight);
        if (flame == null) return false;
        if (!escapeMenu()) {
            activeStatus = "closing screen to escape fire";
            return true;
        }
        if (player.isUsingItem() && client.interactionManager != null)
            RangedSkill.interruptUse(player, client.interactionManager);
        var step = FireContact.exit(player.getPos(), sight);
        if (step != null) {
            motor.moveToward(Vec3d.ofBottomCenter(step), false, false, true, false);
            activeStatus = "moving clear of fire";
            return true;
        }
        // The center may be over a drop with only the heel still
        // supported. A crouched punch is safer than a blind sidestep.
        motor.requestSneak();
        motor.putOutFire(flame);
        activeStatus = "putting out fire at the edge";
        return true;
    }

    private boolean tickExtinguish(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (player.isTouchingWater() || !player.isOnGround() || world.getDimension().ultrawarm()) return false;
        boolean threatened = perception.hasIncomingArrow() || hasCloseHostileThreat(player, 6.0)
            || currentTick - perception.lastAttackTick() < 10;
        int waterSlot = motor.findHotbarItem(Items.WATER_BUCKET);
        if (!threatened && !player.isUsingItem()) {
            BlockPos step = findQuenchStep(player.getBlockPos(), waterSlot >= 0 ? 1 : 4, this::floodSight);
            if (step != null) {
                motor.moveToward(Vec3d.ofBottomCenter(step), false, false, false, false);
                activeStatus = "stepping into water to extinguish fire";
                return true;
            }
        }
        if (emergencyWater != null) return false;
        if (quenchAimTicks < 16 && tryQuench(player, world, currentTick)) {
            quenchAimTicks++;
            activeStatus = "extinguishing fire";
            return true;
        }
        if (waterSlot < 0 && !threatened && !player.isUsingItem()
                && startRecoverySwap(player, st -> st.isOf(Items.WATER_BUCKET), true)) {
            activeStatus = "moving water to hotbar";
            return true;
        }
        return false;
    }

    /** Only walk to water across a short, witnessed level path with a floor and air above. */
    static BlockPos findQuenchStep(BlockPos start, int steps, Function<BlockPos, FloodResponse.Cell> sight) {
        return findDrownEscapeStep(start, steps, pos -> {
            if (pos.getY() != start.getY()) return false;
            FloodResponse.Cell cell = sight.apply(pos);
            return (cell == FloodResponse.Cell.AIR || cell == FloodResponse.Cell.WATER)
                && sight.apply(pos.up()) == FloodResponse.Cell.AIR
                && sight.apply(pos.down()) == FloodResponse.Cell.WALL;
        }, pos -> sight.apply(pos) == FloodResponse.Cell.WATER, steps);
    }

    private boolean tryQuench(ClientPlayerEntity player, ClientWorld world, int currentTick) {
        if (emergencyWater != null || world.getDimension().ultrawarm()) return false;
        int slot = motor.findHotbarItem(Items.WATER_BUCKET);
        if (slot < 0) return false;
        BlockPos feet = player.getBlockPos();
        BlockPos support = findLavaEscapeWaterSupport(feet, p -> {
            BlockState block = perception.getObserved(p);
            if (!Perception.isSolidSupport(block) || block.getBlock() instanceof net.minecraft.block.FluidFillable) return false;
            BlockPos target = p.getY() > feet.getY() ? feet.up() : p.up();
            BlockState space = perception.getObserved(target);
            return space != null && (space.isAir() || space.isOf(Blocks.FIRE) || space.isOf(Blocks.SOUL_FIRE));
        }, p -> {
            BlockState block = perception.getObserved(p);
            return block != null && block.getFluidState().isIn(FluidTags.LAVA);
        });
        if (support == null) return false;
        BlockPos source = support.getY() > feet.getY() ? feet.up() : support.up();
        Vec3d face = Vec3d.ofCenter(support).lerp(Vec3d.ofCenter(source), 0.5);
        if (player.isUsingItem() && client.interactionManager != null) RangedSkill.interruptUse(player, client.interactionManager);
        motor.lookAtPoint(face, Motor.LookMode.COMBAT);
        if (motor.useBucket(slot, source)) {
            emergencyWater = new SafeDescent.WaterPickup(slot, source);
            waterPlacedAt = currentTick;
        }
        return true;
    }

    private boolean tickReclaimEmergencyWater(ClientPlayerEntity player) {
        if (player.isSubmergedInWater() || player.isUsingItem()
                || !(player.isOnGround() || player.isTouchingWater())
                || !Perception.isSolidSupport(perception.getObserved(player.getBlockPos().down()))) return false;
        BlockPos source = emergencyWater.source;
        if (player.getEyePos().distanceTo(Vec3d.ofCenter(source)) > player.getBlockInteractionRange()) return false;
        BlockState observed = perception.getObserved(source);
        boolean still = observed != null && observed.getFluidState().isIn(FluidTags.WATER)
            && observed.getFluidState().isStill();
        ItemStack slot = player.getInventory().getStack(emergencyWater.slot);
        var step = emergencyWater.next(slot.isOf(Items.BUCKET), slot.isOf(Items.WATER_BUCKET) && observed != null, still);
        if (step == SafeDescent.WaterPickup.Step.CONFIRMED || step == SafeDescent.WaterPickup.Step.EXPIRED) {
            emergencyWater = null;
            return false;
        }
        if (step != SafeDescent.WaterPickup.Step.SCOOP) return false;
        closeScreenIfOpen();
        if (motor.useBucket(emergencyWater.slot, source)) emergencyWater.accepted();
        else motor.lookAtPoint(Vec3d.ofCenter(source), Motor.LookMode.FINE);
        return true;
    }

    private final BreathEscape breathEscape = new BreathEscape();
    private int lastTickSeen;

    private static boolean chargedCrossbow(LivingEntity mob) {
        return mob.getMainHandStack().isOf(Items.CROSSBOW) && CrossbowItem.isCharged(mob.getMainHandStack())
            || mob.getOffHandStack().isOf(Items.CROSSBOW) && CrossbowItem.isCharged(mob.getOffHandStack());
    }

    private List<CombatPlanner.ThreatInfo> filterReachableThreats(List<CombatPlanner.ThreatInfo> raw, int currentTick) {
        var player = client.player;
        raw.removeIf(t -> {
            boolean disengaged = pursuit.disengaged(t, currentTick);
            if (t.occluded()) {
                return disengaged || staleGuard(t);
            }
            if (!disengaged) return false;
            LivingEntity target = perception.findVisibleHostileById(t.entityId());
            double range = Motor.distanceToBox(player.getEyePos(), target.getBoundingBox());
            return pursuit.ignore(t.entityId(), currentTick, range, currentTick - perception.lastAttackTick() <= 2);
        });
        return raw;
    }

    final FloodResponse flood = new FloodResponse();

    private FloodResponse.Cell floodSight(BlockPos pos) {
        return FloodResponse.classify(perception.getObserved(pos));
    }

    private boolean handleFlood(ClientPlayerEntity player, int currentTick) {
        BlockPos feet = player.getBlockPos();
        boolean intentional = emergencyWater != null || (descent != null
            && (descent.isActivelyDescending() || descent.isReactiveClutchActive()));
        FloodResponse.Action action = flood.observe(feet, player.isTouchingWater() || player.isSubmergedInWater(),
            motor.lastBrokenBlock(), motor.lastBrokenTick(), intentional, this::floodSight);
        if (intentional || (action == FloodResponse.Action.NONE && !(player.isSubmergedInWater() && flood.near(feet)))) {
            return false;
        }
        // Never delay actual breath, combat or shelter emergencies for a dry-shaft repair.
        if (player.getAir() < 250 || inShelter() || player.isOnFire() || perception.hasIncomingArrow()
                || currentTick - perception.lastHurtTick() <= 10 || hasCloseHostileThreat(player, 8.0)) {
            flood.stopSealing();
            return false;
        }
        if (action == FloodResponse.Action.DRAIN) {
            activeStatus = "holding below sealed water breach";
            return true;
        }
        if (action == FloodResponse.Action.SEAL) {
            if (gui.isBusy() && flood.swapping()) {
                gui.tick();
                activeStatus = "readying blocks for water breach";
                return true;
            }
            // Dry repairs can wait. Only sacrifice overflow space for an emergency.
            if (!player.isSubmergedInWater() && !gui.canCloseScreen()) {
                flood.stopSealing();
                return false;
            }
            if (!escapeMenu()) {
                activeStatus = "closing menu to seal water breach";
                return true;
            }
            int slot = motor.findHotbarScaffold();
            if (slot < 0 && !flood.swapping()) {
                for (int i = 9; i < 36; i++) {
                    if (!Motor.isScaffoldItem(player.getInventory().getStack(i).getItem())) continue;
                    flood.startSwap();
                    gui.startHotbarSwap(stack -> Motor.isScaffoldItem(stack.getItem()));
                    gui.tick();
                    activeStatus = "readying blocks for water breach";
                    return true;
                }
            }
            if (slot >= 0) {
                BlockPos mouth = flood.breach();
                if (player.getBoundingBox().intersects(new Box(mouth))) {
                    // Clear the placement cell instead of jumping into the incoming stream.
                    motor.requestSneak();
                    motor.moveRelativeToYaw(feet.getX() + 0.5 - player.getX(), feet.getZ() + 0.5 - player.getZ(), false, false);
                } else {
                    placeDefense(mouth, slot);
                }
                activeStatus = "plugging fresh water breach";
                return true;
            }
            flood.stopSealing();
        }
        return handleBreath(player, currentTick, true);
    }

    private boolean handleBreath(ClientPlayerEntity player, int tick, boolean flooded) {
        boolean submerged = player.isSubmergedInWater();
        BlockPos feet = player.getBlockPos();
        if (!flood.needsAir(feet, submerged, player.getAir(), player.getMaxAir(), flooded)) return false;
        abortShelter(40);
        escapeMenu();
        if (!submerged) {
            breathEscape.reset();
            if (player.isTouchingWater() && !player.isOnGround()
                    && floodSight(BlockPos.ofFloored(player.getEyePos()).up()) != FloodResponse.Cell.WATER) {
                motor.requestJump();
            }
            activeStatus = "catching breath";
        } else {
            activeStatus = flood.near(feet) ? "escaping flooded tunnel" : "surfacing for air";
            handleDrownEscape(player, tick);
        }
        return true;
    }

    private boolean safeAirCut(BlockPos pos) {
        BlockState st = perception.getObserved(pos);
        BlockState above = perception.getObserved(pos.up());
        return st != null && !flood.protects(pos) && Perception.isSolidSupport(st) && !st.hasBlockEntity()
            && !(st.getBlock() instanceof net.minecraft.block.FallingBlock)
            && !perception.isNearKnownLava(pos.getX(), pos.getY(), pos.getZ())
            && !Perception.isUnbreakable(st)
            && !Perception.isHazardBlock(st)
            && !st.isOf(Blocks.OBSIDIAN)
            && (above == null || above.getFluidState().isEmpty()
                && !(above.getBlock() instanceof net.minecraft.block.FallingBlock))
            && motor.findAimPoint(pos) != null;
    }

    private void handleDrownEscape(ClientPlayerEntity player, int tick) {
        BlockPos feet = player.getBlockPos();
        float progress = motor.breakingProgress(breathEscape.cut());
        BlockPos airCut = breathEscape.continuingCut(tick, progress, this::safeAirCut);
        if (airCut == null) {
            BlockPos step = breathEscape.step(player.getPos(), tick, flood, this::floodSight);
            if (step != null) {
                swimStep(player, feet, step);
                return;
            }
        }

        // Scoop only a witnessed source at the eyes, and don't interrupt a cut already underway.
        if (airCut == null && player.getAir() <= 55) {
            int bucketSlot = motor.findHotbarItem(Items.BUCKET);
            BlockPos eyes = BlockPos.ofFloored(player.getEyePos());
            BlockState water = perception.getObserved(eyes);
            if (bucketSlot >= 0 && water != null && water.getFluidState().isIn(FluidTags.WATER)
                    && water.getFluidState().isStill() && motor.useBucket(bucketSlot, eyes)) return;
        }

        if (airCut == null) airCut = breathEscape.startCut(feet, tick, flood, this::floodSight, this::safeAirCut);
        if (airCut != null) {
            // Hold position under the same face. Sinking out of reach between swings can
            // reset the block damage on every bob, even with ample air to finish the cut.
            if (!player.isOnGround()) motor.requestJump();
            motor.mineBlock(airCut, false, false);
            activeStatus = "cutting an air pocket";
            return;
        }
        // No known route and no safe cut: inspect the obstruction for the next stroke.
        motor.lookAtPoint(Vec3d.ofCenter(feet.up(3)), Motor.LookMode.NORMAL);
        motor.requestJump();
    }

    private void swimStep(ClientPlayerEntity player, BlockPos feet, BlockPos step) {
        // moveToward automatically jumps in water, including under an overhang. Here vertical
        // input must match the witnessed passage, even when it first goes down.
        int dy = step.getY() - feet.getY();
        Vec3d target = Vec3d.ofCenter(step);
        boolean level = dy == 0 && player.getY() - feet.getY() < 0.1 && player.getVelocity().y < 0;
        motor.moveRelativeToYaw(target.x - player.getX(), target.z - player.getZ(), false, dy > 0 || level);
        if (dy > 0) motor.requestJump();
        if (dy < 0 || step.equals(feet)) motor.requestSneak();
        if (step.getX() != feet.getX() || step.getZ() != feet.getZ()) motor.lookAtPoint(target, Motor.LookMode.NORMAL);
    }

    private boolean isObservedBreathableAir(BlockPos headPos) {
        BlockState h = perception.getObserved(headPos.getX(), headPos.getY(), headPos.getZ());
        return h != null && Perception.isPassable(h) && h.getFluidState().isEmpty() && !Perception.isHazardBlock(h);
    }

    static BlockPos findDrownEscapeStep(BlockPos start, int maxRadius, Predicate<BlockPos> passable,
                                        Predicate<BlockPos> breathable) {
        return findDrownEscapeStep(start, maxRadius, passable, breathable, Integer.MAX_VALUE);
    }

    /**
     * Pure 3D BFS from `start` over navigable water/air cells to the shortest-path reachable cell where
     * `breathable.test(cell)` holds. Returns the immediate next step from `start`, or `null` if none exists.
     */
    static BlockPos findDrownEscapeStep(
        BlockPos start,
        int maxRadius,
        Predicate<BlockPos> passable,
        Predicate<BlockPos> breathable,
        int maxSteps
    ) {
        int[][] dirs = {
            {0, 1, 0}, {1, 0, 0}, {-1, 0, 0}, {0, 0, 1}, {0, 0, -1}, {0, -1, 0}
        };
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        Map<BlockPos, BlockPos> firstStep = new HashMap<>();
        BlockPos origin = start.toImmutable();
        queue.add(origin);
        firstStep.put(origin, origin);
        int maxRadiusSq = maxRadius * maxRadius;
        int explored = 0;
        int depth = 0, remainingAtDepth = 1;

        while (!queue.isEmpty() && explored < 500) {
            BlockPos cur = queue.poll();
            explored++;
            if (!cur.equals(origin) && breathable.test(cur)) {
                return firstStep.get(cur);
            }
            if (depth < maxSteps) for (int[] d : dirs) {
                BlockPos next = cur.add(d[0], d[1], d[2]);
                if (firstStep.containsKey(next)) continue;
                if (next.getSquaredDistance(origin) > maxRadiusSq) continue;
                if (!passable.test(next)) continue;
                BlockPos step = cur.equals(origin) ? next : firstStep.get(cur);
                firstStep.put(next, step);
                queue.add(next);
            }
            if (--remainingAtDepth == 0) {
                depth++;
                remainingAtDepth = queue.size();
            }
        }
        return null;
    }

    /** Check combat-flow step safety: no hazards, no solid wall/headroom block, no cliff drop-off, no walking into another threat! */
    private boolean isSafeCombatStep(
        ClientPlayerEntity player,
        double dirX,
        double dirZ,
        List<CombatPlanner.ThreatInfo> threats,
        int ignoreEntityId
    ) {
        double nx = player.getX() + dirX * 1.15;
        double nz = player.getZ() + dirZ * 1.15;
        int bx = (int) Math.floor(nx);
        int by = player.getBlockY();
        int bz = (int) Math.floor(nz);

        if (Math.abs(bx - player.getBlockX()) > 1 || Math.abs(bz - player.getBlockZ()) > 1
                || CombatPlanner.dryStep(perception.combatFlowProbe(), player.getBlockX(), by,
                    player.getBlockZ(), bx, bz) == Integer.MIN_VALUE) return false;

        // Avoid stepping right into a SECOND hostile!
        for (CombatPlanner.ThreatInfo t : threats) {
            if (t.entityId() == ignoreEntityId) continue;
            if (Math.hypot(nx - t.x(), nz - t.z()) < 2.2) return false;
        }
        return true;
    }

    /**
     * Pure helper: true when the player's feet are genuinely embedded inside a full solid block
     * (e.g. falling gravel/sand landed into player.getBlockPos() while the head stayed in air),
     * excluding partial-height blocks like soul sand, mud, farmland, dirt path, or slabs.
     */
    static boolean isFeetEmbeddedInSolid(boolean feetAirOrFluid, boolean unbreakableOrHazard,
                                         double collisionMaxY, double playerY, int feetBlockY) {
        if (feetAirOrFluid || unbreakableOrHazard) return false;
        return collisionMaxY >= 0.99 && playerY < feetBlockY + 0.55;
    }

    private Vec3d findSafeEscapeDirection(BlockPos feet) {
        for (BlockPos nearby : BlockPos.iterateOutwards(feet, 4, 1, 4)) {
            if (nearby.getY() < feet.getY()) continue;
            if (isObservedBreathableAir(nearby) && isObservedBreathableAir(nearby.up())
                    && Perception.isSolidSupport(perception.getObserved(nearby.down()))) {
                return Vec3d.ofBottomCenter(nearby);
            }
        }
        return null;
    }

    static boolean isContactHazardBlock(BlockState st) {
        if (st == null) return false;
        var b = st.getBlock();
        return b == Blocks.SWEET_BERRY_BUSH
            || b == Blocks.CACTUS
            || b == Blocks.POWDER_SNOW
            || b == Blocks.CAMPFIRE
            || b == Blocks.SOUL_CAMPFIRE
            || b == Blocks.MAGMA_BLOCK
            || b == Blocks.WITHER_ROSE
            || b == Blocks.FIRE
            || b == Blocks.SOUL_FIRE;
    }

    private static boolean isStandingInContactHazard(ClientWorld world, BlockPos feetPos) {
        if (world == null || feetPos == null) return false;
        if (isContactHazardBlock(world.getBlockState(feetPos))) return true;
        if (isContactHazardBlock(world.getBlockState(feetPos.up()))) return true;
        var below = world.getBlockState(feetPos.down()).getBlock();
        return below == Blocks.MAGMA_BLOCK || below == Blocks.CAMPFIRE || below == Blocks.SOUL_CAMPFIRE;
    }

    private static BlockPos findAdjacentSafeExitFromHazard(ClientWorld world, BlockPos feetPos) {
        int[][] dirs = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}, {1, 1}, {1, -1}, {-1, 1}, {-1, -1}};
        int[] dys = {0, 1, -1};
        for (int dy : dys) {
            for (int[] d : dirs) {
                BlockPos cand = feetPos.add(d[0], dy, d[1]);
                BlockState f = world.getBlockState(cand);
                BlockState h = world.getBlockState(cand.up());
                BlockState below = world.getBlockState(cand.down());
                if (!isContactHazardBlock(f) && !isContactHazardBlock(h) && !isContactHazardBlock(below)
                        && Perception.isPassable(f) && Perception.isPassable(h)
                        && f.getFluidState().isEmpty()
                        && Perception.isSolidSupport(below)) {
                    return cand;
                }
            }
        }
        return null;
    }
}
