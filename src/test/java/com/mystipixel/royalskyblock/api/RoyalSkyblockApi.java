package com.mystipixel.royalskyblock.api;

import org.bukkit.event.Event;

import java.util.HashMap;
import java.util.Map;

/** Stands in for the part of RoyalSkyblock's API that RoyalTrade reaches by name. */
public final class RoyalSkyblockApi {

    public static final Map<Class<?>, String> GATED = new HashMap<>();

    public static boolean gate(Class<? extends Event> type, String feature) {
        GATED.put(type, feature);
        return true;
    }
}
