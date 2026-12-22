use haydn_relay::{RelayConfig, RelayState};
use std::net::SocketAddr;
use std::path::PathBuf;

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let mut listen: SocketAddr = "127.0.0.1:8787".parse()?;
    let mut data_dir = PathBuf::from("./haydn-relay-data");
    let mut operator = "haydn-local-op".to_string();
    let mut public_origin: Option<String> = std::env::var("HAYDN_PUBLIC_ORIGIN").ok().filter(|s| !s.trim().is_empty());
    let mut attestation_quote_file: Option<PathBuf> = std::env::var("HAYDN_ATTESTATION_QUOTE_FILE")
        .ok()
        .filter(|s| !s.trim().is_empty())
        .map(PathBuf::from);
    let mut test_mode = false;

    let mut args = std::env::args().skip(1);
    while let Some(flag) = args.next() {
        match flag.as_str() {
            "--listen" => listen = args.next().ok_or("missing --listen value")?.parse()?,
            "--data-dir" => data_dir = PathBuf::from(args.next().ok_or("missing --data-dir value")?),
            "--operator" => operator = args.next().ok_or("missing --operator value")?,
            "--public-origin" => public_origin = Some(args.next().ok_or("missing --public-origin value")?),
            "--attestation-quote-file" => {
                attestation_quote_file = Some(PathBuf::from(args.next().ok_or("missing --attestation-quote-file value")?));
            }
            "--test-deployment" => test_mode = true,
            other => return Err(format!("unknown flag: {other}").into()),
        }
    }

    let mut config = if test_mode {
        RelayConfig::local_test(data_dir, operator)
    } else {
        RelayConfig::beta(data_dir, operator)
    };
    // Audit R4-M04 / R5-M03: require explicit canonical --public-origin / HAYDN_PUBLIC_ORIGIN unless binding loopback!
    let resolved_origin = if let Some(origin) = public_origin {
        haydn_relay::canonicalize_origin_authority(&origin)?
    } else if listen.ip().is_loopback() {
        haydn_relay::canonicalize_origin_authority(&listen.to_string())?
    } else {
        return Err(
            "non-loopback relay requires explicit --public-origin or HAYDN_PUBLIC_ORIGIN (e.g. op1.haydn.example)".into(),
        );
    };
    config = config
        .with_public_origin(resolved_origin)
        .with_attestation_quote_path(attestation_quote_file);
    if let Ok(gif_provider) = std::env::var("HAYDN_GIF_PROVIDER") {
        config = config.with_gif_provider(gif_provider);
    }
    config = config.with_gif_api_key(std::env::var("HAYDN_GIF_API_KEY").ok());
    if let Ok(ohttp_raw) = std::env::var("HAYDN_OHTTP_ALLOWED_TARGETS") {
        let targets: Vec<String> = ohttp_raw
            .split(',')
            .map(|s| s.trim().trim_end_matches('/').to_string())
            .filter(|s| !s.is_empty())
            .collect();
        if !targets.is_empty() {
            config = config.with_ohttp_allowed_targets(targets);
        }
    }

    // Provision TURN from operator environment variables (never hardcoded in Beta — Audit M-09)
    if let (Ok(secret), Ok(urls_raw)) = (
        std::env::var("HAYDN_TURN_SECRET"),
        std::env::var("HAYDN_TURN_URLS"),
    ) {
        let urls: Vec<String> = urls_raw
            .split(',')
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .collect();
        if !secret.trim().is_empty() && !urls.is_empty() {
            config = config.with_turn(secret.trim(), urls);
        }
    }
    if let Ok(turn_probe) = std::env::var("HAYDN_TURN_HEALTH_ADDR") {
        if !turn_probe.trim().is_empty() {
            config = config.with_turn_health_addr(turn_probe);
        }
    }

    // Optional per-subsystem disable switches for 2x server partial-failover deployments
    let mut svc = config.initial_services.clone();
    if std::env::var("HAYDN_SVC_QUIL_ANCHOR").as_deref() == Ok("0") {
        svc.quil_anchor = false;
    }
    if std::env::var("HAYDN_SVC_SIA").as_deref() == Ok("0") {
        svc.sia = false;
    }
    if std::env::var("HAYDN_SVC_TURN").as_deref() == Ok("0") {
        svc.turn = false;
    }
    if std::env::var("HAYDN_SVC_WAKE").as_deref() == Ok("0") {
        svc.wake = false;
    }
    config = config.with_services(svc);

    let state = RelayState::open(config)?;
    // Audit R8-M21 / R8-M22: probe TURN reachability independently of DB maintenance on a dedicated bounded task!
    state.probe_turn_health().await;
    let turn_probe_state = state.clone();
    tokio::spawn(async move {
        let mut interval = tokio::time::interval(std::time::Duration::from_secs(30));
        interval.tick().await;
        loop {
            interval.tick().await;
            turn_probe_state.probe_turn_health().await;
        }
    });
    // Audit R4-M08/M-09: background periodic retention + replica GC task (every 5 minutes)
    let maint_state = state.clone();
    tokio::spawn(async move {
        let mut interval = tokio::time::interval(std::time::Duration::from_secs(300));
        interval.tick().await;
        loop {
            interval.tick().await;
            let s = maint_state.clone();
            if tokio::task::spawn_blocking(move || s.run_maintenance()).await.is_err() {
                maint_state.mark_maintenance_task_failed();
            }
        }
    });
    let listener = tokio::net::TcpListener::bind(listen).await?;
    eprintln!("haydn-relay listening on http://{listen}");
    haydn_relay::serve(listener, state).await?;
    Ok(())
}
