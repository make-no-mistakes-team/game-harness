package io.gameharness.survival;

/** A snapshot of the open furnace, not a prediction about a closed or unloaded block. */
record FurnaceBatch(int raw, int cooked, int burnTicks, int storedFuelTicks, int progress, int recipeTicks) {
    enum Action { LOAD, CHECK_LATER, REFUEL, UNLOAD, SYNC, EMPTY, OCCUPIED }

    Action action(boolean claimed) {
        if (!claimed) return raw > 0 || cooked > 0 || storedFuelTicks > 0 ? Action.OCCUPIED : Action.LOAD;
        if (raw > 0) {
            if (burnTicks > 0 && progress > 0) return Action.CHECK_LATER;
            if (burnTicks == 0 && storedFuelTicks == 0) return Action.REFUEL;
            // A new burn may not have supplied its first progress update yet. Never start a
            // countdown from the presence of raw material, fuel or residual heat alone.
            return Action.SYNC;
        }
        return cooked > 0 || storedFuelTicks > 0 ? Action.UNLOAD : Action.EMPTY;
    }

    int nextCheckTicks() {
        if (action(true) != Action.CHECK_LATER) return 0;
        return Math.min(raw * recipeTicks - progress, burnTicks + storedFuelTicks);
    }

    /** Plan a single compatible stack. Refueling an existing batch must not add more input. */
    record Load(int input, int fuel) {}

    Load plan(int requested, int availableInput, int availableFuel, int ticksPerFuel) {
        int paid = burnTicks + storedFuelTicks;
        int capacity = (paid + availableFuel * ticksPerFuel) / recipeTicks;
        int batch = Math.min(capacity, raw > 0 ? raw : Math.min(requested, availableInput));
        if (batch <= 0) return null;
        int missing = batch * recipeTicks - paid;
        int fuel = missing <= 0 ? 0 : Math.ceilDiv(missing, ticksPerFuel);
        if (raw > 0 && fuel == 0) return null;
        return new Load(raw > 0 ? 0 : batch, fuel);
    }

    boolean confirmsLoad(Load load, int before, int carried) {
        return before - carried == load.input() && (load.input() == 0 || raw + cooked == load.input())
            && (action(true) == Action.CHECK_LATER || raw == 0 && cooked > 0);
    }

    static boolean confirmsCollection(boolean empty, int expected, int before, int carried) {
        return empty && carried - before >= expected;
    }
}
