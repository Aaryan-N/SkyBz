# SkyBz research and proposed design

Research done on 2026-12-10. "Measured" means I checked it against the live API myself; everything else is cited.
Where sources disagree, that is said.

---

## 1. The Hypixel Bazaar API

**Endpoint:** `GET https://api.hypixel.net/v2/skyblock/bazaar`. **No API key** (it is a SkyBlock *resources*
endpoint) ([wiki: SkyBlock API](https://hypixelskyblock.minecraft.wiki/w/SkyBlock_API)). Measured: 2,263 products.

**Shape (measured):**

```jsonc
{ "success": true, "lastUpdated": 1796890576788,
  "products": { "ENCHANTED_DIAMOND": {
      "product_id": "ENCHANTED_DIAMOND",
      "sell_summary": [ { "amount": 4121, "pricePerUnit": 1260.2, "orders": 1 }, ... ],   // up to 30 levels
      "buy_summary":  [ { "amount": 2434, "pricePerUnit": 1379.3, "orders": 2 }, ... ],   // up to 30 levels
      "quick_status": { "productId": "...", "sellPrice": 1260.0055, "sellVolume": 7317125, "sellMovingWeek": 19118720,
                        "sellOrders": 180, "buyPrice": 1379.963, "buyVolume": 962896, "buyMovingWeek": 5689004,
                        "buyOrders": 260 } } } }
```

**The naming trap (measured):** `sell_summary` is sorted by price *descending* and is the list of **buy orders**
(what an instant-sell fills against). `buy_summary` is sorted *ascending* and is the list of **sell offers** (what an
instant-buy fills against). Each level aggregates every order at that exact price (`orders` = how many). Only the top
30 price levels per side are given ([skyblock-rs docs](https://docs.rs/skyblock-rs/0.2.5/skyblock_rs/objects/bazaar)).

**`quick_status` prices are averages, not top of book (measured):** `sellPrice` 1260.0055 is not a 0.1-coin tick,
while the top buy order was 1260.2. They look like a volume-weighted average near the top of each side. SkyBz will
use the order book (`*_summary[0]`) for prices and `quick_status` only for totals and the 7-day moving volumes:

- `sellMovingWeek`: items **instant-sold** in the last 7 days, i.e. fills of buy orders. Caps how fast *our buy
  order* can fill.
- `buyMovingWeek`: items **instant-bought** in the last 7 days, i.e. fills of sell offers. Caps how fast *our sell
  offer* can fill.
- `sellVolume` / `buyVolume`: total items currently sitting in buy orders / sell offers. `sellOrders` / `buyOrders`:
  order counts.

**Update frequency (measured):** `lastUpdated` advanced every **20.0 s** (19.9–20.0 s over 100 s). Responses come
through Cloudflare (`Cache-Control: public, max-age=60, s-maxage=300`, `cf-cache-status: HIT`, `Age` 0–16 s), so a
fresh snapshot is visible within a few seconds of `lastUpdated`. SkyFlip's `RefreshTiming` approach (learn the
period, sleep until just before the next one, then poll fast) carries over directly.

**Rate limits and keys:** keyed endpoints are limited per 5-minute window, varying by application type; personal keys
get a default of 300 requests / 5 min per the wiki; development keys expire after 72 h, personal app keys do not
([wiki](https://hypixelskyblock.minecraft.wiki/w/SkyBlock_API), [api.hypixel.net](https://api.hypixel.net)). The
key goes in the `API-Key` header. Hypixel's policy says keyless endpoints exist for continuous polling and won't get
raised limits for clients trying to beat their cache ([API Policy](https://developer.hypixel.net/policies)). SkyBz
needs **no key** for market data; a key is only useful for `/v2/skyblock/profiles` (purse/bank while offline).
Polling once per refresh (every 20 s, with a few fast retries near the boundary) is well inside any reasonable use.

**Other useful keyless endpoints:** `/v2/resources/skyblock/items` (names, NPC sell prices, tiers),
`/v2/resources/skyblock/election` (mayor; SkyFlip already reads it).

## 2. How Bazaar flipping works

Source for game rules: the [Hypixel SkyBlock wiki Bazaar page](https://hypixelskyblock.minecraft.wiki/w/Bazaar) and
[Account & Profile Upgrades](https://hypixelskyblock.minecraft.wiki/w/Account_%26_Profile_Upgrades), unless noted.

- **Buy order:** you post a bid; sellers who instant-sell fill it. **Sell offer:** you post an ask; buyers who
  instant-buy fill it. Instant buy/sell trade against existing orders right away and give up the spread.
- **The spread flip:** place a buy order just above the best buy order, and once it fills, a sell offer just below
  the best sell offer. Profit per item = `sellPrice × (1 − tax) − buyPrice`.
- **Tax:** 1.25% on sales, taken **when the coins are claimed** (so it is the rate at claim time that counts).
  Bazaar Flipper (Account Upgrades, Community Shop) level I: −0.125% (free), level II: −0.25% (100 gems), so
  **1.25 / 1.125 / 1.00 %**. The wiki mentions claim timing being used to dodge Derpy's 4× taxes. Coflnet's guides
  disagree with each other on the details; the wiki is the authority here.
- **Order slots:** 14 buy orders + sell offers combined; Bazaar Flipper adds +7 per level → **14 / 21 / 28**.
- **Order size:** up to 71,680 per order (256 for unstackables). Custom buy price up to 500M per item.
- **Daily limit:** **15B coins** of orders per day, counted **when placed** (not when filled), reset at 00:00 GMT.
  Value above 1B in a single order doesn't count. Several mods track this
  ([Bazaar Utils](https://github.com/mkram17/bazaar-utils), [BtrBz](https://modrinth.com/mod/btrbz), SkyHanni).
- **Sell-offer cap:** at most **1B coins** of items on sell offer at once.
- **Overbidding protection:** buying above 2× the 7-day average and instant-selling below 50% of it ask for
  confirmation; sell offers above 10× the 7-day average are refused.
- **Increments:** prices are in 0.1-coin steps. The game's presets are "match best", "best ± 0.1" and "5% (buy) /
  10% (sell) of the spread".
- **Claiming and cancelling:** *Manage Orders* collects items/coins (left-click). An order can only be cancelled when
  nothing is waiting to be claimed. A fully filled buy order can be turned straight into a sell offer. Orders
  **expire after 7 days**.
- **Order priority:** the wiki does not state it. Community practice (and the "0.1 above" preset) assumes best
  price first and then time; SkyBz will assume price-time priority and verify it in paper mode against observed fills.
- **Access:** SkyBlock level 7. Off the Hub, the Bazaar is opened remotely (Booster Cookie), as AutoBuy already
  handles for the AH.

**Strategy notes from flippers' guides** ([Coflnet: what is bazaar flipping](https://sky.coflnet.com/guides/what-is-bazaar-flipping),
[bazaar flips wiki](https://sky-commands.coflnet.com/wiki/bazaar-flips),
[taxes and losses](https://sky.coflnet.com/guides/avoid-taxes-and-losses)):

- Prefer thin margins on deep, two-sided volume over fat margins on dead items: a wide spread on a low-volume item
  usually means few traders, not opportunity.
- Look several levels deep, not just the top number: one fragile wall at the top is a warning; several orders near the
  top is healthy.
- Undercut by the minimum (0.1), not by large amounts; repeatedly outbidding destroys the margin. If an order doesn't
  fill, reassess instead of chasing.
- Size positions so you can exit without swamping demand; cap exposure per item (guides suggest 10–25% of capital).
- Biggest real losses are price crashes while holding, not tax. Cancel/exit items that are tanking.
- Common mistakes: instant-buying/selling, treating gross spread as profit, forgetting tax, over-concentrating,
  forgetting to claim, panic-selling, holding through game updates.

## 3. Existing tools

| Tool | What it does | Scoring | Notes / weaknesses |
|---|---|---|---|
| [Coflnet Bazaar Flips](https://sky.coflnet.com/bazaar) / SkyCofl | Live list; sort by profit/h, profit, volume, price, price×volume; "Seems manipulated" flag | `(sell − buy) × salesPerWeek / 168`, which the page itself calls best case | Ignores competition and both-sided volume (uses one side); top 3 flips paywalled; manipulation = spike vs its own long-term median |
| [BtrBz](https://modrinth.com/mod/btrbz) (Fabric, LGPL) | Order tracking (top / matched / undercut), orders HUD, **queue position and fill-time tooltips**, item info with order book, alerts inbox, flip helper, daily limit widget, undercut guard | None | Liquidity alerts only see top 30 levels; daily limit estimated; alpha |
| [Bazaar Utils](https://github.com/mkram17/bazaar-utils) (Fabric) | Quick price/amount buttons, flip helper, cancel-and-search, outbid/filled notifications, daily limit, instant-sell safety rules | None | Needs Bazaar Flipper tier set by hand for tax |
| [SkyHanni](https://github.com/SkyHanniStudios/SkyHanni/blob/beta/docs/FEATURES.md) | Colours outbid/filled orders, best sell method, API refresh timer, daily limit tracker, max items with purse | None | QoL, not a flipper |
| [BazaarFlip](https://modrinth.com/mod/bazaarflip) | Ranks flips by margin and volume | "Profit margin" | Thin; explicitly no automation |
| [BazaarNotifier](https://github.com/symt/BazaarNotifier) | Mod + Discord bot for order movements | — | Old toolchain |
| NotEnoughUpdates | No bazaar flipping; repo archived Feb 2026 | — | Recipes repo still useful for craft flips |

**What people value:** knowing *when they've been outbid*, queue position / time to fill, the daily limit,
one-click helpers, tax configured correctly, manipulation warnings, profit tracking per flip.

**What they get wrong:**

1. Profit/hour uses one side's volume. A flip needs *both* the instant-sell flow (to fill the buy order) and the
   instant-buy flow (to fill the sell offer); the bottleneck is the smaller one.
2. They assume you capture 100% of the flow. In reality you share it with everyone at the top; the share drops with the
   number of competing orders and how often the top changes hands.
3. Spread is treated as profit without tax at claim, tick size, and the fact that undercutting moves both prices.
4. Manipulation is a single "price vs median" flag. Fake walls and bait orders on the top level are not modelled.
5. Nothing ties scoring to *your* slots and capital: profit per hour per slot and per coin locked up is what matters
   when you have 14–28 slots and a budget.

## 4. Manipulation patterns and detection

From [Coflnet: avoid scams](https://sky-commands.coflnet.com/guides/how-to-avoid-scams), the bazaar flips wiki and
the order-book structure itself:

| Pattern | What it looks like | SkyBz detector |
|---|---|---|
| **Spread blow-up** | Spread jumps from its usual 1–2% to 10%+ | Spread % vs its rolling median (24 h); z-score / ratio over a threshold |
| **Price spike / pump** | Price >30% up in 24 h on a low-volume item, or >2× 30-day average | Top-of-book vs our own 24 h / 7 d median; Hypixel's own 2× overbid line as a hard stop |
| **Fake wall** | One huge order (often `orders: 1`) at or near the top, far bigger than hourly volume, that appears and vanishes | Track each level across 20-second snapshots: size vs hourly flow, lifetime, how often it flickers |
| **Bait top order** | A tiny order 0.1 above a big level, to make you outbid it | Top-level amount ≪ next level; ignore thin tops when choosing our price |
| **Flash-crash buy orders** | Buy orders ~50% under market that get cancelled after a few sells | Large gaps between level 1 and 2; sudden drop of a whole side |
| **Low-volume trap / corner** | Someone buys up supply on a thin item and later dumps | Weekly volume floor on *both* sides; volume concentration; no new entries when instabuys are a few large chunks |
| **Fake demand** | Large buy orders that never fill or get claimed | Book volume growing while moving-week stays flat |

Every detector returns a 0–1 risk and a reason string ("spread 11.4% vs 1.6% usual"), as SkyFlip does, so the GUI,
dashboard and Discord can explain why a flip was flagged.

---

## 5. Proposed architecture

Same stack as SkyFlip: **Rust backend + Java/Fabric mod + Python Discord bot**.

**Decided (2026-12-10):**

1. **PostgreSQL, no Redis.** Postgres for future-proofing (same database as SkyFlip, room to grow); Redis is left out
   because SkyBz is one user and one backend, so there is nothing to fan out. Same persistence pattern as SkyFlip
   (Flyway-style migrations, write-behind queue, `now` passed in, retention jobs).
2. **The order manager lives in the backend, not in the mod.** That way paper trading runs 24/7 with no Minecraft
   open, the dashboard and Discord bot see the same state, and the strategy is tested in Rust with no game. The mod
   becomes a careful **executor** (AutoBuy's discipline), with its own local guards as a second line of defence.
3. **Completely standalone.** SkyBz has no runtime link to SkyFlip: no `skyflip:link` object share, no shared
   backend, no Talon. It gets its own Discord bot. Code from SkyFlip and AutoBuy is *copied and adapted* only.

```
 Hypixel API ──► backend (Rust, one process) ────────────────────────────────────────────────┐
  bazaar /20 s   │ BazaarPoller ─► MarketStore (in memory + SQLite history)                  │
  items, mayor   │      └─► Scorer + ManipulationDetector ─► Opportunities                     │
                 │ OrderManager (strategy, slots, risk, kill switch) ─► Exchange (trait)      │
                 │      ├─ PaperExchange   (simulated fills against live flow; DEFAULT)       │
                 │      └─ GameExchange    (commands to the mod over WebSocket)               │
                 │ Ledger (P&L per order/item), Alerts, Health, Activity log                 │
                 │ REST /api/v1 · WS /ws/v1 · admin API · dashboard (static web UI)          │
                 └─────────────┬─────────────────────────┬────────────────────────────────────┘
                               │ WS                      │ admin REST (token)
             Fabric mod (Java) ┘                         └ Discord bot (Python, Talon-style)
             overlay + Bazaar executor                     slash commands, feed, confirmations
```

**Modules (mirroring SkyFlip):**

```
backend-rs/        Rust: poller, market store, scoring, detectors, order manager, exchanges, ledger, API, dashboard
  web/             the dashboard (static HTML/JS/CSS, served by the backend; no Node build step)
shared/            Java: protocol DTOs, coin formatting, tax maths (mirror of the Rust side)
mod-core/          Java: client state, executor state machine, journal, UI pages (no Minecraft; tested headless)
minecraft-mod/     Fabric 26.3 adapter: McCanvas, BazaarPort (menu reading and clicking), HUD, keys, commands
<bot>/             Python discord.py bot (name to choose, see decisions)
docs/              ARCHITECTURE, CONFIGURATION, SCORING, ORDERS, DISCORD_BOT, SECURITY, TROUBLESHOOTING
```

### 5.1 Market engine

- `BazaarPoller` with SkyFlip-style refresh timing (period learned ≈ 20 s), 429 handling, staleness flag.
- History: every snapshot's top-of-book, depth (top 5 levels each side), `quick_status` totals; 1-minute and 1-hour
  rollups; retention configurable. Moving-week deltas between snapshots give an **observed fill rate** per 20 s,
  which is better than `movingWeek / 168` alone.
- **Scoring** (pure functions, `now` passed in, unit-tested):
  - `buyAt = topBuyOrder + 0.1`, `sellAt = topSellOffer − 0.1` (skipping bait tops), require `buyAt < sellAt`.
  - `netPerItem = sellAt × (1 − tax) − buyAt`; `margin = netPerItem / buyAt`.
  - Flow per hour on each side: `instaSellRate` (fills our buy order), `instaBuyRate` (fills our sell offer), from
    observed deltas, falling back to `movingWeek / 168`.
  - **Competition:** orders and amount at or near the top, and how often the top price changed hands in the last hour
    (undercut churn). Gives an expected **share** of the flow we capture.
  - `fillTime(q)` for each leg = queue ahead / (rate × share); round-trip time = buy leg + sell leg.
  - `profitPerHour = netPerItem × q / roundTripTime`, capped by both sides' flow.
  - `profitPerCoinHour = profitPerHour / (buyAt × q)` (return on locked capital).
  - **Score** = profit per slot-hour, scaled by confidence (volume depth, data age) and multiplied by
    `(1 − manipulationRisk)`. Hard gates: min margin, min volume both sides, max spread %, max risk.
  - Every opportunity carries its reasons (like SkyFlip's reasoner).
- **Manipulation detectors** as in section 4.

### 5.2 Order manager and auto-buy

- **Order lifecycle** (explicit transition table, illegal moves throw):
  `PLANNED → PLACING → OPEN ⇄ OUTBID → REPRICING → OPEN → FILLED (or PARTIAL) → CLAIMING → HELD →
  SELL_PLACING → SELL_OPEN ⇄ UNDERCUT → REPRICING → SOLD → CLAIMED`, plus `CANCELLING`, `STALE`, `STOPPED_OUT`,
  `FAILED`, `UNKNOWN`. Fully filled buy orders are flipped straight into a sell offer when the game offers it (saves
  a slot and a round trip).
- **Slot allocator:** fills the 14/21/28 slots by marginal score, keeps slots in reserve for sell offers of filled
  positions, and never opens more buys than it can later sell.
- **Re-undercut / overcut:** when outbid, reprice by 0.1 only if the new margin still clears `minMargin`; at most N
  reprices per order per hour; cooldown per item; never chase above the item's fair-value band.
- **Stale orders:** cancel and relist after X minutes without a fill, or when the item's score drops below a floor.
- **Risk controls:** total budget cap, per-item cap (coins and % of budget), max open orders, whitelist / blacklist,
  min volume both sides, min margin, max manipulation risk, **stop-loss** on held positions (mark to instant-sell
  value; exit when loss > X% or held > Y hours), cooldowns after a loss, daily-limit (15B) and 1B-on-offer tracking,
  min purse reserve.
- **Kill switch:** one flag in the backend (dashboard button, `/kill` on Discord, F10 in game). Stops all new
  actions immediately; optional "and cancel all open orders" step. Persisted, so a restart stays killed until you
  clear it.
- **Paper trading (default):** `PaperExchange` places virtual orders at real prices and fills them from the *observed*
  instant-sell / instant-buy flow at or through our price, respecting queue position (orders ahead of us at the same
  price fill first). Same ledger, same alerts, marked PAPER everywhere. Going live needs a confirmation and the mod.
- **Mod executor (`GameExchange` on the game side):** AutoBuy's discipline: reads Bazaar menus by title and button
  names, never pixels; verifies product, amount and price on each screen before clicking; one click per container
  revision; types the price on Hypixel's sign; write-ahead journal before anything that spends coins; result
  evidence from Hypixel's own chat lines (`[Bazaar] Buy Order Setup!`, `[Bazaar] Your Buy Order for ... was filled!`,
  `Claimed ...`) and from *Manage Orders*; `permittedServers`, Booster Cookie, purse ceiling, staff checks, F10,
  reconcile commands. Modes as in AutoBuy: **OFF / MONITOR / ASSIST / AUTO**. Every button title must be verified
  against the live game before AUTO is allowed (as AutoBuy's docs are honest about).

### 5.3 GUIs

- **In-game (Right Shift-style key, like SkyFlip; and an F-key for the executor like AutoBuy):** pages Dashboard,
  Flips, Orders, Positions, Profit, Settings, Diagnostics, with STOP ALL on every page; HUD chips (mode, PAPER/LIVE,
  orders used/slots, profit today, kill state); toasts for fills, outbids, alerts; a panel beside Hypixel's Bazaar
  menus showing our score, fair band and queue position for the product on screen. Same `Canvas`/`Ui`/`Theme` kit.
- **Dashboard (local web UI served by the backend at `http://localhost:<port>`):** live flips table (sortable, with
  reasons), open orders with queue position and age, positions and coins, profit charts (per hour / day / item),
  logs with filters, config editor (validated server-side, same strictness as the mod), kill switch, paper/live badge.
  Static HTML + vanilla JS + a small vendored chart library; no Node toolchain. Bound to localhost with the admin token.

### 5.4 Monitoring

- Ledger in SQLite: every order event, fill, claim, tax and realised P&L, per item and overall; daily/hourly rollups;
  CSV export.
- Structured logs (SkyFlip format, `LOG_FORMAT=json`), log file rotation, error counter by category.
- `/health` and `/ready`, `/metrics`, diagnostics (poll lag, snapshot age, scoring time, DB size, WS clients).
- Alerts (to the in-game toasts, dashboard and Discord): big flips, fills, outbid, stop-loss, errors, API down /
  stale data, mod disconnected, low purse, daily limit near, kill switch toggled.

### 5.5 Discord bot (a new bot, built the way Talon is)

- Locked to your Discord user id, plus an optional allowlist (`OWNER_ID`, `ALLOWED_USER_IDS`); everyone else gets 🚫.
  No role-based access (stricter than Talon). Works in one guild and channel you choose (`/setup`).
- Commands: `/start`, `/stop`, `/pause`, `/resume`, `/kill` (confirm), `/unkill`, `/status`, `/flips [n]`,
  `/orders`, `/cancel <order|all>` (confirm for all), `/profit [window] [item]`, `/config get|set|list` (confirm
  when raising budget or caps), `/blacklist add|remove|list`, `/whitelist ...`, `/dryrun on|off` (turning it off needs
  confirm), `/diagnostic`, `/about`.
- Confirmations use buttons (Confirm / Cancel, expiring) and for the most dangerous ones the type-CONFIRM modal.
- Every state-changing command is written to the backend's audit log (who, what, old → new value) and posted to the
  feed channel.
- Live feed: fills, sells with profit, outbids (batched), stop-losses, big flips (batched), health, kill switch,
  daily digest; persistent buttons that survive restarts.

---

## 6. Extras worth having (pick what you want)

1. **Craft flips:** buy ingredients on the Bazaar, craft, sell the product (NEU recipes; SkyFlip's `craft.rs`).
2. **NPC flips:** Bazaar buy below NPC sell price (items endpoint has NPC prices).
3. **Mayor and event awareness:** Derpy tax timing, events that move prices; pause or widen margins around them.
   SkyFlip's mayor service is reusable.
4. **Backtester:** replay stored history through the scorer and the paper exchange to tune thresholds.
5. **Daily limit and 1B-on-offer tracker** in the HUD and allocator (mostly part of the core anyway).
6. **Watchlist and price alerts** for any product.
7. **Quiet hours / overnight mode:** fewer reprices, wider margins, no new positions.
8. **AutoBuy's session tooling:** rest cycle, anti-AFK, island return, delayed start.
9. **Bootstrap history from Coflnet** (optional, off by default, credited) so scoring is useful on day one.
10. **Auto-detect Bazaar Flipper tier** from the game (slot count in *Manage Orders*) instead of setting it by hand.
11. **Position sizing by risk** (smaller size on more volatile items).

## 7. Risks you should know about

- **Hypixel rules:** Hypixel does not allow macros or automated actions ([Allowed Modifications](https://support.hypixel.net/hc/en-us/articles/6472550754962/),
  [Watchdog guide](https://support.hypixel.net/hc/en-us/articles/360019613300-Watchdog-Guide)). Automatic order
  placement is that kind of automation and can lead to a ban or profile wipe, the same risk AutoBuy already carries.
  Hence paper trading by default, AutoBuy-style guards, and live mode only by your explicit choice.
- **GUI drift:** Bazaar menu titles and buttons can change. The executor fails closed on anything it doesn't
  recognise.
- **20-second data:** the API is up to ~20 s behind the game; the executor re-reads the live in-game order book
  before every placement and reprice.
