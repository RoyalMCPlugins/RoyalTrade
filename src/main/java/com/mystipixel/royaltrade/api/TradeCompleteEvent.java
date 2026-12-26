package com.mystipixel.royaltrade.api;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.bukkit.inventory.ItemStack;

import java.util.List;
import java.util.UUID;

/** Fired after a trade has completed and everything has changed hands. Main thread. */
public final class TradeCompleteEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final UUID tradeId;
    private final Player player;
    private final Player otherPlayer;
    private final List<ItemStack> itemsGiven;
    private final List<ItemStack> itemsReceived;
    private final double coinsGiven;
    private final double coinsReceived;
    private final UUID profile;
    private final UUID otherProfile;

    public TradeCompleteEvent(UUID tradeId, Player player, Player otherPlayer, List<ItemStack> itemsGiven,
                              List<ItemStack> itemsReceived, double coinsGiven, double coinsReceived) {
        this(tradeId, player, otherPlayer, itemsGiven, itemsReceived, coinsGiven, coinsReceived, null, null);
    }

    public TradeCompleteEvent(UUID tradeId, Player player, Player otherPlayer, List<ItemStack> itemsGiven,
                              List<ItemStack> itemsReceived, double coinsGiven, double coinsReceived,
                              UUID profile, UUID otherProfile) {
        this.tradeId = tradeId;
        this.player = player;
        this.otherPlayer = otherPlayer;
        this.itemsGiven = itemsGiven;
        this.itemsReceived = itemsReceived;
        this.coinsGiven = coinsGiven;
        this.coinsReceived = coinsReceived;
        this.profile = profile;
        this.otherProfile = otherProfile;
    }

    /** The id the trade has in {@code trades.log}. */
    public UUID getTradeId() {
        return tradeId;
    }

    public Player getPlayer() {
        return player;
    }

    public Player getOtherPlayer() {
        return otherPlayer;
    }

    /** What {@link #getPlayer} handed over. Copies; changing them does nothing. */
    public List<ItemStack> getItemsGiven() {
        return copies(itemsGiven);
    }

    /** What {@link #getPlayer} got. Copies; changing them does nothing. */
    public List<ItemStack> getItemsReceived() {
        return copies(itemsReceived);
    }

    public double getCoinsGiven() {
        return coinsGiven;
    }

    /** What {@link #getPlayer} was paid, after the server's coin tax if it has one. */
    public double getCoinsReceived() {
        return coinsReceived;
    }

    /** The RoyalSkyblock profile {@link #getPlayer} traded on. Null without RoyalSkyblock. */
    public UUID getProfile() {
        return profile;
    }

    /** The RoyalSkyblock profile {@link #getOtherPlayer} traded on. Null without RoyalSkyblock. */
    public UUID getOtherProfile() {
        return otherProfile;
    }

    private static List<ItemStack> copies(List<ItemStack> items) {
        return items.stream().map(ItemStack::clone).toList();
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
