# The order manager

Code (in SkyCoord): `engines/bazaar/src/orders/`. The decisions (`manager.rs`) are pure and unit-tested; `engine.rs` runs them on
every market update (~20 s) and saves the results; `paper.rs` is the simulated exchange and `live.rs` hands
actions to the in-game executor.

**Dry run (paper trading) is the default.** Live trading goes through the mod's executor (see the README's "Live
trading" section) and is switched on only by an explicit `dryRun: false`.

## Controls

| Action | Effect |
|---|---|
| `start` | Opens new flips and manages open ones. |
| `pause` | Opens nothing new; keeps repricing and selling what is open (wind down). Open buy orders keep buying. |
| `liquidate` | Empties Manage Orders: opens nothing new, cancels what is left of every buy order, sells everything bought (at the usual best price above break-even; past `maxSellHours` down to the stop-loss floor) and collects it all, then switches to `stop` by itself. `start` at any time goes back to normal. |
| `stop` | Touches nothing. Open orders stay as they are. The manager starts in this mode unless `ORDERS_AUTOSTART=true`. |
| `kill` | **Kill switch.** Cancels every live order, claims everything filled, then does nothing until `resetKill`. Saved in Postgres, so it is still on after a restart. |
| `resetKill` | Turns the kill switch off. The manager stays stopped until `start`. |
| `dryRun` | `false` goes live, `true` back to paper. Only while stopped with no open flips; live also needs the database and the executor connected (fresh heartbeat, in SkyBlock, Assist or Auto, purse read). Live never starts by itself. Each mode has its own risk limits (`risk` and `risk_live` settings). |
| `resumeExecutor` | Clears an executor fault. The command that was in flight is settled from Manage Orders at the next read. |
| `clearOpen` | Closes every open flip without touching the game, for when everything was handled by hand. Only while stopped; nothing is counted as sold. |

`POST /api/v1/control {"action": "...", "reason": "..."}`. Every call, refused ones included, goes to the audit log
with the caller from the `X-Operator` and `X-Source` headers.

## A flip's life

Bazaar flipping is market making: a product is a running position, with our buy order at the top of the buy side
and what it bought at the top of the sell side, re-bid whenever someone outbids them, for as long as the spread
pays after tax. A flip is one batch of that position.

1. **Open.** The ranked opportunities from the market engine are opened in order while slots, budget, purse and
   the daily cap allow, at most `maxNewPerUpdate` per update. Each must pass the entry rules: eligible, no buy order
   already open on it, fewer than `maxPerProduct` batches open on it, not blacklisted, on the whitelist if there is
   one, not cooling down, at least `minItemsPerHour` on the slower side, margin of at least `minMargin`, risk no
   more than `maxRisk`. Quantity is the scorer's quantity, cut to `maxOrderItems`, what is left of the per-product
   cap, the remaining budget, the purse and the daily cap. Orders under `minOrderCoins` are skipped.
2. **Buying.** Outbid → re-bid one tick above the best buy order that isn't ours, if the margin still clears
   `minMargin` and at least `rebidMarginShare` of the margin the flip opened with, no more than once per
   `repriceIntervalSeconds` and `maxReprices` times (0: no cap), and only while the daily cap has room for the new
   order. A re-bid cancels the order and places a new one for what is left, which Hypixel counts against the daily
   limit again (and so does SkyBz). Hypixel also hands over what the old one bought:
   those items are listed at once, while the new buy order keeps going. The buy order is cancelled when it is older
   than `maxBuyHours`, when the operator cancels the flip, or when risk rises above `maxRisk` before anything is
   bought.
   **Room check (live).** The executor reports free inventory slots. A re-bid, or an age/risk cancel, whose claim
   would need more slots than are free (items ÷ 64, rounded up) waits instead (`roomWait` on the flip, one
   "Holding the re-bid" notice); the order keeps filling and goes on to Flip Order when full. An operator Stop
   buying goes ahead regardless. Paper flips skip the check.
3. **Filled → Flip Order.** A completely filled buy order is turned into a sell offer with Hypixel's Flip Order
   (`useFlipOrder`): no claiming, no inventory space, one action. If Hypixel refuses, the items are claimed and
   listed instead. As soon as the buy order has filled, the next batch's buy order can go up on the same product.
