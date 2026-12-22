package io.gameharness.survival;

import java.util.List;

/**
 * Pure combat threat-scoring, combat-flow escape/cliff evaluation, tactical action selection,
 * and emergency shelter mode selection. Kept free of Minecraft client singletons so it is
 * directly unit-testable with JUnit 5.
 */
final class CombatPlanner {
    private CombatPlanner() {}

    // One roughly 40-tick throw cycle plus time to get the shield facing the next shot.
    static final int TRIDENT_GUARD_TICKS = 50;

    enum CombatStance {
        AUTO, AGGRESSIVE, DEFENSIVE, FLEE, SHELTER;

        static CombatStance parse(String raw) {
            if (raw == null || raw.isBlank()) return AUTO;
            return switch (raw.trim().toLowerCase()) {
                case "aggressive" -> AGGRESSIVE;
                case "defensive" -> DEFENSIVE;
                case "flee" -> FLEE;
                case "shelter" -> SHELTER;
                default -> AUTO;
            };
        }

        String wireName() {
            return name().toLowerCase();
        }
    }

    enum ThreatKind {
        CREEPER, BABY_ZOMBIE, SKELETON, BLAZE, TRIDENT_DROWNED, SPIDER, ZOMBIE, RANGED_OTHER, MELEE_OTHER;

        boolean isRanged() {
            return this == SKELETON || this == BLAZE || this == TRIDENT_DROWNED || this == RANGED_OTHER;
        }

        boolean isFast() {
            return this == BABY_ZOMBIE || this == SPIDER;
        }

        String wireName() {
            return name().toLowerCase();
        }
    }

    enum TacticalAction {
        FIGHT,
        RUSH,
        SHIELD_ADVANCE,
        SHIELD_HOLD,
        CREEPER_KITE,
        CREEPER_BLOCK,
        RETREAT_EAT,
        FLEE,
        EVADE_TRIDENT,
        EMERGENCY_SHELTER,
        CAUTIOUS_PEEK
    }

    enum ShelterMode {
        NONE,
        BOX_OR_CORNER,
        BURROW_DOWN
    }

    enum CellKind {
        UNKNOWN,
        PASSABLE,
        SOLID,
        WATER,
        HAZARD
    }

    @FunctionalInterface
    interface CellProbe {
        CellKind probe(int x, int y, int z);
    }

    record ThreatInfo(
        int entityId,
        ThreatKind kind,
        double x,
        double y,
        double z,
        double vx,
        double vy,
        double vz,
        double dist,
        float creeperFuse,
        boolean creeperSwelling,
        boolean rangedDrawing,
        boolean occluded,
        int memoryAgeTicks
    ) {
        boolean primed() {
            return kind == ThreatKind.CREEPER && (creeperSwelling || creeperFuse > 0.05f);
        }

        boolean firingLine() {
            return kind.isRanged() && dist <= (kind == ThreatKind.BLAZE ? BlazeVolley.RANGE : 18);
        }

        boolean tridentRisk() {
            return kind == ThreatKind.TRIDENT_DROWNED && dist <= 18
                && (!occluded || memoryAgeTicks <= TRIDENT_GUARD_TICKS);
        }

        boolean blastRisk() {
            if (kind != ThreatKind.CREEPER) return false;
            // Turning away isn't evidence a fuse stopped. Guard for the remaining
            // vanilla fuse plus a short observation margin, never the full mob memory.
            if (primed()) return dist <= 6.5 && (!occluded || memoryAgeTicks <= 30 * (1 - creeperFuse) + 3);
            return dist <= 5 && (!occluded || memoryAgeTicks <= 8);
        }
    }

    record CombatContext(
        float health,
        float maxHealth,
        int food,
        boolean hasFood,
        double weaponScore,
        boolean hasShield,
        boolean shieldReady,
        int armorPoints,
        int scaffoldBlocks,
        boolean hasDigTool,
        boolean trapped,
        double bestRetreatScore,
        CombatStance stance,
        List<ThreatInfo> threats,
        boolean incomingArrow
    ) {}

    record EscapeAssessment(
        double dirX,
        double dirZ,
        double bestScore,
        int openBearings,
        boolean trapped
    ) {}

    /** Score a threat for targeting priority (higher = handle first). */
    static double scoreThreat(ThreatInfo t) {
        if (t == null) return Double.NEGATIVE_INFINITY;
        double d = Math.max(0.5, t.dist());
        double base;
        if (t.kind() == ThreatKind.CREEPER && (t.creeperSwelling() || t.creeperFuse() > 0.05f || d < 5.0)) {
            base = 150.0 + t.creeperFuse() * 110.0 + (t.creeperSwelling() ? 25.0 : 0.0) - d * 6.0;
        } else if (t.kind() == ThreatKind.BABY_ZOMBIE && d < 9.5) {
            base = 118.0 - d * 6.5;
        } else if (t.kind().isRanged()) {
            base = 78.0 - d * 2.2 + (t.rangedDrawing() ? 16.0 : 0.0) + (d < 4.5 ? 18.0 : 0.0);
        } else if (t.kind() == ThreatKind.SPIDER) {
            base = 84.0 - d * 5.0;
        } else if (t.kind() == ThreatKind.CREEPER) {
            base = 76.0 - d * 4.0;
        } else {
            base = 82.0 - d * 5.2;
        }
        // Any unoccluded melee attacker right on us ALWAYS outscores a distant archer so we never
        // turn our shield toward a 10m skeleton while a zombie bites our flank!
        if (!t.occluded() && !t.kind().isRanged()) {
            if (d <= 2.9) base += 45.0;
            else if (d <= 4.3) base += 28.0;
            else if (d <= 5.6) base += 12.0;
        }
        if (t.occluded()) {
            base -= 22.0 + Math.min(30.0, t.memoryAgeTicks() * 0.35);
        }
        return base;
    }

    /** Pick highest-priority threat from visible + remembered threats. */
    static ThreatInfo pickPrimaryThreat(List<ThreatInfo> threats) {
        ThreatInfo best = null;
        int bestPriority = -1;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (ThreatInfo t : threats) {
            int priority = t.blastRisk() ? (t.primed() ? 4 : 3) : t.occluded() ? 0 : t.dist() <= 3.1 ? 2 : 1;
            double s = scoreThreat(t);
            if (priority > bestPriority || (priority == bestPriority && s > bestScore)) {
                bestPriority = priority;
                bestScore = s;
                best = t;
            }
        }
        return best;
    }

    static ThreatInfo tridentThreat(List<ThreatInfo> threats) {
        ThreatInfo best = null;
        for (ThreatInfo t : threats) {
            if (!t.tridentRisk()) continue;
            if (best == null || (best.occluded() && !t.occluded())
                    || (best.occluded() == t.occluded() && t.dist() < best.dist())) best = t;
        }
        return best;
    }

    static ThreatInfo firingThreat(List<ThreatInfo> threats) {
        ThreatInfo nearest = null;
        for (var t : threats) {
            if (!t.firingLine() || t.occluded()) continue;
            if (nearest == null || t.dist() < nearest.dist()) nearest = t;
        }
        return nearest;
    }

    /** A full attack meter isn't permission to drop a warm shield into a
     * loaded crossbow. Otherwise take the swing and guard while it recharges. */
    static boolean guardMelee(boolean incoming, boolean aboutToFire, boolean exposed,
                              boolean readyToStrike, boolean crowded) {
        return incoming || aboutToFire || !readyToStrike && (exposed || crowded);
    }

