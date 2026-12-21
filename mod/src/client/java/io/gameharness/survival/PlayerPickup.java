package io.gameharness.survival;

/** One connection, one visible thrown stack and the player who requested it. */
public final class PlayerPickup {
    public interface Source {
        PlayerPickup agent$pickup();
    }

    private int expectedPlayer;
    private int expectedCount;
    private Integer visibleDrop;
    private boolean collected;

    void begin(int player, int count) {
        expectedPlayer = player;
        expectedCount = count;
        visibleDrop = null;
        collected = false;
    }

    void observe(int entity) {
        if (visibleDrop == null) visibleDrop = entity;
    }

    public void animated(int drop, int player, int count) {
        if (visibleDrop == null || drop != visibleDrop || expectedCount == 0) return;
        collected = player == expectedPlayer && count == expectedCount;
        expectedCount = 0;
    }

    boolean confirmed() { return collected; }
}
