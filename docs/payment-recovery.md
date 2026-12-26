# Payment recovery

Payment receipts live in `payments/pending/<UUID>.properties`; closed receipts move to `payments/receipts/`. The leg records contain the recipient/account UUID, amount, direction, and result. Files are written using a flushed temporary file and atomic rename on the same filesystem. Unsupported atomic writes fail closed. The writes run on a background thread. A trade writes its intent once, with every non-zero payment leg and the delivery already marked `IN_FLIGHT`, and waits for that write before the first payment; the results are written once more with the close. It refuses the trade if the intent write fails or takes longer than 10 seconds, and holds it if a later write does. A crash during settlement therefore leaves every leg that had not closed `IN_FLIGHT`, including legs whose provider call had not happened yet, and the delivery `IN_FLIGHT` even if delivery had not started; all of them are held as unknown. Steps that never ran are dropped from the receipt when it closes or is held without a crash. This is not a transaction spanning Vault, player storage, and the auction database, nor a guarantee against every storage/power failure.

- `SUCCESS`: the provider acknowledged the leg. Do not pay it again.
- `REJECTED`: the provider explicitly declined it. This assumes a conforming provider did not move the money despite returning failure.
- `IN_FLIGHT`: the call or result write was interrupted; the provider may already have moved money. Never automatically replay or invert this leg.
- An intent with no leg result also remains for inspection; it is not proof of a completed transaction.

The [Vault economy API](https://github.com/MilkBowl/VaultAPI/blob/master/src/main/java/net/milkbowl/vault/economy/Economy.java) offers individual withdrawals/deposits, not a cross-provider transaction or idempotency key. A generic retry library cannot resolve an unknown payment outcome. Existing local storage is retained; no extra runtime library/service is installed.

## Operator reconciliation

1. `/trade admin holds` lists the held trades. `/trade admin hold <id>` shows each payment leg, with RoyalSkyblock the profiles the players were on, the items still held, and whether they may already have been handed over.
2. Compare the legs with the economy provider's history and the server log, and find out which ones really moved money. Pay or take back what is missing with your economy plugin's commands. RoyalTrade moves no money here. If the provider's history can't settle an unknown leg, keep the hold and escalate instead of guessing.
3. If the hold says the items may have been handed over, look at both inventories first.
4. `/trade admin resolve <id> <return|deliver|discard> <note>`, twice to confirm:
   - `return`: each player gets their own offer back.
   - `deliver`: each player gets what the other offered.
   - `discard`: the held copies are deleted, because the players already have the items.

The items go to the players at once, or on their next join. The receipt moves to `payments/receipts/` with your name, note and choice under `resolved.*`, and the legs stay as they were found. Both players can trade again. If something can't be written, the hold stays; running the command again moves no item twice.

Do not delete or move pending receipts, or edit `escrow.yml`, while the server runs.

With `storage.type: mysql`, `escrow.yml` can also have `sending`, `received` and `moves`: items on their way to or from the database. They finish by themselves once the database can be reached. Restoring an older `escrow.yml` while the database keeps its newer state can bring items back twice or not at all, so restore both from the same moment.

`database-id` names the database the file was last in step with. While items are on their way, the server refuses to use another database, because they could then arrive twice. Connect it to the former one again. Only if that database is gone for good: stop the server, remove the `database-id` line and start again. Items in `received` are then handed over here, items in `sending` go to the new database.

## Trade behavior

Confirmed recipient credits now precede item delivery. A failed first debit can be retried through the normal confirmation UI. If the second debit is rejected, that is allowed only after the first debit's refund succeeds. A rejected recipient credit (for example an account at the economy's balance cap) is unwound the same way: a paid first credit is taken back (`reverse-a`), then both debits are refunded (`refund-a`, `refund-b`), and the players can confirm again. A rejected refund or reversal, provider exception, or interrupted delivery puts the session in RECOVERY. Cancel, disconnect, shutdown, and restart do not automatically return its escrow or initiate another charge. Both participants remain blocked from opening another trade.

The receipt's `reason=trade:<session UUID>` identifies the matching `escrow.yml` section. Reconcile **all** debit/credit/refund legs (an `IN_FLIGHT` leg may never have been sent to the provider), then determine whether items were already delivered. `delivery=IN_FLIGHT` means inventory delivery may have started, not that it completed. Do not return an entire saved offer when some items may already be in a recipient's inventory.

`handed` in `escrow.yml` lists items already put into a player's inventory whose save has not been confirmed yet. It normally empties within a second or two. For what is left there after a crash, the player's next join tells whether their saved inventory has it; if not, they are owed it.

Do not downgrade to a version unaware of payment holds with pending receipts: the old startup sweep could return already-paid escrow. Resolve holds first or restore a coordinated pre-upgrade data/provider backup.

## Verification boundary

Unit tests cover the real manager with already-escrowed item fixtures, rejected debits/credits/refunds, confirmed compensation and safe retry, second-credit failure, restart holds, cancellation refusal, delivery failure, and invalid amounts. Storage tests cover atomic receipt persistence, failed writes, corruption, and held-session startup filtering. These are not proofs of exactly-once delivery across a machine crash or tests of every economy provider.
