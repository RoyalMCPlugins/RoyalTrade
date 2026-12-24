package com.mystipixel.royaltrade.command;

import com.mystipixel.royaltrade.RoyalTradePlugin;
import com.mystipixel.royaltrade.api.TradeAcceptEvent;
import com.mystipixel.royaltrade.api.TradeRequestEvent;
import com.mystipixel.royaltrade.hooks.SkyblockProfiles;
import com.mystipixel.royaltrade.trade.TradeSession;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * {@code /trade <player>} sends a request, or accepts one already waiting from that player. There is
 * deliberately no separate accept command, so a stray /accept can't join an unintended trade.
 */
public final class TradeCommand implements CommandExecutor, TabCompleter, Listener {

    static final String TRADE_PERMISSION = "royaltrade.trade";

    private final RoyalTradePlugin plugin;
    private final Map<UUID, Long> lastRequest = new HashMap<>();

    public TradeCommand(RoyalTradePlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 1 && args[0].equalsIgnoreCase("reload")
                && sender.hasPermission("royaltrade.admin")) {
            if (plugin.reload(sender)) {
                plugin.messages().send(sender, "reloaded");
            }
            return true;
        }
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "player-only");
            return true;
        }
        if (args.length != 1) {
            plugin.messages().send(player, "usage");
            return true;
        }

        // items owed from a cancelled trade belong to the player, so claiming needs no trade permission
        if (args[0].equalsIgnoreCase("claim")) {
            com.mystipixel.royaltrade.trade.TradeListener.deliverOwed(plugin, player, true);
            return true;
        }
        if (!player.hasPermission(TRADE_PERMISSION)) {
            plugin.messages().send(player, "no-permission");
            return true;
        }

        // /trade toggle: a player named "toggle" becomes unreachable by name, as with "reload"
        if (args[0].equalsIgnoreCase("toggle")) {
            boolean nowBlocking = plugin.toggles().toggle(player.getUniqueId());
            plugin.messages().send(player, nowBlocking ? "toggle-on" : "toggle-off");
            return true;
        }

        if (SkyblockProfiles.isDown()) {
            plugin.messages().send(player, "trading-closed");
            return true;
        }

        Player target = Bukkit.getPlayerExact(args[0]);
        // a vanished player answers like an offline one, so /trade can't be used to find them; one who
        // asked to trade has shown themselves, and can be accepted
        if (target == null || !target.isOnline() || (!player.canSee(target)
                && !plugin.trades().hasRequest(player, target, plugin.requestExpiryMillis()))) {
            plugin.messages().send(player, "no-such-player");
            return true;
        }
        if (target.equals(player)) {
            plugin.messages().send(player, "cannot-trade-self");
            return true;
        }
        if (!target.hasPermission(TRADE_PERMISSION)) {
            plugin.messages().send(player, "they-cannot-trade", Map.of("player", target.getName()));
            return true;
        }
        if (plugin.trades().needsRecovery(player) || plugin.trades().needsRecovery(target)) {
            plugin.messages().send(player, "payment-recovery");
            return true;
        }
        if (plugin.trades().inTrade(player)) {
            plugin.messages().send(player, "already-trading");
            return true;
        }
        if (plugin.trades().inTrade(target)) {
            plugin.messages().send(player, "they-are-trading",
                    Map.of("player", target.getName()));
            return true;
        }
        if (!withinReach(player, target)) {
            return true;
        }
        if (tooNew(player, player, "too-new") || tooNew(player, target, "they-are-too-new")) {
            return true;
        }
        // EconGuard's veto on request and acceptance; the other player is not told why
        if (!plugin.econGuard().allow(player)) {
            plugin.messages().send(player, "trade-restricted-self");
            return true;
        }
        if (!plugin.econGuard().allow(target)) {
            plugin.messages().send(player, "trade-restricted-other", Map.of("player", target.getName()));
            return true;
        }

        // already invited by this player: this is the acceptance
        if (plugin.trades().hasRequest(player, target, plugin.requestExpiryMillis())) {
            if (stopped(new TradeAcceptEvent(player, target))) {
                return true;
            }
            plugin.trades().clearRequest(player, target);
            TradeSession session = plugin.trades().open(player, target);
            plugin.gui().open(session, player, target);
            plugin.messages().send(player, "opened", Map.of("player", target.getName()));
            plugin.messages().send(target, "opened", Map.of("player", player.getName()));
            return true;
        }

        // after the acceptance branch on purpose: a toggle means "stop asking me", not "cancel my answer"
        if (plugin.toggles().isBlocking(target.getUniqueId())) {
            plugin.messages().send(player, "requests-blocked", Map.of("player", target.getName()));
            return true;
        }

        long now = System.currentTimeMillis();
        Long last = lastRequest.get(player.getUniqueId());
        if (last != null && now - last < plugin.requestCooldownMillis()) {
            plugin.messages().send(player, "request-cooldown");
            return true;
        }
        if (stopped(new TradeRequestEvent(player, target))) {
            return true;
        }
        lastRequest.put(player.getUniqueId(), now);

        plugin.trades().request(player, target, plugin.requestExpiryMillis());
        plugin.messages().send(player, "request-sent", Map.of("player", target.getName()));
        plugin.messages().send(target, "request-received", Map.of("player", player.getName()));
        return true;
    }

    // whoever cancels the event tells the player why
    private static <E extends Event & Cancellable> boolean stopped(E event) {
        Bukkit.getPluginManager().callEvent(event);
        return event.isCancelled();
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        lastRequest.remove(id);
        plugin.trades().forgetRequests(id);
    }

    private boolean withinReach(Player player, Player target) {
        if (plugin.sameWorldOnly() && !player.getWorld().equals(target.getWorld())) {
            plugin.messages().send(player, "different-world", Map.of("player", target.getName()));
            return false;
        }
        double max = plugin.maxDistance();
        if (max > 0 && player.getWorld().equals(target.getWorld())
                && player.getLocation().distance(target.getLocation()) > max) {
            plugin.messages().send(player, "too-far", Map.of("player", target.getName()));
            return false;
        }
        return true;
    }

    // playtime floor against throwaway alts used to receive wealth; off by default
    private boolean tooNew(Player toTell, Player subject, String key) {
        double hours = plugin.minPlaytimeHours();
        if (hours <= 0) {
            return false;
        }
        int ticks = subject.getStatistic(org.bukkit.Statistic.PLAY_ONE_MINUTE);
        double played = ticks / 20.0 / 3600.0;
        if (played >= hours) {
            return false;
        }
        plugin.messages().send(toTell, key,
                Map.of("player", subject.getName(), "hours", String.format("%.0f", hours)));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command,
                                      String alias, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1 && sender instanceof Player player) {
            String prefix = args[0].toLowerCase();
            if ("toggle".startsWith(prefix)) {
                out.add("toggle");
            }
            if ("claim".startsWith(prefix) && !plugin.escrow().pendingFor(player.getUniqueId()).isEmpty()) {
                out.add("claim");
            }
            for (Player online : Bukkit.getOnlinePlayers()) {
                if (!online.equals(player) && player.canSee(online)
                        && online.getName().toLowerCase().startsWith(prefix)) {
                    out.add(online.getName());
                }
            }
        }
        return out;
    }
}
