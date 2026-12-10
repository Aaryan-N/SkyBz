//! Logging in SkyFlip's format: `HH:mm:ss.SSS LEVEL [CATEGORY  ] message`. Categories are tracing targets (SERVER,
//! CONFIG, PROVIDER, MARKET, SCORE, ORDERS, EXCHANGE, LEDGER, ALERTS, API, DATABASE, ...). LOG_LEVEL sets the level
//! for SkyBz's own categories (default INFO), LOG_LEVEL_<CATEGORY> overrides one category, and LOG_FORMAT=json
//! switches to one JSON object per line.

use once_cell::sync::Lazy;
use regex::Regex;
use std::fmt;
use tracing::{Event, Subscriber};
use tracing_subscriber::fmt::format::Writer;
use tracing_subscriber::fmt::{FmtContext, FormatEvent, FormatFields};
use tracing_subscriber::registry::LookupSpan;

/// Every category SkyBz logs under. Libraries stay at WARN.
pub const CATEGORIES: [&str; 14] =
    ["SERVER", "CONFIG", "PROVIDER", "MARKET", "SCORE", "ORDERS", "EXCHANGE", "LEDGER", "ALERTS", "API", "AUTH", "DATABASE", "AUDIT", "HEALTH"];

struct LineFormat {
    json: bool,
}

impl<S, N> FormatEvent<S, N> for LineFormat
where
    S: Subscriber + for<'a> LookupSpan<'a>,
    N: for<'a> FormatFields<'a> + 'static,
{
    fn format_event(&self, _ctx: &FmtContext<'_, S, N>, mut w: Writer<'_>, event: &Event<'_>) -> fmt::Result {
        let meta = event.metadata();
        let now = time::OffsetDateTime::now_local().unwrap_or_else(|_| time::OffsetDateTime::now_utc());
        let mut msg = String::new();
        event.record(&mut MessageVisitor(&mut msg));
        let target = meta.target();
        let category = target.rsplit("::").next().unwrap_or(target);
        if self.json {
            let obj = serde_json::json!({
                "timestamp": (now.unix_timestamp_nanos() / 1_000_000) as i64,
                "level": meta.level().to_string(),
                "category": category,
                "thread": std::thread::current().name().unwrap_or("worker"),
                "message": msg,
            });
            return writeln!(w, "{}", obj);
        }
        let cat: String = category.chars().take(10).collect();
        writeln!(
            w,
            "{:02}:{:02}:{:02}.{:03} {:<5} [{:<10}] {}",
            now.hour(),
            now.minute(),
            now.second(),
            now.millisecond(),
            meta.level().to_string(),
            cat,
            msg
        )
    }
}

struct MessageVisitor<'a>(&'a mut String);

impl tracing::field::Visit for MessageVisitor<'_> {
    fn record_str(&mut self, field: &tracing::field::Field, value: &str) {
        if field.name() == "message" {
            self.0.push_str(value);
        } else {
            self.0.push_str(&format!(" {}={}", field.name(), value));
        }
    }

    fn record_debug(&mut self, field: &tracing::field::Field, value: &dyn fmt::Debug) {
        if field.name() == "message" {
            self.0.push_str(&format!("{:?}", value));
        } else {
            self.0.push_str(&format!(" {}={:?}", field.name(), value));
        }
    }
}

/// The tracing filter for LOG_LEVEL and LOG_LEVEL_<CATEGORY> (an env lookup is passed in so tests need no env).
pub fn filter_spec(env: impl Fn(&str) -> Option<String>) -> String {
    let level = env("LOG_LEVEL").unwrap_or_else(|| "INFO".into()).to_lowercase();
    let mut filter = String::from("warn");
    for c in CATEGORIES {
        let l = env(&format!("LOG_LEVEL_{}", c)).map(|v| v.to_lowercase()).unwrap_or_else(|| level.clone());
        filter.push_str(&format!(",{}={}", c, l));
    }
    filter.push_str(",skybz_backend=");
    filter.push_str(&level);
    filter
}

pub fn init() {
    let json = std::env::var("LOG_FORMAT").map(|f| f.eq_ignore_ascii_case("json")).unwrap_or(false);
    let _ = tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::new(filter_spec(|k| std::env::var(k).ok())))
        .event_format(LineFormat { json })
        .with_writer(std::io::stdout)
        .try_init();
}

static BEARER: Lazy<Regex> = Lazy::new(|| Regex::new(r"(?i)(bearer\s+)[A-Za-z0-9._\-]+").unwrap());
static TOKEN: Lazy<Regex> = Lazy::new(|| Regex::new(r#"(?i)("?(access|refresh|admin)_?token"?\s*[:=]\s*"?)[A-Za-z0-9._\-]+"#).unwrap());
static APIKEY: Lazy<Regex> = Lazy::new(|| Regex::new(r"(?i)(api[_-]?key\s*[:=]\s*)[A-Za-z0-9\-]+").unwrap());
static JWT: Lazy<Regex> = Lazy::new(|| Regex::new(r"eyJ[A-Za-z0-9_\-]+\.[A-Za-z0-9_\-]+\.[A-Za-z0-9_\-]+").unwrap());
static WS: Lazy<Regex> = Lazy::new(|| Regex::new(r"[\r\n\t]").unwrap());

/// Removes anything that looks like a secret, and line breaks (log injection), from text before it is logged.
pub fn sanitize(s: &str) -> String {
    let out = BEARER.replace_all(s, "${1}***");
    let out = TOKEN.replace_all(&out, "${1}***");
    let out = APIKEY.replace_all(&out, "${1}***");
    let out = JWT.replace_all(&out, "***jwt***");
    let out = WS.replace_all(&out, " ").into_owned();
    if out.chars().count() > 2000 {
        format!("{}...", out.chars().take(2000).collect::<String>())
    } else {
        out
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sanitize_redacts_secrets_and_line_breaks() {
        assert_eq!(sanitize("Authorization: Bearer abc.def"), "Authorization: Bearer ***");
        assert_eq!(sanitize("admin_token=s3cret"), "admin_token=***");
        assert_eq!(sanitize("api-key: 1234-abcd"), "api-key: ***");
        assert_eq!(sanitize("a\r\nb"), "a  b");
    }

    #[test]
    fn category_levels_can_be_overridden() {
        let spec = filter_spec(|k| match k {
            "LOG_LEVEL" => Some("WARN".into()),
            "LOG_LEVEL_ORDERS" => Some("DEBUG".into()),
            _ => None,
        });
        assert!(spec.contains("ORDERS=debug"));
        assert!(spec.contains("MARKET=warn"));
    }
}
