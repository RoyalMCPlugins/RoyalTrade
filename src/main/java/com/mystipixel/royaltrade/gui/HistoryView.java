package com.mystipixel.royaltrade.gui;

import com.mystipixel.royaltrade.data.TradeHistory;
import com.mystipixel.royaltrade.message.MessageManager;
import com.mystipixel.royaltrade.util.Text;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

/** A past trade in a read-only window. An admin gets a copy of an item by clicking it; every copy is logged. */
public final class HistoryView implements Listener {

    private static final String COPY_PERMISSION = "royaltrade.admin";
    // each player's half: one slot says who they are, the rest are their items
    private static final int HALF = 27;

    private static final class Shown implements InventoryHolder {
        final UUID trade;
        final Map<Integer, ItemStack> items = new HashMap<>();
        Inventory inventory;

        Shown(UUID trade) {
            this.trade = trade;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private final MessageManager messages;
    private final Logger logger;

    public HistoryView(MessageManager messages, Logger logger) {
        this.messages = messages;
        this.logger = logger;
    }

    /** {@code coins} are the two offers, formatted; the names of the profiles are null where there were none. */
    public void open(Player viewer, TradeHistory.Details trade, String coinsA, String coinsB,
                     String profileA, String profileB) {
        ItemStack[] itemsA = ItemStack.deserializeItemsFromBytes(trade.itemsA());
        ItemStack[] itemsB = ItemStack.deserializeItemsFromBytes(trade.itemsB());
        Shown shown = new Shown(trade.entry().id());
        shown.inventory = Bukkit.createInventory(shown, 2 * HALF, Text.chat(messages.raw("history-title")
                .replace("{first}", trade.entry().nameA()).replace("{second}", trade.entry().nameB())));
        boolean copies = viewer.hasPermission(COPY_PERMISSION);
        fill(shown, 0, trade.entry().nameA(), coinsA, profileA, itemsA, copies);
        fill(shown, HALF, trade.entry().nameB(), coinsB, profileB, itemsB, copies);
        viewer.openInventory(shown.inventory);
    }

    private void fill(Shown shown, int from, String name, String coins, String profile, ItemStack[] items, boolean copies) {
        ItemStack label = new ItemStack(Material.PAPER);
        ItemMeta meta = label.getItemMeta();
        meta.itemName(Text.chat(messages.raw("history-gave").replace("{player}", name)));
        List<Component> lore = new ArrayList<>();
        lore.add(Text.chat(messages.raw("history-coins").replace("{amount}", coins)));
        if (profile != null) {
            lore.add(Text.chat(messages.raw("history-profile").replace("{profile}", profile)));
        }
        if (copies) {
            lore.add(Text.chat(messages.raw("history-copy-hint")));
        }
        meta.lore(lore);
        label.setItemMeta(meta);
        shown.inventory.setItem(from, label);
        // a custom layout could hold more than fits here; trades.log always lists everything
        for (int i = 0; i < Math.min(items.length, HALF - 1); i++) {
            shown.items.put(from + 1 + i, items[i]);
            shown.inventory.setItem(from + 1 + i, items[i]);
        }
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder(false) instanceof Shown shown)) {
            return;
        }
        event.setCancelled(true);
        ItemStack item = shown.items.get(event.getRawSlot());
        if (item == null || !(event.getWhoClicked() instanceof Player staff) || !staff.hasPermission(COPY_PERMISSION)) {
            return;
        }
        ItemStack copy = item.clone();
        int left = staff.getInventory().addItem(item.clone()).values().stream().mapToInt(ItemStack::getAmount).sum();
        if (left >= copy.getAmount()) {
            messages.send(staff, "history-copy-no-room");
            return;
        }
        copy.setAmount(copy.getAmount() - left);     // what fitted
        messages.send(staff, "history-copied");
        logger.info(staff.getName() + " took a copy of " + com.mystipixel.royaltrade.data.TradeLog.describe(List.of(copy))
                + " from trade " + shown.trade);
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder(false) instanceof Shown) {
            event.setCancelled(true);
        }
    }

    /** Nothing stops a click once this plugin's listeners are gone, so the windows must not outlive them. */
    public void closeAll() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            Inventory top = player.getOpenInventory().getTopInventory();
            if (top.getHolder(false) instanceof Shown) {
                top.clear();
                player.closeInventory();
            }
        }
    }
}
