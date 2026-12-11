package io.gameharness.survival;

import static io.gameharness.survival.CombatPlanner.CellKind.*;

import io.gameharness.survival.CombatPlanner.CellKind;

/** A horizontal escape is probed one exposed face at a time, keeping the sill until the roof is secure. */
final class TunnelSafety {
    enum Action { CUT_HEAD, CAP, CUT_FEET, ADVANCE, RESEAL, CLEAR_STAIR }

    private Action action;
    private long cell;
    private int ticks;
    private int total;

    static Action next(CellKind head, CellKind feet, CellKind roof, boolean headEnclosed, boolean footingEnclosed) {
        if (feet != PASSABLE && feet != SOLID) return Action.RESEAL;
        if (head == SOLID) return (roof == UNKNOWN || roof == SOLID) ? Action.CUT_HEAD : Action.RESEAL;
        if (head != PASSABLE || !headEnclosed) return Action.RESEAL;
        if (roof == PASSABLE) return Action.CAP;
        if (roof != SOLID) return Action.RESEAL;
        if (feet == SOLID) return Action.CUT_FEET;
        return footingEnclosed ? Action.ADVANCE : Action.RESEAL;
    }

    boolean allow(Action next, long target) {
        if (action != next || cell != target) {
            action = next;
            cell = target;
            ticks = 0;
        }
        // A long but progressing dig is not an abort. Always leave time for a final plug.
        int limit = switch (action) {
            case CAP, RESEAL, ADVANCE -> 22;
            case CUT_HEAD, CUT_FEET, CLEAR_STAIR -> 110;
        };
        return ++ticks <= limit && (next == Action.RESEAL || ++total <= 960);
    }
}
