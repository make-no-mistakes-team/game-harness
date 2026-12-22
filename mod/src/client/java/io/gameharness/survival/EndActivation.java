package io.gameharness.survival;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import net.minecraft.block.EndPortalFrameBlock;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;

/** A single physical grant, carried through inventory detours but never renewed
 * by a partial receipt, a different anchor, or a duplicate order. */
final class EndActivation {
    final TaskRunner.Task owner;
    private EndRing ring;
    private final Set<BlockPos> filled = new HashSet<>();
    private final Set<BlockPos> tried = new HashSet<>();
    private final Set<BlockPos> looked = new HashSet<>();
    private final Set<BlockPos> inaccessible = new HashSet<>();
    private BlockPos from, step, focus;
    private int started, lastUse = -1, stable, lastContact = -1, lastSlot = -1, firstTick = -1;
    private Pending pending;
    private String status = "checking End frames";

    private record Pending(BlockPos target, int tick, int carried, int slot, int stack) {}

    static boolean requested(TaskRunner.Task task) {
        return task != null && task.kind() == TaskRunner.TaskKind.EYE && "activate".equals(task.target());
    }

    static boolean overlap(TaskRunner.Task a, TaskRunner.Task b) {
        if (!requested(a) && !requested(b)) return false;
        var other = requested(a) ? b : a;
        return requested(other) || other != null && other.kind() == TaskRunner.TaskKind.EYE && "insert".equals(other.target());
    }

    static EndActivation begin(TaskRunner.Task work) {
        return requested(work) && "model".equals(work.source()) && work.pos() != null
            && work.count() > 0 && work.count() <= 12 ? new EndActivation(work) : null;
    }

    private EndActivation(TaskRunner.Task owner) { this.owner = owner; }
    boolean committed() { return pending != null; }
    BlockPos issuedTarget() { return pending.target; }
    int issuedSlot() { return pending.slot; }
    int confirmed() { return filled.size(); }
    String status() { return status; }
    String report(String detail) {
        return detail + " (" + confirmed() + " confirmed insertions, limit " + owner.count()
            + (pending == null ? "" : ", unsettled use at " + pending.target.toShortString()) + ")";
    }

    enum Kind { WALK, LOOK, INSERT, STOP }
    record Action(Kind kind, BlockPos at, String outcome) {}

    private Action stop(String why) {
        status = why;
        return new Action(Kind.STOP, null, confirmed() == 0 ? "blocked" : "partial");
    }

    /** The inventory and frame can arrive on different ticks. A debit alone
     * is never permission to move on, even if the last stack disappeared. */
    String settle(int tick, int carried, int slotCount, EndRing.Sight sight, boolean retiring) {
        var p = pending;
        var state = sight.read().apply(p.target);
        boolean observed = sight.witnessedSince().test(p.target, p.tick + 1);
        boolean paid = carried == p.carried - 1 && slotCount == p.stack - 1;
        if (paid && observed && EndRing.frame(state) && state.get(EndPortalFrameBlock.EYE)
                && ring.sockets().stream().anyMatch(s -> s.pos().equals(p.target) && s.matches(state))) {
            filled.add(p.target);
            pending = null;
            tried.clear();
            looked.clear();
            status = "confirmed Eye at " + p.target.toShortString();
            return retiring ? "partial" : null;
        }
        status = "waiting for frame and Eye debit at " + p.target.toShortString();
        if (tick - p.tick < 60) return null;
        status = "insertion unresolved, check frame and Eye stock before another use";
        return "partial";
    }

    /** Call on each aim tick. A swap, lost crosshair, or skipped tick breaks
     * the hold, even when the previous and current targets happen to match. */
    boolean ready(int tick, int slot, boolean aligned) {
        if (!aligned || slot != lastSlot || tick != lastContact + 1) stable = 0;
        lastContact = tick;
        lastSlot = slot;
        return aligned && ++stable >= 2 && pending == null && focus != null && confirmed() < owner.count();
    }

    void issued(int tick, int carried, int slot, int stack) {
        pending = new Pending(focus, tick, carried, slot, stack);
        lastUse = tick;
        focus = null;
        stable = 0;
    }

    void rejectStep() {
        if (step != null) inaccessible.add(step);
        step = null;
    }

    void pause() {
        step = focus = null;
        stable = 0;
    }

    BlockPos walkingTo() { return step; }
    boolean outside(Vec3d pos) { return ring != null && ring.clearOfField(pos); }

