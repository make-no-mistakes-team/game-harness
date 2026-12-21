package io.gameharness.survival;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.block.Blocks;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

final class MasonryViewTest {
    @BeforeAll static void bootstrap() { VanillaTags.load(); }
    private final BlockPos base = new BlockPos(-99, 41, -48);
    private final BlockPos feet = base.south(9);
    private final Perception sight = new Perception(null, false);

    @Test void aFaceAtYourFeetDoesNotHideTheBridgeOrCertifyAWalkway() {
        sight.enterDimension(World.NETHER);
        var high = base.up(31).west(4);
        var ledge = high.down(3);
        for (var p : new BlockPos[]{base, high, ledge, base.east(60).up(44)})
            sight.recordObserved(p, Blocks.NETHER_BRICKS.getDefaultState(), false);
        var profile = sight.brickProfile(feet);
        assertEquals(3, profile.faces());
        assertEquals(base, profile.near());
        assertEquals(high, profile.highest());
        assertNull(profile.top());
        sight.recordObserved(ledge.up(), Blocks.AIR.getDefaultState(), false);
        sight.recordObserved(ledge.up(2), Blocks.AIR.getDefaultState(), true);
        assertNull(sight.brickProfile(feet).top(), "combat sweep is not a witnessed landing");
        sight.recordObserved(ledge.up(2), Blocks.AIR.getDefaultState(), false);
        assertEquals(ledge, sight.brickProfile(feet).top());
        var leads = sight.travelLeadsFrom(feet, p -> false);
        var detail = leads.getAsJsonObject("masonry");
        assertEquals(72, detail.getAsJsonObject("highest").get("y").getAsInt());
        assertEquals(69, detail.getAsJsonObject("clearAbove").get("y").getAsInt());
        assertEquals(41, leads.getAsJsonArray("nearest").get(0).getAsJsonObject().get("y").getAsInt());
        sight.recordObserved(ledge.up(2), Blocks.NETHER_BRICKS.getDefaultState(), false);
        assertNull(sight.brickProfile(feet).top());
        sight.recordObserved(high, Blocks.AIR.getDefaultState(), false);
        assertNotEquals(high, sight.brickProfile(feet).highest());
        sight.enterDimension(World.OVERWORLD);
        assertNull(sight.brickProfile(feet));
        assertFalse(sight.travelLeadsFrom(feet, p -> false).has("masonry"));
    }

    @Test void aBlazeIsAReferenceForHeightNotAClaimOfCurrentSight() {
        var wall = new MasonryView();
        wall.blaze(base.up(29), 220);
        assertTrue(wall.describe(null, 230, p -> 0).isEmpty());
        var view = new MasonryView.Profile(base, base, base.up(19), null, 2);
        var then = wall.describe(view, 1000, p -> 12);
        assertEquals(780, then.getAsJsonObject("lastBlaze").get("ageTicks").getAsInt());
        assertFalse(wall.describe(view, 3821, p -> 10).has("lastBlaze"));
        wall.blaze(base.east(70), 3822);
        assertFalse(wall.describe(view, 3822, p -> 0).has("lastBlaze"));
        wall.blaze(base, 3823);
        wall.reset();
        assertFalse(wall.describe(view, 3824, p -> 0).has("lastBlaze"));
    }

    @Test void followAnUnresolvedSupportOnceFromEachUsefulView() {
        var wall = new MasonryView();
        var view = new MasonryView.Profile(base, base, base, null, 1);
        var bank = feet.south(39);
        assertNull(wall.inspect(view, bank, -180, 0, 1, false));
        var target = wall.inspect(view, bank, 180, 0, 2, true);
        assertTrue(target.y > feet.getY() + 16);
        assertEquals(target, wall.inspect(view, bank, 180, 0, 3, true));
        assertNull(wall.inspect(view, bank, 180, 0, 4, false));
        for (int tick = 5; tick < 490; tick++)
            assertNull(wall.inspect(view, bank, 180, 0, tick, true));
        assertNotNull(wall.inspect(view, feet, 180, 0, 500, true));
        for (int tick = 501; tick <= 525; tick++)
            wall.inspect(view, feet, 0, 45, tick, true);
        assertFalse(wall.inspecting(), "no loop if the wall remains hidden");
        var top = base.up(21);
        var resolved = new MasonryView.Profile(base, base, top, top, 4);
        wall.reset();
        assertNull(wall.inspect(resolved, bank, 0, 0, 700, true));
    }
}
