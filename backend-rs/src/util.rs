//! Clock and random identifiers. Only the edges of the program read the clock: market, scoring and order logic take
//! `now` as an argument so the backtester can replay history without look-ahead.

use rand::RngCore;
use std::time::{SystemTime, UNIX_EPOCH};

pub fn now_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as i64).unwrap_or(0)
}

/// Random lower-case hex of `bytes` random bytes.
pub fn hex_id(bytes: usize) -> String {
    let mut b = vec![0u8; bytes];
    rand::rngs::OsRng.fill_bytes(&mut b);
    hex::encode(b)
}
