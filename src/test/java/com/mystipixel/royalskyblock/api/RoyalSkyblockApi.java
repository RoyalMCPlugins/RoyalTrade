package com.mystipixel.royalskyblock.api;

import org.bukkit.event.Event;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** Stands in for RoyalSkyblock's API, which RoyalTrade reaches by name. */
public final class RoyalSkyblockApi {

    public static final Map<Class<?>, String> GATED = new HashMap<>();
    public static UUID active;
    public static boolean blocked;

    public static boolean gate(Class<? extends Event> type, String feature) {
        GATED.put(type, feature);
        return true;
    }

    public static boolean featureBlocked(UUID player, String feature) {
        return blocked && feature.equals("trade.claim");
    }

    public static UUID activeProfileId(UUID player) {
        return active;
    }
}
