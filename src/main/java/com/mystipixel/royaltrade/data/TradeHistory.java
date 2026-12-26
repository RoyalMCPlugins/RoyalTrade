package com.mystipixel.royaltrade.data;

import com.mystipixel.royalcommon.storage.Database;
import com.mystipixel.royalcommon.storage.DbExecutor;
import com.mystipixel.royalcommon.storage.Dialect;
import com.mystipixel.royalcommon.storage.SchemaVersion;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Completed trades with the real items, for {@code /trade log} and {@code /trade view}. Written after the
 * commit in the background, so a failure is logged and the trade stands.
 */
public final class TradeHistory {

    /**
     * One trade as listed; coins are what each player offered. The profiles are null for a trade made without
     * RoyalSkyblock.
     */
    public record Entry(UUID id, long at, UUID a, String nameA, UUID b, String nameB, double coinsA, double coinsB,
                        UUID profileA, UUID profileB) {
    }

    /** One trade with its items, still serialised. */
    public record Details(Entry entry, byte[] itemsA, byte[] itemsB) {
    }

    private static final int SCHEMA = 1;
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(10);
    private static final String LISTED = "id, traded_at, a_uuid, a_name, b_uuid, b_name, a_coins, b_coins, a_profile, b_profile";

    private final Database database;
    private final DbExecutor executor;
    private final Logger logger;

    /** Takes over both, also when it throws. */
    public TradeHistory(Database database, DbExecutor executor, Logger logger) throws SQLException {
        this.database = database;
        this.executor = executor;
        this.logger = logger;
        try {
            new SchemaVersion(database.tx(), "royaltrade").ensure(SCHEMA, TradeHistory::migrate);
            addProfiles();
        } catch (SQLException | RuntimeException e) {
            close();
            throw e;
        }
    }

    private static void migrate(Connection connection, Dialect dialect, int from, int to) throws SQLException {
        String items = dialect == Dialect.MYSQL ? "MEDIUMBLOB" : "BLOB";
        String indexes = dialect == Dialect.MYSQL
                ? ", INDEX royaltrade_trades_a (a_uuid, traded_at), INDEX royaltrade_trades_b (b_uuid, traded_at)" : "";
        try (Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS royaltrade_trades ("
                    + "id VARCHAR(36) PRIMARY KEY, traded_at BIGINT NOT NULL, "
                    + "a_uuid VARCHAR(36) NOT NULL, a_name VARCHAR(32) NOT NULL, "
                    + "b_uuid VARCHAR(36) NOT NULL, b_name VARCHAR(32) NOT NULL, "
                    + "a_coins DOUBLE NOT NULL, b_coins DOUBLE NOT NULL, "
                    + "a_items " + items + " NOT NULL, b_items " + items + " NOT NULL" + indexes + ")");
            if (dialect != Dialect.MYSQL) {
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS royaltrade_trades_a ON royaltrade_trades (a_uuid, traded_at)");
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS royaltrade_trades_b ON royaltrade_trades (b_uuid, traded_at)");
            }
        }
    }

    // outside the schema's version, so that the version before this one still opens the table
    private void addProfiles() throws SQLException {
        for (String column : List.of("a_profile", "b_profile")) {
            try (Connection connection = database.dataSource().getConnection();
                 Statement statement = connection.createStatement()) {
                if (has(statement, column)) {
                    continue;
                }
                try {
                    statement.executeUpdate("ALTER TABLE royaltrade_trades ADD COLUMN " + column + " VARCHAR(36)");
                } catch (SQLException e) {
                    if (!has(statement, column)) {       // or another server was first
                        throw e;
                    }
                }
            }
        }
    }

    private static boolean has(Statement statement, String column) {
        try (ResultSet none = statement.executeQuery("SELECT " + column + " FROM royaltrade_trades WHERE 1 = 0")) {
            return true;
        } catch (SQLException missing) {
            return false;
        }
    }

    /** Main thread. Never throws: the trade has already happened. */
    public void record(UUID id, Player a, UUID profileA, Player b, UUID profileB, List<ItemStack> aGave, List<ItemStack> bGave,
                       double aCoins, double bCoins) {
        try {
            save(new Details(new Entry(id, System.currentTimeMillis(), a.getUniqueId(), a.getName(), b.getUniqueId(),
                    b.getName(), aCoins, bCoins, profileA, profileB),
                    ItemStack.serializeItemsAsBytes(aGave), ItemStack.serializeItemsAsBytes(bGave)));
        } catch (RuntimeException | LinkageError e) {
            logger.log(Level.SEVERE, "Could not add trade " + id + " to the history; trades.log has it", e);
        }
    }

