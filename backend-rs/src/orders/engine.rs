//! Runs the order manager: on every market update it lets the paper exchange fill orders, asks the manager what to do,
//! carries that out, and saves what changed. Commands from the API (start, kill, risk changes...) go through the same
//! lock, so there is one writer. Every command is audited.
//!
//! Without a database everything still works in memory, but nothing survives a restart, the kill switch included.

use super::config::{Control, RiskConfig, RunMode};
use super::live::{Command, ExecResult, Heartbeat, LiveExchange, LiveState, Observation};
use super::manager::Manager;
use super::model::{Action, Flip, Notice, OrderState, Side};
use super::paper::PaperExchange;
use crate::market::model::Snapshot;
use crate::market::state::MarketState;
use crate::market::tax::BazaarFlipper;
use crate::persistence::db::Database;
use crate::persistence::orders_repo::{self as repo, AuditEntry};
use crate::util::now_ms;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::sync::Arc;
use tokio::sync::Mutex;

const EQUITY_EVERY_MS: i64 = 300_000;
/// Settings key of the coins placed today, kept so a restart doesn't hand back the whole daily cap.
const PLACED_KEY: &str = "placed_today";

/// Coins placed in buy orders on one UTC day.
#[derive(Clone, Copy, Debug, Default, Serialize, Deserialize, PartialEq)]
#[serde(default)]
struct DayCount {
    day: i64,
    coins: f64,
}

/// The daily counts of both modes, as saved.
#[derive(Clone, Copy, Debug, Default, Serialize, Deserialize, PartialEq)]
#[serde(default)]
struct PlacedToday {
    paper: DayCount,
    live: DayCount,
}

pub struct Engine {
    pub manager: Manager,
    pub paper: PaperExchange,
    pub live: LiveExchange,
    /// The risk limits of the mode not in use (the manager holds the active ones): paper and live keep their own.
    other_risk: RiskConfig,
    /// Coins placed today by the mode not in use, as (UTC day, coins): paper and live count apart.
    other_placed: (i64, f64),
    last_equity_at: i64,
    logged_seq: u64,
    /// Logged "waiting for the executor" once per outage.
    waiting_logged: bool,
}

fn action_flip_id(a: &Action) -> &str {
    a.flip_id()
}

pub struct Orders {
    inner: Mutex<Engine>,
    market: Arc<MarketState>,
    db: Option<Arc<Database>>,
}

