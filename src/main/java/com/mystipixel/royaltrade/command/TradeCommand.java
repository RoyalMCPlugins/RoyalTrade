package com.mystipixel.royaltrade.command;

import com.mystipixel.royaltrade.RoyalTradePlugin;
import com.mystipixel.royaltrade.api.TradeAcceptEvent;
import com.mystipixel.royaltrade.api.TradeRequestEvent;
import com.mystipixel.royaltrade.hooks.SkyblockProfiles;
import com.mystipixel.royaltrade.trade.TradeSession;
import com.mystipixel.royaltrade.util.Text;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;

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
    private final StaffCommand staff;
    private final Map<UUID, Long> lastRequest = new HashMap<>();

    public TradeCommand(RoyalTradePlugin plugin) {
        this.plugin = plugin;
        this.staff = new StaffCommand(plugin);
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
        if (staff.run(sender, args)) {
            return true;
        }
        if (!(sender instanceof Player player)) {
            plugin.messages().send(sender, "player-only");
            return true;
        }
        // "with" reaches a player whose name is also a subcommand
        boolean named = args.length == 2 && args[0].equalsIgnoreCase("with");
        boolean denying = args.length == 2 && args[0].equalsIgnoreCase("deny");
        if (args.length != 1 && !named && !denying) {
            plugin.messages().send(player, "usage");
            return true;
        }

        // items owed from a cancelled trade belong to the player, so claiming needs no trade permission
        if (args.length == 1 && args[0].equalsIgnoreCase("claim")) {
            com.mystipixel.royaltrade.trade.TradeListener.deliverOwed(plugin, player, true);
            return true;
        }
        if (denying) {
            deny(player, args[1]);
            return true;
        }
        if (!player.hasPermission(TRADE_PERMISSION)) {
            plugin.messages().send(player, "no-permission");
            return true;
        }

        if (args.length == 1 && args[0].equalsIgnoreCase("toggle")) {
            boolean nowBlocking = plugin.toggles().toggle(player.getUniqueId());
            plugin.messages().send(player, nowBlocking ? "toggle-on" : "toggle-off");
            return true;
        }

        requestOrAccept(player, Bukkit.getPlayerExact(args[args.length - 1]));
        return true;
    }

    /** Ask {@code target} to trade, or accept if they already asked. Tells the player what came of it. */
    private void requestOrAccept(Player player, Player target) {
        if (SkyblockProfiles.isDown()) {
            plugin.messages().send(player, "trading-closed");
            return;
        }

        // a vanished player answers like an offline one, so /trade can't be used to find them; one who
        // asked to trade has shown themselves, and can be accepted
        if (target == null || !target.isOnline() || (!player.canSee(target)
                && !plugin.trades().hasRequest(player, target, plugin.requestExpiryMillis()))) {
            plugin.messages().send(player, "no-such-player");
            return;
        }
        if (target.equals(player)) {
            plugin.messages().send(player, "cannot-trade-self");
            return;
        }
        if (!target.hasPermission(TRADE_PERMISSION)) {
            plugin.messages().send(player, "they-cannot-trade", Map.of("player", target.getName()));
            return;
        }
        if (plugin.trades().needsRecovery(player) || plugin.trades().needsRecovery(target)) {
            plugin.messages().send(player, "payment-recovery");
            return;
        }
        if (plugin.trades().inTrade(player)) {
            plugin.messages().send(player, "already-trading");
            return;
        }
        if (plugin.trades().inTrade(target)) {
            plugin.messages().send(player, "they-are-trading",
                    Map.of("player", target.getName()));
            return;
        }
        if (!withinReach(player, target)) {
            return;
        }
        if (tooNew(player, player, "too-new") || tooNew(player, target, "they-are-too-new")) {
            return;
        }
        // EconGuard's veto on request and acceptance; the other player is not told why
        if (!plugin.econGuard().allow(player)) {
            plugin.messages().send(player, "trade-restricted-self");
            return;
        }
        if (!plugin.econGuard().allow(target)) {
            plugin.messages().send(player, "trade-restricted-other", Map.of("player", target.getName()));
            return;
        }

        // already invited by this player: this is the acceptance
        if (plugin.trades().hasRequest(player, target, plugin.requestExpiryMillis())) {
            if (stopped(new TradeAcceptEvent(player, target))) {
                return;
            }
            plugin.trades().clearRequest(player, target);
            TradeSession session = plugin.trades().open(player, target);
            plugin.gui().open(session, player, target);
            plugin.messages().send(player, "opened", Map.of("player", target.getName()));
            plugin.messages().send(target, "opened", Map.of("player", player.getName()));
            return;
        }

        // after the acceptance branch on purpose: a toggle means "stop asking me", not "cancel my answer"
        if (plugin.toggles().isBlocking(target.getUniqueId())) {
            plugin.messages().send(player, "requests-blocked", Map.of("player", target.getName()));
            return;
        }

        long now = System.currentTimeMillis();
        Long last = lastRequest.get(player.getUniqueId());
        if (last != null && now - last < plugin.requestCooldownMillis()) {
            plugin.messages().send(player, "request-cooldown");
            return;
        }
        if (stopped(new TradeRequestEvent(player, target))) {
            return;
        }
        lastRequest.put(player.getUniqueId(), now);

        plugin.trades().request(player, target, plugin.requestExpiryMillis());
        plugin.messages().send(player, "request-sent", Map.of("player", target.getName()));
        plugin.messages().send(target, "request-received", Map.of("player", player.getName()),
                button("request-accept", "/trade with " + player.getName()),
                button("request-deny", "/trade deny " + player.getName()));
    }

    // null when the owner blanked the button's text
    private Component button(String key, String command) {
        String text = plugin.messages().raw(key);
        return text.isEmpty() ? null : Text.chat(text).clickEvent(ClickEvent.runCommand(command))
                .hoverEvent(HoverEvent.showText(Component.text(command)));
    }

    private void deny(Player player, String name) {
        Player requester = Bukkit.getPlayerExact(name);
        if (requester == null || !plugin.trades().hasRequest(player, requester, plugin.requestExpiryMillis())) {
            plugin.messages().send(player, "no-request", Map.of("player", name));
            return;
        }
        plugin.trades().clearRequest(player, requester);
        plugin.messages().send(player, "request-denied", Map.of("player", requester.getName()));
        plugin.messages().send(requester, "request-was-denied", Map.of("player", player.getName()));
    }

    /** Sneaking and right-clicking a player is the same as {@code /trade} with their name, when enabled. */
    // first, because an island's protection refuses every click on an entity, and asking to trade builds nothing
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onClickPlayer(PlayerInteractEntityEvent event) {
        Player player = event.getPlayer();
        if (!plugin.rules().clickToTrade() || event.getHand() != EquipmentSlot.HAND || !player.isSneaking()
                || !(event.getRightClicked() instanceof Player target)
                || Bukkit.getPlayer(target.getUniqueId()) != target          // an NPC
                || !player.hasPermission(TRADE_PERMISSION) || plugin.profiles().onlyStopsCommands()) {
            return;
        }
        event.setCancelled(true);
        requestOrAccept(player, target);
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
        List<String> out = new ArrayList<>(staff.complete(sender, args));
        boolean second = args.length == 2 && (args[0].equalsIgnoreCase("with") || args[0].equalsIgnoreCase("deny"));
        if ((args.length == 1 || second) && sender instanceof Player player) {
            String prefix = args[args.length - 1].toLowerCase();
            if (!second && "toggle".startsWith(prefix)) {
                out.add("toggle");
            }
            if (!second && "claim".startsWith(prefix) && !plugin.escrow().pendingFor(player.getUniqueId()).isEmpty()) {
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
