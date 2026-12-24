package com.mystipixel.royaltrade.data;

import com.mystipixel.royaltrade.util.BackgroundWriter;
import com.mystipixel.royaltrade.util.DataFiles;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.io.File;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Keeps escrowed items alive across a crash. Changes are written by a background writer, newest state
 * wins; {@link #flush} waits until the current state is on disk. Anything left at boot is moved to
 * {@code pending} and handed back on each owner's next join. That includes items already handed over whose
 * new owner's inventory was not known to be saved, so a crash repeats a delivery rather than losing it.
 */
public final class Escrow {

    private static final String ESCROW = "escrow";
    private static final String PENDING = "pending";
    // items handed to a player whose saved inventory may not have them yet
    private static final String HANDED_OVER = "handed-over";

    // settlement blocks the main thread on this; a disk slower than this holds the trade instead
    private static final long FLUSH_TIMEOUT_MILLIS = 10_000L;

    private final File file;
    private final Logger logger;
    private final Executor mainThread;
    private final BackgroundWriter<String> writer;
    private YamlConfiguration data;
    // false until load succeeds, so a failed load never writes an empty store over the real one
    private boolean loaded;
    // staged changes that no write has picked up yet
    private boolean staged;

    /** What staff decided about the items of a held trade. */
    public enum Held {
        /** Each player gets their own offer back. */
        RETURN,
        /** Each player gets what the other offered. */
        DELIVER,
        /** The items are already where they belong. */
        DISCARD
    }

    private record HandedOver(ItemStack stack, long mark) {
    }

    private final Map<UUID, List<HandedOver>> handedOver = new HashMap<>();
    private long lastMark;

    public Escrow(File dataFolder, Logger logger, Executor mainThread) {
        this.file = new File(dataFolder, "escrow.yml");
        this.logger = logger;
        this.mainThread = mainThread;
        this.writer = new BackgroundWriter<>("escrow.yml", "RoyalTrade-escrow-writer",
                snapshot -> DataFiles.write(file.toPath(), snapshot), (queued, newer) -> newer, logger);
    }

    /**
     * Load the store and sweep anything left behind by an unclean shutdown into {@code pending}.
     * Returns how many players are owed items.
     */
    public int load(Set<UUID> heldSessions) {
        if (!file.getParentFile().exists() && !file.getParentFile().mkdirs()) {
            logger.warning("Could not create the data folder; escrow will not survive a restart.");
        }
        data = new YamlConfiguration();
        try { if (file.exists()) data.load(file); }
        catch (Exception e) { throw new IllegalStateException("Cannot read escrow safely", e); }

        int recovered = 0;
        boolean changed = false;
        if (data.isConfigurationSection(HANDED_OVER)) {
            for (String owner : List.copyOf(data.getConfigurationSection(HANDED_OVER).getKeys(false))) {
                recovered += owe(UUID.fromString(owner), stacks(HANDED_OVER + "." + owner)) ? 1 : 0;
            }
            data.set(HANDED_OVER, null);
            changed = true;
        }
        if (data.isConfigurationSection(ESCROW)) {
            for (String sessionId : List.copyOf(data.getConfigurationSection(ESCROW).getKeys(false))) {
                if (heldSessions.contains(UUID.fromString(sessionId))) continue;
                String base = ESCROW + "." + sessionId;
                for (String owner : data.getConfigurationSection(base).getKeys(false)) {
                    recovered += owe(UUID.fromString(owner), stacks(base + "." + owner)) ? 1 : 0;
                }
                data.set(base, null);
            }
            changed = true;
        }
        if (changed) {
            save();
            flush();
        }
        loaded = true;
        return recovered;
    }

    /**
     * Record (or replace) what each player has escrowed in one session, in one write. Returns the write's
     * number for {@link #whenDurable}.
     */
    public long hold(UUID sessionId, Map<UUID, List<ItemStack>> offers) {
        stage(sessionId, offers);
        return save();
    }

    /**
     * Note items that just went into a player's inventory. They stay on record until {@link #settle} says the
     * inventory was saved with them. Staged: written with the next change.
     */
    public void handOver(UUID player, List<ItemStack> items) {
        if (items.isEmpty()) {
            return;
        }
        List<HandedOver> mine = handedOver.computeIfAbsent(player, k -> new ArrayList<>());
        long mark = ++lastMark;
        for (ItemStack stack : items) {
            mine.add(new HandedOver(stack.clone(), mark));
        }
        stageHandedOver(player);
    }

    /**
     * A player put an item back into an offer, where the trade's own record covers it again. Without this,
     * moving one item in and out would leave a record of it for every time.
     */
    public void takenBack(UUID player, ItemStack stack) {
        List<HandedOver> mine = handedOver.get(player);
        if (mine == null) {
            return;
        }
        int left = stack.getAmount();
        for (ListIterator<HandedOver> it = mine.listIterator(); left > 0 && it.hasNext(); ) {
            HandedOver entry = it.next();
            if (!entry.stack().isSimilar(stack)) {
                continue;
            }
            int remaining = entry.stack().getAmount() - left;
            left -= entry.stack().getAmount();
            if (remaining > 0) {
                ItemStack rest = entry.stack().clone();
                rest.setAmount(remaining);
                it.set(new HandedOver(rest, entry.mark()));
            } else {
                it.remove();
            }
        }
        stageHandedOver(player);
    }

    /** Everything handed over so far has a mark up to this one. */
    public long mark() {
        return lastMark;
    }

    public boolean isUnsettled(UUID player) {
        return handedOver.containsKey(player);
    }

    /**
     * The player's inventory is saved with everything handed over after {@code since}, up to {@code mark}.
     * True if that changed anything.
     */
    public boolean settle(UUID player, long since, long mark) {
        return !remove(player, since, mark).isEmpty();
    }

    /** The player left without a save that holds these items, so they are owed them again. */
    public void oweUnsettled(UUID player, long since, long mark) {
        if (owe(player, remove(player, since, mark))) {
            save();
        }
    }

    private List<ItemStack> remove(UUID player, long since, long mark) {
        List<HandedOver> mine = handedOver.get(player);
        if (mine == null) {
            return List.of();
        }
        List<ItemStack> removed = new ArrayList<>();
        mine.removeIf(entry -> {
            boolean match = entry.mark() > since && entry.mark() <= mark;
            if (match) {
                removed.add(entry.stack());
            }
            return match;
        });
        if (!removed.isEmpty()) {
            stageHandedOver(player);
        }
        return removed;
    }

    /** Forget handed-over items the player no longer carries. */
    public void keepOnly(UUID player, List<ItemStack> carried) {
        List<HandedOver> mine = handedOver.get(player);
        if (mine == null) {
            return;
        }
        int[] amounts = carried.stream().mapToInt(stack -> stack == null ? 0 : stack.getAmount()).toArray();
        for (ListIterator<HandedOver> it = mine.listIterator(); it.hasNext(); ) {
            HandedOver entry = it.next();
            int found = 0;
            for (int i = 0; i < amounts.length && found < entry.stack().getAmount(); i++) {
                if (amounts[i] > 0 && entry.stack().isSimilar(carried.get(i))) {
                    int take = Math.min(amounts[i], entry.stack().getAmount() - found);
                    amounts[i] -= take;
                    found += take;
                }
            }
            if (found == 0) {
                it.remove();
            } else if (found < entry.stack().getAmount()) {
                ItemStack rest = entry.stack().clone();
                rest.setAmount(found);
                it.set(new HandedOver(rest, entry.mark()));
            }
        }
        stageHandedOver(player);
    }

    public Set<UUID> unsettled() {
        return Set.copyOf(handedOver.keySet());
    }

    private void stageHandedOver(UUID player) {
        List<HandedOver> mine = handedOver.getOrDefault(player, List.of());
        if (mine.isEmpty()) {
            handedOver.remove(player);
        }
        data.set(HANDED_OVER + "." + player,
                mine.isEmpty() ? null : new ArrayList<>(mine.stream().map(HandedOver::stack).toList()));
        staged = true;
    }

    /** Like {@link #hold}, but the write waits for {@link #saveStaged} or any other change's write. */
    public void stage(UUID sessionId, Map<UUID, List<ItemStack>> offers) {
        for (Map.Entry<UUID, List<ItemStack>> offer : offers.entrySet()) {
            String path = ESCROW + "." + sessionId + "." + offer.getKey();
            data.set(path, offer.getValue().isEmpty() ? null : new ArrayList<>(offer.getValue()));
        }
        staged = true;
    }

    /** Writes what was staged. Returns the number of the write that covers it, for {@link #whenDurable}. */
    public long saveStaged() {
        return staged ? save() : writer.requested();
    }

    /** Forget a session once its items are back in inventories. */
    public void release(UUID sessionId) {
        data.set(ESCROW + "." + sessionId, null);
        save();
    }

    /** What each player has in a session's record, leaving out empty offers. */
    public Map<UUID, List<ItemStack>> held(UUID sessionId) {
        Map<UUID, List<ItemStack>> out = new LinkedHashMap<>();
        String base = ESCROW + "." + sessionId;
        if (data.isConfigurationSection(base)) {
            for (String owner : data.getConfigurationSection(base).getKeys(false)) {
                List<ItemStack> items = stacks(base + "." + owner);
                if (!items.isEmpty()) {
                    out.put(UUID.fromString(owner), items);
                }
            }
        }
        return out;
    }

    /**
     * Staff settled a held trade between {@code a} and {@code b}: its items become owed to whoever gets them, in
     * the same write that ends its record. On disk when this returns, and a second call finds nothing to move.
     */
    public void settleHeld(UUID sessionId, UUID a, UUID b, Held how) {
        held(sessionId).forEach((owner, items) -> {
            switch (how) {
                case RETURN -> owe(owner, items);
                case DELIVER -> owe(owner.equals(a) ? b : a, items);
                case DISCARD -> { }
            }
        });
        data.set(ESCROW + "." + sessionId, null);
        save();
        flush();
    }

    /** Owe a player some items. Appends to what they are already owed. */
    public void queue(UUID playerId, List<ItemStack> items) {
        if (owe(playerId, items)) {
            save();
        }
    }

    private boolean owe(UUID playerId, List<ItemStack> items) {
        if (items.isEmpty()) {
            return false;
        }
        List<ItemStack> all = pendingFor(playerId);
        all.addAll(items);
        data.set(PENDING + "." + playerId, all);
        return true;
    }

    public List<ItemStack> pendingFor(UUID playerId) {
        return stacks(PENDING + "." + playerId);
    }

    private List<ItemStack> stacks(String path) {
        List<ItemStack> out = new ArrayList<>();
        for (Object o : data.getList(path, List.of())) {
            if (o instanceof ItemStack stack) {
                out.add(stack);
            }
        }
        return out;
    }

    /**
     * Give a player everything they are owed; what doesn't fit stays owed. Returns how many items moved. They
     * are on record as handed over until the caller has saved the player.
     */
    public int deliver(Player player) {
        UUID id = player.getUniqueId();
        List<ItemStack> owed = pendingFor(id);
        if (owed.isEmpty()) {
            return 0;
        }
        List<ItemStack> still = new ArrayList<>(handTo(player, owed));
        data.set(PENDING + "." + id, still.isEmpty() ? null : still);
        save();
        return count(owed) - count(still);
    }

    /** Puts items into a player's inventory, on record as handed over. Returns what didn't fit. */
    public List<ItemStack> handTo(Player player, List<ItemStack> items) {
        // addItem lowers the amount of a stack it merges in part, so it gets copies
        ItemStack[] given = items.stream().map(ItemStack::clone).toArray(ItemStack[]::new);
        Map<Integer, ItemStack> leftover = player.getInventory().addItem(given);
        List<ItemStack> moved = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            ItemStack rest = leftover.get(i);
            ItemStack stack = items.get(i).clone();
            if (rest != null) {
                stack.setAmount(stack.getAmount() - rest.getAmount());
            }
            if (rest == null || stack.getAmount() > 0) {
                moved.add(stack);
            }
        }
        handOver(player.getUniqueId(), moved);
        return List.copyOf(leftover.values());
    }

    private static int count(List<ItemStack> stacks) {
        return stacks.stream().mapToInt(ItemStack::getAmount).sum();
    }

    public Map<UUID, Integer> outstanding() {
        Map<UUID, Integer> out = new LinkedHashMap<>();
        if (!data.isConfigurationSection(PENDING)) {
            return out;
        }
        for (String key : data.getConfigurationSection(PENDING).getKeys(false)) {
            out.put(UUID.fromString(key), data.getList(PENDING + "." + key, List.of()).size());
        }
        return out;
    }

    /** Blocks until everything changed so far is on disk. Throws if it could not be written. */
    public void flush() {
        writer.await(writer.requested(), FLUSH_TIMEOUT_MILLIS);
    }

    /** Runs task on the main thread once write {@code seq} (or a newer one) is on disk. */
    public void whenDurable(long seq, Runnable task) {
        writer.whenDurable(seq, () -> mainThread.execute(task));
    }

    /** True when every change so far is on disk. */
    public boolean isDurable() {
        return !staged && writer.durable() >= writer.requested();
    }

    /** The newest write that is on disk. */
    public long durableSeq() {
        return writer.durable();
    }

    /** Writes the final state and stops the writer: the disable path. */
    public void close() {
        if (loaded) {
            try {
                writer.await(save(), FLUSH_TIMEOUT_MILLIS);
            } catch (UncheckedIOException | IllegalStateException e) {
                logger.log(Level.SEVERE, "Could not write escrow.yml on shutdown; the last escrow change may be lost", e);
            }
        }
        writer.close(FLUSH_TIMEOUT_MILLIS);
    }

    // serialised here on the main thread so the snapshot is consistent; written in the background
    private long save() {
        long seq = writer.submit(data.saveToString());
        staged = false;
        return seq;
    }
}