/// Who asked for a change, for the audit log.
#[derive(Clone, Debug)]
pub struct Actor {
    pub name: String,
    /// discord, dashboard or api
    pub source: String,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ControlRequest {
    /// start, pause, stop, kill, resetKill, dryRun, resumeExecutor
    pub action: String,
    pub value: Option<bool>,
    pub reason: Option<String>,
}

impl Orders {
    /// Loads settings, the paper account and open flips (when there is a database).
    pub async fn load(
        db: Option<Arc<Database>>,
        market: Arc<MarketState>,
        flipper: BazaarFlipper,
        starting_purse: f64,
        fill_factor: f64,
        autostart: bool,
    ) -> Arc<Orders> {
        let mut control = Control::default();
        let mut risk = RiskConfig::default();
        let mut risk_live = RiskConfig::live_default();
        let mut live_state = LiveState::default();
        let mut paper = PaperExchange::new(starting_purse, fill_factor);
        let mut flips = Vec::new();
        let mut placed = PlacedToday::default();
        if let Some(d) = db.as_ref().filter(|d| d.available()) {
            if let Ok(Some(v)) = repo::get_setting(d, "control").await {
                control = serde_json::from_value(v).unwrap_or_default();
            }
            for (key, slot, defaults) in [("risk", &mut risk, RiskConfig::default()), ("risk_live", &mut risk_live, RiskConfig::live_default())] {
                let Ok(Some(v)) = repo::get_setting(d, key).await else { continue };
                let (r, upgraded) = RiskConfig::from_saved(v, defaults);
                if upgraded {
                    // Saved back at once, so it happens only this one time.
                    tracing::warn!(target: "ORDERS", "Re-bids were uncapped in the {} settings: maxReprices set to {} (re-bids now count against the daily limit)", key, r.max_reprices);
                    if let Ok(v) = serde_json::to_value(&r) {
                        if let Err(err) = repo::put_setting(d, key, &v, "SkyBz upgrade", now_ms()).await {
                            tracing::warn!(target: "DATABASE", "Could not save the upgraded {} settings: {}", key, crate::log::sanitize(&err));
                        }
                    }
                }
                *slot = r;
            }
            if let Ok(Some(v)) = repo::get_setting(d, PLACED_KEY).await {
                placed = serde_json::from_value(v).unwrap_or_default();
            }
            if let Ok(Some(v)) = repo::get_setting(d, "live").await {
                live_state = serde_json::from_value(v).unwrap_or_default();
            }
            if let Ok(Some(v)) = repo::get_setting(d, "paper").await {
                if let Ok(p) = serde_json::from_value::<PaperExchange>(v) {
                    paper = p;
                }
            }
            paper.fill_factor = fill_factor;
            match repo::load_open_flips(d).await {
                Ok(f) => flips = f,
                Err(e) => tracing::warn!(target: "DATABASE", "Could not load open flips: {}", crate::log::sanitize(&e)),
            }
        } else {
            tracing::warn!(target: "ORDERS", "No database: orders, profit and the kill switch are kept in memory only");
        }
        // Without a database there is no record of live orders, so live trading stays off. Live mode never starts
        // on its own: the executor has to connect and someone has to press Start.
        if db.as_ref().is_none_or(|d| !d.available()) {
            control.dry_run = true;
        }
        let autostart = autostart && control.dry_run;
        control.mode = if autostart && !control.killed { RunMode::Running } else { RunMode::Stopped };
        let (active, other) = if control.dry_run { (risk, risk_live) } else { (risk_live, risk) };
        let (mine, other_placed) = if control.dry_run { (placed.paper, placed.live) } else { (placed.live, placed.paper) };
        let mut manager = Manager::new(control, active, flipper);
        manager.set_placed(mine.day, mine.coins);
        let n = flips.len();
        manager.restore(flips);
        let c = &manager.control;
        tracing::info!(
            target: "ORDERS",
            "Order manager {:?}{}, {}, paper purse {:.0}, {} open flip(s)",
            c.mode,
            if c.killed { " (KILL SWITCH ON)" } else { "" },
            if c.dry_run { "PAPER" } else { "LIVE (waiting for the in-game executor)" },
            paper.purse,
            n
        );
        let mut live = LiveExchange::new(live_state);
        if !manager.control.dry_run {
            // Restarted mid-command: nothing stops. Orders being placed are looked for in Manage Orders at the first
            // read; the rest stop waiting and the read shows where they stand.
            settle_pending(&mut manager, &mut live);
        }
        Arc::new(Orders {
            inner: Mutex::new(Engine {
                manager,
                paper,
                live,
                other_risk: other,
                other_placed: (other_placed.day, other_placed.coins),
                last_equity_at: 0,
                logged_seq: 0,
                waiting_logged: false,
            }),
            market,
            db,
        })
    }

    fn db(&self) -> Option<&Database> {
        self.db.as_deref().filter(|d| d.available())
    }

    /// Acts on every market update, forever.
    pub async fn run(self: Arc<Self>) {
        let mut rx = self.market.subscribe();
        while rx.changed().await.is_ok() {
            let mut e = self.inner.lock().await;
            self.step(&mut e).await;
        }
    }

    async fn step(&self, e: &mut Engine) {
        let mode = e.manager.control.mode;
        self.step_inner(e).await;
        // The manager stops by itself when a liquidation is done: keep that across restarts.
        if e.manager.control.mode != mode {
            let c = e.manager.control.clone();
            self.save_control(&c, &Actor { name: "SkyBz".into(), source: "engine".into() }).await;
        }
    }

    async fn step_inner(&self, e: &mut Engine) {
        let snap = self.market.snapshot();
        if snap.products.is_empty() {
            return;
        }
        // The scanner sizes each opportunity by its per-item budget: keep it at the per-product limit, so a bigger
        // limit means bigger orders (the manager trims to what is left of it).
        let budget = e.manager.risk.per_item_cap;
        let mut sc = self.market.config();
        if (sc.per_item_budget - budget).abs() > 0.5 {
            sc.per_item_budget = budget;
            self.market.set_config(sc);
            self.market.rescore(now_ms());
        }
        let opps = self.market.flips();
        let now = now_ms();
        if !e.manager.control.dry_run {
            self.step_live(e, now, &snap, &opps).await;
            return;
        }
        let tax = e.manager.flipper;
        for ev in e.paper.advance(&snap) {
            e.manager.on_event(ev, now);
        }
        // The paper exchange answers at once, so a claim can lead to a listing in the same update.
        for _ in 0..4 {
            let actions = e.manager.tick(now, &snap, &opps, e.paper.purse);
            if actions.is_empty() {
                break;
            }
            for a in &actions {
                tracing::debug!(target: "EXCHANGE", "paper {:?}", a);
                for ev in e.paper.submit(a, &snap, tax) {
                    e.manager.on_event(ev, now);
                }
            }
        }
        self.save(e, now, &snap).await;
    }

