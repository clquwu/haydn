use crate::*;

#[derive(Serialize)]
struct TurnCredentialsResponse {
    urls: Vec<String>,
    username: String,
    credential: String,
    ttl_seconds: u64,
}

pub(crate) async fn issue_turn_credentials(
    State(state): State<Arc<RelayState>>,
    headers: HeaderMap,
) -> Response {
    use base64::Engine as _;
    if !state.subsystem_health().turn
        || state.config.turn_secret.is_empty()
        || state.config.turn_urls.is_empty()
    {
        return StatusCode::SERVICE_UNAVAILABLE.into_response();
    }
    let caller = match verify_and_consume_proof_async(
        state.clone(),
        &headers,
        "GET",
        "/v1/turn/credentials".into(),
        Bytes::new(),
    )
    .await
    {
        Ok(c) => c,
        Err(code) => return code.into_response(),
    };
    let now_secs = now_ms() / 1000;
    // Audit M-20: enforce per-account TURN credential issuance budget (max 6 per 10-min window)!
    {
        let Ok(mut rate) = state.turn_rate.lock() else {
            return StatusCode::SERVICE_UNAVAILABLE.into_response();
        };
        let cutoff = now_secs.saturating_sub(TURN_CREDENTIAL_TTL_SECS);
        let entry = rate.entry(caller.account).or_default();
        entry.retain(|&ts| ts > cutoff);
        if entry.len() >= MAX_TURN_ISSUANCES_PER_WINDOW {
            return StatusCode::TOO_MANY_REQUESTS.into_response();
        }
        entry.push(now_secs);
        if rate.len() > 4096 {
            rate.retain(|_, v| {
                v.retain(|&ts| ts > cutoff);
                !v.is_empty()
            });
        }
    }
    let expiry = now_secs + TURN_CREDENTIAL_TTL_SECS;
    let mut rand_bytes = [0u8; 16];
    OsRng.fill_bytes(&mut rand_bytes);
    let rand_tag = hex::encode(rand_bytes);
    let username = format!("{expiry}:{rand_tag}");

    let Ok(mut mac) = HmacSha1::new_from_slice(state.config.turn_secret.as_bytes()) else {
        return StatusCode::INTERNAL_SERVER_ERROR.into_response();
    };
    mac.update(username.as_bytes());
    let credential = base64::engine::general_purpose::STANDARD.encode(mac.finalize().into_bytes());

    Json(TurnCredentialsResponse {
        urls: state.config.turn_urls.clone(),
        username,
        credential,
        ttl_seconds: TURN_CREDENTIAL_TTL_SECS,
    })
    .into_response()
}

