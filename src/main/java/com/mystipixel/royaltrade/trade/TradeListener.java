package com.mystipixel.royaltrade.trade;

import com.mystipixel.royaltrade.RoyalTradePlugin;
import com.mystipixel.royaltrade.gui.TradeMenu;
import com.mystipixel.royaltrade.util.Amounts;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Trade window events. Every click is cancelled and then acted on by hand, so no item ever moves by
 * vanilla inventory mechanics (shift-click, hotbar swap, gather, drag). The only way into an offer is a
 * click on a stack in the player's own inventory, whatever the click type, and that path checks
 * {@link com.mystipixel.royaltrade.config.BlockedItems}.
 */
public final class TradeListener implements Listener {

    private static final long DELIVERY_RETRY_TICKS = 200L;
    private static final long JOIN_DELAY_TICKS = 20L;

    private final RoyalTradePlugin plugin;

    // windows we closed on purpose; keyed to the exact window so a flag whose close never came
    // can't swallow the close of a later trade's window
    private final Map<UUID, Inventory> expectedClose = new HashMap<>();
    // players at the coin prompt, so closing the window for it does not cancel the trade
    private final Set<UUID> awaitingCoins = new HashSet<>();
    // slots whose item is on its way into an offer
    private final Map<UUID, Set<Integer>> beingOffered = new HashMap<>();

    // the other profiles a player was told about since they came or changed profile
    private final Map<UUID, Set<UUID>> toldElsewhere = new HashMap<>();

    public TradeListener(RoyalTradePlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        boolean top = event.getClickedInventory() != null
                && event.getClickedInventory().equals(event.getView().getTopInventory());
        if (!plugin.gui().isTradeView(player, event.getView().getTopInventory())) {
            return;
        }

        // another plugin already refused this click (RoyalJoin pins its hotbar items this way), so it
        // must not move an item into the offer; buttons still work
        boolean refusedElsewhere = event.isCancelled();
        // cancel clicks in the player's own inventory too, or a shift-click bypasses the session
        event.setCancelled(true);

        TradeSession session = plugin.trades().sessionOf(player);
        if (session == null) {
            return;                              // the window shows copies, so it stays locked to the end
        }
        TradeSession.Side side = session.sideOf(player.getUniqueId());
        if (side == null) {
            return;
        }
        if (!session.editable()) {
            if (!top || !TradeMenu.CANCEL.equals(plugin.gui().buttonAt(player, event.getSlot()))) {
                plugin.messages().send(player, "locked");
                return;
            }
        }

        if (top) {
            handleTopClick(event, player, session, side);
        } else {
            ItemStack clicked = event.getCurrentItem();
            if (clicked == null || clicked.isEmpty()) {
                return;
            }
            com.mystipixel.royaltrade.config.BlockedItems.Match match = plugin.blockedItems().check(clicked);
            if (refusedElsewhere) {
                // RoyalJoin cancels clicks on its items before we see them; say why it didn't move
                if (match == com.mystipixel.royaltrade.config.BlockedItems.Match.UNTRADEABLE) {
                    plugin.messages().send(player, "item-untradeable");
                }
                return;
            }
            switch (match) {
                case UNTRADEABLE -> {
                    plugin.messages().send(player, "item-untradeable");
                    return;
                }
                case ITEM -> {
                    plugin.messages().send(player, "item-blocked");
                    return;
                }
                case CONTENTS -> {
                    plugin.messages().send(player, "item-blocked-inside");
                    return;
                }
                case NONE -> { }
            }
            if (side.offered().size() >= plugin.gui().offerCapacity(player)) {
                return;
            }
            if (plugin.trades().savesBehind(player)) {
                plugin.messages().send(player, "still-saving");
                return;
            }
            offer(session, side, player, event.getClickedInventory(), event.getSlot(), clicked.clone());
        }
    }

