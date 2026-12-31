# Quilibrium node wire spec for a light client (peer port, mailbox, public reads)
Source: Quilibrium monorepo, ref `origin/v2.1.0.26`, tip commit `10b65fad`. All `file:line` refs are in that ref.
Date: 2026-11-20

Paths are relative to the repo root. "Derived" means computed from source, not stated in it. "Not determined" means the source does not settle it.

## 1. Connection

### 1.1 Endpoint and layering

| Item | Value | Ref |
|---|---|---|
| Port | TCP 8340 (peer gRPC listener, "stream" port). Default when config is unparsable: `0.0.0.0:8340`. Genesis archives are dialed at `ip:8340`. | crates/quil-node/src/master_node/grpc.rs:3962,3966; master_node/mod.rs:136-175; util/multiaddr.rs:121-124 |
| Other ports (not this client) | libp2p mesh is `8336` (QUIC/UDP and TCP, PQNoise + yamux, multistream-selected). Not used for gRPC. | crates/quil-config/src/p2p.rs:202-207; diagnostics_dial.rs:4-9 |
| Layering on 8340 | TCP, then PQNoise handshake directly (no multistream-select, no TLS, no ALPN), then HTTP/2 (h2c, prior knowledge) carrying gRPC. | crates/quil-rpc/src/pqnoise_channel.rs:116-146; archive_client.rs:1042-1047 |
| Live handshake code | `quil_p2p::pq_upgrade` = `pqnoise_transport::upgrade`. The functions in `pqnoise.rs` (`pq_handshake_initiator/responder`, Ed448 payload codec) are NOT on the live path. | crates/quil-p2p/src/lib.rs:54; pqnoise_channel.rs:122,138 |
| TCP options | `TCP_NODELAY` on both ends. | pqnoise_channel.rs:120,136 |

### 1.2 PQNoise handshake

Library: `clatter` 2.2.0 (crates.io, checksum `6fed49fa...8097`), features `alloc, getrandom, use-chacha20poly1305, use-sha` (Cargo.lock:1212-1215; crates/quil-p2p/Cargo.toml:72-77). Clatter source is not in the repo. Use the same crate and feature set rather than re-implementing.

| Parameter | Value | Ref |
|---|---|---|
| Pattern | `clatter::handshakepattern::noise_pqxx()` (PQNoise "XX": mutual static KEM keys, ephemeral KEM for forward secrecy) | crates/quil-p2p/src/pqnoise_transport.rs:30,150-158 |
| Handshake type | `PqHandshake<Sntrup761, Sntrup761, ChaChaPoly, Sha256>`: ephemeral KEM = sntrup761, static KEM = sntrup761, AEAD = ChaCha20-Poly1305, hash = SHA-256 | pqnoise_transport.rs:59; pqnoise.rs:103-105 |
| KEM sizes | sntrup761: public key 1158, secret key 1763, ciphertext 1039, shared secret 32 bytes | pqnoise.rs:59-60; crates/quil-sntrup761/src/lib.rs:23-29 |
| Constructor args | `Handshake::new(noise_pqxx(), prologue = &[] (empty), initiator = bool, s = Some(fresh sntrup761 keypair), e/rs/re = None)` | pqnoise_transport.rs:148-159 |
| Static key | A fresh sntrup761 keypair per connection, NOT the node identity. The identity is bound afterwards (1.3). | pqnoise_transport.rs:148-149 |
| Handshake payloads | Empty (`write_message(&[], ...)`) | pqnoise_transport.rs:165-168 |
| Message loop | Strictly alternating; initiator writes first; loop until `hs.is_finished()` | pqnoise_transport.rs:161-175 |
| Message count / token layout | Not determined here. A source comment says "pqxx is 3 messages" (pqnoise.rs:188-189). The token list lives in clatter. Log frame lengths against a live node. | |
| Clatter message size ceiling | `clatter::constants::MAX_MESSAGE_LEN` (65535 per the u16 framing; value itself not in repo) | pqnoise_transport.rs:161; pqnoise.rs:49 |
| Handshake hash | `session.get_handshake_hash()` after `finalize()`; 32 bytes (derived: SHA-256 output) | pqnoise_transport.rs:177-180 |
| Protocol id string | `/quilibrium/pqnoise/sntrup761/1.0.0` is only the libp2p multistream id on port 8336. It is not sent on 8340. Whether clatter hashes a protocol name string (and which) is not determined. | pqnoise_transport.rs:42 |

Handshake frame: `u16` big-endian length, then that many bytes (plaintext KEM message). Max 65535.
Ref: pqnoise_transport.rs:321-333.

### 1.3 Identity binding (replaces `NoiseHandshakePayload`)

The live code does not use the libp2p `NoiseHandshakePayload` protobuf. After `finalize()` each side sends ONE encrypted transport message (`session.send`, so ciphertext = plaintext + 16-byte tag) in the same `u16`-length framing as the handshake.
Order: initiator sends first, then reads the responder's; responder reads first, then sends.
Ref: pqnoise_transport.rs:182-194,335-359.

Plaintext layout (all lengths `u32` big-endian):

| Field | Content |
|---|---|
| pk_len | length of next field |
| pk | libp2p `PublicKey` protobuf (below) |
| sig_len | length of next field |
| sig | Falcon-512 signature (666 bytes) |

Ref: pqnoise_transport.rs:201-227,288-313.

`PublicKey` protobuf (proto2, `required`): field 1 `Type` (varint) = **5** (Falcon); field 2 `Data` (bytes) = 897-byte Falcon-512 verifying key. Bytes: `08 05 12 81 07 <897 bytes>`; total 902 (derived: 2 + 1 + 2 + 897; `81 07` is the varint of 897), so `pk_len` = 902. KeyType numbers: RSA 0, Ed25519 1, Secp256k1 2, ECDSA 3, Ed448 4, Falcon 5.
Ref: falcon_identity.rs:20-21,43-51,151-155; crates/libp2p-identity/src/generated/keys_proto.rs:18-23.

