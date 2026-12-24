package com.mystipixel.royaltrade.trade;

import com.mystipixel.royaltrade.api.TradeCompleteEvent;
import com.mystipixel.royaltrade.api.TradeSettleEvent;
import com.mystipixel.royaltrade.data.Escrow;
import com.mystipixel.royaltrade.data.PaymentJournal;
import java.util.HashSet;
import java.util.Set;
import java.util.logging.Logger;
import com.mystipixel.royaltrade.data.TradeHistory;
import com.mystipixel.royaltrade.data.TradeLog;
import com.mystipixel.royaltrade.hooks.EconGuardHook;
import com.mystipixel.royaltrade.hooks.EconomyHook;
import com.mystipixel.royaltrade.hooks.SkyblockProfiles;
import com.mystipixel.royalcommon.hooks.SkyblockSave;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.DoubleSupplier;

/**
 * Owns every live trade. {@link #commit} is the only place items and money move, in one synchronous
 * main-thread block; a settlement that fails partway is held for recovery, never retried.
 */
public final class TradeManager {

    /** Why a commit refused. */
    public enum Failure {
        NONE,
        OFFLINE,
        NOT_SETTLING,
        INSUFFICIENT_FUNDS,
        NO_INVENTORY_SPACE,
        ECONOMY_ERROR,
        RECOVERY_REQUIRED,
        /** EconGuard's veto refused one of the players. */
        RESTRICTED,
        /** Another plugin cancelled the {@link TradeSettleEvent}, and told the players why. */
        STOPPED,
        /** An offered item may no longer be traded, e.g. escrowed before an update or a config reload. */
        REFUSED_ITEM
    }

    /** Runs a task on the main thread after a number of ticks. */
    public interface Scheduler {
        void later(Runnable task, long ticks);
    }

    // the first offer change is written at once; later ones inside this window share one more write
    private static final long WRITE_WINDOW_TICKS = 10L;
    private static final long SAVE_RETRY_TICKS = 100L;

    private final PaymentJournal payments;
    private final Logger logger;
    private final Set<UUID> recoveryPlayers = new HashSet<>();
    private final EconomyHook economy;
    private final Escrow escrow;
    private final TradeLog log;
    private final EconGuardHook econGuard;
    private final SkyblockSave skyblockSave;
    private final Scheduler scheduler;
    // whether a stack may not be traded; re-asked at settlement so a reload or update applies to offers
    private java.util.function.Predicate<ItemStack> refused = stack -> false;
    private DoubleSupplier taxPercent = () -> 0.0;
    private TradeHistory history;

    // placeholders may be asked for on any thread
    private final Map<UUID, TradeSession> byPlayer = new ConcurrentHashMap<>();
    private final Map<UUID, TradeSession> byId = new HashMap<>();
    private final Map<TradeSession, UUID> ids = new HashMap<>();
    // player -> the escrow write that must be on disk before their data is saved
    private final Map<UUID, Long> savesDue = new HashMap<>();
    // players whose offer changed since the last escrow write; their save waits for the next one
    private final Set<UUID> staged = new HashSet<>();
    // players whose saves are being followed; the newest visit of each
    private final Map<UUID, Visit> visits = new HashMap<>();
    // set at shutdown; a save answered after that may arrive on another thread and is ignored
    private volatile boolean closed;
    private boolean writeWindowOpen;
    private boolean stagedInWindow;
    // target -> (requester -> sent at); several per target so a second request can't wipe the first
    private final Map<UUID, Map<UUID, Long>> requests = new HashMap<>();

    public TradeManager(EconomyHook economy, Escrow escrow, TradeLog log, EconGuardHook econGuard,
                        SkyblockSave skyblockSave, PaymentJournal payments, Scheduler scheduler, Logger logger) {
        this.scheduler = scheduler;
        this.payments = payments;
        this.logger = logger;
        holdPlayers();
        this.economy = economy;
        this.escrow = escrow;
        this.log = log;
        this.econGuard = econGuard;
        this.skyblockSave = skyblockSave;
    }

    /** What {@link #commit} re-checks every offered stack against before anything moves. */
    public void refuseItems(java.util.function.Predicate<ItemStack> refused) {
        this.refused = refused == null ? stack -> false : refused;
    }

    /** Where completed trades are kept with their items; null for nowhere. */
    public void history(TradeHistory history) {
        this.history = history;
    }

