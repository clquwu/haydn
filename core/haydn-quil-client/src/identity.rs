//! Throwaway Falcon-512 peer identity for Quilibrium TCP 8340 handshakes
//! (`docs/private-chat-quil-client-spec.md` §1.3).
//!
//! Uses `fn-dsa 0.3.0` with `FN_DSA_LOGN_512`, `DOMAIN_NONE`, `HASH_ID_RAW`
//! (897-byte verifying key, 666-byte signature) and libp2p `PublicKey` protobuf
//! `08 05 12 81 07 <897 bytes>` (total 902 bytes).

use fn_dsa::{
    sign_key_size, signature_size, vrfy_key_size, KeyPairGenerator, KeyPairGenerator512,
    SigningKey, SigningKeyStandard, VerifyingKey, VerifyingKeyStandard, DOMAIN_NONE,
    FN_DSA_LOGN_512, HASH_ID_RAW,
};
use rand_core::OsRng;
use sha2::{Digest, Sha256};
use thiserror::Error;

/// Exact domain prefix signed over the 32-byte PQNoise handshake hash.
pub const PQNOISE_SIGN_PREFIX: &[u8] = b"quilibrium-pqnoise-static-key:";

/// Libp2p `PublicKey` protobuf prefix for KeyType = 5 (Falcon) and 897-byte key (`varint 897 = 81 07`).
pub const FALCON_PUBKEY_PROTO_PREFIX: [u8; 5] = [0x08, 0x05, 0x12, 0x81, 0x07];

pub const FALCON_PUBLIC_KEY_LEN: usize = 897;
pub const FALCON_SIGNATURE_LEN: usize = 666;
pub const FALCON_PUBKEY_PROTO_LEN: usize = 902;

#[derive(Debug, Error)]
pub enum IdentityError {
    #[error("malformed Falcon public key protobuf")]
    MalformedPublicKey,
    #[error("invalid Falcon-512 signature")]
    InvalidSignature,
    #[error("Falcon signing failed")]
    SigningFailed,
}

/// Ephemeral Falcon-512 node identity for dialing Quilibrium TCP 8340.
/// Never tied to Haydn's user account root!
pub struct FalconPeerIdentity {
    sk_bytes: Vec<u8>,
    pk_bytes: Vec<u8>,
}

impl FalconPeerIdentity {
    /// Generate a fresh throwaway Falcon-512 identity (archives accept any valid Falcon peer).
    pub fn generate() -> Self {
        let mut kg = KeyPairGenerator512::default();
        let mut sk = vec![0u8; sign_key_size(FN_DSA_LOGN_512)];
        let mut pk = vec![0u8; vrfy_key_size(FN_DSA_LOGN_512)];
        kg.keygen(FN_DSA_LOGN_512, &mut OsRng, &mut sk, &mut pk);
        debug_assert_eq!(pk.len(), FALCON_PUBLIC_KEY_LEN);
        Self {
            sk_bytes: sk,
            pk_bytes: pk,
        }
    }

    pub fn public_key_bytes(&self) -> &[u8] {
        &self.pk_bytes
    }

    /// Encode the libp2p `PublicKey` protobuf (`08 05 12 81 07 <897 B>`, 902 bytes total).
    pub fn public_key_protobuf(&self) -> Vec<u8> {
        encode_falcon_pubkey_protobuf(&self.pk_bytes)
    }

    /// Derive Base58 libp2p `PeerId` (`Qm...`, `0x12 0x20 || SHA-256(pk_proto)`).
    pub fn peer_id_base58(&self) -> String {
        peer_id_from_pubkey_protobuf(&self.public_key_protobuf())
    }

