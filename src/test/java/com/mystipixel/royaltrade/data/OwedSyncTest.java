package com.mystipixel.royaltrade.data;

import com.mystipixel.royalcommon.storage.DbExecutor;
import com.mystipixel.royalcommon.storage.TxRunner;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

/** Single steps that {@code SharedCrashTest} doesn't get to: other databases, copied servers, restarts, sizes. */
class OwedSyncTest {

    @TempDir Path folder;

    final UUID ann = new UUID(0, 1);
    final UUID apple = new UUID(1, 1);
    final Logger logger = Logger.getLogger("OwedSyncTest");
    final List<Server> servers = new ArrayList<>();
    final List<ItemStack> carried = new ArrayList<>();
    final Player player = mock(Player.class);
    HikariDataSource one;
    HikariDataSource two;
    MockedStatic<Bukkit> bukkit;

    @BeforeEach
    void setup() {
        logger.setLevel(Level.OFF);
        one = open("one.db");
        two = open("two.db");
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(() -> Bukkit.createInventory(any(), anyInt())).thenAnswer(call -> {
            Inventory probe = mock(Inventory.class);
            when(probe.addItem(any(ItemStack[].class))).thenReturn(new HashMap<>());
            return probe;
        });
        when(player.getUniqueId()).thenReturn(ann);
        PlayerInventory inventory = mock(PlayerInventory.class);
        when(player.getInventory()).thenReturn(inventory);
        when(inventory.getStorageContents()).thenReturn(new ItemStack[0]);
        when(inventory.addItem(any(ItemStack[].class))).thenAnswer(call -> {
            for (Object item : call.getArguments()) {
                carried.add((ItemStack) item);
            }
            return new HashMap<>();
        });
    }

    @AfterEach
    void close() {
        servers.forEach(server -> server.db.shutdown(Duration.ofSeconds(5)));
        one.close();
        two.close();
        bukkit.close();
    }

