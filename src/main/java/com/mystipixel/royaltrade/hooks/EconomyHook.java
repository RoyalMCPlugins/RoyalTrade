package com.mystipixel.royaltrade.hooks;

import com.mystipixel.royalcommon.hooks.VaultEconomy;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Money, via Vault. With no economy every coin offer is refused, never treated as free, and items still
 * trade.
 */
public final class EconomyHook {

    private final VaultEconomy vault;
    // a payout still goes to the last economy once it has gone, e.g. a refund during shutdown
    private boolean seen;

    public EconomyHook(Plugin plugin) {
        this(new VaultEconomy(plugin));
    }

    EconomyHook(VaultEconomy vault) {
        this.vault = vault;
    }

    public boolean isPresent() {
        boolean ready = vault.isReady();
        seen |= ready;
        return ready;
    }

    public boolean has(Player player, double amount) {
        return amount <= 0 || isPresent() && vault.has(player, amount);
    }

    public boolean withdraw(Player player, double amount) {
        return amount <= 0 || isPresent() && vault.withdraw(player, amount);
    }

    public boolean deposit(Player player, double amount) {
        return amount <= 0 || (isPresent() || seen) && vault.deposit(player, amount);
    }

    /** The amount in the digits the economy keeps, so what is shown is what is charged. */
    public double round(double amount) {
        return vault.round(amount);
    }

    public String format(double amount) {
        return vault.format(amount);
    }
}
