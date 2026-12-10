//! Flip scoring: what one product is worth to flip right now, per hour of one order slot. Pure functions (no clock,
//! no I/O), so the backtester can run the same code over history. The full model, with its assumptions, is in
//! docs/SCORING.md.
//!
//! In short, for a spread flip (buy order, then sell offer):
//! - prices: one tick above the best *real* buy order and one tick below the best *real* sell offer, where "real"
//!   skips thin bait levels at the top of the book;
//! - profit per item after tax, at the tax rate of your Bazaar Flipper level;
//! - each leg fills from the other side's flow (instant-sells fill our buy order, instant-buys fill our sell offer),
//!   after the queue ahead of us, at the share of the flow we can expect against the competition near the top;
//! - quantity limited by the per-item budget and by how much both legs can fill within the target cycle time;
//! - score = profit per hour × confidence × (1 − manipulation risk), behind hard gates.

pub mod detect;

use crate::market::model::{Level, Product};
use crate::market::tax::{to_tick, BazaarFlipper, TICK};
use detect::{combined_risk, detect, DetectConfig, Flag, HistoryStats};
use serde::{Deserialize, Serialize};

/// Largest buy order Hypixel accepts for stackable items.
pub const MAX_ORDER_ITEMS: f64 = 71_680.0;

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct ScoreConfig {
    pub flipper: BazaarFlipper,
    /// Most coins to put into one product at a time.
    pub per_item_budget: f64,
    /// Size orders so that buying and selling both fill within this many hours.
    pub target_cycle_hours: f64,
    /// A level only anchors our price once the book down to it holds this many hours of that side's flow; thinner
    /// levels above it are treated as bait (we let them fill first rather than overpay to beat them).
    pub anchor_depth_hours: f64,
    /// Orders within this fraction of the best price count as competition.
    pub near_top_pct: f64,
    /// How strongly each competing order near the top cuts our share of the flow (0 = ignore competition).
    pub competition_weight: f64,
    /// Seconds between being outbid and our order being repriced (snapshot delay + game action).
    pub reprice_lag_seconds: f64,
    // --- gates ---
    /// Minimum profit after tax as a fraction of the buy price.
    pub min_margin: f64,
    /// Minimum items per hour on *each* side.
    pub min_items_per_hour: f64,
    /// Minimum coins per hour traded on the slower side.
    pub min_coin_flow_per_hour: f64,
    /// Products riskier than this are not eligible.
    pub max_risk: f64,
    pub detect: DetectConfig,
}

impl Default for ScoreConfig {
    fn default() -> Self {
        ScoreConfig {
            flipper: BazaarFlipper::None,
            per_item_budget: 10_000_000.0,
            target_cycle_hours: 2.0,
            anchor_depth_hours: 0.05,
            near_top_pct: 0.005,
            competition_weight: 0.5,
            reprice_lag_seconds: 45.0,
            min_margin: 0.01,
            min_items_per_hour: 20.0,
            min_coin_flow_per_hour: 500_000.0,
            max_risk: 0.6,
            detect: DetectConfig::default(),
        }
    }
}

#[derive(Clone, Debug, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Opportunity {
    pub product_id: String,
    pub best_bid: f64,
    pub best_ask: f64,
    /// Our buy order price.
    pub buy_at: f64,
    /// Our sell offer price.
    pub sell_at: f64,
    pub net_per_item: f64,
    /// net_per_item / buy_at.
    pub margin: f64,
    pub insta_sells_per_hour: f64,
    pub insta_buys_per_hour: f64,
    /// Competing orders near the top of the buy side / sell side.
    pub bid_competitors: i32,
    pub ask_competitors: i32,
    pub bid_churn_per_hour: f64,
    pub ask_churn_per_hour: f64,
    /// Share of each side's flow we expect to get.
    pub bid_share: f64,
    pub ask_share: f64,
    /// Items in better-priced orders that fill before ours.
    pub bid_queue_ahead: i64,
    pub ask_queue_ahead: i64,
    pub quantity: i64,
    pub capital: f64,
    pub buy_hours: f64,
    pub sell_hours: f64,
    pub cycle_hours: f64,
    pub profit_per_cycle: f64,
    pub profit_per_hour: f64,
    /// Profit per hour per coin locked up (e.g. 0.004 = 0.4% an hour).
    pub profit_per_coin_hour: f64,
    pub confidence: f64,
    pub risk: f64,
    pub score: f64,
    pub eligible: bool,
    /// Why it is not eligible (empty when eligible).
    pub rejected: Vec<String>,
    pub flags: Vec<Flag>,
}

