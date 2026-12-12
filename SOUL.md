# The soul of SkyFlip, and what SkyBz inherits

SkyBz is SkyFlip's sibling: a Bazaar flipper built with the same tools, conventions and quality bar as
[SkyFlip](https://github.com/Aaryan-N/Skyblock_Enhanced_AH_Sniping) (the Auction House sniper, with its Discord bot
**Talon**) and its companion [SkyFlip AutoBuy](https://github.com/Aaryan-N/SkyFlipMacro). Both were studied read-only
(fresh clones of `main`; nothing in either repo was changed). Versions read: SkyFlip 1.9.35, AutoBuy 0.6.8.

## 1. Tech stack, layout, build

**SkyFlip** is one repo with four parts:

| Part | Language / libs | Role |
|---|---|---|
| `engines/bazaar/` in SkyCoord (was `backend-rs/`) | Rust 2021, tokio, axum 0.8 (REST + WebSocket), reqwest (rustls), tokio-postgres + deadpool, redis (optional), parking_lot, dashmap, tracing, mimalloc | Polls Hypixel, keeps market state in memory, values items, finds flips, serves `/api/v1` and `/ws/v1`, admin API for Talon, metrics. A separate Cargo project, not part of Gradle. |
| `shared/` | Java 21, Gson, no I/O | Wire protocol (`Envelope`, `MessageType`, DTOs), models, filters, fee maths. |
| `mod-core/` | Java 21, no `net.minecraft.*` imports | The whole client: networking state machine, config, ledger, immediate-mode UI, every page. Tested headless. |
| `minecraft-mod/` | Java 25, Fabric 26.3 (Loom, Loader 0.19.5, Fabric API 0.161.0+26.3) | Thin adapter: `McCanvas`, screen, HUD, keybinds, `/skyflip` commands. Version-fragile calls isolated in `McCompat`. |
| `talon/` | Python 3.12, discord.py 2.6, aiohttp | The Discord bot. |

**AutoBuy** follows the same split with two Gradle modules: `core/` (Java 21, no Minecraft; config, execution state
machine, journal, simulation, UI) and `minecraft-mod/` (Java 25 Fabric adapter, `MinecraftPort implements GamePort`).

Build and run:

- Gradle 9.x wrapper checked in; `./gradlew build`; `-Pskyflip.skipMod=true` (or `SKYFLIP_SKIP_MOD=1`) builds
  without downloading Minecraft. Spotless (`removeUnusedImports`, trailing whitespace, final newline) as a CI gate.
- In SkyCoord: `cd engines/bazaar && cargo test` / `cargo fmt --check`; release profile `lto = "thin"`, `codegen-units = 1`.
- `docker compose up -d` runs backend + PostgreSQL + Redis + Talon; an optional Caddy compose file adds HTTPS.
- GitHub Actions: CI (Rust, Java core, mod jar, container image), Release (tagged), Security (CodeQL, dependency
  review, `scripts/check-secrets.sh`). Dependabot for Gradle, Actions and Docker.
- Version in `gradle.properties` (`skyflip_version`, `protocol_version`), release notes under `.github/release-notes/`.

## 2. Coding style and patterns

- **Pure core, thin adapters.** Anything that touches Minecraft lives in one small module behind an interface
  (`Canvas`, `GamePort`, `McCompat`). Everything else is testable headless, including the UI, which renders the README
  screenshots from the real code (`renderUiPreviews`, `Java2DCanvas`).
- **No clocks in logic.** Market, valuation and flip code never read the clock; every call takes `now`. That is what
  makes the backtester/replay possible without look-ahead. SkyBz keeps this rule.
- **Single writer.** One ingest thread mutates market state; readers get snapshots (`Arc<HashMap>` swapped under an
  `RwLock`). On the client, network callbacks post to an inbox drained on the game thread.
- **Explicit state machines** with transition tables that throw on illegal moves (`ExecutionState.requireNext`,
  `FlipLifecycle`). Terminal states are never retried.
- **Fail closed.** Unknown config keys, wrong types, malformed frames, version mismatches, a corrupt journal: all
  disable execution rather than guess. Write-ahead journal (atomic replace, fsync) before any click that spends coins.
- **Degrade, don't die.** Optional dependencies (DB, Redis, Coflnet) degrade with a status flag; live flips carry on.
- **Naming.** Java: `dev.skyflip.<module>` packages, nouns for services (`FlipTracker`, `AlertQueue`,
  `PurseCeiling`), records for value types. Rust: `snake_case` modules by domain (`market/`, `flip/`, `valuation/`,
  `provider/`, `persistence/`), structs named like their Java ancestors. AutoBuy's Java is written dense (few spaces,
  long lines); SkyFlip's is conventional. Comments explain *why*, in plain English, often in full sentences.
