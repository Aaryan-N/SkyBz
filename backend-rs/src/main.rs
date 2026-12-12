//! SkyBz backend. Startup order: config → database (optional) → migrations → HTTP → mark ready. Each optional
//! dependency degrades instead of failing: with no database, there is no history or ledger and live trading stays
//! off.

mod api;
mod config;
mod log;
mod market;
mod orders;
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
    let dotenv = config::load_dotenv();
    crate::log::init();
    if let Some(p) = dotenv {
        tracing::info!(target: "CONFIG", "Loaded settings from {}", p.display());
    }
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

    let score_cfg = score::ScoreConfig { flipper: market::tax::BazaarFlipper::from_level(cfg.bazaar_flipper_level), ..score::ScoreConfig::default() };
    let market = Arc::new(market::state::MarketState::new(score_cfg));
    let mut state = api::AppState::new(cfg.admin_token.clone(), db.clone(), market.clone(), util::now_ms());

    // History: restore what Postgres has, then write every snapshot behind the market engine.
    // The writer runs whenever a database is configured, so history resumes on its own if Postgres comes up later.
    let points_tx = match db.as_ref() {
        Some(d) => {
            // Missed hours first (the backend was off while the Auction House had the game), so the restore sees them.
            if let Some(h) = persistence::harvest_sync::HarvestSync::new(&cfg.harvest_url, &cfg.harvest_token).map(Arc::new) {
                if d.available() {
                    h.run_logged(d, cfg.history_minute_days).await;
                }
                tokio::spawn(h.run_periodically(d.clone(), cfg.history_minute_days));
            }
            if d.available() {
                match persistence::market_repo::restore(d, &market, util::now_ms()).await {
                    Ok(n) => tracing::info!(target: "DATABASE", "Restored {} history points", n),
                    Err(e) => tracing::warn!(target: "DATABASE", "History restore failed: {}", crate::log::sanitize(&e)),
                }
            }
            let (tx, rx) = tokio::sync::mpsc::channel(64);
            tokio::spawn(persistence::market_repo::run_writer(d.clone(), rx, state.writer.clone()));
            tokio::spawn(persistence::market_repo::run_retention(d.clone(), cfg.history_minute_days, cfg.history_hour_days));
            Some(tx)
        }
        None => None,
    };

    let orders = orders::engine::Orders::load(
        db.clone(),
        market.clone(),
        market::tax::BazaarFlipper::from_level(cfg.bazaar_flipper_level),
        cfg.paper_starting_purse as f64,
        cfg.paper_fill_percent as f64 / 100.0,
        cfg.orders_autostart,
    )
    .await;
    state.orders = Some(orders.clone());
    tokio::spawn(provider::items::run(cfg.hypixel_base_url.clone(), orders.clone()));
    tokio::spawn(orders.run());

    let poller = Arc::new(provider::bazaar::BazaarPoller::new(&cfg.hypixel_base_url, market.clone(), points_tx));
    state.poller = Some(poller.clone());
    tokio::spawn(poller.run());

    let state = Arc::new(state);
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
