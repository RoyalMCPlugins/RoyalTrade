package com.mystipixel.royaltrade.data;

import com.mystipixel.royalcommon.storage.Database;
import com.mystipixel.royalcommon.storage.DatabaseSettings;
import com.mystipixel.royalcommon.storage.DbExecutor;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class TradeHistoryTest {
    @TempDir Path folder;
    TradeHistory history;
    UUID a = UUID.randomUUID(), profile = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();

    @BeforeEach void open() throws Exception {
        Logger logger = Logger.getLogger("test");
        history = new TradeHistory(Database.open(DatabaseSettings.from(new YamlConfiguration()).poolName("test")
                .sqliteFile("history.db").build(), folder.toFile(), logger),
                new DbExecutor("test", Runnable::run, logger), logger);
    }
    @AfterEach void close() { history.close(); }

    private UUID trade(long at, UUID first, String nameA, UUID second, String nameB) {
        UUID id = UUID.randomUUID();
        history.save(new TradeHistory.Details(new TradeHistory.Entry(id, at, first, nameA, second, nameB, 1.5, 0, profile, null),
                new byte[]{1, 2}, new byte[]{3})).join();
        return id;
    }
    private static List<UUID> ids(List<TradeHistory.Entry> trades) {
        return trades.stream().map(TradeHistory.Entry::id).toList();
    }

    @Test void aPlayersTradesAreListedNewestFirstInPages() {
        UUID first = trade(1, a, "Ann", b, "Bob"), second = trade(2, b, "Bob", a, "Ann");
        trade(3, b, "Bob", c, "Cat");
        assertEquals(List.of(second, first), ids(history.of(a, "Ann", 0, 5).join()));
        assertEquals(List.of(first), ids(history.of(a, "Ann", 1, 5).join()));
        assertEquals(List.of(second, first), ids(history.of(null, "ann", 0, 5).join()));
    }
    @Test void oneTradeIsFoundByTheStartOfItsIdAndSurvivesARestart() throws Exception {
        UUID id = trade(1, a, "Ann", b, "Bob");
        close();
        open();
        var found = history.find(id.toString().substring(0, 8)).join();
        assertEquals(id, found.entry().id());
        assertEquals(profile, found.entry().profileA());
        assertNull(found.entry().profileB());
        assertEquals(a, found.entry().a());
        assertEquals(1.5, found.entry().coinsA());
        assertArrayEquals(new byte[]{1, 2}, found.itemsA());
        assertArrayEquals(new byte[]{3}, found.itemsB());
        assertNull(history.find("zzzzzzzz").join());
        trade(2, a, "Ann", b, "Bob");
        assertNull(history.find("").join());                 // matches both
    }
    @Test void aHistoryFromTheVersionBeforeGetsProfiles() throws Exception {
        UUID id = trade(1, a, "Ann", b, "Bob");
        close();
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + folder.resolve("history.db"));
             var statement = connection.createStatement()) {
            statement.executeUpdate("ALTER TABLE royaltrade_trades DROP COLUMN a_profile");
            statement.executeUpdate("ALTER TABLE royaltrade_trades DROP COLUMN b_profile");
        }
        open();
        assertNull(history.find(id.toString()).join().entry().profileA());
        trade(2, a, "Ann", b, "Bob");
        assertEquals(profile, history.of(a, "Ann", 0, 1).join().getFirst().profileA());
    }
    @Test void onlyOldTradesAreDeleted() {
        trade(1, a, "Ann", b, "Bob");
        UUID kept = trade(100, a, "Ann", b, "Bob");
        assertEquals(1, history.deleteBefore(50).join());
        assertEquals(List.of(kept), ids(history.of(a, "Ann", 0, 5).join()));
    }
}
