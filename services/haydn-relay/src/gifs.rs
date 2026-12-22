//! Unauthenticated, zero-logging, SSRF-proof GIF search & media proxy.
//!
//! Privacy model:
//! - Clients send GIF searches & media fetches to their Haydn relay (optionally via 2-hop OHTTP)
//!   so third-party GIF providers never see the user's IP address or account ID.
//! - Zero logging of search queries, URLs, IP addresses, or client headers.
//! - When `HAYDN_GIF_API_KEY` is unset (default local dev / CI / offline mode), serves built-in
//!   multi-frame animated `GIF89a` pixel-art clips so zero public internet traffic occurs.

use crate::*;
use std::collections::HashMap;
use std::net::IpAddr;
use std::sync::OnceLock;
use std::time::{Duration, Instant};

const MAX_GIF_MEDIA_BYTES: usize = 7 * 1024 * 1024;
const MAX_GIF_UPSTREAM_JSON_BYTES: usize = 2 * 1024 * 1024;
const MAX_GIF_QUERY_LEN: usize = 128;
const MAX_GIF_POS_LEN: usize = 128;
const MAX_GIF_LIMIT: usize = 50;
const DEFAULT_GIF_LIMIT: usize = 20;

const GIF_SEARCH_CACHE_MAX_ENTRIES: usize = 32;
const GIF_SEARCH_CACHE_TTL: Duration = Duration::from_secs(300);
const GIF_MEDIA_CACHE_MAX_ENTRIES: usize = 48;
const GIF_MEDIA_CACHE_MAX_BYTES: usize = 16 * 1024 * 1024;
const GIF_MEDIA_CACHE_TTL: Duration = Duration::from_secs(600);

#[derive(Default)]
struct GifProxyCache {
    searches: HashMap<(String, String, usize, String), (Instant, GifSearchResponse)>,
    media: HashMap<String, (Instant, &'static str, Vec<u8>)>,
    media_bytes: usize,
}

impl GifProxyCache {
    fn get_search(&mut self, key: &(String, String, usize, String), now: Instant) -> Option<GifSearchResponse> {
        let Some((inserted, resp)) = self.searches.get(key) else {
            return None;
        };
        if now.duration_since(*inserted) > GIF_SEARCH_CACHE_TTL {
            self.searches.remove(key);
            return None;
        }
        Some(resp.clone())
    }

    fn put_search(&mut self, key: (String, String, usize, String), value: GifSearchResponse, now: Instant) {
        self.searches.retain(|_, (ts, _)| now.duration_since(*ts) <= GIF_SEARCH_CACHE_TTL);
        while self.searches.len() >= GIF_SEARCH_CACHE_MAX_ENTRIES {
            if let Some(oldest_key) = self
                .searches
                .iter()
                .min_by_key(|(_, (ts, _))| *ts)
                .map(|(k, _)| k.clone())
            {
                self.searches.remove(&oldest_key);
            } else {
                break;
            }
        }
        self.searches.insert(key, (now, value));
    }

    fn get_media(&mut self, key: &str, now: Instant) -> Option<(&'static str, Vec<u8>)> {
        let Some((inserted, ct, bytes)) = self.media.get(key) else {
            return None;
        };
        if now.duration_since(*inserted) > GIF_MEDIA_CACHE_TTL {
            if let Some((_, _, removed)) = self.media.remove(key) {
                self.media_bytes = self.media_bytes.saturating_sub(removed.len());
            }
            return None;
        }
        Some((*ct, bytes.clone()))
    }

    fn put_media(&mut self, key: String, ct: &'static str, bytes: Vec<u8>, now: Instant) {
        if bytes.len() > 2 * 1024 * 1024 {
            return;
        }
        let expired: Vec<String> = self
            .media
            .iter()
            .filter(|(_, (ts, _, _))| now.duration_since(*ts) > GIF_MEDIA_CACHE_TTL)
            .map(|(k, _)| k.clone())
            .collect();
        for k in expired {
            if let Some((_, _, removed)) = self.media.remove(&k) {
                self.media_bytes = self.media_bytes.saturating_sub(removed.len());
            }
        }
        if let Some((_, _, prev)) = self.media.remove(&key) {
            self.media_bytes = self.media_bytes.saturating_sub(prev.len());
        }
        while self.media.len() >= GIF_MEDIA_CACHE_MAX_ENTRIES
            || self.media_bytes.saturating_add(bytes.len()) > GIF_MEDIA_CACHE_MAX_BYTES
        {
            if let Some(oldest_key) = self
                .media
                .iter()
                .min_by_key(|(_, (ts, _, _))| *ts)
                .map(|(k, _)| k.clone())
            {
                if let Some((_, _, removed)) = self.media.remove(&oldest_key) {
                    self.media_bytes = self.media_bytes.saturating_sub(removed.len());
                }
            } else {
                break;
            }
        }
        self.media_bytes = self.media_bytes.saturating_add(bytes.len());
        self.media.insert(key, (now, ct, bytes));
    }
}

fn gif_proxy_cache() -> &'static Mutex<GifProxyCache> {
    static CACHE: OnceLock<Mutex<GifProxyCache>> = OnceLock::new();
    CACHE.get_or_init(|| Mutex::new(GifProxyCache::default()))
}

const ALLOWED_MEDIA_HOSTS: &[&str] = &[
    "media.tenor.com",
    "c.tenor.com",
    "media.giphy.com",
    "media0.giphy.com",
    "media1.giphy.com",
    "media2.giphy.com",
    "media3.giphy.com",
    "media4.giphy.com",
    "i.giphy.com",
    "static.klipy.com",
    "media.klipy.com",
    "cdn.klipy.com",
    "assets.klipy.com",
    "upload.wikimedia.org",
];

const GIF_USER_AGENT: &str = "HaydnRelay/0.1";

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct GifSearchItem {
    pub id: String,
    pub title: String,
    pub preview_url: String,
    pub media_url: String,
    pub width: u32,
    pub height: u32,
    pub mime: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct GifSearchResponse {
    pub items: Vec<GifSearchItem>,
    pub next_pos: Option<String>,
    pub provider: String,
    pub proxied: bool,
}

#[derive(Debug, Deserialize)]
pub(crate) struct GifSearchQuery {
    #[serde(default)]
    pub q: String,
    #[serde(default)]
    pub limit: Option<usize>,
    #[serde(default)]
    pub pos: Option<String>,
}

#[derive(Debug, Deserialize)]
pub(crate) struct GifTrendingQuery {
    #[serde(default)]
    pub limit: Option<usize>,
    #[serde(default)]
    pub pos: Option<String>,
}

#[derive(Debug, Deserialize)]
pub(crate) struct GifMediaQuery {
    pub url: String,
}

struct LocalGifDef {
    id: &'static str,
    title: &'static str,
    keywords: &'static [&'static str],
    palette: [[u8; 3]; 16],
    /// 4 frames of 16x16 palette indices (0..=15).
    frames: fn() -> Vec<Vec<u8>>,
}

