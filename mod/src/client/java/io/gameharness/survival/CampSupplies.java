package io.gameharness.survival;

/** A recovery kit is a top-up, not a fresh allowance on every chest visit. */
final class CampSupplies {
    private enum Kind {
        PICK(1, 1), AXE(1, 1), SWORD(1, 1), FOOD(3, 4), WOOD(8, 8), BLOCK(16, 16);

        final int target;
        final int keep;

        Kind(int target, int keep) {
            this.target = target;
            this.keep = keep;
        }
    }

    private static final class Stock {
        int carried;
        int cached;
        int bestTool = -1;
        int bestQuality;
    }

    private final Stock[] stocks = new Stock[Kind.values().length];

    private static Kind kind(String id) {
        if (id.endsWith("_pickaxe")) return Kind.PICK;
        if (id.endsWith("_axe")) return Kind.AXE;
        if (id.endsWith("_sword")) return Kind.SWORD;
        if (id.endsWith("_log") || id.endsWith("_wood") || id.endsWith("_planks")
                || id.equals("crimson_stem") || id.equals("warped_stem")) return Kind.WOOD;
        if (Motor.scaffoldDisposableRankById(id) <= 20) return Kind.BLOCK;
        return switch (id) {
            case "cooked_beef", "cooked_porkchop", "cooked_mutton", "cooked_rabbit", "cooked_chicken",
                 "cooked_salmon", "cooked_cod", "bread", "baked_potato", "apple", "carrot" -> Kind.FOOD;
            default -> null;
        };
    }

    private static int units(Kind kind, String id) {
        return kind == Kind.WOOD && !id.endsWith("_planks") ? 4 : 1;
    }

    private static boolean tool(Kind kind) {
        return kind == Kind.PICK || kind == Kind.AXE || kind == Kind.SWORD;
    }

    void observe(int slot, boolean carried, String id, int count, int durability) {
        Kind kind = kind(id);
        if (kind == null || (tool(kind) && durability < 8)) return;
        Stock stock = stocks[kind.ordinal()];
        if (stock == null) stocks[kind.ordinal()] = stock = new Stock();
        int amount = count * units(kind, id);
        if (!carried) {
            stock.cached += amount;
            return;
        }
        stock.carried += amount;
        if (tool(kind)) {
            // Never strand the player with only a wooden pick when a better one is in use.
            int tier = id.startsWith("wooden_") || id.startsWith("golden_") ? 0 : id.startsWith("stone_") ? 1 : 2;
            int quality = tier * 4096 + durability;
            if (quality >= stock.bestQuality) {
                stock.bestTool = slot;
                stock.bestQuality = quality;
            }
        }
    }

    int allowance(boolean deposit, int slot, String id, int durability) {
        Kind kind = kind(id);
        if (kind == null) return 0;
        Stock stock = stocks[kind.ordinal()];
        if (stock == null) return 0;
        if (tool(kind) && (durability < 8 || slot == stock.bestTool
                || !(id.startsWith("wooden_") || id.startsWith("stone_")))) return 0;
        int available = deposit ? Math.min(stock.carried - kind.keep, kind.target - stock.cached)
            : kind.target - stock.carried;
        return Math.max(0, available) / units(kind, id);
    }
}