    /** Compute weighted threat pressure for fight-vs-flee-vs-shelter decisions. */
    static double threatPressure(List<ThreatInfo> threats) {
        double pressure = 0.0;
        for (ThreatInfo t : threats) {
            if (t.dist() > 13.0) continue;
            double closeness = t.dist() <= 4.5 ? 1.25 : (t.dist() <= 8.5 ? 1.0 : 0.65);
            double weight = switch (t.kind()) {
                case CREEPER -> (t.creeperSwelling() || t.creeperFuse() > 0.05f) ? 2.0 : 1.35;
                case BABY_ZOMBIE -> 1.65;
                case SKELETON, BLAZE, TRIDENT_DROWNED, RANGED_OTHER -> 1.25;
                case SPIDER -> 1.15;
                default -> 1.0;
            };
            if (t.occluded()) {
                weight *= 0.65;
            }
            pressure += weight * closeness;
        }
        return pressure;
    }

    static TacticalAction decideAction(CombatContext ctx) {
        return decideAction(ctx, false);
    }

    static TacticalAction decideAction(CombatContext ctx, boolean retreating) {
        return decideAction(ctx, retreating, tridentThreat(ctx.threats()) != null);
    }

    /** A passing loss of sight or a new plan must not turn a runner back into the pack. */
    static TacticalAction decideAction(CombatContext ctx, boolean retreating, boolean tridentFire) {
        return decideAction(ctx, retreating, tridentFire, pickPrimaryThreat(ctx.threats()), false);
    }

    static TacticalAction decideAction(CombatContext ctx, boolean retreating, boolean tridentFire,
                                       ThreatInfo primary, boolean separated) {
        TacticalAction action = chooseAction(ctx, tridentFire, primary);
        if (!retreating) return action;
        // A safe counter is a change in the encounter, not simply spotting a
        // different mob on the next tick. The executor checks the whole approach.
        if (ctx.threats().size() == 1 && ctx.weaponScore() >= 6.5 && ctx.health() >= 11
                && ctx.food() > 6 && !primary.occluded() && !primary.blastRisk()) {
            boolean shielded = ctx.hasShield() && ctx.shieldReady();
            if ((ctx.trapped() || separated) && (primary.kind() == ThreatKind.SKELETON || primary.kind() == ThreatKind.BLAZE)
                    && primary.dist() <= (shielded && separated ? 14 : 9.5)
                    && (action == TacticalAction.RUSH || action == TacticalAction.SHIELD_ADVANCE
                        || action == TacticalAction.FIGHT)) return action;
            if (separated && !primary.kind().isRanged() && primary.kind() != ThreatKind.CREEPER
                    && !ctx.incomingArrow() && primary.dist() <= 4.5 && action == TacticalAction.FIGHT) return action;
        }
        return switch (action) {
            case CAUTIOUS_PEEK, FIGHT, RUSH, SHIELD_ADVANCE, CREEPER_KITE -> TacticalAction.FLEE;
            default -> action;
        };
    }

    /** A fast corner enclosure is useful against a sustained pack only with
     * time to place it. Actual burrowing has its own stricter safety check. */
    static boolean canTakeRefuge(List<ThreatInfo> hazards) {
        int visible = 0;
        for (var t : hazards) {
            if (t.dist() > 18 && !t.firingLine()) continue;
            if (t.blastRisk() || t.kind().isRanged() || t.dist() < (t.kind().isFast() ? 7.5 : 5.5)) return false;
            if (!t.occluded() && t.dist() <= 11) visible++;
        }
        return visible >= 2;
    }

    /** A cold shield takes five ticks to activate. A late shot from behind
     * calls for a sidestep, not a U-turn that finishes after impact. */
    static boolean turnForShot(double dx, double dz, double vx, double vz, float yaw) {
        double radians = Math.toRadians(yaw);
        return -Math.sin(radians) * dx + Math.cos(radians) * dz >= 0
            || -(dx * vx + dz * vz) >= 5 * (vx * vx + vz * vz);
    }

