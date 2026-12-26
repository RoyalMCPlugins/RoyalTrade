package com.mystipixel.royaltrade.data;

import com.mystipixel.royalcommon.storage.TxRunner;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OwedTableTest {

    @TempDir Path folder;
    HikariDataSource source;
    OwedTable first;
    OwedTable second;
    final UUID ann = UUID.randomUUID();
    final UUID bob = UUID.randomUUID();
    final UUID apple = UUID.randomUUID();
    final UUID lime = UUID.randomUUID();

    protected HikariDataSource open() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:sqlite:" + folder.resolve("owed.db"));
        config.setMaximumPoolSize(1);
        return new HikariDataSource(config);
    }

    @BeforeEach
    void setup() throws SQLException {
        source = open();
        try (Connection connection = source.getConnection(); Statement statement = connection.createStatement()) {
            for (String table : List.of("royaltrade_owed", "royaltrade_owed_moves", "royaltrade_toggles", "royaltrade_server",
                    "royaltrade_database")) {
                statement.executeUpdate("DROP TABLE IF EXISTS " + table);
            }
        }
        Logger logger = Logger.getLogger("OwedTableTest");
        logger.setLevel(Level.OFF);
        first = new OwedTable(new TxRunner(source), "one", logger);
        second = new OwedTable(new TxRunner(source), "two", logger);
        first.create();
        second.create();                                     // both servers do
    }

    @AfterEach
    void close() {
        if (source != null) {
            source.close();
        }
    }

    private static void park(OwedTable from, String id, UUID player, UUID profile, long since) throws SQLException {
        from.send(new OwedTable.Row(id, player, profile, id.getBytes(), since));
        from.settle(List.of(id));
    }

    private static Set<String> claim(OwedTable by, UUID player, UUID profile) throws SQLException {
        return ids(by.claim(List.of(new OwedTable.Wanted(player, profile)), Set.of(), 100));
    }

    private static Set<String> ids(OwedTable.Found found) {
        return found.claimed().stream().map(OwedTable.Row::id).collect(Collectors.toSet());
    }

    @Test
    void anItemCanOnlyBeClaimedOnceItsSenderHasLetGo() throws SQLException {
        OwedTable.Row row = new OwedTable.Row("x", ann, apple, new byte[]{1, 2, 3}, 1);
        first.send(row);
        assertEquals(Set.of(), claim(second, ann, apple));
        first.send(row);                                     // an answer that got lost
        first.settle(List.of("x"));
        assertEquals(Map.of(ann, 1), second.waiting());
        OwedTable.Found found = second.claim(List.of(new OwedTable.Wanted(ann, apple)), Set.of(), 100);
        assertArrayEquals(new byte[]{1, 2, 3}, found.claimed().getFirst().item());
        assertEquals(ann, found.claimed().getFirst().player());
        assertEquals(apple, found.claimed().getFirst().profile());
        assertEquals(Set.of(), claim(first, ann, apple));
        first.delete(List.of("x"));
        second.delete(List.of("x"));
        first.recover(Set.of(), Set.of());
        assertEquals(Map.of(), first.waiting());
    }

    @Test
    void itemsStayOnTheirProfile() throws SQLException {
        park(first, "apple", ann, apple, 1);
        park(first, "any", ann, null, 1);
        OwedTable.Found found = second.claim(List.of(new OwedTable.Wanted(ann, lime)), Set.of(), 100);
        assertEquals(Set.of(), ids(found));                  // the other is for a server without profiles, or its own
        assertEquals(Map.of(ann, Set.of(apple)), found.elsewhere());
        assertEquals(Set.of("any"), claim(first, ann, lime));
        assertEquals(Set.of("apple"), claim(second, ann, apple));
    }

    @Test
    void withoutProfilesAServerOnlyPaysWhatItOwesItself() throws SQLException {
        park(first, "mine", ann, null, 1);
        park(first, "old", ann, apple, 1);
        park(second, "theirs", ann, null, 1);
        park(second, "network", ann, apple, 1);
        assertEquals(Set.of("mine", "old"), claim(first, ann, null));
    }

    @Test
    void aStartFinishesWhatACrashLeft() throws SQLException {
        for (String id : List.of("kept", "gone", "claimed", "lost")) {
            first.send(new OwedTable.Row(id, ann, apple, id.getBytes(), 1));
        }
        first.settle(List.of("claimed", "lost"));
        assertEquals(Set.of("claimed", "lost"), claim(first, ann, apple));
        second.recover(Set.of(), Set.of());                  // not its business
        assertEquals(Map.of(), first.waiting());
        first.recover(Set.of("kept"), Set.of("claimed"));
        assertEquals(Set.of("gone", "lost"), claim(second, ann, apple));
    }

    @Test
    void aProfileThatChangesHandsTakesWhatWasThereAndOnlyOnce() throws SQLException {
        park(first, "before", ann, apple, 5);
        first.send(new OwedTable.Row("under way", ann, apple, new byte[1], 5));
        park(first, "after", ann, apple, 9);
        park(first, "other", ann, lime, 5);
        Escrow.Move move = new Escrow.Move("m", 7, ann, apple, bob, lime);
        second.move(move);
        first.settle(List.of("under way"));
        assertEquals(Set.of("after"), claim(first, ann, apple));
        park(first, "again", ann, apple, 6);
        second.move(move);
        assertEquals(Set.of("again"), claim(first, ann, apple));
        // what came along is as old as the move
        second.move(new Escrow.Move("earlier", 6, bob, lime, null, null));
        assertEquals(Set.of("before", "under way"), claim(first, bob, lime));
        second.move(new Escrow.Move("deleted", 7, ann, lime, null, null));
        assertEquals(Set.of(), claim(first, ann, lime));
        second.forgetMoves(List.of("m", "earlier", "deleted"));
    }

    @Test
    void staffFreeWhatWaitsOnAProfileThatIsGone() throws SQLException {
        park(first, "gone", ann, apple, 1);
        park(first, "there", ann, lime, 1);
        assertEquals(new OwedSync.Released(1, 1), second.release(ann, Set.of(lime)));
        assertEquals(Set.of(), claim(first, ann, apple));
        assertEquals(Set.of("gone"), claim(second, ann, apple));
    }

    @Test
    void aServerTakesBackWhatItSentInParts() throws SQLException {
        for (int i = 0; i < 7; i++) {
            park(first, "f" + i, ann, i % 2 == 0 ? apple : null, 1);
        }
        park(second, "s", ann, apple, 1);
        OwedTable.Found found = first.claimAll(Set.of("f0"), 4);
        assertEquals(4, found.claimed().size());
        assertTrue(found.more());
        found = first.claimAll(Set.of("f0"), 4);
        assertEquals(2, found.claimed().size());
        assertFalse(found.more());
        assertEquals(Map.of(ann, 2), first.waiting());
    }

    @Test
    void twoServersNeverClaimTheSameItem() throws Exception {
        for (int i = 0; i < 60; i++) {
            park(first, "i" + i, ann, apple, 1);
        }
        ExecutorService threads = Executors.newFixedThreadPool(2);
        try {
            List<String> all = new ArrayList<>();
            List<Callable<List<String>>> both = List.of(() -> claimSome(first), () -> claimSome(second));
            for (Future<List<String>> claimed : threads.invokeAll(both)) {
                all.addAll(claimed.get());
            }
            assertEquals(60, all.size());
            assertEquals(60, new HashSet<>(all).size());
        } finally {
            threads.shutdownNow();
        }
    }

    private List<String> claimSome(OwedTable by) throws SQLException {
        List<String> all = new ArrayList<>();
        OwedTable.Found found;
        do {
            found = by.claim(List.of(new OwedTable.Wanted(ann, apple)), Set.of(), 7);
            found.claimed().forEach(row -> all.add(row.id()));
        } while (found.more() || !found.claimed().isEmpty());
        return all;
    }

    @Test
    void togglesAreSharedAndAnOldFileNeverWins() throws SQLException {
        first.importToggles(List.of(ann, bob));
        assertEquals(Map.of(ann, true, bob, true), second.toggles(List.of(ann, bob, apple)));
        second.saveToggle(ann, false, 5);
        first.importToggles(List.of(ann));
        assertEquals(Map.of(ann, false), first.toggles(List.of(ann)));
        first.saveToggle(apple, true, 6);
        assertEquals(Map.of(apple, true), second.toggles(List.of(apple)));
        assertEquals(Map.of(), first.toggles(List.of()));
    }

    @Test
    void aDatabaseKeepsItsName() throws SQLException {
        assertEquals(first.id(), second.id());
    }

    @Test
    void aCopiedServerIsNoticed() throws SQLException {
        assertTrue(first.alone());
        assertTrue(second.alone());
        OwedTable copy = new OwedTable(new TxRunner(source), "one", Logger.getLogger("OwedTableTest"));
        assertTrue(copy.alone());
        assertFalse(first.alone());
        assertFalse(copy.alone());
    }
}