4. **Claiming** (cancelled part-filled orders, or without Flip Order): items are claimed into the inventory and
   listed. A claim that brings nothing means the inventory is full: it waits a minute, and claims the rest once
   what fitted is listed. With 0 free slots reported, buy claims wait (and the mod refuses them anyway). What
   overflows to the stash is picked up by the mod between commands (`/pickupstash`) once enough slots are free.
5. **Selling.** One tick below the best sell offer that isn't ours (our other batches don't count), capped at
   Hypixel's 1B per offer, never below break-even. Undercut → re-list lower (no cap on re-lists, but each counts against the daily cap and needs room in it), to break-even at most; after
   `maxSellHours`, down to the stop-loss price.
6. **Stop-loss.** If the best price we could list at, after tax, is more than `stopLossPct` below what we paid,
   the sell offer is cancelled and the items are sold instantly into the buy orders.
7. **Done** when everything bought is sold, or nothing was bought. After a loss the product cools down for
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
| `repriceIntervalSeconds` / `maxReprices` | 20 / 10 | live: 60 / 20; caps re-bids only (sell offers are re-listed as often as needed); 0 means no cap |
| `rebidMarginShare` | 70 % | re-bid only while the margin keeps this share of the opening margin; 0: off |
| `useFlipOrder` | on | Flip Order on filled buy orders instead of claiming |
| `maxPerProduct` | 2 | batches open at once in one product |
| `maxOrderItems` | 71,680 | largest buy order (live: 4,480, two inventories' worth) |
| `maxNewPerUpdate` | 2 | |
| `dailyBuyCap` | 15B | coins set up in buy orders **and sell offers** per UTC day, re-bids and re-lists included (Hypixel's limit, reset 00:00 GMT; one order counts at most 1B; Flip Order and instant sells don't count). Paper and live count apart, and the count is saved, so a restart keeps it |
| `sellReserveShare` | 15 % | share of `dailyBuyCap` kept for sell offers: buying (new orders and re-bids) stops when only this much is left, so what was bought can still be listed and re-listed. Reaching it switches to `liquidate` (what is left of every buy order is cancelled, everything bought is sold), and the next UTC day starts buying again by itself (not after a restart: live mode always waits for Start). A sell offer is listed or re-listed only while the cap has room for it |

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

## Live exchange

`live.rs`. One command is with the executor at a time, sent again until answered; the manager marks each order
`pending` until its answer, so nothing else is decided for that order meanwhile. While the executor is away or
faulted, the engine decides nothing (prices move; nothing could be carried out).

- **Answers become the paper exchange's events.** A "Filled: x/y" read before acting adds a `Filled`; a claim
  larger than the unclaimed count adds the missing `Filled` first; then `Placed`, `Repriced`, `Cancelled`,
  `Claimed`, `InstaSold` or `Rejected`. Claims made before a refusal still count.
- **Reprices** are cancel + place in game (Hypixel has no edit). `bases[order]` = our order's amount minus the
  in-game order's, so "Filled: x/y" in game reads as `base + x` of ours.
- **Sync** (Manage Orders and the inventory) every 60 s while orders are live, and when the mod counts a new "was
  filled!" message: orders are matched by side, name, price (±0.05) and amount; new fills become events.
- **Settle, don't stop.** When it is unclear what a command did (no answer in 120 s, an *unknown* answer, a Hypixel
  refusal part-way through a re-bid, the game relaunched or the backend restarted with a command in flight), the
  order is settled from the next Manage Orders read: an order being placed that is there was placed (a sell offer
  there for fewer items was placed for that many; the rest goes back to held), one that is not was not; a re-bid at
  the new price worked, at the old price did not, at neither was cancelled. Nothing waits for `resumeExecutor`.
