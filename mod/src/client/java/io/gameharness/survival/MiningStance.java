package io.gameharness.survival;

import java.util.function.Predicate;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

/**
 * Contextual, bounded human-like stance micro-movement and subtle on-face aim life
 * during safe block breaks: mixes natural step-ins, brief comfortable repositions,
 * and genuinely still breaks (~25%) while preserving strict footing and reach invariants.
 */
final class MiningStance {
    enum Style { STILL, STEP_IN, NUDGE }

    record Move(double dx, double dz) {}

    private final long seed;
    private BlockPos activeBlock;
    private int startedTick = -100;
    private int lastTick = -100;
    private long breakSeq;
    private Style style = Style.STILL;
    private int moveStartTick;
    private int moveEndTick;
    private double stopDist;
    private double nudgeDx;
    private double nudgeDz;
    private int nextDriftTick;
    private double curU = 0.5;
    private double curV = 0.5;

    MiningStance(long seed) {
        this.seed = seed;
    }

    void reset() {
        activeBlock = null;
        startedTick = lastTick = -100;
        style = Style.STILL;
    }

    Style style() { return style; }

    void observeBreak(BlockPos pos, int tick, Vec3d playerPos, Vec3d targetCenter, boolean routeCut) {
        if (pos == null) {
            reset();
            return;
        }
        if (activeBlock == null || !activeBlock.equals(pos) || tick - lastTick > 2) {
            beginBreak(pos, tick, playerPos, targetCenter, routeCut);
        }
        lastTick = tick;
    }

    private void beginBreak(BlockPos pos, int tick, Vec3d playerPos, Vec3d targetCenter, boolean routeCut) {
        activeBlock = pos.toImmutable();
        startedTick = tick;
        breakSeq++;
        long h = mix(seed ^ pos.asLong() ^ (breakSeq * 0x9e3779b97f4a7c15L) ^ (tick * 0xbf58476d1ce4e5b9L));
        double uStyle = unit(h, 0);
        double uDelay = unit(h, 12);
        double uDur = unit(h, 24);
        double uDir = unit(h, 36);
        double uDist = unit(h, 48);

        double dx = targetCenter.x - playerPos.x;
        double dz = targetCenter.z - playerPos.z;
        double horiz = Math.hypot(dx, dz);

        if (routeCut) {
            if (uStyle < 0.22) {
                style = Style.STILL;
            } else if (uStyle < 0.80) {
                style = Style.STEP_IN;
                moveStartTick = tick + (int) Math.floor(uDelay * 4);
                moveEndTick = moveStartTick + 5 + (int) Math.floor(uDur * 8);
                stopDist = 1.25 + 0.30 * uDist;
            } else {
                style = Style.NUDGE;
                moveStartTick = tick + 3 + (int) Math.floor(uDelay * 7);
                moveEndTick = moveStartTick + 2 + (int) Math.floor(uDur * 3);
                chooseNudgeVector(dx, dz, horiz, uDir);
            }
        } else if (horiz > 1.80) {
            if (uStyle < 0.18) {
                style = Style.STILL;
            } else if (uStyle < 0.84) {
                style = Style.STEP_IN;
                moveStartTick = tick + (int) Math.floor(uDelay * 6);
                moveEndTick = moveStartTick + 5 + (int) Math.floor(uDur * 7);
                stopDist = 1.25 + 0.35 * uDist;
            } else {
                style = Style.NUDGE;
                moveStartTick = tick + 5 + (int) Math.floor(uDelay * 10);
                moveEndTick = moveStartTick + 2 + (int) Math.floor(uDur * 3);
                chooseNudgeVector(dx, dz, horiz, uDir);
            }
        } else {
            if (uStyle < 0.28) {
                style = Style.STILL;
            } else if (uStyle < 0.50 && horiz > 1.25) {
                style = Style.STEP_IN;
                moveStartTick = tick + 2 + (int) Math.floor(uDelay * 8);
                moveEndTick = moveStartTick + 3 + (int) Math.floor(uDur * 5);
                stopDist = 1.12 + 0.22 * uDist;
            } else {
                style = Style.NUDGE;
                moveStartTick = tick + 6 + (int) Math.floor(uDelay * 12);
                moveEndTick = moveStartTick + 2 + (int) Math.floor(uDur * 3);
                chooseNudgeVector(dx, dz, horiz, uDir);
            }
        }

        curU = 0.30 + 0.40 * unit(h, 8);
        curV = 0.30 + 0.40 * unit(h, 20);
        nextDriftTick = tick + 14 + (int) Math.floor(unit(h, 42) * 14);
    }

