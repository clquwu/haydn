//! Quilibrium Light Client (`docs/private-chat-quil-client-spec.md`, ref `v2.1.0.26`).
//!
//! Implements the exact TCP 8340 wire protocol:
//! - `clatter 2.2.0` `noise_pqxx` (`sntrup761` KEM + ChaCha20-Poly1305 + SHA-256)
//! - Falcon-512 identity binding (`fn-dsa 0.3.0`, `DOMAIN_NONE`, `HASH_ID_RAW`, 897 B pk / 666 B sig)
//! - Libp2p `PublicKey` protobuf (`08 05 12 81 07 <897 B>`) and `Qm...` SHA-256 multihash `PeerId`
//! - Exact 3-byte SHAKE256 Dispatch bloom filter (`get_bloom_filter_indices(addr, 256, 3)`)
//! - Minimal protobuf codec for `DispatchService` (`InboxMessage`, `InboxMessagePut`,
//!   `InboxMessageRequest`, `InboxMessageResponse`) and `AppShardService/GetShardVertex`.
//!
//! Safety rule: NEVER dials public Quilibrium mainnet nodes by default; callers must pass
//! explicit local testnet or user-approved endpoints.

pub mod filter;
pub mod identity;
pub mod pqnoise;
pub mod proto;
