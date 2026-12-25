package com.mystipixel.royaltrade.command;

import com.mystipixel.royaltrade.RoyalTradePlugin;
import com.mystipixel.royaltrade.data.Escrow;
import com.mystipixel.royaltrade.data.TradeHistory;
import com.mystipixel.royaltrade.data.TradeLog;
import com.mystipixel.royaltrade.trade.TradeListener;
import com.mystipixel.royaltrade.trade.TradeManager;
import com.mystipixel.royaltrade.util.Text;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.logging.Level;
import java.util.stream.Stream;

/** {@code /trade admin ...}, {@code /trade log} and {@code /trade view}. */
final class StaffCommand {

    static final String ADMIN = "royaltrade.admin";
    static final String LOG = "royaltrade.log";

    private static final int PAGE = 8;
    private static final long CONFIRM_MILLIS = 30_000L;
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT).withZone(ZoneId.systemDefault());

    private record Asked(UUID receipt, Escrow.Held how, long at) {
    }

    private final RoyalTradePlugin plugin;
    // resolving can't be undone, so it takes the same command twice
    private final Map<String, Asked> asked = new HashMap<>();

    StaffCommand(RoyalTradePlugin plugin) {
        this.plugin = plugin;
    }

    /** False when this isn't a staff command for {@code sender}, so the words may be a player's name. */
    boolean run(CommandSender sender, String[] args) {
        String word = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        if (word.equals("admin") && sender.hasPermission(ADMIN)) {
            admin(sender, args);
            return true;
        }
        if (args.length < 2 || !sender.hasPermission(LOG)) {
            return false;
        }
        if (word.equals("log")) {
            list(sender, args[1], args.length > 2 ? args[2] : "1");
            return true;
        }
        if (word.equals("view")) {
            view(sender, args[1]);
            return true;
        }
        return false;
    }

    private void admin(CommandSender sender, String[] args) {
        String action = args.length < 2 ? "" : args[1].toLowerCase(Locale.ROOT);
        if (action.equals("holds")) {
            holds(sender);
        } else if (action.equals("owed")) {
            owed(sender);
        } else if (action.equals("release") && args.length == 3) {
            release(sender, args[2]);
        } else if (action.equals("hold") && args.length == 3) {
            Map.Entry<UUID, Properties> hold = find(sender, args[2]);
            if (hold != null) {
                describe(sender, hold.getKey(), hold.getValue());
            }
        } else if (action.equals("resolve") && args.length >= 5 && how(args[3]) != null) {
            resolve(sender, args[2], how(args[3]), String.join(" ", Arrays.copyOfRange(args, 4, args.length)));
        } else {
            plugin.messages().send(sender, "admin-usage");
        }
    }

    private static Escrow.Held how(String word) {
        return Arrays.stream(Escrow.Held.values()).filter(held -> held.name().equalsIgnoreCase(word))
                .findFirst().orElse(null);
    }

    private void holds(CommandSender sender) {
        Map<UUID, Properties> holds = plugin.trades().holds();
        if (holds.isEmpty()) {
            plugin.messages().send(sender, "holds-none");
            return;
        }
        plugin.messages().send(sender, "holds-title", Map.of("count", String.valueOf(holds.size())));
        holds.forEach((id, receipt) -> plugin.messages().send(sender, "holds-entry", Map.of("id", shortId(id),
                "first", nameOf(receipt.getProperty("owner")), "second", nameOf(receipt.getProperty("other")))));
    }

    private void owed(CommandSender sender) {
        Map<UUID, Integer> owed = plugin.escrow().outstanding();
        if (owed.isEmpty()) {
            plugin.messages().send(sender, "owed-none");
            return;
        }
        owed.forEach((id, stacks) -> plugin.messages().send(sender, "owed-entry",
                Map.of("player", nameOf(id.toString()), "count", String.valueOf(stacks))));
    }

    // for a player whose profile is gone
    private void release(CommandSender sender, String name) {
        Player online = Bukkit.getPlayerExact(name);
        OfflinePlayer known = online != null ? online : Bukkit.getOfflinePlayerIfCached(name);
        if (known == null || plugin.escrow().waitingElsewhere(known.getUniqueId()).isEmpty()) {
            plugin.messages().send(sender, "release-none", Map.of("player", name));
            return;
        }
        plugin.profiles().names(known.getUniqueId()).thenAccept(profiles ->
                plugin.onMainThread(() -> release(sender, name, known.getUniqueId(), profiles.keySet())));
    }

    private void release(CommandSender sender, String name, UUID id, Set<UUID> profiles) {
        // empty also when they could not be read
        int freed = profiles.isEmpty() ? 0 : plugin.escrow().freeFromProfile(id, profiles);
        plugin.messages().send(sender, freed == 0 ? "release-kept" : "released",
                Map.of("player", name, "count", String.valueOf(freed)));
        if (freed > 0) {
            plugin.getLogger().info(sender.getName() + " let " + name + " collect " + freed
                    + " stack(s) of trade items on any profile.");
            Player online = Bukkit.getPlayer(id);
            if (online != null) {
                TradeListener.deliverOwed(plugin, online, false);
            }
        }
    }

    private void describe(CommandSender sender, UUID id, Properties receipt) {
        plugin.messages().send(sender, "hold-title", Map.of("id", id.toString(),
                "first", nameOf(receipt.getProperty("owner")), "second", nameOf(receipt.getProperty("other"))));
        for (String key : new TreeSet<>(receipt.stringPropertyNames())) {
            if (!key.startsWith("leg.") || !key.endsWith(".status")) {
                continue;
            }
            String base = key.substring(0, key.length() - "status".length());
            plugin.messages().send(sender, Boolean.parseBoolean(receipt.getProperty(base + "credit"))
                            ? "hold-paid" : "hold-taken",
                    Map.of("step", base.substring("leg.".length(), base.length() - 1),
                            "player", nameOf(receipt.getProperty(base + "account")),
                            "amount", plugin.economy().format(Double.parseDouble(receipt.getProperty(base + "amount"))),
                            "status", receipt.getProperty(key)));
        }
        Map<UUID, List<ItemStack>> items = plugin.escrow().held(TradeManager.sessionOf(receipt));
        if (items.isEmpty()) {
            plugin.messages().send(sender, "hold-no-items");
        }
        items.forEach((owner, stacks) -> plugin.messages().send(sender, "hold-items",
                Map.of("player", nameOf(owner.toString()), "items", TradeLog.describe(stacks))));
        if (receipt.getProperty("delivery") != null) {
            plugin.messages().send(sender, "hold-delivery");
        }
    }

    private void resolve(CommandSender sender, String typed, Escrow.Held how, String note) {
        Map.Entry<UUID, Properties> hold = find(sender, typed);
        if (hold == null) {
            return;
        }
        UUID id = hold.getKey();
        long now = System.currentTimeMillis();
        Asked before = asked.remove(sender.getName());
        if (before == null || !before.receipt().equals(id) || before.how() != how || now - before.at() > CONFIRM_MILLIS) {
            asked.put(sender.getName(), new Asked(id, how, now));
            describe(sender, id, hold.getValue());
            plugin.messages().send(sender, switch (how) {
                case RETURN -> "resolve-confirm-return";
                case DELIVER -> "resolve-confirm-deliver";
                case DISCARD -> "resolve-confirm-discard";
            });
            return;
        }
        try {
            plugin.trades().resolve(id, how, sender.getName(), note);
        } catch (RuntimeException e) {
            plugin.getLogger().log(Level.SEVERE, "Could not resolve held trade " + id, e);
            plugin.messages().send(sender, "resolve-failed");
            return;
        }
        plugin.messages().send(sender, "resolved", Map.of("id", shortId(id)));
        for (String party : List.of("owner", "other")) {
            Player player = Bukkit.getPlayer(UUID.fromString(hold.getValue().getProperty(party)));
            if (player != null) {
                plugin.messages().send(player, "hold-over");
                TradeListener.deliverOwed(plugin, player, false);
            }
        }
    }

    private Map.Entry<UUID, Properties> find(CommandSender sender, String typed) {
        List<Map.Entry<UUID, Properties>> matches = plugin.trades().holds().entrySet().stream()
                .filter(hold -> hold.getKey().toString().startsWith(typed.toLowerCase(Locale.ROOT))).toList();
        if (matches.size() != 1) {
            plugin.messages().send(sender, "hold-unknown", Map.of("id", typed));
            return null;
        }
        return matches.getFirst();
    }

    private void list(CommandSender sender, String name, String typedPage) {
        TradeHistory history = history(sender);
        if (history == null) {
            return;
        }
        int page;
        try {
            page = Math.clamp(Integer.parseInt(typedPage), 1, 100_000);
        } catch (NumberFormatException e) {
            page = 1;
        }
        int shown = page;
        Player online = Bukkit.getPlayerExact(name);
        OfflinePlayer known = online != null ? online : Bukkit.getOfflinePlayerIfCached(name);
        // one more than a page, to know whether there is a next one
        history.of(known == null ? null : known.getUniqueId(), name, (page - 1) * PAGE, PAGE + 1)
                .whenComplete((trades, error) -> plugin.onMainThread(() -> {
                    if (error != null) {
                        plugin.messages().send(sender, "history-failed");
                        return;
                    }
                    if (trades.isEmpty()) {
                        plugin.messages().send(sender, "history-none", Map.of("player", name));
                        return;
                    }
                    plugin.messages().send(sender, "history-list",
                            Map.of("player", name, "page", String.valueOf(shown)));
                    trades.stream().limit(PAGE).forEach(trade -> plugin.messages().send(sender, "history-entry",
                            Map.of("time", TIME.format(Instant.ofEpochMilli(trade.at())), "id", shortId(trade.id()),
                                    "first", trade.nameA(), "second", trade.nameB(),
                                    "first_coins", plugin.economy().format(trade.coinsA()),
                                    "second_coins", plugin.economy().format(trade.coinsB())),
                            button("history-open", "/trade view " + trade.id())));
                    if (trades.size() > PAGE) {
                        plugin.messages().send(sender, "history-more", Map.of(),
                                button("history-next", "/trade log " + name + " " + (shown + 1)));
                    }
                }));
    }

    private Component button(String key, String command) {
        String text = plugin.messages().raw(key);
        return text.isEmpty() ? null : Text.chat(text).clickEvent(ClickEvent.runCommand(command));
    }

    private void view(CommandSender sender, String id) {
        TradeHistory history = history(sender);
        if (history == null) {
            return;
        }
        if (!(sender instanceof Player viewer)) {
            plugin.messages().send(sender, "history-in-game");
            return;
        }
        if (!id.matches("[0-9a-fA-F-]{8,36}")) {
            plugin.messages().send(sender, "history-unknown", Map.of("id", id));
            return;
        }
        history.find(id.toLowerCase(Locale.ROOT)).whenComplete((trade, error) -> plugin.onMainThread(() -> {
            if (error != null) {
                plugin.messages().send(sender, "history-failed");
            } else if (trade == null) {
                plugin.messages().send(sender, "history-unknown", Map.of("id", id));
            } else if (viewer.isOnline() && !viewer.isDead() && plugin.trades().sessionOf(viewer) == null) {
                try {
                    plugin.historyView().open(viewer, trade, plugin.economy().format(trade.entry().coinsA()),
                            plugin.economy().format(trade.entry().coinsB()));
                } catch (RuntimeException e) {
                    plugin.getLogger().log(Level.WARNING, "Could not read the items of trade " + trade.entry().id(), e);
                    plugin.messages().send(sender, "history-failed");
                }
            }
        }));
    }

    private TradeHistory history(CommandSender sender) {
        if (plugin.history() == null) {
            plugin.messages().send(sender, "history-off");
        }
        return plugin.history();
    }

    List<String> complete(CommandSender sender, String[] args) {
        boolean admin = sender.hasPermission(ADMIN);
        String first = args[0].toLowerCase(Locale.ROOT);
        Stream<String> options = Stream.of();
        if (args.length == 1) {
            options = Stream.concat(admin ? Stream.of("admin", "reload") : Stream.of(),
                    plugin.history() != null && sender.hasPermission(LOG) ? Stream.of("log", "view") : Stream.of());
        } else if (admin && first.equals("admin")) {
            boolean one = args[1].equalsIgnoreCase("hold") || args[1].equalsIgnoreCase("resolve");
            if (args.length == 2) {
                options = Stream.of("holds", "hold", "resolve", "owed", "release");
            } else if (args.length == 3 && args[1].equalsIgnoreCase("release")) {
                options = plugin.escrow().outstanding().keySet().stream().map(id -> nameOf(id.toString()));
            } else if (args.length == 3 && one && plugin.trades().hasHolds()) {
                options = plugin.trades().holds().keySet().stream().map(StaffCommand::shortId);
            } else if (args.length == 4 && args[1].equalsIgnoreCase("resolve")) {
                options = Arrays.stream(Escrow.Held.values()).map(held -> held.name().toLowerCase(Locale.ROOT));
            }
        } else if (args.length == 2 && first.equals("log") && sender.hasPermission(LOG)) {
            options = Bukkit.getOnlinePlayers().stream()
                    .filter(player -> !(sender instanceof Player viewer) || viewer.canSee(player)).map(Player::getName);
        }
        String typed = args[args.length - 1].toLowerCase(Locale.ROOT);
        return options.filter(option -> option.toLowerCase(Locale.ROOT).startsWith(typed)).toList();
    }

    private static String shortId(UUID id) {
        return id.toString().substring(0, 8);
    }

    private static String nameOf(String uuid) {
        String name = Bukkit.getOfflinePlayer(UUID.fromString(uuid)).getName();
        return name == null ? uuid : name;
    }
}
