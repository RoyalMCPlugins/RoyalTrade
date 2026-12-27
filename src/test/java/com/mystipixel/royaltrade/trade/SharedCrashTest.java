package com.mystipixel.royaltrade.trade;

import com.mystipixel.royalcommon.hooks.SkyblockSave;
import com.mystipixel.royalcommon.storage.DbExecutor;
import com.mystipixel.royalcommon.storage.TxRunner;
import com.mystipixel.royaltrade.data.Escrow;
import com.mystipixel.royaltrade.data.FakeItems;
import com.mystipixel.royaltrade.data.OwedSync;
import com.mystipixel.royaltrade.data.PaymentJournal;
import com.mystipixel.royaltrade.data.SavedNotes;
import com.mystipixel.royaltrade.data.TradeLog;
import com.mystipixel.royaltrade.data.TradeToggles;
import com.mystipixel.royaltrade.hooks.EconGuardHook;
import com.mystipixel.royaltrade.hooks.EconomyHook;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * {@link CrashTest} with two servers that share a database for what players are owed. Players also change server, are
 * removed from coops, staff switch back to files, and the database refuses work or does it without saying so.
 * Whatever happens, every item exists exactly once afterwards, on a profile that had a right to it.
 */
class SharedCrashTest {

    private static final int SLOTS = 5;

    @TempDir Path folder;

    private record Row(List<String> items, Map<String, String> notes) {
        static final Row EMPTY = new Row(List.of(), Map.of());
    }

    private record RowWrite(String key, Row row, CompletableFuture<Boolean> answer) {
    }

    private static final OwedSync.Bytes BYTES = new OwedSync.Bytes() {
        @Override public byte[] write(ItemStack stack) {
            return stack.toString().getBytes(StandardCharsets.UTF_8);
        }

        @Override public ItemStack read(byte[] stored) {
            return FakeItems.stack(new String(stored, StandardCharsets.UTF_8), 1);
        }
    };

    private final class World {
        final Random random;
        final List<String> story = new ArrayList<>();
        final UUID[] ids = {new UUID(0, 1), new UUID(0, 2)};
        final UUID[][] profiles = {{new UUID(1, 1), new UUID(1, 2)}, {new UUID(2, 1), new UUID(2, 2)}};
        final Map<String, Set<UUID>> mayBeOn = new HashMap<>();
        // owed on a profile that was deleted
        final Set<String> mayBeGone = new HashSet<>();
        final Map<String, Row> stored = new HashMap<>();
        final FlakyDatabase database = new FlakyDatabase();
        final Server[] servers = {new Server(), new Server()};
        // the server whose code runs
        Server now = servers[0];
        long clock = 1;
        // the server each player was on last
        final Server[] last = {servers[0], servers[0]};

        World(long seed) throws Exception {
            random = new Random(seed);
            for (int player = 0; player < 2; player++) {
                for (int profile = 0; profile < 2; profile++) {
                    List<String> items = new ArrayList<>();
                    for (int i = 0; i < 4; i++) {
                        String name = "p" + player + "f" + profile + "i" + i;
                        items.add(name);
                        mayBeOn.put(name, new HashSet<>(Set.of(profiles[player][profile])));
                    }
                    stored.put(key(player, profile), new Row(items, Map.of()));
                }
            }
            for (Server server : servers) {
                now = server;
                server.start();
            }
        }

        String key(int player, int profile) {
            return player + "/" + profile;
        }

        int index(UUID player) {
            return player.equals(ids[0]) ? 0 : 1;
        }

        boolean isOnline(int player) {
            return servers[0].online[player] != null || servers[1].online[player] != null;
        }

        private final class Server implements SavedNotes {
            String file = "";

            final Deque<RowWrite> queue = new ArrayDeque<>();
            final Player[] online = new Player[2];
            final List<List<ItemStack>> carried = List.of(new ArrayList<>(), new ArrayList<>());
            final List<Map<String, String>> notes = List.of(new HashMap<>(), new HashMap<>());
            final int[] on = {0, 0};
            final List<Runnable> scheduled = new ArrayList<>();
            Queue<Runnable> answers = new ConcurrentLinkedQueue<>();
            FakeItems.FakeDisk disk;
            Escrow escrow;
            TradeManager trades;
            DbExecutor db;
            OwedSync sync;
            int starts;

