package com.mystipixel.royaltrade.trade;

import com.mystipixel.royaltrade.data.*;
import com.mystipixel.royalcommon.hooks.SkyblockSave;
import com.mystipixel.royaltrade.hooks.*;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.mockito.MockedStatic;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class TradeManagerTest {
    @TempDir Path folder;
    EconomyHook economy;
    Escrow escrow;
    TradeLog log;
    EconGuardHook guard;
    SkyblockSave skyblock;
    TradeManager manager;
    Player a, b;
    TradeSession session;
    MockedStatic<Bukkit> bukkit;
    PaymentJournal journal;
    final List<Runnable> scheduled = new ArrayList<>();

    @BeforeEach void setup() {
        economy = mock(EconomyHook.class); escrow = mock(Escrow.class);
        log = mock(TradeLog.class); guard = mock(EconGuardHook.class);
        skyblock = mock(SkyblockSave.class);
        journal = new PaymentJournal(folder.resolve("payments"), java.util.logging.Logger.getLogger("test"));
        manager = new TradeManager(economy, escrow, log, guard, skyblock, journal, (task, ticks) -> scheduled.add(task),
                java.util.logging.Logger.getLogger("test"));
        a = player("a"); b = player("b");
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(() -> Bukkit.getPlayer(a.getUniqueId())).thenReturn(a);
        bukkit.when(() -> Bukkit.getPlayer(b.getUniqueId())).thenReturn(b);
        Inventory probe = mock(Inventory.class);
        when(probe.addItem(any(ItemStack[].class))).thenReturn(new HashMap<>());
        bukkit.when(() -> Bukkit.createInventory(null, 36)).thenReturn(probe);
        bukkit.when(Bukkit::getPluginManager).thenReturn(mock(org.bukkit.plugin.PluginManager.class));
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
        when(economy.has(any(), anyDouble())).thenReturn(true);
        when(economy.withdraw(any(), anyDouble())).thenReturn(true);
        when(economy.deposit(any(), anyDouble())).thenReturn(true);
        when(guard.allow(any())).thenReturn(true);
        session = manager.open(a, b);
        session.setCoins(session.a(), 10); session.setCoins(session.b(), 20);
        ItemStack item = mock(ItemStack.class);
        when(item.clone()).thenReturn(item);
        // Fixture starts after the UI has escrowed the item; no Paper material registry is booted.
        try {
            var field = TradeSession.Side.class.getDeclaredField("offered");
            field.setAccessible(true);
            ((List<ItemStack>) field.get(session.a())).add(item);
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        session.beginSettling(1);
    }
    @AfterEach void close() { bukkit.close(); journal.close(); }
    private Player player(String name) {
        Player p = mock(Player.class); UUID id = UUID.randomUUID();
        when(p.getUniqueId()).thenReturn(id); when(p.getName()).thenReturn(name);
        when(p.isOnline()).thenReturn(true);
        PlayerInventory inv = mock(PlayerInventory.class);
        when(p.getInventory()).thenReturn(inv);
        org.bukkit.inventory.Inventory chest = mock(org.bukkit.inventory.Inventory.class);
        when(chest.getContents()).thenReturn(new ItemStack[0]);
        when(p.getEnderChest()).thenReturn(chest);
        when(inv.getContents()).thenReturn(new ItemStack[41]);
        when(inv.getStorageContents()).thenReturn(new ItemStack[36]);
        when(inv.addItem(any(ItemStack[].class))).thenReturn(new HashMap<>());
        return p;
    }
    @Test void recipientRejectionDoesNotCompleteOrDeliverItems() {
        when(economy.deposit(a, 20)).thenReturn(false);
        assertNotEquals(TradeManager.Failure.NONE, manager.commit(session));
        assertFalse(session.finished());
        assertEquals(1, session.a().offered().size());
        verify(b.getInventory(), never()).addItem(any(ItemStack[].class));
        verifyNoInteractions(log);
        verify(guard, never()).trade(any(), any(), any(), any(), anyDouble(), anyDouble(), anyDouble(), anyDouble(), anyList(), anyList());
        verify(skyblock, never()).saveNow(a.getUniqueId(), b.getUniqueId());
    }
    @Test void failedRefundCannotBeRetriedAsANewChargeOrCancelledForItems() {
        when(economy.withdraw(b, 20)).thenReturn(false);
        when(economy.deposit(a, 10)).thenReturn(false);
        assertNotEquals(TradeManager.Failure.NONE, manager.commit(session));
        session.abortSettling();
        assertFalse(session.editable());
        manager.cancel(session);
        assertEquals(1, session.a().offered().size());
        assertNotEquals(TradeManager.Failure.NONE, manager.commit(session));
        verify(economy, times(1)).withdraw(a, 10);
    }
    @Test void successfulSettlementPaysBothSidesAndDeliversOnce() {
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
        assertEquals(TradeSession.State.COMPLETED, session.state());
        assertNotEquals(TradeManager.Failure.NONE, manager.commit(session));
        verify(economy).withdraw(a, 10); verify(economy).withdraw(b, 20);
        verify(economy).deposit(a, 20); verify(economy).deposit(b, 10);
        verify(b.getInventory()).addItem(any(ItemStack[].class));
    }
    @Test void settledTradeSavesBothSkyblockProfilesAfterTheReceiptCloses() {
        UUID ida = a.getUniqueId();
        doAnswer(call -> {
            assertEquals(TradeSession.State.COMPLETED, session.state());
            assertTrue(journal.pending().isEmpty(), "profile saved while the receipt was still open");
            verify(b.getInventory()).addItem(any(ItemStack[].class));
            return null;
        }).when(skyblock).saveNow(ida);
        when(escrow.isDurable()).thenReturn(true);           // no save before the first debit
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
        verify(skyblock).saveNow(a.getUniqueId());
        verify(skyblock).saveNow(b.getUniqueId());
    }
    @Test void heldTradeDoesNotSaveSkyblockProfiles() {
        when(escrow.isDurable()).thenReturn(true);
        when(economy.deposit(b, 10)).thenReturn(false);
        when(economy.withdraw(a, 20)).thenReturn(false);
        assertEquals(TradeManager.Failure.RECOVERY_REQUIRED, manager.commit(session));
        verify(skyblock, never()).saveNow(any(UUID[].class));
    }
    @Test void successfulRefundAllowsFreshAttemptWithoutDoubleCharging() {
        when(economy.withdraw(b, 20)).thenReturn(false, true);
        assertEquals(TradeManager.Failure.ECONOMY_ERROR, manager.commit(session));
        session.abortSettling(); assertTrue(session.editable());
        session.beginSettling(2);
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
        verify(economy, times(2)).withdraw(a, 10);
        verify(economy).deposit(a, 10);
        verify(economy).deposit(a, 20);
        assertTrue(journal.pending().isEmpty());
    }
    @Test void aRefusedFirstCreditRefundsBothDebitsAndLetsThemConfirmAgain() {
        when(economy.deposit(a, 20)).thenReturn(false);
        assertEquals(TradeManager.Failure.ECONOMY_ERROR, manager.commit(session));
        verify(economy).deposit(a, 10); verify(economy).deposit(b, 20);
        verify(economy, never()).withdraw(a, 20);
        assertTrue(journal.pending().isEmpty());
        assertFalse(manager.needsRecovery(a)); assertFalse(manager.needsRecovery(b));
        assertEquals(TradeSession.State.SETTLING, session.state());
        verify(escrow, never()).release(any());
    }
    @Test void aRefusedSecondCreditTakesBackTheFirstAndRefundsBothDebits() {
        when(economy.deposit(b, 10)).thenReturn(false);
        assertEquals(TradeManager.Failure.ECONOMY_ERROR, manager.commit(session));
        InOrder order = inOrder(economy);
        order.verify(economy).deposit(b, 10);
        order.verify(economy).withdraw(a, 20);
        order.verify(economy).deposit(a, 10);
        order.verify(economy).deposit(b, 20);
        assertTrue(journal.pending().isEmpty());
        assertFalse(manager.needsRecovery(b));
        assertEquals(1, session.a().offered().size());
        verify(b.getInventory(), never()).addItem(any(ItemStack[].class));
    }
    @Test void aRefusedRefundAfterARefusedCreditStillHolds() {
        when(economy.deposit(a, 20)).thenReturn(false);
        when(economy.deposit(b, 20)).thenReturn(false);
        assertEquals(TradeManager.Failure.RECOVERY_REQUIRED, manager.commit(session));
        assertEquals("REJECTED", journal.pending().values().iterator().next().getProperty("leg.refund-b.status"));
        assertTrue(manager.needsRecovery(a));
    }
    @Test void aRefusedReversalHoldsBothPlayersAcrossRestart() {
        when(economy.deposit(b, 10)).thenReturn(false);
        when(economy.withdraw(a, 20)).thenReturn(false);
        assertEquals(TradeManager.Failure.RECOVERY_REQUIRED, manager.commit(session));
        var record = journal.pending().values().iterator().next();
        assertEquals("SUCCESS", record.getProperty("leg.credit-a.status"));
        assertEquals("REJECTED", record.getProperty("leg.credit-b.status"));
        assertEquals("REJECTED", record.getProperty("leg.reverse-a.status"));
        journal.close();
        PaymentJournal reopened = new PaymentJournal(folder.resolve("payments"), java.util.logging.Logger.getLogger("test"));
        TradeManager restarted = new TradeManager(economy, escrow, log, guard, mock(SkyblockSave.class),
                reopened, (task, ticks) -> { }, java.util.logging.Logger.getLogger("test"));
        reopened.close();
        assertTrue(restarted.needsRecovery(a)); assertTrue(restarted.inTrade(b));
        assertThrows(IllegalStateException.class, () -> restarted.open(a, b));
        verify(escrow, never()).release(any());
    }
    @Test void anIncompatibleEconomyIsHeldLikeAnyUnknownOutcome() {
        when(economy.withdraw(b, 20)).thenThrow(new NoSuchMethodError("withdrawPlayer"));
        assertEquals(TradeManager.Failure.RECOVERY_REQUIRED, manager.commit(session));
        assertTrue(manager.needsRecovery(a));
    }
    @Test void thrownProviderOutcomeIsHeldWithoutBlindRefundOrRetry() {
        when(economy.withdraw(a, 10)).thenThrow(new IllegalStateException("unknown outcome"));
        assertEquals(TradeManager.Failure.RECOVERY_REQUIRED, manager.commit(session));
        assertEquals("IN_FLIGHT", journal.pending().values().iterator().next().getProperty("leg.debit-a.status"));
        manager.cancel(session); manager.commit(session);
        verify(economy).withdraw(a, 10);
        verify(economy, never()).deposit(any(), anyDouble());
        assertEquals(1, session.a().offered().size());
    }
    @Test void failedItemDeliveryRetainsReceiptAndEscrowInsteadOfReplaying() {
        when(b.getInventory().addItem(any(ItemStack[].class))).thenThrow(new IllegalStateException("inventory failure"));
        assertEquals(TradeManager.Failure.RECOVERY_REQUIRED, manager.commit(session));
        assertEquals("IN_FLIGHT", journal.pending().values().iterator().next().getProperty("delivery"));
        verify(escrow, never()).release(any());
        assertTrue(manager.needsRecovery(a));
    }
    @Test void nonfiniteCoinOffersAreRejected() {
        session.abortSettling();
        assertFalse(session.setCoins(session.a(), Double.NaN));
        assertFalse(session.setCoins(session.a(), Double.POSITIVE_INFINITY));
    }

    @Test void unregisteredSessionCannotStartAnUnrecoverablePayment() {
        TradeSession unregistered = new TradeSession(a, b, 1);
        unregistered.setCoins(unregistered.a(), 10); unregistered.beginSettling(2);
        assertEquals(TradeManager.Failure.NOT_SETTLING, manager.commit(unregistered));
        verifyNoInteractions(economy);
        assertTrue(journal.pending().isEmpty());
    }

    @Test void anOfferBlockedSinceItWasAddedStopsTheTradeBeforeAnythingMoves() {
        ItemStack offered = session.a().offered().get(0);
        manager.refuseItems(stack -> stack == offered);
        assertEquals(TradeManager.Failure.REFUSED_ITEM, manager.commit(session));
        verify(economy, never()).withdraw(any(), anyDouble());
        verify(economy, never()).deposit(any(), anyDouble());
        verify(b.getInventory(), never()).addItem(any(ItemStack[].class));
        assertTrue(journal.pending().isEmpty());
        // the plugin then cancels, which hands the item back to the player who offered it
        manager.cancel(session);
        assertEquals(TradeSession.State.CANCELLED, session.state());
        UUID ida = a.getUniqueId();
        verify(escrow).giveBack(any(), eq(ida), eq(a));
        verify(b.getInventory(), never()).addItem(any(ItemStack[].class));
    }
    @Test void anOtherSidesBlockedOfferIsCaughtToo() {
        ItemStack theirs = mock(ItemStack.class);
        try {
            var field = TradeSession.Side.class.getDeclaredField("offered");
            field.setAccessible(true);
            ((List<ItemStack>) field.get(session.b())).add(theirs);
        } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
        manager.refuseItems(stack -> stack == theirs);
        assertEquals(TradeManager.Failure.REFUSED_ITEM, manager.commit(session));
        verify(economy, never()).withdraw(any(), anyDouble());
    }
    @Test void offersThatAreStillAllowedSettle() {
        manager.refuseItems(stack -> false);
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
    }
    @Test void econGuardVetoStopsTheTradeBeforeAnythingMoves() {
        when(guard.allow(b)).thenReturn(false);
        assertEquals(TradeManager.Failure.RESTRICTED, manager.commit(session));
        verify(economy, never()).withdraw(any(), anyDouble());
        verify(b.getInventory(), never()).addItem(any(ItemStack[].class));
        assertTrue(journal.pending().isEmpty());
        assertEquals(1, session.a().offered().size());
    }
    @Test void completedTradeIsReportedWithTheItemsEachSideGave() {
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
        verify(guard).trade(eq(a), any(), eq(b), any(), eq(10.0), eq(20.0), eq(0.0), eq(0.0), argThat(l -> l.size() == 1), argThat(List::isEmpty));
    }
    @Test void aSecondRequestDoesNotReplaceTheFirst() {
        Player c = player("c");
        manager.request(a, c, 60_000);
        manager.request(b, c, 60_000);
        assertTrue(manager.hasRequest(c, a, 60_000));
        assertTrue(manager.hasRequest(c, b, 60_000));
        manager.clearRequest(c, a);
        assertFalse(manager.hasRequest(c, a, 60_000));
        assertTrue(manager.hasRequest(c, b, 60_000));
    }
    @Test void expiredRequestsAreGone() throws InterruptedException {
        Player c = player("c");
        manager.request(a, c, 1);
        Thread.sleep(5);
        assertFalse(manager.hasRequest(c, a, 1));
    }
    @Test void aDepartingPlayersRequestsBothWaysAreForgotten() {
        Player c = player("c");
        manager.request(a, c, 60_000);
        manager.request(c, b, 60_000);
        manager.forgetRequests(c.getUniqueId());
        assertFalse(manager.hasRequest(c, a, 60_000));
        assertFalse(manager.hasRequest(b, c, 60_000));
    }
    @Test void deliveredItemsStayOnRecordUntilTheirNewOwnerIsSaved() {
        UUID ida = a.getUniqueId(), idb = b.getUniqueId();
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
        InOrder order = inOrder(b.getInventory(), escrow, b);
        order.verify(b.getInventory()).addItem(any(ItemStack[].class));
        order.verify(escrow).handOver(any(), eq(ida), eq(idb));
        order.verify(escrow).release(any());
        order.verify(escrow).flush();
        order.verify(b).saveData();
        order.verify(escrow).saved(eq(idb), anySet(), eq(true));
    }
    @Test void anItemStillInItsOwnersSavedInventoryIsNotTradedAway() {
        when(escrow.awaitsSave(any())).thenReturn(true);
        assertEquals(TradeManager.Failure.NOT_SAVED, manager.commit(session));
        assertEquals(TradeSession.State.SETTLING, session.state());      // asked again a moment later
        verifyNoInteractions(economy);
        verify(b.getInventory(), never()).addItem(any(ItemStack[].class));
        assertTrue(journal.pending().isEmpty());
        when(escrow.awaitsSave(any())).thenReturn(false);
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
    }
    @Test void anAnswerAfterAProfileChangeSaysSo() {
        CompletableFuture<Boolean> answer = confirmedSaves(b);
        UUID idb = b.getUniqueId();
        when(escrow.unsaved(idb)).thenReturn(Set.of("x"));
        manager.saveUnsettled(b);
        when(skyblock.saveNowAsync(idb)).thenReturn(new CompletableFuture<>());
        manager.entered(b);
        answer.complete(true);
        verify(escrow).saved(idb, Set.of("x"), false);
    }
    private CompletableFuture<Boolean> confirmedSaves(Player player) {
        when(skyblock.canConfirm()).thenReturn(true);
        when(skyblock.saveNowAsync(any())).thenReturn(new CompletableFuture<>());
        CompletableFuture<Boolean> answer = new CompletableFuture<>();
        when(skyblock.saveNowAsync(player.getUniqueId())).thenReturn(answer);
        return answer;
    }
    @Test void aProfileThatIsStillBeingWrittenKeepsTheItemsOnRecord() {
        CompletableFuture<Boolean> answer = confirmedSaves(b);
        when(escrow.isDurable()).thenReturn(true);
        when(escrow.unsaved(b.getUniqueId())).thenReturn(Set.of("x"));
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
        verify(escrow, never()).saved(any(), anySet(), anyBoolean());
        verify(b, never()).saveData();                       // the profile row is what counts
        answer.complete(true);
        verify(escrow).saved(b.getUniqueId(), Set.of("x"), true);
    }
    @Test void aFailedProfileSaveIsTriedAgain() {
        CompletableFuture<Boolean> answer = confirmedSaves(b);
        when(escrow.unsaved(b.getUniqueId())).thenReturn(Set.of("x"));
        manager.cancel(session);
        scheduled.clear();
        answer.complete(false);
        verify(escrow, never()).oweAgain(any(), anySet());
        when(skyblock.saveNowAsync(b.getUniqueId())).thenReturn(CompletableFuture.completedFuture(true));
        runScheduled();
        verify(escrow).saved(eq(b.getUniqueId()), anySet(), anyBoolean());
    }
    @Test void aPlayerWhoseLastSaveFailedIsOwedTheItems() {
        CompletableFuture<Boolean> first = confirmedSaves(b);
        UUID idb = b.getUniqueId();
        when(escrow.unsaved(idb)).thenReturn(Set.of("x"));
        manager.cancel(session);
        CompletableFuture<Boolean> last = new CompletableFuture<>();
        when(skyblock.saveNowAsync(idb)).thenReturn(last);
        manager.leaving(b);
        first.complete(false);                               // the quit's own save may still hold the items
        verify(escrow, never()).oweAgain(any(), anySet());
        last.complete(false);
        verify(escrow).oweAgain(idb, Set.of("x"));
    }
    @Test void aSaveRefusedDuringTheQuitCountsAsTheLastOne() {
        confirmedSaves(b);
        UUID idb = b.getUniqueId();
        when(escrow.unsaved(idb)).thenReturn(Set.of("x"));
        when(skyblock.saveNowAsync(idb)).thenReturn(CompletableFuture.completedFuture(false));
        manager.leaving(b);                                  // still found by Bukkit.getPlayer
        verify(escrow).oweAgain(idb, Set.of("x"));
    }
    @Test void owedItemsWaitWhileTradingIsClosed() {
        assertFalse(manager.deliveryWaits(b));
        manager.closedFor(b.getUniqueId()::equals);
        assertTrue(manager.deliveryWaits(b));
        assertFalse(manager.deliveryWaits(a));
        assertEquals(TradeManager.Failure.STOPPED, manager.commit(session));
    }
    @Test void aPlayerIsGoneOnceTheirLastSaveIsAnswered() {
        CompletableFuture<Boolean> answer = confirmedSaves(b);
        UUID idb = b.getUniqueId();
        when(escrow.unsaved(idb)).thenReturn(Set.of("x"));
        assertFalse(manager.isGone(idb));
        manager.leaving(b);
        bukkit.when(() -> Bukkit.getPlayer(idb)).thenReturn(null);
        assertFalse(manager.isGone(idb));
        answer.complete(true);
        assertTrue(manager.isGone(idb));
    }
    @Test void anAnswerFromBeforeARelogOnlyCoversThatVisit() {
        CompletableFuture<Boolean> old = confirmedSaves(b);
        UUID idb = b.getUniqueId();
        when(escrow.unsaved(idb)).thenReturn(Set.of("x"));
        manager.leaving(b);
        Player again = player("b");
        when(again.getUniqueId()).thenReturn(idb);
        CompletableFuture<Boolean> now = new CompletableFuture<>();
        when(skyblock.saveNowAsync(idb)).thenReturn(now);
        when(escrow.unsaved(idb)).thenReturn(Set.of("x", "y"));
        manager.saveUnsettled(again);
        now.complete(true);
        verify(escrow).saved(idb, Set.of("x", "y"), true);
        old.complete(false);
        verify(escrow).oweAgain(idb, Set.of("x"));
    }
    @Test void shutdownKnowsWhoseSavesWereFailing() {
        CompletableFuture<Boolean> answer = confirmedSaves(b);
        UUID idb = b.getUniqueId();
        when(escrow.unsaved(idb)).thenReturn(Set.of("x"));
        manager.cancel(session);
        answer.complete(false);
        manager.close();
        verify(escrow).stopping(Set.of(idb));
    }
    @Test void anotherPluginCanStopTheTradeBeforeAnythingMoves() {
        org.bukkit.plugin.PluginManager plugins = mock(org.bukkit.plugin.PluginManager.class);
        bukkit.when(Bukkit::getPluginManager).thenReturn(plugins);
        doAnswer(call -> { ((com.mystipixel.royaltrade.api.TradeSettleEvent) call.getArgument(0)).setCancelled(true); return null; })
                .when(plugins).callEvent(any());
        assertEquals(TradeManager.Failure.STOPPED, manager.commit(session));
        verify(economy, never()).withdraw(any(), anyDouble());
        assertTrue(journal.pending().isEmpty());
        assertEquals(1, session.a().offered().size());
    }
    @Test void settlementWaitsForEscrowOnDiskBeforeTheFirstDebit() {
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
        InOrder order = inOrder(escrow, a, economy);
        order.verify(escrow).hold(any(), anyMap());
        order.verify(escrow).flush();
        order.verify(a).saveData();
        order.verify(economy).withdraw(a, 10);
    }
    @Test void settlementWritesNoEscrowWhenItIsAlreadyOnDisk() {
        when(escrow.isDurable()).thenReturn(true);
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
        verify(escrow, never()).hold(any(), anyMap());
        InOrder order = inOrder(economy, a);
        order.verify(economy).withdraw(a, 10);
        order.verify(a).saveData();                          // only the save after delivery
        verify(a, times(1)).saveData();
    }
    @Test void aSaveStillOwedIsMadeBeforeTheFirstDebit() {
        when(escrow.saveStaged()).thenReturn(1L);
        manager.persist(session);                            // written, but its after-write save has not run
        when(escrow.isDurable()).thenReturn(true);
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
        verify(escrow, never()).hold(any(), anyMap());
        InOrder order = inOrder(a, economy);
        order.verify(a).saveData();
        order.verify(economy).withdraw(a, 10);
        verify(a, times(2)).saveData();
    }
    @Test void anItemTakenBackIsKeptApartFromTheOfferUntilItsOwnerIsSaved() {
        ItemStack back = mock(ItemStack.class);
        UUID ida = a.getUniqueId(), id = manager.idOf(session);
        manager.returnedTo(a, back);
        manager.persist(session);
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
        InOrder order = inOrder(escrow, a, economy);
        order.verify(escrow).takenOut(id, ida, back);
        order.verify(escrow).hold(any(), argThat(offers -> !offers.get(ida).contains(back)));
        order.verify(escrow).flush();
        order.verify(a).saveData();
        order.verify(escrow).saved(eq(ida), anySet(), eq(true));
        order.verify(economy).withdraw(a, 10);
    }
    @Test void anEscrowThatCannotReachDiskMovesNothing() {
        doThrow(new java.io.UncheckedIOException(new java.io.IOException("disk full"))).when(escrow).flush();
        assertEquals(TradeManager.Failure.ECONOMY_ERROR, manager.commit(session));
        verify(economy, never()).withdraw(any(), anyDouble());
        verify(b.getInventory(), never()).addItem(any(ItemStack[].class));
        assertTrue(journal.pending().isEmpty());
        assertEquals(1, session.a().offered().size());
    }
    @Test void theReleaseIsOnDiskBeforeTheReceiptCloses() {
        List<Integer> openReceiptsAtFlush = new ArrayList<>();
        doAnswer(call -> { openReceiptsAtFlush.add(journal.pending().size()); return null; }).when(escrow).flush();
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
        InOrder order = inOrder(escrow);
        order.verify(escrow).release(any());
        order.verify(escrow).flush();
        assertEquals(List.of(0, 1), openReceiptsAtFlush);    // before begin, then with the receipt still open
        assertTrue(journal.pending().isEmpty());
    }
    @Test void aReleaseThatCannotReachDiskHoldsTheTradeForRecovery() {
        doNothing().doThrow(new java.io.UncheckedIOException(new java.io.IOException("disk full"))).when(escrow).flush();
        assertEquals(TradeManager.Failure.RECOVERY_REQUIRED, manager.commit(session));
        assertFalse(journal.pending().isEmpty());
        assertTrue(manager.needsRecovery(a));
    }
    @Test void cancelKeepsTheReturnedItemsOnRecordUntilTheirOwnerIsSaved() {
        UUID id = manager.idOf(session);
        manager.cancel(session);
        InOrder order = inOrder(a, escrow);
        order.verify(escrow).stage(eq(id), argThat(offers -> offers.get(a.getUniqueId()).size() == 1));
        order.verify(escrow).giveBack(id, a.getUniqueId(), a);
        order.verify(escrow).release(id);
        order.verify(a).saveData();
        order.verify(escrow).saved(eq(a.getUniqueId()), anySet(), eq(true));
    }
    @Test void aPlayerWhoDiedWithTheWindowOpenIsOwedTheirOfferInsteadOfLosingIt() {
        UUID id = manager.idOf(session);
        when(a.isDead()).thenReturn(true);
        manager.cancel(session);
        InOrder order = inOrder(escrow);
        order.verify(escrow).giveBack(id, a.getUniqueId(), null);
        order.verify(escrow).release(id);
    }
    @Test void aDeadPlayerStopsSettlementBeforeAnythingMoves() {
        when(b.isDead()).thenReturn(true);
        assertEquals(TradeManager.Failure.OFFLINE, manager.commit(session));
        verify(economy, never()).withdraw(any(), anyDouble());
        verify(b.getInventory(), never()).addItem(any(ItemStack[].class));
    }
    @Test void cancelAlsoSavesTheSkyblockProfiles() {
        manager.cancel(session);
        verify(skyblock).saveNow(a.getUniqueId());
        verify(skyblock).saveNow(b.getUniqueId());
    }
    private void runScheduled() {
        List<Runnable> due = List.copyOf(scheduled);
        scheduled.clear();
        due.forEach(Runnable::run);
    }
    // runs the after-write callback for write seq as if it had just landed
    private void landWrite(long seq) {
        org.mockito.ArgumentCaptor<Runnable> landed = org.mockito.ArgumentCaptor.forClass(Runnable.class);
        verify(escrow, atLeastOnce()).whenDurable(eq(seq), landed.capture());
        when(escrow.durableSeq()).thenReturn(seq);
        landed.getValue().run();
    }
    private TradeManager.Offer offering(ItemStack stack, boolean there) {
        session.abortSettling();
        TradeManager.Offer offer = mock(TradeManager.Offer.class);
        when(offer.take()).thenReturn(there);
        when(stack.clone()).thenReturn(stack);
        when(escrow.saveStaged()).thenReturn(1L);
        when(escrow.announce(any(), any(), any())).thenReturn("id");
        when(escrow.isAnnounced(any(), any(), eq("id"))).thenReturn(true);
        manager.offer(session, a, stack, offer);
        return offer;
    }
    @Test void anItemIsOfferedOnceItIsOnRecord() {
        TradeManager.Offer offer = offering(mock(ItemStack.class), true);
        verify(offer, never()).take();
        assertEquals(1, session.a().offered().size());
        landWrite(1L);
        assertEquals(2, session.a().offered().size());
        verify(offer).offered();
        runScheduled();
        verify(offer, never()).kept(anyBoolean());
        verify(escrow, never()).withdraw(any(), any(), any());
    }
    @Test void anItemThatCannotBeRecordedStaysWithItsOwner() {
        TradeManager.Offer offer = offering(mock(ItemStack.class), true);
        runScheduled();                                      // time is up
        verify(offer).kept(true);
        verify(escrow).withdraw(manager.idOf(session), a.getUniqueId(), "id");
        landWrite(1L);                                       // a later change got it written after all
        verify(offer, never()).take();
        assertEquals(1, session.a().offered().size());
    }
    @Test void anItemWithdrawnByASettlementIsNotOfferedAfterIt() {
        TradeManager.Offer offer = offering(mock(ItemStack.class), true);
        when(escrow.isAnnounced(any(), any(), eq("id"))).thenReturn(false);
        landWrite(1L);
        verify(offer, never()).take();
        verify(offer).kept(false);
    }
    @Test void fastClicksShareAWrite() {
        TradeManager.Offer first = offering(mock(ItemStack.class), true);
        TradeManager.Offer second = offering(mock(ItemStack.class), true);
        TradeManager.Offer third = offering(mock(ItemStack.class), true);
        verify(escrow, times(1)).saveStaged();
        landWrite(1L);
        verify(first).offered();
        verify(second, never()).take();
        when(escrow.saveStaged()).thenReturn(2L);
        scheduled.get(1).run();                              // the end of the window
        verify(escrow, atLeast(2)).saveStaged();
        landWrite(2L);
        verify(second).offered();
        verify(third).offered();
    }
    @Test void anItemThatIsGoneOrWhoseTradeEndedIsNotOffered() {
        TradeManager.Offer gone = offering(mock(ItemStack.class), false);
        landWrite(1L);
        verify(gone).kept(false);
        runScheduled();
        TradeManager.Offer late = offering(mock(ItemStack.class), true);
        manager.cancel(session);
        landWrite(1L);
        verify(late, never()).take();
        verify(late).kept(false);
    }
    @Test void itemsHandedOverOnAProfileThatIsGoneAreOwedAgainWhenItsSaveFails() {
        CompletableFuture<Boolean> answer = confirmedSaves(b);
        UUID idb = b.getUniqueId();
        when(escrow.unsaved(idb)).thenReturn(Set.of("with x"));
        manager.saveUnsettled(b);
        when(escrow.unsaved(idb)).thenReturn(Set.of());      // forced onto another profile
        when(escrow.unsavedElsewhere(idb)).thenReturn(Set.of("with x"));
        manager.entered(b);
        verify(escrow, never()).oweAgain(any(), anySet());
        answer.complete(false);
        verify(escrow).oweAgain(idb, Set.of("with x"));
    }
    @Test void theFirstChangeIsWrittenWithoutWaitingForTheScheduler() {
        when(escrow.saveStaged()).thenReturn(1L);
        manager.persist(session);
        verify(escrow, times(1)).saveStaged();
        verify(escrow).whenDurable(eq(1L), any());
        assertEquals(1, scheduled.size());                   // only the end of the write window
        runScheduled();
        verify(escrow, times(1)).saveStaged();               // nothing changed since, nothing more to write
    }
    @Test void persistSavesThePlayersOnlyOnceTheEscrowWriteIsOnDisk() {
        when(escrow.saveStaged()).thenReturn(1L);
        manager.persist(session);
        verify(escrow, times(1)).saveStaged();               // one write for both sides
        verify(a, never()).saveData();
        verify(skyblock, never()).saveNow(any(UUID[].class));
        landWrite(1L);
        InOrder order = inOrder(escrow, a);
        order.verify(escrow).saveStaged();
        order.verify(a).saveData();
        verify(b).saveData();
        // RoyalSkyblock replaces the vanilla file on join, so its profile row has to follow too
        verify(skyblock).saveNow(a.getUniqueId());
        verify(skyblock).saveNow(b.getUniqueId());
    }
    @Test void aBurstOfChangesIsTwoEscrowWritesAndOneSaveEach() {
        when(escrow.saveStaged()).thenReturn(1L, 2L);
        for (int i = 0; i < 27; i++) manager.persist(session);
        verify(escrow, times(27)).stage(any(), anyMap());
        verify(escrow, times(1)).saveStaged();
        assertEquals(1, scheduled.size());
        landWrite(1L);                                       // the first write no longer holds the latest offers
        verify(a, never()).saveData();
        runScheduled();
        verify(escrow, times(2)).saveStaged();
        verify(a, never()).saveData();
        landWrite(2L);
        verify(a, times(1)).saveData();
        verify(b, times(1)).saveData();
        runScheduled();
        verify(escrow, times(2)).saveStaged();
    }
    @Test void aChangeAfterTheWriteHoldsTheSaveForTheNextWrite() {
        when(escrow.saveStaged()).thenReturn(1L, 2L);
        manager.persist(session);
        manager.persist(session);                            // not in write 1
        landWrite(1L);
        verify(a, never()).saveData();
        runScheduled();
        landWrite(2L);
        InOrder order = inOrder(escrow, a);
        order.verify(escrow, times(2)).saveStaged();
        order.verify(a).saveData();
        verify(a, times(1)).saveData();
    }
    @Test void aChangeAfterTheWindowClosesIsWrittenAtOnce() {
        when(escrow.saveStaged()).thenReturn(1L, 2L);
        manager.persist(session);
        runScheduled();
        manager.persist(session);
        verify(escrow, times(2)).saveStaged();
        landWrite(2L);
        verify(a, times(1)).saveData();
    }
    @Test void escrowKeepsAnItemTakenBackUntilItsOwnerIsSaved() {
        when(escrow.saveStaged()).thenReturn(1L, 2L);
        when(escrow.saved(eq(a.getUniqueId()), anySet(), anyBoolean())).thenReturn(true);
        manager.returnedTo(a, mock(ItemStack.class));
        manager.persist(session);
        verify(escrow, never()).saved(any(), anySet(), anyBoolean());
        landWrite(1L);
        InOrder order = inOrder(a, escrow);
        order.verify(a).saveData();
        order.verify(escrow).saved(eq(a.getUniqueId()), anySet(), anyBoolean());
        runScheduled();
        verify(escrow, times(2)).saveStaged();
    }
    @Test void cancelForgetsWhatWasWaitingToBeSaved() {
        manager.returnedTo(a, mock(ItemStack.class));
        manager.persist(session);
        manager.cancel(session);
        verify(a).saveData();
        runScheduled();
        verify(a, times(1)).saveData();
    }
    @Test void aFailedPlayerSaveDoesNotFailTheTrade() {
        doThrow(new IllegalStateException("disk full")).when(a).saveData();
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
        assertEquals(TradeSession.State.COMPLETED, session.state());
    }
    @Test void settlementResolvesPlayersByUuidSoARelogGetsTheLiveObject() {
        Player rejoinedB = player("b");
        bukkit.when(() -> Bukkit.getPlayer(b.getUniqueId())).thenReturn(rejoinedB);
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
        verify(rejoinedB.getInventory()).addItem(any(ItemStack[].class));
        verify(b.getInventory(), never()).addItem(any(ItemStack[].class));
        verify(economy).deposit(rejoinedB, 10);
    }
    @Test void settlementWithAPlayerGoneMovesNothing() {
        bukkit.when(() -> Bukkit.getPlayer(b.getUniqueId())).thenReturn(null);
        assertEquals(TradeManager.Failure.OFFLINE, manager.commit(session));
        verifyNoInteractions(economy);
        assertTrue(journal.pending().isEmpty());
        assertEquals(1, session.a().offered().size());
    }
    @Test void aResolvedHoldFreesBothPlayersAndMovesNoMoney() {
        when(economy.withdraw(a, 10)).thenThrow(new IllegalStateException("unknown outcome"));
        assertEquals(TradeManager.Failure.RECOVERY_REQUIRED, manager.commit(session));
        UUID id = manager.idOf(session);
        UUID receipt = manager.holds().keySet().iterator().next();
        clearInvocations(economy);
        manager.resolve(receipt, Escrow.Held.RETURN, "admin", "checked");
        verify(escrow).settleHeld(id, a.getUniqueId(), b.getUniqueId(), Escrow.Held.RETURN);
        verifyNoInteractions(economy);
        assertTrue(manager.holds().isEmpty());
        assertFalse(manager.inTrade(a));
        assertFalse(manager.inTrade(b));
        assertThrows(NullPointerException.class, () -> manager.resolve(receipt, Escrow.Held.RETURN, "admin", "again"));
        manager.open(a, b);
    }
    @Test void aHoldStaysWhenItsItemsCannotBeWritten() {
        when(economy.withdraw(a, 10)).thenThrow(new IllegalStateException("unknown outcome"));
        assertEquals(TradeManager.Failure.RECOVERY_REQUIRED, manager.commit(session));
        UUID receipt = manager.holds().keySet().iterator().next();
        doThrow(new java.io.UncheckedIOException(new java.io.IOException("disk full"))).when(escrow).settleHeld(any(), any(), any(), any());
        assertThrows(RuntimeException.class, () -> manager.resolve(receipt, Escrow.Held.RETURN, "admin", "x"));
        assertEquals(1, manager.holds().size());
        assertTrue(manager.inTrade(a));
    }
    @Test void aHoldBetweenTheTwoDeliveriesOnlyKeepsWhatIsStillToBeGiven() {
        when(b.getInventory().addItem(any(ItemStack[].class))).thenThrow(new IllegalStateException("inventory failure"));
        assertEquals(TradeManager.Failure.RECOVERY_REQUIRED, manager.commit(session));
        UUID id = manager.idOf(session);
        verify(escrow).handOver(id, b.getUniqueId(), a.getUniqueId());      // B's offer reached A
        verify(escrow, never()).handOver(id, a.getUniqueId(), b.getUniqueId());
        verify(escrow, never()).release(any());
        verify(escrow, atLeastOnce()).saveStaged();
    }
    @Test void aReportThatFailsDoesNotFailTheTrade() {
        doThrow(new IllegalStateException("log")).when(log).record(any(), any(), any(), any(), any(), any(), any(), anyDouble(), anyDouble());
        assertEquals(TradeManager.Failure.NONE, manager.commit(session));
        assertTrue(session.finished());
    }
}
