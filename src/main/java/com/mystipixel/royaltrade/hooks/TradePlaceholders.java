package com.mystipixel.royaltrade.hooks;

import com.mystipixel.royaltrade.RoyalTradePlugin;
import com.mystipixel.royaltrade.trade.TradeSession;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * {@code %royaltrade_in_trade%}, {@code %royaltrade_partner%}, {@code %royaltrade_requests_blocked%} and
 * {@code %royaltrade_owed%}. Only loaded when PlaceholderAPI is enabled.
 */
public final class TradePlaceholders extends PlaceholderExpansion {

    private final RoyalTradePlugin plugin;

    public TradePlaceholders(RoyalTradePlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public String getIdentifier() {
        return "royaltrade";
    }

    @Override
    public String getAuthor() {
        return "Mystipixel";
    }

    @Override
    public String getVersion() {
        return plugin.getPluginMeta().getVersion();
    }

    // stays registered through /papi reload
    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onPlaceholderRequest(Player player, String key) {
        if (player == null) {
            return "";
        }
        return switch (key) {
            case "in_trade" -> yesNo(plugin.trades().sessionOf(player) != null);
            case "partner" -> {
                TradeSession session = plugin.trades().sessionOf(player);
                yield session == null ? "" : session.other(session.sideOf(player.getUniqueId())).playerName();
            }
            case "requests_blocked" -> yesNo(plugin.toggles().isBlocking(player.getUniqueId()));
            case "owed" -> String.valueOf(plugin.escrow().pendingFor(player.getUniqueId()).stream()
                    .mapToInt(ItemStack::getAmount).sum());
            default -> null;
        };
    }

    // PlaceholderAPI's own words, so its conditions work with them
    private static String yesNo(boolean value) {
        return value ? "yes" : "no";
    }
}
