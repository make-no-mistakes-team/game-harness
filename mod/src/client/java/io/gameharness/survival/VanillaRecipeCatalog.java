package io.gameharness.survival;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import net.minecraft.block.Blocks;
import net.minecraft.item.Items;

/**
 * Dynamic catalog of all official vanilla Minecraft 1.21.4 crafting and smelting
 * recipes loaded directly from the Minecraft client/common jar resources
 * ({@code data/minecraft/recipe/*.json} and {@code data/minecraft/tags/item/*.json}).
 * Enables crafting and smelting any vanilla item without a hardcoded recipe enum.
 */
final class VanillaRecipeCatalog {

    record CraftingRecipe(
        String recipeName,
        String outputId,
        int outputCount,
        int width,
        int height,
        boolean needsTable,
        List<Set<String>> cells // size = width * height; null entries are empty slots
    ) {
        boolean canCraftFrom(Map<String, Integer> invCounts) {
            if (invCounts == null || invCounts.isEmpty()) return false;
            Map<String, Integer> remaining = new HashMap<>(invCounts);
            for (Set<String> allowed : cells) {
                if (allowed == null || allowed.isEmpty()) continue;
                String picked = pickAvailableItem(allowed, remaining);
                if (picked == null) return false;
                remaining.put(picked, remaining.get(picked) - 1);
            }
            return true;
        }
    }

    record SmeltingRecipe(
        String recipeName,
        Set<String> acceptedInputs,
        String outputId,
        int cookingTimeTicks
    ) {
        String pickInputFrom(Map<String, Integer> invCounts) {
            return pickAvailableItem(acceptedInputs, invCounts);
        }
    }

    record PlannedCraftStep(CraftingRecipe recipe, int executions, boolean isFinalTarget) {}

    private static volatile VanillaRecipeCatalog INSTANCE;

    private final Map<String, Set<String>> itemTags;
    private final Map<String, List<CraftingRecipe>> craftByOutput;
    private final List<SmeltingRecipe> smeltingRecipes;

    private VanillaRecipeCatalog(
        Map<String, Set<String>> itemTags,
        Map<String, List<CraftingRecipe>> craftByOutput,
        List<SmeltingRecipe> smeltingRecipes
    ) {
        this.itemTags = itemTags;
        this.craftByOutput = craftByOutput;
        this.smeltingRecipes = smeltingRecipes;
    }

    static VanillaRecipeCatalog get() {
        VanillaRecipeCatalog cur = INSTANCE;
        if (cur != null) return cur;
        synchronized (VanillaRecipeCatalog.class) {
            if (INSTANCE == null) {
                INSTANCE = loadFromClasspath();
            }
            return INSTANCE;
        }
    }

    int craftingRecipeCount() {
        int total = 0;
        for (var list : craftByOutput.values()) total += list.size();
        return total;
    }

    int smeltingRecipeCount() {
        return smeltingRecipes.size();
    }

    Set<String> expandTag(String tagName) {
        return itemTags.getOrDefault(stripNamespace(tagName), Set.of());
    }

    /** Resolve target aliases like "bed", "boat", "planks" or exact item ids ("ender_eye", "shield"). */
    List<String> resolveTargetIds(String rawTarget) {
        if (rawTarget == null || rawTarget.isBlank()) return List.of();
        String t = stripNamespace(rawTarget.trim().toLowerCase());
        if (craftByOutput.containsKey(t)) return List.of(t);
        List<String> matches = new ArrayList<>();
        switch (t) {
            case "planks" -> matches.addAll(expandTag("planks"));
            case "boat" -> matches.addAll(expandTag("boats"));
            case "bed" -> matches.addAll(expandTag("beds"));
            case "wool" -> matches.addAll(expandTag("wool"));
            default -> {
                for (String key : craftByOutput.keySet()) {
                    if (key.endsWith("_" + t)) matches.add(key);
                }
            }
        }
        return matches;
    }

    // The generic request is for an additional bed. Recoloring an existing bed with dye
    // changes its id but supplies no new sleeping place. Keep that option for exact colors.
    private static boolean matchesTarget(String target, CraftingRecipe recipe) {
        return !"bed".equalsIgnoreCase(stripNamespace(target.trim())) || recipe.needsTable();
    }

