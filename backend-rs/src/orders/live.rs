//! The live exchange: what the order manager asks for goes, one command at a time, to the in-game executor (the mod),
//! which carries it out in Hypixel's Bazaar menus and reports what it saw. Those reports become the same events the
//! paper exchange produces, so the manager runs unchanged.
//!
//! Settle, don't stop: a command with no answer, an answer the executor isn't sure about ("unknown"), a game relaunch
//! or a backend restart mid-command all leave the order waiting until the next read of Manage Orders, which shows
//! where it stands (placed or not, repriced or not, cancelled or not). An order missing from Manage Orders twice in a
//! row is taken as cancelled or claimed by hand, and held items are checked against the inventory, so SkyBz catches
//! up with whatever was done in game while it was not looking. Faults remain for what cannot be read back.
//!
//! In-game orders and ours differ after a reprice: Hypixel has no "edit price", so a reprice cancels the order and
//! places a new one for what is left. `bases` keeps, per order, how many items of it were already filled when its
//! current in-game order was placed, so the in-game "Filled: x/y" can be read back as our own count.

use super::model::{Action, Event, Flip, Order, OrderState, Side};
use serde::{Deserialize, Serialize};
use std::collections::{HashMap, VecDeque};

/// How long a command may stay unanswered before it is a fault.
pub const ANSWER_TIMEOUT_MS: i64 = 120_000;
/// The executor counts as gone after this long without a heartbeat.
pub const HEARTBEAT_STALE_MS: i64 = 15_000;
/// Read Manage Orders at least this often while we have live orders.
pub const SYNC_EVERY_MS: i64 = 60_000;
/// Price match tolerance when reading orders back from the game (prices are on a 0.1 grid).
const PRICE_EPS: f64 = 0.05;

/// A command for the executor. Amounts are in-game amounts (what Hypixel shows for the order now).
#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Command {
    pub seq: u64,
    /// place, reprice, cancel, claim, instaSell, sync
    pub kind: String,
    pub flip_id: Option<String>,
    pub order_id: Option<String>,
    pub product_id: Option<String>,
    /// The product's name as the game shows it.
    pub name: Option<String>,
    pub side: Option<Side>,
    /// Current price of the order (place: the price to place at).
    pub price: Option<f64>,
    /// reprice: the new price.
    pub new_price: Option<f64>,
    /// place: items to order; other order commands: the in-game order's amount.
    pub amount: Option<i64>,
    /// Items of the in-game order we have already counted as filled.
    pub game_filled: Option<i64>,
    /// Most coins this command may spend (buy orders), for the executor's own check.
    pub max_coins: Option<f64>,
    /// flip: our id for the sell offer Flip Order creates.
    #[serde(default)]
    pub new_order_id: Option<String>,
    /// Sell place/reprice: how many more than `amount` the offer may list (the flip's own held items, in the
    /// inventory too; a sell offer lists every one of the item there).
    #[serde(default)]
    pub extra: Option<i64>,
    pub issued_at: i64,
}

#[derive(Clone, Debug, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct GameOrder {
    pub side: Side,
    pub name: String,
    pub price: f64,
    pub amount: i64,
    pub filled: i64,
}

#[derive(Clone, Debug, Default, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct SyncReport {
    pub orders: Vec<GameOrder>,
    pub purse: Option<f64>,
    /// Items in the 36 main inventory slots by name, when the executor reports them.
    #[serde(default)]
    pub inventory: Option<Vec<ItemCount>>,
}

#[derive(Clone, Debug, Default, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ItemCount {
    pub name: String,
    pub count: i64,
}

/// How to settle an order whose command got no clear answer, at the next read of Manage Orders.
#[derive(Clone, Debug, PartialEq)]
pub enum Check {
    /// Placed if it is there, else not placed.
    Place,
    /// At the new price: repriced. At the old one: untouched. Neither: cancelled (the new one was not placed).
    Reprice { new_price: f64 },
    /// Still there: untouched. Gone: cancelled.
    Cancel,
    /// A sell offer at the price: flipped. Otherwise released, and the next update tries again.
    Flip { sell_order_id: String, price: f64 },
    /// Nothing to read in Manage Orders (a claim, an instant sell): just stop waiting.
    Release,
}

/// The executor's answer to one command.
#[derive(Clone, Debug, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ExecResult {
    pub seq: u64,
    /// done, rejected (nothing changed in game), cancelled (reprice: the old order was cancelled but the new one
    /// was not placed), unknown (the executor can't tell what happened)
    pub outcome: String,
    pub reason: Option<String>,
    /// "Filled: x/y" of the in-game order as read before acting on it.
    pub filled: Option<i64>,
    /// Items claimed (buy: items received; sell: items whose coins were received).
    pub claimed: Option<i64>,
    /// instaSell: items sold and coins received.
    pub sold: Option<i64>,
    pub coins: Option<f64>,
    /// place/reprice: the amount of the order placed in game (a reprice places only what is left).
    pub placed: Option<i64>,
    pub sync: Option<SyncReport>,
}

/// Sent by the executor every few seconds.
#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct Heartbeat {
    /// off, assist (the player clicks every final confirm), auto
    pub mode: String,
    pub purse: Option<f64>,
    pub player: Option<String>,
    pub skyblock: bool,
    pub cookie: Option<bool>,
    pub version: String,
    /// Count of "[Bazaar] Your ... was filled!" messages seen: a change asks for a sync.
    pub fill_hints: u64,
    pub busy: bool,
    pub message: Option<String>,
    /// Empty slots in the player's inventory (the 36 main slots).
    pub free_slots: Option<i64>,
    /// Items waiting in the player's stash (Hypixel's "You have N items stashed away!").
    pub stash: Option<i64>,
    /// New every game launch: equity is counted from what the account was worth when it changed.
    pub session: Option<String>,
}

/// A Bazaar message the game showed that no executor command caused: Hypixel's fill notices, and whatever the player
/// did by hand (cancel, claim, place, flip). Each one is applied to the order it belongs to, so SkyBz always knows
/// where every order is; one it cannot place asks for a sync instead of guessing.
#[derive(Clone, Debug, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Observation {
    /// Numbered per game session, so one sent twice (its answer was lost) is applied once.
    pub session: String,
    pub seq: u64,
    /// filled, cancelled, claimed, setup, flipped
    pub kind: String,
    pub side: Option<Side>,
    pub name: Option<String>,
    pub amount: Option<i64>,
    pub coins: Option<f64>,
    /// Price per unit, when the message gives it.
    pub price: Option<f64>,
}

/// Everything that outlives a restart.
#[derive(Clone, Debug, Default, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct LiveState {
    pub bases: HashMap<String, i64>,
    pub started_with: f64,
    pub fault: Option<String>,
    /// The game launch `started_with` was taken at.
    pub session: Option<String>,
}

#[derive(Default)]
pub struct LiveExchange {
    pub state: LiveState,
    queue: VecDeque<Command>,
    inflight: Option<(Command, i64)>,
    next_seq: u64,
    pub heartbeat: Option<(Heartbeat, i64)>,
    last_sync_at: i64,
    fill_hints: u64,
    sync_wanted: bool,
    /// Our orders not found in the last sync, and how many syncs in a row.
    missing: HashMap<String, u32>,
    /// Flips whose held items were missing from the inventory at the last sync (written off only if still missing).
    gone_seen: HashMap<String, i64>,
    /// Orders in Manage Orders at the last read, and when.
    pub game_orders: Option<(usize, i64)>,
    /// Flips whose last listing was refused with none of the item in the inventory and an empty stash.
    none_listed: HashMap<String, u32>,
    pub dirty: bool,
    /// Product id → the name the game shows (from Hypixel's items list); missing ones use the id prettified.
    pub names: HashMap<String, String>,
    /// The last observation applied: (session, seq).
    last_observation: Option<(String, u64)>,
    /// When the last sync answer came, for the status page.
    pub synced_at: i64,
    /// Orders to settle at the next sync: order id (or "insta:" + flip id) → (flip id, how).
    checks: HashMap<String, (String, Check)>,
    /// The game launch last heard from (not kept across restarts: a restart catches up too).
    pub seen_session: Option<String>,
    /// Things to tell the operator from places that have no notes to hand (a timeout in `next`).
    pub notes: Vec<Note>,
}

