package com.mystipixel.royaltrade.data;

import com.mystipixel.royalcommon.storage.Dialect;
import com.mystipixel.royalcommon.storage.DuplicateServerCheck;
import com.mystipixel.royalcommon.storage.TxRunner;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * The shared database's side of waiting trade items and of {@code /trade toggle}. Every method may be repeated after
 * an unknown outcome. Database thread only.
 *
 * <p>A row is {@code arriving} until the server that sent it has taken the item out of its own file, then
 * {@code waiting}, and {@code claimed} from the moment a server wants it until that server has it on file. Only a
 * waiting row stands for an item by itself; the other two are looked after by the server that is named in them.
 */
final class OwedTable {

    private static final String ARRIVING = "arriving";
    private static final String WAITING = "waiting";
    private static final String CLAIMED = "claimed";
    // MySQL takes long lists of ids, but not without end
    private static final int IDS_AT_ONCE = 200;

    /** An item as the database has it. @param since when it came to be owed to this player on this profile */
    record Row(String id, UUID player, UUID profile, byte[] item, long since) {
    }

    /** Whose items to look for: a player's on one profile, or all this server may give them when it has no profiles. */
    record Wanted(UUID player, UUID profile) {
    }

    /** @param elsewhere the profiles on which more is waiting, by player */
    record Found(List<Row> claimed, Map<UUID, Set<UUID>> elsewhere, boolean more) {
    }

    private interface Binder {
        void bind(PreparedStatement statement) throws SQLException;
    }

    private final TxRunner db;
    private final String server;
    private final DuplicateServerCheck duplicate;

    OwedTable(TxRunner db, String server, Logger logger) {
        this.db = db;
        this.server = server;
        this.duplicate = new DuplicateServerCheck(db, "royaltrade", server, logger);
    }

    void create() throws SQLException {
        boolean mysql = db.dialect() == Dialect.MYSQL;
        String index = mysql ? ", INDEX royaltrade_owed_player (player, state), INDEX royaltrade_owed_server (server)" : "";
        try (Connection connection = db.dataSource().getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS royaltrade_owed (id VARCHAR(64) NOT NULL PRIMARY KEY,"
                    + " player VARCHAR(36) NOT NULL, profile VARCHAR(36) NOT NULL, server VARCHAR(64) NOT NULL,"
                    + " state VARCHAR(8) NOT NULL, item " + (mysql ? "MEDIUMBLOB" : "BLOB") + " NOT NULL,"
                    + " created_at BIGINT NOT NULL" + index + ")");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS royaltrade_owed_moves (id VARCHAR(64) NOT NULL PRIMARY KEY,"
                    + " done_at BIGINT NOT NULL)");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS royaltrade_toggles (player VARCHAR(36) NOT NULL,"
                    + " profile VARCHAR(36) NOT NULL, blocking INT NOT NULL, updated_at BIGINT NOT NULL,"
                    + " PRIMARY KEY (player, profile))");
            statement.executeUpdate("CREATE TABLE IF NOT EXISTS royaltrade_database (one INT NOT NULL PRIMARY KEY,"
                    + " id VARCHAR(36) NOT NULL)");
            if (!mysql) {
                statement.executeUpdate("CREATE INDEX IF NOT EXISTS royaltrade_owed_player ON royaltrade_owed (player, state)");
            }
        }
        duplicate.createTable();
    }

    /** Tells this database from any other. */
    String id() throws SQLException {
        return db.inTransaction(tx -> {
            try (PreparedStatement first = tx.connection().prepareStatement(db.dialect().insertIgnore()
                    + " INTO royaltrade_database (one, id) VALUES (1, ?)")) {
                first.setString(1, UUID.randomUUID().toString());
                first.executeUpdate();
            }
            try (Statement select = tx.connection().createStatement();
                 ResultSet row = select.executeQuery("SELECT id FROM royaltrade_database WHERE one = 1")) {
                row.next();
                return row.getString(1);
            }
        });
    }

    /** False when another running server says it is this one: then nothing may be sent or claimed. */
    boolean alone() throws SQLException {
        return duplicate.beat();
    }