    private void offer(TradeSession session, TradeSession.Side side, Player player, Inventory from, int slot,
                       ItemStack stack) {
        Set<Integer> moving = beingOffered.computeIfAbsent(player.getUniqueId(), k -> new HashSet<>());
        if (!moving.add(slot)) {
            return;                              // a second click before the first went through
        }
        plugin.trades().offer(session, player, stack, new TradeManager.Offer() {
            private boolean hadConfirmation;

            @Override
            public boolean take() {
                if (!stack.equals(from.getItem(slot)) || side.offered().size() >= plugin.gui().offerCapacity(player)) {
                    return false;
                }
                hadConfirmation = anyConfirmed(session);
                from.setItem(slot, null);
                return true;
            }

            @Override
            public void offered() {
                end();
                changed(session, player, hadConfirmation);
            }

            @Override
            public void kept(boolean failed) {
                end();
                if (failed && player.isOnline()) {
                    plugin.messages().send(player, "offer-not-recorded");
                }
            }

            private void end() {
                moving.remove(slot);
                if (moving.isEmpty()) {
                    beingOffered.remove(player.getUniqueId(), moving);
                }
            }
        });
    }

    private void handleTopClick(InventoryClickEvent event, Player player,
                                TradeSession session, TradeSession.Side side) {
        int slot = event.getSlot();
        String button = plugin.gui().buttonAt(player, slot);

        if (TradeMenu.CANCEL.equals(button)) {
            cancel(session, player, true);
            return;
        }
        if (TradeMenu.MY_CONFIRM.equals(button)) {
            if (side.confirmed()) {
                session.unconfirm(side);
                plugin.gui().render(session);
                return;
            }
            long wait = session.confirmBlockedFor(System.currentTimeMillis(), plugin.confirmDelayMillis());
            if (wait > 0) {
                plugin.messages().send(player, "confirm-wait",
                        Map.of("seconds", String.valueOf((wait + 999) / 1000)));
                return;
            }
            // confirm() is true only for the second confirmation, so emptiness is checked here
            if (session.a().isEmpty() && session.b().isEmpty()) {
                plugin.messages().send(player, "nothing-offered");
                return;
            }
            if (session.confirm(side)) {
                session.beginSettling(System.currentTimeMillis());
            }
            plugin.gui().render(session);
            return;
        }
        if (TradeMenu.MY_COINS.equals(button)) {
            promptCoins(player, session);
            return;
        }
        int index = plugin.gui().offerIndex(player, slot);
        if (index >= 0) {
            boolean hadConfirmation = anyConfirmed(session);
            ItemStack removed = session.removeItem(side, index);
            if (removed != null) {
                // escrow keeps a copy until the inventory is saved with it: a crash duplicates, never loses
                plugin.trades().returnedTo(player, removed.clone());
                Map<Integer, ItemStack> leftover = player.getInventory().addItem(removed);
                for (ItemStack stack : leftover.values()) {
                    player.getWorld().dropItemNaturally(player.getLocation(), stack);
                }
                afterChange(session, player, hadConfirmation);
            }
        }
    }

    private static boolean anyConfirmed(TradeSession session) {
        return session.a().confirmed() || session.b().confirmed();
    }

    // only announce a cleared confirmation when there was one, so players don't learn to ignore it
    private void afterChange(TradeSession session, Player actor, boolean hadConfirmation) {
        plugin.trades().persist(session);
        changed(session, actor, hadConfirmation);
    }

    private void changed(TradeSession session, Player actor, boolean hadConfirmation) {
        plugin.gui().render(session);
        if (!hadConfirmation) {
            return;
        }
        Player other = Bukkit.getPlayer(session.other(session.sideOf(actor.getUniqueId())).playerId());
        if (other != null) {
            plugin.messages().send(other, "confirm-reset");
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }
        if (plugin.gui().isTradeView(player, event.getView().getTopInventory())) {
            event.setCancelled(true);
        }
    }