    /// Live: the manager's actions become commands for the executor. Nothing is decided while the executor is away
    /// or faulted (prices move, and nothing could be carried out anyway).
    async fn step_live(&self, e: &mut Engine, now: i64, snap: &Snapshot, opps: &[crate::score::Opportunity]) {
        if !e.live.ready(now) {
            if !e.waiting_logged {
                e.waiting_logged = true;
                let why = e.live.state.fault.clone().unwrap_or_else(|| "the in-game executor is not connected".into());
                tracing::warn!(target: "EXECUTOR", "Live trading is waiting: {}", why);
            }
            self.save(e, now, snap).await;
            return;
        }
        e.waiting_logged = false;
        // One command per order at a time: the manager marks each order pending until its answer comes back.
        if e.live.queued() == 0 {
            let purse = e.live.purse().unwrap_or(0.0);
            e.manager.free_slots = e.live.heartbeat.as_ref().and_then(|(h, _)| h.free_slots);
            // What Manage Orders really holds (a read at most three minutes old): the floor for slots in use.
            e.manager.game_orders = e.live.game_orders.filter(|(_, at)| now - at < 180_000).map(|(n, _)| n);
            let actions = e.manager.tick(now, snap, opps, purse);
            for a in &actions {
                let Some(f) = e.manager.flip(action_flip_id(a)).cloned() else { continue };
                let name = e.live.name(&f.product_id);
                tracing::info!(target: "EXECUTOR", "Queued {:?}", a);
                e.live.enqueue(a, &f, &name, now);
            }
        }
        let have_live = e.manager.open_flips().any(|f| f.live_orders() > 0);
        e.live.maybe_sync(now, have_live);
        self.save(e, now, snap).await;
    }

    async fn save(&self, e: &mut Engine, now: i64, snap: &Snapshot) {
        for n in e.manager.notices_since(e.logged_seq) {
            tracing::info!(target: "ORDERS", "{}", n.message);
            e.logged_seq = n.seq;
        }
        let dirty = e.manager.take_dirty();
        let Some(db) = self.db() else { return };
        if let Err(err) = repo::upsert_flips(db, &dirty).await {
            tracing::warn!(target: "DATABASE", "Could not save {} flip(s): {}", dirty.len(), crate::log::sanitize(&err));
        }
        if let Ok(v) = serde_json::to_value(&e.paper) {
            if let Err(err) = repo::put_setting(db, "paper", &v, "engine", now).await {
                tracing::warn!(target: "DATABASE", "Could not save the paper account: {}", crate::log::sanitize(&err));
            }
        }
        let (day, coins) = e.manager.placed();
        let (mine, other) = (DayCount { day, coins }, DayCount { day: e.other_placed.0, coins: e.other_placed.1 });
        let placed = if e.manager.control.dry_run { PlacedToday { paper: mine, live: other } } else { PlacedToday { paper: other, live: mine } };
        if let Ok(v) = serde_json::to_value(&placed) {
            if let Err(err) = repo::put_setting(db, PLACED_KEY, &v, "engine", now).await {
                tracing::warn!(target: "DATABASE", "Could not save the coins placed today: {}", crate::log::sanitize(&err));
            }
        }
        if e.live.dirty {
            e.live.dirty = false;
            if let Ok(v) = serde_json::to_value(&e.live.state) {
                if let Err(err) = repo::put_setting(db, "live", &v, "engine", now).await {
                    tracing::warn!(target: "DATABASE", "Could not save the live exchange state: {}", crate::log::sanitize(&err));
                }
            }
        }
        if now - e.last_equity_at >= EQUITY_EVERY_MS {
            let (paper, purse, locked) = account(e);
            // Live equity needs the purse from the game; skip the snapshot while it is unknown.
            if paper || e.live.purse().is_some() {
                e.last_equity_at = now;
                let inv = inventory_value(e.manager.open_flips(), snap, e.manager.flipper);
                let _ = repo::insert_equity(db, now, paper, purse, locked, inv).await;
            }
        }
    }

