//! The order manager's decisions. Pure: it takes the market and the time, returns the actions to send, and applies
//! the exchange's answers. One writer (the engine) owns it.
//!
//! A flip's life:
//! - **Buying**: buy order one tick above the real top of the book. Outbid → reprice up, if the margin still holds.
//!   Fills are claimed as they come. Stale, cancelled by the operator, or risk rose with nothing bought → cancel.
//! - **Selling**: once buying is over, everything bought goes on a sell offer one tick below the real best offer, never
//!   below break-even. Undercut → reprice down, to break-even at most; after `max_sell_hours` down to the stop-loss.
//!   If the best price we could list at falls past the stop-loss, cancel and sell instantly.
//! - **Done** when everything bought is sold (or nothing was bought).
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
const NOTICES_KEPT: usize = 500;
const CLOSED_KEPT: usize = 200;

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

/// Why an opportunity may not be opened, if anything stops it. `active` = a flip on that product is open.
pub fn entry_check(o: &Opportunity, r: &RiskConfig, active: bool, cooldown_until: Option<i64>, now: i64) -> Result<(), String> {
    let id = o.product_id.as_str();
    if !o.eligible {
        return Err("not eligible".into());
    }
    if active {
        return Err("already trading it".into());
    }
    if r.blacklist.iter().any(|b| b == id) {
        return Err("blacklisted".into());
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

    /// Order slots in use, counting a flip that holds items and is about to list them.
    pub fn slots_used(&self) -> usize {
        self.flips.values().map(|f| f.live_orders().max(usize::from(f.state == FlipState::Selling && f.held > 0))).sum()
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
            open: self.flips.values().cloned().collect(),
        }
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
        self.control.mode = mode;
        Ok(())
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
            self.day = day;
            self.placed_today = 0.0;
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
        let by_id: HashMap<&str, &Opportunity> = opps.iter().map(|o| (o.product_id.as_str(), o)).collect();
        let ids: Vec<String> = self.flips.keys().cloned().collect();
        for id in ids {
            let f = self.flips.get_mut(&id).expect("open flip");
            let p = snap.products.get(&f.product_id).map(|p| p.as_ref());
            let opp = by_id.get(f.product_id.as_str()).copied();
            if manage(f, p, opp, &self.risk, self.flipper, now, &mut out) {
                f.updated_at = now;
                self.dirty.insert(id.clone());
            }
            if f.state == FlipState::Done {
                self.close(&id, now);
            }
        }
        if self.control.mode == RunMode::Running {
            self.open_new(now, opps, purse, &mut out);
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
        let mut used = self.slots_used();
        let mut committed = self.committed();
        let mut purse = purse;
        let mut opened = 0;
        let active: BTreeSet<String> = self.flips.values().map(|f| f.product_id.clone()).collect();
        for o in opps {
            if opened >= r.max_new_per_update || used >= slots {
                break;
            }
            if entry_check(o, &r, active.contains(&o.product_id), self.cooldowns.get(&o.product_id).copied(), now).is_err() {
                continue;
            }
            let price = to_tick(o.buy_at);
            let qty = (o.quantity as f64)
                .min((r.per_item_cap / price).floor())
                .min(((r.budget_cap - committed) / price).floor())
                .min((purse / price).floor())
                .min(((r.daily_buy_cap - self.placed_today) / price).floor())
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
                stop_loss: false,
                insta_pending: false,
                stop_buying: false,
            };
            let msg = format!("Buying {} {} at {:.1} (expect {:.0} profit)", qty, o.product_id, price, f.expected_profit);
            self.notify(now, "opened", Some(&f), Some(cost), msg);
            self.flips.insert(id.clone(), f);
            self.dirty.insert(id);
            used += 1;
            committed += cost;
            purse -= cost;
            self.placed_today += cost;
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
                }
            }
            Event::Rejected { order_id, reason, .. } => {
                if let Some(o) = f.order_mut(&order_id) {
                    o.pending = false;
                    if o.state == OrderState::Placing {
                        o.state = OrderState::Cancelled;
                        if o.side == Side::Sell {
                            f.held += o.amount;
                        }
                    }
                }
                notice = Some(("rejected", None, format!("Exchange refused an action on {}: {}", f.product_id, reason)));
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
                if let Some(o) = f.order_mut(&order_id) {
                    let amount = amount.min(o.unclaimed()).max(0);
                    o.claimed += amount;
                    o.pending = false;
                    if o.side == Side::Buy {
                        f.held += amount;
                    }
                }
            }
            Event::InstaSold { amount, coins, .. } => {
                let amount = amount.min(f.held).max(0);
                f.held -= amount;
                f.sold_items += amount;
                f.sold_coins += coins;
                f.insta_pending = false;
            }
            Event::InstaSellFailed { reason, .. } => {
                f.insta_pending = false;
                notice = Some(("error", None, format!("Instant sell of {} failed: {}", f.product_id, reason)));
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

/// Best price on one side of the book, leaving out our own order. Live orders are in the book the API shows (paper
/// ones are not): without this, SkyBz would outbid or undercut itself. `ours` is our order's price and the items it
/// still has on the book; a level at that price is skipped when it is only us.
pub fn competing_best(levels: &[crate::market::model::Level], ours: Option<(f64, i64)>) -> Option<f64> {
    levels
        .iter()
        .find(|l| match ours {
            Some((p, left)) => !((l.price - p).abs() < TICK / 2.0 && (l.orders <= 1 || l.amount <= left)),
            None => true,
        })
        .map(|l| l.price)
}

/// One flip's next step. Returns true when it changed (an action was asked or its state moved).
pub fn manage(
    f: &mut Flip,
    p: Option<&Product>,
    opp: Option<&Opportunity>,
    r: &RiskConfig,
    tax: BazaarFlipper,
    now: i64,
    out: &mut Vec<Action>,
) -> bool {
    let (fid, pid) = (f.id.clone(), f.product_id.clone());
    let interval = (r.reprice_interval_seconds * 1000.0) as i64;
    if f.state == FlipState::Buying {
        let b = &mut f.buy;
        if b.pending {
            return false;
        }
        if b.unclaimed() > 0 {
            claim(&fid, &pid, b, out);
            return true;
        }
        if b.state == OrderState::Open {
            let age_h = (now - b.placed_at) as f64 / HOUR_MS;
            let cancel = f.stop_buying || age_h > r.max_buy_hours || (b.filled == 0 && opp.is_some_and(|o| o.risk > r.max_risk));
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
                    match p.and_then(|p| competing_best(&p.bids, Some((b.price, b.remaining())))) {
                        Some(c) => to_tick(c + TICK),
                        None => b.price,
                    }
                };
                let outbid = target > b.price + TICK / 2.0;
                let margin_ok = tax.net_per_item(target, o.sell_at) >= r.min_margin * target;
                if outbid && margin_ok && target <= r.per_item_cap && now - b.priced_at >= interval && b.reprices < r.max_reprices {
                    out.push(Action::Reprice { flip_id: fid, order_id: b.id.clone(), product_id: pid, side: Side::Buy, price: target });
                    b.pending = true;
                    return true;
                }
            }
            return false;
        }
        // Buying is over (filled or cancelled) and everything is claimed.
        if f.bought_items == 0 {
            let reason = if f.stop_buying { "cancelled by operator" } else { "nothing bought" };
            finish(f, reason, now);
            return true;
        }
        f.state = FlipState::Selling;
        manage(f, p, opp, r, tax, now, out);
        return true;
    }
    if f.state != FlipState::Selling {
        return false;
    }

    // Selling
    if f.insta_pending || f.sells.iter().any(|s| s.pending) {
        return false;
    }
    if let Some(s) = f.sells.iter_mut().find(|s| s.unclaimed() > 0) {
        claim(&fid, &pid, s, out);
        return true;
    }
    let cost = f.avg_cost();
    let floor_even = break_even(cost, tax);
    let floor_stop = stop_price(cost, r.stop_loss_pct, tax);
    let live = f.sells.iter().position(|s| s.state == OrderState::Open);
    let market = if f.paper {
        opp.map(|o| o.sell_at).or_else(|| p.and_then(|p| p.best_ask()).map(|a| a - TICK)).map(to_tick)
    } else {
        // Live: one tick under the best sell offer that isn't ours.
        let ours = live.map(|i| (f.sells[i].price, f.sells[i].remaining()));
        p.and_then(|p| competing_best(&p.asks, ours)).map(|a| to_tick(a - TICK))
    };
    if market.is_some_and(|m| m < floor_stop) {
        f.stop_loss = true;
    }
    if f.stop_loss {
        if let Some(i) = live {
            let s = &mut f.sells[i];
            out.push(Action::Cancel { flip_id: fid, order_id: s.id.clone(), product_id: pid, side: Side::Sell });
            s.pending = true;
            return true;
        }
        if f.held > 0 {
            if p.is_some_and(|p| !p.bids.is_empty()) {
                out.push(Action::InstaSell { flip_id: fid, product_id: pid, amount: f.held });
                f.insta_pending = true;
                return true;
            }
            return false; // nobody is buying right now; try again next update
        }
    } else if let Some(i) = live {
        let s = &mut f.sells[i];
        if let Some(m) = market {
            let age_h = (now - s.placed_at) as f64 / HOUR_MS;
            let floor = if age_h > r.max_sell_hours { floor_stop } else { floor_even };
            let target = m.max(floor);
            if target < s.price - TICK / 2.0 && now - s.priced_at >= interval && s.reprices < r.max_reprices {
                out.push(Action::Reprice { flip_id: fid, order_id: s.id.clone(), product_id: pid, side: Side::Sell, price: target });
                s.pending = true;
                return true;
            }
        }
        return false;
    } else if f.held > 0 {
        let price = market.unwrap_or(floor_even).max(floor_even);
        let amount = f.held.min((MAX_SELL_OFFER_COINS / price).floor() as i64);
        if amount < 1 {
            return false;
        }
        let order = Order::new(format!("{}-s{}", fid, f.sells.len() + 1), Side::Sell, price, amount, now);
        out.push(Action::Place { flip_id: fid, order_id: order.id.clone(), product_id: pid, side: Side::Sell, price, amount });
        f.held -= amount;
        f.sells.push(order);
        return true;
    }
    if f.held == 0 && f.sells.iter().all(|s| !s.live() && s.unclaimed() == 0) {
        let reason = if f.stop_loss { "stop-loss" } else { "sold" };
        finish(f, reason, now);
        return true;
    }
    false
}