    private HikariDataSource open(String name) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:sqlite:" + folder.resolve(name));
        config.setMaximumPoolSize(1);
        return new HikariDataSource(config);
    }

    private String owing(String more) {
        return "version: 2\nserver: a\nclean: true\nstores:\n- old\nowed:\n  " + ann + ":\n  - id: old-1\n    profile: " + apple
                + "\n    saved: true\n    item: diamond*1\n" + more;
    }

    /** One server: its file, whether ann is on it, and the database it uses. */
    private final class Server implements SavedNotes, OwedSync.Players {
        String file = owing("");
        HikariDataSource database = one;
        boolean online;
        UUID on = apple;
        final List<UUID> told = new ArrayList<>();
        int itemBytes;
        long clock = 1;
        FakeItems.FakeDisk disk;
        Escrow escrow;
        OwedSync sync;
        DbExecutor db;
        Queue<Runnable> main;
        final Map<String, String> notes = new HashMap<>();

        void start() throws Exception {
            if (db != null) {
                db.shutdown(Duration.ofSeconds(5));
            }
            servers.add(this);
            Queue<Runnable> mine = new ConcurrentLinkedQueue<>();
            main = mine;
            disk = new FakeItems.FakeDisk();
            Path data = Files.createDirectories(folder.resolve("run" + UUID.randomUUID()));
            Files.writeString(data.resolve("escrow.yml"), file);
            escrow = FakeItems.escrow(data, this, disk, () -> clock);
            escrow.load(Set.of());
            db = new DbExecutor("OwedSyncTest", mine::add, logger);
            HikariDataSource now = database;
            sync = new OwedSync(escrow, mock(TradeToggles.class), db, new OwedSync.Source() {
                @Override public TxRunner open() throws SQLException {
                    return new TxRunner(now);
                }

                @Override public void close() {
                }
            }, new OwedSync.Bytes() {
                @Override public byte[] write(ItemStack stack) {
                    return itemBytes > 0 ? new byte[itemBytes] : stack.toString().getBytes(StandardCharsets.UTF_8);
                }

                @Override public ItemStack read(byte[] stored) {
                    return FakeItems.stack(new String(stored, StandardCharsets.UTF_8), 1);
                }
            }, this, logger);
        }

        /** Everything that can happen without the disk happens. */
        void answers() throws Exception {
            for (int i = 0; i < 10; i++) {
                db.submit("idle", () -> null).get();
                for (int due = main.size(); due > 0; due--) {
                    main.remove().run();
                }
            }
        }

        /** Two ticks, with enough time between them for another server to object. */
        void run() throws Exception {
            for (int tick = 0; tick < 2; tick++) {
                sync.tick();
                for (int i = 0; i < 12; i++) {
                    disk.land(disk.requested());
                    answers();
                }
                clock += 20_000;
            }
        }

        void crash() {
            file = disk.snapshots.get((int) disk.durable() - 1);
        }

        int pending() {
            return escrow.pendingFor(ann).size();
        }

        @Override public Map<UUID, UUID> here() {
            return online ? Map.of(ann, on) : Map.of();
        }

        @Override public boolean away(UUID player) {
            return !online;
        }

        @Override public void arrived(UUID player) {
        }

        @Override public void waitsElsewhere(UUID player) {
            told.add(player);
        }

        @Override public UUID profile(UUID player) {
            return online ? on : null;
        }

        @Override public boolean hasProfiles() {
            return true;
        }

        @Override public boolean supported() {
            return true;
        }

        @Override public String read(UUID player, String key) {
            return online ? notes.getOrDefault(key, "") : null;
        }

        @Override public boolean write(UUID player, String key, String note) {
            notes.put(key, note);
            return true;
        }
    }

    private static int rows(HikariDataSource source, String state) throws SQLException {
        try (var connection = source.getConnection(); var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT COUNT(*) FROM royaltrade_owed WHERE state = '" + state + "'")) {
            row.next();
            return row.getInt(1);
        }
    }

    // ann's item has been claimed and is in the file, but its row is still there
    private Server fetching() throws Exception {
        Server a = new Server();
        a.start();
        a.run();
        assertEquals(1, rows(one, "waiting"));
        a.online = true;
        a.sync.sync();
        a.answers();
        assertEquals(1, rows(one, "claimed"));
        a.db.shutdown(Duration.ofSeconds(5));                // the crash comes when the file is written
        a.disk.land(a.disk.requested());
        a.crash();
        assertTrue(a.file.contains("received"));
        return a;
    }

    @Test
    void aPlayerIsToldOfItemsThatReachTheDatabaseAfterTheyChangedServer() throws Exception {
        Server a = new Server();
        a.start();
        Server b = new Server();
        b.file = "version: 2\nserver: b\nstores: []\n";
        b.on = new UUID(1, 2);
        b.online = true;
        b.start();
        b.run();
        assertEquals(List.of(), b.told);                     // a has not sent them yet
        a.run();
        b.run();
        assertTrue(b.told.contains(ann));
        assertEquals(Set.of(apple), b.sync.waitingElsewhere(ann));
        assertEquals(0, b.pending());
    }

    @Test
    void anotherDatabaseIsRefusedWhileItemsAreUnderWay() throws Exception {
        Server a = fetching();
        a.database = two;
        a.start();
        a.run();
        assertFalse(a.sync.isReachable());
        assertEquals(0, a.pending());
        a.crash();
        a.database = one;
        a.start();
        a.run();
        assertEquals(1, a.pending());
        assertEquals(0, rows(one, "claimed") + rows(one, "waiting"));
        a.crash();
        a.database = two;                                    // nothing is under way now
        a.start();
        a.run();
        assertTrue(a.sync.isReachable());
        assertEquals(1, a.pending());
    }

    @Test
    void aCopyOfARunningServerLeavesAloneWhatThatIsFetching() throws Exception {
        Server a = new Server();
        a.start();
        a.run();
        String copied = a.disk.snapshots.getLast();
        a.online = true;
        a.sync.sync();
        a.answers();
        assertEquals(1, rows(one, "claimed"));

        Server copy = new Server();
        copy.file = copied;
        copy.online = true;
        copy.start();
        copy.sync.tick();
        copy.answers();
        assertEquals(1, rows(one, "claimed"));
        a.run();                                             // objects by going on
        copy.clock += 20_000;
        for (int i = 0; i < 3; i++) {                        // however often it asks
            copy.sync.tick();
            copy.answers();
            assertFalse(copy.sync.isReachable());
        }
        assertEquals(1, a.pending() + copy.pending());
        copy.clock += 20_000;                                // the first was stopped
        copy.run();
        assertTrue(copy.sync.isReachable());
    }

    // the profile was saved with an item, and the file that says so was not
    private Server inDoubt() throws Exception {
        Server a = new Server();
        a.online = true;
        a.start();
        a.escrow.entered(ann);
        assertEquals(1, a.escrow.deliver(player));
        a.crash();
        assertFalse(a.file.contains("handed"));
        return a;
    }

    @Test
    void aNormalRestartKeepsTheDoubtOfACrash() throws Exception {
        Server a = inDoubt();
        a.online = false;
        for (int start = 0; start < 3; start++) {
            a.start();
            a.run();
            assertEquals(0, rows(one, "waiting") + rows(one, "arriving"));
            a.escrow.close();
            a.file = a.disk.snapshots.getLast();
            assertTrue(a.file.contains("clean: true"));
        }
        a.online = true;                                     // and her note settles it
        a.start();
        a.escrow.entered(ann);
        assertEquals(0, a.pending());
        assertEquals(1, carried.size());
    }

    @Test
    void theNoteCountsForAnItemThatIsOlderThanTheRunThatHandedItOver() throws Exception {
        Server a = inDoubt();
        a.start();
        a.escrow.entered(ann);
        assertEquals(0, a.pending());
    }

    @Test
    void staffAreToldWhatTheOldInventoryMayHaveHad() throws Exception {
        Server a = inDoubt();
        a.online = false;
        a.start();
        assertEquals(List.of(), a.escrow.changeHands(ann, apple, ann, new UUID(1, 2)));
        assertEquals(1, a.escrow.doubtful(ann, apple).size());
        assertEquals(0, a.escrow.freeFromProfile(ann, Set.of(), false));
        assertEquals(1, a.escrow.doubtful(ann, Set.of()).size());
        assertEquals(1, a.escrow.freeFromProfile(ann, Set.of(), true));
        assertEquals(1, a.pending());
    }

    @Test
    void anItemTheDatabaseWouldNotTakeStaysInTheFile() throws Exception {
        Server a = new Server();
        a.itemBytes = 2_000_000;
        a.start();
        a.run();
        assertTrue(a.sync.isReachable());
        assertEquals(0, rows(one, "waiting") + rows(one, "arriving"));
        assertFalse(a.escrow.isMoving());
        a.online = true;
        assertEquals(1, a.pending());
    }

    @Test
    void anExportBringsEverythingBackAndSendsNothingMore() throws Exception {
        Server a = new Server();
        a.start();
        a.run();
        List<Boolean> told = new ArrayList<>();
        a.sync.takeOut(told::add);
        a.run();
        assertEquals(List.of(true), told);
        a.run();
        assertEquals(0, rows(one, "waiting"));
        assertFalse(a.escrow.usesDatabase());
        a.online = true;
        assertEquals(1, a.pending());
    }

    // an item put back into an offer, and the save in between was never made
    @Test
    void anItemOfferedAgainIsNotLostWithTheSaveInBetween() throws Exception {
        Server a = new Server();
        a.file = "version: 2\nserver: a\nstores: []\n";
        a.online = true;
        a.start();
        a.escrow.entered(ann);
        ItemStack gem = FakeItems.stack("gem", 1);
        UUID trade = UUID.randomUUID();
        a.escrow.stage(trade, Map.of(ann, List.of(gem)));
        Map<String, String> saved = Map.copyOf(a.notes);     // the inventory without it
        a.escrow.takenOut(trade, ann, gem);
        a.escrow.stage(trade, Map.of(ann, List.of(gem)));
        a.escrow.giveBack(trade, ann, null);
        a.escrow.leaving(ann, List.of());
        a.disk.land(a.escrow.saveStaged());
        a.crash();
        a.notes.clear();
        a.notes.putAll(saved);
        a.start();
        a.escrow.entered(ann);
        assertEquals(1, a.pending());
    }

    private Server fresh() throws Exception {
        Server a = new Server();
        a.file = "version: 2\nserver: a\nstores: []\n";
        a.online = true;
        a.start();
        a.escrow.entered(ann);
        return a;
    }

    private int total(Server a) {
        return a.escrow.pendingFor(ann).stream().mapToInt(ItemStack::getAmount).sum();
    }

    private void failedLastSave(Server a, Map<String, String> saved) throws Exception {
        a.disk.land(a.escrow.saveStaged());
        a.crash();
        a.notes.clear();
        a.notes.putAll(saved);
        a.start();
        a.escrow.entered(ann);
    }

    @Test
    void anItemThatChangedBeforeItWasOfferedAgainIsNotLost() throws Exception {
        Server a = fresh();
        UUID trade = UUID.randomUUID();
        a.escrow.stage(trade, Map.of(ann, List.of(FakeItems.stack("sword", 1))));
        a.escrow.saved(ann, a.escrow.unsaved(ann), true);
        Map<String, String> saved = Map.copyOf(a.notes);
        a.escrow.takenOut(trade, ann, FakeItems.stack("sword", 1));
        a.escrow.stage(trade, Map.of(ann, List.of(FakeItems.stack("sworddamaged", 1))));
        a.escrow.giveBack(trade, ann, null);
        a.escrow.leaving(ann, List.of());
        failedLastSave(a, saved);
        assertEquals(1, total(a));
    }

    @Test
    void anItemThatChangedInTheInventoryIsNotLost() throws Exception {
        Server a = fresh();
        UUID trade = UUID.randomUUID();
        a.escrow.stage(trade, Map.of(ann, List.of(FakeItems.stack("sword", 1))));
        a.escrow.saved(ann, a.escrow.unsaved(ann), true);
        Map<String, String> saved = Map.copyOf(a.notes);
        a.escrow.takenOut(trade, ann, FakeItems.stack("sword", 1));
        a.escrow.release(trade);
        a.escrow.leaving(ann, List.of(FakeItems.stack("sworddamaged", 1)));
        failedLastSave(a, saved);
        assertEquals(1, total(a));
    }

    private static String owner(HikariDataSource source) throws SQLException {
        try (var connection = source.getConnection(); var statement = connection.createStatement();
             var row = statement.executeQuery("SELECT state, profile FROM royaltrade_owed")) {
            return row.next() ? row.getString(1) + " " + row.getString(2) : "none";
        }
    }

    // claimed in the database, the coop change is on disk, and the crash comes before the claim's answer
    private Server claimedAndMoved(UUID toPlayer, UUID toProfile) throws Exception {
        Server a = new Server();
        a.start();
        a.run();
        a.online = true;
        a.sync.sync();
        a.db.submit("idle", () -> null).get();
        while (rows(one, "claimed") == 0) {
            a.main.remove().run();
            a.db.submit("idle", () -> null).get();
        }
        a.online = false;
        a.escrow.changeHands(ann, apple, toPlayer, toProfile);
        a.crash();
        assertFalse(a.file.contains("received"), a.file);
        assertTrue(a.file.contains("moves"));
        a.start();
        a.run();
        a.run();
        return a;
    }

    @Test
    void aProfileThatChangedHandsTakesAnItemACrashLeftClaimed() throws Exception {
        UUID pear = new UUID(1, 2);
        claimedAndMoved(ann, pear);
        assertEquals("waiting " + pear, owner(one));
    }

    @Test
    void aDeletedProfileTakesAnItemACrashLeftClaimed() throws Exception {
        claimedAndMoved(null, null);
        assertEquals("none", owner(one));
    }

    @Test
    void afterAnExportAnyDatabaseIsFine() throws Exception {
        Server a = new Server();
        a.start();
        a.run();
        List<Boolean> told = new ArrayList<>();
        a.sync.takeOut(told::add);
        a.run();
        a.run();
        assertEquals(List.of(true), told);
        a.escrow.close();
        a.file = a.disk.snapshots.getLast();
        a.database = two;
        a.start();
        a.escrow.changeHands(ann, apple, ann, new UUID(1, 2));   // before the first contact
        a.run();
        assertTrue(a.sync.isReachable());
    }

    @Test
    void anItemOfAFailedLastSaveIsNotMovedWithTheProfile() throws Exception {
        Server a = fresh();
        UUID trade = UUID.randomUUID();
        a.escrow.stage(trade, Map.of(ann, List.of(FakeItems.stack("gem", 1))));
        a.escrow.giveBack(trade, ann, null);
        a.escrow.stopping(Set.of(ann));                      // her save is failing, so the stored inventory has it
        a.escrow.close();
        a.file = a.disk.snapshots.getLast();
        a.online = false;
        a.start();
        assertEquals(List.of(), a.escrow.changeHands(ann, apple, ann, new UUID(1, 2)));
    }

    @Test
    void anItemHandedOverBeforeAFailedLastSaveIsNotDroppedWithTheProfile() throws Exception {
        Server a = fresh();
        UUID trade = UUID.randomUUID();
        a.escrow.stage(trade, Map.of(ann, List.of(FakeItems.stack("gem", 1))));
        a.escrow.saved(ann, a.escrow.unsaved(ann), true);
        a.escrow.takenOut(trade, ann, FakeItems.stack("gem", 1));
        a.escrow.release(trade);
        a.escrow.stopping(Set.of(ann));
        a.escrow.close();
        a.file = a.disk.snapshots.getLast();
        a.online = false;
        a.start();
        a.escrow.changeHands(ann, apple, ann, new UUID(1, 2));
        assertEquals(1, a.escrow.outstanding().getOrDefault(ann, 0));
    }
}