    private static TacticalAction chooseAction(CombatContext ctx, boolean tridentFire, ThreatInfo primary) {
        List<ThreatInfo> threats = ctx.threats();
        boolean canShelter = ctx.scaffoldBlocks() >= 1 && (ctx.scaffoldBlocks() >= 4 || ctx.hasDigTool());
        boolean shieldUsable = ctx.hasShield() && ctx.shieldReady();

        // A flight alone is sufficient. Never chase down the bank, or let an
        // unrelated target steal the shield, except to block an imminent blast.
        if (tridentFire && (primary == null || !primary.blastRisk())) return TacticalAction.EVADE_TRIDENT;
        if (primary == null) {
            if (ctx.incomingArrow() && shieldUsable) return TacticalAction.SHIELD_HOLD;
            return TacticalAction.CAUTIOUS_PEEK;
        }

        if (primary.blastRisk()) {
            // Raise the shield before turning or waiting for the fuse to run down:
            // vanilla blocking doesn't take effect on the first use tick.
            if (shieldUsable && (primary.primed() || primary.dist() <= 3.2 || ctx.trapped()
                    || ctx.bestRetreatScore() < 1.5)) return TacticalAction.CREEPER_BLOCK;
            if (!primary.primed() && !primary.occluded() && !ctx.trapped() && threats.size() == 1
                    && !ctx.incomingArrow() && ctx.stance() != CombatStance.FLEE && ctx.stance() != CombatStance.SHELTER
                    && ctx.weaponScore() >= 6.5 && ctx.health() >= 14 && primary.dist() <= 3.9) {
                return TacticalAction.CREEPER_KITE;
            }
            return TacticalAction.FLEE;
        }
        if (primary.kind() == ThreatKind.CREEPER && !primary.occluded()) return TacticalAction.FLEE;
        boolean anyVisible = false;
        boolean hasRanged = false;
        int shooters = 0;
        for (ThreatInfo t : threats) {
            if (!t.occluded()) anyVisible = true;
            if (t.kind().isRanged() && t.dist() <= 14.0) hasRanged = true;
            if (!t.occluded() && t.firingLine()) shooters++;
        }

        if (ctx.stance() == CombatStance.SHELTER && ctx.health() < ctx.maxHealth() && anyVisible) {
            if (canShelter) return TacticalAction.EMERGENCY_SHELTER;
            return TacticalAction.FLEE;
        }

        // 2. Explicit FLEE stance
        if (ctx.stance() == CombatStance.FLEE) {
            if (ctx.trapped() && canShelter) return TacticalAction.EMERGENCY_SHELTER;
            return TacticalAction.FLEE;
        }

        double pressure = threatPressure(threats);
        boolean underEquipped = ctx.weaponScore() < 6.5; // no sword or axe
        float effHealth = ctx.health() + ctx.armorPoints() * 0.25f;

        // A short, armed sprint beats stopping to eat in a lone archer's line of fire.
        // The motor still needs a witnessed dry approach; a gap is never a jump order.
        if (primary.kind().isRanged() && !primary.occluded()) {
            if (shooters > 1) {
                if (ctx.trapped() && canShelter && ctx.health() <= 9) return TacticalAction.EMERGENCY_SHELTER;
                return TacticalAction.FLEE;
            }
            if (primary.kind() == ThreatKind.BLAZE && ctx.incomingArrow() && !shieldUsable)
                return TacticalAction.FLEE;
            // A broken axe leaves the pick useful for a cornered strike, not
            // for crossing open ground under fire. The executor checks reach.
            if (primary.dist() > 3.1 && underEquipped && shieldUsable) return TacticalAction.FLEE;
            if (primary.dist() <= 3.1 && ctx.health() >= 9 && !underEquipped && shooters == 1) {
                return shieldUsable && ctx.incomingArrow() ? TacticalAction.SHIELD_HOLD : TacticalAction.FIGHT;
            }
            if (primary.kind() == ThreatKind.BLAZE && primary.dist() > 3.1) {
                if (underEquipped || ctx.health() < 12 || ctx.food() <= 6 || threats.size() != 1)
                    return TacticalAction.FLEE;
                if (ctx.incomingArrow()) return shieldUsable ? TacticalAction.SHIELD_HOLD : TacticalAction.FLEE;
                if (shieldUsable) return TacticalAction.SHIELD_ADVANCE;
                // The executor also requires enough time before the next volley.
                return primary.dist() <= 7 && ctx.health() >= 16 && ctx.stance() != CombatStance.DEFENSIVE
                    ? TacticalAction.RUSH : TacticalAction.FLEE;
            }
            if (!shieldUsable && !underEquipped && ctx.health() >= 11 && ctx.food() > 6
                    && primary.kind() == ThreatKind.SKELETON && primary.dist() <= 9.5
                    && shooters == 1 && pressure <= 1.6) {
                return TacticalAction.RUSH;
            }
        }

        // A short shuffle against the back wall isn't space for a full bite. Start
        // enclosing the position while the attackers are still outside the doorway.
        if (canShelter && ctx.health() <= 9 && underEquipped && !shieldUsable
                && (ctx.trapped() || (ctx.hasFood() && ctx.bestRetreatScore() < 5)) && pressure >= 1.2) {
            return TacticalAction.EMERGENCY_SHELTER;
        }

        // 2b. Mid-combat tactical breather: when injured AND actually hungry (<=17 food stops regen, or <=9.5 HP needing saturation burst),
        //     create brief separation and eat to rapidly regenerate HP instead of fighting until death or fleeing endlessly!
        boolean needsFoodNow = (ctx.food() <= 17 && ctx.health() <= 13.5f)
            || (ctx.food() < 20 && ctx.health() <= 9.5f)
            || (ctx.food() <= 10 && ctx.health() <= 17.0f);
        boolean wantMidCombatEat = ctx.hasFood()
            && needsFoodNow
            && !ctx.trapped()
            && ctx.stance() != CombatStance.AGGRESSIVE;
        if (wantMidCombatEat && (ctx.health() > 7.5f || !canShelter || ctx.bestRetreatScore() >= 3.5)) {
            return TacticalAction.RETREAT_EAT;
        }

        // 3. Autonomous fight vs flee vs emergency shelter evaluation
        boolean wantEscape;
        if (ctx.stance() == CombatStance.AGGRESSIVE) {
            wantEscape = ctx.health() <= 4.5f || (ctx.health() <= 7.0f && underEquipped && pressure >= 2.0);
        } else if (ctx.stance() == CombatStance.DEFENSIVE) {
            wantEscape = (shieldUsable && !underEquipped)
                ? (ctx.health() <= 8.0f || (ctx.health() <= 10.5f && ctx.hasFood()))
                : (ctx.health() <= 10.5f || (underEquipped && pressure >= 1.2) || (pressure >= 2.3 && !shieldUsable));
        } else { // AUTO
            if (!underEquipped && shieldUsable) {
                // Armed + shield ready: kite-fight with shield raised instead of turning our back to flee!
                wantEscape = ctx.health() <= 6.0f
                    || (ctx.health() <= 8.5f && ctx.hasFood() && ctx.trapped())
                    || (pressure >= 4.2 && effHealth < 12.0f && ctx.trapped());
            } else {
                wantEscape = ctx.health() <= 7.5f
                    || (ctx.health() <= 10.0f && (underEquipped || pressure >= 1.5 || !shieldUsable))
                    || (ctx.health() <= 12.0f && underEquipped && pressure >= 1.2)
                    || (pressure >= 3.2 && effHealth < 15.0f && !shieldUsable)
                    || (primary.kind() == ThreatKind.BABY_ZOMBIE && primary.dist() < 6.5
                        && (ctx.health() <= 9.5f || (underEquipped && ctx.health() <= 13.5f)));
            }
        }

        if (wantEscape) {
            boolean canHealInShelter = ctx.hasFood() || ctx.food() >= 18;
            boolean meleeBitingNow = false;
            for (ThreatInfo t : threats) {
                if (!t.occluded() && !t.kind().isRanged() && t.dist() <= 3.6) {
                    meleeBitingNow = true;
                    break;
                }
            }
            if (canShelter) {
                // Emergency shelter is a true last resort:
                // - genuinely cornered/hemmed in (will heal if fed, or tunnel out if no food), OR
                // - critically injured WITH food to heal while under heavy/ranged pressure AND no melee mob already biting us!
                // Never drop sword+shield in open terrain to stare at the dirt while a spider/zombie is inside 3.6m!
                boolean hemmedIn = ctx.trapped() || ctx.bestRetreatScore() < 2.0;
                boolean criticalHealShelter = ctx.health() <= 7.5f && canHealInShelter && !meleeBitingNow
                    && (pressure >= 2.2 || (hasRanged && !shieldUsable && pressure >= 1.2));
                if ((hemmedIn && (!meleeBitingNow || ctx.trapped())) || criticalHealShelter) {
                    return TacticalAction.EMERGENCY_SHELTER;
                }
            }
            // Flight execution can sidestep, build cover or fight from a dead end.
            return TacticalAction.FLEE;
        }

        // 4. All threats currently occluded behind cover -> cautious peek (never drop guard!)
        if (!anyVisible) {
            return TacticalAction.CAUTIOUS_PEEK;
        }

        // 5. Incoming arrow or ranged skeleton engagement with shield
        //    Never slow-walk forward in SHIELD_ADVANCE toward a distant skeleton when a close melee mob is on us!
        boolean hasCloseMelee = false;
        for (ThreatInfo t : threats) {
            if (!t.occluded() && !t.kind().isRanged() && t.dist() <= 6.0) {
                hasCloseMelee = true;
                break;
            }
        }
        if (ctx.incomingArrow() && shieldUsable && !hasCloseMelee) {
            return TacticalAction.SHIELD_HOLD;
        }
        if (primary.kind().isRanged() && primary.dist() > 3.1) {
            // Don't walk through the front rank to reach an archer.
            return shieldUsable && !hasCloseMelee ? TacticalAction.SHIELD_ADVANCE : TacticalAction.FLEE;
        }

        return TacticalAction.FIGHT;
    }

    /** A visible attacker in the doorway is already inside the defensive perimeter. */
    static boolean shelterBreach(List<ThreatInfo> threats, boolean exiting, boolean hitOrProjectile) {
        return shelterBreach(threats, exiting, hitOrProjectile, Integer.MAX_VALUE);
    }

    static boolean shelterBreach(List<ThreatInfo> threats, boolean exiting, boolean hitOrProjectile, int burrowRimY) {
        if (hitOrProjectile) return true;
        for (ThreatInfo t : threats) {
            if (t.blastRisk()) return true;
            // Once below the rim, distance alone cannot tell an attacker outside the shaft
            // from one inside. Actual column overlap is checked separately, including the cap.
            if (!exiting && t.y() >= burrowRimY) continue;
            if (t.tridentRisk()) return true;
            if (!t.occluded() && (t.dist() <= 3.8 || (exiting && t.firingLine()))) {
                return true;
            }
        }
        return false;
    }

