package com.mystipixel.royaltrade.data;

import com.mystipixel.royalcommon.storage.DbExecutor;
import com.mystipixel.royalcommon.storage.TxRunner;
import com.mystipixel.royaltrade.RoyalTradePlugin;
import org.bukkit.inventory.ItemStack;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Keeps owed items of players who are elsewhere in a shared database, so that any server can hand them over, and
 * fetches them when their player is here on the right profile. {@code /trade toggle} is shared the same way.
 *
 * <p>The file and the database can't change in one step, so an item always moves in an order that a crash can't
 * break. Going out: marked in the file, copied to the database, taken out of the file, released in the database.
 * Coming in: claimed in the database, written to the file, deleted from the database, handed over. After a crash
 * the file says how far it got.
 *
 * <p>Trading never waits for the database: without it, items stay in the file. Main thread, except where it says
 * otherwise.
 */
public final class OwedSync {

    /** How an item is put into and read from a row. */
    public interface Bytes {
        byte[] write(ItemStack stack);

        ItemStack read(byte[] stored);
    }

    /** Opens the database. Runs on the database thread, again after a failure. */
    public interface Source {
        TxRunner open() throws SQLException;

        void close();
    }

    /** What the rest of the plugin knows about players. */
    public interface Players {
        /** Everyone online whose inventory is there, with their profile, or null where there are no profiles. */
        Map<UUID, UUID> here();

        /** Whether the player is off this server and every save of theirs is answered. */
        boolean away(UUID player);

        /** Something the player is owed has just come in. */
        void arrived(UUID player);

        /** Something waits for a player who is here, but on another profile. Told on every look. */
        void waitsElsewhere(UUID player);
    }

    /** @param kept items that wait on a profile that exists */
    public record Released(int freed, int kept) {
    }

    private static final int AT_ONCE = 100;
    // a database may refuse larger ones, and one that never goes through would hold up the rest
    private static final int MOST_BYTES = 1 << 20;
    // time for a running server to object to a copy of itself, which looks at the database every ten seconds
    private static final long OBJECTION_MILLIS = 15_000L;
    private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(10);

    /** Another server has the same escrow.yml. */
    private static final class CopyException extends SQLException {
        // whether it was heard from just now
        private final boolean now;

        CopyException(boolean now, String message) {
            super(message);
            this.now = now;
        }
    }

    private interface Work<T> {
        T run(OwedTable table) throws SQLException;
    }

    private final Escrow escrow;
    private final TradeToggles toggles;
    private final DbExecutor db;
    private final Source source;
    private final Bytes bytes;
    private final Players players;
    private final Logger logger;
    private final String server;

    // database thread
    private TxRunner opened;
    private OwedTable table;

    private boolean running;
    private boolean again;
    private boolean closed;
    // after a start and after any failure, before anything else
    private boolean recover = true;
    // since when no other server has said that it is this one; -1 before the first contact
    private long aloneSince = -1;
    private boolean objected;
    private boolean importToggles = true;
    private boolean told;
    private boolean reachable;
    // items this server can't put into a row, and rows it can't read, for example from a newer Minecraft
    private final Set<String> unwritable = new HashSet<>();
    private final Set<String> unreadable = new HashSet<>();
    private Map<UUID, Set<UUID>> elsewhere = Map.of();
    private final List<Consumer<Boolean>> waiting = new ArrayList<>();
    // everything goes back into the file, see takeOut
    private Consumer<Boolean> takingOut;
    // nothing of this server's is left in the database
    private boolean emptied;
    private boolean takenOut;

    public OwedSync(Escrow escrow, TradeToggles toggles, DbExecutor db, Source source, Bytes bytes, Players players,
                    Logger logger) {
        this.escrow = escrow;
        this.toggles = toggles;
        this.db = db;
        this.source = source;
        this.bytes = bytes;
        this.players = players;
        this.logger = logger;
        this.server = escrow.server();
        escrow.usesDatabase(true);
        toggles.share();
    }

