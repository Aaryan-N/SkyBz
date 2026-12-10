//! Storage for the order manager: runtime settings, the audit log, flips (open and closed) and equity snapshots.

use super::db::Database;
use crate::orders::model::Flip;
use serde_json::{json, Value};

pub async fn get_setting(db: &Database, key: &str) -> Result<Option<Value>, String> {
    let c = db.client().await?;
    let row = c.query_opt("SELECT value FROM settings WHERE key = $1", &[&key]).await.map_err(|e| e.to_string())?;
    Ok(row.map(|r| r.get(0)))
}

pub async fn put_setting(db: &Database, key: &str, value: &Value, actor: &str, now: i64) -> Result<(), String> {
    let c = db.client().await?;
    c.execute(
        "INSERT INTO settings (key, value, updated_at, updated_by) VALUES ($1, $2, $3, $4)
         ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value, updated_at = EXCLUDED.updated_at, updated_by = EXCLUDED.updated_by",
        &[&key, value, &now, &actor],
    )
    .await
    .map_err(|e| e.to_string())?;
    Ok(())
}

#[derive(Clone, Debug, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AuditEntry {
    pub at: i64,
    pub actor: String,
    pub source: String,
    pub action: String,
    pub target: Option<String>,
    pub old_value: Option<Value>,
    pub new_value: Option<Value>,
    pub ok: bool,
    pub message: Option<String>,
}

pub async fn audit(db: &Database, e: &AuditEntry) -> Result<(), String> {
    let c = db.client().await?;
    c.execute(
        "INSERT INTO audit_log (at, actor, source, action, target, old_value, new_value, ok, message)
         VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9)",
        &[&e.at, &e.actor, &e.source, &e.action, &e.target, &e.old_value, &e.new_value, &e.ok, &e.message],
    )
    .await
    .map_err(|e| e.to_string())?;
    Ok(())
}

pub async fn recent_audit(db: &Database, limit: i64) -> Result<Vec<Value>, String> {
    let c = db.client().await?;
    let rows = c
        .query("SELECT at, actor, source, action, target, old_value, new_value, ok, message FROM audit_log ORDER BY id DESC LIMIT $1", &[&limit])
        .await
        .map_err(|e| e.to_string())?;
    Ok(rows
        .iter()
        .map(|r| {
            json!({
                "at": r.get::<_, i64>(0), "actor": r.get::<_, String>(1), "source": r.get::<_, String>(2),
                "action": r.get::<_, String>(3), "target": r.get::<_, Option<String>>(4),
                "oldValue": r.get::<_, Option<Value>>(5), "newValue": r.get::<_, Option<Value>>(6),
                "ok": r.get::<_, bool>(7), "message": r.get::<_, Option<String>>(8),
            })
        })
        .collect())
}

pub async fn upsert_flips(db: &Database, flips: &[Flip]) -> Result<(), String> {
    if flips.is_empty() {
        return Ok(());
    }
    let c = db.client().await?;
    let stmt = c
        .prepare(
            "INSERT INTO flips (id, product_id, paper, state, opened_at, updated_at, closed_at, close_reason, bought_items,
                                bought_coins, sold_items, sold_coins, realized_pnl, data)
             VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13, $14)
             ON CONFLICT (id) DO UPDATE SET state = EXCLUDED.state, updated_at = EXCLUDED.updated_at,
                closed_at = EXCLUDED.closed_at, close_reason = EXCLUDED.close_reason, bought_items = EXCLUDED.bought_items,
                bought_coins = EXCLUDED.bought_coins, sold_items = EXCLUDED.sold_items, sold_coins = EXCLUDED.sold_coins,
                realized_pnl = EXCLUDED.realized_pnl, data = EXCLUDED.data",
        )
        .await
        .map_err(|e| e.to_string())?;
    for f in flips {
        let data = serde_json::to_value(f).map_err(|e| e.to_string())?;
        let state = serde_json::to_value(f.state).ok().and_then(|v| v.as_str().map(str::to_string)).unwrap_or_default();
        c.execute(
            &stmt,
            &[
                &f.id,
                &f.product_id,
                &f.paper,
                &state,
                &f.opened_at,
                &f.updated_at,
                &f.closed_at,
                &f.close_reason,
                &f.bought_items,
                &f.bought_coins,
                &f.sold_items,
                &f.sold_coins,
                &f.realized(),
                &data,
            ],
        )
        .await
        .map_err(|e| e.to_string())?;
    }
    Ok(())
}

