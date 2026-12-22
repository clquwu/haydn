use crate::*;
use axum::response::Html;

#[derive(Deserialize)]
struct CreateInviteRequest {
    token: String,
    creator_account: String,
    #[serde(default)]
    creator_display_name: String,
    creator_offer_json: String,
    expires_at_ms: Option<u64>,
}

pub(crate) async fn create_invite(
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
        "/v1/invites".into(),
        body.clone(),
    )
    .await
    {
        Ok(v) => v,
        Err(code) => return code,
    };
    let Ok(req) = serde_json::from_slice::<CreateInviteRequest>(&body) else {
        return StatusCode::BAD_REQUEST;
    };
    // Audit R2-C01: require NTRU IntroductionOffer on every private invitation!
    // Metadata reduction: creator_display_name may be empty (carried in client-only URL #n= fragment).
    if !is_valid_hex_id(&req.token, 32)
        || !is_valid_hex_id(&req.creator_account, 64)
        || req.creator_account != caller.account
        || req.creator_display_name.len() > 64
        || req.creator_offer_json.trim().is_empty()
        || req.creator_offer_json.len() > 16 * 1024
    {
        return StatusCode::BAD_REQUEST;
    }
    let res = tokio::task::spawn_blocking(move || {
        let now = now_ms();
        let expires = req
            .expires_at_ms
            .unwrap_or(now + 24 * 60 * 60 * 1_000)
            .min(now + 7 * 24 * 60 * 60 * 1_000);
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
        let _ = db.execute(
            "DELETE FROM invites WHERE COALESCE(decision_expires_at_ms, expires_at_ms) < ?1",
            params![now as i64],
        );
        let active_count: i64 = db
            .query_row("SELECT COUNT(*) FROM invites", [], |r| r.get(0))
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let acct_count: i64 = db
            .query_row(
                "SELECT COUNT(*) FROM invites WHERE creator_account = ?1",
                params![req.creator_account],
                |r| r.get(0),
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if active_count >= MAX_ACTIVE_INVITES || acct_count >= MAX_INVITES_PER_ACCOUNT {
            return Err(StatusCode::INSUFFICIENT_STORAGE);
        }
        match db.execute(
            "INSERT INTO invites(token, creator_account, creator_display_name, creator_offer_json, expires_at_ms, status, updated_at_ms) VALUES(?1, ?2, ?3, ?4, ?5, 'available', ?6)",
            params![
                req.token,
                req.creator_account,
                req.creator_display_name.trim(),
                req.creator_offer_json,
                expires as i64,
                now as i64
            ],
        ) {
            Ok(_) => Ok(StatusCode::CREATED),
            Err(_) => Err(StatusCode::CONFLICT),
        }
    })
    .await;

    match res {
        Ok(Ok(code)) | Ok(Err(code)) => code,
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

#[derive(Serialize)]
struct InvitePreviewResponse {
    token: String,
    creator_account: String,
    creator_display_name: String,
    creator_offer_json: String,
    status: String,
    expires_at_ms: u64,
}

/// Preview NEVER consumes an invite and NEVER leaks `decision_payload` unauthenticated (Audit H-04).
pub(crate) async fn preview_invite(
    State(state): State<Arc<RelayState>>,
    Path(token): Path<String>,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&token, 32) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let token_q = token.clone();
    let res = tokio::task::spawn_blocking(move || {
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let row: Option<(String, String, String, i64, String)> = db
            .query_row(
                "SELECT creator_account, creator_display_name, creator_offer_json, expires_at_ms, status FROM invites WHERE token = ?1",
                params![token_q],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        Ok::<Option<(String, String, String, i64, String)>, StatusCode>(row)
    })
    .await;

    let Some((creator_account, creator_display_name, creator_offer_json, expires_at_ms, status)) =
        (match res {
            Ok(Ok(v)) => v,
            Ok(Err(code)) => return code.into_response(),
            Err(_) => return StatusCode::INTERNAL_SERVER_ERROR.into_response(),
        })
    else {
        return StatusCode::NOT_FOUND.into_response();
    };

    // Audit Neon L-01 / R4-M09: NEVER leak creator identity/name/offer on expired or consumed invites!
    if status != "available" || now_ms() > expires_at_ms as u64 {
        return StatusCode::NOT_FOUND.into_response();
    }

    Json(InvitePreviewResponse {
        token,
        creator_account,
        creator_display_name,
        creator_offer_json,
        status,
        expires_at_ms: expires_at_ms as u64,
    })
    .into_response()
}

/// Authenticated decision polling (`GET /v1/invites/{token}/decision`) restricted strictly
/// to the `joiner_account` who reserved the invite (Audit Neon H-04).
pub(crate) async fn get_invite_decision(
    State(state): State<Arc<RelayState>>,
    Path(token): Path<String>,
    headers: HeaderMap,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&token, 32) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let target = format!("/v1/invites/{token}/decision");
    let caller =
        match verify_and_consume_proof_async(state.clone(), &headers, "GET", target, Bytes::new())
            .await
        {
            Ok(v) => v,
            Err(code) => return code.into_response(),
        };

    let res = tokio::task::spawn_blocking(move || {
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
        let now = now_ms() as i64;
        // Audit R4-M09: enforce separate decision_expires_at_ms on read!
        let row: Option<(Option<String>, String, Option<String>)> = db
            .query_row(
                "SELECT joiner_account, status, decision_payload FROM invites WHERE token = ?1 AND COALESCE(decision_expires_at_ms, expires_at_ms) >= ?2",
                params![token, now],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        match row {
            None => Err(StatusCode::NOT_FOUND),
            Some((Some(ref joiner), status, decision_payload)) if joiner == &caller.account => {
                Ok(serde_json::json!({
                    "token": token,
                    "status": status,
                    "decision_payload": decision_payload,
                }))
            }
            Some(_) => Err(StatusCode::FORBIDDEN),
        }
    })
    .await;

    match res {
        Ok(Ok(val)) => Json(val).into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

/// Static zero-script invitation landing page (`GET /i/{token}` never consumes and never strips
/// `#a=<root>&o=<offerSha256>` fragment commitments — Audit R2-C01 / Neon H-01).
pub(crate) async fn static_invite_landing_page(
    State(state): State<Arc<RelayState>>,
    Path(token): Path<String>,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&token, 32) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let display_name = tokio::task::spawn_blocking(move || {
        let now = now_ms() as i64;
        let db = state.db.lock().ok()?;
        // Audit R3-L04: never leak creator display name for expired/used invites
        db.query_row(
            "SELECT creator_display_name FROM invites WHERE token = ?1 AND status = 'available' AND expires_at_ms >= ?2",
            params![token, now],
            |r| r.get::<_, String>(0),
        )
        .optional()
        .ok()
        .flatten()
    })
    .await
    .ok()
    .flatten()
    .map(|s| s.trim().to_string())
    .filter(|s| !s.is_empty())
    .unwrap_or_else(|| "a Haydn contact".to_string());

    let safe_name = display_name
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;")
        .replace('"', "&quot;")
        .replace('\'', "&#x27;");

    let html = format!(
        r#"<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="referrer" content="no-referrer"><title>Chat with {safe_name} on Haydn</title><style>body{{font-family:system-ui,-apple-system,sans-serif;background:#111317;color:#eaeef5;max-width:440px;margin:48px auto;padding:20px;line-height:1.5}}.card{{background:#1a1d24;border-radius:24px;padding:24px}}p.hint{{margin-top:16px;font-size:14px;color:#aeb4c0}}</style></head><body><div class="card"><h1>Chat with {safe_name}</h1><p>Private post-quantum messaging with no phone number. Opening this page does not use the invitation.</p><p class="hint">To verify {safe_name}'s cryptographic identity, copy the <strong>complete URL from your browser address bar</strong> (including the <code>#a=...&amp;o=...</code> fingerprint) and paste it into Haydn.</p></div></body></html>"#
    );
    (
        StatusCode::OK,
        [
            (
                header::CONTENT_SECURITY_POLICY,
                "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'",
            ),
            (header::REFERRER_POLICY, "no-referrer"),
            (header::X_FRAME_OPTIONS, "DENY"),
            (header::X_CONTENT_TYPE_OPTIONS, "nosniff"),
        ],
        Html(html),
    )
        .into_response()
}

#[derive(Deserialize)]
struct ReserveInviteRequest {
    joiner_account: String,
    #[serde(default)]
    joiner_display_name: String,
    #[serde(default)]
    intro_text: Option<String>,
    sealed_intro_json: String,
}

pub(crate) async fn reserve_invite(
    State(state): State<Arc<RelayState>>,
    Path(token): Path<String>,
    headers: HeaderMap,
    body: Bytes,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&token, 32) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let target = format!("/v1/invites/{token}/reserve");
    let caller =
        match verify_and_consume_proof_async(state.clone(), &headers, "POST", target, body.clone())
            .await
        {
            Ok(v) => v,
            Err(code) => return code.into_response(),
        };
    let Ok(req) = serde_json::from_slice::<ReserveInviteRequest>(&body) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    // Audit R2-C01: strictly require NTRU-sealed intro and REJECT plaintext intro_text!
    // Metadata reduction: joiner_display_name may be empty (carried inside NTRU-sealed body v2).
    if !is_valid_hex_id(&req.joiner_account, 64)
        || req.joiner_account != caller.account
        || req.joiner_display_name.len() > 64
        || req.intro_text.as_ref().is_some_and(|s| !s.is_empty())
        || req.sealed_intro_json.trim().is_empty()
        || req.sealed_intro_json.len() > 32 * 1024
    {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let res = tokio::task::spawn_blocking(move || {
        let now = now_ms() as i64;
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
        let existing: Option<(String, Option<String>, Option<String>, i64, Option<i64>)> = db
            .query_row(
                "SELECT status, joiner_account, sealed_intro_json, expires_at_ms, decision_expires_at_ms FROM invites WHERE token = ?1",
                params![token],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let Some((cur_status, cur_joiner, cur_sealed, exp_ms, dec_exp_ms)) = existing else {
            return Err(StatusCode::GONE);
        };
        // Audit R7-H05 / R8-H05: idempotent retry for the exact same joiner (both while reserved with identical intro
        // AND if creator already accepted/declined before joiner received the HTTP response)!
        if cur_joiner.as_deref() == Some(req.joiner_account.as_str()) {
            let decision_live = dec_exp_ms.unwrap_or(exp_ms) >= now;
            if (cur_status == "reserved"
                && cur_sealed.as_deref() == Some(req.sealed_intro_json.as_str())
                && exp_ms >= now)
                || ((cur_status == "accepted" || cur_status == "declined") && decision_live)
            {
                return Ok(1usize);
            }
        }
        if cur_status != "available" || exp_ms < now {
            return Err(StatusCode::GONE);
        }
        db.execute(
            "UPDATE invites SET status = 'reserved', joiner_account = ?1, joiner_display_name = ?2, sealed_intro_json = ?3, updated_at_ms = ?4 WHERE token = ?5 AND status = 'available' AND expires_at_ms >= ?4",
            params![
                req.joiner_account,
                req.joiner_display_name.trim(),
                req.sealed_intro_json,
                now,
                token
            ],
        )
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)
    })
    .await;

    match res {
        Ok(Ok(1)) => StatusCode::OK.into_response(),
        Ok(Ok(_)) => (StatusCode::GONE, "Invite used or expired. Ask for a new one.").into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

#[derive(Serialize)]
struct PendingInviteItem {
    token: String,
    joiner_account: String,
    joiner_display_name: String,
    sealed_intro_json: String,
    status: String,
    updated_at_ms: u64,
}

pub(crate) async fn list_invite_requests(
    State(state): State<Arc<RelayState>>,
    Path(account_id): Path<String>,
    headers: HeaderMap,
) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&account_id, 64) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let target = format!("/v1/invites/inbox/{account_id}");
    let caller = match verify_and_consume_proof_async(state.clone(), &headers, "GET", target, Bytes::new()).await
    {
        Ok(c) if c.account == account_id => c,
        Ok(_) => return StatusCode::FORBIDDEN.into_response(),
        Err(code) => return code.into_response(),
    };
    let res = tokio::task::spawn_blocking(move || {
        let now = now_ms() as i64;
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
        // Audit M-08: exclude expired reservations!
        let mut stmt = db
            .prepare(
                "SELECT token, joiner_account, joiner_display_name, sealed_intro_json, status, updated_at_ms FROM invites WHERE creator_account = ?1 AND status = 'reserved' AND sealed_intro_json IS NOT NULL AND expires_at_ms >= ?2 ORDER BY updated_at_ms DESC LIMIT 32",
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let rows = stmt
            .query_map(params![account_id, now], |r| {
                Ok(PendingInviteItem {
                    token: r.get(0)?,
                    joiner_account: r.get::<_, Option<String>>(1)?.unwrap_or_default(),
                    joiner_display_name: r.get::<_, Option<String>>(2)?.unwrap_or_default(),
                    sealed_intro_json: r.get::<_, Option<String>>(3)?.unwrap_or_default(),
                    status: r.get(4)?,
                    updated_at_ms: r.get::<_, i64>(5)? as u64,
                })
            })
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let mut items = Vec::new();
        let mut total_bytes = 2usize;
        for row in rows {
            let item = row.map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            // Audit R4-M10: paginate by ACTUAL serialized JSON bytes strictly <= 768 KiB!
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
        Ok::<Vec<PendingInviteItem>, StatusCode>(items)
    })
    .await;

    match res {
        Ok(Ok(items)) => Json(items).into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

#[derive(Deserialize)]
struct DecideInviteRequest {
    accept: bool,
    decision_payload: Option<String>,
}

pub(crate) async fn decide_invite(
    State(state): State<Arc<RelayState>>,
    Path(token): Path<String>,
    headers: HeaderMap,
    body: Bytes,
) -> StatusCode {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE;
    }
    if !is_valid_hex_id(&token, 32) {
        return StatusCode::BAD_REQUEST;
    }
    let target = format!("/v1/invites/{token}/decision");
    let caller =
        match verify_and_consume_proof_async(state.clone(), &headers, "POST", target, body.clone())
            .await
        {
            Ok(v) => v,
            Err(code) => return code,
        };
    let Ok(req) = serde_json::from_slice::<DecideInviteRequest>(&body) else {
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
        let now = now_ms() as i64;
        let mut db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let tx = db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&tx, &caller.account, caller.rev, &caller.digest)?;
        let row: Option<(String, Option<String>, String, Option<String>, i64)> = tx
            .query_row(
                "SELECT creator_account, joiner_account, status, decision_payload, expires_at_ms FROM invites WHERE token = ?1",
                params![token],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?, r.get(4)?)),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let Some((creator, joiner, cur_status, cur_decision, expires_at_ms)) = row else {
            return Err(StatusCode::NOT_FOUND);
        };
        if creator != caller.account {
            return Err(StatusCode::FORBIDDEN);
        }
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
                let refreshed_exp = now.saturating_add(DECISION_TTL_MS as i64);
                tx.execute(
                    "UPDATE invites SET decision_payload = ?1, decision_expires_at_ms = ?2, updated_at_ms = ?3 WHERE token = ?4",
                    params![new_payload, refreshed_exp, now, token],
                )
                .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
                tx.commit().map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
                return Ok(StatusCode::OK);
            }
            return Err(StatusCode::CONFLICT);
        }
        if cur_status != "reserved" {
            return Err(StatusCode::CONFLICT);
        }
        if req.accept && expires_at_ms < now {
            return Err(StatusCode::GONE);
        }
        let new_status = if req.accept { "accepted" } else { "declined" };
        let decision_exp = if req.accept {
            now.saturating_add(DECISION_TTL_MS as i64)
        } else {
            now.saturating_add(DECLINED_DECISION_TTL_MS as i64)
        };
        // Audit R4-M06: when accepting, REQUIRE valid owner-owned group in decision_payload BEFORE committing!
        if req.accept {
            let Some(joiner_acct) = joiner.as_deref() else {
                return Err(StatusCode::CONFLICT);
            };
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
                    params![grp, joiner_acct],
                    |r| r.get(0),
                )
                .optional()
                .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            if matches!(existing_role.as_deref(), Some("owner")) {
                return Err(StatusCode::CONFLICT);
            }
            tx.execute(
                "INSERT OR IGNORE INTO group_participants(group_id, account_id, role) VALUES(?1, ?2, 'joiner')",
                params![grp, joiner_acct],
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        }
        // Audit M-08 / R4-M09 / Neon L-01: reject accepting expired reservations, scrub sealed_intro_json,
        // and grant a dedicated bounded decision_expires_at_ms!
        let updated = tx
            .execute(
                "UPDATE invites SET status = ?1, decision_payload = ?2, sealed_intro_json = NULL, decision_expires_at_ms = ?3, updated_at_ms = ?4 WHERE token = ?5 AND creator_account = ?6 AND status = 'reserved' AND (?7 = 0 OR expires_at_ms >= ?4)",
                params![
                    new_status,
                    req.decision_payload,
                    decision_exp,
                    now,
                    token,
                    caller.account,
                    if req.accept { 1i64 } else { 0i64 }
                ],
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if updated != 1 {
            return Err(StatusCode::CONFLICT);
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