    /** Brings file and database up to date with who is here. */
    public void sync() {
        if (closed) {
            return;
        }
        if (running) {
            again = true;
            return;
        }
        running = true;
        again = false;
        emptied = false;
        List<Consumer<Boolean>> answered = List.copyOf(waiting);
        waiting.clear();
        prepare().thenCompose(ready -> applyMoves()).thenCompose(done -> sendOut()).thenCompose(done -> finishReceived())
                .thenCompose(done -> fetch()).thenCompose(more -> shareToggles().thenApply(done -> more))
                .whenComplete((more, error) -> ended(answered, Boolean.TRUE.equals(more), error));
    }

    /** Like {@link #sync}, and tells afterwards whether the database could be reached. */
    public void sync(Consumer<Boolean> then) {
        waiting.add(then);
        sync();
    }

    /** Every ten seconds: also gets a write going again that failed, for example because the disk was full. */
    public void tick() {
        if (running && !escrow.isDurable()) {
            escrow.rewrite();
        }
        sync();
    }

    private void ended(List<Consumer<Boolean>> answered, boolean more, Throwable error) {
        if (closed) {
            return;
        }
        running = false;
        reachable = error == null;
        if (error != null) {
            recover = true;
            if (!told) {
                told = true;
                logger.log(Level.SEVERE, "Can't use the database for waiting trade items. They stay where they are until"
                        + " it is back; trading goes on.", cause(error));
            }
        } else if (told) {
            told = false;
            logger.info("The database for waiting trade items can be used again.");
        }
        if (error == null) {
            List.copyOf(elsewhere.keySet()).forEach(players::waitsElsewhere);
        }
        answered.forEach(then -> then.accept(error == null));
        if (takingOut != null && (error != null || emptied && !escrow.isMoving())) {
            Consumer<Boolean> then = takingOut;
            takingOut = null;
            takenOut = error == null;
            if (takenOut && unreadable.isEmpty()) {
                escrow.usesDatabase(false);
            }
            then.accept(takenOut);
        } else if (takingOut != null && !recover) {
            again = true;
        }
        if (error == null && more || again || !waiting.isEmpty()) {
            sync();
        }
    }

    private static Throwable cause(Throwable error) {
        return error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
    }

    /** Whether the last try reached the database. */
    public boolean isReachable() {
        return reachable;
    }

    /** The other profiles on which something is waiting for the player, as of the last look. */
    public Set<UUID> waitingElsewhere(UUID player) {
        return elsewhere.getOrDefault(player, Set.of());
    }

    // ---- the steps

    private CompletableFuture<Void> prepare() {
        // a copy of a running server must not touch what the first is doing before it is found out
        aloneSince = Math.min(aloneSince, escrow.now());     // somebody set the clock back
        boolean alone = aloneSince >= 0 && escrow.now() - aloneSince >= OBJECTION_MILLIS;
        boolean recovering = recover && alone;
        boolean refused = objected && !alone;
        String last = escrow.isMoving() ? escrow.databaseId() : null;
        Set<String> sending = ids(escrow.sending());
        Set<String> received = ids(escrow.received());
        return ask("prepare waiting trade items", owed -> {
            boolean objection = !owed.alone();
            if (objection || refused) {
                throw new CopyException(objection, "another running server uses this server's escrow.yml. Stop one of them. A copied"
                        + " server must start without the escrow.yml of the first");
            }
            String id = owed.id();
            if (last != null && !last.equals(id)) {
                throw new SQLException("some items are still on their way to or from the database this server used"
                        + " before. Connect it to that one until they have arrived. If it is gone for good, see"
                        + " " + RoyalTradePlugin.PAYMENT_RECOVERY_GUIDE);
            }
            if (recovering) {
                owed.recover(sending, received);
            }
            return id;
        }).thenAccept(id -> {
            if (!takenOut) {
                escrow.databaseId(id);
            }
            objected = false;
            if (aloneSince < 0) {
                aloneSince = escrow.now();
            }
            if (recovering) {
                recover = false;
            }
        }).whenComplete((done, error) -> {
            if (error != null && cause(error) instanceof CopyException copy && copy.now) {
                objected = true;
                aloneSince = escrow.now();
            }
        });
    }

