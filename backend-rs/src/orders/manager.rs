//! The order manager's decisions. Pure: it takes the market and the time, returns the actions to send, and applies
//! the exchange's answers. One writer (the engine) owns it.
//!
//! Bazaar flipping is market making, not buy-low-sell-high once: a product is a running position, with a buy order
//! sitting at the top of the buy side and the batches it bought sitting at the top of the sell side, re-bid whenever
//! someone outbids them, for as long as the spread pays after tax. A flip is one batch of that:
//! - **Buying**: buy order one tick above the best buy order that isn't ours. Outbid → re-bid, for as long as the
//!   margin holds (at least `rebid_margin_share` of the margin it opened with), at most once per
//!   `reprice_interval_seconds` and `max_reprices` times, and while the daily cap (less the share kept for selling)
//!   has room for it: a re-bid is a new buy order to Hypixel and counts against its daily limit again. Not claimed while it fills. Stale, cancelled by
//!   the operator, or risk rose with nothing bought → cancel, and claim what it bought.
//! - **Filled**: Hypixel's Flip Order turns the filled buy order straight into a sell offer, without claiming the items
//!   (no inventory needed). If Flip Order is refused, the items are claimed and listed.
//! - **Selling**: sell offer one tick below the best sell offer that isn't ours, never below break-even. Undercut →
//!   re-list lower (no cap on how often, while the daily cap has room), to break-even at
//!   most; after `max_sell_hours` down to the stop-loss. If the best price we could
//!   list at falls past the stop-loss, cancel and sell instantly.
//! - **Done** when everything bought is sold (or nothing was bought).
//!
//! While one batch sells, the next batch's buy order can already go up on the same product (up to
//! `max_per_product` batches): the position keeps both sides of the book.
//!
//! Kill switch: every live order is cancelled and everything filled is claimed; then nothing until it is reset.

use super::config::{Control, RiskConfig, RunMode};
use super::model::{Action, Event, Flip, FlipState, Notice, Order, OrderState, Side};
use crate::market::model::{Product, Snapshot};
use crate::market::tax::{to_tick, BazaarFlipper, TICK};
use crate::score::{Opportunity, MAX_ORDER_ITEMS};
use std::collections::{BTreeMap, BTreeSet, HashMap, VecDeque};

const HOUR_MS: f64 = 3_600_000.0;
const DAY_MS: i64 = 86_400_000;
/// Hypixel refuses sell offers worth more than this.
pub const MAX_SELL_OFFER_COINS: f64 = 1_000_000_000.0;
/// Hypixel's daily limit counts at most this much of one order.
pub const DAILY_LIMIT_PER_ORDER: f64 = 1_000_000_000.0;

/// What setting up a buy order or sell offer worth `coins` takes from Hypixel's daily limit.
pub fn daily_limit_cost(coins: f64) -> f64 {
    coins.max(0.0).min(DAILY_LIMIT_PER_ORDER)
}
const NOTICES_KEPT: usize = 500;
const CLOSED_KEPT: usize = 200;
/// After a claim that brought nothing (inventory full), wait this long before claiming again.
const CLAIM_RETRY_MS: i64 = 60_000;
/// Items per inventory slot assumed when working out whether a claim fits (most Bazaar products stack to 64).
pub const STACK: i64 = 64;
/// How long to wait before listing again when the items are in the stash rather than the inventory.
pub const STASH_WAIT_MS: i64 = 60_000;
/// After a refused sell offer or instant sell: wait this long before the next try, then give up.
const SELL_RETRY_MS: [i64; 2] = [60_000, 300_000];

/// Rounds a price up to the 0.1-coin grid (for floors we must not go below).
fn ceil_tick(price: f64) -> f64 {
    (price * 10.0 - 1e-6).ceil() / 10.0
}

/// Lowest sell price that loses nothing, after tax.
pub fn break_even(cost: f64, tax: BazaarFlipper) -> f64 {
    ceil_tick(cost / (1.0 - tax.tax_rate()))
}

/// Lowest sell price before the stop-loss.
pub fn stop_price(cost: f64, stop_loss_pct: f64, tax: BazaarFlipper) -> f64 {
    ceil_tick(cost * (1.0 - stop_loss_pct) / (1.0 - tax.tax_rate()))
}

/// What is open on one product: how many batches, whether one is still buying, and the coins in it.
#[derive(Clone, Copy, Debug, Default, PartialEq)]
pub struct Position {
    pub batches: u32,
    pub buying: bool,
    pub committed: f64,
}

/// Why an opportunity may not be opened, if anything stops it.
pub fn entry_check(o: &Opportunity, r: &RiskConfig, pos: Position, cooldown_until: Option<i64>, now: i64) -> Result<(), String> {
    let id = o.product_id.as_str();
    if !o.eligible {
        return Err("not eligible".into());
    }
    if pos.buying {
        return Err("already buying it".into());
    }
    if pos.batches >= r.max_per_product.max(1) {
        return Err(format!("{} batches already open on it", pos.batches));
    }
    if pos.committed + o.buy_at > r.per_item_cap {
        return Err("the per-product cap is used up by batches still selling".into());
    }
    if r.blacklist.iter().any(|b| b == id) {
        return Err("blacklisted".into());
    }
    // Bought essence goes to the essence balance, not the inventory, so it can never be listed as a sell offer.
    if id.starts_with("ESSENCE_") {
        return Err("essence goes to your essence balance and can't be listed".into());
    }
    // Bought shards go to the Hunting Box, not the inventory: the same.
    if id.starts_with("SHARD_") {
        return Err("shards go to your Hunting Box and can't be listed".into());
    }
    if !r.whitelist.is_empty() && !r.whitelist.iter().any(|w| w == id) {
        return Err("not on the whitelist".into());
    }
    if let Some(until) = cooldown_until.filter(|u| *u > now) {
        return Err(format!("cooling down for {} more minutes", ((until - now) as f64 / 60_000.0).ceil()));
    }
    if o.insta_sells_per_hour.min(o.insta_buys_per_hour) < r.min_items_per_hour {
        return Err(format!(
            "{:.0} items/h on the slower side, below {:.0}",
            o.insta_sells_per_hour.min(o.insta_buys_per_hour),
            r.min_items_per_hour
        ));
    }
    if o.margin < r.min_margin {
        return Err(format!("margin {:.1}% below {:.1}%", o.margin * 100.0, r.min_margin * 100.0));
    }
    if o.risk > r.max_risk {
        return Err(format!("risk {:.0}% above {:.0}%", o.risk * 100.0, r.max_risk * 100.0));
    }
    if o.buy_at > r.per_item_cap {
        return Err("one item costs more than the per-item cap".into());
    }
    Ok(())
}

/// What the manager is doing, for the API.
#[derive(Clone, Debug, serde::Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Summary {
    pub control: Control,
    pub risk: RiskConfig,
    pub slots: u32,
    pub slots_used: usize,
    pub committed: f64,
    pub placed_today: f64,
    /// Buying is over for this UTC day (sell-only): SkyCoord hands the game to the Auction House.
    pub buying_done: bool,
    pub open: Vec<Flip>,
}

pub struct Manager {
    pub control: Control,
    pub risk: RiskConfig,
    pub flipper: BazaarFlipper,
    flips: BTreeMap<String, Flip>,
    closed: VecDeque<Flip>,
    cooldowns: HashMap<String, i64>,
    day: i64,
    placed_today: f64,
    seq: u64,
    dirty: BTreeSet<String>,
    notices: VecDeque<Notice>,
    notice_seq: u64,
    /// Live: empty slots in the player's inventory as the executor last saw them (None: unknown or paper).
    pub free_slots: Option<i64>,
    /// Live: orders Manage Orders showed at the last (recent) read, orders SkyBz does not know of included. Slots
    /// in use are never counted below it, so it never tries a 22nd order of 21 ("You reached your maximum").
    pub game_orders: Option<usize>,
    /// The UTC day buying ended because the daily cap was down to the share kept for selling (it then liquidates),
    /// so the next day can buy again by itself. Not saved: after a restart live mode waits for Start as always.
    sell_only_day: Option<i64>,
}

impl Manager {
    pub fn new(control: Control, risk: RiskConfig, flipper: BazaarFlipper) -> Manager {
        Manager {
            control,
            risk,
            flipper,
            flips: BTreeMap::new(),
            closed: VecDeque::new(),
            cooldowns: HashMap::new(),
            day: 0,
            placed_today: 0.0,
            seq: 0,
            dirty: BTreeSet::new(),
            notices: VecDeque::new(),
            notice_seq: 0,
            free_slots: None,
            game_orders: None,
            sell_only_day: None,
        }
    }

    /// Open flips from storage, at startup.
    pub fn restore(&mut self, flips: Vec<Flip>) {
        for f in flips {
            if f.state != FlipState::Done {
                self.flips.insert(f.id.clone(), f);
            }
        }
    }

    pub fn flip(&self, id: &str) -> Option<&Flip> {
        self.flips.get(id).or_else(|| self.closed.iter().find(|f| f.id == id))
    }

    /// Every order still waiting for an answer that will never come (the executor's command was dropped): the
    /// order ids, with whether it was being placed (unconfirmed) and whether an instant sell was waiting.
    pub fn pending_orders(&self) -> Vec<(String, String, bool)> {
        let mut out = Vec::new();
        for f in self.open_flips() {
            for o in std::iter::once(&f.buy).chain(f.sells.iter()) {
                if o.pending {
                    out.push((f.id.clone(), o.id.clone(), o.state == OrderState::Placing));
                }
            }
            if f.insta_pending {
                out.push((f.id.clone(), String::new(), false));
            }
        }
        out
    }

    /// Clears the wait on an order that is on the book (the next sync reads its real state).
    pub fn release(&mut self, flip_id: &str, order_id: &str) {
        if let Some(f) = self.flips.get_mut(flip_id) {
            if order_id.is_empty() {
                f.insta_pending = false;
            } else if let Some(o) = f.order_mut(order_id) {
                o.pending = false;
            }
        }
    }

    pub fn open_flips(&self) -> impl Iterator<Item = &Flip> {
        self.flips.values()
    }

    /// Most recent closed flips first.
    pub fn recent_closed(&self) -> impl Iterator<Item = &Flip> {
        self.closed.iter().rev()
    }

    pub fn slots(&self) -> u32 {
        self.flipper.order_slots().min(self.risk.max_open_orders)
    }

    /// Order slots in use, counting a flip that is about to list (items held, or a Flip Order on its way).
    pub fn slots_used(&self) -> usize {
        self.flips
            .values()
            .map(|f| {
                let listing =
                    (f.state == FlipState::Selling && f.held > 0 && !f.sell_stuck()) || (f.buy.state == OrderState::Filled && f.buy.pending);
                f.slot_orders().max(usize::from(listing))
            })
            .sum::<usize>()
            .max(self.game_orders.unwrap_or(0))
    }

    /// Slots to count before opening another flip: `slots_used`, plus the sell offer each flip still buying will
    /// open (its buy order and one sell offer can be live together), so flips opened now don't later run into
    /// Hypixel's order limit.
    pub fn slots_reserved(&self) -> usize {
        let ahead: usize = self.flips.values().filter(|f| f.state == FlipState::Buying && f.sells.iter().all(|s| !s.live())).map(|_| 1).sum();
        self.slots_used() + ahead
    }

    pub fn committed(&self) -> f64 {
        self.flips.values().map(Flip::committed).sum()
    }

    pub fn summary(&self) -> Summary {
        Summary {
            control: self.control.clone(),
            risk: self.risk.clone(),
            slots: self.slots(),
            slots_used: self.slots_used(),
            committed: self.committed(),
            placed_today: self.placed_today,
            buying_done: self.buying_done(),
            open: self.flips.values().cloned().collect(),
        }
    }

    /// Coins placed in buy orders on the current UTC day (re-bids included), with that day's number.
    pub fn placed(&self) -> (i64, f64) {
        (self.day, self.placed_today)
    }

    /// Puts back a count saved by `placed` (after a restart, or switching between paper and live). A count from an
    /// earlier day is dropped at the next tick.
    pub fn set_placed(&mut self, day: i64, coins: f64) {
        self.day = day;
        self.placed_today = if coins.is_finite() { coins.max(0.0) } else { 0.0 };
    }

