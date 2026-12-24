package com.mystipixel.royaltrade.hooks;

import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/** What items cost at RoyalBazaar, through its public API by reflection. Main thread. */
public final class BazaarPrices {

    private static final String PLUGIN = "RoyalBazaar";
    private static final String API = "com.mystipixel.royalbazaar.api.BazaarApi";

    private final Logger logger;
    private boolean warned;

    public BazaarPrices(Logger logger) {
        this.logger = logger;
    }

    /** What the Bazaar charges for the items it sells among these; 0 when it sells none of them or is absent. */
    public double value(List<ItemStack> items) {
        Plugin bazaar = Bukkit.getPluginManager().getPlugin(PLUGIN);
        if (items.isEmpty() || bazaar == null || !bazaar.isEnabled()) {
            return 0;
        }
        try {
            Class<?> type = Class.forName(API, true, bazaar.getClass().getClassLoader());
            RegisteredServiceProvider<?> service = Bukkit.getServicesManager().getRegistration(type);
            if (service == null) {
                return 0;
            }
            Object api = service.getProvider();
            double total = 0;
            for (ItemStack stack : items) {
                Object id = type.getMethod("listing", ItemStack.class).invoke(api, stack);
                if (id != null) {
                    double price = (double) type.getMethod("quote", String.class, long.class)
                            .invoke(api, id, (long) stack.getAmount());
                    total += Math.max(0, price);
                }
            }
            return Math.round(total * 100) / 100.0;      // an estimate, so no long tail of decimals
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            if (!warned) {
                warned = true;
                logger.log(Level.WARNING, "Could not read RoyalBazaar prices; trade values are not shown", e);
            }
            return 0;
        }
    }
}