/// The price of the first level at which the book, counted from the top, holds at least `min_amount` items.
pub fn anchor(levels: &[Level], min_amount: f64) -> Option<f64> {
    let mut cum = 0i64;
    for l in levels {
        cum += l.amount;
        if cum as f64 >= min_amount {
            return Some(l.price);
        }
    }
    levels.last().map(|l| l.price)
}

/// Our share of one side's flow: 1 / (1 + weight × competitors), and a further cut for how often the top changes hands
/// (each overbid leaves us behind for `lag` hours until we reprice).
pub fn flow_share(competitors: i32, churn_per_hour: f64, weight: f64, lag_hours: f64) -> f64 {
    let competition = 1.0 / (1.0 + weight * competitors.max(0) as f64);
    let churn = 1.0 / (1.0 + churn_per_hour.max(0.0) * lag_hours);
    competition * churn
}

fn competitors_near(levels: &[Level], best: f64, near: f64, bids: bool) -> i32 {
    levels.iter().take_while(|l| if bids { l.price >= best * (1.0 - near) } else { l.price <= best * (1.0 + near) }).map(|l| l.orders).sum()
}

/// Scores one product. Returns None when there is nothing to score (a side of the book is empty, or the spread leaves
/// no room for two ticks).
pub fn score(p: &Product, h: &HistoryStats, c: &ScoreConfig) -> Option<Opportunity> {
    let (best_bid, best_ask) = (p.best_bid()?, p.best_ask()?);
    let sells_h = p.insta_sells_per_hour();
    let buys_h = p.insta_buys_per_hour();

    let buy_at = to_tick(anchor(&p.bids, (c.anchor_depth_hours * sells_h).max(1.0))? + TICK);
    let sell_at = to_tick(anchor(&p.asks, (c.anchor_depth_hours * buys_h).max(1.0))? - TICK);
    if sell_at <= buy_at {
        return None;
    }
    let net = c.flipper.net_per_item(buy_at, sell_at);
    let margin = net / buy_at;

    let bid_competitors = competitors_near(&p.bids, best_bid, c.near_top_pct, true);
    let ask_competitors = competitors_near(&p.asks, best_ask, c.near_top_pct, false);
    let lag_h = c.reprice_lag_seconds / 3600.0;
    let bid_share = flow_share(bid_competitors, h.bid_churn_per_hour, c.competition_weight, lag_h);
    let ask_share = flow_share(ask_competitors, h.ask_churn_per_hour, c.competition_weight, lag_h);
    let bid_queue_ahead: i64 = p.bids.iter().filter(|l| l.price >= buy_at).map(|l| l.amount).sum();
    let ask_queue_ahead: i64 = p.asks.iter().filter(|l| l.price <= sell_at).map(|l| l.amount).sum();

    let buy_rate = sells_h * bid_share;
    let sell_rate = buys_h * ask_share;
    let by_budget = (c.per_item_budget / buy_at).floor();
    let (quantity, buy_hours, sell_hours) = if buy_rate > 0.0 && sell_rate > 0.0 {
        let queue_hours = bid_queue_ahead as f64 / buy_rate + ask_queue_ahead as f64 / sell_rate;
        let by_time = ((c.target_cycle_hours - queue_hours) / (1.0 / buy_rate + 1.0 / sell_rate)).floor();
        let q = by_budget.min(by_time).min(MAX_ORDER_ITEMS).max(1.0);
        (q, (bid_queue_ahead as f64 + q) / buy_rate, (ask_queue_ahead as f64 + q) / sell_rate)
    } else {
        (1.0, f64::INFINITY, f64::INFINITY)
    };
    let cycle_hours = buy_hours + sell_hours;
    let capital = buy_at * quantity;
    let profit_per_cycle = net * quantity;
    let profit_per_hour = if cycle_hours.is_finite() && cycle_hours > 0.0 { profit_per_cycle / cycle_hours } else { 0.0 };
    let profit_per_coin_hour = if capital > 0.0 { profit_per_hour / capital } else { 0.0 };

    let flags = detect(p, h, &c.detect, Some((sell_at - buy_at) / buy_at));
    let risk = combined_risk(&flags);
    let history = 0.3 + 0.7 * (h.coverage_hours / 24.0).clamp(0.0, 1.0);
    let depth = if p.bids.len() >= 3 && p.asks.len() >= 3 { 1.0 } else { 0.7 };
    let confidence = history * depth;
    let score = profit_per_hour.max(0.0) * confidence * (1.0 - risk);

    let mut rejected = Vec::new();
    if net <= 0.0 || margin < c.min_margin {
        rejected.push(format!("margin {:.2}% after tax is below {:.2}%", margin * 100.0, c.min_margin * 100.0));
    }
    if sells_h.min(buys_h) < c.min_items_per_hour {
        rejected.push(format!("only {:.0} items/h on the slower side (min {:.0})", sells_h.min(buys_h), c.min_items_per_hour));
    }
    let coin_flow = (sells_h * best_bid).min(buys_h * best_ask);
    if coin_flow < c.min_coin_flow_per_hour {
        rejected.push(format!("only {:.0} coins/h traded on the slower side", coin_flow));
    }
    if by_budget < 1.0 {
        rejected.push(format!("one item costs {:.0}, above the per-item budget of {:.0}", buy_at, c.per_item_budget));
    }
    if risk > c.max_risk {
        rejected.push(format!("manipulation risk {:.0}% is above {:.0}%", risk * 100.0, c.max_risk * 100.0));
    }

    Some(Opportunity {
        product_id: p.id.clone(),
        best_bid,
        best_ask,
        buy_at,
        sell_at,
        net_per_item: net,
        margin,
        insta_sells_per_hour: sells_h,
        insta_buys_per_hour: buys_h,
        bid_competitors,
        ask_competitors,
        bid_churn_per_hour: h.bid_churn_per_hour,
        ask_churn_per_hour: h.ask_churn_per_hour,
        bid_share,
        ask_share,
        bid_queue_ahead,
        ask_queue_ahead,
        quantity: quantity as i64,
        capital,
        buy_hours,
        sell_hours,
        cycle_hours,
        profit_per_cycle,
        profit_per_hour,
        profit_per_coin_hour,
        confidence,
        risk,
        score,
        eligible: rejected.is_empty(),
        rejected,
        flags,
    })
}