    /// Flips changed since the last call (open or just closed), for storage.
    pub fn take_dirty(&mut self) -> Vec<Flip> {
        let ids = std::mem::take(&mut self.dirty);
        ids.iter().filter_map(|id| self.flip(id).cloned()).collect()
    }

    pub fn notices_since(&self, seq: u64) -> Vec<Notice> {
        self.notices.iter().filter(|n| n.seq > seq).cloned().collect()
    }

    pub fn last_notice_seq(&self) -> u64 {
        self.notice_seq
    }

    pub fn notify(&mut self, now: i64, kind: &'static str, flip: Option<&Flip>, coins: Option<f64>, message: String) {
        self.notice_seq += 1;
        self.notices.push_back(Notice {
            seq: self.notice_seq,
            at: now,
            kind,
            product_id: flip.map(|f| f.product_id.clone()),
            flip_id: flip.map(|f| f.id.clone()),
            coins,
            message,
        });
        while self.notices.len() > NOTICES_KEPT {
            self.notices.pop_front();
        }
    }

    // --- commands -------------------------------------------------------------------------------------------------

    pub fn set_mode(&mut self, mode: RunMode) -> Result<(), String> {
        if mode != RunMode::Stopped && self.control.killed {
            return Err("the kill switch is on: reset it first".into());
        }
        // Start (or Liquidate) tries again whatever gave up listing (the player has had a chance to fix it).
        if mode == RunMode::Running || mode == RunMode::Liquidating {
            for f in self.flips.values_mut() {
                if f.sell_stuck() {
                    f.sell_refusals = 0;
                    f.sell_wait_until = 0;
                    self.dirty.insert(f.id.clone());
                }
            }
        }
        self.control.mode = mode;
        Ok(())
    }

    /// True when buying is over for this UTC day (the daily cap is down to the share kept for selling).
    pub fn buying_done(&self) -> bool {
        self.sell_only_day == Some(self.day) || buy_room(&self.risk, self.placed_today) < self.risk.min_order_coins.max(1.0)
    }

    pub fn kill(&mut self, reason: String, now: i64) {
        self.control.killed = true;
        self.control.kill_reason = Some(reason);
        self.control.killed_at = Some(now);
        self.control.mode = RunMode::Stopped;
    }

    pub fn reset_kill(&mut self) {
        self.control.killed = false;
        self.control.kill_reason = None;
        self.control.killed_at = None;
    }

    /// Closes every open flip without touching the game, for when the operator has cancelled, claimed and sold
    /// everything by hand. Only while stopped. Nothing is counted as sold (the coins were made in game, not seen
    /// here), no cooldowns are set and no per-flip notices are sent. Returns the products cleared.
    pub fn clear_open(&mut self, now: i64) -> Result<Vec<String>, String> {
        if self.control.mode != RunMode::Stopped {
            return Err("stop SkyBz before clearing the open flips".into());
        }
        let ids: Vec<String> = self.flips.keys().cloned().collect();
        let mut products = Vec::new();
        for id in ids {
            let Some(mut f) = self.flips.remove(&id) else { continue };
            finish(&mut f, "cleared by operator (handled in game)", now);
            products.push(f.product_id.clone());
            self.dirty.insert(f.id.clone());
            self.closed.push_back(f);
        }
        while self.closed.len() > CLOSED_KEPT {
            self.closed.pop_front();
        }
        Ok(products)
    }

    /// Closes one flip without touching the game, for when the operator has cancelled, claimed or sold it by hand.
    /// Works in any mode; like `clear_open`, nothing is counted as sold. Returns the product.
    pub fn forget_flip(&mut self, id: &str, now: i64) -> Result<String, String> {
        let mut f = self.flips.remove(id).ok_or("no open flip with that id")?;
        finish(&mut f, "cleared by operator (handled in game)", now);
        let product = f.product_id.clone();
        self.dirty.insert(f.id.clone());
        self.closed.push_back(f);
        while self.closed.len() > CLOSED_KEPT {
            self.closed.pop_front();
        }
        Ok(product)
    }

    /// Stops buying on one flip; anything already bought is still sold.
    pub fn cancel_flip(&mut self, id: &str) -> Result<(), String> {
        let f = self.flips.get_mut(id).ok_or("no open flip with that id")?;
        if f.state != FlipState::Buying {
            return Err("that flip has finished buying and is selling what it bought".into());
        }
        f.stop_buying = true;
        self.dirty.insert(id.to_string());
        Ok(())
    }

    // --- the loop -------------------------------------------------------------------------------------------------

    /// Decides what to do now. `purse` = coins available to spend.
    pub fn tick(&mut self, now: i64, snap: &Snapshot, opps: &[Opportunity], purse: f64) -> Vec<Action> {
        let day = now.div_euclid(DAY_MS);
        if day != self.day {
            let resume = self.sell_only_day.is_some_and(|d| d < day);
            self.day = day;
            self.placed_today = 0.0;
            self.sell_only_day = None;
            if resume && !self.control.killed && matches!(self.control.mode, RunMode::Liquidating | RunMode::Stopped) {
                self.control.mode = RunMode::Running;
                self.notify(now, "control", None, None, "New UTC day: the daily limit is reset. Buying again".into());
            }
        }
        // Sell-only: the daily cap has no room left for buying (what is left is kept for selling). Liquidate: cancel
        // what is left of every buy order, sell what was bought, then stop until the limit resets.
        if self.control.mode == RunMode::Running && buy_room(&self.risk, self.placed_today) < self.risk.min_order_coins.max(1.0) {
            self.control.mode = RunMode::Liquidating;
            self.sell_only_day = Some(day);
            let msg = format!(
                "Bought its share for today: {:.2}B of the {:.0}B daily cap placed, the rest is kept for selling. Liquidating; buying again after 00:00 GMT",
                self.placed_today / 1e9,
                self.risk.daily_buy_cap / 1e9
            );
            self.notify(now, "control", None, None, msg);
        }
        let mut out = Vec::new();
        if self.control.killed {
            for f in self.flips.values_mut() {
                if wind_down(f, &mut out) {
                    self.dirty.insert(f.id.clone());
                }
            }
            return out;
        }
        if self.control.mode == RunMode::Stopped {
            return out;
        }
        if self.control.mode == RunMode::Liquidating {
            // Buy nothing more: what is left of each buy order is cancelled, what it bought is sold.
            for f in self.flips.values_mut() {
                if f.state == FlipState::Buying && !f.stop_buying {
                    f.stop_buying = true;
                    self.dirty.insert(f.id.clone());
                }
            }
        }
        self.merge_held(now);
        let by_id: HashMap<&str, &Opportunity> = opps.iter().map(|o| (o.product_id.as_str(), o)).collect();
        let ours = self.our_orders();
        let ids: Vec<String> = self.flips.keys().cloned().collect();
        for id in ids {
            let f = self.flips.get_mut(&id).expect("open flip");
            let p = snap.products.get(&f.product_id).map(|p| p.as_ref());
            let opp = by_id.get(f.product_id.as_str()).copied();
            let mine = ours.get(&f.product_id).cloned().unwrap_or_default();
            let room = if f.paper { None } else { self.free_slots };
            let waited = f.room_wait;
            let (buy_left, sell_left) = (buy_room(&self.risk, self.placed_today), sell_room(&self.risk, self.placed_today));
            let asked = out.len();
            if manage(f, p, opp, &mine, &self.risk, self.flipper, room, buy_left, sell_left, now, &mut out) {
                f.updated_at = now;
                self.dirty.insert(id.clone());
            }
            // Hypixel counts every order and offer set up: a re-bid or re-list is a new one for what is left, at the
            // new price. Flip Order and instant sells are not counted.
            for a in &out[asked..] {
                self.placed_today += match a {
                    Action::Reprice { side: Side::Buy, price, .. } => daily_limit_cost(price * f.buy.remaining() as f64),
                    Action::Reprice { side: Side::Sell, order_id, price, .. } => {
                        f.sells.iter().find(|s| &s.id == order_id).map_or(0.0, |s| daily_limit_cost(price * s.remaining() as f64))
                    }
                    Action::Place { side: Side::Sell, price, amount, .. } => daily_limit_cost(price * *amount as f64),
                    _ => 0.0,
                };
            }
            let held_back = (f.room_wait && !waited).then(|| f.clone());
            let done = f.state == FlipState::Done;
            if let Some(snapshot) = held_back {
                let (unclaimed, free) = (snapshot.buy.unclaimed(), room.unwrap_or(0));
                let msg = format!(
                    "Holding the re-bid on {}: it would claim {} items ({} slots) and the inventory has {} free. It keeps filling meanwhile",
                    snapshot.product_id,
                    unclaimed,
                    slots_for(unclaimed),
                    free
                );
                self.dirty.insert(id.clone());
                self.notify(now, "rejected", Some(&snapshot), None, msg);
            }
            if done {
                self.close(&id, now);
            }
        }
        if self.control.mode == RunMode::Running {
            self.open_new(now, opps, purse, &mut out);
        }
        if self.control.mode == RunMode::Liquidating && self.flips.is_empty() {
            self.control.mode = RunMode::Stopped;
            self.notify(now, "control", None, None, "Liquidation finished: everything is sold and collected, Manage Orders is empty. Stopped".into());
        }
        out
    }

    /// A sell offer lists every one of an item in the inventory, so two live flips of one product holding items
    /// block each other ("lists all 88, but the order is for 25"). Their held items are moved to the oldest flip
    /// (with their cost), which lists them together; a flip left with nothing to do is closed.
    fn merge_held(&mut self, now: i64) {
        let mut by_product: HashMap<String, Vec<String>> = HashMap::new();
        for f in self.flips.values() {
            let busy = f.insta_pending || std::iter::once(&f.buy).chain(f.sells.iter()).any(|o| o.pending);
            if !f.paper && f.held > 0 && !f.stop_loss {
                by_product.entry(f.product_id.clone()).or_default().push(if busy { String::new() } else { f.id.clone() });
            }
        }
        for (_, ids) in by_product {
            if ids.len() < 2 || ids.iter().any(|i| i.is_empty()) {
                continue;
            }
            let mut ids = ids;
            ids.sort_by_key(|i| self.flips[i].opened_at);
            let (into, rest) = ids.split_first().expect("two or more");
            for from in rest {
                let (h, cost) = {
                    let f = self.flips.get_mut(from).expect("open flip");
                    let (h, avg) = (f.held, f.avg_cost());
                    f.held = 0;
                    f.bought_items -= h;
                    f.bought_coins -= h as f64 * avg;
                    f.updated_at = now;
                    (h, h as f64 * avg)
                };
                let t = self.flips.get_mut(into).expect("open flip");
                t.held += h;
                t.bought_items += h;
                t.bought_coins += cost;
                t.sell_refusals = 0;
                t.sell_wait_until = 0;
                t.updated_at = now;
                let msg = format!("{}: {} held items moved to one batch so they can be listed together", t.product_id, h);
                self.dirty.insert(into.clone());
                self.dirty.insert(from.clone());
                let f = &self.flips[from];
                let settled = !f.insta_pending && !f.buy.live() && f.buy.unclaimed() == 0 && f.sells.iter().all(|s| !s.live() && s.unclaimed() == 0);
                let snapshot = f.clone();
                self.notify(now, "info", Some(&snapshot), None, msg);
                if settled {
                    finish(self.flips.get_mut(from).expect("open flip"), &format!("items merged into {}", into), now);
                    self.close(from, now);
                }
            }
        }
    }

    /// Every live order of ours per product, as (side, price, items left), so we never outbid or undercut ourselves.
    fn our_orders(&self) -> HashMap<String, Vec<(Side, f64, i64)>> {
        let mut out: HashMap<String, Vec<(Side, f64, i64)>> = HashMap::new();
        for f in self.flips.values().filter(|f| !f.paper) {
            for o in std::iter::once(&f.buy).chain(f.sells.iter()).filter(|o| o.state == OrderState::Open) {
                out.entry(f.product_id.clone()).or_default().push((o.side, o.price, o.remaining()));
            }
        }
        out
    }

    /// What is open per product.
    pub fn positions(&self) -> HashMap<String, Position> {
        let mut out: HashMap<String, Position> = HashMap::new();
        for f in self.flips.values() {
            let p = out.entry(f.product_id.clone()).or_default();
            p.batches += 1;
            // A filled buy order waiting for Flip Order is no longer buying.
            p.buying |= f.state == FlipState::Buying && f.buy.live();
            p.committed += f.committed();
        }
        out
    }