- **Docs are product.** README in plain language with real screenshots; a `docs/` folder with ARCHITECTURE,
  CONFIGURATION, DEVELOPMENT, SECURITY, TROUBLESHOOTING, one page per subsystem. Tables for settings and commands.

## 3. Config, logging, errors, secrets

- **Backend config:** environment variables only (`AppConfig::from_env`), same names as the old Java backend,
  documented in `.env.example` with placeholder values and generation hints (`openssl rand -hex 24`).
- **Client config:** strict JSON under `config/<mod>/` (`config.json` with no secrets, credentials in a separate
  600-permission file, journal in its own file). A one-second watcher notices edits; reload validates the whole file
  and never restores an armed state. In-game forms accept coin shorthand (`50M`, `1.2B`).
- **Logging:** `HH:mm:ss.SSS LEVEL [CATEGORY  ] message`, categories as tracing targets (INGEST, PROVIDER, FLIP,
  API, AUTH, ...); `LOG_FORMAT=json` for one JSON object per line. `Log.sanitize` strips CR/LF and redacts tokens.
- **Errors:** typed errors at boundaries (`BackendError(status, message)` in Talon), user-facing messages say what
  happened and what to do. Outbound HTTP honours 429 / `Retry-After`, caps body size, sends an identifying User-Agent.
- **Secrets:** `.env` git-ignored (`.env`, `.env.*`, `!.env.example`, `*.pem`, `*.key`), CI secret scan.

## 4. Talon (the Discord bot)

- `python -m talon`; `config.load()` reads env (`DISCORD_TOKEN`, `TALON_OWNER_IDS`, backend URL, admin token).
  With no token it prints one line and exits 0, so compose leaves it stopped instead of crash-looping.
- `api.py`: a small `Backend` class over aiohttp hitting the backend's **admin API** with `X-Admin-Token`, plus an
  ASCII-sanitised `X-Operator` header naming who acted. Talon never touches the game directly: backend relays.
- `bot.py`: `discord.Client` + `app_commands.CommandTree`, all commands registered in `register_commands`, guild-only,
  `operator_only()` check (owner ids, Manage Server, or the operator role from `/setup`), player autocomplete,
  a global `on_command_error` that turns `BackendError` into an ephemeral ⚠️ message and check failures into 🚫.
- `embeds.py`: palette constants (GOLD, CYAN, GREEN, RED, AMBER, SLATE, rarity colours), helpers (`coins()` with
  K/M/B, `parse_coins()`, `duration()`, `ts()` Discord timestamps, `bar()`, `sparkline()`), `base()` sets footer
  "Talon · SkyFlip" and timestamp; one function per embed (`bought`, `sold`, `profit`, `diagnostics`, `status`, ...).
- `views.py`: persistent views and modals. Dangerous actions use a `ConfirmModal` where you type **CONFIRM**.
  Feed buttons use `custom_id = "talon:<area>:<action>:<arg>"` and are dispatched in `on_interaction`, so they keep
  working after a restart.
- `feed.py`: long-polls `/admin/activity?after=<seq>` with a boot id to detect backend restarts; batches big flips
  every 12 s, health transitions (down/up, engine, DB), profit milestones, daily digest at a chosen UTC hour.
- `store.py`: one JSON file in the data volume, written atomically (`mkstemp` + `os.replace`) under an asyncio lock.
- Rotating presence every 30 s from live stats. `/diagnostics` shows p50/p95/p99 latencies, memory, DB size, errors.
- Dockerfile: `python:3.12-slim`, non-root uid 10001, `/data` volume.

## 5. GUI and in-game parts

