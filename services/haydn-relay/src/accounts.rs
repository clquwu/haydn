use crate::*;

pub(crate) async fn publish_statement(
    State(state): State<Arc<RelayState>>,
    Path(account_id): Path<String>,
    Json(stmt): Json<AccountStatement>,
) -> StatusCode {
    if !state.subsystem_health().quil_anchor {
        return StatusCode::SERVICE_UNAVAILABLE;
    }
    if !is_valid_hex_id(&account_id, 64) {
        return StatusCode::BAD_REQUEST;
    }
    if hex::encode(stmt.account_id()) != account_id {
        return StatusCode::BAD_REQUEST;
    }
    let Ok(permit) = state.auth_semaphore.clone().try_acquire_owned() else {
        return StatusCode::SERVICE_UNAVAILABLE;
    };

    let res = tokio::task::spawn_blocking(move || {
        let _permit = permit;
        state.verify_statement(&stmt)?;
        let digest = stmt.digest().map_err(|_| StatusCode::BAD_REQUEST)?;
        let digest_hex = hex::encode(digest);
        let stmt_json =
            serde_json::to_string(&stmt).map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
        let rev_i64 = i64::try_from(stmt.revision).map_err(|_| StatusCode::BAD_REQUEST)?;

        // Audit R3-H03 / H-07: IMMEDIATE transaction enforcing global + per-account quotas across ALL revisions!
        let mut db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let tx = db
            .transaction_with_behavior(TransactionBehavior::Immediate)
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;

        let latest: Option<(i64, String, String)> = tx
            .query_row(
                "SELECT revision, digest, statement_json FROM account_statements WHERE account_id = ?1 ORDER BY revision DESC LIMIT 1",
                params![account_id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
            )
            .optional()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;

        // Audit Neon H-02 / Codex M-05: detect 1-for-1 stolen-phone replacements as revocations too!
        let is_revocation = match &latest {
            Some((_, _, prev_json)) => serde_json::from_str::<AccountStatement>(prev_json)
                .map(|prev| {
                    prev.devices.iter().any(|old_d| {
                        !stmt
                            .devices
                            .iter()
                            .any(|new_d| new_d.public_key == old_d.public_key)
                    })
                })
                .unwrap_or(false),
            None => false,
        };

        match latest {
            None => {
                if stmt.revision != 1 {
                    return Err(StatusCode::CONFLICT);
                }
            }
            Some((prev_rev, prev_digest, _)) => {
                if stmt.revision == prev_rev as u64 {
                    return Ok(if digest_hex == prev_digest {
                        StatusCode::OK
                    } else {
                        StatusCode::CONFLICT
                    });
                }
                if stmt.revision != (prev_rev as u64).saturating_add(1)
                    || hex::encode(stmt.previous) != prev_digest
                {
                    return Err(StatusCode::CONFLICT);
                }
            }
        }

        let total: i64 = tx
            .query_row("SELECT COUNT(*) FROM account_statements", [], |r| r.get(0))
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let acct_total: i64 = tx
            .query_row(
                "SELECT COUNT(*) FROM account_statements WHERE account_id = ?1",
                params![account_id],
                |r| r.get(0),
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;

        // Reserve dedicated revocation headroom so revoking a compromised device ALWAYS succeeds!
        let global_cap = if is_revocation {
            MAX_TOTAL_STATEMENTS + 1024
        } else {
            MAX_TOTAL_STATEMENTS
        };
        let acct_cap = if is_revocation {
            MAX_STATEMENTS_PER_ACCOUNT + REVOCATION_STATEMENT_RESERVE
        } else {
            MAX_STATEMENTS_PER_ACCOUNT
        };
        if total >= global_cap || acct_total >= acct_cap {
            return Err(StatusCode::INSUFFICIENT_STORAGE);
        }

        tx.execute(
            "INSERT INTO account_statements(account_id, revision, digest, statement_json, created_at_ms) VALUES(?1, ?2, ?3, ?4, ?5)",
            params![account_id, rev_i64, digest_hex, stmt_json, now_ms() as i64],
        )
        .map_err(|_| StatusCode::CONFLICT)?;
        tx.commit().map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        Ok(StatusCode::CREATED)
    })
    .await;

    match res {
        Ok(Ok(code)) | Ok(Err(code)) => code,
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR,
    }
}

pub(crate) async fn latest_statement(
    State(state): State<Arc<RelayState>>,
    Path(account_id): Path<String>,
) -> Response {
    if !state.subsystem_health().quil_anchor {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&account_id, 64) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let res = tokio::task::spawn_blocking(move || {
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        db.query_row(
            "SELECT statement_json FROM account_statements WHERE account_id = ?1 ORDER BY revision DESC LIMIT 1",
            params![account_id],
            |r| r.get::<_, String>(0),
        )
        .optional()
        .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)
    })
    .await;

    match res {
        Ok(Ok(Some(json))) => (
            StatusCode::OK,
            [(header::CONTENT_TYPE, "application/json")],
            json,
        )
            .into_response(),
        Ok(Ok(None)) => StatusCode::NOT_FOUND.into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}

#[derive(Deserialize)]
pub(crate) struct StatementQuery {
    from_revision: Option<u64>,
}

pub(crate) async fn list_statements(
    State(state): State<Arc<RelayState>>,
    Path(account_id): Path<String>,
    Query(q): Query<StatementQuery>,
) -> Response {
    if !state.subsystem_health().quil_anchor {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    if !is_valid_hex_id(&account_id, 64) {
        return StatusCode::BAD_REQUEST.into_response();
    }
    let Ok(from_rev) = i64::try_from(q.from_revision.unwrap_or(1)) else {
        return StatusCode::BAD_REQUEST.into_response();
    };
    let res = tokio::task::spawn_blocking(move || {
        let db = state
            .db
            .lock()
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let mut stmt = db
            .prepare(
                "SELECT statement_json FROM account_statements WHERE account_id = ?1 AND revision >= ?2 ORDER BY revision ASC LIMIT 64",
            )
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let mapped = stmt
            .query_map(params![account_id, from_rev], |r| {
                let s: String = r.get(0)?;
                Ok(s)
            })
            .map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
        let mut rows = Vec::new();
        let mut total_bytes = 2usize;
        for item in mapped {
            let s = item.map_err(|_| StatusCode::SERVICE_UNAVAILABLE)?;
            let v: serde_json::Value =
                serde_json::from_str(&s).map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
            // Audit R4-M10: measure actual serialized JSON bytes strictly <= 768 KiB!
            let serialized_len = serde_json::to_vec(&v)
                .map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?
                .len()
                .saturating_add(1);
            if !rows.is_empty()
                && total_bytes.saturating_add(serialized_len) > MAX_STATEMENT_PAGE_BYTES
            {
                break;
            }
            total_bytes = total_bytes.saturating_add(serialized_len);
            rows.push(v);
        }
        Ok::<Vec<serde_json::Value>, StatusCode>(rows)
    })
    .await;

    match res {
        Ok(Ok(rows)) => Json(rows).into_response(),
        Ok(Err(code)) => code.into_response(),
        Err(_) => StatusCode::INTERNAL_SERVER_ERROR.into_response(),
    }
}
