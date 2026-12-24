package com.mystipixel.royalskyblock.api;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/** The part of RoyalSkyblock's event that RoyalTrade reads. */
public final class ProfileSwitchEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();
    private final Player player;

    public ProfileSwitchEvent(Player player) {
        this.player = player;
    }

    public Player getPlayer() {
        return player;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
