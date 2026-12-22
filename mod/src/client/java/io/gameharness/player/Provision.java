package io.gameharness.player;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Solve one inventory shortfall, reserving all shared inputs before proposing
 * a click. A proposed result is never credited to actual inventory. Replan
 * against the next settled scene after each batch, pickup or table placement.
 */
public final class Provision {
    public record Need(String action, String subject, int count, String reason) {}
    record Recipe(String result, int yield, int width, List<String> cells) {
        boolean table() { return width > 2 || cells.size() > width * 2; }
        List<String> grid(int side) {
            if (width > side || cells.size() > width * side) throw new IllegalArgumentException("Grid too small");
            var out = new ArrayList<String>(side * side);
            for (int i = 0; i < side * side; i++) {
                int index = i / side * width + i % side;
                out.add(i % side < width && index < cells.size() ? cells.get(index) : "");
            }
            return List.copyOf(out);
        }
    }

    private static final Map<String,Recipe> RECIPES = new LinkedHashMap<>();
    private static void add(String item, int yield, String shape, String... materials) {
        int width = shape.contains("/") ? shape.indexOf('/') : shape.length();
        var cells = new ArrayList<String>();
        for (char c : shape.toCharArray()) if (c != '/') cells.add(c == '.' ? "" : materials[c - 'a']);
        RECIPES.put(item, new Recipe(item,yield,width,List.copyOf(cells)));
    }

    static {
        for (var wood : List.of("oak","spruce","birch","jungle","acacia","dark_oak","cherry","mangrove",
                "pale_oak","crimson","warped")) {
            add(wood+"_planks",4,"a",wood+"_timber");
        }
        add("stick",4,"a/a","planks");
        add("crafting_table",1,"aa/aa","planks");
        add("furnace",1,"aaa/a.a/aaa","stone");
        add("chest",1,"aaa/a.a/aaa","planks");
        add("shield",1,"aba/aaa/.a.","planks","iron_ingot");
        add("bucket",1,"a.a/.a.","iron_ingot");
        add("flint_and_steel",1,"ab","iron_ingot","flint");
        add("blaze_powder",2,"a","blaze_rod");
        add("ender_eye",1,"ab","blaze_powder","ender_pearl");
        add("torch",4,"a/b","coal","stick");
        add("arrow",4,"a/b/c","flint","stick","feather");
        add("bow",1,".ab/a.b/.ab","stick","string");
        for (var material : List.of("wooden","stone","iron","diamond","golden")) {
            var input = switch (material) {
                case "wooden" -> "planks";
                case "golden" -> "gold_ingot";
                case "iron" -> "iron_ingot";
                default -> material;
            };
            add(material+"_pickaxe",1,"aaa/.b./.b.",input,"stick");
            add(material+"_axe",1,"aa/ab/.b",input,"stick");
            add(material+"_sword",1,"a/a/b",input,"stick");
            add(material+"_shovel",1,"a/b/b",input,"stick");
            if (material.equals("wooden") || material.equals("stone")) continue;
            add(material+"_helmet",1,"aaa/a.a",input);
            add(material+"_chestplate",1,"a.a/aaa/aaa",input);
            add(material+"_leggings",1,"aaa/a.a/a.a",input);
            add(material+"_boots",1,"a.a/a.a",input);
        }
    }

    static Recipe recipe(String item) { return RECIPES.get(item); }
    public static boolean requiresTable(String item) {
        var recipe = recipe(item);
        return recipe != null && recipe.table();
    }

    private static String boards(String id) {
        String normal = id.startsWith("stripped_") ? id.substring(9) : id;
        for (String end : List.of("_log","_wood","_stem","_hyphae")) if (normal.endsWith(end)) {
            String result = normal.substring(0,normal.length()-end.length())+"_planks";
            if (RECIPES.containsKey(result)) return result;
        }
        return "";
    }

    public static boolean matches(String material, String id) {
        if (id.isEmpty()) return false;
        if (material.endsWith("_timber")) return boards(id).equals(material.substring(0,material.length()-7)+"_planks");
        return switch (material) {
            case "logs" -> !boards(id).isEmpty();
            case "planks" -> id.endsWith("_planks");
            case "stone" -> id.equals("cobblestone") || id.equals("cobbled_deepslate") || id.equals("blackstone");
            default -> id.equals(material);
        };
    }

    public static int stock(Scene scene, String item) {
        int n = 0;
        for (var entry : scene.inventory().entrySet()) if (matches(item,entry.getKey())) n += entry.getValue();
        return n;
    }