            void start() throws Exception {
                queue.clear();
                scheduled.clear();
                Queue<Runnable> mine = new ConcurrentLinkedQueue<>();
                answers = mine;
                disk = new FakeItems.FakeDisk();
                Path data = Files.createDirectories(folder.resolve("run" + random.nextLong() + "-" + starts++));
                if (!file.isEmpty()) {
                    Files.writeString(data.resolve("escrow.yml"), file);
                }
                escrow = FakeItems.escrow(data, this, disk, () -> clock * 10_000);
                escrow.load(Set.of());
                EconomyHook economy = mock(EconomyHook.class, withSettings().stubOnly());
                when(economy.has(any(), anyDouble())).thenReturn(true);
                EconGuardHook guard = mock(EconGuardHook.class, withSettings().stubOnly());
                when(guard.allow(any())).thenReturn(true);
                PaymentJournal journal = mock(PaymentJournal.class, withSettings().stubOnly());
                when(journal.pending()).thenReturn(Map.of());
                when(journal.attempt(any(), anyString(), any(), anyDouble(), anyBoolean(), any())).thenReturn(true);
                SkyblockSave save = mock(SkyblockSave.class, withSettings().stubOnly());
                when(save.canConfirm()).thenReturn(true);
                when(save.saveNowAsync(any())).thenAnswer(call -> save(index(call.getArgument(0))));
                trades = new TradeManager(economy, escrow, mock(TradeLog.class), guard, save, journal,
                        (task, ticks) -> scheduled.add(task), Logger.getLogger("test"));
                if (db != null) {
                    db.shutdown(java.time.Duration.ofSeconds(5));
                }
                db = new DbExecutor("test", mine::add, Logger.getLogger("test"));
                sync = new OwedSync(escrow, mock(TradeToggles.class), db, new OwedSync.Source() {
                    @Override public TxRunner open() throws SQLException {
                        return new TxRunner(database);
                    }

                    @Override public void close() {
                    }
                }, BYTES, new OwedSync.Players() {
                    @Override public Map<UUID, UUID> here() {
                        Map<UUID, UUID> here = new HashMap<>();
                        for (int i = 0; i < 2; i++) {
                            if (online[i] != null) {
                                here.put(ids[i], profile(ids[i]));
                            }
                        }
                        return here;
                    }

                    @Override public boolean away(UUID player) {
                        return trades.isGone(player);
                    }

                    @Override public void arrived(UUID player) {
                        scheduled.add(() -> {
                            if (online[index(player)] != null) {
                                trades.deliver(online[index(player)]);
                            }
                        });
                    }

                    @Override public void waitsElsewhere(UUID player) {
                    }
                }, Logger.getLogger("test"));
                file = disk.snapshots.getLast();
                disk.land(disk.requested());
            }

            // ---- the note, as RoyalSkyblock keeps it

            @Override public UUID profile(UUID player) {
                int i = index(player);
                return online[i] == null ? null : profiles[i][on[i]];
            }

            @Override public boolean hasProfiles() {
                return true;
            }

            @Override public boolean supported() {
                return true;
            }

            @Override public String read(UUID player, String key) {
                return online[index(player)] == null ? null : notes.get(index(player)).getOrDefault(key, "");
            }

            @Override public boolean write(UUID player, String key, String text) {
                if (text.isEmpty()) {
                    notes.get(index(player)).remove(key);
                } else {
                    notes.get(index(player)).put(key, text);
                }
                return true;
            }

            // ---- saves

            CompletableFuture<Boolean> save(int player) {
                if (online[player] == null) {
                    return CompletableFuture.completedFuture(false);
                }
                CompletableFuture<Boolean> answer = new CompletableFuture<>();
                queue.add(new RowWrite(key(player, on[player]), new Row(carried.get(player).stream()
                        .map(ItemStack::toString).filter(name -> !name.equals("dirt")).toList(), Map.copyOf(notes.get(player))), answer));
                return answer;
            }

