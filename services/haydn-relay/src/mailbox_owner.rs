use crate::*;

#[derive(Deserialize)]
struct MailboxPost {
    payload_b64: String,
    /// Audit Codex R14-H03: optional validated stage-coalescing key (`[a-zA-Z0-9._-]{1,64}`).
    /// When set, any prior row posted by the SAME authenticated sender on the SAME channel with the
    /// same `replace_key` is atomically replaced inside the IMMEDIATE transaction before quota checks,
    /// while assigning a fresh strictly-increasing `seq` so existing poll cursors observe the renewal.
    #[serde(default)]
    replace_key: Option<String>,
}

fn validate_mailbox_replace_key(key: &str) -> bool {
    !key.is_empty()
        && key.len() <= 64
        && key
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'-' | b'.'))
}

#[derive(Serialize)]
struct MailboxItem {
    seq: u64,
    payload_b64: String,
    created_at_ms: u64,
}

#[derive(Deserialize)]
pub(crate) struct MailboxPollQuery {
    after: Option<u64>,
}

/// Directional enrollment mailbox ACL (Audit M-07):
/// - `enroll-{group}-to-owner`: ONLY `'joiner'` may POST, ONLY `'owner'` may GET.
/// - `enroll-{group}-to-joiner`: ONLY `'owner'` may POST, ONLY `'joiner'` may GET.
fn check_mailbox_acl(
    db: &Connection,
    channel_id: &str,
    authed_account: &str,
    is_post: bool,
) -> Result<(), StatusCode> {
    let Some(group_id) = extract_enroll_group_id(channel_id) else {
        return Err(StatusCode::FORBIDDEN);
    };
    let to_owner = channel_id.ends_with("-to-owner");
    let to_joiner = channel_id.ends_with("-to-joiner");
    if !to_owner && !to_joiner {
        return Err(StatusCode::FORBIDDEN);
    }
    let expected_role = match (to_owner, is_post) {
        (true, true) => "joiner",
        (true, false) => "owner",
        (false, true) => "owner",
        (false, false) => "joiner",
    };
    let role: Option<String> = db
        .query_row(
            "SELECT role FROM group_participants WHERE group_id = ?1 AND account_id = ?2",
            params![group_id, authed_account],
            |r| r.get(0),
        )
        .optional()
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    match role.as_deref() {
        Some(r) if r == expected_role => Ok(()),
        _ => Err(StatusCode::FORBIDDEN),
    }
}

#[derive(Deserialize)]
struct RegisterMailboxCapEntry {
    channel_id: String,
    post_cap_sha256: String,
    get_cap_sha256: String,
}

#[derive(Deserialize)]
struct RegisterMailboxCapsRequest {
    channels: Vec<RegisterMailboxCapEntry>,
}

const MAX_MAILBOX_CAPS: i64 = 4096;