    /**
     * After a start, or after something went wrong: finishes this server's half-done rows. {@code sending} and
     * {@code received} are what its file has. A row it sent and no longer has is the item; one it claimed and never
     * wrote down still is.
     */
    void recover(Set<String> sending, Set<String> received) throws SQLException {
        db.inTransaction(tx -> {
            Map<String, String> mine = new HashMap<>();
            try (PreparedStatement select = tx.connection().prepareStatement("SELECT id, state FROM royaltrade_owed"
                    + " WHERE server = ? AND state <> '" + WAITING + "'" + db.dialect().forUpdate())) {
                select.setString(1, server);
                try (ResultSet row = select.executeQuery()) {
                    while (row.next()) {
                        mine.put(row.getString(1), row.getString(2));
                    }
                }
            }
            mine.keySet().removeIf(id -> (mine.get(id).equals(ARRIVING) ? sending : received).contains(id));
            update(tx.connection(), "UPDATE royaltrade_owed SET state = '" + WAITING + "' WHERE id = ?", mine.keySet());
            return null;
        });
    }

    /** Copies an item in. It is not there to be claimed until {@link #settle}. */
    void send(Row row) throws SQLException {
        db.inTransaction(tx -> {
            if (has(tx.connection(), row.id())) {
                return null;                     // an earlier try that was not answered
            }
            try (PreparedStatement insert = tx.connection().prepareStatement("INSERT INTO royaltrade_owed"
                    + " (id, player, profile, server, state, item, created_at) VALUES (?, ?, ?, ?, '" + ARRIVING + "', ?, ?)")) {
                insert.setString(1, row.id());
                insert.setString(2, row.player().toString());
                insert.setString(3, text(row.profile()));
                insert.setString(4, server);
                insert.setBytes(5, row.item());
                insert.setLong(6, row.since());
                insert.executeUpdate();
            }
            return null;
        });
    }

