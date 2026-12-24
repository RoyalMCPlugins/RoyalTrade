package com.mystipixel.royaltrade.command;

import com.mystipixel.royaltrade.RoyalTradePlugin;
import com.mystipixel.royaltrade.data.Escrow;
import com.mystipixel.royaltrade.message.MessageManager;
import com.mystipixel.royaltrade.trade.TradeManager;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.*;
import org.mockito.MockedStatic;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class TradeCommandTest {
    RoyalTradePlugin plugin;
    MessageManager messages;
    TradeManager trades;
    TradeCommand command;
    Player sender, target;
    MockedStatic<Bukkit> bukkit;

    private static Player player(String name) {
        Player p = mock(Player.class);
        when(p.getUniqueId()).thenReturn(UUID.randomUUID());
        when(p.getName()).thenReturn(name);
        when(p.isOnline()).thenReturn(true);
        when(p.hasPermission(TradeCommand.TRADE_PERMISSION)).thenReturn(true);
        return p;
    }

    @BeforeEach void setup() {
        plugin = mock(RoyalTradePlugin.class);
        messages = mock(MessageManager.class);
        trades = mock(TradeManager.class);
        when(plugin.messages()).thenReturn(messages);
        when(plugin.trades()).thenReturn(trades);
        command = new TradeCommand(plugin);
        sender = player("sender");
        target = player("target");
        when(sender.canSee(target)).thenReturn(true);
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(() -> Bukkit.getPlayerExact("target")).thenReturn(target);
    }
    @AfterEach void close() { bukkit.close(); }

    private void run(String arg) {
        command.onCommand(sender, null, "trade", new String[]{arg});
    }

    @Test void aPlayerWithoutTheTradePermissionCannotTrade() {
        when(sender.hasPermission(TradeCommand.TRADE_PERMISSION)).thenReturn(false);
        run("target");
        verify(messages).send(sender, "no-permission");
        verify(trades, never()).request(any(), any(), anyLong());
    }
    @Test void nobodyCanTradeWithAPlayerWithoutTheTradePermission() {
        when(target.hasPermission(TradeCommand.TRADE_PERMISSION)).thenReturn(false);
        run("target");
        verify(messages).send(sender, "they-cannot-trade", Map.of("player", "target"));
        verify(trades, never()).request(any(), any(), anyLong());
    }
    @Test void claimingNeedsNoTradePermission() {
        when(sender.hasPermission(TradeCommand.TRADE_PERMISSION)).thenReturn(false);
        Escrow escrow = mock(Escrow.class);
        when(plugin.escrow()).thenReturn(escrow);
        when(escrow.pendingFor(sender.getUniqueId())).thenReturn(List.of());
        run("claim");
        verify(messages).send(sender, "claim-nothing");
        verify(messages, never()).send(sender, "no-permission");
    }
}
