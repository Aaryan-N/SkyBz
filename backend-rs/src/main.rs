//! SkyBz backend. Startup order: config → database (optional) → migrations → HTTP → mark ready. Each optional
//! dependency degrades instead of failing: with no database, there is no history or ledger and live trading stays
//! off.

mod api;
mod config;
mod log;
mod market;
mod persistence;
mod provider;
mod score;
mod util;

use mimalloc::MiMalloc;
use std::sync::atomic::Ordering;
use std::sync::Arc;

#[global_allocator]
static GLOBAL: MiMalloc = MiMalloc;

#[tokio::main]
async fn main() {
    crate::log::init();
    let cfg = config::AppConfig::from_environment();
    tracing::info!(target: "SERVER", "SkyBz backend {} starting: {}", env!("SKYBZ_VERSION"), cfg.describe());
    let problems = cfg.validate();
    if !problems.is_empty() {
        for p in &problems {
            tracing::error!(target: "CONFIG", "{}", p);
        }
        std::process::exit(2);
    }

    let db = if cfg.database_enabled {
        match persistence::db::Database::new(&cfg.database_url, &cfg.database_user, &cfg.database_password) {
            Ok(db) => {
                let db = Arc::new(db);
                db.migrate().await;
                Some(db)
            }
            Err(e) => {
                tracing::error!(target: "DATABASE", "Invalid database settings: {}", crate::log::sanitize(&e));
                None
            }
        }
    } else {
        tracing::warn!(target: "DATABASE", "Database disabled: no history, no ledger, live trading stays off");
        None
    };

    let state = Arc::new(api::AppState::new(cfg.admin_token.clone(), db, util::now_ms()));
    let app = api::router(state.clone());
    let addr = format!("{}:{}", cfg.bind_host, cfg.port);
    let listener = match tokio::net::TcpListener::bind(&addr).await {
        Ok(l) => l,
        Err(e) => {
            tracing::error!(target: "SERVER", "Cannot listen on {}: {}", addr, e);
            std::process::exit(1);
        }
    };
    state.ready.store(true, Ordering::Release);
    tracing::info!(target: "SERVER", "Listening on http://{}", addr);
    if let Err(e) = axum::serve(listener, app).with_graceful_shutdown(shutdown_signal()).await {
        tracing::error!(target: "SERVER", "Server error: {}", e);
    }
    tracing::info!(target: "SERVER", "Stopped");
}

async fn shutdown_signal() {
    let _ = tokio::signal::ctrl_c().await;
    tracing::info!(target: "SERVER", "Shutting down");
}
