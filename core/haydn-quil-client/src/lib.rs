//! Connects to Quilibrium nodes (`v2.1.0.26`) and stores and reads messages in their inboxes.
//!
//! - Noise `pqXX` with sntrup761, ChaCha20-Poly1305 and SHA-256 (`clatter`), and HTTP/2 with gRPC inside
//! - A node shows who it is with a Falcon-512 signature of the handshake. Its ID is the hash of that key.
//! - The 3-byte filter that nodes sort inboxes by, and the few protobuf messages that inboxes need
//!
//! Nothing here connects by itself. The caller names every node.

pub mod filter;
pub mod identity;
pub mod kem;
pub mod node;
pub mod pqnoise;
pub mod proto;
#[cfg(feature = "stand-in")]
pub mod stand_in;
