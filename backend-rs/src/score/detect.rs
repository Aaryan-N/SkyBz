//! Manipulation and trap detectors. Each looks at one product's book and its history and returns a flag with a risk
//! from 0 to 1 and a reason a person can read. Risks combine as independent chances: 1 − Π(1 − r).
//! Pure functions: no clock, no I/O.

use crate::market::model::Product;
use serde::{Deserialize, Serialize};

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct DetectConfig {
    /// A spread this many times its 24 h median (and above `spread_floor`) is a blow-up.
    pub spread_ratio: f64,
    /// Spreads below this never count as a blow-up, however wide relative to usual.
    pub spread_floor: f64,
    /// Mid price this far from its 24 h or 7 d median (fraction) starts to count as a spike.
    pub spike_from: f64,
    /// ... and counts fully at this deviation.
    pub spike_full: f64,
    /// One or two orders on a top-3 level holding this many hours of that side's flow is a wall.
    pub wall_hours: f64,
    /// Best buy order this far above the next level (fraction) is a gap (bait or flash order).
    pub gap: f64,
    /// Waiting volume on one side worth this many days of its flow is fake demand / an overhang.
    pub overhang_days: f64,
    /// One side's flow this many times the other's is a one-way market.
    pub imbalance: f64,
    /// A spread wider than this (fraction) is risky whatever its history: buyers and sellers are far apart, and
    /// the trades behind the volume probably did not happen at these prices.
    pub wide_spread_from: f64,
    /// ... and reaches its maximum risk at this width.
    pub wide_spread_full: f64,
}

impl Default for DetectConfig {
    fn default() -> Self {
        DetectConfig {
            spread_ratio: 2.5,
            spread_floor: 0.03,
            spike_from: 0.15,
            spike_full: 0.5,
            wall_hours: 24.0,
            gap: 0.2,
            overhang_days: 7.0,
            imbalance: 8.0,
            wide_spread_from: 0.3,
            wide_spread_full: 1.5,
        }
    }
}

/// What the detectors need from history (computed once per product per snapshot).
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct HistoryStats {
    pub median_spread_24h: Option<f64>,
    pub median_mid_24h: Option<f64>,
    pub median_mid_7d: Option<f64>,
    /// Best-bid increases per hour (others overbidding the top buy order).
    pub bid_churn_per_hour: f64,
    /// Best-ask decreases per hour (others undercutting the top sell offer).
    pub ask_churn_per_hour: f64,
    pub coverage_hours: f64,
}

#[derive(Clone, Debug, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Flag {
    pub kind: &'static str,
    pub risk: f64,
    pub reason: String,
}

fn pct(f: f64) -> String {
    format!("{:.1}%", f * 100.0)
}

fn signed_pct(f: f64) -> String {
    format!("{}{:.0}%", if f >= 0.0 { "+" } else { "" }, f * 100.0)
}

fn amount(n: i64) -> String {
    match n {
        n if n >= 1_000_000 => format!("{:.1}M", n as f64 / 1e6),
        n if n >= 1_000 => format!("{:.1}K", n as f64 / 1e3),
        n => n.to_string(),
    }
}

