# SkyBz

SkyBz is a Hypixel SkyBlock **Bazaar flipper**: it watches the Bazaar, scores spread flips after tax, and runs your buy
orders and sell offers for you, in **paper-trading mode by default**. It is SkyFlip's sibling: same stack, same
conventions, but a completely separate program.

> **Work in progress.** This README grows feature by feature. See [RESEARCH.md](RESEARCH.md) for the design and
> [SOUL.md](SOUL.md) for the conventions SkyBz follows.

## Parts

```
backend-rs/      Rust backend: Bazaar polling, history, scoring, order manager, REST + WebSocket, dashboard
shared/          Java: protocol, models, Bazaar tax maths
mod-core/        Java: the in-game client without Minecraft (state, executor, UI), tested headless
minecraft-mod/   Fabric 26.3 adapter: overlay, Bazaar executor, keys, commands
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

It fills most of the screen; its scale follows the screen (or set one in Settings).

- **Overview:** Start / Pause / Stop / Kill (with a confirmation), equity, purse, coins in play, today and the last
  hour, the executor, and every open position with where its orders stand.
- **Positions:** each batch's buy and sell order, filled amounts, and whether it is top of the book, matched or
  outbid. Also has Stop buying.
- **Market:** SkyBz's ranked opportunities. Search them and sort by profit/h, margin, flow, risk or score; pick one
  to see its full scoring (fill times, competition, rejections, warnings, 7-day median).
- **My orders:** your own Bazaar orders (read from Manage Orders and chat), each marked top / matched / outbid /
  filled against the market.
- **Activity:** what the backend did.
- **Executor:** mode, what it sees, going live, and your limits: most per order, purse reserve, commands per hour,
  click pace (preset; exact delays on Settings), menu step and Assist timeouts, off after N failures, the Assist ping, and recording menus.
- **Strategy:** the backend's trading rules (budget, slots, batches per product, Flip Order, margins, timings,
  white/blacklist), edited and saved in game. Paper and live each keep their own.
- **Settings:** connection, window scale and theme; the HUD (layout, scale, corner, offsets, sections); the Bazaar
  overlays (panel, slot colours, tooltip lines, side, scale); alerts (outbid in chat, sounds, toasts); your Bazaar
  tax (1.25 / 1.125 / 1 %).

### The HUD

Shown in a corner (compact, normal or detailed): PAPER/LIVE and mode, equity and gain, today, slots, purse, coins in
play and the last hour; warnings (kill switch, executor fault, live with the executor off, no Cookie Buff, stale
data); open positions with buy and sell bars and their standing; the executor; your own orders; the best
opportunities now. Toasts for sales, stop-losses, fills, outbids and errors.

### Bazaar menu overlays

Like SkyFlip's auction overlays, a panel beside Hypixel's Bazaar menus:

- **Product page:** best buy and sell orders, spread, the flip at the top of the book with profit per item after
  tax, flow per hour and SkyBz's score, risk and warnings.
- **Manage Orders:** each order coloured on its slot (green top, yellow matched, red outbid, blue filled), with
  counts, coins in orders, and the price to beat in its tooltip.
- **Order options:** for the order you clicked, the Flip Order price and the profit after tax.
- **Amount / price / confirm screens:** suggested prices (top, match), margins and break-even, and a check of what
  you are about to confirm.
- **Category pages:** products worth flipping are highlighted.

Outbid and filled alerts work for your own orders too, from Manage Orders and the Bazaar chat messages.

### Keys (Options → Controls → SkyBz)

| Key | Does |
|---|---|
| Right Control | Opens the window |
| F7 | Trading: start / pause |
| F8 | Executor: Assist on/off |
| F9 | Executor: Auto (press twice within 3 s) |
| F10 | Executor off, at once |
| O | Opens Manage Orders |
| (unbound) | Show/hide the HUD, HUD layout, trading stop, kill switch (press twice), open the Bazaar |

The executor keys, start/pause and the kill switch also work inside menus.

| Command | Does |
|---|---|
| `/skybz` | Opens the window (`/skybz positions`, `market`, `myorders`, `activity`, `executor`, `strategy`, `settings` open that page) |
| `/skybz status` | Mode, equity, profit today and open flips in chat |
| `/skybz start` / `pause` / `stop` | Controls the order manager |
| `/skybz kill confirm [reason]` | Kill switch (plain `/skybz kill` only explains) |
| `/skybz resetkill` | Lifts the kill switch; stays stopped |
| `/skybz token <token>` / `url <url>` | Connection settings |
| `/skybz hud on` / `off` | The overlay |
| `/skybz exec` | The executor's state, your limits and the backend's |
| `/skybz exec off` / `assist` / `auto confirm` | Switches the executor (plain `auto` only explains) |
| `/skybz exec record on` / `off` | Logs every menu and chat line to `config/skybz/menus.log` |
| `/skybz exec maxorder <coins>` / `reserve <coins>` | Your own limits, like `5m` |

Commands from the game are written to the audit log as your player name (or the Settings audit name), from
`minecraft`. With the executor off (the default at every start) the mod sends nothing to Hypixel and never clicks.

## Live trading (the executor)

Paper trading is the default and needs nothing in game. Live trading means the backend's orders are carried out in
your Hypixel client by the mod's **executor**, which opens the Bazaar menus and clicks through them like a player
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
  Change both on the Settings page or with the pace presets on the Executor page.
- **Staff checks** (SkyFlip AutoBuy's, all on): the executor switches off at once, with an alarm, when the camera
  turns without your mouse, a block appears next to you, you are caged, the hotbar slot or a menu changes without a
  key press, or you are teleported. Your own keys and mouse explain anything for 3 seconds; Hypixel's announced
  reboot transfers ("Evacuating to Hub…") and the executor's own /privateisland do not count.
- **Rest cycle** (off by default, Settings page): run for 240 ± 30 minutes, log out for 120 ± 20, log back in, go to
  your island and switch the executor back on in the same mode. Being sent to the AFK lobby logs out for 5 minutes
  the same way.
- **The mod checks before every click**, with limits the backend cannot change: most coins per buy order (default
  5M), a purse reserve it never goes below (default 1M), and commands per hour (120). On the confirm screen it checks
  the price, amount, total and product against the command, and closes the menu if anything differs. A sell offer
  needs exactly the order's amount of the item in your inventory (Hypixel lists all of it).
- **It fails closed.** Every step has a deadline. An unexpected menu, a closed menu or a Hypixel refusal ends the
  command. When it cannot tell whether something happened (no "Setup!" message after the click, say), it answers
  *unknown* and the backend **stops sending anything** until you check Manage Orders in game and press **Resume**
  (window, dashboard or `/resume`). The same happens when a command goes unanswered for 2 minutes, or when one of
  SkyBz's orders goes missing from Manage Orders twice (cancelled by hand?).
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
- **F10** (rebindable, works inside menus) switches the executor off at once. Its journal is in
  `config/skybz/executor-journal.jsonl`.

Executor modes: **Off** (default at every game start); **Assist**: it opens the menus and types the amount and price,
and *you* click the final confirm of every new order and instant sell (claims, cancels and reading orders are
automatic); **Auto**: it clicks those too.

**Before trusting it.** The menu titles, button names and chat messages it looks for are written from memory of
Hypixel's Bazaar and have not been checked in game yet. First turn on `/skybz exec record on`, open the Bazaar by hand
(a product, Create Buy Order through to the confirm screen and back out, Manage Orders), then compare
`config/skybz/menus.log` with `mod-core/src/main/java/dev/skybz/client/exec/BazaarText.java`, where all of those words
live. Then run in **Assist** with the conservative limits for a while before **Auto**.

Steps: start the backend; in game `/skybz exec assist`; on the dashboard (or the window's Executor page, or `/dryrun
live`) **Go live**; then **Start**.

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

| Command | What it does |
|---|---|
| `/status` | Mode, slots, equity, profit today, market age, with Start / Pause / Stop / **Kill** / Refresh buttons |
| `/start` · `/pause` · `/stop` | Trade; open nothing new but keep selling; touch nothing |
| `/kill [reason]` | **Kill switch** (asks to confirm): cancel every order and block trading until reset |
| `/resetkill` | Turn the kill switch off (asks to confirm); stays stopped until `/start` |
| `/dryrun paper\|live` | Paper trading, or live through the in-game executor (asks to confirm; needs it connected, SkyBz stopped and no open flips) |
| `/resume` | Clear an executor fault after checking Manage Orders in game (asks to confirm) |
| `/flips [count]` | Best flips right now: prices, margin, profit/hour, cycle, risk flags |
| `/product <id>` | Order book, history, the flip's full breakdown and warnings (autocompletes) |
| `/orders` | Open flips and their orders |
| `/cancel <flip>` | Stop buying on one flip; what it bought is still sold (autocompletes) |
| `/history [count]` | Finished flips with profit |
| `/profit` | Profit for 24 h, 7 d, 30 d and all time, daily and equity sparklines |
| `/config show` · `/config set <setting> <value>` | Risk settings; raising the budget, caps or order count asks to confirm |
| `/blacklist add\|remove\|list\|clear` | Products never traded |
| `/whitelist add\|remove\|list\|clear` | When not empty, the only products traded |
| `/feed channel <#channel>` · `/feed off` | Where this server's feed goes |
| `/feed events` | Pick events: openings, fills, every executor action (placed, re-bid, cancelled, claimed), staff checks and rest breaks (on by default, also in DMs), sales, stop-losses, big flips, control changes, health, alerts, digest |
| `/feed dm on\|off` | Alerts to your DMs too (`/feed events` in DMs picks which) |
| `/feed threshold <coins/h>` · `/feed digest <hour>` | Big-flip threshold; daily digest hour (UTC) |
| `/audit [count]` | Who changed what, from where, including refused attempts |
| `/diagnostic` | Backend version, uptime, database, market poller timings and errors |

## Staying safe

Hypixel does not allow macros or automated actions. Automatic order placement is that kind of automation and can get
an account banned or a profile wiped. SkyBz starts in **dry run** (paper trading, no game interaction), and live
trading only happens if you switch the executor on in game *and* switch the backend to live yourself. See
[Live trading](#live-trading-the-executor).

## License

MIT. See [LICENSE](LICENSE).