/// Best first: eligible before not, then by score.
pub fn rank(mut v: Vec<Opportunity>) -> Vec<Opportunity> {
    v.sort_by(|a, b| b.eligible.cmp(&a.eligible).then(b.score.total_cmp(&a.score)));
    v
}

#[cfg(test)]
mod tests {
    use super::*;

    fn lvl(price: f64, amount: i64, orders: i32) -> Level {
        Level { amount, price, orders }
    }

    /// Bid 100 / ask 110, 168,000 items a week each way (1,000 an hour), one order at each top.
    fn product() -> Product {
        Product {
            id: "X".into(),
            bids: vec![lvl(100.0, 100, 1), lvl(99.0, 500, 3), lvl(98.0, 500, 3)],
            asks: vec![lvl(110.0, 100, 1), lvl(111.0, 500, 3), lvl(112.0, 500, 3)],
            bid_volume: 5_000,
            ask_volume: 5_000,
            bid_orders: 20,
            ask_orders: 20,
            insta_sells_week: 168_000,
            insta_buys_week: 168_000,
        }
    }

    fn quiet_history() -> HistoryStats {
        HistoryStats {
            median_spread_24h: Some(0.1),
            median_mid_24h: Some(105.0),
            median_mid_7d: Some(105.0),
            bid_churn_per_hour: 0.0,
            ask_churn_per_hour: 0.0,
            coverage_hours: 24.0,
        }
    }

    fn cfg() -> ScoreConfig {
        ScoreConfig { competition_weight: 0.0, min_coin_flow_per_hour: 50_000.0, ..ScoreConfig::default() }
    }

    #[test]
    fn prices_one_tick_inside_the_real_book() {
        let o = score(&product(), &quiet_history(), &cfg()).unwrap();
        // Anchor depth = 0.05 h × 1000/h = 50 items: the top levels (100 items) are real.
        assert_eq!(o.buy_at, 100.1);
        assert_eq!(o.sell_at, 109.9);
        assert!((o.net_per_item - (109.9 * 0.9875 - 100.1)).abs() < 1e-9);
    }

    #[test]
    fn thin_bait_levels_are_skipped() {
        let mut p = product();
        p.bids.insert(0, lvl(104.0, 2, 1)); // 2 items, far above the real book
        let o = score(&p, &quiet_history(), &cfg()).unwrap();
        assert_eq!(o.buy_at, 100.1);
        assert_eq!(o.bid_queue_ahead, 2); // the bait fills before us
    }