    private void chooseNudgeVector(double toX, double toZ, double horiz, double uDir) {
        double fx = horiz > 1e-4 ? toX / horiz : 1.0;
        double fz = horiz > 1e-4 ? toZ / horiz : 0.0;
        // Perpendicular tangent (left or right) with optional slight forward/back bias.
        double side = uDir < 0.5 ? 1.0 : -1.0;
        double sx = -fz * side;
        double sz = fx * side;
        double forwardBias = horiz > 1.55 ? 0.30 : (horiz < 1.15 ? -0.35 : 0.0);
        double vx = sx + fx * forwardBias;
        double vz = sz + fz * forwardBias;
        double len = Math.hypot(vx, vz);
        nudgeDx = len > 1e-4 ? vx / len : sx;
        nudgeDz = len > 1e-4 ? vz / len : sz;
    }

    /**
     * Decide whether to take a small, safe step during the current tick of a block break.
     * Caller provides `safeStep` checking flat dry solid ground, no hazards/drops, and preserved LOS/reach.
     */
    Move decideMove(int tick, BlockPos target, Vec3d playerPos, Vec3d targetCenter,
                    boolean allowMotion, Predicate<Move> safeStep) {
        if (!allowMotion || activeBlock == null || !activeBlock.equals(target) || style == Style.STILL) {
            return null;
        }
        if (tick < moveStartTick || tick > moveEndTick) return null;
        double toX = targetCenter.x - playerPos.x;
        double toZ = targetCenter.z - playerPos.z;
        double horiz = Math.hypot(toX, toZ);
        Move candidate;
        if (style == Style.STEP_IN) {
            // Never walk forward toward a block below foot level while mining it out.
            if (target.getY() < MathHelper.floor(playerPos.y) || horiz <= stopDist || horiz < 0.95) {
                return null;
            }
            candidate = new Move(toX / horiz, toZ / horiz);
        } else {
            // Never step out from under an overhead block (e.g. upper tree log under canopy leaves).
            if (target.getY() >= MathHelper.floor(playerPos.y) + 2 && horiz < 1.15) {
                return null;
            }
            candidate = new Move(nudgeDx, nudgeDz);
        }
        if (safeStep.test(candidate)) return candidate;
        // If a chosen nudge hits an edge or wall, try the opposite lateral side once cleanly.
        if (style == Style.NUDGE) {
            Move opposite = new Move(-candidate.dx, -candidate.dz);
            if (safeStep.test(opposite)) {
                nudgeDx = opposite.dx;
                nudgeDz = opposite.dz;
                return opposite;
            }
        }
        // Abort remaining movement window on this break rather than pushing into an unsafe edge.
        moveEndTick = tick - 1;
        return null;
    }

    /**
     * On sustained breaks (e.g. logs, crafting table, stone), occasionally produce a gentle
     * secondary UV target on the SAME block face so the crosshair never freezes at 0.000 deg
     * for 3-4 seconds straight.
     */
    double[] nextFaceDrift(int tick, BlockPos target, Direction face) {
        if (face == null || activeBlock == null || !activeBlock.equals(target) || tick < nextDriftTick) {
            return null;
        }
        long h = mix(seed ^ target.asLong() ^ (tick * 0x9e3779b97f4a7c15L) ^ (breakSeq * 0x94d049bb133111ebL));
        double angle = unit(h, 0) * Math.PI * 2.0;
        double radius = 0.04 + 0.05 * unit(h, 16);
        double nu = MathHelper.clamp(curU + Math.cos(angle) * radius, 0.30, 0.70);
        double nv = MathHelper.clamp(curV + Math.sin(angle) * radius, 0.30, 0.70);
        if (Math.hypot(nu - curU, nv - curV) < 0.03) {
            nu = curU > 0.5 ? 0.44 : 0.56;
            nv = curV > 0.5 ? 0.44 : 0.56;
        }
        curU = nu;
        curV = nv;
        nextDriftTick = tick + 22 + (int) Math.floor(unit(h, 32) * 18);
        return new double[]{nu, nv};
    }

    private static double unit(long bits, int shift) {
        return (((bits >>> shift) & 0x3FFL) + 0.5) / 1024.0;
    }

    private static long mix(long z) {
        z = (z ^ (z >>> 30)) * 0xbf58476d1ce4e5b9L;
        z = (z ^ (z >>> 27)) * 0x94d049bb133111ebL;
        return z ^ (z >>> 31);
    }
}