    /** The coin tax for trades opened from now on. */
    public void taxPercent(DoubleSupplier taxPercent) {
        this.taxPercent = taxPercent;
    }

    /** What the other player gets out of {@code coins} once the trade's tax is taken. */
    public double afterTax(TradeSession session, double coins) {
        return session.afterTax(coins, economy::round);
    }

    public TradeSession sessionOf(Player player) {
        return byPlayer.get(player.getUniqueId());
    }

    public boolean inTrade(Player player) {
        return recoveryPlayers.contains(player.getUniqueId()) || byPlayer.containsKey(player.getUniqueId());
    }

    public boolean needsRecovery(Player player) { return recoveryPlayers.contains(player.getUniqueId()); }

    public TradeSession open(Player first, Player second) {
        if (inTrade(first) || inTrade(second)) throw new IllegalStateException("Player already trading or held for recovery");
        TradeSession session = new TradeSession(first, second, System.currentTimeMillis());
        session.setTaxPercent(taxPercent.getAsDouble());
        UUID id = UUID.randomUUID();
        byId.put(id, session);
        byPlayer.put(first.getUniqueId(), session);
        byPlayer.put(second.getUniqueId(), session);
        ids.put(session, id);
        return session;
    }

    public UUID idOf(TradeSession session) {
        return ids.get(session);
    }

    /**
     * Escrow the current offers. The first change is written at once and later changes within half a
     * second share one more write. Both players' data is saved once the write holding their change is on
     * disk, so a crash can't restore an escrowed item from a stale player save. Escrow first: a crash
     * between the writes duplicates rather than loses. Items leaving escrow need the reverse order, see
     * {@link #returnedTo}.
     */
    public void persist(TradeSession session) {
        UUID id = ids.get(session);
        if (id == null) {
            return;
        }
        escrow.stage(id, offers(session));
        staged.add(session.a().playerId());
        staged.add(session.b().playerId());
        scheduleWrite();
    }

    /**
     * Note an item taken back out of an offer, before {@link #persist}. Escrow keeps a copy until the
     * player's data has been saved with the item back in it.
     */
    public void returnedTo(Player player, ItemStack stack) {
        escrow.handOver(player.getUniqueId(), List.of(stack));
    }

    /** Note an item put into an offer, before {@link #persist}: the offer's own record covers it now. */
    public void offered(Player player, ItemStack stack) {
        escrow.takenBack(player.getUniqueId(), stack);
    }

    // not deferred: if an autosave or another plugin saves the player while the item they just offered
    // is only staged in memory, a crash loses it
    private void scheduleWrite() {
        if (writeWindowOpen) {
            stagedInWindow = true;
            return;
        }
        writeWindowOpen = true;
        writeStaged();
        scheduler.later(this::closeWriteWindow, WRITE_WINDOW_TICKS);
    }

    private void closeWriteWindow() {
        writeWindowOpen = false;
        if (stagedInWindow) {
            stagedInWindow = false;
            scheduleWrite();
        }
    }

    private void writeStaged() {
        long seq = escrow.saveStaged();
        for (UUID player : staged) {
            savesDue.merge(player, seq, Math::max);
        }
        staged.clear();
        escrow.whenDurable(seq, this::saveDue);
    }

    // settlement: nothing may leave a player until escrow on disk holds exactly the offers and their saved
    // data agrees with it. The write cycle has normally done all of that, so this usually writes nothing
    private void persistNow(UUID id, TradeSession session) {
        UUID a = session.a().playerId();
        UUID b = session.b().playerId();
        if (escrow.isDurable() && !staged.contains(a) && !staged.contains(b)) {
            saveIfDue(a);
            saveIfDue(b);
            return;
        }
        holdEscrow(id, session);
        escrow.flush();
        staged.remove(a);
        staged.remove(b);
        savesDue.remove(a);
        savesDue.remove(b);
        saveInventories(session);
    }

    // only called once escrow is fully on disk, so any save still owed is safe now
    private void saveIfDue(UUID player) {
        if (savesDue.remove(player) != null) {
            savePlayer(Bukkit.getPlayer(player));
        }
    }

    private long holdEscrow(UUID id, TradeSession session) {
        return escrow.hold(id, offers(session));
    }

    private Map<UUID, List<ItemStack>> offers(TradeSession session) {
        return Map.of(session.a().playerId(), session.a().offered(), session.b().playerId(), session.b().offered());
    }

