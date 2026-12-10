//! Item names from Hypixel's keyless item list (`/v2/resources/skyblock/items`). The in-game executor finds products
//! in the Bazaar's menus by the name the game shows, which is not always the product id prettified
//! (`INK_SACK:3` is "Cocoa Beans").

use super::http::ProviderHttpClient;
use crate::orders::engine::Orders;
use serde::Deserialize;
use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;

#[derive(Deserialize)]
struct Items {
    items: Vec<Item>,
}

#[derive(Deserialize)]
struct Item {
    id: String,
    name: String,
}

/// Product id → display name, with formatting codes removed.
pub fn parse(body: &[u8]) -> Result<HashMap<String, String>, String> {
    let items: Items = serde_json::from_slice(body).map_err(|e| format!("unexpected item list: {}", e))?;
    Ok(items.items.into_iter().map(|i| (i.id, strip_codes(&i.name))).collect())
}

fn strip_codes(s: &str) -> String {
    let mut out = String::new();
    let mut skip = false;
    for c in s.chars() {
        if skip {
            skip = false;
        } else if c == '§' {
            skip = true;
        } else {
            out.push(c);
        }
    }
    out.trim().to_string()
}

/// Loads the names once (retrying every 10 minutes until it works) and hands them to the order engine.
pub async fn run(base_url: String, orders: Arc<Orders>) {
    let http = ProviderHttpClient::new(Duration::from_secs(30));
    let url = format!("{}/v2/resources/skyblock/items", base_url);
    loop {
        match http.get(&url, &[]).await {
            Ok(r) if r.ok() => match parse(&r.body) {
                Ok(names) => {
                    tracing::info!(target: "PROVIDER", "Loaded {} item names", names.len());
                    orders.set_names(names).await;
                    return;
                }
                Err(e) => tracing::warn!(target: "PROVIDER", "{}", e),
            },
            Ok(r) => tracing::warn!(target: "PROVIDER", "Item list: HTTP {}", r.status),
            Err(e) => tracing::warn!(target: "PROVIDER", "Item list: {}", crate::log::sanitize(&e)),
        }
        tokio::time::sleep(Duration::from_secs(600)).await;
    }
}

#[cfg(test)]
mod tests {
    #[test]
    fn names_lose_their_colour_codes() {
        let body = br#"{"success":true,"items":[{"id":"INK_SACK:3","name":"Cocoa Beans"},{"id":"ENCHANTED_GOLD","name":"\u00a7aEnchanted Gold"}]}"#;
        let n = super::parse(body).unwrap();
        assert_eq!(n["INK_SACK:3"], "Cocoa Beans");
        assert_eq!(n["ENCHANTED_GOLD"], "Enchanted Gold");
    }
}