Signed message: `"quilibrium-pqnoise-static-key:"` (30 ASCII bytes) `||` handshake hash (32 bytes). Signed with the identity key through libp2p `Keypair::sign`.
Falcon details: `fn-dsa` 0.3.0, `FN_DSA_LOGN_512`, `DOMAIN_NONE`, `HASH_ID_RAW`, random per-signature salt. Signature always 666 bytes. Verify uses the same `DOMAIN_NONE`/`HASH_ID_RAW`.
Ref: pqnoise_transport.rs:44-45,206-228,306-311; crates/libp2p-identity/src/falcon.rs:80-92,105-112; Cargo.lock:2867-2870.
Risk: other Falcon code in this repo (PeerInfo, consensus) signs with `DomainContext(&[])`, which is not the same as `DOMAIN_NONE` (quil-crypto/src/falcon.rs:85-100,107-115). Use `DOMAIN_NONE` for the handshake.

The signer self-verifies and re-signs up to 3 times (pqnoise_transport.rs:47-51,235-259). Not required of a client.
A bad signature makes the peer drop the connection with no explanation (pqnoise_transport.rs:232-234 comment).

Peer id: `multihash(0x12, 0x20, SHA-256(PublicKey protobuf bytes))`. The key is 897 bytes, over the 42-byte inline limit, so it is always hashed. Display is base58 (`Qm...`, 34 bytes before encoding).
Ref: falcon_identity.rs:41-67; libp2p-identity/src/peer_id.rs:41-76.

The server verifies the client the same way and takes `PeerId` from the verified key. Any valid Falcon key is accepted at the handshake (no allowlist at this layer, grpc.rs:4642-4651 only applies the reserve rule, 2.4).
A fresh throwaway Falcon identity works against archives: `check_submit.rs:81-110` ("archives accept any authenticated peer"), pqnoise_channel.rs:101-107 (server needs a Falcon key).
Ed25519 or other key types on 8340: not determined (libp2p `PublicKey::verify` would accept them, but no 8340 test exists; the diagnostics dial uses Ed25519 only on 8336, diagnostics_dial.rs:562).

### 1.4 Frames after the handshake

| Item | Value | Ref |
|---|---|---|
| Frame | `u16` BE length of ciphertext, then ciphertext (plaintext chunk + 16-byte Poly1305 tag) | pqnoise_transport.rs:381-420 |
| Max plaintext per frame | 64512 bytes (`64*1024 - 1024`). Writer buffers and splits the byte stream into chunks of that size; reader concatenates. | pqnoise_transport.rs:53-57,488-502 |
| Max ciphertext per frame | 65535 (u16); clatter's own ceiling is the same figure | pqnoise_transport.rs:55-56 |
| Cipher state | One clatter `TransportState`, one direction each. The identity messages in 1.3 use the first nonce of each direction; HTTP/2 bytes continue the same counters. | pqnoise_transport.rs:177-197 |
| Rekeying | None in this code. Nonce exhaustion behavior is inside clatter: not determined. | |
| Stream semantics | The decrypted frames form a plain byte stream; HTTP/2 does not see frame boundaries | pqnoise_transport.rs:448-477 |

### 1.5 Timeouts and failure behavior

| Item | Value | Ref |
|---|---|---|
| Server handshake deadline | 10 s from accept to finished handshake (both identity messages included). On expiry or error the socket is closed silently (debug log). | grpc.rs:454,4619-4641 |
| Server accept | Never blocks on handshakes; no cap on concurrent handshakes | grpc.rs:4573-4590 comment, 4619 |
| Own client connect timeout | 10 s (archive client), 15 s (qclient message) | archive_client.rs:1055; quil-client/src/rpc.rs:142 |
| Client-side handshake deadline | Not separately set; covered by tonic `connect_timeout` only (derived) | |

### 1.6 Pinning a known node

1. Dial `host:8340`, complete the handshake, take the server `PeerId` from the verified key (1.3).
2. Compare with the expected id; close on mismatch. Own client does this after the handshake: `QuilPqNoiseConnector::with_expected_peer` (archive_client.rs:2089-2150) and a process-wide pin map `endpoint -> PeerId` (archive_client.rs:612-646).
3. Source of expected ids: the 4 mainnet entries in section 5, or hash a known 897-byte Falcon key with the algorithm in 1.3. The genesis file `crates/quil-engine/mainnet_genesis.json` `archive_peers` holds the Falcon public keys (hex) of the genesis archives (one of 5 is decommissioned, p2p.rs:209-214). The peer ids are derived from these keys (engine/src/genesis.rs:157-170).

## 2. gRPC over the channel

### 2.1 HTTP/2 and client settings used by the node

| Item | Server (8340) | Own clients | Ref |
|---|---|---|---|
| gRPC lib | tonic 0.12-era, h2 0.4.20 | same | peer_auth_middleware.rs:14; Cargo.lock:3261-3263 |
| Scheme / authority | n/a | URI `http://<host:port>`; `:authority` = `host:port`; no TLS, no ALPN | archive_client.rs:1045; rpc.rs:140 |
| Stream window | 8 MiB | 8 MiB | pqnoise_channel.rs:156,167-179 |
| Connection window | 16 MiB | 16 MiB | pqnoise_channel.rs:164,167-179 |
| Max concurrent streams | 256 per connection (clients queue) | n/a | grpc.rs:805,4677 |
| Request timeout | 120 s until response starts | 15 s (`REQUEST_TIMEOUT`); qclient message uses 30 s | grpc.rs:811,4678; archive_client.rs:773,1056; rpc.rs:143 |
| HTTP/2 keepalive | PING every 20 s, timeout 10 s | PING every 10 s, also while idle | grpc.rs:4674-4675; archive_client.rs:1066-1067 |
| Message size | `GlobalService`: 64 MiB in and out. Dispatch and AppShard servers set no limit (tonic default 4 MiB decode, per the comment at grpc.rs:4016-4017). | 64 MiB archive client; qclient 100 MiB | grpc.rs:4015-4024,4026-4086; archive_client.rs:1119-1124; rpc.rs:24 |
| gRPC compression | Not enabled anywhere in the cited code | | |