    async fn audit(&self, actor: &Actor, action: &str, target: Option<String>, old: Option<Value>, new: Option<Value>, result: &Result<(), String>) {
        let entry = AuditEntry {
            at: now_ms(),
            actor: actor.name.clone(),
            source: actor.source.clone(),
            action: action.into(),
            target,
            old_value: old,
            new_value: new,
            ok: result.is_ok(),
            message: result.as_ref().err().cloned(),
        };
        tracing::info!(
            target: "AUDIT",
            "{} via {}: {}{} {}",
            entry.actor,
            entry.source,
            entry.action,
            entry.target.as_deref().map(|t| format!(" {}", t)).unwrap_or_default(),
            match result {
                Ok(()) => "ok".to_string(),
                Err(m) => format!("refused: {}", m),
            }
        );
        if let Some(db) = self.db() {
            if let Err(e) = repo::audit(db, &entry).await {
                tracing::warn!(target: "DATABASE", "Could not write the audit log: {}", crate::log::sanitize(&e));
            }
        }
    }

    async fn save_control(&self, c: &Control, actor: &Actor) {
        if let (Some(db), Ok(v)) = (self.db(), serde_json::to_value(c)) {
            if let Err(e) = repo::put_setting(db, "control", &v, &actor.name, now_ms()).await {
                tracing::warn!(target: "DATABASE", "Could not save the control state: {}", crate::log::sanitize(&e));
            }
        }
    }

    pub async fn control(&self, req: ControlRequest, actor: &Actor) -> Result<Control, String> {
        let mut e = self.inner.lock().await;
        let now = now_ms();
        let old = e.manager.control.clone();
        let result = match req.action.as_str() {
            "start" => e.manager.set_mode(RunMode::Running),
            "pause" => e.manager.set_mode(RunMode::Paused),
            "liquidate" => e.manager.set_mode(RunMode::Liquidating),
            "stop" => e.manager.set_mode(RunMode::Stopped),
            "kill" => {
                let reason = req.reason.clone().filter(|r| !r.trim().is_empty()).unwrap_or_else(|| format!("kill switch by {}", actor.name));
                e.manager.kill(reason, now);
                Ok(())
            }
            "resetKill" => {
                if e.manager.control.killed {
                    e.manager.reset_kill();
                    Ok(())
                } else {
                    Err("the kill switch is not on".into())
                }
            }
            "dryRun" => match req.value {
                Some(v) => switch_mode(&mut e, v, now, self.db().is_some()),
                None => Err("dryRun needs a value (true or false)".into()),
            },
            "resumeExecutor" => {
                if e.live.state.fault.is_some() {
                    // Whatever was in flight is settled from Manage Orders at the next read.
                    e.live.resume();
                    Ok(())
                } else {
                    Err("the executor has no fault to clear".into())
                }
            }
            "clearOpen" => match e.manager.clear_open(now) {
                Ok(products) => {
                    // Their queued commands go too; a fault stays until Resume.
                    e.live.clear();
                    let msg = format!("{} open flip(s) cleared by {} (handled in game): {}", products.len(), actor.name, products.join(", "));
                    e.manager.notify(now, "control", None, None, msg);
                    self.save(&mut e, now, &self.market.snapshot()).await;
                    Ok(())
                }
                Err(err) => Err(err),
            },
            other => Err(format!("unknown action '{}'", other)),
        };
        let new = e.manager.control.clone();
        if result.is_ok() && new != old {
            let msg = match req.action.as_str() {
                "kill" => format!("KILL SWITCH by {}: {}", actor.name, new.kill_reason.clone().unwrap_or_default()),
                "dryRun" if !new.dry_run => format!(
                    "LIVE TRADING switched on by {} (limits: {} budget, {} orders)",
                    actor.name,
                    new_budget(&e),
                    e.manager.risk.max_open_orders
                ),
                "dryRun" => format!("Back to paper trading, by {}", actor.name),
                a => format!("{} by {} (now {:?})", a, actor.name, new.mode),
            };
            e.manager.notify(now, "control", None, None, msg);
            self.save_control(&new, actor).await;
            if new.killed && !old.killed {
                // Cancel everything now rather than at the next market update.
                self.step(&mut e).await;
            } else {
                self.save(&mut e, now, &self.market.snapshot()).await;
            }
        }
        drop(e);
        self.audit(actor, &format!("control.{}", req.action), None, serde_json::to_value(&old).ok(), serde_json::to_value(&new).ok(), &result).await;
        result.map(|_| new)
    }

    pub async fn risk(&self) -> RiskConfig {
        self.inner.lock().await.manager.risk.clone()
    }