    /** A dig commits the player to facing down for several hits before a cap is possible. */
    static boolean safeToBurrow(List<ThreatInfo> threats, boolean underFire) {
        if (underFire) return false;
        for (ThreatInfo t : threats) {
            if (t.kind() == ThreatKind.BLAZE && t.rangedDrawing() && t.firingLine()) return false;
            if (t.tridentRisk() || t.dist() <= (t.kind().isRanged() ? 16 : t.kind().isFast() ? 10 : 7)) return false;
        }
        return true;
    }

    /** Size a gap for the remaining use time. A camera turn alone isn't cover. */
    static boolean canFinishBite(double px, int py, double pz, List<ThreatInfo> threats, CellProbe probe,
                                 int ticksLeft, boolean underFire) {
        if (underFire) return false;
        for (ThreatInfo t : threats) {
            if (t.blastRisk()) return false;
            double gap = t.kind().isRanged() ? (t.rangedDrawing() || t.tridentRisk() ? 18 : 16)
                : 2.8 + ticksLeft * (t.kind().isFast() ? 0.23 : 0.14);
            if (t.dist() > gap && !(t.kind() == ThreatKind.BLAZE && t.rangedDrawing() && t.firingLine())) continue;
            if (!t.occluded() || !breaksSight((int) Math.floor(px), py, (int) Math.floor(pz), t, probe)) return false;
        }
        return true;
    }

    record Approach(double dx, double dz, boolean jump, boolean runout) {}

    /** Stay at striking range. A second mob or a partly charged axe alone
     * isn't a reason to walk out of reach and then charge back in. */
    static Approach meleeStep(double px, int py, double pz, float yaw, ThreatInfo target,
                              List<ThreatInfo> threats, CellProbe probe, double range,
                              float cooldown, boolean flank, int side) {
        if (target.kind() == ThreatKind.BLAZE && target.rangedDrawing() && target.dist() >= 2
                && Math.hypot(target.x() - px, target.z() - pz) >= 1.95) {
            // Close behind the shield to interrupt a volley with point-blank melee.
            return approach(px, py, pz, yaw, target, threats, probe, false, side);
        }
        double spacing = target.kind().isRanged() ? 1.3 : cooldown < 0.75f ? 2.45 : 1.9;
        if (range < spacing) {
            var kite = computeCombatKiteBearing(px, py, pz, target, threats, probe);
            return escapeInput(px, py, pz, yaw, kite, threats, probe);
        }
        if (range <= (target.kind().isRanged() ? 2.5 : 2.85)) return null;
        return approach(px, py, pz, yaw, target, threats, probe, flank, side);
    }

    private enum ApproachPath { ORDINARY, COUNTER, WIDE_FLANK }

    /** Choose among actual forward/strafe key combinations, not a ray between them.
     * A flank may sidestep a wall but never cut diagonally through it or leap a gap. */
    static Approach approach(double px, int py, double pz, float yaw, ThreatInfo target,
                             List<ThreatInfo> threats, CellProbe probe, boolean flank, int side) {
        return approach(px, py, pz, yaw, target, threats, probe, flank, side, ApproachPath.ORDINARY);
    }

    static Approach counterApproach(double px, int py, double pz, float yaw, ThreatInfo target,
                                    CellProbe probe, boolean flank, int side) {
        var step = approach(px, py, pz, yaw, target, List.of(), probe, flank, side, ApproachPath.COUNTER);
        if (step != null || flank) return step;
        return approach(px, py, pz, yaw, target, List.of(), probe, true, side, ApproachPath.COUNTER);
    }

    /** Allow a wider flank only for an already authorized shield advance.
     * Two level treads can lead around a broken edge. Verify the rest of the
     * path from there and issue only the first step, never a blind charge. */
    static Approach guardedFlank(double px, int py, double pz, float yaw, ThreatInfo target,
                                List<ThreatInfo> threats, CellProbe probe, int side) {
        if (threats.size() != 1 || target.occluded() || target.dist() <= 3.1 || target.dist() > 14
                || target.kind() != ThreatKind.SKELETON && target.kind() != ThreatKind.BLAZE) return null;
        if (Math.hypot(target.x() - px, target.z() - pz) < 3 || Math.abs(target.y() - py) > 1.5) return null;
        var step = approach(px, py, pz, yaw, target, threats, probe, true, side, ApproachPath.COUNTER);
        return step != null ? step : approach(px, py, pz, yaw, target, threats, probe, true, side, ApproachPath.WIDE_FLANK);
    }

    private static Approach approach(double px, int py, double pz, float yaw, ThreatInfo target,
                                     List<ThreatInfo> threats, CellProbe probe, boolean flank, int side,
                                     ApproachPath path) {
        double tx = target.x() - px, tz = target.z() - pz;
        double len = Math.max(0.01, Math.hypot(tx, tz));
        boolean blaze = target.kind() == ThreatKind.BLAZE;
        if (blaze && (target.occluded() || len < 1.25)) return null;
        // A hovering target supplies no evidence of a floor. Allow a level approach
        // one observed stretch at a time, but verify the final stance or any ascent.
        boolean wide = path == ApproachPath.WIDE_FLANK;
        boolean needStance = path != ApproachPath.ORDINARY || blaze && (len < 5 || Math.abs(target.y() - py) > 1.5);
        int x = (int) Math.floor(px), z = (int) Math.floor(pz);
        if (wide && dryStep(probe, x, py, z, x, z) != py) return null;
        double best = Double.NEGATIVE_INFINITY;
        double bestX = 0, bestZ = 0;
        boolean jump = false, sprint = false;
        for (int i = 0; i < 8; i++) {
            double angle = Math.toRadians(yaw + 45 * i);
            double dx = -Math.sin(angle), dz = Math.cos(angle);
            if (Math.abs(dx) < 1e-8) dx = 0;
            if (Math.abs(dz) < 1e-8) dz = 0;
            double forward = (tx * dx + tz * dz) / len;
            if (forward < (flank ? -0.25 : 0.52)) continue;
            double sx = px + dx, sz = pz + dz;
            int bx = (int) Math.floor(sx), bz = (int) Math.floor(sz);
            if (x == bx && z == bz) continue;
            int by = dryStep(probe, x, py, z, bx, bz);
            if (by == Integer.MIN_VALUE) continue;
            boolean intercepted = false;
            for (ThreatInfo other : threats) {
                if (other.entityId() == target.entityId()) continue;
                if (Math.hypot(sx - other.x(), sz - other.z()) < (other.kind() == ThreatKind.CREEPER ? 4 : 2.5)) {
                    intercepted = true;
                    break;
                }
            }
            if (intercepted) continue;
            int endX = (int) Math.floor(sx + dx), endZ = (int) Math.floor(sz + dz);
            int endY = endX == bx && endZ == bz ? Integer.MIN_VALUE : dryStep(probe, bx, by, bz, endX, endZ);
            boolean runout = endY != Integer.MIN_VALUE;
            if (wide && (by != py || endY != py)) continue;
            if (blaze && !needStance && !runout) continue;
            if (by > py && !safeLaunch(probe, x, py, z, bx, bz, endX, endZ)) continue;
            double lateral = (tx * dz - tz * dx) / len;
            double score = forward * 5 + (runout ? 1 : 0);
            if (flank) score += Math.abs(lateral) * 5 + lateral * side * 2;
            if (target.y() >= py + 1) score += (by - py) * 5;
            else if (by != py) score -= 0.75;
            if (score <= best) continue;
            if (!needStance || dryApproach(wide ? endX : bx, by, wide ? endZ : bz, target, probe)) {
                best = score;
                bestX = dx;
                bestZ = dz;
                jump = by > py;
                sprint = runout;
            }
        }
        return best == Double.NEGATIVE_INFINITY ? null : new Approach(bestX, bestZ, jump, sprint);
    }

