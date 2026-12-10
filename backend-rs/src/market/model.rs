//! One Bazaar snapshot, parsed from `GET /v2/skyblock/bazaar`.
//!
//! The API's names are inverted relative to what a flipper thinks about: `sell_summary` is the list of **buy orders**
//! (sorted by price, highest first: what an instant-sell fills against) and `buy_summary` is the list of **sell
//! offers** (lowest first: what an instant-buy fills against). Here they are called `bids` and `asks`. The
//! `quick_status` prices are averages near the top of each side, not the best price, so SkyBz prices from the order
//! book and uses `quick_status` only for totals and the 7-day moving volumes.

use serde::Deserialize;
use std::collections::HashMap;
use std::sync::Arc;

/// One price level of the order book: every order at exactly this price.
#[derive(Clone, Copy, Debug, PartialEq, Deserialize)]
pub struct Level {
    pub amount: i64,
    #[serde(rename = "pricePerUnit")]
    pub price: f64,
    pub orders: i32,
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Product {
    pub id: String,
    /// Buy orders, best (highest) first. Up to 30 levels.
    pub bids: Vec<Level>,
    /// Sell offers, best (lowest) first. Up to 30 levels.
    pub asks: Vec<Level>,
    /// Items waiting in all buy orders.
    pub bid_volume: i64,
    /// Items waiting in all sell offers.
    pub ask_volume: i64,
    pub bid_orders: i32,
    pub ask_orders: i32,
    /// Items instant-sold in the last 7 days: fills of buy orders, the flow that fills *our buy order*.
    pub insta_sells_week: i64,
    /// Items instant-bought in the last 7 days: fills of sell offers, the flow that fills *our sell offer*.
    pub insta_buys_week: i64,
}

impl Product {
    pub fn best_bid(&self) -> Option<f64> {
        self.bids.first().map(|l| l.price)
    }

    pub fn best_ask(&self) -> Option<f64> {
        self.asks.first().map(|l| l.price)
    }

    /// Mid price, or the one side that exists.
    pub fn mid(&self) -> Option<f64> {
        match (self.best_bid(), self.best_ask()) {
            (Some(b), Some(a)) => Some((a + b) / 2.0),
            (b, a) => b.or(a),
        }
    }

    /// (ask − bid) / bid, before tax. None unless both sides exist.
    pub fn spread_pct(&self) -> Option<f64> {
        match (self.best_bid(), self.best_ask()) {
            (Some(b), Some(a)) if b > 0.0 => Some((a - b) / b),
            _ => None,
        }
    }

    /// Items per hour that fill buy orders (7-day average).
    pub fn insta_sells_per_hour(&self) -> f64 {
        self.insta_sells_week.max(0) as f64 / 168.0
    }