    /** Find a vanilla crafting recipe for `target` that can be crafted immediately from `invCounts`. */
    CraftingRecipe findCraftableRecipe(String target, Map<String, Integer> invCounts) {
        for (String outId : resolveTargetIds(target)) {
            List<CraftingRecipe> list = craftByOutput.get(outId);
            if (list == null) continue;
            // Prefer 2x2 recipes first when both exist
            CraftingRecipe best = null;
            for (CraftingRecipe r : list) {
                if (matchesTarget(target, r) && r.canCraftFrom(invCounts)) {
                    if (best == null || (!r.needsTable() && best.needsTable())) {
                        best = r;
                    }
                }
            }
            if (best != null) return best;
        }
        return null;
    }

    /**
     * Find the next immediate crafting step needed to craft `target` (resolving up to 3 levels of
     * prerequisite crafts such as logs -> planks -> sticks -> bow, or blaze_rod -> blaze_powder -> ender_eye).
     */
    PlannedCraftStep findNextCraftStep(String target, Map<String, Integer> invCounts) {
        CraftingRecipe direct = findCraftableRecipe(target, invCounts);
        if (direct != null) {
            return new PlannedCraftStep(direct, 1, true);
        }
        return resolvePrerequisite(target, invCounts, 0, new HashSet<>());
    }

    private PlannedCraftStep resolvePrerequisite(
        String target,
        Map<String, Integer> invCounts,
        int depth,
        Set<String> visiting
    ) {
        if (depth >= 3) return null;
        List<String> candidates = resolveTargetIds(target);
        for (String outId : candidates) {
            if (!visiting.add(outId)) continue;
            List<CraftingRecipe> list = craftByOutput.get(outId);
            if (list != null) {
                for (CraftingRecipe r : list) {
                    if (!matchesTarget(target, r)) continue;
                    // Find which ingredient cell is currently missing from invCounts
                    Map<String, Integer> rem = new HashMap<>(invCounts);
                    Set<String> missingCell = null;
                    for (Set<String> cell : r.cells()) {
                        if (cell == null || cell.isEmpty()) continue;
                        String pick = pickAvailableItem(cell, rem);
                        if (pick != null) {
                            rem.put(pick, rem.get(pick) - 1);
                        } else {
                            missingCell = cell;
                            break;
                        }
                    }
                    if (missingCell == null) {
                        visiting.remove(outId);
                        return new PlannedCraftStep(r, 1, depth == 0);
                    }
                    // Try crafting any item that satisfies the missing cell!
                    for (String neededItem : missingCell) {
                        if (visiting.contains(neededItem)) continue;
                        CraftingRecipe subDirect = findCraftableRecipe(neededItem, invCounts);
                        if (subDirect != null) {
                            visiting.remove(outId);
                            return new PlannedCraftStep(subDirect, 1, false);
                        }
                        PlannedCraftStep deeper = resolvePrerequisite(neededItem, invCounts, depth + 1, visiting);
                        if (deeper != null) {
                            visiting.remove(outId);
                            return deeper;
                        }
                    }
                }
            }
            visiting.remove(outId);
        }
        return null;
    }

    /** Find a vanilla smelting recipe matching either an input item id or desired output item id. */
    SmeltingRecipe findSmeltingRecipe(String inputOrOutput, Map<String, Integer> invCounts) {
        if (inputOrOutput == null || inputOrOutput.isBlank()) return null;
        String q = stripNamespace(inputOrOutput.trim().toLowerCase());
        // First match by exact input carried in inventory
        for (SmeltingRecipe sr : smeltingRecipes) {
            if (sr.acceptedInputs().contains(q) && invCounts.getOrDefault(q, 0) > 0) {
                return sr;
            }
        }
        // Next match by desired output where we carry a valid input
        for (SmeltingRecipe sr : smeltingRecipes) {
            if (sr.outputId().equals(q) && sr.pickInputFrom(invCounts) != null) {
                return sr;
            }
        }
        // Convenience aliases ("raw_meat", "food", "iron", "gold")
        if (q.equals("raw_meat") || q.equals("food") || q.equals("meat")) {
            for (String meat : List.of("beef", "porkchop", "mutton", "chicken", "rabbit", "cod", "salmon")) {
                if (invCounts.getOrDefault(meat, 0) > 0) {
                    SmeltingRecipe sr = findSmeltingRecipe(meat, invCounts);
                    if (sr != null) return sr;
                }
            }
        } else if (q.equals("iron")) {
            return findSmeltingRecipe("raw_iron", invCounts);
        } else if (q.equals("gold")) {
            return findSmeltingRecipe("raw_gold", invCounts);
        }
        return null;
    }

