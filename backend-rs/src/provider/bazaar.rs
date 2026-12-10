//! Polls `GET /v2/skyblock/bazaar` (keyless). The Bazaar refreshes every ~20 s (`lastUpdated`); `RefreshTiming`
//! (SkyFlip's approach) learns the period and how long after `lastUpdated` a new snapshot is fetchable, sleeps until
//! just before that, then polls quickly until it arrives, so SkyBz sees each refresh within about a second without
//! hammering the API between refreshes.

use super::http::ProviderHttpClient;
use crate::market::history::Point;
use crate::market::model::parse;
use crate::market::state::MarketState;
use crate::util::now_ms;
use parking_lot::Mutex;
use std::collections::VecDeque;
use std::sync::Arc;
use std::time::Duration;
use tokio::sync::mpsc;

const DEFAULT_PERIOD_MS: i64 = 20_000;
const LAG_SAMPLES: usize = 30;
/// Start polling this long before a refresh is expected.
const LEAD_MS: i64 = 1_500;
/// Poll interval around an expected refresh.
const FAST_POLL_MS: i64 = 1_000;
/// Poll interval when the refresh is late or the timing is unknown.
const SLOW_POLL_MS: i64 = 3_000;
const LATE_MS: i64 = 10_000;

pub struct RefreshTiming {
    inner: Mutex<TimingInner>,
}

struct TimingInner {
    period: i64,
    last_updated: i64,
    lags: VecDeque<i64>,
}

impl Default for RefreshTiming {
    fn default() -> Self {
        RefreshTiming { inner: Mutex::new(TimingInner { period: DEFAULT_PERIOD_MS, last_updated: 0, lags: VecDeque::new() }) }
    }
}

impl RefreshTiming {
    /// A refresh was seen: `last_updated` from the API, first fetched at `detected_at`.
    pub fn observe(&self, new_last_updated: i64, detected_at: i64) {
        let mut g = self.inner.lock();
        if g.last_updated > 0 && new_last_updated > g.last_updated {
            let gap = new_last_updated - g.last_updated;
            // Only single-period gaps teach the period (a missed refresh would look like a 40 s period).
            if (10_000..=35_000).contains(&gap) {
                g.period = (g.period as f64 * 0.8 + gap as f64 * 0.2).round() as i64;
            }
        }
        g.last_updated = new_last_updated;
        let lag = detected_at - new_last_updated;
        if (0..30_000).contains(&lag) {
            g.lags.push_back(lag);
            while g.lags.len() > LAG_SAMPLES {
                g.lags.pop_front();
            }
        }
    }

    pub fn period(&self) -> i64 {
        self.inner.lock().period
    }

    /// 20th percentile of how long after `lastUpdated` snapshots became fetchable.
    fn lag_of(g: &TimingInner) -> i64 {
        if g.lags.is_empty() {
            return 0;
        }
        let mut sorted: Vec<i64> = g.lags.iter().copied().collect();
        sorted.sort_unstable();
        sorted[((sorted.len() - 1) as f64 * 0.2).floor() as usize]
    }

    pub fn expected_available_at(&self) -> i64 {
        let g = self.inner.lock();
        if g.last_updated <= 0 {
            0
        } else {
            g.last_updated + g.period + Self::lag_of(&g)
        }
    }

    /// How long to wait before the next poll, given no new data at `now`.
    pub fn next_poll_delay(&self, now: i64) -> i64 {
        let expected = self.expected_available_at();
        if expected <= 0 {
            return SLOW_POLL_MS;
        }
        let until = expected - LEAD_MS - now;
        if until > FAST_POLL_MS {
            return until;
        }
        if now - expected > LATE_MS {
            SLOW_POLL_MS
        } else {
            FAST_POLL_MS
        }
    }
}

/// What the poller reports for health, diagnostics and alerts.
#[derive(Clone, Debug, Default, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PollerStatus {
    pub last_success_at: i64,
    pub last_error_at: i64,
    pub last_error: Option<String>,
    pub consecutive_failures: u32,
    pub snapshots: u64,
    pub period_ms: i64,
    pub last_fetch_ms: i64,
    pub last_score_ms: i64,
}

pub struct BazaarPoller {
    http: ProviderHttpClient,
    url: String,
    market: Arc<MarketState>,
    timing: RefreshTiming,
    status: Mutex<PollerStatus>,
    points: Option<mpsc::Sender<Vec<(String, Point)>>>,
}

