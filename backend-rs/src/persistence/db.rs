//! Pool, migrations and availability flag (ported from SkyFlip's `Database`). A database outage degrades history
//! and ledger features instead of stopping the market engine; the order manager refuses live trading without it.

use deadpool_postgres::{Manager, ManagerConfig, Pool, RecyclingMethod};
use std::str::FromStr;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;
use tokio_postgres::NoTls;

/// Migrations, applied by version with Flyway's bookkeeping (`flyway_schema_history`), so Flyway itself could take
/// over the same database. Never edit an applied script: add a new version.
const MIGRATIONS: [(&str, &str, &str, &str); 3] = [
    ("1", "initial schema", "V1__initial_schema.sql", include_str!("../../resources/db/migration/V1__initial_schema.sql")),
    ("2", "bazaar history", "V2__bazaar_history.sql", include_str!("../../resources/db/migration/V2__bazaar_history.sql")),
    ("3", "orders", "V3__orders.sql", include_str!("../../resources/db/migration/V3__orders.sql")),
];

/// Flyway's checksum: CRC32 over the script's lines without their line terminators (BOM stripped).
pub fn flyway_checksum(script: &str) -> i32 {
    let mut h = crc32fast::Hasher::new();
    let s = script.strip_prefix('\u{feff}').unwrap_or(script);
    let mut rest = s;
    while !rest.is_empty() {
        let (line, next) = match rest.find(['\n', '\r']) {
            Some(i) => {
                let line = &rest[..i];
                let mut j = i + 1;
                if rest.as_bytes()[i] == b'\r' && rest.as_bytes().get(i + 1) == Some(&b'\n') {
                    j += 1;
                }
                (line, &rest[j..])
            }
            None => (rest, ""),
        };
        h.update(line.as_bytes());
        rest = next;
    }
    h.finalize() as i32
}

pub struct Database {
    pool: Pool,
    available: AtomicBool,
    user: String,
}

pub fn jdbc_to_config(url: &str, user: &str, password: &str) -> Result<tokio_postgres::Config, String> {
    let u = url.strip_prefix("jdbc:").unwrap_or(url);
    // JDBC-only parameters are not understood by libpq-style parsing: keep the ones both know.
    let (base, query) = match u.split_once('?') {
        Some((b, q)) => (b.to_string(), Some(q.to_string())),
        None => (u.to_string(), None),
    };
    let mut cfg = tokio_postgres::Config::from_str(&base).map_err(|e| e.to_string())?;
    if let Some(q) = query {
        for kv in q.split('&') {
            if let Some((k, v)) = kv.split_once('=') {
                match k {
                    "user" => {
                        cfg.user(v);
                    }
                    "password" => {
                        cfg.password(v);
                    }
                    "connectTimeout" => {
                        if let Ok(s) = v.parse::<u64>() {
                            cfg.connect_timeout(Duration::from_secs(s));
                        }
                    }
                    _ => {}
                }
            }
        }
    }
    if !user.is_empty() {
        cfg.user(user);
    }
    if !password.is_empty() {
        cfg.password(password);
    }
    cfg.application_name("skybz-backend");
    if cfg.get_connect_timeout().is_none() {
        cfg.connect_timeout(Duration::from_secs(5));
    }
    cfg.keepalives(true);
    cfg.keepalives_idle(Duration::from_secs(120));
    Ok(cfg)
}

impl Database {
    pub fn new(url: &str, user: &str, password: &str) -> Result<Database, String> {
        let cfg = jdbc_to_config(url, user, password)?;
        let db_user = cfg.get_user().unwrap_or("skybz").to_string();
        let mgr = Manager::from_config(cfg, NoTls, ManagerConfig { recycling_method: RecyclingMethod::Fast });
        let pool = Pool::builder(mgr)
            .max_size(12)
            .wait_timeout(Some(Duration::from_secs(5)))
            .create_timeout(Some(Duration::from_secs(5)))
            .recycle_timeout(Some(Duration::from_secs(2)))
            .runtime(deadpool_postgres::Runtime::Tokio1)
            .build()
            .map_err(|e| e.to_string())?;
        Ok(Database { pool, available: AtomicBool::new(false), user: db_user })
    }

    pub fn pool(&self) -> &Pool {
        &self.pool
    }

    pub async fn client(&self) -> Result<deadpool_postgres::Object, String> {
        self.pool.get().await.map_err(|e| e.to_string())
    }

    /// Runs migrations. Returns false (and logs) if the database is unreachable.
    pub async fn migrate(&self) -> bool {
        match self.run_migrations().await {
            Ok(()) => {
                self.available.store(true, Ordering::SeqCst);
                tracing::info!(target: "DATABASE", "Database migrations applied");
                true
            }
            Err(e) => {
                self.available.store(false, Ordering::SeqCst);
                tracing::error!(target: "DATABASE", "Database unavailable during migration: {}", crate::log::sanitize(&e));
                false
            }
        }
    }

