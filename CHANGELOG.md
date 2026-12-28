## 2026.52.4 - 2026-12-27

### Before you update
- Nothing to do. No settings change.

### Fixes
- With RoyalItems 2026.52.4, or 2026.52.2 and 2026.52.3 with `look: sent`, a renamed item in the trade menu shows the RoyalItems lines above the "Renamed item" warning. The warning needs `scam-warnings: true`.

## 2026.52.3 - 2026-12-27

### Before you update
- Nothing to do. No settings or saved data change.

### Fixes
- When a trade is held because its payment couldn't be confirmed, the console now links the [guide](https://github.com/RoyalMCPlugins/RoyalTrade/blob/main/docs/payment-recovery.md) that says what to do. Before, it named a file that isn't on your server.

## 2026.52.2 - 2026-12-26

### Before you update
- Back up `plugins/RoyalTrade/` first. If the trade history is in MySQL, back up that database too. The database user then needs the right `ALTER`.
- **With RoyalSkyblock you need version 2026.52.2 or newer.** We recommend updating to 2026.52.4 at the same time. With an older one, or while RoyalSkyblock is missing or not running, trading is closed and the console says why.
- Waiting items stay with the profile that made the trade. Items from before RoyalSkyblock was added go to the first profile the player joins on that may trade. Without RoyalSkyblock, everything still belongs to the player.
- The new `storage` settings are added to your `config.yml` with their comments, after a backup. The default `local` keeps everything in files, as before.
- You can go back to 2026.52.1. If you have switched to `storage.type: mysql`, first run `/trade admin storage export` on every server, set `local` and restart.
- When you copy a server to make a second one, leave out `escrow.yml`.

**If you remove RoyalSkyblock for good:** trading stays closed until staff run `/trade admin skyblock-removed confirm` and restart the server. This counts for all Royal plugins on that server. **Only confirm when no server on that database runs RoyalSkyblock any more.** Players then get the items that waited on any of their profiles.

### Features
- **Waiting items can be kept in a database** (`storage.type: mysql`). Servers with RoyalSkyblock that share it can hand over each other's items. `/trade toggle` then counts on all of them.
- To switch, fill in `storage.mysql`, set the type and restart. The files are taken over by themselves. Open trades always stay in local files, so trading goes on when the database is down.
- Servers without RoyalSkyblock can share the database too. Each one only hands over the items it owes itself.
- `/trade admin storage` shows how many items wait in the database. `/trade admin storage export` brings that server's items back into its files. Do this before you go back to `local`, change the database or take a server away.
- With RoyalSkyblock, `/trade log`, `/trade view`, `trades.log` and `/trade admin hold` show the profiles that traded.
- When a coop member leaves, their waiting items go where the rest of their things go. When a profile is deleted, its waiting items are deleted with it. The console lists them.
- `/trade admin release <player>` may name items that staff should check first. After checking, add `doubtful` to hand them out too.
- Reports to EconGuard name the profiles of both players. This needs EconGuard 2026.52.2.
- For developers: `TradeCompleteEvent` has `getProfile` and `getOtherProfile`.

### Fixes
- Waiting items are handled more safely.

### Not tested
- MariaDB. We tested with MySQL 8.4.

## 2026.52.1 - 2026-12-25

### Before you update
- Back up `plugins/RoyalTrade/` first.
- **If you use RoyalSkyblock, update it to 2026.52.2 at the same time.** With an older version trading works, but RoyalTrade logs a warning at startup.
- **Before you go back to 2026.52.0,** let players collect their waiting items with `/trade claim`. While items wait in `escrow.yml`, the old version does not start. `/trade admin owed` shows who still has items waiting.
- Settings that are missing in your `config.yml` are now added at startup, with their comments. Your own lines are not changed, and the old file is kept as `config.yml.bak-<date>`. This does not turn anything on.
- When you copy a server to make a second one, leave out `escrow.yml`.

### Features
- Trade items that wait for a player belong to the RoyalSkyblock profile that made the trade. The player is told which profile to switch to.
- `/trade admin release <player>` lets a player collect items from a profile that was deleted. It needs `royaltrade.admin`.
- With a coin tax, the tax is reported to EconGuard as money that left the economy, and the trade with the coins that arrived.
- Messages can use any colour with `&#RRGGBB`.

### Fixes
- Items stay correct after a crash, a restart or a profile change.
- An item goes into the trade window only once it is on record. If it can't be recorded, for example because the disk is full, it stays in the inventory and the player is told.
- A trade completes only once the offered items are saved. If that takes longer than about ten seconds, it does not go through, and the players can try again.
- Trade history on MySQL can log in to MySQL 8 with the default settings. An unchanged old `properties` line works too. If you wrote your own line and the login is refused, add `allowPublicKeyRetrieval=true` to it.

## 2026.52.0 - 2026-12-24

### Before you update
- Back up `plugins/RoyalTrade/` first.
- `royaltrade.trade` is now enforced. Everyone has it by default, so this only matters if you took it away.
- A `config.yml` with a YAML error stops the plugin at startup, so it never runs without your blocked items and limits.
- New options are off. New settings are not written into an existing `config.yml`. Copy the ones you want from the default file in the jar.