    // a player whose escrow changed again since waits for that newer write
    private void saveDue() {
        long durable = escrow.durableSeq();
        List<UUID> due = new ArrayList<>();
        savesDue.entrySet().removeIf(entry -> {
            if (entry.getValue() > durable || staged.contains(entry.getKey())) {
                return false;
            }
            due.add(entry.getKey());
            return true;
        });
        due.forEach(player -> savePlayer(Bukkit.getPlayer(player)));
    }

    /**
     * Save a player so that what escrow handed them, or took from them, survives a crash. Under RoyalSkyblock
     * the inventory comes from the profile row on join, so that row is what counts; it is written in the
     * background, and escrow keeps its record of the items until the write is confirmed.
     */
    private void savePlayer(Player player) {
        if (player == null || !player.isOnline()) {
            return;
        }
        UUID id = player.getUniqueId();
        long mark = escrow.mark();
        Visit visit = visitOf(player);
        visit.saving++;
        // a disabled RoyalSkyblock answers false: the row it restores later is older than this change
        if (skyblockSave.canConfirm() || SkyblockProfiles.isDown()) {
            skyblockSave.saveNowAsync(id).thenAccept(saved -> onMainThread(() -> saveAnswered(visit, mark, saved)));
            return;
        }
        // a RoyalSkyblock that can't confirm a write: ask for the save and trust it
        try {
            player.saveData();
        } catch (RuntimeException e) {
            logger.log(java.util.logging.Level.WARNING, "Could not save " + player.getName()
                    + "'s data after a trade change; a crash before the next autosave may disagree"
                    + " with escrow.", e);
        }
        skyblockSave.saveNow(id);
        saveAnswered(visit, mark, true);
    }

    // one stay of a player on the server. A relog starts a new one, so an answer to a save from before never
    // decides about items handed over since
    private static final class Visit {
        final Player player;
        // items handed over up to this mark belong to an earlier visit
        final long since;
        long until;
        int saving;
        boolean left;
        // the last answer was a failed save
        boolean failed;
        boolean retrying;

        Visit(Player player, long since) {
            this.player = player;
            this.since = since;
        }
    }

    private Visit visitOf(Player player) {
        Visit last = visits.get(player.getUniqueId());
        if (last != null && last.player == player) {
            return last;
        }
        Visit visit = new Visit(player, last == null ? 0L : last.until);
        visits.put(player.getUniqueId(), visit);
        return visit;
    }

    private void onMainThread(Runnable task) {
        if (closed) {
            return;
        }
        if (Bukkit.isPrimaryThread()) {
            task.run();
        } else {
            scheduler.later(task, 1L);
        }
    }

    private void saveAnswered(Visit visit, long mark, boolean saved) {
        visit.saving--;
        if (closed) {
            return;
        }
        UUID id = visit.player.getUniqueId();
        if (saved) {
            visit.failed = false;
            if (escrow.settle(id, visit.since, mark)) {
                scheduleWrite();
            }
        } else {
            visit.failed = escrow.isUnsettled(id);      // with nothing at stake there is nothing to wait for
            if (visit.saving == 0 && !visit.left && visit.failed && !visit.retrying) {
                visit.retrying = true;
                scheduler.later(() -> retrySave(visit), SAVE_RETRY_TICKS);
            }
        }
        if (visit.left && visit.saving == 0) {
            // every save of that visit is answered; what none of them stored is missing when they come back
            escrow.oweUnsettled(id, visit.since, visit.until);
            visits.remove(id, visit);
        }
    }

    private void retrySave(Visit visit) {
        visit.retrying = false;
        if (!visit.left) {
            saveUnsettled(visit.player);
        }
    }

    /** Whether items a trade gave this player are not yet known to be saved with their inventory. */
    public boolean isSaving(Player player) {
        return escrow.isUnsettled(player.getUniqueId());
    }

    /**
     * Whether a player's owed items must wait: their saves are failing, or RoyalSkyblock is off, so what they
     * get now might be gone the next time they join.
     */
    public boolean deliveryWaits(Player player) {
        Visit visit = visits.get(player.getUniqueId());
        return SkyblockProfiles.isDown() || visit != null && visit.player == player && visit.failed;
    }