impl BazaarPoller {
    pub fn new(base_url: &str, market: Arc<MarketState>, points: Option<mpsc::Sender<Vec<(String, Point)>>>) -> BazaarPoller {
        BazaarPoller {
            http: ProviderHttpClient::new(Duration::from_secs(15)),
            url: format!("{}/v2/skyblock/bazaar", base_url),
            market,
            timing: RefreshTiming::default(),
            status: Mutex::new(PollerStatus { period_ms: DEFAULT_PERIOD_MS, ..Default::default() }),
            points,
        }
    }

    pub fn status(&self) -> PollerStatus {
        self.status.lock().clone()
    }

    fn fail(&self, msg: String) {
        let mut s = self.status.lock();
        s.consecutive_failures += 1;
        s.last_error_at = now_ms();
        if s.consecutive_failures == 1 || s.consecutive_failures % 10 == 0 {
            tracing::warn!(target: "PROVIDER", "Bazaar fetch failed ({} in a row): {}", s.consecutive_failures, crate::log::sanitize(&msg));
        }
        s.last_error = Some(msg);
    }

    /// One poll. Returns true when a new snapshot was applied.
    pub async fn poll_once(&self) -> bool {
        let started = now_ms();
        let res = match self.http.get(&self.url, &[]).await {
            Ok(r) => r,
            Err(e) => {
                self.fail(e);
                return false;
            }
        };
        if !res.ok() {
            self.fail(format!("HTTP {}", res.status));
            return false;
        }
        let fetched_at = now_ms();
        let snap = match parse(&res.body, fetched_at) {
            Ok(s) => s,
            Err(e) => {
                self.fail(e);
                return false;
            }
        };
        let last_updated = snap.last_updated;
        if last_updated <= self.market.snapshot().last_updated {
            let mut s = self.status.lock();
            s.consecutive_failures = 0;
            return false;
        }
        self.timing.observe(last_updated, fetched_at);
        let points = self.market.apply(snap);
        let scored_at = now_ms();
        {
            let mut s = self.status.lock();
            if s.consecutive_failures > 0 {
                tracing::info!(target: "PROVIDER", "Bazaar fetch recovered after {} failure(s)", s.consecutive_failures);
            }
            s.consecutive_failures = 0;
            s.last_error = None;
            s.last_success_at = fetched_at;
            s.snapshots += 1;
            s.period_ms = self.timing.period();
            s.last_fetch_ms = fetched_at - started;
            s.last_score_ms = scored_at - fetched_at;
        }
        if let Some(tx) = &self.points {
            if tx.try_send(points).is_err() {
                tracing::warn!(target: "DATABASE", "History writer is behind; dropped one snapshot's points");
            }
        }
        true
    }

    /// Polls forever.
    pub async fn run(self: Arc<Self>) {
        tracing::info!(target: "PROVIDER", "Polling {}", self.url);
        loop {
            if self.http.cooling_down() {
                tokio::time::sleep(Duration::from_millis(self.http.cool_down_remaining_ms() as u64)).await;
            }
            let fresh = self.poll_once().await;
            if fresh && self.status.lock().snapshots == 1 {
                let st = self.market.status();
                tracing::info!(target: "MARKET", "First snapshot: {} products, {} scored, {} eligible flips", st.products, st.scored, st.eligible);
            }
            let failures = self.status.lock().consecutive_failures;
            let delay = if failures > 0 { (SLOW_POLL_MS * (1 << failures.min(4))).min(60_000) } else { self.timing.next_poll_delay(now_ms()) };
            tokio::time::sleep(Duration::from_millis(delay.max(250) as u64)).await;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn timing_learns_period_and_lag() {
        let t = RefreshTiming::default();
        assert_eq!(t.next_poll_delay(0), SLOW_POLL_MS);
        // Refreshes every 20 s, fetchable 3 s after lastUpdated.
        for i in 1..=10 {
            t.observe(i * 20_000, i * 20_000 + 3_000);
        }
        assert_eq!(t.period(), 20_000);
        assert_eq!(t.expected_available_at(), 200_000 + 20_000 + 3_000);
        // Just after a refresh: sleep until 1.5 s before the next one.
        assert_eq!(t.next_poll_delay(203_500), 223_000 - LEAD_MS - 203_500);
        // Inside the lead window: poll fast. Long overdue: back off.
        assert_eq!(t.next_poll_delay(222_000), FAST_POLL_MS);
        assert_eq!(t.next_poll_delay(240_000), SLOW_POLL_MS);
    }

    #[test]
    fn missed_refreshes_do_not_stretch_the_period() {
        let t = RefreshTiming::default();
        t.observe(20_000, 21_000);
        t.observe(60_000, 61_000); // one refresh missed
        assert_eq!(t.period(), 20_000);
    }
}