    /** After the first step (possibly a flank), require observed treads to
     * striking distance. An open step along a cliff is not a way up it. */
    private static boolean dryApproach(int x, int y, int z, ThreatInfo target, CellProbe probe) {
        double dx = target.x() - x - 0.5, dz = target.z() - z - 0.5;
        double dist = Math.hypot(dx, dz);
        int startX = x, startZ = z;
        for (int i = 1; i <= Math.ceil(dist); i++) {
            if (Math.hypot(target.x() - x - 0.5, target.z() - z - 0.5) <= 2.5
                    && Math.abs(y - target.y()) <= 1.5) return true;
            int bx = startX + (int) Math.round(dx * i / dist);
            int bz = startZ + (int) Math.round(dz * i / dist);
            if (bx == x && bz == z) continue;
            y = dryStep(probe, x, y, z, bx, bz);
            if (y == Integer.MIN_VALUE) return false;
            x = bx;
            z = bz;
        }
        return Math.abs(y - target.y()) <= 1.5;
    }

    /** Map a world-space escape onto actual movement keys while the gaze is
     * elsewhere. Reject diagonal corner cuts and steps toward a nearby attacker. */
    static Approach escapeInput(double px, int py, double pz, float yaw, EscapeAssessment route,
                                List<ThreatInfo> threats, CellProbe probe) {
        return escapeInput(px, py, pz, yaw, route, threats, probe, 0, 0);
    }

    /** A witnessed flight can be dodged without knowing who fired it. If
     * already escaping, take a diagonal that still advances along the route. */
    static Approach escapeInput(double px, int py, double pz, float yaw, EscapeAssessment route,
                                List<ThreatInfo> threats, CellProbe probe, double shotX, double shotZ) {
        double speed = Math.hypot(shotX, shotZ);
        int x = (int) Math.floor(px), z = (int) Math.floor(pz);
        double best = Double.NEGATIVE_INFINITY, bestX = 0, bestZ = 0;
        boolean jump = false, runout = false;
        for (int i = 0; i < 8; i++) {
            double angle = Math.toRadians(yaw + 45 * i);
            double dx = -Math.sin(angle), dz = Math.cos(angle);
            double along = route == null ? 0 : route.dirX() * dx + route.dirZ() * dz;
            if (route != null && along < 0.6) continue;
            double lateral = speed > 1e-4 ? Math.abs(shotX * dz - shotZ * dx) / speed : 0;
            if (route == null && lateral < 0.7) continue;
            int bx = (int) Math.floor(px + dx), bz = (int) Math.floor(pz + dz);
            if (x == bx && z == bz) continue;
            int by = dryStep(probe, x, py, z, bx, bz);
            if (by == Integer.MIN_VALUE) continue;
            boolean closing = false;
            for (var t : threats) {
                double gap = Math.hypot(px - t.x(), pz - t.z());
                if ((t.blastRisk() || gap < 3.5) && Math.hypot(px + dx - t.x(), pz + dz - t.z()) < gap) {
                    closing = true;
                    break;
                }
            }
            if (closing) continue;
            int ex = (int) Math.floor(px + 2 * dx), ez = (int) Math.floor(pz + 2 * dz);
            boolean runway = (ex != bx || ez != bz) && dryStep(probe, bx, by, bz, ex, ez) != Integer.MIN_VALUE;
            if (by > py && !safeLaunch(probe, x, py, z, bx, bz, ex, ez)) continue;
            double score = along + lateral * 0.85 + (runway ? 0.12 : 0);
            if (score > best) {
                best = score;
                bestX = dx;
                bestZ = dz;
                jump = by > py;
                runout = runway;
            }
        }
        return best == Double.NEGATIVE_INFINITY ? null : new Approach(bestX, bestZ, jump, runout);
    }

    /** A last sidestep on observed ground, not space for sprinting or eating. */
    static EscapeAssessment escapeStep(double px, int py, double pz, float yaw, List<ThreatInfo> threats,
                                       CellProbe probe, RetreatCourse course) {
        return escapeStep(px, py, pz, yaw, threats, probe, course, false);
    }

    static EscapeAssessment escapeStep(double px, int py, double pz, float yaw, List<ThreatInfo> threats,
                                       CellProbe probe, RetreatCourse course, boolean pinned) {
        var danger = pickPrimaryThreat(threats);
        var source = course.tridentSource();
        if (danger != null && danger.blastRisk()
                || source == null && (danger == null || danger.occluded() || danger.tridentRisk())) return null;
        int x = (int) Math.floor(px), z = (int) Math.floor(pz);
        double best = Double.NEGATIVE_INFINITY, bestX = 0, bestZ = 0;
        for (int i = 0; i < 8; i++) {
            double angle = Math.toRadians(yaw + 45 * i);
            double dx = -Math.sin(angle), dz = Math.cos(angle);
            double along = course.steering() ? dx * course.dirX() + dz * course.dirZ() : 0;
            if (along < -0.5 || course.blocked(dx, dz)) continue;
            int bx = (int) Math.floor(px + dx), bz = (int) Math.floor(pz + dz);
            if (bx == x && bz == z) continue;
            int by = dryStep(probe, x, py, z, bx, bz);
            if (by == Integer.MIN_VALUE || by > py && !safeLaunch(probe, x, py, z, bx, bz,
                    (int) Math.floor(px + 2 * dx), (int) Math.floor(pz + 2 * dz))) continue;
            // A flight establishes a direction, not the identity or range of the
            // thrower. Allow a lateral step around a lip but no step into fire.
            double minGain = Double.POSITIVE_INFINITY;
            if (source != null) {
                double sx = source.x - px, sz = source.z - pz;
                minGain = -(dx * sx + dz * sz) / Math.max(.01, Math.hypot(sx, sz));
                if (minGain < -1e-6) continue;
            }
            for (var t : threats) {
                double gain = Math.hypot(px + dx - t.x(), pz + dz - t.z()) - Math.hypot(px - t.x(), pz - t.z());
                minGain = Math.min(minGain, gain);
                if (gain < 0 && t.dist() <= 5) minGain = Double.NEGATIVE_INFINITY;
            }
            // A guarded diagonal around a corner can briefly lose half a block
            // against a distant archer. Never close on a nearby pursuer.
            if (minGain < (pinned ? -.65 : -.15)) continue;
            double score = minGain + along;
            if (score > best) {
                best = score;
                bestX = dx;
                bestZ = dz;
            }
        }
        return best == Double.NEGATIVE_INFINITY ? null : new EscapeAssessment(bestX, bestZ, best, 1, true);
    }

    /** A single obstruction in an otherwise witnessed exit can be cleared
     * between volleys. Never cut the floor, or a wall toward the shooter. */
    static int exitObstruction(int x, int y, int z, int dx, int dz, ThreatInfo shooter, CellProbe probe) {
        return exitObstruction(x, y, z, dx, dz, shooter.x(), shooter.z(), probe);
    }

