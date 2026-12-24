package com.mystipixel.royaltrade.config;

import org.bukkit.configuration.ConfigurationSection;

/**
 * The optional rules of config.yml, all off by default.
 *
 * @param maxCoins the most coins one player may offer; 0 for no limit
 * @param maxCoinsYoung the same when either player's account is young by EconGuard's rule; 0 for no extra limit
 * @param taxPercent the share of offered coins the receiver doesn't get, 0 to 100
 */
public record TradeRules(double maxCoins, double maxCoinsYoung, double taxPercent, boolean clickToTrade,
                         boolean scamWarnings, boolean bazaarValues) {

    public static TradeRules from(ConfigurationSection config) {
        return new TradeRules(amount(config, "max-coins-per-trade"), amount(config, "max-coins-young-account"),
                Math.min(100.0, amount(config, "coin-tax-percent")), config.getBoolean("shift-right-click-to-trade"),
                config.getBoolean("scam-warnings"), config.getBoolean("show-bazaar-values"));
    }

    private static double amount(ConfigurationSection config, String key) {
        double value = config.getDouble(key);
        return Double.isFinite(value) && value > 0 ? value : 0.0;
    }

    /** The most one player may offer, or 0 for no limit. */
    public double coinLimit(boolean youngAccount) {
        if (!youngAccount || maxCoinsYoung == 0) {
            return maxCoins;
        }
        return maxCoins == 0 ? maxCoinsYoung : Math.min(maxCoins, maxCoinsYoung);
    }
}
