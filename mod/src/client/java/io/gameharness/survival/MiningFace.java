package io.gameharness.survival;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import net.minecraft.block.BlockState;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** A short-lived work face, separate from both navigation and the strategist's task queue. */
final class MiningFace {
    static final int PICKUP_GRACE = 14;
    private static final Direction[] SIDES = Direction.values();

    enum Kind {
        STONE, DEEPSLATE, OTHER, HARD, IRON, COAL, DIAMOND, GOLD;

        boolean stone() { return this == STONE || this == DEEPSLATE; }
        boolean ore() { return !stone() && this != OTHER && this != HARD; }

        int requiredTier() {
            return switch (this) {
                case COAL -> 1;
                case IRON -> 2;
                case DIAMOND, GOLD -> 3;
                default -> 0;
            };
        }
    }

    static boolean needsCoal(int coal, int pending, int requested, int charcoal, int torches) {
        if (requested > 0) return coal + pending < requested;
        return coal + pending + charcoal < 6 && torches < 8;
    }

    /** A task may scout for an unspecified resource, but a deposit isn't a request to dig elsewhere. */
    static final class Pursuit {
        private static final Pathfinder.Options SIDESTEP = new Pathfinder.Options(false, true, false,
            false, false, true, 0, 0, 0, 0, false, Pathfinder.Construction.PASSAGE);
        private BlockPos destination;
        private BlockPos deposit;
        private BlockPos alternate;
        private BlockPos lastView;
        private boolean seekingView;
        private double closest;
        private int stalled;
        private int cuts, attempts, scanUntil, lastAdvance;
        private int looking;
        private int nextSurvey;
        private final List<BlockPos> blocked = new ArrayList<>(2);
        private final List<BlockPos> declined = new ArrayList<>();
        private final List<BlockPos> deferredChores = new ArrayList<>();

        void deferChore(BlockPos pos) { deferredChores.add(pos.toImmutable()); }
        boolean deferredChore(BlockPos pos) { return deferredChores.contains(pos); }

        // A missing approach is not a permanent ban. A new task may bring blocks
        // or approach from another ledge. Keep the failed face out of this attempt.
        void decline(BlockPos pos) { declined.add(pos.toImmutable()); }
        boolean declined(BlockPos pos) { return declined.contains(pos); }
        List<BlockPos> declinedFaces() { return List.copyOf(declined); }

        boolean canSearchElsewhere(BlockPos requested) {
            return requested == null && destination == null;
        }

        BlockPos site(BlockPos requested) { return alternate == null ? requested : alternate; }

        // A mine_ore coordinate prioritizes one exposed deposit. Near the
        // range boundary even one step up can end the approach. At dispatch
        // consider a closer exposure of the same material along that route.
        BlockPos chooseSite(BlockPos requested, BlockPos feet, Iterable<BlockPos> observed,
                            Predicate<BlockPos> eligible) {
            if (requested == null || destination != null || alternate != null) return site(requested);
            double radius = Perception.MAX_ORE_TARGET_DIST;
            double distance = feet.getSquaredDistance(requested);
            if (distance < (radius - 1) * (radius - 1) || distance > radius * radius
                    || !eligible.test(requested)) return requested;
            double best = (radius - 3) * (radius - 3);
            for (BlockPos candidate : observed) {
                double closer = feet.getSquaredDistance(candidate);
                // Keep the new exposure in the same part of the cave. A
                // closer ore behind us is a different expedition.
                if (closer >= best || candidate.getSquaredDistance(requested) > distance / 4
                        || !eligible.test(candidate)) continue;
                best = closer;
                alternate = candidate.toImmutable();
            }
            return site(requested);
        }

        void focus(BlockPos goal, BlockPos feet) {
            if (goal.equals(destination)) return;
            destination = goal.toImmutable();
            lastView = null;
            seekingView = false;
            // A neighboring block changes the possible stances, not how much closer
            // we got to this deposit. Keep one distance record and stall budget.
            if (deposit == null || deposit.getSquaredDistance(goal) > 3) {
                deposit = destination;
                closest = feet == null ? Double.POSITIVE_INFINITY : deposit.getSquaredDistance(feet);
                stalled = 0;
                cuts = -1;
            }
            looking = attempts = scanUntil = nextSurvey = 0;
            blocked.clear();
        }

