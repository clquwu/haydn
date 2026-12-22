use haydn_space_node::merkle::{verify_membership_proof, MembershipMerkleTree};
use haydn_space_node::model::{ChannelEvent, ChannelPrivacyTier, SpaceMemberRecord};
use haydn_space_node::storage::SegmentedChannelLog;
use std::collections::BTreeMap;
use std::time::Instant;

#[test]
fn scale_benchmark_merkle_1000_members_and_5000_channel_events() {
    // 1. 1,000-member Space Merkle tree build + proof generation + verification
    let members: Vec<SpaceMemberRecord> = (0..1_000usize)
        .map(|i| SpaceMemberRecord {
            account_id_hex: format!("{i:064x}"),
            display_name: format!("Member{i}"),
            role_ids: if i == 0 {
                vec!["owner".to_string(), "member".to_string()]
            } else {
                vec!["member".to_string()]
            },
            joined_at_ms: 1_700_000_000_000 + i as u64,
            banned: false,
        })
        .collect();

    let t0 = Instant::now();
    let tree = MembershipMerkleTree::build(&members);
    let build_ms = t0.elapsed().as_secs_f64() * 1000.0;

    let t1 = Instant::now();
    for idx in [0, 17, 500, 999] {
        let proof = tree.proof("sp-bench", &members, idx).unwrap();
        assert!(verify_membership_proof(&proof));
    }
    let proof_us = t1.elapsed().as_secs_f64() * 1_000_000.0 / 4.0;

    // 2. 5,000-message segmented log append + Block-Roaring search + before= pagination
    let tmp = tempfile::tempdir().unwrap();
    let mut log = SegmentedChannelLog::open(tmp.path(), 512 * 1024).unwrap();
    let t2 = Instant::now();
    for i in 1..=5_000u64 {
        let ev = ChannelEvent {
            seq: 0,
            space_id: "sp-bench".to_string(),
            channel_id: "general".to_string(),
            event_id: format!("ev-{i}"),
            author_account_hex: format!("{:064x}", i % 1000),
            author_name: format!("Member{}", i % 1000),
            author_role_ids: vec!["member".to_string()],
            created_at_ms: 1_700_000_000_000 + i * 10,
            body: if i % 250 == 0 {
                format!("Milestone quilibrium release checkpoint number {i}")
            } else {
                format!("Normal discussion message #{i} in Haydn Spaces channel")
            },
            privacy_tier: ChannelPrivacyTier::PublicSigned,
            author_signature_hex: String::new(),
            signature_verified: true,
            reply_to_event_id: None,
            edited_at_ms: None,
            deleted: false,
            pinned: false,
            reactions: BTreeMap::new(),
        };
        log.append(ev).unwrap();
    }
    let append_ms = t2.elapsed().as_secs_f64() * 1000.0;

    let t3 = Instant::now();
    let hits = log.search("checkpoint", 20).unwrap();
    let search_ms = t3.elapsed().as_secs_f64() * 1000.0;
    assert_eq!(hits.len(), 20);

    let t4 = Instant::now();
    let page = log.read_before(2_500, 50).unwrap();
    let page_ms = t4.elapsed().as_secs_f64() * 1000.0;
    assert_eq!(page.len(), 50);
    assert_eq!(page.first().unwrap().seq, 2_450);
    assert_eq!(page.last().unwrap().seq, 2_499);

    println!(
        "SPACE_SCALE_BENCH: merkle_1k_build={build_ms:.2}ms merkle_proof_verify={proof_us:.1}us append_5k={append_ms:.1}ms search_5k={search_ms:.2}ms page_50={page_ms:.2}ms segments={}",
        log.segment_count()
    );
    assert!(build_ms < 500.0, "1k Merkle build too slow: {build_ms:.2}ms");
    assert!(search_ms < 100.0, "5k block search too slow: {search_ms:.2}ms");
    assert!(page_ms < 50.0, "50-msg before pagination too slow: {page_ms:.2}ms");
}