fn flips_from(rows: Vec<tokio_postgres::Row>) -> Vec<Flip> {
    rows.into_iter()
        .filter_map(|r| {
            let v: Value = r.get(0);
            serde_json::from_value(v).map_err(|e| tracing::warn!(target: "DATABASE", "Unreadable flip row: {}", e)).ok()
        })
        .collect()
}

pub async fn load_open_flips(db: &Database) -> Result<Vec<Flip>, String> {
    let c = db.client().await?;
    let rows = c.query("SELECT data FROM flips WHERE closed_at IS NULL ORDER BY opened_at", &[]).await.map_err(|e| e.to_string())?;
    Ok(flips_from(rows))
}

pub async fn closed_flips(db: &Database, limit: i64) -> Result<Vec<Flip>, String> {
    let c = db.client().await?;
    let rows =
        c.query("SELECT data FROM flips WHERE closed_at IS NOT NULL ORDER BY closed_at DESC LIMIT $1", &[&limit]).await.map_err(|e| e.to_string())?;
    Ok(flips_from(rows))
}

/// Realized profit over the last day, week, month and all time, plus one row per day for the last 30 days.
pub async fn profit(db: &Database, paper: bool, now: i64) -> Result<Value, String> {
    let c = db.client().await?;
    let mut windows = serde_json::Map::new();
    for (name, since) in
        [("hour", now - 3_600_000), ("day", now - 86_400_000), ("week", now - 7 * 86_400_000), ("month", now - 30 * 86_400_000), ("all", 0)]
    {
        let r = c
            .query_one(
                "SELECT COUNT(*) FILTER (WHERE bought_items > 0), COUNT(*) FILTER (WHERE realized_pnl > 0),
                        COALESCE(SUM(realized_pnl), 0), COALESCE(SUM(bought_coins), 0)
                   FROM flips WHERE closed_at IS NOT NULL AND paper = $1 AND closed_at >= $2",
                &[&paper, &since],
            )
            .await
            .map_err(|e| e.to_string())?;
        windows.insert(
            name.into(),
            json!({"flips": r.get::<_, i64>(0), "wins": r.get::<_, i64>(1), "profit": r.get::<_, f64>(2), "volume": r.get::<_, f64>(3)}),
        );
    }
    let days = c
        .query(
            "SELECT closed_at / 86400000 AS day, COUNT(*), COALESCE(SUM(realized_pnl), 0) FROM flips
              WHERE closed_at IS NOT NULL AND paper = $1 AND closed_at >= $2 AND bought_items > 0 GROUP BY day ORDER BY day",
            &[&paper, &(now - 30 * 86_400_000)],
        )
        .await
        .map_err(|e| e.to_string())?;
    let daily: Vec<Value> =
        days.iter().map(|r| json!({"day": r.get::<_, i64>(0) * 86_400_000, "flips": r.get::<_, i64>(1), "profit": r.get::<_, f64>(2)})).collect();
    Ok(json!({"paper": paper, "windows": windows, "daily": daily}))
}

pub async fn insert_equity(db: &Database, at: i64, paper: bool, purse: f64, locked: f64, inventory: f64) -> Result<(), String> {
    let c = db.client().await?;
    c.execute(
        "INSERT INTO equity (at, paper, purse, locked, inventory) VALUES ($1, $2, $3, $4, $5) ON CONFLICT DO NOTHING",
        &[&at, &paper, &purse, &locked, &inventory],
    )
    .await
    .map_err(|e| e.to_string())?;
    Ok(())
}

pub async fn equity_since(db: &Database, paper: bool, since: i64) -> Result<Vec<Value>, String> {
    let c = db.client().await?;
    let rows = c
        .query("SELECT at, purse, locked, inventory FROM equity WHERE paper = $1 AND at >= $2 ORDER BY at", &[&paper, &since])
        .await
        .map_err(|e| e.to_string())?;
    Ok(rows
        .iter()
        .map(|r| {
            let (purse, locked, inv): (f64, f64, f64) = (r.get(1), r.get(2), r.get(3));
            json!({"at": r.get::<_, i64>(0), "purse": purse, "locked": locked, "inventory": inv, "total": purse + locked + inv})
        })
        .collect())
}
