package com.mystipixel.royaltrade;

import com.mystipixel.royalcommon.config.MissingKeys;
import com.mystipixel.royalcommon.config.BadYamlException;
import com.mystipixel.royalcommon.config.ConfigFile;
import com.mystipixel.royalcommon.hooks.SkyblockSave;
import com.mystipixel.royalcommon.profile.ProfileKey;
import com.mystipixel.royalcommon.profile.ProfileRows;
import com.mystipixel.royalcommon.storage.Database;
import com.mystipixel.royalcommon.storage.DatabaseSettings;
import com.mystipixel.royalcommon.storage.DbExecutor;
import com.mystipixel.royalcommon.storage.MainQueue;
import com.mystipixel.royalcommon.storage.MainThread;
import com.mystipixel.royalcommon.storage.TxRunner;
import com.mystipixel.royalcommon.util.Startup;
import com.mystipixel.royaltrade.command.TradeCommand;
import com.mystipixel.royaltrade.config.TradeRules;
import com.mystipixel.royaltrade.data.Escrow;
import com.mystipixel.royaltrade.data.OwedSync;
import com.mystipixel.royaltrade.data.TradeHistory;
import com.mystipixel.royaltrade.data.TradeLog;
import com.mystipixel.royaltrade.gui.HistoryView;
import com.mystipixel.royaltrade.gui.TextInput;
import com.mystipixel.royaltrade.gui.TradeGui;
import com.mystipixel.royaltrade.gui.TradeMenu;
import com.mystipixel.royaltrade.hooks.BazaarPrices;
import com.mystipixel.royaltrade.hooks.EconGuardHook;
import com.mystipixel.royaltrade.hooks.EconomyHook;
import com.mystipixel.royaltrade.hooks.SkyblockProfiles;
import com.mystipixel.royaltrade.hooks.TradePlaceholders;
import com.mystipixel.royaltrade.message.MessageManager;
import com.mystipixel.royaltrade.trade.TradeListener;
import com.mystipixel.royaltrade.trade.TradeManager;
import com.mystipixel.royaltrade.trade.TradeSession;
import org.bstats.bukkit.Metrics;
import org.bstats.charts.SimplePie;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.IOException;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Player-to-player trading. See {@link TradeSession} for the rules and {@link TradeManager#commit}
 * for the transfer.
 */
public final class RoyalTradePlugin extends JavaPlugin {

    // names this plugin's bStats project, so it is fixed rather than configurable
    private static final int BSTATS_PLUGIN_ID = 33890;

    /** For console lines: the docs folder isn't part of the jar. */
    public static final String PAYMENT_RECOVERY_GUIDE =
            "https://github.com/RoyalMCPlugins/RoyalTrade/blob/main/docs/payment-recovery.md";

    private static final long SYNC_TICKS = 200L;

    // how much longer than the settle time a trade waits for its items to be saved; normally none
    private static final long SAVE_WAIT_MILLIS = 10_000L;

    private ConfigFile config;
    private ConfigFile messagesFile;
    private ConfigFile menuFile;
    private MessageManager messages;
    private EconomyHook economy;
    private EconGuardHook econGuard;
    private SkyblockProfiles profiles;
    private Escrow escrow;
    private com.mystipixel.royaltrade.data.PaymentJournal payments;
    private TradeLog log;
    private TradeManager trades;
    private TradeGui gui;
    private TextInput textInput;

    private com.mystipixel.royaltrade.data.TradeToggles toggles;
    private com.mystipixel.royaltrade.config.BlockedItems blockedItems;

    private long settleMillis;
    private long confirmDelayMillis;
    private long requestExpiryMillis;
    private long requestCooldownMillis;
    private double maxDistance;
    private boolean sameWorldOnly;
    private double minPlaytimeHours;
    private TradeRules rules;
    // read by the log's writer thread
    private volatile boolean monthlyLog;
    private TradeHistory history;
    // null while waiting items are kept in files only
    private OwedSync sync;
    private HistoryView historyView;

    @Override
    public void onEnable() {
        config = ConfigFile.of(this, "config.yml").build();
        messagesFile = ConfigFile.of(this, "messages.yml").build();
        menuFile = ConfigFile.of(this, "gui/trade.yml").build();
        try {
            config.load();
            MissingKeys.in(config).applyAndLog();
        } catch (BadYamlException e) {
            // the shipped values would drop the owner's blocked items and limits
            Startup.fail(this, "Could not start", e);
            return;
        }
        loadText(messagesFile);
        loadText(menuFile);
        readConfig();

        messages = new MessageManager(messagesFile);
        economy = new EconomyHook(this);
        profiles = new SkyblockProfiles(this);
        escrow = new Escrow(getDataFolder(), getLogger(), task -> {
            if (isEnabled()) {
                getServer().getScheduler().runTask(this, task);
            }
        }, profiles);
        log = new TradeLog(getDataFolder(), () -> monthlyLog, getLogger());
        toggles = new com.mystipixel.royaltrade.data.TradeToggles(getDataFolder(), getLogger());

        int recovered;
        try {
            payments = new com.mystipixel.royaltrade.data.PaymentJournal(getDataFolder().toPath().resolve("payments"), getLogger());
            java.util.Set<java.util.UUID> heldSessions = new java.util.HashSet<>();
            for (var record : payments.pending().values()) {
                String reason = record.getProperty("reason");
                if (!reason.startsWith("trade:")) throw new IllegalStateException("Invalid trade receipt reason");
                heldSessions.add(java.util.UUID.fromString(reason.substring("trade:".length())));
            }
            recovered = escrow.load(heldSessions);
            if (!heldSessions.isEmpty()) getLogger().severe(heldSessions.size()
                    + " trade(s) held for payment reconciliation. What to do: " + PAYMENT_RECOVERY_GUIDE);
        } catch (RuntimeException e) {
            getLogger().log(java.util.logging.Level.SEVERE, "Cannot load payment/escrow state safely; disabling", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        if (recovered > 0) {
            getLogger().warning(recovered + " player(s) had items escrowed when the server last "
                    + "stopped. What is not in their saved inventory is returned on their next join.");
        }

        econGuard = new EconGuardHook(getLogger());
        trades = new TradeManager(economy, escrow, log, econGuard, new SkyblockSave(getLogger()), payments, (task, ticks) -> {
            if (isEnabled()) {
                getServer().getScheduler().runTaskLater(this, task, ticks);
            }
        }, getLogger());
        // reads the field each time, so a reload's blocked-items and untradeable-pdc-keys apply at once
        trades.refuseItems(stack -> blockedItems.check(stack)
                != com.mystipixel.royaltrade.config.BlockedItems.Match.NONE);
        gui = new TradeGui(economy, this::settleMillis, this::confirmDelayMillis,
                TradeMenu.load(menuFile, getLogger()), this::rules, messages, new BazaarPrices(getLogger()));
        historyView = new HistoryView(messages, getLogger());
        getServer().getPluginManager().registerEvents(historyView, this);
        history = openHistory();
        trades.history(history);
        deleteOldRecords();
        trades.taxPercent(() -> rules.taxPercent());
        textInput = new TextInput(this, messages);

        TradeCommand command = new TradeCommand(this);
        if (getCommand("trade") != null) {
            getCommand("trade").setExecutor(command);
            getCommand("trade").setTabCompleter(command);
        }
        TradeListener listener = new TradeListener(this);
        sync = openSync(listener);
        trades.closedFor(profiles::isClosed);
        try {
            profiles.start(new SkyblockProfiles.Handler() {
                @Override
                public String leaving(Player player, boolean forced) {
                    return listener.leaveProfile(player, forced);
                }

                @Override
                public void entered(Player player) {
                    listener.enterProfile(player);
                }

                @Override
                public void changedHands(ProfileKey from, ProfileKey to, ProfileRows.Why why) {
                    moveOwed(from, to, why);
                }
            }, escrow::hasProfileItems);
        } catch (SQLException | IOException | RuntimeException e) {
            getLogger().log(java.util.logging.Level.SEVERE, "Can't tell whose items are whose; disabling", e);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        getServer().getPluginManager().registerEvents(command, this);
        getServer().getPluginManager().registerEvents(listener, this);
        getServer().getPluginManager().registerEvents(profiles, this);
        if (getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            new TradePlaceholders(this).register();
        }
        getServer().getPluginManager().registerEvents(textInput, this);

        // once a second is enough: the settle window is measured in seconds
        getServer().getScheduler().runTaskTimer(this, this::tickSettling, 20L, 20L);
        if (sync != null) {
            getServer().getScheduler().runTaskTimer(this, sync::tick, 1L, SYNC_TICKS);
        }

        if (!economy.isPresent()) {
            getLogger().warning("No Vault economy found: items can be traded, coins cannot.");
        }
        setupMetrics();
        getLogger().info("RoyalTrade enabled.");
    }

    // staff can do without the history, so a database that won't open must not stop trading
    private TradeHistory openHistory() {
        if (!getConfig().getBoolean("history.enabled")) {
            return null;
        }
        try {
            Database database = Database.open(DatabaseSettings.from(getConfig().getConfigurationSection("history.storage"))
                    .poolName("RoyalTrade").sqliteFile("history.db").mysqlDatabase("royaltrade")
                    .oldMysqlProperties("useSSL=false").build(),
                    getDataFolder(), getLogger());
            return new TradeHistory(database, new DbExecutor("RoyalTrade", MainThread.bukkit(this), getLogger()), getLogger());
        } catch (SQLException | RuntimeException e) {
            getLogger().log(java.util.logging.Level.SEVERE,
                    "Trade history is off until the next start; trades are still written to trades.log", e);
            return null;
        }
    }

    // null for files only
    private OwedSync openSync(TradeListener listener) {
        String type = getConfig().getString("storage.type", "local").trim().toLowerCase(Locale.ROOT);
        if (!type.equals("mysql") && !type.equals("mariadb")) {
            if (!type.equals("local")) {
                getLogger().severe("storage.type in config.yml is '" + type + "', which is neither local nor mysql."
                        + " Using local files.");
            }
            if (escrow.usesDatabase() || escrow.isMoving()) {
                getLogger().severe("This server kept waiting trade items in a database, and some may still be there."
                        + " Players can't get those now. Set storage.type back to mysql, restart, type /trade admin"
                        + " storage export, and only then change it to local.");
            }
            return null;
        }
        DatabaseSettings settings = DatabaseSettings.from(getConfig().getConfigurationSection("storage"))
                .poolName("RoyalTrade-storage").mysqlDatabase("royaltrade").mysqlPoolSize(2).build();
        return new OwedSync(escrow, toggles, new DbExecutor("RoyalTrade-storage", MainQueue.bukkit(this), getLogger()),
                new OwedSync.Source() {
                    private Database database;

                    @Override
                    public TxRunner open() throws SQLException {
                        database = Database.open(settings, getDataFolder(), getLogger());
                        return database.tx();
                    }

                    @Override
                    public void close() {
                        if (database != null) {
                            database.close();
                        }
                    }
                }, new OwedSync.Bytes() {
                    @Override
                    public byte[] write(ItemStack stack) {
                        return stack.serializeAsBytes();
                    }

                    @Override
                    public ItemStack read(byte[] stored) {
                        return ItemStack.deserializeBytes(stored);
                    }
                }, new OwedSync.Players() {
                    @Override
                    public Map<UUID, UUID> here() {
                        Map<UUID, UUID> here = new HashMap<>();
                        for (Player player : getServer().getOnlinePlayers()) {
                            if (profiles.isPerPlayer()) {
                                here.put(player.getUniqueId(), null);
                            } else if (profiles.profileLoaded(player)) {
                                here.put(player.getUniqueId(), profiles.profile(player.getUniqueId()));
                            }
                        }
                        return here;
                    }

                    @Override
                    public boolean away(UUID player) {
                        return trades.isGone(player);
                    }

                    @Override
                    public void arrived(UUID player) {
                        listener.arrived(player);
                    }

                    @Override
                    public void waitsElsewhere(UUID player) {
                        listener.waitsElsewhere(player);
                    }
                }, getLogger());
    }

    // RoyalSkyblock says this once, so it is on disk when this returns
    private void moveOwed(ProfileKey from, ProfileKey to, ProfileRows.Why why) {
        List<ItemStack> moved = escrow.changeHands(from.player(), UUID.fromString(from.scope()),
                to == null ? null : to.player(), to == null ? null : UUID.fromString(to.scope()));
        if (!moved.isEmpty()) {
            getLogger().info((to == null ? "Deleted trade items owed to " + from + ", whose place in the profile is gone: "
                    : "Trade items owed to " + from + " now belong to " + to + " (" + why + "): ")
                    + TradeLog.describe(moved));
        }
        List<ItemStack> doubtful = to == null ? List.of()
                : escrow.doubtful(from.player(), UUID.fromString(from.scope()));
        if (!doubtful.isEmpty()) {
            getLogger().warning("Not moved from " + from + ", because the inventory that went to " + to + " may have"
                    + " these after a crash: " + TradeLog.describe(doubtful) + ". If it doesn't, /trade admin release"
                    + " hands them out.");
        }
        Player owner = to == null ? null : Bukkit.getPlayer(to.player());
        if (owner != null && !moved.isEmpty()) {
            TradeListener.deliverOwed(this, owner, false);
        }
        if (sync != null) {
            sync.sync();
        }
    }

    private void deleteOldRecords() {
        long historyDays = getConfig().getLong("history.keep-days");
        if (history != null && historyDays > 0) {
            history.deleteBefore(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(historyDays));
        }
        long receiptDays = getConfig().getLong("receipts-keep-days");
        if (receiptDays > 0) {
            getServer().getScheduler().runTaskAsynchronously(this, () -> {
                try {
                    payments.deleteReceiptsBefore(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(receiptDays));
                } catch (IOException | RuntimeException e) {
                    getLogger().log(java.util.logging.Level.WARNING, "Could not delete old payment receipts", e);
                }
            });
        }
    }

    /** Runs a task on the main thread, unless the plugin is disabled by then. */
    public void onMainThread(Runnable task) {
        if (isEnabled()) {
            getServer().getScheduler().runTask(this, task);
        }
    }

    // owners opt out globally in plugins/bStats/config.yml
    private void setupMetrics() {
        Metrics metrics = new Metrics(this, BSTATS_PLUGIN_ID);
        metrics.addCustomChart(new SimplePie("economy", () -> String.valueOf(economy.isPresent())));
        metrics.addCustomChart(new SimplePie("econguard", () -> String.valueOf(econGuard.isPresent())));
        metrics.addCustomChart(new SimplePie("settle_seconds",
                () -> String.valueOf(settleMillis / 1000L)));
        metrics.addCustomChart(new SimplePie("distance_limited",
                () -> String.valueOf(maxDistance > 0.0)));
    }

    @Override
    public void onDisable() {
        if (textInput != null) {
            textInput.shutdown();
        }
        // empty and close every trade window before escrow goes back: once this plugin's listeners are
        // gone nothing cancels clicks, so a window left open would let both players take the copies it
        // shows. Paper skips this plugin's listeners during onDisable, so the cancel below does the work
        for (TradeSession session : trades == null ? java.util.List.<TradeSession>of() : trades.active()) {
            Player a = Bukkit.getPlayer(session.a().playerId());
            Player b = Bukkit.getPlayer(session.b().playerId());
            // both emptied before either closes, so neither window ever shows a live copy
            clearTradeWindow(a);
            clearTradeWindow(b);
            closeTradeWindow(a);
            closeTradeWindow(b);
            // cancel open trades so escrow is returned or queued, not left only in memory
            trades.cancel(session);
        }
        if (historyView != null) {
            historyView.closeAll();
        }
        if (trades != null) {
            trades.close();
        }
        if (sync != null) {
            sync.close();
        }
        if (profiles != null) {
            profiles.stop();
        }
        if (escrow != null) {
            escrow.close();
        }
        if (payments != null) {
            payments.close();
        }
        if (log != null) {
            log.close();
        }
        if (history != null) {
            history.close();
        }
        if (toggles != null) {
            toggles.close();
        }
    }

    private void readConfig() {
        // an old config.yml without the list still refuses RoyalJoin's hotbar items
        java.util.List<String> untradeable = getConfig().isList("untradeable-pdc-keys")
                ? getConfig().getStringList("untradeable-pdc-keys")
                : com.mystipixel.royalcommon.items.UntradeableKeys.DEFAULTS;
        blockedItems = com.mystipixel.royaltrade.config.BlockedItems.parse(
                getConfig().getStringList("blocked-items"), untradeable, getLogger());
        settleMillis = Math.max(0L, getConfig().getLong("settle-seconds", 3L) * 1000L);
        // floored at one second: it stops a confirm sent against the old offer landing on the new one
        confirmDelayMillis = Math.max(1L, getConfig().getLong("confirm-delay-seconds", 2L)) * 1000L;
        requestExpiryMillis = Math.max(1L, getConfig().getLong("request-expiry-seconds", 60L)) * 1000L;
        requestCooldownMillis = Math.max(0L, getConfig().getLong("request-cooldown-seconds", 5L)) * 1000L;
        maxDistance = getConfig().getDouble("max-distance", -1.0);
        sameWorldOnly = getConfig().getBoolean("same-world-only", true);
        rules = TradeRules.from(getConfig());
        monthlyLog = getConfig().getBoolean("monthly-trade-log");
        minPlaytimeHours = getConfig().getDouble("min-playtime-hours", 0.0);
    }

    // wording and layout have built-in copies, so a broken file is reported but trading still works
    private void loadText(ConfigFile file) {
        try {
            file.load();
        } catch (BadYamlException e) {
            getLogger().severe(e.getMessage() + ". The built-in " + file.name() + " is used until it is fixed.");
        }
    }

    /** Reloads every file; a broken one keeps its last good values and {@code sender} is told. True if all loaded. */
    public boolean reload(CommandSender sender) {
        boolean ok = ConfigFile.reloadAll(sender, config, messagesFile, menuFile);
        readConfig();
        gui.setMenu(TradeMenu.load(menuFile, getLogger()));
        return ok;
    }

    @Override
    public FileConfiguration getConfig() {
        return config.yaml();
    }

    // completes trades whose settle window has elapsed; TradeSession refuses edits while settling
    private void tickSettling() {
        long now = System.currentTimeMillis();
        for (TradeSession session : trades.active()) {
            // one broken trade must not stop the others settling
            try {
                tickSettling(session, now);
            } catch (RuntimeException | LinkageError e) {
                getLogger().log(java.util.logging.Level.SEVERE, "Could not settle trade "
                        + trades.idOf(session) + "; it goes back to the players", e);
                if (session.state() == TradeSession.State.SETTLING) {
                    // thrown before anything moved, or commit would have held the trade
                    session.abortSettling();
                    gui.render(session);
                    for (TradeSession.Side side : java.util.List.of(session.a(), session.b())) {
                        Player player = Bukkit.getPlayer(side.playerId());
                        if (player != null) {
                            messages.send(player, "economy-error");
                        }
                    }
                }
            }
        }
    }

    private void tickSettling(TradeSession session, long now) {
        if (session.state() == TradeSession.State.ACTIVE
                && now - session.changedAt() < confirmDelayMillis + 1000L) {
            gui.render(session);             // count the confirm delay down, then clear it
            return;
        }
        if (session.state() != TradeSession.State.SETTLING) {
            return;
        }
        if (now - session.settlingSince() < settleMillis) {
            gui.render(session);             // tick the countdown item once a second
            return;
        }
        Player a = Bukkit.getPlayer(session.a().playerId());
        Player b = Bukkit.getPlayer(session.b().playerId());
        TradeManager.Failure failure = trades.commit(session);
        if (failure == TradeManager.Failure.NONE) {
            closeBoth(a, b);
            if (a != null) {
                messages.send(a, "completed");
            }
            if (b != null) {
                messages.send(b, "completed");
            }
            return;
        }
        // a failed commit goes back to the players so they can fix it and confirm again
        if (failure == TradeManager.Failure.RECOVERY_REQUIRED) {
            closeBoth(a, b);
            if (a != null) messages.send(a, "payment-recovery");
            if (b != null) messages.send(b, "payment-recovery");
            return;
        }
        if (failure == TradeManager.Failure.NOT_SAVED && now - session.settlingSince() < settleMillis + SAVE_WAIT_MILLIS) {
            gui.render(session);
            return;
        }
        if (session.finished()) {
            return;                              // another plugin ended it at the last moment
        }
        session.abortSettling();
        String key = switch (failure) {
            case INSUFFICIENT_FUNDS -> "not-enough-money";
            case NO_INVENTORY_SPACE -> "full-inventory";
            case ECONOMY_ERROR -> "economy-error";
            case NOT_SAVED -> "offer-not-saved";
            case OFFLINE -> "other-left";
            case RESTRICTED -> "trade-restricted";
            case REFUSED_ITEM -> "offer-refused";
            default -> "cancelled";
        };
        // a restriction or a refused item won't clear by confirming again, so it ends the trade like
        // a departure and every offered item goes back to its owner
        if (failure == TradeManager.Failure.OFFLINE || failure == TradeManager.Failure.RESTRICTED
                || failure == TradeManager.Failure.REFUSED_ITEM || failure == TradeManager.Failure.STOPPED) {
            trades.cancel(session);
            closeBoth(a, b);
        } else {
            gui.render(session);
        }
        if (a != null) {
            messages.send(a, key);
        }
        if (b != null) {
            messages.send(b, key);
        }
        if (session.finished()) {
            TradeListener.noteHeldBack(this, a);
            TradeListener.noteHeldBack(this, b);
        }
    }

    private void clearTradeWindow(Player player) {
        org.bukkit.inventory.Inventory view = player == null || gui == null ? null : gui.viewOf(player);
        if (view != null) {
            view.clear();
        }
    }

    private void closeTradeWindow(Player player) {
        if (player == null || gui == null) {
            return;
        }
        org.bukkit.inventory.Inventory view = gui.viewOf(player);
        if (view != null && view.equals(player.getOpenInventory().getTopInventory())) {
            player.closeInventory();
        }
        gui.forget(player);
    }

    private void closeBoth(Player a, Player b) {
        if (a != null) {
            gui.forget(a);
            a.closeInventory();
        }
        if (b != null) {
            gui.forget(b);
            b.closeInventory();
        }
    }

    /** Null while waiting items are kept in files only. */
    public OwedSync sync() {
        return sync;
    }

    /** The player's other profiles on which trade items wait, here or in the shared database. */
    public Set<UUID> waitingElsewhere(UUID player) {
        Set<UUID> all = new HashSet<>(escrow.waitingElsewhere(player));
        if (sync != null) {
            all.addAll(sync.waitingElsewhere(player));
            all.remove(profiles.profile(player));     // they may have changed profile since the last look
        }
        return all;
    }

    /** Null while the trade history is off. */
    public TradeHistory history() {
        return history;
    }

    public HistoryView historyView() {
        return historyView;
    }

    public MessageManager messages() {
        return messages;
    }

    public EconomyHook economy() {
        return economy;
    }

    public Escrow escrow() {
        return escrow;
    }

    public TradeManager trades() {
        return trades;
    }

    public SkyblockProfiles profiles() {
        return profiles;
    }

    public EconGuardHook econGuard() {
        return econGuard;
    }

    public TradeGui gui() {
        return gui;
    }

    public TextInput textInput() {
        return textInput;
    }

    public com.mystipixel.royaltrade.data.TradeToggles toggles() {
        return toggles;
    }

    public com.mystipixel.royaltrade.config.BlockedItems blockedItems() {
        return blockedItems;
    }

    public TradeRules rules() {
        return rules;
    }

    public long settleMillis() {
        return settleMillis;
    }

    public long confirmDelayMillis() {
        return confirmDelayMillis;
    }

    public long requestExpiryMillis() {
        return requestExpiryMillis;
    }

    public long requestCooldownMillis() {
        return requestCooldownMillis;
    }

    public double maxDistance() {
        return maxDistance;
    }

    public boolean sameWorldOnly() {
        return sameWorldOnly;
    }

    public double minPlaytimeHours() {
        return minPlaytimeHours;
    }
}
