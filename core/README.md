# `core/` — Haydn Rust Core (P0 Gate)

This directory will host the Rust workspace for Haydn:
- Pinned `QuilibriumNetwork/coppice-client` dependency (record exact commit SHA & verify `engine-origin.json`).
- `haydn-core`: encrypted event envelope, monotonic `u64` crash-safe send journal (`send_once_checked`, `FixedAccounts::direct`), Quilibrium light client (`docs/private-chat-quil-client-spec.md`), delivery conformance adapter (Dispatch vs. Coppice relay), `iroh` / Sia file transfer coordination.
- See `docs/START-HERE.md` and `docs/HAYDN-UNIFIED-PLAN.md` §3–§4 for the exact P0 tasks and exit gates.
