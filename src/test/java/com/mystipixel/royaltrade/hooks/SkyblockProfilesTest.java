package com.mystipixel.royaltrade.hooks;

import com.mystipixel.royalskyblock.api.ProfilePreSwitchEvent;
import com.mystipixel.royalskyblock.api.ProfileSwitchEvent;
import com.mystipixel.royalskyblock.api.RoyalSkyblockApi;
import com.mystipixel.royaltrade.api.TradeAcceptEvent;
import com.mystipixel.royaltrade.api.TradeRequestEvent;
import com.mystipixel.royaltrade.api.TradeSettleEvent;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SkyblockProfilesTest {

    final Plugin plugin = mock(Plugin.class);
    final Player player = mock(Player.class);
    final SkyblockProfiles.Handler handler = mock(SkyblockProfiles.Handler.class);
    final SkyblockProfiles profiles = new SkyblockProfiles(plugin);
    final Map<Class<?>, EventExecutor> listeners = new HashMap<>();

    @BeforeEach
    void setup() {
        RoyalSkyblockApi.GATED.clear();
        RoyalSkyblockApi.blocked = false;
        RoyalSkyblockApi.active = null;
        RoyalSkyblockApi.NOTES.clear();
        RoyalSkyblockApi.PROFILES.clear();
        Server server = mock(Server.class);
        PluginManager plugins = mock(PluginManager.class);
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        when(plugin.getServer()).thenReturn(server);
        when(server.getPluginManager()).thenReturn(plugins);
        doAnswer(call -> listeners.put(call.getArgument(0), call.getArgument(3)))
                .when(plugins).registerEvent(any(), any(), any(), any(), any(), anyBoolean());
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        profiles.connect(handler);                   // no RoyalSkyblock yet
    }

    private void fire(Event event) throws Exception {
        listeners.get(event.getClass()).execute(profiles, event);
    }

    @Test
    void everyStepOfATradeIsGated() {
        profiles.connect(getClass().getClassLoader());
        assertEquals(Map.of(TradeRequestEvent.class, "trade", TradeAcceptEvent.class, "trade",
                TradeSettleEvent.class, "trade"), RoyalSkyblockApi.GATED);
        assertTrue(profiles.announcesProfiles());
        assertFalse(profiles.claimBlocked(player));
        assertFalse(profiles.profileLoaded(player));
        RoyalSkyblockApi.blocked = true;
        RoyalSkyblockApi.active = UUID.randomUUID();
        assertTrue(profiles.claimBlocked(player));
        assertTrue(profiles.profileLoaded(player));
    }

    @Test
    void aProfileChangeWaitsOnlyWhenItCan() throws Exception {
        profiles.connect(getClass().getClassLoader());
        ProfilePreSwitchEvent asked = new ProfilePreSwitchEvent(player, false);
        fire(asked);
        assertFalse(asked.isCancelled());
        when(handler.leaving(player, false)).thenReturn("wait");
        fire(asked);
        assertTrue(asked.isCancelled());
        assertEquals("wait", asked.denyMessage);
        fire(new ProfilePreSwitchEvent(player, true));
        verify(handler).leaving(player, true);
        fire(new ProfileSwitchEvent(player));
        verify(handler).entered(player);
    }

    @Test
    void withoutTheApiNothingIsBlocked() {
        profiles.connect(new ClassLoader(null) { });
        assertFalse(profiles.announcesProfiles());
        assertFalse(profiles.claimBlocked(player));
        assertTrue(profiles.profileLoaded(player));
    }

    @Test
    void notesAreKeptWithTheProfile() throws Exception {
        profiles.connect(getClass().getClassLoader());
        UUID id = player.getUniqueId();
        assertTrue(profiles.hasProfiles());
        assertNull(profiles.read(id, "royaltrade:x"));                 // still loading
        assertFalse(profiles.write(id, "royaltrade:x", "in=a"));

        UUID first = RoyalSkyblockApi.active = UUID.randomUUID();
        assertEquals(first, profiles.profile(id));
        assertEquals("", profiles.read(id, "royaltrade:x"));
        assertTrue(profiles.write(id, "royaltrade:x", "in=a"));
        RoyalSkyblockApi.active = UUID.randomUUID();
        assertEquals("", profiles.read(id, "royaltrade:x"));

        RoyalSkyblockApi.PROFILES.add(new RoyalSkyblockApi.Info(first, "Apple"));
        assertEquals(Map.of(first, "Apple"), profiles.names(id).get());
    }

    @Test
    void withoutRoyalSkyblockNotesAreKeptInThePlayersOwnFile() {
        UUID id = player.getUniqueId();
        Map<Object, Object> stored = new HashMap<>();
        PersistentDataContainer own = mock(PersistentDataContainer.class);
        when(own.getOrDefault(any(), any(), any())).thenAnswer(call ->
                stored.getOrDefault(call.getArgument(0), call.getArgument(2)));
        doAnswer(call -> stored.put(call.getArgument(0), call.getArgument(2))).when(own).set(any(), any(), any());
        doAnswer(call -> stored.remove(call.getArgument(0))).when(own).remove(any());
        when(player.getPersistentDataContainer()).thenReturn(own);
        PluginManager plugins = mock(PluginManager.class);
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(plugins);
            assertNull(profiles.read(id, "royaltrade:x"));             // offline
            bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(player);
            assertFalse(profiles.hasProfiles());
            assertNull(profiles.profile(id));
            assertEquals("", profiles.read(id, "royaltrade:x"));
            assertTrue(profiles.write(id, "royaltrade:x", "in=a"));
            assertEquals("in=a", profiles.read(id, "royaltrade:x"));
            assertTrue(profiles.write(id, "royaltrade:x", ""));
            assertTrue(stored.isEmpty());

            // a RoyalSkyblock that is off, or too old: the player's own file is not where the inventory comes from
            when(plugins.getPlugin("RoyalSkyblock")).thenReturn(mock(Plugin.class));
            assertNull(profiles.read(id, "royaltrade:x"));
            assertFalse(profiles.write(id, "royaltrade:x", "in=a"));
            assertTrue(profiles.hasProfiles());
        }
    }
}
