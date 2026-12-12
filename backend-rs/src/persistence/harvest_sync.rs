//! Fills the hours of Bazaar history SkyBz missed while its backend was off, from the always-on harvester
//! (SkyFlip's `skyflip-harvester`, whose Bazaar half keeps exactly SkyBz's `bazaar_minute` rows).
//!
//! At startup (before the in-memory history is restored, so the restore sees the filled hours) and every few hours
//! after: rows per hour are compared over the minute-history window, and every hour where the harvester has clearly
//! more is fetched (one hour per request) and written through the normal history writer, which also rebuilds the
//! hourly candles. Rows SkyBz already has are left alone (`ON CONFLICT DO NOTHING`). Off unless `HARVEST_URL` and
//! `HARVEST_TOKEN` are set; a harvester that cannot be reached is logged and tried again next time, never fatal.

use super::db::Database;
use super::market_repo::{write_batch, HOUR_MS};
use crate::market::history::Point;
use crate::util::now_ms;
use serde::Deserialize;
use std::collections::BTreeMap;
use std::sync::Arc;
use std::time::Duration;

/// How often after startup.
pub const EVERY: Duration = Duration::from_secs(3 * 3600);
/// The hour still being written on both sides is left for the next run.
const SETTLE_MS: i64 = 2 * 60_000;

#[derive(Deserialize)]
struct Counts {
    hours: BTreeMap<String, i64>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Row {
    product_id: String,
    at: i64,
    bid: f64,
    ask: f64,
    insta_sells_week: i64,
    insta_buys_week: i64,
}

#[derive(Deserialize)]
struct Export {
    rows: Vec<Row>,
}

/// The hours worth fetching: the harvester has at least 5% (and 50 rows) more than SkyBz. Small differences are
/// products that appeared or vanished, not a gap.
pub fn missing_hours(theirs: &BTreeMap<i64, i64>, ours: &BTreeMap<i64, i64>) -> Vec<i64> {
    theirs
        .iter()
        .filter(|(h, n)| {
            let have = ours.get(h).copied().unwrap_or(0);
            **n > have + 50 && (**n as f64) > have as f64 * 1.05
        })
        .map(|(h, _)| *h)
        .collect()
}

pub struct HarvestSync {
    url: String,
    token: String,
    http: reqwest::Client,
}

impl HarvestSync {
    /// None when not configured.
    pub fn new(url: &str, token: &str) -> Option<HarvestSync> {
        if url.is_empty() || token.is_empty() {
            return None;
        }
        if url.starts_with("http://") && !(url.contains("://127.0.0.1") || url.contains("://localhost")) {
            tracing::warn!(target: "DATABASE", "HARVEST_URL is plain http to another machine: keep it on your LAN or a private network");
        }
        let http = reqwest::Client::builder().timeout(Duration::from_secs(60)).build().ok()?;
        Some(HarvestSync { url: url.trim_end_matches('/').to_string(), token: token.to_string(), http })
    }

    async fn get<T: for<'de> Deserialize<'de>>(&self, path: &str) -> Result<T, String> {
        let r = self.http.get(format!("{}{}", self.url, path)).header("X-Admin-Token", &self.token).send().await.map_err(|e| e.to_string())?;
        if !r.status().is_success() {
            return Err(format!("{} answered HTTP {}", path.split('?').next().unwrap_or(path), r.status()));
        }
        r.json::<T>().await.map_err(|e| e.to_string())
    }

    async fn ours(db: &Database, since: i64, until: i64) -> Result<BTreeMap<i64, i64>, String> {
        let c = db.client().await?;
        let rows = c
            .query("SELECT at / 3600000, count(*) FROM bazaar_minute WHERE at >= $1 AND at < $2 GROUP BY at / 3600000", &[&since, &until])
            .await
            .map_err(|e| e.to_string())?;
        Ok(rows.iter().map(|r| (r.get::<_, i64>(0), r.get::<_, i64>(1))).collect())
    }

    /// One pass over the last `days`. Returns (hours filled, rows written).
    pub async fn run(&self, db: &Database, days: i64) -> Result<(usize, usize), String> {
        let now = now_ms();
        let since = (now - days * 86_400_000) / HOUR_MS * HOUR_MS;
        let until = (now - SETTLE_MS) / HOUR_MS * HOUR_MS;
        if until <= since {
            return Ok((0, 0));
        }
        let theirs: Counts = self.get(&format!("/api/v1/admin/bazaar/counts?since={}&until={}", since, until)).await?;
        let theirs: BTreeMap<i64, i64> = theirs.hours.into_iter().filter_map(|(h, n)| h.parse().ok().map(|h| (h, n))).collect();
        let ours = Self::ours(db, since, until).await?;
        let (mut hours, mut written) = (0, 0);
        for h in missing_hours(&theirs, &ours) {
            let from = h * HOUR_MS;
            let page: Export = self.get(&format!("/api/v1/admin/bazaar/export?from={}&to={}", from, from + HOUR_MS)).await?;
            let mut rows: Vec<(String, Point)> = page
                .rows
                .into_iter()
                .map(|r| {
                    (
                        r.product_id,
                        Point { at: r.at, bid: r.bid, ask: r.ask, insta_sells_week: r.insta_sells_week, insta_buys_week: r.insta_buys_week },
                    )
                })
                .collect();
            rows.sort_by_key(|(_, p)| p.at);
            // In slices, so one statement never carries a whole hour.
            for chunk in rows.chunks(5_000) {
                write_batch(db, chunk).await?;
            }
            hours += 1;
            written += rows.len();
        }
        Ok((hours, written))
    }

    /// `run` with the outcome logged.
    pub async fn run_logged(&self, db: &Database, days: i64) {
        match self.run(db, days).await {
            Ok((0, _)) => tracing::info!(target: "DATABASE", "Harvester sync: no Bazaar hours missing"),
            Ok((h, n)) => tracing::info!(target: "DATABASE", "Harvester sync: filled {} missing hour(s) of Bazaar history ({} rows)", h, n),
            Err(e) => tracing::warn!(target: "DATABASE", "Harvester sync failed (tried again later): {}", crate::log::sanitize(&e)),
        }
    }

    /// Every few hours after startup.
    pub async fn run_periodically(self: Arc<Self>, db: Arc<Database>, days: i64) {
        loop {
            tokio::time::sleep(EVERY).await;
            self.run_logged(&db, days).await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_clear_gaps_are_fetched() {
        let theirs = BTreeMap::from([(1, 135_000), (2, 135_000), (3, 135_000), (4, 400)]);
        // Hour 1 whole, hour 2 missing, hour 3 half there, hour 4 a few products more (not a gap).
        let ours = BTreeMap::from([(1, 134_900), (3, 67_000), (4, 360)]);
        assert_eq!(missing_hours(&theirs, &ours), vec![2, 3]);
    }
}
