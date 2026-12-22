//! Exact 3-byte Quilibrium Dispatch bloom filter (`docs/private-chat-quil-client-spec.md` §3.7).

use rand_core::{OsRng, RngCore};
use sha3::{
    digest::{ExtendableOutput, Update, XofReader},
    Shake256,
};

/// Compute the 3-byte Dispatch filter matching Quilibrium's `get_bloom_filter_indices(address, 256, 3)`.
///
/// Shortcut rule: if `address` is empty, all-zero, or `address[0] > 0x3f`, returns `[0, 0, 0]`.
/// Always use 32-byte addresses with `address[0] <= 0x3f` for even filter distribution.
pub fn filter_for_address(address: &[u8]) -> [u8; 3] {
    if address.is_empty() || address[0] > 0x3f || address.iter().all(|&b| b == 0) {
        return [0, 0, 0];
    }
    let mut hasher = Shake256::default();
    hasher.update(address);
    let mut reader = hasher.finalize_xof();
    let mut buf = [0u8; 24];
    reader.read(&mut buf);

    let mut chosen = Vec::with_capacity(3);
    let mut idx = 0usize;
    let mut k_actual = 3usize;
    while chosen.len() < 3 && idx < k_actual {
        if idx >= buf.len() {
            reader.read(&mut buf);
            idx = 0;
            k_actual = k_actual.saturating_sub(buf.len());
        }
        let b = buf[idx];
        if chosen.contains(&b) {
            k_actual += 1;
        } else {
            chosen.push(b);
        }
        idx += 1;
    }
    chosen.sort_unstable();
    [chosen[0], chosen[1], chosen[2]]
}

/// Generate a random 32-byte non-zero Dispatch address guaranteed to satisfy `addr[0] <= 0x3f`.
pub fn random_dispatch_address() -> [u8; 32] {
    let mut addr = [0u8; 32];
    loop {
        OsRng.fill_bytes(&mut addr);
        addr[0] &= 0x3f;
        if addr.iter().any(|&b| b != 0) {
            return addr;
        }
    }
}