            void landRow(boolean fails) {
                RowWrite write = queue.poll();
                if (write == null) {
                    return;
                }
                if (!fails) {
                    stored.put(write.key(), write.row());
                }
                write.answer().complete(!fails);
            }

            void landRows() {
                while (!queue.isEmpty()) {
                    landRow(false);
                }
            }

            void load(int player, int profile) {
                on[player] = profile;
                Row row = stored.getOrDefault(key(player, profile), Row.EMPTY);
                for (RowWrite write : queue) {
                    row = write.key().equals(key(player, profile)) ? write.row() : row;
                }
                carried.get(player).clear();
                row.items().forEach(name -> carried.get(player).add(FakeItems.stack(name, 1)));
                notes.get(player).clear();
                notes.get(player).putAll(row.notes());
            }

            void join(int player, int profile) {
                online[player] = player(player);
                load(player, profile);
                trades.entered(online[player]);
                sync.sync();
            }

            void quit(int player) {
                cancelTrade(player);
                trades.leaving(online[player]);
                save(player);
                online[player] = null;
                scheduled.add(sync::sync);
            }

            void changeProfile(int player) {
                cancelTrade(player);
                trades.saveUnsettled(online[player]);
                save(player);
                load(player, 1 - on[player]);
                trades.entered(online[player]);
                sync.sync();
            }

            void cancelTrade(int player) {
                TradeSession session = trades.sessionOf(online[player]);
                if (session != null) {
                    trades.cancel(session);
                }
            }

            Player player(int i) {
                Player player = mock(Player.class, withSettings().stubOnly());
                when(player.getUniqueId()).thenReturn(ids[i]);
                when(player.getName()).thenReturn("p" + i);
                when(player.isOnline()).thenAnswer(call -> online[i] == player);
                PlayerInventory inventory = mock(PlayerInventory.class, withSettings().stubOnly());
                when(player.getInventory()).thenReturn(inventory);
                Inventory chest = probe();
                when(chest.getContents()).thenReturn(new ItemStack[0]);
                when(player.getEnderChest()).thenReturn(chest);
                when(inventory.getStorageContents()).thenAnswer(call -> carried.get(i).toArray(new ItemStack[0]));
                when(inventory.getContents()).thenAnswer(call -> carried.get(i).toArray(new ItemStack[0]));
                when(inventory.addItem(any(ItemStack[].class))).thenAnswer(call -> add(carried.get(i), call.getArguments()));
                return player;
            }

            void scheduled() {
                List<Runnable> due = List.copyOf(scheduled);
                scheduled.clear();
                due.forEach(Runnable::run);
            }

            // the database thread is done with everything it was given
            void idle() throws Exception {
                db.submit("idle", () -> null).get();
            }

            void answers() throws Exception {
                idle();
                for (int due = answers.size(); due > 0; due--) {
                    answers.remove().run();
                }
            }

            // time passes and nothing goes wrong
            void settleDown() throws Exception {
                Server before = now;
                now = this;
                for (int i = 0; i < 12; i++) {
                    disk.land(disk.requested());
                    landRows();
                    scheduled();
                    answers();
                }
                now = before;
            }

            TradeManager.Offer offer(int player, ItemStack item) {
                return new TradeManager.Offer() {
                    @Override public boolean take() {
                        return carried.get(player).remove(item);
                    }

                    @Override public void offered() {
                    }

                    @Override public void kept(boolean failed) {
                    }
                };
            }

            void crash() throws Exception {
                idle();
                int escrowAt = (int) disk.durable() + random.nextInt((int) (disk.requested() - disk.durable()) + 1);
                file = disk.snapshots.get(escrowAt - 1);
                int rows = random.nextInt(queue.size() + 1);
                for (int i = 0; i < rows; i++) {
                    RowWrite write = queue.poll();
                    stored.put(write.key(), write.row());
                }
                online[0] = online[1] = null;
                start();
            }

            // as onDisable does it. RoyalSkyblock saves everybody after that
            void stop() throws Exception {
                trades.active().forEach(trades::cancel);
                trades.close();
                sync.close();
                escrow.close();
                for (int i = 0; i < 2; i++) {
                    if (online[i] != null) {
                        save(i);
                    }
                }
                landRows();
                file = disk.snapshots.getLast();
                online[0] = online[1] = null;
                start();
            }

