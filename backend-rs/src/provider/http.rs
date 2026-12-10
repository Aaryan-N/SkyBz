//! HTTP client for upstream APIs (Java `ProviderHttpClient`, `HttpResult`, `SlidingWindowLimiter`): a clear
//! User-Agent, a max body size, and per-host cool-downs after 429/503 responses.

use crate::util::now_ms;
use reqwest::header::HeaderMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::time::{Duration, Instant};

pub const USER_AGENT: &str = concat!("SkyBz/", env!("SKYBZ_VERSION"), " (+https://github.com/Aaryan-N/SkyBz)");
const MAX_BODY_BYTES: usize = 32 * 1024 * 1024;

pub struct HttpResult {
    pub status: u16,
    pub body: Vec<u8>,
    pub headers: HeaderMap,
    pub latency_ms: i64,
}

impl HttpResult {
    pub fn ok(&self) -> bool {
        (200..300).contains(&self.status)
    }

    pub fn header(&self, name: &str) -> Option<&str> {
        self.headers.get(name).and_then(|v| v.to_str().ok())
    }

    /// Seconds to wait from Retry-After / RateLimit-Reset headers, or -1.
    pub fn retry_after_seconds(&self) -> i64 {
        for h in ["Retry-After", "RateLimit-Reset", "X-RateLimit-Reset"] {
            if let Some(v) = self.header(h) {
                if let Ok(mut s) = v.trim().parse::<i64>() {
                    if s > 1_000_000_000 {
                        s = 0.max(s - now_ms() / 1000);
                    }
                    return s.min(3600);
                }
            }
        }
        -1
    }

    pub fn rate_limit_remaining(&self) -> i32 {
        for h in ["RateLimit-Remaining", "X-RateLimit-Remaining"] {
            if let Some(v) = self.header(h) {
                if let Ok(n) = v.trim().parse::<i32>() {
                    return n;
                }
            }
        }
        -1
    }
}

pub struct ProviderHttpClient {
    client: reqwest::Client,
    cool_down_until: AtomicI64,
}

impl ProviderHttpClient {
    pub fn new(timeout: Duration) -> ProviderHttpClient {
        let client = reqwest::Client::builder()
            .connect_timeout(Duration::from_secs(5))
            .timeout(timeout)
            .user_agent(USER_AGENT)
            .gzip(true)
            .tcp_nodelay(true)
            .pool_max_idle_per_host(64)
            .http1_only()
            .build()
            .expect("http client");
        ProviderHttpClient { client, cool_down_until: AtomicI64::new(0) }
    }

    pub fn inner(&self) -> &reqwest::Client {
        &self.client
    }

    /// True while a 429/503 back-off window is active.
    pub fn cooling_down(&self) -> bool {
        now_ms() < self.cool_down_until.load(Ordering::Relaxed)
    }

    pub fn cool_down_remaining_ms(&self) -> i64 {
        0.max(self.cool_down_until.load(Ordering::Relaxed) - now_ms())
    }

    pub fn cool_down(&self, millis: i64) {
        self.cool_down_until.fetch_max(now_ms() + millis, Ordering::Relaxed);
    }

    pub async fn get(&self, url: &str, headers: &[(&str, &str)]) -> Result<HttpResult, String> {
        let mut s = self.get_stream(url, headers).await?;
        while s.next_chunk().await? {}
        Ok(s.into_result())
    }

    /// Starts a GET and returns once the headers are in; the (already gunzipped) body is then read chunk by chunk
    /// with [`HttpStream::next_chunk`]. Dropping the stream abandons the rest of the body.
    pub async fn get_stream(&self, url: &str, headers: &[(&str, &str)]) -> Result<HttpStream, String> {
        let mut req = self.client.get(url).header("Accept", "application/json");
        for (k, v) in headers {
            req = req.header(*k, *v);
        }
        let start = Instant::now();
        let resp = req.send().await.map_err(|e| e.to_string())?;
        let status = resp.status().as_u16();
        let headers = resp.headers().clone();
        let body = Vec::with_capacity(resp.content_length().map(|l| l as usize).unwrap_or(64 * 1024).min(MAX_BODY_BYTES));
        let s = HttpStream { result: HttpResult { status, body, headers, latency_ms: 0 }, resp, start };
        if status == 429 || status == 503 {
            let wait = s.result.retry_after_seconds();
            self.cool_down(if wait > 0 {
                wait * 1000
            } else if status == 429 {
                30_000
            } else {
                10_000
            });
        }
        Ok(s)
    }
}

/// A response whose body is still arriving (see [`ProviderHttpClient::get_stream`]).
pub struct HttpStream {
    result: HttpResult,
    resp: reqwest::Response,
    start: Instant,
}

impl HttpStream {
    pub fn status(&self) -> u16 {
        self.result.status
    }

    /// The body received so far.
    pub fn body(&self) -> &[u8] {
        &self.result.body
    }

    /// Since the request was sent.
    pub fn elapsed_ms(&self) -> i64 {
        self.start.elapsed().as_millis() as i64
    }

    /// Appends the next chunk to the body: false once the body is complete, Err if the download failed.
    pub async fn next_chunk(&mut self) -> Result<bool, String> {
        match self.resp.chunk().await.map_err(|e| e.to_string())? {
            Some(chunk) => {
                if self.result.body.len() + chunk.len() > MAX_BODY_BYTES {
                    return Err(format!("response body exceeds {} bytes", MAX_BODY_BYTES));
                }
                self.result.body.extend_from_slice(&chunk);
                Ok(true)
            }
            None => Ok(false),
        }
    }

    /// The response with the body received so far, latency counted to now.
    pub fn into_result(self) -> HttpResult {
        HttpResult { latency_ms: self.start.elapsed().as_millis() as i64, ..self.result }
    }
}
