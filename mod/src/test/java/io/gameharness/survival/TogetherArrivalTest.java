package io.gameharness.survival;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.UUID;
import net.minecraft.util.Uuids;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class TogetherArrivalTest {
    @Test void onlyTheNamedLocalGuestCanUseTheInvitation() throws Exception {
        var local = new InetSocketAddress(InetAddress.getLoopbackAddress(), 50000);
        var other = new InetSocketAddress(InetAddress.getByAddress(new byte[]{(byte)192,0,2,1}), 50000);
        UUID id = Uuids.getOfflinePlayerUuid("HarnessAgent");
        assertTrue(TogetherArrival.guest("HarnessAgent", id, local));
        assertFalse(TogetherArrival.guest("HarnessAgent", id, other));
        assertFalse(TogetherArrival.guest("HarnessAgent", UUID.randomUUID(), local));
        assertFalse(TogetherArrival.guest("HostOne", id, local));
        assertFalse(TogetherArrival.guest("HarnessAgent", id, null));
    }

    @Test void rejoiningFromTheMineUsesTheCurrentHostLocationAndFacing() {
        Vec3d host = new Vec3d(67.428, 65, 16.262);
        assertEquals(new BlockPos(67, 65, 18), TogetherArrival.choose(host, 0, pos -> true));
        assertEquals(new BlockPos(65, 65, 16), TogetherArrival.choose(host, 90, pos -> true));
        assertEquals(new BlockPos(-11, 72, -21), TogetherArrival.choose(new Vec3d(-10.5, 72, -18.5), 180, pos -> true));
    }

    @Test void aBlockedLandingFallsBackToAReachableStepAndNeverForcesAnUnsafeSpawn() {
        Vec3d host = new Vec3d(.5, 62, .5);
        var step = new BlockPos(-1, 63, 0);
        assertEquals(step, TogetherArrival.choose(host, 0, step::equals));
        assertNull(TogetherArrival.choose(host, 0, pos -> false));
        assertNull(TogetherArrival.choose(host, 0, pos -> pos.getX() == 0 && pos.getZ() == 0));
        assertNull(TogetherArrival.choose(host, 0, pos -> pos.getY() < 60 || pos.getZ() > 3));
    }
}
