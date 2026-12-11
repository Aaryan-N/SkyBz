//! HTTP API. `/health` and `/ready` are open (for probes); everything under `/api/v1` needs the admin token
//! (`X-Admin-Token`), since the dashboard and the Discord bot are its only clients.

use crate::market::state::MarketState;
use crate::orders::config::RiskConfig;
use crate::orders::engine::{Actor, ControlRequest, Orders};
use crate::persistence::db::Database;
use crate::persistence::market_repo::WriterStats;
use crate::provider::bazaar::BazaarPoller;
use crate::util::now_ms;
use axum::extract::{Path, Query, Request, State};
use axum::http::{HeaderMap, StatusCode};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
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
    pub orders: Option<Arc<Orders>>,
    admin_token: String,
}

impl AppState {
    pub fn new(admin_token: String, db: Option<Arc<Database>>, market: Arc<MarketState>, now: i64) -> AppState {
        AppState { started_at: now, ready: AtomicBool::new(false), db, market, poller: None, writer: Arc::default(), orders: None, admin_token }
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

// The dashboard: static files built into the binary. They hold no secrets; the admin token is typed into the page
// and kept in the browser's local storage.
const DASH_HTML: &str = include_str!("../../dashboard/index.html");
const DASH_JS: &str = include_str!("../../dashboard/app.js");
const DASH_CSS: &str = include_str!("../../dashboard/style.css");
const DASH_ICON: &str = include_str!("../../dashboard/favicon.svg");

fn static_file(body: &'static str, content_type: &'static str) -> Response {
    (
        [
            (axum::http::header::CONTENT_TYPE, content_type),
            (axum::http::header::CACHE_CONTROL, "no-cache"),
            (axum::http::header::X_CONTENT_TYPE_OPTIONS, "nosniff"),
            (axum::http::header::X_FRAME_OPTIONS, "DENY"),
            (axum::http::header::REFERRER_POLICY, "no-referrer"),
            (
                axum::http::header::CONTENT_SECURITY_POLICY,
                "default-src 'self'; img-src 'self' data:; style-src 'self'; script-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'none'",
            ),
        ],
        body,
    )
        .into_response()
}

pub fn router(state: Arc<AppState>) -> Router {
    let api = Router::new()
        .route("/flips", get(flips))
        .route("/products/{id}", get(product))
        .route("/market/status", get(market_status))
        .route("/market/book", get(market_book))
        .route("/orders", get(orders_summary))
        .route("/orders/history", get(orders_history))
        .route("/flips/{id}/cancel", post(cancel_flip))
        .route("/flips/{id}/forget", post(forget_flip))
        .route("/control", post(control))
        .route("/config/risk", get(get_risk).put(put_risk))
        .route("/profit", get(profit))
        .route("/notices", get(notices))
        .route("/audit", get(audit))
        .route("/logs", get(logs))
        .route("/executor/heartbeat", post(executor_heartbeat))
        .route("/executor/next", get(executor_next))
        .route("/executor/result", post(executor_result))
        .route("/executor/observe", post(executor_observe))
        .route_layer(middleware::from_fn_with_state(state.clone(), require_admin));
    Router::new()
        .route("/health", get(health))
        .route("/ready", get(ready))
        .route("/", get(|| async { static_file(DASH_HTML, "text/html; charset=utf-8") }))
        .route("/app.js", get(|| async { static_file(DASH_JS, "text/javascript; charset=utf-8") }))
        .route("/style.css", get(|| async { static_file(DASH_CSS, "text/css; charset=utf-8") }))
        .route("/favicon.svg", get(|| async { static_file(DASH_ICON, "image/svg+xml") }))
        .nest("/api/v1", api)
        .with_state(state)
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
    let limit = q.limit.unwrap_or(50).clamp(1, 5000);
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

/// Every product's top of book in a compact form, for the mod's Bazaar overlays (which mark orders as top, matched or
/// outbid): the best two price levels of each side with their order counts and amounts, the hourly flows, and the
/// in-game name. About a tenth of the size of `/flips?all=true`.
async fn market_book(State(s): State<Arc<AppState>>) -> Response {
    let snap = s.market.snapshot();
    let names = match &s.orders {
        Some(o) => o.names().await,
        None => Default::default(),
    };
    Json(book_json(&snap.products, &names, snap.last_updated)).into_response()
}

fn book_json(
    products: &std::collections::HashMap<String, Arc<crate::market::model::Product>>,
    names: &std::collections::HashMap<String, String>,
    last_updated: i64,
) -> serde_json::Value {
    let side = |l: &[crate::market::model::Level]| -> serde_json::Value {
        let at = |i: usize| l.get(i).map(|v| serde_json::json!([v.price, v.orders, v.amount])).unwrap_or(serde_json::Value::Null);
        serde_json::json!([at(0), at(1)])
    };
    let mut ids: Vec<&String> = products.keys().collect();
    ids.sort();
    let list: Vec<serde_json::Value> = ids
        .into_iter()
        .map(|id| {
            let p = &products[id];
            serde_json::json!({
                "i": id,
                "n": names.get(id),
                "b": side(&p.bids),
                "a": side(&p.asks),
                "s": p.insta_sells_week as f64 / 168.0,
                "u": p.insta_buys_week as f64 / 168.0,
            })
        })
        .collect();
    serde_json::json!({ "lastUpdated": last_updated, "products": list })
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

/// Who is calling, from `X-Operator` (e.g. the Discord user) and `X-Source` (discord, dashboard, api).
fn actor(h: &HeaderMap) -> Actor {
    let clean = |name: &str, def: &str, max: usize| -> String {
        let v: String = h.get(name).and_then(|v| v.to_str().ok()).unwrap_or("").chars().filter(|c| !c.is_control()).take(max).collect();
        if v.trim().is_empty() {
            def.to_string()
        } else {
            v.trim().to_string()
        }
    };
    Actor { name: clean("X-Operator", "api", 100), source: clean("X-Source", "api", 20).to_lowercase() }
}

fn orders_of(s: &AppState) -> Result<&Arc<Orders>, Response> {
    s.orders.as_ref().ok_or_else(|| error(StatusCode::SERVICE_UNAVAILABLE, "the order manager is not running"))
}

fn refused(m: String) -> Response {
    error(StatusCode::CONFLICT, &m)
}

async fn orders_summary(State(s): State<Arc<AppState>>) -> Response {
    match orders_of(&s) {
        Ok(o) => Json(o.summary().await).into_response(),
        Err(r) => r,
    }
}

#[derive(Deserialize)]
struct LimitQuery {
    limit: Option<usize>,
}

async fn orders_history(State(s): State<Arc<AppState>>, Query(q): Query<LimitQuery>) -> Response {
    match orders_of(&s) {
        Ok(o) => Json(serde_json::json!({ "flips": o.history(q.limit.unwrap_or(50).clamp(1, 500)).await })).into_response(),
        Err(r) => r,
    }
}

async fn cancel_flip(State(s): State<Arc<AppState>>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    let o = match orders_of(&s) {
        Ok(o) => o,
        Err(r) => return r,
    };
    match o.cancel_flip(&id, &actor(&headers)).await {
        Ok(()) => Json(serde_json::json!({"ok": true})).into_response(),
        Err(m) => refused(m),
    }
}

async fn forget_flip(State(s): State<Arc<AppState>>, headers: HeaderMap, Path(id): Path<String>) -> Response {
    let o = match orders_of(&s) {
        Ok(o) => o,
        Err(r) => return r,
    };
    match o.forget_flip(&id, &actor(&headers)).await {
        Ok(()) => Json(serde_json::json!({"ok": true})).into_response(),
        Err(m) => refused(m),
    }
}

async fn control(State(s): State<Arc<AppState>>, headers: HeaderMap, Json(req): Json<ControlRequest>) -> Response {
    let o = match orders_of(&s) {
        Ok(o) => o,
        Err(r) => return r,
    };
    match o.control(req, &actor(&headers)).await {
        Ok(c) => Json(serde_json::json!({"ok": true, "control": c})).into_response(),
        Err(m) => refused(m),
    }
}

// The in-game executor (the mod) polls these with the admin token.

async fn executor_heartbeat(State(s): State<Arc<AppState>>, Json(hb): Json<crate::orders::live::Heartbeat>) -> Response {
    match orders_of(&s) {
        Ok(o) => Json(o.executor_heartbeat(hb).await).into_response(),
        Err(r) => r,
    }
}

async fn executor_next(State(s): State<Arc<AppState>>) -> Response {
    match orders_of(&s) {
        Ok(o) => Json(serde_json::json!({ "command": o.executor_next().await })).into_response(),
        Err(r) => r,
    }
}

async fn executor_result(State(s): State<Arc<AppState>>, Json(r): Json<crate::orders::live::ExecResult>) -> Response {
    let o = match orders_of(&s) {
        Ok(o) => o,
        Err(r) => return r,
    };
    match o.executor_result(r).await {
        Ok(()) => Json(serde_json::json!({"ok": true})).into_response(),
        Err(m) => refused(m),
    }
}

async fn executor_observe(State(s): State<Arc<AppState>>, Json(ob): Json<crate::orders::live::Observation>) -> Response {
    match orders_of(&s) {
        Ok(o) => {
            o.executor_observe(ob).await;
            Json(serde_json::json!({"ok": true})).into_response()
        }
        Err(r) => r,
    }
}

async fn get_risk(State(s): State<Arc<AppState>>) -> Response {
    match orders_of(&s) {
        Ok(o) => Json(o.risk().await).into_response(),
        Err(r) => r,
    }
}

async fn put_risk(State(s): State<Arc<AppState>>, headers: HeaderMap, Json(r): Json<RiskConfig>) -> Response {
    let o = match orders_of(&s) {
        Ok(o) => o,
        Err(r) => return r,
    };
    match o.set_risk(r, &actor(&headers)).await {
        Ok(r) => Json(serde_json::json!({"ok": true, "risk": r})).into_response(),
        Err(m) => error(StatusCode::BAD_REQUEST, &m),
    }
}

async fn profit(State(s): State<Arc<AppState>>) -> Response {
    let o = match orders_of(&s) {
        Ok(o) => o,
        Err(r) => return r,
    };
    match o.profit().await {
        Ok(v) => Json(v).into_response(),
        Err(m) => error(StatusCode::SERVICE_UNAVAILABLE, &m),
    }
}

#[derive(Deserialize)]
struct SinceQuery {
    since: Option<u64>,
}

async fn notices(State(s): State<Arc<AppState>>, Query(q): Query<SinceQuery>) -> Response {
    match orders_of(&s) {
        Ok(o) => {
            let (list, last) = o.notices_since(q.since.unwrap_or(0)).await;
            // `boot` changes when the backend restarts (notice numbers start again from 1).
            Json(serde_json::json!({"notices": list, "last": last, "boot": s.started_at})).into_response()
        }
        Err(r) => r,
    }
}

async fn audit(State(s): State<Arc<AppState>>, Query(q): Query<LimitQuery>) -> Response {
    let o = match orders_of(&s) {
        Ok(o) => o,
        Err(r) => return r,
    };
    match o.audit_log(q.limit.unwrap_or(50).clamp(1, 500) as i64).await {
        Ok(v) => Json(serde_json::json!({"entries": v})).into_response(),
        Err(m) => error(StatusCode::SERVICE_UNAVAILABLE, &m),
    }
}

#[derive(Deserialize)]
struct LogsQuery {
    since: Option<u64>,
    level: Option<String>,
    limit: Option<usize>,
}

async fn logs(Query(q): Query<LogsQuery>) -> Response {
    let (lines, last) = crate::log::recent(q.since.unwrap_or(0), q.level.as_deref(), q.limit.unwrap_or(300).clamp(1, 2000));
    Json(serde_json::json!({"lines": lines, "last": last})).into_response()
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

    #[test]
    fn market_book_is_compact_top_of_book() {
        use crate::market::model::{Level, Product};
        let lvl = |price, orders, amount| Level { price, orders, amount };
        let p = Product {
            id: "COAL".into(),
            bids: vec![lvl(10.0, 2, 640), lvl(9.9, 1, 64), lvl(9.0, 1, 1)],
            asks: vec![lvl(12.0, 1, 100)],
            insta_sells_week: 1680,
            insta_buys_week: 3360,
            ..Default::default()
        };
        let mut products = std::collections::HashMap::new();
        products.insert("COAL".to_string(), Arc::new(p));
        let mut names = std::collections::HashMap::new();
        names.insert("COAL".to_string(), "Coal".to_string());
        let v = book_json(&products, &names, 5);
        assert_eq!(v["lastUpdated"], 5);
        let c = &v["products"][0];
        assert_eq!(c["i"], "COAL");
        assert_eq!(c["n"], "Coal");
        assert_eq!(c["b"], serde_json::json!([[10.0, 2, 640], [9.9, 1, 64]]));
        assert_eq!(c["a"], serde_json::json!([[12.0, 1, 100], null]));
        assert_eq!(c["s"], 10.0);
        assert_eq!(c["u"], 20.0);
    }
}
