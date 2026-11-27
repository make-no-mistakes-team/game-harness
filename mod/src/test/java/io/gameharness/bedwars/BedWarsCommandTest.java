package io.gameharness.bedwars;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class BedWarsCommandTest {
    private JsonObject input() {
        return JsonParser.parseString("""
            {"match_id":"match-one","slot_id":"red","sequence":1,"life_id":3,"client_boot_id":"boot-one",
             "expires_at":1500,"kind":"input","ticks":10,"yaw_delta":45,"forward":true}
            """).getAsJsonObject();
    }

    @Test void inputRetainsExplicitFiniteControl() {
        BedWarsCommand command = BedWarsCommand.parse(input(), "match-one", "red", "boot-one", 1000);
        assertEquals(10, command.ticks());
        assertEquals(45, command.yawDelta());
        assertTrue(command.forward());
        assertFalse(command.attack());
        assertEquals(3, command.lifeId());
    }

    @Test void otherPlayersAndExpiredCommandsAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> BedWarsCommand.parse(input(), "match-two", "red", "boot-one", 1000));
        assertThrows(IllegalArgumentException.class, () -> BedWarsCommand.parse(input(), "match-one", "blue", "boot-one", 1000));
        assertThrows(IllegalArgumentException.class, () -> BedWarsCommand.parse(input(), "match-one", "red", "boot-one", 1500));
        assertThrows(IllegalArgumentException.class, () -> BedWarsCommand.parse(input(), "match-one", "red", "old-boot", 1000));
    }

    @Test void longBridgeActionRequiresABoundedHorizontalDirection() {
        JsonObject command = input();
        command.addProperty("expires_at", 86_000);
        assertThrows(IllegalArgumentException.class, () -> BedWarsCommand.parse(command, "match-one", "red", "boot-one", 1000));
        command.remove("ticks");
        command.remove("yaw_delta");
        command.remove("forward");
        command.addProperty("kind", "bridge");
        command.addProperty("direction", "up");
        command.addProperty("blocks", 15);
        assertThrows(IllegalArgumentException.class, () -> BedWarsCommand.parse(command, "match-one", "red", "boot-one", 1000));
        command.addProperty("direction", "north");
        assertEquals("north", BedWarsCommand.parse(command, "match-one", "red", "boot-one", 1000).direction().asString());
        command.addProperty("blocks", 33);
        assertThrows(IllegalArgumentException.class, () -> BedWarsCommand.parse(command, "match-one", "red", "boot-one", 1000));
        command.addProperty("blocks", 15);
        command.addProperty("expires_at", 91_001);
        assertThrows(IllegalArgumentException.class, () -> BedWarsCommand.parse(command, "match-one", "red", "boot-one", 1000));
    }

    @Test void combatAndRaidCommandsRequireTheirOwnTarget() {
        JsonObject command = input();
        command.addProperty("kind", "fight");
        assertThrows(IllegalArgumentException.class, () -> BedWarsCommand.parse(command, "match-one", "red", "boot-one", 1000));
        command.addProperty("opponent", "BedWarsBlue");
        assertEquals("BedWarsBlue", BedWarsCommand.parse(command, "match-one", "red", "boot-one", 1000).opponent());
        command.addProperty("kind", "break_bed");
        command.addProperty("x", -26);
        command.addProperty("y", 81);
        command.addProperty("z", -2);
        assertThrows(IllegalArgumentException.class, () -> BedWarsCommand.parse(command, "match-one", "red", "boot-one", 1000));
        command.remove("opponent");
        assertEquals(-26, BedWarsCommand.parse(command, "match-one", "red", "boot-one", 1000).bed().getX());
    }

    @Test void unboundedOrCoercedControlsAreRefused() {
        JsonObject input = input();
        input.addProperty("ticks", 1000);
        assertThrows(IllegalArgumentException.class, () -> BedWarsCommand.parse(input, "match-one", "red", "boot-one", 1000));
        input.addProperty("ticks", 10);
        input.addProperty("attack", "true");
        assertThrows(IllegalArgumentException.class, () -> BedWarsCommand.parse(input, "match-one", "red", "boot-one", 1000));
        input.remove("attack");
        input.addProperty("sequence", 1.5);
        assertThrows(IllegalArgumentException.class, () -> BedWarsCommand.parse(input, "match-one", "red", "boot-one", 1000));
    }
}
