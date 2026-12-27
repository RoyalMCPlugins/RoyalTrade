package com.mystipixel.royaltrade.trade;

import com.mystipixel.royaltrade.RoyalTradePlugin;
import com.mystipixel.royaltrade.gui.TextInput;
import com.mystipixel.royaltrade.gui.TradeGui;
import com.mystipixel.royaltrade.hooks.EconomyHook;
import com.mystipixel.royaltrade.message.MessageManager;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.scheduler.BukkitScheduler;
import com.mystipixel.royaltrade.data.Escrow;
import org.bukkit.inventory.ItemStack;
import java.util.List;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryView;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import static org.mockito.Mockito.*;

class TradeListenerTest {
    RoyalTradePlugin plugin;
    TradeManager trades;
    TradeListener listener;
    Player a, b;
    TradeSession session;
    TradeManager.Offer offer;
    boolean landsAtOnce = true;
    MockedStatic<Bukkit> bukkit;

    private static Player player(String name) {
        Player p = mock(Player.class);
        when(p.getUniqueId()).thenReturn(UUID.randomUUID());
        when(p.getName()).thenReturn(name);
        InventoryView own = mock(InventoryView.class);          // a player always has a view open
        when(own.getTopInventory()).thenReturn(mock(Inventory.class));
        when(p.getOpenInventory()).thenReturn(own);
        return p;
    }
    private static InventoryCloseEvent closeOf(Player player, Inventory window) {
        InventoryView view = mock(InventoryView.class);
        when(view.getPlayer()).thenReturn(player);
        when(view.getTopInventory()).thenReturn(window);
        return new InventoryCloseEvent(view);
    }
    @SuppressWarnings("unchecked")
    private void flagExpectedClose(Player player, Inventory window) throws ReflectiveOperationException {
        var field = TradeListener.class.getDeclaredField("expectedClose");
        field.setAccessible(true);
        ((Map<UUID, Inventory>) field.get(listener)).put(player.getUniqueId(), window);
    }

