package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.*;

import java.util.List;
import java.util.function.Predicate;
import net.minecraft.client.MinecraftClient;
import net.minecraft.item.Item;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** Repeated fire from a distant group can look like alternating solo
 * charges. Use the whole visible group, even between firing poses. */
final class BlazeDefense {
    record Panel(BlockPos base, BlockPos next, int height) {}
    private Vec3d anchor;
    private int since, lastGroup, lastShot = -100, lastPressure = -100;
    private BlockPos column, pending;
    private Item material;
    void recordPayment(SafetyProgress safety, int tick) {
        if (pending != null && issued == tick) safety.placed(tick, pending, material, before);
    }
    private int begun, issued, spent, before, quiet;

    void reset() {
        anchor = null;
        column = pending = null;
        lastPressure = lastShot = -100;
        material = null;
        spent = quiet = 0;
    }

    boolean observe(int tick, Vec3d pos, List<ThreatInfo> threats, boolean flight) {
        if (flight) lastShot = tick;
        int count = 0;
        boolean charging = false;
        for (var t : threats) {
            if (t.blastRisk() || t.tridentRisk() || t.dist() <= 7) return false;
            if (!t.firingLine()) continue;
            if (t.kind() != ThreatKind.BLAZE) return false;
            if (t.occluded()) continue;
            charging |= t.rangedDrawing();
            count++;
        }
        if (count < 2 && (!building(tick) || count == 0)) return false;
        if (anchor == null || tick - lastGroup > 24 || pos.subtract(anchor).horizontalLength() >= 4) {
            if (anchor == null || tick - lastGroup > 100 || pos.distanceTo(anchor) >= 4) spent = 0;
            else if (pending != null) spent = 3;
            anchor = pos;
            since = tick;
            column = pending = null;
        }
        lastGroup = tick;
        if (charging || flight) lastPressure = tick;
        return (tick - lastPressure <= 40 || building(tick)) && tick - lastShot <= 100 && tick - since >= 32;
    }

    /** A placement releases the shield briefly. Require a clear interval
     * since the last approaching projectile, and enough distance to rearm
     * before a fresh projectile can arrive. */
    boolean canPlace(int tick, List<ThreatInfo> threats) {
        if (tick - lastShot <= 15 || tick < quiet || pending != null) return false;
        for (var t : threats) {
            if (t.firingLine() && (t.kind() != ThreatKind.BLAZE || t.dist() < 12 && t.rangedDrawing())) return false;
        }
        return true;
    }

    boolean building(int tick) {
        return column != null && spent < 3 && tick - begun < 65;
    }

    enum Work { NONE, AIM, GUARD, PLACED }

