package com.mystipixel.royaltrade.api;

import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Fired before a trade request is sent. Cancelling stops it.
 * Main thread. The plugin that cancels tells the player why; RoyalTrade adds nothing of its own.
 */
public final class TradeRequestEvent extends Event implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final Player otherPlayer;
    private boolean cancelled;

    public TradeRequestEvent(Player player, Player otherPlayer) {
        this.player = player;
        this.otherPlayer = otherPlayer;
    }

    /** The player asking. */
    public Player getPlayer() {
        return player;
    }

    /** The player being asked. */
    public Player getOtherPlayer() {
        return otherPlayer;
    }

    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancel) {
        this.cancelled = cancel;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