Other h2 settings (max frame size, header list size, SETTINGS_ENABLE_PUSH) are library defaults: not determined.
Standard gRPC framing applies: `content-type: application/grpc`, 5-byte message prefix, `grpc-timeout` honored by tonic.

### 2.2 Services registered on 8340

All behind `peer_auth_interceptor`. Registered at grpc.rs:4683-4692:
`GlobalService`, `AppShardService`, `KeyRegistryService`, `ConnectivityService`, `DispatchService`, `MixnetService`, `OnionService`, diagnostics service, log-request and log-operator services; plus an optional `PubSubProxy` (4693-4696).
Packages: `quilibrium.node.global.pb` (Global, AppShard, Dispatch, Onion, Mixnet, KeyRegistry) and `quilibrium.node.node.pb`/`node` (Connectivity) per protobufs/global.proto:3 and node.proto.

Method path form: `/quilibrium.node.global.pb.<Service>/<Method>`, for example `/quilibrium.node.global.pb.DispatchService/PutInboxMessage` (grpc.rs:4759-4764).
Dispatch message types come from `quilibrium.node.channel.pb` (protobufs/channel.proto:3).
Proto files to compile: `protobufs/global.proto`, `channel.proto`, `node.proto`.

### 2.3 Caller identity (`AuthenticatedPeer`)

- The PQNoise result is wrapped as `PqServerStream`, whose tonic `Connected::ConnectInfo` is `PqConnectInfo { peer_id }` (pqnoise_channel.rs:33-71).
- `peer_auth_interceptor` copies it into the request extension `AuthenticatedPeer { peer_id, falcon_public_key: [] }`. It never rejects; policy is per handler (peer_auth_middleware.rs:92-114).
- Handlers that gate: `GetGlobalProposal` (self or active prover, global_service.rs:1015-1050); worker-only calls (`GetArchiveEndpoints`, `SendShardConsensusDirect`, `SubmitWorkerProverMessage`, `GetHistoricalCommittees`, `historical_anchor` flag): own identity only (global_service.rs:1052-1070,1193-1197,1267-1273).
- Everything this spec uses (Dispatch, public reads) needs no privilege.

### 2.4 Connection limits

| Rule | Value | Ref |
|---|---|---|
| Per source address | default 512 (config `streamMaxConnectionsPerSource`). IPv6 counted by /64. Loopback, private, link-local sources are not capped per address. | connection_limits.rs:24-27,119-149,236-266; grpc.rs:4470-4478 |
| Total | `clamp(open_file_limit - 4096, 1024, 65536)`, or config `streamMaxConnections` | connection_limits.rs:29-50; grpc.rs:4479-4483 |
| Reserve | last 1/8 of the total (`total/8`). A connection accepted into the reserve is closed after its handshake unless the peer is privileged: this node, a GLOBAL committee member (archives), or an active prover. | connection_limits.rs:14-17,101,138; grpc.rs:4492-4504,4642-4651 |
| When full | Accepted socket is dropped before any handshake work (no error bytes): client sees TCP close/EOF. Reserve refusal: closed after handshake. Refusals logged once a minute. | grpc.rs:4597-4607,4642-4651; connection_limits.rs:41 |

A light client is never privileged: expect refusals when a node nears its cap. Retry another node.

## 3. Mailbox (DispatchService)

Server: `crates/quil-rpc/src/dispatch_service.rs`; store: `crates/quil-store/src/dispatch.rs`; protos: `protobufs/channel.proto:71-175`, service at `protobufs/global.proto:1280-1299`.
Wired at grpc.rs:4081-4086 with `DispatchRpcServer::new`, so responsibility is permissive: any node accepts any filter (`responsible_filters = None`, comments grpc.rs:4064-4080; dispatch_service.rs:633-702). A future non-archive node may reject filters it does not cover with `PERMISSION_DENIED "not responsible for filter"`.
Archives store all filters.

### 3.1 RPCs

| RPC | Request | Response |
|---|---|---|
| `PutInboxMessage` | `InboxMessagePut` | `google.protobuf.Empty` |
| `GetInboxMessages` | `InboxMessageRequest` | `InboxMessageResponse` |
| `PutHub` | `HubPut` | Empty |
| `GetHub` | `HubRequest` | `HubResponse` |
| `Sync` | `DispatchSyncRequest` | `DispatchSyncResponse` |

Messages (proto3; `bytes` unless noted):

| Message | Fields (number) |
|---|---|
| `InboxMessage` | address (1), timestamp u64 ms (2), ephemeral_public_key (3), message (4, opaque ciphertext) |
| `InboxMessagePut` | message: InboxMessage (1) |
| `InboxMessageRequest` | filter (1, exactly 3 bytes, required), message_id (2, optional), address (3, optional), from_timestamp u64 (4), to_timestamp u64 (5, 0 = unbounded) |
| `InboxMessageResponse` | messages: repeated InboxMessage (1) |
| `HubAddInboxMessage` / `HubDeleteInboxMessage` | address (1), inbox_public_key (2), hub_public_key (3), hub_signature (4), inbox_signature (5) |
| `HubPut` | add (1), delete (2) |
| `HubRequest` | filter (1), hub_address (2) |
| `HubResponse` | adds (1), deletes (2) |
| `DispatchSyncRequest` | filters: repeated bytes (1) |
| `DispatchSyncResponse` | messages (1), hubs: repeated HubResponse (2) |