    /// Items per hour that fill sell offers (7-day average).
    pub fn insta_buys_per_hour(&self) -> f64 {
        self.insta_buys_week.max(0) as f64 / 168.0
    }
}

/// Every product at one moment. Shared read-only (`Arc`) once built.
#[derive(Clone, Debug, Default)]
pub struct Snapshot {
    /// Hypixel's `lastUpdated` (ms).
    pub last_updated: i64,
    /// When SkyBz received it (ms).
    pub fetched_at: i64,
    pub products: HashMap<String, Arc<Product>>,
}

#[derive(Deserialize)]
struct RawResponse {
    success: bool,
    #[serde(rename = "lastUpdated")]
    last_updated: i64,
    #[serde(default)]
    products: HashMap<String, RawProduct>,
}

#[derive(Deserialize)]
struct RawProduct {
    #[serde(default)]
    sell_summary: Vec<Level>,
    #[serde(default)]
    buy_summary: Vec<Level>,
    quick_status: RawQuick,
}

#[derive(Deserialize, Default)]
#[serde(rename_all = "camelCase", default)]
struct RawQuick {
    sell_volume: i64,
    sell_moving_week: i64,
    sell_orders: i32,
    buy_volume: i64,
    buy_moving_week: i64,
    buy_orders: i32,
}

/// Parses the API body. Levels with a non-finite or non-positive price or amount are dropped; books are re-sorted
/// defensively (bids high→low, asks low→high) so later code can trust the order.
pub fn parse(body: &[u8], fetched_at: i64) -> Result<Snapshot, String> {
    let raw: RawResponse = serde_json::from_slice(body).map_err(|e| format!("bazaar JSON: {e}"))?;
    if !raw.success {
        return Err("bazaar response has success=false".into());
    }
    let mut products = HashMap::with_capacity(raw.products.len());
    for (id, p) in raw.products {
        let clean = |v: Vec<Level>| -> Vec<Level> {
            v.into_iter().filter(|l| l.price.is_finite() && l.price > 0.0 && l.amount > 0 && l.orders > 0).collect()
        };
        let mut bids = clean(p.sell_summary);
        let mut asks = clean(p.buy_summary);
        bids.sort_by(|a, b| b.price.total_cmp(&a.price));
        asks.sort_by(|a, b| a.price.total_cmp(&b.price));
        let q = p.quick_status;
        products.insert(
            id.clone(),
            Arc::new(Product {
                id,
                bids,
                asks,
                bid_volume: q.sell_volume,
                ask_volume: q.buy_volume,
                bid_orders: q.sell_orders,
                ask_orders: q.buy_orders,
                insta_sells_week: q.sell_moving_week,
                insta_buys_week: q.buy_moving_week,
            }),
        );
    }
    Ok(Snapshot { last_updated: raw.last_updated, fetched_at, products })
}

#[cfg(test)]
mod tests {
    use super::*;

    const SAMPLE: &[u8] = include_bytes!("../../tests/fixtures/bazaar_sample.json");

    #[test]
    fn parses_real_response_with_sides_named_for_flippers() {
        let s = parse(SAMPLE, 1).unwrap();
        assert_eq!(s.products.len(), 4);
        let d = &s.products["ENCHANTED_DIAMOND"];
        // Buy orders (API sell_summary) are highest first, sell offers (API buy_summary) lowest first.
        assert!(d.bids.windows(2).all(|w| w[0].price >= w[1].price));
        assert!(d.asks.windows(2).all(|w| w[0].price <= w[1].price));
        assert!(d.best_bid().unwrap() < d.best_ask().unwrap());
        assert!(d.insta_sells_week > 0 && d.insta_buys_week > 0);
    }

    #[test]
    fn a_missing_side_is_empty_not_an_error() {
        let s = parse(SAMPLE, 1).unwrap();
        let p = &s.products["ENCHANTMENT_TURBO_ROSE_3"];
        assert!(p.bids.is_empty() || p.asks.is_empty());
        assert!(p.spread_pct().is_none());
    }

    #[test]
    fn rejects_unsuccessful_and_garbage() {
        assert!(parse(br#"{"success":false,"lastUpdated":1}"#, 1).is_err());
        assert!(parse(b"not json", 1).is_err());
    }

    #[test]
    fn drops_bad_levels_and_sorts() {
        let body = br#"{"success":true,"lastUpdated":5,"products":{"X":{"product_id":"X",
            "sell_summary":[{"amount":1,"pricePerUnit":9.0,"orders":1},{"amount":0,"pricePerUnit":10.0,"orders":1},{"amount":2,"pricePerUnit":9.5,"orders":1}],
            "buy_summary":[{"amount":3,"pricePerUnit":12.0,"orders":1},{"amount":1,"pricePerUnit":-1.0,"orders":1}],
            "quick_status":{"sellMovingWeek":168,"buyMovingWeek":336}}}}"#;
        let s = parse(body, 7).unwrap();
        let x = &s.products["X"];
        assert_eq!(x.bids.iter().map(|l| l.price).collect::<Vec<_>>(), vec![9.5, 9.0]);
        assert_eq!(x.asks.len(), 1);
        assert_eq!(x.insta_sells_per_hour(), 1.0);
        assert_eq!(x.insta_buys_per_hour(), 2.0);
        assert_eq!(s.fetched_at, 7);
    }
}
