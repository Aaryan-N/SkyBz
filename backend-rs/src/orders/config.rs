//! Run control and risk limits. Both are runtime settings: stored in Postgres, changed from Discord or the dashboard,
//! and every change goes to the audit log.

use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Debug, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum RunMode {
    /// Touches nothing: open orders stay as they are.
    Stopped,
    /// Opens new flips and manages open ones.
    Running,
    /// Opens nothing new; keeps managing and selling what is open (winding down).
    Paused,
    /// Empties Manage Orders: opens nothing new, cancels what is left of every buy order, sells everything bought
    /// (still at the best price above break-even, as usual) and collects it all; then stops by itself.
    Liquidating,
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct Control {
    pub mode: RunMode,
    /// The kill switch: cancels every open order and blocks everything until it is reset.
    pub killed: bool,
    pub kill_reason: Option<String>,
    pub killed_at: Option<i64>,
    /// Paper trading (the default). Live trading needs the in-game executor connected and is switched on only by an
    /// explicit command with no flips open.
    pub dry_run: bool,
}

impl Default for Control {
    fn default() -> Self {
        Control { mode: RunMode::Stopped, killed: false, kill_reason: None, killed_at: None, dry_run: true }
    }
}

#[derive(Clone, Debug, Serialize, Deserialize, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct RiskConfig {
    /// Most coins tied up at once (live buy orders plus the cost of unsold items).
    pub budget_cap: f64,
    /// Most coins in one product.
    pub per_item_cap: f64,
    /// Most live orders, also capped by your Bazaar Flipper slots.
    pub max_open_orders: u32,
    /// When not empty, only these products.
    pub whitelist: Vec<String>,
    pub blacklist: Vec<String>,
    /// Minimum items per hour on the slower side.
    pub min_items_per_hour: f64,
    /// Minimum profit after tax as a fraction of the buy price, when opening and when repricing a buy order.
    pub min_margin: f64,
    /// Highest manipulation risk to open a flip.
    pub max_risk: f64,
    /// Smallest buy order worth placing, in coins.
    pub min_order_coins: f64,
    /// Sell at market once the best price we could list at, after tax, is this fraction below what we paid.
    pub stop_loss_pct: f64,
    /// Wait this long before trading a product again after a loss...
    pub loss_cooldown_minutes: f64,
    /// ...and this long after any flip on it.
    pub product_cooldown_minutes: f64,
    /// Cancel a buy order this old (what it bought is still sold).
    pub max_buy_hours: f64,
    /// After this long, a sell offer may be repriced below break-even (down to the stop-loss).
    pub max_sell_hours: f64,
    /// Minimum seconds between reprices of one order.
    pub reprice_interval_seconds: f64,
    /// Most re-bids per buy order; 0 for no cap. Every re-bid is a new buy order to Hypixel, so it counts against the
    /// daily limit again. Sell offers are re-listed as often as the market needs.
    pub max_reprices: u32,
    /// Re-bid only while the margin at the new price is at least this share of the margin the flip opened with (and
    /// never below `min_margin`); 0 turns it off. Stops a bidding war from walking a good flip down to the floor.
    pub rebid_margin_share: f64,
    /// New flips opened per market update at most.
    pub max_new_per_update: u32,
    /// Coins placed in buy orders and sell offers per day, re-bids and re-lists included (Hypixel's limit is 15B,
    /// counted when an order or offer is set up, reset at 00:00 GMT; Flip Order and instant sells don't count).
    pub daily_buy_cap: f64,
    /// Share of the daily cap kept for sell offers: buying stops when only this much is left, so what was bought can
    /// still be listed and re-listed until the limit resets.
    pub sell_reserve_share: f64,
    /// Turn filled buy orders into sell offers with Hypixel's Flip Order instead of claiming and relisting.
    pub use_flip_order: bool,
    /// Positions open at once in one product: a new buy order can go up while earlier batches are still selling.
    pub max_per_product: u32,
    /// Largest buy order, in items. Partly filled orders that are cancelled must be claimed into the inventory
    /// (about 2,240 items of a 64-stack item fit), so smaller orders mean fewer claim trips.
    pub max_order_items: f64,
}

