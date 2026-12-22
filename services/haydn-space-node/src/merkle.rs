use crate::model::{MerkleMembershipProof, SpaceMemberRecord};
use sha2::{Digest, Sha256};

fn hash_empty(total: usize, index: usize) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(b"haydn.space.merkle.empty.v1|");
    h.update((total as u64).to_be_bytes());
    h.update((index as u64).to_be_bytes());
    h.finalize().into()
}

fn hash_node(depth: u32, index: usize, left: &[u8; 32], right: &[u8; 32]) -> [u8; 32] {
    let mut h = Sha256::new();
    h.update(b"haydn.space.merkle.node.v1|");
    h.update(depth.to_be_bytes());
    h.update((index as u64).to_be_bytes());
    h.update(left);
    h.update(right);
    h.finalize().into()
}

pub struct MembershipMerkleTree {
    pub total_leaves: usize,
    levels: Vec<Vec<[u8; 32]>>,
}

impl MembershipMerkleTree {
    pub fn build(sorted_members: &[SpaceMemberRecord]) -> Self {
        if sorted_members.is_empty() {
            let root = hash_empty(0, 0);
            return Self {
                total_leaves: 0,
                levels: vec![vec![root]],
            };
        }
        let total = sorted_members.len();
        let width = total.next_power_of_two();
        let mut leaves = Vec::with_capacity(width);
        for i in 0..width {
            if let Some(m) = sorted_members.get(i) {
                leaves.push(m.leaf_hash());
            } else {
                leaves.push(hash_empty(total, i));
            }
        }
        let mut levels = vec![leaves];
        while levels.last().map(|l| l.len()).unwrap_or(0) > 1 {
            let depth = (levels.len() - 1) as u32;
            let prev = levels.last().unwrap();
            let mut next = Vec::with_capacity(prev.len() / 2);
            for (i, pair) in prev.chunks_exact(2).enumerate() {
                next.push(hash_node(depth, i, &pair[0], &pair[1]));
            }
            levels.push(next);
        }
        Self {
            total_leaves: total,
            levels,
        }
    }

    pub fn root_hex(&self) -> String {
        hex::encode(self.levels.last().unwrap()[0])
    }

    pub fn proof(
        &self,
        space_id: &str,
        sorted_members: &[SpaceMemberRecord],
        leaf_index: usize,
    ) -> Option<MerkleMembershipProof> {
        let member = sorted_members.get(leaf_index)?.clone();
        let mut idx = leaf_index;
        let mut siblings_hex = Vec::with_capacity(self.levels.len().saturating_sub(1));
        for level in self.levels.iter().take(self.levels.len().saturating_sub(1)) {
            siblings_hex.push(hex::encode(level[idx ^ 1]));
            idx >>= 1;
        }
        Some(MerkleMembershipProof {
            space_id: space_id.to_string(),
            membership_root_hex: self.root_hex(),
            leaf_index,
            total_leaves: self.total_leaves,
            siblings_hex,
            member,
        })
    }
}

pub fn verify_membership_proof(proof: &MerkleMembershipProof) -> bool {
    if proof.total_leaves == 0 || proof.leaf_index >= proof.total_leaves {
        return false;
    }
    let expected_depth = proof.total_leaves.next_power_of_two().trailing_zeros() as usize;
    if proof.siblings_hex.len() != expected_depth {
        return false;
    }
    let mut cur = proof.member.leaf_hash();
    let mut idx = proof.leaf_index;
    for (depth, sib_hex) in proof.siblings_hex.iter().enumerate() {
        let Ok(raw) = hex::decode(sib_hex) else {
            return false;
        };
        if raw.len() != 32 {
            return false;
        }
        let mut sib = [0u8; 32];
        sib.copy_from_slice(&raw);
        cur = if idx & 1 == 0 {
            hash_node(depth as u32, idx >> 1, &cur, &sib)
        } else {
            hash_node(depth as u32, idx >> 1, &sib, &cur)
        };
        idx >>= 1;
    }
    hex::encode(cur) == proof.membership_root_hex
}
