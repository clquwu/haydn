#!/usr/bin/env python3
"""Cross-platform verification of the pinned coppice-client commit and engine-origin.json."""
import hashlib
import json
import subprocess
from pathlib import Path

EXPECTED_COMMIT = "3a588983b8bf3a0e184d8c1f94c5efe1e9d85f77"
EXPECTED_CHANGES = {
    "build.rs", "src/archive.rs", "src/archive/objects_sqlite.rs", "src/client.rs",
    "src/client/pages.rs", "src/driver.rs", "src/lib.rs", "src/storage.rs",
    "src/storage/keys.rs", "src/storage/keys/apple.rs", "src/storage/sqlite.rs",
    "src/storage/sqlite/sections.rs", "tests/sqlite.rs", "src/history.rs",
    "src/network.rs", "src/concealed/proxy.rs", "tests/network.rs", "src/transport.rs", "tests/flows.rs", "tests/bootstrap.rs",
    "src/authority/approvals.rs", "docs/lifecycle.md", "docs/deployment.md",
    "src/replication.rs", "tests/driver.rs", "src/replication/sqlite.rs", "src/crypto.rs",
    "src/crypto/oqs.rs", "src/governance.rs", "src/authority.rs", "src/inventory.rs",
    "src/inventory/durable.rs", "src/client/tests.rs", "src/bootstrap.rs",
    "src/directory.rs", "src/ratchet.rs", "src/shared.rs", "native/bridge.c", "native/keychain.m",
}
EXPECTED_ADDITIONS = {
    "src/client/send_operations.rs", "tests/send_recovery.rs", "native/seeded_falcon.c",
    "src/client/enrollment_receipts.rs", "src/client/inventory_operations.rs",
    "src/introduction.rs", "src/governance/host.rs", "src/governance/child.rs",
    "src/governance/document.rs",
}


def main() -> None:
    repo_root = Path(__file__).resolve().parents[2]
    coppice = repo_root / "core" / "vendor" / "coppice-client"
    head = subprocess.check_output(
        ["git", "-C", str(coppice), "rev-parse", "HEAD"], text=True
    ).strip()
    if head != EXPECTED_COMMIT:
        raise SystemExit(f"Pinned commit mismatch: got {head}, expected {EXPECTED_COMMIT}")

    if subprocess.check_output(["git", "-C", str(coppice), "status", "--porcelain"], text=True).strip():
        raise SystemExit("core/vendor/coppice-client has changes that aren't committed")

    original = json.loads((coppice / "engine-origin.json").read_text("utf-8"))["files"]
    engine = coppice / "engine"
    missing = [name for name in original if not (engine / name).is_file()]
    changed = {
        name
        for name, digest in original.items()
        if (engine / name).is_file()
        and hashlib.sha256((engine / name).read_bytes()).hexdigest() != digest
    }
    additions = {
        path.relative_to(engine).as_posix()
        for base in ("src", "tests", "native", "vendor")
        for path in (engine / base).rglob("*")
        if path.is_file()
    } - original.keys()

    if missing or changed != EXPECTED_CHANGES or additions != EXPECTED_ADDITIONS:
        raise SystemExit(
            f"engine-origin.json mismatch: missing={missing}, "
            f"changed_diff={sorted(changed ^ EXPECTED_CHANGES)}, "
            f"added_diff={sorted(additions ^ EXPECTED_ADDITIONS)}"
        )

    print(
        f"OK: coppice-client pinned at {head[:12]} — {len(original)} original files, "
        f"{len(changed)} documented edits, {len(additions)} documented additions; "
        f"vendored liboqs algorithm sources unchanged."
    )


if __name__ == "__main__":
    main()