    pub async fn set_risk(&self, risk: RiskConfig, actor: &Actor) -> Result<RiskConfig, String> {
        let risk = risk.normalized();
        let problems = risk.validate();
        let mut e = self.inner.lock().await;
        let old = e.manager.risk.clone();
        let result = if problems.is_empty() { Ok(()) } else { Err(problems.join("; ")) };
        let key = if e.manager.control.dry_run { "risk" } else { "risk_live" };
        if result.is_ok() {
            e.manager.risk = risk.clone();
            if let (Some(db), Ok(v)) = (self.db(), serde_json::to_value(&risk)) {
                if let Err(err) = repo::put_setting(db, key, &v, &actor.name, now_ms()).await {
                    tracing::warn!(target: "DATABASE", "Could not save risk settings: {}", crate::log::sanitize(&err));
                }
            }
        }
        drop(e);
        self.audit(
            actor,
            if key == "risk" { "risk.update" } else { "risk.update.live" },
            None,
            serde_json::to_value(&old).ok(),
            serde_json::to_value(&risk).ok(),
            &result,
        )
        .await;
        result.map(|_| risk)
    }

    pub async fn cancel_flip(&self, id: &str, actor: &Actor) -> Result<(), String> {
        let mut e = self.inner.lock().await;
        let result = e.manager.cancel_flip(id);
        if result.is_ok() {
            self.step(&mut e).await;
        }
        drop(e);
        self.audit(actor, "flip.cancel", Some(id.to_string()), None, None, &result).await;
        result
    }

    /// Closes one flip the operator handled in game (cancelled, claimed or sold by hand).
    pub async fn forget_flip(&self, id: &str, actor: &Actor) -> Result<(), String> {
        let mut e = self.inner.lock().await;
        let now = now_ms();
        let result = e.manager.forget_flip(id, now);
        if let Ok(product) = &result {
            e.live.drop_flip(id);
            let msg = format!("{} flip cleared by {} (handled in game)", product, actor.name);
            e.manager.notify(now, "control", None, None, msg);
            self.save(&mut e, now, &self.market.snapshot()).await;
        }
        drop(e);
        let result = result.map(|_| ());
        self.audit(actor, "flip.forget", Some(id.to_string()), None, None, &result).await;
        result
    }

    pub async fn summary(&self) -> Value {
        let e = self.inner.lock().await;
        let snap = self.market.snapshot();
        let inv = inventory_value(e.manager.open_flips(), &snap, e.manager.flipper);
        let (paper, purse, locked) = account(&e);
        let started = if paper { e.paper.started_with } else { e.live.state.started_with };
        let now = now_ms();
        let hb = e.live.heartbeat.as_ref();
        json!({
            "manager": e.manager.summary(),
            // The account in use: the paper account, or the real purse as the executor last read it.
            "paper": {
                "live": !paper,
                "purse": purse,
                "locked": locked,
                "inventory": inv,
                "equity": purse + locked + inv,
                "startedWith": started,
                "fillFactor": e.paper.fill_factor,
            },
            "riskProfile": if paper { "paper" } else { "live" },
            "executor": {
                "connected": e.live.connected(now),
                "ready": e.live.ready(now),
                "fault": e.live.state.fault,
                "queued": e.live.queued(),
                "lastSeen": hb.map(|(_, at)| *at),
                "mode": hb.map(|(h, _)| h.mode.clone()),
                "player": hb.and_then(|(h, _)| h.player.clone()),
                "purse": hb.and_then(|(h, _)| h.purse),
                "cookie": hb.and_then(|(h, _)| h.cookie),
                "skyblock": hb.map(|(h, _)| h.skyblock),
                "message": hb.and_then(|(h, _)| h.message.clone()),
                "version": hb.map(|(h, _)| h.version.clone()),
                "freeSlots": hb.and_then(|(h, _)| h.free_slots),
                "stash": hb.and_then(|(h, _)| h.stash),
            },
        })
    }

    pub async fn notices_since(&self, seq: u64) -> (Vec<Notice>, u64) {
        let e = self.inner.lock().await;
        (e.manager.notices_since(seq), e.manager.last_notice_seq())
    }

    /// Closed flips, newest first.
    pub async fn history(&self, limit: usize) -> Vec<Flip> {
        if let Some(db) = self.db() {
            if let Ok(f) = repo::closed_flips(db, limit as i64).await {
                return f;
            }
        }
        self.inner.lock().await.manager.recent_closed().take(limit).cloned().collect()
    }

    pub async fn profit(&self) -> Result<Value, String> {
        let db = self.db().ok_or("profit history needs the database")?;
        let now = now_ms();
        let paper = self.inner.lock().await.manager.control.dry_run;
        let mut p = repo::profit(db, paper, now).await?;
        p["equity"] = Value::Array(repo::equity_since(db, paper, now - 7 * 86_400_000).await?);
        Ok(p)
    }