    #[test]
    fn fill_times_profit_per_hour_and_per_coin() {
        let o = score(&product(), &quiet_history(), &cfg()).unwrap();
        // No competition: we get the whole 1,000/h on both sides. Budget 10M / 100.1 = 99,900 items; the 2 h cycle
        // allows (2 - 0) / (1/1000 + 1/1000) = 1,000. Order cap 71,680 does not bind.
        assert_eq!(o.quantity, 1_000);
        assert!((o.buy_hours - 1.0).abs() < 1e-9 && (o.sell_hours - 1.0).abs() < 1e-9);
        assert!((o.profit_per_hour - o.net_per_item * 1000.0 / 2.0).abs() < 1e-6);
        assert!((o.profit_per_coin_hour - o.profit_per_hour / (100.1 * 1000.0)).abs() < 1e-12);
        assert!(o.eligible, "{:?}", o.rejected);
    }

    #[test]
    fn budget_limits_quantity() {
        let c = ScoreConfig { per_item_budget: 10_011.0, ..cfg() };
        assert_eq!(score(&product(), &quiet_history(), &c).unwrap().quantity, 100);
    }

    #[test]
    fn items_above_the_budget_are_rejected() {
        let c = ScoreConfig { per_item_budget: 50.0, ..cfg() };
        let o = score(&product(), &quiet_history(), &c).unwrap();
        assert!(!o.eligible);
        assert!(o.rejected.iter().any(|r| r.contains("per-item budget")), "{:?}", o.rejected);
    }

    #[test]
    fn competition_and_churn_cut_the_share() {
        assert_eq!(flow_share(0, 0.0, 0.5, 0.0125), 1.0);
        assert!((flow_share(2, 0.0, 0.5, 0.0125) - 0.5).abs() < 1e-12);
        assert!((flow_share(0, 80.0, 0.5, 0.0125) - 0.5).abs() < 1e-12);
        let busy = HistoryStats { bid_churn_per_hour: 80.0, ..quiet_history() };
        let calm = score(&product(), &quiet_history(), &ScoreConfig::default()).unwrap();
        let hot = score(&product(), &busy, &ScoreConfig::default()).unwrap();
        assert!(hot.profit_per_hour < calm.profit_per_hour);
        assert!(hot.buy_hours > calm.buy_hours);
    }

    #[test]
    fn slower_side_bounds_the_flip() {
        let mut p = product();
        p.insta_buys_week = 16_800; // 100/h instant-buys: our sell offer is the bottleneck
        let o = score(&p, &quiet_history(), &cfg()).unwrap();
        assert!(o.sell_hours > o.buy_hours * 5.0);
        assert!(o.cycle_hours <= 2.0 + 1e-9);
    }

    #[test]
    fn gates_reject_with_reasons() {
        let mut p = product();
        p.asks[0].price = 101.0; // 101 * 0.9875 - 100.1 < 0
        p.asks[1].price = 101.5;
        p.asks[2].price = 102.0;
        let o = score(&p, &quiet_history(), &cfg()).unwrap();
        assert!(!o.eligible);
        assert!(o.rejected[0].starts_with("margin"), "{:?}", o.rejected);

        let mut thin = product();
        thin.insta_sells_week = 1_680; // 10/h
        let o = score(&thin, &quiet_history(), &cfg()).unwrap();
        assert!(o.rejected.iter().any(|r| r.contains("items/h")));
    }

    #[test]
    fn risk_and_young_history_lower_the_score() {
        let base = score(&product(), &quiet_history(), &cfg()).unwrap();
        let young = score(&product(), &HistoryStats { coverage_hours: 0.0, ..quiet_history() }, &cfg()).unwrap();
        assert!((young.score - base.score * 0.3).abs() < 1e-6);
        let spiked = score(&product(), &HistoryStats { median_mid_7d: Some(50.0), ..quiet_history() }, &cfg()).unwrap();
        assert!(spiked.risk > 0.9 && !spiked.eligible);
    }

    #[test]
    fn nothing_to_score_without_both_sides_or_room() {
        let mut p = product();
        p.asks.clear();
        assert!(score(&p, &quiet_history(), &cfg()).is_none());
        let mut tight = product();
        tight.asks = vec![lvl(100.2, 100, 1)];
        assert!(score(&tight, &quiet_history(), &cfg()).is_none());
    }

    #[test]
    fn ranking_puts_eligible_first() {
        let good = score(&product(), &quiet_history(), &cfg()).unwrap();
        let mut bad = good.clone();
        bad.eligible = false;
        bad.score = good.score * 10.0;
        let r = rank(vec![bad, good.clone()]);
        assert!(r[0].eligible);
    }
}
