package com.mystipixel.royalskyblock.api;

import org.bukkit.event.Event;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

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

    public record Info(UUID id, String name) {
    }

    public static final Map<String, String> NOTES = new HashMap<>();
    public static final List<Info> PROFILES = new ArrayList<>();

    public static CompletableFuture<List<Info>> profilesOf(UUID player) {
        return CompletableFuture.completedFuture(PROFILES);
    }

    public static String profileNote(UUID player, String key) {
        return active == null ? null : NOTES.getOrDefault(active + key, "");
    }

    public static boolean setProfileNote(UUID player, String key, String value) {
        return active != null && (NOTES.put(active + key, value) != null || true);
    }

    public static UUID activeProfileId(UUID player) {
        return active;
    }
}