### 3.2 PutInboxMessage

The server checks, in order (dispatch_service.rs:734-790). Errors are gRPC status code and message:

| # | Check | Code | Text |
|---|---|---|---|
| 1 | `message` present | INVALID_ARGUMENT | `missing message` |
| 2 | `address.len() >= 3`, then filter derived (3.4) | INVALID_ARGUMENT | `address too short to derive filter` |
| 3 | node responsible for filter | PERMISSION_DENIED | `not responsible for filter` |
| 4 | `address.len() <= 64` and `ephemeral_public_key.len() <= 57` | INVALID_ARGUMENT | `address or ephemeral public key too long` |
| 5 | prost-encoded `InboxMessage` <= 65536 bytes | INVALID_ARGUMENT | `inbox message exceeds 65536 bytes` |
| 6 | `timestamp != 0`, `now-7d <= timestamp <= now+10min` (server clock, ms) | INVALID_ARGUMENT | `timestamp outside the accepted window` |
| 7 | store measured (waits up to 10 s for the first prune pass) | UNAVAILABLE | `inbox is starting, retry shortly` |
| 8 | store cap: stored + charge <= 256 MiB | RESOURCE_EXHAUSTED | `inbox store is full, retry later` |
| 9 | sender quota | RESOURCE_EXHAUSTED | `sender inbox quota exceeded, retry later` |
| 10 | node quota | RESOURCE_EXHAUSTED | `inbox intake limit reached, retry later` |

Refs: Rejection mapping 213-273; checks 750-784; admit 502-541; accepts_timestamp 192-199.
Charge per message = encoded length + 44 (`INBOX_MESSAGE_KEY_LEN` = 1+3+8+32; store dispatch.rs:11-17; service 781). It is charged before the write, also for a duplicate.
A successful put returns an empty message with no id. Duplicates are accepted silently.
The `message` field has no server-side size limit of its own; the whole encoded message must fit 65536 bytes. Overhead is about 110 bytes (derived), so budget about 65400 bytes of ciphertext.
There is no signature and no content check on messages (module docs 10-14).

### 3.3 Limits (defaults, `InboxLimits::default()`, dispatch_service.rs:132-190)

| Constant | Value |
|---|---|
| max_message_bytes | 65536 |
| retention | 7 days (refused when older, pruned) |
| max_future_skew | 10 min |
| quota_window | 1 h (fixed window per sender and for the node; starts at first admission, resets after 1 h, lines 513-523) |
| sender_messages / sender_bytes | 120 per window / 2 MiB per window |
| node_messages / node_bytes | 4096 per window / 32 MiB per window |
| store_bytes | 256 MiB (key + value bytes) |
| prune_interval | 1 h (also removes future-dated and oversize rows); retry 60 s after a failed first pass; first put waits up to 10 s |
| response_messages / response_bytes | 1024 messages / 3 MiB (3*1024*1024) per read |
| response_hubs | 4096 |
| scan_rows | 16384 stored rows examined per read |
| sync_filters | 64 filters per Sync |
| concurrent_reads | 4 at once; more reads wait in a queue (no error) |

The sender key for quotas is the authenticated `PeerId` bytes (`None` bucket if absent) (738-743). A client can mint unlimited throwaway Falcon identities, so the per-sender quota does not bind a determined sender. The node-wide quota (4096 messages and 32 MiB per hour per node) does.
Calls through an onion exit are charged to the exit's identity (738-739 comment).
Limits are code defaults; no config override was found for dispatch in the cited paths.

### 3.4 Storage key, ordering and de-duplication

- Stored value: the node's re-encoding of the `InboxMessage` (`msg.encode_to_vec()`, 765,787); standard prost output, fields in number order, zero values omitted.
- Key: `0x40 || filter(3) || timestamp(u64 BE) || SHA-256(value)` (44 bytes). Hub keys: `0x41`/`0x42 || filter || hub_id` (dispatch.rs:4-9,35-37,51-57,232-238).
- Two puts with identical filter, timestamp and bytes share one key (idempotent). Different bytes with the same timestamp are both kept (regression test dispatch_service.rs:1006-1067; dispatch.rs:327+).
- Reads return rows in key order: ascending timestamp, then hash. Message id (filter in `message_id` of a request) = SHA-256 of the prost encoding of the `InboxMessage` (986-998).
- A message is never deleted by request (qclient: "messages auto-expire after 7 days", message.rs:54,101-105).

### 3.5 GetInboxMessages

Checks (792-827):
- `filter` empty: INVALID_ARGUMENT `filter is required`.
- `filter.len() != 3`: INVALID_ARGUMENT `filter must be 3 bytes`.
- Not responsible: PERMISSION_DENIED `not responsible for filter`.

Semantics: scans rows for the filter with `from_timestamp <= ts <= to_timestamp` (both inclusive; `to_timestamp == 0` means no upper bound), oldest first.
Optional exact-match filters `address` and `message_id` are applied after the scan; they cost scanned rows. Rows that fail to decode or exceed 64 KiB are skipped.
A read stops at 1024 messages, 3 MiB of encoded message bytes, or 16384 scanned rows (595-628; ReadBudget 573-591).
Paging: there is no cursor and no "more" flag. Continue with `from_timestamp = last.timestamp` (inclusive, so expect the last row again) and de-duplicate by content hash. Several rows can share a millisecond (derived; this paging rule is not stated in source except "a caller pages on with `from_timestamp`", 805-807).
No authentication on reads: any peer can fetch any filter. Messages are unsigned and encrypted by the application.
`qclient` retrieve sends `filter` + `address` + `from_timestamp` (message.rs:147-170). `--all` sends an empty filter, which this server rejects (derived from 797-799).

