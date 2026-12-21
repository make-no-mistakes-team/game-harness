package io.gameharness.survival;

/** One connection, one visible thrown stack and the player who requested it. */
public final class PlayerPickup {
    public interface Source {
        PlayerPickup agent$pickup();
    }

    private int expectedPlayer;
    private int expectedCount;
    private Integer visibleDrop;
    private boolean collected, returned;
    private int sender;

    void begin(int player, int count) { begin(player, count, -1); }

    void begin(int player, int count, int sender) {
        this.sender = sender;
        returned = false;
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
        returned = sender >= 0 && player == sender && count == expectedCount;
        expectedCount = 0;
    }

    boolean returned() { return returned; }
    boolean confirmed() { return collected; }
}
