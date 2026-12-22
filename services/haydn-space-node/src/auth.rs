use hmac::{Hmac, Mac};
use rand_core::{OsRng, RngCore};
use sha2::Sha256;
use std::fs::{self, File};
use std::io::Write;
use std::net::Ipv6Addr;
use std::path::Path;
use std::str::FromStr;

type HmacSha256 = Hmac<Sha256>;

/// Verified session token claims bound to BOTH account AND authorized Falcon device ID + statement revision (Audit C-04).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SessionClaims {
    pub account_id_hex: String,
    pub device_id_hex: String,
    pub statement_revision: u64,
    pub expires_at_ms: u64,
}

/// Fast sub-microsecond HMAC-SHA256 session token signer/verifier for WebSocket & HTTP paths.
/// Issued ONLY after verifying a post-quantum Falcon-512 `AccountStatement` + `RequestProof`.
#[derive(Clone)]
pub struct SessionAuth {
    secret: [u8; 32],
}

impl SessionAuth {
    pub fn random() -> Self {
        let mut secret = [0u8; 32];
        OsRng.fill_bytes(&mut secret);
        Self { secret }
    }

    pub fn load_or_create(path: &Path) -> std::io::Result<Self> {
        if let Ok(raw) = fs::read(path) {
            if raw.len() == 32 {
                let mut secret = [0u8; 32];
                secret.copy_from_slice(&raw);
                return Ok(Self { secret });
            }
        }
        let auth = Self::random();
        if let Some(parent) = path.parent() {
            fs::create_dir_all(parent)?;
        }
        let tmp = path.with_extension("tmp");
        {
            let mut f = File::create(&tmp)?;
            f.write_all(&auth.secret)?;
            f.sync_data()?;
        }
        #[cfg(unix)]
        {
            use std::os::unix::fs::PermissionsExt;
            let _ = fs::set_permissions(&tmp, fs::Permissions::from_mode(0o600));
        }
        fs::rename(tmp, path)?;
        Ok(auth)
    }

    pub fn issue_token(
        &self,
        account_id_hex: &str,
        device_id_hex: &str,
        statement_revision: u64,
        expires_at_ms: u64,
    ) -> String {
        let payload = format!("{account_id_hex}.{device_id_hex}.{statement_revision}.{expires_at_ms}");
        let mut mac = HmacSha256::new_from_slice(&self.secret).expect("valid HMAC key");
        mac.update(payload.as_bytes());
        let tag = hex::encode(mac.finalize().into_bytes());
        format!("{payload}.{tag}")
    }

    pub fn verify_claims(&self, token: &str, now_ms: u64) -> Option<SessionClaims> {
        let mut parts = token.split('.');
        let acct = parts.next()?;
        let dev = parts.next()?;
        let rev_str = parts.next()?;
        let exp_str = parts.next()?;
        let tag_hex = parts.next()?;
        if parts.next().is_some() {
            return None;
        }
        let rev: u64 = rev_str.parse().ok()?;
        let exp_ms: u64 = exp_str.parse().ok()?;
        if now_ms > exp_ms
            || acct.is_empty()
            || acct.len() > 128
            || dev.is_empty()
            || dev.len() > 128
        {
            return None;
        }
        let tag = hex::decode(tag_hex).ok()?;
        let payload = format!("{acct}.{dev}.{rev_str}.{exp_str}");
        let mut mac = HmacSha256::new_from_slice(&self.secret).expect("valid HMAC key");
        mac.update(payload.as_bytes());
        mac.verify_slice(&tag).ok()?;
        Some(SessionClaims {
            account_id_hex: acct.to_string(),
            device_id_hex: dev.to_string(),
            statement_revision: rev,
            expires_at_ms: exp_ms,
        })
    }

    pub fn verify_token(&self, token: &str, now_ms: u64) -> Option<String> {
        self.verify_claims(token, now_ms).map(|c| c.account_id_hex)
    }
}

/// Canonical origin authority matching `haydn-relay::canonicalize_origin_authority`
/// and Android `HttpRelayClient.originAuthority` byte-for-byte.
pub fn canonicalize_origin_authority(raw: &str) -> Result<String, String> {
    let trimmed = raw.trim().to_ascii_lowercase();
    let (scheme_opt, authority) = if let Some(rest) = trimmed.strip_prefix("https://") {
        (Some("https"), rest.trim_end_matches('/'))
    } else if let Some(rest) = trimmed.strip_prefix("http://") {
        (Some("http"), rest.trim_end_matches('/'))
    } else {
        (None, trimmed.as_str())
    };
    if authority.is_empty()
        || authority.contains("://")
        || authority.contains('/')
        || authority.contains('?')
        || authority.contains('#')
        || authority.contains('@')
        || authority.chars().any(|c| c.is_whitespace() || c.is_control())
    {
        return Err(format!("invalid public origin authority: {raw:?}"));
    }
    let (host, port): (&str, Option<u16>) = if let Some(after_open) = authority.strip_prefix('[') {
        let Some((addr_str, rest)) = after_open.split_once(']') else {
            return Err(format!("malformed bracketed IPv6 authority: {raw:?}"));
        };
        if Ipv6Addr::from_str(addr_str).is_err() {
            return Err(format!("invalid IPv6 address in authority: {raw:?}"));
        }
        let port = if rest.is_empty() {
            None
        } else if let Some(p_str) = rest.strip_prefix(':') {
            let p = p_str
                .parse::<u16>()
                .map_err(|_| format!("invalid port in authority: {raw:?}"))?;
            if p == 0 {
                return Err(format!("port 0 invalid in authority: {raw:?}"));
            }
            Some(p)
        } else {
            return Err(format!("malformed bracketed IPv6 authority suffix: {raw:?}"));
        };
        (&authority[..=addr_str.len() + 1], port)
    } else if let Some((h, p_str)) = authority.rsplit_once(':') {
        let p = p_str
            .parse::<u16>()
            .map_err(|_| format!("invalid port in authority: {raw:?}"))?;
        if p == 0 {
            return Err(format!("port 0 invalid in authority: {raw:?}"));
        }
        (h, Some(p))
    } else {
        (authority, None)
    };
    if host.is_empty() || host.starts_with('.') || host.ends_with('.') || host.contains("..") {
        return Err(format!("empty or malformed host: {raw:?}"));
    }
    let is_loopback_host = host == "127.0.0.1" || host == "10.0.2.2" || host == "localhost" || host == "[::1]";
    let default_port = match scheme_opt {
        Some("https") => Some(443),
        Some("http") => Some(80),
        _ => {
            if is_loopback_host {
                Some(80)
            } else {
                Some(443)
            }
        }
    };
    let canonical = match port {
        None => host.to_string(),
        Some(p) if Some(p) == default_port => host.to_string(),
        Some(p) => format!("{host}:{p}"),
    };
    Ok(canonical)
}

/// Origin-bound `RequestProof.target` string matching `haydn-relay::origin_scoped_target`.
pub fn origin_scoped_target(origin_authority: &str, route_target: &str) -> String {
    let clean = canonicalize_origin_authority(origin_authority).unwrap_or_else(|_| {
        origin_authority
            .trim()
            .to_ascii_lowercase()
            .chars()
            .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.' | ':' | '[' | ']'))
            .collect()
    });
    format!("/origin/{clean}{route_target}")
}
