//! The live market: the latest snapshot, every product's history and the scored flips. One writer (the poller)
//! calls [`MarketState::apply`]; readers get cheap `Arc` snapshots and never wait on scoring.

use super::history::{Point, ProductHistory};
use super::model::Snapshot;
use crate::score::detect::HistoryStats;
use crate::score::{rank, score, Opportunity, ScoreConfig};
use parking_lot::{Mutex, RwLock};
use std::collections::HashMap;
use std::sync::Arc;

pub struct MarketState {
    snapshot: RwLock<Arc<Snapshot>>,
    history: Mutex<HashMap<String, ProductHistory>>,
    flips: RwLock<Arc<Vec<Opportunity>>>,
    config: RwLock<ScoreConfig>,
    /// The `lastUpdated` of each applied snapshot, for anything that acts on market updates (the order manager).
    updates: tokio::sync::watch::Sender<i64>,
}

/// Summary for /api/v1/market/status and the health checks.
#[derive(Clone, Debug, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MarketStatus {
    pub last_updated: i64,
    pub fetched_at: i64,
    pub products: usize,
    pub scored: usize,
    pub eligible: usize,
}

impl Default for MarketState {
    fn default() -> Self {
        MarketState::new(ScoreConfig::default())
    }
}

impl MarketState {
    pub fn new(config: ScoreConfig) -> MarketState {
        MarketState {
            snapshot: RwLock::new(Arc::new(Snapshot::default())),
            history: Mutex::new(HashMap::new()),
            flips: RwLock::new(Arc::new(Vec::new())),
            config: RwLock::new(config),
            updates: tokio::sync::watch::channel(0).0,
        }
    }

    pub fn snapshot(&self) -> Arc<Snapshot> {
        self.snapshot.read().clone()
    }

    pub fn flips(&self) -> Arc<Vec<Opportunity>> {
        self.flips.read().clone()
    }

    /// Wakes when a new snapshot has been applied and scored.
    pub fn subscribe(&self) -> tokio::sync::watch::Receiver<i64> {
        self.updates.subscribe()
    }

    pub fn config(&self) -> ScoreConfig {
        self.config.read().clone()
    }

    /// New scoring settings; applied from the next snapshot (call [`rescore`](Self::rescore) to apply now).
    pub fn set_config(&self, c: ScoreConfig) {
        *self.config.write() = c;
    }

    pub fn status(&self) -> MarketStatus {
        let s = self.snapshot();
        let f = self.flips();
        MarketStatus {
            last_updated: s.last_updated,
            fetched_at: s.fetched_at,
            products: s.products.len(),
            scored: f.len(),
            eligible: f.iter().filter(|o| o.eligible).count(),
        }
    }

    /// History statistics for one product at `now`.
    pub fn stats(&self, id: &str, now: i64) -> HistoryStats {
        self.history.lock().get(id).map(|h| stats_of(h, now)).unwrap_or_default()
    }

    /// Loads older closes (oldest first) into history, before the first live snapshot.
    pub fn restore(&self, points: impl IntoIterator<Item = (String, Point)>) {
        let mut hist = self.history.lock();
        for (id, p) in points {
            hist.entry(id).or_default().restore(p);
        }
    }

    /// Takes in a new snapshot: records every product's point and re-scores everything. Returns the points recorded
    /// (for the history writer). Snapshots not newer than the current one are ignored.
    pub fn apply(&self, snap: Snapshot) -> Vec<(String, Point)> {
        if snap.last_updated <= self.snapshot.read().last_updated {
            return Vec::new();
        }
        let at = snap.last_updated;
        let mut points = Vec::with_capacity(snap.products.len());
        {
            let mut hist = self.history.lock();
            for (id, p) in &snap.products {
                let pt = Point::of(p, at);
                hist.entry(id.clone()).or_default().push(pt);
                points.push((id.clone(), pt));
            }
        }
        *self.snapshot.write() = Arc::new(snap);
        self.rescore(at);
        self.updates.send_replace(at);
        points
    }

    /// Re-scores the current snapshot with the current settings, as of `now`.
    pub fn rescore(&self, now: i64) {
        let snap = self.snapshot();
        let cfg = self.config();
        let stats: Vec<(String, HistoryStats)> = {
            let hist = self.history.lock();
            snap.products.keys().map(|id| (id.clone(), hist.get(id).map(|h| stats_of(h, now)).unwrap_or_default())).collect()
        };
        let scored = stats.iter().filter_map(|(id, s)| score(&snap.products[id], s, &cfg)).collect();
        *self.flips.write() = Arc::new(rank(scored));
    }
}

fn stats_of(h: &ProductHistory, now: i64) -> HistoryStats {
    let (bid_churn, ask_churn) = h.churn_per_hour(now);
    HistoryStats {
        median_spread_24h: h.median_spread_24h(now),
        median_mid_24h: h.median_mid(now, 24),
        median_mid_7d: h.median_mid(now, 168),
        bid_churn_per_hour: bid_churn,
        ask_churn_per_hour: ask_churn,
        coverage_hours: h.coverage_hours(now),
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::market::model::parse;

    const SAMPLE: &[u8] = include_bytes!("../../tests/fixtures/bazaar_sample.json");

    #[test]
    fn apply_scores_a_real_snapshot_and_ignores_stale_ones() {
        let m = MarketState::default();
        let snap = parse(SAMPLE, 1).unwrap();
        let at = snap.last_updated;
        let pts = m.apply(snap.clone());
        assert_eq!(pts.len(), 4);
        let st = m.status();
        assert_eq!(st.products, 4);
        assert!(st.scored >= 2, "two-sided products are scored: {:?}", st);
        // Same lastUpdated again: ignored.
        assert!(m.apply(snap).is_empty());
        assert_eq!(m.stats("ENCHANTED_DIAMOND", at).median_spread_24h.is_some(), true);
        let flips = m.flips();
        assert!(flips.windows(2).all(|w| w[0].eligible >= w[1].eligible));
    }
}
