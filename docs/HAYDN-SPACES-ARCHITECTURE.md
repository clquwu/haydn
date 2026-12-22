# Haydn Spaces — Locked Zero-SPOF Architecture & Infrastructure Cost Model

**Date:** 2026-12-18  
**Status:** Locked Target Architecture (Post-Beta — do not build until current Beta milestones are closed)  
**Basis:** 3 rounds of independent dual-agent (Gemini + Codex) empirical benchmarks (`Round 0 -> Round 3` ceiling) + `docs/QUILIBRIUM-BETA-INFRA.md`.

---

## 1. Core Architecture: Quilibrium Control Plane + Federated Multi-Tenant Hubs (Option 2b+ Zero-SPOF)

To achieve **1,000 to 100,000-member Spaces** with **no single point of failure**, **no vendor lock-in**, **no user payments**, and **no files or 100k message firehose on Quilibrium** (`AGENTS.md §2.4`), Haydn splits Spaces cleanly into three layers:

```
                         ┌─────────────────────────────────────────┐
                         │   QUILIBRIUM (Zero-SPOF Control Plane)  │
                         │  • Falcon-512 SpaceManifest (1–2 KiB)   │
                         │  • 2-of-3 Admin Quorum & Role Policy    │
                         │  • membership_root & revocation_root    │
                         │  • Active Hubs [Big Primary, B1, B2]    │
                         └───────────────────┬─────────────────────┘
                                             │ 1–2 KiB batched checkpoints
          ┌──────────────────────────────────┼──────────────────────────────────┐
          ▼                                  ▼                                  ▼
 ┌───────────────────────────┐    ┌─────────────────────┐    ┌─────────────────────┐
 │  1× BIG PRIMARY SERVER    │───▶│  Backup Server 1    │    │  Backup Server 2    │
 │  (Provider A)             │───▶│  (Provider B)       │    │  (Provider C)       │
 │  • Multi-tenant Spaces    │    │  • Hot standby hub  │    │  • Hot standby hub  │
 │  • haydn-relay + TURN/SFU │    │  • 2-hop OHTTP peer │    │  • 2-hop OHTTP peer │
 │  • Quilibrium Node + Sia  │    │  • Quilibrium + Sia │    │  • Quilibrium + Sia │
 └─────────────┬─────────────┘    └──────────┬──────────┘    └──────────┬──────────┘
               │ Active Foreground WS        ┆ Parked (64 B)            ┆ Parked (64 B)
               │ (4 KiB bounded drains)      ┆ + 80 B push wake         ┆ + 80 B push wake
               └─────────────────────────────┴──────────────────────────┘
                                             │
                                  Mobile Client (Haydn)
                     • Selective Multi-Hub Hibernation + 2-hop OHTTP
                     • Optional 1-Click Self-Host Management for communities
                       that bring their own VPS (0 cost on Haydn's bill!)
```

### How Every Single Point of Failure Is Eliminated (1 Big Primary + 2 Independent Backups)
1. **Links & Discovery Never Hardcode One Server:**
   - A Space's permanent identifier is derived from its founder's **Falcon-512 root key** (`haydn://space/<space_id>`).
   - Clients resolve the Space's latest `SpaceManifest` (`manifest_revision`, `previous_manifest_hash`, `2-of-3` admin signatures, `membership_root`, `revocation_root`, and `active_hubs: [Primary, Backup 1, Backup 2]`) directly from **Quilibrium** (or any reachable node serving a Quilibrium-verifiable proof).
2. **1 Big Multi-Tenant Primary + 2 Smaller Independent Backup Servers:**
   - **Big Primary (Provider A):** Handles normal day-to-day multi-tenant Spaces fanout, search, DMs, TURN/SFU, Quilibrium anchoring, and Sia caching at ultra-low cost per community.
   - **2 Independent Backups (Providers B & C):** Smaller boxes on separate providers serving as (a) **2-hop OHTTP IP-hiding peers**, (b) **independent Quilibrium anchor + Sia `renterd` + TURN failover**, and (c) **hot standby mirrors** receiving async 250 ms batch / 16 MiB segment replicas from the Primary.
   - **Automatic Failover:** If the Big Primary goes down or gets DDoS'd, clients read the Quilibrium manifest and fail over seamlessly to **Backup 1 / Backup 2** with zero broken invites.
