package com.mystipixel.royaltrade.hooks;

import com.mystipixel.royalcommon.profile.ProfileAnswer;
import com.mystipixel.royalcommon.profile.ProfileKey;
import com.mystipixel.royalcommon.profile.ProfileListener;
import com.mystipixel.royalcommon.profile.ProfileRows;
import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcommon.profile.Skyblock;
import com.mystipixel.royalcommon.profile.SkyblockProfile;
import com.mystipixel.royaltrade.api.TradeAcceptEvent;
import com.mystipixel.royaltrade.api.TradeRequestEvent;
import com.mystipixel.royaltrade.api.TradeSettleEvent;
import com.mystipixel.royaltrade.data.SavedNotes;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.stream.Collectors;

/**
 * Whose items are whose: the profile a player is on where RoyalSkyblock runs, the player everywhere else. Keeps
 * gamemodes that block trading (Ironman) out of every step of a trade, and ends a trade before a player changes
 * profile. Also where {@link SavedNotes} are kept: with the profile, or in the player's own file on a server without
 * RoyalSkyblock.
 */
public final class SkyblockProfiles implements Listener, SavedNotes {

    private static final String PLUGIN = "RoyalSkyblock";
    private static final String API = "com.mystipixel.royalskyblock.api.RoyalSkyblockApi";
    private static final String FEATURE = "trade";
    private static final String CLAIM = "trade.claim";
    private static final List<Class<? extends Event>> GATED =
            List.of(TradeRequestEvent.class, TradeAcceptEvent.class, TradeSettleEvent.class);

    /** What RoyalTrade does around a profile change. */
    public interface Handler {
        /**
         * The player is about to leave their profile; what goes into their inventory now stays with it.
         * Returns why the change must wait, or null. A forced change can't be stopped.
         */
        String leaving(Player player, boolean forced);

        /** The player's profile is loaded, after a change or on join. */
        void entered(Player player);

        /** What a player is owed on one profile belongs to another now, or is gone when {@code to} is null. */
        void changedHands(ProfileKey from, ProfileKey to, ProfileRows.Why why);
    }

    private final Plugin plugin;
    private ProfileScope scope;
    // the profile of everybody while there are none; null unless there have been some
    private UUID withoutProfiles;

    public SkyblockProfiles(Plugin plugin) {
        this.plugin = plugin;
    }

    /**
     * Finds out whether this server has profiles, and starts listening. {@code hasProfileItems} says whether any
     * item on record belongs to one. If this throws, nothing may be traded.
     */
    public void start(Handler handler, BooleanSupplier hasProfileItems) throws SQLException, IOException {
        start(handler, hasProfileItems, ProfileScope.builder(plugin));
        Plugin skyblock = plugin.getServer().getPluginManager().getPlugin(PLUGIN);
        if (skyblock != null && skyblock.isEnabled()) {
            gate(skyblock.getClass().getClassLoader());
        }
    }

    void start(Handler handler, BooleanSupplier hasProfileItems, ProfileScope.Builder builder)
            throws SQLException, IOException {
        // the helper's own memory of whether players have had profiles here
        withoutProfiles = YamlConfiguration.loadConfiguration(new File(plugin.getDataFolder(), "royalskyblock-seen.yml"))
                .getBoolean("used") ? WITHOUT_PROFILES : null;
        scope = builder.hasProfileData(hasProfileItems).listener(new FromScope(handler)).build();
        scope.start();
    }

    /** Call from onDisable. */
    public void stop() {
        if (scope != null) {
            scope.stop();
        }
    }

    void gate(ClassLoader loader) {
        try {
            var gate = Class.forName(API, true, loader).getMethod("gate", Class.class, String.class);
            for (Class<? extends Event> type : GATED) {
                if (!Boolean.TRUE.equals(gate.invoke(null, type, FEATURE))) {
                    plugin.getLogger().warning("RoyalSkyblock did not accept " + type.getSimpleName()
                            + "; profiles that may not trade are not stopped there.");
                }
            }
        } catch (ClassNotFoundException | NoSuchMethodException older) {
            // too old for this plugin, which the console hears about anyway
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            plugin.getLogger().log(Level.WARNING, "Could not hook into RoyalSkyblock's profile rules", e);
        }
    }

    @EventHandler
    public void onEnable(PluginEnableEvent event) {
        if (event.getPlugin().getName().equals(PLUGIN)) {
            gate(event.getPlugin().getClass().getClassLoader());
        }
    }

