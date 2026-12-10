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

## Development

```bash
docker compose up -d postgres                  # the database (localhost:5433)
cd backend-rs && cargo run                     # the backend (http://127.0.0.1:8090/health); reads ../.env values from the environment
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

- **Right Control** (rebindable under Controls → SkyBz) opens the window: **Overview** (Start / Pause / Stop /
  Kill switch with a confirmation, equity, purse, committed coins, today's profit, open flips), **Orders** (buy and
  sell progress, Stop buying), **Flips** (the backend's top 100, the ones being traded marked `*`), **Activity** and
  **Settings** (address, token, audit name, overlay corner and rows, toasts, theme).
- **Overlay** in a corner of the screen: mode and PAPER/LIVE, equity and its change, today's profit, slots and the first
  open flips with buy (teal) and sell (green) progress. Toasts for sales, stop-losses, errors and kill switch changes.

| Command | Does |
|---|---|
| `/skybz` | Opens the window (`/skybz orders`, `flips`, `activity`, `settings` open that page) |
| `/skybz status` | Mode, equity, profit today and open flips in chat |
| `/skybz start` / `pause` / `stop` | Controls the order manager |
| `/skybz kill confirm [reason]` | Kill switch (plain `/skybz kill` only explains) |
| `/skybz resetkill` | Lifts the kill switch; stays stopped |
| `/skybz token <token>` / `url <url>` | Connection settings |
| `/skybz hud on` / `off` | The overlay |

Commands from the game are written to the audit log as your player name (or the Settings audit name), from
`minecraft`. This version only talks to the backend: it sends nothing to Hypixel and never clicks in menus.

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
| `/dryrun paper\|live` | Paper trading, or live (asks to confirm; refused until the in-game executor exists) |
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
| `/feed events` | Pick events: openings, fills, sales, stop-losses, big flips, control changes, health, alerts, digest |
| `/feed dm on\|off` | Alerts to your DMs too (`/feed events` in DMs picks which) |
| `/feed threshold <coins/h>` · `/feed digest <hour>` | Big-flip threshold; daily digest hour (UTC) |
| `/audit [count]` | Who changed what, from where, including refused attempts |
| `/diagnostic` | Backend version, uptime, database, market poller timings and errors |

## Staying safe

Hypixel does not allow macros or automated actions. Automatic order placement is that kind of automation and can get
an account banned or a profile wiped. SkyBz starts in **dry run** (paper trading, no game interaction), and live
trading only happens if you turn it on yourself.

## License

MIT. See [LICENSE](LICENSE).