    CompletableFuture<Integer> save(Details trade) {
        Entry entry = trade.entry();
        return executor.submit("record trade " + entry.id(), () -> database.tx().inTransaction(tx -> {
            try (PreparedStatement insert = tx.connection().prepareStatement("INSERT INTO royaltrade_trades"
                    + " (id, traded_at, a_uuid, a_name, b_uuid, b_name, a_coins, b_coins, a_items, b_items, a_profile, b_profile)"
                    + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                insert.setString(1, entry.id().toString());
                insert.setLong(2, entry.at());
                insert.setString(3, entry.a().toString());
                insert.setString(4, entry.nameA());
                insert.setString(5, entry.b().toString());
                insert.setString(6, entry.nameB());
                insert.setDouble(7, entry.coinsA());
                insert.setDouble(8, entry.coinsB());
                insert.setBytes(9, trade.itemsA());
                insert.setBytes(10, trade.itemsB());
                insert.setString(11, Objects.toString(entry.profileA(), null));
                insert.setString(12, Objects.toString(entry.profileB(), null));
                return insert.executeUpdate();
            }
        }));
    }

    /**
     * A player's trades, newest first. {@code player} is null for a name this server doesn't know, which is
     * then looked up as it was written at the time.
     */
    public CompletableFuture<List<Entry>> of(UUID player, String name, int offset, int limit) {
        String where = player != null ? "a_uuid = ? OR b_uuid = ?" : "LOWER(a_name) = LOWER(?) OR LOWER(b_name) = LOWER(?)";
        String value = player != null ? player.toString() : name;
        return executor.submit("list trades", () -> database.tx().inTransaction(tx -> {
            try (PreparedStatement query = tx.connection().prepareStatement("SELECT " + LISTED
                    + " FROM royaltrade_trades WHERE " + where + " ORDER BY traded_at DESC, id LIMIT ? OFFSET ?")) {
                query.setString(1, value);
                query.setString(2, value);
                query.setInt(3, limit);
                query.setInt(4, offset);
                List<Entry> out = new ArrayList<>();
                try (ResultSet row = query.executeQuery()) {
                    while (row.next()) {
                        out.add(entry(row));
                    }
                }
                return out;
            }
        }));
    }

    /** The trade whose id is {@code id} or the only one that starts with it; null when there is none. */
    public CompletableFuture<Details> find(String id) {
        return executor.submit("read a trade", () -> database.tx().inTransaction(tx -> {
            try (PreparedStatement query = tx.connection().prepareStatement("SELECT " + LISTED
                    + ", a_items, b_items FROM royaltrade_trades WHERE id LIKE ? LIMIT 2")) {
                query.setString(1, id + "%");
                try (ResultSet row = query.executeQuery()) {
                    if (!row.next()) {
                        return null;
                    }
                    Details found = new Details(entry(row), row.getBytes("a_items"), row.getBytes("b_items"));
                    return row.next() ? null : found;
                }
            }
        }));
    }

    public CompletableFuture<Integer> deleteBefore(long time) {
        return executor.submit("delete old trades", () -> database.tx().inTransaction(tx -> {
            try (PreparedStatement delete = tx.connection().prepareStatement(
                    "DELETE FROM royaltrade_trades WHERE traded_at < ?")) {
                delete.setLong(1, time);
                return delete.executeUpdate();
            }
        }));
    }

    private static Entry entry(ResultSet row) throws SQLException {
        return new Entry(UUID.fromString(row.getString("id")), row.getLong("traded_at"),
                UUID.fromString(row.getString("a_uuid")), row.getString("a_name"),
                UUID.fromString(row.getString("b_uuid")), row.getString("b_name"),
                row.getDouble("a_coins"), row.getDouble("b_coins"),
                profile(row.getString("a_profile")), profile(row.getString("b_profile")));
    }

    private static UUID profile(String stored) {
        return stored == null ? null : UUID.fromString(stored);
    }

    /** Waits for queued trades to be written. Call from onDisable. */
    public void close() {
        executor.shutdown(CLOSE_TIMEOUT);
        database.close();
    }
}