    /// Product id → in-game name, from Hypixel's item list.
    pub async fn set_names(&self, names: std::collections::HashMap<String, String>) {
        self.inner.lock().await.live.names = names;
    }

    /// Product id → in-game name (empty until Hypixel's item list has loaded).
    pub async fn names(&self) -> std::collections::HashMap<String, String> {
        self.inner.lock().await.live.names.clone()
    }

    // --- the in-game executor -------------------------------------------------------------------------------------

    /// The executor's heartbeat; answers with what the backend wants from it.
    pub async fn executor_heartbeat(&self, hb: Heartbeat) -> Value {
        let mut e = self.inner.lock().await;
        let now = now_ms();
        let was = e.live.connected(now);
        e.live.heartbeat(hb, now);
        let is = e.live.connected(now);
        if was != is && !e.manager.control.dry_run {
            let msg = if is { "In-game executor connected" } else { "In-game executor disconnected" };
            e.manager.notify(now, "control", None, None, msg.into());
        }
        // A new game launch (or the first heartbeat since the backend started): catch up with the game. Whatever
        // was in flight is settled from Manage Orders, which is read at once along with the inventory.
        let session = e.live.heartbeat.as_ref().and_then(|(h, _)| h.session.clone());
        if session.is_some() && session != e.live.seen_session {
            let first = e.live.seen_session.is_none();
            e.live.seen_session = session.clone();
            if !e.manager.control.dry_run {
                e.live.new_session();
                let msg = if first {
                    "Executor connected: reading Manage Orders and the inventory to catch up"
                } else {
                    "Game relaunched: reading Manage Orders and the inventory to catch up"
                };
                e.manager.notify(now, "info", None, None, msg.into());
            }
        }
        // A new game launch starts the live equity count again: gain is 0 at the purse (plus coins in orders and
        // items held) it reads first. Waits for the purse, which comes from the sidebar.
        let session = e.live.heartbeat.as_ref().and_then(|(h, _)| h.session.clone());
        if !e.manager.control.dry_run && session.is_some() && session != e.live.state.session && e.live.purse().is_some() {
            let snap = self.market.snapshot();
            let inv = inventory_value(e.manager.open_flips(), &snap, e.manager.flipper);
            let (_, purse, locked) = account(&e);
            e.live.state.started_with = purse + locked + inv;
            e.live.state.session = session;
            e.live.dirty = true;
            let msg = format!("New game session: equity counted from {:.0} coins", e.live.state.started_with);
            e.manager.notify(now, "info", None, None, msg);
        }
        let c = &e.manager.control;
        json!({
            "live": !c.dry_run,
            "mode": c.mode,
            "killed": c.killed,
            "fault": e.live.state.fault,
            "queued": e.live.queued(),
        })
    }

    /// The command the executor should carry out now, if any. Paper mode never sends any.
    pub async fn executor_next(&self) -> Option<Command> {
        let mut e = self.inner.lock().await;
        if e.manager.control.dry_run {
            return None;
        }
        let now = now_ms();
        let had_fault = e.live.state.fault.is_some();
        let c = e.live.next(now);
        for (kind, msg) in std::mem::take(&mut e.live.notes) {
            tracing::warn!(target: "EXECUTOR", "{}", msg);
            e.manager.notify(now, kind, None, None, msg);
        }
        if !had_fault {
            if let Some(why) = e.live.state.fault.clone() {
                tracing::error!(target: "EXECUTOR", "{}", why);
                e.manager.notify(now, "error", None, None, format!("Executor stopped: {}", why));
                self.save(&mut e, now, &self.market.snapshot()).await;
            }
        }
        c
    }

    /// The executor's answer to a command: becomes order events, then the manager decides what comes next.
    pub async fn executor_result(&self, r: ExecResult) -> Result<(), String> {
        let mut e = self.inner.lock().await;
        let now = now_ms();
        let Some(c) = e.live.take_inflight(r.seq) else {
            return Err(format!("command {} is not the one in flight", r.seq));
        };
        tracing::info!(
            target: "EXECUTOR",
            "{} {} → {}{}",
            c.kind,
            c.name.as_deref().unwrap_or(""),
            r.outcome,
            r.reason.as_deref().map(|x| format!(" ({})", x)).unwrap_or_default()
        );
        let flip = c.flip_id.as_deref().and_then(|id| e.manager.flip(id)).cloned();
        let open: Vec<Flip> = e.manager.open_flips().cloned().collect();
        let refs: Vec<&Flip> = open.iter().collect();
        let mut notes = Vec::new();
        let events = e.live.translate(&c, &r, flip.as_ref(), &refs, &mut notes);
        for ev in events {
            e.manager.on_event(ev, now);
        }
        // Every action carried out in game, for the feed (Flip Order has its own notice; reading orders is routine).
        if let Some(msg) = describe_action(&c, &r) {
            let coins = r.coins.or_else(|| c.max_coins.filter(|_| c.kind == "place"));
            e.manager.notify(now, "action", flip.as_ref(), coins, msg);
        }
        for (kind, msg) in notes {
            tracing::warn!(target: "EXECUTOR", "{}", msg);
            e.manager.notify(now, kind, flip.as_ref(), None, msg);
        }
        // Follow-ups (claim after a fill, list after a claim) are queued at once rather than at the next update.
        self.step(&mut e).await;
        Ok(())
    }