    /// Sign `"quilibrium-pqnoise-static-key:" || handshake_hash` using `DOMAIN_NONE` + `HASH_ID_RAW`.
    pub fn sign_handshake_hash(&self, handshake_hash: &[u8; 32]) -> Result<Vec<u8>, IdentityError> {
        let mut sk =
            SigningKeyStandard::decode(&self.sk_bytes).ok_or(IdentityError::SigningFailed)?;
        let mut msg = Vec::with_capacity(PQNOISE_SIGN_PREFIX.len() + 32);
        msg.extend_from_slice(PQNOISE_SIGN_PREFIX);
        msg.extend_from_slice(handshake_hash);

        let mut sig = vec![0u8; signature_size(FN_DSA_LOGN_512)];
        debug_assert_eq!(sig.len(), FALCON_SIGNATURE_LEN);
        sk.sign(&mut OsRng, &DOMAIN_NONE, &HASH_ID_RAW, &msg, &mut sig);
        Ok(sig)
    }
}

/// Encode raw 897-byte Falcon-512 verifying key into the 902-byte libp2p `PublicKey` protobuf.
pub fn encode_falcon_pubkey_protobuf(pk897: &[u8]) -> Vec<u8> {
    assert_eq!(pk897.len(), FALCON_PUBLIC_KEY_LEN);
    let mut out = Vec::with_capacity(FALCON_PUBKEY_PROTO_LEN);
    out.extend_from_slice(&FALCON_PUBKEY_PROTO_PREFIX);
    out.extend_from_slice(pk897);
    out
}

/// Decode raw 897-byte Falcon-512 verifying key from a 902-byte libp2p `PublicKey` protobuf.
pub fn decode_falcon_pubkey_protobuf(proto: &[u8]) -> Result<&[u8], IdentityError> {
    if proto.len() != FALCON_PUBKEY_PROTO_LEN || proto[..5] != FALCON_PUBKEY_PROTO_PREFIX {
        return Err(IdentityError::MalformedPublicKey);
    }
    Ok(&proto[5..])
}

/// Derive Base58 `Qm...` `PeerId` from the encoded libp2p `PublicKey` protobuf bytes.
pub fn peer_id_from_pubkey_protobuf(pk_proto: &[u8]) -> String {
    let digest = Sha256::digest(pk_proto);
    let mut multihash = [0u8; 34];
    multihash[0] = 0x12; // sha2-256
    multihash[1] = 0x20; // 32 bytes
    multihash[2..].copy_from_slice(&digest);
    bs58::encode(multihash).into_string()
}

/// Verify a peer's Falcon-512 handshake identity binding and return its verified Base58 `PeerId`.
pub fn verify_handshake_binding(
    pk_proto: &[u8],
    sig: &[u8],
    handshake_hash: &[u8; 32],
) -> Result<String, IdentityError> {
    let pk897 = decode_falcon_pubkey_protobuf(pk_proto)?;
    if sig.len() != FALCON_SIGNATURE_LEN {
        return Err(IdentityError::InvalidSignature);
    }
    let vk = VerifyingKeyStandard::decode(pk897).ok_or(IdentityError::MalformedPublicKey)?;
    let mut msg = Vec::with_capacity(PQNOISE_SIGN_PREFIX.len() + 32);
    msg.extend_from_slice(PQNOISE_SIGN_PREFIX);
    msg.extend_from_slice(handshake_hash);
    if !vk.verify(sig, &DOMAIN_NONE, &HASH_ID_RAW, &msg) {
        return Err(IdentityError::InvalidSignature);
    }
    Ok(peer_id_from_pubkey_protobuf(pk_proto))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn falcon_identity_proto_peer_id_and_handshake_signature_round_trip() {
        let id = FalconPeerIdentity::generate();
        let proto = id.public_key_protobuf();
        assert_eq!(proto.len(), 902);
        assert_eq!(&proto[..5], &[0x08, 0x05, 0x12, 0x81, 0x07]);
        let peer_id = id.peer_id_base58();
        assert!(peer_id.starts_with("Qm"));

        let hs_hash = [0xABu8; 32];
        let sig = id.sign_handshake_hash(&hs_hash).unwrap();
        assert_eq!(sig.len(), 666);

        let verified = verify_handshake_binding(&proto, &sig, &hs_hash).unwrap();
        assert_eq!(verified, peer_id);

        // Tampered handshake hash MUST fail verification
        let bad_hash = [0xCDu8; 32];
        assert!(verify_handshake_binding(&proto, &sig, &bad_hash).is_err());
    }
}
