//! Server configuration from environment variables (SkyFlip's `AppConfig` pattern). Only the things needed to start
//! live here: where to listen, the database, secrets and upstream URLs. Trading settings (budget, caps, dry run...)
//! are runtime settings, stored in the database and changed from the dashboard or Discord.

/// The environment lookup (std::env in production, a map in tests).
pub type Env<'a> = &'a dyn Fn(&str) -> Option<String>;

#[derive(Clone)]
pub struct AppConfig {
    pub port: u16,
    pub bind_host: String,
    pub database_enabled: bool,
    pub database_url: String,
    pub database_user: String,
    pub database_password: String,
    /// Required for the admin API (dashboard and Discord bot); 16+ characters.
    pub admin_token: String,
    pub hypixel_base_url: String,
    /// Optional: only for reading your own profile (purse) while the game is closed. Market data needs no key.
    pub hypixel_api_key: String,
    /// Bazaar Flipper level (0, 1 or 2): tax rate and order slots. Becomes a runtime setting with the order manager.
    pub bazaar_flipper_level: i64,
    /// Days of minute history to keep in Postgres.
    pub history_minute_days: i64,
    /// Days of hourly history to keep in Postgres.
    pub history_hour_days: i64,
}

fn str_(env: Env, k: &str, def: &str) -> String {
    env(k).map(|v| v.trim().to_string()).filter(|v| !v.is_empty()).unwrap_or_else(|| def.to_string())
}

fn int_(env: Env, k: &str, def: i64) -> i64 {
    match env(k).map(|v| v.trim().to_string()).filter(|v| !v.is_empty()) {
        None => def,
        Some(v) => v.parse::<i64>().unwrap_or_else(|_| {
            tracing::warn!(target: "CONFIG", "Invalid number for {}, using default {}", k, def);
            def
        }),
    }
}

fn bool_(env: Env, k: &str, def: bool) -> bool {
    let v = str_(env, k, if def { "true" } else { "false" }).to_lowercase();
    matches!(v.as_str(), "true" | "1" | "yes" | "on")
}

fn strip_slash(s: String) -> String {
    s.strip_suffix('/').map(|x| x.to_string()).unwrap_or(s)
}

impl AppConfig {
    pub fn from_environment() -> AppConfig {
        AppConfig::from_env(&|k| std::env::var(k).ok())
    }

    pub fn from_env(env: Env) -> AppConfig {
        AppConfig {
            // 8090, so SkyBz and SkyFlip (8080) can run on the same machine.
            port: int_(env, "PORT", 8090).clamp(1, 65_535) as u16,
            // Loopback by default: the dashboard and admin API are for this machine only.
            bind_host: str_(env, "BIND_HOST", "127.0.0.1"),
            database_enabled: bool_(env, "DATABASE_ENABLED", true),
            database_url: str_(env, "DATABASE_URL", "postgresql://localhost:5433/skybz"),
            database_user: str_(env, "DATABASE_USER", "skybz"),
            database_password: str_(env, "DATABASE_PASSWORD", ""),
            admin_token: str_(env, "ADMIN_TOKEN", ""),
            hypixel_base_url: strip_slash(str_(env, "HYPIXEL_BASE_URL", "https://api.hypixel.net")),
            hypixel_api_key: str_(env, "HYPIXEL_API_KEY", ""),
            bazaar_flipper_level: int_(env, "BAZAAR_FLIPPER_LEVEL", 0).clamp(0, 2),
            history_minute_days: int_(env, "HISTORY_MINUTE_DAYS", 3).clamp(1, 60),
            history_hour_days: int_(env, "HISTORY_HOUR_DAYS", 365).clamp(7, 3650),
        }
    }

    /// Problems that stop the server from starting, in plain language.
    pub fn validate(&self) -> Vec<String> {
        let mut out = Vec::new();
        if self.admin_token.chars().count() < 16 {
            out.push("ADMIN_TOKEN must be set to at least 16 characters (generate one with: openssl rand -hex 24)".into());
        }
        if self.database_enabled && self.database_password.is_empty() && !self.database_url.contains('@') {
            out.push("DATABASE_PASSWORD is empty (set it in .env, or DATABASE_ENABLED=false to run without history)".into());
        }
        out
    }

    pub fn describe(&self) -> String {
        format!(
            "AppConfig{{bind={}:{}, db={}, hypixel={}, apiKey={}}}",
            self.bind_host,
            self.port,
            if self.database_enabled { redact_url(&self.database_url) } else { "disabled".into() },
            self.hypixel_base_url,
            if self.hypixel_api_key.is_empty() { "none" } else { "set" }
        )
    }
}

/// Removes credentials embedded in URLs (user:pass@host, password=...).
pub fn redact_url(url: &str) -> String {
    let a = regex::Regex::new(r"//[^/@]*@").unwrap().replace_all(url, "//***@").into_owned();
    regex::Regex::new(r"(?i)(password=)[^&]*").unwrap().replace_all(&a, "${1}***").into_owned()
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::collections::HashMap;

    fn cfg(pairs: &[(&str, &str)]) -> AppConfig {
        let m: HashMap<String, String> = pairs.iter().map(|(k, v)| (k.to_string(), v.to_string())).collect();
        AppConfig::from_env(&move |k| m.get(k).cloned())
    }

    #[test]
    fn defaults_are_local_and_safe() {
        let c = cfg(&[]);
        assert_eq!(c.port, 8090);
        assert_eq!(c.bind_host, "127.0.0.1");
        assert!(c.database_enabled);
        assert_eq!(c.validate().len(), 2);
    }

    #[test]
    fn valid_config_has_no_problems() {
        let c = cfg(&[("ADMIN_TOKEN", "0123456789abcdef0123"), ("DATABASE_PASSWORD", "pw"), ("PORT", "9000")]);
        assert!(c.validate().is_empty());
        assert_eq!(c.port, 9000);
    }

    #[test]
    fn urls_are_redacted_and_numbers_fall_back() {
        assert_eq!(redact_url("postgresql://u:p@host/db"), "postgresql://***@host/db");
        assert_eq!(cfg(&[("BAZAAR_FLIPPER_LEVEL", "soon")]).bazaar_flipper_level, 0);
        assert_eq!(cfg(&[("BAZAAR_FLIPPER_LEVEL", "9")]).bazaar_flipper_level, 2);
    }
}
