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
    @Test void theHistoryCommandsSayWhenItIsOff() {
        assertTrue(run("log someone"));
        verify(messages).send(admin, "history-off");
        assertFalse(run("log"));                             // a player may be called that
    }
}
