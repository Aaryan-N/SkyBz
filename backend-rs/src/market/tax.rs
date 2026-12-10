//! Bazaar sales tax and order slots by Bazaar Flipper level. Tax is taken when a sell offer's coins are claimed.
//! Mirrors `dev.skybz.shared.market.BazaarTax` in Java.

use serde::{Deserialize, Serialize};

/// Prices on the Bazaar move in steps of 0.1 coins.
pub const TICK: f64 = 0.1;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize, Deserialize)]
pub enum BazaarFlipper {
    /// No upgrade: 1.25% tax, 14 order slots.
    None,
    /// Level I (free): 1.125% tax, 21 order slots.
    One,
    /// Level II: 1% tax, 28 order slots.
    Two,
}

impl BazaarFlipper {
    pub fn from_level(level: i64) -> BazaarFlipper {
        match level {
            l if l >= 2 => BazaarFlipper::Two,
            1 => BazaarFlipper::One,
            _ => BazaarFlipper::None,
        }
    }

    pub fn tax_rate(self) -> f64 {
        match self {
            BazaarFlipper::None => 0.0125,
            BazaarFlipper::One => 0.01125,
            BazaarFlipper::Two => 0.01,
        }
    }

    pub fn order_slots(self) -> u32 {
        match self {
            BazaarFlipper::None => 14,
            BazaarFlipper::One => 21,
            BazaarFlipper::Two => 28,
        }
    }

    /// Coins received per item sold at `price`, after tax.
    pub fn proceeds(self, price: f64) -> f64 {
        price * (1.0 - self.tax_rate())
    }

    /// Profit per item buying at `buy` and selling at `sell`, after tax.
    pub fn net_per_item(self, buy: f64, sell: f64) -> f64 {
        self.proceeds(sell) - buy
    }
}

/// Rounds to the 0.1-coin grid, so floating-point noise never reaches the game.
pub fn to_tick(price: f64) -> f64 {
    (price * 10.0).round() / 10.0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rates_and_slots() {
        assert_eq!(BazaarFlipper::from_level(0).tax_rate(), 0.0125);
        assert_eq!(BazaarFlipper::from_level(1).order_slots(), 21);
        assert_eq!(BazaarFlipper::from_level(5), BazaarFlipper::Two);
    }

    #[test]
    fn net_matches_the_java_side() {
        // Same case as BazaarTaxTest: 1379.2 * 0.9875 - 1260.3 = 101.66
        assert!((BazaarFlipper::None.net_per_item(1260.3, 1379.2) - 101.66).abs() < 1e-6);
        assert!(BazaarFlipper::None.net_per_item(100.0, 101.0) < 0.0);
        assert_eq!(to_tick(1260.2 + 0.1), 1260.3);
    }
}