    static int exitObstruction(int x, int y, int z, int dx, int dz, double sourceX, double sourceZ, CellProbe probe) {
        int bx = x + dx, bz = z + dz;
        if ((sourceX - x - .5) * dx + (sourceZ - z - .5) * dz > .5) return Integer.MIN_VALUE;
        CellKind feet = probe.probe(bx, y, bz), head = probe.probe(bx, y + 1, bz);
        // A two-block bank can become a step by removing its upper block.
        // Retain the lower tread and require room for both takeoff and landing.
        if (feet == CellKind.SOLID && head == CellKind.SOLID
                && probe.probe(x, y + 2, z) == CellKind.PASSABLE
                && probe.probe(bx, y + 2, bz) == CellKind.PASSABLE
                && safeLaunch(probe, x, y, z, bx, bz, bx + dx, bz + dz)) return y + 1;
        if (probe.probe(bx, y - 1, bz) != CellKind.SOLID
                || dryTread(probe, bx + dx, y, bz + dz) == Integer.MIN_VALUE) return Integer.MIN_VALUE;
        if (feet == CellKind.SOLID && head == CellKind.PASSABLE) return y;
        if (feet == CellKind.PASSABLE && head == CellKind.SOLID) return y + 1;
        return Integer.MIN_VALUE;
    }

    /** A combat hop can carry a player beyond its first landing, especially
     * after knockback. A wall is a backstop, an unknown column is not. */
    static boolean safeLaunch(CellProbe probe, int x, int y, int z, int bx, int bz, int ex, int ez) {
        if (bx == ex && bz == ez) {
            ex += bx - x;
            ez += bz - z;
        }
        return probe.probe(ex, y + 1, ez) == CellKind.SOLID && probe.probe(ex, y, ez) == CellKind.SOLID
            || dryStep(probe, bx, y + 1, bz, ex, ez) != Integer.MIN_VALUE;
    }

    static int dryStep(CellProbe probe, int x, int y, int z, int bx, int bz) {
        int by = dryTread(probe, bx, y, bz);
        if (by == Integer.MIN_VALUE || (by > y && probe.probe(x, y + 2, z) != CellKind.PASSABLE)) {
            return Integer.MIN_VALUE;
        }
        if (bx != x && bz != z) {
            int sideX = dryTread(probe, bx, y, z), sideZ = dryTread(probe, x, y, bz);
            if (sideX == Integer.MIN_VALUE || sideZ == Integer.MIN_VALUE
                    || sideX > Math.max(y, by) || sideZ > Math.max(y, by)) return Integer.MIN_VALUE;
        }
        return by;
    }

    static EscapeAssessment evaluateEscapeBearings(
        double px,
        int py,
        double pz,
        List<ThreatInfo> threats,
        CellProbe probe
    ) {
        return evaluateEscapeBearings(px, py, pz, threats, probe, null);
    }

    /** Evaluate observed treads only; a retained heading is a candidate, never a safety override. */
    static EscapeAssessment evaluateEscapeBearings(
        double px, int py, double pz, List<ThreatInfo> threats, CellProbe probe, RetreatCourse course
    ) {
        return evaluateEscapeBearings(px, py, pz, threats, probe, course, 0);
    }

    static EscapeAssessment evaluateEscapeBearings(
        double px, int py, double pz, List<ThreatInfo> threats, CellProbe probe, RetreatCourse course, float yaw
    ) {
        return evaluateEscapeBearings(px, py, pz, threats, probe, course, yaw, 0, 0);
    }

    static EscapeAssessment evaluateEscapeBearings(
        double px, int py, double pz, List<ThreatInfo> threats, CellProbe probe, RetreatCourse course,
        float yaw, double incomingX, double incomingZ
    ) {
        // A witnessed flight can arrive before the first sight of its source.
        // Carry on downrange rather than picking a fixed compass direction.
        double awayX = threats.isEmpty() ? incomingX : 0;
        double awayZ = threats.isEmpty() ? incomingZ : 0;
        ThreatInfo primary = pickPrimaryThreat(threats);
        boolean blast = primary != null && primary.blastRisk();
        var source = blast || course == null ? null : course.tridentSource();
        boolean guarding = source != null;
        if (guarding) {
            awayX = px - source.x;
            awayZ = pz - source.z;
        } else for (ThreatInfo t : threats) {
            if (blast && t != primary) continue;
            double dx = px - t.x();
            double dz = pz - t.z();
            double d = Math.max(0.5, Math.hypot(dx, dz));
            double w = (t.kind() == ThreatKind.CREEPER ? 2.2 : 1.0) / (d * d);
            awayX += (dx / d) * w;
            awayZ += (dz / d) * w;
        }
        double awayLen = Math.hypot(awayX, awayZ);
        double awayAngle = awayLen > 1e-4 ? Math.atan2(awayZ, awayX) : 0.0;

        boolean steering = course != null && course.steering();
        double bestScore = Double.NEGATIVE_INFINITY;
        double bestDirX = 0, bestDirZ = 0;
        int openBearings = 0;
        int startX = (int) Math.floor(px), startZ = (int) Math.floor(pz);
        // Include exact cardinals for one-wide passages, and the previous bearing so small
        // changes to the threat centroid need not produce a new camera target every tick.
        // With the gaze fixed on a thrower, only eight key combinations are
        // possible. Score those exact steps rather than rounding toward water.
        for (int i = steering && !guarding ? -1 : 0; i < (guarding ? 8 : 20); i++) {
            double ang = guarding ? Math.toRadians(yaw + 90 + 45 * i)
                : i < 16 ? awayAngle + i * Math.PI / 8 : (i - 16) * Math.PI / 2;
            double dx = i < 0 ? course.dirX() : Math.cos(ang);
            double dz = i < 0 ? course.dirZ() : Math.sin(ang);
            if (course != null && course.blocked(dx, dz)) continue;
            double awayDot = awayLen > 1e-4 ? (dx * awayX + dz * awayZ) / awayLen : 1.0;
            if ((blast || guarding) && awayDot < -1e-6) continue;
            double score = awayDot * 6.0;
            if (steering) score += 3 * (dx * course.dirX() + dz * course.dirZ()) + (i < 0 ? 1.5 : 0);

            int x = startX, y = py, z = startZ;
            int clear = 0;
            boolean intercepted = false;
            for (int step = 1; step <= 4; step++) {
                double sx = px + dx * step, sz = pz + dz * step;
                int bx = (int) Math.floor(sx), bz = (int) Math.floor(sz);
                if (bx == x && bz == z) continue;
                int nextY = dryStep(probe, x, y, z, bx, bz);
                if (nextY == Integer.MIN_VALUE) break;
                if (guarding && clear == 0 && nextY > y && !safeLaunch(probe, x, y, z, bx, bz,
                        (int) Math.floor(px + 2 * dx), (int) Math.floor(pz + 2 * dz))) break;
                for (ThreatInfo t : threats) {
                    double td = Math.hypot(sx - t.x(), sz - t.z());
                    double start = Math.hypot(px - t.x(), pz - t.z());
                    if (td < 2.6 && td < start) {
                        intercepted = true;
                        break;
                    }
                    if (td < 4.5 && step >= 2) score -= 10.0 / Math.max(1, td);
                }
                if (intercepted) break;
                if (nextY > y) score -= 1.2;
                // Avoid spending every clear tread dropping into a ravine. An
                // ordinary step down remains usable if it leads to flat ground.
                if (nextY < y) score -= nextY < py - 1 ? 5 : 1;
                x = bx;
                y = nextY;
                z = bz;
                clear++;
            }
            if (intercepted || clear == 0) continue;
            // A one-wide dogleg is usable even when no straight ray sees the entire route.
            if (clear == 1) {
                if (guarding) {
                    if (awayDot <= 0.2) continue;
                    score -= 4;
                } else if (i < 16) continue;
                else if (!hasSideExit(probe, x, y, z, x - startX, z - startZ, threats)) {
                    // A runner at a forest bend can edge one dry step forward to see past
                    // foliage. This is not a viable escape for somebody cornered at onset.
                    boolean separating = blast && awayDot > 0.2
                        && dryStep(probe, startX, py, startZ, x, z) != Integer.MIN_VALUE;
                    if (!separating && (!steering || !course.displaced() || awayDot < -0.2
                            || dx * course.dirX() + dz * course.dirZ() < -0.2)) continue;
                    score -= 4;
                }
            }
            if (blast) {
                score += awayDot * 10;
            } else {
                if (clear >= 2) score += antiPincerBonus(px, pz, dx, dz, clear, threats);
                // A bend behind a witnessed wall is better than a long straight shooting lane.
                for (ThreatInfo t : threats) {
                    if (y >= py - 1 && t.kind().isRanged() && (!t.occluded() || t.tridentRisk()) && t.dist() <= 18
                            && breaksSight(x, y, z, t, probe)) score += 12;
                }
            }
            // Diagonal samples can share a voxel. A fourth distinct cell should not pull
            // an already clear three-cell escape back and forth toward cardinal axes.
            score += Math.min(3, clear) * 3.5;
            if (awayDot < -0.2 && (score < 6.0 || (!steering && awayDot < -0.45))) continue;
            if (steering && awayLen <= 1e-4 && (dx * course.dirX() + dz * course.dirZ() < -0.5
                    || course.backtracks(dx, dz))) continue;
            openBearings++;
            if (score > bestScore) {
                bestScore = score;
                bestDirX = dx;
                bestDirZ = dz;
            }
        }
        return new EscapeAssessment(bestDirX, bestDirZ, openBearings == 0 ? -100 : bestScore,
            openBearings, openBearings == 0);
    }

