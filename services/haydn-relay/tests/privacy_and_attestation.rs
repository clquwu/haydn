use base64::Engine as _;
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Nonce};
use coppice_client::identity::{AccountIdentity, AccountStatement, DeviceIdentity};
use haydn_core::constants::{HAYDN_DEPLOYMENT_LOCAL_TEST_V1, HAYDN_IDENTITY_NAMESPACE};
use haydn_relay::{
    origin_scoped_target, serve, AttestationDocument, RelayConfig, RelayState,
};
use hmac::{Hmac, Mac};
use sha2::{Digest, Sha256};
use std::time::{SystemTime, UNIX_EPOCH};
use tokio::net::TcpListener;

type HmacSha256 = Hmac<Sha256>;

fn now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap()
        .as_secs()
}

fn sign_proof(
    dev: &DeviceIdentity,
    stmt: &AccountStatement,
    origin: &str,
    method: &str,
    route: &str,
    body: &[u8],
) -> String {
    let target = origin_scoped_target(origin, route);
    let proof = dev
        .request(stmt, method, &target, body, now_secs())
        .expect("sign proof");
    let json = serde_json::to_vec(&proof).unwrap();
    base64::engine::general_purpose::STANDARD.encode(json)
}

use rand_core::RngCore;

#[tokio::test]
async fn attestation_cap_mailboxes_sealed_handles_and_ohttp_two_hop() {
    // 1. Start Target Relay (Hop-2) with configured real-format TEE quote file
    let dir_target = tempfile::tempdir().unwrap();
    let quote_path = dir_target.path().join("nitro_quote.json");
    let pcr0 = "ab".repeat(48); // 96-hex SHA-384 PCR0
    std::fs::write(
        &quote_path,
        serde_json::json!({
            "mode": "aws_nitro_enclave",
            "pcr0_hex": pcr0,
            "quote_b64": "AQIDBAUGBwgJCgsMDQ4PEA=="
        })
        .to_string(),
    )
    .unwrap();

    let listener_target = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr_target = listener_target.local_addr().unwrap();
    let origin_target = format!("127.0.0.1:{}", addr_target.port());
    let base_target = format!("http://{origin_target}");
    let cfg_target = RelayConfig::local_test(dir_target.path().to_path_buf(), "op-target")
        .with_public_origin(&origin_target)
        .with_attestation_quote_path(Some(quote_path));
    let state_target = RelayState::open(cfg_target).unwrap();
    tokio::spawn(async move {
        let _ = serve(listener_target, state_target).await;
    });

    // 2. Start OHTTP Gateway Relay (Hop-1, unattested software mode) allowlisting ONLY Hop-2
    let dir_gw = tempfile::tempdir().unwrap();
    let listener_gw = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let addr_gw = listener_gw.local_addr().unwrap();
    let origin_gw = format!("127.0.0.1:{}", addr_gw.port());
    let base_gw = format!("http://{origin_gw}");
    let cfg_gw = RelayConfig::local_test(dir_gw.path().to_path_buf(), "op-gateway")
        .with_public_origin(&origin_gw)
        .with_ohttp_allowed_targets(vec![base_target.clone()]);
    let state_gw = RelayState::open(cfg_gw).unwrap();
    tokio::spawn(async move {
        let _ = serve(listener_gw, state_gw).await;
    });

    let client = reqwest::Client::new();

    // Verify attestation honesty: Hop-1 reports software_unattested, Hop-2 serves configured Nitro quote
    let att_gw: AttestationDocument = client
        .get(format!("{base_gw}/v1/attestation"))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(att_gw.mode, "software_unattested");
    assert!(att_gw.pcr0_hex.is_empty());
    assert_eq!(att_gw.binary_sha256.len(), 64);

    let att_target: AttestationDocument = client
        .get(format!("{base_target}/v1/attestation"))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(att_target.mode, "aws_nitro_enclave");
    assert_eq!(att_target.pcr0_hex, pcr0);
    assert!(!att_target.quote_b64.is_empty());

    // 3. Test unlinkable capability-token enrollment mailboxes (zero X-Haydn-Proof on POST/GET!)
    let mut seed = [0u8; 64];
    rand_core::OsRng.fill_bytes(&mut seed);
    let acct = AccountIdentity::from_seed(HAYDN_IDENTITY_NAMESPACE, &seed).unwrap();
    let dev = DeviceIdentity::generate().unwrap();
    let acct_id = acct.account_id();
    let acct_hex = hex::encode(acct_id);
    let stmt = acct
        .statement(HAYDN_DEPLOYMENT_LOCAL_TEST_V1, None, vec![dev.authorization()])
        .unwrap();
    let stmt_json = serde_json::to_vec(&stmt).unwrap();
    assert_eq!(
        client
            .post(format!("{base_target}/v1/accounts/{acct_hex}/statements"))
            .header("content-type", "application/json")
            .body(stmt_json)
            .send()
            .await
            .unwrap()
            .status(),
        reqwest::StatusCode::CREATED
    );

    let mut chan_rand = [0u8; 32];
    let mut post_cap = [0u8; 32];
    let mut get_cap = [0u8; 32];
    rand_core::OsRng.fill_bytes(&mut chan_rand);
    rand_core::OsRng.fill_bytes(&mut post_cap);
    rand_core::OsRng.fill_bytes(&mut get_cap);
    let chan_id = format!("cap-{}", hex::encode(chan_rand));
    let reg_body = serde_json::to_vec(&serde_json::json!({
        "channels": [{
            "channel_id": chan_id,
            "post_cap_sha256": hex::encode(Sha256::digest(post_cap)),
            "get_cap_sha256": hex::encode(Sha256::digest(get_cap)),
        }]
    }))
    .unwrap();
    let proof_caps = sign_proof(&dev, &stmt, &origin_target, "POST", "/v1/mailbox/caps", &reg_body);
    assert_eq!(
        client
            .post(format!("{base_target}/v1/mailbox/caps"))
            .header("content-type", "application/json")
            .header("x-haydn-proof", proof_caps)
            .body(reg_body)
            .send()
            .await
            .unwrap()
            .status(),
        reqwest::StatusCode::CREATED
    );

    // POST using ONLY X-Haydn-Mailbox-Cap (zero account proof header!)
    let post_body = serde_json::to_vec(&serde_json::json!({
        "payload_b64": base64::engine::general_purpose::STANDARD.encode(b"{\"step\":\"bootstrap_request\"}"),
        "replace_key": "bootstrap_request"
    }))
    .unwrap();
    // Using GET cap to POST MUST fail closed (403)
    assert_eq!(
        client
            .post(format!("{base_target}/v1/mailbox/{chan_id}"))
            .header("content-type", "application/json")
            .header("x-haydn-mailbox-cap", hex::encode(get_cap))
            .body(post_body.clone())
            .send()
            .await
            .unwrap()
            .status(),
        reqwest::StatusCode::FORBIDDEN
    );
    // Using POST cap succeeds with zero account ID on wire
    assert_eq!(
        client
            .post(format!("{base_target}/v1/mailbox/{chan_id}"))
            .header("content-type", "application/json")
            .header("x-haydn-mailbox-cap", hex::encode(post_cap))
            .body(post_body)
            .send()
            .await
            .unwrap()
            .status(),
        reqwest::StatusCode::OK
    );
    // GET using POST cap fails closed (403); GET using GET cap succeeds and returns message!
    assert_eq!(
        client
            .get(format!("{base_target}/v1/mailbox/{chan_id}?after=0"))
            .header("x-haydn-mailbox-cap", hex::encode(post_cap))
            .send()
            .await
            .unwrap()
            .status(),
        reqwest::StatusCode::FORBIDDEN
    );
    let polled: Vec<serde_json::Value> = client
        .get(format!("{base_target}/v1/mailbox/{chan_id}?after=0"))
        .header("x-haydn-mailbox-cap", hex::encode(get_cap))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(polled.len(), 1);

    // 4. Test 2-hop OHTTP forwarding (Gateway -> Target) AND SSRF rejection!
    let ohttp_key: serde_json::Value = client
        .get(format!("{base_gw}/v1/ohttp/key"))
        .send()
        .await
        .unwrap()
        .json()
        .await
        .unwrap();
    assert_eq!(ohttp_key["gateway_enabled"], true);
    let key_id = ohttp_key["key_id"].as_str().unwrap().to_string();
    let gw_pub: [u8; 32] = hex::decode(ohttp_key["public_key_hex"].as_str().unwrap())
        .unwrap()
        .try_into()
        .unwrap();

    // Helper: X25519 + HKDF-SHA256 + ChaCha20-Poly1305 OHTTP request
    let send_ohttp = |target_origin: String, path: String| {
        let client = client.clone();
        let base_gw = base_gw.clone();
        let key_id = key_id.clone();
        async move {
            let mut eph_priv = [0u8; 32];
            rand_core::OsRng.fill_bytes(&mut eph_priv);
            eph_priv[0] &= 248;
            eph_priv[31] = (eph_priv[31] & 127) | 64;
            // Use RFC 7748 Montgomery ladder via simple test scalar mult
            let eph_pub = x25519_mult(&eph_priv, &basepoint());
            let shared = x25519_mult(&eph_priv, &gw_pub);
            let mut salt = [0u8; 64];
            salt[..32].copy_from_slice(&eph_pub);
            salt[32..].copy_from_slice(&gw_pub);
            let req_key = hkdf32(&shared, &salt, b"haydn.ohttp.req.v1");
            let resp_key = hkdf32(&shared, &salt, b"haydn.ohttp.resp.v1");

            let inner = serde_json::to_vec(&serde_json::json!({
                "target_origin": target_origin,
                "method": "GET",
                "path": path,
                "headers": {},
                "body_b64": ""
            }))
            .unwrap();
            let mut nonce = [0u8; 12];
            rand_core::OsRng.fill_bytes(&mut nonce);
            let ct = ChaCha20Poly1305::new((&req_key).into())
                .encrypt(
                    Nonce::from_slice(&nonce),
                    Payload {
                        msg: &inner,
                        aad: key_id.as_bytes(),
                    },
                )
                .unwrap();
            let mut comb = Vec::new();
            comb.extend_from_slice(&nonce);
            comb.extend_from_slice(&ct);
            let resp = client
                .post(format!("{base_gw}/v1/ohttp"))
                .json(&serde_json::json!({
                    "v": 1,
                    "key_id": key_id,
                    "epk": hex::encode(eph_pub),
                    "ct": hex::encode(comb),
                }))
                .send()
                .await
                .unwrap();
            let status = resp.status();
            if status != reqwest::StatusCode::OK {
                return (status, None);
            }
            let env: serde_json::Value = resp.json().await.unwrap();
            let r_comb = hex::decode(env["ct"].as_str().unwrap()).unwrap();
            let plain = ChaCha20Poly1305::new((&resp_key).into())
                .decrypt(
                    Nonce::from_slice(&r_comb[..12]),
                    Payload {
                        msg: &r_comb[12..],
                        aad: key_id.as_bytes(),
                    },
                )
                .unwrap();
            let inner_resp: serde_json::Value = serde_json::from_slice(&plain).unwrap();
            (status, Some(inner_resp))
        }
    };

    // Allowed target succeeds!
    let (st_ok, inner_opt) = send_ohttp(base_target.clone(), "/v1/health".to_string()).await;
    assert_eq!(st_ok, reqwest::StatusCode::OK);
    let inner_val = inner_opt.unwrap();
    assert_eq!(inner_val["status"], 200);
    let health_bytes = base64::engine::general_purpose::STANDARD
        .decode(inner_val["body_b64"].as_str().unwrap())
        .unwrap();
    let health_json: serde_json::Value = serde_json::from_slice(&health_bytes).unwrap();
    assert_eq!(health_json["operator"], "op-target");

    // SSRF to unallowlisted host (e.g. cloud metadata IP) MUST be rejected with 403!
    let (st_ssrf, _) = send_ohttp("http://169.254.169.254".to_string(), "/v1/health".to_string()).await;
    assert_eq!(st_ssrf, reqwest::StatusCode::FORBIDDEN);

    // 5. Seed-free device pairing channel (/v1/pairing/{session_id}) roundtrip + single-use consumption!
    let sid = "aa".repeat(16);
    assert_eq!(
        client
            .post(format!("{base_target}/v1/pairing/{sid}"))
            .header("content-type", "application/octet-stream")
            .body(vec![1u8, 2, 3, 4, 5])
            .send()
            .await
            .unwrap()
            .status(),
        reqwest::StatusCode::CREATED
    );
    let fetched_req = client
        .get(format!("{base_target}/v1/pairing/{sid}"))
        .send()
        .await
        .unwrap()
        .bytes()
        .await
        .unwrap();
    assert_eq!(fetched_req.as_ref(), &[1u8, 2, 3, 4, 5]);
    assert_eq!(
        client
            .post(format!("{base_target}/v1/pairing/{sid}/reply"))
            .header("content-type", "application/octet-stream")
            .body(vec![9u8, 8, 7, 6])
            .send()
            .await
            .unwrap()
            .status(),
        reqwest::StatusCode::CREATED
    );
    // Request is scrubbed once replied
    assert_eq!(
        client
            .get(format!("{base_target}/v1/pairing/{sid}"))
            .send()
            .await
            .unwrap()
            .status(),
        reqwest::StatusCode::NOT_FOUND
    );
    // Reply is delivered once and then purged
    let fetched_reply = client
        .get(format!("{base_target}/v1/pairing/{sid}/reply"))
        .send()
        .await
        .unwrap()
        .bytes()
        .await
        .unwrap();
    assert_eq!(fetched_reply.as_ref(), &[9u8, 8, 7, 6]);
    assert_eq!(
        client
            .get(format!("{base_target}/v1/pairing/{sid}/reply"))
            .send()
            .await
            .unwrap()
            .status(),
        reqwest::StatusCode::NOT_FOUND
    );
}

