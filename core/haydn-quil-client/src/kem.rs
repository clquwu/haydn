//! The key exchange that Quilibrium nodes use: sntrup761, from PQClean.

use clatter::bytearray::{ByteArray, HeapArray, SensitiveByteArray};
use clatter::error::{KemError, KemResult};
use clatter::traits::{CryptoComponent, Kem, Rng};
use clatter::KeyPair;
use pqcrypto_ntruprime::sntrup761;
use pqcrypto_traits::kem::{Ciphertext, PublicKey, SecretKey, SharedSecret};

#[derive(Clone)]
pub struct Sntrup761;

impl CryptoComponent for Sntrup761 {
    fn name() -> &'static str {
        "sntrup761"
    }
}

impl Kem for Sntrup761 {
    type SecretKey = SensitiveByteArray<HeapArray<{ sntrup761::secret_key_bytes() }>>;
    type PubKey = HeapArray<{ sntrup761::public_key_bytes() }>;
    type Ct = HeapArray<{ sntrup761::ciphertext_bytes() }>;
    type Ss = SensitiveByteArray<[u8; sntrup761::shared_secret_bytes()]>;

    // PQClean takes its random numbers from the system by itself.
    fn genkey_rng<R: Rng>(_: &mut R) -> KemResult<KeyPair<Self::PubKey, Self::SecretKey>> {
        let (public, secret) = sntrup761::keypair();
        Ok(KeyPair {
            public: ByteArray::from_slice(public.as_bytes()),
            secret: ByteArray::from_slice(secret.as_bytes()),
        })
    }

    fn encapsulate<R: Rng>(public: &[u8], _: &mut R) -> KemResult<(Self::Ct, Self::Ss)> {
        let public = sntrup761::PublicKey::from_bytes(public).map_err(|_| KemError::Input)?;
        let (shared, sealed) = sntrup761::encapsulate(&public);
        Ok((ByteArray::from_slice(sealed.as_bytes()), ByteArray::from_slice(shared.as_bytes())))
    }

    fn decapsulate(sealed: &[u8], secret: &[u8]) -> KemResult<Self::Ss> {
        let sealed = sntrup761::Ciphertext::from_bytes(sealed).map_err(|_| KemError::Input)?;
        let secret = sntrup761::SecretKey::from_bytes(secret).map_err(|_| KemError::Input)?;
        Ok(ByteArray::from_slice(sntrup761::decapsulate(&sealed, &secret).as_bytes()))
    }
}
