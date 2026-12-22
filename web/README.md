# Haydn Web Companion (Seed-Free Browser Linking)

This companion web app pairs with the Haydn Android phone app using **seed-free device-key authorization** (`AGENTS.md §2.6`):

- **Never asks for your 24-word recovery seed.**
- Generates a browser-local device keypair and sends ONLY its public authorization over an ephemeral AES-256-GCM pairing channel (`POST /v1/pairing/{session_id}`).
- The pairing key lives solely in the QR/link fragment (`#k=...`) and never reaches the relay.
- Your phone approves the request by publishing a revocable `AccountStatement` revision `N+1`, so you can remove a linked browser in one tap from **You → Linked devices**.

> Note: Full post-quantum messaging inside the browser uses the `coppice-client` WASM worker once upstream adds seed-free `Account::open(Mode::CreateForAccount)` (tracked in `core/haydn-core/tests/p0_4_upstream_gates.rs`).
