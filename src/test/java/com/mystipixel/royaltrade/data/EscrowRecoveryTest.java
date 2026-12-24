package com.mystipixel.royaltrade.data;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EscrowRecoveryTest {
    @TempDir Path root;
    Escrow opened;
    @AfterEach void close() { if (opened != null) opened.close(); }     // a late write would race the folder's deletion
    @Test void startupLeavesPaymentHeldSessionInEscrowButSweepsOrdinarySession() throws Exception {
        UUID held = UUID.randomUUID(), ordinary = UUID.randomUUID(), owner = UUID.randomUUID();
        Path folder = Files.createDirectory(root.resolve("data"));
        Path file = folder.resolve("escrow.yml");
        Files.writeString(file, "escrow:\n  " + held + ":\n    " + owner + ": []\n  "
                + ordinary + ":\n    " + owner + ": []\n");
        var store = new Escrow(folder.toFile(), Logger.getLogger("test"), Runnable::run);
        assertEquals(0, store.load(Set.of(held)));
        String saved = Files.readString(file);
        assertTrue(saved.contains(held.toString()));
        assertFalse(saved.contains(ordinary.toString()));
    }
    @Test void corruptedEscrowCannotSilentlyLoadAsEmpty() throws Exception {
        Path folder = Files.createDirectory(root.resolve("data"));
        Files.writeString(folder.resolve("escrow.yml"), "escrow: [unterminated\n");
        assertThrows(IllegalStateException.class, () -> new Escrow(folder.toFile(), Logger.getLogger("test"), Runnable::run).load(Set.of()));
    }
    @Test void persistenceFailurePropagatesInsteadOfReleasingAnUnwrittenEscrow() throws Exception {
        Path folder = Files.createDirectory(root.resolve("data"));
        var store = new Escrow(folder.toFile(), Logger.getLogger("test"), Runnable::run);
        store.load(Set.of());
        Files.move(folder, root.resolve("saved")); Files.createFile(folder);
        store.release(UUID.randomUUID());
        assertThrows(java.io.UncheckedIOException.class, store::flush);
    }
    @Test void closeWritesTheLastChangeEvenIfNobodyFlushed() throws Exception {
        Path folder = Files.createDirectory(root.resolve("data"));
        UUID session = UUID.randomUUID();
        Files.writeString(folder.resolve("escrow.yml"), "escrow:\n  " + session + ":\n    " + UUID.randomUUID() + ": []\n");
        var store = new Escrow(folder.toFile(), Logger.getLogger("test"), Runnable::run);
        store.load(Set.of(session));
        store.release(session);
        store.close();
        assertFalse(Files.readString(folder.resolve("escrow.yml")).contains(session.toString()));
    }
    @Test void aFailedLoadNeverWritesOverTheFileOnClose() throws Exception {
        Path folder = Files.createDirectory(root.resolve("data"));
        String corrupt = "escrow: [unterminated\n";
        Files.writeString(folder.resolve("escrow.yml"), corrupt);
        var store = new Escrow(folder.toFile(), Logger.getLogger("test"), Runnable::run);
        assertThrows(IllegalStateException.class, () -> store.load(Set.of()));
        store.close();
        assertEquals(corrupt, Files.readString(folder.resolve("escrow.yml")));
    }
    @Test void afterAWriteLandsTheCallbackGoesThroughTheMainThreadExecutor() throws Exception {
        Path folder = Files.createDirectory(root.resolve("data"));
        List<Runnable> mainThread = Collections.synchronizedList(new ArrayList<>());
        var store = new Escrow(folder.toFile(), Logger.getLogger("test"), mainThread::add);
        store.load(Set.of());
        long seq = store.hold(UUID.randomUUID(), Map.of());
        boolean[] ran = {false};
        store.whenDurable(seq, () -> ran[0] = true);
        store.flush();
        long deadline = System.currentTimeMillis() + 5_000;
        while (mainThread.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(5);
        assertFalse(ran[0]);                                 // not on the writer thread
        mainThread.forEach(Runnable::run);
        assertTrue(ran[0]);
        assertTrue(store.durableSeq() >= seq);
        store.close();
    }
    @Test void stagedChangesWaitForTheNextWrite() throws Exception {
        Path folder = Files.createDirectory(root.resolve("data"));
        var store = new Escrow(folder.toFile(), Logger.getLogger("test"), Runnable::run);
        store.load(Set.of());
        store.stage(UUID.randomUUID(), Map.of(UUID.randomUUID(), List.of()));
        assertFalse(store.isDurable());
        long seq = store.saveStaged();
        store.flush();
        assertTrue(store.isDurable());
        assertEquals(seq, store.saveStaged());               // nothing new, so no new write
        store.close();
    }

    private static ItemStack stack(int amount) {
        ItemStack stack = mock(ItemStack.class);
        int[] now = {amount};
        when(stack.getAmount()).thenAnswer(call -> now[0]);
        doAnswer(call -> { now[0] = call.getArgument(0); return null; }).when(stack).setAmount(anyInt());
        when(stack.isSimilar(any())).thenReturn(true);
        when(stack.clone()).thenAnswer(call -> stack(now[0]));
        return stack;
    }
    private Escrow open() throws Exception {
        var store = new Escrow(Files.createDirectory(root.resolve("data")).toFile(), Logger.getLogger("test"), Runnable::run);
        store.load(Set.of());
        opened = store;
        return store;
    }
    @Test void itemsHandedOverStayOnRecordUntilTheSaveThatHoldsThem() throws Exception {
        Escrow store = open();
        UUID owner = UUID.randomUUID();
        store.handOver(owner, List.of(stack(3)));
        long mark = store.mark();
        store.handOver(owner, List.of(stack(5)));            // after the save was asked for
        assertTrue(store.settle(owner, 0, mark));
        assertTrue(store.isUnsettled(owner));
        assertFalse(store.settle(owner, 0, mark));
        store.oweUnsettled(owner, 0, store.mark());
        assertEquals(List.of(5), store.pendingFor(owner).stream().map(ItemStack::getAmount).toList());
        assertFalse(store.isUnsettled(owner));
    }
    @Test void offeringAnItemAgainDropsItsHandedOverRecord() throws Exception {
        Escrow store = open();
        UUID owner = UUID.randomUUID();
        store.handOver(owner, List.of(stack(3)));
        store.handOver(owner, List.of(stack(5)));
        store.takenBack(owner, stack(4));
        store.oweUnsettled(owner, 0, store.mark());
        assertEquals(List.of(4), store.pendingFor(owner).stream().map(ItemStack::getAmount).toList());
        store.takenBack(owner, stack(1));                    // nothing on record: nothing to drop
        assertFalse(store.isUnsettled(owner));
    }
    @Test void onlyWhatFitsIsHandedOver() throws Exception {
        Escrow store = open();
        Player player = mock(Player.class);
        UUID owner = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(owner);
        var inventory = mock(org.bukkit.inventory.PlayerInventory.class);
        when(player.getInventory()).thenReturn(inventory);
        var leftover = new HashMap<>(Map.of(1, stack(2)));
        when(inventory.addItem(any(ItemStack[].class))).thenReturn(leftover);
        store.queue(owner, List.of(stack(3), stack(5)));
        assertEquals(6, store.deliver(player));
        assertEquals(List.of(2), store.pendingFor(owner).stream().map(ItemStack::getAmount).toList());
        store.oweUnsettled(owner, 0, store.mark());
        assertEquals(List.of(2, 3, 3), store.pendingFor(owner).stream().map(ItemStack::getAmount).toList());
    }

    @Test void whatThePlayerNoLongerCarriesIsNotOwedAgain() throws Exception {
        Escrow store = open();
        UUID owner = UUID.randomUUID();
        store.handOver(owner, List.of(stack(3), stack(5)));
        store.keepOnly(owner, Arrays.asList(null, stack(4)));
        store.oweUnsettled(owner, 0, store.mark());
        assertEquals(List.of(3, 1), store.pendingFor(owner).stream().map(ItemStack::getAmount).toList());
        store.handOver(owner, List.of(stack(3)));
        store.keepOnly(owner, List.of());
        assertFalse(store.isUnsettled(owner));
    }
    @Test void aHeldTradesItemsGoWhereStaffSay() throws Exception {
        Escrow store = open();
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        for (Escrow.Held how : Escrow.Held.values()) {
            UUID session = UUID.randomUUID();
            store.hold(session, Map.of(a, List.of(stack(3)), b, List.of(stack(5))));
            assertEquals(Set.of(a, b), store.held(session).keySet());
            store.settleHeld(session, a, b, how);
            assertTrue(store.held(session).isEmpty());
            store.settleHeld(session, a, b, how);            // a repeat moves nothing again
        }
        assertEquals(List.of(3, 5), store.pendingFor(a).stream().map(ItemStack::getAmount).toList());
        assertEquals(List.of(5, 3), store.pendingFor(b).stream().map(ItemStack::getAmount).toList());
    }
}
