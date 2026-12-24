package com.mystipixel.royaltrade.hooks;

import com.mystipixel.royaltrade.api.TradeAcceptEvent;
import com.mystipixel.royaltrade.api.TradeRequestEvent;
import com.mystipixel.royaltrade.api.TradeSettleEvent;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;

import java.lang.reflect.Method;
import java.util.List;
import java.util.UUID;
import java.util.logging.Level;

/**
 * RoyalSkyblock's profiles: keeps gamemodes that block trading (Ironman) out of every step of a trade, and
 * ends a trade before a player changes profile. By reflection, so there is no build-time dependency.
 * Does nothing without RoyalSkyblock, and only what the installed version supports with an older one.
 */
public final class SkyblockProfiles implements Listener {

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
    private final Handler handler;
    private Method featureBlocked;
    private Method activeProfile;
    private boolean announcesProfiles;

    public SkyblockProfiles(Plugin plugin, Handler handler) {
        this.plugin = plugin;
        this.handler = handler;
    }

    /** Hooks into RoyalSkyblock if it is enabled now; {@link #onEnable} catches one that comes later. */
    public void connect() {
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
        } catch (ClassNotFoundException | NoSuchMethodException older) {
            plugin.getLogger().info("This RoyalSkyblock can't check trades itself; it only blocks the typed"
                    + " /trade command on profiles that may not trade.");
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
        announcesProfiles = false;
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