    /// A Bazaar message the game showed that no command caused (a fill notice, or something done by hand): applied
    /// to the order it belongs to at once.
    pub async fn executor_observe(&self, ob: Observation) {
        let mut e = self.inner.lock().await;
        if !e.live.accept(&ob) {
            return;
        }
        let now = now_ms();
        // Reported by the mod itself: a staff check, or the rest cycle logging out and back in. News in any mode.
        if matches!(ob.kind.as_str(), "staff" | "rest") {
            let kind = if ob.kind == "staff" { "staff" } else { "rest" };
            tracing::warn!(target: "EXECUTOR", "{}: {}", kind, ob.name.as_deref().unwrap_or(""));
            e.manager.notify(now, kind, None, None, ob.name.clone().unwrap_or_default());
            return;
        }
        // Paper flips are not in the game: what happens there is not about them.
        if e.manager.control.dry_run {
            return;
        }
        tracing::info!(target: "EXECUTOR", "seen in game: {} {:?} {}x {}", ob.kind, ob.side, ob.amount.unwrap_or(0), ob.name.as_deref().unwrap_or(""));
        let open: Vec<Flip> = e.manager.open_flips().cloned().collect();
        let refs: Vec<&Flip> = open.iter().collect();
        let mut notes = Vec::new();
        let events = e.live.observe(&ob, &refs, &mut notes);
        let applied = !events.is_empty();
        for ev in events {
            e.manager.on_event(ev, now);
        }
        for (kind, msg) in notes {
            tracing::warn!(target: "EXECUTOR", "{}", msg);
            e.manager.notify(now, kind, None, None, msg);
        }
        if applied {
            self.step(&mut e).await;
        }
    }

    pub async fn audit_log(&self, limit: i64) -> Result<Vec<Value>, String> {
        repo::recent_audit(self.db().ok_or("the audit log needs the database")?, limit).await
    }
}

/// Which account is in use and its purse and coins in buy orders: the paper account, or the real purse with the coins
/// held by our live buy orders (Hypixel takes them from the purse when the order is placed).
/// After a restart: orders that were being placed are checked against Manage Orders at the first read; other
/// waits are dropped (that read shows where those orders stand).
fn settle_pending(manager: &mut Manager, live: &mut LiveExchange) {
    for (fid, oid, placing) in manager.pending_orders() {
        if placing {
            live.check(&fid, &oid, super::live::Check::Place);
        } else {
            manager.release(&fid, &oid);
        }
    }
    live.want_sync();
}

fn account(e: &Engine) -> (bool, f64, f64) {
    if e.manager.control.dry_run {
        return (true, e.paper.purse, e.paper.locked());
    }
    let locked = e
        .manager
        .open_flips()
        .filter(|f| f.buy.state == OrderState::Open && f.buy.side == Side::Buy)
        .map(|f| f.buy.remaining() as f64 * f.buy.price)
        .sum();
    (false, e.live.purse().unwrap_or(0.0), locked)
}

fn new_budget(e: &Engine) -> String {
    let b = e.manager.risk.budget_cap;
    if b >= 1e6 {
        format!("{:.1}M", b / 1e6)
    } else {
        format!("{:.0}", b)
    }
}

/// Paper ⇄ live. Only with nothing open (flips carry the mode they were opened in), stopped, and for live the
/// executor connected. Each mode keeps its own risk limits; live starts from the conservative set.
fn switch_mode(e: &mut Engine, dry_run: bool, now: i64, has_db: bool) -> Result<(), String> {
    let c = &e.manager.control;
    if c.dry_run == dry_run {
        return Ok(());
    }
    let open = e.manager.open_flips().count();
    if open > 0 {
        return Err(format!(
            "{} {} flip(s) are still open; pause and let them finish, or stop buying on them, before switching",
            open,
            if c.dry_run { "paper" } else { "live" }
        ));
    }
    if c.mode != RunMode::Stopped {
        return Err("stop SkyBz before switching between paper and live".into());
    }
    if !dry_run {
        if c.killed {
            return Err("the kill switch is on".into());
        }
        if !has_db {
            return Err("live trading needs the database (open orders must survive a restart)".into());
        }
        if !e.live.connected(now) {
            return Err(
                "the in-game executor is not connected: open Minecraft with the SkyBz mod, join SkyBlock and set the executor to assist or auto"
                    .into(),
            );
        }
        if e.live.state.fault.is_some() {
            return Err("the executor has a fault; resume it first".into());
        }
        let Some(purse) = e.live.purse() else {
            return Err("the executor has not read your purse yet (it needs the SkyBlock sidebar)".into());
        };
        e.live.state.started_with = purse;
    }
    e.live.clear();
    e.live.dirty = true;
    std::mem::swap(&mut e.manager.risk, &mut e.other_risk);
    let mine = e.manager.placed();
    e.manager.set_placed(e.other_placed.0, e.other_placed.1);
    e.other_placed = mine;
    e.manager.control.dry_run = dry_run;
    Ok(())
}

/// What everything bought and not yet sold would fetch if sold into the buy orders now (after tax), plus coins from
/// sales not yet claimed.
pub fn inventory_value<'a>(flips: impl Iterator<Item = &'a Flip>, snap: &Snapshot, tax: BazaarFlipper) -> f64 {
    flips
        .map(|f| {
            let bid = snap.products.get(&f.product_id).and_then(|p| p.best_bid()).unwrap_or(f.avg_cost());
            let unclaimed_sales: f64 = f.sells.iter().map(|s| s.unclaimed() as f64 * tax.proceeds(s.price)).sum();
            f.unsold() as f64 * tax.proceeds(bid) + unclaimed_sales
        })
        .sum()
}