        void cutOre(BlockPos broken) {
            if (destination == null || destination.getSquaredDistance(broken) > 3) return;
            // A cut earns a fresh approach, not permission to prospect elsewhere.
            closest = Double.POSITIVE_INFINITY;
            stalled = attempts = scanUntil = 0;
            cuts = -1;
            blocked.clear();
            declined.clear();
        }

        boolean advance(BlockPos goal, BlockPos groundedFeet, int routeCuts, int tick) {
            focus(goal, groundedFeet);
            double distance = groundedFeet == null ? closest : deposit.getSquaredDistance(groundedFeet);
            if (distance < closest || cuts >= 0 && routeCuts > cuts) {
                closest = Math.min(distance, closest);
                attempts = stalled = 0;
            }
            cuts = routeCuts;
            lastAdvance = tick;
            return ++stalled <= 220;
        }

        boolean committed(int tick) {
            return destination != null && stalled > 0 && stalled <= 220 && tick - lastAdvance <= 4;
        }

        boolean committed(int tick, boolean replacing) {
            return !replacing && committed(tick);
        }

        // A failed edge is not a failed deposit. Inspect the next ledge from alternating bearings.
        boolean retry(int tick) {
            if (++attempts > 3) return false;
            scanUntil = tick + 12;
            return true;
        }

        boolean scanning(int tick) { return tick < scanUntil; }
        int scanOffset() { return attempts == 2 ? 45 : attempts == 3 ? -45 : 0; }
        boolean retrying() { return attempts > 0; }

        record Approach(Pathfinder.Goal goal, Pathfinder.Options options, boolean intermediate) {}

        Approach approach(BlockPos from, BlockPos target, Perception sight, Predicate<BlockPos> safe,
                          int blocks, boolean landmark, boolean recentWater) {
            // Reacquiring an aged-out sighting changes the goal from inspection
            // to collection. Give the now-witnessed face its own access search.
            if (seekingView && !landmark) {
                attempts = 0;
                lastView = null;
            }
            seekingView = landmark;
            int dx = from.getX() - target.getX(), dz = from.getZ() - target.getZ();
            int horizontal = dx * dx + dz * dz;
            int rise = target.getY() - from.getY();
            // A tall wall can be right beside us. Distance in 3D used to keep a full
            // pillar or stair route disabled until we were already most of the way up.
            boolean local = horizontal <= 64 && Math.abs(rise) <= 16;
            // A partial route or a remembered coordinate cannot fund a
            // crossing. Remote construction is priced against the stance.
            if (!local || landmark) blocks = 0;
            // After a failed walk, a single downward tread toward an oblique
            // face is useful even if it cannot close the normal three-block
            // detour budget. Keep later retries for a bank or a new sight line.
            boolean lowerRepair = attempts == 1 && horizontal <= 4 * rise * rise;
            if (!landmark && rise <= -4 && (horizontal <= rise * rise || lowerRepair)
                    && sight.getObserved(target) != null && !sight.isDiagnosticRevealOres()) {
                return new Approach(lowerTread(from, target, sight, safe),
                    Pathfinder.Options.mining(0, false, true), true);
            }
            if (attempts == 3) {
                // Change the sight line once, on existing level ground. Then retry the
                // actual face from that side; never keep circling to collect viewpoints.
                if (lastView == null) lastView = from.toImmutable();
                if (lastView.equals(from)) return new Approach(sideView(from, target, safe), SIDESTEP, true);
            } else if (attempts >= 2 || !local && (retrying() || recentWater)) {
                boolean climb = !landmark && local && horizontal <= 2 && horizontal > 0
                    && rise > 2 && blocks >= rise - 1 && sight.getObserved(target) != null;
                // Only a witnessed seam within the available stock can justify an
                // intermediate pillar. Otherwise the new vantage must end on land.
                return new Approach(nearerBank(from, target, safe),
                    climb ? Pathfinder.Options.access(blocks) : Pathfinder.Options.passage(0), true);
            }
            Pathfinder.Goal goal = oreGoal(target, sight, safe, landmark);
            return new Approach(goal, local && attempts != 1 && !landmark
                ? Pathfinder.Options.access(blocks) : Pathfinder.Options.travel(blocks, false), false);
        }

