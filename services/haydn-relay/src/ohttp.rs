//! 2-hop Oblivious HTTP (OHTTP) relay gateway (`GET /v1/ohttp/key` + `POST /v1/ohttp`).
//!
//! Splits IP address from request content:
//! - Hop 1 (OHTTP Gateway) sees client IP, cannot decrypt inner request or target headers.
//! - Hop 2 (Target Haydn Relay) sees inner request, never sees client IP.
//!
//! SSRF hardening:
//! - Disabled unless operator explicitly configures `ohttp_allowed_targets` (`HAYDN_OHTTP_ALLOWED_TARGETS`).
//! - Strictly forwards ONLY to allowlisted canonical target origins and `/v1/...` paths with zero redirects.

use crate::*;
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Nonce};
use hmac::Hmac;
use std::collections::HashMap;

type HmacSha256 = Hmac<Sha256>;

const OHTTP_MAX_RESPONSE_BYTES: usize = 8 * 1024 * 1024;
const OHTTP_INFO_REQ: &[u8] = b"haydn.ohttp.req.v1";
const OHTTP_INFO_RESP: &[u8] = b"haydn.ohttp.resp.v1";

pub(crate) struct OhttpGatewayKeys {
    pub key_id: String,
    pub private_key: [u8; 32],
    pub public_key: [u8; 32],
}

impl OhttpGatewayKeys {
    pub fn generate() -> Self {
        let mut priv_key = [0u8; 32];
        OsRng.fill_bytes(&mut priv_key);
        x25519::clamp(&mut priv_key);
        let pub_key = x25519::public_from_private(&priv_key);
        let id_digest = Sha256::digest(pub_key);
        let key_id = hex::encode(&id_digest[..8]);
        Self {
            key_id,
            private_key: priv_key,
            public_key: pub_key,
        }
    }
}

#[derive(Serialize)]
pub(crate) struct OhttpKeyResponse {
    v: u32,
    key_id: String,
    public_key_hex: String,
    cipher: &'static str,
    gateway_enabled: bool,
    allowed_targets: Vec<String>,
}

#[derive(Deserialize)]
struct OhttpRequestEnvelope {
    v: u32,
    key_id: String,
    epk: String,
    ct: String,
}

#[derive(Serialize)]
struct OhttpResponseEnvelope {
    v: u32,
    ct: String,
}

#[derive(Deserialize)]
struct OhttpInnerRequest {
    target_origin: String,
    method: String,
    path: String,
    #[serde(default)]
    headers: HashMap<String, String>,
    #[serde(default)]
    body_b64: String,
}

#[derive(Serialize)]
struct OhttpInnerResponse {
    status: u16,
    body_b64: String,
}

pub(crate) async fn get_ohttp_key(State(state): State<Arc<RelayState>>) -> Json<OhttpKeyResponse> {
    Json(OhttpKeyResponse {
        v: 1,
        key_id: state.ohttp_keys.key_id.clone(),
        public_key_hex: hex::encode(state.ohttp_keys.public_key),
        cipher: "x25519-hkdf-sha256-chacha20poly1305",
        gateway_enabled: !state.config.ohttp_allowed_targets.is_empty(),
        allowed_targets: state.config.ohttp_allowed_targets.clone(),
    })
}

