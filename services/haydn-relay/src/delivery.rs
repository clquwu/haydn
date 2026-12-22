use crate::*;

pub(crate) async fn delivery_rpc(State(state): State<Arc<RelayState>>, body: Bytes) -> Response {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if body.is_empty() || body.len() > MAX_RPC_BYTES {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let Ok(permit) = state.delivery_semaphore.clone().try_acquire_owned() else {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    };
    let res = tokio::task::spawn_blocking(move || {
        let _permit = permit;
        let mut replica = state
            .replica
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        // Audit R4-M08: propagate replica retention clock failures instead of ignoring!
        replica
            .tick(now_ms() / 1000)
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        replica.handle(&body).map_err(|_| StatusCode::BAD_REQUEST)
    })
    .await;
    match res {
        Ok(Ok(reply)) => (
            StatusCode::OK,
            [(header::CONTENT_TYPE, "application/octet-stream")],
            reply,
        )
            .into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

/// Cryptographically owner-bound delivery-group registration (Audit R2-M05, M-11, M-12):
/// - Requires valid `X-Haydn-Proof`, `X-Haydn-Owner-Binding` (`OwnerDeviceBinding`), AND
///   `X-Haydn-Owner-Group-Sig` (`GroupDocument` signed by `config.authority_key` binding
///   `(group, public_origin, authed_account, SHA-256(body))`).
/// - Re-checks caller account head inside the SQLite transaction (prevents revocation races).
/// - Inserts owner with directional role `'owner'`.
pub(crate) async fn register_delivery_group(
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
        "/v1/delivery/groups".into(),
        body.clone(),
    )
    .await
    {
        Ok(v) => v,
        Err(code) => return code,
    };

    let owner_binding_hdr = match headers
        .get("x-haydn-owner-binding")
        .and_then(|v| v.to_str().ok())
        .map(|s| s.trim().to_string())
    {
        Some(s) if !s.is_empty() && s.len() <= MAX_PROOF_HEADER_BYTES => s,
        _ => return StatusCode::UNAUTHORIZED,
    };

    let owner_group_sig_hdr = match headers
        .get("x-haydn-owner-group-sig")
        .and_then(|v| v.to_str().ok())
        .map(|s| s.trim().to_string())
    {
        Some(s) if !s.is_empty() && s.len() <= MAX_PROOF_HEADER_BYTES => s,
        _ => return StatusCode::UNAUTHORIZED,
    };

    // Audit R5-M04: hold auth_semaphore across stage-2 Falcon/OwnerDeviceBinding/GroupDocument verification!
    let Ok(stage2_permit) = state.auth_semaphore.clone().try_acquire_owned() else {
        return StatusCode::SERVICE_UNAVAILABLE;
    };

    let res = tokio::task::spawn_blocking(move || {
        let _stage2_permit = stage2_permit;
        use base64::Engine as _;
        let config = DeliveryConfig::from_service_bytes(&body).map_err(|_| StatusCode::BAD_REQUEST)?;
        let binding_bytes = base64::engine::general_purpose::STANDARD
            .decode(&owner_binding_hdr)
            .map_err(|_| StatusCode::UNAUTHORIZED)?;
        let binding: OwnerDeviceBinding =
            serde_json::from_slice(&binding_bytes).map_err(|_| StatusCode::UNAUTHORIZED)?;
        let scope_hash: [u8; 32] = Sha256::digest(&body).into();
        let expected = OwnerAnchorContext {
            group: config.group,
            owner_public_key: &config.authority_key,
            scope: &scope_hash,
            expires: binding.expires,
        };
        binding
            .verify(&caller.stmt, &expected, now_ms() / 1000)
            .map_err(|_| StatusCode::UNAUTHORIZED)?;

        // Audit M-12 / R5-M03 / Neon L-01: use canonicalized `public_origin` directly (preserves IPv6 brackets)!
        let sig_bytes = hex::decode(&owner_group_sig_hdr).map_err(|_| StatusCode::UNAUTHORIZED)?;
        let clean_origin = &state.config.public_origin;
        let reg_scope: [u8; 32] =
            Sha256::digest(format!("haydn.register.v1|{clean_origin}|{}", caller.account).as_bytes())
                .into();
        let doc = GroupDocument {
            group: config.group,
            scope: reg_scope,
            revision: 1,
            digest: scope_hash,
        };
        doc.verify(&config.authority_key, &sig_bytes)
            .map_err(|_| StatusCode::UNAUTHORIZED)?;

        let group_id_hex = hex::encode(config.group);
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
                "SELECT owner_account FROM group_owners WHERE group_id = ?1",
                params![group_id_hex],
                |r| r.get(0),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;

        if let Some(owner) = existing_owner {
            if owner != caller.account {
                return Err(StatusCode::FORBIDDEN);
            }
        } else {
            let group_count: i64 = tx
                .query_row("SELECT COUNT(*) FROM group_owners", [], |r| r.get(0))
                .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            let acct_count: i64 = tx
                .query_row(
                    "SELECT COUNT(*) FROM group_owners WHERE owner_account = ?1",
                    params![caller.account],
                    |r| r.get(0),
                )
                .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            if group_count >= MAX_REGISTERED_GROUPS || acct_count >= MAX_GROUPS_PER_ACCOUNT {
                return Err(StatusCode::INSUFFICIENT_STORAGE);
            }
            tx.execute(
                "INSERT INTO group_owners(group_id, owner_account, created_at_ms) VALUES(?1, ?2, ?3)",
                params![group_id_hex, caller.account, now_ms() as i64],
            )
            .map_err(|_| StatusCode::CONFLICT)?;
            tx.execute(
                "INSERT OR REPLACE INTO group_participants(group_id, account_id, role) VALUES(?1, ?2, 'owner')",
                params![group_id_hex, caller.account],
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        }

        let mut replica = state
            .replica
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        replica.configure(&config).map_err(|_| StatusCode::CONFLICT)?;
        tx.commit().map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        Ok(StatusCode::NO_CONTENT)
    })
    .await;

    match res {
        Ok(Ok(code)) | Ok(Err(code)) => code,
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

/// Audit Codex R11-M03: reclaim a never-finalized delivery group ONLY when:
/// 1. `published_head` is still `None` (never activated),
/// 2. zero active enrollment mailbox frames exist for `enroll-{group_id}-*`,
/// 3. zero unexpired invites or handle decisions reference `group_id`.
pub(crate) fn reclaim_unfinalized_group_if_unused(
    db: &mut Connection,
    replica_mutex: &Mutex<ReplicaServer<SqliteReplicaStore, QuotaAdmission>>,
    group_id_hex: &str,
    now: u64,
) -> Result<bool, StatusCode> {
    let gid_bytes = hex::decode(group_id_hex)
        .ok()
        .and_then(|b| <[u8; 32]>::try_from(b).ok())
        .ok_or(StatusCode::BAD_REQUEST)?;
    let tx = db
        .transaction_with_behavior(TransactionBehavior::Immediate)
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    let ch_owner = format!("enroll-{group_id_hex}-to-owner");
    let ch_joiner = format!("enroll-{group_id_hex}-to-joiner");
    let mb_count: i64 = tx
        .query_row(
            "SELECT COUNT(*) FROM mailboxes WHERE channel_id IN (?1, ?2)",
            params![ch_owner, ch_joiner],
            |r| r.get(0),
        )
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    if mb_count > 0 {
        return Ok(false);
    }
    let pattern = format!("%{group_id_hex}%");
    let inv_count: i64 = tx
        .query_row(
            "SELECT COUNT(*) FROM invites WHERE decision_payload LIKE ?1 AND COALESCE(decision_expires_at_ms, expires_at_ms) > ?2",
            params![pattern, now as i64],
            |r| r.get(0),
        )
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    if inv_count > 0 {
        return Ok(false);
    }
    let hreq_count: i64 = tx
        .query_row(
            "SELECT COUNT(*) FROM handle_requests WHERE decision_payload LIKE ?1 AND (decision_expires_at_ms IS NULL OR decision_expires_at_ms > ?2)",
            params![pattern, now as i64],
            |r| r.get(0),
        )
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    if hreq_count > 0 {
        return Ok(false);
    }
    // Audit Codex R12-M01: hold replica lock THROUGH `tx.commit()` (lock order db -> replica matching register)
    // AND fail closed on missing/unreadable replica group config so reclamation NEVER proceeds without
    // positively confirming an absent published head!
    let mut replica = replica_mutex
        .lock()
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    let cfg = match replica.storage().group(gid_bytes) {
        Ok(Some(c)) => c,
        Ok(None) | Err(_) => return Err(StatusCode::SERVICE_UNAVAILABLE),
    };
    match replica.published_head(&Fetch {
        kind: FetchKind::Object,
        selector: gid_bytes,
        authorization: cfg.control_capability,
    }) {
        Ok(None) => {}
        Ok(Some(_)) => return Ok(false), // Activated group — NEVER reclaim!
        Err(_) => return Err(StatusCode::SERVICE_UNAVAILABLE),
    }
    tx.execute(
        "DELETE FROM group_participants WHERE group_id = ?1",
        params![group_id_hex],
    )
    .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    tx.execute(
        "DELETE FROM group_owners WHERE group_id = ?1",
        params![group_id_hex],
    )
    .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    tx.commit().map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
    drop(replica);
    Ok(true)
}

/// Owner-authenticated explicit cleanup for an abandoned never-finalized delivery group (Audit Codex R11-M03).
pub(crate) async fn delete_unfinalized_delivery_group(
    State(state): State<Arc<RelayState>>,
    Path(group_id): Path<String>,
    headers: HeaderMap,
) -> StatusCode {
    if !state.subsystem_health().edge {
        return StatusCode::SERVICE_UNAVAILABLE;
    }
    if !is_valid_hex_id(&group_id, 64) {
        return StatusCode::BAD_REQUEST;
    }
    let target = format!("/v1/delivery/groups/{group_id}");
    let caller =
        match verify_and_consume_proof_async(state.clone(), &headers, "DELETE", target, Bytes::new())
            .await
        {
            Ok(v) => v,
            Err(code) => return code,
        };
    let res = tokio::task::spawn_blocking(move || -> Result<StatusCode, StatusCode> {
        let mut db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
        let existing_owner: Option<String> = db
            .query_row(
                "SELECT owner_account FROM group_owners WHERE group_id = ?1",
                params![group_id],
                |r| r.get(0),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let Some(owner) = existing_owner else {
            return Ok(StatusCode::NO_CONTENT);
        };
        if owner != caller.account {
            return Err(StatusCode::FORBIDDEN);
        }
        let reclaimed =
            reclaim_unfinalized_group_if_unused(&mut db, &state.replica, &group_id, now_ms())?;
        if reclaimed {
            Ok(StatusCode::NO_CONTENT)
        } else {
            Err(StatusCode::CONFLICT)
        }
    })
    .await;

    match res {
        Ok(Ok(code)) | Ok(Err(code)) => code,
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

// --- 2. Signed Account Statements (Quilibrium Anchor subsystem) ---