    void inspect(Perception sight) {
        // Only first-hit rays within the current view can fill missing cells.
        sight.inspectChannelPoint(Vec3d.ofCenter(focus));
        for (var candidate : EndRing.possible(owner.pos(), sight::remembered)) {
            for (var socket : candidate.sockets()) {
                if (sight.remembered(socket.pos()) == null)
                    sight.inspectChannelPoint(Vec3d.ofCenter(socket.pos()).add(0, .25, 0));
            }
        }
    }

    Action decide(int tick, BlockPos feet, Vec3d eye, Vec3d gaze, EndRing.Sight sight, int carried,
                  Predicate<BlockPos> ray) {
        if (firstTick < 0) firstTick = tick;
        if (pending != null) throw new IllegalStateException("settle the pending Eye before planning");
        if (!EndRing.frame(sight.read().apply(owner.pos())) || owner.pos().getSquaredDistance(feet) > 16 * 16)
            return stop("approach the requested observed frame");
        List<EndRing> possible = EndRing.possible(owner.pos(), sight.read());
        if (possible.isEmpty() || ring != null && !possible.contains(ring))
            return stop("the witnessed frames no longer form the requested ring");
        if (ring == null && possible.size() == 1) ring = possible.getFirst();
        if (ring != null) possible = List.of(ring);
        if (possible.stream().anyMatch(r -> !r.outside(feet)) || !EndRing.support(sight.read().apply(feet.down())))
            return stop("need dry ground outside the portal");
        if (step != null && from.equals(feet) && tick - started < 35)
            return new Action(Kind.WALK, step, null);
        if (step != null && from.equals(feet)) rejectStep();
        step = null;
        var targets = new ArrayList<BlockPos>();
        boolean inspect = ring == null;
        if (inspect) targets.add(owner.pos());
        else {
            var empty = new ArrayList<BlockPos>();
            for (var socket : ring.sockets()) {
                var at = socket.pos();
                var state = sight.read().apply(at);
                if (state == null) targets.add(at);
                else if (EyeSearch.emptyFrame(state)) {
                    if (filled.contains(at)) return stop("previous insertion changed, recheck the ring");
                    empty.add(at);
                }
            }
            inspect = !targets.isEmpty();
            if (!inspect && empty.isEmpty()) {
                var active = ring.field(sight, Math.max(Math.max(firstTick, lastUse + 1), tick - 2));
                if (active != null) {
                    status = "observed active End portal field at " + active.toShortString();
                    return new Action(Kind.STOP, active, "completed");
                }
                targets.add(ring.center());
                inspect = true;
            } else if (!inspect) {
                if (empty.size() > Math.min(carried, owner.count() - confirmed()))
                    return stop(empty.size() + " empty frames, need matching stock and authorization");
                targets.addAll(empty);
            }
        }
        if (inspect && looked.size() >= 6)
            return stop("no new view of the remaining sockets or active field");
        if (inspect && !looked.contains(feet) && eye.squaredDistanceTo(Vec3d.ofCenter(owner.pos())) < 36) {
            if (focus == null || !targets.contains(focus)) {
                focus = targets.getFirst();
                started = tick;
            }
            if (tick - started < 18) {
                status = "checking the ring from the outside";
                return new Action(Kind.LOOK, focus, null);
            }
            looked.add(feet);
            focus = null;
        }
        if (!inspect) {
            if (focus == null || !targets.contains(focus) || !ray.test(focus)) {
                focus = null;
                stable = 0;
                double best = Double.POSITIVE_INFINITY;
                for (var pos : targets) {
                    var aim = Vec3d.ofCenter(pos).subtract(eye);
                    double score = aim.length() - 3 * aim.normalize().dotProduct(gaze);
                    if (aim.length() <= Motor.REACH + .87 && score < best && ray.test(pos)) {
                        best = score;
                        focus = pos;
                    }
                }
                started = tick;
            }
            if (focus != null && tick - started < 35) {
                status = "lining up an empty End frame at " + focus.toShortString();
                return new Action(Kind.INSERT, focus, null);
            }
        }
        focus = null;
        stable = 0;
        tried.add(feet);
        if (tried.size() > 50 || inaccessible.size() > 8) return stop("no safe approach to the remaining frames");
        step = EndRing.next(feet, possible, targets, sight.read(), tried::contains, inaccessible::contains);
        if (step == null) return stop(inspect ? "cannot verify the full ring or portal field from here"
            : "no clear ray from reachable ground around the ring");
        from = feet;
        started = tick;
        status = "approaching an outside view of the End frames";
        return new Action(Kind.WALK, step, null);
    }
}