    private static boolean has(Connection connection, String id) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement("SELECT 1 FROM royaltrade_owed WHERE id = ?")) {
            select.setString(1, id);
            try (ResultSet row = select.executeQuery()) {
                return row.next();
            }
        }
    }

    /** The sender no longer has these: from now on the rows are the items. */
    void settle(Collection<String> ids) throws SQLException {
        db.inTransaction(tx -> update(tx.connection(), "UPDATE royaltrade_owed SET state = '" + WAITING
                + "' WHERE id = ? AND state = '" + ARRIVING + "'", ids));
    }

    /** Claims what is waiting for these players, except the ids in {@code not}. */
    Found claim(Collection<Wanted> wanted, Set<String> not, int most) throws SQLException {
        if (wanted.isEmpty()) {
            return new Found(List.of(), Map.of(), false);
        }
        Map<UUID, Wanted> byPlayer = new HashMap<>();
        wanted.forEach(one -> byPlayer.put(one.player(), one));
        String sql = "SELECT id, player, profile, server FROM royaltrade_owed WHERE state = '" + WAITING
                + "' AND player IN (" + marks(byPlayer.size()) + ")";
        return claim(sql, statement -> {
            int i = 1;
            for (UUID player : byPlayer.keySet()) {
                statement.setString(i++, player.toString());
            }
        }, byPlayer, not, most);
    }

    /** Claims whatever this server sent, for whoever: to keep items in files again. */
    Found claimAll(Set<String> not, int most) throws SQLException {
        return claim("SELECT id, player, profile, server FROM royaltrade_owed WHERE state = '" + WAITING
                + "' AND server = ?", statement -> statement.setString(1, server), null, not, most);
    }

    private Found claim(String sql, Binder binder, Map<UUID, Wanted> wanted, Set<String> not, int most) throws SQLException {
        return db.inTransaction(tx -> {
            List<Row> found = new ArrayList<>();
            Map<UUID, Set<UUID>> elsewhere = new HashMap<>();
            boolean more = false;
            try (PreparedStatement select = tx.connection().prepareStatement(sql)) {
                binder.bind(select);
                try (ResultSet row = select.executeQuery()) {
                    while (row.next()) {
                        UUID player = UUID.fromString(row.getString(2));
                        UUID profile = profile(row.getString(3));
                        if (not.contains(row.getString(1))) {
                            continue;
                        }
                        if (wanted != null && !mayHave(wanted.get(player), profile, row.getString(4))) {
                            if (profile != null && wanted.get(player).profile() != null) {
                                elsewhere.computeIfAbsent(player, k -> new HashSet<>()).add(profile);
                            }
                        } else if (found.size() < most) {
                            found.add(new Row(row.getString(1), player, profile, null, 0L));
                        } else {
                            more = true;
                        }
                    }
                }
            }
            List<Row> claimed = new ArrayList<>();
            for (Row row : found) {
                Row taken = take(tx.connection(), row.id());
                if (taken != null) {
                    claimed.add(taken);
                }
            }
            return new Found(claimed, elsewhere, more);
        });
    }

    // Without profiles each server has inventories of its own, so it only pays what it owes itself. The same goes for
    // an item without a profile where there are profiles
    private boolean mayHave(Wanted wanted, UUID profile, String owedBy) {
        return wanted.profile() != null && profile != null ? profile.equals(wanted.profile()) : owedBy.equals(server);
    }

    // null when another server was first. Its owner is read again: it can have changed hands since it was found
    private Row take(Connection connection, String id) throws SQLException {
        try (PreparedStatement claim = connection.prepareStatement("UPDATE royaltrade_owed SET state = '" + CLAIMED
                + "', server = ? WHERE id = ? AND state = '" + WAITING + "'")) {
            claim.setString(1, server);
            claim.setString(2, id);
            if (claim.executeUpdate() != 1) {
                return null;
            }
        }
        try (PreparedStatement select = connection.prepareStatement("SELECT player, profile, item"
                + " FROM royaltrade_owed WHERE id = ?")) {
            select.setString(1, id);
            try (ResultSet row = select.executeQuery()) {
                return !row.next() ? null
                        : new Row(id, UUID.fromString(row.getString(1)), profile(row.getString(2)), row.getBytes(3), 0L);
            }
        }
    }

    /** This server has the claimed items on file, so the rows go. */
    void delete(Collection<String> ids) throws SQLException {
        db.inTransaction(tx -> update(tx.connection(), "DELETE FROM royaltrade_owed WHERE id = ? AND state = '" + CLAIMED + "'",
                ids));
    }

    /**
     * What a player was owed on a profile goes to another, or is deleted. Once, however often it is asked, and only
     * what was there at the time: this may come much later, when the player is back on that profile.
     */
    void move(Escrow.Move move) throws SQLException {
        db.inTransaction(tx -> {
            try (PreparedStatement mark = tx.connection().prepareStatement(db.dialect().insertIgnore()
                    + " INTO royaltrade_owed_moves (id, done_at) VALUES (?, ?)")) {
                mark.setString(1, move.id());
                mark.setLong(2, System.currentTimeMillis());
                if (mark.executeUpdate() == 0) {
                    return null;
                }
            }
            // one that is claimed is on its way into another server's file
            String which = " WHERE player = ? AND profile = ? AND created_at <= ? AND state <> '" + CLAIMED + "'";
            boolean gone = move.toPlayer() == null;
            try (PreparedStatement change = tx.connection().prepareStatement(gone ? "DELETE FROM royaltrade_owed" + which
                    : "UPDATE royaltrade_owed SET player = ?, profile = ?, created_at = ?" + which)) {
                int i = 1;
                if (!gone) {
                    change.setString(i++, move.toPlayer().toString());
                    change.setString(i++, move.toProfile().toString());
                    change.setLong(i++, move.at());
                }
                change.setString(i++, move.player().toString());
                change.setString(i++, move.profile().toString());
                change.setLong(i, move.at());
                change.executeUpdate();
            }
            return null;
        });
    }

    /** The mark is not needed any more once no file asks for the move. */
    void forgetMoves(Collection<String> ids) throws SQLException {
        db.inTransaction(tx -> update(tx.connection(), "DELETE FROM royaltrade_owed_moves WHERE id = ?", ids));
    }

    /** How many items are waiting, by player. */
    Map<UUID, Integer> waiting() throws SQLException {
        return db.inTransaction(tx -> {
            Map<UUID, Integer> out = new HashMap<>();
            try (Statement statement = tx.connection().createStatement(); ResultSet row = statement.executeQuery(
                    "SELECT player, COUNT(*) FROM royaltrade_owed WHERE state = '" + WAITING + "' GROUP BY player")) {
                while (row.next()) {
                    out.put(UUID.fromString(row.getString(1)), row.getInt(2));
                }
            }
            return out;
        });
    }

    /** Lets this server give a player what waits on a profile that does not {@code exist}. */
    OwedSync.Released release(UUID player, Set<UUID> exist) throws SQLException {
        return db.inTransaction(tx -> {
            List<String> gone = new ArrayList<>();
            int kept = 0;
            try (PreparedStatement select = tx.connection().prepareStatement("SELECT id, profile FROM royaltrade_owed"
                    + " WHERE player = ? AND profile <> '' AND state = '" + WAITING + "'" + db.dialect().forUpdate())) {
                select.setString(1, player.toString());
                try (ResultSet row = select.executeQuery()) {
                    while (row.next()) {
                        if (!exist.contains(UUID.fromString(row.getString(2)))) {
                            gone.add(row.getString(1));
                        } else {
                            kept++;
                        }
                    }
                }
            }
            int freed = 0;
            for (String id : gone) {
                try (PreparedStatement free = tx.connection().prepareStatement("UPDATE royaltrade_owed SET profile = '',"
                        + " server = ? WHERE id = ? AND state = '" + WAITING + "'")) {
                    free.setString(1, server);
                    free.setString(2, id);
                    freed += free.executeUpdate();
                }
            }
            return new OwedSync.Released(freed, kept);
        });
    }

    // ---- /trade toggle

    void saveToggle(UUID player, boolean blocking, long at) throws SQLException {
        db.inTransaction(tx -> {
            try (PreparedStatement update = tx.connection().prepareStatement("UPDATE royaltrade_toggles SET blocking = ?,"
                    + " updated_at = ? WHERE player = ? AND profile = ''")) {
                update.setInt(1, blocking ? 1 : 0);
                update.setLong(2, at);
                update.setString(3, player.toString());
                update.executeUpdate();
            }
            addToggle(tx.connection(), player, blocking, at);
            return null;
        });
    }

    /** What this server's file said before it used the database. A choice that is there already wins. */
    void importToggles(Collection<UUID> blocking) throws SQLException {
        db.inTransaction(tx -> {
            for (UUID player : blocking) {
                addToggle(tx.connection(), player, true, 0L);
            }
            return null;
        });
    }

    private void addToggle(Connection connection, UUID player, boolean blocking, long at) throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement(db.dialect().insertIgnore()
                + " INTO royaltrade_toggles (player, profile, blocking, updated_at) VALUES (?, '', ?, ?)")) {
            insert.setString(1, player.toString());
            insert.setInt(2, blocking ? 1 : 0);
            insert.setLong(3, at);
            insert.executeUpdate();
        }
    }

    /** The choices of these players, where they made one. */
    Map<UUID, Boolean> toggles(Collection<UUID> players) throws SQLException {
        Map<UUID, Boolean> out = new HashMap<>();
        if (players.isEmpty()) {
            return out;
        }
        return db.inTransaction(tx -> {
            out.clear();
            try (PreparedStatement select = tx.connection().prepareStatement("SELECT player, blocking FROM"
                    + " royaltrade_toggles WHERE profile = '' AND player IN (" + marks(players.size()) + ")")) {
                int i = 1;
                for (UUID player : players) {
                    select.setString(i++, player.toString());
                }
                try (ResultSet row = select.executeQuery()) {
                    while (row.next()) {
                        out.put(UUID.fromString(row.getString(1)), row.getInt(2) != 0);
                    }
                }
            }
            return out;
        });
    }

    // ----

    private static Void update(Connection connection, String sql, Collection<String> ids) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            int queued = 0;
            for (String id : ids) {
                statement.setString(1, id);
                statement.addBatch();
                if (++queued % IDS_AT_ONCE == 0) {
                    statement.executeBatch();
                }
            }
            if (queued % IDS_AT_ONCE != 0) {
                statement.executeBatch();
            }
        }
        return null;
    }

    private static String marks(int count) {
        return String.join(", ", Collections.nCopies(count, "?"));
    }

    private static String text(UUID profile) {
        return profile == null ? "" : profile.toString();
    }

    private static UUID profile(String stored) {
        return stored.isEmpty() ? null : UUID.fromString(stored);
    }
}
