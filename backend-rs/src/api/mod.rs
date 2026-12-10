//! HTTP API: health probes now; the REST API, WebSocket and dashboard are added feature by feature.

use crate::persistence::db::Database;
use crate::util::now_ms;
use axum::extract::State;
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Response};
use axum::routing::get;
use axum::{Json, Router};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;

pub struct AppState {
    pub started_at: i64,
    pub ready: AtomicBool,
    pub db: Option<Arc<Database>>,
    admin_token: String,
}

impl AppState {
    pub fn new(admin_token: String, db: Option<Arc<Database>>, now: i64) -> AppState {
        AppState { started_at: now, ready: AtomicBool::new(false), db, admin_token }
    }

    /// Constant-time check of the `X-Admin-Token` header (dashboard and Discord bot).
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

pub fn router(state: Arc<AppState>) -> Router {
    Router::new().route("/health", get(health)).route("/ready", get(ready)).with_state(state)
}

async fn health(State(s): State<Arc<AppState>>) -> Response {
    let db = match &s.db {
        None => "disabled",
        Some(db) if db.available() => "up",
        Some(_) => "down",
    };
    Json(serde_json::json!({
        "status": "ok",
        "version": env!("SKYBZ_VERSION"),
        "protocol": env!("SKYBZ_PROTOCOL").parse::<i32>().unwrap_or(1),
        "uptimeMs": now_ms() - s.started_at,
        "database": db,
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
