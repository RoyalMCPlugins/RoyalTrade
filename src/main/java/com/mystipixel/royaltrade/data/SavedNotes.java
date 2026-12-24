package com.mystipixel.royaltrade.data;

import java.util.UUID;

/**
 * A short text stored together with a player's inventory: whatever saves the one saves the other in the same
 * write. It is how {@link Escrow} tells, after a crash, which of its hand-overs the saved inventory has.
 */
public interface SavedNotes {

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

    /** Changes that note, to be stored by the inventory's next save. False if it was not kept. */
    boolean write(UUID player, String key, String note);
}
