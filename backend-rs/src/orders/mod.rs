//! The order manager: runs flips (buy order → claim → sell offer → claim) inside the risk limits, against an
//! exchange. Only the paper exchange exists so far, and dry run is the default; the in-game executor comes with the
//! mod. Layout:
//! - `model`: orders, flips, the actions the manager asks for and the events the exchange answers with;
//! - `config`: run mode, kill switch, dry run, risk limits;
//! - `manager`: the pure decision logic (no clock, no I/O);
//! - `paper`: the simulated exchange;
//! - `engine`: the async wrapper that feeds snapshots in and persists the results.

pub mod config;
pub mod engine;
pub mod manager;
pub mod model;
pub mod paper;
