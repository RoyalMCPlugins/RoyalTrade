# RoyalTrade

Player-to-player trading that cannot be changed after both sides agree.

Two players put items and coins on the table, both confirm, and the goods change hands. The whole
plugin exists to close one attack: agreeing to a deal and then altering it before it commits.

Coin amounts are typed into a dialog rather than in chat. Chat would drop a player out of the window
mid-negotiation, and it would put their offer in public chat before it was formally on the table.

Requires Paper 26.2 or newer.

---

## How it refuses to be scammed

**Any change clears both confirmations.** Touch anything — add an item, remove one, change the coin
offer — and both sides go back to unconfirmed. This is the rule that matters. The classic scam is to
confirm, wait for the other player to confirm, then swap a diamond block for a renamed dirt block a
tick before the trade completes. With this rule that attack does not exist.

Both confirmations clear, not just the one belonging to whoever made the change. A player who has
confirmed agreed to a *specific* deal; the deal is now a different one, and their agreement should
not survive it.

**A confirm delay.** After any change, neither player can confirm for a couple of seconds. A confirm
click is sent against what the screen showed, so without the delay a click already on its way when
the other side swaps the offer would land on the new terms.

**A settle window.** Once both sides confirm, the trade freezes for a few seconds and refuses edits
entirely. It can only complete or be cancelled. Without it, an edit landing in the same tick as the
commit is a race, and races are where duplication bugs live. The pause is also the last chance either
player has to notice something is wrong.

**Escrow, not references.** Offered items leave your inventory and are held by the trade. That is the
only way to stop the same item being offered in two trades at once — a design that merely *points* at
inventory slots cannot.

**One synchronous settlement.** Both debits and both recipient credits must succeed before items are
handed over. Each payment leg has a persisted receipt. A rejected first debit, or a rejected second
debit with a confirmed refund, can return to the normal confirmation flow. Failed refunds, partial
credits, and unknown provider outcomes hold the trade for staff reconciliation instead of completing
it or charging again.

**Escrow and recovery.** Open offers are written to disk as soon as they change, and always before a
trade settles. Further changes within the next half second share one more write. Ordinary interrupted
offers return on next login; offers belonging to an unresolved payment remain held, including after
restart.
Both participants are blocked from new trades until staff reconcile the payment and item records.
See [payment recovery](docs/payment-recovery.md) before clearing a hold or rolling back plugin versions.

---

## Configuration

```yaml
settle-seconds: 3            # freeze after both confirm, before the goods move
confirm-delay-seconds: 2     # no confirming this long after any change (min 1)
request-expiry-seconds: 60
request-cooldown-seconds: 5

same-world-only: true        # refuse cross-world trades
max-distance: -1             # blocks; -1 disables
min-playtime-hours: 0        # refuse trades involving very new accounts; 0 disables

max-coins-per-trade: 0       # most coins one player can offer; 0 is no limit
max-coins-young-account: 0   # lower limit when either account is young by EconGuard's rule
coin-tax-percent: 0          # share of traded coins removed from the economy
shift-right-click-to-trade: false
scam-warnings: false         # mark renamed items, warn a player who gets nothing back
show-bazaar-values: false    # what the offered items cost at RoyalBazaar
```

Coins can be typed as `1500`, `1,500`, `1.5k`, `2m` or `1b`. They are rounded to the digits your economy keeps.
With a coin tax, both players are told what the receiver will get when the coins are offered. `trades.log`
lists the coins that were offered, before tax.

The protections above are not configurable. A trade window with the safety off is worse than no trade
window, because players trust it.

`same-world-only`, `max-distance` and `min-playtime-hours` are anti-abuse settings as much as
convenience ones. Requiring players to stand together makes selling for real money less convenient,
and a playtime floor makes a throwaway alt created to receive a main account's wealth cost something.

