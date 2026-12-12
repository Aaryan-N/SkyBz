# SkyBz

SkyBz is a Hypixel SkyBlock **Bazaar flipper**: it watches the Bazaar, scores spread flips after tax, and runs your buy
orders and sell offers for you, in **paper-trading mode by default**. It is SkyFlip's sibling: same stack, same
conventions, but a completely separate program.

> **Moving to SkyCoord.** The backend now runs as the Bazaar engine in SkyEngine (SkyCoord's `compose.yaml`), the
> executor is SkyCoord's (`/skyexec`, F8/F9/F10) and the Discord bot is Osprey (`/bz`). This repo keeps the SkyBz mod
> (overlay, HUD, tracking); `backend-rs/`, `bot/` and `docker-compose.yml` stay only until the switch to SkyEngine.

> **Work in progress.** This README grows feature by feature. See [RESEARCH.md](RESEARCH.md) for the design and
> [SOUL.md](SOUL.md) for the conventions SkyBz follows.

## Parts

```
backend-rs/      Rust backend: Bazaar polling, history, scoring, order manager, REST + WebSocket, dashboard
shared/          Java: protocol, models, Bazaar tax maths
mod-core/        Java: the in-game client without Minecraft (state, UI), tested headless
minecraft-mod/   Fabric 26.3 adapter: overlay, HUD, keys, commands
bot/             Python Discord bot: remote control, alerts, profit
docs/            SCORING.md (how flips are scored), ORDERS.md (the order manager)
```

## Running it

Everything runs in Docker: PostgreSQL, the backend (dashboard and API on <http://127.0.0.1:8090>) and the Discord bot.

```bash
cp .env.example .env              # then fill it in: DATABASE_PASSWORD, ADMIN_TOKEN, and the bot's settings
docker compose up -d --build      # start (or update after a code change)
docker compose logs -f backend    # the backend's log
docker compose down               # stop (the data stays in the pgdata volume)
```

The bot stays stopped until `DISCORD_TOKEN` and `BOT_OWNER_ID` are set. Everything listens on 127.0.0.1 only;
Postgres is on `localhost:5433` for tools. Backup:
`docker compose exec -T postgres pg_dump -U skybz -Fc skybz > backups/skybz.dump` (`backups/` is gitignored).

## Development

```bash
docker compose up -d postgres                  # only the database (localhost:5433), then run the backend yourself:
docker compose stop backend && cd backend-rs && cargo run   # the backend (http://127.0.0.1:8090/health); reads ../.env
./gradlew -Pskybz.skipMod=true build           # shared + client core with tests (no Minecraft download)
./gradlew build                                # everything, including the mod jar
./gradlew spotlessApply                        # Java formatting
cd backend-rs && cargo fmt && cargo test       # Rust formatting and tests
```

Windows: Rust needs the Visual Studio C++ Build Tools (`winget install Microsoft.VisualStudio.2022.BuildTools`
with the C++ workload).

## Dashboard

Open <http://127.0.0.1:8090/> while the backend runs and sign in with the `ADMIN_TOKEN` from `.env` (kept in that
browser only), plus a name for the audit log. It is built into the backend: no separate install.

| Page | What it shows |
|---|---|
| Overview | Start / Pause / Stop / **Kill switch**, equity, purse, committed coins, slots, profit, win rate, the equity chart, open flips and live activity |
| Flips | Every scored product: filter, sort by any column, risk flags; click one for its order book, history, full flip breakdown, warnings and black/whitelist buttons |
| Orders | Open flips with buy and sell progress, reprices, expected profit, and Stop buying |
| History | Finished flips: items, average buy and sell, profit against what was expected, time taken |
| Profit | Profit for 24 h / 7 d / 30 d / all time, profit per day, and equity over 7 days (each with a table view) |
| Config | Every risk setting with help text (`10m`, `2%`...), the blacklist and the whitelist. Raising the budget, caps or order count asks to confirm |
| Logs | The backend's log (level and text filter), the activity feed, and the audit log with what each change changed |

It refreshes every 5 seconds. Like the API, it listens on 127.0.0.1 only by default.

## Minecraft mod

Fabric 26.3 (Java 25), with Fabric API. Build it with `./gradlew build`; the jar is
`minecraft-mod/build/libs/skybz-<version>+mc26.3.jar`. The mod runs on the same PC as the backend by default.

First time in game: `/skybz token <ADMIN_TOKEN from .env>` (or paste it in the window's Settings page). The token is
kept in `config/skybz/credentials.json`, apart from the other settings in `config/skybz/config.json`.

### The window (Right Control)

It fills most of the screen (up to 1000×600, scale follows the screen or set one in General). The pages are grouped
in a sidebar, which scrolls on small screens; every page scrolls and keeps its padding.

**Trading**

- **Overview:** Start / Pause / Stop / Kill (with a confirmation), equity, purse, coins in play, today and the last
  hour, the executor, and every open position with where its orders stand.
- **Positions:** each batch's buy and sell order, filled amounts, whether it is top of the book, matched or outbid,
  items ahead in the queue and an estimated fill time. Also has Stop buying.
- **Market:** SkyBz's ranked opportunities. Search, sort by profit/h, margin, flow, risk or score; pick one for its
  full scoring, then ★ it, open it in the Bazaar, open its price history (Coflnet, skyblock.bz or
  skyblock.finance) or set a price alert.
- **Watchlist:** the products you starred, with live prices and the flip after your tax; open or set an alert.
- **My orders:** your own Bazaar orders (read from Manage Orders and chat), each marked top / matched / outbid /
  filled against the market.
- **Price alerts:** "instant buy / instant sell price rises to / falls to X", once or repeating (a repeating alert
  re-arms only after the price has moved back). Fired alerts land in an inbox and as a chat line, toast and sound.
- **Activity:** what the backend did.

**Automation**

- **Executor:** mode, what it sees, going live, and an inventory card: free slots, the stash, items waiting to be
  listed and items still in part-filled orders, with a Pick up stash now button.
- **Limits & pacing:** every number typed freely (`5m`, `650`, `2.5`), with Apply / Revert: most per order, purse
  reserve, commands per hour, off after N failures, the wait before a click and its ± variance in ms, the gap
  between commands and its ± in seconds (or a preset: Quick, Human, Careful, Slow), menu step and Assist timeouts,
  the Assist ping, recording menus, and the stash (pick it up automatically, at how many free slots).
- **Strategy:** the backend's trading rules (budget, slots, batches per product, Flip Order, margins, timings,
  white/blacklist), edited and saved in game. Paper and live each keep their own.

**Settings**

- **HUD:** layout (compact, normal, detailed or the full-height dock), side, dock width, offsets, scale, rows and
  which sections show.
- **Bazaar menus:** the overlays (panel, slot colours, tooltip lines, side, scale), instant-trade protection and the
  price-history site.
- **Alerts & chat:** sounds, toasts, outbid lines, and chat cleanup (hide "[Bazaar] Submitting…" progress lines;
  optionally the stash reminder).
- **General:** connection, window scale, theme, Bazaar tax (1.25 / 1.125 / 1 %), the daily limit and the keys.

### The HUD

**Chips** (the default): one line of small status chips in a corner (live or paper and the state, today's profit,
the daily limit, slots, the executor when it is on) plus a chip for each thing that needs you (kill switch, executor
fault, executor off while live, no Cookie Buff, a nearly full inventory, outbid orders, stale market data), with the
toasts under them. Everything else lives in the window. The other layouts below are still in Settings → HUD and on the
cycle key.

The **dock** layout is a full-height panel on the right (or left) of the screen, since a flipping
client is not playing. It shows PAPER/LIVE and mode, equity and gain, today with win rate, the last hour, purse and
coins in play, slots, bought today, the daily limit (15B by default) as a bar, warnings (kill switch, executor fault,
live with the executor off, no Cookie Buff, stale data); open positions with buy and sell bars, standing, items
ahead and fill time; the executor; inventory and stash; your own orders; the watchlist; the best opportunities; and
recent activity. With **Both sides** on (the default) the account and positions sit on one side and the rest on the
other, which by default **replaces the scoreboard** with the same lines (or starts below it if you keep it). The
HUD hides while any menu is open, so it never covers a Bazaar menu, and its background opacity is a setting (the
window's and the Bazaar panels' have their own). Sections that do not fit are cut from the bottom with a "+N more" line. Toasts for sales,
stop-losses, fills, outbids, alerts and errors stack beside it. The corner layouts (compact, normal, detailed) are
still there.

### Bazaar menu overlays

Like SkyFlip's auction overlays, a panel beside Hypixel's Bazaar menus:

- **Product page:** best buy and sell orders, spread, the flip at the top of the book with profit per item after
  tax, flow per hour, SkyBz's score, risk and warnings, and the best way to sell what you hold (instant or offer).
- **Manage Orders:** each order coloured on its slot (green top, yellow matched, red outbid, blue filled), with
  counts, coins in orders, the price to beat and its place in the queue in its tooltip.
- **Order options:** for the order you clicked, the Flip Order price and the profit after tax.
- **Amount / price / confirm screens:** suggested prices (top, match), margins and break-even, and a check of what
  you are about to confirm.
- **Category pages:** products worth flipping are highlighted.
- **Instant-trade protection:** Sell Instantly, Buy Instantly, Sell Inventory Now and Sell Sacks Now need 3 clicks
  within 2 s when they are worth 1M or more (both numbers in Bazaar menus).
- **Ctrl+Shift+click** any product opens its price history in your browser (after the game's link prompt).
- The footer shows how much of the daily limit you have used.

Outbid and filled alerts work for your own orders too, from Manage Orders and the Bazaar chat messages.

### Part-filled orders and a full inventory

Cancelling or re-bidding a part-filled buy order makes Hypixel hand over what it already bought, and what does not
fit goes to your stash. SkyBz handles it the way the big mods do, and a bit more:

- The mod reports your free inventory slots and the stash count (read from Hypixel's stash messages) to the
  backend with every heartbeat.
- **A re-bid is held back when its claim would not fit** (items ÷ 64 slots > free slots). The order keeps filling
  meanwhile and is flipped as normal when it fills; you get one "Holding the re-bid" notice. Cancelling an old or
  risky order waits too. Only an explicit Stop buying goes ahead regardless.
- **Claimed items are listed straight away**, while the flip's buy order is still running, so they leave the
  inventory instead of piling up.
- A buy claim into a full inventory (0 free slots) is refused without clicking.
- **The stash is picked up between commands** (`/pickupstash`) whenever it holds something and you have at least 4
  free slots (Limits & pacing), at most every 45 s. The *Pick up the stash* key (unbound) closes the menu and does
  it by hand.

### Keys (Options → Controls → SkyBz)

| Key | Does |
|---|---|
| Right Control | Opens the window |
| F7 | Trading: start / pause |
| O | Opens Manage Orders |
| (unbound) | Show/hide the HUD, HUD layout (compact / normal / detailed / dock), trading stop, kill switch (press twice), open the Bazaar, pick up the stash |

Start/pause and the kill switch also work inside menus. The executor's keys (F8, F9, F10) are SkyCoord's.

| Command | Does |
|---|---|
| `/skybz` | Opens the window (`/skybz positions`, `market`, `watchlist`, `myorders`, `alerts`, `activity`, `executor`, `strategy`, `hud`, `menus`, `chat`, `settings` open that page) |
| `/skybz status` | Mode, equity, profit today and open flips in chat |
| `/skybz start` / `pause` / `stop` | Controls the order manager |
| `/skybz kill confirm [reason]` | Kill switch (plain `/skybz kill` only explains) |
| `/skybz resetkill` | Lifts the kill switch; stays stopped |
| `/skybz token <token>` / `url <url>` | Connection settings |
| `/skybz hud on` / `off` | The overlay |
| `/skybz exec` | The executor's state as the backend sees it (SkyCoord switches it: `/skyexec`) |
| `/skybz exec record on` / `off` | Logs every menu and chat line to `config/skybz/menus.log` |
| `/skybz exec maxorder <coins>` / `reserve <coins>` | Your own limits, like `5m` |

Commands from the game are written to the audit log as your player name (or the Settings audit name), from
`minecraft`. SkyBz itself never clicks or sends anything to Hypixel but the commands you press.

## Live trading (the executor)

**The executor, its limits and pacing, the staff checks and the breaks are part of SkyCoord now**
([SkyCoord](https://github.com/Aaryan-N/SkyCoord)): SkyBz is the overlay, the HUD and the tracking, and its Executor
page shows what the backend last heard from SkyCoord's executor. SkyCoord took over SkyBz's executor settings on its
first start (`config/skycoord/bazaar.json`) and uses SkyBz's backend URL and token unless that file sets its own.
What follows describes how the executor behaves, wherever it runs.

Paper trading is the default and needs nothing in game. Live trading means the backend's orders are carried out in
your Hypixel client by the **executor**, which opens the Bazaar menus and clicks through them like a player
would. **Hypixel counts this as macroing: it can get the account banned or the profile wiped.** Use it at your own
risk, and stay at the keyboard.

How it works: the backend queues one command at a time (place, reprice, cancel, claim, sell instantly, or read
Manage Orders); the mod polls for it, does it in game, and reports what Hypixel showed and said.

**Where every order is.** Besides each command's own answer, the mod sends the backend every Bazaar message that no
command caused, numbered so none is applied twice: Hypixel's "Your Buy Order for 64x … was filled!" (the order is
marked filled at once and Flip Order follows), and anything you do by hand. A buy order you cancel is matched by its
refund (the coins say how many were still unfilled), a sell offer by the items returned, a hand claim by its amount
and price, and SkyBz takes them off its books or counts them instead of losing track. A message it cannot match to
exactly one of its orders makes it read Manage Orders, which it also does every minute while orders are open. Orders
you place by hand are noted and left alone. Only an order that is missing from Manage Orders twice with no message to
explain it stops everything (below).

Safety, in layers:

- **It paces itself like a player** (SkyFlip AutoBuy's delays): each click, sign and command waits 650 ms ± 250 ms
  (a fresh random draw every time) counted from the moment its menu appeared, and commands are 4 s ± 2.5 s apart.
  Set in `config/skycoord/bazaar.json`.
- **Staff checks** (SkyCoord's, for both sides): everything switches off at once, with an alarm, when the camera
  turns without your mouse, a block appears next to you, you are caged, the hotbar slot or a menu changes without a
  key press, or you are teleported. Your own keys and mouse explain anything for 3 seconds; Hypixel's announced
  reboot transfers ("Evacuating to Hub…"), the executor's own /privateisland and Bazaar menus do not count. The
  alarm names the menu that set it off.
- **Breaks** (SkyCoord's): log out, log back in, go to your island and carry on. Being sent to the AFK lobby logs
  out for 5 minutes the same way.
- **The mod checks before every click**, with limits the backend cannot change: most coins per buy order (default
  5M), a purse reserve it never goes below (default 1M), and commands per hour (120). On the confirm screen it checks
  the price, amount, total and product against the command, and closes the menu if anything differs. A sell offer
  lists every one of the item in your inventory (Hypixel's rule): with fewer than ordered it lists those and the
  backend holds the rest back; with more it refuses.
- **It fails closed.** Every step has a deadline. An unexpected menu, a closed menu or a Hypixel refusal ends the
  command. When it cannot tell whether something happened (no "Setup!" message after the click, say), it answers
  *unknown* and the backend **settles it from Manage Orders** at the next read instead of stopping. The same goes
  for a command unanswered for 2 minutes, a relaunched game or a restarted backend. Orders you cancelled or claimed
  by hand, and items you sold or moved, are noticed at two reads in a row and closed as handled in game. Items sold
  by hand while your stash holds anything are not noticed: close that one flip with
  `POST /api/v1/flips/{id}/forget`, which leaves the others running.
- **Liquidate** (window, dashboard, Discord, `/skybz liquidate`): buys nothing more, sells everything at the best
  price above break-even, collects it, and stops by itself once Manage Orders is empty.
- **Bazaar Flipper:** set `BAZAAR_FLIPPER_LEVEL` (0 to 2) in `.env` for your account upgrade: it sets the tax rate
  and the order slots (14, 21 or 28).
- **Live has its own, smaller risk limits**, used instead of the paper ones while live. Defaults for a fresh
  install: 20M budget, 4M per product, 6 order slots, one new batch per market update, 2 batches per product,
  orders of at most 4,480 items, 4% minimum margin, risk at most 20%, 6% stop-loss, at least 60 items an hour, 250k
  smallest order, 100M bought per day, re-bids at most once a minute (no cap on how many), Flip Order on. Limits
  already saved are kept; change them on the Strategy page in game or the dashboard's Config page while live.
- **Flip Order:** a filled buy order is opened with a right click in Manage Orders (a left click would claim it),
  then Order options → Flip Order → the price. In Assist the executor stops at Order options and asks you to click
  Flip Order and type the price it names.
- **Hypixel's price warning:** if Hypixel shows its extra confirmation for a price far from the usual one, the
  executor stops with a fault instead of clicking through it. Close it, check Manage Orders, then Resume.
- **Switching needs a clean slate:** SkyBz stopped, no flips open, the database on, and the executor connected in
  SkyBlock in Assist or Auto. Live never starts by itself, also not after a restart.
- **F10** (rebindable, works inside menus) switches the executor off at once; `/skyexec auto|assist|off` too. Its
  journal is in `config/skycoord/bazaar/`.

Executor modes: **Off** (default at every game start); **Assist**: it opens the menus and types the amount and price,
and *you* click the final confirm of every new order and instant sell (claims, cancels and reading orders are
automatic); **Auto**: it clicks those too.

**Before trusting it.** The menu titles, button names and chat messages it looks for are written from memory of
Hypixel's Bazaar and have not been checked in game yet. First turn on `/skybz exec record on`, open the Bazaar by hand
(a product, Create Buy Order through to the confirm screen and back out, Manage Orders), then compare
`config/skybz/menus.log` with `mod-core/src/main/java/dev/skybz/client/exec/BazaarText.java`, where all of those words
live. Then run in **Assist** with the conservative limits for a while before **Auto**.

Steps: start the backend; in game `/skybz exec assist`; on the dashboard (or the window's Executor page, or Go live
under the Discord `/status`) **Go live**; then **Start**.

## Discord bot

The bot is SkyBz's remote control. It answers **only you** (`BOT_OWNER_ID`) and anyone on `BOT_ALLOWED_USER_IDS`;
everyone else is refused and logged. Every change goes through the backend, which writes it to the audit log with
your Discord name. Replies are only visible to you.

### Setup

1. Create an application at <https://discord.com/developers/applications>, add a bot, and copy its token.
2. Invite it with the `bot` and `applications.commands` scopes and the Send Messages and Embed Links permissions.
3. In `.env`: `DISCORD_TOKEN`, `BOT_OWNER_ID` (your user id: Discord settings → Advanced → Developer Mode, then
   right-click your name → Copy User ID), optionally `BOT_ALLOWED_USER_IDS` and `BOT_NAME`. The bot shares the
   backend's `ADMIN_TOKEN`.
4. Run it next to the backend:

```bash
cd bot
python -m venv .venv && .venv/Scripts/pip install -r requirements.txt   # .venv/bin/pip on Linux/macOS
set -a; . ../.env; set +a; .venv/Scripts/python -m skybz_bot
```

Without a token or owner id the bot prints why and exits.

### Commands

Seven commands, each opening a menu of buttons, selects and short forms (all private to you):

| Command | What it opens |
|---|---|
| `/status` | The dashboard: mode, slots, equity, profit today, market age, the executor and its free slots. Buttons: Start / Pause / Stop / **Kill** / Refresh, Go live / Back to paper (going live asks to confirm), Reset kill switch, Resume executor (after checking Manage Orders). An "Open a page…" menu reaches every other page |
| `/market [product] [count]` | The best flips (prices, margin, profit/hour, cycle, risk flags) with a product picker and an "Any product…" search; with a product (autocompletes), its order book, history, full breakdown and warnings |
| `/orders` | Open flips and their orders; "Stop buying on…" (what it bought is still sold); History and Profit buttons |
| `/settings` | Every risk setting: pick one, type the value in a form (raising the budget, caps or order count asks to confirm); Blacklist and Whitelist buttons open lists with Add…, Remove… and Clear |
| `/feed` | In a server: the feed channel (pick one), Feed off, which events are posted, the big-flip threshold and digest hour. In DMs: which alerts come to your DMs. DM alerts on/off in both |
| `/diagnostic` | Backend version, uptime, database, market poller timings and errors; the audit log (who changed what, from where, including refused attempts) |
| `/kill [reason]` | **Kill switch** (asks to confirm): cancel every order and block trading until reset. Kept as its own command so it is one step away |

## Staying safe

Hypixel does not allow macros or automated actions. Automatic order placement is that kind of automation and can get
an account banned or a profile wiped. SkyBz starts in **dry run** (paper trading, no game interaction), and live
trading only happens if you switch the executor on in game *and* switch the backend to live yourself. See
[Live trading](#live-trading-the-executor).

## License

MIT. See [LICENSE](LICENSE).