    private CompletableFuture<Void> applyMoves() {
        List<Escrow.Move> moves = escrow.moves();
        // a move passes over claimed rows, so those that a crash left must be free again
        if (moves.isEmpty() || recover) {
            return done();
        }
        return ask("move waiting trade items", owed -> {
            for (Escrow.Move move : moves) {
                owed.move(move);
            }
            return null;
        }).thenCompose(done -> {
            escrow.moved(moves);
            return written();
        }).thenCompose(done -> ask("forget moves", owed -> {
            owed.forgetMoves(moves.stream().map(Escrow.Move::id).toList());
            return null;
        }));
    }

    private CompletableFuture<Void> sendOut() {
        if (recover) {
            return done();                       // a row sent before a crash may still have to be moved
        }
        if (takingOut == null && !takenOut) {
            escrow.send(players::away, unwritable, AT_ONCE);
        }
        List<OwedTable.Row> rows = new ArrayList<>();
        Set<String> bad = new HashSet<>();
        long now = escrow.now();
        for (Escrow.Parcel parcel : escrow.sending()) {
            try {
                byte[] item = bytes.write(parcel.stack());
                if (item.length > MOST_BYTES) {
                    throw new IllegalArgumentException("it takes " + item.length + " bytes");
                }
                rows.add(new OwedTable.Row(parcel.id(), parcel.player(), parcel.profile(), item, now));
            } catch (RuntimeException e) {
                logger.log(Level.WARNING, "An item owed to " + parcel.player() + " can't be written to the database and"
                        + " stays in escrow.yml", e);
                bad.add(parcel.id());
            }
        }
        escrow.notSent(bad);
        unwritable.addAll(bad);
        if (rows.isEmpty()) {
            return done();
        }
        Set<String> ids = rows.stream().map(OwedTable.Row::id).collect(Collectors.toSet());
        return written().thenCompose(done -> ask("send waiting trade items", owed -> {
            for (OwedTable.Row row : rows) {
                owed.send(row);
            }
            return null;
        })).thenCompose(done -> {
            escrow.sent(ids);
            return written();
        }).thenCompose(done -> ask("release waiting trade items", owed -> {
            owed.settle(ids);
            return null;
        })).thenAccept(done -> again |= ids.size() >= AT_ONCE);
    }

    private CompletableFuture<Void> finishReceived() {
        Set<String> ids = ids(escrow.received());
        if (ids.isEmpty()) {
            return done();
        }
        return written().thenCompose(done -> ask("delete received trade items", owed -> {
            owed.delete(ids);
            return null;
        })).thenCompose(done -> {
            Set<UUID> owners = escrow.received().stream().filter(parcel -> ids.contains(parcel.id()))
                    .map(Escrow.Parcel::player).collect(Collectors.toSet());
            escrow.arrived(ids);
            escrow.saveStaged();
            owners.forEach(players::arrived);
            return done();
        });
    }

    // true if there is more
    private CompletableFuture<Boolean> fetch() {
        if (takenOut) {
            return CompletableFuture.completedFuture(false);
        }
        List<OwedTable.Wanted> wanted = new ArrayList<>();
        players.here().forEach((player, profile) -> wanted.add(new OwedTable.Wanted(player, profile)));
        Set<String> not = Set.copyOf(unreadable);
        boolean all = takingOut != null;
        return ask("fetch waiting trade items", owed -> all ? owed.claimAll(not, AT_ONCE) : owed.claim(wanted, not, AT_ONCE))
                .thenCompose(found -> {
                    elsewhere = found.elsewhere();
                    List<Escrow.Parcel> parcels = new ArrayList<>();
                    boolean unread = false;
                    for (OwedTable.Row row : found.claimed()) {
                        try {
                            parcels.add(new Escrow.Parcel(row.id(), row.player(), row.profile(), bytes.read(row.item())));
                        } catch (RuntimeException e) {
                            logger.log(Level.WARNING, "An item owed to " + row.player() + " can't be read here, perhaps"
                                    + " because it is from a newer Minecraft. It stays in the database.", e);
                            unreadable.add(row.id());
                            unread = true;
                        }
                    }
                    recover |= unread;          // puts them back
                    again |= unread;
                    if (!escrow.receive(parcels)) {
                        recover = true;
                        again = true;
                    }
                    emptied = all && !found.more() && !recover;
                    return finishReceived().thenApply(done -> found.more());
                });
    }

