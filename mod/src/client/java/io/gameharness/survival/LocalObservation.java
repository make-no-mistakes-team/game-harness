package io.gameharness.survival;

import java.util.HashSet;
import java.util.Set;
import net.minecraft.block.Block;
import net.minecraft.util.math.BlockPos;

/** Optional observations during gaps between orders. Cleared on every visit
 * boundary. Neither a timer nor a fresh order id makes a view new. */
final class LocalObservation {
    static final int LOOK_TICKS = 24;
    private static final int MAX_VIEWS = 64;

    record Site(BlockPos pad, BlockPos focus, int frame, boolean lit, Block material) {}

    private final Set<Site> sites = new HashSet<>();
    private final Set<BlockPos> passages = new HashSet<>();
    private BlockPos passage;
    private BlockPos lastScout;
    private int nextPassageCheck;
    private int siteLooks;

    void clear() {
        sites.clear();
        passages.clear();
        passage = lastScout = null;
        nextPassageCheck = siteLooks = 0;
    }

    boolean inspect(Site site) {
        if (site == null || sites.size() >= MAX_VIEWS) return false;
        // A missing observation cannot invalidate a previously seen cell.
        if (site.material() == null && sites.stream().anyMatch(old -> old.pad().equals(site.pad())
                && old.focus().equals(site.focus()) && old.frame() == site.frame() && old.lit() == site.lit())) return false;
        if (!sites.add(site)) return false;
        siteLooks = LOOK_TICKS;
        return true;
    }

    boolean takeSiteLook() {
        if (siteLooks == 0) return false;
        siteLooks--;
        return true;
    }

    boolean checkPassages(int tick) {
        if (tick < nextPassageCheck || passages.size() >= MAX_VIEWS) return false;
        nextPassageCheck = tick + 20;
        return true;
    }

    boolean inspectPassage(BlockPos focus) {
        if (focus == null || passages.size() >= MAX_VIEWS || passages.stream().anyMatch(old -> old.getSquaredDistance(focus) < 9))
            return false;
        passage = focus.toImmutable();
        passages.add(passage);
        return true;
    }

    BlockPos passage() { return passage; }

    boolean scout(BlockPos feet, boolean knownSite) {
        return !knownSite && (lastScout == null || feet.getSquaredDistance(lastScout) >= 16 * 16);
    }

    static boolean keepBank(PortalCaster.Quote price) {
        return price != null && (price.validSite() || price.inProgress() || PortalOptions.startable(price));
    }

    void endScout(BlockPos feet) { lastScout = feet.toImmutable(); }
}
