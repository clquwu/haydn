# Haydn — Quilibrium-First Beta Infrastructure & Per-Component Failover Spec

**Date:** 2026-12-17  
**Status:** Locked Beta Infrastructure Architecture  
**Core Goal:** Maximize direct use of the **Quilibrium network** and **direct P2P** from Day 1 — never rely on custom SimpleX-like central messaging relays — while keeping the small, physically unavoidable support layer **fully redundant across 2 independent providers with per-component failover**.

---

## 1. What Runs Directly on Quilibrium & P2P (Zero Custom Server)

| Capability | Primary Path (Zero Haydn Server) | Basis / Verified Evidence |
|---|---|---|
| **Live 1:1 DMs & Small Groups (`< 7 days`)** | Direct phone → **2–3 Quilibrium nodes (`DispatchService`, TCP `8340`, PQNoise + Falcon-512 + HTTP/2 gRPC)** | `filestoragequil/docs/private-chat-spikes.md` Test 1 (0.2–1.0 s on mainnet) & Test 8b: tuning Coppice to `Limits.roster_capacity = 4` (DM) / `8` (small groups) + `tickets = 2` keeps max non-attachment record at **12.7 KB** (DM creation = 10.5 KB / 9 records, setup = 60.4 KB), fitting natively inside Dispatch's **65,400 B** payload cap. Small 293 B directory records bundle up to 64 KiB; `coppice::answer_fetch` (`RosterProof` / `RosterSearch`) runs **client-side** over local SQLite cache. |
| **Private First Contact & Encrypted Call Signaling** | Direct **Quilibrium `DispatchService`** + self-contained QR / invite links | Single-use signed NTRU offers and encrypted WebRTC `CallOffer`/`CallAnswer`/`CallIce`/`CallEnd` payloads fit cleanly under 64 KiB. |
| **Persistent Anchored Reads** (`@handles`, `AccountStatement`s, Day-8+ parked msgs, opt-in archive) | Direct **Quilibrium hypergraph reads** (`AppShardService.GetShardVertex`, TCP `8340`) | `filestoragequil/docs/quilibrium-notes.md` §6 (20–27 ms per read). Reads fall back across Server A node → Server B node → Quilibrium archives. |
| **Online Files & Voice Notes (~80%)** | Direct phone-to-phone via **`iroh`** (QUIC hole-punching) | Zero server bandwidth, zero files on Quilibrium. |
| **Voice / Video Call Media (~80–85%)** | Direct **WebRTC P2P** (ICE + STUN) | Signaling is E2EE inside Coppice; media flows directly phone-to-phone unless NAT blocks UDP or *"Hide my IP"* is enabled. |

---

## 2. What Physically Requires a Thin Server — 2× Identical Redundant Nodes

