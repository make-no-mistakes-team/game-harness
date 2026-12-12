package io.gameharness.survival;

/** Server packet witnesses on the exact vanilla furnace handler. */
public interface AgentFurnaceSync {
    boolean agent$furnaceContentsSynced();
    int agent$furnaceBurnTicks();
    int agent$furnaceCookTicks();
    int agent$furnaceRecipeTicks();
}
