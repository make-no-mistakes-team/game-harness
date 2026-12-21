package io.gameharness.survival;

import java.util.HashSet;
import java.util.Set;
import java.util.function.BooleanSupplier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

/** Evidence for one physical order, separate from lifetime shelter diagnostics.
 * A tactical shelter already in progress cannot be adopted by a later order. */
final class ShelterRequest {
    private enum Phase { WAITING, BUILDING, SEALED, COMPLETED, INTERRUPTED, REFUSED }

    private TaskRunner.Task owner;
    private Phase phase = Phase.WAITING;
    private final Set<BlockPos> placed = new HashSet<>();
    private BlockPos sealedAt;

    private boolean owns(TaskRunner.Task task) { return owner != null && owner == task; }
    boolean waiting() { return owner != null && phase == Phase.WAITING; }

    void reset() {
        owner = null;
        phase = Phase.WAITING;
        placed.clear();
        sealedAt = null;
    }

    /** Bind only the current physical job. Replacing it drops the manual hold,
     * but the safety controller may still have to finish a protective maneuver. */
    boolean follow(TaskRunner.Task task) {
        TaskRunner.Task next = task != null && task.kind() == TaskRunner.TaskKind.BUILD_SHELTER ? task : null;
        if (next == owner) return false;
        reset();
        owner = next;
        return true;
    }

    /** Airborne and unsafe ticks do not consume the request. A grounded
     * refusal by the builder is a real result, not a phantom start. */
    int admit(boolean grounded, boolean safe, BooleanSupplier start) {
        if (!waiting() || !grounded || !safe) return 0;
        boolean started = start.getAsBoolean();
        phase = started ? Phase.BUILDING : Phase.REFUSED;
        if (!started) return 0;
        int seconds = owner.count() > 0 ? Math.min(30, owner.count()) : 10;
        return Math.max(80, seconds * 20);
    }

    void placed(BlockPos pos) {
        if (phase == Phase.BUILDING) placed.add(pos.toImmutable());
    }

    /** Called only after checking the actual floor, walls and roof. Require
     * an edit belonging to this enclosure, not merely a nearby cover block. */
    void sealed(BlockPos feet) {
        if (phase != Phase.BUILDING) return;
        boolean built = placed.contains(feet.up(2));
        for (Direction side : Direction.Type.HORIZONTAL) {
            BlockPos wall = feet.offset(side);
            built |= placed.contains(wall) || placed.contains(wall.up());
        }
        if (built) {
            phase = Phase.SEALED;
            sealedAt = feet.toImmutable();
        }
    }

    void exited(BlockPos feet, boolean grounded) {
        if (phase == Phase.SEALED && grounded && !feet.equals(sealedAt)) phase = Phase.COMPLETED;
        else interrupted();
    }

    void interrupted() {
        if (phase == Phase.BUILDING || phase == Phase.SEALED) phase = Phase.INTERRUPTED;
    }

    record Result(String outcome, String detail) {}

    Result result(TaskRunner.Task task) {
        if (!owns(task)) return null;
        return switch (phase) {
            case COMPLETED -> new Result("completed", "built, sealed and exited shelter");
            case INTERRUPTED -> new Result("partial", sealedAt == null
                ? "shelter ended without a confirmed new seal" : "shelter sealed but exit unconfirmed");
            case REFUSED -> new Result("refused", "no safe shelter construction at this stance");
            default -> null;
        };
    }
}