const LOCAL_GIFS: &[LocalGifDef] = &[
    LocalGifDef {
        id: "wave",
        title: "Wave",
        keywords: &["wave", "hi", "hello", "hey", "bye", "yo", "greet", "greeting", "welcome", "hand"],
        palette: [
            [0x19, 0x1B, 0x24],
            [0xFF, 0xD2, 0x6A],
            [0xFF, 0xA8, 0x3F],
            [0xFF, 0xF3, 0xD1],
            [0x5E, 0x8B, 0xFF],
            [0x8C, 0xB2, 0xFF],
            [0x2A, 0x31, 0x45],
            [0xFF, 0xFF, 0xFF],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
        ],
        frames: build_wave_frames,
    },
    LocalGifDef {
        id: "party",
        title: "Party",
        keywords: &["party", "celebrate", "celebration", "confetti", "yay", "woohoo", "happy", "congrats", "cheers", "birthday"],
        palette: [
            [0x1B, 0x16, 0x2B],
            [0xFF, 0x5D, 0x8F],
            [0xFF, 0xD1, 0x66],
            [0x06, 0xD6, 0xA0],
            [0x4E, 0xA8, 0xDE],
            [0xC7, 0x7D, 0xFF],
            [0xFF, 0xF3, 0xB0],
            [0x33, 0x29, 0x50],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
        ],
        frames: build_party_frames,
    },
    LocalGifDef {
        id: "thumbs_up",
        title: "Thumbs up",
        keywords: &["thumbs", "up", "thumbsup", "like", "ok", "okay", "yes", "nice", "good", "cool", "agree", "approved"],
        palette: [
            [0x17, 0x1F, 0x29],
            [0xFF, 0xD1, 0x66],
            [0xF4, 0xA2, 0x61],
            [0x4E, 0xA8, 0xDE],
            [0x90, 0xE0, 0xEF],
            [0xFF, 0xFF, 0xFF],
            [0x2A, 0x3A, 0x4C],
            [0x2E, 0xCC, 0x71],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
        ],
        frames: build_thumbs_frames,
    },
    LocalGifDef {
        id: "heart",
        title: "Heart",
        keywords: &["heart", "love", "thanks", "thank", "warm", "cute", "sweet", "care", "hug"],
        palette: [
            [0x22, 0x14, 0x1D],
            [0xFF, 0x3E, 0x6C],
            [0xFF, 0x75, 0x97],
            [0xFF, 0xC2, 0xD1],
            [0xC9, 0x18, 0x4A],
            [0x3E, 0x21, 0x33],
            [0xFF, 0xFF, 0xFF],
            [0xFF, 0x9E, 0xB5],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
        ],
        frames: build_heart_frames,
    },
    LocalGifDef {
        id: "fire",
        title: "Fire",
        keywords: &["fire", "flame", "lit", "hot", "awesome", "epic", "boom", "wow", "amazing", "great"],
        palette: [
            [0x1E, 0x15, 0x12],
            [0xFF, 0x4D, 0x00],
            [0xFF, 0x91, 0x00],
            [0xFF, 0xEA, 0x00],
            [0xFF, 0xF9, 0xC4],
            [0xB7, 0x1C, 0x1C],
            [0x3B, 0x24, 0x1D],
            [0xFF, 0x6D, 0x00],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
        ],
        frames: build_fire_frames,
    },
    LocalGifDef {
        id: "laugh",
        title: "Laugh",
        keywords: &["laugh", "laughing", "lol", "haha", "hehe", "funny", "smile", "joy", "lmao", "rofl", "hilarious"],
        palette: [
            [0x1B, 0x1E, 0x28],
            [0xFF, 0xD6, 0x0A],
            [0xFF, 0xB7, 0x03],
            [0x3A, 0x2E, 0x10],
            [0xFF, 0xFF, 0xFF],
            [0x4C, 0xC9, 0xF0],
            [0xFF, 0x9F, 0x1C],
            [0x2C, 0x33, 0x44],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
            [0; 3],
        ],
        frames: build_laugh_frames,
    },
];

fn clamp_limit(limit: Option<usize>) -> usize {
    limit.unwrap_or(DEFAULT_GIF_LIMIT).clamp(1, MAX_GIF_LIMIT)
}

fn local_gif_items(query: &str, limit: usize) -> Vec<GifSearchItem> {
    let q = query.trim().to_ascii_lowercase();
    let tokens: Vec<&str> = q
        .split(|c: char| c.is_whitespace() || c == '_' || c == '-')
        .filter(|t| !t.is_empty())
        .collect();
    LOCAL_GIFS
        .iter()
        .filter(|def| {
            if tokens.is_empty() {
                return true;
            }
            let title_lc = def.title.to_ascii_lowercase();
            tokens.iter().any(|tok| {
                def.id.contains(tok)
                    || title_lc.contains(tok)
                    || def.keywords.iter().any(|kw| {
                        kw.starts_with(tok)
                            || (tok.len() >= 2 && kw.contains(tok))
                            || (kw.len() >= 3 && tok.contains(kw))
                    })
            })
        })
        .take(limit)
        .map(|def| {
            let url = format!("/v1/gifs/local/{}.gif", def.id);
            GifSearchItem {
                id: def.id.to_string(),
                title: def.title.to_string(),
                preview_url: url.clone(),
                media_url: url,
                width: 160,
                height: 160,
                mime: "image/gif".to_string(),
            }
        })
        .collect()
}

fn percent_encode_component(raw: &str) -> String {
    let mut out = String::with_capacity(raw.len() * 3);
    for b in raw.bytes() {
        if b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_' | b'.' | b'~') {
            out.push(b as char);
        } else {
            out.push('%');
            let hex_digits = b"0123456789ABCDEF";
            out.push(hex_digits[(b >> 4) as usize] as char);
            out.push(hex_digits[(b & 0x0F) as usize] as char);
        }
    }
    out
}