            String name() {
                return this == servers[0] ? "A" : "B";
            }
        }

        // ---- one random thing

        void step() throws Exception {
            clock++;
            now = servers[random.nextInt(2)];
            int player = random.nextInt(2);
            int what = random.nextInt(34);
            if (what > 19 && random.nextInt(5) > 0) {            // mostly where somebody is
                for (Server each : servers) {
                    now = each.online[0] != null || each.online[1] != null ? each : now;
                }
            }
            Server server = now;
            String who = server.name() + " " + player;
            switch (what) {                         // what needs nobody
                case 0, 1, 2, 3 -> {
                    story.add(server.name() + " escrow lands");
                    server.disk.land(server.disk.durable() + 1 + random.nextInt(3));
                    return;
                }
                case 4, 5, 6, 7 -> {
                    boolean fails = random.nextInt(8) == 0;
                    story.add(server.name() + " row " + (fails ? "fails" : "lands"));
                    server.landRow(fails);
                    return;
                }
                case 8 -> {
                    if (random.nextInt(3) == 0) {
                        story.add(server.name() + " some time passes");
                        server.settleDown();
                    }
                    return;
                }
                case 9, 10, 11, 12, 13 -> {
                    server.scheduled();
                    server.answers();
                    return;
                }
                case 14, 15 -> {
                    story.add(server.name() + " tick");
                    server.sync.tick();
                    server.idle();
                    return;
                }
                case 16 -> {
                    database.trouble(random.nextInt(4), random.nextBoolean());
                    story.add("database trouble " + database);
                    return;
                }
                case 17 -> {
                    if (random.nextInt(40) == 0) {
                        story.add(server.name() + " storage export");
                        server.sync.takeOut(done -> story.add("exported " + done));
                    }
                    return;
                }
                case 18 -> {
                    changeHands(player);
                    return;
                }
                case 19 -> {
                    if (random.nextInt(8) == 0) {
                        story.add(server.name() + " CRASH");
                        server.crash();
                    } else if (random.nextInt(6) == 0) {
                        story.add(server.name() + " STOP");
                        server.stop();
                    }
                    return;
                }
                default -> {
                }
            }
            if (server.online[player] == null) {
                if (!isOnline(player) && random.nextInt(8) == 0) {
                    int profile = random.nextInt(2);
                    if (last[player] != server) {
                        // a network waits for the server they came from
                        now = last[player];
                        last[player].landRows();
                        now = server;
                        last[player] = server;
                    }
                    story.add(who + " joins on " + profile);
                    server.join(player, profile);
                }
                return;
            }
            Player here = server.online[player];
            TradeSession session = server.trades.sessionOf(here);
            switch (what) {
                case 20, 21, 22, 23, 32 -> {
                    if (session == null) {
                        if (server.online[1 - player] != null) {
                            story.add("open");
                            server.trades.open(server.online[0], server.online[1]);
                        }
                    }
                    offerSome(player);
                }
                case 24, 25 -> {
                    if (session != null && session.editable() && !(session.a().isEmpty() && session.b().isEmpty())) {
                        if (random.nextInt(3) > 0) {
                            server.settleDown();
                        }
                        List<String> toB = session.a().offered().stream().map(ItemStack::toString).toList();
                        List<String> toA = session.b().offered().stream().map(ItemStack::toString).toList();
                        session.beginSettling(1);
                        TradeManager.Failure failure = server.trades.commit(session);
                        story.add("commit " + failure);
                        if (failure == TradeManager.Failure.NONE) {
                            toB.forEach(name -> mayBeOn.get(name).add(profiles[1][server.on[1]]));
                            toA.forEach(name -> mayBeOn.get(name).add(profiles[0][server.on[0]]));
                        } else {
                            session.abortSettling();
                        }
                    }
                }
                case 26, 27 -> {
                    // what they pick up meanwhile keeps the offer from fitting, so it ends up owed
                    if (session == null) {
                        return;
                    }
                    offerSome(player);
                    if (random.nextBoolean()) {
                        server.settleDown();
                    }
                    boolean full = random.nextInt(4) > 0;
                    story.add(who + " cancels" + (full ? ", full" : ""));
                    List<ItemStack> carried = server.carried.get(player);
                    ItemStack[] filler = new ItemStack[full ? Math.max(0, SLOTS - carried.size()) : 0];
                    Arrays.setAll(filler, i -> FakeItems.stack("dirt", 1));
                    carried.addAll(List.of(filler));
                    server.cancelTrade(player);
                    carried.removeAll(List.of(filler));
                    if (random.nextBoolean()) {
                        boolean quiet = random.nextBoolean();
                        story.add(who + " quits" + (quiet ? ", some time passes" : ""));
                        server.quit(player);
                        if (quiet) {
                            server.settleDown();
                        }
                    }
                }
                case 28 -> {
                    story.add(who + " quits");
                    server.quit(player);
                }
                case 30 -> {
                    story.add(who + " changes profile");
                    server.changeProfile(player);
                }
                case 29, 31 -> {
                    story.add(who + " claims");
                    server.trades.deliver(here);
                    server.sync.sync();
                }
                default -> {
                    story.add(who + " autosave");
                    server.save(player);
                }
            }
        }

