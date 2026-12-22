# Self-Hosting `haydn-space-node` (1-Click Community Space Hub)

Run your own portable Haydn Space hub (or one of a 3-hub EU failover trio: Primary FI + Backup AT + Backup PL) in under 2 minutes behind Caddy or Nginx TLS.

## Quick Start (Docker Compose)

```bash
export HAYDN_SPACE_PUBLIC_ORIGIN="https://space.yourdomain.tld"
export HAYDN_SPACE_OPERATOR="my-community-hub"
docker compose -f services/haydn-space-node/deploy/docker-compose.yml up -d --build
```

Put a TLS reverse proxy (Caddy/Nginx) in front of `127.0.0.1:8788` with WebSocket upgrade enabled for `/v1/streams`:

```caddyfile
space.yourdomain.tld {
    reverse_proxy 127.0.0.1:8788
}
```

## Security & Architecture Guarantees
- **Falcon-512 Authentication:** Every session (`/v1/session`) and every `PublicSigned` message requires an origin-bound post-quantum Falcon-512 `RequestProof` with replay protection.
- **Audio-Only Hosted Spaces:** Hosted Spaces strictly reject video SDP negotiation (`m=video`).
- **Crash-Safe Storage:** 16 MiB immutable segmented append-only logs with CRC32 torn-tail recovery and O(1) segment expiration.
- **Zero-SPOF Standby Replication:** Export/apply Merkle-verified snapshots across independent standby hubs via `GET/POST /v1/spaces/{space_id}/replicate` with monotonic revision anti-rollback.

## Phase 7 Options: Large Audio Stages (SFU) & Quilibrium Manifest Anchoring

- **Audio-Only SFU Bridge (100-1,000+ listeners):** Enable the optional LiveKit sidecar with `docker compose --profile sfu up -d` and pass:
  - `--sfu-url wss://sfu.yourdomain.tld`
  - `--sfu-api-key <key>`
  - `--sfu-api-secret <secret>`
  JWT grants issued by `POST /v1/spaces/{space_id}/voice/{channel_id}/sfu-token` strictly enforce `canPublishSources: ["microphone"]` (or `[]` for Listeners) and `canPublishData: false` (zero video).
- **Quilibrium L1 `SpaceManifest` Anchoring:** Pass `--quil-node-addr <local-or-approved-host:8340>` to prepare `InboxMessagePut` protobuf frames on `POST /v1/spaces/{space_id}/anchor` (never dials public mainnet by default).