    @BeforeEach void setup() {
        plugin = mock(RoyalTradePlugin.class);
        trades = mock(TradeManager.class);
        when(plugin.trades()).thenReturn(trades);
        when(plugin.gui()).thenReturn(mock(TradeGui.class));
        when(plugin.messages()).thenReturn(mock(MessageManager.class));
        when(plugin.profiles()).thenReturn(mock(com.mystipixel.royaltrade.hooks.SkyblockProfiles.class));
        when(plugin.profiles().isPerPlayer()).thenReturn(true);
        listener = new TradeListener(plugin);
        a = player("a"); b = player("b");
        session = new TradeSession(a, b, 1);
        when(trades.sessionOf(a)).thenReturn(session);
        // on record at once, as TradeManager does it
        doAnswer(call -> {
            offer = call.getArgument(3);
            ItemStack stack = call.getArgument(2);
            if (landsAtOnce && offer.take()) {
                session.addItem(session.sideOf(a.getUniqueId()), stack);
                offer.offered();
            }
            return null;
        }).when(trades).offer(any(), any(), any(), any());
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::getPluginManager).thenReturn(mock(org.bukkit.plugin.PluginManager.class));
        bukkit.when(() -> Bukkit.getPlayer(a.getUniqueId())).thenReturn(a);
        bukkit.when(() -> Bukkit.getPlayer(b.getUniqueId())).thenReturn(b);
    }
    @AfterEach void close() { bukkit.close(); }

    @Test void closingTheWindowWeClosedDoesNotCancel() throws Exception {
        Inventory window = mock(Inventory.class);
        flagExpectedClose(a, window);
        listener.onClose(closeOf(a, window));
        verify(trades, never()).cancel(any());
    }
    @Test void aStaleFlagForAnOldWindowDoesNotSwallowANewWindowsClose() throws Exception {
        flagExpectedClose(a, mock(Inventory.class));
        listener.onClose(closeOf(a, mock(Inventory.class)));
        verify(trades).cancel(session);
    }
    @Test void theFlagIsSpentEvenWhenItDoesNotMatch() throws Exception {
        flagExpectedClose(a, mock(Inventory.class));
        listener.onClose(closeOf(a, mock(Inventory.class)));
        listener.onClose(closeOf(a, mock(Inventory.class)));
        verify(trades, times(2)).cancel(session);
    }

    @SuppressWarnings("unchecked")
    private Consumer<String> askForCoins(TextInput input, Inventory window) throws ReflectiveOperationException {
        when(plugin.textInput()).thenReturn(input);
        EconomyHook economy = mock(EconomyHook.class);
        when(economy.isPresent()).thenReturn(true);
        when(plugin.economy()).thenReturn(economy);
        when(plugin.gui().viewOf(a)).thenReturn(window);
        when(plugin.messages().raw(anyString())).thenReturn("");
        var prompt = TradeListener.class.getDeclaredMethod("promptCoins", Player.class, TradeSession.class);
        prompt.setAccessible(true);
        prompt.invoke(listener, a, session);
        ArgumentCaptor<Consumer<String>> callback = ArgumentCaptor.forClass(Consumer.class);
        verify(input).request(eq(a), anyList(), callback.capture());
        return callback.getValue();
    }
    // the screen-free and other-menu cases read InventoryType, which needs a running server
    @Test void noAnswerAfterDyingCancelsTheTrade() throws Exception {
        Consumer<String> callback = askForCoins(mock(TextInput.class), mock(Inventory.class));
        when(a.isOnline()).thenReturn(true);
        when(a.isDead()).thenReturn(true);
        Escrow escrow = mock(Escrow.class);
        when(plugin.escrow()).thenReturn(escrow);
        when(escrow.pendingFor(a.getUniqueId())).thenReturn(List.of(mock(ItemStack.class)));
        callback.accept(null);
        verify(trades).cancel(session);
        verify(plugin.messages()).send(a, "cancelled-dead");
        verify(plugin.messages(), never()).send(a, "cancelled");
        verify(a, never()).openInventory(any(Inventory.class));
    }
    @Test void noAnswerAfterTheTradeEndedDoesNothing() throws Exception {
        Consumer<String> callback = askForCoins(mock(TextInput.class), mock(Inventory.class));
        when(trades.sessionOf(a)).thenReturn(null);
        callback.accept(null);
        verify(trades, never()).cancel(any());
        verify(a, never()).openInventory(any(Inventory.class));
    }
    @Test void noAnswerWhileANewerPromptWaitsKeepsTheTradeOpen() throws Exception {
        TextInput input = mock(TextInput.class);
        Consumer<String> callback = askForCoins(input, mock(Inventory.class));
        when(input.isWaiting(a)).thenReturn(true);
        callback.accept(null);
        listener.onClose(closeOf(a, mock(Inventory.class)));
        verify(trades, never()).cancel(any());
        verify(a, never()).openInventory(any(Inventory.class));
    }

    @Test void aLateAnswerFromAnOlderTradesPromptLeavesTheNewTradeAlone() throws Exception {
        Consumer<String> callback = askForCoins(mock(TextInput.class), mock(Inventory.class));
        TradeSession newer = new TradeSession(a, b, 2);
        when(trades.sessionOf(a)).thenReturn(newer);
        when(a.isOnline()).thenReturn(true);
        when(a.isDead()).thenReturn(true);             // not screen-free, which used to cancel
        callback.accept(null);
        callback.accept("100");
        verify(trades, never()).cancel(any());
        verify(trades, never()).persist(any());
    }
    @Test void aClaimWithNothingWaitingSaysSo() {
        Escrow escrow = mock(Escrow.class);
        when(plugin.escrow()).thenReturn(escrow);
        when(escrow.pendingFor(a.getUniqueId())).thenReturn(List.of());
        TradeListener.deliverOwed(plugin, a, true);
        verify(plugin.messages()).send(a, "claim-nothing");
        verify(trades, never()).deliver(any());
    }
    @Test void aClaimHandsOverWhatIsOwed() {
        Escrow escrow = mock(Escrow.class);
        when(plugin.escrow()).thenReturn(escrow);
        when(escrow.pendingFor(a.getUniqueId())).thenReturn(List.of(mock(ItemStack.class)), List.of());
        when(trades.deliver(a)).thenReturn(1);
        TradeListener.deliverOwed(plugin, a, true);
        verify(trades).deliver(a);
        verify(plugin.messages()).send(a, "returned-items");
        verify(plugin.messages(), never()).send(a, "returned-partial");
    }
    @Test void aCancelThatCouldNotReturnEverythingSaysWhereItWent() {
        Escrow escrow = mock(Escrow.class);
        when(plugin.escrow()).thenReturn(escrow);
        when(escrow.pendingFor(a.getUniqueId())).thenReturn(List.of(mock(ItemStack.class)));
        when(escrow.pendingFor(b.getUniqueId())).thenReturn(List.of());
        when(a.isOnline()).thenReturn(true); when(b.isOnline()).thenReturn(true);
        listener.onClose(closeOf(a, mock(Inventory.class)));
        verify(trades).cancel(session);
        verify(plugin.messages()).send(a, "returned-partial");
        verify(plugin.messages(), never()).send(b, "returned-partial");
    }
    @Test void aDeadPlayersHeldItemsWaitForTheRespawnMessage() {
        Escrow escrow = mock(Escrow.class);
        when(plugin.escrow()).thenReturn(escrow);
        when(escrow.pendingFor(a.getUniqueId())).thenReturn(List.of(mock(ItemStack.class)));
        when(a.isOnline()).thenReturn(true); when(a.isDead()).thenReturn(true);
        TradeListener.noteHeldBack(plugin, a);
        verify(plugin.messages(), never()).send(a, "returned-partial");
    }

    private Runnable joinDelivery(Player joined, Escrow escrow) {
        when(plugin.escrow()).thenReturn(escrow);
        when(escrow.pendingFor(joined.getUniqueId())).thenReturn(List.of(mock(ItemStack.class)));
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
        listener.onJoin(new PlayerJoinEvent(joined, (net.kyori.adventure.text.Component) null));
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).runTaskLater(eq(plugin), task.capture(), eq(20L));
        return task.getValue();
    }
    @Test void relogInsideTheDelayDoesNotDeliverToTheOldPlayerObject() {
        Escrow escrow = mock(Escrow.class);
        Runnable firstJoin = joinDelivery(a, escrow);
        Player rejoined = player("a");
        bukkit.when(() -> Bukkit.getPlayer(a.getUniqueId())).thenReturn(rejoined);
        firstJoin.run();
        verify(trades, never()).deliver(any());
    }
    @Test void quitInsideTheDelayLeavesTheItemsOwed() {
        Escrow escrow = mock(Escrow.class);
        Runnable task = joinDelivery(a, escrow);
        bukkit.when(() -> Bukkit.getPlayer(a.getUniqueId())).thenReturn(null);
        task.run();
        verify(trades, never()).deliver(any());
    }
    @Test void stillOnlineAfterTheDelayGetsTheItems() {
        Escrow escrow = mock(Escrow.class);
        when(trades.deliver(a)).thenReturn(1);
        joinDelivery(a, escrow).run();
        verify(trades).deliver(a);
    }
    @Test void aPlayerWhoJoinsDeadWaitsForTheirRespawn() {
        Escrow escrow = mock(Escrow.class);
        Runnable task = joinDelivery(a, escrow);
        when(a.isDead()).thenReturn(true);
        task.run();
        verify(trades, never()).deliver(any());
    }
    private Runnable respawnDelivery(Player respawned, Escrow escrow) {
        when(plugin.escrow()).thenReturn(escrow);
        when(escrow.pendingFor(respawned.getUniqueId())).thenReturn(List.of(mock(ItemStack.class)));
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
        listener.onRespawn(new com.destroystokyo.paper.event.player.PlayerPostRespawnEvent(respawned, null,
                false, false, false, org.bukkit.event.player.PlayerRespawnEvent.RespawnReason.DEATH));
        ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).runTaskLater(eq(plugin), task.capture(), eq(1L));
        return task.getValue();
    }
    @Test void anOfferOwedAfterADeathIsHandedBackOnRespawn() {
        Escrow escrow = mock(Escrow.class);
        when(trades.deliver(a)).thenReturn(1);
        respawnDelivery(a, escrow).run();
        verify(trades).deliver(a);
    }
    @Test void aRespawnWithNothingOwedSchedulesNothing() {
        Escrow escrow = mock(Escrow.class);
        when(plugin.escrow()).thenReturn(escrow);
        when(escrow.pendingFor(a.getUniqueId())).thenReturn(List.of());
        BukkitScheduler scheduler = mock(BukkitScheduler.class);
        bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
        listener.onRespawn(new com.destroystokyo.paper.event.player.PlayerPostRespawnEvent(a, null,
                false, false, false, org.bukkit.event.player.PlayerRespawnEvent.RespawnReason.DEATH));
        verifyNoInteractions(scheduler);
    }

    // --- items entering an offer -------------------------------------------------------------

    private InventoryClickEvent bottomClick(ItemStack clicked, boolean cancelledBefore, Inventory bottom) {
        Inventory window = mock(Inventory.class);
        InventoryView view = mock(InventoryView.class);
        when(view.getTopInventory()).thenReturn(window);
        when(plugin.gui().isTradeView(a, window)).thenReturn(true);
        when(plugin.gui().offerCapacity(a)).thenReturn(12);
        InventoryClickEvent event = mock(InventoryClickEvent.class);
        when(event.getWhoClicked()).thenReturn(a);
        when(event.getView()).thenReturn(view);
        when(event.getClickedInventory()).thenReturn(bottom);
        when(bottom.getItem(4)).thenReturn(clicked);
        when(event.getCurrentItem()).thenReturn(clicked);
        when(event.getSlot()).thenReturn(4);
        when(event.isCancelled()).thenReturn(cancelledBefore);
        return event;
    }
    private void blocking(List<String> keys) {
        when(plugin.blockedItems()).thenReturn(com.mystipixel.royaltrade.config.BlockedItems.parse(
                List.of(), keys, java.util.logging.Logger.getLogger("test")));
    }
    private static ItemStack stack(org.bukkit.NamespacedKey... keys) {
        ItemStack stack = mock(ItemStack.class);
        when(stack.clone()).thenReturn(stack);
        org.bukkit.inventory.meta.ItemMeta meta = mock(org.bukkit.inventory.meta.ItemMeta.class);
        org.bukkit.persistence.PersistentDataContainer pdc = mock(org.bukkit.persistence.PersistentDataContainer.class);
        for (org.bukkit.NamespacedKey key : keys) when(pdc.has(key)).thenReturn(true);
        when(pdc.getKeys()).thenReturn(java.util.Set.of(keys));
        when(meta.getPersistentDataContainer()).thenReturn(pdc);
        when(stack.hasItemMeta()).thenReturn(true);
        when(stack.getItemMeta()).thenReturn(meta);
        return stack;
    }
    static final org.bukkit.NamespacedKey JOIN_KEY = new org.bukkit.NamespacedKey("royaljoin", "item-id");

    @Test void aRoyalJoinItemIsRefusedWithAMessage() {
        blocking(com.mystipixel.royalcommon.items.UntradeableKeys.DEFAULTS);
        Inventory bottom = mock(Inventory.class);
        InventoryClickEvent event = bottomClick(stack(JOIN_KEY), false, bottom);
        listener.onClick(event);
        verify(event).setCancelled(true);
        verify(plugin.messages()).send(a, "item-untradeable");
        verify(bottom, never()).setItem(anyInt(), any());
        org.junit.jupiter.api.Assertions.assertTrue(session.sideOf(a.getUniqueId()).offered().isEmpty());
    }
    @Test void aClickAnotherPluginCancelledMovesNothing() {
        blocking(List.of());
        Inventory bottom = mock(Inventory.class);
        InventoryClickEvent event = bottomClick(stack(), true, bottom);
        listener.onClick(event);
        verify(bottom, never()).setItem(anyInt(), any());
        org.junit.jupiter.api.Assertions.assertTrue(session.sideOf(a.getUniqueId()).offered().isEmpty());
    }
    @Test void aRoyalJoinItemWhoseClickWasAlreadyCancelledStillExplainsWhy() {
        blocking(com.mystipixel.royalcommon.items.UntradeableKeys.DEFAULTS);
        Inventory bottom = mock(Inventory.class);
        listener.onClick(bottomClick(stack(JOIN_KEY), true, bottom));
        verify(plugin.messages()).send(a, "item-untradeable");
        verify(bottom, never()).setItem(anyInt(), any());
        org.junit.jupiter.api.Assertions.assertTrue(session.sideOf(a.getUniqueId()).offered().isEmpty());
    }
    @Test void anOrdinaryItemWhoseClickWasAlreadyCancelledIsRefusedSilently() {
        blocking(com.mystipixel.royalcommon.items.UntradeableKeys.DEFAULTS);
        Inventory bottom = mock(Inventory.class);
        listener.onClick(bottomClick(stack(), true, bottom));
        verify(plugin.messages(), never()).send(any(Player.class), anyString());
        verify(bottom, never()).setItem(anyInt(), any());
    }
    @Test void anOrdinaryItemIsStillOffered() {
        blocking(com.mystipixel.royalcommon.items.UntradeableKeys.DEFAULTS);
        Inventory bottom = mock(Inventory.class);
        InventoryClickEvent event = bottomClick(stack(), false, bottom);
        listener.onClick(event);
        verify(bottom).setItem(4, null);
        org.junit.jupiter.api.Assertions.assertEquals(1, session.sideOf(a.getUniqueId()).offered().size());
    }
    @Test void anItemStaysPutUntilItIsOnRecord() {
        blocking(List.of());
        landsAtOnce = false;
        Inventory bottom = mock(Inventory.class);
        InventoryClickEvent event = bottomClick(stack(), false, bottom);
        listener.onClick(event);
        listener.onClick(event);                             // impatient
        verify(trades, times(1)).offer(any(), any(), any(), any());
        verify(bottom, never()).setItem(anyInt(), any());
        when(bottom.getItem(4)).thenReturn(null);            // dropped in the meantime
        org.junit.jupiter.api.Assertions.assertFalse(offer.take());
        verify(bottom, never()).setItem(anyInt(), any());
        when(a.isOnline()).thenReturn(true);
        offer.kept(true);
        verify(plugin.messages()).send(a, "offer-not-recorded");
        listener.onClick(event);
        verify(trades, times(2)).offer(any(), any(), any(), any());
    }
    @Test void clearingTheListAllowsTaggedItems() {
        blocking(List.of());
        Inventory bottom = mock(Inventory.class);
        listener.onClick(bottomClick(stack(JOIN_KEY), false, bottom));
        verify(bottom).setItem(4, null);
    }

    @Test void aProfileThatMayNotTradeKeepsItsOwedItemsWaiting() {
        Escrow escrow = mock(Escrow.class);
        when(plugin.escrow()).thenReturn(escrow);
        when(escrow.pendingFor(a.getUniqueId())).thenReturn(List.of(mock(ItemStack.class)));
        when(plugin.profiles().claimBlocked(a)).thenReturn(true);
        TradeListener.deliverOwed(plugin, a, false);         // the profile is still loading: say nothing yet
        verify(plugin.messages(), never()).send(a, "claim-blocked");
        when(plugin.profiles().profileLoaded(a)).thenReturn(true);
        TradeListener.deliverOwed(plugin, a, false);
        verify(plugin.messages()).send(a, "claim-blocked");
        verify(trades, never()).deliver(any());
    }
    @Test void aPlayerIsToldOnceOfItemsOnAnotherProfile() {
        UUID id = a.getUniqueId(), apple = UUID.randomUUID();
        when(plugin.escrow()).thenReturn(mock(Escrow.class));
        when(plugin.sync()).thenReturn(mock(com.mystipixel.royaltrade.data.OwedSync.class));
        when(plugin.profiles().names(id)).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(Map.of(apple, "Apple")));
        when(plugin.profiles().profileLoaded(a)).thenReturn(true);
        doAnswer(call -> { call.getArgument(0, Runnable.class).run(); return null; }).when(plugin).onMainThread(any());
        listener.enterProfile(a);
        listener.waitsElsewhere(id);                         // still on their way from the other server
        verify(plugin.messages(), never()).send(eq(a), eq("claim-other-profile"), any());
        when(plugin.waitingElsewhere(id)).thenReturn(java.util.Set.of(apple));
        listener.waitsElsewhere(id);
        listener.waitsElsewhere(id);
        verify(plugin.messages()).send(a, "claim-other-profile", Map.of("profile", "Apple"));
        listener.enterProfile(a);                            // another profile, and still not that one
        listener.waitsElsewhere(id);
        verify(plugin.messages(), times(2)).send(a, "claim-other-profile", Map.of("profile", "Apple"));
    }
    @Test void changingProfileEndsTheTradeAndWaitsForTheItemsToBeSaved() {
        when(plugin.escrow()).thenReturn(mock(Escrow.class));
        when(plugin.messages().raw("still-saving")).thenReturn("wait");
        when(trades.isSaving(a)).thenReturn(true);
        Assertions.assertEquals("wait", listener.leaveProfile(a, false));
        verify(trades).cancel(session);
        verify(trades).forgetRequests(a.getUniqueId());
        Assertions.assertNull(listener.leaveProfile(a, true));
    }

    @Test void nothingIsHandedOverWhileSavesFail() {
        Escrow escrow = mock(Escrow.class);
        when(plugin.escrow()).thenReturn(escrow);
        when(escrow.pendingFor(a.getUniqueId())).thenReturn(List.of(mock(ItemStack.class)));
        when(trades.deliveryWaits(a)).thenReturn(true);
        TradeListener.deliverOwed(plugin, a, true);
        verify(trades, never()).deliver(any());
        verify(plugin.messages()).send(a, "still-saving");
    }
}
