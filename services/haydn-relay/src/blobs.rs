use crate::*;

pub(crate) async fn put_blob(
    State(state): State<Arc<RelayState>>,
    Path(object_id): Path<String>,
    headers: HeaderMap,
    body: Bytes,
) -> StatusCode {
    if !state.subsystem_health().sia {
        return StatusCode::SERVICE_UNAVAILABLE;
    }
    if !is_valid_hex_id(&object_id, 64) || body.is_empty() || body.len() > MAX_BLOB_BYTES {
        return StatusCode::BAD_REQUEST;
    }
    let target = format!("/v1/blobs/{object_id}");
    let caller =
        match verify_and_consume_proof_async(state.clone(), &headers, "PUT", target, body.clone())
            .await
        {
            Ok(v) => v,
            Err(code) => return code,
        };
    let res = tokio::task::spawn_blocking(move || {
        let now = now_ms();
        let expires = now + BLOB_TTL_MS;
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        ensure_account_head_current(&db, &caller.account, caller.rev, &caller.digest)?;
        let _ = db.execute("DELETE FROM blobs WHERE expires_at_ms < ?1", params![now as i64]);
        let existing: Option<Vec<u8>> = db
            .query_row(
                "SELECT data FROM blobs WHERE object_id = ?1",
                params![object_id],
                |r| r.get(0),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        if let Some(prev) = existing {
            return Ok(if prev.as_slice() == body.as_ref() {
                StatusCode::OK
            } else {
                StatusCode::CONFLICT
            });
        }
        let (used_bytes, total_rows): (i64, i64) = db
            .query_row(
                "SELECT COALESCE(SUM(LENGTH(data)), 0), COUNT(*) FROM blobs",
                [],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let (acct_bytes, acct_rows): (i64, i64) = db
            .query_row(
                "SELECT COALESCE(SUM(LENGTH(data)), 0), COUNT(*) FROM blobs WHERE owner_account = ?1",
                params![caller.account],
                |r| Ok((r.get(0)?, r.get(1)?)),
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        // Audit H-07: enforce BOTH byte quotas AND row-count ceilings!
        if total_rows >= MAX_TOTAL_BLOBS
            || acct_rows >= MAX_BLOBS_PER_ACCOUNT
            || used_bytes.saturating_add(body.len() as i64) > MAX_TOTAL_BLOB_BYTES
            || acct_bytes.saturating_add(body.len() as i64) > MAX_BLOB_BYTES_PER_ACCOUNT
        {
            return Err(StatusCode::INSUFFICIENT_STORAGE);
        }
        match db.execute(
            "INSERT INTO blobs(object_id, owner_account, data, expires_at_ms) VALUES(?1, ?2, ?3, ?4)",
            params![object_id, caller.account, body.as_ref(), expires as i64],
        ) {
            Ok(_) => Ok(StatusCode::CREATED),
            Err(_) => Err(StatusCode::CONFLICT),
        }
    })
    .await;

    match res {
        Ok(Ok(c)) | Ok(Err(c)) => c,
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

pub(crate) async fn get_blob(
    State(state): State<Arc<RelayState>>,
    Path(object_id): Path<String>,
) -> Response {
    if !state.subsystem_health().sia {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&object_id, 64) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    // Audit Neon R5-H03 / Codex R5-M04: bound concurrent unauthenticated 8 MiB blob reads!
    let Ok(read_permit) = state.blob_read_semaphore.clone().try_acquire_owned() else {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    };
    let res = tokio::task::spawn_blocking(move || {
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        db.query_row(
            "SELECT data, expires_at_ms FROM blobs WHERE object_id = ?1",
            params![object_id],
            |r| Ok((r.get::<_, Vec<u8>>(0)?, r.get::<_, i64>(1)?)),
        )
        .optional()
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)
    })
    .await;

    match res {
        // The read permit travels with the blob bytes: it bounds unauthenticated blob downloads
        // that are still being written, not just the database read, so slow downloads cannot
        // take the whole memory budget away from authenticated routes.
        Ok(Ok(Some((data, expires)))) if now_ms() <= expires as u64 => (
            StatusCode::OK,
            [(header::CONTENT_TYPE, "application/octet-stream")],
            transfer::bytes_holding(data, read_permit),
        )
            .into_response(),
        Ok(Ok(Some(_))) => StatusCode::GONE.into_response(),
        Ok(Ok(None)) => StatusCode::NOT_FOUND.into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

// --- 6. Optional Exact-Match Public Handles ---