        private void offerSome(int player) {
            Server server = now;
            TradeSession session = server.trades.sessionOf(server.online[player]);
            for (int i = 0; session != null && i < 1 + random.nextInt(3); i++) {
                if (!session.editable() || server.carried.get(player).isEmpty()) {
                    break;
                }
                List<ItemStack> carried = server.carried.get(player);
                ItemStack item = carried.get(random.nextInt(carried.size()));
                story.add(server.name() + " " + player + " offers " + item);
                server.trades.offer(session, server.online[player], item, server.offer(player, item));
                server.disk.land(server.disk.requested());
                if (random.nextBoolean()) {
                    server.scheduled();          // the next write is allowed again
                    server.disk.land(server.disk.requested());
                }
            }
        }

        // The profile a player is not on goes to someone else or is deleted. RoyalSkyblock moves its inventory itself
        // and saves that at once.
        void changeHands(int player) throws Exception {
            if (random.nextInt(3) > 0) {
                return;
            }
            Server server = now;
            if (server.online[player] == null) {
                return;
            }
            int from = 1 - server.on[player];
            for (Server each : servers) {
                now = each;
                each.landRows();
            }
            now = server;
            UUID old = profiles[player][from];
            int how = random.nextInt(3);
            int toPlayer = how == 1 ? 1 - player : player;
            UUID to = how == 0 ? null : profiles[toPlayer][how == 1 ? random.nextInt(2) : 1 - from];
            story.add("owed to " + player + " on " + from + (to == null ? " is deleted" : " goes to " + to));
            mayBeOn.forEach((item, where) -> {
                if (where.contains(old)) {
                    if (to == null) {
                        mayBeGone.add(item);
                    } else {
                        where.add(to);
                    }
                }
            });
            server.escrow.changeHands(ids[player], old, to == null ? null : ids[toPlayer], to);
            server.sync.sync();
        }

        // everyone comes to every server on every profile and collects what is theirs
        Map<String, List<UUID>> count() throws Exception {
            database.trouble(0, false);
            clock++;
            Map<String, List<UUID>> found = new HashMap<>();
            for (Server server : servers) {
                now = server;
                for (int player = 0; player < 2; player++) {
                    if (server.online[player] != null) {
                        server.quit(player);
                    }
                }
            }
            for (int round = 0; round < 3; round++) {
                for (Server server : servers) {
                    for (int player = 0; player < 2; player++) {
                        for (int profile = 0; profile < 2; profile++) {
                            clock++;
                            for (Server each : servers) {
                                now = each;
                                each.sync.tick();
                                each.settleDown();
                            }
                            now = server;
                            server.join(player, profile);
                            List<ItemStack> carried = server.carried.get(player);
                            List<ItemStack> held = List.copyOf(carried);
                            carried.clear();
                            UUID here = profiles[player][profile];
                            for (int i = 0; i < 3; i++) {
                                server.settleDown();
                                server.trades.deliver(server.online[player]);
                                carried.forEach(item -> found.computeIfAbsent(item.toString(), k -> new ArrayList<>())
                                        .add(here));
                                carried.clear();
                            }
                            carried.addAll(held);
                            server.quit(player);
                        }
                    }
                }
            }
            for (Server server : servers) {
                now = server;
                server.settleDown();
            }
            for (int player = 0; player < 2; player++) {
                for (int profile = 0; profile < 2; profile++) {
                    UUID here = profiles[player][profile];
                    stored.get(key(player, profile)).items()
                            .forEach(item -> found.computeIfAbsent(item, k -> new ArrayList<>()).add(here));
                }
            }
            return found;
        }
    }

