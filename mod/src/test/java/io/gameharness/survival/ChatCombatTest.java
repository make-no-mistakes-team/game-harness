package io.gameharness.survival;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class ChatCombatTest {
    private static ChatStep hunt(String species, int count) {
        return new ChatStep("hunt_entity", species, count, null);
    }

    private final UUID first = UUID.randomUUID(), second = UUID.randomUUID(), speaker = UUID.randomUUID();
    private final ChatPlan plan = new ChatPlan(speaker, List.of(hunt("zombie", 2)));
    private final ChatCombat combat = new ChatCombat();
    private final ChatInbox.Message waiting = new ChatInbox.Message(speaker, "?", 1, "overworld", 10);

    @Test
    void strikesMustMatchTheObservedDeathNotALostEntityOrReusedId() {
        combat.attack(1, first, "zombie", 5, 15, plan);
        combat.attack(2, second, "zombie", 5, 15, plan);
        combat.observe(6, id -> id == 1 ? null : new ChatCombat.Observation(first, true), plan, null);
        combat.observe(7, id -> new ChatCombat.Observation(first, true), plan, null);
        combat.attack(3, first, "zombie", 8, 18, plan);
        combat.observe(69, id -> new ChatCombat.Observation(first, true), plan, null);
        combat.attack(4, second, "skeleton", 70, 80, plan);
        combat.observe(71, id -> new ChatCombat.Observation(second, true), plan, null);
        assertEquals(0, plan.confirmedDefeats());
    }

    @Test
    void aTargetCountsOnceEvenAfterMultipleAttacksAndAnInterruptedTask() {
        combat.attack(1, first, "zombie", 3, 10, plan);
        combat.observe(4, id -> new ChatCombat.Observation(first, false), plan, null);
        assertEquals(0, plan.confirmedDefeats());
        combat.attack(1, first, "zombie", 10, 25, plan);
        combat.observe(11, id -> new ChatCombat.Observation(first, true), plan, null);
        combat.observe(12, id -> new ChatCombat.Observation(first, true), plan, null);
        plan.expect("first", false);
        plan.receipt("first", "partial", "lost sight");
        assertEquals(1, plan.confirmedDefeats());
        combat.attack(2, second, "zombie", 13, 30, plan);
        combat.observe(14, id -> new ChatCombat.Observation(second, true), plan, null);
        assertEquals(2, plan.confirmedDefeats());
        assertFalse(plan.defeated("zombie"));
    }

    @Test
    void defenseWhileThinkingCountsOnlyAfterTheOrderAndOnlyForOneRequest() {
        combat.attack(1, first, "zombie", 3, 9, null);
        combat.attack(2, second, "zombie", 4, 11, null);
        combat.observe(5, id -> new ChatCombat.Observation(id == 1 ? first : second, true), null, waiting);
        combat.attack(3, first, "zombie", 6, 12, null);
        combat.assigned(plan, waiting.received());
        assertEquals(1, plan.confirmedDefeats());
        combat.observe(7, id -> new ChatCombat.Observation(first, true), plan, null);
        assertEquals(2, plan.confirmedDefeats());
        var another = new ChatPlan(speaker, List.of(hunt("zombie", 1)));
        combat.assigned(another, waiting.received());
        assertEquals(0, another.confirmedDefeats());
    }

    @Test
    void anUnrelatedInterruptionOrDimensionChangeCannotBorrowAHit() {
        var other = new ChatPlan(speaker, List.of(hunt("zombie", 2)));
        combat.attack(1, first, "zombie", 3, 10, other);
        combat.observe(4, id -> new ChatCombat.Observation(first, true), plan, null);
        combat.attack(2, second, "zombie", 5, 12, plan);
        combat.clear();
        combat.observe(6, id -> new ChatCombat.Observation(second, true), plan, null);
        assertEquals(0, plan.confirmedDefeats());
        assertEquals(0, other.confirmedDefeats());
    }

    @Test
    void immediateDefenseCanHandleAMixedGroupOutOfOrderButNotSkipOtherSteps() {
        var group = new ChatPlan(speaker, List.of(hunt("skeleton", 1), hunt("zombie", 1),
            new ChatStep("approach", "speaker", 1, null), hunt("cow", 1)));
        assertTrue(group.defeated("zombie"));
        assertFalse(group.defeated("zombie"));
        assertFalse(group.defeated("cow"));
        assertEquals(0, group.confirmedDefeats());
        assertTrue(group.defeated("skeleton"));
        group.expect("first", false);
        group.receipt("first", "completed", "");
        assertEquals(1, group.confirmedDefeats());
    }
}
