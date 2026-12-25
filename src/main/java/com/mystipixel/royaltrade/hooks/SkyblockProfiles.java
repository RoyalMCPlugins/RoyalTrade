package com.mystipixel.royaltrade.hooks;

import com.mystipixel.royaltrade.api.TradeAcceptEvent;
import com.mystipixel.royaltrade.api.TradeRequestEvent;
import com.mystipixel.royaltrade.api.TradeSettleEvent;
import com.mystipixel.royaltrade.data.SavedNotes;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.logging.Level;

/**
 * RoyalSkyblock's profiles: keeps gamemodes that block trading (Ironman) out of every step of a trade, and
 * ends a trade before a player changes profile. Also where {@link SavedNotes} are kept: with the profile, or in the
 * player's own file on a server without RoyalSkyblock. By reflection, so there is no build-time dependency.
 * Does nothing without RoyalSkyblock, and only what the installed version supports with an older one.
 */
public final class SkyblockProfiles implements Listener, SavedNotes {

    private static final String PLUGIN = "RoyalSkyblock";
    private static final String API = "com.mystipixel.royalskyblock.api.";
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
    }

    private final Plugin plugin;
    private Handler handler;
    private volatile Method featureBlocked;
    private volatile Method activeProfile;
    private Method readNote;
    private Method writeNote;
    private Method profilesOf;
    private boolean announcesProfiles;

    public SkyblockProfiles(Plugin plugin) {
        this.plugin = plugin;
    }

    /** Hooks into RoyalSkyblock if it is enabled now; {@link #onEnable} catches one that comes later. */
    public void connect(Handler handler) {
        this.handler = handler;
        Plugin skyblock = plugin.getServer().getPluginManager().getPlugin(PLUGIN);
        if (skyblock != null && skyblock.isEnabled()) {
            connect(skyblock.getClass().getClassLoader());
        }
    }

    void connect(ClassLoader loader) {
        disconnect();
        try {
            Class<?> api = Class.forName(API + "RoyalSkyblockApi", true, loader);
            Method gate = api.getMethod("gate", Class.class, String.class);
            for (Class<? extends Event> type : GATED) {
                if (!Boolean.TRUE.equals(gate.invoke(null, type, FEATURE))) {
                    plugin.getLogger().warning("RoyalSkyblock did not accept " + type.getSimpleName()
                            + "; profiles that may not trade are not stopped there.");
                }
            }
            featureBlocked = api.getMethod("featureBlocked", UUID.class, String.class);
            activeProfile = api.getMethod("activeProfileId", UUID.class);
            profilesOf = api.getMethod("profilesOf", UUID.class);
            readNote = api.getMethod("profileNote", UUID.class, String.class);
            writeNote = api.getMethod("setProfileNote", UUID.class, String.class, String.class);
        } catch (ClassNotFoundException | NoSuchMethodException older) {
            if (featureBlocked == null) {
                plugin.getLogger().info("This RoyalSkyblock can't check trades itself; it only blocks the typed"
                        + " /trade command on profiles that may not trade.");
            }
            Plugin skyblock = plugin.getServer().getPluginManager().getPlugin(PLUGIN);
            plugin.getLogger().warning("RoyalSkyblock " + (skyblock == null ? "" : skyblock.getPluginMeta().getVersion()
                    + " ") + "is older than this RoyalTrade needs. Trading works, but after a server crash the last"
                    + " trades can't be restored exactly. Update RoyalSkyblock.");
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            plugin.getLogger().log(Level.WARNING, "Could not hook into RoyalSkyblock's profile rules", e);
        }
        boolean leaving = listen(loader, "ProfilePreSwitchEvent", this::onLeaving);
        announcesProfiles = listen(loader, "ProfileSwitchEvent", event -> handler.entered(player(event))) && leaving;
    }

    /**
     * RoyalSkyblock is installed but not running, so inventories are not the ones players get back once it is.
     * Trading stays closed until then.
     */
    public static boolean isDown() {
        Plugin skyblock = Bukkit.getPluginManager().getPlugin(PLUGIN);
        return skyblock != null && !skyblock.isEnabled();
    }

    private void disconnect() {
        featureBlocked = null;
        activeProfile = null;
        profilesOf = null;
        readNote = null;
        writeNote = null;
        announcesProfiles = false;
    }

    private static boolean installed() {
        return Bukkit.getPluginManager().getPlugin(PLUGIN) != null;
    }

    @Override
    public UUID profile(UUID player) {
        Method method = activeProfile;
        return method != null && ask(method, player) instanceof UUID id ? id : null;
    }

    @Override
    public boolean hasProfiles() {
        // one that is too old to say which profile someone is on counts as none, or nothing could be collected
        return activeProfile != null || isDown();
    }

    @Override
    public boolean supported() {
        return readNote != null || !installed();
    }

    @Override
    public String read(UUID player, String key) {
        if (readNote != null) {
            return ask(readNote, player, key) instanceof String note ? note : null;
        }
        // with RoyalSkyblock the inventory doesn't come from the player's own file
        PersistentDataContainer own = installed() ? null : own(player);
        return own == null ? null : own.getOrDefault(ownKey(key), PersistentDataType.STRING, "");
    }

    @Override
    public boolean write(UUID player, String key, String note) {
        if (writeNote != null) {
            return Boolean.TRUE.equals(ask(writeNote, player, key, note));
        }
        PersistentDataContainer own = installed() ? null : own(player);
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
        if (profilesOf == null || !(ask(profilesOf, player) instanceof CompletableFuture<?> answer)) {
            return CompletableFuture.completedFuture(Map.of());
        }
        return answer.thenApply(list -> ((List<?>) list).stream()
                        .collect(Collectors.toMap(profile -> (UUID) get(profile, "id"),
                                profile -> String.valueOf(get(profile, "name")), (first, second) -> first)))
                .exceptionally(error -> {
                    plugin.getLogger().log(Level.WARNING, "Could not read a player's profiles", error);
                    return Map.of();
                });
    }

    private static Object get(Object record, String name) {
        try {
            return record.getClass().getMethod(name).invoke(record);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Whether {@link Handler#entered} also runs on join, once the profile's inventory is there. */
    public boolean announcesProfiles() {
        return announcesProfiles;
    }

    /** A RoyalSkyblock that can only stop a typed {@code /trade}, so trades must not start any other way. */
    public boolean onlyStopsCommands() {
        Plugin skyblock = plugin.getServer().getPluginManager().getPlugin(PLUGIN);
        return featureBlocked == null && skyblock != null;
    }

    /** Whether the player's profile may not take trade items. Also true while the profile is loading. */
    public boolean claimBlocked(Player player) {
        return featureBlocked != null && Boolean.TRUE.equals(ask(featureBlocked, player.getUniqueId(), CLAIM));
    }

    /** False while RoyalSkyblock is still loading the player's profile. */
    public boolean profileLoaded(Player player) {
        return activeProfile == null || ask(activeProfile, player.getUniqueId()) != null;
    }

    @EventHandler
    public void onEnable(PluginEnableEvent event) {
        if (event.getPlugin().getName().equals(PLUGIN)) {
            connect(event.getPlugin().getClass().getClassLoader());
        }
    }

    @EventHandler
    public void onDisable(PluginDisableEvent event) {
        if (event.getPlugin().getName().equals(PLUGIN)) {
            disconnect();
        }
    }

    private void onLeaving(Event event) throws ReflectiveOperationException {
        boolean forced = (boolean) event.getClass().getMethod("isForced").invoke(event);
        String wait = handler.leaving(player(event), forced);
        if (wait != null && !forced) {
            ((Cancellable) event).setCancelled(true);
            event.getClass().getMethod("setDenyMessage", String.class).invoke(event, wait);
        }
    }

    private interface Action {
        void run(Event event) throws ReflectiveOperationException;
    }

    // false when this RoyalSkyblock doesn't have the event
    private boolean listen(ClassLoader loader, String name, Action action) {
        try {
            Class<? extends Event> type = Class.forName(API + name, true, loader).asSubclass(Event.class);
            plugin.getServer().getPluginManager().registerEvent(type, this, EventPriority.NORMAL, (listener, event) -> {
                if (!type.isInstance(event)) {
                    return;
                }
                try {
                    action.run(event);
                } catch (ReflectiveOperationException e) {
                    plugin.getLogger().log(Level.WARNING, "Could not handle RoyalSkyblock's " + name, e);
                }
            }, plugin, true);
            return true;
        } catch (ClassNotFoundException older) {
            return false;
        } catch (RuntimeException | LinkageError e) {
            plugin.getLogger().log(Level.WARNING, "Could not listen to RoyalSkyblock's " + name, e);
            return false;
        }
    }

    private static Player player(Event event) throws ReflectiveOperationException {
        return (Player) event.getClass().getMethod("getPlayer").invoke(event);
    }

    private Object ask(Method method, Object... args) {
        try {
            return method.invoke(null, args);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            plugin.getLogger().log(Level.WARNING, "RoyalSkyblock could not answer " + method.getName(), e);
            return null;
        }
    }
}