    String smeltOutputFor(String inputId) {
        if (inputId == null) return null;
        String q = stripNamespace(inputId.trim().toLowerCase());
        for (SmeltingRecipe sr : smeltingRecipes) {
            if (sr.acceptedInputs().contains(q)) return sr.outputId();
        }
        return null;
    }

    Set<String> smeltInputsFor(String outputId) {
        Set<String> inputs = new HashSet<>();
        for (SmeltingRecipe recipe : smeltingRecipes) {
            if (recipe.outputId().equals(outputId)) inputs.addAll(recipe.acceptedInputs());
        }
        return inputs;
    }

    static String pickAvailableItem(Set<String> allowed, Map<String, Integer> invCounts) {
        if (allowed == null || invCounts == null) return null;
        String best = null;
        int bestCount = 0;
        for (String id : allowed) {
            int c = invCounts.getOrDefault(id, 0);
            if (c > bestCount) {
                bestCount = c;
                best = id;
            }
        }
        return best;
    }

    static String stripNamespace(String id) {
        if (id == null) return "";
        String s = id.startsWith("#") ? id.substring(1) : id;
        return s.startsWith("minecraft:") ? s.substring("minecraft:".length()) : s;
    }

    // ===================== LOADING FROM MINECRAFT JAR =====================

    private static VanillaRecipeCatalog loadFromClasspath() {
        Map<String, List<String>> rawTags = new HashMap<>();
        List<JsonObject> rawRecipes = new ArrayList<>();
        List<String> rawRecipeNames = new ArrayList<>();

        Set<Path> jars = new LinkedHashSet<>();
        addCodeSource(jars, Items.class);
        addCodeSource(jars, Blocks.class);

        for (Path jarPath : jars) {
            if (Files.isRegularFile(jarPath)) {
                readFromZip(jarPath, rawTags, rawRecipes, rawRecipeNames);
            } else if (Files.isDirectory(jarPath)) {
                readFromDir(jarPath, rawTags, rawRecipes, rawRecipeNames);
            }
        }

        // Resolve nested item tags (e.g. #wooden_tool_materials -> #planks -> oak_planks, ...)
        Map<String, Set<String>> resolvedTags = new HashMap<>();
        for (String tag : rawTags.keySet()) {
            resolvedTags.put(tag, resolveTagRecursive(tag, rawTags, new HashSet<>()));
        }

        Map<String, List<CraftingRecipe>> craftByOutput = new LinkedHashMap<>();
        List<SmeltingRecipe> smelting = new ArrayList<>();

        for (int i = 0; i < rawRecipes.size(); i++) {
            JsonObject obj = rawRecipes.get(i);
            String name = rawRecipeNames.get(i);
            String type = obj.has("type") ? stripNamespace(obj.get("type").getAsString()) : "";
            try {
                if (type.equals("crafting_shaped")) {
                    CraftingRecipe r = parseShaped(name, obj, resolvedTags);
                    if (r != null) {
                        craftByOutput.computeIfAbsent(r.outputId(), k -> new ArrayList<>()).add(r);
                    }
                } else if (type.equals("crafting_shapeless")) {
                    CraftingRecipe r = parseShapeless(name, obj, resolvedTags);
                    if (r != null) {
                        craftByOutput.computeIfAbsent(r.outputId(), k -> new ArrayList<>()).add(r);
                    }
                } else if (type.equals("smelting")) {
                    SmeltingRecipe sr = parseSmelting(name, obj, resolvedTags);
                    if (sr != null) {
                        smelting.add(sr);
                    }
                }
            } catch (Exception ignored) {
                // Skip malformed or special custom recipes cleanly
            }
        }

        return new VanillaRecipeCatalog(resolvedTags, craftByOutput, smelting);
    }

    private static void addCodeSource(Set<Path> out, Class<?> cls) {
        try {
            var src = cls.getProtectionDomain().getCodeSource();
            if (src != null && src.getLocation() != null) {
                URI uri = src.getLocation().toURI();
                if ("file".equals(uri.getScheme())) {
                    out.add(Path.of(uri));
                }
            }
        } catch (Exception ignored) {}
    }

