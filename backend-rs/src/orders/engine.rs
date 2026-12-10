//! Runs the order manager: on every market update it lets the paper exchange fill orders, asks the manager what to do,
//! carries that out, and saves what changed. Commands from the API (start, kill, risk changes...) go through the same
//! lock, so there is one writer. Every command is audited.
//!
//! Without a database everything still works in memory, but nothing survives a restart, the kill switch included.

use super::config::{Control, RiskConfig, RunMode};
use super::manager::Manager;
use super::model::{Flip, Notice};
use super::paper::PaperExchange;
use crate::market::model::Snapshot;
use crate::market::state::MarketState;
use crate::market::tax::BazaarFlipper;
use crate::persistence::db::Database;
use crate::persistence::orders_repo::{self as repo, AuditEntry};
use crate::util::now_ms;
use serde::Deserialize;
use serde_json::{json, Value};
use std::sync::Arc;
use tokio::sync::Mutex;

const EQUITY_EVERY_MS: i64 = 300_000;

pub struct Engine {
    pub manager: Manager,
    pub paper: PaperExchange,
    last_equity_at: i64,
    logged_seq: u64,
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
    /// start, pause, stop, kill, resetKill, dryRun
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
        let mut paper = PaperExchange::new(starting_purse, fill_factor);
        let mut flips = Vec::new();
        if let Some(d) = db.as_ref().filter(|d| d.available()) {
            if let Ok(Some(v)) = repo::get_setting(d, "control").await {
                control = serde_json::from_value(v).unwrap_or_default();
            }
            if let Ok(Some(v)) = repo::get_setting(d, "risk").await {
                risk = serde_json::from_value(v).unwrap_or_default();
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
        // Live trading is not built yet: always paper.
        control.dry_run = true;
        control.mode = if autostart && !control.killed { RunMode::Running } else { RunMode::Stopped };
        let mut manager = Manager::new(control, risk, flipper);
        let n = flips.len();
        manager.restore(flips);
        let c = &manager.control;
        tracing::info!(
            target: "ORDERS",
            "Order manager {:?}{}, paper purse {:.0}, {} open flip(s)",
            c.mode,
            if c.killed { " (KILL SWITCH ON)" } else { "" },
            paper.purse,
            n
        );
        Arc::new(Orders { inner: Mutex::new(Engine { manager, paper, last_equity_at: 0, logged_seq: 0 }), market, db })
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
        let snap = self.market.snapshot();
        if snap.products.is_empty() {
            return;
        }
        let opps = self.market.flips();
        let now = now_ms();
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
        if now - e.last_equity_at >= EQUITY_EVERY_MS {
            e.last_equity_at = now;
            let inv = inventory_value(e.manager.open_flips(), snap, e.manager.flipper);
            let _ = repo::insert_equity(db, now, true, e.paper.purse, e.paper.locked(), inv).await;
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
                Some(true) => Ok(()),
                Some(false) => Err("live trading needs the in-game executor, which is not built yet; SkyBz stays in paper mode".into()),
                None => Err("dryRun needs a value (true or false)".into()),
            },
            other => Err(format!("unknown action '{}'", other)),
        };
        let new = e.manager.control.clone();
        if result.is_ok() && new != old {
            let msg = match req.action.as_str() {
                "kill" => format!("KILL SWITCH by {}: {}", actor.name, new.kill_reason.clone().unwrap_or_default()),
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
        if result.is_ok() {
            e.manager.risk = risk.clone();
            if let (Some(db), Ok(v)) = (self.db(), serde_json::to_value(&risk)) {
                if let Err(err) = repo::put_setting(db, "risk", &v, &actor.name, now_ms()).await {
                    tracing::warn!(target: "DATABASE", "Could not save risk settings: {}", crate::log::sanitize(&err));
                }
            }
        }
        drop(e);
        self.audit(actor, "risk.update", None, serde_json::to_value(&old).ok(), serde_json::to_value(&risk).ok(), &result).await;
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

    pub async fn summary(&self) -> Value {
        let e = self.inner.lock().await;
        let snap = self.market.snapshot();
        let inv = inventory_value(e.manager.open_flips(), &snap, e.manager.flipper);
        let p = &e.paper;
        json!({
            "manager": e.manager.summary(),
            "paper": {
                "purse": p.purse,
                "locked": p.locked(),
                "inventory": inv,
                "equity": p.purse + p.locked() + inv,
                "startedWith": p.started_with,
                "fillFactor": p.fill_factor,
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
        let mut p = repo::profit(db, true, now).await?;
        p["equity"] = Value::Array(repo::equity_since(db, true, now - 7 * 86_400_000).await?);
        Ok(p)
    }

    pub async fn audit_log(&self, limit: i64) -> Result<Vec<Value>, String> {
        repo::recent_audit(self.db().ok_or("the audit log needs the database")?, limit).await
    }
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
