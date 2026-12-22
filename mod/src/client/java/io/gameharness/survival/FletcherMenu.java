package io.gameharness.survival;

import com.google.gson.JsonObject;
import java.util.function.BooleanSupplier;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.MerchantScreenHandler;
import net.minecraft.village.TradeOffer;

/** One order on one open menu. Selection stages currency in vanilla's
 * input slot. Only taking a result can spend it, one bundle at a time. */
final class FletcherMenu {
    record Budget(int stock, int maxEmeralds, int maxSticks) {
        static Budget parse(String target, int count) {
            if (count < 1 || count > 128 || target == null || !target.matches("arrow:[1-8]:(0|[1-9][0-9]{0,2})"))
                return null;
            String[] parts = target.split(":");
            int sticks = Integer.parseInt(parts[2]);
            return sticks > 256 ? null : new Budget(count, Integer.parseInt(parts[1]), sticks);
        }
    }

    record Page(int first, int rows, int selected) {}
    record Quote(int row, Item input, int price, Item output, int bundle) {
        boolean sale() { return input == Items.STICK; }

        static Quote read(int row, TradeOffer offer) {
            var in = offer.getDisplayedFirstBuyItem();
            var out = offer.getSellItem();
            if (offer.isDisabled() || !offer.getDisplayedSecondBuyItem().isEmpty()
                    || in.isEmpty() || out.isEmpty()) return null;
            if (!(plain(in, Items.EMERALD) && plain(out, Items.ARROW)
                    || plain(in, Items.STICK) && plain(out, Items.EMERALD))) return null;
            return new Quote(row, in.getItem(), in.getCount(), out.getItem(), out.getCount());
        }
    }

    private static boolean plain(ItemStack stack, Item item) {
        return stack.isOf(item) && ItemStack.areItemsAndComponentsEqual(stack, item.getDefaultStack());
    }

    // The target includes equipped arrows. Only the main pack and payment
    // slots supply currency. The result preview and cursor never count.
    record Balance(int sticks, int emeralds, int arrows) {
        static Balance read(PlayerInventory pack, MerchantScreenHandler handler) {
            return new Balance(currency(pack, handler, Items.STICK), currency(pack, handler, Items.EMERALD),
                pack.count(Items.ARROW));
        }

        private static int currency(PlayerInventory pack, MerchantScreenHandler handler, Item item) {
            int held = 0;
            for (int i = 0; i < PlayerInventory.MAIN_SIZE; i++) {
                var stack = pack.getStack(i);
                if (stack.isOf(item)) held += stack.getCount();
            }
            if (handler != null) {
                var staged = handler.getSlot(0).getStack();
                if (staged.isOf(item)) held += staged.getCount();
            }
            return held;
        }

        Balance after(Quote q) {
            return q.sale() ? new Balance(sticks - q.price, emeralds + q.bundle, arrows)
                : new Balance(sticks, emeralds - q.price, arrows + q.bundle);
        }
    }

    final MerchantScreenHandler handler;
    private final PlayerInventory pack;
    private final Budget limit;
    private final GuiHands.Allowance allowance;
    private final BooleanSupplier authorized;
    private Balance balance;
    private int paid, sold, earned, received;
    private Quote pending, arrows, sticks;
    private String reason = "checking Fletcher offers";

    FletcherMenu(MerchantScreenHandler handler, PlayerInventory pack, Budget limit,
                 GuiHands.Allowance allowance, BooleanSupplier authorized) {
        this.handler = handler;
        this.pack = pack;
        this.limit = limit;
        this.allowance = allowance;
        this.authorized = authorized;
    }

    String reason() { return reason; }
    boolean synced() { return handler.getRevision() != 0; }

    private Quote stop(String message) {
        reason = message;
        return null;
    }