/// Strictly validate an upstream GIF CDN URL to prevent SSRF.
/// Returns `Ok(canonical_url)` only for `https://` allowlisted GIF CDN hosts on default port 443.
pub(crate) fn validate_gif_media_url(raw: &str) -> Result<String, StatusCode> {
    if raw.is_empty() || raw.len() > 2048 || raw.chars().any(|c| c.is_control() || c.is_whitespace()) {
        return Err(StatusCode::BAD_REQUEST);
    }
    let parsed = reqwest::Url::parse(raw).map_err(|_| StatusCode::BAD_REQUEST)?;
    if parsed.scheme() != "https" {
        return Err(StatusCode::FORBIDDEN);
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err(StatusCode::FORBIDDEN);
    }
    if let Some(port) = parsed.port() {
        if port != 443 {
            return Err(StatusCode::FORBIDDEN);
        }
    }
    let host = parsed.host_str().ok_or(StatusCode::BAD_REQUEST)?.to_ascii_lowercase();
    if host.starts_with('[') || host.ends_with(']') || host.parse::<IpAddr>().is_ok() {
        return Err(StatusCode::FORBIDDEN);
    }
    if host == "web.archive.org" {
        let path = parsed.path();
        let path_lc = path.to_ascii_lowercase();
        let is_raw_gif = path.starts_with("/web/")
            && path_lc.contains("if_/http")
            && path_lc.ends_with(".gif");
        if !is_raw_gif {
            return Err(StatusCode::FORBIDDEN);
        }
        return Ok(parsed.to_string());
    }
    if !ALLOWED_MEDIA_HOSTS.contains(&host.as_str()) {
        return Err(StatusCode::FORBIDDEN);
    }
    Ok(parsed.to_string())
}

fn wrap_media_proxy_url(raw_url: &str) -> Option<String> {
    let valid = validate_gif_media_url(raw_url).ok()?;
    Some(format!("/v1/gifs/media?url={}", percent_encode_component(&valid)))
}

async fn read_body_capped(mut resp: reqwest::Response, max_bytes: usize) -> Result<Vec<u8>, StatusCode> {
    if let Some(len) = resp.content_length() {
        if len as usize > max_bytes {
            return Err(StatusCode::BAD_GATEWAY);
        }
    }
    let mut buf = Vec::new();
    while let Some(chunk) = resp.chunk().await.map_err(|_| StatusCode::BAD_GATEWAY)? {
        if buf.len().saturating_add(chunk.len()) > max_bytes {
            return Err(StatusCode::BAD_GATEWAY);
        }
        buf.extend_from_slice(&chunk);
    }
    Ok(buf)
}

fn parse_tenor_like_response(body: &[u8]) -> Result<(Vec<GifSearchItem>, Option<String>), StatusCode> {
    let root: serde_json::Value = serde_json::from_slice(body).map_err(|_| StatusCode::BAD_GATEWAY)?;
    let results = root
        .get("results")
        .or_else(|| root.get("data").and_then(|d| d.get("data")))
        .and_then(|v| v.as_array())
        .ok_or(StatusCode::BAD_GATEWAY)?;
    let mut items = Vec::with_capacity(results.len());
    for entry in results {
        let Some(formats) = entry.get("media_formats").or_else(|| entry.get("file")) else {
            continue;
        };
        let full = formats
            .get("gif")
            .or_else(|| formats.get("mediumgif"))
            .or_else(|| formats.get("md").and_then(|m| m.get("gif")))
            .or_else(|| formats.get("hd").and_then(|h| h.get("gif")))
            .or_else(|| formats.get("sm").and_then(|s| s.get("gif")));
        let preview = formats
            .get("tinygif")
            .or_else(|| formats.get("nanogif"))
            .or_else(|| formats.get("sm").and_then(|s| s.get("gif")))
            .or_else(|| formats.get("xs").and_then(|x| x.get("gif")))
            .or_else(|| formats.get("md").and_then(|m| m.get("gif")))
            .or(full);
        let Some(full_obj) = full else { continue };
        let Some(full_url_raw) = full_obj.get("url").and_then(|u| u.as_str()) else { continue };
        let preview_url_raw = preview
            .and_then(|p| p.get("url"))
            .and_then(|u| u.as_str())
            .unwrap_or(full_url_raw);
        let (Some(media_url), Some(preview_url)) =
            (wrap_media_proxy_url(full_url_raw), wrap_media_proxy_url(preview_url_raw))
        else {
            continue;
        };
        let dims = full_obj.get("dims").and_then(|d| d.as_array());
        let width = dims
            .and_then(|d| d.first())
            .and_then(|v| v.as_u64())
            .or_else(|| full_obj.get("width").and_then(|v| v.as_u64()))
            .unwrap_or(200) as u32;
        let height = dims
            .and_then(|d| d.get(1))
            .and_then(|v| v.as_u64())
            .or_else(|| full_obj.get("height").and_then(|v| v.as_u64()))
            .unwrap_or(200) as u32;
        let id = entry
            .get("id")
            .and_then(|v| {
                v.as_str()
                    .map(|s| s.to_string())
                    .or_else(|| v.as_u64().map(|n| n.to_string()))
            })
            .or_else(|| entry.get("slug").and_then(|v| v.as_str()).map(|s| s.to_string()))
            .unwrap_or_else(|| "gif".to_string());
        let title = entry
            .get("content_description")
            .or_else(|| entry.get("title"))
            .and_then(|v| v.as_str())
            .filter(|s| !s.trim().is_empty())
            .unwrap_or("GIF")
            .to_string();
        items.push(GifSearchItem {
            id,
            title,
            preview_url,
            media_url,
            width,
            height,
            mime: "image/gif".to_string(),
        });
    }
    let next_pos = root
        .get("next")
        .and_then(|v| v.as_str())
        .filter(|s| !s.is_empty())
        .map(|s| s.to_string());
    Ok((items, next_pos))
}

