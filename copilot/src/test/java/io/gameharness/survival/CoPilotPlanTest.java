package io.gameharness.survival;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import net.minecraft.util.math.Vec3d;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

final class CoPilotPlanTest {
    @Test
    void theModelCanChooseDifferentSkillsWithoutAPickaxeStage() {
        var proposal = JsonParser.parseString("""
            {"intent":"make camp","steps":[{"action":"guide","target":"clearing","ref":"l9","count":1},
              {"action":"craft","target":"chest","ref":"","count":1}],"message":""}
            """).getAsJsonObject();
        var plan = CoPilotPlan.parse(proposal, Set.of("l9"));
        assertEquals(2, plan.steps().size());
        assertTrue(plan.steps().getFirst().view());
        assertTrue(plan.steps().getLast().gui());
        assertThrows(IllegalArgumentException.class, () -> CoPilotPlan.parse(proposal, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> new CoPilotPlan.Step("press", "w", "", 1));
        assertThrows(IllegalArgumentException.class, () -> new CoPilotPlan.Step("guide", "", "", 1));
        assertThrows(IllegalArgumentException.class, () -> new CoPilotPlan.Step("mine", "logs", "", 65));
        assertThrows(IllegalArgumentException.class, () -> new CoPilotPlan("goal", plan.steps(), "/stop"));
    }

    @Test
    void continuingInAnOpenWorkspaceRequiresTheRightMouseSkill() {
        var craft = new CoPilotPlan.Step("craft", "stick", "", 4);
        var cook = new CoPilotPlan.Step("smelt", "raw_iron", "", 3);
        var equip = new CoPilotPlan.Step("equip", "bread", "", 1);
        assertTrue(craft.canContinueIn("inventory"));
        assertTrue(craft.canContinueIn("crafting_table"));
        assertFalse(craft.canContinueIn("furnace"));
        assertTrue(cook.canContinueIn("furnace"));
        assertFalse(cook.canContinueIn("inventory"));
        assertTrue(equip.canContinueIn("inventory"));
        assertFalse(equip.canContinueIn("crafting_table"));
        assertFalse(new CoPilotPlan.Step("place", "dirt", "", 1).canContinueIn("inventory"));
    }

    @Test
    void clearingCannotFollowAStalePlanOrMatchAnEntireResourceCategory() {
        var proposal = JsonParser.parseString("""
            {"intent":"clear a sightline","steps":[{"action":"clear","target":"dirt","ref":"l9","count":1}],"message":""}
            """).getAsJsonObject();
        assertEquals("l9", CoPilotPlan.parse(proposal, Set.of("l9")).steps().getFirst().ref());
        var steps = proposal.getAsJsonArray("steps");
        steps.add(steps.get(0).deepCopy());
        assertThrows(IllegalArgumentException.class, () -> CoPilotPlan.parse(proposal, Set.of("l9")));
        assertThrows(IllegalArgumentException.class, () -> new CoPilotPlan.Step("clear", "logs", "", 1));
        assertThrows(IllegalArgumentException.class, () -> new CoPilotPlan.Step("clear", "dirt", "l9", 2));
    }

    @Test
    void delayedDirectionsExpireOnMovementScreenChangesAndHandback() {
        var basis = new CoPilotPlan.Basis(100, 1, "world", Vec3d.ZERO, 175, "stick", Set.of());
        assertTrue(basis.current(125, 1, "world"));
        assertTrue(basis.supportsSpeech(Vec3d.ZERO, -175, "stick"));
        assertFalse(basis.current(125, 2, "world"));
        assertFalse(basis.current(125, 1, "inventory"));
        assertFalse(basis.current(700, 1, "world"));
        assertFalse(basis.supportsSpeech(new Vec3d(20, 0, 0), 175, "stick"));
        assertFalse(basis.supportsSpeech(Vec3d.ZERO, 90, "stick"));
        assertFalse(basis.supportsSpeech(Vec3d.ZERO, 175, "torch"));
    }

    @Test
    void dialogueDoesNotRepeatOnHandbackOrRewordTheSameRequest() {
        var channel = new CoPilotDialogue();
        var steps = List.of(new CoPilotPlan.Step("craft", "boat", "", 1));
        var original = new CoPilotPlan("craft", steps, "A");
        assertTrue(channel.offer(original, "need_inventory", "world", 1));
        channel.hide();
        assertEquals("", channel.banner(2, "world"));
        assertFalse(channel.offer(original, "idle", "world", 120));
        assertFalse(channel.offer(new CoPilotPlan("craft", steps, "B"), "need_inventory", "world", 130));
        assertTrue(channel.offer(new CoPilotPlan("craft", steps, "C"), "need_close", "inventory", 140));
        assertEquals("C", channel.banner(141, "inventory"));
        assertEquals("", channel.banner(142, "world"));
        assertFalse(channel.offer(new CoPilotPlan("craft", steps, ""), "idle", "world", 900));
    }

    @Test
    void waitingAndLongApproachesPreserveTheLandmarkButLeavingReleasesIt() {
        var route = new CoPilotProgress();
        for (int tick = 0; tick <= 400; tick++) assertFalse(route.abandoned("l1", 60 - tick * .1, tick, true));
        assertFalse(route.abandoned("l1", 20, 600, false));
        assertFalse(route.abandoned("l1", 25, 610, true));
        assertTrue(route.abandoned("l1", 29, 635, true));
        assertFalse(route.abandoned("l2", 40, 636, true));
    }

    @Test
    void aFreshLaunchNeverReopensAnEarlierSave(@TempDir Path saves) throws IOException {
        var first = saves.resolve(FreshWorld.reserveName(saves));
        Files.writeString(first.resolve("level.dat"), "untouched");
        var next = saves.resolve(FreshWorld.reserveName(saves));
        assertNotEquals(first, next);
        assertTrue(Files.isDirectory(next));
        assertEquals("untouched", Files.readString(first.resolve("level.dat")));
    }
}