    static boolean breaksSight(int x, int y, int z, ThreatInfo t, CellProbe probe) {
        double dx = t.x() - x - 0.5, dz = t.z() - z - 0.5;
        double dist = Math.hypot(dx, dz);
        for (double d = 0.75; d < Math.min(4, dist); d += 0.5) {
            double f = d / dist;
            int bx = (int) Math.floor(x + 0.5 + dx * f), bz = (int) Math.floor(z + 0.5 + dz * f);
            int by = (int) Math.floor(y + 1.5 + (t.y() - y) * f);
            if (probe.probe(bx, by, bz) == CellKind.SOLID) return true;
        }
        return false;
    }

    static boolean hasRunout(double px, int py, double pz, EscapeAssessment route, CellProbe probe) {
        int first = dryTread(probe, (int) Math.floor(px + route.dirX()), py, (int) Math.floor(pz + route.dirZ()));
        return first != Integer.MIN_VALUE && dryTread(probe, (int) Math.floor(px + route.dirX() * 2),
            first, (int) Math.floor(pz + route.dirZ() * 2)) != Integer.MIN_VALUE;
    }

    private static int dryTread(CellProbe probe, int x, int y, int z) {
        if (probe.probe(x, y + 1, z) != CellKind.PASSABLE) return Integer.MIN_VALUE;
        CellKind feet = probe.probe(x, y, z);
        if (feet == CellKind.SOLID && probe.probe(x, y + 2, z) == CellKind.PASSABLE) return y + 1;
        if (feet != CellKind.PASSABLE) return Integer.MIN_VALUE;
        CellKind floor = probe.probe(x, y - 1, z);
        if (floor == CellKind.SOLID) return y;
        if (floor == CellKind.PASSABLE && probe.probe(x, y - 2, z) == CellKind.SOLID) return y - 1;
        return Integer.MIN_VALUE;
    }

    private static boolean hasSideExit(CellProbe probe, int x, int y, int z, int dx, int dz, List<ThreatInfo> threats) {
        for (int side = -1; side <= 1; side += 2) {
            int tx = x + dz * side, tz = z - dx * side;
            int ty = dryTread(probe, tx, y, tz);
            if (ty == Integer.MIN_VALUE || dryTread(probe, tx + dz * side, ty, tz - dx * side) == Integer.MIN_VALUE) continue;
            boolean clear = true;
            for (ThreatInfo t : threats) {
                double start = Math.hypot(x - dx + 0.5 - t.x(), z - dz + 0.5 - t.z());
                double end = Math.hypot(tx + dz * side + 0.5 - t.x(), tz - dx * side + 0.5 - t.z());
                if (Math.hypot(tx + 0.5 - t.x(), tz + 0.5 - t.z()) < 2.8
                        || end < 2.8 || end + 0.6 < start) clear = false;
            }
            if (clear) return true;
        }
        return false;
    }

    /**
     * Anti-pincer (cone-consolidation) bonus: when 2+ threats surround or crossfire the player
     * from wide/opposite angles (where linear repulsion vectors cancel out!), strongly reward
     * bearings that step OUT of the pincer so all threats consolidate into a single forward arc
     * blockable by the player's shield!
     */
    static double antiPincerBonus(
        double px,
        double pz,
        double dx,
        double dz,
        int clearSteps,
        List<ThreatInfo> threats
    ) {
        if (threats == null || threats.size() < 2) return 0.0;
        double curSpread = threatAngularSpread(px, pz, threats);
        if (curSpread < Math.toRadians(105.0)) return 0.0;
        double dist = Math.min(3.5, Math.max(2.0, clearSteps));
        double nextSpread = threatAngularSpread(px + dx * dist, pz + dz * dist, threats);
        double improvement = curSpread - nextSpread; // positive = threats narrowed into one side!
        return Math.max(-6.0, Math.min(18.0, improvement * 14.0));
    }

    private static double threatAngularSpread(double x, double z, List<ThreatInfo> threats) {
        double maxAngle = 0.0;
        int n = threats.size();
        for (int i = 0; i < n; i++) {
            ThreatInfo a = threats.get(i);
            if (a.dist() > 16.0) continue;
            double ax = a.x() - x, az = a.z() - z;
            double al = Math.hypot(ax, az);
            if (al < 0.2) continue;
            for (int j = i + 1; j < n; j++) {
                ThreatInfo b = threats.get(j);
                if (b.dist() > 16.0) continue;
                double bx = b.x() - x, bz = b.z() - z;
                double bl = Math.hypot(bx, bz);
                if (bl < 0.2) continue;
                double cos = Math.max(-1.0, Math.min(1.0, (ax * bx + az * bz) / (al * bl)));
                double ang = Math.acos(cos);
                if (ang > maxAngle) maxAngle = ang;
            }
        }
        return maxAngle;
    }

