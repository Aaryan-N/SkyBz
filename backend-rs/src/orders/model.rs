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
    /// Margin after tax (fraction of the buy price) when the flip was opened; re-bids keep a share of it. 0 for flips
    /// saved before it was recorded (only `min_margin` applies to those).
    #[serde(default)]
    pub entry_margin: f64,
    /// Stop-loss triggered: get out at market.
    pub stop_loss: bool,
    /// An instant sell is waiting for the exchange's answer.
    pub insta_pending: bool,
    /// The operator cancelled buying; whatever was bought is still sold.
    pub stop_buying: bool,
    /// Hypixel refused Flip Order on the filled buy order: claim the items and list them instead.
    #[serde(default)]
    pub flip_failed: bool,
    /// A claim brought nothing (inventory full): don't claim again before this.
    #[serde(default)]
    pub claim_wait_until: i64,
    /// Sell offers or instant sells refused in a row (items not in the inventory, say); a listing resets it.
    #[serde(default)]
    pub sell_refusals: u32,
    /// Don't list or sell again before this; `i64::MAX` once it has given up (Start tries again).
    #[serde(default)]
    pub sell_wait_until: i64,
    /// Live: a re-bid or cancel of the part-filled buy order is held back because the items it would claim don't fit
    /// in the inventory's free slots (they would spill into the stash).
    #[serde(default)]
    pub room_wait: bool,
    /// Live: list at most this many in the next sell offer (only that many were in the inventory); 0 for no limit.
    #[serde(default)]
    pub list_cap: i64,
}

impl Flip {
    /// Gave up listing after repeated refusals: waits for the player.
    pub fn sell_stuck(&self) -> bool {
        self.sell_wait_until == i64::MAX
    }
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

    /// Orders taking a slot in Manage Orders: live ones, and filled ones not yet collected.
    pub fn slot_orders(&self) -> usize {
        let takes = |o: &Order| o.live() || (o.state == OrderState::Filled && o.unclaimed() > 0);
        usize::from(takes(&self.buy)) + self.sells.iter().filter(|s| takes(s)).count()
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
    /// Hypixel's Flip Order: turns a filled buy order's unclaimed items straight into a sell offer at `price`,
    /// without claiming them (no inventory space needed, one action instead of claim + list).
    FlipOrder {
        flip_id: String,
        order_id: String,
        sell_order_id: String,
        product_id: String,
        price: f64,
        amount: i64,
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
    /// The filled buy order became sell offer `sell_order_id`.
    Flipped {
        flip_id: String,
        order_id: String,
        sell_order_id: String,
        price: f64,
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
    /// The wait on an order (or, with an empty `order_id`, an instant sell) is over: Manage Orders showed where it
    /// stands after an answer that never came or was unclear.
    Released {
        flip_id: String,
        order_id: String,
    },
    /// A sell offer found in Manage Orders that SkyBz did not know of, holding this flip's items: tracked from now.
    Adopted {
        flip_id: String,
        order_id: String,
        price: f64,
        amount: i64,
    },
    /// The order is for `by` fewer items than asked (a sell offer lists only what is in the inventory).
    Shrunk {
        flip_id: String,
        order_id: String,
        by: i64,
    },
    /// A sell offer listed `by` more items than asked: the flip's own held items, which were in the inventory too.
    Grown {
        flip_id: String,
        order_id: String,
        by: i64,
    },
    /// Held items that are no longer in the inventory (sold, moved or used by hand). Not counted as sold.
    HeldGone {
        flip_id: String,
        amount: i64,
    },
}

impl Action {
    pub fn flip_id(&self) -> &str {
        match self {
            Action::Place { flip_id, .. }
            | Action::Reprice { flip_id, .. }
            | Action::Cancel { flip_id, .. }
            | Action::Claim { flip_id, .. }
            | Action::FlipOrder { flip_id, .. }
            | Action::InstaSell { flip_id, .. } => flip_id,
        }
    }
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
            | Event::Flipped { flip_id, .. }
            | Event::InstaSold { flip_id, .. }
            | Event::InstaSellFailed { flip_id, .. }
            | Event::Released { flip_id, .. }
            | Event::Shrunk { flip_id, .. }
            | Event::Grown { flip_id, .. }
            | Event::Adopted { flip_id, .. }
            | Event::HeldGone { flip_id, .. } => flip_id,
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