        private Pathfinder.Goal sideView(BlockPos from, BlockPos target, Predicate<BlockPos> safe) {
            int dx = target.getX() - from.getX(), dz = target.getZ() - from.getZ();
            return new DepositGoal(target) {
                @Override public boolean isSatisfied(int x, int y, int z) {
                    int sx = x - from.getX(), sz = z - from.getZ();
                    if (y != from.getY() || Math.abs(sx) + Math.abs(sz) != 1) return false;
                    if (sx * dx + sz * dz < 0 || (dx != 0 || dz != 0) && sx * dz == sz * dx) return false;
                    BlockPos step = new BlockPos(x, y, z);
                    return !blocked.contains(step) && safe.test(step);
                }

                @Override public double heuristic(int x, int y, int z) {
                    return Pathfinder.ticksEstimate(x, y, z, from.getX(), from.getY(), from.getZ());
                }
            };
        }

        private boolean advances(BlockPos target, int x, int y, int z) {
            if (!target.equals(destination)) return true;
            int dx = x - deposit.getX(), dy = y - deposit.getY(), dz = z - deposit.getZ();
            return dx * dx + dy * dy + dz * dz < closest;
        }

        // Checking only the endpoint allows a partial route to climb outside
        // local pursuit before turning down toward the ore.
        private abstract static class DepositGoal implements Pathfinder.Goal {
            private final BlockPos target;
            DepositGoal(BlockPos target) { this.target = target; }
            @Override public boolean allowsStep(Pathfinder.Step step) {
                return Perception.isOreWithinRange(step.to(), target, Perception.MAX_ORE_TARGET_DIST);
            }
        }

        // Seek a nearby lower ledge. An individual stair can use the normal
        // rock hypothesis; its landing and each cut still need live validation.
        private Pathfinder.Goal lowerTread(BlockPos from, BlockPos target, Perception sight,
                                           Predicate<BlockPos> safe) {
            double horizontal = Math.hypot(target.getX() - from.getX(), target.getZ() - from.getZ());
            return new DepositGoal(target) {
                @Override public boolean allowsStep(Pathfinder.Step step) {
                    BlockPos to = step.to();
                    if (!super.allowsStep(step) || to.getSquaredDistance(from) > 25
                            || !safe.test(to) || Pathfinder.isAdjacentToOpenLavaDrop(sight, to.getX(), to.getY(), to.getZ())) return false;
                    return switch (step.kind()) {
                        case WALK, DIAGONAL -> true;
                        case DROP -> Pathfinder.dry(sight.getObserved(to));
                        // Allow room to turn a stair over the deposit without
                        // extending it sideways just to gain depth.
                        case STAIR_DOWN -> to.getSquaredDistance(target) < from.getSquaredDistance(target)
                            && Math.hypot(to.getX() - target.getX(), to.getZ() - target.getZ()) <= Math.max(3, horizontal);
                        default -> false;
                    };
                }

                @Override public boolean isSatisfied(int x, int y, int z) {
                    return y < from.getY() && advances(target, x, y, z)
                        && target.getSquaredDistance(x, y, z) < from.getSquaredDistance(target);
                }

                @Override public boolean acceptsPartial(int x, int y, int z) { return false; }

                @Override public double heuristic(int x, int y, int z) {
                    return 4.5 * Math.hypot(x - target.getX(), z - target.getZ());
                }
            };
        }

        Pathfinder.Goal nearerBank(BlockPos from, BlockPos target, Predicate<BlockPos> safe) {
            // A short supported notch can expose the next tread even when a three-block
            // crossing is not yet visible. Never route back to a previously tried lip.
            double radius = Math.max(0, Math.sqrt(from.getSquaredDistance(target)) - (attempts >= 2 ? 0 : 3));
            return new DepositGoal(target) {
                @Override public boolean isSatisfied(int x, int y, int z) {
                    int dx = x - target.getX(), dy = y - target.getY(), dz = z - target.getZ();
                    return dx * dx + dy * dy + dz * dz <= radius * radius && advances(target, x, y, z)
                        && safe.test(new BlockPos(x, y, z));
                }

                @Override public double heuristic(int x, int y, int z) {
                    return Pathfinder.ticksEstimate(x, y, z, target.getX(), target.getY(), target.getZ());
                }
            };
        }

        Pathfinder.Goal oreStance(BlockPos ore, Perception sight, Predicate<BlockPos> safe) {
            return oreGoal(ore, sight, safe, false);
        }