**Where data is kept.** `storage.type` is `local` (the default, files in the plugin's folder) or `mysql` (MySQL or MariaDB).
With `mysql`, items that wait for a player who isn't on the server and the `/trade toggle` choice are kept in the database, so
servers that share it hand over each other's items. Open trades and running payments always stay in local files, so a
database that is down never stops trading: items just wait where they are until it is back.

- From `local` to `mysql`: set it and restart. The files are taken over by themselves.
- From `mysql` to `local`: type `/trade admin storage export` first, on every server. It brings that server's items back into its
  files. Then set `local` and restart. The console warns when this was left out.
- Do the same export before you take a server away for good, before you connect to another database, and before you go back to a
  RoyalTrade without this setting.
- Servers without RoyalSkyblock have separate inventories, so each one only hands over the items it owes itself. With
  RoyalSkyblock on a shared database, any of them hands them over.
- While items are on their way to or from one database, the server refuses to use another. The console says so.
- `/trade admin storage` shows how much is waiting in the database. The trade history has its own setting, `history.storage`.

All chat text is in `messages.yml`, and the trade window's title, layout, items and lore are in
`gui/trade.yml`. A key missing from either file uses the default shipped in the jar, so files from
an older version keep working without being rewritten.

A `config.yml` that isn't valid YAML stops the plugin at startup, because starting without your blocked
items and limits would be worse. The log names the line. A broken `messages.yml` or `gui/trade.yml` is
reported and the built-in version is used. On `/trade reload` a broken file keeps its last good values
and you are told which one it is.

New settings are added to `config.yml` at startup after an update, with their comments. Your own lines are not changed,
and the file from before is kept next to it as `config.yml.bak-<date>`.

Colour codes use `&`, and `&#RRGGBB` for any other colour.

---

## Commands

```
/trade <player>     Send a request, or accept one already waiting from that player   (royaltrade.trade)
/trade with <player>  The same, for a player whose name is also a subcommand         (royaltrade.trade)
/trade deny <player>  Turn down a request                                            (royaltrade.trade)
/trade toggle       Block or allow incoming trade requests                           (royaltrade.trade)
/trade claim        Take items from a cancelled trade that did not fit at the time
/trade log <player> [page]   A player's past trades, with trade history on           (royaltrade.log)
/trade view <id>    Open a past trade; admins can click an item for a copy           (royaltrade.log)
/trade admin holds | hold <id> | resolve <id> <return|deliver|discard> <note> | owed | release <player> [doubtful] (royaltrade.admin)
/trade admin storage [export]          Waiting items in the database, or take them out (royaltrade.admin)
/trade admin skyblock-removed [confirm]  RoyalSkyblock was removed for good            (royaltrade.admin)
/trade reload       Reload config and messages                                       (royaltrade.admin)
```

`royaltrade.trade` is given to everyone by default. A player without it can't send or accept trades,
and nobody can open a trade with them. Players you can't see (vanished staff) count as offline.

One command does both halves deliberately. The second player types what the first player typed, so
there is no separate accept command that could land on a trade they did not mean to join.

---

## Integrations

**Vault** supplies the money. Without it items still trade and coin offers are refused — never
treated as free.

**EconGuard** is reported to on every completed trade, with both counterparties named. This matters
more here than anywhere else in the suite: EconGuard watches for wealth moving to young accounts and
for unusual velocity, which is the shape real-money trading and alt-funnelling make. Player-to-player
trade is the most direct way to move wealth between accounts, so a trade plugin that does not report
is the hole every other check gets routed around. Each record names the items that changed hands, so
an item-for-item trade, which carries no coin amount, still shows what moved. An EconGuard that values items
(2026.50.2 or newer) gets the whole trade in one report and checks the player who came out ahead. With
an EconGuard that only tracks item transfers, the items each player gave are reported as item transfers of their own and the
coins as a money row only when coins moved; an older EconGuard gets one money row with the items in
its text. With a coin tax, the trade is reported with the coins that arrived and the tax as `trade/trade-tax`, money
that left the economy.

When EconGuard's `enforcement.block-flagged-trades` is on, a flagged player cannot send, accept or
complete a trade. The other player is only told they can't trade with that person right now.

**RoyalSkyblock** keeps inventories in its own profile store, so RoyalTrade asks it to save a player as soon as
trade items reach or leave them. A trade completes once the offered items are known to be saved out of both
inventories; if that takes longer than ten seconds it goes back to the players. Items that were handed over stay on
record in `escrow.yml` until RoyalSkyblock confirms the save. The profile is saved with a note of the hand-overs it
has, so after a crash RoyalTrade knows what is still owed. Without RoyalSkyblock the note is in the player's own file.
An item leaves the inventory for the trade window once it is on record; if `escrow.yml` can't be written, it stays.
When you copy a server to make a second one, leave out `escrow.yml`: it lists the first server's waiting items, and is how
servers that share a database tell each other apart.
RoyalTrade 2026.52.0 and older can't read this file. While items wait in it, such a version doesn't start; have players
collect them with `/trade claim` before going back.

With RoyalSkyblock everything belongs to a profile: owed items wait until the player is on the profile that made the trade, and
the trade history, `trades.log`, payment receipts and `TradeCompleteEvent` say which profiles traded. Without
RoyalSkyblock everything belongs to the player, and there is nothing to set up.

- Items a player was owed before RoyalSkyblock was added go to the first profile they join on that may trade.
- When a coop member leaves, what they are owed there follows their other things: to the profile they are on, or to the member
  who claims them. What was owed on a profile its owner deletes is deleted with it. The console lists the items.
- If a profile is gone in another way, `/trade admin release <player>` lets the player collect its items on any profile that may trade.
  After a crash it can be open whether the old profile's inventory had an item already. Such items are listed, and only
  handed out when you add `doubtful`.
- Only the server where a coop member leaves hears of it. Items another server still keeps in its own files stay with the old
  profile, for `/trade admin release`. With a shared database that is rare.
- If RoyalSkyblock is missing, fails to start or is too old on a server that used it, trading stays closed so that profiles don't
  mix. When you removed it for good, type `/trade admin skyblock-removed confirm` and restart: each player then
  gets what waits on any of their profiles. Items from such a time that are still waiting when RoyalSkyblock comes back
  belong to no profile, and need `/trade admin release <player>`.

Profiles that may not trade, such as Ironman, are stopped when a request is sent, when it is accepted and
again before the trade completes. Changing profile ends an open trade first, so the offer returns to the profile it came from.

RoyalSkyblock 2026.52.2 or newer is needed; with an older one trading stays closed and the console says so.

**PlaceholderAPI** gets `%royaltrade_in_trade%`, `%royaltrade_partner%`, `%royaltrade_requests_blocked%` and
`%royaltrade_owed%` (how many items are waiting for the player).

**Other plugins** can listen to the events in `com.mystipixel.royaltrade.api`. `TradeRequestEvent`,
`TradeAcceptEvent` and `TradeSettleEvent` can be cancelled; the plugin that cancels tells the player why.
`TradeCompleteEvent` reports what changed hands.

---

## Audit

Every completed trade is appended to `trades.log`: timestamp, both players and UUIDs, every stack
with its custom name, and both coin amounts.

Set `monthly-trade-log` to start a new file each month. Turn on `history` in `config.yml` to also keep every trade
with its real items in SQLite or MySQL, so staff can list a player's trades, open one in a window and hand out a
copy of an item. Each copy is written to the server log. If the database can't be opened, only the history is off.

The log is a flat file on purpose. The question this answers is "what did these two trade
on Tuesday", asked days later by an admin, and `grep` answers it without a query tool or a
dependency.

---

## Metrics

Reports anonymous usage to [bStats](https://bstats.org/plugin/bukkit/RoyalTrade/33890). Turn it off for
the whole server in `plugins/bStats/config.yml`.
