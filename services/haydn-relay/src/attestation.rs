//! Remote attestation & reproducible build identity endpoint (`GET /v1/attestation`).
//!
//! Honesty rule: NEVER forge or simulate hardware enclave quotes. When running outside a
//! configured TEE (AWS Nitro Enclave / AMD SEV-SNP / Intel TDX), `mode` is explicitly
//! `"software_unattested"` with empty `pcr0_hex` and `quote_b64`.

use crate::*;

#[derive(Debug, Clone, Deserialize)]
struct ConfiguredTeeQuote {
    mode: String,
    pcr0_hex: String,
    quote_b64: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AttestationDocument {
    pub schema_version: u32,
    pub mode: String,
    pub operator: String,
    pub public_origin: String,
    pub binary_sha256: String,
    pub source_repo: String,
    pub no_log_policy: String,
    pub pcr0_hex: String,
    pub quote_b64: String,
    pub generated_at_ms: u64,
}

pub(crate) fn compute_current_binary_sha256() -> String {
    std::env::current_exe()
        .ok()
        .and_then(|p| std::fs::read(p).ok())
        .map(|bytes| hex::encode(Sha256::digest(&bytes)))
        .unwrap_or_default()
}

pub(crate) fn load_tee_quote_if_configured(path: Option<&PathBuf>) -> Option<(String, String, String)> {
    let p = path?;
    let raw = std::fs::read_to_string(p).ok()?;
    let parsed: ConfiguredTeeQuote = serde_json::from_str(&raw).ok()?;
    let mode = parsed.mode.trim().to_ascii_lowercase();
    if !matches!(mode.as_str(), "aws_nitro_enclave" | "amd_sev_snp" | "intel_tdx") {
        return None;
    }
    let pcr0 = parsed.pcr0_hex.trim().to_ascii_lowercase();
    let quote = parsed.quote_b64.trim().to_string();
    if pcr0.len() < 64
        || pcr0.len() > 128
        || !pcr0.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
        || quote.is_empty()
        || quote.len() > 64 * 1024
    {
        return None;
    }
    Some((mode, pcr0, quote))
}

pub(crate) async fn get_attestation(State(state): State<Arc<RelayState>>) -> Json<AttestationDocument> {
    let (mode, pcr0_hex, quote_b64) = load_tee_quote_if_configured(state.config.attestation_quote_path.as_ref())
        .unwrap_or_else(|| ("software_unattested".to_string(), String::new(), String::new()));
    Json(AttestationDocument {
        schema_version: 1,
        mode,
        operator: state.config.operator_name.clone(),
        public_origin: state.config.public_origin.clone(),
        binary_sha256: state.binary_sha256.clone(),
        source_repo: "https://github.com/haydn-chat/haydn".to_string(),
        no_log_policy: "zero_request_body_token_ip_account_logging".to_string(),
        pcr0_hex,
        quote_b64,
        generated_at_ms: now_ms(),
    })
}
