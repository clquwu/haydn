use crate::*;

pub(crate) const MAX_BACKUP_SLOT_BYTES: usize = 32 * 1024;
pub(crate) const MAX_BACKUP_SLOTS_PER_ACCOUNT: i64 = 8;
pub(crate) const MAX_TOTAL_BACKUP_SLOTS: i64 = 8_192;
pub(crate) const MAX_BACKUP_CHUNK_BYTES: usize = 128 * 1024;
pub(crate) const MAX_BACKUP_CHUNKS_PER_ACCOUNT: i64 = 256;
pub(crate) const MAX_BACKUP_CHUNK_BYTES_PER_ACCOUNT: i64 = 16 * 1024 * 1024;
pub(crate) const MAX_TOTAL_BACKUP_CHUNKS: i64 = 32_768;
pub(crate) const MAX_TOTAL_BACKUP_CHUNK_BYTES: i64 = 512 * 1024 * 1024;
pub(crate) const BACKUP_CHUNK_TTL_MS: u64 = 365 * 24 * 60 * 60 * 1_000;

fn parse_backup_revision(headers: &HeaderMap) -> Option<i64> {
    let raw = headers.get("x-haydn-backup-revision")?.to_str().ok()?.trim();
    let rev = raw.parse::<i64>().ok()?;
    if rev >= 1 {
        Some(rev)
    } else {
        None
    }
}

