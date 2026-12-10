//! Rolling history per product, kept small enough for every product in memory (about 30 MB for the whole Bazaar):
//! every snapshot for the last hour, a 5-minute close for the last 24 hours and an hourly close for the last 7 days.
//! Fed one point per snapshot, in time order, by the single market writer (and by the restore from Postgres).

use super::model::Product;
use std::collections::VecDeque;

const RAW_WINDOW_MS: i64 = 3_600_000;
const FIVE_MIN_MS: i64 = 300_000;
const FIVE_MIN_KEEP: usize = 288;
const HOUR_MS: i64 = 3_600_000;
const HOURS_KEEP: usize = 168;

/// The top of the book at one moment.
#[derive(Clone, Copy, Debug, PartialEq)]
pub struct Point {
    pub at: i64,
    /// Best buy order (0 when none).
    pub bid: f64,
    /// Best sell offer (0 when none).
    pub ask: f64,
    pub insta_sells_week: i64,
    pub insta_buys_week: i64,
}

impl Point {
    pub fn of(p: &Product, at: i64) -> Point {
        Point {
            at,
            bid: p.best_bid().unwrap_or(0.0),
            ask: p.best_ask().unwrap_or(0.0),
            insta_sells_week: p.insta_sells_week,
            insta_buys_week: p.insta_buys_week,
        }
    }

    fn two_sided(&self) -> bool {
        self.bid > 0.0 && self.ask > 0.0
    }

    pub fn mid(&self) -> Option<f64> {
        self.two_sided().then(|| (self.bid + self.ask) / 2.0)
    }

    pub fn spread_pct(&self) -> Option<f64> {
        self.two_sided().then(|| (self.ask - self.bid) / self.bid)
    }
}

#[derive(Default, Debug)]
pub struct ProductHistory {
    /// When the oldest point still represented was taken (bucket closes overwrite their first point, so it is kept
    /// separately).
    first_at: Option<i64>,
    raw: VecDeque<Point>,
    five_min: VecDeque<Point>,
    hourly: VecDeque<Point>,
}

/// Replaces the close of the current bucket, or starts a new one.
fn push_bucket(q: &mut VecDeque<Point>, p: Point, width: i64, keep: usize) {
    match q.back_mut() {
        Some(last) if last.at / width == p.at / width => *last = p,
        Some(last) if p.at < last.at => {}
        _ => {
            q.push_back(p);
            while q.len() > keep {
                q.pop_front();
            }
        }
    }
}

fn median(mut v: Vec<f64>) -> Option<f64> {
    if v.is_empty() {
        return None;
    }
    v.sort_by(f64::total_cmp);
    let n = v.len();
    Some(if n % 2 == 1 { v[n / 2] } else { (v[n / 2 - 1] + v[n / 2]) / 2.0 })
}

impl ProductHistory {
    /// Adds a point. Points older than the newest one already held are ignored.
    pub fn push(&mut self, p: Point) {
        if self.raw.back().is_some_and(|last| p.at <= last.at) {
            return;
        }
        self.note_first(p.at);
        self.raw.push_back(p);
        while self.raw.front().is_some_and(|f| p.at - f.at > RAW_WINDOW_MS) {
            self.raw.pop_front();
        }
        push_bucket(&mut self.five_min, p, FIVE_MIN_MS, FIVE_MIN_KEEP);
        push_bucket(&mut self.hourly, p, HOUR_MS, HOURS_KEEP);
    }

    /// Restores an older close straight into the buckets (startup restore from Postgres, oldest first).
    pub fn restore(&mut self, p: Point) {
        self.note_first(p.at);
        push_bucket(&mut self.five_min, p, FIVE_MIN_MS, FIVE_MIN_KEEP);
        push_bucket(&mut self.hourly, p, HOUR_MS, HOURS_KEEP);
    }

    fn note_first(&mut self, at: i64) {
        // History is never older than the 7-day hourly window.
        let floor = self.hourly.back().map(|l| l.at - HOURS_KEEP as i64 * HOUR_MS).unwrap_or(i64::MIN);
        self.first_at = Some(self.first_at.map_or(at, |f| f.min(at)).max(floor));
    }

    pub fn latest(&self) -> Option<&Point> {
        self.raw.back()
    }