/// `traded_spread` is the spread between the prices we would actually use (after skipping bait levels), when known;
/// the wide-spread check takes the wider of it and the top-of-book spread.
pub fn detect(p: &Product, h: &HistoryStats, c: &DetectConfig, traded_spread: Option<f64>) -> Vec<Flag> {
    let mut out = Vec::new();
    let sells_h = p.insta_sells_per_hour();
    let buys_h = p.insta_buys_per_hour();

    // Spread blow-up: the spread is far wider than it usually is.
    if let (Some(now), Some(usual)) = (p.spread_pct(), h.median_spread_24h) {
        if now > c.spread_floor && usual > 0.0 && now / usual > c.spread_ratio {
            let ratio = now / usual;
            out.push(Flag {
                kind: "spreadBlowup",
                risk: ((ratio - c.spread_ratio) / (2.0 * c.spread_ratio)).clamp(0.2, 1.0),
                reason: format!("spread {} vs {} usual", pct(now), pct(usual)),
            });
        }
    }

    // Wide spread, history or not (on a fresh start there is no median to compare with).
    let widest = match (p.spread_pct(), traded_spread) {
        (Some(a), Some(b)) => Some(a.max(b)),
        (a, b) => a.or(b),
    };
    if let Some(now) = widest {
        if now > c.wide_spread_from {
            out.push(Flag {
                kind: "wideSpread",
                risk: ((now - c.wide_spread_from) / (c.wide_spread_full - c.wide_spread_from)).clamp(0.1, 0.8),
                reason: format!("spread {} is unusually wide: these prices may not hold", pct(now)),
            });
        }
    }

    // Price spike or crash against the 24 h and 7 d medians.
    if let Some(mid) = p.mid() {
        let devs = [(h.median_mid_24h, "24-hour"), (h.median_mid_7d, "7-day")];
        let worst = devs
            .iter()
            .filter_map(|(m, label)| m.filter(|m| *m > 0.0).map(|m| (mid / m - 1.0, *label)))
            .max_by(|a, b| a.0.abs().total_cmp(&b.0.abs()));
        if let Some((dev, label)) = worst {
            if dev.abs() > c.spike_from {
                out.push(Flag {
                    kind: if dev > 0.0 { "priceSpike" } else { "priceCrash" },
                    risk: ((dev.abs() - c.spike_from) / (c.spike_full - c.spike_from)).clamp(0.1, 1.0),
                    reason: format!("price {} vs {} median", signed_pct(dev), label),
                });
            }
        }
    }

    // Walls: one or two orders near the top holding days of the side's flow. Often pulled the moment you trade
    // against them.
    for (levels, flow, side) in [(&p.bids, sells_h, "buy"), (&p.asks, buys_h, "sell")] {
        if let Some(l) = levels.iter().take(3).find(|l| l.orders <= 2 && flow > 0.0 && l.amount as f64 > c.wall_hours * flow) {
            out.push(Flag {
                kind: "wall",
                risk: 0.35,
                reason: format!(
                    "{} {} order(s) of {} items near the top = {:.1} days of flow",
                    l.orders,
                    side,
                    amount(l.amount),
                    l.amount as f64 / flow / 24.0
                ),
            });
        }
    }

    // Gap under the best buy order: a bait or flash order sitting well above the real book.
    if let [first, second, ..] = p.bids.as_slice() {
        if second.price > 0.0 && first.price / second.price - 1.0 > c.gap {
            out.push(Flag {
                kind: "bookGap",
                risk: 0.3,
                reason: format!("best buy order is {} above the next one", pct(first.price / second.price - 1.0)),
            });
        }
    }

    // Overhang: far more waiting in orders than ever trades (fake demand on the buy side, a dump waiting on the sell side).
    if sells_h > 0.0 && p.bid_volume as f64 > c.overhang_days * 24.0 * sells_h {
        out.push(Flag {
            kind: "fakeDemand",
            risk: 0.2,
            reason: format!("buy orders hold {:.0} days of instant-sells", p.bid_volume as f64 / sells_h / 24.0),
        });
    }
    if buys_h > 0.0 && p.ask_volume as f64 > c.overhang_days * 24.0 * buys_h {
        out.push(Flag {
            kind: "supplyOverhang",
            risk: 0.2,
            reason: format!("sell offers hold {:.0} days of instant-buys", p.ask_volume as f64 / buys_h / 24.0),
        });
    }

    // One-way market: one side barely trades, so one leg of the flip will crawl (and someone may be cornering it).
    if sells_h > 0.0 && buys_h > 0.0 {
        let r = (sells_h / buys_h).max(buys_h / sells_h);
        if r > c.imbalance {
            let slow = if sells_h < buys_h { "instant-sells (fills buy orders)" } else { "instant-buys (fills sell offers)" };
            out.push(Flag { kind: "oneWay", risk: 0.2, reason: format!("{} are {:.0}× slower than the other side", slow, r) });
        }
    }
    out
}

