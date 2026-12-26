package com.mystipixel.royaltrade.data;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.logging.Logger;
import static org.junit.jupiter.api.Assertions.*;

class EscrowRecoveryTest {
    @TempDir Path root;
    @Test void startupLeavesPaymentHeldSessionInEscrowButSweepsOrdinarySession() throws Exception {
        UUID held = UUID.randomUUID(), ordinary = UUID.randomUUID(), owner = UUID.randomUUID();
        Path folder = Files.createDirectory(root.resolve("data"));
        Path file = folder.resolve("escrow.yml");
        Files.writeString(file, "escrow:\n  " + held + ":\n    " + owner + ": []\n  "
                + ordinary + ":\n    " + owner + ": []\n");
        var store = new Escrow(folder.toFile(), Logger.getLogger("test"), Runnable::run, SavedNotes.NONE);
        assertEquals(0, store.load(Set.of(held)));
        String saved = Files.readString(file);
        assertTrue(saved.contains(held.toString()));
        assertFalse(saved.contains(ordinary.toString()));
    }
    @Test void corruptedEscrowCannotSilentlyLoadAsEmpty() throws Exception {
        Path folder = Files.createDirectory(root.resolve("data"));
        Files.writeString(folder.resolve("escrow.yml"), "escrow: [unterminated\n");
        assertThrows(IllegalStateException.class, () -> new Escrow(folder.toFile(), Logger.getLogger("test"), Runnable::run, SavedNotes.NONE).load(Set.of()));
    }
    @Test void persistenceFailurePropagatesInsteadOfReleasingAnUnwrittenEscrow() throws Exception {
        Path folder = Files.createDirectory(root.resolve("data"));
        var store = new Escrow(folder.toFile(), Logger.getLogger("test"), Runnable::run, SavedNotes.NONE);
        store.load(Set.of());
        Files.move(folder, root.resolve("saved")); Files.createFile(folder);
        store.release(UUID.randomUUID());
        assertThrows(java.io.UncheckedIOException.class, store::flush);
    }
    @Test void closeWritesTheLastChangeEvenIfNobodyFlushed() throws Exception {
        Path folder = Files.createDirectory(root.resolve("data"));
        UUID session = UUID.randomUUID();
        Files.writeString(folder.resolve("escrow.yml"), "escrow:\n  " + session + ":\n    " + UUID.randomUUID() + ": []\n");
        var store = new Escrow(folder.toFile(), Logger.getLogger("test"), Runnable::run, SavedNotes.NONE);
        store.load(Set.of(session));
        store.release(session);
        store.close();
        assertFalse(Files.readString(folder.resolve("escrow.yml")).contains(session.toString()));
    }
    @Test void aFailedLoadNeverWritesOverTheFileOnClose() throws Exception {
        Path folder = Files.createDirectory(root.resolve("data"));
        String corrupt = "escrow: [unterminated\n";
        Files.writeString(folder.resolve("escrow.yml"), corrupt);
        var store = new Escrow(folder.toFile(), Logger.getLogger("test"), Runnable::run, SavedNotes.NONE);
        assertThrows(IllegalStateException.class, () -> store.load(Set.of()));
        store.close();
        assertEquals(corrupt, Files.readString(folder.resolve("escrow.yml")));
    }
    @Test void afterAWriteLandsTheCallbackGoesThroughTheMainThreadExecutor() throws Exception {
        Path folder = Files.createDirectory(root.resolve("data"));
        List<Runnable> mainThread = Collections.synchronizedList(new ArrayList<>());
        var store = new Escrow(folder.toFile(), Logger.getLogger("test"), mainThread::add, SavedNotes.NONE);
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
        var store = new Escrow(folder.toFile(), Logger.getLogger("test"), Runnable::run, SavedNotes.NONE);
        store.load(Set.of());
        store.stage(UUID.randomUUID(), Map.of(UUID.randomUUID(), List.of()));
        assertFalse(store.isDurable());
        long seq = store.saveStaged();
        store.flush();
        assertTrue(store.isDurable());
        assertEquals(seq, store.saveStaged());               // nothing new, so no new write
        store.close();
    }