fn parse_giphy_response(body: &[u8]) -> Result<(Vec<GifSearchItem>, Option<String>), StatusCode> {
    let root: serde_json::Value = serde_json::from_slice(body).map_err(|_| StatusCode::BAD_GATEWAY)?;
    let data = root
        .get("data")
        .and_then(|v| v.as_array())
        .ok_or(StatusCode::BAD_GATEWAY)?;
    let mut items = Vec::with_capacity(data.len());
    for entry in data {
        let Some(images) = entry.get("images") else { continue };
        let full = images.get("fixed_width").or_else(|| images.get("original"));
        let preview = images
            .get("fixed_width_small")
            .or_else(|| images.get("preview_gif"))
            .or(full);
        let Some(full_obj) = full else { continue };
        let Some(full_url_raw) = full_obj.get("url").and_then(|u| u.as_str()) else { continue };
        let preview_url_raw = preview
            .and_then(|p| p.get("url"))
            .and_then(|u| u.as_str())
            .unwrap_or(full_url_raw);
        let (Some(media_url), Some(preview_url)) =
            (wrap_media_proxy_url(full_url_raw), wrap_media_proxy_url(preview_url_raw))
        else {
            continue;
        };
        let parse_dim = |obj: &serde_json::Value, key: &str| -> u32 {
            obj.get(key)
                .and_then(|v| v.as_str().and_then(|s| s.parse::<u32>().ok()).or_else(|| v.as_u64().map(|n| n as u32)))
                .unwrap_or(200)
        };
        let id = entry.get("id").and_then(|v| v.as_str()).unwrap_or("gif").to_string();
        let title = entry
            .get("title")
            .and_then(|v| v.as_str())
            .filter(|s| !s.trim().is_empty())
            .unwrap_or("GIF")
            .to_string();
        items.push(GifSearchItem {
            id,
            title,
            preview_url,
            media_url,
            width: parse_dim(full_obj, "width"),
            height: parse_dim(full_obj, "height"),
            mime: "image/gif".to_string(),
        });
    }
    let next_pos = root.get("pagination").and_then(|p| {
        let offset = p.get("offset").and_then(|v| v.as_u64())?;
        let count = p.get("count").and_then(|v| v.as_u64())?;
        let total = p.get("total_count").and_then(|v| v.as_u64())?;
        let next = offset.saturating_add(count);
        (count > 0 && next < total).then(|| next.to_string())
    });
    Ok((items, next_pos))
}

fn parse_gifcities_response(body: &[u8], limit: usize) -> Result<Vec<GifSearchItem>, StatusCode> {
    let entries: Vec<serde_json::Value> =
        serde_json::from_slice(body).map_err(|_| StatusCode::BAD_GATEWAY)?;
    let mut seen = std::collections::HashSet::new();
    let mut preferred = Vec::new();
    let mut fallback = Vec::new();
    for entry in entries {
        let Some(gif_path) = entry.get("gif").and_then(|v| v.as_str()).map(str::trim) else {
            continue;
        };
        let Some((ts, orig)) = gif_path.split_once('/') else {
            continue;
        };
        if ts.is_empty() || !ts.bytes().all(|b| b.is_ascii_digit()) {
            continue;
        }
        let orig_lower = orig.to_ascii_lowercase();
        if !(orig_lower.starts_with("http://") || orig_lower.starts_with("https://"))
            || !orig_lower.ends_with(".gif")
        {
            continue;
        }
        let checksum = entry
            .get("checksum")
            .and_then(|v| v.as_str())
            .filter(|s| !s.is_empty())
            .unwrap_or(gif_path);
        if !seen.insert(checksum.to_string()) {
            continue;
        }
        let raw_url = format!("https://web.archive.org/web/{ts}if_/{orig}");
        let Some(proxied_url) = wrap_media_proxy_url(&raw_url) else {
            continue;
        };
        let width = entry.get("width").and_then(|v| v.as_u64()).unwrap_or(0) as u32;
        let height = entry.get("height").and_then(|v| v.as_u64()).unwrap_or(0) as u32;
        let title = entry
            .get("url_text")
            .and_then(|v| v.as_str())
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("GIF")
            .chars()
            .take(64)
            .collect::<String>();
        let item = GifSearchItem {
            id: checksum.chars().take(24).collect(),
            title,
            preview_url: proxied_url.clone(),
            media_url: proxied_url,
            width: if width > 0 { width } else { 160 },
            height: if height > 0 { height } else { 160 },
            mime: "image/gif".to_string(),
        };
        let aspect_ok = if width >= 48 && height >= 48 {
            let ratio = width as f32 / height as f32;
            (0.35..=2.8).contains(&ratio)
        } else {
            false
        };
        if aspect_ok {
            preferred.push(item);
            if preferred.len() >= limit {
                break;
            }
        } else if fallback.len() < limit {
            fallback.push(item);
        }
    }
    if preferred.len() < 4 {
        for item in fallback {
            if preferred.len() >= limit {
                break;
            }
            preferred.push(item);
        }
    }
    Ok(preferred)
}

async fn fetch_gifcities_gifs(
    state: &RelayState,
    query: Option<&str>,
    limit: usize,
) -> Result<GifSearchResponse, StatusCode> {
    let q = query.map(str::trim).filter(|s| !s.is_empty()).unwrap_or("party");
    let url = format!(
        "https://gifcities.archive.org/api/v1/gifsearch?q={}",
        percent_encode_component(q)
    );
    let resp = state
        .ohttp_http
        .get(&url)
        .header(header::USER_AGENT, GIF_USER_AGENT)
        .send()
        .await
        .map_err(|_| StatusCode::BAD_GATEWAY)?;
    if !resp.status().is_success() {
        return Err(StatusCode::BAD_GATEWAY);
    }
    let body = read_body_capped(resp, MAX_GIF_UPSTREAM_JSON_BYTES).await?;
    let items = parse_gifcities_response(&body, limit)?;
    Ok(GifSearchResponse {
        items,
        next_pos: None,
        provider: "gifcities".to_string(),
        proxied: true,
    })
}

