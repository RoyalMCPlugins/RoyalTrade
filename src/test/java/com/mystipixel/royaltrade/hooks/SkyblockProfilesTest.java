package com.mystipixel.royaltrade.hooks;

import com.mystipixel.royalcommon.profile.ProfileKey;
import com.mystipixel.royalcommon.profile.ProfileRows;
import com.mystipixel.royalcommon.profile.ProfileScope;
import com.mystipixel.royalcommon.profile.Skyblock;
import com.mystipixel.royalcommon.profile.testing.PretendSkyblock;
import com.mystipixel.royalskyblock.api.RoyalSkyblockApi;
import com.mystipixel.royaltrade.api.TradeAcceptEvent;
import com.mystipixel.royaltrade.api.TradeRequestEvent;
import com.mystipixel.royaltrade.api.TradeSettleEvent;
import com.mystipixel.royaltrade.data.SavedNotes;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SkyblockProfilesTest {

    private static final String KEY = "royaltrade:x";

    @TempDir Path plugins;
    final Logger logger = Logger.getLogger("SkyblockProfilesTest");
    final Player player = mock(Player.class);
    final UUID id = UUID.randomUUID();
    final Map<Object, Object> own = new HashMap<>();
    final SkyblockProfiles.Handler handler = mock(SkyblockProfiles.Handler.class);
    MockedStatic<Bukkit> bukkit;
    SkyblockProfiles profiles;

    @BeforeEach
    void setup() {
        logger.setLevel(Level.OFF);
        when(player.getUniqueId()).thenReturn(id);
        PersistentDataContainer data = mock(PersistentDataContainer.class);
        when(data.getOrDefault(any(), any(), any())).thenAnswer(call ->
                own.getOrDefault(call.getArgument(0), call.getArgument(2)));
        doAnswer(call -> own.put(call.getArgument(0), call.getArgument(2))).when(data).set(any(), any(), any());
        doAnswer(call -> own.remove(call.getArgument(0))).when(data).remove(any());
        when(player.getPersistentDataContainer()).thenReturn(data);
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(player);
    }

    @AfterEach
    void close() {
        bukkit.close();
    }

    // a server start; the folder remembers what earlier ones saw
    private void start(Skyblock skyblock, boolean hasProfileItems) throws Exception {
        Path folder = Files.createDirectories(plugins.resolve("RoyalTrade"));
        Plugin plugin = mock(Plugin.class);
        when(plugin.getDataFolder()).thenReturn(folder.toFile());
        when(plugin.getLogger()).thenReturn(logger);
        profiles = new SkyblockProfiles(plugin);
        profiles.start(handler, () -> hasProfileItems, ProfileScope.builder(folder.toFile(), logger).skyblock(skyblock));
    }

    @Test
    void everyStepOfATradeIsGated() {
        RoyalSkyblockApi.GATED.clear();
        new SkyblockProfiles(mock(Plugin.class)).gate(getClass().getClassLoader());
        assertEquals(Map.of(TradeRequestEvent.class, "trade", TradeAcceptEvent.class, "trade",
                TradeSettleEvent.class, "trade"), RoyalSkyblockApi.GATED);
    }

    @Test
    void withoutRoyalSkyblockEverythingIsThePlayers() throws Exception {
        start(new PretendSkyblock(Skyblock.State.ABSENT), false);
        assertTrue(profiles.isPerPlayer());
        assertFalse(profiles.hasProfiles());
        assertFalse(profiles.isClosed(id));
        assertFalse(profiles.claimBlocked(player));
        assertTrue(profiles.profileLoaded(player));
        assertNull(profiles.profile(id));
        assertEquals("", profiles.read(id, KEY));
        assertTrue(profiles.write(id, KEY, "in=a"));
        assertEquals("in=a", profiles.read(id, KEY));
        assertTrue(profiles.write(id, KEY, ""));
        assertTrue(own.isEmpty());
        assertNull(profiles.read(UUID.randomUUID(), KEY));      // offline
    }

    @Test
    void withRoyalSkyblockEverythingIsTheProfiles() throws Exception {
        PretendSkyblock skyblock = new PretendSkyblock();
        start(skyblock, false);
        skyblock.startJoining(id);
        assertFalse(profiles.profileLoaded(player));
        assertFalse(profiles.isClosed(id));                     // only loading
        assertNull(profiles.read(id, KEY));
        assertFalse(profiles.write(id, KEY, "in=a"));

        UUID first = skyblock.create(id, "solo");
        UUID second = skyblock.create(id, "ironman");
        skyblock.block("ironman", "trade.claim");
        skyblock.join(id, first);
        verify(handler).entered(player);
        assertEquals(first, profiles.profile(id));
        assertTrue(profiles.hasProfiles());
        assertTrue(profiles.write(id, KEY, "in=a"));
        assertFalse(profiles.claimBlocked(player));
        assertTrue(skyblock.switchTo(id, second));
        assertEquals("", profiles.read(id, KEY));
        assertTrue(profiles.claimBlocked(player));
        assertTrue(own.isEmpty());
        assertEquals(2, profiles.names(id).join().size());
    }

    @Test
    void aProfileChangeWaitsOnlyWhenItCan() throws Exception {
        PretendSkyblock skyblock = new PretendSkyblock();
        start(skyblock, false);
        UUID first = skyblock.create(id, "solo");
        UUID second = skyblock.create(id, "solo");
        skyblock.join(id, first);
        when(handler.leaving(player, false)).thenReturn("wait");
        assertFalse(skyblock.switchTo(id, second));
        assertEquals("wait", skyblock.lastDenyMessage());
        skyblock.forceSwitch(id, second);
        verify(handler).leaving(player, true);
        assertEquals(second, profiles.profile(id));
    }

    @Test
    void whatAFormerCoopMemberIsOwedChangesHands() throws Exception {
        PretendSkyblock skyblock = new PretendSkyblock();
        start(skyblock, false);
        UUID owner = UUID.randomUUID();
        UUID coop = skyblock.create(owner, "coop");
        UUID solo = skyblock.create(id, "solo");
        skyblock.addMember(coop, id);
        skyblock.join(id, coop);
        skyblock.kick(coop, id, solo);
        verify(handler).changedHands(ProfileKey.of(id, coop), ProfileKey.of(id, solo), ProfileRows.Why.COOP_PAYOUT);
        skyblock.expire(coop, id);
        verify(handler).changedHands(ProfileKey.of(id, coop), null, null);
    }

    @Test
    void aServerThatUsedProfilesStaysClosedWithoutThemUntilStaffSaySo() throws Exception {
        PretendSkyblock skyblock = new PretendSkyblock();
        start(skyblock, false);
        skyblock.join(id, skyblock.create(id, "solo"));
        profiles.profile(id);

        start(new PretendSkyblock(Skyblock.State.ABSENT), true);
        assertTrue(profiles.isClosed(id));
        assertFalse(profiles.isPerPlayer());
        assertNull(profiles.read(id, KEY));
        assertTrue(profiles.confirmRemoval("admin"));

        start(new PretendSkyblock(Skyblock.State.ABSENT), true);
        assertTrue(profiles.isPerPlayer());
        assertFalse(profiles.isClosed(id));
        assertEquals(SavedNotes.WITHOUT_PROFILES, profiles.profile(id));
        verify(handler, never()).changedHands(any(), any(), any());
    }

    @Test
    void tradingIsClosedWhileRoyalSkyblockIsOffOrTooOld() throws Exception {
        start(new PretendSkyblock(Skyblock.State.OFF), false);
        assertTrue(profiles.isClosed(id));
        assertTrue(profiles.hasProfiles());
        start(new PretendSkyblock(Skyblock.State.TOO_OLD), false);
        assertTrue(profiles.isClosed(id));
    }
}