    // version 1 kept lists of plain items, without ids or profiles
    @Test void aFileFromBeforeProfilesKeepsEveryItemAndABackup() throws Exception {
        Path folder = Files.createDirectory(root.resolve("data"));
        UUID held = UUID.randomUUID(), open = UUID.randomUUID(), a = UUID.randomUUID(), b = UUID.randomUUID();
        String old = "escrow:\n  " + held + ":\n    " + a + ": [gem*1]\n  " + open + ":\n    " + b + ": [sword*1]\n"
                + "pending:\n  " + a + ": [log*3]\nhanded-over:\n  " + a + ": [coal*2]\n";
        Files.writeString(folder.resolve("escrow.yml"), old);
        var disk = new FakeItems.FakeDisk();
        Escrow store = FakeItems.escrow(folder, SavedNotes.NONE, disk);
        assertEquals(2, store.load(Set.of(held)));
        assertEquals(old, Files.readString(folder.resolve("escrow-v1-backup.yml")));
        for (int start = 0; start < 2; start++) {
            assertEquals(Set.of("coal", "log"), names(store.pendingFor(a)));
            assertEquals(Set.of("sword"), names(store.pendingFor(b)));
            assertEquals(Set.of("gem"), names(store.held(held).get(a)));
            assertFalse(store.awaitsSave(held));
            Files.writeString(folder.resolve("escrow.yml"), disk.snapshots.getLast());
            store = FakeItems.escrow(folder, SavedNotes.NONE, disk);       // and the new format reads back the same
            assertEquals(0, store.load(Set.of(held)));
        }
    }
    @Test void aFileFromANewerVersionIsLeftAlone() throws Exception {
        Path folder = Files.createDirectory(root.resolve("data"));
        Files.writeString(folder.resolve("escrow.yml"), "version: 4\n");
        var store = new Escrow(folder.toFile(), Logger.getLogger("test"), Runnable::run, SavedNotes.NONE);
        assertThrows(IllegalStateException.class, () -> store.load(Set.of()));
        store.close();
        assertEquals("version: 4\n", Files.readString(folder.resolve("escrow.yml")));
    }

    private static Set<String> names(List<ItemStack> items) {
        return items.stream().map(ItemStack::toString).collect(java.util.stream.Collectors.toSet());
    }
    private static List<Integer> amounts(List<ItemStack> items) {
        return items.stream().map(ItemStack::getAmount).toList();
    }
    private static ItemStack stack(int amount) {
        return FakeItems.stack("gem", amount);
    }
    private Escrow open(SavedNotes notes) throws Exception {
        Escrow store = FakeItems.escrow(Files.createDirectories(root.resolve("data")), notes, new FakeItems.FakeDisk());
        store.load(Set.of());
        return store;
    }
    // items go into an offer and out of it again, which leaves them on record as handed over
    private static void inAndOut(Escrow store, UUID owner, ItemStack... items) {
        UUID trade = UUID.randomUUID();
        store.stage(trade, Map.of(owner, List.of(items)));
        for (ItemStack item : items) store.takenOut(trade, owner, item);
        store.release(trade);
    }

    @Test void withoutNotesItemsStayOnRecordUntilTheSaveThatHoldsThem() throws Exception {
        Escrow store = open(SavedNotes.NONE);
        UUID owner = UUID.randomUUID();
        inAndOut(store, owner, stack(3));
        Set<String> saving = store.unsaved(owner);
        inAndOut(store, owner, stack(5));                    // after the save was asked for
        assertTrue(store.saved(owner, saving, true));
        assertTrue(store.isUnsettled(owner));
        assertFalse(store.saved(owner, saving, true));
        store.oweAgain(owner, store.unsaved(owner));
        assertEquals(List.of(5), amounts(store.pendingFor(owner)));
        assertFalse(store.isUnsettled(owner));
    }
    @Test void withoutNotesOfferingAnItemAgainDropsItsHandedOverRecord() throws Exception {
        Escrow store = open(SavedNotes.NONE);
        UUID owner = UUID.randomUUID();
        inAndOut(store, owner, stack(3), stack(5));
        store.offeredAgain(owner, stack(4));
        store.oweAgain(owner, store.unsaved(owner));
        assertEquals(List.of(4), amounts(store.pendingFor(owner)));
        store.offeredAgain(owner, stack(1));                 // nothing on record: nothing to drop
        assertFalse(store.isUnsettled(owner));
    }
    @Test void whatThePlayerNoLongerCarriesIsNotOwedAgain() throws Exception {
        Escrow store = open(SavedNotes.NONE);
        UUID owner = UUID.randomUUID();
        inAndOut(store, owner, stack(3), stack(5));
        store.leaving(owner, Arrays.asList(null, stack(4)));
        store.oweAgain(owner, store.unsaved(owner));
        assertEquals(List.of(3, 1), amounts(store.pendingFor(owner)));
        inAndOut(store, owner, stack(3));
        store.leaving(owner, List.of());
        assertFalse(store.isUnsettled(owner));
    }
    @Test void withoutNotesACleanStopTrustsTheFinalSaveUnlessSavingWasFailing() throws Exception {
        Escrow store = open(SavedNotes.NONE);
        UUID saved = UUID.randomUUID(), failing = UUID.randomUUID();
        inAndOut(store, saved, stack(3));
        inAndOut(store, failing, stack(5));
        store.stopping(Set.of(failing));
        assertEquals(List.of(), store.pendingFor(saved));
        assertEquals(List.of(5), amounts(store.pendingFor(failing)));
    }
    @Test void aHeldTradesItemsGoWhereStaffSay() throws Exception {
        Escrow store = open(SavedNotes.NONE);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        for (Escrow.Held how : Escrow.Held.values()) {
            UUID session = UUID.randomUUID();
            store.hold(session, Map.of(a, List.of(stack(3)), b, List.of(stack(5))));
            assertEquals(Set.of(a, b), store.held(session).keySet());
            store.settleHeld(session, a, b, how);
            assertTrue(store.held(session).isEmpty());
            store.settleHeld(session, a, b, how);            // a repeat moves nothing again
        }
        assertEquals(List.of(3, 5), amounts(store.pendingFor(a)));
        assertEquals(List.of(5, 3), amounts(store.pendingFor(b)));
    }