    /** Closing the window ends the trade, except for closes we caused or the coin prompt. */
    @EventHandler
    public void onClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player player)) {
            return;
        }
        UUID id = player.getUniqueId();
        Inventory expected = expectedClose.remove(id);
        if ((expected != null && expected.equals(event.getInventory())) || awaitingCoins.contains(id)) {
            return;
        }
        TradeSession session = plugin.trades().sessionOf(player);
        if (session != null && !session.finished()) {
            cancel(session, player, true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        TradeSession session = plugin.trades().sessionOf(event.getPlayer());
        awaitingCoins.remove(event.getPlayer().getUniqueId());
        expectedClose.remove(event.getPlayer().getUniqueId());
        toldElsewhere.remove(event.getPlayer().getUniqueId());
        plugin.gui().forget(event.getPlayer());
        if (session != null && !session.finished()) {
            cancel(session, event.getPlayer(), false);
        }
        plugin.trades().leaving(event.getPlayer());
        if (plugin.sync() != null) {
            // once they are gone, another server may have what they are owed
            Bukkit.getScheduler().runTaskLater(plugin, () -> plugin.sync().sync(), 2L);
        }
    }

    /**
     * A player is about to change RoyalSkyblock profile. An open trade ends now, so the offer goes back to the
     * profile it came from. Returns why the change must wait, or null.
     */
    public String leaveProfile(Player player, boolean forced) {
        plugin.trades().forgetRequests(player.getUniqueId());
        TradeSession session = plugin.trades().sessionOf(player);
        boolean cancelled = session != null && !session.finished();
        if (cancelled) {
            awaitingCoins.remove(player.getUniqueId());
            cancel(session, player, true);
        }
        if (forced) {
            if (!cancelled) {                    // which saved them already
                plugin.trades().saveUnsettled(player);
            }
            return null;
        }
        return plugin.trades().isSaving(player) ? plugin.messages().raw("still-saving") : null;
    }

    /** A profile finished loading, on join or after a change: what the player is owed may be handed over now. */
    public void enterProfile(Player player) {
        plugin.trades().forgetRequests(player.getUniqueId());
        plugin.trades().entered(player);
        toldElsewhere.remove(player.getUniqueId());
        boolean shared = plugin.sync() != null;
        if (!plugin.escrow().pendingFor(player.getUniqueId()).isEmpty()
                || !shared && !plugin.escrow().waitingElsewhere(player.getUniqueId()).isEmpty()) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> deliverPending(player, !shared), JOIN_DELAY_TICKS);
        }
        if (shared) {
            plugin.sync().sync(reached -> {
                if (Bukkit.getPlayer(player.getUniqueId()) == player) {
                    waitsElsewhere(player.getUniqueId());
                }
            });
        }
    }

    /**
     * Tells the player once. What they left on another server can take a moment to get into the shared database, so
     * this may be some time after they came.
     */
    public void waitsElsewhere(UUID id) {
        Player player = Bukkit.getPlayer(id);
        Set<UUID> waiting = plugin.waitingElsewhere(id);
        if (player != null && plugin.profiles().profileLoaded(player)
                && toldElsewhere.computeIfAbsent(id, k -> new HashSet<>()).addAll(waiting)) {
            tellElsewhere(plugin, player, false);
        }
    }

    /** Something a player is owed came in from the shared database. */
    public void arrived(UUID id) {
        Player player = Bukkit.getPlayer(id);
        if (player != null) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> deliverPending(player, false), JOIN_DELAY_TICKS);
        }
    }

    /** Hand back anything an unclean shutdown left owed to this player. */
    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        // with RoyalSkyblock the inventory is only there once the profile is loaded, see enterProfile
        if (plugin.profiles().isPerPlayer()) {
            enterProfile(player);
        }
    }

    /** Hand back what a player offered before dying; it was owed rather than lost with the death drops. */
    @EventHandler
    public void onRespawn(PlayerPostRespawnEvent event) {
        Player player = event.getPlayer();
        if (plugin.escrow().pendingFor(player.getUniqueId()).isEmpty()) {
            return;
        }
        Bukkit.getScheduler().runTaskLater(plugin, () -> deliverPending(player, true), 1L);
    }

    private void deliverPending(Player player, boolean tellElsewhere) {
        // a quit inside the delay leaves this object dead; a rejoin schedules its own delivery
        if (Bukkit.getPlayer(player.getUniqueId()) != player) {
            return;
        }
        if (plugin.trades().deliveryWaits(player)) {
            Bukkit.getScheduler().runTaskLater(plugin, () -> deliverPending(player, tellElsewhere), DELIVERY_RETRY_TICKS);
            return;
        }
        deliverOwed(plugin, player, false);
        if (tellElsewhere) {
            tellElsewhere(plugin, player, false);
        }
    }

    // items owed on another profile wait there, so what was traded on one never ends up on the next
    private static void tellElsewhere(RoyalTradePlugin plugin, Player player, boolean claimed) {
        Set<UUID> waiting = plugin.waitingElsewhere(player.getUniqueId());
        if (waiting.isEmpty()) {
            return;
        }
        plugin.profiles().names(player.getUniqueId()).thenAccept(names -> plugin.onMainThread(() -> {
            String known = waiting.stream().map(names::get).filter(Objects::nonNull).sorted()
                    .collect(Collectors.joining(", "));
            if (!known.isEmpty()) {
                plugin.messages().send(player, "claim-other-profile", Map.of("profile", known));
            } else if (claimed && names.isEmpty()) {
                plugin.messages().send(player, "claim-other-profile", Map.of("profile", "?"));   // could not be read
            } else if (claimed) {
                plugin.messages().send(player, "claim-profile-gone");
            }
        }));
    }

    /** {@code /trade claim}: hands over what is here, and otherwise looks in the shared database if there is one. */
    public static void claim(RoyalTradePlugin plugin, Player player) {
        UUID id = player.getUniqueId();
        if (plugin.profiles().isClosed(id)) {
            plugin.messages().send(player, "trading-closed");
            return;
        }
        if (plugin.sync() == null || !plugin.escrow().pendingFor(id).isEmpty()) {
            deliverOwed(plugin, player, true);
            if (plugin.sync() != null) {
                plugin.sync().sync();            // more may come by itself, see arrived
            }
            return;
        }
        plugin.sync().sync(reached -> {
            if (Bukkit.getPlayer(id) != player) {
                return;
            }
            if (!reached && plugin.escrow().pendingFor(id).isEmpty()) {
                plugin.messages().send(player, "claim-try-later");
            } else {
                deliverOwed(plugin, player, true);
            }
        });
    }

    /**
     * Give a player what they are owed from cancelled or interrupted trades, as far as it fits.
     * {@code claimed} if they asked for it, and so get an answer even when there is nothing to hand over.
     */
    public static void deliverOwed(RoyalTradePlugin plugin, Player player, boolean claimed) {
        // a dead player's inventory is wiped or replaced on respawn; the respawn delivers instead
        if (player.isDead()) {
            return;
        }
        if (plugin.escrow().pendingFor(player.getUniqueId()).isEmpty()) {
            if (claimed && plugin.waitingElsewhere(player.getUniqueId()).isEmpty()) {
                plugin.messages().send(player, "claim-nothing");
            } else if (claimed) {
                tellElsewhere(plugin, player, true);
            }
            return;
        }
        if (plugin.profiles().claimBlocked(player)) {
            // still loading: enterProfile comes when it is done
            if (claimed || plugin.profiles().profileLoaded(player)) {
                plugin.messages().send(player, "claim-blocked");
            }
            return;
        }
        if (plugin.trades().deliveryWaits(player)) {
            if (claimed) {
                plugin.messages().send(player, "still-saving");
            }
            return;
        }
        if (plugin.trades().deliver(player) > 0) {
            plugin.messages().send(player, "returned-items");
        }
        if (!plugin.escrow().pendingFor(player.getUniqueId()).isEmpty()) {
            plugin.messages().send(player, "returned-partial");
        }
    }

    /** After a cancel: tell a living player when some of their offer didn't fit and is waiting for them. */
    public static void noteHeldBack(RoyalTradePlugin plugin, Player player) {
        if (player != null && player.isOnline() && !player.isDead()
                && !plugin.escrow().pendingFor(player.getUniqueId()).isEmpty()) {
            plugin.messages().send(player, "returned-partial");
        }
    }

    // a dialog, not chat, keeps the amount private until it is offered; opening it closes the trade
    // window, so awaitingCoins suppresses close-cancels-trade until they come back
    private void promptCoins(Player player, TradeSession session) {
        if (!plugin.economy().isPresent()) {
            plugin.messages().send(player, "no-economy");
            return;
        }
        awaitingCoins.add(player.getUniqueId());
        Inventory view = plugin.gui().viewOf(player);
        if (view != null) {
            expectedClose.put(player.getUniqueId(), view);
        }
        plugin.textInput().request(player,
                List.of(plugin.messages().raw("coins-prompt-title"), plugin.messages().raw("coins-prompt")),
                typed -> applyCoins(player, session, typed));
    }

    // typed is null when no answer is coming; prompted is the trade the prompt was opened for
    void applyCoins(Player player, TradeSession prompted, String typed) {
        if (typed == null && plugin.textInput().isWaiting(player)) {
            return;                      // a newer coin prompt is up and still needs awaitingCoins
        }
        awaitingCoins.remove(player.getUniqueId());
        TradeSession session = plugin.trades().sessionOf(player);
        // a late answer from an older trade's prompt must not touch a newer trade
        if (session == null || session != prompted) {
            return;
        }
        if (typed == null && !screenFree(player)) {
            // dead or displaced by another menu: that counts as leaving the trade window, so cancel
            cancel(session, player, true);
            return;
        }
        if (!session.editable()) {
            // both confirmed while this player was at the prompt; reopen so they can watch it settle
            if (session.state() == TradeSession.State.SETTLING) {
                reopen(player, session);
            }
            return;
        }
        TradeSession.Side side = session.sideOf(player.getUniqueId());
        if (side == null) {
            return;
        }
        if (typed == null || typed.isBlank() || typed.equalsIgnoreCase("cancel")) {
            reopen(player, session);
            return;
        }

        double entered = Amounts.parse(typed);
        double amount = Double.isNaN(entered) ? entered : plugin.economy().round(entered);
        // a fraction the economy can't hold would silently become no offer at all
        if (Double.isNaN(amount) || amount == 0 && entered > 0) {
            plugin.messages().send(player, "coins-invalid");
            reopen(player, session);
            return;
        }
        double limit = coinLimit(session);
        if (limit > 0 && amount > limit) {
            plugin.messages().send(player, "coins-over-limit", Map.of("amount", plugin.economy().format(limit)));
            reopen(player, session);
            return;
        }
        if (!plugin.economy().has(player, amount)) {
            plugin.messages().send(player, "coins-too-much");
            reopen(player, session);
            return;
        }

        boolean hadConfirmation = anyConfirmed(session);
        session.setCoins(side, amount);
        plugin.trades().persist(session);
        plugin.messages().send(player, "coins-set",
                Map.of("amount", plugin.economy().format(amount)));
        Player other = Bukkit.getPlayer(session.other(side).playerId());
        double received = plugin.trades().afterTax(session, amount);
        if (received < amount) {
            Map<String, String> tax = Map.of("player", session.other(side).playerName(),
                    "received", plugin.economy().format(received),
                    "tax", plugin.economy().format(amount - received));
            plugin.messages().send(player, "coins-tax", tax);
            if (other != null) {
                plugin.messages().send(other, "coins-tax", tax);
            }
        }
        if (other != null && hadConfirmation) {
            plugin.messages().send(other, "confirm-reset");
        }
        reopen(player, session);
    }

    // wealth moving to or from a throwaway account is what the lower limit is for, so either side counts
    private double coinLimit(TradeSession session) {
        boolean young = false;
        for (TradeSession.Side side : List.of(session.a(), session.b())) {
            Player player = Bukkit.getPlayer(side.playerId());
            young |= player != null && plugin.econGuard().isYoung(player);
        }
        return plugin.rules().coinLimit(young);
    }

    private static boolean screenFree(Player player) {
        if (!player.isOnline() || player.isDead()) {
            return false;
        }
        InventoryType top = player.getOpenInventory().getTopInventory().getType();
        return top == InventoryType.CRAFTING || top == InventoryType.CREATIVE;
    }

    private void reopen(Player player, TradeSession session) {
        plugin.gui().render(session);
        if (plugin.gui().viewOf(player) != null) {
            player.openInventory(plugin.gui().viewOf(player));
        }
    }

    private void cancel(TradeSession session, Player actor, boolean tellActor) {
        if (session.state() == TradeSession.State.RECOVERY) {
            if (tellActor) plugin.messages().send(actor, "payment-recovery");
            return;
        }
        Player a = Bukkit.getPlayer(session.a().playerId());
        Player b = Bukkit.getPlayer(session.b().playerId());
        plugin.trades().cancel(session);

        for (Player p : new Player[]{a, b}) {
            if (p == null) {
                continue;
            }
            // only close the trade window itself; flagging a close that never comes would swallow
            // the next trade window's real close
            Inventory top = p.getOpenInventory().getTopInventory();
            if (plugin.gui().isTradeView(p, top)) {
                expectedClose.put(p.getUniqueId(), top);
                p.closeInventory();
            }
            plugin.gui().forget(p);
            if (p.equals(actor)) {
                if (tellActor) {
                    // whoever died gets their offer after the respawn, not now
                    if (p.isDead() && !plugin.escrow().pendingFor(p.getUniqueId()).isEmpty()) {
                        plugin.messages().send(p, "cancelled-dead");
                    } else {
                        plugin.messages().send(p, "cancelled");
                    }
                }
            } else {
                plugin.messages().send(p, "cancelled-by-other",
                        Map.of("player", actor.getName()));
            }
            noteHeldBack(plugin, p);
        }
    }
}