async fn fetch_upstream_gifs(
    state: &RelayState,
    query: Option<&str>,
    limit: usize,
    pos: Option<&str>,
) -> Result<GifSearchResponse, StatusCode> {
    let provider = state.config.gif_provider.trim().to_ascii_lowercase();
    let cache_key = (
        provider.clone(),
        query.unwrap_or("").trim().to_ascii_lowercase(),
        limit,
        pos.unwrap_or("").trim().to_string(),
    );
    let Some(api_key) = state
        .config
        .gif_api_key
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    else {
        if provider == "local" {
            let items = local_gif_items(query.unwrap_or(""), limit);
            return Ok(GifSearchResponse {
                items,
                next_pos: None,
                provider: "local".to_string(),
                proxied: true,
            });
        }
        if let Ok(mut cache) = gif_proxy_cache().lock() {
            if let Some(hit) = cache.get_search(&cache_key, Instant::now()) {
                return Ok(hit);
            }
        }
        return match fetch_gifcities_gifs(state, query, limit).await {
            Ok(res) => {
                if let Ok(mut cache) = gif_proxy_cache().lock() {
                    cache.put_search(cache_key, res.clone(), Instant::now());
                }
                Ok(res)
            }
            Err(_) => {
                let items = local_gif_items(query.unwrap_or(""), limit);
                Ok(GifSearchResponse {
                    items,
                    next_pos: None,
                    provider: "local".to_string(),
                    proxied: true,
                })
            }
        };
    };

    if let Ok(mut cache) = gif_proxy_cache().lock() {
        if let Some(hit) = cache.get_search(&cache_key, Instant::now()) {
            return Ok(hit);
        }
    }
    let encoded_key = percent_encode_component(api_key);
    let url = match provider.as_str() {
        "giphy" => match query {
            Some(q) if !q.is_empty() => format!(
                "https://api.giphy.com/v1/gifs/search?api_key={encoded_key}&q={}&limit={limit}&offset={}&rating=pg-13",
                percent_encode_component(q),
                pos.and_then(|p| p.parse::<u32>().ok()).unwrap_or(0)
            ),
            _ => format!(
                "https://api.giphy.com/v1/gifs/trending?api_key={encoded_key}&limit={limit}&offset={}&rating=pg-13",
                pos.and_then(|p| p.parse::<u32>().ok()).unwrap_or(0)
            ),
        },
        "tenor" => match query {
            Some(q) if !q.is_empty() => format!(
                "https://tenor.googleapis.com/v2/search?key={encoded_key}&q={}&limit={limit}&media_filter=gif,tinygif{}",
                percent_encode_component(q),
                pos.filter(|p| !p.is_empty())
                    .map(|p| format!("&pos={}", percent_encode_component(p)))
                    .unwrap_or_default()
            ),
            _ => format!(
                "https://tenor.googleapis.com/v2/featured?key={encoded_key}&limit={limit}&media_filter=gif,tinygif{}",
                pos.filter(|p| !p.is_empty())
                    .map(|p| format!("&pos={}", percent_encode_component(p)))
                    .unwrap_or_default()
            ),
        },
        _ => match query {
            Some(q) if !q.is_empty() => format!(
                "https://api.klipy.com/api/v1/{encoded_key}/gifs/search?q={}&per_page={limit}&limit={limit}{}",
                percent_encode_component(q),
                pos.and_then(|p| p.parse::<u32>().ok())
                    .map(|page| format!("&page={page}"))
                    .unwrap_or_default()
            ),
            _ => format!(
                "https://api.klipy.com/api/v1/{encoded_key}/gifs/trending?per_page={limit}&limit={limit}{}",
                pos.and_then(|p| p.parse::<u32>().ok())
                    .map(|page| format!("&page={page}"))
                    .unwrap_or_default()
            ),
        },
    };

    let resp = state
        .ohttp_http
        .get(&url)
        .header(header::USER_AGENT, GIF_USER_AGENT)
        .send()
        .await
        .map_err(|_| StatusCode::BAD_GATEWAY)?;
    if !resp.status().is_success() {
        return Err(StatusCode::BAD_GATEWAY);
    }
    let body = read_body_capped(resp, MAX_GIF_UPSTREAM_JSON_BYTES).await?;
    let (items, next_pos) = if provider == "giphy" {
        parse_giphy_response(&body)?
    } else {
        parse_tenor_like_response(&body)?
    };
    let result = GifSearchResponse {
        items,
        next_pos,
        provider: if provider.is_empty() { "klipy".to_string() } else { provider },
        proxied: true,
    };
    if let Ok(mut cache) = gif_proxy_cache().lock() {
        cache.put_search(cache_key, result.clone(), Instant::now());
    }
    Ok(result)
}

pub(crate) async fn get_trending_gifs(
    State(state): State<Arc<RelayState>>,
    Query(query): Query<GifTrendingQuery>,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    let pos = query.pos.as_deref().map(str::trim);
    if pos.is_some_and(|p| p.len() > MAX_GIF_POS_LEN) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    match fetch_upstream_gifs(&state, None, clamp_limit(query.limit), pos).await {
        Ok(res) => (
            [(header::CACHE_CONTROL, "no-store")],
            Json(res),
        )
            .into_response(),
        Err(status) => status.into_response(),
    }
}

pub(crate) async fn search_gifs(
    State(state): State<Arc<RelayState>>,
    Query(query): Query<GifSearchQuery>,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    let q = query.q.trim();
    if q.len() > MAX_GIF_QUERY_LEN || q.chars().any(char::is_control) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let pos = query.pos.as_deref().map(str::trim);
    if pos.is_some_and(|p| p.len() > MAX_GIF_POS_LEN) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let effective_q = (!q.is_empty()).then_some(q);
    match fetch_upstream_gifs(&state, effective_q, clamp_limit(query.limit), pos).await {
        Ok(res) => (
            [(header::CACHE_CONTROL, "no-store")],
            Json(res),
        )
            .into_response(),
        Err(status) => status.into_response(),
    }
}

pub(crate) async fn get_local_gif(
    State(state): State<Arc<RelayState>>,
    Path(filename): Path<String>,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    let Some(id) = filename.strip_suffix(".gif") else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let Some(bytes) = local_gif_bytes(id) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    (
        [
            (header::CONTENT_TYPE, "image/gif"),
            (header::X_CONTENT_TYPE_OPTIONS, "nosniff"),
            (header::CACHE_CONTROL, "public, max-age=3600"),
        ],
        bytes,
    )
        .into_response()
}