    /** Ask for a save if the player has items that are not known to be saved. */
    public void saveUnsettled(Player player) {
        if (isSaving(player)) {
            savePlayer(player);
        }
    }

    /** The player is quitting. The last save decides whether they still have what was handed to them. */
    public void leaving(Player player) {
        UUID id = player.getUniqueId();
        if (escrow.isUnsettled(id)) {
            // dropped, stored or spent items exist elsewhere now and must not be owed again
            List<ItemStack> carried = new ArrayList<>(Arrays.asList(player.getInventory().getContents()));
            carried.add(player.getItemOnCursor());
            escrow.keepOnly(id, carried);
            scheduleWrite();
        }
        Visit visit = visitOf(player);
        visit.left = true;
        visit.until = escrow.mark();
        if (escrow.isUnsettled(id)) {
            savePlayer(player);
        } else if (visit.saving == 0) {
            visits.remove(id, visit);
        }
    }

    /** Hand a player what they are owed, as far as it fits. Returns how many items moved. */
    public int deliver(Player player) {
        int moved = escrow.deliver(player);
        if (moved > 0) {
            savePlayer(player);
        }
        return moved;
    }

    /**
     * After every trade is cancelled at shutdown. The server and RoyalSkyblock save everyone while stopping, but
     * nothing can wait for their answer, so handed-over items count as saved unless saving was already failing.
     */
    public void close() {
        closed = true;
        for (UUID player : escrow.unsettled()) {
            Visit visit = visits.get(player);
            if (visit != null && visit.failed) {
                escrow.oweUnsettled(player, 0L, escrow.mark());
            } else {
                escrow.settle(player, 0L, escrow.mark());
            }
        }
    }

    private void saveInventories(TradeSession session) {
        savePlayer(Bukkit.getPlayer(session.a().playerId()));
        savePlayer(Bukkit.getPlayer(session.b().playerId()));
    }

    private void forget(TradeSession session) {
        UUID id = ids.get(session);
        if (id != null) {
            escrow.release(id);
        }
        unregister(session);
    }

    private void unregister(TradeSession session) {
        UUID id = ids.remove(session);
        if (id != null) {
            byId.remove(id);
        }
        for (UUID player : List.of(session.a().playerId(), session.b().playerId())) {
            byPlayer.remove(player);
            // both are saved right after this, with everything back or delivered
            savesDue.remove(player);
            staged.remove(player);
        }
    }

    public void request(Player from, Player to, long expiryMillis) {
        pruneExpired(to.getUniqueId(), expiryMillis);
        requests.computeIfAbsent(to.getUniqueId(), k -> new HashMap<>())
                .put(from.getUniqueId(), System.currentTimeMillis());
    }

    public boolean hasRequest(Player target, Player requester, long expiryMillis) {
        pruneExpired(target.getUniqueId(), expiryMillis);
        Map<UUID, Long> waiting = requests.get(target.getUniqueId());
        return waiting != null && waiting.containsKey(requester.getUniqueId());
    }

    public void clearRequest(Player target, Player requester) {
        Map<UUID, Long> waiting = requests.get(target.getUniqueId());
        if (waiting != null) {
            waiting.remove(requester.getUniqueId());
            if (waiting.isEmpty()) {
                requests.remove(target.getUniqueId());
            }
        }
    }

    /** Drop every request a departing player sent or was sent. */
    public void forgetRequests(UUID player) {
        requests.remove(player);
        requests.values().removeIf(waiting -> {
            waiting.remove(player);
            return waiting.isEmpty();
        });
    }

    private void pruneExpired(UUID target, long expiryMillis) {
        Map<UUID, Long> waiting = requests.get(target);
        if (waiting == null) {
            return;
        }
        long now = System.currentTimeMillis();
        waiting.values().removeIf(at -> now - at > expiryMillis);
        if (waiting.isEmpty()) {
            requests.remove(target);
        }
    }

    /**
     * End a trade without moving anything. Escrow goes back to whoever offered it, or is queued for
     * their next join if they are offline or full.
     */
    public void cancel(TradeSession session) {
        if (session.finished() || session.state() == TradeSession.State.RECOVERY) {
            return;
        }
        session.markCancelled();
        returnEscrow(session, session.a());
        returnEscrow(session, session.b());
        forget(session);            // one write: out of the trade's record, on record as handed back
        saveInventories(session);
    }