    fn close(&mut self, id: &str, now: i64) {
        let Some(f) = self.flips.remove(id) else { return };
        let pnl = f.realized();
        let minutes = if pnl < 0.0 { self.risk.loss_cooldown_minutes } else { self.risk.product_cooldown_minutes };
        self.cooldowns.insert(f.product_id.clone(), now + (minutes * 60_000.0) as i64);
        let reason = f.close_reason.clone().unwrap_or_default();
        if f.bought_items > 0 {
            let kind = if f.stop_loss { "stopLoss" } else { "sold" };
            let msg = format!(
                "{} {}: {} items, profit {:.0} ({})",
                if f.stop_loss { "Stop-loss on" } else { "Flipped" },
                f.product_id,
                f.sold_items,
                pnl,
                reason
            );
            self.notify(now, kind, Some(&f), Some(pnl), msg);
        }
        self.dirty.insert(f.id.clone());
        self.closed.push_back(f);
        while self.closed.len() > CLOSED_KEPT {
            self.closed.pop_front();
        }
    }

    fn open_new(&mut self, now: i64, opps: &[Opportunity], purse: f64, out: &mut Vec<Action>) {
        let r = self.risk.clone();
        let slots = self.slots() as usize;
        let mut used = self.slots_reserved();
        let mut committed = self.committed();
        let mut purse = purse;
        let mut opened = 0;
        let positions = self.positions();
        for o in opps {
            // A new flip takes two slots in time (its buy order, then a sell offer beside it).
            if opened >= r.max_new_per_update || used + 2.min(slots) > slots {
                break;
            }
            let pos = positions.get(&o.product_id).copied().unwrap_or_default();
            if entry_check(o, &r, pos, self.cooldowns.get(&o.product_id).copied(), now).is_err() {
                continue;
            }
            let price = to_tick(o.buy_at);
            let qty = (o.quantity as f64)
                .min(((r.per_item_cap - pos.committed) / price).floor())
                .min(r.max_order_items.floor())
                .min(((r.budget_cap - committed) / price).floor())
                .min((purse / price).floor())
                .min((buy_room(&r, self.placed_today) / price).floor())
                .min(MAX_ORDER_ITEMS);
            if qty < 1.0 || qty * price < r.min_order_coins {
                continue;
            }
            let qty = qty as i64;
            let cost = qty as f64 * price;
            self.seq += 1;
            let id = format!("F{}-{}", now, self.seq);
            let order = Order::new(format!("{}-b", id), Side::Buy, price, qty, now);
            out.push(Action::Place {
                flip_id: id.clone(),
                order_id: order.id.clone(),
                product_id: o.product_id.clone(),
                side: Side::Buy,
                price,
                amount: qty,
            });
            let f = Flip {
                id: id.clone(),
                product_id: o.product_id.clone(),
                paper: self.control.dry_run,
                state: FlipState::Buying,
                opened_at: now,
                updated_at: now,
                closed_at: None,
                close_reason: None,
                buy: order,
                sells: Vec::new(),
                held: 0,
                bought_items: 0,
                bought_coins: 0.0,
                sold_items: 0,
                sold_coins: 0.0,
                expected_profit: o.net_per_item * qty as f64,
                entry_margin: o.margin,
                stop_loss: false,
                insta_pending: false,
                stop_buying: false,
                flip_failed: false,
                claim_wait_until: 0,
                sell_refusals: 0,
                sell_wait_until: 0,
                room_wait: false,
                list_cap: 0,
            };
            let msg = format!("Buying {} {} at {:.1} (expect {:.0} profit)", qty, o.product_id, price, f.expected_profit);
            self.notify(now, "opened", Some(&f), Some(cost), msg);
            self.flips.insert(id.clone(), f);
            self.dirty.insert(id);
            used += 2;
            committed += cost;
            purse -= cost;
            self.placed_today += daily_limit_cost(cost);
            opened += 1;
        }
    }

