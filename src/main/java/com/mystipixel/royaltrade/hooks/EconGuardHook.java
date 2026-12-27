package com.mystipixel.royaltrade.hooks;

import com.mystipixel.royalcommon.hooks.EconGuardReporter;
import com.mystipixel.royaltrade.data.TradeLog;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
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
     * itself. {@code aProfile} and {@code bProfile} are the RoyalSkyblock profiles, null without them. One that only tracks item transfers gets the items and the coins apart, with a money row
     * only when coins moved. An older one gets a money row per player with the items named in its text.
     */
    public void trade(Player a, UUID aProfile, Player b, UUID bProfile, double aCoins, double bCoins, double aTax, double bTax,
                      List<ItemStack> aGave, List<ItemStack> bGave) {
        if (!guard.isPresent()) {
            return;
        }
        String first = Objects.toString(aProfile, null);
        String second = Objects.toString(bProfile, null);
        tax(a, first, aTax);
        tax(b, second, bTax);
        if (guard.recordTrade(a.getUniqueId(), a.getName(), b.getUniqueId(), b.getName(), SOURCE, aCoins, bCoins,
                aGave, text(aGave), bGave, text(bGave), null, first, second)) {
            return;
        }
        boolean itemsReported = aGave.isEmpty() && bGave.isEmpty();
        itemsReported |= items(a, first, b, second, aGave);
        itemsReported |= items(b, second, a, first, bGave);
        money(a, first, b, second, bCoins - aCoins, aGave, bGave, itemsReported);
        money(b, second, a, first, aCoins - bCoins, bGave, aGave, itemsReported);
    }

    private void tax(Player player, String profile, double coins) {
        if (coins > 0) {
            guard.record(player.getUniqueId(), player.getName(), SOURCE, "trade-tax", coins, false, Double.NaN,
                    null, null, null, null, profile, null);
        }
    }

    private boolean items(Player from, String fromProfile, Player to, String toProfile, List<ItemStack> given) {
        return !given.isEmpty() && guard.recordItems(from.getUniqueId(), from.getName(), to.getUniqueId(), to.getName(),
                SOURCE, given, text(given), null, fromProfile, toProfile);
    }

    private void money(Player player, String profile, Player counterparty, String otherProfile, double net, List<ItemStack> given, List<ItemStack> got,
                       boolean itemsReported) {
        if (itemsReported && net == 0) {
            return;
        }
        // an item-for-item trade reports zero coins, so the items are named to keep them visible
        String items = itemsReported ? null
                : EconGuardReporter.fit("gave " + TradeLog.describe(given) + "; got " + TradeLog.describe(got));
        guard.record(player.getUniqueId(), player.getName(), SOURCE, "trade", Math.abs(net), net >= 0, Double.NaN,
                counterparty.getUniqueId(), counterparty.getName(), items,
                "gave=" + given.size() + ";got=" + got.size(), profile, otherProfile);
    }

    private static String text(List<ItemStack> items) {
        return items.isEmpty() ? null : EconGuardReporter.fit(TradeLog.describe(items));
    }
}
