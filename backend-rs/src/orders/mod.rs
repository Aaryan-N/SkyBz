//! The order manager: runs flips (buy order → claim → sell offer → claim) inside the risk limits, against an
//! exchange: the paper exchange (dry run, the default) or the live exchange, which hands each action to the in-game
//! executor in the mod. Layout:
//! - `model`: orders, flips, the actions the manager asks for and the events the exchange answers with;
//! - `config`: run mode, kill switch, dry run, risk limits;
//! - `manager`: the pure decision logic (no clock, no I/O);
//! - `paper`: the simulated exchange;
//! - `live`: the queue of commands for the in-game executor and the translation of its reports;
//! - `engine`: the async wrapper that feeds snapshots in and persists the results.

pub mod config;
pub mod engine;
pub mod live;
pub mod manager;
pub mod model;
pub mod paper;