    /// Applies one answer from the exchange.
    pub fn on_event(&mut self, ev: Event, now: i64) {
        let tax = self.flipper;
        let Some(f) = self.flips.get_mut(ev.flip_id()) else {
            tracing::warn!(target: "ORDERS", "Event for unknown flip: {:?}", ev);
            return;
        };
        f.updated_at = now;
        let mut notice: Option<(&'static str, Option<f64>, String)> = None;
        match ev {
            Event::Placed { order_id, .. } => {
                if let Some(o) = f.order_mut(&order_id) {
                    o.state = OrderState::Open;
                    o.pending = false;
                    if o.side == Side::Sell {
                        f.sell_refusals = 0;
                        f.sell_wait_until = 0;
                    }
                }
            }
            Event::Rejected { order_id, reason, .. } => {
                // Flip Order refused on a filled buy order: claim and list instead.
                if f.buy.id == order_id && f.buy.state == OrderState::Filled && f.buy.unclaimed() > 0 {
                    f.flip_failed = true;
                }
                let mut refused_listing = false;
                if let Some(o) = f.order_mut(&order_id) {
                    o.pending = false;
                    if o.state == OrderState::Placing {
                        o.state = OrderState::Cancelled;
                        if o.side == Side::Sell {
                            f.held += o.amount;
                            refused_listing = true;
                        }
                    }
                }
                notice = Some(("rejected", None, format!("Exchange refused an action on {}: {}", f.product_id, reason)));
                let partial = inventory_short(&reason);
                let slots_full = reason.contains("Bazaar orders") && reason.contains("maximum");
                if refused_listing && slots_full {
                    // Every slot in Manage Orders is taken: list once one frees up (not a refusal of the items).
                    f.sell_wait_until = now + STASH_WAIT_MS;
                    notice = None;
                } else if refused_listing && partial.is_some() {
                    // Only part of the items are in the inventory (the rest went to the stash): list those now.
                    f.list_cap = partial.unwrap_or(0);
                    f.sell_wait_until = now;
                    notice = None;
                } else if refused_listing && (reason.contains("none in your inventory") || reason.contains("lists all 0 in your inventory")) {
                    // The items are in the stash (or on their way): wait for the stash pickup, quietly, and without
                    // counting it as a refusal.
                    f.sell_wait_until = now + STASH_WAIT_MS;
                    notice = None;
                } else if refused_listing {
                    if let Some(gave_up) = sell_refused(f, now, &reason) {
                        notice = Some(("error", None, gave_up));
                    }
                }
            }
            Event::Filled { order_id, amount, .. } => {
                let Some(o) = f.order_mut(&order_id) else { return };
                let amount = amount.min(o.remaining()).max(0);
                o.filled += amount;
                if o.remaining() == 0 {
                    o.state = OrderState::Filled;
                }
                let (side, price, done) = (o.side, o.price, o.state == OrderState::Filled);
                match side {
                    Side::Buy => {
                        f.bought_items += amount;
                        f.bought_coins += amount as f64 * price;
                        if done {
                            notice =
                                Some(("filled", Some(f.bought_coins), format!("Buy order for {} filled: {} items", f.product_id, f.bought_items)));
                        }
                    }
                    Side::Sell => {
                        f.sold_items += amount;
                        f.sold_coins += amount as f64 * tax.proceeds(price);
                    }
                }
            }
            Event::Repriced { order_id, price, .. } => {
                if let Some(o) = f.order_mut(&order_id) {
                    o.price = price;
                    o.priced_at = now;
                    o.reprices += 1;
                    o.pending = false;
                }
            }
            Event::Cancelled { order_id, .. } => {
                if let Some(o) = f.order_mut(&order_id) {
                    o.pending = false;
                    if o.live() {
                        o.state = OrderState::Cancelled;
                        if o.side == Side::Sell {
                            let back = o.remaining();
                            f.held += back;
                        }
                    }
                }
            }
            Event::Claimed { order_id, amount, .. } => {
                let mut full = false;
                if let Some(o) = f.order_mut(&order_id) {
                    let amount = amount.min(o.unclaimed()).max(0);
                    o.claimed += amount;
                    o.pending = false;
                    // Items left to claim and none came: the inventory is full.
                    full = o.side == Side::Buy && amount == 0 && o.unclaimed() > 0;
                    if o.side == Side::Buy {
                        f.held += amount;
                    }
                }
                if full {
                    f.claim_wait_until = now + CLAIM_RETRY_MS;
                    notice = Some(("error", None, format!("No room in the inventory to claim {}: waiting a minute", f.product_id)));
                }
            }
            Event::Flipped { order_id, sell_order_id, price, .. } => {
                if f.buy.id == order_id {
                    let amount = f.buy.unclaimed();
                    f.buy.claimed = f.buy.filled;
                    f.buy.pending = false;
                    let mut s = Order::new(sell_order_id, Side::Sell, price, amount, now);
                    s.state = OrderState::Open;
                    s.pending = false;
                    f.sells.push(s);
                    f.state = FlipState::Selling;
                    notice = Some(("flipped", None, format!("Flip Order: {} {} listed at {:.1}", amount, f.product_id, price)));
                }
            }
            Event::InstaSold { amount, coins, .. } => {
                let amount = amount.min(f.held).max(0);
                f.held -= amount;
                f.sold_items += amount;
                f.sold_coins += coins;
                f.insta_pending = false;
            }
            Event::Released { order_id, .. } => {
                if order_id.is_empty() {
                    f.insta_pending = false;
                } else if let Some(o) = f.order_mut(&order_id) {
                    o.pending = false;
                }
            }
            Event::Adopted { order_id, price, amount, .. } => {
                let amount = amount.min(f.held).max(0);
                if amount > 0 {
                    let mut o = Order::new(order_id, Side::Sell, price, amount, now);
                    o.state = OrderState::Open;
                    f.held -= amount;
                    f.sells.push(o);
                }
            }
            Event::Shrunk { order_id, by, .. } => {
                // A sell offer listed fewer than asked (the rest is not in the inventory yet): those go back to held.
                if let Some(o) = f.order_mut(&order_id) {
                    let by = by.min(o.remaining()).max(0);
                    o.amount -= by;
                    if o.side == Side::Sell {
                        f.held += by;
                    }
                }
            }
            Event::Grown { order_id, by, .. } => {
                // A sell offer took in held items of this flip that were in the inventory beside it.
                let by = by.min(f.held).max(0);
                if let Some(o) = f.order_mut(&order_id) {
                    o.amount += by;
                    f.held -= by;
                }
            }
            Event::HeldGone { amount, .. } => {
                let amount = amount.min(f.held).max(0);
                f.held -= amount;
                let settled = f.held == 0
                    && !f.insta_pending
                    && !f.buy.live()
                    && f.buy.unclaimed() == 0
                    && f.sells.iter().all(|s| !s.live() && s.unclaimed() == 0);
                if settled && f.state != FlipState::Done {
                    finish(f, "handled in game", now);
                    notice = Some((
                        "info",
                        None,
                        format!("{}: {} items no longer in the inventory; flip closed as handled in game", f.product_id, amount),
                    ));
                } else if amount > 0 {
                    notice = Some(("info", None, format!("{}: {} items no longer in the inventory (sold or moved by hand)", f.product_id, amount)));
                }
            }
            Event::InstaSellFailed { reason, .. } => {
                f.insta_pending = false;
                notice = Some(("error", None, format!("Instant sell of {} failed: {}", f.product_id, reason)));
                if let Some(gave_up) = sell_refused(f, now, &reason) {
                    notice = Some(("error", None, gave_up));
                }
            }
        }
        let id = f.id.clone();
        if let Some((kind, coins, msg)) = notice {
            let f = f.clone();
            self.notify(now, kind, Some(&f), coins, msg);
        }
        self.dirty.insert(id);
    }
}

/// Kill switch: cancel every live order and claim everything. Returns true if anything was asked.
fn wind_down(f: &mut Flip, out: &mut Vec<Action>) -> bool {
    let mut any = false;
    let (fid, pid) = (f.id.clone(), f.product_id.clone());
    for o in std::iter::once(&mut f.buy).chain(f.sells.iter_mut()) {
        if o.pending {
            continue;
        }
        if o.state == OrderState::Open {
            out.push(Action::Cancel { flip_id: fid.clone(), order_id: o.id.clone(), product_id: pid.clone(), side: o.side });
            o.pending = true;
            any = true;
        } else if o.unclaimed() > 0 {
            out.push(Action::Claim { flip_id: fid.clone(), order_id: o.id.clone(), product_id: pid.clone(), side: o.side });
            o.pending = true;
            any = true;
        }
    }
    any
}

fn claim(f_id: &str, product: &str, o: &mut Order, out: &mut Vec<Action>) {
    out.push(Action::Claim { flip_id: f_id.into(), order_id: o.id.clone(), product_id: product.into(), side: o.side });
    o.pending = true;
}

fn finish(f: &mut Flip, reason: &str, now: i64) {
    f.state = FlipState::Done;
    f.closed_at = Some(now);
    f.close_reason = Some(reason.into());
}

/// Best price on one side of the book, leaving out our own orders. Live orders are in the book the API shows (paper
/// ones are not): without this, SkyBz would outbid or undercut itself (and its other batches of the same product).
/// `ours` are our orders on that side as (price, items left); a level is skipped when it is only us.
pub fn competing_best(levels: &[crate::market::model::Level], ours: &[(f64, i64)]) -> Option<f64> {
    levels
        .iter()
        .find(|l| {
            let (n, left) = ours.iter().filter(|(p, _)| (l.price - p).abs() < TICK / 2.0).fold((0i64, 0i64), |(n, a), (_, left)| (n + 1, a + left));
            !(n > 0 && (l.orders as i64 <= n || l.amount <= left))
        })
        .map(|l| l.price)
}

/// Where a sell offer for this flip should be listed now (before floors): one tick under the best competing offer.
fn sell_market(f: &Flip, p: Option<&Product>, opp: Option<&Opportunity>, ours: &[(Side, f64, i64)]) -> Option<f64> {
    if f.paper {
        opp.map(|o| o.sell_at).or_else(|| p.and_then(|p| p.best_ask()).map(|a| a - TICK)).map(to_tick)
    } else {
        let mine: Vec<(f64, i64)> = ours.iter().filter(|o| o.0 == Side::Sell).map(|o| (o.1, o.2)).collect();
        p.and_then(|p| competing_best(&p.asks, &mine)).map(|a| to_tick(a - TICK))
    }
}

/// Coins of the daily cap buying may still use: all of it but the share kept for sell offers.
pub fn buy_room(r: &RiskConfig, placed_today: f64) -> f64 {
    (r.daily_buy_cap * (1.0 - r.sell_reserve_share) - placed_today).max(0.0)
}

/// Coins of the daily cap sell offers may still use: all of it.
pub fn sell_room(r: &RiskConfig, placed_today: f64) -> f64 {
    (r.daily_buy_cap - placed_today).max(0.0)
}

/// One flip's next step. `ours` = every live order of ours on this product (other batches too). `buy_left` and
/// `sell_left` = coins the daily cap still allows buy orders and sell offers to set up (a re-bid or re-list needs
/// room for what is left of the order). Returns true when it changed (an action was asked or its state moved).
#[allow(clippy::too_many_arguments)]
pub fn manage(
    f: &mut Flip,
    p: Option<&Product>,
    opp: Option<&Opportunity>,
    ours: &[(Side, f64, i64)],
    r: &RiskConfig,
    tax: BazaarFlipper,
    free_slots: Option<i64>,
    buy_left: f64,
    sell_left: f64,
    now: i64,
    out: &mut Vec<Action>,
) -> bool {
    let (fid, pid) = (f.id.clone(), f.product_id.clone());
    let interval = (r.reprice_interval_seconds * 1000.0) as i64;
    let may_reprice = |o: &Order| now - o.priced_at >= interval && (r.max_reprices == 0 || o.reprices < r.max_reprices);
    if f.state == FlipState::Buying {
        if f.buy.pending {
            return false;
        }
        // Items a re-bid or cancel claimed into the inventory are listed now, while the buy order keeps buying:
        // left there until the whole batch is bought, they fill the inventory.
        if !f.stop_loss && f.sells.iter().all(|s| !s.pending) {
            if let Some(s) = f.sells.iter_mut().find(|s| s.unclaimed() > 0) {
                claim(&fid, &pid, s, out);
                return true;
            }
            if tend_sells(f, p, opp, ours, r, tax, free_slots, sell_left, now, out) {
                return true;
            }
        }
        if f.buy.state == OrderState::Open {
            // Hypixel claims what a part-filled order bought when it is cancelled (a re-bid is a cancel too): hold
            // back while that would not fit in the free slots, and let it keep filling (Flip Order needs no room).
            let short_of_room = free_slots.is_some_and(|free| slots_for(f.buy.unclaimed()) > free);
            if !short_of_room {
                f.room_wait = false;
            }
            let age_h = (now - f.buy.placed_at) as f64 / HOUR_MS;
            let cancel = f.stop_buying || age_h > r.max_buy_hours || (f.buy.filled == 0 && opp.is_some_and(|o| o.risk > r.max_risk));
            // The operator's own Stop buying goes ahead regardless (what doesn't fit goes to the stash).
            if cancel && short_of_room && !f.stop_buying {
                f.room_wait = true;
                return false;
            }
            let b = &mut f.buy;
            if cancel {
                out.push(Action::Cancel { flip_id: fid, order_id: b.id.clone(), product_id: pid, side: Side::Buy });
                b.pending = true;
                return true;
            }
            if let Some(o) = opp {
                let target = if f.paper {
                    to_tick(o.buy_at)
                } else {
                    // Live: one tick over the best buy order that isn't ours; none at all means we are alone on top.
                    let mine: Vec<(f64, i64)> = ours.iter().filter(|o| o.0 == Side::Buy).map(|o| (o.1, o.2)).collect();
                    match p.and_then(|p| competing_best(&p.bids, &mine)) {
                        Some(c) => to_tick(c + TICK),
                        None => b.price,
                    }
                };
                let outbid = target > b.price + TICK / 2.0;
                // Keep a share of the margin the flip opened with, so a bidding war can't walk it down to the floor.
                let floor = r.min_margin.max(r.rebid_margin_share * f.entry_margin);
                let margin_ok = tax.net_per_item(target, o.sell_at) >= floor * target;
                // Room left today for the new order (Hypixel would refuse it after the old one is cancelled).
                let cap_ok = daily_limit_cost(target * b.remaining() as f64) <= buy_left;
                if outbid && margin_ok && cap_ok && target <= r.per_item_cap && may_reprice(b) {
                    if short_of_room {
                        f.room_wait = true;
                        return false;
                    }
                    let b = &mut f.buy;
                    out.push(Action::Reprice { flip_id: fid, order_id: b.id.clone(), product_id: pid, side: Side::Buy, price: target });
                    b.pending = true;
                    return true;
                }
            }
            return false;
        }
        // Filled: Flip Order lists the unclaimed items as a sell offer in one step, with no inventory needed.
        if f.buy.state == OrderState::Filled && f.buy.unclaimed() > 0 && r.use_flip_order && !f.flip_failed {
            let even = break_even(f.avg_cost(), tax);
            let price = sell_market(f, p, opp, ours).unwrap_or(even).max(even);
            let amount = f.buy.unclaimed();
            if amount as f64 * price <= MAX_SELL_OFFER_COINS {
                out.push(Action::FlipOrder {
                    flip_id: fid.clone(),
                    order_id: f.buy.id.clone(),
                    sell_order_id: format!("{}-s{}", fid, f.sells.len() + 1),
                    product_id: pid,
                    price,
                    amount,
                });
                f.buy.pending = true;
                return true;
            }
        }
        // Buying is over: nothing bought ends it; otherwise sell (claiming what is left, a bit at a time if need be).
        if f.bought_items == 0 {
            let reason = if f.stop_buying { "cancelled by operator" } else { "nothing bought" };
            finish(f, reason, now);
            return true;
        }
        f.state = FlipState::Selling;
        manage(f, p, opp, ours, r, tax, free_slots, buy_left, sell_left, now, out);
        return true;
    }
    if f.state != FlipState::Selling {
        return false;
    }

    // Selling
    if f.insta_pending || f.buy.pending || f.sells.iter().any(|s| s.pending) {
        return false;
    }
    if let Some(s) = f.sells.iter_mut().find(|s| s.unclaimed() > 0) {
        claim(&fid, &pid, s, out);
        return true;
    }
    // Items still in the buy order: claim them once the inventory is empty of this flip's items (a claim fills the
    // inventory; what didn't fit is claimed after those are listed).
    if f.held == 0 && f.buy.unclaimed() > 0 && now >= f.claim_wait_until && free_slots.is_none_or(|free| free > 0) {
        claim(&fid, &pid, &mut f.buy, out);
        return true;
    }
    let cost = f.avg_cost();
    let floor_stop = stop_price(cost, r.stop_loss_pct, tax);
    let live: Vec<usize> = (0..f.sells.len()).filter(|i| f.sells[*i].state == OrderState::Open).collect();
    // Our own offers don't count as competition, but this flip's do when it re-lists: leave them out too.
    let market = sell_market(f, p, opp, ours);
    if market.is_some_and(|m| m < floor_stop) {
        f.stop_loss = true;
    }
    if f.stop_loss {
        if let Some(&i) = live.first() {
            let s = &mut f.sells[i];
            out.push(Action::Cancel { flip_id: fid, order_id: s.id.clone(), product_id: pid, side: Side::Sell });
            s.pending = true;
            return true;
        }
        if f.held > 0 && now >= f.sell_wait_until {
            if p.is_some_and(|p| !p.bids.is_empty()) {
                out.push(Action::InstaSell { flip_id: fid, product_id: pid, amount: f.held });
                f.insta_pending = true;
                return true;
            }
            return false; // nobody is buying right now; try again next update
        }
    } else {
        if tend_sells(f, p, opp, ours, r, tax, free_slots, sell_left, now, out) {
            return true;
        }
        if !live.is_empty() {
            return false;
        }
    }
    if f.held == 0 && f.buy.unclaimed() == 0 && f.sells.iter().all(|s| !s.live() && s.unclaimed() == 0) {
        let reason = if f.stop_loss { "stop-loss" } else { "sold" };
        finish(f, reason, now);
        return true;
    }
    false
}

/// Inventory slots `items` take up.
pub fn slots_for(items: i64) -> i64 {
    (items.max(0) + STACK - 1) / STACK
}

/// The sell side of a flip: re-list undercut sell offers, and list items held in the inventory, while the daily cap
/// has room (`day_left`; Hypixel refuses an offer past its limit, and a re-list's cancel would leave the items in the
/// inventory). True when it acted.
#[allow(clippy::too_many_arguments)]
fn tend_sells(
    f: &mut Flip,
    p: Option<&Product>,
    opp: Option<&Opportunity>,
    ours: &[(Side, f64, i64)],
    r: &RiskConfig,
    tax: BazaarFlipper,
    free_slots: Option<i64>,
    day_left: f64,
    now: i64,
    out: &mut Vec<Action>,
) -> bool {
    let (fid, pid) = (f.id.clone(), f.product_id.clone());
    let interval = (r.reprice_interval_seconds * 1000.0) as i64;
    // No cap on re-lists (`max_reprices` is for re-bids): a sell offer that stops following the market sits above it
    // and holds its coins and slot. The daily cap (checked below) is what bounds them.
    let may_reprice = |o: &Order| now - o.priced_at >= interval;
    // Re-pricing a sell offer cancels it first, which puts its unsold items back in the inventory: with no room for
    // them they go to the stash, and the new offer (which lists what is in the inventory) cannot be placed.
    let fits = |o: &Order| free_slots.is_none_or(|free| slots_for(o.remaining()) <= free);
    let cost = f.avg_cost();
    let floor_even = break_even(cost, tax);
    let floor_stop = stop_price(cost, r.stop_loss_pct, tax);
    let live: Vec<usize> = (0..f.sells.len()).filter(|i| f.sells[*i].state == OrderState::Open).collect();
    let market = sell_market(f, p, opp, ours);
    for &i in &live {
        let s = &mut f.sells[i];
        if let Some(m) = market {
            let age_h = (now - s.placed_at) as f64 / HOUR_MS;
            let floor = if age_h > r.max_sell_hours { floor_stop } else { floor_even };
            let target = m.max(floor);
            let cap_ok = daily_limit_cost(target * s.remaining() as f64) <= day_left;
            if target < s.price - TICK / 2.0 && may_reprice(s) && fits(s) && cap_ok {
                out.push(Action::Reprice { flip_id: fid, order_id: s.id.clone(), product_id: pid, side: Side::Sell, price: target });
                s.pending = true;
                return true;
            }
        }
    }
    // Items in the inventory: list them (a second offer may sit beside the first while it sells; while the flip is
    // still buying, one only, so its buy order and sell offer take two slots at most and the rest join that offer
    // when it is next re-listed).
    let most = if f.state == FlipState::Buying { 1 } else { 2 };
    if f.held > 0 && live.len() < most && now >= f.sell_wait_until {
        let price = market.unwrap_or(floor_even).max(floor_even);
        let mut amount = f.held.min((MAX_SELL_OFFER_COINS.min(day_left) / price).floor() as i64);
        if f.list_cap > 0 {
            amount = amount.min(f.list_cap);
            f.list_cap = 0;
        }
        if amount < 1 {
            return false;
        }
        let order = Order::new(format!("{}-s{}", fid, f.sells.len() + 1), Side::Sell, price, amount, now);
        out.push(Action::Place { flip_id: fid, order_id: order.id.clone(), product_id: pid, side: Side::Sell, price, amount });
        f.held -= amount;
        f.sells.push(order);
        return true;
    }
    false
}

/// Test helpers shared with the live exchange's tests.
/// A sell offer or instant sell was refused: wait before the next try, and after the third in a row stop trying
/// until the player presses Start. Returns the message when it gives up.
/// "a sell offer lists all 1408 in your inventory, but the order is for 2454": Some(1408) when fewer than asked
/// (but some) are in the inventory.
fn inventory_short(reason: &str) -> Option<i64> {
    let rest = reason.split("lists all ").nth(1)?;
    let have: i64 = rest.split(' ').next()?.replace(',', "").parse().ok()?;
    let want: i64 = rest.split("order is for ").nth(1)?.split(|c: char| !c.is_ascii_digit()).next()?.parse().ok()?;
    (have > 0 && have < want).then_some(have)
}

fn sell_refused(f: &mut Flip, now: i64, reason: &str) -> Option<String> {
    f.sell_refusals += 1;
    match SELL_RETRY_MS.get(f.sell_refusals as usize - 1) {
        Some(wait) => {
            f.sell_wait_until = now + wait;
            None
        }
        None => {
            f.sell_wait_until = i64::MAX;
            Some(format!(
                "Gave up selling {} {} after {} refusals in a row ({}). Check the items are in your inventory, then press Start to try again",
                f.held, f.product_id, f.sell_refusals, reason
            ))
        }
    }
}

#[cfg(test)]
pub mod tests_support {
    use super::*;

