package com.mystipixel.royaltrade.command;

import com.mystipixel.royaltrade.RoyalTradePlugin;
import com.mystipixel.royaltrade.data.Escrow;
import com.mystipixel.royaltrade.message.MessageManager;
import com.mystipixel.royaltrade.trade.TradeManager;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.junit.jupiter.api.*;
import org.mockito.MockedStatic;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StaffCommandTest {
    RoyalTradePlugin plugin = mock(RoyalTradePlugin.class);
    MessageManager messages = mock(MessageManager.class);
    TradeManager trades = mock(TradeManager.class);
    CommandSender admin = mock(CommandSender.class);
    StaffCommand command = new StaffCommand(plugin);
    UUID receipt = UUID.randomUUID();
    MockedStatic<Bukkit> bukkit;

    @BeforeEach void setup() {
        Escrow escrow = mock(Escrow.class);
        when(plugin.messages()).thenReturn(messages);
        when(plugin.trades()).thenReturn(trades);
        when(plugin.escrow()).thenReturn(escrow);
        when(admin.getName()).thenReturn("admin");
        when(admin.hasPermission(anyString())).thenReturn(true);
        Properties held = new Properties();
        held.setProperty("owner", UUID.randomUUID().toString());
        held.setProperty("other", UUID.randomUUID().toString());
        held.setProperty("reason", "trade:" + UUID.randomUUID());
        when(trades.holds()).thenReturn(Map.of(receipt, held));
        OfflinePlayer unknown = mock(OfflinePlayer.class);
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(() -> Bukkit.getOfflinePlayer(any(UUID.class))).thenReturn(unknown);
    }
    @AfterEach void close() { bukkit.close(); }

    private boolean run(String line) {
        return command.run(admin, line.split(" "));
    }

    @Test void resolvingTakesTheSameCommandTwice() {
        String id = receipt.toString().substring(0, 8);
        run("admin resolve " + id + " return checked by hand");
        run("admin resolve " + id + " deliver checked by hand");      // another choice asks again
        verify(trades, never()).resolve(any(), any(), any(), any());
        run("admin resolve " + id + " deliver checked by hand");
        verify(trades).resolve(receipt, Escrow.Held.DELIVER, "admin", "checked by hand");
        verify(messages).send(admin, "resolved", Map.of("id", id));
    }
    @Test void resolvingNeedsANoteAndAKnownHold() {
        run("admin resolve " + receipt + " return");
        verify(messages).send(admin, "admin-usage");
        run("admin resolve nope return a note");
        verify(messages).send(admin, "hold-unknown", Map.of("id", "nope"));
        verify(trades, never()).resolve(any(), any(), any(), any());
    }
    @Test void withoutThePermissionTheWordsArePlayerNames() {
        when(admin.hasPermission(anyString())).thenReturn(false);
        assertFalse(run("admin"));
        assertFalse(run("log someone"));
        assertEquals(List.of(), command.complete(admin, new String[]{""}));
    }
    @Test void removingRoyalSkyblockIsConfirmedOnPurpose() throws Exception {
        var profiles = mock(com.mystipixel.royaltrade.hooks.SkyblockProfiles.class);
        when(plugin.profiles()).thenReturn(profiles);
        run("admin skyblock-removed");
        verify(profiles, never()).confirmRemoval(any());
        verify(messages).send(admin, "skyblock-removed-explain");
        run("admin skyblock-removed confirm");
        verify(messages).send(admin, "skyblock-removed-still-here");
        when(profiles.confirmRemoval("admin")).thenReturn(true);
        run("admin skyblock-removed confirm");
        verify(messages).send(admin, "skyblock-removed-confirmed");
    }
    @Test void owedItemsInTheDatabaseAreCountedToo() {
        UUID ann = UUID.randomUUID();
        var sync = mock(com.mystipixel.royaltrade.data.OwedSync.class);
        when(plugin.sync()).thenReturn(sync);
        when(plugin.escrow().outstanding()).thenReturn(Map.of(ann, 2));
        when(sync.outstanding()).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(Map.of(ann, 3)));
        run("admin owed");
        verify(messages).send(admin, "owed-entry", Map.of("player", ann.toString(), "count", "5"));
        run("admin storage");
        verify(messages).send(admin, "storage-mysql", Map.of("count", "3"));
        when(sync.outstanding()).thenReturn(java.util.concurrent.CompletableFuture.failedFuture(new java.sql.SQLException()));
        run("admin owed");
        verify(messages).send(admin, "storage-unreachable");
        verify(messages).send(admin, "owed-entry", Map.of("player", ann.toString(), "count", "2"));
    }
    @Test void doubtfulItemsAreOnlyHandedOutOnPurpose() {
        UUID ann = UUID.randomUUID(), solo = UUID.randomUUID();
        var profiles = mock(com.mystipixel.royaltrade.hooks.SkyblockProfiles.class);
        when(plugin.profiles()).thenReturn(profiles);
        when(profiles.names(ann)).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(Map.of(solo, "Solo")));
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; }).when(plugin).onMainThread(any());
        when(plugin.escrow().waitingElsewhere(ann)).thenReturn(java.util.Set.of(UUID.randomUUID()));
        when(plugin.escrow().doubtful(ann, java.util.Set.of(solo))).thenReturn(Collections.singletonList(null));
        var known = mock(org.bukkit.OfflinePlayer.class);
        when(known.getUniqueId()).thenReturn(ann);
        bukkit.when(() -> Bukkit.getOfflinePlayerIfCached("Ann")).thenReturn(known);
        run("admin release Ann");
        verify(plugin.escrow()).freeFromProfile(ann, java.util.Set.of(solo), false);
        verify(messages).send(eq(admin), eq("release-doubtful"), anyMap());
        verify(messages, never()).send(eq(admin), eq("release-kept"), anyMap());
        when(plugin.escrow().doubtful(ann, java.util.Set.of(solo))).thenReturn(List.of());
        when(plugin.escrow().freeFromProfile(ann, java.util.Set.of(solo), true)).thenReturn(1);
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getLogger("test"));
        run("admin release Ann doubtful");
        verify(messages).send(admin, "released", Map.of("player", "Ann", "count", "1"));
    }
    @Test void aServerThatLeftItemsInItsDatabaseIsTold() {
        run("admin storage");
        verify(messages).send(admin, "storage-local");
        when(plugin.escrow().usesDatabase()).thenReturn(true);
        run("admin storage export");
        verify(messages).send(admin, "storage-left-behind");
    }
    @Test void theHistoryCommandsSayWhenItIsOff() {
        assertTrue(run("log someone"));
        verify(messages).send(admin, "history-off");
        assertFalse(run("log"));                             // a player may be called that
    }
}