    Quote next(Page page) {
        if (!synced() || pending != null || !authorized.getAsBoolean()) return stop("trade interrupted");
        if (!handler.getCursorStack().isEmpty() || handler.getSlot(1).hasStack()
                || balance == null && handler.getSlot(0).hasStack()) return stop("unexpected trade contents");
        var now = Balance.read(pack, handler);
        if (balance == null) balance = now;
        if (!balance.equals(now)) return stop("trade stock changed");
        if (balance.arrows >= limit.stock) return stop("arrow stock reached");
        if (paid >= limit.maxEmeralds) return stop("emerald limit reached");

        arrows = sticks = null;
        var list = handler.getRecipes();
        for (int i = page.first; i < Math.min(list.size(), page.first + page.rows); i++) {
            var quote = Quote.read(i, list.get(i));
            if (quote == null) continue;
            if (!quote.sale() && arrows == null) arrows = quote;
            if (quote.sale() && sticks == null) sticks = quote;
        }
        if (arrows == null) return stop("no available arrow bundle on this page");
        if (paid + arrows.price > limit.maxEmeralds) return stop("arrow price exceeds emerald limit");

        int missing = arrows.price - allowance.free(Items.EMERALD, balance.emeralds);
        var choice = arrows;
        if (missing > 0) {
            if (limit.maxSticks == 0) return stop("need spare emeralds for arrows");
            if (sticks == null) return stop("no available stick offer for emeralds");
            int sales = Math.ceilDiv(missing, sticks.bundle);
            if (allowance.free(Items.EMERALD, balance.emeralds + sales * sticks.bundle) < arrows.price)
                return stop("emerald proceeds needed for another order");
            int needed = sales * sticks.price;
            if (sold + needed > limit.maxSticks || needed > allowance.free(Items.STICK, balance.sticks))
                return stop("not enough authorized spare sticks for this arrow price");
            choice = sticks;
        }

        // Leave room to close at every handoff, even just after a sale.
        var space = new CraftCapacity(pack);
        var staged = handler.getSlot(0).getStack();
        if (!space.store(staged, staged.getCount()) || !space.store(Items.ARROW.getDefaultStack(), arrows.bundle)
                || choice.sale() && !space.store(Items.EMERALD.getDefaultStack(), choice.bundle))
            return stop("need space for the result and change");
        reason = choice.sale() ? "selling spare sticks for arrows" : "buying arrows";
        return choice;
    }

    boolean loaded(Page page, Quote q) {
        var input = handler.getSlot(0).getStack();
        var output = handler.getSlot(2).getStack();
        return page.selected == q.row && plain(input, q.input) && input.getCount() >= q.price
            && !handler.getSlot(1).hasStack() && plain(output, q.output) && output.getCount() == q.bundle;
    }

    // Reprice at pointer contact, not when the movement was scheduled.
    // Once attempted there is no retry until the entire debit and gain match.
    boolean take(Page page, Quote q) {
        if (!q.equals(next(page)) || !loaded(page, q)) return false;
        pending = q;
        return true;
    }

    boolean hasResult() {
        var cursor = handler.getCursorStack();
        return pending != null && plain(cursor, pending.output) && cursor.getCount() == pending.bundle;
    }

    boolean confirm(boolean closed) {
        if (balance == null) return true;
        if (!closed && !handler.getCursorStack().isEmpty()) return false;
        var expected = pending == null ? balance : balance.after(pending);
        if (!expected.equals(Balance.read(pack, closed ? null : handler))) return false;
        if (pending != null) {
            balance = expected;
            if (pending.sale()) {
                sold += pending.price;
                earned += pending.bundle;
            } else {
                paid += pending.price;
                received += pending.bundle;
            }
            pending = null;
        }
        return true;
    }

    boolean purchased() { return received > 0; }
    boolean spent() { return pending != null || paid > 0 || sold > 0; }
    boolean enough() { return balance != null && balance.arrows >= limit.stock; }

    void describe(JsonObject out) {
        out.addProperty("operation", "trade");
        out.addProperty("paidEmeralds", paid);
        out.addProperty("soldSticks", sold);
        out.addProperty("earnedEmeralds", earned);
        out.addProperty("receivedArrows", received);
        out.addProperty("awaitingResult", pending != null);
        if (arrows != null) {
            out.addProperty("arrowBundle", arrows.bundle);
            out.addProperty("emeraldPrice", arrows.price);
        }
        if (sticks != null) {
            out.addProperty("stickPrice", sticks.price);
            out.addProperty("emeraldYield", sticks.bundle);
        }
    }

    private static String emeralds(int count) { return count + (count == 1 ? " emerald" : " emeralds"); }

    String report() {
        if (pending != null) return "last trade unconfirmed";
        if (!spent()) {
            String price = arrows == null ? "" : ", saw " + arrows.bundle + " arrows for " + emeralds(arrows.price);
            if (sticks != null) price += ", " + sticks.price + " sticks for " + emeralds(sticks.bundle);
            return "no trade" + price;
        }
        String sale = sold == 0 ? "" : "sold " + sold + " sticks for " + emeralds(earned) + ", ";
        return sale + (paid == 0 ? "no arrows purchased" : "spent " + emeralds(paid) + " for " + received + " arrows");
    }
}