fn basepoint() -> [u8; 32] {
    let mut b = [0u8; 32];
    b[0] = 9;
    b
}

fn hkdf32(ikm: &[u8], salt: &[u8], info: &[u8]) -> [u8; 32] {
    let mut mac = <HmacSha256 as Mac>::new_from_slice(salt).unwrap();
    mac.update(ikm);
    let prk = mac.finalize().into_bytes();
    let mut mac2 = <HmacSha256 as Mac>::new_from_slice(&prk).unwrap();
    mac2.update(info);
    mac2.update(&[1u8]);
    let okm = mac2.finalize().into_bytes();
    let mut out = [0u8; 32];
    out.copy_from_slice(&okm[..32]);
    out
}

fn x25519_mult(scalar: &[u8; 32], point: &[u8; 32]) -> [u8; 32] {
    let mut z = *scalar;
    z[0] &= 248;
    z[31] = (z[31] & 127) | 64;
    let mut x = [0i64; 16];
    for i in 0..16 {
        x[i] = (point[2 * i] as i64) + ((point[2 * i + 1] as i64) << 8);
    }
    x[15] &= 0x7fff;
    let mut a = [0i64; 16];
    a[0] = 1;
    let mut b = x;
    let mut c = [0i64; 16];
    let mut d = [0i64; 16];
    d[0] = 1;
    let mut e = [0i64; 16];
    let mut f: [i64; 16];
    let mut c121665 = [0i64; 16];
    c121665[0] = 0xdb41;
    c121665[1] = 1;
    let car = |o: &mut [i64; 16]| {
        for i in 0..16 {
            o[i] += 1i64 << 16;
            let cv = o[i] >> 16;
            let next = (i + 1) & 15;
            o[next] += (cv - 1) * if i == 15 { 38 } else { 1 };
            o[i] -= cv << 16;
        }
    };
    let sel = |p: &mut [i64; 16], q: &mut [i64; 16], bit: i64| {
        let mask = -(bit & 1);
        for i in 0..16 {
            let t = mask & (p[i] ^ q[i]);
            p[i] ^= t;
            q[i] ^= t;
        }
    };
    let mul = |a: &[i64; 16], b: &[i64; 16]| -> [i64; 16] {
        let mut t = [0i64; 31];
        for i in 0..16 {
            for j in 0..16 {
                t[i + j] += a[i] * b[j];
            }
        }
        for i in 0..15 {
            t[i] += 38 * t[i + 16];
        }
        let mut o = [0i64; 16];
        o.copy_from_slice(&t[..16]);
        car(&mut o);
        car(&mut o);
        o
    };
    let mut swap = 0i64;
    for i in (0..=254).rev() {
        let r = ((z[i >> 3] >> (i & 7)) & 1) as i64;
        swap ^= r;
        sel(&mut a, &mut b, swap);
        sel(&mut c, &mut d, swap);
        swap = r;
        for k in 0..16 {
            e[k] = a[k] + c[k];
            a[k] = a[k] - c[k];
            c[k] = b[k] + d[k];
            b[k] = b[k] - d[k];
        }
        d = mul(&e, &e);
        f = mul(&a, &a);
        a = mul(&c, &a);
        c = mul(&b, &e);
        for k in 0..16 {
            e[k] = a[k] + c[k];
            a[k] = a[k] - c[k];
        }
        b = mul(&a, &a);
        for k in 0..16 {
            c[k] = d[k] - f[k];
        }
        a = mul(&c, &c121665);
        for k in 0..16 {
            a[k] += d[k];
        }
        c = mul(&c, &a);
        a = mul(&d, &f);
        d = mul(&b, &x);
        b = mul(&e, &e);
    }
    sel(&mut a, &mut b, swap);
    sel(&mut c, &mut d, swap);
    let mut cinv = c;
    for idx in (0..=253).rev() {
        cinv = mul(&cinv, &cinv);
        if idx != 2 && idx != 4 {
            cinv = mul(&cinv, &c);
        }
    }
    a = mul(&a, &cinv);
    let mut t = a;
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
        let bit = (m[15] >> 16) & 1;
        m[14] &= 0xffff;
        sel(&mut t, &mut m, 1 - bit);
    }
    let mut out = [0u8; 32];
    for i in 0..16 {
        out[2 * i] = (t[i] & 0xff) as u8;
        out[2 * i + 1] = ((t[i] >> 8) & 0xff) as u8;
    }
    out
}
