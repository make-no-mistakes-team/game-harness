package io.gameharness.survival;

import io.gameharness.survival.CombatPlanner.ThreatInfo;
import io.gameharness.survival.CombatPlanner.ThreatKind;
import java.util.List;

/** A shield takes five use ticks to block. Follow a close attacker
 * through its next swing, not just for a few ticks after taking damage. */
final class MeleeGuard {
    private int attacker = -1;
    private int impact = -100, lastSight = -100;
    private boolean answered;

    void clear() {
        attacker = -1;
        impact = lastSight = -100;
        answered = false;
    }

    static boolean approaching(ThreatInfo t) {
        return t != null && !t.occluded() && !t.kind().isRanged() && t.kind() != ThreatKind.CREEPER
            && t.dist() <= (t.kind() == ThreatKind.ZOMBIE ? 4.5 : 5.5);
    }

    void observe(int tick, ThreatInfo focus, List<ThreatInfo> threats, boolean incoming, boolean contact) {
        if (!approaching(focus) || incoming || threats.size() != 1) {
            clear();
            return;
        }
        if (attacker != focus.entityId() || tick - lastSight > 1) {
            clear();
            attacker = focus.entityId();
        }
        lastSight = tick;
        // An impact is a timing cue, not proof the shield blocked a
        // specific enemy. Do not assign one to an unseen or distant mob.
        if (contact && focus.dist() <= 3.8) {
            impact = tick;
            answered = false;
        }
    }

    boolean underAttack(int tick, ThreatInfo focus) {
        return tick == lastSight && approaching(focus) && focus.entityId() == attacker
            && tick - impact >= 0 && tick - impact <= 32;
    }

    boolean canAnswer(int tick, ThreatInfo focus) {
        return underAttack(tick, focus) && !answered && tick - impact <= 8 && focus.dist() <= 3.3;
    }

    void answered() { answered = true; }
}
