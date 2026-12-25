package com.mystipixel.royaltrade.trade;

import com.mystipixel.royalcommon.hooks.SkyblockSave;
import com.mystipixel.royaltrade.data.Escrow;
import com.mystipixel.royaltrade.data.FakeItems;
import com.mystipixel.royaltrade.data.PaymentJournal;
import com.mystipixel.royaltrade.data.SavedNotes;
import com.mystipixel.royaltrade.data.TradeLog;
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

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

/**
 * Two players with two profiles each trade, cancel, quit and change profile at random, while the escrow file and
 * the profile rows are written late, apart from each other, or not at all. The server is killed at any moment, with
 * any part of the queued writes done. Whatever happens, every item exists exactly once afterwards, on a profile
 * that had a right to it.
 */
class CrashTest {

    private static final int SLOTS = 5;

    @TempDir Path folder;

    private record Row(List<String> items, Map<String, String> notes) {
        static final Row EMPTY = new Row(List.of(), Map.of());
    }

    private record RowWrite(String key, Row row, List<CompletableFuture<Boolean>> waiting) {
    }

    private final class World implements SavedNotes {
        final Random random;
        final List<String> story = new ArrayList<>();
        final UUID[] ids = {new UUID(0, 1), new UUID(0, 2)};
        final UUID[][] profiles = {{new UUID(1, 1), new UUID(1, 2)}, {new UUID(2, 1), new UUID(2, 2)}};
        final Map<String, Set<UUID>> mayBeOn = new HashMap<>();

        // what survives a crash
        final Map<String, Row> stored = new HashMap<>();
        String file = "";

        // what doesn't
        final Deque<RowWrite> queue = new ArrayDeque<>();
        final Player[] online = new Player[2];
        final List<ItemStack>[] carried = new List[]{new ArrayList<>(), new ArrayList<>()};
        final List<Map<String, String>> notes = List.of(new HashMap<>(), new HashMap<>());
        final int[] on = {0, 0};
        final boolean[] dead = {false, false};
        final List<Runnable> scheduled = new ArrayList<>();
        FakeItems.FakeDisk disk;
        Escrow escrow;
        TradeManager trades;
        int starts;
        boolean lastFailed;

        // a RoyalSkyblock without notes
        final boolean old;

        World(long seed, boolean old) throws Exception {
            this.old = old;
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
            start();
        }

        String key(int player, int profile) {
            return player + "/" + profile;
        }

        void start() throws Exception {
            queue.clear();
            scheduled.clear();
            disk = new FakeItems.FakeDisk();
            Path data = Files.createDirectories(folder.resolve("run" + random.nextLong() + "-" + starts++));
            if (!file.isEmpty()) {
                Files.writeString(data.resolve("escrow.yml"), file);
            }
            escrow = FakeItems.escrow(data, this, disk);
            escrow.load(Set.of());
            file = disk.snapshots.getLast();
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
        }

        int index(UUID player) {
            return player.equals(ids[0]) ? 0 : 1;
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
            return !old;
        }

        @Override public String read(UUID player, String key) {
            return old || online[index(player)] == null ? null : notes.get(index(player)).getOrDefault(key, "");
        }

        @Override public boolean write(UUID player, String key, String text) {
            if (old) {
                return false;
            }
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
            queue.add(new RowWrite(key(player, on[player]), new Row(
                    carried[player].stream().map(ItemStack::toString).toList(), Map.copyOf(notes.get(player))), List.of(answer)));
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
            write.waiting().forEach(waiter -> waiter.complete(!fails));
        }

        Row latest(String key) {
            Row row = stored.getOrDefault(key, Row.EMPTY);
            for (RowWrite write : queue) {
                row = write.key().equals(key) ? write.row() : row;
            }
            return row;
        }

        void load(int player, int profile) {
            on[player] = profile;
            Row row = latest(key(player, profile));
            carried[player].clear();
            row.items().forEach(name -> carried[player].add(FakeItems.stack(name, 1)));
            notes.get(player).clear();
            notes.get(player).putAll(row.notes());
        }

        void join(int player, int profile) {
            online[player] = player(player);
            load(player, profile);
            trades.entered(online[player]);
        }

        void quit(int player) {
            cancelTrade(player);
            trades.leaving(online[player]);
            save(player);
            online[player] = null;
        }