    private void returnEscrow(TradeSession session, TradeSession.Side side) {
        List<ItemStack> items = session.drainItems(side);
        if (items.isEmpty()) {
            return;
        }
        Player player = Bukkit.getPlayer(side.playerId());
        // a player who dies with the window open gets the close during death handling, after the drops
        // were chosen and before the inventory is wiped, so anything added now would vanish. Owe it and
        // hand it over on respawn instead
        if (player == null || !player.isOnline() || player.isDead()) {
            escrow.queue(side.playerId(), items);
            return;
        }
        escrow.queue(side.playerId(), escrow.handTo(player, items));
    }

    /**
     * Move the goods in one block, no yielding. Debits and credits must all succeed before items are
     * delivered. A refused leg is reversed; a refused reversal or an unknown outcome holds escrow for
     * operators.
     */
    public Failure commit(TradeSession session) {
        if (session.state() != TradeSession.State.SETTLING || !ids.containsKey(session)) {
            return Failure.NOT_SETTLING;
        }

        Player pa = Bukkit.getPlayer(session.a().playerId());
        Player pb = Bukkit.getPlayer(session.b().playerId());
        // a dead player's inventory is about to be wiped, so nothing may be delivered into it
        if (pa == null || pb == null || !pa.isOnline() || !pb.isOnline() || pa.isDead() || pb.isDead()) {
            return Failure.OFFLINE;
        }

        double coinsA = session.a().coins();
        double coinsB = session.b().coins();
        double paidToA = afterTax(session, coinsB);
        double paidToB = afterTax(session, coinsA);

        // all checks before any mutation. Offers were checked when added, but an item escrowed before
        // an update or a config reload may be blocked now
        if (anyRefused(session.a().offered()) || anyRefused(session.b().offered())) {
            return Failure.REFUSED_ITEM;
        }
        TradeSettleEvent settle = new TradeSettleEvent(pa, pb);
        Bukkit.getPluginManager().callEvent(settle);
        if (session.state() != TradeSession.State.SETTLING) {
            return Failure.NOT_SETTLING;             // a listener ended the trade
        }
        if (settle.isCancelled() || SkyblockProfiles.isDown()) {
            return Failure.STOPPED;
        }
        if (!pa.isOnline() || !pb.isOnline() || pa.isDead() || pb.isDead()) {
            return Failure.OFFLINE;                  // a listener can do that too
        }
        // EconGuard again since a player can be flagged mid-trade
        if (!econGuard.allow(pa) || !econGuard.allow(pb)) {
            return Failure.RESTRICTED;
        }
        if (!economy.has(pa, coinsA) || !economy.has(pb, coinsB)) {
            return Failure.INSUFFICIENT_FUNDS;
        }
        // simulated against live contents: space freed by a player's own escrowed offer counts
        if (!hasSpaceFor(pa, session.b().offered()) || !hasSpaceFor(pb, session.a().offered())) {
            return Failure.NO_INVENTORY_SPACE;
        }

        UUID id = ids.get(session);
        UUID attempt = UUID.randomUUID();
        try {
            persistNow(id, session);
        } catch (RuntimeException e) {
            logger.log(java.util.logging.Level.SEVERE, "Cannot persist trade intent; no payment attempted", e);
            return Failure.ECONOMY_ERROR;
        }
        // one intent write guards every leg and the delivery; the results go out with the close
        List<PaymentJournal.Leg> legs = List.of(
                new PaymentJournal.Leg("debit-a", pa.getUniqueId(), coinsA, false),
                new PaymentJournal.Leg("debit-b", pb.getUniqueId(), coinsB, false),
                new PaymentJournal.Leg("credit-a", pa.getUniqueId(), paidToA, true),
                new PaymentJournal.Leg("credit-b", pb.getUniqueId(), paidToB, true));
        try {
            payments.begin(attempt, pa.getUniqueId(), pb.getUniqueId(), "trade:" + id, legs, true);
        } catch (RuntimeException e) {
            // a timed-out write may still land; nothing was paid, so it must not hold the players later
            payments.discard(attempt);
            logger.log(java.util.logging.Level.SEVERE, "Cannot persist trade intent; no payment attempted", e);
            return Failure.ECONOMY_ERROR;
        }
        // Also blocks reentrant cancel/commit from a provider callback.
        session.markRecovery();
        List<ItemStack> toA;
        List<ItemStack> toB;
        try {
            if (!payments.attempt(attempt, "debit-a", pa.getUniqueId(), coinsA, false,
                    () -> economy.withdraw(pa, coinsA))) {
                payments.complete(attempt);
                session.resumeAfterRejectedPayment();
                return Failure.ECONOMY_ERROR;
            }
            if (!payments.attempt(attempt, "debit-b", pb.getUniqueId(), coinsB, false,
                    () -> economy.withdraw(pb, coinsB))) {
                if (!payments.attempt(attempt, "refund-a", pa.getUniqueId(), coinsA, true,
                        () -> economy.deposit(pa, coinsA))) return holdRecovery(session, attempt, null);
                payments.complete(attempt);
                session.resumeAfterRejectedPayment();
                return Failure.ECONOMY_ERROR;
            }
            // a refused deposit (an account at the economy's balance cap, say) is unwound like a refused
            // second debit: every leg that went through is reversed, and only a reversal that is itself
            // refused, or a provider that throws, holds the trade
            if (!payments.attempt(attempt, "credit-a", pa.getUniqueId(), paidToA, true,
                    () -> economy.deposit(pa, paidToA))) {
                return unwind(session, attempt, pa, pb, coinsA, coinsB, 0.0);
            }
            if (!payments.attempt(attempt, "credit-b", pb.getUniqueId(), paidToB, true,
                    () -> economy.deposit(pb, paidToB))) {
                return unwind(session, attempt, pa, pb, coinsA, coinsB, paidToA);
            }

            payments.delivering(attempt);
            toA = session.drainItems(session.b());
            toB = session.drainItems(session.a());
            // addItem lowers the amount of a stack it merges into one the player already holds, so the
            // log and the EconGuard report get their own copies
            List<ItemStack> gaveToA = copies(toA);
            List<ItemStack> gaveToB = copies(toB);
            // one write moves the items from the trade's record to their new owners', where they stay until
            // each inventory is saved. It must be on disk before the receipt closes. Each offer leaves the
            // record as it is given, so a hold in between only has what is still to be given
            give(pa, toA);
            escrow.handOver(pa.getUniqueId(), gaveToA);
            escrow.stage(id, Map.of(pb.getUniqueId(), List.of()));
            give(pb, toB);
            escrow.handOver(pb.getUniqueId(), gaveToB);
            toA = gaveToA;
            toB = gaveToB;
            escrow.release(id);
            escrow.flush();
            unregister(session);
            payments.complete(attempt);
            session.markCompleted();
        } catch (RuntimeException | LinkageError e) {
            Failure held = holdRecovery(session, attempt, e);
            scheduleWrite();
            saveUnsettled(pa);
            saveUnsettled(pb);
            return held;
        }
        savePlayer(pa);
        savePlayer(pb);

        // Reporting is after the fact and must never affect the trade.
        try {
            log.record(id, pa, pb, toB, toA, coinsA, coinsB);
            if (history != null) {
                history.record(id, pa, pb, toB, toA, coinsA, coinsB);
            }
            econGuard.trade(pa, pb, paidToB, paidToA, coinsA - paidToB, coinsB - paidToA, toB, toA);
        } catch (RuntimeException | LinkageError e) {
            logger.log(java.util.logging.Level.SEVERE, "Trade " + id + " went through but could not be reported", e);
        }
        Bukkit.getPluginManager().callEvent(new TradeCompleteEvent(id, pa, pb, toB, toA, coinsA, paidToA));
        return Failure.NONE;
    }

