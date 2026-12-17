package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import net.minecraft.util.math.Vec3d;

/** A proposal names skills and witnessed references. It never contains executable input. */
record CoPilotPlan(String intent, List<Step> steps, String message) {
    private static final Set<String> ACTIONS = Set.of("survey", "inspect", "guide", "mine", "clear", "collect", "craft",
        "smelt", "equip", "place", "interact", "eat", "defend", "hunt", "use", "wait");

    record Step(String action, String target, String ref, int count) {
        Step {
            if (!ACTIONS.contains(action) || !target.matches("[a-z0-9_:.-]{0,96}") ||
                !ref.matches("[A-Za-z0-9_.:-]{0,96}") || count < 1 || count > 64 ||
                (action.equals("guide") || action.equals("inspect") || action.equals("clear")) && ref.isEmpty())
                throw new IllegalArgumentException("Invalid mouse task");
            if (target.startsWith("minecraft:")) target = target.substring(10);
            if (count != 1 && !Set.of("mine", "collect", "craft", "smelt").contains(action))
                throw new IllegalArgumentException("Only resource and production tasks accept a quantity");
            if (!ref.isEmpty() && Set.of("place", "equip", "eat", "wait", "use").contains(action))
                throw new IllegalArgumentException("This skill selects a nearby target, not an arbitrary reference");
        }

        boolean canContinueIn(String screen) {
            return switch (screen) {
                case "inventory" -> action.equals("craft") || action.equals("equip");
                case "crafting_table" -> action.equals("craft");
                case "furnace" -> action.equals("smelt");
                default -> false;
            };
        }

        boolean gui() { return action.equals("craft") || action.equals("smelt") || action.equals("equip"); }
        boolean view() { return action.equals("guide") || action.equals("inspect") || action.equals("survey"); }
        String label() { return action + " " + target + (ref.isEmpty() ? "" : " @" + ref) + " x" + count; }
    }

    CoPilotPlan {
        steps = List.copyOf(steps);
        if (intent.isBlank() || intent.length() > 160 || steps.isEmpty() || steps.size() > 4 ||
                message.length() > 240 || message.stripLeading().startsWith("/") ||
                (intent + message).codePoints().anyMatch(c -> c == 167 || Character.isISOControl(c) || Character.getType(c) == Character.FORMAT))
            throw new IllegalArgumentException("Invalid proposal");
    }

    static CoPilotPlan parse(JsonObject result, Set<String> witnessed) {
        var steps = new ArrayList<Step>();
        for (var entry : result.getAsJsonArray("steps")) {
            var raw = entry.getAsJsonObject();
            var step = new Step(raw.get("action").getAsString(), raw.get("target").getAsString(),
                raw.get("ref").getAsString(), raw.get("count").getAsBigDecimal().intValueExact());
            if (!step.ref.isEmpty() && !witnessed.contains(step.ref)) throw new IllegalArgumentException("Unknown landmark");
            if (step.action.equals("clear") && (!steps.isEmpty() || step.target.isEmpty()))
                throw new IllegalArgumentException("Only a current observation can authorize clearing");
            steps.add(step);
        }
        return new CoPilotPlan(result.get("intent").getAsString(), steps, result.get("message").getAsString().strip());
    }

    /** An old route may still be useful, but a left/right hint ages as soon as the player turns. */
    record Basis(int tick, int revision, String screen, Vec3d feet, float yaw, String held, Set<String> witnessed) {
        boolean current(int now, int actualRevision, String actualScreen) {
            return revision == actualRevision && screen.equals(actualScreen) && now >= tick && now - tick < 500;
        }

        boolean supportsSpeech(Vec3d currentFeet, float currentYaw, String currentHeld) {
            return feet.squaredDistanceTo(currentFeet) < 36 && held.equals(currentHeld)
                && Math.abs(CoPilotMotion.difference(yaw, currentYaw)) < 32;
        }
    }
}