        void changeProfile(int player) {
            cancelTrade(player);
            trades.saveUnsettled(online[player]);
            save(player);
            load(player, 1 - on[player]);
            trades.entered(online[player]);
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
            when(player.isDead()).thenAnswer(call -> dead[i]);
            PlayerInventory inventory = mock(PlayerInventory.class, withSettings().stubOnly());
            when(player.getInventory()).thenReturn(inventory);
            Inventory chest = probe();
            when(chest.getContents()).thenReturn(new ItemStack[0]);
            when(player.getEnderChest()).thenReturn(chest);
            when(inventory.getStorageContents()).thenAnswer(call -> carried[i].toArray(new ItemStack[0]));
            when(inventory.getContents()).thenAnswer(call -> carried[i].toArray(new ItemStack[0]));
            when(inventory.addItem(any(ItemStack[].class))).thenAnswer(call -> add(carried[i], call.getArguments()));
            return player;
        }

        // ---- one random thing

        void step() throws Exception {
            int player = random.nextInt(2);
            int what = random.nextInt(26);
            if (online[player] == null) {
                if (what < 13) {
                    int profile = random.nextInt(2);
                    story.add("join " + player + " on " + profile);
                    join(player, profile);
                }
                return;
            }
            TradeSession session = trades.sessionOf(online[player]);
            switch (what) {
                case 0, 1, 2, 3 -> {
                    if (session == null) {
                        if (online[1 - player] != null) {
                            story.add("open");
                            trades.open(online[0], online[1]);
                        }
                    } else if (session.editable() && !carried[player].isEmpty()) {
                        ItemStack item = carried[player].get(random.nextInt(carried[player].size()));
                        story.add("offer " + item);
                        trades.offer(session, online[player], item, offer(player, item));
                        if (random.nextInt(4) > 0) {
                            story.add("escrow lands");
                            disk.land(disk.requested());
                        }
                    }
                }
                case 4 -> {
                    if (session != null && session.editable() && carried[player].size() < SLOTS) {
                        ItemStack back = session.removeItem(session.sideOf(ids[player]), 0);
                        if (back != null) {
                            story.add("take back " + back);
                            trades.returnedTo(online[player], back.clone());
                            carried[player].add(back);
                            trades.persist(session);
                        }
                    }
                }
                case 5, 6, 7 -> {
                    if (session != null && session.editable() && !(session.a().isEmpty() && session.b().isEmpty())) {
                        if (random.nextBoolean()) {
                            settleDown();
                        }
                        List<String> toB = session.a().offered().stream().map(ItemStack::toString).toList();
                        List<String> toA = session.b().offered().stream().map(ItemStack::toString).toList();
                        session.beginSettling(1);
                        TradeManager.Failure failure = trades.commit(session);
                        story.add("commit " + failure);
                        if (failure == TradeManager.Failure.NONE) {
                            toB.forEach(name -> mayBeOn.get(name).add(profiles[1][on[1]]));
                            toA.forEach(name -> mayBeOn.get(name).add(profiles[0][on[0]]));
                        } else {
                            session.abortSettling();
                        }
                    }
                }
                case 8 -> {
                    dead[player] = random.nextInt(3) == 0;
                    story.add("cancel by " + player + (dead[player] ? ", dead" : ""));
                    cancelTrade(player);
                    dead[player] = false;
                }
                case 9 -> {
                    story.add("quit " + player);
                    quit(player);
                }
                case 10 -> {
                    story.add("change profile " + player);
                    changeProfile(player);
                }
                case 11 -> {
                    story.add("claim " + player);
                    trades.deliver(online[player]);
                }
                case 12 -> {
                    story.add("autosave " + player);
                    save(player);
                }
                case 13, 14, 18, 19 -> {
                    story.add("escrow lands");
                    disk.land(disk.durable() + 1 + random.nextInt(3));
                }
                case 15, 16, 20, 21, 22 -> {
                    // a store in trouble refuses a few saves in a row
                    boolean fails = random.nextInt(8) == 0 || old && random.nextInt(4) > 0 && lastFailed;
                    lastFailed = fails;
                    story.add("row " + (fails ? "fails" : "lands"));
                    landRow(fails);
                }
                default -> {
                    List<Runnable> due = List.copyOf(scheduled);
                    scheduled.clear();
                    due.forEach(Runnable::run);
                }
            }
        }