    pub fn opp(id: &str, buy_at: f64, sell_at: f64) -> Opportunity {
        let tax = BazaarFlipper::None;
        let net = tax.net_per_item(buy_at, sell_at);
        Opportunity {
            product_id: id.into(),
            best_bid: buy_at - TICK,
            best_ask: sell_at + TICK,
            buy_at,
            sell_at,
            net_per_item: net,
            margin: net / buy_at,
            insta_sells_per_hour: 1000.0,
            insta_buys_per_hour: 1000.0,
            bid_competitors: 0,
            ask_competitors: 0,
            bid_churn_per_hour: 0.0,
            ask_churn_per_hour: 0.0,
            bid_share: 1.0,
            ask_share: 1.0,
            bid_queue_ahead: 0,
            ask_queue_ahead: 0,
            quantity: 1000,
            capital: buy_at * 1000.0,
            buy_hours: 1.0,
            sell_hours: 1.0,
            cycle_hours: 2.0,
            profit_per_cycle: net * 1000.0,
            profit_per_hour: net * 500.0,
            profit_per_coin_hour: 0.01,
            confidence: 1.0,
            risk: 0.0,
            score: 1.0,
            eligible: true,
            rejected: vec![],
            flags: vec![],
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::market::model::Level;
    use std::sync::Arc;

    const ID: &str = "ENCHANTED_DIAMOND";

    fn product(bid: f64, ask: f64) -> Product {
        Product {
            id: ID.into(),
            bids: vec![Level { amount: 5000, price: bid, orders: 3 }],
            asks: vec![Level { amount: 5000, price: ask, orders: 3 }],
            insta_sells_week: 168_000,
            insta_buys_week: 168_000,
            ..Default::default()
        }
    }

    fn snap(bid: f64, ask: f64) -> Snapshot {
        let mut products = HashMap::new();
        products.insert(ID.to_string(), Arc::new(product(bid, ask)));
        Snapshot { last_updated: 1, fetched_at: 1, products }
    }

    fn opp(buy_at: f64, sell_at: f64) -> Opportunity {
        tests_support::opp(ID, buy_at, sell_at)
    }

    fn running() -> Manager {
        let mut m = Manager::new(Control::default(), RiskConfig { min_order_coins: 0.0, ..RiskConfig::default() }, BazaarFlipper::None);
        m.set_mode(RunMode::Running).unwrap();
        m
    }

    /// Answers every action the way a perfect exchange would, without fills.
    fn ack(m: &mut Manager, actions: &[Action], now: i64) {
        for a in actions {
            let ev = match a.clone() {
                Action::Place { flip_id, order_id, .. } => Event::Placed { flip_id, order_id },
                Action::Reprice { flip_id, order_id, price, .. } => Event::Repriced { flip_id, order_id, price },
                Action::Cancel { flip_id, order_id, .. } => Event::Cancelled { flip_id, order_id },
                Action::Claim { flip_id, order_id, .. } => {
                    let amount = m.flip(&flip_id).unwrap().clone().order_mut(&order_id).unwrap().unclaimed();
                    Event::Claimed { flip_id, order_id, amount }
                }
                Action::FlipOrder { flip_id, order_id, sell_order_id, price, .. } => Event::Flipped { flip_id, order_id, sell_order_id, price },
                Action::InstaSell { flip_id, amount, .. } => Event::InstaSold { flip_id, amount, coins: amount as f64 * 90.0 },
            };
            m.on_event(ev, now);
        }
    }

    fn only_flip(m: &Manager) -> Flip {
        m.open_flips().next().cloned().expect("one open flip")
    }

    #[test]
    fn full_cycle_buy_flip_order_sell_claim_profit() {
        let mut m = running();
        m.risk.max_per_product = 1; // one batch, for exact accounting
        let s = snap(100.0, 120.0);
        let o = [opp(100.1, 119.9)];
        let a = m.tick(0, &s, &o, 1e9);
        assert_eq!(a.len(), 1);
        let Action::Place { side: Side::Buy, price, amount, .. } = &a[0] else { panic!("{:?}", a) };
        assert_eq!((*price, *amount), (100.1, 1000));
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 1000 }, 10);
        // Filled: Flip Order lists the items without claiming them.
        let a = m.tick(20, &s, &o, 1e9);
        let Action::FlipOrder { price, amount, .. } = &a[0] else { panic!("{:?}", a) };
        assert_eq!((*price, *amount), (119.9, 1000));
        ack(&mut m, &a, 20);
        let f = only_flip(&m);
        assert_eq!((f.state, f.held, f.buy.unclaimed(), f.sells[0].state), (FlipState::Selling, 0, 0, OrderState::Open));
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.sells[0].id.clone(), amount: 1000 }, 50);
        let a = m.tick(60, &s, &o, 1e9);
        assert!(matches!(a[0], Action::Claim { side: Side::Sell, .. }));
        ack(&mut m, &a, 60);
        let first = only_flip(&m).id;
        m.tick(80, &s, &[], 1e9);
        assert_eq!(m.open_flips().count(), 0);
        let done = m.flip(&first).unwrap();
        let expected = 1000.0 * (119.9 * (1.0 - 0.0125) - 100.1);
        assert!((done.realized() - expected).abs() < 1e-6, "{} vs {}", done.realized(), expected);
        assert_eq!(done.close_reason.as_deref(), Some("sold"));
        assert_eq!(m.notices_since(0).last().unwrap().kind, "sold");
    }

    #[test]
    fn caps_limit_the_order_and_slots_limit_new_flips() {
        let mut m = running();
        m.risk.per_item_cap = 50_000.0;
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        let Action::Place { amount, .. } = &a[0] else { panic!() };
        assert_eq!(*amount, 499); // 50,000 / 100.1
                                  // Purse too small for even one item: nothing.
        let mut m = running();
        assert!(m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 50.0).is_empty());
        // No slots: nothing.
        let mut m = running();
        m.risk.max_open_orders = 1;
        let mut o2 = opp(100.1, 119.9);
        o2.product_id = "OTHER".into();
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9), o2], 1e9);
        assert_eq!(a.len(), 1);
    }

    #[test]
    fn entry_rules() {
        let r = RiskConfig::default();
        let o = opp(100.1, 119.9);
        assert!(entry_check(&o, &r, Position::default(), None, 0).is_ok());
        assert_eq!(entry_check(&o, &r, Position { batches: 1, buying: true, committed: 0.0 }, None, 0).unwrap_err(), "already buying it");
        let essence = crate::orders::manager::tests_support::opp("ESSENCE_FOREST", 141.9, 195.2);
        assert!(entry_check(&essence, &r, Position::default(), None, 0).unwrap_err().contains("essence"));
        let bl = RiskConfig { blacklist: vec![ID.into()], ..r.clone() };
        assert_eq!(entry_check(&o, &bl, Position::default(), None, 0).unwrap_err(), "blacklisted");
        let wl = RiskConfig { whitelist: vec!["OTHER".into()], ..r.clone() };
        assert_eq!(entry_check(&o, &wl, Position::default(), None, 0).unwrap_err(), "not on the whitelist");
        assert!(entry_check(&o, &r, Position::default(), Some(120_000), 0).unwrap_err().contains("cooling down for 2"));
        let thin = Opportunity { margin: 0.005, ..o.clone() };
        assert!(entry_check(&thin, &r, Position::default(), None, 0).unwrap_err().starts_with("margin"));
        let risky = Opportunity { risk: 0.5, ..o };
        assert!(entry_check(&risky, &r, Position::default(), None, 0).unwrap_err().starts_with("risk"));
    }

    #[test]
    fn outbid_buy_order_is_repriced_only_while_the_margin_holds() {
        let mut m = running();
        let s = snap(100.0, 120.0);
        let a = m.tick(0, &s, &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        // Someone bids 100.5: the real top is now 100.5, so we go to 100.6. Not before the interval.
        assert!(m.tick(10_000, &s, &[opp(100.6, 119.9)], 1e9).is_empty());
        let a = m.tick(20_000, &s, &[opp(100.6, 119.9)], 1e9);
        assert!(matches!(a[0], Action::Reprice { price, .. } if price == 100.6), "{:?}", a);
        ack(&mut m, &a, 20_000);
        // A bid war to 117.5 leaves under 2% margin: we stay put.
        assert!(m.tick(60_000, &s, &[opp(117.5, 119.9)], 1e9).is_empty());
    }

    #[test]
    fn undercut_sell_offer_follows_down_to_break_even_then_stop_loss_sells_at_market() {
        let mut m = running();
        let s = snap(100.0, 120.0);
        let a = m.tick(0, &s, &[opp(100.0, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 1000 }, 1);
        for t in [2, 3] {
            let a = m.tick(t, &s, &[opp(100.0, 119.9)], 1e9);
            ack(&mut m, &a, t);
        }
        assert_eq!(only_flip(&m).sells[0].price, 119.9);
        // Undercut to 110: follow.
        let a = m.tick(30_000, &s, &[opp(100.0, 110.0)], 1e9);
        assert!(matches!(a[0], Action::Reprice { price, .. } if price == 110.0));
        ack(&mut m, &a, 30_000);
        // Undercut below break-even (101.3): stop at break-even.
        let a = m.tick(60_000, &s, &[opp(95.0, 100.0)], 1e9);
        assert!(matches!(a[0], Action::Reprice { price, .. } if price == 101.3), "{:?}", a);
        ack(&mut m, &a, 60_000);
        // The market falls past the stop-loss (89.0 for 10%): cancel, then sell instantly.
        let a = m.tick(90_000, &s, &[opp(80.0, 85.0)], 1e9);
        assert!(matches!(a[0], Action::Cancel { side: Side::Sell, .. }));
        ack(&mut m, &a, 90_000);
        let a = m.tick(90_001, &s, &[opp(80.0, 85.0)], 1e9);
        assert!(matches!(a[0], Action::InstaSell { amount: 1000, .. }), "{:?}", a);
        ack(&mut m, &a, 90_001);
        m.tick(90_002, &s, &[], 1e9);
        let done = m.recent_closed().next().unwrap();
        assert_eq!(done.close_reason.as_deref(), Some("stop-loss"));
        assert!((done.realized() - (90.0 - 100.0) * 1000.0).abs() < 1e-6);
        // A loss puts the product on the long cooldown.
        assert!(m.tick(90_003, &s, &[opp(100.0, 119.9)], 1e9).is_empty());
    }

    #[test]
    fn stale_buy_order_with_nothing_bought_closes() {
        let mut m = running();
        let s = snap(100.0, 120.0);
        let a = m.tick(0, &s, &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let later = 7 * 3_600_000;
        let a = m.tick(later, &s, &[], 1e9);
        assert!(matches!(a[0], Action::Cancel { side: Side::Buy, .. }));
        ack(&mut m, &a, later);
        m.tick(later + 1, &s, &[], 1e9);
        assert_eq!(m.open_flips().count(), 0);
        assert_eq!(m.recent_closed().next().unwrap().close_reason.as_deref(), Some("nothing bought"));
    }

    #[test]
    fn kill_switch_cancels_everything_and_blocks_until_reset() {
        let mut m = running();
        let s = snap(100.0, 120.0);
        let a = m.tick(0, &s, &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 10 }, 1);
        m.kill("test".into(), 2);
        assert_eq!(m.set_mode(RunMode::Running).unwrap_err(), "the kill switch is on: reset it first");
        let a = m.tick(3, &s, &[opp(100.1, 119.9)], 1e9);
        assert_eq!(a.len(), 1);
        assert!(matches!(a[0], Action::Cancel { side: Side::Buy, .. }));
        ack(&mut m, &a, 3);
        let a = m.tick(4, &s, &[opp(100.1, 119.9)], 1e9);
        assert!(matches!(a[0], Action::Claim { side: Side::Buy, .. }));
        ack(&mut m, &a, 4);
        assert!(m.tick(5, &s, &[opp(100.1, 119.9)], 1e9).is_empty());
        // Reset: stopped until started; once running, the 10 bought items are sold.
        m.reset_kill();
        assert!(m.tick(6, &s, &[opp(100.1, 119.9)], 1e9).is_empty());
        m.set_mode(RunMode::Running).unwrap();
        let a = m.tick(7, &s, &[opp(100.1, 119.9)], 1e9);
        assert!(a.iter().any(|a| matches!(a, Action::Place { side: Side::Sell, amount: 10, .. })), "{:?}", a);
    }

    #[test]
    fn paused_manages_open_flips_but_opens_none() {
        let mut m = running();
        m.set_mode(RunMode::Paused).unwrap();
        assert!(m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9).is_empty());
    }

    #[test]
    fn rejected_buy_closes_the_flip() {
        let mut m = running();
        let s = snap(100.0, 120.0);
        let a = m.tick(0, &s, &[opp(100.1, 119.9)], 1e9);
        let Action::Place { flip_id, order_id, .. } = a[0].clone() else { panic!() };
        m.on_event(Event::Rejected { flip_id, order_id, reason: "not enough coins".into() }, 1);
        m.tick(2, &s, &[], 1e9);
        assert_eq!(m.open_flips().count(), 0);
        assert!(m.notices_since(0).iter().any(|n| n.kind == "rejected"));
    }

    #[test]
    fn price_floors() {
        assert_eq!(break_even(100.0, BazaarFlipper::None), 101.3);
        assert_eq!(stop_price(100.0, 0.1, BazaarFlipper::None), 91.2);
        assert_eq!(ceil_tick(101.0), 101.0);
    }

    fn book(bids: Vec<Level>, asks: Vec<Level>) -> Snapshot {
        let mut products = HashMap::new();
        products.insert(
            ID.to_string(),
            Arc::new(Product { id: ID.into(), bids, asks, insta_sells_week: 168_000, insta_buys_week: 168_000, ..Default::default() }),
        );
        Snapshot { last_updated: 1, fetched_at: 1, products }
    }

    fn lvl(price: f64, amount: i64, orders: i32) -> Level {
        Level { amount, price, orders }
    }

    #[test]
    fn live_orders_never_outbid_or_undercut_themselves() {
        let mut m = Manager::new(
            Control { dry_run: false, ..Control::default() },
            RiskConfig { min_order_coins: 0.0, ..RiskConfig::default() },
            BazaarFlipper::None,
        );
        m.set_mode(RunMode::Running).unwrap();
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        assert!(!only_flip(&m).paper);
        // The API now shows our 1000 at 100.1 on top: the scorer would say "buy at 100.2", but that is us.
        let ours = book(vec![lvl(100.1, 1000, 1), lvl(100.0, 5000, 3)], vec![lvl(120.0, 5000, 3)]);
        let a = m.tick(60_000, &ours, &[opp(100.2, 119.9)], 1e9);
        assert!(a.is_empty(), "repriced against itself: {:?}", a);
        // Someone else goes to 100.4: one tick over them.
        let beaten = book(vec![lvl(100.4, 50, 1), lvl(100.1, 1000, 1)], vec![lvl(120.0, 5000, 3)]);
        let a = m.tick(120_000, &beaten, &[opp(100.5, 119.9)], 1e9);
        let Action::Reprice { price, .. } = &a[0] else { panic!("{:?}", a) };
        assert!((price - 100.5).abs() < 1e-9);

        // Selling: our offer alone at the bottom is not "undercut".
        let mut m = Manager::new(
            Control { dry_run: false, ..Control::default() },
            RiskConfig { min_order_coins: 0.0, ..RiskConfig::default() },
            BazaarFlipper::None,
        );
        m.set_mode(RunMode::Running).unwrap();
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 1000 }, 1);
        for t in [2, 3] {
            let a = m.tick(t, &snap(100.0, 120.0), &[], 1e9);
            ack(&mut m, &a, t);
        }
        let f = only_flip(&m);
        let s = f.sells.last().unwrap().clone();
        let ours = book(vec![lvl(100.0, 5000, 3)], vec![lvl(s.price, s.amount, 1), lvl(121.0, 500, 2)]);
        let a = m.tick(120_000, &ours, &[], 1e9);
        assert!(a.is_empty(), "undercut itself: {:?}", a);
    }

    #[test]
    fn without_flip_order_items_are_claimed_and_listed() {
        let mut m = running();
        m.risk.use_flip_order = false;
        let s = snap(100.0, 120.0);
        let o = [opp(100.1, 119.9)];
        let a = m.tick(0, &s, &o, 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 1000 }, 10);
        let a = m.tick(20, &s, &o, 1e9);
        assert!(matches!(a[0], Action::Claim { side: Side::Buy, .. }), "{:?}", a);
        ack(&mut m, &a, 20);
        let a = m.tick(40, &s, &o, 1e9);
        let Action::Place { side: Side::Sell, price, amount, .. } = &a[0] else { panic!("{:?}", a) };
        assert_eq!((*price, *amount), (119.9, 1000));
    }

    #[test]
    fn a_refused_sell_offer_backs_off_then_gives_up_until_start() {
        let mut m = running();
        m.risk.use_flip_order = false;
        let s = snap(100.0, 120.0);
        let o = [opp(100.1, 119.9)];
        let a = m.tick(0, &s, &o, 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 1000 }, 10);
        let a = m.tick(20, &s, &o, 1e9);
        ack(&mut m, &a, 20);
        let fid = f.id.clone();
        let sells = |a: &[Action]| a.iter().filter(|x| matches!(x, Action::Place { side: Side::Sell, .. })).count();
        let refuse = |m: &mut Manager, a: &[Action], now: i64| {
            for x in a {
                if let Action::Place { side: Side::Sell, order_id, .. } = x {
                    m.on_event(Event::Rejected { flip_id: fid.clone(), order_id: order_id.clone(), reason: "0 in your inventory".into() }, now);
                }
            }
        };
        // First try, refused: nothing again for a minute.
        let a = m.tick(40, &s, &o, 1e9);
        assert_eq!(sells(&a), 1, "{:?}", a);
        refuse(&mut m, &a, 41);
        assert_eq!(sells(&m.tick(1_000, &s, &o, 1e9)), 0);
        // Second try after the minute, refused: five minutes.
        let a = m.tick(61_100, &s, &o, 1e9);
        assert_eq!(sells(&a), 1, "{:?}", a);
        refuse(&mut m, &a, 61_100);
        assert_eq!(sells(&m.tick(200_000, &s, &o, 1e9)), 0);
        // Third refusal: gives up and says so.
        let a = m.tick(362_000, &s, &o, 1e9);
        assert_eq!(sells(&a), 1, "{:?}", a);
        refuse(&mut m, &a, 362_000);
        assert!(only_flip(&m).sell_stuck());
        assert!(m.notices_since(0).iter().any(|n| n.message.contains("Gave up selling")));
        assert_eq!(sells(&m.tick(10_000_000, &s, &o, 1e9)), 0);
        // Start tries again.
        m.set_mode(RunMode::Running).unwrap();
        assert_eq!(sells(&m.tick(10_000_100, &s, &o, 1e9)), 1);
    }

    #[test]
    fn a_refused_flip_order_falls_back_to_claiming() {
        let mut m = running();
        let s = snap(100.0, 120.0);
        let o = [opp(100.1, 119.9)];
        let a = m.tick(0, &s, &o, 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 1000 }, 10);
        let a = m.tick(20, &s, &o, 1e9);
        assert!(matches!(a[0], Action::FlipOrder { .. }));
        m.on_event(Event::Rejected { flip_id: f.id.clone(), order_id: f.buy.id.clone(), reason: "can't be flipped".into() }, 21);
        let a = m.tick(40, &s, &o, 1e9);
        assert!(matches!(a[0], Action::Claim { side: Side::Buy, .. }), "{:?}", a);
    }

    #[test]
    fn a_partial_claim_waits_when_the_inventory_is_full() {
        let mut m = running();
        let s = snap(100.0, 120.0);
        let o = [opp(100.1, 119.9)];
        let a = m.tick(0, &s, &o, 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 400 }, 10);
        m.cancel_flip(&f.id).unwrap();
        let a = m.tick(20, &s, &o, 1e9);
        ack(&mut m, &a, 20); // cancelled: 400 bought, not claimed
                             // The claim brings nothing: inventory full. No claim again for a minute.
        let a = m.tick(40, &s, &o, 1e9);
        assert!(matches!(a[0], Action::Claim { side: Side::Buy, .. }), "{:?}", a);
        m.on_event(Event::Claimed { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 0 }, 41);
        assert!(m.tick(60, &s, &o, 1e9).iter().all(|a| !matches!(a, Action::Claim { .. })));
        let a = m.tick(41 + CLAIM_RETRY_MS, &s, &o, 1e9);
        assert!(matches!(a[0], Action::Claim { side: Side::Buy, .. }), "{:?}", a);
        // 250 fit: they are listed, then the other 150 are claimed.
        m.on_event(Event::Claimed { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 250 }, 41 + CLAIM_RETRY_MS);
        let a = m.tick(100 + CLAIM_RETRY_MS, &s, &o, 1e9);
        let Action::Place { side: Side::Sell, amount, .. } = &a[0] else { panic!("{:?}", a) };
        assert_eq!(*amount, 250);
        ack(&mut m, &a, 100 + CLAIM_RETRY_MS);
        let a = m.tick(120 + CLAIM_RETRY_MS, &s, &o, 1e9);
        assert!(matches!(a[0], Action::Claim { side: Side::Buy, .. }), "{:?}", a);
    }

    fn live_running() -> Manager {
        let mut m = running();
        m.control.dry_run = false;
        m
    }

    #[test]
    fn items_a_rebid_claims_are_listed_while_the_buy_order_keeps_buying() {
        let mut m = live_running();
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 300 }, 10);
        // Outbid: the re-bid cancels the part-filled order, and Hypixel claims its 300 into the inventory.
        let outbid = snap(101.0, 120.0);
        let a = m.tick(30_000, &outbid, &[opp(101.1, 119.9)], 1e9);
        let Action::Reprice { price, .. } = &a[0] else { panic!("{:?}", a) };
        m.on_event(Event::Claimed { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 300 }, 30_001);
        m.on_event(Event::Repriced { flip_id: f.id.clone(), order_id: f.buy.id.clone(), price: *price }, 30_001);
        assert_eq!(only_flip(&m).held, 300);
        // Next update: those 300 go up for sale at once, while the buy order is still buying.
        let a = m.tick(31_000, &outbid, &[opp(101.1, 119.9)], 1e9);
        let Action::Place { side: Side::Sell, amount, .. } = &a[0] else { panic!("{:?}", a) };
        assert_eq!(*amount, 300);
        let g = only_flip(&m);
        assert_eq!((g.state, g.held), (FlipState::Buying, 0));
    }

    #[test]
    fn a_rebid_waits_while_its_claim_would_not_fit_in_the_inventory() {
        let mut m = live_running();
        m.free_slots = Some(2);
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        // 300 bought = 5 stacks to claim, 2 slots free.
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 300 }, 10);
        let outbid = snap(101.0, 120.0);
        let a = m.tick(30_000, &outbid, &[opp(101.1, 119.9)], 1e9);
        assert!(a.iter().all(|a| !matches!(a, Action::Reprice { .. })), "{:?}", a);
        assert!(only_flip(&m).room_wait);
        assert!(m.notices_since(0).iter().any(|n| n.message.contains("Holding the re-bid")));
        // Room again: the re-bid goes ahead.
        m.free_slots = Some(10);
        let a = m.tick(31_000, &outbid, &[opp(101.1, 119.9)], 1e9);
        assert!(matches!(a[0], Action::Reprice { side: Side::Buy, .. }), "{:?}", a);
        assert!(!only_flip(&m).room_wait);
    }

    #[test]
    fn clearing_closes_every_open_flip_only_while_stopped() {
        let mut m = live_running();
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        assert_eq!(m.open_flips().count(), 1);
        assert!(m.clear_open(1).is_err());
        m.set_mode(RunMode::Stopped).unwrap();
        let cleared = m.clear_open(2).unwrap();
        assert_eq!(cleared.len(), 1);
        assert_eq!(m.open_flips().count(), 0);
        let done = m.recent_closed().next().unwrap();
        assert_eq!(done.state, FlipState::Done);
        assert!(done.close_reason.as_deref().unwrap().starts_with("cleared"));
    }

    #[test]
    fn a_sell_offer_is_not_repriced_while_its_items_would_not_fit_back() {
        let mut m = live_running();
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: f.buy.amount }, 10);
        let a = m.tick(20, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 20);
        assert_eq!(only_flip(&m).state, FlipState::Selling, "{:?}", a);
        // Undercut, with a full inventory: the offer stays.
        m.free_slots = Some(0);
        let a = m.tick(200_000, &snap(100.0, 115.0), &[opp(100.1, 114.9)], 1e9);
        assert!(!a.iter().any(|x| matches!(x, Action::Reprice { side: Side::Sell, .. })), "{:?}", a);
        // Room again: re-priced.
        m.free_slots = Some(30);
        let a = m.tick(260_000, &snap(100.0, 115.0), &[opp(100.1, 114.9)], 1e9);
        assert!(a.iter().any(|x| matches!(x, Action::Reprice { side: Side::Sell, .. })), "{:?}", a);
    }

    #[test]
    fn sell_offers_keep_following_the_market_past_the_re_bid_cap() {
        let mut m = live_running();
        m.risk.max_reprices = 2;
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: f.buy.amount }, 10);
        let a = m.tick(20, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 20);
        assert_eq!(only_flip(&m).state, FlipState::Selling, "{:?}", a);
        // Undercut five times, each past the reprice interval: re-listed every time, cap of 2 or not.
        let mut relists = 0;
        for i in 1..=5 {
            let now = i * 200_000;
            let ask = 120.0 - i as f64;
            let a = m.tick(now, &snap(100.0, ask), &[opp(100.1, ask - 0.1)], 1e9);
            if a.iter().any(|x| matches!(x, Action::Reprice { side: Side::Sell, .. })) {
                relists += 1;
            }
            ack(&mut m, &a, now);
        }
        assert_eq!(relists, 5);
    }

    /// A live flip bought and listed (by Flip Order, which the daily limit doesn't count), ready to be undercut.
    fn live_selling() -> Manager {
        let mut m = live_running();
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: f.buy.amount }, 10);
        let a = m.tick(20, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 20);
        assert_eq!(only_flip(&m).state, FlipState::Selling, "{:?}", a);
        m
    }

    #[test]
    fn re_lists_count_against_the_daily_cap() {
        let mut m = live_selling();
        let before = m.placed().1;
        let a = m.tick(200_000, &snap(100.0, 115.0), &[opp(100.1, 114.9)], 1e9);
        let Some(Action::Reprice { side: Side::Sell, price, .. }) = a.iter().find(|x| matches!(x, Action::Reprice { side: Side::Sell, .. })) else {
            panic!("{:?}", a)
        };
        let left = only_flip(&m).sells.iter().find(|s| s.live()).unwrap().remaining() as f64;
        assert!((m.placed().1 - before - price * left).abs() < 1e-6, "{} → {}", before, m.placed().1);
    }

    #[test]
    fn buying_stops_at_the_sell_reserve_and_selling_goes_on() {
        let mut m = live_selling();
        let cap = m.risk.daily_buy_cap;
        m.set_placed(0, cap * (1.0 - m.risk.sell_reserve_share) + 1.0);
        let a = m.tick(200_000, &snap(100.0, 115.0), &[opp(100.1, 114.9), Opportunity { product_id: "OTHER".into(), ..opp(100.1, 114.9) }], 1e9);
        assert!(a.iter().any(|x| matches!(x, Action::Reprice { side: Side::Sell, .. })), "{:?}", a);
        assert!(!a.iter().any(|x| matches!(x, Action::Place { side: Side::Buy, .. })), "{:?}", a);
    }

    #[test]
    fn no_re_list_without_room_in_the_daily_cap() {
        let mut m = live_selling();
        m.set_placed(0, m.risk.daily_buy_cap - 1_000.0);
        let a = m.tick(200_000, &snap(100.0, 115.0), &[opp(100.1, 114.9)], 1e9);
        assert!(!a.iter().any(|x| matches!(x, Action::Reprice { side: Side::Sell, .. })), "{:?}", a);
    }

    #[test]
    fn sell_only_liquidates_and_the_next_day_buys_again() {
        let mut m = live_selling();
        let cap = m.risk.daily_buy_cap;
        m.set_placed(0, cap * (1.0 - m.risk.sell_reserve_share));
        let a = m.tick(200_000, &snap(100.0, 115.0), &[opp(100.1, 114.9)], 1e9);
        assert_eq!(m.control.mode, RunMode::Liquidating, "{:?}", a);
        assert!(m.buying_done());
        // Liquidating still re-lists what it holds (the cap keeps room for that).
        assert!(a.iter().any(|x| matches!(x, Action::Reprice { side: Side::Sell, .. })), "{:?}", a);
        // The next UTC day: buying again by itself.
        m.tick(DAY_MS + 1_000, &snap(100.0, 115.0), &[opp(100.1, 114.9)], 1e9);
        assert_eq!(m.control.mode, RunMode::Running);
        assert!(!m.buying_done());
    }

    #[test]
    fn a_stop_by_hand_is_not_undone_the_next_day() {
        let mut m = live_selling();
        m.set_mode(RunMode::Stopped).unwrap();
        m.tick(DAY_MS + 1_000, &snap(100.0, 115.0), &[opp(100.1, 114.9)], 1e9);
        assert_eq!(m.control.mode, RunMode::Stopped);
    }

    #[test]
    fn a_listing_refused_for_too_few_in_the_inventory_lists_what_is_there() {
        assert_eq!(inventory_short("a sell offer lists all 1408 in your inventory, but the order is for 2454"), Some(1408));
        assert_eq!(inventory_short("a sell offer lists all 0 in your inventory, but the order is for 25"), None);
        assert_eq!(
            inventory_short("a sell offer lists all 30 in your inventory, but the order is for 25 (move the extra out of the inventory)"),
            None
        );
        let mut m = live_running();
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 10 }, 10);
        m.on_event(Event::Cancelled { flip_id: f.id.clone(), order_id: f.buy.id.clone() }, 10);
        m.on_event(Event::Claimed { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 10 }, 10);
        let a = m.tick(20, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        let Some(Action::Place { order_id, .. }) = a.iter().find(|x| matches!(x, Action::Place { side: Side::Sell, .. })) else { panic!("{:?}", a) };
        m.on_event(
            Event::Rejected {
                flip_id: f.id.clone(),
                order_id: order_id.clone(),
                reason: "a sell offer lists all 6 in your inventory, but the order is for 10".into(),
            },
            30,
        );
        let a = m.tick(40, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        assert!(a.iter().any(|x| matches!(x, Action::Place { side: Side::Sell, amount: 6, .. })), "{:?}", a);
        assert_eq!((only_flip(&m).held, only_flip(&m).sell_refusals), (4, 0));
    }

    #[test]
    fn two_batches_of_one_product_holding_items_are_merged_to_list_together() {
        let mut m = live_running();
        m.risk.max_per_product = 2;
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let first = only_flip(&m);
        // A second batch of the same product, opened later.
        let mut second = first.clone();
        second.id = "F-second".into();
        second.opened_at = 5;
        for (f, n) in [(first.clone(), 25), (second, 63)] {
            let mut f = f;
            f.buy.state = OrderState::Cancelled;
            f.buy.filled = n;
            f.buy.claimed = n;
            f.bought_items = n;
            f.bought_coins = n as f64 * 100.0;
            f.held = n;
            f.sell_wait_until = i64::MAX;
            m.flips.insert(f.id.clone(), f);
        }
        let a = m.tick(10, &snap(100.0, 120.0), &[], 1e9);
        let open: Vec<_> = m.open_flips().collect();
        assert_eq!(open.len(), 1, "{:?}", open);
        assert_eq!((open[0].id.as_str(), open[0].bought_items), (first.id.as_str(), 88));
        // ...and listed together, as one offer for all 88.
        assert!(a.iter().any(|x| matches!(x, Action::Place { side: Side::Sell, amount: 88, .. })), "{:?}", a);
    }

    #[test]
    fn liquidating_cancels_buying_sells_what_was_bought_and_stops_when_empty() {
        let mut m = live_running();
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 10 }, 10);
        m.set_mode(RunMode::Liquidating).unwrap();
        // Nothing new opens, and what is left of the buy order is cancelled.
        let a = m.tick(20, &snap(100.0, 120.0), &[opp(100.1, 119.9), tests_support::opp("OTHER", 100.1, 119.9)], 1e9);
        assert!(a.iter().all(|x| !matches!(x, Action::Place { side: Side::Buy, .. })), "{:?}", a);
        assert!(a.iter().any(|x| matches!(x, Action::Cancel { side: Side::Buy, .. })), "{:?}", a);
        m.on_event(Event::Cancelled { flip_id: f.id.clone(), order_id: f.buy.id.clone() }, 30);
        m.on_event(Event::Claimed { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 10 }, 30);
        // The 10 bought are listed above break-even, not dumped.
        let a = m.tick(40, &snap(100.0, 120.0), &[], 1e9);
        let Some(Action::Place { order_id, price, .. }) = a.iter().find(|x| matches!(x, Action::Place { side: Side::Sell, .. })).cloned() else {
            panic!("{:?}", a)
        };
        assert!(price > 100.0, "{}", price);
        m.on_event(Event::Placed { flip_id: f.id.clone(), order_id: order_id.clone() }, 50);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: order_id.clone(), amount: 10 }, 60);
        m.on_event(Event::Claimed { flip_id: f.id.clone(), order_id, amount: 10 }, 70);
        m.tick(80, &snap(100.0, 120.0), &[], 1e9);
        assert_eq!(m.open_flips().count(), 0);
        assert_eq!(m.control.mode, RunMode::Stopped);
    }

    #[test]
    fn new_flips_leave_room_for_the_sell_offer_each_will_open() {
        let mut m = live_running();
        m.risk.max_open_orders = 4;
        m.risk.max_new_per_update = 5;
        let opps = [tests_support::opp("A", 100.1, 119.9), tests_support::opp("B", 100.1, 119.9), tests_support::opp("C", 100.1, 119.9)];
        let a = m.tick(0, &snap(100.0, 120.0), &opps, 1e9);
        let buys = a.iter().filter(|x| matches!(x, Action::Place { side: Side::Buy, .. })).count();
        assert_eq!(buys, 2, "{:?}", a);
        ack(&mut m, &a, 0);
        assert_eq!((m.slots_used(), m.slots_reserved()), (2, 4));
    }

    #[test]
    fn shards_are_never_bought() {
        let r = RiskConfig::default();
        let o = tests_support::opp("SHARD_HIDEONWALL", 100.1, 119.9);
        assert!(entry_check(&o, &r, Position::default(), None, 0).unwrap_err().contains("Hunting Box"));
    }

    #[test]
    fn grown_moves_held_items_into_the_offer() {
        let mut m = live_running();
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let id = only_flip(&m).id.clone();
        let f = m.flips.get_mut(&id).unwrap();
        f.held = 30;
        let mut s = Order::new(format!("{}-s1", id), Side::Sell, 120.0, 50, 0);
        s.state = OrderState::Open;
        f.sells.push(s);
        m.on_event(Event::Grown { flip_id: id.clone(), order_id: format!("{}-s1", id), by: 40 }, 1);
        let f = only_flip(&m);
        assert_eq!((f.held, f.sells[0].amount), (0, 80));
    }

    #[test]
    fn slots_count_uncollected_orders_and_never_fall_below_manage_orders() {
        let mut m = live_running();
        m.risk.max_open_orders = 2;
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        assert_eq!(m.slots_used(), 1);
        // Manage Orders shows two (one SkyBz does not know of): no new flip, though SkyBz counts one.
        m.game_orders = Some(2);
        assert_eq!(m.slots_used(), 2);
        let a = m.tick(10, &snap(100.0, 120.0), &[tests_support::opp("OTHER", 100.1, 119.9)], 1e9);
        assert!(a.iter().all(|x| !matches!(x, Action::Place { side: Side::Buy, .. })), "{:?}", a);
        // A listing refused for want of a slot waits quietly, without counting as a refusal.
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 10 }, 20);
        m.on_event(Event::Cancelled { flip_id: f.id.clone(), order_id: f.buy.id.clone() }, 20);
        m.on_event(Event::Claimed { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 10 }, 20);
        m.game_orders = None;
        let a = m.tick(30, &snap(100.0, 120.0), &[], 1e9);
        let Some(Action::Place { order_id, .. }) = a.iter().find(|x| matches!(x, Action::Place { side: Side::Sell, .. })).cloned() else {
            panic!("{:?}", a)
        };
        m.on_event(
            Event::Rejected {
                flip_id: f.id.clone(),
                order_id,
                reason: "Hypixel said: [Bazaar] You reached your maximum of 21 Bazaar orders!".into(),
            },
            40,
        );
        let g = only_flip(&m);
        assert_eq!((g.held, g.sell_refusals), (10, 0));
        assert!(g.sell_wait_until > 40);
    }

    #[test]
    fn listing_waits_quietly_while_the_items_are_in_the_stash() {
        let mut m = live_running();
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 10 }, 10);
        m.on_event(Event::Cancelled { flip_id: f.id.clone(), order_id: f.buy.id.clone() }, 10);
        m.on_event(Event::Claimed { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 10 }, 10);
        let a = m.tick(20, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        let Some(Action::Place { order_id, .. }) = a.iter().find(|x| matches!(x, Action::Place { side: Side::Sell, .. })) else { panic!("{:?}", a) };
        m.on_event(
            Event::Rejected {
                flip_id: f.id.clone(),
                order_id: order_id.clone(),
                reason: "none in your inventory (the stash holds 300 items)".into(),
            },
            30,
        );
        let g = only_flip(&m);
        assert_eq!((g.held, g.sell_refusals), (10, 0));
        assert!(m.tick(40, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9).iter().all(|x| !matches!(x, Action::Place { side: Side::Sell, .. })));
    }

    #[test]
    fn a_flip_whose_held_items_are_gone_is_closed_as_handled_in_game() {
        let mut m = live_running();
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 30 }, 10);
        m.on_event(Event::Cancelled { flip_id: f.id.clone(), order_id: f.buy.id.clone() }, 20);
        m.on_event(Event::Claimed { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 30 }, 20);
        assert_eq!(only_flip(&m).held, 30);
        m.on_event(Event::HeldGone { flip_id: f.id.clone(), amount: 10 }, 30);
        assert_eq!(only_flip(&m).held, 20);
        m.on_event(Event::HeldGone { flip_id: f.id.clone(), amount: 20 }, 40);
        let g = m.flip(&f.id).unwrap();
        assert_eq!(g.state, FlipState::Done);
        assert_eq!(g.close_reason.as_deref(), Some("handled in game"));
    }

    #[test]
    fn stop_buying_goes_ahead_even_without_room() {
        let mut m = live_running();
        m.free_slots = Some(0);
        let a = m.tick(0, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 300 }, 10);
        m.cancel_flip(&f.id).unwrap();
        let a = m.tick(20, &snap(100.0, 120.0), &[opp(100.1, 119.9)], 1e9);
        assert!(matches!(a[0], Action::Cancel { side: Side::Buy, .. }), "{:?}", a);
    }

    #[test]
    fn a_product_keeps_buying_while_its_last_batch_sells() {
        let mut m = running();
        m.risk.max_new_per_update = 5;
        let s = snap(100.0, 120.0);
        let o = [opp(100.1, 119.9)];
        let a = m.tick(0, &s, &o, 1e9);
        assert_eq!(a.len(), 1, "one buy order per product at a time");
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 1000 }, 10);
        let a = m.tick(20, &s, &o, 1e9);
        // Flip Order for batch 1 and, in the same update, a new buy order for batch 2.
        assert!(matches!(a[0], Action::FlipOrder { .. }), "{:?}", a);
        assert!(matches!(a[1], Action::Place { side: Side::Buy, .. }), "{:?}", a);
        ack(&mut m, &a, 20);
        assert_eq!(m.open_flips().count(), 2);
        // Two batches open (the default limit): no third.
        let b2 = m.open_flips().find(|f| f.state == FlipState::Buying).unwrap().clone();
        m.on_event(Event::Filled { flip_id: b2.id.clone(), order_id: b2.buy.id.clone(), amount: b2.buy.amount }, 30);
        let a = m.tick(40, &s, &o, 1e9);
        assert!(a.iter().all(|a| !matches!(a, Action::Place { side: Side::Buy, .. })), "{:?}", a);
    }

    #[test]
    fn re_bids_have_no_cap_when_max_reprices_is_zero() {
        let mut m = running();
        m.control.dry_run = false;
        m.risk.max_reprices = 0;
        m.risk.rebid_margin_share = 0.0;
        let o = [opp(100.1, 119.9)];
        let a = m.tick(0, &snap(100.0, 120.0), &o, 1e9);
        ack(&mut m, &a, 0);
        let mut price = 100.1;
        for i in 1..=60 {
            // Someone outbids us every time.
            let now = i * 60_000;
            let a = m.tick(now, &snap(price + 0.1, 130.0), &o, 1e9);
            let Action::Reprice { price: p, .. } = &a[0] else { panic!("re-bid {} missing: {:?}", i, a) };
            price = *p;
            ack(&mut m, &a, now);
        }
        assert!(only_flip(&m).buy.reprices >= 60);
    }

    /// A live manager with one buy order of 1,000 at 100.1 placed and acknowledged at time 0.
    fn live_buying(m: &mut Manager) -> [Opportunity; 1] {
        m.control.dry_run = false;
        let o = [opp(100.1, 119.9)];
        let a = m.tick(0, &snap(100.0, 120.0), &o, 1e9);
        assert!(matches!(a[0], Action::Place { side: Side::Buy, .. }), "{:?}", a);
        ack(m, &a, 0);
        o
    }

    #[test]
    fn re_bids_count_against_the_daily_cap() {
        let mut m = running();
        let o = live_buying(&mut m);
        assert!((m.placed().1 - 100_100.0).abs() < 1e-6);
        // Outbid: the re-bid is a new order for the 1,000 left at 100.3, and Hypixel counts it again.
        let a = m.tick(60_000, &snap(100.2, 120.0), &o, 1e9);
        assert!(matches!(a[0], Action::Reprice { side: Side::Buy, price, .. } if price == 100.3), "{:?}", a);
        assert!((m.placed().1 - (100_100.0 + 100_300.0)).abs() < 1e-6, "{}", m.placed().1);
        // Only what is left is placed again.
        ack(&mut m, &a, 60_000);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 400 }, 61_000);
        let before = m.placed().1;
        let a = m.tick(120_000, &snap(100.4, 120.0), &o, 1e9);
        assert!(matches!(a[0], Action::Reprice { side: Side::Buy, price, .. } if price == 100.5), "{:?}", a);
        assert!((m.placed().1 - before - 600.0 * 100.5).abs() < 1e-6);
    }

    #[test]
    fn no_re_bid_without_room_in_the_daily_cap() {
        let mut m = running();
        m.risk.daily_buy_cap = 150_000.0;
        let o = live_buying(&mut m);
        // 49,900 left today, the re-bid needs 100,300: the order stays where it is (and keeps filling).
        let a = m.tick(60_000, &snap(100.2, 120.0), &o, 1e9);
        assert!(a.iter().all(|a| !matches!(a, Action::Reprice { .. })), "{:?}", a);
        assert!(only_flip(&m).buy.live());
    }

    #[test]
    fn re_bids_keep_a_share_of_the_opening_margin() {
        let mut m = running();
        let o = live_buying(&mut m);
        let entry = only_flip(&m).entry_margin;
        assert!((entry - o[0].margin).abs() < 1e-12, "{}", entry);
        // Outbid at 108: the margin after tax at 108.1 is 9.5%, above minMargin (2%) but under 70% of the 18.3% it
        // opened with (12.8%).
        let a = m.tick(60_000, &snap(108.0, 120.0), &o, 1e9);
        assert!(a.iter().all(|a| !matches!(a, Action::Reprice { .. })), "{:?}", a);
        // With the share off, only minMargin applies.
        m.risk.rebid_margin_share = 0.0;
        let a = m.tick(120_000, &snap(108.0, 120.0), &o, 1e9);
        assert!(matches!(a[0], Action::Reprice { side: Side::Buy, price, .. } if price == 108.1), "{:?}", a);
    }

    #[test]
    fn re_bids_are_capped_by_default() {
        let mut m = running();
        let o = live_buying(&mut m);
        let mut price = 100.1;
        let mut rebids = 0;
        for i in 1..=30 {
            let now = i * 60_000;
            let a = m.tick(now, &snap(price + 0.1, 130.0), &o, 1e9);
            if let Some(Action::Reprice { price: p, .. }) = a.iter().find(|a| matches!(a, Action::Reprice { .. })) {
                price = *p;
                rebids += 1;
            }
            ack(&mut m, &a, now);
        }
        assert_eq!(rebids, RiskConfig::default().max_reprices);
    }

    #[test]
    fn the_daily_count_survives_a_restore_and_resets_the_next_day() {
        let mut m = running();
        // Restored after a restart with the cap all but used: no new flip today.
        m.set_placed(0, m.risk.daily_buy_cap - 50.0);
        let o = [opp(100.1, 119.9)];
        assert!(m.tick(1_000, &snap(100.0, 120.0), &o, 1e9).is_empty());
        // A new UTC day starts from 0.
        let a = m.tick(DAY_MS + 1_000, &snap(100.0, 120.0), &o, 1e9);
        assert!(matches!(a[0], Action::Place { side: Side::Buy, .. }), "{:?}", a);
        assert_eq!(m.placed().0, 1);
        assert!((m.placed().1 - 100_100.0).abs() < 1e-6);
    }

    #[test]
    fn one_order_counts_at_most_1b_against_the_daily_limit() {
        assert_eq!(daily_limit_cost(5e9), 1e9);
        assert_eq!(daily_limit_cost(2e8), 2e8);
        assert_eq!(daily_limit_cost(-1.0), 0.0);
    }

    #[test]
    fn competing_best_skips_all_our_orders() {
        let lv = |price: f64, orders: i32, amount: i64| Level { amount, price, orders };
        let book = [lv(120.0, 2, 300), lv(121.0, 5, 900)];
        // Two of ours make up the whole first level: the competition starts at 121.
        assert_eq!(competing_best(&book, &[(120.0, 100), (120.0, 200)]), Some(121.0));
        // One of ours and someone else: 120 is still competition.
        assert_eq!(competing_best(&book, &[(120.0, 100)]), Some(120.0));
        assert_eq!(competing_best(&book, &[]), Some(120.0));
    }
}