    /** Whether any trade is held, without the disk read of {@link #holds}. */
    public boolean hasHolds() {
        return !recoveryPlayers.isEmpty();
    }

    /** The trades held for staff, by receipt. */
    public Map<UUID, Properties> holds() {
        return payments.pending();
    }

    /** The trade a held receipt belongs to. */
    public static UUID sessionOf(Properties receipt) {
        return UUID.fromString(receipt.getProperty("reason").substring("trade:".length()));
    }

    /**
     * Staff worked out what happened to a held trade. Its items become owed as they say, the receipt is
     * closed with their note, and both players may trade again. No money moves. Items go first: if the receipt
     * can't be closed the hold stays, and trying again moves no item twice.
     */
    public void resolve(UUID receiptId, Escrow.Held how, String by, String note) {
        Properties receipt = Objects.requireNonNull(payments.pending().get(receiptId), "No such hold");
        UUID id = sessionOf(receipt);
        UUID a = UUID.fromString(receipt.getProperty("owner"));
        UUID b = UUID.fromString(receipt.getProperty("other"));
        escrow.settleHeld(id, a, b, how);
        payments.resolve(receiptId, Map.of("by", by, "items", how.name(), "note", note,
                "at", Instant.now().toString()));
        TradeSession session = byId.get(id);
        if (session != null) {
            session.markCancelled();
            unregister(session);
        }
        recoveryPlayers.clear();
        holdPlayers();
        logger.info("Held trade " + id + " resolved by " + by + " (" + how + "): " + note);
        log.resolved(id, by, how.name(), note);
    }