/// One line for the feed about a command the executor finished, or None when it is not news.
fn describe_action(c: &Command, r: &ExecResult) -> Option<String> {
    let name = c.name.clone().unwrap_or_default();
    let side = if c.side == Some(Side::Sell) { "sell offer" } else { "buy order" };
    let amount = c.amount.unwrap_or(0);
    let price = c.price.unwrap_or(0.0);
    match (c.kind.as_str(), r.outcome.as_str()) {
        ("place", "done") => Some(format!(
            "Placed {} for {}x {} at {} each ({} total)",
            side,
            r.placed.unwrap_or(amount),
            name,
            coins_text(price),
            coins_text(price * r.placed.unwrap_or(amount) as f64)
        )),
        ("reprice", "done") => {
            Some(format!("Re-bid {} for {}: {} → {} each", side, name, coins_text(price), coins_text(c.new_price.unwrap_or(price))))
        }
        ("reprice", "cancelled") => Some(format!("Re-bid {} for {}: the old order was cancelled, the new one was not placed", side, name)),
        ("cancel", "done") => Some(format!("Cancelled {} for {} at {}", side, name, coins_text(price))),
        ("claim", "done") => match r.claimed.unwrap_or(0) {
            0 => None,
            n if c.side == Some(Side::Sell) => Some(format!("Claimed the coins for {}x {} sold", n, name)),
            n => Some(format!("Claimed {}x {} into the inventory", n, name)),
        },
        ("instaSell", "done") => Some(format!("Sold {}x {} instantly for {}", r.sold.unwrap_or(0), name, coins_text(r.coins.unwrap_or(0.0)))),
        _ => None,
    }
}

/// 1234567 → "1.23M", 8888.6 → "8,888.6".
fn coins_text(v: f64) -> String {
    let a = v.abs();
    if a >= 1e9 {
        format!("{:.2}B", v / 1e9)
    } else if a >= 1e6 {
        format!("{:.2}M", v / 1e6)
    } else {
        let whole = a.trunc() as u64;
        let mut digits = whole.to_string();
        let mut out = String::new();
        while digits.len() > 3 {
            let tail = digits.split_off(digits.len() - 3);
            out = format!(",{}{}", tail, out);
        }
        let frac = ((a - a.trunc()) * 10.0).round() as u64;
        format!("{}{}{}{}", if v < 0.0 { "-" } else { "" }, digits, out, if frac > 0 && frac < 10 { format!(".{}", frac) } else { String::new() })
    }
}

#[cfg(test)]
mod describe_tests {
    use super::*;

    #[test]
    fn coins_read_like_the_game() {
        assert_eq!(coins_text(8888.6), "8,888.6");
        assert_eq!(coins_text(1_234_567.0), "1.23M");
        assert_eq!(coins_text(250.0), "250");
    }
}
