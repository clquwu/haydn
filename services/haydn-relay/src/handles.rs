use crate::*;
use haydn_core::constants::MAX_INTRO_TEXT_BYTES;

pub fn normalize_exact_handle(raw: &str) -> Option<String> {
    let trimmed = raw.trim().trim_start_matches('@').to_ascii_lowercase();
    if trimmed.len() < 3 || trimmed.len() > 32 {
        return None;
    }
    if trimmed.starts_with('.') || trimmed.ends_with('.') || trimmed.contains("..") {
        return None;
    }
    if !trimmed
        .bytes()
        .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || b == b'.' || b == b'_')
    {
        return None;
    }
    Some(trimmed)
}

#[derive(Deserialize)]
struct RegisterHandleBody {
    #[serde(default)]
    display_name: String,
    #[serde(default)]
    sealed_intro_pubkey_hex: String,
    #[serde(default)]
    sealed_intro_proof_json: String,
}

pub(crate) async fn register_handle(
    State(state): State<Arc<RelayState>>,
    Path(raw_handle): Path<String>,
    headers: HeaderMap,
    body: Bytes,
) -> StatusCode {
    if !state.subsystem_health().quil_anchor {
        return StatusCode::SERVICE_UNAVAILABLE;
    }
    let Some(handle) = normalize_exact_handle(&raw_handle) else {
        return StatusCode::BAD_REQUEST;
    };
    let target = format!("/v1/handles/{handle}");
    let caller =
        match verify_and_consume_proof_async(state.clone(), &headers, "PUT", target, body.clone())
            .await
        {
            Ok(v) => v,
            Err(code) => return code,
        };
    let Ok(parsed) = serde_json::from_slice::<RegisterHandleBody>(&body) else {
        return StatusCode::BAD_REQUEST;
    };
    let display_name = parsed.display_name.trim().to_string();
    let sealed_pk = parsed.sealed_intro_pubkey_hex.trim().to_ascii_lowercase();
    let sealed_proof = parsed.sealed_intro_proof_json.trim().to_string();
    if display_name.len() > 64
        || (!sealed_pk.is_empty() && !is_valid_hex_id(&sealed_pk, 64))
        || sealed_proof.len() > MAX_PROOF_HEADER_BYTES
    {
        return StatusCode::BAD_REQUEST;
    }

    let res = tokio::task::spawn_blocking(move || {
        let mut db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let tx = db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&tx, &caller.account, caller.rev, &caller.digest)?;
        let existing_owner: Option<String> = tx
            .query_row(
                "SELECT account_id FROM handles WHERE handle = ?1",
                params![handle],
                |r| r.get(0),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;

        if let Some(owner) = existing_owner {
            if owner != caller.account {
                return Err(StatusCode::CONFLICT);
            }
        } else {
            let total: i64 = tx
                .query_row("SELECT COUNT(*) FROM handles", [], |r| r.get(0))
                .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            if total >= MAX_TOTAL_HANDLES {
                return Err(StatusCode::INSUFFICIENT_STORAGE);
            }
        }

        tx.execute(
            "DELETE FROM handles WHERE account_id = ?1 AND handle != ?2",
            params![caller.account, handle],
        )
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        tx.execute(
            "INSERT OR REPLACE INTO handles(handle, account_id, display_name, sealed_intro_pubkey_hex, sealed_intro_proof_json, updated_at_ms) VALUES(?1, ?2, ?3, ?4, ?5, ?6)",
            params![handle, caller.account, display_name, sealed_pk, sealed_proof, now_ms() as i64],
        )
        .map_err(|_| StatusCode::CONFLICT)?;
        tx.commit().map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        Ok(StatusCode::OK)
    })
    .await;

    match res {
        Ok(Ok(code)) | Ok(Err(code)) => code,
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

#[derive(Serialize)]
struct ExactHandleLookupResponse {
    handle: String,
    account_id: String,
    display_name: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    sealed_intro_pubkey_hex: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    sealed_intro_proof_json: String,
}

pub(crate) async fn lookup_handle_exact(
    State(state): State<Arc<RelayState>>,
    Path(raw_handle): Path<String>,
) -> Response {
    if !state.subsystem_health().quil_anchor {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    let Some(handle) = normalize_exact_handle(&raw_handle) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let h_clone = handle.clone();
    let res = tokio::task::spawn_blocking(move || {
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        db.query_row(
            "SELECT account_id, display_name, sealed_intro_pubkey_hex, sealed_intro_proof_json FROM handles WHERE handle = ?1",
            params![h_clone],
            |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, Option<String>>(2)?.unwrap_or_default(),
                    r.get::<_, Option<String>>(3)?.unwrap_or_default(),
                ))
            },
        )
        .optional()
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)
    })
    .await;

    match res {
        Ok(Ok(Some((account_id, display_name, sealed_intro_pubkey_hex, sealed_intro_proof_json)))) => {
            Json(ExactHandleLookupResponse {
                handle,
                account_id,
                display_name,
                sealed_intro_pubkey_hex,
                sealed_intro_proof_json,
            })
            .into_response()
        }
        Ok(Ok(None)) => StatusCode::NOT_FOUND.into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

/// Authenticated self-discovery of an account's currently published public handle (`GET /v1/handles/account/{account_id}`,
/// Audit Neon R13-H02 / Codex R13-H04): requires `X-Haydn-Proof` with `caller.account == account_id` (zero unauthenticated
/// enumeration or oracle surface!), allowing restored devices to accurately discover ANY custom published handle!
pub(crate) async fn get_own_handle(
    State(state): State<Arc<RelayState>>,
    Path(account_id): Path<String>,
    headers: HeaderMap,
) -> Response {
    if !state.subsystem_health().quil_anchor {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&account_id, 64) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let target = format!("/v1/handles/account/{account_id}");
    let caller =
        match verify_and_consume_proof_async(state.clone(), &headers, "GET", target, Bytes::new())
            .await
        {
            Ok(v) => v,
            Err(code) => return code.into_response(),
        };
    if caller.account != account_id {
        return StatusCode::FORBIDDEN.into_response();
    }
    let acct_resp = caller.account.clone();
    let res = tokio::task::spawn_blocking(move || {
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
        db.query_row(
            "SELECT handle, display_name, sealed_intro_pubkey_hex, sealed_intro_proof_json FROM handles WHERE account_id = ?1",
            params![account_id],
            |r| {
                Ok((
                    r.get::<_, String>(0)?,
                    r.get::<_, String>(1)?,
                    r.get::<_, Option<String>>(2)?.unwrap_or_default(),
                    r.get::<_, Option<String>>(3)?.unwrap_or_default(),
                ))
            },
        )
        .optional()
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)
    })
    .await;

    match res {
        Ok(Ok(Some((handle, display_name, sealed_intro_pubkey_hex, sealed_intro_proof_json)))) => {
            Json(ExactHandleLookupResponse {
                handle,
                account_id: acct_resp,
                display_name,
                sealed_intro_pubkey_hex,
                sealed_intro_proof_json,
            })
            .into_response()
        }
        Ok(Ok(None)) => StatusCode::NOT_FOUND.into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

pub(crate) async fn delete_handle(
    State(state): State<Arc<RelayState>>,
    Path(raw_handle): Path<String>,
    headers: HeaderMap,
) -> StatusCode {
    if !state.subsystem_health().quil_anchor {
        return StatusCode::SERVICE_UNAVAILABLE;
    }
    let Some(handle) = normalize_exact_handle(&raw_handle) else {
        return StatusCode::BAD_REQUEST;
    };
    let target = format!("/v1/handles/{handle}");
    let caller =
        match verify_and_consume_proof_async(state.clone(), &headers, "DELETE", target, Bytes::new())
            .await
        {
            Ok(v) => v,
            Err(code) => return code,
        };
    let res = tokio::task::spawn_blocking(move || {
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
        db.execute(
            "DELETE FROM handles WHERE handle = ?1 AND account_id = ?2",
            params![handle, caller.account],
        )
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)
    })
    .await;

    match res {
        Ok(Ok(1)) => StatusCode::NO_CONTENT,
        Ok(Ok(_)) => StatusCode::NOT_FOUND,
        Ok(Err(code)) => code,
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

#[derive(Deserialize)]
struct SubmitHandleRequestBody {
    #[serde(default)]
    sender_display_name: String,
    #[serde(default)]
    intro_text: String,
    /// End-to-end encrypted `{display_name, intro_text}` sealed to recipient's handle pubkey.
    #[serde(default)]
    sealed_request_json: String,
    /// Recipient-verifiable async DeviceDocument proof JSON (Audit H-06 / Neon H-01 / R5-M08).
    #[serde(default)]
    intro_proof_json: String,
    /// Opaque per-request 64-hex identifier binding request, decision, and outgoing poll (Audit R5-M08).
    #[serde(default)]
    request_id: String,
}

/// Gated contact request via exact handle (Audit Neon M-02, H-06, M-11):
/// - Checks inbox cap BEFORE block check (eliminates 17-request block oracle!).
/// - Enforces at most 1 pending request per `(target_account, sender_account)` (idempotent 202).
/// - Carries recipient-verifiable `intro_proof_json` so relay cannot forge intro attribution!
/// - Prunes stale requests > 30d and enforces global cap.
pub(crate) async fn submit_handle_request(
    State(state): State<Arc<RelayState>>,
    Path(raw_handle): Path<String>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    if !state.subsystem_health().quil_anchor {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    let Some(handle) = normalize_exact_handle(&raw_handle) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let target = format!("/v1/handles/{handle}/request");
    let caller =
        match verify_and_consume_proof_async(state.clone(), &headers, "POST", target, body.clone())
            .await
        {
            Ok(v) => v,
            Err(code) => return code.into_response(),
        };
    let Ok(req) = serde_json::from_slice::<SubmitHandleRequestBody>(&body) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let clean_req_id = req.request_id.trim().to_ascii_lowercase();
    let has_sealed = !req.sealed_request_json.trim().is_empty();
    let plaintext_invalid = if has_sealed {
        req.sender_display_name.len() > 64 || req.intro_text.len() > MAX_INTRO_TEXT_BYTES
    } else {
        req.sender_display_name.trim().is_empty()
            || req.sender_display_name.len() > 64
            || req.intro_text.trim().is_empty()
            || req.intro_text.len() > MAX_INTRO_TEXT_BYTES
    };
    if plaintext_invalid
        || req.sealed_request_json.len() > 8192
        || req.intro_proof_json.len() > MAX_PROOF_HEADER_BYTES
        || (!clean_req_id.is_empty() && !is_valid_hex_id(&clean_req_id, 64))
    {
        return StatusCode::BAD_REQUEST.into_response();
    }

    let res = tokio::task::spawn_blocking(move || {
        let now = now_ms();
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
        // Audit R5-M07: use shared status-aware cleanup so accepted decisions survive until decision_expires_at_ms!
        let _ = prune_expired_handle_requests(&db, now);

        let target_account: Option<String> = db
            .query_row(
                "SELECT account_id FROM handles WHERE handle = ?1",
                params![handle],
                |r| r.get(0),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let Some(target_account) = target_account else {
            return Err(StatusCode::NOT_FOUND);
        };
        if target_account == caller.account {
            return Err(StatusCode::BAD_REQUEST);
        }

        // Audit R7-H05 / R8-M03 / Codex R9-M04 / Neon R9-L03:
        // Resolve existing request identity across ALL states (pending AND terminal accepted/declined/blocked)
        // for a matching non-empty client_request_id BEFORE checking pending_count or inserting!
        // This guarantees an ambiguous retry after acceptance or decline returns 202 idempotently
        // instead of creating a duplicate 'pending' row.
        if !clean_req_id.is_empty() {
            let existing_by_client_id: Option<String> = db
                .query_row(
                    "SELECT client_request_id FROM handle_requests
                     WHERE target_account = ?1 AND sender_account = ?2 AND client_request_id = ?3
                     LIMIT 1",
                    params![target_account, caller.account, clean_req_id],
                    |r| r.get(0),
                )
                .optional()
                .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            if let Some(auth_req_id) = existing_by_client_id {
                return Ok(auth_req_id);
            }
        }

        // Also return any existing open request for (target, sender) BEFORE inbox cap
        // so an ambiguous retry of the 16th pending request succeeds idempotently instead of returning 429!
        //
        // Zero block oracle: a blocked sender's request is kept as a content-free 'shadow' row that
        // the target never sees (inbox, cap and decisions all filter on 'pending'). Every sender-visible
        // outcome below (echoed request id, 429, 507, 202) is therefore the same function of the
        // sender's own request history whether or not the target blocked them. Without the shadow row
        // a second request echoed its own id when blocked but the first request's id when not.
        let existing_open_id: Option<String> = db
            .query_row(
                "SELECT client_request_id FROM handle_requests WHERE target_account = ?1 AND sender_account = ?2 AND status IN ('pending', 'shadow') ORDER BY id DESC LIMIT 1",
                params![target_account, caller.account],
                |r| r.get(0),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if let Some(auth_req_id) = existing_open_id {
            return Ok(auth_req_id);
        }

        // Target inbox cap, then global cap, BEFORE the block decision so both answer identically.
        let pending_count: i64 = db
            .query_row(
                "SELECT COUNT(*) FROM handle_requests WHERE target_account = ?1 AND status = 'pending'",
                params![target_account],
                |r| r.get(0),
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if pending_count >= MAX_HANDLE_PENDING_REQUESTS {
            return Err(StatusCode::TOO_MANY_REQUESTS);
        }

        let total_reqs: i64 = db
            .query_row("SELECT COUNT(*) FROM handle_requests", [], |r| r.get(0))
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if total_reqs >= MAX_TOTAL_HANDLE_REQUESTS {
            return Err(StatusCode::INSUFFICIENT_STORAGE);
        }

        let is_blocked: i64 = db
            .query_row(
                "SELECT COUNT(*) FROM blocked_senders WHERE target_account = ?1 AND sender_account = ?2",
                params![target_account, caller.account],
                |r| r.get(0),
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        // A shadow row stores no name, intro text or proof: only the identity needed to answer
        // the blocked sender's retries. It expires with `prune_expired_handle_requests` like any
        // other non-pending row.
        let (status, display_name, intro_text, sealed_req, intro_proof) = if is_blocked > 0 {
            ("shadow", "", "", "", "")
        } else {
            (
                "pending",
                req.sender_display_name.trim(),
                req.intro_text.trim(),
                req.sealed_request_json.trim(),
                req.intro_proof_json.trim(),
            )
        };
        db.execute(
            "INSERT INTO handle_requests(target_account, handle, sender_account, sender_display_name, intro_text, sealed_request_json, intro_proof_json, status, client_request_id, created_at_ms) VALUES(?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10)",
            params![
                target_account,
                handle,
                caller.account,
                display_name,
                intro_text,
                sealed_req,
                intro_proof,
                status,
                clean_req_id,
                now as i64
            ],
        )
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        Ok(clean_req_id)
    })
    .await;

    match res {
        Ok(Ok(authoritative_req_id)) => (
            StatusCode::ACCEPTED,
            Json(serde_json::json!({ "accepted": true, "request_id": authoritative_req_id })),
        )
            .into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}
#[derive(Serialize)]
struct PendingHandleRequestItem {
    id: u64,
    handle: String,
    sender_account: String,
    sender_display_name: String,
    intro_text: String,
    #[serde(skip_serializing_if = "String::is_empty")]
    sealed_request_json: String,
    intro_proof_json: String,
    client_request_id: String,
    created_at_ms: u64,
}

pub(crate) async fn list_handle_requests(
    State(state): State<Arc<RelayState>>,
    Path(account_id): Path<String>,
    headers: HeaderMap,
) -> Response {
    if !state.subsystem_health().quil_anchor {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&account_id, 64) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let target = format!("/v1/handles/inbox/{account_id}");
    let caller = match verify_and_consume_proof_async(state.clone(), &headers, "GET", target, Bytes::new()).await
    {
        Ok(c) if c.account == account_id => c,
        Ok(_) => return StatusCode::FORBIDDEN.into_response(),
        Err(code) => return code.into_response(),
    };
    let res = tokio::task::spawn_blocking(move || {
        let now = now_ms();
        let cutoff = now.saturating_sub(HANDLE_REQ_TTL_MS) as i64;
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
        // Audit R4-M09 / R5-M08: enforce HANDLE_REQ_TTL_MS on reads and return bound `client_request_id`!
        let mut stmt = db
            .prepare(
                "SELECT id, handle, sender_account, sender_display_name, intro_text, sealed_request_json, intro_proof_json, client_request_id, created_at_ms FROM handle_requests WHERE target_account = ?1 AND status = 'pending' AND created_at_ms >= ?2 ORDER BY created_at_ms DESC LIMIT 32",
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let rows = stmt
            .query_map(params![account_id, cutoff], |r| {
                Ok(PendingHandleRequestItem {
                    id: r.get::<_, i64>(0)? as u64,
                    handle: r.get(1)?,
                    sender_account: r.get(2)?,
                    sender_display_name: r.get(3)?,
                    intro_text: r.get(4)?,
                    sealed_request_json: r.get::<_, Option<String>>(5)?.unwrap_or_default(),
                    intro_proof_json: r.get::<_, Option<String>>(6)?.unwrap_or_default(),
                    client_request_id: r.get::<_, Option<String>>(7)?.unwrap_or_default(),
                    created_at_ms: r.get::<_, i64>(8)? as u64,
                })
            })
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let mut items = Vec::new();
        let mut total_bytes = 2usize;
        for row in rows {
            let item = row.map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            let ser_len = serde_json::to_vec(&item)
                .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
                .len()
                .saturating_add(1);
            if !items.is_empty()
                && total_bytes.saturating_add(ser_len) > MAX_JSON_RESPONSE_PAGE_BYTES
            {
                break;
            }
            total_bytes = total_bytes.saturating_add(ser_len);
            items.push(item);
        }
        Ok::<Vec<PendingHandleRequestItem>, StatusCode>(items)
    })
    .await;

    match res {
        Ok(Ok(items)) => Json(items).into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

#[derive(Deserialize, Default)]
pub(crate) struct HandleDecisionQuery {
    request_id: Option<String>,
}

/// Sender-authenticated handle decision retrieval (`GET /v1/handles/outgoing/{handle}/decision[?request_id=...]`,
/// Audit R4-M11 / R5-M08 / R12-M04 / Neon L-01 / Codex R16-L02).
/// - Queries `handle_requests` by immutable `(handle, sender_account, client_request_id)` so accepted decisions
///   remain retrievable even if the target account later removes or rotates its public handle.
/// - Preserves zero block oracle: blocked/declined/pending/missing requests all return `{"status":"pending"}`.
pub(crate) async fn get_handle_decision(
    State(state): State<Arc<RelayState>>,
    Path(raw_handle): Path<String>,
    Query(query): Query<HandleDecisionQuery>,
    headers: HeaderMap,
) -> Response {
    if !state.subsystem_health().quil_anchor {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    let Some(handle) = normalize_exact_handle(&raw_handle) else {
        return StatusCode::NOT_FOUND.into_response();
    };
    let req_id_opt = match query.request_id.map(|s| s.trim().to_ascii_lowercase()) {
        Some(s) if !s.is_empty() => {
            if !is_valid_hex_id(&s, 64) {
                return StatusCode::BAD_REQUEST.into_response();
            }
            Some(s)
        }
        _ => None,
    };
    let target = match &req_id_opt {
        Some(rid) => format!("/v1/handles/outgoing/{handle}/decision?request_id={rid}"),
        None => format!("/v1/handles/outgoing/{handle}/decision"),
    };
    let caller =
        match verify_and_consume_proof_async(state.clone(), &headers, "GET", target, Bytes::new())
            .await
        {
            Ok(v) => v,
            Err(code) => return code.into_response(),
        };
    let res = tokio::task::spawn_blocking(move || {
        let now = now_ms() as i64;
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
        // Audit Codex R12-M05: resolve accepted handle decisions directly by immutable request identity
        // (sender_account + handle [+ client_request_id]) WITHOUT joining the mutable `handles` table,
        // so unpublishing or renaming a handle NEVER erases an unexpired accepted decision!
        let row: Option<(String, Option<String>)> = if let Some(ref rid) = req_id_opt {
            db.query_row(
                "SELECT status, decision_payload FROM handle_requests \
                 WHERE handle = ?1 AND sender_account = ?2 AND client_request_id = ?3 \
                 AND status = 'accepted' AND COALESCE(decision_expires_at_ms, created_at_ms + ?4) >= ?5 \
                 ORDER BY id DESC LIMIT 1",
                params![handle, caller.account, rid, DECISION_TTL_MS as i64, now],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?
        } else {
            db.query_row(
                "SELECT status, decision_payload FROM handle_requests \
                 WHERE handle = ?1 AND sender_account = ?2 \
                 AND status = 'accepted' AND COALESCE(decision_expires_at_ms, created_at_ms + ?3) >= ?4 \
                 ORDER BY id DESC LIMIT 1",
                params![handle, caller.account, DECISION_TTL_MS as i64, now],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?
        };
        match row {
            Some((status, decision_payload)) => Ok::<serde_json::Value, StatusCode>(serde_json::json!({
                "handle": handle,
                "status": status,
                "decision_payload": decision_payload,
            })),
            None => Ok::<serde_json::Value, StatusCode>(serde_json::json!({
                "handle": handle,
                "status": "pending",
                "decision_payload": serde_json::Value::Null,
            })),
        }
    })
    .await;
    match res {
        Ok(Ok(val)) => Json(val).into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

#[derive(Deserialize)]
struct DecideHandleRequestBody {
    accept: bool,
    block_sender: Option<bool>,
    decision_payload: Option<String>,
}

pub(crate) async fn decide_handle_request(
    State(state): State<Arc<RelayState>>,
    Path(req_id): Path<u64>,
    headers: HeaderMap,
    body: Bytes,
) -> StatusCode {
    if !state.subsystem_health().quil_anchor {
        return StatusCode::SERVICE_UNAVAILABLE;
    }
    let Ok(req_id_i64) = i64::try_from(req_id) else {
        return StatusCode::BAD_REQUEST;
    };
    let target = format!("/v1/handles/requests/{req_id}/decision");
    let caller =
        match verify_and_consume_proof_async(state.clone(), &headers, "POST", target, body.clone())
            .await
        {
            Ok(v) => v,
            Err(code) => return code,
        };
    let Ok(req) = serde_json::from_slice::<DecideHandleRequestBody>(&body) else {
        return StatusCode::BAD_REQUEST;
    };
    if req
        .decision_payload
        .as_ref()
        .is_some_and(|p| p.len() > MAX_DECISION_PAYLOAD_BYTES)
    {
        return StatusCode::BAD_REQUEST;
    }

    let res = tokio::task::spawn_blocking(move || {
        let now = now_ms();
        let now_i64 = now as i64;
        let cutoff = now.saturating_sub(HANDLE_REQ_TTL_MS) as i64;
        let mut db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let tx = db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&tx, &caller.account, caller.rev, &caller.digest)?;
        let row: Option<(String, String, Option<String>, i64)> = tx
            .query_row(
                "SELECT sender_account, status, decision_payload, created_at_ms FROM handle_requests WHERE id = ?1 AND target_account = ?2",
                params![req_id_i64, caller.account],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let Some((sender_account, cur_status, cur_decision, created_at_ms)) = row else {
            return Err(StatusCode::NOT_FOUND);
        };
        // Audit Neon R6-M01 / R7-M03 / Codex R12-H03: idempotent accept replay AND same-group anchor refresh
        // (updating decision_payload + extending decision_expires_at_ms so >7-day offline joiners converge cleanly!).
        if req.accept && cur_status == "accepted" {
            let Some(new_payload) = req.decision_payload.as_deref() else {
                return Err(StatusCode::BAD_REQUEST);
            };
            let new_grp = serde_json::from_str::<serde_json::Value>(new_payload)
                .ok()
                .and_then(|v| v.get("group").and_then(|g| g.as_str()).map(str::to_string));
            let cur_grp = cur_decision
                .as_deref()
                .and_then(|s| serde_json::from_str::<serde_json::Value>(s).ok())
                .and_then(|v| v.get("group").and_then(|g| g.as_str()).map(str::to_string));
            if new_grp.is_some() && new_grp == cur_grp {
                let refreshed_exp = now_i64.saturating_add(DECISION_TTL_MS as i64);
                tx.execute(
                    "UPDATE handle_requests SET decision_payload = ?1, decision_expires_at_ms = ?2 WHERE id = ?3",
                    params![new_payload, refreshed_exp, req_id_i64],
                )
                .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
                tx.commit().map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
                return Ok(StatusCode::OK);
            }
            return Err(StatusCode::CONFLICT);
        }
        if cur_status != "pending" {
            return Err(StatusCode::CONFLICT);
        }
        if req.accept && created_at_ms < cutoff {
            return Err(StatusCode::GONE);
        }
        let status = if req.accept { "accepted" } else { "declined" };
        let decision_exp = if req.accept {
            now_i64.saturating_add(DECISION_TTL_MS as i64)
        } else {
            now_i64.saturating_add(DECLINED_DECISION_TTL_MS as i64)
        };
        // Audit R4-M06: when accepting, REQUIRE valid owner-owned group in decision_payload!
        if req.accept {
            let Some(payload_str) = req.decision_payload.as_deref() else {
                return Err(StatusCode::BAD_REQUEST);
            };
            let v: serde_json::Value =
                serde_json::from_str(payload_str).map_err(|_| StatusCode::BAD_REQUEST)?;
            let Some(grp) = v.get("group").and_then(|g| g.as_str()) else {
                return Err(StatusCode::BAD_REQUEST);
            };
            if !is_valid_hex_id(grp, 64) {
                return Err(StatusCode::BAD_REQUEST);
            }
            let is_owner: i64 = tx
                .query_row(
                    "SELECT COUNT(*) FROM group_owners WHERE group_id = ?1 AND owner_account = ?2",
                    params![grp, caller.account],
                    |r| r.get(0),
                )
                .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            if is_owner != 1 {
                return Err(StatusCode::FORBIDDEN);
            }
            let existing_role: Option<String> = tx
                .query_row(
                    "SELECT role FROM group_participants WHERE group_id = ?1 AND account_id = ?2",
                    params![grp, sender_account],
                    |r| r.get(0),
                )
                .optional()
                .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            if matches!(existing_role.as_deref(), Some("owner")) {
                return Err(StatusCode::CONFLICT);
            }
            tx.execute(
                "INSERT OR IGNORE INTO group_participants(group_id, account_id, role) VALUES(?1, ?2, 'joiner')",
                params![grp, sender_account],
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        }
        // Audit H-06 / R4-M09: scrub intro_text, sealed_request_json & intro_proof_json immediately upon resolution!
        tx.execute(
            "UPDATE handle_requests SET status = ?1, decision_payload = ?2, decision_expires_at_ms = ?3, intro_text = '', sealed_request_json = '', intro_proof_json = '' WHERE id = ?4",
            params![status, req.decision_payload, decision_exp, req_id_i64],
        )
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if !req.accept && req.block_sender.unwrap_or(false) {
            tx.execute(
                "INSERT OR IGNORE INTO blocked_senders(target_account, sender_account) VALUES(?1, ?2)",
                params![caller.account, sender_account],
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        }
        tx.commit().map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        Ok(StatusCode::OK)
    })
    .await;

    match res {
        Ok(Ok(code)) | Ok(Err(code)) => code,
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR,
    }
}