    private record FromScope(Handler handler) implements ProfileListener {

        @Override
        public void loaded(ProfileKey key, boolean join) {
            Player player = Bukkit.getPlayer(key.player());
            if (player != null) {
                handler.entered(player);
            }
        }

        @Override
        public void beforeSwitch(Skyblock.BeforeSwitch event) {
            Player player = Bukkit.getPlayer(event.player());
            String wait = player == null ? null : handler.leaving(player, event.forced());
            if (wait != null && !event.forced()) {
                event.deny(wait);
            }
        }

        @Override
        public void changedHands(ProfileKey from, ProfileKey to, ProfileRows.Why why) {
            handler.changedHands(from, to, why);
        }
    }

    /**
     * Whether trading is closed until staff do something: RoyalSkyblock is off, too old or missing, so inventories
     * are not the ones players get back once it runs.
     */
    public boolean isClosed(UUID player) {
        ProfileAnswer answer = scope.now(player);
        return !answer.ready() && !answer.reason().passing();
    }

    /** Whether this server has no RoyalSkyblock, and so one inventory per player. */
    public boolean isPerPlayer() {
        return scope.isPerPlayer();
    }

    /** See {@link ProfileScope#confirmRemoval}. */
    public boolean confirmRemoval(String by) throws IOException {
        return scope.confirmRemoval(by);
    }

    @Override
    public UUID profile(UUID player) {
        ProfileAnswer answer = scope.now(player);
        return switch (answer.mode()) {
            case PER_PLAYER -> withoutProfiles;
            case PER_PROFILE -> UUID.fromString(answer.key().scope());
            case NOT_NOW -> null;
        };
    }

    @Override
    public boolean hasProfiles() {
        return !scope.isPerPlayer();
    }

    @Override
    public boolean supported() {
        return true;
    }

    @Override
    public String read(UUID player, String key) {
        return switch (scope.now(player).mode()) {
            case PER_PLAYER -> readOwn(player, key);
            case PER_PROFILE -> scope.skyblock().note(player, key);
            case NOT_NOW -> null;
        };
    }

    @Override
    public String readOwn(UUID player, String key) {
        PersistentDataContainer own = own(player);
        return own == null ? null : own.getOrDefault(ownKey(key), PersistentDataType.STRING, "");
    }

    @Override
    public boolean write(UUID player, String key, String note) {
        return switch (scope.now(player).mode()) {
            case PER_PLAYER -> writeOwn(player, key, note);
            case PER_PROFILE -> scope.skyblock().setNote(player, key, note);
            case NOT_NOW -> false;
        };
    }

    private static boolean writeOwn(UUID player, String key, String note) {
        PersistentDataContainer own = own(player);
        if (own == null) {
            return false;
        }
        if (note.isEmpty()) {
            own.remove(ownKey(key));
        } else {
            own.set(ownKey(key), PersistentDataType.STRING, note);
        }
        return true;
    }

    private static PersistentDataContainer own(UUID player) {
        Player online = Bukkit.getPlayer(player);
        return online == null ? null : online.getPersistentDataContainer();
    }

    // "royaltrade:<store>" is a namespaced key already
    private static NamespacedKey ownKey(String key) {
        return Objects.requireNonNull(NamespacedKey.fromString(key));
    }

    /** The names of the player's profiles by id, on any thread; empty if RoyalSkyblock can't say. */
    public CompletableFuture<Map<UUID, String>> names(UUID player) {
        if (scope.isPerPlayer()) {
            return CompletableFuture.completedFuture(Map.of());
        }
        return scope.skyblock().profilesOf(player)
                .thenApply(list -> list.stream().collect(Collectors.toMap(SkyblockProfile::id,
                        profile -> String.valueOf(profile.name()), (first, second) -> first)))
                .exceptionally(error -> {
                    plugin.getLogger().log(Level.WARNING, "Could not read a player's profiles", error);
                    return Map.of();
                });
    }

    /** Whether the player's profile may not take trade items. Also true while the profile is loading. */
    public boolean claimBlocked(Player player) {
        return scope.skyblock().featureBlocked(player.getUniqueId(), CLAIM);
    }

    /** False while RoyalSkyblock is still loading the player's profile. */
    public boolean profileLoaded(Player player) {
        return scope.now(player.getUniqueId()).ready();
    }
}