3. **Optional 1-Click Community Self-Hosting (Zero Cost on Haydn's Bill):**
   - Communities that want full sovereignty can deploy the **exact same `haydn-space-node` binary** on their own `$5/mo` VPS via a **1-click community deployment & management flow** (guided Docker/cloud-init setup + automatic Falcon-signed Quilibrium manifest update). Those servers are funded and operated by the communities themselves and do **not** appear on Haydn's bill.
3. **Selective Multi-Hub Hibernation (Round 3 Ceiling Winner):**
   - A user in 50 Spaces distributed across 3–4 independent hubs keeps **only 1 live foreground WebSocket** open (with **4 KiB bounded TLS drains**) and **parks the other hubs** (`64 B` session state + `80 B` opaque encrypted push wake token for `@mentions`).
   - Result: **1.10 KiB/user** tuned Linux kTLS (`4.84 KiB/user` OpenSSL) server RAM, **164 mobile radio wakeups/day** (`-99.77%` vs 50 direct Option 1 servers), and **3–4 operator anti-correlation privacy** (enhanced by **2-hop OHTTP** at just `+127 B` / `+0.61%` on 10-message pages).
4. **Honest 3-Tier Channel Model (`privacyClaims` Rule):**
   - **Public Channels (up to 100k+):** Sequencer Batch Merkle Falcon-512 (`26–33 B/msg` wire, `21.7 B/msg` archive via Columnar Zstd-9+Dict; `7.25 Mbps` @ 100k online with 2% active viewport) or Tick-Batched PQ-TESLA (`41.6 B/msg`, 100% PQ zero-trust per-author, `0.11 µs` verify). Label: *"Public. Signed by author. Members and hosting server can read messages."*
   - **Members-Only Channels (up to 100k):** Server-enforced ACL + Columnar Zstd-9+Dict (`13–22 B/msg`). Mandatory `privacyClaims = false` badge.
   - **Private Vault Channels (≤ 64–128 devices; scalable post-PR #6):** Native **`coppice-client`** PQ E2EE (with upstream PR #6 `CoverTree` + parallel NTRU KEM giving **389× faster `wrap_cover`**). Full `privacyClaims = true`.
   - **Voice / Stage Rooms (Audio-Only on Hosted Infrastructure):** Dedicated **LiveKit / Mediasoup SFU** on the 3 servers (top-4 active speaker forwarding, cascaded edge SFUs above 1,000 listeners, SFrame E2EE `<0.12%` CPU, strict `RELAY_ONLY` ICE when IP hiding is enabled). **Video calls are strictly excluded from hosted Spaces** (video stays 1:1 DMs / small private rooms only; self-hosted community servers may optionally enable video on their own SFU at their own bandwidth cost).
5. **Storage, Search & Media Without Re-Bloating:**
   - **Encrypted streams:** 16 MiB immutable segmented flat log (`0.0055%` overhead, `121k msg/s` NVMe durable writes, `1.00 ms` 14-day rolling `unlink` expiry; **never compress ciphertext**).
   - **Public signed streams:** Columnar Zstd-9+Dict 256-msg blocks (`21.7 B/msg`, `0.20 GiB / 10M msgs`) + **Block-Roaring search index** (`3.95 B/msg`, `-94.4%` vs FTS5) + **Front-Coded/FST 100k autocomplete** (`0.88 MiB`).
   - **Media & Avatars:** **No files on Quilibrium.** Offline files, voice notes, and Space attachments go to **Sia (`renterd`)** with 7-day rolling retention + hot NVMe cache on the 3 servers; avatars use **4 KiB BLAKE3 content-addressed AVIF/WebP** (`-99.1%` flash, `0.08 Mbps` origin egress).

---

## 2. Expected Monthly Cost Breakdown: 1 Big Primary + 2 Small Independent Backup Servers + Sia + Quilibrium (Per 1,000 Active Users)

> **Scope:** Covers **your** 3-server cluster (1 Big Primary + 2 Small Independent Backups) + Sia + Quilibrium for Haydn messaging, calls, and hosted multi-tenant Spaces. **Community self-hosted Space servers are excluded (`$0` on your bill)** — communities that opt into 1-click self-hosting pay their own VPS provider directly.

### Unit Pricing Basis (Current Market Rates + Verified Benchmarks)
- **3 Independent Servers (1 Big Primary + 2 Small Backups across 3 providers, e.g. Hetzner + Netcup + OVH, each with independent QUIL float & Sia `renterd` seed):**
  - *Launch → 50k Active Users Tier:*
    - **1× Big Primary:** `8 vCPU (AVX-512), 32 GB RAM, 500 GB–1 TB NVMe, 20+ TB/mo bw` = **`$25–$40 / mo`**
    - **2× Small Independent Backups:** `4 vCPU (AVX-512), 8–16 GB RAM, 160–200 GB NVMe, 20 TB/mo bw` each = **`2 × $10–$15 = $20–$30 / mo`**
    - **Cluster Floor Total:** **`$45–$70 / mo`** (carries 1k all the way to ~50k active users!).
  - *Scale Tier (50k → 100k+ Active Users):*
    - **1× Big Primary:** `16 vCPU (AVX-512), 64 GB RAM, 2–4 TB NVMe, 10 Gbps` = **`$60–$85 / mo`**
    - **2× Independent Backups:** `8 vCPU (AVX-512), 16–32 GB RAM, 500 GB–1 TB NVMe, 1–10 Gbps` each = **`2 × $20–$30 = $40–$60 / mo`**
    - **Scale Cluster Total:** **`$100–$145 / mo`** (~45% cheaper than running 3 identical big servers!).
- **Sia Decentralized Storage (`renterd`):** Median network effective storage (with 3× erasure coding) **`~$3.05–$3.66 / TB / month`**, download egress **`~$1.85–$2.38 / TB`**, upload ingress **`~$0.02 / TB`**, plus minor contract formation fees.
- **Quilibrium (`QUIL`):** Batched hypergraph vertex anchoring (up to 256 vertices / ~3.9 MiB per tx) **`~$0.0011 / GiB`** (`docs/QUILIBRIUM-BETA-INFRA.md` §2.1); QStorage / world-state benchmark **`~$0.02 / GB / month`** + `$0.0005 / 1k req` above the 5 GB free tier.

### A. Per-1,000 Active Users Workload Assumptions (Realistic Active Messenger + Hosted Spaces)
- **Chat text & Spaces streams (1k active users, 10% concurrent, 2% hot viewport, Round 3 Zstd-Dict):** `~30–60 GB/mo` total egress, `<1 GB/mo` compressed log growth.
- **Voice/Video TURN & Stage Audio SFU (1k active users):** Spaces are **audio-only** (`64 kbps` Opus / `256 kbps` 4-speaker Stage); video is limited to 1:1 DMs only. Avg `30 min` voice/user/mo + occasional 1:1 DM video ≈ **`~20–80 GB/mo`** per 1k active users (fits effortlessly inside Hetzner AX42's unlimited 1 Gbps + 2 backups' 3.5–4.5 Gbps).
- **Sia 7-day encrypted media & voice notes (1k active users):** ~80% of online 1:1 files go P2P/NVMe cache; remaining offline & Space attachments = `50–150 MB/user/mo` uploaded → **`12–35 GB`** rolling 7-day active storage + **`100–300 GB/mo`** Sia download egress (cache misses).
- **Quilibrium batched anchoring (1k active users):** Account statements, `@handles`, day-6 DM parking, recovery directory roots, and Space manifest/failover checkpoints = **`~0.10–0.25 GiB/mo`** total anchored state.

### B. Total Expected Cost Table (Fixed Launch Floor vs. Scaled Cost per 1,000 Active Users)

| Cost Component | **At 1k Active Users** *(Launch Floor)* | **At 10k Active Users** *(per 1k)* | **At 100k Active Users** *(per 1k)* | Notes |
|---|---:|---:|---:|---|
| **1 Big Primary + 2 Small Backups** | **$45.00 – $70.00 / mo** | $45–$70 total (**$4.50 – $7.00 / 1k**) | $100–$145 total (**$1.00 – $1.45 / 1k**) | 1 big server + 2 smaller independent failover/OHTTP boxes; same launch boxes carry **1k → ~50k** active users! |
| **Sia (`renterd`)** (7-day media/files/voice) | **$0.40 – $1.10 / mo** | $4–$11 total (**$0.40 – $1.10 / 1k**) | $40–$110 total (**$0.40 – $1.10 / 1k**) | Linear with media (`~$0.04–$0.12` storage + `$0.21–$0.63` egress + `$0.15–$0.35` contracts per 1k; heavy media up to `$3.50/1k`). |
| **Quilibrium (`QUIL`)** (Manifests, handles, parking) | **$0.01 – $0.15 / mo** | $0.10–$1.50 total (**$0.01 – $0.15 / 1k**) | $1–$15 total (**$0.01 – $0.15 / 1k**) | Batched 256-vertex writes (~0.1–0.25 GiB/mo per 1k users); **zero files & zero 100k chat firehose** on Quilibrium. |
| **Community Self-Hosted Space Servers** | **$0.00** *(excluded)* | **$0.00** *(excluded)* | **$0.00** *(excluded)* | Paid directly by self-hosting communities (with optional 1-click deployment & management). |
| **Optional: Heavy Video/Stage SFU Overage** | $0.00 *(inside 60 TB bw)* | $0.00 *(inside 60 TB bw)* | $0–$100 total (**$0.00 – $1.00 / 1k**) | Only if relayed video/Stage audio exceeds included 60–90 TB/mo across the 3 servers. |
| **TOTAL MONTHLY COST (YOUR BILL)** | **`$45.41 – $71.25 / mo`** | **`$49.10 – $82.50 / mo`** | **`$141 – $370 / mo`** | — |
| **EFFECTIVE COST PER 1,000 ACTIVE USERS** | **`$45.41 – $71.25 / 1k`** *(fixed 3-box floor)* | **`$4.91 – $8.25 / 1k`** | **`$1.41 – $3.70 / 1k`** | **`$0.0014 – $0.0037` per active user / month at 100k scale!** |

### Key Economic Takeaway
- **Day-1 minimum (1 Big Primary + 2 Small Independent Backups + Sia + QUIL):** **`~$46–$71 / month` total** — and those exact 3 boxes carry you all the way to **~50,000 active users** before upgrading.
- **Steady-state marginal cost per 1,000 active users (at 100k scale):** **`~$1.41 – $2.70 / month per 1,000 active users`** without heavy video overages (up to `$3.70 / 1k` with heavy Stage/video), with **Sia (`$0.40–$1.10/1k`)** and **Quilibrium (`$0.01–$0.15/1k`)** remaining tiny fractions of the bill.