- **SkyFlip mod:** Right Shift opens an immediate-mode window (`SkyFlipUi` on a `Canvas`) with sidebar pages
  (Dashboard, Flips, Holdings, History, Profit, Market, Mayor, Settings, Diagnostics...). HUD chips top-left, toasts via a
  single `AlertQueue` (priority, de-dup, fold-over), panels drawn *beside* Hypixel's menus (buy helper, sell assistant).
  Themes with high-contrast and colour-blind palettes. Keybinds (B, C, V) and `/skyflip` client commands.
- **AutoBuy:** F9 menu with Dashboard, Queue, Rules, Capital, Session, History, Diagnostics, Settings and a **STOP
  ALL** button on every page; F8 arm/disarm, **F10 emergency stop**. Modes OFF → MONITOR → ASSIST → AUTOBUY; starts
  in MONITOR; arming is manual each session and never restored from disk. Execution through `GamePort`: reads menu
  slots by title and button name (never pixel coordinates), clicks with `handleContainerInput(PICKUP)` only after
  re-verifying container id + revision, one click per state. Guards: `permittedServers`, Booster Cookie check, purse
  read from the scoreboard with a `PurseCeiling` so a stale scoreboard cannot fund two buys, staff-check detectors
  (rotation, blocks, cage, hotbar/menu, teleport) that disarm and alarm, rest cycle, anti-AFK, island return,
  `/autobuy resolve|settle|reset` for explicit reconciliation. `SimulatedExecutor`, `ReplayRunner`, `Benchmark`.
- **Link to SkyFlip:** AutoBuy reads SkyFlip's socket through Fabric's object share (`skyflip:link`), read-only.
  SkyBz does **not** do this: it is standalone.

## 6. Reuse map for SkyBz

**Copy and adapt (as-is or nearly):**

- Gradle layout, wrapper, Spotless, `skipMod` switch, Fabric 26.3 toolchain pins, CI/Release/Security workflows,
  `check-secrets.sh`, `.gitignore`, `.env.example` style.
- Rust: logging format (`log.rs`), env config pattern, HTTP provider with 429 handling, `ttl_cache`, `bounded`
  queues, axum app skeleton, health/ready/metrics, admin-token auth (constant-time compare), activity log with boot
  id + sequence for long-poll, `bazaar.rs` (a starting point: it already parses products and does a naive spread
  score), mayor service (Derpy etc.), NEU recipes (`services/craft.rs`) for craft flips later.
- Java: `Canvas`/`Ui`/`Theme`/`Toast`/`Hud` immediate-mode UI kit, `McCanvas`, `SettingsForm` (strict typed form
  ↔ JSON), `ConfigLoader` strictness, journal write-ahead pattern, `PurseCeiling`, `StaffCheck`, `BoosterCookie`,
  `ChatSignal` (system-message-only matching), `RestCycle`, `AntiAfk`, `IslandReturn`, Java2D preview rendering.
- Talon: the whole skeleton (config, api, embeds helpers, views with ConfirmModal, persistent custom ids, feed
  long-poll, store), copied into a new, separate bot with its own name, colours and footer. SkyBz never talks to
  Talon or SkyFlip.

**Needs adapting for the bazaar:**

- `GamePort` → a Bazaar port: menus are *Bazaar → category → product → Create Buy Order / Create Sell Offer → amount
  → price sign → confirm*, plus *Manage Orders* (claim, cancel, flip-to-sell-offer). Same verification discipline.
- Execution state machine → an **order lifecycle** (planned → placing → open → outbid → repricing → filled →
  claiming → selling → sold → claimed, with cancel/stale/stop-loss branches) instead of a one-shot purchase.
- Fee model → Bazaar tax (1.25 / 1.125 / 1.0 % by Bazaar Flipper tier, taken at claim) instead of AH listing + claim.
- Paper trading (`analytics/paper.rs`) → simulate order fills against live order-book flow, not comparable sales.
- Profit tracking → per-order realised P&L with partial fills and average cost.
- Talon commands → orders/flips/budget/kill switch instead of auctions/players.

**AH-only, not needed:** NBT decoding, item modifier signatures and valuation of upgrades (enchants, stars, recombs),
comparables/similarity, auction ingestion and `auctions_ended`, BIN snipe freshness, quick buy, `/viewauction`, the AH
sell assistant and listing durations, pairing of many devices (SkyBz is single-user), Coflnet auction provider.
