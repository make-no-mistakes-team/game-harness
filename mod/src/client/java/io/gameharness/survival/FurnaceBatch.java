package io.gameharness.survival;

/** A snapshot of the open furnace, not a prediction about a closed or unloaded block. */
record FurnaceBatch(int raw, int cooked, int burnTicks, int storedFuelTicks, int progress, int recipeTicks) {
    static final int PLANK_TICKS = 300;
    // A speculative batch cannot spend on the strength of loose drops,
    // unfinished GUI transfers or expected heat in a closed furnace.
    static boolean supplied(int target, int carried, int input, int fuelUnits, boolean packed) {
        int need = target - carried;
        return packed && need > 0 && need <= input && need <= fuelUnits;
    }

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

    // A combat interruption can close the screen before the first transfer.
    // Retrying is safe only when the original input is still in hand and the
    // same inspected furnace is empty, with no pending withdrawal.
    static final class FirstLoad {
        private int before;
        private boolean retried;

        void started(int carried) { before = carried; }

        boolean retry(FurnaceBatch now, int carried, int age, boolean paidOrRecovering) {
            if (retried || paidOrRecovering || age < 4 || before <= 0 || carried != before
                    || now.action(true) != Action.EMPTY) return false;
            retried = true;
            return true;
        }
    }

    int nextCheckTicks() {
        if (action(true) != Action.CHECK_LATER) return 0;
        return Math.min(raw * recipeTicks - progress, burnTicks + storedFuelTicks);
    }

    // Let the last input finish before adding a revised order. The input slot is
    // then stable for split clicks, and all the output can be collected at once.
    int extension(int outstanding, int available, int outputLimit) {
        if (raw != 0 || cooked == 0) return 0;
        int paid = (burnTicks + storedFuelTicks) / recipeTicks;
        return Math.max(0, Math.min(Math.min(outstanding, outputLimit) - cooked, Math.min(available, paid)));
    }

    static boolean needsPlanks(int requested, int logs, int planks, boolean cookingLogs, int paidTicks) {
        // A log made into planks must leave at least one more cookable input
        // than the existing fire and planks can already cover.
        int possible = cookingLogs ? Math.min(requested, logs - 1) : requested;
        return logs > 0 && possible * 200 > paidTicks + planks * PLANK_TICKS;
    }

    /** Plan a single compatible stack. Refueling an existing batch must not add more input. */
    record Load(int input, int fuel, int alreadyLoaded) {}

    Load plan(int requested, int availableInput, int availableFuel, int ticksPerFuel) {
        int paid = burnTicks + storedFuelTicks;
        int capacity = (paid + availableFuel * ticksPerFuel) / recipeTicks;
        int batch = Math.min(capacity, raw > 0 ? raw : Math.min(requested, availableInput));
        if (batch <= 0) return null;
        int missing = batch * recipeTicks - paid;
        int fuel = missing <= 0 ? 0 : Math.ceilDiv(missing, ticksPerFuel);
        if (raw > 0 && fuel == 0) return null;
        return new Load(raw > 0 ? 0 : batch, fuel, raw + cooked);
    }

    boolean confirmsLoad(Load load, int before, int carried) {
        return before - carried == load.input() && raw + cooked == load.alreadyLoaded() + load.input()
            && (action(true) == Action.CHECK_LATER || raw == 0 && cooked > 0);
    }

    boolean confirmsTake(FurnaceBatch previous, int before, int carried) {
        // A camp furnace can produce another result while the collect gesture settles.
        return confirmsCollection(cooked == previous.raw - raw, previous.cooked, before, carried);
    }

    static boolean confirmsCollection(boolean empty, int expected, int before, int carried) {
        return empty && expected > 0 && carried - before == expected;
    }

    /** One task can unload several stacks. Keep verified output even if a later GUI job
     * replaces the transfer result or a hunger reflex eats part of the batch. */
    static final class Output {
        private int collected;
        private int pending;
        private int before;
        private int meals = -1;

        void expect(int cooked, int carried) {
            pending = cooked;
            before = carried;
        }

        // The authorized cook budget includes a serving eaten between loads.
        // That limits spending. Only current stock satisfies the requested quota.
        void countMeals(int available) {
            meals = Math.max(meals, available);
        }

        boolean confirmMove(int slot, int moved) {
            return slot != 2 || receive(moved);
        }

        private boolean receive(int moved) {
            if (moved <= 0 || moved > pending) return false;
            pending -= moved;
            before += moved;
            collected += moved;
            if (meals >= 0) meals += moved;
            return true;
        }

        // Only a freshly inspected empty furnace can reconcile a click interrupted
        // before its normal slot confirmation. Never infer collection from time.
        boolean reconcileEmpty(int carried) {
            return pending == 0 || confirmsCollection(true, pending, before, carried) && receive(pending);
        }

        int collected() { return collected; }

        static boolean stocked(int requested, int carried) { return carried >= Math.max(1, requested); }

        int remaining(int requested, int carried) {
            return Math.max(0, Math.max(1, requested) - Math.max(meals, carried));
        }
    }
}
