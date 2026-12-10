//! HTTP API. `/health` and `/ready` are open (for probes); everything under `/api/v1` needs the admin token
//! (`X-Admin-Token`), since the dashboard and the Discord bot are its only clients.

use crate::market::state::MarketState;
use crate::persistence::db::Database;
use crate::persistence::market_repo::WriterStats;
use crate::provider::bazaar::BazaarPoller;
use crate::util::now_ms;
use axum::extract::{Path, Query, Request, State};
use axum::http::{HeaderMap, StatusCode};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use axum::{Json, Router};
use serde::Deserialize;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

/// Market data older than this makes /health report "degraded".
pub const STALE_MS: i64 = 120_000;

pub struct AppState {
    pub started_at: i64,
    pub ready: AtomicBool,
    pub db: Option<Arc<Database>>,
    pub market: Arc<MarketState>,
    pub poller: Option<Arc<BazaarPoller>>,
    pub writer: Arc<WriterStats>,
    admin_token: String,
}

impl AppState {
    pub fn new(admin_token: String, db: Option<Arc<Database>>, market: Arc<MarketState>, now: i64) -> AppState {
        AppState { started_at: now, ready: AtomicBool::new(false), db, market, poller: None, writer: Arc::default(), admin_token }
    }

    /// Constant-time check of the `X-Admin-Token` header.
    pub fn is_admin(&self, headers: &HeaderMap) -> bool {
        let given = headers.get("X-Admin-Token").and_then(|v| v.to_str().ok()).unwrap_or("");
        token_matches(&self.admin_token, given)
    }
}

/// True when `given` equals `expected`, compared in constant time; an empty or short expected token never matches.
pub fn token_matches(expected: &str, given: &str) -> bool {
    use subtle::ConstantTimeEq;
    expected.len() >= 16 && expected.len() == given.len() && bool::from(expected.as_bytes().ct_eq(given.as_bytes()))
}

fn error(status: StatusCode, message: &str) -> Response {
    (status, Json(serde_json::json!({ "message": message }))).into_response()
}

async fn require_admin(State(s): State<Arc<AppState>>, req: Request, next: Next) -> Response {
    if s.is_admin(req.headers()) {
        next.run(req).await
    } else {
        error(StatusCode::UNAUTHORIZED, "admin token required (X-Admin-Token)")
    }
}

pub fn router(state: Arc<AppState>) -> Router {
    let api = Router::new()
        .route("/flips", get(flips))
        .route("/products/{id}", get(product))
        .route("/market/status", get(market_status))
        .route_layer(middleware::from_fn_with_state(state.clone(), require_admin));
    Router::new().route("/health", get(health)).route("/ready", get(ready)).nest("/api/v1", api).with_state(state)
}

async fn health(State(s): State<Arc<AppState>>) -> Response {
    let db = match &s.db {
        None => "disabled",
        Some(db) if db.available() => "up",
        Some(_) => "down",
    };
    let now = now_ms();
    let snap = s.market.snapshot();
    let market_age = if snap.fetched_at > 0 { Some(now - snap.fetched_at) } else { None };
    let stale = market_age.is_none_or(|a| a > STALE_MS);
    Json(serde_json::json!({
        "status": if stale || db == "down" { "degraded" } else { "ok" },
        "version": env!("SKYBZ_VERSION"),
        "protocol": env!("SKYBZ_PROTOCOL").parse::<i32>().unwrap_or(1),
        "uptimeMs": now - s.started_at,
        "database": db,
        "marketAgeMs": market_age,
    }))
    .into_response()
}

async fn ready(State(s): State<Arc<AppState>>) -> Response {
    if s.ready.load(Ordering::Acquire) {
        (StatusCode::OK, Json(serde_json::json!({"ready": true}))).into_response()
    } else {
        (StatusCode::SERVICE_UNAVAILABLE, Json(serde_json::json!({"ready": false}))).into_response()
    }
}

#[derive(Deserialize)]
struct FlipsQuery {
    limit: Option<usize>,
    /// Include products that fail the gates (with their reasons).
    all: Option<bool>,
}

async fn flips(State(s): State<Arc<AppState>>, Query(q): Query<FlipsQuery>) -> Response {
    let all = q.all.unwrap_or(false);
    let limit = q.limit.unwrap_or(50).clamp(1, 500);
    let f = s.market.flips();
    let list: Vec<_> = f.iter().filter(|o| all || o.eligible).take(limit).collect();
    Json(serde_json::json!({ "lastUpdated": s.market.snapshot().last_updated, "flips": list })).into_response()
}

async fn product(State(s): State<Arc<AppState>>, Path(id): Path<String>) -> Response {
    let id = id.to_uppercase();
    let snap = s.market.snapshot();
    let Some(p) = snap.products.get(&id) else {
        return error(StatusCode::NOT_FOUND, "unknown product");
    };
    let stats = s.market.stats(&id, snap.last_updated);
    let flip = s.market.flips().iter().find(|o| o.product_id == id).cloned();
    let lvl = |l: &crate::market::model::Level| serde_json::json!({"price": l.price, "amount": l.amount, "orders": l.orders});
    Json(serde_json::json!({
        "productId": id,
        "lastUpdated": snap.last_updated,
        "bids": p.bids.iter().map(lvl).collect::<Vec<_>>(),
        "asks": p.asks.iter().map(lvl).collect::<Vec<_>>(),
        "bidVolume": p.bid_volume,
        "askVolume": p.ask_volume,
        "instaSellsWeek": p.insta_sells_week,
        "instaBuysWeek": p.insta_buys_week,
        "history": {
            "medianSpread24h": stats.median_spread_24h,
            "medianMid24h": stats.median_mid_24h,
            "medianMid7d": stats.median_mid_7d,
            "bidChurnPerHour": stats.bid_churn_per_hour,
            "askChurnPerHour": stats.ask_churn_per_hour,
            "coverageHours": stats.coverage_hours,
        },
        "flip": flip,
    }))
    .into_response()
}

async fn market_status(State(s): State<Arc<AppState>>) -> Response {
    Json(serde_json::json!({
        "market": s.market.status(),
        "poller": s.poller.as_ref().map(|p| p.status()),
        "history": {
            "rowsWritten": s.writer.rows_written.load(Ordering::Relaxed),
            "rowsDropped": s.writer.rows_dropped.load(Ordering::Relaxed),
        },
    }))
    .into_response()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn admin_token_compare() {
        let t = "0123456789abcdef";
        assert!(token_matches(t, t));
        assert!(!token_matches(t, "0123456789abcdeX"));
        assert!(!token_matches(t, ""));
        assert!(!token_matches("short", "short"));
        assert!(!token_matches("", ""));
    }
}
