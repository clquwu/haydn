//! The encrypted connection to a node.
//!
//! Uses `clatter 2.2.0` (`noise_pqxx`, ChaCha20-Poly1305, SHA-256) with `u16` big-endian
//! frame lengths, max plaintext chunk `64512` bytes, and Falcon-512 identity binding
//! + optional `PeerId` pinning right after handshake finalization.

use crate::identity::{verify_handshake_binding, FalconPeerIdentity, IdentityError};
use clatter::crypto::cipher::ChaChaPoly;
use clatter::crypto::hash::Sha256;
use clatter::handshakepattern::noise_pqxx;
use clatter::traits::Kem;
use clatter::transportstate::TransportState;
use clatter::{Handshaker, PqHandshake};
use thiserror::Error;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};

/// Max plaintext bytes per encrypted transport frame (`64*1024 - 1024`).
pub const MAX_PLAINTEXT_FRAME: usize = 64_512;
/// Max `u16` ciphertext frame ceiling (`clatter::constants::MAX_MESSAGE_LEN`).
pub const MAX_CIPHERTEXT_FRAME: usize = 65_535;

#[derive(Debug, Error)]
pub enum PqNoiseError {
    #[error("I/O error: {0}")]
    Io(#[from] std::io::Error),
    #[error("PQNoise handshake/cipher error: {0}")]
    Noise(String),
    #[error("identity binding failed: {0}")]
    Identity(#[from] IdentityError),
    #[error("server PeerId mismatch: expected {expected}, got {actual}")]
    PeerIdMismatch { expected: String, actual: String },
    #[error("malformed identity frame")]
    MalformedIdentityFrame,
}

/// Encode the identity binding plaintext (`pk_len(u32 BE) || pk || sig_len(u32 BE) || sig`).
pub fn encode_identity_payload(pk_proto: &[u8], sig: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(8 + pk_proto.len() + sig.len());
    out.extend_from_slice(&(pk_proto.len() as u32).to_be_bytes());
    out.extend_from_slice(pk_proto);
    out.extend_from_slice(&(sig.len() as u32).to_be_bytes());
    out.extend_from_slice(sig);
    out
}

/// Decode the identity binding plaintext into `(pk_proto, sig)` with checked arithmetic.
pub fn decode_identity_payload(buf: &[u8]) -> Result<(&[u8], &[u8]), PqNoiseError> {
    if buf.len() < 8 {
        return Err(PqNoiseError::MalformedIdentityFrame);
    }
    let pk_len = usize::try_from(u32::from_be_bytes(buf[0..4].try_into().unwrap()))
        .map_err(|_| PqNoiseError::MalformedIdentityFrame)?;
    let sig_off = 4usize
        .checked_add(pk_len)
        .ok_or(PqNoiseError::MalformedIdentityFrame)?;
    let sig_hdr_end = sig_off
        .checked_add(4)
        .ok_or(PqNoiseError::MalformedIdentityFrame)?;
    if sig_hdr_end > buf.len() {
        return Err(PqNoiseError::MalformedIdentityFrame);
    }
    let pk = &buf[4..sig_off];
    let sig_len = usize::try_from(u32::from_be_bytes(buf[sig_off..sig_hdr_end].try_into().unwrap()))
        .map_err(|_| PqNoiseError::MalformedIdentityFrame)?;
    let total = sig_hdr_end
        .checked_add(sig_len)
        .ok_or(PqNoiseError::MalformedIdentityFrame)?;
    if total != buf.len() {
        return Err(PqNoiseError::MalformedIdentityFrame);
    }
    let sig = &buf[sig_hdr_end..total];
    Ok((pk, sig))
}

/// Authenticated PQNoise transport session over any async byte stream (TCP 8340 or duplex).
pub struct PqNoiseChannel<S> {
    stream: S,
    transport: TransportState<ChaChaPoly, Sha256>,
    pub remote_peer_id: String,
}

impl<S: AsyncRead + AsyncWrite + Unpin> PqNoiseChannel<S> {
    /// Perform a client (initiator) PQNoise handshake + Falcon-512 identity binding + optional PeerId pin.
    /// Generic over any `clatter::crypto::kem::Kem` (`Sntrup761` for real nodes).
    pub async fn connect_with_kem<K: Kem>(
        mut stream: S,
        identity: &FalconPeerIdentity,
        expected_peer_id: Option<&str>,
    ) -> Result<Self, PqNoiseError> {
        let static_kp = K::genkey().map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;
        let mut hs = PqHandshake::<K, K, ChaChaPoly, Sha256>::new(
            noise_pqxx(),
            &[],
            true,
            Some(static_kp),
            None,
            None,
            None,
        )
        .map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;

        let mut buf = vec![0u8; MAX_CIPHERTEXT_FRAME];
        let mut out = vec![0u8; MAX_CIPHERTEXT_FRAME];
        while !hs.is_finished() {
            if hs.is_write_turn() {
                let n = hs
                    .write_message(&[], &mut out)
                    .map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;
                write_u16_frame(&mut stream, &out[..n]).await?;
            } else {
                let frame = read_u16_frame(&mut stream).await?;
                hs.read_message(&frame, &mut buf)
                    .map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;
            }
        }

        let mut transport = hs
            .finalize()
            .map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;
        let hs_hash: [u8; 32] = transport
            .get_handshake_hash()
            .as_slice()
            .try_into()
            .map_err(|_| PqNoiseError::Noise("unexpected handshake hash length".into()))?;

        // Initiator sends identity first, then reads responder's
        let my_pk = identity.public_key_protobuf();
        let my_sig = identity.sign_handshake_hash(&hs_hash)?;
        let my_payload = encode_identity_payload(&my_pk, &my_sig);
        let n = transport
            .send(&my_payload, &mut out)
            .map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;
        write_u16_frame(&mut stream, &out[..n]).await?;

        let peer_ct = read_u16_frame(&mut stream).await?;
        let pn = transport
            .receive(&peer_ct, &mut buf)
            .map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;
        let (peer_pk, peer_sig) = decode_identity_payload(&buf[..pn])?;
        let remote_peer_id = verify_handshake_binding(peer_pk, peer_sig, &hs_hash)?;

        if let Some(expected) = expected_peer_id {
            if remote_peer_id != expected {
                return Err(PqNoiseError::PeerIdMismatch {
                    expected: expected.to_string(),
                    actual: remote_peer_id,
                });
            }
        }

        Ok(Self {
            stream,
            transport,
            remote_peer_id,
        })
    }

    /// Perform a server (responder) PQNoise handshake + Falcon-512 identity binding (for loopback tests).
    pub async fn accept_with_kem<K: Kem>(
        mut stream: S,
        identity: &FalconPeerIdentity,
    ) -> Result<Self, PqNoiseError> {
        let static_kp = K::genkey().map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;
        let mut hs = PqHandshake::<K, K, ChaChaPoly, Sha256>::new(
            noise_pqxx(),
            &[],
            false,
            Some(static_kp),
            None,
            None,
            None,
        )
        .map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;

        let mut buf = vec![0u8; MAX_CIPHERTEXT_FRAME];
        let mut out = vec![0u8; MAX_CIPHERTEXT_FRAME];
        while !hs.is_finished() {
            if hs.is_write_turn() {
                let n = hs
                    .write_message(&[], &mut out)
                    .map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;
                write_u16_frame(&mut stream, &out[..n]).await?;
            } else {
                let frame = read_u16_frame(&mut stream).await?;
                hs.read_message(&frame, &mut buf)
                    .map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;
            }
        }

        let mut transport = hs
            .finalize()
            .map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;
        let hs_hash: [u8; 32] = transport
            .get_handshake_hash()
            .as_slice()
            .try_into()
            .map_err(|_| PqNoiseError::Noise("unexpected handshake hash length".into()))?;

        // Responder reads initiator's identity first, then sends own
        let peer_ct = read_u16_frame(&mut stream).await?;
        let pn = transport
            .receive(&peer_ct, &mut buf)
            .map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;
        let (peer_pk, peer_sig) = decode_identity_payload(&buf[..pn])?;
        let remote_peer_id = verify_handshake_binding(peer_pk, peer_sig, &hs_hash)?;

        let my_pk = identity.public_key_protobuf();
        let my_sig = identity.sign_handshake_hash(&hs_hash)?;
        let my_payload = encode_identity_payload(&my_pk, &my_sig);
        let n = transport
            .send(&my_payload, &mut out)
            .map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;
        write_u16_frame(&mut stream, &out[..n]).await?;

        Ok(Self {
            stream,
            transport,
            remote_peer_id,
        })
    }

    /// Send arbitrary application bytes split into `<= 64,512`-byte encrypted frames.
    pub async fn send_encrypted(&mut self, plaintext: &[u8]) -> Result<(), PqNoiseError> {
        let mut out = vec![0u8; MAX_CIPHERTEXT_FRAME];
        for chunk in plaintext.chunks(MAX_PLAINTEXT_FRAME) {
            let n = self
                .transport
                .send(chunk, &mut out)
                .map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;
            write_u16_frame(&mut self.stream, &out[..n]).await?;
        }
        Ok(())
    }

    /// Receive one encrypted transport frame and return decrypted plaintext.
    pub async fn recv_encrypted(&mut self) -> Result<Vec<u8>, PqNoiseError> {
        let ct = read_u16_frame(&mut self.stream).await?;
        let mut buf = vec![0u8; MAX_CIPHERTEXT_FRAME];
        let n = self
            .transport
            .receive(&ct, &mut buf)
            .map_err(|e| PqNoiseError::Noise(format!("{e:?}")))?;
        buf.truncate(n);
        Ok(buf)
    }

    /// What is inside the frames, as one stream of bytes for HTTP/2.
    pub fn into_stream(self) -> tokio::io::DuplexStream
    where
        S: Send + 'static,
    {
        let (ours, theirs) = tokio::io::duplex(MAX_PLAINTEXT_FRAME);
        tokio::spawn(async move {
            let transport = std::sync::Mutex::new(self.transport);
            let (mut from_node, mut to_node) = tokio::io::split(self.stream);
            let (mut to_send, mut received) = tokio::io::split(theirs);
            let noise = |e| PqNoiseError::Noise(format!("{e:?}"));
            let receive = async {
                let mut plain = vec![0u8; MAX_CIPHERTEXT_FRAME];
                loop {
                    let frame = read_u16_frame(&mut from_node).await?;
                    let n = transport.lock().unwrap().receive(&frame, &mut plain).map_err(noise)?;
                    received.write_all(&plain[..n]).await?;
                }
            };
            let send = async {
                let mut plain = vec![0u8; MAX_PLAINTEXT_FRAME];
                let mut frame = vec![0u8; MAX_CIPHERTEXT_FRAME];
                loop {
                    let read = to_send.read(&mut plain).await?;
                    if read == 0 {
                        return Ok(());
                    }
                    let n = transport.lock().unwrap().send(&plain[..read], &mut frame).map_err(noise)?;
                    write_u16_frame(&mut to_node, &frame[..n]).await?;
                }
            };
            let _: Result<(), PqNoiseError> = tokio::select! {
                ended = receive => ended,
                ended = send => ended,
            };
        });
        ours
    }
}

async fn write_u16_frame<W: AsyncWrite + Unpin>(w: &mut W, payload: &[u8]) -> Result<(), PqNoiseError> {
    if payload.len() > MAX_CIPHERTEXT_FRAME {
        return Err(PqNoiseError::Noise("frame exceeds u16 ceiling".into()));
    }
    w.write_all(&(payload.len() as u16).to_be_bytes()).await?;
    w.write_all(payload).await?;
    w.flush().await?;
    Ok(())
}

async fn read_u16_frame<R: AsyncRead + Unpin>(r: &mut R) -> Result<Vec<u8>, PqNoiseError> {
    let mut len_buf = [0u8; 2];
    r.read_exact(&mut len_buf).await?;
    let len = u16::from_be_bytes(len_buf) as usize;
    let mut data = vec![0u8; len];
    r.read_exact(&mut data).await?;
    Ok(data)
}