/// 1 − Π(1 − risk).
pub fn combined_risk(flags: &[Flag]) -> f64 {
    1.0 - flags.iter().fold(1.0, |acc, f| acc * (1.0 - f.risk.clamp(0.0, 1.0)))
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::market::model::Level;

    fn lvl(price: f64, amount: i64, orders: i32) -> Level {
        Level { amount, price, orders }
    }

    /// A healthy book: bid 100, ask 102, deep on both sides, 1,680 items a week each way (10 an hour).
    fn healthy() -> Product {
        Product {
            id: "X".into(),
            bids: vec![lvl(100.0, 50, 5), lvl(99.9, 80, 6), lvl(99.8, 60, 4)],
            asks: vec![lvl(102.0, 50, 5), lvl(102.1, 70, 4), lvl(102.2, 90, 6)],
            bid_volume: 500,
            ask_volume: 500,
            bid_orders: 40,
            ask_orders: 40,
            insta_sells_week: 1680,
            insta_buys_week: 1680,
        }
    }

    fn stats() -> HistoryStats {
        HistoryStats { median_spread_24h: Some(0.02), median_mid_24h: Some(101.0), median_mid_7d: Some(101.0), ..Default::default() }
    }

    #[test]
    fn healthy_book_raises_nothing() {
        assert!(detect(&healthy(), &stats(), &DetectConfig::default(), None).is_empty());
    }

    #[test]
    fn spread_blowup_is_flagged_with_its_reason() {
        let mut p = healthy();
        p.asks[0].price = 112.0; // 12% vs 2% usual
        let f = detect(&p, &stats(), &DetectConfig::default(), None);
        let b = f.iter().find(|f| f.kind == "spreadBlowup").unwrap();
        assert_eq!(b.reason, "spread 12.0% vs 2.0% usual");
        assert!(b.risk >= 0.2);
    }

    #[test]
    fn price_spike_uses_the_worse_median() {
        let p = healthy(); // mid 101
        let s = HistoryStats { median_mid_7d: Some(60.0), ..stats() };
        let f = detect(&p, &s, &DetectConfig::default(), None);
        let spike = f.iter().find(|f| f.kind == "priceSpike").unwrap();
        assert_eq!(spike.reason, "price +68% vs 7-day median");
        assert_eq!(spike.risk, 1.0);
    }

    #[test]
    fn walls_gaps_and_overhangs() {
        let mut p = healthy();
        p.bids[1] = lvl(99.9, 10 * 24 * 2, 1); // two days of instant-sells in one order
        p.bids.insert(0, lvl(130.0, 1, 1)); // bait 30% above
        p.bid_volume = 10 * 24 * 10; // ten days of instant-sells waiting
        let kinds: Vec<&str> = detect(&p, &stats(), &DetectConfig::default(), None).iter().map(|f| f.kind).collect();
        assert!(kinds.contains(&"wall"), "{kinds:?}");
        assert!(kinds.contains(&"bookGap"), "{kinds:?}");
        assert!(kinds.contains(&"fakeDemand"), "{kinds:?}");
    }

    #[test]
    fn wide_spread_is_risky_without_history() {
        let mut p = healthy();
        p.asks[0].price = 250.0; // 150% spread
        let f = detect(&p, &HistoryStats::default(), &DetectConfig::default(), None);
        let w = f.iter().find(|f| f.kind == "wideSpread").unwrap();
        assert_eq!(w.risk, 0.8);
        assert_eq!(w.reason, "spread 150.0% is unusually wide: these prices may not hold");
        // A narrow top of book over a wide real spread (bait at the top) still counts.
        let f = detect(&healthy(), &stats(), &DetectConfig::default(), Some(1.2));
        assert!(f.iter().any(|f| f.kind == "wideSpread"));
    }

    #[test]
    fn one_way_market() {
        let mut p = healthy();
        p.insta_sells_week = 100;
        let f = detect(&p, &stats(), &DetectConfig::default(), None);
        assert!(f.iter().any(|f| f.kind == "oneWay" && f.reason.starts_with("instant-sells")));
    }

    #[test]
    fn risks_combine_as_independent_chances() {
        let f = |r| Flag { kind: "x", risk: r, reason: String::new() };
        assert!((combined_risk(&[f(0.5), f(0.5)]) - 0.75).abs() < 1e-12);
        assert_eq!(combined_risk(&[]), 0.0);
    }
}