/// Test helpers shared with the live exchange's tests.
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
                Action::InstaSell { flip_id, amount, .. } => Event::InstaSold { flip_id, amount, coins: amount as f64 * 90.0 },
            };
            m.on_event(ev, now);
        }
    }

    fn only_flip(m: &Manager) -> Flip {
        m.open_flips().next().cloned().expect("one open flip")
    }

    #[test]
    fn full_cycle_buy_claim_sell_claim_profit() {
        let mut m = running();
        let s = snap(100.0, 120.0);
        let o = [opp(100.1, 119.9)];
        let a = m.tick(0, &s, &o, 1e9);
        assert_eq!(a.len(), 1);
        let Action::Place { side: Side::Buy, price, amount, .. } = &a[0] else { panic!("{:?}", a) };
        assert_eq!((*price, *amount), (100.1, 1000));
        ack(&mut m, &a, 0);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.buy.id.clone(), amount: 1000 }, 10);
        // Claim the items, then list them.
        let a = m.tick(20, &s, &o, 1e9);
        assert!(matches!(a[0], Action::Claim { side: Side::Buy, .. }));
        ack(&mut m, &a, 20);
        let a = m.tick(40, &s, &o, 1e9);
        let Action::Place { side: Side::Sell, price, amount, .. } = &a[0] else { panic!("{:?}", a) };
        assert_eq!((*price, *amount), (119.9, 1000));
        ack(&mut m, &a, 40);
        let f = only_flip(&m);
        m.on_event(Event::Filled { flip_id: f.id.clone(), order_id: f.sells[0].id.clone(), amount: 1000 }, 50);
        let a = m.tick(60, &s, &o, 1e9);
        assert!(matches!(a[0], Action::Claim { side: Side::Sell, .. }));
        ack(&mut m, &a, 60);
        m.tick(80, &s, &[], 1e9);
        assert_eq!(m.open_flips().count(), 0);
        let done = m.recent_closed().next().unwrap();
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
        assert!(entry_check(&o, &r, false, None, 0).is_ok());
        assert_eq!(entry_check(&o, &r, true, None, 0).unwrap_err(), "already trading it");
        let bl = RiskConfig { blacklist: vec![ID.into()], ..r.clone() };
        assert_eq!(entry_check(&o, &bl, false, None, 0).unwrap_err(), "blacklisted");
        let wl = RiskConfig { whitelist: vec!["OTHER".into()], ..r.clone() };
        assert_eq!(entry_check(&o, &wl, false, None, 0).unwrap_err(), "not on the whitelist");
        assert!(entry_check(&o, &r, false, Some(120_000), 0).unwrap_err().contains("cooling down for 2"));
        let thin = Opportunity { margin: 0.005, ..o.clone() };
        assert!(entry_check(&thin, &r, false, None, 0).unwrap_err().starts_with("margin"));
        let risky = Opportunity { risk: 0.5, ..o };
        assert!(entry_check(&risky, &r, false, None, 0).unwrap_err().starts_with("risk"));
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
}
