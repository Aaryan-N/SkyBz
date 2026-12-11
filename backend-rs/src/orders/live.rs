//! The live exchange: what the order manager asks for goes, one command at a time, to the in-game executor (the mod),
//! which carries it out in Hypixel's Bazaar menus and reports what it saw. Those reports become the same events the
//! paper exchange produces, so the manager runs unchanged.
//!
//! Fail closed: a command with no answer, an answer the executor isn't sure about ("unknown"), or one of our orders
//! that has gone missing from Manage Orders sets a fault. While there is a fault nothing more is sent until the
//! operator has looked and resumed.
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
    pub dirty: bool,
    /// Product id → the name the game shows (from Hypixel's items list); missing ones use the id prettified.
    pub names: HashMap<String, String>,
    /// The last observation applied: (session, seq).
    last_observation: Option<(String, u64)>,
    /// When the last sync answer came, for the status page.
    pub synced_at: i64,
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

    /// Clears a fault; the command in flight (if any) is dropped and its order left pending until the next sync.
    pub fn resume(&mut self) {
        self.state.fault = None;
        self.inflight = None;
        self.sync_wanted = true;
        self.missing.clear();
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
            issued_at: now,
        };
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
                let why = format!("no answer from the executor for command {} ({}) in {} s", c.seq, c.kind, ANSWER_TIMEOUT_MS / 1000);
                self.fault(why);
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
            let why = format!(
                "the executor could not tell whether {} {} worked: {}. Check Manage Orders in game, then resume",
                c.kind,
                c.name.as_deref().unwrap_or(""),
                r.reason.as_deref().unwrap_or("no reason given")
            );
            self.fault(why.clone());
            notes.push(("error", why));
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
            (_, "rejected") => {
                out.push(Event::Rejected { flip_id: fid, order_id: oid, reason: r.reason.clone().unwrap_or_else(|| "refused in game".into()) })
            }
            ("place", "done") => out.push(Event::Placed { flip_id: fid, order_id: oid }),
            ("flip", "done") => out.push(Event::Flipped {
                flip_id: fid,
                order_id: oid,
                sell_order_id: c.new_order_id.clone().unwrap_or_default(),
                price: c.new_price.unwrap_or(o.price),
            }),
            ("reprice", "done") => {
                // The new in-game order is for what was left: base = our amount minus its amount.
                let base = match r.placed {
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

    /// Compares Manage Orders with our open orders: new fills become events; an order that is gone twice in a row
    /// is a fault (someone cancelled or claimed it by hand, or it was never placed).
    fn reconcile(&mut self, s: &SyncReport, open: &[&Flip], out: &mut Vec<Event>, notes: &mut Vec<Note>) {
        let mut used = vec![false; s.orders.len()];
        let mut seen_missing = HashMap::new();
        for f in open {
            for o in std::iter::once(&f.buy).chain(f.sells.iter()) {
                if o.state != super::model::OrderState::Open || o.pending {
                    continue;
                }
                let base = *self.state.bases.get(&o.id).unwrap_or(&0);
                let shown = self.name(&f.product_id);
                let name = |g: &GameOrder| names_match(&g.name, &shown) || names_match(&g.name, &f.product_id);
                let found =
                    s.orders.iter().enumerate().find(|(i, g)| {
                        !used[*i] && g.side == o.side && (g.price - o.price).abs() < PRICE_EPS && g.amount == o.amount - base && name(g)
                    });
                match found {
                    Some((i, g)) => {
                        used[i] = true;
                        let seen = base + g.filled;
                        if seen > o.filled {
                            out.push(Event::Filled { flip_id: f.id.clone(), order_id: o.id.clone(), amount: seen - o.filled });
                        }
                    }
                    None => {
                        let n = self.missing.get(&o.id).copied().unwrap_or(0) + 1;
                        seen_missing.insert(o.id.clone(), n);
                        if n >= 2 {
                            let why = format!(
                                "{} order for {} at {:.1} is not in Manage Orders (cancelled or claimed by hand?)",
                                if o.side == Side::Buy { "Buy" } else { "Sell" },
                                f.product_id,
                                o.price
                            );
                            self.fault(why.clone());
                            notes.push(("error", why));
                        }
                    }
                }
            }
        }
        self.missing = seen_missing;
    }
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
        };
        x.reconcile(&s, &[&f2], &mut out, &mut Vec::new());
        assert!(matches!(out[0], Event::Filled { amount: 100, .. }), "{:?}", out);
    }

    #[test]
    fn faults_stop_everything_until_resumed() {
        let mut m = live_manager();
        let mut x = LiveExchange::new(LiveState::default());
        let acts = m.tick(0, &snap(), &[opp()], 1e9);
        let f = m.open_flips().next().unwrap().clone();
        x.enqueue(&acts[0], &f, "Enchanted Diamond", 0);
        let c = x.next(0).unwrap();
        // Sent again (not a new one) until answered.
        assert_eq!(x.next(1000).unwrap().seq, c.seq);
        // "Unknown": a fault; nothing more is sent.
        let r = ExecResult { outcome: "unknown".into(), reason: Some("menu closed".into()), ..ok(c.seq) };
        let c2 = x.take_inflight(c.seq).unwrap();
        let mut notes = Vec::new();
        assert!(x.translate(&c2, &r, Some(&f), &[], &mut notes).is_empty());
        assert!(x.state.fault.is_some() && !notes.is_empty());
        x.maybe_sync(0, true);
        assert!(x.next(2000).is_none());
        x.resume();
        assert!(x.state.fault.is_none());
        // No answer in time: a fault too.
        x.maybe_sync(3000, true);
        let c = x.next(3000).unwrap();
        assert_eq!(c.kind, "sync");
        assert!(x.next(3000 + ANSWER_TIMEOUT_MS + 1).is_none());
        assert!(x.state.fault.as_deref().unwrap().contains("no answer"));
    }

    #[test]
    fn an_order_missing_from_the_game_twice_is_a_fault() {
        let mut m = live_manager();
        let mut x = LiveExchange::new(LiveState::default());
        round(&mut m, &mut x, 0, &mut |c| ok(c.seq));
        let f = m.open_flips().next().unwrap().clone();
        let empty = SyncReport::default();
        x.reconcile(&empty, &[&f], &mut Vec::new(), &mut Vec::new());
        assert!(x.state.fault.is_none());
        let mut notes = Vec::new();
        x.reconcile(&empty, &[&f], &mut Vec::new(), &mut notes);
        assert!(x.state.fault.is_some());
        assert!(notes[0].1.contains("not in Manage Orders"));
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