### Features
- Buttons in trade requests, `/trade deny`, and sneak and right-click to trade (optional).
- Limits on coins per trade, also for young accounts with EconGuard, and an optional coin tax.
- Warnings for renamed items and one-sided trades, and Bazaar values in the trade window (optional).
- Trade history with the real items (`/trade log`, `/trade view`), in SQLite or MySQL (optional).
- `/trade claim` for items that did not fit, and `/trade admin` to resolve held trades in game.
- RoyalSkyblock 2026.52.1 can keep gamemodes such as Ironman out of trading.
- Placeholders and events for other plugins.

### Fixes
- Offers come back correctly after a death, a plugin shutdown or a refused payment.
- With RoyalSkyblock 2026.52.1, handed-over items stay on record until the profile is saved, so a crash can't lose them.
- Vanished players count as offline.
- A malformed blocked item is ignored with a warning instead of breaking every click.

## 2026.50.3 - 2026-12-10

### Fixes
- try a payment record write again while Windows holds the file open (`c82230e`)

## 2026.50.2 - 2026-12-10

### Features
- report whole trades to EconGuard so it can weigh both sides (`582f315`)

### Fixes
- log and report the traded stacks as they were before delivery (`46e60c9`)

## 2026.50.1 - 2026-12-10

### Features
- report traded items to EconGuard as item transfers (`540f9c5`)

## 2026.50.0 - 2026-12-10

### Fixes
- log which Vault economy is in use (`c8fabb1`)
- stop the first trade confirm saying nothing was offered (#19) (`e71bd61`)
- follow Vault's current economy provider (#18) (`9c4d91b`)
- write request toggles and the trade log on background threads (`28435e8`)
- write the first escrow change of a burst at once (`00ea8da`)
- coalesce escrow writes and player saves from trade window clicks (`71633d5`)
- write a trade's payment receipt twice instead of seven times (`01b96af`)

### Other
- Block RoyalJoin hotbar items from trades (#17) (`3ed8b63`)

## 2026.41.4 - 2026-10-11

### Features
- save both RoyalSkyblock profiles after a completed trade (`287c0ff`)

## 2026.41.3 - 2026-10-11

### Fixes
- cancel a queued dialog answer when the prompt is dismissed (`dd453e0`)

## 2026.41.2 - 2026-10-11

### Fixes
- write the payment journal off the main thread (`012ea3c`)

## 2026.41.1 - 2026-10-11

### Fixes
- skip returned-item delivery to a player object left over from a relog (`4b3a98d`)

### Performance
- write escrow on a background thread and coalesce changes (`fede0ef`)

## 2026.41.0 - 2026-10-10

### Fixes
- use the ISO week-year for release versions (`4cb68d8`)

### Refactors
- read all player-facing text from config (`2e3839f`)
- replace the sign input with a native text dialog (`1d5707d`)

### Documentation
- add AGENTS.md with the suite's development standards (`a5de5a3`)
- say a crash between the two writes can duplicate (`d6fd22d`)

## 2026.39.1 — 2026-09-24

### ✨ Features
- honour the trade veto and name traded items in the ledger (`0c0d2c1`)

### 🐛 Fixes
- keep ledger item text safe for latin1 MySQL tables (`d604c99`)
- save toggles.yml through a temp file and atomic move (`56e448c`)
- record enchantments and container contents in trades.log (`10e279f`)
- keep every pending request and forget them on quit (`8b7ea56`)
- tie expected-close flags to the window they were set for (`7cc1b97`)
- refuse confirmations for a moment after either offer changes (`d313d87`)
- end coin prompts whose answer can never arrive (`0545ef2`)
- search shulker boxes and bundles for blocked items (`a9ccaf6`)
- save player data around escrow so a crash cannot duplicate items (`57401ba`)
- keep the sign prompt off block entities and blocks already in use (`31cb61e`)

### ⚡ Performance
- write both sides of a change in one flush (`5b0a009`)

### 📝 Documentation
- add MIT license (`0ee2d4a`)

## 2026.39.0 — 2026-09-23

### 🔧 Other
- paper-api 26.2.build.121-stable -> 26.2.build.123-stable (`594da57`)

## 2026.37.0 — 2026-09-13

### 🐛 Fixes
- retain unresolved payment settlements and prevent unsafe retries (`3780e1e`)

## 2026.36.1 — 2026-09-06

### 🐛 Fixes
- release at 10:00 Central or later, not exactly 10:00 (`af58992`)

## 2026.36.0 — 2026-09-06

### ✨ Features
- report anonymous usage to bStats (`050f95d`)
- request toggle, item blacklist, and a live settle countdown (`e45ac9a`)

### 🐛 Fixes
- reject NaN and Infinity as coin offers (`28f2b81`)

### 📝 Documentation
- state the Paper 26.2-or-newer requirement (`beb76d6`)

## 2026.32.0 — 2026-08-07

### ✨ Features
- take the coin amount on a sign instead of in chat (`0be507f`)
- player-to-player trading that cannot be changed after both sides agree (`6b6691d`)