    /// Median spread % over the last 24 hours (5-minute closes, two-sided only).
    pub fn median_spread_24h(&self, now: i64) -> Option<f64> {
        median(self.five_min.iter().filter(|p| now - p.at <= 86_400_000).filter_map(|p| p.spread_pct()).collect())
    }

    /// Median mid price over the last `hours` hours (5-minute closes up to 24 h, hourly closes beyond).
    pub fn median_mid(&self, now: i64, hours: i64) -> Option<f64> {
        let window = hours * HOUR_MS;
        let src = if hours <= 24 { &self.five_min } else { &self.hourly };
        median(src.iter().filter(|p| now - p.at <= window).filter_map(|p| p.mid()).collect())
    }

    /// How many times per hour someone took the top of the buy side (best bid went up) and the sell side (best ask
    /// went down), over the raw window. This is the undercutting pressure an order at the top will face.
    pub fn churn_per_hour(&self, now: i64) -> (f64, f64) {
        let pts: Vec<&Point> = self.raw.iter().filter(|p| now - p.at <= RAW_WINDOW_MS).collect();
        if pts.len() < 2 {
            return (0.0, 0.0);
        }
        let span_h = ((pts[pts.len() - 1].at - pts[0].at) as f64 / HOUR_MS as f64).max(1.0 / 60.0);
        let mut bid_ups = 0;
        let mut ask_downs = 0;
        for w in pts.windows(2) {
            if w[0].bid > 0.0 && w[1].bid > w[0].bid {
                bid_ups += 1;
            }
            if w[0].ask > 0.0 && w[1].ask > 0.0 && w[1].ask < w[0].ask {
                ask_downs += 1;
            }
        }
        (bid_ups as f64 / span_h, ask_downs as f64 / span_h)
    }

    /// Hours of history held (from the oldest point still represented to `now`).
    pub fn coverage_hours(&self, now: i64) -> f64 {
        self.first_at.map(|f| (now - f).max(0) as f64 / HOUR_MS as f64).unwrap_or(0.0)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pt(at_s: i64, bid: f64, ask: f64) -> Point {
        Point { at: at_s * 1000, bid, ask, insta_sells_week: 0, insta_buys_week: 0 }
    }

    #[test]
    fn raw_window_keeps_one_hour_and_ignores_old_points() {
        let mut h = ProductHistory::default();
        for i in 0..400 {
            h.push(pt(i * 20, 100.0, 102.0));
        }
        h.push(pt(10, 1.0, 2.0));
        let now = 399 * 20 * 1000;
        assert_eq!(h.latest().unwrap().at, now);
        assert!(h.raw.len() <= 181);
        assert!((h.median_spread_24h(now).unwrap() - 0.02).abs() < 1e-12);
    }

    #[test]
    fn churn_counts_new_tops_per_hour() {
        let mut h = ProductHistory::default();
        // 30 minutes of snapshots; the bid is overbid every other snapshot, the ask never improves.
        for i in 0..90 {
            h.push(pt(i * 20, 100.0 + (i / 2) as f64 * 0.1, 105.0));
        }
        let (bid, ask) = h.churn_per_hour(89 * 20 * 1000);
        assert!((bid - 44.0 / (89.0 * 20.0 / 3600.0)).abs() < 1e-9);
        assert_eq!(ask, 0.0);
    }

    #[test]
    fn coverage_survives_a_bucket_close_overwriting_the_restored_point() {
        let mut h = ProductHistory::default();
        h.restore(pt(0, 100.0, 110.0));
        h.push(pt(150, 101.0, 111.0)); // same 5-minute bucket: replaces the restored close
        assert!((h.coverage_hours(150_000) - 150.0 / 3600.0).abs() < 1e-12);
    }

    #[test]
    fn medians_use_buckets_and_skip_one_sided_points() {
        let mut h = ProductHistory::default();
        h.push(pt(0, 100.0, 110.0));
        h.push(pt(300, 0.0, 110.0));
        h.push(pt(600, 120.0, 130.0));
        let now = 600_000;
        assert_eq!(h.median_mid(now, 24), Some((105.0 + 125.0) / 2.0));
        assert!(h.coverage_hours(now) > 0.16);
    }
}