/// Layer 2 & Layer 3 manifest storage: opaque client-encrypted, fixed-size-padded slot
/// with Falcon RequestProof ownership & strict monotonic anti-rollback revision enforcement.
pub(crate) async fn put_backup_slot(
    State(state): State<Arc<RelayState>>,
    Path(slot_id): Path<String>,
    headers: HeaderMap,
    body: Bytes,
) -> StatusCode {
    if !state.subsystem_health().sia {
        return StatusCode::SERVICE_UNAVAILABLE;
    }
    if !is_valid_hex_id(&slot_id, 64) || body.is_empty() || body.len() > MAX_BACKUP_SLOT_BYTES {
        return StatusCode::BAD_REQUEST;
    }
    let Some(revision) = parse_backup_revision(&headers) else {
        return StatusCode::BAD_REQUEST;
    };
    let target = format!("/v1/backup/slots/{slot_id}");
    let caller = match verify_and_consume_proof_async(
        state.clone(),
        &headers,
        "PUT",
        target,
        body.clone(),
    )
    .await
    {
        Ok(v) => v,
        Err(code) => return code,
    };

    let data = body.to_vec();
    let res = tokio::task::spawn_blocking(move || {
        let now = now_ms() as i64;
        let mut db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
        let tx = db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;

        let existing: Option<(String, i64, Vec<u8>)> = tx
            .query_row(
                "SELECT owner_account, revision, payload FROM backup_slots WHERE slot_id = ?1",
                params![slot_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;

        if let Some((owner, prev_rev, prev_payload)) = existing {
            if owner != caller.account {
                return Err(StatusCode::FORBIDDEN);
            }
            if revision < prev_rev {
                return Err(StatusCode::CONFLICT);
            }
            if revision == prev_rev {
                return if prev_payload == data {
                    Ok(StatusCode::OK)
                } else {
                    Err(StatusCode::CONFLICT)
                };
            }
            tx.execute(
                "UPDATE backup_slots SET revision = ?1, payload = ?2, updated_at_ms = ?3 WHERE slot_id = ?4 AND owner_account = ?5",
                params![revision, data, now, slot_id, caller.account],
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            tx.commit().map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            return Ok(StatusCode::OK);
        }

        let acct_count: i64 = tx
            .query_row(
                "SELECT COUNT(*) FROM backup_slots WHERE owner_account = ?1",
                params![caller.account],
                |r| r.get(0),
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let total_count: i64 = tx
            .query_row("SELECT COUNT(*) FROM backup_slots", [], |r| r.get(0))
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if acct_count >= MAX_BACKUP_SLOTS_PER_ACCOUNT || total_count >= MAX_TOTAL_BACKUP_SLOTS {
            return Err(StatusCode::INSUFFICIENT_STORAGE);
        }

        tx.execute(
            "INSERT INTO backup_slots(slot_id, owner_account, revision, payload, updated_at_ms) VALUES(?1, ?2, ?3, ?4, ?5)",
            params![slot_id, caller.account, revision, data, now],
        )
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        tx.commit().map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        Ok(StatusCode::CREATED)
    })
    .await;

    match res {
        Ok(Ok(code)) | Ok(Err(code)) => code,
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

pub(crate) async fn get_backup_slot(
    State(state): State<Arc<RelayState>>,
    Path(slot_id): Path<String>,
    headers: HeaderMap,
) -> Response {
    if !state.subsystem_health().sia {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&slot_id, 64) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let target = format!("/v1/backup/slots/{slot_id}");
    let caller = match verify_and_consume_proof_async(
        state.clone(),
        &headers,
        "GET",
        target,
        Bytes::new(),
    )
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
        let row: Option<(String, i64, Vec<u8>)> = db
            .query_row(
                "SELECT owner_account, revision, payload FROM backup_slots WHERE slot_id = ?1",
                params![slot_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        match row {
            None => Err(StatusCode::NOT_FOUND),
            Some((owner, rev, payload)) if owner == caller.account => Ok((rev, payload)),
            Some(_) => Err(StatusCode::FORBIDDEN),
        }
    })
    .await;

    match res {
        Ok(Ok((rev, payload))) => (
            StatusCode::OK,
            [
                (header::CONTENT_TYPE, "application/octet-stream".to_string()),
                (
                    header::HeaderName::from_static("x-haydn-backup-revision"),
                    rev.to_string(),
                ),
            ],
            payload,
        )
            .into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

pub(crate) async fn delete_backup_slot(
    State(state): State<Arc<RelayState>>,
    Path(slot_id): Path<String>,
    headers: HeaderMap,
) -> StatusCode {
    if !state.subsystem_health().sia {
        return StatusCode::SERVICE_UNAVAILABLE;
    }
    if !is_valid_hex_id(&slot_id, 64) {
        return StatusCode::BAD_REQUEST;
    }
    let target = format!("/v1/backup/slots/{slot_id}");
    let caller = match verify_and_consume_proof_async(
        state.clone(),
        &headers,
        "DELETE",
        target,
        Bytes::new(),
    )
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
        let owner: Option<String> = db
            .query_row(
                "SELECT owner_account FROM backup_slots WHERE slot_id = ?1",
                params![slot_id],
                |r| r.get(0),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        match owner {
            None => Err(StatusCode::NOT_FOUND),
            Some(o) if o != caller.account => Err(StatusCode::FORBIDDEN),
            Some(_) => {
                db.execute(
                    "DELETE FROM backup_slots WHERE slot_id = ?1 AND owner_account = ?2",
                    params![slot_id, caller.account],
                )
                .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
                Ok(StatusCode::NO_CONTENT)
            }
        }
    })
    .await;

    match res {
        Ok(Ok(code)) | Ok(Err(code)) => code,
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

/// Layer 3 opt-in encrypted message archive chunks: strictly owner-only GET/PUT/DELETE,
/// random client-chosen object IDs, fixed-size padded AES-256-GCM ciphertext, zero metadata.
pub(crate) async fn put_backup_chunk(
    State(state): State<Arc<RelayState>>,
    Path(object_id): Path<String>,
    headers: HeaderMap,
    body: Bytes,
) -> StatusCode {
    if !state.subsystem_health().sia {
        return StatusCode::SERVICE_UNAVAILABLE;
    }
    if !is_valid_hex_id(&object_id, 64) || body.is_empty() || body.len() > MAX_BACKUP_CHUNK_BYTES {
        return StatusCode::BAD_REQUEST;
    }
    let target = format!("/v1/backup/chunks/{object_id}");
    let caller = match verify_and_consume_proof_async(
        state.clone(),
        &headers,
        "PUT",
        target,
        body.clone(),
    )
    .await
    {
        Ok(v) => v,
        Err(code) => return code,
    };

    let data = body.to_vec();
    let res = tokio::task::spawn_blocking(move || {
        let now = now_ms();
        let exp = now.saturating_add(BACKUP_CHUNK_TTL_MS) as i64;
        let mut db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
        let tx = db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let _ = tx.execute(
            "DELETE FROM backup_chunks WHERE expires_at_ms < ?1",
            params![now as i64],
        );

        let existing: Option<(String, Vec<u8>)> = tx
            .query_row(
                "SELECT owner_account, data FROM backup_chunks WHERE object_id = ?1",
                params![object_id],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if let Some((owner, prev)) = existing {
            return if owner == caller.account && prev == data {
                Ok(StatusCode::OK)
            } else {
                Err(StatusCode::CONFLICT)
            };
        }

        let (acct_cnt, acct_bytes): (i64, i64) = tx
            .query_row(
                "SELECT COUNT(*), COALESCE(SUM(LENGTH(data)), 0) FROM backup_chunks WHERE owner_account = ?1",
                params![caller.account],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let (tot_cnt, tot_bytes): (i64, i64) = tx
            .query_row(
                "SELECT COUNT(*), COALESCE(SUM(LENGTH(data)), 0) FROM backup_chunks",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let add_len = data.len() as i64;
        if acct_cnt >= MAX_BACKUP_CHUNKS_PER_ACCOUNT
            || acct_bytes.saturating_add(add_len) > MAX_BACKUP_CHUNK_BYTES_PER_ACCOUNT
            || tot_cnt >= MAX_TOTAL_BACKUP_CHUNKS
            || tot_bytes.saturating_add(add_len) > MAX_TOTAL_BACKUP_CHUNK_BYTES
        {
            return Err(StatusCode::INSUFFICIENT_STORAGE);
        }

        tx.execute(
            "INSERT INTO backup_chunks(object_id, owner_account, data, expires_at_ms) VALUES(?1, ?2, ?3, ?4)",
            params![object_id, caller.account, data, exp],
        )
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        tx.commit().map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        Ok(StatusCode::CREATED)
    })
    .await;

    match res {
        Ok(Ok(code)) | Ok(Err(code)) => code,
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

pub(crate) async fn get_backup_chunk(
    State(state): State<Arc<RelayState>>,
    Path(object_id): Path<String>,
    headers: HeaderMap,
) -> Response {
    if !state.subsystem_health().sia {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&object_id, 64) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let target = format!("/v1/backup/chunks/{object_id}");
    let caller = match verify_and_consume_proof_async(
        state.clone(),
        &headers,
        "GET",
        target,
        Bytes::new(),
    )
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
        let row: Option<(String, Vec<u8>)> = db
            .query_row(
                "SELECT owner_account, data FROM backup_chunks WHERE object_id = ?1 AND expires_at_ms >= ?2",
                params![object_id, now],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        match row {
            None => Err(StatusCode::NOT_FOUND),
            Some((owner, data)) if owner == caller.account => Ok(data),
            Some(_) => Err(StatusCode::FORBIDDEN),
        }
    })
    .await;

    match res {
        Ok(Ok(data)) => (
            StatusCode::OK,
            [(header::CONTENT_TYPE, "application/octet-stream")],
            data,
        )
            .into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

pub(crate) async fn delete_backup_chunk(
    State(state): State<Arc<RelayState>>,
    Path(object_id): Path<String>,
    headers: HeaderMap,
) -> StatusCode {
    if !state.subsystem_health().sia {
        return StatusCode::SERVICE_UNAVAILABLE;
    }
    if !is_valid_hex_id(&object_id, 64) {
        return StatusCode::BAD_REQUEST;
    }
    let target = format!("/v1/backup/chunks/{object_id}");
    let caller = match verify_and_consume_proof_async(
        state.clone(),
        &headers,
        "DELETE",
        target,
        Bytes::new(),
    )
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
        let owner: Option<String> = db
            .query_row(
                "SELECT owner_account FROM backup_chunks WHERE object_id = ?1",
                params![object_id],
                |r| r.get(0),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        match owner {
            None => Err(StatusCode::NOT_FOUND),
            Some(o) if o != caller.account => Err(StatusCode::FORBIDDEN),
            Some(_) => {
                db.execute(
                    "DELETE FROM backup_chunks WHERE object_id = ?1 AND owner_account = ?2",
                    params![object_id, caller.account],
                )
                .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
                Ok(StatusCode::NO_CONTENT)
            }
        }
    })
    .await;

    match res {
        Ok(Ok(code)) | Ok(Err(code)) => code,
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR,
    }
}