impl Default for RiskConfig {
    fn default() -> Self {
        RiskConfig {
            budget_cap: 100_000_000.0,
            per_item_cap: 10_000_000.0,
            max_open_orders: 14,
            whitelist: Vec::new(),
            blacklist: Vec::new(),
            min_items_per_hour: 20.0,
            min_margin: 0.02,
            max_risk: 0.4,
            min_order_coins: 100_000.0,
            stop_loss_pct: 0.1,
            loss_cooldown_minutes: 60.0,
            product_cooldown_minutes: 5.0,
            max_buy_hours: 6.0,
            max_sell_hours: 24.0,
            reprice_interval_seconds: 20.0,
            max_reprices: 10,
            rebid_margin_share: 0.7,
            max_new_per_update: 2,
            daily_buy_cap: 15_000_000_000.0,
            sell_reserve_share: 0.15,
            use_flip_order: true,
            max_per_product: 2,
            max_order_items: 71_680.0,
        }
    }
}

impl RiskConfig {
    /// The starting limits for live trading: small and slow on purpose. Real coins are at stake, the executor is new
    /// and every action is a click in Hypixel's menus. At most 20M in play over 6 order slots (a position uses one
    /// slot buying and one selling), one new position per update, wider margins, a tighter stop-loss, re-bids at
    /// most once a minute and four times per order, and orders small enough to claim by hand. Raise them once fills look right.
    pub fn live_default() -> RiskConfig {
        RiskConfig {
            budget_cap: 20_000_000.0,
            per_item_cap: 4_000_000.0,
            max_open_orders: 6,
            whitelist: Vec::new(),
            blacklist: Vec::new(),
            min_items_per_hour: 60.0,
            min_margin: 0.04,
            max_risk: 0.2,
            min_order_coins: 250_000.0,
            stop_loss_pct: 0.06,
            loss_cooldown_minutes: 180.0,
            product_cooldown_minutes: 15.0,
            max_buy_hours: 3.0,
            max_sell_hours: 12.0,
            reprice_interval_seconds: 60.0,
            max_reprices: 20,
            rebid_margin_share: 0.7,
            max_new_per_update: 1,
            daily_buy_cap: 100_000_000.0,
            sell_reserve_share: 0.15,
            use_flip_order: true,
            max_per_product: 2,
            max_order_items: 4_480.0,
        }
    }

    /// Problems with the values, in plain words. Empty when valid.
    pub fn validate(&self) -> Vec<String> {
        let mut p = Vec::new();
        let mut positive = |name: &str, v: f64| {
            if !(v.is_finite() && v > 0.0) {
                p.push(format!("{} must be above 0", name));
            }
        };
        positive("budgetCap", self.budget_cap);
        positive("perItemCap", self.per_item_cap);
        positive("maxBuyHours", self.max_buy_hours);
        positive("maxSellHours", self.max_sell_hours);
        positive("dailyBuyCap", self.daily_buy_cap);
        if self.per_item_cap > self.budget_cap {
            p.push("perItemCap cannot be above budgetCap".into());
        }
        if self.daily_buy_cap > 15_000_000_000.0 {
            p.push("dailyBuyCap cannot be above Hypixel's 15B daily limit".into());
        }
        if self.max_open_orders == 0 || self.max_open_orders > 28 {
            p.push("maxOpenOrders must be 1 to 28".into());
        }
        if self.max_per_product == 0 || self.max_per_product > 14 {
            p.push("maxPerProduct must be 1 to 14".into());
        }
        if !(self.max_order_items >= 1.0 && self.max_order_items <= 71_680.0) {
            p.push("maxOrderItems must be 1 to 71,680 (Hypixel's largest order)".into());
        }
        if !(0.01..=0.9).contains(&self.stop_loss_pct) {
            p.push("stopLossPct must be between 0.01 and 0.9".into());
        }
        if !(0.0..=1.0).contains(&self.max_risk) {
            p.push("maxRisk must be between 0 and 1".into());
        }
        if !(0.0..1.0).contains(&self.min_margin) {
            p.push("minMargin must be between 0 and 1".into());
        }
        if !(0.0..=0.9).contains(&self.sell_reserve_share) {
            p.push("sellReserveShare must be between 0 and 0.9".into());
        }
        if !(0.0..=1.0).contains(&self.rebid_margin_share) {
            p.push("rebidMarginShare must be between 0 and 1".into());
        }
        for (name, v) in [
            ("minItemsPerHour", self.min_items_per_hour),
            ("minOrderCoins", self.min_order_coins),
            ("lossCooldownMinutes", self.loss_cooldown_minutes),
            ("productCooldownMinutes", self.product_cooldown_minutes),
            ("repriceIntervalSeconds", self.reprice_interval_seconds),
        ] {
            if !(v.is_finite() && v >= 0.0) {
                p.push(format!("{} cannot be negative", name));
            }
        }
        p
    }