    // one player whose profile and note the test sets
    private static class Profiles implements SavedNotes {
        UUID on = UUID.randomUUID();
        final Map<String, String> notes = new HashMap<>();
        String note(UUID player) { return notes.get(on + "/" + player); }
        @Override public UUID profile(UUID player) { return on; }
        @Override public boolean hasProfiles() { return true; }
        @Override public boolean supported() { return true; }
        @Override public String read(UUID player, String key) { return notes.getOrDefault(on + "/" + player, ""); }
        @Override public boolean write(UUID player, String key, String note) { notes.put(on + "/" + player, note); return true; }
    }
    @Test void owedItemsWaitForTheirProfile() throws Exception {
        Profiles profiles = new Profiles();
        Escrow store = open(profiles);
        UUID owner = UUID.randomUUID(), trade = UUID.randomUUID(), first = profiles.on;
        store.stage(trade, Map.of(owner, List.of(stack(3))));
        store.giveBack(trade, owner, null);
        store.saved(owner, store.unsaved(owner), true);
        assertEquals(List.of(3), amounts(store.pendingFor(owner)));

        profiles.on = UUID.randomUUID();
        store.entered(owner);
        assertEquals(List.of(), store.pendingFor(owner));
        assertEquals(Set.of(first), store.waitingElsewhere(owner));
        assertEquals(Map.of(owner, 1), store.outstanding());

        assertEquals(0, store.freeFromProfile(owner, Set.of(first, profiles.on), false));
        assertEquals(1, store.freeFromProfile(owner, Set.of(profiles.on), false));     // it was deleted
        assertEquals(List.of(3), amounts(store.pendingFor(owner)));
        assertEquals(0, store.freeFromProfile(owner, Set.of(), false));
    }
    @Test void aHeldTradesItemsBelongToTheProfilesThatTraded() throws Exception {
        Profiles profiles = new Profiles();
        Escrow store = open(profiles);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), trade = UUID.randomUUID(), traded = profiles.on;
        store.stage(trade, Map.of(a, List.of(stack(3)), b, List.of()));
        profiles.on = UUID.randomUUID();
        store.settleHeld(trade, a, b, Escrow.Held.DELIVER);
        assertEquals(List.of(), store.pendingFor(b));
        profiles.on = traded;
        assertEquals(List.of(3), amounts(store.pendingFor(b)));
    }
    @Test void theNoteKeepsWhatTheFileDoesNotSayYet() throws Exception {
        Profiles profiles = new Profiles();
        var disk = new FakeItems.FakeDisk();
        Escrow store = FakeItems.escrow(Files.createDirectory(root.resolve("data")), profiles, disk);
        store.load(Set.of());
        UUID owner = UUID.randomUUID(), trade = UUID.randomUUID();
        store.stage(trade, Map.of(owner, List.of(stack(3))));
        String offered = profiles.note(owner);
        assertTrue(offered.matches("in=;out=[\\w-]+"), offered);
        assertTrue(store.awaitsSave(trade));
        store.saved(owner, store.unsaved(owner), true);
        assertFalse(store.awaitsSave(trade));
        assertEquals(offered, profiles.note(owner));
        store.flush();                                       // staged, not submitted: the file still lacks it
        store.stage(trade, Map.of(owner, List.of(stack(3))));
        assertEquals(offered, profiles.note(owner));
        store.saveStaged();
        store.flush();
        store.stage(trade, Map.of(owner, List.of(stack(3))));
        assertEquals("", profiles.note(owner));
    }
    @Test void leavingWithoutAnotherProfilesItemsKeepsTheirRecord() throws Exception {
        Profiles profiles = new Profiles();
        Escrow store = open(profiles);
        UUID owner = UUID.randomUUID();
        inAndOut(store, owner, stack(3));
        UUID first = profiles.on;
        profiles.on = UUID.randomUUID();
        store.entered(owner);
        assertEquals(0, store.unsettled(owner));
        store.leaving(owner, List.of());
        profiles.on = first;
        assertEquals(1, store.unsettled(owner));
    }

    private Escrow restarted(SavedNotes notes, FakeItems.FakeDisk disk, Set<UUID> held) throws Exception {
        Path folder = Files.createDirectories(root.resolve("again" + UUID.randomUUID()));
        Files.writeString(folder.resolve("escrow.yml"), disk.snapshots.getLast());
        Escrow store = FakeItems.escrow(folder, notes, new FakeItems.FakeDisk());
        store.load(held);
        return store;
    }
    @Test void staffCannotFreeAnItemThatMayBeInTheProfileAlready() throws Exception {
        Profiles profiles = new Profiles();
        var disk = new FakeItems.FakeDisk();
        Escrow store = FakeItems.escrow(Files.createDirectory(root.resolve("data")), profiles, disk);
        store.load(Set.of());
        UUID owner = UUID.randomUUID();
        inAndOut(store, owner, stack(3));                    // the profile is saved with it, but we never hear of it
        UUID first = profiles.on;
        store = restarted(profiles, disk, Set.of());
        profiles.on = UUID.randomUUID();
        store.entered(owner);
        assertEquals(0, store.freeFromProfile(owner, Set.of(), false));
        assertEquals(List.of(), store.pendingFor(owner));
        profiles.on = first;
        store.entered(owner);
        assertEquals(List.of(), store.pendingFor(owner));
    }
    @Test void aHeldTradesItemIsNotDeliveredTwice() throws Exception {
        for (boolean joinsFirst : new boolean[]{true, false}) {
            Profiles profiles = new Profiles();
            var disk = new FakeItems.FakeDisk();
            Escrow store = FakeItems.escrow(Files.createDirectories(root.resolve("data" + joinsFirst)), profiles, disk);
            store.load(Set.of());
            UUID a = UUID.randomUUID(), b = UUID.randomUUID(), trade = UUID.randomUUID();
            store.stage(trade, Map.of(a, List.of(stack(3)), b, List.of()));
            store.saveStaged();
            store.handOver(trade, a, b);                     // never reaches the disk, though b is saved with it
            store = restarted(profiles, disk, Set.of(trade));
            if (joinsFirst) store.entered(b);
            store.settleHeld(trade, a, b, Escrow.Held.DELIVER);
            store.entered(b);
            assertEquals(List.of(), store.pendingFor(b));
        }
    }
    @Test void anAnnouncedItemIsStillWithItsOwner() throws Exception {
        Profiles profiles = new Profiles();
        var disk = new FakeItems.FakeDisk();
        Escrow store = FakeItems.escrow(Files.createDirectory(root.resolve("data")), profiles, disk);
        store.load(Set.of());
        UUID owner = UUID.randomUUID(), trade = UUID.randomUUID();
        store.announce(trade, owner, stack(3));
        store.saveStaged();
        assertFalse(store.awaitsSave(trade));                // not an offer yet
        assertTrue(store.held(trade).isEmpty());
        Escrow again = restarted(profiles, disk, Set.of());
        again.entered(owner);
        assertEquals(List.of(), again.pendingFor(owner));

        int writes = disk.snapshots.size();
        store.stage(trade, Map.of(owner, List.of(stack(3))));
        store.saveStaged();
        assertEquals(writes, disk.snapshots.size());         // it was on record already
        store.withdrawAll(trade);
        again = restarted(profiles, disk, Set.of());         // the note says it left the inventory
        again.entered(owner);
        assertEquals(List.of(3), amounts(again.pendingFor(owner)));
    }
    @Test void aWithdrawnItemIsForgotten() throws Exception {
        Escrow store = open(SavedNotes.NONE);
        UUID owner = UUID.randomUUID(), trade = UUID.randomUUID();
        String id = store.announce(trade, owner, stack(3));
        store.announce(trade, owner, stack(4));
        store.withdraw(trade, owner, id);
        store.withdrawAll(trade);
        store.saveStaged();
        store.stage(trade, Map.of(owner, List.of()));
        assertFalse(store.giveBack(trade, owner, null));
    }
    @Test void aServerSetUpAsACopyLeavesTheNotesOfTheFirstAlone() throws Exception {
        Profiles shared = new Profiles();
        var disk = new FakeItems.FakeDisk();
        Escrow first = FakeItems.escrow(Files.createDirectory(root.resolve("data")), shared, disk);
        first.load(Set.of());
        UUID owner = UUID.randomUUID();
        Escrow copy = restarted(shared, disk, Set.of());     // set up before the trade
        inAndOut(first, owner, stack(3));                    // saved with it, but the first server never hears of it
        copy.entered(owner);
        inAndOut(copy, owner, stack(5));
        Escrow again = restarted(shared, disk, Set.of());
        again.entered(owner);
        assertEquals(List.of(), again.pendingFor(owner));
    }
    @Test void aProfileLeftByForceKeepsItsHandOversUntilOneOfItsOwnSavesAnswers() throws Exception {
        Profiles profiles = new Profiles() {
            @Override public boolean supported() { return false; }
            @Override public String read(UUID player, String key) { return null; }
        };
        Escrow store = open(profiles);
        UUID owner = UUID.randomUUID(), first = profiles.on;
        inAndOut(store, owner, stack(3));
        Set<String> asked = store.unsaved(owner);
        assertEquals(1, asked.size());
        profiles.on = UUID.randomUUID();
        assertEquals(Set.of(), store.unsaved(owner));        // a save of the next profile says nothing about it
        assertEquals(asked, store.unsavedElsewhere(owner));
        store.leaving(owner, List.of());
        store.oweAgain(owner, asked);
        assertEquals(List.of(), store.pendingFor(owner));
        profiles.on = first;
        assertEquals(List.of(3), amounts(store.pendingFor(owner)));
    }
    @Test void onlyAFileWithItemsStopsAnOlderVersion() throws Exception {
        var disk = new FakeItems.FakeDisk();
        Escrow store = FakeItems.escrow(Files.createDirectory(root.resolve("data")), SavedNotes.NONE, disk);
        store.load(Set.of());
        assertFalse(disk.snapshots.getLast().contains("escrow:"));
        store.hold(UUID.randomUUID(), Map.of(UUID.randomUUID(), List.of(stack(3))));
        // version 1 read every key in this section as a trade's id
        var old = new org.bukkit.configuration.file.YamlConfiguration();
        old.loadFromString(disk.snapshots.getLast());
        assertThrows(IllegalArgumentException.class, () -> old.getConfigurationSection("escrow").getKeys(false).forEach(UUID::fromString));
        assertFalse(restarted(SavedNotes.NONE, disk, Set.of()).outstanding().isEmpty());
    }
    @Test void anItemIsStillFoundAfterManyRestarts() throws Exception {
        Profiles profiles = new Profiles();
        var disk = new FakeItems.FakeDisk();
        Escrow store = FakeItems.escrow(Files.createDirectory(root.resolve("data")), profiles, disk);
        store.load(Set.of());
        UUID owner = UUID.randomUUID();
        store.stage(UUID.randomUUID(), Map.of(owner, List.of(stack(3))));   // the inventory is saved without it
        store.saveStaged();
        String file = disk.snapshots.getLast();
        for (int start = 0; start < 300; start++) {
            disk = new FakeItems.FakeDisk();
            Path folder = Files.createDirectories(root.resolve("start"));
            Files.writeString(folder.resolve("escrow.yml"), file);
            store = FakeItems.escrow(folder, profiles, disk);
            store.load(Set.of());
            file = disk.snapshots.getLast();
        }
        store.entered(owner);
        assertEquals(List.of(3), amounts(store.pendingFor(owner)));
    }
    @Test void runsNobodyNeedsAreForgotten() throws Exception {
        Profiles profiles = new Profiles();
        var disk = new FakeItems.FakeDisk();
        Escrow store = FakeItems.escrow(Files.createDirectory(root.resolve("data")), profiles, disk);
        store.load(Set.of());
        store.stage(UUID.randomUUID(), Map.of(UUID.randomUUID(), List.of(stack(3))));
        store.saveStaged();
        assertEquals(1, runs(disk));
        disk = restart(profiles, disk);
        assertEquals(2, runs(disk));
        store = restarted(profiles, disk, Set.of());
        assertEquals(1, store.outstanding().size());
        var empty = new FakeItems.FakeDisk();
        FakeItems.escrow(Files.createDirectory(root.resolve("other")), profiles, empty).load(Set.of());
        assertEquals(1, runs(restart(profiles, empty)));
    }
    private FakeItems.FakeDisk restart(SavedNotes notes, FakeItems.FakeDisk disk) throws Exception {
        Path folder = Files.createDirectories(root.resolve("next" + UUID.randomUUID()));
        Files.writeString(folder.resolve("escrow.yml"), disk.snapshots.getLast());
        var after = new FakeItems.FakeDisk();
        FakeItems.escrow(folder, notes, after).load(Set.of());
        return after;
    }
    private static int runs(FakeItems.FakeDisk disk) throws Exception {
        var file = new org.bukkit.configuration.file.YamlConfiguration();
        file.loadFromString(disk.snapshots.getLast());
        return file.getStringList("stores").size();
    }
    @Test void theNoteEndsUpEmptyOnceTheFileIsWritten() throws Exception {
        Profiles profiles = new Profiles();
        var disk = new FakeItems.FakeDisk();
        Escrow store = FakeItems.escrow(Files.createDirectory(root.resolve("data")), profiles, disk);
        store.load(Set.of());
        UUID owner = UUID.randomUUID();
        inAndOut(store, owner, stack(3));
        store.saved(owner, store.unsaved(owner), true);
        store.saveStaged();
        store.shortenNotes();
        assertNotEquals("", profiles.note(owner));
        store.flush();
        store.shortenNotes();
        assertEquals("", profiles.note(owner));
    }
    @Test void aProfileThatTakesNoMoreNotesLosesNothing() throws Exception {
        Profiles profiles = new Profiles() {
            @Override public boolean write(UUID player, String key, String note) { return note.isEmpty(); }
        };
        var disk = new FakeItems.FakeDisk();
        Escrow store = FakeItems.escrow(Files.createDirectory(root.resolve("data")), profiles, disk);
        store.load(Set.of());
        UUID owner = UUID.randomUUID();
        store.stage(UUID.randomUUID(), Map.of(owner, List.of(stack(3))));
        store.saveStaged();
        store = restarted(profiles, disk, Set.of());
        store.entered(owner);
        assertEquals(List.of(3), amounts(store.pendingFor(owner)));
    }
    @Test void anOfferFromTheNextProfileLeavesTheHandOversOfTheLastAlone() throws Exception {
        Profiles profiles = new Profiles() {
            @Override public boolean supported() { return false; }
            @Override public String read(UUID player, String key) { return null; }
        };
        Escrow store = open(profiles);
        UUID owner = UUID.randomUUID();
        inAndOut(store, owner, stack(3));
        profiles.on = UUID.randomUUID();
        store.offeredAgain(owner, stack(3));
        assertEquals(1, store.unsavedElsewhere(owner).size());
    }
    @Test void itemsWithoutAProfileGoToTheFirstOneThePlayerIsOn() throws Exception {
        UUID owner = UUID.randomUUID(), trade = UUID.randomUUID();
        var disk = new FakeItems.FakeDisk();
        Escrow before = FakeItems.escrow(Files.createDirectory(root.resolve("data")), SavedNotes.NONE, disk);
        before.load(Set.of());
        before.stage(trade, Map.of(owner, List.of(stack(3))));
        before.giveBack(trade, owner, null);
        before.saveStaged();
        Profiles profiles = new Profiles();
        Escrow store = restarted(profiles, disk, Set.of());
        store.entered(owner);
        assertEquals(List.of(3), amounts(store.pendingFor(owner)));
    }
    @Test void aLeavingMembersOwedItemsGoWithTheRestOfTheirThings() throws Exception {
        Profiles profiles = new Profiles();
        Escrow store = open(profiles);
        UUID owner = UUID.randomUUID(), trade = UUID.randomUUID(), left = profiles.on, next = UUID.randomUUID();
        store.stage(trade, Map.of(owner, List.of(stack(3))));
        store.giveBack(trade, owner, null);
        store.changeHands(owner, left, owner, next);
        assertEquals(List.of(), store.pendingFor(owner));
        profiles.on = next;
        store.entered(owner);
        assertEquals(List.of(3), amounts(store.pendingFor(owner)));
    }
}