    Work build(MinecraftClient client, Perception sight, Motor motor, int tick, List<ThreatInfo> threats,
               Predicate<BlockPos> exit) {
        var player = client.player;
        if (player == null || client.world == null || client.interactionManager == null
                || client.currentScreen != null || !player.isOnGround() || player.isTouchingWater()
                || player.isOnFire() || player.isInLava() || player.hasVehicle()
                || player.isUsingItem() && !player.getActiveItem().isOf(Items.SHIELD)) return Work.NONE;
        Predicate<BlockPos> solid = at -> SurvivalReflexes.isSolidWall(sight.getObserved(at));
        if (pending != null && settling(tick, GuiHands.countItem(player, material), solid)) return Work.GUARD;
        var pos = player.getPos();
        var terrain = sight.combatFlowProbe();
        var feet = RangedCover.groundedFeet(pos, terrain);
        if (!exit.test(feet) || !RangedCover.clearBody(terrain, pos, feet.getY())) return Work.NONE;
        int slot = motor.findHotbarNonFlammableScaffold();
        if (slot < 0 || !RangedCover.material(player.getInventory().getStack(slot))) return Work.NONE;
        var stack = player.getInventory().getStack(slot);
        var panel = plan(tick, pos, feet, threats, stack.getCount(), solid, at -> {
            var state = sight.getObserved(at);
            return state != null && state.isReplaceable() && Pathfinder.dry(state)
                && !player.getBoundingBox().intersects(new Box(at))
                && (at.getY() != feet.getY() || motor.findPlacementHit(at) != null);
        }, exit);
        if (panel == null) return Work.NONE;
        var hit = motor.findPlacementHit(panel.next());
        if (hit == null || Pathfinder.protectedBlock(sight.getObserved(hit.support()))) return Work.NONE;
        if (sight.hasIncomingArrow()) return Work.GUARD;
        if (!canPlace(tick, threats) || Motor.readyPlacement(client.crosshairTarget,
                hit.support(), hit.face(), 0, false) == null) {
            if (!player.isBlocking()) return Work.GUARD;
            // Pitch down only within the shield's forward arc.
            var aim = hit.point().subtract(pos);
            for (var t : threats) {
                if (!t.occluded() && t.firingLine() && (t.x() - pos.x) * aim.x + (t.z() - pos.z) * aim.z
                        <= .3 * Math.hypot(t.x() - pos.x, t.z() - pos.z) * aim.horizontalLength()) return Work.NONE;
            }
            motor.requestHoldUse();
            motor.lookAtPoint(hit.point(), Motor.LookMode.FINE);
            return Work.AIM;
        }
        material = stack.getItem();
        int carried = GuiHands.countItem(player, material);
        if (player.isUsingItem()) RangedSkill.interruptUse(player, client.interactionManager);
        if (!motor.placeBlockAgainst(hit.support(), hit.face(), hit.point(), slot)) return Work.GUARD;
        paid(panel, tick, carried);
        sight.recordObserved(panel.next(), client.world.getBlockState(panel.next()), false);
        return Work.PLACED;
    }

    void paid(Panel panel, int tick, int carried) {
        issued = tick;
        before = carried;
        spent++;
        pending = panel.next();
        quiet = tick + 4;
    }

    boolean settling(int tick, int carried, Predicate<BlockPos> solid) {
        if (pending == null) return false;
        if (solid.test(pending) && carried < before) {
            pending = null;
            return false;
        }
        if (tick - issued < 10) return true;
        // Never repay a missing confirmation.
        spent = 3;
        pending = null;
        return false;
    }

    /** Price the full screen before the first click, then keep the same
     * column. A clear side or rear exit is part of the placement test. */
    Panel plan(int tick, Vec3d pos, BlockPos feet, List<ThreatInfo> group, int carried,
               Predicate<BlockPos> solid, Predicate<BlockPos> space, Predicate<BlockPos> exit) {
        if (spent >= 3 || carried < 1 || pending != null || column != null && tick - begun >= 65) return null;
        Panel best = null;
        double score = Double.NEGATIVE_INFINITY;
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
            if (x == 0 && z == 0) continue;
            var base = feet.add(x, 0, z);
            if (column != null && !base.equals(column)) continue;
            boolean escape = false;
            for (var side : Direction.Type.HORIZONTAL) {
                if (x * side.getOffsetX() + z * side.getOffsetZ() <= 0 && exit.test(feet.offset(side))) {
                    escape = true;
                    break;
                }
            }
            if (!escape) continue;
            for (int height = 2; height <= 3; height++) {
                int lanes = 0, total = 0;
                boolean valid = true;
                for (var t : group) {
                    if (t.occluded() || !t.firingLine()) continue;
                    if (t.kind() != ThreatKind.BLAZE) return null;
                    total++;
                    if (ShieldRetreat.screened(pos, t, solid)) continue;
                    if (!RangedCover.screens(pos, t, base, height, Math.min(carried, 3 - spent), solid, space)) {
                        valid = false;
                        break;
                    }
                    lanes++;
                }
                if (!valid || lanes == 0 || total < 2 && spent == 0) continue;
                var next = base;
                while (next.getY() < base.getY() + height && solid.test(next)) next = next.up();
                if (next.getY() >= base.getY() + height) continue;
                double quality = lanes * 4 - height - Vec3d.ofCenter(base).squaredDistanceTo(pos);
                if (quality > score) {
                    score = quality;
                    best = new Panel(base, next, height);
                }
                break;
            }
        }
        if (best != null && column == null) {
            column = best.base();
            begun = tick;
        }
        return best;
    }
}
