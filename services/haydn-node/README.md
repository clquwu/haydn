# haydn-node — Verifiable, Zero-Log Haydn Operator Node

`haydn-node` packages `services/haydn-relay` (Coppice delivery replica, signed account statement registry, sealed invites/handles, unlinkable capability-token mailboxes, 7-day encrypted media blobs, zero-knowledge backup slots, and 2-hop OHTTP gateway) alongside `coturn` TURN relaying for IP-private WebRTC calls.

## Security & No-Log Guarantees
- **Zero-account, minimal-metadata design:** The node never stores plaintext messages, display names on invites, sealed username requests, or 24-word recovery phrases.
- **No request logging:** `haydn-relay` writes zero HTTP access logs, IP addresses, request bodies, tokens, or account identifiers. Both Docker (`logging: driver: none`) and systemd (`StandardOutput=null`) drop runtime stdout/stderr.
- **Reproducible builds & TEE Remote Attestation:** Build deterministically with `./scripts/reproducible-build.sh` or deploy inside an **AWS Nitro Enclave** / **AMD SEV-SNP** / **Intel TDX** confidential VM (`Dockerfile.tee`) so Haydn clients can verify `GET /v1/attestation` against pinned open-source PCR0 measurements.

## Quick Start (Docker Compose — Relay + TURN)
```bash
cp deploy/.env.example deploy/.env
# Edit deploy/.env: set HAYDN_PUBLIC_ORIGIN, HAYDN_OPERATOR_NAME, HAYDN_TURN_SECRET
docker compose -f deploy/docker-compose.yml up -d
```

## Hardened systemd Deployment (Bare Metal / Linux VM)
```bash
./scripts/reproducible-build.sh
sudo install -m 0755 target/release/haydn-relay /usr/local/bin/haydn-relay
sudo cp deploy/systemd/haydn-node.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now haydn-node
```

## 2-Hop OHTTP IP-Hiding Peering (Production Default)
In production deployments with 2+ independent operator nodes (Node A and Node B), Haydn clients automatically enable **2-hop OHTTP** by default:
- Requests destined for **Node B** bounce through **Node A** as the Hop-1 OHTTP gateway (`Node A -> Node B`).
- Requests destined for **Node A** bounce through **Node B** as the Hop-1 OHTTP gateway (`Node B -> Node A`).
- On single-node local dev setups (only 1 server configured and no explicit gateway URL pinned), clients connect directly to that single node and display the direct status honestly. Once 2-hop OHTTP is active, forwarding is **fail-closed** (never silently downgrades to direct IP).

Configure each production node to allowlist its peer(s):
```bash
# On Node A (https://op1.haydn.example):
export HAYDN_OHTTP_ALLOWED_TARGETS="https://op2.haydn.example"

# On Node B (https://op2.haydn.example):
export HAYDN_OHTTP_ALLOWED_TARGETS="https://op1.haydn.example"
```
- Hop-1 sees the client's IP address but cannot decrypt inner payloads or headers (ephemeral X25519 + HKDF-SHA256 + ChaCha20-Poly1305).
- Hop-2 processes the inner Haydn API request but never sees the client's IP address.
- OHTTP forwarding is **fail-closed** and strictly allowlisted (never acts as an open proxy).

## Reproducible TEE Enclave Deployment (AWS Nitro / AMD SEV-SNP)
1. Build the deterministic enclave image:
   ```bash
   docker build -f Dockerfile.tee -t haydn-node-tee:reproducible ../..
   nitro-cli build-enclave --docker-uri haydn-node-tee:reproducible --output-file haydn-node.eif
   ```
2. Publish the resulting `PCR0` measurement and `SHA-256` binary hash alongside your release tag.
3. Point `HAYDN_ATTESTATION_QUOTE_FILE` to the enclave-generated attestation quote JSON (`mode`, `pcr0_hex`, `quote_b64`). Clients pin your `PCR0` in **Settings → Advanced → Relay Verification** to see **"Verified no-log enclave"**.