        TradeManager.Offer offer(int player, ItemStack item) {
            return new TradeManager.Offer() {
                @Override public boolean take() {
                    boolean there = carried[player].remove(item);
                    story.add((there ? "offered " : "gone ") + item);
                    return there;
                }
                @Override public void offered() {
                }
                @Override public void kept(boolean failed) {
                    story.add("kept " + item);
                }
            };
        }

        // the seconds a trade normally waits after both confirmed
        void settleDown() {
            for (int i = 0; i < 3; i++) {
                disk.land(disk.requested());
                while (!queue.isEmpty()) {
                    landRow(false);
                }
                List<Runnable> due = List.copyOf(scheduled);
                scheduled.clear();
                due.forEach(Runnable::run);
            }
        }

        void crash() throws Exception {
            // the disks got any further than they told us
            int escrowAt = (int) disk.durable() + random.nextInt((int) (disk.requested() - disk.durable()) + 1);
            file = disk.snapshots.get(escrowAt - 1);
            int rows = random.nextInt(queue.size() + 1);
            for (int i = 0; i < rows; i++) {
                RowWrite write = queue.poll();
                stored.put(write.key(), write.row());
            }
            story.add("CRASH, " + rows + " more rows");
            online[0] = online[1] = null;
            start();
        }

        // everyone comes back to every profile and collects what is theirs
        Map<String, List<UUID>> count() {
            Map<String, List<UUID>> found = new HashMap<>();
            for (int player = 0; player < 2; player++) {
                for (int profile = 0; profile < 2; profile++) {
                    join(player, profile);
                    // room for everything
                    List<ItemStack> held = List.copyOf(carried[player]);
                    carried[player].clear();
                    while (trades.deliver(online[player]) > 0) {
                        UUID here = profiles[player][profile];
                        carried[player].forEach(i -> found.computeIfAbsent(i.toString(), k -> new ArrayList<>()).add(here));
                        carried[player].clear();
                    }
                    UUID here = profiles[player][profile];
                    held.forEach(i -> found.computeIfAbsent(i.toString(), k -> new ArrayList<>()).add(here));
                    held.forEach(carried[player]::add);
                    online[player] = null;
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

    private void play(long seed, boolean old) throws Exception {
        World world = new World(seed, old);
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class, withSettings().stubOnly())) {
            bukkit.when(() -> Bukkit.getPlayer(any(UUID.class)))
                    .thenAnswer(call -> world.online[world.index(call.getArgument(0))]);
            bukkit.when(() -> Bukkit.createInventory(any(), anyInt())).thenAnswer(call -> probe());
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(org.bukkit.plugin.PluginManager.class));
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
            int crashes = 1 + world.random.nextInt(2);
            for (int i = 0; i < crashes; i++) {
                int steps = 10 + world.random.nextInt(90);
                for (int step = 0; step < steps; step++) {
                    world.step();
                }
                world.crash();
            }
            Map<String, List<UUID>> found = world.count();
            String told = "seed " + seed + ": " + String.join("; ", world.story);
            assertEquals(world.mayBeOn.keySet(), found.keySet(), "lost. " + told);
            found.forEach((item, where) -> {
                assertTrue(old || where.size() == 1, item + " copied. " + told);
                assertTrue(world.mayBeOn.get(item).containsAll(where), item + " on the wrong profile. " + told);
            });
            world.story.stream().map(line -> line.split(" ")[0] + (line.startsWith("commit") ? line.substring(6) : ""))
                    .forEach(line -> outcomes.merge(line, 1, Integer::sum));
        }
    }

    @Test
    void everyItemSurvivesAnyCrashExactlyOnce() throws Exception {
        Logger.getLogger("test").setLevel(Level.SEVERE);
        int games = Integer.getInteger("royaltrade.crashes", 400);
        for (long seed = 1; seed <= games; seed++) {
            play(seed, false);
        }
        // the test means nothing if the trades in it never went through
        assertTrue(outcomes.getOrDefault("commit NONE", 0) > games / 4, outcomes.toString());
        System.out.println("CrashTest " + outcomes);
    }

    /** Without notes a crash may repeat a hand-over, but nothing is ever lost. */
    @Test
    void anOlderRoyalSkyblockLosesNothing() throws Exception {
        Logger.getLogger("test").setLevel(Level.SEVERE);
        int games = Integer.getInteger("royaltrade.crashes", 400);
        for (long seed = 1; seed <= games; seed++) {
            play(seed, true);
        }
        assertTrue(outcomes.getOrDefault("commit NONE", 0) > games / 4, outcomes.toString());
    }
}