/// Register 1..=2 unlinkable capability-token enrollment mailbox channels (`cap-<64hex>`).
/// Stores ONLY opaque channel IDs and SHA-256 hashes of the POST/GET capability tokens —
/// zero `group_id` or `peer_account` linkage on the relay!
pub(crate) async fn register_mailbox_caps(
    State(state): State<Arc<RelayState>>,
    headers: HeaderMap,
    body: Bytes,
) -> StatusCode {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE;
    }
    let caller = match verify_and_consume_proof_async(
        state.clone(),
        &headers,
        "POST",
        "/v1/mailbox/caps".into(),
        body.clone(),
    )
    .await
    {
        Ok(v) => v,
        Err(code) => return code,
    };
    let Ok(req) = serde_json::from_slice::<RegisterMailboxCapsRequest>(&body) else {
        return StatusCode::BAD_REQUEST;
    };
    if req.channels.is_empty() || req.channels.len() > 4 {
        return StatusCode::BAD_REQUEST;
    }
    for ch in &req.channels {
        if !is_cap_mailbox_channel(&ch.channel_id)
            || !is_valid_hex_id(&ch.post_cap_sha256, 64)
            || !is_valid_hex_id(&ch.get_cap_sha256, 64)
            || ch.post_cap_sha256 == ch.get_cap_sha256
        {
            return StatusCode::BAD_REQUEST;
        }
    }
    let res = tokio::task::spawn_blocking(move || {
        let now = now_ms();
        let mut db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let tx = db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&tx, &caller.account, caller.rev, &caller.digest)?;
        let _ = tx.execute(
            "DELETE FROM mailbox_caps WHERE created_at_ms < ?1",
            params![now.saturating_sub(DECISION_TTL_MS) as i64],
        );
        let count: i64 = tx
            .query_row("SELECT COUNT(*) FROM mailbox_caps", [], |r| r.get(0))
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if count.saturating_add(req.channels.len() as i64) > MAX_MAILBOX_CAPS {
            return Err(StatusCode::INSUFFICIENT_STORAGE);
        }
        for ch in req.channels {
            let inserted = tx.execute(
                "INSERT INTO mailbox_caps(channel_id, post_cap_sha256, get_cap_sha256, created_at_ms) VALUES(?1, ?2, ?3, ?4)",
                params![ch.channel_id, ch.post_cap_sha256, ch.get_cap_sha256, now as i64],
            );
            if inserted.is_err() {
                return Err(StatusCode::CONFLICT);
            }
        }
        tx.commit().map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        Ok(StatusCode::CREATED)
    })
    .await;
    match res {
        Ok(Ok(code)) | Ok(Err(code)) => code,
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

fn check_mailbox_cap(
    db: &Connection,
    channel_id: &str,
    cap_token_hex: &str,
    is_post: bool,
) -> Result<(), StatusCode> {
    if !is_valid_hex_id(cap_token_hex, 64) {
        return Err(StatusCode::UNAUTHORIZED);
    }
    let Ok(token_bytes) = hex::decode(cap_token_hex) else {
        return Err(StatusCode::UNAUTHORIZED);
    };
    let digest_hex = hex::encode(Sha256::digest(&token_bytes));
    let row: Option<(String, String)> = db
        .query_row(
            "SELECT post_cap_sha256, get_cap_sha256 FROM mailbox_caps WHERE channel_id = ?1",
            params![channel_id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .optional()
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    let Some((post_hash, get_hash)) = row else {
        return Err(StatusCode::FORBIDDEN);
    };
    let expected = if is_post { post_hash } else { get_hash };
    if constant_time_eq_bytes(digest_hex.as_bytes(), expected.as_bytes()) {
        Ok(())
    } else {
        Err(StatusCode::FORBIDDEN)
    }
}

pub(crate) async fn post_mailbox(
    State(state): State<Arc<RelayState>>,
    Path(channel_id): Path<String>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    let is_cap_chan = is_cap_mailbox_channel(&channel_id);
    if channel_id.is_empty()
        || channel_id.len() > 128
        || (!is_cap_chan && extract_enroll_group_id(&channel_id).is_none())
    {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let (cap_token_opt, caller_opt) = if is_cap_chan {
        let Some(tok) = headers
            .get("x-haydn-mailbox-cap")
            .and_then(|v| v.to_str().ok())
            .map(|s| s.trim().to_ascii_lowercase())
        else {
            return StatusCode::UNAUTHORIZED.into_response();
        };
        if !is_valid_hex_id(&tok, 64) {
            return StatusCode::UNAUTHORIZED.into_response();
        }
        (Some(tok), None)
    } else {
        let target = format!("/v1/mailbox/{channel_id}");
        let caller =
            match verify_and_consume_proof_async(state.clone(), &headers, "POST", target, body.clone())
                .await
            {
                Ok(v) => v,
                Err(code) => return code.into_response(),
            };
        (None, Some(caller))
    };
    let Ok(req) = serde_json::from_slice::<MailboxPost>(&body) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    if req.payload_b64.is_empty() || req.payload_b64.len() > 512 * 1024 {
        return StatusCode::BAD_REQUEST.into_response();
    }
    if let Some(ref rk) = req.replace_key {
        if !validate_mailbox_replace_key(rk) {
            return StatusCode::BAD_REQUEST.into_response();
        }
    }
    // Audit R4-M10: strictly validate standard Base64 encoding and decoded byte ceiling!
    {
        use base64::Engine as _;
        match base64::engine::general_purpose::STANDARD.decode(&req.payload_b64) {
            Ok(decoded) if !decoded.is_empty() && decoded.len() <= MAX_MAILBOX_DECODED_BYTES => {}
            _ => return StatusCode::BAD_REQUEST.into_response(),
        }
    }

    let res = tokio::task::spawn_blocking(move || {
        let now = now_ms();
        let mut db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let tx = db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let sender_tag: String = if let Some(ref cap_tok) = cap_token_opt {
            check_mailbox_cap(&tx, &channel_id, cap_tok, true)?;
            "cap".to_string()
        } else {
            let caller = caller_opt.as_ref().ok_or(StatusCode::UNAUTHORIZED)?;
            ensure_account_head_current(&tx, &caller.account, caller.rev, &caller.digest)?;
            check_mailbox_acl(&tx, &channel_id, &caller.account, true)?;
            caller.account.clone()
        };
        let cutoff = now.saturating_sub(MAILBOX_TTL_MS) as i64;
        let _ = tx.execute("DELETE FROM mailboxes WHERE created_at_ms < ?1", params![cutoff]);

        // Audit Codex R14-H03: coalesce superseded stage renewals for the SAME (channel, sender, replace_key)
        // BEFORE checking channel/global capacity so multi-day hourly renewals never exhaust the 64-row cap!
        if let Some(ref rk) = req.replace_key {
            tx.execute(
                "DELETE FROM mailboxes WHERE channel_id = ?1 AND sender_account = ?2 AND replace_key = ?3",
                params![channel_id, sender_tag, rk],
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        }

        let row_count: i64 = tx
            .query_row("SELECT COUNT(*) FROM mailboxes", [], |r| r.get(0))
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let chan_count: i64 = tx
            .query_row(
                "SELECT COUNT(*) FROM mailboxes WHERE channel_id = ?1",
                params![channel_id],
                |r| r.get(0),
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let total_bytes: i64 = tx
            .query_row(
                "SELECT COALESCE(SUM(LENGTH(CAST(payload_b64 AS BLOB))), 0) FROM mailboxes",
                [],
                |r| r.get(0),
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;

        if row_count >= MAX_MAILBOX_ROWS
            || chan_count >= MAX_MAILBOX_ROWS_PER_CHANNEL
            || total_bytes.saturating_add(req.payload_b64.len() as i64) > MAX_MAILBOX_TOTAL_BYTES
        {
            return Err(StatusCode::INSUFFICIENT_STORAGE);
        }
        tx.execute(
            "INSERT INTO mailboxes(channel_id, payload_b64, created_at_ms, sender_account, replace_key) VALUES(?1, ?2, ?3, ?4, ?5)",
            params![
                channel_id,
                req.payload_b64,
                now as i64,
                sender_tag,
                req.replace_key.as_deref()
            ],
        )
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let seq = tx.last_insert_rowid() as u64;
        tx.commit().map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        Ok::<u64, StatusCode>(seq)
    })
    .await;

    match res {
        Ok(Ok(seq)) => Json(serde_json::json!({ "seq": seq })).into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

pub(crate) async fn poll_mailbox(
    State(state): State<Arc<RelayState>>,
    Path(channel_id): Path<String>,
    Query(q): Query<MailboxPollQuery>,
    headers: HeaderMap,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    let is_cap_chan = is_cap_mailbox_channel(&channel_id);
    if channel_id.is_empty()
        || channel_id.len() > 128
        || (!is_cap_chan && extract_enroll_group_id(&channel_id).is_none())
    {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let after_u64 = q.after.unwrap_or(0);
    let Ok(after) = i64::try_from(after_u64) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let (cap_token_opt, caller_opt) = if is_cap_chan {
        let Some(tok) = headers
            .get("x-haydn-mailbox-cap")
            .and_then(|v| v.to_str().ok())
            .map(|s| s.trim().to_ascii_lowercase())
        else {
            return StatusCode::UNAUTHORIZED.into_response();
        };
        if !is_valid_hex_id(&tok, 64) {
            return StatusCode::UNAUTHORIZED.into_response();
        }
        (Some(tok), None)
    } else {
        let target = format!("/v1/mailbox/{channel_id}?after={after_u64}");
        let caller =
            match verify_and_consume_proof_async(state.clone(), &headers, "GET", target, Bytes::new())
                .await
            {
                Ok(v) => v,
                Err(code) => return code.into_response(),
            };
        (None, Some(caller))
    };

    let res = tokio::task::spawn_blocking(move || {
        let now = now_ms();
        let cutoff = now.saturating_sub(MAILBOX_TTL_MS) as i64;
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if let Some(ref cap_tok) = cap_token_opt {
            check_mailbox_cap(&db, &channel_id, cap_tok, false)?;
        } else {
            let caller = caller_opt.as_ref().ok_or(StatusCode::UNAUTHORIZED)?;
            ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
            check_mailbox_acl(&db, &channel_id, &caller.account, false)?;
        }
        // Audit R4-M09: enforce MAILBOX_TTL_MS on reads as well as writes!
        let mut stmt = db
            .prepare(
                "SELECT seq, payload_b64, created_at_ms FROM mailboxes WHERE channel_id = ?1 AND seq > ?2 AND created_at_ms >= ?3 ORDER BY seq ASC LIMIT 64",
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let rows = stmt
            .query_map(params![channel_id, after, cutoff], |r| {
                Ok(MailboxItem {
                    seq: r.get::<_, i64>(0)? as u64,
                    payload_b64: r.get(1)?,
                    created_at_ms: r.get::<_, i64>(2)? as u64,
                })
            })
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let mut items = Vec::new();
        let mut total_bytes = 2usize;
        for row in rows {
            let item = row.map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            // Audit M-13 / R4-M10: measure actual serialized JSON bytes!
            let item_bytes = serde_json::to_vec(&item)
                .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
                .len()
                .saturating_add(1);
            if !items.is_empty()
                && total_bytes.saturating_add(item_bytes) > MAX_MAILBOX_PAGE_BYTES
            {
                break;
            }
            total_bytes = total_bytes.saturating_add(item_bytes);
            items.push(item);
        }
        Ok::<Vec<MailboxItem>, StatusCode>(items)
    })
    .await;

    match res {
        Ok(Ok(items)) => Json(items).into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

/// Issue a short-lived (90s), group-scoped, participant-bound Owner RPC session token (Audit M-05).
/// Called BEFORE opening `CoppiceEndpoint` so synchronous native transport callbacks never reenter `CoppiceAccount`!
pub(crate) async fn create_owner_rpc_session(
    State(state): State<Arc<RelayState>>,
    Path(group_id): Path<String>,
    headers: HeaderMap,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&group_id, 64) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let target = format!("/v1/owner/{group_id}/session");
    let caller =
        match verify_and_consume_proof_async(state.clone(), &headers, "POST", target, Bytes::new())
            .await
        {
            Ok(v) => v,
            Err(code) => return code.into_response(),
        };

    // Audit Neon M-01 / Codex M-07: synchronized db -> owner_bridge handoff + per-(account,group) & per-account caps!
    let grp_chk = group_id.clone();
    let acct_chk = caller.account.clone();
    let rev_chk = caller.rev;
    let dig_chk = caller.digest.clone();
    let state_chk = state.clone();
    let issued = tokio::task::spawn_blocking(move || {
        let db = state_chk
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &acct_chk, rev_chk, &dig_chk)?;
        let exists: i64 = db
            .query_row(
                "SELECT COUNT(*) FROM group_owners WHERE group_id = ?1",
                params![grp_chk],
                |r| r.get(0),
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if exists == 0 {
            return Err(StatusCode::NOT_FOUND);
        }
        let participant: i64 = db
            .query_row(
                "SELECT COUNT(*) FROM group_participants WHERE group_id = ?1 AND account_id = ?2",
                params![grp_chk, acct_chk],
                |r| r.get(0),
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if participant == 0 {
            return Err(StatusCode::FORBIDDEN);
        }

        let mut tok_bytes = [0u8; 32];
        OsRng.fill_bytes(&mut tok_bytes);
        let token_hex = hex::encode(tok_bytes);
        let now = now_ms();
        let expires_at_ms = now + OWNER_SESSION_TTL_MS;

        let mut bridge = state_chk
            .owner_bridge
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        bridge.prune_sessions(now);

        // Enforce <= 2 sessions per (account, group), evicting the oldest for this pair on renewal
        let mut pair_tokens: Vec<(u64, String)> = bridge
            .sessions
            .iter()
            .filter(|(_, s)| s.account_id == acct_chk && s.group_id == grp_chk)
            .map(|(k, s)| (s.created_at_ms, k.clone()))
            .collect();
        pair_tokens.sort_by_key(|(ts, _)| *ts);
        while pair_tokens.len() >= MAX_OWNER_SESSIONS_PER_GROUP_ACCOUNT {
            if let Some((_, old_tok)) = pair_tokens.first().cloned() {
                bridge.sessions.remove(&old_tok);
                pair_tokens.remove(0);
            } else {
                break;
            }
        }
        // Enforce <= 8 sessions per account and <= 512 globally
        let acct_sessions = bridge
            .sessions
            .values()
            .filter(|s| s.account_id == acct_chk)
            .count();
        if acct_sessions >= MAX_OWNER_SESSIONS_PER_ACCOUNT
            || bridge.sessions.len() >= MAX_OWNER_BRIDGE_SESSIONS
        {
            return Err(StatusCode::TOO_MANY_REQUESTS);
        }
        bridge.sessions.insert(
            token_hex.clone(),
            OwnerBridgeSession {
                group_id: grp_chk,
                account_id: acct_chk,
                stmt_rev: rev_chk,
                stmt_digest: dig_chk,
                created_at_ms: now,
                expires_at_ms,
            },
        );
        Ok::<(String, u64), StatusCode>((token_hex, expires_at_ms))
    })
    .await;

    match issued {
        Ok(Ok((token_hex, expires_at_ms))) => Json(serde_json::json!({
            "session_token": token_hex,
            "expires_at_ms": expires_at_ms,
        }))
        .into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

/// Authenticated, byte-budgeted, cancellation-safe owner RPC forwarder (Audit Neon H-02 / Codex R2-H08 / M-05 / R4-M07).
/// Accepts either `X-Haydn-Owner-Session` (zero FFI reentry on mobile!) or `X-Haydn-Proof`, and re-checks
/// `ensure_account_head_current` synchronized with bridge enqueue so revoked devices are rejected immediately.
pub(crate) async fn owner_rpc_forward(
    State(state): State<Arc<RelayState>>,
    Path(group_id): Path<String>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&group_id, 64) || body.is_empty() || body.len() > MAX_OWNER_RPC_BYTES {
        return StatusCode::BAD_REQUEST.into_response();
    }

    let (authed_account, expected_rev, expected_digest) = if let Some(sess_hdr) = headers
        .get("x-haydn-owner-session")
        .and_then(|v| v.to_str().ok())
        .map(|s| s.trim().to_string())
        .filter(|s| is_valid_hex_id(s, 64))
    {
        let now = now_ms();
        let Ok(mut bridge) = state.owner_bridge.lock() else {
            return StatusCode::SERVICE_UNAVAILABLE.into_response();
        };
        bridge.prune_sessions(now);
        let Some(sess) = bridge.sessions.get(&sess_hdr) else {
            return StatusCode::UNAUTHORIZED.into_response();
        };
        if sess.group_id != group_id || sess.expires_at_ms <= now {
            return StatusCode::UNAUTHORIZED.into_response();
        }
        (
            sess.account_id.clone(),
            sess.stmt_rev,
            sess.stmt_digest.clone(),
        )
    } else {
        let target = format!("/v1/owner/{group_id}/rpc");
        let caller =
            match verify_and_consume_proof_async(state.clone(), &headers, "POST", target, body.clone())
                .await
            {
                Ok(v) => v,
                Err(code) => return code.into_response(),
            };
        (caller.account, caller.rev, caller.digest)
    };

    // Synchronized db -> owner_bridge handoff + atomic PendingOwnerGuard construction (Audit R5-M05)!
    let (tx, rx) = oneshot::channel();
    let grp_check = group_id.clone();
    let state_chk = state.clone();
    let enqueue_res = tokio::task::spawn_blocking(move || {
        let db = state_chk
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &authed_account, expected_rev, &expected_digest)?;
        let exists: i64 = db
            .query_row(
                "SELECT COUNT(*) FROM group_owners WHERE group_id = ?1",
                params![grp_check],
                |r| r.get(0),
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if exists == 0 {
            return Err(StatusCode::NOT_FOUND);
        }
        let participant: i64 = db
            .query_row(
                "SELECT COUNT(*) FROM group_participants WHERE group_id = ?1 AND account_id = ?2",
                params![grp_check, authed_account],
                |r| r.get(0),
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if participant == 0 {
            return Err(StatusCode::FORBIDDEN);
        }
        let est_b64_len = (body.len() + 2) / 3 * 4;
        // Audit R5-M06: enforce hard single serialized item ceiling <= MAX_JSON_RESPONSE_PAGE_BYTES!
        if est_b64_len.saturating_add(128) > MAX_JSON_RESPONSE_PAGE_BYTES {
            return Err(StatusCode::PAYLOAD_TOO_LARGE);
        }
        let mut bridge = state_chk
            .owner_bridge
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        bridge.prune_sessions(now_ms());
        if !bridge.can_enqueue(&grp_check, &authed_account, est_b64_len) {
            return Err(StatusCode::TOO_MANY_REQUESTS);
        }
        use base64::Engine as _;
        let req_b64 = base64::engine::general_purpose::STANDARD.encode(&body);
        let weight = req_b64.len();
        bridge.next_id += 1;
        let id = bridge.next_id;
        bridge.total_bytes = bridge.total_bytes.saturating_add(weight);
        bridge
            .pending
            .entry(grp_check.clone())
            .or_default()
            .push(PendingOwnerRpc {
                id,
                account_id: authed_account,
                request_b64: req_b64,
                byte_weight: weight,
                responder: Some(tx),
            });
        // Construct RAII guard INSIDE the blocking closure so cancellation during await NEVER leaks an entry!
        Ok::<PendingOwnerGuard, StatusCode>(PendingOwnerGuard {
            state: state_chk.clone(),
            group_id: grp_check,
            req_id: id,
            active: true,
        })
    })
    .await;
    let mut guard = match enqueue_res {
        Ok(Ok(g)) => g,
        Ok(Err(code)) => return code.into_response(),
        Err(_) => return StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    };

    match tokio::time::timeout(OWNER_RPC_TIMEOUT, rx).await {
        Ok(Ok(reply)) => {
            guard.active = false;
            (
                StatusCode::OK,
                [(header::CONTENT_TYPE, "application/octet-stream")],
                reply,
            )
                .into_response()
        }
        _ => StatusCode::GATEWAY_TIMEOUT.into_response(),
    }
}

#[derive(Serialize)]
struct PendingOwnerItem {
    id: u64,
    request_b64: String,
}

pub(crate) async fn owner_rpc_pending(
    State(state): State<Arc<RelayState>>,
    Path(group_id): Path<String>,
    headers: HeaderMap,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&group_id, 64) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let target = format!("/v1/owner/{group_id}/pending");
    let caller =
        match verify_and_consume_proof_async(state.clone(), &headers, "GET", target, Bytes::new())
            .await
        {
            Ok(v) => v,
            Err(code) => return code.into_response(),
        };
    let grp_chk = group_id.clone();
    let state_chk = state.clone();
    let res = tokio::task::spawn_blocking(move || {
        let db = state_chk
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
        let owner: Option<String> = db
            .query_row(
                "SELECT owner_account FROM group_owners WHERE group_id = ?1",
                params![grp_chk],
                |r| r.get(0),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        match owner {
            Some(ref o) if o == &caller.account => {}
            _ => return Err(StatusCode::FORBIDDEN),
        }
        let bridge = state_chk
            .owner_bridge
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let mut items = Vec::new();
        let mut page_bytes = 2usize;
        if let Some(list) = bridge.pending.get(&grp_chk) {
            for item in list {
                let candidate = PendingOwnerItem {
                    id: item.id,
                    request_b64: item.request_b64.clone(),
                };
                // Audit R4-M10 / R5-M06: hard serialized JSON page ceiling <= 768 KiB (even on first item!)
                let ser_len = serde_json::to_vec(&candidate)
                    .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
                    .len()
                    .saturating_add(1);
                if page_bytes.saturating_add(ser_len)
                    > MAX_JSON_RESPONSE_PAGE_BYTES.min(MAX_OWNER_PENDING_PAGE_BYTES)
                {
                    break;
                }
                page_bytes = page_bytes.saturating_add(ser_len);
                items.push(candidate);
            }
        }
        Ok::<Vec<PendingOwnerItem>, StatusCode>(items)
    })
    .await;
    match res {
        Ok(Ok(items)) => Json(items).into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

pub(crate) async fn owner_rpc_reply(
    State(state): State<Arc<RelayState>>,
    Path((group_id, req_id)): Path<(String, u64)>,
    headers: HeaderMap,
    body: Bytes,
) -> StatusCode {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE;
    }
    if !is_valid_hex_id(&group_id, 64) || body.is_empty() || body.len() > MAX_OWNER_RPC_BYTES {
        return StatusCode::BAD_REQUEST;
    }
    let target = format!("/v1/owner/{group_id}/reply/{req_id}");
    let caller =
        match verify_and_consume_proof_async(state.clone(), &headers, "POST", target, body.clone())
            .await
        {
            Ok(v) => v,
            Err(code) => return code,
        };
    let grp_chk = group_id.clone();
    let state_chk = state.clone();
    let res = tokio::task::spawn_blocking(move || {
        let db = state_chk
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
        let owner: Option<String> = db
            .query_row(
                "SELECT owner_account FROM group_owners WHERE group_id = ?1",
                params![grp_chk],
                |r| r.get(0),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        match owner {
            Some(ref o) if o == &caller.account => {}
            _ => return Err(StatusCode::FORBIDDEN),
        }
        let mut bridge = state_chk
            .owner_bridge
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if let Some(mut item) = bridge.remove_entry(&grp_chk, req_id) {
            if let Some(tx) = item.responder.take() {
                let _ = tx.send(body.to_vec());
            }
            Ok(StatusCode::NO_CONTENT)
        } else {
            Ok(StatusCode::NOT_FOUND)
        }
    })
    .await;
    match res {
        Ok(Ok(code)) | Ok(Err(code)) => code,
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

// --- 5. Content-Free 7-Day Encrypted Media Blobs (Sia Renter subsystem) ---