### 3.6 Timestamp units

`InboxMessage.timestamp` and the request bounds are Unix epoch milliseconds (channel.proto:76; `unix_millis` 206-211; qclient `now_millis`, message.rs:238). Zero is invalid. Keep the client clock within +10 min of the node and within 7 days past.

### 3.7 The 3-byte filter

Code: `filter_for_address` (dispatch_service.rs:46-54) calls `get_bloom_filter_indices(address, 256, 3)` (`crates/quil-hypergraph/src/addressing.rs:44-118`).
Input: the full `InboxMessage.address` as sent (3 to 64 bytes) on put. Readers must send exactly the 3 bytes the put derived.

Algorithm, step by step:
1. If the address is empty, or `address[0] > 0x3f`, or every byte is zero: return `00 00 00`. (First-byte shortcut: addresses outside the field. All such inboxes share one filter, so use addresses with first byte <= 0x3f for any spread.) Ref: addressing.rs:57-62.
2. `size = ceil(log2(256)) = 8` bits per position, so each position is 1 byte (`pos_size = size/8 = 1`). Ref: 64-66,76.
3. Compute SHAKE256 (Keccak XOF, `sha3::Shake256`) over the address bytes and read 24 bytes (`size*k = 8*3`). Ref: 68-74.
4. Walk `i = 0,1,2,...`: take byte `digest[i]`. If it is already in the set, skip it and allow one more step (`k_actual += 1`); otherwise add it. Stop when 3 distinct bytes are held or `i >= k_actual`. If `i` passes 23, more XOF bytes are read. Ref: 76-110.
5. Output the 3 bytes sorted ascending. Ref: 103-117.

Client/server mismatch: the CLI hashes only the first 32 bytes of an address (`address[..32]`, and sends an empty filter if the address is shorter than 32; message.rs:154-159), while the server hashes the whole address. They agree only for 32-byte addresses. Use 32-byte addresses.
Worked example: none exists in the repo. Tests assert only inequality with the 3-byte prefix and the shortcut cases (dispatch_service.rs:1170-1195; addressing.rs:366-386,453+). The Go reference (`utils/p2p/bloom_utils.go:52`) is not in this ref. Not determined: get a known-answer pair from a live node (put, then read back by derived filter).
Number of distinct filters is at most about 2.7 million (C(256,3), derived), so a filter reveals roughly 21 bits about the address.

### 3.8 What a reader and a writer must send and what the node learns