pub(crate) async fn forward_ohttp(
    State(state): State<Arc<RelayState>>,
    body: Bytes,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if state.config.ohttp_allowed_targets.is_empty() {
        return StatusCode::FORBIDDEN.into_response();
    }
    let Ok(env) = serde_json::from_slice::<OhttpRequestEnvelope>(&body) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    if env.v != 1 || env.key_id != state.ohttp_keys.key_id {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let Ok(epk_vec) = hex::decode(env.epk.trim()) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let Ok(epk): Result<[u8; 32], _> = epk_vec.try_into() else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let Ok(ct_bytes) = hex::decode(env.ct.trim()) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    if ct_bytes.len() <= 28 {
        return StatusCode::BAD_REQUEST.into_response();
    }

    let shared = x25519::scalar_mult(&state.ohttp_keys.private_key, &epk);
    if x25519::is_all_zero(&shared) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let mut salt = [0u8; 64];
    salt[..32].copy_from_slice(&epk);
    salt[32..].copy_from_slice(&state.ohttp_keys.public_key);
    let req_key = hkdf_sha256_32(&shared, &salt, OHTTP_INFO_REQ);
    let resp_key = hkdf_sha256_32(&shared, &salt, OHTTP_INFO_RESP);

    let cipher_req = ChaCha20Poly1305::new((&req_key).into());
    let req_nonce = Nonce::from_slice(&ct_bytes[..12]);
    let Ok(inner_plain) = cipher_req.decrypt(
        req_nonce,
        Payload {
            msg: &ct_bytes[12..],
            aad: env.key_id.as_bytes(),
        },
    ) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let Ok(inner) = serde_json::from_slice::<OhttpInnerRequest>(&inner_plain) else {
        return StatusCode::BAD_REQUEST.into_response();
    };

    // Strict SSRF prevention: target_origin MUST exactly match an operator-allowlisted target!
    let target_norm = inner.target_origin.trim().trim_end_matches('/').to_ascii_lowercase();
    let allowed = state
        .config
        .ohttp_allowed_targets
        .iter()
        .any(|t| t.trim().trim_end_matches('/').eq_ignore_ascii_case(&target_norm));
    if !allowed {
        return StatusCode::FORBIDDEN.into_response();
    }
    if !inner.path.starts_with("/v1/")
        || inner.path.len() > 512
        || inner.path.contains("..")
        || inner.path.contains("://")
        || inner.path.chars().any(|c| c.is_whitespace() || c.is_control())
    {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let method = match inner.method.to_ascii_uppercase().as_str() {
        "GET" => reqwest::Method::GET,
        "POST" => reqwest::Method::POST,
        "PUT" => reqwest::Method::PUT,
        "DELETE" => reqwest::Method::DELETE,
        _ => return StatusCode::BAD_REQUEST.into_response(),
    };
    let req_body = if inner.body_b64.is_empty() {
        Vec::new()
    } else {
        use base64::Engine as _;
        match base64::engine::general_purpose::STANDARD.decode(&inner.body_b64) {
            Ok(b) if b.len() <= MAX_RPC_BYTES => b,
            _ => return StatusCode::BAD_REQUEST.into_response(),
        }
    };

    let url = format!("{target_norm}{}", inner.path);
    let mut builder = state.ohttp_http.request(method, &url);
    for (k, v) in inner.headers {
        let kl = k.to_ascii_lowercase();
        if matches!(
            kl.as_str(),
            "content-type"
                | "x-haydn-proof"
                | "x-haydn-mailbox-cap"
                | "x-haydn-owner-session"
                | "x-haydn-owner-binding"
                | "x-haydn-owner-group-sig"
                | "x-haydn-backup-revision"
        ) && v.len() <= MAX_PROOF_HEADER_BYTES
        {
            builder = builder.header(kl, v);
        }
    }
    if !req_body.is_empty() {
        builder = builder.body(req_body);
    }

    let upstream = match builder.send().await {
        Ok(r) => r,
        Err(_) => return StatusCode::BAD_GATEWAY.into_response(),
    };
    let upstream_status = upstream.status().as_u16();
    let Ok(upstream_bytes) = upstream.bytes().await else {
        return StatusCode::BAD_GATEWAY.into_response();
    };
    if upstream_bytes.len() > OHTTP_MAX_RESPONSE_BYTES {
        return StatusCode::BAD_GATEWAY.into_response();
    }

    use base64::Engine as _;
    let inner_resp = OhttpInnerResponse {
        status: upstream_status,
        body_b64: base64::engine::general_purpose::STANDARD.encode(&upstream_bytes),
    };
    let Ok(resp_plain) = serde_json::to_vec(&inner_resp) else {
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    };
    let mut resp_nonce = [0u8; 12];
    OsRng.fill_bytes(&mut resp_nonce);
    let cipher_resp = ChaCha20Poly1305::new((&resp_key).into());
    let Ok(mut resp_ct) = cipher_resp.encrypt(
        Nonce::from_slice(&resp_nonce),
        Payload {
            msg: resp_plain.as_slice(),
            aad: env.key_id.as_bytes(),
        },
    ) else {
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    };
    let mut combined = Vec::with_capacity(12 + resp_ct.len());
    combined.extend_from_slice(&resp_nonce);
    combined.append(&mut resp_ct);

    Json(OhttpResponseEnvelope {
        v: 1,
        ct: hex::encode(combined),
    })
    .into_response()
}

pub(crate) fn hkdf_sha256_32(ikm: &[u8], salt: &[u8], info: &[u8]) -> [u8; 32] {
    let actual_salt = if salt.is_empty() { &[0u8; 32][..] } else { salt };
    let mut mac = <HmacSha256 as Mac>::new_from_slice(actual_salt).expect("hmac key");
    mac.update(ikm);
    let prk = mac.finalize().into_bytes();

    let mut mac2 = <HmacSha256 as Mac>::new_from_slice(&prk).expect("hmac prk");
    mac2.update(info);
    mac2.update(&[1u8]);
    let okm = mac2.finalize().into_bytes();
    let mut out = [0u8; 32];
    out.copy_from_slice(&okm[..32]);
    out
}

/// Pure-Rust constant-time RFC 7748 X25519 (TweetNaCl 16-limb Montgomery ladder over GF(2^255 - 19)).
pub(crate) mod x25519 {
    const BASEPOINT: [u8; 32] = {
        let mut b = [0u8; 32];
        b[0] = 9;
        b
    };

    pub fn clamp(z: &mut [u8; 32]) {
        z[0] &= 248;
        z[31] = (z[31] & 127) | 64;
    }

    pub fn public_from_private(priv_key: &[u8; 32]) -> [u8; 32] {
        scalar_mult(priv_key, &BASEPOINT)
    }

    pub fn is_all_zero(bytes: &[u8; 32]) -> bool {
        let mut acc = 0u8;
        for &b in bytes {
            acc |= b;
        }
        acc == 0
    }

    pub fn scalar_mult(scalar: &[u8; 32], point: &[u8; 32]) -> [u8; 32] {
        let mut z = *scalar;
        clamp(&mut z);
        let mut x = [0i64; 16];
        unpack(&mut x, point);

        let mut a = [0i64; 16];
        a[0] = 1;
        let mut b = x;
        let mut c = [0i64; 16];
        let mut d = [0i64; 16];
        d[0] = 1;
        let mut e = [0i64; 16];
        let mut f = [0i64; 16];
        let mut c121665 = [0i64; 16];
        c121665[0] = 0xdb41;
        c121665[1] = 1;

        let mut swap = 0i64;
        for i in (0..=254).rev() {
            let r = ((z[i >> 3] >> (i & 7)) & 1) as i64;
            swap ^= r;
            sel(&mut a, &mut b, swap);
            sel(&mut c, &mut d, swap);
            swap = r;

            add(&mut e, &a, &c);
            let a0 = a;
            sub(&mut a, &a0, &c);
            add(&mut c, &b, &d);
            let b0 = b;
            sub(&mut b, &b0, &d);
            sq(&mut d, &e);
            sq(&mut f, &a);
            let a_copy = a;
            mul(&mut a, &c, &a_copy);
            let c_copy = b;
            mul(&mut c, &c_copy, &e);
            add(&mut e, &a, &c);
            let a_copy2 = a;
            sub(&mut a, &a_copy2, &c);
            sq(&mut b, &a);
            sub(&mut c, &d, &f);
            mul(&mut a, &c, &c121665);
            let a_copy3 = a;
            add(&mut a, &a_copy3, &d);
            let c_copy2 = c;
            mul(&mut c, &c_copy2, &a);
            mul(&mut a, &d, &f);
            mul(&mut d, &b, &x);
            sq(&mut b, &e);
        }
        sel(&mut a, &mut b, swap);
        sel(&mut c, &mut d, swap);

        let c_inv = inv(&c);
        let a_final = a;
        mul(&mut a, &a_final, &c_inv);
        let mut out = [0u8; 32];
        pack(&mut out, &a);
        out
    }

    fn car(o: &mut [i64; 16]) {
        for i in 0..16 {
            o[i] += 1i64 << 16;
            let c = o[i] >> 16;
            let next = (i + 1) & 15;
            o[next] += (c - 1) * if i == 15 { 38 } else { 1 };
            o[i] -= c << 16;
        }
    }

    fn sel(p: &mut [i64; 16], q: &mut [i64; 16], b: i64) {
        let c = -(b & 1);
        for i in 0..16 {
            let t = c & (p[i] ^ q[i]);
            p[i] ^= t;
            q[i] ^= t;
        }
    }

    fn unpack(o: &mut [i64; 16], n: &[u8; 32]) {
        for i in 0..16 {
            o[i] = (n[2 * i] as i64) + ((n[2 * i + 1] as i64) << 8);
        }
        o[15] &= 0x7fff;
    }

    fn pack(o: &mut [u8; 32], n: &[i64; 16]) {
        let mut t = *n;
        let mut m = [0i64; 16];
        car(&mut t);
        car(&mut t);
        car(&mut t);
        for _ in 0..2 {
            m[0] = t[0] - 0xffed;
            for i in 1..15 {
                m[i] = t[i] - 0xffff - ((m[i - 1] >> 16) & 1);
                m[i - 1] &= 0xffff;
            }
            m[15] = t[15] - 0x7fff - ((m[14] >> 16) & 1);
            let b = (m[15] >> 16) & 1;
            m[14] &= 0xffff;
            sel(&mut t, &mut m, 1 - b);
        }
        for i in 0..16 {
            o[2 * i] = (t[i] & 0xff) as u8;
            o[2 * i + 1] = ((t[i] >> 8) & 0xff) as u8;
        }
    }

    fn add(o: &mut [i64; 16], a: &[i64; 16], b: &[i64; 16]) {
        for i in 0..16 {
            o[i] = a[i] + b[i];
        }
    }

    fn sub(o: &mut [i64; 16], a: &[i64; 16], b: &[i64; 16]) {
        for i in 0..16 {
            o[i] = a[i] - b[i];
        }
    }

    fn mul(o: &mut [i64; 16], a: &[i64; 16], b: &[i64; 16]) {
        let mut t = [0i64; 31];
        for i in 0..16 {
            for j in 0..16 {
                t[i + j] += a[i] * b[j];
            }
        }
        for i in 0..15 {
            t[i] += 38 * t[i + 16];
        }
        o.copy_from_slice(&t[..16]);
        car(o);
        car(o);
    }

    fn sq(o: &mut [i64; 16], a: &[i64; 16]) {
        mul(o, a, a);
    }

    fn inv(i: &[i64; 16]) -> [i64; 16] {
        let mut c = *i;
        for a in (0..=253).rev() {
            let tmp = c;
            sq(&mut c, &tmp);
            if a != 2 && a != 4 {
                let tmp2 = c;
                mul(&mut c, &tmp2, i);
            }
        }
        c
    }
}
