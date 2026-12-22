//! Frozen Haydn identity namespace, deployment IDs, and protocol limits.
//!
//! Do not alter these constants after beta accounts exist.

/// Permanent ASCII application identity namespace for Haydn (`<= 64` ASCII chars).
/// Domain-separated from Quorum (`quorum.account.v2`).
pub const HAYDN_IDENTITY_NAMESPACE: &str = "chat.haydn.account.v1";

/// `SHA-256("chat.haydn.deployment.beta.v1")` — Android Closed Beta deployment ID.
pub const HAYDN_DEPLOYMENT_BETA_V1: [u8; 32] = [
    0xba, 0x3b, 0xa0, 0x7f, 0xf2, 0xd7, 0xa0, 0x5e,
    0xb3, 0xdc, 0x5d, 0xb2, 0x59, 0x45, 0x1a, 0x82,
    0xa2, 0x0d, 0x00, 0xac, 0x9a, 0x3e, 0xee, 0xd3,
    0x98, 0x0d, 0x1c, 0xef, 0x3e, 0xc8, 0xfb, 0x80,
];

/// `SHA-256("chat.haydn.deployment.local-test.v1")` — isolated local test deployment ID.
pub const HAYDN_DEPLOYMENT_LOCAL_TEST_V1: [u8; 32] = [
    0x32, 0x04, 0x4e, 0x50, 0x67, 0xae, 0x91, 0x35,
    0x84, 0x45, 0xc5, 0xc2, 0x48, 0x74, 0xee, 0x58,
    0xab, 0x92, 0x5d, 0x49, 0x25, 0x05, 0xf5, 0x2f,
    0xad, 0xaf, 0x46, 0x67, 0xbb, 0x7c, 0x11, 0x29,
];

/// Current encrypted application event envelope schema version.
pub const EVENT_ENVELOPE_VERSION: u16 = 1;

/// Maximum unretired send operations permitted by `coppice-client` snapshot extension 4.
pub const COPPICE_MAX_UNRETIRED_SENDS: usize = 4096;

/// Soft watermark to trigger prefix retirement before hitting the 4,096 hard limit.
pub const HAYDN_RETIRE_SOFT_LIMIT: usize = 3584;

/// Maximum single introduction message size in bytes (512 B text-only, no media/links).
pub const MAX_INTRO_TEXT_BYTES: usize = 512;

/// Maximum encoded `HaydnEvent` JSON size in bytes that safely fits inside Quilibrium Dispatch's
/// 64,000-byte bundle cap after Coppice AEAD + Falcon signature + envelope framing overhead (Audit R7-M10).
pub const HAYDN_MAX_TRANSPORT_EVENT_BYTES: usize = 32 * 1024;

/// Maximum UTF-8 byte length for a single text/edit message body (leaves headroom for JSON framing).
pub const HAYDN_MAX_TEXT_BODY_BYTES: usize = 28 * 1024;

#[cfg(test)]
mod tests {
    use super::*;
    use sha2::{Digest, Sha256};

    #[test]
    fn deployment_ids_match_frozen_sha256_derivations() {
        let beta = Sha256::digest(b"chat.haydn.deployment.beta.v1");
        assert_eq!(beta.as_slice(), &HAYDN_DEPLOYMENT_BETA_V1);

        let local = Sha256::digest(b"chat.haydn.deployment.local-test.v1");
        assert_eq!(local.as_slice(), &HAYDN_DEPLOYMENT_LOCAL_TEST_V1);

        assert_ne!(HAYDN_DEPLOYMENT_BETA_V1, [0u8; 32]);
        assert_ne!(HAYDN_DEPLOYMENT_LOCAL_TEST_V1, [0u8; 32]);
        assert_ne!(HAYDN_DEPLOYMENT_BETA_V1, HAYDN_DEPLOYMENT_LOCAL_TEST_V1);
        assert!(HAYDN_IDENTITY_NAMESPACE.len() <= 64);
        assert!(HAYDN_IDENTITY_NAMESPACE
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b".-_".contains(&b)));
    }
}
