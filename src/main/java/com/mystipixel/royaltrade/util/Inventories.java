package com.mystipixel.royaltrade.util;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.Collection;
import java.util.List;

/** Putting items into a player's inventory. */
public final class Inventories {

    private Inventories() {
    }

    /** Whether all of it fits. Tried on a copy, because addItem is the only thing that knows how stacking resolves. */
    public static boolean fits(Player player, List<ItemStack> items) {
        if (items.isEmpty()) {
            return true;
        }
        Inventory probe = Bukkit.createInventory(null, 36);
        ItemStack[] storage = player.getInventory().getStorageContents();
        ItemStack[] copy = new ItemStack[storage.length];
        for (int i = 0; i < storage.length; i++) {
            copy[i] = storage[i] == null ? null : storage[i].clone();
        }
        probe.setContents(copy);
        return probe.addItem(clones(items)).isEmpty();
    }

    /** Gives items that were found to fit. Anything left over all the same is dropped rather than lost. */
    public static void give(Player player, List<ItemStack> items) {
        if (items.isEmpty()) {
            return;
        }
        // addItem lowers the amount of a stack it merges into another, so it gets copies
        Collection<ItemStack> leftover = player.getInventory().addItem(clones(items)).values();
        for (ItemStack stack : leftover) {
            player.getWorld().dropItemNaturally(player.getLocation(), stack);
        }
    }

    private static ItemStack[] clones(List<ItemStack> items) {
        return items.stream().map(ItemStack::clone).toArray(ItemStack[]::new);
    }
}