- **Handled by hand.** One of ours missing from Manage Orders at two reads in a row was cancelled or claimed by hand.
  A claim of an order already gone counts as claimed, and a re-bid or cancel of one already gone takes it off the
  books. Held items missing from the inventory at two reads in a row
  (not while the stash holds anything) were sold or moved by hand and are written off; a sell offer for them that
  SkyBz did not know of is taken over first. A listing refused twice with none of the item in the inventory and an
  empty stash is written off the same way.
  While the stash holds anything, items sold by hand are not noticed: close that flip with
  `POST /api/v1/flips/{id}/forget` (or every flip with `clearOpen`).
- **Listing.** A sell offer lists every one of the item in the inventory: with fewer than asked it lists those and
  holds the rest; with more, the flip's own held items join the offer (a re-list after a re-bid claimed some), and
  only items beyond those are refused. Two batches of one product holding items are merged into the older one first.
  While a flip is still buying it has one sell offer at most. Refusals because
  the items are in the stash, or because every order slot is taken ("You reached your maximum of 21 Bazaar orders"),
  wait a minute without counting towards the three refusals that give up.
- **Slots** in use count live orders and filled ones not yet collected, and never fall below the number of orders
  Manage Orders showed at the last read (orders SkyBz does not know of included). A new flip needs two free slots
  (its buy order, then a sell offer beside it), and each flip still buying with no sell offer yet keeps one in
  reserve, so `maxOpenOrders` is not overrun later. A sell offer is not re-priced unless its items would fit back
  in the inventory.
- **Never bought:** essences (`ESSENCE_*`, they go to the essence balance) and shards (`SHARD_*`, they go to the
  Hunting Box): neither lands in the inventory, so neither could be listed.
- **Sizing.** The scanner sizes each opportunity to `perItemCap`, so the per-product limit is the order size.
- **Game sessions.** Each game launch is a new session: the backend reads Manage Orders and the inventory to catch
  up, and equity is counted from that point (purse + coins in orders + inventory value).
- **Own orders.** Live orders are in the book the API shows, so for live flips the outbid and undercut checks use
  the best price that is not ours (`competing_best`): a level at our price that holds only our orders (any batch of
  that product) is skipped.
- **Flip Order** is the `flip` command: Manage Orders → right-click the filled buy order → Order options → Flip
  Order → price on the sign → "[Bazaar] Order Flipped!". The new sell offer is counted from 0 in game.
- **Purse and equity** come from the executor's heartbeat (the SkyBlock sidebar); equity snapshots and the profit
  page use the live account while live.
- **Names.** The executor finds products by the name the game shows, from Hypixel's item list
  (`/v2/resources/skyblock/items`), loaded at startup.

Executor API (admin token): `POST /api/v1/executor/heartbeat`, `GET /api/v1/executor/next`,
`POST /api/v1/executor/result` (409 when that command is no longer the one in flight).

## API

| Endpoint | |
|---|---|
| `GET /api/v1/orders` | control state, risk settings, slots, committed coins, open flips, paper purse and equity |
| `GET /api/v1/orders/history?limit=` | closed flips, newest first |
| `GET /api/v1/market/book` | compact top of the book for every product (two levels a side, flow per hour, names), for the mod's overlays |
| `POST /api/v1/flips/{id}/cancel` | stop buying on one flip; what it bought is still sold |
| `POST /api/v1/flips/{id}/forget` | close one flip handled in game (cancelled, claimed or sold by hand) without touching the game; any mode, nothing counted as sold, its queued commands dropped |
| `POST /api/v1/control` | see Controls |
| `GET`/`PUT /api/v1/config/risk` | risk settings |
| `GET /api/v1/profit` | realized profit for the day, week, month and all time, daily totals, and 7 days of equity snapshots (every 5 min) |
| `GET /api/v1/notices?since=` | opened, filled, sold, stop-loss, rejected, control and error events, for Discord and the dashboard |
| `GET /api/v1/audit?limit=` | the audit log |

All of these need `X-Admin-Token`.

## Known limits

- The executor's Bazaar wording (menu titles, buttons, chat) is unverified in game: check it with record mode.
- Fills between two syncs are found up to a minute late (sooner when Hypixel's "was filled!" message is seen).
- One sell offer per flip at a time; a flip with more than 1B of items sells in several rounds.
- The paper fill model is an estimate. Compare paper results with real fills before trusting them.