        private Pathfinder.Goal oreGoal(BlockPos ore, Perception sight, Predicate<BlockPos> safe, boolean landmark) {
            var viewpoint = landmark ? Pathfinder.Goal.interactReach(ore, 3.4) : null;
            return new DepositGoal(ore) {
                @Override public boolean allowsStep(Pathfinder.Step step) {
                    return sight.isDiagnosticRevealOres() || super.allowsStep(step);
                }

                @Override public boolean isSatisfied(int x, int y, int z) {
                    if (viewpoint != null) return viewpoint.isSatisfied(x, y, z) && safe.test(new BlockPos(x, y, z));
                    if (!pickupReach(ore, sight, x, y, z)) return false;
                    BlockPos feet = new BlockPos(x, y, z);
                    return !blocked.contains(feet) && safe.test(feet);
                }

                @Override public boolean workPocket(int x, int y, int z) {
                    return !landmark && isSatisfied(x, y, z) && sight.getObserved(ore) != null;
                }

                @Override public boolean acceptsPartial(int x, int y, int z) {
                    return advances(ore, x, y, z);
                }

                @Override public double heuristic(int x, int y, int z) {
                    if (viewpoint != null) return viewpoint.heuristic(x, y, z);
                    return Pathfinder.ticksEstimate(x, y, z, ore.getX(), ore.getY() - 1, ore.getZ());
                }
            };
        }

        boolean anotherStance(BlockPos feet) {
            if (blocked.size() >= 2 || blocked.contains(feet)) return false;
            blocked.add(feet.toImmutable());
            return true;
        }

        Pathfinder.Goal stance(BlockPos target, boolean aboveWater, Predicate<BlockPos> dry) {
            Pathfinder.Goal reach = Pathfinder.Goal.interactReach(target, 3.4);
            return new Pathfinder.Goal() {
                @Override public boolean isSatisfied(int x, int y, int z) {
                    if (!reach.isSatisfied(x, y, z) || aboveWater && y <= target.getY()) return false;
                    if (x == target.getX() && z == target.getZ() && y == target.getY() + 1) return false;
                    if (blocked.isEmpty() && dry == null) return true;
                    BlockPos feet = new BlockPos(x, y, z);
                    return !blocked.contains(feet) && (dry == null || dry.test(feet));
                }

                @Override public double heuristic(int x, int y, int z) {
                    return reach.heuristic(x, y, z);
                }
            };
        }

        // A generic resource survey scans the entire optical memory. Wait for a new ray sweep.
        boolean surveyDue(int tick) {
            if (tick < nextSurvey) return false;
            nextSurvey = tick + 4;
            return true;
        }

        boolean inspect() { return ++looking <= 24; }

        void reset() {
            destination = deposit = alternate = null;
            blocked.clear();
            declined.clear();
            deferredChores.clear();
            looking = 0;
            nextSurvey = 0;
        }
    }

    /** A high cut must fall past its lip into pickup height. A high shelf requires climbing first. */
    static boolean pickupReach(BlockPos ore, Perception sight, int x, int y, int z) {
        return pickupReach(ore, sight, x, y, z, null);
    }

    static boolean pickupReach(BlockPos ore, Perception sight, int x, int y, int z,
                               java.util.function.Function<BlockPos, net.minecraft.block.BlockState> live) {
        int dx = Math.abs(ore.getX() - x), dz = Math.abs(ore.getZ() - z), dy = ore.getY() - y;
        if (dx > 1 || dz > 1 || dy < -1 || dy > 4 || dx + dz == 0 && dy < 2) return false;
        // Floor seams are mined from beside them, never by standing on the cut. Don't
        // send a drop down a known hole; unexposed base rock under a seam is still unknown.
        if (dx + dz > 0) {
            int floor = Math.min(ore.getY() - 1, y);
            if (dy > 0 && Pathfinder.dry(sight.getObserved(ore.getX(), y, ore.getZ()))) floor--;
            var below = sight.getObserved(ore.getX(), floor, ore.getZ());
            if (below != null && !Perception.isSolidSupport(below)) return false;
            if (below != null && live != null
                    && !Perception.isSolidSupport(live.apply(new BlockPos(ore.getX(), floor, ore.getZ())))) return false;
        }
        // A stance's own head cell is necessarily clear (or part of the planned opening).
        for (int h = ore.getY() - 1; h > (dx + dz == 0 ? y + 1 : y); h--) {
            if (!Pathfinder.dry(sight.getObserved(ore.getX(), h, ore.getZ()))) return false;
        }
        return true;
    }

