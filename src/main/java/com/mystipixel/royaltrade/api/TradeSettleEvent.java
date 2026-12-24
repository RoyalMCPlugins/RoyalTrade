package com.mystipixel.royaltrade.api;

import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Fired once both players have confirmed and the wait is over, before anything changes hands.
 * Cancelling ends the trade: every item goes back to its owner and no coins move.
 * Main thread. The plugin that cancels tells the player why; RoyalTrade adds nothing of its own.
 */
public final class TradeSettleEvent extends Event implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final Player otherPlayer;
    private boolean cancelled;

    public TradeSettleEvent(Player player, Player otherPlayer) {
        this.player = player;
        this.otherPlayer = otherPlayer;
    }

    /** The player who accepted the request. */
    public Player getPlayer() {
        return player;
    }

    /** The player who sent it. */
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
