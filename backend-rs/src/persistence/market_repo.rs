//! Bazaar history in Postgres: a write-behind writer (one minute row and an hourly upsert per product, batched with
//! UNNEST), retention, and the startup restore that refills in-memory history. If the database is down, points are
//! dropped and counted; the market engine carries on.

use super::db::Database;
use crate::market::history::Point;
use crate::market::state::MarketState;
use crate::util::now_ms;
use std::collections::HashMap;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use tokio::sync::mpsc;

pub const MINUTE_MS: i64 = 60_000;
pub const HOUR_MS: i64 = 3_600_000;

#[derive(Default)]
pub struct WriterStats {
    pub rows_written: AtomicU64,
    pub rows_dropped: AtomicU64,
}

/// Keeps only the first point of each minute per product (the API refreshes every 20 s; a minute is plenty for history).
#[derive(Default)]
pub struct MinuteSampler {
    last_minute: HashMap<String, i64>,
}

impl MinuteSampler {
    pub fn sample(&mut self, points: Vec<(String, Point)>) -> Vec<(String, Point)> {
        points
            .into_iter()
            .filter(|(id, p)| {
                let m = p.at / MINUTE_MS;
                let last = self.last_minute.get(id).copied();
                if last.is_some_and(|l| l >= m) {
                    return false;
                }
                self.last_minute.insert(id.clone(), m);
                true
            })
            .collect()
    }
}

pub async fn write_batch(db: &Database, rows: &[(String, Point)]) -> Result<(), String> {
    let c = db.client().await?;
    let ids: Vec<&str> = rows.iter().map(|(id, _)| id.as_str()).collect();
    let at: Vec<i64> = rows.iter().map(|(_, p)| p.at).collect();
    let hour: Vec<i64> = rows.iter().map(|(_, p)| p.at / HOUR_MS * HOUR_MS).collect();
    let bid: Vec<f64> = rows.iter().map(|(_, p)| p.bid).collect();
    let ask: Vec<f64> = rows.iter().map(|(_, p)| p.ask).collect();
    let sells: Vec<i64> = rows.iter().map(|(_, p)| p.insta_sells_week).collect();
    let buys: Vec<i64> = rows.iter().map(|(_, p)| p.insta_buys_week).collect();
    c.execute(
        "INSERT INTO bazaar_minute (product_id, at, bid, ask, insta_sells_week, insta_buys_week)
         SELECT * FROM UNNEST($1::varchar[], $2::bigint[], $3::float8[], $4::float8[], $5::bigint[], $6::bigint[])
         ON CONFLICT (product_id, at) DO NOTHING",
        &[&ids, &at, &bid, &ask, &sells, &buys],
    )
    .await
    .map_err(|e| e.to_string())?;
    // Low/high ignore 0 (no orders on that side at that moment).
    c.execute(
        "INSERT INTO bazaar_hour AS h (product_id, hour, bid_open, bid_close, bid_low, bid_high, ask_open, ask_close, ask_low,
                                       ask_high, insta_sells_week, insta_buys_week, closed_at)
         SELECT id, hr, b, b, b, b, a, a, a, a, s, y, t
           FROM UNNEST($1::varchar[], $2::bigint[], $3::float8[], $4::float8[], $5::bigint[], $6::bigint[], $7::bigint[])
                AS u(id, hr, b, a, s, y, t)
         ON CONFLICT (product_id, hour) DO UPDATE SET
           bid_close = EXCLUDED.bid_close,
           bid_low = CASE WHEN EXCLUDED.bid_low > 0 AND (h.bid_low = 0 OR EXCLUDED.bid_low < h.bid_low) THEN EXCLUDED.bid_low ELSE h.bid_low END,
           bid_high = GREATEST(h.bid_high, EXCLUDED.bid_high),
           ask_close = EXCLUDED.ask_close,
           ask_low = CASE WHEN EXCLUDED.ask_low > 0 AND (h.ask_low = 0 OR EXCLUDED.ask_low < h.ask_low) THEN EXCLUDED.ask_low ELSE h.ask_low END,
           ask_high = GREATEST(h.ask_high, EXCLUDED.ask_high),
           insta_sells_week = EXCLUDED.insta_sells_week,
           insta_buys_week = EXCLUDED.insta_buys_week,
           closed_at = EXCLUDED.closed_at
         WHERE EXCLUDED.closed_at > h.closed_at",
        &[&ids, &hour, &bid, &ask, &sells, &buys, &at],
    )
    .await
    .map_err(|e| e.to_string())?;
    Ok(())
}