    // Spend concrete unprotected stacks only. An abstract reserve covers
    // concrete reserves already protected in that family.
    static Map<String,Integer> spendable(Scene scene, Policy policy) {
        var free = new TreeMap<String,Integer>();
        scene.inventory().forEach((item,n) -> free.put(item, policy.spare(scene,item)));
        for (String family : List.of("logs","planks","stone")) {
            int reserve = policy.reserve().getOrDefault(family,0);
            if (reserve <= 0) continue;
            int extra = 0;
            for (var e : free.entrySet()) if (matches(family,e.getKey())) extra += e.getValue();
            extra -= Math.max(0,stock(scene,family)-reserve);
            if (extra > 0) take(free,family,extra);
        }
        return free;
    }

    private static int take(Map<String,Integer> free, String material, int count) {
        for (var e : free.entrySet()) if (e.getValue()>0 && matches(material,e.getKey())) {
            int n = Math.min(e.getValue(),count);
            e.setValue(e.getValue()-n);
            if ((count-=n)==0) return 0;
        }
        return count;
    }

    private final Scene scene;
    private final Policy policy;
    private final Map<String,Integer> free;
    private final boolean table;
    private Need next;

    private Provision(Scene scene, Policy policy, boolean knownTable) {
        this.scene = scene;
        this.policy = policy;
        this.free = spendable(scene,policy);
        this.table = knownTable;
    }

    public static Need forStock(Scene scene, Policy policy, String item, int count) {
        return forStock(scene,policy,item,count,scene.observations().stream()
            .anyMatch(o -> o.block().id().equals("crafting_table") && scene.eye().distance(o.cell().center()) <= 4));
    }

    public static Need forStock(Scene scene, Policy policy, String item, int count, boolean knownTable) {
        if (item == null || item.isBlank() || count < 1 || count > 4096)
            return new Need("blocked",item,0,"invalid stock target");
        int missing = count - stock(scene,item);
        if (missing <= 0) return new Need("ready",item,count,"stock confirmed");
        var plan = new Provision(scene,policy,knownTable);
        plan.produce(item,missing);
        return plan.next;
    }

    private void choose(String action,String item,int count,String reason) {
        if (next == null) next = new Need(action,item,count,reason);
    }

    private void produce(String item,int missing) {
        if (item.equals("planks")) {
            for (var entry : free.entrySet()) {
                String boards = boards(entry.getKey());
                if (entry.getValue()>0 && !boards.isEmpty()) {
                    if (!policy.permits("craft")) choose("blocked",item,0,"crafting forbidden");
                    else choose("craft",boards,1,"convert available timber");
                    return;
                }
            }
            item = "logs";
            missing = (missing+3)/4;
        }
        if (item.endsWith("_timber")) item = item.substring(0,item.length()-7)
            + (item.equals("warped_timber") || item.equals("crimson_timber") ? "_stem" : "_log");
        Recipe recipe = recipe(item);
        if (recipe == null) {
            if (item.equals("iron_ingot") || item.equals("gold_ingot")) {
                String ore = item.equals("iron_ingot") ? "raw_iron" : "raw_gold";
                int demand=Math.min(8,missing);
                int shortfall=demand-free.getOrDefault(ore,0);
                if (policy.permits("smelt") && shortfall<=0)
                    choose("smelt",item,stock(scene,item)+demand,"process available "+ore);
                else if (policy.permits("smelt")) choose("stock",ore,stock(scene,ore)+shortfall,"source for "+item);
            }
            choose("stock",item,stock(scene,item)+missing,"missing material");
            return;
        }
        if (!policy.permits("craft")) {
            choose("blocked",item,0,"crafting forbidden");
            return;
        }
        // Quote one physical craft. A table must be paid for just once.
        // Price it before the ingredients, but deploy only when they are ready.
        if (recipe.table() && !table && free.getOrDefault("crafting_table",0)==0) {
            if (!policy.permits("build") || !policy.permits("place")) choose("blocked",item,0,"need a reachable table");
            else produce("crafting_table",1);
            return;
        }
        var requirements = new LinkedHashMap<String,Integer>();
        for (var material : recipe.cells) if (!material.isEmpty()) requirements.merge(material,1,Integer::sum);
        // Intermediate inputs use the remaining stock after siblings have been reserved.
        var deficits = new LinkedHashMap<String,Integer>();
        requirements.forEach((material,n) -> {
            int shortage = take(free,material,n);
            if (shortage>0) deficits.put(material,shortage);
        });
        if (!deficits.isEmpty()) {
            var first = deficits.entrySet().iterator().next();
            produce(first.getKey(),first.getValue());
            return;
        }
        if (recipe.table() && !table) {
            if (!policy.permits("build") || !policy.permits("place")) choose("blocked",item,0,"need a reachable table");
            else choose("table","crafting_table",1,"place table for "+item);
        } else choose("craft",item,1,"ingredients and workspace available");
    }
}
