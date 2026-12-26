package com.mystipixel.royaltrade.data;

import com.mystipixel.royaltrade.util.BackgroundWriter;
import com.mystipixel.royaltrade.util.DataFiles;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * Who has incoming trade requests switched off, persisted in {@code toggles.yml}. It is a choice of the player, the
 * same on all of their profiles. With a shared database {@link OwedSync} keeps the file in step with it.
 */
public final class TradeToggles {

    // whose choice the shared database hasn't heard yet
    private static final String NOT_SHARED = "not-shared-yet";
    private static final long CLOSE_TIMEOUT_MILLIS = 5_000L;

    private final File file;
    private final Logger logger;
    private final Set<UUID> blocking = ConcurrentHashMap.newKeySet();
    // chosen here since the database was last told; main thread
    private final Map<UUID, Boolean> changed = new HashMap<>();
    private boolean shared;
    private final BackgroundWriter<String> writer;

    public TradeToggles(File dataFolder, Logger logger) {
        this.file = new File(dataFolder, "toggles.yml");
        this.logger = logger;
        // temp file then move, so a crash mid-write keeps the old list instead of an empty one
        this.writer = new BackgroundWriter<>("toggles.yml", "RoyalTrade-toggles-writer",
                snapshot -> DataFiles.write(file.toPath(), snapshot), (queued, newer) -> newer, logger);
        load();
    }

    private void load() {
        if (!file.exists()) {
            return;
        }
        YamlConfiguration stored = YamlConfiguration.loadConfiguration(file);
        blocking.addAll(ids(stored, "blocking"));
        for (UUID player : ids(stored, NOT_SHARED)) {
            changed.put(player, blocking.contains(player));
        }
    }

    private List<UUID> ids(YamlConfiguration stored, String list) {
        List<UUID> ids = new ArrayList<>();
        for (String raw : stored.getStringList(list)) {
            try {
                ids.add(UUID.fromString(raw));
            } catch (IllegalArgumentException notAUuid) {
                logger.warning("toggles.yml has an entry that isn't a player id: " + raw);
            }
        }
        return ids;
    }

    public boolean isBlocking(UUID player) {
        return blocking.contains(player);
    }

    /** Flip the player's setting and persist it. Returns true if now blocking. */
    public boolean toggle(UUID player) {
        boolean nowBlocking;
        if (blocking.remove(player)) {
            nowBlocking = false;
        } else {
            blocking.add(player);
            nowBlocking = true;
        }
        if (shared) {
            changed.put(player, nowBlocking);
        }
        save();
        return nowBlocking;
    }

    /** From now on a shared database has to hear of every choice. */
    void share() {
        shared = true;
    }

    List<UUID> blocking() {
        return List.copyOf(blocking);
    }

    Map<UUID, Boolean> changed() {
        return Map.copyOf(changed);
    }

    /** The database has {@code told} now, and answered with what players chose on any server. */
    void shared(Map<UUID, Boolean> told, Map<UUID, Boolean> chosen) {
        told.forEach(changed::remove);
        boolean different = !told.isEmpty();
        for (Map.Entry<UUID, Boolean> choice : chosen.entrySet()) {
            // a newer choice made here still has to go the other way
            if (!changed.containsKey(choice.getKey())) {
                different |= choice.getValue() ? blocking.add(choice.getKey()) : blocking.remove(choice.getKey());
            }
        }
        if (different) {
            save();
        }
    }

    // serialised on the caller's thread, written on the writer thread; only the newest list matters
    private void save() {
        YamlConfiguration out = new YamlConfiguration();
        List<String> ids = new ArrayList<>(blocking.size());
        for (UUID id : blocking) {
            ids.add(id.toString());
        }
        out.set("blocking", ids);
        if (!changed.isEmpty()) {
            out.set(NOT_SHARED, changed.keySet().stream().map(UUID::toString).toList());
        }
        writer.submit(out.saveToString());
    }

    /** Waits for the last toggle to reach disk. Call from onDisable. */
    public void close() {
        writer.close(CLOSE_TIMEOUT_MILLIS);
    }
}
