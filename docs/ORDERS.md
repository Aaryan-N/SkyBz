# The order manager

Code: `backend-rs/src/orders/`. The decisions (`manager.rs`) are pure and unit-tested; `engine.rs` runs them on
every market update (~20 s) and saves the results; `paper.rs` is the simulated exchange.

**Dry run (paper trading) is the default and, for now, the only mode.** Turning it off is refused until the
in-game executor exists.

## Controls

| Action | Effect |
|---|---|
| `start` | Opens new flips and manages open ones. |
| `pause` | Opens nothing new; keeps repricing and selling what is open (wind down). |
| `stop` | Touches nothing. Open orders stay as they are. The manager starts in this mode unless `ORDERS_AUTOSTART=true`. |
| `kill` | **Kill switch.** Cancels every live order, claims everything filled, then does nothing until `resetKill`. Saved in Postgres, so it is still on after a restart. |
| `resetKill` | Turns the kill switch off. The manager stays stopped until `start`. |
| `dryRun` | `true` is accepted; `false` is refused (no live executor yet). |

`POST /api/v1/control {"action": "...", "reason": "..."}`. Every call, refused ones included, goes to the audit log
with the caller from the `X-Operator` and `X-Source` headers.

## A flip's life

1. **Open.** The ranked opportunities from the market engine are opened in order while slots, budget, purse and
   the daily cap allow, at most `maxNewPerUpdate` per update. Each must pass the entry rules: eligible, not already
   traded, not blacklisted, on the whitelist if there is one, not cooling down, at least `minItemsPerHour` on the
   slower side, margin of at least `minMargin`, risk no more than `maxRisk`. Quantity is the scorer's quantity,
   cut to the per-item cap, the remaining budget, the purse and the daily cap. Orders under `minOrderCoins` are
   skipped.
2. **Buying.** Outbid → reprice to one tick above the new real top, if the margin still clears `minMargin`, no more
   than once per `repriceIntervalSeconds` and `maxReprices` times. Fills are claimed as they come. The buy order is
   cancelled when it is older than `maxBuyHours`, when the operator cancels the flip, or when risk rises above
   `maxRisk` before anything is bought.
3. **Selling.** Everything bought goes on one sell offer (capped at Hypixel's 1B per offer) one tick below the real
   best offer, never below break-even. Undercut → reprice down to break-even at most; after `maxSellHours`, down to
   the stop-loss price.
4. **Stop-loss.** If the best price we could list at, after tax, is more than `stopLossPct` below what we paid,
   the sell offer is cancelled and the items are sold instantly into the buy orders.
5. **Done** when everything bought is sold, or nothing was bought. After a loss the product cools down for
   `lossCooldownMinutes`; after any flip for `productCooldownMinutes`.

## Risk settings (`GET`/`PUT /api/v1/config/risk`)

| Setting | Default | |
|---|---|---|
| `budgetCap` | 100M | coins tied up at once: live buy orders plus the cost of unsold items |
| `perItemCap` | 10M | coins in one product |
| `maxOpenOrders` | 14 | also capped by your Bazaar Flipper slots (14/21/28) |
| `whitelist` / `blacklist` | empty | product ids |
| `minItemsPerHour` | 20 | |
| `minMargin` | 2 % | after tax |
| `maxRisk` | 40 % | manipulation risk from the detectors |
| `minOrderCoins` | 100k | |
| `stopLossPct` | 10 % | |
| `lossCooldownMinutes` / `productCooldownMinutes` | 60 / 5 | |
| `maxBuyHours` / `maxSellHours` | 6 / 24 | |
| `repriceIntervalSeconds` / `maxReprices` | 20 / 50 | |
| `maxNewPerUpdate` | 2 | |
| `dailyBuyCap` | 15B | Hypixel's daily limit, reset 00:00 GMT |

Invalid values are refused with the reasons.

## Paper exchange

- **Purse.** Play coins (`PAPER_STARTING_PURSE`, default 100M). As in the game, coins leave the purse when a buy
  order is placed and come back on cancel. Sales pay out, after tax, when claimed.
- **Fills.** Each update, a buy order fills from the real instant-sell rate (`sellMovingWeek / 168` per hour) times
  `PAPER_FILL_PERCENT` (default 50 %), but only after every item in real buy orders priced at or above it. Sell
  offers fill the same way, from instant-buys. Gaps between updates count as at most one minute, so a restart never
  fills hours of flow at once.
- **Instant sells** walk down the real buy orders.

The paper account, open flips and settings are saved in Postgres after every update.

## API

| Endpoint | |
|---|---|
| `GET /api/v1/orders` | control state, risk settings, slots, committed coins, open flips, paper purse and equity |
| `GET /api/v1/orders/history?limit=` | closed flips, newest first |
| `POST /api/v1/flips/{id}/cancel` | stop buying on one flip; what it bought is still sold |
| `POST /api/v1/control` | see Controls |
| `GET`/`PUT /api/v1/config/risk` | risk settings |
| `GET /api/v1/profit` | realized profit for the day, week, month and all time, daily totals, and 7 days of equity snapshots (every 5 min) |
| `GET /api/v1/notices?since=` | opened, filled, sold, stop-loss, rejected, control and error events, for Discord and the dashboard |
| `GET /api/v1/audit?limit=` | the audit log |

All of these need `X-Admin-Token`.

## Known limits

- In live mode our own orders will be in the book the API shows. The "outbid" check must then leave our own order
  out, or SkyBz would bid against itself. This is to be handled with the in-game executor.
- One sell offer per flip at a time; a flip with more than 1B of items sells in several rounds.
- The paper fill model is an estimate. Compare paper results with real fills before trusting them.