/// Something to tell the operator, produced while translating.
pub type Note = (&'static str, String);

impl LiveExchange {
    pub fn new(state: LiveState) -> LiveExchange {
        // Numbers never repeat across restarts: the mod remembers recent answers by number.
        LiveExchange { state, next_seq: crate::util::now_ms().max(1) as u64, ..LiveExchange::default() }
    }

    /// The executor is connected, in SkyBlock, switched on, and there is no fault.
    pub fn name(&self, product_id: &str) -> String {
        self.names.get(product_id).cloned().unwrap_or_else(|| pretty(product_id))
    }

    pub fn ready(&self, now: i64) -> bool {
        self.connected(now) && self.state.fault.is_none()
    }

    /// Heartbeat fresh, in SkyBlock and in assist or auto mode.
    pub fn connected(&self, now: i64) -> bool {
        self.heartbeat.as_ref().is_some_and(|(h, at)| now - at <= HEARTBEAT_STALE_MS && h.skyblock && (h.mode == "assist" || h.mode == "auto"))
    }

    pub fn purse(&self) -> Option<f64> {
        self.heartbeat.as_ref().and_then(|(h, _)| h.purse)
    }

    pub fn queued(&self) -> usize {
        self.queue.len() + usize::from(self.inflight.is_some())
    }

    pub fn fault(&mut self, why: String) {
        if self.state.fault.is_none() {
            self.state.fault = Some(why);
            self.dirty = true;
        }
    }

    /// Settles `c` at the next read of Manage Orders instead of stopping: its order waits until then.
    pub fn unsure(&mut self, c: &Command) {
        let Some(fid) = c.flip_id.clone() else { return };
        let check = match c.kind.as_str() {
            "place" => Check::Place,
            "reprice" => Check::Reprice { new_price: c.new_price.unwrap_or(0.0) },
            "cancel" => Check::Cancel,
            "flip" => Check::Flip { sell_order_id: c.new_order_id.clone().unwrap_or_default(), price: c.new_price.unwrap_or(0.0) },
            "instaSell" => {
                self.checks.insert(format!("insta:{}", fid), (fid, Check::Release));
                self.sync_wanted = true;
                return;
            }
            _ => Check::Release,
        };
        if let Some(oid) = c.order_id.clone() {
            self.checks.insert(oid, (fid, check));
        }
        self.sync_wanted = true;
    }

    /// Settles one order at the next sync (after a backend restart, when no command is known).
    pub fn check(&mut self, flip_id: &str, order_id: &str, check: Check) {
        let key = if order_id.is_empty() { format!("insta:{}", flip_id) } else { order_id.to_string() };
        self.checks.insert(key, (flip_id.to_string(), check));
        self.sync_wanted = true;
    }

    pub fn want_sync(&mut self) {
        self.sync_wanted = true;
    }

    /// The game was relaunched (or the backend restarted): whatever was in flight is settled from Manage Orders,
    /// which is read at once, as is the inventory.
    pub fn new_session(&mut self) {
        if let Some((c, _)) = self.inflight.take() {
            self.unsure(&c);
        }
        self.sync_wanted = true;
        self.missing.clear();
        self.dirty = true;
    }

    /// Clears a fault; the command in flight (if any) is settled from Manage Orders like any unclear answer.
    pub fn resume(&mut self) {
        self.state.fault = None;
        if let Some((c, _)) = self.inflight.take() {
            self.unsure(&c);
        }
        self.sync_wanted = true;
        self.missing.clear();
        self.dirty = true;
    }

    /// Drops queued commands for one flip (it was closed by hand). One in flight is left to finish.
    pub fn drop_flip(&mut self, flip_id: &str) {
        self.queue.retain(|c| c.flip_id.as_deref() != Some(flip_id));
        self.none_listed.remove(flip_id);
        self.dirty = true;
    }

    /// Forgets queued work (switching back to paper).
    pub fn clear(&mut self) {
        self.queue.clear();
        self.inflight = None;
        self.missing.clear();
    }

    pub fn heartbeat(&mut self, hb: Heartbeat, now: i64) {
        if hb.fill_hints != self.fill_hints {
            self.fill_hints = hb.fill_hints;
            self.sync_wanted = true;
        }
        self.heartbeat = Some((hb, now));
    }

    fn push(&mut self, mut c: Command) {
        c.seq = self.next_seq;
        self.next_seq += 1;
        self.queue.push_back(c);
    }

    /// Turns a manager action into a command for the executor.
    pub fn enqueue(&mut self, a: &Action, flip: &Flip, name: &str, now: i64) {
        let order = |id: &str| flip.order(id);
        let base = |id: &str| *self.state.bases.get(id).unwrap_or(&0);
        let blank = Command {
            seq: 0,
            kind: String::new(),
            flip_id: Some(flip.id.clone()),
            order_id: None,
            product_id: Some(flip.product_id.clone()),
            name: Some(name.to_string()),
            side: None,
            price: None,
            new_price: None,
            amount: None,
            game_filled: None,
            max_coins: None,
            new_order_id: None,
            extra: None,
            issued_at: now,
        };
        let extra = (flip.held > 0).then_some(flip.held);
        let c = match a {
            Action::Place { order_id, side, price, amount, .. } => {
                self.state.bases.insert(order_id.clone(), 0);
                self.dirty = true;
                Command {
                    kind: "place".into(),
                    order_id: Some(order_id.clone()),
                    side: Some(*side),
                    price: Some(*price),
                    amount: Some(*amount),
                    game_filled: Some(0),
                    max_coins: (*side == Side::Buy).then(|| price * *amount as f64),
                    extra: if *side == Side::Sell { extra } else { None },
                    ..blank
                }
            }
            Action::Reprice { order_id, side, price, .. } => {
                let Some(o) = order(order_id) else { return };
                let b = base(order_id);
                Command {
                    kind: "reprice".into(),
                    order_id: Some(order_id.clone()),
                    side: Some(*side),
                    price: Some(o.price),
                    new_price: Some(*price),
                    amount: Some(o.amount - b),
                    game_filled: Some(o.filled - b),
                    max_coins: (*side == Side::Buy).then(|| price * o.remaining() as f64),
                    extra: if *side == Side::Sell { extra } else { None },
                    ..blank
                }
            }
            Action::Cancel { order_id, side, .. } | Action::Claim { order_id, side, .. } => {
                let Some(o) = order(order_id) else { return };
                let b = base(order_id);
                Command {
                    kind: if matches!(a, Action::Cancel { .. }) { "cancel" } else { "claim" }.into(),
                    order_id: Some(order_id.clone()),
                    side: Some(*side),
                    price: Some(o.price),
                    amount: Some(o.amount - b),
                    game_filled: Some(o.filled - b),
                    ..blank
                }
            }
            Action::FlipOrder { order_id, sell_order_id, price, .. } => {
                let Some(o) = order(order_id) else { return };
                let b = base(order_id);
                // The sell offer is for what the in-game buy order still holds; counted from 0.
                self.state.bases.insert(sell_order_id.clone(), 0);
                self.dirty = true;
                Command {
                    kind: "flip".into(),
                    order_id: Some(order_id.clone()),
                    side: Some(Side::Buy),
                    price: Some(o.price),
                    new_price: Some(*price),
                    amount: Some(o.amount - b),
                    game_filled: Some(o.filled - b),
                    new_order_id: Some(sell_order_id.clone()),
                    ..blank
                }
            }
            Action::InstaSell { amount, .. } => Command { kind: "instaSell".into(), amount: Some(*amount), ..blank },
        };
        self.push(c);
    }

    /// Queues a read of Manage Orders when one is due and nothing else is waiting.
    pub fn maybe_sync(&mut self, now: i64, have_live_orders: bool) {
        if !self.queue.is_empty() || self.inflight.is_some() || self.state.fault.is_some() {
            return;
        }
        if self.sync_wanted || (have_live_orders && now - self.last_sync_at >= SYNC_EVERY_MS) {
            self.sync_wanted = false;
            self.last_sync_at = now;
            self.push(Command {
                seq: 0,
                kind: "sync".into(),
                flip_id: None,
                order_id: None,
                product_id: None,
                name: None,
                side: None,
                price: None,
                new_price: None,
                amount: None,
                game_filled: None,
                max_coins: None,
                new_order_id: None,
                extra: None,
                issued_at: now,
            });
        }
    }

    /// The command the executor should work on: the one in flight (sent again until answered), else the next.
    pub fn next(&mut self, now: i64) -> Option<Command> {
        if self.state.fault.is_some() {
            return None;
        }
        if let Some((c, sent)) = &self.inflight {
            if now - sent > ANSWER_TIMEOUT_MS {
                // No answer (the game closed or crashed mid-command): read Manage Orders to see what happened.
                let c = c.clone();
                self.inflight = None;
                self.notes.push((
                    "warning",
                    format!(
                        "No answer from the executor for {} {} in {} s; reading Manage Orders to settle it",
                        c.kind,
                        c.name.as_deref().unwrap_or(""),
                        ANSWER_TIMEOUT_MS / 1000
                    ),
                ));
                self.unsure(&c);
                return None;
            }
            return Some(c.clone());
        }
        let c = self.queue.pop_front()?;
        self.inflight = Some((c.clone(), now));
        Some(c)
    }

    /// The command in flight, if `seq` names it.
    pub fn take_inflight(&mut self, seq: u64) -> Option<Command> {
        match &self.inflight {
            Some((c, _)) if c.seq == seq => self.inflight.take().map(|(c, _)| c),
            _ => None,
        }
    }

    /// Turns the executor's answer to `c` into events for the manager. `flip` is the flip the command was for (None
    /// for sync, which reads `open` instead).
    pub fn translate(&mut self, c: &Command, r: &ExecResult, flip: Option<&Flip>, open: &[&Flip], notes: &mut Vec<Note>) -> Vec<Event> {
        let mut out = Vec::new();
        if r.outcome == "unknown" {
            notes.push((
                "warning",
                format!(
                    "The executor could not tell whether {} {} worked ({}); reading Manage Orders to settle it",
                    c.kind,
                    c.name.as_deref().unwrap_or(""),
                    r.reason.as_deref().unwrap_or("no reason given")
                ),
            ));
            self.unsure(c);
            return out;
        }
        if c.kind == "sync" {
            if let Some(s) = &r.sync {
                self.synced_at = c.issued_at.max(self.last_sync_at);
                self.reconcile(s, open, &mut out, notes);
            }
            return out;
        }
        let (Some(f), Some(fid)) = (flip, c.flip_id.clone()) else { return out };
        if c.kind == "instaSell" {
            if r.outcome == "done" {
                out.push(Event::InstaSold { flip_id: fid, amount: r.sold.unwrap_or(0), coins: r.coins.unwrap_or(0.0) });
            } else {
                out.push(Event::InstaSellFailed { flip_id: fid, reason: r.reason.clone().unwrap_or_else(|| "refused".into()) });
            }
            return out;
        }
        let Some(oid) = c.order_id.clone() else { return out };
        let Some(o) = f.order(&oid) else { return out };
        // Fills first: what the game showed as filled, and anything claimed beyond what we knew was filled.
        let base = *self.state.bases.get(&oid).unwrap_or(&0);
        let mut filled = o.filled;
        if let Some(x) = r.filled {
            let seen = base + x;
            if seen > filled {
                out.push(Event::Filled { flip_id: fid.clone(), order_id: oid.clone(), amount: seen - filled });
                filled = seen;
            }
        }
        let claimed = r.claimed.unwrap_or(0).max(0);
        if claimed > 0 {
            let short = o.claimed + claimed - filled;
            if short > 0 {
                out.push(Event::Filled { flip_id: fid.clone(), order_id: oid.clone(), amount: short });
                filled += short;
            }
            out.push(Event::Claimed { flip_id: fid.clone(), order_id: oid.clone(), amount: claimed });
        }
        match (c.kind.as_str(), r.outcome.as_str()) {
            // Claims made before the refusal still count (above).
            // A claim of an order that is gone from Manage Orders: it was claimed already (by hand, or by the click
            // that started an earlier command). Counted, so it is not tried again and again.
            ("claim", "rejected") if r.reason.as_deref().is_some_and(|x| x.contains("not in Manage Orders")) => {
                if o.unclaimed() > 0 {
                    out.push(Event::Claimed { flip_id: fid.clone(), order_id: oid.clone(), amount: o.unclaimed() });
                }
                out.push(Event::Released { flip_id: fid, order_id: oid });
                notes.push(("info", format!("{} was already claimed in game; counted", c.name.as_deref().unwrap_or("the order"))));
            }
            // The mod read the inventory and found none of the item, with nothing in the stash: sold, moved or used
            // by hand. The second time in a row, they are written off (the inventory check skips flips with a
            // listing in flight, and the listing is retried every minute, so it would never get to them).
            ("place", "rejected")
                if o.side == Side::Sell && r.reason.as_deref().is_some_and(|x| x.starts_with("none in your inventory") && !x.contains("stash")) =>
            {
                out.push(Event::Rejected { flip_id: fid.clone(), order_id: oid, reason: r.reason.clone().unwrap_or_default() });
                let n = self.none_listed.entry(fid.clone()).or_insert(0);
                *n += 1;
                if *n >= 2 {
                    self.none_listed.remove(&fid);
                    out.push(Event::HeldGone { flip_id: fid, amount: o.amount });
                }
            }
            // A re-bid or cancel of an order the mod cannot find in Manage Orders: cancelled or claimed by hand. Taken
            // off the books (else it is retried for ever); any items left are checked against the inventory next.
            ("reprice" | "cancel", "rejected") if r.reason.as_deref().is_some_and(|x| x.contains("not in Manage Orders")) => {
                out.push(Event::Cancelled { flip_id: fid.clone(), order_id: oid.clone() });
                if o.side == Side::Buy && o.unclaimed() > 0 {
                    out.push(Event::Claimed { flip_id: fid, order_id: oid, amount: o.unclaimed() });
                }
                self.sync_wanted = true;
                notes.push((
                    "warning",
                    format!(
                        "{} for {} is not in Manage Orders: taken as cancelled or claimed by hand",
                        if o.side == Side::Buy { "Buy order" } else { "Sell offer" },
                        c.name.as_deref().unwrap_or("the item")
                    ),
                ));
            }
            // Hypixel refused a re-bid or cancel part-way (e.g. no room to claim what it had bought): the order may
            // or may not still be there, so it is settled from Manage Orders rather than assumed unchanged.
            ("reprice" | "cancel", "rejected") if r.reason.as_deref().is_some_and(|x| x.starts_with("Hypixel said")) => {
                self.unsure(c);
                notes.push((
                    "warning",
                    format!(
                        "{} {}: {}; reading Manage Orders to settle it",
                        c.kind,
                        c.name.as_deref().unwrap_or(""),
                        r.reason.as_deref().unwrap_or("")
                    ),
                ));
            }
            (_, "rejected") => {
                out.push(Event::Rejected { flip_id: fid, order_id: oid, reason: r.reason.clone().unwrap_or_else(|| "refused in game".into()) })
            }
            ("place", "done") => {
                self.none_listed.remove(&fid);
                // A sell offer lists what is in the inventory: fewer than asked means the rest is still to come.
                if let Some(p) = r.placed.filter(|p| o.side == Side::Sell && *p > 0 && *p < o.amount) {
                    out.push(Event::Shrunk { flip_id: fid.clone(), order_id: oid.clone(), by: o.amount - p });
                }
                // More than asked: the flip's held items, which were in the inventory too, joined the offer.
                if let Some(p) = r.placed.filter(|p| o.side == Side::Sell && *p > o.amount) {
                    out.push(Event::Grown { flip_id: fid.clone(), order_id: oid.clone(), by: p - o.amount });
                }
                out.push(Event::Placed { flip_id: fid, order_id: oid })
            }
            ("flip", "done") => out.push(Event::Flipped {
                flip_id: fid,
                order_id: oid,
                sell_order_id: c.new_order_id.clone().unwrap_or_default(),
                price: c.new_price.unwrap_or(o.price),
            }),
            ("reprice", "done") => {
                // The new in-game order is for what was left: base = our amount minus its amount. A sell offer that
                // listed fewer than were left (the rest went to the stash) is shrunk; those items go back to held.
                let left = o.amount - filled;
                let base = match r.placed {
                    Some(p) if o.side == Side::Sell && p > 0 && p < left => {
                        out.push(Event::Shrunk { flip_id: fid.clone(), order_id: oid.clone(), by: left - p });
                        filled
                    }
                    // Listed more than were left: the flip's held items joined it (the order grows by as many).
                    Some(p) if o.side == Side::Sell && p > left => {
                        out.push(Event::Grown { flip_id: fid.clone(), order_id: oid.clone(), by: p - left });
                        filled
                    }
                    Some(p) => (o.amount - p).max(0),
                    None => filled,
                };
                self.state.bases.insert(oid.clone(), base);
                self.dirty = true;
                out.push(Event::Repriced { flip_id: fid, order_id: oid, price: c.new_price.unwrap_or(o.price) });
            }
            ("reprice", "cancelled") | ("cancel", "done") => out.push(Event::Cancelled { flip_id: fid, order_id: oid }),
            ("claim", "done") => {
                if claimed == 0 {
                    // Nothing to claim after all: just release the order.
                    out.push(Event::Claimed { flip_id: fid, order_id: oid, amount: 0 });
                }
            }
            (k, o) => {
                let why = format!("unexpected answer '{}' to {}", o, k);
                self.fault(why.clone());
                notes.push(("error", why));
            }
        }
        out
    }

    /// Applies a Bazaar message no command caused. Fills are absolute (the order is now filled to here), so applying
    /// one that a sync already saw changes nothing.
    /// False for an observation already applied (sent again because its answer was lost); records it otherwise.
    pub fn accept(&mut self, ob: &Observation) -> bool {
        if let Some((session, seq)) = &self.last_observation {
            if *session == ob.session && ob.seq <= *seq {
                return false;
            }
        }
        self.last_observation = Some((ob.session.clone(), ob.seq));
        true
    }

    /// Applies an observation; call `accept` first.
    pub fn observe(&mut self, ob: &Observation, open: &[&Flip], notes: &mut Vec<Note>) -> Vec<Event> {
        let mut out = Vec::new();
        let name = ob.name.clone().unwrap_or_default();
        let amount = ob.amount.unwrap_or(0);
        // Our orders the message could be about: same side, and the same product when the message names one.
        let mut candidates: Vec<(&Flip, &super::model::Order, i64)> = Vec::new();
        for f in open {
            let shown = self.name(&f.product_id);
            if !name.is_empty() && !names_match(&name, &shown) && !names_match(&name, &f.product_id) {
                continue;
            }
            for o in std::iter::once(&f.buy).chain(f.sells.iter()) {
                if Some(o.side) != ob.side || o.pending || matches!(o.state, OrderState::Placing) {
                    continue;
                }
                let base = *self.state.bases.get(&o.id).unwrap_or(&0);
                candidates.push((*f, o, base));
            }
        }
        let side = if ob.side == Some(Side::Sell) { "sell offer" } else { "buy order" };
        let fill_to = |f: &Flip, o: &super::model::Order, to: i64, out: &mut Vec<Event>| {
            if to > o.filled {
                out.push(Event::Filled { flip_id: f.id.clone(), order_id: o.id.clone(), amount: to - o.filled });
            }
        };
        match ob.kind.as_str() {
            // "Your Buy Order for 64x Item was filled!": the whole in-game order (its amount) is filled.
            "filled" => {
                let found: Vec<_> = candidates.iter().filter(|(_, o, base)| o.live() && o.amount - base == amount).collect();
                match found.as_slice() {
                    [(f, o, _)] => fill_to(f, o, o.amount, &mut out),
                    [] => {
                        // Not one of ours (placed by hand), or an amount we did not expect: Manage Orders settles it.
                        self.sync_wanted = true;
                    }
                    _ => self.unplaced(notes, format!("{}x {} {} filled, and more than one of ours matches", amount, name, side)),
                }
            }
            "cancelled" => {
                // Buy: "Refunded 12,345 coins": the coins tell how many were still unfilled. Sell: the items do.
                let left_of = |o: &super::model::Order| -> Option<i64> {
                    if o.side == Side::Sell {
                        return Some(amount);
                    }
                    let coins = ob.coins?;
                    let n = (coins / o.price).round() as i64;
                    ((n as f64 * o.price - coins).abs() <= (coins * 0.002).max(1.0)).then_some(n)
                };
                let found: Vec<_> =
                    candidates.iter().filter(|(_, o, base)| o.live() && left_of(o).is_some_and(|n| n >= 0 && n <= o.amount - base)).collect();
                match found.as_slice() {
                    [(f, o, _)] => {
                        let left = left_of(o).unwrap_or(0).min(o.amount);
                        fill_to(f, o, o.amount - left, &mut out);
                        out.push(Event::Cancelled { flip_id: f.id.clone(), order_id: o.id.clone() });
                        notes.push((
                            "warning",
                            format!("Your {} for {} was cancelled in game ({} unfilled); SkyBz has taken it off its books", side, f.product_id, left),
                        ));
                    }
                    [] => self.unplaced(notes, format!("A {} was cancelled in game that SkyBz cannot match to one of its own", side)),
                    _ => self.unplaced(notes, format!("A {} was cancelled in game and more than one of ours matches", side)),
                }
            }
            "claimed" => {
                // Prefer the order with exactly that much waiting; else the one with the most filled.
                let mut found: Vec<_> = candidates.iter().filter(|(_, o, _)| o.amount - o.claimed >= amount && amount > 0).collect();
                if let Some(p) = ob.price {
                    if found.len() > 1 {
                        found.retain(|(_, o, _)| (o.price - p).abs() <= (p * 0.02).max(0.1));
                    }
                }
                let exact: Vec<_> = found.iter().filter(|(_, o, _)| o.unclaimed() == amount).cloned().collect();
                let pick = if exact.len() == 1 {
                    exact.first().cloned()
                } else if found.len() == 1 {
                    found.first().cloned()
                } else {
                    None
                };
                match pick {
                    Some((f, o, _)) => {
                        fill_to(f, o, o.claimed + amount, &mut out);
                        out.push(Event::Claimed { flip_id: f.id.clone(), order_id: o.id.clone(), amount });
                        notes.push(("info", format!("{}x {} claimed in game by hand; counted", amount, f.product_id)));
                    }
                    None => self.unplaced(notes, format!("{}x {} claimed in game that SkyBz cannot match to one {} of its own", amount, name, side)),
                }
            }
            "setup" | "flipped" => {
                // Placed by the player: not ours, and never counted as ours. Manage Orders shows it next to ours.
                notes.push((
                    "info",
                    format!(
                        "A {} for {}x {} was placed by hand; SkyBz leaves it alone",
                        if ob.kind == "flipped" { "sell offer (Flip Order)" } else { side },
                        amount,
                        name
                    ),
                ));
            }
            _ => {}
        }
        out
    }

    fn unplaced(&mut self, notes: &mut Vec<Note>, why: String) {
        self.sync_wanted = true;
        notes.push(("warning", format!("{}; reading Manage Orders to settle it", why)));
    }

    /// Compares Manage Orders with our open orders. First the orders waiting on an unclear answer are settled; then
    /// new fills become events; an order gone two reads in a row is taken as cancelled or claimed by hand; and held
    /// items missing from the inventory are written off (sold or moved by hand).
    fn reconcile(&mut self, s: &SyncReport, open: &[&Flip], out: &mut Vec<Event>, notes: &mut Vec<Note>) {
        self.game_orders = Some((s.orders.len(), crate::util::now_ms()));
        let mut used = vec![false; s.orders.len()];
        let checks = std::mem::take(&mut self.checks);
        for (key, (fid, check)) in checks {
            let Some(f) = open.iter().find(|f| f.id == fid) else { continue };
            if key.starts_with("insta:") {
                out.push(Event::Released { flip_id: fid, order_id: String::new() });
                continue;
            }
            let Some(o) = f.order(&key) else { continue };
            let base = *self.state.bases.get(&o.id).unwrap_or(&0);
            let shown = self.name(&f.product_id);
            let at =
                |used: &[bool], side: Side, price: f64, amount: Option<i64>| find_game(&s.orders, used, side, price, amount, &shown, &f.product_id);
            let what = format!("{} {} at {:.1}", if o.side == Side::Buy { "buy order for" } else { "sell offer for" }, f.product_id, o.price);
            match check {
                Check::Place => match at(&used, o.side, o.price, Some(o.amount - base)) {
                    Some(i) => {
                        used[i] = true;
                        out.push(Event::Placed { flip_id: fid, order_id: o.id.clone() });
                        notes.push(("info", format!("The {} is in Manage Orders: placed", what)));
                    }
                    // A sell offer lists what was in the inventory, which can be fewer than asked: found at the
                    // price for fewer, it was placed for that many, and the rest is still to list.
                    None => match (o.side == Side::Sell).then(|| at(&used, o.side, o.price, None)).flatten() {
                        Some(i) if s.orders[i].amount < o.amount - base => {
                            used[i] = true;
                            out.push(Event::Shrunk { flip_id: fid.clone(), order_id: o.id.clone(), by: o.amount - base - s.orders[i].amount });
                            out.push(Event::Placed { flip_id: fid, order_id: o.id.clone() });
                            notes.push(("info", format!("The {} is in Manage Orders for {}: placed", what, s.orders[i].amount)));
                        }
                        _ => out.push(Event::Rejected { flip_id: fid, order_id: o.id.clone(), reason: "not in Manage Orders: not placed".into() }),
                    },
                },
                Check::Reprice { new_price } => {
                    if let Some(i) = at(&used, o.side, new_price, None) {
                        used[i] = true;
                        self.state.bases.insert(o.id.clone(), (o.amount - s.orders[i].amount).max(0));
                        self.dirty = true;
                        out.push(Event::Repriced { flip_id: fid, order_id: o.id.clone(), price: new_price });
                    } else if let Some(i) = at(&used, o.side, o.price, Some(o.amount - base)) {
                        used[i] = true;
                        out.push(Event::Released { flip_id: fid, order_id: o.id.clone() });
                    } else {
                        out.push(Event::Cancelled { flip_id: fid, order_id: o.id.clone() });
                        notes.push(("warning", format!("The {} was cancelled and not placed again; SkyBz carries on from there", what)));
                    }
                }
                Check::Cancel => match at(&used, o.side, o.price, Some(o.amount - base)) {
                    Some(i) => {
                        used[i] = true;
                        out.push(Event::Released { flip_id: fid, order_id: o.id.clone() });
                    }
                    None => out.push(Event::Cancelled { flip_id: fid, order_id: o.id.clone() }),
                },
                Check::Flip { sell_order_id, price } => {
                    if let Some(i) = at(&used, Side::Sell, price, Some(o.amount - base)) {
                        used[i] = true;
                        self.state.bases.insert(sell_order_id.clone(), 0);
                        self.dirty = true;
                        out.push(Event::Flipped { flip_id: fid, order_id: o.id.clone(), sell_order_id, price });
                    } else {
                        if let Some(i) = at(&used, o.side, o.price, Some(o.amount - base)) {
                            used[i] = true;
                        }
                        out.push(Event::Released { flip_id: fid, order_id: o.id.clone() });
                    }
                }
                Check::Release => out.push(Event::Released { flip_id: fid, order_id: o.id.clone() }),
            }
        }

        let mut seen_missing = HashMap::new();
        for f in open {
            for o in std::iter::once(&f.buy).chain(f.sells.iter()) {
                if o.state != super::model::OrderState::Open || o.pending {
                    continue;
                }
                let base = *self.state.bases.get(&o.id).unwrap_or(&0);
                let shown = self.name(&f.product_id);
                match find_game(&s.orders, &used, o.side, o.price, Some(o.amount - base), &shown, &f.product_id) {
                    Some(i) => {
                        used[i] = true;
                        let seen = base + s.orders[i].filled;
                        if seen > o.filled {
                            out.push(Event::Filled { flip_id: f.id.clone(), order_id: o.id.clone(), amount: seen - o.filled });
                        }
                    }
                    None => {
                        let n = self.missing.get(&o.id).copied().unwrap_or(0) + 1;
                        if n < 2 {
                            // Once could be a misread: look again at once rather than in a minute.
                            seen_missing.insert(o.id.clone(), n);
                            self.sync_wanted = true;
                            continue;
                        }
                        // Gone twice: cancelled or claimed by hand (perhaps while the game or SkyBz was off).
                        out.push(Event::Cancelled { flip_id: f.id.clone(), order_id: o.id.clone() });
                        if o.side == Side::Buy && o.unclaimed() > 0 {
                            out.push(Event::Claimed { flip_id: f.id.clone(), order_id: o.id.clone(), amount: o.unclaimed() });
                        }
                        // The inventory is read again next, to see whether those items are still there.
                        self.sync_wanted = true;
                        notes.push((
                            "warning",
                            format!(
                                "{} order for {} at {:.1} is not in Manage Orders: taken as cancelled or claimed by hand; its items are checked against the inventory",
                                if o.side == Side::Buy { "Buy" } else { "Sell" },
                                f.product_id,
                                o.price
                            ),
                        ));
                    }
                }
            }
        }
        self.missing = seen_missing;

        // Held items that are not in the inventory were sold, moved or used by hand. Skipped while the stash holds
        // anything (they may be there) and for flips with something in flight.
        let stash = self.heartbeat.as_ref().and_then(|(h, _)| h.stash).unwrap_or(0);
        if let (Some(inv), 0) = (&s.inventory, stash) {
            let mut by_product: HashMap<&str, Vec<&Flip>> = HashMap::new();
            for f in open {
                let busy = f.insta_pending || std::iter::once(&f.buy).chain(f.sells.iter()).any(|o| o.pending);
                if f.held > 0 && !busy {
                    by_product.entry(f.product_id.as_str()).or_default().push(f);
                }
            }
            let mut gone_now: HashMap<String, i64> = HashMap::new();
            for (pid, mut flips) in by_product {
                let shown = self.name(pid);
                let have: i64 = inv.iter().filter(|c| names_match(&c.name, &shown) || names_match(&c.name, pid)).map(|c| c.count).sum();
                let held: i64 = flips.iter().map(|f| f.held).sum();
                let mut gone = held - have;
                // Newest first: the oldest batches keep what is left.
                flips.sort_by_key(|f| std::cmp::Reverse(f.opened_at));
                for f in flips {
                    if gone <= 0 {
                        break;
                    }
                    let mut n = gone.min(f.held);
                    // A sell offer for this item that SkyBz does not know of (placed while it lost track) holds them:
                    // it is taken over, not written off.
                    let mut k = 0;
                    for (i, g) in s.orders.iter().enumerate() {
                        if n <= 0 {
                            break;
                        }
                        if used[i] || g.side != Side::Sell || g.amount > n || !(names_match(&g.name, &shown) || names_match(&g.name, pid)) {
                            continue;
                        }
                        used[i] = true;
                        k += 1;
                        out.push(Event::Adopted {
                            flip_id: f.id.clone(),
                            order_id: format!("{}-s{}", f.id, f.sells.len() + k),
                            price: g.price,
                            amount: g.amount,
                        });
                        notes.push((
                            "info",
                            format!("Found a sell offer for {}x {} at {:.1} in Manage Orders: tracking it", g.amount, shown, g.price),
                        ));
                        n -= g.amount;
                        gone -= g.amount;
                    }
                    if n <= 0 {
                        continue;
                    }
                    // Missing at two reads in a row before it is written off (an item can be on its way somewhere).
                    if self.gone_seen.get(&f.id).is_some_and(|prev| *prev > 0) {
                        out.push(Event::HeldGone { flip_id: f.id.clone(), amount: n });
                    } else {
                        gone_now.insert(f.id.clone(), n);
                        self.sync_wanted = true;
                    }
                    gone -= n;
                }
            }
            self.gone_seen = gone_now;
        }
    }
}

/// The first game order not yet matched with this side, price, product and (if given) amount.
fn find_game(orders: &[GameOrder], used: &[bool], side: Side, price: f64, amount: Option<i64>, shown: &str, product_id: &str) -> Option<usize> {
    orders.iter().enumerate().position(|(i, g)| {
        !used[i]
            && g.side == side
            && (g.price - price).abs() < PRICE_EPS
            && amount.is_none_or(|a| g.amount == a)
            && (names_match(&g.name, shown) || names_match(&g.name, product_id))
    })
}

/// "ENCHANTED_COPPER_BLOCK" ≈ "Enchanted Copper Block": compares ignoring case, spaces and underscores.
pub fn names_match(name: &str, product_id: &str) -> bool {
    let norm = |s: &str| s.chars().filter(|c| c.is_alphanumeric()).collect::<String>().to_ascii_lowercase();
    norm(name) == norm(product_id)
}

pub fn pretty(id: &str) -> String {
    // Hypixel's item list has no shards or essences; the game names them "Bonzo Shard", "Forest Essence".
    for prefix in ["SHARD_", "ESSENCE_"] {
        if let Some(rest) = id.strip_prefix(prefix) {
            return format!("{} {}", pretty(rest), pretty(prefix.trim_end_matches('_')));
        }
    }
    id.replace(':', "_")
        .split('_')
        .filter(|w| !w.is_empty())
        .map(|w| {
            let mut c = w.chars();
            match c.next() {
                Some(f) => f.to_uppercase().collect::<String>() + &c.as_str().to_lowercase(),
                None => String::new(),
            }
        })
        .collect::<Vec<_>>()
        .join(" ")
}

impl Flip {
    pub fn order(&self, id: &str) -> Option<&Order> {
        if self.buy.id == id {
            Some(&self.buy)
        } else {
            self.sells.iter().find(|s| s.id == id)
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::market::model::{Level, Product, Snapshot};
    use crate::market::tax::BazaarFlipper;
    use crate::orders::config::{Control, RiskConfig, RunMode};
    use crate::orders::manager::Manager;
    use crate::orders::model::{FlipState, OrderState};
    use std::sync::Arc;

    const ID: &str = "ENCHANTED_DIAMOND";

    fn snap() -> Snapshot {
        let mut products = HashMap::new();
        products.insert(
            ID.to_string(),
            Arc::new(Product {
                id: ID.into(),
                bids: vec![Level { amount: 5000, price: 100.0, orders: 3 }],
                asks: vec![Level { amount: 5000, price: 120.0, orders: 3 }],
                insta_sells_week: 168_000,
                insta_buys_week: 168_000,
                ..Default::default()
            }),
        );
        Snapshot { last_updated: 1, fetched_at: 1, products }
    }

    fn opp() -> crate::score::Opportunity {
        crate::orders::manager::tests_support::opp(ID, 100.1, 119.9)
    }

    fn live_manager() -> Manager {
        let mut m = Manager::new(
            Control { dry_run: false, ..Control::default() },
            RiskConfig { min_order_coins: 0.0, ..RiskConfig::default() },
            BazaarFlipper::None,
        );
        m.set_mode(RunMode::Running).unwrap();
        m
    }

    fn ok(seq: u64) -> ExecResult {
        ExecResult { seq, outcome: "done".into(), reason: None, filled: None, claimed: None, sold: None, coins: None, placed: None, sync: None }
    }

    /// Runs one manager step: queue its actions, let `answer` reply to each, apply the events.
    fn round(m: &mut Manager, x: &mut LiveExchange, now: i64, answer: &mut dyn FnMut(&Command) -> ExecResult) -> Vec<Command> {
        let acts = m.tick(now, &snap(), &[opp()], 1e9);
        for a in &acts {
            let f = m.flip(a.flip_id()).unwrap().clone();
            x.enqueue(a, &f, "Enchanted Diamond", now);
        }
        x.maybe_sync(now, false);
        let mut sent = Vec::new();
        while let Some(c) = x.next(now) {
            let r = answer(&c);
            let c = x.take_inflight(c.seq).unwrap();
            let flip = c.flip_id.as_deref().and_then(|id| m.flip(id)).cloned();
            let open: Vec<Flip> = m.open_flips().cloned().collect();
            let refs: Vec<&Flip> = open.iter().collect();
            let mut notes = Vec::new();
            for ev in x.translate(&c, &r, flip.as_ref(), &refs, &mut notes) {
                m.on_event(ev, now);
            }
            sent.push(c);
        }
        sent
    }

    #[test]
    fn a_whole_flip_through_the_executor() {
        let mut m = live_manager();
        let mut x = LiveExchange::new(LiveState::default());
        // Place the buy order.
        let sent = round(&mut m, &mut x, 0, &mut |c| ok(c.seq));
        assert_eq!(sent[0].kind, "place");
        assert_eq!(sent[0].name.as_deref(), Some("Enchanted Diamond"));
        assert!(sent[0].max_coins.unwrap() > 0.0);
        let f = m.open_flips().next().unwrap().clone();
        assert_eq!(f.buy.state, OrderState::Open);
        // A sync shows the buy order completely filled.
        let n = f.buy.amount;
        let sync = SyncReport {
            orders: vec![GameOrder { side: Side::Buy, name: "Enchanted Diamond".into(), price: f.buy.price, amount: n, filled: n }],
            purse: None,
            inventory: None,
        };
        let mut evs = Vec::new();
        x.reconcile(&sync, &[&f], &mut evs, &mut Vec::new());
        for ev in evs {
            m.on_event(ev, 1);
        }
        // Flip Order turns it into a sell offer: nothing is claimed into the inventory.
        let sent = round(&mut m, &mut x, 2, &mut |c| ok(c.seq));
        assert_eq!(sent[0].kind, "flip");
        assert_eq!(sent[0].amount, Some(n));
        assert!(sent[0].new_price.unwrap() > f.buy.price);
        let f = m.open_flips().next().unwrap().clone();
        assert_eq!((f.held, f.bought_items, f.sells.len(), f.sells[0].state), (0, n, 1, OrderState::Open));
        // A sync reads "Filled: 1000/1000" in Manage Orders.
        let f = m.open_flips().next().unwrap().clone();
        let sync = SyncReport {
            orders: vec![GameOrder { side: Side::Sell, name: "Enchanted Diamond".into(), price: f.sells[0].price, amount: n, filled: n }],
            purse: None,
            inventory: None,
        };
        let mut evs = Vec::new();
        x.reconcile(&sync, &[&f], &mut evs, &mut Vec::new());
        assert_eq!(evs.len(), 1);
        for ev in evs {
            m.on_event(ev, 4);
        }
        let sent = round(&mut m, &mut x, 5, &mut |c| ExecResult { claimed: Some(n), ..ok(c.seq) });
        assert_eq!((sent[0].kind.as_str(), sent[0].side), ("claim", Some(Side::Sell)));
        let _ = round(&mut m, &mut x, 6, &mut |c| ok(c.seq));
        // The batch is done (the product's next batch may already be buying).
        let done = m.flip(&f.id).unwrap();
        assert_eq!(done.state, FlipState::Done);
        assert!(done.realized() > 0.0);
    }

    fn seen(seq: u64, kind: &str, side: Side, amount: i64, coins: Option<f64>) -> Observation {
        Observation {
            session: "s1".into(),
            seq,
            kind: kind.into(),
            side: Some(side),
            name: Some("Enchanted Diamond".into()),
            amount: Some(amount),
            coins,
            price: None,
        }
    }

    /// Applies an observation the way the engine does.
    fn apply(m: &mut Manager, x: &mut LiveExchange, ob: &Observation, now: i64) -> Vec<Note> {
        let open: Vec<Flip> = m.open_flips().cloned().collect();
        let refs: Vec<&Flip> = open.iter().collect();
        let mut notes = Vec::new();
        if !x.accept(ob) {
            return notes;
        }
        for ev in x.observe(ob, &refs, &mut notes) {
            m.on_event(ev, now);
        }
        notes
    }

    fn placed_buy() -> (Manager, LiveExchange, Flip) {
        let mut m = live_manager();
        m.risk.max_per_product = 1;
        let mut x = LiveExchange::new(LiveState::default());
        round(&mut m, &mut x, 0, &mut |c| ok(c.seq));
        let f = m.open_flips().next().unwrap().clone();
        assert_eq!(f.buy.state, OrderState::Open);
        (m, x, f)
    }

    #[test]
    fn shards_and_essences_are_named_as_in_game() {
        assert_eq!(pretty("SHARD_BONZO"), "Bonzo Shard");
        assert_eq!(pretty("SHARD_SEA_ARCHER"), "Sea Archer Shard");
        assert_eq!(pretty("ESSENCE_FOREST"), "Forest Essence");
        assert_eq!(pretty("ENCHANTED_DIAMOND"), "Enchanted Diamond");
    }

    #[test]
    fn command_numbers_do_not_start_again_after_a_restart() {
        let a = LiveExchange::new(LiveState::default());
        assert!(a.next_seq > 1_000_000_000_000, "numbered from the clock, not from 1");
    }

    #[test]
    fn a_fill_notice_fills_the_order_at_once() {
        let (mut m, mut x, f) = placed_buy();
        apply(&mut m, &mut x, &seen(1, "filled", Side::Buy, f.buy.amount, None), 1);
        let g = m.flip(&f.id).unwrap();
        assert_eq!((g.buy.filled, g.buy.state), (f.buy.amount, OrderState::Filled));
        // The next step turns it into a sell offer.
        let sent = round(&mut m, &mut x, 2, &mut |c| ok(c.seq));
        assert_eq!(sent[0].kind, "flip");
    }

    #[test]
    fn a_buy_order_cancelled_by_hand_is_taken_off_the_books_with_its_fills() {
        let (mut m, mut x, f) = placed_buy();
        // 400 were still unfilled: the refund is 400 x the price.
        let refund = 400.0 * f.buy.price;
        let notes = apply(&mut m, &mut x, &seen(1, "cancelled", Side::Buy, 0, Some(refund.round())), 1);
        let g = m.flip(&f.id).unwrap();
        assert_eq!((g.buy.state, g.buy.filled), (OrderState::Cancelled, f.buy.amount - 400));
        assert!(notes.iter().any(|(_, n)| n.contains("cancelled in game")), "{:?}", notes);
        // A refund that fits none of ours asks for a sync instead of guessing.
        let notes = apply(&mut m, &mut x, &seen(2, "cancelled", Side::Buy, 0, Some(12_345.0)), 2);
        assert!(x.sync_wanted && notes.iter().any(|(_, n)| n.contains("cannot match")));
    }

    #[test]
    fn a_claim_by_hand_is_counted_once() {
        let (mut m, mut x, f) = placed_buy();
        apply(&mut m, &mut x, &seen(1, "filled", Side::Buy, f.buy.amount, None), 1);
        // The player claims 100 by hand before Flip Order runs.
        let ob = seen(2, "claimed", Side::Buy, 100, None);
        apply(&mut m, &mut x, &ob, 2);
        apply(&mut m, &mut x, &ob, 3);
        let g = m.flip(&f.id).unwrap();
        assert_eq!((g.buy.claimed, g.held), (100, 100));
        // An earlier number from the same session is not applied either.
        apply(&mut m, &mut x, &seen(1, "claimed", Side::Buy, 100, None), 4);
        assert_eq!(m.flip(&f.id).unwrap().buy.claimed, 100);
    }

    #[test]
    fn a_fill_notice_for_an_order_not_ours_asks_for_a_sync() {
        let (mut m, mut x, f) = placed_buy();
        apply(&mut m, &mut x, &seen(1, "filled", Side::Buy, 3, None), 1);
        assert_eq!(m.flip(&f.id).unwrap().buy.filled, 0);
        assert!(x.sync_wanted);
    }

    #[test]
    fn a_reprice_moves_the_in_game_base() {
        let mut m = live_manager();
        let mut x = LiveExchange::new(LiveState::default());
        round(&mut m, &mut x, 0, &mut |c| ok(c.seq));
        let f = m.open_flips().next().unwrap().clone();
        let a = Action::Reprice { flip_id: f.id.clone(), order_id: f.buy.id.clone(), product_id: ID.into(), side: Side::Buy, price: 100.5 };
        x.enqueue(&a, &f, "Enchanted Diamond", 10);
        let c = x.next(10).unwrap();
        assert_eq!((c.amount, c.game_filled), (Some(1000), Some(0)));
        // In game 300 had filled; the old order is cancelled and a new one for 700 placed.
        let r = ExecResult { filled: Some(300), claimed: Some(300), placed: Some(700), ..ok(c.seq) };
        let c = x.take_inflight(c.seq).unwrap();
        let evs = x.translate(&c, &r, Some(&f), &[], &mut Vec::new());
        assert!(matches!(evs[0], Event::Filled { amount: 300, .. }));
        assert!(matches!(evs.last().unwrap(), Event::Repriced { .. }));
        for ev in evs {
            m.on_event(ev, 10);
        }
        assert_eq!(x.state.bases[&f.buy.id], 300);
        // Later commands describe the new in-game order: 700 items, none of them filled yet.
        let f = m.open_flips().next().unwrap().clone();
        x.enqueue(
            &Action::Cancel { flip_id: f.id.clone(), order_id: f.buy.id.clone(), product_id: ID.into(), side: Side::Buy },
            &f,
            "Enchanted Diamond",
            11,
        );
        let c = x.next(11).unwrap();
        assert_eq!((c.amount, c.game_filled), (Some(700), Some(0)));
        // A sync then reads "Filled: 100/700" as 400 of our 1000.
        x.take_inflight(c.seq);
        let mut out = Vec::new();
        let mut f2 = f.clone();
        f2.buy.pending = false;
        let s = SyncReport {
            orders: vec![GameOrder { side: Side::Buy, name: "Enchanted Diamond".into(), price: 100.5, amount: 700, filled: 100 }],
            purse: None,
            inventory: None,
        };
        x.reconcile(&s, &[&f2], &mut out, &mut Vec::new());
        assert!(matches!(out[0], Event::Filled { amount: 100, .. }), "{:?}", out);
    }

    #[test]
    fn an_unclear_answer_is_settled_from_manage_orders_instead_of_stopping() {
        let mut m = live_manager();
        let mut x = LiveExchange::new(LiveState::default());
        let acts = m.tick(0, &snap(), &[opp()], 1e9);
        let f = m.open_flips().next().unwrap().clone();
        x.enqueue(&acts[0], &f, "Enchanted Diamond", 0);
        let c = x.next(0).unwrap();
        // Sent again (not a new one) until answered.
        assert_eq!(x.next(1000).unwrap().seq, c.seq);
        // "Unknown": no fault; Manage Orders is read next.
        let r = ExecResult { outcome: "unknown".into(), reason: Some("menu closed".into()), ..ok(c.seq) };
        let c2 = x.take_inflight(c.seq).unwrap();
        let mut notes = Vec::new();
        assert!(x.translate(&c2, &r, Some(&f), &[], &mut notes).is_empty());
        assert!(x.state.fault.is_none() && notes[0].1.contains("reading Manage Orders"));
        x.maybe_sync(10, true);
        assert_eq!(x.next(10).unwrap().kind, "sync");
        // The order is there: placed.
        let b = &f.buy;
        let there = SyncReport {
            orders: vec![GameOrder { side: Side::Buy, name: "Enchanted Diamond".into(), price: b.price, amount: b.amount, filled: 0 }],
            ..SyncReport::default()
        };
        let mut out = Vec::new();
        x.reconcile(&there, &[&f], &mut out, &mut Vec::new());
        assert!(matches!(&out[0], Event::Placed { order_id, .. } if *order_id == b.id), "{:?}", out);
    }

    #[test]
    fn an_order_with_no_answer_that_is_not_in_manage_orders_was_not_placed() {
        let mut m = live_manager();
        let mut x = LiveExchange::new(LiveState::default());
        let acts = m.tick(0, &snap(), &[opp()], 1e9);
        let f = m.open_flips().next().unwrap().clone();
        x.enqueue(&acts[0], &f, "Enchanted Diamond", 0);
        x.next(0).unwrap();
        // No answer in time (the game closed): no fault, and the read settles it.
        assert!(x.next(ANSWER_TIMEOUT_MS + 1).is_none());
        assert!(x.state.fault.is_none() && x.notes[0].1.contains("No answer"));
        x.maybe_sync(ANSWER_TIMEOUT_MS + 2, true);
        assert_eq!(x.next(ANSWER_TIMEOUT_MS + 2).unwrap().kind, "sync");
        let mut out = Vec::new();
        x.reconcile(&SyncReport::default(), &[&f], &mut out, &mut Vec::new());
        assert!(matches!(&out[0], Event::Rejected { reason, .. } if reason.contains("not placed")), "{:?}", out);
    }

    #[test]
    fn an_order_missing_from_the_game_twice_is_taken_as_handled_by_hand() {
        let mut m = live_manager();
        let mut x = LiveExchange::new(LiveState::default());
        round(&mut m, &mut x, 0, &mut |c| ok(c.seq));
        let f = m.open_flips().next().unwrap().clone();
        let empty = SyncReport::default();
        let mut out = Vec::new();
        x.reconcile(&empty, &[&f], &mut out, &mut Vec::new());
        // Once: looked at again straight away, nothing changed yet.
        assert!(out.is_empty() && x.sync_wanted);
        let mut notes = Vec::new();
        x.reconcile(&empty, &[&f], &mut out, &mut notes);
        assert!(x.state.fault.is_none());
        assert!(matches!(&out[0], Event::Cancelled { .. }), "{:?}", out);
        assert!(notes[0].1.contains("not in Manage Orders"));
    }

    fn cmd(kind: &str, f: &Flip, o: &Order) -> Command {
        Command {
            seq: 1,
            kind: kind.into(),
            flip_id: Some(f.id.clone()),
            order_id: Some(o.id.clone()),
            product_id: Some(f.product_id.clone()),
            name: Some("Enchanted Diamond".into()),
            side: Some(o.side),
            price: Some(o.price),
            new_price: Some(o.price - 1.0),
            amount: Some(o.amount),
            game_filled: Some(0),
            max_coins: None,
            new_order_id: None,
            extra: None,
            issued_at: 0,
        }
    }

    #[test]
    fn a_sell_offer_that_listed_fewer_is_shrunk_and_a_gone_claim_is_counted() {
        let mut x = LiveExchange::new(LiveState::default());
        let mut f = Flip {
            id: "F1".into(),
            product_id: "ENCHANTED_DIAMOND".into(),
            paper: false,
            state: FlipState::Selling,
            opened_at: 0,
            updated_at: 0,
            closed_at: None,
            close_reason: None,
            buy: Order::new("F1-b".into(), Side::Buy, 100.0, 100, 0),
            sells: Vec::new(),
            held: 0,
            bought_items: 100,
            bought_coins: 10_000.0,
            sold_items: 0,
            sold_coins: 0.0,
            expected_profit: 0.0,
            entry_margin: 0.0,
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
        let mut sell = Order::new("F1-s1".into(), Side::Sell, 200.0, 100, 0);
        sell.state = OrderState::Placing;
        f.sells.push(sell.clone());
        let r = ExecResult { placed: Some(60), ..ok(1) };
        let ev = x.translate(&cmd("place", &f, &sell), &r, Some(&f), &[], &mut Vec::new());
        assert!(matches!(ev.as_slice(), [Event::Shrunk { by: 40, .. }, Event::Placed { .. }]), "{:?}", ev);
        // A claim of an order no longer in Manage Orders: counted as claimed, not refused again and again.
        let mut sold = Order::new("F1-s2".into(), Side::Sell, 200.0, 15, 0);
        sold.state = OrderState::Filled;
        sold.filled = 15;
        sold.claimed = 4;
        f.sells.push(sold.clone());
        let r = ExecResult {
            outcome: "rejected".into(),
            reason: Some("sell offer for Enchanted Diamond at 200 is not in Manage Orders".into()),
            ..ok(1)
        };
        let ev = x.translate(&cmd("claim", &f, &sold), &r, Some(&f), &[], &mut Vec::new());
        assert!(matches!(ev.as_slice(), [Event::Claimed { amount: 11, .. }, Event::Released { .. }]), "{:?}", ev);
        // A listing refused twice with none in the inventory and an empty stash: written off the second time.
        let mut gone = Order::new("F1-s3".into(), Side::Sell, 200.0, 88, 0);
        gone.state = OrderState::Placing;
        f.sells.push(gone.clone());
        let r = ExecResult { outcome: "rejected".into(), reason: Some("none in your inventory".into()), ..ok(1) };
        let ev = x.translate(&cmd("place", &f, &gone), &r, Some(&f), &[], &mut Vec::new());
        assert!(matches!(ev.as_slice(), [Event::Rejected { .. }]), "{:?}", ev);
        let ev = x.translate(&cmd("place", &f, &gone), &r, Some(&f), &[], &mut Vec::new());
        assert!(matches!(ev.as_slice(), [Event::Rejected { .. }, Event::HeldGone { amount: 88, .. }]), "{:?}", ev);
        // Not while the stash holds some.
        let r = ExecResult { reason: Some("none in your inventory (the stash holds 12 items)".into()), ..r };
        for _ in 0..3 {
            let ev = x.translate(&cmd("place", &f, &gone), &r, Some(&f), &[], &mut Vec::new());
            assert!(matches!(ev.as_slice(), [Event::Rejected { .. }]), "{:?}", ev);
        }
        // Hypixel refused a re-bid part-way: settled from Manage Orders, not taken as unchanged.
        let r = ExecResult {
            outcome: "rejected".into(),
            reason: Some("Hypixel said: [Bazaar] You don't have the space required to claim that!".into()),
            ..ok(1)
        };
        let ev = x.translate(&cmd("reprice", &f, &f.buy.clone()), &r, Some(&f), &[], &mut Vec::new());
        assert!(ev.is_empty() && x.sync_wanted, "{:?}", ev);
        // A re-price of a sell offer no longer in Manage Orders (cancelled or sold by hand): taken off the books.
        let mut live = Order::new("F1-s4".into(), Side::Sell, 200.0, 50, 0);
        live.state = OrderState::Open;
        f.sells.push(live.clone());
        x.sync_wanted = false;
        let r = ExecResult {
            outcome: "rejected".into(),
            reason: Some("sell offer for Enchanted Diamond at 200 is not in Manage Orders".into()),
            ..ok(1)
        };
        let ev = x.translate(&cmd("reprice", &f, &live), &r, Some(&f), &[], &mut Vec::new());
        assert!(matches!(ev.as_slice(), [Event::Cancelled { .. }]) && x.sync_wanted, "{:?}", ev);
        // A listing or re-list that took in the flip's held items too: the order grows by as many.
        let mut more = Order::new("F1-s5".into(), Side::Sell, 200.0, 50, 0);
        more.state = OrderState::Placing;
        f.sells.push(more.clone());
        let r = ExecResult { placed: Some(80), ..ok(1) };
        let ev = x.translate(&cmd("place", &f, &more), &r, Some(&f), &[], &mut Vec::new());
        assert!(matches!(ev.as_slice(), [Event::Grown { by: 30, .. }, Event::Placed { .. }]), "{:?}", ev);
        let ev = x.translate(&cmd("reprice", &f, &more), &r, Some(&f), &[], &mut Vec::new());
        assert!(matches!(ev.as_slice(), [Event::Grown { by: 30, .. }, Event::Repriced { .. }]), "{:?}", ev);
    }

    #[test]
    fn a_sell_offer_that_timed_out_and_listed_fewer_is_found_as_placed() {
        let mut m = live_manager();
        let mut x = LiveExchange::new(LiveState::default());
        round(&mut m, &mut x, 0, &mut |c| ok(c.seq));
        let mut f = m.open_flips().next().unwrap().clone();
        let mut sell = Order::new(format!("{}-s1", f.id), Side::Sell, 130.0, 40, 0);
        sell.state = OrderState::Placing;
        sell.pending = true;
        f.sells.push(sell.clone());
        x.check(&f.id, &sell.id, Check::Place);
        let g = GameOrder { side: Side::Sell, name: "Enchanted Diamond".into(), price: 130.0, amount: 30, filled: 0 };
        let s = SyncReport { orders: vec![g], ..SyncReport::default() };
        let mut out = Vec::new();
        x.reconcile(&s, &[&f], &mut out, &mut Vec::new());
        assert!(matches!(out.as_slice(), [Event::Shrunk { by: 10, .. }, Event::Placed { .. }]), "{:?}", out);
    }

    #[test]
    fn held_items_missing_from_the_inventory_are_written_off() {
        let mut m = live_manager();
        let mut x = LiveExchange::new(LiveState::default());
        round(&mut m, &mut x, 0, &mut |c| ok(c.seq));
        let mut f = m.open_flips().next().unwrap().clone();
        f.buy.state = OrderState::Cancelled;
        f.buy.filled = 40;
        f.buy.claimed = 40;
        f.held = 40;
        let s = SyncReport { inventory: Some(vec![ItemCount { name: "Enchanted Diamond".into(), count: 15 }]), ..SyncReport::default() };
        // Missing at one read: read again first.
        let mut out = Vec::new();
        x.reconcile(&s, &[&f], &mut out, &mut Vec::new());
        assert!(out.is_empty() && x.sync_wanted, "{:?}", out);
        let mut out = Vec::new();
        x.reconcile(&s, &[&f], &mut out, &mut Vec::new());
        assert!(matches!(out.as_slice(), [Event::HeldGone { amount: 25, .. }]), "{:?}", out);
        // A sell offer SkyBz did not know of holds them: taken over instead of written off.
        let mut x2 = LiveExchange::new(LiveState::default());
        let g = GameOrder { side: Side::Sell, name: "Enchanted Diamond".into(), price: 130.0, amount: 25, filled: 3 };
        let s2 = SyncReport { orders: vec![g], ..s.clone() };
        let mut out = Vec::new();
        x2.reconcile(&s2, &[&f], &mut out, &mut Vec::new());
        assert!(matches!(out.as_slice(), [Event::Adopted { amount: 25, .. }]), "{:?}", out);
        // Not while the stash holds something: the items may be there.
        x.heartbeat(Heartbeat { stash: Some(3), ..Heartbeat::default() }, 0);
        let mut out = Vec::new();
        x.reconcile(&s, &[&f], &mut out, &mut Vec::new());
        assert!(out.is_empty(), "{:?}", out);
    }

    #[test]
    fn readiness_needs_a_fresh_heartbeat_in_skyblock_with_the_executor_on() {
        let mut x = LiveExchange::new(LiveState::default());
        assert!(!x.ready(0));
        x.heartbeat(Heartbeat { mode: "off".into(), skyblock: true, ..Heartbeat::default() }, 0);
        assert!(!x.ready(0));
        x.heartbeat(Heartbeat { mode: "assist".into(), skyblock: true, purse: Some(5e6), ..Heartbeat::default() }, 0);
        assert!(x.ready(1000));
        assert!(!x.ready(HEARTBEAT_STALE_MS + 1));
        assert_eq!(x.purse(), Some(5e6));
        assert!(names_match("Enchanted Diamond", "ENCHANTED_DIAMOND"));
    }

    /// The JSON the mod sends (Gson writes record components by name and leaves out nulls) reads as expected, and
    /// commands come out with the names the mod reads.
    #[test]
    fn speaks_the_mods_json() {
        let hb: Heartbeat = serde_json::from_str(
            r#"{"mode":"assist","purse":4.825E7,"player":"Steve","skyblock":true,"cookie":true,"version":"0.1.0","fillHints":3,"busy":false,"message":"ready"}"#,
        )
        .unwrap();
        assert_eq!((hb.mode.as_str(), hb.purse, hb.fill_hints), ("assist", Some(48_250_000.0), 3));
        let r: ExecResult = serde_json::from_str(
            r#"{"seq":7,"outcome":"done","filled":300,"claimed":300,"placed":700,"sync":{"orders":[{"side":"buy","name":"Enchanted Diamond","price":100.5,"amount":700,"filled":0}],"purse":1.0E7}}"#,
        )
        .unwrap();
        assert_eq!((r.seq, r.filled, r.placed), (7, Some(300), Some(700)));
        assert_eq!(r.sync.unwrap().orders[0].side, Side::Buy);
        let mut m = live_manager();
        let acts = m.tick(0, &snap(), &[opp()], 1e9);
        let f = m.open_flips().next().unwrap().clone();
        let mut x = LiveExchange::new(LiveState::default());
        x.enqueue(&acts[0], &f, "Enchanted Diamond", 5);
        let v = serde_json::to_value(x.next(5).unwrap()).unwrap();
        for k in
            ["seq", "kind", "flipId", "orderId", "productId", "name", "side", "price", "newPrice", "amount", "gameFilled", "maxCoins", "issuedAt"]
        {
            assert!(v.get(k).is_some(), "missing {}", k);
        }
        assert_eq!(v["side"], "buy");
    }
}
