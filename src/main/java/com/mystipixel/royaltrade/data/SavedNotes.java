package com.mystipixel.royaltrade.data;

import java.util.UUID;

/**
 * A short text stored together with a player's inventory: whatever saves the one saves the other in the same
 * write. It is how {@link Escrow} tells, after a crash, which of its hand-overs the saved inventory has.
 */
public interface SavedNotes {

    /**
     * Stands for the inventory of a time without RoyalSkyblock on a server that has used it. Once RoyalSkyblock is
     * back that inventory is no profile's, so what belongs to it waits for staff.
     */
    UUID WITHOUT_PROFILES = new UUID(0L, 0L);

    /** For servers where nothing can be stored next to the inventory. */
    SavedNotes NONE = new SavedNotes() {
        @Override
        public UUID profile(UUID player) {
            return null;
        }

        @Override
        public boolean hasProfiles() {
            return false;
        }

        @Override
        public boolean supported() {
            return false;
        }

        @Override
        public String read(UUID player, String key) {
            return null;
        }

        @Override
        public boolean write(UUID player, String key, String note) {
            return false;
        }
    };

    /** The profile whose inventory the player carries. Null without profiles, and while one is loading. */
    UUID profile(UUID player);

    /** Whether players have more than one inventory on this server. */
    boolean hasProfiles();

    /** Whether notes can be kept here. One that can't be read all the same belongs to an inventory not loaded. */
    boolean supported();

    /** The note that belongs to the inventory the player carries: blank if there is none, null if it can't be read. */
    String read(UUID player, String key);

    /** The note in the player's own file, where a server without profiles keeps it. Null if there is no telling. */
    default String readOwn(UUID player, String key) {
        return null;
    }

    /** Changes that note, to be stored by the inventory's next save. False if it was not kept. */
    boolean write(UUID player, String key, String note);
}
