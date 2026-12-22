use haydn_relay::{GifSearchResponse, RelayConfig, RelayState};
use reqwest::StatusCode;
use tempfile::TempDir;

async fn spawn_relay() -> (TempDir, String, tokio::task::JoinHandle<()>) {
    let dir = tempfile::tempdir().expect("tempdir");
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0")
        .await
        .expect("bind");
    let addr = listener.local_addr().expect("addr");
    let origin = format!("http://{addr}");
    let cfg = RelayConfig::local_test(dir.path().to_path_buf(), "gif-test")
        .with_public_origin(addr.to_string());
    let state = RelayState::open(cfg).expect("open relay");
    let handle = tokio::spawn(async move {
        let _ = haydn_relay::serve(listener, state).await;
    });
    (dir, origin, handle)
}

#[tokio::test]
async fn local_gif_trending_search_and_media_endpoints_work_offline() {
    let (_dir, origin, handle) = spawn_relay().await;
    let client = reqwest::Client::new();

    let trending: GifSearchResponse = client
        .get(format!("{origin}/v1/gifs/trending"))
        .send()
        .await
        .expect("trending")
        .error_for_status()
        .expect("200")
        .json()
        .await
        .expect("json");
    assert_eq!(trending.provider, "local");
    assert!(trending.proxied);
    assert_eq!(trending.items.len(), 6);

    let search: GifSearchResponse = client
        .get(format!("{origin}/v1/gifs/search?q=party&limit=10"))
        .send()
        .await
        .expect("search")
        .error_for_status()
        .expect("200")
        .json()
        .await
        .expect("json");
    assert_eq!(search.items.len(), 1);
    assert_eq!(search.items[0].id, "party");
    assert_eq!(search.items[0].media_url, "/v1/gifs/local/party.gif");

    let gif_resp = client
        .get(format!("{origin}{}", search.items[0].media_url))
        .send()
        .await
        .expect("local gif");
    assert_eq!(gif_resp.status(), StatusCode::OK);
    assert_eq!(
        gif_resp
            .headers()
            .get("content-type")
            .and_then(|v| v.to_str().ok()),
        Some("image/gif")
    );
    assert_eq!(
        gif_resp
            .headers()
            .get("x-content-type-options")
            .and_then(|v| v.to_str().ok()),
        Some("nosniff")
    );
    let bytes = gif_resp.bytes().await.expect("bytes");
    assert!(bytes.starts_with(b"GIF89a"));
    assert!(bytes.windows(11).any(|w| w == b"NETSCAPE2.0"));
    assert!(bytes.ends_with(&[0x3B]));

    let missing = client
        .get(format!("{origin}/v1/gifs/local/missing.gif"))
        .send()
        .await
        .expect("missing");
    assert_eq!(missing.status(), StatusCode::NOT_FOUND);

    handle.abort();
}

#[tokio::test]
async fn gif_media_proxy_rejects_ssrf_and_fails_closed_without_api_key() {
    let (_dir, origin, handle) = spawn_relay().await;
    let client = reqwest::Client::new();

    for (raw, allowed_statuses) in [
        ("http%3A%2F%2F127.0.0.1%3A8787%2Fv1%2Fhealth", [StatusCode::FORBIDDEN, StatusCode::BAD_REQUEST]),
        ("https%3A%2F%2F127.0.0.1%2Fsecret.gif", [StatusCode::FORBIDDEN, StatusCode::BAD_REQUEST]),
        ("https%3A%2F%2F169.254.169.254%2Flatest%2Fmeta-data%2F", [StatusCode::FORBIDDEN, StatusCode::BAD_REQUEST]),
        ("https%3A%2F%2Fevil.example%2Ftracker.gif", [StatusCode::FORBIDDEN, StatusCode::BAD_REQUEST]),
        ("https%3A%2F%2Fmedia.tenor.com.evil.example%2Fa.gif", [StatusCode::FORBIDDEN, StatusCode::BAD_REQUEST]),
        ("not-a-url", [StatusCode::BAD_REQUEST, StatusCode::FORBIDDEN]),
    ] {
        let resp = client
            .get(format!("{origin}/v1/gifs/media?url={raw}"))
            .send()
            .await
            .expect("ssrf check");
        assert!(
            allowed_statuses.contains(&resp.status()),
            "expected {allowed_statuses:?} for {raw}, got {}",
            resp.status()
        );
    }

    // Valid allowlisted URL without HAYDN_GIF_API_KEY must return 503 without dialing the internet.
    let resp = client
        .get(format!(
            "{origin}/v1/gifs/media?url=https%3A%2F%2Fmedia.tenor.com%2Fabc%2Fdemo.gif"
        ))
        .send()
        .await
        .expect("no-key check");
    assert_eq!(resp.status(), StatusCode::SERVICE_UNAVAILABLE);

    handle.abort();
}