    private CompletableFuture<Void> shareToggles() {
        boolean first = importToggles;
        List<UUID> blocking = first ? toggles.blocking() : List.of();
        Map<UUID, Boolean> changed = toggles.changed();
        Collection<UUID> here = players.here().keySet();
        if (!first && changed.isEmpty() && here.isEmpty()) {
            return done();
        }
        return ask("share /trade toggle", owed -> {
            owed.importToggles(blocking);
            for (Map.Entry<UUID, Boolean> change : changed.entrySet()) {
                owed.saveToggle(change.getKey(), change.getValue(), System.currentTimeMillis());
            }
            return owed.toggles(here);
        }).thenAccept(shared -> {
            importToggles = false;
            toggles.shared(changed, shared);
        });
    }

    // ---- staff

    /** How many items wait in the database, by player. Completes on the main thread, exceptionally without a database. */
    public CompletableFuture<Map<UUID, Integer>> outstanding() {
        return ask("count waiting trade items", OwedTable::waiting);
    }

    /** See {@link Escrow#freeFromProfile}. Completes on the main thread. */
    public CompletableFuture<Released> release(UUID player, Set<UUID> exist) {
        return ask("release waiting trade items", owed -> owed.release(player, exist)).thenApply(released -> {
            sync();
            return released;
        });
    }

    /**
     * Takes everything this server put into the database back into its own file, and sends nothing more until
     * the next start: for a server that goes back to files. {@code then} hears whether that worked.
     */
    public void takeOut(Consumer<Boolean> then) {
        if (takingOut != null) {
            then.accept(false);
            return;
        }
        escrow.usesDatabase(true);
        takenOut = false;
        takingOut = then;
        sync();
    }

    // ----

    private static Set<String> ids(List<Escrow.Parcel> parcels) {
        return parcels.stream().map(Escrow.Parcel::id).collect(Collectors.toSet());
    }

    private static CompletableFuture<Void> done() {
        return CompletableFuture.completedFuture(null);
    }

    // completes once everything changed so far is on disk
    private CompletableFuture<Void> written() {
        CompletableFuture<Void> landed = new CompletableFuture<>();
        escrow.whenDurable(escrow.saveStaged(), () -> landed.complete(null));
        return landed;
    }

    /** One answer from the database thread. An error is not logged there: the next try is only seconds away. */
    private record Answer<T>(T value, Exception error) {
    }

    private <T> CompletableFuture<T> ask(String label, Work<T> work) {
        CompletableFuture<T> result = new CompletableFuture<>();
        db.submit(label, () -> {
            try {
                if (table == null) {
                    if (opened == null) {
                        opened = source.open();
                    }
                    OwedTable created = new OwedTable(opened, server, logger);
                    created.create();
                    table = created;
                }
                return new Answer<>(work.run(table), null);
            } catch (SQLException | RuntimeException e) {
                return new Answer<T>(null, e);
            }
        }).whenComplete((answer, stopped) -> db.mainThread().execute(() -> {
            if (closed) {
                return;                          // the next start goes on from what is on disk
            }
            Throwable error = stopped != null ? stopped : answer.error();
            if (error != null) {
                result.completeExceptionally(error);
            } else {
                result.complete(answer.value());
            }
        }));
        return result;
    }

    /** Call from onDisable, before the escrow file is closed. What is half done goes on at the next start. */
    public void close() {
        closed = true;
        db.shutdown(CLOSE_TIMEOUT);
        source.close();
    }
}