pub(crate) async fn proxy_gif_media(
    State(state): State<Arc<RelayState>>,
    Query(query): Query<GifMediaQuery>,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    let validated_url = match validate_gif_media_url(query.url.trim()) {
        Ok(u) => u,
        Err(status) => return status.into_response(),
    };
    let provider = state.config.gif_provider.trim().to_ascii_lowercase();
    let has_key = state
        .config
        .gif_api_key
        .as_deref()
        .map(str::trim)
        .is_some_and(|s| !s.is_empty());
    if !has_key && provider == "local" {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if let Ok(mut cache) = gif_proxy_cache().lock() {
        if let Some((ct, cached_bytes)) = cache.get_media(&validated_url, Instant::now()) {
            return (
                [
                    (header::CONTENT_TYPE, ct),
                    (header::X_CONTENT_TYPE_OPTIONS, "nosniff"),
                    (header::CACHE_CONTROL, "private, max-age=300"),
                ],
                cached_bytes,
            )
                .into_response();
        }
    }
    let resp = match state
        .ohttp_http
        .get(&validated_url)
        .header(header::USER_AGENT, GIF_USER_AGENT)
        .send()
        .await
    {
        Ok(r) => r,
        Err(_) => return StatusCode::BAD_GATEWAY.into_response(),
    };
    if !resp.status().is_success() {
        return StatusCode::BAD_GATEWAY.into_response();
    }
    let content_type = resp
        .headers()
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .split(';')
        .next()
        .unwrap_or("")
        .trim()
        .to_ascii_lowercase();
    if content_type != "image/gif" && content_type != "image/webp" {
        return StatusCode::BAD_GATEWAY.into_response();
    }
    let bytes = match read_body_capped(resp, MAX_GIF_MEDIA_BYTES).await {
        Ok(b) => b,
        Err(status) => return status.into_response(),
    };
    let out_ct = if content_type == "image/webp" {
        "image/webp"
    } else {
        "image/gif"
    };
    if let Ok(mut cache) = gif_proxy_cache().lock() {
        cache.put_media(validated_url, out_ct, bytes.clone(), Instant::now());
    }
    (
        [
            (header::CONTENT_TYPE, out_ct),
            (header::X_CONTENT_TYPE_OPTIONS, "nosniff"),
            (header::CACHE_CONTROL, "private, max-age=300"),
        ],
        bytes,
    )
        .into_response()
}

fn local_gif_bytes(id: &str) -> Option<Vec<u8>> {
    static CACHE: OnceLock<Vec<(&'static str, Vec<u8>)>> = OnceLock::new();
    let table = CACHE.get_or_init(|| {
        LOCAL_GIFS
            .iter()
            .map(|def| (def.id, encode_animated_gif16(&def.palette, &(def.frames)(), 18)))
            .collect()
    });
    table.iter().find(|(k, _)| *k == id).map(|(_, v)| v.clone())
}

/// Pure-Rust GIF89a encoder for 16x16 16-color multi-frame animated sprites (`NETSCAPE2.0` infinite loop).
/// Uses fixed 5-bit LZW codes (`min_code_size = 4`, clear code `16`, EOI `17`) resetting every 12 pixels
/// so the code width never overflows and every compliant decoder (Android `ImageDecoder`, browsers) renders cleanly.
pub(crate) fn encode_animated_gif16(palette: &[[u8; 3]; 16], frames: &[Vec<u8>], delay_cs: u16) -> Vec<u8> {
    let mut out = Vec::with_capacity(2048);
    // Header
    out.extend_from_slice(b"GIF89a");
    // Logical Screen Descriptor: 16x16, GCT flag=1, color res=3, sort=0, GCT size=3 (2^(3+1) = 16 colors)
    out.extend_from_slice(&16u16.to_le_bytes());
    out.extend_from_slice(&16u16.to_le_bytes());
    out.push(0b1011_0011);
    out.push(0); // bg color index
    out.push(0); // pixel aspect ratio
    // Global Color Table (16 * 3 = 48 bytes)
    for rgb in palette {
        out.extend_from_slice(rgb);
    }
    // NETSCAPE2.0 application extension (infinite loop: 0)
    out.extend_from_slice(&[
        0x21, 0xFF, 0x0B, b'N', b'E', b'T', b'S', b'C', b'A', b'P', b'E', b'2', b'.', b'0',
        0x03, 0x01, 0x00, 0x00, 0x00,
    ]);
    for frame in frames {
        debug_assert_eq!(frame.len(), 256);
        // Graphic Control Extension (disposal=2 restore to bg, delay in 1/100s)
        out.push(0x21);
        out.push(0xF9);
        out.push(0x04);
        out.push(0x08);
        out.extend_from_slice(&delay_cs.to_le_bytes());
        out.push(0x00); // transparent color index (unused)
        out.push(0x00); // block terminator
        // Image Descriptor (0, 0, 16, 16, no local color table)
        out.push(0x2C);
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&0u16.to_le_bytes());
        out.extend_from_slice(&16u16.to_le_bytes());
        out.extend_from_slice(&16u16.to_le_bytes());
        out.push(0x00);
        // LZW Minimum Code Size = 4
        let min_code_size = 4u8;
        out.push(min_code_size);
        let lzw_data = encode_lzw_5bit(frame);
        for chunk in lzw_data.chunks(255) {
            out.push(chunk.len() as u8);
            out.extend_from_slice(chunk);
        }
        out.push(0x00); // block terminator
    }
    out.push(0x3B); // GIF trailer
    out
}

fn encode_lzw_5bit(pixels: &[u8]) -> Vec<u8> {
    let mut bit_buf: u32 = 0;
    let mut bit_count: u32 = 0;
    let mut bytes = Vec::with_capacity((pixels.len() * 6) / 8 + 16);
    let mut emit = |code: u16| {
        bit_buf |= (code as u32) << bit_count;
        bit_count += 5;
        while bit_count >= 8 {
            bytes.push((bit_buf & 0xFF) as u8);
            bit_buf >>= 8;
            bit_count -= 8;
        }
    };
    const CLEAR: u16 = 16;
    const EOI: u16 = 17;
    emit(CLEAR);
    let mut emitted_since_clear = 0u8;
    for &p in pixels {
        emit((p & 0x0F) as u16);
        emitted_since_clear += 1;
        if emitted_since_clear >= 12 {
            emit(CLEAR);
            emitted_since_clear = 0;
        }
    }
    emit(EOI);
    if bit_count > 0 {
        bytes.push((bit_buf & 0xFF) as u8);
    }
    bytes
}

fn blank_frame() -> Vec<u8> {
    vec![0u8; 256]
}

fn set_px(frame: &mut [u8], x: i32, y: i32, color: u8) {
    if (0..16).contains(&x) && (0..16).contains(&y) {
        frame[(y as usize) * 16 + (x as usize)] = color;
    }
}

fn fill_rect(frame: &mut [u8], x0: i32, y0: i32, w: i32, h: i32, color: u8) {
    for y in y0..(y0 + h) {
        for x in x0..(x0 + w) {
            set_px(frame, x, y, color);
        }
    }
}

fn build_wave_frames() -> Vec<Vec<u8>> {
    let offsets = [-2i32, -1, 0, -1];
    offsets
        .into_iter()
        .map(|dx| {
            let mut f = blank_frame();
            fill_rect(&mut f, 2, 2, 12, 12, 6);
            fill_rect(&mut f, 5 + dx, 8, 6, 5, 1);
            fill_rect(&mut f, 5 + dx, 12, 6, 1, 2);
            // fingers
            fill_rect(&mut f, 5 + dx, 4, 1, 4, 1);
            fill_rect(&mut f, 7 + dx, 3, 1, 5, 1);
            fill_rect(&mut f, 9 + dx, 4, 1, 4, 1);
            fill_rect(&mut f, 11 + dx, 6, 1, 4, 1);
            // thumb
            fill_rect(&mut f, 3 + dx, 8, 2, 2, 1);
            // shine & motion marks
            set_px(&mut f, 6 + dx, 9, 3);
            set_px(&mut f, 13, 4 + dx.abs(), 5);
            set_px(&mut f, 12, 3 + dx.abs(), 4);
            f
        })
        .collect()
}

fn build_party_frames() -> Vec<Vec<u8>> {
    let colors = [1u8, 2, 3, 4, 5, 6];
    (0..4)
        .map(|t| {
            let mut f = blank_frame();
            fill_rect(&mut f, 1, 1, 14, 14, 7);
            // party cone
            for row in 0..7 {
                fill_rect(&mut f, 3, 12 - row, 7 - row, 1, 2);
            }
            fill_rect(&mut f, 4, 11, 2, 1, 1);
            fill_rect(&mut f, 3, 9, 3, 1, 4);
            // animated confetti dots
            for i in 0..10i32 {
                let x = 2 + (i * 3 + t * 2) % 13;
                let y = 2 + (i * 5 + t * 3) % 11;
                let c = colors[((i + t) as usize) % colors.len()];
                set_px(&mut f, x, y, c);
            }
            f
        })
        .collect()
}

fn build_thumbs_frames() -> Vec<Vec<u8>> {
    let bob = [0i32, -1, -2, -1];
    bob.into_iter()
        .map(|dy| {
            let mut f = blank_frame();
            fill_rect(&mut f, 1, 1, 14, 14, 6);
            // cuff
            fill_rect(&mut f, 2, 9 + dy, 3, 5, 3);
            set_px(&mut f, 3, 10 + dy, 4);
            // palm
            fill_rect(&mut f, 5, 8 + dy, 7, 5, 1);
            fill_rect(&mut f, 11, 9 + dy, 1, 3, 2);
            // thumb
            fill_rect(&mut f, 6, 4 + dy, 3, 4, 1);
            set_px(&mut f, 7, 5 + dy, 5);
            // sparkle
            if dy <= -1 {
                set_px(&mut f, 12, 4, 7);
                set_px(&mut f, 13, 3, 5);
            }
            f
        })
        .collect()
}

fn build_heart_frames() -> Vec<Vec<u8>> {
    let big_heart: &[&str] = &[
        "................",
        "................",
        "....111..111....",
        "...1221112111...",
        "..123211111111..",
        "..122111111141..",
        "..111111111141..",
        "...1111111141...",
        "....11111141....",
        ".....111141.....",
        "......1141......",
        ".......11.......",
        "................",
        "................",
        "................",
        "................",
    ];
    let small_heart: &[&str] = &[
        "................",
        "................",
        "................",
        ".....11..11.....",
        "....12111111....",
        "....12111141....",
        "....11111441....",
        ".....111441.....",
        "......1141......",
        ".......11.......",
        "................",
        "................",
        "................",
        "................",
        "................",
        "................",
    ];
    [big_heart, small_heart, big_heart, small_heart]
        .into_iter()
        .map(|art| {
            let mut f = vec![5u8; 256];
            for (y, row) in art.iter().enumerate() {
                for (x, ch) in row.bytes().enumerate() {
                    if ch != b'.' {
                        f[y * 16 + x] = ch - b'0';
                    }
                }
            }
            f
        })
        .collect()
}

fn build_fire_frames() -> Vec<Vec<u8>> {
    let shifts = [0i32, 1, 0, -1];
    shifts
        .into_iter()
        .map(|sx| {
            let mut f = blank_frame();
            fill_rect(&mut f, 1, 1, 14, 14, 6);
            // outer flame
            fill_rect(&mut f, 4, 9, 8, 5, 1);
            fill_rect(&mut f, 5, 6, 6, 4, 1);
            fill_rect(&mut f, 6 + sx, 3, 3, 4, 1);
            set_px(&mut f, 7 + sx, 2, 7);
            // mid flame
            fill_rect(&mut f, 5, 9, 6, 4, 2);
            fill_rect(&mut f, 6 + sx, 6, 4, 3, 2);
            // hot core
            fill_rect(&mut f, 6, 10, 4, 3, 3);
            fill_rect(&mut f, 7, 9, 2, 2, 4);
            f
        })
        .collect()
}

fn build_laugh_frames() -> Vec<Vec<u8>> {
    let shifts = [0i32, 1, 0, -1];
    shifts
        .into_iter()
        .map(|dy| {
            let mut f = blank_frame();
            fill_rect(&mut f, 1, 1, 14, 14, 7);
            // face circle-ish
            fill_rect(&mut f, 4, 2 + dy, 8, 12, 1);
            fill_rect(&mut f, 2, 4 + dy, 12, 8, 1);
            fill_rect(&mut f, 3, 3 + dy, 10, 10, 1);
            // eyes (squinting)
            fill_rect(&mut f, 4, 6 + dy, 3, 1, 3);
            fill_rect(&mut f, 9, 6 + dy, 3, 1, 3);
            // tears
            set_px(&mut f, 3, 7 + dy, 5);
            set_px(&mut f, 2, 8 + dy, 5);
            set_px(&mut f, 12, 7 + dy, 5);
            set_px(&mut f, 13, 8 + dy, 5);
            // big laugh mouth
            fill_rect(&mut f, 5, 9 + dy, 6, 3, 3);
            fill_rect(&mut f, 5, 9 + dy, 6, 1, 4);
            f
        })
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn decode_lzw_5bit(data: &[u8]) -> Vec<u8> {
        let mut bit_pos = 0usize;
        let read_code = |pos: &mut usize| -> Option<u16> {
            if *pos + 5 > data.len() * 8 {
                return None;
            }
            let byte_idx = *pos / 8;
            let bit_off = *pos % 8;
            let lo = data[byte_idx] as u16;
            let hi = data.get(byte_idx + 1).copied().unwrap_or(0) as u16;
            let code = ((lo | (hi << 8)) >> bit_off) & 0x1F;
            *pos += 5;
            Some(code)
        };
        let mut pixels = Vec::new();
        while let Some(code) = read_code(&mut bit_pos) {
            if code == 16 {
                continue;
            }
            if code == 17 {
                break;
            }
            assert!(code < 16, "unexpected LZW code {code}");
            pixels.push(code as u8);
        }
        pixels
    }

    #[test]
    fn local_gifs_are_valid_animated_gif89a() {
        for def in LOCAL_GIFS {
            let bytes = local_gif_bytes(def.id).expect("local gif bytes");
            assert!(bytes.starts_with(b"GIF89a"), "{} missing GIF89a header", def.id);
            assert!(bytes.ends_with(&[0x3B]), "{} missing trailer", def.id);
            assert!(bytes.len() < 3 * 1024, "{} too large: {} bytes", def.id, bytes.len());
            assert!(
                bytes.windows(11).any(|w| w == b"NETSCAPE2.0"),
                "{} missing NETSCAPE2.0 loop block",
                def.id
            );
            // Parse sub-blocks and decode each 0x2C image frame
            let mut pos = 6 + 7 + 48 + 19; // header + LSD + GCT + NETSCAPE2.0
            let mut frames = 0;
            while pos < bytes.len() && bytes[pos] != 0x3B {
                assert_eq!(bytes[pos], 0x21);
                assert_eq!(bytes[pos + 1], 0xF9);
                pos += 8; // GCE
                assert_eq!(bytes[pos], 0x2C);
                pos += 10; // Image descriptor
                assert_eq!(bytes[pos], 4); // min_code_size
                pos += 1;
                let mut lzw = Vec::new();
                while bytes[pos] != 0 {
                    let len = bytes[pos] as usize;
                    pos += 1;
                    lzw.extend_from_slice(&bytes[pos..pos + len]);
                    pos += len;
                }
                pos += 1; // block terminator
                let px = decode_lzw_5bit(&lzw);
                assert_eq!(px.len(), 256, "{} frame {frames} decoded {} px", def.id, px.len());
                frames += 1;
            }
            assert!((2..=4).contains(&frames), "{} expected 2..=4 frames, got {frames}", def.id);
        }
    }

    #[test]
    fn ssrf_validator_rejects_bad_urls_and_accepts_allowlisted_cdns() {
        for bad in [
            "http://media.tenor.com/a.gif",
            "https://127.0.0.1/a.gif",
            "https://169.254.169.254/latest/meta-data/",
            "https://[::1]/a.gif",
            "https://10.0.0.1/a.gif",
            "https://evil.example/a.gif",
            "https://media.tenor.com.evil.example/a.gif",
            "https://user:pass@media.tenor.com/a.gif",
            "https://media.tenor.com:8443/a.gif",
            "file:///etc/passwd",
            "not a url",
            "",
        ] {
            assert!(
                validate_gif_media_url(bad).is_err(),
                "expected rejection for {bad}"
            );
        }
        for good in [
            "https://media.tenor.com/abc/tenor.gif",
            "https://media2.giphy.com/media/xyz/giphy.gif",
            "https://static.klipy.com/ii/123.gif",
            "https://cdn.klipy.com/ii/456.gif",
            "https://assets.klipy.com/ii/789.gif",
            "https://upload.wikimedia.org/wikipedia/commons/8/81/Cat_funny_gif.gif",
            "https://web.archive.org/web/20091020083540if_/http://geocities.com/cat/spdlimage.gif",
        ] {
            assert!(
                validate_gif_media_url(good).is_ok(),
                "expected acceptance for {good}"
            );
        }
        for bad_archive in [
            "https://web.archive.org/web/20091020083540/http://geocities.com/cat/spdlimage.gif",
            "https://web.archive.org/web/20091020083540if_/http://example.com/index.html",
            "https://web.archive.org/save/http://example.com/a.gif",
        ] {
            assert!(
                validate_gif_media_url(bad_archive).is_err(),
                "expected rejection for {bad_archive}"
            );
        }
    }

    #[test]
    fn parse_gifcities_and_klipy_numeric_id() {
        let gc = br#"[
            {"url_text":"cat party","gif":"20091020083540/http://geocities.com/a/cat.gif","checksum":"CHK1","width":120,"height":120},
            {"url_text":"cat dup","gif":"20091020083540/http://geocities.com/a/cat.gif","checksum":"CHK1","width":120,"height":120},
            {"url_text":"not a gif","gif":"20091020083540/http://geocities.com/a/page.html","checksum":"CHK2","width":120,"height":120},
            {"url_text":"tiny","gif":"20091020083540/http://geocities.com/a/tiny.gif","checksum":"CHK3","width":16,"height":16}
        ]"#;
        let items = parse_gifcities_response(gc, 10).expect("gifcities parse");
        assert_eq!(items.len(), 2);
        assert_eq!(items[0].id, "CHK1");
        assert!(items[0].media_url.starts_with("/v1/gifs/media?url="));
        assert!(items[0].media_url.contains("web.archive.org"));

        let klipy = br#"{
            "result": true,
            "data": {
                "data": [{
                    "id": 8041071659142944,
                    "title": "Hello",
                    "file": {
                        "md": {"gif": {"url": "https://static.klipy.com/md.gif", "width": 320, "height": 240}},
                        "sm": {"gif": {"url": "https://static.klipy.com/sm.gif", "width": 160, "height": 120}}
                    }
                }]
            }
        }"#;
        let (parsed, _) = parse_tenor_like_response(klipy).expect("klipy parse");
        assert_eq!(parsed.len(), 1);
        assert_eq!(parsed[0].id, "8041071659142944");
        assert!(parsed[0].media_url.contains("md.gif"));
        assert!(parsed[0].preview_url.contains("sm.gif"));
    }

    #[test]
    fn gif_proxy_cache_hits_and_evicts_bounds() {
        let mut cache = GifProxyCache::default();
        let now = Instant::now();
        for i in 0..(GIF_SEARCH_CACHE_MAX_ENTRIES + 4) {
            let key = ("gifcities".to_string(), format!("q{i}"), 20, "".to_string());
            cache.put_search(
                key,
                GifSearchResponse {
                    items: vec![],
                    next_pos: None,
                    provider: "gifcities".to_string(),
                    proxied: true,
                },
                now + Duration::from_millis(i as u64),
            );
        }
        assert!(cache.searches.len() <= GIF_SEARCH_CACHE_MAX_ENTRIES);
        let latest = ("gifcities".to_string(), format!("q{}", GIF_SEARCH_CACHE_MAX_ENTRIES + 3), 20, "".to_string());
        assert!(cache.get_search(&latest, now + Duration::from_secs(1)).is_some());

        for i in 0..(GIF_MEDIA_CACHE_MAX_ENTRIES + 3) {
            cache.put_media(
                format!("https://media.tenor.com/{i}.gif"),
                "image/gif",
                vec![0u8; 64],
                now + Duration::from_millis(i as u64),
            );
        }
        assert!(cache.media.len() <= GIF_MEDIA_CACHE_MAX_ENTRIES);
        assert!(cache.media_bytes <= GIF_MEDIA_CACHE_MAX_BYTES);
    }

    #[test]
    fn local_gif_search_matches_prefixes_and_multiword_queries() {
        let multi = local_gif_items("happy birthday", 10);
        assert!(multi.iter().any(|i| i.id == "party"));
        let prefix = local_gif_items("hea", 10);
        assert!(prefix.iter().any(|i| i.id == "heart"));
        let thumbs = local_gif_items("thumbs up", 10);
        assert_eq!(thumbs.first().map(|i| i.id.as_str()), Some("thumbs_up"));
    }
}