    /**
     * Evaluate 20 compass bearings for active combat kiting: smoothly moves toward open,
     * obstacle-free terrain with the fewest nearby hostiles while keeping enemies in front
     * for shield blocking and counter-attacks (avoids backing into cliffs, water, walls, or flanking mobs).
     */
    static EscapeAssessment computeCombatKiteBearing(
        double px,
        int py,
        double pz,
        ThreatInfo primary,
        List<ThreatInfo> threats,
        CellProbe probe
    ) {
        if (threats == null || threats.isEmpty()) {
            return new EscapeAssessment(0.0, 1.0, 10.0, 8, false);
        }
        double awayX = 0.0;
        double awayZ = 0.0;
        for (ThreatInfo t : threats) {
            if (t.dist() > 14.0) continue;
            double dx = px - t.x();
            double dz = pz - t.z();
            double d = Math.max(0.5, Math.hypot(dx, dz));
            double kindW = switch (t.kind()) {
                case CREEPER -> 2.4;
                case BABY_ZOMBIE -> 1.7;
                case SPIDER -> 1.3;
                case SKELETON, BLAZE, TRIDENT_DROWNED, RANGED_OTHER -> 0.85;
                default -> 1.25;
            };
            double w = kindW / (d * d);
            awayX += (dx / d) * w;
            awayZ += (dz / d) * w;
        }
        double awayLen = Math.hypot(awayX, awayZ);
        double awayAngle = awayLen > 1e-4 ? Math.atan2(awayZ, awayX) : 0.0;

        double bestScore = Double.NEGATIVE_INFINITY;
        double bestDirX = Math.cos(awayAngle);
        double bestDirZ = Math.sin(awayAngle);
        int openBearings = 0;

        for (int i = 0; i < 20; i++) {
            double ang = i < 16
                ? awayAngle + (i * Math.PI * 2.0 / 16.0)
                : ((i - 16) * Math.PI * 0.5);
            double dx = Math.cos(ang);
            double dz = Math.sin(ang);
            double awayDot = awayLen > 1e-4 ? (dx * awayX + dz * awayZ) / awayLen : 1.0;

            // Favor retreating/kiting away from the pack, with a small bonus for slight diagonal strafing
            // so we naturally arc around obstacles and skeleton arrows instead of backing straight into a wall!
            double score = awayDot * 7.5 + (awayDot > 0.25 && awayDot < 0.88 ? 1.4 : 0.0);

            int clearSteps = 0;
            int curY = py;
            boolean hazard = false;

            for (int step = 1; step <= 4; step++) {
                double sx = px + dx * step;
                double sz = pz + dz * step;
                int bx = (int) Math.floor(sx);
                int bz = (int) Math.floor(sz);

                CellKind feet = probe.probe(bx, curY, bz);
                CellKind head = probe.probe(bx, curY + 1, bz);
                CellKind below = probe.probe(bx, curY - 1, bz);
                CellKind below2 = probe.probe(bx, curY - 2, bz);

                if (feet == CellKind.HAZARD || head == CellKind.HAZARD || below == CellKind.HAZARD) {
                    score -= 120.0;
                    hazard = true;
                    break;
                }
                if (feet == CellKind.WATER || below == CellKind.WATER) {
                    score -= 32.0;
                    break;
                }
                if (feet == CellKind.SOLID) {
                    CellKind upHead = probe.probe(bx, curY + 2, bz);
                    if (head == CellKind.PASSABLE && upHead == CellKind.PASSABLE) {
                        score -= 0.8;
                        curY += 1;
                        clearSteps++;
                    } else {
                        score -= 20.0;
                        break;
                    }
                } else if (head == CellKind.SOLID) {
                    score -= 20.0;
                    break;
                } else if (below == CellKind.PASSABLE && below2 == CellKind.PASSABLE) {
                    score -= 70.0;
                    hazard = true;
                    break;
                } else if (below == CellKind.PASSABLE && below2 == CellKind.SOLID) {
                    curY -= 1;
                    clearSteps++;
                } else if (below == CellKind.SOLID) {
                    clearSteps++;
                } else {
                    score -= 8.0;
                    break;
                }

                // Heavy repulsion from stepping near ANY mob along this kite bearing (keeps crowd in front of us!)
                for (ThreatInfo t : threats) {
                    double td = Math.hypot(sx - t.x(), sz - t.z());
                    if (td < 2.8) {
                        score -= 42.0 / Math.max(0.6, td);
                    } else if (td < 5.0) {
                        score -= 12.0 / td;
                    }
                }
            }

            score += clearSteps * 4.0;
            if (!hazard && clearSteps >= 2) {
                score += antiPincerBonus(px, pz, dx, dz, clearSteps, threats);
            }
            if (!hazard && clearSteps >= 3 && awayDot > -0.20 && score > 4.0) {
                openBearings++;
            }
            if (score > bestScore) {
                bestScore = score;
                bestDirX = dx;
                bestDirZ = dz;
            }
        }

        boolean trapped = openBearings == 0 || bestScore < 2.0;
        return new EscapeAssessment(bestDirX, bestDirZ, bestScore, openBearings, trapped);
    }

    /**
     * Decide whether to seal around a tight corner (<= 4 blocks needed: fastest ~1s!)
     * vs burrowing 2-3 blocks down + 1 overhead cap (~1.5s, uses 1 block, and enables underground escape tunneling!).
     */
    static ShelterMode chooseShelterMode(
        int px,
        int py,
        int pz,
        int scaffoldBlocks,
        boolean hasDigTool,
        boolean floorDiggable,
        CellProbe probe
    ) {
        // A box cannot repair the ground beneath the player. A partial
        // obstacle in a wall or roof is not an empty placement slot either.
        if (scaffoldBlocks <= 0 || probe.probe(px, py - 1, pz) != CellKind.SOLID) return ShelterMode.NONE;

        int openWallSlots = 0;
        boolean hasRoofSupport = false;
        int[][] cardinals = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int[] c : cardinals) {
            for (int dy = 0; dy <= 1; dy++) {
                CellKind cell = probe.probe(px + c[0], py + dy, pz + c[1]);
                if (cell == CellKind.PASSABLE) openWallSlots++;
                else if (cell != CellKind.SOLID) return floorDiggable ? ShelterMode.BURROW_DOWN : ShelterMode.NONE;
            }
            if (probe.probe(px + c[0], py + 2, pz + c[1]) == CellKind.SOLID) hasRoofSupport = true;
        }
        CellKind roof = probe.probe(px, py + 2, pz);
        if (roof != CellKind.SOLID && roof != CellKind.PASSABLE)
            return floorDiggable ? ShelterMode.BURROW_DOWN : ShelterMode.NONE;
        int roofBlocks = roof == CellKind.SOLID ? 0 : (hasRoofSupport ? 1 : 2);
        int blocksNeededForBox = openWallSlots + roofBlocks;

        // Only seal a surface box first when natural walls already cover most sides (<= 4 blocks needed)!
        // Placing 8-10 blocks in open terrain (or on a tree canopy!) takes far too long under attack —
        // a fast burrow + cap is much faster and lets us tunnel out away from mobs!
        if (scaffoldBlocks >= blocksNeededForBox && blocksNeededForBox <= 4) {
            return ShelterMode.BOX_OR_CORNER;
        }
        if (floorDiggable && (hasDigTool || scaffoldBlocks < blocksNeededForBox)) {
            return ShelterMode.BURROW_DOWN;
        }
        if (scaffoldBlocks >= blocksNeededForBox && blocksNeededForBox <= 6) {
            return ShelterMode.BOX_OR_CORNER;
        }
        return floorDiggable ? ShelterMode.BURROW_DOWN : ShelterMode.NONE;
    }
}
