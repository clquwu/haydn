# Haydn 3-Provider EU Trio Production Deployment Bundle

Zero shared provider, zero shared datacenter, 3 distinct EU countries:

| Role | Provider & Region | Services |
|---|---|---|
| **Primary** | Hetzner AX42 (Helsinki, Finland) | `haydn-relay` (OHTTP + TURN creds + Sia), `haydn-space-node` (Primary + SFU grants), `livekit` (audio-only SFU), `coturn` (TURN/TLS), `sia-renterd`, `caddy` |
| **Backup 1** | Netcup RS 1000/2000 G11 (Vienna, Austria) | `haydn-relay` (2-hop OHTTP peer), standby `haydn-space-node`, backup `coturn`, `caddy` |
| **Backup 2** | OVHcloud VPS (Warsaw, Poland) | `haydn-relay` (2-hop OHTTP peer), standby `haydn-space-node`, backup `coturn`, `caddy` |

## Offline Pre-Flight Validation

```powershell
pwsh services/haydn-node/deploy/eu-trio/scripts/validate-eu-trio.ps1
```

## Step-by-Step Deployment

1. **DNS A/AAAA records** pointing each node's `RELAY_DOMAIN`, `SPACE_DOMAIN`, `TURN_DOMAIN`, and (Primary only) `SFU_DOMAIN` to its respective VPS IP.
2. **Firewall (inbound):** Allow `80/tcp`, `443/tcp`, `3478/tcp+udp`, `5349/tcp`, `49152-49400/udp` (TURN), and on Primary `7881/tcp` + `50000-50200/udp` (LiveKit audio SFU).
3. **Generate unique secrets per host** (`openssl rand -hex 32`) and copy `.env.example` -> `.env` on each host. Never reuse secrets across providers.
4. **Bring up each node:**
   ```bash
   docker compose up -d --build
   ```
5. **Verify 2-Hop OHTTP peering & standby health:**
   ```powershell
   pwsh services/haydn-node/deploy/eu-trio/scripts/validate-eu-trio.ps1 -LiveCheck `
     -RelayOrigins https://fi-relay.haydn.example,https://at-relay.haydn.example,https://pl-relay.haydn.example `
     -SpaceOrigins https://fi-space.haydn.example,https://at-space.haydn.example,https://pl-space.haydn.example
   ```
6. **Optional Live Quilibrium Mainnet Anchor Broadcast (Explicit Opt-In Only):**
   Public Quilibrium mainnet dialing is **disabled by default** (`enable_mainnet_anchor_broadcast = false`). Only after explicit operator approval, set `QUIL_NODE_ADDR` and `QUIL_PEER_ID` in Primary `.env` and uncomment the three `--quil-*` / `--enable-mainnet-anchor-broadcast` flags in `primary-fi-hetzner/docker-compose.yml`.

## Zero-Log Guarantees
- Every container uses `logging: driver: none`.
- Every `Caddyfile` discards access logs (`output discard`).
- `coturn` runs with `--no-stdout-log --log-file=/dev/null` and blocks RFC 1918 / link-local peer IPs.
