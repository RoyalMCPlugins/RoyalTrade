package com.mystipixel.royaltrade.hooks;

import com.mystipixel.royalskyblock.api.ProfilePreSwitchEvent;
import com.mystipixel.royalskyblock.api.ProfileSwitchEvent;
import com.mystipixel.royalskyblock.api.RoyalSkyblockApi;
import com.mystipixel.royaltrade.api.TradeAcceptEvent;
import com.mystipixel.royaltrade.api.TradeRequestEvent;
import com.mystipixel.royaltrade.api.TradeSettleEvent;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SkyblockProfilesTest {

    final Plugin plugin = mock(Plugin.class);
    final Player player = mock(Player.class);
    final SkyblockProfiles.Handler handler = mock(SkyblockProfiles.Handler.class);
    final SkyblockProfiles profiles = new SkyblockProfiles(plugin, handler);
    final Map<Class<?>, EventExecutor> listeners = new HashMap<>();

    @BeforeEach
    void setup() {
        RoyalSkyblockApi.GATED.clear();
        RoyalSkyblockApi.blocked = false;
        RoyalSkyblockApi.active = null;
        Server server = mock(Server.class);
        PluginManager plugins = mock(PluginManager.class);
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        when(plugin.getServer()).thenReturn(server);
        when(server.getPluginManager()).thenReturn(plugins);
        doAnswer(call -> listeners.put(call.getArgument(0), call.getArgument(3)))
                .when(plugins).registerEvent(any(), any(), any(), any(), any(), anyBoolean());
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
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
}