    async fn run_migrations(&self) -> Result<(), String> {
        let mut c = self.client().await?;
        c.batch_execute(
            "CREATE TABLE IF NOT EXISTS flyway_schema_history (
                installed_rank INT NOT NULL PRIMARY KEY,
                version VARCHAR(50),
                description VARCHAR(200) NOT NULL,
                type VARCHAR(20) NOT NULL,
                script VARCHAR(1000) NOT NULL,
                checksum INT,
                installed_by VARCHAR(100) NOT NULL,
                installed_on TIMESTAMP NOT NULL DEFAULT now(),
                execution_time INT NOT NULL,
                success BOOLEAN NOT NULL
            );
            CREATE INDEX IF NOT EXISTS flyway_schema_history_s_idx ON flyway_schema_history (success);",
        )
        .await
        .map_err(|e| e.to_string())?;
        let rows = c
            .query("SELECT version, checksum, success FROM flyway_schema_history WHERE version IS NOT NULL", &[])
            .await
            .map_err(|e| e.to_string())?;
        let mut applied = std::collections::HashMap::new();
        for r in &rows {
            let v: String = r.get(0);
            let sum: Option<i32> = r.get(1);
            let ok: bool = r.get(2);
            if !ok {
                return Err(format!("migration {} failed previously; repair the schema history first", v));
            }
            applied.insert(v, sum);
        }
        for (version, desc, script, sql) in MIGRATIONS {
            let sum = flyway_checksum(sql);
            if let Some(existing) = applied.get(version) {
                if *existing != Some(sum) {
                    tracing::warn!(target: "DATABASE", "migration {} checksum differs from the applied one ({:?} vs {})", version, existing, sum);
                }
                continue;
            }
            let start = std::time::Instant::now();
            let tx = c.transaction().await.map_err(|e| e.to_string())?;
            tx.batch_execute(sql).await.map_err(|e| format!("migration {} failed: {}", version, e))?;
            let rank: i32 =
                tx.query_one("SELECT COALESCE(MAX(installed_rank), 0) + 1 FROM flyway_schema_history", &[]).await.map_err(|e| e.to_string())?.get(0);
            tx.execute(
                "INSERT INTO flyway_schema_history (installed_rank, version, description, type, script, checksum, installed_by, execution_time, success)
                 VALUES ($1, $2, $3, 'SQL', $4, $5, $6, $7, TRUE)",
                &[&rank, &version, &desc, &script, &sum, &self.user, &(start.elapsed().as_millis() as i32)],
            )
            .await
            .map_err(|e| e.to_string())?;
            tx.commit().await.map_err(|e| e.to_string())?;
            tracing::info!(target: "DATABASE", "Applied migration V{} ({})", version, desc);
        }
        Ok(())
    }

    pub fn available(&self) -> bool {
        self.available.load(Ordering::Relaxed)
    }

    pub fn mark_available(&self, ok: bool) {
        let prev = self.available.swap(ok, Ordering::SeqCst);
        if prev != ok {
            if ok {
                tracing::info!(target: "DATABASE", "Database connection restored");
            } else {
                tracing::warn!(target: "DATABASE", "Database connection lost; continuing from memory and buffering writes");
            }
        }
    }

    /// Lightweight health probe.
    pub async fn ping(&self) -> bool {
        let ok = match self.client().await {
            Ok(c) => tokio::time::timeout(Duration::from_secs(2), c.simple_query("SELECT 1")).await.map(|r| r.is_ok()).unwrap_or(false),
            Err(_) => false,
        };
        self.mark_available(ok);
        ok
    }
}

/// Connection-level failure (retry later) rather than a data problem (drop the write).
pub fn is_connection_problem(e: &tokio_postgres::Error) -> bool {
    match e.code() {
        None => true,
        Some(c) => {
            let s = c.code();
            s.starts_with("08") || s.starts_with("57")
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Pins each applied script's checksum, so an edit to a migration that already ran somewhere is caught in CI.
    #[test]
    fn migration_checksums_are_pinned() {
        let sums: Vec<i32> = MIGRATIONS.iter().map(|m| flyway_checksum(m.3)).collect();
        assert_eq!(sums, vec![259385532, 295924826, -1655485113]);
    }

    #[test]
    fn checksum_ignores_line_endings() {
        assert_eq!(
            flyway_checksum(
                "a
b
"
            ),
            flyway_checksum(
                "a
b
"
            )
        );
    }

    #[test]
    fn urls_with_jdbc_prefix_and_credentials_parse() {
        let c = jdbc_to_config("jdbc:postgresql://db:5432/skybz", "u", "p").unwrap();
        assert_eq!(c.get_user(), Some("u"));
        assert_eq!(c.get_dbname(), Some("skybz"));
    }
}