    static boolean supports(Box box, BlockPos pos) {
        return pos.getY() < box.minY && pos.getY() + 1 >= box.minY - 0.1
            && pos.getX() < box.maxX && pos.getX() + 1 > box.minX
            && pos.getZ() < box.maxZ && pos.getZ() + 1 > box.minZ;
    }

    static boolean readyToCut(boolean grounded, boolean wet, boolean lava, int air) {
        return grounded && !wet && !lava && air >= 280;
    }

    // On a descending stair the first exposed stone can be the next tread.
    // The pick can reach down farther than the player can collect a drop.
    static boolean quarryHeight(BlockPos stone, int feetY) {
        return feetY <= stone.getY() + 1;
    }

    // A diagonal swing can reach a small island across two lava cells,
    // even though neither cell touches the cut at the height of the face.
    static boolean acrossLavaCorner(BlockPos feet, BlockPos stone, Function<BlockPos, BlockState> observed) {
        int dx = stone.getX() - feet.getX(), dz = stone.getZ() - feet.getZ();
        return Math.abs(dx) == 1 && Math.abs(dz) == 1
            && lavaColumn(feet.add(dx, 0, 0), observed) && lavaColumn(feet.add(0, 0, dz), observed);
    }

    private static boolean lavaColumn(BlockPos p, Function<BlockPos, BlockState> observed) {
        for (int dy = 1; dy >= -1; dy--) {
            BlockState cell = observed.apply(p.up(dy));
            if (cell == null) continue;
            if (cell.getFluidState().isIn(FluidTags.LAVA)) return true;
            if (dy <= 0 && Perception.isSolidSupport(cell)) return false;
        }
        return false;
    }

    // A loose stack can cross into a neighboring cell before its pickup
    // delay ends. Prefer a wall where that cell isn't beside known lava.
    static boolean quarryRim(BlockPos stone, Perception sight) {
        if (sight.observedLava().isEmpty()) return false;
        for (Direction side : SIDES) {
            var next = stone.offset(side);
            if (sight.isNearKnownLava(next.getX(), next.getY(), next.getZ())) return true;
        }
        return false;
    }

    static Pathfinder.Goal quarryApproach(BlockPos stone, Perception sight) {
        return quarryApproach(stone, sight, null);
    }

    static Pathfinder.Goal quarryApproach(BlockPos stone, Perception sight, Predicate<BlockPos> dryRetry) {
        var top = stone.up();
        return new Pathfinder.Goal() {
            @Override public boolean isSatisfied(int x, int y, int z) {
                // Reaching the top is a request to choose a different
                // wall on landing. A pick can reach across a ravine but
                // an item on the opposite bank cannot reach the pack.
                if (dryRetry == null && top.getX() == x && top.getY() == y && top.getZ() == z) return true;
                if (!pickupReach(stone, sight, x, y, z)) return false;
                var feet = new BlockPos(x, y, z);
                return (dryRetry == null || dryRetry.test(feet)) && !acrossLavaCorner(feet, stone, sight::getObserved);
            }

            @Override public boolean allowsStep(Pathfinder.Step step) {
                return dryRetry == null ? !step.toBreak().contains(stone)
                    : step.toBreak().isEmpty() && step.toPlace().isEmpty() && dryRetry.test(step.to());
            }

            @Override public boolean acceptsPartial(int x, int y, int z) {
                return dryRetry == null;
            }

            @Override public double heuristic(int x, int y, int z) {
                return Pathfinder.ticksEstimate(x, y, z, stone.getX(), stone.getY(), stone.getZ());
            }
        };
    }

    private BlockPos target;
    private Kind targetKind;
    private BlockPos cut;
    private Kind cutKind;
    private int started;
    private int progressTick;
    private float damage;
    private BlockPos last;
    private Kind lastKind;
    private int lastTick;
    private Kind vein;
    private boolean paidQuota;
    private final List<BlockPos> veinCuts = new ArrayList<>();
    private int veinStart;
    private int toolGraceUntil;
    private BlockPos approach;
    private int inspectionStart = -1;

    BlockPos target() { return target; }
    Kind targetKind() { return targetKind; }
    BlockPos cut() { return cut; }
    BlockPos last() { return last; }
    Kind vein() { return vein; }
    boolean paidQuota() { return paidQuota; }

