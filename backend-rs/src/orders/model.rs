//! Orders and flips. A flip is one round trip on one product: a buy order, then one or more sell offers for what it
//! bought. Coins and items are tracked as they move so profit is exact even with partial fills and reprices.

use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum Side {
    Buy,
    Sell,
}

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum OrderState {
    /// Sent to the exchange, not yet confirmed.
    Placing,
    /// On the book.
    Open,
    /// Completely filled (items or coins may still be unclaimed).
    Filled,
    /// Taken off the book, or never accepted. Anything filled before that may still be unclaimed.
    Cancelled,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Order {
    pub id: String,
    pub side: Side,
    pub price: f64,
    pub amount: i64,
    pub filled: i64,
    pub claimed: i64,
    pub state: OrderState,
    pub placed_at: i64,
    /// When the price was last set (placing or repricing).
    pub priced_at: i64,
    pub reprices: u32,
    /// An action on this order is waiting for the exchange's answer; nothing else is sent until it comes.
    pub pending: bool,
}

impl Order {
    pub fn new(id: String, side: Side, price: f64, amount: i64, now: i64) -> Order {
        Order {
            id,
            side,
            price,
            amount,
            filled: 0,
            claimed: 0,
            state: OrderState::Placing,
            placed_at: now,
            priced_at: now,
            reprices: 0,
            pending: true,
        }
    }

    pub fn remaining(&self) -> i64 {
        self.amount - self.filled
    }

    pub fn unclaimed(&self) -> i64 {
        self.filled - self.claimed
    }

    /// Holds an order slot.
    pub fn live(&self) -> bool {
        matches!(self.state, OrderState::Placing | OrderState::Open)
    }
}

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum FlipState {
    Buying,
    Selling,
    Done,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Flip {
    pub id: String,
    pub product_id: String,
    /// Run on the paper exchange (no real coins).
    pub paper: bool,
    pub state: FlipState,
    pub opened_at: i64,
    pub updated_at: i64,
    pub closed_at: Option<i64>,
    pub close_reason: Option<String>,
    pub buy: Order,
    pub sells: Vec<Order>,
    /// Items claimed and not yet on a sell offer or sold.
    pub held: i64,
    pub bought_items: i64,
    pub bought_coins: f64,
    pub sold_items: i64,
    /// After tax.
    pub sold_coins: f64,
    /// Expected profit when the flip was opened, for comparison.
    pub expected_profit: f64,
    /// Stop-loss triggered: get out at market.
    pub stop_loss: bool,
    /// An instant sell is waiting for the exchange's answer.
    pub insta_pending: bool,
    /// The operator cancelled buying; whatever was bought is still sold.
    pub stop_buying: bool,
}

impl Flip {
    /// Average cost per item bought.
    pub fn avg_cost(&self) -> f64 {
        if self.bought_items > 0 {
            self.bought_coins / self.bought_items as f64
        } else {
            self.buy.price
        }
    }

    pub fn unsold(&self) -> i64 {
        self.bought_items - self.sold_items
    }

    pub fn live_orders(&self) -> usize {
        usize::from(self.buy.live()) + self.sells.iter().filter(|s| s.live()).count()
    }

    /// Coins tied up: what the live buy order holds plus the cost of everything bought and not sold.
    pub fn committed(&self) -> f64 {
        let locked = if self.buy.live() { self.buy.remaining() as f64 * self.buy.price } else { 0.0 };
        locked + self.unsold() as f64 * self.avg_cost()
    }

    /// Profit so far: exact once the flip is done.
    pub fn realized(&self) -> f64 {
        self.sold_coins - self.sold_items as f64 * self.avg_cost()
    }

    pub fn order_mut(&mut self, id: &str) -> Option<&mut Order> {
        if self.buy.id == id {
            Some(&mut self.buy)
        } else {
            self.sells.iter_mut().find(|s| s.id == id)
        }
    }
}

/// What the manager asks the exchange to do.
#[derive(Clone, Debug, Serialize, PartialEq)]
#[serde(rename_all = "camelCase", tag = "type")]
pub enum Action {
    Place {
        flip_id: String,
        order_id: String,
        product_id: String,
        side: Side,
        price: f64,
        amount: i64,
    },
    Reprice {
        flip_id: String,
        order_id: String,
        product_id: String,
        side: Side,
        price: f64,
    },
    Cancel {
        flip_id: String,
        order_id: String,
        product_id: String,
        side: Side,
    },
    Claim {
        flip_id: String,
        order_id: String,
        product_id: String,
        side: Side,
    },
    /// Sell items straight into the buy orders (stop-loss).
    InstaSell {
        flip_id: String,
        product_id: String,
        amount: i64,
    },
}

/// What the exchange reports back.
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", tag = "type")]
pub enum Event {
    Placed {
        flip_id: String,
        order_id: String,
    },
    Rejected {
        flip_id: String,
        order_id: String,
        reason: String,
    },
    Filled {
        flip_id: String,
        order_id: String,
        amount: i64,
    },
    Repriced {
        flip_id: String,
        order_id: String,
        price: f64,
    },
    Cancelled {
        flip_id: String,
        order_id: String,
    },
    Claimed {
        flip_id: String,
        order_id: String,
        amount: i64,
    },
    /// `coins` after tax. `amount` may be less than asked if the book was thin.
    InstaSold {
        flip_id: String,
        amount: i64,
        coins: f64,
    },
    InstaSellFailed {
        flip_id: String,
        reason: String,
    },
}

impl Event {
    pub fn flip_id(&self) -> &str {
        match self {
            Event::Placed { flip_id, .. }
            | Event::Rejected { flip_id, .. }
            | Event::Filled { flip_id, .. }
            | Event::Repriced { flip_id, .. }
            | Event::Cancelled { flip_id, .. }
            | Event::Claimed { flip_id, .. }
            | Event::InstaSold { flip_id, .. }
            | Event::InstaSellFailed { flip_id, .. } => flip_id,
        }
    }
}

/// Something worth telling the operator (Discord, dashboard): fills, sales, stop-losses, control changes, errors.
#[derive(Clone, Debug, Serialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Notice {
    pub seq: u64,
    pub at: i64,
    /// opened, filled, sold, stopLoss, rejected, control, error
    pub kind: &'static str,
    pub product_id: Option<String>,
    pub flip_id: Option<String>,
    pub coins: Option<f64>,
    pub message: String,
}
