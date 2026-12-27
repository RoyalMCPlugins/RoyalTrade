package com.mystipixel.royaltrade.data;

import com.mystipixel.royaltrade.util.BackgroundWriter;
import com.mystipixel.royaltrade.util.DataFiles;
import com.mystipixel.royaltrade.util.Inventories;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The record of every traded item that is not safely in a saved inventory. Changes are written by a background
 * writer, newest state wins; {@link #flush} waits until the current state is on disk.
 *
 * <p>This file and the inventories are saved apart, so a crash can leave one ahead of the other. Each item
 * therefore has an id, and the inventory carries a {@link SavedNotes note} that lists the ids handed to it
 * ({@code in}) and the ids it gave up ({@code out}). When a player's inventory is there again, the note stored with
 * it settles each of their records:
 * <ul>
 * <li>in: the inventory has the item, nothing is owed;</li>
 * <li>out: the item had left the inventory, so it is owed;</li>
 * <li>neither: the inventory is from before the item moved. An item it was giving away is still in it, and one it
 * was getting never arrived. {@link Item#saved} tells the two apart.</li>
 * </ul>
 * Where no note can be stored the record is all there is, and it repeats a hand-over rather than lose the item.
 *
 * <p>With a shared database, owed items of players who are not here are kept there instead, see {@link OwedSync}.
 * An item is either in this file or a finished row there: {@code sending} and {@code received} are the steps between.
 */
public final class Escrow {

    private static final int VERSION = 2;
    // written while items are on their way to or from the database, which version 2 plugins know nothing about
    private static final int VERSION_MOVING = 3;
    private static final String TRADES = "trades";
    private static final String OWED = "owed";
    private static final String HANDED = "handed";
    private static final String SENDING = "sending";
    private static final String RECEIVED = "received";
    private static final String MOVES = "moves";
    // names used by version 1, which kept plain lists of items
    private static final String V1_HANDED = "handed-over";
    private static final String V1_TRADES = "escrow";
    private static final String V1_OWED = "pending";

    // settlement blocks the main thread on this; a disk slower than this holds the trade instead
    private static final long FLUSH_TIMEOUT_MILLIS = 10_000L;

    /** Where the records are written. */
    interface Disk {
        long submit(String snapshot);

        long requested();

        long durable();

        void whenDurable(long seq, Runnable task);

        void await(long seq, long timeoutMillis);

        void close(long timeoutMillis);
    }

    /** How an item is put into and read from the file. */
    interface Codec {
        Object write(ItemStack stack);

        /** Null if it is no item. */
        ItemStack read(Object stored);
    }

    private static final Codec YAML_ITEMS = new Codec() {
        @Override
        public Object write(ItemStack stack) {
            return stack;
        }

        @Override
        public ItemStack read(Object stored) {
            return stored instanceof ItemStack stack ? stack : null;
        }
    };

    /** What staff decided about the items of a held trade. */
    public enum Held {
        /** Each player gets their own offer back. */
        RETURN,
        /** Each player gets what the other offered. */
        DELIVER,
        /** The items are already where they belong. */
        DISCARD
    }

    /** An owed item on its way to or from the shared database. */
    public record Parcel(String id, UUID player, UUID profile, ItemStack stack) {
    }

    /**
     * What a player was owed on one profile {@code at} this time belongs to another now; {@code to} is null when it is
     * gone with the profile.
     */
    public record Move(String id, long at, UUID player, UUID profile, UUID toPlayer, UUID toProfile) {

        boolean concerns(UUID owner, UUID on) {
            return owner.equals(player) && profile.equals(on);
        }
    }

    // a write of the file that has not been asked for yet, or its number once it has
    private static final class Write {
        volatile long seq = Long.MAX_VALUE;
    }

    /**
     * @param profile the profile it belongs to, null for any
     * @param noted   the profile's note tells about it
     * @param saved   its owner has been without it in a saved inventory, or never had it
     * @param savedIn the write that has {@code saved}, null if it was read from the file
     */
    private record Item(String id, ItemStack stack, UUID profile, boolean noted, boolean saved, Write savedIn) {

        Item saved(Write in) {
            return new Item(id, stack, profile, noted, true, in);
        }

        Item of(UUID owner, boolean itsNote, Write in) {
            return new Item(id, stack, owner, itsNote, true, in);
        }

        Item amount(int amount) {
            ItemStack rest = stack.clone();
            rest.setAmount(amount);
            return new Item(id, rest, profile, noted, saved, savedIn);
        }
    }

    private static final class Offers {
        final Map<UUID, UUID> profiles = new HashMap<>();
        final Map<UUID, List<Item>> byOwner = new LinkedHashMap<>();
        // about to be offered, but still in the owner's inventory: on record first, so no save can miss them
        final Map<UUID, List<Item>> announced = new HashMap<>();
    }

    // no longer on record, but the file may still have it until this write lands
    private record Retired(String id, UUID profile, Write goneIn) {
    }

    private record Note(Set<String> in, Set<String> out) {
        static Note parse(String text) {
            Set<String> in = new HashSet<>();
            Set<String> out = new HashSet<>();
            for (String part : text.split(";")) {
                if (part.startsWith("in=")) {
                    in.addAll(ids(part));
                } else if (part.startsWith("out=")) {
                    out.addAll(ids(part));
                }
            }
            return new Note(in, out);
        }

        private static List<String> ids(String part) {
            return Stream.of(part.substring(part.indexOf('=') + 1).split(",")).filter(id -> !id.isEmpty()).toList();
        }

        String text() {
            return in.isEmpty() && out.isEmpty() ? ""
                    : "in=" + String.join(",", in) + ";out=" + String.join(",", out);
        }
    }

    private final File file;
    private final Logger logger;
    private final Executor mainThread;
    private final SavedNotes notes;
    private final Codec codec;
    private final LongSupplier clock;
    private final Disk disk;
    // false until load succeeds, so a failed load never writes an empty store over the real one
    private boolean loaded;
    // staged changes that no write has picked up yet
    private boolean staged;
    private Write next = new Write();
    // names this run's notes, and starts the ids of its items. A new one every start, so a server set up as a copy of another, with its escrow.yml,
    // never writes over the notes of the first
    private final String store = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    private int items;
    // the runs since the oldest item on record, whose notes may still tell about it; newest first
    private List<String> earlier = List.of();

    private final Map<UUID, Offers> trades = new LinkedHashMap<>();
    // placeholders may read this one on any thread; its lists are never changed, only replaced
    private final Map<UUID, List<Item>> owed = new ConcurrentHashMap<>();
    // items put into an inventory that is not known to be saved with them
    private final Map<UUID, List<Item>> handed = new HashMap<>();
    private final Map<UUID, List<Retired>> retired = new HashMap<>();
    // players whose note says something that the file may say by now
    private final Set<UUID> noteworthy = new HashSet<>();
    // players whose profile took no more notes; until they come back their records do without
    private final Set<UUID> unnoted = new HashSet<>();
    // players whose records were settled against the note of the profile they are on
    private final Set<UUID> settled = new HashSet<>();
    // items an inventory may have after all, because a run was cut short or the player left before a save was
    // confirmed. The note tells once that inventory is there again
    private final Set<String> unsure = new HashSet<>();

    // this server's name in the shared database. Kept in this file: a copy of the file is a copy of the items as well
    private String server = "server-" + UUID.randomUUID();
    // the shared database may hold items of this server
    private boolean usesDatabase;
    // which one it was, null before the first contact
    private String databaseId;
    private final Map<UUID, List<Item>> sending = new LinkedHashMap<>();
    private final Map<UUID, List<Item>> received = new LinkedHashMap<>();
    // still to be done in the database
    private final List<Move> moves = new ArrayList<>();

    public Escrow(File dataFolder, Logger logger, Executor mainThread, SavedNotes notes) {
        this(dataFolder, logger, mainThread, notes, YAML_ITEMS, null, System::currentTimeMillis);
    }

    Escrow(File dataFolder, Logger logger, Executor mainThread, SavedNotes notes, Codec codec, Disk disk,
           LongSupplier clock) {
        this.file = new File(dataFolder, "escrow.yml");
        this.logger = logger;
        this.mainThread = mainThread;
        this.notes = notes;
        this.codec = codec;
        this.clock = clock;
        this.disk = disk != null ? disk : new FileDisk(file.toPath(), logger);
    }

    private static final class FileDisk implements Disk {
        private final BackgroundWriter<String> writer;

        FileDisk(Path file, Logger logger) {
            writer = new BackgroundWriter<>("escrow.yml", "RoyalTrade-escrow-writer",
                    snapshot -> DataFiles.write(file, snapshot), (queued, newer) -> newer, logger);
        }

        @Override
        public long submit(String snapshot) {
            return writer.submit(snapshot);
        }

        @Override
        public long requested() {
            return writer.requested();
        }

        @Override
        public long durable() {
            return writer.durable();
        }

        @Override
        public void whenDurable(long seq, Runnable task) {
            writer.whenDurable(seq, task);
        }

        @Override
        public void await(long seq, long timeoutMillis) {
            writer.await(seq, timeoutMillis);
        }

        @Override
        public void close(long timeoutMillis) {
            writer.close(timeoutMillis);
        }
    }

    private String newId() {
        return store + "-" + ++items;
    }

    /**
     * Load the store. Offers of trades the last run did not finish become owed, as do items handed over without
     * knowing whether that was saved; {@link #entered} settles them. Returns how many players that concerns.
     */
    public int load(Set<UUID> heldTrades) {
        if (!file.getParentFile().exists() && !file.getParentFile().mkdirs()) {
            logger.warning("Could not create the data folder; escrow will not survive a restart.");
        }
        YamlConfiguration data = new YamlConfiguration();
        int unfinished;
        try {
            if (file.exists()) {
                data.load(file);
            }
            if (data.getInt("version") > VERSION_MOVING) {
                throw new IllegalStateException("escrow.yml was written by a newer RoyalTrade");
            }
            if (!data.contains("version")) {
                unfinished = loadV1(data, heldTrades);
            } else {
                unfinished = loadRecords(data, heldTrades);
            }
        } catch (Exception e) {
            throw new IllegalStateException("Cannot read escrow safely", e);
        }
        loaded = true;
        save();
        flush();
        return unfinished;
    }

    private int loadRecords(YamlConfiguration data, Set<UUID> heldTrades) {
        Set<UUID> unfinished = new HashSet<>();
        earlier = data.getStringList("stores");
        server = data.getString("server", server);
        usesDatabase = data.getBoolean("database");
        databaseId = data.getString("database-id");
        for (String owner : keys(data, OWED)) {
            add(owed, UUID.fromString(owner), items(data.getList(OWED + "." + owner, List.of())));
        }
        for (String owner : keys(data, HANDED)) {
            UUID player = UUID.fromString(owner);
            for (Item item : items(data.getList(HANDED + "." + owner, List.of()))) {
                // with a note, their inventory tells once it is there; until then it may well have the item
                add(item.noted() ? handed : owed, player, List.of(item));
            }
            unfinished.add(player);
        }
        for (String id : keys(data, TRADES)) {
            UUID trade = UUID.fromString(id);
            Offers offers = new Offers();
            for (String owner : keys(data, TRADES + "." + id)) {
                String path = TRADES + "." + id + "." + owner;
                UUID player = UUID.fromString(owner);
                String profile = data.getString(path + ".profile");
                offers.profiles.put(player, profile == null ? null : UUID.fromString(profile));
                offers.byOwner.put(player, items(data.getList(path + ".items", List.of())));
            }
            if (heldTrades.contains(trade)) {
                // payments only start once every offer is out of its owner's saved inventory
                offers.byOwner.replaceAll((owner, items) -> items.stream().map(item -> item.saved(null)).toList());
                trades.put(trade, offers);
            } else {
                offers.byOwner.forEach((owner, items) -> {
                    add(owed, owner, items);
                    if (!items.isEmpty()) {
                        unfinished.add(owner);
                    }
                });
            }
        }
        for (String section : List.of(SENDING, RECEIVED)) {
            for (String owner : keys(data, section)) {
                add(section.equals(SENDING) ? sending : received, UUID.fromString(owner),
                        items(data.getList(section + "." + owner, List.of())));
            }
        }
        for (Map<?, ?> move : data.getMapList(MOVES)) {
            moves.add(new Move(String.valueOf(move.get("id")), ((Number) move.get("at")).longValue(), id(move.get("player")), id(move.get("profile")),
                    id(move.get("to-player")), id(move.get("to-profile"))));
        }
        if (!data.getBoolean("clean")) {         // otherwise only those marked in the file are in doubt
            onRecord().filter(Item::noted).forEach(item -> unsure.add(item.id()));
        }
        // one of a held trade may be in the other player's note, whatever its own owner's profile could do
        int oldest = Stream.concat(Stream.concat(owed.values().stream(), handed.values().stream())
                                .flatMap(List::stream).filter(Item::noted),
                        trades.values().stream().flatMap(offers -> offers.byOwner.values().stream()).flatMap(List::stream))
                .mapToInt(item -> earlier.indexOf(item.id().split("-")[0])).max().orElse(-1);
        earlier = List.copyOf(earlier.subList(0, oldest + 1));
        return unfinished.size();
    }

    private static UUID id(Object stored) {
        return stored == null ? null : UUID.fromString(stored.toString());
    }

    // everything whose place an inventory's note can still change
    private Stream<Item> onRecord() {
        return Stream.concat(Stream.concat(owed.values().stream(), handed.values().stream()),
                trades.values().stream().flatMap(offers -> offers.byOwner.values().stream())).flatMap(List::stream);
    }

    private int loadV1(YamlConfiguration data, Set<UUID> heldTrades) throws IOException {
        Set<UUID> unfinished = new HashSet<>();
        if (data.getKeys(false).isEmpty()) {
            return 0;
        }
        Path backup = file.toPath().resolveSibling("escrow-v1-backup.yml");
        if (!Files.exists(backup)) {
            Files.copy(file.toPath(), backup);
        }
        for (String section : List.of(V1_HANDED, V1_OWED)) {
            for (String owner : keys(data, section)) {
                UUID player = UUID.fromString(owner);
                add(owed, player, plain(data.getList(section + "." + owner, List.of())));
                if (section.equals(V1_HANDED)) {
                    unfinished.add(player);
                }
            }
        }
        for (String id : keys(data, V1_TRADES)) {
            UUID trade = UUID.fromString(id);
            Offers offers = new Offers();
            for (String owner : keys(data, V1_TRADES + "." + id)) {
                UUID player = UUID.fromString(owner);
                offers.profiles.put(player, null);
                offers.byOwner.put(player, plain(data.getList(V1_TRADES + "." + id + "." + owner, List.of())));
            }
            if (heldTrades.contains(trade)) {
                trades.put(trade, offers);
            } else {
                offers.byOwner.forEach((owner, items) -> {
                    add(owed, owner, items);
                    if (!items.isEmpty()) {
                        unfinished.add(owner);
                    }
                });
            }
        }
        return unfinished.size();
    }

    private static Set<String> keys(YamlConfiguration data, String path) {
        ConfigurationSection section = data.getConfigurationSection(path);
        return section == null ? Set.of() : section.getKeys(false);
    }

    // version 1 knew no profiles, so these go to whichever one the player is on
    private List<Item> plain(List<?> stored) {
        return stored.stream().map(codec::read).filter(Objects::nonNull)
                .map(stack -> new Item(newId(), stack, null, false, true, null)).toList();
    }

    private List<Item> items(List<?> stored) {
        List<Item> out = new ArrayList<>();
        for (Object entry : stored) {
            ItemStack stack = entry instanceof Map<?, ?> map ? codec.read(map.get("item")) : null;
            if (stack == null) {
                throw new IllegalStateException("an item can't be read: " + entry);
            }
            Map<?, ?> map = (Map<?, ?>) entry;
            Item item = new Item(String.valueOf(map.get("id")), stack, id(map.get("profile")),
                    Boolean.TRUE.equals(map.get("noted")), Boolean.TRUE.equals(map.get("saved")), null);
            out.add(item);
            if (Boolean.TRUE.equals(map.get("doubt"))) {
                unsure.add(item.id());
            }
        }
        return out;
    }

    private String snapshot(boolean clean) {
        YamlConfiguration data = new YamlConfiguration();
        boolean moving = !sending.isEmpty() || !received.isEmpty() || !moves.isEmpty();
        data.set("version", moving ? VERSION_MOVING : VERSION);
        data.set("server", server);
        if (usesDatabase) {
            data.set("database", true);
        }
        data.set("database-id", databaseId);
        if (clean) {
            data.set("clean", true);
        }
        data.set("stores", Stream.concat(Stream.of(store), earlier.stream()).toList());
        trades.forEach((trade, offers) -> offers.profiles.forEach((owner, profile) -> {
            String path = TRADES + "." + trade + "." + owner;
            data.set(path + ".profile", profile == null ? null : profile.toString());
            data.set(path + ".items", stored(Stream.concat(offers.byOwner.getOrDefault(owner, List.of()).stream(),
                    offers.announced.getOrDefault(owner, List.of()).stream()).toList()));
        }));
        owed.forEach((owner, items) -> data.set(OWED + "." + owner, stored(items)));
        handed.forEach((owner, items) -> data.set(HANDED + "." + owner, stored(items)));
        sending.forEach((owner, items) -> data.set(SENDING + "." + owner, stored(items)));
        received.forEach((owner, items) -> data.set(RECEIVED + "." + owner, stored(items)));
        if (!moves.isEmpty()) {
            data.set(MOVES, moves.stream().map(Escrow::stored).toList());
        }
        if (moving || !trades.isEmpty() || !owed.isEmpty() || !handed.isEmpty()) {
            // a version 1 plugin would take this file for an empty one and write over it. This stops it at its start
            data.set(V1_TRADES + ".this file needs a newer RoyalTrade", true);
        }
        return data.saveToString();
    }

    private static Map<String, Object> stored(Move move) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", move.id());
        map.put("at", move.at());
        map.put("player", move.player().toString());
        map.put("profile", move.profile().toString());
        if (move.toPlayer() != null) {
            map.put("to-player", move.toPlayer().toString());
            map.put("to-profile", move.toProfile().toString());
        }
        return map;
    }

    private List<Map<String, Object>> stored(List<Item> items) {
        return items.stream().map(item -> {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("id", item.id());
            if (item.profile() != null) {
                map.put("profile", item.profile().toString());
            }
            map.put("noted", item.noted());
            map.put("saved", item.saved());
            if (unsure.contains(item.id())) {
                map.put("doubt", true);
            }
            map.put("item", codec.write(item.stack()));
            return map;
        }).toList();
    }

    private static void add(Map<UUID, List<Item>> to, UUID owner, Collection<Item> items) {
        if (!items.isEmpty()) {
            to.merge(owner, List.copyOf(items), (old, more) -> Stream.concat(old.stream(), more.stream()).toList());
        }
    }

    private static void put(Map<UUID, List<Item>> to, UUID owner, List<Item> items) {
        if (items.isEmpty()) {
            to.remove(owner);
        } else {
            to.put(owner, List.copyOf(items));
        }
    }

    // ---- the note stored with the inventory

    private String key() {
        return key(store);
    }

    private static String key(String store) {
        return "royaltrade:" + store;
    }

    // whether the note of the inventory the player carries now can tell about their items
    private boolean canNote(UUID player) {
        return !unnoted.contains(player) && notes.read(player, key()) != null;
    }

    private boolean onNote(Item item, UUID profile) {
        return item.noted() && Objects.equals(item.profile(), profile);
    }

    /**
     * The player's inventory is there: on join, or after they changed profile. Settles what is on record for it
     * against the note it was stored with.
     */
    public void entered(UUID player) {
        settled.remove(player);
        unnoted.remove(player);
        settle(player);
        writeNote(player);
    }

    // everything that changes a player's records starts with this
    private void settle(UUID player) {
        String text = notes.read(player, key());
        if (text == null || !settled.add(player)) {
            return;
        }
        UUID profile = notes.profile(player);
        Note note = Note.parse(text);
        // the inventory may have been stored in an earlier run. An id never goes from in to out, so "in" wins
        for (String run : earlier) {
            String before = notes.read(player, key(run));
            if (before != null) {
                note.in().addAll(Note.parse(before).in());
                note.out().addAll(Note.parse(before).out());
            }
        }
        settleOwn(player, profile);
        List<Item> wasOwed = owed.getOrDefault(player, List.of());
        List<Item> wasHanded = handed.getOrDefault(player, List.of());
        List<Item> nowOwed = new ArrayList<>();
        List<Item> nowHanded = new ArrayList<>();
        for (List<Item> list : List.of(wasOwed, wasHanded)) {
            for (Item item : list) {
                if (!onNote(item, profile)) {
                    (list == wasOwed ? nowOwed : nowHanded).add(item);
                    continue;
                }
                unsure.remove(item.id());
                if (note.in().contains(item.id())) {
                    nowHanded.add(item);     // the row it was read from may still be on its way to the store
                } else if (note.out().contains(item.id()) || item.saved()) {
                    nowOwed.add(item);
                }
            }
        }
        // a held trade the last run could not write down as delivered: this inventory has the items all the same
        for (Offers offers : trades.values()) {
            if (offers.profiles.containsKey(player) && Objects.equals(offers.profiles.get(player), profile)) {
                offers.byOwner.replaceAll((owner, items) -> owner.equals(player) ? items : items.stream()
                        .filter(item -> {
                            boolean got = note.in().contains(item.id());
                            if (got) {
                                nowHanded.add(item.of(profile, true, next));
                            }
                            return !got;
                        }).toList());
            }
        }
        if (!nowOwed.equals(wasOwed) || !nowHanded.equals(wasHanded)) {
            put(owed, player, nowOwed);
            put(handed, player, nowHanded);
            staged = true;
        }
    }

    // Items of a time without RoyalSkyblock, whose note is in the player's own file. RoyalSkyblock took over the
    // inventory saved with it, so what that has is not owed.
    private void settleOwn(UUID player, UUID profile) {
        Predicate<Item> own = item -> !Objects.equals(item.profile(), profile)
                && (onNote(item, null) || onNote(item, SavedNotes.WITHOUT_PROFILES));
        if (Stream.of(owed, handed).flatMap(map -> map.getOrDefault(player, List.of()).stream()).noneMatch(own)) {
            return;
        }
        Note note = new Note(new HashSet<>(), new HashSet<>());
        for (String run : Stream.concat(Stream.of(store), earlier.stream()).toList()) {
            String text = notes.readOwn(player, key(run));
            if (text == null) {
                return;
            }
            note.in().addAll(Note.parse(text).in());
            note.out().addAll(Note.parse(text).out());
        }
        List<Item> nowOwed = new ArrayList<>();
        for (Map<UUID, List<Item>> records : List.of(owed, handed)) {
            for (Item item : records.getOrDefault(player, List.of())) {
                if (!own.test(item)) {
                    continue;
                }
                unsure.remove(item.id());
                if (!note.in().contains(item.id()) && (note.out().contains(item.id()) || item.saved())) {
                    nowOwed.add(item.of(item.profile(), false, next));
                }
            }
            put(records, player, records.getOrDefault(player, List.of()).stream()
                    .filter(own.negate()).toList());
        }
        add(owed, player, nowOwed);
        staged = true;
    }

    private void writeNote(UUID player) {
        if (!settled.contains(player) || !canNote(player)) {
            return;
        }
        UUID profile = notes.profile(player);
        Set<String> in = new LinkedHashSet<>();
        Set<String> out = new LinkedHashSet<>();
        handed.getOrDefault(player, List.of()).stream().filter(item -> onNote(item, profile))
                .forEach(item -> in.add(item.id()));
        List<Retired> gone = retired.get(player);
        if (gone != null) {
            gone.removeIf(item -> onDisk(item.goneIn()));
            gone.stream().filter(item -> Objects.equals(item.profile(), profile)).forEach(item -> in.add(item.id()));
            if (gone.isEmpty()) {
                retired.remove(player);
            }
        }
        // once the file says the item left a saved inventory, the note no longer has to
        given(player).filter(item -> onNote(item, profile) && !(item.saved() && onDisk(item.savedIn())))
                .forEach(item -> out.add(item.id()));
        String text = new Note(in, out).text();
        if (text.isEmpty()) {
            noteworthy.remove(player);
        } else {
            noteworthy.add(player);
        }
        if (!notes.write(player, key(), text)) {
            logger.warning("The profile of " + player + " takes no more notes. Their traded items are recorded without"
                    + " until they join again.");
            unnoted.add(player);
            noteworthy.remove(player);
            withoutNote(owed, player, profile);
            withoutNote(handed, player, profile);
            trades.values().forEach(offers -> withoutNote(offers.byOwner, player, profile));
            staged = true;
        }
    }

    // the record alone has to do: it repeats a hand-over rather than lose the item
    private void withoutNote(Map<UUID, List<Item>> records, UUID player, UUID profile) {
        records.computeIfPresent(player, (owner, items) -> items.stream().map(item -> !onNote(item, profile) ? item
                : new Item(item.id(), item.stack(), item.profile(), false, item.saved(), item.savedIn())).toList());
    }

    /** After a write landed: takes out of the notes what the file says now, so that they end up empty. */
    public void shortenNotes() {
        List.copyOf(noteworthy).forEach(this::writeNote);
    }

    // what this player offered or is owed: everything on record that is not in their inventory
    private Stream<Item> given(UUID player) {
        return Stream.concat(owed.getOrDefault(player, List.of()).stream(),
                trades.values().stream().flatMap(offers -> offers.byOwner.getOrDefault(player, List.of()).stream()));
    }

    private boolean onDisk(Write write) {
        return write == null || disk.durable() >= write.seq;
    }

    private void retire(UUID player, Item item) {
        if (item.noted()) {
            retired.computeIfAbsent(player, k -> new ArrayList<>()).add(new Retired(item.id(), item.profile(), next));
        }
    }

    // ---- open trades

    /**
     * Record (or replace) what each player has escrowed in one trade, in one write. Returns the write's
     * number for {@link #whenDurable}.
     */
    public long hold(UUID trade, Map<UUID, List<ItemStack>> offers) {
        stage(trade, offers);
        return save();
    }

    /** Like {@link #hold}, but the write waits for {@link #saveStaged} or any other change's write. */
    public void stage(UUID trade, Map<UUID, List<ItemStack>> offers) {
        Offers record = record(trade);
        offers.forEach((owner, stacks) -> {
            settle(owner);
            ownProfile(record, owner);
            List<Item> before = record.byOwner.getOrDefault(owner, List.of());
            List<Item> left = new ArrayList<>(before);
            List<Item> after = new ArrayList<>();
            boolean onFile = true;
            for (ItemStack stack : stacks) {
                Item known = first(left, stack);
                Item announced = known != null ? null : first(record.announced.getOrDefault(owner, List.of()), stack);
                if (known != null) {
                    left.remove(known);
                    after.add(known);
                } else if (announced != null) {
                    withdraw(record, owner, announced.id());
                    after.add(announced);
                } else {
                    after.add(item(record, owner, stack));
                    onFile = false;
                }
            }
            if (!after.equals(before)) {
                record.byOwner.put(owner, List.copyOf(after));
                staged |= !onFile || !left.isEmpty();
            }
            writeNote(owner);
        });
    }

    private Offers record(UUID trade) {
        return trades.computeIfAbsent(trade, k -> {
            staged = true;
            return new Offers();
        });
    }

    private void ownProfile(Offers record, UUID owner) {
        if (!record.profiles.containsKey(owner)) {
            record.profiles.put(owner, notes.profile(owner));
            staged = true;
        }
    }

    private Item item(Offers record, UUID owner, ItemStack stack) {
        return new Item(newId(), stack.clone(), record.profiles.get(owner), canNote(owner), false, null);
    }

    /**
     * Put an item on record that its owner is about to offer. It is still in their inventory and may only leave it
     * once {@link #saveStaged}'s write is on disk; then {@link #stage} finds it here. Returns its id.
     */
    public String announce(UUID trade, UUID owner, ItemStack stack) {
        Offers record = record(trade);
        settle(owner);
        ownProfile(record, owner);
        Item item = item(record, owner, stack);
        add(record.announced, owner, List.of(item));
        staged = true;
        return item.id();
    }

    /** Whether an item is still announced: settling the trade withdraws it. */
    public boolean isAnnounced(UUID trade, UUID owner, String id) {
        Offers record = trades.get(trade);
        return record != null
                && record.announced.getOrDefault(owner, List.of()).stream().anyMatch(item -> item.id().equals(id));
    }

    /** An announced item stays with its owner after all. */
    public void withdraw(UUID trade, UUID owner, String id) {
        Offers record = trades.get(trade);
        if (record != null && withdraw(record, owner, id)) {
            staged = true;
        }
    }

    private static boolean withdraw(Offers record, UUID owner, String id) {
        List<Item> before = record.announced.getOrDefault(owner, List.of());
        put(record.announced, owner, before.stream().filter(item -> !item.id().equals(id)).toList());
        return before.size() > record.announced.getOrDefault(owner, List.of()).size();
    }

    /** Withdraws everything announced in a trade that is about to settle. */
    public void withdrawAll(UUID trade) {
        Offers record = trades.get(trade);
        if (record != null && !record.announced.isEmpty()) {
            record.announced.clear();
            staged = true;
        }
    }

    private static Item first(List<Item> items, ItemStack stack) {
        for (Item item : items) {
            if (item.stack().getAmount() == stack.getAmount() && item.stack().isSimilar(stack)) {
                return item;
            }
        }
        return null;
    }

    /** Writes what was staged. Returns the number of the write that covers it, for {@link #whenDurable}. */
    public long saveStaged() {
        return staged ? save() : disk.requested();
    }

    /**
     * An item went from its owner's offer back into their inventory. It stays on record until that inventory
     * is saved with it.
     */
    public void takenOut(UUID trade, UUID owner, ItemStack stack) {
        Offers offers = trades.get(trade);
        Item item = offers == null ? null : first(offers.byOwner.getOrDefault(owner, List.of()), stack);
        if (item == null) {
            return;
        }
        settle(owner);
        List<Item> left = new ArrayList<>(offers.byOwner.get(owner));
        left.remove(item);
        offers.byOwner.put(owner, List.copyOf(left));
        add(handed, owner, List.of(item));
        staged = true;
        writeNote(owner);
    }

    /**
     * A player put an item back into an offer, where the trade's own record covers it again. Only for records
     * without a note, which would be owed on top of it.
     */
    public void offeredAgain(UUID player, ItemStack stack) {
        UUID profile = notes.profile(player);
        int left = stack.getAmount();
        List<Item> after = new ArrayList<>();
        for (Item item : handed.getOrDefault(player, List.of())) {
            if (left <= 0 || item.noted() || !Objects.equals(item.profile(), profile)
                    || !item.stack().isSimilar(stack)) {
                after.add(item);
                continue;
            }
            int rest = item.stack().getAmount() - left;
            left -= item.stack().getAmount();
            if (rest > 0) {
                after.add(item.amount(rest));
            }
        }
        if (left < stack.getAmount()) {
            put(handed, player, after);
            staged = true;
        }
    }

    /** Whether an offered item is not known to be out of its owner's saved inventory yet. */
    public boolean awaitsSave(UUID trade) {
        Offers offers = trades.get(trade);
        return offers != null && offers.byOwner.values().stream().flatMap(List::stream).anyMatch(item -> !item.saved());
    }

    /**
     * The trade ends without a deal: its owner gets the offer back, as far as it fits. The rest is owed, as is all
     * of it when {@code player} is null. True if anything is owed.
     */
    public boolean giveBack(UUID trade, UUID owner, Player player) {
        Offers offers = trades.get(trade);
        List<Item> items = offers == null ? null : offers.byOwner.remove(owner);
        if (items == null || items.isEmpty()) {
            return false;
        }
        settle(owner);
        List<Item> kept = new ArrayList<>(items);
        try {
            for (Item item : items) {
                if (player != null && deliverable(item, owner) && Inventories.fits(player, List.of(item.stack()))) {
                    Inventories.give(player, List.of(item.stack()));
                    kept.remove(item);
                    add(handed, owner, List.of(item));
                }
            }
        } finally {
            add(owed, owner, kept);
            staged = true;
            writeNote(owner);
        }
        return !kept.isEmpty();
    }

    /** What {@code from} offered was just put into {@code to}'s inventory. */
    public void handOver(UUID trade, UUID from, UUID to) {
        Offers offers = trades.get(trade);
        List<Item> items = offers == null ? null : offers.byOwner.remove(from);
        if (items == null || items.isEmpty()) {
            return;
        }
        settle(to);
        boolean noted = canNote(to);
        add(handed, to, items.stream().map(item -> item.of(notes.profile(to), noted, next)).toList());
        staged = true;
        writeNote(to);
        writeNote(from);
    }

    /** Forget a trade once its items are where they belong. */
    public void release(UUID trade) {
        trades.remove(trade);
        save();
    }

    /** What each player has in a trade's record, leaving out empty offers. */
    public Map<UUID, List<ItemStack>> held(UUID trade) {
        Map<UUID, List<ItemStack>> out = new LinkedHashMap<>();
        Offers offers = trades.get(trade);
        if (offers != null) {
            offers.byOwner.forEach((owner, items) -> {
                if (!items.isEmpty()) {
                    out.put(owner, stacks(items.stream()));
                }
            });
        }
        return out;
    }

    /**
     * Staff settled a held trade between {@code a} and {@code b}: its items become owed to whoever gets them, in
     * the same write that ends its record. On disk when this returns, and a second call finds nothing to move.
     */
    public void settleHeld(UUID trade, UUID a, UUID b, Held how) {
        Offers offers = trades.remove(trade);
        if (offers != null) {
            offers.byOwner.forEach((owner, items) -> {
                UUID other = owner.equals(a) ? b : a;
                switch (how) {
                    case RETURN -> add(owed, owner, items);
                    case DELIVER -> add(owed, other, items.stream()
                            .map(item -> item.of(offers.profiles.get(other), item.noted(), next)).toList());
                    case DISCARD -> { }
                }
            });
        }
        save();
        flush();
    }

    /** The profile the player is on, null without profiles. */
    public UUID profileOf(UUID player) {
        UUID profile = notes.profile(player);
        return SavedNotes.WITHOUT_PROFILES.equals(profile) ? null : profile;
    }

    // ---- items owed

    // items of another profile wait until the player is on it. Without profiles there is only one inventory
    private boolean deliverable(Item item, UUID player) {
        return item.profile() == null || !notes.hasProfiles() || item.profile().equals(notes.profile(player));
    }

    /** What the player is owed on the profile they are on. */
    public List<ItemStack> pendingFor(UUID player) {
        return stacks(owed.getOrDefault(player, List.of()).stream().filter(item -> deliverable(item, player)));
    }

    /** Their other profiles that are owed items. */
    public Set<UUID> waitingElsewhere(UUID player) {
        return owed.getOrDefault(player, List.of()).stream().filter(item -> !deliverable(item, player))
                .map(Item::profile).collect(Collectors.toSet());
    }

    /** How many stacks each player is owed, on all of their profiles. */
    public Map<UUID, Integer> outstanding() {
        return owed.entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, entry -> entry.getValue().size()));
    }

    /**
     * Staff let a player collect items that wait on a profile that is gone. On one that {@code exist}s they stay: only
     * its own inventory can tell whether it has them already. {@code doubtful} also frees items that the inventory of
     * the profile that is gone may have had, see {@link #doubtful}. Returns how many stacks were freed.
     */
    public int freeFromProfile(UUID player, Set<UUID> exist, boolean doubtful) {
        List<Item> after = new ArrayList<>();
        int freed = 0;
        for (Item item : owed.getOrDefault(player, List.of())) {
            boolean free = (doubtful || isCertain(item)) && !deliverable(item, player) && !exist.contains(item.profile());
            if (free) {
                unsure.remove(item.id());
            }
            after.add(free ? item.of(null, false, next) : item);
            freed += free ? 1 : 0;
        }
        if (freed > 0) {
            put(owed, player, after);
            save();
        }
        return freed;
    }

    // no saved inventory can have it
    private boolean isCertain(Item item) {
        return item.saved() && !unsure.contains(item.id());
    }

    /**
     * What a player is owed on profiles that don't {@code exist}, but that was perhaps in the inventory of that
     * profile already when a crash came in between. Whoever got that inventory has it then.
     */
    public List<ItemStack> doubtful(UUID player, Set<UUID> exist) {
        return stacks(owed.getOrDefault(player, List.of()).stream().filter(item -> !isCertain(item)
                && !deliverable(item, player) && !exist.contains(item.profile())));
    }

    /** The same on one profile. */
    public List<ItemStack> doubtful(UUID player, UUID profile) {
        return stacks(owed.getOrDefault(player, List.of()).stream()
                .filter(item -> !isCertain(item) && profile.equals(item.profile())));
    }

    private static List<ItemStack> stacks(Stream<Item> items) {
        return new ArrayList<>(items.map(Item::stack).toList());
    }

    /**
     * Give a player what they are owed on this profile, stack by stack; what doesn't fit stays owed. Returns how
     * many items moved. They stay on record until the player is saved with them.
     */
    public int deliver(Player player) {
        UUID id = player.getUniqueId();
        settle(id);
        boolean noting = canNote(id);
        if (noting ? !bind(id) : notes.supported() && !unnoted.contains(id)) {
            return 0;                            // supported but not there: their profile could not be loaded
        }
        int moved = 0;
        for (Item item : owed.getOrDefault(id, List.of())) {
            if (!deliverable(item, id) || !Inventories.fits(player, List.of(item.stack()))) {
                continue;
            }
            Inventories.give(player, List.of(item.stack()));
            put(owed, id, owed.get(id).stream().filter(other -> other != item).toList());
            add(handed, id, List.of(noting ? item : item.of(notes.profile(id), false, next)));
            moved += item.stack().getAmount();
        }
        if (moved > 0) {
            writeNote(id);
            save();
        }
        return moved;
    }

    // An item without a profile, or of one from before RoyalSkyblock was removed, is about to go to this one. That must be on disk first, or a crash would leave a
    // note nobody looks for it in. False if it could not be written.
    private boolean bind(UUID player) {
        List<Item> all = owed.getOrDefault(player, List.of());
        UUID profile = notes.profile(player);
        if (all.stream().allMatch(item -> onNote(item, profile) || !deliverable(item, player))) {
            return true;
        }
        // with an id of this run, because ids tell which run's notes to look in
        put(owed, player, all.stream().map(item -> onNote(item, profile) || !deliverable(item, player) ? item
                : new Item(newId(), item.stack(), profile, true, true, next)).toList());
        save();
        try {
            flush();
            return true;
        } catch (RuntimeException e) {
            put(owed, player, all);              // or the next try would take it for written
            logger.log(Level.WARNING, "Could not write escrow.yml; what " + player + " is owed waits", e);
            return false;
        }
    }

    // ---- the shared database

    long now() {
        return clock.getAsLong();
    }

    public String server() {
        return server;
    }

    public boolean usesDatabase() {
        return usesDatabase;
    }

    /** Remembers whether the shared database may hold items, for a start with other settings. */
    public void usesDatabase(boolean uses) {
        if (usesDatabase != uses) {
            usesDatabase = uses;
            databaseId = uses ? databaseId : null;
            save();
        }
    }

    /** The id of the database this file was last in step with, or null. */
    public String databaseId() {
        return databaseId;
    }

    public void databaseId(String id) {
        if (!id.equals(databaseId)) {
            databaseId = id;
            staged = true;
        }
    }

    /** Whether items are between this file and the database. */
    public boolean isMoving() {
        return !sending.isEmpty() || !received.isEmpty() || !moves.isEmpty();
    }

    /** Whether anything on record belongs to a profile. */
    public boolean hasProfileItems() {
        return Stream.concat(onRecord(), Stream.of(sending, received).flatMap(map -> map.values().stream())
                .flatMap(List::stream)).anyMatch(item -> item.profile() != null);
    }

    /**
     * Takes up to {@code most} owed items of players who are {@code away} out of reach, to go to the database. Only
     * items that no saved inventory can still have. Not on disk yet, see {@link #saveStaged}.
     */
    public void send(Predicate<UUID> away, Set<String> except, int most) {
        int left = most;
        for (UUID player : List.copyOf(owed.keySet())) {
            if (left <= 0 || !away.test(player)) {
                continue;
            }
            List<Item> go = owed.get(player).stream().filter(item -> isCertain(item) && onDisk(item.savedIn()) && !except.contains(item.id())).limit(left).toList();
            if (!go.isEmpty()) {
                put(owed, player, owed.get(player).stream().filter(item -> !go.contains(item)).toList());
                add(sending, player, go);
                left -= go.size();
                staged = true;
            }
        }
    }

    public List<Parcel> sending() {
        return parcels(sending);
    }

    public List<Parcel> received() {
        return parcels(received);
    }

    private static List<Parcel> parcels(Map<UUID, List<Item>> from) {
        return from.entrySet().stream().flatMap(entry -> entry.getValue().stream()
                .map(item -> new Parcel(item.id(), entry.getKey(), item.profile(), item.stack()))).toList();
    }

    /** The database has these now. */
    public void sent(Set<String> ids) {
        take(sending, ids);
    }

    /** These can't go to the database and were never offered to it: owed here as before. */
    public void notSent(Set<String> ids) {
        take(sending, ids).forEach((player, items) -> add(owed, player, items));
    }

    /**
     * Items claimed in the database. They may be handed over once it has let go of them, see {@link #arrived}. False
     * if some are not wanted, because their profile was deleted since they were asked for.
     */
    public boolean receive(List<Parcel> parcels) {
        boolean all = true;
        for (Parcel parcel : parcels) {
            UUID player = parcel.player();
            UUID profile = parcel.profile();
            for (Move move : moves) {
                if (player != null && move.concerns(player, profile)) {
                    player = move.toPlayer();
                    profile = move.toProfile();
                }
            }
            if (player == null) {
                all = false;
                continue;
            }
            add(received, player, List.of(new Item(parcel.id(), parcel.stack(), profile, false, true, null)));
            staged = true;
        }
        return all;
    }

    /** The database has let go of these, so they are owed here. */
    public void arrived(Set<String> ids) {
        // with an id of this run, because ids tell which run's notes to look in
        take(received, ids).forEach((player, items) -> add(owed, player, items.stream()
                .map(item -> new Item(newId(), item.stack(), item.profile(), false, true, next)).toList()));
    }

    private Map<UUID, List<Item>> take(Map<UUID, List<Item>> from, Set<String> ids) {
        Map<UUID, List<Item>> taken = new LinkedHashMap<>();
        for (UUID player : List.copyOf(from.keySet())) {
            List<Item> gone = from.get(player).stream().filter(item -> ids.contains(item.id())).toList();
            if (!gone.isEmpty()) {
                taken.put(player, gone);
                put(from, player, from.get(player).stream().filter(item -> !ids.contains(item.id())).toList());
                staged = true;
            }
        }
        return taken;
    }

    // ---- profiles that change hands

    /**
     * What this player is owed on this profile goes to another, or is gone when {@code toPlayer} is null. On disk
     * when this returns. An item that a crash left in doubt stays where it is, for staff: the inventory that could
     * tell has changed hands as well. Returns what was moved or deleted.
     */
    public List<ItemStack> changeHands(UUID player, UUID profile, UUID toPlayer, UUID toProfile) {
        Move move = new Move(UUID.randomUUID().toString(), now(), player, profile, toPlayer, toProfile);
        List<ItemStack> moved = new ArrayList<>();
        Predicate<Item> which = item -> move.concerns(player, item.profile())
                && (toPlayer == null || !unsure.contains(item.id()));
        for (Map<UUID, List<Item>> records : List.of(owed, sending, received)) {
            List<Item> go = records.getOrDefault(player, List.of()).stream().filter(which).toList();
            if (go.isEmpty()) {
                continue;
            }
            put(records, player, records.get(player).stream().filter(item -> !go.contains(item)).toList());
            if (toPlayer != null) {
                add(records, toPlayer, go.stream().map(item -> item.of(toProfile, false, next)).toList());
            }
            go.forEach(item -> moved.add(item.stack()));
        }
        // what was in the profile's inventory went with it
        drop(player, which);
        List<Item> doubtful = handed.getOrDefault(player, List.of()).stream()
                .filter(item -> move.concerns(player, item.profile())).toList();
        if (!doubtful.isEmpty()) {
            put(handed, player, handed.get(player).stream().filter(item -> !doubtful.contains(item)).toList());
            add(owed, player, doubtful);
        }
        if (player.equals(toPlayer)) {
            // a held trade gives back to, and is delivered to, where they are now
            trades.values().forEach(offers -> offers.profiles.computeIfPresent(player,
                    (owner, on) -> on.equals(profile) ? toProfile : on));
            trades.values().forEach(offers -> offers.byOwner.computeIfPresent(player, (owner, items) -> items.stream()
                    .map(item -> which.test(item) ? item.of(toProfile, false, next) : item).toList()));
        }
        if (usesDatabase) {
            moves.add(move);
        }
        save();
        flush();
        return moved;
    }

    public List<Move> moves() {
        return List.copyOf(moves);
    }

    /** These are done in the database too. */
    public void moved(Collection<Move> done) {
        if (moves.removeAll(done)) {
            staged = true;
        }
    }

    // ---- saves

    /**
     * What a save of the player, asked for now, will settle: items it stores with them, and items it stores them
     * without. The same item can go both ways while a save is under way.
     */
    public Set<String> unsaved(UUID player) {
        UUID profile = notes.profile(player);
        return Stream.concat(handed.getOrDefault(player, List.of()).stream()
                                .filter(item -> Objects.equals(item.profile(), profile)).map(Escrow::with),
                        given(player).filter(item -> !item.saved() && Objects.equals(item.profile(), profile))
                                .map(Escrow::without))
                .collect(Collectors.toSet());
    }

    private static String with(Item item) {
        return "with " + item.id();
    }

    private static String without(Item item) {
        return "without " + item.id();
    }

    /**
     * The player's inventory was saved as {@link #unsaved} listed it when the save was asked for.
     * {@code sameProfile} is false if they changed profile since: the answer may then be about the new one, and
     * records with a note wait for it. True if that changed anything.
     */
    public boolean saved(UUID player, Set<String> asked, boolean sameProfile) {
        boolean changed = drop(player, item -> asked.contains(with(item)) && (sameProfile || !item.noted()));
        Function<List<Item>, List<Item>> confirm = items -> items.stream().map(item -> {
            if (item.saved() || !asked.contains(without(item)) || !sameProfile && item.noted()) {
                return item;
            }
            unsure.remove(item.id());
            return item.saved(next);
        }).toList();
        List<Item> mine = owed.getOrDefault(player, List.of());
        List<Item> now = confirm.apply(mine);
        if (!now.equals(mine)) {
            put(owed, player, now);
            changed = true;
        }
        for (Offers offers : trades.values()) {
            List<Item> offered = offers.byOwner.getOrDefault(player, List.of());
            now = confirm.apply(offered);
            if (!now.equals(offered)) {
                offers.byOwner.put(player, now);
                changed = true;
            }
        }
        if (changed) {
            staged = true;
            writeNote(player);
        }
        return changed;
    }

    private boolean drop(UUID player, Predicate<Item> which) {
        List<Item> mine = handed.getOrDefault(player, List.of());
        List<Item> gone = mine.stream().filter(which).toList();
        if (gone.isEmpty()) {
            return false;
        }
        gone.forEach(item -> {
            unsure.remove(item.id());
            retire(player, item);
        });
        put(handed, player, mine.stream().filter(which.negate()).toList());
        staged = true;
        return true;
    }

    /**
     * Hand-overs without a note into an inventory the player no longer carries, after a forced profile change. No
     * save of theirs tells about those any more.
     */
    public Set<String> unsavedElsewhere(UUID player) {
        UUID profile = notes.profile(player);
        return handed.getOrDefault(player, List.of()).stream()
                .filter(item -> !item.noted() && !Objects.equals(item.profile(), profile))
                .map(Escrow::with).collect(Collectors.toSet());
    }

    /** How many hand-overs to this player, on this profile, wait for a save. */
    public int unsettled(UUID player) {
        UUID profile = notes.profile(player);
        return (int) handed.getOrDefault(player, List.of()).stream()
                .filter(item -> !item.noted() || onNote(item, profile)).count();
    }

    /** Whether a hand-over without a note waits for its save, so the player must not change inventory yet. */
    public boolean isUnsettled(UUID player) {
        return handed.getOrDefault(player, List.of()).stream().anyMatch(item -> !item.noted());
    }

    /**
     * The player left and no save had these items, so they are owed again. Items with a note need no such
     * guess: the note tells when they come back.
     */
    public void oweAgain(UUID player, Set<String> asked) {
        List<Item> mine = handed.getOrDefault(player, List.of());
        List<Item> again = mine.stream().filter(item -> !item.noted() && asked.contains(with(item))).toList();
        if (!again.isEmpty()) {
            put(handed, player, mine.stream().filter(item -> !again.contains(item)).toList());
            add(owed, player, again);
            save();
        }
    }

    /**
     * The player is leaving with these items. A note tells later whether the last save came through; if not, they
     * have the inventory from before the hand-over and are still owed the item. Without a note, what they no longer
     * carry was dropped, stored or spent: it is somewhere else, and must not be owed again.
     */
    public void leaving(UUID player, List<ItemStack> carried) {
        settled.remove(player);
        noteworthy.remove(player);
        Stream.concat(handed.getOrDefault(player, List.of()).stream(), given(player).filter(item -> !item.saved()))
                .filter(Item::noted).forEach(item -> unsure.add(item.id()));
        UUID profile = notes.profile(player);
        List<Item> mine = handed.getOrDefault(player, List.of());
        if (mine.isEmpty()) {
            return;
        }
        int[] amounts = carried.stream().mapToInt(stack -> stack == null ? 0 : stack.getAmount()).toArray();
        List<Item> after = new ArrayList<>();
        for (Item item : mine) {
            if (item.noted() || !Objects.equals(item.profile(), profile)) {
                after.add(item);             // or in another profile's inventory
                continue;
            }
            int wanted = item.stack().getAmount();
            int found = 0;
            for (int i = 0; i < amounts.length && found < wanted; i++) {
                if (amounts[i] > 0 && item.stack().isSimilar(carried.get(i))) {
                    int take = Math.min(amounts[i], wanted - found);
                    amounts[i] -= take;
                    found += take;
                }
            }
            if (found == wanted) {
                after.add(item);
            } else if (found > 0) {
                after.add(item.amount(found));
            }
        }
        if (!after.equals(mine)) {
            put(handed, player, after);
            staged = true;
        }
    }

    /** The server stops, and saves everyone while stopping. {@code failing} are players whose saves went wrong. */
    public void stopping(Set<UUID> failing) {
        // nobody hears any more whether the final save went well
        Stream.concat(handed.values().stream().flatMap(List::stream), onRecord().filter(item -> !item.saved()))
                .filter(Item::noted).forEach(item -> unsure.add(item.id()));
        for (UUID player : List.copyOf(handed.keySet())) {
            // with a note the next start can tell; without one the final save is trusted
            if (failing.contains(player)) {
                oweAgain(player, handed.get(player).stream().map(Escrow::with).collect(Collectors.toSet()));
            } else {
                drop(player, item -> !item.noted());
            }
        }
    }

    // ---- the file

    /** Blocks until everything changed so far is on disk. Throws if it could not be written. */
    public void flush() {
        disk.await(disk.requested(), FLUSH_TIMEOUT_MILLIS);
    }

    /** Runs task on the main thread once write {@code seq} (or a newer one) is on disk. */
    public void whenDurable(long seq, Runnable task) {
        disk.whenDurable(seq, () -> mainThread.execute(task));
    }

    /** True when every change so far is on disk. */
    public boolean isDurable() {
        return !staged && disk.durable() >= disk.requested();
    }

    /** The newest write that is on disk. */
    public long durableSeq() {
        return disk.durable();
    }

    /** Writes the final state and stops the writer: the disable path. */
    public void close() {
        if (loaded) {
            try {
                disk.await(save(true), FLUSH_TIMEOUT_MILLIS);
            } catch (UncheckedIOException | IllegalStateException e) {
                logger.log(Level.SEVERE, "Could not write escrow.yml on shutdown; the last escrow change may be lost", e);
            }
        }
        disk.close(FLUSH_TIMEOUT_MILLIS);
    }

    // serialised here on the main thread so the snapshot is consistent; written in the background
    private long save() {
        return save(false);
    }

    /** Writes the current state again, for one that may have failed. */
    public void rewrite() {
        save();
    }

    // clean: nothing happens after it, so the next start need not doubt what it says
    private long save(boolean clean) {
        long seq = disk.submit(snapshot(clean));
        next.seq = seq;
        next = new Write();
        staged = false;
        return seq;
    }
}