    // Keep the deposit for a later order. Finishing the current order
    // withdraws its permission to detour from the next job.
    void fulfilled(Kind kind) {
        if (vein == kind) paidQuota = true;
    }

    // A step down can break contact before working()'s grace expires.
    // Only current damage at this exact cut warrants finishing a swing.
    boolean releaseForHandoff(float liveProgress) {
        if (cut != null && liveProgress > 0) return false;
        approach = null;
        abandonTarget();
        return true;
    }

    boolean paidFace(Kind kind, BlockPos pos) {
        return paidQuota && vein == kind && connected(pos);
    }

    // A front/headroom cut is not the objective. Retain the objective while opening the passage.
    boolean request(BlockPos goal, Kind kind, BlockPos block, Kind material, int tick, float progress) {
        if (!block.equals(cut) || cutKind != material) {
            started = progressTick = tick;
            cut = block.toImmutable();
            cutKind = material;
            damage = 0;
        } else if (progress > damage) {
            damage = progress;
            progressTick = tick;
        }
        target = goal.toImmutable();
        targetKind = kind;
        // A diamond pick needs about 188 uninterrupted ticks for obsidian on dry ground.
        return tick - started <= (material == Kind.HARD ? 280 : 130) && tick - progressTick <= 45;
    }

    boolean working(int tick) {
        return cut != null && damage > 0 && tick - progressTick <= 5;
    }

    // Motor reports the previous attack before the planner sees air and discards the old target.
    boolean confirm(BlockPos broken, int tick) {
        if (cut == null || !cut.equals(broken) || tick <= started) return false;
        last = cut;
        lastKind = cutKind;
        lastTick = tick;
        approach = null;
        toolGraceUntil = 0;
        if (cutKind.ore()) {
            inspectionStart = -1;
            if (cutKind != vein || !connected(cut)) {
                veinCuts.clear();
                paidQuota = false;
                veinStart = tick;
                vein = cutKind;
            }
            veinCuts.add(cut);
        }
        if (cut.equals(target)) target = null;
        cut = null;
        return true;
    }

    boolean wasOreCut() { return last != null && lastKind.ore(); }
    boolean freshOpening(int tick) { return last != null && tick - lastTick < 4; }
    boolean awaitingDrop(int tick) { return last != null && tick - lastTick <= PICKUP_GRACE; }

    // At most one witnessed tread per opening. Commit to it, rather than changing direction on each
    // camera update. A successful cut (not a plan change) renews the short adjustment window.
    boolean canAdjust(int tick) { return wasOreCut() && vein != null && tick - lastTick < 18; }
    BlockPos approach() { return approach; }
    void approach(BlockPos step) { approach = step; }

    boolean connected(BlockPos candidate) {
        for (BlockPos p : veinCuts) {
            if (p.getSquaredDistance(candidate) <= 3) return true; // face, edge or corner
        }
        return false;
    }

    boolean atSite(Kind kind, BlockPos requested, BlockPos candidate) {
        return requested == null || candidate.getSquaredDistance(requested) <= 3
            || vein == kind && connected(requested) && connected(candidate);
    }

    boolean mined(Kind kind, BlockPos pos) { return vein == kind && veinCuts.contains(pos); }

    /** A generic order can prospect elsewhere, but only this seam can explain a shortfall here. */
    BlockPos remainingOre(Kind kind, BlockPos requested, BlockPos feet, Iterable<BlockPos> observed,
                          Predicate<BlockPos> eligible) {
        BlockPos best = null;
        double closest = Double.POSITIVE_INFINITY;
        for (BlockPos pos : observed) {
            double distance = feet.getSquaredDistance(pos);
            if (distance >= closest || distance > Perception.MAX_ORE_TARGET_DIST * Perception.MAX_ORE_TARGET_DIST
                    || mined(kind, pos)) continue;
            if (requested == null ? vein != kind || !connected(pos) : !atSite(kind, requested, pos)) continue;
            if (!eligible.test(pos)) continue;
            best = pos;
            closest = distance;
        }
        return best;
    }

