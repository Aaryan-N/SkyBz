//! The paper exchange: answers the manager's actions like the Bazaar would, with a purse of play coins, and fills
//! orders from the real market's flow.
//!
//! Fill model, per market update (about 20 s): a buy order is filled by instant-sells (`sellMovingWeek / 168` per
//! hour, times `fill_factor` to stay pessimistic), but only after every item in real buy orders priced at or above
//! ours (they were there first). Sell offers likewise from instant-buys behind sell offers at or below ours. Fractions
//! carry over between updates. Updates more than a minute apart count as one minute, so a restart never fills hours
//! of flow at once. Coins leave the purse when a buy order is placed (as in the game) and come back on cancel; sales
//! pay out, after tax, when claimed.

use super::model::{Action, Event, Side};
use crate::market::model::Snapshot;
use crate::market::tax::BazaarFlipper;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

const MAX_STEP_MS: i64 = 60_000;

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct PaperOrder {
    pub flip_id: String,
    pub product_id: String,
    pub side: Side,
    pub price: f64,
    pub remaining: i64,
    pub unclaimed: i64,
    pub live: bool,
    /// Fractional items filled, carried to the next update.
    pub credit: f64,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct PaperExchange {
    pub purse: f64,
    pub started_with: f64,
    pub orders: BTreeMap<String, PaperOrder>,
    pub last_at: i64,
    pub fill_factor: f64,
}

impl PaperExchange {
    pub fn new(purse: f64, fill_factor: f64) -> PaperExchange {
        PaperExchange { purse, started_with: purse, orders: BTreeMap::new(), last_at: 0, fill_factor }
    }

    /// Coins in live buy orders.
    pub fn locked(&self) -> f64 {
        self.orders.values().filter(|o| o.live && o.side == Side::Buy).map(|o| o.remaining as f64 * o.price).sum()
    }

    fn tidy(&mut self, id: &str) {
        if self.orders.get(id).is_some_and(|o| !o.live && o.unclaimed == 0) {
            self.orders.remove(id);
        }
    }

    pub fn submit(&mut self, a: &Action, snap: &Snapshot, tax: BazaarFlipper) -> Vec<Event> {
        match a.clone() {
            Action::Place { flip_id, order_id, product_id, side, price, amount } => {
                if amount < 1 || !(price > 0.0) {
                    return vec![Event::Rejected { flip_id, order_id, reason: "bad order".into() }];
                }
                if side == Side::Buy {
                    let cost = price * amount as f64;
                    if cost > self.purse + 1e-6 {
                        return vec![Event::Rejected { flip_id, order_id, reason: "not enough coins".into() }];
                    }
                    self.purse -= cost;
                }
                self.orders.insert(
                    order_id.clone(),
                    PaperOrder { flip_id: flip_id.clone(), product_id, side, price, remaining: amount, unclaimed: 0, live: true, credit: 0.0 },
                );
                vec![Event::Placed { flip_id, order_id }]
            }
            Action::Reprice { flip_id, order_id, price, .. } => {
                let Some(o) = self.orders.get_mut(&order_id).filter(|o| o.live) else {
                    return vec![Event::Rejected { flip_id, order_id, reason: "order is not open".into() }];
                };
                if o.side == Side::Buy {
                    let extra = (price - o.price) * o.remaining as f64;
                    if extra > self.purse + 1e-6 {
                        return vec![Event::Rejected { flip_id, order_id, reason: "not enough coins".into() }];
                    }
                    self.purse -= extra;
                }
                o.price = price;
                vec![Event::Repriced { flip_id, order_id, price }]
            }
            Action::Cancel { flip_id, order_id, .. } => {
                let Some(o) = self.orders.get_mut(&order_id).filter(|o| o.live) else {
                    // Already gone (filled): nothing to cancel, but the manager needs an answer.
                    return vec![Event::Cancelled { flip_id, order_id }];
                };
                o.live = false;
                if o.side == Side::Buy {
                    self.purse += o.remaining as f64 * o.price;
                }
                self.tidy(&order_id);
                vec![Event::Cancelled { flip_id, order_id }]
            }
            Action::Claim { flip_id, order_id, .. } => {
                let Some(o) = self.orders.get_mut(&order_id) else {
                    return vec![Event::Claimed { flip_id, order_id, amount: 0 }];
                };
                let n = o.unclaimed;
                o.unclaimed = 0;
                if o.side == Side::Sell {
                    self.purse += n as f64 * tax.proceeds(o.price);
                }
                self.tidy(&order_id);
                vec![Event::Claimed { flip_id, order_id, amount: n }]
            }
            Action::FlipOrder { flip_id, order_id, sell_order_id, product_id, price, amount } => {
                // Like the game: only a completely filled buy order with its items still unclaimed can be flipped.
                let Some(o) = self.orders.get_mut(&order_id).filter(|o| !o.live && o.side == Side::Buy && o.unclaimed >= amount && amount > 0) else {
                    return vec![Event::Rejected { flip_id, order_id, reason: "this order can't be flipped".into() }];
                };
                o.unclaimed -= amount;
                self.tidy(&order_id);
                self.orders.insert(
                    sell_order_id.clone(),
                    PaperOrder {
                        flip_id: flip_id.clone(),
                        product_id,
                        side: Side::Sell,
                        price,
                        remaining: amount,
                        unclaimed: 0,
                        live: true,
                        credit: 0.0,
                    },
                );
                vec![Event::Flipped { flip_id, order_id, sell_order_id, price }]
            }
            Action::InstaSell { flip_id, product_id, amount } => {
                let Some(p) = snap.products.get(&product_id) else {
                    return vec![Event::InstaSellFailed { flip_id, reason: "product not in the market".into() }];
                };
                let (mut left, mut gross) = (amount, 0.0);
                for l in &p.bids {
                    let n = left.min(l.amount);
                    gross += n as f64 * l.price;
                    left -= n;
                    if left == 0 {
                        break;
                    }
                }
                let sold = amount - left;
                if sold == 0 {
                    return vec![Event::InstaSellFailed { flip_id, reason: "no buy orders".into() }];
                }
                let coins = gross * (1.0 - tax.tax_rate());
                self.purse += coins;
                vec![Event::InstaSold { flip_id, amount: sold, coins }]
            }
        }
    }

    /// Fills live orders from the market flow since the last update.
    pub fn advance(&mut self, snap: &Snapshot) -> Vec<Event> {
        let at = snap.last_updated;
        if self.last_at == 0 || at <= self.last_at {
            self.last_at = self.last_at.max(at);
            return Vec::new();
        }
        let hours = (at - self.last_at).min(MAX_STEP_MS) as f64 / 3_600_000.0;
        self.last_at = at;
        let mut out = Vec::new();
        for (id, o) in self.orders.iter_mut().filter(|(_, o)| o.live) {
            let Some(p) = snap.products.get(&o.product_id) else { continue };
            let (rate, ahead): (f64, i64) = match o.side {
                Side::Buy => (p.insta_sells_per_hour(), p.bids.iter().take_while(|l| l.price >= o.price).map(|l| l.amount).sum()),
                Side::Sell => (p.insta_buys_per_hour(), p.asks.iter().take_while(|l| l.price <= o.price).map(|l| l.amount).sum()),
            };
            let flow = rate * hours * self.fill_factor;
            o.credit += (flow - ahead as f64).max(0.0);
            let n = (o.credit.floor() as i64).min(o.remaining);
            if n > 0 {
                o.credit -= n as f64;
                o.remaining -= n;
                o.unclaimed += n;
                if o.remaining == 0 {
                    o.live = false;
                }
                out.push(Event::Filled { flip_id: o.flip_id.clone(), order_id: id.clone(), amount: n });
            }
        }
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::market::model::{Level, Product};
    use std::collections::HashMap;
    use std::sync::Arc;

    fn snap(at: i64, bids: Vec<(f64, i64)>, asks: Vec<(f64, i64)>) -> Snapshot {
        let lv = |v: Vec<(f64, i64)>| v.into_iter().map(|(price, amount)| Level { price, amount, orders: 1 }).collect();
        let p = Product {
            id: "X".into(),
            bids: lv(bids),
            asks: lv(asks),
            // 3,600 an hour each way: 20 per 20 s.
            insta_sells_week: 3_600 * 168,
            insta_buys_week: 3_600 * 168,
            ..Default::default()
        };
        let mut products = HashMap::new();
        products.insert("X".to_string(), Arc::new(p));
        Snapshot { last_updated: at, fetched_at: at, products }
    }

    fn place(side: Side, price: f64, amount: i64) -> Action {
        Action::Place { flip_id: "F".into(), order_id: format!("{:?}", side), product_id: "X".into(), side, price, amount }
    }

    #[test]
    fn buy_orders_lock_coins_and_fill_behind_the_queue() {
        let tax = BazaarFlipper::None;
        let mut x = PaperExchange::new(10_000.0, 1.0);
        let s0 = snap(1_000, vec![(100.0, 50)], vec![(110.0, 50)]);
        x.advance(&s0);
        assert!(matches!(x.submit(&place(Side::Buy, 100.0, 60), &s0, tax)[0], Event::Placed { .. }));
        assert_eq!(x.purse, 4_000.0);
        assert_eq!(x.locked(), 6_000.0);
        // Too expensive now.
        assert!(matches!(
            x.submit(
                &Action::Place { flip_id: "F".into(), order_id: "B2".into(), product_id: "X".into(), side: Side::Buy, price: 100.0, amount: 41 },
                &s0,
                tax
            )[0],
            Event::Rejected { .. }
        ));
        // 20 s of flow (20 items) all go to the 50 items ahead at 100.0: nothing for us.
        assert!(x.advance(&snap(21_000, vec![(100.0, 50)], vec![])).is_empty());
        // The queue is gone: we get the 20.
        let ev = x.advance(&snap(41_000, vec![(99.0, 50)], vec![]));
        assert_eq!(ev, vec![Event::Filled { flip_id: "F".into(), order_id: "Buy".into(), amount: 20 }]);
        // Cancel refunds the unfilled 40; the 20 filled are still claimable.
        x.submit(&Action::Cancel { flip_id: "F".into(), order_id: "Buy".into(), product_id: "X".into(), side: Side::Buy }, &s0, tax);
        assert_eq!(x.purse, 8_000.0);
        let ev = x.submit(&Action::Claim { flip_id: "F".into(), order_id: "Buy".into(), product_id: "X".into(), side: Side::Buy }, &s0, tax);
        assert_eq!(ev, vec![Event::Claimed { flip_id: "F".into(), order_id: "Buy".into(), amount: 20 }]);
        assert!(x.orders.is_empty());
    }

    #[test]
    fn sells_pay_after_tax_on_claim_and_long_gaps_are_capped() {
        let tax = BazaarFlipper::None;
        let mut x = PaperExchange::new(0.0, 0.5);
        let s0 = snap(1_000, vec![], vec![]);
        x.advance(&s0);
        x.submit(&place(Side::Sell, 200.0, 1_000), &s0, tax);
        // An hour later, but it counts as one minute: 3,600/h × 1/60 h × 0.5 = 30 items.
        let ev = x.advance(&snap(3_601_000, vec![], vec![(210.0, 5)]));
        assert_eq!(ev, vec![Event::Filled { flip_id: "F".into(), order_id: "Sell".into(), amount: 30 }]);
        x.submit(&Action::Claim { flip_id: "F".into(), order_id: "Sell".into(), product_id: "X".into(), side: Side::Sell }, &s0, tax);
        assert!((x.purse - 30.0 * 200.0 * 0.9875).abs() < 1e-9);
    }

    #[test]
    fn insta_sell_walks_the_buy_orders() {
        let tax = BazaarFlipper::None;
        let mut x = PaperExchange::new(0.0, 1.0);
        let s = snap(1, vec![(100.0, 10), (90.0, 100)], vec![]);
        let ev = x.submit(&Action::InstaSell { flip_id: "F".into(), product_id: "X".into(), amount: 30 }, &s, tax);
        let coins = (10.0 * 100.0 + 20.0 * 90.0) * 0.9875;
        assert_eq!(ev, vec![Event::InstaSold { flip_id: "F".into(), amount: 30, coins }]);
    }
}