    /// Reads risk limits as saved, with `defaults` (the mode's own) for anything unreadable. Settings saved before
    /// re-bids counted against the daily cap (no `rebidMarginShare` yet) with re-bids uncapped (`maxReprices` 0) get
    /// the mode's default cap once; true when that happened, so the caller saves them back. A 0 chosen afterwards is
    /// kept.
    pub fn from_saved(v: serde_json::Value, defaults: RiskConfig) -> (RiskConfig, bool) {
        let before_share = v.get("rebidMarginShare").is_none();
        let Ok(mut r) = serde_json::from_value::<RiskConfig>(v) else { return (defaults, false) };
        let upgraded = before_share && r.max_reprices == 0;
        if upgraded {
            r.max_reprices = defaults.max_reprices;
        }
        (r, upgraded)
    }

    /// Product ids upper-cased and de-duplicated.
    pub fn normalized(mut self) -> RiskConfig {
        for list in [&mut self.whitelist, &mut self.blacklist] {
            for id in list.iter_mut() {
                *id = id.trim().to_uppercase();
            }
            list.retain(|s| !s.is_empty());
            list.sort();
            list.dedup();
        }
        self
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn defaults_are_valid_and_safe() {
        assert!(RiskConfig::default().validate().is_empty());
        let live = RiskConfig::live_default();
        assert!(live.validate().is_empty());
        assert!(live.budget_cap <= 20_000_000.0 && live.max_open_orders <= 6 && live.daily_buy_cap <= 100_000_000.0);
        assert!(live.max_order_items <= 4_480.0 && live.use_flip_order);
        assert!(live.max_reprices > 0 && RiskConfig::default().max_reprices > 0, "re-bids are capped by default");
        let c = Control::default();
        assert!(c.dry_run);
        assert_eq!(c.mode, RunMode::Stopped);
    }

    #[test]
    fn uncapped_re_bids_saved_before_the_cap_get_it_once() {
        let old = serde_json::json!({ "budgetCap": 5e7, "perItemCap": 5e6, "maxReprices": 0 });
        let (r, up) = RiskConfig::from_saved(old, RiskConfig::live_default());
        assert!(up);
        assert_eq!((r.max_reprices, r.budget_cap), (RiskConfig::live_default().max_reprices, 5e7));
        // A cap already set is kept.
        let (r, up) = RiskConfig::from_saved(serde_json::json!({ "maxReprices": 7 }), RiskConfig::default());
        assert!(!up);
        assert_eq!(r.max_reprices, 7);
        // 0 chosen after the change (rebidMarginShare saved with it) means no cap, as asked.
        let (r, up) = RiskConfig::from_saved(serde_json::json!({ "maxReprices": 0, "rebidMarginShare": 0.7 }), RiskConfig::default());
        assert!(!up);
        assert_eq!(r.max_reprices, 0);
        // Unreadable: the mode's defaults.
        let (r, up) = RiskConfig::from_saved(serde_json::json!("nonsense"), RiskConfig::live_default());
        assert!(!up);
        assert_eq!(r, RiskConfig::live_default());
    }

    #[test]
    fn bad_values_are_explained() {
        let r = RiskConfig {
            per_item_cap: 2e8,
            stop_loss_pct: 0.0,
            daily_buy_cap: 2e10,
            rebid_margin_share: 1.5,
            sell_reserve_share: 1.0,
            ..RiskConfig::default()
        };
        let p = r.validate();
        assert!(p.iter().any(|s| s.contains("rebidMarginShare")));
        assert!(p.iter().any(|s| s.contains("sellReserveShare")));
        assert!(p.contains(&"perItemCap cannot be above budgetCap".to_string()));
        assert!(p.contains(&"stopLossPct must be between 0.01 and 0.9".to_string()));
        assert!(p.iter().any(|s| s.contains("15B")));
        let r = RiskConfig { whitelist: vec![" enchanted_diamond".into(), "ENCHANTED_DIAMOND".into(), "".into()], ..RiskConfig::default() };
        assert_eq!(r.normalized().whitelist, vec!["ENCHANTED_DIAMOND".to_string()]);
    }
}