    /** After collecting, look back through the opening at still-unseen sides. A gaze is never a dig target. */
    Vec3d inspectOpening(Kind kind, BlockPos requested, BlockPos feet, Perception sight, int tick) {
        if (vein != kind || requested != null && !connected(requested) || !wasOreCut()
                || inspectionStart >= 0 && tick - inspectionStart >= 20) return null;
        if (inspectionStart < 0) inspectionStart = tick;
        int skip = (tick - inspectionStart) / 10;
        for (int i = veinCuts.size() - 1; i >= 0; i--) {
            BlockPos opening = veinCuts.get(i);
            if (feet.getSquaredDistance(opening) > 25) continue;
            for (Direction side : SIDES) {
                int dx = side.getOffsetX(), dy = side.getOffsetY(), dz = side.getOffsetZ();
                if (sight.getObserved(opening.getX() + dx, opening.getY() + dy, opening.getZ() + dz) == null) {
                    if (skip-- > 0) continue;
                    return new Vec3d(opening.getX() + .5 + .45 * dx, opening.getY() + .5 + .45 * dy,
                        opening.getZ() + .5 + .45 * dz);
                }
            }
        }
        return null;
    }

    /** A face, approach or loose drop must not reverse flight or close on a witnessed attacker. */
    static boolean threatened(BlockPos feet, BlockPos target, Vec3d escape, int elapsed,
                              List<CombatPlanner.ThreatInfo> threats) {
        int dx = target.getX() - feet.getX(), dy = target.getY() - feet.getY(), dz = target.getZ() - feet.getZ();
        if (TaskRunner.backtracksIntoThreat(escape, elapsed, dx, dz)) return true;
        for (var threat : threats) {
            if (threat.blastRisk() || threat.tridentRisk()) return true;
            if (threat.occluded() && threat.memoryAgeTicks() > 24) continue;
            double x = threat.x() - feet.getX() - .5, y = threat.y() - feet.getY(), z = threat.z() - feet.getZ() - .5;
            double toward = x * dx + y * dy + z * dz;
            if (toward <= 0) continue;
            // A distant deposit can be safe at the far end but require crossing the pursuer's position.
            double fraction = Math.min(1, toward / (dx * dx + dy * dy + dz * dz));
            x -= dx * fraction;
            y -= dy * fraction;
            z -= dz * fraction;
            double range = threat.kind().isRanged() ? 18 : 12.5;
            if (x * x + y * y + z * z <= range * range) return true;
        }
        return false;
    }

    // Swapping out a broken pick can include two recipes and packing up the table. The original
    // seam deadline still applies, and repeated failed crafts cannot keep extending the grace.
    void replacingPick(int tick) {
        if (vein != null && toolGraceUntil == 0) toolGraceUntil = tick + 240;
    }

    void expire(int tick) {
        // Expire a suspended action. A continuously attempted cut must instead hit request's failure
        // bound so the executor can retire that particular target rather than silently retrying.
        if (target != null && tick - progressTick > 130) abandonTarget();
        if (last != null && tick - lastTick > 100 && tick >= toolGraceUntil && target == null) clear();
        if (vein != null && (tick - veinStart > 480 || veinCuts.size() >= 16)) endVein();
    }

    void abandonTarget() { target = cut = null; }

    private void endVein() {
        veinCuts.clear();
        paidQuota = false;
        approach = null;
        vein = null;
        toolGraceUntil = 0;
    }

    void endTask() {
        if (target != null && !targetKind.ore()) abandonTarget();
        if (vein == null) last = null;
    }

    void clear() {
        endVein();
        abandonTarget();
        endTask();
    }

    /** Keep working the same wall even after walking into the previous cut to collect drops. */
    static double score(BlockPos last, BlockPos pos, double x, int feetY, double z, float yaw, boolean upperSolid) {
        double dx = pos.getX() + 0.5 - x;
        double dz = pos.getZ() + 0.5 - z;
        double horizontal = Math.hypot(dx, dz);
        double facing = horizontal < 0.1 ? 0 : (dz * Math.cos(Math.toRadians(yaw)) - dx * Math.sin(Math.toRadians(yaw))) / horizontal;
        double distance = last == null ? Double.POSITIVE_INFINITY : Math.sqrt(pos.getSquaredDistance(last));
        boolean column = last != null && last.getX() == pos.getX() && last.getZ() == pos.getZ();
        int dy = pos.getY() - feetY;
        double cost = TaskRunner.scoreAdjacentMineTarget(horizontal, dy, upperSolid, distance, column);
        // A two-high face beats mining up into the ceiling or down through the walking surface.
        if (dy < 0 || dy > 1) cost += 18;
        return cost + (1 - facing) * 7;
    }
}