Four minimal, blind, zero-plaintext server capabilities cannot run on phones or Quilibrium Dispatch alone:
1. **Quilibrium Anchor Worker + Synced Node** — Phones cannot run the 11–30 s AVX-512 QUIL lattice prover and users never pay QUIL. Batches up to 256 hypergraph vertices (~3.9 MiB) per single QUIL payment (~\$0.0011/GiB) for: **`@handles`**, **day-6 parking** (before Dispatch's 7-day prune), **>7d durable roots**, and **opt-in text archive**. Syncs Haydn's domain so anchored vertices stay readable immediately.
2. **Sia Renter (`renterd`)** — Hard rule: **no files on Quilibrium**. Uploads 7-day client-encrypted offline files/voice notes (random object IDs, no filenames) to independent Sia hosts (~\$3.4/TB) with hot NVMe download cache.
3. **Stateless TURN (`coturn`)** — Encrypted packet relay *only* for symmetric cellular NATs or when *"Hide my IP from contacts"* (`RELAY_ONLY` ICE policy) is enabled. *(Later replaceable by Quilibrium node operators paid in QUIL.)*
4. **Thin Public Edge** — `Caddy` (auto-HTTPS TLS, zero IP/path/body/token access logs), static zero-script `/i/{token}` invite landing page, ephemeral TURN HMAC credentials, and optional content-free wake-up push relay (UnifiedPush / future APNs).

### Renting Spec: 2× Identical Nodes on 2 Independent Providers (~€28–38/month total)

| Box | Provider | Recommended Hardware | Cost | Isolation Inside Each Box |
|---|---|---|---|---|
| **Server 1 (`op1.<domain>`)** | Provider A (e.g. Hetzner) | **4 vCPU with AVX-512** (verify `lscpu \| grep avx512`), **16 GB RAM**, **200–250 GB NVMe**, **20 TB/mo bw**, Ubuntu 24.04 | ~€14–19/mo | 3 isolated Linux users/containers: **(1) Public Edge** (`Caddy`, `coturn`, `haydn-relay` — **zero wallet access**), **(2) Quilibrium Node & Anchor Worker** (own small QUIL float), **(3) Sia `renterd`** (own small Siacoin float). |
| **Server 2 (`op2.<domain>`)** | **Provider B** (e.g. Netcup / OVH / DO) | Identical: **4 vCPU with AVX-512**, **16 GB RAM**, **200–250 GB NVMe**, **20 TB/mo bw**, Ubuntu 24.04 | ~€14–19/mo | Identical 3-tier isolation with **independent QUIL float** and **independent Siacoin float & contracts**. |

### Mandatory Multi-Node Wallet Rules
- **NEVER share `keys.yml` (QUIL wallet) active-active** across Server 1 & Server 2 — UTXO coins will collide. Each box holds its own small operating QUIL float (e.g. 0.5 QUIL) writing to the same Haydn domain (Quilibrium finality resolves any race cleanly).
- **NEVER share a Sia `renterd` seed/bus DB active-active** across Server 1 & Server 2. Each box holds its own small Siacoin float and independent host contracts.
- **Open firewall ports on both boxes:** `80/tcp`, `443/tcp` (Caddy HTTPS), `3478/udp+tcp` (STUN/TURN), `5349/tcp+udp` (TURNS over TLS), `49152–65535/udp` (WebRTC TURN media). Keep Quilibrium RPC (`8337`) and `renterd` admin ports strictly on `127.0.0.1`.

---

## 3. Per-Component Health & Partial Failover Contract

Failure of **one subsystem** on Server 1 MUST NOT disable healthy subsystems on Server 1 — clients route each capability independently across `[op1, op2]`.

### Server Contract (`GET /v1/health`)
`services/haydn-relay` MUST expose per-subsystem readiness (not just a single boolean):

```json
{
  "ok": true,
  "operator": "haydn-op1",
  "deployment": "ba3ba07ff2d7a05eb3dc5db259451a82a20d00ac9a3eeed3980d1cef3ec8fb80",
  "version": "0.1.0-beta",
  "services": {
    "edge": true,
    "quil_anchor": true,
    "sia": true,
    "turn": true,
    "wake": true
  }
}
```

### Client Failover Matrix (`mobile/shared`)

| Subsystem | Independent Client List | Partial Failure Behavior |
|---|---|---|
| **Live Messaging (`< 7d`)** | `quilNodes: [node1:8340, node2:8340, ...]` | Direct to Quilibrium nodes; unaffected by Server 1 or Server 2 outages. |
| **TURN Calls** | `turnOperators: [op1, op2]` | Fetch ephemeral TURN creds from all healthy `services.turn == true` operators and pass **all** into WebRTC `iceServers`. ICE fails over in milliseconds. When `hideIpFromContacts == true`, enforce `RELAY_ONLY` (never fall back to direct IP). |
| **Quilibrium Anchoring (`@handles`, day-6 parking)** | `anchorOperators: [op1, op2]` | Select first operator with `services.quil_anchor == true`; on 503/timeout/breaker trip, immediately retry on the next operator. |
| **Sia Offline Files & Voice Notes (7-day)** | `siaOperators: [op1, op2]` | Select first operator with `services.sia == true` for uploads (and optionally mirror small voice notes `< 512 KiB` to both operators!). `EncryptedMediaRef` carries `mirrors: List<MediaMirrorRef>` so downloads try every listed mirror in order. Nightly metadata backup of `renterd` bus DBs allows cross-server slab recovery if a host dies mid-week. |
| **Wake Pings & Invite Previews** | `edgeOperators: [op1, op2]` | Independent retry across `[op1, op2]` on timeout/5xx. |

---

## 4. Implementation Readiness Checklist (for Codebase)
1. **`services/haydn-relay`:**
   - Extend `GET /v1/health` with `services: { edge, quil_anchor, sia, turn, wake }` driven by live local subsystem probes (HTTP 503 on any individual disabled/unhealthy route without taking down healthy routes).
   - Keep zero-wallet separation between public HTTP handlers and the Quilibrium Anchor / Sia Renter backends (communicating via local socket/queue/internal API).
2. **`mobile/shared` (`HaydnEvent` + `RelayApi` + `HttpRelayClient`):**
   - Support `mirrors: List<String>` (or operator URLs) inside `EncryptedMediaRef` so voice notes and offline files can download from Server 1 or Server 2 seamlessly.
   - Maintain per-capability operator health & failover (`anchor`, `sia`, `turn`, `wake`) instead of a single all-or-nothing operator switch.
   - Pass **all** healthy TURN servers into WebRTC `iceServers` simultaneously.
3. **Deployment artifacts (when ready for Beta launch):**
   - Provide one reusable `deploy/docker-compose.yml` + `Caddyfile` + `turnserver.conf` template deployable identically to `op1` and `op2` with separate env secrets (`QUIL_WALLET`, `SIA_SEED`, `TURN_SECRET`).
