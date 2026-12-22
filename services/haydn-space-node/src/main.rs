use haydn_space_node::server::{build_router, SpaceNodeConfig, SpaceNodeState};
use haydn_space_node::sfu::SfuConfig;
use std::net::SocketAddr;
use std::path::PathBuf;

#[tokio::main]
async fn main() {
    let mut listen = "127.0.0.1:8788".to_string();
    let mut public_origin = "http://127.0.0.1:8788".to_string();
    let mut operator = "haydn-space-local".to_string();
    let mut data_dir = PathBuf::from("./haydn-space-data");
    let mut allow_test_deployment = false;
    let mut sfu_url: Option<String> = None;
    let mut sfu_api_key: Option<String> = None;
    let mut sfu_api_secret: Option<String> = None;
    let mut quil_node_addr: Option<String> = None;
    let mut quil_peer_id: Option<String> = None;
    let mut enable_mainnet_anchor_broadcast = false;

    let args: Vec<String> = std::env::args().collect();
    let mut i = 1;
    while i < args.len() {
        match args[i].as_str() {
            "--listen" if i + 1 < args.len() => {
                listen = args[i + 1].clone();
                i += 2;
            }
            "--public-origin" if i + 1 < args.len() => {
                public_origin = args[i + 1].clone();
                i += 2;
            }
            "--operator" if i + 1 < args.len() => {
                operator = args[i + 1].clone();
                i += 2;
            }
            "--data-dir" if i + 1 < args.len() => {
                data_dir = PathBuf::from(&args[i + 1]);
                i += 2;
            }
            "--allow-test-deployment" => {
                allow_test_deployment = true;
                i += 1;
            }
            "--sfu-url" if i + 1 < args.len() => {
                sfu_url = Some(args[i + 1].clone());
                i += 2;
            }
            "--sfu-api-key" if i + 1 < args.len() => {
                sfu_api_key = Some(args[i + 1].clone());
                i += 2;
            }
            "--sfu-api-secret" if i + 1 < args.len() => {
                sfu_api_secret = Some(args[i + 1].clone());
                i += 2;
            }
            "--quil-node-addr" if i + 1 < args.len() => {
                quil_node_addr = Some(args[i + 1].clone());
                i += 2;
            }
            "--quil-peer-id" if i + 1 < args.len() => {
                quil_peer_id = Some(args[i + 1].clone());
                i += 2;
            }
            "--enable-mainnet-anchor-broadcast" => {
                enable_mainnet_anchor_broadcast = true;
                i += 1;
            }
            _ => i += 1,
        }
    }

    // Also allow SFU secrets from env vars so they are not exposed in process argv.
    if sfu_url.is_none() {
        sfu_url = std::env::var("HAYDN_SFU_URL").ok().filter(|s| !s.is_empty());
    }
    if sfu_api_key.is_none() {
        sfu_api_key = std::env::var("HAYDN_SFU_API_KEY").ok().filter(|s| !s.is_empty());
    }
    if sfu_api_secret.is_none() {
        sfu_api_secret = std::env::var("HAYDN_SFU_API_SECRET").ok().filter(|s| !s.is_empty());
    }

    let mut cfg = SpaceNodeConfig::local_beta(
        operator,
        public_origin,
        data_dir,
        16 * 1024 * 1024,
    );
    cfg.allow_test_deployment = allow_test_deployment;
    match (sfu_url, sfu_api_key, sfu_api_secret) {
        (Some(url), Some(key), Some(secret)) => {
            let trimmed_url = url.trim();
            let valid_url = trimmed_url.starts_with("wss://")
                || (allow_test_deployment
                    && (trimmed_url.starts_with("ws://127.0.0.1")
                        || trimmed_url.starts_with("ws://localhost")));
            assert!(
                valid_url,
                "SFU URL must use wss:// (ws://127.0.0.1 or ws://localhost only with --allow-test-deployment)"
            );
            assert!(
                !key.trim().is_empty() && secret.len() >= 32,
                "SFU API key must be non-empty and SFU API secret must be at least 32 bytes"
            );
            cfg.sfu = Some(SfuConfig {
                sfu_url: trimmed_url.to_string(),
                api_key: key.trim().to_string(),
                api_secret: secret,
            });
        }
        (None, None, None) => {}
        _ => panic!(
            "Incomplete SFU configuration: provide all three of SFU URL, API key, and API secret"
        ),
    }
    cfg.quil_node_addr = quil_node_addr;
    cfg.quil_peer_id = quil_peer_id;
    cfg.enable_mainnet_anchor_broadcast = enable_mainnet_anchor_broadcast;
    let state = SpaceNodeState::new(cfg).expect("initialize haydn-space-node storage");

    let app = build_router(state);
    let addr: SocketAddr = listen.parse().expect("valid listen address");
    let listener = tokio::net::TcpListener::bind(addr)
        .await
        .expect("bind space node listener");
    axum::serve(listener, app).await.expect("serve space node");
}