| | Must send | May send | Node learns |
|---|---|---|---|
| Put | `message{address, timestamp, message}` | `ephemeral_public_key` (for the recipient's KEM/DH) | caller's peer id, public key and IP; full address (up to 64 B); filter; timestamp; size; ciphertext |
| Get | 3-byte `filter` | `address`, `message_id`, `from_timestamp`, `to_timestamp` | caller's peer id and IP; filter; address if sent; time of read |

For privacy, omit `address` on reads (filter only), then pick your messages by trial decryption. Use onion routing (section 6) to hide the IP. The per-read filter still links reads to one shared filter bucket.

### 3.9 Hubs and Sync (brief)

- `PutHub`: optional `add` and/or `delete`. Filter from the hub `address`. Both Ed448 signatures are verified before any write: hub key signs `domain || inbox_public_key`, inbox key signs `domain || hub_public_key`; domain = ASCII `add` or `delete`; pubkey 57 bytes, signature 114 bytes, RFC 8032 pure Ed448 with empty context. Failure: PERMISSION_DENIED `hub add signature verification failed` / `hub delete signature verification failed`; bad address: INVALID_ARGUMENT `hub add address too short for filter`. The hub id stored is `inbox_public_key`. (dispatch_service.rs:56-106,829-885)
- `GetHub`: `filter` must be 3 bytes (INVALID_ARGUMENT `filter must be 3 bytes`). Returns live associations as `adds` (`address` echoes `hub_address`; `inbox_public_key` set; other fields empty), at most 4096; `deletes` always empty. (887-918)
- `Sync`: up to 64 filters (else INVALID_ARGUMENT `at most 64 filters per sync`); bad-length or unserved filters are skipped silently; returns all messages for them (from 0 to unbounded, one shared page budget of 1024 messages / 3 MiB) and one `HubResponse` per accepted filter, in order. (920-983)

## 4. Reading public data without a node

Every RPC below is callable by any handshake-authenticated peer. None checks the caller (section 2.3). Limits are load shedding only.

### 4.1 AppShardService (`/quilibrium.node.global.pb.AppShardService/...`)

| RPC | Request | Response | Notes |
|---|---|---|---|
| `GetShardVertex` | `address` (64 bytes = app address 32 || data address 32) | `found` (bool), `blob` (serialized vertex tree) | stub_services.rs:433-446; node_service.rs:1522-1620 |
| `GetAppShardFrame` | `filter` (required), `frame_number` | `frame`, `proof` (always empty) | stub_services.rs:281-297 |
| `GetShardOutgoingHistory` | `filter` (>=32 B), `from_frame` (>0), `through_frame` | contiguous `frames` | stub_services.rs:299-317 |
| `ListShardCoins`, `ListShardLegacyCoins`, `ListShardEscrows`, `GetShardCoinWitnesses` | wallet scans (see global.proto:939-960) | pages | not detailed here |

`GetShardVertex` semantics: wrong length gives INVALID_ARGUMENT `invalid address length, expected 64 bytes`. The shard is derived as `L1 = bloom_indices(app address)`, `L2 = app address` (3.7). A node that does not serve the application answers UNAVAILABLE `this node does not serve application <hex>; read through a node covering it, or an archive`, and does not forward (stub_services.rs:225-232; node_service.rs:631-642). If its local stores disagree: UNAVAILABLE `local application stores disagree on vertex data; retry later`. `found = false` means the store lacks the vertex.
The blob is the serialized `VectorCommitmentTree` of the vertex; it carries no proof in the response (node_service.rs:1560-1580).

### 4.2 GlobalService reads (`/quilibrium.node.global.pb.GlobalService/...`)

| RPC | Request fields | Response fields | Limits / errors |
|---|---|---|---|
| `GetGlobalFrame` | frame_number (0 = latest), header_only, if_newer_than; `historical_anchor` ignored unless caller is the node itself | `frame`, `proof` | frame reads: 8 slots, 64 waiters, 2 s wait; head reads 32 slots, 1024 waiters, 10 s; then busy error (global_service.rs:255-290) |
| `GetAppShards` | shard_key (35 B = L1 3 || L2 32), prefix: repeated u32 | repeated `AppShardInfo{prefix, size, data_shards, commitment[], shard_key, materialized_frame, latest_frame, pending_change}` | a specific 35-byte key is cheap; enumerating by range is slow (check_submit.rs:134-140) |
| `GetGlobalShards` | l1, l2 | size, commitment[] | |
| `GetForestHead` | shard_id, phase | found, version, root (32 B) | |
| `GetForestNode(s)` | shard_id, phase, node_key(s) (borsh NodeKey) | node bytes | batch max 512 keys |
| `GetForestValue(s)` | shard_id, phase, version, key_hash (32 B) | value bytes | batch max 512 keys |
| `GetForestLeaves` | shard_id, phase, version, first, last, after (each 32 B) | leaves{key_hash, value}[], more | max 65536 leaves; UNIMPLEMENTED if the archive does not list; INVALID_ARGUMENT `<name> must be 32 bytes` |
| `GetForestPreimage` | shard_id, phase, key_hash | raw_key | |
| `GetVertexBlob(s)` | shard_key (35 B), phase, id (64 B), version, exact_version | found, blob | batch max 512 keys |
| `ResolveRoot` | shard_id, phase, root (32 B) | found, version, global_frame | |
| `GetAppManifest` | app_address, phase, app_root (32 B) | found, entries{prefix, root, version} | |
| `GetGlobalVertexProof` | root (32 B), address (32 B), allow_forward | found, proof (<=32 KiB) | |

Refs: proto messages global.proto:533-610,715-898; handlers global_service.rs:1193-2200.
Forest limits (global_service.rs:662-725): 512 keys per batch; 65536 leaves; 8 MiB per batched response (returns a prefix of the keys asked; ask again for the rest); a batch stops reading after 5 s; reads wait up to 2 s for a storage slot; at most 64 queued; 8 storage slots per calling peer id; global slots `clamp(cores/4, 1, 32)` (env `QUIL_FOREST_READ_SLOTS`). Over limit: RESOURCE_EXHAUSTED `forest read workers busy; retry later` or `forest reads for this peer at their limit; retry later`.
Throwaway identities defeat the per-peer cap; the global cap remains.
If the node has no forest server, forest RPCs return `found: false` with empty bytes, not an error.
`GetArchiveEndpoints` is self-only (global_service.rs:1193-1197); it does not give a client an archive list.

### 4.3 Who holds what

- Archives (the genesis archives, `is_archive` capability `0x00050001`, peer_info.rs:18,130-134) hold the GLOBAL hypergraph and are the intended source for forest and frame reads. They are the GLOBAL committee (grpc.rs:4492-4504; p2p.rs:200-214).
- Shard provers and workers hold only the applications they cover (`serves_application`). They answer `GetShardVertex` for those and refuse others with UNAVAILABLE (above). Whether an archive covers every application, and so answers every `GetShardVertex`, is not determined; the source says an archive "holds the whole application" only for the QUIL token legacy-coin index (grpc.rs, `CrdtCoinWitness.legacy_index` doc comment).
- To find a covering node for an application: `GetAppShards` for its shard key, then PeerInfo reachability by filter (section 5).

### 4.4 Verifying an answer

- `GetGlobalVertexProof` is the one self-verifying read: the client checks a `MembershipProof` against a 32-byte GLOBAL root and the 32-byte address. First 4 bytes must be `01 00 00 00`; the vertex address must be `0xff*32 || address`; then `verify_vertex_membership(root, item)` (`quil_forest`). At most 32 KiB. (crates/quil-engine/src/storage_history.rs:17,26-52; grpc.rs:284-296)
- `GetShardVertex`, `GetVertexBlob(s)`, forest values: no proof in the response. The client must anchor them itself: root from `GetForestHead` or `GetAppManifest`/`ResolveRoot`, then check node/value paths against the root, then check the root against a GLOBAL frame it trusts (frame header and QC checks against the committee keys). Exact commitment scheme (KZG, branch layout) is in `quil_forest`/`quil_tries`, not specified here: not determined.
- Frame trust: GLOBAL frames are certified by the archive committee; genesis keys are in `mainnet_genesis.json` (genesis.rs:157-186). How a light client verifies a quorum certificate is not determined here.
- A single node can lie by omission or serve stale data. Ask two independent archives and compare roots.

## 5. Finding nodes

### 5.1 Built-in addresses

`MAINNET_BOOTSTRAP_PEERS` (= the genesis archives; crates/quil-config/src/p2p.rs:202-207), libp2p multiaddrs (QUIC, port 8336):

| IP | Peer id |
|---|---|
| 165.140.86.86 | QmRECrGL6yDoMgSydFDN5bhnnpJLAByKVuieAbwmmAiodC |
| 147.124.202.2 | QmdjbsbkDmsuxgawTkZmUihCoqJ5dVmciExQ2wKr11Nwjz |
| 23.239.107.34 | QmYajrEX6uk1xzobw1vvUUd2a69vJYKnmGwq1KFciuHzaF |
| 146.71.104.122 | QmQr15mPeMExsrymb9Q6episZbzPJduJRCKwpyLierXRHA |

The node dials `ip:8340` for these same IPs and pins each endpoint to its peer id (master_node/mod.rs:136-175; genesis.rs:187-215,235-258). A decommissioned fifth archive is not in the list (p2p.rs:209-214).
IPs rotate ("update when an operator rotates IPs", genesis.rs:207-208): treat as a seed list and confirm.

### 5.2 PeerInfo

Gossiped on the GLOBAL peer-info topic (`GLOBAL_PEER_INFO_BITMASK`) over libp2p; not available through any RPC on 8340. Type prefix `0x0101` (`PEER_INFO_TYPE`, peer_info.rs:9). Max 1 MiB (peer_info.rs:815-818). Stale after 60 s to 5 min (peer_info.rs:819-826). Signed with Falcon (empty domain, over canonical bytes with empty signature), `public_key` 897 B, `signature` 666 B, and `peer_id` must equal the peer id derived from the key (verify_peer_info, peer_info.rs:798-813).

Fields (protobufs/node.proto:18-49; canonical struct peer_info.rs:59-72,138-143):

| Field | Meaning |
|---|---|
| peer_id | bytes (34-byte multihash) |
| reachability[] | per filter: `filter`, `pubsub_multiaddrs[]`, `stream_multiaddrs[]` (the 8340 gRPC address; empty filter = master) |
| timestamp | int64 ms |
| version (3 bytes), patch_number | release |
| capabilities[] | `protocol_identifier` u32 + `additional_metadata`. Known: archive `0x00050001`; routing `0x00000301` (metadata = sntrup761 onion public key); build fingerprint `0x51424901`; release subpatch `0x51424902` |
| public_key, signature | Falcon (see above) |
| last_received_frame, last_global_head_frame | u64 |

The canonical wire encoding is custom, not protobuf (peer_info.rs:443; Ed448 type constants 515-518 are legacy): see `encode_canonical_peer_info` before decoding.

### 5.3 Getting a node list without joining gossip

Options, best first:
1. Use the 4 seed IPs above on 8340 (archives, privileged, so never refused for the reserve).
2. Run a minimal libp2p client on 8336 (PQNoise + yamux over TCP, or QUIC), subscribe to the peer-info topic and collect signed PeerInfo. A throwaway Ed25519 identity can dial and run identify and ping there (diagnostics_dial.rs:4-9,552-562,695). The subscribe path is not exercised by that tool: not determined.
3. Public RPC `rpc.quilibrium.com:8337` (TLS; `NodeService.GetPeerInfo`, node.proto:716) is hosted outside the peer protocol and its policy is not in this repo (quil-client/src/rpc.rs:26): not determined.
4. `NodeService` on a node's local listener is plaintext and qclient-facing, not on 8340 (grpc.rs:3992-4010).
`ConnectivityService.TestConnectivity` is a stub that always returns success (stub_services.rs:645-661).

## 6. Onion relays (brief)

- Link layer: `OnionService.Connect` is a bidirectional gRPC stream on 8340 carrying cells. A source is accepted only if its `peer_id` equals the handshake identity, is non-empty, is not the node itself, and is in the receiver's PeerInfo cache advertising capability `0x301` (routing). Otherwise the cell is silently ignored (onion_service.rs:369-412,36-56).
- Therefore the originator must be a routing peer known to the first relay, which means it has published signed PeerInfo with the routing capability. A pure light client (no gossip) cannot start a circuit. Not determined whether PeerInfo from a non-prover is accepted for this.
- Crypto: per hop, sntrup761 KEM encapsulation to the relay's onion key (from PeerInfo capability `0x301` metadata); per-hop layer AES-256-GCM. No classical DH. (quil-p2p/src/onion/mod.rs:1-9,19-40)
- Limits: payload max 60000 bytes (`MAX_ONION_PAYLOAD`), cell `| cmd(1) | len(2 BE) | payload |`, cell cap 65536; 256 concurrent cells per node; relay circuits 65536 total, 256 per peer. (onion/cell.rs:155-170; onion/mod.rs:248; onion/node.rs:111; onion/relay.rs:39-43)
- Exit: when a DATA cell terminates at a node, the payload is `| target_peer_len(2 BE) | target_peer | method_len(2 BE) | method (UTF-8) | body |`. The exit dials the target's 8340 with its own identity and calls the method unary, with `body` = the request protobuf. Reply: `| status(1) | payload |` (0 = ok, response bytes; 1 = error, UTF-8 text). (onion_exit.rs:20-58,262-300)
- Exit rules: method must be in `ONION_EXIT_METHODS`; target must be a known routing peer with a public stream address (private addresses refused on mainnet); target cannot be the exit itself; at most 64 concurrent proxied RPCs, excess dropped silently; dial timeout 10 s; no explicit request timeout in the exit (derived). (onion_exit.rs:100-103,205-251; grpc.rs:4755-4764)
- Allowed methods (grpc.rs:4759-4764): `DispatchService/PutInboxMessage`, `DispatchService/GetInboxMessages`, `GlobalService/GetGlobalFrame`, `GlobalService/GetAppShards`. Paths use the `/quilibrium.node.global.pb.` prefix. Diagnostics is never allowed (test at grpc.rs:5151).
- Disabled by config `p2p.disableOnionRouting` (grpc.rs:4151-4155). Nodes without a `q-onion-key` secret run no relay dispatcher (4157-4221).

## 7. Test material

| What | Where | Use |
|---|---|---|
| Falcon pubkey to peer id, known answer: 897-byte key (hex in test) to `QmRECrGL6yDoMgSydFDN5bhnnpJLAByKVuieAbwmmAiodC` | falcon_identity.rs:137-148; same key in mainnet_genesis.json `archive_peers` | peer id derivation (1.3) |
| Varint of 897 = `81 07` | falcon_identity.rs:150-155 | protobuf encoding |
| Peer id equals libp2p `to_peer_id()` | falcon_identity.rs:122-135 | cross-check |
| All 4 bootstrap ids derive from genesis keys | engine/src/genesis.rs:1504-1520; quil-config/src/lib.rs:520 | pinning data |
| sntrup761 known answers: NIST-style KAT tuples, rejection, malformed keys, IETF draft KAT0/1 | crates/quil-sntrup761/tests/kat.rs and `tests/data/{tuples,rejection,malformed,draft-kat,continuity}.hex` | KEM interop (the crate is the node's backend) |
| Falcon sizes and sign/verify round trip (1281/897/666) | libp2p-identity/src/falcon.rs:177-221 | key handling; no fixed signature vectors |
| Handshake end to end over in-memory duplex and over loopback TCP | pqnoise_transport.rs:523-558; pqnoise_channel.rs:181-242 | behavior only; no fixed transcript bytes exist |
| Self-signature retry logic | pqnoise_transport.rs:581-627 | n/a |
| Inbox round trips, limits, quotas, key layout, no-overwrite, paging bounds | dispatch_service.rs:1006-1067,1170-1260,1275-1570; quil-store/src/dispatch.rs:276-400 | server behavior to match |
| Hub signature acceptance/rejection | dispatch_service.rs:1069-1170 | |
| 3-byte filter | no known-answer vector for `get_bloom_filter_indices` in this ref; only property tests (dispatch_service.rs:1170-1195; addressing.rs:366-386). The tests at addressing.rs:216-240 pin a different function (`get_bloom_filter`, SHA3-256 bit mask) | build a vector against a live node |
| Peer-info signature | peer_info.rs:1684+ (signed-as-published fixture) | PeerInfo decode |

## 8. Open questions and risks

1. Clatter `noise_pqxx` details (message count, token order, protocol-name string, prologue) are outside the repo. Use clatter 2.2.0 with the same features, or capture a handshake from a live node. Handshake-frame lengths should be logged and checked against sntrup761 sizes (1158 / 1039).
2. `DOMAIN_NONE` vs `DomainContext(&[])` Falcon signing: handshake uses `DOMAIN_NONE` + `HASH_ID_RAW` with `fn-dsa` 0.3.0. A different fn-dsa version or a FIPS 206 build might not verify. Test against a live node first.
3. Whether a non-Falcon identity (Ed25519) is accepted on 8340: not tested in source. A browser or phone client should generate Falcon-512 keys. Falcon signing is floating-point and needs care on WASM and mobile (the node retries and warns, pqnoise_transport.rs:47-51).
4. Browsers cannot open raw TCP. No WebSocket, WebTransport or HTTP gateway on 8340 was found (grep of quil-p2p, quil-node, quil-rpc). A browser client needs a proxy or a native bridge.
5. Rekeying and nonce limits of the transport session are inside clatter: not determined. Long-lived connections may need reconnect.
6. 3-byte filter has no known-answer vector; the CLI and server disagree for addresses over 32 bytes. Verify the filter against a live node (put, then read back).
7. Message paging is cursor-less. Confirm that a read at a boundary timestamp returns all rows (page budget cuts mid-timestamp possible). Use inclusive `from_timestamp` and de-duplicate.
8. Per-sender quota keys on the peer id, which is free to mint; the node-wide 4096 msg / 32 MiB per hour quota is the real bound. A busy node refuses puts with RESOURCE_EXHAUSTED; a client needs retry and multi-node fan-out.
9. Mailbox replication is not in this source: each node stores what it receives, with no replication seen in the cited files. `Sync` reads only the local store. Which nodes a recipient should poll, and how senders choose nodes, is a design question. Archives store all filters; non-archives may later enforce coverage (grpc.rs:4064-4080).
10. Retention is 7 days with hourly pruning; store cap 256 MiB per node; rows are dropped when the store is full. There is no delivery receipt and no delete.
11. Reserve rule: a light client is refused after the handshake when the node is above 7/8 of its connection cap. Per-source cap 512 for public IPs. Expect EOF with no status.
12. `GetShardVertex` only works against a node covering the application; whether archives cover every application is not determined. No proof is attached, so a malicious node can lie; the verification chain from a vertex blob to a GLOBAL frame (commitment scheme, quorum certificate check) is not specified here.
13. Seed IPs and the genesis key set are the only built-in trust roots; a rotation breaks pinning. The libp2p 8336 PeerInfo topic is the only node-discovery source and needs a gossip client; no 8340 RPC lists peers.
14. Onion origin needs a published PeerInfo with the routing capability; a light client probably cannot use onion routing without joining gossip.
15. Server-side HTTP/2 defaults (max frame size, header list) and tonic version details were not read; confirm interop with a stock h2 client (for example, Rust `h2` or `tonic`) over the PQNoise stream.
16. Version drift: this spec is for `v2.1.0.26`. The wire is "Rust-only protocol id ... 1.0.0" (pqnoise_transport.rs:17,42). Nodes on other releases may differ; the PeerInfo `version`/`release` fields show the node release.