/// The writer task: samples each snapshot's points to one per minute and writes them.
pub async fn run_writer(db: Arc<Database>, mut rx: mpsc::Receiver<Vec<(String, Point)>>, stats: Arc<WriterStats>) {
    let mut sampler = MinuteSampler::default();
    while let Some(points) = rx.recv().await {
        let rows = sampler.sample(points);
        if rows.is_empty() {
            continue;
        }
        match write_batch(&db, &rows).await {
            Ok(()) => {
                db.mark_available(true);
                stats.rows_written.fetch_add(rows.len() as u64, Ordering::Relaxed);
            }
            Err(e) => {
                db.mark_available(false);
                stats.rows_dropped.fetch_add(rows.len() as u64, Ordering::Relaxed);
                tracing::warn!(target: "DATABASE", "Dropped {} history rows: {}", rows.len(), crate::log::sanitize(&e));
            }
        }
    }
}

/// Deletes minute rows older than `minute_days` and hourly rows older than `hour_days`, once an hour.
pub async fn run_retention(db: Arc<Database>, minute_days: i64, hour_days: i64) {
    loop {
        let now = now_ms();
        if let Ok(c) = db.client().await {
            let m = c.execute("DELETE FROM bazaar_minute WHERE at < $1", &[&(now - minute_days * 86_400_000)]).await;
            let h = c.execute("DELETE FROM bazaar_hour WHERE hour < $1", &[&(now - hour_days * 86_400_000)]).await;
            match (m, h) {
                (Ok(m), Ok(h)) if m + h > 0 => tracing::info!(target: "DATABASE", "Retention removed {} minute and {} hour rows", m, h),
                (Err(e), _) | (_, Err(e)) => tracing::warn!(target: "DATABASE", "Retention failed: {}", e),
                _ => {}
            }
        }
        tokio::time::sleep(std::time::Duration::from_secs(3600)).await;
    }
}

/// Refills in-memory history: hourly closes older than 24 h (up to 7 d), then minute rows for the last 24 h, in time
/// order. Returns how many points were restored.
pub async fn restore(db: &Database, market: &MarketState, now: i64) -> Result<usize, String> {
    let c = db.client().await?;
    let day_ago = now - 86_400_000;
    let hours = c
        .query(
            "SELECT product_id, closed_at, bid_close, ask_close, insta_sells_week, insta_buys_week FROM bazaar_hour
             WHERE hour >= $1 AND closed_at < $2 ORDER BY closed_at",
            &[&(now - 7 * 86_400_000), &day_ago],
        )
        .await
        .map_err(|e| e.to_string())?;
    let minutes = c
        .query("SELECT product_id, at, bid, ask, insta_sells_week, insta_buys_week FROM bazaar_minute WHERE at >= $1 ORDER BY at", &[&day_ago])
        .await
        .map_err(|e| e.to_string())?;
    let n = hours.len() + minutes.len();
    market.restore(hours.iter().chain(minutes.iter()).map(|r| {
        (r.get::<_, String>(0), Point { at: r.get(1), bid: r.get(2), ask: r.get(3), insta_sells_week: r.get(4), insta_buys_week: r.get(5) })
    }));
    Ok(n)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn p(at: i64) -> Point {
        Point { at, bid: 1.0, ask: 2.0, insta_sells_week: 0, insta_buys_week: 0 }
    }

    #[test]
    fn sampler_keeps_the_first_point_of_each_minute() {
        let mut s = MinuteSampler::default();
        assert_eq!(s.sample(vec![("A".into(), p(0)), ("B".into(), p(0))]).len(), 2);
        assert_eq!(s.sample(vec![("A".into(), p(20_000))]).len(), 0);
        assert_eq!(s.sample(vec![("A".into(), p(60_000)), ("B".into(), p(40_000))]).len(), 1);
    }
}