    private void holdPlayers() {
        for (Properties record : payments.pending().values()) {
            recoveryPlayers.add(UUID.fromString(record.getProperty("owner")));
            recoveryPlayers.add(UUID.fromString(record.getProperty("other")));
        }
    }

    // both debits went through and a credit was refused; creditedA is what A was already paid.
    // Each reversal is its own journaled leg, so a crash mid-way is held like any unknown outcome
    private Failure unwind(TradeSession session, UUID attempt, Player pa, Player pb,
                           double coinsA, double coinsB, double creditedA) {
        if (creditedA > 0 && !payments.attempt(attempt, "reverse-a", pa.getUniqueId(), creditedA, false,
                () -> economy.withdraw(pa, creditedA))) {
            return holdRecovery(session, attempt, null);
        }
        if (!payments.attempt(attempt, "refund-a", pa.getUniqueId(), coinsA, true,
                () -> economy.deposit(pa, coinsA))) {
            return holdRecovery(session, attempt, null);
        }
        if (!payments.attempt(attempt, "refund-b", pb.getUniqueId(), coinsB, true,
                () -> economy.deposit(pb, coinsB))) {
            return holdRecovery(session, attempt, null);
        }
        payments.complete(attempt);
        session.resumeAfterRejectedPayment();
        return Failure.ECONOMY_ERROR;
    }

    private boolean anyRefused(List<ItemStack> offered) {
        for (ItemStack stack : offered) {
            if (stack != null && refused.test(stack)) {
                return true;
            }
        }
        return false;
    }

    private Failure holdRecovery(TradeSession session, UUID attempt, Throwable cause) {
        payments.writeLater(attempt);
        session.markRecovery();
        recoveryPlayers.add(session.a().playerId());
        recoveryPlayers.add(session.b().playerId());
        logger.log(java.util.logging.Level.SEVERE, "Trade held for payment reconciliation. Receipt "
                + attempt + "; session " + ids.get(session) + ". Do not automatically retry or return escrow.", cause);
        return Failure.RECOVERY_REQUIRED;
    }

    // simulated on a copy because addItem is the only thing that knows how stacking resolves
    private boolean hasSpaceFor(Player player, List<ItemStack> incoming) {
        if (incoming.isEmpty()) {
            return true;
        }
        Inventory probe = Bukkit.createInventory(null, 36);
        ItemStack[] storage = player.getInventory().getStorageContents();
        ItemStack[] copy = new ItemStack[storage.length];
        for (int i = 0; i < storage.length; i++) {
            copy[i] = storage[i] == null ? null : storage[i].clone();
        }
        probe.setContents(copy);
        List<ItemStack> clones = new ArrayList<>(incoming.size());
        for (ItemStack stack : incoming) {
            clones.add(stack.clone());
        }
        return probe.addItem(clones.toArray(new ItemStack[0])).isEmpty();
    }

    private static List<ItemStack> copies(List<ItemStack> items) {
        List<ItemStack> out = new ArrayList<>(items.size());
        for (ItemStack stack : items) {
            out.add(stack.clone());
        }
        return List.copyOf(out);
    }

    // space was checked, so leftovers shouldn't happen; dropped rather than lost if they do
    private void give(Player player, List<ItemStack> items) {
        if (items.isEmpty()) {
            return;
        }
        Map<Integer, ItemStack> leftover =
                player.getInventory().addItem(items.toArray(new ItemStack[0]));
        for (ItemStack stack : leftover.values()) {
            player.getWorld().dropItemNaturally(player.getLocation(), stack);
        }
    }

    /** Every live session, for shutdown. */
    public List<TradeSession> active() {
        return List.copyOf(byId.values());
    }
}
