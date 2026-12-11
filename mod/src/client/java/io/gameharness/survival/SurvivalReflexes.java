package io.gameharness.survival;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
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

    private String activeStatus;
    private boolean eating;
    private int eatingTicks;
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
    private int retreatEatTicks;
    private int strafeFlipTicks;
    private int strafeSign = 1;
    private int shieldAdvanceCycle;
    private int recentBlockTicks;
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
    }

    void resetForLife() {
        flood.reset();
        activeStatus = null;
        combatStance = CombatPlanner.CombatStance.AUTO;
        eating = false;
        eatingTicks = 0;
        drownEscapeTicks = 0;
        engageTargetId = -1;
        engageNoHitTicks = 0;
        engageTargetLastHealth = -1f;
        unreachableMobIgnoreUntil.clear();
        hurtLookTicks = 0;
        equipAutoCooldownTicks = 0;
        creeperRetreatTicks = 0;
        retreat.reset();
        lastAction = CombatPlanner.TacticalAction.FIGHT;
        lastEscape = new CombatPlanner.EscapeAssessment(1, 0, 10.0, 8, false);
        blockedFightLatchUntilTick = -1;
        retreatEatTicks = 0;
        recentBlockTicks = 0;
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
        manualShelterTicks = 0;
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
        emergencyWaterPos = null;
        emergencyWaterTicks = 0;
        emergencyWaterAimStableTicks = 0;
    }

    String activeStatus() { return activeStatus; }
    CombatPlanner.CombatStance combatStance() { return combatStance; }
    void setCombatStance(CombatPlanner.CombatStance stance) {
        this.combatStance = stance == null ? CombatPlanner.CombatStance.AUTO : stance;
    }
    String activeActionName() { return lastAction.name().toLowerCase(); }
    CombatPlanner.EscapeAssessment lastEscape() { return lastEscape; }
    Vec3d consumeRetreatHeading(int currentTick) { return retreat.consumeHeading(currentTick); }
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

    /** Requested by TaskRunner's build_shelter task or strategist plan. */
    void requestManualShelter(int holdTicks) {
        manualShelterTicks = Math.max(manualShelterTicks, Math.max(80, holdTicks));
        if (shelterState == ShelterState.NONE || shelterState == ShelterState.UNSEALING) {
            beginShelter(client.player, client.world);
        }
    }

    /**
     * Evaluates urgent survival reflexes.
     * Returns true if a reflex claimed the body this tick (preempting ordinary foreground work).
     */
    boolean tick(int currentTick) {
        activeStatus = null;
        var player = client.player;
        var world = client.world;
        if (player == null || world == null || !player.isAlive()) return false;

        flood.advance(currentTick);
        boolean committedDrop = descent != null && descent.ownsDescentMovement();
        trackVitalsAndShield(player);
        if (creeperRetreatTicks > 0) creeperRetreatTicks--;
        if (recentBlockTicks > 0) recentBlockTicks--;
        if (shelterCooldownTicks > 0) shelterCooldownTicks--;
        if (manualShelterTicks > 0) manualShelterTicks--;
        if (equipAutoCooldownTicks > 0) equipAutoCooldownTicks--;
        strafeFlipTicks++;
        if (strafeFlipTicks >= 28) {
            strafeFlipTicks = 0;
            strafeSign = -strafeSign;
        }

        // 0. Lava / fire emergency!
        if (player.isInLava() || (player.isOnFire() && perception.isNearKnownLava(
                player.getBlockX(), player.getBlockY(), player.getBlockZ()))) {
            shelterState = ShelterState.NONE;
            closeScreenIfOpen();
            if (committedDrop) descent.clearActive();
            handleLavaEscape(player, world);
            activeStatus = "escaping lava";
            return true;
        }

        // 0b. Immediately reclaim water poured by handleLavaEscape once out of fire/lava and safe!
        if (!committedDrop && emergencyWaterTicks > 0) {
            emergencyWaterTicks--;
            if (GuiHands.countItem(player, Items.WATER_BUCKET) > 0 || GuiHands.countItem(player, Items.BUCKET) <= 0) {
                emergencyWaterPos = null;
                emergencyWaterTicks = 0;
            } else if (!player.isInLava() && !player.isOnFire() && !hasCloseHostileThreat(player, 6.0)) {
                if (tickReclaimEmergencyWater(player, world)) {
                    activeStatus = "reclaiming emergency water";
                    return true;
                }
            }
        }

        // 1. Reactive water-bucket MLG fall clutch & reclaim (delegated to SafeDescent; skips active intentional descent / boat rides!)
        if (descent != null && descent.tickReactiveFallClutch(player, world, currentTick)) {
            closeScreenIfOpen();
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
        if (insideWall || feetEmbedded) {
            if (committedDrop) descent.clearActive();
            abortShelter(60);
            closeScreenIfOpen();
            BlockPos headPos = feetPos.up();
            BlockState headSt = world.getBlockState(headPos);
            boolean headSolid = insideWall && !headSt.isAir() && headSt.getFluidState().isEmpty()
                && !Perception.isUnbreakable(headSt);
            BlockPos toDig = headSolid ? headPos : feetPos;
            motor.mineBlock(toDig, true, false);
            activeStatus = headSolid ? "clearing suffocating block" : "digging out embedded feet";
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
            if (!player.isSubmergedInWater() || player.getAir() >= 80) return false;
            descent.clearActive();
        }
        if (handleFlood(player, currentTick)) return true;

        // 2. Drowning / underwater breath emergency!
        if (!player.isSubmergedInWater()) {
            drownEscapeTicks = 0;
        } else if (player.getAir() < 250) {
            shelterState = ShelterState.NONE;
            closeScreenIfOpen();
            handleDrownEscape(player, world);
            activeStatus = "surfacing for air";
            return true;
        }

        // 3b. Active emergency shelter / burrow-in state machine (or explicit SHELTER stance!)
        lastTickSeen = currentTick;
        if (currentTick - perception.lastHurtTick() <= 10) {
            unreachableMobIgnoreUntil.clear();
        }
        List<CombatPlanner.ThreatInfo> threats = filterReachableThreats(perception.activeThreats(player), currentTick);
        boolean incomingArrow = perception.hasIncomingArrow();
        boolean shelterUseful = isShelterUseful(
            threats.size(),
            incomingArrow,
            player.getHealth(),
            player.getHungerManager().getFoodLevel(),
            GuiHands.countEdibleFood(player, true)
        );
        if (shelterState != ShelterState.NONE) {
            if (tickShelter(player, world, currentTick, threats)) {
                return true;
            }
        } else if (combatStance == CombatPlanner.CombatStance.SHELTER
                && Motor.countShelterBlocks(player) >= 1) {
            if (shelterUseful) {
                beginShelter(player, world);
                if (shelterState != ShelterState.NONE && tickShelter(player, world, currentTick, threats)) {
                    return true;
                }
            } else {
                combatStance = CombatPlanner.CombatStance.DEFENSIVE;
            }
        }

        // 4. Hostile mob combat, shielding, tactical retreat, or autonomous emergency shelter!
        boolean openOutdoors = world.getLightLevel(net.minecraft.world.LightType.SKY, player.getBlockPos()) >= 10
            && player.getBlockY() >= 55;
        boolean recentlyHurt = currentTick - perception.lastHurtTick() <= 60;
        boolean imminentThreat = hasImminentThreat(threats, openOutdoors, recentlyHurt, player.getHealth());
        boolean fleeLatched = retreat.active(currentTick, nearestThreatDist(threats));
        if (!fleeLatched) retreat.release(currentTick);
        boolean threatLocated = incomingArrow || !perception.visibleHostiles().isEmpty();
        if (fleeLatched || threatLocated) hurtLookTicks = 0;
        boolean hasNearbyThreat = incomingArrow || fleeLatched
            || (imminentThreat && (threatLocated || recentlyHurt || !retreat.handingOff(currentTick)));

        if (hasNearbyThreat) {
            // Equip carried hotbar shield into offhand in 1 tick via vanilla F-key swap!
            if (tryQuickEquipShield(player, threats)) {
                activeStatus = "equipping shield to offhand";
                return true;
            }
            closeScreenIfOpen();
            // Blind back-attack check: if we JUST took damage and NO currently visible threat is close melee (<= 4.0m)
            // or actively drawing a bow in front of us, whip around briefly with shield raised to spot the flanker!
            if (!fleeLatched && !threatLocated && currentTick - perception.lastHurtTick() <= 6 && hurtLookTicks <= 0
                    && !player.isInLava() && !player.isSubmergedInWater() && player.fallDistance < 2.0f) {
                hurtLookYaw = player.getYaw() + 145f;
                hurtLookTicks = 10;
            }
            if (hurtLookTicks > 0) {
                hurtLookTicks--;
                motor.lookAtAngles(hurtLookYaw, 4f, Motor.LookMode.COMBAT);
                if (Motor.hasShieldEquipped(player) && Motor.isShieldReady(player)) {
                    motor.selectShieldFriendlyMainHand();
                    motor.requestHoldUse();
                }
                activeStatus = "checking behind after flank hit";
                return true;
            }
            handleHostileEncounter(player, world, threats, incomingArrow, currentTick, fleeLatched);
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

        // 4b. Recently hurt by an unseen attacker — whip camera around to locate threat (raise shield if carried)!
        //     Never mistake environmental contact hazards (sweet berry bushes, cacti, magma, powder snow) for a mob ambush.
        if (currentTick - perception.lastHurtTick() <= 16 && threats.isEmpty()
                && !player.isInLava() && !player.isSubmergedInWater() && player.fallDistance < 2.0f
                && !isNearContactHazard(world, feetPos)) {
            closeScreenIfOpen();
            if (hurtLookTicks <= 0) {
                hurtLookYaw = player.getYaw() + 145f;
                hurtLookTicks = 14;
            }
            hurtLookTicks--;
            motor.lookAtAngles(hurtLookYaw, 4f, Motor.LookMode.COMBAT);
            if (Motor.hasShieldEquipped(player) && Motor.isShieldReady(player)) {
                motor.selectShieldFriendlyMainHand();
                motor.requestHoldUse();
            }
            activeStatus = "checking behind after hit";
            return true;
        } else {
            hurtLookTicks = 0;
        equipAutoCooldownTicks = 0;
        }

        // 5. Auto-eat carried food when hurt or hungry (never while a hostile is swinging on us).
        //    Save cookable raw meat for the furnace; only eat raw food in true starvation / critical emergencies!
        boolean canCookSoon = (GuiHands.countItem(player, Items.FURNACE) > 0 || GuiHands.countStone(player) >= 8)
            && GuiHands.countFuelUnits(player) >= 1;
        boolean emergencyFood = shouldAllowEmergencyRawFood(
            player.getHealth(), player.getHungerManager().getFoodLevel(), canCookSoon);
        boolean needFood = (player.getHealth() < 16.0f && player.getHungerManager().getFoodLevel() < 20)
            || player.getHungerManager().getFoodLevel() <= 12;

        if (eating) {
            eatingTicks++;
            int slot = motor.findHotbarFood(emergencyFood);
            if (slot < 0 || !needFood || eatingTicks > 60) {
                eating = false;
                eatingTicks = 0;
            } else if (shouldTurnAwayBeforeEating(client.currentScreen != null,
                    isCrosshairOnInteractiveBlock(world), eatingTicks, player.isUsingItem())) {
                // Right-click opened a workstation or hit an interactive block — close/turn away before eating!
                closeScreenIfOpen();
                player.getInventory().selectedSlot = slot;
                motor.lookAtAngles(player.getYaw() + 75f, -40f, Motor.LookMode.NORMAL);
                eating = false;
                eatingTicks = 0;
                activeStatus = "looking away from workstation to eat";
                return true;
            } else {
                player.getInventory().selectedSlot = slot;
                motor.requestHoldUse();
                activeStatus = "eating food to recover";
                return true;
            }
        } else if (needFood && client.currentScreen == null) {
            int foodSlot = motor.findHotbarFood(emergencyFood);
            if (foodSlot >= 0) {
                player.getInventory().selectedSlot = foodSlot;
                if (isCrosshairOnInteractiveBlock(world)) {
                    // Never right-click a furnace/crafting table while trying to eat freshly cooked meat!
                    motor.lookAtAngles(player.getYaw(), -40f, Motor.LookMode.NORMAL);
                    activeStatus = "looking away from workstation to eat";
                    return true;
                }
                motor.requestHoldUse();
                eating = true;
                eatingTicks = 1;
                activeStatus = "eating food";
                return true;
            }
            // If edible food is in backpack (slots 9..35), swap it smoothly into hotbar so we can eat!
            if (GuiHands.countEdibleFood(player, emergencyFood) > 0 && !gui.isBusy()) {
                boolean allowRaw = emergencyFood;
                gui.startHotbarSwap(st -> Motor.foodScore(st, allowRaw) > 0);
                gui.tick();
                activeStatus = "moving food to hotbar";
                return true;
            }
        }

        return false;
    }

    /** Pure helper: true when auto-eat must close/turn away instead of holding right-click into a workstation. */
    static boolean shouldTurnAwayBeforeEating(boolean screenOpen, boolean crosshairInteractive,
                                              int eatingTicks, boolean playerUsingItem) {
        return screenOpen || crosshairInteractive || (eatingTicks >= 8 && !playerUsingItem);
    }

    private boolean isCrosshairOnInteractiveBlock(ClientWorld world) {
        if (world == null || !(client.crosshairTarget instanceof BlockHitResult bhr)
                || bhr.getType() != HitResult.Type.BLOCK) {
            return false;
        }
        return isInteractiveBlockForUse(world.getBlockState(bhr.getBlockPos()));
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
                recentBlockTicks = 18;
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
        if (hotbarShield < 0 && GuiHands.countItem(player, Items.SHIELD) > 0) {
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

    /**
     * Decide whether an observed hostile requires preempting normal gameplay.
     * Outdoors in open terrain, calm distant mobs (8-15m) are skirted around instead of hijacking every task.
     */
    static boolean shouldPreemptForThreat(
        CombatPlanner.ThreatInfo t,
        boolean openOutdoors,
        boolean recentlyHurt,
        float health
    ) {
        if (t == null) return false;
        double d = t.dist();
        if (!t.occluded()) {
            if (t.kind() == CombatPlanner.ThreatKind.CREEPER && (t.creeperSwelling() || d <= 7.5)) return true;
            if (t.kind().isRanged()) {
                double rangedLimit = t.rangedDrawing() ? 18.0 : (openOutdoors ? 14.0 : 18.0);
                if (d <= rangedLimit) return true;
            }
            if (t.kind().isFast() && d <= (openOutdoors ? 9.0 : 12.0)) return true;
            double meleeLimit = (openOutdoors && !recentlyHurt && health >= 12.0f) ? 7.5 : 12.5;
            return d <= meleeLimit;
        }
        // Occluded mob: only hold guard if close underground or right after taking damage
        double occLimit = (openOutdoors && !recentlyHurt) ? 5.5 : 9.5;
        return d <= occLimit;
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

    private static boolean hasImminentThreat(
        List<CombatPlanner.ThreatInfo> threats,
        boolean openOutdoors,
        boolean recentlyHurt,
        float health
    ) {
        for (CombatPlanner.ThreatInfo t : threats) {
            if (shouldPreemptForThreat(t, openOutdoors, recentlyHurt, health)) return true;
        }
        return false;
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
        double len = Math.hypot(rx, rz);
        return len > 1e-3 ? new Vec3d(rx / len, 0.0, rz / len) : Vec3d.ZERO;
    }

    // ===================== COMBAT ENGINE =====================

    private void handleHostileEncounter(
        ClientPlayerEntity player,
        ClientWorld world,
        List<CombatPlanner.ThreatInfo> threats,
        boolean incomingArrow,
        int currentTick,
        boolean fleeLatched
    ) {
        lastEscape = CombatPlanner.evaluateEscapeBearings(
            player.getX(), player.getBlockY(), player.getZ(), threats, perception.combatFlowProbe(), fleeLatched ? retreat : null
        );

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

        CombatPlanner.TacticalAction action = CombatPlanner.decideAction(ctx, fleeLatched);
        if (action == CombatPlanner.TacticalAction.EMERGENCY_SHELTER && retreat.displaced()
                && !hasFood && !incomingArrow && perception.visibleHostiles().isEmpty()) {
            action = CombatPlanner.TacticalAction.FLEE;
        }
        lastAction = action;
        if (action != CombatPlanner.TacticalAction.RETREAT_EAT) {
            retreatEatTicks = 0;
        }
        CombatPlanner.ThreatInfo primary = CombatPlanner.pickPrimaryThreat(threats);
        LivingEntity liveTarget = primary == null ? null : perception.findVisibleHostileById(primary.entityId());

        switch (action) {
            case EMERGENCY_SHELTER -> {
                beginShelter(player, world);
                if (shelterState != ShelterState.NONE && tickShelter(player, world, currentTick, threats)) {
                    return;
                }
                if (shouldFightInsteadOfBlockedFlee(
                        lastEscape.trapped() || currentTick < blockedFightLatchUntilTick,
                        primary != null && liveTarget != null,
                        primary != null ? primary.dist() : Double.POSITIVE_INFINITY,
                        primary != null && primary.creeperSwelling())) {
                    if (lastEscape.trapped()) blockedFightLatchUntilTick = Math.max(blockedFightLatchUntilTick, currentTick + 18);
                    executeMeleeFight(player, primary, liveTarget, threats, hasShield && shieldReady);
                    return;
                }
                executeFlee(player, threats, hasShield && shieldReady, incomingArrow);
            }
            case CREEPER_BLOCK -> {
                executeCreeperBlock(player, primary, liveTarget);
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
                executeShieldHold(player, primary, liveTarget, threats, incomingArrow);
            }
            case SHIELD_ADVANCE -> {
                executeShieldAdvance(player, primary, liveTarget, threats);
            }
            case CAUTIOUS_PEEK -> {
                executeCautiousPeek(player, primary, hasShield && shieldReady);
            }
            case FIGHT -> {
                executeMeleeFight(player, primary, liveTarget, threats, hasShield && shieldReady);
            }
        }
    }

    private void executeCreeperBlock(ClientPlayerEntity player, CombatPlanner.ThreatInfo primary, LivingEntity liveTarget) {
        if (liveTarget != null) {
            motor.faceDirectionCoarse(liveTarget.getEyePos(), 22.0);
        } else if (primary != null) {
            motor.faceDirectionCoarse(new Vec3d(primary.x(), primary.y() + 0.9, primary.z()), 22.0);
        }
        motor.selectShieldFriendlyMainHand();
        motor.requestHoldUse();
        motor.requestSneak();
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
        boolean swelling = primary.creeperSwelling() || primary.creeperFuse() > 0.08f;

        if (creeperRetreatTicks <= 0 && !swelling && dist <= 3.9) {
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

        // Immediate sprint-retreat along combat-flow safe bearing (avoiding cliffs!)
        if (swelling && dist < 4.3 && lastEscape.trapped() && Motor.hasShieldEquipped(player) && Motor.isShieldReady(player)) {
            executeCreeperBlock(player, primary, liveTarget);
            return;
        }
        Vec3d escapePos = player.getPos().add(lastEscape.dirX() * 6.0, 0, lastEscape.dirZ() * 6.0);
        motor.moveToward(escapePos, true, shouldJumpToward(player, escapePos), false, true);
        activeStatus = "evading creeper";
    }

    private void executeFlee(
        ClientPlayerEntity player,
        List<CombatPlanner.ThreatInfo> threats,
        boolean shieldUsable,
        boolean incomingArrow
    ) {
        if (incomingArrow && shieldUsable) {
            Entity arrow = perception.incomingProjectiles().isEmpty() ? null : perception.incomingProjectiles().get(0);
            if (arrow != null) {
                motor.faceDirectionCoarse(arrow.getPos(), 24.0);
                motor.selectShieldFriendlyMainHand();
                motor.requestHoldUse();
                if (!lastEscape.trapped()) motor.moveRelativeToYaw(lastEscape.dirX(), lastEscape.dirZ(), false,
                    shouldJumpDirection(player, lastEscape.dirX(), lastEscape.dirZ()));
                activeStatus = "blocking arrow during retreat";
                return;
            }
        }
        // If we just got shot/hit while sprinting with our back turned and carry a shield,
        // briefly turn toward the closest threat with shield raised while backpedaling instead of dying blind!
        if (shieldUsable && (lastTickSeen - perception.lastHurtTick()) <= 8) {
            CombatPlanner.ThreatInfo primary = CombatPlanner.pickPrimaryThreat(threats);
            if (primary != null && primary.dist() <= 14.0) {
                motor.faceDirectionCoarse(new Vec3d(primary.x(), primary.y() + 1.1, primary.z()), 22.0);
                motor.selectShieldFriendlyMainHand();
                motor.requestHoldUse();
                if (!lastEscape.trapped()) motor.moveRelativeToYaw(lastEscape.dirX(), lastEscape.dirZ(), false,
                    shouldJumpDirection(player, lastEscape.dirX(), lastEscape.dirZ()));
                activeStatus = "guarding flank during retreat";
                return;
            }
        }
        if (lastEscape.trapped() || lastTickSeen < blockedFightLatchUntilTick) {
            CombatPlanner.ThreatInfo primary = CombatPlanner.pickPrimaryThreat(threats);
            LivingEntity liveTarget = primary == null ? null : perception.findVisibleHostileById(primary.entityId());
            if (shouldFightInsteadOfBlockedFlee(true, primary != null && liveTarget != null,
                    primary != null ? primary.dist() : Double.POSITIVE_INFINITY,
                    primary != null && primary.creeperSwelling())) {
                if (lastEscape.trapped()) blockedFightLatchUntilTick = Math.max(blockedFightLatchUntilTick, lastTickSeen + 18);
                executeMeleeFight(player, primary, liveTarget, threats, shieldUsable);
                return;
            }
        }
        if (lastEscape.trapped()) {
            if (!player.isOnGround() && !player.isTouchingWater()) {
                activeStatus = "landing during retreat";
                return;
            }
            if (perception.visibleHostiles().isEmpty() && retreat.inspectFloor()) {
                float bearing = (float) Math.toDegrees(Math.atan2(-retreat.dirX(), retreat.dirZ()));
                motor.lookAtAngles(bearing, 32f, Motor.LookMode.NORMAL);
                activeStatus = "checking retreat footing";
                return;
            }
            retreat.release(lastTickSeen);
            if (retreat.handingOff(lastTickSeen) && perception.visibleHostiles().isEmpty() && !incomingArrow) {
                activeStatus = "leaving pursuit behind";
                return;
            }
            if (!threats.isEmpty() && shelterCooldownTicks == 0 && Motor.countShelterBlocks(player) > 0) {
                beginShelter(player, client.world);
                if (shelterState != ShelterState.NONE) {
                    activeStatus = "sealing shelter after blocked retreat";
                    return;
                }
            }
            // No witnessed route: never drive the least-bad ray into a drop or a wall.
            executeCautiousPeek(player, CombatPlanner.pickPrimaryThreat(threats), shieldUsable);
            return;
        }
        boolean contact = incomingArrow;
        for (CombatPlanner.ThreatInfo t : threats) {
            if (!t.occluded() && t.dist() <= 18.0) contact = true;
        }
        retreat.follow(lastEscape, lastTickSeen, player.getX(), player.getZ(), contact);
        Vec3d escapePos = player.getPos().add(lastEscape.dirX() * 6.0, 0, lastEscape.dirZ() * 6.0);
        boolean runout = CombatPlanner.hasRunout(player.getX(), player.getBlockY(), player.getZ(), lastEscape,
            perception.combatFlowProbe());
        motor.moveToward(escapePos, runout, shouldJumpToward(player, escapePos), false, true);
        activeStatus = "retreating from hostile";
    }

    /**
     * Mid-combat tactical breather: sprint-create separation if needed, drop a quick 2-high
     * arrow-blocker wall if an unoccluded skeleton has LOS, then eat uninterrupted while keeping
     * eyes on the pack so HP regenerates before re-engaging!
     */
    private void executeRetreatEat(
        ClientPlayerEntity player,
        ClientWorld world,
        List<CombatPlanner.ThreatInfo> threats,
        boolean shieldUsable,
        boolean incomingArrow
    ) {
        retreatEatTicks++;

        double nearestMelee = Double.POSITIVE_INFINITY;
        double nearestRanged = Double.POSITIVE_INFINITY;
        CombatPlanner.ThreatInfo closestVisibleRanged = null;
        CombatPlanner.ThreatInfo watchThreat = CombatPlanner.pickPrimaryThreat(threats);
        for (CombatPlanner.ThreatInfo t : threats) {
            if (t.occluded()) continue;
            if (t.kind().isRanged()) {
                if (t.dist() < nearestRanged) {
                    nearestRanged = t.dist();
                    closestVisibleRanged = t;
                }
            } else {
                nearestMelee = Math.min(nearestMelee, t.dist());
            }
        }

        // If we are nearly finished chewing a steak (< 0.7s left) and not about to die in 1 hit,
        // finish the bite instead of resetting the 1.6s eating timer to 0%!
        boolean almostDoneEating = player.isUsingItem()
            && Motor.foodScore(player.getActiveItem(), true) > 0
            && player.getItemUseTimeLeft() <= 14
            && player.getHealth() >= 5.5f
            && nearestMelee >= 2.6;

        if (incomingArrow && shieldUsable && !almostDoneEating) {
            Entity arrow = perception.incomingProjectiles().isEmpty() ? null : perception.incomingProjectiles().get(0);
            if (arrow != null) {
                motor.faceDirectionCoarse(arrow.getPos(), 24.0);
                motor.selectShieldFriendlyMainHand();
                motor.requestHoldUse();
                boolean jump = shouldJumpDirection(player, lastEscape.dirX(), lastEscape.dirZ());
                if (!lastEscape.trapped() && isSafeCombatStep(player, lastEscape.dirX(), lastEscape.dirZ(), threats, -1)) {
                    motor.moveRelativeToYaw(lastEscape.dirX(), lastEscape.dirZ(), false, jump);
                }
                activeStatus = "blocking arrow before eating";
                return;
            }
        }

        boolean canCookSoon = (GuiHands.countItem(player, Items.FURNACE) > 0 || GuiHands.countStone(player) >= 8)
            && GuiHands.countFuelUnits(player) >= 1;
        boolean allowRaw = shouldAllowEmergencyRawFood(player.getHealth(), player.getHungerManager().getFoodLevel(), canCookSoon);
        int foodSlot = motor.findHotbarFood(allowRaw);

        // Pro Minecraft breather vs skeleton: if an unoccluded skeleton has LOS within 16m and melee mobs are >= 3.8m away,
        // drop a fast 2-high cobble/dirt cover wall between us and the skeleton (~0.3s) so we can eat the full 1.6s steak
        // completely uninterrupted instead of getting stuck in an infinite arrow-block / eat-reset loop!
        if (!almostDoneEating && closestVisibleRanged != null && nearestRanged <= 16.0
                && nearestMelee >= 3.8 && world != null && foodSlot >= 0) {
            int blockSlot = motor.findHotbarShelterBlock();
            if (blockSlot >= 0 && Motor.countShelterBlocks(player) >= 2) {
                BlockPos feet = player.getBlockPos();
                double dx = closestVisibleRanged.x() - (feet.getX() + 0.5);
                double dz = closestVisibleRanged.z() - (feet.getZ() + 0.5);
                Direction coverDir = Math.abs(dx) >= Math.abs(dz)
                    ? (dx >= 0 ? Direction.EAST : Direction.WEST)
                    : (dz >= 0 ? Direction.SOUTH : Direction.NORTH);
                BlockPos w0 = feet.offset(coverDir);
                BlockPos w1 = feet.up().offset(coverDir);
                if (!isSolidWall(world.getBlockState(w0)) && motor.findPlacementHit(w0) != null) {
                    if (motor.placeBlockAt(w0, blockSlot)) {
                        shelterBlocksPlaced++;
                        perception.recordObserved(w0, world.getBlockState(w0), false);
                    }
                    activeStatus = "placing cover wall to eat";
                    return;
                }
                if (!isSolidWall(world.getBlockState(w1)) && motor.findPlacementHit(w1) != null) {
                    if (motor.placeBlockAt(w1, blockSlot)) {
                        shelterBlocksPlaced++;
                        perception.recordObserved(w1, world.getBlockState(w1), false);
                    }
                    activeStatus = "placing cover wall to eat";
                    return;
                }
            }
        }

        // Eat right away whenever no melee mob is inside immediate striking range (>= 3.8m) and no incoming arrow interrupts!
        if ((almostDoneEating || (nearestMelee >= 3.8 && !incomingArrow))) {
            if (foodSlot >= 0) {
                player.getInventory().selectedSlot = foodSlot;
                if (watchThreat != null && !almostDoneEating) {
                    motor.faceDirectionCoarse(new Vec3d(watchThreat.x(), watchThreat.y() + 1.0, watchThreat.z()), 20.0);
                }
                if (isCrosshairOnInteractiveBlock(world)) {
                    motor.lookAtAngles(player.getYaw(), -30f, Motor.LookMode.NORMAL);
                } else {
                    motor.requestHoldUse();
                }
                // If standing safely behind a solid 2-high cover wall from a skeleton, stay tucked behind it while eating;
                // otherwise walk away/sideways along the safest open bearing!
                boolean behindCover = closestVisibleRanged == null && nearestMelee >= 5.5;
                if (!behindCover && !lastEscape.trapped()) {
                    double mx = lastEscape.dirX();
                    double mz = lastEscape.dirZ();
                    if (nearestRanged < 14.0) {
                        mx = mx * 0.72 + (-mz * strafeSign) * 0.68;
                        mz = mz * 0.72 + (mx * strafeSign) * 0.68;
                    }
                    if (isSafeCombatStep(player, mx, mz, threats, -1)) {
                        boolean jump = shouldJumpDirection(player, mx, mz);
                        motor.moveRelativeToYaw(mx, mz, false, jump);
                    }
                }
                activeStatus = behindCover ? "eating safely behind cover" : "eating mid-combat while kiting";
                return;
            }
            if (nearestMelee >= 6.0 && GuiHands.countEdibleFood(player, allowRaw) > 0 && !gui.isBusy()) {
                gui.startHotbarSwap(st -> Motor.foodScore(st, allowRaw) > 0);
                gui.tick();
                activeStatus = "grabbing food for combat breather";
                return;
            }
        }

        // If we tried to get breathing space for > 2s at low HP (or are cornered) and mobs are far enough not to drop in,
        // quickly burrow 3 blocks down + 1 cap to eat safely in peace!
        if ((lastEscape.trapped() || (retreatEatTicks >= 45 && nearestMelee >= 3.6))
                && player.getHealth() <= 10.5f && Motor.countShelterBlocks(player) >= 1 && world != null) {
            beginShelter(player, world);
            if (shelterState != ShelterState.NONE) {
                retreatEatTicks = 0;
                activeStatus = "burrowing to eat safely";
                return;
            }
        }

        // If a melee mob is right in our face (< 3.2m) and we have a sword + shield, knock it back cleanly
        // instead of turning our back to take free hits!
        if (nearestMelee < 3.2 && Motor.bestHotbarWeaponScore(player) >= 6.5 && watchThreat != null) {
            LivingEntity liveTarget = perception.findVisibleHostileById(watchThreat.entityId());
            if (liveTarget != null) {
                executeMeleeFight(player, watchThreat, liveTarget, threats, shieldUsable);
                return;
            }
        }

        executeFlee(player, threats, shieldUsable, incomingArrow);
        if (!lastEscape.trapped() && !incomingArrow) activeStatus = "creating space to eat";
    }

    private void executeShieldHold(
        ClientPlayerEntity player,
        CombatPlanner.ThreatInfo primary,
        LivingEntity liveTarget,
        List<CombatPlanner.ThreatInfo> threats,
        boolean incomingArrow
    ) {
        if (incomingArrow && !perception.incomingProjectiles().isEmpty()) {
            motor.faceDirectionCoarse(perception.incomingProjectiles().get(0).getPos(), 24.0);
        } else if (liveTarget != null) {
            motor.faceDirectionCoarse(liveTarget.getEyePos(), 22.0);
        } else if (primary != null) {
            motor.faceDirectionCoarse(new Vec3d(primary.x(), primary.y() + 1.0, primary.z()), 22.0);
        }
        motor.selectShieldFriendlyMainHand();
        motor.requestHoldUse();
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

    private void executeShieldAdvance(
        ClientPlayerEntity player,
        CombatPlanner.ThreatInfo primary,
        LivingEntity liveTarget,
        List<CombatPlanner.ThreatInfo> threats
    ) {
        if (liveTarget == null || primary == null) {
            executeCautiousPeek(player, primary, true);
            return;
        }
        double dx = liveTarget.getX() - player.getX();
        double dz = liveTarget.getZ() - player.getZ();
        double horiz = Math.max(1e-4, Math.hypot(dx, dz));
        double nx = dx / horiz;
        double nz = dz / horiz;

        shieldAdvanceCycle = (shieldAdvanceCycle + 1) % 34;
        // Raise shield when skeleton is drawing, arrow incoming, or during defensive phase of cycle;
        // drop briefly right after blocking an arrow to sprint-close!
        boolean raiseShield = perception.hasIncomingArrow()
            || (recentBlockTicks <= 0 && (primary.rangedDrawing() || shieldAdvanceCycle < 22));

        if (raiseShield) {
            motor.faceDirectionCoarse(liveTarget.getEyePos(), 20.0);
            motor.selectShieldFriendlyMainHand();
            motor.requestHoldUse();
            // Advance slightly diagonally with shield raised (blocking arrows while closing!)
            double sx = nx * 0.8 + (-nz * strafeSign) * 0.45;
            double sz = nz * 0.8 + (nx * strafeSign) * 0.45;
            double sLen = Math.max(1e-4, Math.hypot(sx, sz));
            if (isSafeCombatStep(player, sx / sLen, sz / sLen, threats, liveTarget.getId())) {
                motor.moveRelativeToYaw(sx, sz, false, player.horizontalCollision);
            }
            activeStatus = "shield-advancing on " + primary.kind().wireName();
        } else {
            motor.aimAtEntity(liveTarget, true);
            // Brief post-block sprint push to close distance before next arrow!
            motor.selectBestWeapon();
            if (isSafeCombatStep(player, nx, nz, threats, liveTarget.getId())) {
                motor.moveRelativeToYaw(nx, nz, horiz > 3.4, shouldJumpDirection(player, nx, nz));
            }
            activeStatus = "closing distance on " + primary.kind().wireName();
        }
    }

    private void executeCautiousPeek(ClientPlayerEntity player, CombatPlanner.ThreatInfo primary, boolean shieldUsable) {
        if (primary != null) {
            Vec3d aim = new Vec3d(primary.x(), primary.y() + 1.0, primary.z());
            motor.faceDirectionCoarse(aim, 16.0);
            if (shieldUsable) {
                motor.selectShieldFriendlyMainHand();
                motor.requestHoldUse();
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
        } else {
            activeStatus = "holding guard";
        }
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

        double dx = target.getX() - player.getX();
        double dz = target.getZ() - player.getZ();
        double horiz = Math.max(1e-4, Math.hypot(dx, dz));
        double nx = dx / horiz;
        double nz = dz / horiz;

        int closeThreats = 0;
        double nearestMeleeDist = Double.POSITIVE_INFINITY;
        boolean anySkeletonDrawing = false;
        CombatPlanner.ThreatInfo closestMeleeThreat = null;
        for (CombatPlanner.ThreatInfo t : threats) {
            if (t.dist() <= 8.5) closeThreats++;
            if (!t.occluded() && t.kind().isRanged() && t.dist() <= 16.0 && t.rangedDrawing()) {
                anySkeletonDrawing = true;
            }
            if (!t.occluded() && !t.kind().isRanged() && t.dist() < nearestMeleeDist) {
                nearestMeleeDist = t.dist();
                closestMeleeThreat = t;
            }
        }

        // Compute continuous tactical kite vector toward open space with fewest nearby mobs!
        CombatPlanner.EscapeAssessment kite = CombatPlanner.computeCombatKiteBearing(
            player.getX(), player.getBlockY(), player.getZ(), primary, threats, perception.combatFlowProbe()
        );

        boolean isBaby = primary.kind() == CombatPlanner.ThreatKind.BABY_ZOMBIE;
        boolean isRanged = primary.kind().isRanged();
        double boxDist = Motor.distanceToBox(player.getEyePos(), target.getBoundingBox());
        if (target.getId() != engageTargetId) {
            engageTargetId = target.getId();
            engageNoHitTicks = 0;
            engageTargetLastHealth = target.getHealth();
        } else if (target.getHealth() < engageTargetLastHealth - 0.1f) {
            engageNoHitTicks = 0;
            engageTargetLastHealth = target.getHealth();
        } else if (!isRanged && boxDist > 3.1) {
            engageNoHitTicks++;
            if (engageNoHitTicks > 90) {
                // Melee mob stuck across a ravine pit or below a cliff lip where neither side can reach:
                // stop staring at it and let TaskRunner move on unless it closes to <= 3.2m or hurts us!
                unreachableMobIgnoreUntil.put(target.getId(), lastTickSeen + 300);
                engageTargetId = -1;
                engageNoHitTicks = 0;
                activeStatus = "disengaging unreachable " + target.getType().getName().getString();
                return;
            }
        } else {
            engageNoHitTicks = 0;
        }
        float cooldown = player.getAttackCooldownProgress(0.5f);
        float minSwingCooldown = (isBaby && boxDist < 2.2) ? 0.80f : 0.88f;
        boolean recentlyHurt = (lastTickSeen - perception.lastHurtTick()) <= 25;

        // Active shield rhythm: guard between swings against packs, baby zombies, close melee, or drawing skeletons;
        // drop shield briefly ONLY when sword swing is fully charged and target is in striking range!
        boolean incomingArrow = perception.hasIncomingArrow();
        boolean readyToStrike = cooldown >= minSwingCooldown && !incomingArrow
            && (boxDist <= 3.15 || nearestMeleeDist <= 3.1);
        boolean wantBlockNow = shieldUsable && !readyToStrike && (
            incomingArrow
            || (anySkeletonDrawing && cooldown < 0.92f)
            || (cooldown < 0.84f && (closeThreats >= 2 || isBaby || nearestMeleeDist < 3.6 || recentlyHurt))
        );

        // Calm directional gaze while holding shield; discrete human flick onto target only when swinging!
        LivingEntity aimTarget = target;
        if (wantBlockNow && closestMeleeThreat != null && closestMeleeThreat.dist() < 2.6 && closestMeleeThreat.entityId() != target.getId()) {
            LivingEntity closerLive = perception.findVisibleHostileById(closestMeleeThreat.entityId());
            if (closerLive != null) aimTarget = closerLive;
        }
        if (wantBlockNow) {
            if (incomingArrow && !perception.incomingProjectiles().isEmpty()) {
                motor.faceDirectionCoarse(perception.incomingProjectiles().get(0).getPos(), 24.0);
            } else {
                motor.faceDirectionCoarse(aimTarget.getEyePos(), 22.0);
            }
            motor.selectShieldFriendlyMainHand();
            motor.requestHoldUse();
        } else {
            motor.selectBestWeapon();
            motor.attackEntity(aimTarget, minSwingCooldown, true);
        }

        // Continuous kiting footwork: keep moving toward open terrain away from enemy clusters while facing threats!
        // Always guard steps with isSafeCombatStep so we NEVER back off a cliff, and jump cleanly over 1-block ledges!
        if (closeThreats >= 2) {
            // Crowd kiting: NEVER walk into the pack; retreat/strafe along best open kite bearing keeping lead mob at sword edge!
            if (nearestMeleeDist <= 3.8 || isRanged || cooldown < 0.80f || wantBlockNow) {
                double kx = kite.dirX();
                double kz = kite.dirZ();
                if (!kite.trapped() && isSafeCombatStep(player, kx, kz, threats, target.getId())) {
                    boolean jump = shouldJumpDirection(player, kx, kz);
                    motor.moveRelativeToYaw(kx, kz, false, jump);
                } else {
                    double sx = -nz * strafeSign;
                    double sz = nx * strafeSign;
                    if (isSafeCombatStep(player, sx, sz, threats, target.getId())) {
                        motor.moveRelativeToYaw(sx, sz, false, shouldJumpDirection(player, sx, sz));
                    } else if (isSafeCombatStep(player, -sx, -sz, threats, target.getId())) {
                        strafeSign = -strafeSign;
                        motor.moveRelativeToYaw(-sx, -sz, false, shouldJumpDirection(player, -sx, -sz));
                    }
                }
            } else if (horiz > 4.2 && !wantBlockNow) {
                // Lead mob is still > 4m away — gently strafe-step toward edge of sword reach without diving into pack
                double moveX = nx * 0.55 + kite.dirX() * 0.45;
                double moveZ = nz * 0.55 + kite.dirZ() * 0.45;
                double mLen = Math.max(1e-4, Math.hypot(moveX, moveZ));
                if (isSafeCombatStep(player, moveX / mLen, moveZ / mLen, threats, target.getId())) {
                    motor.moveRelativeToYaw(moveX, moveZ, false, shouldJumpDirection(player, moveX / mLen, moveZ / mLen));
                }
            }
        } else if (horiz > 2.85) {
            // 1v1 closing distance (perpendicular weaving vs unshielded skeleton)
            double moveX = nx;
            double moveZ = nz;
            if (isRanged && !shieldUsable && horiz > 3.8) {
                moveX = nx * 0.72 + (-nz * strafeSign) * 0.68;
                moveZ = nz * 0.72 + (nx * strafeSign) * 0.68;
            }
            double mLen = Math.max(1e-4, Math.hypot(moveX, moveZ));
            if (isSafeCombatStep(player, moveX / mLen, moveZ / mLen, threats, target.getId())) {
                boolean sprint = !wantBlockNow && horiz > 3.5;
                boolean jump = shouldJumpDirection(player, moveX / mLen, moveZ / mLen);
                motor.moveRelativeToYaw(moveX, moveZ, sprint, jump);
            } else {
                double sx = -nz * strafeSign;
                double sz = nx * strafeSign;
                if (isSafeCombatStep(player, sx, sz, threats, target.getId())) {
                    motor.moveRelativeToYaw(sx, sz, false, shouldJumpDirection(player, sx, sz));
                }
            }
        } else if (horiz < 2.25 || cooldown < 0.76f) {
            // 1v1 spacing & backpedal along safe kite bearing (with 1-block ledge jumps!)
            double kx = kite.dirX();
            double kz = kite.dirZ();
            boolean jump = shouldJumpDirection(player, kx, kz);
            if (!kite.trapped() && isSafeCombatStep(player, kx, kz, threats, target.getId())) {
                motor.moveRelativeToYaw(kx, kz, false, jump);
            } else {
                double sx = -nz * strafeSign;
                double sz = nx * strafeSign;
                if (isSafeCombatStep(player, sx, sz, threats, target.getId())) {
                    motor.moveRelativeToYaw(sx, sz, false, shouldJumpDirection(player, sx, sz));
                } else if (isSafeCombatStep(player, -sx, -sz, threats, target.getId())) {
                    strafeSign = -strafeSign;
                    motor.moveRelativeToYaw(-sx, -sz, false, shouldJumpDirection(player, -sx, -sz));
                }
            }
        } else if (!wantBlockNow && !isBaby && player.getHealth() >= 14.0f
                && player.isOnGround() && cooldown >= 0.56f && cooldown <= 0.82f && boxDist <= 3.1
                && isSafeCombatStep(player, nx * 0.4, nz * 0.4, threats, target.getId())) {
            // Safe 1v1 jump-crit timing when healthy on clear ground!
            motor.requestJump();
        }

        activeStatus = (wantBlockNow ? "shield-kiting " : (closeThreats >= 2 ? "kiting pack (" + closeThreats + ") " : "fighting "))
            + aimTarget.getType().getName().getString();
    }

    // ===================== EMERGENCY SHELTER / BURROW-IN =====================

    private void abortShelter(int cooldownTicks) {
        shelterState = ShelterState.NONE;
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

    private void beginShelter(ClientPlayerEntity player, ClientWorld world) {
        if (player == null || world == null || shelterCooldownTicks > 0 || !player.isOnGround()
                || player.isTouchingWater()) return;
        BlockPos feet = player.getBlockPos();
        int blocks = Motor.countShelterBlocks(player);
        boolean hasDig = Motor.hasDigTool(player);
        boolean floorDiggable = canBurrowDown(world, feet);

        CombatPlanner.ShelterMode mode = CombatPlanner.chooseShelterMode(
            feet.getX(), feet.getY(), feet.getZ(), blocks, hasDig, floorDiggable, perception.combatFlowProbe()
        );
        if (mode == CombatPlanner.ShelterMode.NONE) {
            return;
        }
        if (CombatPlanner.shelterBreach(perception.activeThreats(player), false, false)) return;
        retreat.release(lastTickSeen);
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
        recordShelterThreatVector(player);
    }

    private void recordShelterThreatVector(ClientPlayerEntity player) {
        if (player == null) return;
        double tx = 0.0, tz = 0.0;
        for (CombatPlanner.ThreatInfo t : perception.activeThreats(player)) {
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
        if (findVisibleShelterIntruder(feet, shelterState != ShelterState.SEALED_HEALING) != null
                || CombatPlanner.shelterBreach(threats, exiting,
                    perception.hasIncomingArrow() || currentTick - perception.lastHurtTick() <= 3,
                    belowRim ? shelterStartY : Integer.MAX_VALUE)) {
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

        if (isShelterSealed(world, feet)) {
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
            shelterState = ShelterState.NONE;
            if (combatStance == CombatPlanner.CombatStance.SHELTER) {
                combatStance = CombatPlanner.CombatStance.AUTO;
            }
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
            if (motor.findPlacementHit(target) == null) {
                unplaceableWalls++;
                continue;
            }

            if (motor.placeBlockAt(target, blockSlot)) {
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
            if (motor.findPlacementHit(roof) != null) {
                if (motor.placeBlockAt(roof, blockSlot)) {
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
                if (isSolidWall(world.getBlockState(wallTop)) && !isSolidWall(world.getBlockState(supportCap))) {
                    motor.requestJump();
                    Vec3d aim = Vec3d.ofCenter(wallTop).add(0, 0.48, 0);
                    motor.lookAtPoint(aim, Motor.LookMode.FINE);
                    if (motor.placeBlockAt(supportCap, blockSlot)) {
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

        // Check if we already have solid surrounding walls AND a side support for roof at feet.up(2)!
        boolean wallsClosed = allCardinalWallsSolid(world, feet, 0) && allCardinalWallsSolid(world, feet, 1);
        boolean canCapNow = wallsClosed && motor.findPlacementHit(feet.up(2)) != null;

        // A two-deep trench on level ground has sky over its first horizontal cut.
        // Prefer a third layer when the pressure has eased; otherwise take the immediate cap.
        boolean needDeeperCover = depth == 2 && shelterThreatKnown && perception.visibleHostiles().isEmpty()
            && player.getHungerManager().getFoodLevel() < 18 && GuiHands.countEdibleFood(player, true) == 0
            && lastTickSeen - perception.lastHurtTick() > 30 && !perception.hasIncomingArrow();
        if (depth >= 3 || (canCapNow && (!needDeeperCover || !canBurrowDown(world, feet)))) {
            BlockPos roof = feet.up(2);
            if (!isSolidWall(world.getBlockState(roof))) {
                if (motor.placeBlockAt(roof, blockSlot)) {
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
        int foodLevel = player.getHungerManager().getFoodLevel();
        float hp = player.getHealth();
        boolean allowShelterRaw = shouldAllowEmergencyRawFood(hp, foodLevel, false);
        boolean canEatNow = foodLevel < 20 && (hp < 18.5f || foodLevel <= 16);
        if (canEatNow) {
            int foodSlot = motor.findHotbarFood(allowShelterRaw);
            if (foodSlot >= 0) {
                player.getInventory().selectedSlot = foodSlot;
                motor.requestHoldUse();
                activeStatus = "eating inside sealed shelter";
                return true;
            }
            if (GuiHands.countEdibleFood(player, allowShelterRaw) > 0) {
                gui.startHotbarSwap(st -> Motor.foodScore(st, allowShelterRaw) > 0);
                gui.tick();
                activeStatus = "grabbing food in shelter";
                return true;
            }
        }

        boolean canHealInside = foodLevel >= 18 || GuiHands.countEdibleFood(player, allowShelterRaw) > 0;
        boolean recoveringHp = hp < 16.5f && canHealInside;
        boolean holdForStrategist = combatStance == CombatPlanner.CombatStance.SHELTER || manualShelterTicks > 0;
        boolean burrowed = feet.getY() < shelterStartY;
        // If we burrowed down with NO food to heal, don't sit idle for 5 seconds healing 0 HP —
        // immediately dig an underground escape tunnel away from the mobs!
        boolean holdMinSafety = (canHealInside || !burrowed) ? shelterSealedTicks < 80 : shelterSealedTicks < 20;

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
            abortShelter(40);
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
        if (isSolidWall(state) && state.isFullCube(world, pos)) return CombatPlanner.CellKind.SOLID;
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
        if (motor.placeBlockAt(pos, slot) && tunnelCover(world, pos) == CombatPlanner.CellKind.SOLID) {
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
        boolean trapped, boolean hasLiveTarget, double targetDist, boolean creeperSwelling
    ) {
        return trapped && hasLiveTarget && !creeperSwelling && targetDist <= 3.8;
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
        return health < 18.0f && (foodLevel >= 18 || edibleFood > 0);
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
        if (shelterUnsealTicks > 140 || escapedBox) {
            burrowPillarBase = null;
            shelterState = ShelterState.NONE;
            if (combatStance == CombatPlanner.CombatStance.SHELTER) {
                combatStance = CombatPlanner.CombatStance.AUTO;
            }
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
                        shelterState = ShelterState.NONE;
                        if (combatStance == CombatPlanner.CombatStance.SHELTER) {
                            combatStance = CombatPlanner.CombatStance.AUTO;
                        }
                        return false;
                    }
                    activeStatus = "pillaring out of burrow";
                    return true;
                }
            }
            if (burrowPillarBase == null) {
                if (feet.getY() >= shelterStartY) {
                    shelterState = ShelterState.NONE;
                    if (combatStance == CombatPlanner.CombatStance.SHELTER) {
                        combatStance = CombatPlanner.CombatStance.AUTO;
                    }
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
                            motor.placeBlockAgainst(burrowPillarBase.down(), Direction.UP, downPoint, blockSlot);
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
        if (!Perception.isSolidSupport(st) || Perception.isUnbreakable(st) || Perception.isHazardBlock(st)) {
            return false;
        }
        // Never burrow through tree canopies (leaves) or 1-block-thick bridges/ledges with air underneath!
        if (st.isIn(net.minecraft.registry.tag.BlockTags.LEAVES)) {
            return false;
        }
        BlockState under2 = world.getBlockState(feet.down(2));
        if (!Perception.isSolidSupport(under2) || under2.isIn(net.minecraft.registry.tag.BlockTags.LEAVES)) {
            return false;
        }
        if (perception.isNearKnownLava(under.getX(), under.getY(), under.getZ())
                || perception.isNearKnownFluidAboveOrSide(under.getX(), under.getY(), under.getZ())) {
            return false;
        }
        return st.getHardness(world, under) <= 5.0f;
    }

    private static boolean isSolidWall(BlockState st) {
        return st != null && Perception.isSolidSupport(st);
    }

    private static boolean allCardinalWallsSolid(ClientWorld world, BlockPos feet, int dy) {
        for (Direction d : CARDINALS) {
            if (!isSolidWall(world.getBlockState(feet.up(dy).offset(d)))) return false;
        }
        return true;
    }

    static boolean isShelterRoofed(ClientWorld world, BlockPos feet) {
        return isSolidWall(world.getBlockState(feet.up(2)));
    }

    static boolean isShelterSealed(ClientWorld world, BlockPos feet) {
        return isSolidWall(world.getBlockState(feet.down()))
            && allCardinalWallsSolid(world, feet, 0)
            && allCardinalWallsSolid(world, feet, 1)
            && isShelterRoofed(world, feet);
    }

    // ===================== ENVIRONMENT / STEP SAFETY HELPERS =====================

    private void closeScreenIfOpen() {
        if (client.currentScreen != null) {
            gui.abort();
        }
    }

    private BlockPos emergencyWaterPos;
    private int emergencyWaterTicks;
    private int emergencyWaterAimStableTicks;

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
        return isSolidSupport.test(feet.down()) ? feet.down() : null;
    }

    private void handleLavaEscape(ClientPlayerEntity player, ClientWorld world) {
        int waterSlot = motor.findHotbarItem(Items.WATER_BUCKET);
        BlockPos feet = player.getBlockPos();
        if (waterSlot >= 0) {
            player.getInventory().selectedSlot = waterSlot;
            BlockPos support = findLavaEscapeWaterSupport(
                feet,
                p -> Perception.isSolidSupport(world.getBlockState(p)),
                p -> world.getBlockState(p).getFluidState().isIn(FluidTags.LAVA)
            );
            if (support != null) {
                Vec3d aimPoint = support.equals(feet.down())
                    ? new Vec3d(support.getX() + 0.5, support.getY() + 1.0, support.getZ() + 0.5)
                    : Vec3d.ofCenter(support);
                motor.lookAtPoint(aimPoint, Motor.LookMode.COMBAT);
                if (motor.currentAimErrorDeg() < 18.0 && client.interactionManager != null) {
                    var res = client.interactionManager.interactItem(player, Hand.MAIN_HAND);
                    if (res.isAccepted()) {
                        player.swingHand(Hand.MAIN_HAND);
                        emergencyWaterPos = feet.toImmutable();
                        emergencyWaterTicks = 180;
                        emergencyWaterAimStableTicks = 0;
                    }
                }
            } else {
                motor.lookAtAngles(player.getYaw(), 78f, Motor.LookMode.COMBAT);
                if (player.getPitch() > 62f && client.interactionManager != null) {
                    var res = client.interactionManager.interactItem(player, Hand.MAIN_HAND);
                    if (res.isAccepted()) {
                        player.swingHand(Hand.MAIN_HAND);
                        emergencyWaterPos = feet.toImmutable();
                        emergencyWaterTicks = 180;
                        emergencyWaterAimStableTicks = 0;
                    }
                }
            }
        }
        Vec3d bestExit = findSafeEscapeDirection(player, world, player.getPos(), true);
        motor.moveToward(bestExit, true, true, false, false);
    }

    private boolean tickReclaimEmergencyWater(ClientPlayerEntity player, ClientWorld world) {
        int bucketSlot = motor.findHotbarItem(Items.BUCKET);
        if (bucketSlot < 0) return false;
        BlockPos anchor = emergencyWaterPos != null ? emergencyWaterPos : player.getBlockPos();
        BlockPos bestSource = null;
        double bestDistSq = 4.6 * 4.6;
        Vec3d eye = player.getEyePos();
        for (int dx = -4; dx <= 4; dx++) {
            for (int dy = -2; dy <= 2; dy++) {
                for (int dz = -4; dz <= 4; dz++) {
                    BlockPos p = anchor.add(dx, dy, dz);
                    var fs = world.getBlockState(p).getFluidState();
                    if (!fs.isIn(FluidTags.WATER) || !fs.isStill()) continue;
                    Vec3d target = new Vec3d(p.getX() + 0.5, p.getY() + 0.85, p.getZ() + 0.5);
                    double sq = eye.squaredDistanceTo(target);
                    if (sq >= bestDistSq) continue;
                    var hit = world.raycast(new net.minecraft.world.RaycastContext(
                        eye, target, net.minecraft.world.RaycastContext.ShapeType.OUTLINE,
                        net.minecraft.world.RaycastContext.FluidHandling.SOURCE_ONLY, player));
                    if (hit.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK
                            && world.getBlockState(hit.getBlockPos()).getFluidState().isIn(FluidTags.WATER)
                            && world.getBlockState(hit.getBlockPos()).getFluidState().isStill()) {
                        bestDistSq = sq;
                        bestSource = hit.getBlockPos().toImmutable();
                    }
                }
            }
        }
        if (bestSource == null) {
            if (emergencyWaterTicks < 140) {
                emergencyWaterPos = null;
                emergencyWaterTicks = 0;
            }
            return false;
        }
        player.getInventory().selectedSlot = bucketSlot;
        Vec3d aim = new Vec3d(bestSource.getX() + 0.5, bestSource.getY() + 0.85, bestSource.getZ() + 0.5);
        motor.lookAtPoint(aim, Motor.LookMode.FINE);
        Vec3d end = eye.add(player.getRotationVec(1.0f).multiply(4.6));
        var hit = world.raycast(new net.minecraft.world.RaycastContext(
            eye, end, net.minecraft.world.RaycastContext.ShapeType.OUTLINE,
            net.minecraft.world.RaycastContext.FluidHandling.SOURCE_ONLY, player));
        boolean onWater = hit.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK
            && world.getBlockState(hit.getBlockPos()).getFluidState().isIn(FluidTags.WATER)
            && world.getBlockState(hit.getBlockPos()).getFluidState().isStill()
            && motor.currentAimErrorDeg() < 3.0;
        if (onWater) {
            emergencyWaterAimStableTicks++;
            if (emergencyWaterAimStableTicks >= 2 && client.interactionManager != null) {
                var res = client.interactionManager.interactItem(player, Hand.MAIN_HAND);
                if (res.isAccepted()) {
                    player.swingHand(Hand.MAIN_HAND);
                    emergencyWaterAimStableTicks = 0;
                    if (GuiHands.countItem(player, Items.WATER_BUCKET) > 0) {
                        emergencyWaterPos = null;
                        emergencyWaterTicks = 0;
                    }
                }
            }
        } else {
            emergencyWaterAimStableTicks = 0;
        }
        return true;
    }

    private int drownEscapeTicks;
    private int lastTickSeen;
    private int engageTargetId = -1;
    private int engageNoHitTicks;
    private float engageTargetLastHealth = -1f;
    private final Map<Integer, Integer> unreachableMobIgnoreUntil = new HashMap<>();

    private List<CombatPlanner.ThreatInfo> filterReachableThreats(List<CombatPlanner.ThreatInfo> raw, int currentTick) {
        if (unreachableMobIgnoreUntil.isEmpty() || raw.isEmpty()) return raw;
        List<CombatPlanner.ThreatInfo> out = new ArrayList<>(raw.size());
        for (CombatPlanner.ThreatInfo t : raw) {
            Integer until = unreachableMobIgnoreUntil.get(t.entityId());
            if (until != null && currentTick < until && !t.kind().isRanged() && t.dist() > 3.2) {
                continue;
            }
            out.add(t);
        }
        return out;
    }

    final FloodResponse flood = new FloodResponse();

    private FloodResponse.Cell floodSight(BlockPos pos) {
        return FloodResponse.classify(perception.getObserved(pos));
    }

    private boolean handleFlood(ClientPlayerEntity player, int currentTick) {
        BlockPos feet = player.getBlockPos();
        boolean intentional = emergencyWaterTicks > 0 || (descent != null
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
            if (gui.isBusy() || client.currentScreen != null) gui.abort();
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
                    motor.placeBlockAt(mouth, slot);
                }
                activeStatus = "plugging fresh water breach";
                return true;
            }
            flood.stopSealing();
        }
        if (!player.isSubmergedInWater()) return false;
        handleDrownEscape(player, client.world);
        activeStatus = "escaping flooded tunnel";
        return true;
    }

    private boolean isSafeDryRoof(BlockPos pos) {
        BlockState st = perception.getObserved(pos);
        BlockState above = perception.getObserved(pos.up());
        return st != null && !flood.protects(pos) && Perception.isSolidSupport(st)
            && !(st.getBlock() instanceof net.minecraft.block.FallingBlock)
            && !perception.isNearKnownLava(pos.getX(), pos.getY(), pos.getZ())
            && !Perception.isUnbreakable(st)
            && !Perception.isHazardBlock(st)
            && !st.isOf(Blocks.OBSIDIAN)
            && (above == null || above.getFluidState().isEmpty());
    }

    private void handleDrownEscape(ClientPlayerEntity player, ClientWorld world) {
        BlockPos feet = player.getBlockPos();
        drownEscapeTicks++;
        boolean breached = flood.near(feet);
        if (breached) {
            BlockPos escape = flood.closeExit(feet, this::floodSight);
            if (escape != null) {
                swimStep(player, feet, escape);
                return;
            }
        }
        // A visible patch of air must be connected by passable water, not merely above a wall.
        for (int dy = 2; !breached && dy <= 4; dy++) {
            BlockPos check = feet.up(dy);
            if (isObservedBreathableAir(check)) {
                motor.requestJump();
                motor.moveToward(Vec3d.ofCenter(check), false, true, false, false);
                return;
            }
            if (floodSight(check) != FloodResponse.Cell.WATER) break;
        }

        // 1. Perception-honest 3D BFS through observed passable (water/air) cells to the nearest breathable air cell!
        //    If BFS hasn't gotten our head into air within 2.5 seconds (or air <= 150), fall through immediately to carving an overhead air pocket!
        if (drownEscapeTicks <= 50 && player.getAir() > 150) {
            BlockPos step = findDrownEscapeStep(
                feet,
                12,
                pos -> (!breached || (!flood.protects(pos) && !flood.protects(pos.up()))) && isObservedSwimPassable(pos),
                pos -> isObservedBreathableAir(pos.up()) && (floodSight(pos) == FloodResponse.Cell.WATER
                    || Perception.isSolidSupport(perception.getObserved(pos.down())))
            );
            if (step != null) {
                swimStep(player, feet, step);
                return;
            }
        }

        // 2. Trapped beneath a solid flooded cave ceiling (2..4 blocks overhead):
        //    Scan dy=2..4 for the FIRST solid ceiling block so 3-4 block tall flooded caves never bob up/down resetting mining progress!
        //    Keep feet planted (NO jump — avoids vanilla's 5x airborne mining penalty!) and carve a 1-block breathing cavity upward!
        BlockPos reachableCeiling = findReachableDryCeiling(feet);
        if (reachableCeiling != null) {
            motor.mineBlock(reachableCeiling, true, false);
            return;
        }

        // 2a. Last-resort emergency breath refill: if air is critically low (<= 55) and carrying an empty bucket,
        //     scoop the water source right at head height to momentarily grab breath!
        if (player.getAir() <= 55) {
            int bucketSlot = motor.findHotbarItem(Items.BUCKET);
            BlockPos eyes = BlockPos.ofFloored(player.getEyePos());
            BlockState water = perception.getObserved(eyes);
            if (bucketSlot >= 0 && water != null && water.getFluidState().isIn(FluidTags.WATER)
                    && water.getFluidState().isStill() && motor.useBucket(bucketSlot, eyes)) return;
        }

        // 2b. If directly above has no dry mineable roof, swim horizontally under an adjacent column (dy=2..4) that does!
        for (Direction d : Direction.Type.HORIZONTAL) {
            BlockPos adj = feet.offset(d);
            if (isObservedSwimPassable(adj) && !flood.protects(adj) && !flood.protects(adj.up())
                    && findReachableDryCeiling(adj) != null) {
                swimStep(player, feet, adj);
                return;
            }
        }

        if (breached) {
            if (carveLateralEscape(player, feet)) return;
            if (drownEscapeTicks <= 12 && player.getAir() > 55) {
                // Look for a real exit through the inlet before committing to a blind last resort.
                motor.lookAtPoint(Vec3d.ofCenter(flood.breach()), Motor.LookMode.NORMAL);
                return;
            }
        }

        // 3. Fallback: swim straight upward (if water above, reach either air or a mineable roof!)
        motor.requestJump();
        if (Perception.isPassable(perception.getObserved(feet.up(2)))) {
            motor.moveToward(Vec3d.ofCenter(feet.up(2)), false, true, false, true);
            return;
        }
        Vec3d bank = findSafeEscapeDirection(player, world, player.getPos(), false);
        motor.moveToward(bank, false, true, false, true);
    }

    private void swimStep(ClientPlayerEntity player, BlockPos feet, BlockPos step) {
        // moveToward automatically jumps in water, including under an overhang. Here vertical
        // input must match the witnessed passage, even when it first goes down.
        int dy = step.getY() - feet.getY();
        Vec3d target = Vec3d.ofCenter(step);
        motor.moveRelativeToYaw(target.x - player.getX(), target.z - player.getZ(), false, dy > 0);
        if (dy > 0) motor.requestJump();
        if (dy < 0) motor.requestSneak();
        if (step.getX() != feet.getX() || step.getZ() != feet.getZ()) motor.lookAtPoint(target, Motor.LookMode.NORMAL);
    }

    /** A failed cap must not turn into a blind ascent up the inlet. Cut a level escape instead. */
    private boolean carveLateralEscape(ClientPlayerEntity player, BlockPos feet) {
        for (Direction d : CARDINALS) {
            BlockPos side = feet.offset(d);
            if (flood.protects(side) || flood.protects(side.up())) continue;
            boolean supported = Perception.isSolidSupport(perception.getObserved(side.down()));
            boolean openHead = Perception.isPassable(perception.getObserved(side.up()));
            // A head-height probe is safe while stationary; don't cut the lower wall or step
            // out over an unwitnessed drop.
            if (openHead && !supported) continue;
            BlockPos cut = openHead ? side : side.up();
            if (isSafeDryRoof(cut) && motor.findAimPoint(cut) != null) {
                motor.mineBlock(cut, false, false);
                return true;
            }
            if (isObservedSwimPassable(side)) {
                swimStep(player, feet, side);
                return true;
            }
        }
        return false;
    }

    private BlockPos findReachableDryCeiling(BlockPos feet) {
        for (int dy = 2; dy <= 4; dy++) {
            BlockPos candidate = feet.up(dy);
            if (flood.protects(candidate)) return null;
            BlockState st = perception.getObserved(candidate);
            if (Perception.isPassable(st)) continue;
            if (isSafeDryRoof(candidate) && motor.findAimPoint(candidate) != null) {
                return candidate;
            }
            return null; // first solid ceiling is unmineable or water-logged above
        }
        return null;
    }

    private boolean isObservedSwimPassable(BlockPos pos) {
        BlockState f = perception.getObserved(pos.getX(), pos.getY(), pos.getZ());
        BlockState h = perception.getObserved(pos.getX(), pos.getY() + 1, pos.getZ());
        return Perception.isPassable(f) && Perception.isPassable(h) && !f.blocksMovement() && !h.blocksMovement();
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

        BlockState feet = perception.getObserved(bx, by, bz);
        BlockState head = perception.getObserved(bx, by + 1, bz);
        if (feet == null || !feet.getFluidState().isEmpty() || !Perception.isPassable(head)
                || !head.getFluidState().isEmpty()) return false;
        if (!Perception.isPassable(feet)) {
            BlockState upHead = perception.getObserved(bx, by + 2, bz);
            if (!Perception.isSolidSupport(feet) || !Perception.isPassable(upHead)
                    || !upHead.getFluidState().isEmpty()) return false;
        } else {
            BlockState below = perception.getObserved(bx, by - 1, bz);
            if (!Perception.isSolidSupport(below) && (!Perception.isPassable(below)
                    || !below.getFluidState().isEmpty() || !Perception.isSolidSupport(perception.getObserved(bx, by - 2, bz)))) {
                return false;
            }
        }

        // Avoid stepping right into a SECOND hostile!
        for (CombatPlanner.ThreatInfo t : threats) {
            if (t.entityId() == ignoreEntityId) continue;
            if (Math.hypot(nx - t.x(), nz - t.z()) < 2.2) return false;
        }
        return true;
    }

    private boolean shouldJumpDirection(ClientPlayerEntity player, double dirX, double dirZ) {
        if (player.horizontalCollision) return true;
        int bx = (int) Math.floor(player.getX() + dirX * 0.9);
        int bz = (int) Math.floor(player.getZ() + dirZ * 0.9);
        BlockState ahead = perception.getObserved(bx, player.getBlockY(), bz);
        return ahead != null && Perception.isSolidSupport(ahead);
    }

    private boolean shouldJumpToward(ClientPlayerEntity player, Vec3d dest) {
        if (player.horizontalCollision) return true;
        double dx = dest.x - player.getX();
        double dz = dest.z - player.getZ();
        double len = Math.hypot(dx, dz);
        if (len < 0.1) return false;
        return shouldJumpDirection(player, dx / len, dz / len);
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

    private Vec3d findSafeEscapeDirection(ClientPlayerEntity player, ClientWorld world, Vec3d origin, boolean avoidLava) {
        BlockPos p = player.getBlockPos();
        BlockPos best = null;
        double bestDist = Double.POSITIVE_INFINITY;
        for (int dx = -4; dx <= 4; dx++) {
            for (int dz = -4; dz <= 4; dz++) {
                // Only dy = 0..1! A player in water cannot jump onto a dy = +2 cliff ledge!
                for (int dy = 0; dy <= 1; dy++) {
                    BlockPos cand = p.add(dx, dy, dz);
                    BlockState f = world.getBlockState(cand);
                    BlockState h = world.getBlockState(cand.up());
                    BlockState b = world.getBlockState(cand.down());
                    if (f.isAir() && f.getFluidState().isEmpty() && h.isAir() && h.getFluidState().isEmpty()
                            && Perception.isSolidSupport(b)) {
                        if (avoidLava && perception.isNearKnownLava(cand.getX(), cand.getY(), cand.getZ())) continue;
                        double d = cand.getSquaredDistance(p);
                        if (d < bestDist) {
                            bestDist = d;
                            best = cand;
                        }
                    }
                }
            }
        }
        return best != null ? Vec3d.ofBottomCenter(best) : origin.add(3.0, 1.0, 0.0);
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

    private static boolean isNearContactHazard(ClientWorld world, BlockPos feetPos) {
        if (world == null || feetPos == null) return false;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = -1; dy <= 1; dy++) {
                    if (isContactHazardBlock(world.getBlockState(feetPos.add(dx, dy, dz)))) {
                        return true;
                    }
                }
            }
        }
        return false;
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
