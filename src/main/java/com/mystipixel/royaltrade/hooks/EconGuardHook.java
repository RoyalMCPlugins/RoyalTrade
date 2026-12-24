package com.mystipixel.royaltrade.hooks;

import com.mystipixel.royalcommon.hooks.EconGuardReporter;
import com.mystipixel.royaltrade.data.TradeLog;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.List;
import java.util.logging.Logger;

/**
 * Reports completed trades to EconGuard and asks whether a player may trade. Without EconGuard, or when
 * it cannot answer, trading is permitted.
 */
public final class EconGuardHook {

    private static final String SOURCE = "trade";

    private final EconGuardReporter guard;

    public EconGuardHook(Logger logger) {
        this(new EconGuardReporter(logger));
    }

    EconGuardHook(EconGuardReporter guard) {
        this.guard = guard;
    }

    public boolean isPresent() {
        return guard.isPresent();
    }

    /** Whether EconGuard lets this player trade right now. Any failure to answer permits. */
    public boolean allow(Player player) {
        return guard.allowTrade(player.getUniqueId());
    }

    /** Whether the account is young by EconGuard's rule. False without EconGuard. */
    public boolean isYoung(Player player) {
        return guard.isYoung(player.getUniqueId());
    }

    /**
     * Report a completed trade. {@code aGave} and {@code aCoins} are what the second player got from the first,
     * {@code bGave} and {@code bCoins} the other way round. {@code aTax} and {@code bTax} are the coins each paid
     * on top of that and nobody got: they left the economy, so each is a payment of its own to the server.
     *
     * <p>An EconGuard that values items gets the whole trade in one report and weighs the two sides
     * itself. One that only tracks item transfers gets the items and the coins apart, with a money row
     * only when coins moved. An older one gets a money row per player with the items named in its text.
     */
    public void trade(Player a, Player b, double aCoins, double bCoins, double aTax, double bTax,
                      List<ItemStack> aGave, List<ItemStack> bGave) {
        if (!guard.isPresent()) {
            return;
        }
        tax(a, aTax);
        tax(b, bTax);
        if (guard.recordTrade(a.getUniqueId(), a.getName(), b.getUniqueId(), b.getName(), SOURCE, aCoins, bCoins,
                aGave, text(aGave), bGave, text(bGave), null)) {
            return;
        }
        boolean itemsReported = aGave.isEmpty() && bGave.isEmpty();
        itemsReported |= items(a, b, aGave);
        itemsReported |= items(b, a, bGave);
        money(a, b, bCoins - aCoins, aGave, bGave, itemsReported);
        money(b, a, aCoins - bCoins, bGave, aGave, itemsReported);
    }

    private void tax(Player player, double coins) {
        if (coins > 0) {
            guard.record(player.getUniqueId(), player.getName(), SOURCE, "trade-tax", coins, false, Double.NaN,
                    null, null, null, null);
        }
    }

    private boolean items(Player from, Player to, List<ItemStack> given) {
        return !given.isEmpty() && guard.recordItems(from.getUniqueId(), from.getName(), to.getUniqueId(), to.getName(),
                SOURCE, given, text(given), null);
    }

    private void money(Player player, Player counterparty, double net, List<ItemStack> given, List<ItemStack> got,
                       boolean itemsReported) {
        if (itemsReported && net == 0) {
            return;
        }
        // an item-for-item trade reports zero coins, so the items are named to keep them visible
        String items = itemsReported ? null
                : EconGuardReporter.fit("gave " + TradeLog.describe(given) + "; got " + TradeLog.describe(got));
        guard.record(player.getUniqueId(), player.getName(), SOURCE, "trade", Math.abs(net), net >= 0, Double.NaN,
                counterparty.getUniqueId(), counterparty.getName(), items,
                "gave=" + given.size() + ";got=" + got.size());
    }

    private static String text(List<ItemStack> items) {
        return items.isEmpty() ? null : EconGuardReporter.fit(TradeLog.describe(items));
    }
}