    private static void readFromZip(
        Path jarPath,
        Map<String, List<String>> rawTags,
        List<JsonObject> rawRecipes,
        List<String> rawRecipeNames
    ) {
        try (ZipFile zip = new ZipFile(jarPath.toFile())) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                if (e.isDirectory()) continue;
                String name = e.getName();
                if (name.startsWith("data/minecraft/tags/item/") && name.endsWith(".json")) {
                    String tagName = name.substring("data/minecraft/tags/item/".length(), name.length() - 5);
                    try (var reader = new InputStreamReader(zip.getInputStream(e), StandardCharsets.UTF_8)) {
                        JsonObject obj = JsonParser.parseReader(reader).getAsJsonObject();
                        rawTags.put(tagName, parseTagValues(obj));
                    } catch (Exception ignored) {}
                } else if (name.startsWith("data/minecraft/recipe/") && name.endsWith(".json")) {
                    String recipeName = name.substring("data/minecraft/recipe/".length(), name.length() - 5);
                    try (var reader = new InputStreamReader(zip.getInputStream(e), StandardCharsets.UTF_8)) {
                        JsonElement el = JsonParser.parseReader(reader);
                        if (el.isJsonObject()) {
                            rawRecipes.add(el.getAsJsonObject());
                            rawRecipeNames.add(recipeName);
                        }
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}
    }

    private static void readFromDir(
        Path root,
        Map<String, List<String>> rawTags,
        List<JsonObject> rawRecipes,
        List<String> rawRecipeNames
    ) {
        Path tagsDir = root.resolve("data/minecraft/tags/item");
        if (Files.isDirectory(tagsDir)) {
            try (var stream = Files.walk(tagsDir)) {
                stream.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".json")).forEach(p -> {
                    String rel = tagsDir.relativize(p).toString().replace('\\', '/');
                    String tagName = rel.substring(0, rel.length() - 5);
                    try {
                        JsonObject obj = JsonParser.parseString(Files.readString(p)).getAsJsonObject();
                        rawTags.put(tagName, parseTagValues(obj));
                    } catch (Exception ignored) {}
                });
            } catch (Exception ignored) {}
        }
        Path recDir = root.resolve("data/minecraft/recipe");
        if (Files.isDirectory(recDir)) {
            try (var stream = Files.walk(recDir)) {
                stream.filter(p -> Files.isRegularFile(p) && p.toString().endsWith(".json")).forEach(p -> {
                    String rel = recDir.relativize(p).toString().replace('\\', '/');
                    String recName = rel.substring(0, rel.length() - 5);
                    try {
                        JsonElement el = JsonParser.parseString(Files.readString(p));
                        if (el.isJsonObject()) {
                            rawRecipes.add(el.getAsJsonObject());
                            rawRecipeNames.add(recName);
                        }
                    } catch (Exception ignored) {}
                });
            } catch (Exception ignored) {}
        }
    }

    private static List<String> parseTagValues(JsonObject obj) {
        List<String> vals = new ArrayList<>();
        if (!obj.has("values") || !obj.get("values").isJsonArray()) return vals;
        for (JsonElement el : obj.getAsJsonArray("values")) {
            if (el.isJsonPrimitive()) {
                vals.add(el.getAsString());
            } else if (el.isJsonObject() && el.getAsJsonObject().has("id")) {
                vals.add(el.getAsJsonObject().get("id").getAsString());
            }
        }
        return vals;
    }

    private static Set<String> resolveTagRecursive(String tag, Map<String, List<String>> rawTags, Set<String> seen) {
        if (!seen.add(tag)) return Set.of();
        Set<String> out = new LinkedHashSet<>();
        for (String v : rawTags.getOrDefault(tag, List.of())) {
            if (v.startsWith("#")) {
                out.addAll(resolveTagRecursive(stripNamespace(v), rawTags, seen));
            } else {
                out.add(stripNamespace(v));
            }
        }
        return Collections.unmodifiableSet(out);
    }

    private static Set<String> parseIngredient(JsonElement el, Map<String, Set<String>> tags) {
        if (el == null || el.isJsonNull()) return Set.of();
        Set<String> out = new LinkedHashSet<>();
        if (el.isJsonPrimitive()) {
            String s = el.getAsString();
            if (s.startsWith("#")) {
                out.addAll(tags.getOrDefault(stripNamespace(s), Set.of()));
            } else {
                out.add(stripNamespace(s));
            }
        } else if (el.isJsonArray()) {
            for (JsonElement sub : el.getAsJsonArray()) {
                out.addAll(parseIngredient(sub, tags));
            }
        } else if (el.isJsonObject()) {
            JsonObject o = el.getAsJsonObject();
            if (o.has("item")) out.add(stripNamespace(o.get("item").getAsString()));
            if (o.has("tag")) out.addAll(tags.getOrDefault(stripNamespace(o.get("tag").getAsString()), Set.of()));
        }
        return out.isEmpty() ? Set.of() : Collections.unmodifiableSet(out);
    }

    private static CraftingRecipe parseShaped(String name, JsonObject obj, Map<String, Set<String>> tags) {
        if (!obj.has("pattern") || !obj.has("key") || !obj.has("result")) return null;
        JsonArray pat = obj.getAsJsonArray("pattern");
        JsonObject key = obj.getAsJsonObject("key");
        JsonObject res = obj.getAsJsonObject("result");
        if (!res.has("id") || pat.isEmpty()) return null;

        String outId = stripNamespace(res.get("id").getAsString());
        int outCount = res.has("count") ? res.get("count").getAsInt() : 1;
        int height = pat.size();
        int width = 0;
        List<String> rows = new ArrayList<>(height);
        for (JsonElement e : pat) {
            String row = e.getAsString();
            rows.add(row);
            width = Math.max(width, row.length());
        }
        if (width <= 0 || width > 3 || height > 3) return null;

        List<Set<String>> cells = new ArrayList<>(width * height);
        for (int r = 0; r < height; r++) {
            String row = rows.get(r);
            for (int c = 0; c < width; c++) {
                char ch = c < row.length() ? row.charAt(c) : ' ';
                if (ch == ' ') {
                    cells.add(null);
                } else {
                    Set<String> allowed = parseIngredient(key.get(String.valueOf(ch)), tags);
                    if (allowed.isEmpty()) return null;
                    cells.add(allowed);
                }
            }
        }
        return new CraftingRecipe(name, outId, outCount, width, height, width > 2 || height > 2, cells);
    }

    private static CraftingRecipe parseShapeless(String name, JsonObject obj, Map<String, Set<String>> tags) {
        if (!obj.has("ingredients") || !obj.has("result")) return null;
        JsonArray ings = obj.getAsJsonArray("ingredients");
        JsonObject res = obj.getAsJsonObject("result");
        if (!res.has("id") || ings.isEmpty() || ings.size() > 9) return null;

        String outId = stripNamespace(res.get("id").getAsString());
        int outCount = res.has("count") ? res.get("count").getAsInt() : 1;
        boolean needsTable = ings.size() > 4;
        int width = needsTable ? 3 : Math.min(2, ings.size());
        int height = (ings.size() + width - 1) / width;

        List<Set<String>> cells = new ArrayList<>(width * height);
        for (int i = 0; i < width * height; i++) {
            if (i < ings.size()) {
                Set<String> allowed = parseIngredient(ings.get(i), tags);
                if (allowed.isEmpty()) return null;
                cells.add(allowed);
            } else {
                cells.add(null);
            }
        }
        return new CraftingRecipe(name, outId, outCount, width, height, needsTable, cells);
    }

    private static SmeltingRecipe parseSmelting(String name, JsonObject obj, Map<String, Set<String>> tags) {
        if (!obj.has("ingredient") || !obj.has("result")) return null;
        Set<String> inputs = parseIngredient(obj.get("ingredient"), tags);
        JsonElement resEl = obj.get("result");
        String outId = resEl.isJsonObject() && resEl.getAsJsonObject().has("id")
            ? stripNamespace(resEl.getAsJsonObject().get("id").getAsString())
            : (resEl.isJsonPrimitive() ? stripNamespace(resEl.getAsString()) : "");
        if (inputs.isEmpty() || outId.isEmpty()) return null;
        int cookTime = obj.has("cookingtime") ? obj.get("cookingtime").getAsInt() : 200;
        return new SmeltingRecipe(name, inputs, outId, cookTime);
    }
}
