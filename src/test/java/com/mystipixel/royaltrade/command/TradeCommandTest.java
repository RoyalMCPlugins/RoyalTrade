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
        when(messages.raw(any())).thenReturn("");
        when(plugin.messages()).thenReturn(messages);
        when(plugin.trades()).thenReturn(trades);
        when(plugin.econGuard()).thenReturn(mock(com.mystipixel.royaltrade.hooks.EconGuardHook.class));
        when(plugin.profiles()).thenReturn(profiles);
        command = new TradeCommand(plugin);
        sender = player("sender");
        target = player("target");
        when(sender.canSee(target)).thenReturn(true);
        bukkit = mockStatic(Bukkit.class);
        cancelling(false);
        when(plugin.econGuard().allow(any())).thenReturn(true);
        when(plugin.toggles()).thenReturn(mock(com.mystipixel.royaltrade.data.TradeToggles.class));
        when(plugin.gui()).thenReturn(mock(com.mystipixel.royaltrade.gui.TradeGui.class));
        bukkit.when(() -> Bukkit.getPlayerExact("target")).thenReturn(target);
    }
    private org.bukkit.plugin.PluginManager cancelling(boolean cancel) {
        org.bukkit.plugin.PluginManager plugins = mock(org.bukkit.plugin.PluginManager.class);
        doAnswer(call -> { ((org.bukkit.event.Cancellable) call.getArgument(0)).setCancelled(cancel); return null; })
                .when(plugins).callEvent(any());
        bukkit.when(Bukkit::getPluginManager).thenReturn(plugins);
        return plugins;
    }
    @AfterEach void close() { bukkit.close(); }

    private void run(String arg) {
        command.onCommand(sender, null, "trade", new String[]{arg});
    }

    @Test void aVanishedPlayerAnswersLikeAnOfflineOne() {
        when(sender.canSee(target)).thenReturn(false);
        run("target");
        verify(messages).send(sender, "no-such-player");
        verify(trades, never()).request(any(), any(), anyLong());
    }
    @Test void aVanishedPlayersOwnRequestCanBeAccepted() {
        when(sender.canSee(target)).thenReturn(false);
        when(trades.hasRequest(eq(sender), eq(target), anyLong())).thenReturn(true);
        run("target");
        verify(messages, never()).send(sender, "no-such-player");
    }
    @Test void aVanishedPlayerIsNotTabCompleted() {
        when(sender.canSee(target)).thenReturn(false);
        Player visible = player("tamer");
        when(sender.canSee(visible)).thenReturn(true);
        Escrow escrow = mock(Escrow.class);
        when(plugin.escrow()).thenReturn(escrow);
        when(escrow.pendingFor(any())).thenReturn(List.of());
        bukkit.when(Bukkit::getOnlinePlayers).thenReturn((java.util.Collection) List.of(sender, target, visible));
        assertEquals(List.of("tamer"), command.onTabComplete(sender, null, "trade", new String[]{"ta"}));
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
    @Test void aRequestIsSentUnlessAnotherPluginStopsIt() {
        cancelling(true);
        run("target");
        verify(trades, never()).request(any(), any(), anyLong());
        verifyNoInteractions(messages);                      // whoever stopped it says why
        cancelling(false);
        run("target");
        verify(trades).request(eq(sender), eq(target), anyLong());
    }
    @Test void acceptingOpensTheTradeUnlessAnotherPluginStopsIt() {
        when(trades.hasRequest(eq(sender), eq(target), anyLong())).thenReturn(true);
        cancelling(true);
        run("target");
        verify(trades, never()).open(any(), any());
        cancelling(false);
        run("target");
        verify(trades).open(sender, target);
    }
    @Test void withReachesAPlayerNamedLikeASubcommand() {
        Player toggle = player("toggle");
        when(sender.canSee(toggle)).thenReturn(true);
        bukkit.when(() -> Bukkit.getPlayerExact("toggle")).thenReturn(toggle);
        command.onCommand(sender, null, "trade", new String[]{"with", "toggle"});
        verify(trades).request(eq(sender), eq(toggle), anyLong());
        verify(plugin.toggles(), never()).toggle(any());
    }
    @Test void denyingClearsTheRequestAndTellsBoth() {
        when(trades.hasRequest(eq(sender), eq(target), anyLong())).thenReturn(true);
        command.onCommand(sender, null, "trade", new String[]{"deny", "target"});
        verify(trades).clearRequest(sender, target);
        verify(messages).send(sender, "request-denied", Map.of("player", "target"));
        verify(messages).send(target, "request-was-denied", Map.of("player", "sender"));
    }
    @Test void denyingWithoutARequestTellsTheOtherPlayerNothing() {
        command.onCommand(sender, null, "trade", new String[]{"deny", "target"});
        verify(messages).send(sender, "no-request", Map.of("player", "target"));
        verifyNoMoreInteractions(messages);
    }
    final com.mystipixel.royaltrade.hooks.SkyblockProfiles profiles = mock(com.mystipixel.royaltrade.hooks.SkyblockProfiles.class);
    private org.bukkit.event.player.PlayerInteractEntityEvent click(boolean enabled) {
        when(plugin.rules()).thenReturn(new com.mystipixel.royaltrade.config.TradeRules(0, 0, 0, enabled, false, false));
        when(sender.isSneaking()).thenReturn(true);
        UUID id = target.getUniqueId();
        bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(target);
        var event = new org.bukkit.event.player.PlayerInteractEntityEvent(sender, target);
        command.onClickPlayer(event);
        return event;
    }
    @Test void sneakClickingAsksToTradeOnlyWhenEnabled() {
        assertFalse(click(false).isCancelled());
        verify(trades, never()).request(any(), any(), anyLong());
        assertTrue(click(true).isCancelled());
        verify(trades).request(eq(sender), eq(target), anyLong());
    }
    @Test void sneakClickingComesBeforeIslandProtection() throws Exception {
        var handler = TradeCommand.class.getMethod("onClickPlayer", org.bukkit.event.player.PlayerInteractEntityEvent.class)
                .getAnnotation(org.bukkit.event.EventHandler.class);
        assertEquals(org.bukkit.event.EventPriority.LOWEST, handler.priority());     // RoyalSkyblock refuses at LOW
    }
    @Test void nothingIsTradedWhileTradingIsClosed() {
        when(profiles.isClosed(sender.getUniqueId())).thenReturn(true);
        assertTrue(click(true).isCancelled());
        verify(messages).send(sender, "trading-closed");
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
