package io.gameharness.player;

import java.util.HashSet;
import java.util.Set;

/** Account for a failed view where the player stood. Another source
 * behind the same obstruction is not another physical method. */
final class Approaches {
    private final Set<Cell> exhausted = new HashSet<>();
    private Cell observing;
    private int deadline;

    void clear() {
        exhausted.clear();
        observing=null;
    }

    void retire(Cell from) { exhausted.add(from);observing=null; }

    boolean tried(Cell from) { return exhausted.contains(from); }

    boolean inspect(Cell from,int tick) {
        if (tried(from)) return false;
        if(!from.equals(observing)) {
            observing=from;
            deadline=tick+16;
        }
        if(tick<deadline)return true;
        exhausted.add(from);
        observing=null;
        return false;
    }

    void moved(Cell feet) {
        if(observing!=null && !observing.equals(feet))observing=null;
    }

    void changed(Cell block) {
        exhausted.removeIf(p -> p.distance(block)<4);
        observing=null;
    }
}
