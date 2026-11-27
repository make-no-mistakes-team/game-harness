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