    private static HashMap<Integer, ItemStack> add(List<ItemStack> to, Object[] items) {
        HashMap<Integer, ItemStack> left = new HashMap<>();
        for (int i = 0; i < items.length; i++) {
            if (to.size() < SLOTS) {
                to.add((ItemStack) items[i]);
            } else {
                left.put(i, (ItemStack) items[i]);
            }
        }
        return left;
    }

    private static Inventory probe() {
        List<ItemStack> contents = new ArrayList<>();
        Inventory probe = mock(Inventory.class, withSettings().stubOnly());
        doAnswer(call -> contents.addAll(Arrays.asList((ItemStack[]) call.getRawArguments()[0])))
                .when(probe).setContents(any());
        when(probe.addItem(any(ItemStack[].class))).thenAnswer(call -> add(contents, call.getArguments()));
        return probe;
    }

    private final Map<String, Integer> outcomes = new HashMap<>();

    private void play(long seed) throws Exception {
        World world = new World(seed);
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class, withSettings().stubOnly())) {
            bukkit.when(() -> Bukkit.getPlayer(any(UUID.class)))
                    .thenAnswer(call -> world.now.online[world.index(call.getArgument(0))]);
            bukkit.when(() -> Bukkit.createInventory(any(), anyInt())).thenAnswer(call -> probe());
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(org.bukkit.plugin.PluginManager.class));
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            int steps = 100 + world.random.nextInt(900);
            for (int step = 0; step < steps; step++) {
                world.step();
            }
            for (World.Server server : world.servers) {
                world.now = server;
                server.crash();
            }
            Map<String, List<UUID>> found = world.count();
            String told = "seed " + seed + ": " + String.join("; ", world.story);
            Set<String> expected = new HashSet<>(world.mayBeOn.keySet());
            expected.removeIf(item -> world.mayBeGone.contains(item) && !found.containsKey(item));
            assertEquals(expected, found.keySet(), "lost. " + told);
            found.forEach((item, where) -> {
                assertEquals(1, where.size(), item + " copied. " + told);
                assertTrue(world.mayBeOn.get(item).containsAll(where), item + " on the wrong profile, " + where + " instead of " + world.mayBeOn.get(item) + ". " + told);
            });
            outcomes.merge("rows", world.database.sent(), Integer::sum);
            world.story.stream().map(line -> line.replaceAll("^[AB] ([01] )?", "").split(" ")[0]
                            + (line.startsWith("commit") ? line.substring(6) : ""))
                    .forEach(line -> outcomes.merge(line, 1, Integer::sum));
        } finally {
            for (World.Server server : world.servers) {
                server.db.shutdown(java.time.Duration.ofSeconds(5));
            }
            world.database.close();
        }
    }

    @Test
    void everyItemSurvivesOnTwoServersExactlyOnce() throws Exception {
        Logger.getLogger("test").setLevel(Level.OFF);
        int games = Integer.getInteger("royaltrade.crashes", 300);
        long first = Long.getLong("royaltrade.seed", 1);
        for (long seed = first; seed < first + games; seed++) {
            play(seed);
        }
        System.out.println("SharedCrashTest " + outcomes);
        // the test means nothing if nothing went through the database
        assertTrue(outcomes.getOrDefault("rows", 0) > games, outcomes.toString());
        assertTrue(outcomes.getOrDefault("commit NONE", 0) > games / 4, outcomes.toString());
    }
}
